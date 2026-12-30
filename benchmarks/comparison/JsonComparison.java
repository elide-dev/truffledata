package dev.elide.truffledata.comparison;

import com.google.gson.stream.JsonReader;
import com.google.gson.stream.JsonToken;
import com.oracle.truffle.api.CompilerDirectives;
import com.oracle.truffle.api.frame.VirtualFrame;
import com.oracle.truffle.api.nodes.RootNode;
import com.oracle.truffle.runtime.OptimizedCallTarget;
import com.sun.management.ThreadMXBean;
import dev.elide.truffledata.Constraints;
import dev.elide.truffledata.Field;
import dev.elide.truffledata.Schema;
import dev.elide.truffledata.json.JsonMessage;
import dev.elide.truffledata.json.JsonPlan;
import dev.elide.truffledata.json.JsonSession;
import dev.elide.truffledata.json.JsonStream;
import dev.elide.truffledata.json.JsonStreamOptions;
import dev.elide.truffledata.json.JsonSvm;
import dev.elide.truffledata.tape.JavaSink;
import dev.elide.truffledata.tape.TapeExportNode;
import dev.elide.truffledata.tape.TapeMember;
import dev.elide.truffledata.tape.TapeSnapshot;
import dev.elide.truffledata.tape.TapeValue;
import dev.elide.truffledata.tape.TruffleSink;
import dev.elide.truffledata.tape.TypedAccess;
import dev.elide.truffledata.tape.TypedRecord;
import dev.elide.truffledata.truffle.TruffleData;
import dev.elide.truffledata.truffle.TruffleTape;
import java.io.ByteArrayInputStream;
import java.io.InputStreamReader;
import java.lang.management.ManagementFactory;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Objects;
import org.graalvm.polyglot.Context;
import org.jspecify.annotations.NullMarked;
import org.jspecify.annotations.Nullable;

/**
 * SVM JSON fixtures, with separate ingestion and retained-read measurements: a three-field scalar
 * record (typed plans against Gson streaming) and a mixed generic document (index, export, interop
 * and snapshots against Gson trees).
 */
@NullMarked
public final class JsonComparison {
  private static final int ROWS = 32;
  // Emitted in the read helper itself; a compiled wrapper cannot satisfy this probe.
  private static final long COMPILED_READ = 1L << 48;
  static Runnable beforeSamples = () -> {};
  private static int fixedBatches;
  static long sampleNanos = 50_000_000L;
  private static volatile long sink;
  private static volatile Object retained = new Object();

  private record Stock(long n, double d, boolean b) {}

  private static Stock parse(byte[] input) throws Exception {
    try (var reader =
        new JsonReader(
            new InputStreamReader(new ByteArrayInputStream(input), StandardCharsets.UTF_8))) {
      reader.setLenient(false);
      reader.beginObject();
      long n = 0;
      double d = 0;
      boolean b = false;
      int seen = 0;
      while (reader.hasNext()) {
        int bit;
        switch (reader.nextName()) {
          case "n" -> {
            bit = 1;
            if (reader.peek() != JsonToken.NUMBER) throw new IllegalArgumentException();
            n = reader.nextLong();
          }
          case "d" -> {
            bit = 2;
            if (reader.peek() != JsonToken.NUMBER) throw new IllegalArgumentException();
            d = reader.nextDouble();
            if (!Double.isFinite(d)) throw new IllegalArgumentException();
          }
          case "b" -> {
            bit = 4;
            b = reader.nextBoolean();
          }
          default -> throw new IllegalArgumentException("Unknown field");
        }
        if ((seen & bit) != 0) throw new IllegalArgumentException("Duplicate field");
        seen |= bit;
      }
      reader.endObject();
      if (seen != 7 || reader.peek() != JsonToken.END_DOCUMENT)
        throw new IllegalArgumentException("Incomplete or trailing JSON");
      return new Stock(n, d, b);
    }
  }

  static final List<String> SCALAR =
      List.of("gson-stream", "simdjson-typed", "simdjson-specialized", "simdjson-static");
  // Separate nested/repeated typed fixtures; the old producer can run this identical harness.
  static final List<String> STRUCTURAL =
      List.of("simdjson-typed-nested", "simdjson-typed-repeated", "simdjson-typed-mixed",
          "simdjson-typed-churn");
  static final String GUEST = "simdjson-generic-guest";
  static final String PROJECTED = "simdjson-generic-projected";
  static final String PROJECTED_HOST = "simdjson-generic-projected-host";
  private static final String PROJECTED_RUNTIME = "simdjson-generic-projected-runtime";
  static final String BORROWED = "simdjson-generic-borrowed";
  static final String PREPARED = "simdjson-generic-prepared";
  static final String LENT = "simdjson-generic-prepared-borrowed";
  static final String VALIDATE = "simdjson-generic-validate";
  static final List<String> GENERIC =
      List.of("gson-tree", "simdjson-generic-java", "simdjson-generic-interop", "simdjson-snapshot",
          "simdjson-generic-runtime-plan", "simdjson-generic-static", GUEST, PROJECTED, PROJECTED_HOST);
  // Smoke-only: export into a constant non-materializing sink, so the graph holds only the walk.
  static final String WALK = "simdjson-export-walk";
  // Ingest-only: borrowed JsonSession.parse straight into a JavaSink (nothing retained natively).
  static final String SESSION_JAVA = "simdjson-session-java";
  // Ingest-only: borrowed JsonSession.parse into a TruffleSink over the shared text arena (Task D2).
  static final String SESSION_TRUFFLE = "simdjson-session-truffle";
  // Ingest-only: JsonSession.decode and close with no read at all, so the generic ingest cell's
  // native decode + publication + release is timed beside its ten reads (plan P0.3).
  static final String DECODE = "simdjson-generic-decode";
  // Ingest-only streams (Task F2): the 32 documents as one NDJSON buffer per operation. Gson splits
  // lines and parses each into a tree; the simdjson cells feed a JsonStream and export each
  // document into a JavaSink or read ten members of the lent root through interop.
  static final List<String> STREAMS =
      List.of("gson-stream-lines", "simdjson-stream-java", "simdjson-stream-interop");
  static final List<String> STAGES = List.of("ingest", "read-aot", "interpret", "peak");
  // Benchmark-only JVM JSON libraries on the generic workload (the JSON scoreboard; see
  // JsonCompetitors, which is initialized at run time). Tree engines have every stage; streaming
  // and single-buffer parsers measure ingest only.
  static final List<String> COMPETITORS =
      List.of(
          "jackson-tree",
          "jackson-stream",
          "fastjson2-tree",
          "dsljson-map",
          "jsoniter-any",
          "simdjson-java");
  static final List<String> COMPETITORS_INGEST_ONLY = List.of("jackson-stream", "simdjson-java");
  // Numeric-heavy fixture (beat-stock plan WS8; JsonFixture.numericDocument): canada-style GeoJSON
  // coordinate rings, ingest only. Native: session decode + six interop reads + close, and decode +
  // close with no read; Gson, Jackson and fastjson2 trees read the same members.
  static final List<String> NUMERIC =
      List.of(
          "gson-numeric",
          "simdjson-numeric-interop",
          "simdjson-numeric-decode",
          "jackson-numeric",
          "fastjson2-numeric",
          "fastjson2-numeric-double",
          "simdjson-numeric-all",
          "fastjson2-numeric-double-all",
          "jackson-numeric-all");

