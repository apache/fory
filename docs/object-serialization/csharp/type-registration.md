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

This page covers when wire-identity registration is needed in Apache Fory™ C# and how to register user types and custom serializers.

## When Registration Is Optional vs Required

Declared-type serialization (`Serialize<T>` and `Deserialize<T>`) works **without** calling `Register` for:

- `[ForyStruct]` classes and structs (including flattened class inheritance hierarchies and external `[ForyStruct(Target = ...)]` serializers),
- C# enums (plain enums and `[ForyEnum]` targets),
- `[ForyUnion]` and `Union2<...>` types,
- Generic collections, dictionaries, and arrays containing those types,
- Shared and circular object graphs when `TrackRef(true)` is enabled.

Explicit registration with `Register` is required for:

- Dynamic `object` / `object?` roots, fields, and dynamic collections (`List<object?>`, `Dictionary<object, object?>`),
- Hand-written custom `Serializer<T>` implementations (`Register<T, TSerializer>(...)`),
- `[ForyUnion]` unknown cases (`UnknownCase`) carrying dynamic user-defined payloads,
- Cross-peer dynamic or untyped deserialization where the reader does not specify a concrete target type.

## Register by Numeric Type ID

Use explicit IDs for compact and stable cross-service mapping.

```csharp
Fory fory = Fory.Builder().Build();
fory.Register<User>(100);
fory.Register<Order>(101);
```

## Register by Type Name

Use name registration when you prefer symbolic mappings. The single-string overload accepts the
full user-facing name and splits it at the last dot.

```csharp
Fory fory = Fory.Builder().Build();
fory.Register<User>("com.example.User");
```

Names without dots use an empty namespace:

```csharp
fory.Register<User>("User");
```

The split overload is also available when you already have the namespace and final type name
separately:

```csharp
fory.Register<User>("com.example", "User");
```

## Register a Custom Serializer

```csharp
Fory fory = Fory.Builder().Build();
fory.Register<MyType, MyTypeSerializer>(200);
```

Name-based custom serializer registration is also supported:

```csharp
fory.Register<MyType, MyTypeSerializer>("com.example.MyType");
```

## Thread-Safe Registration

`ThreadSafeFory` exposes the same registration APIs. Registrations are propagated to all per-thread Fory instances.

```csharp
using ThreadSafeFory fory = Fory.Builder().BuildThreadSafe();
fory.Register<User>(100);
fory.Register<Order>(101);
```

## Asymmetric Registration

Concrete declared-type reads (`Deserialize<T>`) interoperate asymmetrically: a reader using an unregistered `[ForyStruct]`, enum, or `[ForyUnion]` type can decode payloads produced by a writer that registered the type by ID or name, and a registered reader can decode payloads produced by an unregistered writer. Dynamic `object?` reads always require the payload's type to be registered with a matching wire identity.

## Registration Freezing

All `Register` calls must complete before the first root `Serialize` or `Deserialize` call on a `Fory` or `ThreadSafeFory` instance. Starting either operation permanently freezes the registry—even if that operation throws—and any later `Register` call throws `InvalidOperationException`.

## Registration Rules

- Register user-defined types on both writer and reader sides whenever dynamic `object?` or untyped deserialization is used.
- Keep ID/name mappings consistent across services and languages when registering.
- For external-type serialization, register the third-party target, such as
  `fory.Register<ThirdParty.User>(100)`, not the local serializer declaration.
- Register a concrete derived class by its concrete type. Annotated abstract
  bases and external declarations with `BaseOnly = true` are schema providers
  for descendants and are not registered.
- Annotate every first-party class in a serializable hierarchy directly.
  Registering a derived class does not make an unannotated base class
  serializable.
- For the split overloads, `typeName` must be non-empty and must not contain dots.
- Complete all registrations during initialization before the first `Serialize` or `Deserialize` call.

## Related Topics

- [Basic Serialization](basic-serialization.md)
- [External Types](external-types.md)
- [Custom Serializers](custom-serializers.md)
- [Cross-Language Interoperability](basic-serialization.md#cross-language-interoperability)
