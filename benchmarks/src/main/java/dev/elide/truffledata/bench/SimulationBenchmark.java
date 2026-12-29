package dev.elide.truffledata.bench;

import com.google.protobuf.DescriptorProtos.*;
import com.google.protobuf.DynamicMessage;
import com.google.protobuf.Type;
import com.oracle.truffle.api.CallTarget;
import com.oracle.truffle.api.CompilerDirectives.TruffleBoundary;
import com.oracle.truffle.api.frame.VirtualFrame;
import com.oracle.truffle.api.interop.InteropLibrary;
import com.oracle.truffle.api.nodes.RootNode;
import com.oracle.truffle.api.object.*;
import dev.elide.truffledata.*;
import dev.elide.truffledata.arrow.Arrow;
import dev.elide.truffledata.arrow.SvmArrow;
import dev.elide.truffledata.bench.plans.PlanWorkload;
import dev.elide.truffledata.comparison.JsonFixture;
import dev.elide.truffledata.comparison.YamlFixture;
import dev.elide.truffledata.jdbc.*;
import dev.elide.truffledata.json.JsonMessage;
import dev.elide.truffledata.json.JsonSvm;
import dev.elide.truffledata.protobuf.ProtoAccess;
import dev.elide.truffledata.protobuf.ProtoCompiler;
import dev.elide.truffledata.protobuf.ProtoDescriptors;
import dev.elide.truffledata.protobuf.ProtobufAdapter;
import dev.elide.truffledata.tape.JavaSink;
import dev.elide.truffledata.tape.TapeSnapshot;
import dev.elide.truffledata.tape.TruffleSink;
import dev.elide.truffledata.truffle.TruffleData;
import dev.elide.truffledata.truffle.TruffleTape;
import dev.elide.truffledata.yaml.YamlSession;
import java.sql.*;
import java.util.*;
import org.graalvm.nativeimage.ImageInfo;
import org.graalvm.polyglot.Context;

/**
 * Fixed-work native simulation cases. Setup and warmup are outside the measured region. No guest
 * JIT is enabled; JVM JIT/allocation gates live in //tests:compiled.
 */
public final class SimulationBenchmark {
  public static final int ROWS = 256;
  public static final int ITERATIONS = 8;
  private static final long SUM = (long) ROWS * (ROWS - 1) / 2;
  private static volatile Object retained = new Object();
  private static volatile long checksum;

  private SimulationBenchmark() {}

  @FunctionalInterface
  interface Work {
    long run() throws Exception;
  }

  record Case(String name, long expected, Work work) {
    void check() {
      try {
        long actual = work.run();
        checksum = actual;
        if (actual != expected) throw new AssertionError(name + ": " + actual + " != " + expected);
      } catch (Exception e) {
        throw new IllegalStateException(name, e);
      }
    }
  }

