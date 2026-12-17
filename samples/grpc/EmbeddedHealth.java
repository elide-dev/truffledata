package dev.elide.truffledata.samples.grpc;

import dev.elide.truffledata.protobuf.ProtoPlan;
import dev.elide.truffledata.protobuf.ProtoRow;
import java.nio.ByteBuffer;
import java.util.function.Predicate;

/** Per-context Health.Check binding. The embedder supplies plans, a guest function and buffers. */
public final class EmbeddedHealth {
  private final ProtoPlan requests;
  private final ProtoPlan responses;
  private final int status;
  private final Predicate<ProtoRow> serving;

  public EmbeddedHealth(ProtoPlan requests, ProtoPlan responses, Predicate<ProtoRow> serving) {
    this.requests = requests;
    this.responses = responses;
    this.status = responses.ordinal(1);
    this.serving = serving;
  }

  /** Run while the transport holds the input lease. Only the owned row crosses the queue. */
  public ProtoRow receive(ByteBuffer payload) {
    return requests.decode(payload);
  }

  /** Run on the guest context's executor after obtaining outbound flow-control credit. */
  public int reply(ProtoRow request, ByteBuffer output) {
    if (request.plan() != requests) throw new IllegalArgumentException("Wrong RPC request");
    boolean ready = serving.test(request);
    // grpc.health.v1.HealthCheckResponse.ServingStatus: SERVING = 1, NOT_SERVING = 2.
    ProtoRow response = responses.newBuilder().set(status, ready ? 1 : 2).build();
    return responses.encodeInto(response, output);
  }
}
