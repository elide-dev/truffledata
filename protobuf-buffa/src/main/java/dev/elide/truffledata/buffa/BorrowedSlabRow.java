package dev.elide.truffledata.buffa;

import static dev.elide.truffledata.protobuf.SlabFormat.*;

import com.oracle.truffle.api.dsl.Cached;
import com.oracle.truffle.api.dsl.Specialization;
import com.oracle.truffle.api.library.ExportLibrary;
import com.oracle.truffle.api.library.ExportMessage;
import com.oracle.truffle.api.nodes.UnexpectedResultException;
import dev.elide.truffledata.*;
import dev.elide.truffledata.protobuf.*;
import java.util.Objects;

/** Scoped record flyweight over a session arena; reads check its decode epoch. */
@ExportLibrary(DataLibrary.class)
public class BorrowedSlabRow extends TruffleRow implements ProtoAccess {
  private static final DataArray EMPTY = new DataArray(new Object[0]);
  final SlabSession owner;
  final Layout layout;
  final int type;
  final int record;
  final long epoch;
  final boolean expanded;

  BorrowedSlabRow(SlabSession owner, long epoch, int type, int record) {
    this(owner, epoch, type, record, false);
  }

  BorrowedSlabRow(SlabSession owner, long epoch, int type, int record, boolean expanded) {
    super(owner.layout.plan(type).schema());
    this.owner = owner;
    this.epoch = epoch;
    layout = owner.layout;
    this.type = type;
    this.record = record;
    this.expanded = expanded;
  }

  @Override
  protected final boolean scoped() {
    return true;
  }

  public SlabRow snapshot() {
    return owner.retain(epoch, type, record);
  }

  @Override
  public final ProtoPlan plan() {
    return layout.plan(type);
  }

  @Override
  public final boolean has(int ordinal) {
    owner.check(epoch);
    Objects.checkIndex(ordinal, plan().size());
    return owner.present(record, ordinal);
  }

  @Override
  public final Object get(int ordinal) {
    owner.check(epoch);
    Objects.checkIndex(ordinal, plan().size());
    return getChecked(ordinal);
  }

  private Object getChecked(int ordinal) {
    var field = plan().field(ordinal);
    if (!field.repeated()) owner.requireValue(type, ordinal, expanded);
    if (!owner.present(record, ordinal)) return field.repeated() ? EMPTY : field.defaultValue();
    int at = record + layout.slot(type, ordinal);
    if (field.repeated()) return owner.array(epoch, type, ordinal, owner.word(at), expanded);
    return owner.value(epoch, type, ordinal, at, expanded);
  }

  @Override
  public final long getLong(int ordinal) {
    owner.check(epoch);
    owner.requireValue(type, ordinal, expanded);
    var field = plan().field(ordinal);
    if (field.repeated()) throw new ContractViolation("Expected INT64");
    if (!owner.present(record, ordinal)) {
      if (field.defaultValue() instanceof Long n) return n;
      throw new ContractViolation("Expected INT64");
    }
    int at = record + layout.slot(type, ordinal);
    return switch (field.kind()) {
      case INT32, SINT32, SFIXED32, ENUM -> owner.word(at);
      case UINT32, FIXED32 -> Integer.toUnsignedLong(owner.word(at));
      case INT64, SINT64, SFIXED64 -> owner.wide(at);
      default -> throw new ContractViolation("Expected INT64");
    };
  }

  @Override
  public final double getDouble(int ordinal) {
    owner.check(epoch);
    owner.requireValue(type, ordinal, expanded);
    var field = plan().field(ordinal);
    if (field.repeated()) throw new ContractViolation("Expected FLOAT64");
    if (!owner.present(record, ordinal) && field.defaultValue() instanceof Double value)
      return value;
    int at = record + layout.slot(type, ordinal);
    return switch (field.kind()) {
      case FLOAT -> (double) Float.intBitsToFloat(owner.word(at));
      case DOUBLE -> Double.longBitsToDouble(owner.wide(at));
      default -> throw new ContractViolation("Expected FLOAT64");
    };
  }

  @Override
  public final boolean getBoolean(int ordinal) {
    owner.check(epoch);
    owner.requireValue(type, ordinal, expanded);
    var field = plan().field(ordinal);
    if (field.repeated() || field.kind() != ProtoPlan.Kind.BOOL)
      throw new ContractViolation("Expected BOOLEAN");
    return owner.present(record, ordinal)
        ? owner.word(record + layout.slot(type, ordinal)) != 0
        : (Boolean) field.defaultValue();
  }

