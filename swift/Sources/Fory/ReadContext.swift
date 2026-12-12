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

private let typeMetaSizeMask = 0xFF

@usableFromInline
@inline(never)
internal func invalidReadDepth(_ maxDepth: Int) throws -> Never {
    throw ForyError.invalidData("configured maxDepth \(maxDepth) is negative")
}

@usableFromInline
@inline(never)
internal func readDepthExceeded(_ depth: Int, maxDepth: Int) throws -> Never {
    throw ForyError.invalidData(
        "value nesting depth \(depth) exceeds configured maxDepth \(maxDepth)")
}

public final class ReadContext {
    public let buffer: ByteBuffer
    let typeResolver: TypeResolver
    public let trackRef: Bool
    public let compatible: Bool
    public let checkClassVersion: Bool
    public let maxDepth: Int
    public let refReader: RefReader
    private let compatibleTypeDefEntries = ReusableArray<CheckedTypeMeta?>(defaultValue: nil, reserve: 2)
    private let metaStrings = ReusableArray<MetaString?>(defaultValue: nil, reserve: 16)
    @usableFromInline
    internal var readDepth = 0

    private var typeInfoStack = UInt64Map<TypeInfo>(initialCapacity: 8)
    private var typeInfoScopeStack: [(typeKey: UInt64, previousTypeInfo: TypeInfo?)] = []
    private var lastTypeInfo = TypeInfo.uncached
    private let config: Config
    var remainingGraphMemoryBytes = 0
    var remainingUnbackedContainerItems = 0

    init(
        buffer: ByteBuffer,
        typeResolver: TypeResolver,
        config: Config
    ) {
        self.buffer = buffer
        self.typeResolver = typeResolver
        self.trackRef = config.trackRef
        self.compatible = config.compatible
        self.checkClassVersion = config.checkClassVersion
        self.maxDepth = config.maxDepth
        self.config = config
        self.refReader = RefReader()
    }

    @inline(__always)
    public func reserveGraphMemory(_ bytes: Int) throws {
        if _slowPath(bytes < 0) {
            try throwGraphMemoryOverflow()
        }
        if _slowPath(bytes > remainingGraphMemoryBytes) {
            try throwGraphMemoryExceeded(bytes: bytes)
        }
        remainingGraphMemoryBytes -= bytes
    }

    @usableFromInline
    @inline(__always)
    internal func reserveUnbackedContainerItems(_ items: Int) throws {
        if _slowPath(items > remainingUnbackedContainerItems) {
            try throwUnbackedContainerItemsExceeded(items: items)
        }
        remainingUnbackedContainerItems -= items
    }

    @inline(never)
    private func throwUnbackedContainerItemsExceeded(items: Int) throws -> Never {
        throw ForyError.invalidData(
            "container read work request \(items) items exceeds maxUnbackedContainerItems "
                + "remaining budget \(remainingUnbackedContainerItems) items"
        )
    }

    @inline(never)
    private func throwGraphMemoryOverflow() throws -> Never {
        throw ForyError.invalidData("graph memory estimate overflows")
    }

    @inline(never)
    private func throwGraphMemoryExceeded(bytes: Int) throws -> Never {
        let message =
            "estimated graph memory request \(bytes) bytes exceeds maxGraphMemoryBytes "
            + "remaining budget \(remainingGraphMemoryBytes) bytes"
        throw ForyError.invalidData(message)
    }

    @inlinable
    @inline(__always)
    internal func enterReadDepth() throws {
        if maxDepth < 0 {
            try invalidReadDepth(maxDepth)
        }
        let nextDepth = readDepth + 1
        if nextDepth > maxDepth {
            try readDepthExceeded(nextDepth, maxDepth: maxDepth)
        }
        readDepth = nextDepth
    }

    @inlinable
    @inline(__always)
    internal func leaveReadDepth() {
        if readDepth > 0 {
            readDepth -= 1
        }
    }

    @usableFromInline
    @inline(__always)
    internal func ensureCollectionLength(_ length: Int, label: String) throws {
        if length < 0 {
            throw invalidCollectionLength(label: label)
        }
    }

    @usableFromInline
    @inline(__always)
    internal func ensureRemainingBytes(_ byteCount: Int, label: String) throws {
        if byteCount < 0 {
            throw invalidRemainingByteCount(label: label)
        }
        let remainingBytes = buffer.remaining
        if byteCount > remainingBytes {
            throw insufficientRemainingBytes(
                byteCount,
                remaining: remainingBytes,
                label: label
            )
        }
    }

    @usableFromInline
    @inline(never)
    internal func invalidCollectionLength(label: String) -> ForyError {
        ForyError.invalidData("\(label) length is negative")
    }

    @usableFromInline
    @inline(never)
    internal func invalidRemainingByteCount(label: String) -> ForyError {
        ForyError.invalidData("\(label) size is negative")
    }

