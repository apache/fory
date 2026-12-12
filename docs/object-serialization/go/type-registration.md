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

Declared-type serialization and deserialization work **without registration**
for Go structs, marked enums (`fory.EnumMarker`), and self-describing unions
(`fory.UnionDescriptor`) whenever the reader deserializes into a concrete Go
target pointer (`&out`).

## Declared-Type Deserialization Without Registration

Concrete Go structs (including nested structs, generic structs, slices, arrays,
maps, `Set[T]`, and `optional.Optional[T]`), enums implementing
`fory.EnumMarker`, and unions implementing `fory.UnionDescriptor` round-trip
without registration in both xlang and native (`fory.WithXlang(false)`) modes,
with either compatible (`WithCompatible(true)`) or schema-consistent
(`WithCompatible(false)`) serialization, and with `WithTrackRef(true)`:

```go
type User struct {
    ID   int64
    Name string
}

f := fory.New()
data, err := f.Serialize(&User{ID: 1, Name: "Alice"})
if err != nil {
    panic(err)
}

var out User
if err := f.Deserialize(data, &out); err != nil {
    panic(err)
}
```

## When Registration Is Required

Register types upfront before the first root serialization or deserialization
operation when you need:

1. **Polymorphic / interface / `any` targets**: deserializing into `var out any`,
   `[]any`, `map[string]any`, or a Go interface field (such as `Shape`).
2. **Extension types / custom serializers**: types serialized via
   `RegisterExtension` or `RegisterExtensionByName`.
3. **Enums without `fory.EnumMarker`**: integer-based enum types that do not
   implement `ForyEnumMarker()`.
4. **Unions without `fory.UnionDescriptor`**: union types that do not implement
   `ForyUnionCases()`.
5. **Explicit wire IDs or names**: when another peer performs untyped or dynamic
   deserialization without specifying a concrete target type.

## Struct Registration

### Register by ID

Register a struct with a numeric type ID for compact wire identity:

```go
type User struct {
    ID   int64
    Name string
}

f := fory.New()
err := f.RegisterStruct(User{}, 1)
if err != nil {
    panic(err)
}
```

**ID Guidelines**:

- IDs must be unique within your application
- IDs must be consistent across all languages for dynamic or untyped cross-language reads
- Use the same ID for the same type in serializer and deserializer when reading dynamically

### Register by Name

Register a struct with a type name string. This is more flexible than numeric IDs when coordinating across teams:

```go
f := fory.New()
err := f.RegisterStructByName(User{}, "example.User")
if err != nil {
    panic(err)
}
```

**Name Guidelines**:

- Use fully-qualified names following `namespace.TypeName` convention
- Names must be unique and consistent across all languages for dynamic or untyped reads
- Names are case-sensitive

## Enum Registration

Go defines enums as integer-based named types.

### Unregistered Enums with `fory.EnumMarker`

Implement `fory.EnumMarker` (`ForyEnumMarker()`) on an integer-based type so
Fory serializes it as an unregistered Fory `ENUM` (`uint32` ordinals in
`0..math.MaxUint32`) without registration:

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

Plain named integer types that do **not** implement `fory.EnumMarker` (for
example, `type Balance int64`) keep their underlying integer wire encoding
rather than enum ordinal encoding.

### Register by ID

For unmarked enum types or dynamic/polymorphic reads, register the enum with a
numeric ID:

```go
type Status int32

const (
    StatusPending  Status = 0
    StatusActive   Status = 1
    StatusComplete Status = 2
)

f := fory.New()
err := f.RegisterEnum(Status(0), 1)
```

### Register by Name

```go
err := f.RegisterEnumByName(Status(0), "example.Status")
```

## Union Registration

### Unregistered Unions with `fory.UnionDescriptor`

Implement `fory.UnionMarker`, `fory.UnionGetter`, `fory.UnionSetter`, and
`fory.UnionDescriptor` (`ForyUnionCases() []fory.UnionCase`) to serialize and
deserialize a Go union into a concrete target pointer without registration:

```go
type Payload struct {
    caseID uint32
    value  any
}

func (Payload) ForyUnionMarker() {}
func (p Payload) ForyUnionGet() (uint32, any) {
    return p.caseID, p.value
}
func (p *Payload) ForyUnionSet(caseID uint32, value any) {
    p.caseID = caseID
    p.value = value
}
func (Payload) ForyUnionCases() []fory.UnionCase {
    return []fory.UnionCase{
        {ID: 0, Type: reflect.TypeOf(int32(0)), TypeID: fory.VARINT32},
        {ID: 1, Type: reflect.TypeOf(User{}), TypeID: fory.COMPATIBLE_STRUCT},
    }
}
```

### Register Union by ID or Name

For unions without `ForyUnionCases()` or for dynamic `any`/interface reads,
register the union with a `fory.NewUnionSerializer(...)`:

```go
unionSer := fory.NewUnionSerializer(
    fory.UnionCase{ID: 0, Type: reflect.TypeOf(int32(0)), TypeID: fory.VARINT32},
    fory.UnionCase{ID: 1, Type: reflect.TypeOf(User{}), TypeID: fory.COMPATIBLE_STRUCT},
)

// Register by ID
err := f.RegisterUnion(Payload{}, 10, unionSer)

// Or register by name
err = f.RegisterUnionByName(Payload{}, "example.Payload", unionSer)
```

