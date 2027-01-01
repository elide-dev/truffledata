package bench;

import dev.elide.truffledata.bench.plans.JvmRecord;
import dev.elide.truffledata.bench.plans.V8Record;
import dev.elide.truffledata.jvm.JvmSerialization;
import dev.elide.truffledata.v8.V8;
import io.smallrye.serial.Serialized;
import io.smallrye.serial.stream.SerialStreamReader;
import io.smallrye.serial.stream.SerialStreamWriter;
import java.io.*;
import java.lang.management.ManagementFactory;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.Arrays;
import java.util.Map;

/** One fresh stream per operation. Only the local JVM fixtures enter JDK object streams. */
public final class SerializationBench {
  public static final class Row implements Serializable {
    private static final long serialVersionUID = 1L;
    public int id = 42;
    public String name = "Ada";
    public boolean active = true;
    public Row next;
  }

  private static final String TEXT = "plain ascii".repeat(32);
  private static volatile Object retained;
  private final ForyPeer fory = new ForyPeer();
  private final JvmSerialization.Session session = JvmRecord.PLAN.newSession();
  private final KryoPeer kryo = new KryoPeer();
  private final String runtime;
  private final int fork;
  private final boolean smoke;
  private final String[] probe;
  private int repetitions;
  private Path fixtures;
  private final com.sun.management.ThreadMXBean allocation;

  private SerializationBench(String runtime, int fork, boolean smoke, String[] probe) {
    this.runtime = runtime;
    this.fork = fork;
    this.smoke = smoke;
    this.probe = probe;
    var bean = ManagementFactory.getThreadMXBean();
    allocation =
        bean instanceof com.sun.management.ThreadMXBean b
                && b.isThreadAllocatedMemorySupported()
                && b.isThreadAllocatedMemoryEnabled()
            ? b
            : null;
  }

  private static byte[] jdkWrite(Object value) throws IOException {
    var bytes = new ByteArrayOutputStream();
    var writer = new ObjectOutputStream(bytes);
    writer.writeObject(value);
    writer.flush();
    return bytes.toByteArray();
  }

  private static Object jdkRead(byte[] wire) throws Exception {
    var input = new ByteArrayInputStream(wire);
    var reader = new ObjectInputStream(input);
    return reader.readObject();
  }

  private static byte[] smallryeWrite(Serialized value) throws IOException {
    var bytes = new ByteArrayOutputStream();
    var writer = SerialStreamWriter.builder(bytes).build();
    writer.writeSerialized(value);
    writer.flush();
    return bytes.toByteArray();
  }

  private static Serialized smallryeRead(byte[] wire) throws IOException {
    return SerialStreamReader.builder(new ByteArrayInputStream(wire)).build().readSerialized();
  }

  private static void check(boolean ok, String name) {
    if (!ok) throw new AssertionError(name);
  }

  @FunctionalInterface
  private interface Operation {
    Object run() throws Exception;
  }

  private record Engine(String name, int bytes, Operation operation) {}

  private void measure(String format, String shape, String op, Engine... engines) throws Exception {
    if (smoke) {
      for (var engine : engines) retained = engine.operation.run();
      return;
    }
    if (probe.length == 0 && format.equals("java")) {
      engines =
          Arrays.stream(engines).filter(e -> !e.name.equals("session")).toArray(Engine[]::new);
    }
    // Select peers only after every Java preflight, before warming the timed operations.
    if (probe.length != 0) {
      var selected = new Engine[probe.length];
      for (int i = 0; i < probe.length; i++) {
        for (var engine : engines) if (engine.name.equals(probe[i])) selected[i] = engine;
        check(selected[i] != null, "Unknown probe engine " + probe[i]);
      }
      engines = selected;
    }
    // RSS comparisons use fresh processes and identical operation counts per engine.
    if (repetitions > 0) {
      Operation operation = engines[0].operation;
      for (int i = 0; i < repetitions; i++) retained = operation.run();
      return;
    }
    for (int round = -4; round < 8; round++) {
      for (int i = 0; i < engines.length; i++) {
        var engine = engines[Math.floorMod(i + round + fork, engines.length)];
        int count = 0;
        long duration = round < 0 ? 60_000_000 : 80_000_000;
        long before = allocation == null ? 0 : allocation.getCurrentThreadAllocatedBytes();
        long start = System.nanoTime();
        long elapsed;
        do {
          for (int j = 0; j < 8; j++) retained = engine.operation.run();
          count += 8;
          elapsed = System.nanoTime() - start;
        } while (elapsed < duration);
        long allocated =
            allocation == null ? -1 : allocation.getCurrentThreadAllocatedBytes() - before;
        if (round >= 0) {
          System.out.println(
              String.join(
                  ",",
                  runtime,
                  format,
                  shape,
                  op,
                  engine.name,
                  "" + engine.bytes,
                  "" + fork,
                  "" + round,
                  "" + i,
                  "" + count,
                  "" + elapsed,
                  "" + (double) elapsed / count,
                  allocated < 0 ? "" : "" + (double) allocated / count));
        }
      }
    }
  }

