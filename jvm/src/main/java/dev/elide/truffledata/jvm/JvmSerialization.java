package dev.elide.truffledata.jvm;

import static java.io.ObjectStreamConstants.*;

import dev.elide.truffledata.ContractViolation;
import dev.elide.truffledata.DataGraph;
import dev.elide.truffledata.DataNull;
import dev.elide.truffledata.Limits;
import java.lang.invoke.MethodHandles;
import java.lang.invoke.VarHandle;
import java.nio.BufferUnderflowException;
import java.nio.ByteBuffer;
import java.nio.ByteOrder;
import java.nio.charset.StandardCharsets;
import java.util.*;
import org.jspecify.annotations.Nullable;

/**
 * One Java Object Serialization root, represented as an inert graph. Neither direction loads
 * classes named by the stream, instantiates them, or invokes Java serialization methods.
 */
public final class JvmSerialization {
  private JvmSerialization() {}

  private static final VarHandle SHORT =
      MethodHandles.byteArrayViewVarHandle(short[].class, ByteOrder.BIG_ENDIAN);
  private static final VarHandle INT =
      MethodHandles.byteArrayViewVarHandle(int[].class, ByteOrder.BIG_ENDIAN);
  private static final VarHandle LONG =
      MethodHandles.byteArrayViewVarHandle(long[].class, ByteOrder.BIG_ENDIAN);

  /** Limits for the entire stream, including descriptors, inherited slots and references. */
  public record Budget(int bytes, int items, int depth) {
    public static final Budget DEFAULT = new Budget(16 << 20, (int) Limits.DEFAULT.maxCells(), 64);

    public Budget {
      if (bytes < 1 || items < 1 || depth < 0 || depth > 128)
        throw new IllegalArgumentException("Invalid JVM serialization budget");
    }
  }

  /**
   * Optional notifications after the complete stream passes validation. Both methods are inert
   * unless explicitly overridden. Embedders own their bindings and any allowlist decisions.
   */
  public interface Embedder {
    default void resolveClass(Descriptor descriptor) {}

    default void onDeserialize(Instance instance) {}
  }

  public enum Kind {
    NON_SERIALIZABLE(0),
    SERIALIZABLE(SC_SERIALIZABLE),
    ENUM(SC_SERIALIZABLE | SC_ENUM);

    private final int flags;

    Kind(int flags) {
      this.flags = flags;
    }

    private static Kind of(int flags) {
      for (Kind kind : values()) if (kind.flags == flags) return kind;
      throw new ContractViolation("Unsupported JVM serialization flags");
    }
  }

  /** A field in stream order with a JVM signature such as I, Ljava/lang/String; or [D. */
  public record Field(String name, String signature) {
    public Field {
      if (name.isEmpty() || !validType(signature, '/'))
        throw new ContractViolation("Invalid JVM field");
    }

    private char code() {
      return signature.charAt(0);
    }
  }

  private static boolean validType(String type, char separator) {
    int i = 0;
    while (i < type.length() && type.charAt(i) == '[') if (++i > 255) return false;
    if (i == type.length()) return false;
    if (type.charAt(i) == 'L') {
      if (!type.endsWith(";")) return false;
      // Field signatures use JVM internal names. Array class names use binary names.
      int start = ++i;
      for (; i < type.length() - 1; i++) {
        char c = type.charAt(i);
        if (c == separator) {
          if (i == start) return false;
          start = i + 1;
        } else if (c == ';' || c == '[' || c == '.' || c == '/') return false;
      }
      return i > start;
    }
    return i + 1 == type.length() && "BCDFIJSZ".indexOf(type.charAt(i)) >= 0;
  }

  private static boolean reference(char code) {
    return code == '[' || code == 'L';
  }

  /** A class description from the wire, independent of any local definition. */
  public record Descriptor(
      String name,
      long serialVersionUID,
      Kind kind,
      List<Field> fields,
      @Nullable Descriptor parent) {
    public Descriptor {
      fields = List.copyOf(fields);
      boolean array = name.startsWith("[");
      if (name.isEmpty()
          || fields.size() > Short.MAX_VALUE
          || (array && (!validType(name, '.') || kind != Kind.SERIALIZABLE || parent != null))
          || ((array || kind != Kind.SERIALIZABLE) && !fields.isEmpty())
          || (kind != Kind.SERIALIZABLE && serialVersionUID != 0)
          || (parent != null
              && (kind == Kind.NON_SERIALIZABLE || parent.kind != kind || parent.isArray())))
        throw new ContractViolation("Invalid JVM class descriptor");

      // Keep the comparison count bounded even for large field tables.
      var names = fields.size() > 8 ? new HashSet<String>() : null;
      boolean references = false;
      for (int i = 0; i < fields.size(); i++) {
        Field f = fields.get(i);
        if (references && !reference(f.code()))
          throw new ContractViolation("Invalid JVM field order");
        if (names == null) {
          for (int j = 0; j < i; j++)
            if (fields.get(j).name.equals(f.name))
              throw new ContractViolation("Duplicate JVM field");
        } else if (!names.add(f.name)) throw new ContractViolation("Duplicate JVM field");
        references = reference(f.code());
      }
    }

    private boolean isArray() {
      return name.startsWith("[");
    }

    private void describe(DataGraph.Sink sink) {
      sink.member("className", name);
      sink.member("serialVersionUID", serialVersionUID);
    }

    private void require(Kind expected, boolean array) {
      if (kind != expected || isArray() != array)
        throw new ContractViolation("Wrong JVM descriptor kind");
    }
  }

  /**
   * Mutable field maps indexed by declaring class name and then by field name. The outer map
   * includes empty slots. Allocate the instance before filling fields to construct cycles.
   */
  public static final class Instance implements DataGraph.Source {
    private final Descriptor descriptor;
    private @Nullable Map<String, Map<String, Object>> fields;
    // A flat class can keep its fully decoded values in descriptor order until
    // someone requests the mutable maps. No input buffer or unread field survives.
    private volatile Object @Nullable [] ordered;
    // Capacity hint only. No part of the input stream is retained.
    private int wireSize;

