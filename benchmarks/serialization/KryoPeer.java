package bench;

import bench.SerializationBench.Row;
import com.esotericsoftware.kryo.Kryo;
import com.esotericsoftware.kryo.io.Input;
import com.esotericsoftware.kryo.io.Output;
import com.esotericsoftware.kryo.serializers.DefaultArraySerializers.ByteArraySerializer;
import com.esotericsoftware.kryo.serializers.DefaultArraySerializers.ObjectArraySerializer;

/** Registered Kryo with references and thread-confined buffers for the trusted local fixtures. */
final class KryoPeer {
  private final Kryo kryo = new Kryo();
  private final Input input = new Input();
  private final Output output = new Output(8192, -1);

  KryoPeer() {
    kryo.setRegistrationRequired(true);
    kryo.setReferences(true);
    // String is built in. Name the stock array serializers and constructor explicitly so
    // Native Image can use them without reflective lookup or generated constructor access.
    kryo.register(byte[].class, new ByteArraySerializer());
    kryo.register(Row.class).setInstantiator(Row::new);
    kryo.register(Row[].class, new ObjectArraySerializer(kryo, Row[].class));
  }

  byte[] write(Object value) {
    output.reset();
    kryo.writeClassAndObject(output, value);
    return output.toBytes();
  }

  Object read(byte[] wire) {
    input.setBuffer(wire);
    return kryo.readClassAndObject(input);
  }
}
