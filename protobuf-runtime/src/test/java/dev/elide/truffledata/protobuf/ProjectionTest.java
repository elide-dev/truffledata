package dev.elide.truffledata.protobuf;

import static dev.elide.truffledata.protobuf.ProtoPlan.Kind.*;
import static dev.elide.truffledata.protobuf.SlabFormat.*;
import static org.junit.jupiter.api.Assertions.*;

import dev.elide.truffledata.Accessor;
import dev.elide.truffledata.ContractViolation;
import dev.elide.truffledata.Limits;
import dev.elide.truffledata.OwnedArray;
import java.nio.ByteBuffer;
import java.util.Arrays;
import java.util.List;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.Executors;
import org.junit.jupiter.api.Test;

class ProjectionTest {
  @Test
  void compactAndFallbackWindowsPreserveBoundsAndUnknowns() {
    var plan =
        LayoutTest.model(
                LayoutTest.type(
                    "Pair",
                    LayoutTest.scalar("a", 1, INT32, false),
                    LayoutTest.scalar("b", 2, INT64, false)))
            .type("Pair");
    for (byte[] wire :
        List.of(
            new byte[0],
            new byte[] {8, 1, 16, 42, 8, 2},
            new byte[] {16, -1, -1, -1, -1, -1, -1, -1, -1, -1, 1},
            new byte[] {-120, 0, 2, 32, 17, 16, 9, 40, 7})) {
      var expected = plan.decode(wire);
      for (var backing :
          List.of(
              ByteBuffer.allocate(wire.length + 9), ByteBuffer.allocateDirect(wire.length + 9))) {
        var region = backing.position(3).slice().position(2).put(wire).flip().position(2);
        for (var source : List.of(region, region.asReadOnlyBuffer())) {
          var decoded = plan.decode(source);
          assertEquals(2, source.position());
          assertEquals(wire.length + 2, source.limit());
          assertArrayEquals(expected.unknownFieldBytes(), decoded.unknownFieldBytes());
          assertArrayEquals(plan.encode(expected), plan.encode(decoded));
          assertEquals(plan.encode(expected).length, plan.encodedSize(decoded));
        }
      }
    }
    for (byte[] bad :
        List.of(
            new byte[] {8},
            new byte[] {0},
            new byte[] {8, -1},
            new byte[] {8, -1, -1, -1, -1, -1, -1, -1, -1, -1, 2})) {
      var source = ByteBuffer.allocateDirect(32).put(bad).flip();
      assertThrows(ContractViolation.class, () -> plan.decode(source));
      assertEquals(0, source.position());
    }
  }

  @Test
  void unknownDirectPayloadIsDetachedAndRoundTrips() {
    byte[] wire = new byte[65540];
    wire[0] = 42;
    wire[1] = wire[2] = -128;
    wire[3] = 4;
    wire[wire.length - 1] = 42;
    var input = ByteBuffer.allocateDirect(wire.length).put(wire).flip();
    var plan = LayoutTest.unknowns();
    var row = plan.decode(input.asReadOnlyBuffer());
    input.put(wire.length - 1, (byte) 55);
    assertArrayEquals(wire, row.unknownFieldBytes());
    assertArrayEquals(wire, plan.encode(row));
  }

  @Test
  void directTextEmitsAllUtf8WidthsAndEmptyDefaults() {
    var plan = plan();
    for (String text : List.of("", "a\0b", "é", "λ中文", "😀", "aé€🌍".repeat(128))) {
      var row = plan.newBuilder().set(1, text).build();
      byte[] expected = plan.encode(row);
      var target = ByteBuffer.allocateDirect(expected.length + 1).position(1);
      assertEquals(expected.length, plan.encodedSize(row));
      assertEquals(expected.length, plan.encodeInto(row, target));
      assertEquals(ByteBuffer.wrap(expected), target.flip().position(1));
    }
  }

