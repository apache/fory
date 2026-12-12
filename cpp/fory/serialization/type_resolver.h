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

#include <algorithm>
#include <any>
#include <array>
#include <atomic>
#include <chrono>
#include <cstdint>
#include <deque>
#include <list>
#include <map>
#include <memory>
#include <optional>
#include <set>
#include <string>
#include <string_view>
#include <thread>
#include <tuple>
#include <type_traits>
#include <typeindex>
#include <typeinfo>
#include <unordered_map>
#include <unordered_set>
#include <utility>
#include <vector>

#include "fory/meta/field.h"
#include "fory/meta/field_info.h"
#include "fory/meta/type_traits.h"
#include "fory/serialization/config.h"
#include "fory/serialization/serializer.h"
#include "fory/serialization/serializer_traits.h"
#include "fory/serialization/type_info.h"
#include "fory/thirdparty/flat_hash_map.h"
#include "fory/type/type.h"
#include "fory/util/buffer.h"
#include "fory/util/error.h"
#include "fory/util/flat_int_map.h"
#include "fory/util/logging.h"
#include "fory/util/result.h"
#include "fory/util/string_util.h"

namespace fory {
namespace serialization {

using meta::fory_field_info;

// Forward declarations
class Fory;
class TypeResolver;
class WriteContext;
class ReadContext;

template <typename T>
Result<const TypeInfo *, Error>
get_type_info_with_resolver(TypeResolver &resolver);

// ============================================================================
// TypeIndex primary template (fallback)
// Specializations for primitives and containers are in serializer_traits.h
// ============================================================================

/// Helper function to get type-specific hash using PRETTY_FUNCTION.
/// Must be a function because __PRETTY_FUNCTION__ is only valid inside
/// functions.
template <typename T> constexpr uint64_t type_fallback_hash() {
  return fnv1a_64(FORY_PRETTY_FUNCTION);
}

/// Primary template - defaults to using PRETTY_FUNCTION fallback
/// Specialized for: primitives, containers, FORY_STRUCT, FORY_ENUM
/// Note: No default argument here since it's already declared in type_index.h
template <typename T, typename Enable> struct TypeIndex {
  // Fallback: combine Serializer<T>::type_id with type-specific hash
  // This handles any unspecialized types (enums, structs, etc.)
  static constexpr uint64_t value = fnv1a_64_combine(
      static_cast<uint64_t>(Serializer<T>::type_id), type_fallback_hash<T>());
};

// ============================================================================
// FieldType - Represents type information for a field
// ============================================================================

/// Represents type information including type ID, nullability, ref tracking,
/// ref_mode (precomputed), and generics
class FieldType {
public:
  uint32_t type_id;
  // Stored as unsigned; 0xffffffff means "unset".
  uint32_t user_type_id;
  bool nullable;
  bool track_ref;
  RefMode ref_mode; // Precomputed from nullable and track_ref
  std::vector<FieldType> generics;
  uint64_t compatible_fingerprint;

  static uint64_t
  compute_compatible_fingerprint(uint32_t tid,
                                 const std::vector<FieldType> &generic_types);

  FieldType()
      : type_id(0), user_type_id(kInvalidUserTypeId), nullable(false),
        track_ref(false), ref_mode(RefMode::None), generics(),
        compatible_fingerprint(
            compute_compatible_fingerprint(type_id, generics)) {}

  FieldType(uint32_t tid, bool null, bool ref_track = false,
            std::vector<FieldType> gens = {},
            uint32_t user_tid = kInvalidUserTypeId)
      : type_id(tid), user_type_id(user_tid), nullable(null),
        track_ref(ref_track), ref_mode(make_ref_mode(null, ref_track)),
        generics(std::move(gens)),
        compatible_fingerprint(
            compute_compatible_fingerprint(type_id, generics)) {}

  void refresh_compatible_fingerprint() {
    compatible_fingerprint = compute_compatible_fingerprint(type_id, generics);
  }

  void set_type_id(uint32_t tid) {
    type_id = tid;
    refresh_compatible_fingerprint();
  }

  void add_generic(FieldType generic) {
    generics.push_back(std::move(generic));
    refresh_compatible_fingerprint();
  }

  /// write field type to buffer
  /// @param buffer Target buffer
  /// @param write_flag Whether to write nullability flag (for nested types)
  /// @param nullable_val Nullability to write if write_flag is true
  Result<void, Error> write_to(Buffer &buffer, bool write_flag,
                               bool nullable_val) const;

  /// Read field type from buffer
  /// @param buffer Source buffer
  /// @param read_flag Whether to read nullability flag (for nested types)
  /// @param nullable_val Nullability if read_flag is false
  /// @param ref_tracking_val Ref tracking if read_flag is false
  static Result<FieldType, Error> read_from(Buffer &buffer, bool read_flag,
                                            bool nullable_val,
                                            bool ref_tracking_val = false);

  bool operator==(const FieldType &other) const {
    return type_id == other.type_id && nullable == other.nullable &&
           user_type_id == other.user_type_id && track_ref == other.track_ref &&
           generics == other.generics;
  }

  bool operator!=(const FieldType &other) const { return !(*this == other); }
};

uint32_t compatible_fingerprint_type_id(uint32_t type_id);

inline uint64_t FieldType::compute_compatible_fingerprint(
    uint32_t tid, const std::vector<FieldType> &generic_types) {
  uint64_t hash = 14695981039346656037ULL;
  hash = fnv1a_64_combine(hash, compatible_fingerprint_type_id(tid));
  hash = fnv1a_64_combine(hash, static_cast<uint64_t>(generic_types.size()));
  for (const auto &generic : generic_types) {
    hash = fnv1a_64_combine(hash, generic.compatible_fingerprint);
  }
  return hash;
}

bool field_types_compatible(const FieldType &local, const FieldType &remote);
bool primitive_array_element_type_id(uint32_t array_type_id,
                                     uint32_t &element_type_id);
bool field_types_compatible_top_level(const FieldType &local,
                                      const FieldType &remote);

// ============================================================================
// FieldInfo - Field metadata (name, type, id)
// ============================================================================

/// Field information including wire identity, type, and compatible dispatch.
class FieldInfo {
public:
  int32_t field_id;         // Wire tag ID; -1 means name-based identity
  int16_t matched_field_id; // Local compatible dispatch; -1 means unmatched
  std::string field_name;   // Field name
  FieldType field_type;     // Field type information

  FieldInfo() : field_id(-1), matched_field_id(-1) {}

  FieldInfo(std::string name, FieldType type)
      : field_id(-1), matched_field_id(-1), field_name(std::move(name)),
        field_type(std::move(type)) {}

  /// write field info to buffer (for serialization)
  Result<std::vector<uint8_t>, Error> to_bytes() const;

  /// Read field info from buffer (for deserialization)
  static Result<FieldInfo, Error> from_bytes(Buffer &buffer);

  bool operator==(const FieldInfo &other) const {
    return field_name == other.field_name && field_type == other.field_type;
  }
};

// ============================================================================
// TypeMeta - Complete type metadata (for schema evolution)
// ============================================================================

/// Type metadata containing all field information
/// Used for schema evolution to compare remote and local type schemas
class TypeMeta {
public:
  int64_t hash;     // Type hash for fast comparison
  uint32_t type_id; // Wire TypeId (COMPATIBLE_STRUCT or NAMED_*)
  // Stored as unsigned; 0xffffffff means "unset".
  uint32_t user_type_id; // User type ID (when identity_kind == BY_ID)
  IdentityKind identity_kind;
  std::string namespace_str; // Namespace (when identity_kind == BY_NAME)
  std::string type_name;     // Type name (when identity_kind == BY_NAME)
  bool register_by_name;     // Convenience mirror of identity_kind == BY_NAME
  std::vector<FieldInfo> field_infos; // Field information

  TypeMeta()
      : hash(0), type_id(0), user_type_id(kInvalidUserTypeId),
        identity_kind(IdentityKind::UNBOUND), register_by_name(false) {}

  /// Create TypeMeta from field information
  static TypeMeta from_fields(uint32_t tid, const std::string &ns,
                              const std::string &name, bool by_name,
                              uint32_t user_type_id,
                              std::vector<FieldInfo> fields);

  /// Create TypeMeta with explicit wire identity kind.
  static TypeMeta from_fields(uint32_t tid, IdentityKind ik,
                              const std::string &ns, const std::string &name,
                              uint32_t user_type_id,
                              std::vector<FieldInfo> fields);

  /// write type meta to buffer (for serialization)
  Result<std::vector<uint8_t>, Error> to_bytes() const;

  /// Read type meta from buffer (for deserialization)
  /// @param buffer Source buffer
  /// @param local_type_info Local type information (for field ID assignment)
  static Result<std::unique_ptr<TypeMeta>, Error>
  from_bytes(Buffer &buffer, const TypeMeta *local_type_info,
             uint32_t max_type_fields = 512,
             uint32_t max_type_meta_bytes = 4096);

  /// Read type meta from buffer with pre-read header
  /// @param buffer Source buffer (positioned after header)
  /// @param header Pre-read 8-byte header
  static Result<std::unique_ptr<TypeMeta>, Error>
  from_bytes_with_header(Buffer &buffer, int64_t header,
                         uint32_t max_type_fields = 512,
                         uint32_t max_type_meta_bytes = 4096);

  /// skip type meta in buffer without parsing
  static Result<void, Error> skip_bytes_for_validated_header(Buffer &buffer,
                                                             int64_t header);

  /// Check struct version consistency
  static Result<void, Error> check_struct_version(int32_t read_version,
                                                  int32_t local_version,
                                                  const std::string &type_name);

  /// get sorted field infos (sorted according to xlang spec)
  static std::vector<FieldInfo> sort_field_infos(std::vector<FieldInfo> fields);

  /// Assign local compatible-reader dispatch IDs without changing wire tags.
  static Result<void, Error>
  assign_local_dispatch_ids(const TypeMeta *local_type,
                            std::vector<FieldInfo> &remote_fields);

  /// Return true when adapted remote fields match the local struct fields
  /// 1-to-1 in exact sorted order with exact wire shapes (no conversions).
  static bool
  is_isomorphic_to_local(const TypeMeta &local_type,
                         const std::vector<FieldInfo> &remote_fields);

  const std::vector<FieldInfo> &get_field_infos() const { return field_infos; }
  int64_t get_hash() const { return hash; }
  uint32_t get_type_id() const { return type_id; }
  IdentityKind get_identity_kind() const { return identity_kind; }
  const std::string &get_type_name() const { return type_name; }
  const std::string &get_namespace() const { return namespace_str; }

  /// Computes the fingerprint string for a struct type used in schema
  /// versioning.
  ///
  /// Fingerprint Format:
  ///   Each field contributes: `<field_id_or_name>,<type_id>,<ref>,<nullable>;`
  ///   Tagged fields are sorted by numeric tag ID; untagged fields are sorted
  ///   lexicographically by snake_case field name.
  ///
  /// Field Components:
  ///   - field_id_or_name: tag ID as string if configured, otherwise snake_case
  ///   field name
  ///   - type_id: Fory TypeId as decimal string (e.g., "4" for INT32)
  ///   - ref: "1" if reference tracking enabled, "0" otherwise (always "0" in
  ///   C++)
  ///   - nullable: "1" if null flag is written, "0" otherwise
  ///
  /// Example fingerprints:
  ///   - With tag IDs: "0,4,0,0;1,12,0,1;"
  ///   - With field names: "age,4,0,0;name,12,0,1;"
  ///
  /// This format is consistent across Go, Java, Rust, and C++ implementations.
  static std::string
  compute_struct_fingerprint(const std::vector<FieldInfo> &field_infos);

