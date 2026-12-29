package dev.elide.truffledata.tape;

import com.oracle.truffle.api.CompilerDirectives.TruffleBoundary;
import com.oracle.truffle.api.dsl.Cached;
import com.oracle.truffle.api.dsl.Idempotent;
import com.oracle.truffle.api.dsl.Specialization;
import com.oracle.truffle.api.interop.InteropLibrary;
import com.oracle.truffle.api.interop.InvalidArrayIndexException;
import com.oracle.truffle.api.interop.TruffleObject;
import com.oracle.truffle.api.interop.UnknownIdentifierException;
import com.oracle.truffle.api.library.ExportLibrary;
import com.oracle.truffle.api.library.ExportMessage;
import com.oracle.truffle.api.strings.TruffleString;
import dev.elide.truffledata.Field;
import dev.elide.truffledata.GuestViews;
import dev.elide.truffledata.Schema;
import dev.elide.truffledata.Values;
import dev.elide.truffledata.truffle.TruffleData;

/**
 * Scoped guest view of a typed row. Keeps text as a slot until the guest asks for characters.
 */
@ExportLibrary(InteropLibrary.class)
public final class TypedGuest implements TruffleObject {
  private final TypedRecord row;

  private TypedGuest(TypedRecord row) {
    this.row = row;
  }

  /** Creates a guest interop view sharing {@code row}'s owner lifetime. */
  public static Object of(TypedRecord row) {
    row.owner.check();
    return new TypedGuest(row);
  }

  @Idempotent
  Schema schema() {
    return row.schema();
  }

  @TruffleBoundary
  static int indexOf(Schema schema, String name) {
    return schema.indexOf(name);
  }

  static Field.Kind fieldKind(Schema schema, int index) {
    return index >= 0 ? schema.field(index).kind() : Field.Kind.ANY;
  }

  @ExportMessage
  boolean hasMembers() {
    return true;
  }

  @ExportMessage
  Object getMembers(boolean includeInternal) {
    return TruffleData.guest(schema().names());
  }

  @ExportMessage
  @TruffleBoundary
  boolean isMemberReadable(String name) {
    int index = schema().indexOf(name);
    return index >= 0 && row.isPresent(index);
  }

  @ExportMessage
  static class ReadMember {
    @Specialization(
        guards = {"receiver.schema() == schema", "name.equals(cachedName)"},
        limit = "3")
    static Object cached(
        TypedGuest receiver,
        String name,
        @Cached("receiver.schema()") Schema schema,
        @Cached("name") String cachedName,
        @Cached("indexOf(schema, cachedName)") int index,
        @Cached("fieldKind(schema, index)") Field.Kind kind)
        throws UnknownIdentifierException {
      return receiver.readAt(name, index, kind);
    }

    @Specialization(replaces = "cached")
    static Object generic(TypedGuest receiver, String name) throws UnknownIdentifierException {
      Schema schema = receiver.schema();
      int index = indexOf(schema, name);
      return receiver.readAt(name, index, fieldKind(schema, index));
    }
  }

  private Object readAt(String name, int index, Field.Kind kind) throws UnknownIdentifierException {
    if (index < 0 || !row.isPresent(index)) throw UnknownIdentifierException.create(name);
    return value(index, kind);
  }

  @ExportMessage
  boolean hasArrayElements() {
    return true;
  }

  @ExportMessage
  long getArraySize() {
    return schema().size();
  }

  @ExportMessage
  boolean isArrayElementReadable(long index) {
    return index >= 0 && index < schema().size() && row.isPresent((int) index);
  }

  @ExportMessage
  Object readArrayElement(long index) throws InvalidArrayIndexException {
    if (!isArrayElementReadable(index)) throw InvalidArrayIndexException.create(index);
    return value((int) index, schema().field((int) index).kind());
  }

  @TruffleBoundary
  private static Object exactGuest(TypedRecord row, int index) {
    return TruffleData.guest(Values.normalize(row.unsignedValue(index)));
  }

  private Object value(int index, Field.Kind kind) {
    if (row.isNull(index)) return GuestViews.GuestNull.INSTANCE;
    return switch (kind) {
      case INT64 -> row.longValue(index);
      case FLOAT64 -> row.doubleValue(index);
      case BOOLEAN -> row.booleanValue(index);
      case EXACT -> exactGuest(row, index);
      case STRING -> new Text(row.owner, row.slot(index, Field.Kind.STRING));
      case RECORD -> of(row.record(index));
      case ARRAY -> new Elements(row.array(index));
      default -> throw new IllegalStateException("Unsupported typed kind");
    };
  }

  @ExportLibrary(InteropLibrary.class)
  static final class Elements implements TruffleObject {
    private final TypedArray array;

    Elements(TypedArray array) {
      this.array = array;
    }

    @ExportMessage
    boolean hasArrayElements() {
      return true;
    }

    @ExportMessage
    long getArraySize() {
      return array.size();
    }

    @ExportMessage
    boolean isArrayElementReadable(long index) {
      return index >= 0 && index < array.size();
    }

    @TruffleBoundary
    private static Object exactElement(TypedArray array, int index) {
      return TruffleData.guest(array.element(index));
    }

    @ExportMessage
    Object readArrayElement(long index) throws InvalidArrayIndexException {
      if (!isArrayElementReadable(index)) throw InvalidArrayIndexException.create(index);
      return switch (array.element.kind()) {
        case INT64 -> array.longValue((int) index);
        case FLOAT64 -> array.doubleValue((int) index);
        case BOOLEAN -> array.booleanValue((int) index);
        case STRING -> new Text(array.owner, array.first + index);
        case RECORD -> of(array.record((int) index));
        default -> exactElement(array, (int) index);
      };
    }
  }

  @ExportLibrary(InteropLibrary.class)
  static final class Text implements TruffleObject {
    private final TypedOwner owner;
    private final long slot;

    Text(TypedOwner owner, long slot) {
      this.owner = owner;
      this.slot = slot;
    }

    @ExportMessage
    boolean isString() {
      owner.check();
      return true;
    }

    @ExportMessage
    @TruffleBoundary
    String asString() {
      owner.check();
      return owner.text(slot);
    }

    @ExportMessage
    @TruffleBoundary
    TruffleString asTruffleString() {
      owner.check();
      byte[] utf8 = owner.copyUtf8(slot);
      return TruffleString.fromByteArrayUncached(
          utf8, 0, utf8.length, TruffleString.Encoding.UTF_8, false);
    }
  }
}
