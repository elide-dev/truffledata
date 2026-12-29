package dev.elide.truffledata.json;

import dev.elide.truffledata.Schema;
import dev.elide.truffledata.json.generated.Json;
import dev.elide.truffledata.tape.SvmTape;
import dev.elide.truffledata.tape.TapeFormat;
import dev.elide.truffledata.tape.TypedOwner;
import org.graalvm.nativeimage.UnmanagedMemory;
import org.graalvm.word.WordFactory;
import org.jspecify.annotations.Nullable;

/**
 * Static SVM typed owner. Native addresses are read once at publication, so reads touch only final
 * fields and the immutable arenas through generated record accessors: the slot arena and record
 * table are json.seam counted views ({@code JsonTypedResult.slots}/{@code count}, {@code
 * records}/{@code record_count}), indexed with the element interfaces' {@code addressOf}.
 */
final class SvmTypedOwner extends TypedOwner {
  private final Json.JsonTypedResult result;
  // The immutable slot arena and record table; valid until release.
  private final Json.JsonScalarSlot slots;
  private final Json.JsonRecordEntry records;

  // One detached string per thread-confined owner. Key by absolute slot so
  // nested records and array elements with the same ordinal stay distinct.
  private static final int MAX_CACHED_UNITS = 128;
  private int cachedSlot;
  private @Nullable String cachedText;

  SvmTypedOwner(Json.JsonTypedResult result, Schema[] schemas) {
    super(schemas);
    this.result = result;
    this.slots = result.slots();
    long slotCount = result.count();
    this.records = result.records();
    long recordCount = result.record_count();
    if (records.isNull() || recordCount < 1 || (slotCount > 0 && slots.isNull()))
      throw new IllegalStateException("JSON typed result tables missing");
  }

  @Override
  protected long bits(long slot) {
    return slots.addressOf(slot).bits();
  }

  @Override
  protected String text(long slot) {
    String hit = cachedText;
    if (hit != null && cachedSlot == slot) return hit;
    String text = copyText(slots.addressOf(slot).rawValue());
    if (text.length() <= MAX_CACHED_UNITS) {
      // JsonPlan caps the whole slot arena at 64 MiB.
      cachedSlot = Math.toIntExact(slot);
      cachedText = text;
    }
    return text;
  }

  // Static over primitives: no view or owner escapes into the boundary.
  private static String copyText(long address) {
    return new String(copyBytes(WordFactory.pointer(address)), java.nio.charset.StandardCharsets.UTF_8);
  }

  @Override
  protected byte[] copyUtf8(long slot) {
    return copyBytes(slots.addressOf(slot));
  }

  private static byte[] copyBytes(Json.JsonScalarSlot slot) {
    int length = Math.toIntExact(slot.text_length());
    byte[] bytes = new byte[length];
    SvmTape.copyText(WordFactory.pointer(slot.text().rawValue()), length, 0, bytes, 0, length);
    return bytes;
  }

  @Override
  protected long present(long entry) {
    return records.addressOf(entry).present();
  }

  @Override
  protected long nulls(long entry) {
    return records.addressOf(entry).nulls();
  }

  @Override
  protected int slotBase(long entry) {
    return records.addressOf(entry).slots();
  }

  @Override
  protected int plan(long entry) {
    return records.addressOf(entry).plan();
  }

  @Override
  protected void release() {
    cachedText = null;
    Json.typed_release(result);
    UnmanagedMemory.free(result);
  }

  @Override
  protected TapeFormat format() {
    return JsonMessage.FORMAT;
  }
}
