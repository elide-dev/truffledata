package dev.elide.truffledata.toml;

import static org.junit.jupiter.api.Assertions.*;

import com.oracle.truffle.api.interop.InteropLibrary;
import dev.elide.truffledata.toml.TomlDocument.Form;
import dev.elide.truffledata.toml.TomlDocument.Type;
import dev.elide.truffledata.truffle.TruffleTape;
import java.nio.ByteBuffer;
import java.nio.charset.StandardCharsets;
import java.time.LocalDate;
import java.time.LocalDateTime;
import java.time.LocalTime;
import java.time.OffsetDateTime;
import java.time.ZoneOffset;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.Executors;
import org.junit.jupiter.api.Test;

final class TomlTest {
  @Test
  void publicTypeAndFormNames() {
    assertEquals(
        List.of(Form.values()),
        List.of("TABLE", "IMPLICIT", "DOTTED", "INLINE", "ARRAY", "ARRAY_OF_TABLES", "SCALAR")
            .stream()
            .map(Form::valueOf)
            .toList());
    assertEquals(
        List.of(Type.values()),
        List.of(
                "TABLE",
                "ARRAY",
                "STRING",
                "INTEGER",
                "FLOAT",
                "BOOLEAN",
                "DATE",
                "TIME",
                "LOCAL_DATE_TIME",
                "OFFSET_DATE_TIME")
            .stream()
            .map(Type::valueOf)
            .toList());
  }

  @Test
  void preservesFormsLocationsAndSourceSpelling() {
    var doc =
        Toml.parse(
            "# examples\r\n"
                + "[server.http]\r\n"
                + "'foo.bar' = { port = 0x1F90, tls.on = true, }\r\n"
                + "foo.bar = 'baz'\r\n"
                + "[[users]]\r\n"
                + "name = 'zoë'");
    var root = doc.root();
    assertSame(doc.snapshot(), doc.snapshot().snapshot());
    assertEquals(Form.TABLE, doc.form(root));
    assertEquals(Form.IMPLICIT, doc.form(root.member("server")));
    var http = root.member("server").member("http");
    assertEquals(Form.TABLE, doc.form(http));
    assertEquals(2, doc.line(http));
    var key = http.keyAt(0);
    assertEquals("'foo.bar'", key.rawText());
    assertEquals("foo.bar", key.stringValue());
    assertEquals(3, doc.line(key));
    assertEquals(1, doc.column(key));
    var config = http.member("foo.bar");
    assertEquals(Form.INLINE, doc.form(config));
    assertEquals(13, doc.column(config));
    assertEquals(Form.DOTTED, doc.form(config.member("tls")));
    assertEquals(Form.DOTTED, doc.form(http.member("foo")));
    assertTrue(config.member("tls").member("on").booleanValue());
    assertEquals("baz", http.member("foo").member("bar").stringValue());
    assertEquals(8080, config.member("port").longValue());
    assertEquals("0x1F90", config.member("port").rawText());
    assertEquals(Form.ARRAY_OF_TABLES, doc.form(root.member("users")));
    assertEquals(6, doc.line(root.member("users").element(0).member("name")));
    assertThrows(IllegalArgumentException.class, () -> doc.type(Toml.parse("").root()));
  }

  @Test
  void ownedAfterReturnAndGuestReadable() throws Exception {
    byte[] bytes = "k = ['你好', 42, 1979-05-27, 12:34]\n".getBytes(StandardCharsets.UTF_8);
    var doc = Toml.parse(bytes);
    Arrays.fill(bytes, (byte) 0);
    assertEquals(7, doc.snapshot().nodeCount());
    assertTrue(TruffleTape.assumption(doc.snapshot()).isValid());
    var array = doc.root().member("k");
    assertEquals(Form.ARRAY, doc.form(array));
    assertEquals(Type.DATE, doc.type(array.element(2)));
    assertEquals(Type.TIME, doc.type(array.element(3)));
    assertEquals("12:34:00", array.element(3).stringValue());
    assertEquals("12:34", array.element(3).rawText());
    assertEquals("'你好'", array.snapshot().root().element(0).rawText());
    try (var executor = Executors.newFixedThreadPool(3)) {
      var tasks = new ArrayList<java.util.concurrent.Future<String>>();
      for (int i = 0; i < 12; i++) {
        tasks.add(
            executor.submit(() -> {
              var interop = InteropLibrary.getUncached();
              Object guest = interop.readMember(TruffleTape.guest(doc.root()), "k");
              assertEquals(42, interop.asLong(interop.readArrayElement(guest, 1)));
              assertEquals(1, Toml.parse("x=1").root().member("x").longValue());
              return interop.asString(interop.readArrayElement(guest, 0));
            }));
      }
      for (var task : tasks) assertEquals("你好", task.get());
    }
  }