    @usableFromInline
    @inline(never)
    internal func insufficientRemainingBytes(
        _ byteCount: Int,
        remaining: Int,
        label: String
    ) -> ForyError {
        ForyError.invalidData(
            "\(label) requires \(byteCount) bytes but only \(remaining) remain in buffer"
        )
    }

    @inline(__always)
    func typeInfo<T: Serializer>(for type: T.Type) throws -> TypeInfo {
        let typeID = ObjectIdentifier(type)
        if lastTypeInfo.serializerTypeID == typeID {
            return lastTypeInfo
        }
        let info = try typeResolver.resolveStaticTypeInfo(for: type)
        lastTypeInfo = info
        return info
    }

    @inline(__always)
    func readStaticTypeInfo(_ typeID: TypeId) throws -> TypeInfo? {
        let rawTypeID = UInt32(try buffer.readUInt8())
        guard let actualTypeID = TypeId(rawValue: rawTypeID) else {
            throw unknownStaticTypeID(rawTypeID)
        }
        if actualTypeID != typeID {
            throw staticTypeMismatch(expected: typeID.rawValue, actual: rawTypeID)
        }
        return nil
    }

    func readTypeInfo() throws -> TypeInfo {
        let rawTypeID = UInt32(try buffer.readUInt8())
        guard let wireTypeID = TypeId(rawValue: rawTypeID) else {
            throw ForyError.invalidData("unknown dynamic type id \(rawTypeID)")
        }

        switch wireTypeID {
        case .compatibleStruct:
            return try readDynamicCompatibleTypeInfo()
        case .namedEnum, .namedStruct, .namedExt, .namedUnion:
            if compatible {
                return try readDynamicCompatibleTypeInfo()
            }
            let namespace = try readMetaString(
                context: self,
                decoder: .namespace,
                encodings: namespaceMetaStringEncodings
            )
            let typeName = try readMetaString(
                context: self,
                decoder: .typeName,
                encodings: typeNameMetaStringEncodings
            )
            return try typeResolver.requireTypeInfo(namespace: namespace.value, typeName: typeName.value)
        case .typedEnum, .typedStruct, .typedExt, .typedUnion:
            let userTypeID = try buffer.readVarUInt32()
            return try typeResolver.requireTypeInfo(userTypeID: userTypeID)
        case .enumType, .structType, .ext, .union:
            throw ForyError.typeNotRegistered(
                "cannot dynamically deserialize UNBOUND type \(wireTypeID) without a declared target type"
            )
        default:
            return typeResolver.builtinTypeInfo(for: wireTypeID)
        }
    }

    func readSkipTypeInfo() throws -> TypeInfo {
        let rawTypeID = UInt32(try buffer.readUInt8())
        guard let wireTypeID = TypeId(rawValue: rawTypeID) else {
            throw ForyError.invalidData("unknown skipped type id \(rawTypeID)")
        }

        switch wireTypeID {
        case .compatibleStruct:
            return try readSkipCompatibleTypeInfo(wireTypeID: .compatibleStruct)
        case .namedEnum, .namedStruct, .namedExt, .namedUnion:
            if compatible {
                return try readSkipCompatibleTypeInfo(wireTypeID: wireTypeID)
            }
            let namespace = try readMetaString(
                context: self,
                decoder: .namespace,
                encodings: namespaceMetaStringEncodings
            )
            let typeName = try readMetaString(
                context: self,
                decoder: .typeName,
                encodings: typeNameMetaStringEncodings
            )
            if let registered = try? typeResolver.requireTypeInfo(
                namespace: namespace.value, typeName: typeName.value)
            {
                return registered
            }
            if wireTypeID == .namedEnum {
                return TypeInfo.skippedEnum()
            }
            if wireTypeID == .namedUnion {
                return TypeInfo.skippedUnion()
            }
            throw ForyError.typeNotRegistered("namespace=\(namespace.value), type=\(typeName.value)")
        case .typedEnum, .typedStruct, .typedExt, .typedUnion:
            let userTypeID = try buffer.readVarUInt32()
            if let registered = try? typeResolver.requireTypeInfo(userTypeID: userTypeID) {
                return registered
            }
            if wireTypeID == .typedEnum {
                return TypeInfo.skippedEnum()
            }
            if wireTypeID == .typedUnion {
                return TypeInfo.skippedUnion()
            }
            throw ForyError.typeNotRegistered("user_type_id=\(userTypeID)")
        case .enumType:
            return TypeInfo.skippedEnum()
        case .union:
            return TypeInfo.skippedUnion()
        case .structType, .ext:
            throw ForyError.typeNotRegistered(
                "cannot skip UNBOUND non-evolving type \(wireTypeID) without field metadata"
            )
        default:
            return typeResolver.builtinTypeInfo(for: wireTypeID)
        }
    }

