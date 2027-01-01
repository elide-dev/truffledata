package dev.elide.truffledata.v8;

import static org.junit.jupiter.api.Assertions.*;

import dev.elide.truffledata.ContractViolation;
import dev.elide.truffledata.DataNull;
import java.math.BigInteger;
import java.util.*;
import org.junit.jupiter.api.Test;

class V8Test {
  private static byte[] hex(String text) {
    return HexFormat.of().parseHex(text);
  }

  // Node 26.0.0 v8.serialize(value), or v8.Serializer.writeHeader + writeValue where noted.
  // Require byte equality for these fixtures, even though JS values have multiple valid encodings.
  private static Object node(String text) {
    byte[] wire = hex(text);
    Object value = V8.decode(wire);
    assertArrayEquals(wire, V8.encode(value));
    return value;
  }

  @Test
  void primitives() {
    var values =
        node(
            "ff0f410e305f4654495449534e000000000000f43f4e00000000000000805a100100000000000000"
                + "5a005a21cb444271764eb6429d0200000000000063043cd810df2201e900630200d824000e");
    assertEquals(
        List.of(
            DataNull.INSTANCE,
            V8.Special.UNDEFINED,
            false,
            true,
            42L,
            -42L,
            1.25,
            -0.0,
            BigInteger.ONE,
            BigInteger.ZERO,
            new BigInteger("-12345678901234567890123"),
            "🌐",
            "é",
            "\ud800"),
        values);
    assertEquals("🌐", V8.decode(hex("ff0f5304f09f8c90")));
    assertSame(DataNull.INSTANCE, V8.decode(V8.encode(null)));
    for (long n : new long[] {Integer.MIN_VALUE, Integer.MAX_VALUE, 0xffffffffL}) {
      assertEquals(n, V8.decode(V8.encode(n)));
    }
    assertEquals(-9007199254740991d, V8.decode(V8.encode(-9007199254740991L)));
    for (Object o :
        List.of(
            Double.NaN,
            Double.POSITIVE_INFINITY,
            BigInteger.ONE.shiftLeft(63),
            BigInteger.ONE.shiftLeft(64).negate(),
            "€".repeat(100))) {
      assertEquals(o, V8.decode(V8.encode(o)));
    }
  }

  @Test
  void seededGraphsPreserveValuesAndReferences() {
    var random = new Random(0x266_000fL);
    var plan = V8.Plan.compile(List.of("parent"), V8.Budget.DEFAULT);
    for (int trial = 0; trial < 512; trial++) {
      String label = "trial " + trial;
      var root = new V8.DenseArray();
      var bytes = new byte[random.nextInt(1, 257)];
      random.nextBytes(bytes);
      int offset = random.nextInt(bytes.length);
      var view = new V8.View(V8.ViewKind.UINT8, bytes, offset, bytes.length - offset, false);
      root.add(view);
      root.add(bytes);
      root.add(view);
      root.add(root);
      root.properties().put("parent", root);
      int count = random.nextInt(1, 33);
      for (int i = 0; i < count; i++) {
        root.add(
            switch (random.nextInt(8)) {
              case 0 -> V8.Special.HOLE;
              case 1 -> V8.Special.UNDEFINED;
              case 2 -> DataNull.INSTANCE;
              case 3 -> (long) random.nextInt();
              case 4 -> Double.longBitsToDouble(random.nextLong());
              case 5 -> new BigInteger(random.nextInt(513), random).negate();
              case 6 -> random.nextBoolean();
              default ->
                  Character.toString((char) random.nextInt(65536)).repeat(random.nextInt(130));
            });
      }
      byte[] wire = V8.encode(root);
      assertArrayEquals(wire, plan.encode(root), label);
      assertArrayEquals(wire, plan.encode(plan.decode(wire)), label);
      var copy = (V8.DenseArray) V8.decode(wire);
      var actual = (V8.View) copy.getFirst();
      assertEquals(offset, actual.byteOffset(), label);
      assertArrayEquals(bytes, actual.buffer(), label);
      assertSame(actual.buffer(), copy.get(1), label);
      assertSame(actual, copy.get(2), label);
      assertSame(copy, copy.get(3), label);
      assertSame(copy, copy.properties().get("parent"), label);
      assertEquals(root.subList(4, root.size()), copy.subList(4, copy.size()), label);
      assertArrayEquals(wire, V8.encode(copy), label);
    }
  }

