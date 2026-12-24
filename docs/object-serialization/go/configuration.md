---
title: Configuration
sidebar_position: 4
id: configuration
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

Fory Go uses a functional options pattern for configuration. This allows you to customize serialization behavior while maintaining sensible defaults.

## Creating a Fory Instance

### Default Configuration

```go
import "github.com/apache/fory/go/fory/v2"

f := fory.New(fory.WithXlang(true))
```

Default settings:

| Option                          | Default   | Description                                              |
| ------------------------------- | --------- | -------------------------------------------------------- |
| TrackRef                        | false     | Reference tracking disabled                              |
| MaxDepth                        | 20        | Maximum nesting depth                                    |
| IsXlang                         | true      | Xlang mode enabled                                       |
| Compatible                      | true      | Compatible schema-evolution metadata enabled             |
| MaxGraphMemoryBytes             | 134217728 | Approximate graph-memory gate per root read              |
| MaxUnbackedContainerItems       | 8192      | Unbacked collection/map work per root read               |
| MaxTypeFields                   | 512       | Max fields in one received struct metadata body          |
| MaxTypeMetaBytes                | 4096      | Max encoded bytes in one received metadata body          |
| MaxSchemaVersionsPerType        | 10        | Max cached remote metadata versions for one logical type |
| MaxAverageSchemaVersionsPerType | 3         | Average cached remote metadata versions across types     |

### With Options

```go
f := fory.New(
    fory.WithXlang(true),
    fory.WithTrackRef(true),
    fory.WithMaxDepth(10),
    fory.WithMaxGraphMemoryBytes(128 * 1024 * 1024),
    fory.WithMaxUnbackedContainerItems(8192),
    fory.WithMaxTypeFields(512),
    fory.WithMaxTypeMetaBytes(4096),
    fory.WithMaxSchemaVersionsPerType(10),
    fory.WithMaxAverageSchemaVersionsPerType(3),
)
```

## Configuration

### WithTrackRef

Enable reference tracking to handle circular references and shared objects:

```go
f := fory.New(fory.WithTrackRef(true))
```

**When enabled:**

- Objects appearing multiple times are serialized once
- Circular references are handled correctly
- Per-field `fory:"ref"` tags take effect
- Adds overhead for tracking object identity

**When disabled (default):**

- Each object occurrence is serialized independently
- Circular references cause stack overflow or max depth error
- Per-field `fory:"ref"` tags are ignored
- Better performance for simple data structures

**Use reference tracking when:**

- Data contains circular references
- Same object is referenced multiple times
- Serializing graph structures (trees with parent pointers, linked lists with cycles)

See [References](references.md) for details.

### WithCompatible

Compatible mode is enabled by default in both xlang and native mode. Set
`WithCompatible(false)` only when every reader and writer always uses the same schema and you want
faster serialization and smaller size:

```go
f := fory.New(fory.WithCompatible(false))
```

**When enabled:**

- Type metadata is written to serialized data
- Supports adding/removing fields between versions
- Field names or ids are used for matching (order-independent)
- Larger serialized output due to metadata

**When disabled:**

- Faster serialization and smaller size
- Fields matched by sorted order
- Requires consistent struct definitions across all services

For xlang payloads, use `WithCompatible(false)` only after verifying that every language uses the same schema, or when native types are generated from Fory schema IDL. See [Schema Evolution](schema-evolution.md) for details.

### WithMaxDepth

Set the maximum nesting depth to prevent stack overflow:

```go
f := fory.New(fory.WithMaxDepth(30))
```

- Default: 20
- Protects against deeply nested, recursive structures or malicious data
- Serialization fails with error when exceeded

### WithMaxGraphMemoryBytes

Set an approximate graph-memory gate for one root deserialization:

```go
f := fory.New(fory.WithMaxGraphMemoryBytes(256 * 1024 * 1024))
```

The estimate mainly covers materialized slices, maps, sets, arrays, structs, and objects. It skips
leaf values such as strings, binary data, primitive scalars, and dense primitive arrays, so actual
process memory can be higher than this value.

The default limit is a fixed `128 MiB` for all root input forms. A positive value overrides the
default. Explicit non-positive values are rejected when the Fory instance is created. Graph memory
reservation complements byte-availability checks; it does not replace them. Skipped leaf values are
still gated by remaining input bytes: if the unread input does not contain enough bytes, Fory will
not read or create that leaf value.

### WithMaxUnbackedContainerItems

Limit collection elements and map entries whose repeated read bodies do not
consume proportional input during one root deserialization:

```go
f := fory.New(fory.WithMaxUnbackedContainerItems(8192))
```

The default is `8192`; zero is a strict limit.

### WithMaxTypeFields

Set the maximum fields accepted in one received remote struct metadata body:

```go
f := fory.New(fory.WithMaxTypeFields(512))
```

### WithMaxTypeMetaBytes

Set the maximum encoded body bytes accepted for one received TypeDef body,
excluding the 8-byte header and any extended-size varint:

```go
f := fory.New(fory.WithMaxTypeMetaBytes(4096))
```

### WithMaxSchemaVersionsPerType

Set the maximum cached remote metadata versions for one logical type:

```go
f := fory.New(fory.WithMaxSchemaVersionsPerType(10))
```

Schema-version limits bound cached metadata only. When a schema-version or
logical-type cache limit is reached, valid data still deserializes after full
metadata validation, without caching the new schema. Repeated reads of an
uncached schema may cost more; existing cached schemas remain reusable.

### WithMaxAverageSchemaVersionsPerType