  /**
   * One competitor engine, created at run time by {@link JsonCompetitors#engine}. Compiled reads
   * call it through this interface: a static call into the run-time-initialized JsonCompetitors
   * would put a class-initialization check in the guest graph, which SVM runtime compilation
   * rejects (the whole read helper would then stay AOT code).
   */
  interface Competitor {
    long read(Object tree);

    long ingest(byte[] input) throws Exception;
  }

  /** Keeps a parsed tree reachable so the ingest stage cannot drop it. */
  static void retain(Object tree) {
    retained = tree;
  }

  public static void main(String[] args) throws Exception {
    if (args.length == 1 && args[0].equals("--smoke")) {
      for (String engine : SCALAR) for (String stage : STAGES) run(engine, stage, true, true);
      for (String engine : GENERIC) for (String stage : STAGES) run(engine, stage, true, true);
      run(WALK, "peak", true, true);
      run(SESSION_JAVA, "ingest", true, true);
      run(SESSION_TRUFFLE, "ingest", true, true);
      run(DECODE, "ingest", true, true);
      run(BORROWED, "ingest", true, true);
      run(VALIDATE, "ingest", true, true);
      run(PREPARED, "ingest", true, true);
      run(LENT, "ingest", true, true);
      for (String engine : STREAMS) run(engine, "ingest", true, true);
      for (String engine : NUMERIC) run(engine, "ingest", true, true);
      for (String engine : COMPETITORS) {
        if (!JsonCompetitors.available(engine)) {
          // simdjson-java in a -march=compatibility image (no 256-bit vector species).
          System.out.println("SKIP " + engine + ": unavailable in this image");
          continue;
        }
        for (String stage : STAGES)
          if (!COMPETITORS_INGEST_ONLY.contains(engine) || stage.equals("ingest")) run(engine, stage, true, true);
      }
      run("simdjson-typed-open", "ingest", true, true);
      run("simdjson-static-open", "ingest", true, true);
    } else if (args.length == 1 && args[0].equals("--member-controls-version")) {
      System.out.println("member-controls-v1");
    } else if (args.length == 1 && args[0].equals("--json-controls-version")) {
      System.out.println("json-controls-v1");
    } else if (args.length == 1 && args[0].equals("--mixed-plan-version")) {
      System.out.println("mixed-plan-v1");
    } else if (args.length == 1 && args[0].equals("--planned-reader-version")) {
      System.out.println("per-site-v1");
    } else if (args.length == 1 && args[0].equals("--static-plan-version")) {
      System.out.println("scalar-plan-v1");
    } else if (args.length == 1 && args[0].equals("--typed-smoke")) {
      for (String engine : STRUCTURAL) for (String stage : STAGES) run(engine, stage, true, true);
    } else if (args.length == 4 && args[2].equals("fixed")) {
      fixedBatches = Integer.parseInt(args[3]);
      if (fixedBatches <= 0) throw new IllegalArgumentException("Expected positive batch count");
      try {
        if (args[1].equals("plan-open")) planOpen(args[0]);
        else if (args[0].equals(PROJECTED_RUNTIME) && args[1].equals("ingest"))
          generic(args[0], args[1], false, false);
        else run(args[0], args[1], false, false);
      } finally {
        fixedBatches = 0;
      }
    } else if (args.length == 2 && args[0].equals("--available")) {
      // Exit status 0 when the engine can run here (json_measure.py asks before measuring).
      System.exit(!COMPETITORS.contains(args[1]) || JsonCompetitors.available(args[1]) ? 0 : 3);
    } else {
      if (args.length != 3) throw new IllegalArgumentException("engine stage time|memory");
      run(args[0], args[1], args[2].equals("memory"), false);
    }
  }