    func readTypeInfo<T: Serializer>(for type: T.Type) throws -> TypeInfo? {
        let rawTypeID = UInt32(try buffer.readUInt8())
        guard let typeID = TypeId(rawValue: rawTypeID) else {
            throw ForyError.invalidData("unknown type id \(rawTypeID)")
        }

        guard T.staticTypeId.isUserTypeKind else {
            if typeID != T.staticTypeId {
                throw ForyError.typeMismatch(expected: T.staticTypeId.rawValue, actual: rawTypeID)
            }
            return nil
        }

        let localTypeInfo = try typeInfo(for: type)
        let expectedWireTypeID = localTypeInfo.wireTypeID(compatible: compatible)
        if typeID != expectedWireTypeID
            && !isAllowedWireTypeID(
                typeID,
                declaredTypeID: localTypeInfo.typeID,
                compatible: compatible,
                evolving: localTypeInfo.evolving
            )
        {
            throw ForyError.typeMismatch(expected: expectedWireTypeID.rawValue, actual: rawTypeID)
        }

        switch typeID {
        case .compatibleStruct:
            return try readCompatibleTypeInfoIfNeeded(
                for: localTypeInfo,
                wireTypeID: .compatibleStruct
            )
        case .namedEnum, .namedStruct, .namedExt, .namedUnion:
            if compatible {
                // Identity-only NAMED_* TypeMeta carries zero fields on the wire; always use readData.
                _ = try readCompatibleTypeInfoIfNeeded(
                    for: localTypeInfo,
                    wireTypeID: typeID
                )
                return nil
            } else {
                let namespace = try readMetaString(
                    context: self,
                    decoder: .namespace,
                    encodings: namespaceMetaStringEncodings
                )
                let typeName = try readMetaString(
                    context: self,
                    decoder: .typeName,
                    encodings: typeNameMetaStringEncodings
                )
                if localTypeInfo.isRegistered {
                    guard localTypeInfo.identityKind == .byName else {
                        throw ForyError.invalidData(
                            "received name-registered type info for id-registered local type")
                    }
                    if namespace.value != localTypeInfo.namespace.value
                        || typeName.value != localTypeInfo.typeName.value
                    {
                        let expectedTypeName = "\(localTypeInfo.namespace.value)::\(localTypeInfo.typeName.value)"
                        let actualTypeName = "\(namespace.value)::\(typeName.value)"
                        throw ForyError.invalidData(
                            "type name mismatch: expected \(expectedTypeName), got \(actualTypeName)"
                        )
                    }
                }
            }
        case .typedEnum, .typedStruct, .typedExt, .typedUnion:
            let remoteUserTypeID = try buffer.readVarUInt32()
            if localTypeInfo.isRegistered {
                guard localTypeInfo.identityKind == .byID,
                    let localUserTypeID = localTypeInfo.userTypeID
                else {
                    throw ForyError.invalidData(
                        "received id-registered type info for name-registered local type")
                }
                if remoteUserTypeID != localUserTypeID {
                    throw ForyError.typeMismatch(expected: localUserTypeID, actual: remoteUserTypeID)
                }
            }
        default:
            // UNBOUND non-evolving user types (.enumType, .structType, .ext, .union) carry no identity bytes.
            break
        }
        return nil
    }

    @inline(__always)
    private func readCompatibleTypeInfoIfNeeded(
        for localTypeInfo: TypeInfo,
        wireTypeID: TypeId
    ) throws -> TypeInfo? {
        let buffer = self.buffer
        let compatibleTypeDefEntries = self.compatibleTypeDefEntries
        if !checkClassVersion,
            compatibleTypeDefEntries.isEmpty,
            !localTypeInfo.typeDefHasUserTypeFields
        {
            let indexMarker = try buffer.readVarUInt32()
            if indexMarker == 0 {
                let headerStart = buffer.getCursor()
                let header = try buffer.readUInt64()
                let headerHash = typeMetaHashFromHeader(header)
                var bodySize = Int(header & UInt64(typeMetaSizeMask))
                if bodySize == typeMetaSizeMask {
                    bodySize += Int(try buffer.readVarUInt32())
                }
                if headerHash == localTypeInfo.typeDefHeaderHashRaw,
                    let localChecked = localTypeInfo.checkedTypeMeta
                {
                    // The declared local type owns this protocol-defined 52-bit hash, so this is a
                    // local-schema hit rather than a remote cache publish. Keep it allocation-free:
                    // skip the body, add the local checked entry to the per-read table, and do not parse/hash.
                    try buffer.skip(bodySize)
                    compatibleTypeDefEntries.pushIfDifferent(localChecked)
                    return nil
                }
                if headerHash == localTypeInfo.lastRemoteHeaderHash,
                    let lastChecked = localTypeInfo.lastRemoteChecked,
                    let lastAdapted = localTypeInfo.lastRemoteAdapted
                {
                    try buffer.skip(bodySize)
                    compatibleTypeDefEntries.pushIfDifferent(lastChecked)
                    return lastAdapted === localTypeInfo ? nil : lastAdapted
                }
                return try readCompatibleTypeInfoMissIfNeeded(
                    headerStart: headerStart,
                    headerHash: headerHash,
                    bodySize: bodySize,
                    for: localTypeInfo,
                    wireTypeID: wireTypeID
                )
            }
            let adapted = try readCompatibleTypeInfo(
                afterMarker: indexMarker,
                for: localTypeInfo,
                wireTypeID: wireTypeID)
            return adapted === localTypeInfo ? nil : adapted
        }
        return try readCompatibleTypeInfo(
            for: localTypeInfo,
            wireTypeID: wireTypeID
        )
    }

