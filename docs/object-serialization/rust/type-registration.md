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

This page explains when type registration is needed and how to register types in Apache Fory™ Rust.

## Overview

Concrete declared-type serialization and deserialization work **without registration** in both xlang and native modes, and in both compatible and schema-consistent modes. This includes:

- `#[derive(ForyStruct)]`, `#[derive(ForyEnum)]`, and `#[derive(ForyUnion)]` types (including nested structs and generic structs)
- Custom `impl Serializer` types
- External structural and custom serializers invoked via `serialize_with::<S>` / `deserialize_with::<S>` or `#[fory(with = S)]`
- Standard containers (`Vec`, `HashMap`, `HashSet`, `BTreeMap`, tuples, fixed arrays) and concrete smart pointers (`Box`, `Rc`, `Arc`, `RcWeak`, `ArcWeak`, `RefCell`, `Mutex`)

Explicit type registration is required when Fory must resolve a concrete type dynamically from wire identity:

- **Dynamic `Any` carriers**: `Box<dyn Any>`, `Rc<dyn Any>`, and `Arc<dyn Any + Send + Sync>`.
- **Application trait objects**: `Box<dyn Trait>`, `Rc<dyn Trait>`, and `Arc<dyn Trait>` (declared with `register_trait_type!`).
- **Unknown union case preservation**: `ForyUnion` with `#[fory(unknown)] Unknown(UnknownCase)` when unknown future payloads must be materialized dynamically.
- **Cross-peer dynamic or untyped deserialization**: When another peer reads a payload without a declared target type.

Asymmetric registration (unregistered, numeric ID, or name) interoperates on declared-type reads as long as registered wire identities do not conflict.

**Registration freeze:** All registrations must be completed before the first root `serialize` or `deserialize` call on a `Fory` instance. Starting either operation permanently freezes that instance's registry, even if the operation fails; any later registration call returns an error.

## Register by ID

Register structural types (`ForyStruct`, `ForyEnum`, and native `ForyUnion`) with a numeric ID for compact explicit wire identities or dynamic dispatch:

```rust
use fory::{Fory, ForyStruct};

#[derive(ForyStruct)]
struct User {
    name: String,
    age: i32,
}

let mut fory = Fory::builder().xlang(false).build();
fory.register::<User>(1)?;

let user = User {
    name: "Alice".to_string(),
    age: 30,
};

let bytes = fory.serialize(&user)?;
let decoded: User = fory.deserialize(&bytes)?;
```

## Register by Name

For human-readable or cross-language explicit wire identities, register with a stable name. Use `.` to separate a
namespace prefix from the type name:

```rust
let mut fory = Fory::builder().xlang(true).build();

// Register with symbolic type identity
fory.register_by_name::<MyStruct>("com.example.MyStruct")?;
```

## Register an Xlang Union

Use `register_union` or `register_union_by_name` to assign an explicit wire identity to an xlang-compatible `#[derive(ForyUnion)]` type (for example, when used behind `dyn Any`, `dyn Trait`, or untyped cross-language reads):

```rust
let mut fory = Fory::builder().xlang(true).build();
fory.register_union::<MyUnion>(102)?;
// Or, on a separate Fory instance:
// fory.register_union_by_name::<MyUnion>("com.example.MyUnion")?;
```

## Register a Custom Serializer

Custom `impl Serializer` types work without registration for concrete declared targets. Register a custom serializer when its target appears behind `dyn Any`, `dyn Trait`, `UnknownCase`, or untyped cross-peer reads, or when assigning an explicit wire ID or name:

```rust
let mut fory = Fory::builder().xlang(false).build();
fory.register_serializer::<UuidSerializer>(100)?;
// Or, on a separate Fory instance:
// fory.register_serializer_by_name::<UuidSerializer>("com.example.Uuid")?;
```

An external structural serializer uses the ordinary structural registration
API when dynamic registration or an explicit wire identity is needed:

```rust
fory.register::<UserSerializer>(101)?;
```

The serializer's `Target` is the Rust value type. Registration does not
require a separate external-type API. At fields, `with` can select an exact
carrier serializer such as `VecSerializer<UserSerializer>`, while recursive
`list`, `map`, or `tuple` annotations select serializers at child nodes. At
roots, compose the same carrier serializers. Carrier serializers are not
registered.

## Registration Consistency

Rust registration APIs use explicit IDs or explicit names. Keep the same registration mapping on peers that resolve types dynamically or share registered identities:

```rust
// Serializer side
let mut fory = Fory::builder().xlang(false).build();
fory.register::<TypeA>(1)?;
fory.register::<TypeB>(2)?;
fory.register::<TypeC>(3)?;

// Deserializer side - use the same ID mapping for dynamic/registered reads
let mut fory = Fory::builder().xlang(false).build();
fory.register::<TypeA>(1)?;
fory.register::<TypeB>(2)?;
fory.register::<TypeC>(3)?;
```

## Thread-Safe Registration

Perform all registrations before the first root `serialize` or `deserialize` call and before sharing `Fory` across threads:

```rust
use std::sync::Arc;
use std::thread;

let mut fory = Fory::builder().xlang(false).build();
fory.register::<User>(1)?;
fory.register::<Order>(2)?;

// Now share across threads
let fory = Arc::new(fory);

let handles: Vec<_> = (0..4)
    .map(|_| {
        let shared = Arc::clone(&fory);
        thread::spawn(move || {
            // Use fory for serialization
        })
    })
    .collect();
```

## Best Practices

1. **Skip registration for concrete-only flows**: Use `Fory::default()` directly when all reads target concrete declared types
2. **Register before first use**: Complete all registrations needed for `dyn Any`, `dyn Trait`, `UnknownCase`, or explicit wire identities before the first root operation and before spawning threads
3. **Use consistent IDs or names**: Match registered identities across every peer that reads dynamically
4. **Use qualified names for xlang**: Include a namespace prefix (such as `"com.example.User"`) when coordinating named wire identities across languages

## Related Topics

- [Configuration](configuration.md) - Fory builder options
- [Polymorphism](polymorphism.md) - Trait objects and `dyn Any` registration
- [Cross-Language Interoperability](basic-serialization.md#cross-language-interoperability) - xlang mode registration
- [Custom Serializers](custom-serializers.md) - Custom serialization
- [External-Type Serialization](external-types.md) - Third-party targets and carrier roots
