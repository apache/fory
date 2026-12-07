---
title: Thread Safety
sidebar_position: 13
id: thread-safety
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

This guide covers concurrent usage patterns for Fory Go, including the thread-safe wrapper and best practices for multi-goroutine environments.

## Default Fory Instance

The default `Fory` instance is **not thread-safe**:

```go
f := fory.New(fory.WithXlang(true))

// NOT SAFE: Concurrent access from multiple goroutines
go func() {
    f.Serialize(value1)  // Race condition!
}()
go func() {
    f.Serialize(value2)  // Race condition!
}()
```

### Why Not Thread-Safe?

For performance, Fory reuses internal state:

- Buffer is cleared and reused between calls
- Reference resolvers are reset
- Context objects are recycled

This avoids allocations but requires exclusive access.

## Thread-Safe Wrapper

For concurrent use, use the `threadsafe` package:

```go
import "github.com/apache/fory/go/fory/v2/threadsafe"

// Create thread-safe Fory
f := threadsafe.New()

// Safe for concurrent use
go func() {
    data, _ := f.Serialize(value1)
}()
go func() {
    data, _ := f.Serialize(value2)
}()
```

The wrapper creates instances as needed and reuses them across goroutines.
Each operation exclusively borrows one instance and returns it afterward.
Registered types remain available when garbage collection reclaims cached
instances. Serialized output is copied before returning, so callers can retain
it safely.

### API

```go
// Create thread-safe instance
f := threadsafe.New()

// Instance methods
data, err := f.Serialize(value)
err = f.Deserialize(data, &target)

// Generic functions
data, err := threadsafe.Serialize(f, &value)
err = threadsafe.Deserialize(f, data, &target)

// Global convenience functions (work directly for structs without registration)
data, err := threadsafe.Marshal(&value)
err = threadsafe.Unmarshal(data, &target)
```

## Type Registration

Concrete Go structs, `fory.EnumMarker` enums, and `fory.UnionDescriptor` unions
work with `threadsafe.New()`, `threadsafe.Marshal`, and `threadsafe.Unmarshal`
without registration when deserializing into concrete target pointers (`&target`).

When registration is required (for `any`/interface targets, custom extensions,
unmarked enums/unions, or explicit wire identities), register all types before
the first serialization or deserialization operation. The first operation
permanently freezes the wrapper's registrations, even if that operation fails; a
later registration attempt returns `fory.ErrRegistrationFrozen`.

```go
f := threadsafe.New()

if err := f.RegisterStruct(User{}, 1); err != nil {
    panic(err)
}
if err := f.RegisterStruct(Order{}, 2); err != nil {
    panic(err)
}

// All concurrent operations use the registered types.
go func() {
    data, err := f.Serialize(&User{ID: 1})
    // Use data and handle err.
    _, _ = data, err
}()
```

`RegisterStructByName`, `RegisterEnum`, and `RegisterEnumByName` are also
available directly on the wrapper. Every registered type is available to all
concurrent operations and remains registered across garbage collections.

For custom per-instance initialization, use `NewWithFactory`:

```go
f := threadsafe.NewWithFactory(func() *fory.Fory {
    inner := fory.New()
    if err := inner.RegisterExtension(CustomType{}, 100, newCustomSerializer()); err != nil {
        panic(err)
    }
    return inner
})
```

The factory may be called concurrently as additional instances are needed. It
must return a fresh, identically configured instance on every call, with
registrations completed before returning. Create stateful custom serializers
separately for each instance.

## Zero-Copy Considerations

### Non-Thread-Safe Instance

With the default Fory, returned byte slices are views into the internal buffer:

```go
f := fory.New(fory.WithXlang(true))

data1, _ := f.Serialize(value1)
// data1 is valid

data2, _ := f.Serialize(value2)
// data1 is NOW INVALID (buffer was reused)
```

### Thread-Safe Instance

The thread-safe wrapper copies data automatically:

