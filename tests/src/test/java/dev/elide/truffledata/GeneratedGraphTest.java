package dev.elide.truffledata;

import static org.junit.jupiter.api.Assertions.*;

import com.google.protobuf.DescriptorProtos;
import com.google.protobuf.Descriptors;
import com.google.protobuf.DynamicMessage;
import dev.elide.truffledata.generated.TruffleDataContracts;
import dev.elide.truffledata.protobuf.*;
import java.io.ByteArrayOutputStream;
import java.nio.charset.StandardCharsets;
import java.nio.file.*;
import java.util.*;
import org.junit.jupiter.api.Test;

class GeneratedGraphTest {
  private static final String PREFIX = "truffledata.lossless.";

  private static ProtoPlan.Model model(Limits limits, int depth, int wire) {
    return TruffleDataContracts.create(null, limits, depth, wire);
  }

  private static ProtoPlan.Model model() {
    return model(Limits.DEFAULT, 32, 1000000);
  }

  @Test
  void reusableInputSizesRemainCorrectAcrossCanonicalizationAndWidePresence() {
    var plans = model();
    var plan = plans.type(PREFIX + "Sample");
    var access = new TruffleDataContracts.Access_truffledata$lossless$Sample(plan);
    for (byte[] wire :
        List.of(
            new byte[] {8, 0},
            new byte[] {8, (byte) 128, 0},
            new byte[] {8, -1, -1, -1, -1, 15},
            new byte[] {8, 1, 8, 2},
            new byte[] {8, 1, 8, 0},
            new byte[] {16, 0},
            new byte[] {32, 0},
            new byte[] {40, (byte) 129, (byte) 128, (byte) 128, (byte) 128, 16},
            new byte[] {80, 1, 90, 0},
            new byte[] {90, 2, 8, 1, 90, 3, 18, 1, 65},
            new byte[] {74, 2, 2, 4, 74, 1, 6},
            new byte[] {72, 2, 72, 4},
            new byte[] {74, 0},
            new byte[] {(byte) 178, 1, 2, 0, 1},
            new byte[] {18, 0},
            new byte[] {122, 0},
            new byte[] {26, 0},
            new byte[] {112, 2},
            new byte[] {112, 0},
            new byte[] {112, (byte) 128, 1},
            new byte[] {(byte) 248, 1, (byte) 129, 0},
            new byte[] {(byte) 136, 0, 1},
            region(8, new byte[] {8, 0}),
            region(8, new byte[] {18, 0}),
            region(7, new byte[] {10, 1, 97}))) {
      equivalent(plan, wire, access.decode(wire));
    }
    var sizing = plans.type(PREFIX + "WireSizing");
    var packedAccess = new TruffleDataContracts.Access_truffledata$lossless$WireSizing(sizing);
    for (byte[] wire :
        List.of(
            new byte[] {10, 3, 1, 2, 3},
            new byte[] {18, 0},
            new byte[] {18, 2, 0, 1},
            new byte[] {16, 1, 16, 0},
            new byte[] {18, 1, 2})) equivalent(sizing, wire, packedAccess.decode(wire));
    var wide = plans.type(PREFIX + "WideGraph");
    byte[] wire = wide.encode(wide.parseText("f33: 9 f34: 10 child {a: 7}"));
    var actual = new TruffleDataContracts.Access_truffledata$lossless$WideGraph(wide).decode(wire);
    equivalent(wide, wire, actual);
    assertTrue(actual.has(32));
    assertTrue(actual.has(33));
    assertTrue(actual.has(34));
    assertFalse(actual.has(31));
    assertEquals(9, actual.get_f33());
    assertEquals(10, actual.get_f34());
    var input =
        new GeneratedGraphInput(
            model(new Limits(1024, 256, Long.MAX_VALUE, 1000), 32, 1000).type(plan.name()),
            new byte[0]);
    assertTrue(input.encodedSizeReusable());
    input.discardEncodedSize();
    input.cells(Long.MAX_VALUE);
    input.cells(0);
    assertFalse(input.encodedSizeReusable());
    assertThrows(ContractViolation.class, () -> input.cells(1));
  }

  @Test
  void graphEncodingBudgetsCheckCanonicalExpansionAndReturnIndependentOutputs() {
    var full = model().type(PREFIX + "Sample");
    var access = new TruffleDataContracts.Access_truffledata$lossless$Sample(full);
    byte[] wire = full.encode(full.parseText("child {a: 3 b: '€😀'} numbers: [1,2]"));
    var row = access.decode(wire);
    byte[] first = row.encode();
    first[0] ^= 1;
    assertArrayEquals(wire, row.encode());
    // Five-byte INT32 -1 input is legal but needs ten bytes when encoded canonically.
    byte[] negative = {8, -1, -1, -1, -1, 15};
    var narrow = model(Limits.DEFAULT, 32, negative.length).type(full.name());
    var direct =
        new TruffleDataContracts.Access_truffledata$lossless$Sample(narrow).decode(negative);
    assertThrows(ContractViolation.class, direct::encode);
    assertThrows(ContractViolation.class, () -> narrow.encode(narrow.decode(negative)));
    byte[] nested = region(8, negative);
    var nestedPlan = model(Limits.DEFAULT, 32, nested.length).type(full.name());
    var child =
        new TruffleDataContracts.Access_truffledata$lossless$Sample(nestedPlan).decode(nested);
    assertThrows(ContractViolation.class, child::encode);
    byte[] packed = region(1, new byte[] {-1, -1, -1, -1, 15});
    var repeated = model(Limits.DEFAULT, 32, packed.length).type(PREFIX + "RepeatedScalars");
    var list =
        new TruffleDataContracts.Access_truffledata$lossless$RepeatedScalars(repeated)
            .decode(packed);
    assertThrows(ContractViolation.class, list::encode);
  }

  @Test
  void generatedModelsShareOnlyImmutableDefinitions() {
    var standard = model().type(PREFIX + "Sample");
    var restricted = model(Limits.DEFAULT, 1, 1).type(PREFIX + "Sample");
    assertSame(standard.definition(), restricted.definition());
    assertNotSame(standard, restricted);
    assertEquals(32, standard.maxDepth());
    assertEquals(1, restricted.maxDepth());
    byte[] wire = {8, 1};
    var reader = new TruffleDataContracts.Access_truffledata$lossless$Sample(standard);
    var limited = new TruffleDataContracts.Access_truffledata$lossless$Sample(restricted);
    var row = reader.decode(wire);
    assertThrows(ContractViolation.class, () -> limited.decode(wire));
    assertThrows(ContractViolation.class, () -> restricted.get(row, 0));
  }

