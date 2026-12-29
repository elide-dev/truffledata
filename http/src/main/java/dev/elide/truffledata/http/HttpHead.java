package dev.elide.truffledata.http;

import java.net.http.*;
import java.util.*;

/** Immutable snapshot. Fields retain wire order, duplicate values and original case. */
public record HttpHead(Line line, Protocol protocol, List<Field> fields, Optional<Wire> wire) {
  public HttpHead {
    Objects.requireNonNull(line);
    Objects.requireNonNull(protocol);
    Objects.requireNonNull(wire);
    fields = List.copyOf(fields);
  }

  public enum Protocol {
    HTTP_1_0,
    HTTP_1_1,
    HTTP_2,
    UNSPECIFIED
  }

  public record Wire(int bytes, boolean keepAlive) {}

  private static Protocol protocol(HttpClient.Version version) {
    return switch (version) {
      case HTTP_1_1 -> Protocol.HTTP_1_1;
      case HTTP_2 -> Protocol.HTTP_2;
      default -> Protocol.UNSPECIFIED;
    };
  }

  /** The version of an unsent request expresses a preference. The target uses origin form. */
  public static HttpHead from(HttpRequest request) {
    var uri = request.uri();
    var path = uri.getRawPath();
    String target =
        (path == null || path.isEmpty() ? "/" : path)
            + (uri.getRawQuery() == null ? "" : "?" + uri.getRawQuery());
    return new HttpHead(
        new Request(request.method(), target),
        request.version().map(HttpHead::protocol).orElse(Protocol.UNSPECIFIED),
        fields(request.headers()),
        Optional.empty());
  }

  /** JDK responses expose status without a reason phrase. */
  public static HttpHead from(HttpResponse<?> response) {
    return new HttpHead(
        new Response(response.statusCode(), ""),
        protocol(response.version()),
        fields(response.headers()),
        Optional.empty());
  }

  public sealed interface Line permits Request, Response {}

  public record Request(String method, String target) implements Line {}

  public record Response(int status, String reason) implements Line {}

  public record Field(String name, String value) {}

  /** Group by case-insensitive name for the JDK, retaining each name's value order. */
  public HttpHeaders headers() {
    var map = new TreeMap<String, List<String>>(String.CASE_INSENSITIVE_ORDER);
    for (var f : fields) map.computeIfAbsent(f.name(), key -> new ArrayList<>()).add(f.value());
    return HttpHeaders.of(map, (name, value) -> true);
  }

  /** JDK maps have already lost original spelling and interleaving. */
  public static List<Field> fields(HttpHeaders source) {
    return source.map().entrySet().stream()
        .flatMap(entry -> entry.getValue().stream().map(value -> new Field(entry.getKey(), value)))
        .toList();
  }
}