    @inline(never)
    private func readCompatibleTypeInfoMissIfNeeded(
        headerStart: Int,
        headerHash: UInt64,
        bodySize: Int,
        for localTypeInfo: TypeInfo,
        wireTypeID: TypeId
    ) throws -> TypeInfo? {
        if let cached = typeResolver.getCheckedTypeMeta(forHeaderHash: headerHash) {
            try buffer.skip(bodySize)
            compatibleTypeDefEntries.pushIfDifferent(cached)
            let adapted: TypeInfo
            if let existing = cached.adaptedTypeInfo(for: localTypeInfo.serializerTypeID) {
                adapted = existing
                localTypeInfo.recordLastRemoteAdaptation(
                    headerHash: headerHash,
                    checked: cached,
                    adapted: adapted
                )
            } else {
                adapted = try resolveCheckedTypeMeta(
                    cached,
                    for: localTypeInfo,
                    wireTypeID: wireTypeID
                )
            }
            return adapted === localTypeInfo ? nil : adapted
        }
        let (entry, adapted) = try readTypeInfoBody(
            start: headerStart,
            headerHash: headerHash,
            for: localTypeInfo,
            wireTypeID: wireTypeID)
        compatibleTypeDefEntries.pushIfDifferent(entry)
        return adapted === localTypeInfo ? nil : adapted
    }
}

extension ReadContext {
    private func readDynamicCompatibleTypeInfo() throws -> TypeInfo {
        let indexMarker = try buffer.readVarUInt32()
        return try readDynamicCompatibleTypeInfo(afterMarker: indexMarker)
    }

    private func readDynamicCompatibleTypeInfo(afterMarker indexMarker: UInt32) throws -> TypeInfo {
        let buffer = self.buffer
        let compatibleTypeDefEntries = self.compatibleTypeDefEntries
        let isRef = (indexMarker & 1) == 1
        let index = Int(indexMarker >> 1)
        if isRef {
            guard let entry = compatibleTypeDefEntries.get(index) else {
                throw ForyError.invalidData("unknown compatible type definition ref index \(index)")
            }
            return try resolveDynamicOwner(for: entry)
        }

        let typeMetaStart = buffer.getCursor()
        let header = try buffer.readUInt64()
        let headerHash = typeMetaHashFromHeader(header)
        var bodySize = Int(header & UInt64(typeMetaSizeMask))
        if bodySize == typeMetaSizeMask {
            bodySize += Int(try buffer.readVarUInt32())
        }
        if let cached = typeResolver.getCheckedTypeMeta(forHeaderHash: headerHash) {
            try buffer.skip(bodySize)
            compatibleTypeDefEntries.push(cached)
            return try resolveDynamicOwner(for: cached)
        }

        let (entry, adapted) = try readDynamicTypeInfoBody(
            start: typeMetaStart,
            headerHash: headerHash
        )
        compatibleTypeDefEntries.push(entry)
        return adapted
    }

    private func readSkipCompatibleTypeInfo(wireTypeID: TypeId) throws -> TypeInfo {
        let buffer = self.buffer
        let compatibleTypeDefEntries = self.compatibleTypeDefEntries
        let indexMarker = try buffer.readVarUInt32()
        let isRef = (indexMarker & 1) == 1
        let index = Int(indexMarker >> 1)
        if isRef {
            guard let entry = compatibleTypeDefEntries.get(index) else {
                throw ForyError.invalidData("unknown compatible type definition ref index \(index)")
            }
            return try resolveSkippedTypeInfo(for: entry, wireTypeID: wireTypeID)
        }

        let typeMetaStart = buffer.getCursor()
        let header = try buffer.readUInt64()
        let headerHash = typeMetaHashFromHeader(header)
        var bodySize = Int(header & UInt64(typeMetaSizeMask))
        if bodySize == typeMetaSizeMask {
            bodySize += Int(try buffer.readVarUInt32())
        }
        if let cached = typeResolver.getCheckedTypeMeta(forHeaderHash: headerHash) {
            try buffer.skip(bodySize)
            compatibleTypeDefEntries.push(cached)
            return try resolveSkippedTypeInfo(for: cached, wireTypeID: wireTypeID)
        }

        let (entry, resolved) = try readSkipTypeInfoBody(
            start: typeMetaStart,
            headerHash: headerHash,
            wireTypeID: wireTypeID
        )
        compatibleTypeDefEntries.push(entry)
        return resolved
    }

