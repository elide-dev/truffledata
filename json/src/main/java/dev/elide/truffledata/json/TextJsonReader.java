package dev.elide.truffledata.json;

import java.util.Arrays;
import org.jspecify.annotations.Nullable;

/** String input for the tree and streaming APIs. Only the current scalar is materialized. */
final class TextJsonReader extends JsonReader {
  // One byte per open container. The root starts at zero in a fresh stack.
  private static final byte ROOT = 0;
  private static final byte DONE = 1;
  private static final byte FIRST_KEY = 2;
  private static final byte KEY = 3;
  private static final byte VALUE = 4;
  private static final byte FIRST_ITEM = 5;
  private static final byte ITEM = 6;

  private final String src;
  private final int len;
  private final JsonFormatOptions options;
  private final JsonCodec.ReadOptions syntax;
  private int pos;
  private byte[] stack = new byte[16];
  private int depth;
  private @Nullable Token token;
  private String text = "";
  private boolean bool;

  TextJsonReader(String src, JsonFormatOptions options) {
    this(src, options, JsonCodec.ReadOptions.STRICT);
  }

  TextJsonReader(String src, JsonFormatOptions options, JsonCodec.ReadOptions syntax) {
    this.syntax = syntax;
    this.src = src;
    this.len = src.length();
    this.options = options;
  }

  @Override
  public Token peek() {
    if (token == null) token = scan();
    return token;
  }

  @Override
  void consume(Token expected) {
    switch (expected) {
      case BEGIN_ARRAY, BEGIN_OBJECT -> {
        if (++depth == stack.length) stack = Arrays.copyOf(stack, depth * 2);
        stack[depth] = expected == Token.BEGIN_ARRAY ? FIRST_ITEM : FIRST_KEY;
      }
      case END_ARRAY, END_OBJECT -> depth--;
      default -> {}
    }
    token = null;
  }

  @Override
  String text() {
    return text;
  }

  @Override
  boolean bool() {
    return bool;
  }

  private boolean match(char c) {
    if (pos >= len || src.charAt(pos) != c) return false;
    pos++;
    return true;
  }

  private String readName() {
    Hint h = hint();
    if (h != null
        && src.startsWith(h.name, pos + 1)
        && pos < len - h.name.length() - 1
        && src.charAt(pos + 1 + h.name.length()) == '"') {
      pos += h.name.length() + 2;
      return hit(h);
    }
    return remember(readString());
  }

  @Override
  public @Nullable String tryName() {
    if (token == null && stack[depth] == KEY) {
      Hint h = hint();
      if (h != null && src.startsWith(h.member, pos)) {
        pos += h.member.length();
        stack[depth] = VALUE;
        return hit(h);
      }
    }
    return peek() == Token.NAME ? nextName() : null;
  }

  @Override
  public @Nullable String tryString() {
    if (token == null && stack[depth] == VALUE && pos < len && src.charAt(pos) == '"') {
      stack[depth] = KEY;
      return readString();
    }
    return peek() == Token.STRING ? nextString() : null;
  }