  @Test
  void generatedGraphBindingChecksReachableContractsBeforeDecoding() {
    var root = model().type(PREFIX + "Sample");
    Map<String, ProtoPlan.Type> definitions = new LinkedHashMap<>();
    var pending = new ArrayDeque<ProtoPlan>();
    pending.add(root);
    while (!pending.isEmpty()) {
      var plan = pending.removeFirst();
      if (definitions.putIfAbsent(plan.name(), plan.definition()) != null) continue;
      for (int i = 0; i < plan.size(); i++)
        if (plan.field(i).kind().message()) pending.add(plan.nested(i));
    }
    var child = Objects.requireNonNull(definitions.get(PREFIX + "Sample.Child"));
    var fields = new ArrayList<>(child.fields());
    var f = fields.get(0);
    fields.set(
        0,
        new ProtoPlan.FieldPlan(
            f.name(),
            27,
            f.kind(),
            f.repeated(),
            f.map(),
            f.explicitPresence(),
            f.required(),
            f.packed(),
            f.oneof(),
            f.typeName(),
            f.enumType(),
            f.defaultValue(),
            f.jsonName()));
    definitions.put(child.name(), new ProtoPlan.Type(child.name(), child.mapEntry(), fields));
    var changed =
        new ProtoPlan.Model(null, List.copyOf(definitions.values()), Limits.DEFAULT, 32, 1000000)
            .type(root.name());
    assertTrue(changed.matchesDefinition(root.definition()));
    assertThrows(
        ContractViolation.class,
        () -> new TruffleDataContracts.Access_truffledata$lossless$Sample(changed));
    // The unchanged recursive graph is accepted and preserves shared child plan identity.
    var valid =
        new TruffleDataContracts.Access_truffledata$lossless$Sample(root)
            .decode(new byte[] {66, 0});
    assertSame(root.nested(7), ((ProtoAccess) valid.get_child()).plan());
  }

  @Test
  void concreteGraphStorageRetainsDeclaredScalarWidths() throws Exception {
    var type = TruffleDataContracts.Message_truffledata$lossless$Sample.class;
    assertEquals(int.class, type.getDeclaredField("f0").getType());
    assertEquals(int.class, type.getDeclaredField("f4").getType());
    assertEquals(float.class, type.getDeclaredField("f11").getType());
    assertEquals(double.class, type.getDeclaredField("f12").getType());
    assertEquals(long.class, type.getDeclaredField("f20").getType());
  }

  @Test
  void generatedAndGenericGraphDecodersAgreeOnDeterministicWireMutations() {
    var plans = model();
    var sample = plans.type(PREFIX + "Sample");
    var legacy = plans.type(PREFIX + "Legacy");
    var required = plans.type(PREFIX + "Required");
    var repeated = plans.type(PREFIX + "RepeatedScalars");
    record Decoder(
        ProtoPlan plan,
        java.util.function.Function<byte[], GeneratedMessage> decode,
        String text) {}
    var decoders =
        List.of(
            new Decoder(
                sample,
                new TruffleDataContracts.Access_truffledata$lossless$Sample(sample)::decode,
                "count: 7 child {a: 3 b: 'hello'} numbers: [-3,4,5] selected_child {a: 7} children"
                    + " {key: 'a' value {b: 'map'}} blobs: ['abc','def'] counts {key: 7 value: 9}"),
            new Decoder(
                legacy,
                new TruffleDataContracts.Access_truffledata$lossless$Legacy(legacy)::decode,
                "Old {value: 9} statuses: [FIRST,SECOND] states {key: 'a' value: MAP_ONE}"),
            new Decoder(
                required,
                new TruffleDataContracts.Access_truffledata$lossless$Required(required)::decode,
                "count: 3 child {count: 4 child {count: 5}}"),
            new Decoder(
                repeated,
                new TruffleDataContracts.Access_truffledata$lossless$RepeatedScalars(repeated)
                    ::decode,
                "i32: [-1,123] f32: [1,4294967295] single: [-0.0,1.5] text: ['€','abc'] blob:"
                    + " ['xyz']"));
    var random = new Random(0x6aaf);
    for (var decoder : decoders) {
      byte[] seed = decoder.plan().encode(decoder.plan().parseText(decoder.text()));
      for (int attempt = 0; attempt < 1024; attempt++) {
        byte[] wire = Arrays.copyOf(seed, random.nextInt(seed.length + 8));
        for (int edit = 0; edit < 1 + attempt % 3 && wire.length > 0; edit++)
          wire[random.nextInt(wire.length)] = (byte) random.nextInt(256);
        ProtoRow expected;
        try {
          expected = decoder.plan().decode(wire);
        } catch (ContractViolation invalid) {
          assertThrows(
              ContractViolation.class,
              () -> decoder.decode().apply(wire),
              decoder.plan().name() + " attempt " + attempt);
          continue;
        }
        assertArrayEquals(
            decoder.plan().encode(expected),
            decoder.decode().apply(wire).encode(),
            decoder.plan().name() + " attempt " + attempt);
      }
    }
  }

  private static byte[] concat(byte[]... parts) {
    var result = new ByteArrayOutputStream();
    for (byte[] part : parts) result.writeBytes(part);
    return result.toByteArray();
  }

  private static byte[] varint(long value) {
    var result = new ByteArrayOutputStream();
    do {
      int octet = (int) value & 127;
      value >>>= 7;
      result.write(value == 0 ? octet : octet | 128);
    } while (value != 0);
    return result.toByteArray();
  }

  private static byte[] region(int number, byte[] contents) {
    return concat(varint(((long) number << 3) | 2), varint(contents.length), contents);
  }

  private static Descriptors.Descriptor descriptor(String name) throws Exception {
    var path =
        Path.of(System.getenv("TEST_SRCDIR"), System.getenv("TEST_WORKSPACE"), "tests/native.pb");
    var files = DescriptorProtos.FileDescriptorSet.parseFrom(Files.readAllBytes(path));
    for (var file : files.getFileList())
      for (var message :
          Descriptors.FileDescriptor.buildFrom(file, new Descriptors.FileDescriptor[0])
              .getMessageTypes()) if (message.getFullName().equals(name)) return message;
    throw new AssertionError(name);
  }

  private static void equivalent(ProtoPlan plan, byte[] wire, GeneratedMessage actual) {
    var expected = plan.decode(wire);
    assertSame(plan, actual.plan());
    assertArrayEquals(plan.encode(expected), actual.encode());
    for (int i = 0; i < plan.size(); i++)
      assertEquals(expected.has(i), actual.has(i), "field " + i);
  }

