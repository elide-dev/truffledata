package dev.elide.truffledata;

import static org.junit.jupiter.api.Assertions.*;

import java.nio.file.Files;
import java.nio.file.Path;
import java.util.HashMap;
import java.util.HashSet;
import java.util.Map;
import java.util.Objects;
import java.util.Set;
import java.util.regex.Pattern;
import org.junit.jupiter.api.Test;

class PolicyTest {
  @Test
  void sourcePoliciesAndBoundaryBudgets() throws Exception {
    Path root =
        Path.of(
            Objects.requireNonNull(System.getenv("TEST_SRCDIR")),
            Objects.requireNonNull(System.getenv("TEST_WORKSPACE")));
    Map<String, Integer> budgets =
        Map.ofEntries(
            Map.entry("Values.java", 7),
            Map.entry("DataLibrary.java", 1),
            Map.entry("PayloadBudget.java", 1), // Strict-only immutable-backing diagnostics.
            // Name lookup, plus the two accessor-table lookups (Task B2), taken on specialization
            // and host slow paths only.
            Map.entry("Schema.java", 3),
            Map.entry("DynamicRecord.java", 1), // Cold duplicate-label rejection message.
            // Node-side accessor binding, strict-mode audit and the uncached interop array length
            // (Task B2); compiled accessor reads cross none of them.
            Map.entry("Accessor.java", 3),
            // The schema default reads through the uncached DataLibrary for host callers; read
            // nodes never cache it (Task B2).
            Map.entry("LibraryAccessor.java", 5),
            Map.entry("Batch.java", 2),
            Map.entry("AbstractRow.java", 1),
            Map.entry("ExactNumber.java", 12),
            Map.entry("StaticLayout.java", 12), // Nonconstant-layout direct access fallbacks.
            Map.entry("JdbcCursor.java", 7),
            Map.entry("JdbcSource.java", 6),
            Map.entry("ProtobufAdapter.java", 5),
            // Generated binding/decoding, lazy layout and the cold durable-array size fallback.
            // Host transport sizing and buffer writes stay outside compiled guest reads.
            Map.entry("ProtoPlan.java", 20),
            // Decode/copy, trusted in-process publication (WS2), projected lazy reads, usage and
            // encoding.
            Map.entry("SlabMessage.java", 17),
            Map.entry("Projection.java", 1), // Invalid field-index diagnostic.
            Map.entry("SlabCodec.java", 1), // Invalid UTF-8 diagnostic construction.
            Map.entry("GeneratedSlabWriter.java", 1), // Invalid input-window diagnostic.
            Map.entry(
                "Layout.java",
                4), // Compilation (×2), TDL1 parsing and layout-local accessor cache.
            Map.entry("ProtoRow.java", 3),
            Map.entry("ProtoCompiler.java", 9),
            Map.entry("ProtoDescriptors.java", 2),
            Map.entry("RpcReply.java", 1), // Snapshot at the polyglot embedding boundary.
            Map.entry("ProtoWire.java", 1),
            Map.entry("GeneratedMessage.java", 1),
            Map.entry("NativeMetadata.java", 1),
            Map.entry("JdbcContracts.java", 1),
            Map.entry("JdbcContract.java", 1),
            Map.entry("SqliteSource.java", 1),
            Map.entry("SqliteAdapter.java", 1),
            Map.entry("MysqlAdapter.java", 1),
            Map.entry("PostgresqlAdapter.java", 1),
            Map.entry("JdbcValues.java", 1),
            // Shared tape (//tape, YAML plan Task 4): the JSON budgets below moved here with their
            // classes (JsonOwner → TapeOwner, JsonValue → TapeValue, JsonText → TapeText, JsonKey →
            // TapeKey, JsonTextArena → TapeTextArena, JsonBorrow → TapeBorrow, JsonTypedOwner →
            // TypedOwner, JsonRecord → TypedRecord, JsonArray → TypedArray, JsonAccess →
            // TypedAccess).
            Map.entry(
                "JavaSink.java",
                10), // Embedder tree building and key interning, outside the tape walk.
            Map.entry("TypedAccess.java", 2),
            Map.entry("TypedArray.java", 1),
            Map.entry("TypedGuest.java", 1), // Materialize an owned UTF-8 TruffleString on demand.
            // Close, pinning, array index, export cursors, the native-directory diagnostic (the
            // Java
            // member directories went with Myna ABI v4, JSON performance ledger V1: 10 -> 9).
            Map.entry("TapeOwner.java", 11),
            Map.entry("TypedRecord.java", 4),
            Map.entry("TypedOwner.java", 3),
            // Static (owner, node) slow paths per interop message and hint misses; the scan
            // boundary
            // folded into TapeOwner.find behind the miss boundary (V1: 26 -> 25).
            Map.entry("TapeValue.java", 27), // + members(): linear member walk for the YAML emitter (#42)
            Map.entry("TapeDecimals.java", 2), // Exact scalar and sequential decimal conversion.
            Map.entry("TapeBorrow.java", 1), // Borrowed-result assumption.
            Map.entry("TapeExportNode.java", 3), // Cold fallback; two slow-path error messages.
            // Key preparation from a String or from Myna's prepared Utf8Key (V1: 1 -> 2).
            Map.entry("TapeKey.java", 2),
            Map.entry("TapeMember.java", 2), // Path encoding and lookup failure diagnostics.
            Map.entry(
                "TapeText.java",
                5), // String, TruffleString, copy, compare, and one-time export stack growth.
            Map.entry(
                "TapeTextArena.java", 1), // TruffleString over a session text arena (sink side).
            Map.entry(
                "TruffleSink.java", 10), // Reference guest sink: tree building and key interning.
            // The session and stream entry points JsonSession (13) and JsonStream (10) held: the
            // shared bookkeeping moved here, the JSON-only ones stayed below.
            Map.entry(
                "TapeSession.java",
                10), // parse ×4, with, decode ×2, validate, criticalDecodes, close.
            Map.entry(
                "TapeStream.java", 8), // feed ×3, finish, next ×2, retain, close: native calls.
            Map.entry(
                "TapeFormat.java", 1), // Alias-target failure, built outside compiled alias reads.
            // JSON: native downcalls, slow-path conversions and allocation stay out of compiled
            // reads.
            Map.entry("JsonJvm.java", 8), // FFM downcalls, arena management, session open and static plan binding.
            Map.entry("JsonMessage.java", 3), // Includes caller-buffer compact serialization.
            Map.entry("JsonPlan.java", 5), // Plan compilation, static binding and decode entry points.
            Map.entry("JsonSvm.java", 4), // Static-linked native calls.
            Map.entry("JvmTypedOwner.java", 3),
            Map.entry("SvmTypedOwner.java", 1),
            Map.entry("JsonSession.java", 3), // open ×2 and stream; the rest is TapeSession's.
            Map.entry("JsonStream.java", 2), // skip and truncatedBytes; the rest is TapeStream's.
            // YAML: native entry points, detached metadata, explicit materialization and the
            // bounded alias export. Alias provenance stays behind existing read boundaries.
            Map.entry("AliasExport.java", 1),
            Map.entry("TapeReader.java", 1), // Explicit compatibility copy to Myna.
            Map.entry("YamlSession.java", 6), // open ×2, stream, complete documents, compile, static bind.
            Map.entry("YamlPlan.java", 4), // compile ×2, decode, close.
            Map.entry("YamlJvm.java", 2), // Library open ×2.
            Map.entry("YamlJava.java", 2), // Java kernel open ×2.
            Map.entry("YamlSvm.java", 3), // Native entry points.
            Map.entry("YamlMessage.java", 4), // Directives, metadata, assumption and close.
            Map.entry("Yaml.java", 2), // Binary and timestamp materialization.
            Map.entry("YamlEmitter.java", 6), // Public emit entry points (#42): cold, allocate text.
            Map.entry("Toml.java", 3), // Parse UTF-8 or text and write a data document.
            Map.entry("KdlDocument.java", 2), // Parse UTF-8 into a document on the host.
            Map.entry("KdlPlan.java", 2), // Compile the schema mapping and materialize owned rows.
            // CSV: diagnostics, materialization and the export walk stay out of compiled reads.
            Map.entry("Arrow.java", 7), // Host IPC operations only.
            Map.entry("ArrowBatch.java", 2), // Closed-owner diagnostics and snapshots.
            Map.entry("ArrowVector.java", 3), // Type and range errors, text materialization.
            Map.entry("CsvScanner.java", 2), // Static syntax and limit failures.
            Map.entry("CsvBatch.java", 2), // Static STRING materialization and the export walk.
            Map.entry("CsvRow.java", 1), // Static typed-read contract failure.
            Map.entry("CsvText.java", 6), // Cold paths, copies, interop.
            Map.entry("Numbers.java", 1), // Static Double.parseDouble fallback.
            Map.entry("CsvMapping.java", 1)); // Static closed-mapping failure.
    Pattern limit = Pattern.compile("limit\\s*=\\s*\"(\\d+)\"");
    // Bound accessor hooks skip the layout check, so only a guard-dominated accessed
    // specialization may call one (protobuf B4): one call in each of the four read nodes.
    Pattern boundCall = Pattern.compile("\\.(readLong|readDouble|readBoolean|length)Bound\\(");
    Set<String> boundCallers =
        Set.of(
            "ReadLongNode.java",
            "ReadDoubleNode.java",
            "ReadBooleanNode.java",
            "ReadLengthNode.java");
    int boundCalls = 0;
    Map<String, Integer> exportedMessages =
        new HashMap<>(
            Map.of(
                "ProtoRow.java",
                5,
                "AbstractRow.java",
                8,
                "Batch.java",
                4,
                "StaticLayout.java",
                5,
                "DataArray.java",
                4,
                "DataNull.java",
                1,
                "Missing.java",
                1,
                "ExactNumber.java",
                16,
                "DynamicRecord.java",
                4,
                "JdbcCursor.java",
                9));
    exportedMessages.put("GeneratedMessage.java", 5);
    exportedMessages.put("SlabRow.java", 5);
    exportedMessages.put("SlabArray.java", 4);
    exportedMessages.put("SlabBytes.java", 4);
    exportedMessages.put("TapeValue.java", 29);
    exportedMessages.put("TypedArray.java", 4);
    exportedMessages.put("TypedRecord.java", 6);
    exportedMessages.put("TypedGuest.java", 15); // Record, repeated elements and lazy text.
    exportedMessages.put("ArrowBatch.java", 4);
    exportedMessages.put("ArrowRow.java", 6);
    exportedMessages.put("ArrowBinary.java", 4);
    exportedMessages.put("CsvBatch.java", 4);
    exportedMessages.put("CsvRow.java", 6);
    exportedMessages.put("CsvText.java", 4);
    Set<String> accessSurfaces = exportedMessages.keySet();
    Set<String> seenSurfaces = new HashSet<>();
    int checked = 0;
    for (String module :
        new String[] {
          "core",
          "jdbc",
          "jdbc-sqlite",
          "jdbc-mysql",
          "jdbc-postgresql",
          "protobuf",
          "protobuf-runtime",
          "json",
          "arrow",
          "cbor",
          "kdl",
          "tape",
          "toml",
          "yaml",
          "csv"
        }) {
      try (var paths = Files.walk(root.resolve(module + "/src/main/java"))) {
        for (Path path : paths.filter(p -> p.toString().endsWith(".java")).toList()) {
          String source = Files.readString(path);
          if (source.contains("@ExportLibrary(")) {
            String surface = path.getFileName().toString();
            assertTrue(
                accessSurfaces.contains(surface),
                "Add a JIT matrix and coverage contract for new exported surface: " + path);
            assertEquals(
                Objects.requireNonNull(exportedMessages.get(surface)).intValue(),
                source.split("@ExportMessage", -1).length - 1,
                "Update the JIT operation matrix for changed exported messages: " + path);
            seenSurfaces.add(surface);
          }
          assertFalse(source.contains("SuppressWarnings(\"NullAway"), path.toString());
          assertFalse(source.contains("@NullUnmarked"), path.toString());
          assertTrue(
              Files.readString(path.resolveSibling("package-info.java"))
                  .contains("@org.jspecify.annotations.NullMarked"),
              path.toString());
          if (path.getFileName().toString().equals("TapeText.java")) {
            // The extra boundary belongs only to the cold resize at depth nine.
            assertTrue(
                Pattern.compile("@TruffleBoundary\\s+long\\[\\] growEnds\\(\\)").matcher(source).find(),
                "Keep export stack growth outside the compiled tape walk");
          }
          int boundaries = source.split("@TruffleBoundary", -1).length - 1;
          assertEquals(
              budgets.getOrDefault(path.getFileName().toString(), 0).intValue(),
              boundaries,
              "Review the boundary budget for " + path);
          var hooks = boundCall.matcher(source);
          while (hooks.find()) {
            assertTrue(
                boundCallers.contains(path.getFileName().toString()),
                "Bound accessor hooks are for the read nodes' accessed specializations: " + path);
            boundCalls++;
          }
          var matches = limit.matcher(source);
          while (matches.find())
            assertTrue(Integer.parseInt(matches.group(1)) <= 3, "PIC budget: " + path);
          checked++;
        }
      }
    }
    assertEquals(accessSurfaces, seenSurfaces, "Exported surface inventory changed");
    assertTrue(checked >= 18, "Missing policy inputs");
    assertEquals(4, boundCalls, "One bound hook call per read node");
    String policy = Files.readString(root.resolve("bazel/java.bzl"));
    assertTrue(policy.contains("-Xep:NullAway:ERROR"));
    assertTrue(policy.contains("-XepOpt:NullAway:JSpecifyMode=true"));
    assertTrue(
        policy.contains("plugins = plugins + [\"//bazel:nullaway\", \"//bazel:trufflecheck\"]"));
    assertTrue(policy.contains("javacopts = NULLAWAY_OPTS + TRUFFLECHECK_OPTS"));
    assertTrue(
        policy.contains("-XepOpt:Trufflecheck:Policy=bazel/trufflecheck/trufflecheck.properties"));
    assertTrue(policy.contains("-Xep:TruffleMissingBoundary:ERROR"));
  }
}
