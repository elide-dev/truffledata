package dev.elide.truffledata.rkyv;

import dev.elide.truffledata.rkyv.generated.RkyvNative;
import dev.elide.truffledata.rkyv.generated.RkyvNativeAbi;
import dev.elide.truffledata.rkyv.generated.RkyvNativeConstants;
import dev.elide.truffledata.rkyv.generated.RkyvNativeTruffle;
import java.io.IOException;
import java.lang.foreign.Arena;
import java.nio.channels.FileChannel;
import java.nio.charset.StandardCharsets;
import java.util.Objects;
import org.graalvm.nativeimage.PinnedObject;
import org.graalvm.nativeimage.Platform;
import org.graalvm.nativeimage.c.type.CTypeConversion;

/** Statically linked Myna route. Construct at image run time and reuse across threads. */
public final class SvmRkyv {
  public SvmRkyv() {
    String expected = RkyvNativeAbi.fingerprint(Platform.includedIn(Platform.LINUX_AARCH64.class));
    byte[] actual = new byte[expected.length()];
    CTypeConversion.asByteBuffer(RkyvNative.fingerprint(), actual.length).get(actual);
    if (!expected.equals(new String(actual, StandardCharsets.US_ASCII)))
      throw new IllegalStateException("Myna/rkyv ABI fingerprint mismatch");
  }

  /**
   * Maps an aligned archive read-only. The file must remain immutable and untruncated while
   * borrowed. The opening thread owns the mapping and closes it after the last read.
   */
  public MappedArchive map(RkyvPlan plan, FileChannel file, long offset, int length)
      throws IOException {
    if (offset < 0 || length <= 0 || offset > file.size() - length)
      throw new IllegalArgumentException("Archive range outside file");
    var owner = Arena.ofConfined();
    try {
      var archive = file.map(FileChannel.MapMode.READ_ONLY, offset, length, owner);
      long span = project(plan, archive.address(), length);
      return new MappedArchive(owner, plan.view(archive, span));
    } catch (IOException | RuntimeException | Error failure) {
      owner.close();
      throw failure;
    }
  }

  public static final class MappedArchive implements AutoCloseable {
    private final Arena owner;
    private final RkyvVector view;

    private MappedArchive(Arena owner, RkyvVector view) {
      this.owner = owner;
      this.view = view;
    }

    public RkyvVector view() {
      return view;
    }

    @Override
    public void close() {
      owner.close();
    }
  }

  /** Keep the bytes immutable while borrowed. Only the validation call pins the array. */
  public RkyvVector borrow(RkyvPlan plan, byte[] bytes, int offset, int length) {
    Objects.checkFromIndexSize(offset, length, bytes.length);
    if (length == 0) throw new IllegalArgumentException("Missing rkyv root");
    long span;
    try (PinnedObject pin = PinnedObject.create(bytes)) {
      span = project(plan, pin.addressOfArrayElement(offset).rawValue(), length);
    }
    return plan.view(bytes, offset, length, span);
  }

  private static long project(RkyvPlan plan, long address, int length) {
    if (length <= RkyvNativeConstants.MAX_LEAF_BYTES)
      return RkyvNativeTruffle.project_small_Cell.invoke(
          address, length, plan.kind, plan.rootSize, plan.rootAlign, plan.offset);
    return RkyvNativeTruffle.project_Cell.invoke(
        address, length, plan.kind, plan.rootSize, plan.rootAlign, plan.offset);
  }
}
