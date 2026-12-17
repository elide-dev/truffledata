#ifndef TRUFFLEDATA_JSON_SESSION_H
#define TRUFFLEDATA_JSON_SESSION_H
#include "json/native/decoder.h"
#include "tape/native/text_arena.h"
#include <optional>

namespace truffledata::json {

// Owner of a published JsonResult (td_json_decode documents, retained session results and
// td_json_result_myna conversions).
struct result_owner {
  virtual ~result_owner() = default;
  // Destroys and frees this owner through the allocator that created it.
  virtual void destroy() noexcept = 0;
};

// Thread-confined decode context: one stage-1 parser, padded input, and capacity-retained writer
// arrays reused across documents. A decoded document is borrowed: valid until the next call on the
// session. retain() moves the document's arena blocks and input into an independent owner.
class session final {
public:
  // Large inputs and parsers that grew past this are released before the next decode.
  static constexpr size_t retained_input_limit = size_t(1) << 20;

  struct document_view {
    // Null for a validate-only document.
    const td_tape_view* tape;
    size_t input_length;
    size_t index_allocations;  // Upstream allocations made by this decode.
  };

  // A retained document: arena storage, input buffer and the descriptor that points into them.
  class retained final : public result_owner {
    memory::resource_ref upstream_;
    tape::block_arena::storage storage_;
    char* input_;
    size_t input_capacity_;
    size_t bytes_;
  public:
    td_tape_view tape;
    retained(memory::resource_ref upstream, tape::block_arena::storage storage, size_t bytes,
             char* input, size_t input_capacity, td_tape_view tape)
        : upstream_(upstream), storage_(std::move(storage)), input_(input),
          input_capacity_(input_capacity), bytes_(bytes), tape(tape) {}
    // Index bytes (arena blocks and large allocations) now owned by this document.
    size_t bytes() const { return bytes_; }
    // The published compact descriptor.
    const void* descriptor() const {
      return &tape;
    }
    ~retained() override {
      if (input_) upstream_->deallocate(input_, input_capacity_, alignof(std::max_align_t));
    }
    void destroy() noexcept override {
      auto upstream = upstream_;
      this->~retained();
      upstream->deallocate(this, sizeof(retained), alignof(retained));
    }
  };

private:
  memory::resource_ref upstream_;
  myna::value_limits values_;
  tape::storage_limits storage_;
  tape::index_memory memory_;
  tape::block_arena arena_;
  stage1_index parser_;
  std::optional<tape::structural_writer> writer_;
  std::optional<structural_null_writer> validator_;
  tape::arena_vec<uint64_t> text_table_;
  char* input_ = nullptr;
  size_t input_capacity_ = 0;
  size_t input_length_ = 0;
  tape::key_shape_cache shapes_;
  td_tape_view view_{};
  bool live_ = false;

  void free_input() noexcept {
    if (input_) upstream_->deallocate(input_, input_capacity_, alignof(std::max_align_t));
    input_ = nullptr;
    input_capacity_ = 0;
  }
  // Ensures the input buffer holds `length` bytes plus simdjson's padding.
  void reserve_checked(size_t length) {
    if (length > UINT32_MAX || length > storage_.input_bytes) throw std::length_error("JSON input limit");
    size_t need = length + simdjson::SIMDJSON_PADDING;
    if (need > input_capacity_) {
      free_input();
      input_ = static_cast<char*>(upstream_->allocate(need, alignof(std::max_align_t)));
      input_capacity_ = need;
    }
  }
  void drop_arrays() noexcept {
    writer_.reset(); validator_.reset(); text_table_.forget();
    arena_.reset();
  }
  // Borrowed arrays survive ordinary reuse. A retained/oversized document gives up its storage.
  void recycle() noexcept {
    live_ = false;
    if (input_capacity_ > retained_input_limit) drop_arrays();
    else {
      if (writer_) writer_->clear();
      if (validator_) validator_->clear();
      text_table_.truncate(0);
    }
    if (input_capacity_ > retained_input_limit) free_input();
    parser_.release_above(retained_input_limit);
  }

