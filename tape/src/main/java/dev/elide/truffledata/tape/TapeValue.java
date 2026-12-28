package dev.elide.truffledata.tape;

import dev.elide.myna.values.ValueTape;
import java.math.BigDecimal;
import java.math.BigInteger;
import java.util.NoSuchElementException;
import org.jspecify.annotations.Nullable;

/**
 * Reusable scoped index view. Every operation checks its message before touching native memory.
 * Host callers traverse objects, arrays, and scalars directly; guest interop projection lives in
 * {@code truffledata-truffle}.
 */
public class TapeValue {
  private final TapeOwner owner;
  private final long node;

  TapeValue(TapeOwner owner, long node) {
    this.owner = owner;
    this.node = node;
  }

  static final class AliasValue extends TapeValue {
    private final long source;

    AliasValue(TapeOwner owner, long node, long source) {
      super(owner, node);
      this.source = source;
    }

    @Override
    long sourceNode() {
      return source;
    }
  }

  static TapeValue view(TapeOwner owner, long source) {
    return owner.aliases() ? aliasView(owner, source) : new TapeValue(owner, source);
  }

  static TapeValue aliasView(TapeOwner owner, long source) {
    long resolved = owner.resolve(source);
    return owner.aliases()
        ? new AliasValue(owner, resolved, source)
        : new TapeValue(owner, resolved);
  }

  long sourceNode() {
    return node;
  }

  /** Format-specific metadata of the source node, preserving alias provenance. */
  public int metadataWord() {
    owner.check();
    return owner.format().metadataWord(sourceNode());
  }

  /** Explicit or resolved type tag, when the producer provides one. */
  public @Nullable String tagUri() {
    owner.check();
    return owner.format().tagUri(node);
  }

  /** Source anchor name, when the producer provides one. */
  public @Nullable String anchorName() {
    owner.check();
    return owner.format().anchorName(sourceNode());
  }

  public enum Kind {
    NULL,
    BOOLEAN,
    NUMBER,
    STRING,
    ARRAY,
    OBJECT
  }

  public Kind kind() {
    owner.check();
    return kindOf(owner.tag(node));
  }

  static Kind kindOf(int tag) {
    return switch (tag) {
      case ValueTape.NULL -> Kind.NULL;
      case ValueTape.BOOL -> Kind.BOOLEAN;
      case ValueTape.STRING -> Kind.STRING;
      case ValueTape.ARRAY -> Kind.ARRAY;
      case ValueTape.OBJECT -> Kind.OBJECT;
      case ValueTape.I64, ValueTape.U64, ValueTape.F64, ValueTape.DECIMAL -> Kind.NUMBER;
      default -> throw new IllegalStateException("Unknown tape node kind");
    };
  }

  public boolean booleanValue() {
    owner.check();
    return owner.tape.booleanValue(node);
  }

  /** Signed 64-bit integer node; other number kinds throw rather than convert. */
  public long longValue() {
    owner.check();
    return owner.tape.signedValue(node);
  }

  /** Binary64 node; integer nodes throw rather than widen. */
  public double doubleValue() {
    owner.check();
    return owner.tape.doubleValue(node);
  }

  public String stringValue() {
    owner.check();
    return owner.tape.stringValue(node);
  }

  /** Exact lexical token; no bounded decimal or floating-point conversion. */
  public String numberText() {
    if (kind() != Kind.NUMBER)
      throw new IllegalStateException("Not a " + owner.format().name + " number");
    return owner.numberText(node);
  }

  /** Source spelling of a scalar with a retained lexical token, including quotes and escapes. */
  public String rawText() {
    Kind kind = kind();
    if (kind != Kind.NUMBER
        && kind != Kind.STRING
        && ((kind != Kind.BOOLEAN && kind != Kind.NULL) || owner.lexical(node) == 0))
      throw new IllegalStateException(owner.format().name + " value has no raw text");
    return owner.lexicalText(node);
  }

  public long size() {
    Kind kind = kind();
    if (kind != Kind.ARRAY && kind != Kind.OBJECT)
      throw new IllegalStateException("Not a " + owner.format().name + " container");
    return owner.tape.length(node);
  }

  /** Prepare and retain a key with ValueTape.Utf8Key.of for repeated lookup. */
  public TapeValue member(ValueTape.Utf8Key key) {
    return member(TapeKey.of(key));
  }

  public TapeValue member(String key) {
    return member(TapeKey.of(key));
  }

  /** Member by prepared key: through the object's Myna v4 directory, else a hash-filtered scan. */
  public TapeValue member(TapeKey key) {
    if (kind() != Kind.OBJECT)
      throw new IllegalStateException("Not a " + owner.format().name + " object");
    long found = owner.find(node, key, null);
    if (found < 0) throw new NoSuchElementException("Missing " + owner.format().name + " member");
    return aliasView(owner, found);
  }

  /** Single-pass export of this subtree; see {@link TapeSink}. */
  public void export(TapeSink sink) {
    TapeExport.walk(owner, node, sink);
  }

