package dev.elide.truffledata.comparison.arrow;

import com.sun.management.ThreadMXBean;
import java.io.IOException;
import java.lang.management.ManagementFactory;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.Arrays;

/** Common harness for two independent single-codec images. */
final class Bench {
  static final long NULL = 0x4e554c4c4e554c4cL;
  private static volatile byte[] calibration;
  private final String engine;
  private final String stage;
  private final int iterations;
  private final Path destination;
  final byte[] input;
  final int rows;

  Bench(String engine, String[] args) throws IOException {
    this.engine = engine;
    stage = args[0];
    rows = Integer.parseInt(args[1]);
    input = Files.readAllBytes(Path.of(args[2]));
    iterations = Integer.parseInt(args[3]);
    destination = Path.of(args[4]);
    if (rows <= 0 || iterations < 0 || !(encode() || scan() || stage.equals("decode")))
      throw new IllegalArgumentException("Expected stage, rows, input, iterations and output");
  }

  boolean encode() {
    return stage.equals("encode");
  }

  boolean scan() {
    return stage.equals("scan");
  }

  static long project(long a, long b, long c, long d) {
    return ((31 * a + b) * 31 + c) * 31 + d;
  }

  static long fold(long sum, long id, long value, long flag, long label) {
    return Long.rotateLeft(sum ^ id, 13) + Long.rotateLeft(value, 9) + flag * 31 + label;
  }

  interface Operation {
    long run() throws IOException;
  }

  interface Encoder {
    int run(byte[] output) throws IOException;
  }

  void read(Operation op) throws IOException {
    measure(op, op.run(), 0);
  }

  void write(Encoder encoder) throws IOException {
    byte[] out = new byte[Math.addExact(input.length, 8192)];
    int size = encoder.run(out);
    if (size < 8 || size > out.length) throw new AssertionError("Invalid encoded size");
    measure(
        () -> {
          int written = encoder.run(out);
          if (written != size) throw new AssertionError("Encoded size changed");
          return out[written / 2] + (long) written;
        },
        out[size / 2] + (long) size,
        size);
    // Independently read by both images outside the measurement process.
    try (var stream = Files.newOutputStream(destination)) {
      stream.write(out, 0, size);
    }
  }

  private void measure(Operation operation, long expected, int outputBytes) throws IOException {
    int windows = iterations == 0 ? 0 : 5;
    long[] nanos = new long[windows];
    long[] heap = new long[windows];
    if (iterations > 0) {
      var counter = (ThreadMXBean) ManagementFactory.getThreadMXBean();
      counter.setThreadAllocatedMemoryEnabled(true);
      long thread = Thread.currentThread().threadId();
      long base = counter.getThreadAllocatedBytes(thread);
      calibration = new byte[65536];
      if (base < 0 || counter.getThreadAllocatedBytes(thread) - base < calibration.length)
        throw new AssertionError("Java heap counter unavailable");
      for (int round = -3; round < windows; round++) {
        long sum = 0;
        long before = counter.getThreadAllocatedBytes(thread);
        long start = System.nanoTime();
        for (int i = 0; i < iterations; i++) sum += operation.run();
        long elapsed = System.nanoTime() - start;
        long allocated = counter.getThreadAllocatedBytes(thread) - before;
        if (sum != expected * iterations) throw new AssertionError("Unstable checksum");
        if (round >= 0) {
          nanos[round] = elapsed;
          heap[round] = allocated;
        }
      }
    }
    System.out.println(
        "{\"engine\":\""
            + engine
            + "\",\"stage\":\""
            + stage
            + "\",\"rows\":"
            + rows
            + ",\"input_bytes\":"
            + input.length
            + ",\"output_bytes\":"
            + outputBytes
            + ",\"iterations\":"
            + iterations
            + ",\"checksum\":"
            + expected
            + ",\"elapsed_ns\":"
            + Arrays.toString(nanos)
            + ",\"heap_bytes\":"
            + Arrays.toString(heap)
            + "}");
  }
}