  @Test
  void simultaneousSizingPreservesWidePresenceAndUnknownFields() throws Exception {
    var wide = LayoutTest.wide();
    byte[] extra = LayoutTest.wire().field(160, 1200).bytes();
    var plain = plan().decode(input());
    var withMetadata = wide.decode(LayoutTest.wire().field(130, 7).field(160, 1200).bytes());
    var start = new CountDownLatch(1);
    try (var pool = Executors.newFixedThreadPool(4)) {
      var tasks = new java.util.ArrayList<java.util.concurrent.Future<?>>();
      for (int i = 0; i < 4; i++) {
        tasks.add(
            pool.submit(() -> {
              start.await();
              for (var row : List.of(plain, withMetadata)) {
                byte[] expected = row.plan().encode(row);
                var out = ByteBuffer.allocateDirect(expected.length);
                for (int j = 0; j < 100; j++) {
                  assertEquals(expected.length, row.plan().encodedSize(row));
                  assertEquals(expected.length, row.plan().encodeInto(row, out.clear()));
                  assertEquals(ByteBuffer.wrap(expected), out.flip());
                }
              }
              return null;
            }));
      }
      start.countDown();
      for (var task : tasks) task.get();
    }
    assertTrue(withMetadata.has(129));
    assertArrayEquals(extra, withMetadata.unknownFieldBytes());
    assertEquals(0, plain.unknownFieldBytes().length);
  }

  @Test
  void callerOwnedOutputMatchesWireAndHonorsWindow() {
    var plan = plan();
    var wire = Arrays.copyOf(input(), input().length + 2);
    wire[wire.length - 2] = 80; // unknown field 10
    wire[wire.length - 1] = 7;
    for (ProtoAccess row : List.<ProtoAccess>of(plan.decode(wire), plan.decodeSlab(wire))) {
      byte[] expected = plan.encode(row);
      assertEquals(expected.length, plan.encodedSize(row));
      int n = expected.length;
      for (var out : List.of(ByteBuffer.allocate(n + 2), ByteBuffer.allocateDirect(n + 2))) {
        out.put(0, (byte) 11).put(n + 1, (byte) 22).position(1).limit(n);
        assertThrows(java.nio.BufferOverflowException.class, () -> plan.encodeInto(row, out));
        assertEquals(1, out.position());
        assertEquals(0, out.get(1));
        out.limit(n + 1);
        assertThrows(
            java.nio.ReadOnlyBufferException.class,
            () -> plan.encodeInto(row, out.asReadOnlyBuffer()));
        assertThrows(ContractViolation.class, () -> plan().encodeInto(row, out));
        assertEquals(n, plan.encodeInto(row, out));
        assertEquals(n + 1, out.position());
        assertEquals(n + 1, out.limit());
        assertEquals(ByteBuffer.wrap(expected), out.flip().position(1));
        assertEquals(11, out.get(0));
        assertEquals(22, out.clear().get(n + 1));
      }
    }
  }

  @Test
  void concurrentLazyChildPublicationChargesTheBudgetOnce() throws Exception {
    var plan = plan();
    var projection = Projection.builder(plan).select("id", "blob").build().lazyChildren();
    var sequential = decode(plan, input(), projection);
    var expectedChild = (SlabRow) sequential.get(2);
    assertEquals("λ😀", expectedChild.get(1));
    var expectedUsage = sequential.logicalUsage();
    int expectedRetained = sequential.retainedSlabBytes();
    try (var pool = Executors.newFixedThreadPool(8)) {
      for (int round = 0; round < 20; round++) {
        var message = decode(plan, input(), projection);
        var start = new CountDownLatch(1);
        var readers = new java.util.ArrayList<java.util.concurrent.Future<SlabRow>>();
        for (int worker = 0; worker < 8; worker++)
          readers.add(
              pool.submit(() -> {
                start.await();
                var child = (SlabRow) message.get(2);
                for (int repeat = 0; repeat < 100; repeat++) {
                  assertSame(child, message.get(2));
                  assertEquals(42L, child.getLong(0));
                  assertEquals("λ😀", child.get(1));
                  assertEquals(expectedRetained, message.retainedSlabBytes());
                }
                return child;
              }));
        start.countDown();
        var first = readers.getFirst().get();
        for (var reader : readers) assertSame(first, reader.get());
        assertEquals(expectedUsage, message.logicalUsage());
        assertEquals(expectedRetained, message.retainedSlabBytes());
        assertThrows(ContractViolation.class, () -> message.get(1));
      }
    }
  }

