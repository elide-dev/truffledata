package dev.elide.truffledata.grpc;

import dev.elide.truffledata.TargetAbi;
import dev.elide.truffledata.grpc.generated.GrpcNative;
import dev.elide.truffledata.grpc.generated.GrpcNativeAbi;
import dev.elide.truffledata.grpc.generated.GrpcNativeFFM;
import dev.elide.truffledata.grpc.generated.GrpcNativeOwnership;
import dev.elide.truffledata.protobuf.ProtoPlan;
import dev.elide.truffledata.protobuf.ProtoRow;
import java.lang.foreign.Arena;
import java.lang.foreign.MemorySegment;
import java.lang.foreign.ValueLayout;
import java.nio.charset.StandardCharsets;
import java.nio.file.Path;
import org.graalvm.nativeimage.Platform;
import org.graalvm.nativeimage.c.type.CTypeConversion;

/** Identity gRPC envelopes for hosts delivering contiguous, leased native windows. */
public abstract class GrpcFrames {
  public static final int HEADER = 5;

  private GrpcFrames() {}

  /** The host must keep the library arena alive until all calls have returned. */
  public static GrpcFrames load(Path path, Arena arena) {
    var library = new GrpcNativeFFM.LibraryBinding(path.toAbsolutePath(), arena);
    String expected = GrpcNativeAbi.fingerprint(TargetAbi.HOST.charUnsigned());
    try {
      var fingerprint = library.fingerprint();
      if (fingerprint.address() == 0) throw new IllegalStateException("Missing gRPC fingerprint");
      verify(
          expected,
          fingerprint.reinterpret(expected.length(), arena, null).toArray(ValueLayout.JAVA_BYTE));
    } catch (Throwable e) {
      throw failure(e);
    }
    return new GrpcFrames() {
      @Override
      long inspect(MemorySegment header, int maximum) {
        try {
          return library.inspect(header, maximum);
        } catch (Throwable e) {
          throw failure(e);
        }
      }

      @Override
      int prefix(MemorySegment header, int size) {
        try {
          return library.prefix(header, size);
        } catch (Throwable e) {
          throw failure(e);
        }
      }
    };
  }

  private static RuntimeException failure(Throwable e) {
    if (e instanceof Error error) throw error;
    if (e instanceof RuntimeException runtime) return runtime;
    return new IllegalStateException(e);
  }

  private static void verify(String expected, byte[] actual) {
    if (!expected.equals(new String(actual, StandardCharsets.US_ASCII)))
      throw new IllegalStateException("Myna/gRPC ABI fingerprint mismatch");
  }

  /** Construct at image run time with the matching static archive linked. */
  public static GrpcFrames linked() {
    String expected = GrpcNativeAbi.fingerprint(Platform.includedIn(Platform.LINUX_AARCH64.class));
    byte[] actual = new byte[expected.length()];
    var fingerprint = GrpcNative.fingerprint();
    if (fingerprint.isNull()) throw new IllegalStateException("Missing gRPC fingerprint");
    CTypeConversion.asByteBuffer(fingerprint, actual.length).get(actual);
    verify(expected, actual);
    return new GrpcFrames() {
      @Override
      long inspect(MemorySegment header, int maximum) {
        return GrpcNativeOwnership.inspect(header.toArray(ValueLayout.JAVA_BYTE), maximum);
      }

      @Override
      int prefix(MemorySegment header, int size) {
        byte[] bytes = new byte[HEADER];
        int result = GrpcNativeOwnership.prefix(bytes, size);
        if (result == 0) header.copyFrom(MemorySegment.ofArray(bytes));
        return result;
      }
    };
  }

  abstract long inspect(MemorySegment header, int maximum);

  abstract int prefix(MemorySegment header, int size);

  /** Inspect a complete prefix before allocating or waiting for a payload. */
  public final int payloadSize(MemorySegment input, int maximum) {
    if (maximum < 0 || !input.isNative() || input.byteSize() < HEADER)
      throw new IllegalArgumentException("Expected a native gRPC prefix and nonnegative limit");
    long result = inspect(input.asSlice(0, HEADER), maximum);
    if (result == -2) throw new UnsupportedOperationException("Compressed gRPC message");
    if (result == -3) throw new IllegalArgumentException("gRPC payload exceeds limit");
    if (result < 0 || result > maximum) throw new IllegalArgumentException("Invalid gRPC prefix");
    return (int) result;
  }

  /** Consume exactly one envelope. The returned row survives release of the input lease. */
  public final ProtoRow decode(ProtoPlan plan, MemorySegment frame) {
    int size = payloadSize(frame, plan.maxWireBytes());
    if (frame.byteSize() != HEADER + (long) size)
      throw new IllegalArgumentException("Wrong frame extent");
    return plan.decode(frame.asSlice(HEADER, size).asByteBuffer());
  }

  /** Commit only on success. Keep the returned range leased through transport completion. */
  public final MemorySegment encode(ProtoPlan plan, ProtoRow row, MemorySegment output) {
    if (!output.isNative() || output.isReadOnly() || output.byteSize() < HEADER)
      throw new IllegalArgumentException("Expected writable native frame storage");
    int written =
        plan.encodeInto(
            row,
            output
                .asSlice(HEADER, Math.min(plan.maxWireBytes(), output.byteSize() - HEADER))
                .asByteBuffer());
    if (prefix(output.asSlice(0, HEADER), written) != 0)
      throw new IllegalStateException("gRPC prefix write failed");
    return output.asSlice(0, HEADER + (long) written);
  }
}