    @inline(__always)
    private func resolveDynamicOwner(for entry: CheckedTypeMeta) throws -> TypeInfo {
        guard let owner = entry.owner else {
            throw missingDynamicCompatibleOwner(entry.wireTypeMeta)
        }
        if let adapted = entry.adaptedTypeInfo(for: owner.serializerTypeID) {
            return adapted
        }
        return try resolveDynamicOwnerSlow(entry, owner: owner)
    }

    @inline(never)
    private func resolveDynamicOwnerSlow(
        _ entry: CheckedTypeMeta,
        owner: TypeInfo
    ) throws -> TypeInfo {
        let adapted = try typeResolver.adaptWireTypeMeta(entry.wireTypeMeta, for: owner)
        typeResolver.tryCacheTargetAdaptation(
            entry,
            targetTypeInfo: owner,
            adaptedTypeInfo: adapted,
            config: config
        )
        return adapted
    }

    @inline(never)
    private func missingDynamicCompatibleOwner(_ wireTypeMeta: TypeMeta) -> ForyError {
        switch wireTypeMeta.identityKind {
        case .unbound:
            return ForyError.typeNotRegistered(
                "cannot dynamically deserialize UNBOUND type without a declared target type")
        case .byName:
            return ForyError.typeNotRegistered(
                "namespace=\(wireTypeMeta.namespace.value), type=\(wireTypeMeta.typeName.value)")
        case .byID:
            return ForyError.typeNotRegistered("user_type_id=\(wireTypeMeta.userTypeID ?? 0)")
        }
    }

    @inline(never)
    private func resolveSkippedTypeInfo(
        for entry: CheckedTypeMeta,
        wireTypeID: TypeId
    ) throws -> TypeInfo {
        if let owner = entry.owner {
            if let adapted = entry.adaptedTypeInfo(for: owner.serializerTypeID) {
                return adapted
            }
            return try resolveDynamicOwnerSlow(entry, owner: owner)
        }
        if wireTypeID == .compatibleStruct {
            let skipKey = ObjectIdentifier(SkippedUnknownStruct.self)
            if let cachedSkip = entry.adaptedTypeInfo(for: skipKey) {
                return cachedSkip
            }
            let skipped = TypeInfo.skippedStruct(wireTypeMeta: entry.wireTypeMeta)
            entry.storeAdapted(skipped, for: skipKey)
            return skipped
        }
        if wireTypeID == .namedEnum {
            return TypeInfo.skippedEnum()
        }
        if wireTypeID == .namedUnion {
            return TypeInfo.skippedUnion()
        }
        throw missingDynamicCompatibleOwner(entry.wireTypeMeta)
    }

    @inline(never)
    private func readCompatibleTypeInfo(
        afterMarker indexMarker: UInt32,
        for localTypeInfo: TypeInfo,
        wireTypeID: TypeId
    ) throws -> TypeInfo {
        let buffer = self.buffer
        let compatibleTypeDefEntries = self.compatibleTypeDefEntries
        let isRef = (indexMarker & 1) == 1
        let index = Int(indexMarker >> 1)
        if isRef {
            guard let entry = compatibleTypeDefEntries.get(index) else {
                throw ForyError.invalidData("unknown compatible type definition ref index \(index)")
            }
            if let adapted = entry.adaptedTypeInfo(for: localTypeInfo.serializerTypeID) {
                return adapted
            }
            return try resolveCheckedTypeMeta(
                entry,
                for: localTypeInfo,
                wireTypeID: wireTypeID
            )
        }

        let typeMetaStart = buffer.getCursor()
        let header = try buffer.readUInt64()
        let headerHash = typeMetaHashFromHeader(header)
        var bodySize = Int(header & UInt64(typeMetaSizeMask))
        if bodySize == typeMetaSizeMask {
            bodySize += Int(try buffer.readVarUInt32())
        }
        if headerHash == localTypeInfo.typeDefHeaderHashRaw,
            let localChecked = localTypeInfo.checkedTypeMeta
        {
            // A nonempty per-root TypeDef table still uses the expected local 52-bit identity.
            // The current frame's low bits own only its body length and bounded skip.
            try buffer.skip(bodySize)
            compatibleTypeDefEntries.pushIfDifferent(localChecked)
            return localTypeInfo
        }
        if headerHash == localTypeInfo.lastRemoteHeaderHash,
            let lastChecked = localTypeInfo.lastRemoteChecked,
            let lastAdapted = localTypeInfo.lastRemoteAdapted
        {
            try buffer.skip(bodySize)
            compatibleTypeDefEntries.pushIfDifferent(lastChecked)
            return lastAdapted
        }
        if let cached = typeResolver.getCheckedTypeMeta(forHeaderHash: headerHash) {
            try buffer.skip(bodySize)
            compatibleTypeDefEntries.pushIfDifferent(cached)
            if let adapted = cached.adaptedTypeInfo(for: localTypeInfo.serializerTypeID) {
                localTypeInfo.recordLastRemoteAdaptation(
                    headerHash: headerHash,
                    checked: cached,
                    adapted: adapted
                )
                return adapted
            }
            return try resolveCheckedTypeMeta(
                cached,
                for: localTypeInfo,
                wireTypeID: wireTypeID
            )
        }

        let (entry, adapted) = try readTypeInfoBody(
            start: typeMetaStart,
            headerHash: headerHash,
            for: localTypeInfo,
            wireTypeID: wireTypeID)
        compatibleTypeDefEntries.pushIfDifferent(entry)
        return adapted
    }

