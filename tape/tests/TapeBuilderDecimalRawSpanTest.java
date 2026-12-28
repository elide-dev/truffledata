package dev.elide.truffledata.tape;

import static org.junit.jupiter.api.Assertions.*;

import com.oracle.truffle.api.interop.InteropLibrary;
import com.oracle.truffle.api.interop.UnsupportedMessageException;
import com.oracle.truffle.api.strings.TruffleString;
import dev.elide.truffledata.truffle.TruffleTape;
import java.math.BigInteger;
import java.nio.charset.StandardCharsets;
import org.junit.jupiter.api.Test;

/**
 * A 0 raw span is the compact-tape ABI's documented "producer has no source token" state
 * ({@code tape/native/ctape.h}: "0 when the producer has none"): the YAML decoder publishes it by
 * default for quoted and block scalars ({@code YamlOptions.DEFAULT} has {@code retainSource=false},
 * and {@code JavaDecoder.lexical} returns 0 for every quoted style), and the public {@link
 * TapeBuilder#decimalValue(byte[], long, int)} (raw=0) reaches it too. The number interop surface
 * ({@link TapeValue#numberText()} and every {@code fitsIn*}/{@code as*} message) must answer from
 * the pooled digits / compact value rather than throw an unchecked {@link IllegalStateException}
 * out of the {@link InteropLibrary} boundary.
 *
 * <p>These tests build the tapes by hand (no native library) through the published {@link
 * TapeBuilder} over a YAML-format owner that takes its lexical span from the tape itself, so the
 * {@code hasAliases()} branch of {@link TapeOwner#numberText(long)} is the one exercised. Span-0
 * numbers are also covered on an alias-free owner built through the public {@link TapeBorrow} with
 * {@code TapeFormat.of("JSON")} (no alias metadata, so {@code hasAliases()} is false), pinning the
 * contract that the 0-span fallback answers from the compact value / pooled digits on every format.
 * The end-to-end behavior across both YAML kernels is covered by
 * {@code yaml/tests/YamlDecimalZeroSpanTest.java}.
 */
class TapeBuilderDecimalRawSpanTest {
  private static final String BIG = "123456789012345678901234567890123"; // 33 integral digits, > uint64
  private static final BigInteger BIG_INT = new BigInteger(BIG);

  /** A confined YAML-format owner whose lexical span is the tape's own raw span. */
  private static final class YamlOwner extends TapeOwner {
    private final TapeFormat format;

    YamlOwner(TapeReader tape, TapeFormat format) {
      super(tape, Thread.currentThread());
      this.format = checkFormat(tape, format);
    }

    @Override public TapeFormat format() { return format; }
    @Override protected boolean alwaysValid() { return true; }
    @Override public long lexical(long node) { return tape.span(node); }
    @Override public byte lexicalByte(long offset) { return tape.inputByte(offset); }
  }

  private static YamlOwner owner(HeapTape tape) {
    int[] meta = new int[(int) tape.nodeCount()];
    return new YamlOwner(tape, TapeFormat.of("YAML").withMetadata(meta));
  }

  /** A one-number YAML tape built with raw=0 (no source token retained). */
  private static TapeValue zeroSpanDecimal(String digits) {
    TapeBuilder b = new TapeBuilder(new byte[0]);
    b.decimalValue(digits.getBytes(StandardCharsets.UTF_8), 0, 0);
    return owner(b.build(0)).root();
  }

  private static TapeValue zeroSpanI64(long value) {
    TapeBuilder b = new TapeBuilder(new byte[0]);
    b.longValue(value, 0, 0);
    return owner(b.build(0)).root();
  }

  /** A YAML DECIMAL with a retained source token (non-zero raw span); the pre-existing happy path. */
  private static TapeValue retainedDecimal(String digits) {
    byte[] token = digits.getBytes(StandardCharsets.UTF_8);
    // HeapTape treats the last 7 input bytes as padding, so leave room for them.
    byte[] input = new byte[token.length + 7];
    System.arraycopy(token, 0, input, 0, token.length);
    TapeBuilder b = new TapeBuilder(input);
    long raw = ((long) 0 << 32) | token.length;
    b.decimalValue(token, raw, 0);
    return owner(b.build(0)).root();
  }

