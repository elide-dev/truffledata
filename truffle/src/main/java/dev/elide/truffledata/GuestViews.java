package dev.elide.truffledata;

import com.oracle.truffle.api.CompilerDirectives;
import com.oracle.truffle.api.CompilerDirectives.TruffleBoundary;
import com.oracle.truffle.api.dsl.Cached;
import com.oracle.truffle.api.dsl.Idempotent;
import com.oracle.truffle.api.dsl.Specialization;
import com.oracle.truffle.api.interop.*;
import com.oracle.truffle.api.library.CachedLibrary;
import com.oracle.truffle.api.library.ExportLibrary;
import com.oracle.truffle.api.library.ExportMessage;
import com.oracle.truffle.api.nodes.UnexpectedResultException;
import com.oracle.truffle.api.strings.TruffleString;
import dev.elide.truffledata.protobuf.ProtoTruffleExports;
import dev.elide.truffledata.tape.TapeTruffleExports;
import dev.elide.truffledata.tape.TypedArray;
import dev.elide.truffledata.truffle.TruffleData;
import dev.elide.truffledata.truffle.TruffleData.ProjectNode;
import java.math.BigInteger;
import org.jspecify.annotations.Nullable;

/** Guest {@link TruffleObject} facades for pure-Java {@code truffledata-core} values. */
public final class GuestViews {
  private GuestViews() {}

  /** Guest interop wrapper for a pure-Java {@link AbstractRow}. */
  @ExportLibrary(DataLibrary.class)
  public static final class GuestRow extends TruffleRow {
    final AbstractRow row;

    public GuestRow(AbstractRow row) {
      super(row.schema());
      this.row = row;
    }

    public AbstractRow unwrap() {
      return row;
    }

    @Override
    protected boolean scoped() {
      return row.scoped();
    }

    @Override
    protected @Nullable SnapshotStorage payloadStorage() {
      return row.payloadStorage();
    }

    @Override
    public Object readValue(int index) {
      return row.readValue(index);
    }

    @Override
    public boolean hasValue(int index) {
      return row.hasValue(index);
    }

    @ExportMessage
    Schema getSchema() {
      return descriptor;
    }

    @ExportMessage
    Object read(int index, @Cached.Shared("data") @CachedLibrary(limit = "3") DataLibrary data) {
      return data.read(row, index);
    }

    @ExportMessage
    long readLong(int index, @Cached.Shared("data") @CachedLibrary(limit = "3") DataLibrary data)
        throws UnexpectedResultException {
      return data.readLong(row, index);
    }

    @ExportMessage
    double readDouble(
        int index, @Cached.Shared("data") @CachedLibrary(limit = "3") DataLibrary data)
        throws UnexpectedResultException {
      return data.readDouble(row, index);
    }

    @ExportMessage
    boolean readBoolean(
        int index, @Cached.Shared("data") @CachedLibrary(limit = "3") DataLibrary data)
        throws UnexpectedResultException {
      return data.readBoolean(row, index);
    }

    @ExportMessage
    boolean isPresent(
        int index, @Cached.Shared("data") @CachedLibrary(limit = "3") DataLibrary data) {
      return data.isPresent(row, index);
    }
  }

  /** Guest interop wrapper for a pure-Java {@link RowBatch} ({@code Batch}, {@code CsvBatch}, {@code ArrowBatch}). */
  @ExportLibrary(InteropLibrary.class)
  public static final class GuestRowBatch implements TruffleObject {
    final RowBatch batch;

    public GuestRowBatch(RowBatch batch) {
      this.batch = batch;
    }

    public RowBatch unwrap() {
      return batch;
    }

    static Class<? extends RowBatch> batchClass(GuestRowBatch receiver) {
      return receiver.batch.getClass();
    }

    @ExportMessage
    boolean hasArrayElements() {
      return true;
    }

    @ExportMessage
    static final class GetArraySize {
      @Specialization(guards = "batchClass(receiver) == cachedClass", limit = "3")
      static long cached(
          GuestRowBatch receiver,
          @Cached("batchClass(receiver)") Class<? extends RowBatch> cachedClass) {
        return CompilerDirectives.castExact(receiver.batch, cachedClass).size();
      }

      @Specialization(replaces = "cached")
      @TruffleBoundary
      static long generic(GuestRowBatch receiver) {
        return receiver.batch.size();
      }
    }

    @ExportMessage
    static final class IsArrayElementReadable {
      @Specialization(guards = "batchClass(receiver) == cachedClass", limit = "3")
      static boolean cached(
          GuestRowBatch receiver,
          long index,
          @Cached("batchClass(receiver)") Class<? extends RowBatch> cachedClass) {
        int size = CompilerDirectives.castExact(receiver.batch, cachedClass).size();
        return index >= 0 && index < size;
      }

