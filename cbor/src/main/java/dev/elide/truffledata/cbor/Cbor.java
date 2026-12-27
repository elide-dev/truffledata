package dev.elide.truffledata.cbor;

import dev.elide.truffledata.ContractViolation;
import dev.elide.truffledata.DataNull;
import dev.elide.truffledata.Limits;
import java.io.ByteArrayOutputStream;
import java.math.BigInteger;
import java.nio.ByteBuffer;
import java.nio.charset.CharacterCodingException;
import java.nio.charset.StandardCharsets;
import java.util.*;
import org.jspecify.annotations.Nullable;

/** Single-item CBOR for host serializers. Each call owns its buffers and traversal state. */
public final class Cbor {
  private Cbor() {}

  /** Unsigned 64-bit tag number in the raw bits of a Java long. Tags nest in wire order. */
  public record Tagged(long number, Object value) {}

  /** Wire bytes include headers. Items include map keys, tags and indefinite string chunks. */
  public record Budget(int bytes, int items, int depth) {
    public static final Budget DEFAULT = new Budget(16 << 20, (int) Limits.DEFAULT.maxCells(), 64);

    public Budget {
      if (bytes < 1 || items < 1 || depth < 0 || depth > 128)
        throw new IllegalArgumentException("Invalid CBOR budget");
    }
  }

  public static Object decode(byte[] bytes) {
    return decode(bytes, Budget.DEFAULT);
  }

  public static Object decode(byte[] bytes, Budget budget) {
    if (bytes.length > budget.bytes()) throw new ContractViolation("CBOR byte limit");
    Reader reader = new Reader(bytes, budget);
    Object value = reader.read(0);
    if (reader.input.hasRemaining()) throw new ContractViolation("Trailing CBOR data");
    return value;
  }

  /** Write indefinite maps and arrays, as used by the default kotlinx.serialization CBOR format. */
  public static byte[] encode(@Nullable Object value) {
    return encode(value, false, Budget.DEFAULT);
  }

  public static byte[] encode(@Nullable Object value, boolean definite, Budget budget) {
    Writer writer = new Writer(definite, budget);
    writer.write(value, 0);
    return writer.output.toByteArray();
  }

  private abstract static class Traversal {
    final Budget budget;
    private int remaining;

    Traversal(Budget budget) {
      this.budget = budget;
      remaining = budget.items();
    }

    final void visit(int depth) {
      if (depth > budget.depth() || remaining-- == 0)
        throw new ContractViolation("CBOR structural limit");
    }
  }

  private static Object integer(long bits, boolean negative) {
    if (bits >= 0) return negative ? ~bits : bits;
    BigInteger unsigned = BigInteger.valueOf(bits & Long.MAX_VALUE).setBit(63);
    return negative ? unsigned.not() : unsigned;
  }

  // Normalize numeric aliases before checking duplicates, including aliases inside key tags.
  private static Object key(@Nullable Object value, int depth) {
    if (depth > 128) throw new ContractViolation("CBOR key depth");
    if (value == null) return DataNull.INSTANCE;
    if (value instanceof String
        || value instanceof Boolean
        || value instanceof DataNull
        || value instanceof Float
        || value instanceof Double) return value;
    if (value instanceof Tagged t) return new Tagged(t.number(), key(t.value(), depth + 1));
    if (value instanceof BigInteger n) return n.bitLength() <= 63 ? n.longValue() : n;
    if (value instanceof Byte
        || value instanceof Short
        || value instanceof Integer
        || value instanceof Long) return ((Number) value).longValue();
    throw new ContractViolation("Unsupported CBOR map key");
  }

  private static final class Reader extends Traversal {
    final ByteBuffer input;

    Reader(byte[] bytes, Budget budget) {
      super(budget);
      input = ByteBuffer.wrap(bytes);
    }

    private int next() {
      if (!input.hasRemaining()) throw new ContractViolation("Truncated CBOR");
      return Byte.toUnsignedInt(input.get());
    }

    private long argument(int info) {
      if (info < 24) return info;
      if (info > 27) throw new ContractViolation("Invalid CBOR argument");
      long bits = 0;
      for (int i = 0; i < (1 << (info - 24)); i++) bits = (bits << 8) | next();
      return bits;
    }

    private boolean end() {
      if (input.hasRemaining() && input.get(input.position()) == (byte) 0xff) {
        input.get();
        return true;
      }
      return false;
    }

    private int length(int info) {
      long length = argument(info);
      if (length < 0 || length > input.remaining())
        throw new ContractViolation("Invalid CBOR length");
      return (int) length;
    }

    private String text(int size) {
      ByteBuffer bytes = input.slice(input.position(), size);
      input.position(input.position() + size);
      try {
        return StandardCharsets.UTF_8.newDecoder().decode(bytes).toString();
      } catch (CharacterCodingException e) {
        throw new ContractViolation("Invalid CBOR UTF-8");
      }
    }

