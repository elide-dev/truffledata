package dev.elide.truffledata.json;

import dev.elide.truffledata.tape.TapeValue;
import java.math.BigDecimal;
import java.math.BigInteger;
import java.util.ArrayList;
import java.util.Collection;
import java.util.HashSet;
import java.util.Map;
import java.util.Objects;
import org.jspecify.annotations.Nullable;

/**
 * Writes a single JSON document. Pair each object member name with exactly one value. Calls to
 * {@link #value} can mix Java trees and scoped tape views with explicitly written containers.
 * Discard the writer on failure. Instances are confined to the caller's thread.
 */
public final class JsonWriter {
  private static final class Scope {
    char close;
    boolean first;
    boolean pendingName;
    @Nullable HashSet<String> names;
  }

  private final JsonFormatOptions options;
  private final @Nullable String indentation;
  private final StringBuilder out = new StringBuilder(128);
  // Reuse state across siblings, including arrays of many similarly shaped records.
  private final ArrayList<Scope> scopes = new ArrayList<>();
  private int depth;

  public JsonWriter(JsonFormatOptions options) {
    this(options, options.indent() == 0 ? null : " ".repeat(options.indent()));
  }

  /** A null indent selects compact output. Non-null indentation must be JSON whitespace. */
  public JsonWriter(JsonFormatOptions options, @Nullable String indentation) {
    this.options = Objects.requireNonNull(options);
    if (indentation != null && !indentation.chars().allMatch(c -> " \t\r\n".indexOf(c) >= 0))
      throw new IllegalArgumentException("Invalid JSON indentation");
    this.indentation = indentation;
  }

  public void beginObject() {
    begin('{', '}');
  }

  public void endObject() {
    end('}');
  }

  public void beginArray() {
    begin('[', ']');
  }

  public void endArray() {
    end(']');
  }

  private void begin(char open, char close) {
    if (depth == options.maxDepth())
      throw new IllegalArgumentException("JSON nesting limit exceeded");
    beforeValue();
    if (scopes.size() == depth) scopes.add(new Scope());
    Scope scope = scopes.get(depth++);
    scope.close = close;
    scope.first = true;
    out.append(open);
  }

  private void end(char close) {
    if (depth == 0 || scopes.get(depth - 1).close != close)
      throw new IllegalStateException("Mismatched JSON container");
    Scope scope = scopes.get(depth - 1);
    if (scope.pendingName) throw new IllegalStateException("Missing JSON member value");
    depth--;
    if (scope.names != null) scope.names.clear();
    if (!scope.first) indent();
    out.append(close);
  }

  /** Starts an object member, applying the configured duplicate key policy to its decoded name. */
  public void name(String name) {
    Objects.requireNonNull(name);
    if (depth == 0 || scopes.get(depth - 1).close != '}')
      throw new IllegalStateException("Expected a JSON object");
    Scope scope = scopes.get(depth - 1);
    if (scope.pendingName) throw new IllegalStateException("Missing JSON member value");
    if (options.duplicateKeyPolicy() == DuplicateKeyPolicy.REJECT) {
      if (scope.names == null) scope.names = new HashSet<>();
      if (!scope.names.add(name))
        throw new IllegalArgumentException("Duplicate JSON member: " + name);
    }
    separate(scope);
    quote(name);
    out.append(indentation == null ? ":" : ": ");
    scope.pendingName = true;
  }

  private void beforeValue() {
    if (depth == 0) {
      if (!out.isEmpty()) throw new IllegalStateException("JSON document already written");
      return;
    }
    Scope scope = scopes.get(depth - 1);
    if (scope.close == ']') separate(scope);
    else if (scope.pendingName) scope.pendingName = false;
    else throw new IllegalStateException("Expected a JSON member name");
  }

  private void separate(Scope scope) {
    if (!scope.first) out.append(',');
    scope.first = false;
    indent();
  }

