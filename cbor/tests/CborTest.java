package dev.elide.truffledata.cbor;

import static org.junit.jupiter.api.Assertions.*;

import com.oracle.truffle.api.interop.InteropLibrary;
import dev.elide.truffledata.*;
import dev.elide.truffledata.truffle.TruffleData;
import java.math.BigInteger;
import java.util.*;
import org.junit.jupiter.api.Test;

class CborTest {
  private static byte[] hex(String text) {
    return HexFormat.of().parseHex(text);
  }

  @Test
  void kotlinxFixtures() throws Exception {
    // kotlinx-serialization-cbor-jvm 1.9.0, Cbor.Default with built-in serializers.
    // MapSerializer(String, ListSerializer(Int.nullable))
    var data = Map.of("a", List.of(1L, -2L, DataNull.INSTANCE, 100000L));
    byte[] wire = hex("bf61619f0121f61a000186a0ffff");
    assertEquals(data, Cbor.decode(wire));
    assertArrayEquals(wire, Cbor.encode(data));
    assertArrayEquals(
        hex("a16161840121f61a000186a0"), Cbor.encode(data, true, Cbor.Budget.DEFAULT));

    // ByteArraySerializer uses signed integers by default. @ByteString uses major type 2.
    byte[] signed = hex("9f00187f20387fff");
    assertArrayEquals(signed, Cbor.encode(List.of((byte) 0, (byte) 127, (byte) -1, (byte) -128)));
    assertEquals(List.of(0L, 127L, -1L, -128L), Cbor.decode(signed));
    assertArrayEquals(hex("44007fff80"), Cbor.encode(hex("007fff80")));

    // PairSerializer(String, Int)
    var plan =
        new CborPlan(
            Schema.of(
                new Field("first", Field.Kind.STRING, false, false),
                Field.integer("second", 32, true, false, false)));
    byte[] pair = hex("bf656669727374626869667365636f6e64182aff");
    assertArrayEquals(pair, plan.encode(new Object[] {"hi", 42}));
    var row = plan.decode(pair);
    assertEquals("hi", InteropLibrary.getUncached().readMember(TruffleData.guest(row), "first"));
    assertEquals(42L, Accessor.of(row, 1).readLong(row));
  }

  @Test
  void genericTreeUsesTheSharedGraphBridge() throws Exception {
    var wire = Cbor.encode(Map.of("samples", List.of(hex("ff"), DataNull.INSTANCE)));
    var graph = DataGraph.snapshot(Cbor.decode(wire));
    var interop = InteropLibrary.getUncached();
    Object samples = interop.readMember(TruffleData.guest(graph), "samples");
    assertEquals(255, interop.readArrayElement(interop.readArrayElement(samples, 0), 0));
    assertTrue(interop.isNull(interop.readArrayElement(samples, 1)));
  }

  @Test
  void numbers() {
    for (long n :
        new long[] {0, 23, 24, 255, 256, 65535, 65536, 0xffffffffL, 0x100000000L, Long.MAX_VALUE}) {
      assertEquals(n, Cbor.decode(Cbor.encode(n)));
      assertEquals(~n, Cbor.decode(Cbor.encode(~n)));
    }
    BigInteger upper = BigInteger.ONE.shiftLeft(64).subtract(BigInteger.ONE);
    assertEquals(upper, Cbor.decode(hex("1bffffffffffffffff")));
    assertArrayEquals(hex("3bffffffffffffffff"), Cbor.encode(upper.not()));
    assertEquals(upper.not(), Cbor.decode(hex("3bffffffffffffffff")));
    assertThrows(ContractViolation.class, () -> Cbor.encode(upper.add(BigInteger.ONE)));
    assertEquals(1.5f, Cbor.decode(hex("f93e00")));
    assertEquals(-0.0f, Cbor.decode(Cbor.encode(-0.0f)));
    assertEquals(Double.NEGATIVE_INFINITY, Cbor.decode(Cbor.encode(Double.NEGATIVE_INFINITY)));
    assertEquals(Double.NaN, Cbor.decode(Cbor.encode(Double.NaN)));
  }

  @Test
  void stringsAndTags() {
    assertEquals("a€", Cbor.decode(hex("7f616163e282acff")));
    assertArrayEquals(hex("010203"), (byte[]) Cbor.decode(hex("5f4101420203ff")));
    var value = new Cbor.Tagged(-1L, new Cbor.Tagged(0, "😀"));
    assertEquals(value, Cbor.decode(Cbor.encode(value)));
    var taggedKey = Map.of(new Cbor.Tagged(42, -1L), List.of(false, true));
    assertEquals(taggedKey, Cbor.decode(Cbor.encode(taggedKey)));
    assertSame(DataNull.INSTANCE, Cbor.decode(Cbor.encode(null)));
  }

