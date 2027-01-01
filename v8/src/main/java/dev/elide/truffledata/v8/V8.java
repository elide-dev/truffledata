package dev.elide.truffledata.v8;

import dev.elide.truffledata.ContractViolation;
import dev.elide.truffledata.DataGraph;
import dev.elide.truffledata.DataNull;
import dev.elide.truffledata.Limits;
import dev.elide.truffledata.Missing;
import java.io.ByteArrayOutputStream;
import java.math.BigInteger;
import java.nio.ByteBuffer;
import java.nio.ByteOrder;
import java.nio.charset.CharacterCodingException;
import java.nio.charset.StandardCharsets;
import java.util.*;
import org.jspecify.annotations.Nullable;

/**
 * One little-endian V8 structured clone per call. Reads wire versions 14–15 and writes version 15.
 * See docs/V8.md for supported values. Objects and arrays can be cyclic, so traverse with identity
 * tracking. All decoded buffers and collections are owned by the caller.
 */
public final class V8 {
  private V8() {}

  public record Budget(int bytes, int items, int depth) {
    public static final Budget DEFAULT = new Budget(16 << 20, (int) Limits.DEFAULT.maxCells(), 64);

    public Budget {
      if (bytes < 1 || items < 1 || depth < 0 || depth > 128)
        throw new IllegalArgumentException("Invalid V8 budget");
    }
  }

  private record Key(String name, long index, byte[] wire) {}

  private static final Key[] NO_KEYS = new Key[0];

  /**
   * An immutable bidirectional plan for a frequent property order. The keys are hints, not a
   * schema. Each object or array can match a different prefix. All other keys, values and wire
   * representations use the ordinary codec. Each call owns a fresh traversal and handle table.
   */
  public static final class Plan {
    private final Key[] keys;
    private final Budget budget;

    private Plan(List<String> names, Budget budget) {
      this.budget = Objects.requireNonNull(budget);
      keys = new Key[names.size()];
      var seen = new HashSet<String>();
      // A plan can describe keys longer than an individual call's byte limit. Charge actual
      // bytes during traversal, including any alignment padding at the current stream offset.
      var writer = new Writer(new Budget(Integer.MAX_VALUE, 1, 0), NO_KEYS);
      int ordinal = 0;
      for (String name : names) {
        if (!seen.add(name)) throw new IllegalArgumentException("Duplicate V8 plan key");
        long index = index(name);
        writer.output.reset();
        writer.key(name, index);
        byte[] wire = writer.output.toByteArray();
        if (wire[0] == 0) wire = Arrays.copyOfRange(wire, 1, wire.length);
        keys[ordinal++] = new Key(name, index, wire);
      }
    }

    public static Plan compile(List<String> keys, Budget budget) {
      return new Plan(List.copyOf(keys), budget);
    }

    public Budget budget() {
      return budget;
    }

    public Object decode(byte[] bytes) {
      return V8.decode(bytes, budget, keys);
    }

    public byte[] encode(@Nullable Object value) {
      return V8.encode(value, budget, keys);
    }
  }

  /** HOLE is valid only as a dense array element. Null is represented by DataNull.INSTANCE. */
  public static final class Special {
    private Special() {}

    public static final Missing UNDEFINED = Missing.INSTANCE;
    public static final DataGraph.Hole HOLE = DataGraph.Hole.INSTANCE;
  }

  /** A JS array can have additional enumerable properties besides its indexed elements. */
  public static final class DenseArray extends AbstractList<Object>
      implements RandomAccess, DataGraph.Source {
    private final List<Object> elements = new ArrayList<>();
    private final Map<String, Object> properties = new LinkedHashMap<>();

    @Override
    public int size() {
      return elements.size();
    }

    @Override
    public Object get(int index) {
      return elements.get(index);
    }

    @Override
    public Object set(int index, Object value) {
      return elements.set(index, value);
    }

    @Override
    public void add(int index, Object value) {
      elements.add(index, value);
      modCount++;
    }

    @Override
    public Object remove(int index) {
      Object removed = elements.remove(index);
      modCount++;
      return removed;
    }

    public Map<String, Object> properties() {
      return properties;
    }

    @Override
    public void describe(DataGraph.Sink sink) {
      sink.elements(this);
      sink.members(properties);
    }
  }

