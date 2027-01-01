package dev.elide.truffledata.jvm;

import static dev.elide.truffledata.jvm.JvmSerialization.*;
import static org.junit.jupiter.api.Assertions.*;

import dev.elide.truffledata.ContractViolation;
import dev.elide.truffledata.DataGraph;
import dev.elide.truffledata.DataNull;
import java.io.*;
import java.util.*;
import org.junit.jupiter.api.Test;

class JvmSerializationTest {
  private static byte[] jdkWrite(Object value) throws IOException {
    var bytes = new ByteArrayOutputStream();
    try (var output = new ObjectOutputStream(bytes)) {
      output.writeObject(value);
    }
    return bytes.toByteArray();
  }

  // Only read trusted, locally created fixtures with the JDK.
  private static Object jdkRead(byte[] bytes) throws Exception {
    try (var input = new ObjectInputStream(new ByteArrayInputStream(bytes))) {
      return input.readObject();
    }
  }

  private static Object roundTrip(Object value) throws IOException {
    byte[] bytes = jdkWrite(value);
    Object decoded = decode(bytes);
    assertArrayEquals(bytes, encode(decoded));
    return decoded;
  }

  private enum Color {
    BLUE,
    RED
  }

  private static class Base implements Serializable {
    private static final long serialVersionUID = 13L;
    final int id = 42;
  }

  private static final class Node extends Base {
    private static final long serialVersionUID = -4L;
    long id = 0x1357abcdefL;
    Node next;
    String title;
    String other;
  }

  @Test
  void seededGraphsAgreeWithJdkStreams() throws Exception {
    var random = new Random(0x266_acedL);
    var array = (ArrayValue) decode(jdkWrite(new Node[] {new Node()}));
    var nodeType = ((Instance) array.elements().getFirst()).descriptor();
    var plan = Plan.compile(List.of(array.descriptor(), nodeType), Budget.DEFAULT);
    for (int trial = 0; trial < 512; trial++) {
      String label = "trial " + trial;
      var nodes = new Node[random.nextInt(1, 17)];
      Arrays.setAll(nodes, i -> new Node());
      int[] edges = random.ints(nodes.length, 0, nodes.length).toArray();
      for (int i = 0; i < nodes.length; i++) {
        Node node = nodes[i];
        node.id = random.nextLong();
        node.next = nodes[edges[i]];
        char[] chars = new char[random.nextInt(1, 65)];
        for (int j = 0; j < chars.length; j++) chars[j] = (char) random.nextInt(65536);
        node.title = new String(chars);
        node.other = random.nextBoolean() ? node.title : new String(chars);
      }
      var payload = new byte[random.nextInt(257)];
      random.nextBytes(payload);
      Object[] root = {
        nodes, edges, payload, nodes[random.nextInt(nodes.length)], Color.BLUE, null
      };
      root[5] = root;
      byte[] wire = jdkWrite(root);
      var decoded = (ArrayValue) decode(wire);
      var values = ((ArrayValue) decoded.elements().getFirst()).elements();
      assertSame(decoded, decoded.elements().getLast(), label);
      for (int i = 0; i < nodes.length; i++) {
        var fields = ((Instance) values.get(i)).fields().get(Node.class.getName());
        assertEquals(nodes[i].id, fields.get("id"), label);
        assertEquals(nodes[i].title, fields.get("title"), label);
        assertEquals(
            nodes[i].title == nodes[i].other, fields.get("title") == fields.get("other"), label);
        assertSame(values.get(edges[i]), fields.get("next"), label);
      }
      byte[] output = encode(decoded);
      assertArrayEquals(wire, output, label);
      assertArrayEquals(wire, plan.encode(plan.decode(wire)), label);
      assertArrayEquals(wire, plan.encode(decoded), label);
      assertArrayEquals(wire, jdkWrite(jdkRead(output)), label);
    }
  }

  @Test
  void inheritanceAndGraphIdentity() throws Exception {
    var node = new Node();
    node.next = node;
    node.title = node.other = "shared";
    var root =
        new Object[] {
          node, node, new Node(), null, Color.BLUE, Color.RED, Color.BLUE, Node.class, int.class
        };
    var array = (ArrayValue) roundTrip(root);
    var values = array.elements();
    Instance first = (Instance) values.getFirst();
    assertSame(first, values.get(1));
    assertSame(first.descriptor(), ((Instance) values.get(2)).descriptor());
    assertEquals("shared", first.fields().get(Node.class.getName()).get("title"));
    var slot = first.fields().get(Node.class.getName());
    assertSame(first, slot.get("next"));
    assertSame(slot.get("title"), slot.get("other"));
    assertEquals(node.id, slot.get("id"));
    assertEquals(42, first.fields().get(Base.class.getName()).get("id"));
    assertSame(DataNull.INSTANCE, values.get(3));
    assertEquals("BLUE", ((EnumValue) values.get(4)).name());
    assertSame(values.get(4), values.get(6));
    assertSame(first.descriptor(), ((JvmSerialization.ClassValue) values.get(7)).descriptor());
    assertEquals("int", ((JvmSerialization.ClassValue) values.get(8)).descriptor().name());
    slot.put("title", "edited");
    Object[] copy = (Object[]) jdkRead(encode(array));
    Node restored = (Node) copy[0];
    assertSame(restored, restored.next);
    assertSame(restored, copy[1]);
    assertEquals("edited", restored.title);
    assertEquals("shared", restored.other);
    assertEquals(Color.RED, copy[5]);
  }

