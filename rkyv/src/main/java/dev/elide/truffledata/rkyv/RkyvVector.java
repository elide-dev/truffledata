package dev.elide.truffledata.rkyv;

import com.oracle.truffle.api.interop.InteropLibrary;
import com.oracle.truffle.api.interop.InvalidArrayIndexException;
import com.oracle.truffle.api.interop.TruffleObject;
import com.oracle.truffle.api.library.ExportLibrary;
import com.oracle.truffle.api.library.ExportMessage;
import dev.elide.truffledata.BorrowedArray;
import dev.elide.truffledata.DataArray;
import java.lang.foreign.MemorySegment;
import java.lang.foreign.ValueLayout;
import java.lang.invoke.MethodHandles;
import java.lang.invoke.VarHandle;
import java.nio.ByteOrder;
import java.util.Objects;
import java.util.function.LongBinaryOperator;
import org.jspecify.annotations.Nullable;

/** Borrowed primitive elements. All loads use the original segment's scope and bounds. */
@ExportLibrary(InteropLibrary.class)
public final class RkyvVector implements BorrowedArray, TruffleObject {
  private static final ValueLayout.OfInt U32 =
      ValueLayout.JAVA_INT_UNALIGNED.withOrder(ByteOrder.LITTLE_ENDIAN);
  private static final ValueLayout.OfLong I64 =
      ValueLayout.JAVA_LONG_UNALIGNED.withOrder(ByteOrder.LITTLE_ENDIAN);
  private static final VarHandle HEAP_U32 =
      MethodHandles.byteArrayViewVarHandle(int[].class, ByteOrder.LITTLE_ENDIAN);
  private static final VarHandle HEAP_I64 =
      MethodHandles.byteArrayViewVarHandle(long[].class, ByteOrder.LITTLE_ENDIAN);
  private final byte @Nullable [] heap;
  private final int start;
  private final int count;
  private final RkyvPlan plan;
  private final @Nullable MemorySegment segment;

  RkyvVector(RkyvPlan plan, MemorySegment segment) {
    this.plan = plan;
    this.segment = segment;
    this.heap = null;
    this.start = 0;
    this.count = (int) (segment.byteSize() / plan.width);
  }

  RkyvVector(RkyvPlan plan, byte[] heap, int start, int count) {
    this.plan = plan;
    this.segment = null;
    this.heap = heap;
    this.start = start;
    this.count = count;
  }

  public MemorySegment bytes() {
    if (segment != null) {
      checkScope(segment);
      return segment;
    }
    return MemorySegment.ofArray(Objects.requireNonNull(heap))
        .asSlice(start, (long) count * plan.width)
        .asReadOnly();
  }

  private static void checkScope(MemorySegment segment) {
    if (!segment.scope().isAlive()) throw new IllegalStateException("Closed archive");
    if (!segment.isAccessibleBy(Thread.currentThread())) throw new WrongThreadException();
  }

  @Override
  public int size() {
    if (segment != null) checkScope(segment);
    return count;
  }

  public long get(int index) {
    if (heap != null) {
      Objects.checkIndex(index, count);
      return switch (plan.width) {
        case 1 -> Byte.toUnsignedLong(heap[start + index]);
        case 4 -> Integer.toUnsignedLong((int) HEAP_U32.get(heap, start + index * 4));
        default -> (long) HEAP_I64.get(heap, start + index * 8);
      };
    }
    var bytes = Objects.requireNonNull(segment);
    return switch (plan.width) {
      case 1 -> Byte.toUnsignedLong(bytes.get(ValueLayout.JAVA_BYTE, index));
      case 4 -> Integer.toUnsignedLong(bytes.getAtIndex(U32, index));
      default -> bytes.getAtIndex(I64, index);
    };
  }

  /** Fold elements in wire order without allocating an intermediate primitive array. */
  public long reduce(long identity, LongBinaryOperator operation) {
    Objects.requireNonNull(operation);
    long result = identity;
    int n = size();
    if (heap == null) {
      for (int i = 0; i < n; i++) result = operation.applyAsLong(result, get(i));
    } else {
      int end = start + n * plan.width;
      switch (plan.width) {
        case 1 -> {
          for (int i = start; i < end; i++)
            result = operation.applyAsLong(result, Byte.toUnsignedLong(heap[i]));
        }
        case 4 -> {
          for (int i = start; i < end; i += 4)
            result =
                operation.applyAsLong(result, Integer.toUnsignedLong((int) HEAP_U32.get(heap, i)));
        }
        default -> {
          for (int i = start; i < end; i += 8)
            result = operation.applyAsLong(result, (long) HEAP_I64.get(heap, i));
        }
      }
    }
    return result;
  }

  @Override
  public Object element(int index) {
    return get(index);
  }

  @Override
  public DataArray snapshot() {
    if (plan.width == 1) {
      return heap == null
          ? DataArray.copyOfBytes(bytes().asByteBuffer())
          : DataArray.copyOfBytes(heap, start, count);
    }
    Object[] elements = new Object[size()];
    for (int i = 0; i < elements.length; i++) elements[i] = get(i);
    return new DataArray(elements);
  }

  @ExportMessage
  boolean hasArrayElements() {
    return true;
  }

  @ExportMessage
  long getArraySize() {
    return size();
  }

  @ExportMessage
  boolean isArrayElementReadable(long i) {
    return i >= 0 && i < size();
  }

  @ExportMessage
  long readArrayElement(long i) throws InvalidArrayIndexException {
    if (!isArrayElementReadable(i)) throw InvalidArrayIndexException.create(i);
    return get((int) i);
  }
}
