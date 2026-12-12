---
title: Basic Serialization
sidebar_position: 1
id: basic-serialization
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

This guide covers the core serialization APIs in the default xlang mode for Apache Fory JavaScript.

## Create a `Fory` Instance

```ts
import Fory from "@apache-fory/core";

const fory = new Fory();
```

Create one instance and reuse it. Fory generates and caches serializers on the instance, so recreating it on every request wastes that work.

## Define a Schema with `Type.struct`

The recommended default path is to define an unbound schema (omitting `typeId` and `typeName`) and pass it directly to `fory.serialize` and `fory.deserialize` without calling `fory.register(...)`.

```ts
import Fory, { Type } from "@apache-fory/core";

const accountType = Type.struct({
  id: Type.int64(),
  owner: Type.string(),
  active: Type.bool(),
  nickname: Type.string().setNullable(true),
});

const fory = new Fory();
```

## Serialize and Deserialize

```ts
const bytes = fory.serialize(
  {
    id: 42n,
    owner: "Alice",
    active: true,
    nickname: null,
  },
  accountType,
);

const value = fory.deserialize(bytes, accountType);
console.log(value);
// { id: 42n, owner: 'Alice', active: true, nickname: null }
```

The returned `bytes` value is a `Uint8Array`/platform buffer and can be sent over the network or written to storage.

## Root-Level Dynamic Serialization

`Fory` can also serialize dynamic root values without first binding a schema-specific serializer.

```ts
const fory = new Fory();

const bytes = fory.serialize(
  new Map([
    ["name", "Alice"],
    ["age", 30],
  ]),
);

const value = fory.deserialize(bytes);
```

This is convenient for built-in dynamic payloads. If you want to deserialize user-defined structs, enums, or unions without passing a schema on every call—or carry them inside `Type.any()` fields—give the schema a `typeName` or `typeId` and register it once with `fory.register(...)` before the first root operation:

```ts
const registeredAccountType = Type.struct(
  { typeName: "example.Account" },
  {
    id: Type.int64(),
    owner: Type.string(),
    active: Type.bool(),
    nickname: Type.string().setNullable(true),
  },
);

const fory = new Fory();
const { serialize, deserialize } = fory.register(registeredAccountType);

const bytes = serialize({
  id: 42n,
  owner: "Alice",
  active: true,
  nickname: null,
});

// Deserialize with the bound helper or directly via untyped fory.deserialize(bytes)
const fromHelper = deserialize(bytes);
const fromDynamic = fory.deserialize(bytes);
```

See [Type Registration](type-registration.md) for numeric ID vs. name registration, registration freeze rules, and asymmetric registration interoperability.

## Primitive Values

```ts
const fory = new Fory();

fory.deserialize(fory.serialize(true));
// true

fory.deserialize(fory.serialize("hello"));
// 'hello'

fory.deserialize(fory.serialize(123));
// 123

fory.deserialize(fory.serialize(123n));
// 123n

fory.deserialize(fory.serialize(new Date("2021-10-20T09:13:00Z")));
// Date
```

### Number and `bigint`

JavaScript `number` is a 64-bit float, which cannot exactly represent all 64-bit integers. For cross-language contracts or anywhere exact integer sizes matter, use explicit field types in your schema:

- `Type.int32()` — 32-bit integer; use JavaScript `number`
- `Type.int64()` — 64-bit integer; use JavaScript `bigint`
- `Type.float32()` / `Type.float64()` — floating-point

Dynamic root serialization (calling `fory.serialize(someNumber)` without a schema) will infer a type, but the inferred type is not guaranteed by the API. Use a schema for any stable contract.

## Arrays, Maps, and Sets

```ts
const inventoryType = Type.struct({
  tags: Type.list(Type.string()),
  counts: Type.map(Type.string(), Type.int32()),
  labels: Type.set(Type.string()),
});

const fory = new Fory({ ref: true });

const bytes = fory.serialize(
  {
    tags: ["hot", "new"],
    counts: new Map([
      ["apple", 3],
      ["pear", 8],
    ]),
    labels: new Set(["featured", "seasonal"]),
  },
  inventoryType,
);

const value = fory.deserialize(bytes, inventoryType);
```

Top-level typed containers also work directly with unbound element schemas without calling `fory.register(...)`:

