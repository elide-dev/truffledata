#include "json/native/api.h"
#include "json/native/decoder.h"
#include "json/native/session.h"
#include "json/native/status.h"
#include "json/native/stream.h"
#include "json/native/typed.h"
#include <cstddef>
#include <memory>

// The tape layer (tape/native) is shared with YAML and keeps its own C++ names for these values;
// each must equal the json.seam declaration the C ABI publishes it as.
namespace tape = truffledata::tape;
static_assert(TD_TAPE_VIEW_VERSION == TRUFFLEDATA_JSON_TAPE_VIEW_VERSION
              && TD_TAPE_NONFINITE == TRUFFLEDATA_JSON_TAPE_FLAGS_NONFINITE
              && TD_TAPE_HAS_META == TRUFFLEDATA_JSON_TAPE_FLAGS_HAS_META
              && TD_TAPE_NO_DIRECTORIES == TRUFFLEDATA_JSON_TAPE_FLAGS_NO_DIRECTORIES
              && TD_TAPE_YAML == TRUFFLEDATA_JSON_TAPE_FLAGS_YAML,
              "tape/native/ctape.h and json.seam TapeView agree");
static_assert(uint32_t(tape::scalar_kind::boolean) == TRUFFLEDATA_JSON_FIELD_KIND_BOOLEAN
              && uint32_t(tape::scalar_kind::int64) == TRUFFLEDATA_JSON_FIELD_KIND_INT64
              && uint32_t(tape::scalar_kind::uint64) == TRUFFLEDATA_JSON_FIELD_KIND_UINT64
              && uint32_t(tape::scalar_kind::float64) == TRUFFLEDATA_JSON_FIELD_KIND_FLOAT64
              && uint32_t(tape::scalar_kind::string) == TRUFFLEDATA_JSON_FIELD_KIND_STRING
              && uint32_t(tape::scalar_kind::record) == TRUFFLEDATA_JSON_FIELD_KIND_RECORD
              && tape::max_plan_depth == TRUFFLEDATA_JSON_MAX_PLAN_DEPTH
              && tape::no_child == TRUFFLEDATA_JSON_NO_CHILD,
              "tape/native/typed_plan.h and json.seam FieldKind/MAX_PLAN_DEPTH/NO_CHILD agree");
static_assert(sizeof(TapeView) == sizeof(td_tape_view) && offsetof(TapeView, words) == offsetof(td_tape_view, words)
              && offsetof(TapeView, pool) == offsetof(td_tape_view, pool)
              && offsetof(TapeView, input) == offsetof(td_tape_view, input)
              && offsetof(TapeView, directory) == offsetof(td_tape_view, directory)
              && offsetof(TapeView, meta) == offsetof(td_tape_view, meta)
              && offsetof(TapeView, meta_count) == offsetof(td_tape_view, meta_count),
              "json.seam TapeView mirrors td_tape_view");

namespace {
// Owner of a td_json_decode result; retained session results are the other result_owner.
struct handle final : truffledata::json::result_owner {
  truffledata::json::document document;
  td_tape_view view;
  handle(std::string_view input, myna::value_limits values,
         truffledata::tape::storage_limits storage)
      : document(input, values, storage), view(document.view()) {}
  handle(const char* data, size_t length, size_t capacity, myna::value_limits values,
         truffledata::tape::storage_limits storage)
      : document(data, length, capacity, values, storage), view(document.view()) {}
  void destroy() noexcept override { delete this; }
};
int32_t publish(std::unique_ptr<handle> owned, JsonResult& result) {
  auto stats = owned->document.allocations();
  // Publish only after parsing and validation have completed successfully.
  result = {static_cast<truffledata::json::result_owner*>(owned.get()), &owned->view, stats.copied_input_bytes,
            stats.padded_input_bytes, stats.index_retained_bytes,
            stats.index_peak_bytes, stats.index_allocations,
            stats.parser_input_capacity, sizeof(handle)};
  (void)owned.release();
  return TD_JSON_OK;
}
int32_t translate() { return truffledata::json::current_exception_status(); }
bool aligned(const void* pointer) {
  return pointer && reinterpret_cast<uintptr_t>(pointer) % alignof(JsonResult) == 0;
}
}

