package dev.elide.truffledata.samples.grpc;

import dev.elide.truffledata.grpc.GrpcServices;
import dev.elide.truffledata.protobuf.ProtoRow;
import dev.elide.truffledata.protobuf.RpcHandlers;
import dev.elide.truffledata.protobuf.RpcPlan;
import dev.elide.truffledata.protobuf.RpcReply;
import dev.elide.truffledata.truffle.TruffleData;
import io.grpc.CallOptions;
import io.grpc.Channel;
import io.grpc.MethodDescriptor;
import io.grpc.ServerServiceDefinition;
import io.grpc.health.v1.HealthCheckRequest;
import io.grpc.health.v1.HealthCheckResponse;
import io.grpc.health.v1.HealthGrpc;
import io.grpc.stub.ClientCalls;
import io.grpc.stub.StreamObserver;
import java.util.List;
import java.util.concurrent.Executor;
import java.util.concurrent.LinkedBlockingQueue;
import java.util.concurrent.TimeUnit;
import org.graalvm.polyglot.Context;
import org.graalvm.polyglot.Value;
import org.jspecify.annotations.Nullable;

/** A separate demo service reuses Health payloads without changing the standard Health protocol. */
public final class StreamingRows {
  private static final String NAME = "demo.Streams";

  private StreamingRows() {}

  @SuppressWarnings("TruffleHostInterop") // Host registration.
  public static ServerServiceDefinition service(Context context, Executor executor) {
    return GrpcServices.bind(handlers(context, executor));
  }

  @SuppressWarnings("TruffleHostInterop") // Host creates one guest reducer per call.
  public static RpcHandlers handlers(Context context, Executor executor) {
    var check = HealthRows.plan().method("Check");
    var plan =
        new RpcPlan(
            NAME,
            List.of(
                new RpcPlan.Method("Collect", check.request(), check.response(), true, false),
                new RpcPlan.Method("Chat", check.request(), check.response(), true, true)));
    var create =
        context.eval(
            "js",
            """
            () => {
              let ok = true;
              return {accept: r => { ok = ok && r.service === 'demo'; },
                      finish: () => ({status: ok ? 1 : 2})};
            }
            """);
    var chat = context.eval("js", "r => ({status: r.service === 'demo' ? 1 : 2})");
    var handlers =
        RpcHandlers.builder(plan, executor)
            .clientStreaming(
                "Collect",
                call ->
                    new RpcHandlers.Collector() {
                      private final Value state = create.execute();

                      @Override
                      public void onMessage(ProtoRow request) {
                        state.invokeMember("accept", TruffleData.guest(request));
                      }

                      @Override
                      public ProtoRow finish() {
                        return RpcReply.snapshot(
                            call.method().response(), state.invokeMember("finish"));
                      }
                    })
            .bidirectional(
                "Chat",
                (call, wakeup) ->
                    new RpcHandlers.Duplex() {
                      private @Nullable ProtoRow pending;

                      @Override
                      public boolean acceptsInput() {
                        return pending == null;
                      }

                      @Override
                      public void onMessage(ProtoRow request) {
                        pending =
                            RpcReply.snapshot(
                                call.method().response(), chat.execute(TruffleData.guest(request)));
                      }

                      @Override
                      public void onHalfClose() {}

                      @Override
                      public @Nullable ProtoRow next() {
                        var result = pending;
                        pending = null;
                        return result;
                      }
                    })
            .build();
    return handlers;
  }

  private static final class Responses implements StreamObserver<HealthCheckResponse> {
    private final LinkedBlockingQueue<Object> events = new LinkedBlockingQueue<>();

    @Override
    public void onNext(HealthCheckResponse response) {
      events.add(response.getStatusValue());
    }

    @Override
    public void onCompleted() {
      events.add("end");
    }

    @Override
    public void onError(Throwable error) {
      events.add(error);
    }

    void expect(Object expected) {
      try {
        var actual = events.poll(10, TimeUnit.SECONDS);
        if (!expected.equals(actual))
          throw new AssertionError("Expected " + expected + ", received " + actual);
      } catch (InterruptedException e) {
        Thread.currentThread().interrupt();
        throw new AssertionError(e);
      }
    }
  }

  public static void exercise(Channel channel) {
    var check = HealthGrpc.getCheckMethod();
    var ok = HealthCheckRequest.newBuilder().setService("demo").build();
    var other = HealthCheckRequest.newBuilder().setService("other").build();
    var collect =
        check.toBuilder()
            .setFullMethodName(NAME + "/Collect")
            .setType(MethodDescriptor.MethodType.CLIENT_STREAMING)
            .build();
    var chat =
        check.toBuilder()
            .setFullMethodName(NAME + "/Chat")
            .setType(MethodDescriptor.MethodType.BIDI_STREAMING)
            .build();
    var options = CallOptions.DEFAULT.withDeadlineAfter(20, TimeUnit.SECONDS);
    var empty = new Responses();
    ClientCalls.asyncClientStreamingCall(channel.newCall(collect, options), empty).onCompleted();
    empty.expect(1);
    empty.expect("end");
    var summary = new Responses();
    var input = ClientCalls.asyncClientStreamingCall(channel.newCall(collect, options), summary);
    var output = new Responses();
    var duplex = ClientCalls.asyncBidiStreamingCall(channel.newCall(chat, options), output);
    input.onNext(other);
    duplex.onNext(ok);
    output.expect(1);
    input.onNext(ok);
    duplex.onNext(other);
    output.expect(2);
    input.onCompleted();
    summary.expect(2);
    summary.expect("end");
    duplex.onCompleted();
    output.expect("end");
  }
}