```ts
const pointType = Type.struct({ x: Type.int32(), y: Type.int32() });
const pointListType = Type.list(pointType);
const pointMapType = Type.map(Type.string(), pointType);

const listBytes = fory.serialize([{ x: 1, y: 2 }], pointListType);
const listValue = fory.deserialize(listBytes, pointListType);
```

## Nested Structs

```ts
const addressType = Type.struct({
  city: Type.string(),
  country: Type.string(),
});

const userType = Type.struct({
  name: Type.string(),
  address: addressType,
});

const fory = new Fory();

const bytes = fory.serialize(
  {
    name: "Alice",
    address: { city: "Hangzhou", country: "CN" },
  },
  userType,
);

const user = fory.deserialize(bytes, userType);
```

If a nested value can be missing, mark it nullable:

```ts
const childType = Type.struct({
  name: Type.string(),
});

const wrapperType = Type.struct({
  child: childType.clone().setNullable(true),
});
```

## Decorator-Based Registration

TypeScript decorators are supported without registration when `@Type.struct()` is called with no arguments:

```ts
import Fory, { Type } from "@apache-fory/core";

@Type.struct()
class User {
  @Type.int64()
  id!: bigint;

  @Type.string()
  name!: string;
}

const fory = new Fory();

const user = new User();
user.id = 1n;
user.name = "Alice";

const bytes = fory.serialize(user);
const copy = fory.deserialize(bytes, User);
console.log(copy instanceof User); // true
```

Passing a `typeId` or `typeName` to `@Type.struct(...)` requires calling `fory.register(User)` before first use.

## Nullability

Field nullability is explicit in schema-based structs.

```ts
const nullableType = Type.struct({
  name: Type.string(),
  email: Type.string().setNullable(true),
});
```

If a field is not marked nullable and you try to write `null`, serialization throws.

## Debugging Generated Code

You can inspect generated serializer code with `hooks.afterCodeGenerated`.

```ts
const fory = new Fory({
  hooks: {
    afterCodeGenerated(code) {
      console.log(code);
      return code;
    },
  },
});
```

This is useful when debugging schema behavior, field ordering, or generated fast paths.

## Cross-Language Interoperability

The default xlang format is shared by all Fory implementations. The following sections cover its cross-language type mapping, type identity, and interoperability requirements.

Fory JavaScript serializes to the same binary format as the Java, Python, C++,
Go, Rust, C#, Swift, Dart, Scala, and Kotlin Fory implementations. You can write a
message in JavaScript and read it in Java, or any other direction, without a
conversion layer.

Things to keep in mind:

- Fory JavaScript reads and writes cross-language payloads only; it does not support any native-mode format.
- JavaScript does not support out-of-band mode.

### Requirements for a Successful Round Trip

For a message to survive a round trip between JavaScript and another language:

1. **Declared target schemas on both sides** — or, when either side deserializes dynamically/untyped, the **same wire identity** (same numeric `typeId` or same `typeName`) registered on both sides.
2. **Compatible field types** — a `Type.int32()` field in JavaScript matches Java `int`, Go `int32`, C# `int`.
3. **Same nullability** — if one side marks a field nullable, the other should too.
4. Compatible schema evolution on both sides. JavaScript enables it by default.
5. **Same reference tracking config** if your data has shared or circular references.

### Step-by-Step: JavaScript to Another Peer

1. Define the JavaScript schema matching the peer's fields (omit `typeId` and `typeName` for declared-type deserialization, or give both peers the same `typeId`/`typeName` and register them when either peer deserializes dynamically).
2. Match field types, nullability, and schema-evolution settings.
3. Test a real payload end-to-end before shipping.

JavaScript side:

```ts
import Fory, { Type } from "@apache-fory/core";

const messageType = Type.struct({
  id: Type.int64(),
  content: Type.string(),
});

const fory = new Fory();

const bytes = fory.serialize(
  {
    id: 1n,
    content: "hello from JavaScript",
  },
  messageType,
);
```

On the other side, deserialize into the peer's declared `Message` type (or register matching `typeId` / `typeName` on both sides if the peer reads without a target type):

- [Java guide](../java/index.md)
- [Python guide](../python/index.md)
- [Go guide](../go/index.md)
- [Rust guide](../rust/index.md)

### Field Naming