extern "C" uint8_t* td_json_fingerprint() {
  static char fingerprint[] = TRUFFLEDATA_JSON_SEAM_ABI;
  return reinterpret_cast<uint8_t*>(fingerprint);
}

extern "C" int32_t td_json_decode(const uint8_t* data, uint64_t length,
    uint64_t max_input_bytes, uint64_t max_index_bytes, uint64_t max_nodes,
    uint64_t max_text_bytes, uint32_t max_depth, JsonResult* output) {
  if (!aligned(output)) return TD_JSON_ARGUMENT;
  auto& result = *output;
  if (result.owner || result.view) return TD_JSON_ARGUMENT;
  result = {};
  if (!data || max_depth > TD_JSON_MAX_DEPTH) return TD_JSON_ARGUMENT;
  if (length > max_input_bytes || length > UINT32_MAX) return TD_JSON_LIMIT;
  try {
    return publish(std::make_unique<handle>(
        std::string_view(reinterpret_cast<const char*>(data), length),
        myna::value_limits{max_nodes, max_text_bytes, max_depth},
        truffledata::tape::storage_limits{size_t(max_input_bytes), size_t(max_index_bytes)}), result);
  } catch (...) { return translate(); }
}

extern "C" int32_t td_json_decode_adopted(const uint8_t* data, uint64_t length,
    uint64_t capacity, uint64_t max_input_bytes, uint64_t max_index_bytes,
    uint64_t max_nodes, uint64_t max_text_bytes, uint32_t max_depth, JsonResult* output) {
  if (!aligned(output)) return TD_JSON_ARGUMENT;
  auto& result = *output;
  if (result.owner || result.view) return TD_JSON_ARGUMENT;
  result = {};
  if (!data || max_depth > TD_JSON_MAX_DEPTH || capacity < length) return TD_JSON_ARGUMENT;
  if (length > max_input_bytes || length > UINT32_MAX) return TD_JSON_LIMIT;
  try {
    return publish(std::make_unique<handle>(
        reinterpret_cast<const char*>(data), size_t(length), size_t(capacity),
        myna::value_limits{max_nodes, max_text_bytes, max_depth},
        truffledata::tape::storage_limits{size_t(max_input_bytes), size_t(max_index_bytes)}), result);
  } catch (...) { return translate(); }
}

extern "C" void td_json_release(JsonResult* output) {
  if (!aligned(output)) return;
  auto& result = *output;
  auto* owned = static_cast<truffledata::json::result_owner*>(result.owner);
  result = {};
  if (owned) owned->destroy();
}