    @inline(__always)
    private func readCompatibleTypeInfo(
        for localTypeInfo: TypeInfo,
        wireTypeID: TypeId
    ) throws -> TypeInfo {
        let buffer = self.buffer
        let compatibleTypeDefEntries = self.compatibleTypeDefEntries
        if compatibleTypeDefEntries.isEmpty {
            let indexMarker = try buffer.readVarUInt32()
            if indexMarker != 0 {
                return try readCompatibleTypeInfo(
                    afterMarker: indexMarker,
                    for: localTypeInfo,
                    wireTypeID: wireTypeID)
            } else {
                let headerStart = buffer.getCursor()
                let header = try buffer.readUInt64()
                let headerHash = typeMetaHashFromHeader(header)
                var bodySize = Int(header & UInt64(typeMetaSizeMask))
                if bodySize == typeMetaSizeMask {
                    bodySize += Int(try buffer.readVarUInt32())
                }

                if headerHash == localTypeInfo.typeDefHeaderHashRaw,
                    let localChecked = localTypeInfo.checkedTypeMeta
                {
                    try buffer.skip(bodySize)
                    compatibleTypeDefEntries.pushIfDifferent(localChecked)
                    return localTypeInfo
                }

                if headerHash == localTypeInfo.lastRemoteHeaderHash,
                    let lastChecked = localTypeInfo.lastRemoteChecked,
                    let lastAdapted = localTypeInfo.lastRemoteAdapted
                {
                    try buffer.skip(bodySize)
                    compatibleTypeDefEntries.pushIfDifferent(lastChecked)
                    return lastAdapted
                }

                return try readCompatibleTypeInfoMiss(
                    headerStart: headerStart,
                    headerHash: headerHash,
                    bodySize: bodySize,
                    for: localTypeInfo,
                    wireTypeID: wireTypeID
                )
            }
        }
        let indexMarker = try buffer.readVarUInt32()
        return try readCompatibleTypeInfo(
            afterMarker: indexMarker,
            for: localTypeInfo,
            wireTypeID: wireTypeID)
    }

    @inline(never)
    private func readCompatibleTypeInfoMiss(
        headerStart: Int,
        headerHash: UInt64,
        bodySize: Int,
        for localTypeInfo: TypeInfo,
        wireTypeID: TypeId
    ) throws -> TypeInfo {
        if let cached = typeResolver.getCheckedTypeMeta(forHeaderHash: headerHash) {
            try buffer.skip(bodySize)
            compatibleTypeDefEntries.pushIfDifferent(cached)
            if let adapted = cached.adaptedTypeInfo(for: localTypeInfo.serializerTypeID) {
                localTypeInfo.recordLastRemoteAdaptation(
                    headerHash: headerHash,
                    checked: cached,
                    adapted: adapted
                )
                return adapted
            }
            return try resolveCheckedTypeMeta(
                cached,
                for: localTypeInfo,
                wireTypeID: wireTypeID
            )
        }
        let (entry, adapted) = try readTypeInfoBody(
            start: headerStart,
            headerHash: headerHash,
            for: localTypeInfo,
            wireTypeID: wireTypeID)
        compatibleTypeDefEntries.pushIfDifferent(entry)
        return adapted
    }

