package dev.elide.truffledata;

/** Explicit data null; Java null never crosses interop. */
public final class DataNull {
  public static final DataNull INSTANCE = new DataNull();

  private DataNull() {}

  @Override
  public String toString() {
    return "null";
  }
}