      @Specialization(replaces = "cached")
      @TruffleBoundary
      static boolean generic(GuestRowBatch receiver, long index) {
        return index >= 0 && index < receiver.batch.size();
      }
    }

    @ExportMessage
    static final class ReadArrayElement {
      @Specialization(guards = "batchClass(receiver) == cachedClass", limit = "3")
      static Object cached(
          GuestRowBatch receiver,
          long index,
          @Cached("batchClass(receiver)") Class<? extends RowBatch> cachedClass,
          @Cached ProjectNode project)
          throws InvalidArrayIndexException {
        RowBatch exact = CompilerDirectives.castExact(receiver.batch, cachedClass);
        int size = exact.size();
        if (index < 0 || index >= size) throw InvalidArrayIndexException.create(index);
        return project.execute(exact.row((int) index));
      }

      @Specialization(replaces = "cached")
      @TruffleBoundary
      static Object generic(GuestRowBatch receiver, long index) throws InvalidArrayIndexException {
        int size = receiver.batch.size();
        if (index < 0 || index >= size) throw InvalidArrayIndexException.create(index);
        return TruffleData.guest(receiver.batch.row((int) index));
      }
    }
  }

  /** Guest interop wrapper for a pure-Java {@link OwnedArray} (including {@link DataArray}). */
  @ExportLibrary(InteropLibrary.class)
  public static final class GuestOwnedArray implements OwnedArray, TruffleObject {
    final OwnedArray array;

    public GuestOwnedArray(OwnedArray array) {
      this.array = array;
    }

    public OwnedArray unwrap() {
      return array;
    }

    @Override
    public int size() {
      return array.size();
    }

    @Override
    public Object get(int index) {
      return array.get(index);
    }

    @Override
    public boolean isBytes() {
      return array.isBytes();
    }

    @Override
    public void copyBytesTo(byte[] target, int offset) {
      array.copyBytesTo(target, offset);
    }

    static Class<? extends OwnedArray> arrayClass(GuestOwnedArray receiver) {
      return receiver.array.getClass();
    }

    @ExportMessage
    public boolean hasArrayElements() {
      return true;
    }

    @TruffleBoundary
    private static int ownedSizeSlow(OwnedArray array) {
      return array.size();
    }

    static int ownedSize(OwnedArray exact, Class<? extends OwnedArray> cachedClass) {
      if (cachedClass == DataArray.class) return ((DataArray) exact).size();
      if (ProtoTruffleExports.isSlabBytes(cachedClass))
        return ProtoTruffleExports.slabBytesSize(exact);
      if (ProtoTruffleExports.isSlabArray(cachedClass))
        return ProtoTruffleExports.slabArraySize(exact);
      return ownedSizeSlow(exact);
    }

    @ExportMessage
    static final class GetArraySize {
      @Specialization(guards = "arrayClass(receiver) == cachedClass", limit = "3")
      static long cached(
          GuestOwnedArray receiver,
          @Cached("arrayClass(receiver)") Class<? extends OwnedArray> cachedClass) {
        return ownedSize(CompilerDirectives.castExact(receiver.array, cachedClass), cachedClass);
      }

      @Specialization(replaces = "cached")
      @TruffleBoundary
      static long generic(GuestOwnedArray receiver) {
        return receiver.array.size();
      }
    }

    @ExportMessage
    static final class IsArrayElementReadable {
      @Specialization(guards = "arrayClass(receiver) == cachedClass", limit = "3")
      static boolean cached(
          GuestOwnedArray receiver,
          long index,
          @Cached("arrayClass(receiver)") Class<? extends OwnedArray> cachedClass) {
        int size =
            ownedSize(CompilerDirectives.castExact(receiver.array, cachedClass), cachedClass);
        return index >= 0 && index < size;
      }

      @Specialization(replaces = "cached")
      @TruffleBoundary
      static boolean generic(GuestOwnedArray receiver, long index) {
        return index >= 0 && index < receiver.array.size();
      }
    }

    @ExportMessage
    static final class ReadArrayElement {
      @TruffleBoundary
      private static Object readOwnedSlow(OwnedArray array, int index) {
        return TruffleData.guest(array.get(index));
      }