  @Override
  public final int getSize(int ordinal) {
    owner.check(epoch);
    var field = plan().field(ordinal);
    if (!field.repeated()) owner.requireValue(type, ordinal, expanded);
    if (!field.repeated() && field.kind() != ProtoPlan.Kind.BYTES)
      throw new ContractViolation("Expected array");
    if (!owner.present(record, ordinal))
      return field.repeated() ? 0 : ((DataArray) field.defaultValue()).size();
    int offset = owner.word(record + layout.slot(type, ordinal));
    return field.repeated() ? owner.word(offset) : owner.length(offset);
  }

  /** UTF-16 length, read directly from the validated string header. */
  public final int stringLength(int ordinal) {
    owner.check(epoch);
    owner.requireValue(type, ordinal, expanded);
    var field = plan().field(ordinal);
    if (field.repeated() || field.kind() != ProtoPlan.Kind.STRING)
      throw new ContractViolation("Expected string");
    return owner.present(record, ordinal)
        ? owner.utf16(owner.word(record + layout.slot(type, ordinal)))
        : ((String) field.defaultValue()).length();
  }

  /** Defensive copy of this record's preserved unknown fields. */
  public final byte[] unknownFieldBytes() {
    owner.check(epoch);
    int span = owner.unknown(record);
    return span == 0 ? new byte[0] : owner.copy(span + UNKNOWN_BYTES, owner.word(span));
  }

  /** Whether this live record retains raw unknown wire bytes, without copying or allocating. */
  public final boolean hasUnknownFields() {
    return unknownFieldByteCount() != 0;
  }

  /**
   * Number of raw unknown wire bytes retained by this live record, without copying or allocating.
   * Includes empty unknown groups; excludes declared child records' unknown fields. This is a
   * storage query, not a semantic equality or canonicalization operation.
   */
  public final int unknownFieldByteCount() {
    owner.check(epoch);
    int span = owner.unknown(record);
    return span == 0 ? 0 : owner.word(span);
  }

  @Override
  public final Accessor accessor(int ordinal) {
    return Accessor.of(descriptor, layout, ordinal, i -> new Slot(layout, type, i));
  }

  private static final class Slot extends Accessor {
    private final Layout layout;
    private final int type;
    private final int offset;
    private final ProtoPlan.FieldPlan planField;

    Slot(Layout layout, int type, int ordinal) {
      super(layout.plan(type).schema(), ordinal);
      this.layout = layout;
      this.type = type;
      offset = layout.slot(type, ordinal);
      planField = layout.plan(type).field(ordinal);
    }

    @Override
    public boolean accepts(Object row) {
      return row instanceof BorrowedSlabRow r && r.layout == layout && r.type == type;
    }

    private BorrowedSlabRow row(Object value) {
      if (value instanceof BorrowedSlabRow r && r.layout == layout && r.type == type)
        return live(r);
      throw mismatch();
    }

    /**
     * A row the read node's guard already admitted. Only the layout check is skipped: the borrowed
     * lifetime is still checked against the owner's epoch on every read.
     */
    private BorrowedSlabRow trusted(Object value) {
      assertAccepted(value);
      return live((BorrowedSlabRow) value);
    }

    private static BorrowedSlabRow live(BorrowedSlabRow r) {
      r.owner.check(r.epoch);
      return r;
    }

    @Override
    public Object read(Object value) {
      return row(value).getChecked(ordinal());
    }

    private boolean has(BorrowedSlabRow row) {
      return row.owner.present(row.record, ordinal());
    }

    @Override
    public long readLong(Object value) throws UnexpectedResultException {
      return longOf(row(value));
    }

    @Override
    protected long readLongBound(Object value) throws UnexpectedResultException {
      return longOf(trusted(value));
    }

    private long longOf(BorrowedSlabRow r) throws UnexpectedResultException {
      r.owner.requireValue(type, ordinal(), r.expanded);
      if (planField.repeated()) throw new UnexpectedResultException(r.get(ordinal()));
      if (!has(r) && planField.defaultValue() instanceof Long n) return n;
      int at = r.record + offset;
      return switch (planField.kind()) {
        case INT32, SINT32, SFIXED32, ENUM -> r.owner.word(at);
        case UINT32, FIXED32 -> Integer.toUnsignedLong(r.owner.word(at));
        case INT64, SINT64, SFIXED64 -> r.owner.wide(at);
        default -> throw new UnexpectedResultException(r.get(ordinal()));
      };
    }

    @Override
    public double readDouble(Object value) throws UnexpectedResultException {
      return doubleOf(row(value));
    }

    @Override
    protected double readDoubleBound(Object value) throws UnexpectedResultException {
      return doubleOf(trusted(value));
    }

