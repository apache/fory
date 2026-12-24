// Licensed to the Apache Software Foundation (ASF) under one
// or more contributor license agreements.  See the NOTICE file
// distributed with this work for additional information
// regarding copyright ownership.  The ASF licenses this file
// to you under the Apache License, Version 2.0 (the
// "License"); you may not use this file except in compliance
// with the License.  You may obtain a copy of the License at
//
//   http://www.apache.org/licenses/LICENSE-2.0
//
// Unless required by applicable law or agreed to in writing,
// software distributed under the License is distributed on an
// "AS IS" BASIS, WITHOUT WARRANTIES OR CONDITIONS OF ANY
// KIND, either express or implied.  See the License for the
// specific language governing permissions and limitations
// under the License.

use num_enum::{IntoPrimitive, TryFromPrimitive};
use std::mem;

#[derive(Clone, Copy, Debug, PartialEq, TryFromPrimitive, IntoPrimitive)]
#[allow(non_camel_case_types)]
#[repr(u8)]
pub enum TypeId {
    // Unknown/polymorphic type marker.
    UNKNOWN = 0,
    BOOL = 1,
    INT8 = 2,
    INT16 = 3,
    INT32 = 4,
    VARINT32 = 5,
    INT64 = 6,
    VARINT64 = 7,
    TAGGED_INT64 = 8,
    UINT8 = 9,
    UINT16 = 10,
    UINT32 = 11,
    VAR_UINT32 = 12,
    UINT64 = 13,
    VAR_UINT64 = 14,
    TAGGED_UINT64 = 15,
    FLOAT8 = 16,
    FLOAT16 = 17,
    BFLOAT16 = 18,
    FLOAT32 = 19,
    FLOAT64 = 20,
    STRING = 21,
    LIST = 22,
    SET = 23,
    MAP = 24,
    ENUM = 25,
    TYPED_ENUM = 26,
    NAMED_ENUM = 27,
    STRUCT = 28,
    TYPED_STRUCT = 29,
    NAMED_STRUCT = 30,
    COMPATIBLE_STRUCT = 31,
    EXT = 32,
    TYPED_EXT = 33,
    NAMED_EXT = 34,
    // A tagged union value whose schema identity is not embedded.
    UNION = 35,
    // A union value with embedded numeric union type ID.
    TYPED_UNION = 36,
    // A union value with embedded union type name/TypeDef.
    NAMED_UNION = 37,
    // Represents an empty/unit value with no data.
    NONE = 38,
    DURATION = 39,
    TIMESTAMP = 40,
    DATE = 41,
    DECIMAL = 42,
    BINARY = 43,
    ARRAY = 44,
    BOOL_ARRAY = 45,
    INT8_ARRAY = 46,
    INT16_ARRAY = 47,
    INT32_ARRAY = 48,
    INT64_ARRAY = 49,
    UINT8_ARRAY = 50,
    UINT16_ARRAY = 51,
    UINT32_ARRAY = 52,
    UINT64_ARRAY = 53,
    FLOAT8_ARRAY = 54,
    FLOAT16_ARRAY = 55,
    BFLOAT16_ARRAY = 56,
    FLOAT32_ARRAY = 57,
    FLOAT64_ARRAY = 58,
    // Rust-specific types (not part of xlang spec, for internal use)
    U128 = 64,
    INT128 = 65,
    // USIZE/ISIZE must have their own TypeId.
    // Although usize and u64 have the same size on 64-bit systems, they are
    // different Rust types.
    // When deserializing `Box<dyn Any>`, we need to create the exact type.
    // If we used UINT64's TypeId for usize, deserialization would create a u64 value,
    // and `result.downcast_ref::<usize>()` would return None.
    USIZE = 66,
    ISIZE = 67,
    U128_ARRAY = 68,
    INT128_ARRAY = 69,
    USIZE_ARRAY = 70,
    ISIZE_ARRAY = 71,
    // Bound value for range checks (types with id >= BOUND are not internal types).
    BOUND = 72,
}

