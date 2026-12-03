#ifndef TRUFFLEDATA_TAPE_BUILDER_WRITER_H
#define TRUFFLEDATA_TAPE_BUILDER_WRITER_H
#include "tape/native/memory_resource.h"
#include <myna/values.hpp>
#include <algorithm>
#include <stdexcept>
#include <string_view>

namespace truffledata::tape::testing {
// Myna's reference builder requires system PMR; shipped producers never use this bridge.
class pmr_bridge final : public std::pmr::memory_resource {
  memory::resource_ref resource_;
  void* do_allocate(size_t bytes, size_t alignment) override { return resource_->allocate(bytes, alignment); }
  void do_deallocate(void* pointer, size_t bytes, size_t alignment) override {
    resource_->deallocate(pointer, bytes, alignment);
  }
  bool do_is_equal(const std::pmr::memory_resource& other) const noexcept override { return this == &other; }
public:
  explicit pmr_bridge(memory::resource_ref resource) : resource_(resource) {
    if (!resource) throw std::invalid_argument("null Myna allocator");
  }
};
} // namespace truffledata::tape::testing

namespace truffledata::tape {
// Adapter running the decoder against myna::value_builder; used to prove tape_writer parity.
class builder_writer final {
  testing::pmr_bridge bridge_;
  myna::value_builder builder_;
  myna::value_limits limits_;
public:
  builder_writer(memory::resource_ref memory, myna::value_limits limits)
      : bridge_(memory), builder_(&bridge_, limits), limits_(limits) {}
  // Myna 0.11.0's reserve (elide-dev/myna#46): total nodes and bytes, one region and the full
  // depth, clamped to the limits (the builder rejects reservations above them).
  void reserve(size_t nodes, size_t bytes) {
    builder_.reserve(std::min<uint64_t>(nodes, limits_.nodes), std::min<uint64_t>(bytes, limits_.text_bytes), 1,
                     limits_.depth);
  }
  void enable_v4(uint32_t threshold) {
    builder_.enable_v4(threshold);
    v4_ = true;
  }
  bool v4() const { return v4_; }
  // The builder hashes each object's keys itself when the object closes.
  void member_key(size_t, uint32_t) {}
  uint32_t region(std::string_view value) { return builder_.region(value); }
  size_t begin(uint32_t kind, uint32_t) {
    if (kind == MYNA_VALUE_OBJECT) builder_.begin_object();
    else builder_.begin_array();
    return 0;
  }
  void end(size_t, uint64_t) { builder_.end(); }
  void null() { builder_.null(); }
  void boolean(bool value) { builder_.boolean(value); }
  void integer(int64_t value) { builder_.integer(value); }
  void unsigned_integer(uint64_t value) { builder_.unsigned_integer(value); }
  void floating(double value) { builder_.floating(value); }
  void string(std::string_view utf8) { builder_.string(utf8); }
  void string_ref(uint32_t region, uint32_t offset, uint32_t length) { builder_.string_ref(region, offset, length); }
  void number_ref(uint32_t region, uint32_t offset, uint32_t length) {
    builder_.validated_number_ref(region, offset, length);
  }
  myna_value_view view() const { return builder_.view(); }
  myna_value_view_v4 view_v4() const { return builder_.view_v4(); }
private:
  bool v4_ = false;
};
} // namespace truffledata::tape
#endif
