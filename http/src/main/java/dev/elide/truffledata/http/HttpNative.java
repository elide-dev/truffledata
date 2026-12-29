package dev.elide.truffledata.http;

import java.lang.foreign.MemorySegment;
import java.util.List;
import org.graalvm.nativeimage.c.CContext;
import org.graalvm.nativeimage.c.function.CFunction;

/** Native Image only. The v1 index takes two addresses and three 32-bit integers. */
@CContext(HttpNative.Libraries.class)
final class HttpNative {
  private HttpNative() {}

  public static final class Libraries implements CContext.Directives {
    @Override
    public List<String> getLibraries() {
      // Bazel cc_deps supplies a renamed archive and its own linker option.
      return Boolean.getBoolean("truffledata.http.prelinked")
          ? List.of()
          : List.of("truffledata_http");
    }
  }

  @CFunction("td_http_abi_version")
  static native int abiVersion();

  @CFunction("td_http_index_v1")
  private static native int index(long input, int length, int mode, long output, int capacity);

  // Both segments belong to the caller's confined scratch arena, closed after the call.
  static int parse(MemorySegment input, int length, int mode, MemorySegment output, int capacity) {
    return index(input.address(), length, mode, output.address(), capacity);
  }
}
