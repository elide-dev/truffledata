package dev.elide.truffledata.buffa;

import com.oracle.truffle.api.CompilerDirectives.TruffleBoundary;
import dev.elide.truffledata.*;
import dev.elide.truffledata.buffa.generated.Buffa;
import dev.elide.truffledata.buffa.generated.BuffaConstants;
import dev.elide.truffledata.buffa.generated.BuffaFFM;
import dev.elide.truffledata.protobuf.ProtoPlan;
import dev.elide.truffledata.protobuf.ProtoRow;
import dev.elide.truffledata.protobuf.ProtoWire;
import dev.elide.truffledata.protobuf.SlabLimits;
import dev.elide.truffledata.protobuf.SlabMessage;
import java.math.BigInteger;
import java.nio.*;
import java.nio.file.*;
import java.util.*;
import org.graalvm.nativeimage.*;
import org.jspecify.annotations.Nullable;

/**
 * Optional, explicitly selected native wire parser. Backend selection happens once, before parsing.
 */
public final class BuffaWire implements AutoCloseable {
  public enum Mode {
    JAVA,
    AUTO,
    NATIVE
  }

  public enum Selected {
    JAVA,
    JVM_FFM,
    SVM_STATIC
  }

  interface Backend extends AutoCloseable {
    WireInput allocate(int size);

    Tape decode(WireInput input, Limits limits, int depth, int nativeBytes);

    Tape typed(
        WireInput schema,
        WireInput input,
        int format,
        WireInput payload,
        ProtoPlan plan,
        int nativeBytes);

    long compileLayout(WireInput schema);

    void releaseLayout(long compiled);

    SlabMessage slab(
        long compiled, WireInput input, ProtoPlan plan, SlabLimits limits, int capacity);

    default SlabMessage slab(
        long compiled, byte[] input, ProtoPlan plan, SlabLimits limits, int capacity) {
      try (var nativeInput = allocate(input.length).put(input)) {
        recordSlabInputCopy(input.length);
        return slab(compiled, nativeInput, plan, limits, capacity);
      }
    }

    /** Write into a caller-owned native arena. Negative results request that exact capacity. */
    default int writeSlab(Object compiled, WireInput input, WireInput output, SlabLimits limits) {
      return writeSlab(compiled, input, output, limits, BuffaConstants.DecodeFlags.OWNING, null);
    }

    default int writeSlab(
        Object compiled,
        WireInput input,
        WireInput output,
        SlabLimits limits,
        int flags,
        @Nullable WireInput projection) {
      return writeSlab(compiled, input, output, limits, flags, projection, null);
    }

    /** On success copy the producer's logical totals before releasing its result slot. */
    int writeSlab(
        Object compiled,
        WireInput input,
        WireInput output,
        SlabLimits limits,
        int flags,
        @Nullable WireInput projection,
        SlabSession.@Nullable Totals totals);

    default Object prepareSlab(long compiled) {
      return Long.valueOf(compiled);
    }

    void recordSlabInputCopy(int bytes);

    long copiedSlabInputBytes();

    @Override
    void close();
  }

  interface NativeFactory {
    Backend create();
  }

  static final Schema SCHEMA =
      Schema.of(
          Field.requiredLong("number"),
          Field.requiredLong("wireType"),
          new Field("value", Field.Kind.ANY, false, false));
  private final Thread owner = Thread.currentThread();
  final @Nullable Backend backend;
  private final Selected selected;
  private boolean open = true;

  private BuffaWire(@Nullable Backend backend, Selected selected) {
    this.backend = backend;
    this.selected = selected;
  }