pub const BOOL: u32 = TypeId::BOOL as u32;
pub const INT8: u32 = TypeId::INT8 as u32;
pub const INT16: u32 = TypeId::INT16 as u32;
pub const INT32: u32 = TypeId::INT32 as u32;
pub const VARINT32: u32 = TypeId::VARINT32 as u32;
pub const INT64: u32 = TypeId::INT64 as u32;
pub const VARINT64: u32 = TypeId::VARINT64 as u32;
pub const TAGGED_INT64: u32 = TypeId::TAGGED_INT64 as u32;
pub const UINT8: u32 = TypeId::UINT8 as u32;
pub const UINT16: u32 = TypeId::UINT16 as u32;
pub const UINT32: u32 = TypeId::UINT32 as u32;
pub const VAR_UINT32: u32 = TypeId::VAR_UINT32 as u32;
pub const UINT64: u32 = TypeId::UINT64 as u32;
pub const VAR_UINT64: u32 = TypeId::VAR_UINT64 as u32;
pub const TAGGED_UINT64: u32 = TypeId::TAGGED_UINT64 as u32;
pub const FLOAT8: u32 = TypeId::FLOAT8 as u32;
pub const FLOAT16: u32 = TypeId::FLOAT16 as u32;
pub const BFLOAT16: u32 = TypeId::BFLOAT16 as u32;
pub const FLOAT32: u32 = TypeId::FLOAT32 as u32;
pub const FLOAT64: u32 = TypeId::FLOAT64 as u32;
pub const STRING: u32 = TypeId::STRING as u32;
pub const ENUM: u32 = TypeId::ENUM as u32;
pub const TYPED_ENUM: u32 = TypeId::TYPED_ENUM as u32;
pub const NAMED_ENUM: u32 = TypeId::NAMED_ENUM as u32;
pub const STRUCT: u32 = TypeId::STRUCT as u32;
pub const TYPED_STRUCT: u32 = TypeId::TYPED_STRUCT as u32;
pub const NAMED_STRUCT: u32 = TypeId::NAMED_STRUCT as u32;
pub const COMPATIBLE_STRUCT: u32 = TypeId::COMPATIBLE_STRUCT as u32;
pub const EXT: u32 = TypeId::EXT as u32;
pub const TYPED_EXT: u32 = TypeId::TYPED_EXT as u32;
pub const NAMED_EXT: u32 = TypeId::NAMED_EXT as u32;
pub const LIST: u32 = TypeId::LIST as u32;
pub const SET: u32 = TypeId::SET as u32;
pub const MAP: u32 = TypeId::MAP as u32;
pub const DURATION: u32 = TypeId::DURATION as u32;
pub const TIMESTAMP: u32 = TypeId::TIMESTAMP as u32;
pub const DATE: u32 = TypeId::DATE as u32;
pub const DECIMAL: u32 = TypeId::DECIMAL as u32;
pub const BINARY: u32 = TypeId::BINARY as u32;
pub const ARRAY: u32 = TypeId::ARRAY as u32;
pub const BOOL_ARRAY: u32 = TypeId::BOOL_ARRAY as u32;
pub const INT8_ARRAY: u32 = TypeId::INT8_ARRAY as u32;
pub const INT16_ARRAY: u32 = TypeId::INT16_ARRAY as u32;
pub const INT32_ARRAY: u32 = TypeId::INT32_ARRAY as u32;
pub const INT64_ARRAY: u32 = TypeId::INT64_ARRAY as u32;
pub const UINT8_ARRAY: u32 = TypeId::UINT8_ARRAY as u32;
pub const UINT16_ARRAY: u32 = TypeId::UINT16_ARRAY as u32;
pub const UINT32_ARRAY: u32 = TypeId::UINT32_ARRAY as u32;
pub const UINT64_ARRAY: u32 = TypeId::UINT64_ARRAY as u32;
pub const FLOAT8_ARRAY: u32 = TypeId::FLOAT8_ARRAY as u32;
pub const FLOAT16_ARRAY: u32 = TypeId::FLOAT16_ARRAY as u32;
pub const BFLOAT16_ARRAY: u32 = TypeId::BFLOAT16_ARRAY as u32;
pub const FLOAT32_ARRAY: u32 = TypeId::FLOAT32_ARRAY as u32;
pub const FLOAT64_ARRAY: u32 = TypeId::FLOAT64_ARRAY as u32;
pub const UNION: u32 = TypeId::UNION as u32;
pub const TYPED_UNION: u32 = TypeId::TYPED_UNION as u32;
pub const NAMED_UNION: u32 = TypeId::NAMED_UNION as u32;
pub const NONE: u32 = TypeId::NONE as u32;
// Rust-specific types
pub const U128: u32 = TypeId::U128 as u32;
pub const INT128: u32 = TypeId::INT128 as u32;
pub const USIZE: u32 = TypeId::USIZE as u32;
pub const ISIZE: u32 = TypeId::ISIZE as u32;
pub const U128_ARRAY: u32 = TypeId::U128_ARRAY as u32;
pub const INT128_ARRAY: u32 = TypeId::INT128_ARRAY as u32;
pub const USIZE_ARRAY: u32 = TypeId::USIZE_ARRAY as u32;
pub const ISIZE_ARRAY: u32 = TypeId::ISIZE_ARRAY as u32;
pub const UNKNOWN: u32 = TypeId::UNKNOWN as u32;
pub const BOUND: u32 = TypeId::BOUND as u32;

