package dev.elide.truffledata.toml;

import dev.elide.truffledata.TargetAbi;
import dev.elide.truffledata.toml.generated.TomlNativeAbi;
import dev.elide.truffledata.toml.generated.TomlNativeConstants;
import dev.elide.truffledata.toml.generated.TomlNativeFFM.LibraryBinding;
import java.lang.foreign.Arena;
import java.lang.foreign.MemorySegment;
import java.lang.foreign.ValueLayout;
import java.nio.charset.StandardCharsets;
import java.nio.file.Path;
import org.jspecify.annotations.Nullable;

/** JVM-only binding. No FFM library or address is resolved in the image builder. */
final class FfmToml {
  private FfmToml() {}

  private static @Nullable LibraryBinding binding;

  private static synchronized LibraryBinding library() {
    if (binding == null) binding = load();
    return binding;
  }

  private static LibraryBinding load() {
    String path = System.getProperty("truffledata.toml.library");
    if (path == null || path.isBlank())
      throw new IllegalStateException("Set truffledata.toml.library to the TOML shared library");
    String expected = TomlNativeAbi.fingerprint(TargetAbi.HOST.charUnsigned());
    var lifetime = Arena.ofShared();
    try {
      var library = new LibraryBinding(Path.of(path).toAbsolutePath(), lifetime);
      var fingerprint = library.fingerprint();
      if (fingerprint.address() == 0) throw new IllegalStateException("Missing TOML fingerprint");
      byte[] actual = fingerprint.reinterpret(expected.length()).toArray(ValueLayout.JAVA_BYTE);
      if (!expected.equals(new String(actual, StandardCharsets.US_ASCII)))
        throw new IllegalStateException("Myna/TOML ABI fingerprint mismatch");
      // Publish the JVM-lifetime binding only when both operations resolved.
      library.parse_address();
      library.release_address();
      return library;
    } catch (RuntimeException | Error e) {
      lifetime.close();
      throw e;
    } catch (Throwable e) {
      lifetime.close();
      throw new IllegalStateException(e);
    }
  }

  static TomlDocument parse(byte[] input) {
    var library = library();
    try (var arena = Arena.ofConfined()) {
      var output = arena.allocate(ValueLayout.JAVA_LONG);
      // Use the generated borrow overload, including its non-null empty input.
      int size = library.parse(arena.allocateFrom(ValueLayout.JAVA_BYTE, input), output);
      if (size <= 0) throw new IllegalStateException("TOML native parser failed");
      var result = MemorySegment.ofAddress(output.get(ValueLayout.JAVA_LONG, 0));
      if (result.address() == 0) throw new IllegalStateException("Null TOML packet");
      try {
        if (size > TomlNativeConstants.MAX_OUTPUT)
          throw new IllegalStateException("Invalid TOML packet");
        return TomlDocument.decode(input, result.reinterpret(size, arena, null).asByteBuffer());
      } finally {
        library.release(result, size);
      }
    } catch (RuntimeException | Error e) {
      throw e;
    } catch (Throwable e) {
      throw new IllegalStateException(e);
    }
  }
}
