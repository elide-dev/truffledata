package dev.elide.truffledata.comparison;

import com.google.protobuf.SourceContext;
import com.google.protobuf.Syntax;
import com.google.protobuf.Type;
import com.oracle.truffle.api.CompilerDirectives;
import com.oracle.truffle.api.CompilerDirectives.TruffleBoundary;
import com.oracle.truffle.api.dsl.Bind;
import com.oracle.truffle.api.dsl.Cached;
import com.oracle.truffle.api.dsl.GenerateInline;
import com.oracle.truffle.api.dsl.Specialization;
import com.oracle.truffle.api.frame.VirtualFrame;
import com.oracle.truffle.api.interop.InteropLibrary;
import com.oracle.truffle.api.nodes.Node;
import com.oracle.truffle.api.nodes.NodeUtil;
import com.oracle.truffle.api.nodes.RootNode;
import com.oracle.truffle.runtime.OptimizedCallTarget;
import com.sun.management.ThreadMXBean;
import dev.elide.truffledata.*;
import dev.elide.truffledata.buffa.*;
import dev.elide.truffledata.generated.ComparisonContracts;
import dev.elide.truffledata.protobuf.Projection;
import dev.elide.truffledata.protobuf.ProtoPlan;
import dev.elide.truffledata.protobuf.SlabLimits;
import dev.elide.truffledata.protobuf.SlabMessage;
import java.lang.management.ManagementFactory;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.Arrays;
import java.util.Locale;
import org.graalvm.nativeimage.ImageInfo;
import org.graalvm.polyglot.Context;
import org.graalvm.polyglot.HostAccess;
import org.jspecify.annotations.NullMarked;
import org.jspecify.annotations.Nullable;

/** Consumer-level schema audit; shared access nodes and a separate schema-specific guest. */
@NullMarked
@SuppressWarnings("removal")
public final class ConsumerComparison {
  private static final int ROWS = 32;
  private static final long COMPILED = 1L << 60;
  private static volatile Object retained = new Object();
  private static volatile long sink;
  static Runnable beforeSamples = () -> {};
  static long sampleNanos = 50_000_000;

  public static void main(String[] args) throws Exception {
    if (args.length == 1 && args[0].equals("--smoke")) {
      Corpus.verify();
      for (String engine : ENGINES)
        for (String mode : MODES)
          for (String stage : STAGES) {
            if (!cell(engine, mode, stage)) continue;
            System.out.println("SMOKE " + engine + " " + mode + " " + stage);
            run(engine, mode, stage, "time", true);
          }
      return;
    }
    if (args.length == 3 && args[0].equals("--dump-fixture")) {
      dumpFixture(args[1], Path.of(args[2]));
      return;
    }
    if (args.length == 5 && args[3].equals("fixed")) {
      if (args[2].equals("first")) throw new IllegalArgumentException("Use time for first access");
      int batches = Integer.parseInt(args[4]);
      if (batches <= 0) throw new IllegalArgumentException("Expected positive batch count");
      if (args[2].equals("plan-open")) planOpen(args[0], args[1], batches);
      else run(args[0], args[1], args[2], "time", false, batches);
      return;
    }
    if (args.length != 4)
      throw new IllegalArgumentException(
          "engine sparse|full|holdout|holdout-sparse|large|text-{ascii,utf8}-{16,256,4096}|text-varied-4096 stage time|memory");
    run(args[0], args[1], args[2], args[3], false);
  }

  static final String[] ENGINES = {
    "stock",
    "stock-interop",
    "generated-owned",
    "generated-static",
    "generated-getters",
    "generated-host",
    "slab",
    "slab-native",
    "slab-projected",
    "slab-lazy",
    "slab-session",
    "slab-session-projected"
  };
  /**
   * Benchmark-only decode pipeline probes (plan 2026-11-08-beat-stock-svm P0.1, SVM only): never in
   * the smoke matrix or the default measurement, decode stage of the full and holdout fixtures only.
   * {@code probe-plan}/{@code probe-plan-heap}/{@code probe-session} are the production durable
   * (native and heap input) and session decodes, so the holdout fixture has its own references.
   */
  static final java.util.List<String> PROBES = probes();

  private static java.util.List<String> probes() {
    var names = new java.util.ArrayList<String>();
    for (String kind : DecodeProbe.KINDS) names.add("probe-" + kind);
    names.addAll(java.util.List.of("probe-plan", "probe-plan-heap", "probe-session"));
    return java.util.List.copyOf(names);
  }

  private static boolean probe(String engine) {
    return PROBES.contains(engine);
  }

  static final String[] MODES = {"sparse", "full", "holdout", "holdout-sparse", "large"};
  static final String[] STAGES = {
    "decode", "resident", "heap", "detach", "first", "interpret", "peak"
  };