  /// Compute struct version hash from field metadata.
  ///
  /// Uses compute_struct_fingerprint to build the fingerprint string,
  /// then hashes it with MurmurHash3_x64_128 using seed 47, and takes
  /// the low 32 bits as signed i32.
  ///
  /// This provides the cross-language struct version ID used by class
  /// version checking, consistent with Go, Java, and Rust implementations.
  static int32_t compute_struct_version(const TypeMeta &meta);

private:
  /// Compute hash from type meta bytes
  static int64_t compute_hash(const std::vector<uint8_t> &meta_bytes);
};

// ============================================================================
// Helper utilities for building field metadata
// ============================================================================

namespace detail {

inline constexpr int32_t kFieldNameIdentity = -1;
inline constexpr int32_t kMaxFieldTag = (1 << 29) - 1;

inline uint32_t to_type_id(TypeId id) { return static_cast<uint32_t>(id); }

template <typename T> struct is_shared_ptr : std::false_type {};
template <typename T>
struct is_shared_ptr<std::shared_ptr<T>> : std::true_type {};
template <typename T>
inline constexpr bool is_shared_ptr_v = is_shared_ptr<T>::value;

template <typename T> struct is_unique_ptr : std::false_type {};
template <typename T, typename D>
struct is_unique_ptr<std::unique_ptr<T, D>> : std::true_type {};
template <typename T>
inline constexpr bool is_unique_ptr_v = is_unique_ptr<T>::value;

template <typename T, typename Enable = void> struct FieldTypeBuilder;

template <typename T>
using decay_t = std::remove_cv_t<std::remove_reference_t<T>>;

template <typename T> struct is_string_view : std::false_type {};
template <typename CharT, typename Traits>
struct is_string_view<std::basic_string_view<CharT, Traits>> : std::true_type {
};
template <typename T>
inline constexpr bool is_string_view_v = is_string_view<T>::value;

template <typename T, typename = void>
struct has_serializer_type_id : std::false_type {};

template <typename T>
struct has_serializer_type_id<
    T, std::void_t<decltype(Serializer<decay_t<T>>::type_id)>>
    : std::true_type {};

template <typename T>
inline constexpr bool has_serializer_type_id_v =
    has_serializer_type_id<T>::value;

template <typename T> FieldType build_field_type(bool nullable = false) {
  return FieldTypeBuilder<T>::build(nullable);
}

template <typename T>
struct FieldTypeBuilder<T, std::enable_if_t<is_optional_v<decay_t<T>>>> {
  using Inner = typename decay_t<T>::value_type;
  static FieldType build(bool) {
    FieldType inner = FieldTypeBuilder<Inner>::build(true);
    inner.nullable = true;
    return inner;
  }
};

template <typename T>
struct FieldTypeBuilder<T, std::enable_if_t<is_shared_ptr_v<decay_t<T>>>> {
  using Inner = typename decay_t<T>::element_type;
  static FieldType build(bool) {
    if constexpr (std::is_polymorphic_v<Inner>) {
      FieldType ft(to_type_id(TypeId::UNKNOWN), true);
      return ft;
    } else {
      FieldType inner = FieldTypeBuilder<Inner>::build(true);
      inner.nullable = true;
      return inner;
    }
  }
};

template <typename T>
struct FieldTypeBuilder<T, std::enable_if_t<is_unique_ptr_v<decay_t<T>>>> {
  using Inner = typename decay_t<T>::element_type;
  static FieldType build(bool) {
    if constexpr (std::is_polymorphic_v<Inner>) {
      FieldType ft(to_type_id(TypeId::UNKNOWN), true);
      return ft;
    } else {
      FieldType inner = FieldTypeBuilder<Inner>::build(true);
      inner.nullable = true;
      return inner;
    }
  }
};

template <typename T>
struct FieldTypeBuilder<T, std::enable_if_t<is_vector_v<decay_t<T>>>> {
  using Vec = decay_t<T>;
  using Element = element_type_t<Vec>;
  static FieldType build(bool nullable) {
    constexpr TypeId vec_type_id = Serializer<Vec>::type_id;
    if constexpr (vec_type_id == TypeId::LIST) {
      FieldType elem = FieldTypeBuilder<Element>::build(false);
      FieldType ft(to_type_id(vec_type_id), nullable);
      ft.add_generic(std::move(elem));
      return ft;
    } else {
      return FieldType(to_type_id(vec_type_id), nullable);
    }
  }
};

template <typename T>
struct FieldTypeBuilder<T, std::enable_if_t<is_list_v<decay_t<T>>>> {
  using List = decay_t<T>;
  using Element = typename List::value_type;
  static FieldType build(bool nullable) {
    FieldType elem = FieldTypeBuilder<Element>::build(false);
    FieldType ft(to_type_id(TypeId::LIST), nullable);
    ft.add_generic(std::move(elem));
    return ft;
  }
};

template <typename T>
struct FieldTypeBuilder<T, std::enable_if_t<is_deque_v<decay_t<T>>>> {
  using Deque = decay_t<T>;
  using Element = typename Deque::value_type;
  static FieldType build(bool nullable) {
    FieldType elem = FieldTypeBuilder<Element>::build(false);
    FieldType ft(to_type_id(TypeId::LIST), nullable);
    ft.add_generic(std::move(elem));
    return ft;
  }
};

template <typename T>
struct FieldTypeBuilder<T, std::enable_if_t<is_forward_list_v<decay_t<T>>>> {
  using FList = decay_t<T>;
  using Element = typename FList::value_type;
  static FieldType build(bool nullable) {
    FieldType elem = FieldTypeBuilder<Element>::build(false);
    FieldType ft(to_type_id(TypeId::LIST), nullable);
    ft.add_generic(std::move(elem));
    return ft;
  }
};

template <typename T>
struct FieldTypeBuilder<T, std::enable_if_t<is_set_like_v<decay_t<T>>>> {
  using Set = decay_t<T>;
  using Element = element_type_t<Set>;
  static FieldType build(bool nullable) {
    FieldType elem = FieldTypeBuilder<Element>::build(false);
    FieldType ft(to_type_id(Serializer<Set>::type_id), nullable);
    ft.add_generic(std::move(elem));
    return ft;
  }
};

template <typename T>
struct FieldTypeBuilder<T, std::enable_if_t<is_map_like_v<decay_t<T>>>> {
  using Map = decay_t<T>;
  using Key = key_type_t<Map>;
  using Value = mapped_type_t<Map>;
  static FieldType build(bool nullable) {
    FieldType key_ft = FieldTypeBuilder<Key>::build(false);
    FieldType value_ft = FieldTypeBuilder<Value>::build(false);
    FieldType ft(to_type_id(Serializer<Map>::type_id), nullable);
    ft.add_generic(std::move(key_ft));
    ft.add_generic(std::move(value_ft));
    return ft;
  }
};

template <typename CharT, typename Traits>
struct FieldTypeBuilder<std::basic_string_view<CharT, Traits>, void> {
  static FieldType build(bool nullable) {
    using StringT = std::basic_string<CharT, Traits>;
    return FieldTypeBuilder<StringT>::build(nullable);
  }
};

// Tuple FieldTypeBuilder - builds FieldType with all element types as generics
template <typename T>
struct FieldTypeBuilder<T, std::enable_if_t<is_tuple_v<decay_t<T>>>> {
  using Tuple = decay_t<T>;

  template <size_t... Is>
  static void add_element_types(FieldType &ft, std::index_sequence<Is...>) {
    (ft.add_generic(
         FieldTypeBuilder<std::tuple_element_t<Is, Tuple>>::build(false)),
     ...);
  }

