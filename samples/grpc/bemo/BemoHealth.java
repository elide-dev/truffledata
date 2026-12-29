import dev.elide.bemo.transport.NativeIoHandler;
import dev.elide.bemo.transport.NativeServerSocketChannel;
import dev.elide.bemo.transport.TransportNative;
import dev.elide.bemo.transport.Workload;
import dev.elide.truffledata.grpc.GrpcFrames;
import dev.elide.truffledata.grpc.GrpcHttp2;
import dev.elide.truffledata.samples.grpc.HealthRows;
import dev.elide.truffledata.samples.grpc.StreamingRows;
import io.grpc.health.v1.HealthCheckRequest;
import io.grpc.health.v1.HealthCheckResponse.ServingStatus;
import io.grpc.health.v1.HealthGrpc;
import io.grpc.netty.NettyServerBuilder;
import io.grpc.netty.shaded.io.grpc.netty.GrpcSslContexts;
import io.grpc.netty.shaded.io.grpc.netty.NettyChannelBuilder;
import io.netty.channel.MultiThreadIoEventLoopGroup;
import java.net.InetSocketAddress;
import java.nio.file.Path;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;
import org.graalvm.polyglot.Context;
import org.graalvm.polyglot.HostAccess;

public final class BemoHealth {
  static void run(TransportNative transport, GrpcFrames frames, Path cert, Path key)
      throws Exception {
    var group =
        new MultiThreadIoEventLoopGroup(
            2, NativeIoHandler.newFactory(transport, 0, 128, 8 * 1024 * 1024));
    try (var context = Context.newBuilder("js").allowHostAccess(HostAccess.NONE).build();
        var executor = Executors.newSingleThreadExecutor()) {
      var server =
          NettyServerBuilder.forAddress(new InetSocketAddress("127.0.0.1", 0))
              .channelFactory(NativeServerSocketChannel::new)
              .bossEventLoopGroup(group)
              .workerEventLoopGroup(group)
              .maxInboundMessageSize(65536)
              .addService(HealthRows.service(context, executor))
              .addService(StreamingRows.service(context, executor))
              .build()
              .start();
      try {
        exercise(server.getPort(), null);
      } finally {
        server.shutdownNow().awaitTermination(10, TimeUnit.SECONDS);
      }
      var router =
          new GrpcHttp2(
              frames,
              16,
              HealthRows.handlers(context, executor),
              StreamingRows.handlers(context, executor));
      try (var listener = new BemoHttp2(transport, router);
          var clients = Executors.newSingleThreadExecutor()) {
        int port = listener.listen(cert, key);
        listener.serve(
            clients.submit(() -> {
              exercise(port, cert);
              return null;
            }));
      }
      System.out.println(
          transport.getClass().getSimpleName()
              + " all four RPC shapes passed on grpc-java and native Bemo HTTP/2");
    } finally {
      group.shutdownGracefully(0, 5, TimeUnit.SECONDS).sync();
      Workload.close(transport, Workload.DEFAULT);
    }
  }

  private static void exercise(int port, Path cert) throws Exception {
    var builder = NettyChannelBuilder.forAddress("127.0.0.1", port);
    if (cert == null) builder.usePlaintext();
    else
      builder.sslContext(
          GrpcSslContexts.configure(
                  io.grpc.netty.shaded.io.netty.handler.ssl.SslContextBuilder.forClient(),
                  io.grpc.netty.shaded.io.netty.handler.ssl.SslProvider.JDK)
              .trustManager(cert.toFile())
              .build());
    var channel = builder.build();
    try {
      var client = HealthGrpc.newBlockingStub(channel).withDeadlineAfter(10, TimeUnit.SECONDS);
      var request = HealthCheckRequest.newBuilder().setService("demo").build();
      if (client.check(request).getStatus() != ServingStatus.SERVING) throw new AssertionError();
      var updates = client.watch(request);
      if (updates.next().getStatus() != ServingStatus.NOT_SERVING
          || updates.next().getStatus() != ServingStatus.SERVING
          || updates.hasNext()) throw new AssertionError();
      // A missing route must finish with non-OK trailers and no DATA.
      var missing =
          HealthGrpc.getCheckMethod().toBuilder().setFullMethodName("demo.Unknown/Missing").build();
      try {
        io.grpc.stub.ClientCalls.blockingUnaryCall(
            channel,
            missing,
            io.grpc.CallOptions.DEFAULT.withDeadlineAfter(10, TimeUnit.SECONDS),
            request);
        throw new AssertionError("Missing method succeeded");
      } catch (io.grpc.StatusRuntimeException error) {
        if (error.getStatus().getCode() != io.grpc.Status.Code.UNIMPLEMENTED) throw error;
      }
      StreamingRows.exercise(channel);
    } finally {
      channel.shutdownNow().awaitTermination(10, TimeUnit.SECONDS);
    }
  }
}