    private double doubleOf(BorrowedSlabRow r) throws UnexpectedResultException {
      r.owner.requireValue(type, ordinal(), r.expanded);
      if (planField.repeated()) throw new UnexpectedResultException(r.get(ordinal()));
      if (!has(r) && planField.defaultValue() instanceof Double n) return n;
      int at = r.record + offset;
      return switch (planField.kind()) {
        case FLOAT -> (double) Float.intBitsToFloat(r.owner.word(at));
        case DOUBLE -> Double.longBitsToDouble(r.owner.wide(at));
        default -> throw new UnexpectedResultException(r.get(ordinal()));
      };
    }

    @Override
    public boolean readBoolean(Object value) throws UnexpectedResultException {
      return booleanOf(row(value));
    }

    @Override
    protected boolean readBooleanBound(Object value) throws UnexpectedResultException {
      return booleanOf(trusted(value));
    }

    private boolean booleanOf(BorrowedSlabRow r) throws UnexpectedResultException {
      r.owner.requireValue(type, ordinal(), r.expanded);
      if (planField.repeated() || planField.kind() != ProtoPlan.Kind.BOOL)
        throw new UnexpectedResultException(r.get(ordinal()));
      return has(r) ? r.owner.word(r.record + offset) != 0 : (Boolean) planField.defaultValue();
    }

    @Override
    public int length(Object value) {
      return lengthIn(row(value));
    }

    @Override
    protected int lengthBound(Object value) {
      return lengthIn(trusted(value));
    }

    private int lengthIn(BorrowedSlabRow r) {
      if (!planField.repeated()) r.owner.requireValue(type, ordinal(), r.expanded);
      if (planField.repeated())
        return arrayLength(has(r) ? r.owner.word(r.owner.word(r.record + offset)) : 0);
      if (planField.kind() == ProtoPlan.Kind.BYTES)
        return arrayLength(
            has(r)
                ? r.owner.length(r.owner.word(r.record + offset))
                : ((DataArray) planField.defaultValue()).size());
      var bounds = field().constraints().length();
      if (planField.kind() == ProtoPlan.Kind.STRING && bounds == null)
        return has(r)
            ? r.owner.utf16(r.owner.word(r.record + offset))
            : ((String) planField.defaultValue()).length();
      return lengthOf(r.get(ordinal()));
    }
  }

  @ExportMessage
  final Schema getSchema() {
    return descriptor;
  }

  @ExportMessage
  static class Read {
    static ProtoPlan.FieldPlan fieldPlan(Layout layout, int type, int ordinal) {
      return layout.plan(type).field(ordinal);
    }

    static int slotOffset(Layout layout, int type, int ordinal) {
      return layout.slot(type, ordinal);
    }

    @Specialization(
        guards = {"row.layout == layout", "row.type == cachedType", "index == cachedIndex"},
        limit = "3")
    static Object cached(
        BorrowedSlabRow row,
        int index,
        @Cached("row.layout") Layout layout,
        @Cached("row.type") int cachedType,
        @Cached("index") int cachedIndex,
        @Cached("fieldPlan(layout, cachedType, cachedIndex)") ProtoPlan.FieldPlan field,
        @Cached("slotOffset(layout, cachedType, cachedIndex)") int slot) {
      row.owner.check(row.epoch);
      if (!field.repeated()) row.owner.requireValue(cachedType, cachedIndex, row.expanded);
      if (!row.owner.present(row.record, cachedIndex))
        return field.repeated() ? EMPTY : field.defaultValue();
      int at = row.record + slot;
      if (field.repeated())
        return row.owner.array(row.epoch, cachedType, cachedIndex, row.owner.word(at), row.expanded);
      return row.owner.value(row.epoch, cachedType, cachedIndex, field.kind(), at, row.expanded);
    }

    @Specialization(replaces = "cached")
    static Object generic(BorrowedSlabRow row, int index) {
      return row.get(index);
    }
  }

  @ExportMessage
  final long readLong(int index) throws UnexpectedResultException {
    try {
      return getLong(index);
    } catch (ContractViolation invalid) {
      throw new UnexpectedResultException(get(index));
    }
  }

  @ExportMessage
  final double readDouble(int index) throws UnexpectedResultException {
    try {
      return getDouble(index);
    } catch (ContractViolation invalid) {
      throw new UnexpectedResultException(get(index));
    }
  }

  @ExportMessage
  final boolean readBoolean(int index) throws UnexpectedResultException {
    try {
      return getBoolean(index);
    } catch (ContractViolation invalid) {
      throw new UnexpectedResultException(get(index));
    }
  }
}
