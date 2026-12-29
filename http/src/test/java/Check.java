import static java.nio.charset.StandardCharsets.ISO_8859_1;

import dev.elide.truffledata.http.*;
import java.lang.foreign.Arena;
import java.lang.foreign.ValueLayout;
import java.nio.ByteBuffer;
import java.nio.file.Path;
import java.util.List;

class Check {
  public static void main(String[] args) {
    HttpParser parser;
    try (var arena = Arena.ofConfined()) {
      parser = HttpParser.load(Path.of(args[0]), arena);
      verify(parser);
    }
    expectClosed(() -> parser.frame(ByteBuffer.allocate(9)));
    expectClosed(HttpParser::linked);
  }

  private static void expectClosed(Runnable action) {
    try {
      action.run();
      throw new AssertionError("Expected IllegalStateException");
    } catch (IllegalStateException expected) {
      // A closed arena or an unavailable backend must fail before entering native code.
    }
  }

  private static void lifetime(HttpParser parser) {
    ByteBuffer input;
    ByteBuffer prefix;
    HttpHead snapshot;
    try (var arena = Arena.ofShared()) {
      var bytes = "!GET / HTTP/1.0\r\nA: \u00ff\r\n\r\nrest".getBytes(ISO_8859_1);
      input = arena.allocateFrom(ValueLayout.JAVA_BYTE, bytes).asByteBuffer().asReadOnlyBuffer();
      input.position(1);
      prefix = input.duplicate();
      snapshot = parser.head(input, HttpParser.Kind.REQUEST).orElseThrow();
      if (input.remaining() != 4) throw new AssertionError();
    }
    if (snapshot.protocol() != HttpHead.Protocol.HTTP_1_0
        || !snapshot.fields().equals(List.of(new HttpHead.Field("A", "\u00ff"))))
      throw new AssertionError();
    expectClosed(() -> parser.head(prefix, HttpParser.Kind.REQUEST));
    expectClosed(() -> parser.frame(prefix));
    if (prefix.position() != 1) throw new AssertionError();
  }

  private static void invalid(HttpParser parser, String text) {
    var b = ByteBuffer.wrap(text.getBytes(ISO_8859_1));
    try {
      parser.head(b, HttpParser.Kind.REQUEST);
      throw new AssertionError("Accepted invalid HTTP head");
    } catch (IllegalArgumentException expected) {
      if (b.position() != 0) throw new AssertionError();
    }
  }

  static void verify(HttpParser p) {
    lifetime(p);
    invalid(p, "GET / HTTP/1.1\n\n");
    invalid(p, "A".repeat(16384));
    invalid(p, "GET / HTTP/1.1\r\n" + "X: one\r\n".repeat(101) + "\r\n");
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
    if (p.frame(prefix.limit(8)).isPresent() || prefix.position() != 0)
      throw new AssertionError();
    prefix.limit(9);
    if (!p.frame(prefix).orElseThrow().equals(new HttpParser.Frame(16, 0, 1, 5))
        || prefix.position() != 0) throw new AssertionError();
    System.out.println("HTTP request, response, JDK headers and frame views passed");
  }
}