  private static void run(String engine, String stage, boolean memory, boolean smoke)
      throws Exception {
    if (STRUCTURAL.contains(engine)) {
      structural(engine, stage, memory, smoke);
      return;
    }
    if (NUMERIC.contains(engine)) {
      numeric(engine, stage, memory, smoke);
      return;
    }
    if (GENERIC.contains(genericBase(engine))
        || engine.equals(WALK)
        || engine.equals(SESSION_JAVA)
        || engine.equals(SESSION_TRUFFLE)
        || engine.equals(DECODE)
        || engine.equals(PREPARED)
        || engine.equals(LENT)
        || engine.equals(VALIDATE)
        || engine.equals(BORROWED)
        || STREAMS.contains(engine)
        || COMPETITORS.contains(engine)) {
      generic(engine, stage, memory, smoke);
      return;
    }
    boolean specialized = engine.equals("simdjson-specialized");
    boolean prepared = engine.equals("simdjson-static") || engine.equals("simdjson-static-open");
    boolean perDocument = engine.equals("simdjson-static-open") || engine.equals("simdjson-typed-open");
    if (perDocument && !stage.equals("ingest")) throw new IllegalArgumentException(stage);
    boolean nativeEngine = engine.equals("simdjson-typed") || specialized || prepared || perDocument;
    if (!nativeEngine && !engine.equals("gson-stream"))
      throw new IllegalArgumentException("engine");
    if (!Arrays.asList("ingest", "read-aot", "interpret", "peak").contains(stage))
      throw new IllegalArgumentException("stage");
    boolean peak = stage.equals("peak"), ingest = stage.equals("ingest");
    boolean guest = peak || stage.equals("interpret");
    // Both plan lifetimes use the same generated field definitions, inputs and read loop.
    var schema = ScalarPlanLayout.r0();
    try (var context = context(peak);
        var plan = prepared ? ScalarPlan.PLAN.bind() : JsonPlan.compile(schema)) {
      context.initialize("td-compare");
      context.enter();
      Object[] rows = new Object[ROWS];
      try {
        byte[][] inputs = new byte[ROWS][];
        long expected = 0;
        for (int i = 0; i < ROWS; i++) {
          long n = 1000 + 7 * i;
          double d = i + 0.5;
          boolean b = (i & 1) == 0;
          String json =
              i % 2 == 0
                  ? "{\"n\":" + n + ",\"d\":" + d + ",\"b\":" + b + "}"
                  : "{\"b\":" + b + ",\"n\":" + n + ",\"d\":" + d + "}";
          inputs[i] = json.getBytes(StandardCharsets.UTF_8);
          rows[i] = nativeEngine ? plan.decode(inputs[i]) : parse(inputs[i]);
          expected += n + (long) d + (b ? 1 : 0);
        }
        var root = new Reads(nativeEngine, specialized, schema);
        var target = (OptimizedCallTarget) root.getCallTarget();
        Operation operation =
            rotation -> {
              if (!ingest)
                return guest
                    ? ((Long) target.call(rows, rotation)) & ~COMPILED_READ
                    : root.read(rows, rotation);
              long sum = 0;
              for (int i = 0; i < ROWS; i++) {
                byte[] input = inputs[(i + rotation) & (ROWS - 1)];
                if (perDocument) {
                  try (var fresh = prepared ? ScalarPlan.PLAN.bind() : JsonPlan.compile(schema);
                      var record = fresh.decode(input)) {
                    retained = record;
                    sum += root.nativeValue(record);
                  }
                } else if (nativeEngine) {
                  try (var record = plan.decode(input)) {
                    retained = record;
                    sum += root.nativeValue(record);
                  }
                } else {
                  var record = parse(input);
                  retained = record;
                  sum += stockRead(record);
                }
              }
              return sum;
            };
        sample("json-scalar", engine, stage, memory, smoke, target, rows, operation, expected);
      } finally {
        for (Object row : rows) if (row instanceof TypedRecord record) record.close();
        context.leave();
      }
    }
  }

  private static Field recordField(String name, String type) {
    return new Field(name, Field.Kind.RECORD, false, false,
        Constraints.NONE.withRecordType(type));
  }

  private static Field arrayField(String name, Field element) {
    return new Field(name, Field.Kind.ARRAY, false, false,
        Constraints.NONE.withElement(element));
  }

  private static String pointJson(int n, boolean escaped, boolean reverse) {
    String x = (escaped ? "\"\\u0078\":" : "\"x\":") + n;
    String d = "\"d\":" + n + ".5";
    String tag = "\"tag\":" + (escaped ? "\"\\u4e2d\\n\"" : "\"ab\"");
    String meta = "\"meta\":{\"active\":" + ((n & 1) == 0) + "}";
    return reverse ? "{" + meta + "," + tag + "," + d + "," + x + "}"
        : "{" + x + "," + d + "," + tag + "," + meta + "}";
  }

  private static long pointChecksum(int n) {
    return 2L * n + 2 + ((n & 1) == 0 ? 1 : 0);
  }

  /** Durable typed decode and complete public reads, with no producer-specific shortcut. */
  private static void structural(String engine, String stage, boolean memory, boolean smoke)
      throws Exception {
    if (!STAGES.contains(stage)) throw new IllegalArgumentException("stage");
    int mode = STRUCTURAL.indexOf(engine);
    boolean peak = stage.equals("peak"), ingest = stage.equals("ingest");
    boolean guest = peak || stage.equals("interpret");
    var meta = new Schema("Meta", List.of(new Field("active", Field.Kind.BOOLEAN, false, false)));
    var point = new Schema("Point", List.of(Field.requiredLong("x"),
        new Field("d", Field.Kind.FLOAT64, false, false),
        new Field("tag", Field.Kind.STRING, false, false), recordField("meta", "Meta")));
    var schema = Schema.of(Field.requiredLong("id"), recordField("head", "Point"),
        arrayField("items", recordField("item", "Point")),
        arrayField("values", Field.requiredLong("value")));
    try (var context = context(peak);
        var plan = JsonPlan.compile(schema, Map.of("Point", point, "Meta", meta))) {
      context.initialize("td-compare");
      context.enter();
      Object[] rows = new Object[ROWS];
      try {
        byte[][] inputs = new byte[ROWS][];
        long expected = 0;
        for (int i = 0; i < ROWS; i++) {
          int count = mode == 0 ? 0 : mode == 1 ? 16 : mode == 2 ? 4 : i % 9;
          boolean escaped = mode >= 2 && (i & 1) == 1;
          StringBuilder items = new StringBuilder("[");
          StringBuilder values = new StringBuilder("[");
          long checksum = i + pointChecksum(100 + i);
          for (int j = 0; j < count; j++) {
            if (j != 0) { items.append(','); values.append(','); }
            int n = 1000 + i * 17 + j;
            items.append(pointJson(n, escaped, mode >= 2 && (j & 1) == 1));
            values.append(j - i);
            checksum += pointChecksum(n) + j - i;
          }
          items.append(']'); values.append(']');
          String head = "\"head\":" + pointJson(100 + i, escaped, mode >= 2);
          String json = mode >= 2 && (i & 1) == 1
              ? "{\"values\":" + values + ",\"items\":" + items + "," + head + ",\"id\":" + i + "}"
              : "{\"id\":" + i + "," + head + ",\"items\":" + items + ",\"values\":" + values + "}";
          inputs[i] = json.getBytes(StandardCharsets.UTF_8);
          rows[i] = plan.decode(inputs[i]);
          if (StructuralReads.value((TypedRecord) rows[i]) != checksum)
            throw new AssertionError("Nested fixture values");
          expected += checksum;
        }
        var root = new StructuralReads(engine);
        var target = (OptimizedCallTarget) root.getCallTarget();
        Operation operation = rotation -> {
          if (!ingest) return guest
              ? ((Long) target.call(rows, rotation)) & ~COMPILED_READ : root.read(rows, rotation);
          long sum = 0;
          for (int i = 0; i < ROWS; i++) {
            try (var row = plan.decode(inputs[(i + rotation) & (ROWS - 1)])) {
              retained = row;
              sum += StructuralReads.value(row);
            }
          }
          return sum;
        };
        sample("json-typed-" + engine.substring("simdjson-typed-".length()), engine, stage,
            memory, smoke, target, rows, operation, expected);
      } finally {
        for (Object row : rows) if (row instanceof TypedRecord record) record.close();
        context.leave();
      }
    }
  }

