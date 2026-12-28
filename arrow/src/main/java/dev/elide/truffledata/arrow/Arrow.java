package dev.elide.truffledata.arrow;

import com.oracle.truffle.api.CompilerDirectives.TruffleBoundary;
import dev.elide.truffledata.Constraints;
import dev.elide.truffledata.Field;
import dev.elide.truffledata.Schema;
import dev.elide.truffledata.arrow.generated.ArrowNativeConstants;
import java.nio.ByteBuffer;
import java.nio.ByteOrder;
import java.nio.charset.CharsetEncoder;
import java.nio.charset.StandardCharsets;
import java.util.Arrays;
import java.util.Objects;
import org.jspecify.annotations.Nullable;

/**
 * Reusable, thread-confined Arrow IPC codec. Each stream contains a schema and one uncompressed
 * record batch. A codec borrows its backend. Decoded batches retain only Java storage and can
 * outlive the backend.
 */
public final class Arrow {
  static final int HEADER = 8;
  static final int STRIDE = ArrowNativeConstants.DIRECTORY_STRIDE;
  static final int MAX_INPUT = ArrowNativeConstants.MAX_INPUT;
  static final int MAX_ROWS = ArrowNativeConstants.MAX_ROWS;
  static final int MAX_COLUMNS = ArrowNativeConstants.MAX_COLUMNS;
  static final int INT64 = ArrowNativeConstants.INT64;
  static final int FLOAT64 = ArrowNativeConstants.FLOAT64;
  static final int BOOL = ArrowNativeConstants.BOOL;
  static final int UTF8 = ArrowNativeConstants.UTF8;
  static final int BINARY = ArrowNativeConstants.BINARY;

  private final ArrowBackend backend;
  private final Thread thread = Thread.currentThread();
  private final byte[] scratch = new byte[HEADER + STRIDE * MAX_COLUMNS];
  private final CharsetEncoder encoder = StandardCharsets.UTF_8.newEncoder();
  private ByteBuffer writeDirectory = ByteBuffer.allocate(HEADER).order(ByteOrder.LITTLE_ENDIAN);
  private @Nullable Layout previous;

  public Arrow(ArrowBackend backend) {
    this.backend = Objects.requireNonNull(backend);
  }

  /** Decode a defensive copy. Mutating the source afterwards never changes the batch. */
  @TruffleBoundary
  public ArrowBatch decode(byte[] input) {
    checkThread();
    checkSize(input.length);
    return borrow(input.clone());
  }

  /**
   * Retains the caller's array. The caller must keep it immutable through all aliases from entry
   * until batch close. Native code borrows the array only for the validation call.
   */
  @TruffleBoundary
  public ArrowBatch borrow(byte[] input) {
    checkThread();
    checkSize(input.length);
    int used = backend.decode(input, scratch);
    ByteBuffer directory = ByteBuffer.wrap(scratch).order(ByteOrder.LITTLE_ENDIAN);
    int rows = directory.getInt(0);
    int count = directory.getInt(4);
    if (rows < 0
        || rows > MAX_ROWS
        || count < 0
        || count > MAX_COLUMNS
        || used != HEADER + STRIDE * count)
      throw new IllegalStateException("Invalid Arrow directory");
    Layout layout = previous;
    if (layout == null || !layout.matches(directory, input, count)) {
      layout = new Layout(directory, input, count);
      previous = layout;
    }
    return new ArrowBatch(input, Arrays.copyOf(scratch, used), layout.schema, rows);
  }

  private void checkThread() {
    if (Thread.currentThread() != thread)
      throw new IllegalStateException("Wrong Arrow codec thread");
  }

  static void checkSize(long length) {
    if (length < 0 || length > MAX_INPUT)
      throw new IllegalArgumentException("Arrow buffer exceeds 256 MiB");
  }

  /**
   * Encode typed source columns in order. Their backing arrays must stay stable during the call.
   */
  @TruffleBoundary
  public byte[] encode(ArrowColumn... columns) {
    byte[] input = new byte[workspaceSize(columns)];
    pack(input, columns);
    return encode(input, writeDirectory.array(), false);
  }

  /** Exact workspace bytes for the current source values, excluding the final output. */
  @TruffleBoundary
  public int workspaceSize(ArrowColumn... columns) {
    checkThread();
    if (columns.length > MAX_COLUMNS) throw new IllegalArgumentException("Too many Arrow columns");
    int rows = columns.length == 0 ? 0 : columns[0].rows;
    int bytes = HEADER + STRIDE * columns.length;
    if (writeDirectory.capacity() != bytes)
      writeDirectory = ByteBuffer.allocate(bytes).order(ByteOrder.LITTLE_ENDIAN);
    writeDirectory.clear().putInt(rows).putInt(columns.length);
    int length = 0;
    for (var column : columns) {
      if (column.rows != rows) throw new IllegalArgumentException("Arrow column lengths differ");
      length = column.describe(writeDirectory, length);
    }
    return length;
  }

