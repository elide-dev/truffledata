package dev.elide.truffledata.tape;

import com.oracle.truffle.api.CompilerDirectives;
import com.oracle.truffle.api.CompilerDirectives.CompilationFinal;
import com.oracle.truffle.api.CompilerDirectives.TruffleBoundary;
import com.oracle.truffle.api.nodes.ExplodeLoop;
import dev.elide.truffledata.Field;
import dev.elide.truffledata.Schema;
import java.util.Map;

/**
 * Immutable schema/path specialization. Keep as a final AST field to expose validated facts to
 * partial evaluation. Contains no native addresses and can be prepared at image build time.
 */
public final class TypedAccess {
  final Schema schema;
  final int index;
  final Field.Kind kind;
  final boolean optional;
  final boolean nullable;

  @CompilationFinal(dimensions = 1)
  final int[] hops;

  @CompilationFinal(dimensions = 1)
  final byte[] hopChecks;

  @CompilationFinal(dimensions = 1)
  final Schema[] hopSchemas;

  /**
   * Prepared field metadata for a single record. Checks the schema by identity on every read,
   * so the kind and mask can be resolved before the first document arrives.
   */
  public static final class Metadata {
    private final Schema schema;
    private final int index;
    private final long mask;
    private final Field.Kind kind;

    @TruffleBoundary
    public Metadata(Schema schema, int index) {
      this.schema = schema;
      this.index = index;
      this.kind = schema.field(index).kind();
      this.mask = 1L << index;
    }

    private void check(TypedRecord row) {
      row.owner.check();
      if (row.schema() != schema)
        throw new IllegalArgumentException("Accessor schema mismatch");
    }

    /** Like {@link TypedRecord#isNull(int)}, a missing field is not null. */
    public boolean isNull(TypedRecord row) {
      check(row);
      return (row.nulls & mask) != 0;
    }

    /** Whether this field has a present, non-null string, without decoding its bytes. */
    public boolean isString(TypedRecord row) {
      check(row);
      return kind == Field.Kind.STRING && (row.present & ~row.nulls & mask) != 0;
    }

    /** Element count of a present, non-null array without allocating an array view. */
    public int arraySize(TypedRecord row) {
      check(row);
      if (kind != Field.Kind.ARRAY) throw new IllegalArgumentException("Field kind mismatch");
      if ((row.present & ~row.nulls & mask) == 0)
        throw new IllegalStateException("Field missing or null");
      return (int) row.owner.bits(row.base + index);
    }
  }

  /** Root-level primitive at {@code index}. */
  @TruffleBoundary
  public TypedAccess(Schema schema, int index) {
    this(schema, Map.of(), new int[] {index});
  }

  /**
   * Nested primitive reached by {@code path}: RECORD ordinals, each resolved through {@code
   * recordTypes} by its {@code recordType}, then a primitive ordinal.
   */
  @TruffleBoundary
  public TypedAccess(Schema schema, Map<String, Schema> recordTypes, int... path) {
    if (path.length == 0) throw new IllegalArgumentException("Empty accessor path");
    if (path.length > TypedLayout.MAX_DEPTH)
      throw new IllegalArgumentException("Accessor path exceeds plan depth");
    int[] hops = new int[path.length - 1];
    byte[] checks = new byte[hops.length];
    Schema[] targets = new Schema[hops.length];
    Schema current = schema;
    for (int i = 0; i < hops.length; i++) {
      Field hop = current.field(path[i]);
      if (hop.kind() != Field.Kind.RECORD)
        throw new IllegalArgumentException("Accessor path hop requires RECORD");
      String type = hop.constraints().recordType();
      Schema next = type == null ? null : recordTypes.get(type);
      if (next == null) throw new IllegalArgumentException("Unknown record type: " + type);
      hops[i] = path[i];
      checks[i] = (byte) ((hop.optional() ? 1 : 0) | (hop.nullable() ? 2 : 0));
      targets[i] = next;
      current = next;
    }
    int leaf = path[path.length - 1];
    Field field = current.field(leaf);
    if (field.kind() != Field.Kind.INT64
        && field.kind() != Field.Kind.FLOAT64
        && field.kind() != Field.Kind.BOOLEAN)
      throw new IllegalArgumentException(
          "Primitive accessor requires INT64, FLOAT64 or BOOLEAN");
    this.schema = schema;
    this.index = leaf;
    this.kind = field.kind();
    this.optional = field.optional();
    this.nullable = field.nullable();
    this.hops = hops;
    this.hopChecks = checks;
    this.hopSchemas = targets;
  }

  public long longValue(TypedRecord row) {
    requireKind(Field.Kind.INT64);
    return bits(row);
  }

  public double doubleValue(TypedRecord row) {
    requireKind(Field.Kind.FLOAT64);
    return Double.longBitsToDouble(bits(row));
  }

  public boolean booleanValue(TypedRecord row) {
    requireKind(Field.Kind.BOOLEAN);
    return bits(row) != 0;
  }

  private void requireKind(Field.Kind expected) {
    if (kind != expected) throw new IllegalArgumentException("Accessor kind mismatch");
  }

  long bits(TypedRecord row) {
    row.owner.check();
    if (row.schema() != schema)
      throw new IllegalArgumentException("Accessor schema mismatch");
    if (hops.length == 0) return leaf(row.owner, row.base, row.present, row.nulls);
    return CompilerDirectives.isPartialEvaluationConstant(this) ? walkExploded(row) : walk(row);
  }

  private long leaf(TypedOwner owner, long base, long present, long nulls) {
    long bit = 1L << index;
    if ((optional && (present & bit) == 0) || (nullable && (nulls & bit) != 0))
      throw new IllegalStateException("Scalar missing or null");
    return owner.bits(base + index);
  }

  @ExplodeLoop
  private long walkExploded(TypedRecord row) {
    TypedOwner owner = row.owner;
    long base = row.base, present = row.present, nulls = row.nulls;
    for (int i = 0; i < hops.length; i++) {
      int ordinal = hops[i];
      long bit = 1L << ordinal;
      byte checks = hopChecks[i];
      if (((checks & 1) != 0 && (present & bit) == 0) || ((checks & 2) != 0 && (nulls & bit) != 0))
        throw new IllegalStateException("Record missing or null");
      long child = owner.bits(base + ordinal);
      if (owner.schemas[owner.plan(child)] != hopSchemas[i]) throw hopMismatch();
      base = Integer.toUnsignedLong(owner.slotBase(child));
      present = owner.present(child);
      nulls = owner.nulls(child);
    }
    return leaf(owner, base, present, nulls);
  }

  @TruffleBoundary
  private static IllegalArgumentException hopMismatch() {
    return new IllegalArgumentException("Accessor record type mismatch");
  }

  private long walk(TypedRecord row) {
    TypedOwner owner = row.owner;
    long base = row.base, present = row.present, nulls = row.nulls;
    for (int i = 0; i < hops.length; i++) {
      int ordinal = hops[i];
      long bit = 1L << ordinal;
      byte checks = hopChecks[i];
      if (((checks & 1) != 0 && (present & bit) == 0) || ((checks & 2) != 0 && (nulls & bit) != 0))
        throw new IllegalStateException("Record missing or null");
      long child = owner.bits(base + ordinal);
      if (owner.schemas[owner.plan(child)] != hopSchemas[i]) throw hopMismatch();
      base = Integer.toUnsignedLong(owner.slotBase(child));
      present = owner.present(child);
      nulls = owner.nulls(child);
    }
    return leaf(owner, base, present, nulls);
  }
}
