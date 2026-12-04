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

import { TypeInfo } from "./typeInfo";
import type { ReadContext, WriteContext } from "./context";

export const TypeId = {
  // Unknown/polymorphic type marker.
  UNKNOWN: 0,
  // a boolean value (true or false).
  BOOL: 1,
  // a 8-bit signed integer.
  INT8: 2,
  // a 16-bit signed integer.
  INT16: 3,
  // a 32-bit signed integer.
  INT32: 4,
  // A 32-bit signed integer using variable-length encoding.
  VARINT32: 5,
  // a 64-bit signed integer.
  INT64: 6,
  // A 64-bit signed integer using variable-length encoding.
  VARINT64: 7,
  // A 64-bit signed integer using tagged encoding.
  TAGGED_INT64: 8,
  // an 8-bit unsigned integer.
  UINT8: 9,
  // a 16-bit unsigned integer.
  UINT16: 10,
  // a 32-bit unsigned integer.
  UINT32: 11,
  // A 32-bit unsigned integer using variable-length encoding.
  VAR_UINT32: 12,
  // a 64-bit unsigned integer.
  UINT64: 13,
  // A 64-bit unsigned integer using variable-length encoding.
  VAR_UINT64: 14,
  // A 64-bit unsigned integer using tagged encoding.
  TAGGED_UINT64: 15,
  // an 8-bit floating point number.
  FLOAT8: 16,
  // a 16-bit floating point number.
  FLOAT16: 17,
  // a 16-bit brain floating point number.
  BFLOAT16: 18,
  // a 32-bit floating point number.
  FLOAT32: 19,
  // a 64-bit floating point number including NaN and Infinity.
  FLOAT64: 20,
  // a text string encoded using Latin1/UTF16/UTF-8 encoding.
  STRING: 21,
  // a sequence of objects.
  LIST: 22,
  // an unordered set of unique elements.
  SET: 23,
  // a map of key-value pairs.
  MAP: 24,
  // a data type consisting of a set of named values.
  ENUM: 25,
  // an enum with embedded numeric type ID.
  TYPED_ENUM: 26,
  // an enum whose type mapping is encoded as a name.
  NAMED_ENUM: 27,
  // a morphic(final) type serialized by Fory Struct serializer without wire identity.
  STRUCT: 28,
  // a struct with embedded numeric type ID.
  TYPED_STRUCT: 29,
  // a struct whose type mapping is encoded as a name.
  NAMED_STRUCT: 30,
  // a compatible struct whose wire schema metadata carries identity (UNBOUND, BY_ID, or BY_NAME).
  COMPATIBLE_STRUCT: 31,
  // a type serialized by a custom serializer without wire identity.
  EXT: 32,
  // an ext type with embedded numeric type ID.
  TYPED_EXT: 33,
  // an ext type whose type mapping is encoded as a name.
  NAMED_EXT: 34,
  // a tagged union type without wire identity.
  UNION: 35,
  // a union value with embedded numeric union type ID.
  TYPED_UNION: 36,
  // a union value with embedded union type name/TypeDef.
  NAMED_UNION: 37,
  // represents an empty/unit value with no data.
  NONE: 38,
  // an absolute length of time, independent of any calendar/timezone, as a count of nanoseconds.
  DURATION: 39,
  // a point in time, independent of any calendar/timezone, as a count of nanoseconds.
  TIMESTAMP: 40,
  // a naive date without timezone.
  DATE: 41,
  // exact decimal value represented as an integer value in two's complement.
  DECIMAL: 42,
  // a variable-length array of bytes.
  BINARY: 43,
  // a multidimensional array which every sub-array can have different sizes but all have the same type.
  ARRAY: 44,
  // one dimensional bool array.
  BOOL_ARRAY: 45,
  // one dimensional int8 array.
  INT8_ARRAY: 46,
  // one dimensional int16 array.
  INT16_ARRAY: 47,
  // one dimensional int32 array.
  INT32_ARRAY: 48,
  // one dimensional int64 array.
  INT64_ARRAY: 49,
  // one dimensional uint8 array.
  UINT8_ARRAY: 50,
  // one dimensional uint16 array.
  UINT16_ARRAY: 51,
  // one dimensional uint32 array.
  UINT32_ARRAY: 52,
  // one dimensional uint64 array.
  UINT64_ARRAY: 53,
  // one dimensional float8 array.
  FLOAT8_ARRAY: 54,
  // one dimensional float16 array.
  FLOAT16_ARRAY: 55,
  // one dimensional bfloat16 array.
  BFLOAT16_ARRAY: 56,
  // one dimensional float32 array.
  FLOAT32_ARRAY: 57,
  // one dimensional float64 array.
  FLOAT64_ARRAY: 58,

  // BOUND id remains at 64
  BOUND: 64,

  isNamedType(id: number) {
    return (
      id === TypeId.NAMED_ENUM ||
      id === TypeId.NAMED_STRUCT ||
      id === TypeId.NAMED_EXT ||
      id === TypeId.NAMED_UNION
    );
  },
  polymorphicType(id: number) {
    return (
      (id >= TypeId.STRUCT && id <= TypeId.COMPATIBLE_STRUCT) ||
      (id >= TypeId.EXT && id <= TypeId.NAMED_EXT)
    );
  },
  structType(id: number) {
    return id >= TypeId.STRUCT && id <= TypeId.COMPATIBLE_STRUCT;
  },
  extType(id: number) {
    return id >= TypeId.EXT && id <= TypeId.NAMED_EXT;
  },
  enumType(id: number) {
    return id >= TypeId.ENUM && id <= TypeId.NAMED_ENUM;
  },
  unionType(id: number) {
    return id >= TypeId.UNION && id <= TypeId.NAMED_UNION;
  },
  userDefinedType(id: number) {
    return id >= TypeId.ENUM && id <= TypeId.NAMED_UNION;
  },
  isUnboundType(id: number) {
    return id === TypeId.ENUM || id === TypeId.STRUCT || id === TypeId.EXT || id === TypeId.UNION;
  },
  isBuiltin(id: number) {
    return !this.userDefinedType(id) && id !== TypeId.UNKNOWN;
  },
  needsUserTypeId(id: number) {
    return (
      id === TypeId.TYPED_ENUM ||
      id === TypeId.TYPED_STRUCT ||
      id === TypeId.TYPED_EXT ||
      id === TypeId.TYPED_UNION
    );
  },
  isCompressedType(typeId: number) {
    switch (typeId) {
      case TypeId.VARINT32:
      case TypeId.VAR_UINT32:
      case TypeId.VARINT64:
      case TypeId.VAR_UINT64:
      case TypeId.TAGGED_INT64:
      case TypeId.TAGGED_UINT64:
        return true;
      default:
        return false;
    }
  },
  /** Returns true for types whose read() is a leaf operation (no recursion possible). */
  isLeafTypeId(typeId: number) {
    // Primitives BOOL(1)..FLOAT64(20), STRING(21)
    if (typeId >= TypeId.BOOL && typeId <= TypeId.STRING) return true;
    // ENUM(25), TYPED_ENUM(26), NAMED_ENUM(27)
    if (typeId >= TypeId.ENUM && typeId <= TypeId.NAMED_ENUM) return true;
    // NONE(38), DURATION(39), TIMESTAMP(40), DATE(41), DECIMAL(42), BINARY(43)
    if (typeId >= TypeId.NONE && typeId <= TypeId.BINARY) return true;
    // Typed arrays BOOL_ARRAY(45)..FLOAT64_ARRAY(58)
    if (typeId >= TypeId.BOOL_ARRAY && typeId <= TypeId.FLOAT64_ARRAY) return true;
    return false;
  },
} as const;

