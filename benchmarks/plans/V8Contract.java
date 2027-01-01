package dev.elide.truffledata.bench.plans;

import dev.elide.truffledata.v8.V8;
import java.util.List;

/** Property names shared by the ordinary and cyclic V8 benchmark objects. */
public final class V8Contract {
  public static final V8.Budget BUDGET = V8.Budget.DEFAULT;
  public static final List<String> KEYS = List.of("id", "name", "active", "self");
}
