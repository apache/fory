---
title: Supported Types
sidebar_position: 12
id: supported-types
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

This page documents all types supported by Fory C++ serialization. All built-in types and concrete user-defined types (`FORY_STRUCT`, enums, `std::variant`, `FORY_UNION`, containers, and non-polymorphic smart pointers) serialize and deserialize by declared type without explicit registration.

## Primitive Types

All C++ primitive types are supported with efficient binary encoding:

| Type               | Size   | Fory TypeId | Notes                     |
| ------------------ | ------ | ----------- | ------------------------- |
| `bool`             | 1 byte | BOOL        | True/false                |
| `int8_t`           | 1 byte | INT8        | Signed byte               |
| `uint8_t`          | 1 byte | UINT8       | Unsigned byte             |
| `int16_t`          | 2 byte | INT16       | Signed short              |
| `uint16_t`         | 2 byte | UINT16      | Unsigned short            |
| `int32_t`          | 4 byte | VARINT32    | Signed integer (varint)   |
| `uint32_t`         | 4 byte | VAR_UINT32  | Unsigned integer (varint) |
| `int64_t`          | 8 byte | VARINT64    | Signed long (varint)      |
| `uint64_t`         | 8 byte | VAR_UINT64  | Unsigned long (varint)    |
| `float`            | 4 byte | FLOAT32     | IEEE 754 single           |
| `double`           | 8 byte | FLOAT64     | IEEE 754 double           |
| `fory::float16_t`  | 2 byte | FLOAT16     | IEEE 754 binary16         |
| `fory::bfloat16_t` | 2 byte | BFLOAT16    | Brain float16             |
| `char`             | 1 byte | CHAR        | Native 8-bit character    |
| `char16_t`         | 2 byte | CHAR16      | Native 16-bit character   |
| `char32_t`         | 4 byte | CHAR32      | Native 32-bit character   |

```cpp
int32_t value = 42;
auto bytes = fory.serialize(value).value();
auto decoded = fory.deserialize<int32_t>(bytes).value();
assert(value == decoded);
```

## String Types

| Type               | Fory TypeId | Notes                    |
| ------------------ | ----------- | ------------------------ |
| `std::string`      | STRING      | UTF-8 encoded            |
| `std::string_view` | STRING      | Zero-copy view (read)    |
| `std::u16string`   | STRING      | UTF-16 (converted)       |
| `binary`           | BINARY      | Raw bytes without length |

```cpp
std::string text = "Hello, World!";
auto bytes = fory.serialize(text).value();
auto decoded = fory.deserialize<std::string>(bytes).value();
assert(text == decoded);
```

## Collection Types

### Vector / List

`std::vector<T>` for any serializable element type:

`std::vector<fory::bfloat16_t>` can be used as the dense carrier when the field metadata declares `array<bfloat16>` schema.

```cpp
std::vector<int32_t> numbers{1, 2, 3, 4, 5};
auto bytes = fory.serialize(numbers).value();
auto decoded = fory.deserialize<std::vector<int32_t>>(bytes).value();

// Nested vectors
std::vector<std::vector<std::string>> nested{
    {"a", "b"},
    {"c", "d", "e"}
};
```

### Set

`std::set<T>` and `std::unordered_set<T>`:

```cpp
std::set<std::string> tags{"cpp", "serialization", "fory"};
auto bytes = fory.serialize(tags).value();
auto decoded = fory.deserialize<std::set<std::string>>(bytes).value();

std::unordered_set<int32_t> ids{1, 2, 3};
```

### Map

`std::map<K, V>` and `std::unordered_map<K, V>`:

```cpp
std::map<std::string, int32_t> scores{
    {"Alice", 100},
    {"Bob", 95}
};
auto bytes = fory.serialize(scores).value();
auto decoded = fory.deserialize<std::map<std::string, int32_t>>(bytes).value();

// Unordered map
std::unordered_map<int32_t, std::string> lookup{
    {1, "one"},
    {2, "two"}
};
```

## Smart Pointers

### std::optional

Nullable wrapper for any type:

```cpp
std::optional<int32_t> maybe_value = 42;
std::optional<int32_t> empty_value = std::nullopt;

auto bytes = fory.serialize(maybe_value).value();
auto decoded = fory.deserialize<std::optional<int32_t>>(bytes).value();
assert(decoded.has_value() && *decoded == 42);
```

### std::shared_ptr and SharedWeak

Shared ownership with reference tracking:

```cpp
auto shared = std::make_shared<Person>("Alice", 30);

auto bytes = fory.serialize(shared).value();
auto decoded = fory.deserialize<std::shared_ptr<Person>>(bytes).value();
```

Non-polymorphic `std::shared_ptr<T>` and `fory::serialization::SharedWeak<T>` work without registration. Polymorphic base pointers (`std::shared_ptr<Base>` where `Base` has virtual methods) require registering concrete derived types; see [Polymorphic Serialization](polymorphism.md).

**With reference tracking enabled (default, `track_ref(true)`):**

- Shared objects are serialized once
- References to the same object are preserved
- Circular references are handled via `SharedWeak<T>`

### std::unique_ptr

Exclusive ownership:

```cpp
auto unique = std::make_unique<Person>("Bob", 25);

auto bytes = fory.serialize(unique).value();
auto decoded = fory.deserialize<std::unique_ptr<Person>>(bytes).value();
```

