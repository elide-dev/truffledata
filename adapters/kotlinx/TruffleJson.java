package dev.elide.truffledata.kotlinx;

import dev.elide.truffledata.json.*;
import java.nio.charset.StandardCharsets;
import java.util.Arrays;
import java.util.Objects;
import kotlinx.serialization.*;
import kotlinx.serialization.descriptors.*;
import kotlinx.serialization.encoding.*;
import kotlinx.serialization.modules.SerializersModule;
import kotlinx.serialization.modules.SerializersModuleBuildersKt;
import org.jspecify.annotations.NullMarked;
import org.jspecify.annotations.Nullable;

/** Strict JSON for generated kotlinx serializers. Immutable and shareable across workers. */
@NullMarked
public final class TruffleJson implements StringFormat {
  public static final TruffleJson Default =
      new TruffleJson(SerializersModuleBuildersKt.EmptySerializersModule(), false, false);

  private static final JsonFormatOptions OUTPUT_OPTIONS =
      JsonFormatOptions.STRICT.withMaxDepth(128);
  // One immutable, bounded event sequence per format. There is no serializer, model,
  // scalar value or completed document in this cache. Names include string map keys.
  private volatile @Nullable Shape shape;
  private static final int MAX_EVENTS = 512;
  private static final int MAX_FIELDS = 256;
  private final SerializersModule module;
  private final boolean ignoreUnknownKeys;
  private final boolean encodeDefaults;

  public TruffleJson(SerializersModule module, boolean ignoreUnknownKeys, boolean encodeDefaults) {
    this.module = Objects.requireNonNull(module);
    this.ignoreUnknownKeys = ignoreUnknownKeys;
    this.encodeDefaults = encodeDefaults;
  }

  @Override
  public SerializersModule getSerializersModule() {
    return module;
  }

  @Override
  public <T> T decodeFromString(DeserializationStrategy<? extends T> strategy, String input) {
    return read(strategy, JsonCodec.reader(input));
  }

  /** Decode UTF-8 using the build-selected backend. */
  public <T> T decodeFromByteArray(DeserializationStrategy<? extends T> strategy, byte[] input) {
    try (JsonInput document = JsonInput.open(input, 0, input.length)) {
      return read(strategy, document.reader());
    } catch (IllegalArgumentException e) {
      throw failure(e);
    }
  }

  /** Reuse a worker's native session without moving its tape or retaining its input. */
  public <T> T decodeFromByteArray(
      DeserializationStrategy<? extends T> strategy, byte[] input, JsonSession session) {
    try {
      return JsonCodec.withReader(session, input, reader -> read(strategy, reader));
    } catch (IllegalArgumentException e) {
      throw failure(e);
    }
  }

  /** Read an already parsed document. The caller owns the message. */
  public <T> T decodeFromMessage(
      DeserializationStrategy<? extends T> strategy, JsonMessage message) {
    return read(strategy, JsonCodec.reader(message));
  }

  private <T> T read(DeserializationStrategy<? extends T> strategy, JsonReader reader) {
    try {
      T result = strategy.deserialize(new Input(reader));
      reader.finish();
      return result;
    } catch (IllegalArgumentException e) {
      throw failure(e);
    }
  }

  @Override
  public <T> String encodeToString(SerializationStrategy<? super T> strategy, T value) {
    try {
      Output output = new Output(shape);
      strategy.serialize(output, value);
      return output.finish();
    } catch (IllegalArgumentException e) {
      throw failure(e);
    }
  }

  private static SerializationException failure(IllegalArgumentException e) {
    return e instanceof SerializationException s
        ? s
        : new SerializationException("Invalid JSON", e);
  }

