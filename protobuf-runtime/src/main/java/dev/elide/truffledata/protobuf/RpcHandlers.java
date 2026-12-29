package dev.elide.truffledata.protobuf;

import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.concurrent.Executor;
import java.util.function.BooleanSupplier;
import java.util.function.Function;
import org.jspecify.annotations.Nullable;

/** Immutable, transport-independent handlers for one service and one context executor. */
public final class RpcHandlers {
  /** The transport supplies a live cancellation signal. */
  public record Call(RpcPlan.Method method, BooleanSupplier cancelled) {}

  @FunctionalInterface
  public interface Unary {
    ProtoRow invoke(Call call, ProtoRow request);
  }

  @FunctionalInterface
  public interface Streaming {
    Replies open(Call call, ProtoRow request);
  }

  /** Pull only when writable. Null ends a single-input stream. Close on the same executor. */
  public interface Replies extends AutoCloseable {
    @Nullable ProtoRow next();

    @Override
    default void close() {}
  }

  /** A per-call reduction. Empty input is legal and still calls finish once. */
  public interface Collector extends AutoCloseable {
    void onMessage(ProtoRow request);

    ProtoRow finish();

    @Override
    default void close() {}
  }

  /** Full duplex. On a null poll, consult complete to distinguish idle from EOF. */
  public interface Duplex extends Replies {
    void onMessage(ProtoRow request);

    void onHalfClose();

    /** Override to finish early or wait for asynchronous work after the client half-closes. */
    default boolean complete(boolean inputEnded) {
      return inputEnded;
    }

    /** Withdraw input credit while the handler's bounded buffer is full. */
    default boolean acceptsInput() {
      return true;
    }
  }

  @FunctionalInterface
  public interface Bidirectional {
    /** Signal the pump when an independent output or new input credit becomes available. */
    Duplex open(Call call, Runnable wakeup);
  }

  /** Invoke the binding and its replies on the supplied executor, including cleanup. */
  public static final class Binding {
    private final RpcPlan.Method method;
    private final @Nullable Streaming handler;
    private final @Nullable Bidirectional inbound;

    private Binding(
        RpcPlan.Method method, @Nullable Streaming handler, @Nullable Bidirectional inbound) {
      this.method = method;
      this.handler = handler;
      this.inbound = inbound;
    }

    /** Start a client-streaming or bidirectional call, before the first input. */
    public Duplex start(BooleanSupplier cancelled, Runnable wakeup) {
      if (inbound == null) throw new IllegalStateException("Expected a streaming request");
      var stream = Objects.requireNonNull(inbound.open(new Call(method, cancelled), wakeup));
      return new Duplex() {
        private boolean ended;

        @Override
        public boolean complete(boolean inputEnded) {
          return stream.complete(inputEnded);
        }

        @Override
        public boolean acceptsInput() {
          return !ended && stream.acceptsInput();
        }

        @Override
        public void onMessage(ProtoRow request) {
          if (ended) throw new IllegalStateException("Input already ended");
          if (request.plan() != method.request())
            throw new IllegalArgumentException("Wrong request plan");
          stream.onMessage(request);
        }

        @Override
        public void onHalfClose() {
          if (ended) throw new IllegalStateException("Input already ended");
          ended = true;
          stream.onHalfClose();
        }

        @Override
        public @Nullable ProtoRow next() {
          var row = stream.next();
          if (row != null) method.response().requireEncodable(row);
          return row;
        }

        @Override
        public void close() {
          stream.close();
        }
      };
    }

    public RpcPlan.Method method() {
      return method;
    }

    public Replies open(ProtoRow request, BooleanSupplier cancelled) {
      if (handler == null) throw new IllegalStateException("Expected a single request");
      if (request.plan() != method.request())
        throw new IllegalArgumentException("Wrong request plan");
      var source = Objects.requireNonNull(handler.open(new Call(method, cancelled), request));
      return new Replies() {
        @Override
        public @Nullable ProtoRow next() {
          var reply = source.next();
          if (reply != null) method.response().requireEncodable(reply);
          return reply;
        }

        @Override
        public void close() {
          source.close();
        }
      };
    }
  }

  private final RpcPlan plan;
  private final Executor executor;
  private final List<Binding> bindings;
  private final Map<String, Binding> paths;

  private RpcHandlers(Builder builder) {
    plan = builder.plan;
    executor = builder.executor;
    bindings = List.copyOf(builder.bindings.values());
    var index = new LinkedHashMap<String, Binding>();
    for (var binding : bindings) index.put(plan.path(binding.method().name()), binding);
    paths = Map.copyOf(index);
  }

  /** Exact HTTP/2 :path lookup. An unbound method returns null even when present in the plan. */
  public @Nullable Binding lookup(String path) {
    return paths.get(path);
  }

  public RpcPlan plan() {
    return plan;
  }

  public Executor executor() {
    return executor;
  }

  public List<Binding> bindings() {
    return bindings;
  }

  public static Builder builder(RpcPlan plan, Executor executor) {
    return new Builder(plan, executor);
  }

  public static final class Builder {
    private final RpcPlan plan;
    private final Executor executor;
    private final LinkedHashMap<String, Binding> bindings = new LinkedHashMap<>();

    private Builder(RpcPlan plan, Executor executor) {
      this.plan = Objects.requireNonNull(plan);
      this.executor = Objects.requireNonNull(executor);
    }

    public Builder unary(String name, Unary handler) {
      Objects.requireNonNull(handler);
      return add(
          name,
          false,
          (call, request) ->
              new Replies() {
                private boolean sent;

                @Override
                public @Nullable ProtoRow next() {
                  if (sent) return null;
                  sent = true;
                  return Objects.requireNonNull(handler.invoke(call, request));
                }
              });
    }

    public Builder serverStreaming(String name, Streaming handler) {
      return add(name, true, Objects.requireNonNull(handler));
    }

    public Builder clientStreaming(String name, Function<Call, Collector> handler) {
      Objects.requireNonNull(handler);
      return register(
          name,
          false,
          null,
          (call, wakeup) -> {
            var collector = Objects.requireNonNull(handler.apply(call));
            return new Duplex() {
              private @Nullable ProtoRow result;

              @Override
              public void onMessage(ProtoRow request) {
                collector.onMessage(request);
              }

              @Override
              public void onHalfClose() {
                result = Objects.requireNonNull(collector.finish());
              }

              @Override
              public @Nullable ProtoRow next() {
                var row = result;
                result = null;
                return row;
              }

              @Override
              public void close() {
                collector.close();
              }
            };
          });
    }

    public Builder bidirectional(String name, Bidirectional handler) {
      return register(name, true, null, Objects.requireNonNull(handler));
    }

    private Builder add(String name, boolean streaming, Streaming handler) {
      return register(name, streaming, handler, null);
    }

    private Builder register(
        String name,
        boolean streaming,
        @Nullable Streaming handler,
        @Nullable Bidirectional inbound) {
      var method = plan.method(name);
      if (method.clientStreaming() != (inbound != null) || method.serverStreaming() != streaming)
        throw new IllegalArgumentException("RPC cardinality mismatch");
      if (bindings.putIfAbsent(name, new Binding(method, handler, inbound)) != null)
        throw new IllegalArgumentException("Duplicate RPC handler");
      return this;
    }

    public RpcHandlers build() {
      if (bindings.isEmpty()) throw new IllegalArgumentException("No RPC handlers");
      return new RpcHandlers(this);
    }
  }
}
