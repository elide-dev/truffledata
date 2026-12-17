package dev.elide.truffledata.samples.grpc;

import dev.elide.truffledata.ContractViolation;
import dev.elide.truffledata.Limits;
import dev.elide.truffledata.protobuf.ProtoCompiler;
import dev.elide.truffledata.protobuf.ProtoPlan;
import dev.elide.truffledata.protobuf.ProtoRow;
import io.grpc.ManagedChannel;
import io.grpc.MethodDescriptor;
import io.grpc.MethodDescriptor.Marshaller;
import io.grpc.Server;
import io.grpc.ServerServiceDefinition;
import io.grpc.ServiceDescriptor;
import io.grpc.Status;
import io.grpc.health.v1.HealthCheckRequest;
import io.grpc.health.v1.HealthCheckResponse;
import io.grpc.health.v1.HealthCheckResponse.ServingStatus;
import io.grpc.health.v1.HealthGrpc;
import io.grpc.netty.shaded.io.grpc.netty.NettyChannelBuilder;
import io.grpc.netty.shaded.io.grpc.netty.NettyServerBuilder;
import io.grpc.stub.ServerCalls;
import io.grpc.stub.StreamObserver;
import java.io.ByteArrayInputStream;
import java.io.IOException;
import java.io.InputStream;
import java.net.InetAddress;
import java.net.InetSocketAddress;
import java.util.concurrent.TimeUnit;

/** Two Health RPCs with a generated client and owned rows on the server. */
public final class HealthRows {
  static final int MAX_BYTES = 64 * 1024;
  private final ProtoPlan requests =
      ProtoCompiler.compile(
          null, HealthCheckRequest.getDescriptor(), Limits.DEFAULT, 16, MAX_BYTES);
  private final ProtoPlan responses =
      ProtoCompiler.compile(
          null, HealthCheckResponse.getDescriptor(), Limits.DEFAULT, 16, MAX_BYTES);
  private final int service = requests.ordinal(HealthCheckRequest.SERVICE_FIELD_NUMBER);
  private final int status = responses.ordinal(HealthCheckResponse.STATUS_FIELD_NUMBER);

  static final Marshaller<byte[]> PAYLOAD =
      new Marshaller<>() {
        @Override
        public InputStream stream(byte[] bytes) {
          return new ByteArrayInputStream(bytes);
        }

        @Override
        public byte[] parse(InputStream input) {
          try {
            return input.readNBytes(MAX_BYTES + 1);
          } catch (IOException e) {
            throw Status.INTERNAL.withCause(e).asRuntimeException();
          }
        }
      };

  private MethodDescriptor<byte[], ProtoRow> bind(
      MethodDescriptor<HealthCheckRequest, HealthCheckResponse> rpc) {
    Marshaller<ProtoRow> rows =
        new Marshaller<>() {
          @Override
          public InputStream stream(ProtoRow row) {
            return PAYLOAD.stream(responses.encode(row));
          }

          @Override
          public ProtoRow parse(InputStream input) {
            return responses.decode(PAYLOAD.parse(input));
          }
        };
    return rpc.toBuilder(PAYLOAD, rows).build();
  }

  private ServerCalls.UnaryMethod<byte[], ProtoRow> decode(
      ServerCalls.UnaryMethod<ProtoRow, ProtoRow> handler) {
    // Exceptions escaping a server marshaller become UNKNOWN. Reject bad payloads here.
    return (bytes, out) -> {
      if (bytes.length > MAX_BYTES) {
        out.onError(Status.RESOURCE_EXHAUSTED.asRuntimeException());
        return;
      }
      ProtoRow request;
      try {
        request = requests.decode(bytes);
      } catch (ContractViolation e) {
        out.onError(
            Status.INVALID_ARGUMENT
                .withDescription("Invalid HealthCheckRequest")
                .asRuntimeException());
        return;
      }
      handler.invoke(request, out);
    };
  }

  private ProtoRow update(ServingStatus value) {
    return responses.newBuilder().set(status, value.getNumber()).build();
  }

  private void check(ProtoRow request, StreamObserver<ProtoRow> out) {
    if (!"demo".equals(request.get(service))) {
      out.onError(Status.NOT_FOUND.asRuntimeException());
      return;
    }
    out.onNext(update(ServingStatus.SERVING));
    out.onCompleted();
  }

  private void watch(ProtoRow request, StreamObserver<ProtoRow> out) {
    if (!"demo".equals(request.get(service))) {
      out.onNext(update(ServingStatus.SERVICE_UNKNOWN));
    } else {
      out.onNext(update(ServingStatus.NOT_SERVING));
      out.onNext(update(ServingStatus.SERVING));
    }
    out.onCompleted();
  }

  private ServerServiceDefinition definition() {
    var check = bind(HealthGrpc.getCheckMethod());
    var watch = bind(HealthGrpc.getWatchMethod());
    var descriptor =
        ServiceDescriptor.newBuilder(HealthGrpc.SERVICE_NAME)
            .addMethod(check)
            .addMethod(watch)
            .build();
    return ServerServiceDefinition.builder(descriptor)
        .addMethod(check, ServerCalls.asyncUnaryCall(decode(this::check)))
        .addMethod(watch, ServerCalls.asyncServerStreamingCall(decode(this::watch)::invoke))
        .build();
  }

  static void loopback(java.util.function.Consumer<ManagedChannel> client) throws Exception {
    var host = InetAddress.getLoopbackAddress();
    Server server =
        NettyServerBuilder.forAddress(new InetSocketAddress(host, 0))
            .maxInboundMessageSize(MAX_BYTES)
            .addService(new HealthRows().definition())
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
