package dev.elide.truffledata.rkyv;

import dev.elide.truffledata.TargetAbi;
import dev.elide.truffledata.rkyv.generated.RkyvNativeAbi;
import dev.elide.truffledata.rkyv.generated.RkyvNativeFFM;
import java.lang.foreign.Arena;
import java.lang.foreign.MemorySegment;
import java.lang.foreign.ValueLayout;
import java.nio.charset.StandardCharsets;
import java.nio.file.Path;

/** JVM backend. The supplied arena owns the library binding and can be closed after projection. */
public final class FfmRkyv {
  private final RkyvNativeFFM.LibraryBinding library;

  public FfmRkyv(Path path, Arena arena) {
    library = new RkyvNativeFFM.LibraryBinding(path.toAbsolutePath(), arena);
    String expected = RkyvNativeAbi.fingerprint(TargetAbi.HOST.charUnsigned());
    try {
      byte[] actual =
          library
              .fingerprint()
              .reinterpret(expected.length(), arena, null)
              .toArray(ValueLayout.JAVA_BYTE);
      if (!expected.equals(new String(actual, StandardCharsets.US_ASCII)))
        throw new IllegalStateException("Myna/rkyv ABI fingerprint mismatch");
    } catch (RuntimeException | Error failure) {
      throw failure;
    } catch (Throwable failure) {
      throw new IllegalStateException(failure);
    }
  }

  /** Keep the native archive immutable for the call and throughout the view's lifetime. */
  public RkyvVector borrow(RkyvPlan plan, MemorySegment archive) {
    try {
      return plan.view(
          archive, library.project(archive, plan.kind, plan.rootSize, plan.rootAlign, plan.offset));
    } catch (RuntimeException | Error failure) {
      throw failure;
    } catch (Throwable failure) {
      throw new IllegalStateException(failure);
    }
  }
}
