package dev.elide.truffledata.json.tests;

import static org.junit.jupiter.api.Assertions.*;

import com.oracle.truffle.api.interop.InteropLibrary;
import dev.elide.truffledata.Constraints;
import dev.elide.truffledata.ContractViolation;
import dev.elide.truffledata.Field;
import dev.elide.truffledata.Limits;
import dev.elide.truffledata.Schema;
import dev.elide.truffledata.json.DuplicateKeyPolicy;
import dev.elide.truffledata.json.JsonCodec;
import dev.elide.truffledata.json.JsonDecoder;
import dev.elide.truffledata.json.JsonFormatOptions;
import dev.elide.truffledata.json.JsonInput;
import dev.elide.truffledata.json.JsonJvm;
import dev.elide.truffledata.json.JsonLimits;
import dev.elide.truffledata.json.JsonMessage;
import dev.elide.truffledata.json.JsonPlan;
import dev.elide.truffledata.json.JsonReader;
import dev.elide.truffledata.json.JsonSession;
import dev.elide.truffledata.json.JsonStream;
import dev.elide.truffledata.json.JsonStreamOptions;
import dev.elide.truffledata.json.JsonWriter;
import dev.elide.truffledata.json.SurrogatePolicy;
import dev.elide.truffledata.protobuf.ProtoPlan;
import dev.elide.truffledata.protobuf.ProtoRow;
import dev.elide.truffledata.tape.TapeValue;
import dev.elide.truffledata.tape.TypedArray;
import dev.elide.truffledata.tape.TypedRecord;
import dev.elide.truffledata.truffle.TruffleTape;
import java.math.BigDecimal;
import java.math.BigInteger;
import java.nio.charset.StandardCharsets;
import java.nio.file.Path;
import java.util.Arrays;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import org.junit.jupiter.api.Test;

class JsonCodecAndSubtreeTest {
  private static Path sharedLibrary() {
    return Path.of(
        Objects.requireNonNull(System.getenv("TEST_SRCDIR")),
        Objects.requireNonNull(System.getenv("TEST_WORKSPACE")),
        "json/native/json_shared.so");
  }

  @Test
  void relaxedReadersRequireExplicitOptionsAndPreserveScalarKinds() {
    var options = new JsonCodec.ReadOptions(true, true, true);
    var copy = new JsonCodec.ReadOptions(true, true, true);
    assertEquals(options, copy);
    assertEquals(options.hashCode(), copy.hashCode());
    assertNotEquals(JsonCodec.ReadOptions.STRICT, options);
    assertTrue(options.toString().contains("trailingComma=true"));

    String text = "/* header */ {key: [a😀, -1.20E+3, 01, true, null,], // end\n}";
    for (var reader :
        List.of(
            JsonCodec.reader(text, options),
            JsonCodec.reader(text.getBytes(StandardCharsets.UTF_8), options))) {
      reader.beginObject();
      assertEquals("key", reader.nextName());
      reader.beginArray();
      assertEquals("a😀", reader.nextString());
      assertEquals("-1.20E+3", reader.nextNumber());
      assertEquals("01", reader.nextString());
      assertTrue(reader.nextBoolean());
      reader.nextNull();
      reader.endArray();
      reader.endObject();
      reader.finish();
    }
    assertThrows(IllegalArgumentException.class, () -> JsonCodec.reader(text).skipValue());
    for (String bad : List.of("/* open", "{:1}", "[,]", "[a,,b]", "a\ud800")) {
      assertThrows(IllegalArgumentException.class, () -> JsonCodec.reader(bad, options).skipValue());
    }
  }

  @Test
  void writerValidatesNumberSpellingAndCustomIndentation() {
    var writer = new JsonWriter(JsonFormatOptions.STRICT, "\t");
    writer.beginObject();
    writer.name("amount");
    writer.number("-1.20E+3");
    writer.endObject();
    assertEquals("{\n\t\"amount\": -1.20E+3\n}", writer.finish());
    assertThrows(IllegalArgumentException.class, () -> new JsonWriter(JsonFormatOptions.STRICT, "x"));
    for (String bad : List.of("1,2", "null", "01", "NaN")) {
      assertThrows(IllegalArgumentException.class, () -> new JsonWriter(JsonFormatOptions.STRICT).number(bad));
    }
  }

