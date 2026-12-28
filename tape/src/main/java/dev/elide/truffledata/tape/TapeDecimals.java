package dev.elide.truffledata.tape;

import dev.elide.myna.values.ValueTape;
import java.lang.invoke.MethodHandles;
import java.lang.invoke.VarHandle;
import java.math.BigDecimal;
import java.math.BigInteger;
import java.nio.ByteOrder;

/**
 * Reusable exact decimal reader, one per reader thread. Results are detached. The token limit is
 * {@value TapeValue#MAX_DECIMAL_TOKEN_BYTES} bytes, as in numeric interop. Excessive tokens and
 * exponents outside BigDecimal's range throw NumberFormatException. Use {@link TapeValue#numberText}
 * when the original spelling, including a negative sign on zero, matters.
 */
public final class TapeDecimals {
  private static final VarHandle WORD_BE =
      MethodHandles.byteArrayViewVarHandle(long[].class, ByteOrder.BIG_ENDIAN);
  private final byte[] bytes = new byte[38];
  private final byte[] magnitude = new byte[16];

  /** Read one number directly from its source token, with the same scale as BigDecimal(String). */
  public BigDecimal read(TapeValue value) {
    TapeOwner owner = value.owner();
    owner.check();
    return decimal(owner, value.node());
  }

  /**
   * Read a numeric array into an equally sized destination, in order and without a random-access
   * index. An invalid element can leave earlier entries written.
   */
  public void readArray(TapeValue array, BigDecimal[] output) {
    TapeOwner owner = array.owner();
    owner.check();
    long node = array.node();
    TapeReader tape = owner.tape;
    if (owner.tag(node) != ValueTape.ARRAY) throw new IllegalStateException("Expected an array");
    if (tape.length(node) != output.length) throw new IllegalArgumentException("Wrong output length");
    long child = tape.first(node);
    for (int i = 0; i < output.length; i++) {
      output[i] = decimal(owner, owner.resolve(child));
      child = tape.next(child);
    }
  }

  private BigDecimal decimal(TapeOwner owner, long node) {
    int tag = owner.tag(node);
    if (TapeValue.kindOf(tag) != TapeValue.Kind.NUMBER)
      throw new IllegalStateException("Expected a number");
    long span = owner.lexical(node);
    long length = TapeReader.low(span);
    if (length > TapeValue.MAX_DECIMAL_TOKEN_BYTES
        || (tag == ValueTape.DECIMAL && owner.tape.length(node) > TapeValue.MAX_DECIMAL_TOKEN_BYTES))
      throw new NumberFormatException("Decimal token exceeds the interop limit");
    // Preserve YAML normalization, including alternate radices and pooled scalars without spans.
    if (length == 0 || length > bytes.length || owner.format().hasAliases())
      return new BigDecimal(owner.numberText(node));
    int count = (int) length;
    owner.copyLexical(span >>> 32, bytes, count);
    // With at most 38 bytes, a validated JSON token has at most 38 digits. Its unscaled
    // magnitude fits 128 bits. Tokens of up to 18 bytes need only the low word.
    int i = bytes[0] == '-' ? 1 : 0;
    long high = 0, low = 0;
    int point = -1;
    while (i < count) {
      int c = bytes[i];
      if (c >= '0' && c <= '9') {
        int digit = c - '0';
        long next = low * 10 + digit;
        if (count > 18) {
          long carry = Long.compareUnsigned(next, digit) < 0 ? 1 : 0;
          high = high * 10 + Math.unsignedMultiplyHigh(low, 10) + carry;
        }
        low = next;
      } else if (c == '.') point = i;
      else break;
      i++;
    }
    int scale = point < 0 ? 0 : i - point - 1;
    if (i < count) {
      i++; // e or E
      boolean negative = bytes[i] == '-';
      if (negative || bytes[i] == '+') i++;
      // Leave exponent and scale overflow checks to the JDK outside this safe range.
      if (count - i > 9) return new BigDecimal(owner.numberText(node));
      int exponent = 0;
      for (; i < count; i++) exponent = exponent * 10 + (bytes[i] - '0');
      scale += negative ? exponent : -exponent;
    }
    if (high == 0 && low >= 0) return BigDecimal.valueOf(bytes[0] == '-' ? -low : low, scale);
    WORD_BE.set(magnitude, 0, high);
    WORD_BE.set(magnitude, 8, low);
    return new BigDecimal(new BigInteger(bytes[0] == '-' ? -1 : 1, magnitude), scale);
  }
}
