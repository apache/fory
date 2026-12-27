---
title: Schema Evolution
sidebar_position: 6
id: schema-evolution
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

Apache Fory™ supports schema evolution in compatible mode, allowing fields to be added or removed
while maintaining compatibility. Compatible mode is enabled by default in both xlang and native mode.

Compatible readers also tolerate selected scalar field type changes when the value is lossless. A
matched field can read between `bool`, `str`, numeric scalars, and `Decimal` when the converted value
has the same logical value. For example, `"true"`, `"false"`, `"0"`, and `"1"` can be read as
booleans; `"123"` can be read as a numeric field that can hold `123`; numbers and decimals can be
read as canonical strings; and numeric widening or narrowing succeeds only when no precision or range
is lost.

Scalar conversion is only applied to matched compatible fields, not to root values or collection
elements. String-to-number conversion accepts finite ASCII decimal literals without whitespace, a
leading `+`, Unicode digits, underscores, or special values such as `NaN` and `Infinity`. Invalid
strings, out-of-range values, and lossy conversions fail with `pyfory.error.ForyInvalidDataError`
during deserialization.
Optional and nullable fields still compose with these conversions, but reference-tracked scalar type
changes are incompatible.

## Default Compatible Mode

```python
import pyfory

f = pyfory.Fory()
native_f = pyfory.Fory(xlang=False)
```

`pyfory.dataclass` also supports `slots=True`:

```python
@pyfory.dataclass(slots=True)
class SlotMessage:
    id: int
```

## Schema Evolution Example

Pass the evolved dataclass as `target_type` to deserialize older payloads without registration:

```python
from dataclasses import dataclass
import pyfory

# Version 1: Writer schema
@dataclass
class UserV1:
    name: str
    age: pyfory.Int32

# Version 2: Reader schema with a new field
@dataclass
class UserV2:
    name: str
    age: pyfory.Int32
    email: str = "unknown@example.com"  # New field with default

writer = pyfory.Fory(xlang=True)
data = writer.dumps(UserV1("Alice", 30))

# Deserialize V1 payload directly into V2
reader = pyfory.Fory(xlang=True)
user = reader.loads(data, UserV2)
print(user.name, user.age, user.email)  # Alice 30 unknown@example.com
```

Schema evolution also works with untyped reads (`reader.loads(data)`) when the
writer and reader register their respective versions under the same `name` or
`type_id`.

## Supported Changes

- **Add new fields**: With default values
- **Remove fields**: Old data with extra fields will be skipped
- **Reorder fields**: Fields are matched by name, not position

## Unknown Remote Structs

When an untyped `reader.deserialize(data)` encounters compatible metadata for a
remote Struct written with a registered wire identity (by ID or by name) that
has no local registration, Python returns `pyfory.UnknownStruct`. This fixed
data-only carrier exposes the remote fields through mapping-style access and can
be serialized again with its original schema:

```python
value = reader.deserialize(data)
assert isinstance(value, pyfory.UnknownStruct)
print(value["name"])

forwarded = reader.serialize(value)
```

This behavior also applies with `strict=True`: Fory does not import, generate,
or instantiate the sender-named Python class. Remote structs written without
registration carry no wire identity and raise `TypeUnregisteredError` on untyped
reads unless a `target_type` is supplied. Pass `target_type` (or register the
matching class) on a reader that should materialize the application type instead.

To inspect compatible xlang data without application classes, see
[Inspecting Serialized Data](inspection.md).

## Same-Schema Class Optimization

Use `compatible=False` only when the class schema used to deserialize every payload is always the same
as the class schema used to serialize it, and you want faster serialization and smaller size. For xlang payloads, set `compatible=False` only after verifying that every language uses the same schema, or when native types are generated from Fory schema IDL.

```python
f = pyfory.Fory(xlang=False, compatible=False)
```

For one dataclass, you can opt out of evolution metadata with `pyfory.dataclass(evolving=False)`:

```python
import pyfory

@pyfory.dataclass(evolving=False)
class SameSchemaMessage:
    id: int
    name: str
```

## Best Practices

1. **Always provide default values** for new fields
2. **Pass `target_type` for fixed evolving schemas**, and register matching `name` or `type_id` values when readers perform untyped or polymorphic reads
3. **Test schema changes** before deploying
4. **Document schema versions** for your team

## Related Topics

- [Configuration](configuration.md) - Compatible mode settings
- [Cross-Language Interoperability](basic-serialization.md#cross-language-interoperability) - Schema evolution across languages
- [Type Registration](type-registration.md) - Registration patterns