  @Test
  void plannedPrefixPreservesOrderAndIdentityAcrossCalls() {
    var hints = new ArrayList<>(List.of("id", "name", "self"));
    var plan = V8.Plan.compile(hints, V8.Budget.DEFAULT);
    hints.clear();
    var child = new LinkedHashMap<String, Object>();
    child.put("id", 42L);
    child.put("name", "Ada");
    child.put("self", child);
    var root = new LinkedHashMap<String, Object>();
    root.put("id", child);
    root.put("extra", child);
    root.put("name", child);
    byte[] wire = V8.encode(root);
    assertArrayEquals(wire, plan.encode(root));
    var copy = (Map<?, ?>) plan.decode(wire);
    assertEquals(List.copyOf(root.keySet()), List.copyOf(copy.keySet()));
    var nested = (Map<?, ?>) copy.get("id");
    assertSame(nested, copy.get("extra"));
    assertSame(nested, nested.get("self"));
    assertNotSame(nested, ((Map<?, ?>) plan.decode(wire)).get("id"));
    assertArrayEquals(wire, plan.encode(copy));
    assertEquals(Map.of("id", true), plan.decode(hex("ff0e6f53026964547b01")));
    assertSame(DataNull.INSTANCE, plan.decode(plan.encode(null)));
    assertThrows(
        IllegalArgumentException.class,
        () -> V8.Plan.compile(List.of("id", "id"), V8.Budget.DEFAULT));
    var duplicates = new IdentityHashMap<String, Object>();
    duplicates.put(new String("id"), 1);
    duplicates.put(new String("id"), 2);
    assertThrows(ContractViolation.class, () -> plan.encode(duplicates));
    assertThrows(ContractViolation.class, () -> plan.decode(hex("ff0f6f220269645453026964467b02")));
    for (int i = 0; i < wire.length; i++) {
      var truncated = Arrays.copyOf(wire, i);
      assertThrows(ContractViolation.class, () -> plan.decode(truncated));
    }
  }

  @Test
  void plannedPropertiesPreserveWireAlignmentIndicesAndLimits() {
    var names = List.of("", "x", "é", "☀", "\ud800", "☀".repeat(64), "0", "4294967294", "01");
    var map = new LinkedHashMap<String, Object>();
    for (String name : names) map.put(name, true);
    for (Object first : List.of(0L, false)) {
      map.put("", first);
      byte[] wire = V8.encode(map);
      int items = 1 + names.size() * 2;
      var exact = new V8.Budget(wire.length, items, 1);
      var plan = V8.Plan.compile(names, exact);
      assertSame(exact, plan.budget());
      assertArrayEquals(wire, plan.encode(map));
      assertEquals(map, plan.decode(wire));
      for (var budget :
          List.of(
              new V8.Budget(wire.length - 1, items, 1),
              new V8.Budget(wire.length, items - 1, 1),
              new V8.Budget(wire.length, items, 0))) {
        var limited = V8.Plan.compile(names, budget);
        assertThrows(ContractViolation.class, () -> limited.encode(map));
        assertThrows(ContractViolation.class, () -> limited.decode(wire));
      }
    }
    var plan = V8.Plan.compile(List.of("1"), V8.Budget.DEFAULT);
    var sparse = new V8.SparseArray(2, Map.of("1", true));
    assertArrayEquals(V8.encode(sparse), plan.encode(sparse));
    assertEquals(sparse, plan.decode(plan.encode(sparse)));
    assertThrows(
        ContractViolation.class, () -> plan.encode(new V8.SparseArray(1, sparse.properties())));
    assertThrows(ContractViolation.class, () -> plan.decode(hex("ff0f6101490254400101")));
    var dense = new V8.DenseArray();
    dense.properties().put("1", true);
    assertThrows(ContractViolation.class, () -> plan.encode(dense));
  }

