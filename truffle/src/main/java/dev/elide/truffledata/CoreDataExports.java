package dev.elide.truffledata;

import com.oracle.truffle.api.CompilerDirectives;
import com.oracle.truffle.api.CompilerDirectives.TruffleBoundary;
import com.oracle.truffle.api.dsl.Cached;
import com.oracle.truffle.api.dsl.Idempotent;
import com.oracle.truffle.api.dsl.Specialization;
import com.oracle.truffle.api.library.ExportLibrary;
import com.oracle.truffle.api.library.ExportMessage;
import com.oracle.truffle.api.nodes.UnexpectedResultException;
import java.util.Objects;

/** Default {@link DataLibrary} exports and bound column accessors for {@code truffledata-core} rows. */
final class CoreDataExports {
  private CoreDataExports() {}

  static final class GuestRowAccessor extends Accessor {
    private final Accessor delegate;

    GuestRowAccessor(Accessor delegate) {
      super(delegate.schema(), delegate.ordinal());
      this.delegate = delegate;
    }

    @Override
    public boolean accepts(Object row) {
      return row instanceof GuestViews.GuestRow g && bound(delegate, g.row);
    }

    private Object unwrap(Object row) {
      if (row instanceof GuestViews.GuestRow g) return g.row;
      throw mismatch();
    }

    @Override
    public Object read(Object row) {
      return delegate.read(unwrap(row));
    }

    @Override
    public boolean present(Object row) {
      return delegate.present(unwrap(row));
    }

    @Override
    public long readLong(Object row) throws UnexpectedResultException {
      return delegate.readLong(unwrap(row));
    }

    @Override
    public double readDouble(Object row) throws UnexpectedResultException {
      return delegate.readDouble(unwrap(row));
    }

    @Override
    public boolean readBoolean(Object row) throws UnexpectedResultException {
      return delegate.readBoolean(unwrap(row));
    }

    @Override
    public int length(Object row) {
      return delegate.length(unwrap(row));
    }
  }

  static final class BatchColumnAccessor extends Accessor {
    private final boolean requiredLong;

    BatchColumnAccessor(Schema schema, int ordinal) {
      super(schema, ordinal, Batch.Row.class);
      requiredLong = schema.requiredLong(ordinal);
    }

    @Override
    public boolean accepts(Object row) {
      return row instanceof Batch.Row r && r.descriptor == schema();
    }

    private Batch.Row row(Object row) {
      if (row instanceof Batch.Row r && r.descriptor == schema()) return r;
      throw mismatch();
    }

    private Batch.Row trusted(Object row) {
      assertAccepted(row);
      return (Batch.Row) row;
    }

    private Object valueOf(Batch.Row r) {
      return r.batch().column(ordinal()).read(r.index());
    }

    @Override
    public Object read(Object row) {
      return valueOf(row(row));
    }

    @Override
    public boolean present(Object row) {
      Batch.Row r = row(row);
      return r.batch().column(ordinal()).isPresent(r.index());
    }

    @Override
    public long readLong(Object row) throws UnexpectedResultException {
      return longOf(row(row));
    }

    @Override
    protected long readLongBound(Object row) throws UnexpectedResultException {
      return longOf(trusted(row));
    }

    private long longOf(Batch.Row r) throws UnexpectedResultException {
      Batch.Column column = r.batch().column(ordinal());
      if (requiredLong) return Objects.requireNonNull(column.longs)[r.index()];
      if (column.hasLong(r.index())) return column.longUnchecked(r.index());
      Object value = column.read(r.index());
      if (value instanceof Long n) return n;
      throw new UnexpectedResultException(value);
    }

    @Override
    protected double readDoubleBound(Object row) throws UnexpectedResultException {
      Object value = valueOf(trusted(row));
      if (value instanceof Double n) return n;
      throw new UnexpectedResultException(value);
    }

    @Override
    protected boolean readBooleanBound(Object row) throws UnexpectedResultException {
      Object value = valueOf(trusted(row));
      if (value instanceof Boolean b) return b;
      throw new UnexpectedResultException(value);
    }

    @Override
    protected int lengthBound(Object row) {
      return lengthOf(valueOf(trusted(row)));
    }
  }

  static final class RowStorageAccessor extends Accessor {
    private final Class<? extends AbstractRow> rowType;
    private final Field.Kind kind;

    RowStorageAccessor(Schema schema, int ordinal, Class<? extends AbstractRow> rowType) {
      super(schema, ordinal, rowType);
      this.rowType = rowType;
      this.kind = schema.field(ordinal).kind();
    }

    @Override
    public boolean accepts(Object row) {
      return row.getClass() == rowType && ((AbstractRow) row).descriptor == schema();
    }

    private RowStorage checked(Object row) {
      if (!accepts(row)) throw mismatch();
      return (RowStorage) CompilerDirectives.castExact(row, rowType);
    }

    private RowStorage trusted(Object row) {
      assertAccepted(row);
      return (RowStorage) CompilerDirectives.castExact(row, rowType);
    }

