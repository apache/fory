<!--
Licensed to the Apache Software Foundation (ASF) under one
or more contributor license agreements.  See the NOTICE file
distributed with this work for additional information
regarding copyright ownership.  The ASF licenses this file
to you under the Apache License, Version 2.0 (the
"License"); you may not use this file except in compliance
with the License.  You may obtain a copy of the License at

  http://www.apache.org/licenses/LICENSE-2.0

Unless required by applicable law or agreed to in writing,
software distributed under the License is distributed on an
"AS IS" BASIS, WITHOUT WARRANTIES OR CONDITIONS OF ANY
KIND, either express or implied.  See the License for the
specific language governing permissions and limitations
under the License.
-->

# Apache Fory™ Go

Fory is a blazingly fast multi-language serialization framework powered by just-in-time compilation and zero-copy.

## Installation

**Requirements**: Go 1.25 or later

```bash
go get github.com/apache/fory/go/fory/v2
```

## Quick Start

```go
package main

import (
    "fmt"
    "github.com/apache/fory/go/fory/v2"
)

type User struct {
    ID   int64
    Name string
    Age  int32
}

func main() {
    // Create a Fory instance (xlang and compatible mode enabled by default).
    f := fory.New()

    // Serialize (structs must be passed by pointer)
    user := &User{ID: 1, Name: "Alice", Age: 30}
    data, err := f.Serialize(user)
    if err != nil {
        panic(err)
    }
    fmt.Printf("Serialized %d bytes\n", len(data))

    // Deserialize directly into a concrete target without registration
    var result User
    if err := f.Deserialize(data, &result); err != nil {
        panic(err)
    }
    fmt.Printf("Deserialized: %+v\n", result)
}
```

## Supported Types

### Basic Data Types

- `bool`
- `int8`, `int16`, `int32`, `int64`, `int`
- `uint8` (byte), `uint16`, `uint32`, `uint64`
- `float32`, `float64`
- `string`

### Collection Types

- `[]bool`, `[]int16`, `[]int32`, `[]int64`
- `[]float32`, `[]float64`
- `[]string`
- `[]any` (dynamic slice)
- `map[string]string`, `map[int]int`, `map[string]int`, and more

### Time Types

- `time.Time`
- `time.Duration`

## Configuration Options

Fory Go supports configuration through functional options:

```go
// Enable reference tracking for circular references
f := fory.New(fory.WithTrackRef(true))

// Native mode for Go-only payloads. Use this when both sides are Go and the
// payload should follow Go's native type system.
f := fory.New(fory.WithXlang(false))

// Same-schema optimization for Go-only payloads
f := fory.New(fory.WithXlang(false), fory.WithCompatible(false))

// Set maximum nesting depth
f := fory.New(fory.WithMaxDepth(20))

// Set maximum estimated graph memory for one root read
f := fory.New(fory.WithMaxGraphMemoryBytes(256 * 1024 * 1024))
// The value must be positive.

// Combine multiple options
f := fory.New(
    fory.WithXlang(true),
    fory.WithTrackRef(true),
    fory.WithMaxDepth(20),
    fory.WithMaxGraphMemoryBytes(256 * 1024 * 1024),
)
```

## Cross-Language Serialization

Fory Go enables seamless data exchange with Java, Python, C++, Rust, and JavaScript. Concrete struct payloads interoperate across languages without registration when the reader supplies the target type:

```go
// Go
f := fory.New()
data, _ := f.Serialize(&User{ID: 1, Name: "Alice"})
// 'data' can be deserialized into User by Java, Python, Rust, etc.
```

Register types (`RegisterStruct` / `RegisterStructByName`) when either peer reads into dynamic/polymorphic targets (`any` or interfaces) or uses custom extension serializers.

## Thread Safety

The default Fory instance is not thread-safe. For concurrent use:

```go
import (
    "github.com/apache/fory/go/fory/v2"
    "github.com/apache/fory/go/fory/v2/threadsafe"
)

f := threadsafe.New(fory.WithXlang(true))

// Safe for concurrent use
go func() { f.Serialize(value1) }()
go func() { f.Serialize(value2) }()

// Or use the global thread-safe convenience helpers directly for structs
data, _ := threadsafe.Marshal(&User{ID: 1, Name: "Alice"})
var decoded User
_ = threadsafe.Unmarshal(data, &decoded)
```

## Documentation

For comprehensive documentation, see the [Fory Go Guide](https://fory.apache.org/docs/object-serialization/go/).

Topics covered:

- [Configuration](https://fory.apache.org/docs/object-serialization/go/configuration) - Options and settings
- [Basic Serialization](https://fory.apache.org/docs/object-serialization/go/basic-serialization) - Core APIs and usage patterns
- [Type Registration](https://fory.apache.org/docs/object-serialization/go/type-registration) - Registering types for serialization
- [Supported Types](https://fory.apache.org/docs/object-serialization/go/supported-types) - Complete type support reference
- [References](https://fory.apache.org/docs/object-serialization/go/references) - Circular references and shared objects
- [Schema Evolution](https://fory.apache.org/docs/object-serialization/go/schema-evolution) - Forward/backward compatibility
- [Basic Serialization](https://fory.apache.org/docs/object-serialization/go/basic-serialization) - Default xlang APIs and interoperability
- [Thread Safety](https://fory.apache.org/docs/object-serialization/go/thread-safety) - Concurrent usage patterns
- [Troubleshooting](https://fory.apache.org/docs/object-serialization/go/troubleshooting) - Common issues and solutions
