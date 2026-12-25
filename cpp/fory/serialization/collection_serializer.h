/*
 * Licensed to the Apache Software Foundation (ASF) under one
 * or more contributor license agreements.  See the NOTICE file
 * distributed with this work for additional information
 * regarding copyright ownership.  The ASF licenses this file
 * to you under the Apache License, Version 2.0 (the
 * "License"); you may not use this file except in compliance
 * with the License.  You may obtain a copy of the License at
 *
 *   http://www.apache.org/licenses/LICENSE-2.0
 *
 * Unless required by applicable law or agreed to in writing,
 * software distributed under the License is distributed on an
 * "AS IS" BASIS, WITHOUT WARRANTIES OR CONDITIONS OF ANY
 * KIND, either express or implied.  See the License for the
 * specific language governing permissions and limitations
 * under the License.
 */

#pragma once

#include "fory/serialization/array_serializer.h"
#include "fory/serialization/serializer.h"
#include <array>
#include <cstdint>
#include <cstring>
#include <deque>
#include <forward_list>
#include <limits>
#include <list>
#include <set>
#include <type_traits>
#include <typeindex>
#include <unordered_set>
#include <vector>

namespace fory {
namespace serialization {

// ============================================================================
// Collection Header Constants
// ============================================================================

/// Collection header bit flags (per xlang spec section 5.4.4)
constexpr uint8_t COLL_TRACKING_REF = 0b0001;
constexpr uint8_t COLL_HAS_NULL = 0b0010;
constexpr uint8_t COLL_DECL_ELEMENT_TYPE = 0b0100;
constexpr uint8_t COLL_IS_SAME_TYPE = 0b1000;

namespace detail {

FORY_ALWAYS_INLINE bool reserve_primitive_vector(WriteContext &ctx,
                                                 uint64_t body_size) {
  Buffer &buffer = ctx.buffer();
  const uint64_t required_size =
      static_cast<uint64_t>(buffer.writer_index()) + 8 + body_size;
  if (FORY_PREDICT_FALSE(required_size >=
                         std::numeric_limits<uint32_t>::max())) {
    ctx.set_error(Error::invalid("Vector write exceeds uint32_t buffer range"));
    return false;
  }
  // The uint32 encoder may make an eight-byte physical store for a five-byte
  // value. Reserve that physical extent together with the complete body.
  buffer.grow(static_cast<uint32_t>(8 + body_size));
  return true;
}

} // namespace detail

// ============================================================================
// Collection Header
// ============================================================================

/// Collection elements header encoding per xlang spec section 5.4.4.
struct CollectionHeader {
  bool track_ref;
  bool has_null;
  bool is_declared_type;
  bool is_same_type;

  /// encode header to single byte
  inline uint8_t encode() const {
    uint8_t header = 0;
    if (track_ref)
      header |= 0b0001;
    if (has_null)
      header |= 0b0010;
    if (is_declared_type)
      header |= 0b0100;
    if (is_same_type)
      header |= 0b1000;
    return header;
  }

