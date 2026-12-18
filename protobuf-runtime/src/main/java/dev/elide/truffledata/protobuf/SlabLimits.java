package dev.elide.truffledata.protobuf;

/** Limits checked before slab allocation and before entering a nested record. */
public record SlabLimits(int maxDepth, int maxSlabBytes, int criticalBytes) {
  /** Maximum pinned/critical call size; larger inputs and output slabs use native scratch. */
  public static final int CRITICAL_BYTES = 65536;

  public SlabLimits(int maxDepth, int maxSlabBytes) {
    this(maxDepth, maxSlabBytes, CRITICAL_BYTES);
  }

  public SlabLimits {
    if (maxDepth < 0
        || maxDepth > 128
        || maxSlabBytes < 0
        || maxSlabBytes > Integer.MAX_VALUE - 8
        || criticalBytes < 0
        || criticalBytes > CRITICAL_BYTES)
      throw new IllegalArgumentException("Invalid slab limits");
  }

  /**
   * The default owning-slab budget for an input of {@code inputBytes} bytes. The linear term is
   * bounded by the schema's largest record rather than a fixed multiplier: a repeated submessage
   * that is empty on the wire (two or three bytes for a tag and a zero length) still allocates a
   * full child record, and a map entry lacking its message value allocates both the entry record
   * and a default value record. Each record is at most {@link Layout#recordBytes(int)} bytes, so
   * the worst case is two records plus a list element for every two wire bytes (an empty map
   * entry or submessage at a field number below 16). The fixed 16× term is retained as a floor
   * for schemas whose records are no wider than a handful of scalars, and the 4 KiB headroom
   * covers the header, root record, list headers and the unknown table.
   */
  public static SlabLimits forInput(Layout layout, int inputBytes) {
    if (inputBytes < 0) throw new IllegalArgumentException("Negative input size");
    long maxRecordBytes = 0;
    for (int type = 0; type < layout.types(); type++)
      maxRecordBytes = Math.max(maxRecordBytes, (long) layout.recordBytes(type));
    long perByte = Math.max(16L, maxRecordBytes + 4);
    return new SlabLimits(
        layout.plan(0).maxDepth() - 1,
        (int) Math.min(Integer.MAX_VALUE - 8L, perByte * inputBytes + 4096));
  }
}
