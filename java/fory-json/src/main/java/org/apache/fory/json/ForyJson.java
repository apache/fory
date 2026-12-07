/*
 * Licensed to the Apache Software Foundation (ASF) under one
 * or more contributor license agreements.  See the NOTICE file
 * distributed with this work for additional information
 * regarding copyright ownership.  The ASF licenses this file
 * to you under the Apache License, Version 2.0 (the
 * "License"); you may not use this file except in compliance
 * with the License.  You may obtain a copy of the License at
 *
 *   http://www.apache.org/licenses/LICENSE-2.0
 *
 * Unless required by applicable law or agreed to in writing,
 * software distributed under the License is distributed on an
 * "AS IS" BASIS, WITHOUT WARRANTIES OR CONDITIONS OF ANY
 * KIND, either express or implied.  See the License for the
 * specific language governing permissions and limitations
 * under the License.
 */

package org.apache.fory.json;

import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.lang.reflect.GenericArrayType;
import java.lang.reflect.ParameterizedType;
import java.lang.reflect.Type;
import java.lang.reflect.TypeVariable;
import java.lang.reflect.WildcardType;
import java.util.Objects;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.locks.LockSupport;
import java.util.function.Consumer;
import java.util.function.Function;
import org.apache.fory.exception.ForyException;
import org.apache.fory.json.reader.JsonReader;
import org.apache.fory.json.reader.Latin1JsonReader;
import org.apache.fory.json.reader.Utf16JsonReader;
import org.apache.fory.json.reader.Utf8JsonReader;
import org.apache.fory.json.resolver.JsonSharedRegistry;
import org.apache.fory.json.resolver.JsonTypeInfo;
import org.apache.fory.json.resolver.JsonTypeResolver;
import org.apache.fory.json.writer.StringJsonWriter;
import org.apache.fory.json.writer.Utf8JsonWriter;
import org.apache.fory.meta.TypeExtMeta;
import org.apache.fory.reflect.TypeRef;
import org.apache.fory.serializer.StringSerializer;

/**
 * Thread-safe facade for serializing Java values to JSON and parsing JSON into Java values.
 *
 * <p>One instance shares its {@link JsonConfig configuration}, custom and built-in codec
 * definitions, type-check results, and generated classes. Mutable execution state is not shared:
 * each pooled {@code JsonState} owns one {@link JsonTypeResolver}, one writer for each output form,
 * and one reader for each input representation. A state is borrowed by only one root operation at a
 * time, so reader positions, writer buffers, resolver caches, and ordinary generated-codec fields
 * need no per-value synchronization.
 *
 * <p>A root operation holds its resolver-local JIT lock from root type resolution through
 * completion of the codec graph. Asynchronous generated-capability installation therefore cannot
 * replace a {@link JsonTypeInfo} slot or a generated parent child field midway through that graph.
 * Different pooled states use different locks and remain concurrent. Writer output materialization,
 * writer reset, and reader clear happen after JIT unlock; reset or clear completes before the state
 * is returned to the pool.
 *
 * <p>String input preserves its concrete representation path: compact Latin1 strings use {@link
 * Latin1JsonReader}, compact UTF16 strings use {@link Utf16JsonReader}, and char-backed strings are
 * converted once to reusable UTF16 bytes. UTF-8 byte input always uses {@link Utf8JsonReader}. This
 * path selection is observable by custom codecs and is therefore not interchangeable even when a
 * Latin1 string contains only ASCII.
 *
 * <p>The facade has no close lifecycle. It owns exactly the configured number of execution states;
 * a root operation waits when every state is in use. Root APIs on one instance are not reentrant. A
 * custom codec must continue through the concrete reader or writer passed to it instead of invoking
 * another root API on the same instance. Java {@code null} writes as JSON {@code null}; JSON {@code
 * null} returns {@code null} for reference targets and is rejected for primitive root targets.
 */
public final class ForyJson {
  private static final int HOME_SLOT_RETRIES = 2;
  private static final int CONTENDED_YIELD_SCANS = 32;
  private static final long CONTENDED_PARK_NANOS = 100L;
  private static final int INITIAL_BUFFER_SIZE = 8192;
  private static final int RETAINED_UTF16_BYTES = 64 * 1024;
  private static final byte[] EMPTY_BYTES = new byte[0];

  /** Default maximum nested JSON object/array depth accepted while reading or writing. */
  public static final int DEFAULT_MAX_DEPTH = 20;

  /** Default maximum number of short, unescaped ASCII field names cached by each JSON reader. */
  public static final int DEFAULT_MAX_CACHED_FIELD_NAMES = 8192;

  /** Default approximate graph-memory gate for one root JSON deserialization. */
  public static final long DEFAULT_MAX_GRAPH_MEMORY_BYTES = 128L * 1024 * 1024;

  private final int homeSlotMask;
  private final JsonConfig config;
  private final PooledState[] slots;

  ForyJson(JsonConfig config) {
    this(config, new JsonSharedRegistry(config));
  }

  ForyJson(JsonConfig config, JsonSharedRegistry sharedRegistry) {
    this.config = config;
    int poolSize = config.concurrencyLevel();
    homeSlotMask = Integer.highestOneBit(poolSize) - 1;
    // This fixed array is the only JsonState owner. Each state's three readers own their configured
    // field-name cache limits, so creating execution states outside this array would make the
    // number of caches unbounded.
    slots = new PooledState[poolSize];
    for (int i = 0; i < poolSize; i++) {
      slots[i] = new PooledState(new JsonState(config, sharedRegistry));
    }
  }

  /** Returns a builder initialized with the documented default configuration. */
  public static ForyJsonBuilder builder() {
    return new ForyJsonBuilder();
  }

  /**
   * Creates a single-stream decoder for the elements of one top-level UTF-8 JSON array.
   *
   * @param elementType declared element type
   * @param maxValueBytes maximum UTF-8 bytes accepted for one array element
   */
  public <T> JsonStreamDecoder<T> newArrayStreamDecoder(Class<T> elementType, int maxValueBytes) {
    return JsonStreamDecoder.forArray(this, elementType, maxValueBytes);
  }

