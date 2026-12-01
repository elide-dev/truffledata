#!/usr/bin/env python3
"""Emit typed JSON plan descriptors from closed draft 2020-12 record schemas."""

import argparse
import json
import sys
from pathlib import Path


def unique_pairs(pairs):
    result = {}
    for key, value in pairs:
        if key in result:
            raise ValueError(f"duplicate schema keyword or property {key!r}")
        result[key] = value
    return result


def require(condition, where, message):
    if not condition:
        raise ValueError(f"{where}: {message}")


def invalid_constant(token):
    raise ValueError(f"invalid JSON token {token}")


class Generator:
    def __init__(self, document):
        self.document = document
        self.records = {}
        self.active = set()
        self.parents = []
        self.heights = {}
        self.name_bytes = 0

    def field(self, node, path, name, optional, depth, element=False):
        require(isinstance(node, dict), path, "expected a schema object")
        if "$ref" in node:
            ref = node["$ref"]
            require(
                set(node) == {"$ref"} and isinstance(ref, str),
                path,
                "expected a standalone local $ref",
            )
            prefix = "#/$defs/"
            defs = self.document.get("$defs", {})
            require(
                ref.startswith(prefix) and ref[len(prefix) :] in defs,
                path,
                "unknown local definition",
            )
            key = ref[len(prefix) :]
            require(
                all(c.isalnum() or c in "_-." for c in key),
                path,
                "expected a simple definition name",
            )
            require(ref not in self.active, path, "recursive reference")
            self.active.add(ref)
            try:
                return self.field(defs[key], ref, name, optional, depth, element)
            finally:
                self.active.remove(ref)

        kind = node.get("type")
        nullable = isinstance(kind, list)
        if nullable:
            require(
                len(kind) == 2 and kind.count("null") == 1 and not element,
                path,
                "expected a single non-null type and null for a record field",
            )
            kind = next(t for t in kind if t != "null")
        kinds = {
            "object": "RECORD",
            "array": "ARRAY",
            "integer": "INT64",
            "number": "FLOAT64",
            "boolean": "BOOLEAN",
            "string": "STRING",
        }
        require(isinstance(kind, str) and kind in kinds, path, "unsupported type")
        annotations = {"title", "description", "$comment"}
        require(
            all(isinstance(node[k], str) for k in annotations & node.keys()),
            path,
            "expected string annotations",
        )
        keys = {"type"} | annotations
        if path == "#":
            keys.update(("$schema", "$defs"))
        constraints = "Constraints.NONE"
        if kind == "object":
            keys.update(("properties", "required", "additionalProperties"))
            record = self.record(node, path, depth)
            constraints += f'.withRecordType("R{record}")'
        elif kind == "array":
            keys.add("items")
            require(not element, path, "nested arrays are unsupported")
            child = self.field(node.get("items"), path + "/items", "", False, depth, True)
            constraints += f".withElement({child})"
        elif kind in ("integer", "string"):
            integer = kind == "integer"
            lower, upper = ("minimum", "maximum") if integer else ("minLength", "maxLength")
            keys.update((lower, upper))
            if lower in node or upper in node:
                lo, hi = (-(2**63), 2**63 - 1) if integer else (0, 2**31 - 1)
                a, b = node.get(lower, lo), node.get(upper, hi)
                require(
                    type(a) is int and type(b) is int and lo <= a <= b <= hi,
                    path,
                    "bounds exceed the typed representation or are reversed",
                )
                if integer:
                    constraints += f".withIntegerRange(new Constraints.IntegerRange({a}L, {b}L))"
                else:
                    constraints += f".withLength(new Constraints.Length({a}, {b}, Constraints.LengthUnit.CODE_POINTS))"
        unknown = sorted(node.keys() - keys)
        require(not unknown, path, f"unsupported keywords {unknown}")
        return (
            f"new Field({json.dumps(name)}, Field.Kind.{kinds[kind]}, "
            f"{str(nullable).lower()}, {str(optional).lower()}, {constraints})"
        )

    def record(self, node, path, depth):
        require(depth <= 32, path, "record depth exceeds 32")
        if path in self.records:
            height = self.heights[path]
            require(depth + height - 1 <= 32, path, "record depth exceeds 32")
            self.extend_parent(height)
            return self.records[path][0]
        properties = node.get("properties", {})
        required = node.get("required", [])
        require(
            node.get("additionalProperties") is False,
            path,
            "typed objects require additionalProperties: false",
        )
        require(
            isinstance(properties, dict) and len(properties) <= 64,
            path,
            "expected at most 64 properties",
        )
        require(
            isinstance(required, list)
            and all(isinstance(k, str) and k in properties for k in required)
            and len(set(required)) == len(required),
            path,
            "invalid required properties",
        )
        index = len(self.records)
        require(index < 65536, path, "record limit")
        fields = []
        self.records[path] = (index, fields)
        self.heights[path] = 1
        self.parents.append(path)
        for name, child in properties.items():
            self.name_bytes += len(name.encode("utf-8"))
            require(self.name_bytes <= 1 << 20, path, "field name byte limit")
            token = name.replace("~", "~0").replace("/", "~1")
            fields.append(
                self.field(
                    child, path + "/properties/" + token, name, name not in required, depth + 1
                )
            )
        self.parents.pop()
        self.extend_parent(self.heights[path])
        return index

    def extend_parent(self, child_height):
        if self.parents:
            parent = self.parents[-1]
            self.heights[parent] = max(self.heights[parent], child_height + 1)

    def generate(self, package, cls, plan_type="dev.elide.truffledata.json.JsonStaticPlan"):
        simple = plan_type.rsplit(".", 1)[1]
        root = self.document
        require(
            isinstance(root, dict) and root.get("type") == "object", "#", "expected an object root"
        )
        dialect = "https://json-schema.org/draft/2020-12/schema"
        require(root.get("$schema", dialect) == dialect, "#", "unsupported JSON Schema dialect")
        require(isinstance(root.get("$defs", {}), dict), "#", "expected a definitions object")
        self.field(root, "#", "", False, 1)
        methods = []
        entries = []
        for index, fields in self.records.values():
            methods.append(
                f'  static Schema r{index}() {{ return new Schema("R{index}", List.of('
                + ",\n      ".join(fields)
                + ")); }"
            )
            if index:
                entries.append(f'Map.entry("R{index}", r{index}())')
        return (
            f"package {package};\nimport dev.elide.truffledata.*;\n"
            f"import {plan_type};\nimport java.util.*;\n"
            f"final class {cls} {{\n"
            + "\n".join(methods)
            + f"\n  static {simple} create() {{ return new {simple}(r0(), Map.ofEntries("
            + ", ".join(entries)
            + ")); }\n}\n"
        )


if __name__ == "__main__":
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("source", type=Path)
    parser.add_argument("package")
    parser.add_argument("cls")
    parser.add_argument("output", type=Path)
    parser.add_argument("--plan-type", default="dev.elide.truffledata.json.JsonStaticPlan")
    args = parser.parse_args()
    try:
        document = json.loads(
            args.source.read_text(encoding="utf-8"),
            object_pairs_hook=unique_pairs,
            parse_constant=invalid_constant,
        )
        args.output.write_text(
            Generator(document).generate(args.package, args.cls, args.plan_type), encoding="utf-8"
        )
    except (ValueError, RecursionError) as error:
        sys.exit(f"{args.source}: {error}")