  /// Decode header from single byte
  static inline CollectionHeader decode(uint8_t byte) {
    return {
        (byte & 0b0001) != 0, // track_ref
        (byte & 0b0010) != 0, // has_null
        (byte & 0b0100) != 0, // is_declared_type
        (byte & 0b1000) != 0, // is_same_type
    };
  }
};

// ============================================================================
// Collection Serialization Helpers
// ============================================================================

/// Check if we need to write type info for a collection element type.
template <typename T> inline constexpr bool need_type_for_collection_elem() {
  constexpr TypeId tid = Serializer<T>::type_id;
  return is_struct_type(tid) || is_ext_type(tid);
}

template <typename T>
FORY_ALWAYS_INLINE const TypeInfo *
read_collection_element_type_info(ReadContext &ctx) {
  using ElemType = nullable_element_t<T>;
  constexpr TypeId expected_tid = Serializer<ElemType>::type_id;
  if constexpr (is_struct_type(expected_tid)) {
    if (ctx.is_compatible()) {
      return ctx.template read_compatible_struct_meta_for<ElemType>(
          ctx.error());
    }
    ctx.template read_non_compatible_struct_type_info_for<ElemType>(
        ctx.error());
    return nullptr;
  } else if constexpr (std::is_enum_v<ElemType>) {
    ctx.template read_enum_type_info_for<ElemType>(ctx.error());
    return nullptr;
  } else if constexpr (is_union_type(expected_tid)) {
    ctx.template read_union_type_info_for<ElemType>(ctx.error());
    return nullptr;
  } else if constexpr (is_ext_type(expected_tid)) {
    ctx.template read_ext_type_info_for<ElemType>(ctx.error());
    return nullptr;
  } else {
    const TypeInfo *type_info = ctx.read_any_type_info(ctx.error());
    if (FORY_PREDICT_FALSE(ctx.has_error())) {
      return nullptr;
    }
    constexpr uint32_t expected = static_cast<uint32_t>(expected_tid);
    if (FORY_PREDICT_FALSE(!type_id_matches(type_info->type_id, expected))) {
      ctx.set_error(Error::type_mismatch(type_info->type_id, expected));
      return nullptr;
    }
    return type_info;
  }
}

/// write collection data for non-polymorphic, non-shared-ref elements.
template <typename T, typename Container>
inline void write_collection_data_fast(const Container &coll, WriteContext &ctx,
                                       bool has_generics, uint32_t length) {
  static_assert(!is_polymorphic_v<T>,
                "Fast path is for non-polymorphic types only");
  static_assert(!is_shared_ref_v<T>,
                "Fast path is for non-shared-ref types only");

  // write length
  ctx.write_var_uint32(length);

  if (length == 0) {
    return;
  }

  // Check for null elements
  bool has_null = false;
  if constexpr (is_nullable_v<T>) {
    for (const auto &elem : coll) {
      if (is_null_value(elem)) {
        has_null = true;
        break;
      }
    }
  }

  // Build header bitmap
  uint8_t bitmap = COLL_IS_SAME_TYPE;
  if (has_null) {
    bitmap |= COLL_HAS_NULL;
  }

  // Determine if element type is declared
  using ElemType = nullable_element_t<T>;
  bool is_elem_declared =
      has_generics && !need_type_for_collection_elem<ElemType>();
  if (is_elem_declared) {
    bitmap |= COLL_DECL_ELEMENT_TYPE;
  }

  // write header
  ctx.write_uint8(bitmap);

  // write element type info if not declared
  if (!is_elem_declared) {
    Serializer<ElemType>::write_type_info(ctx);
  }

  // write elements
  if constexpr (is_nullable_v<T>) {
    using Inner = nullable_element_t<T>;
    if (has_null) {
      for (const auto &elem : coll) {
        if (is_null_value(elem)) {
          ctx.write_int8(NULL_FLAG);
        } else {
          ctx.write_int8(NOT_NULL_VALUE_FLAG);
          if (is_elem_declared) {
            Serializer<Inner>::write_data(deref_nullable(elem), ctx);
          } else {
            Serializer<Inner>::write(deref_nullable(elem), ctx, RefMode::None,
                                     false);
          }
        }
      }
    } else {
      for (const auto &elem : coll) {
        if (is_elem_declared) {
          Serializer<Inner>::write_data(deref_nullable(elem), ctx);
        } else {
          Serializer<Inner>::write(deref_nullable(elem), ctx, RefMode::None,
                                   false);
        }
      }
    }
  } else {
    for (const auto &elem : coll) {
      if (is_elem_declared) {
        if constexpr (is_generic_type_v<T>) {
          Serializer<T>::write_data_generic(elem, ctx, true);
        } else {
          Serializer<T>::write_data(elem, ctx);
        }
      } else {
        Serializer<T>::write(elem, ctx, RefMode::None, false);
      }
    }
  }
}

template <typename T, typename Container>
inline void write_collection_data_fast(const Container &coll, WriteContext &ctx,
                                       bool has_generics) {
  const uint64_t size = coll.size();
  if (FORY_PREDICT_FALSE(size > std::numeric_limits<uint32_t>::max())) {
    ctx.set_error(Error::invalid("Collection size exceeds uint32_t range"));
    return;
  }
  write_collection_data_fast<T>(coll, ctx, has_generics,
                                static_cast<uint32_t>(size));
}

/// write collection data for polymorphic or shared-ref elements.
template <typename T, typename Container>
inline void write_collection_data_slow(const Container &coll, WriteContext &ctx,
                                       bool has_generics, uint32_t length) {
  // write length
  ctx.write_var_uint32(length);

  if (length == 0) {
    return;
  }

  constexpr bool elem_is_polymorphic = is_polymorphic_v<T>;
  constexpr bool elem_is_shared_ref = is_shared_ref_v<T>;
  constexpr bool elem_is_smart_ptr =
      is_std_shared_ptr_v<T> || is_std_unique_ptr_v<T>;

  using ElemType = nullable_element_t<T>;
  bool is_elem_declared =
      has_generics && !need_type_for_collection_elem<ElemType>();

  // Scan collection to determine header flags
  bool has_null = false;
  bool is_same_type = true;
  std::type_index first_type{typeid(void)};
  bool first_type_set = false;

  for (const auto &raw_elem : coll) {
    const T &elem = raw_elem;
    // Check for nulls
    if constexpr (is_nullable_v<T>) {
      if (is_null_value(elem)) {
        has_null = true;
        continue;
      }
    }
    // Check runtime types for polymorphic elements
    if constexpr (elem_is_polymorphic) {
      if (is_same_type) {
        auto concrete_id = get_concrete_type_id(elem);
        if (!first_type_set) {
          first_type = concrete_id;
          first_type_set = true;
        } else if (concrete_id != first_type) {
          is_same_type = false;
        }
      }
    }
  }

  // If all polymorphic elements are null, treat as heterogeneous
  if constexpr (elem_is_polymorphic) {
    if (is_same_type && !first_type_set) {
      is_same_type = false;
    }
  }

  // Build header bitmap
  uint8_t bitmap = 0;
  if (has_null) {
    bitmap |= COLL_HAS_NULL;
  }
  if (is_elem_declared && !elem_is_polymorphic) {
    bitmap |= COLL_DECL_ELEMENT_TYPE;
  }
  if (is_same_type) {
    bitmap |= COLL_IS_SAME_TYPE;
  }
  // Only set TRACKING_REF if element is shared ref AND global ref tracking is
  // enabled
  if constexpr (elem_is_shared_ref) {
    if (ctx.track_ref()) {
      bitmap |= COLL_TRACKING_REF;
    }
  }

  // write header
  ctx.write_uint8(bitmap);

  // write element type info if IS_SAME_TYPE && !IS_DECL_ELEMENT_TYPE
  const TypeInfo *elem_type_info = nullptr;
  Harness::WriteDataFn elem_writer = nullptr;
  if (is_same_type && !(bitmap & COLL_DECL_ELEMENT_TYPE)) {
    if constexpr (elem_is_polymorphic) {
      // write concrete type info for polymorphic elements
      auto type_info_res = ctx.type_resolver().get_type_info(first_type);
      if (FORY_PREDICT_FALSE(!type_info_res.ok())) {
        ctx.set_error(std::move(type_info_res).error());
        return;
      }
      elem_type_info = type_info_res.value();
      auto write_res =
          ctx.write_any_type_info(elem_type_info->type_id, first_type);
      if (FORY_PREDICT_FALSE(!write_res.ok())) {
        ctx.set_error(std::move(write_res).error());
        return;
      }
      if constexpr (elem_is_smart_ptr) {
        elem_writer = elem_type_info->harness.write_data_fn;
      }
    } else {
      Serializer<ElemType>::write_type_info(ctx);
    }
  }

  // Determine if we're actually tracking refs for this collection
  const bool tracking_refs = (bitmap & COLL_TRACKING_REF) != 0;

  // write elements
  if (is_same_type) {
    // All elements have same type - type info written once above
    if (tracking_refs) {
      // Track refs - write ref flag per element per xlang spec
      for (const auto &raw_elem : coll) {
        const T &elem = raw_elem;
        if constexpr (elem_is_polymorphic && elem_is_smart_ptr) {
          Serializer<T>::write_with_data(elem, ctx, RefMode::Tracking,
                                         elem_writer, has_generics);
        } else {
          Serializer<T>::write(elem, ctx, RefMode::Tracking, false,
                               has_generics);
        }
      }
    } else if (!has_null) {
      // No nulls, no ref tracking - write data directly without null flag
      for (const auto &raw_elem : coll) {
        const T &elem = raw_elem;
        if constexpr (elem_is_polymorphic && elem_is_smart_ptr) {
          Serializer<T>::write_with_data(elem, ctx, RefMode::None, elem_writer,
                                         has_generics);
        } else if constexpr (is_nullable_v<T>) {
          using Inner = nullable_element_t<T>;
          Serializer<Inner>::write_data(deref_nullable(elem), ctx);
        } else if constexpr (elem_is_shared_ref) {
          // For shared_ptr, use write_data which handles polymorphic types
          Serializer<T>::write_data(elem, ctx);
        } else {
          if constexpr (is_generic_type_v<T>) {
            Serializer<T>::write_data_generic(elem, ctx, has_generics);
          } else {
            Serializer<T>::write_data(elem, ctx);
          }
        }
      }
    } else {
      // Has null elements - write with null flag
      for (const auto &raw_elem : coll) {
        const T &elem = raw_elem;
        if constexpr (elem_is_polymorphic && elem_is_smart_ptr) {
          Serializer<T>::write_with_data(elem, ctx, RefMode::NullOnly,
                                         elem_writer, has_generics);
        } else {
          Serializer<T>::write(elem, ctx, RefMode::NullOnly, false,
                               has_generics);
        }
      }
    }
  } else {
    // Heterogeneous types - write type info per element
    if (tracking_refs) {
      // Track refs - write ref flag + type info per element
      for (const auto &raw_elem : coll) {
        const T &elem = raw_elem;
        Serializer<T>::write(elem, ctx, RefMode::Tracking, true, has_generics);
      }
    } else if (!has_null) {
      // No nulls - write without null flag (RefMode::None)
      for (const auto &raw_elem : coll) {
        const T &elem = raw_elem;
        Serializer<T>::write(elem, ctx, RefMode::None, true, has_generics);
      }
    } else {
      // Has null elements - write with null flag (RefMode::NullOnly)
      for (const auto &raw_elem : coll) {
        const T &elem = raw_elem;
        Serializer<T>::write(elem, ctx, RefMode::NullOnly, true, has_generics);
      }
    }
  }
}

template <typename T, typename Container>
inline void write_collection_data_slow(const Container &coll, WriteContext &ctx,
                                       bool has_generics) {
  const uint64_t size = coll.size();
  if (FORY_PREDICT_FALSE(size > std::numeric_limits<uint32_t>::max())) {
    ctx.set_error(Error::invalid("Collection size exceeds uint32_t range"));
    return;
  }
  write_collection_data_slow<T>(coll, ctx, has_generics,
                                static_cast<uint32_t>(size));
}

// Helper trait to detect if container has push_back
template <typename Container, typename T, typename = void>
struct has_push_back : std::false_type {};

template <typename Container, typename T>
struct has_push_back<Container, T,
                     std::void_t<decltype(std::declval<Container>().push_back(
                         std::declval<T>()))>> : std::true_type {};

template <typename Container, typename T>
inline constexpr bool has_push_back_v = has_push_back<Container, T>::value;

// Helper trait to detect if container has reserve
template <typename Container, typename = void>
struct has_reserve : std::false_type {};

template <typename Container>
struct has_reserve<Container,
                   std::void_t<decltype(std::declval<Container>().reserve(0))>>
    : std::true_type {};

template <typename Container>
inline constexpr bool has_reserve_v = has_reserve<Container>::value;

template <bool ElementReadAlwaysAdvances = false, typename Container>
inline bool reserve_collection(Container &result, ReadContext &ctx,
                               uint32_t length) {
  // Lazy error propagation may continue into later readers; do not let that
  // path retain attacker-controlled capacity after an earlier read failure.
  if (FORY_PREDICT_FALSE(ctx.has_error())) {
    return false;
  }
  using Elem = typename Container::value_type;
  constexpr size_t elem_bytes = sizeof(Elem);
  // Portable lower-bound estimate only: STL node/header/debug-layout details
  // differ across implementations, so generic collections charge value storage.
  if (FORY_PREDICT_FALSE(static_cast<size_t>(length) >
                         std::numeric_limits<size_t>::max() / elem_bytes)) {
    ctx.set_error(Error::invalid_data(
        "graph memory estimate overflows: length=" + std::to_string(length) +
        " elementBytes=" + std::to_string(elem_bytes)));
    return false;
  }
  if (FORY_PREDICT_FALSE(!ctx.reserve_graph_memory(static_cast<size_t>(length) *
                                                   elem_bytes))) {
    return false;
  }
  uint32_t required_readable = length;
  if constexpr (!ElementReadAlwaysAdvances) {
    const size_t allowance = ctx.remaining_unbacked_container_items();
    required_readable =
        static_cast<size_t>(length) > allowance
            ? static_cast<uint32_t>(static_cast<size_t>(length) - allowance)
            : 0;
  }
  if (FORY_PREDICT_FALSE(
          !ctx.buffer().ensure_readable(required_readable, ctx.error()))) {
    return false;
  }
  if constexpr (has_reserve_v<Container>) {
    result.reserve(length);
  }
  return true;
}

template <bool ElementReadAlwaysAdvances = true, typename Alloc>
inline bool reserve_collection(std::vector<bool, Alloc> &result,
                               ReadContext &ctx, uint32_t length) {
  if (FORY_PREDICT_FALSE(ctx.has_error())) {
    return false;
  }
  const size_t element_count = static_cast<size_t>(length);
  if (FORY_PREDICT_FALSE(element_count >
                         std::numeric_limits<size_t>::max() - 7)) {
    ctx.set_error(Error::invalid_data(
        "graph memory estimate overflows: length=" + std::to_string(length) +
        " elementBits=1"));
    return false;
  }
  // std::vector<bool> owns packed bit storage even though the wire payload uses
  // one byte per bool.
  const size_t packed_bytes = (element_count + 7) / 8;
  if (FORY_PREDICT_FALSE(!ctx.reserve_graph_memory(packed_bytes))) {
    return false;
  }
  if (FORY_PREDICT_FALSE(!ctx.buffer().ensure_readable(length, ctx.error()))) {
    return false;
  }
  result.reserve(length);
  return true;
}

template <typename T, typename Container>
FORY_ALWAYS_INLINE bool
reserve_collection_for_read(Container &result, ReadContext &ctx,
                            uint32_t length, bool track_ref, bool has_null,
                            bool is_same_type, const TypeInfo *type_info) {
  bool element_read_always_advances = track_ref || has_null || !is_same_type;
  if (!element_read_always_advances) {
    if (type_info != nullptr) {
      element_read_always_advances =
          type_info->harness.read_data_always_advances;
    } else if constexpr (read_data_always_advances_v<T>) {
      element_read_always_advances = true;
    }
  }
  if (element_read_always_advances) {
    return reserve_collection<true>(result, ctx, length);
  }
  return reserve_collection(result, ctx, length);
}

// Helper to insert element into container (vector or set)
template <typename Container, typename T>
inline void collection_insert(Container &result, T &&elem) {
  if constexpr (is_forward_list_v<Container>) {
    result.push_front(std::forward<T>(elem));
  } else if constexpr (has_push_back_v<Container, T>) {
    result.push_back(std::forward<T>(elem));
  } else {
    result.insert(std::forward<T>(elem));
  }
}

template <typename T, typename Container>
inline bool read_declared_same_type_collection(Container &result,
                                               ReadContext &ctx,
                                               uint32_t length) {
  if constexpr (read_data_always_advances_v<T>) {
    for (uint32_t i = 0; i < length; ++i) {
      if (FORY_PREDICT_FALSE(ctx.has_error())) {
        return false;
      }
      auto elem = Serializer<T>::read(ctx, RefMode::None, false);
      collection_insert(result, std::move(elem));
    }
    return true;
  }

  uint32_t checkpoint_item = 0;
  uint64_t checkpoint_byte = ctx.buffer().logical_reader_index();
  for (uint32_t i = 0; i < length; ++i) {
    if (FORY_PREDICT_FALSE(ctx.has_error())) {
      return false;
    }
    auto elem = Serializer<T>::read(ctx, RefMode::None, false);
    collection_insert(result, std::move(elem));
    const uint32_t completed = i + 1;
    if ((completed & 1023U) == 0) {
      if (FORY_PREDICT_FALSE(!detail::settle_unbacked_container_items(
              ctx, completed - checkpoint_item, checkpoint_byte))) {
        return false;
      }
      checkpoint_item = completed;
      checkpoint_byte = ctx.buffer().logical_reader_index();
    }
  }
  return checkpoint_item == length ||
         detail::settle_unbacked_container_items(ctx, length - checkpoint_item,
                                                 checkpoint_byte);
}

template <typename T, typename Alloc>
inline bool
read_declared_same_type_collection(std::forward_list<T, Alloc> &result,
                                   ReadContext &ctx, uint32_t length) {
  auto tail = result.before_begin();
  uint32_t checkpoint_item = 0;
  uint64_t checkpoint_byte = 0;
  if constexpr (!read_data_always_advances_v<T>) {
    checkpoint_byte = ctx.buffer().logical_reader_index();
  }
  for (uint32_t i = 0; i < length; ++i) {
    if (FORY_PREDICT_FALSE(ctx.has_error())) {
      return false;
    }
    auto elem = Serializer<T>::read(ctx, RefMode::None, false);
    tail = result.insert_after(tail, std::move(elem));
    if constexpr (!read_data_always_advances_v<T>) {
      const uint32_t completed = i + 1;
      if ((completed & 1023U) == 0) {
        if (FORY_PREDICT_FALSE(!detail::settle_unbacked_container_items(
                ctx, completed - checkpoint_item, checkpoint_byte))) {
          return false;
        }
        checkpoint_item = completed;
        checkpoint_byte = ctx.buffer().logical_reader_index();
      }
    }
  }
  if constexpr (!read_data_always_advances_v<T>) {
    return checkpoint_item == length ||
           detail::settle_unbacked_container_items(
               ctx, length - checkpoint_item, checkpoint_byte);
  }
  return true;
}

template <typename T>
inline T read_same_type_info_element(ReadContext &ctx,
                                     const TypeInfo &type_info,
                                     Harness::ReadAsFn elem_reader) {
  if constexpr (is_polymorphic_v<T> &&
                (is_std_shared_ptr_v<T> || is_std_unique_ptr_v<T>)) {
    return Serializer<T>::template read_with_type_info<true>(
        ctx, RefMode::None, type_info, elem_reader);
  } else {
    return Serializer<T>::read_with_type_info(ctx, RefMode::None, type_info);
  }
}

template <typename T, typename = void>
struct has_type_info_read_dispatch : std::false_type {};

template <typename T>
struct has_type_info_read_dispatch<
    T, std::void_t<typename Serializer<T>::TypeInfoReadDispatch>>
    : std::true_type {};

template <bool MeasureProgress, typename Container, typename ReadFn>
FORY_ALWAYS_INLINE bool read_same_type_info_elements_loop(
    Container &result, ReadContext &ctx, uint32_t length,
    [[maybe_unused]] uint32_t &checkpoint_item,
    [[maybe_unused]] uint64_t &checkpoint_byte, ReadFn &&read_elem) {
  for (uint32_t i = 0; i < length; ++i) {
    auto elem = read_elem();
    if (FORY_PREDICT_FALSE(ctx.has_error())) {
      return false;
    }
    collection_insert(result, std::move(elem));
    if constexpr (MeasureProgress) {
      const uint32_t completed = i + 1;
      if ((completed & 1023U) == 0) {
        if (FORY_PREDICT_FALSE(!detail::settle_unbacked_container_items(
                ctx, completed - checkpoint_item, checkpoint_byte))) {
          return false;
        }
        checkpoint_item = completed;
        checkpoint_byte = ctx.buffer().logical_reader_index();
      }
    }
  }
  if constexpr (MeasureProgress) {
    return checkpoint_item == length ||
           detail::settle_unbacked_container_items(
               ctx, length - checkpoint_item, checkpoint_byte);
  }
  return true;
}

template <bool MeasureProgress, typename T, typename Container>
inline bool
read_same_type_info_collection_body(Container &result, ReadContext &ctx,
                                    uint32_t length, const TypeInfo &type_info,
                                    Harness::ReadAsFn elem_reader) {
  uint32_t checkpoint_item = 0;
  uint64_t checkpoint_byte = 0;
  if constexpr (MeasureProgress) {
    checkpoint_byte = ctx.buffer().logical_reader_index();
  }
  if constexpr (has_type_info_read_dispatch<T>::value &&
                !is_std_shared_ptr_v<T> && !is_std_unique_ptr_v<T>) {
    if (FORY_PREDICT_FALSE(ctx.has_error())) {
      return false;
    }
    const auto dispatch =
        Serializer<T>::resolve_type_info_read_dispatch(ctx, type_info);
    if (FORY_PREDICT_FALSE(ctx.has_error())) {
      return false;
    }
    if (FORY_PREDICT_TRUE(dispatch.use_fast_path)) {
      return read_same_type_info_elements_loop<MeasureProgress>(
          result, ctx, length, checkpoint_item, checkpoint_byte,
          [&ctx]() { return Serializer<T>::read_data_fast(ctx); });
    }
    return read_same_type_info_elements_loop<MeasureProgress>(
        result, ctx, length, checkpoint_item, checkpoint_byte,
        [&ctx, evolved = dispatch.evolved_type_info]() {
          return Serializer<T>::read_compatible_evolved(ctx, evolved);
        });
  }
  if (FORY_PREDICT_FALSE(ctx.has_error())) {
    return false;
  }
  return read_same_type_info_elements_loop<MeasureProgress>(
      result, ctx, length, checkpoint_item, checkpoint_byte, [&]() {
        return read_same_type_info_element<T>(ctx, type_info, elem_reader);
      });
}

template <bool MeasureProgress, typename T, typename Alloc>
inline bool read_same_type_info_collection_body(
    std::forward_list<T, Alloc> &result, ReadContext &ctx, uint32_t length,
    const TypeInfo &type_info, Harness::ReadAsFn elem_reader) {
  auto tail = result.before_begin();
  uint32_t checkpoint_item = 0;
  uint64_t checkpoint_byte = 0;
  if constexpr (MeasureProgress) {
    checkpoint_byte = ctx.buffer().logical_reader_index();
  }
  for (uint32_t i = 0; i < length; ++i) {
    if (FORY_PREDICT_FALSE(ctx.has_error())) {
      return false;
    }
    auto elem = read_same_type_info_element<T>(ctx, type_info, elem_reader);
    tail = result.insert_after(tail, std::move(elem));
    if constexpr (MeasureProgress) {
      const uint32_t completed = i + 1;
      if ((completed & 1023U) == 0) {
        if (FORY_PREDICT_FALSE(!detail::settle_unbacked_container_items(
                ctx, completed - checkpoint_item, checkpoint_byte))) {
          return false;
        }
        checkpoint_item = completed;
        checkpoint_byte = ctx.buffer().logical_reader_index();
      }
    }
  }
  if constexpr (MeasureProgress) {
    return checkpoint_item == length ||
           detail::settle_unbacked_container_items(
               ctx, length - checkpoint_item, checkpoint_byte);
  }
  return true;
}

template <typename T, typename Container>
inline bool
read_same_type_info_collection(Container &result, ReadContext &ctx,
                               uint32_t length, const TypeInfo &type_info,
                               Harness::ReadAsFn elem_reader = nullptr) {
  if (type_info.harness.read_data_always_advances) {
    return read_same_type_info_collection_body<false, T>(
        result, ctx, length, type_info, elem_reader);
  }
  return read_same_type_info_collection_body<true, T>(result, ctx, length,
                                                      type_info, elem_reader);
}

/// Read a same-type group using the exact TypeInfo retained from its header.
/// Compatible metadata may include remote-only fields; decoding the repeated
/// bodies with the local serializer would leave those fields in the stream.
template <typename T, typename Container>
inline void read_collection_with_type_info(Container &result, ReadContext &ctx,
                                           uint32_t length, bool track_ref,
                                           bool has_null,
                                           const TypeInfo &type_info) {
  if constexpr (is_forward_list_v<Container>) {
    auto tail = result.before_begin();
    if (track_ref) {
      for (uint32_t i = 0; i < length; ++i) {
        if (FORY_PREDICT_FALSE(ctx.has_error())) {
          return;
        }
        auto elem = Serializer<T>::read_with_type_info(ctx, RefMode::Tracking,
                                                       type_info);
        tail = result.insert_after(tail, std::move(elem));
      }
    } else if (has_null) {
      for (uint32_t i = 0; i < length; ++i) {
        if (FORY_PREDICT_FALSE(ctx.has_error())) {
          return;
        }
        if (!read_null_only_flag(ctx, RefMode::NullOnly)) {
          tail = result.emplace_after(tail);
        } else {
          auto elem =
              Serializer<T>::read_with_type_info(ctx, RefMode::None, type_info);
          tail = result.insert_after(tail, std::move(elem));
        }
      }
    } else {
      (void)read_same_type_info_collection<T>(result, ctx, length, type_info);
    }
  } else {
    if (track_ref) {
      for (uint32_t i = 0; i < length; ++i) {
        if (FORY_PREDICT_FALSE(ctx.has_error())) {
          return;
        }
        auto elem = Serializer<T>::read_with_type_info(ctx, RefMode::Tracking,
                                                       type_info);
        collection_insert(result, std::move(elem));
      }
    } else if (has_null) {
      for (uint32_t i = 0; i < length; ++i) {
        if (FORY_PREDICT_FALSE(ctx.has_error())) {
          return;
        }
        if (!read_null_only_flag(ctx, RefMode::NullOnly)) {
          if constexpr (has_push_back_v<Container, T>) {
            collection_insert(result, T{});
          }
        } else {
          auto elem =
              Serializer<T>::read_with_type_info(ctx, RefMode::None, type_info);
          collection_insert(result, std::move(elem));
        }
      }
    } else {
      (void)read_same_type_info_collection<T>(result, ctx, length, type_info);
    }
  }
}

/// Read collection data for polymorphic or shared-ref elements.
template <typename T, typename Container>
inline Container read_collection_data_slow(ReadContext &ctx, uint32_t length) {
  Container result;
  if (length == 0) {
    return result;
  }

  constexpr bool elem_is_polymorphic = is_polymorphic_v<T>;
  constexpr bool elem_is_smart_ptr =
      is_std_shared_ptr_v<T> || is_std_unique_ptr_v<T>;

  uint8_t bitmap = ctx.read_uint8(ctx.error());
  if (FORY_PREDICT_FALSE(ctx.has_error())) {
    return result;
  }

  // IMPORTANT: collection readers must obey the ref/null bits written on the
  // wire, not the local container traits that may describe a different ref
  // policy. Shared xlang tests intentionally deserialize one ref policy and
  // then serialize another local payload. DO NOT REMOVE this comment.
  bool track_ref = (bitmap & COLL_TRACKING_REF) != 0;
  bool has_null = (bitmap & COLL_HAS_NULL) != 0;
  bool is_decl_type = (bitmap & COLL_DECL_ELEMENT_TYPE) != 0;
  bool is_same_type = (bitmap & COLL_IS_SAME_TYPE) != 0;

  if constexpr (elem_is_polymorphic) {
    if (FORY_PREDICT_FALSE(is_same_type && is_decl_type)) {
      ctx.set_error(Error::invalid_data(
          "Polymorphic collection elements require concrete type "
          "information"));
      return result;
    }
  }

  // Read element type info if IS_SAME_TYPE && !IS_DECL_ELEMENT_TYPE
  const TypeInfo *elem_type_info = nullptr;
  Harness::ReadAsFn elem_reader = nullptr;
  if (is_same_type && !is_decl_type) {
    if constexpr (elem_is_polymorphic) {
      elem_type_info = ctx.read_any_type_info(ctx.error());
    } else {
      elem_type_info = read_collection_element_type_info<T>(ctx);
    }
    if (FORY_PREDICT_FALSE(ctx.has_error())) {
      return result;
    }
    if constexpr (elem_is_polymorphic && elem_is_smart_ptr) {
      elem_reader = resolve_polymorphic_reader<nullable_element_t<T>>(
          ctx, elem_type_info);
      if (FORY_PREDICT_FALSE(ctx.has_error())) {
        return result;
      }
    }
  }

  if (FORY_PREDICT_FALSE(!reserve_collection_for_read<T>(
          result, ctx, length, track_ref, has_null, is_same_type,
          elem_type_info))) {
    return result;
  }

  if constexpr (!elem_is_polymorphic) {
    if (is_same_type && elem_type_info != nullptr) {
      read_collection_with_type_info<T>(result, ctx, length, track_ref,
                                        has_null, *elem_type_info);
      return result;
    }
  }

  // Read elements
  if (is_same_type) {
    if (track_ref) {
      for (uint32_t i = 0; i < length; ++i) {
        if (FORY_PREDICT_FALSE(ctx.has_error())) {
          return result;
        }
        if constexpr (elem_is_polymorphic) {
          // Use RefMode::Tracking to read ref flag per element
          if constexpr (elem_is_smart_ptr) {
            auto elem = Serializer<T>::template read_with_type_info<true>(
                ctx, RefMode::Tracking, *elem_type_info, elem_reader);
            collection_insert(result, std::move(elem));
          } else {
            auto elem = Serializer<T>::read_with_type_info(
                ctx, RefMode::Tracking, *elem_type_info);
            collection_insert(result, std::move(elem));
          }
        } else {
          auto elem = Serializer<T>::read(ctx, RefMode::Tracking, false);
          collection_insert(result, std::move(elem));
        }
      }
    } else if (!has_null) {
      if constexpr (elem_is_polymorphic) {
        if (FORY_PREDICT_FALSE(!read_same_type_info_collection<T>(
                result, ctx, length, *elem_type_info, elem_reader))) {
          return result;
        }
      } else if (FORY_PREDICT_FALSE(!read_declared_same_type_collection<T>(
                     result, ctx, length))) {
        return result;
      }
    } else {
      // Has null elements
      for (uint32_t i = 0; i < length; ++i) {
        if (FORY_PREDICT_FALSE(ctx.has_error())) {
          return result;
        }
        bool has_value = read_null_only_flag(ctx, RefMode::NullOnly);
        if (!has_value) {
          if constexpr (has_push_back_v<Container, T> ||
                        is_forward_list_v<Container>) {
            collection_insert(result, T{});
          }
          // For sets, skip null elements
        } else {
          if constexpr (elem_is_polymorphic) {
            if constexpr (elem_is_smart_ptr) {
              auto elem = Serializer<T>::template read_with_type_info<true>(
                  ctx, RefMode::None, *elem_type_info, elem_reader);
              collection_insert(result, std::move(elem));
            } else {
              auto elem = Serializer<T>::read_with_type_info(ctx, RefMode::None,
                                                             *elem_type_info);
              collection_insert(result, std::move(elem));
            }
          } else {
            auto elem = Serializer<T>::read(ctx, RefMode::None, false);
            collection_insert(result, std::move(elem));
          }
        }
      }
    }
  } else {
    // Heterogeneous types - read type info per element
    if (has_null && !track_ref) {
      // has_null but no tracking ref - read nullability flag per element
      for (uint32_t i = 0; i < length; ++i) {
        if (FORY_PREDICT_FALSE(ctx.has_error())) {
          return result;
        }
        bool has_value = read_null_only_flag(ctx, RefMode::NullOnly);
        if (!has_value) {
          if constexpr (has_push_back_v<Container, T> ||
                        is_forward_list_v<Container>) {
            collection_insert(result, T{});
          }
        } else {
          // Read type info + data without ref flag
          auto elem = Serializer<T>::read(ctx, RefMode::None, true);
          collection_insert(result, std::move(elem));
        }
      }
    } else {
      // Read ref flags based on Fory config
      for (uint32_t i = 0; i < length; ++i) {
        if (FORY_PREDICT_FALSE(ctx.has_error())) {
          return result;
        }
        auto elem = Serializer<T>::read(
            ctx, track_ref ? RefMode::Tracking : RefMode::None, true);
        collection_insert(result, std::move(elem));
      }
    }
  }

  if constexpr (is_forward_list_v<Container>) {
    result.reverse();
  }
  return result;
}

// ============================================================================
// std::vector serializer
// ============================================================================

/// Vector serializer for arithmetic (non-bool) types encoded as typed arrays
template <typename T, typename Alloc>
struct Serializer<
    std::vector<T, Alloc>,
    std::enable_if_t<std::is_arithmetic_v<T> && !std::is_same_v<T, bool>>> {
  static constexpr TypeId type_id = []() {
    if constexpr (std::is_same_v<T, int8_t> || std::is_same_v<T, uint8_t>) {
      return TypeId::BINARY;
    }
    return Serializer<std::array<T, 1>>::type_id;
  }();

  static inline void write_type_info(WriteContext &ctx) {
    ctx.write_uint8(static_cast<uint8_t>(type_id));
  }

  static inline void read_type_info(ReadContext &ctx) {
    uint32_t actual = ctx.read_uint8(ctx.error());
    if (FORY_PREDICT_FALSE(ctx.has_error())) {
      return;
    }
    if (!type_id_matches(actual, static_cast<uint32_t>(type_id))) {
      ctx.set_error(
          Error::type_mismatch(actual, static_cast<uint32_t>(type_id)));
    }
  }

  static inline void write(const std::vector<T, Alloc> &vec, WriteContext &ctx,
                           RefMode ref_mode, bool write_type, bool = false) {
    write_not_null_ref_flag(ctx, ref_mode);
    if (write_type) {
      ctx.write_uint8(static_cast<uint8_t>(type_id));
    }
    write_data(vec, ctx);
  }

  static inline void write_data(const std::vector<T, Alloc> &vec,
                                WriteContext &ctx) {
    uint64_t total_bytes = static_cast<uint64_t>(vec.size()) * sizeof(T);
    if (!detail::reserve_primitive_vector(ctx, total_bytes)) {
      return;
    }
    Buffer &buffer = ctx.buffer();
    uint32_t writer_index = buffer.writer_index();
    writer_index += buffer.put_var_uint32_unchecked(
        writer_index, static_cast<uint32_t>(total_bytes));
    if (total_bytes > 0) {
      buffer.unsafe_put(writer_index, vec.data(),
                        static_cast<uint32_t>(total_bytes));
    }
    buffer.unsafe_set_writer_index(writer_index +
                                   static_cast<uint32_t>(total_bytes));
  }

  static inline void write_data_generic(const std::vector<T, Alloc> &vec,
                                        WriteContext &ctx, bool) {
    write_data(vec, ctx);
  }

  static inline std::vector<T, Alloc> read(ReadContext &ctx, RefMode ref_mode,
                                           bool read_type) {
    bool has_value = read_null_only_flag(ctx, ref_mode);
    if (ctx.has_error() || !has_value) {
      return std::vector<T, Alloc>();
    }

    if (read_type) {
      uint32_t type_id_read = ctx.read_uint8(ctx.error());
      if (FORY_PREDICT_FALSE(ctx.has_error())) {
        return std::vector<T, Alloc>();
      }
      if (type_id_read != static_cast<uint32_t>(type_id)) {
        ctx.set_error(
            Error::type_mismatch(type_id_read, static_cast<uint32_t>(type_id)));
        return std::vector<T, Alloc>();
      }
    }
    return read_data(ctx);
  }

  static inline std::vector<T, Alloc>
  read_with_type_info(ReadContext &ctx, RefMode ref_mode, const TypeInfo &) {
    return read(ctx, ref_mode, false);
  }

  static inline std::vector<T, Alloc> read_data(ReadContext &ctx) {
    uint32_t total_bytes_u32 = ctx.read_var_uint32(ctx.error());
    if (FORY_PREDICT_FALSE(ctx.has_error())) {
      return std::vector<T, Alloc>();
    }
    if (sizeof(T) == 0) {
      return std::vector<T, Alloc>();
    }

    size_t elem_count = total_bytes_u32 / sizeof(T);

    if (total_bytes_u32 % sizeof(T) != 0) {
      ctx.set_error(Error::invalid_data(
          "Vector byte size " + std::to_string(total_bytes_u32) +
          " not aligned with element size " + std::to_string(sizeof(T))));
      return std::vector<T, Alloc>();
    }
    if (FORY_PREDICT_FALSE(
            !ctx.buffer().ensure_readable(total_bytes_u32, ctx.error()))) {
      return std::vector<T, Alloc>();
    }
    std::vector<T, Alloc> result(elem_count);
    if (total_bytes_u32 > 0) {
      Buffer &buffer = ctx.buffer();
      std::memcpy(result.data(), buffer.data() + buffer.reader_index(),
                  total_bytes_u32);
      buffer.unsafe_increase_reader_index(total_bytes_u32);
    }
    return result;
  }
};

/// Vector serializer for float16_t — typed array path (FLOAT16_ARRAY).
/// float16_t is not std::is_arithmetic, so it needs an explicit specialization
/// to avoid falling through to the generic LIST serializer.
template <typename Alloc> struct Serializer<std::vector<float16_t, Alloc>> {
  static constexpr TypeId type_id = TypeId::FLOAT16_ARRAY;

  static inline void write_type_info(WriteContext &ctx) {
    ctx.write_uint8(static_cast<uint8_t>(type_id));
  }

  static inline void read_type_info(ReadContext &ctx) {
    uint32_t actual = ctx.read_uint8(ctx.error());
    if (FORY_PREDICT_FALSE(ctx.has_error())) {
      return;
    }
    if (!type_id_matches(actual, static_cast<uint32_t>(type_id))) {
      ctx.set_error(
          Error::type_mismatch(actual, static_cast<uint32_t>(type_id)));
    }
  }

  static inline void write(const std::vector<float16_t, Alloc> &vec,
                           WriteContext &ctx, RefMode ref_mode, bool write_type,
                           bool = false) {
    write_not_null_ref_flag(ctx, ref_mode);
    if (write_type) {
      ctx.write_uint8(static_cast<uint8_t>(type_id));
    }
    write_data(vec, ctx);
  }

  static inline void write_data(const std::vector<float16_t, Alloc> &vec,
                                WriteContext &ctx) {
    uint64_t total_bytes =
        static_cast<uint64_t>(vec.size()) * sizeof(float16_t);
    if (!detail::reserve_primitive_vector(ctx, total_bytes)) {
      return;
    }
    Buffer &buffer = ctx.buffer();
    uint32_t writer_index = buffer.writer_index();
    writer_index += buffer.put_var_uint32_unchecked(
        writer_index, static_cast<uint32_t>(total_bytes));
    if (total_bytes > 0) {
      buffer.unsafe_put(writer_index, vec.data(),
                        static_cast<uint32_t>(total_bytes));
    }
    buffer.unsafe_set_writer_index(writer_index +
                                   static_cast<uint32_t>(total_bytes));
  }

  static inline void
  write_data_generic(const std::vector<float16_t, Alloc> &vec,
                     WriteContext &ctx, bool) {
    write_data(vec, ctx);
  }

  static inline std::vector<float16_t, Alloc>
  read(ReadContext &ctx, RefMode ref_mode, bool read_type) {
    bool has_value = read_null_only_flag(ctx, ref_mode);
    if (ctx.has_error() || !has_value) {
      return std::vector<float16_t, Alloc>();
    }
    if (read_type) {
      uint32_t type_id_read = ctx.read_uint8(ctx.error());
      if (FORY_PREDICT_FALSE(ctx.has_error())) {
        return std::vector<float16_t, Alloc>();
      }
      if (type_id_read != static_cast<uint32_t>(type_id)) {
        ctx.set_error(
            Error::type_mismatch(type_id_read, static_cast<uint32_t>(type_id)));
        return std::vector<float16_t, Alloc>();
      }
    }
    return read_data(ctx);
  }

  static inline std::vector<float16_t, Alloc>
  read_with_type_info(ReadContext &ctx, RefMode ref_mode, const TypeInfo &) {
    return read(ctx, ref_mode, false);
  }

  static inline std::vector<float16_t, Alloc> read_data(ReadContext &ctx) {
    uint32_t total_bytes_u32 = ctx.read_var_uint32(ctx.error());
    if (FORY_PREDICT_FALSE(ctx.has_error())) {
      return std::vector<float16_t, Alloc>();
    }
    size_t elem_count = total_bytes_u32 / sizeof(float16_t);
    if (total_bytes_u32 % sizeof(float16_t) != 0) {
      ctx.set_error(Error::invalid_data(
          "Vector byte size not aligned with float16_t element size"));
      return std::vector<float16_t, Alloc>();
    }
    if (FORY_PREDICT_FALSE(
            !ctx.buffer().ensure_readable(total_bytes_u32, ctx.error()))) {
      return std::vector<float16_t, Alloc>();
    }
    std::vector<float16_t, Alloc> result(elem_count);
    if (total_bytes_u32 > 0) {
      Buffer &buffer = ctx.buffer();
      std::memcpy(result.data(), buffer.data() + buffer.reader_index(),
                  total_bytes_u32);
      buffer.unsafe_increase_reader_index(total_bytes_u32);
    }
    return result;
  }
};

/// Vector serializer for bfloat16_t — typed array path (BFLOAT16_ARRAY).
template <typename Alloc> struct Serializer<std::vector<bfloat16_t, Alloc>> {
  static constexpr TypeId type_id = TypeId::BFLOAT16_ARRAY;

  static inline void write_type_info(WriteContext &ctx) {
    ctx.write_uint8(static_cast<uint8_t>(type_id));
  }

  static inline void read_type_info(ReadContext &ctx) {
    uint32_t actual = ctx.read_uint8(ctx.error());
    if (FORY_PREDICT_FALSE(ctx.has_error())) {
      return;
    }
    if (!type_id_matches(actual, static_cast<uint32_t>(type_id))) {
      ctx.set_error(
          Error::type_mismatch(actual, static_cast<uint32_t>(type_id)));
    }
  }

  static inline void write(const std::vector<bfloat16_t, Alloc> &vec,
                           WriteContext &ctx, RefMode ref_mode, bool write_type,
                           bool = false) {
    write_not_null_ref_flag(ctx, ref_mode);
    if (write_type) {
      ctx.write_uint8(static_cast<uint8_t>(type_id));
    }
    write_data(vec, ctx);
  }

  static inline void write_data(const std::vector<bfloat16_t, Alloc> &vec,
                                WriteContext &ctx) {
    uint64_t total_bytes =
        static_cast<uint64_t>(vec.size()) * sizeof(bfloat16_t);
    if (!detail::reserve_primitive_vector(ctx, total_bytes)) {
      return;
    }
    Buffer &buffer = ctx.buffer();
    uint32_t writer_index = buffer.writer_index();
    writer_index += buffer.put_var_uint32_unchecked(
        writer_index, static_cast<uint32_t>(total_bytes));
    if (total_bytes > 0) {
      buffer.unsafe_put(writer_index, vec.data(),
                        static_cast<uint32_t>(total_bytes));
    }
    buffer.unsafe_set_writer_index(writer_index +
                                   static_cast<uint32_t>(total_bytes));
  }

  static inline void
  write_data_generic(const std::vector<bfloat16_t, Alloc> &vec,
                     WriteContext &ctx, bool) {
    write_data(vec, ctx);
  }

  static inline std::vector<bfloat16_t, Alloc>
  read(ReadContext &ctx, RefMode ref_mode, bool read_type) {
    bool has_value = read_null_only_flag(ctx, ref_mode);
    if (ctx.has_error() || !has_value) {
      return std::vector<bfloat16_t, Alloc>();
    }
    if (read_type) {
      uint32_t type_id_read = ctx.read_uint8(ctx.error());
      if (FORY_PREDICT_FALSE(ctx.has_error())) {
        return std::vector<bfloat16_t, Alloc>();
      }
      if (type_id_read != static_cast<uint32_t>(type_id)) {
        ctx.set_error(
            Error::type_mismatch(type_id_read, static_cast<uint32_t>(type_id)));
        return std::vector<bfloat16_t, Alloc>();
      }
    }
    return read_data(ctx);
  }

  static inline std::vector<bfloat16_t, Alloc>
  read_with_type_info(ReadContext &ctx, RefMode ref_mode, const TypeInfo &) {
    return read(ctx, ref_mode, false);
  }

  static inline std::vector<bfloat16_t, Alloc> read_data(ReadContext &ctx) {
    uint32_t total_bytes_u32 = ctx.read_var_uint32(ctx.error());
    if (FORY_PREDICT_FALSE(ctx.has_error())) {
      return std::vector<bfloat16_t, Alloc>();
    }
    size_t elem_count = total_bytes_u32 / sizeof(bfloat16_t);
    if (total_bytes_u32 % sizeof(bfloat16_t) != 0) {
      ctx.set_error(Error::invalid_data(
          "Vector byte size not aligned with bfloat16_t element size"));
      return std::vector<bfloat16_t, Alloc>();
    }
    if (FORY_PREDICT_FALSE(
            !ctx.buffer().ensure_readable(total_bytes_u32, ctx.error()))) {
      return std::vector<bfloat16_t, Alloc>();
    }
    std::vector<bfloat16_t, Alloc> result(elem_count);
    if (total_bytes_u32 > 0) {
      Buffer &buffer = ctx.buffer();
      std::memcpy(result.data(), buffer.data() + buffer.reader_index(),
                  total_bytes_u32);
      buffer.unsafe_increase_reader_index(total_bytes_u32);
    }
    return result;
  }
};

/// Vector serializer for non-bool, non-arithmetic types
template <typename T, typename Alloc>
struct Serializer<
    std::vector<T, Alloc>,
    std::enable_if_t<!std::is_same_v<T, bool> && !std::is_arithmetic_v<T>>> {
  static constexpr TypeId type_id = TypeId::LIST;

  static inline void write_type_info(WriteContext &ctx) {
    ctx.write_uint8(static_cast<uint8_t>(type_id));
  }

  static inline void read_type_info(ReadContext &ctx) {
    uint32_t actual = ctx.read_uint8(ctx.error());
    if (FORY_PREDICT_FALSE(ctx.has_error())) {
      return;
    }
    if (!type_id_matches(actual, static_cast<uint32_t>(type_id))) {
      ctx.set_error(
          Error::type_mismatch(actual, static_cast<uint32_t>(type_id)));
    }
  }

  static inline std::vector<T, Alloc> read(ReadContext &ctx, RefMode ref_mode,
                                           bool read_type) {
    // List-level reference flag
    bool has_value = read_null_only_flag(ctx, ref_mode);
    if (ctx.has_error() || !has_value) {
      return std::vector<T, Alloc>();
    }
    // Optional type info for polymorphic containers
    if (read_type) {
      uint32_t type_id_read = ctx.read_uint8(ctx.error());
      if (FORY_PREDICT_FALSE(ctx.has_error())) {
        return std::vector<T, Alloc>();
      }
      if (type_id_read != static_cast<uint32_t>(type_id)) {
        ctx.set_error(
            Error::type_mismatch(type_id_read, static_cast<uint32_t>(type_id)));
        return std::vector<T, Alloc>();
      }
    }

    // Length written via write_var_uint32_small7
    uint32_t length = ctx.read_var_uint32(ctx.error());
    if (FORY_PREDICT_FALSE(ctx.has_error())) {
      return std::vector<T, Alloc>();
    }

    // Dispatch to slow path for polymorphic/shared-ref elements
    constexpr bool is_slow_path = is_polymorphic_v<T> || is_shared_ref_v<T>;
    if constexpr (is_slow_path) {
      return read_collection_data_slow<T, std::vector<T, Alloc>>(ctx, length);
    } else {
      std::vector<T, Alloc> result;
      // Per xlang spec: header and type_info are omitted when length is 0
      if (length == 0) {
        return result;
      }
      // Fast path for non-polymorphic, non-shared-ref elements

      // Elements header bitmap (CollectionFlags)
      uint8_t bitmap = ctx.read_uint8(ctx.error());
      if (FORY_PREDICT_FALSE(ctx.has_error())) {
        return std::vector<T, Alloc>();
      }
      bool track_ref = (bitmap & COLL_TRACKING_REF) != 0;
      bool has_null = (bitmap & COLL_HAS_NULL) != 0;
      bool is_decl_type = (bitmap & COLL_DECL_ELEMENT_TYPE) != 0;
      bool is_same_type = (bitmap & COLL_IS_SAME_TYPE) != 0;

      // Read element type info if IS_SAME_TYPE is set but IS_DECL_ELEMENT_TYPE
      // is not.
      if (is_same_type && !is_decl_type) {
        const TypeInfo *elem_type_info =
            read_collection_element_type_info<T>(ctx);
        if (FORY_PREDICT_FALSE(ctx.has_error())) {
          return std::vector<T, Alloc>();
        }
        if (elem_type_info != nullptr) {
          if (FORY_PREDICT_FALSE(!reserve_collection_for_read<T>(
                  result, ctx, length, track_ref, has_null, is_same_type,
                  elem_type_info))) {
            return result;
          }
          read_collection_with_type_info<T>(result, ctx, length, track_ref,
                                            has_null, *elem_type_info);
          return result;
        }
      }
      if (FORY_PREDICT_FALSE(!reserve_collection_for_read<T>(
              result, ctx, length, track_ref, has_null, is_same_type,
              nullptr))) {
        return result;
      }

      // Fast path: no tracking, no nulls, elements have declared type
      if (!track_ref && !has_null && is_same_type) {
        (void)read_declared_same_type_collection<T>(result, ctx, length);
        return result;
      }

      // General path: handle HAS_NULL and/or TRACKING_REF
      for (uint32_t i = 0; i < length; ++i) {
        if (FORY_PREDICT_FALSE(ctx.has_error())) {
          return result;
        }
        if (track_ref) {
          auto elem = Serializer<T>::read(ctx, RefMode::Tracking, false);
          result.push_back(std::move(elem));
        } else if (has_null) {
          bool has_value_elem = read_null_only_flag(ctx, RefMode::NullOnly);
          if (!has_value_elem) {
            result.emplace_back();
          } else {
            if constexpr (is_nullable_v<T>) {
              using Inner = nullable_element_t<T>;
              auto inner = Serializer<Inner>::read(ctx, RefMode::None, false);
              result.emplace_back(std::move(inner));
            } else {
              auto elem = Serializer<T>::read(ctx, RefMode::None, false);
              result.push_back(std::move(elem));
            }
          }
        } else {
          auto elem = Serializer<T>::read(ctx, RefMode::None, false);
          result.push_back(std::move(elem));
        }
      }

      return result;
    }
  }

  static inline void write(const std::vector<T, Alloc> &vec, WriteContext &ctx,
                           RefMode ref_mode, bool write_type,
                           bool has_generics = false) {
    // write ref flag if requested
    write_not_null_ref_flag(ctx, ref_mode);

    // write type info if requested
    if (write_type) {
      ctx.write_uint8(static_cast<uint8_t>(type_id));
    }

    write_data_generic(vec, ctx, has_generics);
  }

  static inline void write_data(const std::vector<T, Alloc> &vec,
                                WriteContext &ctx) {
    ctx.write_var_uint32(static_cast<uint32_t>(vec.size()));
    for (const auto &elem : vec) {
      Serializer<T>::write_data(elem, ctx);
    }
  }

  static inline void write_data_generic(const std::vector<T, Alloc> &vec,
                                        WriteContext &ctx, bool has_generics) {
    // Dispatch to fast or slow path based on element type characteristics
    constexpr bool is_fast_path = !is_polymorphic_v<T> && !is_shared_ref_v<T>;

    if constexpr (is_fast_path) {
      write_collection_data_fast<T>(vec, ctx, has_generics);
    } else {
      write_collection_data_slow<T>(vec, ctx, has_generics);
    }
  }

  static inline std::vector<T, Alloc>
  read_with_type_info(ReadContext &ctx, RefMode ref_mode,
                      const TypeInfo &type_info) {
    return read(ctx, ref_mode, false);
  }

  static inline std::vector<T, Alloc> read_data(ReadContext &ctx) {
    uint32_t size = ctx.read_var_uint32(ctx.error());
    if (FORY_PREDICT_FALSE(ctx.has_error())) {
      return std::vector<T, Alloc>();
    }

    std::vector<T, Alloc> result;
    if (size == 0) {
      return result;
    }
    if (FORY_PREDICT_FALSE(!reserve_collection<read_data_always_advances_v<T>>(
            result, ctx, size))) {
      return result;
    }
    (void)read_declared_same_type_collection<T>(result, ctx, size);
    return result;
  }
};

/// Specialized serializer for std::vector<bool>
template <typename Alloc> struct Serializer<std::vector<bool, Alloc>> {
  static constexpr TypeId type_id = TypeId::BOOL_ARRAY;

  static inline void write_type_info(WriteContext &ctx) {
    ctx.write_uint8(static_cast<uint8_t>(type_id));
  }

  static inline void read_type_info(ReadContext &ctx) {
    uint32_t actual = ctx.read_uint8(ctx.error());
    if (FORY_PREDICT_FALSE(ctx.has_error())) {
      return;
    }
    if (!type_id_matches(actual, static_cast<uint32_t>(type_id))) {
      ctx.set_error(
          Error::type_mismatch(actual, static_cast<uint32_t>(type_id)));
    }
  }

  static inline void write(const std::vector<bool, Alloc> &vec,
                           WriteContext &ctx, RefMode ref_mode, bool write_type,
                           bool has_generics = false) {
    write_not_null_ref_flag(ctx, ref_mode);
    if (write_type) {
      ctx.write_uint8(static_cast<uint8_t>(type_id));
    }
    write_data(vec, ctx);
  }

  static inline void write_data(const std::vector<bool, Alloc> &vec,
                                WriteContext &ctx) {
    if (!detail::reserve_primitive_vector(ctx,
                                          static_cast<uint64_t>(vec.size()))) {
      return;
    }
    Buffer &buffer = ctx.buffer();
    uint32_t writer_index = buffer.writer_index();
    const size_t size = vec.size();
    writer_index += buffer.put_var_uint32_unchecked(
        writer_index, static_cast<uint32_t>(size));
    uint8_t *dst = buffer.data() + writer_index;
    size_t i = 0;
    auto it = vec.cbegin();
    for (; i + 8 <= size; i += 8) {
      uint8_t tmp[8];
      tmp[0] = static_cast<uint8_t>(*it++);
      tmp[1] = static_cast<uint8_t>(*it++);
      tmp[2] = static_cast<uint8_t>(*it++);
      tmp[3] = static_cast<uint8_t>(*it++);
      tmp[4] = static_cast<uint8_t>(*it++);
      tmp[5] = static_cast<uint8_t>(*it++);
      tmp[6] = static_cast<uint8_t>(*it++);
      tmp[7] = static_cast<uint8_t>(*it++);
      std::memcpy(dst + i, tmp, sizeof(tmp));
    }
    for (; i < size; ++i, ++it) {
      dst[i] = static_cast<uint8_t>(*it);
    }
    buffer.unsafe_set_writer_index(writer_index + static_cast<uint32_t>(size));
  }

  static inline void write_data_generic(const std::vector<bool, Alloc> &vec,
                                        WriteContext &ctx, bool has_generics) {
    write_data(vec, ctx);
  }

  static inline std::vector<bool, Alloc>
  read(ReadContext &ctx, RefMode ref_mode, bool read_type) {
    bool has_value = read_null_only_flag(ctx, ref_mode);
    if (ctx.has_error() || !has_value) {
      return std::vector<bool, Alloc>();
    }

    if (read_type) {
      uint32_t type_id_read = ctx.read_uint8(ctx.error());
      if (FORY_PREDICT_FALSE(ctx.has_error())) {
        return std::vector<bool, Alloc>();
      }
      if (type_id_read != static_cast<uint32_t>(type_id)) {
        ctx.set_error(
            Error::type_mismatch(type_id_read, static_cast<uint32_t>(type_id)));
        return std::vector<bool, Alloc>();
      }
    }
    return read_data(ctx);
  }

  static inline std::vector<bool, Alloc> read_data(ReadContext &ctx) {
    uint32_t size = ctx.read_var_uint32(ctx.error());
    if (FORY_PREDICT_FALSE(ctx.has_error())) {
      return std::vector<bool, Alloc>();
    }

    std::vector<bool, Alloc> result;
    if (FORY_PREDICT_FALSE(!reserve_collection(result, ctx, size))) {
      return result;
    }
    result.resize(size);
    Buffer &buffer = ctx.buffer();
    if (size > 0) {
      const uint8_t *src = buffer.data() + buffer.reader_index();
      auto out = result.begin();
      uint32_t i = 0;
      for (; i + 8 <= size; i += 8) {
        uint8_t tmp[8];
        std::memcpy(tmp, src + i, sizeof(tmp));
        uint64_t chunk;
        std::memcpy(&chunk, tmp, sizeof(chunk));
        if (chunk != 0) {
          out[0] = (tmp[0] != 0);
          out[1] = (tmp[1] != 0);
          out[2] = (tmp[2] != 0);
          out[3] = (tmp[3] != 0);
          out[4] = (tmp[4] != 0);
          out[5] = (tmp[5] != 0);
          out[6] = (tmp[6] != 0);
          out[7] = (tmp[7] != 0);
        }
        out += 8;
      }
      for (; i < size; ++i, ++out) {
        if (src[i] != 0) {
          *out = true;
        }
      }
      buffer.unsafe_increase_reader_index(size);
    }
    return result;
  }
};

// ============================================================================
// std::list serializer
// ============================================================================

template <typename T, typename Alloc> struct Serializer<std::list<T, Alloc>> {
  static constexpr TypeId type_id = TypeId::LIST;

  static inline void write_type_info(WriteContext &ctx) {
    ctx.write_uint8(static_cast<uint8_t>(type_id));
  }

  static inline void read_type_info(ReadContext &ctx) {
    uint32_t actual = ctx.read_uint8(ctx.error());
    if (FORY_PREDICT_FALSE(ctx.has_error())) {
      return;
    }
    if (!type_id_matches(actual, static_cast<uint32_t>(type_id))) {
      ctx.set_error(
          Error::type_mismatch(actual, static_cast<uint32_t>(type_id)));
    }
  }

  static inline std::list<T, Alloc> read(ReadContext &ctx, RefMode ref_mode,
                                         bool read_type) {
    // List-level reference flag
    bool has_value = read_null_only_flag(ctx, ref_mode);
    if (ctx.has_error() || !has_value) {
      return std::list<T, Alloc>();
    }
    // Optional type info for polymorphic containers
    if (read_type) {
      uint32_t type_id_read = ctx.read_uint8(ctx.error());
      if (FORY_PREDICT_FALSE(ctx.has_error())) {
        return std::list<T, Alloc>();
      }
      if (type_id_read != static_cast<uint32_t>(type_id)) {
        ctx.set_error(
            Error::type_mismatch(type_id_read, static_cast<uint32_t>(type_id)));
        return std::list<T, Alloc>();
      }
    }

    // Length written via write_var_uint32_small7
    uint32_t length = ctx.read_var_uint32(ctx.error());
    if (FORY_PREDICT_FALSE(ctx.has_error())) {
      return std::list<T, Alloc>();
    }

    // Dispatch to slow path for polymorphic/shared-ref elements
    constexpr bool is_slow_path = is_polymorphic_v<T> || is_shared_ref_v<T>;
    if constexpr (is_slow_path) {
      return read_collection_data_slow<T, std::list<T, Alloc>>(ctx, length);
    } else {
      std::list<T, Alloc> result;
      // Per xlang spec: header and type_info are omitted when length is 0
      if (length == 0) {
        return result;
      }
      // Fast path for non-polymorphic, non-shared-ref elements

      // Elements header bitmap (CollectionFlags)
      uint8_t bitmap = ctx.read_uint8(ctx.error());
      if (FORY_PREDICT_FALSE(ctx.has_error())) {
        return std::list<T, Alloc>();
      }
      bool track_ref = (bitmap & COLL_TRACKING_REF) != 0;
      bool has_null = (bitmap & COLL_HAS_NULL) != 0;
      bool is_decl_type = (bitmap & COLL_DECL_ELEMENT_TYPE) != 0;
      bool is_same_type = (bitmap & COLL_IS_SAME_TYPE) != 0;

      // Read element type info if IS_SAME_TYPE is set but IS_DECL_ELEMENT_TYPE
      // is not.
      if (is_same_type && !is_decl_type) {
        const TypeInfo *elem_type_info =
            read_collection_element_type_info<T>(ctx);
        if (FORY_PREDICT_FALSE(ctx.has_error())) {
          return std::list<T, Alloc>();
        }
        if (elem_type_info != nullptr) {
          if (FORY_PREDICT_FALSE(!reserve_collection_for_read<T>(
                  result, ctx, length, track_ref, has_null, is_same_type,
                  elem_type_info))) {
            return result;
          }
          read_collection_with_type_info<T>(result, ctx, length, track_ref,
                                            has_null, *elem_type_info);
          return result;
        }
      }
      if (FORY_PREDICT_FALSE(!reserve_collection_for_read<T>(
              result, ctx, length, track_ref, has_null, is_same_type,
              nullptr))) {
        return result;
      }

      // Fast path: no tracking, no nulls, elements have declared type
      if (!track_ref && !has_null && is_same_type) {
        (void)read_declared_same_type_collection<T>(result, ctx, length);
        return result;
      }

      // General path: handle HAS_NULL and/or TRACKING_REF
      for (uint32_t i = 0; i < length; ++i) {
        if (FORY_PREDICT_FALSE(ctx.has_error())) {
          return result;
        }
        if (track_ref) {
          auto elem = Serializer<T>::read(ctx, RefMode::Tracking, false);
          result.push_back(std::move(elem));
        } else if (has_null) {
          bool has_value_elem = read_null_only_flag(ctx, RefMode::NullOnly);
          if (!has_value_elem) {
            result.emplace_back();
          } else {
            if constexpr (is_nullable_v<T>) {
              using Inner = nullable_element_t<T>;
              auto inner = Serializer<Inner>::read(ctx, RefMode::None, false);
              result.emplace_back(std::move(inner));
            } else {
              auto elem = Serializer<T>::read(ctx, RefMode::None, false);
              result.push_back(std::move(elem));
            }
          }
        } else {
          auto elem = Serializer<T>::read(ctx, RefMode::None, false);
          result.push_back(std::move(elem));
        }
      }

      return result;
    }
  }

  static inline void write(const std::list<T, Alloc> &lst, WriteContext &ctx,
                           RefMode ref_mode, bool write_type,
                           bool has_generics = false) {
    // write ref flag if requested
    write_not_null_ref_flag(ctx, ref_mode);

    // write type info if requested
    if (write_type) {
      ctx.write_uint8(static_cast<uint8_t>(type_id));
    }

    write_data_generic(lst, ctx, has_generics);
  }

  static inline void write_data(const std::list<T, Alloc> &lst,
                                WriteContext &ctx) {
    ctx.write_var_uint32(static_cast<uint32_t>(lst.size()));
    for (const auto &elem : lst) {
      Serializer<T>::write_data(elem, ctx);
    }
  }

  static inline void write_data_generic(const std::list<T, Alloc> &lst,
                                        WriteContext &ctx, bool has_generics) {
    // Dispatch to fast or slow path based on element type characteristics
    constexpr bool is_fast_path = !is_polymorphic_v<T> && !is_shared_ref_v<T>;

    if constexpr (is_fast_path) {
      write_collection_data_fast<T>(lst, ctx, has_generics);
    } else {
      write_collection_data_slow<T>(lst, ctx, has_generics);
    }
  }

  static inline std::list<T, Alloc>
  read_with_type_info(ReadContext &ctx, RefMode ref_mode,
                      const TypeInfo &type_info) {
    return read(ctx, ref_mode, false);
  }

  static inline std::list<T, Alloc> read_data(ReadContext &ctx) {
    uint32_t size = ctx.read_var_uint32(ctx.error());
    if (FORY_PREDICT_FALSE(ctx.has_error())) {
      return std::list<T, Alloc>();
    }

    std::list<T, Alloc> result;
    if (size == 0) {
      return result;
    }
    if (FORY_PREDICT_FALSE(!reserve_collection<read_data_always_advances_v<T>>(
            result, ctx, size))) {
      return result;
    }
    (void)read_declared_same_type_collection<T>(result, ctx, size);
    return result;
  }
};

// ============================================================================
// std::deque serializer
// ============================================================================

template <typename T, typename Alloc> struct Serializer<std::deque<T, Alloc>> {
  static constexpr TypeId type_id = TypeId::LIST;

  static inline void write_type_info(WriteContext &ctx) {
    ctx.write_uint8(static_cast<uint8_t>(type_id));
  }

  static inline void read_type_info(ReadContext &ctx) {
    uint32_t actual = ctx.read_uint8(ctx.error());
    if (FORY_PREDICT_FALSE(ctx.has_error())) {
      return;
    }
    if (!type_id_matches(actual, static_cast<uint32_t>(type_id))) {
      ctx.set_error(
          Error::type_mismatch(actual, static_cast<uint32_t>(type_id)));
    }
  }

  static inline std::deque<T, Alloc> read(ReadContext &ctx, RefMode ref_mode,
                                          bool read_type) {
    // Deque-level reference flag
    bool has_value = read_null_only_flag(ctx, ref_mode);
    if (ctx.has_error() || !has_value) {
      return std::deque<T, Alloc>();
    }
    // Optional type info for polymorphic containers
    if (read_type) {
      uint32_t type_id_read = ctx.read_uint8(ctx.error());
      if (FORY_PREDICT_FALSE(ctx.has_error())) {
        return std::deque<T, Alloc>();
      }
      if (type_id_read != static_cast<uint32_t>(type_id)) {
        ctx.set_error(
            Error::type_mismatch(type_id_read, static_cast<uint32_t>(type_id)));
        return std::deque<T, Alloc>();
      }
    }

    // Length written via write_var_uint32_small7
    uint32_t length = ctx.read_var_uint32(ctx.error());
    if (FORY_PREDICT_FALSE(ctx.has_error())) {
      return std::deque<T, Alloc>();
    }

    // Dispatch to slow path for polymorphic/shared-ref elements
    constexpr bool is_slow_path = is_polymorphic_v<T> || is_shared_ref_v<T>;
    if constexpr (is_slow_path) {
      return read_collection_data_slow<T, std::deque<T, Alloc>>(ctx, length);
    } else {
      std::deque<T, Alloc> result;
      // Per xlang spec: header and type_info are omitted when length is 0
      if (length == 0) {
        return result;
      }
      // Fast path for non-polymorphic, non-shared-ref elements

      // Elements header bitmap (CollectionFlags)
      uint8_t bitmap = ctx.read_uint8(ctx.error());
      if (FORY_PREDICT_FALSE(ctx.has_error())) {
        return std::deque<T, Alloc>();
      }
      bool track_ref = (bitmap & COLL_TRACKING_REF) != 0;
      bool has_null = (bitmap & COLL_HAS_NULL) != 0;
      bool is_decl_type = (bitmap & COLL_DECL_ELEMENT_TYPE) != 0;
      bool is_same_type = (bitmap & COLL_IS_SAME_TYPE) != 0;

      // Read element type info if IS_SAME_TYPE is set but IS_DECL_ELEMENT_TYPE
      // is not.
      if (is_same_type && !is_decl_type) {
        const TypeInfo *elem_type_info =
            read_collection_element_type_info<T>(ctx);
        if (FORY_PREDICT_FALSE(ctx.has_error())) {
          return std::deque<T, Alloc>();
        }
        if (elem_type_info != nullptr) {
          if (FORY_PREDICT_FALSE(!reserve_collection_for_read<T>(
                  result, ctx, length, track_ref, has_null, is_same_type,
                  elem_type_info))) {
            return result;
          }
          read_collection_with_type_info<T>(result, ctx, length, track_ref,
                                            has_null, *elem_type_info);
          return result;
        }
      }
      if (FORY_PREDICT_FALSE(!reserve_collection_for_read<T>(
              result, ctx, length, track_ref, has_null, is_same_type,
              nullptr))) {
        return result;
      }

      // Fast path: no tracking, no nulls, elements have declared type
      if (!track_ref && !has_null && is_same_type) {
        (void)read_declared_same_type_collection<T>(result, ctx, length);
        return result;
      }

      // General path: handle HAS_NULL and/or TRACKING_REF
      for (uint32_t i = 0; i < length; ++i) {
        if (FORY_PREDICT_FALSE(ctx.has_error())) {
          return result;
        }
        if (track_ref) {
          auto elem = Serializer<T>::read(ctx, RefMode::Tracking, false);
          result.push_back(std::move(elem));
        } else if (has_null) {
          bool has_value_elem = read_null_only_flag(ctx, RefMode::NullOnly);
          if (!has_value_elem) {
            result.emplace_back();
          } else {
            if constexpr (is_nullable_v<T>) {
              using Inner = nullable_element_t<T>;
              auto inner = Serializer<Inner>::read(ctx, RefMode::None, false);
              result.emplace_back(std::move(inner));
            } else {
              auto elem = Serializer<T>::read(ctx, RefMode::None, false);
              result.push_back(std::move(elem));
            }
          }
        } else {
          auto elem = Serializer<T>::read(ctx, RefMode::None, false);
          result.push_back(std::move(elem));
        }
      }

      return result;
    }
  }

  static inline void write(const std::deque<T, Alloc> &deq, WriteContext &ctx,
                           RefMode ref_mode, bool write_type,
                           bool has_generics = false) {
    // write ref flag if requested
    write_not_null_ref_flag(ctx, ref_mode);

    // write type info if requested
    if (write_type) {
      ctx.write_uint8(static_cast<uint8_t>(type_id));
    }

    write_data_generic(deq, ctx, has_generics);
  }

  static inline void write_data(const std::deque<T, Alloc> &deq,
                                WriteContext &ctx) {
    ctx.write_var_uint32(static_cast<uint32_t>(deq.size()));
    for (const auto &elem : deq) {
      Serializer<T>::write_data(elem, ctx);
    }
  }

  static inline void write_data_generic(const std::deque<T, Alloc> &deq,
                                        WriteContext &ctx, bool has_generics) {
    // Dispatch to fast or slow path based on element type characteristics
    constexpr bool is_fast_path = !is_polymorphic_v<T> && !is_shared_ref_v<T>;

    if constexpr (is_fast_path) {
      write_collection_data_fast<T>(deq, ctx, has_generics);
    } else {
      write_collection_data_slow<T>(deq, ctx, has_generics);
    }
  }

  static inline std::deque<T, Alloc>
  read_with_type_info(ReadContext &ctx, RefMode ref_mode,
                      const TypeInfo &type_info) {
    return read(ctx, ref_mode, false);
  }

  static inline std::deque<T, Alloc> read_data(ReadContext &ctx) {
    uint32_t size = ctx.read_var_uint32(ctx.error());
    if (FORY_PREDICT_FALSE(ctx.has_error())) {
      return std::deque<T, Alloc>();
    }

    std::deque<T, Alloc> result;
    if (size == 0) {
      return result;
    }
    if (FORY_PREDICT_FALSE(!reserve_collection<read_data_always_advances_v<T>>(
            result, ctx, size))) {
      return result;
    }
    (void)read_declared_same_type_collection<T>(result, ctx, size);
    return result;
  }
};

// ============================================================================
// std::forward_list serializer
// ============================================================================

template <typename T, typename Alloc>
struct Serializer<std::forward_list<T, Alloc>> {
  static constexpr TypeId type_id = TypeId::LIST;