  private static final class StructuralReads extends RootNode {
    private final String name;
    StructuralReads(String name) { super(ComparisonLanguage.current()); this.name = name; }
    @Override @com.oracle.truffle.api.CompilerDirectives.TruffleBoundary public String getName() { return "StructuralReads[" + name + "]"; }
    @Override public Object execute(VirtualFrame frame) {
      return read((Object[]) frame.getArguments()[0], (Integer) frame.getArguments()[1]);
    }
    private static long point(TypedRecord row) {
      return row.longValue(0) + (long) row.doubleValue(1) + row.stringValue(2).length()
          + (row.record(3).booleanValue(0) ? 1 : 0);
    }
    static long value(TypedRecord row) {
      long sum = row.longValue(0) + point(row.record(1));
      var items = row.array(2);
      for (int i = 0; i < items.size(); i++) sum += point(items.record(i));
      var values = row.array(3);
      for (int i = 0; i < values.size(); i++) sum += values.longValue(i);
      return sum;
    }
    long read(Object[] rows, int rotation) {
      long sum = 0;
      for (int i = 0; i < ROWS; i++) sum += value((TypedRecord) rows[(i + rotation) & (ROWS - 1)]);
      return sum | (CompilerDirectives.inCompiledCode() ? COMPILED_READ : 0);
    }
  }

  // Explicit controls keep the historical reader available on the same image.
  private static String genericBase(String engine) {
    return switch (engine) {
      case "simdjson-generic-static-shared", "simdjson-generic-static-split1", "simdjson-generic-static-split3" ->
          "simdjson-generic-static";
      case "simdjson-generic-runtime-plan-shared", "simdjson-generic-runtime-plan-split1",
          "simdjson-generic-runtime-plan-split3" ->
          "simdjson-generic-runtime-plan";
      case "simdjson-generic-interop-split1", "simdjson-generic-interop-split3" ->
          "simdjson-generic-interop";
      default -> engine;
    };
  }

  private static JsonFixture.MixedReader mixedReader(String engine) {
    // One value library per expression keeps unrelated receivers out of each other's cache.
    // Untyped tape, scoped guest text and the other consumers keep their original controls.
    return switch (engine) {
      case "simdjson-generic-static", "simdjson-generic-runtime-plan", "plan-open",
          "simdjson-generic-static-split1", "simdjson-generic-runtime-plan-split1",
          "simdjson-generic-interop-split1" -> new JsonFixture.SplitInteropReader(1);
      case "simdjson-generic-static-split3", "simdjson-generic-runtime-plan-split3",
          "simdjson-generic-interop-split3" -> new JsonFixture.SplitInteropReader(3);
      default -> new JsonFixture.InteropReader();
    };
  }

  private static JsonPlan mixedPlan(String engine) {
    return switch (engine) {
      case "simdjson-generic-static", GUEST, PROJECTED, PROJECTED_HOST -> MixedJsonPlan.PLAN.bind();
      case "simdjson-generic-runtime-plan", PROJECTED_RUNTIME -> MixedJsonPlanLayout.create().bind();
      default -> throw new IllegalArgumentException(engine);
    };
  }

  /** Reopen the plan per document, keeping the context and adopted interop reader warm. */
  private static void planOpen(String engine) throws Exception {
    if (!engine.equals("simdjson-generic-static") && !engine.equals("simdjson-generic-runtime-plan"))
      throw new IllegalArgumentException(engine);
    byte[] input = JsonFixture.document(0);
    long expected = JsonFixture.checksum(0);
    try (var context = context(false)) {
      context.initialize("td-compare");
      context.enter();
      try {
        // Use the same interop nodes as planned ingestion, without retaining a bound plan.
        var root = new GenericReads("plan-open", GenericReads.PLANNED, null);
        root.getCallTarget();
        FixedWork.measure(
            "json-generic-plan-open", engine, fixedBatches, 1, expected,
            count -> {
              long sum = 0;
              for (int i = 0; i < count; i++) {
                try (var plan = mixedPlan(engine); var record = plan.decode(input)) {
                  retained = record;
                  sum += root.reader.read(TruffleData.guest(record));
                }
              }
              if (sum != expected * count) throw new AssertionError("Plan checksum");
              sink = sum;
            });
      } finally {
        context.leave();
      }
    }
  }

