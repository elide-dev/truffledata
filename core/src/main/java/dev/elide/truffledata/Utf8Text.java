package dev.elide.truffledata;

/**
 * Scoped or owned UTF-8 text view for direct guest string conversion without an intermediate {@link
 * String}.
 */
public interface Utf8Text {
  /** UTF-8 byte length. */
  int length();

  /** Copies all {@link #length()} UTF-8 bytes into {@code target[offset..offset + length]}. */
  void copyTo(byte[] target, int offset);
}
