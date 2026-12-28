package dev.elide.truffledata;

/** Internal absence marker. Named/ordinal interop reads of absent fields throw. */
public final class Missing {
  public static final Missing INSTANCE = new Missing();

  private Missing() {}

  @Override
  public String toString() {
    return "<missing>";
  }
}