  static FieldType build(bool nullable) {
    constexpr size_t tuple_size = std::tuple_size_v<Tuple>;
    FieldType ft(to_type_id(Serializer<Tuple>::type_id), nullable);
    if constexpr (tuple_size > 0) {
      add_element_types(ft, std::make_index_sequence<tuple_size>{});
    } else {
      // Empty tuple: use UNKNOWN as stub element type for schema encoding
      ft.add_generic(FieldType(static_cast<uint32_t>(TypeId::UNKNOWN), false));
    }
    return ft;
  }
};

// Specialization for enum types - xlang mode treats enums as non-nullable by
// default
template <typename T>
struct FieldTypeBuilder<T, std::enable_if_t<std::is_enum_v<decay_t<T>>>> {
  using Decayed = decay_t<T>;
  static FieldType build(bool nullable) {
    // In xlang mode, enum fields are non-nullable by default (like primitives).
    // This matches Java's ObjectSerializer.compute_struct_fingerprint behavior.
    return FieldType(to_type_id(Serializer<Decayed>::type_id), nullable);
  }
};

template <typename T>
struct FieldTypeBuilder<
    T, std::enable_if_t<
           !is_optional_v<decay_t<T>> && !is_shared_ptr_v<decay_t<T>> &&
           !is_unique_ptr_v<decay_t<T>> && !is_vector_v<decay_t<T>> &&
           !is_list_v<decay_t<T>> && !is_deque_v<decay_t<T>> &&
           !is_forward_list_v<decay_t<T>> && !is_set_like_v<decay_t<T>> &&
           !is_map_like_v<decay_t<T>> && !is_string_view_v<decay_t<T>> &&
           !is_tuple_v<decay_t<T>> && !std::is_enum_v<decay_t<T>> &&
           has_serializer_type_id_v<decay_t<T>>>> {
  using Decayed = decay_t<T>;
  static FieldType build(bool nullable) {
    return FieldType(to_type_id(Serializer<Decayed>::type_id), nullable);
  }
};

template <typename T>
Result<FieldType, Error> build_field_type_with_resolver(TypeResolver &resolver,
                                                        bool nullable);

inline bool field_node_has_override(const FieldNodeSpec &spec,
                                    int8_t node_index) {
  return node_index >= 0 &&
         (spec.kind_[node_index] != FieldNodeKind::Default ||
          spec.encoding_[node_index] != Encoding::Default ||
          spec.scalar_[node_index] != FieldScalarKind::Inferred);
}

template <typename Element> constexpr TypeId primitive_array_type_id() {
  using Decayed = decay_t<Element>;
  if constexpr (std::is_same_v<Decayed, bool>) {
    return TypeId::BOOL_ARRAY;
  } else if constexpr (std::is_same_v<Decayed, int8_t>) {
    return TypeId::INT8_ARRAY;
  } else if constexpr (std::is_same_v<Decayed, int16_t>) {
    return TypeId::INT16_ARRAY;
  } else if constexpr (std::is_same_v<Decayed, int32_t> ||
                       std::is_same_v<Decayed, int>) {
    return TypeId::INT32_ARRAY;
  } else if constexpr (std::is_same_v<Decayed, int64_t> ||
                       std::is_same_v<Decayed, long long>) {
    return TypeId::INT64_ARRAY;
  } else if constexpr (std::is_same_v<Decayed, uint8_t>) {
    return TypeId::UINT8_ARRAY;
  } else if constexpr (std::is_same_v<Decayed, uint16_t>) {
    return TypeId::UINT16_ARRAY;
  } else if constexpr (std::is_same_v<Decayed, uint32_t> ||
                       std::is_same_v<Decayed, unsigned int>) {
    return TypeId::UINT32_ARRAY;
  } else if constexpr (std::is_same_v<Decayed, uint64_t> ||
                       std::is_same_v<Decayed, unsigned long long>) {
    return TypeId::UINT64_ARRAY;
  } else if constexpr (std::is_same_v<Decayed, float16_t>) {
    return TypeId::FLOAT16_ARRAY;
  } else if constexpr (std::is_same_v<Decayed, bfloat16_t>) {
    return TypeId::BFLOAT16_ARRAY;
  } else if constexpr (std::is_same_v<Decayed, float>) {
    return TypeId::FLOAT32_ARRAY;
  } else if constexpr (std::is_same_v<Decayed, double>) {
    return TypeId::FLOAT64_ARRAY;
  }
  return TypeId::ARRAY;
}

template <typename Element>
TypeId vector_type_id_for_spec(const FieldNodeSpec &spec, int8_t node_index,
                               TypeId default_type_id) {
  if (node_index < 0) {
    return default_type_id;
  }
  if (spec.kind_[node_index] == FieldNodeKind::List) {
    return TypeId::LIST;
  }
  if (spec.kind_[node_index] != FieldNodeKind::Array) {
    return default_type_id;
  }
  const int8_t child = spec.child0_[node_index];
  if (child < 0 || spec.kind_[child] != FieldNodeKind::Scalar) {
    return TypeId::ARRAY;
  }
  return primitive_array_type_id<Element>();
}

template <typename FieldT>
void apply_integer_encoding(FieldType &ft, const FieldNodeSpec &spec,
                            int8_t node_index) {
  using Decayed = decay_t<FieldT>;
  const Encoding enc =
      node_index >= 0 ? spec.encoding_[node_index] : Encoding::Default;
  if (enc == Encoding::Default) {
    return;
  }
  if constexpr (std::is_same_v<Decayed, uint8_t>) {
    ft.set_type_id(static_cast<uint32_t>(TypeId::UINT8));
  } else if constexpr (std::is_same_v<Decayed, uint16_t>) {
    ft.set_type_id(static_cast<uint32_t>(TypeId::UINT16));
  } else if constexpr (std::is_same_v<Decayed, uint32_t>) {
    ft.set_type_id(static_cast<uint32_t>(
        enc == Encoding::Fixed ? TypeId::UINT32 : TypeId::VAR_UINT32));
  } else if constexpr (std::is_same_v<Decayed, uint64_t>) {
    ft.set_type_id(static_cast<uint32_t>(enc == Encoding::Fixed
                                             ? TypeId::UINT64
                                             : (enc == Encoding::Tagged
                                                    ? TypeId::TAGGED_UINT64
                                                    : TypeId::VAR_UINT64)));
  } else if constexpr (std::is_same_v<Decayed, int32_t> ||
                       std::is_same_v<Decayed, int>) {
    ft.set_type_id(static_cast<uint32_t>(
        enc == Encoding::Fixed ? TypeId::INT32 : TypeId::VARINT32));
  } else if constexpr (std::is_same_v<Decayed, int64_t> ||
                       std::is_same_v<Decayed, long long>) {
    ft.set_type_id(static_cast<uint32_t>(
        enc == Encoding::Fixed ? TypeId::INT64
                               : (enc == Encoding::Tagged ? TypeId::TAGGED_INT64
                                                          : TypeId::VARINT64)));
  }
}

template <typename T>
FieldType build_field_type_with_spec(bool nullable, const FieldNodeSpec &spec,
                                     int8_t node_index = 0) {
  using Decayed = decay_t<T>;
  const FieldNodeKind node_kind =
      node_index >= 0 ? spec.kind_[node_index] : FieldNodeKind::Default;

  if constexpr (is_optional_v<Decayed>) {
    using Inner = typename Decayed::value_type;
    const int8_t child = node_kind == FieldNodeKind::Inner
                             ? spec.child0_[node_index]
                             : node_index;
    FieldType inner = build_field_type_with_spec<Inner>(true, spec, child);
    inner.nullable = true;
    return inner;
  } else if constexpr (is_shared_ptr_v<Decayed>) {
    using Inner = typename Decayed::element_type;
    if constexpr (std::is_polymorphic_v<Inner>) {
      return FieldType(to_type_id(TypeId::UNKNOWN), true);
    } else {
      const int8_t child = node_kind == FieldNodeKind::Inner
                               ? spec.child0_[node_index]
                               : node_index;
      FieldType inner = build_field_type_with_spec<Inner>(true, spec, child);
      inner.nullable = true;
      return inner;
    }
  } else if constexpr (::fory::detail::is_shared_weak_v<Decayed>) {
    using Inner = nullable_element_t<Decayed>;
    if constexpr (std::is_polymorphic_v<Inner>) {
      return FieldType(to_type_id(TypeId::UNKNOWN), true);
    } else {
      const int8_t child = node_kind == FieldNodeKind::Inner
                               ? spec.child0_[node_index]
                               : node_index;
      FieldType inner = build_field_type_with_spec<Inner>(true, spec, child);
      inner.nullable = true;
      return inner;
    }
  } else if constexpr (is_unique_ptr_v<Decayed>) {
    using Inner = typename Decayed::element_type;
    if constexpr (std::is_polymorphic_v<Inner>) {
      return FieldType(to_type_id(TypeId::UNKNOWN), true);
    } else {
      const int8_t child = node_kind == FieldNodeKind::Inner
                               ? spec.child0_[node_index]
                               : node_index;
      FieldType inner = build_field_type_with_spec<Inner>(true, spec, child);
      inner.nullable = true;
      return inner;
    }
  } else if constexpr (is_vector_v<Decayed>) {
    using Element = element_type_t<Decayed>;
    constexpr TypeId default_type_id = Serializer<Decayed>::type_id;
    const bool force_list = node_kind == FieldNodeKind::List;
    const TypeId type_id =
        vector_type_id_for_spec<Element>(spec, node_index, default_type_id);
    if (type_id == TypeId::LIST) {
      const int8_t child = force_list ? spec.child0_[node_index] : -1;
      FieldType elem =
          field_node_has_override(spec, child)
              ? build_field_type_with_spec<Element>(false, spec, child)
              : FieldTypeBuilder<Element>::build(false);
      FieldType ft(to_type_id(TypeId::LIST), nullable);
      ft.add_generic(std::move(elem));
      return ft;
    }
    return FieldType(to_type_id(type_id), nullable);
  } else if constexpr (is_list_v<Decayed> || is_deque_v<Decayed> ||
                       is_forward_list_v<Decayed>) {
    using Element = typename Decayed::value_type;
    const int8_t child =
        node_kind == FieldNodeKind::List ? spec.child0_[node_index] : -1;
    FieldType elem =
        field_node_has_override(spec, child)
            ? build_field_type_with_spec<Element>(false, spec, child)
            : FieldTypeBuilder<Element>::build(false);
    FieldType ft(to_type_id(TypeId::LIST), nullable);
    ft.add_generic(std::move(elem));
    return ft;
  } else if constexpr (is_set_like_v<Decayed>) {
    using Element = element_type_t<Decayed>;
    const int8_t child =
        node_kind == FieldNodeKind::Set ? spec.child0_[node_index] : -1;
    FieldType elem =
        field_node_has_override(spec, child)
            ? build_field_type_with_spec<Element>(false, spec, child)
            : FieldTypeBuilder<Element>::build(false);
    FieldType ft(to_type_id(Serializer<Decayed>::type_id), nullable);
    ft.add_generic(std::move(elem));
    return ft;
  } else if constexpr (is_map_like_v<Decayed>) {
    using Key = key_type_t<Decayed>;
    using Value = mapped_type_t<Decayed>;
    const int8_t key_child =
        node_kind == FieldNodeKind::Map ? spec.child0_[node_index] : -1;
    const int8_t value_child =
        node_kind == FieldNodeKind::Map ? spec.child1_[node_index] : -1;
    FieldType key_ft =
        field_node_has_override(spec, key_child)
            ? build_field_type_with_spec<Key>(false, spec, key_child)
            : FieldTypeBuilder<Key>::build(false);
    FieldType value_ft =
        field_node_has_override(spec, value_child)
            ? build_field_type_with_spec<Value>(false, spec, value_child)
            : FieldTypeBuilder<Value>::build(false);
    FieldType ft(to_type_id(Serializer<Decayed>::type_id), nullable);
    ft.add_generic(std::move(key_ft));
    ft.add_generic(std::move(value_ft));
    return ft;
  } else {
    FieldType ft = FieldTypeBuilder<Decayed>::build(nullable);
    apply_integer_encoding<Decayed>(ft, spec, node_index);
    return ft;
  }
}

template <typename Tuple, size_t Index>
Result<void, Error> add_tuple_element_types(TypeResolver &resolver,
                                            FieldType &ft) {
  if constexpr (Index < std::tuple_size_v<Tuple>) {
    using Elem = std::tuple_element_t<Index, Tuple>;
    FORY_TRY(elem_ft, build_field_type_with_resolver<Elem>(resolver, false));
    ft.add_generic(std::move(elem_ft));
    return add_tuple_element_types<Tuple, Index + 1>(resolver, ft);
  } else {
    return Result<void, Error>();
  }
}

inline bool type_resolver_is_compatible(const TypeResolver &resolver);

template <typename T>
Result<FieldType, Error> build_field_type_with_resolver(TypeResolver &resolver,
                                                        bool nullable) {
  using Decayed = decay_t<T>;
  if constexpr (is_optional_v<Decayed>) {
    using Inner = typename Decayed::value_type;
    FORY_TRY(inner, build_field_type_with_resolver<Inner>(resolver, true));
    inner.nullable = true;
    return inner;
  } else if constexpr (is_shared_ptr_v<Decayed>) {
    using Inner = typename Decayed::element_type;
    if constexpr (std::is_polymorphic_v<Inner>) {
      return FieldType(to_type_id(TypeId::UNKNOWN), true);
    } else {
      FORY_TRY(inner, build_field_type_with_resolver<Inner>(resolver, true));
      inner.nullable = true;
      return inner;
    }
  } else if constexpr (::fory::detail::is_shared_weak_v<Decayed>) {
    using Inner = nullable_element_t<Decayed>;
    if constexpr (std::is_polymorphic_v<Inner>) {
      return FieldType(to_type_id(TypeId::UNKNOWN), true);
    } else {
      FORY_TRY(inner, build_field_type_with_resolver<Inner>(resolver, true));
      inner.nullable = true;
      return inner;
    }
  } else if constexpr (is_unique_ptr_v<Decayed>) {
    using Inner = typename Decayed::element_type;
    if constexpr (std::is_polymorphic_v<Inner>) {
      return FieldType(to_type_id(TypeId::UNKNOWN), true);
    } else {
      FORY_TRY(inner, build_field_type_with_resolver<Inner>(resolver, true));
      inner.nullable = true;
      return inner;
    }
  } else if constexpr (is_vector_v<Decayed>) {
    using Vec = Decayed;
    using Element = element_type_t<Vec>;
    constexpr TypeId vec_type_id = Serializer<Vec>::type_id;
    if constexpr (vec_type_id == TypeId::LIST) {
      FORY_TRY(elem, build_field_type_with_resolver<Element>(resolver, false));
      FieldType ft(to_type_id(vec_type_id), nullable);
      ft.add_generic(std::move(elem));
      return ft;
    } else {
      return FieldType(to_type_id(vec_type_id), nullable);
    }
  } else if constexpr (is_list_v<Decayed>) {
    using Element = typename Decayed::value_type;
    FORY_TRY(elem, build_field_type_with_resolver<Element>(resolver, false));
    FieldType ft(to_type_id(TypeId::LIST), nullable);
    ft.add_generic(std::move(elem));
    return ft;
  } else if constexpr (is_deque_v<Decayed>) {
    using Element = typename Decayed::value_type;
    FORY_TRY(elem, build_field_type_with_resolver<Element>(resolver, false));
    FieldType ft(to_type_id(TypeId::LIST), nullable);
    ft.add_generic(std::move(elem));
    return ft;
  } else if constexpr (is_forward_list_v<Decayed>) {
    using Element = typename Decayed::value_type;
    FORY_TRY(elem, build_field_type_with_resolver<Element>(resolver, false));
    FieldType ft(to_type_id(TypeId::LIST), nullable);
    ft.add_generic(std::move(elem));
    return ft;
  } else if constexpr (is_set_like_v<Decayed>) {
    using Set = Decayed;
    using Element = element_type_t<Set>;
    FORY_TRY(elem, build_field_type_with_resolver<Element>(resolver, false));
    FieldType ft(to_type_id(Serializer<Set>::type_id), nullable);
    ft.add_generic(std::move(elem));
    return ft;
  } else if constexpr (is_map_like_v<Decayed>) {
    using Map = Decayed;
    using Key = key_type_t<Map>;
    using Value = mapped_type_t<Map>;
    FORY_TRY(key_ft, build_field_type_with_resolver<Key>(resolver, false));
    FORY_TRY(val_ft, build_field_type_with_resolver<Value>(resolver, false));
    FieldType ft(to_type_id(Serializer<Map>::type_id), nullable);
    ft.add_generic(std::move(key_ft));
    ft.add_generic(std::move(val_ft));
    return ft;
  } else if constexpr (is_string_view_v<Decayed>) {
    using StringT = std::basic_string<typename Decayed::value_type,
                                      typename Decayed::traits_type>;
    return build_field_type_with_resolver<StringT>(resolver, nullable);
  } else if constexpr (is_tuple_v<Decayed>) {
    constexpr size_t tuple_size = std::tuple_size_v<Decayed>;
    FieldType ft(to_type_id(Serializer<Decayed>::type_id), nullable);
    if constexpr (tuple_size > 0) {
      FORY_RETURN_IF_ERROR((add_tuple_element_types<Decayed, 0>(resolver, ft)));
    } else {
      ft.add_generic(FieldType(static_cast<uint32_t>(TypeId::UNKNOWN), false));
    }
    return ft;
  } else {
    FieldType ft = FieldTypeBuilder<Decayed>::build(nullable);
    if (is_user_type(static_cast<TypeId>(ft.type_id))) {
      // Fory 2.0 (P0-1): FieldType strips wire registration identity so
      // schemas match regardless of whether nested types are registered by ID,
      // by name, or left unregistered.
      if constexpr (std::is_enum_v<Decayed>) {
        ft.set_type_id(static_cast<uint32_t>(TypeId::ENUM));
      } else if constexpr (is_fory_serializable_v<Decayed>) {
        const uint32_t resolved_type_id =
            type_resolver_is_compatible(resolver) &&
                    meta::StructEvolving<Decayed>::value
                ? static_cast<uint32_t>(TypeId::COMPATIBLE_STRUCT)
                : static_cast<uint32_t>(TypeId::STRUCT);
        ft.set_type_id(resolved_type_id);
      } else {
        ft.set_type_id(strip_user_type_identity(ft.type_id));
      }
    }
    return ft;
  }
}

template <typename T>
Result<FieldType, Error>
build_field_type_with_resolver_and_spec(TypeResolver &resolver, bool nullable,
                                        const FieldNodeSpec &spec,
                                        int8_t node_index = 0) {
  using Decayed = decay_t<T>;
  const FieldNodeKind node_kind =
      node_index >= 0 ? spec.kind_[node_index] : FieldNodeKind::Default;

  if constexpr (is_optional_v<Decayed>) {
    using Inner = typename Decayed::value_type;
    const int8_t child = node_kind == FieldNodeKind::Inner
                             ? spec.child0_[node_index]
                             : node_index;
    FORY_TRY(inner, (build_field_type_with_resolver_and_spec<Inner>(
                        resolver, true, spec, child)));
    inner.nullable = true;
    return inner;
  } else if constexpr (is_shared_ptr_v<Decayed>) {
    using Inner = typename Decayed::element_type;
    if constexpr (std::is_polymorphic_v<Inner>) {
      return FieldType(to_type_id(TypeId::UNKNOWN), true);
    } else {
      const int8_t child = node_kind == FieldNodeKind::Inner
                               ? spec.child0_[node_index]
                               : node_index;
      FORY_TRY(inner, (build_field_type_with_resolver_and_spec<Inner>(
                          resolver, true, spec, child)));
      inner.nullable = true;
      return inner;
    }
  } else if constexpr (::fory::detail::is_shared_weak_v<Decayed>) {
    using Inner = nullable_element_t<Decayed>;
    if constexpr (std::is_polymorphic_v<Inner>) {
      return FieldType(to_type_id(TypeId::UNKNOWN), true);
    } else {
      const int8_t child = node_kind == FieldNodeKind::Inner
                               ? spec.child0_[node_index]
                               : node_index;
      FORY_TRY(inner, (build_field_type_with_resolver_and_spec<Inner>(
                          resolver, true, spec, child)));
      inner.nullable = true;
      return inner;
    }
  } else if constexpr (is_unique_ptr_v<Decayed>) {
    using Inner = typename Decayed::element_type;
    if constexpr (std::is_polymorphic_v<Inner>) {
      return FieldType(to_type_id(TypeId::UNKNOWN), true);
    } else {
      const int8_t child = node_kind == FieldNodeKind::Inner
                               ? spec.child0_[node_index]
                               : node_index;
      FORY_TRY(inner, (build_field_type_with_resolver_and_spec<Inner>(
                          resolver, true, spec, child)));
      inner.nullable = true;
      return inner;
    }
  } else if constexpr (is_vector_v<Decayed>) {
    using Element = element_type_t<Decayed>;
    constexpr TypeId default_type_id = Serializer<Decayed>::type_id;
    const bool force_list = node_kind == FieldNodeKind::List;
    const TypeId type_id =
        vector_type_id_for_spec<Element>(spec, node_index, default_type_id);
    if (type_id == TypeId::LIST) {
      const int8_t child = force_list ? spec.child0_[node_index] : -1;
      FORY_TRY(elem, (field_node_has_override(spec, child)
                          ? build_field_type_with_resolver_and_spec<Element>(
                                resolver, false, spec, child)
                          : build_field_type_with_resolver<Element>(resolver,
                                                                    false)));
      FieldType ft(to_type_id(TypeId::LIST), nullable);
      ft.add_generic(std::move(elem));
      return ft;
    }
    return FieldType(to_type_id(type_id), nullable);
  } else if constexpr (is_list_v<Decayed> || is_deque_v<Decayed> ||
                       is_forward_list_v<Decayed>) {
    using Element = typename Decayed::value_type;
    const int8_t child =
        node_kind == FieldNodeKind::List ? spec.child0_[node_index] : -1;
    FORY_TRY(elem,
             (field_node_has_override(spec, child)
                  ? build_field_type_with_resolver_and_spec<Element>(
                        resolver, false, spec, child)
                  : build_field_type_with_resolver<Element>(resolver, false)));
    FieldType ft(to_type_id(TypeId::LIST), nullable);
    ft.add_generic(std::move(elem));
    return ft;
  } else if constexpr (is_set_like_v<Decayed>) {
    using Element = element_type_t<Decayed>;
    const int8_t child =
        node_kind == FieldNodeKind::Set ? spec.child0_[node_index] : -1;
    FORY_TRY(elem,
             (field_node_has_override(spec, child)
                  ? build_field_type_with_resolver_and_spec<Element>(
                        resolver, false, spec, child)
                  : build_field_type_with_resolver<Element>(resolver, false)));
    FieldType ft(to_type_id(Serializer<Decayed>::type_id), nullable);
    ft.add_generic(std::move(elem));
    return ft;
  } else if constexpr (is_map_like_v<Decayed>) {
    using Key = key_type_t<Decayed>;
    using Value = mapped_type_t<Decayed>;
    const int8_t key_child =
        node_kind == FieldNodeKind::Map ? spec.child0_[node_index] : -1;
    const int8_t value_child =
        node_kind == FieldNodeKind::Map ? spec.child1_[node_index] : -1;
    FORY_TRY(key_ft,
             (field_node_has_override(spec, key_child)
                  ? build_field_type_with_resolver_and_spec<Key>(
                        resolver, false, spec, key_child)
                  : build_field_type_with_resolver<Key>(resolver, false)));
    FORY_TRY(value_ft,
             (field_node_has_override(spec, value_child)
                  ? build_field_type_with_resolver_and_spec<Value>(
                        resolver, false, spec, value_child)
                  : build_field_type_with_resolver<Value>(resolver, false)));
    FieldType ft(to_type_id(Serializer<Decayed>::type_id), nullable);
    ft.add_generic(std::move(key_ft));
    ft.add_generic(std::move(value_ft));
    return ft;
  } else {
    FORY_TRY(ft, (build_field_type_with_resolver<Decayed>(resolver, nullable)));
    apply_integer_encoding<Decayed>(ft, spec, node_index);
    return ft;
  }
}

// Helper template functions to compute is_nullable and track_ref at compile
// time. These replace constexpr lambdas which have issues on MSVC.
template <typename ActualFieldType, typename T, size_t Index,
          typename UnwrappedFieldType>
constexpr bool compute_is_nullable() {
  if constexpr (::fory::detail::has_field_config_v<T> &&
                ::fory::detail::GetFieldConfigEntry<T, Index>::has_entry &&
                ::fory::detail::GetFieldConfigEntry<T, Index>::nullable) {
    return true;
  } else {
    // Default: nullable if std::optional or smart pointers.
    return is_optional_v<UnwrappedFieldType> ||
           is_shared_ptr_v<UnwrappedFieldType> ||
           is_unique_ptr_v<UnwrappedFieldType>;
  }
}

template <typename ActualFieldType, typename T, size_t Index>
constexpr bool compute_track_ref() {
  if constexpr (::fory::detail::has_field_config_v<T> &&
                ::fory::detail::GetFieldConfigEntry<T, Index>::has_entry &&
                ::fory::detail::GetFieldConfigEntry<T, Index>::ref) {
    return true;
  } else {
    using UnwrappedFieldType = fory::unwrap_field_t<ActualFieldType>;
    return ::fory::detail::is_shared_ptr_v<UnwrappedFieldType> ||
           ::fory::detail::is_shared_weak_v<UnwrappedFieldType>;
  }
}

template <typename ActualFieldType, typename T, size_t Index>
constexpr int32_t compute_field_id() {
  if constexpr (::fory::detail::has_field_config_v<T>) {
    constexpr int32_t config_id =
        ::fory::detail::GetFieldConfigEntry<T, Index>::id;
    if constexpr (::fory::detail::GetFieldConfigEntry<T, Index>::has_id) {
      static_assert(config_id >= 0, "Fory field id must be non-negative");
      static_assert(config_id <= kMaxFieldTag,
                    "Fory field id exceeds the wire TAG_ID range");
      return config_id;
    }
  }
  return -1;
}

// Helper to check if a type is unsigned integer
template <typename T> struct is_unsigned_integer : std::false_type {};
template <> struct is_unsigned_integer<uint8_t> : std::true_type {};
template <> struct is_unsigned_integer<uint16_t> : std::true_type {};
template <> struct is_unsigned_integer<uint32_t> : std::true_type {};
template <> struct is_unsigned_integer<uint64_t> : std::true_type {};
template <typename T>
inline constexpr bool is_unsigned_integer_v = is_unsigned_integer<T>::value;

// Helper to get inner type of optional, or the type itself
template <typename T, typename Enable = void> struct unwrap_optional_inner {
  using type = T;
};
template <typename T>
struct unwrap_optional_inner<T, std::enable_if_t<is_optional_v<decay_t<T>>>> {
  using type = typename decay_t<T>::value_type;
};
template <typename T>
using unwrap_optional_inner_t = typename unwrap_optional_inner<T>::type;

// Helper to compute the correct type_id for unsigned types based on the
// effective field spec.
template <typename FieldT, typename StructT, size_t Index>
constexpr uint32_t compute_unsigned_type_id() {
  if constexpr (::fory::detail::has_field_config_v<StructT>) {
    constexpr auto enc =
        ::fory::detail::GetFieldConfigEntry<StructT, Index>::encoding;
    // Handle inner type for std::optional
    using InnerType = unwrap_optional_inner_t<FieldT>;
    if constexpr (std::is_same_v<InnerType, uint8_t>) {
      return static_cast<uint32_t>(TypeId::UINT8);
    } else if constexpr (std::is_same_v<InnerType, uint16_t>) {
      return static_cast<uint32_t>(TypeId::UINT16);
    } else if constexpr (std::is_same_v<InnerType, uint32_t>) {
      // uint32_t defaults to Serializer<uint32_t>::type_id (VAR_UINT32);
      // only an explicit fixed field config should emit UINT32 metadata.
      if constexpr (enc == Encoding::Fixed) {
        return static_cast<uint32_t>(TypeId::UINT32);
      }
      return static_cast<uint32_t>(TypeId::VAR_UINT32);
    } else if constexpr (std::is_same_v<InnerType, uint64_t>) {
      if constexpr (enc == Encoding::Fixed) {
        return static_cast<uint32_t>(TypeId::UINT64);
      } else if constexpr (enc == Encoding::Tagged) {
        return static_cast<uint32_t>(TypeId::TAGGED_UINT64);
      }
      return static_cast<uint32_t>(TypeId::VAR_UINT64);
    }
  }
  // Not an unsigned type with configured encoding; use the type default.
  return 0;
}

// Helper to compute the correct type_id for signed types based on encoding
template <typename FieldT, typename StructT, size_t Index>
constexpr uint32_t compute_signed_type_id() {
  if constexpr (::fory::detail::has_field_config_v<StructT>) {
    constexpr auto enc =
        ::fory::detail::GetFieldConfigEntry<StructT, Index>::encoding;
    using InnerType = unwrap_optional_inner_t<FieldT>;
    if constexpr (std::is_same_v<InnerType, int32_t> ||
                  std::is_same_v<InnerType, int>) {
      if constexpr (enc == Encoding::Fixed) {
        return static_cast<uint32_t>(TypeId::INT32);
      }
    } else if constexpr (std::is_same_v<InnerType, int64_t> ||
                         std::is_same_v<InnerType, long long>) {
      if constexpr (enc == Encoding::Fixed) {
        return static_cast<uint32_t>(TypeId::INT64);
      } else if constexpr (enc == Encoding::Tagged) {
        return static_cast<uint32_t>(TypeId::TAGGED_INT64);
      }
    }
  }
  return 0;
}

template <typename T, size_t Index> struct FieldInfoBuilder {
  static FieldInfo build() {
    using MetaDesc = decltype(fory_field_info(std::declval<T>()));
    const auto field_names = MetaDesc::Names;
    const auto &field_ptrs = MetaDesc::ptrs_ref();

    // Convert camel_case field name to snake_case for cross-language
    // compatibility
    std::string_view original_name = field_names[Index];
    constexpr size_t max_snake_len = 128; // Reasonable max for field names
    auto [snake_buffer, snake_len] =
        ::fory::to_snake_case<max_snake_len>(original_name);
    std::string field_name(snake_buffer.data(), snake_len);

    const auto field_entry = std::get<Index>(field_ptrs);
    using RawFieldType = meta::FieldRawTypeT<T, decltype(field_entry)>;
    using ActualFieldType =
        std::remove_cv_t<std::remove_reference_t<RawFieldType>>;
    using UnwrappedFieldType = fory::unwrap_field_t<ActualFieldType>;

    constexpr bool is_nullable =
        compute_is_nullable<ActualFieldType, T, Index, UnwrappedFieldType>();
    constexpr bool track_ref = compute_track_ref<ActualFieldType, T, Index>();
    constexpr int32_t field_id = compute_field_id<ActualFieldType, T, Index>();

    constexpr FieldNodeSpec spec =
        ::fory::detail::GetFieldConfigEntry<T, Index>::spec;
    FieldType field_type =
        build_field_type_with_spec<UnwrappedFieldType>(false, spec);

    // Override nullable and track_ref from field-level metadata
    field_type.nullable = is_nullable;
    field_type.track_ref = track_ref;
    field_type.ref_mode = make_ref_mode(is_nullable, track_ref);
#ifdef FORY_DEBUG
    // DEBUG: Print field info for debugging fingerprint mismatch
    std::cerr << "[xlang][debug] FieldInfoBuilder T=" << typeid(T).name()
              << " Index=" << Index << " field=" << field_name
              << " type_id=" << field_type.type_id
              << " is_nullable=" << is_nullable << " track_ref=" << track_ref
              << std::endl;
#endif
    FieldInfo info(std::move(field_name), std::move(field_type));
    info.field_id = field_id;
    return info;
  }

  static Result<FieldInfo, Error> build_with_resolver(TypeResolver &resolver) {
    using MetaDesc = decltype(fory_field_info(std::declval<T>()));
    const auto field_names = MetaDesc::Names;
    const auto &field_ptrs = MetaDesc::ptrs_ref();

    // Convert camel_case field name to snake_case for cross-language
    // compatibility
    std::string_view original_name = field_names[Index];
    constexpr size_t max_snake_len = 128; // Reasonable max for field names
    auto [snake_buffer, snake_len] =
        ::fory::to_snake_case<max_snake_len>(original_name);
    std::string field_name(snake_buffer.data(), snake_len);

    const auto field_entry = std::get<Index>(field_ptrs);
    using RawFieldType = meta::FieldRawTypeT<T, decltype(field_entry)>;
    using ActualFieldType =
        std::remove_cv_t<std::remove_reference_t<RawFieldType>>;
    using UnwrappedFieldType = fory::unwrap_field_t<ActualFieldType>;

    constexpr bool is_nullable =
        compute_is_nullable<ActualFieldType, T, Index, UnwrappedFieldType>();
    constexpr bool track_ref = compute_track_ref<ActualFieldType, T, Index>();
    constexpr int32_t field_id = compute_field_id<ActualFieldType, T, Index>();

    constexpr FieldNodeSpec spec =
        ::fory::detail::GetFieldConfigEntry<T, Index>::spec;
    FORY_TRY(field_type,
             (build_field_type_with_resolver_and_spec<UnwrappedFieldType>(
                 resolver, false, spec)));

    // Override nullable and track_ref from field-level metadata
    field_type.nullable = is_nullable;
    field_type.track_ref = track_ref;
    field_type.ref_mode = make_ref_mode(is_nullable, track_ref);
#ifdef FORY_DEBUG
    // DEBUG: Print field info for debugging fingerprint mismatch
    std::cerr << "[xlang][debug] FieldInfoBuilder T=" << typeid(T).name()
              << " Index=" << Index << " field=" << field_name
              << " type_id=" << field_type.type_id
              << " is_nullable=" << is_nullable << " track_ref=" << track_ref
              << std::endl;
#endif
    FieldInfo info(std::move(field_name), std::move(field_type));
    info.field_id = field_id;
    return info;
  }
};

template <typename T, size_t... Indices>
std::vector<FieldInfo> build_field_infos(std::index_sequence<Indices...>) {
  std::vector<FieldInfo> fields;
  fields.reserve(sizeof...(Indices));
  (fields.push_back(FieldInfoBuilder<T, Indices>::build()), ...);
  return fields;
}

template <typename T>
Result<void, Error> append_field_infos(TypeResolver &, std::vector<FieldInfo> &,
                                       std::index_sequence<>) {
  return Result<void, Error>();
}

template <typename T, size_t Index, size_t... Rest>
Result<void, Error> append_field_infos(TypeResolver &resolver,
                                       std::vector<FieldInfo> &fields,
                                       std::index_sequence<Index, Rest...>) {
  FORY_TRY(info, (FieldInfoBuilder<T, Index>::build_with_resolver(resolver)));
  fields.push_back(std::move(info));
  return append_field_infos<T>(resolver, fields,
                               std::index_sequence<Rest...>{});
}

template <typename T, size_t... Indices>
Result<std::vector<FieldInfo>, Error>
build_field_infos_with_resolver(TypeResolver &resolver,
                                std::index_sequence<Indices...>) {
  std::vector<FieldInfo> fields;
  fields.reserve(sizeof...(Indices));
  auto append_fields = [&](auto index_sequence) -> Result<void, Error> {
    return append_field_infos<T>(resolver, fields, index_sequence);
  };
  FORY_RETURN_IF_ERROR(append_fields(std::index_sequence<Indices...>{}));
  return fields;
}

} // namespace detail

// ============================================================================
// Helper function to encode meta strings at registration time
// ============================================================================

/// encode a meta string for namespace or type_name using the appropriate
/// encoder. This is called during registration to pre-compute the encoded form.
Result<std::unique_ptr<CachedMetaString>, Error>
encode_meta_string(const std::string &value, bool is_namespace);

// ============================================================================
// TypeResolver - central registry for type metadata and configuration
// ============================================================================
// Note: Harness and TypeInfo are defined in type_info.h (included via
// context.h)

class TypeResolver {
public:
  TypeResolver();
  TypeResolver(const TypeResolver &) = delete;
  TypeResolver &operator=(const TypeResolver &) = delete;

