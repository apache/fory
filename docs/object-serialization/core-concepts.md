---
title: Core Concepts
sidebar_position: 1
id: core-concepts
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

Fory object serialization turns an object graph into bytes and reconstructs that graph later. The
same concepts apply to the default [xlang mode](xlang.md) and to supported
[native modes](native.md); the selected mode determines which types and wire rules are available.

## Object graphs

A root value may contain scalar fields, collections, maps, nested objects, repeated references, and
cycles. Serialization walks that graph from the root. Deserialization creates a new graph from the
encoded type and field data.

This is different from serializing a row or a JSON document. Object serialization can preserve
concrete object types and object identity so the reader can reconstruct application objects rather than
only values. Use [Row Format](../row-format/index.md) for trusted analytical rows and
[Fory JSON](../json/index.md) for JSON interchange.

## Fory instances and registration

A Fory instance owns its mode, schema behavior, reference settings, registered types, custom
serializers, and read limits. You can serialize and deserialize concrete declared target types
immediately without registering them while keeping strict security defaults enabled
(`requireClassRegistration(true)` in Java, `strict=True` in Python).

Register types explicitly only when you need:

- polymorphic fields or heterogeneous collections (`Object`, `Any`, interfaces, abstract classes,
  trait objects, or protocol existentials);
- untyped or dynamic root deserialization (calling `deserialize` without a target type);
- custom or extension serializers bound on a `Fory` instance; or
- special non-data native classes under strict mode, or AOT targets such as GraalVM Native Image.

Configure and perform any needed registration before the instance's first root serialization or
deserialization operation, then reuse the instance. Starting the first root operation permanently
freezes registration so the instance always resolves types consistently.

Thread-safety differs by Fory implementation. Some implementations provide a thread-safe wrapper or pool; others use
one instance per thread or task. Follow the selected language guide instead of sharing an ordinary
instance without checking its concurrency contract.

## Types and type identity

Built-in types have identities owned by Fory. For application structs, classes, enums, unions, and
extension types, Fory supports both unbound declared-type serialization and explicitly registered
identities:

- **Declared target types (default)**: When the reader provides the expected target type—at the
  root deserialization call or through statically declared struct fields, container/map element
  types, or union cases—application models serialize and deserialize directly without a wire ID or
  name.
- **Registered identities (numeric ID or name)**: When the wire payload itself must identify the
  concrete type (polymorphic positions, untyped root reads, or explicit wire contracts), register
  each concrete type with a numeric ID or namespace and type name.

Type identity answers _which serializer and model should read this value_; a field schema describes
_what data that model contains_. Under a declared static target type, unregistered, ID-registered,
and name-registered peers interoperate cleanly.

A statically known field uses its declared type directly. A dynamic field also carries the concrete
type needed for interfaces, abstract classes, trait objects, broad object types, or heterogeneous
values. Dynamic typing requires every possible concrete type to be registered and supported by the
selected mode.

In xlang mode, peers only need to coordinate matching numeric IDs or names for dynamic, polymorphic,
or untyped positions. Native mode may use implementation-specific identities and language-specific
types. See [Xlang Serialization](xlang.md) for the portable rules and each language's Type
Registration page for its exact API.

## Schemas and evolution

A schema describes the fields and nested types of a structured value. Compatible mode carries
metadata that lets a reader handle supported additions, removals, reordering, and type adaptations.
Use it when readers and writers may deploy independently.

Same-schema mode assumes both sides use the same fields, nested types, nullability, and reference
metadata (plus matching type identities for dynamic or polymorphic positions). It reduces metadata
and payload size, but a schema mismatch is an error. Use it only when one release process keeps
every reader and writer aligned.

Field IDs or names should remain stable after a contract is published. Renaming or reusing an
identity can turn an intended evolution into a different field or type.

## Nullability

Nullability determines whether a value position may contain no value. Languages express it through
nullable references, option types, pointers, annotations, or schema metadata. A nullable field is
not the same as a field whose value happens to use a default.

Keep nullability consistent across readers and writers. Compatible mode can handle documented
nullable and missing-field cases, but it cannot place a remote null into a local carrier that has
no valid null or missing-value representation.

## Reference tracking

Reference tracking preserves object identity. Enable it when a graph contains the same object more
than once or contains a cycle. Without reference tracking, repeated values may become separate
objects and cycles may recurse until the operation fails.

Leave reference tracking disabled for value-shaped, acyclic data when identity does not matter; it
adds per-object metadata and lookup work. Some Fory implementations combine a global setting with field-level
metadata, so use the language-specific References or Basic Serialization page for exact behavior.

## Polymorphism

Polymorphism stores the concrete type of a value whose declared position is broader. Every concrete
alternative must be registered (with a matching numeric ID or name across xlang peers) before the
first root operation, and the type must be representable in the selected mode.

Host-language inheritance alone does not create a portable contract. For cross-language data,
model only alternatives that have xlang mappings on every peer. For data within one Fory
implementation family, native mode may support additional language-specific class, trait, or hook
behavior.

## Custom serializers

Use a custom serializer when a type needs a representation that built-in schema inference cannot
provide. Register the custom serializer on the `Fory` instance before the first root operation. A
custom serializer must follow the selected mode's rules: xlang serializers need a portable
representation, while native serializers may use language-specific data and hooks.

Prefer built-in serializers and generated models when they already describe the type. They keep
schema evolution, reference handling, and cross-language behavior easier to reason about.

## Continue with a mode

- [Xlang Serialization](xlang.md) is the default and is required when peers use different Fory
  implementation families or need a portable contract.
- [Native Serialization](native.md) is for supported use cases within one Fory implementation
  family that need native types or behavior.
- Choose a language section after selecting a mode to find installation, API, configuration,
  registration, platform, security, and troubleshooting guidance.