  /** Includes indexed properties under their decimal names. Missing indices consume no space. */
  public record SparseArray(long length, Map<String, Object> properties)
      implements DataGraph.Source {
    @Override
    public void describe(DataGraph.Sink sink) {
      sink.sparse(length);
      sink.members(properties);
    }
  }

  /**
   * Use ordered entries so keys can include cycles and distinct objects with identical contents.
   */
  public record JsMap(List<Entry> entries) implements DataGraph.Source {
    @Override
    public void describe(DataGraph.Sink sink) {
      sink.member("entries", entries);
    }
  }

  public record Entry(Object key, Object value) implements DataGraph.Source {
    @Override
    public void describe(DataGraph.Sink sink) {
      sink.member("key", key);
      sink.member("value", value);
    }
  }

  public record JsSet(List<Object> values) implements DataGraph.Source {
    @Override
    public void describe(DataGraph.Sink sink) {
      sink.member("values", values);
    }
  }

  /** Milliseconds since the epoch, including NaN for Invalid Date. */
  public record Date(double millis) implements DataGraph.Source {
    @Override
    public void describe(DataGraph.Sink sink) {
      sink.member("millis", millis);
    }
  }

  /** Raw pattern and V8 flag bits. The codec never evaluates the pattern. */
  public record RegExp(String source, int flags) implements DataGraph.Source {
    @Override
    public void describe(DataGraph.Sink sink) {
      sink.member("source", source);
      sink.member("flags", flags);
    }
  }

  /** JS boxed boolean, number, string or bigint. */
  public record Box(Object value) implements DataGraph.Source {
    @Override
    public void describe(DataGraph.Sink sink) {
      sink.member("value", value);
    }
  }

  public enum ViewKind {
    INT8(0, 'b', 1),
    UINT8(1, 'B', 1),
    UINT8_CLAMPED(2, 'C', 1),
    INT16(3, 'w', 2),
    UINT16(4, 'W', 2),
    INT32(5, 'd', 4),
    UINT32(6, 'D', 4),
    FLOAT32(7, 'f', 4),
    FLOAT64(8, 'F', 8),
    DATA_VIEW(9, '?', 1),
    BUFFER(10, -1, 1),
    BIGINT64(11, 'q', 8),
    BIGUINT64(12, 'Q', 8),
    FLOAT16(13, 'h', 2);

    private final int nodeId;
    private final int tag;
    private final int width;

    ViewKind(int nodeId, int tag, int width) {
      this.nodeId = nodeId;
      this.tag = tag;
      this.width = width;
    }

    static ViewKind from(long code, boolean node) {
      for (ViewKind kind : values()) if ((node ? kind.nodeId : kind.tag) == code) return kind;
      throw new ContractViolation("Unknown V8 view type");
    }
  }

  /**
   * A direct V8 view references a shared buffer by identity. Node's built-in host objects carry
   * just the bytes in the view and have an independent backing store when decoded.
   */
  public record View(ViewKind kind, byte[] buffer, int byteOffset, int byteLength, boolean node)
      implements DataGraph.Source {
    public View {
      if (byteOffset < 0
          || byteLength < 0
          || byteOffset > buffer.length - byteLength
          || byteOffset % kind.width != 0
          || byteLength % kind.width != 0
          || (!node && kind == ViewKind.BUFFER)) throw new ContractViolation("Invalid V8 view");
    }

    @Override
    public void describe(DataGraph.Sink sink) {
      sink.member("kind", kind.name());
      sink.member("buffer", buffer);
      sink.member("byteOffset", byteOffset);
      sink.member("byteLength", byteLength);
    }
  }

