// Manual macOS 14+ paired probe: use the public C seam, never private producer classes.
#include "yaml/native/api.h"
#include "tape/native/ctape.h"  // Published C descriptor only; all producer calls use api.h.
#include <cstddef>
#include <cstdint>
#include <cstdio>
#include <cstdlib>
#include <cstring>
#include <iterator>
#include <limits>
#include <memory_resource>
#include <new>
#include <string>

namespace {
using Result = YamlResult;
using TypedResult = YamlTypedResult;
using Session = YamlSession;
using Stream = YamlStream;
using Plan = YamlPlan;
using Field = YamlScalarField;
using RecordPlan = YamlRecordPlan;
using Slot = YamlScalarSlot;
using Record = YamlRecordEntry;
using View = td_tape_view;
constexpr int ok = TD_YAML_OK, allocation = TD_YAML_ALLOCATION;
constexpr uint32_t directories = TD_YAML_WANT_DIRECTORIES;
constexpr uint64_t budget = 8u << 20;

[[noreturn]] void fail(const char* message) {
  std::fprintf(stderr, "allocation_trace: %s\n", message);
  std::exit(1);
}
void require(bool condition, const char* message) { if (!condition) fail(message); }
const uint8_t* bytes(const std::string& text) { return reinterpret_cast<const uint8_t*>(text.data()); }

struct Event {
  char operation, resource;
  size_t id, bytes, alignment;
};
struct Live {
  void* pointer;
  char resource;
  size_t id, bytes, alignment;
};
// Neither recording nor canonicalization allocates through the observed resources.
struct Trace {
  Event events[16384]{};
  Live live[8192]{};
  size_t event_count = 0, flushed = 0, calls = 0, fail_at = 0, live_bytes = 0;
  bool injected = false;
  void event(char operation, char resource, size_t id, size_t bytes, size_t alignment) {
    require(event_count < std::size(events), "event capacity exceeded");
    events[event_count++] = {operation, resource, id, bytes, alignment};
  }
  void flush() {
    while (flushed < event_count) {
      const auto& e = events[flushed++];
      std::printf("event %c %c %zu %zu %zu\n", e.operation, e.resource, e.id, e.bytes, e.alignment);
    }
  }
};
Trace trace;

class recording_resource final : public std::pmr::memory_resource {
 public:
  explicit recording_resource(char id) : id_(id), backing_(std::pmr::new_delete_resource()) {}
 private:
  void* do_allocate(size_t bytes, size_t alignment) override {
    const size_t id = ++trace.calls;
    if (id == trace.fail_at) {
      trace.injected = true;
      trace.event('F', id_, id, bytes, alignment);
      throw std::bad_alloc();
    }
    void* pointer = backing_->allocate(bytes, alignment);
    for (auto& item : trace.live) {
      if (!item.pointer) {
        item = {pointer, id_, id, bytes, alignment};
        trace.live_bytes += bytes;
        trace.event('A', id_, id, bytes, alignment);
        return pointer;
      }
    }
    fail("live allocation capacity exceeded");
  }
  void do_deallocate(void* pointer, size_t bytes, size_t alignment) override {
    for (auto& item : trace.live) {
      if (item.pointer == pointer) {
        require(item.resource == id_, "deallocation routed to wrong resource");
        require(item.bytes == bytes && item.alignment == alignment, "mismatched free");
        trace.event('D', id_, item.id, bytes, alignment);
        trace.live_bytes -= bytes;
        item.pointer = nullptr;
        backing_->deallocate(pointer, bytes, alignment);
        return;
      }
    }
    fail("deallocation of unknown pointer");
  }
  bool do_is_equal(const std::pmr::memory_resource& other) const noexcept override { return this == &other; }
  char id_;
  std::pmr::memory_resource* backing_;
};
struct default_guard {
  std::pmr::memory_resource* previous;
  explicit default_guard(std::pmr::memory_resource* resource) : previous(std::pmr::set_default_resource(resource)) {}
  ~default_guard() { std::pmr::set_default_resource(previous); }
};
void select(recording_resource& resource, char id) {
  trace.flush();
  std::printf("default %c\n", id);
  std::pmr::set_default_resource(&resource);
}

uint64_t hash_bytes(uint64_t hash, const void* data, size_t length) {
  const auto* p = static_cast<const uint8_t*>(data);
  for (size_t i = 0; i < length; ++i) hash = (hash ^ p[i]) * UINT64_C(1099511628211);
  return hash;
}
uint64_t number(uint64_t hash, uint64_t value) { return hash_bytes(hash, &value, sizeof value); }
constexpr uint64_t seed = UINT64_C(14695981039346656037);
uint64_t view_hash(const Result& result) {
  if (!result.view) return 0;
  // memcpy avoids type-punning the C seam's opaque descriptor pointer.
  View view{};
  std::memcpy(&view, result.view, sizeof view);
  uint64_t h = number(number(seed, view.version), view.flags);
  h = number(h, view.word_count);
  h = hash_bytes(h, view.words, view.word_count * sizeof(uint64_t));
  h = number(h, view.pool_bytes);
  h = hash_bytes(h, view.pool, view.pool_bytes);
  h = number(h, view.input_bytes);
  h = hash_bytes(h, view.input, view.input_bytes);
  h = number(h, view.directory_count);
  h = hash_bytes(h, view.directory, view.directory_count * sizeof(uint64_t));
  h = number(h, view.meta_count);
  return hash_bytes(h, view.meta, view.meta_count * sizeof(uint32_t));
}
template<class R> void accounting(const R& r) {
  std::printf(" accounting %llu %llu %llu %llu %llu %llu %llu\n",
      static_cast<unsigned long long>(r.copied_input_bytes), static_cast<unsigned long long>(r.padded_input_bytes),
      static_cast<unsigned long long>(r.index_retained_bytes), static_cast<unsigned long long>(r.index_peak_bytes),
      static_cast<unsigned long long>(r.index_allocations), static_cast<unsigned long long>(r.parser_input_capacity),
      static_cast<unsigned long long>(r.control_bytes));
}
void hex(const void* data, size_t length) {
  const auto* p = static_cast<const uint8_t*>(data);
  for (size_t i = 0; i < length; ++i) std::printf("%02x", unsigned(p[i]));
}
template<class R> void errors(const R& r) {
  std::printf(" error %llu %llu %u ", static_cast<unsigned long long>(r.error_line),
      static_cast<unsigned long long>(r.error_column), r.error_message_length);
  hex(reinterpret_cast<const uint8_t*>(&r) + offsetof(R, error_message), r.error_message_length);
  std::putchar('\n');
}
void result(const char* label, int status, const Result& r) {
  trace.flush();
  std::printf("result %s status=%d owner=%d view=%d value=%016llx\n", label, status, bool(r.owner), bool(r.view),
      static_cast<unsigned long long>(view_hash(r)));
  accounting(r);
  std::printf(" yaml tags=%llu anchors=%llu strings=%llu directives=%llu source=%llu version=%u flags=%u data=%016llx\n",
      static_cast<unsigned long long>(r.tag_count), static_cast<unsigned long long>(r.anchor_count),
      static_cast<unsigned long long>(r.strings_length), static_cast<unsigned long long>(r.directive_count),
      static_cast<unsigned long long>(r.source_length), r.yaml_version, r.document_flags,
      static_cast<unsigned long long>(hash_bytes(hash_bytes(hash_bytes(hash_bytes(hash_bytes(seed,
          r.tags, r.tag_count * sizeof(YamlSpan)), r.anchors, r.anchor_count * sizeof(YamlAnchor)),
          r.strings, r.strings_length), r.directives, r.directive_count * sizeof(YamlTagDirective)),
          r.source, r.source_length)));
  errors(r);
}
void typed_result(const char* label, int status, const TypedResult& r) {
  trace.flush();
  uint64_t h = seed;
  const auto* slots = static_cast<const Slot*>(r.slots);
  for (size_t i = 0; i < r.count; ++i) {
    h = number(h, slots[i].bits);
    h = number(h, slots[i].text_length);
    h = hash_bytes(h, slots[i].text, slots[i].text_length);
    h = number(h, slots[i].lexical_length);
    h = hash_bytes(h, slots[i].lexical, slots[i].lexical_length);
  }
  const auto* records = static_cast<const Record*>(r.records);
  for (size_t i = 0; i < r.record_count; ++i) {
    h = number(h, records[i].present); h = number(h, records[i].nulls);
    h = number(h, records[i].slots); h = number(h, records[i].plan);
  }
  std::printf("typed %s status=%d owner=%d count=%llu present=%llu nulls=%llu records=%llu value=%016llx\n",
      label, status, bool(r.owner), static_cast<unsigned long long>(r.count),
      static_cast<unsigned long long>(r.present), static_cast<unsigned long long>(r.nulls),
      static_cast<unsigned long long>(r.record_count), static_cast<unsigned long long>(h));
  accounting(r);
  errors(r);
}
bool status_is(int status, int expected = ok) {
  if (trace.injected) {
    require(status == allocation, "injected allocation did not return allocation status");
    return false;
  }
  require(status == expected, "unexpected C seam status");
  return true;
}
struct owners {
  Session* session = nullptr;
  Stream* stream = nullptr;
  Plan plan{};
  Result kept{};
  TypedResult typed{};
  ~owners() {
    td_yaml_stream_release(stream);
    td_yaml_session_release(session);
    td_yaml_plan_release(&plan);
    td_yaml_typed_release(&typed);
    td_yaml_release(&kept);
  }
};
YamlOptionsStruct defaults() {
  YamlOptionsStruct o{};
  o.max_input_bytes = budget; o.max_index_bytes = budget; o.max_nodes = 1000000;
  o.max_text_bytes = budget; o.max_aliases = 10000; o.max_alias_expansion = 1000000;
  o.max_depth = TRUFFLEDATA_YAML_MAX_DEPTH;
  return o;
}
Session* create_session() {
  auto options = defaults();
  auto* session = td_yaml_session_create(&options);
  trace.flush();
  std::printf("session created=%d\n", bool(session));
  require(session || trace.injected, "session creation failed without injection");
  return session;
}
int decode(Session* session, const std::string& text, Result& out, uint32_t flags = directories) {
  return td_yaml_session_decode(session, bytes(text), text.size(), flags, nullptr, 0, &out);
}
const std::string normal = "name: td\nitems: &a [1, 2.5, true, ~]\nalias: *a\n";
const std::string malformed = "key: [unterminated\n";
const std::string stream_input = "--- a\n--- [b]\n";
const std::string flat_input = "{s: 'x', i: 31, f: 1.0, b: true}";

struct fixtures {
  std::string large, nested_typed, large_typed, deep;
  fixtures() {
    large = "[";
    for (size_t i = 0; i < 1800; ++i) large += (i ? ", " : "") + std::string("{id: ") + std::to_string(i) + ", name: item, note: 'a longer note with retained storage'}";
    large += "]";
    nested_typed = "{items: [";
    for (size_t i = 0; i < 120; ++i) nested_typed += (i ? ", " : "") + std::string("{s: 'item text', i: ") + std::to_string(i) + "}";
    nested_typed += "]}";
    large_typed = std::string("{s: '") + std::string(40000, 'x') + "', i: 31, f: 1.0, b: true}";
    deep = std::string(40, '[') + "1" + std::string(40, ']');
    require(large.size() > 32768, "large fixture is too small");
  }
};

bool sessions(recording_resource& a, recording_resource& b, const fixtures& f) {
  select(a, 'A');
  owners old;
  old.session = create_session();
  if (!old.session) return false;
  Result r{};
  int status = decode(old.session, "", r);
  result("empty", status, r);
  if (!status_is(status, ok)) return false;
  status = decode(old.session, normal, r);
  result("normal-A", status, r);
  if (!status_is(status)) return false;
  select(b, 'B');
  status = decode(old.session, malformed, r);
  result("syntax", status, r);
  if (!status_is(status, TD_YAML_SYNTAX)) return false;
  status = decode(old.session, normal, r);
  result("reuse", status, r);
  if (!status_is(status)) return false;
  YamlTextResult text{};
  status = td_yaml_session_write_text(old.session, nullptr, 0, &text);
  trace.flush();
  std::printf("text size status=%d capacity=%llu\n", status,
      static_cast<unsigned long long>(text.required_capacity));
  if (trace.injected) { require(status == allocation, "text sizing allocation status"); return false; }
  require(status == TD_YAML_TEXT_TOO_SMALL || status == ok, "text sizing status");
  alignas(2) uint8_t output[4096]{};
  require(text.required_capacity <= sizeof output, "text output capacity");
  text = {};
  status = td_yaml_session_write_text(old.session, output, sizeof output, &text);
  trace.flush();
  std::printf("text write status=%d capacity=%llu bytes=%llu value=%016llx\n", status,
      static_cast<unsigned long long>(text.required_capacity), static_cast<unsigned long long>(text.bytes_written),
      static_cast<unsigned long long>(hash_bytes(seed, output, text.bytes_written)));
  if (!status_is(status)) return false;
  for (const auto* text : {&f.deep, &f.large, &normal, &f.large}) {
    status = decode(old.session, *text, r);
    result("grow-repeat-original-A", status, r);
    if (!status_is(status)) return false;
    td_yaml_session_reset(old.session);
    trace.flush();
    std::puts("reset original-A");
  }
  status = decode(old.session, normal, r, 0);
  result("before-retain", status, r);
  if (!status_is(status)) return false;
  status = td_yaml_session_retain(old.session, &old.kept);
  result("retain-original-A-under-B", status, old.kept);
  if (!status_is(status)) return false;
  uint64_t retained = view_hash(old.kept);
  status = decode(old.session, f.large, r);
  result("after-retain-original-A", status, r);
  if (!status_is(status)) return false;
  owners fresh;
  fresh.session = create_session();
  if (!fresh.session) return false;
  status = decode(fresh.session, normal, r);
  result("new-B", status, r);
  if (!status_is(status)) return false;
  td_yaml_session_release(old.session);
  old.session = nullptr;
  result("retained-after-session-release", ok, old.kept);
  require(view_hash(old.kept) == retained, "retained value changed after session release");
  td_yaml_release(&old.kept);
  trace.flush();
  std::puts("retained released");
  return true;
}

bool streams(recording_resource& a, recording_resource& b, const fixtures&) {
  select(a, 'A');
  owners state;
  state.session = create_session();
  if (!state.session) return false;
  select(b, 'B');
  state.stream = td_yaml_stream_create(state.session, 65536, 65536);
  trace.flush();
  std::printf("stream created=%d\n", bool(state.stream));
  if (!state.stream) { require(trace.injected, "stream creation failed"); return false; }
  // Changing default again must not retarget either the A session or B stream buffer.
  select(a, 'A');
  const size_t split = stream_input.size() / 2;
  size_t taken = td_yaml_stream_feed(state.stream, bytes(stream_input), split);
  trace.flush();
  std::printf("feed first=%zu\n", taken);
  if (trace.injected) { require(taken == 0, "failed stream feed accepted input"); return false; }
  require(taken == split, "short first stream feed");
  taken = td_yaml_stream_feed(state.stream, bytes(stream_input) + split, stream_input.size() - split);
  trace.flush();
  std::printf("feed second=%zu\n", taken);
  if (trace.injected) { require(taken == 0, "failed stream feed accepted input"); return false; }
  require(taken == stream_input.size() - split, "short second stream feed");
  td_yaml_stream_finish(state.stream);
  Result r{};
  int status = td_yaml_stream_next(state.stream, directories, &r);
  result("stream-first", status, r);
  if (!status_is(status)) return false;
  select(b, 'B');
  status = td_yaml_session_retain(state.session, &state.kept);
  result("stream-retain-A-under-B", status, state.kept);
  if (!status_is(status)) return false;
  uint64_t retained = view_hash(state.kept);
  status = td_yaml_stream_next(state.stream, 0, &r);
  result("stream-second", status, r);
  if (!status_is(status)) return false;
  status = td_yaml_stream_next(state.stream, 0, &r);
  result("stream-exhausted", status, r);
  if (!status_is(status, TD_YAML_STREAM_EMPTY)) return false;
  td_yaml_stream_release(state.stream); state.stream = nullptr;
  td_yaml_session_release(state.session); state.session = nullptr;
  result("stream-retained-after-owner-release", ok, state.kept);
  require(view_hash(state.kept) == retained, "stream retained value changed");
  return true;
}

Field field(const char* name, uint32_t kind, uint32_t flags = 0, uint32_t child = UINT32_MAX) {
  Field f{};
  f.name = reinterpret_cast<uint8_t*>(const_cast<char*>(name)); f.name_length = std::strlen(name);
  f.kind = kind; f.flags = flags; f.child = child;
  f.minimum = INT64_MIN; f.maximum = INT64_MAX; f.unsigned_maximum = UINT64_MAX;
  f.max_utf8_bytes = budget;
  return f;
}
int create_plan(Plan& plan, const RecordPlan* records, size_t record_count, const Field* fields, size_t count) {
  auto options = defaults();
  return td_yaml_plan_create(records, record_count, fields, count, 1024, &options, &plan);
}
int typed_decode(Plan& plan, const std::string& text, TypedResult& r) {
  return td_yaml_typed_decode(&plan, bytes(text), text.size(), &r);
}
bool typed(recording_resource& a, recording_resource& b, const fixtures& f) {
  select(a, 'A');
  owners flat;
  Field fields[] = {
      field("s", TRUFFLEDATA_YAML_FIELD_KIND_STRING),
      field("i", TRUFFLEDATA_YAML_FIELD_KIND_INT64),
      field("f", TRUFFLEDATA_YAML_FIELD_KIND_FLOAT64),
      field("b", TRUFFLEDATA_YAML_FIELD_KIND_BOOLEAN)};
  RecordPlan root{0, 4};
  int status = create_plan(flat.plan, &root, 1, fields, 4);
  trace.flush(); std::printf("plan flat status=%d owner=%d\n", status, bool(flat.plan.owner));
  if (!status_is(status)) return false;
  select(b, 'B');
  status = typed_decode(flat.plan, flat_input, flat.typed);
  typed_result("flat-B", status, flat.typed);
  if (!status_is(status)) return false;
  require(flat.typed.count == 4 && flat.typed.present == 15 && flat.typed.nulls == 0, "flat shape");
  const auto* slots = static_cast<const Slot*>(flat.typed.slots);
  require(slots[0].text_length == 1 && slots[0].text[0] == 'x' && slots[1].bits == 31 &&
      slots[2].bits == UINT64_C(0x3ff0000000000000) && slots[3].bits == 1, "flat scalar values");
  td_yaml_typed_release(&flat.typed);
  select(a, 'A');
  status = typed_decode(flat.plan, f.large_typed, flat.typed);
  typed_result("large-flat-A", status, flat.typed);
  if (!status_is(status)) return false;
  td_yaml_plan_release(&flat.plan);
  typed_result("flat-after-plan-release", ok, flat.typed);
  slots = static_cast<const Slot*>(flat.typed.slots);
  require(slots[0].text_length == 40000 && slots[0].text[39999] == 'x', "large typed retained text");
  td_yaml_typed_release(&flat.typed);
  owners nested;
  Field nested_fields[] = {
      field("items", TRUFFLEDATA_YAML_FIELD_KIND_RECORD, TRUFFLEDATA_YAML_FIELD_FLAGS_REPEATED, 1),
      field("s", TRUFFLEDATA_YAML_FIELD_KIND_STRING), field("i", TRUFFLEDATA_YAML_FIELD_KIND_INT64)};
  RecordPlan records[] = {{0, 1}, {1, 2}};
  status = create_plan(nested.plan, records, 2, nested_fields, 3);
  trace.flush(); std::printf("plan nested status=%d owner=%d\n", status, bool(nested.plan.owner));
  if (!status_is(status)) return false;
  select(b, 'B');
  status = typed_decode(nested.plan, f.nested_typed, nested.typed);
  typed_result("nested-vector-growth-B", status, nested.typed);
  if (!status_is(status)) return false;
  require(nested.typed.record_count == 121 && nested.typed.count == 241, "nested vector shape");
  td_yaml_plan_release(&nested.plan);
  typed_result("nested-after-plan-release", ok, nested.typed);
  return true;
}

using Scenario = bool (*)(recording_resource&, recording_resource&, const fixtures&);
size_t run(const char* name, Scenario scenario, const fixtures& f, size_t fail_at) {
  // All owners from the preceding trial have gone; keep the large recorder off the stack.
  trace.event_count = trace.flushed = trace.calls = trace.live_bytes = 0;
  trace.fail_at = fail_at; trace.injected = false;
  std::printf("trial %s fail=%zu\n", name, fail_at);
  recording_resource a('A'), b('B');
  bool completed;
  {
    default_guard restore(&a);
    completed = scenario(a, b, f);
    // scenario-local owners die before the prior process default is restored.
  }
  trace.flush();
  require(trace.live_bytes == 0, "nonzero live byte count after cleanup");
  for (const auto& live : trace.live) require(!live.pointer, "live zero-byte allocation after cleanup");
  require(completed == !fail_at, "failure trial completed or normal trial stopped");
  require(trace.injected == bool(fail_at), "failure ordinal was not reached");
  std::printf("cleanup calls=%zu injected=%d live=0\n", trace.calls, trace.injected);
  return trace.calls;
}
}  // namespace

int main() {
  const fixtures f;
  const struct { const char* name; Scenario scenario; } scenarios[] = {
      {"sessions", sessions}, {"streams", streams}, {"typed", typed}};
  for (const auto& scenario : scenarios) {
    const size_t total = run(scenario.name, scenario.scenario, f, 0);
    require(total > 0, "scenario made no observed allocations");
    for (size_t i = 1; i <= total; ++i) run(scenario.name, scenario.scenario, f, i);
    std::printf("sweep %s failures=%zu\n", scenario.name, total);
  }
  std::puts("allocation trace passed");
}
