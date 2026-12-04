// Exercise the same YAML lifecycle through the isolated published archive and the shipped dylib.
#include "yaml/native/api.h"
#ifndef STATIC_ONLY
#include <dlfcn.h>
#endif
#include <stdint.h>
#include <stdio.h>
#include <string.h>

#define CHECK(x) do { \
  if (!(x)) { fprintf(stderr, "check failed at line %d: %s\n", __LINE__, #x); goto cleanup; } \
} while (0)

#define YAML_FUNCTIONS(X) \
  X(fingerprint) \
  X(release) \
  X(session_create) \
  X(session_decode) \
  X(session_retain) \
  X(session_reset) \
  X(session_release) \
  X(stream_create) \
  X(stream_feed) \
  X(stream_finish) \
  X(stream_next) \
  X(stream_release)

struct yaml_api {
#define DECLARE(name) __typeof__(&td_yaml_##name) name;
  YAML_FUNCTIONS(DECLARE)
#undef DECLARE
};

static const struct yaml_api linked = {
#define LINK(name) .name = td_yaml_##name,
  YAML_FUNCTIONS(LINK)
#undef LINK
};

// C projection of the published td_tape_view (tape/native/ctape.h); no C++ dependency in this consumer.
struct tape_view {
  uint32_t version, flags;
  const uint64_t *words;
  uint64_t word_count;
  const uint8_t *pool;
  uint64_t pool_bytes;
  const uint8_t *input;
  uint64_t input_bytes;
  const uint64_t *directory;
  uint64_t directory_count;
  const uint32_t *meta;
  uint64_t meta_count;
};
_Static_assert(sizeof(struct tape_view) == 88, "published tape view ABI");

static uint32_t kind(uint64_t word) { return (uint32_t)(word >> 60); }
static uint32_t field(uint64_t word) { return (uint32_t)(word >> 32) & 0xffffffu; }
static uint64_t next(const struct tape_view *v, uint64_t index) {
  uint64_t word = v->words[index];
  return kind(word) == 8 || kind(word) == 9 ? (uint32_t)word : index + 1 + ((word >> 59) & 1);
}

static int view_of(const struct YamlResult *r, struct tape_view *v) {
  if (r->view == NULL || r->yaml_meta == NULL) return 0;
  memcpy(v, r->view, sizeof(*v));
  return v->version == 1 && (v->flags & 8) && v->words != NULL && v->word_count > 0 &&
         v->meta == r->yaml_meta && v->meta_count == v->word_count;
}

static int text_is(const struct tape_view *v, uint64_t index, const char *expected) {
  if (index >= v->word_count) return 0;
  uint64_t word = v->words[index];
  if (kind(word) != 7) return 0;
  uint64_t offset = (uint32_t)word, length = field(word);
  const uint8_t *base = (word & (UINT64_C(1) << 58)) ? v->pool : v->input;
  uint64_t capacity = (word & (UINT64_C(1) << 58)) ? v->pool_bytes : v->input_bytes;
  return base != NULL && length == strlen(expected) && offset <= capacity && length <= capacity - offset &&
         memcmp(base + offset, expected, length) == 0;
}

static int fixture_is(const struct YamlResult *r) {
  struct tape_view v;
  if (!view_of(r, &v) || kind(v.words[0]) != 9 || field(v.words[0]) != 3 ||
      (uint32_t)v.words[0] != v.word_count || !(r->document_flags & TD_YAML_DOC_PRESENT)) return 0;
  uint64_t i = 2;
  if (!text_is(&v, i, "name")) return 0;
  i = next(&v, i);
  if (!text_is(&v, i, "td")) return 0;
  i = next(&v, i);
  if (!text_is(&v, i, "items")) return 0;
  uint64_t array = next(&v, i);
  if (array + 2 >= v.word_count || kind(v.words[array]) != 8 || field(v.words[array]) != 4) return 0;
  i = array + 2;
  if (i + 1 >= v.word_count || kind(v.words[i]) != 3 || v.words[i + 1] != 1) return 0;
  i = next(&v, i);
  if (i + 1 >= v.word_count || kind(v.words[i]) != 5) return 0;
  double number;
  memcpy(&number, &v.words[i + 1], sizeof(number));
  if (number != 2.5) return 0;
  i = next(&v, i);
  if (i >= v.word_count || kind(v.words[i]) != 2) return 0;
  i = next(&v, i);
  if (i >= v.word_count || kind(v.words[i]) != 0) return 0;
  i = next(&v, i);
  if (i != (uint32_t)v.words[array] || !text_is(&v, i, "alias")) return 0;
  i = next(&v, i);
  if (i >= v.word_count || kind(v.words[i]) != 10 || (uint32_t)v.words[i] != array ||
      next(&v, i) != v.word_count) return 0;
  return r->anchor_count == 1 && r->anchors != NULL && r->strings != NULL &&
         r->anchors[0].node == array && r->anchors[0].length == 1 &&
         r->anchors[0].offset < r->strings_length && r->strings[r->anchors[0].offset] == 'a';
}

static int stream_value_is(const struct YamlResult *r, int document) {
  struct tape_view v;
  if (!view_of(r, &v) || !(r->document_flags & TD_YAML_DOC_PRESENT)) return 0;
  if (document == 0) return text_is(&v, 0, "a") && next(&v, 0) == v.word_count;
  return kind(v.words[0]) == 8 && field(v.words[0]) == 1 &&
         (uint32_t)v.words[0] == v.word_count && text_is(&v, 2, "b") && next(&v, 2) == v.word_count;
}

static int nothing_published(const struct YamlResult *r) {
  return !r->owner && !r->view && !r->yaml_meta && !r->source && !r->anchors && !r->tags && !r->directives;
}

static int released(const struct YamlResult *r) {
  return nothing_published(r) && !r->strings && !r->index_retained_bytes && !r->index_peak_bytes &&
         !r->control_bytes && !r->padded_input_bytes && !r->source_length && !r->anchor_count;
}

static int32_t decode(const struct yaml_api *api, struct YamlSession *session, const char *text,
                      struct YamlResult *result) {
  memset(result, 0, sizeof(*result));
  return api->session_decode(session, (const uint8_t *)text, strlen(text), 0, NULL, 0, result);
}

static int exercise(const struct yaml_api *api, const char *route) {
  int failed = 1;
  struct YamlSession *session = NULL;
  struct YamlStream *stream = NULL;
  struct YamlResult result = {0}, kept = {0}, stream_kept = {0}, empty = {0};
  CHECK(strcmp((const char *)api->fingerprint(), TRUFFLEDATA_YAML_SEAM_ABI) == 0);
  struct YamlOptionsStruct options;
  memset(&options, 0, sizeof(options));
  options.max_input_bytes = 1u << 20;
  options.max_index_bytes = 1u << 20;
  options.max_nodes = 1u << 16;
  options.max_text_bytes = 1u << 20;
  options.max_aliases = 64;
  options.max_alias_expansion = 1u << 16;
  options.max_depth = 64;
  session = api->session_create(&options);
  CHECK(session != NULL);

  CHECK(decode(api, session, "", &result) == TD_YAML_OK);
  struct tape_view view;
  CHECK(view_of(&result, &view) && kind(view.words[0]) == 0 && view.word_count == 1);
  CHECK(!(result.document_flags & TD_YAML_DOC_PRESENT));
  CHECK(decode(api, session, "name: td\nitems: &a [1, 2.5, true, ~]\nalias: *a\n", &result) == TD_YAML_OK);
  CHECK(result.owner == NULL && fixture_is(&result));
  CHECK(result.control_bytes > 0 && result.index_retained_bytes > 0 &&
        result.index_peak_bytes >= result.index_retained_bytes);
  CHECK(view_of(&result, &view));
  const uint64_t *borrowed_words = view.words;
  CHECK(api->session_retain(session, &kept) == TD_YAML_OK);
  CHECK(kept.owner != NULL && fixture_is(&kept) && kept.index_retained_bytes > 0 && kept.control_bytes > 0);
  CHECK(view_of(&kept, &view) && view.words == borrowed_words);
  api->session_reset(session);
  CHECK(api->session_retain(session, &empty) == TD_YAML_ARGUMENT && nothing_published(&empty));
  CHECK(fixture_is(&kept));

  // Errors publish no document; a successful decode immediately afterwards must still work.
  CHECK(decode(api, session, "key: [unterminated\n", &result) == TD_YAML_SYNTAX);
  CHECK(nothing_published(&result) && result.error_line >= 1 && result.error_column >= 1 &&
        result.error_message_length > 0);
  CHECK(api->session_retain(session, &empty) == TD_YAML_ARGUMENT && nothing_published(&empty));
  CHECK(decode(api, session, "reused", &result) == TD_YAML_OK);
  CHECK(view_of(&result, &view) && text_is(&view, 0, "reused"));
  CHECK(decode(api, session, "--- 1\n--- 2\n", &result) == TD_YAML_MULTIPLE_DOCUMENTS);
  CHECK(nothing_published(&result));
  CHECK(decode(api, session, "[true]", &result) == TD_YAML_OK);
  CHECK(view_of(&result, &view) && kind(view.words[0]) == 8 && field(view.words[0]) == 1 &&
        view.word_count == 3 && kind(view.words[2]) == 2);
  CHECK(fixture_is(&kept));

  // Stream values and exhaustion are checked, not merely the number of successful decodes.
  stream = api->stream_create(session, 1u << 16, 1u << 16);
  CHECK(stream != NULL);
  memset(&result, 0, sizeof(result));
  CHECK(api->stream_next(stream, 0, &result) == TD_YAML_STREAM_EMPTY && nothing_published(&result));
  const char documents[] = "--- a\n--- [b]\n";
  CHECK(api->stream_feed(stream, (const uint8_t *)documents, sizeof(documents) - 1) == sizeof(documents) - 1);
  api->stream_finish(stream);
  for (int document = 0; document < 2; ++document) {
    memset(&result, 0, sizeof(result));
    CHECK(api->stream_next(stream, 0, &result) == TD_YAML_OK);
    CHECK(result.owner == NULL && stream_value_is(&result, document));
  }
  CHECK(api->session_retain(session, &stream_kept) == TD_YAML_OK && stream_kept.owner != NULL);
  CHECK(stream_value_is(&stream_kept, 1));
  memset(&result, 0, sizeof(result));
  CHECK(api->stream_next(stream, 0, &result) == TD_YAML_STREAM_EMPTY && nothing_published(&result));
  api->stream_release(stream);
  stream = NULL;
  api->session_release(session);
  session = NULL;

  // Both retained owners must remain readable after the stream and session have been destroyed.
  CHECK(fixture_is(&kept) && stream_value_is(&stream_kept, 1));
  api->release(&kept);
  api->release(&stream_kept);
  CHECK(released(&kept) && released(&stream_kept));
  api->release(&kept);
  CHECK(released(&kept));
  printf("td_yaml: %s lifecycle passed\n", route);
  failed = 0;

cleanup:
  if (stream != NULL) api->stream_release(stream);
  if (session != NULL) api->session_release(session);
  api->release(&kept);
  api->release(&stream_kept);
  if (failed) fprintf(stderr, "td_yaml: %s lifecycle failed\n", route);
  return failed;
}

int main(int argc, char **argv) {
  int failed = 1;
#ifndef STATIC_ONLY
  void *library = NULL;
  CHECK(argc == 2);
#else
  (void)argc;
  (void)argv;
#endif
  CHECK(exercise(&linked, "isolated archive") == 0);
#ifndef STATIC_ONLY
  library = dlopen(argv[1], RTLD_NOW | RTLD_LOCAL);
  if (library == NULL) {
    fprintf(stderr, "dlopen %s: %s\n", argv[1], dlerror());
    goto cleanup;
  }
  struct yaml_api shared;
#define LOAD(name) do { \
  dlerror(); \
  shared.name = (__typeof__(shared.name))dlsym(library, "td_yaml_" #name); \
  const char *error = dlerror(); \
  if (error != NULL || shared.name == NULL) { \
    fprintf(stderr, "dlsym td_yaml_%s: %s\n", #name, error ? error : "null symbol"); \
    goto cleanup; \
  } \
} while (0);
  YAML_FUNCTIONS(LOAD)
#undef LOAD
  CHECK(exercise(&shared, "shared library") == 0);
  int closed = dlclose(library);
  library = NULL;
  CHECK(closed == 0);
#endif
  printf("td_yaml: isolated archive reports %s\n", (const char *)linked.fingerprint());
  failed = 0;

cleanup:
#ifndef STATIC_ONLY
  if (library != NULL) dlclose(library);
#endif
  return failed;
}
