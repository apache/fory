---
title: Security
sidebar_position: 99
id: security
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

Use this page when a Dart reader accepts bytes from outside the application's trust boundary.
Fory reconstructs application values; it does not authenticate the sender, protect transport
integrity, or decide whether a valid value is authorized for a business operation.

## Application boundary

Before deserialization:

- Authenticate the sender and protect message integrity at the transport or storage layer.
- Enforce request or file size, timeout, and concurrency limits outside Fory.
- Prefer concrete declared target types (`deserialize<ExpectedType>(bytes)`) with unbound module binding (`MyFileForyModule.register(fory, ExpectedType)`) over dynamic `deserialize<Object?>(bytes)` or `@ForyField(dynamic: true)` fields so the reader controls the exact allowed type graph.
- When dynamic `Object?` deserialization is required, register only the application types the endpoint accepts with explicit `id:` or `name:` before the first root operation (registration freezes permanently on first use).
- Validate the deserialized value against application authorization and domain rules before use.

## Built-in safeguards

Security-related configuration:

- Dynamic `Object?` roots and `@ForyField(dynamic: true)` fields reject unbound user-defined payloads; register only the expected types with `id:` or `name:` when decoding dynamic payloads.
- Use `checkStructVersion: true` with `compatible: false` for intentional same-schema payloads.
- Set `maxDepth` to reject unexpectedly deep payload shapes.
- Keep `maxGraphMemoryBytes` at the default for most inputs, or set an explicit positive byte gate
  for known trusted collection/map/struct-heavy payloads.
- Set `maxUnbackedContainerItems` to bound count-driven container items that advance without proportional input bytes.
- Keep remote metadata size limits at their defaults unless a trusted peer needs larger metadata.
  Schema-version limits bound caching; additional valid schemas are decoded without caching.
- Prefer generated concrete schemas and explicit field metadata over broad dynamic fields for untrusted input.

## Verification

Add negative tests for the boundary as well as normal round trips. Verify that the configured reader
rejects unexpected application types, excessive nesting, resource-limit violations, and malformed
input. After a failed read, verify that a valid root can still be read with the same Fory instance.

See [Configuration](configuration.md) for the complete option reference and
[Type Registration](type-registration.md) for the Fory registration API.
