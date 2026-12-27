package dev.elide.truffledata.cbor;

import static kotlinx.serialization.builtins.BuiltinSerializersKt.*;
import static org.junit.jupiter.api.Assertions.*;

import dev.elide.truffledata.Field;
import dev.elide.truffledata.Schema;
import java.util.*;
import kotlin.Pair;
import kotlin.Unit;
import kotlin.jvm.internal.IntCompanionObject;
import kotlin.jvm.internal.StringCompanionObject;
import kotlinx.serialization.KSerializer;
import kotlinx.serialization.cbor.CborKt;
import org.junit.jupiter.api.Test;

/** Test the actual peer in both directions, including container and byte array options. */
class KotlinxTest {
  private static final KSerializer<String> TEXT = serializer(StringCompanionObject.INSTANCE);
  private static final KSerializer<Integer> INT = serializer(IntCompanionObject.INSTANCE);
  private static final kotlinx.serialization.cbor.Cbor DEFAULT =
      kotlinx.serialization.cbor.Cbor.Default;

  @Test
  void nullableListsAndUnicodeKeys() {
    var codec = MapSerializer(TEXT, ListSerializer(getNullable(INT)));
    var random = new Random(739);
    for (boolean definite : List.of(true, false)) {
      var peer =
          CborKt.Cbor(
              DEFAULT,
              config -> {
                config.setUseDefiniteLengthEncoding(definite);
                return Unit.INSTANCE;
              });
      for (int length : new int[] {0, 1, 23, 24, 255, 256, 1024}) {
        List<Integer> numbers = new ArrayList<>();
        for (int i = 0; i < length; i++) numbers.add(i % 7 == 0 ? null : random.nextInt());
        var expected = Map.of("café\u0000🌊", numbers);
        var input = peer.encodeToByteArray(codec, expected);
        var encoded = Cbor.encode(Cbor.decode(input), definite, Cbor.Budget.DEFAULT);
        assertArrayEquals(input, encoded);
        assertEquals(expected, peer.decodeFromByteArray(codec, encoded));
      }
    }
  }

  @Test
  void byteStringsAndSignedArrays() {
    var raw = new byte[256];
    for (int i = 0; i < raw.length; i++) raw[i] = (byte) i;
    for (boolean binary : List.of(true, false)) {
      var peer =
          CborKt.Cbor(
              DEFAULT,
              config -> {
                config.setAlwaysUseByteString(binary);
                return Unit.INSTANCE;
              });
      var codec = ByteArraySerializer();
      var wire = peer.encodeToByteArray(codec, raw);
      Object value = Cbor.decode(wire);
      if (binary) assertArrayEquals(raw, (byte[]) value);
      else {
        var signed = (List<?>) value;
        for (int i = 0; i < raw.length; i++) assertEquals((long) raw[i], signed.get(i));
      }
      assertArrayEquals(raw, peer.decodeFromByteArray(codec, Cbor.encode(value)));
    }
  }

  @Test
  void recordPlanReuse() {
    var codec = PairSerializer(TEXT, INT);
    var plan =
        new CborPlan(
            Schema.of(
                new Field("first", Field.Kind.STRING, false, false),
                Field.integer("second", 32, true, false, false)));
    for (int id : new int[] {Integer.MIN_VALUE, -1, 0, 1, Integer.MAX_VALUE}) {
      var pair = new Pair<>("row " + id, id);
      var row = plan.decode(DEFAULT.encodeToByteArray(codec, pair));
      assertEquals(pair.getFirst(), row.get(0));
      assertEquals((long) id, row.get(1));
      assertEquals(
          pair,
          DEFAULT.decodeFromByteArray(codec, plan.encode(new Object[] {pair.getFirst(), id})));
    }
  }
}
