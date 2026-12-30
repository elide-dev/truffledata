package dev.elide.truffledata.kotlinx;

import dev.elide.truffledata.json.*;
import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.math.BigInteger;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.BitSet;
import java.util.LinkedHashMap;
import java.util.Locale;
import java.util.Objects;
import kotlinx.serialization.*;
import kotlinx.serialization.descriptors.*;
import kotlinx.serialization.encoding.*;
import kotlinx.serialization.json.*;
import kotlinx.serialization.json.JsonDecoder;
import kotlinx.serialization.modules.SerializersModule;
import kotlinx.serialization.modules.SerializersModuleBuildersKt;
import org.jspecify.annotations.NullMarked;
import org.jspecify.annotations.Nullable;

/** Strict JSON for generated kotlinx serializers. Immutable and shareable across workers. */
@NullMarked
public final class TruffleJson implements StringFormat, BinaryFormat {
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
  private final Json json;
  private final JsonConfiguration config;
  private final JsonCodec.ReadOptions syntax;
  private final boolean relaxed;

  public TruffleJson(SerializersModule module, boolean ignoreUnknownKeys, boolean encodeDefaults) {
    this(
        JsonKt.Json(
            Json.Default,
            builder -> {
              builder.setSerializersModule(module);
              builder.setIgnoreUnknownKeys(ignoreUnknownKeys);
              builder.setEncodeDefaults(encodeDefaults);
              return kotlin.Unit.INSTANCE;
            }));
  }

  /** Use a Kotlin Json builder for configuration and JSON-specific serializer contracts. */
  public TruffleJson(Json json) {
    this.json = json;
    module = json.getSerializersModule();
    config = json.getConfiguration();
    ignoreUnknownKeys = config.getIgnoreUnknownKeys();
    encodeDefaults = config.getEncodeDefaults();
    syntax =
        new JsonCodec.ReadOptions(
            config.getAllowComments(), config.getAllowTrailingComma(), config.isLenient());
    relaxed = !syntax.equals(JsonCodec.ReadOptions.STRICT);
    if (config.getNamingStrategy() != null
        || config.getAllowStructuredMapKeys()
        || config.getAllowSpecialFloatingPointValues()
        || config.getCoerceInputValues()
        || config.getClassDiscriminatorMode() == ClassDiscriminatorMode.ALL_JSON_OBJECTS)
      throw new IllegalArgumentException("Unsupported TruffleJson configuration");
  }

  @Override
  public SerializersModule getSerializersModule() {
    return module;
  }

  @Override
  public <T extends @Nullable Object> T decodeFromString(
      DeserializationStrategy<? extends T> strategy, String input) {
    return read(strategy, JsonCodec.reader(input, syntax));
  }

  /** Decode UTF-8 using the build-selected backend. */
  @Override
  public <T extends @Nullable Object> T decodeFromByteArray(
      DeserializationStrategy<? extends T> strategy, byte[] input) {
    if (relaxed) {
      try {
        return read(strategy, JsonCodec.reader(input, syntax));
      } catch (IllegalArgumentException e) {
        throw failure(e);
      }
    }
    try (JsonInput document = JsonInput.open(input, 0, input.length)) {
      return read(strategy, document.reader());
    } catch (IllegalArgumentException e) {
      throw byteFailure(input, e);
    }
  }

  /** Reuse a worker's native session without moving its tape or retaining its input. */
  public <T extends @Nullable Object> T decodeFromByteArray(
      DeserializationStrategy<? extends T> strategy, byte[] input, JsonSession session) {
    if (relaxed) throw new SerializationException("A native session requires strict JSON");
    try {
      return JsonCodec.withReader(session, input, reader -> read(strategy, reader));
    } catch (IllegalArgumentException e) {
      throw byteFailure(input, e);
    }
  }

  /** Read an already parsed document. The caller owns the message. */
  public <T extends @Nullable Object> T decodeFromMessage(
      DeserializationStrategy<? extends T> strategy, JsonMessage message) {
    return read(strategy, JsonCodec.reader(message));
  }

  private <T extends @Nullable Object> T read(
      DeserializationStrategy<? extends T> strategy, JsonReader reader) {
    try {
      T result = new Input(reader).decodeSerializableValue(strategy);
      reader.finish();
      return result;
    } catch (IllegalArgumentException e) {
      throw failure(e);
    }
  }

