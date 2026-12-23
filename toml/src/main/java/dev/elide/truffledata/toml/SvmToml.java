package dev.elide.truffledata.toml;

import dev.elide.truffledata.toml.generated.TomlNative;
import dev.elide.truffledata.toml.generated.TomlNativeAbi;
import dev.elide.truffledata.toml.generated.TomlNativeConstants;
import java.nio.charset.StandardCharsets;
import org.graalvm.nativeimage.PinnedObject;
import org.graalvm.nativeimage.Platform;
import org.graalvm.nativeimage.StackValue;
import org.graalvm.nativeimage.c.type.CCharPointer;
import org.graalvm.nativeimage.c.type.CLongPointer;
import org.graalvm.nativeimage.c.type.CTypeConversion;
import org.graalvm.word.WordFactory;

/** Static linkage. Only the downcall borrows the pinned UTF-8 input. */
final class SvmToml {
  private SvmToml() {}

  static TomlDocument parse(byte[] input) {
    String expected = TomlNativeAbi.fingerprint(Platform.includedIn(Platform.LINUX_AARCH64.class));
    byte[] actual = new byte[expected.length()];
    var fingerprint = TomlNative.fingerprint();
    if (fingerprint.isNull()) throw new IllegalStateException("Missing TOML fingerprint");
    CTypeConversion.asByteBuffer(fingerprint, actual.length).get(actual);
    if (!expected.equals(new String(actual, StandardCharsets.US_ASCII)))
      throw new IllegalStateException("Myna/TOML ABI fingerprint mismatch");

    CLongPointer output = StackValue.get(CLongPointer.class);
    output.write(0);
    int size;
    try (PinnedObject pin = PinnedObject.create(input.length == 0 ? new byte[1] : input)) {
      size = TomlNative.parse(pin.addressOfArrayElement(0), input.length, output);
    }
    if (size <= 0) throw new IllegalStateException("TOML native parser failed");
    CCharPointer result = WordFactory.pointer(output.read());
    if (result.isNull()) throw new IllegalStateException("Null TOML packet");
    try {
      if (size > TomlNativeConstants.MAX_OUTPUT)
        throw new IllegalStateException("Invalid TOML packet");
      return TomlDocument.decode(input, CTypeConversion.asByteBuffer(result, size));
    } finally {
      TomlNative.release(result, size);
    }
  }
}