    public Instance(Descriptor descriptor) {
      this(descriptor, hierarchy(descriptor, 128));
    }

    private Instance(Descriptor descriptor, Object[] values) {
      descriptor.require(Kind.SERIALIZABLE, false);
      this.descriptor = descriptor;
      ordered = values;
    }

    private Instance(Descriptor descriptor, List<Descriptor> slots) {
      descriptor.require(Kind.SERIALIZABLE, false);
      this.descriptor = descriptor;
      fields = new LinkedHashMap<>();
      for (Descriptor d : slots) fields.put(d.name, new LinkedHashMap<>());
    }

    public Descriptor descriptor() {
      return descriptor;
    }

    public Map<String, Map<String, Object>> fields() {
      if (ordered != null) materialize();
      return Objects.requireNonNull(fields);
    }

    private synchronized void materialize() {
      Object[] values = ordered;
      if (values == null) return;
      var slot = new LinkedHashMap<String, Object>();
      for (int i = 0; i < values.length; i++) slot.put(descriptor.fields.get(i).name, values[i]);
      fields = new LinkedHashMap<>();
      fields.put(descriptor.name, slot);
      ordered = null;
    }

    @Override
    public void describe(DataGraph.Sink sink) {
      descriptor.describe(sink);
      sink.member("fields", fields());
    }
  }

  /** Array contents are mutable and use the exact boxed type for primitive elements. */
  public static final class ArrayValue implements DataGraph.Source {
    private final Descriptor descriptor;
    private final List<Object> elements;
    private int wireSize;

    public ArrayValue(Descriptor descriptor) {
      this(descriptor, 0);
    }

    private ArrayValue(Descriptor descriptor, int capacity) {
      descriptor.require(Kind.SERIALIZABLE, true);
      this.descriptor = descriptor;
      elements =
          descriptor.name.equals("[B")
              ? new ByteElements()
              : capacity == 0 ? new ArrayList<>() : new ArrayList<>(capacity);
    }

    public Descriptor descriptor() {
      return descriptor;
    }

    public List<Object> elements() {
      return elements;
    }

    @Override
    public void describe(DataGraph.Sink sink) {
      descriptor.describe(sink);
      sink.elements(elements);
    }
  }

  // Preserve the signed, mutable List view while keeping ordinary byte arrays contiguous.
  // As for other primitive arrays, invalid edits are allowed until the next encode.
  private static final class ByteElements extends AbstractList<Object> implements RandomAccess {
    private static final byte[] EMPTY = new byte[0];
    private byte[] data = EMPTY;
    private int count;
    private @Nullable List<Object> expanded;

    private List<Object> expand() {
      if (expanded == null) {
        expanded = new ArrayList<>(this);
        data = EMPTY;
      }
      return expanded;
    }

    @Override
    public int size() {
      return expanded == null ? count : expanded.size();
    }

    @Override
    public Object get(int index) {
      if (expanded != null) return expanded.get(index);
      return data[Objects.checkIndex(index, count)];
    }

    @Override
    public Object set(int index, Object value) {
      if (expanded != null || !(value instanceof Byte b)) return expand().set(index, value);
      byte old = data[Objects.checkIndex(index, count)];
      data[index] = b;
      return old;
    }

    @Override
    public void add(int index, Object value) {
      if (expanded != null || !(value instanceof Byte b)) expand().add(index, value);
      else {
        Objects.checkIndex(index, count + 1);
        if (count == data.length)
          data = Arrays.copyOf(data, Math.clamp(1L + count + (count >> 1), 8, Integer.MAX_VALUE));
        System.arraycopy(data, index, data, index + 1, count - index);
        data[index] = b;
        count++;
      }
      modCount++;
    }

    @Override
    public Object remove(int index) {
      Object value = get(index);
      removeRange(index, index + 1);
      return value;
    }

    @Override
    protected void removeRange(int from, int to) {
      if (expanded != null) expanded.subList(from, to).clear();
      else {
        Objects.checkFromToIndex(from, to, count);
        System.arraycopy(data, to, data, from, count - to);
        count -= to - from;
      }
      modCount++;
    }
  }

  public record EnumValue(Descriptor descriptor, String name) implements DataGraph.Source {
    public EnumValue {
      descriptor.require(Kind.ENUM, false);
      if (name.isEmpty()) throw new ContractViolation("Empty JVM enum constant name");
    }

    @Override
    public void describe(DataGraph.Sink sink) {
      descriptor.describe(sink);
      sink.member("name", name);
    }
  }

  public record ClassValue(Descriptor descriptor) implements DataGraph.Source {
    @Override
    public void describe(DataGraph.Sink sink) {
      descriptor.describe(sink);
    }
  }

  /**
   * Immutable wire layouts for frequent descriptors. Hints never bind Java classes or restrict the
   * accepted stream types. Only immutable metadata is shared between calls.
   */
  public static final class Plan {
    private final Budget budget;
    private final Layout[] layouts;
    private final Map<String, Layout> byName;

    private Plan(List<Descriptor> descriptors, Budget budget) {
      this.budget = Objects.requireNonNull(budget);
      var names = new HashMap<String, Layout>();
      layouts = new Layout[descriptors.size()];
      for (int i = 0; i < layouts.length; i++) {
        Layout layout = new Layout(descriptors.get(i), i);
        if (names.put(layout.type.name, layout) != null)
          throw new IllegalArgumentException("Duplicate JVM plan class name");
        layouts[i] = layout;
      }
      byName = Map.copyOf(names);
    }

    // Small flat graphs can use an in-order handle array. Bound both its size and the
    // writer's identity searches. All more general streams keep the usual traversal.
    private static final int INLINE_HANDLES = 128;

    private @Nullable Layout match(byte[] input, int at) {
      for (Layout layout : layouts) {
        if (layout.matches(input, at)) return layout;
      }
      return null;
    }

    // One root or array element, descriptor, slot and all fields per row. The descriptor
    // body is charged once. The array adds its root, its own descriptor and a null parent.
    private boolean accepts(Layout row, int count, boolean array) {
      return row.codes != null
          && count > 0
          && count <= INLINE_HANDLES / (1 + row.references)
          && (!array || !row.absolute)
          && budget.depth >= (array ? 3 : 2)
          && row.signatureChars <= budget.bytes
          && budget.items >= (long) row.items + (array ? 3 : 0) + count * (3L + row.codes.length);
    }