  @Override
  public <T extends @Nullable Object> String encodeToString(
      SerializationStrategy<? super T> strategy, T value) {
    try {
      Output output = new Output(shape);
      output.encodeSerializableValue(strategy, value);
      return output.finish();
    } catch (IllegalArgumentException e) {
      throw failure(e);
    }
  }

  public JsonElement parseToJsonElement(String input) {
    return decodeFromString(JsonElement.Companion.serializer(), input);
  }

  public <T extends @Nullable Object> JsonElement encodeToJsonElement(
      SerializationStrategy<? super T> strategy, T value) {
    return json.encodeToJsonElement(strategy, value);
  }

  public <T extends @Nullable Object> T decodeFromJsonElement(
      DeserializationStrategy<? extends T> strategy, JsonElement tree) {
    return json.decodeFromJsonElement(strategy, tree);
  }

  @Override
  public <T extends @Nullable Object> byte[] encodeToByteArray(
      SerializationStrategy<? super T> strategy, T value) {
    return encodeToString(strategy, value).getBytes(StandardCharsets.UTF_8);
  }

  /** Buffer one bounded UTF-8 document. The stream remains caller-owned. */
  public <T extends @Nullable Object> T decodeFromStream(
      DeserializationStrategy<? extends T> strategy, InputStream stream) throws IOException {
    int limit = 64 * 1024 * 1024;
    byte[] bytes = stream.readNBytes(limit + 1);
    if (bytes.length > limit) throw new SerializationException("JSON input exceeds 64 MiB");
    return decodeFromByteArray(strategy, bytes);
  }

  public <T extends @Nullable Object> void encodeToStream(
      SerializationStrategy<? super T> strategy, T value, OutputStream stream) throws IOException {
    stream.write(encodeToByteArray(strategy, value));
  }

  // The native parser reports a status code. Recover a position on malformed input
  // without retrying a serializer or bypassing a native resource limit.
  private static SerializationException byteFailure(byte[] input, IllegalArgumentException error) {
    if (!(error instanceof SerializationException)
        && input.length <= 64 * 1024 * 1024
        && (input.length == 0
            || String.valueOf(error.getMessage()).startsWith("Invalid JSON input or contract"))) {
      try {
        JsonReader diagnostic = JsonCodec.reader(input, 0, input.length);
        diagnostic.skipValue();
        diagnostic.finish();
      } catch (IllegalArgumentException syntax) {
        return new SerializationException("Invalid JSON: " + syntax.getMessage(), error);
      }
    }
    return failure(error);
  }

