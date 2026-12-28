package dev.elide.truffledata.protobuf;

import dev.elide.truffledata.*;
import java.util.Objects;

/** Immutable base for concrete schema-generated records. Field storage belongs to each subtype. */
public abstract class GeneratedMessage extends AbstractRow implements ProtoAccess {
  private static final byte[] EMPTY = new byte[0];
  private final ProtoPlan plan;
  private final long presence;
  final byte[] unknown;

  protected GeneratedMessage(ProtoPlan plan, long presence, byte[] unknown) {
    super(plan.schema());
    if (plan.size() > 64) throw new ContractViolation("Generated presence bitmap overflow");
    this.plan = plan;
    this.presence = presence;
    this.unknown = unknown.length == 0 ? EMPTY : unknown.clone();
  }

  @Override
  public final ProtoPlan plan() {
    return plan;
  }

  @Override
  public final Object readValue(int index) {
    return get(index);
  }

  @Override
  public final boolean has(int ordinal) {
    Objects.checkIndex(ordinal, plan.size());
    return (presence & (1L << ordinal)) != 0;
  }

  /** Validation shared by generated builders; never called by immutable field readers. */
  public static void validateField(ProtoPlan plan, int ordinal, Object value) {
    var field = plan.field(ordinal);
    Values.validate(field.contract(), value);
    if (value instanceof String text) ProtoPlan.validateString(text);
    if (field.kind() == ProtoPlan.Kind.BYTES && !((OwnedArray) value).isBytes())
      throw new ContractViolation("Expected byte storage");
    var enumeration = field.enumType();
    if (enumeration != null && !enumeration.accepts(((Long) value).intValue()))
      throw new ContractViolation("Unknown closed enum value");
  }

  /** Implemented by the schema-generated codec. */
  public abstract byte[] encode();

  protected final boolean isSet(long mask) {
    return (presence & mask) != 0;
  }

  /** Generated decoders can retain a proven wire size in spare, immutable presence bits. */
  protected final int decodedWireSize() {
    return plan.size() <= 32 ? (int) ((presence >>> 32) - 1) : -1;
  }

  /** Whether this record retains raw unknown wire bytes, without copying or allocating. */
  public final boolean hasUnknownFields() {
    return unknownFieldByteCount() != 0;
  }

  /** Number of raw unknown wire bytes retained by this record, without copying or allocating. */
  public final int unknownFieldByteCount() {
    return unknown.length;
  }

  protected final int unknownSize() {
    return unknown.length;
  }

  protected final byte[] allocateOutput(long size) {
    int count = checkedSize(size);
    return count == 0 ? EMPTY : new byte[count];
  }

  protected final int checkedSize(long size) {
    if (size < 0 || size > plan.maxWireBytes())
      throw new ContractViolation("Encoded wire budget exceeded");
    return (int) size;
  }

  /** Complete a schema-generated direct writer, copying unknown bytes only once. */
  protected final byte[] finishEncoded(byte[] target, int position) {
    if (position < 0 || unknown.length != target.length - position)
      throw new ContractViolation("Generated output size mismatch");
    System.arraycopy(unknown, 0, target, position, unknown.length);
    return target;
  }

  protected final void writeUnknown(GeneratedOutput output) {
    if (unknown.length != 0) output.raw(unknown);
  }
}