  static inline void write_type_info(WriteContext &ctx) {
    ctx.write_uint8(static_cast<uint8_t>(type_id));
  }

  static inline void read_type_info(ReadContext &ctx) {
    uint32_t actual = ctx.read_uint8(ctx.error());
    if (FORY_PREDICT_FALSE(ctx.has_error())) {
      return;
    }
    if (!type_id_matches(actual, static_cast<uint32_t>(type_id))) {
      ctx.set_error(
          Error::type_mismatch(actual, static_cast<uint32_t>(type_id)));
    }
  }

  static inline std::forward_list<T, Alloc>
  read(ReadContext &ctx, RefMode ref_mode, bool read_type) {
    // List-level reference flag
    bool has_value = read_null_only_flag(ctx, ref_mode);
    if (ctx.has_error() || !has_value) {
      return std::forward_list<T, Alloc>();
    }
    // Optional type info for polymorphic containers
    if (read_type) {
      uint32_t type_id_read = ctx.read_uint8(ctx.error());
      if (FORY_PREDICT_FALSE(ctx.has_error())) {
        return std::forward_list<T, Alloc>();
      }
      if (type_id_read != static_cast<uint32_t>(type_id)) {
        ctx.set_error(
            Error::type_mismatch(type_id_read, static_cast<uint32_t>(type_id)));
        return std::forward_list<T, Alloc>();
      }
    }

    // Length written via write_var_uint32_small7
    uint32_t length = ctx.read_var_uint32(ctx.error());
    if (FORY_PREDICT_FALSE(ctx.has_error())) {
      return std::forward_list<T, Alloc>();
    }

    std::forward_list<T, Alloc> result;
    // Per xlang spec: header and type_info are omitted when length is 0
    if (length == 0) {
      return result;
    }

    // Dispatch to slow path for polymorphic/shared-ref elements
    constexpr bool is_slow_path = is_polymorphic_v<T> || is_shared_ref_v<T>;
    if constexpr (is_slow_path) {
      return read_collection_data_slow<T, std::forward_list<T, Alloc>>(ctx,
                                                                       length);
    } else {
      auto tail = result.before_begin();
      // Fast path for non-polymorphic, non-shared-ref elements

      // Elements header bitmap (CollectionFlags)
      uint8_t bitmap = ctx.read_uint8(ctx.error());
      if (FORY_PREDICT_FALSE(ctx.has_error())) {
        return result;
      }
      bool track_ref = (bitmap & COLL_TRACKING_REF) != 0;
      bool has_null = (bitmap & COLL_HAS_NULL) != 0;
      bool is_decl_type = (bitmap & COLL_DECL_ELEMENT_TYPE) != 0;
      bool is_same_type = (bitmap & COLL_IS_SAME_TYPE) != 0;

      // Read element type info if IS_SAME_TYPE is set but IS_DECL_ELEMENT_TYPE
      // is not.
      if (is_same_type && !is_decl_type) {
        const TypeInfo *elem_type_info =
            read_collection_element_type_info<T>(ctx);
        if (FORY_PREDICT_FALSE(ctx.has_error())) {
          return result;
        }
        if (elem_type_info != nullptr) {
          if (FORY_PREDICT_FALSE(!reserve_collection_for_read<T>(
                  result, ctx, length, track_ref, has_null, is_same_type,
                  elem_type_info))) {
            return result;
          }
          read_collection_with_type_info<T>(result, ctx, length, track_ref,
                                            has_null, *elem_type_info);
          return result;
        }
      }
      if (FORY_PREDICT_FALSE(!reserve_collection_for_read<T>(
              result, ctx, length, track_ref, has_null, is_same_type,
              nullptr))) {
        return result;
      }
      // Fast path: no tracking, no nulls, elements have declared type
      if (!track_ref && !has_null && is_same_type) {
        (void)read_declared_same_type_collection<T>(result, ctx, length);
      } else {
        // General path: handle HAS_NULL and/or TRACKING_REF
        for (uint32_t i = 0; i < length; ++i) {
          if (FORY_PREDICT_FALSE(ctx.has_error())) {
            return result;
          }
          if (track_ref) {
            auto elem = Serializer<T>::read(ctx, RefMode::Tracking, false);
            tail = result.insert_after(tail, std::move(elem));
          } else if (has_null) {
            bool has_value_elem = read_null_only_flag(ctx, RefMode::NullOnly);
            if (!has_value_elem) {
              tail = result.emplace_after(tail);
            } else {
              if constexpr (is_nullable_v<T>) {
                using Inner = nullable_element_t<T>;
                auto inner = Serializer<Inner>::read(ctx, RefMode::None, false);
                tail = result.emplace_after(tail, std::move(inner));
              } else {
                auto elem = Serializer<T>::read(ctx, RefMode::None, false);
                tail = result.insert_after(tail, std::move(elem));
              }
            }
          } else {
            auto elem = Serializer<T>::read(ctx, RefMode::None, false);
            tail = result.insert_after(tail, std::move(elem));
          }
        }
      }
    }
    return result;
  }