  /**
   * JVM native loading requires an explicit library path. SVM native support is a build-time
   * Feature.
   */
  @TruffleBoundary
  public static BuffaWire open(Mode mode, @Nullable Path library) {
    Objects.requireNonNull(mode);
    if (mode == Mode.JAVA
        || (mode == Mode.AUTO
            && !ImageInfo.inImageCode()
            && !Boolean.getBoolean("truffledata.buffa.jvmNative")))
      return new BuffaWire(null, Selected.JAVA);
    if (ImageInfo.inImageCode()) {
      if (ImageSingletons.contains(NativeFactory.class))
        return new BuffaWire(
            ImageSingletons.lookup(NativeFactory.class).create(), Selected.SVM_STATIC);
    } else if (library != null && Files.isRegularFile(library)) {
      try {
        return new BuffaWire(
            CellsRoute.ENABLED ? CellsRoute.jvm(library) : new FfmBackend(library),
            Selected.JVM_FFM);
      } catch (UnsatisfiedLinkError
          | IllegalCallerException
          | UnsupportedOperationException
          | IllegalArgumentException unavailable) {
        if (mode == Mode.NATIVE) throw unavailable;
      }
    }
    if (mode == Mode.NATIVE)
      throw new UnsupportedOperationException(
          "Buffa backend unavailable; enable the SVM Feature or supply a JVM library");
    return new BuffaWire(null, Selected.JAVA);
  }

  /** Cumulative heap input bytes copied by native slab decoding on this decoder. */
  public long copiedSlabInputBytes() {
    check();
    return backend == null ? 0 : backend.copiedSlabInputBytes();
  }

  public Selected selected() {
    check();
    return selected;
  }

  @TruffleBoundary
  public WireInput allocate(int bytes) {
    check();
    if (bytes < 0) throw new IllegalArgumentException("Negative buffer size");
    return backend == null
        ? new WireInput(ByteBuffer.allocate(bytes), () -> {}, null)
        : backend.allocate(bytes);
  }

  /**
   * Budgets are enforced before expansion. Parse/contract failures are never retried through Java.
   */
  @TruffleBoundary
  public WireMessage decode(
      WireInput input, Limits limits, int maxDepth, int maxWireBytes, int maxNativeBytes) {
    check();
    Objects.requireNonNull(limits);
    if (maxDepth < 1
        || maxDepth > BuffaConstants.MAX_DEPTH
        || maxWireBytes < 0
        || maxNativeBytes < 0
        || input.size() > maxWireBytes) throw new ContractViolation("Invalid wire budgets");
    WireInput.Lease lease = input.retain();
    WireMessage message = null;
    try {
      if (backend == null) {
        byte[] copy = new byte[input.size()];
        lease.bytes.duplicate().get(copy);
        var fields = ProtoWire.decode(copy, limits, maxDepth, maxWireBytes);
        message = new WireMessage(lease, 0, limits);
        message.fields(fields);
        return message;
      }
      try (Tape tape = backend.decode(input, limits, maxDepth, maxNativeBytes)) {
        message = new WireMessage(lease, tape.allocated, limits);
        message.fields(materialize(message, tape, 0, tape.count(), limits));
        return message;
      }
    } catch (RuntimeException | Error failure) {
      if (message == null) lease.release();
      else message.close();
      throw failure;
    }
  }

  /**
   * Typed, descriptor-free Java decoding over the input region, including native allocations. No
   * intermediate wire copy or native validation pass. The returned row owns its payloads; input
   * leases are released before returning. Backend selection applies to wire decoding only.
   */
  @TruffleBoundary
  public ProtoRow decodeTyped(WireInput input, ProtoPlan plan) {
    check();
    Objects.requireNonNull(plan);
    WireInput.Lease lease = input.retain();
    try {
      return plan.decode(lease.bytes);
    } finally {
      lease.release();
    }
  }

  /** Compile a reusable native schema program; close it when ingestion is finished. */
  @TruffleBoundary
  public BuffaPlan compile(ProtoPlan plan, int maxSchemaBytes) {
    check();
    return new BuffaPlan(this, plan, maxSchemaBytes, List.of());
  }

  /** Compile with an explicit allowlist of Any payload contracts. */
  @TruffleBoundary
  public BuffaPlan compile(ProtoPlan plan, int maxSchemaBytes, List<ProtoPlan> anyTypes) {
    check();
    return new BuffaPlan(this, plan, maxSchemaBytes, anyTypes);
  }

