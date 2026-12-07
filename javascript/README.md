# Apache Fory™ JavaScript

[![npm](https://img.shields.io/npm/v/@apache-fory/core?style=flat-square)](https://www.npmjs.com/package/@apache-fory/core)
[![License](https://img.shields.io/npm/l/@apache-fory/core?style=flat-square)](https://www.apache.org/licenses/LICENSE-2.0)

JavaScript / TypeScript implementation of the [Apache Fory™](https://fory.apache.org) cross-language serialization protocol. Serialize JavaScript objects to bytes and deserialize them back — including across services written in Java, Python, Go, Rust, C++, and other Fory-supported languages.

## Key Features

- **Cross-language** — serialize in JavaScript, deserialize in Java, Python, Go, Rust, C++, and more without writing glue code
- **Fast** — serializer code is generated and cached once per schema; optimized for V8 JIT
- **Reference-aware** — shared references and circular object graphs are supported
- **Schema-driven** — field types, nullability, and polymorphism are declared once with `Type.*` builders
- **Schema evolution** — compatible mode enabled by default for independent service deployments
- **Modern types** — `bigint`, typed arrays, `Map`, `Set`, `Date`, `float16`, `bfloat16` supported

## Packages

| Package                                                                | Description                                           |
| ---------------------------------------------------------------------- | ----------------------------------------------------- |
| [`@apache-fory/core`](https://www.npmjs.com/package/@apache-fory/core) | Main Fory runtime for JavaScript/TypeScript           |
| [`@apache-fory/hps`](https://www.npmjs.com/package/@apache-fory/hps)   | Optional Node.js high-performance suite (Node.js 20+) |

## Installation

```bash
npm install @apache-fory/core
```

For optional Node.js string-detection acceleration:

```bash
npm install @apache-fory/hps
```

`@apache-fory/hps` uses V8's fast-call API to detect string encoding efficiently. It requires Node.js 20+ and is **completely optional** — if installation fails or your environment does not support it, `@apache-fory/core` works perfectly on its own.

## Quick Start

```ts
import Fory, { Type } from "@apache-fory/core";

// Optional: import hps for Node.js string performance boost
// import hps from "@apache-fory/hps";

const userType = Type.struct({
  id: Type.int64(),
  name: Type.string(),
  age: Type.int32(),
});

const fory = new Fory();
// With hps: const fory = new Fory({ hps });

const bytes = fory.serialize({ id: 1n, name: "Alice", age: 30 }, userType);
const user = fory.deserialize(bytes, userType);
console.log(user);
// { id: 1n, name: 'Alice', age: 30 }
```

If you prefer not to pass `userType` on each call—or need untyped `fory.deserialize(bytes)` or polymorphic `Type.any()` fields—assign a `typeName` or `typeId` and call `fory.register(...)` once before first use:

```ts
const registeredUserType = Type.struct(
  { typeName: "example.User" },
  { id: Type.int64(), name: Type.string(), age: Type.int32() },
);

const fory = new Fory();
const { serialize, deserialize } = fory.register(registeredUserType);

const bytes = serialize({ id: 1n, name: "Alice", age: 30 });
const user = deserialize(bytes); // or fory.deserialize(bytes)
```

## Supported Types

| JavaScript Value | Fory Schema                                                       | Notes                                     |
| ---------------- | ----------------------------------------------------------------- | ----------------------------------------- |
| `boolean`        | `Type.bool()`                                                     |                                           |
| `number`         | `Type.int8()` / `int16()` / `int32()` / `float32()` / `float64()` | Pick the width matching the peer language |
| `bigint`         | `Type.int64()` / `uint64()`                                       | Use for 64-bit integers                   |
| `string`         | `Type.string()`                                                   |                                           |
| `Uint8Array`     | `Type.binary()`                                                   | Binary blob                               |
| `Date`           | `Type.timestamp()` / `Type.date()`                                |                                           |
| `Array`          | `Type.list(Type.T())`                                             | Ordered collection                        |
| `Map`            | `Type.map(Type.K(), Type.V())`                                    |                                           |
| `Set`            | `Type.set(Type.T())`                                              |                                           |
| Typed arrays     | `Type.int32Array()` / `Type.float64Array()` / ...                 | Dense numeric or bool arrays              |

## Cross-Language Serialization

Fory JavaScript serializes to the same binary format as the Java, Python, Go, Rust, C++, and Swift runtimes. A message written in JavaScript can be read in any other supported language without any conversion layer.

```ts
// JavaScript side
const messageType = Type.struct({
  id: Type.int64(),
  content: Type.string(),
});

const fory = new Fory();
const bytes = fory.serialize({ id: 1n, content: "hello from JavaScript" }, messageType);
// Send bytes to a Java/Python/Go/Rust service and deserialize into its declared Message type
```

Declared-type deserialization interoperates across languages without `typeId`/`typeName` or `fory.register(...)`. Give the schema a shared `typeId` or `typeName` and call `fory.register(...)` on both sides only when a peer deserializes dynamically (`Type.any()` or untyped `fory.deserialize(bytes)`).

## Schema Evolution

Compatible mode is enabled by default for independent service deployments:

```ts
const fory = new Fory();
```

Readers can skip unknown fields and tolerate missing ones, supporting rolling upgrades and schema changes across services.

## Documentation

Full documentation is available at [fory.apache.org](https://fory.apache.org):

- [JavaScript Serialization Guide](https://fory.apache.org/docs/object-serialization/javascript)
- [Basic Serialization](https://fory.apache.org/docs/object-serialization/javascript/basic-serialization)
- [Supported Types](https://fory.apache.org/docs/object-serialization/javascript/supported-types)
- [Schema Evolution](https://fory.apache.org/docs/object-serialization/javascript/schema-evolution)
- [Xlang Serialization Spec](https://fory.apache.org/docs/specification/xlang_serialization_spec)

## License

Apache License 2.0 — see [LICENSE](https://github.com/apache/fory/blob/main/LICENSE) for details.