  /** An alias-free (JSON-format, no alias metadata) tape built through the public TapeBorrow surface. */
  private static TapeValue zeroSpanDecimalAliasFree(String digits) {
    TapeBuilder b = new TapeBuilder(new byte[0]);
    b.decimalValue(digits.getBytes(StandardCharsets.UTF_8), 0, 0);
    return new TapeBorrow(b.build(0), TapeFormat.of("JSON")).root();
  }

  private static TapeValue zeroSpanI64AliasFree(long value) {
    TapeBuilder b = new TapeBuilder(new byte[0]);
    b.longValue(value, 0, 0);
    return new TapeBorrow(b.build(0), TapeFormat.of("JSON")).root();
  }

  @Test void decimalZeroSpanAnswersNumberTextAndStringValueFromPooledDigits() {
    TapeValue v = zeroSpanDecimal(BIG);
    assertEquals(TapeValue.Kind.NUMBER, v.kind());
    // numberText() is the documented "available regardless" surface; the pooled digits answer.
    assertEquals(BIG, v.numberText());
    assertEquals(BIG, v.stringValue());
  }

  @Test void decimalZeroSpanFitsAndConvertsAsBigIntegerFromPooledDigits() throws Exception {
    Object v = TruffleTape.guest(zeroSpanDecimal(BIG));
    var interop = InteropLibrary.getUncached();
    assertTrue(interop.isNumber(v));
    // fitsIn* must return a boolean, never throw: a 33-digit integral value fits a BigInteger.
    assertTrue(interop.fitsInBigInteger(v));
    assertEquals(BIG_INT, interop.asBigInteger(v));
    // It does not fit any primitive integer; asLong signals "no fit" via UnsupportedMessageException,
    // never an unchecked IllegalStateException through the @ExportMessage boundary.
    assertFalse(interop.fitsInLong(v));
    assertThrows(UnsupportedMessageException.class, () -> interop.asLong(v));
    assertFalse(interop.fitsInInt(v));
    assertThrows(UnsupportedMessageException.class, () -> interop.asInt(v));
    // Not exactly representable as a binary64 either.
    assertFalse(interop.fitsInDouble(v));
    assertThrows(UnsupportedMessageException.class, () -> interop.asDouble(v));
  }

  @Test void i64ZeroSpanAnswersNumberTextAndInteropFromTheCompactValue() throws Exception {
    TapeValue raw = zeroSpanI64(42);
    Object v = TruffleTape.guest(raw);
    var interop = InteropLibrary.getUncached();
    // A quoted/tagged !!int "42" publishes an I64 with a 0 raw span; numberText() must answer from
    // the compact value, not the (absent) source token. A decimalText-only fallback would throw
    // "Not text" here, so this guards the all-number-kinds branch of numberFallback.
    assertEquals("42", raw.numberText());
    assertTrue(interop.fitsInLong(v));
    assertEquals(42L, interop.asLong(v));
    assertTrue(interop.fitsInInt(v));
    assertEquals(42, interop.asInt(v));
    assertTrue(interop.fitsInBigInteger(v));
    assertEquals(BigInteger.valueOf(42L), interop.asBigInteger(v));
  }

  @Test void zeroSpanNumbersHaveNoRawText() {
    // rawText() is the source-spelling surface; a 0 span means there is no source, so it still
    // throws IllegalStateException (the documented "value has no raw text" path), unchanged by the
    // fix to numberText(). This guards against the number path accidentally absorbing rawText too.
    TapeValue decimal = zeroSpanDecimal(BIG);
    TapeValue i64 = zeroSpanI64(42);
    assertThrows(IllegalStateException.class, decimal::rawText);
    assertThrows(IllegalStateException.class, i64::rawText);
  }

  @Test void retainedDecimalSourceSpanKeepsTheExactLexicalSpelling() throws Exception {
    // Control: a DECIMAL with a retained source token takes the existing lexicalText path and is
    // unchanged by the fix; numberText() returns the source spelling and interop answers as before.
    TapeValue raw = retainedDecimal(BIG);
    Object v = TruffleTape.guest(raw);
    var interop = InteropLibrary.getUncached();
    assertEquals(BIG, raw.numberText());
    assertEquals(BIG, raw.stringValue());
    assertTrue(interop.fitsInBigInteger(v));
    assertEquals(BIG_INT, interop.asBigInteger(v));
    assertFalse(interop.fitsInLong(v));
    assertThrows(UnsupportedMessageException.class, () -> interop.asLong(v));
  }

