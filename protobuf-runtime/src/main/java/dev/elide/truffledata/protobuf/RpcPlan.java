package dev.elide.truffledata.protobuf;

import dev.elide.truffledata.ContractViolation;
import java.util.*;
import java.util.function.Function;
import java.util.regex.Pattern;

/** Immutable service registration. No transport, context, handlers or buffer leases are cached. */
public final class RpcPlan {
  private static final Pattern IDENTIFIER = Pattern.compile("[A-Za-z_][A-Za-z0-9_]*");

  /** One payload at a time, including for streaming methods. */
  public record Method(
      String name,
      ProtoPlan request,
      ProtoPlan response,
      boolean clientStreaming,
      boolean serverStreaming) {
    public Method {
      if (!IDENTIFIER.matcher(name).matches()
          || request.model != response.model
          || request.definition().mapEntry()
          || response.definition().mapEntry()) throw new ContractViolation("Invalid RPC method");
    }

    /** Synchronous dispatch accepts a live borrowed request. Only durable responses can escape. */
    public ProtoAccess dispatch(
        ProtoAccess input, Function<ProtoAccess, ? extends ProtoAccess> handler) {
      if (input.plan() != request) throw new ContractViolation("RPC request plan mismatch");
      ProtoAccess result = handler.apply(input);
      response.requireEncodable(result);
      return result;
    }
  }

  private final String service;
  private final Map<String, Method> methods;

  public RpcPlan(String service, List<Method> definitions) {
    for (String part : service.split("\\.", -1))
      if (!IDENTIFIER.matcher(part).matches()) throw new ContractViolation("Invalid service name");
    this.service = service;
    var index = new LinkedHashMap<String, Method>();
    for (Method method : definitions) {
      if (method.request().model != definitions.getFirst().request().model
          || index.put(method.name(), method) != null)
        throw new ContractViolation("Inconsistent or duplicate RPC method");
    }
    methods = Collections.unmodifiableMap(index);
  }

  public String service() {
    return service;
  }

  public Map<String, Method> methods() {
    return methods;
  }

  public Method method(String name) {
    Method method = methods.get(name);
    if (method == null) throw new ContractViolation("Unknown RPC method");
    return method;
  }

  /** Canonical HTTP/2 path, including the initial slash. */
  public String path(String name) {
    return "/" + service + "/" + method(name).name();
  }
}
