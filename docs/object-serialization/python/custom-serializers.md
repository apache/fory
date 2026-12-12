---
title: Custom Serializers
sidebar_position: 8
id: custom-serializers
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

Implement custom serialization logic for specialized types. Custom serializers
always require explicit registration (`register(..., serializer=...)` or
`register_serializer(...)`) before the first root `serialize` or `deserialize`
operation.

## Implementing Custom Serializers

Implement `write/read` once for both Python native and xlang modes:

```python
from dataclasses import dataclass
import pyfory
from pyfory.serializer import Serializer

@dataclass
class Foo:
    f1: int
    f2: str

class FooSerializer(Serializer):
    def __init__(self, type_resolver, cls):
        super().__init__(type_resolver, cls)

    def write(self, write_context, obj: Foo):
        # Custom serialization logic
        write_context.write_varint32(obj.f1)
        write_context.write_string(obj.f2)

    def read(self, read_context):
        # Custom deserialization logic
        f1 = read_context.read_varint32()
        f2 = read_context.read_string()
        return Foo(f1, f2)

f = pyfory.Fory(xlang=False)
f.register(Foo, type_id=100, serializer=FooSerializer(f.type_resolver, Foo))

# Now Foo uses your custom serializer
data = f.dumps(Foo(42, "hello"))
result = f.loads(data)
print(result)  # Foo(f1=42, f2='hello')
```

## Context Read/Write API

### Write Methods

```python
# Integers
write_context.write_int8(value)
write_context.write_int16(value)
write_context.write_int32(value)
write_context.write_int64(value)

# Variable-length integers
write_context.write_varint32(value)
write_context.write_varint64(value)

# Floating point
write_context.write_float32(value)
write_context.write_float64(value)

# Strings and bytes
write_context.write_string(value)
write_context.write_bytes(value)

# Boolean
write_context.write_bool(value)
```

### Read Methods

```python
# Integers
value = read_context.read_int8()
value = read_context.read_int16()
value = read_context.read_int32()
value = read_context.read_int64()

# Variable-length integers
value = read_context.read_varint32()
value = read_context.read_varint64()

# Floating point
value = read_context.read_float32()
value = read_context.read_float64()

# Strings and bytes
value = read_context.read_string()
value = read_context.read_bytes(length)

# Boolean
value = read_context.read_bool()
```

## When to Use Custom Serializers

- External types from other packages
- Types with special serialization requirements
- Existing data format compatibility
- Performance-critical custom encoding
- Types that don't work well with automatic serialization

## Registering Custom Serializers

Complete custom serializer registration before the first root operation (later
registration calls raise `RuntimeError`):

```python
fory = pyfory.Fory(xlang=False)

# Register with type_id
fory.register(MyClass, type_id=100, serializer=MySerializer(fory.type_resolver, MyClass))

# Register with name (for xlang)
fory.register(MyClass, name="com.example.MyClass", serializer=MySerializer(fory.type_resolver, MyClass))

# Or replace a serializer directly
fory.register_serializer(MyClass, MySerializer(fory.type_resolver, MyClass))
```

## Related Topics

- [Type Registration](type-registration.md) - Registration patterns
- [Configuration](configuration.md) - Fory parameters
- [Cross-Language Interoperability](basic-serialization.md#cross-language-interoperability) - type registration and schema rules for xlang
