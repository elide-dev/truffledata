package dev.elide.truffledata.bench.plans;

import dev.elide.truffledata.bebop.BebopException;
import dev.elide.truffledata.yaml.YamlLimits;
import dev.elide.truffledata.yaml.YamlOptions;
import dev.elide.truffledata.yaml.YamlSession;
import java.nio.charset.StandardCharsets;

public final class StaticContractsTest {
  public static void main(String[] args) {
    var defaults = YamlLimits.DEFAULT;
    var options =
        YamlOptions.DEFAULT.withLimits(
            new YamlLimits(
                6,
                defaults.maxIndexBytes(),
                defaults.maxNodes(),
                defaults.maxTextBytes(),
                defaults.maxDepth(),
                defaults.maxAliases(),
                defaults.maxAliasExpansion()));
    try (var session = YamlSession.open(options);
        var plan = YamlRecord.PLAN.bind(session)) {
      session.close();
      try (var ignored = YamlRecord.PLAN.bind(session)) {
        throw new AssertionError("Bound a closed session");
      } catch (IllegalStateException expected) {
      }
      try (var ignored = plan.decode("id: 123".getBytes(StandardCharsets.UTF_8))) {
        throw new AssertionError("Lost the session input budget");
      } catch (IllegalArgumentException expected) {
      }
      try (var row = plan.decode("id: 42".getBytes(StandardCharsets.UTF_8))) {
        plan.close();
        if (row.longValue(0) != 42) throw new AssertionError("Invalidated an owned result");
      }
    }

    try (var batch = CsvRecord.PLAN.parse("42\r\n".getBytes(StandardCharsets.UTF_8))) {
      if (batch.schema() != CsvContract.SCHEMA || batch.row(0).getLong(0) != 42)
        throw new AssertionError("Lost the positional CSV contract");
    }
    try (var ignored = CsvRecord.PLAN.parse("abc\r\n".getBytes(StandardCharsets.UTF_8))) {
      throw new AssertionError("Accepted text for an integer");
    } catch (IllegalArgumentException expected) {
    }

    if (BebopRecord.PLAN.schema() != BebopContract.SCHEMA
        || BebopRecord.PLAN.profile() != BebopContract.PROFILE
        || BebopRecord.PLAN.limits() != BebopContract.LIMITS)
      throw new AssertionError("Bebop contract");
    try {
      BebopRecord.PLAN.open(new byte[7]);
      throw new AssertionError("Accepted a truncated int64");
    } catch (BebopException expected) {
      if (expected.kind() != BebopException.Kind.MALFORMED) throw expected;
    }
  }
}