  /**
   * Creates a single-stream decoder for the elements of one top-level UTF-8 JSON array.
   *
   * @param elementType declared generic element type
   * @param maxValueBytes maximum UTF-8 bytes accepted for one array element
   */
  public <T> JsonStreamDecoder<T> newArrayStreamDecoder(TypeRef<T> elementType, int maxValueBytes) {
    return JsonStreamDecoder.forArray(this, elementType, maxValueBytes);
  }

  /**
   * Creates a single-stream decoder for UTF-8 newline-delimited JSON records.
   *
   * @param elementType declared record type
   * @param maxValueBytes maximum UTF-8 bytes accepted for one record, excluding its line ending
   */
  public <T> JsonStreamDecoder<T> newNdjsonStreamDecoder(Class<T> elementType, int maxValueBytes) {
    return JsonStreamDecoder.forNdjson(this, elementType, maxValueBytes);
  }

  /**
   * Creates a single-stream decoder for UTF-8 newline-delimited JSON records.
   *
   * @param elementType declared generic record type
   * @param maxValueBytes maximum UTF-8 bytes accepted for one record, excluding its line ending
   */
  public <T> JsonStreamDecoder<T> newNdjsonStreamDecoder(
      TypeRef<T> elementType, int maxValueBytes) {
    return JsonStreamDecoder.forNdjson(this, elementType, maxValueBytes);
  }

  JsonConfig config() {
    return config;
  }

  /**
   * Serializes {@code value} as one complete JSON document backed by a detached String.
   *
   * <p>This root API is not reentrant on the same instance. A custom codec invoked by this
   * operation must write nested content through the {@link StringJsonWriter} passed to its {@code
   * writeString} method instead of invoking a {@code ForyJson} root API.
   */
  public String toJson(Object value) {
    return toJson(value, acquire());
  }

  private String toJson(Object value, PooledState entry) {
    JsonState state = entry.state;
    StringJsonWriter writer = state.stringWriter();
    try {
      state.typeResolver.lockJIT();
      try {
        if (value == null) {
          writer.writeNull();
        } else {
          JsonTypeInfo typeInfo = state.runtimeRootTypeInfo(value.getClass());
          typeInfo.stringWriter().writeString(writer, value);
        }
      } finally {
        state.typeResolver.unlockJIT();
      }
      return writer.toJson();
    } finally {
      try {
        state.buffer = writer.getBuffer();
        writer.clear();
      } finally {
        release(entry);
      }
    }
  }

  /**
   * Serializes {@code value} using {@code declaredType}'s codec. Ordinary concrete object codecs
   * write subclass values using the subclass's fields; reading still uses the declared schema.
   *
   * <p>This overload is required when the declared type owns a closed {@code JsonSubTypes} table. A
   * non-null value must be assignable to the declared type. Primitive declarations accept only
   * their exact boxed carrier and reject null; {@code void} is never a JSON value type.
   *
   * <p>This root API is not reentrant on the same instance. A custom codec invoked by this
   * operation must write nested content through the {@link StringJsonWriter} passed to its {@code
   * writeString} method instead of invoking a {@code ForyJson} root API.
   */
  public <T> String toJson(T value, Class<T> declaredType) {
    requireDeclaredType(declaredType);
    validateWriteValue(value, declaredType);
    return toJsonDeclared(value, declaredType);
  }

  /**
   * Serializes {@code value} using the generic codec captured by {@code declaredType}.
   *
   * <p>An explicit declared type selects the root codec and closed subtype metadata inside generic
   * containers. Ordinary concrete object children write subclass fields; reading still uses their
   * declared types. A non-null value must be assignable to its raw type.
   *
   * <p>This root API is not reentrant on the same instance. A custom codec invoked by this
   * operation must write nested content through the {@link StringJsonWriter} passed to its {@code
   * writeString} method instead of invoking a {@code ForyJson} root API.
   */
  public <T> String toJson(T value, TypeRef<T> declaredType) {
    requireDeclaredType(declaredType);
    validateDeclaredType(declaredType.getType());
    return toJsonDeclared(value, declaredType);
  }

  /**
   * Serializes one JSON document with two-space object and array indentation and LF line breaks.
   * Colons have a space on each side; empty containers are {@code { }} and {@code [ ]}. No trailing
   * line break is added. The format belongs to this call, not the instance.
   *
   * <p>Like {@link #toJson(Object)}, this operation is not reentrant on the same instance.
   */
  public String toPrettyJson(Object value) {
    PooledState entry = acquire();
    // Root cleanup restores compact output, so only pretty calls need to select a format.
    entry.state.stringWriter.setPrettyPrint(true);
    return toJson(value, entry);
  }

  /**
   * Serializes {@code value} as one complete JSON document in a detached UTF-8 byte array.
   *
   * <p>This root API is not reentrant on the same instance. A custom codec invoked by this
   * operation must write nested content through the {@link Utf8JsonWriter} passed to its {@code
   * writeUtf8} method instead of invoking a {@code ForyJson} root API.
   */
  public byte[] toJsonBytes(Object value) {
    return toJsonBytes(value, acquire());
  }

  private byte[] toJsonBytes(Object value, PooledState entry) {
    JsonState state = entry.state;
    Utf8JsonWriter writer = state.utf8Writer();
    try {
      state.typeResolver.lockJIT();
      try {
        if (value == null) {
          writer.writeNull();
        } else {
          JsonTypeInfo typeInfo = state.runtimeRootTypeInfo(value.getClass());
          typeInfo.utf8Writer().writeUtf8(writer, value);
        }
      } finally {
        state.typeResolver.unlockJIT();
      }
      return writer.toJsonBytes();
    } finally {
      try {
        state.buffer = writer.getBuffer();
        writer.clear();
      } finally {
        release(entry);
      }
    }
  }

  /**
   * Serializes {@code value} as UTF-8 using {@code declaredType}'s codec.
   *
   * <p>This root API is not reentrant on the same instance. A custom codec invoked by this
   * operation must write nested content through the {@link Utf8JsonWriter} passed to its {@code
   * writeUtf8} method instead of invoking a {@code ForyJson} root API.
   */
  public <T> byte[] toJsonBytes(T value, Class<T> declaredType) {
    requireDeclaredType(declaredType);
    validateWriteValue(value, declaredType);
    return toJsonBytesDeclared(value, declaredType);
  }

