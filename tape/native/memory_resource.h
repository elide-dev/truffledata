#ifndef TRUFFLEDATA_TAPE_MEMORY_H
#define TRUFFLEDATA_TAPE_MEMORY_H

#include <cstddef>
#include <cstdint>
#include <limits>
#include <memory_resource>
#include <new>
#include <type_traits>
#include <vector>

namespace truffledata::memory {

#ifndef __APPLE__
using memory_resource = std::pmr::memory_resource;
using resource_ref = std::pmr::memory_resource*;
inline resource_ref get_default_resource() noexcept { return std::pmr::get_default_resource(); }
inline resource_ref new_delete_resource() noexcept { return std::pmr::new_delete_resource(); }
inline resource_ref null_memory_resource() noexcept { return std::pmr::null_memory_resource(); }
template<class T> using resource_allocator = std::pmr::polymorphic_allocator<T>;
template<class T> using vector = std::pmr::vector<T>;
#else

// No system PMR base: its destructor and RTTI require macOS 14.
class memory_resource {
public:
  constexpr memory_resource() noexcept = default;
  virtual ~memory_resource() = default;
  void* allocate(size_t bytes, size_t alignment = alignof(std::max_align_t)) {
    return do_allocate(bytes, alignment);
  }
  void deallocate(void* pointer, size_t bytes, size_t alignment = alignof(std::max_align_t)) {
    do_deallocate(pointer, bytes, alignment);
  }
  bool is_equal(const memory_resource& other) const noexcept { return do_is_equal(other); }
protected:
  virtual void* do_allocate(size_t bytes, size_t alignment) = 0;
  virtual void do_deallocate(void* pointer, size_t bytes, size_t alignment) = 0;
  virtual bool do_is_equal(const memory_resource& other) const noexcept = 0;
};

static_assert(alignof(memory_resource) >= 2 && alignof(std::pmr::memory_resource) >= 2);
static_assert(sizeof(memory_resource) == sizeof(std::pmr::memory_resource));
static_assert(alignof(memory_resource) == alignof(std::pmr::memory_resource));

class resource_ref {
  uintptr_t bits_ = 0;
  bool system() const noexcept { return (bits_ & uintptr_t(1)) != 0; }
  memory_resource* private_pointer() const noexcept { return reinterpret_cast<memory_resource*>(bits_); }
  std::pmr::memory_resource* system_pointer() const noexcept {
    return reinterpret_cast<std::pmr::memory_resource*>(bits_ & ~uintptr_t(1));
  }
public:
  resource_ref() noexcept = default;
  resource_ref(std::nullptr_t) noexcept {}
  resource_ref(memory_resource* resource) noexcept : bits_(reinterpret_cast<uintptr_t>(resource)) {}
  resource_ref(std::pmr::memory_resource* resource) noexcept
      : bits_(resource ? reinterpret_cast<uintptr_t>(resource) | uintptr_t(1) : 0) {}
  explicit operator bool() const noexcept { return bits_ != 0; }
  const resource_ref* operator->() const noexcept { return this; }
  void* allocate(size_t bytes, size_t alignment = alignof(std::max_align_t)) const {
    return system() ? system_pointer()->allocate(bytes, alignment) : private_pointer()->allocate(bytes, alignment);
  }
  void deallocate(void* pointer, size_t bytes, size_t alignment = alignof(std::max_align_t)) const {
    if (system()) system_pointer()->deallocate(pointer, bytes, alignment);
    else private_pointer()->deallocate(pointer, bytes, alignment);
  }
  bool is_equal(resource_ref other) const noexcept {
    if (bits_ == other.bits_) return true;
    if (!bits_ || !other.bits_ || system() != other.system()) return false;
    return system() ? system_pointer()->is_equal(*other.system_pointer())
                    : private_pointer()->is_equal(*other.private_pointer());
  }
};

static_assert(sizeof(resource_ref) == sizeof(void*));
static_assert(alignof(resource_ref) == alignof(void*));
static_assert(std::is_trivially_copyable_v<resource_ref>);

namespace detail {
class new_delete_resource final : public memory_resource {
  void* do_allocate(size_t bytes, size_t alignment) override {
    if (alignment > __STDCPP_DEFAULT_NEW_ALIGNMENT__) return ::operator new(bytes, std::align_val_t(alignment));
    return ::operator new(bytes);
  }
  void do_deallocate(void* pointer, size_t, size_t alignment) override {
    if (alignment > __STDCPP_DEFAULT_NEW_ALIGNMENT__) ::operator delete(pointer, std::align_val_t(alignment));
    else ::operator delete(pointer);
  }
  bool do_is_equal(const memory_resource& other) const noexcept override { return this == &other; }
};
class null_resource final : public memory_resource {
  void* do_allocate(size_t, size_t) override { throw std::bad_alloc(); }
  void do_deallocate(void*, size_t, size_t) override {}
  bool do_is_equal(const memory_resource& other) const noexcept override { return this == &other; }
};
} // namespace detail

inline resource_ref new_delete_resource() noexcept {
  [[clang::no_destroy]] static detail::new_delete_resource resource;
  return &resource;
}
inline resource_ref null_memory_resource() noexcept {
  [[clang::no_destroy]] static detail::null_resource resource;
  return &resource;
}

// The assembler label is the physical Mach-O spelling, including its leading underscore.
extern "C" std::pmr::memory_resource* system_default_resource() noexcept
    __asm__("__ZNSt3__13pmr20get_default_resourceEv") __attribute__((weak_import));

namespace detail {
using system_getter = std::pmr::memory_resource* (*)() noexcept;
inline resource_ref select_default_resource(system_getter getter) noexcept {
  return getter ? resource_ref(getter()) : truffledata::memory::new_delete_resource();
}
} // namespace detail

inline resource_ref get_default_resource() noexcept {
  return detail::select_default_resource(system_default_resource);
}

template<class T> class resource_allocator {
  resource_ref resource_;
public:
  using value_type = T;
  using propagate_on_container_copy_assignment = std::false_type;
  using propagate_on_container_move_assignment = std::false_type;
  using propagate_on_container_swap = std::false_type;
  using is_always_equal = std::false_type;

  resource_allocator() noexcept : resource_(get_default_resource()) {}
  resource_allocator(resource_ref resource) noexcept : resource_(resource) {}
  resource_allocator(memory_resource* resource) noexcept : resource_(resource) {}
  resource_allocator(std::pmr::memory_resource* resource) noexcept : resource_(resource) {}
  template<class U> resource_allocator(const resource_allocator<U>& other) noexcept : resource_(other.resource()) {}
  T* allocate(size_t count) {
    if (count > std::numeric_limits<size_t>::max() / sizeof(T)) throw std::bad_array_new_length();
    return static_cast<T*>(resource_->allocate(count * sizeof(T), alignof(T)));
  }
  void deallocate(T* pointer, size_t count) { resource_->deallocate(pointer, count * sizeof(T), alignof(T)); }
  resource_ref resource() const noexcept { return resource_; }
  resource_allocator select_on_container_copy_construction() const noexcept { return resource_allocator(); }
  template<class U> bool operator==(const resource_allocator<U>& other) const noexcept {
    return resource_.is_equal(other.resource());
  }
  template<class U> bool operator!=(const resource_allocator<U>& other) const noexcept { return !(*this == other); }
};
template<class T> using vector = std::vector<T, resource_allocator<T>>;
#endif

} // namespace truffledata::memory
#endif
