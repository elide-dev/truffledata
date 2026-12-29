#ifndef TRUFFLEDATA_HTTP_H
#define TRUFFLEDATA_HTTP_H

#include <stdint.h>

#ifdef __cplusplus
extern "C" {
#endif

uint32_t td_http_abi_version(void);

/* Input and output must be disjoint. No pointers survive the call.
 * Modes 0 (request) and 1 (response) take up to 16 KiB and write up to
 * 408 native-order words. The first eight are minor version, keep-alive,
 * status (zero for requests), method start/end, target or reason start/end,
 * and field count. Each field adds name start/end and value start/end.
 * All spans are half-open byte offsets. Mode 2 peeks at a nine-byte HTTP/2
 * frame prefix and writes length, type, flags, and the 31-bit stream ID.
 * Returns the indexed byte count, zero for incomplete input, -1 for syntax,
 * -2 for a head limit, or -3 for invalid arguments or insufficient space. */
int32_t td_http_index_v1(const uint8_t *bytes, uint32_t length, uint32_t mode,
                         uint32_t *out, uint32_t words);

#ifdef __cplusplus
}
#endif
#endif
