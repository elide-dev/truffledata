package dev.elide.truffledata.truffle;

import com.oracle.truffle.api.CompilerDirectives.TruffleBoundary;
import com.oracle.truffle.api.interop.*;
import com.oracle.truffle.api.library.ExportLibrary;
import com.oracle.truffle.api.library.ExportMessage;
import com.oracle.truffle.api.utilities.TriState;
import dev.elide.truffledata.DataArray;
import dev.elide.truffledata.DataGraph;
import org.jspecify.annotations.Nullable;

/** Read-only guest views of format-independent core graphs. */
public final class TruffleGraph {
  private TruffleGraph() {}

  /**
   * Wrap an existing snapshot or capture a host graph. Each node gets one wrapper per projection.
   * Neither reading a reference nor following a cycle needs a map lookup by host identity.
   */
  @TruffleBoundary
  public static Object guest(@Nullable Object source) {
    DataGraph graph = source instanceof DataGraph g ? g : DataGraph.snapshot(source);
    Value[] views = new Value[graph.nodes().size()];
    for (DataGraph.Node node : graph.nodes()) views[node.id()] = new Value(node, views);
    return project(graph.root(), views);
  }

  private static Object project(Object value, Value[] views) {
    return value instanceof DataGraph.Node node ? views[node.id()] : TruffleData.guest(value);
  }

  @ExportLibrary(InteropLibrary.class)
  static final class Value implements TruffleObject {
    final DataGraph.Node node;
    private final Value[] views;

    Value(DataGraph.Node node, Value[] views) {
      this.node = node;
      this.views = views;
    }

    @ExportMessage
    TriState isIdenticalOrUndefined(Object other) {
      return other instanceof Value ? TriState.valueOf(this == other) : TriState.UNDEFINED;
    }

    @ExportMessage
    int identityHashCode() {
      return System.identityHashCode(this);
    }

    @ExportMessage
    boolean hasMembers() {
      return true;
    }

    @ExportMessage
    @TruffleBoundary
    Object getMembers(boolean includeInternal) {
      return TruffleData.guest(DataArray.copyOf(node.memberNames()));
    }

    @ExportMessage
    @TruffleBoundary
    boolean isMemberReadable(String name) {
      return node.member(name) != null;
    }

    @ExportMessage
    @TruffleBoundary(transferToInterpreterOnException = false)
    Object readMember(String name) throws UnknownIdentifierException {
      Object value = node.member(name);
      if (value == null) throw UnknownIdentifierException.create(name);
      return project(value, views);
    }

    @ExportMessage
    boolean hasArrayElements() {
      return node.length() >= 0;
    }

    @ExportMessage
    long getArraySize() throws UnsupportedMessageException {
      if (node.length() < 0) throw UnsupportedMessageException.create();
      return node.length();
    }

    @TruffleBoundary
    private @Nullable Object sparse(long index) {
      return node.element(index);
    }

    private @Nullable Object element(long index) {
      return node.isSparse() ? sparse(index) : node.denseElement(index);
    }

    @ExportMessage
    boolean isArrayElementReadable(long index) {
      return element(index) != null;
    }

    @ExportMessage
    Object readArrayElement(long index)
        throws InvalidArrayIndexException, UnsupportedMessageException {
      if (!hasArrayElements()) throw UnsupportedMessageException.create();
      Object value = element(index);
      if (value == null) throw InvalidArrayIndexException.create(index);
      return project(value, views);
    }
  }
}
