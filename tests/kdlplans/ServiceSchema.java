package example.kdlplans;

import dev.elide.truffledata.Field;
import dev.elide.truffledata.Schema;
import java.util.List;
import org.graalvm.nativeimage.ImageInfo;

public final class ServiceSchema {
  // The generated Feature initializes this descriptor while building the image.
  static final boolean BUILT_IN_IMAGE = ImageInfo.inImageBuildtimeCode();
  public static final Schema SCHEMA =
      Schema.of(
          new Field("name", Field.Kind.STRING, false, false),
          Field.integer("port", 16, false, false, false),
          new Field("note", Field.Kind.STRING, true, true));
  public static final List<String> NODE_PATH = List.of("cluster", "service");
  public static final int ARGUMENT_COUNT = 1;

  private ServiceSchema() {}
}