      @Specialization(guards = "arrayClass(receiver) == cachedClass", limit = "3")
      static Object cached(
          GuestOwnedArray receiver,
          long index,
          @Cached("arrayClass(receiver)") Class<? extends OwnedArray> cachedClass,
          @Cached ProjectNode project)
          throws InvalidArrayIndexException {
        OwnedArray exact = CompilerDirectives.castExact(receiver.array, cachedClass);
        int size = ownedSize(exact, cachedClass);
        if (index < 0 || index >= size) throw InvalidArrayIndexException.create(index);
        if (cachedClass == DataArray.class) {
          return project.execute(((DataArray) exact).get((int) index));
        }
        if (ProtoTruffleExports.isSlabBytes(cachedClass)) {
          return ProtoTruffleExports.readSlabBytes(exact, (int) index);
        }
        if (ProtoTruffleExports.isSlabArray(cachedClass)) {
          return project.execute(ProtoTruffleExports.readSlabArray(exact, (int) index));
        }
        return readOwnedSlow(exact, (int) index);
      }

      @Specialization(replaces = "cached")
      @TruffleBoundary
      static Object generic(GuestOwnedArray receiver, long index)
          throws InvalidArrayIndexException {
        int size = receiver.array.size();
        if (index < 0 || index >= size) throw InvalidArrayIndexException.create(index);
        return TruffleData.guest(receiver.array.get((int) index));
      }
    }
  }

  /** Guest interop wrapper for a pure-Java {@link BorrowedArray}. */
  @ExportLibrary(InteropLibrary.class)
  public static final class GuestBorrowedArray implements BorrowedArray, TruffleObject {
    final BorrowedArray array;

    public GuestBorrowedArray(BorrowedArray array) {
      this.array = array;
    }

    public BorrowedArray unwrap() {
      return array;
    }

    @Override
    public int size() {
      return array.size();
    }

    @Override
    public Object element(int index) {
      return array.element(index);
    }

    @Override
    public DataArray snapshot() {
      return array.snapshot();
    }

    static Class<? extends BorrowedArray> arrayClass(GuestBorrowedArray receiver) {
      return receiver.array.getClass();
    }

    @ExportMessage
    public boolean hasArrayElements() {
      return true;
    }

    @ExportMessage
    static final class GetArraySize {
      @Specialization(guards = "arrayClass(receiver) == cachedClass", limit = "3")
      static long cached(
          GuestBorrowedArray receiver,
          @Cached("arrayClass(receiver)") Class<? extends BorrowedArray> cachedClass) {
        return CompilerDirectives.castExact(receiver.array, cachedClass).size();
      }

      @Specialization(replaces = "cached")
      @TruffleBoundary
      static long generic(GuestBorrowedArray receiver) {
        return receiver.array.size();
      }
    }

    @ExportMessage
    static final class IsArrayElementReadable {
      @Specialization(guards = "arrayClass(receiver) == cachedClass", limit = "3")
      static boolean cached(
          GuestBorrowedArray receiver,
          long index,
          @Cached("arrayClass(receiver)") Class<? extends BorrowedArray> cachedClass) {
        int size = CompilerDirectives.castExact(receiver.array, cachedClass).size();
        return index >= 0 && index < size;
      }

      @Specialization(replaces = "cached")
      @TruffleBoundary
      static boolean generic(GuestBorrowedArray receiver, long index) {
        return index >= 0 && index < receiver.array.size();
      }
    }

    @Idempotent
    static boolean isBorrowedBinary(Class<? extends BorrowedArray> type) {
      return BorrowedBinary.class.isAssignableFrom(type);
    }

    @ExportMessage
    static final class ReadArrayElement {
      @TruffleBoundary
      private static Object readBorrowedSlow(BorrowedArray array, int index) {
        return TruffleData.guest(array.element(index));
      }

      @Specialization(guards = "arrayClass(receiver) == cachedClass", limit = "3")
      static Object cached(
          GuestBorrowedArray receiver,
          long index,
          @Cached("arrayClass(receiver)") Class<? extends BorrowedArray> cachedClass)
          throws InvalidArrayIndexException {
        BorrowedArray exact = CompilerDirectives.castExact(receiver.array, cachedClass);
        int size = exact.size();
        if (index < 0 || index >= size) throw InvalidArrayIndexException.create(index);
        if (isBorrowedBinary(cachedClass)) {
          return ((BorrowedBinary) exact).get((int) index);
        }
        if (cachedClass == TypedArray.class) {
          return TapeTruffleExports.readTypedArray((TypedArray) exact, (int) index);
        }
        return readBorrowedSlow(exact, (int) index);
      }

      @Specialization(replaces = "cached")
      @TruffleBoundary
      static Object generic(GuestBorrowedArray receiver, long index)
          throws InvalidArrayIndexException {
        int size = receiver.array.size();
        if (index < 0 || index >= size) throw InvalidArrayIndexException.create(index);
        return TruffleData.guest(receiver.array.element((int) index));
      }
    }
  }

