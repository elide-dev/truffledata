package dev.elide.truffledata.bench;

import com.google.gson.JsonParser;
import dev.elide.truffledata.arrow.Arrow;
import dev.elide.truffledata.arrow.FfmArrow;
import java.lang.foreign.Arena;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.HashMap;

/** Exercise the native fixtures on the JVM and compare every result to the CodSpeed inventory. */
public final class ArrowSimulationSmoke {
  public static void main(String[] args) throws Exception {
    var expected = new HashMap<String, Long>();
    var manifest = JsonParser.parseString(Files.readString(Path.of(args[1]))).getAsJsonArray();
    for (var entry : manifest) {
      var item = entry.getAsJsonObject();
      String name = item.get("name").getAsString();
      if (name.startsWith("arrow-") && expected.put(name, item.get("checksum").getAsLong()) != null)
        throw new AssertionError("Duplicate Arrow case " + name);
    }
    try (var arena = Arena.ofConfined()) {
      var codec = new Arrow(new FfmArrow(Path.of(args[0]), arena));
      for (var fixture : ArrowWorkload.FIXTURES) {
        new ArrowWorkload(codec, fixture)
            .run(
                null,
                test -> {
                  if (!Long.valueOf(test.expected()).equals(expected.remove(test.name())))
                    throw new AssertionError("Arrow manifest mismatch " + test.name());
                  test.check();
                  test.check();
                });
      }
    }
    if (!expected.isEmpty()) throw new AssertionError("Missing Arrow workloads " + expected);
  }
}