  void apply_config(const Config &config);

  bool compatible() const { return compatible_; }

  template <typename T> const TypeMeta &struct_meta();
  template <typename T> TypeMeta clone_struct_meta();
  template <typename T> const std::vector<size_t> &sorted_indices();

  /// get type info by type ID (for internal types)
  /// @return const pointer to TypeInfo if found, error otherwise
  Result<const TypeInfo *, Error> get_type_info_by_id(uint32_t type_id) const;

  /// get type info by type ID and user type ID (for user-registered types)
  /// @return const pointer to TypeInfo if found, error otherwise
  Result<const TypeInfo *, Error>
  get_user_type_info_by_id(uint32_t type_id, uint32_t user_type_id) const;

  /// get type info by namespace and type name (for namespaced types)
  /// @return const pointer to TypeInfo if found, error otherwise
  Result<const TypeInfo *, Error>
  get_type_info_by_name(const std::string &ns,
                        const std::string &type_name) const;

  /// get TypeInfo by type_index (used for looking up registered types)
  /// @return const pointer to TypeInfo if found, error otherwise
  Result<const TypeInfo *, Error>
  get_type_info(const std::type_index &type_index) const;

  /// get TypeInfo by compile-time type ID (fast path for template types)
  /// Works for enums, structs, and any registered type.
  /// @return const pointer to TypeInfo if found, error otherwise
  template <typename T> Result<const TypeInfo *, Error> get_type_info() const;

  /// Process-unique dense slot index for a concrete C++ type T (distinct across
  /// template instantiations such as PageResult<Order> vs PageResult<User>).
  template <typename T> static inline uint32_t local_type_slot_index() {
    static const uint32_t idx = next_local_type_slot_index();
    return idx;
  }