  @Test
  void buildAnInertGraphForTheJdk() throws Exception {
    Descriptor base =
        new Descriptor(
            Base.class.getName(), 13, Kind.SERIALIZABLE, List.of(new Field("id", "I")), null);
    Descriptor type =
        new Descriptor(
            Node.class.getName(),
            -4,
            Kind.SERIALIZABLE,
            List.of(
                new Field("id", "J"),
                    new Field("next", "L" + Node.class.getName().replace('.', '/') + ";"),
                new Field("other", "Ljava/lang/String;"), new Field("title", "Ljava/lang/String;")),
            base);
    var value = new Instance(type);
    value.fields().get(base.name()).put("id", 42);
    Map<String, Object> fields = value.fields().get(type.name());
    fields.put("id", Long.MIN_VALUE);
    fields.put("next", value);
    fields.put("other", DataNull.INSTANCE);
    fields.put("title", "hello");
    Node restored = (Node) jdkRead(encode(value));
    assertSame(restored, restored.next);
    assertEquals(Long.MIN_VALUE, restored.id);
    assertEquals("hello", restored.title);
    assertNull(restored.other);

    fields.put("id", 42);
    assertThrows(ContractViolation.class, () -> encode(value));
    fields.remove("id");
    assertThrows(ContractViolation.class, () -> encode(value));
  }

  @Test
  void arrayCyclesAndPrimitives() throws Exception {
    var root =
        new Object[] {
          new boolean[] {true, false},
          new byte[] {1, -1},
          new char[] {'x', '\ud800'},
          new short[] {Short.MIN_VALUE},
          new int[] {42},
          new long[][] {{Long.MIN_VALUE}, null},
          new float[] {Float.NaN},
          new double[] {-0.0, Double.POSITIVE_INFINITY},
          null
        };
    root[8] = root;
    var array = (ArrayValue) roundTrip(root);
    assertSame(array, array.elements().get(8));
    assertEquals(List.of(true, false), ((ArrayValue) array.elements().get(0)).elements());
    Object[] restored = (Object[]) jdkRead(encode(array));
    assertSame(restored, restored[8]);
    assertArrayEquals(Arrays.copyOf(root, 8), Arrays.copyOf(restored, 8));
  }

  @Test
  void byteArraysAreOwnedMutableSignedAndBounded() throws Exception {
    byte[] bytes = {-128, -1, 0, 127};
    byte[] wire = jdkWrite(bytes);
    var exact = new Budget(wire.length, 3 + bytes.length, 2);
    byte[] input = wire.clone();
    var array = (ArrayValue) decode(input, exact);
    input[input.length - 1] = 0;
    var values = array.elements();
    assertEquals(List.of((byte) -128, (byte) -1, (byte) 0, (byte) 127), values);
    var snapshot = (DataGraph.Node) DataGraph.snapshot(array, 7).root();
    assertThrows(ContractViolation.class, () -> DataGraph.snapshot(array, 6));
    assertArrayEquals(wire, encode(array, exact));
    byte[] output = encode(array);
    output[output.length - 1] = 0;
    assertArrayEquals(wire, encode(array));
    for (var limit : List.of(new Budget(wire.length - 1, 7, 2), new Budget(wire.length, 6, 2))) {
      assertThrows(ContractViolation.class, () -> decode(wire, limit));
      assertThrows(ContractViolation.class, () -> encode(array, limit));
    }

    assertEquals((byte) -128, values.set(0, (byte) 42));
    assertEquals((byte) -128, snapshot.element(0));
    values.add(1, (byte) 8);
    assertEquals((byte) -1, values.remove(2));
    values.subList(2, 4).clear();
    assertArrayEquals(jdkWrite(new byte[] {42, 8}), encode(array));
    assertThrows(IndexOutOfBoundsException.class, () -> values.get(2));
    assertThrows(IndexOutOfBoundsException.class, () -> values.set(2, (byte) 7));

    var built = new ArrayValue(array.descriptor());
    built.elements().addAll(values);
    assertArrayEquals(encode(array), encode(built));
    values.set(1, 8);
    assertThrows(ContractViolation.class, () -> encode(array));
    assertEquals(8, values.set(1, (byte) 8));
    values.add(null);
    assertThrows(ContractViolation.class, () -> encode(array));
    assertNull(values.removeLast());
    assertArrayEquals(encode(built), encode(array));
    values.clear();
    assertArrayEquals(jdkWrite(new byte[0]), encode(array));
    var root = (ArrayValue) roundTrip(new byte[][] {bytes, bytes});
    assertSame(root.elements().getFirst(), root.elements().getLast());
    // The primitive payload must leave no items for the final reference under this budget.
    var beforeAlias = new Budget(256, 10, 3);
    var nested = encode(root);
    assertThrows(ContractViolation.class, () -> decode(nested, beforeAlias));
    assertThrows(ContractViolation.class, () -> encode(root, beforeAlias));
  }

