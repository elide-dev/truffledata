package dev.elide.truffledata.comparison.arrow;

import static java.nio.charset.StandardCharsets.UTF_8;

import java.io.IOException;
import java.nio.ByteBuffer;
import java.nio.channels.ReadableByteChannel;
import java.nio.channels.WritableByteChannel;
import java.nio.file.Files;
import java.nio.file.Path;
import org.apache.arrow.memory.RootAllocator;
import org.apache.arrow.vector.BigIntVector;
import org.apache.arrow.vector.BitVector;
import org.apache.arrow.vector.Float8Vector;
import org.apache.arrow.vector.VarCharVector;
import org.apache.arrow.vector.VectorSchemaRoot;
import org.apache.arrow.vector.ipc.ArrowStreamReader;
import org.apache.arrow.vector.ipc.ArrowStreamWriter;

/** Arrow Java channel control. One allocator per process, one reader or writer per IPC stream. */
public final class Stock {
  private final RootAllocator allocator;

  private final boolean validate;

  private Stock(RootAllocator allocator, boolean validate) {
    this.validate = validate;
    this.allocator = allocator;
  }

  // Avoid InputStream/OutputStream adapters with temporary buffers. Both ends use a caller array.
  private static final class Channel implements ReadableByteChannel, WritableByteChannel {
    final byte[] bytes;
    int position;
    boolean open = true;

    Channel(byte[] bytes) {
      this.bytes = bytes;
    }

    public int read(ByteBuffer dst) {
      int n = Math.min(dst.remaining(), bytes.length - position);
      if (n == 0) return -1;
      dst.put(bytes, position, n);
      position += n;
      return n;
    }

    public int write(ByteBuffer src) {
      int n = src.remaining();
      src.get(bytes, position, n);
      position += n;
      return n;
    }

    public boolean isOpen() {
      return open;
    }

    public void close() {
      open = false;
    }
  }

  private static int encode(VectorSchemaRoot root, byte[] output) throws IOException {
    var channel = new Channel(output);
    try (var writer = new ArrowStreamWriter(root, null, channel)) {
      writer.start();
      writer.writeBatch();
      writer.end();
    }
    return channel.position;
  }

  // Generated in a separate process so neither image pays for fixture creation in its RSS.
  private void generate(String fixture, int rows, Path file) throws IOException {
    boolean mixed = fixture.equals("mixed");
    boolean large = fixture.equals("long");
    boolean varied = fixture.equals("varied");
    if (!mixed && !large && !varied && !fixture.equals("ascii"))
      throw new IllegalArgumentException(fixture);
    var ids = new BigIntVector("id", allocator);
    var values = new Float8Vector("value", allocator);
    var flags = new BitVector("flag", allocator);
    var labels = new VarCharVector("label", allocator);
    try (var root = VectorSchemaRoot.of(ids, values, flags, labels)) {
      root.allocateNew();
      String prefix = large ? "München-東京-😀".repeat(48) : mixed ? "café-東京-😀" : "alpha";
      for (int i = 0; i < rows; i++) {
        ids.setSafe(i, (long) (i - rows / 2) * 1000000007L);
        if (mixed && i % 4 == 0) values.setNull(i);
        else values.setSafe(i, -0.125 * i);
        if (mixed && i % 7 == 0) flags.setNull(i);
        else flags.setSafe(i, (i % 3 == 1) ? 1 : 0);
        if (varied) labels.setSafe(i, ArrowLabels.varied(i).getBytes(UTF_8));
        else if (mixed && i % 5 == 0) labels.setNull(i);
        else labels.setSafe(i, (i % 11 == 0 ? "" : prefix + i).getBytes(UTF_8));
      }
      root.setRowCount(rows);
      try (var out = Files.newOutputStream(file);
          var writer = new ArrowStreamWriter(root, null, out)) {
        writer.start();
        writer.writeBatch();
        writer.end();
      }
    }
  }

  private ArrowStreamReader reader(byte[] input) {
    var reader = new ArrowStreamReader(new Channel(input), allocator);
    if (validate) reader.setValidateBatches(true);
    if (reader.isValidateBatches() != validate)
      throw new AssertionError("Unexpected reader validation");
    return reader;
  }

  private static VectorSchemaRoot load(ArrowStreamReader reader, int rows) throws IOException {
    if (!reader.loadNextBatch()) throw new AssertionError("Missing Arrow batch");
    var root = reader.getVectorSchemaRoot();
    if (root.getRowCount() != rows || root.getFieldVectors().size() != 4)
      throw new AssertionError("Wrong batch dimensions");
    return root;
  }

  private long decode(byte[] input, int rows, boolean scan) throws IOException {
    try (var reader = reader(input)) {
      var root = load(reader, rows);
      var ids = (BigIntVector) root.getVector(0);
      long sum = Bench.project(ids.get(0), ids.get(rows / 3), ids.get(rows / 2), ids.get(rows - 1));
      if (scan) {
        var values = (Float8Vector) root.getVector(1);
        var flags = (BitVector) root.getVector(2);
        var labels = (VarCharVector) root.getVector(3);
        for (int i = 0; i < rows; i++) {
          sum =
              Bench.fold(
                  sum,
                  ids.get(i),
                  values.isNull(i) ? Bench.NULL : Double.doubleToRawLongBits(values.get(i)),
                  flags.isNull(i) ? Bench.NULL : flags.get(i),
                  labels.isNull(i) ? Bench.NULL : new String(labels.get(i), UTF_8).hashCode());
        }
      }
      if (reader.loadNextBatch() || reader.bytesRead() != input.length)
        throw new AssertionError("Unexpected stream tail");
      return sum;
    }
  }

  public static void main(String[] args) throws IOException {
    System.setProperty("arrow.allocation.manager.type", "Unsafe");
    try (var allocator = new RootAllocator(512L << 20)) {
      var stock = new Stock(allocator, args.length < 6 || args[5].equals("full"));
      if (args[0].equals("generate")) {
        stock.generate(args[1], Integer.parseInt(args[2]), Path.of(args[3]));
        return;
      }
      var bench = new Bench("stock", args);
      if (bench.encode()) {
        try (var reader = stock.reader(bench.input)) {
          var root = load(reader, bench.rows);
          bench.write(output -> encode(root, output));
        }
      } else {
        bench.read(() -> stock.decode(bench.input, bench.rows, bench.scan()));
      }
    }
  }
}
