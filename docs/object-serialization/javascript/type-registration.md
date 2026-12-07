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

This page covers when `fory.register(...)` is optional vs required in Apache Fory JavaScript and how to register schemas, decorators, enums, and custom extension codecs.

## When Registration Is Optional vs Required

### Declared-type serialization without `fory.register(...)` (default)

Omit `typeId` and `typeName` when defining schemas and pass the schema or decorated class directly to `fory.serialize` and `fory.deserialize`:

```ts
import Fory, { Type } from "@apache-fory/core";

const Color = { RED: 0, GREEN: 1, BLUE: 2 } as const;
const colorType = Type.enum(Color);

const itemType = Type.struct({ name: Type.string() });
const eventType = Type.union({ 0: Type.int32(), 1: itemType });
const itemListType = Type.list(itemType);

const fory = new Fory();
const bytes = fory.serialize({ case: 1, value: { name: "hello" } }, eventType);
const decoded = fory.deserialize(bytes, eventType);
```

This works without calling `fory.register(...)` for:

- Unbound structs (`Type.struct({ ... })`) and nested structs,
- Unbound enums (`Type.enum(Color)`),
- Unbound unions (`Type.union({ 0: Type.int32(), 1: itemType })`),
- Typed root containers (`Type.list(itemType)`, `Type.set(itemType)`, `Type.map(Type.string(), itemType)`),
- Unbound TypeScript decorator classes (`@Type.struct()` with no arguments; serialize with `fory.serialize(instance)` or `fory.serialize(obj, Point2D)`, deserialize with `fory.deserialize(bytes, Point2D)`),
- Shared and circular references when `new Fory({ ref: true })` and `.setTrackingRef(true)` are enabled.

### When `fory.register(...)` is required

Call `fory.register(...)` before the first root operation in these cases:

- **Schemas with `typeId` or `typeName`**: Any schema or decorator that declares a `typeId` or `typeName` must be registered. Passing an unregistered ID/name schema directly to `fory.serialize` or `fory.deserialize` throws an error.
- **Dynamic `Type.any()` fields and untyped root `fory.deserialize(bytes)`**: Dynamic reads reject unbound payloads; every user-defined type used dynamically must declare a `typeId` or `typeName` and be registered.
- **Custom extension (`Type.ext(...)`) codecs**: Call `fory.register(CustomClass, customCodec)` to bind JavaScript `write` and `read` functions (works with both unbound `Type.ext()` and registered `Type.ext(id)` / `Type.ext(name)`).
- **Cross-peer dynamic or untyped deserialization**: Register matching `typeId` or `typeName` values on every peer when any peer reads without a declared target type.

## Registering Structs

When wire-identity registration is needed, identify a struct with a numeric `typeId` or with a `typeName`. Pick one strategy and use it consistently across all languages that share the same messages.

### Register by numeric ID

Smaller wire representation. Good when a small team can coordinate IDs.

```ts
const userType = Type.struct(
  { typeId: 1001 },
  {
    id: Type.int64(),
    name: Type.string(),
  },
);

const fory = new Fory();
const { serialize, deserialize } = fory.register(userType);
```

The same number must be used in every peer that reads or writes this type.

### Register by name

Easier to coordinate across teams. Slightly larger metadata in the message.

```ts
const userType = Type.struct(
  { typeName: "example.user" },
  {
    id: Type.int64(),
    name: Type.string(),
  },
);

const fory = new Fory();
const { serialize, deserialize } = fory.register(userType);
```

Use `.` inside `typeName` to add a namespace prefix. Fory splits the namespace from
the final type-name segment.

> **Do not mix strategies for the same type across peers.** If one side uses a numeric ID and the other uses a name, deserialization will fail.

## Registering with Decorators

```ts
@Type.struct({ typeId: 1001 })
class User {
  @Type.int64()
  id!: bigint;

  @Type.string()
  name!: string;
}

const fory = new Fory();
const { serialize, deserialize } = fory.register(User);
```