  @Test
  void byteRootMatchesGeneralTraversal() throws IOException {
    for (int count : new int[] {0, 1, 127, 128, 4096}) {
      var payload = new byte[count];
      for (int i = 0; i < count; i++) payload[i] = (byte) i;
      var wire = jdkWrite(payload);
      // The codec preserves arbitrary UIDs without consulting a local class.
      wire[10] ^= 0x5a;
      var exact = new Budget(wire.length, count + 3, 2);
      var logs = new ArrayList<Descriptor>();
      var general =
          (ArrayValue)
              decode(
                  wire,
                  exact,
                  new Embedder() {
                    @Override
                    public void resolveClass(Descriptor type) {
                      logs.add(type);
                    }
                  });
      var fast = (ArrayValue) decode(wire, exact);
      assertEquals(List.of(fast.descriptor()), logs);
      assertEquals(general.elements(), fast.elements());
      assertArrayEquals(wire, encode(fast, exact));
      if (count > 0) {
        wire[wire.length - 1] ^= 1;
        assertEquals(payload[count - 1], fast.elements().getLast());
        wire[wire.length - 1] ^= 1;
      }
      for (var budget :
          List.of(
              new Budget(wire.length - 1, count + 3, 2),
              new Budget(wire.length, count + 2, 2),
              new Budget(wire.length, count + 3, 1))) {
        assertThrows(ContractViolation.class, () -> decode(wire, budget));
        assertThrows(ContractViolation.class, () -> encode(fast, budget));
      }
      assertThrows(ContractViolation.class, () -> decode(Arrays.copyOf(wire, wire.length + 1)));
    }
  }

  private static final class Flat implements Serializable {
    private static final long serialVersionUID = 1L;
    int number = 42;
    String title = "before";
    Flat self = this;
  }

  private static final class Row implements Serializable {
    private static final long serialVersionUID = 1L;
    boolean active;
    int id;
    String name;
    Row next;
  }

  @Test
  void sessionsOwnResultsAndReleaseTraversalState() throws Exception {
    var item = new Row();
    item.name = "first";
    item.next = item;
    var batch = new Row[] {item, new Row()};
    var wire = jdkWrite(batch);
    var sample = (ArrayValue) decode(wire);
    var type = ((Instance) sample.elements().getFirst()).descriptor();
    var hints = List.of(sample.descriptor(), type);
    var session = Plan.compile(hints, Budget.DEFAULT).newSession();
    var graph = (ArrayValue) session.decode(wire);
    byte[] copy = session.encode(graph);
    assertArrayEquals(wire, copy);
    Arrays.fill(copy, (byte) 0);
    assertArrayEquals(wire, session.encode(graph));
    assertThrows(
        ContractViolation.class, () -> session.decode(Arrays.copyOf(wire, wire.length - 1)));
    assertArrayEquals(wire, session.encode(session.decode(wire)));
    // Edits can grow or shrink a decoded array without going through a field map.
    var sibling = (ArrayValue) session.decode(wire);
    graph.elements().add(sibling.elements().getFirst());
    assertArrayEquals(encode(graph), session.encode(graph));
    graph.elements().subList(1, 3).clear();
    assertArrayEquals(encode(graph), session.encode(graph));
    var first = (Instance) graph.elements().getFirst();
    assertSame(first, first.fields().get(type.name()).get("next"));
    first.fields().get(type.name()).put("name", "changed");
    assertArrayEquals(encode(graph), session.encode(graph));
    assertArrayEquals(wire, session.encode(sibling));
    var limited = Plan.compile(hints, new Budget(wire.length - 1, 100, 3)).newSession();
    assertThrows(ContractViolation.class, () -> limited.encode(sibling));
    assertThrows(ContractViolation.class, () -> limited.decode(wire));
    try (var executor = java.util.concurrent.Executors.newSingleThreadExecutor()) {
      executor
          .submit(() -> {
            assertThrows(IllegalStateException.class, () -> session.encode(graph));
            assertThrows(IllegalStateException.class, () -> session.decode(wire));
          })
          .get();
    }
  }

  @Test
  void sessionStringsCrossScratchAndStreamLengthBoundaries() throws Exception {
    var session = Plan.compile(List.of(), Budget.DEFAULT).newSession();
    for (int count : new int[] {0, 1, 63, 64, 511, 512, 513, 1023, 1024, 1025, 65535, 65536}) {
      for (String unit : List.of("a", "\0", "\u00ff", "\ud800")) {
        String text = unit.repeat(count);
        byte[] wire = jdkWrite(text);
        assertArrayEquals(wire, session.encode(text));
        assertEquals(text, session.decode(wire));
      }
    }
    byte[] malformed = jdkWrite("München");
    malformed[9] = 1;
    assertThrows(ContractViolation.class, () -> session.decode(malformed));
    assertEquals("東京", session.decode(session.encode("東京")));
  }

