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

namespace Apache.Fory;

public enum TypeId : uint
{
    Unknown = 0,
    Bool = 1,
    Int8 = 2,
    Int16 = 3,
    Int32 = 4,
    VarInt32 = 5,
    Int64 = 6,
    VarInt64 = 7,
    TaggedInt64 = 8,
    UInt8 = 9,
    UInt16 = 10,
    UInt32 = 11,
    VarUInt32 = 12,
    UInt64 = 13,
    VarUInt64 = 14,
    TaggedUInt64 = 15,
    Float8 = 16,
    Float16 = 17,
    BFloat16 = 18,
    Float32 = 19,
    Float64 = 20,
    String = 21,
    List = 22,
    Set = 23,
    Map = 24,
    Enum = 25,
    TypedEnum = 26,
    NamedEnum = 27,
    Struct = 28,
    TypedStruct = 29,
    NamedStruct = 30,
    CompatibleStruct = 31,
    Ext = 32,
    TypedExt = 33,
    NamedExt = 34,
    Union = 35,
    TypedUnion = 36,
    NamedUnion = 37,
    None = 38,
    Duration = 39,
    Timestamp = 40,
    Date = 41,
    Decimal = 42,
    Binary = 43,
    Array = 44,
    BoolArray = 45,
    Int8Array = 46,
    Int16Array = 47,
    Int32Array = 48,
    Int64Array = 49,
    UInt8Array = 50,
    UInt16Array = 51,
    UInt32Array = 52,
    UInt64Array = 53,
    Float8Array = 54,
    Float16Array = 55,
    BFloat16Array = 56,
    Float32Array = 57,
    Float64Array = 58,
}
