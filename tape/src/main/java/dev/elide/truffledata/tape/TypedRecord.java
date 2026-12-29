package dev.elide.truffledata.tape;

import dev.elide.truffledata.*;
import java.math.BigInteger;
import java.util.List;

/**
 * One record entry of a typed result: validated slots with allocation-free primitive reads. Every
 * record and array of a result shares one {@link TypedOwner}; closing any record closes that
 * owner and invalidates all of them. {@link #snapshot()} detaches an owned immutable copy.
 */
public final class TypedRecord extends AbstractRow implements AutoCloseable {
  /** Snapshot budgets: typed results are already bounded by the native input and index caps. */
  static final Limits SNAPSHOT_LIMITS =
      new Limits(Integer.MAX_VALUE, 64, Long.MAX_VALUE, Long.MAX_VALUE);

  final TypedOwner owner;
  final int entry;
  final long base;
  final long present;
  final long nulls;

  TypedRecord(TypedOwner owner, int entry) {
    super(owner.schemas[owner.plan(entry)]);
    this.owner = owner;
    this.entry = entry;
    this.base = Integer.toUnsignedLong(owner.slotBase(entry));
    this.present = owner.present(entry);
    this.nulls = owner.nulls(entry);
  }

  /** The result owner shared by every record and array of this decode. */
  public TypedOwner owner() {
    return owner;
  }

  @Override
  protected boolean scoped() {
    return true;
  }

  @Override
  public Object readValue(int index) {
    if (!isPresent(index)) return Missing.INSTANCE;
    if (isNull(index)) return DataNull.INSTANCE;
    return switch (descriptor.field(index).kind()) {
      case INT64 -> longValue(index);
      case FLOAT64 -> doubleValue(index);
      case BOOLEAN -> booleanValue(index);
      case STRING -> stringValue(index);
      case EXACT -> Values.normalize(TypedOwner.unsigned(slotBits(index, Field.Kind.EXACT)));
      case RECORD -> record(index);
      case ARRAY -> array(index);
      default -> throw new IllegalStateException("Unsupported typed kind");
    };
  }

  @Override
  public boolean hasValue(int index) {
    return isPresent(index);
  }

  private void check(int index) {
    owner.check();
    if (index < 0 || index >= descriptor.size()) throw new IndexOutOfBoundsException(index);
  }

  public boolean isPresent(int index) {
    check(index);
    return (present & (1L << index)) != 0;
  }

  public boolean isNull(int index) {
    check(index);
    return (nulls & (1L << index)) != 0;
  }

  long slotBits(int index, Field.Kind kind) {
    return owner.bits(slot(index, kind));
  }

  long slot(int index, Field.Kind kind) {
    check(index);
    if (descriptor.field(index).kind() != kind)
      throw new IllegalArgumentException("Field kind mismatch");
    long bit = 1L << index;
    if ((present & bit) == 0 || (nulls & bit) != 0)
      throw new IllegalStateException("Field missing or null");
    return base + index;
  }

  public long longValue(int index) {
    return slotBits(index, Field.Kind.INT64);
  }

  public double doubleValue(int index) {
    return Double.longBitsToDouble(slotBits(index, Field.Kind.FLOAT64));
  }

  public boolean booleanValue(int index) {
    return slotBits(index, Field.Kind.BOOLEAN) != 0;
  }

  /** Unsigned 64-bit value, materialized only when requested. */
  public BigInteger unsignedValue(int index) {
    return TypedOwner.unsigned(slotBits(index, Field.Kind.EXACT));
  }

  /** Whether a field holds a string. Missing and null fields return false without reading bytes. */
  public boolean isString(int index) {
    check(index);
    long bit = 1L << index;
    return (present & ~nulls & bit) != 0 && descriptor.field(index).kind() == Field.Kind.STRING;
  }

  /** Element count of a present, non-null ARRAY field without constructing an array view. */
  public int arraySize(int index) {
    return (int) slotBits(index, Field.Kind.ARRAY);
  }

  public String stringValue(int index) {
    return owner.readText(slot(index, Field.Kind.STRING));
  }

  /** Detached UTF-8 bytes of a present, non-null STRING field without creating a Java String. */
  public byte[] utf8Value(int index) {
    return owner.copyUtf8(slot(index, Field.Kind.STRING));
  }

  /** Nested record of a present, non-null RECORD field; shares this record's owner. */
  public TypedRecord record(int index) {
    return new TypedRecord(owner, Math.toIntExact(slotBits(index, Field.Kind.RECORD)));
  }

  /** Scoped elements of a present, non-null ARRAY field; valid until the owner closes. */
  public TypedArray array(int index) {
    long bits = slotBits(index, Field.Kind.ARRAY);
    Field element = descriptor.field(index).constraints().element();
    if (element == null) throw new IllegalStateException("Array without element contract");
    return new TypedArray(owner, element, bits >>> 32, (int) bits);
  }

  /** Owned immutable copy of this record and everything beneath it. */
  public AbstractRow snapshot() {
    return Batch.copyOf(descriptor, List.<Object[]>of(snapshotValues()), SNAPSHOT_LIMITS).row(0);
  }

  Object[] snapshotValues() {
    owner.check();
    Object[] values = new Object[descriptor.size()];
    for (int i = 0; i < values.length; i++) {
      Object value = readValue(i);
      if (value instanceof TypedRecord record) value = record.snapshot();
      else if (value instanceof TypedArray array) value = array.snapshot();
      values[i] = value;
    }
    return values;
  }

  /** Closes the shared owner: every record and array of this result becomes unreadable. */
  @Override
  public void close() {
    owner.close();
  }
}
