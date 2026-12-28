package dev.elide.truffledata.yaml;

import dev.elide.truffledata.tape.TapeFormat;
import dev.elide.truffledata.tape.TapeLexical;
import dev.elide.truffledata.tape.TapeOwner;
import dev.elide.truffledata.tape.TapeReader;

/** Owned YAML document. Every derived view is invalidated when the message closes. */
public abstract class YamlMessage extends TapeOwner implements AutoCloseable {
  interface Storage extends TapeLexical, Runnable {}

  private final YamlMetadata metadata;

  YamlMessage(TapeReader tape, YamlMetadata metadata) {
    super(tape, Thread.currentThread());
    this.metadata = metadata;
  }

  YamlMessage(YamlMetadata metadata) {
    super(Thread.currentThread());
    this.metadata = metadata;
  }

  protected abstract void release();

  private static class Managed extends YamlMessage {
    private final Storage storage;

    Managed(TapeReader tape, Storage storage, YamlMetadata metadata) {
      super(tape, metadata);
      this.storage = storage;
    }

    @Override protected long lexical(long node) { return storage.span(node); }
    @Override protected byte lexicalByte(long offset) { return storage.inputByte(offset); }
    @Override protected void release() { storage.run(); }
  }

  @Override
  protected final boolean confined() {
    return true;
  }

  // A class-constant absence of references keeps fresh child views scalar-replaceable.
  // Tags, anchors, styles and YAML numeric spelling still live in the full format metadata.
  @Override
  protected boolean aliases() {
    return true;
  }

  private static final class Plain extends Managed {
    Plain(TapeReader tape, Storage storage, YamlMetadata metadata) {
      super(tape, storage, metadata);
    }

    @Override
    protected boolean aliases() {
      return false;
    }
  }

  static YamlMessage create(TapeReader tape, Storage storage, YamlMetadata metadata) {
    return hasAliases(metadata) ? new Managed(tape, storage, metadata) : new Plain(tape, storage, metadata);
  }

  static boolean hasAliases(YamlMetadata metadata) {
    for (int word : metadata.words)
      if ((word & 16) != 0) return true;
    return false;
  }

  @Override
  public TapeFormat format() {
    return metadata.format;
  }

  public YamlDirectives directives() {
    check();
    return metadata.directives;
  }

  public YamlMetadata metadata() {
    check();
    return metadata;
  }

  @Override
  public void close() {
    if (markClosed()) release();
  }
}
