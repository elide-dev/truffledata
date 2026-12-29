package dev.elide.truffledata.tape;

import dev.elide.myna.values.ValueTape;
import dev.elide.truffledata.Schema;
import java.math.BigInteger;
import java.nio.charset.StandardCharsets;
import java.util.Arrays;
import java.util.HashMap;
import java.util.Map;
import java.util.Objects;
import org.jspecify.annotations.Nullable;

/**
 * Validates and materializes a {@link TypedOwner} directly from an already-parsed {@link TapeValue}
 * subtree without re-serializing or re-parsing UTF-8 bytes.
 */
public final class TapeTypedDecoder {
  private static final BigInteger MAX_UINT64 =
      BigInteger.ONE.shiftLeft(64).subtract(BigInteger.ONE);

  private final TypedLayout layout;
  private final TapeFormat format;
  private final Map<String, Integer>[] fieldOrdinals;

  private int[] recordPlan = new int[8];
  private int[] recordBase = new int[8];
  private long[] recordPresent = new long[8];
  private long[] recordNulls = new long[8];
  private int recordCount;

  private long[] slotBits = new long[32];
  private @Nullable String[] slotTexts = new String[32];
  private int slotCount;

  @SuppressWarnings("unchecked")
  private TapeTypedDecoder(TypedLayout layout, TapeFormat format) {
    this.layout = layout;
    this.format = format;
    this.fieldOrdinals = (Map<String, Integer>[]) new Map<?, ?>[layout.records.length];
    for (int r = 0; r < layout.records.length; r++) {
      Schema schema = layout.records[r];
      Map<String, Integer> map = new HashMap<>(schema.size() * 2);
      for (int i = 0; i < schema.size(); i++) {
        map.put(schema.field(i).name(), i);
      }
      this.fieldOrdinals[r] = map;
    }
  }

  /**
   * Decodes {@code subtree} against {@code layout} into a standalone {@link TypedOwner} whose
   * lifetime is independent of {@code subtree}'s {@link TapeOwner}.
   */
  public static TypedOwner decode(TypedLayout layout, TapeValue subtree, TapeFormat format) {
    Objects.requireNonNull(layout);
    Objects.requireNonNull(subtree);
    Objects.requireNonNull(format);
    TapeTypedDecoder decoder = new TapeTypedDecoder(layout, format);
    int rootEntry = decoder.reserveRecords(1);
    decoder.decodeRecord(rootEntry, 0, subtree, 1);
    return new Owner(
        layout.records,
        format,
        Arrays.copyOf(decoder.recordPlan, decoder.recordCount),
        Arrays.copyOf(decoder.recordBase, decoder.recordCount),
        Arrays.copyOf(decoder.recordPresent, decoder.recordCount),
        Arrays.copyOf(decoder.recordNulls, decoder.recordCount),
        Arrays.copyOf(decoder.slotBits, decoder.slotCount),
        Arrays.copyOf(decoder.slotTexts, decoder.slotCount));
  }

  private int reserveRecords(int count) {
    int base = recordCount;
    int needed = Math.addExact(recordCount, count);
    if (needed > recordPlan.length) {
      int cap = Math.max(needed, recordPlan.length * 2);
      recordPlan = Arrays.copyOf(recordPlan, cap);
      recordBase = Arrays.copyOf(recordBase, cap);
      recordPresent = Arrays.copyOf(recordPresent, cap);
      recordNulls = Arrays.copyOf(recordNulls, cap);
    }
    recordCount = needed;
    return base;
  }

  private int reserveSlots(int count) {
    int base = slotCount;
    int needed = Math.addExact(slotCount, count);
    if (needed > slotBits.length) {
      int cap = Math.max(needed, slotBits.length * 2);
      slotBits = Arrays.copyOf(slotBits, cap);
      slotTexts = Arrays.copyOf(slotTexts, cap);
    }
    slotCount = needed;
    return base;
  }

  private IllegalArgumentException fail(String detail) {
    return new IllegalArgumentException("Invalid " + format.name + " typed subtree: " + detail);
  }

