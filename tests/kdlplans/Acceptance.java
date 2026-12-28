package example.kdlplans;

import com.oracle.truffle.api.interop.InteropLibrary;
import dev.elide.truffledata.DataLibrary;
import dev.elide.truffledata.DataNull;
import dev.elide.truffledata.ExactNumber;
import dev.elide.truffledata.Field;
import dev.elide.truffledata.Limits;
import dev.elide.truffledata.Missing;
import dev.elide.truffledata.Schema;
import dev.elide.truffledata.kdl.KdlDocument;
import dev.elide.truffledata.kdl.KdlPlan;
import dev.elide.truffledata.truffle.TruffleData;
import java.io.ByteArrayInputStream;
import java.math.BigDecimal;
import java.nio.charset.StandardCharsets;
import java.util.Arrays;
import java.util.List;
import org.graalvm.nativeimage.ImageInfo;

public final class Acceptance {
  private static byte[] bytes(String text) {
    return text.getBytes(StandardCharsets.UTF_8);
  }

  private static void check(boolean condition) {
    if (!condition) throw new AssertionError();
  }

  private static void rejects(Runnable test) {
    try {
      test.run();
    } catch (IllegalArgumentException expected) {
      return;
    }
    throw new AssertionError("Expected rejection");
  }

  public static void main(String[] args) throws Exception {
    check(ServiceSchema.BUILT_IN_IMAGE == ImageInfo.inImageRuntimeCode());
    var runtime = KdlPlan.compile(ServiceSchema.SCHEMA, ServiceSchema.NODE_PATH, 1);
    var wire =
        bytes(
            """
            service "outside" port=1
            cluster {
              /- service "disabled"
              service "api" port="old" port=0x1f90 note=#null
              (experimental)service (id)"worker" port=42
            }
            cluster { service #"db"# port=5 note="😀" }
            """);
    var document =
        KdlDocument.parse(
            new ByteArrayInputStream(wire) {
              @Override
              public void close() {
                throw new AssertionError("Parser closed a caller-owned stream");
              }
            });
    var oversized = new ByteArrayInputStream(new byte[KdlDocument.MAX_INPUT_BYTES + 2]);
    try {
      KdlDocument.parse(oversized);
      throw new AssertionError("Expected the stream size limit");
    } catch (IllegalArgumentException expected) {
      check(oversized.available() == 1);
    }
    Arrays.fill(wire, (byte) 0);
    var data = DataLibrary.factory().getUncached();
    var interop = InteropLibrary.getUncached();
    for (var plan : List.of(runtime, Services.PLAN)) {
      var batch = plan.read(document);
      check(batch.size() == 3 && batch.schema() == ServiceSchema.SCHEMA);
      check(interop.readMember(TruffleData.guest(batch.row(0)), "name").equals("api"));
      check(data.readLong(batch.row(0), 1) == 8080);
      check(data.isPresent(batch.row(0), 2) && data.read(batch.row(0), 2) == DataNull.INSTANCE);
      check(interop.readArrayElement(TruffleData.guest(batch.row(1)), 0).equals("worker"));
      check(!data.isPresent(batch.row(1), 2) && data.read(batch.row(1), 2) == Missing.INSTANCE);
      check(data.read(batch.row(2), 2).equals("😀"));
      check(plan.decode(bytes("")).size() == 0);
      check(plan.decode(bytes("service ignored")).size() == 0);
      for (var bad :
          List.of(
              "service",
              "service x",
              "service x port=65536",
              "service x port=42.0",
              "service #null port=42",
              "service x port=9223372036854775808")) {
        rejects(() -> plan.decode(bytes("cluster { " + bad + " }")));
      }
    }
    var limited =
        KdlPlan.compile(ServiceSchema.SCHEMA, ServiceSchema.NODE_PATH, 1, new Limits(2, 3, 6, 80));
    rejects(() -> limited.read(document));
    var decimal = new Field("decimal", Field.Kind.EXACT, false, false);
    var scalar =
        KdlPlan.compile(
            Schema.of(
                decimal,
                new Field("dbl", Field.Kind.FLOAT64, false, false),
                new Field("flag", Field.Kind.BOOLEAN, false, false)),
            List.of("sample"),
            1);
    var row = scalar.decode(bytes("sample 1234567890123456789.125 dbl=1.25 flag=#true")).row(0);
    check(
        ((ExactNumber) data.read(row, 0))
            .decimal()
            .equals(new BigDecimal("1234567890123456789.125")));
    check(data.readDouble(row, 1) == 1.25 && data.readBoolean(row, 2));
    rejects(() -> scalar.decode(bytes("sample 0 dbl=1e999 flag=#false")));
    rejects(() -> KdlDocument.parse(bytes("cluster {")));
    rejects(() -> KdlDocument.parse(bytes("ok\n}")));
    rejects(() -> KdlDocument.parse(bytes("a { ".repeat(65) + "b" + " }".repeat(65))));
    rejects(() -> KdlDocument.parse(new byte[KdlDocument.MAX_INPUT_BYTES + 1]));
    rejects(() -> KdlDocument.parse(new byte[] {'"', (byte) 0xc1, (byte) 0xa1, '"'}));
    rejects(() -> KdlPlan.compile(ServiceSchema.SCHEMA, List.of(), 0));
    rejects(() -> KdlPlan.compile(ServiceSchema.SCHEMA, List.of("x"), 4));
    rejects(() ->
        KdlPlan.compile(
            Schema.of(new Field("x", Field.Kind.RECORD, false, false)), List.of("x"), 0));
  }

  private Acceptance() {}
}
