package dev.elide.truffledata;

import static org.junit.jupiter.api.Assertions.*;

import com.google.protobuf.DescriptorProtos.*;
import com.google.protobuf.compiler.PluginProtos.CodeGeneratorRequest;
import dev.elide.truffledata.generated.TruffleDataContracts;
import dev.elide.truffledata.protobuf.*;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.*;
import org.graalvm.polyglot.*;
import org.junit.jupiter.api.Test;

class RpcTest {
  private static final String SERVICE = "truffledata.lossless.SampleRpc";
  private static final int MAX = 1_000_000;

  private static byte[] descriptors() throws Exception {
    return Files.readAllBytes(
        Path.of(
            Objects.requireNonNull(System.getenv("TEST_SRCDIR")),
            Objects.requireNonNull(System.getenv("TEST_WORKSPACE")),
            "tests/native.pb"));
  }

  private static RpcPlan dynamic() throws Exception {
    return ProtoDescriptors.compileService(descriptors(), SERVICE, Limits.DEFAULT, 16, MAX);
  }

  @Test
  void generatedAndDynamicContractsAgree() throws Exception {
    var model = TruffleDataContracts.create(null, Limits.DEFAULT, 16, MAX);
    var generated = TruffleDataContracts.rpc_truffledata$lossless$SampleRpc(model);
    var dynamic = dynamic();
    for (var rpc : List.of(generated, dynamic)) {
      assertEquals("/" + SERVICE + "/Check", rpc.path("Check"));
      assertEquals(4, rpc.methods().size());
      for (var method : rpc.methods().values()) {
        assertSame(rpc.method("Check").request(), method.request());
        assertSame(method.request(), method.response());
        assertEquals(Set.of("Collect", "Chat").contains(method.name()), method.clientStreaming());
        assertEquals(Set.of("Watch", "Chat").contains(method.name()), method.serverStreaming());
        assertTrue(
            generated
                .method(method.name())
                .request()
                .matchesDefinition(method.request().definition()));
      }
      assertThrows(ContractViolation.class, () -> rpc.method("Missing"));
      assertThrows(UnsupportedOperationException.class, () -> rpc.methods().clear());
    }
    var method = generated.method("Check");
    var access = new TruffleDataContracts.Access_truffledata$lossless$Sample(method.request());
    var row = method.request().decode(new byte[] {8, 42});
    var view = new TruffleDataContracts.View_truffledata$lossless$Sample(access, row);
    assertEquals(42, view.get_count());
    assertSame(row, method.dispatch(row, r -> r));
    var unrelated = dynamic.method("Check").request().decode(new byte[0]);
    assertThrows(ContractViolation.class, () -> method.dispatch(unrelated, r -> row));
    assertThrows(ContractViolation.class, () -> method.dispatch(row, r -> unrelated));
    assertThrows(ContractViolation.class, () -> new RpcPlan(SERVICE, List.of(method, method)));
  }

  @Test
  void typedViewsFollowNestedPlansAndExposeIndexedElements() {
    var model = TruffleDataContracts.create(null, Limits.DEFAULT, 16, MAX);
    var plan = model.type("truffledata.lossless.Sample");
    var access = new TruffleDataContracts.Access_truffledata$lossless$Sample(plan);
    byte[] wire =
        plan.encode(
            plan.parseText(
                "child { a: 7 child { a: 8 } } children { key: 'id' value { b: 'value' } }"
                    + " numbers: [-1,42] blob: '\\377' blobs: ['abc','\\377']"
                    + " f: 1.5 d: 2.25 flag: true statuses: [READY,ZERO]"));
    for (ProtoAccess row : List.of(plan.decode(wire), access.decode(wire), plan.decodeSlab(wire))) {
      var view = new TruffleDataContracts.View_truffledata$lossless$Sample(access, row);
      var child = Objects.requireNonNull(view.view_child());
      assertEquals(7, child.get_a());
      assertEquals(8, Objects.requireNonNull(child.view_child()).get_a());
      assertNull(view.view_selected_child());
      assertEquals(1, view.size_children());
      var entry = view.view_children(0);
      assertEquals("id", entry.get_key());
      assertEquals("value", Objects.requireNonNull(entry.view_value()).get_b());
      assertEquals(2, view.size_numbers());
      assertEquals(-1, view.get_numbers(0));
      assertEquals(42, view.get_numbers(1));
      assertEquals(1, view.get_statuses(0));
      assertEquals(255, view.get_blob(0));
      assertEquals(2, view.size_blobs());
      assertEquals(3, view.size_blobs(0));
      assertEquals(255, view.get_blobs(1, 0));
      assertEquals(1.5, view.get_f());
      assertEquals(2.25, view.get_d());
      assertTrue(view.get_flag());
      assertThrows(IndexOutOfBoundsException.class, () -> view.get_numbers(-1));
      assertThrows(IndexOutOfBoundsException.class, () -> view.view_children(1));
    }
    // A root adapter cannot substitute a child from a different model with the same schema.
    var other = TruffleDataContracts.create(null, Limits.DEFAULT, 16, MAX);
    var foreign = other.type("truffledata.lossless.Sample.Child").decode(new byte[0]);
    var adapter =
        new ProtoAccess() {
          public ProtoPlan plan() {
            return plan;
          }

          public boolean has(int ordinal) {
            return true;
          }

          public Object get(int ordinal) {
            assertEquals(7, ordinal, "primitive reads must avoid boxed access");
            return foreign;
          }

          public double getDouble(int ordinal) {
            assertEquals(12, ordinal);
            return 2.25;
          }

          public boolean getBoolean(int ordinal) {
            assertEquals(13, ordinal);
            return true;
          }
        };
    var view = new TruffleDataContracts.View_truffledata$lossless$Sample(access, adapter);
    assertEquals(2.25, view.get_d());
    assertTrue(view.get_flag());
    assertThrows(ContractViolation.class, view::view_child);
  }