  /**
   * Serializes {@code value} as UTF-8 using the generic codec captured by {@code declaredType}.
   *
   * <p>This root API is not reentrant on the same instance. A custom codec invoked by this
   * operation must write nested content through the {@link Utf8JsonWriter} passed to its {@code
   * writeUtf8} method instead of invoking a {@code ForyJson} root API.
   */
  public <T> byte[] toJsonBytes(T value, TypeRef<T> declaredType) {
    requireDeclaredType(declaredType);
    validateDeclaredType(declaredType.getType());
    return toJsonBytesDeclared(value, declaredType);
  }

  /**
   * Serializes a detached UTF-8 document using the format described by {@link
   * #toPrettyJson(Object)}. Like {@link #toJsonBytes(Object)}, this operation is not reentrant on
   * the same instance.
   */
  public byte[] toPrettyJsonBytes(Object value) {
    PooledState entry = acquire();
    entry.state.utf8Writer.setPrettyPrint(true);
    return toJsonBytes(value, entry);
  }

  /**
   * Serializes {@code value} as UTF-8 JSON to {@code output}.
   *
   * <p>The complete document is buffered before one write to the stream. This method neither
   * flushes nor closes the caller-owned stream.
   *
   * <p>This root API is not reentrant on the same instance. A custom codec invoked by this
   * operation must write nested content through the {@link Utf8JsonWriter} passed to its {@code
   * writeUtf8} method instead of invoking a {@code ForyJson} root API.
   */
  public void writeJsonTo(Object value, OutputStream output) {
    Objects.requireNonNull(output, "output");
    PooledState entry = acquire();
    JsonState state = entry.state;
    Utf8JsonWriter writer = state.utf8Writer();
    try {
      state.typeResolver.lockJIT();
      try {
        if (value == null) {
          writer.writeNull();
        } else {
          JsonTypeInfo typeInfo = state.runtimeRootTypeInfo(value.getClass());
          // Keep root dispatch direct so generated codecs own their own compilation boundaries.
          typeInfo.utf8Writer().writeUtf8(writer, value);
        }
      } finally {
        state.typeResolver.unlockJIT();
      }
      writer.writeTo(output);
    } finally {
      try {
        state.buffer = writer.getBuffer();
        writer.clear();
      } finally {
        release(entry);
      }
    }
  }

  /**
   * Writes UTF-8 JSON using {@code declaredType}'s codec without flushing or closing {@code
   * output}.
   *
   * <p>This root API is not reentrant on the same instance. A custom codec invoked by this
   * operation must write nested content through the {@link Utf8JsonWriter} passed to its {@code
   * writeUtf8} method instead of invoking a {@code ForyJson} root API.
   */
  public <T> void writeJsonTo(T value, Class<T> declaredType, OutputStream output) {
    requireDeclaredType(declaredType);
    validateWriteValue(value, declaredType);
    writeJsonDeclared(value, declaredType, output);
  }

  /**
   * Writes UTF-8 JSON using the generic codec captured by {@code declaredType}, without flushing or
   * closing {@code output}.
   *
   * <p>This root API is not reentrant on the same instance. A custom codec invoked by this
   * operation must write nested content through the {@link Utf8JsonWriter} passed to its {@code
   * writeUtf8} method instead of invoking a {@code ForyJson} root API.
   */
  public <T> void writeJsonTo(T value, TypeRef<T> declaredType, OutputStream output) {
    requireDeclaredType(declaredType);
    validateDeclaredType(declaredType.getType());
    writeJsonDeclared(value, declaredType, output);
  }

  private String toJsonDeclared(Object value, Class<?> type) {
    PooledState entry = acquire();
    JsonState state = entry.state;
    StringJsonWriter writer = state.stringWriter();
    try {
      state.typeResolver.lockJIT();
      try {
        state.declaredRootTypeInfo(type).stringWriter().writeString(writer, value);
      } finally {
        state.typeResolver.unlockJIT();
      }
      return writer.toJson();
    } finally {
      try {
        state.buffer = writer.getBuffer();
        writer.clear();
      } finally {
        release(entry);
      }
    }
  }

  private String toJsonDeclared(Object value, TypeRef<?> type) {
    PooledState entry = acquire();
    JsonState state = entry.state;
    StringJsonWriter writer = state.stringWriter();
    try {
      state.typeResolver.lockJIT();
      try {
        state.declaredWriteTypeInfo(value, type).stringWriter().writeString(writer, value);
      } finally {
        state.typeResolver.unlockJIT();
      }
      return writer.toJson();
    } finally {
      try {
        state.buffer = writer.getBuffer();
        writer.clear();
      } finally {
        release(entry);
      }
    }
  }

  private byte[] toJsonBytesDeclared(Object value, Class<?> type) {
    PooledState entry = acquire();
    JsonState state = entry.state;
    Utf8JsonWriter writer = state.utf8Writer();
    try {
      state.typeResolver.lockJIT();
      try {
        // Declared root dispatch stays direct; generated codecs own their own boundaries.
        state.declaredRootTypeInfo(type).utf8Writer().writeUtf8(writer, value);
      } finally {
        state.typeResolver.unlockJIT();
      }
      return writer.toJsonBytes();
    } finally {
      try {
        state.buffer = writer.getBuffer();
        writer.clear();
      } finally {
        release(entry);
      }
    }
  }

  private byte[] toJsonBytesDeclared(Object value, TypeRef<?> type) {
    PooledState entry = acquire();
    JsonState state = entry.state;
    Utf8JsonWriter writer = state.utf8Writer();
    try {
      state.typeResolver.lockJIT();
      try {
        state.declaredWriteTypeInfo(value, type).utf8Writer().writeUtf8(writer, value);
      } finally {
        state.typeResolver.unlockJIT();
      }
      return writer.toJsonBytes();
    } finally {
      try {
        state.buffer = writer.getBuffer();
        writer.clear();
      } finally {
        release(entry);
      }
    }
  }

  private void writeJsonDeclared(Object value, Class<?> type, OutputStream output) {
    Objects.requireNonNull(output, "output");
    PooledState entry = acquire();
    JsonState state = entry.state;
    Utf8JsonWriter writer = state.utf8Writer();
    try {
      state.typeResolver.lockJIT();
      try {
        state.declaredRootTypeInfo(type).utf8Writer().writeUtf8(writer, value);
      } finally {
        state.typeResolver.unlockJIT();
      }
      writer.writeTo(output);
    } finally {
      try {
        state.buffer = writer.getBuffer();
        writer.clear();
      } finally {
        release(entry);
      }
    }
  }

