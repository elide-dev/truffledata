package dev.elide.truffledata.comparison;

import com.google.protobuf.CodedOutputStream;
import com.google.protobuf.Int32Value;
import com.google.protobuf.Type;
import com.sun.management.ThreadMXBean;
import dev.elide.truffledata.Limits;
import dev.elide.truffledata.generated.ComparisonContracts;
import dev.elide.truffledata.protobuf.*;
import java.lang.management.ManagementFactory;
import java.nio.ByteBuffer;
import java.util.Arrays;
import java.util.Locale;
import org.graalvm.polyglot.Context;
import org.graalvm.polyglot.HostAccess;
import org.jspecify.annotations.NullMarked;

/** Payload operations on pre-existing transport windows. Run one cell per fresh process. */
@NullMarked
public final class RpcComparison {
  private static volatile Object retained = new Object();

  interface Operation {
    int run() throws Exception;
  }

  private static Operation fixture(String name, Context context) {
    var model = ComparisonContracts.create(null, Limits.DEFAULT, 16, 1 << 20);
    var plan = model.type("google.protobuf.Int32Value");
    byte[] wire = Int32Value.of(42).toByteArray();
    if (name.endsWith("-unknown")) {
      wire = Arrays.copyOf(wire, 65542);
      // Field 2, length 65536.
      wire[2] = 18;
      wire[3] = (byte) 128;
      wire[4] = (byte) 128;
      wire[5] = 4;
    }
    var input = ByteBuffer.allocateDirect(wire.length + 1).position(1).put(wire).flip().position(1);
    var output = ByteBuffer.allocateDirect(8192);
    byte[] heap = wire;
    var type = model.type("google.protobuf.Type");
    var record =
        Type.newBuilder()
            .setName("hello 🌎")
            .addOneofs("first")
            .addOneofs("second")
            .setSourceContext(
                com.google.protobuf.SourceContext.newBuilder().setFileName("file.proto"))
            .build();
    byte[] expected = record.toByteArray();
    var row = type.decode(expected);
    if (name.endsWith("-write")) {
      if (type.encodeInto(row, output) != expected.length
          || !output.flip().equals(ByteBuffer.wrap(expected)))
        throw new AssertionError("wire mismatch");
    }
    return switch (name) {
      case "stock-heap", "stock-heap-unknown" ->
          () -> {
            var parsed = Int32Value.parseFrom(heap);
            retained = parsed;
            return parsed.getValue();
          };
      case "td-heap", "td-heap-unknown" ->
          () -> {
            var parsed = plan.decode(heap);
            retained = parsed;
            return (int) parsed.getLong(0);
          };
      case "stock-direct", "stock-direct-unknown" ->
          () -> {
            var parsed = Int32Value.parseFrom(input);
            retained = parsed;
            return parsed.getValue();
          };
      case "td-direct", "td-direct-unknown" ->
          () -> {
            var parsed = plan.decode(input);
            retained = parsed;
            return (int) parsed.getLong(0);
          };
      case "stock-write" ->
          () -> {
            int n = record.getSerializedSize();
            var stream = CodedOutputStream.newInstance(output.clear().limit(n));
            record.writeTo(stream);
            stream.flush();
            if (output.position() != expected.length) throw new AssertionError();
            return 42;
          };
      case "td-write" ->
          () -> {
            int n = type.encodedSize(row);
            if (type.encodeInto(row, output.clear().limit(n)) != expected.length)
              throw new AssertionError();
            return 42;
          };
      case "js-reply" -> {
        var handler = context.eval("js", "r => ({value: r.value + 1})");
        var method = new RpcPlan.Method("Call", plan, plan, false, false);
        yield () -> {
          var reply =
              method.dispatch(
                  plan.decode(input),
                  r ->
                      RpcReply.snapshot(
                          plan,
                          handler.execute(dev.elide.truffledata.truffle.TruffleData.guest(r))));
          int n = plan.encodedSize(reply);
          if (plan.encodeInto(reply, output.clear().limit(n)) != 2 || output.get(0) != 8)
            throw new AssertionError();
          return output.get(1) - 1;
        };
      }
      default -> throw new IllegalArgumentException(name);
    };
  }

  public static void main(String[] args) throws Exception {
    boolean smoke = args[0].equals("--smoke");
    try (var context = Context.newBuilder().allowHostAccess(HostAccess.NONE).build()) {
      String[] names =
          smoke
              ? new String[] {
                "stock-heap",
                "td-heap",
                "stock-direct",
                "td-direct",
                "stock-heap-unknown",
                "td-heap-unknown",
                "stock-direct-unknown",
                "td-direct-unknown",
                "stock-write",
                "td-write",
                "js-reply"
              }
              : args;
      for (var name : names) {
        long start = System.nanoTime();
        var op = fixture(name, context);
        if (op.run() != 42) throw new AssertionError(name);
        long setup = System.nanoTime() - start;
        if (smoke) continue;
        var bean = (ThreadMXBean) ManagementFactory.getThreadMXBean();
        bean.setThreadAllocatedMemoryEnabled(true);
        long thread = Thread.currentThread().threadId();
        int iterations = name.endsWith("-unknown") ? 128 : 8192;
        long[] times = new long[9];
        long[] allocations = new long[9];
        for (int r = -8; r < times.length; r++) {
          long before = bean.getThreadAllocatedBytes(thread);
          long then = System.nanoTime();
          int checksum = 0;
          for (int i = 0; i < iterations; i++) checksum += op.run();
          long elapsed = System.nanoTime() - then;
          long bytes = bean.getThreadAllocatedBytes(thread) - before;
          if (checksum != 42 * iterations) throw new AssertionError(name);
          if (r >= 0) {
            times[r] = elapsed;
            allocations[r] = bytes;
          }
        }
        // Separately time individual calls, including timer overhead and any GC pauses.
        long[] latency = new long[4096];
        for (int i = 0; i < latency.length; i++) {
          long then = System.nanoTime();
          if (op.run() != 42) throw new AssertionError(name);
          latency[i] = System.nanoTime() - then;
        }
        Arrays.sort(times);
        Arrays.sort(allocations);
        Arrays.sort(latency);
        System.out.printf(
            Locale.ROOT,
            "{\"engine\":\"%s\",\"setup_ns\":%d,\"ns\":%.3f,\"heap\":%.3f,"
                + "\"p50\":%d,\"p95\":%d,\"p99\":%d}%n",
            name,
            setup,
            (double) times[4] / iterations,
            (double) allocations[4] / iterations,
            latency[2047],
            latency[3891],
            latency[4055]);
      }
    }
  }
}
