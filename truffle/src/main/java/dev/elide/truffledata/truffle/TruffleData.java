package dev.elide.truffledata.truffle;

import com.oracle.truffle.api.CompilerDirectives;
import com.oracle.truffle.api.CompilerDirectives.TruffleBoundary;
import com.oracle.truffle.api.dsl.Cached;
import com.oracle.truffle.api.dsl.GenerateInline;
import com.oracle.truffle.api.dsl.GenerateUncached;
import com.oracle.truffle.api.dsl.NeverDefault;
import com.oracle.truffle.api.dsl.Specialization;
import com.oracle.truffle.api.interop.TruffleObject;
import com.oracle.truffle.api.nodes.Node;
import com.oracle.truffle.api.strings.TruffleString;
import dev.elide.truffledata.*;
import dev.elide.truffledata.tape.TapeTruffleExports;
import dev.elide.truffledata.tape.TapeValue;

/**
 * Truffle guest interop bridge for pure-Java {@code truffledata-core}, {@code truffledata-tape},
 * {@code truffledata-protobuf-runtime}, {@code truffledata-csv}, and {@code truffledata-arrow}
 * values.
 */
public final class TruffleData {
  private TruffleData() {}

  /**
   * Partial-evaluation-friendly guest projection node that specializes on exact runtime value
   * classes so interface checks fold to compile-time constants without {@code VIRTUAL_INSTANCEOF}.
   */
  @GenerateUncached
  @GenerateInline(false)
  public abstract static class ProjectNode extends Node {
    public abstract Object execute(Object value);

    @NeverDefault
    public static ProjectNode create() {
      return TruffleDataFactory.ProjectNodeGen.create();
    }

    static Class<?> valueClass(Object value) {
      return value.getClass();
    }

    @Specialization(guards = "value == null")
    static Object nullValue(Object value) {
      return value;
    }

    @Specialization(
        guards = {"value != null", "valueClass(value) == cachedClass"},
        limit = "3")
    static Object cached(Object value, @Cached("valueClass(value)") Class<?> cachedClass) {
      return guest(CompilerDirectives.castExact(value, cachedClass));
    }

    @Specialization(replaces = {"nullValue", "cached"})
    @TruffleBoundary
    static Object generic(Object value) {
      return guest(value);
    }
  }

  /**
   * Projects a TruffleData value to a Truffle interop value ({@link TruffleObject} or Truffle
   * primitive/String). Values that already implement {@link TruffleObject} or are guest primitives
   * pass through with zero allocation.
   */
  public static Object guest(Object value) {
    if (value instanceof TruffleObject
        || value instanceof Long
        || value instanceof Double
        || value instanceof Boolean
        || value instanceof String
        || value instanceof Integer
        || value instanceof Short
        || value instanceof Byte
        || value instanceof Float
        || value instanceof Character) {
      return value;
    }
    if (value == DataNull.INSTANCE) return GuestViews.GuestNull.INSTANCE;
    if (value == Missing.INSTANCE) return GuestViews.GuestMissing.INSTANCE;
    if (value instanceof TapeValue tape) return TapeTruffleExports.guest(tape);
    if (value instanceof AbstractRow row) return new GuestViews.GuestRow(row);
    if (value instanceof RowBatch batch) return new GuestViews.GuestRowBatch(batch);
    if (value instanceof OwnedArray owned) return new GuestViews.GuestOwnedArray(owned);
    if (value instanceof BorrowedArray borrowed) return new GuestViews.GuestBorrowedArray(borrowed);
    if (value instanceof Utf8Text text) return new GuestViews.GuestUtf8Text(text);
    if (value instanceof DataGraph graph) return TruffleGraph.guest(graph);
    if (value instanceof ExactNumber exact) return new GuestViews.GuestExactNumber(exact);
    return value;
  }

  /** Unwraps a guest wrapper back to its underlying pure-Java TruffleData value if wrapped. */
  public static Object unwrap(Object value) {
    if (value == GuestViews.GuestNull.INSTANCE) return DataNull.INSTANCE;
    if (value == GuestViews.GuestMissing.INSTANCE) return Missing.INSTANCE;
    if (value instanceof GuestViews.GuestRow row) return row.unwrap();
    if (value instanceof GuestViews.GuestRowBatch batch) return batch.unwrap();
    if (value instanceof GuestViews.GuestOwnedArray owned) return owned.unwrap();
    if (value instanceof GuestViews.GuestBorrowedArray borrowed) return borrowed.unwrap();
    if (value instanceof GuestViews.GuestUtf8Text text) return text.unwrap();
    if (value instanceof TruffleGraph.Value graph) return graph.node;
    if (value instanceof GuestViews.GuestExactNumber exact) return exact.unwrap();
    if (value instanceof TapeTruffleExports.GuestTapeValue tape)
      return TapeTruffleExports.unwrap(tape);
    return value;
  }

  /** Materializes a UTF-8 {@link TruffleString} from {@code text} in one copy with no intermediate {@link String}. */
  @TruffleBoundary
  public static TruffleString toTruffleString(Utf8Text text) {
    byte[] utf8 = new byte[text.length()];
    text.copyTo(utf8, 0);
    return TruffleString.fromByteArrayUncached(
        utf8, 0, utf8.length, TruffleString.Encoding.UTF_8, false);
  }

  /** Representation-bound accessor of {@code row} for {@code ordinal}. */
  public static Accessor accessor(AbstractRow row, int ordinal) {
    return Accessor.of(row, ordinal);
  }

  /** Default library-backed accessor of {@code schema} for {@code ordinal}. */
  public static Accessor accessor(Schema schema, int ordinal) {
    return Accessor.of(schema, ordinal);
  }
}
