package dev.elide.truffledata.protobuf;

import static org.junit.jupiter.api.Assertions.*;

import dev.elide.truffledata.Accessor;
import dev.elide.truffledata.ContractViolation;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.Arrays;
import java.util.List;
import java.util.Random;
import java.util.concurrent.Callable;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.Executors;
import org.junit.jupiter.api.Test;

/** Production Java slabs against the independent format model and native producer goldens. */
class SlabCodecTest {
  @Test
  void largeAndInterleavedUnknownsAreOwnedInWireOrder() {
    var plan = LayoutTest.unknowns();
    byte[] payload = new byte[65536];
    new Random(38).nextBytes(payload);
    checkUnknowns(plan, LayoutTest.wire().field(1, 7).bytes(5, payload).bytes());
    for (int count : new int[] {2, 32, 33, 80}) {
      var wire = LayoutTest.wire();
      for (int i = 0; i < count; i++) {
        wire.field(1, i).bytes(5, i == 0 || i == count - 1 ? payload : new byte[] {(byte) i});
        wire.fixed32(1, 42); // known field with the wrong wire type
        wire.tag(6, 3).field(7, i).tag(6, 4);
      }
      checkUnknowns(plan, wire.bytes());
    }
    // Noncanonical tag and value for an unknown field, then a raw rejected enum, packed
    // rejections (including -1) and another raw field after the rewritten values.
    checkUnknowns(
        plan,
        new byte[] {
          -88, 0, -127, 0, 8, 42, 16, -119, 0, 26, 8, 1, 7, -1, -1, -1, -1, 15, 0, 40, 8
        });
  }

  @Test
  void childMergesAndRejectedMapEntriesPreserveSeparateSpans() {
    checkUnknowns(
        LayoutTest.merge(),
        LayoutTest.wire()
            .message(1, LayoutTest.wire().field(5, 1).field(1, 42))
            .field(6, 2)
            .message(1, LayoutTest.wire().field(7, 3))
            .field(8, 4)
            .bytes());
    var maps =
        LayoutTest.model(
                LayoutTest.type("Holder", LayoutTest.map("colors", 1, "Entry")),
                LayoutTest.entry(
                    "Entry",
                    LayoutTest.scalar("key", 1, ProtoPlan.Kind.INT32, false),
                    LayoutTest.enumeration("value", 2, LayoutTest.COLOR, false, false)))
            .type("Holder");
    checkUnknowns(
        maps,
        LayoutTest.wire()
            .field(7, 1)
            .message(1, LayoutTest.wire().field(1, 7).field(2, 9).field(2, 1))
            .message(1, LayoutTest.wire().field(1, 8).field(2, 1))
            .field(7, 2)
            .bytes());
  }

  private static void checkUnknowns(ProtoPlan plan, byte[] wire) {
    var layout = plan.layout();
    byte[] expected = SlabReference.decode(layout, wire);
    var owned = plan.decode(wire);
    byte[] padded = new byte[wire.length + 9];
    System.arraycopy(wire, 0, padded, 5, wire.length);
    byte[] slab =
        SlabCodec.decode(layout, padded, 5, wire.length, new SlabLimits(32, expected.length));
    assertThrows(
        ContractViolation.class,
        () ->
            SlabCodec.decode(layout, padded, 5, wire.length, new SlabLimits(32, expected.length - 1)));
    var message = plan.decodeSlab(wire);
    Arrays.fill(padded, (byte) 0);
    Arrays.fill(wire, (byte) 0);
    assertArrayEquals(expected, slab);
    assertArrayEquals(expected, message.slabCopy());
    assertArrayEquals(owned.unknownFieldBytes(), message.unknownFieldBytes());
    assertArrayEquals(plan.encode(owned), message.encode());
  }