  private static void checkKind(SerialDescriptor descriptor) {
    SerialKind kind = descriptor.getKind();
    if (kind == StructureKind.MAP.INSTANCE) {
      SerialDescriptor key = descriptor.getElementDescriptor(0);
      if (key.isNullable() || key.getKind() != PrimitiveKind.STRING.INSTANCE)
        throw new SerializationException("Expected non-null string map keys");
    } else if (!(kind instanceof StructureKind)) {
      throw new SerializationException("Unsupported structure " + descriptor.getSerialName());
    }
  }

  private final class Input extends AbstractDecoder {
    private final JsonReader reader;
    private int index;
    private @Nullable Input child;

    Input(JsonReader reader) {
      this.reader = reader;
    }

    @Override
    public SerializersModule getSerializersModule() {
      return module;
    }

    @Override
    public CompositeDecoder beginStructure(SerialDescriptor descriptor) {
      checkKind(descriptor);
      if (descriptor.getKind() == StructureKind.LIST.INSTANCE) reader.beginArray();
      else reader.beginObject();
      Input next = child;
      if (next == null) child = next = new Input(reader);
      next.index = 0;
      return next;
    }

    @Override
    public int decodeElementIndex(SerialDescriptor descriptor) {
      SerialKind kind = descriptor.getKind();
      if (kind == StructureKind.LIST.INSTANCE || kind == StructureKind.MAP.INSTANCE)
        return reader.hasNext() ? index++ : DECODE_DONE;
      while (true) {
        String name = reader.tryName();
        if (name == null) return DECODE_DONE;
        int field =
            index < descriptor.getElementsCount() && descriptor.getElementName(index).equals(name)
                ? index
                : descriptor.getElementIndex(name);
        if (field >= 0) index = field + 1;
        if (field != UNKNOWN_NAME) return field;
        if (!ignoreUnknownKeys) throw new SerializationException("Unknown key " + name);
        reader.skipValue();
      }
    }

    @Override
    public void endStructure(SerialDescriptor descriptor) {
      if (descriptor.getKind() == StructureKind.LIST.INSTANCE) reader.endArray();
      else reader.endObject();
    }

    @Override
    public Decoder decodeInline(SerialDescriptor descriptor) {
      throw new SerializationException("Unsupported inline type " + descriptor.getSerialName());
    }

    @Override
    public boolean decodeNotNullMark() {
      return reader.peek() != JsonReader.Token.NULL;
    }

    @Override
    public @Nullable Void decodeNull() {
      reader.nextNull();
      return null;
    }

    @Override
    public boolean decodeBoolean() {
      return reader.nextBoolean();
    }

    @Override
    public byte decodeByte() {
      return Byte.parseByte(reader.nextNumber());
    }

    @Override
    public short decodeShort() {
      return Short.parseShort(reader.nextNumber());
    }

    @Override
    public int decodeInt() {
      return Integer.parseInt(reader.nextNumber());
    }

    @Override
    public long decodeLong() {
      return Long.parseLong(reader.nextNumber());
    }

    @Override
    public float decodeFloat() {
      float value = Float.parseFloat(reader.nextNumber());
      if (!Float.isFinite(value)) throw new SerializationException("Float overflow");
      return value;
    }

    @Override
    public double decodeDouble() {
      double value = Double.parseDouble(reader.nextNumber());
      if (!Double.isFinite(value)) throw new SerializationException("Double overflow");
      return value;
    }

    @Override
    public String decodeString() {
      String value = reader.tryString();
      return value != null ? value : reader.nextName();
    }

    @Override
    public char decodeChar() {
      String text = reader.nextString();
      if (text.length() != 1) throw new SerializationException("Expected one character");
      return text.charAt(0);
    }

    @Override
    public int decodeEnum(SerialDescriptor descriptor) {
      String name = reader.nextString();
      int ordinal = descriptor.getElementIndex(name);
      if (ordinal == UNKNOWN_NAME) throw new SerializationException("Unknown enum value " + name);
      return ordinal;
    }
  }

  private static final KSerializer<String> STRING =
      kotlinx.serialization.builtins.BuiltinSerializersKt.serializer(
          kotlin.jvm.internal.StringCompanionObject.INSTANCE);
  private static final char NAME = ':', VALUE = 'v';

