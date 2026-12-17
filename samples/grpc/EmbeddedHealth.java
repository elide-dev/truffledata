package dev.elide.truffledata.samples.grpc;

import dev.elide.truffledata.protobuf.ProtoAccess;
import dev.elide.truffledata.protobuf.ProtoRow;
import dev.elide.truffledata.protobuf.RpcPlan;
import java.nio.ByteBuffer;
import java.util.function.Function;

/** Per-context Health.Check binding. The embedder supplies plans, a guest function and buffers. */
public final class EmbeddedHealth {
  private final RpcPlan.Method method;
  private final Function<ProtoAccess, ProtoRow> handler;

  public EmbeddedHealth(RpcPlan service, Function<ProtoAccess, ProtoRow> handler) {
    this.method = service.method("Check");
    this.handler = handler;
  }

  /** Run while the transport holds the input lease. Only the owned row crosses the queue. */
  public ProtoRow receive(ByteBuffer payload) {
    return method.request().decode(payload);
  }

  /** Run on the guest context's executor after obtaining outbound flow-control credit. */
  public int reply(ProtoRow request, ByteBuffer output) {
    return method.response().encodeInto(method.dispatch(request, handler), output);
  }
}
