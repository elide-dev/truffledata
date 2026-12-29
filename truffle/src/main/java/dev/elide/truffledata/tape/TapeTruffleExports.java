package dev.elide.truffledata.tape;

import com.oracle.truffle.api.Assumption;
import com.oracle.truffle.api.CompilerDirectives;
import com.oracle.truffle.api.CompilerDirectives.TruffleBoundary;
import com.oracle.truffle.api.Truffle;
import com.oracle.truffle.api.dsl.Cached;
import com.oracle.truffle.api.dsl.GenerateInline;
import com.oracle.truffle.api.dsl.GenerateUncached;
import com.oracle.truffle.api.dsl.Idempotent;
import com.oracle.truffle.api.dsl.NeverDefault;
import com.oracle.truffle.api.dsl.Specialization;
import com.oracle.truffle.api.interop.*;
import com.oracle.truffle.api.library.ExportLibrary;
import com.oracle.truffle.api.library.ExportMessage;
import com.oracle.truffle.api.nodes.Node;
import com.oracle.truffle.api.nodes.UnexpectedResultException;
import com.oracle.truffle.api.strings.TruffleString;
import dev.elide.myna.values.ValueTape;
import dev.elide.truffledata.DataArray;
import dev.elide.truffledata.DataLibrary;
import dev.elide.truffledata.DataNull;
import dev.elide.truffledata.Field;
import dev.elide.truffledata.Missing;
import dev.elide.truffledata.Schema;
import dev.elide.truffledata.truffle.TruffleData;
import java.math.BigInteger;
import org.jspecify.annotations.Nullable;

/** Truffle exports, assumptions, and compiled liveness nodes for {@code truffledata-tape}. */
public final class TapeTruffleExports {
  private TapeTruffleExports() {}

  public static final class TypedOwnerBoundary implements TypedOwner.Boundary {
    public TypedOwnerBoundary() {}

    @Override
    @TruffleBoundary
    public String readText(TypedOwner owner, long slot) {
      return owner.text(slot);
    }
  }

  @TruffleBoundary
  public static Assumption assumption(TapeOwner owner) {
    if (owner.isAlwaysValid()) return Assumption.ALWAYS_VALID;
    Object existing = owner.boundAssumption();
    if (existing instanceof Assumption a) return a;
    Assumption created = Truffle.getRuntime().createAssumption(owner.assumptionLabel());
    return (Assumption) owner.installAssumption(created, created::invalidate);
  }

  @TruffleBoundary
  public static Assumption assumption(TypedOwner owner) {
    Object existing = owner.boundAssumption();
    if (existing instanceof Assumption a) return a;
    Assumption created = Truffle.getRuntime().createAssumption(owner.assumptionLabel());
    return (Assumption) owner.installAssumption(created, created::invalidate);
  }

  public static Object guest(TapeValue value) {
    TapeOwner owner = value.owner();
    owner.check();
    long resolved = value.node();
    long source = value instanceof TapeValue.AliasValue alias ? alias.sourceNode() : resolved;
    return source != resolved
        ? new GuestTapeValue.Alias(owner, resolved, source)
        : new GuestTapeValue(owner, resolved);
  }

  public static TapeValue unwrap(GuestTapeValue guest) {
    return guest.toTapeValue();
  }

  public static @Nullable Object nextGuest(TapeStream<?> stream) {
    TapeBorrow borrow = stream.nextBorrow();
    if (borrow == null) return null;
    return borrow.aliases() ? guest(borrow.root()) : new GuestTapeValue(borrow, 0);
  }

  @TruffleBoundary
  private static Object readTypedArraySlow(TypedArray array, int index) {
    return TruffleData.guest(array.element(index));
  }

  public static Object readTypedArray(TypedArray array, int index) {
    return switch (array.element.kind()) {
      case INT64 -> array.longValue(index);
      case FLOAT64 -> array.doubleValue(index);
      case BOOLEAN -> array.booleanValue(index);
      case RECORD -> TruffleData.guest(array.record(index));
      default -> readTypedArraySlow(array, index);
    };
  }

  /** Cache only retained owners; uncached ingestion and megamorphic sites use ordinary checks. */
  @GenerateUncached
  @GenerateInline(false)
  public abstract static class CheckOpenNode extends Node {
    public abstract void execute(TapeOwner owner);