    // Match the complete wire layout before consuming a row. Null requests a fresh
    // ordinary traversal, including for references back into the descriptor itself.
    private @Nullable Object readFlat(byte[] bytes, @Nullable Session session) {
      if (layouts.length > 8 || bytes.length < 6 || (bytes[4] != TC_OBJECT && bytes[4] != TC_ARRAY))
        return null;
      var input = ByteBuffer.wrap(bytes);
      if (input.getShort() != STREAM_MAGIC || input.getShort() != STREAM_VERSION) return null;
      Layout row = match(bytes, 5);
      if (row == null) return null;
      int count = 1;
      ArrayValue array = null;
      if (bytes[4] == TC_ARRAY) {
        if (!row.objectArray) return null;
        input.position(5 + row.wire.length);
        count = input.getInt();
        if (count <= 0 || input.get() != TC_OBJECT) return null;
        if (count > INLINE_HANDLES) return null;
        array = new ArrayValue(row.type, count);
        row = match(bytes, input.position());
        if (row == null) return null;
      }
      if (!accepts(row, count, array != null)) return null;
      input.position((array == null ? 5 : input.position()) + row.wire.length);
      // An array contributes two handles before the row descriptor (type and array).
      // The remaining handles identify rows and fresh string values in stream order.
      int first = baseWireHandle + (array == null ? 0 : 2) + row.decoded.length;
      Object[] handles =
          array == null
              ? null
              : session == null ? new Object[count * (1 + row.references)] : session.handles;
      int used = 0;
      try {
        char[] codes = Objects.requireNonNull(row.codes);
        for (int i = 0; i < count; i++) {
          if (i > 0
              && (input.get() != TC_OBJECT
                  || input.get() != TC_REFERENCE
                  || input.getInt() != baseWireHandle + 2)) return null;
          var values = new Object[codes.length];
          var instance = new Instance(row.type, values);
          if (handles != null) handles[used++] = instance;
          for (int j = 0; j < codes.length; j++) {
            if (codes[j] != 'L') {
              values[j] = Reader.primitive(input, codes[j]);
              continue;
            }
            switch (input.get()) {
              case TC_NULL -> values[j] = DataNull.INSTANCE;
              case TC_STRING -> {
                int length = input.getChar();
                int start = input.position();
                if (length > input.remaining()) return null;
                input.position(start + length);
                values[j] = ModifiedUtf.read(bytes, start, start + length);
                if (handles != null) handles[used++] = values[j];
              }
              case TC_REFERENCE -> {
                int index = input.getInt() - first;
                if (handles == null) {
                  // A self-reference needs no table. Other aliases use ordinary traversal.
                  if (index != 0) return null;
                  values[j] = instance;
                } else {
                  if (index < 0 || index >= used) return null;
                  values[j] = handles[index];
                }
              }
              default -> {
                return null;
              }
            }
          }
          if (array == null) {
            instance.wireSize = bytes.length;
            return input.hasRemaining() ? null : instance;
          }
          array.elements.add(instance);
        }
        if (array != null) array.wireSize = bytes.length;
        return input.hasRemaining() ? null : array;
      } finally {
        if (session != null && handles != null) Arrays.fill(handles, 0, used, null);
      }
    }

    private @Nullable Layout find(Descriptor d) {
      Layout layout = byName.get(d.name);
      return layout != null && (d == layout.type || d == layout.encoded[0]) ? layout : null;
    }

