package dev.elide.truffledata;

import org.jspecify.annotations.Nullable;

/** Shared row base for owned and borrowed contract records. */
public abstract class AbstractRow {
  protected final Schema descriptor;

  protected AbstractRow(Schema descriptor) {
    this.descriptor = descriptor;
  }

  public final Schema schema() {
    return descriptor;
  }

  /** Read field {@code index} as a normalized contract value ({@link Missing} or {@link DataNull} when absent/null). */
  public abstract Object readValue(int index);

  /** Whether field {@code index} is present (not {@link Missing#INSTANCE}). */
  public boolean hasValue(int index) {
    return readValue(index) != Missing.INSTANCE;
  }

  /**
   * Optional layout-bound accessor hook for Truffle read nodes ({@code truffledata-truffle});
   * returns {@code null} when the default representation or library dispatch applies.
   */
  protected @Nullable Object boundAccessor(int ordinal) {
    return null;
  }

  /**
   * Whether this row borrows a closable owner. Scoped adapters override this constant predicate;
   * owned containers reject such rows until the adapter explicitly detaches them. Field validation
   * can still accept a scoped RECORD/ANY value for guest reads within its owner's lifetime.
   */
  protected boolean scoped() {
    return false;
  }

  /**
   * Optional transparent immutable backing for host-side payload accounting. The returned storage
   * must have the identical schema and values that {@link #readValue(int)} returns from this row,
   * including null and missing states. Strict mode checks this cooperation contract.
   */
  protected @Nullable SnapshotStorage payloadStorage() {
    return null;
  }
}
