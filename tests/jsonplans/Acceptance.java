package example.jsonplans;

import dev.elide.truffledata.json.JsonJvm;
import dev.elide.truffledata.json.JsonSvm;
import java.nio.charset.StandardCharsets;
import java.nio.file.Path;
import org.graalvm.nativeimage.ImageInfo;

public final class Acceptance {
  private static final byte[] EVENT =
      bytes(
          "{\"active\":true,\"owner\":{\"text\":\"sam\"},\"id\":42,\"aliases\":[{\"text\":\"x\"}],\"note\":\"😀x\"}");

  private static byte[] bytes(String value) {
    return value.getBytes(StandardCharsets.UTF_8);
  }

  private static void check(boolean condition) {
    if (!condition) throw new AssertionError();
  }

  public static void main(String[] args) {
    try (var decoder = ImageInfo.inImageCode() ? JsonSvm.open() : JsonJvm.open(Path.of(args[0]));
        var plan = Event.PLAN.bind(decoder)) {
      try (var record = plan.decode(EVENT)) {
        check(record.longValue(0) == 42 && record.record(1).stringValue(0).equals("sam"));
        check(record.array(2).size() == 1 && record.booleanValue(3));
        check(record.stringValue(4).equals("😀x"));
      }
      for (String bad :
          new String[] {
            "{}",
            "{\"id\":-1,\"owner\":{\"text\":\"a\"},\"active\":false}",
            "{\"id\":1,\"owner\":{},\"active\":true}",
            "{\"id\":1,\"owner\":{\"text\":\"x\"},\"active\":true,\"extra\":0}",
            "{\"id\":1,\"owner\":{\"text\":\"x\"},\"active\":true,\"note\":\"abc\"}"
          }) {
        try (var ignored = plan.decode(bytes(bad))) {
          throw new AssertionError(bad);
        } catch (IllegalArgumentException expected) {
          // Native typed decoder rejected the input.
        }
      }
      try (var nullable =
          plan.decode(
              bytes("{\"owner\":{\"text\":\"x\"},\"id\":0,\"note\":null,\"active\":false}"))) {
        check(!nullable.isPresent(2) && nullable.isNull(4));
      }
      if (args.length > 0 && args[0].equals("--measure")) PlanProbe.run(decoder, EVENT);
    }
  }
}