  private void writeJsonDeclared(Object value, TypeRef<?> type, OutputStream output) {
    Objects.requireNonNull(output, "output");
    PooledState entry = acquire();
    JsonState state = entry.state;
    Utf8JsonWriter writer = state.utf8Writer();
    try {
      state.typeResolver.lockJIT();
      try {
        state.declaredWriteTypeInfo(value, type).utf8Writer().writeUtf8(writer, value);
      } finally {
        state.typeResolver.unlockJIT();
      }
      writer.writeTo(output);
    } finally {
      try {
        state.buffer = writer.getBuffer();
        writer.clear();
      } finally {
        release(entry);
      }
    }
  }

  private static void validateWriteValue(Object value, Class<?> declaredType) {
    if (declaredType == void.class || declaredType == Void.class) {
      throw new IllegalArgumentException("void is not a JSON value type");
    }
    if (declaredType.isPrimitive()) {
      if (value == null) {
        throw new IllegalArgumentException("Cannot write null as primitive " + declaredType);
      }
      Class<?> carrier = primitiveCarrier(declaredType);
      if (value.getClass() != carrier) {
        throw new IllegalArgumentException(
            "Value type " + value.getClass() + " does not match primitive " + declaredType);
      }
    } else if (value != null && !declaredType.isInstance(value)) {
      throw new IllegalArgumentException(
          "Value type " + value.getClass() + " is not assignable to " + declaredType);
    }
  }

  private static void validateWriteValue(Object value, TypeRef<?> declaredType) {
    validateWriteValue(value, declaredType, declaredType.getRawType());
  }

  private static void validateWriteValue(Object value, TypeRef<?> declaredType, Class<?> rawType) {
    TypeExtMeta typeExtMeta = declaredType.getTypeExtMeta();
    if (rawType == Void.class && typeExtMeta != null && typeExtMeta.nullable()) {
      if (value != null) {
        throw new IllegalArgumentException("Nothing? accepts only null");
      }
      return;
    }
    validateWriteValue(value, rawType);
    if (value == null && typeExtMeta != null && !typeExtMeta.nullable()) {
      throw new IllegalArgumentException("Cannot write null as non-null " + declaredType);
    }
  }

  private static void requireDeclaredType(Object declaredType) {
    if (declaredType == null) {
      throw new IllegalArgumentException("declaredType must not be null");
    }
  }

  private static Class<?> primitiveCarrier(Class<?> type) {
    if (type == boolean.class) {
      return Boolean.class;
    }
    if (type == byte.class) {
      return Byte.class;
    }
    if (type == short.class) {
      return Short.class;
    }
    if (type == int.class) {
      return Integer.class;
    }
    if (type == long.class) {
      return Long.class;
    }
    if (type == float.class) {
      return Float.class;
    }
    if (type == double.class) {
      return Double.class;
    }
    return Character.class;
  }

  private static void validateDeclaredType(Type type) {
    if (type instanceof TypeVariable || type instanceof WildcardType) {
      throw new IllegalArgumentException("Typed JSON writes require a fully bound type: " + type);
    }
    if (type instanceof GenericArrayType) {
      validateDeclaredType(((GenericArrayType) type).getGenericComponentType());
      return;
    }
    if (type instanceof ParameterizedType) {
      ParameterizedType parameterized = (ParameterizedType) type;
      Type owner = parameterized.getOwnerType();
      if (owner != null) {
        validateDeclaredType(owner);
      }
      for (Type argument : parameterized.getActualTypeArguments()) {
        validateDeclaredType(argument);
      }
    }
  }

  /**
   * Parses exactly one JSON value from {@code json} using {@code type} as its declared Java type.
   * Trailing non-whitespace content is rejected.
   *
   * <p>This root API is not reentrant on the same instance. A custom codec invoked by this
   * operation must consume nested content through the {@link Latin1JsonReader} or {@link
   * Utf16JsonReader} passed to its representation-specific read method instead of invoking a {@code
   * ForyJson} root API.
   */
  public <T> T fromJson(String json, Class<T> type) {
    PooledState entry = acquire();
    JsonState state = entry.state;
    try {
      state.typeResolver.lockJIT();
      try {
        return castValue(readJavaStringValue(json, type, state), type);
      } finally {
        state.typeResolver.unlockJIT();
      }
    } finally {
      try {
        state.clearStringReaders();
      } finally {
        release(entry);
      }
    }
  }

  /**
   * Parses exactly one JSON value using a generic type captured by {@link TypeRef}. Trailing
   * non-whitespace content is rejected.
   *
   * <p>This root API is not reentrant on the same instance. A custom codec invoked by this
   * operation must consume nested content through the {@link Latin1JsonReader} or {@link
   * Utf16JsonReader} passed to its representation-specific read method instead of invoking a {@code
   * ForyJson} root API.
   */
  public <T> T fromJson(String json, TypeRef<T> typeRef) {
    PooledState entry = acquire();
    JsonState state = entry.state;
    try {
      state.typeResolver.lockJIT();
      try {
        Object value = readJavaStringValue(json, typeRef, state);
        return castValue(value, typeRef);
      } finally {
        state.typeResolver.unlockJIT();
      }
    } finally {
      try {
        state.clearStringReaders();
      } finally {
        release(entry);
      }
    }
  }

  /**
   * Parses exactly one UTF-8 JSON value from {@code bytes} using {@code type} as its declared Java
   * type. Trailing non-whitespace content is rejected.
   *
   * <p>This root API is not reentrant on the same instance. A custom codec invoked by this
   * operation must consume nested content through the {@link Utf8JsonReader} passed to its {@code
   * readUtf8} method instead of invoking a {@code ForyJson} root API.
   */
  public <T> T fromJson(byte[] bytes, Class<T> type) {
    PooledState entry = acquire();
    JsonState state = entry.state;
    try {
      state.typeResolver.lockJIT();
      try {
        return castValue(readUtf8Value(state.utf8Reader(bytes), type, state), type);
      } finally {
        state.typeResolver.unlockJIT();
      }
    } finally {
      try {
        state.clearUtf8Reader();
      } finally {
        release(entry);
      }
    }
  }

