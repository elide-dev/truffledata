package dev.elide.truffledata.protobuf;

import dev.elide.truffledata.*;
import java.math.BigInteger;
import java.nio.ByteBuffer;
import java.nio.charset.StandardCharsets;
import java.util.*;
import org.jspecify.annotations.Nullable;

/** Bounded wire codec. No descriptors, reflection, generated messages, or DynamicMessage. */
final class ProtoCodec {
  private ProtoCodec() {}

  static ProtoRow decode(ProtoPlan plan, byte[] wire) {
    if (wire.length > plan.model.maxWireBytes) throw bad("Wire byte budget exceeded");
    if (plan.compactScalars) {
      ProtoRow compact = scalars(plan, wire, null, 0, wire.length);
      if (compact != null) return compact;
    }
    return decodeRegion(plan, ByteBuffer.wrap(wire));
  }

  /** Common small integer records need no builder, boxed values, or temporary arrays. */
  private static @Nullable ProtoRow scalars(
      ProtoPlan plan, byte @Nullable [] array, @Nullable ByteBuffer buffer, int position, int end) {
    int firstTag = plan.field(0).number() << 3;
    int secondTag = plan.size() == 2 ? plan.field(1).number() << 3 : -1;
    long first = 0, second = 0;
    while (position < end) {
      int tag =
          (array != null ? array[position++] : Objects.requireNonNull(buffer).get(position++))
              & 255;
      // Preserve unknown fields, noncanonical tags, and errors in the general lossless codec.
      if (tag != firstTag && tag != secondTag) return null;
      long value = 0;
      boolean complete = false;
      for (int shift = 0; shift < 64; shift += 7) {
        if (position == end) return null;
        int octet =
            (array != null ? array[position++] : Objects.requireNonNull(buffer).get(position++))
                & 255;
        if (shift == 63 && (octet & 254) != 0) return null;
        value |= (long) (octet & 127) << shift;
        if ((octet & 128) == 0) {
          complete = true;
          break;
        }
      }
      if (!complete) return null;
      int ordinal = tag == firstTag ? 0 : 1;
      if (plan.field(ordinal).kind() == ProtoPlan.Kind.INT32) value = (int) value;
      if (ordinal == 0) first = value;
      else second = value;
    }
    return new ProtoRow(plan, first, second);
  }

  static ProtoRow decode(ProtoPlan plan, ByteBuffer source) {
    if (source.remaining() > plan.model.maxWireBytes) throw bad("Wire byte budget exceeded");
    if (plan.compactScalars) {
      int start = source.position();
      byte[] array = null;
      if (source.hasArray()) {
        array = source.array();
        start += source.arrayOffset();
      }
      ProtoRow compact = scalars(plan, array, source, start, start + source.remaining());
      if (compact != null) return compact;
    }
    return decodeRegion(plan, source.slice());
  }

  private static ProtoRow decodeRegion(ProtoPlan plan, ByteBuffer wire) {
    if (wire.remaining() > plan.model.maxWireBytes) throw bad("Wire byte budget exceeded");
    Reader input = new Reader(wire, new ProtoRow.Budget(plan.model.limits), plan.model.maxDepth);
    State state = new State(plan, input.budget);
    input.message(state, wire.remaining(), 0, 1);
    return state.finish(1);
  }

  static DataArray inspect(byte[] wire, Limits limits, int maxDepth, int maxWireBytes) {
    if (wire.length > maxWireBytes || maxWireBytes < 0 || maxDepth < 1 || maxDepth > 128)
      throw bad("Invalid wire budgets");
    Reader reader = new Reader(ByteBuffer.wrap(wire), new ProtoRow.Budget(limits), maxDepth);
    Schema schema =
        Schema.of(
            Field.requiredLong("number"),
            Field.requiredLong("wireType"),
            new Field("value", Field.Kind.ANY, false, false));
    return reader.inspect(schema, limits, wire.length, 0, 1);
  }

  private static ContractViolation bad(String message) {
    return new ContractViolation(message);
  }

