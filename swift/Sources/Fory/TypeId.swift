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

import Foundation

public enum TypeId: UInt32, CaseIterable, Sendable {
    case unknown = 0
    case bool = 1
    case int8 = 2
    case int16 = 3
    case int32 = 4
    case varint32 = 5
    case int64 = 6
    case varint64 = 7
    case taggedInt64 = 8
    case uint8 = 9
    case uint16 = 10
    case uint32 = 11
    case varUInt32 = 12
    case uint64 = 13
    case varUInt64 = 14
    case taggedUInt64 = 15
    case float8 = 16
    case float16 = 17
    case bfloat16 = 18
    case float32 = 19
    case float64 = 20
    case string = 21
    case list = 22
    case set = 23
    case map = 24
    case enumType = 25
    case typedEnum = 26
    case namedEnum = 27
    case structType = 28
    case typedStruct = 29
    case namedStruct = 30
    case compatibleStruct = 31
    case ext = 32
    case typedExt = 33
    case namedExt = 34
    case union = 35
    case typedUnion = 36
    case namedUnion = 37
    case none = 38
    case duration = 39
    case timestamp = 40
    case date = 41
    case decimal = 42
    case binary = 43
    case array = 44
    case boolArray = 45
    case int8Array = 46
    case int16Array = 47
    case int32Array = 48
    case int64Array = 49
    case uint8Array = 50
    case uint16Array = 51
    case uint32Array = 52
    case uint64Array = 53
    case float8Array = 54
    case float16Array = 55
    case bfloat16Array = 56
    case float32Array = 57
    case float64Array = 58

    @inlinable
    public var isUserTypeKind: Bool {
        switch self {
        case .enumType,
            .typedEnum,
            .namedEnum,
            .structType,
            .typedStruct,
            .namedStruct,
            .compatibleStruct,
            .ext,
            .typedExt,
            .namedExt,
            .union,
            .typedUnion,
            .namedUnion:
            return true
        default:
            return false
        }
    }

    public static func needsTypeInfoForField(_ typeId: TypeId) -> Bool {
        switch typeId {
        case .structType,
            .typedStruct,
            .namedStruct,
            .compatibleStruct,
            .ext,
            .typedExt,
            .namedExt,
            .unknown:
            return true
        default:
            return false
        }
    }

    @inline(__always)
    internal var readDataAlwaysAdvances: Bool {
        switch self {
        case .unknown,
            .structType,
            .typedStruct,
            .namedStruct,
            .compatibleStruct,
            .ext,
            .typedExt,
            .namedExt,
            .none:
            return false
        default:
            return true
        }
    }

    internal var denseArrayElementTypeID: TypeId? {
        switch self {
        case .boolArray:
            return .bool
        case .int8Array:
            return .int8
        case .int16Array:
            return .int16
        case .int32Array:
            return .int32
        case .int64Array:
            return .int64
        case .uint8Array:
            return .uint8
        case .uint16Array:
            return .uint16
        case .uint32Array:
            return .uint32
        case .uint64Array:
            return .uint64
        case .float16Array:
            return .float16
        case .bfloat16Array:
            return .bfloat16
        case .float32Array:
            return .float32
        case .float64Array:
            return .float64
        default:
            return nil
        }
    }

    internal static func listElementTypeID(
        _ listElementTypeID: UInt32,
        matchesDenseArrayTypeID arrayTypeID: UInt32
    ) -> Bool {
        guard
            let listElementType = TypeId(rawValue: listElementTypeID),
            let arrayElementType = TypeId(rawValue: arrayTypeID)?.denseArrayElementTypeID
        else {
            return false
        }
        if listElementType == arrayElementType {
            return true
        }
        guard let listDomain = listElementType.compatibleIntegerEncodingDomain else {
            return false
        }
        return listDomain == arrayElementType.compatibleIntegerEncodingDomain
    }

    private var compatibleIntegerEncodingDomain: UInt8? {
        switch self {
        case .int32, .varint32:
            return 1
        case .int64, .varint64, .taggedInt64:
            return 2
        case .uint32, .varUInt32:
            return 3
        case .uint64, .varUInt64, .taggedUInt64:
            return 4
        default:
            return nil
        }
    }

    /// Strips registration identity from a serializer's static TypeId for TypeMeta field metadata.
    @inlinable
    public static func compatibleFieldTypeID<S: Serializer>(for type: S.Type) -> TypeId {
        switch S.staticTypeId {
        case .structType, .typedStruct, .namedStruct, .compatibleStruct:
            if let structural = type as? any StructSerializer.Type, !structural.foryEvolving {
                return .structType
            }
            return .compatibleStruct
        case .enumType, .typedEnum, .namedEnum:
            return .enumType
        case .ext, .typedExt, .namedExt:
            return .ext
        case .union, .typedUnion, .namedUnion:
            return .union
        default:
            return S.staticTypeId
        }
    }
}
