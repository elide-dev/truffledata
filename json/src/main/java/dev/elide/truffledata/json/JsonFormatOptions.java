package dev.elide.truffledata.json;

import java.util.Objects;

/**
 * Host and editor JSON decoding/formatting options: unpaired surrogate handling, duplicate object
 * key policy, maximum container nesting depth, and deterministic compact ({@code indent == 0}) or
 * indented ({@code indent > 0} spaces per level) output.
 */
public record JsonFormatOptions(
    SurrogatePolicy surrogatePolicy,
    DuplicateKeyPolicy duplicateKeyPolicy,
    int maxDepth,
    int indent) {
  /** Strict RFC 8259 / I-JSON defaults: reject unpaired surrogates and duplicate keys, compact. */
  public static final JsonFormatOptions STRICT =
      new JsonFormatOptions(SurrogatePolicy.REJECT, DuplicateKeyPolicy.REJECT, 64, 0);

  /**
   * LSP/DAP editor protocol preset: preserves unpaired UTF-16 surrogate code units via {@code
   * \\uXXXX} escapes, rejects duplicate object keys, caps nesting at 64, and emits compact UTF-8.
   */
  public static final JsonFormatOptions EDITOR =
      new JsonFormatOptions(
          SurrogatePolicy.PRESERVE_UNPAIRED_CODE_UNITS, DuplicateKeyPolicy.REJECT, 64, 0);

  public JsonFormatOptions {
    Objects.requireNonNull(surrogatePolicy);
    Objects.requireNonNull(duplicateKeyPolicy);
    if (maxDepth < 1 || maxDepth > 1024)
      throw new IllegalArgumentException("maxDepth must be within 1..1024");
    if (indent < 0 || indent > 16)
      throw new IllegalArgumentException("indent must be within 0..16");
  }

  /** Returns a copy with the specified {@link SurrogatePolicy}. */
  public JsonFormatOptions withSurrogatePolicy(SurrogatePolicy policy) {
    return new JsonFormatOptions(policy, duplicateKeyPolicy, maxDepth, indent);
  }

  /** Returns a copy with the specified {@link DuplicateKeyPolicy}. */
  public JsonFormatOptions withDuplicateKeyPolicy(DuplicateKeyPolicy policy) {
    return new JsonFormatOptions(surrogatePolicy, policy, maxDepth, indent);
  }

  /** Returns a copy with the specified maximum container nesting depth ({@code 1..1024}). */
  public JsonFormatOptions withMaxDepth(int depth) {
    return new JsonFormatOptions(surrogatePolicy, duplicateKeyPolicy, depth, indent);
  }

  /** Returns a copy with {@code spaces} indentation spaces per nesting level ({@code 0} = compact). */
  public JsonFormatOptions withIndent(int spaces) {
    return new JsonFormatOptions(surrogatePolicy, duplicateKeyPolicy, maxDepth, spaces);
  }
}
