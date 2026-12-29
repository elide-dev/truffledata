package dev.elide.truffledata.json;

import dev.elide.truffledata.Schema;
import dev.elide.truffledata.json.generated.Json;
import dev.elide.truffledata.tape.TapeTypedDecoder;
import dev.elide.truffledata.tape.TapeValue;
import dev.elide.truffledata.tape.TypedLayout;
import dev.elide.truffledata.tape.TypedOwner;
import dev.elide.truffledata.tape.TypedRecord;
import java.util.Map;
import org.graalvm.nativeimage.PinnedObject;
import org.graalvm.nativeimage.UnmanagedMemory;
import org.graalvm.word.Pointer;
import org.graalvm.word.WordFactory;
import org.jspecify.annotations.Nullable;

/**
 * Reusable, thread-confined native typed plan: a closed root record plus the record types it
 * reaches. Results own their storage independently of the plan. Compile through {@link
 * JsonDecoder#compile(Schema, Map)} on either backend, or {@link #compile(Schema, Map)} on SVM.
 */
public final class JsonPlan implements AutoCloseable {
  /** Maximum record nesting, counting the root as 1. */
  static final int MAX_DEPTH = TypedLayout.MAX_DEPTH;

  /** Maximum number of distinct records (root included) in one plan. */
  static final int MAX_RECORDS = TypedLayout.MAX_RECORDS;

  /** Field-name bytes accepted per plan, enforced here and by the native plan. */
  static final long MAX_NAME_BYTES = TypedLayout.MAX_NAME_BYTES;

  /** Typed input and index caps passed to every typed decode. */
  static final long MAX_INPUT_BYTES = 64 * 1024 * 1024;

  static final long MAX_INDEX_BYTES = 64 * 1024 * 1024;

  /**
   * Backend half of a plan: the native plan handle and typed decode. Static images contain only
   * the SVM implementation; the FFM one lives in the JVM backend library.
   */
  abstract static class Backend {
    /** Decodes bounded input into a new owner, which takes the native result. */
    abstract TypedOwner decode(byte[] utf8, Schema[] schemas);

    /** Releases the native plan; called once, on the plan's thread. */
    abstract void release();
  }

  private final TypedLayout layout;
  private final Schema[] schemas;
  private final Backend backend;
  private final Thread thread = Thread.currentThread();
  private boolean open = true;

  JsonPlan(TypedLayout layout, Backend backend) {
    this.layout = layout;
    this.schemas = layout.records;
    this.backend = backend;
  }

  /** Compiles a closed scalar schema on SVM; unsupported contracts fail before allocation. */
  public static JsonPlan compile(Schema schema) {
    return compile(schema, Map.of());
  }

  /**
   * Compiles a closed root schema on the static SVM backend. RECORD fields, and ARRAY fields with
   * RECORD elements, name their schema by {@code Constraints.recordType()}: a key of {@code
   * recordTypes} whose schema has that same {@code typeName}. ARRAY fields take their element
   * contract from {@code Constraints.element()}; elements are scalar or RECORD, never null,
   * missing or nested arrays. Recursive record types and nesting deeper than 32 records are
   * rejected.
   */
  public static JsonPlan compile(Schema root, Map<String, Schema> recordTypes) {
    JsonSvm.requireRuntime();
    return create(new TypedLayout(root, recordTypes, JsonMessage.FORMAT));
  }

  static JsonPlan bind(TypedLayout layout, @Nullable JsonArenaTemplate template) {
    JsonSvm.requireRuntime();
    // A virtual thread may resume on another stack. Use the existing unmanaged table there.
    if (template == null || Thread.currentThread().isVirtual()) return create(layout);
    return new JsonPlan(layout, SvmBackend.create(template));
  }

  private static JsonPlan create(TypedLayout layout) {
    return new JsonPlan(layout, SvmBackend.create(layout));
  }

  /** Static SVM plan: an unmanaged plan handle and direct {@code @CFunction} calls. */
  private static final class SvmBackend extends Backend {
    private final Json.JsonPlan handle;

    private SvmBackend(Json.JsonPlan handle) {
      this.handle = handle;
    }

    static SvmBackend create(JsonArenaTemplate template) {
      Json.JsonPlan handle = UnmanagedMemory.calloc(Json.JsonPlan.SIZE);
      if (handle.isNull()) throw new OutOfMemoryError("JSON plan allocation");
      try {
        template.bind(handle);
        return new SvmBackend(handle);
      } catch (RuntimeException | Error failure) {
        Json.plan_release(handle);
        UnmanagedMemory.free(handle);
        throw failure;
      }
    }

