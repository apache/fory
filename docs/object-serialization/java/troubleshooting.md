---
title: Troubleshooting
sidebar_position: 90
id: troubleshooting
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

This page covers common issues and their solutions.

## Class Inconsistency and Class Version Check

If you explicitly disabled compatible mode and get a strange serialization error, it may be caused by class inconsistency between the serialization peer and deserialization peer.

In such cases, you can invoke `ForyBuilder#withClassVersionCheck` with `withCompatible(false)` to validate it. If deserialization throws `org.apache.fory.exception.ClassNotCompatibleException`, the classes are inconsistent. Remove the `withCompatible(false)` override unless every reader and writer always uses the same class schema.

```java
// Enable class version check to diagnose issues
Fory fory = Fory.builder()
  .withCompatible(false)
  .withClassVersionCheck(true)
  .build();

// If ClassNotCompatibleException is thrown, remove withCompatible(false).
```

**Note**: compatible mode is the default for both xlang and native mode. Use `withCompatible(false)` only if every reader and writer always uses the same class schema and you want faster serialization and smaller size.

## Using Wrong API for Deserialization

Use `serialize` with the matching `deserialize` overload:

| Serialization API | Deserialization API                                                                                                                                                                                            |
| ----------------- | -------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------- |
| `Fory#serialize`  | `Fory#deserialize(bytes, Class<T>)` / `Fory#deserialize(bytes, TypeRef<T>)` (declared-type, no registration required for plain data classes) or `Fory#deserialize(bytes)` (untyped, requires registered types) |

**Wrong usage example:**

```java
// Wrong when withCompatible(false) is set or schemas are incompatible
byte[] bytes = fory.serialize(struct1);
IncompatibleStruct result = fory.deserialize(bytes, IncompatibleStruct.class);
```

**Correct usage:**

```java
// Reuse TypeRef as a static final constant for generic root types
static final TypeRef<List<MyClass>> MY_CLASS_LIST_TYPE = new TypeRef<List<MyClass>>() {};

// Recommended: declared-type deserialization (works without registration for plain data classes)
byte[] bytes = fory.serialize(object);
MyClass typedResult = fory.deserialize(bytes, MyClass.class);

// Generic root types
List<MyClass> listResult = fory.deserialize(listBytes, MY_CLASS_LIST_TYPE);

// Untyped deserialization (requires registered types when requireClassRegistration(true) is enabled)
Object untypedResult = fory.deserialize(registeredBytes);
```

## Deserialize POJO into Another Type

If you want to serialize one POJO and deserialize it into a different POJO type, use compatible mode:

```java
public class DeserializeIntoType {
  static class Struct1 {
    int f1;
    String f2;

    public Struct1(int f1, String f2) {
      this.f1 = f1;
      this.f2 = f2;
    }
  }

  static class Struct2 {
    int f1;
    String f2;
    double f3;
  }

  static ThreadSafeFory fory = Fory.builder()
    .buildThreadSafeFory();

  public static void main(String[] args) {
    Struct1 struct1 = new Struct1(10, "abc");
    byte[] data = fory.serialize(struct1);
    Struct2 struct2 = fory.deserialize(data, Struct2.class);
  }
}
```

## Cyclic References in Set Elements and Map Keys

Fory supports cyclic references in object fields, arrays, lists, and map values. However, an
object that participates in a cycle must not be used as a `Set` element or a `Map` key. This
restriction applies to both hash-based and sorted containers, such as `HashSet`, `TreeSet`,
`HashMap`, and `TreeMap`.

While resolving a cycle, Fory may expose an object's identity before all of its fields have been
deserialized. A container can therefore call `hashCode()`, `equals()`, `compareTo()`, or a
comparator while the object is only partially initialized. If later fields affect those methods,
the container's hash buckets or ordering become invalid. The object may still appear during
iteration even though `contains()` or `get()` cannot find it.

When a set view is required, serialize the cyclic references as a list and derive a transient set
after deserialization:

```java
import java.util.ArrayList;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Set;

public final class Node {
  private final List<Node> parentList = new ArrayList<>();
  private transient Set<Node> parents;

  public Set<Node> getParents() {
    if (parents == null) {
      parents = new LinkedHashSet<>(parentList);
    }
    return parents;
  }
}
```

For a derived map, serialize an ordered list of key-value entries and build the transient map after
deserialization.

## Common Error Messages

### "Class not registered"

