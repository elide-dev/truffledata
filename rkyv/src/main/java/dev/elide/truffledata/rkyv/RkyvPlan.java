package dev.elide.truffledata.rkyv;

import dev.elide.truffledata.rkyv.generated.RkyvNativeConstants;
import java.lang.foreign.MemorySegment;
import java.util.Objects;

/** Root schema for an aligned little-endian rkyv 0.8 archive with 32-bit relative pointers. */
public final class RkyvPlan {
  public static final RkyvPlan BYTES = new RkyvPlan(RkyvNativeConstants.BYTES, 1, 8, 4, 0);
  public static final RkyvPlan U32 = new RkyvPlan(RkyvNativeConstants.U32, 4, 8, 4, 0);
  public static final RkyvPlan I64 = new RkyvPlan(RkyvNativeConstants.I64, 8, 8, 4, 0);

  final int kind;
  final int width;
  final int rootSize;
  final int rootAlign;
  final int offset;

  private RkyvPlan(int kind, int width, int rootSize, int rootAlign, int offset) {
    this.kind = kind;
    this.width = width;
    this.rootSize = rootSize;
    this.rootAlign = rootAlign;
    this.offset = offset;
  }

  /** Project this vector type at the archived struct offset emitted by the Rust schema compiler. */
  public RkyvPlan field(int size, int align, int fieldOffset) {
    if (align < 4
        || Integer.bitCount(align) != 1
        || size < 8
        || size % align != 0
        || fieldOffset < 0
        || fieldOffset > size - 8
        || fieldOffset % 4 != 0)
      throw new IllegalArgumentException("Invalid archived vector field layout");
    return new RkyvPlan(kind, width, size, align, fieldOffset);
  }

  private int payloadBytes(long span) {
    if (span < 0) throw new IllegalArgumentException("Invalid or misaligned rkyv archive");
    int length = Math.toIntExact(span & 0xffff_ffffL);
    if (length % width != 0) throw new IllegalStateException("Invalid rkyv projection length");
    return length;
  }

  RkyvVector view(MemorySegment archive, long span) {
    int length = payloadBytes(span);
    return new RkyvVector(this, archive.asSlice(span >>> 32, length).asReadOnly());
  }

  RkyvVector view(byte[] archive, int offset, int length, long span) {
    int bytes = payloadBytes(span);
    int relative = (int) (span >>> 32);
    Objects.checkFromIndexSize(relative, bytes, length);
    return new RkyvVector(this, archive, offset + relative, bytes / width);
  }
}