  public static void main(String[] args) throws Exception {
    if (args.length == 1 && args[0].equals("--jit-check")) {
      JitMatrix.run(true);
      return;
    }
    boolean process =
        args.length == 2 && args[0].equals("--process")
            && (args[1].startsWith("plan-") || args[1].startsWith("arrow-"));
    if (process) args = new String[] {args[1]};
    boolean smoke = args.length == 1 && args[0].equals("--smoke");
    if (!smoke && args.length != 1)
      throw new IllegalArgumentException("Expected case name or --smoke");
    try (Context context =
        Context.newBuilder("td-bench")
            .allowExperimentalOptions(true)
            .option("engine.Compilation", "false")
            .build()) {
      context.initialize("td-bench");
      context.enter();
      try {
        boolean arrow = args[0].startsWith("arrow-");
        List<Case> cases = arrow || args[0].startsWith("plan-") ? List.of() : cases();
        int count = 0;
        for (Case test : cases) {
          if (!smoke && !test.name().equals(args[0])) continue;
          measure(test, smoke);
          count++;
        }
        if (ImageInfo.inImageRuntimeCode()) {
          if (smoke || arrow) {
            var codec = new Arrow(new SvmArrow());
            for (var fixture : ArrowWorkload.FIXTURES) {
              if (!smoke && !args[0].startsWith("arrow-" + fixture.name() + "-")) continue;
              var workload = new ArrowWorkload(codec, fixture);
              count += workload.run(smoke ? null : args[0], test -> measure(test, smoke || process));
            }
          }
          for (String format : PlanWorkload.FORMATS) {
            String prefix = "plan-" + format + "-";
            if (!smoke && !args[0].startsWith(prefix)) continue;
            try (var workload = new PlanWorkload(format, BenchmarkLanguage.current().language())) {
              if (smoke) workload.checkInputs();
              for (boolean ingest : new boolean[]{true, false}) {
                String name = prefix + (ingest ? "decode-read" : "retained-read");
                if (!smoke && !args[0].equals(name)) continue;
                measure(new Case(name, PlanWorkload.SUM, () -> workload.run(ingest)), smoke || process);
                count++;
              }
            }
          }
        }
        int all =
            ImageInfo.inImageRuntimeCode()
                ? 40 + PlanWorkload.FORMATS.size() * 2 + ArrowWorkload.FIXTURES.size() * 3
                : 30;
        if (count != (smoke ? all : 1)) throw new AssertionError("Unexpected case count " + count);
      } finally {
        context.leave();
      }
    }
  }

  private static void measure(Case test, boolean smoke) {
    for (int warmup = 0; warmup < 4; warmup++) test.check();
    Runnable measured =
        () -> {
          for (int iteration = 0; iteration < ITERATIONS; iteration++) test.check();
        };
    if (smoke) measured.run();
    else
      NativeHooks.measure(
          "benchmarks/cases.json::native-aot/"
              + test.name()
              + "[rows="
              + ROWS
              + ",iterations="
              + ITERATIONS
              + "]",
          measured);
    System.out.println(
        "{\"case\":\""
            + test.name()
            + "\",\"rows\":"
            + ROWS
            + ",\"iterations\":"
            + ITERATIONS
            + ",\"checksum\":"
            + checksum
            + "}");
  }

