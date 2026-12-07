---
title: Troubleshooting
sidebar_position: 90
id: troubleshooting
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

This page covers common issues and their solutions.

## Common Issues

### ImportError with Format Features

```python
# Solution: Install Row format support
pip install pyfory[format]

# Or install from source with format support
pip install -e ".[format]"
```

### Slow Serialization Performance

```python
# Check if Cython acceleration is enabled
import pyfory
print(pyfory.ENABLE_FORY_CYTHON_SERIALIZATION)  # Should be True

# If False, Cython extension may not be compiled correctly
# Reinstall with: pip install --force-reinstall --no-cache-dir pyfory
```

### Cross-Language Compatibility Issues

Pass the expected `target_type` on readers when both sides know the schema:

```python
f = pyfory.Fory(xlang=True)
data = f.serialize(MyClass(...))
result = f.deserialize(data, MyClass)
```

For untyped reads or polymorphic fields, register the same `name` or `type_id`
on every language before the first root operation:

```python
f = pyfory.Fory(xlang=True)
f.register(MyClass, name="com.package.MyClass")  # Use same name in all languages
```

### Circular Reference Errors or Duplicate Data

Enable `ref=True` whenever object identity or cycles matter (in either xlang or Python native mode):

```python
from __future__ import annotations
from dataclasses import dataclass
from typing import Optional
import pyfory

@dataclass
class Node:
    name: str
    next: Optional["Node"] = pyfory.field(default=None, ref=True, nullable=True)

f = pyfory.Fory(xlang=True, ref=True)
node = Node(name="root")
node.next = node

data = f.dumps(node)
result = f.loads(data, Node)
assert result.next is result
```

For arbitrary non-dataclass Python object graphs with circular references, use Python native mode:

```python
import pyfory

f = pyfory.Fory(xlang=False, ref=True, strict=False)

# Example with circular reference
class Node:
    def __init__(self, value):
        self.value = value
        self.next = None

node1 = Node(1)
node2 = Node(2)
node1.next = node2
node2.next = node1  # Circular reference

data = f.dumps(node1)
result = f.loads(data)
assert result.next.next is result  # Circular reference preserved
```

### Schema Evolution Not Working

Keep compatible mode enabled (the default) and pass the evolved target class to `loads` / `deserialize`:

```python
from dataclasses import dataclass
import pyfory

# Version 1: Writer schema
@dataclass
class UserV1:
    name: str
    age: pyfory.Int32

# Version 2: Reader schema with new field
@dataclass
class UserV2:
    name: str
    age: pyfory.Int32
    email: str = "unknown@example.com"  # New field with default

writer = pyfory.Fory(xlang=True)
data = writer.dumps(UserV1("Alice", 30))

# Deserialize V1 payload directly into V2 without registration
reader = pyfory.Fory(xlang=True)
user = reader.loads(data, UserV2)
print(user.email)  # "unknown@example.com"
```

### Type Registration Errors in Strict Mode

Plain `@dataclass` classes, `enum.Enum` subclasses, and typed containers do not
require registration when you pass `target_type` to `deserialize` / `loads`:

```python
f = pyfory.Fory(strict=True)
data = f.serialize(MyDataclass(...))
obj = f.deserialize(data, MyDataclass)
```

For untyped reads (`deserialize(data)` without `target_type`), polymorphic
fields, `typing.Union` dataclass fields, `pyfory.union.Union` subclasses,
custom serializers, or non-dataclass classes, register every required type
**before** the first `serialize` or `deserialize` call:

```python
f = pyfory.Fory(strict=True)
f.register(MyClass, type_id=100)
f.register(AnotherClass, type_id=101)
```

### RuntimeError When Registering After First Use

Calling `register`, `register_type`, `register_union`, or `register_serializer`
after the first root `serialize` or `deserialize` call raises `RuntimeError`,
even if that first operation failed. Complete all registrations right after
constructing the `Fory` or `ThreadSafeFory` instance.

## Debug Mode

Set environment variable BEFORE importing pyfory to disable Cython for debugging:

```python
import os
os.environ['ENABLE_FORY_CYTHON_SERIALIZATION'] = '0'
import pyfory  # Now uses pure Python implementation

# This is useful for:
# 1. Debugging protocol issues
# 2. Understanding serialization behavior
# 3. Development without recompiling Cython
```

## Error Handling

Handle common serialization errors without mutating a frozen `Fory` instance
(registration is permanently frozen once the first root operation starts):

```python
import pyfory
from pyfory.error import TypeNotCompatibleError, TypeUnregisteredError

fory = pyfory.Fory(strict=True)
# Register any polymorphic, custom-serializer, or non-dataclass types here before first use.

try:
    data = fory.dumps(my_object)
except TypeUnregisteredError as e:
    print(f"Type not registered before first use: {e}")
    raise

try:
    # Pass target_type for declared-type deserialization without registration.
    obj = fory.loads(data, User)
except TypeUnregisteredError as e:
    print(f"Target type required or type not registered: {e}")
except TypeNotCompatibleError as e:
    print(f"Schema mismatch: {e}")
except Exception as e:
    print(f"Deserialization failed: {e}")
```

## Development Setup

```bash
git clone https://github.com/apache/fory.git
cd fory/python

# Install dependencies
pip install -e ".[dev,format]"

# Run tests
pytest -v -s .

# Run specific test
pytest -v -s pyfory/tests/test_serializer.py

# Format code
ruff format .
ruff check --fix .
```

## Related Topics

- [Configuration](configuration.md) - Fory parameters
- [Type Registration](type-registration.md) - Registration best practices
- [Configuration](configuration.md#security) - Security configuration
