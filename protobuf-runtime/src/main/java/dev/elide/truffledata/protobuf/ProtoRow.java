package dev.elide.truffledata.protobuf;

import dev.elide.truffledata.*;
import java.util.*;
import org.jspecify.annotations.Nullable;

/** Immutable native message: readable defaults, separate protobuf presence, no retained Message. */
public final class ProtoRow extends AbstractRow implements ProtoAccess {
  private static final byte[] NO_UNKNOWN_FIELDS = new byte[0];
  private static final DataArray EMPTY_REPEATED = new DataArray(new Object[0]);
  private final ProtoPlan plan;
  final Object storage;
  // Compact integer rows use this word for their first value; other rows use presence bits.
  private final long presence;
  private volatile @Nullable Object wireState;

  private static final class WireMetadata {
    final byte[] unknown;
    final long @Nullable [] spill;
    int sizeComplement;

    WireMetadata(byte[] unknown, long @Nullable [] spill) {
      this.unknown = unknown;
      this.spill = spill;
    }
  }

  int cachedSize() {
    Object state = wireState;
    if (state instanceof Integer size) return size;
    return state instanceof WireMetadata metadata ? ~metadata.sizeComplement : -1;
  }

  void cacheSize(int size) {
    if (wireState instanceof WireMetadata metadata) metadata.sizeComplement = ~size;
    else wireState = size;
  }

  private ProtoRow(
      ProtoPlan plan,
      Object[] values,
      long presence,
      long @Nullable [] spill,
      byte[] unknown,
      boolean owned) {
    super(plan.schema());
    this.plan = plan;
    if (plan.compactScalars) {
      long first = (Long) Values.validate(plan.schema().field(0), values[0]);
      storage =
          values.length == 2 ? Values.validate(plan.schema().field(1), values[1]) : Long.valueOf(0);
      this.presence = first;
    } else {
      storage = plan.storage(values);
      this.presence = presence;
    }
    byte[] retained = unknown.length == 0 ? NO_UNKNOWN_FIELDS : owned ? unknown : unknown.clone();
    if (spill != null || retained.length != 0)
      wireState = new WireMetadata(retained, spill == null || owned ? spill : spill.clone());
  }

  /** Only the bounded scalar decoder calls this constructor after validating wire values. */
  ProtoRow(ProtoPlan plan, long first, long second) {
    super(plan.schema());
    this.plan = plan;
    storage = second;
    presence = first;
  }

  static ProtoRow decoded(
      ProtoPlan plan,
      Object[] values,
      long presence,
      long @Nullable [] spill,
      byte @Nullable [] unknown) {
    return new ProtoRow(
        plan, values, presence, spill, unknown == null ? NO_UNKNOWN_FIELDS : unknown, true);
  }

  static boolean present(long presence, long @Nullable [] spill, int ordinal) {
    long word = ordinal < 64 ? presence : Objects.requireNonNull(spill)[(ordinal >>> 6) - 1];
    return (word & (1L << ordinal)) != 0;
  }

  static long withPresence(long presence, long @Nullable [] spill, int ordinal, boolean set) {
    long mask = 1L << ordinal;
    if (ordinal < 64) return set ? presence | mask : presence & ~mask;
    long[] words = Objects.requireNonNull(spill);
    int index = (ordinal >>> 6) - 1;
    words[index] = set ? words[index] | mask : words[index] & ~mask;
    return presence;
  }

  static long selectOneof(
      ProtoPlan plan, Object[] values, long presence, long @Nullable [] spill, int ordinal) {
    int oneof = plan.field(ordinal).oneof();
    if (oneof >= 0) {
      for (int i = 0; i < values.length; i++)
        if (i != ordinal && plan.field(i).oneof() == oneof) {
          values[i] = Builder.defaultValue(plan.field(i));
          presence = withPresence(presence, spill, i, false);
        }
    }
    return presence;
  }

  /** A defensive copy of the preserved unknown wire fields of this record, in wire order. */
  public byte[] unknownFieldBytes() {
    return unknown().clone();
  }

  /** Whether this record retains raw unknown wire bytes, without copying or allocating. */
  public final boolean hasUnknownFields() {
    return unknownFieldByteCount() != 0;
  }