  /** Fixed RPC payload work. The dispatch case enters a Truffle root, without networking. */
  private static void rpc(List<Case> cases) {
    var descriptor =
        FileDescriptorSet.newBuilder()
            .addFile(
                FileDescriptorProto.newBuilder()
                    .setName("echo.proto")
                    .setSyntax("proto3")
                    .addMessageType(
                        DescriptorProto.newBuilder()
                            .setName("Payload")
                            .addField(
                                FieldDescriptorProto.newBuilder()
                                    .setName("id")
                                    .setNumber(1)
                                    .setType(FieldDescriptorProto.Type.TYPE_INT32)))
                    .addService(
                        ServiceDescriptorProto.newBuilder()
                            .setName("Echo")
                            .addMethod(
                                MethodDescriptorProto.newBuilder()
                                    .setName("Send")
                                    .setInputType(".Payload")
                                    .setOutputType(".Payload"))))
            .build()
            .toByteArray();
    var rpc = ProtoDescriptors.compileService(null, descriptor, "Echo", Limits.DEFAULT, 16, 4096);
    var method = rpc.method("Send");
    var plan = method.request();
    var input = java.nio.ByteBuffer.allocateDirect(2).put((byte) 8).put((byte) 42).flip();
    var output = java.nio.ByteBuffer.allocateDirect(2);
    var row = plan.decode(input);
    var fields = new ProtoAccess[ROWS];
    for (int i = 0; i < ROWS; i++) fields[i] = plan.newBuilder().set(0, i).build();
    var target = new EchoRoot().getCallTarget();
    java.util.function.Function<ProtoAccess, ProtoAccess> handler =
        request -> (ProtoAccess) target.call(request);
    cases.add(new Case("rpc-stock-request-decode", ROWS * 42, () -> {
      long sum = 0;
      for (int i = 0; i < ROWS; i++) {
        var request = com.google.protobuf.Int32Value.parseFrom(input);
        retained = request;
        sum += request.getValue();
      }
      return sum;
    }));
    var response = com.google.protobuf.Int32Value.of(42);
    cases.add(new Case("rpc-stock-response-encode", ROWS * 2, () -> {
      long sum = 0;
      for (int i = 0; i < ROWS; i++) {
        var stream = com.google.protobuf.CodedOutputStream.newInstance(output.clear());
        response.writeTo(stream);
        stream.flush();
        sum += output.position();
      }
      if (!input.equals(output.flip())) throw new AssertionError("Stock RPC wire mismatch");
      return sum;
    }));
    var unknown = java.nio.ByteBuffer.allocateDirect(65542).put((byte) 8).put((byte) 42)
        .put((byte) 18).put((byte) 128).put((byte) 128).put((byte) 4).rewind();
    var largePlan = ProtoDescriptors.compileService(null, descriptor, "Echo", Limits.DEFAULT, 16, 1 << 20)
        .method("Send").request();
    cases.add(new Case("rpc-unknown-direct", ROWS * 65540L, () -> {
      long sum = 0;
      for (int i = 0; i < ROWS; i++) {
        var parsed = largePlan.decode(unknown);
        retained = parsed;
        sum += parsed.unknownFieldByteCount();
      }
      return sum;
    }));
    cases.add(
        new Case(
            "rpc-service-bind",
            ROWS,
            () -> {
              long sum = 0;
              for (int i = 0; i < ROWS; i++) {
                var bound =
                    ProtoDescriptors.compileService(null, descriptor, "Echo", Limits.DEFAULT, 16, 4096);
                retained = bound;
                sum += bound.methods().size();
              }
              return sum;
            }));
    cases.add(
        new Case(
            "rpc-request-decode",
            ROWS * 42,
            () -> {
              long sum = 0;
              for (int i = 0; i < ROWS; i++) {
                var request = plan.decode(input);
                retained = request;
                sum += request.getLong(0);
              }
              return sum;
            }));
    cases.add(
        new Case(
            "rpc-guest-dispatch",
            ROWS,
            () -> {
              long sum = 0;
              for (int i = 0; i < ROWS; i++) {
                if (method.dispatch(row, handler) == row) sum++;
              }
              return sum;
            }));
    cases.add(
        new Case(
            "rpc-field-read",
            SUM,
            () -> {
              long sum = 0;
              for (int i = 0; i < ROWS; i++) sum += plan.getLong(fields[i], 0);
              return sum;
            }));
    cases.add(
        new Case(
            "rpc-response-encode",
            ROWS * 2,
            () -> {
              long sum = 0;
              for (int i = 0; i < ROWS; i++) sum += plan.encodeInto(row, output.clear());
              if (!input.equals(output.flip())) throw new AssertionError("Wire mismatch");
              return sum;
            }));
  }

  private static final class EchoRoot extends RootNode {
    EchoRoot() {
      super(BenchmarkLanguage.current().language());
    }

    @Override
    public Object execute(VirtualFrame frame) {
      return frame.getArguments()[0];
    }
  }

