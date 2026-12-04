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
import Testing

@testable import Fory

@ForyEnum
private enum Fory20Player: Int32, Equatable {
    case java = 0
    case flash = 1
}

@ForyEnum
private enum Fory20Size: Int32, Equatable {
    case small = 0
    case large = 1
}

@ForyStruct
private struct Fory20Media: Equatable {
    var uri: String = ""
    var title: String?
    var width: Int32 = 0
    var height: Int32 = 0
    var format: String = ""
    var duration: Int64 = 0
    var size: Int64 = 0
    var bitrate: Int32 = 0
    var hasBitrate: Bool = false
    var persons: [String] = []
    var player: Fory20Player = .java
    var copyright: String?
}

@ForyStruct
private struct Fory20Image: Equatable {
    var uri: String = ""
    var title: String?
    var width: Int32 = 0
    var height: Int32 = 0
    var size: Fory20Size = .small
}

@ForyStruct
private struct Fory20MediaContent: Equatable {
    var media: Fory20Media = Fory20Media()
    var images: [Fory20Image] = []
}

@ForyStruct
private struct Fory20Point2D: Equatable {
    var coordX: Double = 0
    var coordY: Double = 0
}

@ForyStruct
private struct Fory20Vector2D: Equatable {
    var coordX: Double = 0
    var coordY: Double = 0
}

@ForyStruct
private struct Fory20Point2DV2: Equatable {
    var coordX: Double = 0
    var coordY: Double = 0
    var coordZ: Double = 9.5
}

@ForyStruct
private struct Fory20PairHolder: Equatable {
    var first: Fory20Point2D = Fory20Point2D()
    var second: Fory20Vector2D = Fory20Vector2D()
}

@ForyStruct
private struct Fory20SamePairHolder: Equatable {
    var first: Fory20Point2D = Fory20Point2D()
    var second: Fory20Point2D = Fory20Point2D()
}

@ForyStruct
private struct Fory20UnionPayload: Equatable {
    var tag: String = ""
    var score: Int32 = 0
}

@ForyUnion
private enum Fory20UnregisteredUnion: Equatable {
    case empty
    case number(Int32)
    case payload(Fory20UnionPayload)
    @ForyUnknownCase
    case unknown(UnknownCase)
}

@ForyUnion
private enum Fory20NestedOuterUnion: Equatable {
    case number(Int32)
    case nested(Fory20UnregisteredUnion)
    @ForyUnknownCase
    case unknown(UnknownCase)
}

@ForyStruct
private struct Fory20SkipNestedUnionV1: Equatable {
    @ForyField(id: 1)
    var removed: Fory20NestedOuterUnion = .number(0)

    @ForyField(id: 2)
    var kept: String = ""
}

@ForyStruct
private struct Fory20SkipNestedUnionV2: Equatable {
    @ForyField(id: 2)
    var kept: String = ""
}

@ForyStruct
private final class Fory20CycleNode {
    var name: String = ""
    var next: Fory20CycleNode?

    required init() {}

    init(name: String, next: Fory20CycleNode? = nil) {
        self.name = name
        self.next = next
    }
}

@ForyStruct
private final class Fory20RemovedInner {
    var label: String = ""
    var count: Int32 = 0

    required init() {}

    init(label: String, count: Int32) {
        self.label = label
        self.count = count
    }
}

@ForyStruct
private final class Fory20SkipOuterV1 {
    @ForyField(id: 1)
    var removed: Fory20RemovedInner?

    @ForyField(id: 2)
    var kept: String = ""

    required init() {}

    init(removed: Fory20RemovedInner?, kept: String) {
        self.removed = removed
        self.kept = kept
    }
}

@ForyStruct
private final class Fory20SkipOuterV2 {
    @ForyField(id: 2)
    var kept: String = ""

    required init() {}

    init(kept: String) {
        self.kept = kept
    }
}

@ForyStruct
private final class Fory20SharedRefV1 {
    @ForyField(id: 1)
    var removed: Fory20RemovedInner?