    @TruffleBoundary
    private static Object readSlow(RowStorage row, int ordinal) {
      return row.get(ordinal);
    }

    @Override
    public Object read(Object row) {
      RowStorage r = checked(row);
      Object fast = r.readFast(ordinal(), kind);
      return fast != null ? fast : readSlow(r, ordinal());
    }

    @Override
    public boolean present(Object row) {
      return ((AbstractRow) checked(row)).hasValue(ordinal());
    }

    @Override
    public long readLong(Object row) throws UnexpectedResultException {
      RowStorage r = checked(row);
      try {
        return r.getLong(ordinal());
      } catch (ContractViolation invalid) {
        throw new UnexpectedResultException(readSlow(r, ordinal()));
      }
    }

    @Override
    protected long readLongBound(Object row) throws UnexpectedResultException {
      return trusted(row).getLong(ordinal());
    }

    @Override
    public double readDouble(Object row) throws UnexpectedResultException {
      RowStorage r = checked(row);
      try {
        return r.getDouble(ordinal());
      } catch (ContractViolation invalid) {
        throw new UnexpectedResultException(readSlow(r, ordinal()));
      }
    }

    @Override
    protected double readDoubleBound(Object row) throws UnexpectedResultException {
      return trusted(row).getDouble(ordinal());
    }

    @Override
    public boolean readBoolean(Object row) throws UnexpectedResultException {
      RowStorage r = checked(row);
      try {
        return r.getBoolean(ordinal());
      } catch (ContractViolation invalid) {
        throw new UnexpectedResultException(readSlow(r, ordinal()));
      }
    }

    @Override
    protected boolean readBooleanBound(Object row) throws UnexpectedResultException {
      return trusted(row).getBoolean(ordinal());
    }

    @Override
    public int length(Object row) {
      return lengthIn(checked(row));
    }

    @Override
    protected int lengthBound(Object row) {
      return lengthIn(trusted(row));
    }

    private int lengthIn(RowStorage r) {
      int direct = r.valueLength(ordinal());
      if (direct >= 0) {
        var bounds = field().constraints().length();
        if (bounds != null && bounds.exact()) return bounds.min();
        if (bounds == null) return direct;
      }
      return lengthOf(readSlow(r, ordinal()));
    }
  }

  @ExportLibrary(value = DataLibrary.class, receiverType = Batch.Row.class)
  static final class BatchRowDataExports {
    @Idempotent
    static boolean requiredLong(Schema schema, int index) {
      return schema.requiredLong(index);
    }

    @ExportMessage
    static Schema getSchema(Batch.Row row) {
      return row.schema();
    }

    @ExportMessage
    static Object read(Batch.Row row, int field) {
      return row.get(field);
    }

    @ExportMessage
    static class ReadLong {
      @Specialization(
          guards = {
            "row.descriptor == schema",
            "field == cachedField",
            "requiredLong(schema, cachedField)"
          },
          limit = "3")
      static long required(
          Batch.Row row,
          int field,
          @Cached("row.descriptor") Schema schema,
          @Cached("field") int cachedField) {
        return Objects.requireNonNull(row.batch().column(cachedField).longs)[row.index()];
      }

      @Specialization(replaces = "required")
      static long generic(Batch.Row row, int field) throws UnexpectedResultException {
        Batch.Column col = row.batch().column(field);
        if (col.hasLong(row.index())) return col.longUnchecked(row.index());
        Object value = col.read(row.index());
        if (value instanceof Long n) return n;
        throw new UnexpectedResultException(value);
      }
    }

    @ExportMessage
    static boolean isPresent(Batch.Row row, int field) {
      return row.hasValue(field);
    }
  }

  @ExportLibrary(value = DataLibrary.class, receiverType = AbstractRow.class)
  static final class AbstractRowDataExports {
    static Class<? extends AbstractRow> rowClass(AbstractRow row) {
      return row.getClass();
    }

    @Idempotent
    static boolean isRowStorage(Class<? extends AbstractRow> type) {
      return RowStorage.class.isAssignableFrom(type);
    }

    @Idempotent
    static boolean requiredLong(Schema schema, int index) {
      return schema.requiredLong(index);
    }

    @Idempotent
    static boolean requiredDouble(Schema schema, int index) {
      return schema.requiredDouble(index);
    }

    @Idempotent
    static boolean requiredBoolean(Schema schema, int index) {
      return schema.requiredBoolean(index);
    }

    static Field.Kind fieldKind(Schema schema, int index) {
      return schema.field(index).kind();
    }

    @TruffleBoundary
    private static Object readSlow(AbstractRow row, int field) {
      return row.readValue(field);
    }

    @ExportMessage
    static Schema getSchema(AbstractRow row) {
      return row.schema();
    }