  document_view walk_indexed(size_t length, bool validate_only, bool directories,
                             const uint32_t* indexes, uint32_t count, uint32_t origin = 0) {
    size_t before = memory_.allocations();
    try {
      auto decode = [&](auto& writer) {
        writer.shapes(&shapes_);
        if constexpr (std::decay_t<decltype(writer)>::retains_values) writer.directories(directories);
        writer.input({input_, length});
        writer.reserve_structural(count, length);
        stage2_walk<std::decay_t<decltype(writer)>> walk(reinterpret_cast<const uint8_t*>(input_), length,
                                                         indexes, count, writer, origin);
        walk.run();
      };
      // The previous borrow has ended. Rewind the same blocks on a mode change
      // so validation scratch never competes with a dormant tape for the index budget.
      if (validate_only) {
        if (!validator_) {
          if (writer_) drop_arrays();
          validator_.emplace(&arena_, values_);
        }
        decode(*validator_);
      } else {
        if (!writer_) {
          if (validator_) drop_arrays();
          writer_.emplace(&arena_, values_);
        }
        decode(*writer_);
        view_ = writer_->view();
      }
    } catch (...) { recycle(); throw; }
    size_t allocations = memory_.allocations() - before;
    live_ = !validate_only;
    return {validate_only ? nullptr : &view_, length, allocations};
  }

  document_view walk_structural(size_t length, bool validate_only, bool directories) {
    try { parser_.run(reinterpret_cast<const uint8_t*>(input_), length); }
    catch (...) { recycle(); throw; }
    return walk_indexed(length, validate_only, directories, parser_.indexes(), parser_.size());
  }

public:
  session(myna::value_limits values, tape::storage_limits storage,
          memory::resource_ref upstream = memory::get_default_resource())
      : upstream_(upstream), values_(values), storage_(storage),
        memory_(storage.index_bytes, upstream), arena_(&memory_) {
    if (values.depth > 128) throw std::invalid_argument("JSON depth limit above 128");
  }
  session(const session&) = delete;
  session& operator=(const session&) = delete;
  ~session() {
    arena_.release_all();
    free_input();
  }

  // Decodes one document into the session. Invalidates the previous borrowed document. On any
  // exception the session holds no document and stays reusable. `validate_only` runs the same walk
  // and checks and keeps nothing (the view's descriptors are null; the session holds no document).
  //
  // Input encodings (Task D3): UTF-8 is copied; UTF-16LE (`bytes` even, `data` 2-byte aligned) is
  // validated by simdutf (an unpaired surrogate is std::invalid_argument, i.e. a syntax error) and
  // transcoded; Latin-1 is transcoded (every byte is one code point). Limits apply to the UTF-8
  // length, which is what spans and the tape describe.
  enum class encoding { utf8, utf16le, latin1 };
  document_view decode(const char* data, size_t bytes, encoding input = encoding::utf8, bool validate_only = false, bool directories = true) {
    recycle();
    size_t length;
    // A previous decode can leave enough space even for the maximum expansion.
    // Only use single-pass conversions when that bound fits before the padding.
    size_t capacity = input_ ? input_capacity_ - simdjson::SIMDJSON_PADDING : 0;
    if (input == encoding::utf16le) {
      if (bytes % 2) throw std::invalid_argument("odd UTF-16 input length");
      const auto* units = reinterpret_cast<const char16_t*>(data);
      if (bytes && bytes / 2 <= capacity / 3) {
        auto result = simdutf::convert_utf16le_to_utf8_with_errors(units, bytes / 2, input_);
        if (result.error != simdutf::error_code::SUCCESS) throw std::invalid_argument("unpaired UTF-16 surrogate");
        length = result.count;
      } else {
        if (!simdutf::validate_utf16le(units, bytes / 2)) throw std::invalid_argument("unpaired UTF-16 surrogate");
        length = simdutf::utf8_length_from_utf16le(units, bytes / 2);
        reserve_checked(length);
        if (simdutf::convert_valid_utf16le_to_utf8(units, bytes / 2, input_) != length)
          throw std::logic_error("JSON input transcoding");
      }
    } else if (input == encoding::latin1) {
      if (bytes && bytes <= capacity / 2) {
        length = simdutf::convert_latin1_to_utf8(data, bytes, input_);
      } else {
        length = simdutf::utf8_length_from_latin1(data, bytes);
        reserve_checked(length);
        if (simdutf::convert_latin1_to_utf8(data, bytes, input_) != length)
          throw std::logic_error("JSON input transcoding");
      }
    } else {
      length = bytes;
      reserve_checked(length);
      std::memcpy(input_, data, length);
    }
    std::memset(input_ + length, 0, simdjson::SIMDJSON_PADDING);
    input_length_ = length;
    return walk_structural(length, validate_only, directories);
  }