  private record Shape(char[] events, String[] names, byte[][] parts) {}

  private static void emit(JsonWriter writer, char event, @Nullable Object arg) {
    switch (event) {
      case '{' -> writer.beginObject();
      case '[' -> writer.beginArray();
      case '}' -> writer.endObject();
      case ']' -> writer.endArray();
      case NAME -> writer.name((String) Objects.requireNonNull(arg));
      default -> writer.value(arg);
    }
  }

  private final class Output extends AbstractEncoder {
    private boolean key;
    private final @Nullable Shape plan;
    private int index, field, count;
    private final @Nullable Object[] values;
    private @Nullable JsonWriter writer;
    private char @Nullable [] recording;
    private @Nullable String @Nullable [] names;

    Output(@Nullable Shape plan) {
      this.plan = plan;
      values = new Object[plan == null ? 0 : plan.parts.length - 1];
      if (plan == null) {
        writer = new JsonWriter(OUTPUT_OPTIONS);
        recording = new char[MAX_EVENTS];
        names = new String[MAX_FIELDS];
      }
    }

    // Only defer immutable scalars. On any deviation resume the regular writer
    // at the exact same event, without invoking a user serializer twice.
    private void event(char op, @Nullable Object arg) {
      Shape layout = plan;
      if (layout != null && writer == null) {
        if (index < layout.events.length && layout.events[index] == op) {
          if (op == NAME) {
            if (layout.names[field].equals(arg)) {
              field++;
              index++;
              return;
            }
          } else if (op != VALUE) {
            index++;
            return;
          } else if (arg == null
              || arg instanceof String
              || arg instanceof Integer
              || arg instanceof Boolean) {
            values[count++] = arg;
            index++;
            return;
          }
        }
        writer = replay(layout);
      }
      emit(Objects.requireNonNull(writer), op, arg);
      if (recording != null) {
        if (index >= MAX_EVENTS
            || field >= MAX_FIELDS
            || (op == NAME && ((String) Objects.requireNonNull(arg)).length() > 64)) {
          recording = null;
          return;
        }
        recording[index++] = op;
        if (op == NAME) Objects.requireNonNull(names)[field++] = (String) arg;
        if (op == VALUE) count++;
      }
    }

    private JsonWriter replay(Shape layout) {
      JsonWriter fallback = new JsonWriter(OUTPUT_OPTIONS);
      int f = 0, v = 0;
      for (int i = 0; i < index; i++) {
        char op = layout.events[i];
        emit(fallback, op, op == NAME ? layout.names[f++] : op == VALUE ? values[v++] : null);
      }
      return fallback;
    }

    // JsonWriter has already checked depth, duplicates, keys and structure. Re-emit
    // just the syntax with JSON null placeholders, then split at those known offsets.
    private void learn(char[] ops) {
      JsonWriter syntax = new JsonWriter(OUTPUT_OPTIONS);
      byte[][] parts = new byte[count + 1][];
      int[] cuts = new int[count + 1];
      int f = 0, v = 0;
      for (int i = 0; i < index; i++) {
        char op = ops[i];
        emit(syntax, op, op == NAME ? Objects.requireNonNull(names)[f++] : null);
        if (op == VALUE) cuts[v++] = syntax.length() - "null".length();
      }
      String template = syntax.finish();
      cuts[count] = template.length();
      int start = 0;
      for (int i = 0; i <= count; i++) {
        String literal = template.substring(start, cuts[i]);
        for (int k = 0; k < literal.length(); k++) if (literal.charAt(k) > 255) return;
        parts[i] = literal.getBytes(StandardCharsets.ISO_8859_1);
        start = cuts[i] + "null".length();
      }
      shape =
          new Shape(
              Arrays.copyOf(ops, index),
              Arrays.copyOf(Objects.requireNonNull(names), field),
              parts);
    }