    @NeverDefault
    public static CheckOpenNode create() {
      return TapeTruffleExportsFactory.CheckOpenNodeGen.create();
    }

    static Assumption ownerAssumption(TapeOwner owner) {
      return assumption(owner);
    }

    @Specialization(guards = "owner == cachedOwner", assumptions = "alive", limit = "3")
    static void cached(
        TapeOwner owner,
        @Cached("owner") TapeOwner cachedOwner,
        @Cached("ownerAssumption(cachedOwner)") Assumption alive) {
      owner.checkThread();
    }

    @Specialization(replaces = "cached")
    static void generic(TapeOwner owner) {
      owner.check();
    }
  }

  @ExportLibrary(value = DataLibrary.class, receiverType = TypedRecord.class)
  public static final class TypedRecordDataExports {
    @ExportMessage
    @Idempotent
    static Schema getSchema(TypedRecord row) {
      return row.schema();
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
    private static Object readSlow(TypedRecord row, int index) {
      return row.readValue(index);
    }

    static Field.Kind fieldKind(Schema schema, int index) {
      return schema.field(index).kind();
    }

    @ExportMessage
    static class Read {
      @Specialization(
          guards = {"row.schema() == schema", "index == cachedIndex"},
          limit = "3")
      static Object cached(
          TypedRecord row,
          int index,
          @Cached("row.schema()") Schema schema,
          @Cached("index") int cachedIndex,
          @Cached("fieldKind(schema, cachedIndex)") Field.Kind kind) {
        if (!row.isPresent(cachedIndex)) return Missing.INSTANCE;
        if (row.isNull(cachedIndex)) return DataNull.INSTANCE;
        return switch (kind) {
          case INT64 -> row.longValue(cachedIndex);
          case FLOAT64 -> row.doubleValue(cachedIndex);
          case BOOLEAN -> row.booleanValue(cachedIndex);
          case RECORD -> row.record(cachedIndex);
          case ARRAY -> row.array(cachedIndex);
          default -> readSlow(row, cachedIndex);
        };
      }

      @Specialization(replaces = "cached")
      static Object generic(TypedRecord row, int index) {
        return readSlow(row, index);
      }
    }

    static TypedAccess access(Schema schema, int index) {
      return new TypedAccess(schema, index);
    }

    @ExportMessage
    static class ReadLong {
      @Specialization(
          guards = {
            "row.schema() == schema",
            "index == cachedIndex",
            "requiredLong(schema, cachedIndex)"
          },
          limit = "3")
      static long cached(
          TypedRecord row,
          int index,
          @Cached("row.schema()") Schema schema,
          @Cached("index") int cachedIndex,
          @Cached("access(schema, cachedIndex)") TypedAccess binding) {
        return binding.longValue(row);
      }

      @Specialization(replaces = "cached")
      static long generic(TypedRecord row, int index) throws UnexpectedResultException {
        Object value = readSlow(row, index);
        if (value instanceof Long result) return result;
        throw new UnexpectedResultException(value);
      }
    }

    @ExportMessage
    static class ReadDouble {
      @Specialization(
          guards = {
            "row.schema() == schema",
            "index == cachedIndex",
            "requiredDouble(schema, cachedIndex)"
          },
          limit = "3")
      static double cached(
          TypedRecord row,
          int index,
          @Cached("row.schema()") Schema schema,
          @Cached("index") int cachedIndex,
          @Cached("access(schema, cachedIndex)") TypedAccess binding) {
        return binding.doubleValue(row);
      }

      @Specialization(replaces = "cached")
      static double generic(TypedRecord row, int index) throws UnexpectedResultException {
        Object value = readSlow(row, index);
        if (value instanceof Double result) return result;
        throw new UnexpectedResultException(value);
      }
    }

    @ExportMessage
    static class ReadBoolean {
      @Specialization(
          guards = {
            "row.schema() == schema",
            "index == cachedIndex",
            "requiredBoolean(schema, cachedIndex)"
          },
          limit = "3")
      static boolean cached(
          TypedRecord row,
          int index,
          @Cached("row.schema()") Schema schema,
          @Cached("index") int cachedIndex,
          @Cached("access(schema, cachedIndex)") TypedAccess binding) {
        return binding.booleanValue(row);
      }

      @Specialization(replaces = "cached")
      static boolean generic(TypedRecord row, int index) throws UnexpectedResultException {
        Object value = readSlow(row, index);
        if (value instanceof Boolean result) return result;
        throw new UnexpectedResultException(value);
      }
    }

    @ExportMessage
    static boolean isPresent(TypedRecord row, int index) {
      return row.isPresent(index);
    }
  }

