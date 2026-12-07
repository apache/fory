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

This page explains when type registration is needed and how to register types in Apache Fory™ C++.

## Overview

Concrete declared-type serialization and deserialization work **without registration** in both xlang and native modes, and in both compatible and schema-consistent modes. This includes:

- `FORY_STRUCT` types (including nested structs, template structs, `FORY_BASE(Base)`, and `FORY_STRUCT_EVOLVING(T, false)`)
- Contiguous zero-based enums and sparse/non-zero enums declared with `FORY_ENUM`
- `std::variant<Ts...>` and `FORY_UNION` types
- Custom `EXT` serializers using `write_ext_type_info<T>()` and `read_ext_type_info_for<T>(ctx.error())`
- Standard containers and non-polymorphic smart pointers (`std::shared_ptr<T>`, `std::unique_ptr<T>`, `SharedWeak<T>`)

Explicit type registration is required when Fory must resolve a concrete runtime type dynamically from wire identity:

- **Polymorphic smart pointers**: `std::shared_ptr<Base>` and `std::unique_ptr<Base>` where `Base` has virtual methods (unless marked `fory::F().dynamic(false)`). Register each concrete derived class.
- **`std::any` values**: Register user types on `fory` and call `register_any_type<T>(fory.type_resolver())`.
- **Cross-peer dynamic or untyped deserialization**: When another peer reads a payload without a declared target type.

Registration is also optional when you want explicit wire type IDs or names so conflicting registered types are rejected at deserialization time. Asymmetric registration (unregistered, numeric ID, or name) interoperates whenever the reader deserializes into a concrete declared target type (`deserialize<T>(...)`) and registered wire identities do not conflict.

**Registration freeze:** All registrations must be completed before the first root `serialize` or `deserialize` call on a `Fory` or `ThreadSafeFory` instance. Starting either operation permanently freezes registration on that instance, even if the operation fails; any later registration call returns an error.

## Registering Structs

Use `register_struct<T>` with a numeric ID or a type name (optionally with a namespace):

```cpp
#include "fory/serialization/fory.h"

using namespace fory::serialization;

struct Person {
  std::string name;
  int32_t age;
};
FORY_STRUCT(Person, name, age);

int main() {
  auto fory = Fory::builder().xlang(true).build();

  // Register with a unique numeric type ID
  fory.register_struct<Person>(100);

  // Or, on a separate Fory instance, register by name:
  // fory.register_struct<Person>("com.example.Person");
  // fory.register_struct<Person>("com.example", "Person");

  Person person{"Alice", 30};
  auto bytes = fory.serialize(person).value();
  auto decoded = fory.deserialize<Person>(bytes).value();
}
```

## Type ID Guidelines

When registering types by numeric ID, IDs must be:

1. **Unique**: Each type must have a unique ID within a Fory instance
2. **Consistent**: Same ID must be used across all peers that resolve the type dynamically

User-registered type IDs are in a separate namespace from built-in type IDs, so you can start from 0:

```cpp
// User type IDs can start from 0
fory.register_struct<Address>(0);
fory.register_struct<Person>(1);
fory.register_struct<Order>(2);
```

## Registering Enums

Contiguous zero-based enums and `FORY_ENUM` types serialize and deserialize without registration for concrete declared targets. Use `register_enum<T>` when an enum needs an explicit wire ID or name (for example, for `std::any` or untyped cross-language reads):

```cpp
// Simple continuous enum - no FORY_ENUM needed
enum class Color { RED, GREEN, BLUE };  // Values: 0, 1, 2

// Register by ID or name
fory.register_enum<Color>(0);
// Or: fory.register_enum<Color>("com.example.Color");
```

For enums with non-continuous values, use the `FORY_ENUM` macro to map values to ordinals:

```cpp
// Non-continuous enum values - FORY_ENUM required
enum class Priority { LOW = 10, MEDIUM = 50, HIGH = 100 };
FORY_ENUM(Priority, LOW, MEDIUM, HIGH);
// FORY_ENUM must be defined at namespace scope.

// Global namespace enum (prefix with ::)
enum SparseStatus { UNKNOWN = -1, OK = 0, ERROR = 1 };
FORY_ENUM(::SparseStatus, UNKNOWN, OK, ERROR);

// Register when an explicit wire identity is needed
fory.register_enum<Priority>(1);
fory.register_enum<SparseStatus>(2);
```

**When to use `FORY_ENUM`:**

- Enum values don't start from 0
- Enum values are not continuous (e.g., 10, 50, 100)
- You need name-to-value mapping at compile time

## Registering Unions, Extensions, and `std::any`

Fory provides matching registration APIs for unions and custom extension types, by numeric ID or by name:

```cpp
// Unions
fory.register_union<MyUnion>(200);
// Or: fory.register_union<MyUnion>("com.example.MyUnion");

// Custom extension serializers (TypeId::EXT)
fory.register_extension_type<MyExt>(300);
// Or: fory.register_extension_type<MyExt>("com.example.MyExt");
```

To serialize or deserialize a user-defined type inside `std::any`, register the type on `fory` and enable `std::any` dispatch with `register_any_type<T>`:

```cpp
auto fory = Fory::builder().xlang(true).build();
fory.register_struct<Person>(100);
register_any_type<Person>(fory.type_resolver());
```

