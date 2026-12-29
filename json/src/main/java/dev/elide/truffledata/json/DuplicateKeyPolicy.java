package dev.elide.truffledata.json;

/** Policy governing duplicate member names inside a single JSON object. */
public enum DuplicateKeyPolicy {
  /** Accepts duplicate object keys, retaining the last occurrence in member maps. */
  ALLOW_LAST,

  /** Rejects any JSON object containing two members with the same decoded key name (I-JSON). */
  REJECT
}
