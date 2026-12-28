package dev.elide.truffledata;

import java.math.BigDecimal;
import java.math.BigInteger;
import org.jspecify.annotations.Nullable;

/** Lossless representation for SQL DECIMAL and unsigned 64-bit Protobuf integers. */
public final class ExactNumber {
  private final BigDecimal value;

  /**
   * Limit integer conversion to this many digits. Huge exponents such as {@code 1e999999999} are
   * never expanded. Matches {@code dev.elide.truffledata.tape.TapeValue}.
   */
  public static final int MAX_INTEGER_DIGITS = 4096;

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
  public @Nullable BigInteger boundedInteger() {
    if (value.signum() == 0) return BigInteger.ZERO;
    if ((long) value.precision() - value.scale() > MAX_INTEGER_DIGITS) return null;
    BigDecimal stripped = value.stripTrailingZeros();
    if (stripped.scale() > 0) return null;
    return stripped.toBigIntegerExact();
  }

  public boolean fitsInBigInteger() {
    return boundedInteger() != null;
  }

  private boolean fits(long min, long max) {
    return fitsInBigInteger()
        && value.compareTo(BigDecimal.valueOf(min)) >= 0
        && value.compareTo(BigDecimal.valueOf(max)) <= 0;
  }

  public boolean fitsInByte() {
    return fits(Byte.MIN_VALUE, Byte.MAX_VALUE);
  }

  public boolean fitsInShort() {
    return fits(Short.MIN_VALUE, Short.MAX_VALUE);
  }

  public boolean fitsInInt() {
    return fits(Integer.MIN_VALUE, Integer.MAX_VALUE);
  }

  public boolean fitsInLong() {
    return fits(Long.MIN_VALUE, Long.MAX_VALUE);
  }

  public boolean fitsInDouble() {
    double n = value.doubleValue();
    return Double.isFinite(n) && new BigDecimal(n).compareTo(value) == 0;
  }

  public boolean fitsInFloat() {
    float n = value.floatValue();
    return Float.isFinite(n) && new BigDecimal((double) n).compareTo(value) == 0;
  }

  public byte byteValueExact() {
    if (!fitsInByte()) throw new ArithmeticException("Out of byte range");
    return value.byteValue();
  }

  public short shortValueExact() {
    if (!fitsInShort()) throw new ArithmeticException("Out of short range");
    return value.shortValue();
  }

  public int intValueExact() {
    if (!fitsInInt()) throw new ArithmeticException("Out of int range");
    return value.intValue();
  }

  public long longValueExact() {
    if (!fitsInLong()) throw new ArithmeticException("Out of long range");
    return value.longValue();
  }

  public float floatValueExact() {
    if (!fitsInFloat()) throw new ArithmeticException("Not exact in float");
    return value.floatValue();
  }

  public double doubleValueExact() {
    if (!fitsInDouble()) throw new ArithmeticException("Not exact in double");
    return value.doubleValue();
  }

  // toPlainString expands the exponent (e.g. 1e999999999 -> ~1B chars); fall back to the compact
  // scientific form of the BigDecimal, which stays proportional to significant digits, when that
  // expansion would exceed the bound.
  private boolean plainStringBounded(BigDecimal decimal) {
    int scale = decimal.scale();
    if (scale > 0) return scale <= MAX_INTEGER_DIGITS;
    return decimal.signum() == 0 || (long) decimal.precision() - scale <= MAX_INTEGER_DIGITS;
  }

  public String displayString() {
    return plainStringBounded(value) ? value.toPlainString() : value.toString();
  }
}
