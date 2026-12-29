public final class Jvm {
  public static void main(String[] args) throws Exception {
    try (var arena = java.lang.foreign.Arena.ofShared()) {
      BemoHealth.run(
          new dev.elide.bemo.transport.FfmTransportNative(),
          dev.elide.truffledata.grpc.GrpcFrames.load(java.nio.file.Path.of(args[0]), arena),
          java.nio.file.Path.of(args[args.length - 2]),
          java.nio.file.Path.of(args[args.length - 1]));
    }
  }
}