  @Test
  void plannedRowsPreservePriorHandlesAndExactLimits() throws Exception {
    var first = new Row();
    first.active = true;
    first.id = Integer.MIN_VALUE;
    first.name = "shared";
    first.next = first;
    var second = new Row();
    second.name = first.name;
    second.next = first;
    var rows = new Row[] {first, second, first, null};
    byte[] wire = jdkWrite(rows);
    var ordinary = (ArrayValue) decode(wire);
    var type = ((Instance) ordinary.elements().getFirst()).descriptor();
    var hints = List.of(ordinary.descriptor(), type);
    var defaults = Plan.compile(hints, Budget.DEFAULT);
    for (Object value :
        List.of(
            new Row(),
            first,
            new Row[0],
            new Row[] {first},
            new Row[] {first, second},
            new Row[] {null, first, second})) {
      byte[] single = jdkWrite(value);
      assertArrayEquals(single, defaults.encode(defaults.decode(single)));
      assertArrayEquals(single, encode(defaults.decode(single)));
    }
    // Array and descriptor (3), first row (14), second row (7), alias and null (2).
    var plan = Plan.compile(hints, new Budget(wire.length, 26, 3));
    assertArrayEquals(wire, plan.encode(ordinary));
    var graph = (ArrayValue) plan.decode(wire);
    assertArrayEquals(wire, plan.encode(graph));
    assertArrayEquals(wire, encode(graph));
    var elements = graph.elements();
    var a = (Instance) elements.getFirst();
    var b = (Instance) elements.get(1);
    assertSame(a, elements.get(2));
    assertSame(DataNull.INSTANCE, elements.getLast());
    var left = a.fields().get(type.name());
    var right = b.fields().get(type.name());
    assertSame(a, left.get("next"));
    assertSame(a, right.get("next"));
    assertSame(left.get("name"), right.get("name"));
    assertEquals(Integer.MIN_VALUE, left.get("id"));
    assertEquals(false, right.get("active"));
    assertEquals(0, right.get("id"));
    right.put("id", 99);
    second.id = 99;
    assertArrayEquals(jdkWrite(rows), plan.encode(graph));
    var restored = (Row[]) jdkRead(plan.encode(graph));
    assertEquals(99, restored[1].id);
    assertSame(restored[0], restored[1].next);
    assertSame(restored[0], restored[2]);
    for (var budget :
        List.of(
            new Budget(wire.length - 1, 26, 3),
            new Budget(wire.length, 25, 3),
            new Budget(wire.length, 26, 2))) {
      var limited = Plan.compile(hints, budget);
      assertThrows(ContractViolation.class, () -> limited.decode(wire));
      assertThrows(ContractViolation.class, () -> limited.encode(ordinary));
    }
    right.put("id", 99L);
    assertThrows(ContractViolation.class, () -> plan.encode(graph));
  }

  @Test
  void plannedRowBatchesAgreeAcrossHandleAndBudgetBoundaries() throws Exception {
    var rows = new Row[64];
    Arrays.setAll(rows, i -> new Row());
    for (int i = 0; i < rows.length; i++) {
      rows[i].active = (i & 1) != 0;
      rows[i].id = 1000 + i;
      rows[i].name =
          switch (i % 4) {
            case 0 -> new String("same");
            case 1 -> null;
            case 2 -> rows[i - 2].name;
            default -> "r" + i;
          };
      rows[i].next = rows[i / 2];
    }
    var sample = (ArrayValue) decode(jdkWrite(rows));
    var type = ((Instance) sample.elements().getFirst()).descriptor();
    var hints = List.of(sample.descriptor(), type);
    // Each row has two reference slots and at most three new handles.
    for (int count : new int[] {1, 2, 32, 42, 43, 64}) {
      byte[] wire = jdkWrite(Arrays.copyOf(rows, count));
      int items = 10 + 7 * count;
      var plan = Plan.compile(hints, new Budget(wire.length, items, 3));
      var graph = (ArrayValue) plan.decode(wire);
      assertArrayEquals(wire, plan.encode(graph));
      assertArrayEquals(wire, encode(graph));
      for (var budget :
          List.of(
              new Budget(wire.length - 1, items, 3),
              new Budget(wire.length, items - 1, 3),
              new Budget(wire.length, items, 2))) {
        var limited = Plan.compile(hints, budget);
        assertThrows(ContractViolation.class, () -> limited.decode(wire));
        assertThrows(ContractViolation.class, () -> limited.encode(graph));
      }
      var first = (Instance) graph.elements().getFirst();
      first.fields().get(type.name()).put("id", -99);
      assertEquals(-99, ((Row[]) jdkRead(plan.encode(graph)))[0].id);
    }
  }

  private static final class MixedRow implements Serializable {
    private static final long serialVersionUID = 1L;
    byte code = Byte.MIN_VALUE;
    short delta = Short.MIN_VALUE;
    long count = Long.MAX_VALUE;
    char letter = '\ud800';
    float ratio = -0.0f;
    double amount = Double.NEGATIVE_INFINITY;
    String left;
    String right;
  }

