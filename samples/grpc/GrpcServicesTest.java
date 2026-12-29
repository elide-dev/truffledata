package dev.elide.truffledata.samples.grpc;

import static org.junit.jupiter.api.Assertions.*;

import com.google.protobuf.DescriptorProtos.FileDescriptorSet;
import dev.elide.truffledata.Limits;
import dev.elide.truffledata.grpc.GrpcServices;
import dev.elide.truffledata.protobuf.ProtoDescriptors;
import dev.elide.truffledata.protobuf.ProtoRow;
import dev.elide.truffledata.protobuf.RpcHandlers;
import dev.elide.truffledata.protobuf.RpcPlan;
import io.grpc.Metadata;
import io.grpc.MethodDescriptor;
import io.grpc.ServerCall;
import io.grpc.ServerMethodDefinition;
import io.grpc.ServerServiceDefinition;
import io.grpc.Status;
import io.grpc.health.v1.HealthCheckRequest;
import io.grpc.health.v1.HealthGrpc;
import java.util.ArrayDeque;
import java.util.concurrent.RejectedExecutionException;
import java.util.concurrent.atomic.AtomicInteger;
import org.junit.jupiter.api.Test;

final class GrpcServicesTest {
  private static RpcPlan health() {
    var descriptors =
        FileDescriptorSet.newBuilder()
            .addFile(HealthCheckRequest.getDescriptor().getFile().toProto())
            .build();
    return ProtoDescriptors.compileService(
        null, descriptors.toByteArray(), HealthGrpc.SERVICE_NAME, Limits.DEFAULT, 16, 65536);
  }

  private static final class Call extends ServerCall<byte[], byte[]> {
    boolean ready;
    Runnable onCancellationCheck;
    Status status;
    int sent;
    final ServerMethodDefinition<byte[], byte[]> definition;

    @SuppressWarnings("unchecked")
    Call(ServerServiceDefinition service) {
      definition = (ServerMethodDefinition<byte[], byte[]>) service.getMethods().iterator().next();
    }

    Listener<byte[]> start() {
      return definition.getServerCallHandler().startCall(this, new Metadata());
    }

    @Override
    public MethodDescriptor<byte[], byte[]> getMethodDescriptor() {
      return definition.getMethodDescriptor();
    }

    @Override
    public void request(int count) {
      assertEquals(2, count);
    }

    @Override
    public boolean isReady() {
      return ready;
    }

    @Override
    public void sendHeaders(Metadata headers) {}

    @Override
    public void sendMessage(byte[] payload) {
      assertTrue(ready);
      sent++;
      ready = false;
    }

    @Override
    public boolean isCancelled() {
      if (onCancellationCheck != null) {
        var action = onCancellationCheck;
        onCancellationCheck = null;
        action.run();
      }
      return false;
    }

    @Override
    public void close(Status result, Metadata trailers) {
      assertNull(status);
      status = result;
    }
  }

  @Test
  void streamWaitsForCreditAndClosesOnceOnCancellation() {
    var queue = new ArrayDeque<Runnable>();
    var closed = new AtomicInteger();
    var plan = health();
    var handlers =
        RpcHandlers.builder(plan, queue::add)
            .serverStreaming(
                "Watch",
                (call, request) ->
                    new RpcHandlers.Replies() {
                      public ProtoRow next() {
                        return call.method().response().newBuilder().build();
                      }

                      public void close() {
                        closed.incrementAndGet();
                      }
                    })
            .build();
    var service = GrpcServices.bind(handlers, HealthGrpc.getServiceDescriptor(), 1);
    var call = new Call(service);
    assertSame(
        HealthGrpc.getWatchMethod().getSchemaDescriptor(),
        call.getMethodDescriptor().getSchemaDescriptor());
    var listener = call.start();
    var other = new Call(service);
    other.start();
    assertEquals(Status.Code.RESOURCE_EXHAUSTED, other.status.getCode());
    listener.onMessage(new byte[0]);
    listener.onHalfClose();
    queue.remove().run();
    assertEquals(0, call.sent);
    for (int i = 1; i <= 2; i++) {
      call.ready = true;
      listener.onReady();
      listener.onReady();
      queue.remove().run();
      assertEquals(i, call.sent);
      assertTrue(queue.isEmpty());
    }
    listener.onCancel();
    queue.remove().run();
    listener.onReady();
    assertTrue(queue.isEmpty());
    assertEquals(1, closed.get());
    assertNull(call.status);
    var admitted = new Call(service);
    admitted.start().onCancel();
    assertNull(admitted.status);
    var missing = new Call(service);
    missing.start().onHalfClose();
    assertEquals(Status.Code.INVALID_ARGUMENT, missing.status.getCode());
  }

