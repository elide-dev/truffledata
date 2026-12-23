package dev.elide.truffledata.toml;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;

import com.google.gson.JsonElement;
import com.google.gson.JsonParser;
import dev.elide.truffledata.tape.TapeValue;
import dev.elide.truffledata.toml.TomlDocument.Type;
import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.LocalDate;
import java.time.LocalDateTime;
import java.time.LocalTime;
import java.time.OffsetDateTime;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.Map;
import org.junit.jupiter.api.Test;

/** The pinned toml-test 1.1 corpus, including invalid UTF-8, through the public byte API. */
public final class TomlConformance {
  public static void main(String[] args) throws IOException {
    run(Path.of(args[0]));
    System.out.println("TOML 1.1 conformance and writer round trips passed");
  }

  @Test
  void decodesTaggedValuesAndRejectsInvalidDocuments() throws IOException {
    run(Path.of(System.getProperty("toml.suite")));
  }

  private static void run(Path manifest) throws IOException {
    int valid = 0;
    int invalid = 0;
    for (String name : Files.readAllLines(manifest)) {
      if (!name.endsWith(".toml")) continue;
      byte[] bytes = Files.readAllBytes(manifest.resolveSibling(name));
      if (name.startsWith("invalid/")) {
        assertThrows(TomlException.class, () -> Toml.parse(bytes), name);
        invalid++;
      } else {
        Path json = manifest.resolveSibling(name.substring(0, name.length() - 5) + ".json");
        JsonElement expected = JsonParser.parseString(Files.readString(json));
        try {
          TomlDocument doc = Toml.parse(bytes);
          compare(doc, doc.root(), expected, name);
          var written = Toml.parse(Toml.write(table(doc, doc.root())));
          compare(written, written.root(), expected, name + " (round-trip)");
        } catch (RuntimeException error) {
          throw new AssertionError(name, error);
        }
        valid++;
      }
    }
    assertEquals(218, valid);
    assertEquals(502, invalid);
  }

  private static Map<String, Object> table(TomlDocument doc, TapeValue value) {
    var map = new LinkedHashMap<String, Object>();
    for (var field : value.members())
      map.put(field.getKey().stringValue(), data(doc, field.getValue()));
    return map;
  }

  private static Object data(TomlDocument doc, TapeValue value) {
    return switch (doc.type(value)) {
      case TABLE -> table(doc, value);
      case ARRAY -> {
        var list = new ArrayList<>();
        for (var item : value.elements()) list.add(data(doc, item));
        yield list;
      }
      case STRING -> value.stringValue();
      case INTEGER -> value.longValue();
      case FLOAT -> value.doubleValue();
      case BOOLEAN -> value.booleanValue();
      case DATE -> LocalDate.parse(value.stringValue());
      case TIME -> LocalTime.parse(value.stringValue());
      case LOCAL_DATE_TIME -> LocalDateTime.parse(value.stringValue());
      case OFFSET_DATE_TIME -> OffsetDateTime.parse(value.stringValue());
    };
  }

  private static void compare(
      TomlDocument doc, TapeValue value, JsonElement expected, String path) {
    Type type = doc.type(value);
    if (expected.isJsonArray()) {
      assertEquals(Type.ARRAY, type, path);
      var array = expected.getAsJsonArray();
      assertEquals(array.size(), value.size(), path);
      for (int i = 0; i < array.size(); i++) {
        compare(doc, value.element(i), array.get(i), path + "[" + i + "]");
      }
      return;
    }
    var object = expected.getAsJsonObject();
    // A table can itself contain a member named "type". Only a scalar tag is a JSON string.
    if (!object.has("type") || !object.get("type").isJsonPrimitive()) {
      assertEquals(Type.TABLE, type, path);
      assertEquals(object.size(), value.size(), path);
      for (var entry : object.entrySet()) {
        compare(doc, value.member(entry.getKey()), entry.getValue(), path + "." + entry.getKey());
      }
      return;
    }
    String text = object.get("value").getAsString();
    Type expectedType =
        switch (object.get("type").getAsString()) {
          case "string" -> Type.STRING;
          case "integer" -> Type.INTEGER;
          case "float" -> Type.FLOAT;
          case "bool" -> Type.BOOLEAN;
          case "date-local" -> Type.DATE;
          case "time-local" -> Type.TIME;
          case "datetime-local" -> Type.LOCAL_DATE_TIME;
          case "datetime" -> Type.OFFSET_DATE_TIME;
          default -> throw new AssertionError(path + " has an unknown toml-test tag");
        };
    assertEquals(expectedType, type, path);
    switch (type) {
      case INTEGER -> assertEquals(Long.parseLong(text), value.longValue(), path);
      case FLOAT -> assertEquals(floating(text), value.doubleValue(), path);
      case BOOLEAN -> assertEquals(Boolean.parseBoolean(text), value.booleanValue(), path);
      // Equivalent fractional-second spellings (.600 vs .6) must keep the same offset.
      case OFFSET_DATE_TIME ->
          assertEquals(OffsetDateTime.parse(text), OffsetDateTime.parse(value.stringValue()), path);
      case STRING, DATE, TIME, LOCAL_DATE_TIME -> assertEquals(text, value.stringValue(), path);
      default -> throw new AssertionError(path + " must be a scalar");
    }
  }

  private static double floating(String text) {
    return switch (text) {
      case "inf", "+inf" -> Double.POSITIVE_INFINITY;
      case "-inf" -> Double.NEGATIVE_INFINITY;
      case "nan", "+nan", "-nan" -> Double.NaN;
      default -> Double.parseDouble(text);
    };
  }
}
