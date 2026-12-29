package dev.elide.truffledata.samples.grpc;

import static org.junit.jupiter.api.Assertions.*;

import dev.elide.truffledata.grpc.GrpcFrames;
import dev.elide.truffledata.grpc.GrpcHttp2;
import dev.elide.truffledata.protobuf.ProtoRow;
import dev.elide.truffledata.protobuf.RpcHandlers;
import dev.elide.truffledata.protobuf.RpcPlan;
import io.grpc.Status;
import io.grpc.health.v1.HealthCheckResponse;
import java.lang.foreign.Arena;
import java.nio.ByteBuffer;
import java.nio.file.Path;
import java.util.ArrayDeque;
import java.util.List;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicReference;
import org.junit.jupiter.api.Test;

final class GrpcHttp2Test {
  private static GrpcFrames frames(Arena arena) {
    return GrpcFrames.load(Path.of(System.getProperty("grpc.library")), arena);
  }

  private static RpcPlan plan() {
    var method = HealthRows.plan().method("Check");
    return new RpcPlan(
        "test.Streams",
        List.of(
            new RpcPlan.Method("Chat", method.request(), method.response(), true, true),
            new RpcPlan.Method("Collect", method.request(), method.response(), true, false)));
  }

  private static final class Owner implements GrpcHttp2.Transport {
    final ArrayDeque<Runnable> tasks = new ArrayDeque<>();
    final ArrayDeque<byte[]> responses = new ArrayDeque<>();
    Status.Code status;

    @Override
    public void execute(Runnable task) {
      tasks.add(task);
    }

    @Override
    public void read() {}

    @Override
    public void write(byte[] envelope) {
      responses.add(envelope);
    }

    @Override
    public void finish(Status.Code code) {
      assertNull(status);
      status = code;
    }

    void drain() {
      while (!tasks.isEmpty()) tasks.remove().run();
    }

    int response() throws Exception {
      var bytes = ByteBuffer.wrap(responses.remove());
      assertEquals(0, bytes.get());
      assertEquals(bytes.remaining() - 4, bytes.getInt());
      return HealthCheckResponse.parseFrom(bytes).getStatusValue();
    }
  }

  @Test
  void segmentedAndCoalescedRequestsWaitForDemand() throws Exception {
    try (var arena = Arena.ofConfined()) {
      var owner = new Owner();
      var count = new AtomicInteger();
      var handlers =
          RpcHandlers.builder(plan(), Runnable::run)
              .clientStreaming(
                  "Collect",
                  call ->
                      new RpcHandlers.Collector() {
                        public void onMessage(ProtoRow row) {
                          count.incrementAndGet();
                        }

                        public ProtoRow finish() {
                          return call.method().response().newBuilder().set(0, count.get()).build();
                        }
                      })
              .build();
      var router = new GrpcHttp2(frames(arena), 1, handlers);
      var stream = router.open("/test.Streams/Collect", owner);
      assertNotNull(stream);
      owner.drain();
      stream.data(ByteBuffer.wrap(new byte[] {0, 0}));
      stream.data(ByteBuffer.wrap(new byte[] {0, 0, 3, 10}));
      var rest = ByteBuffer.wrap(new byte[] {1, 120, 0, 0, 0, 0, 0});
      stream.data(rest);
      assertEquals(2, rest.position());
      assertEquals(1, count.get());
      assertFalse(stream.wantsInput());
      owner.drain();
      stream.data(rest);
      assertFalse(rest.hasRemaining());
      assertEquals(2, count.get());
      assertTrue(owner.responses.isEmpty());
      stream.end();
      owner.drain();
      assertEquals(2, owner.response());
      assertEquals(Status.Code.OK, owner.status);
    }
  }

