package dev.elide.truffledata.protobuf;

import dev.elide.truffledata.*;
import java.math.BigDecimal;
import java.math.BigInteger;
import java.nio.ByteBuffer;
import java.util.*;
import org.jspecify.annotations.Nullable;

/** Streaming ProtoJSON into owned contract rows; zero external JSON library dependencies. */
final class ProtoJson {
  private static final java.util.regex.Pattern DURATION =
      java.util.regex.Pattern.compile("(-?)([0-9]+)(?:\\.([0-9]+))?s");
  private static final java.util.regex.Pattern TIMESTAMP =
      java.util.regex.Pattern.compile(
          "([0-9]{4})-([0-9]{2})-([0-9]{2})T([0-9]{2}):([0-9]{2}):([0-9]{2})(?:\\.([0-9]+))?(Z|[+-][0-9]{2}:[0-9]{2})");
  private final Reader input;
  private final ProtoRow.Budget budget;
  private final Map<String, ProtoPlan> anyTypes;
  private final int maxText;
  private final int depthLimit;

  private ProtoJson(
      ProtoPlan plan,
      String json,
      Map<String, ProtoPlan> anyTypes,
      ProtoRow.Budget budget,
      int depthLimit) {
    if (json.length() > plan.model.maxWireBytes / 2)
      throw bad("Protobuf JSON input budget exceeded");
    input = new Reader(json);
    this.budget = budget;
    this.depthLimit = Math.min(depthLimit, plan.maxDepth());
    this.anyTypes = anyTypes;
    maxText = plan.maxWireBytes() / 2;
  }

  static ProtoRow decode(ProtoPlan plan, String json, List<ProtoPlan> registry) {
    Map<String, ProtoPlan> anyTypes = new HashMap<>();
    for (ProtoPlan registered : registry)
      if (anyTypes.put(registered.name(), registered) != null) throw bad("Duplicate Any type");
    ProtoJson parser =
        new ProtoJson(plan, json, anyTypes, new ProtoRow.Budget(plan.limits()), plan.maxDepth());
    try {
      ProtoRow row = parser.message(plan, 1);
      if (parser.input.peek() != Token.END_DOCUMENT) throw bad("Trailing JSON input");
      return row;
    } catch (ContractViolation e) {
      throw e;
    } catch (IllegalStateException
        | IllegalArgumentException
        | ArithmeticException
        | java.time.DateTimeException e) {
      throw bad("Invalid ProtoJSON");
    }
  }

  private static ContractViolation bad(String message) {
    return new ContractViolation(message);
  }

  private ProtoRow message(ProtoPlan plan, int depth) {
    if (depth > depthLimit) throw bad("JSON nesting budget exceeded");
    budget.cells(plan.size());
    if (plan.jsonType() != ProtoJsonType.ORDINARY) return special(plan, depth);
    var builder = plan.newBuilder();
    boolean[] seen = new boolean[plan.size()];
    input.beginObject();
    while (input.hasNext()) {
      String name = input.nextName();
      int ordinal = -1;
      for (int i = 0; i < plan.size(); i++) {
        var f = plan.field(i);
        if (f.name().equals(name) || f.jsonName().equals(name)) {
          if (ordinal != -1) throw bad("Ambiguous JSON field spelling");
          ordinal = i;
        }
      }
      if (ordinal == -1) throw bad("Unknown JSON field: " + name);
      if (seen[ordinal]) throw bad("Duplicate JSON field: " + name);
      seen[ordinal] = true;
      var field = plan.field(ordinal);
      if (input.peek() == Token.NULL
          && (field.repeated() || (!nullEnum(field) && !valueMessage(plan, ordinal)))) {
        input.nextNull();
        continue;
      }
      if (field.oneof() >= 0)
        for (int i = 0; i < plan.size(); i++)
          if (i != ordinal && builder.has(i) && plan.field(i).oneof() == field.oneof())
            throw bad("Multiple JSON oneof members");
      Object value;
      if (field.map()) value = map(plan.nested(ordinal), depth + 1);
      else if (field.repeated()) {
        input.beginArray();
        List<Object> items = new ArrayList<>();
        while (input.hasNext()) {
          budget.cells(1);
          items.add(value(plan, ordinal, depth));
        }
        input.endArray();
        value = new DataArray(items.toArray());
      } else value = value(plan, ordinal, depth);
      builder.set(ordinal, value);
    }
    input.endObject();
    return builder.build();
  }

