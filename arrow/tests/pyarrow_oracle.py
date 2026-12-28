"""Optional independent Arrow C++ interoperability test. Pass the Cargo roundtrip binary."""
import random
import struct
import subprocess
import sys

import pyarrow as pa


def verify(batch):
    source = pa.BufferOutputStream()
    with pa.ipc.new_stream(source, batch.schema) as writer:
        writer.write_batch(batch)
    wire = subprocess.check_output([sys.argv[1]], input=source.getvalue().to_pybytes())
    with pa.ipc.open_stream(wire) as reader:
        actual, = reader
        actual.validate(full=True)
        if not actual.equals(batch, check_metadata=True):
            raise ValueError(f"Round trip differs for {batch.schema} at {batch.num_rows} rows")


def main():
    rng = random.Random(13579)
    verify(pa.record_batch([], names=[]))
    verify(pa.record_batch([pa.array([None], type=pa.int64())] * 256, names=[''] * 256))
    cases = 2
    # Adjacent nulls can hide two parts of a character around an empty live string.
    for split in (1, 2, 3):
        values = pa.Array.from_buffers(pa.utf8(), 3, [
            pa.py_buffer(b'\x02'), pa.py_buffer(struct.pack('<4i', 0, split, split, 4)),
            pa.py_buffer('🔥'.encode()),
        ])
        values.validate(full=True)
        verify(pa.record_batch([values], names=['s']))
        cases += 1
    columns = [
        ("id", pa.int64(), lambda: rng.randint(-(2**63), 2**63 - 1)),
        ("ratio", pa.float64(), lambda: rng.uniform(-1e20, 1e20)),
        ("👍", pa.bool_(), lambda: bool(rng.getrandbits(1))),
        ("dv", pa.utf8(), lambda: rng.choice(['', 'Ω✓', '😀æ\0', 'a' * 65, 'b' * 128, 'č' * 31])),
        ("dv", pa.binary(), lambda: rng.randbytes(rng.randrange(18))),
    ]
    for n in [0, 1, 2, 7, 8, 9, 15, 16, 17, 31, 32, 33, 63, 64, 65, 127, 128, 129, 1024, 65536]:
        for nullable, nulls in [(False, 0), (True, 0), (True, .3), (True, 1)]:
            fields = []
            arrays = []
            for name, dtype, create in columns:
                fields.append(pa.field(name, dtype, nullable))
                values = [None if rng.random() < nulls else create() for _ in range(n + 2)]
                arrays.append(pa.array(values, type=dtype))
            # Exercise slices beginning at a non-byte-aligned bitmap position.
            verify(pa.record_batch(arrays, schema=pa.schema(fields)).slice(1, n))
            cases += 1
    print(f"PyArrow {pa.__version__} passed {cases} differential cases")


if __name__ == '__main__':
    main()