  /** Owner of the underlying tape. */
  public TapeOwner owner() {
    return owner;
  }

  /** Word index of this node within its owner's tape after checking liveness. */
  public long nodeIndex() {
    owner.check();
    return node;
  }

  long node() {
    return node;
  }

  /** Independently owned immutable copy of this subtree, re-based to node 0. */
  public TapeSnapshot snapshot() {
    return owner.snapshot(node);
  }

  /** Key of the i-th member in source order. */
  public TapeValue keyAt(long index) {
    if (kind() != Kind.OBJECT)
      throw new IllegalStateException("Not a " + owner.format().name + " object");
    long count = owner.tape.length(node);
    if (index < 0 || index >= count)
      throw new IndexOutOfBoundsException(owner.format().name + " member index");
    long key = owner.tape.first(node);
    for (long i = 0; i < index; ++i) key = owner.tape.next(owner.tape.next(key));
    return new TapeValue(owner, key);
  }

  /** Value of the i-th member in source order. */
  public TapeValue memberAt(long index) {
    TapeValue key = keyAt(index);
    return aliasView(owner, owner.tape.next(key.node));
  }

  /** Random access: small arrays are walked; larger ones use an index cached by the owner. */
  public TapeValue element(long index) {
    if (kind() != Kind.ARRAY)
      throw new IllegalStateException("Not a " + owner.format().name + " array");
    return view(owner, elementNode(owner, node, index));
  }

  static long elementNode(TapeOwner owner, long array, long index) {
    long count = owner.tape.length(array);
    if (index < 0 || index >= count)
      throw new IndexOutOfBoundsException(owner.format().name + " array index");
    if (count > TapeOwner.INDEX_THRESHOLD) {
      long child = owner.arrayIndex(array)[(int) index];
      return owner.aliases() ? child : owner.resolve(child);
    }
    long child = owner.tape.first(array);
    for (long i = 0; i < index; ++i) child = owner.tape.next(child);
    return owner.aliases() ? child : owner.resolve(child);
  }

  /** Sequential traversal in source order without building an index. */
  public Iterable<TapeValue> elements() {
    if (kind() != Kind.ARRAY)
      throw new IllegalStateException("Not a " + owner.format().name + " array");
    return () -> {
      owner.check();
      return new java.util.Iterator<>() {
        private long remaining = owner.tape.length(node);
        private long child = remaining == 0 ? -1 : owner.tape.first(node);

        @Override
        public boolean hasNext() {
          return remaining > 0;
        }

        @Override
        public TapeValue next() {
          owner.check();
          if (remaining == 0) throw new java.util.NoSuchElementException();
          TapeValue value = aliasView(owner, child);
          if (--remaining > 0) child = owner.tape.next(child);
          return value;
        }
      };
    };
  }

  /** Sequential member traversal in source order. */
  public Iterable<java.util.Map.Entry<TapeValue, TapeValue>> members() {
    if (kind() != Kind.OBJECT)
      throw new IllegalStateException("Not a " + owner.format().name + " object");
    return () -> {
      owner.check();
      return new java.util.Iterator<>() {
        private long remaining = owner.tape.length(node);
        private long key = remaining == 0 ? -1 : owner.tape.first(node);

        @Override
        public boolean hasNext() {
          return remaining > 0;
        }

        @Override
        public java.util.Map.Entry<TapeValue, TapeValue> next() {
          owner.check();
          if (remaining == 0) throw new java.util.NoSuchElementException();
          long value = owner.tape.next(key);
          java.util.Map.Entry<TapeValue, TapeValue> entry =
              new java.util.AbstractMap.SimpleImmutableEntry<>(
                  new TapeValue(owner, key), aliasView(owner, value));
          if (--remaining > 0) key = owner.tape.next(value);
          return entry;
        }
      };
    };
  }

  /** Anchor name of the node this view reads (for an alias view, the target's anchor). */
  public @Nullable String targetAnchorName() {
    owner.check();
    return owner.format().anchorName(node);
  }

  static @Nullable TapeKey keyOf(String name) {
    try {
      return TapeKey.of(name);
    } catch (IllegalArgumentException unpaired) {
      return null;
    }
  }

  static long memberNode(TapeOwner owner, long object, TapeKey key, int[] hint) {
    return memberNode(owner, owner.tape, object, key, hint[0] - 1, hint, owner.aliases());
  }

  static long memberNode(
      TapeOwner owner,
      TapeReader reader,
      long object,
      TapeKey key,
      int rank,
      int @Nullable [] hint,
      boolean aliases) {
    if (rank >= 0 && key.inline()) {
      long k = TapeOwner.hinted(reader, object, rank, key, aliases);
      if (k >= 0) return k + 1;
    }
    return findMemberMiss(owner, object, key, hint);
  }