Fory matches fields by name. When models are defined in multiple languages, keep field names consistent — or at minimum use a naming scheme that maps unambiguously across languages (e.g. `snake_case` everywhere).

With the default compatible schema evolution, field order differences are tolerated, but the names
themselves must still match.

### Numeric Types

JavaScript `number` is a 64-bit float, which does not map cleanly to every integer type in other languages. Use explicit schema types:

- `Type.int32()` for 32-bit integers (Java `int`, Go `int32`, C# `int`)
- `Type.int64()` with `bigint` values for 64-bit integers (Java `long`, Go `int64`)
- `Type.float32()` or `Type.float64()` for floating-point values

### Lists and Dense Arrays

Use `Type.list(T)` for ordinary JavaScript `Array<T>` values and Fory
`list<T>` schema. Dense bool/numeric vectors use the explicit array builders
listed below.

| Fory schema       | JavaScript/TypeScript schema builder |
| ----------------- | ------------------------------------ |
| `list<int32>`     | `Type.list(Type.int32())`            |
| `array<bool>`     | `Type.boolArray()`                   |
| `array<int8>`     | `Type.int8Array()`                   |
| `array<int16>`    | `Type.int16Array()`                  |
| `array<int32>`    | `Type.int32Array()`                  |
| `array<int64>`    | `Type.int64Array()`                  |
| `array<uint8>`    | `Type.uint8Array()`                  |
| `array<uint16>`   | `Type.uint16Array()`                 |
| `array<uint32>`   | `Type.uint32Array()`                 |
| `array<uint64>`   | `Type.uint64Array()`                 |
| `array<float16>`  | `Type.float16Array()`                |
| `array<bfloat16>` | `Type.bfloat16Array()`               |
| `array<float32>`  | `Type.float32Array()`                |
| `array<float64>`  | `Type.float64Array()`                |

### Date and Time

- `Type.timestamp()` — a point in time; round-trips as a JavaScript `Date`
- `Type.date()` — a date without time; deserializes as `Date`
- `Type.duration()` — exposed as a numeric millisecond value in JavaScript

### Polymorphic Fields

`Type.any()` lets a field hold different concrete types, but every user-defined type carried inside `Type.any()` must specify a `typeId` or `typeName` and be registered with `fory.register(...)` on both peers. Prefer explicit field schemas whenever possible.

```ts
const wrapperType = Type.struct({
  payload: Type.any(),
});
```

### Enums

Enum member **order** must match across languages. Fory encodes enums by ordinal position, not by value.

```ts
const Color = { Red: 1, Green: 2, Blue: 3 } as const;
const colorType = Type.enum(Color);

const fory = new Fory();
const bytes = fory.serialize(Color.Red, colorType);
const decoded = fory.deserialize(bytes, colorType);
```

Pass a shared `typeId` or `typeName` and call `fory.register(...)` only when the enum is used dynamically inside `Type.any()` or untyped cross-peer reads.

### Safety Limits

The `maxDepth` option bounds nested payloads. It does not change the binary format; it only controls what the local `Fory` instance accepts.

### Related Guides

- [Supported Types](supported-types.md)
- [Schema Evolution](schema-evolution.md)
- [Xlang Serialization Specification](../../specification/xlang_serialization_spec.md)

### Built-in values

```javascript
import Fory from "@apache-fory/core";

const fory = new Fory();
const input = fory.serialize("hello fory");
const result = fory.deserialize(input);
console.log(result);
```

### Custom values

```ts
import Fory, { Type } from "@apache-fory/core";

const description = Type.struct({
  foo: Type.string(),
});
const fory = new Fory();
const input = fory.serialize({ foo: "hello fory" }, description);
const result = fory.deserialize(input, description);
console.log(result);
```

### Shared and circular references

```ts
import Fory, { Type } from "@apache-fory/core";

const description = Type.struct({
  foo: Type.string(),
});
description.options!.props!.bar = description
  .clone()
  .setNullable(true)
  .setTrackingRef(true);

const fory = new Fory({ ref: true });
const data: any = {
  foo: "hello fory",
  bar: null,
};
data.bar = data;
const input = fory.serialize(data, description);
const result = fory.deserialize(input, description);
console.log(result.bar === result);
```

## Related Topics

- [Type Registration](type-registration.md)
- [Supported Types](supported-types.md)
- [References](references.md)