  /**
   * Start with exactly the first unknown span. A single span transfers directly into the immutable
   * row, including for non-array-backed buffers. Interleaved spans grow geometrically.
   */
  private static final class UnknownFields {
    private byte[] data;
    private int used;

    UnknownFields(int first) {
      data = new byte[first];
    }

    private int append(int count) {
      if (count > Integer.MAX_VALUE - used) throw bad("Unknown field size overflow");
      int start = used;
      used += count;
      if (used > data.length) {
        int capacity = (int) Math.min(Integer.MAX_VALUE, 2L * data.length);
        data = Arrays.copyOf(data, Math.max(used, capacity));
      }
      return start;
    }

    void raw(ByteBuffer wire, int offset, int length) {
      int at = append(length);
      wire.get(offset, data, at, length);
    }

    void rejectedEnum(long tag, long value, int length) {
      int at = append(length);
      at = GeneratedOutput.varint(data, at, tag);
      GeneratedOutput.varint(data, at, value);
    }

    byte[] finish() {
      return data.length == used ? data : Arrays.copyOf(data, used);
    }
  }

  private static final class State {
    final ProtoPlan plan;
    final Object[] values;
    long presence;
    final long @Nullable [] spill;
    @Nullable UnknownFields unknown;

    UnknownFields unknown(int length) {
      if (unknown == null) unknown = new UnknownFields(length);
      return unknown;
    }

    boolean invalidMapEnum;
    long retainedCells;
    long retainedBytes;

    private void cells(long count) {
      if (count < 0 || count > plan.limits().maxCells() - retainedCells)
        throw bad("Protobuf cell budget exceeded");
      retainedCells += count;
    }

    private void bytes(long count) {
      if (count < 0 || count > plan.limits().maxStringBytes() - retainedBytes)
        throw bad("Protobuf payload budget exceeded");
      retainedBytes += count;
    }

    private void retained(Object value, int depth) {
      if (value instanceof String text) bytes(2L * text.length());
      else if (value instanceof OwnedArray array) {
        cells(array.size());
        if (!array.isBytes()) for (int i = 0; i < array.size(); i++) retained(array.get(i), depth);
      } else if (value instanceof ProtoAccess) {
        // Only deduplicated map entries need a retained traversal. Ordinary children pass
        // their already checked totals directly to their parent before their state is released.
        var budget = new ProtoRow.Budget(plan.limits());
        budget.value(value, depth, plan.maxDepth());
        cells(budget.cellCount());
        bytes(budget.byteCount());
      }
    }

    State(ProtoPlan plan, ProtoRow.Budget budget) {
      budget.cells(plan.size());
      this.plan = plan;
      values = new Object[plan.size()];
      spill = plan.size() > 64 ? new long[(plan.size() - 1) >>> 6] : null;
      for (int i = 0; i < values.length; i++)
        values[i] = ProtoRow.Builder.defaultValue(plan.field(i));
    }

    void select(int ordinal) {
      presence = ProtoRow.selectOneof(plan, values, presence, spill, ordinal);
      presence = ProtoRow.withPresence(presence, spill, ordinal, true);
    }

    @SuppressWarnings("unchecked")
    void add(int ordinal, Object value) {
      Object old = values[ordinal];
      List<Object> list;
      if (old instanceof List<?>) list = (List<Object>) old;
      else {
        list = new ArrayList<>();
        values[ordinal] = list;
      }
      list.add(value);
      presence = ProtoRow.withPresence(presence, spill, ordinal, true);
    }