## Thread-Safe Registration

For `ThreadSafeFory`, complete all registrations before the first `serialize` or `deserialize` call and before spawning threads:

```cpp
auto fory = Fory::builder().xlang(true).build_thread_safe();

// Register all types needed for dynamic/polymorphic dispatch first
fory.register_struct<TypeA>(100);
fory.register_struct<TypeB>(101);

// Now safe to use from multiple threads
std::thread t1([&]() {
  auto result = fory.serialize(obj_a);
});
std::thread t2([&]() {
  auto result = fory.serialize(obj_b);
});
```

## Xlang Registration

Concrete declared-type reads work across languages without registration. When any peer deserializes dynamically without a declared target type, or uses polymorphic fields or `std::any`, register matching type IDs or names across all participating languages:

1. **Same Type ID or Name**: Use identical IDs or names in all languages
2. **Compatible Types**: Use equivalent types across languages

### Java

```java
Fory fory = Fory.builder().withXlang(true).build();
fory.register(Person.class, 100);
fory.register(Address.class, 101);
```

### Python

```python
import pyfory

fory = pyfory.Fory(xlang=True)
fory.register(Person, type_id=100)
fory.register(Address, type_id=101)
```

### C++

```cpp
auto fory = Fory::builder().xlang(true).build();
fory.register_struct<Person>(100);
fory.register_struct<Address>(101);
```

## Built-in Type IDs

Built-in types have pre-assigned `fory::TypeId` values:

| Type ID | Type              |
| ------- | ----------------- |
| 0       | UNKNOWN           |
| 1       | BOOL              |
| 2       | INT8              |
| 3       | INT16             |
| 4       | INT32             |
| 5       | VARINT32          |
| 6       | INT64             |
| 7       | VARINT64          |
| 8       | TAGGED_INT64      |
| 9       | UINT8             |
| 10      | UINT16            |
| 11      | UINT32            |
| 12      | VAR_UINT32        |
| 13      | UINT64            |
| 14      | VAR_UINT64        |
| 15      | TAGGED_UINT64     |
| 16      | FLOAT8            |
| 17      | FLOAT16           |
| 18      | BFLOAT16          |
| 19      | FLOAT32           |
| 20      | FLOAT64           |
| 21      | STRING            |
| 22      | LIST              |
| 23      | SET               |
| 24      | MAP               |
| 25      | ENUM              |
| 26      | TYPED_ENUM        |
| 27      | NAMED_ENUM        |
| 28      | STRUCT            |
| 29      | TYPED_STRUCT      |
| 30      | NAMED_STRUCT      |
| 31      | COMPATIBLE_STRUCT |
| 32      | EXT               |
| 33      | TYPED_EXT         |
| 34      | NAMED_EXT         |
| 35      | UNION             |
| 36      | TYPED_UNION       |
| 37      | NAMED_UNION       |
| 38      | NONE              |
| 39      | DURATION          |
| 40      | TIMESTAMP         |
| 41      | DATE              |
| 42      | DECIMAL           |
| 43      | BINARY            |
| 44      | ARRAY             |
| 45      | BOOL_ARRAY        |
| 46      | INT8_ARRAY        |
| 47      | INT16_ARRAY       |
| 48      | INT32_ARRAY       |
| 49      | INT64_ARRAY       |
| 50      | UINT8_ARRAY       |
| 51      | UINT16_ARRAY      |
| 52      | UINT32_ARRAY      |
| 53      | UINT64_ARRAY      |
| 54      | FLOAT8_ARRAY      |
| 55      | FLOAT16_ARRAY     |
| 56      | BFLOAT16_ARRAY    |
| 57      | FLOAT32_ARRAY     |
| 58      | FLOAT64_ARRAY     |
| 64      | CHAR              |
| 65      | CHAR16            |
| 66      | CHAR32            |

## Error Handling

Concrete declared-type serialization (`fory.serialize(obj)` / `fory.deserialize<T>(bytes)`) succeeds without registration. Registration errors occur when a dynamic path encounters an unregistered type, when a registered identity conflicts, or when registering after the first root operation:

```cpp
// Polymorphic or std::any values with an unregistered concrete type fail
auto poly_result = fory.serialize(unregistered_base_ptr);
if (!poly_result.ok()) {
  std::cerr << poly_result.error().to_string() << std::endl;
}

auto any_result = fory.deserialize<std::any>(bytes);
if (!any_result.ok()) {
  std::cerr << any_result.error().to_string() << std::endl;
}

// Registering after the first serialize or deserialize call fails
auto reg_result = fory.register_struct<Person>(100);
if (!reg_result.ok()) {
  std::cerr << reg_result.error().to_string() << std::endl;
}

// Conflicting registered wire identities fail during deserialization
auto mismatch = fory.deserialize<WrongRegisteredType>(bytes);
if (!mismatch.ok()) {
  std::cerr << mismatch.error().to_string() << std::endl;
}
```

## Related Topics

- [Basic Serialization](basic-serialization.md) - Declared-type object serialization
- [Polymorphic Serialization](polymorphism.md) - Registering derived classes for smart pointers
- [Cross-Language Interoperability](basic-serialization.md#cross-language-interoperability) - Cross-language considerations
- [Supported Types](supported-types.md) - All supported types
