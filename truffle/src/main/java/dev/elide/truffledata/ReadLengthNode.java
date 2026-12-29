package dev.elide.truffledata;

import com.oracle.truffle.api.CompilerAsserts;
import com.oracle.truffle.api.dsl.*;
import com.oracle.truffle.api.interop.*;
import com.oracle.truffle.api.library.CachedLibrary;
import com.oracle.truffle.api.nodes.Node;
import dev.elide.truffledata.truffle.TruffleData.ProjectNode;

/**
 * Exact lengths fold to constants after the receiver has enforced its contract (including live
 * views).
 */
@GenerateInline(false)
@GenerateUncached
@Introspectable
@ImportStatic(Accessor.class)
public abstract class ReadLengthNode extends Node {
  public abstract int execute(Object row, int index);

  public static ReadLengthNode create() {
    return ReadLengthNodeGen.create();
  }

  @Specialization(
      guards = {"index == cachedIndex", "bound(accessor, row)"},
      limit = "3")
  static int accessed(
      Object row,
      int index,
      @Cached("index") int cachedIndex,
      @Cached("bind(row, cachedIndex)") Accessor accessor) {
    CompilerAsserts.partialEvaluationConstant(accessor);
    return accessor.lengthBound(row);
  }

  @Specialization(
      guards = {"data.getSchema(row) == schema", "index == cachedIndex"},
      limit = "3")
  static int cached(
      Object row,
      int index,
      @CachedLibrary("row") DataLibrary data,
      @Cached("data.getSchema(row)") Schema schema,
      @Cached("index") int cachedIndex,
      @Cached.Shared("project") @Cached ProjectNode project,
      @Cached.Shared("arrays") @CachedLibrary(limit = "3") InteropLibrary arrays) {
    CompilerAsserts.partialEvaluationConstant(schema);
    CompilerAsserts.partialEvaluationConstant(cachedIndex);
    return length(data.read(row, cachedIndex), schema.field(cachedIndex), project, arrays);
  }

  @Specialization(replaces = {"accessed", "cached"})
  static int generic(
      Object row,
      int index,
      @CachedLibrary(limit = "3") DataLibrary data,
      @Cached.Shared("project") @Cached ProjectNode project,
      @Cached.Shared("arrays") @CachedLibrary(limit = "3") InteropLibrary arrays) {
    return length(data.read(row, index), data.getSchema(row).field(index), project, arrays);
  }

  private static int length(
      Object value, Field field, ProjectNode project, InteropLibrary arrays) {
    var bounds = field.constraints().length();
    if (value instanceof String text) {
      if (bounds != null && bounds.exact()) return bounds.min();
      return TruffleValues.stringLength(
          text, bounds == null ? Constraints.LengthUnit.UTF16 : bounds.unit());
    }
    if (value instanceof DataArray array) {
      return bounds != null && bounds.exact() ? bounds.min() : array.size();
    }
    Object guest = project.execute(value);
    if (arrays.hasArrayElements(guest)) {
      try {
        int size = Math.toIntExact(arrays.getArraySize(guest));
        return bounds != null && bounds.exact() ? bounds.min() : size;
      } catch (UnsupportedMessageException e) {
        throw new ContractViolation("Array length unavailable");
      }
    }
    throw new ContractViolation("Expected a present non-null string or array");
  }

  /** Bounded length reader whose DSL caches can be stored in a caller node. */
  @GenerateInline
  @GenerateCached(false)
  @GenerateUncached
  @ImportStatic(Accessor.class)
  public abstract static class InlineReader extends Node {
    public abstract int execute(Node node, Object row, int index);

    @Specialization(
        guards = {"index == cachedIndex", "bound(accessor, row)"},
        limit = "3")
    static int accessedInline(
        Object row,
        int index,
        @Cached("index") int cachedIndex,
        @Cached("bind(row, cachedIndex)") Accessor accessor) {
      return ReadLengthNode.accessed(row, index, cachedIndex, accessor);
    }

    @Specialization(
        guards = {"data.getSchema(row) == schema", "index == cachedIndex"},
        limit = "3")
    static int cachedInline(
        Object row,
        int index,
        @CachedLibrary("row") DataLibrary data,
        @Cached("data.getSchema(row)") Schema schema,
        @Cached("index") int cachedIndex,
        @Cached.Shared("project") @Cached ProjectNode project,
        @Cached.Shared("arrays") @CachedLibrary(limit = "3") InteropLibrary arrays) {
      return ReadLengthNode.cached(row, index, data, schema, cachedIndex, project, arrays);
    }

    @Specialization(replaces = {"accessedInline", "cachedInline"})
    static int genericInline(
        Object row,
        int index,
        @CachedLibrary(limit = "3") DataLibrary data,
        @Cached.Shared("project") @Cached ProjectNode project,
        @Cached.Shared("arrays") @CachedLibrary(limit = "3") InteropLibrary arrays) {
      return ReadLengthNode.generic(row, index, data, project, arrays);
    }
  }
}
