package dev.elide.truffledata.protobuf;

import static dev.elide.truffledata.protobuf.ContractPlugin.quote;

import com.google.protobuf.Descriptors.ServiceDescriptor;
import dev.elide.truffledata.ContractViolation;
import java.util.*;

/**
 * Generate service bindings and guest declarations from the same message graph as Java accessors.
 */
final class RpcGenerator {
  private RpcGenerator() {}

  /** Include message and map-entry types reachable from either side of an RPC, including cycles. */
  static Set<String> viewTypes(List<ServiceDescriptor> services, List<ProtoPlan.Type> types) {
    if (services.isEmpty()) return Set.of();
    var definitions = new HashMap<String, ProtoPlan.Type>();
    for (var type : types) definitions.put(type.name(), type);
    var pending = new ArrayDeque<String>();
    for (var service : services)
      for (var method : service.getMethods()) {
        pending.add(method.getInputType().getFullName());
        pending.add(method.getOutputType().getFullName());
      }
    var views = new HashSet<String>();
    while (!pending.isEmpty()) {
      String name = pending.removeFirst();
      if (!views.add(name)) continue;
      for (var field : Objects.requireNonNull(definitions.get(name), name).fields())
        if (field.kind().message()) pending.add(field.typeName());
    }
    return views;
  }

  static void java(
      StringBuilder out,
      List<ServiceDescriptor> services,
      List<ProtoPlan.Type> types,
      Set<String> views,
      GraphGenerator graph) {
    if (services.isEmpty()) return;
    for (var service : services) {
      String name = service.getFullName().replace('.', '$');
      out.append(" public static RpcPlan rpc_").append(name).append("(ProtoPlan.Model model) {\n");
      Set<String> checked = new LinkedHashSet<>();
      for (var method : service.getMethods()) {
        checked.add(method.getInputType().getFullName());
        checked.add(method.getOutputType().getFullName());
      }
      for (String endpoint : checked)
        out.append(" checkGraph(model.type(").append(quote(endpoint)).append("));\n");
      out.append(" return new RpcPlan(").append(quote(service.getFullName())).append(", List.of(");
      var signatures = new StringBuilder();
      for (var method : service.getMethods()) {
        if (method.getIndex() != 0) out.append(",");
        String input = method.getInputType().getFullName();
        String output = method.getOutputType().getFullName();
        out.append("new RpcPlan.Method(")
            .append(quote(method.getName()))
            .append(",model.type(")
            .append(quote(input))
            .append("),model.type(")
            .append(quote(output))
            .append("),")
            .append(method.isClientStreaming())
            .append(",")
            .append(method.isServerStreaming())
            .append(")");
        signatures
            .append("  ")
            .append(view(output, method.isServerStreaming()))
            .append(" rpc_")
            .append(method.getName())
            .append("(")
            .append(view(input, method.isClientStreaming()))
            .append(" request);\n");
      }
      out.append(")); }\n public interface Service_")
          .append(name)
          .append(" {\n")
          .append(signatures)
          .append(" }\n");
    }
    out.append(
        " private static Object rpcElement(Object array, int index) {"
            + " if(array instanceof OwnedArray a) return a.get(index);"
            + " if(array instanceof BorrowedArray a) return a.element(index);"
            + " throw new ContractViolation(\"Expected RPC array\"); }\n");
    for (var type : types) {
      if (!views.contains(type.name())) continue;
      String name = type.name().replace('.', '$');
      out.append(" public record View_")
          .append(name)
          .append("(Access_")
          .append(name)
          .append(" access, dev.elide.truffledata.protobuf.ProtoAccess row) {\n")
          .append(" public View_")
          .append(name)
          .append(" { access.check(row); }\n");
      boolean concrete = OwnedGenerator.supports(type) || graph.supports(type);
      for (int i = 0; i < type.fields().size(); i++) {
        var field = type.fields().get(i);
        String id = field.name();
        String result = field.repeated() ? "Object" : javaType(field);
        out.append(" public ").append(result).append(" get_").append(id).append("() {");
        // The constructor checked plan identity, and a generated record's plan is final.
        if (concrete)
          out.append(" if(row instanceof Message_").append(name)
              .append(" direct) return direct.get_").append(id).append("();");
        // ProtoPlan can load these primitives from ProtoRow's static storage. Slab and
        // borrowed receivers supply their own primitive reads, including the lease guard.
        if (result.equals("double") || result.equals("boolean"))
          out.append(" if(!(row instanceof dev.elide.truffledata.protobuf.ProtoRow)) {")
              .append(" access.check(row); return row.")
              .append(result.equals("double") ? "getDouble" : "getBoolean")
              .append("(").append(i).append("); }");
        out.append(" return access.get_").append(id).append("(row); }\n")
            .append(" public boolean has_").append(id)
            .append("() { return access.has_").append(id).append("(row); }\n");
        if (field.repeated() || field.kind() == ProtoPlan.Kind.BYTES)
          out.append(" public int size_").append(id)
              .append("() { return access.size_").append(id).append("(row); }\n");
        if (field.kind().message()) child(out, field, i);
        else if (field.repeated() || field.kind() == ProtoPlan.Kind.BYTES) element(out, field);
      }
      out.append(" }\n");
    }
  }

