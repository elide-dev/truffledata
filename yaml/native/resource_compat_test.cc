#include "yaml/native/stream.h"
#include "yaml/native/typed.h"
#include "yaml/native/testing.h"

#include <array>
#include <memory>

namespace mem = truffledata::memory;
namespace yaml = truffledata::yaml;
using namespace truffledata::yaml;
using truffledata::yaml::testing::render;

mem::resource_ref fallback() {
#ifdef __APPLE__
  return mem::detail::select_default_resource(nullptr);
#else
  return mem::new_delete_resource();
#endif
}

// The recorder never allocates storage for its own bookkeeping.
class private_memory final : public mem::memory_resource {
 public:
  struct allocation { void* pointer; size_t bytes, alignment; bool live; };
  std::array<allocation, 512> allocations{};
  size_t calls = 0, live_bytes = 0, live_count = 0, fail_at;
  explicit private_memory(size_t fail = SIZE_MAX) : fail_at(fail) {}
 private:
  void* do_allocate(size_t bytes, size_t alignment) override {
    size_t at = calls++;
    if (at == fail_at) throw std::bad_alloc();
    require(at < allocations.size());
    void* pointer = fallback()->allocate(bytes, alignment);
    allocations[at] = {pointer, bytes, alignment, true};
    live_bytes += bytes;
    ++live_count;
    return pointer;
  }
  void do_deallocate(void* pointer, size_t bytes, size_t alignment) override {
    for (auto& a : allocations) if (a.live && a.pointer == pointer) {
      require(a.bytes == bytes && a.alignment == alignment);
      a.live = false;
      live_bytes -= bytes;
      --live_count;
      fallback()->deallocate(pointer, bytes, alignment);
      return;
    }
    require(false);
  }
  bool do_is_equal(const mem::memory_resource& other) const noexcept override { return this == &other; }
};

yaml::session::document_view decode(yaml::session& owner, std::string_view text) {
  return owner.decode(reinterpret_cast<const uint8_t*>(text.data()), text.size(), 0);
}
constexpr std::string_view input = "name: td\nitems: &a [1, 2.5, true, ~]\nalias: *a\n";
// The compact structural renderer intentionally represents an unexpanded reference as null.
constexpr std::string_view expected = "{\"name\":\"td\",\"items\":[1,f2.5,true,null],\"alias\":null}";

template<class F> void sweep(F operation) {
  private_memory counted;
  operation(counted);
  require(counted.live_bytes == 0 && counted.live_count == 0);
  const size_t calls = counted.calls;
  require(calls > 0);
  for (size_t i = 0; i < calls; ++i) {
    private_memory failing(i);
    bool failed = false;
    try { operation(failing); } catch (const std::bad_alloc&) { failed = true; }
    require(failed);
    require(failing.live_bytes == 0 && failing.live_count == 0);
  }
}

int main() {
  sweep([](private_memory& memory) {
    yaml::session owner({}, &memory);
    auto empty = decode(owner, "");
    require(!(empty.flags & doc_present));
    require(render(decode(owner, input).view) == expected);
    owner.reset();
    require(!owner.live());
    require(render(decode(owner, "[reused, 3]").view) == "[\"reused\",3]");
  });
  sweep([](private_memory& memory) {
    yaml::session owner({}, &memory);
    bool syntax = false;
    try { decode(owner, "key: [unterminated\n"); }
    catch (const error& e) { require(e.code == status_syntax); syntax = true; }
    require(syntax && !owner.live());
    require(render(decode(owner, "name: td\n").view) == "{\"name\":\"td\"}");
  });
  sweep([](private_memory& memory) {
    yaml::session::retained* retained = nullptr;
    {
      yaml::session owner({}, &memory);
      require(render(decode(owner, input).view) == expected);
      retained = owner.retain();
      require(!owner.live());
    }
    // Ensure a failed assertion also releases the retained allocation.
    struct release { yaml::session::retained* value; ~release() { value->destroy(); } } cleanup{retained};
    require(memory.live_bytes > 0);
    require(render(retained->view) == expected);
  });
  sweep([](private_memory& memory) {
    yaml::session owner({}, &memory);
    stream documents(owner, 4096, 4096, &memory);
    constexpr std::string_view text = "--- a\n--- [b]\n";
    require(documents.feed(reinterpret_cast<const uint8_t*>(text.data()), text.size()) == text.size());
    documents.finish();
    yaml::session::document_view value{};
    for (auto expected_value : {"\"a\"", "[\"b\"]"}) {
      int status = documents.next(&value);
      if (status == status_allocation) throw std::bad_alloc();
      require(status == status_ok && render(value.view) == expected_value);
    }
    require(documents.next(&value) == status_stream_empty && documents.documents() == 2);
  });
  typed_plan plan(std::vector<scalar_field>{{"s", scalar_kind::string}, {"i", scalar_kind::int64},
      {"f", scalar_kind::float64}, {"b", scalar_kind::boolean}}, "YAML");
  sweep([&](private_memory& memory) {
    typed_document value(plan, "{s: 'x', i: 31, f: 1.0, b: true}", {}, &memory);
    require(value.record_count() == 1 && value.size() == 4 && value.present() == 15 && value.nulls() == 0);
    require(std::string_view(reinterpret_cast<const char*>(value.slot(0).text), value.slot(0).text_length) == "x");
    require(value.slot(1).bits == 31 && value.slot(3).bits == 1);
    double number;
    uint64_t bits = value.slot(2).bits;
    std::memcpy(&number, &bits, sizeof number);
    require(number == 1.0);
  });
  private_memory memory;
  {
    session_options small;
    small.storage.index_bytes = 1;
    bool limited = false;
    try { yaml::session owner(small, &memory); decode(owner, input); }
    catch (const std::length_error&) { limited = true; }
    catch (const error& e) { require(e.code == status_limit); limited = true; }
    require(limited);
  }
  require(memory.live_bytes == 0 && memory.live_count == 0);
}
