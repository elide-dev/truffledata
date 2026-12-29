package dev.elide.truffledata.kotlinx;

import dev.elide.truffledata.json.*;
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
      JsonWriter writer = new JsonWriter(JsonFormatOptions.STRICT.withMaxDepth(128));
      strategy.serialize(new Output(writer), value);
      return writer.finish();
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
      return new Input(reader);
    }

    @Override
    public int decodeElementIndex(SerialDescriptor descriptor) {
      while (reader.hasNext()) {
        SerialKind kind = descriptor.getKind();
        if (kind == StructureKind.LIST.INSTANCE || kind == StructureKind.MAP.INSTANCE)
          return index++;
        String name = reader.nextName();
        int field = descriptor.getElementIndex(name);
        if (field != UNKNOWN_NAME) return field;
        if (!ignoreUnknownKeys) throw new SerializationException("Unknown key " + name);
        reader.skipValue();
      }
      return DECODE_DONE;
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
      return reader.peek() == JsonReader.Token.NAME ? reader.nextName() : reader.nextString();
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

  private final class Output extends AbstractEncoder {
    private final JsonWriter writer;
    private boolean key;

    Output(JsonWriter writer) {
      this.writer = writer;
    }

    @Override
    public SerializersModule getSerializersModule() {
      return module;
    }

    @Override
    public CompositeEncoder beginStructure(SerialDescriptor descriptor) {
      checkKind(descriptor);
      if (descriptor.getKind() == StructureKind.LIST.INSTANCE) writer.beginArray();
      else writer.beginObject();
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
      else if (kind != StructureKind.LIST.INSTANCE) writer.name(descriptor.getElementName(index));
      return true;
    }

    @Override
    public void endStructure(SerialDescriptor descriptor) {
      if (descriptor.getKind() == StructureKind.LIST.INSTANCE) writer.endArray();
      else writer.endObject();
    }

    @Override
    public Encoder encodeInline(SerialDescriptor descriptor) {
      throw new SerializationException("Unsupported inline type " + descriptor.getSerialName());
    }

    @Override
    public void encodeString(String value) {
      if (key) {
        writer.name(value);
        key = false;
      } else writer.value(value);
    }

    @Override
    public void encodeChar(char value) {
      writer.value(String.valueOf(value));
    }

    @Override
    public void encodeNull() {
      writer.value(null);
    }

    @Override
    public void encodeValue(Object value) {
      writer.value(value);
    }

    @Override
    public void encodeEnum(SerialDescriptor descriptor, int ordinal) {
      writer.value(descriptor.getElementName(ordinal));
    }
  }
}
