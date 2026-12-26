package dev.elide.truffledata.buffa;

import dev.elide.truffledata.Limits;
import dev.elide.truffledata.buffa.cells.generated.BuffaCellsTruffle;
import dev.elide.truffledata.buffa.generated.Buffa;
import dev.elide.truffledata.buffa.generated.BuffaConstants;
import dev.elide.truffledata.protobuf.ProtoPlan;
import dev.elide.truffledata.protobuf.SlabLimits;
import dev.elide.truffledata.protobuf.SlabMessage;
import org.graalvm.nativeimage.PinnedObject;
import org.jspecify.annotations.NullMarked;
import org.jspecify.annotations.Nullable;

/**
 * The Native Image backend with the Myna Truffle cells route ({@code
 * -Dtruffledata.buffa.cells=true} at image build time, docs/BUFFA.md): every slab producer call
 * ({@code td_buffa_decode_slab}) goes through the generated {@code decodeSlab} cell instead of the
 * hand-written {@code @CFunction} call. Everything else is the static backend's: this wraps an
 * {@link SvmBackend}, shares its result slot and busy state through the backend's own hooks, and
 * keeps its exact control flow — budget checks, the learned-capacity retry, the critical-size
 * scratch fallback, the extent checks, the trim rule and the trusted publication through {@link
 * SlabMessage#produced} — so the slabs are byte-identical and the errors are the same, in the same
 * order. The static backend calls {@code decodeSlab} (never the leaf {@code decodeSlabSmall}) on
 * every entry, and so does this route.
 *
 * <p>Myna 0.30 scopes the read-only array borrow to the static cell call. Output remains pinned
 * until the call returns. Native inputs use the raw overload while their leases are held.
 */
@NullMarked
final class CellsSvmBackend implements BuffaWire.Backend {
  /** Registered by {@link BuffaFeature} when the image is built with the cells flag. */
  static final class Factory implements BuffaWire.NativeFactory {
    @Override
    public BuffaWire.Backend create() {
      return new CellsSvmBackend(new SvmBackend());
    }
  }

  private final SvmBackend backend;

  CellsSvmBackend(SvmBackend backend) {
    this.backend = backend;
  }

  /** {@code td_buffa_decode_slab} through the cell's static entry; arguments in seam order. */
  private static int decodeSlab(
      long compiled,
      long data,
      long length,
      int flags,
      long projection,
      long out,
      long capacity,
      SlabLimits limits,
      Buffa.SlabResult result) {
    return BuffaCellsTruffle.decodeSlab_Cell.invoke(
        compiled,
        data,
        length,
        flags,
        projection,
        out,
        capacity,
        limits.maxDepth(),
        limits.maxSlabBytes(),
        result.rawValue());
  }

  @Override
  public SlabMessage slab(
      long compiled, byte[] input, ProtoPlan plan, SlabLimits limits, int capacity) {
    if (limits.criticalBytes() == 0
        || input.length > limits.criticalBytes()
        || capacity > limits.criticalBytes())
      return BuffaWire.Backend.super.slab(compiled, input, plan, limits, capacity);
    Buffa.SlabResult result = backend.beginSlab();
    boolean scratch = false;
    try {
      for (int attempt = 0; attempt < 2; attempt++) {
        byte[] output = new byte[capacity];
        int status;
        PinnedObject pinnedOutput = PinnedObject.create(output);
        try {
          status =
              BuffaCellsTruffle.decodeSlab_Cell.invoke(
                  compiled,
                  input,
                  0,
                  input.length,
                  BuffaConstants.DecodeFlags.OWNING,
                  0,
                  capacity == 0 ? 0 : pinnedOutput.addressOfArrayElement(0).rawValue(),
                  capacity,
                  limits.maxDepth(),
                  limits.maxSlabBytes(),
                  result.rawValue());
        } finally {
          pinnedOutput.close();
        }
        long bytes = result.bytes();
        if (status == BuffaConstants.Status.NEEDS_CAPACITY
            && attempt == 0
            && bytes > capacity
            && bytes <= limits.maxSlabBytes()) {
          capacity = Math.toIntExact(bytes);
          if (capacity > limits.criticalBytes()) {
            scratch = true;
            break;
          }
          continue;
        }
        BuffaWire.status(status);
        if (bytes < 0 || bytes > capacity)
          throw new IllegalStateException("Invalid native slab extent");
        int extent = Math.toIntExact(bytes);
        if (output.length - extent > Math.max(256, extent))
          output = java.util.Arrays.copyOf(output, extent);
        return SvmBackend.produced(plan, output, extent, limits, result);
      }
    } finally {
      backend.endSlab();
    }
    if (scratch) return BuffaWire.Backend.super.slab(compiled, input, plan, limits, capacity);
    throw new IllegalStateException("Native slab capacity retry failed");
  }

