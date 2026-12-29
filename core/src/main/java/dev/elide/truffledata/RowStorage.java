package dev.elide.truffledata;

import org.jspecify.annotations.Nullable;

/** Direct typed ordinal reads over a row backing store. */
public interface RowStorage {
  Object get(int ordinal);

  boolean hasValue(int ordinal);

  long getLong(int ordinal);

  double getDouble(int ordinal);

  boolean getBoolean(int ordinal);

  /**
   * Allocation-free/PE-safe read of non-text slots; returns {@code null} when a slow path (such as
   * UTF-8 string decoding) is required.
   */
  default @Nullable Object readFast(int ordinal, Field.Kind expected) {
    return null;
  }

  /**
   * Direct UTF-16 or element length of field {@code ordinal} without materializing the value, or
   * {@code -1} to fall back to {@link #get(int)}.
   */
  default int valueLength(int ordinal) {
    return -1;
  }
}