  /** Guest {@link InteropLibrary} view over a {@link TapeOwner} node, scalar-replaceable in PE. */
  @ExportLibrary(InteropLibrary.class)
  public static class GuestTapeValue implements TruffleObject {
    final TapeOwner owner;
    final long node;

    GuestTapeValue(TapeOwner owner, long node) {
      this.owner = owner;
      this.node = node;
    }

    static final class Alias extends GuestTapeValue {
      private final long source;

      Alias(TapeOwner owner, long node, long source) {
        super(owner, node);
        this.source = source;
      }

      @Override
      TapeValue toTapeValue() {
        return new TapeValue.AliasValue(owner, node, source);
      }
    }

    TapeValue toTapeValue() {
      return new TapeValue(owner, node);
    }

    private static GuestTapeValue view(TapeOwner owner, long source) {
      return owner.aliases()
          ? new Alias(owner, resolveAlias(owner, source), source)
          : new GuestTapeValue(owner, source);
    }

    @TruffleBoundary
    private static long resolveAlias(TapeOwner owner, long source) {
      return owner.resolve(source);
    }

    private static TapeReader storage(TapeOwner owner) {
      return CompilerDirectives.inInterpreter() ? owner.tape : owner.reader();
    }

    private static void checkSpecialized(TapeOwner owner) {
      boolean confined =
          CompilerDirectives.inInterpreter() ? owner.ownerThread() != null : owner.confined();
      owner.checkSpecialized(confined);
    }

    private int tag() {
      owner.check();
      return owner.tag(node);
    }

    @ExportMessage
    boolean hasMembers() {
      return tag() == ValueTape.OBJECT;
    }

    @ExportMessage
    @TruffleBoundary
    Object getMembers(@SuppressWarnings("unused") boolean includeInternal)
        throws UnsupportedMessageException {
      if (tag() != ValueTape.OBJECT) throw UnsupportedMessageException.create();
      long count = owner.tape.length(node);
      Object[] keys = new Object[Math.toIntExact(count)];
      long key = count == 0 ? -1 : owner.tape.first(node);
      for (int i = 0; i < keys.length; i++) {
        keys[i] = owner.tape.stringValue(key);
        if (i + 1 < keys.length) key = owner.tape.next(owner.tape.next(key));
      }
      return TruffleData.guest(new DataArray(keys));
    }

    @TruffleBoundary
    static @Nullable TapeKey keyOf(String name) {
      return TapeValue.keyOf(name);
    }

    @TruffleBoundary
    private static long miss(
        TapeOwner owner, long object, TapeKey key, int @Nullable [] hint) {
      return TapeValue.findMemberMiss(owner, object, key, hint);
    }

    private static long memberNode(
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
      return miss(owner, object, key, hint);
    }

    @TruffleBoundary
    static int rankOf(GuestTapeValue receiver, @Nullable TapeKey key) {
      return TapeValue.rankOf(receiver.owner, receiver.node, key);
    }

    static Class<? extends TapeOwner> ownerClass(GuestTapeValue receiver) {
      return receiver.owner.getClass();
    }

    static Class<? extends TapeReader> readerClass(GuestTapeValue receiver) {
      return receiver.owner.tape.getClass();
    }

    static boolean readerMatches(
        GuestTapeValue receiver,
        Class<? extends TapeOwner> ownerType,
        Class<? extends TapeReader> tapeType) {
      if ((Class<?>) ownerType == (Class<?>) tapeType) {
        TapeOwner exact = CompilerDirectives.castExact(receiver.owner, ownerType);
        return storage(exact) == exact;
      }
      return receiver.owner.tape.getClass() == tapeType;
    }

