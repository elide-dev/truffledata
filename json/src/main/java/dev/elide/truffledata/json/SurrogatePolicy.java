package dev.elide.truffledata.json;

/**
 * Policy governing unpaired UTF-16 surrogate code units ({@code U+D800..U+DFFF}) in JSON string
 * escapes and host Java strings.
 */
public enum SurrogatePolicy {
  /**
   * Strict RFC 8259 / I-JSON behavior (default): rejects unpaired UTF-16 surrogates in {@code
   * \\uXXXX} escapes when decoding and rejects Java strings containing unpaired surrogates when
   * encoding.
   */
  REJECT,

  /**
   * Preserves unpaired UTF-16 surrogate code units losslessly across {@code \\uXXXX} escapes when
   * decoding and escapes unpaired surrogates as {@code \\uXXXX} when encoding (required for
   * unfinished LSP/DAP editor buffers).
   */
  PRESERVE_UNPAIRED_CODE_UNITS
}