### Fixed Arrays and Tuples

`std::array<T, N>` and `std::tuple<Ts...>` are supported for serializable element types without registration:

```cpp
std::array<int32_t, 3> coords{1, 2, 3};
auto arr_bytes = fory.serialize(coords).value();
auto arr_decoded = fory.deserialize<std::array<int32_t, 3>>(arr_bytes).value();

std::tuple<int32_t, std::string, double> record{7, "ok", 3.14};
auto tup_bytes = fory.serialize(record).value();
auto tup_decoded = fory.deserialize<std::tuple<int32_t, std::string, double>>(tup_bytes).value();
```

### std::any

`std::any` supports dynamic values whose concrete types are explicitly registered. For user-defined types, register the type on `fory` and call `register_any_type<T>(fory.type_resolver())` before the first root `serialize` or `deserialize` call:

```cpp
auto fory = Fory::builder().xlang(true).build();
fory.register_struct<Person>(100);
register_any_type<Person>(fory.type_resolver());

std::any value = Person{"Alice", 30};
auto bytes = fory.serialize(value).value();
auto decoded = fory.deserialize<std::any>(bytes).value();
```

## Variant Type

`std::variant<Ts...>` for type-safe unions:

```cpp
using MyVariant = std::variant<int32_t, std::string, double>;

MyVariant v1 = 42;
MyVariant v2 = std::string("hello");
MyVariant v3 = 3.14;

auto bytes = fory.serialize(v1).value();
auto decoded = fory.deserialize<MyVariant>(bytes).value();
assert(std::get<int32_t>(decoded) == 42);
```

### std::monostate

Empty variant alternative:

```cpp
using OptionalInt = std::variant<std::monostate, int32_t>;

OptionalInt empty = std::monostate{};
OptionalInt value = 42;
```

## Temporal Types

`fory::Duration`, `fory::Timestamp`, and `fory::Date` are Fory-owned carrier
types declared by `fory/type/temporal.h`. They support `std::hash` and can be
used as `std::unordered_map` keys.

FDL/codegen fields and dynamic `std::any` values use these Fory carrier types by
default. C++ `std::chrono` temporal types are supported as explicit
serialization and deserialization targets when the caller asks for those types.

### Duration

Signed duration stored as nanoseconds. Construct from any `std::chrono`
duration that converts to `std::chrono::nanoseconds`, and call `to_chrono()`
to get the underlying value back:

```cpp
fory::Duration d(std::chrono::seconds(30));
auto bytes = fory.serialize(d).value();
auto decoded = fory.deserialize<fory::Duration>(bytes).value();

// Convert to/from std::chrono
std::chrono::nanoseconds ns = decoded.to_chrono();
int64_t count = decoded.count();  // total nanoseconds
```

### Timestamp

Point in time since Unix epoch:
Construct from a `fory::Timestamp::ChronoType` time_point or from nanoseconds
since epoch, and call `to_chrono()` to get the value back:

```cpp
using ChronoTs = fory::Timestamp::ChronoType;
auto now = std::chrono::time_point_cast<std::chrono::nanoseconds>(
    std::chrono::system_clock::now());

fory::Timestamp ts(now);
auto bytes = fory.serialize(ts).value();
auto decoded = fory.deserialize<fory::Timestamp>(bytes).value();

// Convert to/from std::chrono
ChronoTs tp = decoded.to_chrono();
std::chrono::nanoseconds since_epoch = decoded.time_since_epoch();
```

### Date

Days since Unix epoch:

```cpp
fory::Date date{18628};  // Days since 1970-01-01

auto bytes = fory.serialize(date).value();
auto decoded = fory.deserialize<fory::Date>(bytes).value();
```

## User-Defined Structs

Any struct can be made serializable with `FORY_STRUCT` and works without registration for concrete declared-type serialization and deserialization:

```cpp
struct Point {
  double x;
  double y;
  double z;
};
FORY_STRUCT(Point, x, y, z);

struct Line {
  Point start;
  Point end;
  std::string label;
};
FORY_STRUCT(Line, start, end, label);
```

## Enum Types

Contiguous zero-based enums work automatically without macros or registration. For sparse or non-zero-based enums, declare `FORY_ENUM` at namespace scope:

```cpp
// Scoped enum (C++11 enum class)
enum class Color { RED = 0, GREEN = 1, BLUE = 2 };

// Unscoped enum with non-contiguous values
enum Priority : int32_t { LOW = -10, NORMAL = 0, HIGH = 10 };
FORY_ENUM(Priority, LOW, NORMAL, HIGH);
// FORY_ENUM must be defined at namespace scope.

// Usage (no registration required for declared-type reads)
Color c = Color::GREEN;
auto bytes = fory.serialize(c).value();
auto decoded = fory.deserialize<Color>(bytes).value();
```

## Unsupported Types

Currently not supported:

- Raw pointers (`T*`) - use smart pointers instead
- Function pointers
- References (`T&`, `const T&`) - by value only

## Related Topics

- [Basic Serialization](basic-serialization.md) - Using these types
- [Type Registration](type-registration.md) - Registering types
- [Cross-Language Interoperability](basic-serialization.md#cross-language-interoperability) - Cross-language compatibility