  static long findMemberMiss(
      TapeOwner owner, long object, TapeKey key, int @Nullable [] hint) {
    if (owner.tag(object) != ValueTape.OBJECT) return -1;
    boolean aliases = owner.aliases();
    long found = owner.find(object, key, aliases ? null : hint);
    if (found < 0) return found;
    return aliases ? owner.resolve(found) : found;
  }

  static int rankOf(TapeOwner owner, long node, @Nullable TapeKey key) {
    owner.check();
    if (key == null || owner.aliases() || owner.tag(node) != ValueTape.OBJECT) return -1;
    int[] hint = new int[1];
    owner.find(node, key, hint);
    return hint[0] - 1;
  }

  private static final long NEGATIVE_ZERO = Double.doubleToRawLongBits(-0.0);

  /** Integral DECIMAL tokens longer than this fit no BigInteger; short tokens stay cheap. */
  static final int MAX_INTEGER_DIGITS = 4096;

  /** DECIMAL tokens longer than this are not converted by interop at all. */
  static final int MAX_DECIMAL_TOKEN_BYTES = 2 * MAX_INTEGER_DIGITS;

  static boolean isNumberTag(int tag) {
    return tag == ValueTape.I64
        || tag == ValueTape.U64
        || tag == ValueTape.F64
        || tag == ValueTape.DECIMAL;
  }

  private static @Nullable BigInteger boundedInteger(BigDecimal value) {
    if (value.signum() == 0) return BigInteger.ZERO;
    BigDecimal stripped = value.stripTrailingZeros();
    if (stripped.scale() > 0) return null;
    if ((long) stripped.precision() - stripped.scale() > MAX_INTEGER_DIGITS) return null;
    return stripped.toBigIntegerExact();
  }

  static @Nullable BigDecimal decimal(TapeOwner owner, long node) {
    int spelling = Math.max((int) owner.lexical(node), (int) owner.tape.length(node));
    if (spelling > MAX_DECIMAL_TOKEN_BYTES) return null;
    try {
      return new BigDecimal(owner.numberText(node));
    } catch (NumberFormatException | ArithmeticException overflow) {
      return null;
    }
  }

  static @Nullable BigInteger exactInteger(TapeOwner owner, long node) {
    return switch (owner.tag(node)) {
      case ValueTape.I64 -> BigInteger.valueOf(owner.tape.signedValue(node));
      case ValueTape.U64 -> {
        long bits = owner.tape.unsignedBits(node);
        yield bits >= 0
            ? BigInteger.valueOf(bits)
            : BigInteger.valueOf(bits & Long.MAX_VALUE).setBit(63);
      }
      case ValueTape.F64 -> {
        double d = owner.tape.doubleValue(node);
        boolean integral =
            Double.isFinite(d)
                && d == Math.rint(d)
                && Double.doubleToRawLongBits(d) != NEGATIVE_ZERO;
        yield integral ? new BigDecimal(d).toBigInteger() : null;
      }
      case ValueTape.DECIMAL -> {
        BigDecimal d = decimal(owner, node);
        yield d == null ? null : boundedInteger(d);
      }
      default -> null;
    };
  }

  static boolean fitsSigned(TapeOwner owner, long node, long min, long max) {
    BigInteger exact = exactInteger(owner, node);
    return exact != null
        && exact.bitLength() < 64
        && exact.longValue() >= min
        && exact.longValue() <= max;
  }

  static double exactDouble(TapeOwner owner, long node) {
    return switch (owner.tag(node)) {
      case ValueTape.F64 -> owner.tape.doubleValue(node);
      case ValueTape.I64 -> {
        long v = owner.tape.signedValue(node);
        double d = (double) v;
        yield v != Long.MAX_VALUE && (long) d == v ? d : Double.NaN;
      }
      case ValueTape.U64 -> {
        BigInteger exact = exactInteger(owner, node);
        if (exact == null) yield Double.NaN;
        double d = exact.doubleValue();
        yield new BigDecimal(d).toBigIntegerExact().equals(exact) ? d : Double.NaN;
      }
      case ValueTape.DECIMAL -> {
        BigDecimal d = decimal(owner, node);
        if (d == null) yield Double.NaN;
        double v = d.doubleValue();
        yield Double.isFinite(v) && new BigDecimal(v).compareTo(d) == 0 ? v : Double.NaN;
      }
      default -> Double.NaN;
    };
  }

  static boolean kindIs(TapeReader tape, long node, int tag) {
    int expected =
        switch (tag) {
          case ValueTape.NULL -> 0;
          case ValueTape.BOOL -> 1;
          case ValueTape.I64 -> 3;
          case ValueTape.U64 -> 4;
          case ValueTape.F64 -> 5;
          case ValueTape.DECIMAL -> 6;
          case ValueTape.STRING -> 7;
          case ValueTape.ARRAY -> 8;
          case ValueTape.OBJECT -> 9;
          default -> -1;
        };
    int actual = TapeReader.kind(tape.readWord(node));
    return tag == ValueTape.BOOL ? actual == 1 || actual == 2 : actual == expected;
  }
}