  private DataArray map(ProtoPlan entry, int depth) {
    if (depth > depthLimit) throw bad("JSON map nesting budget exceeded");
    input.beginObject();
    Map<Object, ProtoRow> items = new LinkedHashMap<>();
    while (input.hasNext()) {
      budget.cells(1L + entry.size());
      String key = input.nextName();
      Object normalized =
          switch (entry.field(0).kind()) {
            case STRING -> {
              budget.bytes(2L * key.length());
              yield key;
            }
            case BOOL ->
                switch (key) {
                  case "true" -> true;
                  case "false" -> false;
                  default -> throw bad("Invalid boolean map key");
                };
            default -> {
              if (!key.matches("-?[0-9]+")) throw bad("Invalid integer map key");
              yield integer(entry.field(0).kind(), key);
            }
          };
      Object value = value(entry, 1, depth);
      ProtoRow row = entry.newBuilder().set(0, normalized).set(1, value).build();
      if (items.put(ProtoRow.mapKey(normalized), row) != null) throw bad("Duplicate JSON map key");
    }
    input.endObject();
    return new DataArray(items.values().toArray());
  }

  private Object value(ProtoPlan plan, int ordinal, int depth) {
    var field = plan.field(ordinal);
    if (field.kind().message()) {
      if (input.peek() == Token.NULL && !valueMessage(plan, ordinal))
        throw bad("Null repeated element or map value");
      return message(plan.nested(ordinal), depth + 1);
    }
    if (input.peek() == Token.NULL) {
      if (!nullEnum(field)) throw bad("Null repeated element or map value");
      input.nextNull();
      return 0L;
    }
    return switch (field.kind()) {
      case BOOL -> input.nextBoolean();
      case STRING -> {
        if (input.peek() != Token.STRING) throw bad("Expected JSON string");
        String text = input.nextString();
        budget.bytes(2L * text.length());
        yield text;
      }
      case BYTES -> {
        if (input.peek() != Token.STRING) throw bad("Expected base64 string");
        String text = input.nextString();
        int padding = text.endsWith("==") ? 2 : text.endsWith("=") ? 1 : 0;
        long decoded = (long) text.length() * 6 / 8 - padding;
        if (decoded < 0) throw bad("Invalid base64 padding");
        budget.cells(decoded);
        byte[] bytes =
            (text.indexOf('-') >= 0 || text.indexOf('_') >= 0
                    ? Base64.getUrlDecoder()
                    : Base64.getDecoder())
                .decode(text);
        yield DataArray.copyOfBytes(ByteBuffer.wrap(bytes));
      }
      case FLOAT, DOUBLE -> {
        boolean quoted = input.peek() == Token.STRING;
        String text = input.nextScalarText();
        double number =
            switch (text) {
              case "NaN" -> Double.NaN;
              case "Infinity" -> Double.POSITIVE_INFINITY;
              case "-Infinity" -> Double.NEGATIVE_INFINITY;
              default -> {
                double n = Double.parseDouble(text);
                if (!Double.isFinite(n)) throw bad("JSON floating point overflow");
                yield n;
              }
            };
        if (!Double.isFinite(number) && !quoted) throw bad("Non-finite numbers must be quoted");
        if (field.kind() == ProtoPlan.Kind.FLOAT) {
          float rounded = (float) number;
          if (Double.isFinite(number) && !Float.isFinite(rounded)) throw bad("JSON float overflow");
          number = rounded;
        }
        yield number;
      }
      case ENUM -> {
        String text = input.nextScalarText();
        var enumeration = Objects.requireNonNull(field.enumType());
        Integer named = enumeration.values().get(text);
        long number = named == null ? decimalInteger(text).intValueExact() : named.longValue();
        if (!enumeration.accepts((int) number)) throw bad("Unknown closed-enum number");
        yield number;
      }
      default -> integer(field.kind(), input.nextScalarText());
    };
  }

  private static boolean valueMessage(ProtoPlan plan, int ordinal) {
    return plan.field(ordinal).kind().message()
        && plan.nested(ordinal).jsonType() == ProtoJsonType.VALUE;
  }