    @ExportMessage
    static final class IsMemberReadable {
      @Specialization(
          guards = {
            "name == cachedName",
            "ownerClass(receiver) == ownerType",
            "readerMatches(receiver, ownerType, tapeType)"
          },
          limit = "3")
      static boolean cached(
          GuestTapeValue receiver,
          String name,
          @Cached(value = "name") String cachedName,
          @Cached("keyOf(name)") @Nullable TapeKey key,
          @Cached("rankOf(receiver, key)") int rank,
          @Cached(value = "ownerClass(receiver)") Class<? extends TapeOwner> ownerType,
          @Cached(value = "readerClass(receiver)") Class<? extends TapeReader> tapeType) {
        TapeOwner owner = CompilerDirectives.castExact(receiver.owner, ownerType);
        checkSpecialized(owner);
        TapeReader reader = CompilerDirectives.castExact(storage(owner), tapeType);
        return key != null
            && memberNode(owner, reader, receiver.node, key, rank, null, owner.aliases()) >= 0;
      }

      @Specialization(replaces = "cached")
      @TruffleBoundary
      static boolean generic(GuestTapeValue receiver, String name) {
        receiver.owner.check();
        TapeKey key = TapeValue.keyOf(name);
        return key != null
            && TapeValue.memberNode(receiver.owner, receiver.node, key, new int[1]) >= 0;
      }
    }

    @ExportMessage
    static final class ReadMember {
      @Specialization(
          guards = {
            "name == cachedName",
            "ownerClass(receiver) == ownerType",
            "readerMatches(receiver, ownerType, tapeType)"
          },
          limit = "3")
      static Object cached(
          GuestTapeValue receiver,
          String name,
          @Cached(value = "name") String cachedName,
          @Cached("keyOf(name)") @Nullable TapeKey key,
          @Cached("rankOf(receiver, key)") int rank,
          @Cached(value = "ownerClass(receiver)") Class<? extends TapeOwner> ownerType,
          @Cached(value = "readerClass(receiver)") Class<? extends TapeReader> tapeType)
          throws UnknownIdentifierException {
        TapeOwner owner = CompilerDirectives.castExact(receiver.owner, ownerType);
        checkSpecialized(owner);
        TapeReader reader = CompilerDirectives.castExact(storage(owner), tapeType);
        boolean aliases = owner.aliases();
        long found =
            key == null ? -1 : memberNode(owner, reader, receiver.node, key, rank, null, aliases);
        return readFound(owner, receiver.node, found, name, key, aliases);
      }

      @Specialization(replaces = "cached")
      @TruffleBoundary
      static Object generic(GuestTapeValue receiver, String name)
          throws UnknownIdentifierException {
        TapeKey key = TapeValue.keyOf(name);
        TapeOwner owner = receiver.owner;
        owner.check();
        long found = key == null ? -1 : TapeValue.memberNode(owner, receiver.node, key, new int[1]);
        return readFound(owner, receiver.node, found, name, key, owner.aliases());
      }
    }

    private static Object readFound(
        TapeOwner owner,
        long object,
        long found,
        String name,
        @Nullable TapeKey key,
        boolean aliases)
        throws UnknownIdentifierException {
      if (found < 0) throw unknown(name);
      return aliases
          ? new Alias(owner, found, sourceMember(owner, object, key))
          : new GuestTapeValue(owner, found);
    }

    @TruffleBoundary
    private static long sourceMember(TapeOwner owner, long object, @Nullable TapeKey key) {
      return owner.find(object, java.util.Objects.requireNonNull(key), null);
    }

    @TruffleBoundary
    private static UnknownIdentifierException unknown(String name) {
      return UnknownIdentifierException.create(name);
    }

    @ExportMessage
    boolean hasArrayElements() {
      return tag() == ValueTape.ARRAY;
    }

    @TruffleBoundary
    private long arraySizeGeneric() throws UnsupportedMessageException {
      if (tag() != ValueTape.ARRAY) throw UnsupportedMessageException.create();
      return owner.tape.length(node);
    }

    @ExportMessage
    @TruffleBoundary
    boolean isArrayElementReadable(long index) {
      return tag() == ValueTape.ARRAY && index >= 0 && index < owner.tape.length(node);
    }

    @TruffleBoundary
    private static long elementNode(TapeOwner owner, long array, long index) {
      return TapeValue.elementNode(owner, array, index);
    }

    @TruffleBoundary
    private Object arrayElementGeneric(long index)
        throws InvalidArrayIndexException, UnsupportedMessageException {
      if (tag() != ValueTape.ARRAY) throw UnsupportedMessageException.create();
      if (index < 0 || index >= owner.tape.length(node))
        throw InvalidArrayIndexException.create(index);
      return view(owner, elementNode(owner, node, index));
    }

