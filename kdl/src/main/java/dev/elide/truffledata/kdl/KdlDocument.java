package dev.elide.truffledata.kdl;

import com.oracle.truffle.api.CompilerDirectives.TruffleBoundary;
import dev.elide.truffledata.kdl.internal.kdl4j.KdlNode;
import dev.elide.truffledata.kdl.internal.kdl4j.parse.KdlParseException;
import dev.elide.truffledata.kdl.internal.kdl4j.parse.KdlParser;
import java.io.ByteArrayInputStream;
import java.io.IOException;
import java.io.InputStream;
import java.util.List;

/** Parsed KDL 2 document. Multiple plans can read it without reparsing the input. */
public final class KdlDocument {
  /** The parser materializes the document before projection. */
  public static final int MAX_INPUT_BYTES = 1024 * 1024;

  final List<KdlNode> nodes;

  private KdlDocument(List<KdlNode> nodes) {
    this.nodes = nodes;
  }

  /** Read a complete document from a caller-owned stream, propagating I/O failures. */
  @TruffleBoundary
  public static KdlDocument parse(InputStream input) throws IOException {
    return parse(input.readNBytes(MAX_INPUT_BYTES + 1));
  }

  /** Parses a complete UTF-8 document, allowing at most 64 nested child blocks. */
  @TruffleBoundary
  public static KdlDocument parse(byte[] utf8) {
    if (utf8.length > MAX_INPUT_BYTES) throw new IllegalArgumentException("KDL input limit");
    try {
      return new KdlDocument(KdlParser.v2().parse(new ByteArrayInputStream(utf8)).nodes());
    } catch (IOException | KdlParseException failure) {
      throw new IllegalArgumentException("Invalid KDL document: " + failure.getMessage(), failure);
    }
  }
}
