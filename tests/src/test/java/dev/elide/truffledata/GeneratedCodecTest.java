package dev.elide.truffledata;

import static org.junit.jupiter.api.Assertions.*;

import com.oracle.truffle.api.frame.VirtualFrame;
import com.oracle.truffle.api.nodes.RootNode;
import com.oracle.truffle.api.nodes.UnexpectedResultException;
import dev.elide.truffledata.generated.TruffleDataContracts;
import dev.elide.truffledata.protobuf.*;
import java.util.*;
import org.junit.jupiter.api.Test;

class GeneratedCodecTest {
  private static ProtoPlan.Model model(Limits limits, int depth, int bytes) {
    return TruffleDataContracts.create(null, limits, depth, bytes);
  }

  @Test
  void directUtf8WritesMatchJdkAcrossAsciiAndUnicodeWithoutChangingSlices() throws Exception {
    var random = new Random(0xaff11);
    var texts =
        new ArrayList<String>(
            List.of(
                "", "ascii", "a\u0000z", "é", "中", "😀", "prefix é suffix", "ascii".repeat(1000)));
    for (int sample = 0; sample < 128; sample++) {
      var text = new StringBuilder();
      for (int i = 0; i < sample; i++) {
        int code =
            switch (i % 4) {
              case 0 -> random.nextInt(128);
              case 1 -> 128 + random.nextInt(1920);
              case 2 -> 2048 + random.nextInt(0xd800 - 2048);
              default -> 0x10000 + random.nextInt(0x100000);
            };
        text.appendCodePoint(code);
      }
      texts.add(text.toString());
    }
    for (String text : texts) {
      byte[] utf8 = text.getBytes(java.nio.charset.StandardCharsets.UTF_8);
      byte[] expected =
          new byte[com.google.protobuf.CodedOutputStream.computeByteArraySizeNoTag(utf8) + 2];
      var stock = com.google.protobuf.CodedOutputStream.newInstance(expected);
      stock.writeRawByte(42);
      stock.writeByteArrayNoTag(utf8);
      stock.writeRawByte(43);
      stock.checkNoSpaceLeft();
      var actual = new GeneratedOutput(new byte[expected.length]);
      actual.varint(42);
      actual.utf8(text, GeneratedOutput.utf8Length(text));
      actual.varint(43);
      assertArrayEquals(expected, actual.finish());
    }
  }

  @Test
  void directPrimitiveWritersMatchGenericWireAndKeepCachedResultsOwned() {
    var plan = model(Limits.DEFAULT, 32, 1000000).type("truffledata.lossless.PrimitiveWrites");
    var access = new TruffleDataContracts.Access_truffledata$lossless$PrimitiveWrites(plan);
    var random = new Random(0xcedec);
    for (int sample = 0; sample < 256; sample++) {
      var expected =
          plan.newBuilder()
              .set(0, (long) random.nextInt())
              .set(1, Integer.toUnsignedLong(random.nextInt()))
              .set(2, (long) random.nextInt())
              .set(3, random.nextLong())
              .set(4, Integer.toUnsignedLong(random.nextInt()))
              .set(5, random.nextLong())
              .set(6, (double) Float.intBitsToFloat(random.nextInt()))
              .set(7, Double.longBitsToDouble(random.nextLong()))
              .build();
      byte[] wire = plan.encode(expected);
      var row = access.decode(wire);
      byte[] first = row.encode();
      assertArrayEquals(wire, first);
      first[0] ^= 1;
      assertArrayEquals(wire, row.encode());
    }
    assertArrayEquals(new byte[0], access.newBuilder().build().encode());
    byte[] withUnknown = {8, 1, (byte) 0xf8, 1, 7};
    var unknown = access.decode(withUnknown);
    assertArrayEquals(withUnknown, unknown.encode());
    assertArrayEquals(withUnknown, unknown.encode());
    var tiny =
        new TruffleDataContracts.Access_truffledata$lossless$PrimitiveWrites(
                model(Limits.DEFAULT, 32, 1).type(plan.name()))
            .newBuilder()
            .set_i32(-1)
            .build();
    assertThrows(ContractViolation.class, tiny::encode);
    assertThrows(ContractViolation.class, tiny::encode);
    var flag =
        new TruffleDataContracts.Access_truffledata$lossless$PrimitiveFlag(
            model(Limits.DEFAULT, 32, 100).type("truffledata.lossless.PrimitiveFlag"));
    assertArrayEquals(new byte[] {8, 1}, flag.newBuilder().set_flag(true).build().encode());
    assertArrayEquals(new byte[0], flag.newBuilder().build().encode());
  }

