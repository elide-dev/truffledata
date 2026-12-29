package dev.elide.truffledata;

import static org.junit.jupiter.api.Assertions.*;

import com.oracle.truffle.api.interop.InteropLibrary;
import com.oracle.truffle.api.interop.UnsupportedMessageException;
import dev.elide.truffledata.truffle.TruffleData;
import java.math.BigDecimal;
import java.math.BigInteger;
import org.junit.jupiter.api.Test;

class ExactNumberTest {
  // The attack value: an 11-byte guest token whose plain expansion is ~1B characters.
  private static final BigDecimal HUGE_POSITIVE = new BigDecimal("1e999999999");
  private static final BigDecimal HUGE_NEGATIVE = new BigDecimal("1e-999999999");

  @Test
  void hugePositiveExponentFitsNothingAndIsNeverExpanded() throws Exception {
    InteropLibrary io = InteropLibrary.getUncached();
    ExactNumber raw = new ExactNumber(HUGE_POSITIVE);
    Object number = TruffleData.guest(raw);
    long start = System.nanoTime();
    assertTrue(io.isNumber(number));
    assertFalse(io.fitsInByte(number));
    assertFalse(io.fitsInShort(number));
    assertFalse(io.fitsInInt(number));
    assertFalse(io.fitsInLong(number));
    assertFalse(io.fitsInBigInteger(number), "1e999999999 must not claim to fit a BigInteger");
    assertFalse(io.fitsInDouble(number), "1e999999999 overflows binary64");
    assertFalse(io.fitsInFloat(number));
    assertThrows(UnsupportedMessageException.class, () -> io.asBigInteger(number));
    assertThrows(UnsupportedMessageException.class, () -> io.asLong(number));
    // The value is still stored losslessly; only conversion is bounded.
    assertEquals(HUGE_POSITIVE, raw.decimal());
    assertTrue(System.nanoTime() - start < 5_000_000_000L, "exponent size must not drive cost");
  }

  @Test
  void hugeNegativeExponentFitsNothingAndIsNeverExpanded() throws Exception {
    InteropLibrary io = InteropLibrary.getUncached();
    ExactNumber raw = new ExactNumber(HUGE_NEGATIVE);
    Object number = TruffleData.guest(raw);
    long start = System.nanoTime();
    assertTrue(io.isNumber(number));
    assertFalse(io.fitsInBigInteger(number));
    assertFalse(io.fitsInLong(number));
    assertFalse(io.fitsInDouble(number), "1e-999999999 underflows to 0.0, not exact");
    assertThrows(UnsupportedMessageException.class, () -> io.asBigInteger(number));
    assertEquals(HUGE_NEGATIVE, raw.decimal());
    assertTrue(System.nanoTime() - start < 5_000_000_000L, "exponent size must not drive cost");
  }

  @Test
  void toDisplayStringNeverMaterializesTheFullExponent() {
    InteropLibrary io = InteropLibrary.getUncached();
    for (BigDecimal token : new BigDecimal[] {HUGE_POSITIVE, HUGE_NEGATIVE}) {
      Object number = TruffleData.guest(new ExactNumber(token));
      long start = System.nanoTime();
      String display = (String) io.toDisplayString(number, false);
      long elapsed = System.nanoTime() - start;
      assertTrue(display.length() < 100, "display must stay compact: " + display.length());
      assertTrue(display.contains("E"), "compact scientific form: " + display);
      assertTrue(elapsed < 5_000_000_000L, "display must not expand the exponent");
    }
  }

  @Test
  void integralDecimalWithinBoundFitsBigInteger() throws Exception {
    InteropLibrary io = InteropLibrary.getUncached();
    Object big = TruffleData.guest(new ExactNumber(new BigDecimal("1e400")));
    assertTrue(io.fitsInBigInteger(big));
    assertEquals(BigInteger.TEN.pow(400), io.asBigInteger(big));
    assertFalse(io.fitsInLong(big));
    assertFalse(io.fitsInDouble(big));
    assertEquals("1" + "0".repeat(400), io.toDisplayString(big, false));
  }