  /**
   * Pack typed columns into a reusable workspace and write a complete stream in one native call.
   * Use {@link #workspaceSize} to size the workspace. Both buffers must be disjoint from each other
   * and the source arrays. The workspace retains raw values, including null slots. Returns the
   * required output size, leaving an undersized output untouched.
   */
  @TruffleBoundary
  public int encode(byte[] workspace, byte[] out, ArrowColumn... columns) {
    int required = workspaceSize(columns);
    checkSize(workspace.length);
    checkSize(out.length);
    if (workspace.length < required)
      throw new IllegalArgumentException("Arrow workspace too small");
    if (workspace == out) throw new IllegalArgumentException("Aliased Arrow input and output");
    for (var column : columns) column.checkDisjoint(workspace, out);
    pack(workspace, columns);
    return backend.encode(workspace, writeDirectory.array(), out, false);
  }

  private void pack(byte[] workspace, ArrowColumn[] columns) {
    ByteBuffer input = ByteBuffer.wrap(workspace).order(ByteOrder.LITTLE_ENDIAN);
    for (int i = 0; i < columns.length; i++) {
      columns[i].write(input, writeDirectory, HEADER + STRIDE * i, encoder);
    }
  }

  /** Encode directly from a live batch without constructing rows or materializing its columns. */
  @TruffleBoundary
  public byte[] encode(ArrowBatch batch) {
    checkThread();
    return encode(batch.bytes(), batch.directory, true);
  }

  private byte[] encode(byte[] input, byte[] directory, boolean retained) {
    int length = backend.encode(input, directory, new byte[0], retained);
    checkSize(length);
    byte[] out = new byte[length];
    if (backend.encode(input, directory, out, retained) != length)
      throw new IllegalStateException("Arrow output size changed");
    return out;
  }

  /** Returns the required size. If the output is too small the caller must retry. */
  @TruffleBoundary
  public int encode(ArrowBatch batch, byte[] out) {
    checkThread();
    byte[] input = batch.bytes();
    if (input == out) throw new IllegalArgumentException("Aliased Arrow input and output");
    checkSize(out.length);
    return backend.encode(input, batch.directory, out, true);
  }

  // Only the latest layout is cached. Compare exact UTF-8 names without keeping a batch alive
  // or allocating strings per batch. Arrow kinds in this subset map one-to-one to core kinds.
  private static final class Layout {
    final Schema schema;
    final int[] kinds;
    final byte[][] names;

    Layout(ByteBuffer directory, byte[] input, int count) {
      Field[] fields = new Field[count];
      kinds = new int[count];
      names = new byte[count][];
      for (int i = 0; i < count; i++) {
        int base = HEADER + STRIDE * i;
        int kind = directory.getInt(base);
        kinds[i] = kind;
        boolean nullable = directory.getInt(base + 4) != 0;
        int start = directory.getInt(base + 8);
        int length = directory.getInt(base + 12);
        Objects.checkFromIndexSize(start, length, input.length);
        byte[] name = Arrays.copyOfRange(input, start, start + length);
        names[i] = name;
        fields[i] = field(kind, new String(name, StandardCharsets.UTF_8), nullable);
      }
      schema = Schema.of(fields);
    }

    boolean matches(ByteBuffer directory, byte[] input, int count) {
      if (count != kinds.length) return false;
      for (int i = 0; i < count; i++) {
        int base = HEADER + STRIDE * i;
        int start = directory.getInt(base + 8);
        int length = directory.getInt(base + 12);
        if (kinds[i] != directory.getInt(base)
            || schema.field(i).nullable() != (directory.getInt(base + 4) != 0)
            || names[i].length != length
            || !Arrays.equals(names[i], 0, length, input, start, start + length)) return false;
      }
      return true;
    }

    private static Field field(int kind, String name, boolean nullable) {
      return switch (kind) {
        case INT64 -> Field.integer(name, 64, true, nullable, false);
        case FLOAT64 ->
            new Field(
                name, Field.Kind.FLOAT64, nullable, false, Constraints.NONE.withFloatBits(64));
        case BOOL -> new Field(name, Field.Kind.BOOLEAN, nullable, false);
        case UTF8 -> new Field(name, Field.Kind.STRING, nullable, false);
        case BINARY ->
            new Field(
                name,
                Field.Kind.ARRAY,
                nullable,
                false,
                Constraints.NONE.withElement(Field.integer("byte", 8, false, false, false)));
        default -> throw new IllegalStateException("Invalid Arrow kind");
      };
    }
  }
}