    @inline(never)
    private func resolveCheckedTypeMeta(
        _ entry: CheckedTypeMeta,
        for localTypeInfo: TypeInfo,
        wireTypeID: TypeId
    ) throws -> TypeInfo {
        try validateCompatibleTypeMeta(
            entry.wireTypeMeta,
            for: localTypeInfo,
            wireTypeID: wireTypeID
        )
        let adapted = try typeResolver.adaptWireTypeMeta(entry.wireTypeMeta, for: localTypeInfo)
        typeResolver.tryCacheTargetAdaptation(
            entry,
            targetTypeInfo: localTypeInfo,
            adaptedTypeInfo: adapted,
            config: config
        )
        return adapted
    }

    @inline(never)
    private func readDynamicTypeInfoBody(
        start: Int,
        headerHash: UInt64
    ) throws -> (CheckedTypeMeta, TypeInfo) {
        buffer.setCursor(start)
        let decoded = try TypeMeta.decode(
            buffer,
            maxTypeFields: config.maxTypeFields,
            maxTypeMetaBytes: config.maxTypeMetaBytes)
        let owner = try typeResolver.requireTypeInfo(for: decoded)
        if let localHeaderHash = owner.typeDefHeaderHash,
            localHeaderHash == headerHash,
            let localChecked = owner.checkedTypeMeta
        {
            typeResolver.storeLocalCheckedTypeMeta(localChecked, forHeaderHash: headerHash)
            return (localChecked, owner)
        }
        let adapted = try typeResolver.adaptWireTypeMeta(decoded, for: owner)
        let entry = typeResolver.storeRemoteCheckedTypeMeta(
            decoded,
            owner: owner,
            targetTypeInfo: owner,
            adaptedTypeInfo: adapted,
            config: config
        )
        return (entry, adapted)
    }

    @inline(never)
    private func readSkipTypeInfoBody(
        start: Int,
        headerHash: UInt64,
        wireTypeID: TypeId
    ) throws -> (CheckedTypeMeta, TypeInfo) {
        buffer.setCursor(start)
        let decoded = try TypeMeta.decode(
            buffer,
            maxTypeFields: config.maxTypeFields,
            maxTypeMetaBytes: config.maxTypeMetaBytes)
        if let owner = typeResolver.tryLookupRegisteredTypeInfo(for: decoded) {
            if let localHeaderHash = owner.typeDefHeaderHash,
                localHeaderHash == headerHash,
                let localChecked = owner.checkedTypeMeta
            {
                typeResolver.storeLocalCheckedTypeMeta(localChecked, forHeaderHash: headerHash)
                return (localChecked, owner)
            }
            let adapted = try typeResolver.adaptWireTypeMeta(decoded, for: owner)
            let entry = typeResolver.storeRemoteCheckedTypeMeta(
                decoded,
                owner: owner,
                targetTypeInfo: owner,
                adaptedTypeInfo: adapted,
                config: config
            )
            return (entry, adapted)
        }
        let entry = typeResolver.storeRemoteCheckedTypeMeta(
            decoded,
            owner: nil,
            targetTypeInfo: nil,
            adaptedTypeInfo: nil,
            config: config
        )
        let skipped = try resolveSkippedTypeInfo(for: entry, wireTypeID: wireTypeID)
        return (entry, skipped)
    }

    @inline(never)
    private func readTypeInfoBody(
        start: Int,
        headerHash: UInt64,
        for localTypeInfo: TypeInfo,
        wireTypeID: TypeId
    ) throws -> (CheckedTypeMeta, TypeInfo) {
        buffer.setCursor(start)
        let decoded = try TypeMeta.decode(
            buffer,
            maxTypeFields: config.maxTypeFields,
            maxTypeMetaBytes: config.maxTypeMetaBytes)
        try validateCompatibleTypeMeta(decoded, for: localTypeInfo, wireTypeID: wireTypeID)
        if let localHeaderHash = localTypeInfo.typeDefHeaderHash,
            localHeaderHash == headerHash,
            let localChecked = localTypeInfo.checkedTypeMeta
        {
            return (localChecked, localTypeInfo)
        }
        let owner = typeResolver.tryLookupRegisteredTypeInfo(for: decoded)
        let adapted = try typeResolver.adaptWireTypeMeta(decoded, for: localTypeInfo)
        let entry = typeResolver.storeRemoteCheckedTypeMeta(
            decoded,
            owner: owner,
            targetTypeInfo: localTypeInfo,
            adaptedTypeInfo: adapted,
            config: config
        )
        return (entry, adapted)
    }