  // Opt-in only. Example: slab-session text-utf8-4096 resident memory. The resident stage
  // materializes the oneof name through readArrayElement, while decode leaves it unread.
  private static int textBytes(String mode) {
    return switch (mode) {
      case "text-ascii-16", "text-utf8-16" -> 16;
      case "text-ascii-256", "text-utf8-256" -> 256;
      case "text-ascii-4096", "text-utf8-4096", "text-varied-4096" -> 4096;
      default -> 0;
    };
  }

  // Same byte and UTF-16 lengths and scalar widths as text-utf8-4096, with
  // changing content inside each field. Construction is outside measurement.
  private static String variedText(int row, int bytes) {
    var result = new StringBuilder(bytes / 2);
    for (int i = 0; i < bytes / 8; i++)
      result.append((char) ('a' + (row + i) % 26))
          .append((char) (0x4e00 + i))
          .appendCodePoint(0x1f300 + (row + i) % 256);
    return result.toString();
  }

  /** Holdout and large-message data sets measure a deliberately smaller matrix. */
  static boolean cell(String mode, String stage) {
    return switch (mode) {
      case "holdout", "holdout-sparse" -> stage.equals("resident") || stage.equals("peak");
      case "large" -> stage.equals("decode") || stage.equals("resident") || stage.equals("peak");
      default -> true;
    };
  }

  private static boolean typed(String engine) {
    return engine.equals("generated-getters") || engine.equals("generated-host");
  }

  static boolean cell(String engine, String mode, String stage) {
    if (typed(engine) && stage.equals("decode")) return false;
    if (probe(engine))
      return stage.equals("decode") && (mode.equals("full") || mode.equals("holdout"));
    if (textBytes(mode) != 0 && !(stage.equals("resident") || stage.equals("decode")))
      return false;
    return cell(mode, stage)
        && (!sessionEngine(engine) || stage.equals("decode") || stage.equals("resident"))
        && (!engine.equals("stock-interop") || stage.equals("interpret") || stage.equals("peak"))
        && (!(engine.equals("slab-projected") || engine.equals("slab-session-projected"))
            || mode.endsWith("sparse"));
  }

  private static boolean sessionEngine(String engine) {
    return engine.startsWith("slab-session");
  }

  private static boolean owningSlabEngine(String engine) {
    return engine.startsWith("slab") && !sessionEngine(engine);
  }

  private static boolean projectedEngine(String engine) {
    return engine.equals("slab-projected")
        || engine.equals("slab-lazy")
        || engine.equals("slab-session-projected");
  }

  private static void run(String engine, String mode, String stage, String metric, boolean smoke)
      throws Exception {
    run(engine, mode, stage, metric, smoke, 0);
  }