  /** Mixed generic documents: decode, export, interop reads and snapshots against Gson trees. */
  private static void generic(String engine, String stage, boolean memory, boolean smoke)
      throws Exception {
    if (!STAGES.contains(stage)) throw new IllegalArgumentException("stage");
    boolean peak = stage.equals("peak"), ingest = stage.equals("ingest");
    boolean guest = peak || stage.equals("interpret");
    String base = genericBase(engine);
    int mode = switch (base) {
      case WALK -> GenericReads.WALK;
      case SESSION_JAVA -> GenericReads.SESSION_JAVA;
      case SESSION_TRUFFLE -> GenericReads.SESSION_TRUFFLE;
      case DECODE -> GenericReads.DECODE;
      case BORROWED, LENT -> GenericReads.BORROWED;
      case PREPARED -> GenericReads.PREPARED;
      case VALIDATE -> GenericReads.VALIDATE;
      case "simdjson-generic-static", "simdjson-generic-runtime-plan", GUEST, PROJECTED,
          PROJECTED_HOST, PROJECTED_RUNTIME ->
          GenericReads.PLANNED;
      default -> STREAMS.contains(engine)
          ? GenericReads.STREAM_GSON + STREAMS.indexOf(engine)
          : COMPETITORS.contains(engine) ? GenericReads.COMPETITOR : GENERIC.indexOf(base);
    };
    if (mode < 0) throw new IllegalArgumentException("engine");
    boolean streaming = mode >= GenericReads.STREAM_GSON && mode <= GenericReads.STREAM_INTEROP;
    boolean ingestOnly =
        mode == GenericReads.SESSION_JAVA
            || mode == GenericReads.SESSION_TRUFFLE
            || mode == GenericReads.DECODE
            || mode == GenericReads.BORROWED
            || mode == GenericReads.PREPARED
            || mode == GenericReads.VALIDATE
            || streaming
            || COMPETITORS_INGEST_ONLY.contains(engine);
    if (ingestOnly && !ingest) throw new IllegalArgumentException(engine + " measures ingest only");
    boolean foreign = mode == GenericReads.GSON || mode == GenericReads.STREAM_GSON || mode == GenericReads.COMPETITOR;
    try (var context = context(peak)) {
      context.initialize("td-compare");
      context.enter();
      List<AutoCloseable> messages = new ArrayList<>();
      // Every simdjson ingest decodes through one explicit session, the documented decode path.
      var root =
          new GenericReads(
              engine,
              mode,
              foreign || mode == GenericReads.PLANNED ? null : JsonSession.open());
      try {
        byte[][] inputs = new byte[ROWS][];
        Object[] rows = new Object[ROWS];
        long expected = 0;
        for (int i = 0; i < ROWS; i++) {
          inputs[i] = JsonFixture.document(i);
          // Decode-only reads nothing: its checksum is one per successfully decoded document.
          expected += mode == GenericReads.WALK ? JsonFixture.walkChecksum(i)
              : mode == GenericReads.DECODE || mode == GenericReads.VALIDATE
                  ? 1 : JsonFixture.checksum(i);
          if (mode == GenericReads.COMPETITOR && !ingestOnly) {
            rows[i] = JsonCompetitors.parse(engine, inputs[i]);
          } else if (ingestOnly || mode == GenericReads.GSON || mode == GenericReads.COMPETITOR) {
            // Ingest-only rows exist for the shared sampler and are never consumed.
            rows[i] = JsonFixture.gsonParse(inputs[i]);
          } else if (mode == GenericReads.PLANNED) {
            var record = Objects.requireNonNull(root.typedPlan).decode(inputs[i]);
            messages.add(record);
            rows[i] =
                root.projection != null
                    ? record
                    : root.guestView ? TruffleTape.guestView(record) : TruffleData.guest(record);
          } else if (mode == GenericReads.SNAPSHOT) {
            try (JsonMessage message = JsonSvm.decode(inputs[i])) {
              rows[i] = TruffleTape.guest(message.snapshot().root());
            }
          } else {
            JsonMessage message = JsonSvm.decode(inputs[i]);
            messages.add(message);
            rows[i] =
                (mode == GenericReads.JAVA || mode == GenericReads.WALK)
                    ? message.root()
                    : TruffleTape.guest(message.root());
          }
        }
        var target = (OptimizedCallTarget) root.getCallTarget();
        Operation operation =
            rotation -> {
              if (!ingest)
                return guest
                    ? ((Long) target.call(rows, rotation)) & ~COMPILED_READ
                    : root.read(rows, rotation);
              if (streaming) return root.ingestStream();
              long sum = 0;
              for (int i = 0; i < ROWS; i++) sum += root.ingest(inputs[(i + rotation) & (ROWS - 1)]);
              return sum;
            };
        sample("json-generic", engine, stage, memory, smoke, target, rows, operation, expected);
      } finally {
        for (var message : messages) message.close();
        root.close();
        context.leave();
      }
    }
  }

  /**
   * Numeric-heavy documents (WS8). Separate the historical endpoint reads, a full binary64
   * coordinate scan and the decode-only control. Each workload checks its own expected sum.
   */
  private static void numeric(String engine, String stage, boolean memory, boolean smoke)
      throws Exception {
    if (!stage.equals("ingest")) throw new IllegalArgumentException(engine + " measures ingest only");
    boolean all = engine.endsWith("-all");
    int mode = engine.equals("simdjson-numeric-all") ? NumericReads.INTEROP : NUMERIC.indexOf(engine);
    boolean nativeEngine = mode == NumericReads.INTEROP || mode == NumericReads.DECODE;
    try (var context = context(false)) {
      context.initialize("td-compare");
      context.enter();
      var root = new NumericReads(engine, mode, nativeEngine ? JsonSession.open() : null);
      try {
        byte[][] inputs = new byte[ROWS][];
        Object[] rows = new Object[ROWS];
        long expected = 0;
        for (int i = 0; i < ROWS; i++) {
          inputs[i] = JsonFixture.numericDocument(i);
          // Decode-only reads nothing: its checksum is one per successfully decoded document.
          expected += mode == NumericReads.DECODE ? 1
              : all ? JsonFixture.numericAllChecksum(i) : JsonFixture.numericChecksum(i);
          // Rows exist for the shared sampler only; nothing is read after ingest.
          rows[i] = inputs[i];
        }
        var target = (OptimizedCallTarget) root.getCallTarget();
        Operation operation =
            rotation -> {
              long sum = 0;
              for (int i = 0; i < ROWS; i++) sum += root.ingest(inputs[(i + rotation) & (ROWS - 1)]);
              return sum;
            };
        sample(all ? "json-numeric-all" : "json-numeric", engine, stage, memory, smoke, target,
            rows, operation, expected);
      } finally {
        root.close();
        context.leave();
      }
    }
  }

  /** The numeric fixture's per-document ingest; a root node only for the shared tier checks. */
  private static final class NumericReads extends RootNode {
    // First three entries in NUMERIC. The full scan also uses INTEROP.
    private final boolean all;
    static final int GSON = 0, INTEROP = 1, DECODE = 2;
    private final String name;
    private final int mode;
    private final @Nullable JsonSession session;
    private final @Nullable Competitor competitor;
    @Child private JsonFixture.NumericInteropReader reader = new JsonFixture.NumericInteropReader();