  private ProtoRow special(ProtoPlan plan, int depth) {
    var builder = plan.newBuilder();
    switch (plan.jsonType()) {
      case WRAPPER -> {
        if (input.peek() == Token.NULL)
          throw bad("Null wrapper requires an enclosing nullable field");
        builder.set(plan.ordinal(1), value(plan, plan.ordinal(1), depth));
      }
      case TIMESTAMP, DURATION -> {
        if (input.peek() != Token.STRING) throw bad("Expected time string");
        String text = input.nextString();
        if (text.length() > 128) throw bad("Time token budget");
        long[] parts =
            plan.jsonType() == ProtoJsonType.TIMESTAMP ? timestamp(text) : duration(text);
        builder.set(plan.ordinal(1), parts[0]).set(plan.ordinal(2), parts[1]);
      }
      case FIELD_MASK -> {
        if (input.peek() != Token.STRING) throw bad("Expected FieldMask string");
        String text = input.nextString();
        List<Object> paths = new ArrayList<>();
        for (String path : text.split(",", -1)) {
          if (path.isEmpty()) continue;
          budget.cells(1);
          StringBuilder converted = new StringBuilder();
          for (int i = 0; i < path.length(); i++) {
            char c = path.charAt(i);
            if (c >= 'A' && c <= 'Z') converted.append('_').append((char) (c + 32));
            else converted.append(c);
          }
          budget.bytes(2L * converted.length());
          paths.add(converted.toString());
        }
        builder.set(plan.ordinal(1), new DataArray(paths.toArray()));
      }
      case STRUCT -> builder.set(plan.ordinal(1), map(plan.nested(plan.ordinal(1)), depth + 1));
      case LIST_VALUE -> {
        input.beginArray();
        List<Object> items = new ArrayList<>();
        while (input.hasNext()) {
          budget.cells(1);
          items.add(value(plan, plan.ordinal(1), depth));
        }
        input.endArray();
        builder.set(plan.ordinal(1), new DataArray(items.toArray()));
      }
      case VALUE -> {
        int number =
            switch (input.peek()) {
              case NULL -> 1;
              case NUMBER -> 2;
              case STRING -> 3;
              case BOOLEAN -> 4;
              case BEGIN_OBJECT -> 5;
              case BEGIN_ARRAY -> 6;
              default -> throw bad("Invalid Value token");
            };
        builder.set(plan.ordinal(number), value(plan, plan.ordinal(number), depth));
      }
      case ANY -> {
        return any(plan, depth);
      }
      default -> throw bad("Invalid JSON dispatch");
    }
    return builder.build();
  }

  private static long fraction(String text) {
    if (text.isEmpty() || text.length() > 9 || !text.chars().allMatch(c -> c >= '0' && c <= '9'))
      throw bad("Invalid nanoseconds");
    long value = Long.parseLong(text);
    for (int i = text.length(); i < 9; i++) value *= 10;
    return value;
  }

  private static long[] duration(String text) {
    var match = DURATION.matcher(text);
    if (!match.matches()) throw bad("Invalid Duration");
    long seconds = Long.parseLong(match.group(2));
    String fractional = match.group(3);
    long nanos = fractional == null ? 0 : fraction(fractional);
    if (seconds > 315576000000L) throw bad("Duration range");
    boolean negative = !match.group(1).isEmpty();
    return new long[] {negative ? -seconds : seconds, negative ? -nanos : nanos};
  }

  private static long[] timestamp(String text) {
    var match = TIMESTAMP.matcher(text);
    if (!match.matches()) throw bad("Invalid Timestamp");
    int year = Integer.parseInt(match.group(1));
    if (year == 0) throw bad("Timestamp year");
    var date =
        java.time.LocalDateTime.of(
            year,
            Integer.parseInt(match.group(2)),
            Integer.parseInt(match.group(3)),
            Integer.parseInt(match.group(4)),
            Integer.parseInt(match.group(5)),
            Integer.parseInt(match.group(6)));
    String zone = match.group(8);
    int offset = 0;
    if (!zone.equals("Z")) {
      int hour = Integer.parseInt(zone.substring(1, 3)),
          minute = Integer.parseInt(zone.substring(4));
      if (hour > 23 || minute > 59) throw bad("Timestamp offset");
      offset = (hour * 3600 + minute * 60) * (zone.charAt(0) == '-' ? -1 : 1);
    }
    long seconds = date.toEpochSecond(java.time.ZoneOffset.UTC) - offset;
    if (seconds < -62135596800L || seconds > 253402300799L) throw bad("Timestamp range");
    String fractional = match.group(7);
    return new long[] {seconds, fractional == null ? 0 : fraction(fractional)};
  }