  private static List<Case> cases() {
    var language = BenchmarkLanguage.current().language();
    Schema narrow = Schema.of(Field.integer("a", 16, false, false, false));
    Schema mixed =
        Schema.of(
            Field.integer("a", 32, true, false, false),
            new Field("b", Field.Kind.INT64, true, false),
            new Field(
                "c",
                Field.Kind.STRING,
                false,
                false,
                Constraints.NONE.withLength(
                    new Constraints.Length(4, 4, Constraints.LengthUnit.UTF16))),
            new Field("d", Field.Kind.BOOLEAN, false, false));
    List<Field> wideFields = new ArrayList<>();
    for (int i = 0; i < 16; i++) wideFields.add(Field.requiredLong("c" + i));
    Schema wide = new Schema(wideFields);
    List<Object[]> narrowInput = new ArrayList<>(),
        mixedInput = new ArrayList<>(),
        wideInput = new ArrayList<>();
    for (int i = 0; i < ROWS; i++) {
      narrowInput.add(new Object[] {(long) i});
      mixedInput.add(
          new Object[] {(long) i, i % 2 == 0 ? DataNull.INSTANCE : (long) i, "Anne", i % 2 == 0});
      Object[] row = new Object[16];
      Arrays.fill(row, (long) i);
      wideInput.add(row);
    }
    Batch narrowBatch = Batch.copyOf(narrow, narrowInput, Limits.DEFAULT);
    Batch mixedBatch = Batch.copyOf(mixed, mixedInput, Limits.DEFAULT);
    Batch wideBatch = Batch.copyOf(wide, wideInput, Limits.DEFAULT);
    StaticLayout narrowLayout = new StaticLayout(language, narrow, Limits.DEFAULT);
    StaticLayout mixedLayout = new StaticLayout(language, mixed, Limits.DEFAULT);
    AbstractRow[] batchRows = new AbstractRow[ROWS],
        guestBatchRows = new AbstractRow[ROWS],
        mixedRows = new AbstractRow[ROWS],
        wideRows = new AbstractRow[ROWS],
        staticRows = new AbstractRow[ROWS],
        staticMixed = new AbstractRow[ROWS],
        dynamicRows = new AbstractRow[ROWS];
    Shape shape = Shape.newBuilder().layout(BenchmarkObject.class, java.lang.invoke.MethodHandles.lookup()).build();
    for (int i = 0; i < ROWS; i++) {
      batchRows[i] = narrowBatch.row(i);
      guestBatchRows[i] = (AbstractRow) TruffleData.guest(batchRows[i]);
      mixedRows[i] = mixedBatch.row(i);
      wideRows[i] = wideBatch.row(i);
      staticRows[i] = narrowLayout.create(narrowInput.get(i));
      staticMixed[i] = mixedLayout.create(mixedInput.get(i));
      DynamicObject object = new BenchmarkObject(shape);
      DynamicObject.PutNode.getUncached().execute(object, "a", (long) i);
      dynamicRows[i] = new DynamicRecord(object, narrow);
    }
    List<Case> cases = new ArrayList<>();
    cases.add(read("batch-required-sum", batchRows, 0, SUM));
    cases.add(read("batch-nullable-sum", mixedRows, 1, (long) ROWS * ROWS / 4));
    cases.add(read("batch-wide-project-one", wideRows, 0, SUM));
    cases.add(read("static-required-sum", staticRows, 0, SUM));
    cases.add(read("static-mixed-projection", staticMixed, 2, SUM + ROWS * 4 + ROWS / 2));
    cases.add(read("dynamic-required-sum", dynamicRows, 0, SUM));
    cases.add(read("interop-member-sum", guestBatchRows, 3, SUM));
    cases.add(read("interop-ordinal-sum", guestBatchRows, 4, SUM));
    cases.add(read("static-exact-string-length", staticMixed, 5, ROWS * 4));
    cases.add(
        new Case(
            "ingest-narrow-batch",
            ROWS,
            () -> {
              Batch batch = Batch.copyOf(narrow, narrowInput, Limits.DEFAULT);
              retained = batch;
              return batch.size();
            }));
    cases.add(
        new Case(
            "ingest-wide-batch",
            ROWS,
            () -> {
              Batch batch = Batch.copyOf(wide, wideInput, Limits.DEFAULT);
              retained = batch;
              return batch.size();
            }));
    cases.add(
        new Case(
            "ingest-static-mixed",
            ROWS,
            () -> {
              for (Object[] row : mixedInput) retained = mixedLayout.create(row);
              return ROWS;
            }));
    cases.add(
        new Case(
            "retain-row-views",
            ROWS,
            () -> {
              for (int i = 0; i < ROWS; i++) retained = narrowBatch.row(i);
              return ROWS;
            }));
    rpc(cases);
    Type message =
        Type.newBuilder()
            .setName("Anne")
            .addFields(com.google.protobuf.Field.newBuilder().setName("id").setNumber(1))
            .addFields(com.google.protobuf.Field.newBuilder().setName("name").setNumber(2))
            .build();
    ProtobufAdapter columnar = new ProtobufAdapter(Type.getDescriptor(), Limits.DEFAULT, 16);
    ProtobufAdapter statics =
        new ProtobufAdapter(language, Type.getDescriptor(), Limits.DEFAULT, 16);
    byte[] wire = message.toByteArray();
    var plan = ProtoCompiler.compile(null, Type.getDescriptor(), Limits.DEFAULT, 16, 65536);
    var inbound = java.nio.ByteBuffer.allocateDirect(wire.length).put(wire).flip();
    var outbound = java.nio.ByteBuffer.allocateDirect(wire.length);
    cases.add(
        new Case(
            "protobuf-runtime-bind",
            ROWS,
            () -> {
              long sum = 0;
              for (int i = 0; i < ROWS; i++) {
                var bound =
                    ProtoCompiler.compile(null, Type.getDescriptor(), Limits.DEFAULT, 16, 65536);
                retained = bound;
                sum += bound.ordinal(1) + 1;
              }
              return sum;
            }));
    cases.add(
        new Case(
            "protobuf-direct-roundtrip",
            ROWS * 4,
            () -> {
              long sum = 0;
              for (int i = 0; i < ROWS; i++) {
                var row = plan.decode(inbound);
                sum += ((String) DataLibrary.factory().getUncached().read(row, 0)).length();
                plan.encodeInto(row, outbound.clear());
              }
              if (!inbound.equals(outbound.flip())) throw new AssertionError("Wire mismatch");
              return sum;
            }));
    cases.add(
        new Case(
            "protobuf-generated-batch",
            ROWS * 4,
            () -> {
              long sum = 0;
              for (int i = 0; i < ROWS; i++) {
                AbstractRow row = columnar.snapshot(message);
                retained = row;
                sum += ((String) DataLibrary.factory().getUncached().read(row, 0)).length();
              }
              return sum;
            }));
    cases.add(
        new Case(
            "protobuf-generated-static",
            ROWS * 4,
            () -> {
              long sum = 0;
              for (int i = 0; i < ROWS; i++) {
                AbstractRow row = statics.snapshot(message);
                retained = row;
                sum += ((String) DataLibrary.factory().getUncached().read(row, 0)).length();
              }
              return sum;
            }));
    cases.add(
        new Case(
            "protobuf-wire-static",
            ROWS * 4,
            () -> {
              long sum = 0;
              for (int i = 0; i < ROWS; i++) {
                AbstractRow row =
                    statics.snapshot(DynamicMessage.parseFrom(Type.getDescriptor(), wire));
                retained = row;
                sum += ((String) DataLibrary.factory().getUncached().read(row, 0)).length();
              }
              return sum;
            }));
    for (boolean mysql : new boolean[] {true, false}) {
      Schema contract =
          Schema.of(
              Field.integer("a", 32, !mysql, false, false),
              mixed.field(1),
              mixed.field(2),
              mixed.field(3));
      StaticLayout layout = new StaticLayout(language, contract, Limits.DEFAULT);
      Object[][] jdbcRows = new Object[ROWS][];
      for (int i = 0; i < ROWS; i++) {
        // JDBC returns Java null and Integer; the adapter must normalize both.
        jdbcRows[i] = new Object[] {i, i % 2 == 0 ? DataNull.INSTANCE : i, "Anne", i % 2 == 0};
      }
      Connection connection = JdbcFixture.connect(jdbcRows);
      for (boolean useStatic : new boolean[] {false, true}) {
        cases.add(
            new Case(
                (mysql ? "mysql" : "postgres") + "-fixture-" + (useStatic ? "static" : "batch"),
                SUM,
                () -> {
                  try (JdbcCursor cursor =
                      useStatic
                          ? JdbcSource.executeStatic(
                              connection,
                              "SELECT a,b,c,d FROM fixture WHERE a >= ?",
                              List.of(0),
                              layout,
                              Limits.DEFAULT)
                          : JdbcSource.execute(
                              connection,
                              "SELECT a,b,c,d FROM fixture WHERE a >= ?",
                              List.of(0),
                              contract,
                              Limits.DEFAULT)) {
                    long sum = 0;
                    if (useStatic) {
                      AbstractRow row;
                      while ((row = cursor.nextRecord()) != null) {
                        retained = row;
                        sum += (Long) DataLibrary.factory().getUncached().read(row, 0);
                      }
                    } else {
                      Batch batch;
                      while ((batch = cursor.nextBatch()) != null) {
                        retained = batch;
                        for (int i = 0; i < batch.size(); i++)
                          sum += (Long) DataLibrary.factory().getUncached().read(batch.row(i), 0);
                      }
                    }
                    return sum;
                  }
                }));
      }
    }
    if (ImageInfo.inImageRuntimeCode()) {
      json(cases);
      yaml(cases);
    }
    return cases;
  }