  @Test
  void boundedOutputRejectsOverflowAndUnfinishedWrites() {
    byte[] target = new byte[1];
    var output = new GeneratedOutput(target);
    assertThrows(ContractViolation.class, () -> output.varint(128));
    assertArrayEquals(new byte[1], target);
    assertThrows(ContractViolation.class, output::finish);
    assertThrows(IllegalArgumentException.class, () -> output.fixed(1, 3));
    assertThrows(ContractViolation.class, () -> GeneratedOutput.utf8Length("\uD800"));
    assertThrows(ContractViolation.class, () -> GeneratedOutput.utf8Length("\uDC00"));
    assertThrows(ContractViolation.class, () -> GeneratedOutput.integer("not a number"));
    byte[] input = {1, 2, 3};
    var slice = DataArray.copyOfBytes(input, 1, 2);
    input[1] = 9;
    assertEquals(2L, slice.get(0));
    assertThrows(
        IndexOutOfBoundsException.class, () -> DataArray.copyOfBytes(input, 1, Integer.MAX_VALUE));
  }

  @Test
  void generatedStorageUsesDeclaredWidths() throws Exception {
    var type = TruffleDataContracts.Message_truffledata$lossless$Flat.class;
    assertEquals(int.class, type.getDeclaredField("f0").getType());
    assertEquals(long.class, type.getDeclaredField("f1").getType());
    assertEquals(int.class, type.getDeclaredField("f2").getType());
    assertEquals(float.class, type.getDeclaredField("f11").getType());
    assertEquals(double.class, type.getDeclaredField("f12").getType());
  }

  @Test
  void generatedBuildersValidateAndKeepSnapshotsIndependent() {
    var plan = model(Limits.DEFAULT, 32, 1000000).type("truffledata.lossless.Flat");
    var access = new TruffleDataContracts.Access_truffledata$lossless$Flat(plan);
    var builder = access.newBuilder().set_i32(123).set_text("hello €").set_selected(7);
    var first = builder.build();
    var second = builder.set_i32(456).set_selected_text("second").build();
    assertEquals(123, first.get_i32());
    assertEquals(456, second.get_i32());
    assertEquals(7, first.get_selected());
    assertEquals(0, second.get_selected());
    assertFalse(second.has(17));
    assertTrue(second.has(18));
    assertArrayEquals(
        plan.encode(plan.parseText("i32: 123 text: 'hello €' selected: 7")), first.encode());
    assertThrows(ContractViolation.class, () -> builder.set_i32(Long.MAX_VALUE));
    assertThrows(ContractViolation.class, () -> builder.set_u32(-1));
    assertThrows(ContractViolation.class, () -> builder.set_text("\uD800"));
    assertEquals("", builder.clear_text().build().get_text());
    var required =
        new TruffleDataContracts.Access_truffledata$lossless$FlatDefaults(
                model(Limits.DEFAULT, 32, 1000).type("truffledata.lossless.FlatDefaults"))
            .newBuilder();
    assertThrows(ContractViolation.class, required::build);
    assertThrows(ContractViolation.class, () -> required.set_status(999));
    assertEquals("hello", required.set_count(0).build().get_text());
    assertThrows(ContractViolation.class, () -> required.clear_count().build());
    var tiny =
        new TruffleDataContracts.Access_truffledata$lossless$Flat(
                model(new Limits(1024, 256, 262144, 2), 32, 1000).type(plan.name()))
            .newBuilder();
    assertThrows(ContractViolation.class, () -> tiny.set_text("long").build());
  }

  @Test
  void primitiveByteCopiesDoNotExposeStorage() {
    byte[] source = {1, 2, (byte) 255};
    var bytes = DataArray.copyOfBytes(source);
    byte[] output = new byte[5];
    bytes.copyBytesTo(output, 1);
    assertArrayEquals(new byte[] {0, 1, 2, (byte) 255, 0}, output);
    output[1] = 9;
    source[0] = 8;
    assertEquals(1L, bytes.get(0));
    assertThrows(IndexOutOfBoundsException.class, () -> bytes.copyBytesTo(output, 3));
    assertThrows(IndexOutOfBoundsException.class, () -> bytes.copyBytesTo(output, -1));
    assertThrows(
        ContractViolation.class, () -> new DataArray(new Object[] {1L}).copyBytesTo(output, 0));
  }

