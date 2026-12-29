// Exercise the same versioned ABI through the release archive and the host shared library.
#include "http/native/td_http.h"

#include <dlfcn.h>
#include <stdio.h>
#include <string.h>

typedef int32_t (*index_fn)(const uint8_t *, uint32_t, uint32_t, uint32_t *, uint32_t);

static int check_index(index_fn parse) {
  static const uint8_t request[] = "GET /x HTTP/1.1\r\nX: a\r\nx: b\r\n\r\nbody";
  static const uint32_t request_index[] = {1, 1, 0, 0, 3, 4, 6, 2, 17, 18, 20, 21, 23, 24, 26, 27};
  static const uint8_t response[] = "HTTP/1.1 204 No Content\r\n\r\n";
  static const uint32_t response_index[] = {1, 1, 204, 0, 0, 13, 23, 0};
  static const uint8_t frame[] = {0, 1, 2, 0, 1, 0x80, 0, 0, 5};
  static const uint32_t frame_index[] = {258, 0, 1, 5};
  uint32_t out[16] = {0};
  const int32_t head_length = sizeof(request) - sizeof("body");
  if (parse(request, head_length - 1, 0, out, 16) != 0 ||
      parse(request, head_length, 0, out, 15) != -3 ||
      parse(request, sizeof(request) - 1, 0, out, 16) != head_length ||
      memcmp(out, request_index, sizeof(request_index)) != 0) {
    fprintf(stderr, "HTTP request boundaries or repeated field offsets differ\n");
    return 1;
  }
  if (parse(response, sizeof(response) - 1, 1, out, 8) != sizeof(response) - 1 ||
      memcmp(out, response_index, sizeof(response_index)) != 0) {
    fprintf(stderr, "HTTP response status or reason offsets differ\n");
    return 1;
  }
  if (parse(frame, 8, 2, out, 4) != 0 || parse(frame, 9, 2, out, 4) != 9 ||
      memcmp(out, frame_index, sizeof(frame_index)) != 0) {
    fprintf(stderr, "HTTP/2 frame prefix differs\n");
    return 1;
  }
  return 0;
}

int main(int argc, char **argv) {
  if (argc != 2) {
    fprintf(stderr, "usage: %s SHARED_LIBRARY\n", argv[0]);
    return 2;
  }
  // Keep the direct call in main for the release ThinLTO witness.
  if (td_http_abi_version() != 1 || check_index(td_http_index_v1)) {
    fprintf(stderr, "HTTP archive failed ABI v1 checks\n");
    return 1;
  }
  void *library = dlopen(argv[1], RTLD_NOW | RTLD_LOCAL);
  if (!library) {
    fprintf(stderr, "dlopen %s: %s\n", argv[1], dlerror());
    return 1;
  }
  uint32_t (*version)(void) = (uint32_t (*)(void))dlsym(library, "td_http_abi_version");
  index_fn parse = (index_fn)dlsym(library, "td_http_index_v1");
  if (!version || !parse || version() != 1 || check_index(parse)) {
    fprintf(stderr, "%s failed HTTP ABI v1 checks\n", argv[1]);
    return 1;
  }
  dlclose(library);
  return 0;
}
