---
title: Basic Serialization
sidebar_position: 1
id: basic-serialization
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

Xlang is the default serialization mode for Fory Kotlin. This page covers the basic serialization API and interoperability rules for that default mode.

## Cross-Language Interoperability

The following sections cover model generation, registration, and cross-language round trips in the default xlang mode.

Kotlin xlang serialization uses the JVM Fory implementation through `ForyKotlin`. Use it when
Kotlin payloads must be read by another supported Fory implementation. Plain data classes work
without registration when deserialized with a target type (`fory.deserialize<T>(bytes)`); register
types explicitly when peers use polymorphic fields, untyped deserialization, custom serializers,
KSP `@ForyUnion` sealed classes, or shared wire IDs/names.

Kotlin data classes, enums, and sealed-class models use the Kotlin integration and generated
serializers where applicable. Exact portable carrier mappings remain defined by the
[xlang type mapping](../../specification/xlang_type_mapping.md).

### Create a Fory Instance

```kotlin
import org.apache.fory.kotlin.ForyKotlin

val fory = ForyKotlin.builder()
    .withXlang(true)
    .build()
```

### First round trip

Use `import org.apache.fory.kotlin.deserialize` to call the reified `deserialize<T>` extension on
any `BaseFory` (including `ThreadSafeFory`). It automatically dispatches `Class<T>` for concrete
types and `TypeRef<T>` for generic roots such as `List<Person>`:

```kotlin
import org.apache.fory.ThreadSafeFory
import org.apache.fory.kotlin.ForyKotlin
import org.apache.fory.kotlin.deserialize

data class Person(val name: String, val age: Int)

fun main() {
    val fory: ThreadSafeFory = ForyKotlin.builder()
        .withXlang(true)
        .buildThreadSafeFory()

    val bytes = fory.serialize(Person("chaokunyang", 28))
    val result = fory.deserialize<Person>(bytes)
    println("${result.name} ${result.age}")

    // Generic roots work without registration too
    val listBytes = fory.serialize(listOf(result))
    val people = fory.deserialize<List<Person>>(listBytes)
    println(people)
}
```

For streams and channels (`ForyInputStream` and `ForyReadableChannel`), use the Java overloads
`deserialize(inputStream, Person::class.java)` or `deserialize(inputStream, PERSON_LIST_TYPE)` with
a cached `TypeRef<List<Person>>` constant.

### When Registration Is Required

Plain data classes do not require registration on declared-type reads, and unregistered (`UNBOUND`),
ID-registered (`BY_ID`), and name-registered (`BY_NAME`) peers interoperate whenever the reader
specifies a concrete target type. Register types before the first `serialize`, `deserialize`, or
`copy` call when you use:

- Polymorphic fields or elements (`Any`, interfaces, sealed classes, abstract classes)
- Untyped root deserialization (`fory.deserialize(bytes)`)
- Custom serializers (`registerSerializer` / `registerSerializerAndType`)
- KSP `@ForyUnion` sealed classes (`KotlinSerializers.registerUnion(...)`)
- Native-mode non-plain-data classes (`Throwable`, `Externalizable`, custom JDK serialization hooks,
  custom `Collection`/`Map` subclasses, or non-allowlisted JDK classes)
- GraalVM Native Image AOT compilation (`ensureSerializersCompiled()`)

```kotlin
val fory = ForyKotlin.builder().build()
fory.register(Person::class.java, "example.Person") // or numeric ID: fory.register(Person::class.java, 1)

val bytes = fory.serialize(Person("chaokunyang", 28))
// Deserialize directly without passing a target type
val decoded = fory.deserialize(bytes) as Person
```

See [Java Type Registration](../java/type-registration.md) for ID/name registration, registration
freeze, and asymmetric interoperability rules.
