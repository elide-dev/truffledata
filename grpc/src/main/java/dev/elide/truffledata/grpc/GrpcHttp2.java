package dev.elide.truffledata.grpc;

import dev.elide.truffledata.protobuf.RpcHandlers;
import io.grpc.Metadata;
import io.grpc.MethodDescriptor;
import io.grpc.ServerCall;
import io.grpc.ServerMethodDefinition;
import io.grpc.Status;
import java.lang.foreign.MemorySegment;
import java.nio.ByteBuffer;
import java.util.HashMap;
import java.util.Map;
import java.util.Objects;
import java.util.concurrent.Executor;
import org.jspecify.annotations.Nullable;

/** Adapts an embedder's HTTP/2 streams to the same call handlers as a grpc-java server. */
public final class GrpcHttp2 {
  /** All callbacks run on the stream owner. Enqueue tasks in order, never inline. */
  public interface Transport extends Executor {
    /** Resume feeding DATA, starting with any unconsumed bytes from the last read. */
    void read();

    /** Queue one complete gRPC envelope. Signal written once credit is available again. */
    void write(byte[] envelope);

    /** Queue grpc-status trailers after prior writes, including for success. */
    void finish(Status.Code code);
  }

  /** Use only on the stream owner. Reset on failed writes, deadline or transport cancellation. */
  public interface Stream {
    boolean wantsInput();

    /** Advances position only for consumed bytes. Retain any remainder until the next read. */
    void data(ByteBuffer bytes);

    /** Deliver END_STREAM after consuming all preceding DATA. */
    void end();

    void written();

    void reset();
  }

  private record Route(ServerMethodDefinition<byte[], byte[]> rpc, int maximum) {}

  private final Map<String, Route> routes;
  private final GrpcFrames frames;

  public GrpcHttp2(GrpcFrames frames, int maxCallsPerService, RpcHandlers... services) {
    this.frames = Objects.requireNonNull(frames);
    var index = new HashMap<String, Route>();
    for (var service : services) {
      var definition = GrpcServices.bind(service, null, maxCallsPerService);
      for (var binding : service.bindings()) {
        String path = service.plan().path(binding.method().name());
        // GrpcServices always rebinds both marshallers to byte arrays.
        @SuppressWarnings("unchecked")
        var rpc =
            (ServerMethodDefinition<byte[], byte[]>)
                Objects.requireNonNull(definition.getMethod(path.substring(1)));
        if (index.putIfAbsent(path, new Route(rpc, binding.method().request().maxWireBytes()))
            != null) throw new IllegalArgumentException("Duplicate gRPC path");
      }
    }
    routes = Map.copyOf(index);
  }

  /** The host checks HTTP headers and authentication before opening an identity-encoded stream. */
  public @Nullable Stream open(String path, Transport transport) {
    var route = routes.get(path);
    if (route == null) {
      transport.finish(Status.Code.UNIMPLEMENTED);
      return null;
    }
    var call = new Exchange(route, transport);
    call.listener = route.rpc().getServerCallHandler().startCall(call, new Metadata());
    return call;
  }

  private final class Exchange extends ServerCall<byte[], byte[]> implements Stream {
    private final Route route;
    private final Transport transport;
    private final ByteBuffer header = ByteBuffer.allocateDirect(GrpcFrames.HEADER);
    private final ByteBuffer prefix = ByteBuffer.allocateDirect(GrpcFrames.HEADER);
    private @Nullable ByteBuffer body;
    private @Nullable Listener<byte[]> listener;
    private int credit;
    private boolean ended;
    private volatile boolean cancelled;
    private volatile boolean ready = true;
    private boolean terminal;

    Exchange(Route route, Transport transport) {
      this.route = route;
      this.transport = transport;
    }

    @Override
    public MethodDescriptor<byte[], byte[]> getMethodDescriptor() {
      return route.rpc().getMethodDescriptor();
    }

    @Override
    public boolean isReady() {
      return ready && !cancelled;
    }

    @Override
    public boolean isCancelled() {
      return cancelled;
    }

    @Override
    public void request(int count) {
      transport.execute(() -> {
        if (terminal || ended) return;
        credit += count;
        transport.read();
      });
    }

    @Override
    public boolean wantsInput() {
      return !terminal && !ended && credit > 0;
    }

    private void transfer(ByteBuffer input, ByteBuffer target) {
      int count = Math.min(input.remaining(), target.remaining());
      target.put(input.slice(input.position(), count));
      input.position(input.position() + count);
    }

    @Override
    public void data(ByteBuffer input) {
      while (input.hasRemaining() && wantsInput()) {
        var current = body;
        if (current == null) {
          transfer(input, header);
          if (header.hasRemaining()) return;
          header.flip();
          if (header.get(0) != 0) {
            fail(header.get(0) == 1 ? Status.Code.UNIMPLEMENTED : Status.Code.INVALID_ARGUMENT);
            return;
          }
          int size;
          try {
            size = frames.payloadSize(MemorySegment.ofBuffer(header), route.maximum());
          } catch (IllegalArgumentException oversized) {
            fail(Status.Code.RESOURCE_EXHAUSTED);
            return;
          }
          header.clear();
          current = ByteBuffer.allocate(size);
          body = current;
        }
        transfer(input, current);
        if (current.hasRemaining()) return;
        body = null;
        credit--;
        Objects.requireNonNull(listener).onMessage(current.array());
      }
    }

    @Override
    public void end() {
      if (terminal || ended) return;
      ended = true;
      if (body != null || header.position() != 0) fail(Status.Code.INVALID_ARGUMENT);
      else Objects.requireNonNull(listener).onHalfClose();
    }

    @Override
    public void reset() {
      if (terminal) return;
      terminal = true;
      cancelled = true;
      body = null;
      Objects.requireNonNull(listener).onCancel();
    }

    private void fail(Status.Code code) {
      reset();
      transport.finish(code);
    }

    @Override
    public void sendHeaders(Metadata headers) {
      // The host writes HTTP/2 response headers with the first DATA or trailers-only response.
    }

    @Override
    public void sendMessage(byte[] message) {
      ready = false;
      transport.execute(() -> {
        if (terminal) return;
        var envelope = new byte[Math.addExact(GrpcFrames.HEADER, message.length)];
        prefix.clear();
        if (frames.prefix(MemorySegment.ofBuffer(prefix), message.length) != 0) {
          fail(Status.Code.INTERNAL);
          return;
        }
        prefix.get(envelope, 0, GrpcFrames.HEADER);
        System.arraycopy(message, 0, envelope, GrpcFrames.HEADER, message.length);
        transport.write(envelope);
      });
    }

    @Override
    public void written() {
      if (terminal || ready) return;
      ready = true;
      Objects.requireNonNull(listener).onReady();
    }

    @Override
    public void close(Status status, Metadata trailers) {
      transport.execute(() -> {
        if (terminal) return;
        terminal = true;
        body = null;
        transport.finish(status.getCode());
        Objects.requireNonNull(listener).onComplete();
      });
    }
  }
}