  /// O(1) lookup (and lazy UNBOUND initialization on first miss) of the
  /// per-target LocalTypeSlot for any concrete struct, enum, union, or ext
  /// type.
  template <typename T>
  FORY_ALWAYS_INLINE Result<LocalTypeSlot *, Error> get_or_init_local_slot();

  /// Convenience O(1) lookup returning the local TypeInfo (registered or
  /// lazily initialized UNBOUND) for concrete static target T.
  template <typename T>
  FORY_ALWAYS_INLINE Result<const TypeInfo *, Error>
  get_or_init_local_type_info();

  template <typename T> Result<void, Error> register_any_type();

  /// Builds the final TypeResolver by completing all partial type infos
  /// created during registration.
  ///
  /// This method processes all types that were registered. During registration,
  /// types are stored in `partial_type_infos` without their complete
  /// type metadata to avoid circular dependencies. This method:
  ///
  /// 1. Iterates through all partial type infos
  /// 2. Calls their `sorted_field_infos` function to get complete field
  /// information
  /// 3. Builds complete TypeMeta and serializes it to bytes
  /// 4. Returns a new TypeResolver with all type infos fully initialized
  ///
  /// @return A new TypeResolver with all type infos fully initialized and ready
  /// for use.
  Result<std::unique_ptr<TypeResolver>, Error> build_final_type_resolver();

  /// Deep clones the TypeResolver for use in a new context.
  ///
  /// This method creates a deep clone of the TypeResolver. All TypeInfo
  /// objects are cloned into new instances owned by the new TypeResolver.
  /// This ensures thread safety when cloning for use in different contexts.
  ///
  /// @return A new TypeResolver instance with cloned TypeInfo objects
  std::unique_ptr<TypeResolver> clone() const;

private:
  friend class BaseFory;
  friend class Fory;

  template <typename T> Result<void, Error> register_by_id(uint32_t type_id);

  template <typename T>
  Result<void, Error> register_by_name(const std::string &ns,
                                       const std::string &type_name);

  template <typename T>
  Result<void, Error> register_ext_type_by_id(uint32_t type_id);

  template <typename T>
  Result<void, Error> register_ext_type_by_name(const std::string &ns,
                                                const std::string &type_name);

  template <typename T>
  Result<void, Error> register_union_by_id(uint32_t type_id);

  template <typename T>
  Result<void, Error> register_union_by_name(const std::string &ns,
                                             const std::string &type_name);

  template <typename T>
  static Result<std::unique_ptr<TypeInfo>, Error>
  build_struct_type_info(uint32_t type_id, uint32_t user_type_id,
                         std::string ns, std::string type_name,
                         bool register_by_name);

  template <typename T>
  static Result<std::unique_ptr<TypeInfo>, Error>
  build_enum_type_info(uint32_t type_id, uint32_t user_type_id, std::string ns,
                       std::string type_name, bool register_by_name);

  template <typename T>
  static Result<std::unique_ptr<TypeInfo>, Error>
  build_ext_type_info(uint32_t type_id, uint32_t user_type_id, std::string ns,
                      std::string type_name, bool register_by_name);

  template <typename T>
  static Result<std::unique_ptr<TypeInfo>, Error>
  build_union_type_info(uint32_t type_id, uint32_t user_type_id, std::string ns,
                        std::string type_name, bool register_by_name);

  template <typename T> static Harness make_struct_harness();

  template <typename T> static Harness make_struct_harness_impl(std::true_type);

  template <typename T>
  static Harness make_struct_harness_impl(std::false_type);

  template <typename T> static Harness make_serializer_harness();

  template <typename T>
  static void harness_write_adapter(const void *value, WriteContext &ctx,
                                    RefMode ref_mode, bool write_type_info,
                                    bool has_generics);

  template <typename T>
  static void *harness_read_adapter(ReadContext &ctx, RefMode ref_mode,
                                    bool read_type_info);

  template <typename T>
  static void *harness_read_adapter_abstract(ReadContext &ctx, RefMode ref_mode,
                                             bool read_type_info);

  template <typename T>
  static void harness_write_data_adapter(const void *value, WriteContext &ctx,
                                         bool has_generics);

  template <typename T>
  static void *harness_read_data_adapter(ReadContext &ctx);

  template <typename T>
  static void *harness_read_data_adapter_abstract(ReadContext &ctx);

  template <typename T> static void harness_destroy_adapter(void *ptr);

  static void harness_destroy_adapter_noop(void *ptr);

  template <typename T>
  static Result<std::vector<FieldInfo>, Error>
  harness_struct_sorted_fields(TypeResolver &resolver);

  template <typename T>
  static Result<std::vector<FieldInfo>, Error>
  harness_empty_sorted_fields(TypeResolver &resolver);

  template <typename T>
  static void *harness_read_compatible_adapter(ReadContext &ctx,
                                               const TypeInfo *ti);

  template <typename T>
  static void *harness_read_compatible_adapter_abstract(ReadContext &ctx,
                                                        const TypeInfo *ti);

  template <typename Source, typename Target>
  static void *harness_struct_read_as(ReadContext &ctx,
                                      const TypeInfo *type_info);

  template <typename Source, typename Target>
  static void *harness_exact_read_as(ReadContext &ctx,
                                     const TypeInfo *type_info);

  template <typename Source, typename Current, bool MatchAddress>
  static Harness::ReadAsFn find_struct_read_impl(const std::type_info &target);

  template <typename Source, typename Bases, bool MatchAddress,
            size_t Index = 0>
  static Harness::ReadAsFn find_base_read_impl(const std::type_info &target);

  template <typename Source, typename Current>
  static Harness::ReadAsFn find_struct_read(const std::type_info &target);

  template <typename T>
  static Harness::ReadAsFn find_exact_read(const std::type_info &target);

  static std::string make_name_key(const std::string &ns,
                                   const std::string &name);
  static uint64_t make_user_type_key(uint32_t type_id, uint32_t user_type_id);
  static uint32_t next_local_type_slot_index();

  template <typename T>
  FORY_NOINLINE Result<LocalTypeSlot *, Error>
  init_unbound_local_slot(uint32_t idx);

  void bind_registered_local_slot(TypeInfo *info);

  /// Register a TypeInfo, taking ownership and storing in primary storage.
  /// Returns pointer to the stored TypeInfo (owned by TypeResolver).
  Result<TypeInfo *, Error>
  register_type_internal(uint64_t ctid, std::unique_ptr<TypeInfo> info);

  // For runtime polymorphic lookups (smart pointers with dynamic types)
  void register_type_internal_runtime(const std::type_index &type_index,
                                      TypeInfo *info);

  void check_registration_thread();

  void register_builtin_types();

  bool compatible_;
  bool xlang_;
  bool check_struct_version_;
  bool track_ref_;

  std::thread::id registration_thread_id_;
  bool finalized_;

  // Primary storage - owns all registered/builtin TypeInfo objects
  std::vector<std::unique_ptr<TypeInfo>> type_infos_;
  // Owns lazily initialized UNBOUND TypeInfo objects and their wire stubs.
  // Never exposed to dynamic registries.
  std::vector<std::unique_ptr<TypeInfo>> local_unbound_type_infos_;
  // Per-target O(1) slot table indexed by local_type_slot_index<T>().
  std::vector<LocalTypeSlot> local_slots_;

  // Lookup maps - store raw pointers (borrowed from primary storage)
  // Using compile-time type ID (uint64_t) - fast for template lookups
  // FlatIntMap is optimized for integer keys with minimal overhead
  util::U64PtrMap<TypeInfo> type_info_by_ctid_{256};
  util::U32PtrMap<TypeInfo> type_info_by_id_{256};
  util::U64PtrMap<TypeInfo> user_type_info_by_id_{256};
  fory::flat_hash_map<std::string, TypeInfo *> type_info_by_name_;
  util::U64PtrMap<TypeInfo> partial_type_infos_{256};

