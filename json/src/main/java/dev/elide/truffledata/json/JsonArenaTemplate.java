package dev.elide.truffledata.json;

import dev.elide.truffledata.json.generated.Json;
import dev.elide.truffledata.json.generated.JsonFFM;
import dev.elide.truffledata.json.generated.arena.JsonSchemaSnapshot;
import dev.elide.truffledata.tape.TypedLayout;
import java.nio.ByteBuffer;
import java.nio.ByteOrder;
import org.graalvm.nativeimage.StackValue;
import org.graalvm.word.Pointer;
import org.jspecify.annotations.Nullable;

/** Lowers a validated Myna frame to the generated LP64 layout once, at image generation. */
final class JsonArenaTemplate {
  private static final int STACK_BYTES = 1536;
  private static final int FIELD = Json.JsonScalarField.SIZE;
  private static final int RECORD = Json.JsonRecordPlan.SIZE;
  private static final int NAME = Math.toIntExact(JsonFFM.JsonScalarField_name_OFFSET);

  private final int fieldCount;
  private final int recordCount;
  private final int recordOffset;
  private final long[] words;

  // Limit image-heap duplication and keep temporary descriptor storage bounded.
  static @Nullable JsonArenaTemplate prepare(TypedLayout layout) {
    long bytes = (long) FIELD * Math.max(1, layout.fieldCount) + (long) RECORD * layout.records.length;
    if (bytes > STACK_BYTES) return null;
    for (var key : layout.names) {
      bytes += key.length;
      if (key.length > 32 || bytes > STACK_BYTES) return null;
    }
    byte[] snapshot;
    try {
      snapshot = JsonPlanArena.freeze(layout);
    } catch (IllegalArgumentException invalidGraph) {
      // Preserve the native bind-time error for recursive or too deep plans.
      return null;
    }
    return new JsonArenaTemplate(snapshot, (int) bytes);
  }

  private JsonArenaTemplate(byte[] snapshot, int bytes) {
    var frame = JsonSchemaSnapshot.fromBytes(snapshot);
    fieldCount = frame.fieldPlanCount();
    recordCount = frame.recordPlanCount();
    recordOffset = Math.multiplyExact(FIELD, Math.max(1, fieldCount));
    int keyOffset = Math.addExact(recordOffset, Math.multiplyExact(RECORD, recordCount));
    if (bytes > STACK_BYTES || (FIELD | RECORD | NAME) % Long.BYTES != 0) {
      throw new IllegalStateException("JSON descriptor template size or alignment");
    }
    // One relocatable image. The final partial word has zero padding.
    var out = ByteBuffer.allocate((bytes + 7) & ~7).order(ByteOrder.LITTLE_ENDIAN);
    out.position(keyOffset);
    var records = frame.recordPlanCursor();
    while (records.next()) {
      int at = recordOffset + RECORD * records.row();
      out.putInt(at + (int) JsonFFM.JsonRecordPlan_fields_offset_OFFSET, records.firstField());
      out.putInt(at + (int) JsonFFM.JsonRecordPlan_field_count_OFFSET, records.fieldCount());
    }
    var fields = frame.fieldPlanCursor();
    while (fields.next()) {
      int row = fields.row();
      int at = FIELD * row;
      int length = frame.fieldPlan_keyLength(row);
      // Empty keys borrow the start of the table with a zero length, even at full capacity.
      out.putLong(at + NAME, length == 0 ? 0 : out.position());
      if (length > 0) {
        out.put(snapshot, Math.toIntExact(frame.fieldPlan_keyOffset(row)), length);
      }
      out.putLong(at + (int) JsonFFM.JsonScalarField_name_length_OFFSET, length);
      out.putInt(at + (int) JsonFFM.JsonScalarField_kind_OFFSET, fields.scalar());
      out.putInt(at + (int) JsonFFM.JsonScalarField_flags_OFFSET, fields.attributes());
      out.putLong(at + (int) JsonFFM.JsonScalarField_minimum_OFFSET, fields.minimum());
      out.putLong(at + (int) JsonFFM.JsonScalarField_maximum_OFFSET, fields.maximum());
      out.putLong(
          at + (int) JsonFFM.JsonScalarField_unsigned_maximum_OFFSET, TypedLayout.UNSIGNED_MAXIMUM);
      out.putLong(at + (int) JsonFFM.JsonScalarField_max_utf8_bytes_OFFSET, TypedLayout.MAX_UTF8_BYTES);
      out.putInt(at + (int) JsonFFM.JsonScalarField_float_bits_OFFSET, fields.floatBits());
      out.putInt(at + (int) JsonFFM.JsonScalarField_length_unit_OFFSET, fields.lengthUnit());
      out.putLong(at + (int) JsonFFM.JsonScalarField_minimum_length_OFFSET, fields.minLength());
      out.putLong(at + (int) JsonFFM.JsonScalarField_maximum_length_OFFSET, fields.maxLength());
      out.putInt(at + (int) JsonFFM.JsonScalarField_child_OFFSET, fields.child());
    }
    if (out.position() != bytes) throw new IllegalStateException("JSON descriptor key size");
    words = new long[out.capacity() / Long.BYTES];
    out.rewind().asLongBuffer().get(words);
  }

  void bind(Json.JsonPlan handle) {
    Pointer table = StackValue.get(STACK_BYTES);
    // Only the current thread's stack holds native addresses. plan_create copies the keys.
    for (int i = 0; i < words.length; i++) table.writeLong(i * Long.BYTES, words[i]);
    for (int i = 0; i < fieldCount; i++) {
      int at = FIELD * i + NAME;
      table.writeLong(at, table.rawValue() + words[at / Long.BYTES]);
    }
    JsonSvm.checkStatus(
        Json.plan_create(
            (Json.JsonRecordPlan) table.add(recordOffset), recordCount,
            (Json.JsonScalarField) table, fieldCount, TypedLayout.MAX_NAME_BYTES, handle));
  }
}
