package dev.elide.truffledata.json;

import static org.junit.jupiter.api.Assertions.*;

import dev.elide.truffledata.Constraints;
import dev.elide.truffledata.Field;
import dev.elide.truffledata.Schema;
import dev.elide.truffledata.json.generated.arena.JsonSchemaSnapshot;
import java.nio.charset.StandardCharsets;
import java.util.Arrays;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import org.junit.jupiter.api.Test;

/** Image-builder checks on the JVM. The actual pin and native call run in the SVM suite. */
public final class JsonArenaTemplateTest {
  @Test
  void staticPlansPreserveSchemaIdentityAndSnapshotRecordTypes() {
    var root = Schema.of(new Field("child", Field.Kind.RECORD, false, false,
        Constraints.NONE.withRecordType("Child")));
    var child = new Schema("Child", List.of(Field.requiredLong("value")));
    var types = new HashMap<String, Schema>();
    types.put("Child", child);
    var first = new JsonStaticPlan(root, types);
    var originalTypes = first.recordTypes();

    var otherRoot = Schema.of(root.field(0));
    var otherChild = new Schema("Child", List.of(child.field(0)));
    types.put("Child", otherChild);
    var second = new JsonStaticPlan(otherRoot, types);
    types.clear();

    assertSame(root, first.rootSchema());
    assertSame(originalTypes, first.recordTypes());
    assertSame(child, first.recordTypes().get("Child"));
    assertSame(otherRoot, second.rootSchema());
    assertSame(otherChild, second.recordTypes().get("Child"));
    assertThrows(UnsupportedOperationException.class,
        () -> first.recordTypes().put("Child", otherChild));
  }

  @Test
  void preparesOnlySmallPlansAndPreservesRawKeys() {
    var plan = new JsonStaticPlan(
        Schema.of(Field.requiredLong(""), Field.string("é", true, true),
            Field.requiredLong("ab"), Field.requiredLong("abc"), Field.requiredLong("a\n")),
        Map.of());
    assertNull(plan.template);
    assertNotNull(JsonArenaTemplate.prepare(plan.layout));
    var snapshot = JsonSchemaSnapshot.fromBytes(JsonPlanArena.freeze(plan.layout));
    assertEquals(0, snapshot.fieldPlan_keyLength(0));
    assertArrayEquals("é".getBytes(StandardCharsets.UTF_8), snapshot.fieldPlan_key(1));
    assertEquals(0b11101L, snapshot.recordPlan_requiredMask(0));
    assertEquals(0b01111L, snapshot.recordPlan_cleanMask(0));
    assertEquals(254, Byte.toUnsignedInt(snapshot.recordPlan_dispatch(0)[(31 * 'a' + 'b') % 256]));
    assertNotNull(JsonArenaTemplate.prepare(new JsonStaticPlan(Schema.of(), Map.of()).layout));

    var fields = new Field[18];
    Arrays.setAll(fields, i -> Field.requiredLong("key" + i));
    assertNull(JsonArenaTemplate.prepare(new JsonStaticPlan(Schema.of(fields), Map.of()).layout));
    var longKey = new JsonStaticPlan(Schema.of(Field.requiredLong("中".repeat(11))), Map.of());
    assertNull(JsonArenaTemplate.prepare(longKey.layout));
  }

  @Test
  void recursiveSchemasStayOnTheNativeValidationPath() {
    Field link = new Field("next", Field.Kind.RECORD, false, false,
        Constraints.NONE.withRecordType("loop"));
    var plan = new JsonStaticPlan(Schema.of(link), Map.of("loop", new Schema("loop", List.of(link))));
    assertThrows(IllegalArgumentException.class, () -> JsonPlanArena.freeze(plan.layout));
    assertNull(JsonArenaTemplate.prepare(plan.layout));
  }
}