  @Test
  void boundaryDigitsFitAndOneMoreDoesNot() throws Exception {
    InteropLibrary io = InteropLibrary.getUncached();
    // 10^4095 has exactly 4096 integer digits: the boundary fits.
    Object atBound = TruffleData.guest(new ExactNumber(new BigDecimal("1e4095")));
    assertTrue(io.fitsInBigInteger(atBound), "4096 integer digits must fit");
    assertEquals(BigInteger.TEN.pow(4095), io.asBigInteger(atBound));
    // 10^4096 has 4097 integer digits: just beyond the bound, fits nothing.
    ExactNumber rawOver = new ExactNumber(new BigDecimal("1e4096"));
    Object overBound = TruffleData.guest(rawOver);
    assertFalse(io.fitsInBigInteger(overBound), "4097 integer digits must not fit");
    assertFalse(io.fitsInLong(overBound));
    assertThrows(UnsupportedMessageException.class, () -> io.asBigInteger(overBound));
    // The value itself is still stored losslessly.
    assertEquals(new BigDecimal("1e4096"), rawOver.decimal());
  }

  @Test
  void nonIntegralDecimalFitsNoBigInteger() {
    InteropLibrary io = InteropLibrary.getUncached();
    Object money = TruffleData.guest(new ExactNumber(new BigDecimal("999.99")));
    assertFalse(io.fitsInBigInteger(money));
    assertThrows(UnsupportedMessageException.class, () -> io.asBigInteger(money));
    assertEquals("999.99", io.toDisplayString(money, false));
  }

  @Test
  void zeroFitsBigIntegerAndDisplaysPlain() throws Exception {
    InteropLibrary io = InteropLibrary.getUncached();
    Object zero = TruffleData.guest(new ExactNumber(BigDecimal.ZERO));
    assertTrue(io.fitsInBigInteger(zero));
    assertEquals(BigInteger.ZERO, io.asBigInteger(zero));
    assertEquals("0", io.toDisplayString(zero, false));
    Object scaledZero = TruffleData.guest(new ExactNumber(new BigDecimal("0e-10000")));
    assertEquals("0E-10000", io.toDisplayString(scaledZero, false));
    Object extreme = TruffleData.guest(new ExactNumber(new BigDecimal(BigInteger.TEN, Integer.MIN_VALUE)));
    assertFalse(io.fitsInBigInteger(extreme));
    assertEquals("1.0E+2147483649", io.toDisplayString(extreme, false));
    // BigDecimal has no signed zero; "-0" is just zero.
    Object alsoZero = TruffleData.guest(new ExactNumber(new BigDecimal("-0")));
    assertTrue(io.fitsInBigInteger(alsoZero));
    assertEquals(BigInteger.ZERO, io.asBigInteger(alsoZero));
  }

  @Test
  void smallIntegerFitsPrimitiveTypesAndBigInteger() throws Exception {
    InteropLibrary io = InteropLibrary.getUncached();
    ExactNumber rawFortyTwo = new ExactNumber(new BigDecimal("42"));
    Object fortyTwo = TruffleData.guest(rawFortyTwo);
    assertEquals((byte) 42, rawFortyTwo.byteValueExact());
    assertEquals((short) 42, rawFortyTwo.shortValueExact());
    assertEquals(42, rawFortyTwo.intValueExact());
    assertEquals(42L, rawFortyTwo.longValueExact());
    assertEquals(42.0f, rawFortyTwo.floatValueExact());
    assertEquals(42.0d, rawFortyTwo.doubleValueExact());
    assertTrue(io.fitsInByte(fortyTwo));
    assertTrue(io.fitsInShort(fortyTwo));
    assertTrue(io.fitsInInt(fortyTwo));
    assertTrue(io.fitsInLong(fortyTwo));
    assertTrue(io.fitsInBigInteger(fortyTwo));
    assertEquals((byte) 42, io.asByte(fortyTwo));
    assertEquals((short) 42, io.asShort(fortyTwo));
    assertEquals(42, io.asInt(fortyTwo));
    assertEquals(42L, io.asLong(fortyTwo));
    assertEquals(BigInteger.valueOf(42), io.asBigInteger(fortyTwo));
    assertEquals("42", io.toDisplayString(fortyTwo, false));
    Object negative = TruffleData.guest(new ExactNumber(new BigDecimal("-7")));
    assertTrue(io.fitsInByte(negative));
    assertEquals((byte) -7, io.asByte(negative));
    assertEquals(-7L, io.asLong(negative));
    assertEquals(BigInteger.valueOf(-7), io.asBigInteger(negative));
    assertEquals("-7", io.toDisplayString(negative, false));
  }