  /** Mixed generic JSON documents, consumed the same way by each engine (see JsonFixture). */
  private static void json(List<Case> cases) {
    byte[][] inputs = new byte[ROWS][];
    long expected = 0;
    for (int i = 0; i < ROWS; i++) {
      inputs[i] = JsonFixture.document(i);
      expected += JsonFixture.checksum(i);
    }
    cases.add(new Case("json-session-validate", ROWS, () -> {
      try (var session = dev.elide.truffledata.json.JsonSession.open()) {
        for (byte[] input : inputs) session.validate(input);
      }
      return inputs.length;
    }));
    var scratch = new byte[Arrays.stream(inputs).mapToInt(a -> a.length).max().orElseThrow()];
    cases.add(new Case("json-compact-roundtrip", ROWS, () -> {
      long sum = 0;
      try (var session = dev.elide.truffledata.json.JsonSession.open()) {
        for (byte[] input : inputs) {
          try (var message = session.decode(input)) {
            int n = message.writeCompact(scratch, 0);
            if (Arrays.equals(input, 0, input.length, scratch, 0, n)) sum++;
          }
        }
      }
      return sum;
    }));
    String[] names = {"gson-tree", "java-export", "interop-read", "snapshot"};
    for (int mode = 0; mode < names.length; mode++) {
      CallTarget target = new JsonIngestRoot(mode).getCallTarget();
      cases.add(
          new Case(
              "json-generic-" + names[mode], expected, () -> (Long) target.call((Object) inputs)));
    }
  }