  private void javaStream(String shape, Object value) throws Exception {
    byte[] wire = jdkWrite(value);
    var graph = JvmSerialization.decode(wire);
    var planned = JvmRecord.PLAN.decode(wire);
    check(Arrays.equals(wire, JvmSerialization.encode(planned)), "JVM plan decode " + shape);
    check(Arrays.equals(wire, JvmRecord.PLAN.encode(planned)), "JVM plan encode " + shape);
    check(Arrays.equals(wire, JvmRecord.PLAN.encode(graph)), "JVM runtime graph " + shape);
    var reusable = session.decode(wire);
    check(Arrays.equals(wire, session.encode(reusable)), "Session encode " + shape);
    check(Arrays.equals(wire, JvmSerialization.encode(reusable)), "Session decode " + shape);
    check(Arrays.equals(wire, session.encode(graph)), "Session runtime graph " + shape);
    var input = new ByteArrayInputStream(wire);
    var peer = SerialStreamReader.builder(input).build().readSerialized();
    check(input.available() == 0, "SmallRye trailing bytes " + shape);
    // Exact wire equality also checks descriptor order, aliases and back-references.
    check(Arrays.equals(wire, JvmSerialization.encode(graph)), "TruffleData " + shape);
    // SmallRye 1 uses dots in reference field signatures. Verify the same graph via
    // a trusted JDK round trip, including shared handles, and require identical length.
    byte[] encoded = smallryeWrite(peer);
    check(
        wire.length == encoded.length && Arrays.equals(wire, jdkWrite(jdkRead(encoded))),
        "SmallRye " + shape);
    check(Arrays.equals(wire, jdkWrite(jdkRead(wire))), "JDK " + shape);
    // Different protocols. Re-serializing the decoded value with the JDK checks
    // every field, shared String, cycle and array element against the same fixture.
    byte[] kryoWire = kryo.write(value);
    byte[] foryWire = fory.write(value);
    check(Arrays.equals(wire, jdkWrite(kryo.read(kryoWire))), "Kryo " + shape);
    check(Arrays.equals(wire, jdkWrite(fory.read(foryWire))), "Fory " + shape);
    if (fixtures != null) {
      Files.write(fixtures.resolve(shape + ".plan"), wire);
      Files.write(fixtures.resolve(shape + ".kryo"), kryoWire);
      return;
    }
    measure(
        "java",
        shape,
        "decode",
        new Engine("td", wire.length, () -> JvmSerialization.decode(wire)),
        new Engine("session", wire.length, () -> session.decode(wire)),
        new Engine("plan", wire.length, () -> JvmRecord.PLAN.decode(wire)),
        new Engine("smallrye", wire.length, () -> smallryeRead(wire)),
        new Engine("jdk", wire.length, () -> jdkRead(wire)),
        new Engine("kryo", kryoWire.length, () -> kryo.read(kryoWire)),
        new Engine("fory", foryWire.length, () -> fory.read(foryWire)));
    measure(
        "java",
        shape,
        "encode",
        new Engine("td", wire.length, () -> JvmSerialization.encode(graph)),
        new Engine("session", wire.length, () -> session.encode(reusable)),
        new Engine("plan", wire.length, () -> JvmRecord.PLAN.encode(planned)),
        new Engine("smallrye", wire.length, () -> smallryeWrite(peer)),
        new Engine("jdk", wire.length, () -> jdkWrite(value)),
        new Engine("kryo", kryoWire.length, () -> kryo.write(value)),
        new Engine("fory", foryWire.length, () -> fory.write(value)));
  }