  public static Object decode(byte[] bytes) {
    return decode(bytes, Budget.DEFAULT);
  }

  public static Object decode(byte[] bytes, Budget budget) {
    return decode(bytes, budget, NO_KEYS);
  }

  private static Object decode(byte[] bytes, Budget budget, Key[] keys) {
    if (bytes.length > budget.bytes()) throw new ContractViolation("V8 byte limit");
    Reader reader = new Reader(bytes, budget, keys);
    if (reader.next() != 0xff) throw new ContractViolation("Missing V8 version");
    long version = reader.uint();
    if (version < 14 || version > 15) throw new ContractViolation("Unsupported V8 version");
    Object value = reader.read(0);
    if (reader.input.hasRemaining()) throw new ContractViolation("Trailing V8 data");
    return value;
  }

  public static byte[] encode(@Nullable Object value) {
    return encode(value, Budget.DEFAULT);
  }

  public static byte[] encode(@Nullable Object value, Budget budget) {
    return encode(value, budget, NO_KEYS);
  }

  private static byte[] encode(@Nullable Object value, Budget budget, Key[] keys) {
    Writer writer = new Writer(budget, keys);
    writer.put(0xff);
    writer.put(15);
    writer.write(value, 0);
    return writer.output.toByteArray();
  }

  private abstract static class Traversal {
    final Budget budget;
    final Key[] keys;
    private int remaining;

    Traversal(Budget budget, Key[] keys) {
      this.budget = budget;
      this.keys = keys;
      remaining = budget.items();
    }

    final void visit(int depth) {
      if (depth > budget.depth() || remaining-- == 0)
        throw new ContractViolation("V8 structural limit");
    }
  }

  private static final long UINT_MAX = 0xffff_ffffL;

  // Only canonical decimal indices below 2^32-1 are array elements.
  private static long index(String name) {
    if (name.isEmpty() || name.length() > 10 || (name.length() > 1 && name.charAt(0) == '0'))
      return -1;
    long n = 0;
    for (int i = 0; i < name.length(); i++) {
      int d = name.charAt(i) - '0';
      if (d < 0 || d > 9) return -1;
      n = n * 10 + d;
    }
    return n < UINT_MAX ? n : -1;
  }

  // For dense arrays all indexed elements have already been read or written.
  private static void property(String name, long i, long indexLimit) {
    if (indexLimit >= 0 && (name.equals("length") || i >= indexLimit))
      throw new ContractViolation("Invalid V8 array property");
  }

  private static int flags(long bits) {
    // Ordinary RegExp flags, excluding the experimental linear engine. u and v are exclusive.
    if ((bits & ~0x1bfL) != 0 || (bits & 0x110) == 0x110)
      throw new ContractViolation("Invalid V8 RegExp flags");
    return (int) bits;
  }

  // SameValueZero for primitive values, identity for objects. Never hash a graph recursively.
  private static final class Keys {
    private final Set<Object> primitives = new HashSet<>();
    private final Set<Object> references = Collections.newSetFromMap(new IdentityHashMap<>());

    void add(@Nullable Object key) {
      boolean fresh;
      if (key instanceof Number n && !(n instanceof BigInteger))
        fresh = primitives.add(n.doubleValue() == 0 ? 0.0 : n.doubleValue());
      else if (key == null || key instanceof DataNull) fresh = primitives.add(DataNull.INSTANCE);
      else if (key instanceof Boolean
          || key instanceof String
          || key == Special.UNDEFINED
          || key instanceof BigInteger) fresh = primitives.add(key);
      else fresh = references.add(key);
      if (!fresh) throw new ContractViolation("Duplicate V8 Map key or Set value");
    }
  }

  private static final class Reader extends Traversal {
    final ByteBuffer input;
    private final List<Object> objects = new ArrayList<>();

