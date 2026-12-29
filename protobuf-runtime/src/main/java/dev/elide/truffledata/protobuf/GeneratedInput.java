package dev.elide.truffledata.protobuf;

import dev.elide.truffledata.*;
import java.io.ByteArrayOutputStream;
import java.lang.invoke.MethodHandles;
import java.lang.invoke.VarHandle;
import java.nio.ByteOrder;
import java.nio.charset.StandardCharsets;
import org.jspecify.annotations.Nullable;

/** Bounded cursor for generated codecs. It never escapes into the decoded message. */
public final class GeneratedInput {
  private static final VarHandle WORD =
      MethodHandles.byteArrayViewVarHandle(long[].class, ByteOrder.nativeOrder());
  private static final VarHandle QUAD =
      MethodHandles.byteArrayViewVarHandle(int[].class, ByteOrder.BIG_ENDIAN);
  private static final long ONES = 0x0101010101010101L;
  private static final long HIGH_BITS = 0x8080808080808080L;
  // On AArch64 let the JDK UTF-8 constructor handle ASCII without a separate scan.
  // Native Image builds on the target architecture, so this choice folds into the image.
  @SuppressWarnings("TruffleHostValueInImageHeap")
  private static final boolean SCAN_ASCII =
      switch (System.getProperty("os.arch", "").toLowerCase(java.util.Locale.ROOT)) {
        case "aarch64", "arm64" -> false;
        default -> true;
      };
  private static final byte[] EMPTY = new byte[0];
  private final byte[] source;
  private final ProtoPlan plan;
  private long cells;
  private long stringBytes;
  private int position;
  private @Nullable ByteArrayOutputStream unknown;

  public GeneratedInput(ProtoPlan plan, byte[] source) {
    if (source.length > plan.maxWireBytes()) throw bad("Wire byte budget exceeded");
    this.source = source;
    this.plan = plan;
    cells = plan.size();
    chargeCells(0);
  }

  private static ContractViolation bad(String reason) {
    return new ContractViolation(reason);
  }

  public static int zigzag32(long value) {
    int n = (int) value;
    return (n >>> 1) ^ -(n & 1);
  }

  public static long zigzag64(long value) {
    return (value >>> 1) ^ -(value & 1);
  }

  public static Object unsigned(long value) {
    return Values.normalize(
        value >= 0
            ? java.math.BigInteger.valueOf(value)
            : java.math.BigInteger.valueOf(value & Long.MAX_VALUE).setBit(63));
  }

  public boolean remaining() {
    return position < source.length;
  }

  public int position() {
    return position;
  }

  public int tag() {
    long value = varint();
    if (value < 0 || value > 0xffffffffL || (value >>> 3) == 0 || (value & 7) > 5)
      throw bad("Invalid wire tag");
    return (int) value;
  }

  public long varint() {
    long value = 0;
    for (int shift = 0; shift < 64; shift += 7) {
      if (!remaining()) throw bad("Truncated varint");
      int next = source[position++] & 255;
      if (shift == 63 && (next & 254) != 0) throw bad("Varint overflow");
      value |= (long) (next & 127) << shift;
      if ((next & 128) == 0) return value;
    }
    throw bad("Malformed varint");
  }

  public long fixed(int width) {
    if ((width != 4 && width != 8) || width > source.length - position)
      throw bad("Truncated fixed field");
    long value = 0;
    for (int i = 0; i < width; i++) value |= (long) (source[position++] & 255) << (i * 8);
    return value;
  }

  private int length() {
    long count = varint();
    if (count < 0 || count > source.length - position)
      throw bad("Truncated length-delimited field");
    return (int) count;
  }

  public String string() {
    int length = length();
    String value = decodeText(source, position, length, plan.limits().maxStringBytes() - stringBytes);
    chargeBytes(2L * value.length());
    position += length;
    return value;
  }

  static String decodeText(byte[] source, int start, int count, long remaining) {
    // Each input byte contributes at most one UTF-16 unit. If that upper bound
    // would exceed the budget, validate and count exactly before allocating.
    if (2L * count > remaining) {
      if (2L * utf16Length(source, start, count) > remaining)
        throw bad("Generated payload budget exceeded");
      return new String(source, start, count, StandardCharsets.UTF_8);
    }
    if (count >= 128) {
      if (((long) WORD.get(source, start) & HIGH_BITS) == 0) {
        // Only a fully checked ASCII region can use the single-byte bulk copy.
        if (SCAN_ASCII && asciiEnd(source, start, start + count) == start + count)
          return new String(source, start, count, StandardCharsets.ISO_8859_1);
      } else {
        String repeated = repeatedText(source, start, count);
        if (repeated != null) return repeated;
        if (count >= 512 && (count & 3) == 0 && TextHolder.FACTORY != null) {
          String paired = pairedText(source, start, count, TextHolder.FACTORY);
          if (paired != null) return paired;
        }
      }
    }
    // The UTF-8 constructor replaces every malformed sequence with U+FFFD.
    // Only a decoded replacement character (possibly literal) needs a second pass.
    String value = new String(source, start, count, StandardCharsets.UTF_8);
    if (value.indexOf('\ufffd') >= 0) utf16Length(source, start, count);
    return value;
  }

