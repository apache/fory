---
title: Java Native Serialization
sidebar_position: 2
id: native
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

Java native serialization is the Java-only wire format selected with `withXlang(false)`. Use it
when every writer and reader is a Java/JVM process and the payload should follow the JVM type system
instead of the portable xlang type system. Native serialization is the right starting point for
Java/JVM-only replacements of JDK serialization, Kryo, FST, Hessian, or Java-only Protocol Buffers
payloads.

Native serialization in this page means Fory's `xlang=false` wire mode. It is separate from GraalVM
native image support, which is covered in [GraalVM Native Image](graalvm.md).

Use [Cross-Language Interoperability](basic-serialization.md#cross-language-interoperability), the default Java mode, when bytes must be read by
non-Java Fory implementations.

## When To Use Native Serialization

Use native serialization when:

- A payload is produced and consumed only by Java/JVM applications.
- The object model uses Java-specific types, JDK collections, wrapper types, inheritance,
  interfaces, or polymorphism that do not need a cross-language schema.
- Existing classes rely on JDK serialization hooks such as `writeObject`, `readObject`,
  `writeReplace`, `readResolve`, `readObjectNoData`, or `Externalizable`.
- You need Java object copy through `Fory.copy(...)`.
- Large primitive arrays or binary payloads should use native-mode out-of-band buffers.
- You are replacing Java-only serialization frameworks and want the broadest Java object surface.

Use xlang serialization instead when the payload must be read by Python, C++, Go,
Rust, JavaScript/TypeScript, C#, Swift, Dart, Scala, Kotlin, or another
non-Java implementation.

## Create a Native-Mode Fory Instance

Plain data classes work without registration in native mode when you pass a target `Class<T>` or
`TypeRef<T>` to `deserialize(...)`, even with `requireClassRegistration(true)` enabled:

```java
import org.apache.fory.Fory;

Fory fory = Fory.builder()
    .withXlang(false)
    .withRefTracking(true)
    .build();

byte[] bytes = fory.serialize(order);
Order decoded = fory.deserialize(bytes, Order.class);
```

Create and reuse a `Fory` or `ThreadSafeFory` instance for each configuration. Fory creation is not
cheap because Fory caches class metadata, serializers, and generated code.

```java
import org.apache.fory.Fory;
import org.apache.fory.ThreadSafeFory;

ThreadSafeFory fory = Fory.builder()
    .withXlang(false)
    .withRefTracking(true)
    .buildThreadSafeFory();
```

If you need registration (for polymorphic fields, untyped reads, custom serializers, or non-plain-data
native classes), complete all registrations before the first `serialize`, `deserialize`, or `copy`
call; registration freezes permanently on first use. Use a separate Fory instance when class loader,
registration, security, schema evolution, or reference-tracking settings differ.

## Schema Evolution

Native serialization defaults to compatible mode, so readers can tolerate schema changes during
rolling deployments when the schema metadata remains compatible:

```java
Fory fory = Fory.builder()
    .withXlang(false)
    .build();
```

Compatible mode lets readers tolerate added, removed, or reordered fields when the schema metadata
remains compatible. It also enables metadata sharing by default. See [Schema Evolution](schema-evolution.md)
for field IDs, class version checks, meta sharing, and unknown-class handling.

For faster serialization and smaller size, set `.withCompatible(false)` only when
every reader and writer always uses the same class schema.

## Registration And Security

Class registration is enabled by default (`requireClassRegistration(true)`). Plain data classes do
not require registration when deserialized with a concrete target `Class<T>` or `TypeRef<T>`.

Register classes explicitly in native mode before the first root `serialize`, `deserialize`, or
`copy` call when you use:

- Polymorphic fields or elements (`Object`, interfaces, abstract classes, or
  `@ForyField(dynamic = ForyField.Dynamic.TRUE)`)
- Untyped root reads (`deserialize(bytes)`, `deserialize(bytes, Object.class)`,
  `deserialize(ByteBuffer)`, or out-of-band `deserialize(bytes, buffers)`)
- Custom serializers (`registerSerializer` / `registerSerializerAndType`)
- Non-plain-data classes: `Throwable`, `Externalizable`, classes with custom JDK serialization hooks
  (`writeObject`, `readObject`, `writeReplace`, `readResolve`), custom `Collection`/`Map`
  subclasses, and non-allowlisted JDK classes
- GraalVM Native Image build-time AOT compilation (`ensureSerializersCompiled()`)

```java
Fory fory = Fory.builder()
    .withXlang(false)
    .requireClassRegistration(true)
    .build();

fory.register(Order.class, 100);
fory.register(LineItem.class, 101);

byte[] bytes = fory.serialize(order);
// Deserialize directly without passing a target class
Order decoded = (Order) fory.deserialize(bytes);
```

Explicit numeric IDs avoid registration-order drift. If you use `fory.register(MyClass.class)`
without an ID, every writer and reader must register classes in the same order for untyped or
polymorphic reads. Name-based registration is also available when type ID coordination is harder:

```java
fory.register(Order.class, "com.example", "Order");
```

Unregistered, ID-registered, and name-registered peers interoperate whenever the reader provides a
concrete target `Class<T>` or `TypeRef<T>`. Registration freezes permanently on the first root
`serialize`, `deserialize`, or `copy` call (even if it fails).

Disable class registration only in trusted environments. If you need dynamic class loading, install
a `TypeChecker` or `AllowListChecker` so deserialization can reject unexpected classes:

```java
import org.apache.fory.Fory;
import org.apache.fory.resolver.AllowListChecker;

AllowListChecker checker = new AllowListChecker(AllowListChecker.CheckLevel.STRICT);
checker.allowClass("com.example.*");

Fory fory = Fory.builder()
    .withXlang(false)
    .requireClassRegistration(false)
    .withTypeChecker(checker)
    .withMaxDepth(100)
    .build();
```

Use `withMaxDepth(...)` to cap object graph depth for untrusted or externally supplied payloads.
See [Type Registration](type-registration.md) for the full security configuration.

## Java Object Surface

Native serialization owns the Java-specific object surface:

- POJOs, records, enums, primitive arrays, object arrays, and common JDK collections.
- Inheritance, interfaces, polymorphic fields, shared references, and circular object graphs.
- Java wrapper and collection behavior that does not have to map to a portable xlang type.
- JDK serialization hooks for classes that require Java serialization compatibility.
- Custom serializers registered with `registerSerializer(...)` or `registerSerializerAndType(...)`.

For ordinary application classes, Fory can use generated serializers and avoid JDK
`ObjectOutputStream` semantics. Classes that require JDK serialization hooks may use the Java
serialization-compatible path; prefer a Fory custom serializer for hot classes when the hook-based
path is too expensive.

## JDK custom serialization

Classes that depend on JDK serialization hooks use the dedicated [JDK Custom Serialization](jdk-serialization.md) guide. Fory honors those object hooks in native mode, but Fory bytes are not `ObjectOutputStream` bytes.

## Object Graphs And Reference Tracking

Native mode supports shared references and circular references when reference tracking is enabled:

```java
Fory fory = Fory.builder()
    .withXlang(false)
    .withRefTracking(true)
    .build();
```

Disable reference tracking only for value-shaped graphs where identity and cycles are not part of
the data model:

```java
Fory fory = Fory.builder()
    .withXlang(false)
    .withRefTracking(false)
    .build();
```

Reference tracking is a semantic choice. Turning it off can improve performance and reduce payload
size, but repeated references deserialize as distinct objects and cycles are unsupported.

## Object Copy

Fory can deep-copy Java objects without materializing a byte array. For full copy semantics, custom
copy hooks, and troubleshooting, see [Object Copy](object-copy.md).

```java
Fory fory = Fory.builder()
    .withXlang(false)
    .withRefCopy(true)
    .build();

MyClass copy = fory.copy(original);
```

`withRefCopy(true)` controls reference preservation for copy operations. It is separate from
`withRefTracking(...)`, which controls serialization and deserialization.

## Zero-Copy Serialization

Native mode supports out-of-band `BufferObject` payloads for large binary values and primitive
arrays:

```java
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collection;
import java.util.List;
import java.util.stream.Collectors;
import org.apache.fory.Fory;
import org.apache.fory.memory.MemoryBuffer;
import org.apache.fory.serializer.BufferObject;

Fory fory = Fory.builder()
    .withXlang(false)
    .build();

List<Object> value = Arrays.asList("str", new byte[1000], new int[100], new double[100]);
Collection<BufferObject> bufferObjects = new ArrayList<>();
byte[] bytes = fory.serialize(value, bufferObject -> !bufferObjects.add(bufferObject));
List<MemoryBuffer> buffers = bufferObjects.stream()
    .map(BufferObject::toBuffer)
    .collect(Collectors.toList());

Object decoded = fory.deserialize(bytes, buffers);
```

The callback returns `false` for buffers that should be sent out-of-band. The main byte array still
contains the root object graph and references the buffers in callback order. Because out-of-band
`deserialize(bytes, buffers)` is an untyped root read, register any custom application classes
contained in out-of-band payloads when `requireClassRegistration(true)` is enabled.

Use this when the transport can carry the main payload and buffers separately. If the stream is
stored or sent as one byte array, omit the callback and let Fory keep buffer contents in-band.

Native serialization also supports byte arrays, `MemoryBuffer`, `ByteBuffer`, `OutputStream`,
`ForyInputStream`, and `ForyReadableChannel` APIs. Choose the API that matches the boundary you
already own; avoid copying through `byte[]` when a buffer or stream is already available.

## Class Loaders

```java
ClassLoader loader = Thread.currentThread().getContextClassLoader();

Fory fory = Fory.builder()
    .withXlang(false)
    .withClassLoader(loader)
    .build();
```

Each `Fory` instance is tied to one class loader because class metadata and serializers are cached.
Build a separate Fory instance for each application, plugin, or tenant class loader instead of switching
loaders on an existing instance.

## Performance Guidelines

- Reuse `Fory` or `ThreadSafeFory` instances instead of rebuilding them per request.
- Prefer declared-type deserialization (`Class<T>` / `TypeRef<T>`) for plain data classes; register
  polymorphic or untyped classes with explicit numeric IDs for compact type metadata and stable
  deployments.
- Use `.withCompatible(false)` only when every reader and writer always uses the same class schema
  and the application wants faster serialization and smaller size.
- Disable reference tracking for value-shaped graphs with no identity or cycles.
- Use async compilation on ordinary JVMs when startup latency can tolerate interpreter-first
  serialization:

  ```java
  Fory fory = Fory.builder()
      .withXlang(false)
      .withAsyncCompilation(true)
      .build();
  ```

- Keep runtime code generation enabled on ordinary JVMs. Use static generated serializers for
  GraalVM native image and Android flows.
- Use zero-copy out-of-band buffers for large primitive arrays or binary fields when the transport
  supports split payloads.
- Replace expensive JDK serialization hooks with Fory custom serializers for hot classes when the
  object contract allows it.

## Native And Xlang Comparison

| Requirement                            | Use native serialization | Use xlang serialization |
| -------------------------------------- | ------------------------ | ----------------------- |
| Java/JVM-only payloads                 | Yes                      | Optional                |
| Non-Java readers or writers            | No                       | Yes                     |
| Broad Java object surface              | Yes                      | Limited to xlang types  |
| JDK serialization hooks                | Yes                      | No                      |
| Java object copy                       | Yes                      | No                      |
| Portable type mapping across languages | No                       | Yes                     |
| Compatible schema evolution by default | Yes                      | Yes                     |
| Same-schema performance optimization   | Yes                      | No                      |

## Troubleshooting

### A non-Java implementation cannot read the payload

The writer is using native serialization. Rebuild the writer with `.withXlang(true)` and align type
registration with every peer.

### A class is rejected during deserialization

For plain data classes with a known target type, pass the target class (`fory.deserialize(bytes, Order.class)`)
or `TypeRef<T>`. When deserializing untyped roots, polymorphic fields, or non-plain-data classes
(`Throwable`, `Externalizable`, custom JDK serialization hooks, custom `Collection`/`Map` subclasses,
or non-allowlisted JDK classes), keep `requireClassRegistration(true)` and register the class before
the first root operation. If dynamic class loading is intentional, use `requireClassRegistration(false)`
only with an allow-listing `TypeChecker`.

### A rolling deployment fails after a field change

Native serialization defaults to compatible mode. Keep that default when writer and reader versions
can differ, and add stable field metadata for long-lived schemas.

### Object identity is not preserved

Enable `.withRefTracking(true)` for serialization and deserialization. For `Fory.copy(...)`, enable
`.withRefCopy(true)`.

### A migrated boundary receives both JDK and Fory bytes

Use `JavaSerializer.serializedByJDK(...)` only at the mixed-format boundary, then route JDK bytes to
`ObjectInputStream` and Fory native bytes to `fory.deserialize(...)`.

## Related Topics

- [Basic Serialization](basic-serialization.md) - Xlang-first Java quickstart
- [Cross-Language Interoperability](basic-serialization.md#cross-language-interoperability) - Cross-language Java payloads
- [Configuration](configuration.md) - Java builder options
- [Schema Evolution](schema-evolution.md) - compatible mode and same-schema optimization
- [Type Registration](type-registration.md) - Registration and security
- [Object Copy](object-copy.md) - Deep-copy semantics
- [Custom Serializers](custom-serializers.md) - Custom Java serializers
- [Static Generated Serializers](static-generated-serializers.md) - Build-time generated serializers
- [GraalVM Native Image](graalvm.md) - Native-image platform support