  @Test
  void binary64RepresentableDecimalFitsDoubleAndFloat() throws Exception {
    InteropLibrary io = InteropLibrary.getUncached();
    Object half = TruffleData.guest(new ExactNumber(new BigDecimal("0.5")));
    assertTrue(io.fitsInDouble(half));
    assertTrue(io.fitsInFloat(half));
    assertFalse(io.fitsInLong(half));
    assertFalse(io.fitsInBigInteger(half));
    assertEquals(0.5, io.asDouble(half));
    assertEquals(0.5f, io.asFloat(half));
    assertThrows(UnsupportedMessageException.class, () -> io.asLong(half));
    ExactNumber rawNotExact = new ExactNumber(new BigDecimal("0.1"));
    Object notExact = TruffleData.guest(rawNotExact);
    assertThrows(ArithmeticException.class, rawNotExact::byteValueExact);
    assertThrows(ArithmeticException.class, rawNotExact::shortValueExact);
    assertThrows(ArithmeticException.class, rawNotExact::intValueExact);
    assertThrows(ArithmeticException.class, rawNotExact::longValueExact);
    assertThrows(ArithmeticException.class, rawNotExact::floatValueExact);
    assertThrows(ArithmeticException.class, rawNotExact::doubleValueExact);
    assertFalse(io.fitsInDouble(notExact), "0.1 is not exactly representable in binary64");
    assertFalse(io.fitsInFloat(notExact));
    assertThrows(UnsupportedMessageException.class, () -> io.asDouble(notExact));
  }

  @Test
  void unsigned64BitFitsBigIntegerButNotLong() throws Exception {
    InteropLibrary io = InteropLibrary.getUncached();
    Object unsigned = TruffleData.guest(new ExactNumber(new BigDecimal("18446744073709551615")));
    assertFalse(io.fitsInLong(unsigned));
    assertTrue(io.fitsInBigInteger(unsigned));
    assertEquals(new BigInteger("18446744073709551615"), io.asBigInteger(unsigned));
  }

  @Test
  void valuesNormalizeWrapsHugeExponentWithoutDeferredExpansion() throws Exception {
    InteropLibrary io = InteropLibrary.getUncached();
    Object raw = Values.normalize(new BigDecimal("1e999999999"));
    assertInstanceOf(ExactNumber.class, raw);
    Object normalized = TruffleData.guest(raw);
    long start = System.nanoTime();
    assertFalse(io.fitsInBigInteger(normalized));
    assertFalse(io.fitsInLong(normalized));
    assertFalse(io.fitsInDouble(normalized));
    assertThrows(UnsupportedMessageException.class, () -> io.asBigInteger(normalized));
    assertTrue(((String) io.toDisplayString(normalized, false)).length() < 100);
    assertTrue(System.nanoTime() - start < 5_000_000_000L, "normalize must not defer expansion");
  }

  @Test
  void toDisplayStringOfLargeFractionalExponentStaysCompact() {
    InteropLibrary io = InteropLibrary.getUncached();
    // 10000 fractional digits exceeds the bound; fall back to compact scientific form.
    Object tiny = TruffleData.guest(new ExactNumber(new BigDecimal("1e-10000")));
    String display = (String) io.toDisplayString(tiny, false);
    assertTrue(display.length() < 100, display);
    assertTrue(display.contains("E"), display);
    // A small fractional exponent stays in plain form.
    Object small = TruffleData.guest(new ExactNumber(new BigDecimal("1e-6")));
    assertEquals("0.000001", io.toDisplayString(small, false));
  }
}
