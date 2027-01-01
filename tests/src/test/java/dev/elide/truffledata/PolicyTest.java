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
            Map.entry("Accessor.java", 6),
            Map.entry("CoreDataExports.java", 3),
            Map.entry("DataLibrary.java", 1),
            Map.entry("DynamicRecord.java", 1),
            Map.entry("GuestViews.java", 30),
            Map.entry("JdbcContract.java", 1),
            Map.entry("JdbcContracts.java", 1),
            Map.entry("JdbcCursor.java", 7),
            Map.entry("JdbcSource.java", 6),
            Map.entry("JdbcValues.java", 1),
            Map.entry("KdlDocument.java", 2),
            Map.entry("KdlPlan.java", 2),
            Map.entry("LibraryAccessor.java", 5),
            Map.entry("MysqlAdapter.java", 1),
            Map.entry("NativeMetadata.java", 1),
            Map.entry("PostgresqlAdapter.java", 1),
            Map.entry("ProtoCompiler.java", 9),
            Map.entry("ProtoTruffleExports.java", 9),
            Map.entry("ProtobufAdapter.java", 5),
            Map.entry("RpcReply.java", 1),
            Map.entry("SqliteAdapter.java", 1),
            Map.entry("SqliteSource.java", 1),
            Map.entry("StaticLayout.java", 13),
            Map.entry("TapeExportNode.java", 18),
            Map.entry("TapeTextBridge.java", 4),
            Map.entry("TapeTruffleExports.java", 25),
            Map.entry("TruffleData.java", 2),
            Map.entry("TruffleProto.java", 4),
            Map.entry("TruffleRow.java", 4),
            Map.entry("TruffleGraph.java", 5),
            Map.entry("TruffleSink.java", 10),
            Map.entry("TruffleTape.java", 7),
            Map.entry("TruffleValues.java", 6),
            // Two scalar constructors, Metadata construction and the record-type error path.
            Map.entry("TypedAccess.java", 4),
            Map.entry("TypedGuest.java", 6));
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
                "CoreDataExports.java",
                10,
                "DynamicRecord.java",
                4,
                "GuestViews.java",
                40,
                "JdbcCursor.java",
                9,
                "ProtoTruffleExports.java",
                15,
                "StaticLayout.java",
                5,
                "TapeTruffleExports.java",
                35,
                "TruffleRow.java",
                8,
                "TruffleGraph.java",
                10,
                "TypedGuest.java",
                15));
    Set<String> accessSurfaces = exportedMessages.keySet();
    Set<String> seenSurfaces = new HashSet<>();
    int checked = 0;
    for (String module :
        new String[] {
          "core",
          "truffle",
          "jdbc",
          "jdbc-sqlite",
          "jdbc-mysql",
          "jdbc-postgresql",
          "protobuf",
          "protobuf-runtime",
          "json",
          "arrow",
          "cbor",
          "jvm",
          "kdl",
          "tape",
          "toml",
          "v8",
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
          int boundaries = source.split("@TruffleBoundary", -1).length - 1;
          assertEquals(
              budgets.getOrDefault(path.getFileName().toString(), 0).intValue(),
              boundaries,
              "Review the boundary budget for " + path);
          if (path.getFileName().toString().equals("TypedAccess.java")) {
            assertTrue(
                Pattern.compile("@TruffleBoundary\\s+public Metadata\\(").matcher(source).find(),
                "The metadata boundary belongs on setup, outside field reads");
          }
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
