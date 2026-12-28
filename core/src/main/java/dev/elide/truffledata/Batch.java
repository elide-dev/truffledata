package dev.elide.truffledata;

import java.util.List;
import java.util.Objects;
import org.jspecify.annotations.Nullable;

/** Immutable column storage. Retained rows remain valid after cursor advancement and close. */
public final class Batch implements RowBatch {
  private final Schema schema;
  private final Column[] columns;
  private final int size;

  private Batch(Schema schema, Column[] columns, int size) {
    this.schema = schema;
    this.columns = columns;
    this.size = size;
  }

  public static Batch copyOf(Schema schema, List<Object[]> rows, Limits limits) {
    limits.check(rows.size(), schema.size());
    Column[] columns = new Column[schema.size()];
    for (int i = 0; i < columns.length; i++) columns[i] = new Column(schema.field(i), rows.size());
    PayloadBudget budget = new PayloadBudget(limits);
    budget.cells((long) rows.size() * schema.size());
    for (int r = 0; r < rows.size(); r++) {
      Object[] row = rows.get(r);
      if (row.length != schema.size())
        throw new ContractViolation("Row width differs from contract");
      for (int c = 0; c < columns.length; c++) {
        Object value = Values.normalize(row[c]);
        budget.accept(value);
        Values.validate(schema.field(c), value);
        columns[c].set(r, value);
      }
    }
    return new Batch(schema, columns, rows.size());
  }

  /** Synchronous source; column indexes are zero-based. The caller owns source cleanup. */
  public interface Source<E extends Exception> {
    boolean next() throws E;

    @Nullable Object read(int column) throws E;
  }

  /**
   * Fill immutable columns directly, validating each cell once. Capacity is retained without
   * trimming/copying; callers should choose a bounded capacity appropriate to their fetch size. No
   * source reference is retained. A short batch means the source is exhausted.
   */
  public static <E extends Exception> Batch read(
      Schema schema, int capacity, Limits limits, Source<E> source) throws E {
    return read(schema, capacity, limits, source, null);
  }

  /** As above, also charging a thread-confined cumulative parent during the same payload walk. */
  public static <E extends Exception> Batch read(
      Schema schema, int capacity, Limits limits, Source<E> source, @Nullable PayloadBudget parent)
      throws E {
    if (capacity <= 0) throw new IllegalArgumentException("Capacity must be positive");
    limits.check(capacity, schema.size());
    Column[] columns = new Column[schema.size()];
    for (int i = 0; i < columns.length; i++) columns[i] = new Column(schema.field(i), capacity);
    PayloadBudget budget = new PayloadBudget(limits, parent);
    int size = 0;
    while (size < capacity && source.next()) {
      budget.cells(schema.size());
      for (int c = 0; c < columns.length; c++) {
        Object value = Values.normalize(source.read(c));
        budget.accept(value);
        columns[c].set(size, Values.validate(schema.field(c), value));
      }
      size++;
    }
    return new Batch(schema, columns, size);
  }

  public int size() {
    return size;
  }

  public Schema schema() {
    return schema;
  }

  public Row row(int index) {
    Objects.checkIndex(index, size);
    return new Row(this, index);
  }

  Column column(int index) {
    return columns[index];
  }

  static final class Column {
    final long @Nullable [] longs;
    final @Nullable Object @Nullable [] objects;
    final byte @Nullable [] states;

    Column(Field field, int size) {
      longs = field.kind() == Field.Kind.INT64 ? new long[size] : null;
      objects = longs == null ? new Object[size] : null;
      states = field.nullable() || field.optional() ? new byte[size] : null;
    }

    void set(int index, Object value) {
      if (value == DataNull.INSTANCE || value == Missing.INSTANCE) {
        Objects.requireNonNull(states)[index] = (byte) (value == DataNull.INSTANCE ? 1 : 2);
      } else if (longs != null) longs[index] = (Long) value;
      else Objects.requireNonNull(objects)[index] = value;
    }

    Object read(int index) {
      if (states != null && states[index] != 0)
        return states[index] == 1 ? DataNull.INSTANCE : Missing.INSTANCE;
      return longs != null
          ? longs[index]
          : Objects.requireNonNull(Objects.requireNonNull(objects)[index]);
    }

    boolean hasLong(int index) {
      return longs != null && (states == null || states[index] == 0);
    }

    long longUnchecked(int index) {
      return Objects.requireNonNull(longs)[index];
    }

    boolean isPresent(int index) {
      return states == null || states[index] != 2;
    }
  }

  public static final class Row extends AbstractRow implements SnapshotStorage, RowStorage {
    private final Batch batch;
    private final int index;

    private Row(Batch batch, int index) {
      super(batch.schema);
      this.batch = batch;
      this.index = index;
    }

    Batch batch() {
      return batch;
    }

    int index() {
      return index;
    }

    @Override
    public void acceptPayload(PayloadBudget budget, int depth) {
      for (int i = 0; i < batch.columns.length; i++) {
        Field.Kind kind = descriptor.field(i).kind();
        if (kind != Field.Kind.INT64 && kind != Field.Kind.FLOAT64 && kind != Field.Kind.BOOLEAN)
          budget.accept(batch.columns[i].read(index), depth);
      }
    }

    /** Read one ordinal from this immutable row without going through library dispatch. */
    @Override
    public Object get(int field) {
      return batch.columns[field].read(index);
    }

    @Override
    public Object readValue(int field) {
      return get(field);
    }

    @Override
    public boolean hasValue(int field) {
      return batch.columns[field].isPresent(index);
    }

    @Override
    public long getLong(int field) {
      Column col = batch.columns[field];
      if (col.hasLong(index)) return col.longUnchecked(index);
      Object value = col.read(index);
      if (value instanceof Long n) return n;
      throw new ContractViolation("Expected INT64");
    }

    @Override
    public double getDouble(int field) {
      Object value = get(field);
      if (value instanceof Double n) return n;
      throw new ContractViolation("Expected FLOAT64");
    }

    @Override
    public boolean getBoolean(int field) {
      Object value = get(field);
      if (value instanceof Boolean b) return b;
      throw new ContractViolation("Expected BOOLEAN");
    }
  }
}