    // A constructor is not partially evaluated (trufflecheck counts every Node method as compiled).
    @SuppressWarnings("TruffleMissingBoundary")
    NumericReads(String engine, int mode, @Nullable JsonSession session) {
      super(ComparisonLanguage.current());
      this.name = "NumericReads[" + engine + "]";
      this.all = engine.endsWith("-all");
      this.mode = mode;
      this.session = session;
      this.competitor = mode > DECODE ? JsonCompetitors.numeric(engine) : null;
    }

    @Override
    public String getName() {
      return name;
    }

    @Override
    public String toString() {
      return name;
    }

    @Override
    public Object execute(VirtualFrame frame) {
      // Never called: numeric cells are ingest-only (a constant message keeps the graph clean).
      throw CompilerDirectives.shouldNotReachHere("numeric engines measure ingest only");
    }

    long ingest(byte[] input) throws Exception {
      if (competitor != null) return competitor.ingest(input);
      if (mode == GSON) {
        Object tree = JsonFixture.gsonParse(input);
        retained = tree;
        return JsonFixture.gsonNumericRead(tree);
      }
      JsonMessage message = Objects.requireNonNull(session).decode(input);
      try {
        if (mode == DECODE) return 1;
        retained = message;
        Object guest = TruffleTape.guest(message.root());
        return all ? reader.readAll(guest) : reader.read(guest);
      } finally {
        message.close();
      }
    }

    void close() {
      if (session != null) session.close();
    }
  }

  private static Context context(boolean peak) {
    return Context.newBuilder("td-compare")
        .allowExperimentalOptions(true)
        .option("engine.Compilation", Boolean.toString(peak))
        .option("engine.BackgroundCompilation", "false")
        .option("engine.CompilationFailureAction", "Throw")
        .option("compiler.TreatPerformanceWarningsAsErrors", "all")
        .option("compiler.MaximumGraalGraphSize", "10000")
        .build();
  }

  /** Calibrates the allocation counter, reaches the stage's tier, then prints three samples. */
  private static void sample(
      String workload,
      String engine,
      String stage,
      boolean memory,
      boolean smoke,
      OptimizedCallTarget target,
      Object[] rows,
      Operation operation,
      long expected)
      throws Exception {
    boolean peak = stage.equals("peak"), ingest = stage.equals("ingest");
    ThreadMXBean counter = (ThreadMXBean) ManagementFactory.getThreadMXBean();
    if (!counter.isThreadAllocatedMemorySupported())
      throw new AssertionError("Allocation counter required");
    counter.setThreadAllocatedMemoryEnabled(true);
    long thread = Thread.currentThread().threadId();
    long calibration = counter.getThreadAllocatedBytes(thread);
    retained = new byte[1 << 20];
    if (calibration < 0 || counter.getThreadAllocatedBytes(thread) - calibration < 1 << 20)
      throw new AssertionError("Allocation calibration");
    if (peak) {
      for (int attempt = 0; attempt < 8; attempt++) {
        measure(operation, 1024, expected);
        target.compile(true);
        target.waitForCompilation();
        measure(operation, 1024, expected);
        if (target.isValidLastTier()) break;
      }
    }
    tier(target, peak, rows);
    if (fixedBatches > 0) {
      FixedWork.measure(
          workload + "-" + stage, engine, fixedBatches, ROWS, expected,
          count -> measure(operation, count, expected));
      tier(target, peak, rows);
      return;
    }
    int batch = ingest ? 8 : 128;
    long until = System.nanoTime() + (smoke ? 1_000_000 : 100_000_000);
    do {
      measure(operation, batch, expected);
    } while (System.nanoTime() < until);
    beforeSamples.run();
    double[] samples = new double[3];
    for (int s = 0; s < samples.length; s++) {
      tier(target, peak, rows);
      if (memory) {
        long before = counter.getThreadAllocatedBytes(thread);
        measure(operation, batch, expected);
        samples[s] = (counter.getThreadAllocatedBytes(thread) - before) / (double) (batch * ROWS);
      } else {
        long start = System.nanoTime(), elapsed, count = 0;
        do {
          measure(operation, batch, expected);
          count += batch;
          elapsed = System.nanoTime() - start;
        } while (elapsed < sampleNanos);
        samples[s] = elapsed / (double) (count * ROWS);
      }
      tier(target, peak, rows);
    }
    System.out.printf(
        Locale.ROOT,
        "{\"workload\":\"%s\",\"engine\":\"%s\",\"stage\":\"%s\",\"runtime\":\"svm\",\"guest_compiled\":%s,\"checksum\":%d,\"rows\":32,\"%s\":%s}%n",
        workload,
        engine,
        stage,
        peak,
        expected,
        memory ? "allocated_bytes_per_row" : "ns_per_row",
        Arrays.toString(samples));
  }

  private interface Operation {
    long run(int rotation) throws Exception;
  }

  private static void measure(Operation operation, int count, long expected) throws Exception {
    long sum = 0;
    for (int i = 0; i < count; i++) sum += operation.run(i);
    if (sum != expected * count) throw new AssertionError("Checksum");
    sink = sum;
  }

  private static void tier(OptimizedCallTarget target, boolean peak, Object[] rows) {
    if (peak ? !target.isValidLastTier() : target.isValid())
      throw new AssertionError("Execution tier");
    if (peak && (((Long) target.call(rows, 0)) & COMPILED_READ) == 0)
      throw new AssertionError("Read helper did not execute as compiled guest code");
  }

  private static long nativeRead(TypedRecord r) {
    return r.longValue(0) + (long) r.doubleValue(1) + (r.booleanValue(2) ? 1 : 0);
  }

  private static long stockRead(Stock r) {
    return r.n() + (long) r.d() + (r.b() ? 1 : 0);
  }

  private static final class Reads extends RootNode {
    private final boolean nativeEngine;

    private final boolean specialized;
    private final TypedAccess n, d, b;

    Reads(boolean nativeEngine, boolean specialized, Schema schema) {
      super(ComparisonLanguage.current());
      this.nativeEngine = nativeEngine;
      this.specialized = specialized;
      n = new TypedAccess(schema, 0);
      d = new TypedAccess(schema, 1);
      b = new TypedAccess(schema, 2);
    }

