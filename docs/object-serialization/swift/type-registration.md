---
title: Type Registration
sidebar_position: 5
id: type-registration
license: |
  Licensed to the Apache Software Foundation (ASF) under one or more
  contributor license agreements.  See the NOTICE file distributed with
  this work for additional information regarding copyright ownership.
  The ASF licenses this file to You under the Apache License, Version 2.0
  (the "License"); you may not use this file except in compliance with
  the License.  You may obtain a copy of the License at

     http://www.apache.org/licenses/LICENSE-2.0

  Unless required by applicable law or agreed to in writing, software
  distributed under the License is distributed on an "AS IS" BASIS,
  WITHOUT WARRANTIES OR CONDITIONS OF ANY KIND, either express or implied.
  See the License for the specific language governing permissions and
  limitations under the License.
---

This page covers when wire-identity registration is needed in Fory Swift and how to register user-defined types and serializers.

## When Registration Is Optional vs Required

Declared-type serialization (`serialize(_:)` / `deserialize(_:as:)` and `serialize(_:with:)` / `deserialize(_:with:)`) works **without** calling `try fory.register(...)` for:

- `@ForyStruct` structs and classes (including shared and cyclic class graphs with `Fory(ref: true)`),
- `@ForyEnum` enums,
- `@ForyUnion` tagged unions,
- External structural serializers (`@ForyStruct(target:)`, `@ForyEnum(target:)`, `@ForyUnion(target:)`),
- Custom `Serializer` implementations (both self-target and separate `with:` serializers),
- Standard collections (`Optional`, `Array`, `Set`, `Dictionary`) and carrier serializers (`OptionalSerializer`, `ArraySerializer`, `SetSerializer`, `DictionarySerializer`).

Explicit registration with `try fory.register(...)` is required for:

- `Any`, `AnyObject`, and `AnyHashable` dynamic roots, fields, and containers (`[Any]`, `[String: Any]`, `[Int32: Any]`, `[AnyHashable: Any]`),
- Application protocol existentials (`any MyProtocol`),
- Explicitly polymorphic class inheritance nodes (`DynamicSerializer<Base>`),
- `@ForyUnion` with `@ForyUnknownCase` preserving dynamic user-defined payloads,
- Cross-peer dynamic or untyped deserialization where the peer does not specify a concrete target type.

If a dynamic path encounters an unregistered type or an unbound payload, serialization or deserialization throws `ForyError` (`Type not registered: ...`).

## Register by Numeric ID

Use a stable ID shared by serializer and deserializer peers.

```swift
@ForyStruct
struct User {
    var name: String = ""
    var age: Int32 = 0
}

let fory = Fory()
try fory.register(User.self, id: 1)
```

For an external structural serializer, register the separate serializer
declaration:

```swift
@ForyStruct(target: ThirdParty.User.self)
struct UserSerializer {
    var name: String
    var age: UInt32
}

try fory.register(UserSerializer.self, id: 1)
```

If an application intentionally gives an external type one retroactive
`Serializer` conformance with `Target == Self`, register the target itself:

```swift
try fory.register(UUID.self, id: 2)
```

After registering a separate serializer, select it explicitly at each root,
field, or carrier child where it is required.

## Register by Name

### Fully-qualified name

```swift
try fory.register(User.self, name: "com.example.User")
```

`name` is split by the last `.`:

- namespace: `com.example`
- type name: `User`

Simple names such as `User` use an empty namespace. Empty names and names ending in `.` are invalid.

## Asymmetric Registration

Concrete declared-type reads (`deserialize(_:as:)` and `deserialize(_:with:)`) interoperate asymmetrically: an unregistered Swift reader can decode payloads produced by a peer that registered the type by ID or name, and a registered reader can decode payloads produced by an unregistered writer. Dynamic reads (`Any`, `AnyObject`, protocol existentials, and `DynamicSerializer`) always require matching registration on both sides.

## Consistency Rules

When registering types for dynamic or untyped reads, keep the mapping consistent across peers:

- ID mode: same type uses same numeric ID on all peers
- Name mode: same type uses same namespace and type name on all peers
- Do not mix ID and name mapping for the same logical type across services
- Register only one serializer for each target type on a `Fory` instance

Registration freezes permanently when the first root `serialize` or `deserialize` call starts on a `Fory` instance (even if that operation throws). Any later `try fory.register(...)` call throws `ForyError.invalidData`. Complete all registrations before the first root operation.

## Dynamic Types and Registration

When serializing `Any`, `AnyObject`, `AnyHashable`, application protocol values, polymorphic class hierarchies (`DynamicSerializer<Base>`), or `@ForyUnknownCase` dynamic user payloads, register each concrete target through its ordinary, external structural, or custom serializer. `Any` and `AnyObject` use direct root APIs; application protocols and polymorphic class nodes select `DynamicSerializer<T>` explicitly.
