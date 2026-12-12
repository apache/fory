---
title: Type Registration
sidebar_position: 6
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

Because Dart and Flutter AOT prohibit runtime reflection (`dart:mirrors`), generated schemas and custom serializers are bound onto each `Fory` instance before first use. However, **wire-identity registration (`id:` or `name:`) is optional for declared-type serialization**.

## Binding Generated Types Without Wire Identity (Default)

When you serialize and deserialize with concrete declared target types (`deserialize<Person>(bytes)` and the built-in typed root container shapes `List<T>`, `List<T?>`, `Set<T>`, `Map<String, T>`, and `Map<int, T>`), omit both `id:` and `name:`:

```dart
final fory = Fory();

// Bind User as unbound and automatically cascade nested same-library generated structs/enums:
ModelsForyModule.register(fory, User);

// Or bind every generated type in the library as unbound:
ModelsForyModule.registerAll(fory);
```

For custom serializers or unions that are only read via declared types, omit `id:` and `name:` on `registerSerializer`:

```dart
fory.registerSerializer(ExternalType, const ExternalTypeSerializer());
```

## When Explicit Wire Identity (`id:` or `name:`) Is Required

Pass `id:` or `name:` (never both) when a type is used in any of the following dynamic scenarios:

- Dynamic `Object?` roots, fields, and dynamic collections (`fory.deserialize<Object?>(bytes)`, `List<Object?>`, `Map<Object?, Object?>`)
- Polymorphic fields (`@ForyField(dynamic: true)`)
- Root containers outside the five built-in typed root shapes (`List<T>`, `List<T?>`, `Set<T>`, `Map<String, T>`, `Map<int, T>`) when elements are read dynamically
- Cross-peer dynamic or untyped deserialization where the reader does not specify a concrete target type

## Choosing a Wire-Identity Strategy

When wire-identity registration is needed, pick one strategy and use it consistently across every language that reads or writes the type.

### Strategy 1: Numeric ID

Compact and fast. Good when a small team can coordinate IDs across services.

```dart
ModelsForyModule.register(fory, User, id: 100);
```

The same number must be used in every other language:

```java
// Java side
fory.register(User.class, 100);
```

### Strategy 2: Name

More self-describing. Good when multiple teams or packages define types independently and numeric ID coordination is impractical.

```dart
ModelsForyModule.register(
  fory,
  User,
  name: 'example.User',
);
```

Every peer that reads or writes this type must use the same name. Use `.` inside `name`
to add a namespace prefix.

> **Do not mix strategies for the same type.** If one side uses a numeric ID and the other uses a name, deserialization will fail.

## Registering Generated Types

Call the generated `register` or `registerAll` function from the `.fory.dart` file. It installs all the serializer metadata for you:

```dart
// Declared-type binding without wire ID or name (default):
UserModelsForyModule.register(fory, User);

// Or bind all generated types in the library:
UserModelsForyModule.registerAll(fory);

// Explicit wire identity when used dynamically:
UserModelsForyModule.register(fory, User, id: 100);
```

Calling `register(fory, User)` automatically cascades nested generated structs and enums declared in the same library. Types declared in other libraries must be bound through their own generated modules.

For an ordinary inherited type, bind or register the concrete annotated child. Its
generated serializer already owns the complete flattened child schema; Fory
does not require separate registration of a superclass or mixin merely because
it contributes fields.

Bind or register an independently annotated concrete parent only when values whose
actual type is exactly that parent are also serialized. A provider-only
`@ForyStruct(exposePrivateFields: true)` boundary supplies generated field
access and has no registration entry of its own. See
[Struct Inheritance](inheritance.md) for boundary and child-schema options.

External structural serializers use the same generated module API. Pass
the external target type (omitting `id:`/`name:` for declared-type reads, or passing `id:`/`name:` for dynamic reads):

```dart
ExternalSerializersForyModule.register(fory, third_party.User);
```

See [External-Type Serialization](external-types.md) for the declaration.

## Registering a Custom Serializer

Pass a serializer instance directly when a type needs custom wire or
construction logic. Omit `id:` and `name:` for declared-type serialization, or pass one of them for dynamic/untyped reads:

```dart
// Declared-type binding:
fory.registerSerializer(ExternalType, const ExternalTypeSerializer());

// Or with explicit wire identity for dynamic/untyped reads:
fory.registerSerializer(
  ExternalType,
  const ExternalTypeSerializer(),
  name: 'example.ExternalType',
);
```

See [Custom Serializers](custom-serializers.md) for how to implement a serializer.

## Asymmetric Registration

Typed `deserialize<T>(bytes)` reads interoperate asymmetrically: a Dart reader using an unbound binding (`ModelsForyModule.register(fory, User)`) can decode payloads produced by a writer that registered the type with `id:` or `name:`, and a registered reader can decode payloads produced by an unbound writer. Dynamic `Object?` reads always require matching wire-identity registration on both sides.

## Rules to Follow

- Complete all binding and registration **before** the first `serialize`,
  `serializeTo`, `serializeBuiltin`, `serializeBuiltinTo`, `deserialize`, or
  `deserializeFrom` call. That first root operation permanently freezes
  registration for the `Fory` instance, even if the operation fails; create a
  new instance when a different registry is required.
- Bind types from other libraries through their own generated modules; within
  the same library, `register(fory, RootType)` cascades nested generated
  structs and enums automatically, and `registerAll(fory)` binds every
  generated type in the library.
- When using dynamic `Object?` or `@ForyField(dynamic: true)` fields, register
  every concrete type that can appear dynamically with an explicit `id:` or
  `name:`.
- Do not register generated private-field access companions; bind or register
  only concrete serialized types.
- Do not pass both `id:` and `name:` for the same registration call.
- Keep explicit wire IDs (or names) **stable** once dynamic or persisted
  payloads are exchanged across services.
- Do not mix a numeric ID on one side with a name on the other for the same type.

## Xlang Requirements

Declared-type reads interoperate across languages without wire IDs or names. When any peer reads dynamically or without a target type, use the same numeric ID or name in every peer that reads or writes the type. See [Cross-Language Interoperability](basic-serialization.md#cross-language-interoperability) for examples.

## Related Topics

- [Struct Inheritance](inheritance.md)
- [Code Generation](code-generation.md)
- [External-Type Serialization](external-types.md)
- [Cross-Language Interoperability](basic-serialization.md#cross-language-interoperability)
- [Custom Serializers](custom-serializers.md)
