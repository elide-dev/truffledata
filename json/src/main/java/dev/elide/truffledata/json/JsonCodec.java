package dev.elide.truffledata.json;

import dev.elide.truffledata.tape.TapeValue;
import java.math.BigDecimal;
import java.math.BigInteger;
import java.nio.ByteBuffer;
import java.nio.charset.CharacterCodingException;
import java.nio.charset.CodingErrorAction;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.Collection;
import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import org.jspecify.annotations.Nullable;

/**
 * Truffle-free, reflection-free RFC 8259 JSON tree and streaming codec supporting {@link
 * SurrogatePolicy#PRESERVE_UNPAIRED_CODE_UNITS}, {@link DuplicateKeyPolicy#REJECT}, configurable
 * {@code maxDepth}, and deterministic compact or indented output across JVM and Native Image.
 *
 * <p>Decoded trees consist exclusively of immutable {@code Map<String, Object>} (insertion-ordered),
 * immutable {@code List<Object>}, {@link String}, {@link BigDecimal}, {@link Boolean}, and {@code
 * null}. Arbitrary reflective object binding is never performed.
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
    return readTree(decodeUtf8Strict(utf8), options);
  }

  /** Decodes a JSON text string under {@code options}. */
  public static @Nullable Object readTree(String json, JsonFormatOptions options) {
    Objects.requireNonNull(json);
    Objects.requireNonNull(options);
    Parser parser = new Parser(json, options);
    Object value = parser.readValue(0);
    parser.skipWhitespace();
    if (parser.pos != parser.len) {
      throw new IllegalArgumentException("Trailing JSON content at offset " + parser.pos);
    }
    return value;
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
    Objects.requireNonNull(options);
    StringBuilder out = new StringBuilder(128);
    writeValue(out, value, options, 0);
    return out.toString();
  }

  /** Formats a decoded {@link TapeValue} subtree deterministically under {@code options}. */
  public static String formatTape(TapeValue value, JsonFormatOptions options) {
    Objects.requireNonNull(value);
    Objects.requireNonNull(options);
    StringBuilder out = new StringBuilder(128);
    writeTapeValue(out, value, options, 0);
    return out.toString();
  }

  /** Formats a decoded {@link TapeValue} subtree to UTF-8 bytes under {@code options}. */
  public static byte[] formatTapeBytes(TapeValue value, JsonFormatOptions options) {
    return formatTape(value, options).getBytes(StandardCharsets.UTF_8);
  }

  private static String decodeUtf8Strict(byte[] utf8) {
    try {
      return StandardCharsets.UTF_8
          .newDecoder()
          .onMalformedInput(CodingErrorAction.REPORT)
          .onUnmappableCharacter(CodingErrorAction.REPORT)
          .decode(ByteBuffer.wrap(utf8))
          .toString();
    } catch (CharacterCodingException malformed) {
      throw new IllegalArgumentException("Invalid UTF-8 in JSON input", malformed);
    }
  }

  private static void writeValue(
      StringBuilder out, @Nullable Object value, JsonFormatOptions options, int depth) {
    if (depth > options.maxDepth()) {
      throw new IllegalArgumentException("JSON nesting limit exceeded");
    }
    switch (value) {
      case null -> out.append("null");
      case Boolean b -> out.append(b.booleanValue());
      case String s -> appendQuotedString(out, s, options.surrogatePolicy());
      case Integer i -> out.append(i.intValue());
      case Long l -> out.append(l.longValue());
      case Short s -> out.append(s.shortValue());
      case Byte b -> out.append(b.byteValue());
      case BigInteger bi -> out.append(bi);
      case BigDecimal bd -> out.append(bd);
      case Double d -> {
        if (!Double.isFinite(d)) {
          throw new IllegalArgumentException("Non-finite JSON double: " + d);
        }
        out.append(d.doubleValue());
      }
      case Float f -> {
        if (!Float.isFinite(f)) {
          throw new IllegalArgumentException("Non-finite JSON float: " + f);
        }
        out.append(f.floatValue());
      }
      case Number n -> {
        double d = n.doubleValue();
        if (!Double.isFinite(d)) {
          throw new IllegalArgumentException("Non-finite JSON number: " + n);
        }
        out.append(n);
      }
      case Map<?, ?> map -> {
        if (options.duplicateKeyPolicy() == DuplicateKeyPolicy.REJECT) {
          // Map keys are unique by identity/equals once verified as String.
        }
        out.append('{');
        if (!map.isEmpty()) {
          int childDepth = depth + 1;
          if (childDepth > options.maxDepth()) {
            throw new IllegalArgumentException("JSON nesting limit exceeded");
          }
          boolean first = true;
          for (Map.Entry<?, ?> entry : map.entrySet()) {
            if (!(entry.getKey() instanceof String key)) {
              throw new IllegalArgumentException("JSON object keys must be strings");
            }
            if (!first) out.append(',');
            first = false;
            appendNewlineIndent(out, options.indent(), childDepth);
            appendQuotedString(out, key, options.surrogatePolicy());
            out.append(':');
            if (options.indent() > 0) out.append(' ');
            writeValue(out, entry.getValue(), options, childDepth);
          }
          appendNewlineIndent(out, options.indent(), depth);
        }
        out.append('}');
      }
      case Collection<?> list -> {
        out.append('[');
        if (!list.isEmpty()) {
          int childDepth = depth + 1;
          if (childDepth > options.maxDepth()) {
            throw new IllegalArgumentException("JSON nesting limit exceeded");
          }
          boolean first = true;
          for (Object element : list) {
            if (!first) out.append(',');
            first = false;
            appendNewlineIndent(out, options.indent(), childDepth);
            writeValue(out, element, options, childDepth);
          }
          appendNewlineIndent(out, options.indent(), depth);
        }
        out.append(']');
      }
      default ->
          throw new IllegalArgumentException(
              "Unsupported JSON value type: " + value.getClass().getName());
    }
  }

  private static void writeTapeValue(
      StringBuilder out, TapeValue value, JsonFormatOptions options, int depth) {
    if (depth > options.maxDepth()) {
      throw new IllegalArgumentException("JSON nesting limit exceeded");
    }
    switch (value.kind()) {
      case NULL -> out.append("null");
      case BOOLEAN -> out.append(value.booleanValue());
      case NUMBER -> out.append(value.numberText());
      case STRING -> appendQuotedString(out, value.stringValue(), options.surrogatePolicy());
      case OBJECT -> {
        out.append('{');
        int childDepth = depth + 1;
        if (childDepth > options.maxDepth()) {
          throw new IllegalArgumentException("JSON nesting limit exceeded");
        }
        boolean any = false;
        var seen =
            options.duplicateKeyPolicy() == DuplicateKeyPolicy.REJECT
                ? new java.util.HashSet<String>()
                : null;
        for (Map.Entry<TapeValue, TapeValue> entry : value.members()) {
          String key = entry.getKey().stringValue();
          if (seen != null && !seen.add(key)) {
            throw new IllegalArgumentException("Duplicate JSON member: " + key);
          }
          if (any) out.append(',');
          any = true;
          appendNewlineIndent(out, options.indent(), childDepth);
          appendQuotedString(out, key, options.surrogatePolicy());
          out.append(':');
          if (options.indent() > 0) out.append(' ');
          writeTapeValue(out, entry.getValue(), options, childDepth);
        }
        if (any) appendNewlineIndent(out, options.indent(), depth);
        out.append('}');
      }
      case ARRAY -> {
        out.append('[');
        int childDepth = depth + 1;
        if (childDepth > options.maxDepth()) {
          throw new IllegalArgumentException("JSON nesting limit exceeded");
        }
        boolean any = false;
        for (TapeValue element : value.elements()) {
          if (any) out.append(',');
          any = true;
          appendNewlineIndent(out, options.indent(), childDepth);
          writeTapeValue(out, element, options, childDepth);
        }
        if (any) appendNewlineIndent(out, options.indent(), depth);
        out.append(']');
      }
    }
  }

  private static void appendNewlineIndent(StringBuilder out, int indent, int depth) {
    if (indent > 0) {
      out.append('\n');
      int spaces = indent * depth;
      for (int i = 0; i < spaces; i++) out.append(' ');
    }
  }

  /** Appends {@code text} as a double-quoted JSON string under {@code surrogatePolicy}. */
  public static void appendQuotedString(
      StringBuilder out, String text, SurrogatePolicy surrogatePolicy) {
    out.append('"');
    int len = text.length();
    for (int i = 0; i < len; i++) {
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

  private static final class Parser {
    private final String src;
    private final int len;
    private final JsonFormatOptions options;
    private int pos;

    Parser(String src, JsonFormatOptions options) {
      this.src = src;
      this.len = src.length();
      this.options = options;
    }

    void skipWhitespace() {
      while (pos < len) {
        char c = src.charAt(pos);
        if (c == ' ' || c == '\t' || c == '\n' || c == '\r') pos++;
        else break;
      }
    }

    private IllegalArgumentException fail(String message) {
      return new IllegalArgumentException(message + " at offset " + pos);
    }

    @Nullable Object readValue(int depth) {
      if (depth > options.maxDepth()) {
        throw fail("JSON nesting limit exceeded");
      }
      skipWhitespace();
      if (pos >= len) throw fail("Unexpected end of JSON input");
      return switch (src.charAt(pos)) {
        case '{' -> readObject(depth + 1);
        case '[' -> readArray(depth + 1);
        case '"' -> readString();
        case 't' -> readLiteral("true", Boolean.TRUE);
        case 'f' -> readLiteral("false", Boolean.FALSE);
        case 'n' -> readLiteral("null", null);
        case '-', '0', '1', '2', '3', '4', '5', '6', '7', '8', '9' -> readNumber();
        default -> throw fail("Unexpected character '" + src.charAt(pos) + "'");
      };
    }

    private Map<String, @Nullable Object> readObject(int childDepth) {
      if (childDepth > options.maxDepth()) {
        throw fail("JSON nesting limit exceeded");
      }
      pos++; // '{'
      skipWhitespace();
      if (pos < len && src.charAt(pos) == '}') {
        pos++;
        return Map.of();
      }
      LinkedHashMap<String, @Nullable Object> map = new LinkedHashMap<>();
      while (true) {
        skipWhitespace();
        if (pos >= len || src.charAt(pos) != '"') {
          throw fail("Expected JSON object member string key");
        }
        String key = readString();
        if (options.duplicateKeyPolicy() == DuplicateKeyPolicy.REJECT && map.containsKey(key)) {
          throw fail("Duplicate JSON member: " + key);
        }
        skipWhitespace();
        if (pos >= len || src.charAt(pos) != ':') {
          throw fail("Expected ':' after JSON object key");
        }
        pos++;
        Object val = readValue(childDepth);
        map.put(key, val);
        skipWhitespace();
        if (pos >= len) throw fail("Unterminated JSON object");
        char next = src.charAt(pos++);
        if (next == '}') break;
        if (next != ',') throw fail("Expected ',' or '}' in JSON object");
      }
      return Collections.unmodifiableMap(map);
    }

    private List<@Nullable Object> readArray(int childDepth) {
      if (childDepth > options.maxDepth()) {
        throw fail("JSON nesting limit exceeded");
      }
      pos++; // '['
      skipWhitespace();
      if (pos < len && src.charAt(pos) == ']') {
        pos++;
        return List.of();
      }
      ArrayList<@Nullable Object> list = new ArrayList<>();
      while (true) {
        list.add(readValue(childDepth));
        skipWhitespace();
        if (pos >= len) throw fail("Unterminated JSON array");
        char next = src.charAt(pos++);
        if (next == ']') break;
        if (next != ',') throw fail("Expected ',' or ']' in JSON array");
      }
      return Collections.unmodifiableList(list);
    }

    private String readString() {
      pos++; // '"'
      StringBuilder sb = new StringBuilder();
      while (pos < len) {
        char c = src.charAt(pos++);
        if (c == '"') {
          return sb.toString();
        }
        if (c < 0x20) {
          throw fail("Unescaped control character in JSON string");
        }
        if (c != '\\') {
          if (Character.isHighSurrogate(c)) {
            if (pos < len && Character.isLowSurrogate(src.charAt(pos))) {
              sb.append(c).append(src.charAt(pos++));
            } else if (options.surrogatePolicy()
                == SurrogatePolicy.PRESERVE_UNPAIRED_CODE_UNITS) {
              sb.append(c);
            } else {
              throw fail("Unpaired high surrogate in JSON string");
            }
          } else if (Character.isLowSurrogate(c)) {
            if (options.surrogatePolicy() == SurrogatePolicy.PRESERVE_UNPAIRED_CODE_UNITS) {
              sb.append(c);
            } else {
              throw fail("Unpaired low surrogate in JSON string");
            }
          } else {
            sb.append(c);
          }
          continue;
        }
        if (pos >= len) throw fail("Unterminated escape sequence");
        char esc = src.charAt(pos++);
        switch (esc) {
          case '"', '\\', '/' -> sb.append(esc);
          case 'b' -> sb.append('\b');
          case 'f' -> sb.append('\f');
          case 'n' -> sb.append('\n');
          case 'r' -> sb.append('\r');
          case 't' -> sb.append('\t');
          case 'u' -> {
            char unit = readHex4();
            if (Character.isHighSurrogate(unit)) {
              if (pos + 5 < len
                  && src.charAt(pos) == '\\'
                  && src.charAt(pos + 1) == 'u') {
                int saved = pos;
                pos += 2;
                char nextUnit = readHex4();
                if (Character.isLowSurrogate(nextUnit)) {
                  sb.append(unit).append(nextUnit);
                  break;
                }
                pos = saved;
              }
              if (options.surrogatePolicy() == SurrogatePolicy.PRESERVE_UNPAIRED_CODE_UNITS) {
                sb.append(unit);
              } else {
                throw fail("Unpaired high surrogate escape in JSON string");
              }
            } else if (Character.isLowSurrogate(unit)) {
              if (options.surrogatePolicy() == SurrogatePolicy.PRESERVE_UNPAIRED_CODE_UNITS) {
                sb.append(unit);
              } else {
                throw fail("Unpaired low surrogate escape in JSON string");
              }
            } else {
              sb.append(unit);
            }
          }
          default -> throw fail("Invalid JSON escape '\\" + esc + "'");
        }
      }
      throw fail("Unterminated JSON string");
    }

    private char readHex4() {
      if (pos + 4 > len) throw fail("Truncated \\uXXXX escape");
      int code = 0;
      for (int i = 0; i < 4; i++) {
        char h = src.charAt(pos++);
        int digit =
            (h >= '0' && h <= '9')
                ? h - '0'
                : (h >= 'a' && h <= 'f')
                    ? h - 'a' + 10
                    : (h >= 'A' && h <= 'F') ? h - 'A' + 10 : -1;
        if (digit < 0) throw fail("Invalid hex digit in \\uXXXX escape");
        code = (code << 4) | digit;
      }
      return (char) code;
    }

    private @Nullable Object readLiteral(String expected, @Nullable Object result) {
      if (!src.startsWith(expected, pos)) {
        throw fail("Invalid JSON token");
      }
      pos += expected.length();
      return result;
    }

    private BigDecimal readNumber() {
      int start = pos;
      if (src.charAt(pos) == '-') {
        pos++;
        if (pos >= len) throw fail("Incomplete negative JSON number");
      }
      char first = src.charAt(pos);
      if (first == '0') {
        pos++;
        if (pos < len && src.charAt(pos) >= '0' && src.charAt(pos) <= '9') {
          throw fail("Leading zero in JSON number");
        }
      } else if (first >= '1' && first <= '9') {
        pos++;
        while (pos < len && src.charAt(pos) >= '0' && src.charAt(pos) <= '9') pos++;
      } else {
        throw fail("Invalid JSON number");
      }
      if (pos < len && src.charAt(pos) == '.') {
        pos++;
        if (pos >= len || src.charAt(pos) < '0' || src.charAt(pos) > '9') {
          throw fail("Expected digit after decimal point");
        }
        while (pos < len && src.charAt(pos) >= '0' && src.charAt(pos) <= '9') pos++;
      }
      if (pos < len && (src.charAt(pos) == 'e' || src.charAt(pos) == 'E')) {
        pos++;
        if (pos < len && (src.charAt(pos) == '+' || src.charAt(pos) == '-')) pos++;
        if (pos >= len || src.charAt(pos) < '0' || src.charAt(pos) > '9') {
          throw fail("Expected digit in JSON exponent");
        }
        while (pos < len && src.charAt(pos) >= '0' && src.charAt(pos) <= '9') pos++;
      }
      try {
        return new BigDecimal(src.substring(start, pos));
      } catch (NumberFormatException overflow) {
        throw fail("Invalid JSON numeric literal");
      }
    }
  }
}
