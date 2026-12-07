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

Fory Go supports a wide range of Go types for serialization. This guide covers all supported types and their cross-language mappings.

## Primitive Types

| Go Type             | Fory TypeId                       | Encoding              | Notes                                    |
| ------------------- | --------------------------------- | --------------------- | ---------------------------------------- |
| `bool`              | `BOOL (1)`                        | 1 byte                |                                          |
| `int8`              | `INT8 (2)`                        | 1 byte, signed        |                                          |
| `int16`             | `INT16 (3)`                       | 2 bytes, signed       | Little-endian                            |
| `int32`             | `VARINT32 (5)` / `INT32 (4)`      | Varint (default)      | Fixed 4-byte with `INT32` tag override   |
| `int64`             | `VARINT64 (7)` / `INT64 (6)`      | Varint (default)      | Fixed (`INT64`) or `TAGGED_INT64 (8)`    |
| `int`               | `VARINT32 (5)` / `VARINT64 (7)`   | Varint                | Platform-dependent (32 or 64 bit)        |
| `uint8` / `byte`    | `UINT8 (9)`                       | 1 byte, unsigned      |                                          |
| `uint16`            | `UINT16 (10)`                     | 2 bytes, unsigned     | Little-endian                            |
| `uint32`            | `VAR_UINT32 (12)` / `UINT32 (11)` | Varuint (default)     | Fixed 4-byte with `UINT32` tag override  |
| `uint64`            | `VAR_UINT64 (14)` / `UINT64 (13)` | Varuint (default)     | Fixed (`UINT64`) or `TAGGED_UINT64 (15)` |
| `float16.Float16`   | `FLOAT16 (17)`                    | 2 bytes               | IEEE 754 binary16                        |
| `bfloat16.BFloat16` | `BFLOAT16 (18)`                   | 2 bytes               | Brain floating point                     |
| `float32`           | `FLOAT32 (19)`                    | 4 bytes               | IEEE 754                                 |
| `float64`           | `FLOAT64 (20)`                    | 8 bytes               | IEEE 754                                 |
| `string`            | `STRING (21)`                     | Length-prefixed UTF-8 |                                          |

### Integer Encoding

Fory uses variable-length integer encoding (varint) for better compression:

- Small values use fewer bytes
- Negative values use ZigZag encoding
- Platform `int` maps to `int32` on 32-bit, `int64` on 64-bit systems

```go
f := fory.New(fory.WithXlang(true))

// All integer types supported
var i8 int8 = 127
var i16 int16 = 32767
var i32 int32 = 2147483647
var i64 int64 = 9223372036854775807

data, _ := f.Serialize(i64)  // Uses varint encoding
```

## Collection Types

### Root And Dynamic Slices

When a slice is serialized as a root or dynamic value, primitive slices use the
dense array wire tags for compact transport. In struct fields, unannotated Go
slices are logical `list<T>` fields; use `fory:"type=array(element=...)"` when a
struct field is dense numeric `array<T>` data.

| Go Type               | Fory TypeId           | Notes                 |
| --------------------- | --------------------- | --------------------- |
| `[]bool`              | `BOOL_ARRAY (45)`     | Optimized encoding    |
| `[]int8`              | `INT8_ARRAY (46)`     | Optimized encoding    |
| `[]int16`             | `INT16_ARRAY (47)`    | Optimized encoding    |
| `[]int32`             | `INT32_ARRAY (48)`    | Optimized encoding    |
| `[]int64`             | `INT64_ARRAY (49)`    | Optimized encoding    |
| `[]uint16`            | `UINT16_ARRAY (51)`   | Optimized encoding    |
| `[]uint32`            | `UINT32_ARRAY (52)`   | Optimized encoding    |
| `[]uint64`            | `UINT64_ARRAY (53)`   | Optimized encoding    |
| `[]float16.Float16`   | `FLOAT16_ARRAY (55)`  | Optimized encoding    |
| `[]bfloat16.BFloat16` | `BFLOAT16_ARRAY (56)` | Optimized encoding    |
| `[]float32`           | `FLOAT32_ARRAY (57)`  | Optimized encoding    |
| `[]float64`           | `FLOAT64_ARRAY (58)`  | Optimized encoding    |
| `[]string`            | `LIST (22)`           | Generic list encoding |
| `[]T`                 | `LIST (22)`           | Any serializable type |
| `[]any`               | `LIST (22)`           | Dynamic elements      |

```go
f := fory.New(fory.WithXlang(true))

// Primitive root slice (optimized dense array payload)
ints := []int32{1, 2, 3, 4, 5}
data, _ := f.Serialize(ints)

// String slices
strs := []string{"a", "b", "c"}
data, _ = f.Serialize(strs)

// Struct slices
users := []User{{ID: 1}, {ID: 2}}
data, _ = f.Serialize(users)

// Dynamic slices
dynamic := []any{1, "hello", true}
data, _ = f.Serialize(dynamic)
```

