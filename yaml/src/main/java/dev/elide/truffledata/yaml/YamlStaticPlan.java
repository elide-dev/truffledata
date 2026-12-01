package dev.elide.truffledata.yaml;

import dev.elide.truffledata.Schema;
import dev.elide.truffledata.tape.TypedLayout;
import java.util.Map;

/** Immutable typed layout shared by sessions. Each binding uses the session's options and backend. */
public final class YamlStaticPlan {
  private final TypedLayout layout;

  public YamlStaticPlan(Schema root, Map<String, Schema> records) {
    layout = new TypedLayout(root, records, YamlPlan.FORMAT);
  }

  public YamlPlan bind(YamlSession session) {
    return session.bind(layout);
  }
}
