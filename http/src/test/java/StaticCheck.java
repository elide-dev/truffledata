import dev.elide.truffledata.http.HttpParser;
import java.util.List;
import org.graalvm.nativeimage.c.CContext;
import org.graalvm.nativeimage.c.function.CFunction;

@CContext(StaticCheck.Headers.class)
class StaticCheck {
  public static class Headers implements CContext.Directives {
    public List<String> getLibraries() {
      return List.of("truffledata_http");
    }

    public List<String> getHeaderFiles() {
      return List.of("<td_http.h>");
    }
  }

  @CFunction("td_http_index_v1")
  static native int parse(long input, int len, int mode, long out, int capacity);

  public static void main(String[] args) {
    Check.verify(new HttpParser((b, n, m, o, c) -> parse(b.address(), n, m, o.address(), c)));
  }
}