    private byte @Nullable [] writeFlat(Object root, @Nullable Session session) {
      int hint = 0;
      Layout array = null;
      int count = 1;
      List<Object> elements = List.of();
      if (root instanceof ArrayValue value) {
        hint = value.wireSize;
        array = find(value.descriptor);
        if (array == null || !array.objectArray) return null;
        elements = value.elements;
        count = elements.size();
        if (count == 0) return null;
        root = elements.getFirst();
      }
      if (!(root instanceof Instance head)) return null;
      Descriptor type = head.descriptor;
      Layout row = find(type);
      if (row == null || !accepts(row, count, array != null)) return null;
      char[] codes = Objects.requireNonNull(row.codes);
      Object[] metadata = type == row.type ? row.decoded : row.encoded;
      int first = baseWireHandle + (array == null ? 0 : 2) + metadata.length;
      Object[] handles =
          array == null
              ? null
              : session == null ? new Object[count * (1 + row.references)] : session.handles;
      int used = 0;
      try {
        // A decoded size usually gives an exact allocation. Bound stale hints after edits.
        // Every variable-length write still checks space and can retry the general codec.
        long fixed =
            5L
                + row.wire.length
                + (array == null ? 0 : 5L + array.wire.length)
                + (count - 1) * 6
                + (long) count * row.primitiveBytes;
        if (fixed > budget.bytes) return null;
        if (array == null) hint = head.wireSize;
        int limit =
            (int)
                Math.min(
                    budget.bytes,
                    hint >= fixed && hint <= fixed + 256L * count * row.references
                        ? hint
                        : fixed + count * row.references * 8);
        byte[] bytes = new byte[limit];
        SHORT.set(bytes, 0, STREAM_MAGIC);
        SHORT.set(bytes, 2, STREAM_VERSION);
        int pos = 4;
        if (array != null) {
          bytes[pos++] = TC_ARRAY;
          System.arraycopy(array.wire, 0, bytes, pos, array.wire.length);
          pos += array.wire.length;
          INT.set(bytes, pos, count);
          pos += 4;
        }
        bytes[pos++] = TC_OBJECT;
        System.arraycopy(row.wire, 0, bytes, pos, row.wire.length);
        pos += row.wire.length;
        for (int i = 0; i < count; i++) {
          Instance instance = head;
          if (i > 0 && handles != null) {
            if (!(elements.get(i) instanceof Instance item) || item.descriptor != type) return null;
            instance = item;
            for (int h = 0; h < used; h++) if (handles[h] == instance) return null;
            if (limit - pos < 6) return null;
            bytes[pos++] = TC_OBJECT;
            bytes[pos++] = TC_REFERENCE;
            INT.set(bytes, pos, baseWireHandle + 2);
            pos += 4;
          }
          // Only the decoder populates ordered slots. Any exposure of the editable maps
          // invalidates this path and requires the general writer's field/type checks.
          Object[] values = instance.ordered;
          if (values == null || limit - pos < row.primitiveBytes) return null;
          if (handles != null) handles[used++] = instance;
          for (int j = 0; j < codes.length; j++) {
            Object value = values[j];
            switch (codes[j]) {
              case 'Z' -> bytes[pos++] = (byte) ((Boolean) value ? 1 : 0);
              case 'B' -> bytes[pos++] = (Byte) value;
              case 'C', 'S' -> {
                short v = codes[j] == 'C' ? (short) (char) (Character) value : (Short) value;
                SHORT.set(bytes, pos, v);
                pos += 2;
              }
              case 'F', 'I' -> {
                int v = codes[j] == 'F' ? Float.floatToRawIntBits((Float) value) : (Integer) value;
                INT.set(bytes, pos, v);
                pos += 4;
              }
              case 'D', 'J' -> {
                long v =
                    codes[j] == 'D' ? Double.doubleToRawLongBits((Double) value) : (Long) value;
                LONG.set(bytes, pos, v);
                pos += 8;
              }
              default -> {
                if (pos == limit) return null;
                if (value == DataNull.INSTANCE) {
                  bytes[pos++] = TC_NULL;
                  continue;
                }
                int h = 0;
                if (handles != null) {
                  while (h < used && handles[h] != value) h++;
                }
                if (handles == null ? value == instance : h < used) {
                  if (limit - pos < 5) return null;
                  bytes[pos++] = TC_REFERENCE;
                  INT.set(bytes, pos, first + h);
                  pos += 4;
                } else if (value instanceof String text) {
                  for (int k = 1; k < metadata.length; k++) if (metadata[k] == value) return null;
                  int n = text.length();
                  if (n > 65535 || n > limit - pos - 3) return null;
                  bytes[pos++] = TC_STRING;
                  SHORT.set(bytes, pos, (short) n);
                  pos += 2;
                  if (!Writer.copyAscii(text, bytes, pos)) return null;
                  pos += n;
                  if (handles != null) handles[used++] = text;
                  else {
                    // The same string in an earlier slot requires a reference on the wire.
                    for (int k = codes.length - row.references; k < j; k++)
                      if (values[k] == text) return null;
                  }
                } else return null;
              }
            }
          }
        }
        return pos < limit ? Arrays.copyOf(bytes, pos) : bytes;
      } finally {
        if (session != null && handles != null) Arrays.fill(handles, 0, used, null);
      }
    }

    /** Compile one hint per class name. Reuse the same descriptors for planned writes. */
    public static Plan compile(List<Descriptor> descriptors, Budget budget) {
      return new Plan(List.copyOf(descriptors), budget);
    }

    public Budget budget() {
      return budget;
    }

    public Object decode(byte[] bytes) {
      return decode(bytes, null);
    }

    public Object decode(byte[] bytes, @Nullable Embedder embedder) {
      return JvmSerialization.decode(bytes, budget, embedder, this, null);
    }

    public byte[] encode(@Nullable Object value) {
      return JvmSerialization.encode(value, budget, this, null);
    }

    /** Create a runtime workspace for repeated calls on one thread. */
    public Session newSession() {
      return new Session(this);
    }
  }

  /**
   * A thread-confined codec workspace. Returned streams and graphs are owned independently, so a
   * subsequent call never invalidates a result. Keep the session out of the image heap.
   */
  public static final class Session {
    private final Plan plan;
    private final Thread owner = Thread.currentThread();
    private final Object[] handles = new Object[Plan.INLINE_HANDLES];
    private final char[] chars = new char[1024];

    private Session(Plan plan) {
      this.plan = plan;
    }

    private void checkThread() {
      if (Thread.currentThread() != owner)
        throw new IllegalStateException("Wrong JVM session thread");
    }

    public Object decode(byte[] bytes) {
      checkThread();
      return JvmSerialization.decode(bytes, plan.budget, null, plan, this);
    }

    public byte[] encode(@Nullable Object value) {
      checkThread();
      return JvmSerialization.encode(value, plan.budget, plan, this);
    }
  }

  // Compile through the ordinary writer and reader. The wire includes the null superclass
  // terminator. A layout with internal TC_REFERENCEs is valid only at the original handle base.
  private static final class Layout {
    final int ordinal;
    final Descriptor type;
    final byte[] wire;
    final Object[] encoded;
    final Object[] decoded;
    final int items;
    final int signatureChars;
    final int depth;
    final boolean absolute;
    final boolean objectArray;
    final char @Nullable [] codes;
    final int references;
    final int primitiveBytes;

    Layout(Descriptor hint, int ordinal) {
      this.ordinal = ordinal;
      var limit = new Budget(Integer.MAX_VALUE, Integer.MAX_VALUE, 128);
      var writer = new Writer(limit, null);
      writer.descriptor(hint, 0);
      wire = Arrays.copyOf(writer.output, writer.used);
      absolute = writer.wroteReference;
      encoded = new Object[writer.handles.size()];
      writer.handles.forEach((v, handle) -> encoded[handle - baseWireHandle] = v);
      // Decode each template independently. In particular, equal signature constants from two
      // different templates must never turn two fresh wire handles into a single Java object.
      var reader = new Reader(wire, limit, null);
      type = reader.required(0);
      decoded = reader.handles.toArray();
      items = limit.items - reader.remaining - 1; // descriptor visit already charged at lookup
      signatureChars = limit.bytes - reader.signatureChars;
      depth = hierarchy(type, 128).size();
      objectArray = type.isArray() && type.name.charAt(1) == 'L';
      char[] fields = new char[type.fields.size()];
      boolean flat = type.kind == Kind.SERIALIZABLE && !type.isArray() && depth == 1;
      int refs = 0;
      int bytes = 0;
      for (int i = 0; i < fields.length; i++) {
        char c = fields[i] = type.fields.get(i).code();
        switch (c) {
          case '[' -> flat = false;
          case 'L' -> refs++;
          case 'Z', 'B' -> bytes++;
          case 'C', 'S' -> bytes += 2;
          case 'I', 'F' -> bytes += 4;
          case 'J', 'D' -> bytes += 8;
          default -> throw new ContractViolation("Invalid JVM primitive");
        }
      }
      codes = flat ? fields : null;
      references = refs;
      primitiveBytes = bytes;
    }