  /** Number of raw unknown wire bytes retained by this record, without copying or allocating. */
  public final int unknownFieldByteCount() {
    return unknown().length;
  }

  byte[] unknown() {
    return wireState instanceof WireMetadata metadata ? metadata.unknown : NO_UNKNOWN_FIELDS;
  }

  boolean compactScalars() {
    return plan.compactScalars;
  }

  long scalar(int index) {
    Objects.checkIndex(index, descriptor.size());
    return scalarUnchecked(index);
  }

  long scalarUnchecked(int index) {
    assert plan.compactScalars && index >= 0 && index < plan.size();
    return index == 0 ? presence : (Long) storage;
  }

  Object boxedScalar(int index) {
    Objects.checkIndex(index, descriptor.size());
    return index == 0 ? Long.valueOf(presence) : storage;
  }

  @Override
  public ProtoPlan plan() {
    return plan;
  }

  @Override
  protected @Nullable SnapshotStorage payloadStorage() {
    return storage instanceof SnapshotStorage snapshot ? snapshot : null;
  }

  @Override
  public Object readValue(int index) {
    return get(index);
  }

  @Override
  public Object get(int ordinal) {
    if (plan.compactScalars) return boxedScalar(ordinal);
    return plan.directValue((AbstractRow) storage, ordinal);
  }

  @Override
  public long getLong(int ordinal) {
    if (plan.compactScalars) return scalar(ordinal);
    return plan.directLong((AbstractRow) storage, ordinal);
  }

  /** Explicit presence, or non-default/non-empty state for implicit and repeated fields. */
  @Override
  public boolean has(int ordinal) {
    if (plan.compactScalars) return scalar(ordinal) != 0;
    Objects.checkIndex(ordinal, descriptor.size());
    if (ordinal < 64) return (presence & (1L << ordinal)) != 0;
    return present(presence, ((WireMetadata) Objects.requireNonNull(wireState)).spill, ordinal);
  }

  /** Host-side construction. Values use the same normalized representations as {@link Values}. */
  public static final class Builder {
    final ProtoPlan plan;
    final Object[] values;
    long presence;
    final long @Nullable [] spill;
    byte[] unknown = NO_UNKNOWN_FIELDS;

    Builder(ProtoPlan plan) {
      this.plan = plan;
      values = new Object[plan.size()];
      spill = plan.size() > 64 ? new long[(plan.size() - 1) >>> 6] : null;
      for (int i = 0; i < values.length; i++) values[i] = defaultValue(plan.field(i));
    }

    static Object defaultValue(ProtoPlan.FieldPlan f) {
      return f.repeated() ? EMPTY_REPEATED : f.defaultValue();
    }

    public Builder set(int ordinal, Object value) {
      var field = plan.field(ordinal);
      value = Values.normalize(value);
      if (value == Missing.INSTANCE) return clear(ordinal);
      Values.validate(plan.schema().field(ordinal), value);
      validateType(field, value);
      select(ordinal);
      values[ordinal] = value;
      presence =
          withPresence(
              presence, spill, ordinal, field.explicitPresence() || nonDefault(field, value));
      return this;
    }

    private void validateType(ProtoPlan.FieldPlan field, Object value) {
      if (field.repeated()) {
        OwnedArray items = (OwnedArray) value;
        if (items.size() > plan.model.limits.maxCells())
          throw new ContractViolation("Repeated budget");
        Set<Object> keys = new HashSet<>();
        for (int i = 0; i < items.size(); i++) {
          Object item = items.get(i);
          validateScalar(field, item);
          if (field.map() && !keys.add(mapKey(((ProtoAccess) item).get(0))))
            throw new ContractViolation("Duplicate map key in construction");
        }
      } else validateScalar(field, value);
    }

    private void validateScalar(ProtoPlan.FieldPlan field, Object value) {
      if (value instanceof String text) ProtoPlan.validateString(text);
      if (field.kind().message()) {
        if (!(value instanceof ProtoAccess row)
            || !(row instanceof ProtoRow
                || row instanceof GeneratedMessage
                || row instanceof SlabRow)
            || row.plan() != plan.model.type(field.typeName()))
          throw new ContractViolation("Nested message plan mismatch");
      } else if (field.kind() == ProtoPlan.Kind.BYTES && !((OwnedArray) value).isBytes()) {
        throw new ContractViolation("Protobuf bytes require compact binary storage");
      } else if (field.enumType() != null && !field.enumType().accepts(((Long) value).intValue())) {
        throw new ContractViolation("Unknown closed-enum value");
      }
    }