Decorator-based registration is convenient when you want your TypeScript class declaration and wire identity to live together. For declared-type serialization without wire registration, omit the argument (`@Type.struct()`) and pass the class directly to `fory.deserialize(bytes, User)`.

## Registering Enums

Fory JavaScript supports both plain JavaScript enum-like objects and TypeScript enums.

### JavaScript object enum

```ts
const Color = {
  Red: 1,
  Green: 2,
  Blue: 3,
};

const fory = new Fory();
const colorSerde = fory.register(Type.enum("example.color", Color));
```

### TypeScript enum

```ts
enum Status {
  Pending = "pending",
  Active = "active",
}

const fory = new Fory();
fory.register(Type.enum("example.status", Status));
```

## Custom Extension Codecs (`Type.ext`)

Bind custom `write` and `read` functions with `fory.register(CustomClass, customCodec)` before first use. Omit the ID/name on `Type.ext()` for declared-type serialization, or supply a `typeId`/`typeName` when used dynamically:

```ts
import Fory, { ReadContext, Type, WriteContext } from "@apache-fory/core";

@Type.ext()
class CustomBox {
  constructor(public code = 0) {}
}

const customCodec = {
  write(ctx: WriteContext, value: CustomBox) {
    ctx.writeVarInt32(value.code);
  },
  read(ctx: ReadContext, result: CustomBox) {
    result.code = ctx.readVarInt32();
  },
};

const fory = new Fory();
const { serialize, deserialize } = fory.register(CustomBox, customCodec);

const bytes = serialize(new CustomBox(99));
const decoded = deserialize(bytes);
```

## Asymmetric Registration

When you pass a target `TypeInfo` or decorated class to `fory.deserialize(bytes, target)`, registered and unbound peers interoperate asymmetrically: an unbound JavaScript reader can decode payloads produced by a peer that registered the type by ID or name, and a registered reader can decode payloads produced by an unbound writer. Untyped `fory.deserialize(bytes)` and `Type.any()` always require matching wire-identity registration.

## Registration Scope and Freezing

Registration is per `Fory` instance. If you create two instances, register schemas in both.

All `fory.register(...)` calls must complete before the first root `serialize` or `deserialize` call on that `Fory` instance. Starting either operation permanently freezes registration—even if that call throws—and any later `fory.register(...)` call throws an error.

## What `register` Returns

`fory.register(schema)` returns a bound serializer pair:

```ts
const { serialize, deserialize } = fory.register(orderType);

// serialize returns Uint8Array bytes
const bytes = serialize({ id: 1n, total: 99.99 });

// deserialize returns the decoded value
const order = deserialize(bytes);
```

Store and reuse this pair — it is the fast path.

## Field Metadata

Field nullability, reference tracking, dynamic field behavior, numeric widths, and per-struct
schema-evolution metadata are covered in [Schema Metadata](schema-metadata.md).

## Choosing IDs vs Names

Use **numeric IDs** when:

- you want the smallest possible message size
- your organization can keep IDs stable and globally unique
- services are tightly coordinated

Use **names** when:

- teams define types independently
- schemas are already identified by package/module name
- slightly larger metadata overhead is acceptable

## Xlang

Declared-type deserialization (`fory.deserialize(bytes, target)`) interoperates across languages without `typeId` or `typeName`. When any peer deserializes dynamically or without a target type, both sides must use the same registered identity: same numeric `typeId`, or same `typeName`. Use `.` inside `typeName` to add a namespace prefix. See [Cross-Language Interoperability](basic-serialization.md#cross-language-interoperability).

## Related Topics

- [Basic Serialization](basic-serialization.md)
- [Schema Metadata](schema-metadata.md)
- [Schema Evolution](schema-evolution.md)
- [Cross-Language Interoperability](basic-serialization.md#cross-language-interoperability)
