package dev.elide.truffledata.toml;

import java.time.LocalDate;
import java.time.LocalDateTime;
import java.time.LocalTime;
import java.time.OffsetDateTime;
import java.time.format.DateTimeFormatter;
import java.util.HashSet;
import java.util.List;
import java.util.Map;

/** Emit tables as inline records so literal key names never turn into dotted paths. */
final class TomlWriter {
  private static final String HEX = "0123456789ABCDEF";
  private final StringBuilder out = new StringBuilder();
  private final Object[] path = new Object[Toml.MAX_DEPTH + 1];
  private int bytes;
  private int tokens = 1; // The lexer includes EOF.

  static String write(Map<String, ?> values) {
    var writer = new TomlWriter();
    writer.table(values, 0);
    return writer.out.toString();
  }

  // Match the reader's limits as we write, including repeated references to shared data.
  private void account(int byteCount, int tokenCount) {
    bytes += byteCount;
    Toml.checkSize(bytes);
    tokens += tokenCount;
    if (tokens > Toml.MAX_TOKENS) throw new IllegalArgumentException("TOML token limit exceeded");
  }

  private void append(String ascii, int tokenCount) {
    account(ascii.length(), tokenCount);
    out.append(ascii);
  }

  // A decimal point splits a float or fractional time into atom, dot, atom.
  private void atom(String text) {
    append(text, text.indexOf('.') < 0 ? 1 : 3);
  }

  private void enter(Object container, int depth) {
    for (int i = 0; i < depth; i++) {
      if (path[i] == container) throw new IllegalArgumentException("Cyclic TOML value");
    }
    path[depth] = container;
  }

  private void table(Map<?, ?> table, int depth) {
    enter(table, depth);
    boolean inline = depth != 0;
    if (inline) append("{", 1);
    // Identity and comparator-based maps may contain equal strings.
    var keys = new HashSet<String>();
    for (var entry : table.entrySet()) {
      if (!(entry.getKey() instanceof String key))
        throw new IllegalArgumentException("TOML keys must be strings");
      if (inline && !keys.isEmpty()) append(", ", 2);
      quote(key);
      if (!keys.add(key)) throw new IllegalArgumentException("Duplicate TOML key");
      append(" = ", 3);
      value(entry.getValue(), depth + 1);
      if (!inline) append("\n", 1);
    }
    if (inline) append("}", 1);
  }

  private void value(Object value, int depth) {
    if (depth > Toml.MAX_DEPTH) throw new IllegalArgumentException("TOML nesting limit exceeded");
    switch (value) {
      case String text -> quote(text);
      case Boolean b -> atom(b.toString());
      case Byte b -> atom(b.toString());
      case Short s -> atom(s.toString());
      case Integer i -> atom(i.toString());
      case Long l -> atom(l.toString());
      // Keep Float's shortest round-trippable spelling before a reader widens it to binary64.
      case Float f -> floating(f, f.toString());
      case Double d -> floating(d, d.toString());
      case LocalDate date -> atom(date(date));
      case LocalTime time -> atom(DateTimeFormatter.ISO_LOCAL_TIME.format(time));
      case LocalDateTime dt -> atom(dateTime(dt));
      case OffsetDateTime dt -> {
        if (dt.getOffset().getTotalSeconds() % 60 != 0)
          throw new IllegalArgumentException("TOML time zone offsets require whole minutes");
        atom(dateTime(dt.toLocalDateTime()) + dt.getOffset());
      }
      case List<?> items -> {
        enter(items, depth);
        append("[", 1);
        boolean first = true;
        for (Object item : items) {
          if (!first) append(", ", 2);
          first = false;
          value(item, depth + 1);
        }
        append("]", 1);
      }
      case Map<?, ?> fields -> table(fields, depth);
      case null, default -> throw new IllegalArgumentException("Unsupported TOML value");
    }
  }

  private static String date(LocalDate date) {
    if (date.getYear() < 0 || date.getYear() > 9999)
      throw new IllegalArgumentException("TOML years must have four digits");
    return date.toString();
  }

  private static String dateTime(LocalDateTime dt) {
    return date(dt.toLocalDate()) + 'T' + DateTimeFormatter.ISO_LOCAL_TIME.format(dt);
  }

  private void floating(double value, String text) {
    if (Double.isNaN(value)) atom("nan");
    else if (Double.isInfinite(value)) atom(value < 0 ? "-inf" : "inf");
    else atom(text);
  }

  private void quote(String text) {
    Toml.checkSize(text.length());
    account(text.length() + 2, 1); // Quotes and one byte per UTF-16 unit, plus extras below.
    Toml.requireUnicode(text);
    out.append('"');
    for (int i = 0; i < text.length(); i++) {
      char c = text.charAt(i);
      if (c == '"' || c == '\\') {
        account(1, 0);
        out.append('\\').append(c);
      } else if (c < 32 || c == 127) {
        account(5, 0);
        out.append("\\u00").append(HEX.charAt(c >>> 4)).append(HEX.charAt(c & 15));
      } else {
        // Each half of a validated surrogate pair accounts for two of its four UTF-8 bytes.
        if (c >= 128) account(c < 2048 || Character.isSurrogate(c) ? 1 : 2, 0);
        out.append(c);
      }
    }
    out.append('"');
  }
}
