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

Declared-type serialization and deserialization work without registering plain data classes by
default. Pass the concrete target type to `deserialize(...)` with `Class<T>` or `TypeRef<T>` (including
`MemoryBuffer`, `ForyInputStream`, and `ForyReadableChannel` overloads), and Fory handles both xlang
and native modes, both compatible and non-compatible modes, and shared/cyclic references (`@Ref`) even
with `requireClassRegistration(true)` enabled.

```java
import java.util.List;
import org.apache.fory.Fory;
import org.apache.fory.reflect.TypeRef;

static final Fory FORY = Fory.builder().build();
static final TypeRef<List<User>> USER_LIST_TYPE = new TypeRef<List<User>>() {};

byte[] userBytes = FORY.serialize(user);
User decoded = FORY.deserialize(userBytes, User.class);

byte[] listBytes = FORY.serialize(users);
List<User> decodedList = FORY.deserialize(listBytes, USER_LIST_TYPE);
```

## When Registration Is Required

Class registration (`requireClassRegistration(true)`, enabled by default) prevents untrusted input
from selecting arbitrary classes dynamically. Register types explicitly when your application uses
any of the following:

- **Polymorphic fields or elements**: fields or container elements declared as `Object`, interfaces,
  abstract classes, or annotated with `@ForyField(dynamic = ForyField.Dynamic.TRUE)` to preserve
  runtime subtype identity.
- **Untyped or dynamic root deserialization**: `fory.deserialize(bytes)`,
  `fory.deserialize(bytes, Object.class)`, `fory.deserialize(ByteBuffer)`, or out-of-band
  `fory.deserialize(bytes, buffers)`.
- **Custom serializers**: registering custom codecs via `registerSerializer(...)` or
  `registerSerializerAndType(...)`.
- **Native-mode non-plain-data classes** (with `requireClassRegistration(true)`): `Throwable`,
  `Externalizable`, classes with custom JDK serialization hooks (`writeObject`, `readObject`,
  `writeReplace`, `readResolve`), custom `Collection` or `Map` subclasses, and non-allowlisted JDK
  classes.
- **GraalVM Native Image**: build-time AOT registration combined with `ensureSerializersCompiled()`.

Keep `requireClassRegistration(true)` enabled when deserializing untrusted data. If you disable it
for dynamic class loading, configure a `TypeChecker` as described below.

## Class Registration

### Register by ID

Use `Fory#register` with an automatically assigned ID or an explicit ID:

```java
Fory fory = Fory.builder().withXlang(false).build();
fory.register(Order.class);        // Automatically assigned ID
fory.register(Customer.class, 10); // Explicit ID
```

Automatically assigned IDs depend on registration order, so readers and writers must register the
same classes in the same order when relying on untyped or polymorphic dispatch. With explicit IDs,
the order may differ, but each ID must map to the same class on both sides.

`registerSerializer(Foo.class, ...)` is sufficient to use `Foo` when class registration is enabled.
Use `registerSerializerAndType(Foo.class, ...)` when you also want Fory to assign a numeric type ID.
A fixed set of common JDK interfaces does not require explicit registration. This includes
`Serializable`, `CharSequence`, `Comparable`, `Cloneable`, `Runnable`, `Callable`, common time and
collection interfaces, `Comparator`, `Spliterator`, `Stream`, `Collector`, and types in the
`java.util.function` package. Concrete implementation classes still follow the normal registration
rules.

### Register by Name

Numeric IDs provide the smallest class metadata. Register by name when coordinating numeric IDs is
inconvenient:

```java
fory.register(Foo.class, "demo.Foo");
// or with explicit namespace and type name
fory.register(Foo.class, "demo", "Foo");
```

If there are no duplicate names for types, use a name without a namespace prefix to reduce
serialized size.

For untyped or polymorphic reads, readers and writers must register the same name for each class.
Name registration uses more bytes than numeric ID registration, but it does not depend on
registration order.

### Registration Freeze

Complete all class and serializer registrations before the first root `serialize`, `deserialize`, or
`copy` call on a `Fory` or `ThreadSafeFory` instance. Starting any root operation permanently freezes
that instance's registry—even if the operation throws an exception. Every subsequent registration
attempt fails immediately without modifying the registry.

### Asymmetric Registration Interoperability

Writers and readers do not need matching registration styles when the reader provides a concrete
target `Class<T>` or `TypeRef<T>`. Any combination of unregistered (`UNBOUND`), numeric-ID
(`BY_ID`), and name-registered (`BY_NAME`) peers interoperates on declared-type reads. For example,
a service that registers `Order` by ID or name can produce bytes that another service deserializes
directly with `fory.deserialize(bytes, Order.class)` without registering `Order` locally, and vice
versa. Matching IDs or names are only required when the reader resolves the type dynamically without
a concrete target type.

## Security Configuration

### Type Checker

When class registration is disabled, use `ForyBuilder#withTypeChecker` to restrict the classes Fory
can serialize and deserialize. Implement `TypeChecker` only when you need custom matching logic.
Array classes are passed to custom checkers in `Class#getName()` format, such as
`[[Lorg.example.Foo;`. Custom checkers must handle this format explicitly. `AllowListChecker`
handles array component names automatically.

### AllowListChecker

`AllowListChecker` provides exact-name and package-prefix allow and disallow rules:

```java
AllowListChecker checker = new AllowListChecker(AllowListChecker.CheckLevel.STRICT);
checker.allowClass("org.example.*");
checker.disallowClass("org.example.internal.*");
Fory fory = Fory.builder().withXlang(false)
  .requireClassRegistration(false)
  .withTypeChecker(checker)
  .build();
```

`STRICT` rejects every class outside the allow list. `WARN` rejects disallowed classes and logs a
warning for classes outside the allow list. `DISABLE` skips allow-list checking.

Configure disallow rules before the first `serialize`, `deserialize`, or `copy` call. To use
different disallow rules later, create a new Fory instance.

## Limit Max Deserialization Depth

`ForyBuilder#withMaxDepth` limits nested deserialization depth. The default is 50. Fory throws
`ForyException` when input exceeds the configured depth.

```java
Fory fory = Fory.builder()
  .withXlang(false)
  .withMaxDepth(100)
  .build();
```

## Best Practices

1. Prefer declared-type deserialization (`Class<T>` or `TypeRef<T>`) for plain data classes so registration stays minimal.
2. Keep `requireClassRegistration(true)` enabled for untrusted input.
3. Register types explicitly when using polymorphic fields, untyped reads, custom serializers, native non-plain-data classes, or GraalVM Native Image.
4. Prefer explicit numeric IDs or names over auto-assigned IDs when readers and writers share a registered type contract.
5. Configure all classes, serializers, and disallow rules before the first `serialize`, `deserialize`, or `copy` call.
6. Configure `AllowListChecker` if you disable class registration.

## Related Topics

- [Configuration](configuration.md) - ForyBuilder security options
- [Custom Serializers](custom-serializers.md) - Register custom serializers
- [Troubleshooting](troubleshooting.md) - Common registration issues