  private static void run(
      String engine, String mode, String stage, String metric, boolean smoke, int fixedBatches)
      throws Exception {
    if (!(Arrays.asList(ENGINES).contains(engine) || probe(engine))
        || !(Arrays.asList(MODES).contains(mode) || textBytes(mode) != 0)
        || !Arrays.asList(STAGES).contains(stage)
        || !cell(engine, mode, stage)
        || !Arrays.asList("time", "memory").contains(metric))
      throw new IllegalArgumentException("Unknown consumer cell");
    // Decode-only cells run no guest code; their parsing is host code on both runtimes.
    boolean peak = !stage.equals("interpret") && !stage.equals("decode");
    // HotSpot needs much longer host warmup than a closed-world image; both are recorded.
    long warmupNanos = Long.getLong("consumer.warmupMillis", 100) * 1_000_000;
    long sampleWindow = Long.getLong("consumer.sampleMillis", sampleNanos / 1_000_000) * 1_000_000;
    try (var context =
        Context.newBuilder("td-compare")
            .allowExperimentalOptions(true)
            .allowHostAccess(HostAccess.ALL)
            .option("engine.Compilation", Boolean.toString(peak))
            .option("engine.BackgroundCompilation", "false")
            .option("engine.CompilationFailureAction", "Throw")
            .option("compiler.TreatPerformanceWarningsAsErrors", "all")
            .option("compiler.MaximumGraalGraphSize", "10000")
            .build()) {
      context.initialize("td-compare");
      context.enter();
      try (var fixture = new Fixture(engine, mode, stage)) {
        var counter = (ThreadMXBean) ManagementFactory.getThreadMXBean();
        if (!counter.isThreadAllocatedMemorySupported())
          throw new AssertionError("Allocation counter");
        counter.setThreadAllocatedMemoryEnabled(true);
        long thread = Thread.currentThread().threadId();
        long before = counter.getThreadAllocatedBytes(thread);
        retained = new byte[1 << 20];
        if (before < 0 || counter.getThreadAllocatedBytes(thread) - before < 1 << 20)
          throw new AssertionError("Allocation calibration");
        for (int i = 0; i < 128; i++) fixture.operation();
        if (peak) {
          for (int attempt = 0; attempt < 8; attempt++) {
            fixture.target.compile(true);
            fixture.target.waitForCompilation();
            for (int i = 0; i < 128; i++) fixture.operation();
            if (fixture.target.isValidLastTier()) break;
          }
        }
        fixture.tier(peak);
        if (NodeUtil.countNodes(fixture.root) > 256)
          throw new AssertionError("Consumer AST budget");
        if (smoke) {
          fixture.operation();
          fixture.tier(peak);
          fixture.closedReadCheck();
          return;
        }
        if (fixedBatches > 0) {
          // Check decoded values once before the loop that only decodes and releases.
          if (stage.equals("decode") && !probe(engine)) {
            fixture.prepare();
            try {
              fixture.consume();
            } finally {
              fixture.release();
            }
          }
          FixedWork.measure(
              mode + "-" + stage, engine, fixedBatches, ROWS, fixture.expected,
              count -> {
                for (int i = 0; i < count; i++) fixture.operation();
              });
          fixture.tier(peak);
          return;
        }
        long until = System.nanoTime() + warmupNanos;
        while (System.nanoTime() < until) fixture.operation();
        fixture.tier(peak);
        beforeSamples.run();
        double[] samples = new double[3];
        for (int s = 0; s < samples.length; s++) {
          long count = 0, total = 0, start = System.nanoTime();
          do {
            // First-access preparation and release deliberately live outside its timed/counted
            // window.
            if (stage.equals("first")) fixture.prepare();
            long from =
                metric.equals("memory")
                    ? counter.getThreadAllocatedBytes(thread)
                    : System.nanoTime();
            if (stage.equals("first")) fixture.consume();
            else fixture.operation();
            total +=
                (metric.equals("memory")
                        ? counter.getThreadAllocatedBytes(thread)
                        : System.nanoTime())
                    - from;
            if (stage.equals("first")) fixture.release();
            count++;
          } while (metric.equals("memory") ? count < 64 : System.nanoTime() - start < sampleWindow);
          samples[s] = (double) total / (count * ROWS);
          fixture.tier(peak);
        }
        System.out.printf(
            Locale.ROOT,
            "{\"engine\":\"%s\",\"mode\":\"%s\",\"stage\":\"%s\",\"runtime\":\"%s\",\"rows\":%d,\"checksum\":%d,\"guest_compiled\":%s,\"shared_access\":%s,\"stock_boundary\":%s,\"generated_host_boundary\":%s,\"native_index_retained\":%s,\"input_bytes_per_row\":%.3f,\"copied_input_bytes_per_row\":%.3f,\"decoded_native_index_capacity_bytes_per_row\":%.3f,\"decoded_native_result_header_bytes_per_row\":%d,\"slab_bytes_per_row\":%.3f,\"retained_slab_capacity_bytes_per_row\":%.3f,\"session_arena_capacity_bytes_per_row\":%.3f,\"retained_input_bytes_per_row\":%.3f,\"host_interop\":%s,\"host_interop_boundary\":%s,\"producer_backend\":\"%s\",\"native_input\":\"%s\",\"native_transient_peak_bytes\":null,\"native_allocation_count\":null,%s\"%s\":%s}%n",
            engine,
            mode,
            stage,
            ImageInfo.inImageRuntimeCode() ? "svm" : "jvm",
            ROWS,
            fixture.expected,
            peak,
            !engine.equals("stock") && !typed(engine) && !stage.equals("decode"),
            engine.equals("stock") && !stage.equals("decode"),
            engine.equals("generated-host"),
            false,
            fixture.inputBytes / (double) ROWS,
            fixture.copiedSlabInputBytes / (double) ROWS,
            fixture.indexBytes / (double) ROWS,
            fixture.headerBytes,
            fixture.slabBytes / (double) ROWS,
            fixture.retainedSlabBytes / (double) ROWS,
            fixture.sessionArenaBytes / (double) ROWS,
            fixture.retainedInputBytes / (double) ROWS,
            engine.equals("stock-interop"),
            engine.equals("stock-interop") && ImageInfo.inImageCode(),
            fixture.producerBackend(),
            engine.equals("slab-native") ? (stage.equals("heap") ? "heap" : "native") : "",
            fixture.probeFields(),
            metric.equals("memory") ? "java_bytes_per_row" : "ns_per_row",
            Arrays.toString(samples));
      } finally {
        context.leave();
      }
    }
  }

