package dev.elide.truffledata.arrow;

import com.oracle.truffle.api.library.ExportLibrary;
import com.oracle.truffle.api.library.ExportMessage;
import com.oracle.truffle.api.nodes.UnexpectedResultException;
import dev.elide.truffledata.AbstractRow;
import dev.elide.truffledata.Accessor;
import dev.elide.truffledata.DataLibrary;
import dev.elide.truffledata.Schema;
import java.util.Objects;

/**
 * Borrowed view of a batch row. Null fields are present. Duplicate labels require ordinal reads.
 */
@ExportLibrary(DataLibrary.class)
public final class ArrowRow extends AbstractRow {
  private final ArrowBatch batch;
  private final int index;

  ArrowRow(ArrowBatch batch, int index) {
    super(batch.schema);
    this.batch = batch;
    this.index = index;
  }

  @Override
  protected boolean scoped() {
    return true;
  }

  @Override
  public Accessor accessor(int ordinal) {
    return descriptor.accessor(ArrowRow.class, ordinal, i -> new ColumnAccessor(descriptor, i));
  }

  @ExportMessage
  Schema getSchema() {
    return descriptor;
  }

  @ExportMessage
  public Object read(int field) {
    return batch.columns[field].get(index);
  }

  @ExportMessage
  boolean isPresent(int field) {
    batch.bytes();
    Objects.checkIndex(field, batch.columns.length);
    return true;
  }

  @ExportMessage
  long readLong(int field) throws UnexpectedResultException {
    return batch.columns[field].readLong(index);
  }

  @ExportMessage
  double readDouble(int field) throws UnexpectedResultException {
    return batch.columns[field].readDouble(index);
  }

  @ExportMessage
  boolean readBoolean(int field) throws UnexpectedResultException {
    return batch.columns[field].readBoolean(index);
  }

  private static final class ColumnAccessor extends Accessor {
    ColumnAccessor(Schema schema, int ordinal) {
      super(schema, ordinal, ArrowRow.class);
    }

    @Override
    public boolean accepts(Object row) {
      return row instanceof ArrowRow r && r.schema() == schema();
    }

    private ArrowRow checked(Object row) {
      if (!accepts(row)) throw mismatch();
      return (ArrowRow) row;
    }

    @Override
    public Object read(Object row) {
      return checked(row).read(ordinal());
    }

    @Override
    public boolean present(Object row) {
      return checked(row).isPresent(ordinal());
    }

    @Override
    public long readLong(Object row) throws UnexpectedResultException {
      return checked(row).readLong(ordinal());
    }

    @Override
    public double readDouble(Object row) throws UnexpectedResultException {
      return checked(row).readDouble(ordinal());
    }

    @Override
    public boolean readBoolean(Object row) throws UnexpectedResultException {
      return checked(row).readBoolean(ordinal());
    }

    @Override
    public int length(Object row) {
      ArrowRow r = checked(row);
      return r.batch.columns[ordinal()].length(r.index);
    }
  }
}
