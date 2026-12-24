---
title: JavaScript/TypeScript Object Serialization
sidebar_position: 0
id: index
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

Apache Fory JavaScript lets you serialize JavaScript and TypeScript objects to
bytes and deserialize them back, including across services written in Java,
Python, C++, Go, Rust, C#, Swift, Dart, Scala, Kotlin, and other
Fory-supported languages.

## Why Fory JavaScript?

- **Xlang**: serialize in JavaScript/TypeScript, deserialize in any supported
  Fory library without writing glue code
- **Fast**: serializer code is generated and cached once per schema, not on every call
- **Reference-aware**: shared references and circular object graphs are supported when enabled
- **Explicit schemas**: field types, nullability, and polymorphism are declared once with `Type.*` builders or TypeScript decorators
- **Safe defaults**: configurable depth checks reject unexpectedly deep payloads
- **Modern types**: `bigint`, typed arrays, `Map`, `Set`, `Date`, `float16`, and `bfloat16` are supported

## Installation

Install the JavaScript packages from npm:

```bash
npm install @apache-fory/core
```

Optional Node.js string fast-path support is available through `@apache-fory/hps`:

```bash
npm install @apache-fory/core @apache-fory/hps
```

`@apache-fory/hps` depends on Node.js 20+ and is optional. If it is unavailable, Fory still works correctly; omit `hps` from the configuration.

## Quick Start

```ts
import Fory, { Type } from "@apache-fory/core";

const userType = Type.struct({
  id: Type.int64(),
  name: Type.string(),
  age: Type.int32(),
});

const fory = new Fory();

const bytes = fory.serialize(
  {
    id: 1n,
    name: "Alice",
    age: 30,
  },
  userType,
);

const user = fory.deserialize(bytes, userType);
console.log(user);
// { id: 1n, name: 'Alice', age: 30 }
```

## Generated Code from Fory IDL

You can also define schemas in Fory IDL and generate TypeScript model files:

```protobuf
package example;

message Person {
  string name = 1;
  int32 age = 2;
}
```

Generate JavaScript/TypeScript code:

```bash
foryc person.fdl --javascript_out=./generated
```

The generated model file exports TypeScript interfaces, enums, unions, a
registration helper, and root serialization helpers:

```ts
import {
  Person,
  deserializePerson,
  registerPersonTypes,
  serializePerson,
} from "./generated/person";

const bytes = serializePerson({ name: "Alice", age: 30 });
const person: Person = deserializePerson(bytes);
```

When you manage your own `Fory` instance, register the generated schema module
before serializing values with that instance:

```ts
import Fory from "@apache-fory/core";
import { registerPersonTypes } from "./generated/person";

const fory = new Fory();
const { person } = registerPersonTypes(fory);

const bytes = person.serialize({ name: "Alice", age: 30 });
const copy = person.deserialize(bytes);
```

## How it works

Fory is schema-driven. You describe the shape of your data once with `Type.*` builders (or TypeScript decorators) without `typeId` or `typeName`, then pass that schema directly to `fory.serialize(value, schema)` and `fory.deserialize(bytes, schema)`. Fory generates and caches the serializer on the `Fory` instance the first time the schema is used.

```ts
// 1. Define the schema (no typeId or typeName required for declared-type serde)
const personType = Type.struct({
  name: Type.string(),
  email: Type.string().setNullable(true),
});

// 2. Create and reuse one Fory instance
const fory = new Fory();

// 3. Serialize and deserialize with the schema directly
const bytes = fory.serialize({ name: "Alice", email: null }, personType);
const person = fory.deserialize(bytes, personType);
```

Use `fory.register(...)` only when a schema specifies a `typeId` or `typeName` (required for `Type.any()` fields and untyped `fory.deserialize(bytes)`), or when binding a custom `Type.ext(...)` codec. Create one `Fory` instance per application and reuse it — creating a new one for every request wastes cached serializer code.

## Configuration

Fory JavaScript is xlang-only. `new Fory()` uses compatible schema evolution by default. Configure
reference tracking, maximum read depth, and optional Node.js string acceleration through constructor
options; see [Configuration](configuration.md).

## Documentation

| Topic                                         | Description                                            |
| --------------------------------------------- | ------------------------------------------------------ |
| [Basic Serialization](basic-serialization.md) | Default xlang APIs, usage, and interoperability        |
| [Configuration](configuration.md)             | Fory options, compatible mode, limits, and HPS         |
| [Type Registration](type-registration.md)     | Unbound schemas, wire IDs/names, decorators, and rules |
| [Schema Metadata](schema-metadata.md)         | Type builders, field options, and decorators           |
| [Supported Types](supported-types.md)         | Primitive, collection, time, enum, and struct mappings |
| [References](references.md)                   | Shared references and circular object graphs           |
| [Schema Evolution](schema-evolution.md)       | Compatible mode and evolving structs                   |
| [Fory IDL Compiler](../../compiler/index.md)  | Generate TypeScript models from `.fdl` schemas         |
| [gRPC Support](../../grpc/javascript.md)      | Node.js gRPC and browser gRPC-Web generated clients    |
| [Troubleshooting](troubleshooting.md)         | Common issues, limits, and debugging tips              |

## Related Resources

- [Xlang Serialization Specification](../../specification/xlang_serialization_spec.md)
- [Xlang Type Mapping](../../specification/xlang_type_mapping.md)

Before decoding bytes from outside the application trust boundary, read
[JavaScript/TypeScript Security](security.md).