  @Test
  void errorLocationsAndLimits() {
    var conflict = assertThrows(TomlException.class, () -> Toml.parse("[a]\r\n'b'=1\r\nb=2"));
    assertEquals(3, conflict.line());
    assertEquals(1, conflict.column());
    assertEquals(12, conflict.offset());
    assertTrue(conflict.getMessage().contains("line 2"));
    assertThrows(TomlException.class, () -> Toml.parse(new byte[] {(byte) 0xff}));
    assertThrows(IllegalArgumentException.class, () -> Toml.parse("k='\ud800'"));
    assertThrows(IllegalArgumentException.class, () -> Toml.parse(new byte[16 * 1024 * 1024 + 1]));
    assertThrows(
        TomlException.class, () -> Toml.parse("k=" + "[".repeat(1000) + "1" + "]".repeat(1000)));
    assertEquals(0, Toml.parse("").root().size());
  }

  @Test
  void rejectsMalformedNativeRecordsBeforePublishing() {
    // End without a container, an unknown root tag and an out-of-bounds source span.
    for (byte[] bytes :
        List.of(
            new byte[] {7},
            new byte[] {99, 0, 0, 0, 0, 0, 0, 0, 0},
            new byte[] {1, 0, 0, 0, 0, 1, 0, 0, 0})) {
      assertThrows(
          IllegalStateException.class,
          () -> TomlDocument.decode(new byte[0], ByteBuffer.wrap(bytes)));
    }
  }

  @Test
  void writerRoundTrip() {
    var input = new LinkedHashMap<String, Object>();
    String text = "\\\"\r\n\u0000\u007f🌏";
    input.put("a.b", Map.of("", text));
    input.put(
        "quoted\"key", List.of(true, -0.0, Long.MIN_VALUE, Double.POSITIVE_INFINITY, Float.NaN));
    input.put(
        "temporal",
        List.of(
            LocalDate.of(2024, 2, 29),
            LocalTime.of(12, 30),
            LocalDateTime.of(2024, 2, 29, 12, 30),
            OffsetDateTime.parse("2024-02-29T12:30:01.123-07:00")));
    var doc = Toml.parse(Toml.write(input));
    var root = doc.root();
    assertEquals("a.b", root.keyAt(0).stringValue());
    assertEquals(text, root.member("a.b").member("").stringValue());
    var array = root.member("quoted\"key");
    assertTrue(array.element(0).booleanValue());
    assertEquals(-0.0, array.element(1).doubleValue());
    assertEquals(Long.MIN_VALUE, array.element(2).longValue());
    assertEquals(Double.POSITIVE_INFINITY, array.element(3).doubleValue());
    assertTrue(Double.isNaN(array.element(4).doubleValue()));
    var dates = root.member("temporal");
    assertEquals(Type.DATE, doc.type(dates.element(0)));
    assertEquals(Type.TIME, doc.type(dates.element(1)));
    assertEquals(Type.LOCAL_DATE_TIME, doc.type(dates.element(2)));
    assertEquals(Type.OFFSET_DATE_TIME, doc.type(dates.element(3)));
    assertEquals("2024-02-29T12:30:01.123-07:00", dates.element(3).stringValue());
  }

  @Test
  void writerRejectsUnsupportedInput() {
    var cyclic = new ArrayList<Object>();
    cyclic.add(cyclic);
    for (Object invalid :
        List.of(
            cyclic,
            new Object(),
            Map.of(1, 1),
            "\udfff",
            LocalDate.of(-1, 1, 1),
            OffsetDateTime.of(2020, 1, 1, 1, 1, 1, 0, ZoneOffset.ofTotalSeconds(1))))
      assertThrows(IllegalArgumentException.class, () -> Toml.write(Map.of("x", invalid)));
    assertThrows(
        IllegalArgumentException.class,
        () -> Toml.write(java.util.Collections.singletonMap("x", null)));
  }

