package dev.elide.truffledata.bench.plans;

import dev.elide.truffledata.Field;
import dev.elide.truffledata.Schema;
import dev.elide.truffledata.csv.CsvFormat;

public final class CsvContract {
  public static final Schema SCHEMA = Schema.of(Field.requiredLong("id"));
  public static final CsvFormat FORMAT = CsvFormat.builder().setHeader(false).build();
}