    @TruffleBoundary
    private static long wideArrayLength(TapeReader reader, long node) {
      return reader.length(node);
    }

    private static long arrayLength(TapeReader reader, long node)
        throws UnsupportedMessageException {
      long word = reader.readWord(node);
      if (TapeReader.kind(word) != 8) throw UnsupportedMessageException.create();
      int length = TapeReader.field(word);
      return length == TapeReader.MAX_COUNT ? wideArrayLength(reader, node) : length;
    }

    @ExportMessage
    static final class GetArraySize {
      @Specialization(
          guards = {
            "ownerClass(receiver) == ownerType",
            "readerMatches(receiver, ownerType, tapeType)"
          },
          limit = "3")
      static long cached(
          GuestTapeValue receiver,
          @Cached(value = "ownerClass(receiver)") Class<? extends TapeOwner> ownerType,
          @Cached(value = "readerClass(receiver)") Class<? extends TapeReader> tapeType)
          throws UnsupportedMessageException {
        TapeOwner owner = CompilerDirectives.castExact(receiver.owner, ownerType);
        checkSpecialized(owner);
        TapeReader reader = CompilerDirectives.castExact(storage(owner), tapeType);
        return arrayLength(reader, receiver.node);
      }

      @Specialization(replaces = "cached")
      static long generic(GuestTapeValue receiver) throws UnsupportedMessageException {
        return receiver.arraySizeGeneric();
      }
    }

    @ExportMessage
    static final class ReadArrayElement {
      @Specialization(
          guards = {
            "ownerClass(receiver) == ownerType",
            "readerMatches(receiver, ownerType, tapeType)"
          },
          limit = "3")
      static Object cached(
          GuestTapeValue receiver,
          long index,
          @Cached(value = "ownerClass(receiver)") Class<? extends TapeOwner> ownerType,
          @Cached(value = "readerClass(receiver)") Class<? extends TapeReader> tapeType)
          throws InvalidArrayIndexException, UnsupportedMessageException {
        TapeOwner owner = CompilerDirectives.castExact(receiver.owner, ownerType);
        checkSpecialized(owner);
        TapeReader reader = CompilerDirectives.castExact(storage(owner), tapeType);
        long length = arrayLength(reader, receiver.node);
        if (index < 0 || index >= length) throw InvalidArrayIndexException.create(index);
        return view(owner, elementNode(owner, receiver.node, index));
      }

      @Specialization(replaces = "cached")
      static Object generic(GuestTapeValue receiver, long index)
          throws InvalidArrayIndexException, UnsupportedMessageException {
        return receiver.arrayElementGeneric(index);
      }
    }

    @ExportMessage
    boolean isBoolean() {
      return tag() == ValueTape.BOOL;
    }

    @ExportMessage
    @TruffleBoundary
    String asString() throws UnsupportedMessageException {
      if (tag() != ValueTape.STRING) throw UnsupportedMessageException.create();
      return owner.tape.stringValue(node);
    }

    @ExportMessage
    @TruffleBoundary
    TruffleString asTruffleString() throws UnsupportedMessageException {
      if (tag() != ValueTape.STRING) throw UnsupportedMessageException.create();
      byte[] bytes = new byte[Math.toIntExact(owner.tape.length(node))];
      owner.tape.copyStringUtf8(node, bytes, 0);
      return TruffleString.fromByteArrayUncached(
          bytes, 0, bytes.length, TruffleString.Encoding.UTF_8, false);
    }

    @ExportMessage
    boolean isNumber() {
      return TapeValue.isNumberTag(tag());
    }

    @TruffleBoundary
    private static @Nullable BigInteger exactInteger(TapeOwner owner, long node) {
      return TapeValue.exactInteger(owner, node);
    }

    @TruffleBoundary
    private static boolean fitsSigned(TapeOwner owner, long node, long min, long max) {
      return TapeValue.fitsSigned(owner, node, min, max);
    }

    @TruffleBoundary
    private static double exactDouble(TapeOwner owner, long node) {
      return TapeValue.exactDouble(owner, node);
    }