  /** First generated decode and full read, including plan lookup or creation and accessor binding. */
  private static void planOpen(String engine, String mode, int batches) throws Exception {
    boolean prepared = engine.equals("generated-static");
    if (!mode.equals("full") || !(prepared || engine.equals("generated-owned")))
      throw new IllegalArgumentException("Expected generated-owned|generated-static full plan-open");
    // Full fixture row zero. Construct the reference without a TruffleData plan or native decoder.
    var reference =
        Type.newBuilder()
            .setName("catalog-0-λ")
            .setSyntax(Syntax.SYNTAX_PROTO3)
            .addOneofs("identity")
            .addOneofs("contact-😀");
    for (int i = 0; i < 3; i++)
      reference.addFields(
          com.google.protobuf.Field.newBuilder()
              .setName("column-" + i)
              .setNumber(i + 1)
              .setKind(com.google.protobuf.Field.Kind.TYPE_INT64)
              .setCardinality(com.google.protobuf.Field.Cardinality.CARDINALITY_REPEATED)
              .setPacked(i != 0));
    Type value = reference.build();
    byte[] input = value.toByteArray();
    long expected = expected(value, true);
    try (var context =
        Context.newBuilder("td-compare")
            .allowExperimentalOptions(true)
            .option("engine.Compilation", "false")
            .build()) {
      context.initialize("td-compare");
      context.enter();
      try {
        var root = new SharedRoot(true);
        root.getCallTarget();
        FixedWork.measure(
            "full-plan-open", engine, batches, 1, expected,
            count -> {
              long sum = 0;
              for (int i = 0; i < count; i++) {
                // Match the image holder initializer, including its language-independent model.
                var plan = prepared ? MessagePlan.PLAN
                    : ComparisonContracts.create(null, Limits.DEFAULT, 16, 1 << 20)
                        .type("google.protobuf.Type");
                var access = new ComparisonContracts.Access_google$protobuf$Type(plan);
                var row = access.decode(input);
                retained = row;
                sum += root.score(row);
              }
              if (sum != expected * count) throw new AssertionError("Plan checksum");
              sink = sum;
            });
      } finally {
        context.leave();
      }
    }
  }

  /** Write the fixture for the same-worker standalone native decode run (P0.1). */
  private static void dumpFixture(String mode, Path directory) throws Exception {
    try (var context = Context.newBuilder("td-compare").allowExperimentalOptions(true).build()) {
      context.initialize("td-compare");
      context.enter();
      try (var fixture = new Fixture("probe-empty", mode, "decode")) {
        Files.createDirectories(directory);
        Files.write(directory.resolve("schema.bin"), DecodeProbe.program(fixture.plan));
        var limits = java.util.Objects.requireNonNull(fixture.probe).limits();
        var params = new StringBuilder();
        params.append(limits.maxDepth()).append(' ').append(limits.maxSlabBytes()).append(' ');
        params.append(fixture.probeCapacity).append('\n');
        for (int i = 0; i < ROWS; i++) {
          Files.write(
              directory.resolve(String.format(Locale.ROOT, "wire-%02d.bin", i)), fixture.wires[i]);
          params.append(fixture.probeExtents[i]).append('\n');
        }
        Files.writeString(directory.resolve("params.txt"), params.toString());
      } finally {
        context.leave();
      }
    }
  }

  private static @Nullable Path library() throws Exception {
    if (ImageInfo.inImageCode()) return null;
    String explicit = System.getenv("TRUFFLEDATA_BUFFA_LIBRARY");
    if (explicit != null) return Path.of(explicit);
    var path =
        Path.of(
            java.util.Objects.requireNonNull(System.getenv("TEST_SRCDIR")),
            java.util.Objects.requireNonNull(System.getenv("TEST_WORKSPACE")),
            "protobuf-buffa/native");
    try (var files = Files.list(path)) {
      return files
          .filter(p -> p.toString().endsWith(".so") || p.toString().endsWith(".dylib"))
          .findFirst()
          .orElseThrow();
    }
  }

  // Produce wire bytes and the independent checksum once. Native Image initializes
  // this holder at build time. Never retain a stock message or a decoded result.
  // Each fixture copies the bytes to ordinary heap arrays before any decode.
  private record Corpus(byte[][] wires, long expected) {
    private static final java.util.Map<String, Corpus> PREPARED =
        ImageInfo.inImageBuildtimeCode() ? prepare() : java.util.Map.of();

    private static java.util.Map<String, Corpus> prepare() {
      var inputs = new java.util.HashMap<String, Corpus>();
      for (String mode : MODES) inputs.put(mode, create(mode));
      for (String mode :
          new String[] {
            "text-ascii-16", "text-ascii-256", "text-ascii-4096",
            "text-utf8-16", "text-utf8-256", "text-utf8-4096", "text-varied-4096"
          })
        inputs.put(mode, create(mode));
      return java.util.Map.copyOf(inputs);
    }

    static Corpus forMode(String mode) {
      if (!ImageInfo.inImageRuntimeCode()) return create(mode);
      return java.util.Objects.requireNonNull(PREPARED.get(mode));
    }

    static void verify() {
      if (!ImageInfo.inImageRuntimeCode()) return;
      if (PREPARED.isEmpty()) throw new AssertionError("Missing image corpus");
      PREPARED.forEach(
          (mode, prepared) -> {
            Corpus reference = create(mode);
            if (reference.expected != prepared.expected
                || !Arrays.deepEquals(reference.wires, prepared.wires))
              throw new AssertionError("Image fixture mismatch for " + mode);
          });
    }

