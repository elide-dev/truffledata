package dev.elide.truffledata.toml;

import com.oracle.truffle.api.CompilerDirectives.TruffleBoundary;
import dev.elide.truffledata.toml.generated.TomlNativeConstants;
import java.nio.charset.StandardCharsets;
import java.util.Map;
import org.graalvm.nativeimage.ImageInfo;

/** TOML 1.1 reader and data writer. Native Image links the parser statically. */
public final class Toml {
  private Toml() {}

  static final int MAX_DEPTH = TomlNativeConstants.MAX_DEPTH;
  static final int MAX_TOKENS = TomlNativeConstants.MAX_TOKENS;

  /** On the JVM set truffledata.toml.library to the shared library before first use. */
  @TruffleBoundary
  public static TomlDocument parse(String text) {
    checkSize(text.length());
    requireUnicode(text);
    byte[] input = text.getBytes(StandardCharsets.UTF_8);
    checkSize(input.length);
    return decode(input);
  }

  /** Parses strict UTF-8. The returned document never aliases the supplied bytes. */
  @TruffleBoundary
  public static TomlDocument parse(byte[] utf8) {
    checkSize(utf8.length);
    return decode(utf8.clone());
  }

  private static TomlDocument decode(byte[] bytes) {
    return ImageInfo.inImageRuntimeCode() ? SvmToml.parse(bytes) : FfmToml.parse(bytes);
  }

  static void checkSize(int length) {
    if (length > TomlNativeConstants.MAX_INPUT)
      throw new IllegalArgumentException("TOML input exceeds 16 MiB");
  }

  static void requireUnicode(String text) {
    for (int i = 0; i < text.length(); i++) {
      char c = text.charAt(i);
      if (Character.isSurrogate(c)) {
        if (!Character.isHighSurrogate(c)
            || ++i == text.length()
            || !Character.isLowSurrogate(text.charAt(i)))
          throw new IllegalArgumentException("Unpaired UTF-16 surrogate in TOML text");
      }
    }
  }

  /**
   * Writes a data document in iteration order. Accepts string keys, strings, booleans, signed
   * integral primitives, floats, doubles, Java time values, lists and nested maps. Null is not a
   * TOML value.
   */
  @TruffleBoundary
  public static String write(Map<String, ?> values) {
    return TomlWriter.write(values);
  }
}
