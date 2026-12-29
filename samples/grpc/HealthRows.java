package dev.elide.truffledata.samples.grpc;

import com.google.protobuf.DescriptorProtos.FileDescriptorSet;
import dev.elide.truffledata.Limits;
import dev.elide.truffledata.grpc.GrpcServices;
import dev.elide.truffledata.protobuf.ProtoDescriptors;
import dev.elide.truffledata.protobuf.ProtoRow;
import dev.elide.truffledata.protobuf.RpcHandlers;
import dev.elide.truffledata.protobuf.RpcReply;
import dev.elide.truffledata.truffle.TruffleData;
import io.grpc.ManagedChannel;
import io.grpc.Server;
import io.grpc.ServerServiceDefinition;
import io.grpc.Status;
import io.grpc.health.v1.HealthCheckRequest;
import io.grpc.health.v1.HealthGrpc;
import io.grpc.netty.shaded.io.grpc.netty.NettyChannelBuilder;
import io.grpc.netty.shaded.io.grpc.netty.NettyServerBuilder;
import java.net.InetAddress;
import java.net.InetSocketAddress;
import java.util.concurrent.Executor;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;
import org.graalvm.polyglot.Context;
import org.graalvm.polyglot.HostAccess;
import org.jspecify.annotations.Nullable;

/** Two Health RPCs with a generated client and owned rows on the server. */
public final class HealthRows {
  static final int MAX_BYTES = 64 * 1024;

  static dev.elide.truffledata.protobuf.RpcPlan plan() {
    var descriptors =
        FileDescriptorSet.newBuilder()
            .addFile(HealthCheckRequest.getDescriptor().getFile().toProto())
            .build();
    return ProtoDescriptors.compileService(
        null, descriptors.toByteArray(), HealthGrpc.SERVICE_NAME, Limits.DEFAULT, 16, MAX_BYTES);
  }

  @SuppressWarnings("TruffleHostInterop") // Host entry point that owns the guest callbacks.
  public static ServerServiceDefinition service(Context context, Executor executor) {
    return GrpcServices.bind(handlers(context, executor), HealthGrpc.getServiceDescriptor());
  }

  @SuppressWarnings("TruffleHostInterop") // Host owns the guest callbacks.
  public static RpcHandlers handlers(Context context, Executor executor) {
    var plan = plan();
    var check = context.eval("js", "request => ({status: request.service === 'demo' ? 1 : 2})");
    var watch =
        context.eval(
            "js",
            "function* updates(r) { if (r.service === 'demo') { yield {status:2}; yield {status:1};"
                + " } else yield {status:3}; } updates");
    return RpcHandlers.builder(plan, executor)
        .unary(
            "Check",
            (call, request) -> {
              if (!"demo".equals(request.get(0))) throw Status.NOT_FOUND.asRuntimeException();
              return RpcReply.snapshot(
                  call.method().response(), check.execute(TruffleData.guest(request)));
            })
        .serverStreaming(
            "Watch",
            (call, request) ->
                new RpcHandlers.Replies() {
                  private final org.graalvm.polyglot.Value iterator =
                      watch.execute(TruffleData.guest(request));

                  @Override
                  public @Nullable ProtoRow next() {
                    var step = iterator.invokeMember("next");
                    return step.getMember("done").asBoolean()
                        ? null
                        : RpcReply.snapshot(call.method().response(), step.getMember("value"));
                  }

                  @Override
                  public void close() {
                    iterator.invokeMember("return");
                  }
                })
        .build();
  }

  @SuppressWarnings("TruffleHostInterop") // Host application creates the polyglot context.
  static void loopback(java.util.function.Consumer<ManagedChannel> client) throws Exception {
    var host = InetAddress.getLoopbackAddress();
    try (var context = Context.newBuilder("js").allowHostAccess(HostAccess.NONE).build();
        var executor = Executors.newSingleThreadExecutor()) {
      Server server =
          NettyServerBuilder.forAddress(new InetSocketAddress(host, 0))
              .maxInboundMessageSize(MAX_BYTES)
              .addService(service(context, executor))
              .addService(StreamingRows.service(context, executor))
              .build()
              .start();
      try {
        ManagedChannel channel =
            NettyChannelBuilder.forAddress(new InetSocketAddress(host, server.getPort()))
                .usePlaintext()
                .build();
        try {
          client.accept(channel);
        } finally {
          channel.shutdownNow().awaitTermination(5, TimeUnit.SECONDS);
        }
      } finally {
        server.shutdownNow().awaitTermination(5, TimeUnit.SECONDS);
      }
    }
  }

  public static void main(String[] args) throws Exception {
    loopback(channel -> {
      var client = HealthGrpc.newBlockingStub(channel).withDeadlineAfter(10, TimeUnit.SECONDS);
      var request = HealthCheckRequest.newBuilder().setService("demo").build();
      System.out.println("Check " + client.check(request).getStatus());
      client
          .watch(request)
          .forEachRemaining(update -> System.out.println("Watch " + update.getStatus()));
    });
  }
}