### Maps

| Go Type              | Fory TypeId | Notes                   |
| -------------------- | ----------- | ----------------------- |
| `map[string]string`  | `MAP (24)`  | Optimized               |
| `map[string]int64`   | `MAP (24)`  | Optimized               |
| `map[string]int32`   | `MAP (24)`  | Optimized               |
| `map[string]int`     | `MAP (24)`  | Optimized               |
| `map[string]float64` | `MAP (24)`  | Optimized               |
| `map[string]bool`    | `MAP (24)`  | Optimized               |
| `map[int32]int32`    | `MAP (24)`  | Optimized               |
| `map[int64]int64`    | `MAP (24)`  | Optimized               |
| `map[int]int`        | `MAP (24)`  | Optimized               |
| `map[string]any`     | `MAP (24)`  | Dynamic values          |
| `map[any]any`        | `MAP (24)`  | Dynamic keys and values |

```go
f := fory.New(fory.WithXlang(true))

// String key maps
m1 := map[string]string{"key": "value"}
m2 := map[string]int64{"count": 42}

// Integer key maps
m3 := map[int32]int32{1: 100, 2: 200}

// Dynamic maps
m4 := map[string]any{
    "name": "Alice",
    "age":  int64(30),
}
```

### Sets

Fory provides a generic `Set[T]` type (`SET (23)`, backed by `map[T]struct{}` for zero memory overhead):

```go
// Create a set of strings
s := fory.NewSet[string]()
s.Add("a", "b", "c")

// Check membership
if s.Contains("a") {
    fmt.Println("found")
}

// Serialize
data, _ := f.Serialize(s)
```

## Time And Decimal Types

| Go Type         | Fory TypeId      | Notes                       |
| --------------- | ---------------- | --------------------------- |
| `time.Duration` | `DURATION (39)`  | Nanosecond precision        |
| `time.Time`     | `TIMESTAMP (40)` | Nanosecond precision        |
| `fory.Date`     | `DATE (41)`      | Naive calendar date         |
| `fory.Decimal`  | `DECIMAL (42)`   | Arbitrary-precision decimal |

```go
import "time"

f := fory.New()

// Timestamp
t := time.Now()
data, _ := f.Serialize(t)

// Duration
d := 5 * time.Second
data, _ = f.Serialize(d)
```

## Struct Types

| Category          | Fory TypeId              | Notes                                                              |
| ----------------- | ------------------------ | ------------------------------------------------------------------ |
| Unbound Struct    | `STRUCT (28)`            | Unregistered non-evolving struct (no wire registration identity)   |
| Typed Struct      | `TYPED_STRUCT (29)`      | Non-evolving struct registered by numeric user type ID             |
| Named Struct      | `NAMED_STRUCT (30)`      | Non-evolving struct registered by namespace and type name          |
| Compatible Struct | `COMPATIBLE_STRUCT (31)` | Evolving struct carrying shared TypeDef (unbound, by ID, or named) |

### Struct Requirements

1. **Exported fields only**: Fields starting with uppercase are serialized
2. **Supported field types**: All types listed in this document
3. **Pointer root**: Root structs must be passed by pointer (`&user`) to `Serialize`
4. **Declared-type reads need no registration**: Concrete structs (including nested and generic structs) round-trip into `&result` without registration; register types only for `any`/interface reads or explicit wire identities

```go
type User struct {
    ID       int64   // Serialized
    Name     string  // Serialized
    Age      int32   // Serialized
    password string  // NOT serialized (unexported)
}

f := fory.New()

user := &User{ID: 1, Name: "Alice", Age: 30, password: "secret"}
data, _ := f.Serialize(user)

var out User
_ = f.Deserialize(data, &out)
```

### Nested Structs

```go
type Address struct {
    Street  string
    City    string
    Country string
}

type Company struct {
    Name    string
    Address Address
    Founded int32
}

f := fory.New()
data, _ := f.Serialize(&Company{
    Name:    "Acme",
    Address: Address{Street: "1 Main St", City: "NYC", Country: "USA"},
    Founded: 2020,
})
var out Company
_ = f.Deserialize(data, &out)
```

## Pointer Types

| Go Type | Behavior                                 |
| ------- | ---------------------------------------- |
| `*T`    | Nil-able, reference tracked (if enabled) |
| `**T`   | Nested pointers supported                |

```go
f := fory.New(fory.WithTrackRef(true))

type Node struct {
    Value int32
    Left  *Node
    Right *Node
}

root := &Node{
    Value: 1,
    Left:  &Node{Value: 2},
    Right: &Node{Value: 3},
}

data, _ := f.Serialize(root)
var out *Node
_ = f.Deserialize(data, &out)
```

### Nil Handling

```go
var ptr *User = nil
data, _ := f.Serialize(ptr)

var result *User
f.Deserialize(data, &result)
// result == nil
```

## Interface Types

