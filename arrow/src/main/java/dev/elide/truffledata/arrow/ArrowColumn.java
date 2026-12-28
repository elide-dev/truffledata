package dev.elide.truffledata.arrow;

import java.nio.ByteBuffer;
import java.nio.CharBuffer;
import java.nio.charset.CharsetEncoder;
import java.nio.charset.StandardCharsets;
import java.util.Arrays;
import org.jspecify.annotations.Nullable;

/**
 * A source column for {@link Arrow#encode(ArrowColumn...)}. Arrays are borrowed through encode.
 * Omit the validity bitmap on primitives for a required field. Supply exactly ceil(rows / 8) bytes
 * for a nullable field, with bit 0 of byte 0 indicating validity of the first value. Text and
 * binary columns are nullable by default and take null elements directly.
 */
public final class ArrowColumn {
  final int rows;
  private final byte[] name;
  private final int kind;
  private final Object values;
  private final boolean nullable;
  private final byte @Nullable [] validity;

  private ArrowColumn(
      String name,
      int kind,
      int rows,
      Object values,
      boolean nullable,
      byte @Nullable [] validity) {
    if (rows > Arrow.MAX_ROWS) throw new IllegalArgumentException("Too many Arrow rows");
    if (name.length() > 65535 || utf8Length(name) > 65535)
      throw new IllegalArgumentException("Arrow field name exceeds 65535 UTF-8 bytes");
    if (validity != null && validity.length != bitmapSize(rows))
      throw new IllegalArgumentException("Wrong Arrow bitmap size");
    this.name = name.getBytes(StandardCharsets.UTF_8);
    this.kind = kind;
    this.rows = rows;
    this.values = values;
    this.nullable = nullable;
    this.validity = validity;
  }

  public static ArrowColumn longs(String name, long[] values) {
    return longs(name, values, null);
  }

  public static ArrowColumn longs(String name, long[] values, byte @Nullable [] validity) {
    return new ArrowColumn(name, Arrow.INT64, values.length, values, validity != null, validity);
  }

  public static ArrowColumn doubles(String name, double[] values) {
    return doubles(name, values, null);
  }

  public static ArrowColumn doubles(String name, double[] values, byte @Nullable [] validity) {
    return new ArrowColumn(name, Arrow.FLOAT64, values.length, values, validity != null, validity);
  }

  public static ArrowColumn booleans(String name, boolean[] values) {
    return booleans(name, values, null);
  }

  public static ArrowColumn booleans(String name, boolean[] values, byte @Nullable [] validity) {
    return new ArrowColumn(name, Arrow.BOOL, values.length, values, validity != null, validity);
  }

  public static ArrowColumn strings(String name, @Nullable String[] values) {
    return strings(name, values, true);
  }

  public static ArrowColumn strings(String name, @Nullable String[] values, boolean nullable) {
    return new ArrowColumn(name, Arrow.UTF8, values.length, values, nullable, null);
  }

  public static ArrowColumn binary(String name, byte[] @Nullable [] values) {
    return binary(name, values, true);
  }

  public static ArrowColumn binary(String name, byte[] @Nullable [] values, boolean nullable) {
    return new ArrowColumn(name, Arrow.BINARY, values.length, values, nullable, null);
  }

  void checkDisjoint(byte[] workspace, byte[] output) {
    if (validity == workspace || validity == output)
      throw new IllegalArgumentException("Aliased Arrow validity");
    if (kind == Arrow.BINARY) {
      for (Object blob : (@Nullable Object[]) values)
        if (blob == workspace || blob == output)
          throw new IllegalArgumentException("Aliased Arrow binary");
    }
  }

  private static int bitmapSize(int rows) {
    return (rows + 7) >>> 3;
  }

  private static long utf8Length(String text) {
    long n = 0;
    for (int i = 0; i < text.length(); ) {
      int cp = text.codePointAt(i);
      if (cp >= 0xd800 && cp <= 0xdfff)
        throw new IllegalArgumentException("Unpaired surrogate in Arrow text");
      n += cp < 128 ? 1 : cp < 2048 ? 2 : cp < 65536 ? 3 : 4;
      i += Character.charCount(cp);
    }
    return n;
  }

  // The wire encoder reads one contiguous region. Size it before writing, including the terminal
  // offset even on empty variable-width columns. No per-row strings or byte arrays are retained.
  int describe(ByteBuffer directory, int base) {
    int start = base + name.length;
    int validityOffset = nullable ? start : -1;
    if (nullable) start += bitmapSize(rows);
    int offsets = -1;
    long length;
    if (kind == Arrow.UTF8 || kind == Arrow.BINARY) {
      offsets = start;
      start += (rows + 1) * Integer.BYTES;
      length = 0;
      for (Object v : (@Nullable Object[]) values) {
        if (v == null) {
          if (!nullable) throw new IllegalArgumentException("Null in required Arrow column");
        } else {
          length += v instanceof String s ? utf8Length(s) : ((byte[]) v).length;
          Arrow.checkSize(start + length);
        }
      }
    } else {
      length = kind == Arrow.BOOL ? bitmapSize(rows) : rows * Long.BYTES;
    }
    Arrow.checkSize(start + length);
    directory
        .putInt(kind)
        .putInt(nullable ? 1 : 0)
        .putInt(base)
        .putInt(name.length)
        .putInt(validityOffset)
        .putInt(offsets)
        .putInt(start)
        .putInt((int) length);
    return start + (int) length;
  }

  private static void setBit(ByteBuffer out, int start, int i) {
    int p = start + (i >>> 3);
    out.put(p, (byte) (out.get(p) | (1 << (i & 7))));
  }

  void write(ByteBuffer out, ByteBuffer directory, int base, CharsetEncoder encoder) {
    out.put(name);
    int bitmap = directory.getInt(base + 16);
    int offsets = directory.getInt(base + 20);
    int data = directory.getInt(base + 24);
    if (validity != null) out.put(validity);
    else if (nullable) Arrays.fill(out.array(), bitmap, bitmap + bitmapSize(rows), (byte) 0);
    out.position(data);
    if (values instanceof long[] longs) {
      out.asLongBuffer().put(longs);
    } else if (values instanceof double[] doubles) {
      out.asDoubleBuffer().put(doubles);
    } else if (values instanceof boolean[] booleans) {
      Arrays.fill(out.array(), data, data + bitmapSize(rows), (byte) 0);
      for (int i = 0; i < rows; i++) if (booleans[i]) setBit(out, data, i);
    } else {
      out.putInt(offsets, 0);
      @Nullable Object[] elements = (@Nullable Object[]) values;
      for (int i = 0; i < rows; i++) {
        Object v = elements[i];
        if (v != null) {
          if (nullable) setBit(out, bitmap, i);
          if (v instanceof String text) {
            if (!encoder.reset().encode(CharBuffer.wrap(text), out, true).isUnderflow())
              throw new IllegalArgumentException("Invalid or changed Arrow text");
          } else {
            out.put((byte[]) v);
          }
        }
        out.putInt(offsets + (i + 1) * Integer.BYTES, out.position() - data);
      }
    }
    out.position(data + directory.getInt(base + 28));
  }
}
