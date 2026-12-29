package dev.elide.truffledata.json;

import static org.junit.jupiter.api.Assertions.*;

import dev.elide.truffledata.Constraints;
import dev.elide.truffledata.Field;
import dev.elide.truffledata.Schema;
import dev.elide.truffledata.json.generated.arena.JsonSchemaSnapshot;
import java.nio.charset.StandardCharsets;
import java.util.Arrays;
import java.util.List;
import java.util.Map;
import org.junit.jupiter.api.Test;

/** Image-builder checks on the JVM. Stack relocation and the native call run in the SVM suite. */
public final class JsonArenaTemplateTest {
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
    // All names fit individually, but their combined bytes would overrun the stack buffer.
    var packed = new Field[15];
    Arrays.setAll(packed, i -> Field.requiredLong("x".repeat(30) + i));
    assertNull(JsonArenaTemplate.prepare(new JsonStaticPlan(Schema.of(packed), Map.of()).layout));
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