  private void indent() {
    if (indentation != null) out.append('\n').repeat(indentation, depth);
  }

  private void quote(String text) {
    JsonCodec.appendQuotedString(out, text, options.surrogatePolicy());
  }

  /** Writes a scalar, a string-keyed map, a collection, or a tape subtree during its lease. */
  public void value(@Nullable Object value) {
    if (value instanceof Map<?, ?> map) {
      beginObject();
      for (var entry : map.entrySet()) {
        if (!(entry.getKey() instanceof String key))
          throw new IllegalArgumentException("JSON object keys must be strings");
        name(key);
        value(entry.getValue());
      }
      endObject();
    } else if (value instanceof Collection<?> list) {
      beginArray();
      for (Object element : list) value(element);
      endArray();
    } else if (value instanceof TapeValue tape) {
      writeTape(tape);
    } else {
      beforeValue();
      switch (value) {
        case null -> out.append("null");
        case String s -> quote(s);
        case Boolean b -> out.append(b.booleanValue());
        case Integer i -> out.append(i.intValue());
        case Long l -> out.append(l.longValue());
        case Short s -> out.append(s.shortValue());
        case Byte b -> out.append(b.byteValue());
        case BigInteger i when i.getClass() == BigInteger.class -> out.append(i);
        case BigDecimal d when d.getClass() == BigDecimal.class -> out.append(d);
        case Double d -> {
          if (!Double.isFinite(d))
            throw new IllegalArgumentException("Non-finite JSON double: " + d);
          out.append(d.doubleValue());
        }
        case Float f -> {
          if (!Float.isFinite(f)) throw new IllegalArgumentException("Non-finite JSON float: " + f);
          out.append(f.floatValue());
        }
        case Number n -> writeCheckedNumber(n.toString());
        default ->
            throw new IllegalArgumentException(
                "Unsupported JSON value type: " + value.getClass().getName());
      }
    }
  }

  /** Preserve a JSON number's spelling without allowing arbitrary raw tokens. */
  public void number(String spelling) {
    beforeValue();
    writeCheckedNumber(spelling);
  }

  private void writeCheckedNumber(String spelling) {
    JsonReader reader = JsonCodec.reader(spelling);
    String text = reader.nextNumber();
    reader.finish();
    out.append(text);
  }

  private void writeTape(TapeValue tape) {
    switch (tape.kind()) {
      case OBJECT -> {
        beginObject();
        for (var entry : tape.members()) {
          name(entry.getKey().stringValue());
          writeTape(entry.getValue());
        }
        endObject();
      }
      case ARRAY -> {
        beginArray();
        for (var element : tape.elements()) writeTape(element);
        endArray();
      }
      case NULL -> value(null);
      case BOOLEAN -> value(tape.booleanValue());
      case STRING -> value(tape.stringValue());
      case NUMBER -> {
        beforeValue();
        // Other tape formats can represent infinities or use a different number grammar.
        if (tape.owner() instanceof JsonMessage) out.append(tape.numberText());
        else writeCheckedNumber(tape.numberText());
      }
    }
  }

  /** Consumes one scalar. Number tokens retain their original precision, scale and exponent. */
  public void copyScalar(JsonReader reader) {
    switch (reader.peek()) {
      case STRING -> value(reader.nextString());
      case BOOLEAN -> value(reader.nextBoolean());
      case NULL -> {
        reader.nextNull();
        value(null);
      }
      case NUMBER -> {
        beforeValue();
        out.append(reader.nextNumber());
      }
      default -> throw new IllegalStateException("Expected a JSON scalar");
    }
  }

  /** Number of UTF-16 code units buffered so far. */
  public int length() {
    return out.length();
  }

  /** Returns the completed document, rejecting an empty or unclosed document. */
  public String finish() {
    if (depth != 0 || out.isEmpty()) throw new IllegalStateException("Incomplete JSON document");
    return out.toString();
  }
}
