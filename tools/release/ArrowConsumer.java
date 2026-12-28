import dev.elide.truffledata.arrow.Arrow;
import dev.elide.truffledata.arrow.ArrowBinary;
import dev.elide.truffledata.arrow.ArrowColumn;
import dev.elide.truffledata.arrow.FfmArrow;
import dev.elide.truffledata.arrow.SvmArrow;
import java.lang.foreign.Arena;
import java.nio.file.Path;
import org.graalvm.nativeimage.ImageInfo;

/** Exercises the published Arrow IPC jars with the shared library or linked static archive. */
public final class ArrowConsumer {
  public static void main(String[] args) {
    if (ImageInfo.inImageRuntimeCode()) {
      roundTrip(new Arrow(new SvmArrow()));
    } else {
      if (ClassLoader.getSystemResource("org/apache/arrow/vector/ipc/ArrowStreamReader.class")
          != null) {
        throw new AssertionError("Unexpected Apache Arrow Java dependency");
      }
      try (var arena = Arena.ofConfined()) {
        roundTrip(new Arrow(new FfmArrow(Path.of(args[0]), arena)));
      }
    }
    System.out.println("Published Arrow IPC round trip and lifetime checks passed");
  }

  private static void roundTrip(Arrow codec) {
    byte[] stream =
        codec.encode(
            ArrowColumn.longs("id", new long[] {42, -1}),
            ArrowColumn.doubles("score", new double[] {0.5, -1.25}),
            ArrowColumn.booleans("active", new boolean[] {true, false}),
            ArrowColumn.strings("name", new String[] {"東京🌎", null}),
            ArrowColumn.binary("data", new byte[][] {{-1}, {}}));
    ArrowBinary view;
    byte[] rewritten;
    try (var batch = codec.borrow(stream)) {
      view = batch.column(4).getBinary(0);
      if (batch.size() != 2 || view.get(0) != 255) throw new AssertionError("Arrow borrow");
      rewritten = codec.encode(batch);
    }
    try {
      view.get(0);
      throw new AssertionError("Arrow binary view outlived its batch");
    } catch (IllegalStateException expected) {
      // Closing a batch invalidates borrowed views.
    }
    try (var batch = codec.decode(rewritten)) {
      if (batch.column(0).getLong(0) != 42
          || batch.column(1).getDouble(1) != -1.25
          || !batch.column(2).getBoolean(0)
          || !batch.column(3).getString(0).equals("東京🌎")
          || !batch.column(3).isNull(1)
          || batch.column(4).getBinary(0).get(0) != 255) {
        throw new AssertionError("Arrow IPC round trip");
      }
    }
  }
}
