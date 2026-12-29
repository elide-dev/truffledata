import static java.lang.foreign.ValueLayout.*;

import java.lang.foreign.*;
import java.nio.file.*;
import java.util.*;
import org.graalvm.nativeimage.c.CContext;
import org.graalvm.nativeimage.c.function.CFunction;

@CContext(StaticProbe.Headers.class)
class StaticProbe {
  public static class Headers implements CContext.Directives {
    public List<String> getLibraries() {
      return List.of("head_probe");
    }

    public List<String> getHeaderFiles() {
      return List.of("<probe.h>");
    }
  }

  @CFunction("bench")
  static native long bench(int i, long ptr, int length, int step);

  static volatile long result;
  static final String[] names = {
    "incremental",
    "reparse",
    "httparse",
    "inc25",
    "re24",
    "batch",
    "peek",
    "h2",
    "httparse",
    "batch",
    "frame"
  };

  static long run(int i, MemorySegment b, int len, int step, int count) throws Throwable {
    long sum = 0;
    long t = System.nanoTime();
    for (int n = 0; n < count; n++) sum += bench(i, b.address(), len, step);
    result = sum;
    return System.nanoTime() - t;
  }

  public static void main(String[] args) throws Throwable {
    try (var arena = Arena.ofConfined();
        var inputs = Files.list(Path.of("inputs"))) {
      var files = new ArrayList<>(inputs.sorted().toList());
      files.add(Path.of("data-9"));
      for (var file : files) {
        String name = file.getFileName().toString();
        int step = Integer.parseInt(name.split("-")[1]);
        boolean h = name.equals("data-9");
        byte[] bytes = h ? new byte[] {0, 0, 16, 0, 1, 0, 0, 0, 3} : Files.readAllBytes(file);
        var b = arena.allocateFrom(JAVA_BYTE, bytes);
        boolean client = name.startsWith("response") || name.startsWith("large");
        int[] variants =
            h ? new int[] {6, 7, 10} : client ? new int[] {8, 9} : new int[] {0, 1, 2, 3, 4, 5};
        int k = variants.length;
        int[] ns = new int[k];
        for (int j = 0; j < k; j++) {
          int n = 1;
          while (run(variants[j], b, bytes.length, step, n) < 4000000L) n *= 2;
          if (h && result != n * ((16L << 32) | (1L << 31) | 3L)) throw new AssertionError();
          ns[j] = n;
        }
        for (int r = 0; r < 24; r++)
          for (int j = 0; j < k; j++) {
            int i = (r / 2 + (r % 2 == 0 ? j : k - 1 - j)) % k;
            long elapsed = run(variants[i], b, bytes.length, step, ns[i]);
            System.out.println(
                name + "," + r + "," + names[variants[i]] + "," + ((double) elapsed / ns[i]));
          }
      }
    }
  }
}
