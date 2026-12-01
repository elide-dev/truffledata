package example.jsonplans;

import com.sun.management.ThreadMXBean;
import dev.elide.truffledata.json.JsonDecoder;
import dev.elide.truffledata.json.JsonPlan;
import java.lang.management.ManagementFactory;
import java.util.Map;

final class PlanProbe {
  private static volatile byte[] calibration;

  static void run(JsonDecoder decoder, byte[] document) {
    var root = EventLayout.r0();
    var types = Map.of("R1", EventLayout.r1());
    var counter = (ThreadMXBean) ManagementFactory.getThreadMXBean();
    counter.setThreadAllocatedMemoryEnabled(true);
    long before = counter.getCurrentThreadAllocatedBytes();
    calibration = new byte[1024 * 1024];
    if (before < 0 || counter.getCurrentThreadAllocatedBytes() - before < calibration.length)
      throw new AssertionError("Allocation counter calibration failed");
    System.out.println("round,mode,ns_per_op,heap_bytes_per_op");
    for (int round = -2; round < 7; round++) {
      for (int offset = 0; offset < 4; offset++) {
        int mode = Math.floorMod(round + offset, 4);
        boolean reuse = mode >= 2;
        boolean prepared = (mode & 1) == 0;
        int iterations = 20000;
        long checksum = 0;
        long elapsed;
        long allocated;
        try (JsonPlan reusable =
            reuse ? (prepared ? Event.PLAN.bind(decoder) : decoder.compile(root, types)) : null) {
          allocated = counter.getCurrentThreadAllocatedBytes();
          long start = System.nanoTime();
          for (int i = 0; i < iterations; i++) {
            if (reuse) {
              try (var record = reusable.decode(document)) {
                checksum += record.longValue(0);
              }
            } else {
              try (var plan = prepared ? Event.PLAN.bind(decoder) : decoder.compile(root, types);
                  var record = plan.decode(document)) {
                checksum += record.longValue(0);
              }
            }
          }
          elapsed = System.nanoTime() - start;
          allocated = counter.getCurrentThreadAllocatedBytes() - allocated;
        }
        if (checksum != 42L * iterations) throw new AssertionError(checksum);
        if (round >= 0)
          System.out.printf(
              java.util.Locale.ROOT,
              "%d,%s-%s,%.1f,%.1f%n",
              round,
              reuse ? "reused" : "open",
              prepared ? "static" : "dynamic",
              elapsed / (double) iterations,
              allocated / (double) iterations);
      }
    }
  }
}