    Reader(byte[] bytes, Budget budget, Key[] keys) {
      super(budget, keys);
      input = ByteBuffer.wrap(bytes).order(ByteOrder.LITTLE_ENDIAN);
    }

    private void require(int size) {
      if (size < 0 || size > input.remaining()) throw new ContractViolation("Truncated V8 data");
    }

    int next() {
      require(1);
      return Byte.toUnsignedInt(input.get());
    }

    private int tag() {
      int tag;
      do tag = next();
      while (tag == 0);
      return tag;
    }

    private boolean take(int expected) {
      int pos = input.position();
      while (pos < input.limit() && input.get(pos) == 0) pos++;
      if (pos == input.limit() || input.get(pos) != expected) return false;
      input.position(pos + 1);
      return true;
    }

    long uint() {
      long value = 0;
      for (int shift = 0; ; shift += 7) {
        int b = next();
        if (shift == 28 && b > 15) throw new ContractViolation("Overflowing V8 varint");
        value |= (long) (b & 127) << shift;
        if (b < 128) return value;
      }
    }

    private void expect(long expected) {
      if (uint() != expected) throw new ContractViolation("Invalid V8 count");
    }

    private double number() {
      require(8);
      return input.getDouble();
    }

    private byte[] bytes(int size) {
      require(size);
      byte[] bytes = new byte[size];
      input.get(bytes);
      return bytes;
    }

    private BigInteger bigint() {
      long bits = uint();
      int size = (int) (bits >>> 1);
      if (bits == 1 || size > 0x07ff_ffff || size % 8 != 0)
        throw new ContractViolation("Invalid V8 BigInt size");
      byte[] bytes = bytes(size);
      for (int i = 0; i < size / 2; i++) {
        byte t = bytes[i];
        bytes[i] = bytes[size - i - 1];
        bytes[size - i - 1] = t;
      }
      return new BigInteger((bits & 1) == 0 ? 1 : -1, bytes);
    }

    private String string(int tag) {
      int size = (int) uint();
      require(size);
      if (tag == '"') return new String(bytes(size), StandardCharsets.ISO_8859_1);
      if (tag == 'c' && size % 2 == 0) {
        // Preserve lone surrogates exactly, including in property names.
        char[] chars = new char[size / 2];
        input.asCharBuffer().get(chars);
        input.position(input.position() + size);
        return new String(chars);
      }
      if (tag == 'S') {
        ByteBuffer data = input.slice(input.position(), size);
        input.position(input.position() + size);
        try {
          return StandardCharsets.UTF_8.newDecoder().decode(data).toString();
        } catch (CharacterCodingException e) {
          throw new ContractViolation("Invalid V8 UTF-8");
        }
      }
      throw new ContractViolation("Invalid V8 string");
    }

    private <T> T register(T object) {
      objects.add(object);
      return object;
    }

    private Object reference() {
      long id = uint();
      if (id >= objects.size()) throw new ContractViolation("Invalid V8 reference");
      return Objects.requireNonNull(objects.get((int) id));
    }

    private View nodeView() {
      ViewKind kind = ViewKind.from(uint(), true);
      byte[] data = bytes((int) uint());
      return register(new View(kind, data, 0, data.length, true));
    }

    private void properties(Map<String, Object> map, int depth, int end, long indexLimit) {
      // A complete encoded key must match before advancing. A miss leaves the cursor and
      // budget untouched so alternate string encodings and numeric keys still work.
      for (Key key : keys) {
        int pos = input.position();
        while (pos < input.limit() && input.get(pos) == 0) pos++;
        byte[] wire = key.wire;
        if (wire.length > input.limit() - pos
            || !Arrays.equals(input.array(), pos, pos + wire.length, wire, 0, wire.length)) break;
        visit(depth + 1);
        property(key.name, key.index, indexLimit);
        input.position(pos + wire.length);
        map.put(key.name, read(depth + 1));
      }
      while (!take(end)) {
        Object key = read(depth + 1);
        String name;
        if (key instanceof String s) name = s;
        else if ((key instanceof Long || key instanceof Double)
            && key instanceof Number n
            && n.doubleValue() == n.longValue()
            && n.longValue() >= 0
            && n.longValue() < UINT_MAX) name = Long.toString(n.longValue());
        else throw new ContractViolation("Invalid V8 property key");
        property(name, index(name), indexLimit);
        if (map.containsKey(name)) throw new ContractViolation("Duplicate V8 property");
        map.put(name, read(depth + 1));
      }
      expect(map.size());
    }