  @Test
  void independentPushAndResetDuringBlockedWrite() throws Exception {
    try (var arena = Arena.ofConfined()) {
      var owner = new Owner();
      var closed = new AtomicInteger();
      var wakeup = new AtomicReference<Runnable>();
      var available = new AtomicInteger();
      var handlers =
          RpcHandlers.builder(plan(), Runnable::run)
              .bidirectional(
                  "Chat",
                  (call, signal) -> {
                    wakeup.set(signal);
                    return new RpcHandlers.Duplex() {
                      public void onMessage(ProtoRow row) {
                        throw new AssertionError();
                      }

                      public void onHalfClose() {
                        throw new AssertionError();
                      }

                      public ProtoRow next() {
                        if (available.get() == 0) return null;
                        return call.method()
                            .response()
                            .newBuilder()
                            .set(0, available.getAndDecrement())
                            .build();
                      }

                      public void close() {
                        closed.incrementAndGet();
                      }
                    };
                  })
              .build();
      var router = new GrpcHttp2(frames(arena), 1, handlers);
      var stream = router.open("/test.Streams/Chat", owner);
      assertNotNull(stream);
      owner.drain();
      assertTrue(owner.responses.isEmpty());
      available.set(3);
      wakeup.get().run();
      owner.drain();
      assertEquals(3, owner.response());
      assertEquals(2, available.get());
      stream.written();
      owner.drain();
      assertEquals(2, owner.response());
      stream.reset();
      stream.written();
      wakeup.get().run();
      owner.drain();
      assertEquals(1, available.get());
      assertEquals(1, closed.get());
      assertNull(owner.status);
      assertTrue(owner.responses.isEmpty());
    }
  }

  @Test
  void delayedOutputAfterHalfClose() throws Exception {
    try (var arena = Arena.ofConfined()) {
      var owner = new Owner();
      var signal = new AtomicReference<Runnable>();
      var complete = new java.util.concurrent.atomic.AtomicBoolean();
      var handlers =
          RpcHandlers.builder(plan(), Runnable::run)
              .bidirectional(
                  "Chat",
                  (call, wakeup) -> {
                    signal.set(wakeup);
                    return new RpcHandlers.Duplex() {
                      boolean ended;
                      boolean sent;

                      public void onMessage(ProtoRow row) {
                        throw new AssertionError();
                      }

                      public void onHalfClose() {
                        ended = true;
                      }

                      public boolean complete(boolean inputEnded) {
                        return inputEnded && sent;
                      }

                      public ProtoRow next() {
                        if (!ended || !complete.get() || sent) return null;
                        sent = true;
                        return call.method().response().newBuilder().set(0, 1).build();
                      }
                    };
                  })
              .build();
      var stream = new GrpcHttp2(frames(arena), 1, handlers).open("/test.Streams/Chat", owner);
      assertNotNull(stream);
      owner.drain();
      stream.end();
      owner.drain();
      assertNull(owner.status);
      complete.set(true);
      signal.get().run();
      owner.drain();
      assertEquals(1, owner.response());
      stream.written();
      owner.drain();
      assertEquals(Status.Code.OK, owner.status);
    }
  }

  @Test
  void rejectsBadEnvelopesAndRestoresAdmission() {
    try (var arena = Arena.ofConfined()) {
      var handlers =
          RpcHandlers.builder(HealthRows.plan(), Runnable::run)
              .unary(
                  "Check",
                  (call, request) -> {
                    throw new AssertionError();
                  })
              .build();
      var router = new GrpcHttp2(frames(arena), 1, handlers);
      var missing = new Owner();
      assertNull(router.open("/unknown", missing));
      assertEquals(Status.Code.UNIMPLEMENTED, missing.status);
      for (var bytes :
          List.of(
              new byte[] {1, 0, 0, 0, 0},
              new byte[] {2, 0, 0, 0, 0},
              new byte[] {0, -1, -1, -1, -1},
              new byte[] {0, 0},
              new byte[] {0, 0, 0, 0, 3, 1},
              new byte[] {0, 0, 0, 0, 1, 10})) {
        var owner = new Owner();
        var stream = router.open("/grpc.health.v1.Health/Check", owner);
        assertNotNull(stream);
        owner.drain();
        stream.data(ByteBuffer.wrap(bytes));
        stream.end();
        owner.drain();
        assertEquals(
            bytes[0] == 1
                ? Status.Code.UNIMPLEMENTED
                : bytes[1] == -1 ? Status.Code.RESOURCE_EXHAUSTED : Status.Code.INVALID_ARGUMENT,
            owner.status);
      }
    }
  }
}
