package dev.elide.truffledata.grpc;

import dev.elide.truffledata.ContractViolation;
import dev.elide.truffledata.protobuf.ProtoRow;
import dev.elide.truffledata.protobuf.RpcHandlers;
import io.grpc.Context;
import io.grpc.Metadata;
import io.grpc.MethodDescriptor;
import io.grpc.ServerCall;
import io.grpc.ServerServiceDefinition;
import io.grpc.ServiceDescriptor;
import io.grpc.Status;
import io.grpc.StatusRuntimeException;
import java.io.ByteArrayInputStream;
import java.io.IOException;
import java.io.InputStream;
import java.util.ArrayList;
import java.util.Objects;
import java.util.concurrent.RejectedExecutionException;
import java.util.concurrent.Semaphore;
import org.jspecify.annotations.Nullable;

/** Public grpc-java server binding. The caller owns transport, executor and guest contexts. */
public final class GrpcServices {
  public static final int DEFAULT_MAX_CALLS = 256;

  private GrpcServices() {}

  /** Bind without loading generated protobuf classes. */
  public static ServerServiceDefinition bind(RpcHandlers handlers) {
    return bind(handlers, null, DEFAULT_MAX_CALLS);
  }

  /** Retain selected generated method descriptors and their schema metadata. */
  public static ServerServiceDefinition bind(RpcHandlers handlers, ServiceDescriptor schema) {
    return bind(handlers, Objects.requireNonNull(schema), DEFAULT_MAX_CALLS);
  }

  /** Bound live calls across all selected methods. Pass null for plan-only registration. */
  public static ServerServiceDefinition bind(
      RpcHandlers handlers, @Nullable ServiceDescriptor schema, int maxCalls) {
    if (maxCalls <= 0) throw new IllegalArgumentException("Expected a positive call limit");
    var slots = new Semaphore(maxCalls);
    String service = handlers.plan().service();
    if (schema != null && !service.equals(schema.getName()))
      throw new IllegalArgumentException("Wrong service name");
    var descriptor = ServiceDescriptor.newBuilder(service);
    var methods = new ArrayList<MethodDescriptor<byte[], byte[]>>();
    for (var binding : handlers.bindings()) {
      var method = binding.method();
      String name = MethodDescriptor.generateFullMethodName(service, method.name());
      var type =
          method.clientStreaming()
              ? (method.serverStreaming()
                  ? MethodDescriptor.MethodType.BIDI_STREAMING
                  : MethodDescriptor.MethodType.CLIENT_STREAMING)
              : (method.serverStreaming()
                  ? MethodDescriptor.MethodType.SERVER_STREAMING
                  : MethodDescriptor.MethodType.UNARY);
      var in = new Payload(method.request().maxWireBytes());
      var out = new Payload(method.response().maxWireBytes());
      MethodDescriptor<byte[], byte[]> rpc;
      if (schema == null) {
        rpc = MethodDescriptor.newBuilder(in, out).setType(type).setFullMethodName(name).build();
      } else {
        var original =
            schema.getMethods().stream()
                .filter(m -> name.equals(m.getFullMethodName()))
                .findFirst()
                .orElseThrow(() -> new IllegalArgumentException("Missing method " + name));
        if (original.getType() != type) throw new IllegalArgumentException("Wrong RPC cardinality");
        rpc = original.toBuilder(in, out).build();
      }
      descriptor.addMethod(rpc);
      methods.add(rpc);
    }
    var server = ServerServiceDefinition.builder(descriptor.build());
    for (int i = 0; i < methods.size(); i++) {
      var binding = handlers.bindings().get(i);
      server.addMethod(
          methods.get(i),
          (call, headers) -> {
            if (!slots.tryAcquire()) {
              call.close(Status.RESOURCE_EXHAUSTED, new Metadata());
              return new ServerCall.Listener<byte[]>() {};
            }
            var listener = new Listener(handlers, binding, call, slots);
            if (binding.method().clientStreaming()) listener.schedule();
            else call.request(2);
            return listener;
          });
    }
    return server.build();
  }

  private record Payload(int limit) implements MethodDescriptor.Marshaller<byte[]> {
    @Override
    public InputStream stream(byte[] bytes) {
      return new ByteArrayInputStream(bytes);
    }

    @Override
    public byte[] parse(InputStream input) {
      try {
        return input.readNBytes(limit == Integer.MAX_VALUE ? limit : limit + 1);
      } catch (IOException e) {
        throw Status.INTERNAL.withCause(e).asRuntimeException();
      }
    }
  }

  private static final class Listener extends ServerCall.Listener<byte[]> {
    private final Semaphore slots;
    private final RpcHandlers handlers;
    private final RpcHandlers.Binding binding;
    private final ServerCall<byte[], byte[]> call;
    private final Context context = Context.current();
    private @Nullable ProtoRow request;
    private RpcHandlers.@Nullable Replies replies;
    private boolean halfClosed;
    private boolean running;
    private boolean signalled;
    private boolean requested;
    private boolean inputEnded;
    private boolean headersSent;
    private @Nullable Status failure;
    private boolean done;
    private volatile boolean cancelled;