  @Test void zeroSpanHugeDecimalShortCircuitsWithoutSuperlinearParseCost() {
    // A 0-raw-span DECIMAL with digits past MAX_DECIMAL_TOKEN_BYTES (8192) must short-circuit to
    // null (fit nothing) without paying the superlinear BigDecimal parse cost — the same contract
    // a retained-span huge decimal already enjoys. numberText() still returns the exact spelling:
    // the guard only bounds the parse, not the read.
    String huge = "9".repeat(20_000); // well past the 8192-byte bound
    TapeValue raw = zeroSpanDecimal(huge);
    Object v = TruffleTape.guest(raw);
    var interop = InteropLibrary.getUncached();
    assertTrue(interop.isNumber(v));
    long start = System.nanoTime();
    assertFalse(interop.fitsInBigInteger(v));
    assertFalse(interop.fitsInLong(v));
    assertFalse(interop.fitsInInt(v));
    assertFalse(interop.fitsInByte(v));
    assertFalse(interop.fitsInDouble(v));
    assertFalse(interop.fitsInFloat(v));
    long elapsed = System.nanoTime() - start;
    // Before the fix each fitsIn* call re-parsed the full digit string (~ms per call); after the
    // fix the guard rejects before any BigDecimal construction. 2 s is generous for the materialized
    // numberText read below; the interop calls themselves are sub-millisecond.
    assertTrue(elapsed < 2_000_000_000L, "zero-span token length must bound conversion cost: " + elapsed + "ns");
    // numberText() still returns the full spelling: the guard only bounds the parse, not the read.
    assertEquals(huge, raw.numberText());
  }

  @Test void zeroSpanHugeDecimalRejectsAsBigIntegerWithoutParsing() {
    // Conversions that would expand the BigDecimal (asBigInteger, asLong) must signal "no fit"
    // through UnsupportedMessageException, never throw an unchecked exception or hang.
    String huge = "9".repeat(20_000);
    Object v = TruffleTape.guest(zeroSpanDecimal(huge));
    var interop = InteropLibrary.getUncached();
    assertFalse(interop.fitsInBigInteger(v));
    assertThrows(UnsupportedMessageException.class, () -> interop.asBigInteger(v));
    assertThrows(UnsupportedMessageException.class, () -> interop.asLong(v));
    assertThrows(UnsupportedMessageException.class, () -> interop.asInt(v));
    assertThrows(UnsupportedMessageException.class, () -> interop.asDouble(v));
  }

  @Test void retainedSpanHugeDecimalAlsoShortCircuits() {
    // Control: a retained-span huge DECIMAL already short-circuits via the lexical-span guard;
    // the fix must not regress this path. Both spans and pooled text exceed the bound here.
    String huge = "9".repeat(20_000);
    TapeValue raw = retainedDecimal(huge);
    Object v = TruffleTape.guest(raw);
    var interop = InteropLibrary.getUncached();
    long start = System.nanoTime();
    assertFalse(interop.fitsInBigInteger(v));
    assertFalse(interop.fitsInLong(v));
    assertFalse(interop.fitsInDouble(v));
    long elapsed = System.nanoTime() - start;
    assertTrue(elapsed < 2_000_000_000L, "retained-span token length must bound conversion cost: " + elapsed + "ns");
    assertEquals(huge, raw.numberText());
  }

  @Test void zeroSpanDecimalAtBoundaryStillParses() {
    // A 0-span DECIMAL exactly at MAX_DECIMAL_TOKEN_BYTES must still be parsed by interop (the
    // guard is strictly greater-than, so the boundary is inclusive). A short integral value
    // within the bound fits BigInteger; a huge-exponent value stays cheap.
    String boundary = "9".repeat(TapeValue.MAX_DECIMAL_TOKEN_BYTES);
    TapeValue raw = zeroSpanDecimal(boundary);
    Object v = TruffleTape.guest(raw);
    var interop = InteropLibrary.getUncached();
    assertTrue(interop.isNumber(v));
    long start = System.nanoTime();
    // 8192 integral digits is far past MAX_INTEGER_DIGITS (4096), so it fits no BigInteger.
    assertFalse(interop.fitsInBigInteger(v));
    long elapsed = System.nanoTime() - start;
    assertTrue(elapsed < 2_000_000_000L, "boundary-length decimal must stay cheap: " + elapsed + "ns");
    assertEquals(boundary, raw.numberText());
  }