  @Test
  void stringAndTapeReadersPreserveOrderAndNumberSpelling() {
    String json = "{\"z\":[-0,1.2300e+04,true,null,{},[]],\"a\":\"\\u00e9\"}";
    try (var decoder = JsonJvm.open(sharedLibrary());
        var message = decoder.decode(json.getBytes(StandardCharsets.UTF_8));
        var scalar = decoder.decode("1E400".getBytes(StandardCharsets.UTF_8))) {
      for (var input : List.of(JsonCodec.reader(json), JsonCodec.reader(message))) {
        input.beginObject();
        assertEquals("z", input.nextName());
        input.beginArray();
        assertEquals(JsonReader.Token.NUMBER, input.peek());
        assertEquals("-0", input.nextNumber());
        assertEquals("1.2300e+04", input.nextNumber());
        assertTrue(input.nextBoolean());
        input.nextNull();
        input.beginObject();
        assertFalse(input.hasNext());
        input.endObject();
        input.beginArray();
        input.endArray();
        input.endArray();
        assertEquals("a", input.nextName());
        assertEquals("é", input.nextString());
        input.endObject();
        input.finish();
      }
      for (var input : List.of(JsonCodec.reader("1E400"), JsonCodec.reader(scalar))) {
        assertEquals("1E400", input.nextNumber());
        input.finish();
      }
    }
  }

  @Test
  void nameHintsCheckEveryInputAndLeaveOtherTokensAlone() {
    var names = new JsonReader.Names();
    for (var key : List.of("alpha", "alpha", "alphabeta", "alpha", "a\\b", "💡")) {
      String json =
          "{\"n\":0,"
              + JsonCodec.writeString(key, JsonFormatOptions.STRICT)
              + ": \"é\",\"s\":\"ok\"}";
      try (var decoder = JsonJvm.open(sharedLibrary());
          var message = decoder.decode(json.getBytes(StandardCharsets.UTF_8))) {
        for (var input : List.of(JsonCodec.reader(json), JsonCodec.reader(message))) {
          input.useNames(names);
          assertNull(input.tryString());
          input.beginObject();
          assertEquals("n", input.tryName());
          assertNull(input.tryString());
          assertEquals("0", input.nextNumber());
          assertEquals(key, input.tryName());
          assertEquals("é", input.tryString());
          assertEquals("s", input.tryName());
          assertEquals("ok", input.tryString());
          assertNull(input.tryName());
          input.endObject();
          input.finish();
        }
      }
    }
    JsonReader expired;
    try (var decoder = JsonJvm.open(sharedLibrary());
        var message = decoder.decode("{\"n\":0}".getBytes(StandardCharsets.UTF_8))) {
      expired = JsonCodec.reader(message);
      expired.beginObject();
    }
    assertThrows(IllegalStateException.class, expired::tryName);
    assertThrows(IllegalStateException.class, expired::tryString);
  }

  @Test
  void learnedLayoutValidatesEveryByteAndOwnsNoTape() {
    String original = "{\"flag\":true,\"obj\":{\"name\":\"old\"},\"empty\":{}}";
    JsonInput.Layout shape;
    try (var session = JsonJvm.openSession(sharedLibrary(), JsonLimits.DEFAULT)) {
      byte[] bytes = original.getBytes(StandardCharsets.UTF_8);
      try (var input = JsonInput.open(session, bytes, 0, bytes.length)) {
        shape = java.util.Objects.requireNonNull(input.layout());
        input.reader().skipValue();
        input.reader().finish();
      }
    }
    String modified = original.replace("true", "false").replace("old", "longer");
    byte[] padded = ("x" + modified + "y").getBytes(StandardCharsets.UTF_8);
    var reader = java.util.Objects.requireNonNull(shape.match(padded, 1, padded.length - 2));
    Arrays.fill(padded, (byte) 0);
    assertNull(reader.tryName());
    reader.beginObject();
    assertEquals("flag", reader.tryName());
    assertNull(reader.tryString());
    assertFalse(reader.nextBoolean());
    assertEquals("obj", reader.nextName());
    reader.beginObject();
    assertEquals("name", reader.nextName());
    assertEquals("longer", reader.tryString());
    reader.endObject();
    assertEquals("empty", reader.tryName());
    reader.skipValue();
    reader.endObject();
    reader.finish();
    for (int i = 0; i < original.length(); i++) {
      byte[] mutated = original.getBytes(StandardCharsets.UTF_8);
      mutated[i] = 1;
      assertNull(shape.match(mutated, 0, mutated.length));
      assertNull(shape.match(mutated, 0, i));
    }
    for (String rejected :
        List.of(
            original + "!",
            original.replace("old", "é"),
            original.replace("old", "\\n"),
            original.replace("name", "other"),
            original.replace("true", "falsy"))) {
      byte[] bytes = rejected.getBytes(StandardCharsets.UTF_8);
      assertNull(shape.match(bytes, 0, bytes.length));
    }
  }