  @Test
  void scalarWireKindsAndOneofMatchOwnedCodec() throws Exception {
    var model = model(Limits.DEFAULT, 32, 1000000);
    var plan = model.type("truffledata.lossless.Flat");
    var access = new TruffleDataContracts.Access_truffledata$lossless$Flat(plan);
    var generic =
        plan.parseText(
            "i32: -123 i64: -9223372036854775808 u32: 4294967295 u64: 18446744073709551615 s32:"
                + " -123 s64: -456 f32: 4294967295 f64: 18446744073709551615 sf32: -789 sf64: -987"
                + " flag: true single: -0.0 real: 2.5 text: '€😀' blob: '\\000\\377' status: 123"
                + " present: 0 selected_text: 'last'");
    byte[] wire = plan.encode(generic);
    var actual = access.decode(wire);
    assertArrayEquals(wire, actual.encode());
    assertSame(plan, actual.plan());
    assertEquals(-123, access.get_i32(actual));
    var other =
        new TruffleDataContracts.Access_truffledata$lossless$Flat(
            model(Limits.DEFAULT, 32, 1000000).type(plan.name()));
    assertThrows(ContractViolation.class, () -> other.get_i32(actual));
    assertEquals(-123, actual.get_i32());
    assertEquals(Long.MIN_VALUE, actual.get_i64());
    assertEquals(4294967295L, actual.get_u32());
    assertEquals(-123, actual.get_s32());
    assertEquals(-456, actual.get_s64());
    assertEquals(-789, actual.get_sf32());
    assertEquals(-987, actual.get_sf64());
    assertEquals("€😀", actual.get_text());
    assertEquals(2, actual.getSize(14));
    assertEquals(Long.MIN_VALUE, Double.doubleToRawLongBits(actual.get_single()));
    for (int i = 0; i < plan.size(); i++) assertEquals(generic.has(i), actual.has(i));
    var data = DataLibrary.factory().getUncached();
    assertSame(plan.schema(), data.getSchema(actual));
    assertEquals(-123, data.readLong(actual, 0));
    assertEquals(2.5, data.readDouble(actual, 12));
    assertTrue(data.readBoolean(actual, 10));
    assertEquals("€😀", data.read(actual, 13));
    assertThrows(UnexpectedResultException.class, () -> data.readLong(actual, 13));
    assertThrows(UnexpectedResultException.class, () -> data.readDouble(actual, 0));
    assertThrows(UnexpectedResultException.class, () -> data.readBoolean(actual, 0));
    assertThrows(ContractViolation.class, () -> actual.getLong(13));
    assertThrows(ContractViolation.class, () -> actual.getDouble(0));
    assertThrows(ContractViolation.class, () -> actual.getBoolean(0));
    assertThrows(ContractViolation.class, () -> actual.get(-1));
    assertThrows(IndexOutOfBoundsException.class, () -> actual.has(64));
    byte[] switched = plan.encode(plan.parseText("selected: 7"));
    byte[] both = Arrays.copyOf(wire, wire.length + switched.length);
    System.arraycopy(switched, 0, both, wire.length, switched.length);
    var last = access.decode(both);
    assertEquals(7, last.get_selected());
    assertEquals("", last.get_selected_text());
    assertTrue(last.has(17));
    assertFalse(last.has(18));
    assertArrayEquals(plan.encode(plan.decode(both)), last.encode());
    var defaults = access.decode(new byte[0]);
    for (int i = 0; i < plan.size(); i++) assertFalse(defaults.has(i));
    assertArrayEquals(new byte[0], defaults.encode());
    assertThrows(ContractViolation.class, () -> defaults.getLong(3));
    assertThrows(UnexpectedResultException.class, () -> data.readLong(defaults, 3));
    var zero = access.decode(new byte[] {32, 0});
    assertEquals(java.math.BigDecimal.ZERO, ((ExactNumber) zero.get_u64()).decimal());
    assertFalse(zero.has(3));
    assertArrayEquals(new byte[0], zero.encode());
    var low = access.decode(new byte[] {32, 123});
    assertEquals(java.math.BigDecimal.valueOf(123), ((ExactNumber) low.get_u64()).decimal());
    assertArrayEquals(new byte[] {32, 123}, low.encode());
  }

  @Test
  void defaultsRequiredAndClosedEnums() {
    var plan = model(Limits.DEFAULT, 32, 1000).type("truffledata.lossless.FlatDefaults");
    var access = new TruffleDataContracts.Access_truffledata$lossless$FlatDefaults(plan);
    assertThrows(ContractViolation.class, () -> access.decode(new byte[0]));
    byte[] wire = {8, 0, 24, (byte) 231, 7}; // Unknown closed-enum value 999.
    var row = access.decode(wire);
    assertTrue(row.has(0));
    assertFalse(row.has(2));
    assertEquals(2, row.get_status());
    assertEquals("hello", row.get_text());
    assertEquals(2, row.get_blob().size());
    assertArrayEquals(wire, row.encode());
    assertArrayEquals(
        plan.encode(plan.decode(new byte[] {8, 7, 24, 1})),
        access.decode(new byte[] {8, 7, 24, 1}).encode());
    assertThrows(ContractViolation.class, () -> row.getDouble(0));
    assertThrows(ContractViolation.class, () -> row.getBoolean(0));
  }