    @Override
    public Object execute(VirtualFrame frame) {
      return read((Object[]) frame.getArguments()[0], (Integer) frame.getArguments()[1]);
    }

    long nativeValue(TypedRecord row) {
      return specialized
          ? n.longValue(row) + (long) d.doubleValue(row) + (b.booleanValue(row) ? 1 : 0)
          : nativeRead(row);
    }

    long read(Object[] rows, int rotation) {
      long sum = 0;
      for (int i = 0; i < ROWS; i++) {
        Object row = rows[(i + rotation) & (ROWS - 1)];
        sum += nativeEngine ? nativeValue((TypedRecord) row) : stockRead((Stock) row);
      }
      return sum | (CompilerDirectives.inCompiledCode() ? COMPILED_READ : 0);
    }
  }

  /** Same selected fields as the interop checksum. Both nested paths use the validated rank API. */
  private static final class MemberReads {
    private final TapeMember id = new TapeMember("id"), price = new TapeMember("price"),
        active = new TapeMember("active"), w = new TapeMember("dims", "w"),
        h = new TapeMember("dims", "h"), tags = new TapeMember("tags"),
        scores = new TapeMember("scores"), note = new TapeMember("note"),
        parent = new TapeMember("parent");

    long read(TapeValue root) {
      return id.longValue(root) + (long) price.doubleValue(root) + (active.booleanValue(root) ? 1 : 0)
          + w.longValue(root) + (long) h.doubleValue(root) + tags.size(root) + scores.size(root)
          + (note.kind(root) == TapeValue.Kind.STRING ? 1 : 0)
          + (parent.kind(root) == TapeValue.Kind.NULL ? 1 : 0);
    }
  }

  /** Resolve the projection once from the same plan as the measured records. */
  private static final class MixedProjection {
    private final TypedAccess id, price, active, w, h;
    private final TypedAccess.Metadata tags, scores, note, parent;

    static final MixedProjection STATIC =
        new MixedProjection(MixedJsonPlan.PLAN.rootSchema(), MixedJsonPlan.PLAN.recordTypes());

    MixedProjection(Schema schema, Map<String, Schema> types) {
      int dims = schema.indexOf("dims");
      Schema child = Objects.requireNonNull(types.get(schema.field(dims).constraints().recordType()));
      id = new TypedAccess(schema, schema.indexOf("id"));
      price = new TypedAccess(schema, schema.indexOf("price"));
      active = new TypedAccess(schema, schema.indexOf("active"));
      w = new TypedAccess(schema, types, dims, child.indexOf("w"));
      h = new TypedAccess(schema, types, dims, child.indexOf("h"));
      tags = new TypedAccess.Metadata(schema, schema.indexOf("tags"));
      scores = new TypedAccess.Metadata(schema, schema.indexOf("scores"));
      note = new TypedAccess.Metadata(schema, schema.indexOf("note"));
      parent = new TypedAccess.Metadata(schema, schema.indexOf("parent"));
    }

    static MixedProjection resolve(JsonPlan plan) {
      try (var sample = plan.decode(JsonFixture.document(0))) {
        Schema schema = sample.schema();
        Schema child = sample.record(schema.indexOf("dims")).schema();
        return new MixedProjection(schema, Map.of(Objects.requireNonNull(child.typeName()), child));
      }
    }

    @CompilerDirectives.TruffleBoundary
    static long readHost(TypedRecord row) {
      return STATIC.read(row);
    }

    long read(TypedRecord row) {
      return id.longValue(row) + (long) price.doubleValue(row) + (active.booleanValue(row) ? 1 : 0)
          + w.longValue(row) + (long) h.doubleValue(row)
          + tags.arraySize(row) + scores.arraySize(row)
          + (note.isString(row) ? 1 : 0) + (parent.isNull(row) ? 1 : 0);
    }
  }

  /**
   * Generic retained reads. Every engine consumes the same members per document; the guest loop is
   * the measured read for interpret and peak, and the same method runs directly for read-aot.
   */
  private static final class GenericReads extends RootNode {
    static final int GSON = 0, JAVA = 1, INTEROP = 2, SNAPSHOT = 3, WALK = 4, SESSION_JAVA = 5;
    static final int SESSION_TRUFFLE = 6;
    // STREAMS order: gson-stream-lines, simdjson-stream-java, simdjson-stream-interop.
    static final int STREAM_GSON = 7, STREAM_JAVA = 8, STREAM_INTEROP = 9;
    // A JsonCompetitors engine, named by `engine`.
    static final int COMPETITOR = 10;
    // Session decode and close, no read (P0.3 timing split).
    static final int DECODE = 11, PLANNED = 12, BORROWED = 13, VALIDATE = 14;
    static final int PREPARED = 15;
    private final @Nullable MemberReads prepared;
    private final boolean hostProjection;
    private final boolean guestView;
    private final @Nullable MixedProjection projection;
    private static final byte[] NDJSON = JsonFixture.ndjson(ROWS);
    private final @Nullable JsonStream stream;
    private final String name;
    private final @Nullable Competitor competitor;
    private final int mode;
    private final @Nullable JsonSession session;
    private final @Nullable JsonPlan typedPlan;
    private final JsonFixture.CountingSink counting = new JsonFixture.CountingSink();
    // Member names repeat across documents: JavaSink cells share one key cache (Task D1).
    private final JavaSink.KeyCache keys = new JavaSink.KeyCache();
    private final TruffleSink.KeyCache truffleKeys = new TruffleSink.KeyCache();
    @Child private JsonFixture.MixedReader reader;
    @Child private TapeExportNode export = TapeExportNode.create();

