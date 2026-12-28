package dev.elide.truffledata.protobuf;

import dev.elide.truffledata.OwnedArray;
import java.util.Objects;

/** An immutable byte span over the owner's slab, without a second payload allocation. */
final class SlabBytes implements OwnedArray {
  private final byte[] bytes;
  private final int offset;
  private final int length;

  SlabBytes(SlabMessage owner, int header) {
    bytes = owner.payloadBytes(header);
    offset = owner.payloadOffset(header);
    length = SlabFormat.stringLength(owner.bytes, header);
  }

  @Override
  public int size() {
    return length;
  }

  @Override
  public boolean isBytes() {
    return true;
  }

  @Override
  public Object get(int index) {
    Objects.checkIndex(index, length);
    return (long) Byte.toUnsignedInt(bytes[offset + index]);
  }

  @Override
  public void copyBytesTo(byte[] target, int targetOffset) {
    Objects.checkFromIndexSize(targetOffset, length, target.length);
    System.arraycopy(bytes, offset, target, targetOffset, length);
  }
}
