package dev.elide.truffledata.comparison;

import dev.elide.truffledata.json.JsonPlan;
import dev.elide.truffledata.json.JsonPlanArenaProbe;
import dev.elide.truffledata.tape.TypedRecord;
import org.jspecify.annotations.NullMarked;

/** Narrow bind/decode/read comparison. Uses typed getters instead of the README interop reader. */
@NullMarked
public final class JsonArenaComparison {
  private JsonArenaComparison() {}

  private static JsonPlan open(String engine) {
    return switch (engine) {
      case "static" -> MixedJsonPlan.PLAN.bind();
      case "arena" -> JsonPlanArenaProbe.open(false);
      case "template" -> JsonPlanArenaProbe.openTemplate();
      case "pointer" -> JsonPlanArenaProbe.open(true);
      default -> throw new IllegalArgumentException(engine);
    };
  }

  private static long read(TypedRecord row) {
    var dims = row.record(5);
    return row.longValue(0) + (long) row.doubleValue(2) + (row.booleanValue(3) ? 1 : 0)
        + dims.longValue(0) + (long) dims.doubleValue(1)
        + row.arraySize(4) + row.arraySize(6)
        + (row.isString(7) ? 1 : 0) + (row.isNull(8) ? 1 : 0);
  }

  public static void checkMixed() {
    for (String engine : new String[] {"static", "arena", "pointer", "template"}) {
      for (int i = 0; i < 2; i++) {
        TypedRecord row;
        try (var plan = open(engine)) {
          row = plan.decode(JsonFixture.document(i));
        }
        // Neither the snapshot pin nor the native plan is still live.
        try (row) {
          if (read(row) != JsonFixture.checksum(i)) throw new AssertionError(engine);
        }
      }
    }
    System.out.println("native JSON passed in both key orders after plan release");
  }

  public static void main(String[] args) throws Exception {
    if (args.length == 0) {
      JsonPlanArenaProbe.main(args);
      return;
    }
    String engine = args[0];
    int batches = Integer.parseInt(args[1]);
    byte[] input = JsonFixture.document(0);
    long expected = JsonFixture.checksum(0);
    if (engine.equals("reuse")) {
      try (var plan = MixedJsonPlan.PLAN.bind()) {
        FixedWork.measure("json-arena-reuse", engine, batches, 1, expected, count -> {
          long total = 0;
          for (int i = 0; i < count; i++) {
            try (var row = plan.decode(input)) {
              total += read(row);
            }
          }
          if (total != expected * count) throw new AssertionError(engine);
        });
      }
      return;
    }
    FixedWork.measure("json-arena-open", engine, batches, 1, expected, count -> {
      long total = 0;
      for (int i = 0; i < count; i++) {
        try (var plan = open(engine); var row = plan.decode(input)) {
          total += read(row);
        }
      }
      if (total != expected * count) throw new AssertionError(engine);
    });
  }
}
