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

# Apache Fory™ Scala

Apache Fory™ Scala provides optimized serializers for Scala types, built on top of Fory Java. It delivers **high-performance serialization** for the Scala ecosystem with full support for Scala-specific types and idioms.

Both Scala 2 and Scala 3 are supported.

Scala uses xlang mode for cross-language payloads by default. Use native mode
with `.withXlang(false)` for Scala/JVM-only traffic when you want the JVM native
object serialization path plus Scala-specific types such as case classes,
collections, tuples, options, and enumerations.

## Features

### Supported Types

Apache Fory™ Scala is tested and works with the following types:

- **Case classes**: Full support for case class serialization with all field types
- **Regular classes**: POJO/bean style classes with constructor parameters
- **Object singletons**: Scala `object` singletons preserve identity after deserialization
- **Collections**: `Seq`, `List`, `Vector`, `Set`, `Map`, `ArrayBuffer`, and other Scala collections
- **Tuples**: All tuple types from `Tuple1` to `Tuple22`
- **Option types**: `Some` and `None`
- **Either types**: `Left` and `Right`
- **Enumerations**: Both Scala 2 `Enumeration` and Scala 3 `enum`

### Scala-Specific Features

- **Default Value Support**: Automatic handling of Scala class default parameters during schema evolution
- **Singleton Preservation**: `object` singletons maintain referential equality after deserialization
- **Scala Collection Optimization**: Optimized serializers for Scala's immutable and mutable collections

## Quick Start

Plain Scala case classes work without registration when deserializing with a target type, even with
`requireClassRegistration(true)` (the default) enabled:

```scala
import org.apache.fory.Fory
import org.apache.fory.reflect.TypeRef
import org.apache.fory.scala.ForyScala

case class Person(name: String, id: Long, github: String)
case class Point(x: Int, y: Int, z: Int)

object ScalaExample {
  val fory: Fory = ForyScala.builder()
    .withXlang(true)
    .build()
  private val PersonListType: TypeRef[List[Person]] = new TypeRef[List[Person]]() {}

  def main(args: Array[String]): Unit = {
    val p = Person("Shawn Yang", 1, "https://github.com/chaokunyang")
    val decodedPerson = fory.deserialize(fory.serialize(p), classOf[Person])
    val decodedPoint = fory.deserialize(fory.serialize(Point(1, 2, 3)), classOf[Point])
    val decodedList = fory.deserialize(fory.serialize(List(p)), PersonListType)
    println(decodedPerson)
    println(decodedPoint)
    println(decodedList)
  }
}
```

In Scala 3, `import org.apache.fory.scala.deserialize` also provides `fory.deserialize[Person](bytes)`
for non-generic classes (it uses `ClassTag`, so generic roots such as `List[Person]` still use `TypeRef`).

## Default Value Support

Apache Fory™ Scala provides support for Scala class default values during deserialization. This feature enables forward/backward compatibility when case classes or regular Scala classes have default parameters.

### How It Works

When a Scala class has default parameters, the Scala compiler generates methods in the companion object (for case classes) or in the class itself that return default values. Fory detects these methods and uses them when deserializing objects where certain fields are missing from the serialized data.

### Native-Mode Example

```scala
import org.apache.fory.Fory
import org.apache.fory.scala.ForyScala

// Original case class
case class User(name: String, age: Int)

// Evolved case class with new fields and default values
case class UserV2(name: String, age: Int, email: String = "unknown", active: Boolean = true)

object DefaultValueExample {
  val fory: Fory = ForyScala.builder().withXlang(false)
    .build()

  def main(args: Array[String]): Unit = {
    // Serialize with old schema
    val oldUser = User("John", 30)
    val serialized = fory.serialize(oldUser)

    // Deserialize with new schema - missing fields get default values
    val newUser = fory.deserialize(serialized, classOf[UserV2])
    println(newUser) // UserV2(John, 30, unknown, true)
  }
}
```

### Supported Default Value Types

- **Primitive types**: `Int`, `Long`, `Double`, `Float`, `Boolean`, `Byte`, `Short`, `Char`
- **String**: `String`
- **Collections**: `List`, `Set`, `Map`, `Seq`, etc.
- **Option types**: `Option[T]`
- **Custom objects**: Any serializable object

## Thread-Safe Usage

For multi-threaded applications, use `ThreadSafeFory`:

```scala
import org.apache.fory.ThreadSafeFory
import org.apache.fory.scala.ForyScala

object ForyHolder {
  val fory: ThreadSafeFory = ForyScala.builder()
    .withXlang(true)
    .buildThreadSafeFory()
}

// Use in multiple threads
val bytes = ForyHolder.fory.serialize(person)
val result = ForyHolder.fory.deserialize(bytes, classOf[Person])
```

## Configuration

Fory Scala is built on Fory Java, so all Java configuration options are available. The default
builder uses xlang mode with compatible schema evolution:

```scala
val fory = ForyScala.builder()
  .withXlang(true)
  .build()
```

Native-mode payloads can opt into JVM schema evolution explicitly:

```scala
import org.apache.fory.Fory
import org.apache.fory.scala.ForyScala

val fory = ForyScala.builder().withXlang(false)
  // Enable reference tracking for circular references
  .withRefTracking(true)
  // Compatible schema evolution is enabled by default
  // Enable async compilation for better startup performance
  .withAsyncCompilation(true)
  // Compression options
  .withIntCompressed(true)
  .withLongCompressed(true)
  .build()
```

## Documentation

| Resource          | Link                                                                              |
| ----------------- | --------------------------------------------------------------------------------- |
| **Website**       | https://fory.apache.org/docs/object-serialization/scala                           |
| **Source Docs**   | [docs/object-serialization/scala](../../docs/object-serialization/scala/index.md) |
| **Java Guide**    | [docs/object-serialization/java](../../docs/object-serialization/java/index.md)   |
| **API Reference** | [Fory Java API](../../java/README.md)                                             |

## Installation

Add the dependency with sbt:

```sbt
libraryDependencies += "org.apache.fory" %% "fory-scala" % "1.7.8"
```

## Additional Notes

- **Fory Reuse**: Always reuse Fory instances; creation is expensive
- **When Registration Is Required**: Plain case classes work without registration on declared-type
  reads (`classOf[T]`, `TypeRef`, or Scala 3 `deserialize[T]`). Register types before the first
  `serialize`, `deserialize`, or `copy` call when using polymorphism (`Any`/`AnyRef`/traits/abstract
  types), untyped `fory.deserialize(bytes)`, custom serializers, native-mode non-plain-data classes,
  GraalVM Native Image AOT, Scala 3 macro-derived `ForySerializer[T]` (`@ForyUnion` ADTs or explicit
  macro-derived codecs), or Scala `object` singletons and `scala.Enumeration$Val` in native mode.

## Contributing

See [CONTRIBUTING.md](../../CONTRIBUTING.md) for development guidelines.

## License

Licensed under the [Apache License 2.0](../../LICENSE).
