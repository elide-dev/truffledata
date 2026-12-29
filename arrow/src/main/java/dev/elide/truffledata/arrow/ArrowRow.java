package dev.elide.truffledata.arrow;

import dev.elide.truffledata.AbstractRow;
import dev.elide.truffledata.Field;
import dev.elide.truffledata.RowStorage;
import java.util.Objects;
import org.jspecify.annotations.Nullable;

/**
 * Borrowed view of a batch row. Null fields are present. Duplicate labels require ordinal reads.
 */
public final class ArrowRow extends AbstractRow implements RowStorage {
  private final ArrowBatch batch;
  private final int index;

  ArrowRow(ArrowBatch batch, int index) {
    super(batch.schema);
    this.batch = batch;
    this.index = index;
  }

  public ArrowBatch batch() {
    return batch;
  }

  public int index() {
    return index;
  }

  @Override
  protected boolean scoped() {
    return true;
  }

  public boolean isNull(int field) {
    return batch.columns[field].isNull(index);
  }

  @Override
  public Object get(int field) {
    return batch.columns[field].get(index);
  }

  public Object read(int field) {
    return get(field);
  }

  @Override
  public Object readValue(int field) {
    return get(field);
  }

  @Override
  public boolean hasValue(int field) {
    batch.bytes();
    Objects.checkIndex(field, batch.columns.length);
    return true;
  }

  @Override
  public long getLong(int field) {
    return batch.columns[field].getLong(index);
  }

  @Override
  public double getDouble(int field) {
    return batch.columns[field].getDouble(index);
  }

  @Override
  public boolean getBoolean(int field) {
    return batch.columns[field].getBoolean(index);
  }

  public String getString(int field) {
    return batch.columns[field].getString(index);
  }

  public ArrowBinary getBinary(int field) {
    return batch.columns[field].getBinary(index);
  }

  @Override
  public @Nullable Object readFast(int field, Field.Kind expected) {
    return batch.columns[field].readFast(index, expected);
  }

  @Override
  public int valueLength(int field) {
    return batch.columns[field].length(index);
  }
}
