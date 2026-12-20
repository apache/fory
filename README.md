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

<div align="center">
  <img width="65%" alt="Apache Fory logo" src="docs/images/fory-logo.png"><br>
</div>

[![Build Status](https://img.shields.io/github/actions/workflow/status/apache/fory/ci.yml?branch=main&style=for-the-badge&label=GITHUB%20ACTIONS&logo=github)](https://github.com/apache/fory/actions/workflows/ci.yml)
[![Slack Channel](https://img.shields.io/badge/slack-join-3f0e40?logo=slack&style=for-the-badge)](https://join.slack.com/t/fory-project/shared_invite/zt-36g0qouzm-kcQSvV_dtfbtBKHRwT5gsw)
[![X](https://img.shields.io/badge/@ApacheFory-follow-blue?logo=x&style=for-the-badge)](https://x.com/ApacheFory)
[![Maven Version](https://img.shields.io/maven-central/v/org.apache.fory/fory-core?style=for-the-badge)](https://search.maven.org/#search|gav|1|g:"org.apache.fory"%20AND%20a:"fory-core")
[![Crates.io](https://img.shields.io/badge/crates.io-v1.7.8-blue?logo=rust&style=for-the-badge)](https://crates.io/crates/fory)
[![PyPI](https://img.shields.io/pypi/v/pyfory.svg?logo=PyPI&style=for-the-badge)](https://pypi.org/project/pyfory/)
[![npm](https://img.shields.io/npm/v/%40apache-fory%2Fcore?logo=npm&style=for-the-badge)](https://www.npmjs.com/package/@apache-fory/core)
[![NuGet](https://img.shields.io/nuget/v/Apache.Fory?logo=nuget&style=for-the-badge)](https://www.nuget.org/packages/Apache.Fory)
[![pub.dev](https://img.shields.io/pub/v/fory?logo=dart&style=for-the-badge)](https://pub.dev/packages/fory)

**Apache Fory™** is a blazingly fast multi-language serialization framework for
idiomatic domain objects, schema IDL, and cross-language data exchange.

<https://fory.apache.org>

## Why Fory

Fory is built for fast, compact serialization across languages and implementations. It
works with idiomatic objects in each language, supports shared schemas when you
need a contract, and preserves object features such as shared and circular
references.

- **Efficient Cross-Language Encoding**: Exchange payloads across supported
  languages with compact binary encoding, metadata packing, schema evolution,
  shared/circular references, and polymorphic runtime types.
- **Domain Objects First**: Serialize Java classes, Python dataclasses, Go
  structs, Rust/C++ structs, and generated or annotated model types directly.
  Preserve shared and circular references when object identity matters.
- **Reference-Aware Schema IDL**: Support shared and circular references
  directly in the schema, alongside numbers, strings, lists, maps, arrays,
  enums, structs, and unions. Define schemas once, then generate native domain
  objects for each language without forcing wrapper types into user code.
- **Optimized Implementations**: Java JIT serializers and generated/static serializers
  in other language implementations keep hot paths fast and payloads compact.
- **Language And Platform Support**: Java, Python, C++, Go, Rust,
  JavaScript/TypeScript, C#, Swift, Dart, Scala, and Kotlin, including GraalVM
  native image, Android, Dart VM/Flutter/web, and Node.js/browser JavaScript.

For same-language workloads, Fory provides native serialization modes that
support broader language-specific object models:

- **Java Native Serialization**: A high-performance replacement for JDK
  serialization, Hessian, Kryo, and FST in Java-only systems. It supports JDK
  custom serialization semantics.
- **Python Native Serialization**: A faster and more compact replacement for
  `pickle` and `cloudpickle` in Python-only systems. It supports classes,
  modules, functions, and custom object state, with fine-grained
  deserialization controls through `DeserializationPolicy`.

Fory also provides specialized formats for other data-processing requirements:

- **Row Format**: Read fields, arrays, and nested values without rebuilding
  complete objects, with zero-copy access and partial reads.
- **[Fory JSON](java/fory-json/README.md)**: A Java JSON serialization framework built for maximum
  throughput through runtime-generated codecs and optimized readers and
  writers. Supports Java 8 and later on standard JDKs, GraalVM native images,
  and Android, including Java 17 records.

## Performance

Benchmarks show Fory delivering higher throughput and smaller serialized
payloads than common serialization frameworks on representative workloads. Java
has the broadest comparison set; the other charts show language-specific results
across supported languages.

**Java** [Benchmarks](docs/benchmarks/index.md)

In Java serialization benchmarks, Fory reaches up to **170x** the throughput of
JDK serialization on selected workloads.

<p align="center">
<img src="docs/benchmarks/object-serialization/native/java/java_repo_serialization_throughput.png" width="95%" alt="Java serialization throughput">
</p>

<p align="center">
<img src="docs/benchmarks/object-serialization/native/java/java_repo_deserialization_throughput.png" width="95%" alt="Java deserialization throughput">
</p>

<p align="center">
<img src="docs/benchmarks/object-serialization/xlang/java/throughput.png" width="95%" alt="Java xlang throughput">
</p>

**Python** [Benchmarks](benchmarks/python)

<p align="center">
<img src="docs/benchmarks/object-serialization/xlang/python/throughput.png" width="95%" alt="Python serialization throughput">
</p>

**Rust** [Benchmarks](benchmarks/rust)

<p align="center">
<img src="docs/benchmarks/object-serialization/xlang/rust/throughput.png" width="95%" alt="Rust serialization throughput">
</p>

<details>
<summary><strong>Benchmarks for <a href="benchmarks/cpp">C++</a>, <a href="benchmarks/go">Go</a>, <a href="docs/benchmarks/object-serialization/xlang/javascript">JavaScript/TypeScript</a>, <a href="docs/benchmarks/object-serialization/xlang/csharp">C#</a>, <a href="docs/benchmarks/object-serialization/xlang/swift">Swift</a>, and <a href="docs/benchmarks/object-serialization/xlang/dart">Dart</a></strong></summary>

**C++** [Benchmarks](benchmarks/cpp)

<p align="center">
<img src="docs/benchmarks/object-serialization/xlang/cpp/throughput.png" width="95%" alt="C++ serialization throughput">
</p>

**Go** [Benchmarks](benchmarks/go)

<p align="center">
<img src="docs/benchmarks/object-serialization/xlang/go/throughput.png" width="95%" alt="Go serialization throughput">
</p>

**JavaScript/TypeScript** [Benchmarks](docs/benchmarks/object-serialization/xlang/javascript)

<p align="center">
<img src="docs/benchmarks/object-serialization/xlang/javascript/throughput.png" width="95%" alt="JavaScript serialization throughput">
</p>

**C#** [Benchmarks](docs/benchmarks/object-serialization/xlang/csharp)

<p align="center">
<img src="docs/benchmarks/object-serialization/xlang/csharp/throughput.png" width="95%" alt="C# serialization throughput">
</p>

**Swift** [Benchmarks](docs/benchmarks/object-serialization/xlang/swift)

<p align="center">
<img src="docs/benchmarks/object-serialization/xlang/swift/throughput.png" width="95%" alt="Swift serialization throughput">
</p>

**Dart** [Benchmarks](docs/benchmarks/object-serialization/xlang/dart)

<p align="center">
<img src="docs/benchmarks/object-serialization/xlang/dart/throughput.png" width="95%" alt="Dart serialization throughput">
</p>

</details>

## Installation

Pick your language and run the package-manager command, or paste the
dependency block into your build file.

**Java**

Maven:

```xml
<dependency>
  <groupId>org.apache.fory</groupId>
  <artifactId>fory-core</artifactId>
  <version>1.7.8</version>
</dependency>
```

Gradle:

```gradle
implementation "org.apache.fory:fory-core:1.7.8"
```

On JDK25+, opening `java.lang.invoke` to Fory core is also recommended. It avoids the
current-JDK Unsafe fallback and is required when Unsafe access is disabled or unavailable, including
with `--sun-misc-unsafe-memory-access=deny`. Use `ALL-UNNAMED` when Fory is on the classpath:

```bash
--add-opens=java.base/java.lang.invoke=ALL-UNNAMED
```

Use the Fory core module name when Fory is on the module path:

```bash
--add-opens=java.base/java.lang.invoke=org.apache.fory.core
```

**Scala**

sbt:

```scala
libraryDependencies += "org.apache.fory" %% "fory-scala" % "1.7.8"
```

**Kotlin**

Gradle:

```kotlin
implementation("org.apache.fory:fory-kotlin:1.7.8")
```

Maven:

```xml
<dependency>
  <groupId>org.apache.fory</groupId>
  <artifactId>fory-kotlin</artifactId>
  <version>1.7.8</version>
</dependency>
```

**Python**

```bash
pip install pyfory
```

For row-format support:

```bash
pip install "pyfory[format]"
```

**Rust**

`Cargo.toml`:

```toml
[dependencies]
fory = "1.7.8"
```

**C++**

CMake:

```cmake
include(FetchContent)
FetchContent_Declare(
  fory
  GIT_REPOSITORY https://github.com/apache/fory.git
  GIT_TAG v1.7.8
  SOURCE_SUBDIR cpp
)
FetchContent_MakeAvailable(fory)
target_link_libraries(my_app PRIVATE fory::serialization)
```

Bazel:

```bazel
# MODULE.bazel
bazel_dep(name = "fory", version = "1.7.8")
git_override(module_name = "fory", remote = "https://github.com/apache/fory.git", commit = "v1.7.8")

# BUILD
deps = ["@fory//cpp/fory/serialization:fory_serialization"]
```

When building C++ with MSVC, enable the conforming preprocessor option
`/Zc:preprocessor`; see the C++ installation guide for setup details.

See the [C++ installation guide](https://fory.apache.org/docs/object-serialization/cpp/#installation)
for complete CMake, Bazel, and source-build details.

**Go**

```bash
go get github.com/apache/fory/go/fory/v2
```

**JavaScript/TypeScript**

```bash
npm install @apache-fory/core
```

For the Node.js string fast path:

```bash
npm install @apache-fory/core @apache-fory/hps
```

**C#**

```bash
dotnet add package Apache.Fory --version 1.7.8
```

**Dart**

```bash
dart pub add fory:^1.7.8
dart pub add dev:build_runner
```

**Swift**

Add Fory to `Package.swift`:

```swift
dependencies: [
  .package(url: "https://github.com/apache/fory.git", exact: "1.7.8")
],
targets: [
  .target(
    name: "YourTarget",
    dependencies: [.product(name: "Fory", package: "fory")]
  )
]
```

See the [Swift guide](https://fory.apache.org/docs/object-serialization/swift/) for generated
serializer setup.

**Development From Source**

See [docs/development/index.md](docs/development/index.md).

Snapshots for Java, Scala, and Kotlin are available from
`https://repository.apache.org/snapshots/` with the matching `-SNAPSHOT` version.

## Choose a Serialization Format

| Format                 | Use it when                                                   | Start here                                                            |
| ---------------------- | ------------------------------------------------------------- | --------------------------------------------------------------------- |
| Xlang binary (default) | Data crosses language boundaries                              | [Cross-language interoperability](docs/object-serialization/xlang.md) |
| Native binary          | Producer and consumer are in the same runtime family          | [Native guide](docs/object-serialization/native.md)                   |
| Row format             | You need random field access or analytics-style partial reads | [Row Format](docs/row-format/index.md)                                |
| Fory JSON              | Java applications need high-performance standard JSON         | [Fory JSON](java/fory-json/README.md)                                 |

For Java, Scala, Kotlin, Python, C++, Go, and Rust, use native mode for
same-language traffic. It avoids xlang's cross-language type mapping and
metadata constraints, stays closer to each language's native type system, and
supports broader language-specific object graphs. Use it when both producer and
consumer are in the same language family and you want the native object model
rather than a portable cross-language schema.

For Java/JVM-only systems, native mode is the replacement path for JDK
serialization, Kryo, FST, Hessian, and Java-only Protocol Buffers payloads. For
Python-only systems, native mode is the replacement path for pickle and
cloudpickle.

Compatible mode is Fory's schema-evolution mode. It writes the metadata readers
and writers need to tolerate schema differences. It is the default for xlang
mode and native mode in implementations that expose the option.

Use compatible mode when services deploy independently or when fields may be
added or deleted over time. Set compatible mode to `false` only when every reader
and writer always uses the same schema and you want faster serialization and
smaller size. For xlang payloads, set compatible mode to `false` only after
verifying that every language uses the same schema, or when native types are
generated from Fory schema IDL.

For statically typed cross-language reads where the reader passes the expected
target type, peers do not need to register types and only need matching field
schemas (or compatible mode). Explicit type registration is needed only for
polymorphic fields, untyped/dynamic reads, or custom serializers. When
registration is used, name-based registration is easier to read and coordinate,
while numeric IDs are smaller and faster.

## Cross-Language Serialization

Xlang mode is Fory's default wire format. Bytes produced by one language
implementation can be read by another directly when the reader passes the
declared target type and peers use matching compatible mode and field schemas.
Register types explicitly (by numeric ID or name, before the first root
operation) only when using polymorphic fields, untyped/dynamic deserialization,
custom serializers, or AOT targets such as GraalVM Native Image. When the
reader supplies a declared target type, unregistered, ID-registered, and
name-registered peers interoperate cleanly.

**Java**

```java
import org.apache.fory.Fory;

public class Example {
  public static class Person {
    public String name;
    public int age;
  }

  public static void main(String[] args) {
    Fory fory = Fory.builder().build();

    Person person = new Person();
    person.name = "Alice";
    person.age = 30;

    byte[] bytes = fory.serialize(person);
    Person decoded = fory.deserialize(bytes, Person.class);
    System.out.println(decoded.name);
  }
}
```

**Python**

```python
from dataclasses import dataclass

import pyfory

@dataclass
class Person:
    name: str
    age: pyfory.Int32

fory = pyfory.Fory()

data = fory.serialize(Person("Alice", 30))
person = fory.deserialize(data, Person)
print(person.name)
```

**Go**

```go
package main

import (
    "fmt"

    "github.com/apache/fory/go/fory/v2"
)

type Person struct {
    Name string
    Age  int32
}

func main() {
    f := fory.New()

    data, err := f.Serialize(&Person{Name: "Alice", Age: 30})
    if err != nil {
        panic(err)
    }
    var person Person
    if err := f.Deserialize(data, &person); err != nil {
        panic(err)
    }
    fmt.Println(person.Name)
}
```

**Rust**

```rust
use fory::{Error, Fory, ForyStruct};

#[derive(ForyStruct, Debug, PartialEq)]
struct Person {
    name: String,
    age: i32,
}

fn main() -> Result<(), Error> {
    let fory = Fory::builder().build();

    let bytes = fory.serialize(&Person {
        name: "Alice".to_string(),
        age: 30,
    })?;
    let person: Person = fory.deserialize(&bytes)?;
    println!("{}", person.name);
    Ok(())
}
```

**C++**

```cpp
#include "fory/serialization/fory.h"
#include <cstdint>
#include <iostream>
#include <string>

using namespace fory::serialization;

struct Person {
  std::string name;
  int32_t age;
};
FORY_STRUCT(Person, name, age);

int main() {
  auto fory = Fory::builder().build();

  auto bytes = fory.serialize(Person{"Alice", 30}).value();
  Person person = fory.deserialize<Person>(bytes).value();
  std::cout << person.name << std::endl;
}
```

**JavaScript/TypeScript**

```ts
import Fory, { Type } from "@apache-fory/core";

const personType = Type.struct({
  name: Type.string(),
  age: Type.int32(),
});

const fory = new Fory();

const bytes = fory.serialize({ name: "Alice", age: 30 }, personType);
const person = fory.deserialize(bytes, personType);
console.log(person.name);
```

**C#**

```csharp
using Apache.Fory;

[ForyStruct]
public sealed class Person
{
    public string Name { get; set; } = string.Empty;
    public int Age { get; set; }
}

Fory fory = Fory.Builder().Build();

byte[] bytes = fory.Serialize(new Person { Name = "Alice", Age = 30 });
Person person = fory.Deserialize<Person>(bytes);
Console.WriteLine(person.Name);
```

C# always writes the xlang frame header, so there is no separate xlang builder
flag.

**Dart**

```dart
import 'package:fory/fory.dart';

part 'person.fory.dart';

@ForyStruct()
class Person {
  Person();

  String name = '';

  @ForyField(type: Int32Type())
  int age = 0;
}

void main() {
  final fory = Fory();
  PersonForyModule.register(fory, Person);

  final bytes = fory.serialize(Person()
    ..name = 'Alice'
    ..age = 30);
  final person = fory.deserialize<Person>(bytes);
  print(person.name);
}
```

Because Dart AOT has no reflection, `PersonForyModule.register(fory, Person)`
binds the generated codec for `Person` (and nested same-library types) without
assigning a wire ID or name. Dart uses the xlang wire format directly. Generate
the companion file before running:

```bash
dart run build_runner build
```

**Swift**

```swift
import Fory

@ForyStruct
struct Person {
    var name: String = ""
    var age: Int32 = 0
}

let fory = Fory()

let bytes = try fory.serialize(Person(name: "Alice", age: 30))
let person: Person = try fory.deserialize(bytes)
print(person.name)
```

**Scala**

```scala
import org.apache.fory.scala.ForyScala

case class Person(name: String, age: Int)

val fory = ForyScala.builder().build()

val bytes = fory.serialize(Person("Alice", 30))
val person = fory.deserialize(bytes, classOf[Person])
println(person.name)
```

**Kotlin**

```kotlin
import org.apache.fory.kotlin.ForyKotlin
import org.apache.fory.kotlin.deserialize

data class Person(val name: String, val age: Int)

fun main() {
    val fory = ForyKotlin.builder().build()

    val bytes = fory.serialize(Person("Alice", 30))
    val person = fory.deserialize<Person>(bytes)
    println(person.name)
}
```

For shared/circular references, polymorphism, type registration for dynamic or
untyped reads, and type-mapping rules, see the
[cross-language guide](docs/object-serialization/xlang.md) and
[type mapping specification](docs/specification/xlang_type_mapping.md).

## Native Serialization

Use native mode when the writer and reader are in the same language. It is
optimized for each language's native type system and can cover language-specific
types, object graphs, and framework-replacement cases that xlang mode keeps out
of the portable wire format. The languages below expose an explicit
`xlang=false` or native-mode setting; implementations without that switch stay on their
documented default path.

Choose Java native mode for Java/JVM-only replacements of JDK serialization,
Kryo, FST, Hessian, or Java-only Protocol Buffers payloads. Choose Python native
mode when replacing pickle or cloudpickle for Python-only payloads.

Keep strict registration enabled (`requireClassRegistration(true)` in Java,
`strict=True` in Python) for untrusted input. Ordinary data classes still
deserialize with a declared target type without explicit registration; register
types explicitly when using polymorphic fields, untyped reads, custom
serializers, or non-data native classes such as JDK hooks or Python callables.
See the language guides for language-specific security and compatibility
settings.

**Java**

```java
Fory fory = Fory.builder()
    .withXlang(false)
    .requireClassRegistration(true)
    .build();
// Serialize and deserialize with a target type as in the xlang example above.
```

**Python**

```python
fory = pyfory.Fory(xlang=False, ref=True)
# Serialize and deserialize with a target type as in the xlang example above.
```

**Go**

```go
f := fory.New(fory.WithXlang(false))
// Serialize and deserialize with a target type as in the xlang example above.
```

**Rust**

```rust
let fory = Fory::builder().xlang(false).build();
// Serialize and deserialize with a target type as in the xlang example above.
```

**C++**

```cpp
auto fory = Fory::builder().xlang(false).build();
// Serialize and deserialize with a target type as in the xlang example above.
```

**Scala**

```scala
import org.apache.fory.scala.ForyScala

val fory = ForyScala.builder()
  .withXlang(false)
  .requireClassRegistration(true)
  .build()
// Serialize and deserialize with a target type as in the xlang example above.
```

**Kotlin**

```kotlin
import org.apache.fory.kotlin.ForyKotlin

val fory = ForyKotlin.builder()
    .withXlang(false)
    .requireClassRegistration(true)
    .build()
// Serialize and deserialize with a target type as in the xlang example above.
```

## Schema IDL

Fory IDL is Fory's schema-first path for shared data models. Use it when
multiple languages need one explicit contract, stable field identities, and
generated native domain objects instead of manually coordinating equivalent
types in every implementation.

The schema supports primitive values, nullable fields, lists, maps, dense
arrays, enums, messages, unions, imports, and first-class shared or circular
references. The compiler generates idiomatic models and Fory integration for
Java, Python, C++, Go, Rust, JavaScript/TypeScript, C#, Swift, Dart, Scala, and
Kotlin. It can also generate Fory-backed gRPC service companions for supported
languages.

Install the compiler from PyPI:

```bash
pip install fory-compiler
```

Define the shared model in `tree.fdl`:

```protobuf
package tree;

message TreeNode {
    string id = 1;
    string name = 2;

    list<ref TreeNode> children = 3;
    ref(weak=true) TreeNode parent = 4; // back-pointer
}
```

Generate native models for the languages used by your application:

```bash
foryc tree.fdl --lang java,python,rust --output ./generated
```

Generated types use each language's normal classes, structs, dataclasses,
annotations, macros, or registration helpers, so application code works with
native domain objects while all peers share the same Fory schema. See the
[Fory IDL and compiler guide](https://fory.apache.org/docs/compiler) for the
complete type system, language-specific output options, schema evolution, and
gRPC generation.

## Row Format

Row format is for random access and partial reads. These examples encode an
object with an integer array field, then read one array element from the binary
row without rebuilding the object.

**Python**

```python
from dataclasses import dataclass
from typing import List

import pyfory

@dataclass
class User:
    id: pyfory.Int32
    name: str
    scores: List[pyfory.Int32]

encoder = pyfory.encoder(User)
binary = encoder.to_row(User(1, "Alice", [98, 100, 95])).to_bytes()

row = pyfory.RowData(encoder.schema, binary)
print(row.name)
print(row.scores[1])
```

**Java**

```java
public class User {
  public int id;
  public String name;
  public int[] scores;
}

RowEncoder<User> encoder = Encoders.bean(User.class);

User user = new User();
user.id = 1;
user.name = "Alice";
user.scores = new int[] {98, 100, 95};

BinaryRow row = encoder.toRow(user);

Schema schema = encoder.schema();
Schema.StringField nameField = schema.stringField("name");
Schema.ArrayField scoresField = schema.arrayField("scores");

String name = nameField.get(row);
ArrayData scores = scoresField.get(row);
int secondScore = scores.getInt32(1);
```

**Go**

```go
import "github.com/apache/fory/go/fory/v2/row"

type User struct {
    Id     int32
    Name   string
    Scores []int32
}

encoder, _ := row.NewEncoder[User]()
binary, _ := encoder.ToRow(&User{Id: 1, Name: "Alice", Scores: []int32{98, 100, 95}})

schema := encoder.Schema()
r := row.NewRow(schema, binary)
name := r.String(schema.FieldIndex("name"))
secondScore := r.Array(schema.FieldIndex("scores")).Int32(1)
```

For Java imports, nested structs, arrays/maps, Arrow integration, and partial
deserialization, see the [Java row-format guide](docs/row-format/java.md),
[Python row-format guide](docs/row-format/python.md),
[C++ row-format guide](docs/row-format/cpp.md),
[Rust row-format guide](docs/row-format/rust.md),
[Go row-format guide](docs/row-format/go.md),
[Swift row-format guide](docs/row-format/swift.md), and
[row-format specification](docs/specification/row_format_spec.md).

## Fory JSON

Fory JSON is a thread-safe JSON serialization framework for Java, extensively
optimized for maximum performance across JSON encoding, decoding, and Java
object mapping. It supports Java 8 and later on standard JDKs, GraalVM native
images, and Android, with Java records supported on Java 17 and later.

**Performance**

The benchmark compares fory-json with Jackson and Gson using String and UTF-8 byte APIs. The String
group excludes UTF-8 conversion. Gson's byte results include its required String/UTF-8 conversion.
Higher throughput is better. See the [full benchmark report](docs/benchmarks/json/java/) for more
details.

<p align="center">
<img src="docs/benchmarks/json/java/string_throughput.png" width="49%" alt="Java JSON String throughput">
<img src="docs/benchmarks/json/java/utf8_bytes_throughput.png" width="49%" alt="Java JSON UTF-8 bytes throughput">
</p>

| Representation | Operation   | fory-json ops/sec | Jackson ops/sec | Gson ops/sec |
| -------------- | ----------- | ----------------: | --------------: | -----------: |
| String         | Serialize   |         7,387,465 |       2,049,368 |    1,084,042 |
| String         | Deserialize |         2,897,955 |       1,074,885 |      902,772 |
| UTF-8 bytes    | Serialize   |        10,375,498 |       1,868,614 |    1,037,211 |
| UTF-8 bytes    | Deserialize |         3,077,158 |       1,268,397 |      933,079 |

Add Fory JSON to your project:

**Maven**

```xml
<dependency>
  <groupId>org.apache.fory</groupId>
  <artifactId>fory-json</artifactId>
  <version>1.7.8</version>
</dependency>
```

**Gradle**

```gradle
implementation "org.apache.fory:fory-json:1.7.8"
```

Keep all Fory modules in the same application on the same version.

**Quick Start**

Build one `ForyJson` instance and reuse it across threads:

```java
import org.apache.fory.json.ForyJson;

public final class JsonExample {
  private static final ForyJson JSON = ForyJson.builder().build();

  public static final class User {
    public long id;
    public String name;

    public User() {}

    public User(long id, String name) {
      this.id = id;
      this.name = name;
    }
  }

  public static void main(String[] args) {
    User input = new User(7, "Alice");

    String text = JSON.toJson(input);
    User fromText = JSON.fromJson(text, User.class);

    byte[] bytes = JSON.toJsonBytes(input);
    User fromBytes = JSON.fromJson(bytes, User.class);

    System.out.println(fromText.name + " / " + fromBytes.name);
  }
}
```

Start with the [Fory JSON module README](java/fory-json/README.md), then use the
[Fory JSON documentation](docs/json/index.md) for the complete mapping, annotation, codec,
security, and platform guides.

## Documentation

**User Guides**

| Guide                 | Source                                                                                 | Website                                                                |
| --------------------- | -------------------------------------------------------------------------------------- | ---------------------------------------------------------------------- |
| Java                  | [docs/object-serialization/java](docs/object-serialization/java)                       | [View](https://fory.apache.org/docs/object-serialization/java/)        |
| Python                | [docs/object-serialization/python](docs/object-serialization/python)                   | [View](https://fory.apache.org/docs/object-serialization/python/)      |
| Rust                  | [docs/object-serialization/rust](docs/object-serialization/rust)                       | [View](https://fory.apache.org/docs/object-serialization/rust/)        |
| C++                   | [docs/object-serialization/cpp](docs/object-serialization/cpp)                         | [View](https://fory.apache.org/docs/object-serialization/cpp/)         |
| Go                    | [docs/object-serialization/go](docs/object-serialization/go)                           | [View](https://fory.apache.org/docs/object-serialization/go/)          |
| JavaScript/TypeScript | [docs/object-serialization/javascript](docs/object-serialization/javascript)           | [View](https://fory.apache.org/docs/object-serialization/javascript/)  |
| C#                    | [docs/object-serialization/csharp](docs/object-serialization/csharp)                   | [View](https://fory.apache.org/docs/object-serialization/csharp/)      |
| Swift                 | [docs/object-serialization/swift](docs/object-serialization/swift)                     | [View](https://fory.apache.org/docs/object-serialization/swift/)       |
| Dart                  | [docs/object-serialization/dart](docs/object-serialization/dart)                       | [View](https://fory.apache.org/docs/object-serialization/dart/)        |
| Scala                 | [docs/object-serialization/scala](docs/object-serialization/scala)                     | [View](https://fory.apache.org/docs/object-serialization/scala/)       |
| Kotlin                | [docs/object-serialization/kotlin](docs/object-serialization/kotlin)                   | [View](https://fory.apache.org/docs/object-serialization/kotlin/)      |
| Cross-language xlang  | [docs/object-serialization/xlang.md](docs/object-serialization/xlang.md)               | [View](https://fory.apache.org/docs/object-serialization/xlang)        |
| Schema IDL/compiler   | [docs/compiler](docs/compiler)                                                         | [View](https://fory.apache.org/docs/compiler/)                         |
| GraalVM native image  | [docs/object-serialization/java/graalvm.md](docs/object-serialization/java/graalvm.md) | [View](https://fory.apache.org/docs/object-serialization/java/graalvm) |
| Android               | [docs/object-serialization/java/android.md](docs/object-serialization/java/android.md) | [View](https://fory.apache.org/docs/object-serialization/java/android) |
| Development           | [docs/development/index.md](docs/development/index.md)                                 | [View](docs/development/index.md)                                      |

**Specifications**

| Specification          | Source                                                                        | Website                                                                     |
| ---------------------- | ----------------------------------------------------------------------------- | --------------------------------------------------------------------------- |
| Xlang serialization    | [xlang_serialization_spec.md](docs/specification/xlang_serialization_spec.md) | [View](https://fory.apache.org/docs/specification/xlang_serialization_spec) |
| Java serialization     | [java_serialization_spec.md](docs/specification/java_serialization_spec.md)   | [View](https://fory.apache.org/docs/specification/java_serialization_spec)  |
| Row format             | [row_format_spec.md](docs/specification/row_format_spec.md)                   | [View](https://fory.apache.org/docs/specification/row_format_spec)          |
| Cross-language mapping | [xlang_type_mapping.md](docs/specification/xlang_type_mapping.md)             | [View](https://fory.apache.org/docs/specification/xlang_type_mapping)       |

## Community

- [Slack workspace](https://join.slack.com/t/fory-project/shared_invite/zt-36g0qouzm-kcQSvV_dtfbtBKHRwT5gsw)
- [@ApacheFory on X](https://x.com/ApacheFory)
- [GitHub issues](https://github.com/apache/fory/issues)
- Apache Fory mailing lists for development discussion

## Contributing

Read [CONTRIBUTING.md](CONTRIBUTING.md) and
[docs/development/index.md](docs/development/index.md) before sending pull requests. Bug
reports, docs fixes, tests, benchmarks, and implementation improvements are welcome.

## License

Apache Fory™ is licensed under the [Apache License 2.0](LICENSE).