  private ProtoRow any(ProtoPlan plan, int depth) {
    input.beginObject();
    String typeUrl = "";
    boolean sawType = false;
    Writer output = new Writer();
    output.beginObject();
    while (input.hasNext()) {
      String name = input.nextName();
      if (name.equals("@type")) {
        if (sawType || input.peek() != Token.STRING) throw bad("Invalid Any type URL");
        sawType = true;
        typeUrl = input.nextString();
      } else {
        output.name(name);
        copyJson(output, depth + 1);
      }
    }
    input.endObject();
    output.endObject();
    String buffered = output.toString();
    if (!sawType) {
      if (!buffered.equals("{}")) throw bad("Missing Any type URL");
      return plan.newBuilder().build();
    }
    int slash = typeUrl.lastIndexOf('/');
    ProtoPlan target = slash < 0 ? null : anyTypes.get(typeUrl.substring(slash + 1));
    if (target == null) throw bad("Unregistered Any type");
    ProtoJson nested = new ProtoJson(target, buffered, anyTypes, budget, depthLimit);
    ProtoRow value;
    if (target.jsonType() == ProtoJsonType.ORDINARY) value = nested.message(target, depth + 1);
    else {
      nested.input.beginObject();
      if (!nested.input.hasNext()) {
        value = target.newBuilder().build();
      } else {
        if (!nested.input.nextName().equals("value")) throw bad("Unknown Any member");
        value = nested.message(target, depth + 1);
        if (nested.input.hasNext()) throw bad("Unknown Any member");
      }
      nested.input.endObject();
    }
    if (nested.input.peek() != Token.END_DOCUMENT) throw bad("Trailing Any input");
    byte[] wire = target.encode(value);
    budget.cells(wire.length);
    budget.bytes(typeUrl.length() * 2L);
    return plan.newBuilder()
        .set(plan.ordinal(1), typeUrl)
        .set(plan.ordinal(2), DataArray.copyOfBytes(wire))
        .build();
  }

  private void copyJson(Writer output, int depth) {
    if (depth > depthLimit) throw bad("Any JSON nesting budget");
    budget.cells(1);
    switch (input.peek()) {
      case BEGIN_OBJECT -> {
        input.beginObject();
        output.beginObject();
        while (input.hasNext()) {
          output.name(input.nextName());
          copyJson(output, depth + 1);
        }
        input.endObject();
        output.endObject();
      }
      case BEGIN_ARRAY -> {
        input.beginArray();
        output.beginArray();
        while (input.hasNext()) copyJson(output, depth + 1);
        input.endArray();
        output.endArray();
      }
      case STRING -> output.value(input.nextString());
      case NUMBER -> output.rawNumber(input.nextNumber());
      case BOOLEAN -> output.value(input.nextBoolean());
      case NULL -> {
        input.nextNull();
        output.nullValue();
      }
      default -> throw bad("Invalid Any JSON");
    }
    if (output.length() > maxText) throw bad("Any text buffer budget");
  }

  private static boolean nullEnum(ProtoPlan.FieldPlan field) {
    var enumeration = field.enumType();
    return enumeration != null && enumeration.name().equals("google.protobuf.NullValue");
  }

  private static BigInteger decimalInteger(String text) {
    if (text.length() > 128) throw bad("JSON integer token budget exceeded");
    BigDecimal value = new BigDecimal(text);
    if (value.signum() != 0 && (long) value.precision() - value.scale() > 20)
      throw bad("JSON integer overflow");
    if (value.signum() == 0) return BigInteger.ZERO;
    if (value.scale() > 128) throw bad("Fractional JSON integer");
    return value.toBigIntegerExact();
  }

  private static Object integer(ProtoPlan.Kind kind, String text) {
    BigInteger value = decimalInteger(text);
    return kind == ProtoPlan.Kind.UINT64 || kind == ProtoPlan.Kind.FIXED64
        ? Values.normalize(value)
        : value.longValueExact();
  }