  /** Decode (or parse), consume and release each document; interop reads use adopted caches. */
  private static final class JsonIngestRoot extends RootNode {
    private final int mode;
    @Child private JsonFixture.InteropReader reader = new JsonFixture.InteropReader();

    JsonIngestRoot(int mode) {
      super(BenchmarkLanguage.current().language());
      this.mode = mode;
    }

    @Override
    public Object execute(VirtualFrame frame) {
      long sum = 0;
      for (byte[] input : (byte[][]) frame.getArguments()[0]) sum += ingest(input);
      return sum;
    }

    private long ingest(byte[] input) {
      if (mode == 0) {
        return gsonIngest(input);
      }
      JsonMessage message = decodeJson(input);
      if (mode == 3) {
        TapeSnapshot snapshot;
        try {
          snapshot = snapshotJson(message);
        } finally {
          closeJson(message);
        }
        retained = snapshot;
        return reader.read(TruffleTape.guest(snapshotRoot(snapshot)));
      }
      try {
        if (mode == 1) {
          return exportJsonJava(message);
        }
        retained = message;
        return reader.read(TruffleTape.guest(jsonRoot(message)));
      } finally {
        closeJson(message);
      }
    }

    @TruffleBoundary
    private static long gsonIngest(byte[] input) {
      Object tree = JsonFixture.gsonParse(input);
      retained = tree;
      return JsonFixture.gsonRead(tree);
    }

