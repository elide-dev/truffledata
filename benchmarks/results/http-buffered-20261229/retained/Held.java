import java.util.List;
import org.graalvm.nativeimage.c.CContext;
import org.graalvm.nativeimage.c.function.CFunction;

@CContext(Held.Headers.class)
class Held {
  public static class Headers implements CContext.Directives {
    public List<String> getLibraries() {
      return List.of("head_probe");
    }

    public List<String> getHeaderFiles() {
      return List.of("<probe.h>");
    }
  }

  @CFunction("td_held")
  static native int held(int reader, int step);

  public static void main(String[] args) {
    if (args.length != 2)
      throw new IllegalArgumentException("held-image td-owning|td-detached|httparse-u16|td-packed 8|32|1821");
    int reader = List.of("td-owning", "td-detached", "httparse-u16", "td-packed").indexOf(args[0]);
    int step = Integer.parseInt(args[1]);
    if (reader < 0 || (step != 8 && step != 32 && step != 1821))
      throw new IllegalArgumentException("Unknown reader or fragment size");
    if (held(reader, step) != 4096) throw new AssertionError("Incomplete held-head check");
  }
}
