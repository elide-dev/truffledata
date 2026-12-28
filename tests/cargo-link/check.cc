#include <stdint.h>
#include <string.h>

extern "C" bool check_fingerprints();
extern "C" int32_t td_arrow_decode(const uint8_t *, uint64_t, uint8_t *, uint64_t);
extern "C" int32_t td_arrow_encode(const uint8_t *, uint64_t, const uint8_t *,
                                    uint64_t, uint8_t *, uint64_t, uint32_t);

// Resolve both codec symbols from the host archive. The directory and Int64
// payload are little-endian on all supported host targets.
static bool arrow_roundtrip() {
  const uint8_t input[9] = {'x', 42};
  const uint32_t column[] = {1, 1, 1, 0, 0, 1, UINT32_MAX, UINT32_MAX, 1, 8};
  uint8_t stream[1024] = {};
  const int32_t size = td_arrow_encode(
      input, sizeof(input), reinterpret_cast<const uint8_t *>(column),
      sizeof(column), stream, sizeof(stream), 0);
  if (size <= 0 || size > static_cast<int32_t>(sizeof(stream))) return false;
  uint8_t directory[sizeof(column)] = {};
  if (td_arrow_decode(stream, size, directory, sizeof(directory)) !=
      static_cast<int32_t>(sizeof(directory))) return false;
  uint8_t copy[sizeof(stream)] = {};
  return td_arrow_encode(stream, size, directory, sizeof(directory), copy,
                         sizeof(copy), 1) == size &&
         memcmp(stream, copy, size) == 0;
}

int main() { return check_fingerprints() && arrow_roundtrip() ? 0 : 1; }