  /**
   * Parses exactly one UTF-8 JSON value using a generic type captured by {@link TypeRef}. Trailing
   * non-whitespace content is rejected.
   *
   * <p>This root API is not reentrant on the same instance. A custom codec invoked by this
   * operation must consume nested content through the {@link Utf8JsonReader} passed to its {@code
   * readUtf8} method instead of invoking a {@code ForyJson} root API.
   */
  public <T> T fromJson(byte[] bytes, TypeRef<T> typeRef) {
    PooledState entry = acquire();
    JsonState state = entry.state;
    try {
      state.typeResolver.lockJIT();
      try {
        Object value = readUtf8Value(state.utf8Reader(bytes), typeRef, state);
        return castValue(value, typeRef);
      } finally {
        state.typeResolver.unlockJIT();
      }
    } finally {
      try {
        state.clearUtf8Reader();
      } finally {
        release(entry);
      }
    }
  }

  /**
   * Reads the complete caller-owned stream as UTF-8 and parses exactly one JSON value using {@code
   * type} as its declared Java type. This method does not close the stream.
   */
  public <T> T fromJson(InputStream input, Class<T> type) {
    return fromJson(readAllBytes(input), type);
  }

  /**
   * Reads the complete caller-owned stream as UTF-8 and parses exactly one JSON value using a
   * generic type captured by {@link TypeRef}. This method does not close the stream.
   */
  public <T> T fromJson(InputStream input, TypeRef<T> typeRef) {
    return fromJson(readAllBytes(input), typeRef);
  }

  /**
   * Parses exactly one UTF-8 JSON value from {@code bytes[offset, offset + length)} using {@code
   * type} as its declared Java type. Trailing non-whitespace content within that range is rejected.
   *
   * <p>This root API is not reentrant on the same instance. A custom codec invoked by this
   * operation must consume nested content through the {@link Utf8JsonReader} passed to its {@code
   * readUtf8} method instead of invoking a {@code ForyJson} root API.
   */
  public <T> T fromJson(byte[] bytes, int offset, int length, Class<T> type) {
    checkByteRange(bytes, offset, length);
    PooledState entry = acquire();
    JsonState state = entry.state;
    try {
      state.typeResolver.lockJIT();
      try {
        return castValue(readUtf8Value(state.utf8Reader(bytes, offset, length), type, state), type);
      } finally {
        state.typeResolver.unlockJIT();
      }
    } finally {
      try {
        state.clearUtf8Reader();
      } finally {
        release(entry);
      }
    }
  }

  /**
   * Parses exactly one UTF-8 JSON value from {@code bytes[offset, offset + length)} using a generic
   * type captured by {@link TypeRef}. Trailing non-whitespace content within that range is
   * rejected.
   *
   * <p>This root API is not reentrant on the same instance. A custom codec invoked by this
   * operation must consume nested content through the {@link Utf8JsonReader} passed to its {@code
   * readUtf8} method instead of invoking a {@code ForyJson} root API.
   */
  public <T> T fromJson(byte[] bytes, int offset, int length, TypeRef<T> typeRef) {
    checkByteRange(bytes, offset, length);
    PooledState entry = acquire();
    JsonState state = entry.state;
    try {
      state.typeResolver.lockJIT();
      try {
        Object value = readUtf8Value(state.utf8Reader(bytes, offset, length), typeRef, state);
        return castValue(value, typeRef);
      } finally {
        state.typeResolver.unlockJIT();
      }
    } finally {
      try {
        state.clearUtf8Reader();
      } finally {
        release(entry);
      }
    }
  }

  /**
   * Lends a pooled {@link Utf8JsonReader} positioned at {@code bytes[offset, offset + length)} to
   * {@code operation}, then rejects trailing non-whitespace content.
   *
   * <p>This is the entry point for callers that read JSON tokens directly, for example frameworks
   * with their own deserializers. The reader shares this instance's field-name caches, buffers and
   * resolver and must not escape the operation. Token methods do not track nesting or allocation on
   * their own: callers reading untrusted input should use {@link Utf8JsonReader#enterDepth()},
   * {@link Utf8JsonReader#exitDepth()} and {@link Utf8JsonReader#reserveGraphMemory(long)} as
   * custom codecs do, so this instance's depth and graph-memory limits apply. Like the other root
   * APIs, this method is not reentrant on the same instance: the operation must not invoke a {@code
   * ForyJson} root API.
   *
   * <p>The operation must synchronously consume exactly one JSON value. Unchecked exceptions thrown
   * by the operation propagate unchanged.
   *
   * @param bytes UTF-8 JSON input
   * @param offset start of the input range
   * @param length number of bytes in the input range
   * @param operation reads one JSON value using the borrowed reader
   * @param <R> the operation's result type
   * @return the operation's result
   */
  public <R> R readUtf8(
      byte[] bytes, int offset, int length, Function<Utf8JsonReader, R> operation) {
    checkByteRange(bytes, offset, length);
    Objects.requireNonNull(operation, "operation");
    PooledState entry = acquire();
    JsonState state = entry.state;
    try {
      state.typeResolver.lockJIT();
      try {
        Utf8JsonReader reader = state.utf8Reader(bytes, offset, length);
        R value = operation.apply(reader);
        reader.finish();
        return value;
      } finally {
        state.typeResolver.unlockJIT();
      }
    } finally {
      try {
        state.clearUtf8Reader();
      } finally {
        release(entry);
      }
    }
  }