    @ExportMessage
    static class Read {
      @Specialization(
          guards = {
            "rowClass(row) == cachedClass",
            "row.descriptor == schema",
            "field == cachedField"
          },
          limit = "3")
      static Object cached(
          AbstractRow row,
          int field,
          @Cached("rowClass(row)") Class<? extends AbstractRow> cachedClass,
          @Cached("row.descriptor") Schema schema,
          @Cached("field") int cachedField,
          @Cached("fieldKind(schema, cachedField)") Field.Kind kind) {
        AbstractRow exact = CompilerDirectives.castExact(row, cachedClass);
        if (isRowStorage(cachedClass)
            && (kind == Field.Kind.INT64
                || kind == Field.Kind.FLOAT64
                || kind == Field.Kind.BOOLEAN
                || kind == Field.Kind.ARRAY
                || kind == Field.Kind.RECORD)) {
          Object fast = ((RowStorage) exact).readFast(cachedField, kind);
          if (fast != null) return fast;
        }
        return readSlow(exact, cachedField);
      }

      @Specialization(replaces = "cached")
      static Object generic(AbstractRow row, int field) {
        return readSlow(row, field);
      }
    }

    @ExportMessage
    static class ReadLong {
      @Specialization(
          guards = {
            "rowClass(row) == cachedClass",
            "isRowStorage(cachedClass)",
            "row.descriptor == schema",
            "field == cachedField",
            "requiredLong(schema, cachedField)"
          },
          limit = "3")
      static long required(
          AbstractRow row,
          int field,
          @Cached("rowClass(row)") Class<? extends AbstractRow> cachedClass,
          @Cached("row.descriptor") Schema schema,
          @Cached("field") int cachedField) {
        return ((RowStorage) CompilerDirectives.castExact(row, cachedClass)).getLong(cachedField);
      }

      @Specialization(replaces = "required")
      static long generic(AbstractRow row, int field) throws UnexpectedResultException {
        if (row instanceof RowStorage storage) {
          try {
            return storage.getLong(field);
          } catch (ContractViolation invalid) {
            throw new UnexpectedResultException(readSlow(row, field));
          }
        }
        Object value = readSlow(row, field);
        if (value instanceof Long n) return n;
        throw new UnexpectedResultException(value);
      }
    }

    @ExportMessage
    static class ReadDouble {
      @Specialization(
          guards = {
            "rowClass(row) == cachedClass",
            "isRowStorage(cachedClass)",
            "row.descriptor == schema",
            "field == cachedField",
            "requiredDouble(schema, cachedField)"
          },
          limit = "3")
      static double required(
          AbstractRow row,
          int field,
          @Cached("rowClass(row)") Class<? extends AbstractRow> cachedClass,
          @Cached("row.descriptor") Schema schema,
          @Cached("field") int cachedField) {
        return ((RowStorage) CompilerDirectives.castExact(row, cachedClass))
            .getDouble(cachedField);
      }

      @Specialization(replaces = "required")
      static double generic(AbstractRow row, int field) throws UnexpectedResultException {
        if (row instanceof RowStorage storage) {
          try {
            return storage.getDouble(field);
          } catch (ContractViolation invalid) {
            throw new UnexpectedResultException(readSlow(row, field));
          }
        }
        Object value = readSlow(row, field);
        if (value instanceof Double n) return n;
        throw new UnexpectedResultException(value);
      }
    }

    @ExportMessage
    static class ReadBoolean {
      @Specialization(
          guards = {
            "rowClass(row) == cachedClass",
            "isRowStorage(cachedClass)",
            "row.descriptor == schema",
            "field == cachedField",
            "requiredBoolean(schema, cachedField)"
          },
          limit = "3")
      static boolean required(
          AbstractRow row,
          int field,
          @Cached("rowClass(row)") Class<? extends AbstractRow> cachedClass,
          @Cached("row.descriptor") Schema schema,
          @Cached("field") int cachedField) {
        return ((RowStorage) CompilerDirectives.castExact(row, cachedClass))
            .getBoolean(cachedField);
      }

      @Specialization(replaces = "required")
      static boolean generic(AbstractRow row, int field) throws UnexpectedResultException {
        if (row instanceof RowStorage storage) {
          try {
            return storage.getBoolean(field);
          } catch (ContractViolation invalid) {
            throw new UnexpectedResultException(readSlow(row, field));
          }
        }
        Object value = readSlow(row, field);
        if (value instanceof Boolean b) return b;
        throw new UnexpectedResultException(value);
      }
    }

    @ExportMessage
    static class IsPresent {
      @Specialization(guards = "rowClass(row) == cachedClass", limit = "3")
      static boolean cached(
          AbstractRow row,
          int field,
          @Cached("rowClass(row)") Class<? extends AbstractRow> cachedClass) {
        AbstractRow exact = CompilerDirectives.castExact(row, cachedClass);
        return isRowStorage(cachedClass)
            ? ((RowStorage) exact).hasValue(field)
            : hasSlow(exact, field);
      }

      @Specialization(replaces = "cached")
      static boolean generic(AbstractRow row, int field) {
        return hasSlow(row, field);
      }

      @TruffleBoundary
      private static boolean hasSlow(AbstractRow row, int field) {
        return row.hasValue(field);
      }
    }
  }
}
