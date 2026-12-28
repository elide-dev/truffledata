package dev.elide.truffledata.arrow.tests;

import dev.elide.truffledata.arrow.Arrow;
import dev.elide.truffledata.arrow.FfmArrow;
import java.lang.foreign.Arena;
import java.nio.file.Path;
import org.junit.jupiter.api.Test;

final class JvmCompiled {
  @Test
  void typedAndGuestReads() {
    try (var arena = Arena.ofConfined()) {
      var path = Path.of(System.getProperty("arrow.library"));
      Acceptance.run(new Arrow(new FfmArrow(path, arena)), false);
    }
  }
}
