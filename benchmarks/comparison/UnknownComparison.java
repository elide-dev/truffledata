package dev.elide.truffledata.comparison;

import com.google.protobuf.CodedOutputStream;
import com.google.protobuf.Type;
import com.sun.management.ThreadMXBean;
import dev.elide.truffledata.protobuf.ProtoRow;
import dev.elide.truffledata.protobuf.SlabMessage;
import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.lang.management.ManagementFactory;
import java.util.Arrays;
import java.util.Locale;
import org.graalvm.nativeimage.ImageInfo;
import org.jspecify.annotations.NullMarked;

/** Owning byte[] decodes for #38. Each process measures one engine and one four-message batch. */
@NullMarked
public final class UnknownComparison {
  private static volatile Object retained = new Object();

  private static byte[] wire(String fixture, int i, boolean ordered) throws IOException {
    byte[] payload = new byte[65536];
    for (int j = 0; j < payload.length; j++) payload[j] = (byte) (i + j);
    var bytes = new ByteArrayOutputStream();
    var out = CodedOutputStream.newInstance(bytes);
    boolean split = fixture.equals("interleaved");
    out.writeString(1, "example.Message" + i);
    if (split && !ordered) out.writeByteArray(100, payload, 0, 32768);
    out.writeString(3, "oneof_" + i);
    if (split && !ordered) out.writeByteArray(101, payload, 32768, 32768);
    out.writeEnum(6, 1);
    if (split && ordered) {
      out.writeByteArray(100, payload, 0, 32768);
      out.writeByteArray(101, payload, 32768, 32768);
    }
    if (fixture.equals("64k")) out.writeByteArray(100, payload);
    out.flush();
    return bytes.toByteArray();
  }

  private static Object decode(String engine, byte[] wire) throws IOException {
    return switch (engine) {
      case "stock" -> Type.parseFrom(wire);
      case "row" -> MessagePlan.PLAN.decode(wire);
      case "slab" -> MessagePlan.PLAN.decodeSlab(wire);
      default -> throw new IllegalArgumentException(engine);
    };
  }

  // Materialization, re-encoding and the input ownership check are outside every sample.
  private static byte[] encode(Object result) {
    if (result instanceof Type stock) return stock.toByteArray();
    if (result instanceof ProtoRow row) return MessagePlan.PLAN.encode(row);
    return ((SlabMessage) result).encode();
  }

  private static void run(String engine, byte[][] inputs, int batches) throws IOException {
    for (int n = 0; n < batches; n++)
      for (byte[] input : inputs) retained = decode(engine, input);
  }

  public static void main(String[] args) throws IOException {
    if (args.length != 2) throw new IllegalArgumentException("stock|row|slab ordinary|64k|interleaved");
    String engine = args[0], fixture = args[1];
    int batches = switch (fixture) {
      case "ordinary" -> 4096;
      case "64k", "interleaved" -> 64;
      default -> throw new IllegalArgumentException(fixture);
    };
    byte[][] inputs = new byte[4][];
    int bytes = 0, checksum = 0;
    for (int i = 0; i < inputs.length; i++) {
      inputs[i] = wire(fixture, i, false);
      bytes += inputs[i].length;
      byte[] copy = inputs[i].clone();
      Object result = decode(engine, copy);
      Arrays.fill(copy, (byte) 0);
      byte[] output = encode(result);
      if (!Arrays.equals(output, wire(fixture, i, true))) throw new AssertionError("Round trip");
      checksum = 31 * checksum + Arrays.hashCode(output);
    }

    var counter = (ThreadMXBean) ManagementFactory.getThreadMXBean();
    if (!counter.isThreadAllocatedMemorySupported()) throw new AssertionError("Allocation counter");
    counter.setThreadAllocatedMemoryEnabled(true);
    long thread = Thread.currentThread().threadId();
    long before = counter.getThreadAllocatedBytes(thread);
    retained = new byte[1 << 20];
    if (before < 0 || counter.getThreadAllocatedBytes(thread) - before < 1 << 20)
      throw new AssertionError("Allocation calibration");
    long until = System.nanoTime() + 500_000_000L;
    do {
      run(engine, inputs, batches);
    } while (System.nanoTime() - until < 0);

    double[] ns = new double[7], heap = new double[7];
    for (int sample = 0; sample < ns.length; sample++) {
      before = counter.getThreadAllocatedBytes(thread);
      long start = System.nanoTime();
      run(engine, inputs, batches);
      ns[sample] = (double) (System.nanoTime() - start) / batches;
      heap[sample] = (double) (counter.getThreadAllocatedBytes(thread) - before) / batches;
    }
    System.out.printf(Locale.ROOT,
        "{\"runtime\":\"%s\",\"engine\":\"%s\",\"fixture\":\"%s\",\"rows\":%d,\"batches\":%d,"
            + "\"input_bytes_per_batch\":%d,\"checksum\":%d,\"ns_per_batch\":%s,\"heap_bytes_per_batch\":%s}%n",
        ImageInfo.inImageRuntimeCode() ? "svm" : "jvm", engine, fixture, inputs.length, batches,
        bytes, checksum, Arrays.toString(ns), Arrays.toString(heap));
  }
}
