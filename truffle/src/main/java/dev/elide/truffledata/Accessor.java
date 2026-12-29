package dev.elide.truffledata;

import com.oracle.truffle.api.CompilerDirectives;
import com.oracle.truffle.api.CompilerDirectives.TruffleBoundary;
import com.oracle.truffle.api.dsl.Idempotent;
import com.oracle.truffle.api.interop.InteropLibrary;
import com.oracle.truffle.api.interop.UnsupportedMessageException;
import com.oracle.truffle.api.nodes.UnexpectedResultException;
import dev.elide.truffledata.protobuf.GeneratedMessage;
import dev.elide.truffledata.protobuf.ProtoRow;
import dev.elide.truffledata.protobuf.ProtoTruffleExports;
import dev.elide.truffledata.protobuf.SlabRow;
import dev.elide.truffledata.truffle.TruffleData;
import java.util.Objects;
import java.util.function.IntFunction;
import org.jspecify.annotations.Nullable;

/**
 * Immutable read path for one field of one row layout. Instances are identity-stable per (layout,
 * ordinal), so read nodes cache them as partial-evaluation constants.
 */
public abstract class Accessor {
  static final boolean STRICT = Boolean.getBoolean("truffledata.strict");

  private final Schema schema;
  private final int ordinal;
  private final Field field;
  final @Nullable Class<? extends AbstractRow> exactRowClass;
  private @Nullable Accessor guestAccessor;

  protected Accessor(Schema schema, int ordinal) {
    this.schema = Objects.requireNonNull(schema);
    this.ordinal = Objects.checkIndex(ordinal, schema.size());
    this.field = schema.field(ordinal);
    this.exactRowClass = null;
  }

  protected Accessor(Schema schema, int ordinal, Class<? extends AbstractRow> exactRowClass) {
    this.schema = Objects.requireNonNull(schema);
    this.ordinal = Objects.checkIndex(ordinal, schema.size());
    this.field = schema.field(ordinal);
    this.exactRowClass = Objects.requireNonNull(exactRowClass);
  }

  /** Default library-backed accessor of {@code schema} at {@code ordinal}. */
  @TruffleBoundary
  public static Accessor of(Schema schema, int ordinal) {
    return schema.defaultAttachment(ordinal, i -> new LibraryAccessor(schema, i));
  }

  /** Identity-stable accessor cached on {@code schema} for {@code representation} and {@code ordinal}. */
  @TruffleBoundary
  public static Accessor of(
      Schema schema, Object representation, int ordinal, IntFunction<Accessor> factory) {
    return schema.attachment(
        representation,
        ordinal,
        i -> {
          Accessor created = Objects.requireNonNull(factory.apply(i));
          if (created.schema != schema || created.ordinal != i)
            throw new IllegalArgumentException("Accessor schema or ordinal mismatch");
          return created;
        });
  }

  /** Representation-bound accessor of {@code row} for {@code ordinal}. */
  @TruffleBoundary
  public static Accessor of(AbstractRow row, int ordinal) {
    Objects.checkIndex(ordinal, row.schema().size());
    Object custom = row.boundAccessor(ordinal);
    if (custom instanceof Accessor bound) return bound;
    if (row instanceof Batch.Row r)
      return r.schema()
          .attachment(Batch.Row.class, ordinal, i -> new CoreDataExports.BatchColumnAccessor(r.schema(), i));
    if (row instanceof ProtoRow r) return ProtoTruffleExports.protoAccessor(r, ordinal);
    if (row instanceof SlabRow r) return ProtoTruffleExports.slabAccessor(r, ordinal);
    if (row instanceof GeneratedMessage r) return ProtoTruffleExports.generatedAccessor(r, ordinal);
    if (row instanceof RowStorage) {
      Class<? extends AbstractRow> type = row.getClass();
      return row.schema()
          .attachment(type, ordinal, i -> new CoreDataExports.RowStorageAccessor(row.schema(), i, type));
    }
    return of(row.schema(), ordinal);
  }

  public final Schema schema() {
    return schema;
  }

  public final int ordinal() {
    return ordinal;
  }

  public final Field field() {
    return field;
  }

  /** Whether {@code row} has exactly this accessor's layout. Never throws. */
  public abstract boolean accepts(Object row);

  public abstract Object read(Object row);

