package dev.elide.truffledata.json;

import dev.elide.truffledata.tape.TapeValue;
import java.math.BigDecimal;
import java.nio.ByteBuffer;
import java.nio.charset.CharacterCodingException;
import java.nio.charset.CodingErrorAction;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.Objects;
import org.jspecify.annotations.Nullable;

/**
 * Truffle-free, reflection-free RFC 8259 JSON tree and streaming codec supporting {@link
 * SurrogatePolicy#PRESERVE_UNPAIRED_CODE_UNITS}, {@link DuplicateKeyPolicy#REJECT}, configurable
 * {@code maxDepth}, and deterministic compact or indented output across JVM and Native Image.
 *
 * <p>Decoded trees consist exclusively of immutable {@code Map<String, Object>}
 * (insertion-ordered), immutable {@code List<Object>}, {@link String}, {@link BigDecimal}, {@link
 * Boolean}, and {@code null}. Arbitrary reflective object binding is never performed.
 */
public final class JsonCodec {
  private static final char[] HEX = "0123456789abcdef".toCharArray();

  private JsonCodec() {}

  /** Decodes strict UTF-8 JSON bytes under {@link JsonFormatOptions#STRICT}. */
  public static @Nullable Object readTree(byte[] utf8) {
    return readTree(utf8, JsonFormatOptions.STRICT);
  }

  /** Decodes strict UTF-8 JSON bytes under {@code options}. */
  public static @Nullable Object readTree(byte[] utf8, JsonFormatOptions options) {
    Objects.requireNonNull(utf8);
    Objects.requireNonNull(options);
    return readTree(decodeUtf8Strict(ByteBuffer.wrap(utf8)), options);
  }

  /** Decodes a JSON text string under {@code options}. */
  public static @Nullable Object readTree(String json, JsonFormatOptions options) {
    Objects.requireNonNull(json);
    Objects.requireNonNull(options);
    JsonReader input = new TextJsonReader(json, options);
    Object value = readValue(input, options.duplicateKeyPolicy());
    input.finish();
    return value;
  }

  /**
   * Open a strict text cursor. Exposes duplicate keys to schema-aware consumers and preserves
   * number spellings. Consumers may impose tighter depth and size budgets.
   */
  public static JsonReader reader(String json) {
    return new TextJsonReader(Objects.requireNonNull(json), STREAM_OPTIONS);
  }

  /** Independently opt into extensions for hand-edited documents. */
  public record ReadOptions(boolean comments, boolean trailingComma, boolean unquoted) {
    public static final ReadOptions STRICT = new ReadOptions(false, false, false);
  }

  public static JsonReader reader(String json, ReadOptions options) {
    return new TextJsonReader(json, STREAM_OPTIONS, options);
  }

  public static JsonReader reader(byte[] utf8, ReadOptions options) {
    return reader(decodeUtf8Strict(ByteBuffer.wrap(utf8)), options);
  }

  /** Strict UTF-8 cursor for callers without a native session. */
  public static JsonReader reader(byte[] utf8, int offset, int length) {
    return reader(decodeUtf8Strict(ByteBuffer.wrap(utf8, offset, length)));
  }

  /** Borrow a cursor over the reusable native arena. No view may escape the callback. */
  public static <T> T withReader(
      JsonSession session, byte[] utf8, java.util.function.Function<JsonReader, T> action) {
    return session.with(utf8, root -> action.apply(new TapeJsonReader(root)));
  }

  private static final JsonFormatOptions STREAM_OPTIONS =
      JsonFormatOptions.STRICT.withMaxDepth(1024);

  /** Traverse a parsed native document without reparsing. The owner must remain open throughout. */
  public static JsonReader reader(JsonMessage message) {
    return new TapeJsonReader(message.root());
  }

  private static @Nullable Object readValue(JsonReader input, DuplicateKeyPolicy duplicates) {
    return switch (input.peek()) {
      case BEGIN_OBJECT -> {
        input.beginObject();
        var members = new LinkedHashMap<String, @Nullable Object>();
        while (input.hasNext()) {
          String key = input.nextName();
          if (duplicates == DuplicateKeyPolicy.REJECT && members.containsKey(key)) {
            throw new IllegalArgumentException("Duplicate JSON member: " + key);
          }
          members.put(key, readValue(input, duplicates));
        }
        input.endObject();
        yield Collections.unmodifiableMap(members);
      }
      case BEGIN_ARRAY -> {
        input.beginArray();
        var elements = new ArrayList<@Nullable Object>();
        while (input.hasNext()) elements.add(readValue(input, duplicates));
        input.endArray();
        yield Collections.unmodifiableList(elements);
      }
      case STRING -> input.nextString();
      case NUMBER -> new BigDecimal(input.nextNumber());
      case BOOLEAN -> input.nextBoolean();
      case NULL -> {
        input.nextNull();
        yield null;
      }
      default -> throw new IllegalArgumentException("Expected JSON value");
    };
  }