extern "C" int32_t td_json_plan_create(const JsonRecordPlan* records, uint64_t record_count,
    const JsonScalarField* fields, uint64_t field_count, uint64_t max_name_bytes, JsonPlan* output) {
  if (!aligned(output)) return TD_JSON_ARGUMENT;
  auto& result = *output;
  if (result.owner) return TD_JSON_ARGUMENT;
  if (!record_count || !records
      || reinterpret_cast<uintptr_t>(records) % alignof(JsonRecordPlan))
    return TD_JSON_ARGUMENT;
  if (record_count > TD_JSON_MAX_PLAN_RECORDS || field_count > uint64_t(TRUFFLEDATA_JSON_MAX_RECORD_FIELDS) * record_count)
    return TD_JSON_LIMIT;
  if (field_count && !aligned(fields)) return TD_JSON_ARGUMENT;
  const auto* layout = records;
  uint64_t next = 0;
  // Records partition the field table in order: record i owns
  // fields [fields_offset, fields_offset + field_count).
  for (uint64_t r = 0; r < record_count; ++r) {
    if (layout[r].field_count > TRUFFLEDATA_JSON_MAX_RECORD_FIELDS) return TD_JSON_LIMIT;
    if (layout[r].fields_offset != next || layout[r].field_count > field_count - next)
      return TD_JSON_ARGUMENT;
    next += layout[r].field_count;
  }
  if (next != field_count) return TD_JSON_ARGUMENT;
  try {
    const auto* source = fields;
    std::vector<std::vector<truffledata::json::scalar_field>> schema(record_count);
    uint64_t names = 0;
    for (uint64_t r = 0; r < record_count; ++r) {
      auto& record = schema[r];
      record.reserve(layout[r].field_count);
      for (uint64_t i = layout[r].fields_offset; i < layout[r].fields_offset + layout[r].field_count; ++i) {
        const auto& field = source[i];
        if (field.kind > TRUFFLEDATA_JSON_FIELD_KIND_RECORD || (field.flags & ~TRUFFLEDATA_JSON_FIELD_FLAGS_ALL) || (!field.name && field.name_length))
          return TD_JSON_ARGUMENT;
        if (field.name_length > UINT32_MAX || field.name_length > max_name_bytes - names)
          return TD_JSON_LIMIT;
        names += field.name_length;
        std::string name;
        if (field.name_length) name.assign(reinterpret_cast<const char*>(field.name), field.name_length);
        record.push_back({std::move(name), static_cast<truffledata::json::scalar_kind>(field.kind),
            bool(field.flags & TRUFFLEDATA_JSON_FIELD_FLAGS_REQUIRED),
            bool(field.flags & TRUFFLEDATA_JSON_FIELD_FLAGS_NULLABLE), field.minimum, field.maximum,
            field.unsigned_maximum, size_t(field.max_utf8_bytes), field.float_bits, field.length_unit,
            field.minimum_length, field.maximum_length, bool(field.flags & TRUFFLEDATA_JSON_FIELD_FLAGS_REPEATED), field.child});
      }
    }
    auto owned = std::make_unique<truffledata::json::typed_plan>(std::move(schema));
    result.owner = owned.release();
    return TD_JSON_OK;
  } catch (const std::bad_alloc&) { return TD_JSON_ALLOCATION; }
    catch (const std::length_error&) { return TD_JSON_LIMIT; }
    catch (const std::invalid_argument&) { return TD_JSON_ARGUMENT; }
    catch (...) { return TD_JSON_INTERNAL; }
}

extern "C" void td_json_plan_release(JsonPlan* output) {
  if (!aligned(output)) return;
  auto& result = *output;
  auto* owned = static_cast<truffledata::json::typed_plan*>(result.owner);
  result = {};
  delete owned;
}

extern "C" int32_t td_json_typed_decode(const JsonPlan* plan_record, const uint8_t* data,
    uint64_t length, uint64_t max_input_bytes, uint64_t max_index_bytes, JsonTypedResult* output) {
  if (!aligned(output)) return TD_JSON_ARGUMENT;
  auto& result = *output;
  if (result.owner || result.slots) return TD_JSON_ARGUMENT;
  result = {};
  if (!aligned(plan_record) || !data) return TD_JSON_ARGUMENT;
  auto* plan = static_cast<const truffledata::json::typed_plan*>(plan_record->owner);
  if (!plan) return TD_JSON_ARGUMENT;
  if (length > UINT32_MAX || length > max_input_bytes) return TD_JSON_LIMIT;
  try {
    auto owned = std::make_unique<truffledata::json::typed_document>(*plan,
        std::string_view(reinterpret_cast<const char*>(data), length),
        truffledata::tape::storage_limits{size_t(max_input_bytes), size_t(max_index_bytes)});
    auto stats = owned->allocations();
    result = {owned.get(), const_cast<JsonScalarSlot*>(owned->slots()), owned->size(),
        owned->present(), owned->nulls(), stats.copied_input_bytes, stats.padded_input_bytes,
        stats.index_retained_bytes, stats.index_peak_bytes, stats.index_allocations,
        stats.parser_input_capacity, sizeof(truffledata::json::typed_document),
        const_cast<JsonRecordEntry*>(owned->records()), owned->record_count()};
    (void)owned.release();
    return TD_JSON_OK;
  } catch (const std::bad_alloc&) { return TD_JSON_ALLOCATION; }
    catch (const std::length_error&) { return TD_JSON_LIMIT; }
    catch (const simdjson::simdjson_error& error) {
      if (error.error() == simdjson::MEMALLOC) return TD_JSON_ALLOCATION;
      if (error.error() == simdjson::CAPACITY || error.error() == simdjson::DEPTH_ERROR) return TD_JSON_LIMIT;
      if (error.error() == simdjson::INCORRECT_TYPE || error.error() == simdjson::NUMBER_OUT_OF_RANGE)
        return TD_JSON_CONTRACT;
      return TD_JSON_SYNTAX;
    }
    catch (const truffledata::json::stage2_detail::syntax_error&) { return TD_JSON_SYNTAX; }
    catch (const std::invalid_argument&) { return TD_JSON_CONTRACT; }
    catch (...) { return TD_JSON_INTERNAL; }
}

