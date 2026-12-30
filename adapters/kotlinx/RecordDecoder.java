package dev.elide.truffledata.kotlinx;

import dev.elide.truffledata.Field;
import dev.elide.truffledata.Schema;
import dev.elide.truffledata.tape.TypedRecord;
import kotlinx.serialization.SerializationException;
import kotlinx.serialization.descriptors.PrimitiveKind;
import kotlinx.serialization.descriptors.SerialDescriptor;
import kotlinx.serialization.descriptors.StructureKind;
import kotlinx.serialization.encoding.AbstractDecoder;
import kotlinx.serialization.encoding.CompositeDecoder;
import kotlinx.serialization.modules.SerializersModule;
import kotlinx.serialization.modules.SerializersModuleBuildersKt;
import org.jspecify.annotations.NullMarked;
import org.jspecify.annotations.Nullable;

/** One generated flat record read. The calling worker owns and closes the row. */
@NullMarked
public final class RecordDecoder extends AbstractDecoder {
  private final TypedRecord row;
  private int field = -1;

  /** Reject stale generated ordinals before allocating a native handle. */
  public static void verify(Schema schema, SerialDescriptor descriptor) {
    if (descriptor.getKind() != StructureKind.CLASS.INSTANCE
        || descriptor.getElementsCount() != schema.size()
        || !schema.uniqueNames())
      throw new SerializationException("Incompatible plan for " + descriptor.getSerialName());
    for (int i = 0; i < schema.size(); i++) {
      Field field = schema.field(i);
      SerialDescriptor element = descriptor.getElementDescriptor(i);
      if (!field.name().equals(descriptor.getElementName(i))
          || field.optional() != descriptor.isElementOptional(i)
          || field.nullable() != element.isNullable()
          || element.isInline()
          || element.getKind() != primitive(field))
        throw new SerializationException("Incompatible plan field " + field.name());
    }
  }

  private static PrimitiveKind primitive(Field field) {
    return switch (field.kind()) {
      case STRING -> PrimitiveKind.STRING.INSTANCE;
      case BOOLEAN -> PrimitiveKind.BOOLEAN.INSTANCE;
      case FLOAT64 -> PrimitiveKind.DOUBLE.INSTANCE;
      case INT64 -> {
        var width = field.constraints().integer();
        if (width == null || !width.signed())
          throw new SerializationException("Expected signed integer");
        yield switch (width.bits()) {
          case 8 -> PrimitiveKind.BYTE.INSTANCE;
          case 16 -> PrimitiveKind.SHORT.INSTANCE;
          case 32 -> PrimitiveKind.INT.INSTANCE;
          case 64 -> PrimitiveKind.LONG.INSTANCE;
          default -> throw new SerializationException("Unsupported integer width");
        };
      }
      default -> throw new SerializationException("Unsupported plan field " + field.name());
    };
  }

  public RecordDecoder(TypedRecord row) {
    this.row = row;
  }

  @Override
  public SerializersModule getSerializersModule() {
    return SerializersModuleBuildersKt.EmptySerializersModule();
  }

  @Override
  public int decodeElementIndex(SerialDescriptor descriptor) {
    while (++field < descriptor.getElementsCount()) {
      if (row.isPresent(field)) return field;
    }
    return CompositeDecoder.DECODE_DONE;
  }

  @Override
  public boolean decodeNotNullMark() {
    return !row.isNull(field);
  }

  @Override
  public @Nullable Void decodeNull() {
    return null;
  }

  @Override
  public String decodeString() {
    return row.stringValue(field);
  }

  @Override
  public boolean decodeBoolean() {
    return row.booleanValue(field);
  }

  @Override
  public long decodeLong() {
    return row.longValue(field);
  }

  @Override
  public byte decodeByte() {
    long value = decodeLong();
    if (value != (byte) value) throw new SerializationException("Byte overflow");
    return (byte) value;
  }

  @Override
  public short decodeShort() {
    long value = decodeLong();
    if (value != (short) value) throw new SerializationException("Short overflow");
    return (short) value;
  }

  @Override
  public int decodeInt() {
    return Math.toIntExact(decodeLong());
  }

  @Override
  public double decodeDouble() {
    return row.doubleValue(field);
  }
}
