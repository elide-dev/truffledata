package dev.elide.truffledata.bench;

import static dev.elide.truffledata.bench.SimulationBenchmark.ROWS;

import dev.elide.truffledata.arrow.Arrow;
import dev.elide.truffledata.arrow.ArrowBatch;
import dev.elide.truffledata.arrow.ArrowColumn;
import dev.elide.truffledata.comparison.arrow.ArrowLabels;
import java.util.Arrays;
import java.util.List;
import java.util.function.Consumer;
import org.jspecify.annotations.NullMarked;
import org.jspecify.annotations.Nullable;

/** One checked 256-row IPC stream per iteration. Fixture construction stays outside the hooks. */
@NullMarked
final class ArrowWorkload {
  record Fixture(String name, int inputHash, long scanChecksum) {}

  static final List<Fixture> FIXTURES =
      List.of(
          new Fixture("ascii", 25299083, 4146209239L),
          new Fixture("mixed", -1683237949, 2925621025L),
          new Fixture("long", -280144853, 2622445996L),
          new Fixture("varied", 755285956, 3496010702L));
  private static final long NULL = 0x4e554c4c4e554c4cL;
  private final Arrow codec;
  private final Fixture fixture;
  private final byte[] input;

  ArrowWorkload(Arrow codec, Fixture fixture) {
    this.codec = codec;
    this.fixture = fixture;
    input = stream(codec, fixture.name());
    if (Arrays.hashCode(input) != fixture.inputHash())
      throw new AssertionError("Arrow fixture changed: " + fixture.name());
  }

  // Match the paired Native Image comparison's original distributions plus a varied-text control.
  private static byte[] stream(Arrow codec, String fixture) {
    boolean mixed = fixture.equals("mixed");
    String prefix =
        switch (fixture) {
          case "ascii" -> "alpha";
          case "mixed" -> "café-東京-😀";
          case "long" -> "München-東京-😀".repeat(48);
          case "varied" -> "";
          default -> throw new IllegalArgumentException(fixture);
        };
    long[] ids = new long[ROWS];
    double[] values = new double[ROWS];
    boolean[] flags = new boolean[ROWS];
    @Nullable String[] labels = new @Nullable String[ROWS];
    byte[] valueBits = new byte[ROWS / 8];
    byte[] flagBits = new byte[ROWS / 8];
    for (int i = 0; i < ROWS; i++) {
      ids[i] = (long) (i - ROWS / 2) * 1000000007L;
      values[i] = -0.125 * i;
      flags[i] = i % 3 == 1;
      if (!mixed || i % 4 != 0) valueBits[i / 8] |= (byte) (1 << (i & 7));
      if (!mixed || i % 7 != 0) flagBits[i / 8] |= (byte) (1 << (i & 7));
      if (fixture.equals("varied")) labels[i] = ArrowLabels.varied(i);
      else if (!mixed || i % 5 != 0) labels[i] = i % 11 == 0 ? "" : prefix + i;
    }
    return codec.encode(
        ArrowColumn.longs("id", ids),
        ArrowColumn.doubles("value", values, valueBits),
        ArrowColumn.booleans("flag", flags, flagBits),
        ArrowColumn.strings("label", labels));
  }

  int run(@Nullable String selected, Consumer<SimulationBenchmark.Case> runner) {
    String prefix = "arrow-" + fixture.name() + "-";
    int count = 0;
    if (selected == null || selected.equals(prefix + "decode")) {
      runner.accept(
          new SimulationBenchmark.Case(prefix + "decode", 2936363883L, () -> read(false)));
      count++;
    }
    if (selected == null || selected.equals(prefix + "scan")) {
      runner.accept(
          new SimulationBenchmark.Case(prefix + "scan", fixture.scanChecksum(), () -> read(true)));
      count++;
    }
    if (selected == null || selected.equals(prefix + "encode")) {
      byte[] output = new byte[input.length];
      try (var retained = codec.borrow(input)) {
        runner.accept(
            new SimulationBenchmark.Case(
                prefix + "encode", input.length, () -> encode(retained, output)));
        if (!Arrays.equals(input, output)) throw new AssertionError("Arrow output changed");
      }
      count++;
    }
    return count;
  }

  private long read(boolean scan) {
    try (var batch = codec.borrow(input)) {
      if (batch.size() != ROWS) throw new AssertionError("Arrow row count");
      var ids = batch.column(0);
      long sum = ids.getLong(0);
      sum = sum * 31 + ids.getLong(ROWS / 3);
      sum = sum * 31 + ids.getLong(ROWS / 2);
      sum = sum * 31 + ids.getLong(ROWS - 1);
      if (scan) {
        var values = batch.column(1);
        var flags = batch.column(2);
        var labels = batch.column(3);
        for (int i = 0; i < ROWS; i++) {
          long bits = values.isNull(i) ? NULL : Double.doubleToRawLongBits(values.getDouble(i));
          long flag = flags.isNull(i) ? NULL : flags.getBoolean(i) ? 1 : 0;
          long label = labels.isNull(i) ? NULL : labels.getString(i).hashCode();
          sum =
              Long.rotateLeft(sum ^ ids.getLong(i), 13)
                  + Long.rotateLeft(bits, 9)
                  + flag * 31
                  + label;
        }
      }
      return Integer.toUnsignedLong(Long.hashCode(sum));
    }
  }

  private long encode(ArrowBatch retained, byte[] output) {
    // Force every write to reach the end marker. Verify the full stream outside the region.
    output[output.length - 1] = -1;
    int length = codec.encode(retained, output);
    if (output[output.length - 1] != 0) throw new AssertionError("Incomplete Arrow stream");
    return length;
  }
}