  @Override
  public SlabMessage slab(
      long compiled, WireInput input, ProtoPlan plan, SlabLimits limits, int capacity) {
    if (!(input.lease.attachment instanceof BuffaSvm.Address address))
      throw new IllegalArgumentException("Input is not SVM native memory");
    Buffa.SlabResult result = backend.beginSlab();
    try {
      for (int attempt = 0; attempt < 2; attempt++) {
        byte[] output = new byte[Math.max(1, capacity)];
        int status;
        long bytes;
        PinnedObject pinned = PinnedObject.create(output);
        try {
          status =
              decodeSlab(
                  compiled,
                  address.value(),
                  input.size(),
                  BuffaConstants.DecodeFlags.OWNING,
                  0,
                  pinned.addressOfArrayElement(0).rawValue(),
                  capacity,
                  limits,
                  result);
          bytes = result.bytes();
        } finally {
          pinned.close();
        }
        if (status == BuffaConstants.Status.NEEDS_CAPACITY
            && attempt == 0
            && bytes > capacity
            && bytes <= limits.maxSlabBytes()) {
          capacity = Math.toIntExact(bytes);
          continue;
        }
        BuffaWire.status(status);
        if (bytes < 0 || bytes > capacity)
          throw new IllegalStateException("Invalid native slab extent");
        int extent = Math.toIntExact(bytes);
        if (output.length - extent > Math.max(256, extent))
          output = java.util.Arrays.copyOf(output, extent);
        return SvmBackend.produced(plan, output, extent, limits, result);
      }
      throw new IllegalStateException("Native slab capacity retry failed");
    } finally {
      backend.endSlab();
    }
  }

  @Override
  public int writeSlab(
      Object compiled,
      WireInput input,
      WireInput output,
      SlabLimits limits,
      int flags,
      @Nullable WireInput projection,
      SlabSession.@Nullable Totals totals) {
    if (!(input.lease.attachment instanceof BuffaSvm.Address source)
        || !(output.lease.attachment instanceof BuffaSvm.Address destination))
      throw new IllegalArgumentException("Slab arena is not SVM native memory");
    Buffa.SlabResult result = backend.beginSlab();
    try {
      int status =
          decodeSlab(
              (Long) compiled,
              source.value(),
              input.size(),
              flags,
              projection == null
                  ? 0
                  : ((BuffaSvm.Address)
                          java.util.Objects.requireNonNull(projection.lease.attachment))
                      .value(),
              destination.value(),
              output.size(),
              limits,
              result);
      long bytes = result.bytes();
      if (status == BuffaConstants.Status.NEEDS_CAPACITY
          && bytes > output.size()
          && bytes <= limits.maxSlabBytes())
        return -Math.toIntExact(bytes);
      BuffaWire.status(status);
      if (bytes < 0 || bytes > output.size())
        throw new IllegalStateException("Invalid slab extent");
      if (totals != null) totals.set(result.flags(), result.cells(), result.string_bytes());
      return Math.toIntExact(bytes);
    } finally {
      backend.endSlab();
    }
  }

  // Everything but the slab producer call is the static backend's own.

  @Override
  public WireInput allocate(int size) {
    return backend.allocate(size);
  }

  @Override
  public BuffaWire.Tape decode(WireInput input, Limits limits, int depth, int nativeBytes) {
    return backend.decode(input, limits, depth, nativeBytes);
  }

  @Override
  public BuffaWire.Tape typed(
      WireInput schema,
      WireInput input,
      int format,
      WireInput payload,
      ProtoPlan plan,
      int nativeBytes) {
    return backend.typed(schema, input, format, payload, plan, nativeBytes);
  }

  @Override
  public long compileLayout(WireInput schema) {
    return backend.compileLayout(schema);
  }

  @Override
  public void releaseLayout(long compiled) {
    backend.releaseLayout(compiled);
  }

  @Override
  public Object prepareSlab(long compiled) {
    return backend.prepareSlab(compiled);
  }

  @Override
  public void recordSlabInputCopy(int bytes) {
    backend.recordSlabInputCopy(bytes);
  }

  @Override
  public long copiedSlabInputBytes() {
    return backend.copiedSlabInputBytes();
  }

  @Override
  public void close() {
    backend.close();
  }
}