  static inline void write(const std::forward_list<T, Alloc> &lst,
                           WriteContext &ctx, RefMode ref_mode, bool write_type,
                           bool has_generics = false) {
    // write ref flag if requested
    write_not_null_ref_flag(ctx, ref_mode);

    // write type info if requested
    if (write_type) {
      ctx.write_uint8(static_cast<uint8_t>(type_id));
    }

    write_data_generic(lst, ctx, has_generics);
  }

  static inline void write_data(const std::forward_list<T, Alloc> &lst,
                                WriteContext &ctx) {
    // forward_list doesn't have size(), so we need to count elements first
    uint32_t size = 0;
    for (const auto &elem : lst) {
      (void)elem;
      ++size;
    }
    ctx.write_var_uint32(size);
    for (const auto &elem : lst) {
      Serializer<T>::write_data(elem, ctx);
    }
  }

  static inline void write_data_generic(const std::forward_list<T, Alloc> &lst,
                                        WriteContext &ctx, bool has_generics) {
    // forward_list has no size(), so count elements before writing the header.
    uint64_t size = 0;
    for (const auto &elem : lst) {
      (void)elem;
      ++size;
    }
    if (FORY_PREDICT_FALSE(size > std::numeric_limits<uint32_t>::max())) {
      ctx.set_error(Error::invalid("forward_list size exceeds uint32_t range"));
      return;
    }
    const uint32_t length = static_cast<uint32_t>(size);

    // Dispatch to fast or slow path based on element type characteristics
    constexpr bool is_fast_path = !is_polymorphic_v<T> && !is_shared_ref_v<T>;

    if constexpr (is_fast_path) {
      write_collection_data_fast<T>(lst, ctx, has_generics, length);
    } else {
      write_collection_data_slow<T>(lst, ctx, has_generics, length);
    }
  }

