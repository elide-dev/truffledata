import dev.elide.truffledata.capnp.CapnpPlan;
import dev.elide.truffledata.rkyv.FfmRkyv;
import dev.elide.truffledata.rkyv.RkyvPlan;
import dev.elide.truffledata.rkyv.RkyvVector;
import dev.elide.truffledata.rkyv.SvmRkyv;
import example.staticplans.SampleSchema;
import java.io.ByteArrayOutputStream;
import java.lang.foreign.Arena;
import java.lang.foreign.MemorySegment;
import java.nio.ByteBuffer;
import java.nio.ByteOrder;
import java.nio.channels.Channels;
import java.nio.file.Path;
import org.capnproto.MessageBuilder;
import org.capnproto.Serialize;
import org.graalvm.nativeimage.ImageInfo;

/** Reads both formats using only an application schema, the reader jars and a native attachment. */
public final class ReaderConsumer {
  public static void main(String[] args) throws Exception {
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
    System.out.println("Cap’n Proto and rkyv reader jars passed");
  }
}