    boolean matches(byte[] input, int start) {
      return wire.length <= input.length - start
          && Arrays.equals(wire, 0, wire.length, input, start, start + wire.length);
    }
  }

  public static Object decode(byte[] bytes) {
    return decode(bytes, Budget.DEFAULT);
  }

  public static Object decode(byte[] bytes, Budget budget) {
    return decode(bytes, budget, null);
  }

  public static Object decode(byte[] bytes, Embedder embedder) {
    return decode(bytes, Budget.DEFAULT, embedder);
  }

  /**
   * Descriptor notifications precede instance notifications. Each group follows wire handle order,
   * so cyclic graphs are complete when the first instance is delivered.
   */
  public static Object decode(byte[] bytes, Budget budget, @Nullable Embedder embedder) {
    return decode(bytes, budget, embedder, null, null);
  }

  private static Object decode(
      byte[] bytes,
      Budget budget,
      @Nullable Embedder embedder,
      @Nullable Plan plan,
      @Nullable Session session) {
    if (bytes.length > budget.bytes) throw new ContractViolation("JVM byte limit");
    if (bytes.length >= 5 && (bytes[4] == TC_STRING || bytes[4] == TC_LONGSTRING))
      return ModifiedUtf.decode(bytes, session == null ? null : session.chars);
    if (embedder == null && bytes.length >= ByteRoot.HEADER && ByteRoot.matches(bytes))
      return ByteRoot.read(bytes, budget);
    Reader reader;
    Object value;
    try {
      if (plan != null && embedder == null) {
        Object flat = plan.readFlat(bytes, session);
        if (flat != null) return flat;
      }
      reader = new Reader(bytes, budget, plan);
      if (reader.input.getShort() != STREAM_MAGIC || reader.input.getShort() != STREAM_VERSION)
        throw new ContractViolation("Invalid JVM stream header");
      value = reader.read(0);
      if (reader.input.hasRemaining()) throw new ContractViolation("Trailing JVM data");
    } catch (BufferUnderflowException e) {
      throw new ContractViolation("Truncated JVM stream");
    }

    if (embedder != null) {
      for (Object handle : reader.handles)
        if (handle instanceof Descriptor d) embedder.resolveClass(d);
      for (Object handle : reader.handles)
        if (handle instanceof Instance i) embedder.onDeserialize(i);
    }
    return value;
  }

  public static byte[] encode(@Nullable Object value) {
    return encode(value, Budget.DEFAULT);
  }

  public static byte[] encode(@Nullable Object value, Budget budget) {
    return encode(value, budget, null, null);
  }

  private static byte[] encode(
      @Nullable Object value, Budget budget, @Nullable Plan plan, @Nullable Session session) {
    if (value instanceof ArrayValue array
        && array.elements instanceof ByteElements payload
        && payload.expanded == null) return ByteRoot.write(array.descriptor, payload, budget);
    if (value instanceof String text)
      return ModifiedUtf.encode(text, budget.bytes, session == null ? null : session.chars);
    if (plan != null && value != null) {
      byte[] bytes = plan.writeFlat(value, session);
      if (bytes != null) return bytes;
    }
    Writer writer = new Writer(budget, plan);
    writer.bits(STREAM_MAGIC, 2);
    writer.bits(STREAM_VERSION, 2);
    writer.write(value, 0);
    return writer.used == writer.output.length
        ? writer.output
        : Arrays.copyOf(writer.output, writer.used);
  }

  // A standalone byte array has a fixed descriptor layout with two variable
  // fields, the serialVersionUID and element count. Nested arrays, references
  // and embedder notifications continue through the general handle table.
  private static final class ByteRoot {
    private static final byte[] PREFIX = {
      (byte) (STREAM_MAGIC >>> 8),
      (byte) STREAM_MAGIC,
      (byte) (STREAM_VERSION >>> 8),
      (byte) STREAM_VERSION,
      TC_ARRAY,
      TC_CLASSDESC,
      0,
      2,
      '[',
      'B'
    };
    private static final byte[] SUFFIX = {SC_SERIALIZABLE, 0, 0, TC_ENDBLOCKDATA, TC_NULL};

    private static final int UID = PREFIX.length;
    private static final int COUNT = UID + Long.BYTES + SUFFIX.length;
    private static final int HEADER = COUNT + Integer.BYTES;

    static boolean matches(byte[] input) {
      return Arrays.equals(input, 0, UID, PREFIX, 0, PREFIX.length)
          && Arrays.equals(input, UID + Long.BYTES, COUNT, SUFFIX, 0, SUFFIX.length);
    }

    private static void check(int count, Budget budget) {
      // Root, class descriptor, null superclass, then one item per element.
      if (budget.depth < 2 || count > budget.items - 3)
        throw new ContractViolation("JVM structural limit");
      if (count > budget.bytes - HEADER) throw new ContractViolation("JVM byte limit");
    }

    static ArrayValue read(byte[] input, Budget budget) {
      int count = input.length - HEADER;
      if ((int) INT.get(input, COUNT) != count)
        throw new ContractViolation("Invalid JVM array length");
      check(count, budget);
      long uid = (long) LONG.get(input, UID);
      var type = new Descriptor("[B", uid, Kind.SERIALIZABLE, List.of(), null);
      var result = new ArrayValue(type);
      var payload = (ByteElements) result.elements;
      payload.count = count;
      payload.data = Arrays.copyOfRange(input, HEADER, input.length);
      return result;
    }