  @Test
  void identityAndCycles() {
    // const o={id:1}; o.self=o; const m=new Map(),s=new Set();
    // m.set(m,m).set({},o).set({},o); s.add(s).add(m); v8.serialize([o,o,m,s])
    var values =
        (List<?>)
            node(
                "ff0f41046f220269644902220473656c665e017b025e013b5e025e02"
                    + "6f7b005e016f7b005e013a06275e055e022c02240004");
    var o = (Map<?, ?>) values.get(0);
    assertSame(o, o.get("self"));
    assertSame(o, values.get(1));
    var map = (V8.JsMap) values.get(2);
    assertSame(map, map.entries().getFirst().key());
    assertSame(map, map.entries().getFirst().value());
    assertNotSame(map.entries().get(1).key(), map.entries().get(2).key());
    assertSame(o, map.entries().get(1).value());
    var set = (V8.JsSet) values.get(3);
    assertSame(set, set.values().get(0));
    assertSame(map, set.values().get(1));
  }

  @Test
  void arrays() {
    var sparse =
        (V8.SparseArray)
            node("ff0f61feffffff0f4e0000a0ffffffef412201612203666f6f5e004002feffffff0f");
    assertEquals(4294967294L, sparse.length());
    assertEquals("a", sparse.properties().get("4294967293"));
    assertSame(sparse, sparse.properties().get("foo"));
    var dense = (V8.DenseArray) node("ff0f4102490249042203666f6f5e00240102");
    assertEquals(List.of(1L, 2L), dense);
    assertSame(dense, dense.properties().get("foo"));
    assertEquals(
        List.of(V8.Special.HOLE, V8.Special.UNDEFINED), V8.decode(hex("ff0f41022d5f240002")));
  }

  @Test
  void editingDenseArraysKeepsNonIndexProperties() {
    var dense = (V8.DenseArray) V8.decode(V8.encode(List.of(1, 2)));
    dense.properties().put("01", true);
    dense.properties().put("4294967295", false);
    assertEquals(1L, dense.remove(0));
    assertEquals(2L, dense.set(0, new V8.Box(42)));
    var copy = (V8.DenseArray) V8.decode(V8.encode(dense));
    assertEquals(new V8.Box(42.0), copy.getFirst());
    assertEquals(dense.properties(), copy.properties());
    dense.properties().put("0", true);
    assertThrows(ContractViolation.class, () -> V8.encode(dense));
  }

  @Test
  void views() {
    // new Float16Array([1]) in direct V8 and Node's host-object form.
    assertEquals(V8.ViewKind.FLOAT16, ((V8.View) node("ff0f4202003c5668000200")).kind());
    assertEquals(V8.ViewKind.FLOAT16, ((V8.View) node("ff0f5c0d02003c")).kind());
    // Version 14 carries the same flags field for a fixed view. Writers upgrade to 15.
    assertArrayEquals(
        hex("ff0f4202003c5668000200"), V8.encode(V8.decode(hex("ff0e4202003c5668000200"))));

    // v8.Serializer: raw buffer shared by Uint16Array and DataView, view written first.
    var graph =
        (List<?>) node("ff0f41044208010203040506070856570204005e015e01563f0302005e02240004");
    var view = (V8.View) graph.getFirst();
    assertFalse(view.node());
    assertEquals(V8.ViewKind.UINT16, view.kind());
    assertEquals(2, view.byteOffset());
    assertEquals(4, view.byteLength());
    assertSame(view.buffer(), graph.get(1));
    assertSame(view.buffer(), ((V8.View) graph.get(2)).buffer());
    assertSame(view, graph.get(3));

    // Node DefaultSerializer embeds just the bytes in each view.
    var node = (List<?>) node("ff0f41035c0a0201025c0404030405065c09020405240003");
    assertEquals(V8.ViewKind.BUFFER, ((V8.View) node.getFirst()).kind());
    assertArrayEquals(hex("03040506"), ((V8.View) node.get(1)).buffer());
    assertEquals(V8.ViewKind.DATA_VIEW, ((V8.View) node.get(2)).kind());
    byte[] wire = hex("ff0f4203010203");
    var copy = (byte[]) V8.decode(wire);
    Arrays.fill(wire, (byte) 0);
    assertArrayEquals(hex("010203"), copy);
    assertArrayEquals(
        hex("ff0f5c0a0102"), V8.encode(new V8.View(V8.ViewKind.BUFFER, copy, 1, 1, true)));
  }