/// Returns true if the given TypeId represents an enum type.
///
/// This is used during fingerprint computation to match Java/C++ behavior
/// where enum fields are always treated as nullable (since Java enums are
/// reference types that can be null).
///
/// **NOTE**: ENUM, NAMED_ENUM, and UNION are all considered enum types since Rust enums
/// can be represented as Union in xlang mode when they have data-carrying variants.
#[inline]
pub const fn is_enum_type_id(type_id: TypeId) -> bool {
    matches!(
        type_id,
        TypeId::ENUM
            | TypeId::TYPED_ENUM
            | TypeId::NAMED_ENUM
            | TypeId::UNION
            | TypeId::TYPED_UNION
            | TypeId::NAMED_UNION
    )
}

#[inline(always)]
pub(crate) const fn is_struct_type_id(type_id: u32) -> bool {
    matches!(
        type_id,
        STRUCT | TYPED_STRUCT | NAMED_STRUCT | COMPATIBLE_STRUCT
    )
}

#[inline(always)]
pub(crate) const fn is_ext_type_id(type_id: u32) -> bool {
    matches!(type_id, EXT | TYPED_EXT | NAMED_EXT)
}

#[inline(always)]
pub(crate) const fn is_named_type_id(type_id: u32) -> bool {
    matches!(type_id, NAMED_ENUM | NAMED_STRUCT | NAMED_EXT | NAMED_UNION)
}

#[inline(always)]
pub(crate) const fn strip_user_type_identity(type_id: u32) -> u32 {
    match type_id {
        ENUM | TYPED_ENUM | NAMED_ENUM => ENUM,
        STRUCT | TYPED_STRUCT | NAMED_STRUCT => STRUCT,
        EXT | TYPED_EXT | NAMED_EXT => EXT,
        UNION | TYPED_UNION | NAMED_UNION => UNION,
        _ => type_id,
    }
}

