package dev.elide.truffledata.json;

import org.graalvm.nativeimage.ImageSingletons;
import org.graalvm.nativeimage.Platform;
import org.graalvm.nativeimage.Platforms;
import org.graalvm.nativeimage.hosted.Feature;

/** Select the statically linked Myna JSON parser for adapter byte inputs at image build time. */
@Platforms(Platform.HOSTED_ONLY.class)
public final class JsonInputFeature implements Feature {
  @Override
  public void afterRegistration(AfterRegistrationAccess access) {
    ImageSingletons.add(JsonInput.StaticBackend.class, new JsonInput.StaticBackend());
  }
}
