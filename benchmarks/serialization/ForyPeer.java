package bench;

import org.apache.fory.Fory;
import org.apache.fory.builder.Generated;
import org.apache.fory.logging.LoggerFactory;
import org.apache.fory.platform.GraalvmSupport;
import org.apache.fory.serializer.ObjectSerializer;

/** Registered Java-mode codec, reused by one benchmark thread on locally generated data only. */
final class ForyPeer {
  // Native Image initializes this class at build time to register the fixture types with Fory.
  private static final Fory FORY;

  static {
    LoggerFactory.disableLogging();
    FORY =
        Fory.builder()
            .withXlang(false)
            .withCompatible(false)
            .withRefTracking(true)
            .ignoreStringRef(false)
            .requireClassRegistration(true)
            .withCodegen(true)
            .build();
    FORY.register(SerializationBench.Row.class);
    FORY.register(SerializationBench.Row[].class);
    FORY.ensureSerializersCompiled();
  }

  ForyPeer() {
    // Fory 1.7.8 disables code generation under Native Image, even during image build.
    var serializer = FORY.getSerializer(SerializationBench.Row.class);
    if (!(GraalvmSupport.isGraalRuntime()
        ? serializer instanceof ObjectSerializer
        : serializer instanceof Generated)) {
      throw new AssertionError("Unexpected Fory Row serializer " + serializer.getClass());
    }
  }

  byte[] write(Object value) {
    return FORY.serialize(value);
  }

  Object read(byte[] wire) {
    return FORY.deserialize(wire);
  }
}