  @Test
  void unknownRangesStillRequireValidWireAndBoundedScratch() {
    var layout = LayoutTest.unknowns().layout();
    for (byte[] bad : List.of(new byte[] {43}, new byte[] {43, 52}, new byte[] {42, 2, 7}))
      assertThrows(ContractViolation.class, () -> SlabCodec.decode(layout, bad));
    byte[] group = {43, 8, 1, 44};
    assertThrows(
        ContractViolation.class,
        () -> SlabCodec.decode(layout, group, 0, group.length, new SlabLimits(0, 1024)));
    byte[] tooLarge = LayoutTest.wire().bytes(5, new byte[256]).bytes();
    byte[] tail =
        LayoutTest.wire()
            .bytes(5, new byte[64])
            .bytes(3, new byte[] {7})
            .bytes(6, new byte[64])
            .bytes();
    for (byte[] input : List.of(tooLarge, tail))
      assertThrows(
          ContractViolation.class,
          () -> SlabCodec.decode(layout, input, 0, input.length, new SlabLimits(32, 128)));
  }

  @Test
  void concurrentColdAndWarmHandleReadsKeepOneFullyInitializedView() throws Exception {
    var plan = ProjectionTest.plan();
    try (var pool = Executors.newFixedThreadPool(8)) {
      for (int round = 0; round < 20; round++) {
        var message = SlabMessage.decode(plan, ProjectionTest.input());
        var start = new CountDownLatch(1);
        Callable<Object[]> read =
            () -> {
              start.await();
              Object child = message.get(2);
              Object name = message.get(1);
              Object blob = message.get(4);
              Object children = message.get(3);
              for (int repeat = 0; repeat < 100; repeat++) {
                assertSame(child, message.get(2));
                assertSame(name, message.get(1));
                assertSame(blob, message.get(4));
                assertSame(children, message.get(3));
                var row = (SlabRow) child;
                assertEquals(42L, row.getLong(0));
                assertEquals("λ😀", row.get(1));
                assertEquals("hidden", name);
                var bytes = (dev.elide.truffledata.OwnedArray) blob;
                assertEquals(4, bytes.size());
                assertEquals(1L, bytes.get(0));
                // Child/text misses race with hits on the already published root entries.
                var array = (dev.elide.truffledata.OwnedArray) children;
                assertEquals(2, array.size());
                assertEquals("λ😀", ((SlabRow) array.get(repeat & 1)).get(1));
              }
              return new Object[] {child, name, blob, children};
            };
        var readers = new java.util.ArrayList<java.util.concurrent.Future<Object[]>>();
        for (int worker = 0; worker < 8; worker++) readers.add(pool.submit(read));
        start.countDown();
        Object[] expected = readers.getFirst().get();
        for (var reader : readers) {
          Object[] actual = reader.get();
          for (int i = 0; i < expected.length; i++) assertSame(expected[i], actual[i]);
        }
      }
    }
  }

  @Test
  void projectedWindowsHaveExactBudgetsAndRelativeExternalOffsets() {
    ProtoPlan plan = ProjectionTest.plan();
    byte[] wire = ProjectionTest.input();
    byte[] padded = new byte[wire.length + 13];
    System.arraycopy(wire, 0, padded, 7, wire.length);
    for (var projection :
        List.of(
            Projection.all(plan),
            Projection.builder(plan).select("id").build(),
            Projection.builder(plan).select("id", "blob").build().lazyChildren().borrowBytes(2))) {
      byte[] expected =
          SlabCodec.decode(
              plan.layout(), wire, 0, wire.length, new SlabLimits(16, 65536), projection);
      assertArrayEquals(
          expected,
          SlabCodec.decode(
              plan.layout(),
              padded,
              7,
              wire.length,
              new SlabLimits(16, expected.length),
              projection));
      assertThrows(
          ContractViolation.class,
          () ->
              SlabCodec.decode(
                  plan.layout(),
                  padded,
                  7,
                  wire.length,
                  new SlabLimits(16, expected.length - 1),
                  projection));
      assertThrows(
          ContractViolation.class,
          () ->
              SlabCodec.decode(
                  plan.layout(), padded, 7, wire.length, new SlabLimits(0, 65536), projection));
    }
  }