  static ProtoPlan plan() {
    return LayoutTest.model(
            LayoutTest.type(
                "Projected",
                LayoutTest.scalar("id", 1, INT32, false),
                LayoutTest.scalar("name", 2, STRING, false),
                LayoutTest.message("child", 3, "Child", false),
                LayoutTest.message("children", 4, "Child", true),
                LayoutTest.scalar("blob", 5, BYTES, false)),
            LayoutTest.type(
                "Child",
                LayoutTest.scalar("value", 1, INT32, false),
                LayoutTest.scalar("text", 2, STRING, false),
                LayoutTest.message("next", 3, "Child", false)))
        .type("Projected");
  }

  static byte[] input() {
    var child = LayoutTest.wire().field(1, 42).string(2, "λ😀");
    return LayoutTest.wire()
        .field(1, 7)
        .string(2, "hidden")
        .message(3, child)
        .message(4, child)
        .message(4, child)
        .bytes(5, new byte[] {1, 2, 3, 4})
        .bytes();
  }

  static SlabMessage decode(ProtoPlan plan, byte[] input, Projection projection) {
    return SlabMessage.decode(plan, input, 0, input.length, new SlabLimits(16, 65536), projection);
  }

  @Test
  void childAccessorsRemainBoundWhenTheSamePlanHasDifferentRootLayouts() throws Exception {
    for (boolean rootFirst : new boolean[] {false, true}) {
      var plan = plan();
      var nested = (SlabRow) SlabMessage.decode(plan, input()).get(2);
      var standalone = SlabMessage.decode(nested.plan(), LayoutTest.wire().field(1, 9).bytes());
      assertSame(nested.plan(), standalone.plan());
      assertSame(nested.schema(), standalone.schema());
      var first = rootFirst ? standalone : nested;
      var second = rootFirst ? nested : standalone;
      var a = Accessor.of(first, 0);
      var b = Accessor.of(second, 0);
      assertTrue(a.accepts(first));
      assertTrue(b.accepts(second));
      assertNotSame(a, b);
      assertSame(a, Accessor.of(first, 0));
      assertEquals(first.getLong(0), a.readLong(first));
      assertEquals(second.getLong(0), b.readLong(second));
      assertFalse(a.accepts(second));
      assertFalse(b.accepts(first));
      assertThrows(ContractViolation.class, () -> a.readLong(second));
      assertThrows(ContractViolation.class, () -> b.readLong(first));
    }
  }

  @Test
  void boundSizeReadsSupportConcreteAndSlabBackedDurableArrays() {
    var plan = plan();
    var slab = SlabMessage.decode(plan, input());
    var row = plan.newBuilder().set(3, slab.get(3)).build();
    assertSame(slab.get(3), row.get(3));
    assertEquals(2, plan.getSize(row, 3));
    assertEquals(2, plan.getSize(slab, 3));
    assertEquals(0, plan.getSize(plan.newBuilder().build(), 3));
    assertThrows(ContractViolation.class, () -> plan.getSize(row, 0));
    assertThrows(ContractViolation.class, () -> plan().getSize(row, 3));
  }

  @Test
  void sparseReadsPreservePresenceAndCountsButRejectOmittedValues() throws Exception {
    var plan = plan();
    var input = input();
    var projection = Projection.builder(plan).select("id").build();
    var message = decode(plan, input, projection);
    assertEquals(7, message.getLong(0));
    assertTrue(message.has(1));
    assertTrue(message.has(2));
    assertEquals(2, message.getSize(3));
    var array = (OwnedArray) message.get(3);
    assertEquals(2, array.size());
    assertThrows(ContractViolation.class, () -> array.get(0));
    assertThrows(ContractViolation.class, () -> message.get(1));
    assertThrows(ContractViolation.class, () -> message.stringLength(1));
    assertThrows(ContractViolation.class, () -> Accessor.of(message, 1).length(message));
    assertThrows(ContractViolation.class, () -> message.get(2));
    assertThrows(ContractViolation.class, () -> message.getSize(4));
    assertThrows(ContractViolation.class, message::encode);
    assertTrue(message.slabBytes() < SlabMessage.decode(plan, input).slabBytes());
    assertEquals(0, message.retainedInputBytes());
    var imported =
        SlabMessage.copyProjectedOf(
            plan,
            ByteBuffer.wrap(message.slabCopy()),
            ByteBuffer.wrap(input),
            projection,
            new SlabLimits(16, 65536));
    assertEquals(2, imported.getSize(3));
    assertThrows(
        ContractViolation.class,
        () ->
            SlabMessage.copyOf(
                plan, ByteBuffer.wrap(message.slabCopy()), new SlabLimits(16, 65536)));
  }

