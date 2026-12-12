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

#include <cstdint> // For fixed-width integer types

namespace fory {
enum class TypeId : uint8_t {
  // Unknown/polymorphic type marker.
  UNKNOWN = 0,
  // a boolean value (true or false).
  BOOL = 1,
  // an 8-bit signed integer.
  INT8 = 2,
  // a 16-bit signed integer.
  INT16 = 3,
  // a 32-bit signed integer.
  INT32 = 4,
  // A 32-bit signed integer using variable-length encoding.
  VARINT32 = 5,
  // a 64-bit signed integer.
  INT64 = 6,
  // A 64-bit signed integer using variable-length encoding.
  VARINT64 = 7,
  // A 64-bit signed integer using tagged encoding.
  TAGGED_INT64 = 8,
  // an 8-bit unsigned integer.
  UINT8 = 9,
  // a 16-bit unsigned integer.
  UINT16 = 10,
  // a 32-bit unsigned integer.
  UINT32 = 11,
  // A 32-bit unsigned integer using variable-length encoding.
  VAR_UINT32 = 12,
  // a 64-bit unsigned integer.
  UINT64 = 13,
  // A 64-bit unsigned integer using variable-length encoding.
  VAR_UINT64 = 14,
  // A 64-bit unsigned integer using tagged encoding.
  TAGGED_UINT64 = 15,
  // an 8-bit floating point number.
  FLOAT8 = 16,
  // a 16-bit floating point number.
  FLOAT16 = 17,
  // a 16-bit brain floating point number.
  BFLOAT16 = 18,
  // a 32-bit floating point number.
  FLOAT32 = 19,
  // a 64-bit floating point number including NaN and Infinity.
  FLOAT64 = 20,
  // a text string encoded using Latin1/UTF16/UTF-8 encoding.
  STRING = 21,
  // a sequence of objects.
  LIST = 22,
  // an unordered set of unique elements.
  SET = 23,
  // a map of key-value pairs.
  MAP = 24,
  // a data type consisting of a set of named values (unbound wire ID).
  ENUM = 25,
  // an enum identified by a registered numeric user type ID.
  TYPED_ENUM = 26,
  // an enum identified by a registered namespace and name.
  NAMED_ENUM = 27,
  // a morphic(final) non-evolving struct without embedded schema identity.
  STRUCT = 28,
  // a morphic(final) non-evolving struct with registered numeric user type ID.
  TYPED_STRUCT = 29,
  // a morphic(final) non-evolving struct with registered namespace and name.
  NAMED_STRUCT = 30,
  // an evolving struct with inline streaming TypeDef/TypeMeta (unbound, by ID,
  // or by name).
  COMPATIBLE_STRUCT = 31,
  // a custom extension type without embedded schema identity.
  EXT = 32,
  // a custom extension type with registered numeric user type ID.
  TYPED_EXT = 33,
  // a custom extension type with registered namespace and name.
  NAMED_EXT = 34,
  // a union value whose schema identity is not embedded.
  UNION = 35,
  // a union value with embedded numeric union type ID.
  TYPED_UNION = 36,
  // a union value with embedded union type name/TypeDef.
  NAMED_UNION = 37,
  // a null value with no data.
  NONE = 38,
  // an absolute length of time, independent of any calendar/timezone,
  // as a count of nanoseconds.
  DURATION = 39,
  // a point in time, independent of any calendar/timezone, as a count
  // of nanoseconds.
  TIMESTAMP = 40,
  // a naive date without timezone. The count is days relative to an
  // epoch at UTC midnight on Jan 1, 1970.
  DATE = 41,
  // exact decimal value represented as an integer value in two's
  // complement.
  DECIMAL = 42,
  // a variable-length array of bytes.
  BINARY = 43,
  // a multidimensional array with varying sub-array sizes but same type.
  ARRAY = 44,
  // one-dimensional boolean array.
  BOOL_ARRAY = 45,
  // one-dimensional int8 array.
  INT8_ARRAY = 46,
  // one-dimensional int16 array.
  INT16_ARRAY = 47,
  // one-dimensional int32 array.
  INT32_ARRAY = 48,
  // one-dimensional int64 array.
  INT64_ARRAY = 49,
  // one-dimensional uint8 array.
  UINT8_ARRAY = 50,
  // one-dimensional uint16 array.
  UINT16_ARRAY = 51,
  // one-dimensional uint32 array.
  UINT32_ARRAY = 52,
  // one-dimensional uint64 array.
  UINT64_ARRAY = 53,
  // one-dimensional float8 array.
  FLOAT8_ARRAY = 54,
  // one-dimensional float16 array.
  FLOAT16_ARRAY = 55,
  // one-dimensional bfloat16 array.
  BFLOAT16_ARRAY = 56,
  // one-dimensional float32 array.
  FLOAT32_ARRAY = 57,
  // one-dimensional float64 array.
  FLOAT64_ARRAY = 58,
  // C++ specific types (not part of xlang spec)
  // 8-bits character.
  CHAR = 64,
  // 16-bits character
  CHAR16 = 65,
  // 32-bits character
  CHAR32 = 66,
  // Bound value for range checks (types with id >= BOUND are not internal
  // types).
  BOUND = 67
};

/// Wire identity kind carried inside a Fory 2.0 COMPATIBLE_STRUCT TypeMeta.
enum class IdentityKind : uint8_t { UNBOUND = 0, BY_ID = 1, BY_NAME = 2 };

enum class TypeRegistrationKind : int32_t {
  INTERNAL = 0,
  BY_ID = 1,
  BY_NAME = 2
};

inline constexpr TypeRegistrationKind
get_type_registration_kind(TypeId type_id) {
  switch (type_id) {
  case TypeId::TYPED_ENUM:
  case TypeId::TYPED_STRUCT:
  case TypeId::TYPED_EXT:
  case TypeId::TYPED_UNION:
    return TypeRegistrationKind::BY_ID;
  case TypeId::NAMED_ENUM:
  case TypeId::NAMED_STRUCT:
  case TypeId::NAMED_EXT:
  case TypeId::NAMED_UNION:
    return TypeRegistrationKind::BY_NAME;
  default:
    return TypeRegistrationKind::INTERNAL;
  }
}

inline constexpr bool is_user_type(TypeId type_id) {
  switch (type_id) {
  case TypeId::ENUM:
  case TypeId::TYPED_ENUM:
  case TypeId::NAMED_ENUM:
  case TypeId::STRUCT:
  case TypeId::TYPED_STRUCT:
  case TypeId::NAMED_STRUCT:
  case TypeId::COMPATIBLE_STRUCT:
  case TypeId::EXT:
  case TypeId::TYPED_EXT:
  case TypeId::NAMED_EXT:
  case TypeId::UNION:
  case TypeId::TYPED_UNION:
  case TypeId::NAMED_UNION:
    return true;
  default:
    return false;
  }
}

inline constexpr bool is_typed_user_type(TypeId type_id) {
  switch (type_id) {
  case TypeId::TYPED_ENUM:
  case TypeId::TYPED_STRUCT:
  case TypeId::TYPED_EXT:
  case TypeId::TYPED_UNION:
    return true;
  default:
    return false;
  }
}

inline constexpr bool is_unbound_user_type(TypeId type_id) {
  switch (type_id) {
  case TypeId::ENUM:
  case TypeId::STRUCT:
  case TypeId::EXT:
  case TypeId::UNION:
    return true;
  default:
    return false;
  }
}

inline constexpr bool is_namespaced_type(TypeId type_id) {
  switch (type_id) {
  case TypeId::NAMED_ENUM:
  case TypeId::NAMED_STRUCT:
  case TypeId::NAMED_EXT:
  case TypeId::NAMED_UNION:
    return true;
  default:
    return false;
  }
}

inline constexpr bool is_type_share_meta(TypeId type_id) {
  switch (type_id) {
  case TypeId::NAMED_ENUM:
  case TypeId::NAMED_STRUCT:
  case TypeId::COMPATIBLE_STRUCT:
  case TypeId::NAMED_EXT:
  case TypeId::NAMED_UNION:
    return true;
  default:
    return false;
  }
}

/// Check if type_id represents a struct type.
inline constexpr bool is_struct_type(TypeId type_id) {
  return type_id == TypeId::STRUCT || type_id == TypeId::TYPED_STRUCT ||
         type_id == TypeId::NAMED_STRUCT ||
         type_id == TypeId::COMPATIBLE_STRUCT;
}

/// Check if type_id represents an enum type.
inline constexpr bool is_enum_type(TypeId type_id) {
  return type_id == TypeId::ENUM || type_id == TypeId::TYPED_ENUM ||
         type_id == TypeId::NAMED_ENUM;
}

/// Check if type_id represents an ext type.
inline constexpr bool is_ext_type(TypeId type_id) {
  return type_id == TypeId::EXT || type_id == TypeId::TYPED_EXT ||
         type_id == TypeId::NAMED_EXT;
}

/// Check if type_id represents a union type.
inline constexpr bool is_union_type(TypeId type_id) {
  return type_id == TypeId::UNION || type_id == TypeId::TYPED_UNION ||
         type_id == TypeId::NAMED_UNION;
}

/// Strip wire registration identity from a user TypeId for FieldType metadata
/// encoding (P0-1). Preserves COMPATIBLE_STRUCT vs STRUCT distinction.
inline constexpr uint32_t strip_user_type_identity(uint32_t type_id) {
  switch (static_cast<TypeId>(type_id)) {
  case TypeId::TYPED_ENUM:
  case TypeId::NAMED_ENUM:
    return static_cast<uint32_t>(TypeId::ENUM);
  case TypeId::TYPED_STRUCT:
  case TypeId::NAMED_STRUCT:
    return static_cast<uint32_t>(TypeId::STRUCT);
  case TypeId::TYPED_EXT:
  case TypeId::NAMED_EXT:
    return static_cast<uint32_t>(TypeId::EXT);
  case TypeId::TYPED_UNION:
  case TypeId::NAMED_UNION:
    return static_cast<uint32_t>(TypeId::UNION);
  default:
    return type_id;
  }
}

/// Check if type_id represents an internal (built-in) type.
/// Internal types are all types except user-defined types (ENUM, STRUCT, EXT,
/// UNION) and UNKNOWN.
/// Keep as constexpr for compile time evaluation or constant folding.
inline constexpr bool is_internal_type(uint32_t type_id) {
  if (type_id == 0 || type_id >= static_cast<uint32_t>(TypeId::BOUND)) {
    return false;
  }
  return !is_user_type(static_cast<TypeId>(type_id));
}
} // namespace fory