  @Test
  void streamingWriterPreservesScalarsAndEnforcesStructure() {
    String json = "[-0,1.2300E+04,\"\\n\uD83D\uDE00\",true,null]";
    var input = JsonCodec.reader(json);
    var options = JsonFormatOptions.STRICT.withMaxDepth(1);
    var output = new JsonWriter(options);
    input.beginArray();
    output.beginArray();
    while (input.hasNext()) output.copyScalar(input);
    input.endArray();
    input.finish();
    assertEquals(json.length() - 1, output.length());
    output.endArray();
    assertEquals(json, output.finish());

    var incomplete = new JsonWriter(options);
    incomplete.beginObject();
    assertThrows(IllegalStateException.class, incomplete::finish);

    var missingValue = new JsonWriter(options);
    missingValue.beginObject();
    missingValue.name("x");
    assertThrows(IllegalStateException.class, missingValue::endObject);

    var duplicate = new JsonWriter(options);
    duplicate.beginObject();
    duplicate.name("x");
    duplicate.value(null);
    assertThrows(IllegalArgumentException.class, () -> duplicate.name("x"));

    var deep = new JsonWriter(options);
    deep.beginArray();
    assertThrows(IllegalArgumentException.class, deep::beginObject);
  }

  @Test
  void protoJsonOwnsDecodedValuesAndRejectsDuplicateFieldAliases() {
    var id =
        new ProtoPlan.FieldPlan(
            "request_id", 1, ProtoPlan.Kind.INT64, false, false, false, false, false, -1, "", null, 0L);
    var label =
        new ProtoPlan.FieldPlan(
            "label", 2, ProtoPlan.Kind.STRING, false, false, false, false, false, -1, "", null, "");
    var type = new ProtoPlan.Type("test.Request", false, List.of(id, label));
    var plan = new ProtoPlan.Model(List.of(type), Limits.DEFAULT, 8, 1024).type(type.name());
    String json = "{\"requestId\":9007199254740993,\"label\":\"owned\"}";
    ProtoRow row;
    JsonReader borrowed;
    try (var decoder = JsonJvm.open(sharedLibrary())) {
      try (var message = decoder.decode(json.getBytes(StandardCharsets.UTF_8))) {
        row = plan.parseJsonMessage(message);
        borrowed = JsonCodec.reader(message);
        borrowed.beginObject();
        assertEquals(JsonReader.Token.NAME, borrowed.peek());
      }
      assertThrows(IllegalStateException.class, borrowed::peek);
      String aliases = "{\"request_id\":1,\"requestId\":2}";
      try (var message = decoder.decode(aliases.getBytes(StandardCharsets.UTF_8))) {
        assertThrows(ContractViolation.class, () -> plan.parseJsonMessage(message, List.of()));
      }
    }
    assertEquals(9007199254740993L, row.getLong(0));
    assertEquals("owned", row.get(1));
    assertArrayEquals(plan.encode(plan.parseJson(json)), plan.encode(row));
  }

