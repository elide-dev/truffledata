package dev.elide.truffledata;

import java.util.Objects;
import org.jspecify.annotations.Nullable;

/** A source contradicted a result contract. Values are deliberately omitted from diagnostics. */
public final class ContractViolation extends IllegalArgumentException {
  private final transient @Nullable Schema schema;
  private final int field;
  private final @Nullable String expectedKind;

  public ContractViolation(String message) {
    super(message);
    this.schema = null;
    this.field = -1;
    this.expectedKind = null;
  }

  public ContractViolation(Schema schema, int field, String expectedKind) {
    super((String) null);
    this.schema = Objects.requireNonNull(schema);
    this.field = field;
    this.expectedKind = Objects.requireNonNull(expectedKind);
  }

  @Override
  public @Nullable String getMessage() {
    if (schema != null && expectedKind != null) {
      return "Field '"
          + schema.field(field).name()
          + "': expected a present, non-null "
          + expectedKind;
    }
    return super.getMessage();
  }
}