  @Test
  void goldenSlabsMatchNativeProducer() throws Exception {
    Path directory =
        Path.of(
            System.getenv("TEST_SRCDIR"),
            System.getenv("TEST_WORKSPACE"),
            "protobuf-runtime/src/test/resources/slab");
    for (var golden : LayoutTest.goldens()) {
      byte[] actual = SlabCodec.decode(golden.plan().layout(), golden.wire());
      assertArrayEquals(
          Files.readAllBytes(directory.resolve(golden.name() + ".bin")), actual, golden.name());
      SlabReference.assertMatches(
          golden.plan().layout(), actual, golden.plan().decode(golden.wire()));
    }
  }

  @Test
  void producersAgreeOverEightThousandInputsPerSchema() {
    var random = new Random(0x51ab);
    for (ProtoPlan plan :
        List.of(
            LayoutTest.choice(),
            LayoutTest.unknowns(),
            LayoutTest.merge(),
            LayoutTest.maps(),
            LayoutTest.lists(),
            LayoutTest.texts(),
            LayoutTest.legacy())) {
      Layout layout = plan.layout();
      for (int iteration = 0; iteration < 8000; iteration++) {
        byte[] wire = LayoutTest.randomWire(random, plan, 0);
        if (wire.length != 0 && iteration % 7 == 0)
          wire = Arrays.copyOf(wire, random.nextInt(wire.length));
        byte[] input = wire;
        byte[] expected;
        try {
          expected = SlabReference.decode(layout, input);
        } catch (ContractViolation rejected) {
          assertThrows(ContractViolation.class, () -> SlabCodec.decode(layout, input));
          continue;
        }
        assertArrayEquals(expected, SlabCodec.decode(layout, input), plan.name() + "/" + iteration);
      }
    }
  }

  @Test
  void exactBudgetAndInputSlice() {
    for (var golden : LayoutTest.goldens()) {
      Layout layout = golden.plan().layout();
      byte[] input = golden.wire();
      byte[] expected = SlabCodec.decode(layout, input);
      byte[] padded = new byte[input.length + 9];
      System.arraycopy(input, 0, padded, 4, input.length);
      assertArrayEquals(
          expected,
          SlabCodec.decode(layout, padded, 4, input.length, new SlabLimits(32, expected.length)));
      assertThrows(
          ContractViolation.class,
          () ->
              SlabCodec.decode(
                  layout, input, 0, input.length, new SlabLimits(32, expected.length - 1)));
      assertThrows(
          ContractViolation.class,
          () -> SlabCodec.decode(layout, input, 0, input.length, new SlabLimits(32, 0)));
      assertThrows(
          IndexOutOfBoundsException.class,
          () ->
              SlabCodec.decode(
                  layout, input, 1, input.length, new SlabLimits(32, expected.length)));
    }
  }

  @Test
  void explicitSlabLimitsCannotExpandThePlanDepthBudget() {
    var original = LayoutTest.merge();
    var definitions = new java.util.ArrayList<ProtoPlan.Type>();
    for (int i = 0; i < original.layout().types(); i++)
      definitions.add(original.layout().plan(i).definition());
    var bounded =
        new ProtoPlan.Model(null, definitions, dev.elide.truffledata.Limits.DEFAULT, 1, 65536)
            .type(original.name());
    byte[] nested = original.encode(original.parseText("inner { a: 1 }"));
    assertThrows(
        ContractViolation.class,
        () ->
            SlabCodec.decode(
                bounded.layout(), nested, 0, nested.length, new SlabLimits(128, 65536)));
    assertThrows(ContractViolation.class, () -> SlabMessage.decode(bounded, nested));
    assertThrows(IllegalArgumentException.class, () -> new SlabLimits(16, 65536, 65537));
    assertThrows(IllegalArgumentException.class, () -> new SlabLimits(16, 65536, -1));
  }