  private void decodeRecord(int entry, int planOrdinal, TapeValue value, int depth) {
    if (depth > TypedLayout.MAX_DEPTH) throw fail("plan depth exceeded");
    if (value.kind() != TapeValue.Kind.OBJECT) throw fail("expected object");
    Schema schema = layout.records[planOrdinal];
    int fieldCount = schema.size();
    int fieldsOffset = layout.fieldsOffset[planOrdinal];
    int base = reserveSlots(fieldCount);

    long seen = 0L;
    long present = 0L;
    long nulls = 0L;
    Map<String, Integer> lookup = fieldOrdinals[planOrdinal];

    for (Map.Entry<TapeValue, TapeValue> member : value.members()) {
      String key = member.getKey().stringValue();
      Integer localIdx = lookup.get(key);
      if (localIdx == null) {
        // Unknown fields are skipped while validating their subtree stays accessible.
        member.getValue().kind();
        continue;
      }
      int ordinal = localIdx;
      long bit = 1L << ordinal;
      if ((seen & bit) != 0L) throw fail("duplicate field '" + key + "'");
      seen |= bit;
      present |= bit;

      int row = fieldsOffset + ordinal;
      int flags = layout.flags[row];
      TapeValue fieldVal = member.getValue();
      if (fieldVal.kind() == TapeValue.Kind.NULL) {
        if ((flags & TypedLayout.FLAG_NULLABLE) == 0)
          throw fail("null not allowed for '" + key + "'");
        nulls |= bit;
        continue;
      }
      int slot = base + ordinal;
      if ((flags & TypedLayout.FLAG_REPEATED) != 0) {
        decodeRepeated(slot, row, fieldVal, depth);
      } else {
        decodeValue(slot, row, fieldVal, depth);
      }
    }

    for (int i = 0; i < fieldCount; i++) {
      int row = fieldsOffset + i;
      if ((layout.flags[row] & TypedLayout.FLAG_REQUIRED) != 0 && (present & (1L << i)) == 0L) {
        throw fail("missing required field '" + schema.field(i).name() + "'");
      }
    }

    recordPlan[entry] = planOrdinal;
    recordBase[entry] = base;
    recordPresent[entry] = present;
    recordNulls[entry] = nulls;
  }

  private void decodeRepeated(int targetSlot, int row, TapeValue value, int depth) {
    if (value.kind() != TapeValue.Kind.ARRAY) throw fail("expected array");
    int count = Math.toIntExact(value.size());
    int kind = layout.kinds[row];
    if (kind == TypedLayout.KIND_RECORD) {
      int childPlan = layout.children[row];
      int firstEntry = count == 0 ? recordCount : reserveRecords(count);
      int idx = 0;
      for (TapeValue element : value.elements()) {
        if (element.kind() == TapeValue.Kind.NULL) throw fail("null array element");
        decodeRecord(firstEntry + idx, childPlan, element, depth + 1);
        idx++;
      }
      slotBits[targetSlot] = (Integer.toUnsignedLong(firstEntry) << 32) | Integer.toUnsignedLong(count);
    } else {
      int firstSlot = count == 0 ? slotCount : reserveSlots(count);
      int idx = 0;
      for (TapeValue element : value.elements()) {
        if (element.kind() == TapeValue.Kind.NULL) throw fail("null array element");
        decodeValue(firstSlot + idx, row, element, depth);
        idx++;
      }
      slotBits[targetSlot] = (Integer.toUnsignedLong(firstSlot) << 32) | Integer.toUnsignedLong(count);
    }
  }