  // A short repeated Unicode block only needs one conversion. Limit the prefix
  // search and attempt at most one full comparison. A near match or an ordinary
  // string falls back to the general decoder. No input survives the call.
  private static @Nullable String repeatedText(byte[] source, int start, int count) {
    long prefix = (long) WORD.get(source, start);
    // Reject eight widths at a time when none starts with the opening byte.
    // A zero byte in the XOR is necessary, never sufficient, for a match.
    long first = (source[start] & 255L) * ONES;
    for (int width = 1; width <= 64; width++) {
      if ((width & 7) == 1) {
        long diff = (long) WORD.get(source, start + width) ^ first;
        if (((diff - ONES) & ~diff & HIGH_BITS) == 0) {
          width += 7;
          continue;
        }
      }
      if ((long) WORD.get(source, start + width) != prefix || count % width != 0) continue;
      int end = start + count;
      if (!java.util.Arrays.equals(source, start, end - width, source, start + width, end))
        return null;
      // Equal shifted ranges prove every block is identical. A valid UTF-8 field
      // must start with a non-continuation, so each block ends at a scalar boundary.
      utf16Length(source, start, width);
      return new String(source, start, width, StandardCharsets.UTF_8).repeat(count / width);
    }
    return null;
  }

  /** Optional bulk conversion of validated, detached UTF-16 into a Java string. */
  public interface TextFactory {
    String create(char[] chars);
  }

  private static final class TextHolder {
    // Resolve the optional stateless Truffle provider once during image building.
    @SuppressWarnings("TruffleHostValueInImageHeap")
    static final @Nullable TextFactory FACTORY =
        java.util.ServiceLoader.load(TextFactory.class, GeneratedInput.class.getClassLoader())
            .findFirst()
            .orElse(null);
  }

  // Four UTF-8 bytes can encode exactly two UTF-16 units in four ways:
  // two 2-byte scalars, ASCII next to a 3-byte scalar in either order, or
  // one supplementary scalar. Such fields can be decoded directly into
  // exact-sized storage. On a different layout the JDK handles the field.
  private static @Nullable String pairedText(
      byte[] source, int start, int count, TextFactory factory) {
    int end = start + count;
    // Avoid allocating a large temporary for irregular text.
    if (!pairShape((int) QUAD.get(source, start))
        || !pairShape((int) QUAD.get(source, start + 4))
        || !pairShape((int) QUAD.get(source, end - 4))) return null;
    char[] output = new char[count / 2];
    for (int i = 0; i < output.length; i += 2) {
      int word = (int) QUAD.get(source, start + i * 2);
      if ((word & 0xf8c0c0c0) == 0xf0808080) {
        int cp =
            ((word >>> 6) & 0x1c0000) | ((word >>> 4) & 0x3f000)
                | ((word >>> 2) & 0xfc0) | (word & 63);
        if (!Character.isSupplementaryCodePoint(cp)) throw bad("Invalid supplementary scalar");
        output[i] = Character.highSurrogate(cp);
        output[i + 1] = Character.lowSurrogate(cp);
      } else if ((word & 0x80f0c0c0) == 0x00e08080) {
        int cp = ((word >>> 4) & 0xf000) | ((word >>> 2) & 0xfc0) | (word & 63);
        if (cp < 0x800 || (cp & 0xf800) == 0xd800) throw bad("Invalid Unicode scalar");
        output[i] = (char) (word >>> 24);
        output[i + 1] = (char) cp;
      } else if ((word & 0xf0c0c080) == 0xe0808000) {
        output[i] = triple(word >>> 8);
        output[i + 1] = (char) (word & 127);
      } else if ((word & 0xe0c0e0c0) == 0xc080c080) {
        output[i] = pair(word >>> 16);
        output[i + 1] = pair(word);
      } else return null;
    }
    return factory.create(output);
  }