  @Test
  void lazyChildrenAreFullCachedDurableAndBounded() throws Exception {
    var plan = plan();
    byte[] wire = input();
    var selection =
        Projection.builder(plan).select("id", "blob").build().lazyChildren().borrowBytes(2);
    byte[] original = wire.clone();
    var message = decode(plan, wire, selection);
    assertEquals(wire.length, message.retainedInputBytes());
    Arrays.fill(wire, (byte) 0); // No caller alias remains after an owning projected decode.
    int retained = message.retainedSlabBytes();
    var child = (SlabRow) message.get(2);
    assertEquals(42, child.getLong(0));
    assertEquals("λ😀", child.get(1));
    assertSame(child, message.get(2));
    assertTrue(message.retainedSlabBytes() > retained);
    var children = (OwnedArray) message.get(3);
    assertEquals("λ😀", ((SlabRow) children.get(1)).get(1));
    var blob = (OwnedArray) message.get(4);
    byte[] copied = new byte[4];
    blob.copyBytesTo(copied, 0);
    assertArrayEquals(new byte[] {1, 2, 3, 4}, copied);
    message.close();
    assertEquals(42, child.getLong(0));
    var imported =
        SlabMessage.copyProjectedOf(
            plan,
            ByteBuffer.wrap(message.slabCopy()),
            ByteBuffer.wrap(original),
            selection,
            new SlabLimits(16, 65536));
    Arrays.fill(original, (byte) 0);
    assertEquals("λ😀", ((SlabRow) imported.get(2)).get(1));
    assertTrue(imported.projected());
    assertFalse(SlabMessage.decode(plan, input()).projected());
    var rootRecord =
        SlabMessage.copyProjectedRecordOf(
            plan,
            ByteBuffer.wrap(message.slabCopy()),
            ByteBuffer.wrap(input()),
            selection,
            new SlabLimits(16, 65536),
            0,
            ROOT);
    assertEquals(7, rootRecord.getLong(0));
    assertEquals("λ😀", ((SlabRow) rootRecord.get(2)).get(1));
    var raw = message.slabCopy();
    int lazy = getInt(raw, ROOT + plan.layout().slot(0, 2)) & ~LAZY_CHILD;
    putInt(raw, lazy + 12, 0); // An attacker cannot reset absolute nesting depth.
    assertThrows(
        ContractViolation.class,
        () ->
            SlabMessage.copyProjectedOf(
                plan,
                ByteBuffer.wrap(raw),
                ByteBuffer.wrap(input()),
                selection,
                new SlabLimits(16, 65536)));
    var bounded =
        SlabMessage.decode(
            plan, input(), 0, input().length, new SlabLimits(16, message.slabBytes()), selection);
    assertThrows(ContractViolation.class, () -> bounded.get(2));
  }

  @Test
  void externalProjectionRejectsHandleCollisionsBeforePublishing() {
    var plan = plan();
    byte[] wire = input();
    var projection = Projection.all(plan);
    byte[] valid = decode(plan, wire, projection).slabCopy();
    int name = getInt(valid, ROOT + plan.layout().slot(0, 1));
    int child = getInt(valid, ROOT + plan.layout().slot(0, 2));
    for (int at : new int[] {name + STRING_HANDLE, child + RECORD_HANDLE, HEADER_HANDLES}) {
      byte[] invalid = valid.clone();
      putInt(invalid, at, at == HEADER_HANDLES ? invalid.length / 4 + 1 : 0);
      assertThrows(
          ContractViolation.class,
          () ->
              SlabMessage.copyProjectedOf(
                  plan,
                  ByteBuffer.wrap(invalid),
                  ByteBuffer.wrap(wire),
                  projection,
                  new SlabLimits(16, 65536)));
    }
  }

