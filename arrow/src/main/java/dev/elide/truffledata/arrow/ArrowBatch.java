package dev.elide.truffledata.arrow;

import com.oracle.truffle.api.CompilerDirectives.CompilationFinal;
import com.oracle.truffle.api.CompilerDirectives.TruffleBoundary;
import com.oracle.truffle.api.interop.InteropLibrary;
import com.oracle.truffle.api.interop.InvalidArrayIndexException;
import com.oracle.truffle.api.interop.TruffleObject;
import com.oracle.truffle.api.library.ExportLibrary;
import com.oracle.truffle.api.library.ExportMessage;
import dev.elide.truffledata.Batch;
import dev.elide.truffledata.ContractViolation;
import dev.elide.truffledata.Field;
import dev.elide.truffledata.Limits;
import dev.elide.truffledata.Schema;
import java.nio.ByteBuffer;
import java.nio.ByteOrder;
import java.util.List;
import java.util.Objects;
import org.jspecify.annotations.Nullable;

/**
 * Thread-confined Arrow record batch. Guests see an array of rows. Closing drops the backing array
 * and invalidates reads through every retained row, vector and binary view.
 */
@ExportLibrary(InteropLibrary.class)
public final class ArrowBatch implements TruffleObject, AutoCloseable {
  final byte[] directory;
  final Schema schema;
  final int rows;

  @CompilationFinal(dimensions = 1)
  final ArrowVector[] columns;

  private final Thread owner = Thread.currentThread();
  private byte @Nullable [] input;
  ArrowVector.@Nullable Prefix prefix;

  private char @Nullable [] textScratch;

  // Only used after checking the lease on the batch's owning thread. Never shared with a String.
  char[] textScratch(int bytes) {
    char[] buffer = textScratch;
    if (buffer == null || buffer.length < bytes) {
      buffer = new char[Integer.highestOneBit(bytes - 1) << 1];
      textScratch = buffer;
    }
    return buffer;
  }

  ArrowBatch(byte[] input, byte[] directory, Schema schema, int rows) {
    this.input = input;
    this.directory = directory;
    this.schema = schema;
    this.rows = rows;
    columns = new ArrowVector[schema.size()];
    var table = ByteBuffer.wrap(directory).order(ByteOrder.LITTLE_ENDIAN);
    for (int i = 0; i < columns.length; i++) {
      int base = Arrow.HEADER + Arrow.STRIDE * i;
      columns[i] =
          new ArrowVector(
              this,
              schema.field(i).kind(),
              table.getInt(base + 16),
              table.getInt(base + 20),
              table.getInt(base + 24),
              table.getInt(base + 28));
    }
  }

  byte[] bytes() {
    byte[] data = input;
    if (data == null || Thread.currentThread() != owner) throw inaccessible();
    return data;
  }

  @TruffleBoundary
  private static IllegalStateException inaccessible() {
    return new IllegalStateException("Arrow batch closed or used from another thread");
  }

  @Override
  public void close() {
    if (Thread.currentThread() != owner) throw inaccessible();
    input = null;
    prefix = null;
    textScratch = null;
  }

  public Schema schema() {
    return schema;
  }

  public int size() {
    bytes();
    return rows;
  }

  public ArrowVector column(int ordinal) {
    bytes();
    return columns[ordinal];
  }

  public ArrowRow row(int index) {
    bytes();
    return new ArrowRow(this, Objects.checkIndex(index, rows));
  }

  /** Detach into core immutable columns, charging binary elements and UTF-16 bytes to limits. */
  @TruffleBoundary
  public Batch snapshot(Limits limits) {
    bytes();
    limits.check(rows, columns.length);
    if (rows == 0) return Batch.copyOf(schema, List.of(), limits);
    return Batch.read(
        schema,
        rows,
        limits,
        new Batch.Source<RuntimeException>() {
          int index = -1;
          long cells = limits.maxCells() - (long) rows * columns.length;
          long text = limits.maxStringBytes();

          public boolean next() {
            return ++index < rows;
          }

          public Object read(int column) {
            ArrowVector vector = columns[column];
            if (!vector.isNull(index)) {
              if (vector.kind == Field.Kind.STRING) {
                text -= 2L * vector.length(index);
                if (text < 0) throw new ContractViolation("Arrow snapshot string budget exceeded");
              } else if (vector.kind == Field.Kind.ARRAY) {
                cells -= vector.length(index);
                if (cells < 0) throw new ContractViolation("Arrow snapshot cell budget exceeded");
                return vector.getBinary(index).snapshot();
              }
            }
            return vector.get(index);
          }
        });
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
  Object readArrayElement(long index) throws InvalidArrayIndexException {
    if (!isArrayElementReadable(index)) throw InvalidArrayIndexException.create(index);
    return row((int) index);
  }
}