    @inline(never)
    private func validateCompatibleTypeMeta(
        _ remoteTypeMeta: TypeMeta,
        for localTypeInfo: TypeInfo,
        wireTypeID: TypeId
    ) throws {
        if let localTypeMeta = localTypeInfo.typeMeta,
            remoteTypeMeta === localTypeMeta
        {
            return
        }
        if localTypeInfo.isRegistered {
            switch remoteTypeMeta.identityKind {
            case .unbound:
                // Asymmetric Registered reader <- Unregistered writer is allowed.
                break
            case .byName:
                guard localTypeInfo.identityKind == .byName else {
                    throw ForyError.invalidData(
                        "received name-registered compatible metadata for id-registered local type")
                }
                if remoteTypeMeta.namespace.value != localTypeInfo.namespace.value {
                    throw ForyError.invalidData(
                        "namespace mismatch: expected \(localTypeInfo.namespace.value), got \(remoteTypeMeta.namespace.value)"
                    )
                }
                if remoteTypeMeta.typeName.value != localTypeInfo.typeName.value {
                    throw ForyError.invalidData(
                        "type name mismatch: expected \(localTypeInfo.typeName.value), got \(remoteTypeMeta.typeName.value)"
                    )
                }
            case .byID:
                guard localTypeInfo.identityKind == .byID else {
                    throw ForyError.invalidData(
                        "received id-registered compatible metadata for name-registered local type")
                }
                guard let remoteUserTypeID = remoteTypeMeta.userTypeID else {
                    throw ForyError.invalidData("missing user type id in compatible type metadata")
                }
                guard let localUserTypeID = localTypeInfo.userTypeID else {
                    throw ForyError.invalidData("missing local user type id metadata for id-registered type")
                }
                if remoteUserTypeID != localUserTypeID {
                    throw ForyError.typeMismatch(expected: localUserTypeID, actual: remoteUserTypeID)
                }
            }
        }

        if let remoteTypeID = remoteTypeMeta.typeID,
            let remoteWireTypeID = TypeId(rawValue: remoteTypeID),
            !isAllowedWireTypeID(
                remoteWireTypeID,
                declaredTypeID: localTypeInfo.typeID,
                compatible: compatible,
                evolving: localTypeInfo.evolving
            )
        {
            throw ForyError.typeMismatch(expected: wireTypeID.rawValue, actual: remoteTypeID)
        }
    }

    @inline(never)
    private func unknownStaticTypeID(_ rawTypeID: UInt32) -> ForyError {
        ForyError.invalidData("unknown type id \(rawTypeID)")
    }

    @inline(never)
    private func staticTypeMismatch(expected: UInt32, actual: UInt32) -> ForyError {
        ForyError.typeMismatch(expected: expected, actual: actual)
    }

    func readAnyValue(typeInfo: TypeInfo) throws -> Any {
        try typeInfo.readDynamic(self)
    }

    /// Returns compatible metadata currently scoped to the selected serializer.
    @inline(__always)
    public func getTypeInfo<T: Serializer>(for type: T.Type) -> TypeInfo? {
        typeInfoStack.value(for: UInt64(UInt(bitPattern: ObjectIdentifier(type))))
    }

    @usableFromInline
    internal func withTypeInfo<T: Serializer, R>(
        _ typeInfo: TypeInfo?,
        for type: T.Type,
        _ body: () throws -> R
    ) rethrows -> R {
        guard let typeInfo else {
            return try body()
        }

        let typeKey = UInt64(UInt(bitPattern: ObjectIdentifier(type)))
        let previousTypeInfo = typeInfoStack.value(for: typeKey)
        typeInfoScopeStack.append((typeKey: typeKey, previousTypeInfo: previousTypeInfo))
        typeInfoStack.set(typeInfo, for: typeKey)
        // Restore successful nested scopes in LIFO order. A thrown child read
        // intentionally leaves both stacks active for the root reset, matching
        // compound-depth and reference-state failure cleanup.
        let result = try body()
        if let scope = typeInfoScopeStack.popLast() {
            if let previousTypeInfo = scope.previousTypeInfo {
                typeInfoStack.set(previousTypeInfo, for: scope.typeKey)
            } else {
                _ = typeInfoStack.removeValue(for: scope.typeKey)
            }
        } else {
            assertionFailure("type info scope stack underflow")
        }
        return result
    }

    @inline(__always)
    func getReadMetaString(at index: Int) -> MetaString? {
        metaStrings.get(index)
    }

    @inline(__always)
    func appendReadMetaString(_ value: MetaString) {
        metaStrings.push(value)
    }

    func reset() {
        // Nested reads release depth only after success. A failure keeps
        // the active depth until this root-owned cleanup resets the context.
        if readDepth != 0 {
            readDepth = 0
        }
        refReader.reset()
        if !typeInfoStack.isEmpty {
            typeInfoStack.clear()
        }
        if !typeInfoScopeStack.isEmpty {
            typeInfoScopeStack.removeAll(keepingCapacity: true)
        }
        // Logical reset prevents stale lookup and reuses slots up to the largest root table.
        compatibleTypeDefEntries.reset()
        metaStrings.resetReleasingUsedElements()
        remainingUnbackedContainerItems = 0
    }
}
