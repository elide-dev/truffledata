package dev.elide.truffledata.arrow;

/** A checked ABI binding. Each codec owns its own scratch space. */
public abstract sealed class ArrowBackend permits FfmArrow, SvmArrow {
  ArrowBackend() {}

  abstract int decode(byte[] input, byte[] directory);

  abstract int encode(byte[] input, byte[] directory, byte[] output, boolean retained);

  static int checked(int result) {
    if (result >= 0) return result;
    throw new IllegalArgumentException(
        switch (result) {
          case -1 -> "Malformed Arrow IPC stream or column";
          case -2 -> "Unsupported Arrow IPC feature";
          case -3 -> "Arrow IPC limit exceeded";
          case -4 -> "Arrow directory too small";
          default -> "Unknown Arrow codec status " + result;
        });
  }
}
