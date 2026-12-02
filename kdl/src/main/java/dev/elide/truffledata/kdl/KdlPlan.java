package dev.elide.truffledata.kdl;

import com.oracle.truffle.api.CompilerDirectives.TruffleBoundary;
import dev.elide.truffledata.Batch;
import dev.elide.truffledata.ContractViolation;
import dev.elide.truffledata.Field;
import dev.elide.truffledata.Limits;
import dev.elide.truffledata.Missing;
import dev.elide.truffledata.Schema;
import dev.elide.truffledata.kdl.internal.kdl4j.KdlNode;
import dev.elide.truffledata.kdl.internal.kdl4j.KdlValue;
import java.math.BigDecimal;
import java.math.BigInteger;
import java.util.ArrayList;
import java.util.List;
import org.jspecify.annotations.Nullable;

/** Reusable projection of matching KDL nodes into owned, schema-checked TruffleData rows. */
public final class KdlPlan {
  private final Schema schema;
  private final List<String> path;
  private final int argumentCount;
  private final Limits limits;

  private KdlPlan(Schema schema, List<String> path, int argumentCount, Limits limits) {
    this.schema = schema;
    this.path = path;
    this.argumentCount = argumentCount;
    this.limits = limits;
  }

  /**
   * Select nodes by exact name at each depth, starting at the document root. The first
   * argumentCount fields bind to positional arguments by ordinal. Remaining fields bind to
   * properties by name. Additional entries and type annotations do not affect the projection.
   */
  public static KdlPlan compile(Schema schema, List<String> nodePath, int argumentCount) {
    return compile(schema, nodePath, argumentCount, Limits.DEFAULT);
  }

  /** Compile with explicit row, column, cell and payload budgets for each result. */
  @TruffleBoundary
  public static KdlPlan compile(
      Schema schema, List<String> nodePath, int argumentCount, Limits limits) {
    if (nodePath.isEmpty() || nodePath.size() > 65)
      throw new IllegalArgumentException("KDL path must contain 1 to 65 node names");
    if (argumentCount < 0 || argumentCount > schema.size())
      throw new IllegalArgumentException("KDL positional field count outside schema");
    if (!schema.uniqueNames()) throw new IllegalArgumentException("Duplicate KDL field name");
    limits.check(1, schema.size());
    for (int i = 0; i < schema.size(); i++) {
      Field field = schema.field(i);
      if (field.kind() == Field.Kind.ARRAY || field.kind() == Field.Kind.RECORD)
        throw new IllegalArgumentException("KDL entries require scalar fields: " + field.name());
    }
    return new KdlPlan(schema, List.copyOf(nodePath), argumentCount, limits);
  }

  /** Parse and project one document. Each matching node contributes one row in document order. */
  public Batch decode(byte[] utf8) {
    return read(KdlDocument.parse(utf8));
  }

  /** Project a previously parsed document. The result is independent of the plan and input. */
  @TruffleBoundary
  public Batch read(KdlDocument document) {
    var matches = new ArrayList<KdlNode>();
    collect(document.nodes, 0, matches);
    if (matches.isEmpty()) return Batch.copyOf(schema, List.of(), limits);
    return Batch.read(
        schema,
        matches.size(),
        limits,
        new Batch.Source<RuntimeException>() {
          private int row = -1;

          @Override
          public boolean next() {
            return ++row < matches.size();
          }

          @Override
          public @Nullable Object read(int ordinal) {
            KdlNode node = matches.get(row);
            Field field = schema.field(ordinal);
            KdlValue<?> value;
            if (ordinal < argumentCount) {
              if (ordinal >= node.arguments().size()) return Missing.INSTANCE;
              value = node.arguments().get(ordinal);
            } else {
              var property = node.properties().getValue(field.name());
              if (property.isEmpty()) return Missing.INSTANCE;
              value = property.get();
            }
            return scalar(field, value.value());
          }
        });
  }

  private void collect(List<KdlNode> nodes, int depth, List<KdlNode> matches) {
    String name = path.get(depth);
    for (KdlNode node : nodes) {
      if (!name.equals(node.name())) continue;
      if (depth + 1 == path.size()) {
        limits.check(matches.size() + 1, schema.size());
        matches.add(node);
      } else {
        collect(node.children(), depth + 1, matches);
      }
    }
  }

  private static @Nullable Object scalar(Field field, @Nullable Object value) {
    if (field.kind() == Field.Kind.FLOAT64 && value instanceof Number number) {
      double result = number.doubleValue();
      // KDL's explicit infinity and NaN tokens already have a Double representation.
      if (!(number instanceof Double) && !Double.isFinite(result))
        throw new ContractViolation("Field '" + field.name() + "': floating overflow");
      return result;
    }
    if (value instanceof BigInteger integer) {
      if (field.kind() == Field.Kind.INT64 && integer.bitLength() > 63)
        throw new ContractViolation("Field '" + field.name() + "': integer overflow");
      if (field.kind() != Field.Kind.EXACT && integer.bitLength() <= 63) return integer.longValue();
      return new BigDecimal(integer);
    }
    return value;
  }
}
