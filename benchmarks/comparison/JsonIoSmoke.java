package dev.elide.truffledata.comparison;

import dev.elide.truffledata.json.JsonJvm;
import dev.elide.truffledata.json.JsonLimits;
import java.nio.file.Path;

/** Exercises the same differential checks on JVM CI without linking FFM into the SVM image. */
public final class JsonIoSmoke {
  public static void main(String[] args) {
    var library = Path.of(System.getenv("TEST_SRCDIR"), System.getenv("TEST_WORKSPACE"),
        "json/native/json_shared.so");
    try (var session = JsonJvm.openSession(library, JsonLimits.DEFAULT)) {
      JsonIoComparison.smoke(session);
    }
  }
}