    @TruffleBoundary
    private static long exactLong(TapeOwner owner, long node) throws UnsupportedMessageException {
      BigInteger exact = TapeValue.exactInteger(owner, node);
      if (exact == null || exact.bitLength() >= 64) throw UnsupportedMessageException.create();
      return exact.longValue();
    }

    private boolean fits(long min, long max) {
      int tag = tag();
      if (tag == ValueTape.I64) {
        long v = owner.tape.signedValue(node);
        return v >= min && v <= max;
      }
      return TapeValue.isNumberTag(tag) && fitsSigned(owner, node, min, max);
    }

    private double doubleOrNaN() {
      if (tag() == ValueTape.F64) return owner.tape.doubleValue(node);
      return exactDouble(owner, node);
    }

    @ExportMessage
    boolean fitsInByte() {
      return fits(Byte.MIN_VALUE, Byte.MAX_VALUE);
    }

    @ExportMessage
    boolean fitsInShort() {
      return fits(Short.MIN_VALUE, Short.MAX_VALUE);
    }

    @ExportMessage
    boolean fitsInInt() {
      return fits(Integer.MIN_VALUE, Integer.MAX_VALUE);
    }

    @ExportMessage
    boolean fitsInLong() {
      return fits(Long.MIN_VALUE, Long.MAX_VALUE);
    }

    @ExportMessage
    boolean fitsInBigInteger() {
      int tag = tag();
      return tag == ValueTape.I64
          || (TapeValue.isNumberTag(tag) && exactInteger(owner, node) != null);
    }

    @ExportMessage
    boolean fitsInDouble() {
      return tag() == ValueTape.F64 || !Double.isNaN(doubleOrNaN());
    }

    @ExportMessage
    boolean fitsInFloat() {
      double d = doubleOrNaN();
      return (tag() == ValueTape.F64 && Double.isNaN(d))
          || !Double.isNaN(d) && (double) (float) d == d;
    }

    private long longInterop() throws UnsupportedMessageException {
      if (tag() == ValueTape.I64) return owner.tape.signedValue(node);
      return exactLong(owner, node);
    }

    private double doubleInterop() throws UnsupportedMessageException {
      double d = doubleOrNaN();
      if (Double.isNaN(d) && tag() != ValueTape.F64) throw UnsupportedMessageException.create();
      return d;
    }

    private boolean booleanInterop() throws UnsupportedMessageException {
      if (tag() != ValueTape.BOOL) throw UnsupportedMessageException.create();
      return owner.tape.booleanValue(node);
    }

    @ExportMessage
    byte asByte() throws UnsupportedMessageException {
      if (!fitsInByte()) throw UnsupportedMessageException.create();
      return (byte) longInterop();
    }

    @ExportMessage
    short asShort() throws UnsupportedMessageException {
      if (!fitsInShort()) throw UnsupportedMessageException.create();
      return (short) longInterop();
    }

    @ExportMessage
    int asInt() throws UnsupportedMessageException {
      if (!fitsInInt()) throw UnsupportedMessageException.create();
      return (int) longInterop();
    }

    @ExportMessage
    BigInteger asBigInteger() throws UnsupportedMessageException {
      tag();
      BigInteger exact = exactInteger(owner, node);
      if (exact == null) throw UnsupportedMessageException.create();
      return exact;
    }

    @ExportMessage
    float asFloat() throws UnsupportedMessageException {
      if (!fitsInFloat()) throw UnsupportedMessageException.create();
      return (float) doubleOrNaN();
    }

    @ExportMessage
    static final class AsLong {
      @Specialization(
          guards = {
            "ownerClass(receiver) == ownerType",
            "readerMatches(receiver, ownerType, tapeClass)"
          },
          limit = "3")
      static long cached(
          GuestTapeValue receiver,
          @Cached(value = "ownerClass(receiver)") Class<? extends TapeOwner> ownerType,
          @Cached(value = "readerClass(receiver)") Class<? extends TapeReader> tapeClass)
          throws UnsupportedMessageException {
        TapeOwner owner = CompilerDirectives.castExact(receiver.owner, ownerType);
        checkSpecialized(owner);
        TapeReader tape = CompilerDirectives.castExact(storage(owner), tapeClass);
        if (TapeValue.kindIs(tape, receiver.node, ValueTape.I64))
          return tape.readWord(receiver.node + 1);
        return exactLong(receiver.owner, receiver.node);
      }