  @Test
  void owningSlabsReadAndEncodeWithoutRetainingInput() {
    for (var golden : LayoutTest.goldens()) {
      var plan = golden.plan();
      byte[] wire = golden.wire().clone();
      var expected = plan.decode(wire);
      var message = SlabMessage.decode(plan, wire);
      var imported =
          SlabMessage.copyOf(
              plan, java.nio.ByteBuffer.wrap(message.slabCopy()), new SlabLimits(32, 1 << 20));
      assertArrayEquals(message.encode(), imported.encode());
      Arrays.fill(wire, (byte) 0);
      assertSame(message, message.snapshot());
      message.close();
      assertArrayEquals(plan.encode(expected), message.encode(), golden.name());
      compareRows(expected, message);
      assertArrayEquals(expected.unknownFieldBytes(), message.unknownFieldBytes());
      assertEquals(expected.unknownFieldByteCount(), message.unknownFieldByteCount());
      var usage = message.logicalUsage();
      assertEquals(usage, new SlabMessage.Usage(usage.cells(), usage.stringBytes()));
      assertEquals(usage.hashCode(), new SlabMessage.Usage(usage.cells(), usage.stringBytes()).hashCode());
      assertTrue(usage.toString().contains("cells"));
      assertEquals(expected.hasUnknownFields(), message.hasUnknownFields());
      assertEquals(message.unknownFieldByteCount(), imported.unknownFieldByteCount());
    }
    assertThrows(
        ContractViolation.class, () -> SlabMessage.decode(LayoutTest.legacy(), new byte[0]));
  }

  private static void compareRows(ProtoAccess expected, ProtoAccess actual) {
    assertSame(expected.plan(), actual.plan());
    for (int ordinal = 0; ordinal < expected.plan().size(); ordinal++) {
      assertEquals(expected.has(ordinal), actual.has(ordinal));
      compareValue(expected.get(ordinal), actual.get(ordinal));
    }
  }

  private static void compareValue(Object expected, Object actual) {
    if (expected instanceof ProtoAccess row) compareRows(row, (ProtoAccess) actual);
    else if (expected instanceof dev.elide.truffledata.OwnedArray array) {
      var other = (dev.elide.truffledata.OwnedArray) actual;
      assertEquals(array.size(), other.size());
      for (int i = 0; i < array.size(); i++) compareValue(array.get(i), other.get(i));
    } else if (expected instanceof dev.elide.truffledata.ExactNumber number) {
      assertEquals(
          0, number.decimal().compareTo(((dev.elide.truffledata.ExactNumber) actual).decimal()));
    } else assertEquals(expected, actual);
  }