  private static String javaType(ProtoPlan.FieldPlan field) {
    return switch (field.kind()) {
      case BOOL -> "boolean";
      case FLOAT, DOUBLE -> "double";
      case STRING -> "String";
      case MESSAGE, GROUP, BYTES, FIXED64, UINT64 -> "Object";
      default -> "long";
    };
  }

  private static void child(StringBuilder out, ProtoPlan.FieldPlan field, int ordinal) {
    String name = field.typeName().replace('.', '$');
    String read = "get_" + field.name() + "()";
    out.append(" public ");
    if (!field.repeated()) out.append("@org.jspecify.annotations.Nullable ");
    out.append("View_").append(name).append(" view_").append(field.name())
        .append(field.repeated() ? "(int index)" : "()")
        .append(" { Object value=")
        .append(field.repeated() ? "rpcElement(" + read + ",index)" : read)
        .append(";");
    if (!field.repeated()) out.append(" if(value==Missing.INSTANCE) return null;");
    out.append(" if(!(value instanceof dev.elide.truffledata.protobuf.ProtoAccess child))")
        .append(" throw new ContractViolation(\"Expected RPC child\");")
        .append(" return new View_").append(name).append("(new Access_").append(name)
        .append("(access.plan,").append(ordinal).append("),child); }\n");
  }

  private static void element(StringBuilder out, ProtoPlan.FieldPlan field) {
    String id = field.name();
    boolean nestedBytes = field.repeated() && field.kind() == ProtoPlan.Kind.BYTES;
    String result = field.kind() == ProtoPlan.Kind.BYTES ? "long" : javaType(field);
    String cast =
        switch (result) {
          case "long" -> "(Long)";
          case "boolean" -> "(Boolean)";
          case "double" -> "(Double)";
          case "String" -> "(String)";
          default -> "";
        };
    String array = "get_" + id + "()";
    if (nestedBytes) {
      array = "rpcElement(" + array + ",index)";
      out.append(" public int size_").append(id).append("(int index) { Object value=")
          .append(array)
          .append("; return value instanceof OwnedArray a ? a.size() : ((BorrowedArray)value).size(); }\n");
    }
    out.append(" public ").append(result).append(" get_").append(id)
        .append(nestedBytes ? "(int index,int offset)" : "(int index)")
        .append(" { return ").append(cast).append("rpcElement(").append(array)
        .append(nestedBytes ? ",offset" : ",index").append("); }\n");
  }

  private static String view(String type, boolean stream) {
    String view = "View_" + type.replace('.', '$');
    return stream ? "Iterable<" + view + ">" : view;
  }

  private static String symbol(String name) {
    return name.replace(".", "__");
  }

  private static String type(ProtoPlan.FieldPlan field, boolean python, boolean reply) {
    String scalar =
        switch (field.kind()) {
          case MESSAGE, GROUP -> (reply ? "Reply_" : "Row_") + symbol(field.typeName());
          case STRING -> python ? "str" : "string";
          case BOOL -> python ? "bool" : "boolean";
          case FLOAT, DOUBLE -> python ? "float" : "number";
          case BYTES -> python ? "Sequence[int]" : "ArrayLike<number>";
          case INT64, SINT64, SFIXED64, FIXED64, UINT64 -> python ? "int" : "number | bigint";
          default -> python ? "int" : "number";
        };
    if (!field.repeated()) return scalar;
    return python ? "Sequence[" + scalar + "]" : "ArrayLike<" + scalar + ">";
  }

  private static String endpoint(String name, boolean stream, boolean python, boolean reply) {
    String type = (reply ? "Reply_" : "Row_") + symbol(name);
    if (!stream) return type;
    return python ? "Iterable[" + type + "]" : "Iterable<" + type + ">";
  }