  @Test
  void cancellationRacingIdleCheckClosesStreamAndReleasesAdmission() {
    var queue = new ArrayDeque<Runnable>();
    var closed = new AtomicInteger();
    var handlers =
        RpcHandlers.builder(health(), queue::add)
            .serverStreaming(
                "Watch",
                (call, request) ->
                    new RpcHandlers.Replies() {
                      public ProtoRow next() {
                        return call.method().response().newBuilder().build();
                      }

                      public void close() {
                        closed.incrementAndGet();
                      }
                    })
            .build();
    var service = GrpcServices.bind(handlers, null, 1);
    var call = new Call(service);
    var listener = call.start();
    call.ready = true;
    listener.onMessage(new byte[0]);
    listener.onHalfClose();
    queue.remove().run();
    assertEquals(1, call.sent);
    assertFalse(call.ready);

    // The pump observes a stale cancellation result just as the cancel callback fires.
    call.onCancellationCheck = listener::onCancel;
    listener.onReady();
    queue.remove().run();
    assertTrue(queue.isEmpty());
    assertEquals(1, closed.get());
    assertNull(call.status);
    var admitted = new Call(service);
    admitted.start().onCancel();
    assertNull(admitted.status);
  }

  @Test
  void rejectsRegistrationMistakesAndForeignRows() {
    var plan = health();
    var builder = RpcHandlers.builder(plan, Runnable::run);
    assertThrows(IllegalArgumentException.class, () -> builder.unary("Watch", (c, r) -> r));
    builder.unary("Check", (c, r) -> r);
    assertThrows(IllegalArgumentException.class, () -> builder.unary("Check", (c, r) -> r));
    var handlers = builder.build();
    var binding = handlers.bindings().getFirst();
    var foreign = health().method("Check").request().newBuilder().build();
    assertThrows(IllegalArgumentException.class, () -> binding.open(foreign, () -> false));
    var call = new Call(GrpcServices.bind(handlers));
    call.ready = true;
    var listener = call.start();
    listener.onMessage(new byte[0]);
    listener.onHalfClose();
    assertEquals(Status.Code.INTERNAL, call.status.getCode());
    assertEquals(0, call.sent);
  }

  @Test
  void rejectionAndDuplicateInputDoNotInvokeGuest() {
    var handlers =
        RpcHandlers.builder(
                health(),
                task -> {
                  throw new RejectedExecutionException();
                })
            .unary(
                "Check",
                (c, r) -> {
                  throw new AssertionError();
                })
            .build();
    var service = GrpcServices.bind(handlers, null, 1);
    var call = new Call(service);
    var listener = call.start();
    listener.onMessage(new byte[0]);
    listener.onHalfClose();
    assertEquals(Status.Code.RESOURCE_EXHAUSTED, call.status.getCode());
    var duplicate = new Call(service);
    var other = duplicate.start();
    other.onMessage(new byte[0]);
    other.onMessage(new byte[0]);
    other.onHalfClose();
    assertEquals(Status.Code.INVALID_ARGUMENT, duplicate.status.getCode());
  }
}