  @Test
  void lazySingularSlotSurvivesOutputGrowth() {
    var plan = plan();
    int prefixLength = 256 - ROOT - plan.layout().recordBytes(0) - ASCII_HEADER_BYTES - 8;
    byte[] wire =
        LayoutTest.wire()
            .field(1, 7)
            .string(2, "x".repeat(prefixLength))
            .message(3, LayoutTest.wire().field(1, 42))
            .bytes();
    var projection = Projection.builder(plan).select("id", "name").build().lazyChildren();
    var message = decode(plan, wire, projection);
    assertTrue(message.slabBytes() > 256);
    assertEquals(42, ((SlabRow) message.get(2)).getLong(0));
    var imported =
        SlabMessage.copyProjectedOf(
            plan,
            ByteBuffer.wrap(message.slabCopy()),
            ByteBuffer.wrap(wire),
            projection,
            new SlabLimits(16, 65536));
    assertEquals(42, ((SlabRow) imported.get(2)).getLong(0));
  }

  @Test
  void laxSkipsOnlyUtf8AndLazyReadValidatesStrictly() {
    var plan = plan();
    var projection = Projection.builder(plan).select("id").build().lazyChildren();
    byte[] invalid =
        LayoutTest.wire().message(3, LayoutTest.wire().bytes(2, new byte[] {(byte) 0xc0})).bytes();
    assertThrows(ContractViolation.class, () -> decode(plan, invalid, projection));
    var deferred = decode(plan, invalid, projection.lax());
    assertThrows(ContractViolation.class, () -> deferred.get(2));
    assertThrows(ContractViolation.class, () -> deferred.get(2));
    byte[] malformed = {26, 2, 18, 4};
    assertThrows(ContractViolation.class, () -> decode(plan, malformed, projection.lax()));
  }

  @Test
  void laxMergeOfRepeatedSingularChildSkipsOmittedUtf8() {
    var plan = LayoutTest.merge();
    var lax =
        Projection.builder(plan)
            .selectType("Outer", "inner")
            .selectType("Inner", "a", "r")
            .build()
            .lax();
    var strict =
        Projection.builder(plan).selectType("Outer", "inner").selectType("Inner", "a", "r").build();
    byte[] invalid = new byte[] {(byte) 0x80};
    byte[] one =
        LayoutTest.wire().message(1, LayoutTest.wire().field(1, 1).bytes(3, invalid)).bytes();
    byte[] two =
        LayoutTest.wire()
            .message(1, LayoutTest.wire().field(1, 1).bytes(3, invalid))
            .message(1, LayoutTest.wire().field(1, 2).bytes(3, invalid))
            .bytes();
    assertDoesNotThrow(() -> decode(plan, one, lax));
    assertDoesNotThrow(() -> decode(plan, two, lax));
    assertThrows(ContractViolation.class, () -> decode(plan, one, strict));
    assertThrows(ContractViolation.class, () -> decode(plan, two, strict));
    byte[] valid =
        LayoutTest.wire()
            .message(1, LayoutTest.wire().field(1, 1).field(2, 1).string(3, "x"))
            .message(1, LayoutTest.wire().field(1, 2).field(2, 2).string(3, "yy"))
            .bytes();
    var message = decode(plan, valid, lax);
    var inner = (SlabRow) message.get(0);
    assertEquals(2L, inner.getLong(0));
    assertEquals(2, inner.getSize(1));
    assertThrows(ContractViolation.class, () -> inner.get(2));
  }

