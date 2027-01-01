package dev.elide.truffledata;

import java.math.BigInteger;
import java.util.*;
import org.jspecify.annotations.Nullable;

/**
 * An owned, read-only snapshot of named and indexed values. Containers use reference identity.
 * Cycles and aliases point directly at the same {@link Node}. Unlike a row or an owned array, a
 * graph need not be a tree and is never recursively validated or hashed.
 */
public final class DataGraph {
  private final Object root;
  private final List<Node> nodes;

  private DataGraph(Object root, List<Node> nodes) {
    this.root = root;
    this.nodes = List.copyOf(nodes);
  }

  /** A scalar or a node. Data null and missing are explicit, distinct values. */
  public Object root() {
    return root;
  }

  /** Each reachable container exactly once, in discovery order. */
  public List<Node> nodes() {
    return nodes;
  }

  /** Marker for absent positions in a dense input list. Only valid inside lists. */
  public static final class Hole {
    public static final Hole INSTANCE = new Hole();

    private Hole() {}
  }

  /**
   * Optional host adapter for a container with a format-specific shape. Describe immediate edges
   * only. The snapshot visits each source once, even when an edge refers back to this source.
   */
  @FunctionalInterface
  public interface Source {
    void describe(Sink sink);
  }

  /** A container with named members and optionally a dense, sparse or byte sequence. */
  public static final class Node {
    private final int id;
    private final Map<String, Object> fields = new LinkedHashMap<>();
    private long length = -1;
    private @Nullable Object storage;

    private Node(int id) {
      this.id = id;
    }

    /** Index in the owning snapshot's node list, local to that snapshot. */
    public int id() {
      return id;
    }

    /** Member names in source order. Includes present decimal indices for sparse arrays. */
    public Set<String> memberNames() {
      return Collections.unmodifiableSet(fields.keySet());
    }

    /** Java null denotes an absent member. Explicit null is {@link DataNull#INSTANCE}. */
    public @Nullable Object member(String name) {
      return fields.get(name);
    }

    /** Logical length, or -1 if the node has no indexed elements. */
    public long length() {
      return length;
    }

    /** Whether indices are resolved by decimal member name. */
    public boolean isSparse() {
      return length >= 0 && storage == null;
    }

    /** Java null denotes a hole or an out-of-bounds index. Byte elements are unsigned. */
    public @Nullable Object element(long index) {
      if (!isSparse()) return denseElement(index);
      return index >= 0 && index < length ? member(Long.toString(index)) : null;
    }

    /** Read only direct list or byte storage. Sparse nodes return null without a name lookup. */
    public @Nullable Object denseElement(long index) {
      if (index < 0 || index >= length) return null;
      if (storage instanceof byte[] bytes) return Byte.toUnsignedInt(bytes[(int) index]);
      if (storage instanceof Object[] values) return values[(int) index];
      return null;
    }
  }

  /** A single node's output, valid only during its synchronous {@link Source#describe} call. */
  public static final class Sink {
    private @Nullable Builder owner;
    private final Node node;

    private Sink(Builder owner, Node node) {
      this.owner = owner;
      this.node = node;
    }

    private Builder builder() {
      if (owner == null) throw new IllegalStateException("Graph sink is closed");
      return owner;
    }

    public void member(String name, @Nullable Object value) {
      Builder graph = builder();
      if (node.fields.containsKey(Objects.requireNonNull(name)))
        throw new ContractViolation("Duplicate graph member");
      node.fields.put(name, graph.reference(value));
    }

    public void members(Map<?, ?> fields) {
      builder();
      for (var entry : fields.entrySet()) {
        if (!(entry.getKey() instanceof String name))
          throw new ContractViolation("Graph members require string names");
        member(name, entry.getValue());
      }
    }

    /** Supply all indexed values once. A node may also have named members. */
    public void elements(List<?> values) {
      Builder graph = builder();
      int count = values.size();
      if (node.length >= 0 || count > graph.remaining)
        throw new ContractViolation("Duplicate or oversized graph sequence");
      Object[] elements = new Object[count];
      node.length = count;
      node.storage = elements;
      int i = 0;
      for (Object value : values) {
        if (value == Hole.INSTANCE) graph.charge();
        else elements[i] = graph.reference(value);
        i++;
      }
    }

    /** Use decimal member names for present indices. No allocation depends on this length. */
    public void sparse(long length) {
      builder();
      if (node.length >= 0 || length < 0) throw new ContractViolation("Invalid sparse length");
      node.length = length;
    }
  }

  /** Snapshot a graph with the default core cell limit. */
  public static DataGraph snapshot(@Nullable Object root) {
    return snapshot(root, Limits.DEFAULT.maxCells());
  }

  /**
   * Counts the root and every member or list position, including aliases and holes. A byte array
   * counts as one value and is copied once. Apply byte limits at the input boundary. Do not mutate
   * host containers during capture.
   */
  public static DataGraph snapshot(@Nullable Object root, long maxCells) {
    if (maxCells < 1) throw new IllegalArgumentException("Invalid graph cell limit");
    Builder builder = new Builder(maxCells);
    Object value = builder.reference(root);
    // Register each container before visiting its children. This also handles a long chain
    // of back-references without recursion proportional to graph depth.
    while (!builder.pending.isEmpty()) {
      Object source = builder.pending.removeFirst();
      builder.populate(source, Objects.requireNonNull(builder.seen.get(source)));
    }
    return new DataGraph(value, builder.nodes);
  }

  private static final class Builder {
    final IdentityHashMap<Object, Node> seen = new IdentityHashMap<>();
    final ArrayDeque<Object> pending = new ArrayDeque<>();
    final List<Node> nodes = new ArrayList<>();
    long remaining;

    Builder(long limit) {
      remaining = limit;
    }

    void charge() {
      if (remaining == 0) throw new ContractViolation("Graph cell limit");
      remaining--;
    }

    Object reference(@Nullable Object source) {
      charge();
      if (source == null) return DataNull.INSTANCE;
      if (source instanceof BigInteger n) return Values.normalize(n);
      if (source instanceof Character c) return c.toString();
      if (source instanceof String
          || source instanceof Boolean
          || source instanceof Long
          || source instanceof Integer
          || source instanceof Double
          || source instanceof Byte
          || source instanceof Short
          || source instanceof Float
          || source instanceof ExactNumber
          || source == DataNull.INSTANCE
          || source == Missing.INSTANCE) return source;
      Node node = seen.get(source);
      if (node == null) {
        node = new Node(nodes.size());
        seen.put(source, node);
        nodes.add(node);
        pending.addLast(source);
      }
      return node;
    }

    void populate(Object source, Node node) {
      Sink sink = new Sink(this, node);
      try {
        switch (source) {
          case Source container -> container.describe(sink);
          case Map<?, ?> fields -> sink.members(fields);
          case List<?> list -> sink.elements(list);
          case byte[] bytes -> {
            node.storage = bytes.clone();
            node.length = bytes.length;
          }
          default -> throw new ContractViolation("Unsupported graph value");
        }
      } finally {
        sink.owner = null;
      }
    }
  }
}