  @Test
  void wrappers() {
    var values =
        (List<?>)
            node(
                "ff0f410744000000000000f0bf52220361626303730063043cd810df5e03796e"
                    + "00000000000045407a110100000000000000240007");
    assertEquals(
        List.of(
            new V8.Date(-1),
            new V8.RegExp("abc", 3),
            new V8.Box("🌐"),
            new V8.Box("🌐"),
            new V8.Box(true),
            new V8.Box(42.0),
            new V8.Box(BigInteger.ONE.negate())),
        values);
    assertSame(values.get(2), values.get(3));
  }

  @Test
  void malformed() {
    var names = new IdentityHashMap<String, Object>();
    names.put(new String("x"), 1);
    names.put(new String("x"), 2);
    assertThrows(ContractViolation.class, () -> V8.encode(names));
    for (String text :
        List.of(
            "",
            "ff1030",
            "ff0d30",
            "ff0f",
            "ff0f30ff",
            "ff0f2d",
            "ff0f5a01",
            "ff0f5e00",
            "ff0f55ffffffff10",
            "ff0f4100240001",
            "ff0f41ffffffff0f",
            "ff0f6101490254400101",
            "ff0f6f7b01",
            "ff0f6f54547b01", // boolean property key
            "ff0f6f490054220130467b02",
            "ff0f2749004e00000000000000802c02",
            "ff0f275e005e002c02",
            "ff0f220361",
            "ff0f6301ff",
            "ff0f5301ff",
            "ff0f5a02ff",
            "ff0f5c040101",
            "ff0f5c0f00",
            "ff0f42005657000200",
            "ff0f42005657000001",
            "ff0f42005657ffffffff0f0000")) {
      assertThrows(ContractViolation.class, () -> V8.decode(hex(text)), text);
    }
    byte[] wire = V8.encode(Map.of("a", List.of(1, new byte[] {3}, 2.5, "α", BigInteger.ONE)));
    for (int i = 0; i < wire.length; i++) {
      byte[] cut = Arrays.copyOf(wire, i);
      assertThrows(ContractViolation.class, () -> V8.decode(cut));
    }
    for (Object value :
        List.of(
            new Object(),
            Long.MAX_VALUE,
            Map.of(1, 2),
            new V8.Box(DataNull.INSTANCE),
            new V8.RegExp("a", 0x110), // u and v together
            new V8.JsSet(List.of("k", new String("k"))),
            V8.Special.HOLE,
            new V8.JsSet(List.of(0, -0.0)),
            new V8.SparseArray(1, Map.of("1", true)))) {
      assertThrows(ContractViolation.class, () -> V8.encode(value));
    }
  }

  @Test
  void budgets() {
    var graph = List.of(Map.of("a", "b"));
    byte[] wire = V8.encode(graph);
    int n = wire.length;
    var exact = new V8.Budget(n, 4, 2);
    assertEquals(graph, V8.decode(V8.encode(graph, exact), exact));
    for (var budget :
        List.of(new V8.Budget(n - 1, 4, 2), new V8.Budget(n, 3, 2), new V8.Budget(n, 4, 1))) {
      assertThrows(ContractViolation.class, () -> V8.decode(wire, budget));
      assertThrows(ContractViolation.class, () -> V8.encode(graph, budget));
    }
    assertThrows(IllegalArgumentException.class, () -> new V8.Budget(n, 1, 129));
  }
}
