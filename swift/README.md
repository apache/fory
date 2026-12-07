<!--
Licensed to the Apache Software Foundation (ASF) under one
or more contributor license agreements.  See the NOTICE file
distributed with this work for additional information
regarding copyright ownership.  The ASF licenses this file
to you under the Apache License, Version 2.0 (the
"License"); you may not use this file except in compliance
with the License.  You may obtain a copy of the License at

  http://www.apache.org/licenses/LICENSE-2.0

Unless required by applicable law or agreed to in writing,
software distributed under the License is distributed on an
"AS IS" BASIS, WITHOUT WARRANTIES OR CONDITIONS OF ANY
KIND, either express or implied.  See the License for the
specific language governing permissions and limitations
under the License.
-->

# Apache Fory™ Swift

[![License](https://img.shields.io/badge/license-Apache%202.0-blue.svg)](https://github.com/apache/fory/blob/main/LICENSE)
[![Swift Package Index](https://img.shields.io/badge/Swift_Package_Index-Fory-blue?logo=swift)](https://swiftpackageindex.com/apache/fory)

**Apache Fory™** is a blazing-fast multi-language serialization framework.

The Swift implementation provides high-performance object graph serialization with macro-based code generation, schema evolution support, and xlang interoperability.

## Why Apache Fory™ Swift?

- **Fast Binary Serialization**: Efficient encoding for Swift value and reference types
- **Macro-Driven Models**: Use `@ForyStruct`, `@ForyEnum`, and `@ForyUnion` to generate serializers
- **Cross-Language**: Exchange payloads with Java, Rust, Go, Python, and other Fory language implementations via xlang
- **Shared/Circular References**: Preserve object identity with `trackRef` for reference graphs
- **External-Type Serialization**: Generate structural serializers for types owned by another module
- **Dynamic Values**: Serialize `Any`, `AnyObject`, arbitrary application protocols, `AnyHashable`, and dynamic containers
- **Schema Evolution**: Enable compatible mode for add/remove/reorder field evolution

## Package Layout

| Target           | Description                                              |
| ---------------- | -------------------------------------------------------- |
| `Fory`           | Core Swift implementation and macro declarations         |
| `ForyMacro`      | Macro implementation used by Fory model and field macros |
| `ForyXlangTests` | Executable used by Java-driven xlang integration tests   |
| `ForyTests`      | Swift unit tests                                         |

## Quick Start

### 1. Add dependency

`Package.swift`:

```swift
dependencies: [
    .package(url: "https://github.com/apache/fory.git", from: "1.7.8")
],
targets: [
    .target(
        name: "MyApp",
        dependencies: [
            .product(name: "Fory", package: "fory")
        ]
    )
]
```

### 2. API documentation

Swift Package Index documentation for the Swift target:

<https://swiftpackageindex.com/apache/fory/main/documentation/fory>

### 3. Basic serialization

```swift
import Fory

@ForyStruct
struct User: Equatable {
    var name: String = ""
    var age: Int32 = 0
}

let fory = Fory()

let input = User(name: "alice", age: 30)
let data = try fory.serialize(input)
let output: User = try fory.deserialize(data)

assert(input == output)
```

### 4. Buffer-oriented APIs

```swift
var out = Data()
try fory.serialize(input, to: &out)

let buffer = ByteBuffer(data: out)
let output2: User = try fory.deserialize(from: buffer)
assert(output2 == input)
```

### 5. Threading

`Fory` is the fastest option for single-threaded reuse. Keep one instance per thread.

## Core Features

### 1. Object Graph Serialization

Use Fory model macros, then serialize and deserialize directly with declared types—no wire-identity registration is required for typed reads.

```swift
import Fory

@ForyStruct
struct Address: Equatable {
    var street: String = ""
    var zip: Int32 = 0
}

@ForyStruct
struct Person: Equatable {
    var id: Int64 = 0
    var name: String = ""
    var nickname: String? = nil
    var tags: Set<String> = []
    var scores: [Int32] = []
    var addresses: [Address] = []
    var metadata: [Int8: Int32?] = [:]
}

let fory = Fory()

let person = Person(
    id: 42,
    name: "Alice",
    nickname: nil,
    tags: ["swift", "xlang"],
    scores: [10, 20, 30],
    addresses: [Address(street: "Main", zip: 94107)],
    metadata: [1: 100, 2: nil]
)

let bytes = try fory.serialize(person)
let decoded: Person = try fory.deserialize(bytes)
assert(decoded == person)
```

### 2. Shared and Circular References

Enable reference tracking for class/reference graphs:

```swift
let fory = Fory(ref: true)
```

Shared reference identity is preserved:

```swift
import Fory

@ForyStruct
final class Animal {
    var name: String = ""

    required init() {}

    init(name: String) {
        self.name = name
    }
}

@ForyStruct
final class AnimalPair {
    var first: Animal? = nil
    var second: Animal? = nil

    required init() {}

    init(first: Animal? = nil, second: Animal? = nil) {
        self.first = first
        self.second = second
    }
}

let fory = Fory(ref: true)

let shared = Animal(name: "cat")
let input = AnimalPair(first: shared, second: shared)

let data = try fory.serialize(input)
let decoded: AnimalPair = try fory.deserialize(data)
assert(decoded.first === decoded.second)
```

For cyclic graphs, use `weak` on at least one edge to avoid ARC leaks:

```swift
@ForyStruct
final class Node {
    var value: Int32 = 0
    weak var next: Node? = nil

    required init() {}
}
```

### 3. Dynamic and Polymorphic Values

Top-level and field-level dynamic serialization is supported for:

- `Any`
- `AnyObject`
- arbitrary `any Protocol` existentials
- `AnyHashable`
- `[Any]`
- `[String: Any]`
- `[Int32: Any]`
- `[AnyHashable: Any]`

If dynamic payloads contain user-defined concrete types, register those types before serialization/deserialization.
`Any` and `AnyObject` roots use direct APIs. Arbitrary application protocols
and dynamic carriers explicitly select `DynamicSerializer<T>` and the
applicable carrier serializers.

```swift
import Fory

@ForyStruct
struct DynamicAddress {
    var street: String = ""
    var zip: Int32 = 0
}

let fory = Fory()
try fory.register(DynamicAddress.self, id: 410)

let dynamic: Any = DynamicAddress(street: "main", zip: 94107)
let dynamicData = try fory.serialize(dynamic)
let dynamicOutput: Any = try fory.deserialize(dynamicData)

let payload: [String: Any] = [
    "id": Int32(7),
    "name": "alice",
    "addr": DynamicAddress(street: "main", zip: 94107),
]

typealias PayloadSerializer = DictionarySerializer<
    String,
    DynamicSerializer<Any>
>

let data = try fory.serialize(
    payload,
    with: PayloadSerializer.self
)
let decoded = try fory.deserialize(
    data,
    with: PayloadSerializer.self
)
assert(decoded["id"] as? Int32 == 7)
```

Null decoding semantics:

- `Any` null is represented as `ForyAnyNullValue`
- `AnyObject` null is represented as `NSNull`
- an `AnyHashable` dynamic null key is represented as
  `AnyHashable(ForyAnyNullValue())`

### 4. Schema Evolution (Compatible Mode)

Use compatible mode to evolve schemas between peers.

```swift
import Fory

@ForyStruct
struct PersonV1 {
    var name: String = ""
    var age: Int32 = 0
    var address: String = ""
}

@ForyStruct
struct PersonV2 {
    var name: String = ""
    var age: Int32 = 0
    var phone: String? = nil
}

let writer = Fory()
let reader = Fory()

let v1 = PersonV1(name: "alice", age: 30, address: "main st")
let bytes = try writer.serialize(v1)
let v2: PersonV2 = try reader.deserialize(bytes)

assert(v2.name == "alice")
assert(v2.age == 30)
assert(v2.phone == nil)
```

Compatible mode supports:

- Add fields
- Remove fields
- Reorder fields
- Lossless scalar conversions between `Bool`, `String`, numeric scalars, and `Decimal`

Not supported:

- Arbitrary incompatible field type changes or lossy scalar conversions

### 5. Field Encoding Overrides

Use `@ForyField(encoding:)` to control integer wire encoding.

```swift
import Fory

@ForyStruct
struct Metrics {
    @ForyField(encoding: .fixed)
    var u32Fixed: UInt32 = 0

    @ForyField(encoding: .tagged)
    var u64Tagged: UInt64 = 0
}
```

Supported combinations:

| Swift type                       | Supported encodings            |
| -------------------------------- | ------------------------------ |
| `Int32`, `UInt32`                | `.varint`, `.fixed`            |
| `Int64`, `UInt64`, `Int`, `UInt` | `.varint`, `.fixed`, `.tagged` |

Nested collection fields can carry the same integer encoding metadata through
field type hints:

```swift
@ForyStruct
struct NestedMetrics {
    @ListField(element: .encoding(.fixed))
    var values: [Int32?] = []

    @SetField(element: .encoding(.fixed))
    var ids: Set<UInt32?> = []

    @MapField(value: .list(element: .encoding(.fixed)))
    var grouped: [String: [Int32?]] = [:]
}
```

For `List` fields with non-null fixed-width integer elements, Swift emits the
corresponding Fory primitive packed-array type. `Set` fields remain Fory sets,
even when their element metadata uses fixed integer encoding.

`Date` maps to Fory `timestamp`. `LocalDate` maps to Fory `date` and exposes
`epochDay`, `init(epochDay:)`, `fromEpochDay(_:)`, `init(year:month:day:)`,
`year`, `month`, `day`, `toEpochDay()`, `init(utcDate:)`, and `toUTCDate()`.

### 6. Enum and Tagged Union Support

Use `@ForyEnum` for C-style enums and `@ForyUnion` for associated-value enums.

```swift
import Fory

@ForyEnum
enum Color: Equatable {
    case red
    case green
    case blue
}

@ForyUnion
enum StringOrLong: Equatable {
    @ForyUnknownCase
    case unknown(UnknownCase)

    @ForyCase(id: 0)
    case text(String)

    @ForyCase(id: 1)
    case number(Int64)
}

let fory = Fory()

let a = try fory.serialize(Color.green)
let b = try fory.serialize(StringOrLong.text("hello"))

let color: Color = try fory.deserialize(a)
let value: StringOrLong = try fory.deserialize(b)

assert(color == .green)
assert(value == .text("hello"))
```

Register user-defined payload types if `@ForyUnknownCase` must preserve dynamic user payloads.

### 7. External-Type Serialization

Define an external structural serializer when the value type belongs to another
module:

```swift
@ForyStruct(target: ThirdParty.User.self)
struct UserSerializer {
    var name: String
    var age: UInt32
}

let data = try fory.serialize(user, with: UserSerializer.self)
let decoded = try fory.deserialize(data, with: UserSerializer.self)
```

Root carriers compose recursively:

```swift
let data = try fory.serialize(
    users,
    with: ArraySerializer<UserSerializer>.self
)
```

See `../docs/object-serialization/swift/external-types.md`.

### 8. Custom Serializers

A type that implements `Serializer` with `Target == Self` uses ordinary roots,
generated fields, and carriers without `with:`. An application may give an
external type one retroactive self-target conformance, but that conformance is
process-global and must be the single binding for the `(Target, Serializer)`
pair.

A separate serializer whose `Target` is another type is selected explicitly at
every required root, field, or carrier child. Use separate serializers for
public libraries and for multiple or alternative implementations.
See `../docs/object-serialization/swift/custom-serializers.md`.

## Cross-Language Serialization

Recommended preset:

```swift
let fory = Fory()
```

Declared-type serialization interoperates across languages directly without wire-identity registration when each peer reads into its declared target type. When any peer deserializes dynamically (`Any`, `AnyObject`, application protocols, `DynamicSerializer`, `@ForyUnknownCase` with dynamic user payloads, or untyped cross-peer reads), register consistent IDs or names across peers:

```swift
try fory.register(MyType.self, id: 100)
try fory.register(MyType.self, name: "com.example.MyType")
```

Cross-language rules:

- Prefer declared target types on both peers; register matching IDs or names across peers when dynamic or untyped reads are used
- Use compatible mode for independently evolving schemas
- Register all user-defined concrete types used inside dynamic payloads before the first root operation

## Performance Notes

- Prefer `ref: false` for value-only payloads to avoid reference-table overhead
- Reuse the same `Fory` instance per thread/service lifecycle; if you register types for dynamic reads, finish registration before the first root operation
- Use `compatible: false` only when every reader and writer always uses the same schema and you want
  faster serialization and smaller size

## Development

Run Swift tests:

```bash
cd swift
ENABLE_FORY_DEBUG_OUTPUT=1 swift test
```

Run Java-driven Swift xlang tests:

```bash
cd java/fory-core
ENABLE_FORY_DEBUG_OUTPUT=1 FORY_SWIFT_JAVA_CI=1 mvn -T16 test -Dtest=org.apache.fory.xlang.SwiftXlangTest
```

## Documentation

- [Swift Guide](../docs/object-serialization/swift/index.md)
- [Configuration](../docs/object-serialization/swift/configuration.md)
- [Type Registration](../docs/object-serialization/swift/type-registration.md)
- [Schema Evolution](../docs/object-serialization/swift/schema-evolution.md)
- [External-Type Serialization](../docs/object-serialization/swift/external-types.md)
- [Custom Serializers](../docs/object-serialization/swift/custom-serializers.md)
- [Basic Serialization](../docs/object-serialization/swift/basic-serialization.md)
- [Xlang Specification](../docs/specification/xlang_serialization_spec.md)
- [Xlang Type Mapping](../docs/specification/xlang_type_mapping.md)

## License

Licensed under the Apache License, Version 2.0. See [LICENSE](https://github.com/apache/fory/blob/main/LICENSE).

## Contributing

Contributions are welcome. See [CONTRIBUTING.md](https://github.com/apache/fory/blob/main/CONTRIBUTING.md).
