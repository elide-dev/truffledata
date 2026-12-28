package dev.elide.truffledata.arrow;

import com.oracle.truffle.api.CompilerDirectives.TruffleBoundary;
import com.oracle.truffle.api.nodes.UnexpectedResultException;
import dev.elide.truffledata.ContractViolation;
import dev.elide.truffledata.DataNull;
import dev.elide.truffledata.Field;
import java.lang.invoke.MethodHandles;
import java.lang.invoke.VarHandle;
import java.nio.ByteOrder;
import java.nio.charset.StandardCharsets;
import java.util.Arrays;
import java.util.Objects;

/**
 * Read-only column of a live {@link ArrowBatch}. Primitive getters read directly from the wire.
 * Typed getters throw {@link ContractViolation} for null or a different kind.
 */
public final class ArrowVector {
  private static final VarHandle I32 =
      MethodHandles.byteArrayViewVarHandle(int[].class, ByteOrder.LITTLE_ENDIAN);
  private static final VarHandle I64 =
      MethodHandles.byteArrayViewVarHandle(long[].class, ByteOrder.LITTLE_ENDIAN);
  private final ArrowBatch batch;
  final Field.Kind kind;
  private final int validity;
  private final int offsets;
  private final int data;
  private final int dataLength;

  ArrowVector(
      ArrowBatch batch, Field.Kind kind, int validity, int offsets, int data, int dataLength) {
    this.batch = batch;
    this.kind = kind;
    this.validity = validity;
    this.offsets = offsets;
    this.data = data;
    this.dataLength = dataLength;
  }

  public int size() {
    return batch.size();
  }

  private static boolean bit(byte[] bytes, int start, int i) {
    return (bytes[start + (i >>> 3)] & (1 << (i & 7))) != 0;
  }

  private boolean valid(byte[] bytes, int i) {
    return validity == -1 || bit(bytes, validity, i);
  }

  public boolean isNull(int i) {
    return !valid(batch.bytes(), Objects.checkIndex(i, batch.rows));
  }

  private byte[] require(int i, Field.Kind expected) {
    byte[] bytes = batch.bytes();
    Objects.checkIndex(i, batch.rows);
    if (kind != expected || !valid(bytes, i)) throw mismatch();
    return bytes;
  }

  @TruffleBoundary
  private static ContractViolation mismatch() {
    return new ContractViolation("Arrow value is null or has a different type");
  }

  private long bits(byte[] bytes, int i) {
    return (long) I64.get(bytes, data + i * Long.BYTES);
  }

  public long getLong(int i) {
    return bits(require(i, Field.Kind.INT64), i);
  }

  public double getDouble(int i) {
    return Double.longBitsToDouble(bits(require(i, Field.Kind.FLOAT64), i));
  }

  public boolean getBoolean(int i) {
    return bit(require(i, Field.Kind.BOOLEAN), data, i);
  }

  public String getString(int i) {
    return text(require(i, Field.Kind.STRING), i);
  }

  public ArrowBinary getBinary(int i) {
    return binary(require(i, Field.Kind.ARRAY), i);
  }

  private int offset(byte[] bytes, int i) {
    return (int) I32.get(bytes, offsets + i * Integer.BYTES);
  }

  // Objects.checkFromToIndex reaches List.of on its failure path in guest compilation.
  private void checkSpan(int start, int end) {
    if (start < 0 || end < start || end > dataLength) throw invalidSpan();
  }

  @TruffleBoundary
  private static IllegalStateException invalidSpan() {
    return new IllegalStateException("Arrow offsets changed during borrow");
  }

  // At most one decoded prefix per batch, discarded with its backing storage.
  static final class Prefix {
    final int offset;
    final int length;
    final String value;

    Prefix(int offset, int length, String value) {
      this.offset = offset;
      this.length = length;
      this.value = value;
    }
  }

  @TruffleBoundary
  private String text(byte[] bytes, int i) {
    int start = offset(bytes, i);
    int end = offset(bytes, i + 1);
    checkSpan(start, end);
    int length = end - start;
    int from = data + start;
    if (length >= 128 && length <= 4096) {
      var prefix = batch.prefix;
      if (prefix == null) {
        int n = length;
        // Bound the search for a reusable prefix on long ASCII-only columns.
        while (n >= 128 && length - n < 32 && bytes[from + n - 1] >= 0) n--;
        if (n >= 128 && bytes[from + n - 1] < 0) {
          prefix = new Prefix(from, n, new String(bytes, from, n, StandardCharsets.UTF_8));
          batch.prefix = prefix;
        }
      }
      if (prefix != null
          && length >= prefix.length
          && Arrays.equals(
              bytes,
              prefix.offset,
              prefix.offset + prefix.length,
              bytes,
              from,
              from + prefix.length)) {
        return prefix.value.concat(
            new String(
                bytes, from + prefix.length, length - prefix.length, StandardCharsets.UTF_8));
      }
      // For small working sets and uniform text the JDK's branching decoder
      // is usually cheaper. Reuse scratch for large, mixed-width columns only.
      if (dataLength >= 65536 && mixedWidths(bytes, from)) {
        return decodeText(bytes, from, from + length, batch.textScratch(length));
      }
    }
    return new String(bytes, from, length, StandardCharsets.UTF_8);
  }

