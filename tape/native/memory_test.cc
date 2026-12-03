#include "tape/native/memory_resource.h"
#include "tape/native/index_memory.h"

#include <array>
#include <cstdint>
#include <limits>
#include <stdexcept>
#include <type_traits>
#include <utility>

namespace mem = truffledata::memory;
void check(bool value) { if (!value) throw std::runtime_error("memory compatibility check failed"); }
bool equal(mem::resource_ref left, mem::resource_ref right) {
#ifdef __APPLE__
  return left.is_equal(right);
#else
  return left == right || (left && right && left->is_equal(*right));
#endif
}
#ifdef __APPLE__
size_t getter_calls = 0;
std::pmr::memory_resource* counted_getter() noexcept {
  ++getter_calls;
  return nullptr;
}
#endif
template<class E, class F> void rejects(F f) {
  bool caught = false;
  try { f(); } catch (const E&) { caught = true; }
  check(caught);
}

class recording final : public mem::memory_resource {
 public:
  struct event { void* pointer; size_t bytes, alignment; bool live; };
  std::array<event, 128> events{};
  size_t calls = 0, live = 0, fail_at = SIZE_MAX;
  int identity;
  explicit recording(int id) : identity(id) {}
 private:
  void* do_allocate(size_t bytes, size_t alignment) override {
    size_t at = calls++;
    if (at == fail_at) throw std::bad_alloc();
    check(at < events.size());
    void* pointer = mem::new_delete_resource()->allocate(bytes, alignment);
    events[at] = {pointer, bytes, alignment, true};
    ++live;
    return pointer;
  }
  void do_deallocate(void* pointer, size_t bytes, size_t alignment) override {
    for (auto& e : events) if (e.live && e.pointer == pointer) {
      check(e.bytes == bytes && e.alignment == alignment);
      e.live = false;
      --live;
      mem::new_delete_resource()->deallocate(pointer, bytes, alignment);
      return;
    }
    check(false);
  }
  bool do_is_equal(const mem::memory_resource& other) const noexcept override {
    auto* resource = dynamic_cast<const recording*>(&other);
    return resource && identity == resource->identity;
  }
};

int main() {
  mem::resource_ref null = nullptr;
  check(!null);
  rejects<std::invalid_argument>([&] { truffledata::tape::index_memory invalid(100, null); });
#ifdef __APPLE__
  check(null.is_equal(mem::resource_ref{}));
  check(!null.is_equal(mem::new_delete_resource()));
  check(!mem::resource_ref(static_cast<mem::memory_resource*>(nullptr)));
  check(!mem::resource_ref(static_cast<std::pmr::memory_resource*>(nullptr)));
  check(mem::detail::select_default_resource(nullptr).is_equal(mem::new_delete_resource()));
  check(!mem::detail::select_default_resource(counted_getter));
  check(!mem::detail::select_default_resource(counted_getter));
  check(getter_calls == 2);
#endif
  recording a(1), equivalent(1), b(2);
  mem::resource_ref ref = &a;
  check(equal(ref, &a) && equal(ref, &equivalent) && !equal(ref, &b));
  auto copy = ref;
  auto moved = std::move(copy);
  check(equal(moved, ref) && a.calls == 0);
  for (size_t alignment : {size_t(1), size_t(8), size_t(16), size_t(64), size_t(4096)}) {
    for (size_t bytes : {size_t(0), size_t(1), size_t(67)}) {
      void* p = ref->allocate(bytes, alignment);
      check(reinterpret_cast<uintptr_t>(p) % alignment == 0);
      ref->deallocate(p, bytes, alignment);
    }
  }
  check(a.live == 0);
  a.fail_at = a.calls;
  rejects<std::bad_alloc>([&] { ref->allocate(8, 8); });
  rejects<std::bad_alloc>([] { mem::null_memory_resource()->allocate(0, 1); });
  a.fail_at = SIZE_MAX;
  using allocator = mem::resource_allocator<int>;
  using traits = std::allocator_traits<allocator>;
  static_assert(!traits::propagate_on_container_copy_assignment::value);
  static_assert(!traits::propagate_on_container_move_assignment::value);
  static_assert(!traits::propagate_on_container_swap::value);
  static_assert(!traits::is_always_equal::value);
  allocator alloc(&a);
  mem::resource_allocator<double> rebound(alloc);
  check(rebound == mem::resource_allocator<double>(&a));
  size_t before = a.calls;
  rejects<std::bad_alloc>([&] { alloc.allocate(std::numeric_limits<size_t>::max() / sizeof(int) + 1); });
  check(a.calls == before);
  {
    void* zero = alloc.allocate(0);
    alloc.deallocate(static_cast<int*>(zero), 0);
    a.fail_at = a.calls;
    mem::vector<int> failing(alloc);
    rejects<std::bad_alloc>([&] { failing.push_back(42); });
    check(failing.empty() && a.live == 0);
    a.fail_at = SIZE_MAX;
  }
  allocator selected = traits::select_on_container_copy_construction(alloc);
  check(selected == allocator(mem::get_default_resource()));
  {
    mem::vector<int> left(alloc), right(alloc);
    left.push_back(7); right.push_back(9);
    left.swap(right);
    check(left[0] == 9 && right[0] == 7);
    mem::vector<int> copied(left);
    check(copied[0] == 9 && copied.get_allocator() == allocator(mem::get_default_resource()));
    mem::vector<int> assigned{allocator(&b)};
    assigned = left;
    check(assigned[0] == 9 && assigned.get_allocator() == allocator(&b));
    assigned = std::move(right);
    check(assigned[0] == 7 && assigned.get_allocator() == allocator(&b));
  }
  check(a.live == 0 && b.live == 0);
}