    static byte[] write(Descriptor type, ByteElements payload, Budget budget) {
      check(payload.count, budget);
      byte[] bytes = new byte[HEADER + payload.count];
      System.arraycopy(PREFIX, 0, bytes, 0, PREFIX.length);
      LONG.set(bytes, UID, type.serialVersionUID);
      System.arraycopy(SUFFIX, 0, bytes, UID + Long.BYTES, SUFFIX.length);
      INT.set(bytes, COUNT, payload.count);
      System.arraycopy(payload.data, 0, bytes, HEADER, payload.count);
      return bytes;
    }
  }

  // TC_REFERENCE can stitch together a deep superclass chain without deep recursion on the wire.
  private static List<Descriptor> hierarchy(Descriptor descriptor, int limit) {
    if (descriptor.parent == null && limit > 0) return List.of(descriptor);
    var result = new ArrayList<Descriptor>();
    var names = new HashSet<String>();
    for (Descriptor d = descriptor; d != null; d = d.parent) {
      if (result.size() >= limit || !names.add(d.name))
        throw new ContractViolation("Invalid or too deep JVM class hierarchy");
      result.add(d);
    }
    Collections.reverse(result);
    return result;
  }

  private abstract static class Traversal {
    final Budget budget;
    int remaining;
    int signatureChars;

    final @Nullable Plan plan;

    Traversal(Budget budget, @Nullable Plan plan) {
      this.plan = plan;
      this.budget = budget;
      remaining = budget.items;
      signatureChars = budget.bytes;
    }

    // A single long type string can be referenced by many distinct field descriptors.
    final void signature(String type) {
      if (type.length() > signatureChars) throw new ContractViolation("JVM field signature limit");
      signatureChars -= type.length();
    }

    final void checkReference(char code, @Nullable Object value) {
      if (code == '['
          && value != null
          && value != DataNull.INSTANCE
          && !(value instanceof ArrayValue))
        throw new ContractViolation("Expected JVM array reference");
    }

    final void charge(Layout layout, int depth) {
      if (layout.depth > budget.depth - depth || layout.items > remaining)
        throw new ContractViolation("JVM structural limit");
      if (layout.signatureChars > signatureChars)
        throw new ContractViolation("JVM field signature limit");
      remaining -= layout.items;
      signatureChars -= layout.signatureChars;
    }

    final void visit(int depth) {
      if (depth > budget.depth || remaining-- == 0)
        throw new ContractViolation("JVM structural limit");
    }
  }

  private static final class Reader extends Traversal {
    final ByteBuffer input;
    final List<Object> handles = new ArrayList<>();

    // A second definition, even if byte-identical, needs fresh object identities. A bit
    // collision for large plans simply selects the ordinary decoder for that descriptor.
    private long matched;

    Reader(byte[] bytes, Budget budget, @Nullable Plan plan) {
      super(budget, plan);
      input = ByteBuffer.wrap(bytes);
    }

    private Object previous() {
      int index = input.getInt() - baseWireHandle;
      if (index < 0 || index >= handles.size() || handles.get(index) == DataNull.INSTANCE)
        throw new ContractViolation("Invalid JVM handle");
      return handles.get(index);
    }

    // Modified UTF-8 encodes UTF-16 code units, including surrogate halves. Only NUL may
    // have an overlong encoding. DataInput.readUTF only handles the shorter wire form.
    private String utf(long length) {
      if (length < 0 || length > input.remaining())
        throw new ContractViolation("Invalid JVM string size");
      int start = input.position();
      int end = start + (int) length;
      input.position(end);
      return ModifiedUtf.read(input.array(), start, end);
    }

    private String string(int tag) {
      if (tag == TC_REFERENCE && previous() instanceof String name) return name;
      if (tag != TC_STRING && tag != TC_LONGSTRING)
        throw new ContractViolation("Expected JVM string");
      String value = utf(tag == TC_STRING ? input.getChar() : input.getLong());
      handles.add(value);
      return value;
    }

    private @Nullable Descriptor descriptor(int depth) {
      visit(depth);
      int tag = input.get();
      if (tag == TC_NULL) return null;
      if (tag == TC_REFERENCE && previous() instanceof Descriptor d) return d;
      if (tag != TC_CLASSDESC) throw new ContractViolation("Expected JVM class descriptor");
      int start = input.position() - 1;
      // Small plans can match the wire directly. Index larger sets by the declared name to
      // bound the work spent looking up a class that has no plan.
      if (plan != null && plan.layouts.length <= 8) {
        for (Layout layout : plan.layouts) {
          if (use(layout, start, depth)) return layout.type;
        }
      }
      String name = utf(input.getChar());
      if (plan != null && plan.layouts.length > 8) {
        Layout layout = plan.byName.get(name);
        if (layout != null && use(layout, start, depth)) return layout.type;
      }
      long uid = input.getLong();
      int index = handles.size();
      handles.add(DataNull.INSTANCE); // reserve until complete, disallow cycles in descriptors
      Kind kind = Kind.of(input.get());
      int count = input.getShort();
      if (count < 0 || count > remaining || count > input.remaining() / 3)
        throw new ContractViolation("Invalid JVM field count");
      var fields = new ArrayList<Field>(count);
      for (int i = 0; i < count; i++) {
        visit(depth);
        char code = (char) input.get();
        String field = utf(input.getChar());
        String type;
        if (reference(code)) {
          visit(depth);
          type = string(input.get());
          signature(type);
          if (type.isEmpty() || type.charAt(0) != code)
            throw new ContractViolation("Wrong JVM type code");
        } else type = Character.toString(code);
        fields.add(new Field(field, type));
      }
      if (input.get() != TC_ENDBLOCKDATA)
        throw new ContractViolation("Unsupported JVM class annotation");
      Descriptor parent = descriptor(depth + 1);
      Descriptor result = new Descriptor(name, uid, kind, fields, parent);
      hierarchy(result, budget.depth);
      handles.set(index, result);
      return result;
    }

    private boolean use(Layout layout, int start, int depth) {
      long bit = 1L << layout.ordinal;
      if ((matched & bit) != 0
          || (layout.absolute && !handles.isEmpty())
          || !layout.matches(input.array(), start)) return false;
      charge(layout, depth);
      input.position(start + layout.wire.length);
      for (Object handle : layout.decoded) handles.add(handle);
      matched |= bit;
      return true;
    }

