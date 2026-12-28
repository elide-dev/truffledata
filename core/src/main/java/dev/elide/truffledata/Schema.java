package dev.elide.truffledata;

import java.util.Arrays;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.function.IntFunction;
import org.jspecify.annotations.Nullable;

/** Identity is the cache key. Immutable and owned by the adapter, never globally interned. */
public final class Schema {
  private final Field[] fields;
  private final DataArray names;
  private final Map<String, Integer> ordinals;
  private final boolean uniqueNames;
  private final @Nullable String typeName;

  // Representation attachments (such as Truffle Accessors), filled on first request on slow paths.
  private @Nullable Object @Nullable [] defaults;
  private Object[] bound = new Object[0];

  public Schema(List<Field> fields) {
    this(null, fields);
  }

  public Schema(@Nullable String typeName, List<Field> fields) {
    this.typeName = typeName;
    this.fields = fields.toArray(Field[]::new);
    this.names = new DataArray(fields.stream().map(Field::name).distinct().toArray());
    Map<String, Integer> index = new HashMap<>();
    for (int i = 0; i < this.fields.length; i++) {
      String name = this.fields[i].name();
      index.merge(name, i, (previous, next) -> -1);
    }
    this.ordinals = index;
    // Duplicate labels merge into one key.
    this.uniqueNames = index.size() == this.fields.length;
  }

  public static Schema of(Field... fields) {
    return new Schema(List.of(fields));
  }

  public @Nullable String typeName() {
    return typeName;
  }

  public int size() {
    return fields.length;
  }

  public Field field(int index) {
    return fields[index];
  }

  public DataArray names() {
    return names;
  }

  /** Identity-stable per-ordinal default attachment, computed lazily. */
  @SuppressWarnings("unchecked")
  public synchronized <T> T defaultAttachment(int ordinal, IntFunction<T> factory) {
    Objects.checkIndex(ordinal, fields.length);
    var table = defaults;
    if (table == null) defaults = table = new Object[fields.length];
    Object value = table[ordinal];
    if (value == null) table[ordinal] = value = Objects.requireNonNull(factory.apply(ordinal));
    return (T) value;
  }

  /** Identity-stable attachment per ({@code this}, {@code representation}, {@code ordinal}). */
  @SuppressWarnings("unchecked")
  public synchronized <T> T attachment(
      Object representation, int ordinal, IntFunction<T> factory) {
    Objects.checkIndex(ordinal, fields.length);
    @Nullable Object[] table = null;
    for (int i = 0; i < bound.length; i += 2)
      if (bound[i] == representation) table = (@Nullable Object[]) bound[i + 1];
    if (table == null) {
      table = new Object[fields.length];
      bound = Arrays.copyOf(bound, bound.length + 2);
      bound[bound.length - 2] = representation;
      bound[bound.length - 1] = table;
    }
    Object value = table[ordinal];
    if (value == null) table[ordinal] = value = Objects.requireNonNull(factory.apply(ordinal));
    return (T) value;
  }

  /** Whether every field has its own label (no two ordinals share a name). */
  public boolean uniqueNames() {
    return uniqueNames;
  }

  /** Duplicate labels remain available by ordinal; named access must be unambiguous. */
  public int indexOf(String name) {
    return ordinals.getOrDefault(name, -1);
  }

  public boolean requiredDouble(int index) {
    if (index < 0 || index >= fields.length) return false;
    Field field = fields[index];
    return field.kind() == Field.Kind.FLOAT64 && !field.nullable() && !field.optional();
  }

  public boolean requiredBoolean(int index) {
    if (index < 0 || index >= fields.length) return false;
    Field field = fields[index];
    return field.kind() == Field.Kind.BOOLEAN && !field.nullable() && !field.optional();
  }

  public boolean requiredLong(int index) {
    if (index < 0 || index >= fields.length) return false;
    Field field = fields[index];
    return field.kind() == Field.Kind.INT64 && !field.nullable() && !field.optional();
  }
}