    private static Corpus create(String mode) {
      var wires = new byte[ROWS][];
      long sum = 0;
      int text = textBytes(mode);
      for (int i = 0; i < ROWS; i++) {
        var b = Type.newBuilder().setName("catalog-" + i + "-λ").setSyntax(Syntax.SYNTAX_PROTO3);
        int count =
            switch (mode) {
              case "holdout", "holdout-sparse" -> 12 + i % 13;
              // About 50 KB per message: a throughput cohort for large repeated payloads.
              case "large" -> 2048 + (i % 8) * 64;
              default -> text == 0 ? 3 + i % 6 : 1;
            };
        // Missing source_context is a real absent record, represented as Missing by both TD routes.
        if (text == 0) {
          if (i % 3 != 0)
            b.setSourceContext(SourceContext.newBuilder().setFileName("schema-" + i + ".proto"));
          b.addOneofs("identity");
          if ((i & 1) == 0) b.addOneofs("contact-😀");
        } else {
          // The mixed pattern is 8 UTF-8 bytes, 4 UTF-16 units. Vary contents across rows.
          String letter = Character.toString('a' + i % 26);
          b.addOneofs(
              mode.startsWith("text-ascii")
                  ? letter.repeat(text)
                  : mode.startsWith("text-varied")
                      ? variedText(i, text)
                      : (letter + "中😀").repeat(text / 8));
        }
        for (int j = 0; j < count; j++) {
          b.addFields(
              com.google.protobuf.Field.newBuilder()
                  .setName("column-" + j + (mode.startsWith("holdout") ? "-λ😀" : ""))
                  .setNumber(j + 1)
                  .setKind(com.google.protobuf.Field.Kind.TYPE_INT64)
                  .setCardinality(com.google.protobuf.Field.Cardinality.CARDINALITY_REPEATED)
                  .setPacked((i + j) % 3 != 0));
        }
        Type value = b.build();
        wires[i] = value.toByteArray();
        sum += ConsumerComparison.expected(value, !mode.endsWith("sparse"));
      }
      return new Corpus(wires, sum);
    }
  }

  private static final class Fixture implements AutoCloseable {
    final String engine, stage;
    final byte[][] wires = new byte[ROWS][];
    final @Nullable WireInput[] inputs;
    final @Nullable SlabSession[] sessions = new SlabSession[ROWS];
    final Object[] rows = new Object[ROWS];
    final BuffaWire decoder;
    final BuffaPlan nativePlan;
    final @Nullable BuffaPlan selectedPlan;
    final @Nullable Projection selection;
    final ProtoPlan plan;
    final ComparisonContracts.Access_google$protobuf$Type generated;
    final ConsumerRoot root;
    final OptimizedCallTarget target;
    final long expected;
    final @Nullable DecodeProbe probe;
    final int probeKind;
    int probeCapacity, probeTrims;
    final int[] probeExtents = new int[ROWS];
    long inputBytes,
        indexBytes,
        headerBytes,
        slabBytes,
        retainedSlabBytes,
        copiedSlabInputBytes,
        sessionArenaBytes,
        retainedInputBytes;
    int rotation;