  private static SerializationException failure(IllegalArgumentException e) {
    return e instanceof SerializationException s
        ? s
        : new SerializationException("Invalid JSON: " + e.getMessage(), e);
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

  private int lookup(SerialDescriptor descriptor, String name) {
    int field = descriptor.getElementIndex(name);
    if (field != CompositeDecoder.UNKNOWN_NAME || !config.getUseAlternativeNames()) return field;
    for (int i = 0; i < descriptor.getElementsCount(); i++) {
      for (var annotation : descriptor.getElementAnnotations(i)) {
        if (annotation instanceof JsonNames aliases) {
          for (String alias : aliases.names()) {
            if (!name.equals(alias)) continue;
            if (field >= 0 && field != i)
              throw new SerializationException("Ambiguous JSON alias " + name);
            field = i;
          }
        }
      }
    }
    return field;
  }

  private int enumIndex(SerialDescriptor descriptor, String name) {
    if (!config.getDecodeEnumsCaseInsensitive()) return lookup(descriptor, name);
    String folded = name.toLowerCase(Locale.ROOT);
    int match = CompositeDecoder.UNKNOWN_NAME;
    for (int i = 0; i < descriptor.getElementsCount(); i++) {
      boolean matches = descriptor.getElementName(i).toLowerCase(Locale.ROOT).equals(folded);
      if (config.getUseAlternativeNames()) {
        for (var annotation : descriptor.getElementAnnotations(i)) {
          if (annotation instanceof JsonNames aliases) {
            for (String alias : aliases.names())
              matches |= alias.toLowerCase(Locale.ROOT).equals(folded);
          }
        }
      }
      if (matches) {
        if (match >= 0) throw new SerializationException("Ambiguous enum value " + name);
        match = i;
      }
    }
    return match;
  }

  private static boolean unsigned(SerialDescriptor descriptor) {
    return descriptor.isInline()
        && switch (descriptor.getSerialName()) {
          case "kotlin.UByte", "kotlin.UShort", "kotlin.UInt", "kotlin.ULong" -> true;
          default -> false;
        };
  }

  private static JsonElement tree(JsonReader reader, int depth) {
    if (depth >= 128
        && (reader.peek() == JsonReader.Token.BEGIN_OBJECT
            || reader.peek() == JsonReader.Token.BEGIN_ARRAY))
      throw new SerializationException("JSON tree nesting limit exceeded");
    return switch (reader.peek()) {
      case BEGIN_OBJECT -> {
        reader.beginObject();
        var fields = new LinkedHashMap<String, JsonElement>();
        while (reader.hasNext()) fields.put(reader.nextName(), tree(reader, depth + 1));
        reader.endObject();
        yield new JsonObject(fields);
      }
      case BEGIN_ARRAY -> {
        reader.beginArray();
        var items = new ArrayList<JsonElement>();
        while (reader.hasNext()) items.add(tree(reader, depth + 1));
        reader.endArray();
        yield new JsonArray(items);
      }
      case NULL -> {
        reader.nextNull();
        yield JsonNull.INSTANCE;
      }
      case NUMBER -> JsonElementKt.JsonUnquotedLiteral(reader.nextNumber());
      case BOOLEAN -> JsonElementKt.JsonPrimitive(reader.nextBoolean());
      case STRING -> JsonElementKt.JsonPrimitive(reader.nextString());
      default -> throw new SerializationException("Expected JSON value");
    };
  }

  private final class Input extends AbstractDecoder implements JsonDecoder {
    private @Nullable BitSet seen;
    private int missing;
    private boolean implicitNull;

    @Override
    public Json getJson() {
      return json;
    }

    @Override
    public JsonElement decodeJsonElement() {
      return tree(reader, 0);
    }

    @Override
    public <T extends @Nullable Object> T decodeSerializableValue(
        DeserializationStrategy<? extends T> strategy) {
      if (strategy instanceof SealedClassSerializer<?>
          || strategy instanceof PolymorphicSerializer<?>)
        return json.decodeFromJsonElement(strategy, decodeJsonElement());
      return strategy.deserialize(this);
    }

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
      next.implicitNull = false;
      next.missing = 0;
      next.seen =
          !config.getExplicitNulls() && descriptor.getKind() == StructureKind.CLASS.INSTANCE
              ? new BitSet(descriptor.getElementsCount())
              : null;
      return next;
    }

    @Override
    public int decodeElementIndex(SerialDescriptor descriptor) {
      SerialKind kind = descriptor.getKind();
      if (kind == StructureKind.LIST.INSTANCE || kind == StructureKind.MAP.INSTANCE)
        return reader.hasNext() ? index++ : DECODE_DONE;
      while (true) {
        String name = reader.tryName();
        if (name == null) {
          while (seen != null && missing < descriptor.getElementsCount()) {
            int slot = missing++;
            if (!seen.get(slot)
                && !descriptor.isElementOptional(slot)
                && descriptor.getElementDescriptor(slot).isNullable()) {
              implicitNull = true;
              return slot;
            }
          }
          return DECODE_DONE;
        }
        int field =
            index < descriptor.getElementsCount() && descriptor.getElementName(index).equals(name)
                ? index
                : lookup(descriptor, name);
        if (field >= 0) {
          index = field + 1;
          if (seen != null) seen.set(field);
        }
        if (field != UNKNOWN_NAME) return field;
        if (!ignoreUnknownKeys
            && descriptor.getAnnotations().stream()
                .noneMatch(JsonIgnoreUnknownKeys.class::isInstance))
          throw new SerializationException("Unknown key " + name);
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
      if (!unsigned(descriptor)) return this;
      // The compiler uses signed storage for unsigned value classes. Keep the
      // conversion local to this scalar, including when nested inside another inline class.
      return new AbstractDecoder() {
        @Override
        public SerializersModule getSerializersModule() {
          return module;
        }

        @Override
        public int decodeElementIndex(SerialDescriptor ignored) {
          throw new SerializationException("Expected unsigned scalar");
        }

        private int narrow(int max) {
          int value = Integer.parseInt(reader.nextNumber());
          if (value < 0 || value > max)
            throw new SerializationException("Unsigned integer overflow");
          return value;
        }

        @Override
        public byte decodeByte() {
          return (byte) narrow(255);
        }

        @Override
        public short decodeShort() {
          return (short) narrow(65535);
        }

        @Override
        public int decodeInt() {
          return Integer.parseUnsignedInt(reader.nextNumber());
        }

        @Override
        public long decodeLong() {
          return Long.parseUnsignedLong(reader.nextNumber());
        }
      };
    }

    @Override
    public boolean decodeNotNullMark() {
      return !implicitNull && reader.peek() != JsonReader.Token.NULL;
    }

    @Override
    public @Nullable Void decodeNull() {
      if (!implicitNull) reader.nextNull();
      implicitNull = false;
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
      if (syntax.unquoted()) {
        if (reader.peek() == JsonReader.Token.NUMBER) return reader.nextNumber();
        if (reader.peek() == JsonReader.Token.BOOLEAN)
          return Boolean.toString(reader.nextBoolean());
      }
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
      int ordinal = enumIndex(descriptor, name);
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

  private JsonWriter writer() {
    return new JsonWriter(
        OUTPUT_OPTIONS, config.getPrettyPrint() ? config.getPrettyPrintIndent() : null);
  }

  private final class Output extends AbstractEncoder implements JsonEncoder {
    @Override
    public Json getJson() {
      return json;
    }

    @Override
    public <T extends @Nullable Object> void encodeSerializableValue(
        SerializationStrategy<? super T> strategy, T value) {
      if (value instanceof JsonElement element
          && (strategy == JsonElement.Companion.serializer()
              || strategy == JsonPrimitive.Companion.serializer()
              || strategy == JsonArray.Companion.serializer()
              || strategy == JsonObject.Companion.serializer())) encodeJsonElement(element);
      else if (strategy instanceof SealedClassSerializer<?>
          || strategy instanceof PolymorphicSerializer<?>)
        encodeJsonElement(json.encodeToJsonElement(strategy, value));
      else strategy.serialize(this, value);
    }

    @Override
    public void encodeJsonElement(JsonElement element) {
      if (writer == null) writer = replay(Objects.requireNonNull(plan));
      recording = null;
      writeTree(writer, element);
    }

    private void writeTree(JsonWriter out, JsonElement element) {
      if (element instanceof JsonObject object) {
        out.beginObject();
        for (var entry : object.entrySet()) {
          out.name(entry.getKey());
          writeTree(out, entry.getValue());
        }
        out.endObject();
      } else if (element instanceof JsonArray array) {
        out.beginArray();
        for (var item : array) writeTree(out, item);
        out.endArray();
      } else if (element instanceof JsonNull) out.value(null);
      else {
        JsonPrimitive primitive = (JsonPrimitive) element;
        String text = primitive.getContent();
        if (primitive.isString()) out.value(text);
        else if (text.equals("true") || text.equals("false")) out.value(Boolean.valueOf(text));
        else out.number(text);
      }
    }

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
        writer = writer();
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
      JsonWriter fallback = writer();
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
      JsonWriter syntax = writer();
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
    public <T extends @Nullable Object> void encodeSerializableElement(
        SerialDescriptor descriptor,
        int index,
        SerializationStrategy<? super T> serializer,
        T value) {
      encodeElement(descriptor, index);
      if (serializer == STRING) encodeString((String) value);
      else encodeSerializableValue(serializer, value);
    }

    @Override
    public <T extends @Nullable Object> void encodeNullableSerializableElement(
        SerialDescriptor descriptor,
        int index,
        SerializationStrategy<? super T> serializer,
        @Nullable T value) {
      if (value == null
          && !config.getExplicitNulls()
          && descriptor.getKind() == StructureKind.CLASS.INSTANCE) return;
      encodeElement(descriptor, index);
      if (value == null) encodeNullableSerializableValue(serializer, value);
      else if (serializer == STRING) encodeString((String) value);
      else encodeSerializableValue(serializer, value);
    }

    @Override
    public Encoder encodeInline(SerialDescriptor descriptor) {
      if (!unsigned(descriptor)) return this;
      return new AbstractEncoder() {
        @Override
        public SerializersModule getSerializersModule() {
          return module;
        }

        @Override
        public void encodeByte(byte value) {
          event(VALUE, Byte.toUnsignedInt(value));
        }

        @Override
        public void encodeShort(short value) {
          event(VALUE, Short.toUnsignedInt(value));
        }

        @Override
        public void encodeInt(int value) {
          event(VALUE, Integer.toUnsignedLong(value));
        }

        @Override
        public void encodeLong(long value) {
          event(VALUE, value < 0 ? new BigInteger(Long.toUnsignedString(value)) : value);
        }
      };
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