| Go Type              | Fory TypeId   | Notes                                                         |
| -------------------- | ------------- | ------------------------------------------------------------- |
| `any` / Go interface | `UNKNOWN (0)` | Dynamic declared slot; wire encodes the concrete runtime type |

```go
f := fory.New()

// Serialize any holding a built-in value
var value any = "hello"
data, _ := f.Serialize(value)

var result any
_ = f.Deserialize(data, &result)
// result = "hello" (string)
```

For interfaces or `any` holding concrete structs, register every concrete struct type before the first root operation:

```go
type Shape interface {
    Area() float64
}

type Circle struct {
    Radius float64
}

func (c Circle) Area() float64 {
    return 3.14159 * c.Radius * c.Radius
}

f := fory.New()
_ = f.RegisterStruct(Circle{}, 1)

var shape Shape = Circle{Radius: 5.0}
data, _ := f.Serialize(shape)
```

## Union Types

| Category    | Fory TypeId        | Notes                                                          |
| ----------- | ------------------ | -------------------------------------------------------------- |
| Union       | `UNION (35)`       | Unregistered union implementing `fory.UnionDescriptor`         |
| Typed Union | `TYPED_UNION (36)` | Union registered by numeric user type ID (`RegisterUnion`)     |
| Named Union | `NAMED_UNION (37)` | Union registered by namespace and name (`RegisterUnionByName`) |

Implement `UnionMarker`, `UnionGetter`, `UnionSetter`, and `UnionDescriptor` (`ForyUnionCases() []UnionCase`) to serialize and deserialize a union into a concrete target pointer without registration, or register a `fory.NewUnionSerializer(...)` via `RegisterUnion` / `RegisterUnionByName`. See [Type Registration](type-registration.md#union-registration).

## Binary Data

| Go Type  | Fory TypeId   | Notes                 |
| -------- | ------------- | --------------------- |
| `[]byte` | `BINARY (43)` | Variable-length bytes |

```go
f := fory.New()

data := []byte{0x01, 0x02, 0x03, 0x04}
serialized, _ := f.Serialize(data)

var result []byte
_ = f.Deserialize(serialized, &result)
```

## Enum Types

| Category   | Fory TypeId       | Notes                                                        |
| ---------- | ----------------- | ------------------------------------------------------------ |
| Enum       | `ENUM (25)`       | Unregistered enum implementing `fory.EnumMarker`             |
| Typed Enum | `TYPED_ENUM (26)` | Enum registered by numeric user type ID (`RegisterEnum`)     |
| Named Enum | `NAMED_ENUM (27)` | Enum registered by namespace and name (`RegisterEnumByName`) |

Go uses integer-based types for enums. Implement `fory.EnumMarker` (`ForyEnumMarker()`) so an enum serializes unregistered as a Fory `ENUM` (`uint32` ordinal in `0..math.MaxUint32`):

```go
type Status int32

func (Status) ForyEnumMarker() {}

const (
    StatusPending  Status = 0
    StatusActive   Status = 1
    StatusComplete Status = 2
)

f := fory.New()
data, _ := f.Serialize(StatusActive)

var status Status
_ = f.Deserialize(data, &status)
```

Plain named integer types without `ForyEnumMarker()` (such as `type Balance int64`) preserve their underlying integer encoding rather than enum ordinal encoding. For unmarked enums or dynamic `any` reads, use `RegisterEnum` or `RegisterEnumByName`.

## Xlang Type Mapping

| Go Type         | Java       | Python    | C++                | Rust           |
| --------------- | ---------- | --------- | ------------------ | -------------- |
| `bool`          | boolean    | bool      | bool               | bool           |
| `int8`          | byte       | int       | int8_t             | i8             |
| `int16`         | short      | int       | int16_t            | i16            |
| `int32`         | int        | int       | int32_t            | i32            |
| `int64`         | long       | int       | int64_t            | i64            |
| `float32`       | float      | float     | float              | f32            |
| `float64`       | double     | float     | double             | f64            |
| `string`        | String     | str       | std::string        | String         |
| `[]T`           | `List<T>`  | list      | `std::vector<T>`   | `Vec<T>`       |
| `map[K]V`       | `Map<K,V>` | dict      | std::unordered_map | `HashMap<K,V>` |
| `time.Time`     | Instant    | datetime  | -                  | -              |
| `time.Duration` | Duration   | timedelta | -                  | -              |

See [Cross-Language Interoperability](basic-serialization.md#cross-language-interoperability) for detailed mapping.

## Unsupported Types

The following Go types are **not supported**:

- Channels (`chan T`)
- Functions (`func()`)
- Complex numbers (`complex64`, `complex128`)
- Unsafe pointers (`unsafe.Pointer`)

Attempting to serialize these types will result in an error.

## Related Topics

- [Type Registration](type-registration.md)
- [Cross-Language Interoperability](basic-serialization.md#cross-language-interoperability)
- [References](references.md)
