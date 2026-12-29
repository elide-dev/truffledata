import static java.nio.charset.StandardCharsets.ISO_8859_1;

import dev.elide.truffledata.http.*;
import java.lang.foreign.Arena;
import java.nio.ByteBuffer;
import java.nio.file.Path;
import java.util.List;

class Check {
  public static void main(String[] args) {
    try (var arena = Arena.ofConfined()) {
      verify(HttpParser.load(Path.of(args[0]), arena));
    }
  }

  static void verify(HttpParser p) {
    var b =
        ByteBuffer.wrap(" GET /path HTTP/1.1\r\nX: one\r\nx: two\r\n\r\nbody".getBytes(ISO_8859_1));
    b.position(1);
    var h = p.head(b, HttpParser.Kind.REQUEST).orElseThrow();
    if (b.remaining() != 4 || !h.line().equals(new HttpHead.Request("GET", "/path")))
      throw new AssertionError();
    b.put(5, (byte) 'x');
    if (!h.headers().allValues("X").equals(List.of("one", "two"))
        || HttpHead.fields(h.headers()).size() != 2) throw new AssertionError();
    var request =
        java.net.http.HttpRequest.newBuilder(java.net.URI.create("https://example.org/test?a=%2F"))
            .version(java.net.http.HttpClient.Version.HTTP_2)
            .GET()
            .build();
    var typed = HttpHead.from(request);
    if (typed.protocol() != HttpHead.Protocol.HTTP_2
        || !typed.line().equals(new HttpHead.Request("GET", "/test?a=%2F"))
        || typed.wire().isPresent()) throw new AssertionError();
    var direct =
        ByteBuffer.allocateDirect(128).put("HTTP/1.1 204 Empty\r\n".getBytes(ISO_8859_1)).flip();
    if (p.head(direct, HttpParser.Kind.RESPONSE).isPresent() || direct.position() != 0)
      throw new AssertionError();
    direct.position(direct.limit()).limit(direct.capacity()).putShort((short) 0x0d0a).flip();
    var reply = p.head(direct, HttpParser.Kind.RESPONSE).orElseThrow();
    if (!reply.line().equals(new HttpHead.Response(204, "Empty"))) throw new AssertionError();
    var prefix = ByteBuffer.wrap(new byte[] {0, 0, 16, 0, 1, -128, 0, 0, 5});
    if (!p.frame(prefix).orElseThrow().equals(new HttpParser.Frame(16, 0, 1, 5))
        || prefix.position() != 0) throw new AssertionError();
    System.out.println("HTTP request, response, JDK headers and frame views passed");
  }
}
