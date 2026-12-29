package dev.elide.truffledata.comparison;

import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardOpenOption;

/** Single-process fixed-work measurement, optionally gated by Linux perf stat --control. */
public final class FixedWork {
  private FixedWork() {}

  public static void start() throws IOException {
    command("enable\n");
  }

  public static void stop() throws IOException {
    command("disable\n");
  }

  private static void command(String message) throws IOException {
    String directory = System.getenv("TD_PERF_DIR");
    if (directory == null) return;
    try (OutputStream control =
            Files.newOutputStream(Path.of(directory, "ctl"), StandardOpenOption.WRITE);
        InputStream ack = Files.newInputStream(Path.of(directory, "ack"))) {
      control.write(message.getBytes(StandardCharsets.US_ASCII));
      control.flush();
      // Linux perf writes "ack\n" with an optional trailing NUL as one pipe write.
      byte[] reply = new byte[16];
      int n = ack.read(reply);
      if (n < 4 || !new String(reply, 0, 4, StandardCharsets.US_ASCII).equals("ack\n"))
        throw new IOException("Missing perf acknowledgement");
    }
  }

  interface Batch {
    void run(int count) throws Exception;
  }

  static void measure(String name, String engine, int batches, int rows, long checksum, Batch batch)
      throws Exception {
    if (batches <= 0) throw new IllegalArgumentException("Expected positive batch count");
    batch.run(Math.max(1, batches / 10));
    long elapsed;
    start();
    try {
      long from = System.nanoTime();
      batch.run(batches);
      elapsed = System.nanoTime() - from;
    } finally {
      stop();
    }
    System.out.printf(
        java.util.Locale.ROOT,
        "{\"case\":\"%s\",\"engine\":\"%s\",\"count\":%d,\"elapsed_ns\":%d,\"checksum\":%d}%n",
        name, engine, (long) batches * rows, elapsed, checksum);
  }
}