  // For runtime polymorphic lookups (smart pointers) - uses std::type_index
  fory::flat_hash_map<std::type_index, TypeInfo *> type_info_by_runtime_type_;
};

// Alias for backward compatibility (already defined above as top-level)
// using TypeInfo = TypeInfo;

// ============================================================================
// Inline implementations
// ============================================================================

inline TypeResolver::TypeResolver()
    : compatible_(false), xlang_(false), check_struct_version_(true),
      track_ref_(true), registration_thread_id_(std::this_thread::get_id()),
      finalized_(false) {
  register_builtin_types();
}

inline void TypeResolver::apply_config(const Config &config) {
  compatible_ = config.compatible;
  xlang_ = config.xlang;
  check_struct_version_ = config.check_struct_version;
  track_ref_ = config.track_ref;
}

inline void TypeResolver::check_registration_thread() {
  FORY_CHECK(std::this_thread::get_id() == registration_thread_id_)
      << "TypeResolver registration methods must be called from the same "
         "thread that created the TypeResolver";
  FORY_CHECK(!finalized_)
      << "TypeResolver has been finalized, cannot register more types";
}

template <typename Source, typename Target>
inline void *TypeResolver::harness_struct_read_as(ReadContext &ctx,
                                                  const TypeInfo *type_info) {
  static_assert(std::is_convertible_v<Source *, Target *>,
                "polymorphic read target must be an accessible base");
  if constexpr (std::is_abstract_v<Source> ||
                !std::is_default_constructible_v<Source>) {
    ctx.set_error(Error::type_error(
        "Cannot deserialize abstract or non-default-constructible type"));
    return nullptr;
  } else {
    void *value = ctx.is_compatible()
                      ? harness_read_compatible_adapter<Source>(ctx, type_info)
                      : harness_read_data_adapter<Source>(ctx);
    return static_cast<Target *>(static_cast<Source *>(value));
  }
}

template <typename Source, typename Target>
inline void *TypeResolver::harness_exact_read_as(ReadContext &ctx,
                                                 const TypeInfo *type_info) {
  static_assert(std::is_convertible_v<Source *, Target *>,
                "polymorphic read target must be an accessible base");
  // Custom serializers own their wire compatibility and have no generated
  // compatible reader. Their exact reader must use the same data entry point
  // in both modes.
  if (FORY_PREDICT_FALSE(type_info->harness.read_data_fn == nullptr)) {
    ctx.set_error(Error::type_error(
        "No harness read function for polymorphic type deserialization"));
    return nullptr;
  }
  void *value = type_info->harness.read_data_fn(ctx);
  return static_cast<Target *>(static_cast<Source *>(value));
}

template <typename Source, typename Bases, bool MatchAddress, size_t Index>
inline Harness::ReadAsFn
TypeResolver::find_base_read_impl(const std::type_info &target) {
  if constexpr (Index == std::tuple_size_v<Bases>) {
    return nullptr;
  } else {
    using BaseToken = std::tuple_element_t<Index, Bases>;
    using Base = typename BaseToken::Type;
    Harness::ReadAsFn read_as =
        find_struct_read_impl<Source, Base, MatchAddress>(target);
    if (read_as != nullptr) {
      return read_as;
    }
    return find_base_read_impl<Source, Bases, MatchAddress, Index + 1>(target);
  }
}

template <typename Source, typename Current, bool MatchAddress>
inline Harness::ReadAsFn
TypeResolver::find_struct_read_impl(const std::type_info &target) {
  const std::type_info &current = typeid(Current);
  const bool matches = MatchAddress ? &target == &current : target == current;
  if (matches) {
    if constexpr (std::is_convertible_v<Source *, Current *>) {
      return &harness_struct_read_as<Source, Current>;
    }
    return nullptr;
  }
  using MetaDesc = decltype(meta::fory_field_info(std::declval<Current>()));
  return find_base_read_impl<Source, typename MetaDesc::DirectBaseTypes,
                             MatchAddress>(target);
}

template <typename Source, typename Current>
inline Harness::ReadAsFn
TypeResolver::find_struct_read(const std::type_info &target) {
  // RTTI objects normally share an address. Search every declared base by
  // address first so the hot path never calls type_info::operator==; repeat
  // with portable equality only for types whose RTTI crosses DSO boundaries.
  Harness::ReadAsFn read_as =
      find_struct_read_impl<Source, Current, true>(target);
  if (FORY_PREDICT_TRUE(read_as != nullptr)) {
    return read_as;
  }
  return find_struct_read_impl<Source, Current, false>(target);
}

template <typename T>
inline Harness::ReadAsFn
TypeResolver::find_exact_read(const std::type_info &target) {
  const std::type_info &current = typeid(T);
  if (&target == &current || target == current) {
    return &harness_exact_read_as<T, T>;
  }
  return nullptr;
}

namespace detail {

template <typename T>
inline void any_write_adapter(const std::any &value, WriteContext &ctx) {
  const T *ptr = std::any_cast<T>(&value);
  if (ptr != nullptr) {
    Serializer<T>::write_data(*ptr, ctx);
    return;
  }
  const auto *shared_ptr = std::any_cast<std::shared_ptr<T>>(&value);
  if (shared_ptr != nullptr) {
    if (FORY_PREDICT_FALSE(!(*shared_ptr))) {
      ctx.set_error(Error::invalid("std::any stored shared_ptr is null"));
      return;
    }
    Serializer<T>::write_data(**shared_ptr, ctx);
    return;
  }
  ctx.set_error(Error::type_error("std::any stored value type mismatch"));
}

template <typename T> inline std::any any_read_adapter(ReadContext &ctx) {
  if (FORY_PREDICT_FALSE(!ctx.reserve_graph_memory(sizeof(T)))) {
    return std::any();
  }
  T value = Serializer<T>::read_data(ctx);
  if (FORY_PREDICT_FALSE(ctx.has_error())) {
    return std::any();
  }
  if constexpr (std::is_copy_constructible<T>::value) {
    return std::any(std::move(value));
  }
  return std::any(std::make_shared<T>(std::move(value)));
}

template <typename T>
inline std::any any_read_adapter_abstract(ReadContext &ctx) {
  ctx.set_error(Error::type_error("Cannot deserialize abstract type"));
  return std::any();
}

inline bool type_resolver_is_compatible(const TypeResolver &resolver) {
  return resolver.compatible();
}

} // namespace detail

template <typename T> const TypeMeta &TypeResolver::struct_meta() {
  auto slot_res = get_or_init_local_slot<T>();
  FORY_CHECK(slot_res.ok()) << slot_res.error().to_string();
  const TypeInfo *info = slot_res.value()->type_info;
  FORY_CHECK(info != nullptr && info->type_meta)
      << "Type metadata not initialized for requested struct";
  return *info->type_meta;
}

template <typename T> TypeMeta TypeResolver::clone_struct_meta() {
  return struct_meta<T>();
}

template <typename T>
const std::vector<size_t> &TypeResolver::sorted_indices() {
  auto slot_res = get_or_init_local_slot<T>();
  FORY_CHECK(slot_res.ok()) << slot_res.error().to_string();
  const TypeInfo *info = slot_res.value()->type_info;
  FORY_CHECK(info != nullptr) << "Type info not initialized for struct";
  return info->sorted_indices;
}

inline void TypeResolver::bind_registered_local_slot(TypeInfo *info) {
  if (info == nullptr || info->local_slot_index == kInvalidLocalSlotIndex) {
    return;
  }
  const uint32_t idx = info->local_slot_index;
  if (idx >= local_slots_.size()) {
    local_slots_.resize(idx + 1);
  }
  LocalTypeSlot &slot = local_slots_[idx];
  slot.type_info = info;
  slot.wire_type_info = info;
  slot.is_registered = true;
  if (info->type_id == static_cast<uint32_t>(TypeId::COMPATIBLE_STRUCT) &&
      info->type_meta != nullptr) {
    slot.local_header_hash = info->type_meta->hash;
  } else {
    slot.local_header_hash = std::numeric_limits<int64_t>::min();
  }
}

template <typename T>
FORY_ALWAYS_INLINE Result<LocalTypeSlot *, Error>
TypeResolver::get_or_init_local_slot() {
  const uint32_t idx = local_type_slot_index<T>();
  if (FORY_PREDICT_TRUE(idx < local_slots_.size() &&
                        local_slots_[idx].type_info != nullptr)) {
    return &local_slots_[idx];
  }
  return init_unbound_local_slot<T>(idx);
}

template <typename T>
FORY_ALWAYS_INLINE Result<const TypeInfo *, Error>
TypeResolver::get_or_init_local_type_info() {
  FORY_TRY(slot, get_or_init_local_slot<T>());
  return slot->type_info;
}

template <typename T>
FORY_NOINLINE Result<LocalTypeSlot *, Error>
TypeResolver::init_unbound_local_slot(uint32_t idx) {
  // Check if already registered in ctid map (e.g. before slot binding).
  constexpr uint64_t ctid = type_index<T>();
  if (TypeInfo *existing = type_info_by_ctid_.get_or_default(ctid, nullptr);
      existing != nullptr) {
    existing->local_slot_index = idx;
    bind_registered_local_slot(existing);
    return &local_slots_[idx];
  }

  if (idx >= local_slots_.size()) {
    local_slots_.resize(idx + 1);
  }

  if constexpr (is_fory_serializable_v<T>) {
    const uint32_t actual_type_id =
        compatible_ && meta::StructEvolving<T>::value
            ? static_cast<uint32_t>(TypeId::COMPATIBLE_STRUCT)
            : static_cast<uint32_t>(TypeId::STRUCT);
    auto entry = std::make_unique<TypeInfo>();
    entry->type_id = actual_type_id;
    entry->user_type_id = kInvalidUserTypeId;
    entry->identity_kind = IdentityKind::UNBOUND;
    entry->register_by_name = false;
    entry->is_external = false;
    entry->local_slot_index = idx;

    using MetaDesc = decltype(fory_field_info(std::declval<T>()));
    constexpr size_t field_count = MetaDesc::Size;
    const auto field_names = MetaDesc::Names;
    entry->type_name = std::string(MetaDesc::Name);

    entry->name_to_index.reserve(field_count);
    for (size_t i = 0; i < field_count; ++i) {
      constexpr size_t max_snake_len = 128;
      auto [snake_buffer, snake_len] =
          ::fory::to_snake_case<max_snake_len>(field_names[i]);
      entry->name_to_index.emplace(std::string(snake_buffer.data(), snake_len),
                                   i);
    }

    FORY_TRY(sorted_fields, harness_struct_sorted_fields<T>(*this));
    entry->sorted_indices.reserve(field_count);
    for (const auto &sorted_field : sorted_fields) {
      auto *name_entry = entry->name_to_index.find(sorted_field.field_name);
      FORY_CHECK(name_entry != nullptr);
      entry->sorted_indices.push_back(name_entry->second);
    }

    TypeMeta meta =
        TypeMeta::from_fields(actual_type_id, IdentityKind::UNBOUND, "", "",
                              kInvalidUserTypeId, std::move(sorted_fields));
    int64_t local_hash = std::numeric_limits<int64_t>::min();
    if (actual_type_id == static_cast<uint32_t>(TypeId::COMPATIBLE_STRUCT)) {
      FORY_TRY(type_def, meta.to_bytes());
      entry->type_def = std::move(type_def);
      Buffer buf(entry->type_def.data(),
                 static_cast<uint32_t>(entry->type_def.size()), false);
      buf.writer_index(static_cast<uint32_t>(entry->type_def.size()));
      FORY_TRY(parsed_meta,
               TypeMeta::from_bytes(buf, nullptr,
                                    std::numeric_limits<uint32_t>::max(),
                                    std::numeric_limits<uint32_t>::max()));
      local_hash = parsed_meta->hash;
      entry->type_meta = std::move(parsed_meta);
    } else {
      entry->type_meta = std::make_unique<TypeMeta>(std::move(meta));
    }

    // UNBOUND wire stub shares the exact same TypeMeta but holds an empty
    // Harness so stream back-refs can never dispatch dynamically or leak this
    // local target to sibling structs.
    auto wire_stub = std::make_unique<TypeInfo>();
    wire_stub->type_id = actual_type_id;
    wire_stub->user_type_id = kInvalidUserTypeId;
    wire_stub->identity_kind = IdentityKind::UNBOUND;
    wire_stub->register_by_name = false;
    wire_stub->is_external = false;
    wire_stub->type_meta = std::make_unique<TypeMeta>(*entry->type_meta);

    const TypeInfo *entry_ptr = entry.get();
    const TypeInfo *stub_ptr = wire_stub.get();
    local_unbound_type_infos_.push_back(std::move(entry));
    local_unbound_type_infos_.push_back(std::move(wire_stub));

    LocalTypeSlot &slot = local_slots_[idx];
    slot.type_info = entry_ptr;
    slot.wire_type_info = stub_ptr;
    slot.local_header_hash = local_hash;
    slot.is_registered = false;
    return &slot;
  } else if constexpr (std::is_enum_v<T>) {
    auto entry = std::make_unique<TypeInfo>();
    entry->type_id = static_cast<uint32_t>(TypeId::ENUM);
    entry->user_type_id = kInvalidUserTypeId;
    entry->identity_kind = IdentityKind::UNBOUND;
    entry->register_by_name = false;
    entry->is_external = false;
    entry->local_slot_index = idx;
    const TypeInfo *entry_ptr = entry.get();
    local_unbound_type_infos_.push_back(std::move(entry));
    LocalTypeSlot &slot = local_slots_[idx];
    slot.type_info = entry_ptr;
    slot.wire_type_info = entry_ptr;
    slot.local_header_hash = std::numeric_limits<int64_t>::min();
    slot.is_registered = false;
    return &slot;
  } else if constexpr (is_union_type(Serializer<T>::type_id)) {
    auto entry = std::make_unique<TypeInfo>();
    entry->type_id = static_cast<uint32_t>(TypeId::UNION);
    entry->user_type_id = kInvalidUserTypeId;
    entry->identity_kind = IdentityKind::UNBOUND;
    entry->register_by_name = false;
    entry->is_external = false;
    entry->local_slot_index = idx;
    const TypeInfo *entry_ptr = entry.get();
    local_unbound_type_infos_.push_back(std::move(entry));
    LocalTypeSlot &slot = local_slots_[idx];
    slot.type_info = entry_ptr;
    slot.wire_type_info = entry_ptr;
    slot.local_header_hash = std::numeric_limits<int64_t>::min();
    slot.is_registered = false;
    return &slot;
  } else if constexpr (is_ext_type(Serializer<T>::type_id)) {
    auto entry = std::make_unique<TypeInfo>();
    entry->type_id = static_cast<uint32_t>(TypeId::EXT);
    entry->user_type_id = kInvalidUserTypeId;
    entry->identity_kind = IdentityKind::UNBOUND;
    entry->register_by_name = false;
    entry->is_external = true;
    entry->local_slot_index = idx;
    const TypeInfo *entry_ptr = entry.get();
    local_unbound_type_infos_.push_back(std::move(entry));
    LocalTypeSlot &slot = local_slots_[idx];
    slot.type_info = entry_ptr;
    slot.wire_type_info = entry_ptr;
    slot.local_header_hash = std::numeric_limits<int64_t>::min();
    slot.is_registered = false;
    return &slot;
  } else {
    return Unexpected(Error::type_error("Type not registered"));
  }
}

template <typename T>
Result<const TypeInfo *, Error> TypeResolver::get_type_info() const {
  // Use compile-time type ID (uint64_t key) for fast lookup
  constexpr uint64_t ctid = type_index<T>();
  TypeInfo *info = type_info_by_ctid_.get_or_default(ctid, nullptr);
  if (FORY_PREDICT_TRUE(info != nullptr)) {
    return info;
  }
  return Unexpected(Error::type_error("Type not registered"));
}

template <typename T>
Result<const TypeInfo *, Error>
get_type_info_with_resolver(TypeResolver &resolver) {
  return resolver.get_type_info<T>();
}

template <typename T> Result<void, Error> TypeResolver::register_any_type() {
  check_registration_thread();
  using ChronoTimestamp = std::chrono::time_point<std::chrono::system_clock,
                                                  std::chrono::nanoseconds>;
  if constexpr (std::is_same_v<T, std::chrono::nanoseconds> ||
                std::is_same_v<T, ChronoTimestamp>) {
    // Chrono temporal serializers are explicit static adapters;
    // Any reads for shared DURATION/TIMESTAMP TypeInfo stay on the Fory carrier
    // types
    return Unexpected(Error::type_error(
        "Chrono temporal types are explicit static targets and cannot be "
        "registered for std::any"));
  } else {
    constexpr uint32_t static_type_id =
        static_cast<uint32_t>(Serializer<T>::type_id);
    TypeInfo *type_info = nullptr;
    if (is_internal_type(static_type_id)) {
      type_info = type_info_by_id_.get_or_default(static_type_id, nullptr);
      if (FORY_PREDICT_FALSE(type_info == nullptr)) {
        return Unexpected(Error::type_error("TypeInfo not found for type_id: " +
                                            std::to_string(static_type_id)));
      }
    } else {
      constexpr uint64_t ctid = type_index<T>();
      type_info = type_info_by_ctid_.get_or_default(ctid, nullptr);
      if (FORY_PREDICT_FALSE(type_info == nullptr)) {
        return Unexpected(Error::type_error("Type not registered"));
      }
    }

    type_info->harness.any_write_fn = &detail::any_write_adapter<T>;
    type_info->harness.any_read_fn = &detail::any_read_adapter<T>;
    register_type_internal_runtime(std::type_index(typeid(T)), type_info);
    return Result<void, Error>();
  }
}

template <typename T>
Result<void, Error> TypeResolver::register_by_id(uint32_t type_id) {
  check_registration_thread();
  if (type_id == kInvalidUserTypeId) {
    return Unexpected(Error::invalid(
        "type_id must be in range [0, 0xfffffffe] for register_by_id"));
  }

  constexpr uint64_t ctid = type_index<T>();

  if constexpr (is_fory_serializable_v<T>) {
    uint32_t actual_type_id =
        compatible_ && meta::StructEvolving<T>::value
            ? static_cast<uint32_t>(TypeId::COMPATIBLE_STRUCT)
            : static_cast<uint32_t>(TypeId::TYPED_STRUCT);
    uint32_t user_type_id = type_id;

    FORY_TRY(info, build_struct_type_info<T>(actual_type_id, user_type_id, "",
                                             "", false));
    if (!info->harness.valid()) {
      return Unexpected(
          Error::invalid("Harness for registered type is incomplete"));
    }

    // Register and get back the stored pointer
    FORY_TRY(stored_ptr, register_type_internal(ctid, std::move(info)));
    // Also register for runtime polymorphic lookups and partial type infos
    partial_type_infos_.put(ctid, stored_ptr);
    register_type_internal_runtime(std::type_index(typeid(T)), stored_ptr);
    return Result<void, Error>();
  } else if constexpr (std::is_enum_v<T>) {
    uint32_t actual_type_id = static_cast<uint32_t>(TypeId::TYPED_ENUM);
    uint32_t user_type_id = type_id;

    FORY_TRY(info, build_enum_type_info<T>(actual_type_id, user_type_id, "", "",
                                           false));
    if (!info->harness.valid()) {
      return Unexpected(
          Error::invalid("Harness for registered enum type is incomplete"));
    }

    FORY_TRY(stored_ptr, register_type_internal(ctid, std::move(info)));
    partial_type_infos_.put(ctid, stored_ptr);
    register_type_internal_runtime(std::type_index(typeid(T)), stored_ptr);
    return Result<void, Error>();
  } else {
    static_assert(is_fory_serializable_v<T>,
                  "register_by_id requires a type declared with FORY_STRUCT "
                  "or an enum type");
    return Result<void, Error>();
  }
}

template <typename T>
Result<void, Error>
TypeResolver::register_by_name(const std::string &ns,
                               const std::string &type_name) {
  check_registration_thread();
  if (type_name.empty()) {
    return Unexpected(
        Error::invalid("type_name must be non-empty for register_by_name"));
  }
  if (type_name.find('.') != std::string::npos) {
    return Unexpected(Error::invalid(
        "type_name must not contain '.' when namespace is provided"));
  }

  constexpr uint64_t ctid = type_index<T>();

  if constexpr (is_fory_serializable_v<T>) {
    // Fory 2.0 unifies compatible struct wire ID under COMPATIBLE_STRUCT;
    // identity_kind (BY_NAME) is encoded inside TypeMeta.
    uint32_t actual_type_id =
        compatible_ && meta::StructEvolving<T>::value
            ? static_cast<uint32_t>(TypeId::COMPATIBLE_STRUCT)
            : static_cast<uint32_t>(TypeId::NAMED_STRUCT);

    FORY_TRY(info, build_struct_type_info<T>(actual_type_id, kInvalidUserTypeId,
                                             ns, type_name, true));
    if (!info->harness.valid()) {
      return Unexpected(
          Error::invalid("Harness for registered type is incomplete"));
    }

    FORY_TRY(stored_ptr, register_type_internal(ctid, std::move(info)));
    partial_type_infos_.put(ctid, stored_ptr);
    register_type_internal_runtime(std::type_index(typeid(T)), stored_ptr);
    return Result<void, Error>();
  } else if constexpr (std::is_enum_v<T>) {
    uint32_t actual_type_id = static_cast<uint32_t>(TypeId::NAMED_ENUM);
    FORY_TRY(info, build_enum_type_info<T>(actual_type_id, kInvalidUserTypeId,
                                           ns, type_name, true));
    if (!info->harness.valid()) {
      return Unexpected(
          Error::invalid("Harness for registered enum type is incomplete"));
    }

    FORY_TRY(stored_ptr, register_type_internal(ctid, std::move(info)));
    partial_type_infos_.put(ctid, stored_ptr);
    register_type_internal_runtime(std::type_index(typeid(T)), stored_ptr);
    return Result<void, Error>();
  } else {
    static_assert(is_fory_serializable_v<T>,
                  "register_by_name requires a type declared with FORY_STRUCT "
                  "or an enum type");
    return Result<void, Error>();
  }
}

template <typename T>
Result<void, Error> TypeResolver::register_ext_type_by_id(uint32_t type_id) {
  check_registration_thread();
  if (type_id == kInvalidUserTypeId) {
    return Unexpected(Error::invalid("type_id must be in range [0, 0xfffffffe] "
                                     "for register_ext_type_by_id"));
  }

  constexpr uint64_t ctid = type_index<T>();

  uint32_t actual_type_id = static_cast<uint32_t>(TypeId::TYPED_EXT);
  uint32_t user_type_id = type_id;

  FORY_TRY(info,
           build_ext_type_info<T>(actual_type_id, user_type_id, "", "", false));

  FORY_TRY(stored_ptr, register_type_internal(ctid, std::move(info)));
  partial_type_infos_.put(ctid, stored_ptr);
  register_type_internal_runtime(std::type_index(typeid(T)), stored_ptr);
  return Result<void, Error>();
}

template <typename T>
Result<void, Error>
TypeResolver::register_ext_type_by_name(const std::string &ns,
                                        const std::string &type_name) {
  check_registration_thread();
  if (type_name.empty()) {
    return Unexpected(Error::invalid(
        "type_name must be non-empty for register_ext_type_by_name"));
  }
  if (type_name.find('.') != std::string::npos) {
    return Unexpected(Error::invalid(
        "type_name must not contain '.' when namespace is provided"));
  }

  constexpr uint64_t ctid = type_index<T>();

  uint32_t actual_type_id = static_cast<uint32_t>(TypeId::NAMED_EXT);
  FORY_TRY(info, build_ext_type_info<T>(actual_type_id, kInvalidUserTypeId, ns,
                                        type_name, true));

  FORY_TRY(stored_ptr, register_type_internal(ctid, std::move(info)));
  partial_type_infos_.put(ctid, stored_ptr);
  register_type_internal_runtime(std::type_index(typeid(T)), stored_ptr);
  return Result<void, Error>();
}

template <typename T>
Result<void, Error> TypeResolver::register_union_by_id(uint32_t type_id) {
  check_registration_thread();
  if (type_id == kInvalidUserTypeId) {
    return Unexpected(Error::invalid(
        "type_id must be in range [0, 0xfffffffe] for register_union_by_id"));
  }

  constexpr uint64_t ctid = type_index<T>();
  uint32_t actual_type_id = static_cast<uint32_t>(TypeId::TYPED_UNION);
  uint32_t user_type_id = type_id;

  FORY_TRY(info, build_union_type_info<T>(actual_type_id, user_type_id, "", "",
                                          false));

  FORY_TRY(stored_ptr, register_type_internal(ctid, std::move(info)));
  partial_type_infos_.put(ctid, stored_ptr);
  register_type_internal_runtime(std::type_index(typeid(T)), stored_ptr);
  return Result<void, Error>();
}

template <typename T>
Result<void, Error>
TypeResolver::register_union_by_name(const std::string &ns,
                                     const std::string &type_name) {
  check_registration_thread();
  if (type_name.empty()) {
    return Unexpected(Error::invalid(
        "type_name must be non-empty for register_union_by_name"));
  }
  if (type_name.find('.') != std::string::npos) {
    return Unexpected(Error::invalid(
        "type_name must not contain '.' when namespace is provided"));
  }

  constexpr uint64_t ctid = type_index<T>();

  uint32_t actual_type_id = static_cast<uint32_t>(TypeId::NAMED_UNION);
  FORY_TRY(info, build_union_type_info<T>(actual_type_id, kInvalidUserTypeId,
                                          ns, type_name, true));

  FORY_TRY(stored_ptr, register_type_internal(ctid, std::move(info)));
  partial_type_infos_.put(ctid, stored_ptr);
  register_type_internal_runtime(std::type_index(typeid(T)), stored_ptr);
  return Result<void, Error>();
}

template <typename T>
Result<std::unique_ptr<TypeInfo>, Error>
TypeResolver::build_struct_type_info(uint32_t type_id, uint32_t user_type_id,
                                     std::string ns, std::string type_name,
                                     bool register_by_name) {
  static_assert(is_fory_serializable_v<T>,
                "build_struct_type_info requires FORY_STRUCT types");

  if (type_id == 0) {
    type_id = static_cast<uint32_t>(TypeId::STRUCT);
  }

  auto entry = std::make_unique<TypeInfo>();
  entry->type_id = type_id;
  entry->user_type_id = user_type_id;
  entry->identity_kind = register_by_name ? IdentityKind::BY_NAME
                                          : (user_type_id != kInvalidUserTypeId
                                                 ? IdentityKind::BY_ID
                                                 : IdentityKind::UNBOUND);
  entry->namespace_name = std::move(ns);
  entry->register_by_name = register_by_name;
  entry->is_external = false;
  entry->local_slot_index = local_type_slot_index<T>();

  using MetaDesc = decltype(fory_field_info(std::declval<T>()));
  constexpr size_t field_count = MetaDesc::Size;
  const auto field_names = MetaDesc::Names;

  std::string resolved_name = type_name;
  if (resolved_name.empty()) {
    resolved_name = std::string(MetaDesc::Name);
  }
  if (register_by_name && resolved_name.empty()) {
    return Unexpected(Error::invalid(
        "Resolved type name must be non-empty when register_by_name is true"));
  }
  entry->type_name = std::move(resolved_name);

  entry->name_to_index.reserve(field_count);
  for (size_t i = 0; i < field_count; ++i) {
    // Convert camel_case field name to snake_case for cross-language
    // compatibility
    constexpr size_t max_snake_len = 128;
    auto [snake_buffer, snake_len] =
        ::fory::to_snake_case<max_snake_len>(field_names[i]);
    entry->name_to_index.emplace(std::string(snake_buffer.data(), snake_len),
                                 i);
  }

  auto field_infos =
      detail::build_field_infos<T>(std::make_index_sequence<field_count>{});
  auto sorted_fields = TypeMeta::sort_field_infos(std::move(field_infos));

  entry->sorted_indices.clear();
  entry->sorted_indices.reserve(field_count);
  for (const auto &sorted_field : sorted_fields) {
    auto *name_entry = entry->name_to_index.find(sorted_field.field_name);
    FORY_CHECK(name_entry != nullptr)
        << "Sorted field name '" << sorted_field.field_name
        << "' not found in original struct definition";
    entry->sorted_indices.push_back(name_entry->second);
  }

  entry->harness = make_struct_harness<T>();

  // Pre-encode namespace and type_name for efficient writing
  FORY_TRY(enc_ns, encode_meta_string(entry->namespace_name, true));
  entry->encoded_namespace = std::move(enc_ns);
  FORY_TRY(enc_tn, encode_meta_string(entry->type_name, false));
  entry->encoded_type_name = std::move(enc_tn);

  return entry;
}

template <typename T>
Result<std::unique_ptr<TypeInfo>, Error>
TypeResolver::build_enum_type_info(uint32_t type_id, uint32_t user_type_id,
                                   std::string ns, std::string type_name,
                                   bool register_by_name) {
  static_assert(std::is_enum_v<T>, "build_enum_type_info requires enum types");

  if (register_by_name && type_name.empty()) {
    return Unexpected(Error::invalid(
        "type_name must be non-empty when register_by_name is true"));
  }

  auto entry = std::make_unique<TypeInfo>();
  entry->type_id = type_id;
  entry->user_type_id = user_type_id;
  entry->identity_kind = register_by_name ? IdentityKind::BY_NAME
                                          : (user_type_id != kInvalidUserTypeId
                                                 ? IdentityKind::BY_ID
                                                 : IdentityKind::UNBOUND);
  entry->namespace_name = std::move(ns);
  entry->register_by_name = register_by_name;
  entry->is_external = false;
  entry->local_slot_index = local_type_slot_index<T>();

  // When a user explicitly provides a type_name via registration, Java stores
  // and writes that exact name. The ENUM_PREFIX "2" is only added when Java
  // auto-generates the type name from the class itself (via
  // encode_pkg_and_class). Since C++ users always explicitly provide the type
  // name, we should NOT add the prefix.
  if (!type_name.empty()) {
    entry->type_name = std::move(type_name);
  } else {
    entry->type_name = std::string(typeid(T).name());
  }

  entry->harness = make_serializer_harness<T>();
  if (!entry->harness.valid()) {
    return Unexpected(Error::invalid("Harness for enum type is incomplete"));
  }

  // Pre-encode namespace and type_name for efficient writing
  FORY_TRY(enc_ns, encode_meta_string(entry->namespace_name, true));
  entry->encoded_namespace = std::move(enc_ns);
  FORY_TRY(enc_tn, encode_meta_string(entry->type_name, false));
  entry->encoded_type_name = std::move(enc_tn);

  if (register_by_name) {
    TypeMeta meta = TypeMeta::from_fields(
        type_id, entry->namespace_name, entry->type_name, register_by_name,
        entry->user_type_id, std::vector<FieldInfo>{});
    FORY_TRY(type_def, meta.to_bytes());
    entry->type_def = std::move(type_def);
  }

  return entry;
}

template <typename T>
Result<std::unique_ptr<TypeInfo>, Error>
TypeResolver::build_ext_type_info(uint32_t type_id, uint32_t user_type_id,
                                  std::string ns, std::string type_name,
                                  bool register_by_name) {
  auto entry = std::make_unique<TypeInfo>();
  entry->type_id = type_id;
  entry->user_type_id = user_type_id;
  entry->identity_kind = register_by_name ? IdentityKind::BY_NAME
                                          : (user_type_id != kInvalidUserTypeId
                                                 ? IdentityKind::BY_ID
                                                 : IdentityKind::UNBOUND);
  entry->namespace_name = ns;
  entry->type_name = type_name;
  entry->register_by_name = register_by_name;
  entry->is_external = true;
  entry->local_slot_index = local_type_slot_index<T>();
  entry->harness = make_serializer_harness<T>();

  if (!entry->harness.valid()) {
    return Unexpected(
        Error::invalid("Harness for external type is incomplete"));
  }

  // Pre-encode namespace and type_name for efficient writing
  FORY_TRY(enc_ns, encode_meta_string(entry->namespace_name, true));
  entry->encoded_namespace = std::move(enc_ns);
  FORY_TRY(enc_tn, encode_meta_string(entry->type_name, false));
  entry->encoded_type_name = std::move(enc_tn);

  // Only NAMED_EXT carries identity-only TypeMeta when meta_share is enabled.
  if (register_by_name) {
    TypeMeta meta = TypeMeta::from_fields(
        type_id, IdentityKind::BY_NAME, entry->namespace_name, entry->type_name,
        entry->user_type_id, std::vector<FieldInfo>{});
    FORY_TRY(type_def, meta.to_bytes());
    entry->type_def = std::move(type_def);
  }

  return entry;
}

template <typename T>
Result<std::unique_ptr<TypeInfo>, Error>
TypeResolver::build_union_type_info(uint32_t type_id, uint32_t user_type_id,
                                    std::string ns, std::string type_name,
                                    bool register_by_name) {
  auto entry = std::make_unique<TypeInfo>();
  entry->type_id = type_id;
  entry->user_type_id = user_type_id;
  entry->identity_kind = register_by_name ? IdentityKind::BY_NAME
                                          : (user_type_id != kInvalidUserTypeId
                                                 ? IdentityKind::BY_ID
                                                 : IdentityKind::UNBOUND);
  entry->namespace_name = std::move(ns);
  if (!type_name.empty()) {
    entry->type_name = std::move(type_name);
  } else {
    entry->type_name = std::string(typeid(T).name());
  }
  entry->register_by_name = register_by_name;
  entry->local_slot_index = local_type_slot_index<T>();
  entry->harness = make_serializer_harness<T>();

  if (!entry->harness.valid()) {
    return Unexpected(Error::invalid("Harness for union type is incomplete"));
  }

  FORY_TRY(enc_ns, encode_meta_string(entry->namespace_name, true));
  entry->encoded_namespace = std::move(enc_ns);
  FORY_TRY(enc_tn, encode_meta_string(entry->type_name, false));
  entry->encoded_type_name = std::move(enc_tn);

  if (register_by_name) {
    TypeMeta meta = TypeMeta::from_fields(
        type_id, IdentityKind::BY_NAME, entry->namespace_name, entry->type_name,
        entry->user_type_id, std::vector<FieldInfo>{});
    FORY_TRY(type_def, meta.to_bytes());
    entry->type_def = std::move(type_def);
  }

  return entry;
}

template <typename T> Harness TypeResolver::make_struct_harness() {
  constexpr bool needs_abstract_harness =
      std::is_abstract_v<T> || !std::is_default_constructible_v<T>;
  return make_struct_harness_impl<T>(
      std::bool_constant<needs_abstract_harness>{});
}

template <typename T>
Harness TypeResolver::make_struct_harness_impl(std::true_type) {
  Harness harness(&TypeResolver::harness_write_adapter<T>,
                  &TypeResolver::harness_read_adapter_abstract<T>,
                  &TypeResolver::harness_write_data_adapter<T>,
                  &TypeResolver::harness_read_data_adapter_abstract<T>,
                  &TypeResolver::harness_destroy_adapter_noop,
                  &TypeResolver::harness_struct_sorted_fields<T>,
                  &TypeResolver::harness_read_compatible_adapter_abstract<T>);
  harness.any_write_fn = &detail::any_write_adapter<T>;
  harness.any_read_fn = &detail::any_read_adapter_abstract<T>;
  harness.find_read_as_fn = &TypeResolver::find_struct_read<T, T>;
  return harness;
}

template <typename T>
Harness TypeResolver::make_struct_harness_impl(std::false_type) {
  Harness harness(&TypeResolver::harness_write_adapter<T>,
                  &TypeResolver::harness_read_adapter<T>,
                  &TypeResolver::harness_write_data_adapter<T>,
                  &TypeResolver::harness_read_data_adapter<T>,
                  &TypeResolver::harness_destroy_adapter<T>,
                  &TypeResolver::harness_struct_sorted_fields<T>,
                  &TypeResolver::harness_read_compatible_adapter<T>);
  harness.any_write_fn = &detail::any_write_adapter<T>;
  harness.any_read_fn = &detail::any_read_adapter<T>;
  harness.find_read_as_fn = &TypeResolver::find_struct_read<T, T>;
  return harness;
}

template <typename T> Harness TypeResolver::make_serializer_harness() {
  Harness harness(&TypeResolver::harness_write_adapter<T>,
                  &TypeResolver::harness_read_adapter<T>,
                  &TypeResolver::harness_write_data_adapter<T>,
                  &TypeResolver::harness_read_data_adapter<T>,
                  &TypeResolver::harness_destroy_adapter<T>,
                  &TypeResolver::harness_empty_sorted_fields<T>);
  harness.any_write_fn = &detail::any_write_adapter<T>;
  harness.any_read_fn = &detail::any_read_adapter<T>;
  harness.read_data_always_advances = read_data_always_advances_v<T>;
  harness.find_read_as_fn = &TypeResolver::find_exact_read<T>;
  return harness;
}

template <typename T>
void TypeResolver::harness_write_adapter(const void *value, WriteContext &ctx,
                                         RefMode ref_mode, bool write_type_info,
                                         bool has_generics) {
  (void)has_generics;
  const T *ptr = static_cast<const T *>(value);
  Serializer<T>::write(*ptr, ctx, ref_mode, write_type_info);
}

template <typename T>
void *TypeResolver::harness_read_adapter(ReadContext &ctx, RefMode ref_mode,
                                         bool read_type_info) {
  if (FORY_PREDICT_FALSE(!ctx.reserve_graph_memory(sizeof(T)))) {
    return nullptr;
  }
  T value = Serializer<T>::read(ctx, ref_mode, read_type_info);
  if (FORY_PREDICT_FALSE(ctx.has_error())) {
    return nullptr;
  }
  return new T(std::move(value));
}

template <typename T>
void *TypeResolver::harness_read_adapter_abstract(ReadContext &ctx, RefMode,
                                                  bool) {
  ctx.set_error(Error::type_error("Cannot deserialize abstract type"));
  return nullptr;
}

template <typename T>
void TypeResolver::harness_write_data_adapter(const void *value,
                                              WriteContext &ctx,
                                              bool has_generics) {
  const T *ptr = static_cast<const T *>(value);
  Serializer<T>::write_data_generic(*ptr, ctx, has_generics);
}

template <typename T>
void *TypeResolver::harness_read_data_adapter(ReadContext &ctx) {
  if (FORY_PREDICT_FALSE(!ctx.reserve_graph_memory(sizeof(T)))) {
    return nullptr;
  }
  T value = Serializer<T>::read_data(ctx);
  if (FORY_PREDICT_FALSE(ctx.has_error())) {
    return nullptr;
  }
  return new T(std::move(value));
}

template <typename T>
void *TypeResolver::harness_read_data_adapter_abstract(ReadContext &ctx) {
  ctx.set_error(Error::type_error("Cannot deserialize abstract type"));
  return nullptr;
}

template <typename T> void TypeResolver::harness_destroy_adapter(void *ptr) {
  delete static_cast<T *>(ptr);
}

inline void TypeResolver::harness_destroy_adapter_noop(void *ptr) { (void)ptr; }

template <typename T>
void *TypeResolver::harness_read_compatible_adapter(ReadContext &ctx,
                                                    const TypeInfo *ti) {
  if (FORY_PREDICT_FALSE(!ctx.reserve_graph_memory(sizeof(T)))) {
    return nullptr;
  }
  T value = Serializer<T>::read_compatible(ctx, ti);
  if (FORY_PREDICT_FALSE(ctx.has_error())) {
    return nullptr;
  }
  return new T(std::move(value));
}

template <typename T>
void *TypeResolver::harness_read_compatible_adapter_abstract(ReadContext &ctx,
                                                             const TypeInfo *) {
  ctx.set_error(Error::type_error("Cannot deserialize abstract type"));
  return nullptr;
}

template <typename T>
Result<std::vector<FieldInfo>, Error>
TypeResolver::harness_struct_sorted_fields(TypeResolver &resolver) {
  static_assert(is_fory_serializable_v<T>,
                "harness_struct_sorted_fields requires FORY_STRUCT types");
  using MetaDesc = decltype(fory_field_info(std::declval<T>()));
  constexpr size_t field_count = MetaDesc::Size;
  FORY_TRY(fields, detail::build_field_infos_with_resolver<T>(
                       resolver, std::make_index_sequence<field_count>{}));
  auto sorted = TypeMeta::sort_field_infos(std::move(fields));
  return sorted;
}

template <typename T>
Result<std::vector<FieldInfo>, Error>
TypeResolver::harness_empty_sorted_fields(TypeResolver &) {
  return std::vector<FieldInfo>{};
}

inline std::string TypeResolver::make_name_key(const std::string &ns,
                                               const std::string &name) {
  std::string key;
  key.reserve(ns.size() + 1 + name.size());
  key.append(ns);
  key.push_back('\0');
  key.append(name);
  return key;
}

inline uint64_t TypeResolver::make_user_type_key(uint32_t type_id,
                                                 uint32_t user_type_id) {
  // Scope numeric user_type_id by logical user-type family so COMPATIBLE_STRUCT
  // and TYPED_STRUCT share one lookup namespace without colliding with
  // ENUM/EXT/UNION.
  uint32_t family = type_id;
  const TypeId tid = static_cast<TypeId>(type_id);
  if (is_struct_type(tid)) {
    family = static_cast<uint32_t>(TypeId::STRUCT);
  } else if (is_enum_type(tid)) {
    family = static_cast<uint32_t>(TypeId::ENUM);
  } else if (is_ext_type(tid)) {
    family = static_cast<uint32_t>(TypeId::EXT);
  } else if (is_union_type(tid)) {
    family = static_cast<uint32_t>(TypeId::UNION);
  }
  return (static_cast<uint64_t>(family) << 32) |
         static_cast<uint64_t>(user_type_id);
}

inline Result<TypeInfo *, Error>
TypeResolver::register_type_internal(uint64_t ctid,
                                     std::unique_ptr<TypeInfo> info) {
  if (!info || !info->harness.valid()) {
    return Unexpected(
        Error::invalid("TypeInfo or harness is invalid during registration"));
  }

  // Validate all uniqueness constraints before mutating resolver state so
  // failed registration leaves no partial entries behind.
  TypeInfo *raw_ptr = info.get();
  const bool is_internal = ::fory::is_internal_type(raw_ptr->type_id);
  const bool has_user_type_key =
      !raw_ptr->register_by_name && raw_ptr->user_type_id != kInvalidUserTypeId;
  uint64_t user_type_key = 0;
  std::string name_key;

  if (is_internal) {
    TypeInfo *existing =
        type_info_by_id_.get_or_default(raw_ptr->type_id, nullptr);
    if (existing != nullptr) {
      return Unexpected(Error::invalid("Type id already registered: " +
                                       std::to_string(raw_ptr->type_id)));
    }
  } else if (has_user_type_key) {
    user_type_key = make_user_type_key(raw_ptr->type_id, raw_ptr->user_type_id);
    TypeInfo *existing =
        user_type_info_by_id_.get_or_default(user_type_key, nullptr);
    if (existing != nullptr) {
      return Unexpected(Error::invalid(
          "Type id already registered: " + std::to_string(raw_ptr->type_id) +
          "/" + std::to_string(raw_ptr->user_type_id)));
    }
  }

  if (raw_ptr->register_by_name) {
    name_key = make_name_key(raw_ptr->namespace_name, raw_ptr->type_name);
    auto *entry = type_info_by_name_.find(name_key);
    if (entry != nullptr) {
      return Unexpected(Error::invalid(
          "Type already registered for namespace '" + raw_ptr->namespace_name +
          "' and name '" + raw_ptr->type_name + "'"));
    }
  }

  // Commit all state after validation passes.
  type_infos_.push_back(std::move(info));
  TypeInfo *stored_ptr = type_infos_.back().get();
  type_info_by_ctid_.put(ctid, stored_ptr);

  if (is_internal) {
    type_info_by_id_.put(stored_ptr->type_id, stored_ptr);
  } else if (has_user_type_key) {
    user_type_info_by_id_.put(user_type_key, stored_ptr);
  }

  if (stored_ptr->register_by_name) {
    type_info_by_name_[name_key] = stored_ptr;
  }

  return stored_ptr;
}

inline void
TypeResolver::register_type_internal_runtime(const std::type_index &type_index,
                                             TypeInfo *info) {
  // For runtime polymorphic lookups (smart pointers)
  type_info_by_runtime_type_[type_index] = info;
}

inline Result<const TypeInfo *, Error>
TypeResolver::get_type_info_by_id(uint32_t type_id) const {
  TypeInfo *info = type_info_by_id_.get_or_default(type_id, nullptr);
  if (info != nullptr) {
    return info;
  }
  return Unexpected(Error::type_error("TypeInfo not found for type_id: " +
                                      std::to_string(type_id)));
}

inline Result<const TypeInfo *, Error>
TypeResolver::get_user_type_info_by_id(uint32_t type_id,
                                       uint32_t user_type_id) const {
  uint64_t key = make_user_type_key(type_id, user_type_id);
  TypeInfo *info = user_type_info_by_id_.get_or_default(key, nullptr);
  if (info != nullptr) {
    return info;
  }
  return Unexpected(Error::type_error(
      "TypeInfo not found for type_id: " + std::to_string(type_id) +
      ", user_type_id: " + std::to_string(user_type_id)));
}

inline Result<const TypeInfo *, Error>
TypeResolver::get_type_info_by_name(const std::string &ns,
                                    const std::string &type_name) const {
  auto key = make_name_key(ns, type_name);
  auto *entry = type_info_by_name_.find(key);
  if (entry != nullptr) {
    return entry->second;
  }
  return Unexpected(Error::type_error("TypeInfo not found for type: " + ns +
                                      "." + type_name));
}

// ============================================================================
// WriteContext template implementations (defined here because they need
// TypeResolver to be complete)
// ============================================================================

template <typename E> Result<void, Error> WriteContext::write_enum_type_info() {
  FORY_TRY(type_info, type_resolver_->get_or_init_local_type_info<E>());
  return write_enum_type_info(type_info);
}

template <typename T> Result<void, Error> WriteContext::write_ext_type_info() {
  FORY_TRY(type_info, type_resolver_->get_or_init_local_type_info<T>());
  return write_any_type_info(type_info);
}

template <typename T>
Result<void, Error> WriteContext::write_union_type_info() {
  FORY_TRY(type_info, type_resolver_->get_or_init_local_type_info<T>());
  return write_any_type_info(type_info);
}

// ============================================================================
// ReadContext template implementations
// ============================================================================

template <typename T>
FORY_ALWAYS_INLINE const TypeInfo *
ReadContext::read_compatible_struct_meta_for(Error &error) {
  auto slot_res = type_resolver_->get_or_init_local_slot<T>();
  if (FORY_PREDICT_FALSE(!slot_res.ok())) {
    error = std::move(slot_res).error();
    return nullptr;
  }
  return read_compatible_struct_meta_slot(*slot_res.value(), error);
}

template <typename T>
FORY_ALWAYS_INLINE const TypeInfo *
ReadContext::adapt_struct_meta_for(const TypeInfo *wire_type_info,
                                   Error &error) {
  auto slot_res = type_resolver_->get_or_init_local_slot<T>();
  if (FORY_PREDICT_FALSE(!slot_res.ok())) {
    error = std::move(slot_res).error();
    return nullptr;
  }
  return adapt_struct_meta_slot(*slot_res.value(), wire_type_info,
                                is_wire_type_info_cached(wire_type_info),
                                error);
}

template <typename T>
FORY_ALWAYS_INLINE void
ReadContext::read_non_compatible_struct_type_info_for(Error &error) {
  auto slot_res = type_resolver_->get_or_init_local_slot<T>();
  if (FORY_PREDICT_FALSE(!slot_res.ok())) {
    error = std::move(slot_res).error();
    return;
  }
  read_non_compatible_struct_type_info_slot(*slot_res.value(), error);
}

template <typename E>
FORY_ALWAYS_INLINE void ReadContext::read_enum_type_info_for(Error &error) {
  auto slot_res = type_resolver_->get_or_init_local_slot<E>();
  if (FORY_PREDICT_FALSE(!slot_res.ok())) {
    error = std::move(slot_res).error();
    return;
  }
  read_user_type_info_slot(*slot_res.value(), TypeId::ENUM, TypeId::TYPED_ENUM,
                           TypeId::NAMED_ENUM, error);
}

template <typename T>
FORY_ALWAYS_INLINE void ReadContext::read_ext_type_info_for(Error &error) {
  auto slot_res = type_resolver_->get_or_init_local_slot<T>();
  if (FORY_PREDICT_FALSE(!slot_res.ok())) {
    error = std::move(slot_res).error();
    return;
  }
  read_user_type_info_slot(*slot_res.value(), TypeId::EXT, TypeId::TYPED_EXT,
                           TypeId::NAMED_EXT, error);
}

template <typename T>
FORY_ALWAYS_INLINE void ReadContext::read_union_type_info_for(Error &error) {
  auto slot_res = type_resolver_->get_or_init_local_slot<T>();
  if (FORY_PREDICT_FALSE(!slot_res.ok())) {
    error = std::move(slot_res).error();
    return;
  }
  read_user_type_info_slot(*slot_res.value(), TypeId::UNION,
                           TypeId::TYPED_UNION, TypeId::NAMED_UNION, error);
}

} // namespace serialization
} // namespace fory
