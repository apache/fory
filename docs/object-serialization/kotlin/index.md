---
title: Kotlin Object Serialization
sidebar_position: 0
id: index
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

Apache Fory™ Kotlin provides optimized serializers for Kotlin types, built on top of Fory Java. It supports xlang mode for cross-language payloads and native mode for Kotlin/JVM-only object serialization. Most standard Kotlin types work out of the box with the default Fory Java implementation, while Fory Kotlin adds additional support for Kotlin-specific types.

Supported types include:

- `data class` serialization
- Unsigned primitives: `UByte`, `UShort`, `UInt`, `ULong`
- Unsigned arrays: `UByteArray`, `UShortArray`, `UIntArray`, `ULongArray`
- Stdlib types: `Pair`, `Triple`, `Result`
- Ranges: `IntRange`, `LongRange`, `CharRange`, and progressions
- Collections: `ArrayDeque`, empty collections (`emptyList`, `emptyMap`, `emptySet`)
- `kotlin.time.Duration`, `kotlin.text.Regex`, `kotlin.uuid.Uuid`

## Features

Fory Kotlin inherits all features from Fory Java, plus Kotlin-specific optimizations:

- **High Performance**: JIT code generation, zero-copy, 20-170x faster than traditional serialization
- **Kotlin Type Support**: Optimized serializers for data classes, unsigned types, ranges, and stdlib types
- **Default Value Support**: Automatic handling of Kotlin data class default parameters during schema evolution
- **Static Xlang Serializers**: KSP-generated schema serializers for Kotlin/JVM and Android xlang mode
- **Schema IDL Generation**: Fory compiler output for Kotlin models, sealed unions, and schema modules
- **Kotlin gRPC Support**: Coroutine service companions that use Fory payload serialization
- **Schema Evolution**: Forward/backward compatibility for class schema changes

See [Java Features](../java/index.md#features) for complete feature list.

## Installation

### Maven

```xml
<dependency>
  <groupId>org.apache.fory</groupId>
  <artifactId>fory-kotlin</artifactId>
  <version>1.7.8</version>
</dependency>
```

### Gradle

```kotlin
implementation("org.apache.fory:fory-kotlin:1.7.8")
```

### JDK25+

Kotlin uses the Fory Java core when running. On JDK25+, opening `java.lang.invoke` to Fory core is
also recommended. It avoids the current-JDK Unsafe fallback and is required when Unsafe
access is disabled or unavailable, including with `--sun-misc-unsafe-memory-access=deny`. Use
`ALL-UNNAMED` when Fory is on the classpath:

```bash
--add-opens=java.base/java.lang.invoke=ALL-UNNAMED
```

Use the Fory core module name when Fory is on the module path:

```bash
--add-opens=java.base/java.lang.invoke=org.apache.fory.core
```

## Quick Start

Plain Kotlin data classes work without registration when deserializing with the
reified `deserialize<T>` extension, even with `requireClassRegistration(true)`
(the default) enabled:

```kotlin
import org.apache.fory.ThreadSafeFory
import org.apache.fory.kotlin.ForyKotlin
import org.apache.fory.kotlin.deserialize

data class Person(val name: String, val id: Long, val github: String)
data class Point(val x: Int, val y: Int, val z: Int)

fun main() {
    // Reuse Fory instances across serializations.
    // Defaults: xlang=true, compatible=true, requireClassRegistration=true, trackingRef=false.
    val fory: ThreadSafeFory = ForyKotlin.builder()
        .withXlang(true)
        .buildThreadSafeFory()

    val p = Person("Shawn Yang", 1, "https://github.com/chaokunyang")
    val decodedPerson = fory.deserialize<Person>(fory.serialize(p))
    val decodedPoint = fory.deserialize<Point>(fory.serialize(Point(1, 2, 3)))
    val decodedList = fory.deserialize<List<Person>>(fory.serialize(listOf(p)))
    println(decodedPerson)
    println(decodedPoint)
    println(decodedList)
}
```

`fory.deserialize<T>(bytes)` works on any `BaseFory` (including `ThreadSafeFory`)
and automatically selects `Class<T>` or `TypeRef<T>`. Use the Java overloads
(`deserialize(inputStream, Person::class.java)` or `TypeRef`) for streams and
channels.

Register types explicitly before the first `serialize`, `deserialize`, or `copy`
call only when you need polymorphism (`Any`, interfaces, sealed/abstract types),
untyped `fory.deserialize(bytes)`, custom serializers, native-mode non-plain-data
classes, GraalVM Native Image AOT, or KSP `@ForyUnion` sealed classes
(`KotlinSerializers.registerUnion(...)`).

## Xlang Mode And Native Mode

Use xlang mode for cross-language payloads and schemas shared with other Fory implementations. Xlang mode is the default Kotlin wire mode through the JVM builder, and Kotlin examples that use it set `.withXlang(true)` explicitly so the mode choice is visible.

Use native mode for Kotlin/JVM-only traffic. Native mode is selected with `.withXlang(false)` and inherits the JVM native-mode object serialization path from Fory Java while adding Kotlin-specific serializers for data classes, unsigned values, ranges, stdlib types, and generated serializers. It is optimized for JVM and Kotlin type systems and is the right path for same-language Kotlin/JVM framework replacement payloads. Compatible mode is enabled by default. Set `.withCompatible(false)` only when every reader and writer uses the same Kotlin/JVM schema and you want faster serialization and smaller size.

See [Configuration](configuration.md) for Kotlin builder setup and [Java Native Serialization](../java/native.md) for the full JVM native-mode behavior.

## Built on Fory Java

Fory Kotlin is built on top of Fory Java. Most configuration options, features, and concepts from Fory Java apply directly to Kotlin. Refer to the Java documentation for:

- [Configuration](../java/configuration.md) - All ForyBuilder options
- [Basic Serialization](../java/basic-serialization.md) - Serialization patterns and APIs
- [Type Registration](../java/type-registration.md) - Class registration and security
- [Schema Evolution](../java/schema-evolution.md) - Forward/backward compatibility
- [Custom Serializers](../java/custom-serializers.md) - Implement custom serializers
- [Compression](../java/compression.md) - Int, long, and string compression
- [Troubleshooting](../java/troubleshooting.md) - Common issues and solutions

## Kotlin-Specific Documentation

- [Basic Serialization](basic-serialization.md) - Models, APIs, and interoperability in the default xlang mode
- [Configuration](configuration.md) - Kotlin-specific Fory setup requirements
- [Native Serialization](native.md) - Serializing Kotlin types in JVM-native mode
- [Schema Metadata](schema-metadata.md) - Kotlin annotations, nullability, references, and integer metadata
- [Default Values](default-values.md) - Kotlin data class default values support
- [Static Generated Serializers](static-generated-serializers.md) - KSP xlang/schema serializer generation
- [Kotlin gRPC Support](../../grpc/kotlin.md) - Coroutine stubs and service bases for Fory IDL services
- [Android Support](../java/android.md) - Android setup, R8 behavior, and release-build validation

Before decoding bytes from outside the application trust boundary, read
[Kotlin Security](security.md).