  @Test
  void laxMergeOfRepeatedOneofMessageMemberSkipsOmittedUtf8() {
    var oneof =
        LayoutTest.model(
                LayoutTest.type(
                    "Choice",
                    LayoutTest.member("m", 1, MESSAGE, "Value", 0),
                    LayoutTest.member("n", 2, INT32, "", 0)),
                LayoutTest.type(
                    "Value",
                    LayoutTest.scalar("a", 1, INT32, false),
                    LayoutTest.scalar("s", 2, STRING, false)))
            .type("Choice");
    var lax =
        Projection.builder(oneof).selectType("Choice", "m").selectType("Value", "a").build().lax();
    var strict =
        Projection.builder(oneof).selectType("Choice", "m").selectType("Value", "a").build();
    byte[] invalid = new byte[] {(byte) 0x80};
    byte[] one =
        LayoutTest.wire().message(1, LayoutTest.wire().field(1, 1).bytes(2, invalid)).bytes();
    byte[] two =
        LayoutTest.wire()
            .message(1, LayoutTest.wire().field(1, 1).bytes(2, invalid))
            .message(1, LayoutTest.wire().field(1, 2).bytes(2, invalid))
            .bytes();
    assertDoesNotThrow(() -> decode(oneof, one, lax));
    assertDoesNotThrow(() -> decode(oneof, two, lax));
    assertThrows(ContractViolation.class, () -> decode(oneof, one, strict));
    assertThrows(ContractViolation.class, () -> decode(oneof, two, strict));
    byte[] valid =
        LayoutTest.wire()
            .message(1, LayoutTest.wire().field(1, 1).string(2, "x"))
            .message(1, LayoutTest.wire().field(1, 2).string(2, "yy"))
            .bytes();
    var message = decode(oneof, valid, lax);
    var value = (SlabRow) message.get(0);
    assertEquals(2L, value.getLong(0));
    assertThrows(ContractViolation.class, () -> value.get(1));
  }

  @Test
  void internalProjectionEnforcesRequiredFieldsAndLogicalBudgets() {
    var root =
        LayoutTest.type(
            "Root",
            LayoutTest.required("id", 1, INT32),
            LayoutTest.scalar("name", 2, STRING, false),
            LayoutTest.message("child", 3, "Child", false));
    var child = LayoutTest.type("Child", LayoutTest.required("value", 1, INT32));
    var plan = LayoutTest.model(root, child).type("Root");
    var selection = Projection.builder(plan).select("name").build().lazyChildren();
    assertThrows(ContractViolation.class, () -> decode(plan, new byte[0], selection));
    byte[] missingChild = LayoutTest.wire().field(1, 1).message(3, LayoutTest.wire()).bytes();
    assertThrows(ContractViolation.class, () -> decode(plan, missingChild, selection));
    var valid = LayoutTest.wire().field(1, 1).string(2, "abc");
    var limited =
        new ProtoPlan.Model(null, List.of(root, child), new Limits(16, 16, 16, 5), 8, 1024)
            .type("Root");
    assertThrows(
        ContractViolation.class,
        () -> decode(limited, valid.bytes(), Projection.builder(limited).select("name").build()));
    var lowCells =
        new ProtoPlan.Model(
                null,
                List.of(LayoutTest.type("Values", LayoutTest.repeated("values", 1, INT32, false))),
                new Limits(16, 16, 2, 1024),
                8,
                1024)
            .type("Values");
    assertThrows(
        ContractViolation.class,
        () ->
            decode(
                lowCells,
                LayoutTest.wire().field(1, 1).field(1, 2).bytes(),
                Projection.all(lowCells)));
    byte[] nested = valid.message(3, LayoutTest.wire().field(1, 7)).bytes();
    assertThrows(
        ContractViolation.class,
        () ->
            SlabMessage.decode(
                plan, nested, 0, nested.length, new SlabLimits(0, 65536), selection));
  }

  @Test
  void fullSelectionRoundTripsExternalBytesAndWindowCopy() {
    var plan = plan();
    var projection = Projection.all(plan).borrowBytes(2);
    byte[] input = input(), padded = new byte[input.length + 17];
    System.arraycopy(input, 0, padded, 9, input.length);
    var owner =
        SlabMessage.decode(plan, padded, 9, input.length, new SlabLimits(16, 65536), projection);
    Arrays.fill(padded, (byte) 0);
    assertEquals(input.length, owner.retainedInputBytes());
    assertArrayEquals(SlabMessage.decode(plan, input).encode(), owner.encode());
    byte[] bad = owner.slabCopy();
    int header = getInt(bad, ROOT + plan.layout().slot(0, 4));
    putInt(bad, header + 12, input.length);
    assertThrows(
        ContractViolation.class,
        () ->
            SlabMessage.copyProjectedOf(
                plan,
                ByteBuffer.wrap(bad),
                ByteBuffer.wrap(input),
                projection,
                new SlabLimits(16, 65536)));
  }
}
