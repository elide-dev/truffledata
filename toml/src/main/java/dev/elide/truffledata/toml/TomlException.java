package dev.elide.truffledata.toml;

/** A TOML input error. Offsets count UTF-8 bytes, lines and columns start at one. */
public final class TomlException extends IllegalArgumentException {
  private final int offset;
  private final int line;
  private final int column;

  TomlException(String message, int offset, int line, int column) {
    super("TOML at " + line + ":" + column + ": " + message);
    this.offset = offset;
    this.line = line;
    this.column = column;
  }

  public int offset() {
    return offset;
  }

  public int line() {
    return line;
  }

  /** One-based UTF-8 byte column. */
  public int column() {
    return column;
  }
}
