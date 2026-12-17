package dev.elide.truffledata.comparison;

import static java.nio.charset.StandardCharsets.UTF_8;

import com.sun.management.ThreadMXBean;
import dev.elide.truffledata.json.JsonMessage;
import dev.elide.truffledata.json.JsonSession;
import dev.elide.truffledata.json.JsonStreamOptions;
import java.lang.management.ManagementFactory;
import java.util.ArrayList;
import java.util.Arrays;
import org.jspecify.annotations.NullMarked;

/**
 * Exact-token UTF-8 serialization and NDJSON fragmentation. Each process times one operation on
 * rotating documents. Retained writes exclude decode. Round trips include validation and release.
 */
@NullMarked
public final class JsonIoComparison {
  static final int ROWS = 32;
  private static final int HEADER = 5;
  private static volatile byte[] calibration = new byte[0];

  private JsonIoComparison() {}

  enum Mode { SMOKE, THROUGHPUT, LATENCY }

  interface Batch {
    long run(int from, int to);
  }

  // Independent scalar control. Safe only after the whole input has been validated. Escaped
  // backslashes and quotes are consumed as pairs, so only unescaped quotes toggle string mode.
  private static int scan(byte[] input, byte[] output) {
    int at = HEADER;
    boolean quoted = false;
    for (int i = 0; i < input.length; i++) {
      byte b = input[i];
      if (!quoted && (b == ' ' || b == '\r' || b == '\n' || b == '\t')) continue;
      output[at++] = b;
      if (b == '"') quoted = !quoted;
      else if (b == '\\') output[at++] = input[++i];
    }
    return at - HEADER;
  }

  private static void check(byte[] expected, byte[] output, int count) {
    if (count != expected.length
        || !Arrays.equals(expected, 0, count, output, HEADER, HEADER + count))
      throw new AssertionError("Expected " + new String(expected, UTF_8)
          + " but got " + new String(output, HEADER, count, UTF_8));
    for (int i = 0; i < output.length; i++)
      if ((i < HEADER || i >= HEADER + count) && output[i] != -1)
        throw new AssertionError("Write outside the frame");
  }

  private static int compact(JsonMessage message, byte[] output) {
    return message.writeCompact(output, HEADER);
  }

  private static void exactTokens(JsonSession session) {
    for (String token : new String[] {
      "true", "null", "-0.00e+09", "1e999", "18446744073709551616", "[]", "{}",
      "\"comma, colon: space \\n \\t and \\u0020\"",
      "\"\\\\\\\"quoted\\\" \\/ \\b \\f \\r \\ud83d\\ude00 🍇\\\\\"",
      "{\"\\u0061\":[-0,1.2300E-5,false,null,{},[]],\"鍵\":\"é\"}"
    }) {
      byte[] expected = token.getBytes(UTF_8);
      byte[] input = (" \r\n " + token + "\t ").getBytes(UTF_8);
      try (var message = session.decode(input)) {
        for (int size : new int[] {expected.length, input.length}) {
          var output = new byte[HEADER + size];
          Arrays.fill(output, (byte) -1);
          check(expected, output, compact(message, output));
        }
        var control = new byte[HEADER + input.length];
        Arrays.fill(control, (byte) -1);
        check(expected, control, scan(input, control));
      }
    }
  }

  private static void encode(JsonSession session, String fixture, String engine, Mode mode) {
    boolean numeric = fixture.equals("numeric");
    if (!numeric && !fixture.equals("mixed")) throw new IllegalArgumentException(fixture);
    boolean write = engine.equals("write"), scan = engine.equals("scan");
    boolean roundtrip = engine.equals("roundtrip");
    if (!write && !scan && !roundtrip && !engine.equals("validate-scan"))
      throw new IllegalArgumentException(engine);
    byte[][] inputs = new byte[ROWS][], outputs = new byte[ROWS][], expected = new byte[ROWS][];
    var messages = new ArrayList<JsonMessage>(ROWS);
    int bytes = 0;
    long checksum = 0;
    try {
      for (int i = 0; i < ROWS; i++) {
        var payload = numeric ? JsonFixture.numericDocument(i) : JsonFixture.document(i);
        String body = new String(payload, UTF_8);
        inputs[i] = ("{\n  \"seq\" : " + i + ",\r\n  \"data\" : " + body + "\n}\n").getBytes(UTF_8);
        expected[i] = ("{\"seq\":" + i + ",\"data\":" + body + "}").getBytes(UTF_8);
        outputs[i] = new byte[HEADER + inputs[i].length];
        Arrays.fill(outputs[i], (byte) -1);
        if (write) messages.add(session.decode(inputs[i]));
        if (scan) session.validate(inputs[i]);
        bytes += inputs[i].length;
        checksum += expected[i].length + expected[i][expected[i].length / 2];
      }
      measure(fixture, engine, bytes, checksum, mode, (from, to) -> {
        long sum = 0;
        for (int i = from; i < to; i++) {
          int n;
          if (write) n = compact(messages.get(i), outputs[i]);
          else if (roundtrip) {
            try (var message = session.decode(inputs[i])) {
              n = compact(message, outputs[i]);
            }
          } else {
            if (!scan) session.validate(inputs[i]);
            n = scan(inputs[i], outputs[i]);
          }
          sum += n + outputs[i][HEADER + n / 2];
        }
        return sum;
      });
      for (int i = 0; i < ROWS; i++) check(expected[i], outputs[i], expected[i].length);
    } finally {
      messages.forEach(JsonMessage::close);
    }
  }

