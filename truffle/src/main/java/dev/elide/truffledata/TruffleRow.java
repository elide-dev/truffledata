package dev.elide.truffledata;

import com.oracle.truffle.api.CompilerDirectives.TruffleBoundary;
import com.oracle.truffle.api.dsl.*;
import com.oracle.truffle.api.interop.*;
import com.oracle.truffle.api.library.*;
import dev.elide.truffledata.truffle.TruffleData;
import dev.elide.truffledata.truffle.TruffleData.ProjectNode;

/** Shared Truffle interop facade for guest-facing row representations. */
@ExportLibrary(InteropLibrary.class)
public abstract class TruffleRow extends AbstractRow implements TruffleObject {
  protected TruffleRow(Schema descriptor) {
    super(descriptor);
  }

  public Accessor accessor(int ordinal) {
    return Accessor.of(descriptor, ordinal);
  }

  @Override
  protected final Object boundAccessor(int ordinal) {
    return accessor(ordinal);
  }

  @Override
  @TruffleBoundary
  public Object readValue(int index) {
    return DataLibrary.factory().getUncached().read(this, index);
  }

  @Override
  @TruffleBoundary
  public boolean hasValue(int index) {
    return DataLibrary.factory().getUncached().isPresent(this, index);
  }

  @TruffleBoundary
  static int indexOf(Schema schema, String name) {
    return schema.indexOf(name);
  }

  @ExportMessage
  final boolean hasMembers() {
    return true;
  }

  @ExportMessage
  final Object getMembers(boolean includeInternal) {
    return TruffleData.guest(descriptor.names());
  }

  @ExportMessage
  final boolean hasArrayElements() {
    return true;
  }

  @ExportMessage
  final long getArraySize() {
    return descriptor.size();
  }

  static boolean isBatchGuest(TruffleRow receiver) {
    return !Accessor.STRICT
        && receiver instanceof GuestViews.GuestRow g
        && g.row instanceof Batch.Row;
  }

  private static Batch.Row asBatchRow(TruffleRow receiver) {
    return (Batch.Row) ((GuestViews.GuestRow) receiver).row;
  }

  @Idempotent
  static boolean isScalarField(Schema schema, int index) {
    if (index < 0) return false;
    Field.Kind kind = schema.field(index).kind();
    return kind == Field.Kind.INT64
        || kind == Field.Kind.FLOAT64
        || kind == Field.Kind.BOOLEAN
        || kind == Field.Kind.STRING;
  }

  @ExportMessage
  static boolean isArrayElementReadable(
      TruffleRow receiver, long index, @CachedLibrary("receiver") DataLibrary data) {
    return index >= 0
        && index < receiver.descriptor.size()
        && data.isPresent(receiver, (int) index);
  }

  @ExportMessage
  static class ReadArrayElement {
    @Specialization(guards = "isBatchGuest(receiver)")
    static Object doBatch(
        TruffleRow receiver,
        long index,
        @Cached.Shared("project") @Cached ProjectNode project)
        throws InvalidArrayIndexException {
      if (index < 0 || index >= receiver.descriptor.size())
        throw InvalidArrayIndexException.create(index);
      Object value = asBatchRow(receiver).get((int) index);
      if (value == Missing.INSTANCE) throw InvalidArrayIndexException.create(index);
      if (value instanceof Long
          || value instanceof String
          || value instanceof Double
          || value instanceof Boolean) {
        return value;
      }
      if (value == DataNull.INSTANCE) return GuestViews.GuestNull.INSTANCE;
      return project.execute(value);
    }

    @Specialization(guards = "!isBatchGuest(receiver)")
    static Object doRead(
        TruffleRow receiver,
        long index,
        @CachedLibrary("receiver") DataLibrary data,
        @Cached.Shared("project") @Cached ProjectNode project)
        throws InvalidArrayIndexException {
      if (index < 0 || index >= receiver.descriptor.size())
        throw InvalidArrayIndexException.create(index);
      Object value = data.read(receiver, (int) index);
      if (value == Missing.INSTANCE) throw InvalidArrayIndexException.create(index);
      return project.execute(value);
    }
  }

  @ExportMessage
  @TruffleBoundary
  final boolean isMemberReadable(String name) {
    int index = descriptor.indexOf(name);
    return index >= 0 && DataLibrary.factory().getUncached().isPresent(this, index);
  }

  @ExportMessage
  static class ReadMember {
    @Specialization(
        guards = {
          "isBatchGuest(receiver)",
          "receiver.descriptor == schema",
          "name.equals(cachedName)",
          "isScalarField(schema, index)"
        },
        limit = "3")
    static Object batchScalar(
        TruffleRow receiver,
        String name,
        @Cached("receiver.descriptor") Schema schema,
        @Cached("name") String cachedName,
        @Cached("indexOf(schema, cachedName)") int index)
        throws UnknownIdentifierException {
      Object value = asBatchRow(receiver).get(index);
      if (value == Missing.INSTANCE) throw UnknownIdentifierException.create(name);
      return value == DataNull.INSTANCE ? GuestViews.GuestNull.INSTANCE : value;
    }

    @Specialization(
        guards = {"receiver.descriptor == schema", "name.equals(cachedName)"},
        limit = "3")
    static Object cached(
        TruffleRow receiver,
        String name,
        @Cached("receiver.descriptor") Schema schema,
        @Cached("name") String cachedName,
        @Cached("indexOf(schema, cachedName)") int index,
        @CachedLibrary("receiver") DataLibrary data,
        @Cached.Shared("project") @Cached ProjectNode project)
        throws UnknownIdentifierException {
      return readAt(receiver, name, index, data, project);
    }

    @Specialization(replaces = {"batchScalar", "cached"})
    static Object generic(
        TruffleRow receiver,
        String name,
        @CachedLibrary(limit = "3") DataLibrary data,
        @Cached.Shared("project") @Cached ProjectNode project)
        throws UnknownIdentifierException {
      return readAt(receiver, name, indexOf(receiver.descriptor, name), data, project);
    }

    static Object readAt(
        TruffleRow receiver,
        String name,
        int index,
        DataLibrary data,
        ProjectNode project)
        throws UnknownIdentifierException {
      if (index < 0) throw UnknownIdentifierException.create(name);
      Object value = data.read(receiver, index);
      if (value == Missing.INSTANCE) throw UnknownIdentifierException.create(name);
      return project.execute(value);
    }
  }
}
