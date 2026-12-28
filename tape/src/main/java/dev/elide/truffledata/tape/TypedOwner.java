package dev.elide.truffledata.tape;

import dev.elide.truffledata.Schema;
import org.jspecify.annotations.Nullable;

/**
 * Owner of one typed decode result: its slot arena, record table and retained input. Thread
 * confined; closing invalidates every {@link TypedRecord} and {@link TypedArray} derived from it.
 */
public abstract class TypedOwner implements AutoCloseable {
  // Schema of each plan record ordinal; ordinal 0 is the root.
  final Schema[] schemas;

  private final Thread thread = Thread.currentThread();
  private boolean open = true;
  private @Nullable Object assumption;
  private @Nullable Runnable assumptionInvalidator;

  /** An owner confined to the calling thread, reading records of {@code schemas} (by plan ordinal). */
  protected TypedOwner(Schema[] schemas) {
    this.schemas = schemas;
  }

  /** The format that produced this result, named in its messages. */
  protected abstract TapeFormat format();

  final String assumptionLabel() {
    return format().name + " record alive";
  }

  final @Nullable Object boundAssumption() {
    check();
    return assumption;
  }

  final Object installAssumption(Object created, Runnable invalidator) {
    check();
    if (assumption == null) {
      assumption = created;
      assumptionInvalidator = invalidator;
    }
    return assumption;
  }

  /** Rejects closed or cross-thread access. */
  final void check() {
    checkThread();
    if (!open) throw new OwnerStateException(this, OwnerStateException.RECORD_CLOSED);
  }

  final void checkThread() {
    if (Thread.currentThread() != thread)
      throw new OwnerStateException(this, OwnerStateException.RECORD_THREAD);
  }

  /** Payload bits of slot {@code slot}. */
  protected abstract long bits(long slot);

  /** Decoded UTF-8 text of string slot {@code slot}, copied into a Java string. */
  protected abstract String text(long slot);

  /** Detached UTF-8 bytes for guest text conversion. Native UTF-8 owners can copy directly. */
  protected byte[] copyUtf8(long slot) {
    return text(slot).getBytes(java.nio.charset.StandardCharsets.UTF_8);
  }

  /** Presence mask of record entry {@code entry}. */
  protected abstract long present(long entry);

  /** Null mask of record entry {@code entry}. */
  protected abstract long nulls(long entry);

  /** First slot index of record entry {@code entry}, as an unsigned 32-bit value. */
  protected abstract int slotBase(long entry);

  /** Plan record ordinal of record entry {@code entry}. */
  protected abstract int plan(long entry);

  /** Releases the native result; called once, on the owning thread. */
  protected abstract void release();

  static java.math.BigInteger unsigned(long bits) {
    return bits >= 0
        ? java.math.BigInteger.valueOf(bits)
        : java.math.BigInteger.valueOf(bits & Long.MAX_VALUE).setBit(63);
  }

  /** The root record (entry 0). */
  public final TypedRecord root() {
    check();
    return new TypedRecord(this, 0);
  }

  public final boolean isOpen() {
    checkThread();
    return open;
  }

  /** Releases the native result; idempotent on the owning thread. */
  @Override
  public final void close() {
    checkThread();
    if (open) {
      open = false;
      Runnable invalidator = assumptionInvalidator;
      if (invalidator != null) {
        assumptionInvalidator = null;
        invalidator.run();
      }
      release();
    }
  }
}