    private Object object(int depth) {
      var object = register(new LinkedHashMap<String, Object>());
      properties(object, depth, '{', -1);
      return object;
    }

    private Object dense(int depth) {
      long size = uint();
      if (size > input.remaining()) throw new ContractViolation("Invalid V8 dense array size");
      var array = register(new DenseArray());
      for (int i = 0; i < size; i++) {
        if (take('-')) {
          visit(depth + 1);
          array.add(Special.HOLE);
        } else array.add(read(depth + 1));
      }
      properties(array.properties(), depth, '$', 0);
      expect(size);
      return array;
    }

    private Object sparse(int depth) {
      var array = register(new SparseArray(uint(), new LinkedHashMap<>()));
      properties(array.properties(), depth, '@', array.length());
      expect(array.length());
      return array;
    }

    private Object map(int depth) {
      var map = register(new JsMap(new ArrayList<>()));
      Keys keys = new Keys();
      while (!take(':')) {
        Object key = read(depth + 1);
        keys.add(key);
        map.entries().add(new Entry(key, read(depth + 1)));
      }
      expect(2L * map.entries().size());
      return map;
    }

    private Object set(int depth) {
      var set = register(new JsSet(new ArrayList<>()));
      Keys keys = new Keys();
      while (!take(',')) {
        Object value = read(depth + 1);
        keys.add(value);
        set.values().add(value);
      }
      expect(set.values().size());
      return set;
    }

    Object read(int depth) {
      visit(depth);
      int tag = tag();
      Object result =
          switch (tag) {
            case '_' -> Special.UNDEFINED;
            case '0' -> DataNull.INSTANCE;
            case 'T', 'F' -> tag == 'T';
            case 'I' -> {
              long bits = uint();
              yield (bits >>> 1) ^ -(bits & 1);
            }
            case 'U' -> uint();
            case 'N' -> number();
            case 'Z' -> bigint();
            case '"', 'c', 'S' -> string(tag);
            case '^' -> reference();
            case 'o' -> object(depth);
            case 'a' -> sparse(depth);
            case 'A' -> dense(depth);
            case ';' -> map(depth);
            case '\'' -> set(depth);
            case 'D' -> register(new Date(number()));
            case 'R' -> register(new RegExp(string(tag()), flags(uint())));
            case 'y', 'x' -> register(new Box(tag == 'y'));
            case 'n' -> register(new Box(number()));
            case 'z' -> register(new Box(bigint()));
            case 's' -> register(new Box(string(tag())));
            case 'B' -> register(bytes((int) uint()));
            case '\\' -> nodeView();
            default -> throw new ContractViolation("Unsupported V8 tag");
          };
      if (result instanceof byte[] buffer && take('V')) {
        visit(depth);
        ViewKind kind = ViewKind.from(uint(), false);
        int offset = (int) uint();
        int length = (int) uint();
        expect(0); // Fixed length, non-resizable buffer.
        return register(new View(kind, buffer, offset, length, false));
      }
      return result;
    }
  }

  private static final class Writer extends Traversal {
    final ByteArrayOutputStream output = new ByteArrayOutputStream();
    private final IdentityHashMap<Object, Integer> objects = new IdentityHashMap<>();

    Writer(Budget budget, Key[] keys) {
      super(budget, keys);
    }

