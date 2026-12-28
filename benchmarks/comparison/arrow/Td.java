package dev.elide.truffledata.comparison.arrow;

import dev.elide.truffledata.arrow.Arrow;
import dev.elide.truffledata.arrow.SvmArrow;
import java.io.IOException;

/** The public Native Image API, starting and ending on the same heap arrays as the control. */
public final class Td {
  private static long decode(Arrow codec, byte[] input, int rows, boolean scan) {
    try (var batch = codec.borrow(input)) {
      if (batch.size() != rows || batch.schema().size() != 4)
        throw new AssertionError("Wrong batch dimensions");
      var ids = batch.column(0);
      long sum =
          Bench.project(
              ids.getLong(0), ids.getLong(rows / 3), ids.getLong(rows / 2), ids.getLong(rows - 1));
      if (scan) {
        var values = batch.column(1);
        var flags = batch.column(2);
        var labels = batch.column(3);
        for (int i = 0; i < rows; i++) {
          sum =
              Bench.fold(
                  sum,
                  ids.getLong(i),
                  values.isNull(i) ? Bench.NULL : Double.doubleToRawLongBits(values.getDouble(i)),
                  flags.isNull(i) ? Bench.NULL : flags.getBoolean(i) ? 1 : 0,
                  labels.isNull(i) ? Bench.NULL : labels.getString(i).hashCode());
        }
      }
      return sum;
    }
  }

  public static void main(String[] args) throws IOException {
    var bench = new Bench("td", args);
    var codec = new Arrow(new SvmArrow());
    if (bench.encode()) {
      try (var batch = codec.borrow(bench.input)) {
        bench.write(output -> codec.encode(batch, output));
      }
    } else {
      bench.read(() -> decode(codec, bench.input, bench.rows, bench.scan()));
    }
  }
}
