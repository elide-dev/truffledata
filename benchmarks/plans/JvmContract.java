package dev.elide.truffledata.bench.plans;

import dev.elide.truffledata.jvm.JvmSerialization.Budget;
import dev.elide.truffledata.jvm.JvmSerialization.Descriptor;
import dev.elide.truffledata.jvm.JvmSerialization.Field;
import dev.elide.truffledata.jvm.JvmSerialization.Kind;
import java.util.List;

/** Wire metadata for the Java object-stream benchmark, independent of the fixture classes. */
public final class JvmContract {
  public static final Budget BUDGET = Budget.DEFAULT;
  public static final List<Descriptor> DESCRIPTORS =
      List.of(
          new Descriptor(
              "[Lbench.SerializationBench$Row;",
              -6270911023246594708L,
              Kind.SERIALIZABLE,
              List.of(),
              null),
          new Descriptor(
              "bench.SerializationBench$Row",
              1L,
              Kind.SERIALIZABLE,
              List.of(
                  new Field("active", "Z"),
                  new Field("id", "I"),
                  new Field("name", "Ljava/lang/String;"),
                  new Field("next", "Lbench/SerializationBench$Row;")),
              null));
}