  static inline std::forward_list<T, Alloc>
  read_with_type_info(ReadContext &ctx, RefMode ref_mode,
                      const TypeInfo &type_info) {
    return read(ctx, ref_mode, false);
  }

  static inline std::forward_list<T, Alloc> read_data(ReadContext &ctx) {
    uint32_t size = ctx.read_var_uint32(ctx.error());
    if (FORY_PREDICT_FALSE(ctx.has_error())) {
      return std::forward_list<T, Alloc>();
    }

    std::forward_list<T, Alloc> result;
    if (size == 0) {
      return result;
    }
    if (FORY_PREDICT_FALSE(!reserve_collection<read_data_always_advances_v<T>>(
            result, ctx, size))) {
      return result;
    }
    (void)read_declared_same_type_collection<T>(result, ctx, size);
    return result;
  }
};

// ============================================================================
// std::set serializer
// ============================================================================

template <typename T, typename... Args>
struct Serializer<std::set<T, Args...>> {
  static constexpr TypeId type_id = TypeId::SET;

  static inline void write_type_info(WriteContext &ctx) {
    ctx.write_uint8(static_cast<uint8_t>(type_id));
  }

  static inline void read_type_info(ReadContext &ctx) {
    uint32_t actual = ctx.read_uint8(ctx.error());
    if (FORY_PREDICT_FALSE(ctx.has_error())) {
      return;
    }
    if (!type_id_matches(actual, static_cast<uint32_t>(type_id))) {
      ctx.set_error(
          Error::type_mismatch(actual, static_cast<uint32_t>(type_id)));
    }
  }