  @Test void zeroSpanShortDecimalStillParsesAfterFix() throws Exception {
    // Control: a 0-span DECIMAL within the bound must still be parsed and answer interop as
    // before the fix (regression guard against the guard becoming too aggressive).
    TapeValue raw = zeroSpanDecimal(BIG);
    Object v = TruffleTape.guest(raw);
    var interop = InteropLibrary.getUncached();
    assertTrue(interop.fitsInBigInteger(v));
    assertEquals(BIG_INT, interop.asBigInteger(v));
    assertEquals(BIG, raw.numberText());
  }

  // ---- alias-free owner: the !hasAliases() branch of numberText (TapeFormat.of("JSON")) ----
  // A 0 raw span is a documented-valid producer state (tape ABI: "0 when the producer has none").
  // These pin that the span-0 fallback answers from the compact value / pooled digits on every
  // format, not only alias-bearing owners.

  @Test void aliasFreeSpan0DecimalAnswersNumberTextAndStringValueFromPooledDigits() {
    TapeValue v = zeroSpanDecimalAliasFree(BIG);
    assertEquals(TapeValue.Kind.NUMBER, v.kind());
    // numberText() is the documented "available regardless" surface; the pooled digits answer.
    assertEquals(BIG, v.numberText());
    assertEquals(BIG, v.stringValue());
  }

  @Test void aliasFreeSpan0DecimalFitsAndConvertsAsBigIntegerFromPooledDigits() throws Exception {
    Object v = TruffleTape.guest(zeroSpanDecimalAliasFree(BIG));
    var interop = InteropLibrary.getUncached();
    assertTrue(interop.isNumber(v));
    // fitsIn* must return a boolean, never throw an IllegalStateException through the boundary.
    assertTrue(interop.fitsInBigInteger(v));
    assertEquals(BIG_INT, interop.asBigInteger(v));
    assertFalse(interop.fitsInLong(v));
    assertThrows(UnsupportedMessageException.class, () -> interop.asLong(v));
    assertFalse(interop.fitsInInt(v));
    assertThrows(UnsupportedMessageException.class, () -> interop.asInt(v));
    assertFalse(interop.fitsInDouble(v));
    assertThrows(UnsupportedMessageException.class, () -> interop.asDouble(v));
  }

  @Test void aliasFreeSpan0I64AnswersNumberTextAndInteropFromTheCompactValue() throws Exception {
    TapeValue raw = zeroSpanI64AliasFree(42);
    Object v = TruffleTape.guest(raw);
    var interop = InteropLibrary.getUncached();
    // numberText() answers from the compact value rather than the (absent) source token; a
    // decimalText-only fallback would throw "Not a number" here, guarding the all-number-kinds
    // branch of numberFallback on the alias-free path.
    assertEquals("42", raw.numberText());
    assertTrue(interop.fitsInLong(v));
    assertEquals(42L, interop.asLong(v));
    assertTrue(interop.fitsInInt(v));
    assertEquals(42, interop.asInt(v));
    assertTrue(interop.fitsInBigInteger(v));
    assertEquals(BigInteger.valueOf(42L), interop.asBigInteger(v));
    assertTrue(interop.fitsInDouble(v));
    assertEquals(42.0, interop.asDouble(v));
  }

  @Test void aliasFreeSpan0DecimalExportSpellingMatchesNumberText() {
    // TapeText.toJavaString()/toTruffleString() route DECIMAL through owner.numberText(at); the
    // fix must propagate to export sinks, not just the direct numberText()/interop surfaces.
    TapeValue v = zeroSpanDecimalAliasFree(BIG);
    DecimalSink sink = new DecimalSink();
    v.export(sink);
    assertEquals(BIG, sink.java);
    assertEquals(BIG, sink.truffle);
  }

  /** Captures a DECIMAL export event's spelling through both Java String and TruffleString sinks. */
  private static final class DecimalSink implements TapeSink {
    String java;
    String truffle;

    @Override public void beginObject(long members) {}
    @Override public void key(TapeText key) {}
    @Override public void beginArray(long elements) {}
    @Override public void end() {}
    @Override public void nullValue() {}
    @Override public void booleanValue(boolean value) {}
    @Override public void longValue(long value) {}
    @Override public void doubleValue(double value) {}
    @Override public void unsignedValue(long bits) {}
    @Override public void decimalValue(TapeText token) {
      java = token.toJavaString();
      truffle = TruffleTape.toTruffleString(token, TruffleString.Encoding.UTF_8).toJavaStringUncached();
    }
    @Override public void stringValue(TapeText text) {}
  }
}