  public boolean present(Object row) {
    return read(row) != Missing.INSTANCE;
  }

  public long readLong(Object row) throws UnexpectedResultException {
    Object value = read(row);
    if (value instanceof Long n) return n;
    throw new UnexpectedResultException(value);
  }

  public double readDouble(Object row) throws UnexpectedResultException {
    Object value = read(row);
    if (value instanceof Double n) return n;
    throw new UnexpectedResultException(value);
  }

  public boolean readBoolean(Object row) throws UnexpectedResultException {
    Object value = read(row);
    if (value instanceof Boolean b) return b;
    throw new UnexpectedResultException(value);
  }

  protected long readLongBound(Object row) throws UnexpectedResultException {
    assertAccepted(row);
    return readLong(row);
  }

  protected double readDoubleBound(Object row) throws UnexpectedResultException {
    assertAccepted(row);
    return readDouble(row);
  }

  protected boolean readBooleanBound(Object row) throws UnexpectedResultException {
    assertAccepted(row);
    return readBoolean(row);
  }

  protected int lengthBound(Object row) {
    assertAccepted(row);
    return length(row);
  }

  protected final void assertAccepted(Object row) {
    if (STRICT && !accepts(row)) {
      CompilerDirectives.transferToInterpreter();
      throw new AssertionError("Bound accessor read of a row it does not accept");
    }
  }

  public int length(Object row) {
    return lengthOf(read(row));
  }

  protected final int lengthOf(Object value) {
    if (value instanceof String text) return stringLength(text);
    if (value instanceof DataArray array) return arrayLength(array.size());
    return arrayLength(foreignLength(value));
  }

  protected final int stringLength(String text) {
    var bounds = field.constraints().length();
    if (bounds == null) return text.length();
    if (bounds.exact()) return bounds.min();
    return TruffleValues.stringLength(text, bounds.unit());
  }

  protected final int arrayLength(int size) {
    var bounds = field.constraints().length();
    return bounds != null && bounds.exact() ? bounds.min() : size;
  }

  protected final ContractViolation mismatch() {
    CompilerDirectives.transferToInterpreter();
    return new ContractViolation("Accessor layout mismatch");
  }

  @TruffleBoundary
  private static int foreignLength(Object value) {
    if (value instanceof OwnedArray owned) return owned.size();
    if (value instanceof BorrowedArray borrowed) return borrowed.size();
    Object guest = TruffleData.guest(value);
    InteropLibrary arrays = InteropLibrary.getUncached(guest);
    if (!arrays.hasArrayElements(guest))
      throw new ContractViolation("Expected a present non-null string or array");
    try {
      return Math.toIntExact(arrays.getArraySize(guest));
    } catch (UnsupportedMessageException e) {
      throw new ContractViolation("Array length unavailable");
    }
  }

  @TruffleBoundary
  static @Nullable Accessor bind(Object row, int ordinal) {
    if (row instanceof GuestViews.GuestRow g) {
      Accessor inner = bind(g.row, ordinal);
      return inner == null ? null : inner.forGuestRow();
    }
    if (!(row instanceof AbstractRow r) || ordinal < 0 || ordinal >= r.schema().size())
      return null;
    Accessor accessor = of(r, ordinal);
    if (accessor instanceof LibraryAccessor) return null;
    boolean accepted = accessor.accepts(row);
    var exact = accessor.exactRowClass;
    if (exact != null && accepted != (r.getClass() == exact && r.descriptor == accessor.schema))
      throw new IllegalStateException("Exact-layout accessor guard disagrees with accepts");
    return accepted ? accessor : null;
  }

  private synchronized Accessor forGuestRow() {
    Accessor cached = guestAccessor;
    if (cached == null) guestAccessor = cached = new CoreDataExports.GuestRowAccessor(this);
    return cached;
  }

  static boolean bound(@Nullable Accessor accessor, Object row) {
    if (accessor == null) return false;
    var exact = accessor.exactRowClass;
    if (exact != null)
      return row.getClass() == exact && ((AbstractRow) row).descriptor == accessor.schema;
    return accessor.accepts(row);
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

  @TruffleBoundary
  static void audit(Accessor accessor, Object value) {
    try {
      Values.validate(accessor.field, value);
    } catch (ContractViolation e) {
      throw new AssertionError("Accessor result contradicts its field contract", e);
    }
  }
}
