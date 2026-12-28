package dev.elide.truffledata.protobuf;

import static dev.elide.truffledata.protobuf.SlabFormat.*;

import dev.elide.truffledata.DataArray;
import dev.elide.truffledata.OwnedArray;
import java.util.Objects;

/**
 * Lazy durable list: primitive elements stay unboxed in the slab until requested. The element
 * category, child type, expansion and projection outcome are decided once when the view is
 * created, so an element read is a bounds check, one slab load and the category's conversion.
 */
final class SlabArray implements OwnedArray {
  static final DataArray EMPTY = new DataArray(new Object[0]);

  static final int MESSAGE = 0;
  static final int STRING = 1;
  static final int BYTES = 2;
  static final int INT = 3;
  static final int UINT32 = 4;
  static final int LONG = 5;
  static final int UINT64 = 6;
  static final int FLOAT = 7;
  static final int DOUBLE = 8;
  static final int BOOL = 9;

  final SlabMessage owner;
  final int list;
  final int count;
  final int width;
  final int category;
  final int childType;
  final boolean expandedChild;
  final boolean omitted;

  SlabArray(SlabMessage owner, int type, int ordinal, int list, boolean expanded) {
    this.owner = owner;
    this.list = list;
    count = SlabFormat.listCount(owner.bytes, list);
    width = owner.layout.kind(type, ordinal).element;
    var kind = owner.layout.plan(type).field(ordinal).kind();
    category =
        switch (kind) {
          case MESSAGE, GROUP -> MESSAGE;
          case STRING -> STRING;
          case BYTES -> BYTES;
          case UINT32, FIXED32 -> UINT32;
          case INT64, SINT64, SFIXED64 -> LONG;
          case UINT64, FIXED64 -> UINT64;
          case FLOAT -> FLOAT;
          case DOUBLE -> DOUBLE;
          case BOOL -> BOOL;
          default -> INT;
        };
    childType = kind.message() ? owner.layout.childType(type, ordinal) : -1;
    expandedChild = expanded || owner.expandChild(type, ordinal);
    omitted = owner.omitted(type, ordinal, expanded);
  }

  @Override
  public int size() {
    return count;
  }

  @Override
  public Object get(int index) {
    Objects.checkIndex(index, count);
    if (omitted) throw SlabMessage.omitted();
    byte[] slab = owner.bytes;
    int at = SlabFormat.listElement(list, width, index);
    return switch (category) {
      case MESSAGE -> owner.row(childType, getInt(slab, at), expandedChild);
      case STRING -> owner.text(getInt(slab, at));
      case BYTES -> owner.blob(getInt(slab, at));
      case INT -> (long) getInt(slab, at);
      case UINT32 -> getInt(slab, at) & 0xffffffffL;
      case LONG -> SlabFormat.getLong(slab, at);
      case UINT64 -> owner.unsigned(at, SlabFormat.getLong(slab, at));
      case FLOAT -> (double) Float.intBitsToFloat(getInt(slab, at));
      case DOUBLE -> Double.longBitsToDouble(SlabFormat.getLong(slab, at));
      default -> getUnsignedByte(slab, at) != 0;
    };
  }
}
