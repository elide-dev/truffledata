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
    int width = schema.size();
    int count = rows.size();
    limits.check(count, width);
    Column[] columns = new Column[width];
    Field[] fields = new Field[width];
    for (int i = 0; i < width; i++) {
      Field field = schema.field(i);
      fields[i] = field;
      columns[i] = new Column(field, count);
    }
    PayloadBudget budget = new PayloadBudget(limits);
    budget.cells((long) count * width);
    for (int r = 0; r < count; r++) {
      Object[] row = rows.get(r);
      if (row.length != width)
        throw new ContractViolation("Row width differs from contract");
      for (int c = 0; c < width; c++) {
        Object raw = row[c];
        Column col = columns[c];
        long[] longs = col.longs;
        if (longs != null && col.states == null && raw instanceof Long n) {
          long v = n;
          if (!col.unconstrained) Values.validateLong(fields[c], v);
          longs[r] = v;
        } else {
          setValidatedCell(col, fields[c], r, raw, budget);
        }
      }
    }
    return new Batch(schema, columns, count);
  }

  private static void setValidatedCell(
      Column col, Field field, int row, @Nullable Object raw, PayloadBudget budget) {
    Object value = Values.normalize(raw);
    budget.accept(value);
    Values.validate(field, value);
    col.set(row, value);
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
    int width = schema.size();
    limits.check(capacity, width);
    Column[] columns = new Column[width];
    Field[] fields = new Field[width];
    for (int i = 0; i < width; i++) {
      Field field = schema.field(i);
      fields[i] = field;
      columns[i] = new Column(field, capacity);
    }
    PayloadBudget budget = new PayloadBudget(limits, parent);
    int size = 0;
    while (size < capacity && source.next()) {
      budget.cells(width);
      for (int c = 0; c < width; c++) {
        Object raw = source.read(c);
        Column col = columns[c];
        long[] longs = col.longs;
        if (longs != null && col.states == null && raw instanceof Long n) {
          long v = n;
          if (!col.unconstrained) Values.validateLong(fields[c], v);
          longs[size] = v;
        } else {
          setValidatedCell(col, fields[c], size, raw, budget);
        }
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
    final boolean unconstrained;

    Column(Field field, int size) {
      longs = field.kind() == Field.Kind.INT64 ? new long[size] : null;
      objects = longs == null ? new Object[size] : null;
      states = field.nullable() || field.optional() ? new byte[size] : null;
      unconstrained = field.constraints() == Constraints.NONE;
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