  @Test
  void projectionProgramIsBoundedImmutableAndLayoutBound() {
    var plan = LayoutTest.timestamp();
    var builder = Projection.builder(plan).select(plan.schema().field(0).name());
    var projection = builder.build();
    builder.select(plan.schema().field(1).name());
    assertTrue(projection.wants(0, 0));
    assertFalse(projection.wants(0, 1));
    byte[] program = projection.program();
    var header = java.nio.ByteBuffer.wrap(program).order(java.nio.ByteOrder.LITTLE_ENDIAN);
    assertEquals(Projection.MAGIC, header.getInt(0));
    assertEquals(program.length, header.getInt(4));
    assertEquals(plan.layout().fingerprint(), header.getInt(8));
    assertEquals(0, header.getInt(12));
    assertEquals(1, header.getInt(16));
    assertEquals(0, header.getInt(20));
    assertEquals(plan.size(), header.getInt(24));
    assertEquals(1, header.getInt(28));
    Arrays.fill(program, (byte) 0);
    assertEquals(
        Projection.MAGIC,
        java.nio.ByteBuffer.wrap(projection.program())
            .order(java.nio.ByteOrder.LITTLE_ENDIAN)
            .getInt());
    var borrowing = projection.lax().lazyChildren().borrowBytes();
    assertTrue(borrowing.requiresBorrow());
    assertTrue(borrowing.laxValidation());
    assertTrue(borrowing.lazyChildrenEnabled());
    assertEquals(4096, borrowing.borrowBytesThreshold());
    assertFalse(projection.requiresBorrow());
    assertEquals(0, borrowing.borrowBytes(0).borrowBytesThreshold());
    assertThrows(IllegalArgumentException.class, () -> projection.borrowBytes(-1));
    assertThrows(IllegalArgumentException.class, () -> builder.select("missing"));
    assertThrows(IllegalArgumentException.class, () -> builder.selectType("missing", "seconds"));
    assertThrows(
        ContractViolation.class, () -> projection.requireLayout(LayoutTest.timestamp().layout()));
    projection.requireLayout(plan.layout());
    assertTrue(Projection.all(plan).wants(0, 1));
  }

  @Test
  void copiedChildSelectionRejectsNonRecordsAndWrongTypes() {
    var plan = LayoutTest.merge();
    byte[] slab = SlabCodec.decode(plan.layout(), new byte[] {10, 2, 8, 7});
    int child = SlabFormat.getInt(slab, SlabFormat.ROOT + plan.layout().slot(0, 0));
    int type = plan.layout().childType(0, 0);
    var limits = new SlabLimits(32, slab.length);
    var row = SlabMessage.copyRecordOf(plan, java.nio.ByteBuffer.wrap(slab), limits, type, child);
    assertEquals(7, row.getLong(0));
    for (int bad : new int[] {0, child + 4, slab.length})
      assertThrows(
          ContractViolation.class,
          () -> SlabMessage.copyRecordOf(plan, java.nio.ByteBuffer.wrap(slab), limits, type, bad));
    assertThrows(
        ContractViolation.class,
        () -> SlabMessage.copyRecordOf(plan, java.nio.ByteBuffer.wrap(slab), limits, 0, child));
    Arrays.fill(slab, (byte) 0);
    assertEquals(7, row.getLong(0));
  }

  @Test
  void externalSlabsRejectBadOffsetsHandlesAndOwnership() {
    var plan = LayoutTest.texts();
    byte[] slab = SlabCodec.decode(plan.layout(), new byte[] {10, 1, 'x'});
    for (int offset :
        new int[] {
          SlabFormat.HEADER_HANDLES,
          SlabFormat.HEADER_FLAGS,
          SlabFormat.ROOT + plan.layout().slot(0, 0)
        }) {
      byte[] invalid = slab.clone();
      SlabFormat.putInt(invalid, offset, -1);
      assertThrows(
          ContractViolation.class,
          () ->
              SlabMessage.copyOf(
                  plan, java.nio.ByteBuffer.wrap(invalid), new SlabLimits(32, 1 << 20)));
    }
    assertThrows(
        ContractViolation.class,
        () ->
            SlabMessage.copyOf(
                plan, java.nio.ByteBuffer.wrap(slab), new SlabLimits(32, slab.length - 1)));
  }

  @Test
  void slabAccessorRejectsOtherLayoutsAndReadsStringLength() throws Exception {
    var plan = LayoutTest.timestamp();
    var row = SlabMessage.decode(plan, new byte[] {8, 42});
    var accessor = Accessor.of(row, 0);
    assertSame(accessor, Accessor.of(SlabMessage.decode(plan, new byte[0]), 0));
    assertEquals(42, accessor.readLong(row));
    var other = SlabMessage.decode(LayoutTest.timestamp(), new byte[] {8, 99});
    assertFalse(accessor.accepts(other));
    assertThrows(ContractViolation.class, () -> accessor.readLong(other));
    var text = SlabMessage.decode(LayoutTest.texts(), new byte[] {10, 2, 'h', 'i'});
    assertEquals(2, Accessor.of(text, 0).length(text));
    assertEquals("hi", text.get(0));
  }

