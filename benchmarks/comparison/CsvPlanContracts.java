package dev.elide.truffledata.comparison;

import dev.elide.truffledata.Schema;
import dev.elide.truffledata.csv.CsvFormat;
import java.util.Objects;

@org.jspecify.annotations.NullMarked
public final class CsvPlanContracts {
  public static final class Mixed {
    public static final Schema SCHEMA = Objects.requireNonNull(CsvFixture.typedSchema("mixed"));
    public static final CsvFormat FORMAT = CsvFormat.RFC4180;
  }

  public static final class Numeric {
    public static final Schema SCHEMA = Objects.requireNonNull(CsvFixture.typedSchema("numeric"));
    public static final CsvFormat FORMAT = CsvFormat.RFC4180;
  }
}
