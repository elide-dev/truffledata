package dev.elide.truffledata.http;

import static java.lang.foreign.ValueLayout.ADDRESS;
import static java.lang.foreign.ValueLayout.JAVA_BYTE;
import static java.lang.foreign.ValueLayout.JAVA_INT;
import static java.nio.charset.StandardCharsets.ISO_8859_1;

import java.lang.foreign.Arena;
import java.lang.foreign.FunctionDescriptor;
import java.lang.foreign.Linker;
import java.lang.foreign.MemorySegment;
import java.lang.foreign.SymbolLookup;
import java.lang.invoke.MethodHandle;
import java.nio.ByteBuffer;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.Objects;
import java.util.Optional;
import org.graalvm.nativeimage.ImageInfo;

/** One-shot projection of borrowed input. The position advances only after a complete head. */
public final class HttpParser {
  private static final int MAX_HEAD_BYTES = 16 * 1024;
  private static final int MAX_FIELDS = 100;

  public enum Kind {
    REQUEST,
    RESPONSE
  }

  public record Frame(int length, int type, int flags, int streamId) {}

  /** A synchronous v1 index implementation. Neither segment may escape the call. */
  @FunctionalInterface
  public interface Index {
    int parse(MemorySegment input, int length, int mode, MemorySegment words, int capacity);
  }

  private final Index index;
  private final boolean copyDirect;

  /** Supply a custom index. Most hosts use {@link #load} or {@link #linked}. */
  public HttpParser(Index index) {
    this(index, false);
  }

  private HttpParser(Index index, boolean copyDirect) {
    this.index = Objects.requireNonNull(index);
    this.copyDirect = copyDirect;
  }

  /**
   * Load the matching shared library with JDK 25 FFM. Keep the library arena open and accessible
   * to each calling thread until all calls have returned. A direct buffer is borrowed for the call.
   */
  public static HttpParser load(Path library, Arena arena) {
    var symbols = SymbolLookup.libraryLookup(library.toAbsolutePath(), arena);
    var linker = Linker.nativeLinker();
    var version =
        symbols
            .find("td_http_abi_version")
            .orElseThrow(() -> new IllegalArgumentException("Missing td_http_abi_version"));
    try {
      verifyAbi((int) linker.downcallHandle(version, FunctionDescriptor.of(JAVA_INT)).invokeExact());
    } catch (RuntimeException | Error ex) {
      throw ex;
    } catch (Throwable ex) {
      throw new IllegalStateException(ex);
    }
    var symbol =
        symbols
            .find("td_http_index_v1")
            .orElseThrow(() -> new IllegalArgumentException("Missing td_http_index_v1"));
    MethodHandle mh =
        linker.downcallHandle(
            symbol, FunctionDescriptor.of(JAVA_INT, ADDRESS, JAVA_INT, JAVA_INT, ADDRESS, JAVA_INT));
    return new HttpParser(
        (input, len, mode, out, cap) -> {
          try {
            return (int) mh.invokeExact(input, len, mode, out, cap);
          } catch (RuntimeException | Error ex) {
            throw ex;
          } catch (Throwable ex) {
            throw new IllegalStateException(ex);
          }
        });
  }

  /**
   * Construct at Native Image run time with {@code libtruffledata_http.a} on the image builder's
   * library path. When the build system already passes the archive to the linker, supply
   * {@code -J-Dtruffledata.http.prelinked=true} to the image builder. Each call copies a bounded
   * prefix into its own confined arena.
   */
  public static HttpParser linked() {
    // These SDK constants are inlined, so the plain JDK path needs no GraalVM classes.
    if (!ImageInfo.PROPERTY_IMAGE_CODE_VALUE_RUNTIME.equals(
        System.getProperty(ImageInfo.PROPERTY_IMAGE_CODE_KEY))) {
      throw new IllegalStateException("HttpParser.linked() requires a running Native Image");
    }
    verifyAbi(HttpNative.abiVersion());
    return new HttpParser(HttpNative::parse, true);
  }

  private static void verifyAbi(int version) {
    if (version != 1) throw new IllegalStateException("Unsupported HTTP ABI version " + version);
  }

  private MemorySegment source(Arena arena, ByteBuffer b, int limit) {
    var input = MemorySegment.ofBuffer(b.slice(b.position(), Math.min(limit, b.remaining())));
    // FFM acquires the input scope during a downcall. A raw CFunction address cannot do that.
    if (input.isNative() && !copyDirect) return input;
    return arena.allocate(input.byteSize()).copyFrom(input);
  }

  private static String text(MemorySegment b, int[] words, int start) {
    int offset = words[start];
    return new String(b.asSlice(offset, words[start + 1] - offset).toArray(JAVA_BYTE), ISO_8859_1);
  }

  /**
   * Parse at most 16 KiB and 100 fields. Keep input alive and immutable through the call. Retry
   * incomplete input with the entire prefix. Only a complete head advances the buffer position.
   *
   * @throws IllegalArgumentException for invalid syntax or an exceeded head limit
   */
  public Optional<HttpHead> head(ByteBuffer bytes, Kind kind) {
    Objects.requireNonNull(kind);
    if (!bytes.hasRemaining()) return Optional.empty();
    try (var arena = Arena.ofConfined()) {
      var input = source(arena, bytes, MAX_HEAD_BYTES);
      int capacity = 8 + 4 * MAX_FIELDS;
      var out = arena.allocate(JAVA_INT, capacity);
      int n =
          index.parse(input, (int) input.byteSize(), kind == Kind.REQUEST ? 0 : 1, out, capacity);
      if (n == 0) return Optional.empty();
      if (n == -3) throw new IllegalStateException("Invalid HTTP head index arguments");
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