  static inline void write(const std::set<T, Args...> &set, WriteContext &ctx,
                           RefMode ref_mode, bool write_type,
                           bool has_generics = false) {
    write_not_null_ref_flag(ctx, ref_mode);

    if (write_type) {
      ctx.write_uint8(static_cast<uint8_t>(type_id));
    }

    write_data_generic(set, ctx, has_generics);
  }

  static inline void write_data(const std::set<T, Args...> &set,
                                WriteContext &ctx) {
    ctx.write_var_uint32(static_cast<uint32_t>(set.size()));
    for (const auto &elem : set) {
      Serializer<T>::write_data(elem, ctx);
    }
  }

  static inline void write_data_generic(const std::set<T, Args...> &set,
                                        WriteContext &ctx, bool has_generics) {
    // Dispatch to fast or slow path based on element type characteristics
    constexpr bool is_fast_path = !is_polymorphic_v<T> && !is_shared_ref_v<T>;

    if constexpr (is_fast_path) {
      write_collection_data_fast<T>(set, ctx, has_generics);
    } else {
      write_collection_data_slow<T>(set, ctx, has_generics);
    }
  }

  static inline std::set<T, Args...> read(ReadContext &ctx, RefMode ref_mode,
                                          bool read_type) {
    bool has_value = read_null_only_flag(ctx, ref_mode);
    if (ctx.has_error() || !has_value) {
      return std::set<T, Args...>();
    }
    // Read type info
    if (read_type) {
      uint32_t type_id_read = ctx.read_uint8(ctx.error());
      if (FORY_PREDICT_FALSE(ctx.has_error())) {
        return std::set<T, Args...>();
      }
      if (type_id_read != static_cast<uint32_t>(type_id)) {
        ctx.set_error(
            Error::type_mismatch(type_id_read, static_cast<uint32_t>(type_id)));
        return std::set<T, Args...>();
      }
    }

    // Read set size
    uint32_t size = ctx.read_var_uint32(ctx.error());
    if (FORY_PREDICT_FALSE(ctx.has_error())) {
      return std::set<T, Args...>();
    }

    // Dispatch to slow path for polymorphic/shared-ref elements
    constexpr bool is_slow_path = is_polymorphic_v<T> || is_shared_ref_v<T>;
    if constexpr (is_slow_path) {
      return read_collection_data_slow<T, std::set<T, Args...>>(ctx, size);
    } else {
      std::set<T, Args...> result;
      // Per xlang spec: header and type_info are omitted when length is 0
      if (size == 0) {
        return result;
      }
      // Fast path for non-polymorphic, non-shared-ref elements

      // Read elements header bitmap (CollectionFlags) in xlang mode
      uint8_t bitmap = ctx.read_uint8(ctx.error());
      if (FORY_PREDICT_FALSE(ctx.has_error())) {
        return std::set<T, Args...>();
      }
      bool track_ref = (bitmap & COLL_TRACKING_REF) != 0;
      bool has_null = (bitmap & COLL_HAS_NULL) != 0;
      bool is_decl_type = (bitmap & COLL_DECL_ELEMENT_TYPE) != 0;
      bool is_same_type = (bitmap & COLL_IS_SAME_TYPE) != 0;

      if (is_same_type && !is_decl_type) {
        const TypeInfo *elem_type_info =
            read_collection_element_type_info<T>(ctx);
        if (FORY_PREDICT_FALSE(ctx.has_error())) {
          return result;
        }
        if (elem_type_info != nullptr) {
          if (FORY_PREDICT_FALSE(!reserve_collection_for_read<T>(
                  result, ctx, size, track_ref, has_null, is_same_type,
                  elem_type_info))) {
            return result;
          }
          read_collection_with_type_info<T>(result, ctx, size, track_ref,
                                            has_null, *elem_type_info);
          return result;
        }
      }
      if (FORY_PREDICT_FALSE(!reserve_collection_for_read<T>(
              result, ctx, size, track_ref, has_null, is_same_type, nullptr))) {
        return result;
      }

      if (!track_ref && !has_null && is_same_type) {
        (void)read_declared_same_type_collection<T>(result, ctx, size);
        return result;
      }

      for (uint32_t i = 0; i < size; ++i) {
        if (FORY_PREDICT_FALSE(ctx.has_error())) {
          return result;
        }
        if (track_ref) {
          auto elem = Serializer<T>::read(ctx, RefMode::Tracking, false);
          result.insert(std::move(elem));
        } else if (has_null) {
          bool has_value_elem = read_null_only_flag(ctx, RefMode::NullOnly);
          if (has_value_elem) {
            auto elem = Serializer<T>::read(ctx, RefMode::None, false);
            result.insert(std::move(elem));
          }
        } else {
          auto elem = Serializer<T>::read(ctx, RefMode::None, false);
          result.insert(std::move(elem));
        }
      }
      return result;
    }
  }