    private void room(long size) {
      if (size > budget.bytes() - output.size()) throw new ContractViolation("V8 byte limit");
    }

    void put(int b) {
      room(1);
      output.write(b);
    }

    private void uint(long value) {
      if (value < 0 || value > UINT_MAX) throw new ContractViolation("Invalid V8 unsigned integer");
      while (value > 127) {
        put((int) value | 128);
        value >>>= 7;
      }
      put((int) value);
    }

    private void bytes(byte[] data, int offset, int size) {
      uint(size);
      room(size);
      output.write(data, offset, size);
    }

    private void number(double n) {
      long bits = Double.doubleToRawLongBits(n);
      for (int shift = 0; shift < 64; shift += 8) put((int) (bits >>> shift));
    }

    private void integer(long n) {
      if (n == (int) n) {
        put('I');
        uint((n << 1) ^ (n >> 63));
      } else if (n >= 0 && n <= UINT_MAX) {
        put('U');
        uint(n);
      } else {
        put('N');
        number(safeNumber(n));
      }
    }

    private static double safeNumber(long n) {
      if (n < -9007199254740991L || n > 9007199254740991L)
        throw new ContractViolation("Unsafe V8 integer, use BigInteger");
      return n;
    }

    private void bigint(BigInteger n) {
      if (n.bitLength() >= (1 << 30)) throw new ContractViolation("Invalid V8 BigInt size");
      room(n.bitLength() / 8);
      BigInteger abs = n.abs();
      int size = ((abs.bitLength() + 63) / 64) * 8;
      if (size > 0x07ff_ffff) throw new ContractViolation("Invalid V8 BigInt size");
      uint((long) size * 2 + (n.signum() < 0 ? 1 : 0));
      room(size);
      byte[] data = abs.toByteArray();
      for (int i = 0; i < size; i++) put(i < data.length ? data[data.length - i - 1] : 0);
    }

    private void string(String s) {
      room(s.length());
      for (int i = 0; i < s.length(); i++) {
        if (s.charAt(i) <= 255) continue;
        long size = s.length() * 2L;
        room(size);
        // V8 aligns the first UTF-16 code unit by inserting padding before the tag.
        int header = 2;
        for (long n = size; n > 127; n >>>= 7) header++;
        if ((output.size() + header) % 2 != 0) put(0);
        put('c');
        uint(size);
        for (int j = 0; j < s.length(); j++) {
          put(s.charAt(j));
          put(s.charAt(j) >>> 8);
        }
        return;
      }
      put('"');
      uint(s.length());
      room(s.length());
      output.writeBytes(s.getBytes(StandardCharsets.ISO_8859_1));
    }

    private void key(String name, long index) {
      if (index < 0) string(name);
      else if (index <= Integer.MAX_VALUE) integer(index);
      else {
        put('N');
        number(index);
      }
    }

    private void properties(Map<?, ?> map, int depth, int end, long indexLimit) {
      Set<String> names = null;
      int count = 0;
      for (var entry : map.entrySet()) {
        visit(depth + 1);
        if (!(entry.getKey() instanceof String name))
          throw new ContractViolation("Expected V8 string property key");
        if (names == null && count < keys.length && keys[count].name.equals(name)) {
          Key key = keys[count];
          property(name, key.index, indexLimit);
          byte[] wire = key.wire;
          // UTF-16 payloads have even length, so their end has the same parity as their start.
          if (wire[0] == 'c' && ((output.size() ^ wire.length) & 1) != 0) put(0);
          room(wire.length);
          output.writeBytes(wire);
        } else {
          // IdentityHashMap and sorted maps can contain distinct keys with the same JS name.
          // The planned prefix is unique by construction. Seed the check only on a miss.
          if (names == null) {
            names = new HashSet<>();
            for (int i = 0; i < count; i++) names.add(keys[i].name);
          }
          if (!names.add(name)) throw new ContractViolation("Duplicate V8 property");
          long index = index(name);
          property(name, index, indexLimit);
          key(name, index);
        }
        write(entry.getValue(), depth + 1);
        count++;
      }
      put(end);
      uint(count);
    }