  static String declarations(
      List<ServiceDescriptor> services, List<ProtoPlan.Type> types, boolean python) {
    var out = new StringBuilder();
    if (python) {
      var abc = new TreeSet<String>();
      var typing = new TreeSet<String>();
      if (!services.isEmpty() || !types.isEmpty()) typing.add("Protocol");
      if (!types.isEmpty()) typing.add("TypedDict");
      for (var service : services)
        for (var method : service.getMethods())
          if (method.isClientStreaming() || method.isServerStreaming()) abc.add("Iterable");
      for (var message : types) {
        if (message.fields().size() > 1) typing.add("overload");
        for (var field : message.fields()) {
          typing.add("Literal");
          if (!field.required()) typing.add("NotRequired");
          if (field.repeated() || field.kind() == ProtoPlan.Kind.BYTES) abc.add("Sequence");
        }
      }
      if (!abc.isEmpty())
        out.append("from collections.abc import ").append(String.join(", ", abc)).append("\n");
      if (!typing.isEmpty())
        out.append("from typing import ").append(String.join(", ", typing)).append("\n\n");
    } else {
      out.append("// Generated from protobuf descriptors. Field names follow the wire schema.\n");
    }
    Set<String> names = new HashSet<>();
    for (var message : types) {
      String name = symbol(message.name());
      if (!names.add(name)) throw new ContractViolation("Guest declaration name collision");
      if (python) {
        out.append("class Row_").append(name).append("(Protocol):\n");
        if (message.fields().isEmpty()) out.append("    ...\n");
        for (var field : message.fields()) {
          if (PYTHON_RESERVED.contains(field.name()) || field.name().startsWith("__")) continue;
          out.append("    @property\n    def ")
              .append(field.name())
              .append("(self) -> ")
              .append(type(field, true, false))
              .append(": ...\n");
        }
        for (int i = 0; i < message.fields().size(); i++) {
          var field = message.fields().get(i);
          if (message.fields().size() > 1) out.append("    @overload\n");
          out.append("    def __getitem__(self, index: Literal[")
              .append(i)
              .append("], /) -> ")
              .append(type(field, true, false))
              .append(": ...  # ")
              .append(field.name())
              .append("\n");
        }
        out.append("\nReply_")
            .append(name)
            .append(" = TypedDict(\"Reply_")
            .append(name)
            .append("\", {\n");
        for (var field : message.fields()) {
          String result = type(field, true, true);
          out.append("    ")
              .append(quote(field.name()))
              .append(": ")
              .append(field.required() ? result : "NotRequired[" + result + "]")
              .append(",\n");
        }
        out.append("})\n\n");
      } else {
        for (boolean reply : new boolean[] {false, true}) {
          out.append("export interface ")
              .append(reply ? "Reply_" : "Row_")
              .append(name)
              .append(" {\n");
          for (var field : message.fields()) {
            boolean optional =
                !field.required() && (reply || (!field.repeated() && field.kind().message()));
            out.append("  readonly ")
                .append(quote(field.name()))
                .append(optional ? "?: " : ": ")
                .append(type(field, false, reply))
                .append(";\n");
          }
          out.append("}\n");
        }
      }
    }
    names.clear();
    for (var service : services) {
      String name = symbol(service.getFullName());
      if (!names.add(name)) throw new ContractViolation("Guest service name collision");
      out.append(python ? "class Service_" : "export interface Service_")
          .append(name)
          .append(python ? "(Protocol):\n" : " {\n");
      if (python && service.getMethods().isEmpty()) out.append("    ...\n");
      for (var method : service.getMethods()) {
        String input =
            endpoint(
                method.getInputType().getFullName(), method.isClientStreaming(), python, false);
        String output =
            endpoint(
                method.getOutputType().getFullName(), method.isServerStreaming(), python, true);
        out.append(python ? "    def rpc_" : "  rpc_")
            .append(method.getName())
            .append(python ? "(self, request: " : "(request: ")
            .append(input)
            .append(python ? ") -> " : "): ")
            .append(output)
            .append(python ? ": ...\n" : ";\n");
      }
      out.append(python ? "\n" : "}\n");
    }
    return out.toString();
  }

  private static final Set<String> PYTHON_RESERVED =
      Set.of(
          "count",
          "index",
          "append",
          "clear",
          "copy",
          "extend",
          "insert",
          "pop",
          "remove",
          "reverse",
          "sort",
          "False",
          "None",
          "True",
          "and",
          "as",
          "assert",
          "async",
          "await",
          "break",
          "class",
          "continue",
          "def",
          "del",
          "elif",
          "else",
          "except",
          "finally",
          "for",
          "from",
          "global",
          "if",
          "import",
          "in",
          "is",
          "lambda",
          "nonlocal",
          "not",
          "or",
          "pass",
          "raise",
          "return",
          "try",
          "while",
          "with",
          "yield");
}