    private Descriptor required(int depth) {
      Descriptor result = descriptor(depth);
      if (result == null) throw new ContractViolation("Missing JVM class descriptor");
      return result;
    }

    private Object read(int depth) {
      visit(depth);
      int tag = input.get();
      return switch (tag) {
        case TC_NULL -> DataNull.INSTANCE;
        case TC_REFERENCE -> {
          Object value = previous();
          if (value instanceof Descriptor)
            throw new ContractViolation("Unexpected JVM descriptor reference");
          yield value;
        }
        case TC_STRING, TC_LONGSTRING -> string(tag);
        case TC_CLASS -> {
          var value = new ClassValue(required(depth + 1));
          handles.add(value);
          yield value;
        }
        case TC_ENUM -> {
          Descriptor d = required(depth + 1);
          int index = handles.size();
          handles.add(DataNull.INSTANCE);
          visit(depth + 1);
          var value = new EnumValue(d, string(input.get()));
          handles.set(index, value);
          yield value;
        }
        case TC_ARRAY -> {
          var array = new ArrayValue(required(depth + 1));
          handles.add(array);
          int count = input.getInt();
          if (count < 0 || count > remaining || count > input.remaining())
            throw new ContractViolation("Invalid JVM array length");
          if (array.elements instanceof ByteElements bytes) {
            // The descriptor already checked depth + 1, the depth of each primitive.
            remaining -= count;
            bytes.count = count;
            bytes.data = new byte[count];
            input.get(bytes.data);
          } else {
            char component = array.descriptor.name.charAt(1);
            for (int i = 0; i < count; i++) array.elements.add(element(component, depth + 1));
          }
          yield array;
        }
        case TC_OBJECT -> {
          Descriptor type = required(depth + 1);
          if (type.parent == null) {
            visit(depth + 1);
            int count = type.fields.size();
            if (count > remaining || count > input.remaining())
              throw new ContractViolation("Invalid JVM field count");
            Object[] values = new Object[count];
            var instance = new Instance(type, values);
            handles.add(instance);
            for (int i = 0; i < count; i++)
              values[i] = element(type.fields.get(i).code(), depth + 1);
            yield instance;
          }
          var slots = hierarchy(type, budget.depth);
          if (slots.size() > remaining) throw new ContractViolation("JVM class slot limit");
          var instance = new Instance(type, slots);
          handles.add(instance);
          for (Descriptor d : slots) {
            visit(depth + 1);
            var fields = Objects.requireNonNull(instance.fields().get(d.name));
            for (Field f : d.fields) fields.put(f.name, element(f.code(), depth + 1));
          }
          yield instance;
        }
        default -> throw new ContractViolation("Unsupported JVM stream tag");
      };
    }

    private Object element(char code, int depth) {
      if (reference(code)) {
        Object value = read(depth);
        checkReference(code, value);
        return value;
      }
      visit(depth);
      return primitive(input, code);
    }

    private static Object primitive(ByteBuffer input, char code) {
      return switch (code) {
        case 'Z' ->
            switch (input.get()) {
              case 0 -> false;
              case 1 -> true;
              default -> throw new ContractViolation("Invalid JVM boolean");
            };
        case 'B' -> input.get();
        case 'C' -> input.getChar();
        case 'S' -> input.getShort();
        case 'I' -> input.getInt();
        case 'J' -> input.getLong();
        case 'F' -> input.getFloat();
        case 'D' -> input.getDouble();
        default -> throw new ContractViolation("Invalid JVM primitive");
      };
    }
  }

  private static final class Writer extends Traversal {
    private byte[] output;
    private int used;
    private final Map<Object, Integer> handles = new IdentityHashMap<>(8);

    private boolean wroteReference;

    Writer(Budget budget, @Nullable Plan plan) {
      super(budget, plan);
      output = new byte[Math.min(128, budget.bytes)];
    }

    private void reserve(int count) {
      if (count <= output.length - used) return;
      if (count > budget.bytes - used) throw new ContractViolation("JVM byte limit");
      int grown = output.length + Math.min(output.length, budget.bytes - output.length);
      output = Arrays.copyOf(output, Math.max(used + count, grown));
    }

    private void bytes(byte[] source, int length) {
      reserve(length);
      System.arraycopy(source, 0, output, used, length);
      used += length;
    }

    private void put(int value) {
      if (used == output.length) reserve(1);
      output[used++] = (byte) value;
    }

    private void bits(long value, int bytes) {
      reserve(bytes);
      for (int i = (bytes - 1) * 8; i >= 0; i -= 8) output[used++] = (byte) (value >>> i);
    }

    private void utf(String text, boolean tagged) {
      int length = text.length();
      if (length > budget.bytes - used) throw new ContractViolation("JVM byte limit");
      // Reserve the shortest possible form and write ASCII once. The slow path
      // recomputes the header when modified UTF-8 needs more than one byte per unit.
      int header = (tagged ? 1 : 0) + (length > 65535 ? 8 : 2);
      if (length > budget.bytes - used - header) throw new ContractViolation("JVM byte limit");
      reserve(length + header);
      if (!copyAscii(text, output, used + header)) {
        modified(text, tagged);
        return;
      }
      utfHeader(length, tagged);
      used += length;
    }

    private static boolean copyAscii(String text, byte[] target, int start) {
      if (text.length() >= 64) {
        // Use the JDK's bulk ASCII encoder. A byte-for-code-unit round trip
        // rejects every replacement, including those for isolated surrogates.
        if (text.indexOf(0) >= 0) return false;
        byte[] ascii = text.getBytes(StandardCharsets.US_ASCII);
        if (!text.equals(new String(ascii, StandardCharsets.ISO_8859_1))) return false;
        System.arraycopy(ascii, 0, target, start, ascii.length);
        return true;
      }
      int invalid = 0;
      for (int i = 0; i < text.length(); i++) {
        int c = text.charAt(i);
        invalid |= c | (c - 1);
        target[start + i] = (byte) c;
      }
      return (invalid & ~127) == 0;
    }

