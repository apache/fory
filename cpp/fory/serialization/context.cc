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

#include "fory/serialization/context.h"
#include "fory/meta/meta_string.h"
#include "fory/serialization/type_resolver.h"
#include "fory/thirdparty/MurmurHash3.h"
#include "fory/type/type.h"
#include <algorithm>
#include <cstring>

namespace fory {
namespace serialization {

using namespace meta;

// ============================================================================
// Meta String Encoding Constants (shared between encoder and writer)
// ============================================================================

static constexpr uint32_t k_small_string_threshold = 16;

// Package/namespace encoder: dots and underscores as special chars
static const MetaStringEncoder k_namespace_encoder('.', '_');

// Type name encoder: dollar sign and underscores as special chars
static const MetaStringEncoder k_type_name_encoder('$', '_');

// Allowed encodings for package/namespace (same as Java's pkg_encodings)
static const std::vector<MetaEncoding> k_pkg_encodings = {
    MetaEncoding::UTF8, MetaEncoding::ALL_TO_LOWER_SPECIAL,
    MetaEncoding::LOWER_UPPER_DIGIT_SPECIAL};

// Allowed encodings for type name (same as Java's type_name_encodings)
static const std::vector<MetaEncoding> k_type_name_encodings = {
    MetaEncoding::UTF8, MetaEncoding::ALL_TO_LOWER_SPECIAL,
    MetaEncoding::LOWER_UPPER_DIGIT_SPECIAL,
    MetaEncoding::FIRST_TO_LOWER_SPECIAL};

static constexpr uint32_t k_type_meta_hash_shift = 12;

FORY_ALWAYS_INLINE int64_t type_meta_header_hash(int64_t header) {
  return static_cast<int64_t>(static_cast<uint64_t>(header) >>
                              k_type_meta_hash_shift);
}

// Note: encode_meta_string is now implemented in type_resolver.cc

// ============================================================================
// WriteContext Implementation
// ============================================================================

WriteContext::WriteContext(const Config &config,
                           std::unique_ptr<TypeResolver> type_resolver)
    : buffer_(), config_(&config), type_resolver_(std::move(type_resolver)),
      current_dyn_depth_(0), write_type_info_index_map_(8) {}

WriteContext::~WriteContext() = default;

Result<void, Error>
WriteContext::write_type_meta(const std::type_index &type_id) {
  // Resolve type_index to TypeInfo* and delegate to the TypeInfo* version
  // This ensures consistent indexing when the same type is written via
  // either type_index or TypeInfo* path
  FORY_TRY(type_info, type_resolver_->get_type_info(type_id));
  write_type_meta(type_info);
  return Result<void, Error>();
}

void WriteContext::write_type_meta(const TypeInfo *type_info) {
  if (first_type_info_ == nullptr) {
    first_type_info_ = type_info;
    buffer_.write_uint8(0); // (index << 1), index=0
    buffer_.write_bytes(type_info->type_def.data(), type_info->type_def.size());
    return;
  }
  if (type_info == first_type_info_) {
    buffer_.write_uint8(1); // (index << 1) | 1, index=0
    return;
  }

  const uint64_t key =
      static_cast<uint64_t>(reinterpret_cast<uintptr_t>(type_info));
  if (auto *entry = write_type_info_index_map_.find(key)) {
    // Reference to previously written type: (index << 1) | 1, LSB=1
    uint32_t marker = static_cast<uint32_t>((entry->value << 1) | 1);
    if (marker < 0x80) {
      buffer_.write_uint8(static_cast<uint8_t>(marker));
    } else {
      buffer_.write_var_uint32(marker);
    }
    return;
  }

  // New type: index << 1, LSB=0, followed by TypeDef bytes inline
  uint32_t index = static_cast<uint32_t>(write_type_info_index_map_.size() + 1);
  uint32_t marker = static_cast<uint32_t>(index << 1);
  if (marker < 0x80) {
    buffer_.write_uint8(static_cast<uint8_t>(marker));
  } else {
    buffer_.write_var_uint32(marker);
  }
  write_type_info_index_map_.put(key, index);

  // write TypeDef bytes inline
  buffer_.write_bytes(type_info->type_def.data(), type_info->type_def.size());
}

/// write pre-encoded meta string to buffer (avoids re-encoding on each write)
static void write_encoded_meta_string(Buffer &buffer,
                                      const CachedMetaString &encoded) {
  const uint32_t encoded_len = static_cast<uint32_t>(encoded.bytes.size());
  uint32_t header = encoded_len << 1; // last bit 0 => new string
  buffer.write_var_uint32(header);

  if (encoded_len > k_small_string_threshold) {
    // For large strings, write pre-computed hash
    buffer.write_int64(encoded.hash);
  } else if (encoded_len > 0) {
    // For small strings, write encoding byte
    buffer.write_int8(static_cast<int8_t>(encoded.encoding));
  }

  if (encoded_len > 0) {
    buffer.write_bytes(encoded.bytes.data(), encoded_len);
  }
}

Result<void, Error>
WriteContext::write_enum_type_info(const std::type_index &type) {
  FORY_TRY(type_info, type_resolver_->get_type_info(type));
  return write_enum_type_info(type_info);
}

Result<void, Error>
WriteContext::write_enum_type_info(const TypeInfo *type_info) {
  if (!type_info) {
    return Unexpected(Error::type_error("Enum type not registered"));
  }

  uint32_t type_id = type_info->type_id;

  buffer_.write_uint8(static_cast<uint8_t>(type_id));
  if (type_id == static_cast<uint32_t>(TypeId::TYPED_ENUM)) {
    if (type_info->user_type_id == kInvalidUserTypeId) {
      return Unexpected(Error::type_error("User type id is required for enum"));
    }
    buffer_.write_var_uint32(type_info->user_type_id);
  } else if (type_id == static_cast<uint32_t>(TypeId::NAMED_ENUM)) {
    if (config_->compatible) {
      // write identity-only type meta inline using streaming protocol
      write_type_meta(type_info);
    } else {
      // write pre-encoded namespace and type_name
      if (type_info->encoded_namespace && type_info->encoded_type_name) {
        write_encoded_meta_string(buffer_, *type_info->encoded_namespace);
        write_encoded_meta_string(buffer_, *type_info->encoded_type_name);
      } else {
        return Unexpected(
            Error::invalid("Encoded meta strings not initialized for enum"));
      }
    }
  }
  // For UNBOUND TypeId::ENUM, 1-byte type_id only.

  return Result<void, Error>();
}

Result<const TypeInfo *, Error>
WriteContext::write_any_type_info(uint32_t fory_type_id,
                                  const std::type_index &concrete_type_id) {
  // Check if it's an internal type
  if (is_internal_type(fory_type_id)) {
    // write type_id
    buffer_.write_uint8(static_cast<uint8_t>(fory_type_id));
    FORY_TRY(type_info, type_resolver_->get_type_info_by_id(fory_type_id));
    return type_info;
  }

  // get type info for the concrete type
  FORY_TRY(type_info, type_resolver_->get_type_info(concrete_type_id));
  FORY_RETURN_NOT_OK(write_any_type_info(type_info));
  return type_info;
}

Result<void, Error>
WriteContext::write_any_type_info(const TypeInfo *type_info) {
  if (FORY_PREDICT_FALSE(type_info == nullptr)) {
    return Unexpected(Error::invalid("TypeInfo is null"));
  }
  uint32_t type_id = type_info->type_id;
  buffer_.write_uint8(static_cast<uint8_t>(type_id));

  switch (static_cast<TypeId>(type_id)) {
  case TypeId::TYPED_ENUM:
  case TypeId::TYPED_STRUCT:
  case TypeId::TYPED_EXT:
  case TypeId::TYPED_UNION:
    buffer_.write_var_uint32(type_info->user_type_id);
    break;
  case TypeId::COMPATIBLE_STRUCT:
    // write type meta inline using streaming protocol
    write_type_meta(type_info);
    break;
  case TypeId::NAMED_ENUM:
  case TypeId::NAMED_EXT:
  case TypeId::NAMED_STRUCT:
  case TypeId::NAMED_UNION:
    if (config_->compatible) {
      // write identity-only type meta inline using streaming protocol
      write_type_meta(type_info);
    } else {
      // write pre-encoded namespace and type_name
      if (type_info->encoded_namespace && type_info->encoded_type_name) {
        write_encoded_meta_string(buffer_, *type_info->encoded_namespace);
        write_encoded_meta_string(buffer_, *type_info->encoded_type_name);
      } else {
        return Unexpected(
            Error::invalid("Encoded meta strings not initialized for type"));
      }
    }
    break;
  default:
    // Internal types and UNBOUND ENUM/STRUCT/EXT/UNION carry 1-byte type_id.
    break;
  }

  return Result<void, Error>();
}

Result<void, Error>
WriteContext::write_struct_type_info(const std::type_index &type_id) {
  // get type info with single lookup
  FORY_TRY(type_info, type_resolver_->get_type_info(type_id));
  return write_struct_type_info(type_info);
}

Result<void, Error>
WriteContext::write_struct_type_info(const TypeInfo *type_info) {
  uint32_t fory_type_id = type_info->type_id;

  // write type_id
  buffer_.write_uint8(static_cast<uint8_t>(fory_type_id));
  switch (static_cast<TypeId>(fory_type_id)) {
  case TypeId::TYPED_ENUM:
  case TypeId::TYPED_STRUCT:
  case TypeId::TYPED_EXT:
  case TypeId::TYPED_UNION:
    buffer_.write_var_uint32(type_info->user_type_id);
    break;
  case TypeId::COMPATIBLE_STRUCT:
    // write type meta inline using streaming protocol
    write_type_meta(type_info);
    break;
  case TypeId::NAMED_STRUCT:
    if (config_->compatible) {
      // write identity-only type meta inline using streaming protocol
      write_type_meta(type_info);
    } else {
      // write pre-encoded namespace and type_name
      if (type_info->encoded_namespace && type_info->encoded_type_name) {
        write_encoded_meta_string(buffer_, *type_info->encoded_namespace);
        write_encoded_meta_string(buffer_, *type_info->encoded_type_name);
      } else {
        return Unexpected(
            Error::invalid("Encoded meta strings not initialized for struct"));
      }
    }
    break;
  default:
    // UNBOUND TypeId::STRUCT carries 1-byte type_id only.
    break;
  }

  return Result<void, Error>();
}

void WriteContext::reset() {
  // Clear error state first
  error_ = Error();
  if (config_->track_ref) {
    ref_writer_.reset();
  }
  // Clear meta map for streaming TypeMeta.
  if (!write_type_info_index_map_.empty()) {
    write_type_info_index_map_.clear();
  }
  first_type_info_ = nullptr;
  current_dyn_depth_ = 0;
  buffer_.clear_output_stream();
  output_stream_ = nullptr;
  // reset buffer indices for reuse - no memory operations needed
  buffer_.writer_index(0);
  buffer_.reader_index(0);
}

uint32_t WriteContext::get_type_id_for_cache(const std::type_index &type_idx) {
  auto result = type_resolver_->get_type_info(type_idx);
  if (!result.ok()) {
    return 0;
  }
  return result.value()->type_id;
}

// ============================================================================
// ReadContext Implementation
// ============================================================================

ReadContext::ReadContext(const Config &config,
                         std::unique_ptr<TypeResolver> type_resolver)
    : buffer_(nullptr), config_(&config),
      type_resolver_(std::move(type_resolver)), current_dyn_depth_(0) {
  FORY_CHECK(config.max_graph_memory_bytes > 0)
      << "max_graph_memory_bytes must be positive";
  FORY_CHECK(config.max_unbacked_container_items >= 0)
      << "max_unbacked_container_items must be non-negative";
}

ReadContext::~ReadContext() = default;

// Static decoders for NAMED_ENUM namespace/type_name - shared across calls
static const MetaStringDecoder k_namespace_decoder('.', '_');
static const MetaStringDecoder k_type_name_decoder('$', '_');

Result<const TypeInfo *, Error>
ReadContext::read_enum_type_info(const std::type_index &type,
                                 uint32_t base_type_id) {
  FORY_TRY(expected_type_info, type_resolver_->get_type_info(type));
  return read_enum_type_info_owner(expected_type_info, base_type_id);
}

Result<const TypeInfo *, Error>
ReadContext::read_enum_type_info(uint32_t base_type_id) {
  return read_enum_type_info_owner(nullptr, base_type_id);
}

Result<const TypeInfo *, Error>
ReadContext::read_enum_type_info_owner(const TypeInfo *expected_type_info,
                                       uint32_t base_type_id) {
  FORY_TRY(type_info, read_any_type_info_owner(expected_type_info));
  const bool matches_enum =
      base_type_id == static_cast<uint32_t>(TypeId::ENUM) &&
      is_enum_type(static_cast<TypeId>(type_info->type_id));
  if (FORY_PREDICT_FALSE(!matches_enum &&
                         !type_id_matches(type_info->type_id, base_type_id))) {
    return Unexpected(Error::type_mismatch(type_info->type_id, base_type_id));
  }
  return type_info;
}

static constexpr uint64_t k_min_remote_type_meta_limit = 8192;
static constexpr uint64_t k_max_remote_type_meta_keys = 8192;

bool ReadContext::can_cache_type_meta(const TypeMeta &type_meta,
                                      std::string &key) {
  if (type_meta.identity_kind == IdentityKind::BY_NAME) {
    key.reserve(type_meta.namespace_str.size() + type_meta.type_name.size() +
                2);
    key.push_back('n');
    key.append(type_meta.namespace_str);
    key.push_back('\0');
    key.append(type_meta.type_name);
  } else if (type_meta.identity_kind == IdentityKind::BY_ID) {
    key = "i" + std::to_string(type_meta.user_type_id);
  } else {
    key = "u";
  }

  auto *entry = remote_schema_versions_by_type_.find(key);
  if (FORY_PREDICT_FALSE(
          entry == nullptr &&
          static_cast<uint64_t>(remote_schema_versions_by_type_.size()) >=
              k_max_remote_type_meta_keys)) {
    return false;
  }

  const uint32_t versions_for_type = entry == nullptr ? 0 : entry->second;
  if (FORY_PREDICT_FALSE(versions_for_type >=
                         config_->max_schema_versions_per_type)) {
    return false;
  }

  const uint64_t accepted_type_count =
      static_cast<uint64_t>(remote_schema_versions_by_type_.size()) +
      (entry == nullptr ? 1 : 0);
  const uint64_t max_average = config_->max_average_schema_versions_per_type;
  if (FORY_PREDICT_FALSE(
          total_accepted_schema_versions_ >= k_min_remote_type_meta_limit &&
          total_accepted_schema_versions_ / accepted_type_count >=
              max_average)) {
    return false;
  }

  return true;
}

void ReadContext::record_remote_type_meta(const std::string &type_key) {
  auto *entry = remote_schema_versions_by_type_.find(type_key);
  if (entry == nullptr) {
    remote_schema_versions_by_type_[type_key] = 1;
  } else {
    ++entry->second;
  }
  ++total_accepted_schema_versions_;
}

namespace {

FORY_ALWAYS_INLINE bool has_local_meta_hash(const TypeInfo *type_info,
                                            int64_t meta_hash) {
  if (type_info == nullptr) {
    return false;
  }
  if (type_info->type_meta != nullptr && !type_info->type_def.empty()) {
    return type_info->type_meta->hash == meta_hash;
  }
  if (type_info->type_def.size() < sizeof(int64_t)) {
    return false;
  }
  int64_t local_header = 0;
  std::memcpy(&local_header, type_info->type_def.data(), sizeof(local_header));
  return type_meta_header_hash(local_header) == meta_hash;
}

FORY_NOINLINE Result<const TypeInfo *, Error> unexpected_type_meta_owner() {
  return Unexpected(Error::type_error(
      "Remote type metadata does not match the declared C++ type"));
}

FORY_ALWAYS_INLINE Result<const TypeInfo *, Error>
require_expected_type(const TypeInfo *type_info,
                      const TypeInfo *expected_type_info) {
  if (FORY_PREDICT_FALSE(expected_type_info != nullptr &&
                         type_info != expected_type_info)) {
    return unexpected_type_meta_owner();
  }
  return type_info;
}

} // namespace

Result<const TypeInfo *, Error> ReadContext::read_type_meta() {
  return read_type_meta_owner(nullptr);
}

bool ReadContext::matches_expected_type(const TypeInfo *concrete_owner,
                                        const TypeInfo *expected_type_info) {
  return expected_type_info == nullptr || concrete_owner == expected_type_info;
}

Result<const ReadContext::CachedTypeInfo *, Error>
ReadContext::resolve_wire_type_meta(int64_t meta_header, int64_t meta_hash,
                                    const TypeInfo *expected_owner,
                                    bool allow_structural_adaptation,
                                    const TypeInfo **exact_local_out) {
  auto check_owner = [&](const TypeInfo *concrete_owner) -> bool {
    if (allow_structural_adaptation) {
      return concrete_owner == nullptr || concrete_owner == expected_owner;
    }
    return matches_expected_type(concrete_owner, expected_owner);
  };

  if (cached_meta_type_info_ != nullptr &&
      cached_meta_type_info_->type_info.type_meta->hash == meta_hash) {
    const CachedTypeInfo *cached = cached_meta_type_info_;
    if (FORY_PREDICT_FALSE(!check_owner(cached->concrete_owner))) {
      return Unexpected(Error::type_error(
          "Remote type metadata does not match the declared C++ type"));
    }
    FORY_RETURN_NOT_OK(
        TypeMeta::skip_bytes_for_validated_header(*buffer_, meta_header));
    return cached;
  }

  auto *cache_entry = parsed_type_infos_.find(meta_hash);
  if (cache_entry != nullptr) {
    const CachedTypeInfo *cached = cache_entry->second;
    if (FORY_PREDICT_FALSE(!check_owner(cached->concrete_owner))) {
      return Unexpected(Error::type_error(
          "Remote type metadata does not match the declared C++ type"));
    }
    FORY_RETURN_NOT_OK(
        TypeMeta::skip_bytes_for_validated_header(*buffer_, meta_header));
    cached_meta_type_info_ = cached;
    return cached;
  }

  // Not in cache - parse and validate the TypeMeta body and 52-bit hash.
  FORY_TRY(parsed_meta, TypeMeta::from_bytes_with_header(
                            *buffer_, meta_header, config_->max_type_fields,
                            config_->max_type_meta_bytes));

  // Resolve registered local owner when wire carries BY_ID or BY_NAME.
  const TypeInfo *local_type_info = nullptr;
  if (parsed_meta->identity_kind == IdentityKind::BY_NAME) {
    auto result = type_resolver_->get_type_info_by_name(
        parsed_meta->namespace_str, parsed_meta->type_name);
    if (result.ok()) {
      local_type_info = result.value();
    }
  } else if (parsed_meta->identity_kind == IdentityKind::BY_ID) {
    if (parsed_meta->user_type_id != kInvalidUserTypeId) {
      auto result = type_resolver_->get_user_type_info_by_id(
          parsed_meta->type_id, parsed_meta->user_type_id);
      if (result.ok()) {
        local_type_info = result.value();
      }
    }
  }

  if (local_type_info != nullptr) {
    const TypeId wire_tid = static_cast<TypeId>(parsed_meta->type_id);
    const TypeId local_tid = static_cast<TypeId>(local_type_info->type_id);
    const bool category_matches =
        (is_struct_type(wire_tid) && is_struct_type(local_tid)) ||
        (is_enum_type(wire_tid) && is_enum_type(local_tid)) ||
        (is_ext_type(wire_tid) && is_ext_type(local_tid)) ||
        (is_union_type(wire_tid) && is_union_type(local_tid));
    if (FORY_PREDICT_FALSE(!category_matches)) {
      return Unexpected(
          Error::type_mismatch(parsed_meta->type_id, local_type_info->type_id));
    }
  }

  if (FORY_PREDICT_FALSE(!check_owner(local_type_info))) {
    return Unexpected(Error::type_error(
        "Remote type metadata does not match the declared C++ type"));
  }

  if (local_type_info != nullptr &&
      has_local_meta_hash(local_type_info, meta_hash)) {
    // Signal exact local hit via nullptr cached pointer (caller pushes
    // local_type_info directly without recording in remote cache).
    if (exact_local_out != nullptr) {
      *exact_local_out = local_type_info;
    }
    return static_cast<const CachedTypeInfo *>(nullptr);
  }

  std::string remote_schema_key;
  const bool cache_meta = can_cache_type_meta(*parsed_meta, remote_schema_key);

  auto cached = std::make_unique<CachedTypeInfo>();
  TypeInfo *type_info = &cached->type_info;
  cached->concrete_owner = local_type_info;
  cached->wire_is_cached = cache_meta;
  if (local_type_info != nullptr) {
    if (local_type_info->type_meta &&
        parsed_meta->type_id ==
            static_cast<uint32_t>(TypeId::COMPATIBLE_STRUCT)) {
      FORY_RETURN_NOT_OK(TypeMeta::assign_local_dispatch_ids(
          local_type_info->type_meta.get(), parsed_meta->field_infos));
      type_info->exact_local_schema = TypeMeta::is_isomorphic_to_local(
          *local_type_info->type_meta, parsed_meta->field_infos);
    }
    type_info->type_id = local_type_info->type_id;
    type_info->user_type_id = local_type_info->user_type_id;
    type_info->identity_kind = parsed_meta->identity_kind;
    type_info->local_slot_index = local_type_info->local_slot_index;
    type_info->type_meta = std::move(parsed_meta);
    type_info->type_def = local_type_info->type_def;
    type_info->harness = local_type_info->harness;
    type_info->name_to_index = local_type_info->name_to_index;
    type_info->namespace_name = local_type_info->namespace_name;
    type_info->type_name = local_type_info->type_name;
    type_info->register_by_name = local_type_info->register_by_name;
  } else {
    // UNBOUND or unregistered remote identity: keep target-independent stub
    // with empty Harness so dynamic std::any/polymorphic readers reject it and
    // sibling structs adapt independently via L2.
    type_info->type_id = parsed_meta->type_id;
    type_info->user_type_id = parsed_meta->user_type_id;
    type_info->identity_kind = parsed_meta->identity_kind;
    type_info->namespace_name = parsed_meta->namespace_str;
    type_info->type_name = parsed_meta->type_name;
    type_info->register_by_name = parsed_meta->register_by_name;
    type_info->type_meta = std::move(parsed_meta);
  }

  const CachedTypeInfo *cached_ptr = cached.get();
  if (cache_meta) {
    cached_type_infos_.push_back(std::move(cached));
    parsed_type_infos_[meta_hash] = cached_ptr;
    cached_meta_type_info_ = cached_ptr;
    record_remote_type_meta(remote_schema_key);
  } else {
    uncached_type_infos_.push_back(std::move(cached));
    meta_cleanup_needed_ = true;
  }
  return cached_ptr;
}

Result<const TypeInfo *, Error>
ReadContext::read_type_meta_owner(const TypeInfo *expected_type_info) {
  Error error;
  // Read the index marker
  uint32_t index_marker = buffer_->read_var_uint32(error);
  if (FORY_PREDICT_FALSE(!error.ok())) {
    return Unexpected(std::move(error));
  }

  bool is_ref = (index_marker & 1) == 1;
  size_t index = index_marker >> 1;

  if (is_ref) {
    // Reference to previously read type
    if (FORY_PREDICT_FALSE(index >= reading_type_infos_.size())) {
      return Unexpected(Error::invalid(
          "Meta index out of bounds: " + std::to_string(index) +
          ", size: " + std::to_string(reading_type_infos_.size())));
    }
    const ReadTypeInfo &entry = reading_type_infos_[index];
    if (FORY_PREDICT_FALSE(
            !matches_expected_type(entry.concrete_owner, expected_type_info))) {
      return unexpected_type_meta_owner();
    }
    return entry.type_info;
  }

  // New type - read TypeMeta inline
  int64_t meta_header = buffer_->read_int64(error);
  if (FORY_PREDICT_FALSE(!error.ok())) {
    return Unexpected(std::move(error));
  }
  const int64_t meta_hash = type_meta_header_hash(meta_header);

  // L0: The top 52 header bits are the protocol TypeMeta identity.
  if (has_local_meta_hash(expected_type_info, meta_hash)) {
    FORY_RETURN_NOT_OK(
        TypeMeta::skip_bytes_for_validated_header(*buffer_, meta_header));
    reading_type_infos_.push_back(
        ReadTypeInfo{expected_type_info, expected_type_info, true});
    return expected_type_info;
  }

  const TypeInfo *exact_local = nullptr;
  FORY_TRY(cached,
           resolve_wire_type_meta(meta_header, meta_hash, expected_type_info,
                                  false, &exact_local));
  if (cached == nullptr) {
    const TypeInfo *local_owner =
        expected_type_info != nullptr ? expected_type_info : exact_local;
    reading_type_infos_.push_back(ReadTypeInfo{local_owner, local_owner, true});
    return local_owner;
  }
  const TypeInfo *raw_ptr = &cached->type_info;
  reading_type_infos_.push_back(
      ReadTypeInfo{raw_ptr, cached->concrete_owner, cached->wire_is_cached});
  return raw_ptr;
}

bool ReadContext::is_wire_type_info_cached(
    const TypeInfo *wire_type_info) const {
  if (FORY_PREDICT_TRUE(uncached_type_infos_.empty())) {
    return true;
  }
  for (const auto &entry : uncached_type_infos_) {
    if (&entry->type_info == wire_type_info) {
      return false;
    }
  }
  return true;
}

const TypeInfo *
ReadContext::adapt_struct_meta_slot(LocalTypeSlot &slot,
                                    const TypeInfo *wire_type_info,
                                    bool wire_is_cached, Error &error) {
  if (FORY_PREDICT_FALSE(wire_type_info == nullptr)) {
    error = Error::type_error("Remote type metadata not available");
    return nullptr;
  }
  if (wire_type_info == slot.type_info ||
      wire_type_info == slot.wire_type_info) {
    return nullptr;
  }
  if (slot.is_registered &&
      wire_type_info->local_slot_index == slot.type_info->local_slot_index) {
    return wire_type_info->exact_local_schema ? nullptr : wire_type_info;
  }
  if (FORY_PREDICT_FALSE(!wire_type_info->type_meta)) {
    error = Error::type_error("Remote type metadata not available");
    return nullptr;
  }
  const int64_t meta_hash = wire_type_info->type_meta->hash;
  for (const auto &pair : slot.adapted) {
    if (pair.first == meta_hash) {
      return pair.second->exact_local_schema ? nullptr : pair.second;
    }
  }

  // L2 cold miss: clone wire TypeMeta and assign dispatch IDs for this target.
  if (FORY_PREDICT_FALSE(!slot.type_info || !slot.type_info->type_meta)) {
    error = Error::type_error("Local struct TypeMeta not initialized");
    return nullptr;
  }
  auto adapted_meta = std::make_unique<TypeMeta>(*wire_type_info->type_meta);
  auto assign_res = TypeMeta::assign_local_dispatch_ids(
      slot.type_info->type_meta.get(), adapted_meta->field_infos);
  if (FORY_PREDICT_FALSE(!assign_res.ok())) {
    error = std::move(assign_res).error();
    return nullptr;
  }
  const bool isomorphic = TypeMeta::is_isomorphic_to_local(
      *slot.type_info->type_meta, adapted_meta->field_infos);

  auto adapted_info = std::make_unique<TypeInfo>();
  adapted_info->type_id = slot.type_info->type_id;
  adapted_info->user_type_id = slot.type_info->user_type_id;
  adapted_info->identity_kind = wire_type_info->identity_kind;
  adapted_info->exact_local_schema = isomorphic;
  adapted_info->local_slot_index = slot.type_info->local_slot_index;
  adapted_info->type_meta = std::move(adapted_meta);

  const TypeInfo *adapted_ptr = adapted_info.get();
  if (wire_is_cached &&
      slot.adapted.size() < config_->max_schema_versions_per_type) {
    adapted_type_infos_.push_back(std::move(adapted_info));
    slot.adapted.emplace_back(meta_hash, adapted_ptr);
  } else {
    uncached_adapted_type_infos_.push_back(std::move(adapted_info));
    meta_cleanup_needed_ = true;
  }
  return isomorphic ? nullptr : adapted_ptr;
}

const TypeInfo *
ReadContext::read_compatible_struct_meta_inline(LocalTypeSlot &slot,
                                                Error &error) {
  const uint32_t index_marker = buffer_->read_var_uint32(error);
  if (FORY_PREDICT_FALSE(!error.ok())) {
    return nullptr;
  }

  if ((index_marker & 1u) != 0) {
    const size_t index = index_marker >> 1;
    if (FORY_PREDICT_FALSE(index >= reading_type_infos_.size())) {
      error = Error::invalid(
          "Meta index out of bounds: " + std::to_string(index) +
          ", size: " + std::to_string(reading_type_infos_.size()));
      return nullptr;
    }
    const ReadTypeInfo &entry = reading_type_infos_[index];
    if (FORY_PREDICT_TRUE(entry.type_info == slot.wire_type_info)) {
      return nullptr;
    }
    const TypeInfo *expected_owner =
        slot.is_registered ? slot.type_info : nullptr;
    if (FORY_PREDICT_FALSE(entry.concrete_owner != nullptr &&
                           entry.concrete_owner != expected_owner)) {
      error = Error::type_error(
          "Remote type metadata does not match the declared C++ type");
      return nullptr;
    }
    if (FORY_PREDICT_FALSE(
            !is_struct_type(static_cast<TypeId>(entry.type_info->type_id)))) {
      error = Error::type_mismatch(
          entry.type_info->type_id,
          static_cast<uint32_t>(TypeId::COMPATIBLE_STRUCT));
      return nullptr;
    }
    if (entry.concrete_owner != nullptr &&
        entry.concrete_owner == expected_owner) {
      return entry.type_info->exact_local_schema ? nullptr : entry.type_info;
    }
    return adapt_struct_meta_slot(slot, entry.type_info, entry.wire_is_cached,
                                  error);
  }

  // New inline TypeMeta: read 8-byte header and check L0 local hash first.
  const int64_t meta_header = buffer_->read_int64(error);
  if (FORY_PREDICT_FALSE(!error.ok())) {
    return nullptr;
  }
  const int64_t meta_hash = type_meta_header_hash(meta_header);

  if (FORY_PREDICT_TRUE(slot.local_header_hash == meta_hash)) {
    auto skip_res =
        TypeMeta::skip_bytes_for_validated_header(*buffer_, meta_header);
    if (FORY_PREDICT_FALSE(!skip_res.ok())) {
      error = std::move(skip_res).error();
      return nullptr;
    }
    reading_type_infos_.push_back(
        ReadTypeInfo{slot.wire_type_info,
                     slot.is_registered ? slot.type_info : nullptr, true});
    return nullptr;
  }

  const TypeInfo *expected_owner =
      slot.is_registered ? slot.type_info : nullptr;
  if (FORY_PREDICT_TRUE(cached_meta_type_info_ != nullptr &&
                        cached_meta_type_info_->type_info.type_meta->hash ==
                            meta_hash)) {
    const CachedTypeInfo *cached = cached_meta_type_info_;
    if (FORY_PREDICT_FALSE(cached->concrete_owner != nullptr &&
                           cached->concrete_owner != expected_owner)) {
      error = Error::type_error(
          "Remote type metadata does not match the declared C++ type");
      return nullptr;
    }
    const TypeInfo *wire_ptr = &cached->type_info;
    if (FORY_PREDICT_FALSE(
            !is_struct_type(static_cast<TypeId>(wire_ptr->type_id)))) {
      error = Error::type_mismatch(
          wire_ptr->type_id, static_cast<uint32_t>(TypeId::COMPATIBLE_STRUCT));
      return nullptr;
    }
    auto skip_res =
        TypeMeta::skip_bytes_for_validated_header(*buffer_, meta_header);
    if (FORY_PREDICT_FALSE(!skip_res.ok())) {
      error = std::move(skip_res).error();
      return nullptr;
    }
    reading_type_infos_.push_back(
        ReadTypeInfo{wire_ptr, cached->concrete_owner, cached->wire_is_cached});
    if (cached->concrete_owner != nullptr &&
        cached->concrete_owner == expected_owner) {
      return wire_ptr->exact_local_schema ? nullptr : wire_ptr;
    }
    return adapt_struct_meta_slot(slot, wire_ptr, cached->wire_is_cached,
                                  error);
  }

  auto cached_res =
      resolve_wire_type_meta(meta_header, meta_hash, expected_owner, true);
  if (FORY_PREDICT_FALSE(!cached_res.ok())) {
    error = std::move(cached_res).error();
    return nullptr;
  }
  const CachedTypeInfo *cached = cached_res.value();
  if (cached == nullptr) {
    reading_type_infos_.push_back(
        ReadTypeInfo{slot.wire_type_info, expected_owner, true});
    return nullptr;
  }
  const TypeInfo *wire_ptr = &cached->type_info;
  if (FORY_PREDICT_FALSE(
          !is_struct_type(static_cast<TypeId>(wire_ptr->type_id)))) {
    error = Error::type_mismatch(
        wire_ptr->type_id, static_cast<uint32_t>(TypeId::COMPATIBLE_STRUCT));
    return nullptr;
  }
  reading_type_infos_.push_back(
      ReadTypeInfo{wire_ptr, cached->concrete_owner, cached->wire_is_cached});
  if (cached->concrete_owner != nullptr &&
      cached->concrete_owner == expected_owner) {
    return wire_ptr->exact_local_schema ? nullptr : wire_ptr;
  }
  return adapt_struct_meta_slot(slot, wire_ptr, cached->wire_is_cached, error);
}

void ReadContext::validate_typed_wire_identity(const LocalTypeSlot &slot,
                                               TypeId wire_tid,
                                               uint32_t remote_uid,
                                               Error &error) {
  if (slot.is_registered) {
    if (slot.type_info->identity_kind == IdentityKind::BY_ID) {
      if (FORY_PREDICT_FALSE(remote_uid != slot.type_info->user_type_id)) {
        error = Error::type_mismatch(remote_uid, slot.type_info->user_type_id);
      }
      return;
    }
    error = Error::type_error(
        "Remote typed identity does not match declared named C++ type");
    return;
  }
  // Unregistered target accepts remote BY_ID unless that ID is registered
  // locally to a different C++ type.
  auto existing = type_resolver_->get_user_type_info_by_id(
      static_cast<uint32_t>(wire_tid), remote_uid);
  if (FORY_PREDICT_FALSE(existing.ok())) {
    error = Error::type_error(
        "Remote user type id resolves to a different registered C++ type");
  }
}

void ReadContext::validate_named_wire_identity(const LocalTypeSlot &slot,
                                               TypeId /*wire_tid*/,
                                               const std::string &ns,
                                               const std::string &name,
                                               Error &error) {
  if (slot.is_registered) {
    if (FORY_PREDICT_FALSE(slot.type_info->identity_kind !=
                               IdentityKind::BY_NAME ||
                           slot.type_info->namespace_name != ns ||
                           slot.type_info->type_name != name)) {
      error = Error::type_error(
          "Remote named type identity does not match declared C++ type");
    }
    return;
  }
  // Unregistered target accepts remote BY_NAME unless that name is registered
  // locally to a different C++ type.
  auto existing = type_resolver_->get_type_info_by_name(ns, name);
  if (FORY_PREDICT_FALSE(existing.ok())) {
    error = Error::type_error(
        "Remote type name resolves to a different registered C++ type");
  }
}

void ReadContext::read_named_wire_identity_meta(const LocalTypeSlot &slot,
                                                TypeId wire_tid, Error &error) {
  auto matches_named_category = [wire_tid](uint32_t actual_tid) -> bool {
    if (wire_tid == TypeId::NAMED_STRUCT) {
      return is_struct_type(static_cast<TypeId>(actual_tid));
    }
    return actual_tid == static_cast<uint32_t>(wire_tid);
  };
  if (slot.is_registered &&
      slot.type_info->identity_kind == IdentityKind::BY_NAME) {
    auto res = read_type_meta_owner(slot.type_info);
    if (FORY_PREDICT_FALSE(!res.ok())) {
      error = std::move(res).error();
      return;
    }
    if (FORY_PREDICT_FALSE(!matches_named_category(res.value()->type_id))) {
      error = Error::type_mismatch(res.value()->type_id,
                                   static_cast<uint32_t>(wire_tid));
    }
    return;
  }
  // Unregistered local target (or ID-registered target) reading NAMED_* meta.
  auto res = read_type_meta_owner(nullptr);
  if (FORY_PREDICT_FALSE(!res.ok())) {
    error = std::move(res).error();
    return;
  }
  const TypeInfo *wire_info = res.value();
  if (FORY_PREDICT_FALSE(!matches_named_category(wire_info->type_id))) {
    error = Error::type_mismatch(wire_info->type_id,
                                 static_cast<uint32_t>(wire_tid));
    return;
  }
  validate_named_wire_identity(slot, wire_tid, wire_info->namespace_name,
                               wire_info->type_name, error);
}

const TypeInfo *
ReadContext::read_compatible_struct_meta_slot(LocalTypeSlot &slot,
                                              Error &error) {
  if (FORY_PREDICT_FALSE(slot.is_registered && is_ext_type(static_cast<TypeId>(
                                                   slot.type_info->type_id)))) {
    read_user_type_info_slot(slot, TypeId::EXT, TypeId::TYPED_EXT,
                             TypeId::NAMED_EXT, error);
    return nullptr;
  }
  const uint32_t remote_type_id = buffer_->read_uint8(error);
  if (FORY_PREDICT_FALSE(!error.ok())) {
    return nullptr;
  }
  if (FORY_PREDICT_TRUE(remote_type_id ==
                        static_cast<uint32_t>(TypeId::COMPATIBLE_STRUCT))) {
    return read_compatible_struct_meta_inline(slot, error);
  }
  switch (static_cast<TypeId>(remote_type_id)) {
  case TypeId::STRUCT:
    // UNBOUND non-evolving struct: no extra identity bytes; read directly.
    return nullptr;
  case TypeId::TYPED_STRUCT: {
    const uint32_t remote_uid = buffer_->read_var_uint32(error);
    if (FORY_PREDICT_FALSE(!error.ok())) {
      return nullptr;
    }
    validate_typed_wire_identity(slot, TypeId::TYPED_STRUCT, remote_uid, error);
    return nullptr;
  }
  case TypeId::NAMED_STRUCT:
    read_named_wire_identity_meta(slot, TypeId::NAMED_STRUCT, error);
    return nullptr;
  default:
    error = Error::type_mismatch(
        remote_type_id, static_cast<uint32_t>(TypeId::COMPATIBLE_STRUCT));
    return nullptr;
  }
}

void ReadContext::read_non_compatible_struct_type_info_slot(
    const LocalTypeSlot &slot, Error &error) {
  if (FORY_PREDICT_FALSE(slot.is_registered && is_ext_type(static_cast<TypeId>(
                                                   slot.type_info->type_id)))) {
    read_user_type_info_slot(slot, TypeId::EXT, TypeId::TYPED_EXT,
                             TypeId::NAMED_EXT, error);
    return;
  }
  const uint32_t remote_type_id = buffer_->read_uint8(error);
  if (FORY_PREDICT_FALSE(!error.ok())) {
    return;
  }
  switch (static_cast<TypeId>(remote_type_id)) {
  case TypeId::STRUCT:
    return;
  case TypeId::TYPED_STRUCT: {
    const uint32_t remote_uid = buffer_->read_var_uint32(error);
    if (FORY_PREDICT_FALSE(!error.ok())) {
      return;
    }
    validate_typed_wire_identity(slot, TypeId::TYPED_STRUCT, remote_uid, error);
    return;
  }
  case TypeId::NAMED_STRUCT: {
    meta_cleanup_needed_ = true;
    auto ns_res = meta_string_table_.read_string(*buffer_, k_namespace_decoder);
    if (FORY_PREDICT_FALSE(!ns_res.ok())) {
      error = std::move(ns_res).error();
      return;
    }
    auto tn_res = meta_string_table_.read_string(*buffer_, k_type_name_decoder);
    if (FORY_PREDICT_FALSE(!tn_res.ok())) {
      error = std::move(tn_res).error();
      return;
    }
    validate_named_wire_identity(slot, TypeId::NAMED_STRUCT, ns_res.value(),
                                 tn_res.value(), error);
    return;
  }
  default:
    error = Error::type_mismatch(remote_type_id,
                                 static_cast<uint32_t>(TypeId::STRUCT));
    return;
  }
}

void ReadContext::read_user_type_info_slot(const LocalTypeSlot &slot,
                                           TypeId unbound_tid, TypeId typed_tid,
                                           TypeId named_tid, Error &error) {
  const uint32_t remote_type_id = buffer_->read_uint8(error);
  if (FORY_PREDICT_FALSE(!error.ok())) {
    return;
  }
  const TypeId wire_tid = static_cast<TypeId>(remote_type_id);
  if (wire_tid == unbound_tid) {
    return;
  }
  if (wire_tid == typed_tid) {
    const uint32_t remote_uid = buffer_->read_var_uint32(error);
    if (FORY_PREDICT_FALSE(!error.ok())) {
      return;
    }
    validate_typed_wire_identity(slot, typed_tid, remote_uid, error);
    return;
  }
  if (wire_tid == named_tid) {
    if (config_->compatible) {
      read_named_wire_identity_meta(slot, named_tid, error);
      return;
    }
    meta_cleanup_needed_ = true;
    auto ns_res = meta_string_table_.read_string(*buffer_, k_namespace_decoder);
    if (FORY_PREDICT_FALSE(!ns_res.ok())) {
      error = std::move(ns_res).error();
      return;
    }
    auto tn_res = meta_string_table_.read_string(*buffer_, k_type_name_decoder);
    if (FORY_PREDICT_FALSE(!tn_res.ok())) {
      error = std::move(tn_res).error();
      return;
    }
    validate_named_wire_identity(slot, named_tid, ns_res.value(),
                                 tn_res.value(), error);
    return;
  }
  error =
      Error::type_mismatch(remote_type_id, static_cast<uint32_t>(unbound_tid));
}

Result<const TypeInfo *, Error>
ReadContext::get_type_info_by_index(size_t index) const {
  if (index >= reading_type_infos_.size()) {
    return Unexpected(Error::invalid(
        "Meta index out of bounds: " + std::to_string(index) +
        ", size: " + std::to_string(reading_type_infos_.size())));
  }
  return reading_type_infos_[index].type_info;
}

Result<const TypeInfo *, Error> ReadContext::read_any_type_info() {
  return read_any_type_info_owner(nullptr);
}

Result<const TypeInfo *, Error>
ReadContext::read_any_type_info_owner(const TypeInfo *expected_type_info) {
  Error error;
  uint32_t type_id = buffer_->read_uint8(error);
  if (FORY_PREDICT_FALSE(!error.ok())) {
    return Unexpected(std::move(error));
  }
  switch (static_cast<TypeId>(type_id)) {
  case TypeId::TYPED_ENUM:
  case TypeId::TYPED_STRUCT:
  case TypeId::TYPED_EXT:
  case TypeId::TYPED_UNION: {
    uint32_t user_type_id = buffer_->read_var_uint32(error);
    if (FORY_PREDICT_FALSE(!error.ok())) {
      return Unexpected(std::move(error));
    }
    FORY_TRY(type_info,
             type_resolver_->get_user_type_info_by_id(type_id, user_type_id));
    return require_expected_type(type_info, expected_type_info);
  }
  case TypeId::COMPATIBLE_STRUCT:
    // Read type meta inline using streaming protocol
    return read_type_meta_owner(expected_type_info);
  case TypeId::NAMED_ENUM:
  case TypeId::NAMED_EXT:
  case TypeId::NAMED_STRUCT:
  case TypeId::NAMED_UNION: {
    if (config_->compatible) {
      // Read identity-only type meta inline using streaming protocol
      return read_type_meta_owner(expected_type_info);
    }
    meta_cleanup_needed_ = true;
    FORY_TRY(namespace_str,
             meta_string_table_.read_string(*buffer_, k_namespace_decoder));
    FORY_TRY(type_name,
             meta_string_table_.read_string(*buffer_, k_type_name_decoder));
    FORY_TRY(type_info,
             type_resolver_->get_type_info_by_name(namespace_str, type_name));
    return require_expected_type(type_info, expected_type_info);
  }
  default: {
    // Internal types and UNBOUND ENUM/STRUCT/EXT/UNION stubs live in
    // type_info_by_id_ (UNBOUND stubs have empty Harness so dynamic readers
    // reject them while skip paths can inspect type_id).
    FORY_TRY(type_info, type_resolver_->get_type_info_by_id(type_id));
    return require_expected_type(type_info, expected_type_info);
  }
  }
}

const TypeInfo *ReadContext::read_any_type_info(Error &error) {
  return read_any_type_info_owner(error, nullptr);
}

const TypeInfo *
ReadContext::read_any_type_info_owner(Error &error,
                                      const TypeInfo *expected_type_info) {
  auto result = read_any_type_info_owner(expected_type_info);
  if (!result.ok()) {
    error = std::move(result).error();
    return nullptr;
  }
  return result.value();
}

bool ReadContext::set_graph_memory_exceeded(size_t bytes, size_t remaining) {
  set_error(Error::invalid_data(
      "estimated graph memory request " + std::to_string(bytes) +
      " bytes exceeds max_graph_memory_bytes remaining budget " +
      std::to_string(remaining) + " bytes"));
  return false;
}

bool ReadContext::set_unbacked_container_items_exceeded(size_t items,
                                                        size_t remaining) {
  set_error(Error::invalid_data(
      "container read work request " + std::to_string(items) +
      " items exceeds max_unbacked_container_items remaining budget " +
      std::to_string(remaining) + " items"));
  return false;
}

void ReadContext::reset_meta() {
  uncached_type_infos_.clear();
  uncached_adapted_type_infos_.clear();
  meta_string_table_.reset();
  meta_cleanup_needed_ = false;
}

void ReadContext::reset() {
  // Clear error state first
  error_ = Error();
  // Wire-level skip paths can reserve reference slots even when local
  // reference tracking is disabled, so every root must clear this state.
  ref_reader_.reset();
  reading_type_infos_.clear();
  current_dyn_depth_ = 0;
  remaining_unbacked_container_items_ = 0;
  // Root deserialization overwrites the remaining graph budget before any
  // serializer can reserve, so reset avoids an extra hot cleanup store here.
  // Overflow schemas share the existing dynamic-metadata cleanup branch, so
  // ordinary cached roots do not gain another reset check or backing-slot walk.
  if (meta_cleanup_needed_) {
    reset_meta();
  }
}

} // namespace serialization
} // namespace fory