export enum TypeIdentityKind {
  UNBOUND = 0,
  BY_ID = 1,
  BY_NAME = 2,
}

export enum ConfigFlags {
  isCrossLanguageFlag = 1 << 0,
  isOutOfBandFlag = 1 << 1,
  protocolGenMask = 0xc0,
  protocolGenV2 = 0x40,
  xlangV2Header = 0x41,
}

export type CustomSerializer<T> = {
  read: (readContext: ReadContext, result: T) => void;
  write: (writeContext: WriteContext, v: T) => void;
};

// read, write
export type Serializer<T = any> = {
  _initialized?: boolean;
  fixedSize: number;
  /** Whether every successful serializer data read consumes at least one input byte. */
  readDataAlwaysAdvances: boolean;
  getTypeInfo: () => TypeInfo;
  needToWriteRef: () => boolean;
  getTypeId: () => number;
  getUserTypeId: () => number;
  getHash: () => number;
  getTypeMetaBytes?: () => Uint8Array | undefined;

  // for writing
  write: (v: T) => void;
  writeRef: (v: T) => void;
  writeNoRef: (v: T) => void;
  writeRefOrNull: (v: T) => boolean;
  writeTypeInfo: (v: T) => void;

  read: (fromRef: boolean) => T;
  readRef: () => T;
  readRefWithoutTypeInfo: () => T;
  readNoRef: (fromRef: boolean) => T;
  readTypeInfo: () => Serializer | void;
};

export enum RefFlags {
  NullFlag = -3,
  // RefFlag indicates that object is a not-null value.
  // We don't use another byte to indicate REF, so that we can save one byte.
  RefFlag = -2,
  // NotNullValueFlag indicates that the object is a non-null value.
  NotNullValueFlag = -1,
  // RefValueFlag indicates that the object is a referencable and first read.
  RefValueFlag = 0,
}

export const MaxInt32 = 2147483647;
export const MinInt32 = -2147483648;
export const MaxUInt32 = 0xffffffff;
export const MinUInt32 = 0;
export const HalfMaxInt32 = MaxInt32 / 2;
export const HalfMinInt32 = MinInt32 / 2;

export const LATIN1 = 0;
export const UTF8 = 2;
export const UTF16 = 1;
export interface Hps {
  serializeString: (str: string, dist: Uint8Array, offset: number) => number;
}

export enum Mode {
  SchemaConsistent,
  Compatible,
}

export interface Config {
  hps?: Hps;
  ref: boolean;
  useSliceString: boolean;
  maxDepth?: number;
  /**
   * Approximate graph-memory gate for one root deserialization.
   *
   * Mainly gates materialized arrays, maps, sets, structs, and objects. Leaf
   * values are gated by unread input bytes instead, and actual heap use can be
   * higher.
   */
  maxGraphMemoryBytes: number;
  /**
   * Maximum collection elements and map entries in one root read whose bodies
   * are not backed by input bytes. Zero is a strict limit.
   */
  maxUnbackedContainerItems: number;
  maxTypeFields: number;
  maxTypeMetaBytes: number;
  /** Maximum cached remote schemas per logical type; overflow is decoded without caching. */
  maxSchemaVersionsPerType: number;
  /** Average cached remote schemas across logical types, with a global floor of 8192. */
  maxAverageSchemaVersionsPerType: number;
  hooks: {
    afterCodeGenerated?: (code: string) => string;
  };
  compatible?: boolean;
}

export interface WithForyClsInfo {
  structTypeInfo: TypeInfo;
}

export const ForyTypeInfoSymbol = Symbol("foryTypeInfo");
