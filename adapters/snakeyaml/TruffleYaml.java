package dev.elide.truffledata.snakeyaml;

import dev.elide.truffledata.tape.TapeValue;
import dev.elide.truffledata.yaml.*;
import java.math.BigInteger;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import org.jspecify.annotations.NullMarked;
import org.jspecify.annotations.Nullable;

/** SnakeYAML-style plain data on one worker. Results survive the next load and session close. */
@NullMarked
public final class TruffleYaml implements AutoCloseable {
  public static final YamlOptions OPTIONS =
      YamlOptions.DEFAULT.withAliases(Aliases.REJECT).withUnknownTags(UnknownTags.REJECT);

  private final YamlSession session;

  public TruffleYaml() {
    this(YamlSession.open(OPTIONS));
  }

  /** Take ownership of a session, for example one opened with YamlJvm.openSession. */
  public TruffleYaml(YamlSession session) {
    if (!session.options().equals(OPTIONS))
      throw new IllegalArgumentException("Open the session with TruffleYaml.OPTIONS");
    this.session = session;
  }

  private static byte[] utf8(String input) {
    if (input.length() > OPTIONS.limits().maxInputBytes())
      throw new IllegalArgumentException("YAML input limit");
    for (int i = 0; i < input.length(); i++) {
      char c = input.charAt(i);
      if (Character.isSurrogate(c)) {
        if (!Character.isHighSurrogate(c)
            || ++i == input.length()
            || !Character.isLowSurrogate(input.charAt(i)))
          throw new IllegalArgumentException("Unpaired surrogate in YAML input");
      }
    }
    return input.getBytes(StandardCharsets.UTF_8);
  }

  public @Nullable Object load(String input) {
    return load(utf8(input));
  }

  public @Nullable Object load(byte[] input) {
    return session.<@Nullable Object>with(input, TruffleYaml::materialize);
  }

  public List<@Nullable Object> loadAll(String input) {
    return loadAll(utf8(input));
  }

  /** Eager so that no borrowed document escapes the stream. */
  public List<@Nullable Object> loadAll(byte[] input) {
    List<@Nullable Object> results = new ArrayList<>();
    try (YamlStream stream = session.documents(input)) {
      for (TapeValue root; (root = stream.next()) != null; ) results.add(materialize(root));
    }
    return results;
  }

  private static @Nullable Object materialize(TapeValue node) {
    return switch (node.kind()) {
      case OBJECT -> {
        Map<String, @Nullable Object> result = new LinkedHashMap<>();
        for (long i = 0, size = node.size(); i < size; i++) {
          if (Yaml.keyKind(node, i) != KeyKind.STRING)
            throw new IllegalArgumentException("Expected a string mapping key");
          result.put(node.keyAt(i).stringValue(), materialize(node.memberAt(i)));
        }
        yield result;
      }
      case ARRAY -> {
        List<@Nullable Object> result = new ArrayList<>(Math.toIntExact(node.size()));
        for (TapeValue item : node.elements()) result.add(materialize(item));
        yield result;
      }
      case NULL -> null;
      case STRING -> node.stringValue();
      case BOOLEAN -> node.booleanValue();
      case NUMBER -> number(node.numberText());
    };
  }

  private static Number number(String text) {
    if (text.length() > 1000) throw new IllegalArgumentException("YAML number too long");
    if (text.indexOf('.') >= 0 || text.indexOf('e') >= 0 || text.indexOf('E') >= 0) {
      double value = Double.parseDouble(text);
      if (!Double.isFinite(value)) throw new IllegalArgumentException("Non-finite YAML number");
      return value;
    }
    try {
      long value = Long.parseLong(text);
      if ((int) value == value) return (int) value;
      return value;
    } catch (NumberFormatException overflow) {
      return new BigInteger(text);
    }
  }

  public String dump(@Nullable Object value) {
    StringBuilder text = new StringBuilder();
    try (YamlWriter writer = new YamlWriter(text)) {
      write(writer, value, 0);
    }
    return text.toString();
  }

  private static void write(YamlWriter writer, @Nullable Object value, int depth) {
    if (depth > OPTIONS.limits().maxDepth()) throw new IllegalArgumentException("YAML depth limit");
    switch (value) {
      case null -> writer.nullValue();
      case String text -> writer.value(text);
      case Boolean flag -> writer.value(flag.booleanValue());
      case Byte b -> writer.value(b.longValue());
      case Short s -> writer.value(s.longValue());
      case Integer i -> writer.value(i.longValue());
      case Long l -> writer.value(l.longValue());
      case BigInteger i when i.getClass() == BigInteger.class -> writer.decimalValue(i.toString());
      case Float f when Float.isFinite(f) -> writer.value(f.doubleValue());
      case Double d when Double.isFinite(d) -> writer.value(d.doubleValue());
      case List<?> list -> {
        writer.beginSequence();
        for (Object element : list) write(writer, element, depth + 1);
        writer.end();
      }
      case Map<?, ?> map -> {
        writer.beginMapping();
        for (var entry : map.entrySet()) {
          if (!(entry.getKey() instanceof String key))
            throw new IllegalArgumentException("Expected a string mapping key");
          writer.key(key);
          write(writer, entry.getValue(), depth + 1);
        }
        writer.end();
      }
      default -> throw new IllegalArgumentException("Unsupported YAML value " + value.getClass());
    }
  }

  @Override
  public void close() {
    session.close();
  }
}