  @Test
  void editorLoneSurrogatesDuplicateKeyRejectionDepthAndFormatting() {
    var tree = new LinkedHashMap<String, Object>();
    tree.put("unicode", "x\uD83D\uDE00\n\"\\\t\b\f\r\u0007");
    tree.put("number", new BigDecimal("9007199254740993"));
    tree.put("unfinished", "\ud800x\udfff");
    tree.put("nil", null);
    tree.put("array", Arrays.asList(true, false, null, new BigDecimal("1.5")));

    byte[] encoded = JsonCodec.writeBytes(tree, JsonFormatOptions.EDITOR);
    assertEquals(tree, JsonCodec.readTree(encoded, JsonFormatOptions.EDITOR));

    // Default STRICT byte helpers and option/enum value methods.
    byte[] compact = JsonCodec.writeBytes(Map.of("ok", true));
    assertEquals(Map.of("ok", Boolean.TRUE), JsonCodec.readTree(compact));
    for (var token : JsonReader.Token.values()) {
      assertSame(token, JsonReader.Token.valueOf(token.name()));
    }
    assertEquals(2, DuplicateKeyPolicy.values().length);
    assertEquals(DuplicateKeyPolicy.REJECT, DuplicateKeyPolicy.valueOf("REJECT"));
    assertEquals(2, SurrogatePolicy.values().length);
    assertEquals(SurrogatePolicy.REJECT, SurrogatePolicy.valueOf("REJECT"));
    assertEquals(JsonFormatOptions.STRICT, JsonFormatOptions.STRICT.withIndent(0));
    assertEquals(JsonFormatOptions.STRICT.hashCode(), JsonFormatOptions.STRICT.withIndent(0).hashCode());
    assertTrue(JsonFormatOptions.STRICT.toString().contains("REJECT"));

    // Strict mode rejects unpaired surrogates on both write and read.
    assertThrows(IllegalArgumentException.class, () -> JsonCodec.writeBytes(tree));
    assertThrows(
        IllegalArgumentException.class,
        () -> JsonCodec.readTree(encoded, JsonFormatOptions.STRICT));

    // Numeric Java types and option withers.
    var numbers = new LinkedHashMap<String, Object>();
    numbers.put("i", 1);
    numbers.put("l", 2L);
    numbers.put("s", (short) 3);
    numbers.put("b", (byte) 4);
    numbers.put("bi", BigInteger.valueOf(5));
    numbers.put("f", 1.25f);
    numbers.put("d", 2.5d);
    JsonFormatOptions pretty =
        JsonFormatOptions.STRICT
            .withSurrogatePolicy(SurrogatePolicy.REJECT)
            .withDuplicateKeyPolicy(DuplicateKeyPolicy.ALLOW_LAST)
            .withMaxDepth(16)
            .withIndent(2);
    String formatted = JsonCodec.writeString(numbers, pretty);
    assertTrue(formatted.contains("\n  \"i\": 1,"), formatted);
    assertNotNull(JsonCodec.readTree(formatted, pretty));

    // Duplicate key policy: ALLOW_LAST vs REJECT.
    assertEquals(
        Map.of("x", BigDecimal.valueOf(2)),
        JsonCodec.readTree("{\"x\":1,\"x\":2}", pretty));
    assertThrows(
        IllegalArgumentException.class,
        () -> JsonCodec.readTree("{\"x\":1,\"x\":2}".getBytes(StandardCharsets.UTF_8)));

    // Malformed, non-finite, unquoted, trailing, control-char, deep, and invalid UTF-8 inputs.
    for (String bad :
        List.of(
            "{\"x\":1,\"x\":2}",
            "{}{}",
            "{x:1}",
            "[1,]",
            "// comment\n{}",
            "NaN",
            "[01]",
            "\"\u0001\"",
            "[".repeat(66) + "]".repeat(66),
            "\"\\u123g\"",
            "\"\\q\"",
            "-",
            "1.",
            "1e+")) {
      assertThrows(
          IllegalArgumentException.class,
          () -> JsonCodec.readTree(bad.getBytes(StandardCharsets.UTF_8)),
          bad);
    }
    assertThrows(
        IllegalArgumentException.class,
        () -> JsonCodec.readTree(new byte[] {(byte) 0xc3, 0x28}));
    assertThrows(IllegalArgumentException.class, () -> JsonCodec.writeBytes(new Object()));
    assertThrows(IllegalArgumentException.class, () -> JsonCodec.writeBytes(Double.NaN));
    assertThrows(IllegalArgumentException.class, () -> JsonCodec.writeBytes(Float.POSITIVE_INFINITY));
  }

