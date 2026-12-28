package dev.elide.truffledata.arrow;

import dev.elide.truffledata.TargetAbi;
import dev.elide.truffledata.arrow.generated.ArrowNativeAbi;
import dev.elide.truffledata.arrow.generated.ArrowNativeFFM;
import java.lang.foreign.Arena;
import java.lang.foreign.MemorySegment;
import java.lang.foreign.ValueLayout;
import java.nio.charset.StandardCharsets;
import java.nio.file.Path;
import org.jspecify.annotations.Nullable;

/**
 * JVM binding. The caller owns the library arena. Non-leaf downcalls use temporary native buffers.
 * Only the original or defensively copied Java input survives decode.
 */
public final class FfmArrow extends ArrowBackend {
  private final ArrowNativeFFM.LibraryBinding library;

  public FfmArrow(Path path, Arena arena) {
    library = new ArrowNativeFFM.LibraryBinding(path.toAbsolutePath(), arena);
    String expected = ArrowNativeAbi.fingerprint(TargetAbi.HOST.charUnsigned());
    try {
      var fingerprint = library.fingerprint();
      if (fingerprint.address() == 0) throw new IllegalStateException("Missing Arrow fingerprint");
      byte[] actual =
          fingerprint.reinterpret(expected.length(), arena, null).toArray(ValueLayout.JAVA_BYTE);
      if (!expected.equals(new String(actual, StandardCharsets.US_ASCII)))
        throw new IllegalStateException("Myna/Arrow ABI fingerprint mismatch");
    } catch (RuntimeException | Error failure) {
      throw failure;
    } catch (Throwable failure) {
      throw new IllegalStateException(failure);
    }
  }

  @Override
  int decode(byte[] input, byte[] directory) {
    if (input == directory) throw new IllegalArgumentException("Aliased Arrow buffers");
    return invoke(input, directory, null, false);
  }

  @Override
  int encode(byte[] input, byte[] directory, byte[] output, boolean retained) {
    if (input == output || directory == output)
      throw new IllegalArgumentException("Aliased Arrow buffers");
    return invoke(input, directory, output, retained);
  }

  private int invoke(byte[] input, byte[] directory, byte @Nullable [] output, boolean retained) {
    Arrow.checkSize(input.length);
    byte[] destination = output == null ? directory : output;
    Arrow.checkSize(destination.length);
    try (var arena = Arena.ofConfined()) {
      var source = arena.allocateFrom(ValueLayout.JAVA_BYTE, input);
      var result = arena.allocate(destination.length);
      int size =
          checked(
              output == null
                  ? library.decode(source, result)
                  : library.encode(
                      source,
                      arena.allocateFrom(ValueLayout.JAVA_BYTE, directory),
                      result,
                      retained ? 1 : 0));
      if (size <= destination.length)
        MemorySegment.copy(result, ValueLayout.JAVA_BYTE, 0, destination, 0, size);
      return size;
    } catch (RuntimeException | Error failure) {
      throw failure;
    } catch (Throwable failure) {
      throw new IllegalStateException(failure);
    }
  }
}
