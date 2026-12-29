package dev.elide.truffledata.adapters;

import static java.nio.charset.StandardCharsets.UTF_8;
import static kotlinx.serialization.builtins.BuiltinSerializersKt.*;

import com.fasterxml.jackson.core.*;
import com.fasterxml.jackson.databind.ObjectMapper;
import dev.elide.truffledata.jackson.TruffleJsonFactory;
import dev.elide.truffledata.json.*;
import dev.elide.truffledata.kotlinx.TruffleJson;
import dev.elide.truffledata.snakeyaml.TruffleYaml;
import java.math.BigDecimal;
import java.util.*;
import kotlin.jvm.internal.IntCompanionObject;
import kotlin.jvm.internal.StringCompanionObject;
import kotlinx.serialization.SerializationException;

public final class AdapterChecks {
  public record Item(int id, String label) {}

  public record Box(Item item, boolean live) {}

  private static void check(boolean result) {
    if (!result) throw new AssertionError();
  }

  interface Action {
    void run() throws Exception;
  }

  private static void rejects(Class<? extends Exception> type, Action action) throws Exception {
    try {
      action.run();
    } catch (Exception failure) {
      if (type.isInstance(failure)) return;
      throw failure;
    }
    throw new AssertionError("Expected " + type);
  }

  public static void main(String[] args) throws Exception {
    boolean image = args.length > 0;
    check(JsonInput.usesStaticBackend() == image);
    var format = TruffleJson.Default;
    var codec =
        MapSerializer(
            serializer(StringCompanionObject.INSTANCE),
            ListSerializer(getNullable(serializer(IntCompanionObject.INSTANCE))));
    String text = "{\"café\":[1,null,-3]}";
    byte[] bytes = text.getBytes(UTF_8);
    var expected = Map.of("café", Arrays.asList(1, null, -3));
    check(format.encodeToString(codec, expected).equals(text));
    // The warm encoder must observe changed values, keys and lengths on both runtimes.
    for (String key : List.of("café", "a\"b", "other", "café")) {
      for (var list : List.of(Arrays.asList(null, Integer.MIN_VALUE, 42), Arrays.asList(1, 2))) {
        var replacement = Map.of(key, list);
        String encoded = format.encodeToString(codec, replacement);
        check(format.decodeFromString(codec, encoded).equals(replacement));
      }
    }
    check(format.decodeFromString(codec, text).equals(expected));
    check(format.decodeFromByteArray(codec, bytes).equals(expected));
    rejects(SerializationException.class, () -> format.decodeFromString(codec, text + "[]"));
    rejects(SerializationException.class, () -> format.decodeFromByteArray(codec, new byte[] {-1}));
    var reader = JsonCodec.reader("[{\"a\":[true,null]},2]");
    reader.beginArray();
    reader.skipValue();
    check(reader.nextNumber().equals("2"));
    reader.endArray();
    reader.finish();

    var factory = new TruffleJsonFactory();
    var mapper = new ObjectMapper(factory);
    Box box = new Box(new Item(-11, "é\n"), true);
    String record = "{\"item\":{\"label\":\"é\\n\",\"id\":-11},\"live\":true}";
    check(mapper.readValue(record, Box.class).equals(box));
    check(mapper.readValue(mapper.writeValueAsBytes(box), Box.class).equals(box));
    var padded = ("x" + record + "y").getBytes(UTF_8);
    check(mapper.readValue(padded, 1, padded.length - 2, Box.class).equals(box));
    var array = "[12,-4,2.5,3e+2,123456789012345678901234567890,null,false,\"ok\"]";
    check(mapper.readTree(array).equals(new ObjectMapper().readTree(array)));
    try (JsonParser parser = factory.createParser(array.getBytes(UTF_8))) {
      check(parser.nextToken() == JsonToken.START_ARRAY);
      for (int i = 0; i < 5; i++) {
        check(parser.nextToken().isNumeric());
        check(parser.getDecimalValue().equals(new BigDecimal(parser.getText())));
      }
    }
    rejects(JsonProcessingException.class, () -> mapper.readTree("{\"key\":}"));
    rejects(JsonProcessingException.class, () -> mapper.readTree(new byte[] {-1}));
    try (var parser = factory.createParser(record)) {
      check(parser.nextToken() == JsonToken.START_OBJECT);
      check(parser.nextToken() == JsonToken.FIELD_NAME);
      check(parser.currentName().equals("item"));
      check(parser.nextToken() == JsonToken.START_OBJECT);
      parser.skipChildren();
      check(parser.nextToken() == JsonToken.FIELD_NAME);
      check(parser.currentName().equals("live"));
    }
    var records = new ObjectMapper(new TruffleJsonFactory());
    for (String doc :
        List.of(
            "{\"a\":\"one\",\"b\":{\"x\":\"two\"}}",
            "{\"a\":\"three\",\"b\":{\"x\":\"\"}}",
            "{\"b\":\"a\",\"a\":42}",
            "{\"a\":\"é\",\"b\":{\"x\":\"\\n\"}}")) {
      var expectedTree = new ObjectMapper().readTree(doc);
      check(records.readTree(doc.getBytes(UTF_8)).equals(expectedTree));
      check(records.readTree(doc).equals(expectedTree));
    }
    rejects(
        JsonProcessingException.class,
        () -> records.readTree("{\"a\":\"one\",\"b\":{\"x\":\"bad\n\"}}".getBytes(UTF_8)));
    try (var parser = factory.createParser("{\"alpha\":\"first\",\"beta\":\"second\"}")) {
      check(parser.nextToken() == JsonToken.START_OBJECT);
      for (String field : List.of("alpha", "beta")) {
        check(field.equals(parser.nextFieldName()));
        check(
            field.equals(
                new String(
                    parser.getTextCharacters(), parser.getTextOffset(), parser.getTextLength())));
        check(parser.nextToken() == JsonToken.VALUE_STRING);
        String tokenText = parser.getText();
        check(
            tokenText.equals(
                new String(
                    parser.getTextCharacters(), parser.getTextOffset(), parser.getTextLength())));
        check(parser.getText().equals(tokenText));
      }
      check(parser.nextFieldName() == null && parser.currentToken() == JsonToken.END_OBJECT);
    }
    factory.enable(JsonParser.Feature.STRICT_DUPLICATE_DETECTION);
    rejects(JsonProcessingException.class, () -> mapper.readTree("{\"a\":0,\"a\":1}"));
    factory.setStreamReadConstraints(StreamReadConstraints.builder().maxNumberLength(3).build());
    rejects(JsonProcessingException.class, () -> mapper.readTree("12345"));
    if (image) {
      try (JsonSession session = JsonSession.open()) {
        check(format.decodeFromByteArray(codec, bytes, session).equals(expected));
        try (var message = session.decode(bytes)) {
          check(format.decodeFromMessage(codec, message).equals(expected));
          try (var parser = factory.createParser(message)) {
            check(mapper.readTree(parser).size() == 1);
          }
          check(message.root().size() == 1);
        }
        var scoped = new ObjectMapper(new TruffleJsonFactory(session));
        check(scoped.readValue(record.getBytes(UTF_8), Box.class).equals(box));
      }
    }

    Object loaded;
    try (var yaml = new TruffleYaml()) {
      loaded = yaml.load("name: 'true'\nitems: [1, null, false, 1.5]\n");
      check(yaml.load(yaml.dump(loaded)).equals(loaded));
      check(yaml.loadAll("---\na\n---\nb\n").equals(List.of("a", "b")));
      rejects(IllegalArgumentException.class, () -> yaml.load("---\na\n---\nb\n"));
      rejects(IllegalArgumentException.class, () -> yaml.load("a: 1\na: 2"));
      rejects(IllegalArgumentException.class, () -> yaml.load("a: &a 1\nb: *a"));
      rejects(IllegalArgumentException.class, () -> yaml.load("a: !unknown 1"));
      rejects(IllegalArgumentException.class, () -> yaml.dump(Map.of(1, "not string")));
      check(yaml.load("null") == null);
      check(yaml.load("") == null);
      rejects(IllegalArgumentException.class, () -> yaml.load("\ud800"));
      check(yaml.load("emoji: 🌊").equals(Map.of("emoji", "🌊")));
    }
    check(loaded.equals(Map.of("name", "true", "items", Arrays.asList(1, null, false, 1.5))));
    System.out.println("Adapter checks passed");
  }
}