  @Test
  void streamAndTapeFormattingCompactAndIndented() {
    byte[] ndjson = "{\"a\":1,\"b\":[true,\"ok\"]}\n{\"a\":2,\"b\":[]}\n".getBytes(StandardCharsets.UTF_8);
    try (JsonSession session = JsonJvm.openSession(sharedLibrary(), JsonLimits.DEFAULT);
        JsonStream stream = session.stream(JsonStreamOptions.DEFAULT)) {
      stream.feed(ndjson, 0, ndjson.length);
      stream.finish();
      TapeValue first = Objects.requireNonNull(stream.next());
      assertEquals("{\"a\":1,\"b\":[true,\"ok\"]}", JsonStream.format(first, JsonFormatOptions.STRICT));
      String indented =
          new String(
              JsonStream.formatBytes(first, JsonFormatOptions.STRICT.withIndent(2)),
              StandardCharsets.UTF_8);
      assertEquals("{\n  \"a\": 1,\n  \"b\": [\n    true,\n    \"ok\"\n  ]\n}", indented);
      TapeValue second = Objects.requireNonNull(stream.next());
      assertEquals("{\"a\":2,\"b\":[]}", JsonStream.format(second, JsonFormatOptions.STRICT));
      assertNull(stream.next());
      assertNull(TruffleTape.next(stream));
    }
    try (JsonSession session = JsonJvm.openSession(sharedLibrary(), JsonLimits.DEFAULT);
        JsonStream stream = session.stream(JsonStreamOptions.DEFAULT)) {
      stream.feed(ndjson, 0, ndjson.length);
      stream.finish();
      Object guest = Objects.requireNonNull(TruffleTape.next(stream));
      assertEquals(1L, InteropLibrary.getUncached().asLong(InteropLibrary.getUncached().readMember(guest, "a")));
    } catch (Exception e) {
      fail(e);
    }
  }