      @Specialization(replaces = "cached")
      static long generic(GuestTapeValue receiver) throws UnsupportedMessageException {
        return receiver.longInterop();
      }
    }

    @ExportMessage
    static final class AsDouble {
      @Specialization(
          guards = {
            "ownerClass(receiver) == ownerType",
            "readerMatches(receiver, ownerType, tapeClass)"
          },
          limit = "3")
      static double cached(
          GuestTapeValue receiver,
          @Cached(value = "ownerClass(receiver)") Class<? extends TapeOwner> ownerType,
          @Cached(value = "readerClass(receiver)") Class<? extends TapeReader> tapeClass)
          throws UnsupportedMessageException {
        TapeOwner owner = CompilerDirectives.castExact(receiver.owner, ownerType);
        checkSpecialized(owner);
        TapeReader tape = CompilerDirectives.castExact(storage(owner), tapeClass);
        if (TapeValue.kindIs(tape, receiver.node, ValueTape.F64))
          return Double.longBitsToDouble(tape.readWord(receiver.node + 1));
        double value = exactDouble(receiver.owner, receiver.node);
        if (Double.isNaN(value)) throw UnsupportedMessageException.create();
        return value;
      }

      @Specialization(replaces = "cached")
      static double generic(GuestTapeValue receiver) throws UnsupportedMessageException {
        return receiver.doubleInterop();
      }
    }

    @ExportMessage
    static final class AsBoolean {
      @Specialization(
          guards = {
            "ownerClass(receiver) == ownerType",
            "readerMatches(receiver, ownerType, tapeClass)"
          },
          limit = "3")
      static boolean cached(
          GuestTapeValue receiver,
          @Cached(value = "ownerClass(receiver)") Class<? extends TapeOwner> ownerType,
          @Cached(value = "readerClass(receiver)") Class<? extends TapeReader> tapeClass)
          throws UnsupportedMessageException {
        TapeOwner owner = CompilerDirectives.castExact(receiver.owner, ownerType);
        checkSpecialized(owner);
        TapeReader tape = CompilerDirectives.castExact(storage(owner), tapeClass);
        int kind = TapeReader.kind(tape.readWord(receiver.node));
        if (kind != 1 && kind != 2) throw UnsupportedMessageException.create();
        return kind == 2;
      }

      @Specialization(replaces = "cached")
      static boolean generic(GuestTapeValue receiver) throws UnsupportedMessageException {
        return receiver.booleanInterop();
      }
    }

    @ExportMessage
    static final class IsString {
      @Specialization(
          guards = {
            "ownerClass(receiver) == ownerType",
            "readerMatches(receiver, ownerType, tapeClass)"
          },
          limit = "3")
      static boolean cached(
          GuestTapeValue receiver,
          @Cached(value = "ownerClass(receiver)") Class<? extends TapeOwner> ownerType,
          @Cached(value = "readerClass(receiver)") Class<? extends TapeReader> tapeClass) {
        TapeOwner owner = CompilerDirectives.castExact(receiver.owner, ownerType);
        checkSpecialized(owner);
        TapeReader tape = CompilerDirectives.castExact(storage(owner), tapeClass);
        return TapeValue.kindIs(tape, receiver.node, ValueTape.STRING);
      }

      @Specialization(replaces = "cached")
      static boolean generic(GuestTapeValue receiver) {
        return receiver.tag() == ValueTape.STRING;
      }
    }

    @ExportMessage
    static final class IsNull {
      @Specialization(
          guards = {
            "ownerClass(receiver) == ownerType",
            "readerMatches(receiver, ownerType, tapeClass)"
          },
          limit = "3")
      static boolean cached(
          GuestTapeValue receiver,
          @Cached(value = "ownerClass(receiver)") Class<? extends TapeOwner> ownerType,
          @Cached(value = "readerClass(receiver)") Class<? extends TapeReader> tapeClass) {
        TapeOwner owner = CompilerDirectives.castExact(receiver.owner, ownerType);
        checkSpecialized(owner);
        TapeReader tape = CompilerDirectives.castExact(storage(owner), tapeClass);
        return TapeValue.kindIs(tape, receiver.node, ValueTape.NULL);
      }

      @Specialization(replaces = "cached")
      static boolean generic(GuestTapeValue receiver) {
        return receiver.tag() == ValueTape.NULL;
      }
    }
  }
}