  @Test
  void catalogOrderingSourceAndTimeOffsets() {
    String text =
        "[['demo.lib'.plugins]]\r\nid = 'α'\r\n"
            + "[other]\r\nversion = 1\r\n"
            + "[\"demo.lib\"]\r\n"
            + "issued = 2026-01-01 00:00-00:00\r\n"
            + "'🍎' = \"é\"";
    var doc = Toml.parse(text);
    var alias = doc.root().keyAt(0);
    assertEquals("demo.lib", alias.stringValue());
    assertEquals("'demo.lib'", alias.rawText());
    assertEquals(1, doc.line(alias));
    assertEquals("other", doc.root().keyAt(1).stringValue());
    var lib = doc.root().member("demo.lib");
    assertEquals(Form.TABLE, doc.form(lib));
    assertEquals(5, doc.line(lib));
    assertEquals("α", lib.member("plugins").element(0).member("id").stringValue());
    var date = lib.member("issued");
    assertEquals("2026-01-01T00:00:00-00:00", date.stringValue());
    assertEquals("2026-01-01 00:00-00:00", date.rawText());
    assertEquals(10, doc.column(lib.member("🍎")));
    assertEquals(7, doc.line(lib.member("🍎")));
    assertEquals(
        text.substring(0, text.lastIndexOf("\"é\"")).getBytes(StandardCharsets.UTF_8).length,
        doc.offset(lib.member("🍎")));
    assertThrows(IllegalArgumentException.class, () -> doc.offset(lib.snapshot().root()));
  }

  @Test
  void unicodeDiagnosticsAndDecoderBuffers() {
    // Cross multiple UTF-8 validation buffer boundaries with a surrogate pair at the edge.
    String body = ("x".repeat(255) + "🌎").repeat(16);
    assertEquals(body, Toml.parse("\uFEFFx = '" + body + "'").root().member("x").stringValue());
    String bad = "a = 1\r\n'é' = '";
    byte[] prefix = bad.getBytes(StandardCharsets.UTF_8);
    for (byte[] invalid :
        List.of(
            new byte[] {(byte) 0xf0, (byte) 0x9f},
            new byte[] {(byte) 0xc0, (byte) 0x80},
            new byte[] {(byte) 0xed, (byte) 0xa0, (byte) 0x80},
            new byte[] {(byte) 0xff})) {
      var bytes = Arrays.copyOf(prefix, prefix.length + invalid.length);
      System.arraycopy(invalid, 0, bytes, prefix.length, invalid.length);
      var ex = assertThrows(TomlException.class, () -> Toml.parse(bytes));
      assertEquals(prefix.length, ex.offset());
      assertEquals(2, ex.line());
      assertEquals(9, ex.column());
    }
    var duplicate =
        assertThrows(TomlException.class, () -> Toml.parse("a.'b.c'=1\na.\"b\\u002ec\"=2"));
    assertTrue(duplicate.getMessage().contains("a.\"b.c\""));
    var escaped =
        assertThrows(TomlException.class, () -> Toml.parse("\"\\u001b[31m\"=1\n\"\\u001b[31m\"=2"));
    assertTrue(escaped.getMessage().codePoints().noneMatch(Character::isISOControl));
  }

  @Test
  void mutatedInputNeverLeaksAPartialDocument() {
    byte[] seed =
        ("[[dependencies]]\r\nname = 'café'\r\n"
                + "features = [true, { path = 'lib', date = 2024-02-29 }]\r\n")
            .getBytes(StandardCharsets.UTF_8);
    int valid = 0, rejected = 0;
    for (int i = 0; i < seed.length; i++) {
      for (byte b : new byte[] {0, (byte) 0xff, '\r', '[', '}', '\'', '#', 'x'}) {
        byte[] bytes = seed.clone();
        bytes[i] = b;
        try {
          var doc = Toml.parse(bytes);
          assertEquals(Type.TABLE, doc.type(doc.root()));
          assertTrue(doc.snapshot().nodeCount() >= 1);
          valid++;
        } catch (TomlException e) {
          assertTrue(e.offset() >= 0 && e.offset() <= bytes.length);
          int line = 1, start = 0;
          for (int j = 0; j < e.offset(); j++) {
            if (bytes[j] == '\n') {
              line++;
              start = j + 1;
            }
          }
          assertEquals(line, e.line());
          assertEquals(e.offset() - start + 1, e.column());
          rejected++;
        }
      }
    }
    assertTrue(valid > 0 && rejected > 0);
    assertEquals(
        "café",
        Toml.parse(seed).root().member("dependencies").element(0).member("name").stringValue());
  }
}