    @TruffleBoundary
    private static JsonMessage decodeJson(byte[] input) {
      return JsonSvm.decode(input);
    }

    @TruffleBoundary
    private static TapeSnapshot snapshotJson(JsonMessage message) {
      return message.snapshot();
    }

    @TruffleBoundary
    private static dev.elide.truffledata.tape.TapeValue snapshotRoot(TapeSnapshot snapshot) {
      return snapshot.root();
    }

    @TruffleBoundary
    private static dev.elide.truffledata.tape.TapeValue jsonRoot(JsonMessage message) {
      return message.root();
    }

    @TruffleBoundary
    private static long exportJsonJava(JsonMessage message) {
      JavaSink sink = new JavaSink();
      message.export(sink);
      Object tree = Objects.requireNonNull(sink.result());
      retained = tree;
      return JsonFixture.javaRead(tree);
    }

    @TruffleBoundary
    private static void closeJson(JsonMessage message) {
      message.close();
    }
  }

  /** Same mixed records as JSON, encoded as block YAML for the native simulation. */
  private static void yaml(List<Case> cases) {
    byte[][] inputs = new byte[ROWS][];
    long expected = 0;
    for (int i = 0; i < ROWS; i++) {
      inputs[i] = YamlFixture.document(i);
      expected += JsonFixture.checksum(i);
    }
    String[] names = {"java-export", "truffle-export", "interop-read", "snapshot"};
    for (int mode = 0; mode < names.length; mode++) {
      CallTarget target = new YamlIngestRoot(mode).getCallTarget();
      cases.add(
          new Case(
              "yaml-generic-" + names[mode], expected, () -> (Long) target.call((Object) inputs)));
    }
  }

  private static final class YamlIngestRoot extends RootNode {
    private final int mode;
    private final JavaSink.KeyCache keys = new JavaSink.KeyCache();
    private final TruffleSink.KeyCache truffleKeys = new TruffleSink.KeyCache();
    @Child private JsonFixture.InteropReader reader = new JsonFixture.InteropReader();

    YamlIngestRoot(int mode) {
      super(BenchmarkLanguage.current().language());
      this.mode = mode;
    }

    public Object execute(VirtualFrame frame) {
      long sum = 0;
      var session = openYaml();
      try {
        for (byte[] input : (byte[][]) frame.getArguments()[0]) {
          if (mode == 0) {
            sum += parseYamlJava(session, input, keys);
          } else if (mode == 1) {
            sum += parseYamlTruffle(session, input, truffleKeys);
          } else {
            var message = decodeYaml(session, input);
            try {
              if (mode == 3) {
                var snapshot = snapshotYaml(message);
                retained = snapshot;
                sum += reader.read(TruffleTape.guest(snapshotYamlRoot(snapshot)));
              } else sum += reader.read(TruffleTape.guest(yamlRoot(message)));
            } catch (Throwable failure) {
              closeAfterFailure(message, failure);
              throw failure;
            }
            closeAfterSuccess(message);
          }
        }
      } catch (Throwable failure) {
        closeAfterFailure(session, failure);
        throw failure;
      }
      closeAfterSuccess(session);
      return sum;
    }

    @TruffleBoundary
    private static YamlSession openYaml() {
      return YamlSession.open();
    }