extern "C" void td_json_typed_release(JsonTypedResult* output) {
  if (!aligned(output)) return;
  auto& result = *output;
  auto* owned = static_cast<truffledata::json::typed_document*>(result.owner);
  result = {};
  delete owned;
}

// ---- Sessions (plan Task B1) ----------------------------------------------------------------

namespace {
// Not `session`: the macOS SDK declares a global `struct session`.
using json_session = truffledata::json::session;
// json.seam's opaque JsonSession and JsonStream are these C++ objects; the C ABI carries only the
// pointer, so the handles convert by reinterpret_cast, never by dereferencing the opaque types.
JsonSession* session_handle(json_session* s) { return reinterpret_cast<JsonSession*>(s); }
json_session* session_of(JsonSession* handle) { return reinterpret_cast<json_session*>(handle); }
JsonStream* stream_handle(truffledata::json::stream* s) { return reinterpret_cast<JsonStream*>(s); }
truffledata::json::stream* stream_of(JsonStream* handle) {
  return reinterpret_cast<truffledata::json::stream*>(handle);
}
// The 4 KiB bound of the leaf decode: at the probe's ≈ 150 MB/s worst case this is ≈ 30 µs.
constexpr uint64_t critical_limit = TD_JSON_CRITICAL_LIMIT;

constexpr uint32_t known_flags = TD_JSON_WANT_TEXT | TD_JSON_UTF16_INPUT | TD_JSON_LATIN1_INPUT | TD_JSON_VALIDATE_ONLY | TD_JSON_WANT_DIRECTORIES;

// Borrowed: no owner, so td_json_release never frees session storage. Documents publish their
// compact descriptor; a validate-only decode publishes no view.
void publish_borrowed(const json_session& s, const json_session::document_view& d, JsonResult& result,
                      const uint64_t* table = nullptr, size_t text_bytes = 0) {
  const auto& memory = s.memory();
  void* view = const_cast<td_tape_view*>(d.tape);
  result = {nullptr, view, d.input_length, s.input_capacity(),
            memory.current(), memory.peak(), d.index_allocations, s.parser_capacity(),
            sizeof(json_session), const_cast<uint64_t*>(table), text_bytes};
}

int32_t session_decode(json_session& s, const uint8_t* data, uint64_t length, uint32_t flags,
                       uint8_t* text_out, uint64_t text_capacity, JsonResult& result) {
  result = {};
  if (!data || (flags & ~known_flags)) return TD_JSON_ARGUMENT;
  bool text = flags & TD_JSON_WANT_TEXT;
  bool validate_only = flags & TD_JSON_VALIDATE_ONLY;
  if (validate_only && text) return TD_JSON_ARGUMENT;
  if (text ? !text_out || reinterpret_cast<uintptr_t>(text_out) % 2 || text_capacity > INT32_MAX
           : text_out || text_capacity)
    return TD_JSON_ARGUMENT;
  bool utf16 = flags & TD_JSON_UTF16_INPUT, latin1 = flags & TD_JSON_LATIN1_INPUT;
  if (utf16 && (latin1 || length % 2 || reinterpret_cast<uintptr_t>(data) % 2)) return TD_JSON_ARGUMENT;
  // UTF-16 input may be up to twice its UTF-8 form; the session checks the transcoded length.
  if (length > (utf16 ? 2ull * UINT32_MAX : uint64_t(UINT32_MAX))) return TD_JSON_LIMIT;
  try {
    auto d = s.decode(reinterpret_cast<const char*>(data), size_t(length),
                      utf16    ? json_session::encoding::utf16le
                      : latin1 ? json_session::encoding::latin1
                               : json_session::encoding::utf8,
                      validate_only, bool(flags & TD_JSON_WANT_DIRECTORIES));
    const uint64_t* table = nullptr;
    size_t text_bytes = 0;
    if (text) {
      text_bytes = s.write_text(text_out, size_t(text_capacity), table);
      if (text_bytes == truffledata::tape::text_too_small) return TD_JSON_TEXT_TOO_SMALL;
    }
    publish_borrowed(s, d, result, table, text_bytes);
    return TD_JSON_OK;
  } catch (...) { return translate(); }
}
}

