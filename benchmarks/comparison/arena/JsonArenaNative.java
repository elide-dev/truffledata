package dev.elide.truffledata.json;

import dev.elide.truffledata.Schema;
import dev.elide.truffledata.comparison.MixedJsonPlan;
import dev.elide.truffledata.json.arena.JsonSchemaNativeSnapshot;
import dev.elide.truffledata.json.arena.JsonSchemaSnapshot;
import dev.elide.truffledata.json.generated.Json;
import dev.elide.truffledata.tape.TypedLayout;
import dev.elide.truffledata.tape.TypedOwner;
import org.graalvm.nativeimage.PinnedObject;
import org.graalvm.nativeimage.UnmanagedMemory;
import org.graalvm.nativeimage.c.type.CCharPointer;
import org.graalvm.word.Pointer;
import org.graalvm.word.WordFactory;
import org.jspecify.annotations.NullMarked;
import org.jspecify.annotations.Nullable;

/** Compatibility check against the existing C++ ABI, which still builds its own lookup tables. */
@NullMarked
final class JsonArenaNative extends JsonPlan.Backend {
  private final Json.JsonPlan handle;

  private JsonArenaNative(Json.JsonPlan handle) {
    this.handle = handle;
  }

  static JsonPlan open(
      JsonSchemaSnapshot.Bytes frame, boolean validatePointer, @Nullable JsonArenaTemplate template) {
    JsonSvm.requireRuntime();
    Json.JsonPlan handle = UnmanagedMemory.calloc(Json.JsonPlan.SIZE);
    if (handle.isNull()) throw new OutOfMemoryError();
    try {
      try (var pin = PinnedObject.create(frame.backingArray())) {
        Pointer base = pin.addressOfArrayElement(frame.baseOffset());
        if (template != null) {
          template.bind(base, handle);
        } else {
          var view = validatePointer
              ? JsonSchemaNativeSnapshot.fromPointer(base, frame.byteLength())
              : frame;
          bind(view, base, handle);
        }
      }
      return new JsonPlan(MixedJsonPlan.PLAN.layout, new JsonArenaNative(handle));
    } catch (RuntimeException | Error failure) {
      Json.plan_release(handle);
      UnmanagedMemory.free(handle);
      throw failure;
    }
  }

  @Override
  TypedOwner decode(byte[] input, Schema[] schemas) {
    Json.JsonTypedResult result = UnmanagedMemory.calloc(Json.JsonTypedResult.SIZE);
    if (result.isNull()) throw new OutOfMemoryError();
    try {
      try (var pin = PinnedObject.create(input)) {
        JsonSvm.checkStatus(
            Json.typed_decode(
                handle, pin.addressOfArrayElement(0), input.length,
                JsonPlan.MAX_INPUT_BYTES, JsonPlan.MAX_INDEX_BYTES, result));
      }
      return new SvmTypedOwner(result, schemas);
    } catch (RuntimeException | Error failure) {
      Json.typed_release(result);
      UnmanagedMemory.free(result);
      throw failure;
    }
  }

  @Override
  void release() {
    Json.plan_release(handle);
    UnmanagedMemory.free(handle);
  }

  // Only the private fixture verified against its TypedLayout is accepted by this probe.
  private static void bind(JsonSchemaSnapshot view, Pointer base, Json.JsonPlan handle) {
    long offset = (long) Math.max(1, view.fieldPlanCount()) * Json.JsonScalarField.SIZE;
    long size = offset + (long) view.recordPlanCount() * Json.JsonRecordPlan.SIZE;
    Pointer table = UnmanagedMemory.calloc(WordFactory.unsigned(size));
    if (table.isNull()) throw new OutOfMemoryError();
    try {
      var records = view.recordPlanCursor();
      while (records.next()) {
        long at = offset + (long) records.row() * Json.JsonRecordPlan.SIZE;
        var record = (Json.JsonRecordPlan) table.add(WordFactory.unsigned(at));
        record.fields_offset(records.firstField());
        record.field_count(records.fieldCount());
      }
      var fields = view.fieldPlanCursor();
      while (fields.next()) {
        long at = (long) fields.row() * Json.JsonScalarField.SIZE;
        var field = (Json.JsonScalarField) table.add(WordFactory.unsigned(at));
        int length = view.fieldPlan_keyLength(fields.row());
        if (length != 0) {
          long key = view.fieldPlan_keyOffset(fields.row());
          field.name((CCharPointer) base.add(WordFactory.unsigned(key)));
        }
        field.name_length(length);
        field.kind(fields.scalar());
        field.flags(fields.attributes());
        field.child(fields.child());
        field.minimum(fields.minimum());
        field.maximum(fields.maximum());
        field.unsigned_maximum(TypedLayout.UNSIGNED_MAXIMUM);
        field.max_utf8_bytes(TypedLayout.MAX_UTF8_BYTES);
        field.float_bits(fields.floatBits());
        field.length_unit(fields.lengthUnit());
        field.minimum_length(fields.minLength());
        field.maximum_length(fields.maxLength());
      }
      JsonSvm.checkStatus(
          Json.plan_create(
              (Json.JsonRecordPlan) table.add(WordFactory.unsigned(offset)), view.recordPlanCount(),
              (Json.JsonScalarField) table, view.fieldPlanCount(), TypedLayout.MAX_NAME_BYTES, handle));
    } finally {
      UnmanagedMemory.free(table);
    }
  }
}