    @ForyField(id: 2)
    var live: Fory20RemovedInner?

    required init() {}

    init(removed: Fory20RemovedInner?, live: Fory20RemovedInner?) {
        self.removed = removed
        self.live = live
    }
}

@ForyStruct
private final class Fory20SharedRefV2 {
    @ForyField(id: 2)
    var live: Fory20RemovedInner?

    required init() {}

    init(live: Fory20RemovedInner?) {
        self.live = live
    }
}

private func makeSampleMediaContent() -> Fory20MediaContent {
    Fory20MediaContent(
        media: Fory20Media(
            uri: "http://javaone.com/keynote.mpg",
            title: "Javaone Keynote",
            width: 640,
            height: 480,
            format: "video/mpg4",
            duration: 18_000_000,
            size: 58_982_400,
            bitrate: 262_144,
            hasBitrate: true,
            persons: ["Bill Gates", "Steve Jobs"],
            player: .java,
            copyright: nil
        ),
        images: [
            Fory20Image(
                uri: "http://javaone.com/keynote_large.jpg",
                title: "Javaone Keynote",
                width: 1024,
                height: 768,
                size: .large
            ),
            Fory20Image(
                uri: "http://javaone.com/keynote_small.jpg",
                title: "Javaone Keynote",
                width: 320,
                height: 240,
                size: .small
            )
        ]
    )
}

private enum RegistrationKind {
    case unregistered
    case byID
    case byName
}

private func makeMediaFory(compatible: Bool, registration: RegistrationKind) throws -> Fory {
    let fory = Fory(config: .init(trackRef: false, compatible: compatible))
    switch registration {
    case .unregistered:
        break
    case .byID:
        try fory.register(Fory20Player.self, id: 201)
        try fory.register(Fory20Size.self, id: 202)
        try fory.register(Fory20Media.self, id: 203)
        try fory.register(Fory20Image.self, id: 204)
        try fory.register(Fory20MediaContent.self, id: 205)
    case .byName:
        try fory.register(Fory20Player.self, name: "demo.Player")
        try fory.register(Fory20Size.self, name: "demo.Size")
        try fory.register(Fory20Media.self, name: "demo.Media")
        try fory.register(Fory20Image.self, name: "demo.Image")
        try fory.register(Fory20MediaContent.self, name: "demo.MediaContent")
    }
    return fory
}

@Test
func fory20HeaderGenerationEnforcement() throws {
    let fory = Fory(config: .init(trackRef: false, compatible: false))
    let bytes = try fory.serialize(Int32(42))
    #expect(bytes.first == ForyHeaderFlag.xlangV2)
    #expect(bytes.first == 0x41)

    for badHeader in [UInt8(0x01), UInt8(0x81), UInt8(0xC1)] {
        var tampered = [UInt8](bytes)
        tampered[0] = badHeader
        #expect(throws: ForyError.self) {
            let _: Int32 = try fory.deserialize(Data(tampered))
        }
    }
}

@Test
func fory20MediaContentRegistrationMatrixAndWireSavings() throws {
    let sample = makeSampleMediaContent()
    let combinations: [(RegistrationKind, RegistrationKind)] = [
        (.unregistered, .unregistered),
        (.byID, .byID),
        (.byName, .byName),
        (.unregistered, .byID),
        (.byID, .unregistered),
        (.unregistered, .byName),
        (.byName, .unregistered)
    ]

    for compatible in [false, true] {
        for (writerKind, readerKind) in combinations {
            let writer = try makeMediaFory(compatible: compatible, registration: writerKind)
            let reader = try makeMediaFory(compatible: compatible, registration: readerKind)
            let data = try writer.serialize(sample)
            let decoded: Fory20MediaContent = try reader.deserialize(data)
            #expect(decoded == sample)
            // Repeat to exercise warm L0 / L1 / L2 cache paths.
            let decodedAgain: Fory20MediaContent = try reader.deserialize(data)
            #expect(decodedAgain == sample)
        }

        let unregWriter = try makeMediaFory(compatible: compatible, registration: .unregistered)
        let idWriter = try makeMediaFory(compatible: compatible, registration: .byID)
        let unregBytes = try unregWriter.serialize(sample)
        let idBytes = try idWriter.serialize(sample)
        #expect(unregBytes.count < idBytes.count)
    }
}

