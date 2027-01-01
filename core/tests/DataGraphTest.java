package dev.elide.truffledata;

import static org.junit.jupiter.api.Assertions.*;

import java.util.*;
import org.junit.jupiter.api.Test;

class DataGraphTest {
  @Test
  void snapshotOwnsStorageAndDistinguishesEqualContainers() {
    byte[] bytes = {1, -1};
    var left = new ArrayList<Object>();
    var right = new ArrayList<Object>();
    var root = new LinkedHashMap<String, Object>();
    root.put("list", Arrays.asList(left, right, left, bytes, null));
    root.put("buffer", bytes);
    left.add(root);
    right.add(root);
    var graph = DataGraph.snapshot(root);
    bytes[0] = 9;
    left.clear();
    root.clear();
    var object = (DataGraph.Node) graph.root();
    assertEquals(5, graph.nodes().size());
    for (var node : graph.nodes()) assertSame(node, graph.nodes().get(node.id()));
    assertThrows(UnsupportedOperationException.class, () -> graph.nodes().clear());
    assertThrows(UnsupportedOperationException.class, () -> object.memberNames().clear());
    assertEquals(List.of("list", "buffer"), List.copyOf(object.memberNames()));
    assertNull(object.member("absent"));
    assertEquals(-1, object.length());
    assertNull(object.element(0));
    var list = (DataGraph.Node) object.member("list");
    assertSame(list.element(0), list.element(2));
    assertNotSame(list.element(0), list.element(1));
    assertSame(object, ((DataGraph.Node) list.element(0)).element(0));
    var buffer = (DataGraph.Node) list.element(3);
    assertSame(object.member("buffer"), buffer);
    assertEquals(1, buffer.element(0));
    assertEquals(255, buffer.element(1));
    assertSame(DataNull.INSTANCE, list.element(4));
    assertSame(DataNull.INSTANCE, DataGraph.snapshot(null).root());
  }

  @Test
  void adapterDescribesEachContainerOnceAndCannotChangeASnapshot() {
    class Custom implements DataGraph.Source {
      DataGraph.Sink retained;
      int calls;

      public void describe(DataGraph.Sink sink) {
        retained = sink;
        calls++;
        sink.sparse(Long.MAX_VALUE);
        sink.member("0", this);
        sink.members(Map.of("title", "graph", "10", Missing.INSTANCE));
      }
    }
    Custom source = new Custom();
    var node = (DataGraph.Node) DataGraph.snapshot(source, 4).root();
    assertEquals(1, source.calls);
    assertTrue(node.isSparse());
    assertNull(node.denseElement(0));
    assertSame(node, node.element(0));
    assertSame(Missing.INSTANCE, node.element(10));
    assertNull(node.element(11));
    assertNull(node.element(Long.MAX_VALUE));
    assertEquals("graph", node.member("title"));
    assertThrows(IllegalStateException.class, () -> source.retained.member("late", 1));
    assertThrows(IllegalStateException.class, () -> source.retained.sparse(1));
    assertThrows(IllegalStateException.class, () -> source.retained.elements(List.of()));
    assertNull(node.member("late"));
  }

  @Test
  void validatesShapesAndCountsHolesAndBackReferences() {
    var source = new ArrayList<>();
    source.add(DataGraph.Hole.INSTANCE);
    source.add(source);
    var node = (DataGraph.Node) DataGraph.snapshot(source, 3).root();
    assertNull(node.element(0));
    assertSame(node, node.element(1));
    assertThrows(ContractViolation.class, () -> DataGraph.snapshot(source, 2));
    assertThrows(ContractViolation.class, () -> DataGraph.snapshot(Map.of("self", source), 1));
    assertThrows(IllegalArgumentException.class, () -> DataGraph.snapshot(source, 0));
    assertThrows(ContractViolation.class, () -> DataGraph.snapshot(DataGraph.Hole.INSTANCE));
    var duplicates = new IdentityHashMap<String, Object>();
    duplicates.put(new String("x"), 1);
    duplicates.put(new String("x"), 2);
    assertThrows(ContractViolation.class, () -> DataGraph.snapshot(duplicates));
    DataGraph.Source mixed =
        sink -> {
          sink.elements(List.of());
          sink.sparse(1);
        };
    assertThrows(ContractViolation.class, () -> DataGraph.snapshot(mixed));
  }

  @Test
  void deepTraversalUsesAWorkQueue() {
    Object value = "leaf";
    for (int i = 0; i < 20000; i++) value = List.of(value);
    var graph = DataGraph.snapshot(value);
    assertEquals(20000, graph.nodes().size());
    assertEquals("leaf", graph.nodes().getLast().element(0));
  }
}