## Extension Types

For types requiring custom serialization logic, register as extension types with a custom serializer:

```go
f := fory.New()

// Register by ID
err := f.RegisterExtension(CustomType{}, 1, &CustomSerializer{})

// Or register by name
err = f.RegisterExtensionByName(CustomType{}, "example.Custom", &CustomSerializer{})
```

See [Custom Serializers](custom-serializers.md) for details on implementing the `ExtensionSerializer` interface.

## Registration Scope

Registration tables are per-`Fory`-instance, so dynamic/polymorphic reads
(`any`, Go interfaces), unmarked enums, unregistered-descriptor unions, and
extension types must be registered on every instance that decodes them
dynamically:

```go
f1 := fory.New()
f2 := fory.New()

f1.RegisterStruct(User{}, 1)
data, _ := f1.Serialize(&User{ID: 1, Name: "Alice"})

// Typed deserialization into a concrete target works even when User is NOT registered on f2:
var user User
_ = f2.Deserialize(data, &user)

// Dynamic deserialization into `any` requires matching registration on f2:
var dyn any
// f2.Deserialize(data, &dyn) fails unless f2 also registers User with ID 1.
```

### Asymmetric Registration Interoperability

Writers and readers do not need to share the same registration mode when the
reader passes a concrete target pointer (`&out`). Payloads written unregistered,
registered by numeric ID, or registered by name all interoperate when decoded
into `&out`. Matching IDs or names are required only when deserializing into
`any`, Go interfaces, or untyped remote peers.

## Registration Timing

Complete all registrations on a `Fory` (or `threadsafe.Fory`) instance before
its first root `Serialize` or `Deserialize` call. Starting the first root
operation permanently freezes registration on that instance, even if that
operation fails. Any later registration attempt returns
`fory.ErrRegistrationFrozen`:

```go
f := fory.New()

// Register before the first root operation
if err := f.RegisterStruct(User{}, 1); err != nil {
    panic(err)
}

data, _ := f.Serialize(&User{ID: 1, Name: "Alice"})

// Later registration fails with fory.ErrRegistrationFrozen
err := f.RegisterStruct(Order{}, 2) // errors.Is(err, fory.ErrRegistrationFrozen) == true
```

## Nested Type Registration

Concrete typed deserialization handles nested structs automatically without
registration. Register nested structs only when the object graph is read into
`any`/interface targets or when a remote peer performs untyped deserialization:

```go
type Address struct {
    City    string
    Country string
}

type Person struct {
    Name    string
    Address Address
}

// Required only for dynamic/interface reads or explicit wire identities
f := fory.New()
f.RegisterStruct(Address{}, 1)
f.RegisterStruct(Person{}, 2)
```

## Xlang Registration

When deserializing into concrete target types across languages, registration is
optional. When either peer performs untyped or polymorphic reads, register
matching IDs or names across every language:

### Using IDs

All languages use the same numeric ID:

**Go**:

```go
f.RegisterStruct(User{}, 1)
```

**Java**:

```java
fory.register(User.class, 1);
```

**Python**:

```python
fory.register(User, type_id=1)
```

### Using Names

All languages use the same type name:

**Go**:

```go
f.RegisterStructByName(User{}, "example.User")
```

**Java**:

```java
fory.register(User.class, "example.User");
```

**Python**:

```python
fory.register_type(User, name="example.User")
```

**Rust**:

```rust
use fory::{Fory, ForyStruct};

#[derive(ForyStruct)]
struct User {
    id: i64,
    name: String,
}

let mut fory = Fory::default();
fory.register_by_name::<User>("example.User")?;
```

## Best Practices

1. **Skip registration for concrete typed payloads**: Deserialize directly into concrete struct pointers (`&out`) unless polymorphism, extensions, or untyped peers require wire identity
2. **Register early**: Complete all needed registrations at startup before the first root operation
3. **Be consistent for dynamic reads**: Use the same ID or name across all languages and instances when reading into `any` or interfaces
4. **Prefer IDs for performance**: Numeric IDs have lower serialization overhead than names
5. **Use `EnumMarker` for Go enums**: Implement `ForyEnumMarker()` on enum types so they encode as `ENUM` without registration while plain named integers retain integer encoding

## Common Errors

### Unregistered Type on Dynamic Read

```
error: unknown type encountered
```

**Solution**: Deserialize into a concrete target pointer (`f.Deserialize(data, &user)`), or register the type before the first root operation if reading into `any` or an interface.

### Registration Frozen (`fory.ErrRegistrationFrozen`)

```
fory: registration is frozen after serialization or deserialization has started
```

**Solution**: Move all `Register*` calls before the first `Serialize`, `Deserialize`, `Marshal`, or `Unmarshal` call on that instance.

### ID/Name Mismatch

When performing dynamic/untyped reads, data serialized with one ID or name cannot be resolved if registered with a different ID or name.

**Solution**: Use consistent IDs or names across serializer and deserializer, or deserialize into a concrete target pointer.

### Duplicate Registration

Two types registered with the same ID will conflict.

**Solution**: Ensure unique IDs for each type.

## Related Topics

- [Basic Serialization](basic-serialization.md)
- [Cross-Language Interoperability](basic-serialization.md#cross-language-interoperability)
- [Supported Types](supported-types.md)
- [Troubleshooting](troubleshooting.md)