  @Test
  void smallRepeatedFieldsKeepOrderOwnershipAndBudgetsWhenTheyGrow() {
    var plan = model().type(PREFIX + "ProjectedTree");
    var access = new TruffleDataContracts.Access_truffledata$lossless$ProjectedTree(plan);
    for (int count : new int[] {0, 1, 2, 3, 4, 8, 9, 32}) {
      var out = new ByteArrayOutputStream();
      for (int i = 1; i <= count; i++) {
        out.writeBytes(region(5, new byte[] {8, (byte) i}));
        byte number = (byte) (2 * i);
        out.writeBytes(i % 2 == 0 ? region(6, new byte[] {number}) : new byte[] {48, number});
        out.writeBytes(region(7, new byte[] {(byte) ('A' + i)}));
      }
      byte[] wire = out.toByteArray();
      var row = access.decode(wire);
      equivalent(plan, wire, row);
      assertEquals(count, row.get_children().size());
      assertEquals(count, row.get_numbers().size());
      assertEquals(count, row.get_texts().size());
      Arrays.fill(wire, (byte) 0);
      for (int i = 0; i < count; i++) {
        assertEquals(i + 1L, ((ProtoAccess) row.get_children().get(i)).getLong(0));
        assertEquals(i + 1L, row.get_numbers().get(i));
        assertEquals(Character.toString('B' + i), row.get_texts().get(i));
      }
    }
    var limits = new Limits(1024, 256, plan.size() + 2, 1024);
    var limited =
        new TruffleDataContracts.Access_truffledata$lossless$ProjectedTree(
            new ProtoPlan.Model(null, List.of(plan.definition()), limits, 8, 1000).type(plan.name()));
    assertDoesNotThrow(() -> limited.decode(region(6, new byte[] {2, 4})));
    assertThrows(ContractViolation.class, () -> limited.decode(region(6, new byte[] {2, 4, 6})));
    assertThrows(ContractViolation.class, () -> DataArray.of(new Object()));
    assertThrows(ContractViolation.class, () -> DataArray.of(1L, new Object()));
  }

  @Test
  void repeatedMessagesFinishIndependentlyAndSingularOccurrencesStillMerge() {
    var plan = model().type(PREFIX + "ProjectedTree");
    var access = new TruffleDataContracts.Access_truffledata$lossless$ProjectedTree(plan);
    byte[] first = concat(new byte[] {8, 1}, region(3, new byte[] {3, 4}), new byte[] {64, 2});
    byte[] second = region(2, new byte[] {65});
    byte[] nested =
        concat(region(4, first), region(4, second), region(5, first), region(5, second));
    byte[] wire = concat(region(5, nested), region(5, new byte[] {8, (byte) 128, 0}));
    var row = access.decode(wire);
    equivalent(plan, wire, row);
    byte[] encoded = row.encode();
    Arrays.fill(wire, (byte) 0);
    assertArrayEquals(encoded, row.encode());
    var parent =
        (TruffleDataContracts.Message_truffledata$lossless$ProjectedTree) row.get_children().get(0);
    var merged = (ProtoAccess) parent.get_child();
    assertEquals(1L, merged.getLong(0));
    assertEquals("A", merged.get(1));
    assertEquals("", ((ProtoAccess) parent.get_children().get(0)).get(1));
    assertEquals(0L, ((ProtoAccess) parent.get_children().get(1)).getLong(0));
    assertThrows(ContractViolation.class, () -> access.decode(region(5, new byte[] {12})));
    assertThrows(
        ContractViolation.class,
        () -> access.decode(concat(region(5, new byte[] {8}), new byte[] {8, 1})));
    var shallow =
        new TruffleDataContracts.Access_truffledata$lossless$ProjectedTree(
            model(Limits.DEFAULT, 2, 1000).type(plan.name()));
    assertThrows(ContractViolation.class, () -> shallow.decode(region(5, region(5, new byte[0]))));
    var limited =
        new TruffleDataContracts.Access_truffledata$lossless$ProjectedTree(
            model(new Limits(1024, 256, 262144, 2), 8, 1000).type(plan.name()));
    assertDoesNotThrow(() -> limited.decode(region(5, second)));
    assertThrows(
        ContractViolation.class,
        () -> limited.decode(concat(region(5, second), region(5, second))));
  }

  @Test
  void concreteGraphsMatchGenericAndStockAndOwnTheirStorage() throws Exception {
    var plan = model().type(PREFIX + "Sample");
    var access = new TruffleDataContracts.Access_truffledata$lossless$Sample(plan);
    var source =
        plan.parseText(
            "count: -5 explicit_count: 0 blob: '\\000\\377' status: 123"
                + " u32: 4294967295 u64: 18446744073709551615"
                + " children {key: 'a' value {a: 12 b: 'nested' child {b: 'leaf'}}}"
                + " child {a: 9 b: 'child'} numbers: [-2147483648,0,2147483647]"
                + " selected_child {a: 3} f: -0.0 d: 2.5 flag: true text: '€😀'"
                + " fixed32: 4294967295 fixed64: 18446744073709551615 sfixed32: -123"
                + " sfixed64: -456 sint64: -789 int64: -9223372036854775808"
                + " statuses: [READY,123] blobs: ['one','two']"
                + " counts {key: 18446744073709551615 value: 1} custom_value: 42");
    byte[] wire = plan.encode(source);
    var result = access.decode(wire);
    equivalent(plan, wire, result);
    var descriptor = descriptor(plan.name());
    assertEquals(
        DynamicMessage.parseFrom(descriptor, wire),
        DynamicMessage.parseFrom(descriptor, result.encode()));
    assertEquals(-5, result.get_count());
    var child = (TruffleDataContracts.Message_truffledata$lossless$Sample$Child) result.get_child();
    assertEquals("child", child.get_b());
    var data = DataLibrary.factory().getUncached();
    assertEquals(-5, data.readLong(result, 0));
    assertEquals(2.5, data.readDouble(result, 12));
    assertTrue(data.readBoolean(result, 13));
    assertSame(plan.schema(), data.getSchema(result));
    assertSame(child, access.get_child(result));
    byte[] snapshot = result.encode();
    Arrays.fill(wire, (byte) 0);
    assertArrayEquals(snapshot, result.encode());
    assertEquals(0L, result.get_blob().get(0));
    assertThrows(ContractViolation.class, () -> result.getLong(14));
    assertThrows(ContractViolation.class, () -> result.getDouble(0));
    assertThrows(ContractViolation.class, () -> result.getBoolean(0));
    assertThrows(ContractViolation.class, () -> result.get(-1));
    var other =
        new TruffleDataContracts.Access_truffledata$lossless$Sample(model().type(plan.name()));
    assertThrows(ContractViolation.class, () -> other.get_count(result));
    equivalent(plan, new byte[0], access.decode(new byte[0]));
  }