  @Test
  void plannedRowsSupportMultipleLayoutsAndStringForms() throws Exception {
    var mixed = new MixedRow();
    var row = new Row();
    var type = ((Instance) decode(jdkWrite(mixed))).descriptor();
    var plain = ((Instance) decode(jdkWrite(row))).descriptor();
    var array = ((ArrayValue) decode(jdkWrite(new Object[0]))).descriptor();
    var plan = Plan.compile(List.of(array, plain, type), Budget.DEFAULT);
    for (String name : List.of("", "A\0\ud800", "a".repeat(65534) + "\0")) {
      mixed.left = row.name = name;
      mixed.right = new String(name);
      byte[] wire = jdkWrite(mixed);
      var graph = (Instance) plan.decode(wire);
      assertArrayEquals(wire, plan.encode(graph));
      assertArrayEquals(wire, encode(graph));
      var slot = graph.fields().get(type.name());
      assertEquals(((Instance) decode(wire)).fields(), graph.fields());
      assertNotSame(slot.get("left"), slot.get("right"));
      byte[] batch = jdkWrite(new Object[] {row, mixed, mixed, row});
      var root = plan.decode(batch);
      assertArrayEquals(batch, plan.encode(root));
      var copy = (Object[]) jdkRead(plan.encode(root));
      assertSame(copy[0], copy[3]);
      assertSame(copy[1], copy[2]);
      assertSame(((Row) copy[0]).name, ((MixedRow) copy[1]).left);
      assertEquals(name, ((MixedRow) copy[1]).right);
    }
  }

  @Test
  void plannedJdkGraphsAreEditableAndIndependent() throws Exception {
    var value = new Flat();
    var row = new Flat[] {value, value, new Flat()};
    byte[] wire = jdkWrite(new Flat[][] {row, row});
    var descriptors = new ArrayList<Descriptor>();
    decode(
        wire,
        new Embedder() {
          @Override
          public void resolveClass(Descriptor d) {
            descriptors.add(d);
          }
        });
    var plan = Plan.compile(descriptors, Budget.DEFAULT);
    descriptors.clear();
    var graph = (ArrayValue) plan.decode(wire);
    assertArrayEquals(wire, plan.encode(graph));
    assertSame(graph.elements().getFirst(), graph.elements().getLast());
    var items = ((ArrayValue) graph.elements().getFirst()).elements();
    var first = (Instance) items.getFirst();
    assertSame(first, items.get(1));
    assertSame(first.descriptor(), ((Instance) items.getLast()).descriptor());
    var slot = first.fields().get(Flat.class.getName());
    assertSame(first, slot.get("self"));
    slot.put("title", "changed");
    var fresh = (ArrayValue) plan.decode(wire);
    assertNotSame(graph, fresh);
    assertArrayEquals(wire, plan.encode(fresh));
    var restored = (Flat[][]) jdkRead(plan.encode(graph));
    assertSame(restored[0], restored[1]);
    assertSame(restored[0][0], restored[0][1]);
    assertSame(restored[0][0], restored[0][0].self);
    assertEquals("changed", restored[0][0].title);
    slot.remove("number");
    assertThrows(ContractViolation.class, () -> plan.encode(graph));
    assertArrayEquals(wire, plan.encode(fresh));
  }

  private static Instance signatures(boolean shared) {
    String a = new String("Ljava/lang/String;");
    String b = shared ? a : new String(a);
    var fields =
        List.of(
            new Field("a", a), new Field("b", b), new Field("c", new String("Ljava/lang/Object;")));
    var value = new Instance(new Descriptor("example.Row", 1, Kind.SERIALIZABLE, fields, null));
    var slot = value.fields().get("example.Row");
    slot.put("a", a);
    slot.put("b", b);
    slot.put("c", new String(a));
    return value;
  }

  @Test
  void plannedDescriptorsKeepDistinctWireHandlesAndSignatureAliases() throws IOException {
    checkPlannedAliases(true);
    checkPlannedAliases(false);
  }

  private static void checkPlannedAliases(boolean shared) throws IOException {
    var one = signatures(shared);
    var hint = one.descriptor();
    var array = (ArrayValue) decode(jdkWrite(new Object[0]));
    var plan = Plan.compile(List.of(array.descriptor(), hint), Budget.DEFAULT);
    var two = signatures(shared);
    var three = signatures(!shared);
    assertEquals(hint, three.descriptor()); // Record equality alone loses signature identity.
    for (var root : List.of(one, three)) {
      byte[] standalone = encode(root);
      assertArrayEquals(standalone, plan.encode(root));
      assertArrayEquals(standalone, encode(plan.decode(standalone)));
    }
    array.elements().addAll(List.of(one, two, one, three));
    byte[] wire = encode(array);
    assertArrayEquals(wire, plan.encode(array));
    var copy = (ArrayValue) plan.decode(wire);
    assertArrayEquals(wire, plan.encode(copy));
    assertArrayEquals(wire, encode(copy));
    var values = copy.elements();
    assertSame(values.get(0), values.get(2));
    var first = ((Instance) values.get(0)).descriptor();
    var second = ((Instance) values.get(1)).descriptor();
    assertNotSame(first, second);
    assertNotSame(first.fields().getFirst().signature(), second.fields().getFirst().signature());
    for (int i : new int[] {0, 1, 3}) {
      var item = (Instance) values.get(i);
      var fields = item.descriptor().fields();
      var slot = item.fields().get("example.Row");
      assertSame(fields.get(0).signature(), slot.get("a"));
      assertSame(fields.get(1).signature(), slot.get("b"));
      assertEquals(i == 3 ? !shared : shared, slot.get("a") == slot.get("b"));
      assertNotSame(slot.get("a"), slot.get("c"));
    }
    // An earlier value can already own the handle used by a planned signature.
    array.elements().addFirst(one.descriptor().fields().getFirst().signature());
    byte[] earlier = encode(array);
    assertArrayEquals(earlier, plan.encode(array));
    assertArrayEquals(earlier, plan.encode(plan.decode(earlier)));
  }