  @Test
  void schemaAwareBudgetDecodesRepeatedWideSubmessages() {
    ProtoPlan.FieldPlan[] childFields = new ProtoPlan.FieldPlan[8];
    for (int i = 0; i < childFields.length; i++)
      childFields[i] = LayoutTest.scalar("f" + i, i + 1, ProtoPlan.Kind.INT64, true);
    var plan =
        LayoutTest.model(
                LayoutTest.type("Root", LayoutTest.message("kids", 16, "Child", true)),
                LayoutTest.type("Child", childFields))
            .type("Root");
    Layout layout = plan.layout();
    assertEquals(72, layout.recordBytes(1));
    // The schema-aware budget scales with the widest record (72 bytes), not the fixed 16x.
    assertTrue(
        SlabLimits.forInput(layout, 100).maxSlabBytes() > 16L * 100 + 4096,
        "wide-record budget must exceed the fixed 16x formula");
    // N=145 (wire 435) was the exact rejection boundary with the old 16x+4KiB formula
    // (budget 11056 < needed ~11080); every default entry point must now decode it.
    for (int count : new int[] {1, 16, 144, 145, 200}) {
      var wire = LayoutTest.wire();
      for (int i = 0; i < count; i++) wire.message(16, LayoutTest.wire());
      byte[] input = wire.bytes();
      byte[] expected = SlabReference.decode(layout, input);
      assertArrayEquals(expected, SlabCodec.decode(layout, input), "SlabCodec count=" + count);
      assertArrayEquals(
          expected, SlabMessage.decode(plan, input).slabCopy(), "SlabMessage count=" + count);
      assertArrayEquals(expected, plan.decodeSlab(input).slabCopy(), "decodeSlab count=" + count);
    }
    // field 1: 2 wire bytes per empty submessage is the absolute worst-case amplification.
    var lowField =
        LayoutTest.model(
                LayoutTest.type("Root", LayoutTest.message("kids", 1, "Child", true)),
                LayoutTest.type("Child", childFields))
            .type("Root");
    for (int count : new int[] {1, 100, 500}) {
      var wire = LayoutTest.wire();
      for (int i = 0; i < count; i++) wire.message(1, LayoutTest.wire());
      byte[] input = wire.bytes();
      byte[] expected = SlabReference.decode(lowField.layout(), input);
      assertArrayEquals(
          expected, SlabCodec.decode(lowField.layout(), input), "field1 count=" + count);
      int budget = SlabLimits.forInput(lowField.layout(), input.length).maxSlabBytes();
      assertTrue(budget >= expected.length, "field1 count=" + count + " budget=" + budget);
    }
  }

  @Test
  void utf8ValidationAndUnitsMatchStrictDecoder() {
    for (String text :
        List.of(
            "",
            "a".repeat(255),
            "\u00e9",
            "\u4f60\u597d",
            "\ud83d\ude42",
            "a".repeat(64) + "\u03bb")) {
      byte[] bytes = text.getBytes(StandardCharsets.UTF_8);
      assertEquals(text.length(), SlabCodec.utf16(bytes, 0, bytes.length));
    }
    var random = new Random(61);
    for (int i = 0; i < 10000; i++) {
      byte[] bytes = new byte[random.nextInt(20) + 1];
      random.nextBytes(bytes);
      int units;
      try {
        units = SlabReference.utf16(bytes, 0, bytes.length);
      } catch (ContractViolation rejected) {
        assertThrows(ContractViolation.class, () -> SlabCodec.utf16(bytes, 0, bytes.length));
        continue;
      }
      assertEquals(units, SlabCodec.utf16(bytes, 0, bytes.length));
    }
  }
}