    String finish() {
      if (writer != null) {
        String result = writer.finish();
        if (recording != null) learn(recording);
        return result;
      }
      Shape layout = Objects.requireNonNull(plan);
      if (index != layout.events.length) return replay(layout).finish();
      // Keep speculation bounded. Longer output, escaping and non-Latin text use
      // the same checked writer as the first call.
      byte[] data = new byte[2048];
      int at = 0;
      for (int i = 0; i <= count; i++) {
        byte[] part = layout.parts[i];
        if (part.length > data.length - at) return replay(layout).finish();
        System.arraycopy(part, 0, data, at, part.length);
        at += part.length;
        if (i == count) break;
        Object arg = values[i];
        if (arg instanceof String text) {
          int n = text.length();
          if (n > data.length - at - 2) return replay(layout).finish();
          data[at++] = 34;
          for (int k = 0; k < n; k++) {
            char c = text.charAt(k);
            if (c < 32 || c > 255 || c == 34 || c == 92) return replay(layout).finish();
            data[at++] = (byte) c;
          }
          data[at++] = 34;
        } else {
          String literal = String.valueOf(arg);
          if (literal.length() > data.length - at) return replay(layout).finish();
          for (int k = 0; k < literal.length(); k++) data[at++] = (byte) literal.charAt(k);
        }
      }
      return new String(data, 0, at, StandardCharsets.ISO_8859_1);
    }

    @Override
    public SerializersModule getSerializersModule() {
      return module;
    }

    @Override
    public CompositeEncoder beginStructure(SerialDescriptor descriptor) {
      checkKind(descriptor);
      if (descriptor.getKind() == StructureKind.LIST.INSTANCE) event('[', null);
      else event('{', null);
      return this;
    }

    @Override
    public boolean shouldEncodeElementDefault(SerialDescriptor descriptor, int index) {
      return encodeDefaults;
    }

    @Override
    public boolean encodeElement(SerialDescriptor descriptor, int index) {
      SerialKind kind = descriptor.getKind();
      if (kind == StructureKind.MAP.INSTANCE) key = (index & 1) == 0;
      else if (kind != StructureKind.LIST.INSTANCE) event(NAME, descriptor.getElementName(index));
      return true;
    }

    @Override
    public void endStructure(SerialDescriptor descriptor) {
      if (descriptor.getKind() == StructureKind.LIST.INSTANCE) event(']', null);
      else event('}', null);
    }

    @Override
    public <T> void encodeSerializableElement(
        SerialDescriptor descriptor,
        int index,
        SerializationStrategy<? super T> serializer,
        T value) {
      encodeElement(descriptor, index);
      if (serializer == STRING) encodeString((String) value);
      else serializer.serialize(this, value);
    }

    @Override
    public <T> void encodeNullableSerializableElement(
        SerialDescriptor descriptor,
        int index,
        SerializationStrategy<? super T> serializer,
        @Nullable T value) {
      encodeElement(descriptor, index);
      if (value == null) encodeNullableSerializableValue(serializer, value);
      else if (serializer == STRING) encodeString((String) value);
      else serializer.serialize(this, value);
    }

    @Override
    public Encoder encodeInline(SerialDescriptor descriptor) {
      throw new SerializationException("Unsupported inline type " + descriptor.getSerialName());
    }

    @Override
    public void encodeString(String value) {
      if (key) {
        event(NAME, value);
        key = false;
      } else event(VALUE, value);
    }

    @Override
    public void encodeChar(char value) {
      event(VALUE, String.valueOf(value));
    }

    @Override
    public void encodeNull() {
      event(VALUE, null);
    }

    @Override
    public void encodeValue(Object value) {
      event(VALUE, value);
    }

    @Override
    public void encodeEnum(SerialDescriptor descriptor, int ordinal) {
      event(VALUE, descriptor.getElementName(ordinal));
    }
  }
}