    ProtoRow finish(int depth) {
      if (plan.definition().mapEntry()
          && plan.field(1).kind().message()
          && values[1] == Missing.INSTANCE) {
        if (depth >= plan.maxDepth()) throw bad("Map value nesting budget exceeded");
        values[1] = plan.nested(1).newBuilder().build();
        presence = ProtoRow.withPresence(presence, spill, 1, true);
      }
      retainedCells = 0;
      retainedBytes = 0;
      cells(values.length);
      for (int i = 0; i < values.length; i++) {
        var field = plan.field(i);
        if (values[i] instanceof State nested) {
          values[i] = nested.finish(depth + 1);
          cells(nested.retainedCells);
          bytes(nested.retainedBytes);
        } else if (values[i] instanceof List<?> items) {
          // This list belongs only to this decoder. Finish nested values in place, then
          // copy directly into the immutable sequence instead of cloning a staging array.
          @SuppressWarnings("unchecked")
          List<Object> finished = (List<Object>) items;
          if (!field.map()) cells(finished.size());
          for (int j = 0; j < finished.size(); j++) {
            Object item = finished.get(j);
            if (item instanceof State nested) {
              finished.set(j, nested.finish(depth + 1));
              if (!field.map()) {
                cells(nested.retainedCells);
                bytes(nested.retainedBytes);
              }
            } else if (!field.map()) retained(item, depth);
          }
          if (field.map()) {
            Map<Object, Object> entries = new LinkedHashMap<>();
            var data = DataLibrary.factory().getUncached();
            for (Object entry : finished) entries.put(ProtoRow.mapKey(data.read(entry, 0)), entry);
            values[i] = DataArray.copyOf(entries.values());
            retained(values[i], depth);
          } else {
            values[i] = DataArray.copyOf(finished);
          }
        } else retained(values[i], depth);
        if (!field.explicitPresence())
          presence =
              ProtoRow.withPresence(presence, spill, i, ProtoRow.nonDefault(field, values[i]));
        if (field.required() && !ProtoRow.present(presence, spill, i))
          throw bad("Missing required field: " + field.name());
      }
      if (unknown != null) {
        bytes(unknown.used);
      }
      // Parsing work, required fields and retained totals have all been checked. Static/batch
      // storage still validates normalized field contracts while constructing its final layout.
      return ProtoRow.decoded(
          plan, values, presence, spill, unknown == null ? null : unknown.finish());
    }
  }

  private static final class Reader {
    final ByteBuffer wire;
    final ProtoRow.Budget budget;
    final int maxDepth;
    int position;

    Reader(ByteBuffer wire, ProtoRow.Budget budget, int maxDepth) {
      this.wire = wire;
      this.budget = budget;
      this.maxDepth = maxDepth;
    }

    long varint(int end) {
      long value = 0;
      for (int shift = 0; shift < 64; shift += 7) {
        if (position >= end) throw bad("Truncated varint");
        int b = wire.get(position++) & 255;
        if (shift == 63 && (b & 254) != 0) throw bad("Varint overflow");
        value |= (long) (b & 127) << shift;
        if ((b & 128) == 0) return value;
      }
      throw bad("Malformed varint");
    }

    int length(int end) {
      long length = varint(end);
      if (length < 0 || length > end - position) throw bad("Truncated or oversized field");
      return (int) length;
    }

    long fixed(int width, int end) {
      if (end - position < width) throw bad("Truncated fixed-width field");
      long value = 0;
      for (int i = 0; i < width; i++) value |= (long) (wire.get(position++) & 255) << (i * 8);
      return value;
    }

    int tag(int end) {
      long tag = varint(end);
      if (tag < 0 || tag > 0xffffffffL || (tag >>> 3) == 0 || (tag & 7) > 5)
        throw bad("Invalid wire tag");
      return (int) tag;
    }