    Fixture(String engine, String mode, String stage) throws Exception {
      this.engine = engine;
      this.stage = stage;
      // Stock does not bind a TruffleData schema. Reuse the image plan for its
      // fixture bookkeeping so runtime binding cannot inflate stock peak RSS.
      boolean prebound =
          engine.equals("generated-static")
              || typed(engine)
              || engine.equals("stock")
              || engine.equals("stock-interop");
      plan =
          prebound
              ? MessagePlan.PLAN
              : ComparisonContracts.create(ComparisonLanguage.current(), Limits.DEFAULT, 16, 1 << 20)
                  .type("google.protobuf.Type");
      generated = new ComparisonContracts.Access_google$protobuf$Type(plan);
      // Native setup is excluded for every engine; keeping it identical also controls image
      // reachability.
      decoder = BuffaWire.open(BuffaWire.Mode.NATIVE, library());
      nativePlan = decoder.compile(plan, 65536);
      Projection wanted =
          Projection.builder(plan)
              .select("name", "oneofs", "source_context", "syntax")
              .selectType("google.protobuf.SourceContext", "file_name")
              .build();
      if (engine.equals("slab-lazy") || engine.equals("slab-session-projected"))
        wanted = wanted.lazyChildren();
      selection = projectedEngine(engine) ? wanted : null;
      selectedPlan = selection == null ? null : nativePlan.project(selection);
      inputs = new WireInput[ROWS];
      boolean full = !mode.endsWith("sparse");
      root =
          switch (engine) {
            case "stock" -> new StockRoot(full);
            case "generated-host" -> new GeneratedHostRoot(full);
            case "generated-getters" -> new GeneratedRoot(full);
            default -> new SharedRoot(full);
          };
      target = (OptimizedCallTarget) root.getCallTarget();
      var corpus = Corpus.forMode(mode);
      expected = corpus.expected();
      for (int i = 0; i < ROWS; i++) {
        wires[i] = corpus.wires()[i].clone();
        inputBytes += wires[i].length;
        inputs[i] = decoder.allocate(wires[i].length).put(wires[i]);
      }
      probeKind = DecodeProbe.KINDS.indexOf(engine.startsWith("probe-") ? engine.substring(6) : "");
      if (probe(engine)) {
        if (!ImageInfo.inImageCode()) throw new UnsupportedOperationException("SVM-only probe");
        // The production steady state: the plan's learned capacity is the largest extent.
        int maxWire = 0;
        var production = new SlabMessage[ROWS];
        for (int i = 0; i < ROWS; i++) {
          production[i] =
              nativePlan.decodeSlab(java.util.Objects.requireNonNull(inputs[i]), 1 << 20);
          probeExtents[i] = production[i].slabBytes();
          probeCapacity = Math.max(probeCapacity, probeExtents[i]);
          maxWire = Math.max(maxWire, wires[i].length);
        }
        probe = new DecodeProbe(decoder, plan, 1 << 20, probeCapacity, maxWire);
        for (int i = 0; i < ROWS; i++)
          probe.check(java.util.Objects.requireNonNull(inputs[i]), production[i]);
      } else probe = null;
      if (sessionEngine(engine) || engine.equals("probe-session"))
        for (int i = 0; i < ROWS; i++) {
          var selected = selectedPlan == null ? nativePlan : selectedPlan;
          sessions[i] = selected.newSession(1 << 20);
        }
      long copiedBefore = decoder.copiedSlabInputBytes();
      prepare();
      if (probe != null) probeTrims = probe.trims();
      if (!stage.equals("decode")) consume();
      for (int i = 0; i < ROWS; i++) {
        if (rows[i] instanceof SlabMessage slab) {
          slabBytes += slab.slabBytes();
          retainedSlabBytes += slab.retainedSlabBytes();
          retainedInputBytes += slab.retainedInputBytes();
        }
        var session = sessions[i];
        if (session != null) {
          slabBytes += ((BorrowedSlabMessage) rows[i]).slabBytes();
          sessionArenaBytes += session.arenaBytes();
          retainedInputBytes += session.retainedInputBytes();
        }
      }
      copiedSlabInputBytes = decoder.copiedSlabInputBytes() - copiedBefore;
      if (!stage.equals("interpret") && !stage.equals("peak")) release();
    }

    private SlabMessage slab(int index) {
      if (selection != null) {
        if (!ImageInfo.inImageCode())
          return SlabMessage.decode(
              plan,
              wires[index],
              0,
              wires[index].length,
              SlabLimits.forInput(plan.layout(), wires[index].length),
              selection);
        var selected = java.util.Objects.requireNonNull(selectedPlan);
        return stage.equals("heap")
            ? selected.decode(wires[index], 1 << 20)
            : selected.decode(java.util.Objects.requireNonNull(inputs[index]), 1 << 20);
      }
      return ImageInfo.inImageCode() || engine.equals("slab-native")
          ? (stage.equals("heap")
              ? nativePlan.decodeSlab(wires[index], 1 << 20)
              : nativePlan.decodeSlab(java.util.Objects.requireNonNull(inputs[index]), 1 << 20))
          : plan.decodeSlab(wires[index]);
    }

    String producerBackend() {
      if (engine.equals("stock") || engine.equals("stock-interop")) return "protobuf-java";
      if (probe(engine)) return decoder.selected().name();
      if (sessionEngine(engine)
          || engine.equals("slab-native")
          || (owningSlabEngine(engine) && ImageInfo.inImageCode()))
        return decoder.selected().name();
      return "JAVA";
    }

    /** Probe-only observations: learned capacity and rows trimmed by the production rule. */
    String probeFields() {
      if (!probe(engine)) return "";
      return String.format(
          Locale.ROOT,
          "\"probe_capacity_bytes\":%d,\"probe_trim_rows\":%d,\"probe_sink\":%d,",
          probeCapacity,
          probeTrims,
          probe == null ? 0 : probe.sink() & 1);
    }

    void prepare() throws Exception {
      var probe = this.probe;
      if (probe != null && probeKind >= 0) {
        for (int i = 0; i < ROWS; i++)
          rows[i] = probe.run(probeKind, java.util.Objects.requireNonNull(inputs[i]), wires[i]);
        return;
      }
      for (int i = 0; i < ROWS; i++) {
        if (engine.equals("probe-plan"))
          rows[i] = nativePlan.decodeSlab(java.util.Objects.requireNonNull(inputs[i]), 1 << 20);
        else if (engine.equals("probe-plan-heap"))
          rows[i] = nativePlan.decodeSlab(wires[i], 1 << 20);
        else if (sessionEngine(engine) || engine.equals("probe-session"))
          rows[i] =
              java.util.Objects.requireNonNull(sessions[i])
                  .decode(java.util.Objects.requireNonNull(inputs[i]));
        else if (owningSlabEngine(engine)) rows[i] = slab(i);
        else if (engine.equals("stock-interop"))
          rows[i] = StockInteropRow.create(Type.parseFrom(wires[i]), plan);
        else
          rows[i] = engine.equals("stock") ? Type.parseFrom(wires[i]) : generated.decode(wires[i]);
      }
    }