  private Token scan() {
    skipWhitespace();
    byte state = stack[depth];
    switch (state) {
      case DONE -> {
        if (pos != len) throw fail("Trailing JSON content");
        return Token.END_DOCUMENT;
      }
      case FIRST_KEY, KEY -> {
        if (match('}')) return Token.END_OBJECT;
        if (state == KEY) {
          if (!match(',')) throw fail("Expected ',' or '}'");
          skipWhitespace();
          if (syntax.trailingComma() && match('}')) return Token.END_OBJECT;
        }
        if (pos < len && src.charAt(pos) == '"') text = readName();
        else if (syntax.unquoted()) text = bare();
        else throw fail("Expected JSON object key");
        skipWhitespace();
        if (!match(':')) throw fail("Expected ':' after JSON object key");
        stack[depth] = VALUE;
        return Token.NAME;
      }
      case FIRST_ITEM, ITEM -> {
        if (match(']')) return Token.END_ARRAY;
        if (state == ITEM) {
          if (!match(',')) throw fail("Expected ',' or ']'");
          skipWhitespace();
          if (syntax.trailingComma() && match(']')) return Token.END_ARRAY;
        }
        stack[depth] = ITEM;
      }
      case ROOT -> stack[depth] = DONE;
      case VALUE -> stack[depth] = KEY;
      default -> throw new AssertionError(state);
    }
    if (pos == len) throw fail("Unexpected end of JSON input");
    if (syntax.unquoted() && "{[\"".indexOf(src.charAt(pos)) < 0) {
      text = bare();
      return switch (text) {
        case "true", "false" -> {
          bool = text.equals("true");
          yield Token.BOOLEAN;
        }
        case "null" -> Token.NULL;
        default -> numericLiteral(text) ? Token.NUMBER : Token.STRING;
      };
    }
    return switch (src.charAt(pos)) {
      case '{', '[' -> {
        if (depth >= options.maxDepth()) throw fail("JSON nesting limit exceeded");
        yield src.charAt(pos++) == '{' ? Token.BEGIN_OBJECT : Token.BEGIN_ARRAY;
      }
      case '"' -> {
        text = readString();
        yield Token.STRING;
      }
      case 't', 'f' -> {
        bool = src.charAt(pos) == 't';
        literal(bool ? "true" : "false");
        yield Token.BOOLEAN;
      }
      case 'n' -> {
        literal("null");
        yield Token.NULL;
      }
      case '-', '0', '1', '2', '3', '4', '5', '6', '7', '8', '9' -> {
        text = readNumber();
        yield Token.NUMBER;
      }
      default -> throw fail("Expected JSON value");
    };
  }

  private String bare() {
    int start = pos;
    while (pos < len) {
      char c = src.charAt(pos);
      if (c <= ' '
          || "{}[],:\"\\".indexOf(c) >= 0
          || (syntax.comments() && (src.startsWith("//", pos) || src.startsWith("/*", pos)))) break;
      if (Character.isSurrogate(c)) {
        if (!Character.isHighSurrogate(c)
            || pos + 1 == len
            || !Character.isLowSurrogate(src.charAt(pos + 1))) throw fail("Unpaired surrogate");
        pos++;
      }
      pos++;
    }
    if (pos == start) throw fail("Expected unquoted string");
    return src.substring(start, pos);
  }

  private static boolean numericLiteral(String value) {
    if ("-0123456789".indexOf(value.charAt(0)) < 0) return false;
    TextJsonReader probe = new TextJsonReader(value, JsonFormatOptions.STRICT);
    try {
      probe.readNumber();
      return probe.pos == value.length();
    } catch (IllegalArgumentException invalid) {
      return false;
    }
  }

  private void literal(String expected) {
    if (!src.startsWith(expected, pos)) throw fail("Invalid JSON token");
    pos += expected.length();
  }

  private void skipWhitespace() {
    while (pos < len) {
      char c = src.charAt(pos);
      if (c == ' ' || c == '\t' || c == '\n' || c == '\r') pos++;
      else if (syntax.comments() && src.startsWith("//", pos)) {
        pos += 2;
        while (pos < len && src.charAt(pos) != '\n' && src.charAt(pos) != '\r') pos++;
      } else if (syntax.comments() && src.startsWith("/*", pos)) {
        int end = src.indexOf("*/", pos + 2);
        if (end < 0) throw fail("Unterminated block comment");
        pos = end + 2;
      } else break;
    }
  }

  private IllegalArgumentException fail(String message) {
    return new IllegalArgumentException(message + " at offset " + pos);
  }

  private String readString() {
    pos++; // '"'
    int start = pos;
    for (int cursor = start; cursor < len; cursor++) {
      char c = src.charAt(cursor);
      if (c == '"') {
        pos = cursor + 1;
        return src.substring(start, cursor);
      }
      if (c == '\\' || c < 0x20 || Character.isSurrogate(c)) break;
    }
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
          } else if (options.surrogatePolicy() == SurrogatePolicy.PRESERVE_UNPAIRED_CODE_UNITS) {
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
            if (pos + 5 < len && src.charAt(pos) == '\\' && src.charAt(pos + 1) == 'u') {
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
              : (h >= 'a' && h <= 'f') ? h - 'a' + 10 : (h >= 'A' && h <= 'F') ? h - 'A' + 10 : -1;
      if (digit < 0) throw fail("Invalid hex digit in \\uXXXX escape");
      code = (code << 4) | digit;
    }
    return (char) code;
  }

  private String readNumber() {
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
    return src.substring(start, pos);
  }
}
