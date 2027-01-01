// Optional local differential check. See docs/V8.md for the Java classpath.
import assert from 'node:assert/strict';
import { spawnSync } from 'node:child_process';
import { delimiter } from 'node:path';
import { fileURLToPath } from 'node:url';
import { deserialize, serialize, Serializer } from 'node:v8';

let seed = 0x266000f;
function pick(n) {
  seed = (Math.imul(1664525, seed) + 1013904223) >>> 0;
  return Math.floor((seed / 2 ** 32) * n);
}

const views = [
  Int8Array, Uint8Array, Uint8ClampedArray, Int16Array, Uint16Array, Int32Array, Uint32Array,
  Float32Array, Float64Array, BigInt64Array, BigUint64Array, DataView,
];
if (globalThis.Float16Array) views.push(Float16Array);

function graph(i) {
  const bytes = Uint8Array.from({ length: 128 }, () => pick(256));
  const View = views[i % views.length];
  const view = new View(bytes.buffer, 8 * pick(8), 8);
  const shared = { text: String.fromCharCode(...Array.from({ length: pick(160) }, () => pick(65536))) };
  const sparse = Array(256);
  sparse[pick(256)] = shared;
  sparse.extra = view;
  const root = {
    shared, view, backing: bytes.buffer, sparse,
    values: [i, pick(2 ** 32), -pick(2 ** 31), pick(1000) / 7, -0, undefined, null,
      -(BigInt(pick(2 ** 32)) << BigInt(pick(256))), new Date(pick(2 ** 32)), /ab+/gi],
    map: new Map([[shared, view], [view, shared]]),
    set: new Set([shared, view]),
  };
  root.self = root;
  return root;
}

function direct(value) {
  const serializer = new Serializer();
  serializer.writeHeader();
  serializer.writeValue(value);
  return serializer.releaseBuffer();
}

const cases = [];
for (let i = 0; i < 512; ++i) {
  const original = graph(i);
  cases.push(serialize(original), direct(original));
}
const cp = process.argv[2] ?? ['bazel-bin/core/libcore.jar', 'bazel-bin/v8/libv8.jar'].join(delimiter);
const bridge = fileURLToPath(new URL('./NodeRoundTrip.java', import.meta.url));
const result = spawnSync('java', ['-cp', cp, bridge], {
  input: cases.map(bytes => bytes.toString('base64')).join('\n') + '\n',
  encoding: 'utf8', maxBuffer: 8 * 1024 * 1024,
});
if (result.error) throw result.error;
assert.equal(result.status, 0, result.stderr);
const outputs = result.stdout.trim().split(/\r?\n/);
assert.equal(outputs.length, cases.length);
for (const [i, bytes] of cases.entries()) {
  const expected = deserialize(bytes);
  const actual = deserialize(Buffer.from(outputs[i], 'base64'));
  const label = 'V8 oracle trial ' + i;
  assert.deepStrictEqual(actual, expected, label);
  assert.equal(actual.self, actual, label);
  assert.equal(actual.sparse.extra, actual.view, label);
  assert.equal(actual.sparse.find(Boolean), actual.shared, label);
  assert.equal(actual.map.get(actual.shared), actual.view, label);
  assert.equal(actual.map.get(actual.view), actual.shared, label);
  assert.ok(actual.set.has(actual.view) && actual.set.has(actual.shared), label);
  if (i % 2 === 1) {
    assert.equal(actual.view.buffer, actual.backing, label);
    assert.equal(actual.view.byteOffset, expected.view.byteOffset, label);
  }
}
console.log(process.version, cases.length, 'Node → TruffleData → Node comparisons passed');