    private void dense(List<?> list, int depth) {
      put('A');
      uint(list.size());
      for (Object value : list) {
        if (value == Special.HOLE) {
          visit(depth + 1);
          put('-');
        } else write(value, depth + 1);
      }
      properties(list instanceof DenseArray a ? a.properties() : Map.of(), depth, '$', 0);
      uint(list.size());
    }

    private void map(JsMap map, int depth) {
      put(';');
      Keys keys = new Keys();
      for (Entry entry : map.entries()) {
        write(entry.key(), depth + 1);
        keys.add(entry.key());
        write(entry.value(), depth + 1);
      }
      put(':');
      uint(2L * map.entries().size());
    }

    private void set(JsSet set, int depth) {
      put('\'');
      Keys keys = new Keys();
      for (Object value : set.values()) {
        write(value, depth + 1);
        keys.add(value);
      }
      put(',');
      uint(set.values().size());
    }

    private void box(Object value) {
      if (value instanceof Boolean b) put(b ? 'y' : 'x');
      else if (value instanceof String s) {
        put('s');
        string(s);
      } else if (value instanceof BigInteger n) {
        put('z');
        bigint(n);
      } else if (value instanceof Float || value instanceof Double) {
        put('n');
        number(((Number) value).doubleValue());
      } else if (value instanceof Byte
          || value instanceof Short
          || value instanceof Integer
          || value instanceof Long) {
        put('n');
        number(safeNumber(((Number) value).longValue()));
      } else throw new ContractViolation("Invalid V8 boxed value");
    }

    private void object(Object value, int depth) {
      Integer id = objects.get(value);
      if (id != null) {
        put('^');
        uint(id);
        return;
      }
      // A direct view occupies the ID *after* its backing store, even when encountered first.
      if (value instanceof View view && !view.node()) write(view.buffer(), depth);
      objects.put(value, objects.size());
      if (value instanceof Map<?, ?> map) {
        put('o');
        properties(map, depth, '{', -1);
      } else if (value instanceof List<?> list) dense(list, depth);
      else if (value instanceof SparseArray a) {
        put('a');
        uint(a.length());
        properties(a.properties(), depth, '@', a.length());
        uint(a.length());
      } else if (value instanceof JsMap map) map(map, depth);
      else if (value instanceof JsSet set) set(set, depth);
      else if (value instanceof Date date) {
        put('D');
        number(date.millis());
      } else if (value instanceof RegExp re) {
        put('R');
        string(re.source());
        uint(flags(re.flags()));
      } else if (value instanceof Box box) box(box.value());
      else if (value instanceof byte[] data) {
        put('B');
        bytes(data, 0, data.length);
      } else if (value instanceof View view) {
        if (view.node()) {
          put('\\');
          uint(view.kind().nodeId);
          bytes(view.buffer(), view.byteOffset(), view.byteLength());
        } else {
          put('V');
          uint(view.kind().tag);
          uint(view.byteOffset());
          uint(view.byteLength());
          uint(0);
        }
      } else throw new ContractViolation("Unsupported V8 value");
    }

    void write(@Nullable Object value, int depth) {
      visit(depth);
      if (value == null || value instanceof DataNull) put('0');
      else if (value == Special.UNDEFINED) put('_');
      else if (value instanceof Boolean b) put(b ? 'T' : 'F');
      else if (value instanceof String s) string(s);
      else if (value instanceof Byte
          || value instanceof Short
          || value instanceof Integer
          || value instanceof Long) integer(((Number) value).longValue());
      else if (value instanceof Float || value instanceof Double) {
        put('N');
        number(((Number) value).doubleValue());
      } else if (value instanceof BigInteger n) {
        put('Z');
        bigint(n);
      } else object(value, depth);
    }
  }
}