    void message(State state, int end, int group, int depth) {
      if (depth > maxDepth) throw bad("Protobuf nesting budget exceeded");
      while (position < end) {
        int start = position;
        int tag = tag(end), number = tag >>> 3, wireType = tag & 7;
        if (wireType == 4) {
          if (group != number) throw bad("Unexpected end group");
          return;
        }
        int ordinal = state.plan.ordinal(number);
        var field = ordinal < 0 ? null : state.plan.field(ordinal);
        boolean packed =
            field != null && field.repeated() && field.kind().packable() && wireType == 2;
        if (field == null || (!packed && wireType != field.kind().wire)) {
          skip(tag, end, depth);
          retain(state, start);
          continue;
        }
        if (packed) {
          int count = length(end), packedEnd = position + count;
          while (position < packedEnd) {
            Object value = scalar(field.kind(), packedEnd);
            var enumeration = field.enumType();
            if (enumeration != null && !enumeration.accepts(((Long) value).intValue())) {
              long unpackedTag = (long) number << 3;
              long rejected = (Long) value;
              int length =
                  GeneratedOutput.varintSize(unpackedTag) + GeneratedOutput.varintSize(rejected);
              budget.bytes(length);
              state.unknown(length).rejectedEnum(unpackedTag, rejected, length);
            } else {
              budget.cells(1);
              state.add(ordinal, value);
            }
          }
          continue;
        }
        Object value;
        if (field.kind().message()) {
          if (depth >= maxDepth) throw bad("Protobuf nesting budget exceeded");
          State nested;
          if (!field.repeated() && state.values[ordinal] instanceof State existing)
            nested = existing;
          else nested = new State(state.plan.nested(ordinal), budget);
          if (!field.repeated()) state.select(ordinal);
          if (field.kind() == ProtoPlan.Kind.GROUP) message(nested, end, number, depth + 1);
          else {
            int count = length(end), nestedEnd = position + count;
            message(nested, nestedEnd, 0, depth + 1);
          }
          if (field.map() && nested.invalidMapEnum) {
            retain(state, start);
            continue;
          }
          value = nested;
        } else {
          value = scalar(field.kind(), end);
          var enumeration = field.enumType();
          if (state.plan.definition().mapEntry()
              && ordinal == 1
              && enumeration != null
              && !enumeration.accepts(((Long) value).intValue())) state.invalidMapEnum = true;
          if (enumeration != null && !enumeration.accepts(((Long) value).intValue())) {
            retain(state, start);
            continue;
          }
        }
        if (field.repeated()) {
          budget.cells(1);
          state.add(ordinal, value);
        } else {
          state.select(ordinal);
          state.values[ordinal] = value;
        }
      }
      if (group != 0) throw bad("Unterminated group");
      if (state.plan.definition().mapEntry()
          && state.plan.field(1).kind().message()
          && state.values[1] == Missing.INSTANCE) {
        if (depth >= maxDepth) throw bad("Protobuf nesting budget exceeded");
        state.values[1] = new State(state.plan.nested(1), budget);
        state.presence = ProtoRow.withPresence(state.presence, state.spill, 1, true);
      }
    }

    void retain(State state, int start) {
      budget.bytes(position - start);
      state.unknown(position - start).raw(wire, start, position - start);
    }

    Object scalar(ProtoPlan.Kind kind, int end) {
      return switch (kind) {
        case INT32, ENUM -> (long) (int) varint(end);
        case UINT32 -> varint(end) & 0xffffffffL;
        case INT64 -> varint(end);
        case UINT64 -> unsigned(varint(end));
        case SINT32 -> {
          int n = (int) varint(end);
          yield (long) ((n >>> 1) ^ -(n & 1));
        }
        case SINT64 -> {
          long n = varint(end);
          yield (n >>> 1) ^ -(n & 1);
        }
        case FIXED32 -> fixed(4, end);
        case SFIXED32 -> (long) (int) fixed(4, end);
        case FIXED64 -> unsigned(fixed(8, end));
        case SFIXED64 -> fixed(8, end);
        case BOOL -> varint(end) != 0;
        case FLOAT -> (double) Float.intBitsToFloat((int) fixed(4, end));
        case DOUBLE -> Double.longBitsToDouble(fixed(8, end));
        case STRING -> {
          int count = length(end);
          budget.bytes(2L * utf16Length(position, count));
          String result =
              wire.hasArray()
                  ? new String(
                      wire.array(), wire.arrayOffset() + position, count, StandardCharsets.UTF_8)
                  : StandardCharsets.UTF_8.decode(wire.slice(position, count)).toString();
          position += count;
          yield result;
        }
        case BYTES -> {
          int count = length(end);
          budget.cells(count);
          DataArray result = DataArray.copyOfBytes(wire.slice(position, count));
          position += count;
          yield result;
        }
        default -> throw bad("Message must use structured decoder");
      };
    }