pub static BASIC_TYPES: [TypeId; 35] = [
    TypeId::BOOL,
    TypeId::INT8,
    TypeId::INT16,
    TypeId::INT32,
    TypeId::INT64,
    TypeId::UINT8,
    TypeId::UINT16,
    TypeId::UINT32,
    TypeId::UINT64,
    TypeId::FLOAT16,
    TypeId::FLOAT32,
    TypeId::FLOAT64,
    TypeId::STRING,
    TypeId::DATE,
    TypeId::TIMESTAMP,
    TypeId::DURATION,
    TypeId::BOOL_ARRAY,
    TypeId::BINARY,
    TypeId::INT8_ARRAY,
    TypeId::INT16_ARRAY,
    TypeId::INT32_ARRAY,
    TypeId::INT64_ARRAY,
    TypeId::UINT8_ARRAY,
    TypeId::UINT16_ARRAY,
    TypeId::UINT32_ARRAY,
    TypeId::UINT64_ARRAY,
    TypeId::FLOAT32_ARRAY,
    TypeId::FLOAT64_ARRAY,
    // Rust-specific types
    TypeId::U128,
    TypeId::INT128,
    TypeId::U128_ARRAY,
    TypeId::INT128_ARRAY,
    TypeId::USIZE,
    TypeId::ISIZE,
    TypeId::USIZE_ARRAY,
];

pub static PRIMITIVE_TYPES: [u32; 24] = [
    TypeId::BOOL as u32,
    TypeId::INT8 as u32,
    TypeId::INT16 as u32,
    TypeId::INT32 as u32,
    TypeId::VARINT32 as u32,
    TypeId::INT64 as u32,
    TypeId::VARINT64 as u32,
    TypeId::TAGGED_INT64 as u32,
    TypeId::UINT8 as u32,
    TypeId::UINT16 as u32,
    TypeId::UINT32 as u32,
    TypeId::VAR_UINT32 as u32,
    TypeId::UINT64 as u32,
    TypeId::VAR_UINT64 as u32,
    TypeId::TAGGED_UINT64 as u32,
    TypeId::FLOAT8 as u32,
    TypeId::FLOAT16 as u32,
    TypeId::BFLOAT16 as u32,
    TypeId::FLOAT32 as u32,
    TypeId::FLOAT64 as u32,
    // Rust-specific
    TypeId::U128 as u32,
    TypeId::INT128 as u32,
    TypeId::USIZE as u32,
    TypeId::ISIZE as u32,
];

pub static PRIMITIVE_ARRAY_TYPES: [u32; 19] = [
    TypeId::BOOL_ARRAY as u32,
    TypeId::BINARY as u32,
    TypeId::INT8_ARRAY as u32,
    TypeId::INT16_ARRAY as u32,
    TypeId::INT32_ARRAY as u32,
    TypeId::INT64_ARRAY as u32,
    TypeId::UINT8_ARRAY as u32,
    TypeId::UINT16_ARRAY as u32,
    TypeId::UINT32_ARRAY as u32,
    TypeId::UINT64_ARRAY as u32,
    TypeId::FLOAT8_ARRAY as u32,
    TypeId::FLOAT16_ARRAY as u32,
    TypeId::BFLOAT16_ARRAY as u32,
    TypeId::FLOAT32_ARRAY as u32,
    TypeId::FLOAT64_ARRAY as u32,
    // Rust-specific
    TypeId::U128_ARRAY as u32,
    TypeId::INT128_ARRAY as u32,
    TypeId::USIZE_ARRAY as u32,
    TypeId::ISIZE_ARRAY as u32,
];
pub static BASIC_TYPE_NAMES: [&str; 21] = [
    "bool",
    "i8",
    "i16",
    "i32",
    "i64",
    "i128",
    "f32",
    "f64",
    "String",
    "Date",
    "Timestamp",
    "Duration",
    "u8",
    "u16",
    "u32",
    "u64",
    "float16",
    "bfloat16",
    "u128",
    "usize",
    "isize",
];

pub static CONTAINER_TYPES: [TypeId; 3] = [TypeId::LIST, TypeId::SET, TypeId::MAP];

pub static CONTAINER_TYPE_NAMES: [&str; 3] = ["Vec", "HashSet", "HashMap"];

