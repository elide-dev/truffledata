package dev.elide.truffledata.protobuf;

import static dev.elide.truffledata.protobuf.SlabFormat.*;

import dev.elide.truffledata.*;
import java.math.BigInteger;
import java.util.Objects;

/**
 * Immutable record flyweight over a durable owning slab. Schema-generated subclasses (one final
 * class per layout type of an unprojected owning slab, see {@link ProtoPlan.SlabRows}) override
 * the ordinal-dispatched reads with constant-offset loads through the protected slot readers; the
 * generic reads below serve runtime plans, projected slabs and lazily expanded rows.
 */
public class SlabRow extends AbstractRow implements ProtoAccess {
  final SlabMessage owner;
  final Layout layout;
  final int type;
  final int record;
  final boolean expanded;

  SlabRow(Layout layout) {
    super(layout.plan(0).schema());
    this.layout = layout;
    type = 0;
    record = ROOT;
    expanded = false;
    owner = (SlabMessage) this;
  }

  SlabRow(SlabMessage owner, int type, int record) {
    this(owner, type, record, false);
  }

  /** A child record of {@code owner}; generated subclasses are created only with {@code expanded} false. */
  protected SlabRow(SlabMessage owner, int type, int record, boolean expanded) {
    super(owner.layout.plan(type).schema());
    this.owner = owner;
    layout = owner.layout;
    this.type = type;
    this.record = record;
    this.expanded = expanded;
  }

  @Override
  public final ProtoPlan plan() {
    return layout.plan(type);
  }

  @Override
  public final Object readValue(int index) {
    return get(index);
  }

  /** Presence bit of {@code ordinal} in this record. */
  protected final boolean present(int ordinal) {
    return SlabFormat.present(owner.bytes, record, ordinal);
  }

  protected final int int32At(int slot) {
    return getInt(owner.bytes, record + slot);
  }

  protected final long int64At(int slot) {
    return SlabFormat.getLong(owner.bytes, record + slot);
  }

  /** The owner's cached string view of a present string slot. */
  protected final String textAt(int slot) {
    return owner.text(int32At(slot));
  }

  /** The owner's cached bytes view of a present bytes slot. */
  protected final OwnedArray blobAt(int slot) {
    return owner.blob(int32At(slot));
  }

  /** The owner's cached child row of a present message slot. */
  protected final SlabRow rowAt(int slot, int ordinal) {
    return owner.row(layout.childType(type, ordinal), int32At(slot), false);
  }

  /** The owner's cached list view of a present repeated slot. */
  protected final OwnedArray listAt(int slot, int ordinal) {
    return owner.array(type, ordinal, int32At(slot), false);
  }

  /** The owner's cached boxed unsigned 64-bit value of a present slot. */
  protected final Object unsignedAt(int slot) {
    return owner.unsigned(record + slot, int64At(slot));
  }

  /** UTF-16 length of a present string slot, from its validated header. */
  protected final int utf16LengthAt(int slot) {
    return utf16Length(owner.bytes, int32At(slot));
  }

  /** Payload length of a present bytes slot. */
  protected final int bytesLengthAt(int slot) {
    return SlabFormat.stringLength(owner.bytes, int32At(slot));
  }

  /** Element count of a present repeated slot. */
  protected final int listCountAt(int slot) {
    return listCount(owner.bytes, int32At(slot));
  }

  /** The shared empty list of an absent repeated field. */
  protected static OwnedArray emptyList() {
    return SlabArray.EMPTY;
  }

  @Override
  public boolean has(int ordinal) {
    Objects.checkIndex(ordinal, plan().size());
    return SlabFormat.present(owner.bytes, record, ordinal);
  }

  @Override
  public Object get(int ordinal) {
    Objects.checkIndex(ordinal, plan().size());
    var field = plan().field(ordinal);
    if (!field.repeated()) owner.requireValue(type, ordinal, expanded);
    if (!has(ordinal)) return field.repeated() ? SlabArray.EMPTY : field.defaultValue();
    int at = record + layout.slot(type, ordinal);
    if (field.repeated()) return owner.array(type, ordinal, getInt(owner.bytes, at), expanded);
    return value(owner, type, ordinal, at, expanded);
  }

