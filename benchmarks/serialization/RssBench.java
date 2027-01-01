package bench;

import dev.elide.truffledata.bench.plans.JvmRecord;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.Arrays;
import java.util.function.Function;

/** Separate entry points let Native Image include just the codec being measured. */
final class RssBench {
  private static volatile Object retained;

  static void run(
      String[] args, String format, Function<byte[], Object> read, Function<Object, byte[]> write)
      throws Exception {
    int count = Integer.parseInt(args[1]);
    for (String shape : new String[] {"text", "unicode", "bytes", "record", "cycle", "batch"}) {
      byte[] wire = Files.readAllBytes(Path.of(args[0], shape + "." + format));
      Object graph = read.apply(wire);
      if (!Arrays.equals(wire, write.apply(graph))) throw new AssertionError(shape);
      for (int i = 0; i < count; i++) retained = read.apply(wire);
      for (int i = 0; i < count; i++) retained = write.apply(graph);
    }
  }

  public static class Planned {
    public static void main(String[] args) throws Exception {
      if (args[2].equals("session")) {
        var session = JvmRecord.PLAN.newSession();
        run(args, "plan", session::decode, session::encode);
      } else {
        run(args, "plan", JvmRecord.PLAN::decode, JvmRecord.PLAN::encode);
      }
    }
  }

  public static class Registered {
    public static void main(String[] args) throws Exception {
      var kryo = new KryoPeer();
      run(args, "kryo", kryo::read, kryo::write);
    }
  }
}
