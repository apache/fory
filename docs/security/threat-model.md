---
title: Threat Model
sidebar_position: 2
---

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

This document describes Apache Fory's project-level security boundaries and
non-goals. It is the high-level entry point for Fory security models; concrete
untrusted deserialization classification rules live in the
[deserialization security model](deserialization.md).

Fory is an in-process serialization library. Applications link Fory into their
own process, configure serializers and type policies, and call Fory APIs to
serialize application-owned objects or deserialize encoded Fory data. Fory does
not provide a standalone network service, daemon, authentication system, or
transport protocol.

Fory can generate service companions for application-provided gRPC implementations.
Those companions provide Fory serialization for request and response objects;
the application and gRPC stack still own listeners, channels, credentials,
authentication, authorization, deadlines, retries, and transport lifecycle.

## Trust Boundaries

Fory's primary security boundary is encoded bytes or streams passed to
deserialization APIs from untrusted or partially trusted sources. The embedding
application owns where those bytes come from and which Fory configuration,
declared target types, registered types, schemas, and policies are used to read
them.

The adversary model for untrusted deserialization is a sender that can craft
encoded bytes or stream behavior presented to a Fory read API. It does not assume
the sender can change the embedding application's Fory configuration, declared
target types, registered type set, `TypeChecker` or equivalent allow-list policy,
schema definitions, classloader, or other active policy objects unless the
application itself exposes those controls.

Fory security boundaries include:

- Runtime safety, including avoiding crashes, panics, undefined behavior, and
  out-of-bounds memory access.
- Resource ownership, including memory, CPU progress, stream buffers, native
  allocations, callbacks, and retained read-side state.
- Explicit Fory policy checks, such as class, type, function, method,
  registration, or deserialization policies that restrict what may be
  materialized.
- Cleanup boundaries, where state created during a failed root operation must
  not leak into later operations.

Explicitly selecting a static target type at a deserialization call—together with
its statically declared field, container, array, map, and union-case closure—is an
application authorization boundary alongside explicit type registration and
`TypeChecker` or allow-list policies. Unbound wire types are accepted only under
an explicitly authorized static target closure (or during compatible skip of a
removed field) and are rejected for untyped or dynamic reads; they never populate
dynamic ID or name registries. In Java and Python native strict modes, static
target authorization permits unregistered ordinary data classes (POJOs, records,
dataclasses, enums, unions) while continuing to enforce `DisallowedList` and
requiring explicit registration for non-data classes such as proxies, lambdas,
`Externalizable`, custom JDK serialization hooks, and arbitrary Python callables.

Runtime serializer code generation and JIT compilation are not paths for
executing encoded input. They operate on types and schemas after the active
static target authorization, registration check, `TypeChecker`, schema check, or
policy check has accepted the type surface. When class registration is disabled,
`TypeChecker` or an equivalent allow-list policy is the relevant gate. Generated
serializer code is derived from checked type descriptors rather than from
attacker-controlled byte contents.

The `foryc` schema compiler is a build-time tool and is not invoked by runtime
serialization or deserialization. Schema files and their package, namespace,
and output-path options are trusted build inputs whose provenance and review
belong to the application or build owner. Fory does not claim that running
`foryc` on a hostile schema is safe. Applications must not pass untrusted schema
files to `foryc` or compile generated source from an untrusted schema.

The [deserialization security model](deserialization.md) defines how to
classify these boundaries for untrusted deserialization paths.

Row format is a trusted-input-only in-memory format. Applications must not use Row readers for
attacker-controlled or otherwise untrusted bytes; Row decoding is outside Fory's untrusted binary
deserialization guarantee.

## Non-Goals

Fory does not provide:

- Encoded-data authenticity, integrity, confidentiality, signing, MACs, or
  encryption.
- A sandbox for compiling hostile schema files or executing source generated
  from them.
- Transport security or protection for bytes while they are stored or moved
  outside Fory, including transport security for generated service companions.
- Application-level authorization or validation for the business meaning of a
  successfully deserialized value.
- A sandbox for user-registered classes, functions, constructors, setters,
  finalizers, or other application-owned logic.

Applications that receive Fory data from untrusted sources should authenticate
or integrity-check those bytes before passing them to Fory when authenticity or
tamper resistance matters.

## Downstream Responsibilities

Applications are responsible for:

- Choosing whether a byte source is trusted enough for the configured
  deserialization mode.
- Keeping class or type registration enabled for untrusted data unless another
  explicit Fory policy owns the accepted type surface.
- Selecting declared target types and registering only types and serializers that
  are safe for the application's trust boundary.
- Configuring depth and resource limits for the largest data shape the
  application intends to accept.
- Treating cross-language peers and schemas as part of the application's trust
  relationship.

Disabling registration or using dynamic deserialization on trusted data is a
configuration choice. For untrusted data, bypassing an explicit Fory policy,
crashing, leaking resources, retaining attacker-controlled state, or allocating
disproportionately remains security-relevant as described in the
[deserialization security model](deserialization.md).