  @Test
  void unknownWireBudgetsAndMalformedInput() {
    var plan = model(Limits.DEFAULT, 4, 1000).type("truffledata.lossless.Empty");
    var access = new TruffleDataContracts.Access_truffledata$lossless$Empty(plan);
    byte[] wire = {8, 1, 17, 0, 0, 0, 0, 0, 0, 0, 0, 26, 1, 9, 35, 8, 3, 36, 45, 0, 0, 0, 0};
    assertArrayEquals(wire, access.decode(wire).encode());
    byte[] encoded = access.decode(wire).encode();
    encoded[0] = 0;
    assertArrayEquals(wire, access.decode(wire).encode());
    assertThrows(ContractViolation.class, () -> access.decode(new byte[0]).get(0));
    assertThrows(ContractViolation.class, () -> access.decode(new byte[0]).getLong(0));
    for (byte[] invalid :
        List.of(
            new byte[] {0},
            new byte[] {8},
            new byte[] {17},
            new byte[] {26, 3, 1},
            new byte[] {35},
            new byte[] {35, 44},
            new byte[] {4},
            new byte[] {12},
            new byte[] {45},
            new byte[] {14},
            new byte[] {8, -1, -1, -1, -1, -1, -1, -1, -1, -1, 2},
            new byte[] {-1, -1, -1, -1, 127},
            new byte[] {26, -1, -1, -1, -1, -1, -1, -1, -1, -1, 1}))
      assertThrows(ContractViolation.class, () -> access.decode(invalid));
    var shallow = model(Limits.DEFAULT, 1, 1000).type(plan.name());
    assertThrows(
        ContractViolation.class,
        () ->
            new TruffleDataContracts.Access_truffledata$lossless$Empty(shallow)
                .decode(new byte[] {35, 36}));
    var small = model(new Limits(1024, 256, 262144, 1), 4, 1000).type(plan.name());
    assertThrows(
        ContractViolation.class,
        () ->
            new TruffleDataContracts.Access_truffledata$lossless$Empty(small)
                .decode(new byte[] {8, 1}));
    var shortWire = model(Limits.DEFAULT, 4, 0).type(plan.name());
    assertThrows(
        ContractViolation.class,
        () ->
            new TruffleDataContracts.Access_truffledata$lossless$Empty(shortWire)
                .decode(new byte[] {8, 1}));
    var input = new GeneratedInput(plan, new byte[0]);
    assertThrows(IllegalArgumentException.class, () -> input.retain(-1));
    assertThrows(ContractViolation.class, () -> input.fixed(3));
  }

  @Test
  void generatedUtf8AndPayloadLimits() {
    var plan = model(Limits.DEFAULT, 8, 1000).type("truffledata.lossless.Flat");
    var access = new TruffleDataContracts.Access_truffledata$lossless$Flat(plan);
    for (byte[] bytes :
        List.of(
            new byte[] {(byte) 0x80},
            new byte[] {(byte) 0xc0, (byte) 0x80},
            new byte[] {(byte) 0xe0, (byte) 0x80, (byte) 0x80},
            new byte[] {(byte) 0xed, (byte) 0xa0, (byte) 0x80},
            new byte[] {(byte) 0xf4, (byte) 0x90, (byte) 0x80, (byte) 0x80},
            new byte[] {(byte) 0xc2, 1},
            new byte[] {(byte) 0xf0, (byte) 0x90})) {
      byte[] wire = new byte[bytes.length + 2];
      wire[0] = 114;
      wire[1] = (byte) bytes.length;
      System.arraycopy(bytes, 0, wire, 2, bytes.length);
      assertThrows(ContractViolation.class, () -> access.decode(wire));
    }
    for (String text : List.of("", "ascii", "é", "中", "😀")) {
      byte[] wire = plan.encode(plan.newBuilder().set(13, text).build());
      assertEquals(text, access.decode(wire).get_text());
      assertArrayEquals(wire, access.decode(wire).encode());
    }
    var shortOutput =
        new TruffleDataContracts.Access_truffledata$lossless$Flat(
                model(Limits.DEFAULT, 8, 1).type(plan.name()))
            .newBuilder()
            .set_text("é")
            .build();
    assertThrows(ContractViolation.class, shortOutput::encode);
    var small = model(new Limits(1024, 256, 262144, 0), 8, 1000).type(plan.name());
    assertThrows(
        ContractViolation.class,
        () ->
            new TruffleDataContracts.Access_truffledata$lossless$Flat(small)
                .decode(new byte[] {114, 1, 65}));
  }