extern "C" JsonSession* td_json_session_create(const JsonLimitsStruct* limits) {
  if (!aligned(limits)) return nullptr;
  const auto& l = *limits;
  if (l.max_depth > TD_JSON_MAX_DEPTH || l.max_input_bytes == 0 || l.flags) return nullptr;
  try {
    return session_handle(new json_session(myna::value_limits{l.max_nodes, l.max_text_bytes, l.max_depth},
        truffledata::tape::storage_limits{size_t(l.max_input_bytes), size_t(l.max_index_bytes)}));
  } catch (...) { return nullptr; }
}

extern "C" int32_t td_json_session_decode(JsonSession* handle, const uint8_t* data, uint64_t length,
    uint32_t flags, uint8_t* text_out, uint64_t text_capacity, void* output) {
  if (!handle || !aligned(output)) return TD_JSON_ARGUMENT;
  return session_decode(*session_of(handle), data, length, flags, text_out,
                        text_capacity, *static_cast<JsonResult*>(output));
}

extern "C" int32_t td_json_session_decode_small(JsonSession* handle, const uint8_t* data, uint64_t length,
    uint32_t flags, uint8_t* text_out, uint64_t text_capacity, void* output) {
  if (!handle || !aligned(output)) return TD_JSON_ARGUMENT;
  if (length > critical_limit) {
    *static_cast<JsonResult*>(output) = {};
    return TD_JSON_ARGUMENT;
  }
  return session_decode(*session_of(handle), data, length, flags, text_out,
                        text_capacity, *static_cast<JsonResult*>(output));
}

extern "C" int32_t td_json_session_retain(JsonSession* handle, JsonResult* output) {
  if (!handle || !aligned(output)) return TD_JSON_ARGUMENT;
  auto& result = *output;
  if (result.owner || result.view) return TD_JSON_ARGUMENT;
  auto& s = *session_of(handle);
  if (!s.live()) return TD_JSON_ARGUMENT;
  // Read before retain: the session forgets the document once its storage moves.
  size_t input = s.input_length();
  try {
    auto* owner = s.retain();
    result = {static_cast<truffledata::json::result_owner*>(owner), const_cast<void*>(owner->descriptor()), input,
              input + simdjson::SIMDJSON_PADDING, owner->bytes(), owner->bytes(), 0, 0,
              sizeof(json_session::retained)};
    return TD_JSON_OK;
  } catch (...) { return translate(); }
}

extern "C" void td_json_session_reset(JsonSession* handle) {
  if (handle) session_of(handle)->reset();
}

extern "C" void td_json_session_release(JsonSession* handle) {
  delete session_of(handle);
}

