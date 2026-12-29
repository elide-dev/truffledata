package dev.elide.truffledata.json;

import dev.elide.truffledata.Schema;
import dev.elide.truffledata.tape.TypedLayout;
import java.util.Map;
import org.graalvm.nativeimage.ImageInfo;
import org.jspecify.annotations.Nullable;

/**
 * Shareable typed JSON layout. Bind once per worker, then reuse the native plan across documents.
 */
public final class JsonStaticPlan {
  final Schema root;
  final Map<String, Schema> records;
  final TypedLayout layout;
  final @Nullable JsonArenaTemplate template;

  public JsonStaticPlan(Schema root, Map<String, Schema> records) {
    this.root = root;
    this.records = Map.copyOf(records);
    this.layout = new TypedLayout(root, this.records, JsonMessage.FORMAT);
    this.template = ImageInfo.inImageBuildtimeCode() ? JsonArenaTemplate.prepare(layout) : null;
  }

  /** Opens a thread-confined native plan on the static Native Image backend. */
  public JsonPlan bind() {
    return JsonPlan.bind(layout, template);
  }

  /** Opens a thread-confined plan on the supplied decoder, including the JVM FFM backend. */
  public JsonPlan bind(JsonDecoder decoder) {
    return decoder.bind(this);
  }
}