  private void v8Stream(Path dir, String shape, byte[] bytes) throws Exception {
    byte[] wire = Files.readAllBytes(dir.resolve(shape + ".bin"));
    Object graph = V8.decode(wire);
    Object planned = V8Record.PLAN.decode(wire);
    check(Arrays.equals(wire, V8.encode(planned)), "V8 plan decode " + shape);
    check(Arrays.equals(wire, V8Record.PLAN.encode(planned)), "V8 plan encode " + shape);
    check(Arrays.equals(wire, V8Record.PLAN.encode(graph)), "V8 runtime graph " + shape);
    check(Arrays.equals(wire, V8.encode(graph)), "V8 " + shape);
    switch (shape) {
      case "text" -> check(TEXT.equals(graph), shape);
      case "bytes" ->
          check(graph instanceof V8.View v && v.node() && Arrays.equals(v.buffer(), bytes), shape);
      case "record", "cycle" -> {
        var fields = (Map<?, ?>) graph;
        check(
            Long.valueOf(42).equals(fields.get("id"))
                && "Ada".equals(fields.get("name"))
                && Boolean.TRUE.equals(fields.get("active")),
            shape);
        if (shape.equals("cycle")) check(fields.get("self") == graph, shape);
      }
      default -> throw new AssertionError(shape);
    }
    measure(
        "v8",
        shape,
        "decode",
        new Engine("td", wire.length, () -> V8.decode(wire)),
        new Engine("plan", wire.length, () -> V8Record.PLAN.decode(wire)));
    measure(
        "v8",
        shape,
        "encode",
        new Engine("td", wire.length, () -> V8.encode(graph)),
        new Engine("plan", wire.length, () -> V8Record.PLAN.encode(planned)));
  }

  public static void main(String[] args) throws Exception {
    String mode = args.length > 3 ? args[3] : "full";
    String[] probe =
        mode.equals("probe")
            ? ("plan," + (args.length > 4 ? args[4] : "kryo")).split(",")
            : mode.equals("rss") ? new String[] {args[4]} : new String[0];
    var bench =
        new SerializationBench(
            args[0],
            Integer.parseInt(args[1]),
            mode.equals("smoke") || mode.equals("java-smoke"),
            probe);
    if (mode.equals("fixtures")) bench.fixtures = Path.of(args[2]);
    if (mode.equals("rss")) {
      check(
          args[4].equals("plan") || args[4].equals("kryo") || args[4].equals("session"),
          "Unknown RSS engine");
      bench.repetitions = Integer.parseInt(args[5]);
      check(bench.repetitions > 0, "Invalid RSS work count");
    }
    var bytes = new byte[4096];
    for (int i = 0; i < bytes.length; i++) bytes[i] = (byte) i;
    var cycle = new Row();
    cycle.next = cycle;
    var batch = new Row[32];
    for (int i = 0; i < batch.length; i++) {
      batch[i] = new Row();
      batch[i].id = i;
      batch[i].next = batch[0];
    }
    bench.javaStream("text", TEXT);
    bench.javaStream("unicode", "München 東京 🚀\0".repeat(24));
    bench.javaStream("bytes", bytes);
    bench.javaStream("record", new Row());
    bench.javaStream("cycle", cycle);
    bench.javaStream("batch", batch);
    if (bench.fixtures != null || probe.length != 0 || mode.equals("java-smoke")) return;
    for (String shape : new String[] {"text", "bytes", "record", "cycle"}) {
      bench.v8Stream(Path.of(args[2]), shape, bytes);
    }
  }
}