  private static boolean pairShape(int word) {
    return (word & 0xf8c0c0c0) == 0xf0808080
        || (word & 0x80f0c0c0) == 0x00e08080
        || (word & 0xf0c0c080) == 0xe0808000
        || (word & 0xe0c0e0c0) == 0xc080c080;
  }

  private static char pair(int word) {
    char cp = (char) (((word >>> 2) & 0x7c0) | (word & 63));
    if (cp < 0x80) throw bad("Overlong UTF-8");
    return cp;
  }

  private static char triple(int word) {
    char cp = (char) (((word >>> 4) & 0xf000) | ((word >>> 2) & 0xfc0) | (word & 63));
    if (cp < 0x800 || Character.isSurrogate(cp)) throw bad("Invalid Unicode scalar");
    return cp;
  }

  private static int asciiEnd(byte[] source, int cursor, int end) {
    // Unaligned plain loads stay inside this field. Resume strict decoding at the
    // first block with a high bit so a split multi-byte sequence is never skipped.
    while (cursor <= end - 32) {
      long bits =
          (long) WORD.get(source, cursor)
              | (long) WORD.get(source, cursor + 8)
              | (long) WORD.get(source, cursor + 16)
              | (long) WORD.get(source, cursor + 24);
      if ((bits & HIGH_BITS) != 0) break;
      cursor += 32;
    }
    while (cursor <= end - 8 && ((long) WORD.get(source, cursor) & HIGH_BITS) == 0) {
      cursor += 8;
    }
    while (cursor < end && source[cursor] >= 0) cursor++;
    return cursor;
  }

  static int utf16Length(byte[] source, int start, int count) {
    int end = start + count;
    int cursor = asciiEnd(source, start, end);
    int units = cursor - start;
    while (cursor < end) {
      int first = source[cursor++] & 255;
      if (first < 128) {
        units++;
        continue;
      }
      int tails, code, minimum;
      if (first >= 0xc2 && first <= 0xdf) {
        tails = 1;
        code = first & 31;
        minimum = 0x80;
      } else if (first >= 0xe0 && first <= 0xef) {
        tails = 2;
        code = first & 15;
        minimum = 0x800;
      } else if (first >= 0xf0 && first <= 0xf4) {
        tails = 3;
        code = first & 7;
        minimum = 0x10000;
      } else throw bad("Invalid UTF-8 leading byte");
      if (tails > end - cursor) throw bad("Truncated UTF-8");
      for (int i = 0; i < tails; i++) {
        int next = source[cursor++] & 255;
        if ((next & 0xc0) != 0x80) throw bad("Invalid UTF-8 continuation");
        code = code << 6 | next & 63;
      }
      if (code < minimum || code > 0x10ffff || (code >= 0xd800 && code <= 0xdfff))
        throw bad("Invalid Unicode scalar");
      units += code >= 0x10000 ? 2 : 1;
    }
    return units;
  }

  public DataArray bytes() {
    int length = length();
    chargeCells(length);
    DataArray result = DataArray.copyOfBytes(source, position, length);
    position += length;
    return result;
  }

  private void chargeCells(long count) {
    if (count > plan.limits().maxCells() - cells) throw bad("Generated cell budget exceeded");
    cells += count;
  }

  private void chargeBytes(long count) {
    if (count > plan.limits().maxStringBytes() - stringBytes)
      throw bad("Generated payload budget exceeded");
    stringBytes += count;
  }

  public void unknown(int start, int tag) {
    skip(tag, 1);
    retain(start);
  }

  /** Retain a consumed closed-enum value as an unknown field. */
  public void retain(int start) {
    if (start < 0 || start > position) throw new IllegalArgumentException("Invalid offset");
    chargeBytes(position - start);
    if (unknown == null) unknown = new ByteArrayOutputStream();
    unknown.write(source, start, position - start);
  }

  private void skip(int tag, int depth) {
    switch (tag & 7) {
      case 0 -> varint();
      case 1 -> fixed(8);
      case 2 -> {
        int count = length();
        position += count;
      }
      case 3 -> {
        if (depth >= plan.maxDepth()) throw bad("Unknown group depth exceeded");
        while (remaining()) {
          int child = tag();
          if ((child & 7) == 4) {
            if ((child >>> 3) != (tag >>> 3)) throw bad("Mismatched group");
            return;
          }
          skip(child, depth + 1);
        }
        throw bad("Unterminated group");
      }
      case 5 -> fixed(4);
      default -> throw bad("Unexpected end group");
    }
  }

  public byte[] unknownFields() {
    return unknown == null ? EMPTY : unknown.toByteArray();
  }
}