    // Validate and count before allocating the decoded string, using the public UTF-16 budget.
    int utf16Length(int start, int count) {
      int cursor = start, end = start + count, units = 0;
      while (cursor < end) {
        int first = wire.get(cursor++) & 255;
        if (first < 128) {
          units++;
          continue;
        }
        int tails, code, minimum;
        if (first >= 0xc2 && first <= 0xdf) {
          tails = 1;
          code = first & 31;
          minimum = 0x80;
        } else if (first >= 0xe0 && first <= 0xef) {
          tails = 2;
          code = first & 15;
          minimum = 0x800;
        } else if (first >= 0xf0 && first <= 0xf4) {
          tails = 3;
          code = first & 7;
          minimum = 0x10000;
        } else throw bad("Invalid UTF-8 leading byte");
        if (tails > end - cursor) throw bad("Truncated UTF-8");
        for (int i = 0; i < tails; i++) {
          int next = wire.get(cursor++) & 255;
          if ((next & 0xc0) != 0x80) throw bad("Invalid UTF-8 continuation");
          code = code << 6 | next & 63;
        }
        if (code < minimum || code > 0x10ffff || (code >= 0xd800 && code <= 0xdfff))
          throw bad("Invalid Unicode scalar");
        units += code >= 0x10000 ? 2 : 1;
      }
      return units;
    }

    DataArray inspect(Schema schema, Limits limits, int end, int group, int depth) {
      if (depth > maxDepth) throw bad("Unknown group nesting budget exceeded");
      List<Object> fields = new ArrayList<>();
      while (position < end) {
        int tag = tag(end), number = tag >>> 3, type = tag & 7;
        if (type == 4) {
          if (number != group) throw bad("Mismatched group");
          return new DataArray(fields.toArray());
        }
        budget.cells(4);
        Object value =
            switch (type) {
              case 0 -> {
                long n = varint(end);
                yield n >= 0 ? n : unsigned(n);
              }
              case 1 -> {
                long n = fixed(8, end);
                yield n >= 0 ? n : unsigned(n);
              }
              case 2 -> scalar(ProtoPlan.Kind.BYTES, end);
              case 3 -> inspect(schema, limits, end, number, depth + 1);
              case 5 -> fixed(4, end);
              default -> throw bad("Invalid wire type");
            };
        fields.add(
            Batch.copyOf(
                    schema,
                    Collections.singletonList(new Object[] {(long) number, (long) type, value}),
                    limits)
                .row(0));
      }
      if (group != 0) throw bad("Unterminated group");
      return new DataArray(fields.toArray());
    }

    void skip(int tag, int end, int depth) {
      switch (tag & 7) {
        case 0 -> varint(end);
        case 1 -> fixed(8, end);
        case 2 -> {
          int count = length(end);
          position += count;
        }
        case 3 -> {
          if (depth >= maxDepth) throw bad("Unknown group nesting budget exceeded");
          boolean closed = false;
          while (position < end) {
            int child = tag(end);
            if ((child & 7) == 4) {
              if ((child >>> 3) != (tag >>> 3)) throw bad("Mismatched group");
              closed = true;
              break;
            }
            skip(child, end, depth + 1);
          }
          if (!closed) throw bad("Unterminated unknown group");
        }
        case 5 -> fixed(4, end);
        default -> throw bad("Unexpected end group");
      }
    }
  }

  private static Object unsigned(long value) {
    return Values.normalize(
        value >= 0
            ? BigInteger.valueOf(value)
            : BigInteger.valueOf(value & Long.MAX_VALUE).setBit(63));
  }

  static byte[] encode(ProtoAccess row) {
    if (row instanceof ProtoRow owned && owned.plan().compactScalars) return encodeScalars(owned);
    byte[] result = new byte[encodedSize(row)];
    new Writer(result, result.length).message(row);
    return result;
  }

  static int encodedSize(ProtoAccess row) {
    if (row instanceof ProtoRow owned) {
      int cached = owned.cachedSize();
      if (cached >= 0) return cached;
    }
    Writer sizing = new Writer(null, row.plan().maxWireBytes());
    sizing.message(row);
    if (row instanceof ProtoRow owned) owned.cacheSize(sizing.position);
    return sizing.position;
  }