  /**
   * Lends a pooled {@link Utf8JsonWriter} to {@code operation} and returns the written UTF-8 JSON
   * as a detached byte array.
   *
   * <p>This is the entry point for callers that write JSON tokens directly, for example frameworks
   * with their own serializers. The writer shares this instance's options and resolver; it must not
   * escape the operation. Like the other root APIs, this method is not reentrant on the same
   * instance: the operation must not invoke a {@code ForyJson} root API.
   *
   * <p>The operation must synchronously write exactly one JSON value. Unchecked exceptions thrown
   * by the operation propagate unchanged.
   *
   * @param operation writes one JSON value using the borrowed writer
   * @return a detached byte array containing the written UTF-8 JSON
   */
  public byte[] writeUtf8(Consumer<Utf8JsonWriter> operation) {
    Objects.requireNonNull(operation, "operation");
    PooledState entry = acquire();
    JsonState state = entry.state;
    Utf8JsonWriter writer = state.utf8Writer();
    try {
      state.typeResolver.lockJIT();
      try {
        operation.accept(writer);
      } finally {
        state.typeResolver.unlockJIT();
      }
      return writer.toJsonBytes();
    } finally {
      try {
        state.buffer = writer.getBuffer();
        writer.clear();
      } finally {
        release(entry);
      }
    }
  }

  private static byte[] readAllBytes(InputStream input) {
    Objects.requireNonNull(input, "input");
    try {
      return JsonInputStreams.readAllBytes(input);
    } catch (IOException e) {
      throw new ForyJsonException("Cannot read JSON input stream", e);
    }
  }

  private PooledState acquire() {
    PooledState[] slots = this.slots;
    if (slots.length == 1) {
      PooledState entry = slots[0];
      return entry.tryAcquire() ? entry : acquireContended(0);
    }
    // A Thread's identity hash is stable for both platform and virtual threads, but retaining the
    // Thread is unnecessary. The hash selects only a cache-affine home state; the lease remains
    // the exclusive ownership authority, and the contended path can still use every configured
    // state.
    int slotIndex = spread(System.identityHashCode(Thread.currentThread())) & homeSlotMask;
    PooledState entry = slots[slotIndex];
    return entry.tryAcquire() ? entry : acquireContended(slotIndex);
  }

  private void release(PooledState entry) {
    try {
      JsonState state = entry.state;
      if (state.buffer.length > state.bufferSizeLimitBytes) {
        state.buffer = new byte[state.bufferSizeLimitBytes];
      }
    } finally {
      entry.release();
    }
  }

  private PooledState acquireContended(int slotIndex) {
    int failedScans = 0;
    while (true) {
      PooledState entry;
      for (int i = 1; i < HOME_SLOT_RETRIES; i++) {
        entry = tryBorrowSlot(slotIndex);
        if (entry != null) {
          return entry;
        }
      }
      int index = slotIndex + 1;
      if (index == slots.length) {
        index = 0;
      }
      for (int i = 1; i < slots.length; i++) {
        entry = tryBorrowSlot(index);
        if (entry != null) {
          return entry;
        }
        index++;
        if (index == slots.length) {
          index = 0;
        }
      }
      // Yield through brief contention, then park after repeated complete misses to prevent
      // sustained saturation from consuming a CPU per waiter. parkNanos is imprecise and release
      // does not notify it, so the delay stays tiny; waiter registration would add shared state
      // and work to release and uncontended paths.
      if (failedScans < CONTENDED_YIELD_SCANS) {
        failedScans++;
        Thread.yield();
      } else {
        LockSupport.parkNanos(CONTENDED_PARK_NANOS);
      }
    }
  }

  private PooledState tryBorrowSlot(int index) {
    PooledState entry = slots[index];
    return entry.tryAcquire() ? entry : null;
  }

  private static int spread(int hash) {
    return hash ^ (hash >>> 16);
  }

  private Object readJavaStringValue(String json, Class<?> type, JsonState state) {
    // Older JDKs read the coder through Unsafe, which can crash on a null String.
    Objects.requireNonNull(json, "json");
    if (StringSerializer.isBytesBackedString()) {
      byte coder = StringSerializer.getStringCoder(json);
      if (StringSerializer.isLatin1Coder(coder)) {
        // Keep String input on its reader owner even when ASCII Latin1 bytes match UTF-8;
        // custom JsonValueCodec implementations can observe readLatin1/readUtf16 dispatch.
        return readLatin1Value(state.latin1Reader(json), type, state);
      }
      if (StringSerializer.isUtf16Coder(coder)) {
        return readUtf16Value(state.utf16Reader(json), type, state);
      }
    }
    return readUtf16Value(state.charBackedUtf16Reader(json), type, state);
  }

  private Object readJavaStringValue(String json, TypeRef<?> type, JsonState state) {
    // Validate before the Unsafe coder access, as in the Class-based root path.
    Objects.requireNonNull(json, "json");
    if (StringSerializer.isBytesBackedString()) {
      byte coder = StringSerializer.getStringCoder(json);
      if (StringSerializer.isLatin1Coder(coder)) {
        return readLatin1Value(state.latin1Reader(json), type, state);
      }
      if (StringSerializer.isUtf16Coder(coder)) {
        return readUtf16Value(state.utf16Reader(json), type, state);
      }
    }
    return readUtf16Value(state.charBackedUtf16Reader(json), type, state);
  }

  private Object readLatin1Value(Latin1JsonReader reader, Class<?> type, JsonState state) {
    JsonTypeInfo typeInfo = state.declaredRootTypeInfo(type);
    Object value;
    try {
      value = typeInfo.latin1Reader().readLatin1(reader);
    } catch (ForyException e) {
      throw e;
    } catch (RuntimeException e) {
      throw readFailure(reader, e);
    }
    reader.finish();
    return value;
  }

  private Object readLatin1Value(Latin1JsonReader reader, TypeRef<?> type, JsonState state) {
    JsonTypeInfo typeInfo = state.declaredRootTypeInfo(type);
    if (readOuterNull(reader, type, typeInfo)) {
      reader.finish();
      return null;
    }
    Object value;
    try {
      value = typeInfo.latin1Reader().readLatin1(reader);
    } catch (ForyException e) {
      throw e;
    } catch (RuntimeException e) {
      throw readFailure(reader, e);
    }
    reader.finish();
    return value;
  }

  private Object readUtf16Value(Utf16JsonReader reader, Class<?> type, JsonState state) {
    JsonTypeInfo typeInfo = state.declaredRootTypeInfo(type);
    Object value;
    try {
      value = typeInfo.utf16Reader().readUtf16(reader);
    } catch (ForyException e) {
      throw e;
    } catch (RuntimeException e) {
      throw readFailure(reader, e);
    }
    reader.finish();
    return value;
  }

