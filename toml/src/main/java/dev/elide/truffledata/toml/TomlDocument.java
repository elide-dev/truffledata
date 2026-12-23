package dev.elide.truffledata.toml;

import static dev.elide.truffledata.toml.generated.TomlNativeConstants.*;

import dev.elide.truffledata.tape.TapeBuilder;
import dev.elide.truffledata.tape.TapeSnapshot;
import dev.elide.truffledata.tape.TapeValue;
import java.nio.BufferUnderflowException;
import java.nio.ByteBuffer;
import java.nio.ByteOrder;
import java.nio.CharBuffer;
import java.nio.charset.CharacterCodingException;
import java.nio.charset.CharsetDecoder;
import java.nio.charset.StandardCharsets;
import java.util.Arrays;

/**
 * Immutable, thread-safe TOML document. All views are heap-owned, including the raw source tokens.
 * Temporal scalars are canonical strings on the shared tape, distinguished by {@link #type}. Source
 * information belongs to this document and cannot be read from another snapshot.
 */
public final class TomlDocument {
  public enum Form {
    TABLE,
    IMPLICIT,
    DOTTED,
    INLINE,
    ARRAY,
    ARRAY_OF_TABLES,
    SCALAR
  }

  public enum Type {
    TABLE,
    ARRAY,
    STRING,
    INTEGER,
    FLOAT,
    BOOLEAN,
    DATE,
    TIME,
    LOCAL_DATE_TIME,
    OFFSET_DATE_TIME
  }

  // Low bits hold the packet tag. The remaining bits encode a UTF-8 byte offset.
  private static final int TAG_BITS = 5;
  private static final int TAG_MASK = (1 << TAG_BITS) - 1;

  private final TapeSnapshot snapshot;
  private final int[] lines;

  private TomlDocument(TapeSnapshot snapshot, int[] lines) {
    this.snapshot = snapshot;
    this.lines = lines;
  }

  /** The ordered root table, also usable directly as a Truffle interop object. */
  public TapeValue root() {
    return snapshot.root();
  }

  public TapeSnapshot snapshot() {
    return snapshot;
  }

  public Form form(TapeValue value) {
    return switch (snapshot.metadata(value) & TAG_MASK) {
      case TAG_TABLE -> Form.TABLE;
      case TAG_IMPLICIT -> Form.IMPLICIT;
      case TAG_DOTTED -> Form.DOTTED;
      case TAG_INLINE -> Form.INLINE;
      case TAG_ARRAY -> Form.ARRAY;
      case TAG_TABLES -> Form.ARRAY_OF_TABLES;
      default -> Form.SCALAR;
    };
  }

  public Type type(TapeValue value) {
    return switch (snapshot.metadata(value) & TAG_MASK) {
      case TAG_TABLE, TAG_IMPLICIT, TAG_DOTTED, TAG_INLINE -> Type.TABLE;
      case TAG_ARRAY, TAG_TABLES -> Type.ARRAY;
      case TAG_KEY, TAG_STRING -> Type.STRING;
      case TAG_INTEGER -> Type.INTEGER;
      case TAG_FLOAT -> Type.FLOAT;
      case TAG_FALSE, TAG_TRUE -> Type.BOOLEAN;
      case TAG_DATE -> Type.DATE;
      case TAG_TIME -> Type.TIME;
      case TAG_DATE_TIME -> Type.LOCAL_DATE_TIME;
      case TAG_OFFSET_DATE_TIME -> Type.OFFSET_DATE_TIME;
      default -> throw new IllegalStateException("Invalid TOML metadata");
    };
  }

  /** Zero-based UTF-8 byte offset. Synthetic tables use their key when available. */
  public int offset(TapeValue value) {
    return snapshot.metadata(value) >>> TAG_BITS;
  }

  public int line(TapeValue value) {
    return line(lines, offset(value));
  }

  /** One-based UTF-8 byte column. */
  public int column(TapeValue value) {
    return offset(value) - lines[line(value) - 1] + 1;
  }

  private static int line(int[] starts, int offset) {
    int i = Arrays.binarySearch(starts, offset);
    return i < 0 ? -i - 1 : i + 1;
  }

  private static int[] lineStarts(byte[] input) {
    int count = 1;
    for (byte b : input) if (b == '\n') count++;
    int[] result = new int[count];
    int next = 1;
    for (int i = 0; i < input.length; i++) if (input[i] == '\n') result[next++] = i + 1;
    return result;
  }