  static inline std::set<T, Args...>
  read_with_type_info(ReadContext &ctx, RefMode ref_mode,
                      const TypeInfo &type_info) {
    return read(ctx, ref_mode, false);
  }

  static inline std::set<T, Args...> read_data(ReadContext &ctx) {
    uint32_t size = ctx.read_var_uint32(ctx.error());
    if (FORY_PREDICT_FALSE(ctx.has_error())) {
      return std::set<T, Args...>();
    }

    std::set<T, Args...> result;
    if (size == 0) {
      return result;
    }
    if (FORY_PREDICT_FALSE(!reserve_collection<read_data_always_advances_v<T>>(
            result, ctx, size))) {
      return result;
    }
    (void)read_declared_same_type_collection<T>(result, ctx, size);
    return result;
  }
};

// ============================================================================
// std::unordered_set serializer
// ============================================================================

template <typename T, typename... Args>
struct Serializer<std::unordered_set<T, Args...>> {
  static constexpr TypeId type_id = TypeId::SET;

  static inline void write_type_info(WriteContext &ctx) {
    ctx.write_uint8(static_cast<uint8_t>(type_id));
  }

  static inline void read_type_info(ReadContext &ctx) {
    uint32_t actual = ctx.read_uint8(ctx.error());
    if (FORY_PREDICT_FALSE(ctx.has_error())) {
      return;
    }
    if (!type_id_matches(actual, static_cast<uint32_t>(type_id))) {
      ctx.set_error(
          Error::type_mismatch(actual, static_cast<uint32_t>(type_id)));
    }
  }