  static int encodeInto(ProtoAccess row, ByteBuffer destination) {
    if (destination.isReadOnly()) throw new java.nio.ReadOnlyBufferException();
    int size = encodedSize(row);
    if (size > destination.remaining()) throw new java.nio.BufferOverflowException();
    int start = destination.position();
    try {
      new Writer(size, destination).message(row);
      if (destination.position() - start != size) throw bad("Encoded size mismatch");
      return size;
    } catch (RuntimeException | Error failure) {
      destination.position(start);
      throw failure;
    }
  }

  private static byte[] encodeScalars(ProtoRow row) {
    ProtoPlan plan = row.plan();
    long first = row.scalarUnchecked(0);
    long second = plan.size() == 2 ? row.scalarUnchecked(1) : 0;
    byte[] unknown = row.unknown();
    // Compact plans prove implicit zero defaults and one-byte tags for INT32/INT64 fields.
    // Use long arithmetic: canonical negative INT32 values can expand beyond their input size.
    long size = unknown.length;
    if (first != 0) size += 1 + GeneratedOutput.varintSize(first);
    if (second != 0) size += 1 + GeneratedOutput.varintSize(second);
    if (size > plan.maxWireBytes()) throw bad("Encoded wire budget exceeded");
    byte[] result = new byte[(int) size];
    int position = 0;
    if (first != 0) {
      result[position++] = (byte) (plan.field(0).number() << 3);
      position = GeneratedOutput.varint(result, position, first);
    }
    if (second != 0) {
      result[position++] = (byte) (plan.field(1).number() << 3);
      position = GeneratedOutput.varint(result, position, second);
    }
    if (unknown.length != 0) System.arraycopy(unknown, 0, result, position, unknown.length);
    assert position + unknown.length == result.length;
    return result;
  }

  private static final class Writer {
    final byte @Nullable [] target;
    final @Nullable ByteBuffer region;
    final int limit;
    int position;

    Writer(byte @Nullable [] target, int limit) {
      this.target = target;
      this.region = null;
      this.limit = limit;
    }

    Writer(int size, ByteBuffer region) {
      this.target = null;
      this.region = region;
      this.limit = size;
    }

    void octet(int value) {
      if (position >= limit) throw bad("Encoded wire budget exceeded");
      if (target != null) target[position] = (byte) value;
      else if (region != null) region.put((byte) value);
      position++;
    }

    void varint(long value) {
      if (target == null && region == null) {
        advance(GeneratedOutput.varintSize(value));
        return;
      }
      while ((value & ~127L) != 0) {
        octet((int) value & 127 | 128);
        value >>>= 7;
      }
      octet((int) value);
    }

    void advance(int count) {
      if (count > limit - position) throw bad("Encoded wire budget exceeded");
      position += count;
    }

    void fixed(long value, int count) {
      if (target == null && region == null) {
        advance(count);
        return;
      }
      for (int i = 0; i < count; i++) {
        octet((int) value);
        value >>>= 8;
      }
    }

    void message(ProtoAccess row) {
      if (row instanceof ProtoRow owned && owned.plan().compactScalars) {
        ProtoPlan plan = owned.plan();
        for (int i = 0; i < plan.size(); i++) {
          long value = owned.scalarUnchecked(i);
          if (value == 0) continue;
          varint((long) plan.field(i).number() << 3);
          varint(value);
        }
        raw(owned.unknown());
        return;
      }
      for (int i = 0; i < row.plan().size(); i++) {
        if (!row.has(i)) continue;
        var field = row.plan().field(i);
        Object value = row.get(i);
        if (field.repeated()) {
          OwnedArray array = (OwnedArray) value;
          if (field.packed()) {
            Writer size = new Writer(null, limit);
            for (int j = 0; j < array.size(); j++) size.scalar(field.kind(), array.get(j));
            varint((long) field.number() << 3 | 2);
            varint(size.position);
            if (target == null && region == null) advance(size.position);
            else for (int j = 0; j < array.size(); j++) scalar(field.kind(), array.get(j));
          } else for (int j = 0; j < array.size(); j++) field(field, array.get(j));
        } else field(field, value);
      }
      byte[] unknown =
          row instanceof ProtoRow owned
              ? owned.unknown()
              : row instanceof SlabRow slab
                  ? slab.unknownFieldBytes()
                  : ((GeneratedMessage) row).unknown;
      raw(unknown);
    }

