package dev.elide.truffledata;

/** Ordered sequence of {@link AbstractRow}s sharing one {@link Schema}. */
public interface RowBatch {
  Schema schema();

  int size();

  AbstractRow row(int index);
}