    // A constructor is not partially evaluated (trufflecheck counts every Node method as compiled).
    @SuppressWarnings("TruffleMissingBoundary")
    GenericReads(String engine, int mode, @Nullable JsonSession session) {
      super(ComparisonLanguage.current());
      this.name = "GenericReads[" + engine + "]";
      String base = genericBase(engine);
      reader = mixedReader(engine);
      typedPlan = mode == PLANNED && !engine.equals("plan-open") ? mixedPlan(base) : null;
      prepared = mode == PREPARED || engine.equals(LENT) ? new MemberReads() : null;
      guestView = engine.equals(GUEST);
      hostProjection = engine.equals(PROJECTED_HOST);
      projection = hostProjection || engine.equals(PROJECTED) ? MixedProjection.STATIC
          : engine.equals(PROJECTED_RUNTIME)
              ? MixedProjection.resolve(Objects.requireNonNull(typedPlan)) : null;
      this.competitor = mode == COMPETITOR ? JsonCompetitors.engine(engine) : null;
      this.mode = mode;
      this.session = session;
      this.stream =
          mode == STREAM_JAVA || mode == STREAM_INTEROP
              ? Objects.requireNonNull(session).stream(JsonStreamOptions.DEFAULT)
              : null;
    }

    /**
     * One NDJSON buffer of the 32 documents per operation: split and parse each line (Gson), or feed
     * the stream and consume each document as it is decoded. The stream is never finished: every
     * line ends with a newline after a container, so each document is complete when fed.
     */
    long ingestStream() {
      byte[] input = NDJSON;
      long sum = 0;
      if (mode == STREAM_GSON) {
        int start = 0;
        for (int i = 0; i < input.length; i++) {
          if (input[i] != '\n') continue;
          Object tree = JsonFixture.gsonParse(input, start, i - start);
          retained = tree;
          sum += JsonFixture.gsonRead(tree);
          start = i + 1;
        }
        return sum;
      }
      JsonStream open = Objects.requireNonNull(stream);
      int at = 0;
      while (at < input.length) {
        at += open.feed(input, at, input.length - at);
        if (mode == STREAM_JAVA) {
          while (true) {
            JavaSink sink = new JavaSink(keys);
            if (!open.next(sink)) break;
            Object tree = Objects.requireNonNull(sink.result());
            retained = tree;
            sum += JsonFixture.javaRead(tree);
          }
        } else {
          Object root;
          while ((root = TruffleTape.next(open)) != null) sum += reader.read(root);
        }
      }
      return sum;
    }

    void close() {
      if (typedPlan != null) typedPlan.close();
      if (session != null) session.close();
    }

    @Override
    public String getName() {
      return name;
    }

    @Override
    public String toString() {
      return name;
    }

    @Override
    public Object execute(VirtualFrame frame) {
      return read((Object[]) frame.getArguments()[0], (Integer) frame.getArguments()[1]);
    }

    long read(Object[] rows, int rotation) {
      long sum = 0;
      for (int i = 0; i < ROWS; i++) sum += value(rows[(i + rotation) & (ROWS - 1)]);
      return sum | (CompilerDirectives.inCompiledCode() ? COMPILED_READ : 0);
    }

    /** One retained document: a Gson tree, or the root view of a message or snapshot. */
    private long value(Object doc) {
      switch (mode) {
        case GSON:
          return JsonFixture.gsonRead(doc);
        case COMPETITOR:
          return Objects.requireNonNull(competitor).read(doc);
        case JAVA:
          {
            // Export the retained index into fresh host objects, as a JSON.parse sink would.
            JavaSink sink = new JavaSink(keys);
            export.execute((TapeValue) doc, sink);
            return JsonFixture.javaRead(Objects.requireNonNull(sink.result()));
          }
        case WALK:
          counting.sum = 0;
          export.execute((TapeValue) doc, counting);
          return counting.sum;
        case PLANNED:
          if (projection != null) {
            // Keep warmup small. Specialize the static projection in the last tier only.
            if (hostProjection || (projection == MixedProjection.STATIC
                && CompilerDirectives.inCompiledCode() && CompilerDirectives.hasNextTier()))
              return MixedProjection.readHost((TypedRecord) doc);
            return projection.read((TypedRecord) doc);
          }
          return reader.read(doc);
        default:
          return reader.read(doc);
      }
    }

    /** Parse or decode one document, consume it like {@link #value}, and release native storage. */
    long ingest(byte[] input) throws Exception {
      if (mode == COMPETITOR) return Objects.requireNonNull(competitor).ingest(input);
      if (mode == GSON) {
        Object tree = JsonFixture.gsonParse(input);
        retained = tree;
        return JsonFixture.gsonRead(tree);
      }
      if (mode == PLANNED) {
        try (var record = Objects.requireNonNull(typedPlan).decode(input)) {
          retained = record;
          return value(
              projection != null
                  ? record
                  : guestView ? TruffleTape.guestView(record) : TruffleData.guest(record));
        }
      }
      JsonSession session = Objects.requireNonNull(this.session);
      if (mode == VALIDATE) {
        session.validate(input);
        return 1;
      }
      if (mode == BORROWED) {
        if (prepared != null) return session.with(input, prepared::read);
        return session.with(input, r -> reader.read(TruffleTape.guest(r)));
      }
      if (mode == SESSION_TRUFFLE) {
        TruffleSink sink = new TruffleSink(truffleKeys);
        session.parse(input, sink);
        Object tree = Objects.requireNonNull(sink.result());
        retained = tree;
        return JsonFixture.truffleRead(tree);
      }
      if (mode == SESSION_JAVA) {
        JavaSink sink = new JavaSink(keys);
        session.parse(input, sink);
        Object tree = Objects.requireNonNull(sink.result());
        retained = tree;
        return JsonFixture.javaRead(tree);
      }
      JsonMessage message = session.decode(input);
      if (mode == DECODE) {
        message.close();
        return 1;
      }
      if (mode == SNAPSHOT) {
        TapeSnapshot snapshot;
        try {
          snapshot = message.snapshot();
        } finally {
          message.close();
        }
        retained = snapshot;
        return reader.read(TruffleTape.guest(snapshot.root()));
      }
      try {
        switch (mode) {
          case JAVA:
            {
              JavaSink sink = new JavaSink(keys);
              message.export(sink);
              Object tree = Objects.requireNonNull(sink.result());
              retained = tree;
              return JsonFixture.javaRead(tree);
            }
          case PREPARED:
            retained = message;
            return Objects.requireNonNull(prepared).read(message.root());
          case WALK:
            counting.sum = 0;
            message.export(counting);
            return counting.sum;
          default:
            retained = message;
            return reader.read(TruffleTape.guest(message.root()));
        }
      } finally {
        message.close();
      }
    }
  }
}