@Test
func fory20Point2DVector2DCollisionAndDynamicRejection() throws {
    let writer = Fory(config: .init(trackRef: false, compatible: true))
    let reader = Fory(config: .init(trackRef: false, compatible: true))

    let point = Fory20Point2D(coordX: 1.5, coordY: -2.25)
    let pointData = try writer.serialize(point)

    // Identical UNBOUND field layout resolves independently to both targets.
    let asPoint: Fory20Point2D = try reader.deserialize(pointData)
    let asVector: Fory20Vector2D = try reader.deserialize(pointData)
    #expect(asPoint == point)
    #expect(asVector == Fory20Vector2D(coordX: 1.5, coordY: -2.25))

    // Evolved target adapts without mutating cached wire metadata.
    let asPointV2: Fory20Point2DV2 = try reader.deserialize(pointData)
    #expect(asPointV2 == Fory20Point2DV2(coordX: 1.5, coordY: -2.25, coordZ: 0.0))

    // Same UNBOUND wire TypeMeta backref in a single stream resolves to two distinct types.
    let samePair = Fory20SamePairHolder(
        first: Fory20Point2D(coordX: 3.0, coordY: 4.0),
        second: Fory20Point2D(coordX: 5.0, coordY: 6.0)
    )
    let pairData = try writer.serialize(samePair)
    let mixedPair: Fory20PairHolder = try reader.deserialize(pairData)
    #expect(mixedPair.first == Fory20Point2D(coordX: 3.0, coordY: 4.0))
    #expect(mixedPair.second == Fory20Vector2D(coordX: 5.0, coordY: 6.0))

    let directPair = Fory20PairHolder(
        first: Fory20Point2D(coordX: 7.0, coordY: 8.0),
        second: Fory20Vector2D(coordX: 9.0, coordY: 10.0)
    )
    let directPairData = try writer.serialize(directPair)
    let decodedPair: Fory20PairHolder = try reader.deserialize(directPairData)
    #expect(decodedPair == directPair)

    // Dynamic Any must always reject UNBOUND wire types even after declared hits cached it.
    #expect(throws: ForyError.self) {
        let _: Any = try reader.deserialize(pointData)
    }
    #expect(throws: ForyError.self) {
        let _: Data = try writer.serialize(point as Any)
    }
}

@Test
func fory20UnregisteredContainersUnionAndCyclicRefs() throws {
    let fory = Fory(config: .init(trackRef: true, compatible: true))

    let items = [Fory20Point2D(coordX: 1, coordY: 2), Fory20Point2D(coordX: 3, coordY: 4)]
    let decodedItems: [Fory20Point2D] = try fory.deserialize(try fory.serialize(items))
    #expect(decodedItems == items)

    let map: [String: Fory20Point2D] = ["a": Fory20Point2D(coordX: 10, coordY: 20)]
    let decodedMap: [String: Fory20Point2D] = try fory.deserialize(try fory.serialize(map))
    #expect(decodedMap == map)

    let unionValue: Fory20UnregisteredUnion = .payload(Fory20UnionPayload(tag: "ok", score: 99))
    let decodedUnion: Fory20UnregisteredUnion = try fory.deserialize(try fory.serialize(unionValue))
    #expect(decodedUnion == unionValue)

    let node = Fory20CycleNode(name: "root")
    node.next = node
    let decodedNode: Fory20CycleNode = try fory.deserialize(try fory.serialize(node))
    #expect(decodedNode.name == "root")
    #expect(decodedNode.next === decodedNode)
}

