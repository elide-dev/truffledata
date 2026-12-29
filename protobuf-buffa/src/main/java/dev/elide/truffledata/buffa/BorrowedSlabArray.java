package dev.elide.truffledata.buffa;

import com.oracle.truffle.api.CompilerDirectives.TruffleBoundary;
import com.oracle.truffle.api.dsl.Cached;
import com.oracle.truffle.api.dsl.Specialization;
import com.oracle.truffle.api.interop.*;
import com.oracle.truffle.api.library.*;
import dev.elide.truffledata.*;
import dev.elide.truffledata.protobuf.Layout;
import dev.elide.truffledata.protobuf.ProtoPlan;
import dev.elide.truffledata.protobuf.SlabFormat;
import dev.elide.truffledata.truffle.TruffleData;
import java.util.Objects;
import org.jspecify.annotations.Nullable;

/** Lazy repeated values or bytes in a session arena. */
@ExportLibrary(InteropLibrary.class)
public final class BorrowedSlabArray implements BorrowedArray, TruffleObject {
  final SlabSession owner;
  final long epoch;
  final int type, ordinal, offset;
  final boolean expanded;

  BorrowedSlabArray(SlabSession owner, long epoch, int type, int ordinal, int offset) {
    this(owner, epoch, type, ordinal, offset, false);
  }

  BorrowedSlabArray(
      SlabSession owner, long epoch, int type, int ordinal, int offset, boolean expanded) {
    this.owner = owner;
    this.epoch = epoch;
    this.type = type;
    this.ordinal = ordinal;
    this.offset = offset;
    this.expanded = expanded;
  }

  @Override
  public int size() {
    owner.check(epoch);
    return type < 0 ? owner.length(offset) : owner.word(offset);
  }

  @Override
  public Object element(int index) {
    Objects.checkIndex(index, size());
    if (type >= 0) owner.requireValue(type, ordinal, expanded);
    return type < 0
        ? (long) owner.payloadByte(offset, index)
        : owner.value(
            epoch,
            type,
            ordinal,
            SlabFormat.listElement(offset, owner.layout.kind(type, ordinal).element, index),
            expanded);
  }

  @Override
  @TruffleBoundary
  public DataArray snapshot() {
    int count = size();
    if (type < 0) return DataArray.copyOfBytes(owner.copyPayload(offset));
    Object[] values = new Object[count];
    for (int i = 0; i < count; i++) {
      Object value = element(i);
      values[i] =
          value instanceof BorrowedSlabRow row
              ? row.snapshot()
              : value instanceof BorrowedMaterializedRow row
                  ? row.snapshot()
                  : value instanceof BorrowedArray array ? array.snapshot() : value;
    }
    return new DataArray(values);
  }

  @ExportMessage
  boolean hasArrayElements() {
    owner.check(epoch);
    return true;
  }

  @ExportMessage
  long getArraySize() {
    return size();
  }

  @ExportMessage
  boolean isArrayElementReadable(long index) {
    return index >= 0 && index < size();
  }

  @ExportMessage
  static class ReadArrayElement {
    static ProtoPlan.@Nullable Kind elementKind(Layout layout, int type, int ordinal) {
      return type < 0 ? null : layout.plan(type).field(ordinal).kind();
    }

    static int elementStride(Layout layout, int type, int ordinal) {
      return type < 0 ? 0 : layout.kind(type, ordinal).element;
    }

    @Specialization(
        guards = {
          "array.owner.layout == layout",
          "array.type == cachedType",
          "array.ordinal == cachedOrdinal"
        },
        limit = "3")
    static Object cached(
        BorrowedSlabArray array,
        long index,
        @Cached("array.owner.layout") Layout layout,
        @Cached("array.type") int cachedType,
        @Cached("array.ordinal") int cachedOrdinal,
        @Cached("elementKind(layout, cachedType, cachedOrdinal)") ProtoPlan.@Nullable Kind kind,
        @Cached("elementStride(layout, cachedType, cachedOrdinal)") int stride,
        @Cached TruffleData.ProjectNode project)
        throws InvalidArrayIndexException {
      if (!array.isArrayElementReadable(index)) throw InvalidArrayIndexException.create(index);
      int idx = (int) index;
      if (cachedType < 0) return (long) array.owner.payloadByte(array.offset, idx);
      array.owner.requireValue(cachedType, cachedOrdinal, array.expanded);
      Object value =
          array.owner.value(
              array.epoch,
              cachedType,
              cachedOrdinal,
              Objects.requireNonNull(kind),
              SlabFormat.listElement(array.offset, stride, idx),
              array.expanded);
      return project.execute(value);
    }

    @Specialization(replaces = "cached")
    static Object generic(BorrowedSlabArray array, long index) throws InvalidArrayIndexException {
      if (!array.isArrayElementReadable(index)) throw InvalidArrayIndexException.create(index);
      return TruffleData.guest(array.element((int) index));
    }
  }
}