  private void decodeValue(int slot, int row, TapeValue value, int depth) {
    TapeOwner owner = value.owner();
    long node = value.node();
    switch (layout.kinds[row]) {
      case TypedLayout.KIND_BOOLEAN -> {
        if (value.kind() != TapeValue.Kind.BOOLEAN) throw fail("expected boolean");
        slotBits[slot] = value.booleanValue() ? 1L : 0L;
      }
      case TypedLayout.KIND_INT64 -> {
        if (value.kind() != TapeValue.Kind.NUMBER) throw fail("expected integer");
        long min = layout.minimums[row];
        long max = layout.maximums[row];
        BigInteger exact = TapeValue.exactInteger(owner, node);
        if (exact == null || exact.bitLength() >= 64) throw fail("integer out of range");
        long v = exact.longValue();
        if (v < min || v > max) throw fail("integer outside [" + min + ".." + max + "]");
        slotBits[slot] = v;
      }
      case TypedLayout.KIND_UINT64 -> {
        if (value.kind() != TapeValue.Kind.NUMBER) throw fail("expected uint64");
        BigInteger exact = TapeValue.exactInteger(owner, node);
        if (exact == null || exact.signum() < 0 || exact.compareTo(MAX_UINT64) > 0)
          throw fail("uint64 out of range");
        slotBits[slot] = exact.longValue();
      }
      case TypedLayout.KIND_FLOAT64 -> {
        if (value.kind() != TapeValue.Kind.NUMBER) throw fail("expected number");
        double d = readDouble(owner, node);
        if (!Double.isFinite(d)) throw fail("non-finite float64");
        if (layout.floatBits[row] == 32) {
          float f = (float) d;
          if (!Float.isFinite(f)) throw fail("float32 overflow");
          d = f;
        }
        slotBits[slot] = Double.doubleToRawLongBits(d);
      }
      case TypedLayout.KIND_STRING -> {
        if (value.kind() != TapeValue.Kind.STRING) throw fail("expected string");
        String text = value.stringValue();
        int unit = layout.lengthUnits[row];
        if (unit != TypedLayout.LENGTH_UNCONSTRAINED) {
          long len =
              unit == TypedLayout.LENGTH_UTF16
                  ? text.length()
                  : text.codePointCount(0, text.length());
          if (len < layout.minimumLengths[row] || len > layout.maximumLengths[row])
            throw fail("string length out of bounds");
        }
        slotTexts[slot] = text;
      }
      case TypedLayout.KIND_RECORD -> {
        int childEntry = reserveRecords(1);
        decodeRecord(childEntry, layout.children[row], value, depth + 1);
        slotBits[slot] = childEntry;
      }
      default -> throw new IllegalStateException("Unknown layout kind: " + layout.kinds[row]);
    }
  }

  private double readDouble(TapeOwner owner, long node) {
    return switch (owner.tag(node)) {
      case ValueTape.F64 -> owner.tape.doubleValue(node);
      case ValueTape.I64 -> (double) owner.tape.signedValue(node);
      case ValueTape.U64 -> {
        BigInteger u = TapeValue.exactInteger(owner, node);
        if (u == null) throw fail("invalid uint64 number");
        yield u.doubleValue();
      }
      case ValueTape.DECIMAL -> {
        try {
          yield Double.parseDouble(owner.numberText(node));
        } catch (NumberFormatException invalid) {
          throw fail("invalid decimal number");
        }
      }
      default -> throw fail("expected number");
    };
  }

  private static final class Owner extends TypedOwner {
    private final TapeFormat format;
    private int @Nullable [] recordPlan;
    private int @Nullable [] recordBase;
    private long @Nullable [] recordPresent;
    private long @Nullable [] recordNulls;
    private long @Nullable [] slotBits;
    private @Nullable String @Nullable [] slotTexts;

    Owner(
        Schema[] schemas,
        TapeFormat format,
        int[] recordPlan,
        int[] recordBase,
        long[] recordPresent,
        long[] recordNulls,
        long[] slotBits,
        @Nullable String[] slotTexts) {
      super(schemas);
      this.format = format;
      this.recordPlan = recordPlan;
      this.recordBase = recordBase;
      this.recordPresent = recordPresent;
      this.recordNulls = recordNulls;
      this.slotBits = slotBits;
      this.slotTexts = slotTexts;
    }

    @Override
    protected TapeFormat format() {
      return format;
    }

    @Override
    protected long bits(long slot) {
      return Objects.requireNonNull(slotBits)[Math.toIntExact(slot)];
    }

    @Override
    protected String text(long slot) {
      return Objects.requireNonNull(Objects.requireNonNull(slotTexts)[Math.toIntExact(slot)]);
    }

    @Override
    protected byte[] copyUtf8(long slot) {
      return text(slot).getBytes(StandardCharsets.UTF_8);
    }

    @Override
    protected long present(long entry) {
      return Objects.requireNonNull(recordPresent)[Math.toIntExact(entry)];
    }

    @Override
    protected long nulls(long entry) {
      return Objects.requireNonNull(recordNulls)[Math.toIntExact(entry)];
    }

    @Override
    protected int slotBase(long entry) {
      return Objects.requireNonNull(recordBase)[Math.toIntExact(entry)];
    }

    @Override
    protected int plan(long entry) {
      return Objects.requireNonNull(recordPlan)[Math.toIntExact(entry)];
    }

    @Override
    protected void release() {
      recordPlan = null;
      recordBase = null;
      recordPresent = null;
      recordNulls = null;
      slotBits = null;
      slotTexts = null;
    }
  }
}
