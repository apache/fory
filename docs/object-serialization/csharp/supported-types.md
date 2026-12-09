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

This page summarizes built-in and generated type support in Apache Fory™ C#.

## Primitive Types

| C# Type                                  | Notes     |
| ---------------------------------------- | --------- |
| `bool`                                   | Supported |
| `sbyte`, `short`, `int`, `long`          | Supported |
| `byte`, `ushort`, `uint`, `ulong`        | Supported |
| `float`, `double`                        | Supported |
| `Half`, `BFloat16`                       | Supported |
| `string`                                 | Supported |
| `byte[]`                                 | Supported |
| Nullable primitives (for example `int?`) | Supported |

## Arrays

- Primitive numeric arrays (`bool[]`, `int[]`, `ulong[]`, etc.)
- `Half[]`, `List<Half>` with `S.Array<S.Float16>` for `array<float16>`
- `BFloat16[]`, `List<BFloat16>` with `S.Array<S.BFloat16>` for `array<bfloat16>`
- `byte[]`
- General arrays (`T[]`) through collection serializers

## Collections

### List-like

- `List<T>`
- `LinkedList<T>`
- `Queue<T>`
- `Stack<T>`

### Set-like

- `HashSet<T>`
- `SortedSet<T>`
- `ImmutableHashSet<T>`

### Map-like

- `Dictionary<TKey, TValue>`
- `SortedDictionary<TKey, TValue>`
- `SortedList<TKey, TValue>`
- `ConcurrentDictionary<TKey, TValue>`
- `NullableKeyDictionary<TKey, TValue>`

## Time Types

| C# Type          | Wire Type   |
| ---------------- | ----------- |
| `DateOnly`       | `Date`      |
| `DateTime`       | `Timestamp` |
| `DateTimeOffset` | `Timestamp` |
| `TimeSpan`       | `Duration`  |

## User Types

- `[ForyStruct]` classes/structs via source-generated serializers
- Ordinary class hierarchies when every first-party class is directly
  annotated; the concrete serializer uses one flattened schema
- Private or protected ordinary base members selected with `[ForyField]`
- Unmodified third-party base hierarchies described by one explicit external
  declaration
- Plain C# enums, `[ForyEnum]` enums, and `[ForyUnion]` ADT records
- External class, struct, and enum targets through serializer declarations
- Custom serializer types registered through `Register<T, TSerializer>(...)`
- `Union` / `Union2<...>` typed union support

`[ForyEnum]` numeric values are unsigned 32-bit wire tags and must be in the
range `0..uint.MaxValue`.

Open generic generated targets are unsupported. A non-generic ordinary class
may derive from a closed third-party generic base when an external declaration
describes that exact closed base. On .NET 8, private wire members whose
declaring type or signature is generic are unsupported; visible members and
explicit storage-only field declarations remain supported.

## Dynamic Types

Dynamic object payloads via `Serialize<object?>` / `Deserialize<object?>` support:

- Primitive/object values
- Dynamic lists/sets/maps
- Nested dynamic structures (user-defined types appearing dynamically must be registered)

## Notes

- Declared-type `Serialize<T>` / `Deserialize<T>` works without wire-identity registration for `[ForyStruct]`, enums, `[ForyUnion]` / `Union2<...>`, and external structural targets.
- Register user-defined types explicitly when using dynamic `object?` payloads, custom `Serializer<T>` implementations, `[ForyUnion]` unknown cases with dynamic user payloads, or untyped cross-peer reads.
- For cross-language usage, follow the [cross-language interoperability guide](../xlang.md).

## Related Topics

- [Basic Serialization](basic-serialization.md)
- [External Types](external-types.md)
- [Type Registration](type-registration.md)
- [Cross-Language Interoperability](basic-serialization.md#cross-language-interoperability)
