package dev.elide.truffledata.json;

import dev.elide.truffledata.Constraints;
import dev.elide.truffledata.Field;
import dev.elide.truffledata.Schema;
import dev.elide.truffledata.comparison.JsonArenaComparison;
import dev.elide.truffledata.comparison.MixedJsonPlan;
import dev.elide.truffledata.json.generated.arena.JsonSchemaNativeSnapshot;
import dev.elide.truffledata.json.generated.arena.JsonSchemaSnapshot;
import dev.elide.truffledata.tape.TypedLayout;
import java.lang.foreign.MemorySegment;
import java.util.Arrays;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import org.graalvm.nativeimage.ImageInfo;
import org.graalvm.nativeimage.PinnedObject;
import org.jspecify.annotations.NullMarked;

/** Read the same image-heap plan through Myna's byte, segment and borrowed SVM pointer views. */
@NullMarked
public final class JsonPlanArenaProbe {
  private static final byte[] MIXED = JsonPlanArena.freeze(MixedJsonPlan.PLAN.layout);

  private static final JsonSchemaSnapshot.Bytes VALIDATED = JsonSchemaSnapshot.fromBytes(MIXED);

  private JsonPlanArenaProbe() {}

  /** Only expose plans built from the private, image-initialized mixed fixture. */
  public static JsonPlan open(boolean validatePointer) {
    return JsonArenaNative.open(VALIDATED, validatePointer);
  }

  public static JsonPlan openStatic() {
    return JsonPlan.bind(MixedJsonPlan.PLAN.layout, null);
  }

  public static void main(String[] args) {
    check((MixedJsonPlan.PLAN.template != null) == ImageInfo.inImageRuntimeCode(), "image template");
    verifyViews("mixed", MIXED, MixedJsonPlan.PLAN.layout);
    byte[] damaged = MIXED.clone();
    damaged[8] ^= 1;
    int[] failure = JsonSchemaSnapshot.checkBytes(damaged, 0, damaged.length);
    check(failure != null && failure[0] == JsonSchemaSnapshot.ERR_BAD_FINGERPRINT, "fingerprint");
    check(JsonSchemaSnapshot.checkBytes(MIXED, 0, MIXED.length - 1) != null, "truncation");

    var fields = new Field[TypedLayout.MAX_FIELDS];
    Arrays.setAll(fields, i -> Field.requiredLong("shared" + i));
    fields[0] = Field.string("", true, true);
    fields[1] = Field.charString("é", false, false);
    fields[2] = Field.int8("a\n", false, false);
    fields[3] = Field.float32("b\"", false, true);
    fields[4] = Field.integer("c\\", 64, false, false, false);
    fields[5] = Field.bool("中".repeat(11), false, false);
    fields[63] = Field.requiredLong("z".repeat(32));
    var edge = new JsonStaticPlan(Schema.of(fields), Map.of()).layout;
    verifyViews("edge", JsonPlanArena.freeze(edge), edge);
    var limit = sharedChain(TypedLayout.MAX_DEPTH);
    verifyViews("depth", JsonPlanArena.freeze(limit), limit);
    reject(sharedChain(TypedLayout.MAX_DEPTH + 1));
    var loop = new Schema("loop", List.of(link("self", "loop")));
    reject(new JsonStaticPlan(Schema.of(link("entry", "loop")), Map.of("loop", loop)).layout);
    if (ImageInfo.inImageRuntimeCode()) JsonArenaComparison.checkMixed();
  }

  private static Field link(String name, String type) {
    return new Field(name, Field.Kind.RECORD, false, false, Constraints.NONE.withRecordType(type));
  }

  // Visit the last two records first via a shortcut, then reach them again down the long path.
  private static TypedLayout sharedChain(int depth) {
    var root = Schema.of(link("short", "r" + (depth - 1)), link("long", "r2"));
    var records = new HashMap<String, Schema>();
    for (int i = 2; i <= depth; i++) {
      var field = i == depth ? Field.requiredLong("value") : link("next", "r" + (i + 1));
      records.put("r" + i, new Schema("r" + i, List.of(field)));
    }
    return new JsonStaticPlan(root, records).layout;
  }