  private Object readUtf16Value(Utf16JsonReader reader, TypeRef<?> type, JsonState state) {
    JsonTypeInfo typeInfo = state.declaredRootTypeInfo(type);
    if (readOuterNull(reader, type, typeInfo)) {
      reader.finish();
      return null;
    }
    Object value;
    try {
      value = typeInfo.utf16Reader().readUtf16(reader);
    } catch (ForyException e) {
      throw e;
    } catch (RuntimeException e) {
      throw readFailure(reader, e);
    }
    reader.finish();
    return value;
  }

  private Object readUtf8Value(Utf8JsonReader reader, Class<?> type, JsonState state) {
    JsonTypeInfo typeInfo = state.declaredRootTypeInfo(type);
    Object value;
    try {
      value = typeInfo.utf8Reader().readUtf8(reader);
    } catch (ForyException e) {
      throw e;
    } catch (RuntimeException e) {
      throw readFailure(reader, e);
    }
    reader.finish();
    return value;
  }

  private Object readUtf8Value(Utf8JsonReader reader, TypeRef<?> type, JsonState state) {
    JsonTypeInfo typeInfo = state.declaredRootTypeInfo(type);
    if (readOuterNull(reader, type, typeInfo)) {
      reader.finish();
      return null;
    }
    Object value;
    try {
      value = typeInfo.utf8Reader().readUtf8(reader);
    } catch (ForyException e) {
      throw e;
    } catch (RuntimeException e) {
      throw readFailure(reader, e);
    }
    reader.finish();
    return value;
  }

  /**
   * Reports an unchecked failure of the root value read, such as one thrown by a custom codec, as a
   * {@link ForyJsonException} that keeps the failure as its cause. Fory exceptions and errors are
   * not routed here. Wrapping once per root read keeps codec, property, and generated read paths
   * free of per-value exception handling. The message uses only the JSON position and the failure
   * class name, never the failure's own {@code toString()} or message, so application code that
   * fails again while describing itself cannot replace the original failure.
   */
  private static ForyJsonException readFailure(JsonReader reader, RuntimeException cause) {
    return new ForyJsonException(
        "Cannot read JSON value at JSON position "
            + reader.position()
            + ": "
            + cause.getClass().getName(),
        cause);
  }

  private static boolean readOuterNull(JsonReader reader, TypeRef<?> type, JsonTypeInfo typeInfo) {
    if (!typeInfo.nullable() && !typeInfo.rejectsNull()) {
      return false;
    }
    if (!reader.tryReadNull()) {
      return false;
    }
    if (typeInfo.rejectsNull()) {
      throw new ForyJsonException("Cannot read null as non-null " + type);
    }
    return true;
  }

  @SuppressWarnings("unchecked")
  private static <T> T castValue(Object value, Class<T> type) {
    if (!type.isPrimitive()) {
      return type.cast(value);
    }
    if (value == null) {
      throw primitiveNull(type);
    }
    return (T) value;
  }

  @SuppressWarnings("unchecked")
  private static <T> T castValue(Object value, TypeRef<T> typeRef) {
    Class<?> rawType = typeRef.getRawType();
    if (!rawType.isPrimitive()) {
      return (T) rawType.cast(value);
    }
    if (value == null) {
      throw primitiveNull(rawType);
    }
    return (T) value;
  }

  private static ForyJsonException primitiveNull(Class<?> type) {
    return new ForyJsonException("Cannot read null into primitive " + type);
  }

  private static void checkByteRange(byte[] bytes, int offset, int length) {
    // Reject invalid public input before waiting for a pooled state. Utf8JsonReader repeats this
    // check because its independently callable reset must also protect its cursor invariants.
    int inputLength = bytes.length;
    if ((offset | length) < 0 || offset > inputLength - length) {
      throwInvalidByteRange(offset, length);
    }
  }

  private static void throwInvalidByteRange(int offset, int length) {
    throw new IndexOutOfBoundsException(
        "Invalid UTF-8 byte range: offset=" + offset + ", length=" + length);
  }

  /**
   * Permanently owns one execution state and leases it to at most one root operation.
   *
   * <p>Native Image initializes this class at build time so an application may retain a static
   * {@link ForyJson} in the image heap. The class has no static state; pooled objects enter the
   * image only when the application constructs and retains that {@code ForyJson} while building the
   * image. Custom codecs and modules retained by such an instance must also be build-time safe.
   */
  private static final class PooledState {
    private final JsonState state;
    private final AtomicInteger leased;

    private PooledState(JsonState state) {
      this.state = state;
      leased = new AtomicInteger();
    }

    private boolean tryAcquire() {
      return leased.compareAndSet(0, 1);
    }

    private void release() {
      // A slot keeps its state reference for its whole lifetime. Publishing only the lease avoids
      // a reference-store GC barrier and still makes all state cleanup visible to the next owner.
      leased.lazySet(0);
    }
  }

  /**
   * Complete mutable execution state for one borrowed root operation.
   *
   * <p>The resolver is constructed first and retained by all five readers and writers. Codecs
   * obtain dynamic child bindings from the active reader or writer instead of receiving a resolver
   * through every capability call. The runtime-class cache and declared-token cache each avoid
   * resolver lookup only on an identity hit; the declared cache also retains the resolved raw type
   * used by typed-root write validation.
   *
   * <p>Native Image initializes this class with {@link PooledState} so a build-time-created static
   * {@link ForyJson} can retain its complete state graph. Ordinary runtime-created instances still
   * construct these mutable states after image startup.
   */
  private static final class JsonState {
    private final JsonTypeResolver typeResolver;
    private final Utf8JsonWriter utf8Writer;
    private final StringJsonWriter stringWriter;
    private final Utf8JsonReader utf8Reader;
    private final Latin1JsonReader latin1Reader;
    private final Utf16JsonReader utf16Reader;
    // Only the leased root's concrete reader or writer holds this array while active. Reclaim
    // its latest array before clearing it; an idle component must not retain an old growth array.
    // Keep the UTF16 input mirror and String writer's widening scratch separate: each can be live
    // alongside the main workspace. No buffer holder or reader/writer backreference is needed.
    private byte[] buffer;
    private final int bufferSizeLimitBytes;
    private byte[] charBackedUtf16Bytes;
    private Class<?> lastRuntimeRootType;
    private JsonTypeInfo lastRuntimeRootInfo;
    // Keep Class and TypeRef roots in one declared-token cache. Separate caches give C2 competing
    // guards that can be folded into primitive-array loops and destabilize otherwise direct signed
    // array code; the retained raw type also avoids structural TypeRef traversal on typed writes.
    private Object lastDeclaredRootType;
    private Class<?> lastDeclaredRootRawType;
    private JsonTypeInfo lastDeclaredRootInfo;

