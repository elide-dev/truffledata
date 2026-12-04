package dev.elide.truffledata;

import com.oracle.truffle.api.CompilerDirectives.TruffleBoundary;
import com.oracle.truffle.api.interop.*;
import com.oracle.truffle.api.library.*;
import java.math.*;
import org.jspecify.annotations.Nullable;

/** Lossless representation for SQL DECIMAL and unsigned 64-bit Protobuf integers. */
@ExportLibrary(InteropLibrary.class)
public final class ExactNumber implements TruffleObject {
  private final BigDecimal value;

  /**
   * Integral decimals longer than this fit no {@link BigInteger}; huge exponents such as {@code
   * 1e999999999} are never expanded. Matches {@code dev.elide.truffledata.tape.TapeValue}.
   */
  static final int MAX_INTEGER_DIGITS = 4096;

  public ExactNumber(BigDecimal value) {
    this.value = value;
  }

  public BigDecimal decimal() {
    return value;
  }

  /**
   * Exact integer of an integral decimal within the digit bound; {@code null} (never expanded) for
   * non-integral values and huge exponents. Cost follows significant digits, not the exponent.
   */
  private @Nullable BigInteger boundedInteger(BigDecimal decimal) {
    if (decimal.signum() == 0) return BigInteger.ZERO;
    BigDecimal stripped = decimal.stripTrailingZeros();
    if (stripped.scale() > 0) return null;
    if ((long) stripped.precision() - stripped.scale() > MAX_INTEGER_DIGITS) return null;
    return stripped.toBigIntegerExact();
  }

  @ExportMessage
  boolean isNumber() {
    return true;
  }

  @ExportMessage
  @TruffleBoundary
  boolean fitsInBigInteger() {
    return boundedInteger(value) != null;
  }

  @TruffleBoundary
  private boolean fits(long min, long max) {
    return fitsInBigInteger()
        && value.compareTo(BigDecimal.valueOf(min)) >= 0
        && value.compareTo(BigDecimal.valueOf(max)) <= 0;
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
  @TruffleBoundary
  boolean fitsInDouble() {
    double n = value.doubleValue();
    return Double.isFinite(n) && new BigDecimal(n).compareTo(value) == 0;
  }

  @ExportMessage
  @TruffleBoundary
  boolean fitsInFloat() {
    float n = value.floatValue();
    return Float.isFinite(n) && new BigDecimal((double) n).compareTo(value) == 0;
  }

  @ExportMessage
  @TruffleBoundary
  byte asByte() throws UnsupportedMessageException {
    if (!fitsInByte()) throw UnsupportedMessageException.create();
    return value.byteValue();
  }

  @ExportMessage
  @TruffleBoundary
  short asShort() throws UnsupportedMessageException {
    if (!fitsInShort()) throw UnsupportedMessageException.create();
    return value.shortValue();
  }

  @ExportMessage
  @TruffleBoundary
  int asInt() throws UnsupportedMessageException {
    if (!fitsInInt()) throw UnsupportedMessageException.create();
    return value.intValue();
  }

  @ExportMessage
  @TruffleBoundary
  long asLong() throws UnsupportedMessageException {
    if (!fitsInLong()) throw UnsupportedMessageException.create();
    return value.longValue();
  }

  @ExportMessage
  @TruffleBoundary
  float asFloat() throws UnsupportedMessageException {
    if (!fitsInFloat()) throw UnsupportedMessageException.create();
    return value.floatValue();
  }

  @ExportMessage
  @TruffleBoundary
  double asDouble() throws UnsupportedMessageException {
    if (!fitsInDouble()) throw UnsupportedMessageException.create();
    return value.doubleValue();
  }

  @ExportMessage
  @TruffleBoundary
  BigInteger asBigInteger() throws UnsupportedMessageException {
    BigInteger exact = boundedInteger(value);
    if (exact == null) throw UnsupportedMessageException.create();
    return exact;
  }

  // toPlainString expands the exponent (e.g. 1e999999999 -> ~1B chars); fall back to the compact
  // scientific form of the BigDecimal, which stays proportional to significant digits, when that
  // expansion would exceed the bound.
  private boolean plainStringBounded(BigDecimal decimal) {
    if (decimal.signum() == 0) return true;
    BigDecimal stripped = decimal.stripTrailingZeros();
    int scale = stripped.scale();
    int precision = stripped.precision();
    if (scale <= 0) return (long) precision - scale <= MAX_INTEGER_DIGITS;
    return (long) scale <= MAX_INTEGER_DIGITS;
  }

  @ExportMessage
  @TruffleBoundary
  Object toDisplayString(boolean allowSideEffects) {
    return plainStringBounded(value) ? value.toPlainString() : value.toString();
  }
}
