package dev.elide.truffledata.bench;

import com.sun.management.ThreadMXBean;
import dev.elide.truffledata.bench.plans.PlanWorkload;
import java.lang.management.ManagementFactory;
import java.util.List;
import java.util.Locale;
import org.graalvm.nativeimage.ImageInfo;
import org.graalvm.polyglot.Context;

/** Wall time and Java heap allocation on identical, checksum-checked inputs. */
public final class PlanMeasurement {
  private static volatile byte[] calibration = new byte[0];

  public static void main(String[] args) throws Exception {
    boolean smoke = args.length == 1 && args[0].equals("--smoke");
    boolean jit = args.length == 1 && args[0].equals("--jit");
    if (!smoke && !jit && !(args.length == 1 && args[0].equals("--aot")))
      throw new IllegalArgumentException("Expected --smoke, --aot or --jit");
    try (var context =
        Context.newBuilder("td-bench")
            .allowExperimentalOptions(true)
            .option("engine.Compilation", Boolean.toString(jit))
            .option("engine.BackgroundCompilation", "false")
            .option("engine.SingleTierCompilationThreshold", "100")
            .option("engine.MultiTier", "false")
            .option("engine.CompilationFailureAction", "Throw")
            .build()) {
      context.initialize("td-bench");
      context.enter();
      try {
        var formats =
            ImageInfo.inImageRuntimeCode()
                ? PlanWorkload.FORMATS
                : List.of("yaml", "protobuf", "capnp", "bebop", "csv");
        var counter = (ThreadMXBean) ManagementFactory.getThreadMXBean();
        if (!smoke) {
          counter.setThreadAllocatedMemoryEnabled(true);
          long initial = counter.getCurrentThreadAllocatedBytes();
          calibration = new byte[1 << 20];
          if (initial < 0
              || counter.getCurrentThreadAllocatedBytes() - initial < calibration.length)
            throw new AssertionError("Allocation counter calibration failed");
          System.out.println("format,stage,guest_compiled,round,rows,elapsed_ns,heap_bytes");
        }
        for (String format : formats) {
          try (var workload = new PlanWorkload(format, BenchmarkLanguage.current().language())) {
            if (smoke) workload.checkInputs();
            for (boolean ingest : new boolean[] {true, false}) {
              for (int i = 0; i < (smoke ? 1 : 16); i++) workload.run(ingest);
              if (workload.compiled() != jit)
                throw new AssertionError("Compilation state: " + format);
              if (smoke) continue;
              for (int round = 0; round < 7; round++) {
                int batches = ingest ? 32 : 256;
                long bytes = counter.getCurrentThreadAllocatedBytes();
                long start = System.nanoTime();
                for (int i = 0; i < batches; i++) workload.run(ingest);
                long elapsed = System.nanoTime() - start;
                bytes = counter.getCurrentThreadAllocatedBytes() - bytes;
                int rows = batches * PlanWorkload.ROWS;
                System.out.printf(
                    Locale.ROOT,
                    "%s,%s,%s,%d,%d,%d,%d%n",
                    format,
                    ingest ? "decode-read" : "retained-read",
                    jit,
                    round,
                    rows,
                    elapsed,
                    bytes);
              }
            }
          }
        }
      } finally {
        context.leave();
      }
    }
  }
}
