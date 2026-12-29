package dev.elide.truffledata.json;

import dev.elide.truffledata.json.arena.JsonSchemaSnapshot;
import dev.elide.truffledata.json.generated.Json;
import dev.elide.truffledata.json.generated.JsonFFM;
import dev.elide.truffledata.tape.TypedLayout;
import java.nio.ByteBuffer;
import java.nio.ByteOrder;
import org.graalvm.nativeimage.StackValue;
import org.graalvm.nativeimage.UnmanagedMemory;
import org.graalvm.word.Pointer;
import org.graalvm.word.WordFactory;
import org.jspecify.annotations.NullMarked;

/** Lowers a validated Myna frame to the generated LP64 layout once, at image generation. */
@NullMarked
final class JsonArenaTemplate {
  private static final int STACK_BYTES = 1536;
  private static final int FIELD = Json.JsonScalarField.SIZE;
  private static final int RECORD = Json.JsonRecordPlan.SIZE;
  private static final int NAME = Math.toIntExact(JsonFFM.JsonScalarField_name_OFFSET);

  private final int fieldCount;
  private final int recordCount;
  private final int recordOffset;
  private final long[] words;

  JsonArenaTemplate(JsonSchemaSnapshot frame) {
    fieldCount = frame.fieldPlanCount();
    recordCount = frame.recordPlanCount();
    recordOffset = Math.multiplyExact(FIELD, Math.max(1, fieldCount));
    int bytes = Math.addExact(recordOffset, Math.multiplyExact(RECORD, recordCount));
    if ((FIELD | RECORD | NAME) % Long.BYTES != 0) throw new IllegalStateException("unaligned ABI");
    var out = ByteBuffer.allocate(bytes).order(ByteOrder.LITTLE_ENDIAN);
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
      // A relative byte offset only. Empty names use the start of the frame with zero length.
      out.putLong(at + NAME, length == 0 ? 0 : frame.fieldPlan_keyOffset(row));
      out.putLong(at + (int) JsonFFM.JsonScalarField_name_length_OFFSET, length);
      out.putInt(at + (int) JsonFFM.JsonScalarField_kind_OFFSET, fields.scalar());
      out.putInt(at + (int) JsonFFM.JsonScalarField_flags_OFFSET, fields.attributes());
      out.putLong(at + (int) JsonFFM.JsonScalarField_minimum_OFFSET, fields.minimum());
      out.putLong(at + (int) JsonFFM.JsonScalarField_maximum_OFFSET, fields.maximum());
      out.putLong(at + (int) JsonFFM.JsonScalarField_unsigned_maximum_OFFSET, TypedLayout.UNSIGNED_MAXIMUM);
      out.putLong(at + (int) JsonFFM.JsonScalarField_max_utf8_bytes_OFFSET, TypedLayout.MAX_UTF8_BYTES);
      out.putInt(at + (int) JsonFFM.JsonScalarField_float_bits_OFFSET, fields.floatBits());
      out.putInt(at + (int) JsonFFM.JsonScalarField_length_unit_OFFSET, fields.lengthUnit());
      out.putLong(at + (int) JsonFFM.JsonScalarField_minimum_length_OFFSET, fields.minLength());
      out.putLong(at + (int) JsonFFM.JsonScalarField_maximum_length_OFFSET, fields.maxLength());
      out.putInt(at + (int) JsonFFM.JsonScalarField_child_OFFSET, fields.child());
    }
    words = new long[bytes / Long.BYTES];
    out.asLongBuffer().get(words);
  }

  void bind(Pointer frame, Json.JsonPlan handle) {
    int bytes = words.length * Long.BYTES;
    if (bytes <= STACK_BYTES) {
      write(StackValue.get(STACK_BYTES), frame, handle);
    } else {
      Pointer table = UnmanagedMemory.malloc(WordFactory.unsigned(bytes));
      if (table.isNull()) throw new OutOfMemoryError();
      try {
        write(table, frame, handle);
      } finally {
        UnmanagedMemory.free(table);
      }
    }
  }

  private void write(Pointer table, Pointer frame, Json.JsonPlan handle) {
    for (int i = 0; i < words.length; i++) table.writeLong(i * Long.BYTES, words[i]);
    for (int i = 0; i < fieldCount; i++) {
      int at = FIELD * i + NAME;
      table.writeLong(at, frame.rawValue() + words[at / Long.BYTES]);
    }
    JsonSvm.checkStatus(
        Json.plan_create(
            (Json.JsonRecordPlan) table.add(recordOffset), recordCount, (Json.JsonScalarField) table,
            fieldCount, TypedLayout.MAX_NAME_BYTES, handle));
  }
}