  @Test
  void repeatedScalarKindsAcceptPackedAndUnpackedSegments() throws Exception {
    var plan = model().type(PREFIX + "RepeatedScalars");
    var access = new TruffleDataContracts.Access_truffledata$lossless$RepeatedScalars(plan);
    var source =
        plan.parseText(
            "i32: [-1,2147483647] i64: [-9223372036854775808,1]"
                + " u32: [0,4294967295] u64: [0,18446744073709551615] s32: [-123,456]"
                + " s64: [-9223372036854775808,9223372036854775807] f32: [0,4294967295]"
                + " f64: [0,18446744073709551615] sf32: [-2147483648,1]"
                + " sf64: [-9223372036854775808,1] flag: [true,false] single: [-0.0,1.5]"
                + " real: [-0.0,2.5] text: ['','€😀'] blob: ['','\\000\\377']");
    byte[] packed = plan.encode(source);
    byte[] unpacked = concat(new byte[] {8}, varint(-7), new byte[] {13, 1, 0, 0, 0});
    // A wrong wire kind for a known field remains an unknown field.
    byte[] both = concat(packed, unpacked, packed);
    var actual = access.decode(both);
    equivalent(plan, both, actual);
    assertEquals(5, actual.get_i32().size());
    assertEquals(4, actual.get_text().size());
    assertEquals(4, actual.get_blob().size());
    var descriptor = descriptor(plan.name());
    assertEquals(
        DynamicMessage.parseFrom(descriptor, both),
        DynamicMessage.parseFrom(descriptor, actual.encode()));
    for (byte[] malformed :
        List.of(
            region(7, new byte[] {1}),
            region(8, new byte[] {1}),
            region(1, new byte[] {(byte) 128}),
            region(14, new byte[] {(byte) 0x80})))
      assertThrows(ContractViolation.class, () -> access.decode(malformed));
  }

  @Test
  void singularMessagesMergeAndOneofSwitchesDiscardPriorStates() {
    var plan = model().type(PREFIX + "Sample");
    var access = new TruffleDataContracts.Access_truffledata$lossless$Sample(plan);
    byte[] first = plan.encode(plan.parseText("child {a: 3} selected_child {a: 7} numbers: [1,2]"));
    byte[] second =
        plan.encode(plan.parseText("child {b: 'merged'} selected_child {b: 'same'} numbers: [3]"));
    var merged = access.decode(concat(first, second));
    equivalent(plan, concat(first, second), merged);
    var child = (ProtoAccess) merged.get_child();
    assertEquals(3L, child.get(0));
    assertEquals("merged", child.get(1));
    var selected = (ProtoAccess) merged.get_selected_child();
    assertEquals(7L, selected.get(0));
    assertEquals("same", selected.get(1));
    byte[] switched = concat(first, plan.encode(plan.parseText("selected: 8")), second);
    var last = access.decode(switched);
    equivalent(plan, switched, last);
    assertEquals(0L, ((ProtoAccess) last.get_selected_child()).get(0));
    assertFalse(last.has(9));
    byte[] unpacked = {72, 2, 72, 4};
    equivalent(plan, unpacked, access.decode(unpacked));
    assertEquals(2, access.decode(unpacked).get_numbers().size());
  }

  @Test
  void groupsRequiredFieldsAndClosedEnumsPreserveUnknowns() {
    var plans = model();
    var legacy = plans.type(PREFIX + "Legacy");
    var access = new TruffleDataContracts.Access_truffledata$lossless$Legacy(legacy);
    byte[] wire =
        concat(
            legacy.encode(legacy.parseText("Old {value: 3} states {key: 'a' value: MAP_ONE}")),
            new byte[] {34, 4, 1, (byte) 231, 7, 2, 24, (byte) 231, 7},
            region(9, new byte[] {10, 1, 98, 16, (byte) 231, 7}),
            new byte[] {(byte) 0xf8, 1, 9, (byte) 0xa3, 1, 8, 1, (byte) 0xa4, 1});
    var result = access.decode(wire);
    equivalent(legacy, wire, result);
    assertEquals(2, result.get_statuses().size());
    assertEquals(1, result.get_states().size());
    assertEquals(42, result.get_count());
    assertEquals("hello", result.get_text());
    assertEquals(2, result.get_status());
    for (byte[] bad :
        List.of(new byte[] {59}, new byte[] {59, 68}, new byte[] {60}, new byte[] {59, 64}))
      assertThrows(ContractViolation.class, () -> access.decode(bad));
    var required = plans.type(PREFIX + "Required");
    var requiredAccess = new TruffleDataContracts.Access_truffledata$lossless$Required(required);
    byte[] split = {8, 1, 18, 2, 18, 0, 18, 2, 8, 2, 18, 4, 18, 2, 8, 3};
    equivalent(required, split, requiredAccess.decode(split));
    assertThrows(ContractViolation.class, () -> requiredAccess.decode(new byte[0]));
    assertThrows(ContractViolation.class, () -> requiredAccess.decode(new byte[] {8, 1, 18, 0}));
  }

