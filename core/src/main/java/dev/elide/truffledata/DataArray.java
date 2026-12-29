package dev.elide.truffledata;

/** Immutable sequence of already normalized values. */
public final class DataArray implements OwnedArray {
  private final Object values;

  public DataArray(Object[] values) {
    this.values = values.clone();
    for (Object v : (Object[]) this.values) Values.requireInterop(v);
  }

  /** Store one normalized element without an intermediate collection. */
  public static DataArray of(Object first) {
    Values.requireInterop(first);
    return new DataArray((Object) new Object[] {first});
  }

  /** Store two normalized elements without an intermediate collection. */
  public static DataArray of(Object first, Object second) {
    Values.requireInterop(first);
    Values.requireInterop(second);
    return new DataArray((Object) new Object[] {first, second});
  }

  /** Copy normalized collection elements into owned storage without an intermediate array. */
  public static DataArray copyOf(java.util.Collection<?> source) {
    // Collection.toArray guarantees a fresh array owned by its caller.
    Object[] owned = source.toArray();
    for (Object value : owned) Values.requireInterop(value);
    return new DataArray((Object) owned);
  }

  private DataArray(Object owned) {
    values = owned;
  }

  /** Snapshot mutable bytes once; guest elements are unsigned INT64 values. */
  public static DataArray copyOfBytes(byte[] bytes) {
    return new DataArray(bytes.clone());
  }

  /** Snapshot a byte region once, without temporary buffer wrappers. */
  public static DataArray copyOfBytes(byte[] bytes, int offset, int length) {
    java.util.Objects.checkFromIndexSize(offset, length, bytes.length);
    byte[] owned = new byte[length];
    System.arraycopy(bytes, offset, owned, 0, length);
    return new DataArray(owned);
  }

  /** Copies remaining bytes without changing the caller's position or retaining mutable storage. */
  public static DataArray copyOfBytes(java.nio.ByteBuffer bytes) {
    byte[] owned = new byte[bytes.remaining()];
    bytes.duplicate().get(owned);
    return new DataArray(owned);
  }

  /** Copy primitive bytes directly into caller-owned output, without element boxing. */
  @Override
  public void copyBytesTo(byte[] target, int offset) {
    if (!(values instanceof byte[] bytes)) throw new ContractViolation("Expected byte storage");
    java.util.Objects.checkFromIndexSize(offset, bytes.length, target.length);
    System.arraycopy(bytes, 0, target, offset, bytes.length);
  }

  /** Append primitive bytes to the caller's buffer without retaining it or boxing elements. */
  public void copyBytesTo(java.nio.ByteBuffer target) {
    if (!(values instanceof byte[] bytes)) throw new ContractViolation("Expected byte storage");
    target.put(bytes);
  }

  @Override
  public boolean isBytes() {
    return values instanceof byte[];
  }

  @Override
  public int size() {
    // Keep the non-null guard outside the storage-kind branches so guest
    // compilation cannot speculate on a null-only cast in a repeated read.
    Object storage = java.util.Objects.requireNonNull(values);
    return storage instanceof Object[] items ? items.length : ((byte[]) storage).length;
  }

  @Override
  public Object get(int index) {
    Object storage = java.util.Objects.requireNonNull(values);
    return storage instanceof Object[] items
        ? items[index]
        : (long) Byte.toUnsignedInt(((byte[]) storage)[index]);
  }
}
