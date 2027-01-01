// Node's built-in V8 serializer, measured independently from the Java runtime.
import assert from 'node:assert/strict';
import { execFileSync } from 'node:child_process';
import { mkdirSync, writeFileSync } from 'node:fs';
import { join } from 'node:path';
import { fileURLToPath } from 'node:url';
import { deserialize, serialize } from 'node:v8';

function fixtures() {
  const record = { id: 42, name: 'Ada', active: true };
  const cycle = { ...record };
  cycle.self = cycle;
  const bytes = Buffer.alloc(4096);
  for (let i = 0; i < bytes.length; i++) bytes[i] = i & 255;
  return { text: 'plain ascii'.repeat(32), bytes, record, cycle };
}

function checkedWire(value) {
  const wire = serialize(value);
  const copy = deserialize(wire);
  assert.deepStrictEqual(copy, value);
  if (value.self === value) assert.strictEqual(copy.self, copy);
  assert.deepStrictEqual(serialize(copy), wire);
  return wire;
}

function writeFixtures(dir) {
  mkdirSync(dir, { recursive: true });
  for (const [name, value] of Object.entries(fixtures())) {
    writeFileSync(join(dir, name + '.bin'), checkedWire(value));
  }
}

// Keep the produced value observable and check it outside the timed window.
let retained;
function measure(codec, input, expected, milliseconds) {
  const start = process.hrtime.bigint();
  const deadline = start + BigInt(milliseconds) * 1_000_000n;
  let end, count = 0;
  do {
    for (let i = 0; i < 8; i++) retained = codec(input);
    count += 8;
    end = process.hrtime.bigint();
  } while (end < deadline);
  assert.deepStrictEqual(retained, expected);
  if (expected.self === expected) assert.strictEqual(retained.self, retained);
  const elapsed = Number(end - start);
  return [count, elapsed, elapsed / count];
}

function run(fork) {
  for (const [name, value] of Object.entries(fixtures())) {
    const wire = checkedWire(value);
    const operations = [
      ['encode', serialize, value, wire],
      ['decode', deserialize, wire, value],
    ];
    if (fork % 2) operations.reverse();
    for (const [op, codec, input, expected] of operations) {
      for (let i = 0; i < 4; i++) measure(codec, input, expected, 60);
      for (let round = 0; round < 8; round++) {
        const sample = measure(codec, input, expected, 80);
        console.log(['node', name, op, wire.length, fork, round, ...sample].join(','));
      }
    }
  }
}

const [mode, arg] = process.argv.slice(2);
if (mode === '--fixtures' && arg) {
  writeFixtures(arg);
} else if (mode === '--fork' && /^[012]$/.test(arg)) {
  run(Number(arg));
} else if (!mode) {
  console.log('runtime,case,op,bytes,fork,round,count,elapsed_ns,ns_per_op');
  for (let fork = 0; fork < 3; fork++) {
    const script = fileURLToPath(import.meta.url);
    process.stdout.write(execFileSync(process.execPath, [script, '--fork', String(fork)]));
  }
} else {
  throw new Error('Usage: node benchmarks/serialization/node.mjs [--fixtures DIR]');
}
