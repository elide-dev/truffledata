package dev.elide.truffledata.csv;

import dev.elide.truffledata.AbstractRow;
import dev.elide.truffledata.ContractViolation;
import dev.elide.truffledata.DataNull;
import dev.elide.truffledata.Field;
import dev.elide.truffledata.Missing;
import dev.elide.truffledata.RowStorage;
import dev.elide.truffledata.Schema;
import java.util.Objects;
import org.jspecify.annotations.Nullable;

/**
 * A view of one batch row. Rows are immutable and unconfined; members are named by the schema (the
 * header), elements by ordinal. Absent fields of flexible short rows read as {@link Missing}. Rows of
 * a mapped batch throw {@code IllegalStateException} on every read once its mapping is closed.
 */
public final class CsvRow extends AbstractRow implements RowStorage {
  final CsvBatch batch;
  final int index;

  CsvRow(CsvBatch batch, int index) {
    super(batch.schema);
    this.batch = batch;
    this.index = index;
  }

  public CsvBatch batch() {
    return batch;
  }

  public int index() {
    return index;
  }

  /** Stream data-record index of this row. */
  public long record() {
    return batch.firstRecord + index;
  }

  @Override
  protected boolean scoped() {
    return batch.mapped();
  }

  public boolean isNull(int column) {
    batch.checkLive();
    return batch.columns[column].state(index) == Column.NULL;
  }

  @Override
  public Object get(int column) {
    batch.checkLive();
    return value(batch, batch.columns[column], index);
  }

  @Override
  public Object readValue(int column) {
    return get(column);
  }

  @Override
  public boolean hasValue(int column) {
    batch.checkLive();
    return batch.columns[column].state(index) != Column.MISSING;
  }

  @Override
  public @Nullable Object readFast(int column, Field.Kind expected) {
    batch.checkLive();
    Column col = batch.columns[column];
    byte state = col.state(index);
    if (state != Column.PRESENT) return state == Column.NULL ? DataNull.INSTANCE : Missing.INSTANCE;
    if (expected == Field.Kind.STRING || col.spans != null) return null;
    long[] longs = col.longs;
    if (longs != null) return longs[index];
    double[] doubles = col.doubles;
    if (doubles != null) return doubles[index];
    return Objects.requireNonNull(col.booleans)[index];
  }

  // Each typed getter's fast path is a few loads and one length test (Column.present* is empty
  // unless every row is present on the heap), small enough for ahead-of-time compilers to inline
  // into a caller's loop; everything else takes the batch's checked path.

  /** Throws {@link ContractViolation} on null, missing or non-STRING. */
  public String getString(int column) {
    return batch.stringAt(index, column);
  }

  /**
   * The STRING cell as a new {@link CsvText} bound to this batch (no copy of the bytes for unescaped
   * heap cells). Throws {@link ContractViolation} on null, missing or non-STRING.
   */
  public CsvText getText(int column) {
    return batch.textAt(index, column, new CsvText());
  }

  /**
   * Binds the caller's reusable {@code into} to the STRING cell and returns it, so one text can
   * walk a batch without allocating. Throws {@link ContractViolation} on null, missing or non-STRING
   * (leaving {@code into} unchanged).
   */
  public CsvText getText(int column, CsvText into) {
    return batch.textAt(index, column, Objects.requireNonNull(into));
  }

  @Override
  public long getLong(int column) {
    long[] v = batch.columns[column].presentLongs;
    return index < v.length ? v[index] : batch.longSlow(index, column);
  }

  @Override
  public double getDouble(int column) {
    double[] v = batch.columns[column].presentDoubles;
    return index < v.length ? v[index] : batch.doubleSlow(index, column);
  }

  @Override
  public boolean getBoolean(int column) {
    boolean[] v = batch.columns[column].presentBooleans;
    return index < v.length ? v[index] : batch.booleanSlow(index, column);
  }

  static ContractViolation expected(Schema schema, int column, String kind) {
    return new ContractViolation(schema, column, kind);
  }

  static Object value(CsvBatch batch, Column column, int row) {
    byte state = column.state(row);
    if (state != Column.PRESENT) return state == Column.NULL ? DataNull.INSTANCE : Missing.INSTANCE;
    long[] spans = column.spans;
    if (spans != null) {
      long span = spans[row];
      return batch.dialect.textCells ? CsvText.of(batch, span) : CsvBatch.string(batch, span);
    }
    long[] longs = column.longs;
    if (longs != null) return longs[row];
    double[] doubles = column.doubles;
    if (doubles != null) return doubles[row];
    return Objects.requireNonNull(column.booleans)[row];
  }
}