    @TruffleBoundary
    private static long parseYamlJava(
        YamlSession session, byte[] input, JavaSink.KeyCache keys) {
      var sink = new JavaSink(keys);
      session.parse(input, sink);
      retained = Objects.requireNonNull(sink.result());
      return JsonFixture.javaRead(retained);
    }

    @TruffleBoundary
    private static long parseYamlTruffle(
        YamlSession session, byte[] input, TruffleSink.KeyCache truffleKeys) {
      var sink = new TruffleSink(truffleKeys);
      session.parse(input, sink);
      retained = Objects.requireNonNull(sink.result());
      return JsonFixture.truffleRead(retained);
    }

    @TruffleBoundary
    private static dev.elide.truffledata.yaml.YamlMessage decodeYaml(
        YamlSession session, byte[] input) {
      return session.decode(input);
    }

    @TruffleBoundary
    private static TapeSnapshot snapshotYaml(dev.elide.truffledata.yaml.YamlMessage message) {
      return message.snapshot();
    }

    @TruffleBoundary
    private static dev.elide.truffledata.tape.TapeValue snapshotYamlRoot(TapeSnapshot snapshot) {
      return snapshot.root();
    }

    @TruffleBoundary
    private static dev.elide.truffledata.tape.TapeValue yamlRoot(
        dev.elide.truffledata.yaml.YamlMessage message) {
      return message.root();
    }

    @TruffleBoundary
    private static void closeAfterSuccess(AutoCloseable resource) {
      try {
        resource.close();
      } catch (RuntimeException | Error e) {
        throw e;
      } catch (Exception e) {
        throw new IllegalStateException(e);
      }
    }

    // Keep suppressed-exception bookkeeping off the compiled ingest path.
    @TruffleBoundary
    private static void closeAfterFailure(AutoCloseable resource, Throwable failure) {
      try {
        resource.close();
      } catch (Throwable closeFailure) {
        failure.addSuppressed(closeFailure);
      }
    }
  }

  private static Case read(String name, AbstractRow[] rows, int mode, long expected) {
    CallTarget target = new ScanRoot(mode).getCallTarget();
    return new Case(name, expected, () -> (Long) target.call((Object) rows));
  }

  // A concrete layout class lets Truffle prepare dynamic-object metadata during image analysis.
  static final class BenchmarkObject extends DynamicObject {
    BenchmarkObject(Shape shape) {
      super(shape);
    }
  }

  private static final class ScanRoot extends RootNode {
    private final int mode;
    @Child private ReadLongNode integer = ReadLongNode.create();
    @Child private ReadBooleanNode bool = ReadBooleanNode.create();
    @Child private ReadLengthNode length = ReadLengthNode.create();
    @Child private DataLibrary data = DataLibrary.factory().createDispatched(3);
    @Child private InteropLibrary interop = InteropLibrary.getFactory().createDispatched(3);

    ScanRoot(int mode) {
      super(BenchmarkLanguage.current().language());
      this.mode = mode;
    }

    @Override
    public Object execute(VirtualFrame frame) {
      AbstractRow[] rows = (AbstractRow[]) frame.getArguments()[0];
      long sum = 0;
      try {
        for (AbstractRow row : rows) {
          sum +=
              switch (mode) {
                case 0 -> integer.execute(row, 0);
                case 1 -> {
                  Object value = data.read(row, 1);
                  yield value == DataNull.INSTANCE ? 0 : (Long) value;
                }
                case 2 ->
                    integer.execute(row, 0)
                        + length.execute(row, 2)
                        + (bool.execute(row, 3) ? 1 : 0);
                case 3 -> (Long) interop.readMember(row, "a");
                case 4 -> (Long) interop.readArrayElement(row, 0);
                case 5 -> length.execute(row, 2);
                default -> throw new AssertionError(mode);
              };
        }
      } catch (com.oracle.truffle.api.interop.InteropException e) {
        throw new IllegalStateException(e);
      }
      return sum;
    }
  }
}