  @Test
  void closedEnumMapEntryWithDuplicateValueOccurrencesSticksRejectionAndRoundTripsStably()
      throws Exception {
    var plans = model();
    var legacy = plans.type(PREFIX + "Legacy");
    var access = new TruffleDataContracts.Access_truffledata$lossless$Legacy(legacy);
    var descriptor = descriptor(legacy.name());
    // A single map entry with key "a" whose value field (field 2, closed enum MapStatus) appears
    // twice: an out-of-set value 9 first, then a valid MAP_ONE=1. Wire-legal last-occurrence-wins
    // merging; the sticky rejection flag must orphan the whole entry so the round trip is stable.
    byte[] invalidThenValid = {74, 7, 10, 1, 97, 16, 9, 16, 1};
    var result = access.decode(invalidThenValid);
    equivalent(legacy, invalidThenValid, result);
    // The entry is orphaned: the map is empty and the whole entry is preserved as unknown bytes.
    assertEquals(0, result.get_states().size());
    assertTrue(result.hasUnknownFields());
    assertEquals(invalidThenValid.length, result.unknownFieldByteCount());
    // Re-encoding is byte-identical to the original wire (stable).
    assertArrayEquals(invalidThenValid, result.encode());
    // Re-decoding the re-encoded bytes produces the same result (idempotent round trip).
    var redecoded = access.decode(result.encode());
    assertEquals(0, redecoded.get_states().size());
    assertArrayEquals(result.encode(), redecoded.encode());
    // protobuf-java parses both the original and re-encoded bytes to the same stable result.
    assertEquals(
        DynamicMessage.parseFrom(descriptor, invalidThenValid),
        DynamicMessage.parseFrom(descriptor, result.encode()));
    // The reverse order (valid first, invalid second) is also orphaned by the sticky flag.
    byte[] validThenInvalid = {74, 7, 10, 1, 97, 16, 1, 16, 9};
    var reverse = access.decode(validThenInvalid);
    equivalent(legacy, validThenInvalid, reverse);
    assertEquals(0, reverse.get_states().size());
    assertTrue(reverse.hasUnknownFields());
    assertArrayEquals(validThenInvalid, reverse.encode());
    assertArrayEquals(reverse.encode(), access.decode(reverse.encode()).encode());
    assertEquals(
        DynamicMessage.parseFrom(descriptor, validThenInvalid),
        DynamicMessage.parseFrom(descriptor, reverse.encode()));
    // Two valid occurrences: last-occurrence-wins, entry accepted (no regression). Encode
    // normalizes duplicate value occurrences to a single declared value (7 bytes, not 9).
    byte[] twoValid = {74, 7, 10, 1, 97, 16, 1, 16, 1};
    byte[] twoValidNormalized = {74, 5, 10, 1, 97, 16, 1};
    var accepted = access.decode(twoValid);
    equivalent(legacy, twoValid, accepted);
    assertEquals(1, accepted.get_states().size());
    assertFalse(accepted.hasUnknownFields());
    assertArrayEquals(twoValidNormalized, accepted.encode());
    assertArrayEquals(accepted.encode(), access.decode(accepted.encode()).encode());
    // Two invalid occurrences: entry orphaned (no regression).
    byte[] twoInvalid = {74, 7, 10, 1, 97, 16, 9, 16, 9};
    var bothRejected = access.decode(twoInvalid);
    equivalent(legacy, twoInvalid, bothRejected);
    assertEquals(0, bothRejected.get_states().size());
    assertTrue(bothRejected.hasUnknownFields());
    assertArrayEquals(twoInvalid, bothRejected.encode());
  }

  @Test
  void mapsUseLastValueAndIntegerValueEqualityAndDefaultMessageValues() {
    var plan = model().type(PREFIX + "Sample");
    var access = new TruffleDataContracts.Access_truffledata$lossless$Sample(plan);
    byte[] first =
        plan.encode(
            plan.parseText(
                "children {key: 'k' value {a: 1}} counts {key: 18446744073709551615 value: 1}"));
    byte[] second =
        plan.encode(
            plan.parseText(
                "children {key: 'k' value {b: 'last'}} counts {key: 18446744073709551615 value:"
                    + " 2}"));
    byte[] wire = concat(first, second, region(7, new byte[] {10, 1, 122}));
    var result = access.decode(wire);
    equivalent(plan, wire, result);
    assertEquals(1, result.get_counts().size());
    assertEquals(2L, ((ProtoAccess) result.get_counts().get(0)).get(1));
    assertEquals(2, result.get_children().size());
    var entry = (ProtoAccess) result.get_children().get(0);
    assertEquals("last", ((ProtoAccess) entry.get(1)).get(1));
    assertEquals(0L, ((ProtoAccess) entry.get(1)).get(0));
    assertInstanceOf(GeneratedMessage.class, ((ProtoAccess) result.get_children().get(1)).get(1));
    var shallow = model(Limits.DEFAULT, 2, 1000).type(plan.name());
    assertThrows(
        ContractViolation.class,
        () ->
            new TruffleDataContracts.Access_truffledata$lossless$Sample(shallow)
                .decode(region(7, new byte[] {10, 1, 122})));
  }

  @Test
  void parsedAndRetainedBudgetsIncludeDefaultsDiscardedValuesAndUnknowns() {
    var plans = model(new Limits(1024, 256, 262144, 17), 8, 1000);
    var plan = plans.type(PREFIX + "DefaultGraph");
    var access = new TruffleDataContracts.Access_truffledata$lossless$DefaultGraph(plan);
    // Absent root default is eight bytes; absent child default adds ten despite no string input.
    assertEquals("root", access.decode(new byte[0]).get_text());
    assertThrows(ContractViolation.class, () -> access.decode(new byte[] {10, 2, 8, 1}));
    var exact =
        new TruffleDataContracts.Access_truffledata$lossless$DefaultGraph(
            model(new Limits(1024, 256, 262144, 18), 8, 1000).type(plan.name()));
    assertEquals(
        "hello", ((ProtoAccess) exact.decode(new byte[] {10, 2, 8, 1}).get_child()).get(1));
    assertThrows(
        ContractViolation.class, () -> exact.decode(new byte[] {18, 2, 8, 1, 18, 2, 8, 2}));
    // Leave room for the complete fixture descriptor graph; the payload alone exceeds maxCells.
    var bytesPlan = model(new Limits(1024, 256, 256, 1000), 8, 1000).type(PREFIX + "Sample");
    var bytesAccess = new TruffleDataContracts.Access_truffledata$lossless$Sample(bytesPlan);
    assertThrows(ContractViolation.class, () -> bytesAccess.decode(region(3, new byte[257])));
    byte[] oneof =
        concat(
            region(11, region(2, new byte[8])),
            new byte[] {80, 1},
            region(11, region(2, new byte[8])));
    var sample =
        new TruffleDataContracts.Access_truffledata$lossless$Sample(plans.type(PREFIX + "Sample"));
    assertThrows(ContractViolation.class, () -> sample.decode(oneof));
    assertThrows(
        ContractViolation.class,
        () ->
            sample.decode(
                concat(new byte[] {80, 1}, new byte[] {(byte) 0xfa, 1, 16}, new byte[16])));
    var shallow =
        new TruffleDataContracts.Access_truffledata$lossless$Sample(
            model(Limits.DEFAULT, 1, 1000).type(PREFIX + "Sample"));
    assertThrows(ContractViolation.class, () -> shallow.decode(new byte[] {66, 0}));
    assertThrows(
        ContractViolation.class, () -> shallow.decode(new byte[] {(byte) 0xa3, 1, (byte) 0xa4, 1}));
    var shortWire =
        new TruffleDataContracts.Access_truffledata$lossless$Sample(
            model(Limits.DEFAULT, 8, 1).type(PREFIX + "Sample"));
    assertThrows(ContractViolation.class, () -> shortWire.decode(new byte[] {8, 1}));
    assertThrows(ContractViolation.class, () -> bytesAccess.decode(region(9, new byte[256])));
    var defaultBytes =
        new TruffleDataContracts.Access_truffledata$lossless$DefaultGraph(
            model(new Limits(1024, 256, 256, 1000), 8, 1000).type(PREFIX + "DefaultGraph"));
    byte[][] entries = new byte[32][];
    Arrays.fill(entries, new byte[] {18, 2, 8, 1});
    // Parsing fits 256 cells. Retained defaults bring 31 entries to 251 cells, and 32 to 259.
    assertDoesNotThrow(() -> defaultBytes.decode(concat(Arrays.copyOf(entries, 31))));
    assertThrows(ContractViolation.class, () -> defaultBytes.decode(concat(entries)));
  }