@Test
func fory20CompatibleSkipUnregisteredAndSharedRefMismatch() throws {
    let writer = Fory(config: .init(trackRef: true, compatible: true))
    let reader = Fory(config: .init(trackRef: true, compatible: true))

    let skipInput = Fory20SkipOuterV1(
        removed: Fory20RemovedInner(label: "gone", count: 7),
        kept: "still-here"
    )
    let skipped: Fory20SkipOuterV2 = try reader.deserialize(try writer.serialize(skipInput))
    #expect(skipped.kept == "still-here")

    // When a shared object is first skipped as an unregistered removed field, a later
    // live reference expecting Fory20RemovedInner must fail cleanly with a ref type error.
    let shared = Fory20RemovedInner(label: "shared", count: 11)
    let sharedBytes = try writer.serialize(Fory20SharedRefV1(removed: shared, live: shared))
    #expect(throws: ForyError.self) {
        let _: Fory20SharedRefV2 = try reader.deserialize(sharedBytes)
    }
}

@Test
func fory20RegistrationFreezeAfterSuccessAndFailure() throws {
    let afterSuccess = Fory(config: .init(trackRef: false, compatible: true))
    _ = try afterSuccess.serialize(Fory20Point2D(coordX: 1, coordY: 2))
    #expect(throws: ForyError.self) {
        try afterSuccess.register(Fory20Vector2D.self, id: 501)
    }

    let afterFailure = Fory(config: .init(trackRef: false, compatible: true))
    #expect(throws: ForyError.self) {
        let _: Int32 = try afterFailure.deserialize(Data([0x01]))
    }
    #expect(throws: ForyError.self) {
        try afterFailure.register(Fory20Vector2D.self, id: 502)
    }
}

@Test
func fory20CompatibleSkipNestedUnions() throws {
    // 1. Unregistered outer union holding an unregistered inner union containing an Int32.
    let unboundWriter = Fory(config: .init(trackRef: true, compatible: true))
    let reader = Fory(config: .init(trackRef: true, compatible: true))
    let unboundInput = Fory20SkipNestedUnionV1(
        removed: .nested(.number(42)),
        kept: "after-unbound-nested-union"
    )
    let unboundDecoded: Fory20SkipNestedUnionV2 = try reader.deserialize(
        try unboundWriter.serialize(unboundInput)
    )
    #expect(unboundDecoded.kept == "after-unbound-nested-union")

    // 2. Unregistered outer union holding an inner union with an unregistered struct payload.
    let structPayloadInput = Fory20SkipNestedUnionV1(
        removed: .nested(.payload(Fory20UnionPayload(tag: "nested", score: 77))),
        kept: "after-nested-union-struct"
    )
    let structPayloadDecoded: Fory20SkipNestedUnionV2 = try reader.deserialize(
        try unboundWriter.serialize(structPayloadInput)
    )
    #expect(structPayloadDecoded.kept == "after-nested-union-struct")

    // 3. TYPED_UNION inner union registered only on the writer.
    let typedWriter = Fory(config: .init(trackRef: true, compatible: true))
    try typedWriter.register(Fory20UnregisteredUnion.self, id: 9101)
    let typedInput = Fory20SkipNestedUnionV1(
        removed: .nested(.number(123)),
        kept: "after-typed-nested-union"
    )
    let typedDecoded: Fory20SkipNestedUnionV2 = try reader.deserialize(
        try typedWriter.serialize(typedInput)
    )
    #expect(typedDecoded.kept == "after-typed-nested-union")

    // 4. NAMED_UNION inner union registered only on the writer.
    let namedWriter = Fory(config: .init(trackRef: true, compatible: true))
    try namedWriter.register(Fory20UnregisteredUnion.self, name: "test.NestedInnerUnion")
    let namedInput = Fory20SkipNestedUnionV1(
        removed: .nested(.number(456)),
        kept: "after-named-nested-union"
    )
    let namedDecoded: Fory20SkipNestedUnionV2 = try reader.deserialize(
        try namedWriter.serialize(namedInput)
    )
    #expect(namedDecoded.kept == "after-named-nested-union")
}