    void select(int ordinal) {
      presence = selectOneof(plan, values, presence, spill, ordinal);
    }

    boolean has(int ordinal) {
      return present(presence, spill, ordinal);
    }

    public Builder clear(int ordinal) {
      values[ordinal] = defaultValue(plan.field(ordinal));
      presence = withPresence(presence, spill, ordinal, false);
      return this;
    }

    public ProtoRow build() {
      return build(false);
    }

    private ProtoRow build(boolean owned) {
      if (plan.definition().mapEntry()
          && plan.field(1).kind().message()
          && values[1] == Missing.INSTANCE) {
        if (plan.model.maxDepth < 2)
          throw new ContractViolation("Map value nesting budget exceeded");
        values[1] = plan.nested(1).newBuilder().build();
        presence = withPresence(presence, spill, 1, true);
      }
      check(new Budget(plan.model.limits), 1);
      return new ProtoRow(plan, values, presence, spill, unknown, owned);
    }

    private void check(Budget budget, int depth) {
      if (depth > plan.model.maxDepth)
        throw new ContractViolation("Protobuf nesting budget exceeded");
      budget.cells(values.length);
      budget.bytes(unknown.length);
      for (int i = 0; i < values.length; i++) {
        if (plan.field(i).required() && !has(i))
          throw new ContractViolation("Missing required field");
        budget.value(values[i], depth, plan.model.maxDepth);
      }
    }
  }

  static Object mapKey(Object value) {
    return value instanceof ExactNumber number ? number.decimal().toBigIntegerExact() : value;
  }

  static boolean nonDefault(ProtoPlan.FieldPlan field, Object value) {
    if (value instanceof OwnedArray array) return array.size() != 0;
    if (value instanceof ExactNumber number && field.defaultValue() instanceof ExactNumber other)
      return number.decimal().compareTo(other.decimal()) != 0;
    return !value.equals(field.defaultValue());
  }

  static final class Budget {
    private final Limits limits;
    private long cells;
    private long bytes;

    Budget(Limits limits) {
      this.limits = limits;
    }

    long cellCount() {
      return cells;
    }

    long byteCount() {
      return bytes;
    }

    void cells(long count) {
      if (count > limits.maxCells() - cells)
        throw new ContractViolation("Protobuf cell budget exceeded");
      cells += count;
    }

    void bytes(long count) {
      if (count > limits.maxStringBytes() - bytes)
        throw new ContractViolation("Protobuf payload budget exceeded");
      bytes += count;
    }

    void value(Object value, int depth, int maxDepth) {
      if (value instanceof String s) bytes(2L * s.length());
      else if (value instanceof OwnedArray array) {
        cells(array.size());
        if (!array.isBytes())
          for (int i = 0; i < array.size(); i++) value(array.get(i), depth, maxDepth);
      } else if (value instanceof GeneratedMessage row) {
        if (depth >= maxDepth) throw new ContractViolation("Protobuf nesting budget exceeded");
        cells(row.plan().size());
        bytes(row.unknown.length);
        for (int i = 0; i < row.plan().size(); i++) value(row.get(i), depth + 1, maxDepth);
      } else if (value instanceof SlabRow row) {
        if (depth >= maxDepth) throw new ContractViolation("Protobuf nesting budget exceeded");
        cells(row.plan().size());
        bytes(row.unknownFieldByteCount());
        for (int i = 0; i < row.plan().size(); i++) value(row.get(i), depth + 1, maxDepth);
      } else if (value instanceof ProtoRow row) {
        if (depth >= maxDepth) throw new ContractViolation("Protobuf nesting budget exceeded");
        cells(row.plan.size());
        bytes(row.unknown().length);
        if (!row.plan.compactScalars) {
          AbstractRow stored = (AbstractRow) row.storage;
          for (int i = 0; i < row.plan.size(); i++)
            value(stored.readValue(i), depth + 1, maxDepth);
        }
      }
    }
  }
}