  @Test
  void generatedVarintsRespectRegionLimitsAndReusableSizes() {
    var plan = model().type(PREFIX + "Sample");
    for (long value : new long[] {0, 1, 127, 128, 16384, Long.MAX_VALUE, Long.MIN_VALUE, -1}) {
      byte[] wire = varint(value);
      var input = new GeneratedGraphInput(plan, wire);
      assertEquals(value, input.varint());
      assertEquals(wire.length, input.position());
      assertTrue(input.encodedSizeReusable());
      for (int end = 0; end < wire.length; end++) {
        var shortInput = new GeneratedGraphInput(plan, wire);
        shortInput.limit(end);
        assertThrows(ContractViolation.class, shortInput::varint);
        assertEquals(end, shortInput.position());
      }
    }
    var padded = new GeneratedGraphInput(plan, new byte[] {(byte) 0x81, 0, 0});
    assertEquals(1, padded.varint());
    assertEquals(0, padded.varint());
    assertFalse(padded.encodedSizeReusable());
  }

  @Test
  void graphTagsAndLengthsStayWithinTheCurrentRegion() {
    var plan = model().type(PREFIX + "Sample");
    for (long tag : new long[] {8, 125, 128, 16384, 0xfffffffdL}) {
      var input = new GeneratedGraphInput(plan, varint(tag));
      assertEquals((int) tag, input.tag());
      assertTrue(input.encodedSizeReusable());
    }
    for (long tag : new long[] {0, 7, 14, 127, 134, 0x100000008L, -1}) {
      var input = new GeneratedGraphInput(plan, varint(tag));
      assertThrows(ContractViolation.class, input::tag);
    }
    for (int size : new int[] {0, 1, 127, 128, 16384}) {
      byte[] wire = concat(varint(size), new byte[size]);
      assertEquals(wire.length, new GeneratedGraphInput(plan, wire).end());
      var shortInput = new GeneratedGraphInput(plan, wire);
      shortInput.limit(wire.length - 1);
      assertThrows(ContractViolation.class, shortInput::end);
    }
    for (int end : new int[] {0, 1}) {
      var input = new GeneratedGraphInput(plan, new byte[] {(byte) 0x88, 0});
      input.limit(end);
      assertThrows(ContractViolation.class, input::tag);
      assertEquals(end, input.position());
      assertThrows(ContractViolation.class, input::end);
    }
    var padded = new GeneratedGraphInput(plan, new byte[] {(byte) 0x8a, 0, (byte) 0x80, 0});
    assertEquals(10, padded.tag());
    assertFalse(padded.encodedSizeReusable());
    assertEquals(4, padded.end());
  }

  @Test
  void generatedTextChecksEveryByteAcrossWordBoundaries() {
    var access =
        new TruffleDataContracts.Access_truffledata$lossless$Sample(
            model().type(PREFIX + "Sample"));
    for (int size : new int[] {0, 1, 7, 8, 9, 31, 32, 33, 127, 128, 4096}) {
      String text = "a".repeat(size);
      byte[] wire = region(15, text.getBytes(StandardCharsets.UTF_8));
      assertEquals(text, access.decode(wire).get_text());
    }
    String mixed = "a".repeat(31) + "😀λ€" + "z".repeat(32);
    byte[] field = region(15, mixed.getBytes(StandardCharsets.UTF_8));
    for (int i = 0; i < 8; i++) {
      byte[] pad = region(3, new byte[i]); // Move the text start through all eight alignments.
      assertEquals(mixed, access.decode(concat(pad, field)).get_text());
      byte[] bad = new byte[64];
      bad[32 + i] = (byte) 0x80;
      assertThrows(ContractViolation.class, () -> access.decode(region(15, bad)));
    }
    // A continuation byte in the following tag cannot complete a truncated scalar.
    byte[] truncated = region(15, concat(new byte[31], new byte[] {(byte) 0xc2}));
    byte[] next = {(byte) 0xa0, 1, 1};
    assertThrows(ContractViolation.class, () -> access.decode(concat(truncated, next)));
  }

  @Test
  void generatedBulkTextRequiresAnEntireAsciiField() {
    var plan = model().type(PREFIX + "Sample");
    for (int size : new int[] {127, 128, 129, 159, 160, 257, 4096, 4099}) {
      String text = "0123456789ab\0def".repeat((size + 15) / 16).substring(0, size);
      byte[] payload = text.getBytes(StandardCharsets.UTF_8);
      byte[] wire = concat(varint(size), payload, new byte[] {(byte) 0xff});
      var cursor = new GeneratedGraphInput(plan, wire);
      String value = cursor.string();
      assertEquals(wire.length - 1, cursor.position());
      assertEquals(text, value);
      assertEquals(text, new GeneratedInput(plan, wire).string());
      for (int offset : new int[] {0, 7, 8, 31, 32, size - 9, size - 2, size - 1}) {
        int index = wire.length - 1 - size + offset;
        wire[index] = (byte) 0x80;
        assertThrows(ContractViolation.class, () -> new GeneratedGraphInput(plan, wire).string());
        assertThrows(ContractViolation.class, () -> new GeneratedInput(plan, wire).string());
        wire[index] = payload[offset];
      }
      Arrays.fill(wire, (byte) 0);
      assertEquals(text, value);
      for (String mixed : List.of(text.substring(2) + "λ", text.substring(3) + "\ufffd")) {
        byte[] late = concat(varint(size), mixed.getBytes(StandardCharsets.UTF_8));
        assertEquals(mixed, new GeneratedGraphInput(plan, late).string());
        assertEquals(mixed, new GeneratedInput(plan, late).string());
      }
    }
  }