  @Test
  void indexedPlanHandlesRepeatedDefinitionsAndOrdinalCollisions() throws IOException {
    var array = (ArrayValue) decode(jdkWrite(new Object[0]));
    var hints = new ArrayList<Descriptor>();
    hints.add(array.descriptor());
    for (int i = 1; i <= 64; i++) {
      hints.add(new Descriptor("example.Row" + i, 1, Kind.SERIALIZABLE, List.of(), null));
    }
    var plan = Plan.compile(hints, Budget.DEFAULT);
    for (int index : new int[] {9, 64}) {
      var type = hints.get(index);
      var other = new Descriptor(type.name(), 1, type.kind(), List.of(), null);
      var changed = new Descriptor(type.name(), 2, type.kind(), List.of(), null);
      var first = new Instance(type);
      array.elements().addAll(List.of(first, new Instance(other), first, new Instance(changed)));
    }
    byte[] wire = encode(array);
    assertArrayEquals(wire, plan.encode(array));
    var copy = (ArrayValue) plan.decode(wire);
    assertArrayEquals(wire, plan.encode(copy));
    assertArrayEquals(wire, encode(copy));
    for (int i : new int[] {0, 4}) {
      var values = copy.elements();
      var first = (Instance) values.get(i);
      assertSame(first, values.get(i + 2));
      assertNotSame(first.descriptor(), ((Instance) values.get(i + 1)).descriptor());
    }
    hints.add(hints.getLast());
    assertThrows(IllegalArgumentException.class, () -> Plan.compile(hints, Budget.DEFAULT));
  }

  @Test
  void plannedLayoutsAreHintsAndNeverRunHooks() throws IOException {
    byte[] wire = jdkWrite(new Inert());
    var type = ((Instance) decode(wire)).descriptor();
    var plan = Plan.compile(List.of(type), Budget.DEFAULT);
    var log = new ArrayList<String>();
    var observer =
        new Embedder() {
          @Override
          public void resolveClass(Descriptor d) {
            log.add(d.name());
          }

          @Override
          public void onDeserialize(Instance i) {
            assertSame(i, i.fields().get(type.name()).get("self"));
            log.add("instance");
          }
        };
    assertThrows(
        ContractViolation.class, () -> plan.decode(Arrays.copyOf(wire, wire.length + 1), observer));
    assertTrue(log.isEmpty());
    assertArrayEquals(wire, plan.encode(plan.decode(wire, observer)));
    assertEquals(List.of(type.name(), "instance"), log);
    assertArrayEquals(wire, plan.encode(plan.decode(wire)));
    assertEquals(2, log.size());
    for (var other :
        List.of(
            new Descriptor(type.name(), 2, type.kind(), type.fields(), null),
            new Descriptor(type.name(), 1, type.kind(), List.of(), null))) {
      var value = new Instance(other);
      if (!other.fields().isEmpty()) value.fields().get(other.name()).put("self", value);
      byte[] changed = encode(value);
      assertArrayEquals(changed, plan.encode(value));
      var decoded = (Instance) plan.decode(changed);
      assertEquals(other, decoded.descriptor());
      assertArrayEquals(changed, plan.encode(decoded));
    }
    for (Object value : new Object[] {null, "text", new byte[] {1, 2}, new Node(), Color.BLUE}) {
      byte[] unknown = jdkWrite(value);
      assertArrayEquals(unknown, plan.encode(plan.decode(unknown)));
    }
  }

  @Test
  void plannedMetadataConsumesTheSameBudgetAsRuntimeTraversal() throws IOException {
    byte[] wire = jdkWrite(new Flat());
    var value = (Instance) decode(wire);
    var hints = List.of(value.descriptor());
    // Root, descriptor, three fields, two signatures, null parent, slot and three values.
    var exact = new Budget(wire.length, 12, 2);
    var plan = Plan.compile(hints, exact);
    assertEquals(exact, plan.budget());
    assertArrayEquals(wire, plan.encode(plan.decode(wire)));
    for (var budget : List.of(new Budget(wire.length, 11, 2), new Budget(wire.length - 1, 12, 2))) {
      var limited = Plan.compile(hints, budget);
      assertThrows(ContractViolation.class, () -> limited.decode(wire));
      assertThrows(ContractViolation.class, () -> limited.encode(value));
    }
    var shallow = Plan.compile(hints, new Budget(4096, 100, 2));
    byte[] nested = jdkWrite(new Flat[] {new Flat()});
    var graph = decode(nested);
    assertThrows(ContractViolation.class, () -> shallow.decode(nested));
    assertThrows(ContractViolation.class, () -> shallow.encode(graph));
  }