  static Object value(SlabMessage owner, int type, int ordinal, int at, boolean expanded) {
    byte[] slab = owner.bytes;
    var field = owner.layout.plan(type).field(ordinal);
    var kind = field.kind();
    long bits =
        switch (kind) {
          case DOUBLE, INT64, UINT64, FIXED64, SFIXED64, SINT64 -> SlabFormat.getLong(slab, at);
          case BOOL -> getInt(slab, at);
          default -> getInt(slab, at);
        };
    return switch (kind) {
      case STRING -> owner.text((int) bits);
      case BYTES -> owner.blob((int) bits);
      case MESSAGE, GROUP ->
          owner.row(
              owner.layout.childType(type, ordinal),
              (int) bits,
              expanded || owner.expandChild(type, ordinal));
      case UINT64, FIXED64 -> owner.unsigned(at, bits);
      case UINT32, FIXED32 -> bits & 0xffffffffL;
      case FLOAT -> (double) Float.intBitsToFloat((int) bits);
      case DOUBLE -> Double.longBitsToDouble(bits);
      case BOOL -> bits != 0;
      default -> bits;
    };
  }

  static Object unsigned(long bits) {
    return Values.normalize(
        bits >= 0
            ? BigInteger.valueOf(bits)
            : BigInteger.valueOf(bits & Long.MAX_VALUE).setBit(63));
  }

  @Override
  public long getLong(int ordinal) {
    owner.requireValue(type, ordinal, expanded);
    var field = plan().field(ordinal);
    if (field.repeated()) throw new ContractViolation("Expected INT64");
    if (!has(ordinal)) {
      if (field.defaultValue() instanceof Long n) return n;
      throw new ContractViolation("Expected INT64");
    }
    int at = record + layout.slot(type, ordinal);
    return switch (field.kind()) {
      case INT32, SINT32, SFIXED32, ENUM -> getInt(owner.bytes, at);
      case UINT32, FIXED32 -> Integer.toUnsignedLong(getInt(owner.bytes, at));
      case INT64, SINT64, SFIXED64 -> SlabFormat.getLong(owner.bytes, at);
      default -> throw new ContractViolation("Expected INT64");
    };
  }

  @Override
  public double getDouble(int ordinal) {
    owner.requireValue(type, ordinal, expanded);
    var field = plan().field(ordinal);
    if (field.repeated()) throw new ContractViolation("Expected FLOAT64");
    if (!has(ordinal) && field.defaultValue() instanceof Double value) return value;
    int at = record + layout.slot(type, ordinal);
    return switch (field.kind()) {
      case FLOAT -> (double) Float.intBitsToFloat(getInt(owner.bytes, at));
      case DOUBLE -> Double.longBitsToDouble(SlabFormat.getLong(owner.bytes, at));
      default -> throw new ContractViolation("Expected FLOAT64");
    };
  }

  @Override
  public boolean getBoolean(int ordinal) {
    owner.requireValue(type, ordinal, expanded);
    var field = plan().field(ordinal);
    if (field.repeated() || field.kind() != ProtoPlan.Kind.BOOL)
      throw new ContractViolation("Expected BOOLEAN");
    return has(ordinal)
        ? getInt(owner.bytes, record + layout.slot(type, ordinal)) != 0
        : (Boolean) field.defaultValue();
  }

  @Override
  public int getSize(int ordinal) {
    var field = plan().field(ordinal);
    if (!field.repeated()) owner.requireValue(type, ordinal, expanded);
    if (!field.repeated() && field.kind() != ProtoPlan.Kind.BYTES)
      throw new ContractViolation("Expected array");
    if (!has(ordinal)) return field.repeated() ? 0 : ((DataArray) field.defaultValue()).size();
    int offset = getInt(owner.bytes, record + layout.slot(type, ordinal));
    return field.repeated()
        ? listCount(owner.bytes, offset)
        : SlabFormat.stringLength(owner.bytes, offset);
  }

  /** UTF-16 length, read directly from the validated string header. */
  public int stringLength(int ordinal) {
    owner.requireValue(type, ordinal, expanded);
    var field = plan().field(ordinal);
    if (field.repeated() || field.kind() != ProtoPlan.Kind.STRING)
      throw new ContractViolation("Expected string");
    return has(ordinal)
        ? utf16Length(owner.bytes, getInt(owner.bytes, record + layout.slot(type, ordinal)))
        : ((String) field.defaultValue()).length();
  }

  /** Defensive copy of this record's preserved unknown fields. */
  public final byte[] unknownFieldBytes() {
    return owner.unknownCopy(record);
  }

  /** Whether this record retains raw unknown wire bytes, without copying or allocating. */
  public final boolean hasUnknownFields() {
    return unknownFieldByteCount() != 0;
  }

  /** Number of raw unknown wire bytes retained by this record, without copying or allocating. */
  public final int unknownFieldByteCount() {
    int span = SlabFormat.unknown(owner.bytes, record);
    return span == 0 ? 0 : unknownLength(owner.bytes, span);
  }
}
