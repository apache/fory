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

This page covers when Python type registration is optional, when it is required,
and how to register types. Use [Python Security](security.md) for strict-mode
boundaries, resource limits, and trusted-data guidance.

## Declared-Type Deserialization Without Registration

Plain `@dataclass` classes, `enum.Enum` subclasses, typed containers, root
`typing.Union` targets, and parameterized generic dataclasses do not require
registration when you pass `target_type` to `deserialize` (or `loads`). This
works in both `xlang=True` and `xlang=False`, in both `compatible=True` and
`compatible=False`, and with `strict=True` enabled:

```python
from dataclasses import dataclass
from typing import Generic, List, TypeVar
import enum
import pyfory

class Role(enum.Enum):
    MEMBER = 0
    ADMIN = 1

@dataclass
class Order:
    order_id: pyfory.Int64
    amount: pyfory.Float64
    role: Role

T = TypeVar("T")

@dataclass
class PageResult(Generic[T]):
    total: pyfory.Int32
    items: List[T]

fory = pyfory.Fory(xlang=True)

# Direct dataclass, enum, typed container, and generic dataclass round trips
order = Order(order_id=1, amount=12.5, role=Role.ADMIN)
order_data = fory.serialize(order)
decoded_order = fory.deserialize(order_data, Order)

list_data = fory.serialize([order])
orders = fory.deserialize(list_data, List[Order])

page_data = fory.serialize(PageResult(total=1, items=[order]))
page = fory.deserialize(page_data, PageResult[Order])
```

Accepted `target_type` forms include `@dataclass` classes, `enum.Enum`
subclasses, `List[T]`/`list[T]`, `Set[T]`/`set[T]`, `Tuple[T, ...]`,
`Dict[K, V]`/`dict[K, V]`, `Optional[T]`, root `typing.Union[A, B]`, and
parameterized generic dataclasses.

## When Registration Is Required

Register types explicitly before the first root `serialize` or `deserialize`
operation in the following cases:

- **Untyped root reads**: calling `fory.deserialize(data)` or `fory.loads(data)`
  without `target_type` for user-defined types.
- **Polymorphic fields**: fields typed `Any`, `object`, abstract base classes,
  or base classes holding concrete subclasses (for example, `pet: BaseAnimal`
  holding `SubDog`).
- **`typing.Union[A, B]` (or `A | B`) dataclass fields**: each alternative
  user-defined type must be registered.
- **`pyfory.union.Union` subclasses**: register the union class with
  `fory.register_union(...)` (its case types can be unregistered dataclasses).
- **Custom serializers**: types registered with `register(..., serializer=...)`
  or `register_serializer(...)`.
- **Non-dataclass Python types under `strict=True`**: non-dataclass custom
  classes, classes with custom `__reduce__`/`__reduce_ex__`, `NamedTuple`,
  container subclasses, and functions/methods.

## Type Registration

Register xlang classes by name or numeric ID when using untyped reads,
polymorphic fields, or custom serializers:

```python
from dataclasses import dataclass
import pyfory

fory = pyfory.Fory(xlang=True, strict=True)

@dataclass
class User:
    name: str
    age: pyfory.Int32

fory.register(User, name="example.User")
```

For Python native mode, numeric type IDs are the compact same-language
registration path:

```python
import pyfory

fory = pyfory.Fory(xlang=False, strict=True)
fory.register(MyClass, type_id=100)
```

## Registration Patterns

Use the registration form that matches the payload contract:

```python
# Xlang: stable name identity
fory.register(MyClass, name="com.example.MyClass")

# Numeric identity (compact and fast)
fory.register(MyClass, type_id=100)

# Custom serializer
fory.register(MyClass, type_id=100, serializer=MySerializer(fory.type_resolver, MyClass))

# Union subclass (case types can be unregistered dataclasses)
fory.register_union(MyUnion, type_id=200, serializer=MyUnionSerializer)

# Batch registration
type_id = 100
for model_class in [User, Order, Product, Invoice]:
    fory.register(model_class, type_id=type_id)
    type_id += 1
```

## Registration Freeze

Complete all registrations on a `Fory` or `ThreadSafeFory` instance before its
first root `serialize` or `deserialize` call. Starting either operation
permanently freezes registration on that instance, even if the operation fails.
Any later `register`, `register_type`, `register_union`, or
`register_serializer` call raises `RuntimeError`.

## Asymmetric Registration Interoperability

Writers and readers do not need to use the same registration mode when the
reader supplies a concrete `target_type`. A payload written from an unregistered
dataclass, a `type_id`-registered dataclass, or a `name`-registered dataclass
can be deserialized by a reader with any registration mode as long as
`target_type` is provided. Matching `type_id` or `name` registrations on every
peer are required only for untyped or polymorphic reads.

## Strict Mode Relationship

With `strict=True`, Fory accepts built-in types, explicitly provided
`target_type` values for plain dataclasses, enums, and typed containers, and
registered application types. Non-dataclass custom classes, classes with
`__reduce__`/`__reduce_ex__`, and unregistered covariant subclasses are rejected
with `TypeUnregisteredError` or `TypeError`.

For untyped `deserialize(data)` reads in compatible mode, a remote Struct
written with a registered wire identity (by ID or by name) that has no local
registration deserializes as the fixed data-only `pyfory.UnknownStruct` carrier
instead of loading or generating the sender's class. A remote Struct written
without registration carries no wire identity and raises `TypeUnregisteredError`
unless you pass `target_type`.

## Related Topics

- [Configuration](configuration.md) - Fory parameters
- [Python Security](security.md) - Strict mode, deserialization policies, and resource limits
- [Custom Serializers](custom-serializers.md) - Custom serialization
