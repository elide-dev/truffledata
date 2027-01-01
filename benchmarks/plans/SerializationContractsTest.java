package dev.elide.truffledata.bench.plans;

import dev.elide.truffledata.jvm.JvmSerialization;
import dev.elide.truffledata.v8.V8;
import java.util.Arrays;
import java.util.LinkedHashMap;
import java.util.Map;

/** Generated plans work without the benchmark Row class or either host runtime on the classpath. */
public final class SerializationContractsTest {
  public static void main(String[] args) {
    var java = JvmRecord.PLAN;
    var type = JvmContract.DESCRIPTORS.getLast();
    var row = new JvmSerialization.Instance(type);
    var fields = row.fields().get(type.name());
    fields.put("active", true);
    fields.put("id", 42);
    fields.put("name", "Ada");
    fields.put("next", row);
    var stream = java.encode(row);
    var value = (JvmSerialization.Instance) java.decode(stream);
    if (java.budget() != JvmContract.BUDGET
        || !Arrays.equals(stream, JvmSerialization.encode(row))
        || !Arrays.equals(stream, java.encode(value))
        || value.fields().get(type.name()).get("next") != value)
      throw new AssertionError("JVM plan lost its budget, wire layout or cycle");

    var js = V8Record.PLAN;
    var object = new LinkedHashMap<String, Object>();
    object.put("id", 42L);
    object.put("name", "Ada");
    object.put("active", true);
    object.put("self", object);
    var bytes = js.encode(object);
    var copy = (Map<?, ?>) js.decode(bytes);
    if (js.budget() != V8Contract.BUDGET
        || !Arrays.equals(bytes, V8.encode(object))
        || !Arrays.equals(bytes, js.encode(copy))
        || copy.get("self") != copy)
      throw new AssertionError("V8 plan lost its budget, wire layout or cycle");
  }
}