    void consume() {
      long result = (Long) target.call(rows, rotation++ & (ROWS - 1));
      if ((result & ~COMPILED) != expected) throw new AssertionError("Consumer result mismatch");
      sink = result;
      retained = rows[0];
    }

    void operation() throws Exception {
      if (stage.equals("interpret") || stage.equals("peak")) consume();
      else {
        prepare();
        try {
          if (!stage.equals("decode")) consume();
        } finally {
          release();
        }
      }
    }

    void tier(boolean peak) {
      if (stage.equals("decode")) return;
      if (target.isValidLastTier() != peak) throw new AssertionError("Wrong guest tier");
      // Both guest audits return this bit inside the score helper. Each host control
      // calls one boundary per row, so only the outer target can compile.
      if (!engine.equals("stock")
          && !engine.equals("generated-host")
          && ((sink & COMPILED) != 0) != peak)
        throw new AssertionError("Guest audit did not execute in the requested tier");
    }

    void release() {
      for (int i = 0; i < ROWS; i++) {
        var session = sessions[i];
        if (session != null) session.reset();
        rows[i] = Missing.INSTANCE;
      }
    }

    void closedReadCheck() throws Exception {
      if (!sessionEngine(engine)) return;
      release();
      prepare();
      for (var session : sessions) java.util.Objects.requireNonNull(session).reset();
      try {
        consume();
        throw new AssertionError("Closed session was readable");
      } catch (IllegalStateException expected) {
        /* scoped epoch rejection */
      }
    }

    @Override
    public void close() {
      release();
      if (probe != null) probe.close();
      for (var session : sessions) if (session != null) session.close();
      for (var input : inputs) if (input != null) input.close();
      if (selectedPlan != null) selectedPlan.close();
      nativePlan.close();
      decoder.close();
    }
  }

  // Independent reference implementation; stock uses it at the required SVM collection boundary.
  @TruffleBoundary
  private static long expected(Type row, boolean full) {
    long sum =
        row.getName().length()
            + row.getFieldsCount() * 17L
            + row.getOneofsCount() * 3L
            + row.getSyntaxValue()
            + (row.hasSourceContext() ? row.getSourceContext().getFileName().length() : 7);
    if (full) {
      for (int i = 0; i < row.getFieldsCount(); i++) {
        var f = row.getFields(i);
        sum += f.getName().length();
        if (f.getPacked()) sum += f.getNumber() * 31L + f.getKindValue() + f.getCardinalityValue();
      }
      for (int i = 0; i < row.getOneofsCount(); i++) sum += row.getOneofs(i).length();
    }
    return sum;
  }

  private abstract static class ConsumerRoot extends RootNode {
    final boolean full;

    ConsumerRoot(boolean full) {
      super(ComparisonLanguage.current());
      this.full = full;
    }
  }

  private static final class StockRoot extends ConsumerRoot {
    StockRoot(boolean full) {
      super(full);
    }

    @Override
    public Object execute(VirtualFrame frame) {
      var rows = (Object[]) frame.getArguments()[0];
      int rotation = (Integer) frame.getArguments()[1];
      long sum = 0;
      for (int i = 0; i < ROWS; i++)
        sum += expected((Type) rows[(i + rotation) & (ROWS - 1)], full);
      return sum;
    }
  }

  // Explicitly typed client for applications that know the schema. The shared
  // interop paths below remain independent controls. Like those paths, the
  // complete audit runs in the requested guest tier, including repeated reads.
  private static final class GeneratedRoot extends ConsumerRoot {
    GeneratedRoot(boolean full) {
      super(full);
    }

    private static long audit(ComparisonContracts.Message_google$protobuf$Type row, boolean full) {
      var fields = row.get_fields();
      var groups = row.get_oneofs();
      Object context = row.get_source_context();
      long sum =
          row.get_name().length()
              + fields.size() * 17L
              + groups.size() * 3L
              + row.get_syntax()
              + (context == Missing.INSTANCE
                  ? 7
                  : ((ComparisonContracts.Message_google$protobuf$SourceContext) context)
                      .get_file_name().length());
      if (full) {
        for (int i = 0; i < fields.size(); i++) {
          var f = (ComparisonContracts.Message_google$protobuf$Field) fields.get(i);
          sum += f.get_name().length();
          if (f.get_packed())
            sum += f.get_number() * 31L + f.get_kind() + f.get_cardinality();
        }
        for (int i = 0; i < groups.size(); i++) sum += ((String) groups.get(i)).length();
      }
      return sum;
    }

    private long score(ComparisonContracts.Message_google$protobuf$Type row) {
      return audit(row, full) | (CompilerDirectives.inCompiledCode() ? COMPILED : 0);
    }

