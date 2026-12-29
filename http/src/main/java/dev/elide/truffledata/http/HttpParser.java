package dev.elide.truffledata.http;

import static java.lang.foreign.ValueLayout.*;
import static java.nio.charset.StandardCharsets.ISO_8859_1;

import java.lang.foreign.*;
import java.lang.invoke.MethodHandle;
import java.nio.ByteBuffer;
import java.nio.file.Path;
import java.util.*;

/** One-shot projection of borrowed input. The position advances only after a complete head. */
public final class HttpParser {
  public enum Kind {
    REQUEST,
    RESPONSE
  }

  public record Frame(int length, int type, int flags, int streamId) {}

  @FunctionalInterface
  public interface Index {
    int parse(MemorySegment input, int length, int mode, MemorySegment words, int capacity);
  }

  private final Index index;

  public HttpParser(Index index) {
    this.index = Objects.requireNonNull(index);
  }

  /** Keep the library arena open until all calls have returned. */
  public static HttpParser load(Path library, Arena arena) {
    var symbol = SymbolLookup.libraryLookup(library, arena).find("td_http_index_v1").orElseThrow();
    MethodHandle mh =
        Linker.nativeLinker()
            .downcallHandle(
                symbol,
                FunctionDescriptor.of(JAVA_INT, ADDRESS, JAVA_INT, JAVA_INT, ADDRESS, JAVA_INT));
    return new HttpParser((input, len, mode, out, cap) -> {
      try {
        return (int) mh.invokeExact(input, len, mode, out, cap);
      } catch (RuntimeException | Error ex) {
        throw ex;
      } catch (Throwable ex) {
        throw new IllegalStateException(ex);
      }
    });
  }

  private static MemorySegment source(Arena arena, ByteBuffer b, int limit) {
    var input = MemorySegment.ofBuffer(b.slice(b.position(), Math.min(limit, b.remaining())));
    return input.isNative()
        ? input
        : arena
            .allocate(Math.max(1, input.byteSize()))
            .copyFrom(input)
            .asSlice(0, input.byteSize());
  }

  private static String text(MemorySegment b, int[] words, int start) {
    int offset = words[start];
    return new String(b.asSlice(offset, words[start + 1] - offset).toArray(JAVA_BYTE), ISO_8859_1);
  }

  /** Input must stay immutable through the call. Retry incomplete input with the entire prefix. */
  public Optional<HttpHead> head(ByteBuffer bytes, Kind kind) {
    Objects.requireNonNull(kind);
    if (!bytes.hasRemaining()) return Optional.empty();
    try (var arena = Arena.ofConfined()) {
      var input = source(arena, bytes, 16384);
      int capacity = 8 + 4 * 100;
      var out = arena.allocate(JAVA_INT, capacity);
      int n =
          index.parse(input, (int) input.byteSize(), kind == Kind.REQUEST ? 0 : 1, out, capacity);
      if (n == 0) return Optional.empty();
      if (n < 0)
        throw new IllegalArgumentException(
            n == -2 ? "HTTP head limit exceeded" : "Invalid HTTP head");
      int[] words = out.asSlice(0, (8 + 4L * out.getAtIndex(JAVA_INT, 7)) * 4).toArray(JAVA_INT);
      var head = input.asSlice(0, n);
      HttpHead.Line line =
          kind == Kind.REQUEST
              ? new HttpHead.Request(text(head, words, 3), text(head, words, 5))
              : new HttpHead.Response(words[2], text(head, words, 5));
      var fields = new ArrayList<HttpHead.Field>(words[7]);
      for (int i = 8; i < words.length; i += 4)
        fields.add(new HttpHead.Field(text(head, words, i), text(head, words, i + 2)));
      var result =
          new HttpHead(
              line,
              words[0] == 0 ? HttpHead.Protocol.HTTP_1_0 : HttpHead.Protocol.HTTP_1_1,
              fields,
              Optional.of(new HttpHead.Wire(n, words[1] != 0)));
      bytes.position(bytes.position() + n);
      return Optional.of(result);
    }
  }

  /** Peek without consuming the prefix. Payload and connection checks belong to the transport. */
  public Optional<Frame> frame(ByteBuffer bytes) {
    if (bytes.remaining() < 9) return Optional.empty();
    try (var arena = Arena.ofConfined()) {
      var input = source(arena, bytes, 9);
      var out = arena.allocate(JAVA_INT, 4);
      if (index.parse(input, 9, 2, out, 4) != 9)
        throw new IllegalStateException("Invalid HTTP frame index");
      return Optional.of(
          new Frame(
              out.getAtIndex(JAVA_INT, 0),
              out.getAtIndex(JAVA_INT, 1),
              out.getAtIndex(JAVA_INT, 2),
              out.getAtIndex(JAVA_INT, 3)));
    }
  }
}