  @Test
  void subtreeJsonPlanDecodesAllScalarFieldKindsAndNestedRecordsWithoutReparse() throws Exception {
    Schema childSchema =
        new Schema(
            "Child",
            List.of(
                Field.int32("id", false, false),
                Field.string("label", true, false),
                Field.uint16("code", false, true)));
    Field childArrayElement =
        new Field(
            "item",
            Field.Kind.RECORD,
            false,
            false,
            Constraints.NONE.withRecordType("Child"));
    Schema itemSchema =
        new Schema(
            "Item",
            List.of(
                Field.int32("i", false, false),
                Field.int64("l", false, false),
                Field.int16("h", false, false),
                Field.int8("y", false, false),
                Field.charString("c", false, false),
                Field.float32("f", false, false),
                Field.float64("d", false, false),
                Field.string("s", false, false),
                Field.bool("b", false, false),
                Field.integer("u", 64, false, false, true),
                new Field(
                    "child",
                    Field.Kind.RECORD,
                    true,
                    false,
                    Constraints.NONE.withRecordType("Child")),
                new Field(
                    "tags",
                    Field.Kind.ARRAY,
                    false,
                    false,
                    Constraints.NONE.withElement(Field.int32("tag", false, false))),
                new Field(
                    "children",
                    Field.Kind.ARRAY,
                    false,
                    false,
                    Constraints.NONE.withElement(childArrayElement)),
                new Field(
                    "labels",
                    Field.Kind.ARRAY,
                    false,
                    false,
                    Constraints.NONE.withElement(Field.string("label", false, false))),
                new Field(
                    "bigs",
                    Field.Kind.ARRAY,
                    false,
                    false,
                    Constraints.NONE.withElement(Field.integer("big", 64, false, false, false)))));

    byte[] envelope =
        ("""
        {
          "meta": "envelope",
          "payload": {
            "i": -42,
            "l": 9007199254740993,
            "h": -32000,
            "y": 127,
            "c": "K",
            "f": 1.5,
            "d": -3.125,
            "s": "komodo",
            "b": true,
            "u": 18446744073709551615,
            "extra_ignored": {"nested": [1, 2, 3]},
            "child": {"id": 7, "label": null, "code": 65535},
            "tags": [10, 20, 30],
            "children": [
              {"id": 1, "label": "first"},
              {"id": 2, "label": "second", "code": 65}
            ],
            "labels": ["alpha", "beta"],
            "bigs": [18446744073709551615]
          }
        }
        """)
            .getBytes(StandardCharsets.UTF_8);

    try (JsonDecoder decoder = JsonJvm.open(sharedLibrary());
        JsonPlan plan = decoder.compile(itemSchema, Map.of("Child", childSchema));
        JsonMessage message = decoder.decode(envelope)) {
      TapeValue subtree = message.root().member("payload");
      assertTrue(subtree.nodeIndex() > 0);
      TypedRecord record = plan.decode(subtree);
      // Close the source message first: decoded TypedRecord owns its extracted slots independently.
      message.close();
      try (record) {
        assertTrue(record.hasValue(0));
        assertEquals(-42L, record.longValue(0));
        assertEquals(9007199254740993L, record.longValue(1));
        assertEquals(-32000L, record.longValue(2));
        assertEquals(127L, record.longValue(3));
        assertEquals("K", record.stringValue(4));
        assertEquals(1.5d, record.doubleValue(5));
        assertEquals(-3.125d, record.doubleValue(6));
        assertEquals("komodo", record.stringValue(7));
        assertArrayEquals("komodo".getBytes(StandardCharsets.UTF_8), record.utf8Value(7));
        assertTrue(record.booleanValue(8));
        assertEquals(new BigInteger("18446744073709551615"), record.unsignedValue(9));

        TypedRecord child = record.record(10);
        assertEquals(7L, child.longValue(0));
        assertTrue(child.isNull(1));
        assertEquals(65535L, child.longValue(2));

        TypedArray tags = record.array(11);
        assertEquals(3, tags.size());
        assertEquals(20L, tags.longValue(1));

        TypedArray children = record.array(12);
        assertEquals(2, children.size());
        assertEquals("first", children.record(0).stringValue(1));
        assertFalse(children.record(0).isPresent(2));
        assertEquals(65L, children.record(1).longValue(2));

        TypedArray labels = record.array(13);
        assertEquals("alpha", labels.stringValue(0));
        assertArrayEquals("beta".getBytes(StandardCharsets.UTF_8), labels.utf8Value(1));

        InteropLibrary io = InteropLibrary.getUncached();
        Object guest = TruffleTape.guestView(record);
        assertEquals(
            new BigInteger("18446744073709551615"), io.asBigInteger(io.readMember(guest, "u")));
        Object guestBigs = io.readMember(guest, "bigs");
        assertEquals(
            new BigInteger("18446744073709551615"),
            io.asBigInteger(io.readArrayElement(guestBigs, 0)));
        assertNotNull(record.snapshot());
      }
      var closed = assertThrows(IllegalStateException.class, () -> record.longValue(0));
      assertTrue(closed.getMessage().contains("JSON"), closed::getMessage);

      // Contract rejections on subtree decoding: out-of-range int8, wrong char length, duplicate key.
      try (JsonMessage badByte =
          decoder.decode(
              """
              {"i":1,"l":1,"h":1,"y":200,"c":"A","f":1.0,"d":1.0,"s":"a","b":false,"child":null,"tags":[],"children":[],"labels":[],"bigs":[]}
              """
                  .getBytes(StandardCharsets.UTF_8))) {
        assertThrows(IllegalArgumentException.class, () -> plan.decode(badByte.root()));
      }
      try (JsonMessage badChar =
          decoder.decode(
              """
              {"i":1,"l":1,"h":1,"y":1,"c":"AB","f":1.0,"d":1.0,"s":"a","b":false,"child":null,"tags":[],"children":[],"labels":[],"bigs":[]}
              """
                  .getBytes(StandardCharsets.UTF_8))) {
        assertThrows(IllegalArgumentException.class, () -> plan.decode(badChar.root()));
      }
      // Missing required field ('s' omitted) is rejected by subtree plan decoding.
      try (JsonMessage missingRequired =
          decoder.decode(
              """
              {"i":1,"l":1,"h":1,"y":1,"c":"A","f":1.0,"d":1.0,"b":false,"child":null,"tags":[],"children":[],"labels":[],"bigs":[]}
              """
                  .getBytes(StandardCharsets.UTF_8))) {
        assertThrows(IllegalArgumentException.class, () -> plan.decode(missingRequired.root()));
      }
    }
  }
}