  private static void stream(JsonSession session, int chunk, Mode mode) {
    byte[] input = JsonFixture.ndjson(ROWS);
    var sink = new JsonFixture.CountingSink();
    long checksum = 0;
    for (int i = 0; i < ROWS; i++) checksum = 31 * checksum + JsonFixture.walkChecksum(i);
    try (var stream = session.stream(JsonStreamOptions.DEFAULT)) {
      measure("ndjson", "stream-" + chunk, input.length, checksum, mode, (from, to) -> {
        long sum = 0, first = stream.documents();
        for (int at = 0; at < input.length; ) {
          int fed = stream.feed(input, at, Math.min(chunk, input.length - at));
          if (fed == 0) throw new AssertionError("Stream stalled");
          at += fed;
          while (stream.next(sink)) {
            sum = 31 * sum + sink.sum;
            sink.sum = 0;
          }
        }
        if (stream.documents() != first + ROWS) throw new AssertionError("Wrong stream length");
        return sum;
      });
      stream.finish();
      if (stream.next(sink) || stream.truncatedBytes() != 0) throw new AssertionError("Stream tail");
    }
  }

  static void measure(String fixture, String engine, int bytes, long expected,
      Mode mode, Batch batch) {
    if (batch.run(0, ROWS) != expected) throw new AssertionError(engine);
    if (mode == Mode.SMOKE) return;
    String header = "{\"fixture\":\"" + fixture + "\",\"engine\":\"" + engine
        + "\",\"rows\":" + ROWS + ",\"utf8_bytes\":" + bytes + ",\"checksum\":" + expected;
    if (mode == Mode.LATENCY) {
      latency(header, fixture.equals("ndjson") ? ROWS : 1, expected, batch);
      return;
    }
    var counter = (ThreadMXBean) ManagementFactory.getThreadMXBean();
    counter.setThreadAllocatedMemoryEnabled(true);
    long thread = Thread.currentThread().threadId();
    long before = counter.getThreadAllocatedBytes(thread);
    calibration = new byte[1 << 20];
    if (before < 0 || counter.getThreadAllocatedBytes(thread) - before < calibration.length)
      throw new AssertionError("Allocation counter unavailable");
    int batches = Math.clamp((2 << 20) / bytes, 8, 256);
    double[] time = new double[5], heap = new double[5];
    for (int r = -4; r < time.length; r++) {
      before = counter.getThreadAllocatedBytes(thread);
      long start = System.nanoTime();
      long sum = 0;
      for (int n = 0; n < batches; n++) sum += batch.run(0, ROWS);
      long elapsed = System.nanoTime() - start;
      long allocated = counter.getThreadAllocatedBytes(thread) - before;
      if (sum != expected * batches) throw new AssertionError(engine);
      if (r < 0) continue;
      time[r] = (double) elapsed / (batches * ROWS);
      heap[r] = (double) allocated / (batches * ROWS);
    }
    System.out.println(header + ",\"ns_per_row\":" + Arrays.toString(time)
        + ",\"heap_bytes_per_row\":" + Arrays.toString(heap) + "}");
  }

  // Separate process. Timers and any GC pauses are included. One stream observation is a
  // complete feed/drain of the 32-document buffer, since fragments cross document boundaries.
  private static void latency(String header, int documents, long expected, Batch batch) {
    for (int i = 0; i < 64; i++)
      if (batch.run(0, ROWS) != expected) throw new AssertionError("Latency warmup");
    long[] samples = new long[4096];
    long sum = 0;
    for (int i = 0; i < samples.length; i++) {
      int first = (i * documents) % ROWS;
      long start = System.nanoTime();
      long result = batch.run(first, first + documents);
      samples[i] = System.nanoTime() - start;
      sum += result;
    }
    if (sum != expected * (samples.length * documents / ROWS))
      throw new AssertionError("Latency checksum");
    Arrays.sort(samples);
    System.out.println(header + ",\"documents_per_observation\":" + documents
        + ",\"observations\":" + samples.length + ",\"p50\":" + samples[2047]
        + ",\"p95\":" + samples[3891] + ",\"p99\":" + samples[4055] + "}");
  }

  static void smoke(JsonSession session) {
    exactTokens(session);
    for (String fixture : new String[] {"mixed", "numeric"})
      for (String engine : new String[] {"write", "scan", "roundtrip", "validate-scan"})
        encode(session, fixture, engine, Mode.SMOKE);
    inputSmoke(session);
  }

  private static void inputSmoke(JsonSession session) {
    JsonIoInput.smoke(session);
    for (int size : new int[] {16384, 1460, 61, 1}) stream(session, size, Mode.SMOKE);
  }

  public static void main(String[] args) {
    boolean latency = args.length == 3 && args[2].equals("--latency");
    Mode mode = latency ? Mode.LATENCY : Mode.THROUGHPUT;
    try (var session = JsonSession.open()) {
      if (args.length == 1 && args[0].equals("--smoke")) smoke(session);
      else if (args.length == 1 && args[0].equals("--input-smoke")) inputSmoke(session);
      else if (args.length != 2 && !latency)
        throw new IllegalArgumentException("Expected fixture and operation");
      else if (args[0].equals("ndjson")) stream(session, Integer.parseInt(args[1]), mode);
      else if (args[0].equals("mixed") || args[0].equals("numeric"))
        encode(session, args[0], args[1], mode);
      else JsonIoInput.run(session, args[0], args[1], mode);
    }
  }
}
