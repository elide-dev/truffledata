package dev.elide.truffledata.jackson;

import java.lang.reflect.RecordComponent;
import java.util.HashSet;
import java.util.Set;
import org.graalvm.nativeimage.Platform;
import org.graalvm.nativeimage.Platforms;
import org.graalvm.nativeimage.hosted.Feature;
import org.graalvm.nativeimage.hosted.RuntimeReflection;
import org.jspecify.annotations.NullMarked;

/** Register selected Jackson records and directly nested records during image analysis. */
@NullMarked
@Platforms(Platform.HOSTED_ONLY.class)
public final class JacksonRecordsFeature implements Feature {
  @Override
  public void beforeAnalysis(BeforeAnalysisAccess access) {
    Set<Class<?>> seen = new HashSet<>();
    for (String name : System.getProperty("truffledata.jackson.records", "").split(",")) {
      Class<?> type = access.findClassByName(name.strip());
      if (type == null || !type.isRecord())
        throw new IllegalArgumentException(
            "Expected a record in -Dtruffledata.jackson.records: " + name);
      register(type, seen);
    }
  }

  private static void register(Class<?> type, Set<Class<?>> seen) {
    if (!seen.add(type)) return;
    RuntimeReflection.register(type);
    RecordComponent[] components = type.getRecordComponents();
    Class<?>[] signature = new Class<?>[components.length];
    for (int i = 0; i < components.length; i++) {
      RecordComponent component = components[i];
      RuntimeReflection.register(component.getAccessor());
      Class<?> field = component.getType();
      signature[i] = field;
      while (field.isArray()) field = field.getComponentType();
      if (field.isRecord()) register(field, seen);
    }
    try {
      RuntimeReflection.register(type.getDeclaredConstructor(signature));
    } catch (NoSuchMethodException missing) {
      throw new IllegalStateException("Missing canonical constructor", missing);
    }
  }
}
