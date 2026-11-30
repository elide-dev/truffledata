package example.staticplans;

import com.sun.management.ThreadMXBean;
import dev.elide.truffledata.rkyv.SvmRkyv;
import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.lang.foreign.ValueLayout;
import java.lang.management.ManagementFactory;
import java.nio.ByteBuffer;
import java.nio.ByteOrder;
import java.nio.channels.Channels;
import org.capnproto.MessageBuilder;
import org.capnproto.Serialize;

/** Single-host Native Image probe. Both halves of each pair consume the same fields and frames. */
final class BorrowProbe {
  private static volatile long observed;

  private static volatile byte[] calibration;

  static void run() throws Exception {
    var counter = (ThreadMXBean) ManagementFactory.getThreadMXBean();
    counter.setThreadAllocatedMemoryEnabled(true);
    long before = counter.getCurrentThreadAllocatedBytes();
    calibration = new byte[1024 * 1024];
    if (before < 0 || counter.getCurrentThreadAllocatedBytes() - before < calibration.length)
      throw new AssertionError("Allocation counter failed calibration");
    calibration = null;
    var archive = ByteBuffer.allocate(4096 + 8).order(ByteOrder.LITTLE_ENDIAN);
    for (int i = 0; i < 1024; i++) archive.putInt(i);
    archive.putInt(-4096).putInt(1024);
    var backend = new SvmRkyv();
    var message = new MessageBuilder();
    var root = message.initRoot(SampleSchema.Sample.factory);
    root.setId(42);
    root.setPayload(new byte[4096]);
    var output = new ByteArrayOutputStream();
    Serialize.write(Channels.newChannel(output), message);
    var frame = ByteBuffer.wrap(output.toByteArray());
    for (int round = -2; round < 7; round++) {
      for (int half = 0; half < 2; half++) {
        boolean borrow = ((round + half) & 1) == 0;
        long allocated = counter.getCurrentThreadAllocatedBytes();
        long dense = numbers(backend, archive.array(), borrow, false, 4096);
        long denseBytes = counter.getCurrentThreadAllocatedBytes() - allocated;
        allocated = counter.getCurrentThreadAllocatedBytes();
        long sparse = numbers(backend, archive.array(), borrow, true, 4096);
        long sparseBytes = counter.getCurrentThreadAllocatedBytes() - allocated;
        allocated = counter.getCurrentThreadAllocatedBytes();
        long capnp = sample(frame, borrow, 65536);
        long capnpBytes = counter.getCurrentThreadAllocatedBytes() - allocated;
        if (round >= 0)
          System.out.printf(
              java.util.Locale.ROOT,
              "%d,%s,%.1f,%.1f,%.1f,%.1f,%.1f,%.1f%n",
              round,
              borrow ? "borrow" : "reference",
              dense / 4096.0,
              denseBytes / 4096.0,
              sparse / 4096.0,
              sparseBytes / 4096.0,
              capnp / 65536.0,
              capnpBytes / 65536.0);
      }
    }
  }

  private static long numbers(
      SvmRkyv backend, byte[] archive, boolean borrow, boolean sparse, int count) {
    long sum = 0;
    long start = System.nanoTime();
    for (int rep = 0; rep < count; rep++) {
      var view = backend.borrow(Numbers.PLAN, archive, 0, archive.length);
      if (borrow) {
        if (sparse) sum += view.get(0) + view.get(255) + view.get(511) + view.get(1023);
        else sum += view.reduce(0L, Long::sum);
      } else {
        var copy =
            view.bytes().toArray(ValueLayout.JAVA_INT_UNALIGNED.withOrder(ByteOrder.LITTLE_ENDIAN));
        if (sparse)
          sum +=
              Integer.toUnsignedLong(copy[0])
                  + Integer.toUnsignedLong(copy[255])
                  + Integer.toUnsignedLong(copy[511])
                  + Integer.toUnsignedLong(copy[1023]);
        else for (int value : copy) sum += Integer.toUnsignedLong(value);
      }
    }
    long elapsed = System.nanoTime() - start;
    if (sum != (long) count * (sparse ? 255 + 511 + 1023 : 1023 * 512))
      throw new AssertionError(sum);
    observed = sum;
    return elapsed;
  }

  private static long sample(ByteBuffer frame, boolean borrow, int count) throws IOException {
    long sum = 0;
    long start = System.nanoTime();
    for (int rep = 0; rep < count; rep++) {
      var reader =
          borrow
              ? Sample.PLAN.borrow(frame)
              : Serialize.read(frame.duplicate()).getRoot(SampleSchema.Sample.factory);
      sum += reader.getId() + reader.getPayload().size();
    }
    long elapsed = System.nanoTime() - start;
    if (sum != (long) count * (4096 + 42)) throw new AssertionError(sum);
    observed = sum;
    return elapsed;
  }
}