    private void utfHeader(int size, boolean tagged) {
      if (size > 65535 && !tagged) throw new ContractViolation("JVM name too long");
      if (tagged) put(size > 65535 ? TC_LONGSTRING : TC_STRING);
      bits(size, size > 65535 ? 8 : 2);
    }

    private void modified(String text, boolean tagged) {
      long size = 0;
      for (int i = 0; i < text.length(); i++) {
        char c = text.charAt(i);
        size += c > 0 && c < 128 ? 1 : c < 2048 ? 2 : 3;
      }
      if (size > budget.bytes - used) throw new ContractViolation("JVM byte limit");
      utfHeader((int) size, tagged);
      reserve((int) size);
      for (int i = 0; i < text.length(); i++) {
        char c = text.charAt(i);
        if (c > 0 && c < 128) output[used++] = (byte) c;
        else {
          if (c >= 2048) {
            output[used++] = (byte) (0xe0 | (c >> 12));
            output[used++] = (byte) (0x80 | ((c >> 6) & 63));
          } else output[used++] = (byte) (0xc0 | (c >> 6));
          output[used++] = (byte) (0x80 | (c & 63));
        }
      }
    }

    private boolean previous(@Nullable Object value) {
      if (value == null || value == DataNull.INSTANCE) {
        put(TC_NULL);
        return true;
      }
      Integer handle = handles.get(value);
      if (handle == null) return false;
      wroteReference = true;
      put(TC_REFERENCE);
      bits(handle, 4);
      return true;
    }

    private boolean use(Layout layout, Descriptor d, int depth) {
      // Record equality cannot prove identity of signature strings. Reuse exactly the handles
      // of the input hint or of the decoded template, never handles from an equal descriptor.
      Object[] additions = d == layout.type ? layout.decoded : layout.encoded;
      if (d != additions[0]) return false;
      if (!handles.isEmpty()) {
        if (layout.absolute) return false;
        for (int i = 1; i < additions.length; i++)
          if (handles.containsKey(additions[i])) return false;
      }
      charge(layout, depth);
      bytes(layout.wire, layout.wire.length);
      for (Object handle : additions) handles.put(handle, baseWireHandle + handles.size());
      return true;
    }

    private void descriptor(@Nullable Descriptor d, int depth) {
      visit(depth);
      if (previous(d)) return;
      Objects.requireNonNull(d);
      if (plan != null) {
        Layout layout = plan.byName.get(d.name);
        if (layout != null && use(layout, d, depth)) return;
      }
      hierarchy(d, budget.depth);
      put(TC_CLASSDESC);
      utf(d.name, false);
      bits(d.serialVersionUID, 8);
      handles.put(d, baseWireHandle + handles.size());
      put(d.kind.flags);
      bits(d.fields.size(), 2);
      for (Field field : d.fields) {
        visit(depth);
        put(field.code());
        utf(field.name, false);
        if (reference(field.code())) {
          signature(field.signature);
          write(field.signature, depth);
        }
      }
      put(TC_ENDBLOCKDATA);
      descriptor(d.parent, depth + 1);
    }

    private void write(@Nullable Object value, int depth) {
      visit(depth);
      if (previous(value)) return;
      if (value instanceof String s) {
        utf(s, true);
        handles.put(s, baseWireHandle + handles.size());
        return;
      }
      Descriptor d;
      if (value instanceof ClassValue type) {
        put(TC_CLASS);
        d = type.descriptor;
      } else if (value instanceof EnumValue constant) {
        put(TC_ENUM);
        d = constant.descriptor;
      } else if (value instanceof ArrayValue array) {
        put(TC_ARRAY);
        d = array.descriptor;
      } else if (value instanceof Instance instance) {
        put(TC_OBJECT);
        d = instance.descriptor;
      } else throw new ContractViolation("Unsupported JVM value");
      descriptor(d, depth + 1);
      handles.put(value, baseWireHandle + handles.size());
      if (value instanceof EnumValue constant) write(constant.name, depth + 1);
      else if (value instanceof ArrayValue array) {
        bits(array.elements.size(), 4);
        if (array.elements instanceof ByteElements payload && payload.expanded == null) {
          if (payload.count > remaining) throw new ContractViolation("JVM structural limit");
          remaining -= payload.count;
          bytes(payload.data, payload.count);
        } else {
          char component = d.name.charAt(1);
          for (Object item : array.elements) element(component, item, depth + 1);
        }
      } else if (value instanceof Instance instance) {
        Object[] values = instance.ordered;
        if (values != null) {
          visit(depth + 1);
          for (int i = 0; i < values.length; i++)
            element(d.fields.get(i).code(), values[i], depth + 1);
          return;
        }
        var slots = hierarchy(d, budget.depth);
        if (slots.size() != instance.fields().size())
          throw new ContractViolation("Unexpected JVM class slots");
        for (Descriptor slot : slots) {
          visit(depth + 1);
          var fields = instance.fields().get(slot.name);
          if (fields == null || fields.size() != slot.fields.size())
            throw new ContractViolation("Wrong JVM field count");
          for (Field f : slot.fields) {
            if (!fields.containsKey(f.name)) throw new ContractViolation("Missing JVM field");
            element(f.code(), fields.get(f.name), depth + 1);
          }
        }
      }
    }

    private void element(char code, @Nullable Object value, int depth) {
      if (reference(code)) {
        checkReference(code, value);
        write(value, depth);
        return;
      }
      visit(depth);
      if (code == 'Z' && value instanceof Boolean v) put(v ? 1 : 0);
      else if (code == 'B' && value instanceof Byte v) put(v);
      else if (code == 'C' && value instanceof Character v) bits(v, 2);
      else if (code == 'S' && value instanceof Short v) bits(v, 2);
      else if (code == 'I' && value instanceof Integer v) bits(v, 4);
      else if (code == 'J' && value instanceof Long v) bits(v, 8);
      else if (code == 'F' && value instanceof Float v) bits(Float.floatToRawIntBits(v), 4);
      else if (code == 'D' && value instanceof Double v) bits(Double.doubleToRawLongBits(v), 8);
      else throw new ContractViolation("Wrong JVM primitive value");
    }
  }
}
