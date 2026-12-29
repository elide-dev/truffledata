package example.jsonplans;

import dev.elide.truffledata.Field;
import dev.elide.truffledata.Schema;
import dev.elide.truffledata.json.JsonDecoder;
import dev.elide.truffledata.json.JsonJvm;
import dev.elide.truffledata.json.JsonLimits;
import dev.elide.truffledata.json.JsonMessage;
import dev.elide.truffledata.json.JsonPlan;
import dev.elide.truffledata.json.JsonStaticPlan;
import dev.elide.truffledata.json.JsonSvm;
import java.lang.foreign.MemorySegment;
import java.nio.charset.StandardCharsets;
import java.nio.file.Path;
import java.util.Map;
import org.graalvm.nativeimage.ImageInfo;

public final class Acceptance {
  private static final JsonStaticPlan KEYS =
      new JsonStaticPlan(
          Schema.of(Field.requiredLong(""), Field.requiredLong("é"), Field.requiredLong("ab"),
              Field.requiredLong("abc"), Field.requiredLong("a\0b")),
          Map.of());
  private static final byte[] EVENT =
      bytes(
          "{\"active\":true,\"owner\":{\"text\":\"sam\"},\"id\":42,\"aliases\":[{\"text\":\"x\"}],\"note\":\"😀x\"}");

  private static byte[] bytes(String value) {
    return value.getBytes(StandardCharsets.UTF_8);
  }

  private static void check(boolean condition) {
    if (!condition) throw new AssertionError();
  }

  // A decoder implementing only the original interface gets the same root and named records.
  private record CompileOnly(JsonDecoder delegate) implements JsonDecoder {
    @Override
    public JsonPlan compile(Schema root, Map<String, Schema> records) {
      return delegate.compile(root, records);
    }

    @Override
    public JsonMessage decode(byte[] input, JsonLimits limits) {
      return delegate.decode(input, limits);
    }

    @Override
    public JsonMessage adopt(MemorySegment data, long length, Runnable release) {
      return delegate.adopt(data, length, release);
    }

    @Override
    public void close() {}
  }

  public static void main(String[] args) throws Exception {
    if (ImageInfo.inImageRuntimeCode()) {
      // A second bind can reuse the first bind's stack. Both plans must own their keys.
      try (var plan = KEYS.bind();
          var other = Event.PLAN.bind();
          var row = plan.decode(bytes("{\"a\\u0000b\":5,\"abc\":4,\"ab\":3,\"é\":2,\"\":1}"))) {
        for (int i = 0; i < 5; i++) check(row.longValue(i) == i + 1);
      }
      var run = new java.util.concurrent.FutureTask<>(() -> {
        try (var plan = Event.PLAN.bind(); var row = plan.decode(EVENT)) {
          return row.longValue(0);
        }
      });
      Thread.startVirtualThread(run);
      check(run.get() == 42L);
    }
    try (var decoder = ImageInfo.inImageCode() ? JsonSvm.open() : JsonJvm.open(Path.of(args[0]));
        var plan = Event.PLAN.bind(decoder)) {
      try (var record = plan.decode(EVENT)) {
        check(record.longValue(0) == 42 && record.record(1).stringValue(0).equals("sam"));
        check(record.array(2).size() == 1 && record.booleanValue(3));
        check(record.stringValue(4).equals("😀x"));
      }
      try (var fallback = Event.PLAN.bind(new CompileOnly(decoder));
          var record = fallback.decode(EVENT)) {
        check(record.longValue(0) == 42 && record.record(1).stringValue(0).equals("sam"));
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
