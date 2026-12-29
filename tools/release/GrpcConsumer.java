import dev.elide.truffledata.Limits;
import dev.elide.truffledata.grpc.GrpcFrames;
import dev.elide.truffledata.protobuf.ProtoPlan;
import dev.elide.truffledata.protobuf.ProtoRow;
import java.lang.foreign.Arena;
import java.lang.foreign.ValueLayout;
import java.nio.file.Path;
import java.util.List;
import org.graalvm.nativeimage.ImageInfo;

/** Run with the published shared library or statically linked archive. */
public final class GrpcConsumer {
  public static void main(String[] args) {
    try (var arena = Arena.ofConfined()) {
      var frames =
          ImageInfo.inImageRuntimeCode()
              ? GrpcFrames.linked()
              : GrpcFrames.load(Path.of(args[0]), arena);
      var field =
          new ProtoPlan.FieldPlan(
              "service",
              1,
              ProtoPlan.Kind.STRING,
              false,
              false,
              false,
              false,
              false,
              -1,
              "",
              null,
              "");
      var type = new ProtoPlan.Type("demo.Request", false, List.of(field));
      var plan = new ProtoPlan.Model(null, List.of(type), Limits.DEFAULT, 8, 64).type(type.name());
      ProtoRow request;
      try (var lease = Arena.ofConfined()) {
        var input =
            lease.allocateFrom(
                ValueLayout.JAVA_BYTE, new byte[] {0, 0, 0, 0, 6, 10, 4, 'd', 'e', 'm', 'o'});
        request = frames.decode(plan, input.asReadOnly());
      }
      if (!"demo".equals(request.get(0))) throw new AssertionError();
      var output = frames.encode(plan, request, arena.allocate(128));
      if (output.byteSize() != 11
          || frames.payloadSize(output, 64) != 6
          || !"demo".equals(frames.decode(plan, output).get(0))) throw new AssertionError();
      try {
        frames.payloadSize(output, 5);
        throw new AssertionError("oversize payload accepted");
      } catch (IllegalArgumentException expected) {
        // Rejected before payload decoding.
      }
      output.set(ValueLayout.JAVA_BYTE, 0, (byte) 1);
      try {
        frames.payloadSize(output, 64);
        throw new AssertionError("compressed payload accepted");
      } catch (UnsupportedOperationException expected) {
        // Identity only.
      }
    }
  }
}