  private enum Token {
    BEGIN_OBJECT,
    END_OBJECT,
    BEGIN_ARRAY,
    END_ARRAY,
    NAME,
    STRING,
    NUMBER,
    BOOLEAN,
    NULL,
    END_DOCUMENT
  }

  /** Strict RFC 8259 streaming reader replacing Google Gson's {@code JsonReader}. */
  private static final class Reader {
    private static final int CTX_ROOT = 0;
    private static final int CTX_EMPTY_OBJECT = 1;
    private static final int CTX_NONEMPTY_OBJECT = 2;
    private static final int CTX_DANGLING_NAME = 3;
    private static final int CTX_EMPTY_ARRAY = 4;
    private static final int CTX_NONEMPTY_ARRAY = 5;
    private static final int CTX_CLOSED_ROOT = 6;

    private final String src;
    private final int len;
    private int pos;
    private int[] stack = new int[32];
    private int stackSize = 1;
    private @Nullable Token peeked = null;
    private String peekedText = "";
    private boolean peekedBool;

    Reader(String src) {
      this.src = src;
      this.len = src.length();
      this.stack[0] = CTX_ROOT;
    }

    private void push(int state) {
      if (stackSize == stack.length) stack = Arrays.copyOf(stack, stack.length * 2);
      stack[stackSize++] = state;
    }

    private void skipWs() {
      while (pos < len) {
        char c = src.charAt(pos);
        if (c == ' ' || c == '\t' || c == '\n' || c == '\r') pos++;
        else break;
      }
    }

    Token peek() {
      if (peeked != null) return peeked;
      int top = stack[stackSize - 1];
      switch (top) {
        case CTX_EMPTY_OBJECT -> {
          skipWs();
          if (pos >= len) throw new IllegalStateException("Unterminated object");
          char c = src.charAt(pos);
          if (c == '}') {
            pos++;
            return peeked = Token.END_OBJECT;
          }
          if (c != '"') throw new IllegalStateException("Expected member name");
          stack[stackSize - 1] = CTX_DANGLING_NAME;
          peekedText = scanString();
          skipWs();
          if (pos >= len || src.charAt(pos++) != ':')
            throw new IllegalStateException("Expected ':'");
          return peeked = Token.NAME;
        }
        case CTX_NONEMPTY_OBJECT -> {
          skipWs();
          if (pos >= len) throw new IllegalStateException("Unterminated object");
          char c = src.charAt(pos++);
          if (c == '}') return peeked = Token.END_OBJECT;
          if (c != ',') throw new IllegalStateException("Expected ',' or '}'");
          skipWs();
          if (pos >= len || src.charAt(pos) != '"')
            throw new IllegalStateException("Expected member name after ','");
          stack[stackSize - 1] = CTX_DANGLING_NAME;
          peekedText = scanString();
          skipWs();
          if (pos >= len || src.charAt(pos++) != ':')
            throw new IllegalStateException("Expected ':'");
          return peeked = Token.NAME;
        }
        case CTX_DANGLING_NAME -> stack[stackSize - 1] = CTX_NONEMPTY_OBJECT;
        case CTX_EMPTY_ARRAY -> {
          skipWs();
          if (pos >= len) throw new IllegalStateException("Unterminated array");
          if (src.charAt(pos) == ']') {
            pos++;
            return peeked = Token.END_ARRAY;
          }
          stack[stackSize - 1] = CTX_NONEMPTY_ARRAY;
        }
        case CTX_NONEMPTY_ARRAY -> {
          skipWs();
          if (pos >= len) throw new IllegalStateException("Unterminated array");
          char c = src.charAt(pos++);
          if (c == ']') return peeked = Token.END_ARRAY;
          if (c != ',') throw new IllegalStateException("Expected ',' or ']'");
        }
        case CTX_ROOT -> stack[stackSize - 1] = CTX_CLOSED_ROOT;
        case CTX_CLOSED_ROOT -> {
          skipWs();
          if (pos == len) return peeked = Token.END_DOCUMENT;
          throw new IllegalStateException("Trailing content");
        }
      }

      skipWs();
      if (pos >= len) throw new IllegalStateException("Expected JSON value");
      char c = src.charAt(pos);
      return switch (c) {
        case '{' -> {
          pos++;
          yield peeked = Token.BEGIN_OBJECT;
        }
        case '[' -> {
          pos++;
          yield peeked = Token.BEGIN_ARRAY;
        }
        case '"' -> {
          peekedText = scanString();
          yield peeked = Token.STRING;
        }
        case 't' -> {
          requireKeyword("true");
          peekedBool = true;
          yield peeked = Token.BOOLEAN;
        }
        case 'f' -> {
          requireKeyword("false");
          peekedBool = false;
          yield peeked = Token.BOOLEAN;
        }
        case 'n' -> {
          requireKeyword("null");
          yield peeked = Token.NULL;
        }
        case '-', '0', '1', '2', '3', '4', '5', '6', '7', '8', '9' -> {
          peekedText = scanNumber();
          yield peeked = Token.NUMBER;
        }
        default -> throw new IllegalStateException("Unexpected token");
      };
    }