  // A stream may test its previous structural extent only inside existing capacity. This
  // prevents an incorrect extent hint from allocating or exhausting an otherwise valid root's
  // index budget before the grammar rejects the hint and retries the exact extent.
  bool can_decode_streamed(size_t length, uint32_t count, bool directories = false) const {
    return writer_ && input_capacity_ <= retained_input_limit
        && length <= input_capacity_ && simdjson::SIMDJSON_PADDING <= input_capacity_ - length
        && writer_->has_structural_capacity(count, length, directories);
  }

  // A complete root from the stream's already-validated stage-1 index. Its bytes are copied
  // before emission, so borrowed and retained results never reference the carry-over buffer.
  // `origin` rebases the batch's structural offsets onto this document's retained input.
  document_view decode_streamed(const char* data, size_t length, const uint32_t* indexes,
                                 uint32_t count, uint32_t origin, bool directories = false) {
    recycle();
    reserve_checked(length);
    std::memcpy(input_, data, length);
    std::memset(input_ + length, 0, simdjson::SIMDJSON_PADDING);
    input_length_ = length;
    return walk_indexed(length, false, directories, indexes, count, origin);
  }

  // Writes the live document's text arena (Task D2, text_arena.h) into `out`; the table (one entry
  // per word) lives in the session arena until the next decode.
  // Returns the bytes used, or text_too_small after dropping the document (the session stays
  // reusable). On an exception the document is dropped too.
  size_t write_text(uint8_t* out, size_t capacity, const uint64_t*& table) {
    if (!live_) throw std::logic_error("no JSON session document");
    try {
      size_t count = view_.word_count;
      if (!count) count = 1;
      text_table_.truncate(0);
      auto* entries = text_table_.extend(&arena_, count);
      size_t used = tape::write_text_arena(view_, entries, out, capacity);
      if (used == tape::text_too_small) recycle();
      table = entries;
      return used;
    } catch (...) {
      recycle();
      throw;
    }
  }

  bool live() const { return live_; }
  // Invalidates the borrowed document without freeing: O(1), no allocation, no exception.
  void reset() noexcept { live_ = false; }

  // Moves the live document's blocks and input into a new owner, O(blocks), without copying.
  retained* retain() {
    if (!live_) throw std::logic_error("no JSON session document");
    if (view_.flags & TD_TAPE_NO_DIRECTORIES) {
      writer_->build_directories(); view_ = writer_->view();
    }
    void* raw = upstream_->allocate(sizeof(retained), alignof(retained));
    tape::block_arena::storage storage;
    size_t bytes = arena_.detach(storage, upstream_);
    memory_.forget(bytes);
    // A fresh allocation after detach must still fit a single-block budget.
    // Geometric growth would otherwise double the next request on every retain.
    if (storage_.index_bytes < tape::block_arena::max_block) arena_.hint(tape::block_arena::min_block);
    auto* owner = new (raw) retained(upstream_, std::move(storage), bytes, input_, input_capacity_, view_);
    input_ = nullptr;
    input_capacity_ = 0;
    live_ = false;
    writer_.reset(); text_table_.forget();
    return owner;
  }

  // The live compact document's descriptor; valid only while live().
  const td_tape_view& view() const { return view_; }
  size_t input_length() const { return input_length_; }
  size_t parser_capacity() const { return parser_.capacity(); }
  size_t input_capacity() const { return input_capacity_; }
  const tape::index_memory& memory() const { return memory_; }
  // The allocator behind the session's input buffer and arena (streams buffer through it too).
  memory::resource_ref upstream() const { return upstream_; }
  size_t arena_blocks() const { return arena_.blocks(); }
};
} // namespace truffledata::json
#endif
