package dev.elide.truffledata.toml;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;

import java.time.LocalDate;
import java.time.LocalDateTime;
import java.time.LocalTime;
import java.time.OffsetDateTime;
import java.time.ZoneOffset;
import java.util.ArrayList;
import java.util.Collections;
import java.util.IdentityHashMap;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Random;
import org.junit.jupiter.api.Test;

final class TomlWriterTest {
  @Test
  void generatedLiteralKeysAndMixedArraysRoundTrip() {
    var random = new Random(0x544f4d4cL);
    for (int i = 0; i < 256; i++) {
      String key = text(random);
      String value = text(random);
      long integer = random.nextLong();
      double number = Double.longBitsToDouble(random.nextLong());
      float single = Float.intBitsToFloat(random.nextInt());
      var fields = Map.of(key, List.of(value, integer, number, single));
      var doc = Toml.parse(Toml.write(Map.of("records", List.of(fields))));
      var items = doc.root().member("records").element(0).member(key);
      assertEquals(value, items.element(0).stringValue());
      assertEquals(integer, items.element(1).longValue());
      assertEquals(number, items.element(2).doubleValue());
      assertEquals(single, (float) items.element(3).doubleValue());
    }
  }

  private static String text(Random random) {
    String edges = "\0\t\r\n\"'\\.#[]={} \u007f\u0080\u07ff\u0800\ufeff\uffff";
    var result = new StringBuilder();
    for (int i = random.nextInt(40); i > 0; i--) {
      if (random.nextBoolean()) result.append(edges.charAt(random.nextInt(edges.length())));
      else result.appendCodePoint(random.nextInt(0x10000, 0x110000));
    }
    return result.toString();
  }

  @Test
  void numericAndTimeBoundaries() {
    var first = LocalDate.of(0, 1, 1);
    var last = LocalDateTime.of(LocalDate.of(9999, 12, 31), LocalTime.MAX).atOffset(ZoneOffset.MIN);
    var numbers =
        List.of(
            (byte) -1,
            Short.MIN_VALUE,
            Long.MAX_VALUE,
            0.1f,
            -0.0f,
            Double.MIN_VALUE,
            Double.MAX_VALUE,
            Double.NEGATIVE_INFINITY,
            Double.NaN);
    var root = Toml.parse(Toml.write(Map.of("n", numbers, "first", first, "last", last))).root();
    var n = root.member("n");
    assertEquals(-1, n.element(0).longValue());
    assertEquals(Short.MIN_VALUE, n.element(1).longValue());
    assertEquals(Long.MAX_VALUE, n.element(2).longValue());
    assertEquals("0.1", n.element(3).rawText());
    assertEquals(-0.0, n.element(4).doubleValue());
    assertEquals(Double.MIN_VALUE, n.element(5).doubleValue());
    assertEquals(Double.MAX_VALUE, n.element(6).doubleValue());
    assertEquals(Double.NEGATIVE_INFINITY, n.element(7).doubleValue());
    assertEquals(Double.NaN, n.element(8).doubleValue());
    assertEquals(first, LocalDate.parse(root.member("first").stringValue()));
    assertEquals(last, OffsetDateTime.parse(root.member("last").stringValue()));
    assertThrows(IllegalArgumentException.class, () -> Toml.write(Map.of("t", last.plusYears(1))));
  }

  @Test
  void rejectsDuplicateNamesUnpairedKeysAndCyclesButAllowsSharedValues() {
    var duplicate = new IdentityHashMap<String, Object>();
    duplicate.put(new String("same"), 1);
    duplicate.put(new String("same"), 2);
    assertThrows(IllegalArgumentException.class, () -> Toml.write(duplicate));
    assertThrows(IllegalArgumentException.class, () -> Toml.write(Map.of("nested", duplicate)));
    assertThrows(IllegalArgumentException.class, () -> Toml.write(Map.of("\ud800x", 1)));
    var child = new LinkedHashMap<String, Object>();
    child.put("ok", true);
    var parent = Map.of("pair", List.of(child, child));
    assertEquals("\"pair\" = [{\"ok\" = true}, {\"ok\" = true}]\n", Toml.write(parent));
    child.put("cycle", parent);
    assertThrows(IllegalArgumentException.class, () -> Toml.write(parent));
  }

  @Test
  void mixedDepthMatchesReader() {
    Object node = 42;
    for (int i = 1; i < Toml.MAX_DEPTH; i++) {
      node = (i & 1) == 0 ? List.of(node) : Map.of("k", node);
    }
    Toml.parse(Toml.write(Map.of("root", node)));
    var deeper = Map.of("root", List.of(node));
    assertThrows(IllegalArgumentException.class, () -> Toml.write(deeper));
  }

  @Test
  void tokenLimitIncludesWhitespaceDecimalPointsAndEof() {
    // One assignment to a nonempty integer array costs 6 + 3*n tokens. A fractional
    // time adds two tokens, so this document fills the entire budget including EOF.
    int n = (Toml.MAX_TOKENS - 8) / 3;
    var items = new ArrayList<Object>(Collections.nCopies(n, 1));
    items.set(0, LocalTime.MAX);
    var data = Map.of("items", items);
    assertEquals(n, Toml.parse(Toml.write(data)).root().member("items").size());
    items.set(1, List.of()); // Two bracket tokens in place of one integer.
    assertThrows(IllegalArgumentException.class, () -> Toml.write(data));
  }

  @Test
  void byteLimitIncludesEscapeExpansionAndMultiByteScalars() {
    int limit = 16 * 1024 * 1024;
    // Two quotes for each string plus " = " and newline, with 2+3+4 bytes of key text.
    String key = "é漢🌏";
    int budget = limit - 8 - 9;
    String value = "\0".repeat(budget / 6) + "x".repeat(budget % 6);
    assertEquals(limit - 9 + key.length(), Toml.write(Map.of(key, value)).length());
    assertThrows(IllegalArgumentException.class, () -> Toml.write(Map.of(key + "!", value)));
  }
}