  @Test
  void rejectsMissingImportsAndUnknownServices() throws Exception {
    var type = DescriptorProto.newBuilder().setName("Item");
    var data =
        FileDescriptorProto.newBuilder()
            .setName("types.proto")
            .setPackage("a")
            .addMessageType(type);
    var api =
        FileDescriptorProto.newBuilder()
            .setName("rpc.proto")
            .setPackage("b")
            .addService(
                ServiceDescriptorProto.newBuilder()
                    .setName("Service")
                    .addMethod(
                        MethodDescriptorProto.newBuilder()
                            .setName("Call")
                            .setInputType(".a.Item")
                            .setOutputType(".a.Item")));
    var set = FileDescriptorSet.newBuilder().addFile(data).addFile(api);
    assertThrows(
        ContractViolation.class,
        () ->
            ProtoDescriptors.compileService(
                set.build().toByteArray(), "b.Service", Limits.DEFAULT, 8, MAX));
    set.setFile(1, api.addDependency("types.proto"));
    byte[] wire = set.build().toByteArray();
    assertEquals(
        "a.Item",
        ProtoDescriptors.compileService(wire, "b.Service", Limits.DEFAULT, 8, MAX)
            .method("Call")
            .request()
            .name());
    assertThrows(
        ContractViolation.class,
        () -> ProtoDescriptors.compileService(wire, "b.Other", Limits.DEFAULT, 8, MAX));
    assertThrows(
        ContractViolation.class,
        () ->
            ProtoDescriptors.compileService(
                wire, "b.Service", Limits.DEFAULT, 8, wire.length - 1));
    var request =
        CodeGeneratorRequest.newBuilder()
            .addAllProtoFile(set.getFileList())
            .addFileToGenerate("rpc.proto");
    assertEquals(1, ContractPlugin.generate(request.build()).getFileCount());
    var files =
        ContractPlugin.generate(request.setParameter("languages=java+typescript+python").build())
            .getFileList();
    assertEquals(3, files.size());
    assertTrue(files.get(0).getContent().contains("rpc_Call(request: Row_a__Item): Reply_a__Item"));
    assertTrue(
        files
            .get(1)
            .getContent()
            .contains("def rpc_Call(self, request: Row_a__Item) -> Reply_a__Item"));
    assertTrue(files.get(1).getContent().startsWith("from typing import Protocol, TypedDict\n"));
    assertTrue(files.get(2).getContent().contains("rpc_b$Service"));
  }

  @Test
  void guestRecordsAndDictionariesBecomeOwnedReplies() throws Exception {
    var method = dynamic().method("Check");
    var plan = method.request();
    var request = plan.newBuilder().set(0, 41L).build();
    for (String lang : List.of("js", "python")) {
      ProtoAccess reply;
      try (Context context = Context.newBuilder(lang).allowHostAccess(HostAccess.NONE).build()) {
        var handler =
            context.eval(
                lang,
                lang.equals("js")
                    ? "r => ({count:r.count+1, text:'ok', child:{a:7}, numbers:[-1,2],"
                          + " blob:[0,255], children:[{key:'k',value:{a:9}}],"
                          + " u64:18446744073709551615n})"
                    : "lambda r: {'count':r[0]+1, 'text':'ok', 'child':{'a':7}, 'numbers':[-1,2],"
                          + " 'blob':[0,255], 'children':[{'key':'k','value':{'a':9}}],"
                          + " 'u64':18446744073709551615}");
        reply =
            method.dispatch(
                request,
                r ->
                    RpcReply.snapshot(
                        method.response(),
                        handler.execute(dev.elide.truffledata.truffle.TruffleData.guest(r))));
      }
      var result = plan.decode(plan.encode(reply));
      assertEquals(42, result.getLong(0));
      assertEquals(7, ((ProtoAccess) result.get(7)).getLong(0));
      assertEquals("ok", result.get(14));
      assertEquals(255L, ((OwnedArray) result.get(2)).get(1));
      assertEquals(2, result.getSize(8));
      assertEquals(1, result.getSize(6));
      assertEquals("18446744073709551615", ((ExactNumber) result.get(5)).decimal().toPlainString());
    }
  }

  @Test
  void invalidRepliesFailClosed() throws Exception {
    var plan = dynamic().method("Check").response();
    try (var context = Context.create("js")) {
      for (String text :
          List.of(
              "({unknown:1})",
              "({count:2147483648})",
              "({count:1.1})",
              "({text:null})",
              "({blob:[256]})",
              "({selected:0,selected_child:{}})",
              "({numbers:new Array(300000)})",
              "({children:[{key:'x'},{key:'x'}]})",
              "(()=>{let a={};a.child=a;return a})()")) {
        var value = context.eval("js", text);
        assertThrows(ContractViolation.class, () -> RpcReply.snapshot(plan, value), text);
      }
    }
  }
}
