package dev.elide.truffledata.truffle;

import com.oracle.truffle.api.CompilerDirectives.TruffleBoundary;
import com.oracle.truffle.api.TruffleLanguage;
import dev.elide.truffledata.Limits;
import dev.elide.truffledata.StaticLayout;
import dev.elide.truffledata.protobuf.ProtoDescriptors;
import dev.elide.truffledata.protobuf.ProtoPlan;
import dev.elide.truffledata.protobuf.RpcPlan;
import java.util.List;
import org.jspecify.annotations.Nullable;

/** Truffle {@link StaticLayout} bindings for {@code truffledata-protobuf-runtime} models. */
public final class TruffleProto {
  private TruffleProto() {}

  /** Storage factory backed by {@link StaticLayout} when {@code language} is non-null, else null. */
  public static ProtoPlan.@Nullable StorageFactory storage(@Nullable TruffleLanguage<?> language) {
    if (language == null) return null;
    return (schema, limits) -> new StaticLayout(language, schema, limits);
  }

  @TruffleBoundary
  public static ProtoPlan.Model model(
      @Nullable TruffleLanguage<?> language,
      List<ProtoPlan.Type> definitions,
      Limits limits,
      int maxDepth,
      int maxWireBytes) {
    return new ProtoPlan.Model(storage(language), definitions, limits, maxDepth, maxWireBytes);
  }

  @TruffleBoundary
  public static ProtoPlan.Model model(
      @Nullable TruffleLanguage<?> language,
      List<ProtoPlan.Type> definitions,
      Limits limits,
      int maxDepth,
      int maxWireBytes,
      ProtoPlan.@Nullable SlabDecoderFactory slabDecoders,
      ProtoPlan.@Nullable SlabRowsFactory slabRows) {
    return new ProtoPlan.Model(
        storage(language), definitions, limits, maxDepth, maxWireBytes, slabDecoders, slabRows);
  }

  @TruffleBoundary
  public static ProtoPlan compile(
      @Nullable TruffleLanguage<?> language,
      byte[] descriptors,
      String messageName,
      Limits limits,
      int maxDepth,
      int maxWireBytes) {
    return ProtoDescriptors.compile(
        storage(language), descriptors, messageName, limits, maxDepth, maxWireBytes);
  }

  @TruffleBoundary
  public static RpcPlan compileService(
      @Nullable TruffleLanguage<?> language,
      byte[] descriptors,
      String service,
      Limits limits,
      int maxDepth,
      int maxWireBytes) {
    return ProtoDescriptors.compileService(
        storage(language), descriptors, service, Limits.DEFAULT.equals(limits) ? limits : limits, maxDepth, maxWireBytes);
  }
}