  @Test
  void records() {
    var schema =
        Schema.of(
            Field.requiredLong("id"),
            new Field("name", Field.Kind.STRING, true, true),
            new Field("items", Field.Kind.ARRAY, false, true));
    var plan = new CborPlan(schema, Map.of("id", 1L), true, Limits.DEFAULT);
    byte[] encoded = plan.encode(new Object[] {7L, DataNull.INSTANCE, Missing.INSTANCE});
    assertArrayEquals(hex("bf0107646e616d65f6ff"), encoded);
    var row = plan.decode(encoded);
    assertSame(DataNull.INSTANCE, row.get(1));
    assertSame(Missing.INSTANCE, row.get(2));
    byte[] input =
        Cbor.encode(
            Map.of("id", 0, "ignored", List.of(1), "items", List.of(Map.of("x", hex("ff")))));
    var nested = plan.decode(input);
    Arrays.fill(input, (byte) 0);
    assertEquals(0L, nested.get(0));
    var child = (Batch.Row) ((OwnedArray) nested.get(2)).get(0);
    var bytes = (OwnedArray) child.get(0);
    assertTrue(bytes.isBytes());
    assertEquals(255L, bytes.get(0));
    assertArrayEquals(
        hex("bf0100656974656d739fbf617841ffffffff"),
        plan.encode(new Object[] {0L, Missing.INSTANCE, nested.get(2)}));
    assertThrows(
        ContractViolation.class,
        () -> new CborPlan(schema).decode(Cbor.encode(Map.of("id", 1, "extra", 2))));
    assertThrows(ContractViolation.class, () -> plan.decode(Cbor.encode(Map.of("id", 1, 1L, 2))));
    assertThrows(ContractViolation.class, () -> plan.decode(hex("a0")));
    assertThrows(ContractViolation.class, () -> plan.decode(hex("a101f6")));
    assertThrows(ContractViolation.class, () -> plan.decode(hex("a101f4")));
  }

  @Test
  void typedNumbers() {
    var element = Field.integer("item", 64, false, false, false);
    var floats =
        new Field("f", Field.Kind.FLOAT64, false, false, Constraints.NONE.withFloatBits(32));
    var array =
        new Field("n", Field.Kind.ARRAY, false, false, Constraints.NONE.withElement(element));
    var plan = new CborPlan(Schema.of(floats, array));
    var wire = hex("bf6166fa3fc00000616e9f011bffffffffffffffffffff");
    var row = plan.decode(wire);
    assertEquals(1.5d, row.get(0));
    var values = (OwnedArray) row.get(1);
    assertEquals(1, ((ExactNumber) values.get(0)).decimal().intValueExact());
    assertArrayEquals(wire, plan.encode(new Object[] {row.get(0), values}));
    assertThrows(
        ContractViolation.class, () -> plan.decode(Cbor.encode(Map.of("f", 1.1d, "n", List.of()))));
    assertThrows(
        ContractViolation.class,
        () -> plan.decode(Cbor.encode(Map.of("f", 1.5f, "n", List.of(-1)))));
  }

  @Test
  void truncatedDocumentsNeverReturnPartialResults() {
    var record = Map.of("data", List.of(new Cbor.Tagged(24, hex("010203")), "🙂", Long.MIN_VALUE));
    for (boolean definite : List.of(true, false)) {
      var wire = Cbor.encode(record, definite, Cbor.Budget.DEFAULT);
      for (int i = 0; i < wire.length; i++) {
        byte[] prefix = Arrays.copyOf(wire, i);
        assertThrows(ContractViolation.class, () -> Cbor.decode(prefix));
      }
      assertArrayEquals(wire, Cbor.encode(Cbor.decode(wire), definite, Cbor.Budget.DEFAULT));
    }
  }

  @Test
  void limitsAndFailedRecordsDoNotPoisonPlan() {
    var schema = Schema.of(new Field("field", Field.Kind.STRING, true, true));
    var plan = new CborPlan(schema, Map.of(), false, new Limits(1, 1, 1, 4));
    var first = plan.decode(Cbor.encode(Map.of("field", "ok")));
    assertThrows(ContractViolation.class, () -> plan.decode(Cbor.encode(Map.of("field", "big"))));
    assertThrows(ContractViolation.class, () -> plan.encode(new Object[] {"big"}));
    assertSame(Missing.INSTANCE, plan.decode(hex("a0")).get(0));
    assertSame(
        DataNull.INSTANCE, plan.decode(plan.encode(new Object[] {DataNull.INSTANCE})).get(0));
    assertEquals("ok", first.get(0));
  }

  @Test
  void invalidInputAndBudgets() {
    for (String s :
        List.of(
            "",
            "ff",
            "0000",
            "1c",
            "1f",
            "fc",
            "18",
            "9f",
            "bf00ff",
            "a100",
            "a20100180101",
            "5bffffffffffffffff",
            "7f4100ff",
            "5f5fffff",
            "61ff",
            "7f61c261a2ff",
            "c0",
            "82ff01")) {
      assertThrows(ContractViolation.class, () -> Cbor.decode(hex(s)), s);
    }
    assertThrows(ContractViolation.class, () -> Cbor.encode("\ud800"));
    assertThrows(ContractViolation.class, () -> Cbor.encode(Map.of(1, 0, 1L, 0)));
    var cyclic = new ArrayList<>();
    cyclic.add(cyclic);
    assertThrows(ContractViolation.class, () -> Cbor.encode(cyclic));
    for (var budget :
        List.of(
            new Cbor.Budget(1, 10, 10), new Cbor.Budget(10, 1, 10), new Cbor.Budget(10, 10, 0))) {
      assertThrows(ContractViolation.class, () -> Cbor.decode(hex("8101"), budget));
      assertThrows(ContractViolation.class, () -> Cbor.encode(List.of(1), true, budget));
    }
  }
}