Set the average cached remote metadata versions across cached remote types.
The effective global floor is `8192` schemas:

```go
f := fory.New(fory.WithMaxAverageSchemaVersionsPerType(3))
```

### WithXlang

Select the wire mode:

```go
native := fory.New(fory.WithXlang(false))
xlang := fory.New(fory.WithXlang(true))
```

**When enabled:**

- Uses cross-language type system
- Compatible with Java, Python, C++, Rust, JavaScript/TypeScript, C#, Swift,
  Dart, Scala, and Kotlin
- Type IDs follow xlang specification

**When disabled:**

- Go-native serialization mode
- Supports more Go-native type behavior
- Not wire-compatible with other Fory implementation families

## Thread Safety

The default `Fory` instance is **NOT thread-safe**. For concurrent use, use the thread-safe wrapper:

```go
import (
    "github.com/apache/fory/go/fory/v2"
    "github.com/apache/fory/go/fory/v2/threadsafe"
)

// Create thread-safe Fory with same options
f := threadsafe.New(
    fory.WithXlang(true),
    fory.WithTrackRef(true),
)

// Safe for concurrent use from multiple goroutines
go func() {
    data, _ := f.Serialize(value1)
    // data is already copied, safe to use after return
}()
go func() {
    data, _ := f.Serialize(value2)
}()
```

The thread-safe wrapper:

- Creates instances as needed and reuses them across goroutines
- Automatically copies serialized data before returning
- Accepts the same configuration options as `fory.New()`

### Global Thread-Safe Instance

For convenience, the `threadsafe` package provides global functions that work directly for concrete structs without registration:

```go
import "github.com/apache/fory/go/fory/v2/threadsafe"

// Uses a global thread-safe instance with default configuration
data, err := threadsafe.Marshal(&myValue)
err = threadsafe.Unmarshal(data, &result)
```

See [Thread Safety](thread-safety.md) for details.

## Buffer Management

### Zero-Copy Behavior

The default `Fory` instance reuses its internal buffer:

```go
f := fory.New(fory.WithXlang(true))

data1, _ := f.Serialize(value1)
// WARNING: data1 becomes invalid after next Serialize call!
data2, _ := f.Serialize(value2)
// data1 now points to invalid memory

// To keep the data, copy it:
safeCopy := make([]byte, len(data1))
copy(safeCopy, data1)
```

The thread-safe wrapper automatically copies data, so this is not a concern:

```go
f := threadsafe.New(fory.WithXlang(true))
data1, _ := f.Serialize(value1)
data2, _ := f.Serialize(value2)
// Both data1 and data2 are valid
```

### Manual Buffer Control

For high-throughput scenarios, you can manage buffers manually:

```go
f := fory.New(fory.WithXlang(true))
buf := fory.NewByteBuffer(nil)

// Serialize to existing buffer
err := f.SerializeTo(buf, value)

// Get serialized data
data := buf.GetByteSlice(0, buf.WriterIndex())

// Process data...

// Reset for next use
buf.Reset()
```

## Configuration Examples

### Simple Xlang Data

For simple structs without circular references:

```go
f := fory.New()

type Config struct {
    Host string
    Port int32
}

data, _ := f.Serialize(&Config{Host: "localhost", Port: 8080})
var out Config
_ = f.Deserialize(data, &out)
```

### Graph Structures

For data with circular references:

```go
f := fory.New(fory.WithTrackRef(true))

type Node struct {
    Value int32
    Next  *Node `fory:"ref"`
}

n1 := &Node{Value: 1}
n2 := &Node{Value: 2}
n1.Next = n2
n2.Next = n1  // Circular reference

data, _ := f.Serialize(n1)
var out *Node
_ = f.Deserialize(data, &out)
```

### Schema Evolution

For data that may evolve over time:

```go
// V1: original struct
type UserV1 struct {
    ID   int64
    Name string
}

// V2: added Email field
type UserV2 struct {
    ID    int64
    Name  string
    Email string  // New field
}

// Serialize with V1 in native mode. Compatible mode is the default.
f1 := fory.New(fory.WithXlang(false))
data, _ := f1.Serialize(&UserV1{ID: 1, Name: "Alice"})

// Deserialize into V2 - Email will have zero value
f2 := fory.New(fory.WithXlang(false))
var user UserV2
_ = f2.Deserialize(data, &user)
```

### High-Performance Concurrent

For concurrent high-throughput scenarios:

```go
type Request struct {
    ID      int64
    Payload string
}

f := threadsafe.New(
    fory.WithXlang(true),
    fory.WithMaxDepth(30),
)

// Process requests concurrently
for req := range requests {
    go func(r Request) {
        data, _ := f.Serialize(&r)
        sendResponse(data)
    }(req)
}
```

## Best Practices

1. **Reuse Fory instances**: Creating a Fory instance involves initialization overhead. Create once and reuse.

2. **Use thread-safe wrapper for concurrency**: Never share a non-thread-safe Fory instance across goroutines.

3. **Enable reference tracking only when needed**: It adds overhead for tracking object identity.

4. **Copy serialized data if keeping it**: With the default Fory, the returned byte slice is invalidated on the next operation.

5. **Set appropriate max depth**: Increase for deeply nested structures, but be aware of memory usage.

6. **Keep compatible mode for evolving schemas**: Use the default when struct definitions may change between service versions.

## Security

See [Go Security](security.md) for trust boundaries, safe reader configuration, and verification.

## Related Topics

- [Basic Serialization](basic-serialization.md)
- [References](references.md)
- [Schema Evolution](schema-evolution.md)
- [Thread Safety](thread-safety.md)
