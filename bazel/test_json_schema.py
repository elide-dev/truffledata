#!/usr/bin/env python3
import json
import unittest
from json_schema import Generator, unique_pairs


def record(**properties):
    return {"type": "object", "properties": properties, "additionalProperties": False}


class CompilerTest(unittest.TestCase):
    def generate(self, schema):
        return Generator(schema).generate("example", "Layout")

    def test_rejects_unrepresentable_contracts(self):
        ref = {"$ref": "#/$defs/node"}
        for schema in [
            {"type": "object"},
            {**record(), "required": ["unknown"]},
            {**record(x={"type": "integer"}), "required": ["x", "x"]},
            record(x={"type": "string", "pattern": "x"}),
            record(x={"type": "integer", "maximum": 2**63}),
            record(x={"type": "array", "items": {"type": ["null", "integer"]}}),
            record(x=ref),
            {**record(x=ref), "$defs": {"node": record(child=ref)}},
            {**record(), "$schema": "draft-07"},
            record(**{str(i): {"type": "boolean"} for i in range(65)}),
        ]:
            with self.subTest(schema=schema), self.assertRaises(ValueError):
                self.generate(schema)

    def test_shared_definition_and_unusual_keys(self):
        ref = {"$ref": "#/$defs/name"}
        schema = {**record(**{'q"\\😀': ref, "a/b~": ref}), "$defs": {"name": record()}}
        source = self.generate(schema)
        self.assertEqual(source.count("static Schema r"), 2)
        self.assertIn(json.dumps('q"\\😀'), source)

    def test_depth_includes_shared_definition(self):
        ref = {"$ref": "#/$defs/child"}
        deep = ref
        for _ in range(30):
            deep = record(x=deep)
        schema = {**record(first=ref, deep=deep), "$defs": {"child": record(x=record())}}
        with self.assertRaisesRegex(ValueError, "depth"):
            self.generate(schema)

    def test_duplicate_keywords(self):
        with self.assertRaises(ValueError):
            json.loads('{"type":"string","type":"integer"}', object_pairs_hook=unique_pairs)


if __name__ == "__main__":
    unittest.main()