// ---- Streams (plan Task F1) -----------------------------------------------------------------

extern "C" JsonStream* td_json_stream_create(JsonSession* handle, uint64_t max_document_bytes, uint64_t batch_bytes) {
  if (!handle) return nullptr;
  try {
    return stream_handle(new truffledata::json::stream(*session_of(handle), size_t(max_document_bytes),
                                                       size_t(batch_bytes)));
  } catch (...) { return nullptr; }
}

extern "C" uint64_t td_json_stream_feed(JsonStream* handle, const uint8_t* data, uint64_t length) {
  if (!handle) return 0;
  return stream_of(handle)->feed(data, size_t(length));
}

extern "C" void td_json_stream_finish(JsonStream* handle) {
  if (handle) stream_of(handle)->finish();
}

extern "C" int32_t td_json_stream_next(JsonStream* handle, uint32_t flags, void* output) {
  if (!handle || !aligned(output)) return TD_JSON_ARGUMENT;
  auto& result = *static_cast<JsonResult*>(output);
  result = {};
  auto& s = *stream_of(handle);
  json_session::document_view d{};
  if (flags & ~TD_JSON_WANT_DIRECTORIES) return TD_JSON_ARGUMENT;
  int32_t status = s.next(d, (flags & TD_JSON_WANT_DIRECTORIES) != 0);
  if (status == TD_JSON_OK) publish_borrowed(s.owner(), d, result);
  return status;
}

extern "C" int32_t td_json_stream_skip(JsonStream* handle) {
  if (!handle) return TD_JSON_ARGUMENT;
  return stream_of(handle)->skip();
}

extern "C" uint64_t td_json_stream_truncated_bytes(JsonStream* handle) {
  return handle ? stream_of(handle)->pending() : 0;
}

extern "C" void td_json_stream_release(JsonStream* handle) {
  delete stream_of(handle);
}

// ---- Myna interchange (tape-gbps plan Task 2, §5) ---------------------------------------------

namespace {
// An owned Myna ABI v4 tape converted from a compact one, with its own copy of the input (region 1).
struct myna_conversion final : truffledata::json::result_owner {
  truffledata::tape::index_memory memory{SIZE_MAX, truffledata::memory::get_default_resource()};
  truffledata::tape::block_arena arena{&memory};
  myna_value_view_v4 view{};
  void destroy() noexcept override { delete this; }
};
}

extern "C" int32_t td_json_result_myna(const JsonResult* source, JsonResult* output) {
  if (!aligned(source) || !aligned(output)) return TD_JSON_ARGUMENT;
  auto& result = *output;
  if (result.owner || result.view) return TD_JSON_ARGUMENT;
  result = {};
  const auto& from = *source;
  // Only a compact descriptor converts (a Myna descriptor's version is 3 or 4).
  const auto* tape = static_cast<const td_tape_view*>(from.view);
  if (!tape || tape->version != TD_TAPE_VIEW_VERSION) return TD_JSON_ARGUMENT;
  try {
    auto owned = std::make_unique<myna_conversion>();
    td_tape_view copy = *tape;
    size_t padded = size_t(tape->input_bytes) + simdjson::SIMDJSON_PADDING;
    auto* input = static_cast<uint8_t*>(owned->arena.allocate(padded, alignof(std::max_align_t)));
    if (tape->input_bytes) std::memcpy(input, tape->input, size_t(tape->input_bytes));
    std::memset(input + tape->input_bytes, 0, simdjson::SIMDJSON_PADDING);
    copy.input = input;
    owned->view = truffledata::tape::ctape::to_myna(copy, &owned->arena);
    const auto& memory = owned->memory;
    result = {static_cast<truffledata::json::result_owner*>(owned.get()), &owned->view, tape->input_bytes, padded,
              memory.current(), memory.peak(), memory.allocations(), 0, sizeof(myna_conversion),
              nullptr, 0};
    (void)owned.release();
    return TD_JSON_OK;
  } catch (...) { return translate(); }
}