```go
f := threadsafe.New()

data1, _ := f.Serialize(value1)
data2, _ := f.Serialize(value2)
// Both data1 and data2 are valid (independent copies)
```

This is safer but has allocation overhead.

## Performance Comparison

| Scenario            | Non-Thread-Safe | Thread-Safe            |
| ------------------- | --------------- | ---------------------- |
| Single goroutine    | Fastest         | Slower (pool overhead) |
| Multiple goroutines | Unsafe          | Safe, good scaling     |
| Memory allocations  | Minimal         | Per-call copy          |
| Buffer reuse        | Yes             | Per-pool-instance      |

### Benchmarking

```go
func BenchmarkNonThreadSafe(b *testing.B) {
    f := fory.New()
    user := &User{ID: 1, Name: "Alice"}

    for i := 0; i < b.N; i++ {
        data, _ := f.Serialize(user)
        _ = data
    }
}

func BenchmarkThreadSafe(b *testing.B) {
    f := threadsafe.New()
    user := &User{ID: 1, Name: "Alice"}

    for i := 0; i < b.N; i++ {
        data, _ := f.Serialize(user)
        _ = data
    }
}
```

## Patterns

### Per-Goroutine Instance

For maximum performance with known goroutine count:

```go
func worker(id int) {
    // Each worker has its own Fory instance
    f := fory.New()

    for task := range tasks {
        data, _ := f.Serialize(task)
        process(data)
    }
}

// Start workers
for i := 0; i < numWorkers; i++ {
    go worker(i)
}
```

### Shared Thread-Safe Instance

For dynamic goroutine count or simplicity:

```go
// Single shared instance
var f = threadsafe.New()

func handleRequest(user *User) []byte {
    // Safe from any goroutine
    data, _ := f.Serialize(user)
    return data
}
```

### HTTP Handler Example

```go
var sharedFory = threadsafe.New()

func handler(w http.ResponseWriter, r *http.Request) {
    response := &Response{
        Status: "ok",
        Data:   getData(),
    }

    // Safe: threadsafe.Fory handles concurrency
    data, err := sharedFory.Serialize(response)
    if err != nil {
        http.Error(w, err.Error(), 500)
        return
    }

    w.Header().Set("Content-Type", "application/octet-stream")
    w.Write(data)
}
```

## Common Mistakes

### Sharing Non-Thread-Safe Instance

```go
// WRONG: Race condition
var f = fory.New(fory.WithXlang(true))

func handler1() {
    f.Serialize(value1)  // Race!
}

func handler2() {
    f.Serialize(value2)  // Race!
}
```

**Fix**: Use `threadsafe.New()` or per-goroutine instances.

### Keeping Reference to Buffer

```go
// WRONG: Buffer invalidated on next call
f := fory.New(fory.WithXlang(true))
data, _ := f.Serialize(value1)
savedData := data  // Just copies the slice header!

f.Serialize(value2)  // Invalidates data and savedData
```

**Fix**: Clone the data or use thread-safe wrapper.

```go
// Correct: Clone the data
data, _ := f.Serialize(value1)
savedData := make([]byte, len(data))
copy(savedData, data)

// Or use thread-safe (auto-copies)
f := threadsafe.New()
data, _ := f.Serialize(value1)  // Already copied
```

### Registering Types Concurrently

```go
// RISKY: Concurrent registration
go func() {
    f.RegisterStruct(TypeA{}, 1)
}()
go func() {
    f.Serialize(value)  // May not see TypeA
}()
```

**Fix**: Register all types before the first serialization or deserialization.

## Best Practices

1. **Register types at startup**: Before the first serialization or deserialization
2. **Clone data if keeping references**: With non-thread-safe instance
3. **Use per-worker instances for hot paths**: Eliminates pool contention
4. **Profile before optimizing**: Thread-safe overhead may be negligible

## Related Topics

- [Configuration](configuration.md)
- [Basic Serialization](basic-serialization.md)
- [Troubleshooting](troubleshooting.md)