  /** Guest string wrapper for a pure-Java {@link Utf8Text} (such as {@code CsvText}). */
  @ExportLibrary(InteropLibrary.class)
  public static final class GuestUtf8Text implements TruffleObject {
    private final Utf8Text text;

    public GuestUtf8Text(Utf8Text text) {
      this.text = text;
    }

    public Utf8Text unwrap() {
      return text;
    }

    @ExportMessage
    boolean isString() {
      return true;
    }

    @ExportMessage
    @TruffleBoundary
    String asString() {
      return text.toString();
    }

    @ExportMessage
    @TruffleBoundary
    TruffleString asTruffleString() {
      return TruffleData.toTruffleString(text);
    }

    @ExportMessage
    @TruffleBoundary
    Object toDisplayString(@SuppressWarnings("unused") boolean allowSideEffects) {
      return text.toString();
    }
  }

  /** Guest interop singleton for {@link DataNull#INSTANCE}. */
  @ExportLibrary(InteropLibrary.class)
  public static final class GuestNull implements TruffleObject {
    public static final GuestNull INSTANCE = new GuestNull();

    private GuestNull() {}

    @ExportMessage
    boolean isNull() {
      return true;
    }

    @Override
    public String toString() {
      return "null";
    }
  }

  /** Guest interop singleton for {@link Missing#INSTANCE}. */
  @ExportLibrary(InteropLibrary.class)
  public static final class GuestMissing implements TruffleObject {
    public static final GuestMissing INSTANCE = new GuestMissing();

    private GuestMissing() {}

    @ExportMessage
    Object toDisplayString(boolean allowSideEffects) {
      return "<missing>";
    }
  }

  /** Guest interop wrapper for {@link ExactNumber}. */
  @ExportLibrary(InteropLibrary.class)
  public static final class GuestExactNumber implements TruffleObject {
    private final ExactNumber number;

    public GuestExactNumber(ExactNumber number) {
      this.number = number;
    }

    public ExactNumber unwrap() {
      return number;
    }

    @ExportMessage
    boolean isNumber() {
      return true;
    }

    @ExportMessage
    @TruffleBoundary
    boolean fitsInBigInteger() {
      return number.fitsInBigInteger();
    }

    @ExportMessage
    @TruffleBoundary
    boolean fitsInByte() {
      return number.fitsInByte();
    }

    @ExportMessage
    @TruffleBoundary
    boolean fitsInShort() {
      return number.fitsInShort();
    }

    @ExportMessage
    @TruffleBoundary
    boolean fitsInInt() {
      return number.fitsInInt();
    }

    @ExportMessage
    @TruffleBoundary
    boolean fitsInLong() {
      return number.fitsInLong();
    }

    @ExportMessage
    @TruffleBoundary
    boolean fitsInDouble() {
      return number.fitsInDouble();
    }

    @ExportMessage
    @TruffleBoundary
    boolean fitsInFloat() {
      return number.fitsInFloat();
    }

    @ExportMessage
    @TruffleBoundary
    byte asByte() throws UnsupportedMessageException {
      if (!number.fitsInByte()) throw UnsupportedMessageException.create();
      return number.decimal().byteValue();
    }

    @ExportMessage
    @TruffleBoundary
    short asShort() throws UnsupportedMessageException {
      if (!number.fitsInShort()) throw UnsupportedMessageException.create();
      return number.decimal().shortValue();
    }

    @ExportMessage
    @TruffleBoundary
    int asInt() throws UnsupportedMessageException {
      if (!number.fitsInInt()) throw UnsupportedMessageException.create();
      return number.decimal().intValue();
    }

    @ExportMessage
    @TruffleBoundary
    long asLong() throws UnsupportedMessageException {
      if (!number.fitsInLong()) throw UnsupportedMessageException.create();
      return number.decimal().longValue();
    }

    @ExportMessage
    @TruffleBoundary
    float asFloat() throws UnsupportedMessageException {
      if (!number.fitsInFloat()) throw UnsupportedMessageException.create();
      return number.decimal().floatValue();
    }

    @ExportMessage
    @TruffleBoundary
    double asDouble() throws UnsupportedMessageException {
      if (!number.fitsInDouble()) throw UnsupportedMessageException.create();
      return number.decimal().doubleValue();
    }

    @ExportMessage
    @TruffleBoundary
    BigInteger asBigInteger() throws UnsupportedMessageException {
      BigInteger exact = number.boundedInteger();
      if (exact == null) throw UnsupportedMessageException.create();
      return exact;
    }

    @ExportMessage
    @TruffleBoundary
    Object toDisplayString(boolean allowSideEffects) {
      return number.displayString();
    }
  }
}