  // Rust emits resolved fields in depth-first order. No native byte or view escapes this call.
  static TomlDocument decode(byte[] input, ByteBuffer packet) {
    packet.order(ByteOrder.LITTLE_ENDIAN);
    if (!packet.hasRemaining() || packet.remaining() > MAX_OUTPUT) throw invalid();
    try {
      if (packet.get(packet.position()) == TAG_ERROR) {
        packet.get();
        int start = (int) (span(packet, input.length) >>> 32);
        if (!packet.hasRemaining()) throw invalid();
        // Don't build a document or line directory for rejected input.
        int line = 1, lineStart = 0;
        for (int i = 0; i < start; i++) {
          if (input[i] == '\n') {
            line++;
            lineStart = i + 1;
          }
        }
        String message = StandardCharsets.UTF_8.newDecoder().decode(packet).toString();
        throw new TomlException(message, start, line, start - lineStart + 1);
      }
      return readDocument(input, packet);
    } catch (BufferUnderflowException | CharacterCodingException e) {
      throw invalid();
    }
  }

  private static long span(ByteBuffer packet, int limit) {
    int start = packet.getInt();
    int length = packet.getInt();
    if (start < 0 || length < 0 || start > limit - length) throw invalid();
    return (long) start << 32 | length;
  }

  private static TomlDocument readDocument(byte[] input, ByteBuffer packet) {
    TapeBuilder tape = new TapeBuilder(input);
    int[] containers = new int[MAX_DEPTH + 1];
    int[] kinds = new int[MAX_DEPTH + 1];
    int depth = 0;
    // A pending key must be followed by exactly one value, even when that value
    // opens a new container. Only tables have keys.
    int keyStart = -1;
    CharsetDecoder utf8 = null;
    CharBuffer scratch = null;
    while (packet.hasRemaining()) {
      int tag = Byte.toUnsignedInt(packet.get());
      if (tag == TAG_END) {
        if (depth == 0 || keyStart >= 0) throw invalid();
        try {
          tape.end(containers[--depth]);
        } catch (IllegalArgumentException duplicate) {
          // A producer-side duplicate must have been returned as an error packet.
          throw invalid();
        }
        if (depth == 0 && packet.hasRemaining()) throw invalid();
        continue;
      }
      if (depth == 0) {
        if (tag != TAG_TABLE) throw invalid();
      } else {
        int parent = kinds[depth - 1];
        boolean expectKey = parent <= TAG_INLINE && keyStart < 0;
        if (expectKey != (tag == TAG_KEY)) throw invalid();
        if (parent == TAG_TABLES && tag != TAG_TABLE) throw invalid();
        if (parent == TAG_ARRAY && (tag < TAG_INLINE || tag == TAG_TABLES)) throw invalid();
      }
      if (depth > MAX_DEPTH) throw invalid();
      long span = span(packet, input.length);
      int start = (int) (span >>> 32);
      int offset = span == 0 && keyStart >= 0 ? keyStart : start;
      int metadata = (offset << TAG_BITS) | tag;
      keyStart = tag == TAG_KEY ? start : -1;
      switch (tag) {
        case TAG_TABLE, TAG_IMPLICIT, TAG_DOTTED, TAG_INLINE, TAG_ARRAY, TAG_TABLES -> {
          kinds[depth] = tag;
          containers[depth++] = tape.begin(tag <= TAG_INLINE, metadata);
        }
        case TAG_KEY, TAG_STRING, TAG_DATE, TAG_TIME, TAG_DATE_TIME, TAG_OFFSET_DATE_TIME -> {
          int size = packet.getInt();
          if (size < 0 || size > TapeBuilder.MAX_LENGTH || size > packet.remaining())
            throw invalid();
          byte[] text = new byte[size];
          packet.get(text);
          boolean ascii = true;
          for (byte b : text) {
            if (b < 0) {
              ascii = false;
              break;
            }
          }
          if (!ascii) {
            if (utf8 == null) utf8 = StandardCharsets.UTF_8.newDecoder();
            if (scratch == null) scratch = CharBuffer.allocate(256);
            var source = ByteBuffer.wrap(text);
            utf8.reset();
            while (true) {
              var result = utf8.decode(source, scratch.clear(), true);
              if (result.isError()) throw invalid();
              if (result.isUnderflow()) break;
            }
          }
          tape.string(text, span, ascii, tag == TAG_KEY, metadata);
        }
        case TAG_INTEGER -> tape.longValue(packet.getLong(), span, metadata);
        case TAG_FLOAT -> tape.doubleValue(packet.getDouble(), span, metadata);
        case TAG_FALSE, TAG_TRUE -> tape.booleanValue(tag == TAG_TRUE, span, metadata);
        default -> throw invalid();
      }
    }
    if (depth != 0) throw invalid();
    return new TomlDocument(
        TapeSnapshot.of(tape.build(TapeBuilder.HAS_META), "TOML"), lineStarts(input));
  }

  private static IllegalStateException invalid() {
    return new IllegalStateException("Malformed native TOML packet");
  }
}
