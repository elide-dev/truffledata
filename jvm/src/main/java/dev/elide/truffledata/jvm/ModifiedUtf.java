package dev.elide.truffledata.jvm;

import static java.io.ObjectStreamConstants.*;

import dev.elide.truffledata.ContractViolation;
import java.lang.invoke.MethodHandles;
import java.lang.invoke.VarHandle;
import java.nio.ByteOrder;
import java.nio.charset.StandardCharsets;
import java.util.Arrays;
import org.jspecify.annotations.Nullable;

/** Java serialization strings encode UTF-16 code units, including isolated surrogates. */
final class ModifiedUtf {
  private static final VarHandle SHORT =
      MethodHandles.byteArrayViewVarHandle(short[].class, ByteOrder.BIG_ENDIAN);
  private static final VarHandle LONG =
      MethodHandles.byteArrayViewVarHandle(long[].class, ByteOrder.BIG_ENDIAN);

  private ModifiedUtf() {}

  // The caller checked the byte budget and string tag. A root string consumes one item at depth 0.
  static String decode(byte[] bytes, char @Nullable [] scratch) {
    if ((short) SHORT.get(bytes, 0) != STREAM_MAGIC
        || (short) SHORT.get(bytes, 2) != STREAM_VERSION)
      throw new ContractViolation("Invalid JVM stream header");
    int start = bytes[4] == TC_STRING ? 7 : 13;
    if (bytes.length < start) throw new ContractViolation("Truncated JVM stream");
    long length = start == 7 ? (short) SHORT.get(bytes, 5) & 65535 : (long) LONG.get(bytes, 5);
    if (length < 0 || length > bytes.length - start)
      throw new ContractViolation("Invalid JVM string size");
    int end = start + (int) length;
    String result = read(bytes, start, end, scratch);
    if (end != bytes.length) throw new ContractViolation("Trailing JVM data");
    return result;
  }

  /** Read a checked slice, returning a fresh string for every wire handle. */
  static String read(byte[] bytes, int start, int end) {
    return read(bytes, start, end, null);
  }

  private static String read(byte[] bytes, int start, int end, char @Nullable [] scratch) {
    // A byte or its predecessor has its high bit set for non-ASCII or raw NUL.
    int i = start;
    while (i <= end - 8) {
      long word = (long) LONG.get(bytes, i);
      if (((word | (word - 0x0101010101010101L)) & 0x8080808080808080L) != 0)
        return modified(bytes, start, end, scratch);
      i += 8;
    }
    while (i < end) if (bytes[i++] <= 0) return modified(bytes, start, end, scratch);
    return new String(bytes, start, end - start, StandardCharsets.ISO_8859_1);
  }

  private static String modified(byte[] bytes, int pos, int end, char @Nullable [] scratch) {
    int length = end - pos;
    if (scratch == null || length > scratch.length)
      return unpack(bytes, pos, end, new char[length]);
    try {
      return unpack(bytes, pos, end, scratch);
    } finally {
      Arrays.fill(scratch, 0, length, (char) 0);
    }
  }

  private static String unpack(byte[] bytes, int pos, int end, char[] text) {
    int size = 0;
    while (pos < end) {
      int c = bytes[pos++];
      if (c > 0) {
        text[size++] = (char) c;
      } else if ((c & 0xe0) == 0xc0) {
        if (pos == end) throw new ContractViolation("Incomplete JVM character");
        int low = bytes[pos++];
        // Signed continuation bytes run from -128 through -65.
        if (low >= -64) throw new ContractViolation("Invalid JVM continuation");
        int value = ((c & 31) << 6) | (low & 63);
        if (value != 0 && value < 128) throw new ContractViolation("Overlong JVM text");
        text[size++] = (char) value;
      } else if ((c & 0xf0) == 0xe0) {
        if (end - pos < 2) {
          if (pos < end && bytes[pos] >= -64)
            throw new ContractViolation("Invalid JVM continuation");
          throw new ContractViolation("Incomplete JVM character");
        }
        int tail = (short) SHORT.get(bytes, pos);
        pos += 2;
        if ((tail & 0xc0c0) != 0x8080) throw new ContractViolation("Invalid JVM continuation");
        int value = ((c & 15) << 12) | ((tail >>> 2) & 0xfc0) | (tail & 63);
        if (value < 2048) throw new ContractViolation("Overlong JVM text");
        text[size++] = (char) value;
      } else throw new ContractViolation("Invalid JVM text");
    }
    return new String(text, 0, size);
  }

  static byte[] encode(String text, int limit, char @Nullable [] scratch) {
    int length = text.length();
    if (length > limit - 7) throw new ContractViolation("JVM byte limit");
    if (scratch != null && length <= scratch.length) {
      try {
        text.getChars(0, length, scratch, 0);
        if (length >= 64 && text.indexOf(0) < 0) {
          // Combine the ASCII check with the first copy. High UTF-16 units need repacking.
          byte[] out = allocate(length, limit);
          int high = 0;
          for (int i = 0; i < length; i++) {
            int c = scratch[i];
            high |= c;
            out[7 + i] = (byte) c;
          }
          if (high < 128) return out;
        }
        return pack(scratch, length, limit);
      } finally {
        Arrays.fill(scratch, 0, length, (char) 0);
      }
    }
    if (length >= 64 && text.indexOf(0) < 0) {
      // A byte-for-code-unit round trip rejects replacements for unencodable input.
      byte[] ascii = text.getBytes(StandardCharsets.US_ASCII);
      if (text.equals(new String(ascii, StandardCharsets.ISO_8859_1))) {
        byte[] out = allocate(length, limit);
        System.arraycopy(ascii, 0, out, out.length - length, length);
        return out;
      }
    }

    return pack(text.toCharArray(), length, limit);
  }

  private static byte[] pack(char[] chars, int length, int limit) {
    // NUL and units above 127 cost one extra byte, plus one more above 2047.
    // Count in long to avoid size overflow.
    long size = length;
    for (int i = 0; i < length; i++) {
      int c = chars[i];
      size += ((c - 1) >>> 31) + ((127 - c) >>> 31) + ((2047 - c) >>> 31);
    }
    byte[] out = allocate(size, limit);
    int pos = out.length - (int) size;
    for (int i = 0; i < length; i++) {
      int c = chars[i];
      if (c > 0 && c < 128) out[pos++] = (byte) c;
      else {
        if (c >= 2048) {
          out[pos++] = (byte) (0xe0 | (c >>> 12));
          out[pos++] = (byte) (0x80 | ((c >>> 6) & 63));
        } else out[pos++] = (byte) (0xc0 | (c >>> 6));
        out[pos++] = (byte) (0x80 | (c & 63));
      }
    }
    return out;
  }

  private static byte[] allocate(long size, int limit) {
    int start = size <= 65535 ? 7 : 13;
    if (size > limit - start) throw new ContractViolation("JVM byte limit");
    byte[] out = new byte[start + (int) size];
    SHORT.set(out, 0, STREAM_MAGIC);
    SHORT.set(out, 2, STREAM_VERSION);
    if (start == 7) {
      out[4] = TC_STRING;
      SHORT.set(out, 5, (short) size);
    } else {
      out[4] = TC_LONGSTRING;
      LONG.set(out, 5, size);
    }
    return out;
  }
}