    void raw(byte[] bytes) {
      if (bytes.length == 0) return;
      if (bytes.length > limit - position) throw bad("Encoded wire budget exceeded");
      if (target != null) System.arraycopy(bytes, 0, target, position, bytes.length);
      else if (region != null) region.put(bytes);
      position += bytes.length;
    }

    void field(ProtoPlan.FieldPlan field, Object value) {
      varint((long) field.number() << 3 | field.kind().wire);
      if (field.kind().message()) {
        ProtoAccess row = (ProtoAccess) value;
        if (field.kind() == ProtoPlan.Kind.MESSAGE) {
          int length = encodedSize(row);
          varint(length);
          if (target == null && region == null) {
            advance(length);
            return;
          }
        }
        message(row);
        if (field.kind() == ProtoPlan.Kind.GROUP) varint((long) field.number() << 3 | 4);
      } else scalar(field.kind(), value);
    }

    long integer(Object value) {
      if (value instanceof Long n) return n;
      try {
        return com.oracle.truffle.api.interop.InteropLibrary.getUncached()
            .asBigInteger(value)
            .longValue();
      } catch (com.oracle.truffle.api.interop.UnsupportedMessageException e) {
        throw bad("Invalid integer");
      }
    }

    // utf8Length has already checked every surrogate and the caller reserved the exact
    // output range. Write directly into that window without allocating an encoder per field.
    private static void putUtf8(ByteBuffer out, String text) {
      for (int i = 0; i < text.length(); i++) {
        int c = text.charAt(i);
        if (c < 128) {
          out.put((byte) c);
          continue;
        }
        if (c < 2048) {
          out.put((byte) (0xc0 | (c >>> 6)));
        } else {
          if (Character.isHighSurrogate((char) c)) {
            c = Character.toCodePoint((char) c, text.charAt(++i));
            out.put((byte) (0xf0 | (c >>> 18)));
            out.put((byte) (0x80 | ((c >>> 12) & 63)));
          } else {
            out.put((byte) (0xe0 | (c >>> 12)));
          }
          out.put((byte) (0x80 | ((c >>> 6) & 63)));
        }
        out.put((byte) (0x80 | (c & 63)));
      }
    }

    void scalar(ProtoPlan.Kind kind, Object value) {
      switch (kind) {
        case INT32, INT64, UINT32, UINT64, ENUM -> varint(integer(value));
        case SINT32 -> {
          int n = (int) integer(value);
          varint(Integer.toUnsignedLong(n << 1 ^ n >> 31));
        }
        case SINT64 -> {
          long n = integer(value);
          varint(n << 1 ^ n >> 63);
        }
        case FIXED32, SFIXED32 -> fixed(integer(value), 4);
        case FIXED64, SFIXED64 -> fixed(integer(value), 8);
        case BOOL -> varint((Boolean) value ? 1 : 0);
        case FLOAT -> fixed(Float.floatToRawIntBits(((Double) value).floatValue()), 4);
        case DOUBLE -> fixed(Double.doubleToRawLongBits((Double) value), 8);
        case STRING -> {
          String text = (String) value;
          int length = GeneratedOutput.utf8Length(text);
          varint(length);
          if (length > limit - position) throw bad("Encoded wire budget exceeded");
          if (region != null) putUtf8(region, text);
          position =
              target == null
                  ? position + length
                  : GeneratedOutput.utf8Contents(target, position, text, length);
        }
        case BYTES -> {
          OwnedArray bytes = (OwnedArray) value;
          varint(bytes.size());
          int length = bytes.size();
          if (length > limit - position) throw bad("Encoded wire budget exceeded");
          if (target != null) bytes.copyBytesTo(target, position);
          else if (region != null) {
            if (bytes instanceof DataArray array) array.copyBytesTo(region);
            else for (int i = 0; i < length; i++) region.put(((Long) bytes.get(i)).byteValue());
          }
          position += length;
        }
        default -> throw bad("Message must use structured encoder");
      }
    }
  }
}