    boolean hasNext() {
      Token t = peek();
      return t != Token.END_OBJECT && t != Token.END_ARRAY && t != Token.END_DOCUMENT;
    }

    void beginObject() {
      if (peek() != Token.BEGIN_OBJECT) throw new IllegalStateException("Expected '{'");
      push(CTX_EMPTY_OBJECT);
      peeked = null;
    }

    void endObject() {
      if (peek() != Token.END_OBJECT) throw new IllegalStateException("Expected '}'");
      stackSize--;
      peeked = null;
    }

    void beginArray() {
      if (peek() != Token.BEGIN_ARRAY) throw new IllegalStateException("Expected '['");
      push(CTX_EMPTY_ARRAY);
      peeked = null;
    }

    void endArray() {
      if (peek() != Token.END_ARRAY) throw new IllegalStateException("Expected ']'");
      stackSize--;
      peeked = null;
    }

    String nextName() {
      if (peek() != Token.NAME) throw new IllegalStateException("Expected name");
      peeked = null;
      return peekedText;
    }

    String nextString() {
      if (peek() != Token.STRING) throw new IllegalStateException("Expected string");
      peeked = null;
      return peekedText;
    }

    String nextNumber() {
      if (peek() != Token.NUMBER) throw new IllegalStateException("Expected number");
      peeked = null;
      return peekedText;
    }

    String nextScalarText() {
      Token t = peek();
      if (t != Token.STRING && t != Token.NUMBER)
        throw new IllegalStateException("Expected string or number");
      peeked = null;
      return peekedText;
    }

    boolean nextBoolean() {
      if (peek() != Token.BOOLEAN) throw new IllegalStateException("Expected boolean");
      peeked = null;
      return peekedBool;
    }

    void nextNull() {
      if (peek() != Token.NULL) throw new IllegalStateException("Expected null");
      peeked = null;
    }

    private void requireKeyword(String kw) {
      if (!src.startsWith(kw, pos)) throw new IllegalStateException("Invalid keyword");
      int end = pos + kw.length();
      if (end < len) {
        char next = src.charAt(end);
        if (Character.isLetterOrDigit(next) || next == '_' || next == '.' || next == '+' || next == '-')
          throw new IllegalStateException("Malformed keyword");
      }
      pos = end;
    }

    private String scanString() {
      pos++; // '"'
      StringBuilder sb = new StringBuilder();
      while (pos < len) {
        char c = src.charAt(pos++);
        if (c == '"') return sb.toString();
        if (c < 0x20) throw new IllegalStateException("Control char in string");
        if (c != '\\') {
          sb.append(c);
          continue;
        }
        if (pos >= len) throw new IllegalStateException("Unterminated escape");
        char esc = src.charAt(pos++);
        switch (esc) {
          case '"', '\\', '/' -> sb.append(esc);
          case 'b' -> sb.append('\b');
          case 'f' -> sb.append('\f');
          case 'n' -> sb.append('\n');
          case 'r' -> sb.append('\r');
          case 't' -> sb.append('\t');
          case 'u' -> sb.append(readHex4());
          default -> throw new IllegalStateException("Invalid escape");
        }
      }
      throw new IllegalStateException("Unterminated string");
    }

    private char readHex4() {
      if (pos + 4 > len) throw new IllegalStateException("Truncated unicode escape");
      int v = 0;
      for (int i = 0; i < 4; i++) {
        char h = src.charAt(pos++);
        int d =
            (h >= '0' && h <= '9')
                ? h - '0'
                : (h >= 'a' && h <= 'f')
                    ? h - 'a' + 10
                    : (h >= 'A' && h <= 'F') ? h - 'A' + 10 : -1;
        if (d < 0) throw new IllegalStateException("Invalid unicode escape");
        v = (v << 4) | d;
      }
      return (char) v;
    }