  @Test
  void smallAndWideDescriptorsEnforceTheSameFieldRules() {
    for (int count : new int[] {8, 9, 64}) {
      var fields = new ArrayList<Field>();
      for (int i = 0; i < count; i++) fields.add(new Field("f" + (100 + i), "I"));
      var type = new Descriptor("example.Row", 1L, Kind.SERIALIZABLE, fields, null);
      var row = new Instance(type);
      var slot = row.fields().get(type.name());
      for (int i = 0; i < count; i++) slot.put(fields.get(i).name(), i);
      var decoded = (Instance) decode(encode(row));
      assertEquals(row.fields(), decoded.fields());

      fields.set(count - 1, new Field(fields.getFirst().name(), "J"));
      assertThrows(
          ContractViolation.class,
          () -> new Descriptor("example.Row", 1L, Kind.SERIALIZABLE, fields, null));
      fields.set(0, new Field("early", "Ljava/lang/String;"));
      assertThrows(
          ContractViolation.class,
          () -> new Descriptor("example.Row", 1L, Kind.SERIALIZABLE, fields, null));
    }
  }

  @Test
  void decodedSlotsRemainEditableAndPreserveReferences() throws Exception {
    byte[] wire = jdkWrite(new Flat());
    var value = (Instance) decode(wire);
    assertArrayEquals(wire, encode(value));
    assertThrows(ContractViolation.class, () -> encode(value, new Budget(wire.length, 1, 64)));
    var fields = value.fields().get(Flat.class.getName());
    assertSame(fields, value.fields().get(Flat.class.getName()));
    assertSame(value, fields.get("self"));
    assertArrayEquals(wire, encode(value));
    fields.put("title", "after");
    var edited = (Flat) jdkRead(encode(value));
    assertEquals("after", edited.title);
    assertSame(edited, edited.self);
    fields.remove("number");
    assertThrows(ContractViolation.class, () -> encode(value));
  }

  @Test
  void asciiWordBoundariesAndModifiedLengths() throws IOException {
    for (int i = 0; i < 17; i++) {
      for (char c : new char[] {0, 1, 127, 128, 2047, 2048, '\ud800'}) {
        String text = "a".repeat(i) + c + "b".repeat(16 - i);
        byte[] wire = jdkWrite(text);
        var budget = new Budget(wire.length, 1, 0);
        assertEquals(text, decode(wire, budget));
        assertArrayEquals(wire, encode(text, budget));
        var shortBudget = new Budget(wire.length - 1, 1, 0);
        assertThrows(ContractViolation.class, () -> encode(text, shortBudget));
        assertEquals(text, ((ArrayValue) roundTrip(new String[] {text})).elements().getFirst());
      }
    }
    for (int i : new int[] {65533, 65534}) {
      String text = "a".repeat(i) + "\0";
      assertEquals(text, roundTrip(text));
    }
  }

  @Test
  void modifiedUtfAndNull() throws Exception {
    assertArrayEquals(jdkWrite(null), encode(null));
    assertSame(DataNull.INSTANCE, roundTrip(null));
    for (String text :
        List.of(
            "",
            "\0\u007f\u0080\u07ff\u0800😀\ud800",
            "?".repeat(128),
            "a".repeat(64) + "\ud800",
            "a".repeat(65) + "\u00ff",
            "a".repeat(65535),
            "a".repeat(65536),
            new String(java.util.stream.IntStream.range(0, 65536).toArray(), 0, 65536),
            "😀".repeat(20000))) {
      assertEquals(text, roundTrip(text));
      assertEquals(text, jdkRead(encode(text)));
    }
    String a = new String(), b = new String();
    var values = ((ArrayValue) roundTrip(new String[] {a, b, a})).elements();
    assertNotSame(values.get(0), values.get(1));
    assertSame(values.get(0), values.get(2));
  }

  private static final class Inert implements Serializable {
    private static final long serialVersionUID = 1L;
    private final Inert self = this;

    private void readObject(ObjectInputStream stream) {
      throw new AssertionError("JDK readObject must never run");
    }

    private Object readResolve() {
      throw new AssertionError("JDK readResolve must never run");
    }
  }

  @Test
  void callbacksAreExplicitAndRunOnlyAfterValidation() throws IOException {
    var inert = new Inert();
    byte[] bytes = jdkWrite(new Inert[] {inert, inert});
    assertArrayEquals(bytes, encode(decode(bytes)));
    assertArrayEquals(bytes, encode(decode(bytes, new Embedder() {})));
    var log = new ArrayList<String>();
    var observer =
        new Embedder() {
          @Override
          public void resolveClass(Descriptor d) {
            log.add(d.name());
          }

          @Override
          public void onDeserialize(Instance instance) {
            assertSame(instance, instance.fields().get(Inert.class.getName()).get("self"));
            log.add("object");
          }
        };
    assertThrows(
        ContractViolation.class, () -> decode(Arrays.copyOf(bytes, bytes.length + 1), observer));
    for (int i = 0; i < bytes.length; i++) {
      byte[] prefix = Arrays.copyOf(bytes, i);
      assertThrows(ContractViolation.class, () -> decode(prefix, observer));
    }
    assertTrue(log.isEmpty());
    decode(bytes, observer);
    assertEquals(List.of(Inert[].class.getName(), Inert.class.getName(), "object"), log);
    assertThrows(ContractViolation.class, () -> encode(inert));

    var type = new Descriptor("does.not.exist.Example", 1L, Kind.SERIALIZABLE, List.of(), null);
    assertEquals(type, ((Instance) decode(encode(new Instance(type)))).descriptor());
  }