  @Test
  void generatedTextDistinguishesLiteralReplacementFromMalformedInput() {
    var plan = model().type(PREFIX + "Sample");
    String literal = "x\ufffd😀";
    byte[] bytes = literal.getBytes(StandardCharsets.UTF_8);
    byte[] wire = concat(varint(bytes.length), bytes);
    assertEquals(literal, new GeneratedInput(plan, wire).string());
    assertEquals(literal, new GeneratedGraphInput(plan, wire).string());
    for (byte[] suffix :
        List.of(
            new byte[] {(byte) 0xff},
            new byte[] {(byte) 0xc0, (byte) 0x80},
            new byte[] {(byte) 0xed, (byte) 0xa0, (byte) 0x80},
            new byte[] {(byte) 0xf0, (byte) 0x90})) {
      byte[] bad = concat(varint(bytes.length + suffix.length), bytes, suffix);
      assertThrows(ContractViolation.class, () -> new GeneratedInput(plan, bad).string());
      assertThrows(ContractViolation.class, () -> new GeneratedGraphInput(plan, bad).string());
    }
    var tight =
        model(new Limits(1024, 256, 262144, 2L * literal.length()), 8, 1000)
            .type(PREFIX + "Sample");
    byte[] pair = concat(wire, wire);
    var flat = new GeneratedInput(tight, pair);
    var graph = new GeneratedGraphInput(tight, pair);
    assertEquals(literal, flat.string());
    assertEquals(literal, graph.string());
    assertThrows(ContractViolation.class, flat::string);
    assertThrows(ContractViolation.class, graph::string);
  }

  @Test
  void repeatedUnicodeBlocksMustMatchAcrossTheEntireField() {
    var plan = model().type(PREFIX + "Sample");
    for (int repetitions : new int[] {16, 17, 31, 32}) {
      String text = "x中😀".repeat(repetitions);
      byte[] payload = text.getBytes(StandardCharsets.UTF_8);
      byte[] wire = concat(varint(payload.length), payload);
      assertEquals(text, new GeneratedGraphInput(plan, wire).string());
      wire[wire.length - 1] = (byte) 0xff;
      assertThrows(ContractViolation.class, () -> new GeneratedGraphInput(plan, wire).string());
    }
    for (String block : List.of("é", "中", "😀", "xλ\ufffd", "α" + "b".repeat(62))) {
      String repeated = block.repeat(300);
      byte[] payload = repeated.getBytes(StandardCharsets.UTF_8);
      byte[] wire = concat(varint(payload.length), payload);
      String original = new GeneratedInput(plan, wire).string();
      assertEquals(repeated, original);
      assertEquals(repeated, new GeneratedGraphInput(plan, wire).string());
      // A matching prefix is insufficient. A late change can be valid or malformed.
      wire[wire.length - 1] ^= 1;
      String changed = new String(wire, wire.length - payload.length, payload.length,
          StandardCharsets.UTF_8);
      assertNotEquals(original, changed);
      assertEquals(changed, new GeneratedGraphInput(plan, wire).string());
      wire[wire.length - 1] = (byte) 0xff;
      assertThrows(ContractViolation.class, () -> new GeneratedInput(plan, wire).string());
      assertEquals(repeated, original);
    }
    byte[] bad = new byte[1024];
    Arrays.fill(bad, (byte) 0x80);
    byte[] wire = concat(varint(bad.length), bad);
    assertThrows(ContractViolation.class, () -> new GeneratedGraphInput(plan, wire).string());
  }

  @Test
  void generatedMixedWidthsValidateEachScalarAndCountTheActualTail() {
    var plan = model().type(PREFIX + "Sample");
    // Each group has widths 1, 3, 4. Vary the values on both sides of scalar boundaries.
    var groups = new StringBuilder();
    for (int i = 0; i < 128; i++) {
      groups.append((char) i);
      groups.appendCodePoint((i % 2 == 0 ? 0xd700 : 0x800) + i);
      groups.appendCodePoint((i % 2 == 0 ? 0x10ff00 : 0x10000) + i);
    }
    // Eight bytes can also hold five UTF-16 units. A partial group may end the field.
    for (String tail : List.of("", "😀éab", "λ中")) {
      String text = groups.toString() + tail;
      byte[] payload = text.getBytes(StandardCharsets.UTF_8);
      byte[] wire = concat(varint(payload.length), payload);
      assertEquals(text, new GeneratedInput(plan, wire).string());
      assertEquals(text, new GeneratedGraphInput(plan, wire).string());
      long bytes = 2L * text.length();
      var exact = model(new Limits(1024, 256, 262144, bytes), 8, 2048).type(plan.name());
      var shortPlan = model(new Limits(1024, 256, 262144, bytes - 1), 8, 2048).type(plan.name());
      assertEquals(text, new GeneratedGraphInput(exact, wire).string());
      assertThrows(ContractViolation.class, () -> new GeneratedInput(shortPlan, wire).string());
    }
    // Keep every lead and continuation mask intact. Corrupt only the second byte of
    // ED, F4, E0 and F0 inside the run to encode a surrogate, overflow or overlong scalar.
    byte[] payload = groups.toString().getBytes(StandardCharsets.UTF_8);
    byte[] size = varint(payload.length);
    for (int[] change : new int[][] {{2, 0xa0}, {5, 0x90}, {10, 0x9f}, {13, 0x8f}}) {
      byte[] wire = concat(size, payload);
      wire[size.length + 96 * 8 + change[0]] = (byte) change[1];
      assertThrows(ContractViolation.class, () -> new GeneratedInput(plan, wire).string());
      assertThrows(ContractViolation.class, () -> new GeneratedGraphInput(plan, wire).string());
    }
  }

  @Test
  void longTextHandlesAllFourByteLayoutsAndLateChanges() {
    var plan = model().type(PREFIX + "Sample");
    StringBuilder text = new StringBuilder();
    for (int i = 0; i < 64; i++) {
      text.append((char) (0x80 + i)).append((char) (0x7ff - i));
      text.append((char) (0x800 + i)).append((char) i);
      text.append((char) (127 - i)).append('\ufffd');
      text.appendCodePoint(0x10ffff - i);
    }
    // Preserve a valid suffix even when an interior group changes the UTF-16 count.
    for (String middle : List.of("", "abcd", "éab", "aéé中", "é中中")) {
      String value = text.substring(0, 480) + middle + text.substring(480);
      byte[] bytes = value.getBytes(StandardCharsets.UTF_8);
      byte[] wire = concat(varint(bytes.length), bytes);
      assertEquals(value, new GeneratedGraphInput(plan, wire).string());
      String decoded = new GeneratedInput(plan, wire).string();
      Arrays.fill(wire, (byte) 0);
      assertEquals(value, decoded);
    }
    byte[] bytes = text.toString().getBytes(StandardCharsets.UTF_8);
    for (int offset : new int[] {0, 2, 4, 9, 12}) {
      byte[] bad = bytes.clone();
      bad[16 * 60 + offset] = (byte) (offset < 4 ? 0xc1 : 0xff);
      byte[] wire = concat(varint(bad.length), bad);
      assertThrows(ContractViolation.class, () -> new GeneratedGraphInput(plan, wire).string());
      assertThrows(ContractViolation.class, () -> new GeneratedInput(plan, wire).string());
    }
  }