  private static boolean mixedWidths(byte[] bytes, int from) {
    // Sample 64 bytes inside a checked value of at least 128 bytes. A
    // continuation contributes bit 1, which is excluded from the count.
    int widths = 0;
    for (int i = from; i < from + 64; i++) {
      widths |= 1 << Integer.numberOfLeadingZeros(~(bytes[i] << 24));
    }
    return Integer.bitCount(widths & ~2) >= 3;
  }

  // Each non-null span was validated on entry. Count leading ones to get the
  // UTF-8 width, pack the six-bit payloads, and discard bytes after this scalar.
  private static String decodeText(byte[] src, int start, int end, char[] dst) {
    int n = 0;
    for (int p = start; p < end; ) {
      int remaining = end - p;
      int word;
      if (remaining >= 4) {
        word = Integer.reverseBytes((int) I32.get(src, p));
      } else {
        word = src[p] << 24;
        if (remaining >= 2) word |= (src[p + 1] & 255) << 16;
        if (remaining == 3) word |= (src[p + 2] & 255) << 8;
      }
      int ones = Integer.numberOfLeadingZeros(~word);
      int width = Math.max(1, ones);
      if (width > 4 || width > remaining) throw invalidSpan();
      int bits =
          (((word >>> 24) & (127 >>> ones)) << 18)
              | ((word >>> 4) & (63 << 12))
              | ((word >>> 2) & (63 << 6))
              | (word & 63);
      int cp = bits >>> ((4 - width) * 6);
      p += width;
      // Only a four-byte scalar emits two units. For shorter ones the
      // second write replaces the first at the same position.
      dst[n] = Character.highSurrogate(cp);
      dst[n + (width >>> 2)] = width == 4 ? Character.lowSurrogate(cp) : (char) cp;
      n += 1 + (width >>> 2);
    }
    return new String(dst, 0, n);
  }

  private ArrowBinary binary(byte[] bytes, int i) {
    int start = offset(bytes, i);
    int end = offset(bytes, i + 1);
    checkSpan(start, end);
    return new ArrowBinary(batch, data + start, end - start);
  }

  /** UTF-16 code units for text or bytes for binary, without allocating the value. */
  public int length(int i) {
    byte[] bytes = require(i, kind);
    if (kind != Field.Kind.STRING && kind != Field.Kind.ARRAY) throw mismatch();
    int start = offset(bytes, i);
    int end = offset(bytes, i + 1);
    checkSpan(start, end);
    if (kind == Field.Kind.ARRAY) return end - start;
    int units = 0;
    for (int p = data + start; p < data + end; p++) {
      // Validated UTF-8. Continuations add zero, supplementary leaders contribute a pair.
      int b = bytes[p] & 255;
      units += (b & 0xc0) == 0x80 ? 0 : b >= 0xf0 ? 2 : 1;
    }
    return units;
  }

  /** Read a normalized value, including DataNull on a null slot. */
  public Object get(int i) {
    byte[] bytes = batch.bytes();
    Objects.checkIndex(i, batch.rows);
    if (!valid(bytes, i)) return DataNull.INSTANCE;
    return switch (kind) {
      case INT64 -> bits(bytes, i);
      case FLOAT64 -> Double.longBitsToDouble(bits(bytes, i));
      case BOOLEAN -> bit(bytes, data, i);
      case STRING -> text(bytes, i);
      case ARRAY -> binary(bytes, i);
      default -> throw mismatch();
    };
  }

  // Rows were bounds checked at creation. Preserve the actual value on guest type misses.
  long readLong(int i) throws UnexpectedResultException {
    byte[] bytes = batch.bytes();
    if (kind == Field.Kind.INT64 && valid(bytes, i)) return bits(bytes, i);
    throw new UnexpectedResultException(get(i));
  }

  double readDouble(int i) throws UnexpectedResultException {
    byte[] bytes = batch.bytes();
    if (kind == Field.Kind.FLOAT64 && valid(bytes, i))
      return Double.longBitsToDouble(bits(bytes, i));
    throw new UnexpectedResultException(get(i));
  }

  boolean readBoolean(int i) throws UnexpectedResultException {
    byte[] bytes = batch.bytes();
    if (kind == Field.Kind.BOOLEAN && valid(bytes, i)) return bit(bytes, data, i);
    throw new UnexpectedResultException(get(i));
  }
}
