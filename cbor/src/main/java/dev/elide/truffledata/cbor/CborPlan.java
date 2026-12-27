package dev.elide.truffledata.cbor;

import dev.elide.truffledata.*;
import java.math.BigInteger;
import java.util.*;
import org.jspecify.annotations.Nullable;

/** Descriptor-order binding for CBOR records. The schema controls requiredness and nullability. */
public final class CborPlan {
  private final Schema schema;
  private final Map<String, Long> labels;
  private final Map<Long, Integer> ordinals;
  private final boolean ignoreUnknown;
  private final Limits limits;

  public CborPlan(Schema schema) {
    this(schema, Map.of(), false, Limits.DEFAULT);
  }

  /** Read both names and configured integer labels. Prefer configured labels on write. */
  public CborPlan(Schema schema, Map<String, Long> labels, boolean ignoreUnknown, Limits limits) {
    limits.check(1, schema.size());
    if (!schema.uniqueNames()) throw new IllegalArgumentException("Duplicate CBOR field name");
    this.schema = schema;
    this.labels = Map.copyOf(labels);
    this.ignoreUnknown = ignoreUnknown;
    this.limits = limits;
    ordinals = new HashMap<>();
    this.labels.forEach(
        (name, label) -> {
          int index = schema.indexOf(name);
          if (index < 0 || ordinals.put(label, index) != null)
            throw new IllegalArgumentException("Unknown field or duplicate CBOR label");
        });
  }

  public Batch.Row decode(byte[] input) {
    if (!(Cbor.decode(input) instanceof Map<?, ?> map))
      throw new ContractViolation("Expected CBOR record");
    Object[] fields = new Object[schema.size()];
    Arrays.fill(fields, Missing.INSTANCE);
    for (var entry : map.entrySet()) {
      int i =
          switch (entry.getKey()) {
            case String name -> schema.indexOf(name);
            case Long label -> ordinals.getOrDefault(label, -1);
            default -> -1;
          };
      if (i < 0) {
        if (ignoreUnknown) continue;
        throw new ContractViolation("Unknown CBOR field");
      }
      if (fields[i] != Missing.INSTANCE) throw new ContractViolation("Duplicate CBOR field");
      fields[i] = owned(entry.getValue(), schema.field(i));
    }
    return row(schema, fields);
  }

  private Batch.Row row(Schema type, Object[] fields) {
    return Batch.copyOf(type, Collections.singletonList(fields), limits).row(0);
  }

  private Object owned(Object value, @Nullable Field field) {
    if (field != null && field.kind() == Field.Kind.EXACT && value instanceof Long n)
      return Values.normalize(BigInteger.valueOf(n));
    if (value instanceof byte[] bytes) return DataArray.copyOfBytes(bytes);
    if (value instanceof List<?> list) {
      if (list.size() > limits.maxCells()) throw new ContractViolation("CBOR array too large");
      Object[] items = new Object[list.size()];
      for (int i = 0; i < items.length; i++)
        items[i] = owned(list.get(i), field == null ? null : field.constraints().element());
      return new DataArray(items);
    }
    if (value instanceof Map<?, ?> map) {
      limits.check(1, map.size());
      var fields = new ArrayList<Field>();
      Object[] values = new Object[map.size()];
      for (var entry : map.entrySet()) {
        if (!(entry.getKey() instanceof String name))
          throw new ContractViolation("Expected nested CBOR field name");
        values[fields.size()] = owned(entry.getValue(), null);
        fields.add(new Field(name, Field.Kind.ANY, true, false));
      }
      return row(new Schema(fields), values);
    }
    return Values.normalize(value);
  }

  /** Encode normalized constructor values. Omit Missing and preserve explicit nulls. */
  public byte[] encode(Object[] fields) {
    return Cbor.encode(record(row(schema, fields), labels));
  }

  private static Map<Object, Object> record(Batch.Row row, Map<String, Long> labels) {
    if (!row.schema().uniqueNames()) throw new ContractViolation("Duplicate CBOR field name");
    var result = new LinkedHashMap<Object, Object>();
    for (int i = 0; i < row.schema().size(); i++) {
      Object value = row.get(i);
      if (value == Missing.INSTANCE) continue;
      String name = row.schema().field(i).name();
      Long label = labels.get(name);
      result.put(label == null ? name : label, wire(value, row.schema().field(i)));
    }
    return result;
  }

  private static Object wire(Object value, @Nullable Field field) {
    if (value instanceof Double n && field != null && field.constraints().floatBits() == 32)
      return n.floatValue();
    if (value instanceof OwnedArray array) {
      if (array.isBytes()) {
        byte[] bytes = new byte[array.size()];
        array.copyBytesTo(bytes, 0);
        return bytes;
      }
      var items = new ArrayList<>();
      for (int i = 0; i < array.size(); i++)
        items.add(wire(array.get(i), field == null ? null : field.constraints().element()));
      return items;
    }
    if (value instanceof Batch.Row row) return record(row, Map.of());
    if (value instanceof ExactNumber exact) {
      var n = exact.decimal().stripTrailingZeros();
      if (n.scale() > 0 || (long) n.precision() - n.scale() > 20)
        throw new ContractViolation("Expected CBOR integer");
      return n.toBigIntegerExact();
    }
    return value;
  }
}
