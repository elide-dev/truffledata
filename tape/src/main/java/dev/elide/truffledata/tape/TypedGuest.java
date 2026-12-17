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
import dev.elide.truffledata.DataNull;
import dev.elide.truffledata.Field;
import dev.elide.truffledata.Schema;
import dev.elide.truffledata.Values;

/**
 * Scoped guest view of a typed row. Keep text as a slot until the guest asks for characters.
 * The ordinary row, its DataLibrary reads and snapshots still return detached Java strings.
 */
@ExportLibrary(InteropLibrary.class)
final class TypedGuest implements TruffleObject {
  private final TypedRecord row;

  TypedGuest(TypedRecord row) {
    this.row = row;
  }

  @Idempotent
  Schema schema() {
    return row.schema();
  }

  @ExportMessage
  boolean hasMembers() {
    return true;
  }

  @ExportMessage
  Object getMembers(boolean includeInternal) {
    return schema().names();
  }

  @ExportMessage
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
        @Cached("schema.indexOf(cachedName)") int index)
        throws UnknownIdentifierException {
      // The guard binds this exact schema. Preserve it through dispatch so partial evaluation
      // sees one constant field kind instead of expanding every scalar and container per site.
      return receiver.readAt(name, schema, index);
    }

    @Specialization(replaces = "cached")
    static Object generic(TypedGuest receiver, String name) throws UnknownIdentifierException {
      Schema schema = receiver.schema();
      return receiver.readAt(name, schema, schema.indexOf(name));
    }
  }

  private Object readAt(String name, Schema schema, int index) throws UnknownIdentifierException {
    if (index < 0 || !row.isPresent(index)) throw UnknownIdentifierException.create(name);
    return value(index, schema.field(index).kind());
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

  private Object value(int index, Field.Kind kind) {
    if (row.isNull(index)) return DataNull.INSTANCE;
    return switch (kind) {
      case INT64 -> row.longValue(index);
      case FLOAT64 -> row.doubleValue(index);
      case BOOLEAN -> row.booleanValue(index);
      case EXACT -> Values.normalize(row.unsignedValue(index));
      case STRING -> new Text(row.owner, row.slot(index, Field.Kind.STRING));
      case RECORD -> row.record(index).guestView();
      case ARRAY -> new Elements(row.array(index));
      default -> throw new IllegalStateException("Unsupported typed kind");
    };
  }

  /** Keep the opt-in representation through repeated records and strings. */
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

    @ExportMessage
    Object readArrayElement(long index) throws InvalidArrayIndexException {
      if (!isArrayElementReadable(index)) throw InvalidArrayIndexException.create(index);
      return switch (array.element.kind()) {
        case STRING -> new Text(array.owner, array.first + index);
        case RECORD -> array.record((int) index).guestView();
        default -> array.element((int) index);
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