  @Test
  void generatedLongTextPreservesScalarsAndRejectsMalformedFinalWords() {
    var plan = model().type(PREFIX + "Sample");
    for (int base = 0; base <= Character.MAX_CODE_POINT; base += 1024) {
      StringBuilder text = new StringBuilder("λ");
      for (int cp = base; cp < base + 1024; cp++)
        if (cp < Character.MIN_SURROGATE || cp > Character.MAX_SURROGATE)
          text.appendCodePoint(cp);
      byte[] payload = text.toString().getBytes(StandardCharsets.UTF_8);
      byte[] wire = concat(varint(payload.length), payload);
      assertEquals(text.toString(), new GeneratedGraphInput(plan, wire).string());
    }
    byte[] prefix = "中".repeat(171).getBytes(StandardCharsets.UTF_8);
    for (int pad = 0; pad < 8; pad++) {
      for (byte[] suffix :
          List.of(
              new byte[] {(byte) 0xc2},
              new byte[] {(byte) 0xe0, (byte) 0x80, (byte) 0x80},
              new byte[] {(byte) 0xed, (byte) 0xa0, (byte) 0x80},
              new byte[] {(byte) 0xf0, (byte) 0x90, (byte) 0x80},
              new byte[] {(byte) 0xf4, (byte) 0x90, (byte) 0x80, (byte) 0x80},
              new byte[] {(byte) 0xf8, (byte) 0x90, (byte) 0x80, (byte) 0x80})) {
        byte[] payload = concat(prefix, new byte[pad], suffix);
        // Treat a trailing continuation outside the declared field as inaccessible.
        byte[] wire = concat(varint(payload.length), payload, new byte[] {(byte) 0x80});
        assertThrows(ContractViolation.class, () -> new GeneratedGraphInput(plan, wire).string());
        assertThrows(ContractViolation.class, () -> new GeneratedInput(plan, wire).string());
      }
    }
  }

  @Test
  void generatedTextChargesUtf16BytesAfterAnAsciiPrefix() {
    String text = "a".repeat(63) + "😀λ€";
    var limits = new Limits(1024, 256, 262144, 2L * text.length());
    var access =
        new TruffleDataContracts.Access_truffledata$lossless$Sample(
            model(limits, 8, 1000).type(PREFIX + "Sample"));
    byte[] wire = region(15, text.getBytes(StandardCharsets.UTF_8));
    assertEquals(text, access.decode(wire).get_text());
    // Duplicate singular fields still count toward the cumulative parsing budget.
    byte[] duplicate = concat(wire, region(15, new byte[1]));
    assertThrows(ContractViolation.class, () -> access.decode(duplicate));
  }

  @Test
  void malformedGraphsRejectLengthVarintUtf8AndTagErrors() {
    var access =
        new TruffleDataContracts.Access_truffledata$lossless$Sample(
            model().type(PREFIX + "Sample"));
    for (byte[] bad :
        List.of(
            new byte[] {0},
            new byte[] {8},
            new byte[] {66, 2, 8},
            new byte[] {66, 0, 4},
            new byte[] {66, 1, 12},
            new byte[] {66, -1, -1, -1, -1, 127},
            new byte[] {66, 2, 10, 2},
            new byte[] {122, 1, (byte) 0x80},
            new byte[] {8, -1, -1, -1, -1, -1, -1, -1, -1, -1, 2},
            new byte[] {14},
            new byte[] {93},
            new byte[] {97},
            new byte[] {72, (byte) 128}))
      assertThrows(ContractViolation.class, () -> access.decode(bad), Arrays.toString(bad));
    byte[] unknown =
        concat(new byte[] {(byte) 0xf9, 1}, new byte[8], new byte[] {(byte) 0xfd, 1}, new byte[4]);
    equivalent(accessPlan(access), unknown, access.decode(unknown));
  }

  private static ProtoPlan accessPlan(
      TruffleDataContracts.Access_truffledata$lossless$Sample access) {
    return access.decode(new byte[0]).plan();
  }

  @Test
  void hostBuildersAcceptGeneratedChildrenWithExactPlanAndCumulativeBudgets() {
    var plans = model();
    var parent = plans.type(PREFIX + "Sample");
    var childPlan = plans.type(PREFIX + "Sample.Child");
    var child =
        new TruffleDataContracts.Access_truffledata$lossless$Sample$Child(childPlan)
            .decode(childPlan.encode(childPlan.parseText("a: 3 b: 'hello' child {a: 4}")));
    var row = parent.newBuilder().set(7, child).build();
    assertArrayEquals(
        parent.encode(parent.parseText("child {a: 3 b: 'hello' child {a: 4}}")),
        parent.encode(row));
    var foreign =
        new TruffleDataContracts.Access_truffledata$lossless$Sample$Child(
                model().type(childPlan.name()))
            .decode(new byte[0]);
    assertThrows(ContractViolation.class, () -> parent.newBuilder().set(7, foreign));
    ProtoAccess external =
        new ProtoAccess() {
          public ProtoPlan plan() {
            return childPlan;
          }

          public boolean has(int ordinal) {
            return true;
          }

          public Object get(int ordinal) {
            return child.get(ordinal);
          }
        };
    assertThrows(ContractViolation.class, () -> parent.newBuilder().set(7, external));
    var tiny = model(new Limits(1024, 256, 262144, 8), 8, 1000);
    var tinyChild = tiny.type(childPlan.name());
    var generated =
        new TruffleDataContracts.Access_truffledata$lossless$Sample$Child(tinyChild)
            .decode(region(2, new byte[] {97, 98, 99}));
    assertThrows(
        ContractViolation.class,
        () -> tiny.type(parent.name()).newBuilder().set(7, generated).set(14, "xy").build());
  }

  @Test
  void graphCursorRejectsInvalidPublicOperationsAndChecksOverflowBeforeAddition() {
    var plan = model().type(PREFIX + "Sample");
    var input = new GeneratedGraphInput(plan, new byte[0]);
    assertThrows(ContractViolation.class, () -> input.limit(-1));
    assertThrows(ContractViolation.class, () -> input.limit(1));
    assertThrows(ContractViolation.class, () -> input.cells(-1));
    assertThrows(ContractViolation.class, () -> input.message(1, 0));
    assertThrows(ContractViolation.class, () -> input.fixed(3));
    assertThrows(ContractViolation.class, () -> input.retain(null, -1));
    assertThrows(ContractViolation.class, () -> input.retainedCells(1, Long.MAX_VALUE));
    assertThrows(ContractViolation.class, () -> input.retainedCells(-1, 0));
    assertThrows(ContractViolation.class, () -> input.retainedBytes(1, Long.MAX_VALUE));
    assertThrows(ContractViolation.class, () -> input.retainedBytes(-1, 0));
    assertThrows(ContractViolation.class, () -> plan.nested(0));
  }
}
