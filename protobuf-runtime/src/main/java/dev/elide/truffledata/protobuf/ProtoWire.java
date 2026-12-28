package dev.elide.truffledata.protobuf;

import dev.elide.truffledata.*;

/**
 * Schemaless inspection. Never guesses strings/messages/packed values from length-delimited bytes.
 */
public final class ProtoWire {
  private ProtoWire() {}

  /** Ordered rows of (number, wireType, value); duplicate fields remain separate. */
  public static DataArray decode(byte[] bytes, Limits limits, int maxDepth, int maxWireBytes) {
    return ProtoCodec.inspect(bytes, limits, maxDepth, maxWireBytes);
  }
}