    @Override
    public Object execute(VirtualFrame frame) {
      var rows = (Object[]) frame.getArguments()[0];
      int rotation = (Integer) frame.getArguments()[1];
      long sum = 0, compiled = COMPILED;
      for (int i = 0; i < ROWS; i++) {
        long score =
            score((ComparisonContracts.Message_google$protobuf$Type) rows[(i + rotation) & (ROWS - 1)]);
        sum += score & ~COMPILED;
        compiled &= score;
      }
      return sum | compiled;
    }
  }

  // Match the stock control's one host boundary per row with the same typed getters
  // as GeneratedRoot. This arm measures host reads, even at a compiled call site.
  private static final class GeneratedHostRoot extends ConsumerRoot {
    GeneratedHostRoot(boolean full) {
      super(full);
    }

    @TruffleBoundary
    private static long hostAudit(ComparisonContracts.Message_google$protobuf$Type row, boolean full) {
      return GeneratedRoot.audit(row, full);
    }

    @Override
    public Object execute(VirtualFrame frame) {
      var rows = (Object[]) frame.getArguments()[0];
      int rotation = (Integer) frame.getArguments()[1];
      long sum = 0;
      for (int i = 0; i < ROWS; i++)
        sum += hostAudit(
            (ComparisonContracts.Message_google$protobuf$Type) rows[(i + rotation) & (ROWS - 1)],
            full);
      return sum;
    }
  }

  private static final class SharedRoot extends ConsumerRoot {
    @Child private DataLibrary data = DataLibrary.factory().createDispatched(3);
    @Child private DataLibrary source = DataLibrary.factory().createDispatched(3);
    @Child private ReadLengthNode names = ReadLengthNode.create();
    @Child private ReadLengthNode fieldsCount = ReadLengthNode.create();
    @Child private ReadLengthNode groupsCount = ReadLengthNode.create();
    @Child private ReadLongNode syntax = ReadLongNode.create();
    @Child private FieldAudit field = ConsumerComparisonFactory.FieldAuditNodeGen.create();
    @Child private InteropLibrary arrays = InteropLibrary.getFactory().createDispatched(3);
    @Child private dev.elide.truffledata.truffle.TruffleData.ProjectNode projectFields =
        dev.elide.truffledata.truffle.TruffleData.ProjectNode.create();
    @Child private dev.elide.truffledata.truffle.TruffleData.ProjectNode projectGroups =
        dev.elide.truffledata.truffle.TruffleData.ProjectNode.create();

    SharedRoot(boolean full) {
      super(full);
    }

    long score(Object row) throws Exception {
      long sum =
          names.execute(row, 0)
              + fieldsCount.execute(row, 1) * 17L
              + groupsCount.execute(row, 2) * 3L
              + syntax.execute(row, 5);
      Object context = data.read(row, 4);
      sum += context == Missing.INSTANCE ? 7 : ((String) source.read(context, 0)).length();
      if (full) {
        Object fields = projectFields.execute(data.read(row, 1));
        Object groups = projectGroups.execute(data.read(row, 2));
        int n = Math.toIntExact(arrays.getArraySize(fields));
        for (int i = 0; i < n; i++) sum += field.execute(arrays.readArrayElement(fields, i));
        int m = Math.toIntExact(arrays.getArraySize(groups));
        for (int i = 0; i < m; i++) sum += ((String) arrays.readArrayElement(groups, i)).length();
      }
      return sum | (CompilerDirectives.inCompiledCode() ? COMPILED : 0);
    }

    @Override
    // RuntimeException (ControlFlowException, guest exceptions) is rethrown by the catch before it.
    @SuppressWarnings("TruffleGenericCatch")
    public Object execute(VirtualFrame frame) {
      var rows = (Object[]) frame.getArguments()[0];
      int rotation = (Integer) frame.getArguments()[1];
      long sum = 0, compiled = COMPILED;
      try {
        for (int i = 0; i < ROWS; i++) {
          long score = score(rows[(i + rotation) & (ROWS - 1)]);
          sum += score & ~COMPILED;
          compiled &= score;
        }
      } catch (RuntimeException failure) {
        throw failure;
      } catch (Exception failure) {
        // Fatal: leave without invalidating.
        CompilerDirectives.transferToInterpreter();
        throw new IllegalStateException("Consumer access failed", failure);
      }
      return sum | compiled;
    }
  }

  @GenerateInline(false)
  abstract static class FieldAudit extends Node {
    abstract long execute(Object row);

    @Specialization
    static long read(
        Object row,
        @Bind Node node,
        @Cached ReadLengthNode.InlineReader name,
        @Cached ReadBooleanNode.InlineReader packed,
        @Cached ReadLongNode.InlineReader number,
        @Cached ReadLongNode.InlineReader kind,
        @Cached ReadLongNode.InlineReader cardinality) {
      long sum = name.execute(node, row, 3);
      if (packed.execute(node, row, 6))
        sum +=
            number.execute(node, row, 2) * 31L
                + kind.execute(node, row, 0)
                + cardinality.execute(node, row, 1);
      return sum;
    }
  }
}