  static inline void write(const std::unordered_set<T, Args...> &set,
                           WriteContext &ctx, RefMode ref_mode, bool write_type,
                           bool has_generics = false) {
    write_not_null_ref_flag(ctx, ref_mode);

    if (write_type) {
      ctx.write_uint8(static_cast<uint8_t>(type_id));
    }

    write_data_generic(set, ctx, has_generics);
  }

  static inline void write_data(const std::unordered_set<T, Args...> &set,
                                WriteContext &ctx) {
    ctx.write_var_uint32(static_cast<uint32_t>(set.size()));
    for (const auto &elem : set) {
      Serializer<T>::write_data(elem, ctx);
    }
  }

  static inline void
  write_data_generic(const std::unordered_set<T, Args...> &set,
                     WriteContext &ctx, bool has_generics) {
    // Dispatch to fast or slow path based on element type characteristics
    constexpr bool is_fast_path = !is_polymorphic_v<T> && !is_shared_ref_v<T>;

    if constexpr (is_fast_path) {
      write_collection_data_fast<T>(set, ctx, has_generics);
    } else {
      write_collection_data_slow<T>(set, ctx, has_generics);
    }
  }

  static inline std::unordered_set<T, Args...>
  read(ReadContext &ctx, RefMode ref_mode, bool read_type) {
    bool has_value = read_null_only_flag(ctx, ref_mode);
    if (ctx.has_error() || !has_value) {
      return std::unordered_set<T, Args...>();
    }
    // Read type info
    if (read_type) {
      uint32_t type_id_read = ctx.read_uint8(ctx.error());
      if (FORY_PREDICT_FALSE(ctx.has_error())) {
        return std::unordered_set<T, Args...>();
      }
      if (type_id_read != static_cast<uint32_t>(type_id)) {
        ctx.set_error(
            Error::type_mismatch(type_id_read, static_cast<uint32_t>(type_id)));
        return std::unordered_set<T, Args...>();
      }
    }

    // Read set size
    uint32_t size = ctx.read_var_uint32(ctx.error());
    if (FORY_PREDICT_FALSE(ctx.has_error())) {
      return std::unordered_set<T, Args...>();
    }

    // Dispatch to slow path for polymorphic/shared-ref elements
    constexpr bool is_slow_path = is_polymorphic_v<T> || is_shared_ref_v<T>;
    if constexpr (is_slow_path) {
      return read_collection_data_slow<T, std::unordered_set<T, Args...>>(ctx,
                                                                          size);
    } else {
      std::unordered_set<T, Args...> result;
      // Per xlang spec: header and type_info are omitted when length is 0
      if (size == 0) {
        return result;
      }
      // Fast path for non-polymorphic, non-shared-ref elements

      // Read elements header bitmap (CollectionFlags) in xlang mode
      uint8_t bitmap = ctx.read_uint8(ctx.error());
      if (FORY_PREDICT_FALSE(ctx.has_error())) {
        return std::unordered_set<T, Args...>();
      }
      bool track_ref = (bitmap & COLL_TRACKING_REF) != 0;
      bool has_null = (bitmap & COLL_HAS_NULL) != 0;
      bool is_decl_type = (bitmap & COLL_DECL_ELEMENT_TYPE) != 0;
      bool is_same_type = (bitmap & COLL_IS_SAME_TYPE) != 0;

      if (is_same_type && !is_decl_type) {
        const TypeInfo *elem_type_info =
            read_collection_element_type_info<T>(ctx);
        if (FORY_PREDICT_FALSE(ctx.has_error())) {
          return result;
        }
        if (elem_type_info != nullptr) {
          if (FORY_PREDICT_FALSE(!reserve_collection_for_read<T>(
                  result, ctx, size, track_ref, has_null, is_same_type,
                  elem_type_info))) {
            return result;
          }
          read_collection_with_type_info<T>(result, ctx, size, track_ref,
                                            has_null, *elem_type_info);
          return result;
        }
      }
      if (FORY_PREDICT_FALSE(!reserve_collection_for_read<T>(
              result, ctx, size, track_ref, has_null, is_same_type, nullptr))) {
        return result;
      }

      if (!track_ref && !has_null && is_same_type) {
        (void)read_declared_same_type_collection<T>(result, ctx, size);
        return result;
      }

      for (uint32_t i = 0; i < size; ++i) {
        if (FORY_PREDICT_FALSE(ctx.has_error())) {
          return result;
        }
        if (track_ref) {
          auto elem = Serializer<T>::read(ctx, RefMode::Tracking, false);
          result.insert(std::move(elem));
        } else if (has_null) {
          bool has_value_elem = read_null_only_flag(ctx, RefMode::NullOnly);
          if (has_value_elem) {
            auto elem = Serializer<T>::read(ctx, RefMode::None, false);
            result.insert(std::move(elem));
          }
        } else {
          auto elem = Serializer<T>::read(ctx, RefMode::None, false);
          result.insert(std::move(elem));
        }
      }
      return result;
    }
  }

  static inline std::unordered_set<T, Args...>
  read_with_type_info(ReadContext &ctx, RefMode ref_mode,
                      const TypeInfo &type_info) {
    return read(ctx, ref_mode, false);
  }

  static inline std::unordered_set<T, Args...> read_data(ReadContext &ctx) {
    uint32_t size = ctx.read_var_uint32(ctx.error());
    if (FORY_PREDICT_FALSE(ctx.has_error())) {
      return std::unordered_set<T, Args...>();
    }

    std::unordered_set<T, Args...> result;
    if (size == 0) {
      return result;
    }
    if (FORY_PREDICT_FALSE(!reserve_collection<read_data_always_advances_v<T>>(
            result, ctx, size))) {
      return result;
    }
    (void)read_declared_same_type_collection<T>(result, ctx, size);
    return result;
  }
};

} // namespace serialization
} // namespace fory
