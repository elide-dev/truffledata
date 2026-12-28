package dev.elide.truffledata.arrow;

import com.oracle.truffle.api.interop.InteropLibrary;
import com.oracle.truffle.api.interop.InvalidArrayIndexException;
import com.oracle.truffle.api.library.ExportLibrary;
import com.oracle.truffle.api.library.ExportMessage;
import dev.elide.truffledata.BorrowedBinary;
import dev.elide.truffledata.DataArray;
import java.util.Objects;

/** Borrowed binary value, exposed to guests as unsigned bytes. */
@ExportLibrary(InteropLibrary.class)
public final class ArrowBinary implements BorrowedBinary {
  private final ArrowBatch batch;
  private final int start;
  private final int length;

  ArrowBinary(ArrowBatch batch, int start, int length) {
    this.batch = batch;
    this.start = start;
    this.length = length;
  }

  @Override
  public int size() {
    batch.bytes();
    return length;
  }

  @Override
  public long get(int index) {
    return Byte.toUnsignedLong(batch.bytes()[start + Objects.checkIndex(index, length)]);
  }

  @Override
  public DataArray snapshot() {
    return DataArray.copyOfBytes(batch.bytes(), start, length);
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
  boolean isArrayElementReadable(long index) {
    return index >= 0 && index < size();
  }

  @ExportMessage
  long readArrayElement(long index) throws InvalidArrayIndexException {
    if (!isArrayElementReadable(index)) throw InvalidArrayIndexException.create(index);
    return get((int) index);
  }
}