    private JsonState(JsonConfig config, JsonSharedRegistry sharedRegistry) {
      typeResolver = new JsonTypeResolver(sharedRegistry);
      bufferSizeLimitBytes = config.bufferSizeLimitBytes();
      buffer = new byte[Math.min(INITIAL_BUFFER_SIZE, bufferSizeLimitBytes)];
      utf8Writer = new Utf8JsonWriter(config, typeResolver, null);
      stringWriter = new StringJsonWriter(config, typeResolver, null);
      utf8Reader = new Utf8JsonReader(config, typeResolver);
      latin1Reader = new Latin1JsonReader(config, typeResolver);
      utf16Reader = new Utf16JsonReader(config, typeResolver);
      charBackedUtf16Bytes = EMPTY_BYTES;
    }

    private Utf8JsonWriter utf8Writer() {
      utf8Writer.setBuffer(buffer);
      buffer = null;
      return utf8Writer;
    }

    private StringJsonWriter stringWriter() {
      stringWriter.setBuffer(buffer);
      buffer = null;
      return stringWriter;
    }

    private Latin1JsonReader latin1Reader(String input) {
      latin1Reader.reset(input, buffer);
      buffer = null;
      return latin1Reader;
    }

    private Utf16JsonReader utf16Reader(String input) {
      utf16Reader.reset(input, buffer);
      buffer = null;
      return utf16Reader;
    }

    private Utf16JsonReader charBackedUtf16Reader(String input) {
      int length = input.length();
      if (length > (Integer.MAX_VALUE >>> 1)) {
        throw new IllegalArgumentException("String is too large");
      }
      int numBytes = length << 1;
      byte[] bytes;
      if (numBytes <= RETAINED_UTF16_BYTES) {
        bytes = charBackedUtf16Bytes;
        if (bytes.length < numBytes) {
          bytes = new byte[Math.max(numBytes, INITIAL_BUFFER_SIZE)];
          charBackedUtf16Bytes = bytes;
        }
      } else {
        bytes = new byte[numBytes];
      }
      // JDK 8 char[]-backed Strings are converted once so parsing still uses UTF16 byte loads.
      StringSerializer.copyStringCharsToBytes(input, bytes);
      utf16Reader.reset(input, bytes, buffer);
      buffer = null;
      return utf16Reader;
    }

    private Utf8JsonReader utf8Reader(byte[] input) {
      // Keep full-array roots on the direct reset so the existing hot path does not pay the range
      // validation branches.
      utf8Reader.reset(input, buffer);
      buffer = null;
      return utf8Reader;
    }

    private Utf8JsonReader utf8Reader(byte[] input, int offset, int length) {
      utf8Reader.reset(input, offset, length, buffer);
      buffer = null;
      return utf8Reader;
    }

    // Clear only readers reset by the current public parse entry; clearing the unused readers shows
    // up on small byte-input parses and does not release additional retained input.
    private void clearStringReaders() {
      // Only the selected representation borrowed the workspace. Setup can fail before either
      // reader is selected, in which case the state still owns its array.
      byte[] latin1Bytes = latin1Reader.getStringDecodeBuffer();
      byte[] utf16Bytes = utf16Reader.getStringDecodeBuffer();
      if (latin1Bytes != null) {
        buffer = latin1Bytes;
      } else if (utf16Bytes != null) {
        buffer = utf16Bytes;
      }
      latin1Reader.clear();
      utf16Reader.clear();
    }

    private void clearUtf8Reader() {
      byte[] bytes = utf8Reader.getStringDecodeBuffer();
      if (bytes != null) {
        buffer = bytes;
      }
      utf8Reader.clear();
    }

    private JsonTypeInfo runtimeRootTypeInfo(Class<?> type) {
      JsonTypeInfo typeInfo = lastRuntimeRootInfo;
      if (lastRuntimeRootType == type && typeInfo != null) {
        return typeInfo;
      }
      typeInfo = typeResolver.getRuntimeTypeInfo(type);
      lastRuntimeRootType = type;
      lastRuntimeRootInfo = typeInfo;
      return typeInfo;
    }

    private JsonTypeInfo declaredRootTypeInfo(Class<?> type) {
      JsonTypeInfo typeInfo = lastDeclaredRootInfo;
      if (lastDeclaredRootType == type && lastDeclaredRootRawType == type && typeInfo != null) {
        return typeInfo;
      }
      // Keep Class roots on the resolver's identity-key path. Converting here to TypeRef would
      // allocate on every alternating-root state-cache miss even when the schema is already bound.
      typeInfo = typeResolver.getTypeInfo(type, type);
      lastDeclaredRootType = type;
      lastDeclaredRootRawType = type;
      lastDeclaredRootInfo = typeInfo;
      return typeInfo;
    }

    private JsonTypeInfo declaredRootTypeInfo(TypeRef<?> type) {
      JsonTypeInfo typeInfo = lastDeclaredRootInfo;
      if (lastDeclaredRootType == type && typeInfo != null) {
        return typeInfo;
      }
      typeInfo = typeResolver.getTypeInfo(type);
      lastDeclaredRootType = type;
      lastDeclaredRootRawType = typeInfo.rawType();
      lastDeclaredRootInfo = typeInfo;
      return typeInfo;
    }

    private JsonTypeInfo declaredWriteTypeInfo(Object value, TypeRef<?> type) {
      JsonTypeInfo typeInfo = lastDeclaredRootInfo;
      if (lastDeclaredRootType == type && typeInfo != null) {
        // The exact-root cache already owns the canonical raw type. Recomputing it from TypeRef on
        // every typed write repeats structural type traversal in the root hot path.
        validateWriteValue(value, type, lastDeclaredRootRawType);
        return typeInfo;
      }
      validateWriteValue(value, type);
      return declaredRootTypeInfo(type);
    }
  }
}