  private static void reject(TypedLayout layout) {
    try {
      JsonPlanArena.freeze(layout);
    } catch (IllegalArgumentException expected) {
      return;
    }
    throw new AssertionError("accepted invalid record graph");
  }

  private static void verifyViews(String name, byte[] frame, TypedLayout layout) {
    check(Arrays.equals(frame, JsonPlanArena.freeze(layout)), "reproducible frame");
    verify(JsonSchemaSnapshot.fromBytes(frame), layout);
    verify(JsonSchemaSnapshot.fromSegment(MemorySegment.ofArray(frame).asReadOnly()), layout);
    if (ImageInfo.inImageRuntimeCode()) {
      try (var pin = PinnedObject.create(frame)) {
        var view = JsonSchemaNativeSnapshot.fromPointer(pin.addressOfArrayElement(0), frame.length);
        verify(view, layout);
        for (int i = 0; i < layout.fieldCount; i++) {
          int length = view.fieldPlan_keyLength(i);
          check(length == layout.names[i].length, "key length");
          if (length == 0) continue;
          var key = view.pointerAt(view.fieldPlan_keyOffset(i));
          for (int j = 0; j < length; j++) {
            check(key.readByte(j) == layout.names[i][j], "borrowed key");
          }
        }
      }
    }
    System.out.printf(
        "%s records=%d fields=%d bytes=%d pointer=%b%n",
        name, layout.records.length, layout.fieldCount, frame.length, ImageInfo.inImageRuntimeCode());
  }

  private static void verify(JsonSchemaSnapshot view, TypedLayout layout) {
    check(view.rootTable() == JsonSchemaSnapshot.TABLE_RECORD_PLAN && view.rootRow() == 0, "root");
    check(view.recordPlanCount() == layout.records.length, "record count");
    check(view.fieldPlanCount() == layout.fieldCount, "field count");
    var records = view.recordPlanCursor();
    var fields = view.fieldPlanCursor();
    for (int r = 0; r < layout.records.length; r++) {
      check(records.next() && records.row() == r, "record ordinal");
      var schema = layout.records[r];
      check(records.fieldCount() == schema.size(), "field range");
      check(records.firstField() == layout.fieldsOffset[r], "field offset");
      byte[] dispatch = records.dispatch();
      check(dispatch.length == 256, "dispatch extent");
      int[] matches = new int[256];
      int[] ordinals = new int[256];
      long required = 0;
      long clean = 0;
      for (int i = 0; i < schema.size(); i++) {
        int row = layout.fieldsOffset[r] + i;
        check(fields.next() && fields.row() == row, "field ordinal");
        check(fields.child() == layout.children[row], "child");
        check(fields.scalar() == layout.kinds[row], "kind");
        check(fields.attributes() == layout.flags[row], "flags");
        check(fields.minimum() == layout.minimums[row], "minimum");
        check(fields.maximum() == layout.maximums[row], "maximum");
        check(fields.minLength() == layout.minimumLengths[row], "min length");
        check(fields.maxLength() == layout.maximumLengths[row], "max length");
        check(fields.lengthUnit() == layout.lengthUnits[row], "length unit");
        check(fields.floatBits() == layout.floatBits[row], "float width");
        byte[] key = fields.key();
        check(Arrays.equals(key, layout.names[row]), "key");
        Field field = schema.field(i);
        if (!field.optional()) required |= 1L << i;
        if (key.length <= 32 && field.name().chars().noneMatch(c -> c < 32 || c == '"' || c == '\\')) {
          clean |= 1L << i;
          if (key.length > 0) {
            int bucket =
                (31 * Byte.toUnsignedInt(key[0]) + (key.length > 1 ? Byte.toUnsignedInt(key[1]) : 34))
                    % 256;
            matches[bucket]++;
            ordinals[bucket] = i;
          }
        }
      }
      check(records.requiredMask() == required, "required mask");
      check(records.cleanMask() == clean, "clean mask");
      for (int b = 0; b < dispatch.length; b++) {
        int expected = matches[b] == 0 ? 255 : matches[b] == 1 ? ordinals[b] : 254;
        check((dispatch[b] & 255) == expected, "dispatch ordinal");
      }
    }
    check(!records.next() && !fields.next(), "cursor exhaustion");
  }

  private static void check(boolean passed, String message) {
    if (!passed) throw new AssertionError(message);
  }
}
