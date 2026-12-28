package dev.elide.truffledata;

import com.oracle.truffle.api.dsl.*;
import com.oracle.truffle.api.library.CachedLibrary;
import com.oracle.truffle.api.nodes.*;

/** Bounded schema/ordinal PIC. The generic path preserves all null/type checks. */
@GenerateInline(false)
@Introspectable
@GenerateUncached
@ImportStatic(Accessor.class)
public abstract class ReadLongNode extends Node {
  public abstract long execute(Object row, int index);

  public static ReadLongNode create() {
    return ReadLongNodeGen.create();
  }

  @Specialization(
      guards = {"index == cachedIndex", "bound(accessor, row)"},
      limit = "3")
  static long accessed(
      Object row,
      int index,
      @Cached("index") int cachedIndex,
      @Cached("bind(row, cachedIndex)") Accessor accessor) {
    com.oracle.truffle.api.CompilerAsserts.partialEvaluationConstant(accessor);
    try {
      long value = accessor.readLongBound(Accessor.unwrapRow(row));
      if (Accessor.STRICT) Accessor.audit(accessor, value);
      return value;
    } catch (UnexpectedResultException e) {
      throw new ContractViolation("Expected a present, non-null INT64");
    }
  }

  @Specialization(
      guards = {
        "data.getSchema(row) == schema",
        "index == cachedIndex",
        "requiredLong(schema, cachedIndex)"
      },
      limit = "3")
  static long required(
      Object row,
      int index,
      @CachedLibrary("row") DataLibrary data,
      @Cached("data.getSchema(row)") Schema schema,
      @Cached("index") int cachedIndex) {
    com.oracle.truffle.api.CompilerAsserts.partialEvaluationConstant(schema);
    com.oracle.truffle.api.CompilerAsserts.partialEvaluationConstant(cachedIndex);
    return checked(data, row, cachedIndex);
  }

  @Specialization(replaces = {"accessed", "required"})
  static long generic(Object row, int index, @CachedLibrary(limit = "3") DataLibrary data) {
    return checked(data, row, index);
  }

  private static long checked(DataLibrary data, Object row, int index) {
    try {
      return data.readLong(row, index);
    } catch (UnexpectedResultException e) {
      throw new ContractViolation("Expected a present, non-null INT64");
    }
  }

  /** Bounded reader whose DSL caches can be stored in a caller node. */
  @GenerateInline
  @GenerateCached(false)
  @GenerateUncached
  @ImportStatic(Accessor.class)
  public abstract static class InlineReader extends Node {
    public abstract long execute(Node node, Object row, int index);

    @Specialization(
        guards = {"index == cachedIndex", "bound(accessor, row)"},
        limit = "3")
    static long accessedInline(
        Object row,
        int index,
        @Cached("index") int cachedIndex,
        @Cached("bind(row, cachedIndex)") Accessor accessor) {
      return ReadLongNode.accessed(row, index, cachedIndex, accessor);
    }

    @Specialization(
        guards = {
          "data.getSchema(row) == schema",
          "index == cachedIndex",
          "requiredLong(schema, cachedIndex)"
        },
        limit = "3")
    static long requiredInline(
        Object row,
        int index,
        @CachedLibrary("row") DataLibrary data,
        @Cached("data.getSchema(row)") Schema schema,
        @Cached("index") int cachedIndex) {
      return ReadLongNode.required(row, index, data, schema, cachedIndex);
    }

    @Specialization(replaces = {"accessedInline", "requiredInline"})
    static long genericInline(Object row, int index, @CachedLibrary(limit = "3") DataLibrary data) {
      return ReadLongNode.generic(row, index, data);
    }
  }
}
