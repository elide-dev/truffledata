package dev.elide.truffledata.truffle;

import static dev.elide.truffledata.truffle.TruffleGraph.guest;
import static org.junit.jupiter.api.Assertions.*;

import com.oracle.truffle.api.interop.*;
import dev.elide.truffledata.DataGraph;
import dev.elide.truffledata.DataNull;
import dev.elide.truffledata.jvm.JvmSerialization;
import dev.elide.truffledata.v8.V8;
import java.io.ByteArrayOutputStream;
import java.io.ObjectOutputStream;
import java.io.Serializable;
import java.math.BigInteger;
import java.util.*;
import org.junit.jupiter.api.Test;

class GraphTest {
  private final InteropLibrary lib = InteropLibrary.getUncached();

  @Test
  void existingSnapshotsUseTheStandardBridge() throws Exception {
    var source = new LinkedHashMap<String, Object>();
    source.put("self", source);
    var graph = DataGraph.snapshot(source);
    source.clear();
    Object root = TruffleData.guest(graph);
    assertSame(graph.root(), TruffleData.unwrap(root));
    assertSame(root, lib.readMember(root, "self"));
    assertEquals("text", guest(DataGraph.snapshot("text")));
    assertTrue(lib.isNull(guest(null)));
  }

  @Test
  void cyclicGraphHasStableIdentityAndNoHostObjects() throws Exception {
    var source = new LinkedHashMap<String, Object>();
    source.put("self", source);
    source.put("other", new LinkedHashMap<>());
    Object graph = guest(V8.decode(V8.encode(source)));
    assertTrue(lib.hasMembers(graph));
    assertFalse(lib.hasArrayElements(graph));
    assertTrue(lib.isMemberReadable(graph, "self"));
    assertFalse(lib.isMemberWritable(graph, "self"));
    assertFalse(lib.isMemberReadable(graph, "missing"));
    assertThrows(UnknownIdentifierException.class, () -> lib.readMember(graph, "missing"));
    assertThrows(UnsupportedMessageException.class, () -> lib.getArraySize(graph));
    assertThrows(UnsupportedMessageException.class, () -> lib.readArrayElement(graph, 0));
    assertEquals("self", lib.readArrayElement(lib.getMembers(graph), 0));
    Object self = lib.readMember(graph, "self");
    assertSame(graph, self);
    assertTrue(lib.isIdentical(graph, self, lib));
    assertEquals(lib.identityHashCode(graph), lib.identityHashCode(self));
    assertFalse(lib.isIdentical(graph, lib.readMember(graph, "other"), lib));
    assertFalse(lib.isIdentical(graph, 42L, lib));
    assertThrows(IllegalArgumentException.class, () -> guest(new Object()));
    assertThrows(IllegalArgumentException.class, () -> guest(Map.of(1L, "no")));
  }

  @Test
  void holesUndefinedAndNullRemainDistinct() throws Exception {
    var source = new V8.DenseArray();
    source.add(V8.Special.HOLE);
    source.add(V8.Special.UNDEFINED);
    source.add(DataNull.INSTANCE);
    source.properties().put("x", source);
    Object dense = guest(V8.decode(V8.encode(source)));
    assertSame(dense, lib.readMember(dense, "x"));
    assertEquals(3, lib.getArraySize(dense));
    assertFalse(lib.isArrayElementReadable(dense, 0));
    assertThrows(InvalidArrayIndexException.class, () -> lib.readArrayElement(dense, 0));
    assertTrue(lib.isArrayElementReadable(dense, 1));
    assertFalse(lib.isNull(lib.readArrayElement(dense, 1)));
    assertTrue(lib.isNull(lib.readArrayElement(dense, 2)));
    Object sparse = guest(new V8.SparseArray(4294967295L, Map.of("4294967294", "last")));
    assertEquals(4294967295L, lib.getArraySize(sparse));
    assertTrue(lib.isArrayElementReadable(sparse, 4294967294L));
    assertEquals("last", lib.readArrayElement(sparse, 4294967294L));
    for (long index : new long[] {-1, 1, 4294967295L, Long.MAX_VALUE}) {
      assertFalse(lib.isArrayElementReadable(sparse, index));
      assertThrows(InvalidArrayIndexException.class, () -> lib.readArrayElement(sparse, index));
    }
  }

  @Test
  void v8ValuesAreSnapshots() throws Exception {
    byte[] bytes = {1, (byte) 255};
    var view = new V8.View(V8.ViewKind.UINT8, bytes, 1, 1, false);
    var map = new V8.JsMap(List.of(new V8.Entry(view, bytes)));
    Object graph = guest(map);
    bytes[1] = 0;
    Object entry = lib.readArrayElement(lib.readMember(graph, "entries"), 0);
    Object key = lib.readMember(entry, "key");
    Object buffer = lib.readMember(entry, "value");
    assertSame(buffer, lib.readMember(key, "buffer"));
    assertEquals("UINT8", lib.readMember(key, "kind"));
    assertEquals(1, lib.readMember(key, "byteOffset"));
    assertEquals(1, lib.readMember(key, "byteLength"));
    assertTrue(lib.isArrayElementReadable(buffer, 1));
    assertFalse(lib.isArrayElementWritable(buffer, 1));
    assertEquals(255, lib.readArrayElement(buffer, 1));
    BigInteger n = BigInteger.ONE.shiftLeft(100);
    var set = guest(new V8.JsSet(List.of(new V8.Box(n))));
    Object box = lib.readArrayElement(lib.readMember(set, "values"), 0);
    assertEquals(n, lib.asBigInteger(lib.readMember(box, "value")));
    assertEquals(12.0, lib.readMember(guest(new V8.Date(12)), "millis"));
    Object pattern = guest(new V8.RegExp("a", 1));
    assertEquals("a", lib.readMember(pattern, "source"));
    assertEquals(1, lib.readMember(pattern, "flags"));
  }

  enum Name {
    ONE
  }

  static final class Record implements Serializable {
    char letter = 'x';
    Object[] references = {this, Name.ONE, Name.class};
  }

  @Test
  void jvmFieldsRetainDeclaringClassAndReferences() throws Exception {
    var bytes = new ByteArrayOutputStream();
    try (var stream = new ObjectOutputStream(bytes)) {
      stream.writeObject(new Record());
    }
    Object root = guest(JvmSerialization.decode(bytes.toByteArray()));
    assertEquals(Record.class.getName(), lib.readMember(root, "className"));
    Object fields = lib.readMember(lib.readMember(root, "fields"), Record.class.getName());
    assertEquals("x", lib.readMember(fields, "letter"));
    Object array = lib.readMember(fields, "references");
    assertSame(root, lib.readArrayElement(array, 0));
    assertEquals("ONE", lib.readMember(lib.readArrayElement(array, 1), "name"));
    assertEquals(Name.class.getName(), lib.readMember(lib.readArrayElement(array, 2), "className"));
  }
}