  @Test
  void malformedAndUnsupportedInputs() throws IOException {
    for (String suffix :
        List.of(
            "71007e0000", // dangling reference
            "74000100",
            "74000180",
            "740001c0",
            "740002c181",
            "740003e08080",
            "740004f0908080",
            "7cffffffffffffffff",
            "7c7fffffffffffffff",
            "7300",
            "7370",
            "737d",
            "737200014100000000000000000c00007870", // externalizable
            "7372000141000000000000000002000077007870", // class annotation
            "757200035b5b49000000000000000002000078700000000174000141", // string in int[][]
            "757200025b49000000000000000002000078707fffffff",
            "737200014100000000000000000200007871007e0000", // cyclic superclass
            "737200014100000000000000000200014c00016671007e0000", // signature references descriptor
            "757200025b5a000000000000000002000078700000000102", // invalid boolean
            "7070",
            "77",
            "79",
            "7b")) {
      byte[] bytes = HexFormat.of().parseHex("aced0005" + suffix);
      assertThrows(ContractViolation.class, () -> decode(bytes), suffix);
    }
    assertThrows(ContractViolation.class, () -> decode(new byte[5]));
    byte[] custom = jdkWrite(new ArrayList<>(List.of("x")));
    assertThrows(ContractViolation.class, () -> decode(custom));
    for (String type :
        List.of("[V", "Lfoo;;", "[Lbar/baz", "Ljava.lang.String;", "L/Foo;", "Lfoo//Bar;"))
      assertThrows(ContractViolation.class, () -> new Field("field", type));
    assertThrows(
        ContractViolation.class,
        () ->
            new Descriptor(
                "T",
                1,
                Kind.SERIALIZABLE,
                List.of(new Field("n", "I"), new Field("n", "I")),
                null));
  }

  @Test
  void descriptorsCannotStandInForValuesOrChangeKind() {
    var type = new Descriptor("A", 1, Kind.SERIALIZABLE, List.of(new Field("f", "LA;")), null);
    var node = new Instance(type);
    node.fields().get("A").put("f", node);
    byte[] wire = encode(node);
    // Handle 0 is the descriptor, handle 1 the field signature and handle 2 the instance.
    assertEquals(2, wire[wire.length - 1]);
    wire[wire.length - 1] = 0;
    assertThrows(ContractViolation.class, () -> decode(wire));
    node.fields().clear();
    assertThrows(ContractViolation.class, () -> encode(node));
    assertThrows(ContractViolation.class, () -> new ArrayValue(type));
    assertThrows(ContractViolation.class, () -> new EnumValue(type, "VALUE"));
    assertThrows(
        ContractViolation.class, () -> new Descriptor("[I", 1, Kind.SERIALIZABLE, List.of(), type));
    var duplicate = new Descriptor("A", 2, Kind.SERIALIZABLE, List.of(), type);
    assertThrows(ContractViolation.class, () -> new Instance(duplicate));
  }

  @Test
  void boundedOnBothPaths() throws IOException {
    assertThrows(IllegalArgumentException.class, () -> new Budget(100, 1, 129));
    assertThrows(ContractViolation.class, () -> encode("text", new Budget(6, 1, 0)));
    byte[] bytes = jdkWrite(new int[] {1, 2, 3});
    Object value = decode(bytes);
    for (Budget limit :
        List.of(
            new Budget(bytes.length - 1, 100, 10),
            new Budget(100, 5, 10),
            new Budget(100, 100, 1))) {
      assertThrows(ContractViolation.class, () -> decode(bytes, limit));
      assertThrows(ContractViolation.class, () -> encode(value, limit));
    }
    // A referenced signature is cheap on the wire. Bound repeated field validation too.
    String signature = "L" + "x".repeat(256) + ";";
    Descriptor type =
        new Descriptor(
            "A",
            1,
            Kind.SERIALIZABLE,
            List.of(new Field("x", signature), new Field("y", signature)),
            null);
    var literal = new JvmSerialization.ClassValue(type);
    byte[] compact = encode(literal);
    Budget metadata = new Budget(compact.length, 100, 5);
    assertThrows(ContractViolation.class, () -> decode(compact, metadata));
    assertThrows(ContractViolation.class, () -> encode(literal, metadata));

    Budget exact = new Budget(bytes.length, 6, 2);
    assertArrayEquals(bytes, encode(decode(bytes, exact), exact));
    Object deep = null;
    for (int i = 0; i < 70; i++) deep = new Object[] {deep};
    byte[] nested = jdkWrite(deep);
    assertThrows(ContractViolation.class, () -> decode(nested));
    Object graph = decode(nested, new Budget(4096, 1000, 100));
    assertThrows(ContractViolation.class, () -> encode(graph));
  }
}
