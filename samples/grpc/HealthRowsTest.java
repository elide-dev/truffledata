package dev.elide.truffledata.samples.grpc;

import static io.grpc.health.v1.HealthCheckResponse.ServingStatus.NOT_SERVING;
import static io.grpc.health.v1.HealthCheckResponse.ServingStatus.SERVICE_UNKNOWN;
import static io.grpc.health.v1.HealthCheckResponse.ServingStatus.SERVING;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;

import com.google.protobuf.DescriptorProtos.FileDescriptorSet;
import dev.elide.truffledata.Limits;
import dev.elide.truffledata.protobuf.ProtoDescriptors;
import dev.elide.truffledata.protobuf.ProtoRow;
import dev.elide.truffledata.protobuf.RpcReply;
import io.grpc.CallOptions;
import io.grpc.Status;
import io.grpc.StatusRuntimeException;
import io.grpc.health.v1.HealthCheckRequest;
import io.grpc.health.v1.HealthCheckResponse;
import io.grpc.health.v1.HealthGrpc;
import io.grpc.stub.ClientCalls;
import java.lang.foreign.Arena;
import java.util.concurrent.TimeUnit;
import org.graalvm.polyglot.Context;
import org.graalvm.polyglot.HostAccess;
import org.junit.jupiter.api.Test;

final class HealthRowsTest {
  @Test
  void guestReadsAfterNativeInputIsReleased() throws Exception {
    var descriptors =
        FileDescriptorSet.newBuilder()
            .addFile(HealthCheckRequest.getDescriptor().getFile().toProto())
            .build();
    var servicePlan =
        ProtoDescriptors.compileService(
            null,
            descriptors.toByteArray(),
            HealthGrpc.SERVICE_NAME,
            Limits.DEFAULT,
            16,
            HealthRows.MAX_BYTES);
    var responses = servicePlan.method("Check").response();
    try (var context = Context.newBuilder("js").allowHostAccess(HostAccess.NONE).build();
        var outbound = Arena.ofConfined()) {
      var guest = context.eval("js", "request => ({status: request.service === 'demo' ? 1 : 2})");
      var rpc =
          new EmbeddedHealth(servicePlan, row -> RpcReply.snapshot(responses, guest.execute(row)));
      for (String service : new String[] {"demo", "offline"}) {
        ProtoRow request;
        try (var inbound = Arena.ofConfined()) {
          var input = inbound.allocate(64).asByteBuffer();
          input
              .put(HealthCheckRequest.newBuilder().setService(service).build().toByteArray())
              .flip();
          input = input.asReadOnlyBuffer();
          request = rpc.receive(input);
          assertEquals(0, input.position());
        }
        var output = outbound.allocate(64).asByteBuffer();
        int written = rpc.reply(request, output);
        assertEquals(written, output.position());
        var reply = HealthCheckResponse.parseFrom(output.flip());
        assertEquals(service.equals("demo") ? SERVING : NOT_SERVING, reply.getStatus());
      }
    }
  }

  @Test
  void generatedClientReadsUnaryAndOrderedStream() throws Exception {
    HealthRows.loopback(channel -> {
      var client = HealthGrpc.newBlockingStub(channel).withDeadlineAfter(10, TimeUnit.SECONDS);
      var request = HealthCheckRequest.newBuilder().setService("demo").build();
      assertEquals(SERVING, client.check(request).getStatus());
      var updates = client.watch(request);
      assertEquals(NOT_SERVING, updates.next().getStatus());
      assertEquals(SERVING, updates.next().getStatus());
      assertFalse(updates.hasNext());
    });
  }

  @Test
  void acceptsLimitAndRejectsOneExtraByte() throws Exception {
    HealthRows.loopback(channel -> {
      var client = HealthGrpc.newBlockingStub(channel).withDeadlineAfter(10, TimeUnit.SECONDS);
      // One tag byte and a three-byte length prefix.
      String service = "x".repeat(HealthRows.MAX_BYTES - 4);
      var exact = HealthCheckRequest.newBuilder().setService(service).build();
      assertEquals(HealthRows.MAX_BYTES, exact.getSerializedSize());
      assertEquals(SERVICE_UNKNOWN, client.watch(exact).next().getStatus());
      var large = exact.toBuilder().setService(service + "x").build();
      var failure = assertThrows(StatusRuntimeException.class, () -> client.check(large));
      assertEquals(Status.Code.RESOURCE_EXHAUSTED, failure.getStatus().getCode());
    });
  }

  @Test
  void rejectsTruncatedStringOverTheWire() throws Exception {
    HealthRows.loopback(channel -> {
      var method = HealthGrpc.getCheckMethod();
      var raw = method.toBuilder(HealthRows.PAYLOAD, method.getResponseMarshaller()).build();
      var options = CallOptions.DEFAULT.withDeadlineAfter(10, TimeUnit.SECONDS);
      var failure =
          assertThrows(
              StatusRuntimeException.class,
              () -> ClientCalls.blockingUnaryCall(channel, raw, options, new byte[] {10, 2, 'x'}));
      assertEquals(Status.Code.INVALID_ARGUMENT, failure.getStatus().getCode());
    });
  }
}
