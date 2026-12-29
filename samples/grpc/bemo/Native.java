public final class Native {
  public static void main(String[] args) throws Exception {
    BemoHealth.run(
        new dev.elide.bemo.transport.svm.CapiTransportNative(),
        dev.elide.truffledata.grpc.GrpcFrames.linked(),
        java.nio.file.Path.of(args[args.length - 2]),
        java.nio.file.Path.of(args[args.length - 1]));
  }
}
