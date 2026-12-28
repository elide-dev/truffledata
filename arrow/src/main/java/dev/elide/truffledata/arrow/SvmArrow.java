package dev.elide.truffledata.arrow;

import dev.elide.truffledata.arrow.generated.ArrowNative;
import dev.elide.truffledata.arrow.generated.ArrowNativeAbi;
import dev.elide.truffledata.arrow.generated.ArrowNativeOwnership;
import java.nio.charset.StandardCharsets;
import org.graalvm.nativeimage.Platform;
import org.graalvm.nativeimage.c.type.CTypeConversion;

/** Static Native Image binding. Construct once at run time. */
public final class SvmArrow extends ArrowBackend {
  public SvmArrow() {
    String expected = ArrowNativeAbi.fingerprint(Platform.includedIn(Platform.LINUX_AARCH64.class));
    byte[] actual = new byte[expected.length()];
    var fingerprint = ArrowNative.fingerprint();
    if (fingerprint.isNull()) throw new IllegalStateException("Missing Arrow fingerprint");
    CTypeConversion.asByteBuffer(fingerprint, actual.length).get(actual);
    if (!expected.equals(new String(actual, StandardCharsets.US_ASCII)))
      throw new IllegalStateException("Myna/Arrow ABI fingerprint mismatch");
  }

  @Override
  int decode(byte[] input, byte[] directory) {
    if (input == directory) throw new IllegalArgumentException("Aliased Arrow buffers");
    return checked(ArrowNativeOwnership.decode(input, directory));
  }

  @Override
  int encode(byte[] input, byte[] directory, byte[] output, boolean retained) {
    if (input == output || directory == output)
      throw new IllegalArgumentException("Aliased Arrow buffers");
    return checked(ArrowNativeOwnership.encode(input, directory, output, retained ? 1 : 0));
  }
}