    private String scanNumber() {
      int start = pos;
      if (src.charAt(pos) == '-') {
        pos++;
        if (pos >= len) throw new IllegalStateException("Incomplete negative number");
      }
      char first = src.charAt(pos);
      if (first == '0') {
        pos++;
        if (pos < len && src.charAt(pos) >= '0' && src.charAt(pos) <= '9')
          throw new IllegalStateException("Leading zero");
      } else if (first >= '1' && first <= '9') {
        pos++;
        while (pos < len && src.charAt(pos) >= '0' && src.charAt(pos) <= '9') pos++;
      } else {
        throw new IllegalStateException("Invalid number");
      }
      if (pos < len && src.charAt(pos) == '.') {
        pos++;
        if (pos >= len || src.charAt(pos) < '0' || src.charAt(pos) > '9')
          throw new IllegalStateException("Expected fraction digit");
        while (pos < len && src.charAt(pos) >= '0' && src.charAt(pos) <= '9') pos++;
      }
      if (pos < len && (src.charAt(pos) == 'e' || src.charAt(pos) == 'E')) {
        pos++;
        if (pos < len && (src.charAt(pos) == '+' || src.charAt(pos) == '-')) pos++;
        if (pos >= len || src.charAt(pos) < '0' || src.charAt(pos) > '9')
          throw new IllegalStateException("Expected exponent digit");
        while (pos < len && src.charAt(pos) >= '0' && src.charAt(pos) <= '9') pos++;
      }
      return src.substring(start, pos);
    }
  }

  /** Compact streaming JSON writer for {@code google.protobuf.Any} re-buffering. */
  private static final class Writer {
    private static final char[] HEX = "0123456789abcdef".toCharArray();
    private final StringBuilder out = new StringBuilder();
    private boolean[] needComma = new boolean[32];
    private int depth;
    private boolean afterName;

    int length() {
      return out.length();
    }

    private void beforeValue() {
      if (afterName) {
        afterName = false;
        return;
      }
      if (depth > 0) {
        if (needComma[depth - 1]) out.append(',');
        needComma[depth - 1] = true;
      }
    }

    private void pushContainer() {
      if (depth == needComma.length) needComma = Arrays.copyOf(needComma, needComma.length * 2);
      needComma[depth++] = false;
    }

    void beginObject() {
      beforeValue();
      out.append('{');
      pushContainer();
    }

    void endObject() {
      depth--;
      out.append('}');
    }

    void beginArray() {
      beforeValue();
      out.append('[');
      pushContainer();
    }

    void endArray() {
      depth--;
      out.append(']');
    }

    void name(String key) {
      if (needComma[depth - 1]) out.append(',');
      needComma[depth - 1] = true;
      quote(key);
      out.append(':');
      afterName = true;
    }

    void value(String s) {
      beforeValue();
      quote(s);
    }

    void value(boolean b) {
      beforeValue();
      out.append(b);
    }

    void nullValue() {
      beforeValue();
      out.append("null");
    }

    void rawNumber(String num) {
      beforeValue();
      out.append(num);
    }

    private void quote(String s) {
      out.append('"');
      for (int i = 0; i < s.length(); i++) {
        char c = s.charAt(i);
        switch (c) {
          case '"' -> out.append("\\\"");
          case '\\' -> out.append("\\\\");
          case '\b' -> out.append("\\b");
          case '\f' -> out.append("\\f");
          case '\n' -> out.append("\\n");
          case '\r' -> out.append("\\r");
          case '\t' -> out.append('\t' == c ? "\\t" : "");
          default -> {
            if (c < 0x20 || Character.isSurrogate(c)) {
              out.append("\\u")
                  .append(HEX[(c >>> 12) & 0xF])
                  .append(HEX[(c >>> 8) & 0xF])
                  .append(HEX[(c >>> 4) & 0xF])
                  .append(HEX[c & 0xF]);
            } else {
              out.append(c);
            }
          }
        }
      }
      out.append('"');
    }

    @Override
    public String toString() {
      return out.toString();
    }
  }
}