    private Object chunks(int major, int depth) {
      var bytes = new ByteArrayOutputStream();
      var text = new StringBuilder();
      while (!end()) {
        visit(depth + 1);
        int head = next();
        if ((head >> 5) != major) throw new ContractViolation("Wrong CBOR chunk type");
        int size = length(head & 31);
        if (major == 3) text.append(text(size));
        else {
          bytes.write(input.array(), input.position(), size);
          input.position(input.position() + size);
        }
      }
      return major == 3 ? text.toString() : bytes.toByteArray();
    }

    Object read(int depth) {
      visit(depth);
      int head = next();
      int major = head >> 5;
      int info = head & 31;
      return switch (major) {
        case 0, 1 -> integer(argument(info), major == 1);
        case 2, 3 -> {
          if (info == 31) yield chunks(major, depth);
          int size = length(info);
          if (major == 3) yield text(size);
          byte[] bytes = new byte[size];
          input.get(bytes);
          yield bytes;
        }
        case 4 -> {
          var list = new ArrayList<>();
          int count = info == 31 ? -1 : length(info);
          while (count < 0 ? !end() : list.size() < count) list.add(read(depth + 1));
          yield list;
        }
        case 5 -> {
          var map = new LinkedHashMap<Object, Object>();
          int count = info == 31 ? -1 : length(info);
          while (count < 0 ? !end() : map.size() < count) {
            Object k = key(read(depth + 1), 0);
            if (map.containsKey(k)) throw new ContractViolation("Duplicate CBOR key");
            map.put(k, read(depth + 1));
          }
          yield map;
        }
        case 6 -> new Tagged(argument(info), read(depth + 1));
        default ->
            switch (info) {
              case 20 -> false;
              case 21 -> true;
              case 22 -> DataNull.INSTANCE;
              case 25 -> Float.float16ToFloat((short) argument(info));
              case 26 -> Float.intBitsToFloat((int) argument(info));
              case 27 -> Double.longBitsToDouble(argument(info));
              default ->
                  throw new ContractViolation("Unsupported CBOR simple value or unexpected break");
            };
      };
    }
  }

  private static final class Writer extends Traversal {
    final ByteArrayOutputStream output = new ByteArrayOutputStream();
    private final boolean definite;

    Writer(boolean definite, Budget budget) {
      super(budget);
      this.definite = definite;
    }

    private void room(int size) {
      if (size > budget.bytes() - output.size()) throw new ContractViolation("CBOR byte limit");
    }

    private void put(int b) {
      room(1);
      output.write(b);
    }

    private void bits(long value, int width) {
      for (int shift = width * 8 - 8; shift >= 0; shift -= 8) put((int) (value >>> shift));
    }

    private void head(int major, long value) {
      int prefix = major << 5;
      if (value >= 0 && value < 24) {
        put(prefix | (int) value);
        return;
      }
      int info = value < 0 || value > 0xffffffffL ? 27 : value > 65535 ? 26 : value > 255 ? 25 : 24;
      put(prefix | info);
      bits(value, 1 << (info - 24));
    }

    private void bytes(int major, byte[] data) {
      head(major, data.length);
      room(data.length);
      output.writeBytes(data);
    }

    void write(@Nullable Object value, int depth) {
      visit(depth);
      if (value == null || value instanceof DataNull) put(0xf6);
      else if (value instanceof Boolean b) put(b ? 0xf5 : 0xf4);
      else if (value instanceof Byte
          || value instanceof Short
          || value instanceof Integer
          || value instanceof Long) {
        long n = ((Number) value).longValue();
        head(n < 0 ? 1 : 0, n < 0 ? ~n : n);
      } else if (value instanceof BigInteger n) {
        if (n.bitLength() > 64) throw new ContractViolation("CBOR integer out of range");
        head(n.signum() < 0 ? 1 : 0, (n.signum() < 0 ? n.not() : n).longValue());
      } else if (value instanceof Float n) {
        put(0xfa);
        bits(Float.floatToRawIntBits(n), 4);
      } else if (value instanceof Double n) {
        put(0xfb);
        bits(Double.doubleToRawLongBits(n), 8);
      } else if (value instanceof String s) {
        room(s.length());
        if (!StandardCharsets.UTF_8.newEncoder().canEncode(s))
          throw new ContractViolation("Invalid Unicode");
        bytes(3, s.getBytes(StandardCharsets.UTF_8));
      } else if (value instanceof byte[] data) bytes(2, data);
      else if (value instanceof Tagged t) {
        head(6, t.number());
        write(t.value(), depth + 1);
      } else if (value instanceof List<?> list) {
        if (definite) head(4, list.size());
        else put(0x9f);
        for (Object element : list) write(element, depth + 1);
        if (!definite) put(0xff);
      } else if (value instanceof Map<?, ?> map) {
        if (definite) head(5, map.size());
        else put(0xbf);
        var keys = new HashSet<>();
        for (var entry : map.entrySet()) {
          Object k = key(entry.getKey(), 0);
          if (!keys.add(k)) throw new ContractViolation("Duplicate CBOR key");
          write(k, depth + 1);
          write(entry.getValue(), depth + 1);
        }
        if (!definite) put(0xff);
      } else throw new ContractViolation("Unsupported CBOR value");
    }
  }
}