    static SvmBackend create(TypedLayout layout) {
      int fieldCount = layout.fieldCount;
      PinnedObject[] pins = new PinnedObject[fieldCount];
      Json.JsonPlan handle = UnmanagedMemory.calloc(Json.JsonPlan.SIZE);
      if (handle.isNull()) throw new OutOfMemoryError("JSON plan allocation");
      // The record table follows the field table in the same allocation.
      long tableBytes = (long) Math.max(1, fieldCount) * Json.JsonScalarField.SIZE;
      Pointer fields =
          UnmanagedMemory.calloc(
              WordFactory.unsigned(
                  tableBytes + (long) layout.records.length * Json.JsonRecordPlan.SIZE));
      if (fields.isNull()) {
        UnmanagedMemory.free(handle);
        throw new OutOfMemoryError("JSON schema allocation");
      }
      try {
        for (int r = 0; r < layout.records.length; r++) {
          Json.JsonRecordPlan plan =
              (Json.JsonRecordPlan)
                  fields.add(
                      WordFactory.unsigned(tableBytes + (long) r * Json.JsonRecordPlan.SIZE));
          plan.fields_offset(layout.fieldsOffset[r]);
          plan.field_count(layout.records[r].size());
        }
        for (int i = 0; i < fieldCount; i++) {
          byte[] name = layout.names[i];
          // An empty key still needs an addressable backing allocation.
          pins[i] = PinnedObject.create(name.length == 0 ? new byte[1] : name);
          Json.JsonScalarField field =
              (Json.JsonScalarField)
                  fields.add(WordFactory.unsigned((long) i * Json.JsonScalarField.SIZE));
          field.name(pins[i].addressOfArrayElement(0));
          field.name_length(name.length);
          field.kind(layout.kinds[i]);
          field.flags(layout.flags[i]);
          field.child(layout.children[i]);
          field.minimum(layout.minimums[i]);
          field.maximum(layout.maximums[i]);
          field.unsigned_maximum(TypedLayout.UNSIGNED_MAXIMUM);
          field.max_utf8_bytes(TypedLayout.MAX_UTF8_BYTES);
          field.float_bits(layout.floatBits[i]);
          field.length_unit(layout.lengthUnits[i]);
          field.minimum_length(layout.minimumLengths[i]);
          field.maximum_length(layout.maximumLengths[i]);
        }
        Json.JsonRecordPlan table =
            (Json.JsonRecordPlan) fields.add(WordFactory.unsigned(tableBytes));
        JsonSvm.checkStatus(
            Json.plan_create(
                table,
                layout.records.length,
                (Json.JsonScalarField) fields,
                fieldCount,
                MAX_NAME_BYTES,
                handle));
        return new SvmBackend(handle);
      } catch (RuntimeException | Error failure) {
        Json.plan_release(handle);
        UnmanagedMemory.free(handle);
        throw failure;
      } finally {
        for (PinnedObject pin : pins) if (pin != null) pin.close();
        UnmanagedMemory.free(fields);
      }
    }

    @Override
    TypedOwner decode(byte[] utf8, Schema[] schemas) {
      Json.JsonTypedResult result = UnmanagedMemory.calloc(Json.JsonTypedResult.SIZE);
      if (result.isNull()) throw new OutOfMemoryError("JSON result allocation");
      try {
        try (PinnedObject input = PinnedObject.create(utf8)) {
          JsonSvm.checkStatus(
              Json.typed_decode(
                  handle,
                  input.addressOfArrayElement(0),
                  utf8.length,
                  MAX_INPUT_BYTES,
                  MAX_INDEX_BYTES,
                  result));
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
  }

  private void checkThread() {
    if (Thread.currentThread() != thread)
      throw new IllegalStateException("JSON plan thread mismatch");
  }

  /**
   * Decodes one document into a scoped root record that outlives this plan. A plan compiled by a
   * {@link JsonDecoder} that has since closed rejects decoding.
   */
  public TypedRecord decode(byte[] utf8) {
    checkThread();
    if (!open) throw new IllegalStateException("JSON plan closed");
    if (utf8.length == 0 || utf8.length > MAX_INPUT_BYTES)
      throw new IllegalArgumentException("JSON input limit");
    return backend.decode(utf8, schemas).root();
  }

  /**
   * Decodes an already-parsed borrowed {@link TapeValue} subtree directly into a standalone {@link
   * TypedRecord} without re-serializing or re-parsing UTF-8 bytes.
   */
  public TypedRecord decode(TapeValue subtree) {
    checkThread();
    if (!open) throw new IllegalStateException("JSON plan closed");
    return TapeTypedDecoder.decode(layout, subtree, JsonMessage.FORMAT).root();
  }

  @Override
  public void close() {
    checkThread();
    if (open) {
      open = false;
      backend.release();
    }
  }
}