pub static PRIMITIVE_ARRAY_TYPE_MAP: &[(&str, u32, &str)] = &[
    ("u8", TypeId::BINARY as u32, "Vec<u8>"),
    ("bool", TypeId::BOOL_ARRAY as u32, "Vec<bool>"),
    ("i8", TypeId::INT8_ARRAY as u32, "Vec<i8>"),
    ("i16", TypeId::INT16_ARRAY as u32, "Vec<i16>"),
    ("i32", TypeId::INT32_ARRAY as u32, "Vec<i32>"),
    ("i64", TypeId::INT64_ARRAY as u32, "Vec<i64>"),
    ("u16", TypeId::UINT16_ARRAY as u32, "Vec<u16>"),
    ("u32", TypeId::UINT32_ARRAY as u32, "Vec<u32>"),
    ("u64", TypeId::UINT64_ARRAY as u32, "Vec<u64>"),
    ("float16", TypeId::FLOAT16_ARRAY as u32, "Vec<float16>"),
    ("bfloat16", TypeId::BFLOAT16_ARRAY as u32, "Vec<bfloat16>"),
    ("f32", TypeId::FLOAT32_ARRAY as u32, "Vec<f32>"),
    ("f64", TypeId::FLOAT64_ARRAY as u32, "Vec<f64>"),
    // Rust-specific
    ("i128", TypeId::INT128_ARRAY as u32, "Vec<i128>"),
    ("u128", TypeId::U128_ARRAY as u32, "Vec<u128>"),
    ("usize", TypeId::USIZE_ARRAY as u32, "Vec<usize>"),
    ("isize", TypeId::ISIZE_ARRAY as u32, "Vec<isize>"),
];

/// Keep as const fn for compile time evaluation or constant folding
#[inline(always)]
pub const fn is_primitive_type_id(type_id: TypeId) -> bool {
    matches!(
        type_id,
        TypeId::BOOL
            | TypeId::INT8
            | TypeId::INT16
            | TypeId::INT32
            | TypeId::INT64
            | TypeId::UINT8
            | TypeId::UINT16
            | TypeId::UINT32
            | TypeId::UINT64
            | TypeId::FLOAT8
            | TypeId::FLOAT16
            | TypeId::BFLOAT16
            | TypeId::FLOAT32
            | TypeId::FLOAT64
            // Rust-specific
            | TypeId::U128
            | TypeId::INT128
            | TypeId::USIZE
            | TypeId::ISIZE
    )
}

/// Keep as const fn for compile time evaluation or constant folding
/// Internal types are all types in `0 < id < BOUND` that are not user-defined types.
#[inline(always)]
pub const fn is_internal_type(type_id: u32) -> bool {
    if type_id == UNKNOWN || type_id >= BOUND {
        return false;
    }
    !is_user_type(type_id)
}

/// Keep as const fn for compile time evaluation or constant folding.
///
/// Returns true when a collection/map element header cannot declare the type by its compact TypeId
/// alone and must carry type info before the payload. Direct struct-field values use TypeDef
/// metadata instead; see `serializer::util::field_need_write_type_info`.
#[inline(always)]
pub const fn need_to_write_type_for_field(type_id: TypeId) -> bool {
    matches!(
        type_id,
        TypeId::STRUCT
            | TypeId::TYPED_STRUCT
            | TypeId::NAMED_STRUCT
            | TypeId::COMPATIBLE_STRUCT
            | TypeId::EXT
            | TypeId::TYPED_EXT
            | TypeId::NAMED_EXT
            | TypeId::UNKNOWN
    )
}

/// Keep as const fn for compile time evaluation or constant folding
#[inline(always)]
pub const fn is_user_type(type_id: u32) -> bool {
    matches!(
        type_id,
        ENUM | TYPED_ENUM
            | NAMED_ENUM
            | STRUCT
            | TYPED_STRUCT
            | NAMED_STRUCT
            | COMPATIBLE_STRUCT
            | EXT
            | TYPED_EXT
            | NAMED_EXT
            | UNION
            | TYPED_UNION
            | NAMED_UNION
    )
}

