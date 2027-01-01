import dev.elide.truffledata.Field;
import dev.elide.truffledata.Schema;
import dev.elide.truffledata.capnp.CapnpPlan;
import dev.elide.truffledata.cbor.CborPlan;
import dev.elide.truffledata.jvm.JvmSerialization;
import dev.elide.truffledata.kdl.KdlDocument;
import dev.elide.truffledata.kdl.KdlPlan;
import dev.elide.truffledata.rkyv.FfmRkyv;
import dev.elide.truffledata.rkyv.RkyvPlan;
import dev.elide.truffledata.rkyv.RkyvVector;
import dev.elide.truffledata.rkyv.SvmRkyv;
import dev.elide.truffledata.v8.V8;
import example.staticplans.SampleSchema;
import java.io.ByteArrayInputStream;
import java.io.ByteArrayOutputStream;
import java.lang.foreign.Arena;
import java.lang.foreign.MemorySegment;
import java.nio.ByteBuffer;
import java.nio.ByteOrder;
import java.nio.channels.Channels;
import java.nio.charset.StandardCharsets;
import java.nio.file.Path;
import java.util.List;
import org.capnproto.MessageBuilder;
import org.capnproto.Serialize;
import org.graalvm.nativeimage.ImageInfo;

/**
 * Exercises the published codecs using only an application schema, the reader jars and a native
 * attachment.
 */
public final class ReaderConsumer {
  public static void main(String[] args) throws Exception {
    var cbor = new CborPlan(Schema.of(Field.requiredLong("id")));
    var decoded = cbor.decode(cbor.encode(new Object[] {42L}));
    if (decoded.getLong(0) != 42) throw new AssertionError("CBOR record");
    // The receiving application has no class with this name, even on Native Image.
    var type =
        new JvmSerialization.Descriptor(
            "example.Unavailable",
            1L,
            JvmSerialization.Kind.SERIALIZABLE,
            List.of(new JvmSerialization.Field("self", "Lexample/Unavailable;")),
            null);
    var instance = new JvmSerialization.Instance(type);
    instance.fields().get(type.name()).put("self", instance);
    var copy = (JvmSerialization.Instance) JvmSerialization.decode(JvmSerialization.encode(instance));
    if (copy.fields().get(type.name()).get("self") != copy)
      throw new AssertionError("JVM serialization cycle");
    var array = new V8.DenseArray();
    array.add(array);
    var clone = (V8.DenseArray) V8.decode(V8.encode(array));
    if (clone.getFirst() != clone) throw new AssertionError("V8 serialization cycle");

    var port =
        KdlPlan.compile(Schema.of(Field.requiredLong("port")), List.of("cluster", "service"), 0);
    var input =
        new ByteArrayInputStream("cluster { service port=8080 }".getBytes(StandardCharsets.UTF_8));
    var services = port.read(KdlDocument.parse(input));
    var service = services.row(0);
    if (services.size() != 1 || service.getLong(0) != 8080)
      throw new AssertionError("KDL reader returned the wrong port");

    var message = new MessageBuilder();
    message.initRoot(SampleSchema.Sample.factory).setId(42);
    var wire = new ByteArrayOutputStream();
    Serialize.write(Channels.newChannel(wire), message);
    var plan = new CapnpPlan<>(SampleSchema.Sample.factory);
    if (plan.borrow(ByteBuffer.wrap(wire.toByteArray())).getId() != 42) {
      throw new AssertionError("Cap’n Proto reader returned the wrong ID");
    }

    // Archived Vec<u32> with one element, followed by its relative pointer and length.
    byte[] bytes =
        ByteBuffer.allocate(12)
            .order(ByteOrder.LITTLE_ENDIAN)
            .putInt(42)
            .putInt(-4)
            .putInt(1)
            .array();
    try (var arena = Arena.ofConfined()) {
      RkyvVector values;
      if (ImageInfo.inImageCode()) {
        values = new SvmRkyv().borrow(RkyvPlan.U32, bytes, 0, bytes.length);
      } else {
        var segment = arena.allocate(bytes.length, 4);
        segment.copyFrom(MemorySegment.ofArray(bytes));
        values = new FfmRkyv(Path.of(args[0]), arena).borrow(RkyvPlan.U32, segment);
      }
      if (values.size() != 1 || values.get(0) != 42) {
        throw new AssertionError("rkyv reader returned the wrong vector");
      }
    }
    System.out.println("CBOR, JVM serialization, V8, KDL, Cap’n Proto and rkyv reader jars passed");
  }
}