  @Test
  void typedReadsRejectOutOfRangeOrdinalsAsContractViolations() throws UnexpectedResultException {
    var plan = model(Limits.DEFAULT, 32, 1000000).type("truffledata.lossless.Flat");
    var access = new TruffleDataContracts.Access_truffledata$lossless$Flat(plan);
    var row = access.decode(plan.encode(plan.parseText("i32: -123 i64: 7 flag: true real: 2.5")));
    int size = plan.size();
    var data = DataLibrary.factory().getUncached();

    // The sibling `read` export already rejects invalid ordinals as ContractViolation; every typed
    // export must do the same instead of letting a raw ArrayIndexOutOfBoundsException escape from
    // the unchecked Schema.field(index) kind pre-check.
    for (int bad : new int[] {-1, size, size + 100}) {
      assertThrows(ContractViolation.class, () -> data.read(row, bad), "read " + bad);
      assertThrows(ContractViolation.class, () -> data.readLong(row, bad), "readLong " + bad);
      assertThrows(ContractViolation.class, () -> data.readDouble(row, bad), "readDouble " + bad);
      assertThrows(ContractViolation.class, () -> data.readBoolean(row, bad), "readBoolean " + bad);
    }

    // The generated direct accessors reject invalid ordinals the same way (no regression there).
    assertThrows(ContractViolation.class, () -> row.get(-1));
    assertThrows(ContractViolation.class, () -> row.get(size));
    assertThrows(IndexOutOfBoundsException.class, () -> row.has(size));

    // Read-node dispatch converts every library failure into ContractViolation. The `required`
    // specialization guard (Schema.requiredLong/...) must decline an out-of-range ordinal instead
    // of throwing, so the node falls through to its generic path and reports a contract violation.
    var root = new TypedReadRoot();
    for (int bad : new int[] {-1, size, size + 100}) {
      assertThrows(ContractViolation.class, () -> root.call(row, bad, 0), "node readLong " + bad);
      assertThrows(ContractViolation.class, () -> root.call(row, bad, 1), "node readDouble " + bad);
      assertThrows(
          ContractViolation.class, () -> root.call(row, bad, 2), "node readBoolean " + bad);
    }

    // The schema guards are total: out-of-range ordinals decline (false) instead of throwing, so a
    // throwing Truffle DSL guard never propagates past the read nodes.
    Schema schema = plan.schema();
    for (int bad : new int[] {-1, size, size + 100}) {
      assertFalse(schema.requiredLong(bad), "requiredLong " + bad);
      assertFalse(schema.requiredDouble(bad), "requiredDouble " + bad);
      assertFalse(schema.requiredBoolean(bad), "requiredBoolean " + bad);
    }

    // No regression: valid typed reads still work through both the library and the read nodes.
    // A fresh node keeps its specialization caches clear so the layout-bound fast path runs.
    var ok = new TypedReadRoot();
    assertEquals(-123L, data.readLong(row, 0));
    assertEquals(7L, data.readLong(row, 1));
    assertEquals(2.5, data.readDouble(row, 12));
    assertTrue(data.readBoolean(row, 10));
    assertEquals(-123L, ok.call(row, 0, 0));
    assertEquals(7L, ok.call(row, 1, 0));
    assertEquals(2.5, ok.call(row, 12, 1));
    assertTrue((boolean) ok.call(row, 10, 2));
  }

  /** Cached read-node dispatch driving long/double/boolean reads by ordinal and operation. */
  private static final class TypedReadRoot extends RootNode {
    @Child private ReadLongNode longs = ReadLongNode.create();
    @Child private ReadDoubleNode doubles = ReadDoubleNode.create();
    @Child private ReadBooleanNode booleans = ReadBooleanNode.create();

    TypedReadRoot() {
      super(null);
    }

    Object call(Object row, int ordinal, int operation) {
      return getCallTarget().call(row, ordinal, operation);
    }

    @Override
    public Object execute(VirtualFrame frame) {
      Object[] args = frame.getArguments();
      int ordinal = (int) args[1];
      return switch ((int) args[2]) {
        case 0 -> longs.execute(args[0], ordinal);
        case 1 -> doubles.execute(args[0], ordinal);
        default -> booleans.execute(args[0], ordinal);
      };
    }
  }
}