#[inline(always)]
pub const fn needs_user_type_id(type_id: u32) -> bool {
    matches!(type_id, TYPED_ENUM | TYPED_STRUCT | TYPED_EXT | TYPED_UNION)
}

pub mod config_flags {
    pub const IS_CROSS_LANGUAGE_FLAG: u8 = 1 << 0;
    pub const IS_OUT_OF_BAND_FLAG: u8 = 1 << 1;
    pub const PROTOCOL_VERSION_SHIFT: u8 = 6;
    pub const PROTOCOL_VERSION_MASK: u8 = 0b11 << PROTOCOL_VERSION_SHIFT;
    pub const PROTOCOL_VERSION_2: u8 = 0b01 << PROTOCOL_VERSION_SHIFT;
    pub const HEADER_RESERVED_MASK: u8 = 0b0011_1100;
}

// every object start with i8 i16 reference flag and type flag
pub const SIZE_OF_REF_AND_TYPE: usize = mem::size_of::<i8>() + mem::size_of::<i16>();

/// Formats a type ID into a human-readable string.
///
/// Type IDs are internal Fory type IDs in the range 0..=255.
pub fn format_type_id(type_id: u32) -> String {
    let type_name = match type_id {
        0 => "UNKNOWN",
        1 => "BOOL",
        2 => "INT8",
        3 => "INT16",
        4 => "INT32",
        5 => "VARINT32",
        6 => "INT64",
        7 => "VARINT64",
        8 => "TAGGED_INT64",
        9 => "UINT8",
        10 => "UINT16",
        11 => "UINT32",
        12 => "VAR_UINT32",
        13 => "UINT64",
        14 => "VAR_UINT64",
        15 => "TAGGED_UINT64",
        16 => "FLOAT8",
        17 => "FLOAT16",
        18 => "BFLOAT16",
        19 => "FLOAT32",
        20 => "FLOAT64",
        21 => "STRING",
        22 => "LIST",
        23 => "SET",
        24 => "MAP",
        25 => "ENUM",
        26 => "TYPED_ENUM",
        27 => "NAMED_ENUM",
        28 => "STRUCT",
        29 => "TYPED_STRUCT",
        30 => "NAMED_STRUCT",
        31 => "COMPATIBLE_STRUCT",
        32 => "EXT",
        33 => "TYPED_EXT",
        34 => "NAMED_EXT",
        35 => "UNION",
        36 => "TYPED_UNION",
        37 => "NAMED_UNION",
        38 => "NONE",
        39 => "DURATION",
        40 => "TIMESTAMP",
        41 => "DATE",
        42 => "DECIMAL",
        43 => "BINARY",
        44 => "ARRAY",
        45 => "BOOL_ARRAY",
        46 => "INT8_ARRAY",
        47 => "INT16_ARRAY",
        48 => "INT32_ARRAY",
        49 => "INT64_ARRAY",
        50 => "UINT8_ARRAY",
        51 => "UINT16_ARRAY",
        52 => "UINT32_ARRAY",
        53 => "UINT64_ARRAY",
        54 => "FLOAT8_ARRAY",
        55 => "FLOAT16_ARRAY",
        56 => "BFLOAT16_ARRAY",
        57 => "FLOAT32_ARRAY",
        58 => "FLOAT64_ARRAY",
        // Rust-specific types
        64 => "U128",
        65 => "INT128",
        66 => "USIZE",
        67 => "ISIZE",
        68 => "U128_ARRAY",
        69 => "INT128_ARRAY",
        70 => "USIZE_ARRAY",
        71 => "ISIZE_ARRAY",
        _ => "UNKNOWN_TYPE",
    };

    type_name.to_string()
}

/// Returns the internal type ID for registered extension types.
pub fn get_ext_actual_type_id(_type_id: u32, register_by_name: bool) -> u32 {
    if register_by_name {
        TypeId::NAMED_EXT as u32
    } else {
        TypeId::TYPED_EXT as u32
    }
}