    Listener(
        RpcHandlers handlers,
        RpcHandlers.Binding binding,
        ServerCall<byte[], byte[]> call,
        Semaphore slots) {
      this.slots = slots;
      this.handlers = handlers;
      this.binding = binding;
      this.call = call;
    }

    @Override
    public void onMessage(byte[] bytes) {
      synchronized (this) {
        if (done || failure != null) return;
        var plan = binding.method().request();
        if (request != null || halfClosed || (binding.method().clientStreaming() && !requested)) {
          failure = Status.INVALID_ARGUMENT;
        } else if (bytes.length > plan.maxWireBytes()) {
          failure = Status.RESOURCE_EXHAUSTED;
        } else {
          try {
            request = plan.decode(bytes);
            requested = false;
          } catch (ContractViolation e) {
            failure = Status.INVALID_ARGUMENT;
          }
        }
        if (!binding.method().clientStreaming()) {
          if (failure != null) finish(failure);
          return;
        }
      }
      schedule();
    }

    @Override
    public void onHalfClose() {
      synchronized (this) {
        if (done) return;
        if (!binding.method().clientStreaming() && request == null) {
          finish(Status.INVALID_ARGUMENT);
          return;
        }
        halfClosed = true;
      }
      schedule();
    }

    @Override
    public void onCancel() {
      cancelled = true;
      synchronized (this) {
        if (!halfClosed && !binding.method().clientStreaming()) {
          finish(Status.CANCELLED);
          return;
        }
      }
      schedule();
    }

    @Override
    public void onReady() {
      schedule();
    }

    private boolean cancelled() {
      return cancelled || context.isCancelled() || call.isCancelled();
    }

    private void schedule() {
      synchronized (this) {
        if (done || (!halfClosed && !binding.method().clientStreaming())) return;
        signalled = true;
        if (running) return;
        running = true;
      }
      try {
        handlers.executor().execute(context.wrap(this::pump));
      } catch (RejectedExecutionException e) {
        finish(Status.RESOURCE_EXHAUSTED);
      }
    }

    // One owner for guest callbacks and sends. A signal racing an idle transition is never lost.
    private void pump() {
      try {
        while (true) {
          Status error;
          synchronized (this) {
            signalled = false;
            error = failure;
          }
          // A cancellation racing this check must leave a signal for the idle transition.
          if (cancelled()) {
            finish(Status.CANCELLED);
            return;
          }
          if (error != null) {
            finish(error);
            return;
          }
          if (binding.method().clientStreaming()) {
            if (replies == null) replies = binding.start(this::cancelled, this::schedule);
            if (advance((RpcHandlers.Duplex) replies)) continue;
          } else if (call.isReady()) {
            if (replies == null)
              replies = binding.open(Objects.requireNonNull(request), this::cancelled);
            if (send(replies)) continue;
          }
          synchronized (this) {
            if (done) return;
            if (signalled) continue;
            running = false;
            return;
          }
        }
      } catch (StatusRuntimeException e) {
        finish(e.getStatus());
      } catch (RuntimeException e) {
        finish(Status.INTERNAL);
      }
    }

    private boolean advance(RpcHandlers.Duplex stream) {
      ProtoRow row;
      boolean end;
      synchronized (this) {
        row = request;
        request = null;
        end = halfClosed;
      }
      if (row != null && !cancelled()) stream.onMessage(row);
      if (end && !inputEnded && !cancelled()) {
        inputEnded = true;
        stream.onHalfClose();
      }
      if (cancelled()) return true;
      // Inbound and outbound credit are independent. Allow at most one pending request.
      if (!end && stream.acceptsInput()) {
        boolean grant;
        synchronized (this) {
          grant = !requested && !halfClosed && request == null && failure == null;
          if (grant) requested = true;
        }
        if (grant) call.request(1);
      }
      return (inputEnded || binding.method().serverStreaming()) && call.isReady() && send(stream);
    }

    private boolean send(RpcHandlers.Replies source) {
      if (cancelled()) return true;
      var reply = source.next();
      if (reply == null) {
        if (!(source instanceof RpcHandlers.Duplex duplex) || duplex.complete(inputEnded))
          finish(Status.OK);
        return false;
      }
      var bytes = binding.method().response().encode(reply);
      if (cancelled()) return true;
      if (!headersSent) {
        call.sendHeaders(new Metadata());
        headersSent = true;
      }
      call.sendMessage(bytes);
      if (binding.method().serverStreaming()) return true;
      finish(Status.OK);
      return false;
    }

    private void finish(Status status) {
      synchronized (this) {
        if (done) return;
        done = true;
      }
      try {
        if (replies != null) replies.close();
      } catch (RuntimeException e) {
        status = Status.INTERNAL;
      } finally {
        slots.release();
      }
      if (!cancelled()) call.close(status, new Metadata());
    }
  }
}