  /** Encodes a plain Java JSON tree to compact UTF-8 under {@link JsonFormatOptions#STRICT}. */
  public static byte[] writeBytes(@Nullable Object value) {
    return writeBytes(value, JsonFormatOptions.STRICT);
  }

  /** Encodes a plain Java JSON tree to UTF-8 bytes under {@code options}. */
  public static byte[] writeBytes(@Nullable Object value, JsonFormatOptions options) {
    return writeString(value, options).getBytes(StandardCharsets.UTF_8);
  }

  /** Encodes a plain Java JSON tree to a JSON string under {@code options}. */
  public static String writeString(@Nullable Object value, JsonFormatOptions options) {
    var writer = new JsonWriter(options);
    writer.value(value);
    return writer.finish();
  }

  /** Formats a decoded {@link TapeValue} subtree deterministically under {@code options}. */
  public static String formatTape(TapeValue value, JsonFormatOptions options) {
    return writeString(Objects.requireNonNull(value), options);
  }

  /** Formats a decoded {@link TapeValue} subtree to UTF-8 bytes under {@code options}. */
  public static byte[] formatTapeBytes(TapeValue value, JsonFormatOptions options) {
    return formatTape(value, options).getBytes(StandardCharsets.UTF_8);
  }

  private static String decodeUtf8Strict(ByteBuffer utf8) {
    try {
      return StandardCharsets.UTF_8
          .newDecoder()
          .onMalformedInput(CodingErrorAction.REPORT)
          .onUnmappableCharacter(CodingErrorAction.REPORT)
          .decode(utf8)
          .toString();
    } catch (CharacterCodingException malformed) {
      throw new IllegalArgumentException(
          "Invalid UTF-8 at byte offset " + utf8.position(), malformed);
    }
  }

  /** Appends {@code text} as a double-quoted JSON string under {@code surrogatePolicy}. */
  public static void appendQuotedString(
      StringBuilder out, String text, SurrogatePolicy surrogatePolicy) {
    out.append('"');
    int len = text.length();
    int plain = 0;
    while (plain < len) {
      char c = text.charAt(plain);
      if (c == '"' || c == '\\' || c < 0x20 || Character.isSurrogate(c)) break;
      plain++;
    }
    if (plain == len) {
      out.append(text).append('"');
      return;
    }
    out.append(text, 0, plain);
    for (int i = plain; i < len; i++) {
      char c = text.charAt(i);
      switch (c) {
        case '"' -> out.append("\\\"");
        case '\\' -> out.append("\\\\");
        case '\b' -> out.append("\\b");
        case '\f' -> out.append("\\f");
        case '\n' -> out.append("\\n");
        case '\r' -> out.append("\\r");
        case '\t' -> out.append("\\t");
        default -> {
          if (c < 0x20) {
            appendUnicodeEscape(out, c);
          } else if (Character.isHighSurrogate(c)) {
            if (i + 1 < len && Character.isLowSurrogate(text.charAt(i + 1))) {
              out.append(c).append(text.charAt(++i));
            } else if (surrogatePolicy == SurrogatePolicy.PRESERVE_UNPAIRED_CODE_UNITS) {
              appendUnicodeEscape(out, c);
            } else {
              throw new IllegalArgumentException("Unpaired high surrogate in JSON string");
            }
          } else if (Character.isLowSurrogate(c)) {
            if (surrogatePolicy == SurrogatePolicy.PRESERVE_UNPAIRED_CODE_UNITS) {
              appendUnicodeEscape(out, c);
            } else {
              throw new IllegalArgumentException("Unpaired low surrogate in JSON string");
            }
          } else {
            out.append(c);
          }
        }
      }
    }
    out.append('"');
  }

  private static void appendUnicodeEscape(StringBuilder out, char c) {
    out.append("\\u")
        .append(HEX[(c >>> 12) & 0xF])
        .append(HEX[(c >>> 8) & 0xF])
        .append(HEX[(c >>> 4) & 0xF])
        .append(HEX[c & 0xF]);
  }
}
