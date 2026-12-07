---
title: Deserialization Security Model
sidebar_position: 3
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

This document defines the security model for Apache Fory deserialization. It is
a public security reference for classifying deserialization behavior and
deciding where validation is required. It is not a vulnerability disclosure,
does not describe exploit techniques, and does not document implementation
history.

The model is intentionally narrow. Fory should prevent resource and policy
failures caused by untrusted input, but it should not add hot-path validation
that only enforces byte-form strictness when doing so does not protect a Fory
security boundary.

## Scope

This model applies to deserializing Fory binary data from untrusted or
partially trusted sources. Its resource, policy, and cleanup boundaries also
apply to Java Fory JSON. The Java Fory JSON subsection under
[Graph Memory Budget](#graph-memory-budget) defines that format's accounting
scope without changing binary Fory behavior.

It does not treat the semantic content of a successfully deserialized value as a
Fory security boundary. A sender can always construct protocol-valid data whose
value is chosen by that sender. Application authorization, object-level business
rules, and domain-specific validation remain application responsibilities.
Java Fory JSON applications can enforce those rules with `JsonValidator` or in
a `JsonCreator`, but the selected business invariant remains an application
policy rather than a Fory protocol security boundary.

This model also does not cover trusted in-memory formats. Row format accepts only trusted input and
must not be used to process attacker-controlled or otherwise untrusted bytes. Other memory-format
paths are trusted-data paths unless a Fory implementation explicitly exposes them as untrusted
deserialization APIs.

Rust `check_string_read(false)` is likewise an explicit trusted-input mode. It disables UTF-8
validation for performance and may be used only when the application guarantees that encoded string
bytes are valid UTF-8. The default checked mode remains part of the untrusted-deserialization
boundary; the unchecked mode is not.

## Trust Boundaries

Fory deserialization should treat the encoded input as untrusted at API
boundaries that accept external bytes or streams.

Fory security boundaries include:

- Resource ownership, such as memory, CPU progress, stream buffering, file
  handles, native allocations, callbacks, and retained read-side tables.
- Runtime safety, such as avoiding crashes, panics, undefined behavior, and
  out-of-bounds reads or writes.
- Explicit Fory policy checks, such as type, function, method, class, or
  registration policies that are intended to restrict what may be materialized.
- Cleanup boundaries, where state created during a failed read must be released
  or reset before the next root operation.

Fory security boundaries do not include:

- The business meaning of a protocol-valid value.
- Which protocol-allowed byte form was used for a value.
- Whether a map, set, object, or metadata value uses one specific encoding
  shape, unless rejecting other shapes is an explicit owner policy or protects
  one of the boundaries above.

## Type And Class Policy

Type, class, function, method, registration, and deserialization policies are
security boundaries when they are intended to restrict what untrusted bytes may
materialize.

For untrusted data, a bypass is security-relevant when encoded bytes can
materialize a type, function, method, class, or dynamic object that the active
Fory policy should reject. This includes bypasses of class or type
registration, allow-list checkers, strict-mode checks, or language-specific
deserialization policies.

An application explicitly trusts a class when it registers that class or
registers a serializer for that class. Both operations are configuration-time
trust decisions under the class-registration policy. Explicitly selecting a
static root serializer or static root target at the deserialization call is
also an application authorization decision for that root path. Authorization
of that statically selected root does not depend on a separate registration
lookup; any registration needed to access registered identity or
registration-backed metadata remains access-driven.

Explicitly declaring or selecting a static field codec is itself an application
authorization decision for that field; the codec does not need to be registered
separately for authorization. Registering an enclosing class or schema also
authorizes the statically declared field codecs and serializers that belong to
that registered owner. This applies equally to declared Array, Set, Map, Struct,
and other statically composed field paths. Those declared field paths do not
require independent registration merely because their bodies are decoded
without another type lookup. Likewise, an encoded declared-type marker does not
create a registration bypass when it can only invoke the codec already selected
by the authorized root or enclosing schema.

These static authorization paths do not authorize an arbitrary alternative
chosen by encoded type metadata. A dynamic or polymorphic type selected by
input must still pass the active registration and deserialization-policy checks
for that type. A serializer that Fory merely discovers or generates, and that
is not reached through an explicitly selected static root or a registered
enclosing owner, is serialization mechanics only and does not by itself
authorize a dynamically selected class.

Unbound wire identities (`ENUM`, `STRUCT`, `EXT`, `UNION`, and `COMPATIBLE_STRUCT`
with `IDENTITY_KIND = UNBOUND`) are valid only under an explicitly authorized
static target closure (explicit root target token, declared field type, declared
container/array/map element type, or declared union case type) or during
compatible skip of a removed field. They MUST NEVER populate dynamic ID or name
registries, and dynamic `Any` / untyped root reads MUST reject unbound wire
metadata unless compatible skip or an explicit opt-in unknown-struct policy
applies. In Java and Python native mode under `requireClassRegistration = true` /
`strict = True`, static target authorization permits unregistered ordinary data
classes (POJOs, records, dataclasses, enums, unions) using unbound wire metadata
while still enforcing `DisallowedList` and rejecting unregistered proxies,
lambdas, custom `readObject`/`writeObject`/`Externalizable`, and arbitrary reduce
callables.

Java Fory JSON treats an explicitly selected top-level class with an empty
`JsonSubTypes.value` as one static schema authorization. That declaration authorizes the finite
concrete closure proven by Java sealed metadata, Kotlin metadata, or a Scala 3 derived codec. The
schema is application or build input; JSON supplies only a logical subtype name and cannot supply a
class name or extend the closure. A concrete open or non-sealed member authorizes that exact class,
not its descendants. A non-empty `JsonSubTypes.value` instead authorizes exactly the declared
subset.

Fory's fixed disallow list must accept the complete inferred closure. An application
`JsonTypeChecker` may narrow inferred metadata to the exact accepted concrete classes; rejecting
all candidates is a schema error. The checker also remains authoritative for every entry in an
explicit table. Materializing a class outside the resulting finite table, admitting a descendant
of an exact open member, or bypassing either policy is security-relevant. Discovering and selecting
an allowed member of that validated table is not open dynamic class resolution.

An application-provided custom deserialization policy is itself an application-owned trust
decision. In Python's reduce path, strict mode with the default policy requires registration-owned
authorization for a wire-selected global name before importing or resolving it. When an
application installs a custom policy, that
policy's module, function, method, class, and reduce interception hooks own authorization of the
resolved callable. A permissive custom policy may intentionally authorize an unregistered callable;
strict mode does not override that explicit application policy.
Python `strict=False` is likewise only for trusted input: callable authorization in that mode is
the application's responsibility, and the default policy does not restore the strict registration
boundary.

Disabling registration or dynamic-type checks for trusted data is a caller
configuration choice. That choice only removes the arbitrary-type materialization
claim provided by that policy; it does not remove Fory's runtime-safety,
resource, cleanup, retained-state, or no-progress-loop requirements for
untrusted deserialization paths.

Fory is not a sandbox for application-owned types. If a registered type or
serializer is allowed by the active policy, the application owns whether that
type's construction, hooks, setters, finalizers, or other logic is safe for the
application's trust boundary.

When policy-approved construction or callable execution is allowed, resource
accounting should not claim to bound arbitrary code outside Fory's ownership.
Fory-owned accounting can cover only objects and storage that Fory itself
clearly creates or copies and that remain reachable from the materialized graph.
Temporary helper allocations and user-code internals remain outside that
accounting boundary.

## Depth And Progress

Deserialization paths that recurse through objects, metadata, containers, or
references should enforce the Fory instance's configured depth limit before crafted
nesting can exhaust the call stack or bypass cleanup. A malformed input that
exceeds the configured depth should fail the root operation instead of
continuing unbounded recursion.

Loops that consume encoded data should guarantee byte progress, logical
progress, or a terminal error. Inputs that can keep a reader in a no-progress
loop are security-relevant even when they do not allocate memory.

## Security Invariants

Deserialization code must prevent the following outcomes for untrusted input:

- Crash, panic, undefined behavior, or out-of-bounds memory access.
- OOM or disproportionate allocation compared with bytes that are already
  supplied or proven readable.
- No-progress loops, including loops where neither logical progress nor byte
  progress is guaranteed after malformed input.
- Stream-buffer growth to an attacker-declared size before the corresponding
  bytes have been read or skipped exactly.
- Resource leaks, including native allocations, handles, callbacks, or
  registered cleanup work that cannot run.
- Retained attacker-controlled state after failure when that state can affect a
  later root operation or grow across operations.
- Successful bypass of an explicit Fory policy boundary.

When a path cannot produce one of these outcomes, earlier rejection of malformed
bytes is normally a correctness or interoperability choice, not a security
requirement.

## Reader Limits Do Not Imply Writer Limits

Read-side length, scale, count, depth, memory, and work limits protect
deserialization from untrusted input. They are not automatically value-range
contracts for serialization and do not require a corresponding writer-side
check.

In particular, Java Fory JSON's arbitrary-precision number length and decimal
scale limits bound reader-side parsing and materialization. Writers must not
reject an in-memory `BigInteger`, `BigDecimal`, or language wrapper solely
because the default reader would reject the resulting JSON. Round-trip
symmetry, matching error behavior, and test uniformity do not justify extra
writer branches or validation.

A writer-side restriction is appropriate only when the wire specification or a
public write API explicitly requires it, or when writing the value otherwise
causes a concrete writer-owned runtime-safety or resource failure. Such a check
belongs to the writer that owns that boundary and must not be inferred from a
deserialization limit.

## Robustness Scope Gate

Before reporting or fixing a deserialization robustness finding, establish a
concrete consequence in the current implementation:

- Crash, panic, undefined behavior, or out-of-bounds access.
- Disproportionate allocation, CPU work, or stream growth.
- A no-progress loop.
- Persistent state, reference-table, or cache pollution.
- Later-root corruption or a failed-root cleanup leak.
- A concrete type, registration, callable, or deserialization-policy violation.

Protocol strictness alone is outside this gate. Do not change code merely
because a malformed or noncanonical flag, enum value, marker, length form, or
reserved value is accepted, rejected late, decoded differently, or produces a
less precise error. Such validation is actionable only when it prevents one of
the concrete consequences above or implements an explicit public contract.

## Controlled Deserialization Errors

When a decoder determines that input is invalid for the active owner path, the
root operation must return an error and run its normal failure cleanup. This is
an outcome requirement, not an error-taxonomy requirement.

Unless a public API or specification explicitly promises otherwise, Fory does
not require a particular exception type, error code, message, detection layer,
input offset, or earliest possible detection point. An existing bounded
downstream buffer-underflow, type, reference, depth, or serializer error is a
valid rejection. A decoder does not need a new local check merely to replace
that controlled failure with a more specific or more uniform error.

Tests for malformed input should prove that the root operation fails, cleanup
remains correct, and any relevant security invariant is preserved. They should
not pin an exact error type or message when doing so would require additional
successful-path validation that protects no security boundary.

## Non-Security Semantics

The following patterns are not vulnerabilities by default:

- Protocol-allowed collection chunking, map chunking, and field ordering.
- Duplicate keys, set elements, or compatible fields that collapse according to
  the target data structure or owning serializer semantics.
- Malformed ref, null, or type flags that eventually produce a read error.
- Malformed scalar bytes that are consumed linearly and eventually produce a
  read error.
- Reading an encoded body before later shape validation when the operation
  ultimately returns an error and does not create a security-invariant failure.
- Materializing an array whose component is an interface already allowed as a
  class token. Allocating the reference array does not instantiate or execute
  the interface, and every non-null element must still pass the active policy
  for its concrete type. Treat this as security-relevant only if the array path
  bypasses that concrete element check, invokes a policy-forbidden callback, or
  violates a runtime-safety or resource invariant owned by Fory.

Fory may still reject malformed forms for specification strictness or
interoperability. That validation should be added only when it is required by
the protocol owner, is effectively free on the relevant path, or protects a
security invariant listed above. Do not add protocol-layer validation solely to
reject scalar byte forms whose only effect is extra decode cost.

### Value-bearing ref flags

Some read paths intentionally share handling for multiple value-bearing flags.
For example, when both `NotNullValue` and `RefValue` mean that an encoded value
follows, a reader may merge their hot-path handling. This is not a malformed
flag bug by itself. Treat it as a bug only if the merged handling loses required
reference semantics, returns success across an explicit owner policy, or creates
a resource or runtime-safety failure.

## Allocation And Byte Availability

Fory should not make large allocations from attacker-declared lengths before
the required bytes are available or have been read exactly.

For buffer-backed input:

- Fixed-size binary values and primitive dense arrays should call the byte
  owner's readability check for the required encoded byte size before allocating
  the destination. For buffer-backed input this is normally a remaining-byte
  comparison.
- Multi-byte element arrays should compute the required byte size with overflow
  checks before allocation.
- Container readers that allocate backing storage or size-hint from a declared
  logical element count should call the byte owner's readability check for that
  count before that backing allocation or capacity reservation. This is not a
  full container-body validation; it is the allocation proof that the sender has
  supplied at least proportional input bytes before the reader preallocates from
  the count. Estimated memory-budget accounting may reserve budget before this
  byte check because it does not allocate backing storage.
- Readers should not add count-based readability checks merely because a loop
  will read that many values when the destination grows incrementally and each
  item read still uses the normal byte-owner checks. The security boundary is
  direct preallocation from an untrusted count, not the existence of a counted
  loop.

For stream-backed input:

- Reading or skipping a large byte region is the proof that the bytes exist.
- Byte-counted variable-length result allocation should use the byte owner's
  readability check before allocation. Skip paths may use bounded skip without
  materializing the skipped value.
- A stream-backed buffer may hold the full requested encoded body after that
  body has been read from the stream. It must not reserve the attacker-declared
  length before input bytes prove that length exists.
- Stream-backed fill buffers should grow geometrically from the current proven
  buffer size, such as by doubling current capacity. Growth must not be capped
  to the immediate fill target: for small fills the target is barely above the
  current capacity, so cap-to-target degenerates into constant-size growth
  steps that copy the whole buffer on every small read and make stream
  deserialization O(n^2) overall. A byte owner may use an owner-local
  availability signal as a one-shot growth hint when the stream implementation
  itself is caller-owned trusted code, and may then reserve the full immediate
  target at once while keeping at least the geometric growth step; if that hint
  is absent or insufficient, the reader must fall back to bounded geometric
  growth from already buffered bytes. Serializers should not add their own
  availability branches.
- A truncated stream should fail before allocating the final deserialized value
  and should allocate only for bytes actually read plus bounded spare capacity.

The byte owner should stay byte-oriented. Buffer, reader, or read-context APIs
may expose byte read and byte skip operations, but string decoding, decimal
parsing, primitive-array encoding, compression modes, and collection capacity
policy belong to the owning serializers.

## Collection And Map Capacity

Large valid collection inputs are allowed. If the input contains many encoded
elements, proportional deserialization is expected.

The security requirement is to avoid disproportionate preallocation from a
declared logical count before enough input bytes justify that capacity. When
the repeated element or entry body is proven to consume at least one byte, a
reader that allocates or reserves from the declared count should call
`checkReadableBytes(logicalCount)` or an equivalent readable-byte check before that
allocation. When the body may consume no bytes, the readable-byte requirement
may exclude the root operation's remaining unbacked-container allowance. The
reader must still account for actual input progress while reading the
container. The byte check does not decode the whole container, validate element
semantics, or replace chunk validation. Readers that do not preallocate from
the logical count may still grow proportionally as elements are actually read.

Map or collection chunk validation is security-relevant only when missing
validation can cause a no-progress loop, unbounded resource growth, retained
state, or success across a Fory policy boundary. Protocol-allowed chunk
segmentation is normal input and is not a security issue by itself.

## Unbacked Container Work Budget

Fory implementations enforce a root-scoped limit on count-driven collection elements and
map entries whose repeated read bodies are not backed by input progress. The
public option is named `maxUnbackedContainerItems` or the language-equivalent
spelling. Its default is `8192`; values must be non-negative, and zero is a
strict limit rather than an unlimited sentinel.

The allowance is shared by all nested collections, maps, and compatible field
skip operations in one root read. Collection readers account for completed
items every 1024 elements and at the final partial window. Map readers account
at existing protocol chunk boundaries. Bytes actually consumed by the repeated
item bodies offset the completed item count in the same window. The budget does
not add framing, reject values on write, change reference publication, or
replace graph-memory accounting.

Readers whose exact repeated operation is known to consume at least one byte
retain their direct loop and proportional readable-byte check. Generated and
compiled serializers should remove budget access and periodic branches from
those proven-positive paths.

## Graph Memory Budget

Fory implementations should enforce a per-operation approximate gate for estimated memory created by one
materialized graph. This is cumulative accounting for graph owners created by one top-level
deserialization operation; it is not exact heap measurement and it is not a raw element-slot limit.
Actual process memory can be higher than the configured gate.

The public configuration is `maxGraphMemoryBytes`. The default is a fixed `128 MiB` for all input
forms; positive user configuration overrides the default. Explicit non-positive configuration is
invalid and should be rejected during configuration or Fory instance creation. The budget is not
derived from input size, and stream budgeting should not depend on dynamic bytes-read accounting.

Graph budget accounting should:

- be initialized in top-level read state, with cleanup owned by the top-level deserialization
  `finally`;
- account only for Fory-created objects or storage that are retained by the
  returned value graph; temporary helper objects used only during construction
  are outside the graph budget;
- not claim to budget arbitrary constructor, callable, descriptor, finalizer,
  or state-restoration internals that run after an explicit policy allows that
  code;
- keep read context/read state limited to raw byte reservation; counted arithmetic and collection,
  map, array, struct, and object storage formulas belong in the concrete serializer or generated
  serializer owner;
- reject arithmetic overflow before comparing budget or allocating;
- estimate lower-bound shallow owner storage: reference-backed or heap-materialized collections,
  maps, sets, and reference arrays reserve nonzero shallow self cost plus
  backing/reference/inline storage, and reference-backed or heap-materialized struct, record,
  POJO, tuple/product, compatible, generated, and dynamic object owners reserve a nonzero shallow
  self cost plus shallow field storage;
- use a 4-byte reference slot when the actual reference slot size is not cheap or reliable to query,
  and use primitive/value field widths for inline storage;
- preserve existing byte-availability checks before backing allocation or capacity reservation;
- skip enum/union as separate owners and skip dedicated string, binary, primitive scalar, primitive
  array, and primitive dense-array leaf owners unless a language-specific owner section explicitly
  includes them.

Skipped leaf owners must still be gated by remaining input bytes. If the unread input does not
contain enough bytes for a string, binary value, primitive scalar, primitive array, or primitive
dense array, the reader must not read or create that leaf value.

Each Fory implementation must inspect the concrete owner path before choosing formulas. Reserve self storage
exactly once at the owner that stores, boxes, or allocates the value. Deserialization facades may
reset the budget for each operation, but must not pre-reserve the top-level result type, self bytes,
or value storage.
Reference-backed paths reserve parent owner self cost plus reference storage, while each referenced
heap owner reserves its own shallow self cost when materialized. Inline/value paths reserve inline
element, field, or boxed storage in the holder/allocation owner; top-level value serializers and
generated struct/product read paths must not charge their own self storage.
For inline/value collection or map implementations, the top-level value container itself is not charged by
the deserialization facade or by the container serializer only because it is the returned value.
Nested value containers are charged as inline slots of the parent holder or as backing storage
elements of the outer collection that actually owns those slots. Pointer, box, smart-pointer, or
type-erased materialization paths reserve the shallow storage for the heap value they allocate.
Parents must not recursively include child object, collection, map, string, binary, or primitive
dense-array contents; the child owner reserves its own shallow memory when it is materialized.

### Java Fory Core

Java Fory core primitive-array serializers reserve the portable array header plus the logical
length multiplied by the primitive storage width. Primitive-list serializers reserve the returned
list's shallow owner, the backing-array header, and the same primitive storage. These known-length
paths reserve once after their existing proportional readable-byte check and before allocation;
they do not use incremental batches. Compressed inputs use the decompressed logical length, while
temporary compressed arrays remain construction scratch outside the retained graph budget.
Float16 and BFloat16 dense-array carriers also include their wrapper's shallow owner. When a boxed
list conversion first decodes a primitive array, the array's reservation remains as credit toward
the final list estimate, and the conversion reserves only a positive remaining difference.

### Java Fory JSON

Java Fory JSON uses `ForyJsonBuilder.withMaxGraphMemoryBytes` to configure this per-root gate. The
default is the fixed `ForyJson.DEFAULT_MAX_GRAPH_MEMORY_BYTES` value of 128 MiB, and explicit values
must be positive. String and UTF-8 byte-array root reads use the same configured limit. Every root
read starts with the complete limit, and success or failure cannot reduce the next root operation's
budget. The limit is not derived from input length.

Built-in Java JSON accounting includes shallow POJO and record storage, collections and sets plus
candidate element-reference slots, maps plus candidate key/value-reference slots, reference arrays
plus their slots, and Java primitive arrays plus their primitive storage. Natural `JsonObject` and
`JsonArray` values follow the same map and collection rules. Unknown-length collection, map, and
array storage is reserved in 1024-item batches before each batch's final child and at the tail.
Repeated set elements and duplicate or overwritten map members are therefore charged per input
occurrence. A reference array is charged even when its elements are leaves, and an object is charged
even when all of its properties are leaves. Primitive arrays decoded from JSON arrays reserve the
portable array header and actual Java primitive width using the same batch schedule.
`AtomicReference`, `AtomicReferenceArray`, and generic `Optional<T>` values include wrapper and
reference storage; primitive optionals and atomic primitive values are leaves.

Dedicated Java JSON leaf codecs are excluded from graph accounting: null, strings, characters,
booleans, numeric values including arbitrary-precision numbers, enums, temporal and other scalar
values, and binary values. A `byte[]` handled by a binary or Base64 codec remains a binary leaf;
the same Java carrier decoded from a JSON numeric array is a primitive-array owner. Byte-availability
and grammar checks still apply independently of graph accounting.

A custom Java JSON codec that materializes composite graph owners must call
`JsonReader.reserveGraphMemory` with its application-defined byte estimate for each composite
application object, collection, map, or reference array. Unknown-length retained storage should be
reserved in bounded batches before each batch's final child and at the tail; a codec may use
stronger timing. A custom scalar or other dedicated leaf representation makes no reservation. The
budget cannot include custom allocations that the codec does not reserve, application constructor
or validator internals, temporary parsing storage, or unrelated process memory. Applications must
therefore combine this approximate gate with transport input limits, timeouts, and other resource
controls appropriate to their trust boundary.

### Generated Structural Targets

Wire members and physical storage are separate inputs. Properties, accessors, interfaces, and
logical schema aliases are not physical fields and must not be charged as storage. A field that is
both serialized and stored is counted once. A storage-only declaration contributes its field width
but must not enter wire metadata or generated reads and writes.

For C# ordinary classes, each directly annotated class owns the physical instance fields declared
by that class. An inheritable class provider publishes the cumulative parent-provider value plus
those direct fields. A sealed concrete serializer uses the same cumulative expression privately.
A concrete descendant uses the immediate accessible provider value and its own direct fields; it
must not enumerate referenced private metadata or reconstruct parent storage. The concrete object
serializer reserves one shallow object owner plus this cumulative field storage.

A C# external class declaration owns the exact third-party physical fields it lists. An exact
field mapping contributes storage. A visible property mapping does not, so its backing field must
be listed separately. An ignored mapping must identify one exact class field and is storage-only.
External struct declarations support visible member mappings only.
Discoverable unmapped public instance fields may be added once. A `BaseOnly` declaration can own
the complete target and target-ancestor prefix used by an ordinary child. It must list every
non-public physical field in that prefix; the generator does not scan the referenced assembly for
private layout.

Exact external private identities are version-pinned package ABI assertions. Generated wire access
uses exact accessors and must not fall back to reflection, layout probing, or a different member.
Storage-only private declarations have no generated accessor, so the application must validate them
against the pinned package version.

Dart generators may additionally include public instance fields visible on the target at
generation time. Swift macros cannot inspect another type's stored layout and therefore use only
the external declaration. In every implementation, these formulas are resolved during generation and
must not add reflection, layout probing, allocation, or field enumeration to deserialization hot
paths. The normal owner rules still apply: a reference target reserves its shallow owner and field
storage, while an inline value target is charged by the holder that owns its storage.

### Language-Specific Owner Notes

#### C++

C++ plain structs, products, and standard-library containers are value storage unless a pointer,
smart pointer, or type-erased owner allocates them on the heap. Top-level deserialization initializes
the remaining graph budget but does not reserve `sizeof(T)` for the returned value. Plain value
serializers must not reserve their own `sizeof(T)` only because they are reading a value.

Generic collection and map serializers reserve the lower-bound element, key, and value storage
owned by the container path. Nested value container headers are charged when they are inline slots
of a parent object or elements in an outer container backing store. Smart-pointer and type-erased
materialization paths reserve the shallow storage for the heap value they allocate before publishing
or returning it. Generic C++ paths must not invent standard-library header, node, bucket, allocator,
or debug-layout overheads.

#### Rust

Rust structs, tuples, enums, and collection values are inline value storage unless a `Box`, `Rc`,
`Arc`, or type-erased owner allocates them. Top-level and derived value read paths initialize or
consume the budget but do not reserve `size_of::<Self>()` for the value being read. `Vec`, `HashMap`,
`BTreeMap`, and similar serializers reserve backing or entry value storage that they allocate from
counts; nested value container headers are charged as parent inline fields or outer backing elements.

Boxed, reference-counted, and type-erased materialization paths reserve `size_of::<T>()` for the heap
payload they create. Compile-time `size_of::<T>()` formulas are acceptable in those allocation
owners, but value serializers should not add a parallel self-reserve for the same `T`.

Before count-derived allocation, Rust owners whose exact repeated operation is proven to consume at
least one byte retain the full readable-byte gate. Uncertain owners require readable bytes only for
the portion of the count not covered by the remaining unbacked-item allowance. Apply the selected
gate exactly once at the allocation owner; do not repeat it after reading shared metadata. Writers
continue to encode legal compact or empty bodies and do not enforce this reader-side allowance.

Fixed arrays do not allocate from their validated wire count and omit the allocation gate. `Vec`,
`VecDeque`, and `BinaryHeap` also omit it for zero-sized elements because they create no
count-derived backing allocation in that case. Node, bucket, and entry owners retain the gate where
the declared count drives allocation. Implementations must not substitute guessed allocation costs,
padding bytes, a global compact-body bypass, or a second collection or map codec.

#### Swift

Swift structs, enums, tuples, and collection values are value storage. Top-level value reads and
nested value serializers should not reserve their own self storage. The holder that owns the value,
such as a struct field, array backing store, dictionary entry storage, or boxed/dynamic
materialization path, owns the corresponding graph-budget reservation.

Array, dictionary, and set serializers may reserve lower-bound backing storage using stable Swift
type-size information, such as `MemoryLayout<T>.stride`, when they allocate or reserve that storage.
Class, existential, or boxed materialization paths reserve owner storage when Fory creates the
retained object or box. Runtime object-layout probing should not be added to hot read paths.

#### Go

Go structs and slice or map headers are value storage unless a pointer, interface materialization, or
other heap owner allocates them. Top-level deserialization and struct value serializers should not
reserve the returned struct or a nested inline struct by themselves. Pointer serializers reserve the
concrete struct storage when they allocate a retained `*T`.

Slice, array, map, and set serializers reserve the backing or entry storage they allocate from
declared counts. Element and entry widths should come from stable type information captured by the
serializer or resolver when possible; read loops should not recompute reflective size information
when the owner already knows the concrete type. Interface or dynamic paths reserve only storage that
Fory clearly materializes and retains.

#### C\#

C# combines reference owners and inline value types. Classes, arrays, lists, dictionaries, hash sets,
and other heap containers reserve a nonzero shallow owner cost plus direct backing, reference-slot,
or inline element storage. A dictionary is a reference-type container even when its key or value type
is a struct, so the dictionary owner is still charged separately from its entry storage.

Value structs do not reserve their own self storage when read inline; the holder that stores the
struct, such as an object field, array element, list backing store, dictionary entry, box, or dynamic
materialization path, owns that reservation. Boxing, `object`, and dynamic materialization paths
reserve a boxed owner when Fory creates the retained box. Owner constants should be real portable
lower bounds for the relevant C# object or container shape, not placeholder markers.

Fory implementations should not guess object headers, array headers, allocator headers, debug-mode fields, hash
buckets, tree links, hash-chain links, node headers, map-entry objects, spare blocks, or runtime
table layouts unless the owner path has a cheap, stable, explicit lower-bound storage signal and
documents the formula. Owner constants should be real lower bounds for the owner shape, not
placeholder markers.

## Skip Semantics

Skipping unknown or incompatible data is classified by concrete impact, not by
whether the Fory implementation materializes a temporary value.

Directly consuming encoded contents is useful when it is simple and owned by the
current reader path. It is not a security requirement for complex fields such
as lists, sets, and maps. A Fory implementation may materialize a value and discard it when
that preserves the existing serializer ownership model.

For extension, dynamic, or user-owned types, the owning Fory implementation may not always
have enough information to skip without invoking a registered serializer. In
that case, classify the behavior by concrete impact:

- Resource leak, retained state, no-progress loop, or policy bypass is
  security-relevant.
- Bounded materialization followed by an error or discard is allowed unless it
  creates meaningful memory or CPU pressure.
- Pure strictness about whether a skipped value used one specific encoding shape
  is not a security issue.

## Metadata And Type Resolution

Metadata parsing is security-sensitive when it affects retained read-side state,
type dispatch, or policy decisions.

Metadata readers should:

- Avoid unbounded recursion in nested metadata structures.
- Avoid unbounded table growth from attacker-controlled metadata streams.
- Validate metadata bodies before using them to bypass or replace existing
  policy decisions.
- For Java metadata paths, keep name-level checks such as `TypeChecker` and the
  disallowed-class list before `Class.forName` by routing remote class-name
  loading through the existing `TypeResolver.loadClass` owner. Do not bypass
  that owner with direct class loading from TypeDef or TypeMeta names. A rejected
  input name must not cause class loading. Preserve registration, dynamic-loading,
  and unknown-type semantics while moving this decision before loading. Checks
  that require a materialized `Class<?>` remain after loading; do not replace
  them with string-only approximations.
- Pass a complete input array descriptor to `TypeChecker`. Input may derive up
  to six array dimensions from an accepted component class. Higher-dimensional
  arrays require an exact trusted full-array registration or checked name-cache
  entry so input cannot make the JVM derive an unbounded family of array classes.
- Reset or release metadata state at the correct root-operation boundary.

A class-resolution cache reachable from untrusted deserialization may publish
an entry only from explicit trusted configuration or after the active class
policy has accepted the resolved class. A cache hit therefore represents an
already trusted and validated `Class<?>` and should use that cached class
without repeating class loading or name-level `TypeChecker` work. Only a cache
miss performs those name-level checks and publishes the accepted result.
Checks that require the materialized `Class<?>` remain owned by their existing
caller. A cache entry that stores a data-only unknown-class placeholder may
return that same placeholder on an exact hit, but must not authorize loading the
original missed wire name.
Exact registered-name-table hits are trusted for both ID and name registrations,
and exact checked name-cache hits are trusted. After both exact lookups miss, a
reader must not infer another accepted name from inverse registration,
class-keyed state, or `Class.getName()`. A custom-name registration does not by
itself publish the Java class name as an additional alias; ID registration does
publish the Java class name.

Remote metadata that can create persistent read state must be bounded before
that state is retained. The check is resource control only: it must not change
wire compatibility, type registration, dynamic class loading, unknown-type
handling, deserialization policy, or schema-evolution semantics. Failed or
incompatible metadata must not consume schema-version limits, and metadata
cache hits or generated field readers must not add validation, hashing,
allocation, or policy work for these limits. The concrete sequence for metadata
parsing, cache publishing, local-header matching, and counting belongs to the
[xlang implementation guide](../specification/xlang_implementation_guide.md).

The checked metadata cache is the only owner of whether a received TypeDef or
TypeMeta header has already been validated. A metadata cache hit means the
header was previously parsed, body/hash-validated, policy-checked, and
published by the owning cache, so the reader must skip the remaining metadata
body and use the cached metadata without repeating body validation, hash
validation, limit checks, local-schema checks, or policy work. The
protocol-defined 52-bit TypeDef/TypeMeta header hash is the unique schema
identity. A known expected local header match is a local-schema hit and must
skip the body without comparing field arrays or metadata bytes, publishing to
the remote cache, or consuming a schema-version count. A metadata cache miss is
the only path that parses the metadata body, validates its hash and shape, and
enforces metadata limits. The low 12 header bits belong only to the current
frame. A hit uses the current size and optional extension for bounds and skip
without validating current reserved or compression flags; low-flag validation
belongs to the first miss. After this first validation, the miss path may
build local metadata when no local header was available before the parse. The
validated received 52-bit hash alone is compared with that local header hash;
equality selects the local owner without comparing encoded bytes or fields.
Non-local metadata is published to the remote cache only while its schema-version
and logical-type quotas have room. After a quota is exhausted, readers still
parse and validate the complete metadata and decode the value, retaining the
metadata only for existing operation or explicit metadata-context references.
Overflow metadata and its derived serializers, layouts, and read hints must not
enter persistent schema-indexed caches. Existing root reset boundaries prevent
stale logical lookup and cumulative retention across requests. Reusable backing
slots may retain logically inaccessible values until overwritten; their retention
is bounded by backing capacity rather than all previously received schemas.
Immediate physical clearing is not required. These retention limits do not replace metadata byte and
field-count limits or other deserialization checks. Do not add
separate nullable flags, sentinel headers, per-TypeInfo acceptance markers, or
parallel state to represent this decision.

Checked MetaString caches follow the same ownership rule. A cache miss is the
only path that reads and validates a new MetaString body before publishing it.
The protocol-defined wire hash alone is the MetaString cache identity. A cache
hit means that identity was already validated, so the reader checks that the
current frame body is readable, skips its declared length, and uses the cached
value without rehashing, comparing the length or body bytes, or repeating
validation. A different body or length carrying the same hash is not a second
protocol identity that the reader must reject; resolving it to the cached value
is the defined cache semantics, not a cache-poisoning or policy-bypass defect.
Do not add hit-time byte or length comparison or other parallel acceptance
state for MetaString caches.

Only metadata that is actually carried as a TypeDef or TypeMeta body is subject
to metadata body and schema-version limits. Compatible named enum, ext, and
union metadata normally has one version, but still counts against remote
metadata total limits when it is sent as shared metadata. Pure id-based `TYPED_*`
and unbound non-evolving `ENUM`, `STRUCT`, `EXT`, and `UNION` values do not carry
TypeDef bodies and must stay on the non-TypeDef path. For `UNBOUND` struct
TypeDefs, non-local evolved versions bound to a static local target `T` count
against `T`'s `maxSchemaVersionsPerType` quota, while anonymous unbound TypeDefs
encountered without a static target (such as compatible skip) count against a
bounded anonymous quota bucket; after saturation, readers continue parsing and
decoding or skipping without publishing to persistent caches. External unscoped
`MetaReadContext` instances shared across calls must also enforce a bounded
session slot cap.

Remote metadata bodies and struct field lists must also be bounded on the cold
metadata parse path. `maxTypeMetaBytes` limits the encoded metadata body bytes
for one received TypeDef or TypeMeta body, excluding the 8-byte header and any
extended-size varint. `maxTypeFields` limits the number of fields declared by
one received struct metadata body. For Java native TypeDef class layers, the
field limit applies to the total field count across the class layers in that
one TypeDef. These limits are checked before copying, decompressing, reserving,
or allocating from attacker-declared metadata sizes or field counts.

The default limits are `maxTypeFields = 512` and `maxTypeMetaBytes = 4096`.
Fory implementations should report limit failures as possible malicious data and tell users
to increase the exact option only when the data is not malicious. These limits
must not introduce validation on metadata cache-hit, generated serializer, or
already-resolved type-id hot paths.

Metadata byte-form strictness alone is not a security requirement. Rejecting a
metadata shape is useful only when the owner wants that strictness or when the
shape changes type identity, retained state, resource use, or policy behavior.

## Reference Tracking

Reference tracking is part of the wire protocol and is performance-sensitive.
Readers may use sentinel values and shared value-bearing branches to keep hot
paths compact.

Reference tracking validation is security-relevant when malformed input can:

- Access an out-of-range reference without reporting an error.
- Leave retained reference state after a failed root operation.
- Register unbounded callbacks or resolver state before the referenced value is
  available.
- Cause a no-progress loop or crash.

Reference tracking validation is not required merely because a malformed flag is
not rejected at the earliest possible byte. Lazy rejection is acceptable when
the root operation still returns an error and no security invariant is violated.
The downstream error does not need to be a dedicated reference-protocol error.

## Error Propagation And Cleanup

Fory implementations may intentionally use lazy error propagation. After a read records
an error, later read steps may continue until the outer operation observes and
returns the error.

This is acceptable when the continued work cannot:

- Crash or panic.
- Allocate or retain attacker-controlled state.
- Leak resources.
- Bypass required cleanup.
- Return success across an explicit validation or policy boundary.

Nested `try`/`finally` or equivalent cleanup should be added only when the
outer root-operation cleanup cannot cover the state or resource owned by the
nested path.

## Performance Requirements

Security validation must preserve Fory hot-path performance. Do not add
validation solely for strictness when it introduces:

- Per-element object allocation.
- Dynamic dispatch or callbacks in hot loops.
- Wrapper objects or result carriers on success paths.
- Extra copying for buffer-backed string, binary, or primitive-array reads.
- Branches that do not protect a security invariant.
- Helper calls or generated-code expansion whose only purpose is to normalize
  an eventual error's type, message, location, or timing.

Prefer owner-local checks that can be inlined and that already use information
available in the current serializer. Do not move serializer-owned semantics into
generic read-context helpers.

## Classification Guide

Use the following questions when reviewing deserialization behavior:

1. Can this input crash, panic, or access memory out of bounds?
2. Can a small or unproven input length cause disproportionate allocation?
3. Can a stream-backed reader grow a buffer before exact read or skip proves the
   bytes exist?
4. Can a loop continue without byte progress or logical progress?
5. Can the path retain attacker-controlled state after the root operation fails?
6. Can the path leak resources or skip required cleanup?
7. Can the path return success across an explicit Fory policy boundary?
8. Is the proposed validation effectively free in the relevant hot path?

If the answer to the first seven questions is no, the issue is normally not a
security finding. If the validation is not effectively free, avoid adding it
unless the protocol owner explicitly requires it.

## Documentation Boundaries

Security model documents must not include exploit samples, CVE narratives,
line-level vulnerability candidates, branch history, migration timelines, or
cleanup plans. Keep those details in private reports, issues, or pull requests
as appropriate.

Public security documentation should describe durable boundaries and invariants,
not the history of how the implementation reached them.