  private static DataArray materialize(
      WireMessage message, Tape tape, int start, int end, Limits limits) {
    var buffer = tape.bytes();
    List<Object> rows = new ArrayList<>();
    for (int index = start; index < end; ) {
      int offset = index * Buffa.Field.SIZE;
      int number = buffer.getInt(offset + (int) BuffaFFM.Field_number_OFFSET),
          wire = buffer.getInt(offset + (int) BuffaFFM.Field_wire_OFFSET);
      long value = buffer.getLong(offset + (int) BuffaFFM.Field_value_OFFSET);
      int length = buffer.getInt(offset + (int) BuffaFFM.Field_length_OFFSET);
      int next = buffer.getInt(offset + (int) BuffaFFM.Field_end_OFFSET);
      if (next <= index || next > end || length < 0)
        throw new IllegalStateException("Invalid native field index");
      Object decoded =
          switch (wire) {
            case BuffaConstants.WireType.VARINT, BuffaConstants.WireType.FIXED64 ->
                value >= 0
                    ? value
                    : Values.normalize(BigInteger.valueOf(value & Long.MAX_VALUE).setBit(63));
            case BuffaConstants.WireType.FIXED32 -> value;
            case BuffaConstants.WireType.LENGTH_DELIMITED ->
                new BorrowedBytes(message, Math.toIntExact(value), length);
            case BuffaConstants.WireType.START_GROUP ->
                materialize(message, tape, index + 1, next, limits);
            default -> throw new IllegalStateException("Invalid native wire type");
          };
      limits.check(1, 3);
      rows.add(new WireField(message, number, wire, decoded));
      index = next;
    }
    return new DataArray(rows.toArray());
  }

  void check() {
    if (Thread.currentThread() != owner || !open)
      throw new IllegalStateException("Decoder closed or accessed from another thread");
  }

  @Override
  @TruffleBoundary
  public void close() {
    if (Thread.currentThread() != owner) throw new IllegalStateException("Wrong decoder thread");
    if (open) {
      open = false;
      if (backend != null) backend.close();
    }
  }

  static void status(int code) {
    if (code == BuffaConstants.Status.MALFORMED)
      throw new ContractViolation("Malformed protobuf input");
    if (code == BuffaConstants.Status.BUDGET)
      throw new ContractViolation("Buffa structural or native allocation budget exceeded");
    if (code != BuffaConstants.Status.OK)
      throw new IllegalStateException("Buffa decoder failure: " + code);
  }

  /** Decoder-owned typed-index scratch, consumed synchronously before its next use. */
  static final class Tape implements AutoCloseable {
    private static final ByteBuffer EMPTY = ByteBuffer.allocate(0).order(ByteOrder.nativeOrder());
    private @Nullable ByteBuffer bytes;
    final long nativeAddress;
    private final int count;
    final long allocated;
    private @Nullable Runnable release;

    Tape(ByteBuffer bytes, long count, long capacity, Runnable release) {
      this(bytes, count, capacity, release, 0);
    }

    Tape(
        @Nullable ByteBuffer bytes,
        long count,
        long capacity,
        Runnable release,
        long nativeAddress) {
      this.nativeAddress = nativeAddress;
      this.bytes = bytes == null ? null : bytes.order(ByteOrder.nativeOrder());
      this.count = Math.toIntExact(count);
      allocated = Math.multiplyExact(capacity, Buffa.Field.SIZE);
      if (count < 0 || capacity < count) throw new IllegalArgumentException("Invalid index extent");
      this.release = release;
    }

    ByteBuffer bytes() {
      var result = bytes;
      return result == null ? materializeBuffer() : result;
    }

    @TruffleBoundary
    private ByteBuffer materializeBuffer() {
      if (release == null) throw new IllegalStateException("Native index closed");
      if (count == 0) return bytes = EMPTY;
      if (!ImageInfo.inImageCode() || nativeAddress == 0)
        throw new IllegalStateException("Native index has no buffer or address");
      return bytes = SvmBackend.indexBuffer(nativeAddress, count).order(ByteOrder.nativeOrder());
    }

    int count() {
      return count;
    }

    @Override
    public void close() {
      var action = release;
      release = null;
      if (action != null) action.run();
    }
  }
}