**Cause**: With `requireClassRegistration(true)` (the default), the operation requires an explicit
registration because:

- You used untyped deserialization (`deserialize(bytes)`, `deserialize(bytes, Object.class)`,
  `deserialize(ByteBuffer)`, or out-of-band `deserialize(bytes, buffers)`) on an unregistered class.
- A field or element is polymorphic (`Object`, an interface, an abstract class, or
  `@ForyField(dynamic = ForyField.Dynamic.TRUE)`) and holds an unregistered concrete class.
- In native mode (`withXlang(false)`), the class is not a plain data class (`Throwable`,
  `Externalizable`, custom `writeObject`/`readObject`/`writeReplace`/`readResolve`, custom
  `Collection`/`Map` subclass, or non-allowlisted JDK class).

**Solution**:

- For plain data classes with a known target type, pass the concrete target type directly:

```java
MyClass result = fory.deserialize(bytes, MyClass.class);
```

- For polymorphic fields, untyped reads, custom serializers, or native non-plain-data classes,
  register the class before the first root `serialize`, `deserialize`, or `copy` call:

```java
fory.register(MyClass.class, 100);
// or register by name
fory.register(MyClass.class, "example.MyClass");
```

### Registration Fails After First Use

**Cause**: Calling `register(...)`, `registerSerializer(...)`, or `registerSerializerAndType(...)`
after the first root `serialize`, `deserialize`, or `copy` call on a `Fory` or `ThreadSafeFory`
instance. Starting any root operation permanently freezes that instance's registry, even if the
operation fails.

**Solution**: Complete all type and serializer registrations during startup before executing any
root operation, or create a new `Fory` instance.

### "ClassNotCompatibleException"

**Cause**: Class schema differs between serialization and deserialization.

**Solution**: Keep compatible mode enabled:

```java
Fory fory = Fory.builder()
  .build();
```

### "Max depth exceeded"

**Cause**: Object graph is too deep, possibly indicating a circular reference attack.

**Solution**: Increase max depth if legitimate, or check for malicious data:

```java
Fory fory = Fory.builder()
  .withMaxDepth(100)  // Increase from default 50
  .build();
```

### "Serializer not found"

**Cause**: No serializer registered for the type.

**Solution**: Register a custom serializer:

```java
fory.registerSerializer(MyClass.class, new MyClassSerializer(fory.getTypeResolver()));
```

### JDK25+ access errors

On JDK25+, opening `java.lang.invoke` to Fory core is also recommended. Add the opening if
an error names `java.base/java.lang.invoke`, or when Unsafe access is disabled or unavailable,
including with `--sun-misc-unsafe-memory-access=deny`. Use `ALL-UNNAMED` when Fory is on the
classpath:

```bash
--add-opens=java.base/java.lang.invoke=ALL-UNNAMED
```

Use the Fory core module name when Fory is on the module path:

```bash
--add-opens=java.base/java.lang.invoke=org.apache.fory.core
```

Fory does not require application package opens for private-field access.

## Performance Issues

### Slow Initial Serialization

**Cause**: JIT compilation happening on first serialization.

**Solution**: Enable async compilation:

```java
Fory fory = Fory.builder()
  .withAsyncCompilation(true)
  .build();
```

### High Memory Usage

**Cause**: Large object graphs or reference tracking overhead.

**Solutions**:

- Disable reference tracking if not needed: `.withRefTracking(false)`
- Use custom memory allocator for pooling
- Consider row format for large datasets

### Large Serialized Size

**Cause**: Metadata overhead or uncompressed data.

**Solutions**:

- Enable compression: `.withIntCompressed(true)`, `.withLongCompressed(true)`
- Use compatible mode only when needed
- For registered/polymorphic types, prefer numeric ID registration over name registration to minimize type metadata size

## Debugging Tips

1. **Enable class version check** to diagnose schema issues
2. **Check API pairing** - ensure serialize/deserialize APIs match
3. **Verify registration order** - must be consistent across peers
4. **Enable logging** to see internal operations:

```bash
FORY_LOG_LEVEL=INFO mvn test -Dtest=org.apache.fory.TestClass#testMethod
```

## Related Topics

- [Configuration](configuration.md) - All ForyBuilder options
- [Schema Evolution](schema-evolution.md) - Compatible mode details
- [Type Registration](type-registration.md) - Registration best practices
- [Native Serialization](native.md) - Java-only serialization features
