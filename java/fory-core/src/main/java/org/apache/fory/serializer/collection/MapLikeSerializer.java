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

package org.apache.fory.serializer.collection;

import static org.apache.fory.serializer.collection.MapFlags.KEY_DECL_TYPE;
import static org.apache.fory.serializer.collection.MapFlags.KEY_HAS_NULL;
import static org.apache.fory.serializer.collection.MapFlags.KV_NULL;
import static org.apache.fory.serializer.collection.MapFlags.NULL_KEY_VALUE_DECL_TYPE;
import static org.apache.fory.serializer.collection.MapFlags.NULL_KEY_VALUE_DECL_TYPE_TRACKING_REF;
import static org.apache.fory.serializer.collection.MapFlags.NULL_VALUE_KEY_DECL_TYPE;
import static org.apache.fory.serializer.collection.MapFlags.NULL_VALUE_KEY_DECL_TYPE_TRACKING_REF;
import static org.apache.fory.serializer.collection.MapFlags.TRACKING_KEY_REF;
import static org.apache.fory.serializer.collection.MapFlags.TRACKING_VALUE_REF;
import static org.apache.fory.serializer.collection.MapFlags.VALUE_DECL_TYPE;
import static org.apache.fory.serializer.collection.MapFlags.VALUE_HAS_NULL;

import java.lang.invoke.MethodHandle;
import java.lang.reflect.Constructor;
import java.util.Iterator;
import java.util.Map;
import java.util.Map.Entry;
import org.apache.fory.Fory;
import org.apache.fory.annotation.CodegenInvoke;
import org.apache.fory.config.Config;
import org.apache.fory.context.CopyContext;
import org.apache.fory.context.ReadContext;
import org.apache.fory.context.WriteContext;
import org.apache.fory.exception.DeserializationException;
import org.apache.fory.memory.MemoryBuffer;
import org.apache.fory.platform.AndroidSupport;
import org.apache.fory.reflect.ReflectionUtils;
import org.apache.fory.resolver.RefMode;
import org.apache.fory.resolver.TypeInfo;
import org.apache.fory.resolver.TypeInfoHolder;
import org.apache.fory.resolver.TypeResolver;
import org.apache.fory.serializer.GraphMemoryEstimates;
import org.apache.fory.serializer.Serializer;
import org.apache.fory.type.GenericType;
import org.apache.fory.type.Generics;
import org.apache.fory.util.Preconditions;

/** Serializer for all map-like objects. */
@SuppressWarnings({"unchecked", "rawtypes"})
public abstract class MapLikeSerializer<T> extends Serializer<T> {
  public static final int MAX_CHUNK_SIZE = 255;
  private static final int REFERENCE_BYTES = GraphMemoryEstimates.REFERENCE_BYTES;

  static final class MapTypeCache {
    final TypeInfoHolder keyTypeInfoWriteCache;
    final TypeInfoHolder keyTypeInfoReadCache;
    final TypeInfoHolder valueTypeInfoWriteCache;
    final TypeInfoHolder valueTypeInfoReadCache;

    private MapTypeCache(TypeResolver typeResolver) {
      keyTypeInfoWriteCache = typeResolver.nilTypeInfoHolder();
      keyTypeInfoReadCache = typeResolver.nilTypeInfoHolder();
      valueTypeInfoWriteCache = typeResolver.nilTypeInfoHolder();
      valueTypeInfoReadCache = typeResolver.nilTypeInfoHolder();
    }
  }

  protected MethodHandle constructor;
  protected final Config config;
  private final int mapOwnerBytes;
  protected final boolean supportCodegenHook;
  private final GenericType objType;
  // For subclass whose kv type are instantiated already, such as
  // `Subclass implements Map<String, Long>`. If declared `Map` doesn't specify
  // instantiated kv type, then the serialization will need to write those kv
  // types. Although we can extract this generics when creating the serializer,
  // we can't do it when jit `Serializer` for some class which contains one of such map
  // field. So we will write those extra kv classes to keep protocol consistency between
  // interpreter and jit mode although it seems unnecessary.
  // With kv header in future, we can write this kv classes only once, the cost won't be too much.
  private int numElements;
  protected final TypeResolver typeResolver;
  private final boolean trackRef;
  private MapTypeCache mapTypeCache;

  public MapLikeSerializer(TypeResolver typeResolver, Class<T> cls) {
    this(typeResolver, cls, !ReflectionUtils.isDynamicGeneratedCLass(cls));
  }

  public MapLikeSerializer(TypeResolver typeResolver, Class<T> cls, boolean supportCodegenHook) {
    this(typeResolver, cls, supportCodegenHook, false);
  }

  public MapLikeSerializer(
      TypeResolver typeResolver, Class<T> cls, boolean supportCodegenHook, boolean immutable) {
    this(
        typeResolver,
        cls,
        supportCodegenHook,
        immutable,
        GraphMemoryEstimates.shallowObjectBytes(cls));
  }

  protected MapLikeSerializer(
      TypeResolver typeResolver,
      Class<T> cls,
      boolean supportCodegenHook,
      boolean immutable,
      int mapOwnerBytes) {
    super(typeResolver.getConfig(), cls, immutable);
    this.config = typeResolver.getConfig();
    this.mapOwnerBytes = mapOwnerBytes;
    this.typeResolver = typeResolver;
    trackRef = typeResolver.getConfig().trackingRef();
    this.supportCodegenHook = supportCodegenHook;
    objType = typeResolver.buildGenericType(Object.class);
  }

  final MapTypeCache mapTypeCache() {
    MapTypeCache state = mapTypeCache;
    if (state == null) {
      state = new MapTypeCache(typeResolver);
      mapTypeCache = state;
    }
    return state;
  }

  @Override
  public void write(WriteContext writeContext, T value) {
    MemoryBuffer buffer = writeContext.getBuffer();
    Map map = onMapWrite(writeContext, value);
    if (map.isEmpty()) {
      return;
    }
    TypeResolver classResolver = typeResolver;
    Iterator<Entry<Object, Object>> iterator = map.entrySet().iterator();
    Entry<Object, Object> entry = iterator.next();
    Generics generics = writeContext.getGenerics();
    while (entry != null) {
      GenericType genericType = generics.nextGenericType(writeContext.getDepth());
      if (genericType == null || genericType.getTypeParametersCount() < 2) {
        entry = writeJavaNullChunk(writeContext, entry, iterator, null, null);
        if (entry != null) {
          entry = writeJavaChunk(writeContext, classResolver, entry, iterator, null, null);
        }
      } else {
        GenericType keyGenericType = genericType.getTypeParameter0();
        GenericType valueGenericType = genericType.getTypeParameter1();
        entry =
            writeJavaNullChunkGeneric(
                writeContext, entry, iterator, keyGenericType, valueGenericType);
        if (entry != null) {
          entry =
              writeJavaChunkGeneric(
                  writeContext, classResolver, generics, genericType, entry, iterator);
        }
      }
    }
    onMapWriteFinish(map);
  }

  public final Entry writeJavaNullChunk(
      WriteContext writeContext,
      Entry entry,
      Iterator<Entry<Object, Object>> iterator,
      Serializer keySerializer,
      Serializer valueSerializer) {
    while (true) {
      Object key = entry.getKey();
      Object value = entry.getValue();
      if (key != null) {
        if (value != null) {
          return entry;
        }
        writeNullValueChunk(writeContext, keySerializer, key);
      } else {
        writeNullKeyChunk(writeContext, valueSerializer, value);
      }
      if (iterator.hasNext()) {
        entry = iterator.next();
      } else {
        return null;
      }
    }
  }

  private void writeNullValueChunk(
      WriteContext writeContext, Serializer keySerializer, Object key) {
    MemoryBuffer buffer = writeContext.getBuffer();
    // noinspection Duplicates
    if (keySerializer != null) {
      if (keySerializer.needToWriteRef()) {
        buffer.writeByte(NULL_VALUE_KEY_DECL_TYPE_TRACKING_REF);
        keySerializer.write(writeContext, RefMode.TRACKING, key);
      } else {
        buffer.writeByte(NULL_VALUE_KEY_DECL_TYPE);
        keySerializer.write(writeContext, key);
      }
    } else {
      buffer.writeByte(VALUE_HAS_NULL | TRACKING_KEY_REF);
      writeContext.writeRef(key, mapTypeCache().keyTypeInfoWriteCache);
    }
  }

  /**
   * Write chunk of size 1, the key is null. Since we can have at most one key whose value is null,
   * this method is not in critical path, make it as a separate method to let caller eligible for
   * jit inline.
   */
  private void writeNullKeyChunk(
      WriteContext writeContext, Serializer valueSerializer, Object value) {
    MemoryBuffer buffer = writeContext.getBuffer();
    if (value != null) {
      // noinspection Duplicates
      if (valueSerializer != null) {
        if (valueSerializer.needToWriteRef()) {
          buffer.writeByte(NULL_KEY_VALUE_DECL_TYPE_TRACKING_REF);
          valueSerializer.write(writeContext, RefMode.TRACKING, value);
        } else {
          buffer.writeByte(NULL_KEY_VALUE_DECL_TYPE);
          valueSerializer.write(writeContext, value);
        }
      } else {
        buffer.writeByte(KEY_HAS_NULL | TRACKING_VALUE_REF);
        writeContext.writeRef(value, mapTypeCache().valueTypeInfoWriteCache);
      }
    } else {
      buffer.writeByte(KV_NULL);
    }
  }

  @CodegenInvoke
  public final Entry writeNullChunkKVFinalNoRef(
      WriteContext writeContext,
      Entry entry,
      Iterator<Entry<Object, Object>> iterator,
      Serializer keySerializer,
      Serializer valueSerializer) {
    MemoryBuffer buffer = writeContext.getBuffer();
    while (true) {
      Object key = entry.getKey();
      Object value = entry.getValue();
      if (key != null) {
        if (value != null) {
          return entry;
        }
        buffer.writeByte(NULL_VALUE_KEY_DECL_TYPE);
        keySerializer.write(writeContext, key);
      } else {
        writeNullKeyChunk(writeContext, valueSerializer, value);
      }
      if (iterator.hasNext()) {
        entry = iterator.next();
      } else {
        return null;
      }
    }
  }

  public final Entry writeJavaNullChunkGeneric(
      WriteContext writeContext,
      Entry entry,
      Iterator<Entry<Object, Object>> iterator,
      GenericType keyType,
      GenericType valueType) {
    while (true) {
      Object key = entry.getKey();
      Object value = entry.getValue();
      if (key != null) {
        if (value != null) {
          return entry;
        }
        writeKeyForNullValueChunkGeneric(writeContext, key, keyType);
      } else {
        writeValueForNullKeyChunkGeneric(writeContext, value, valueType);
      }
      if (iterator.hasNext()) {
        entry = iterator.next();
      } else {
        return null;
      }
    }
  }

  private void writeKeyForNullValueChunkGeneric(
      WriteContext writeContext, Object key, GenericType keyType) {
    MemoryBuffer buffer = writeContext.getBuffer();
    boolean trackingRef = keyType.trackingRef(typeResolver);
    if (!keyType.isMonomorphic()) {
      if (trackingRef) {
        buffer.writeByte(VALUE_HAS_NULL | TRACKING_KEY_REF);
        writeContext.writeRef(key, mapTypeCache().keyTypeInfoWriteCache);
      } else {
        buffer.writeByte(VALUE_HAS_NULL);
        writeContext.writeNonRef(key);
      }
      return;
    }
    Serializer serializer = keyType.getSerializer(typeResolver);
    Generics generics = writeContext.getGenerics();
    if (keyType.hasGenericParameters()) {
      generics.pushGenericType(keyType, writeContext.getDepth());
      writeContext.increaseDepth();
    }
    if (trackingRef && serializer.needToWriteRef()) {
      buffer.writeByte(NULL_VALUE_KEY_DECL_TYPE_TRACKING_REF);
      serializer.write(writeContext, RefMode.TRACKING, key);
    } else {
      buffer.writeByte(NULL_VALUE_KEY_DECL_TYPE);
      serializer.write(writeContext, key);
    }
    if (keyType.hasGenericParameters()) {
      writeContext.decreaseDepth();
      generics.popGenericType(writeContext.getDepth());
    }
  }

  private void writeValueForNullKeyChunkGeneric(
      WriteContext writeContext, Object value, GenericType valueType) {
    MemoryBuffer buffer = writeContext.getBuffer();
    boolean trackingRef = valueType.trackingRef(typeResolver);
    if (!valueType.isMonomorphic()) {
      if (trackingRef) {
        buffer.writeByte(KEY_HAS_NULL | TRACKING_VALUE_REF);
        writeContext.writeRef(value, mapTypeCache().valueTypeInfoWriteCache);
      } else {
        buffer.writeByte(KEY_HAS_NULL);
        writeContext.writeNonRef(value);
      }
      return;
    }
    Serializer serializer = valueType.getSerializer(typeResolver);
    Generics generics = writeContext.getGenerics();
    if (valueType.hasGenericParameters()) {
      generics.pushGenericType(valueType, writeContext.getDepth());
      writeContext.increaseDepth();
    }
    if (trackingRef && serializer.needToWriteRef()) {
      buffer.writeByte(NULL_KEY_VALUE_DECL_TYPE_TRACKING_REF);
      serializer.write(writeContext, RefMode.TRACKING, value);
    } else {
      buffer.writeByte(NULL_KEY_VALUE_DECL_TYPE);
      serializer.write(writeContext, value);
    }
    if (valueType.hasGenericParameters()) {
      writeContext.decreaseDepth();
      generics.popGenericType(writeContext.getDepth());
    }
  }

  // Make byte code of this method smaller than 325 for better jit inline
  private Entry writeJavaChunk(
      WriteContext writeContext,
      TypeResolver classResolver,
      Entry<Object, Object> entry,
      Iterator<Entry<Object, Object>> iterator,
      Serializer keySerializer,
      Serializer valueSerializer) {
    MemoryBuffer buffer = writeContext.getBuffer();
    Object key = entry.getKey();
    Object value = entry.getValue();
    Class keyType = key.getClass();
    Class valueType = value.getClass();
    // place holder for chunk header and size.
    buffer.writeInt16((short) -1);
    int chunkSizeOffset = buffer.writerIndex() - 1;
    int chunkHeader = 0;
    if (keySerializer != null) {
      chunkHeader |= KEY_DECL_TYPE;
    } else {
      keySerializer = writeKeyTypeInfo(writeContext, classResolver, keyType);
    }
    if (valueSerializer != null) {
      chunkHeader |= VALUE_DECL_TYPE;
    } else {
      valueSerializer = writeValueTypeInfo(writeContext, classResolver, valueType);
    }
    // noinspection Duplicates
    boolean keyWriteRef = keySerializer.needToWriteRef();
    boolean valueWriteRef = valueSerializer.needToWriteRef();
    if (keyWriteRef) {
      chunkHeader |= TRACKING_KEY_REF;
    }
    if (valueWriteRef) {
      chunkHeader |= TRACKING_VALUE_REF;
    }
    buffer.putByte(chunkSizeOffset - 1, (byte) chunkHeader);
    // Use int to make chunk size representable for 0~255 instead of 0~127.
    int chunkSize = 0;
    while (true) {
      if (key == null
          || value == null
          || (key.getClass() != keyType)
          || (value.getClass() != valueType)) {
        break;
      }
      if (!keyWriteRef || !writeContext.writeRefOrNull(key)) {
        keySerializer.write(writeContext, key);
      }
      if (!valueWriteRef || !writeContext.writeRefOrNull(value)) {
        valueSerializer.write(writeContext, value);
      }
      // noinspection Duplicates
      ++chunkSize;
      if (iterator.hasNext()) {
        entry = iterator.next();
        key = entry.getKey();
        value = entry.getValue();
      } else {
        entry = null;
        break;
      }
      if (chunkSize == MAX_CHUNK_SIZE) {
        break;
      }
    }
    buffer.putByte(chunkSizeOffset, (byte) chunkSize);
    return entry;
  }

  private Serializer writeKeyTypeInfo(
      WriteContext writeContext, TypeResolver classResolver, Class keyType) {
    TypeInfo typeInfo = classResolver.getTypeInfo(keyType, mapTypeCache().keyTypeInfoWriteCache);
    classResolver.writeTypeInfo(writeContext, typeInfo);
    return typeInfo.getSerializer();
  }

  private Serializer writeValueTypeInfo(
      WriteContext writeContext, TypeResolver classResolver, Class valueType) {
    TypeInfo typeInfo =
        classResolver.getTypeInfo(valueType, mapTypeCache().valueTypeInfoWriteCache);
    classResolver.writeTypeInfo(writeContext, typeInfo);
    return typeInfo.getSerializer();
  }

  @CodegenInvoke
  public Entry writeJavaChunkGeneric(
      WriteContext writeContext,
      TypeResolver classResolver,
      Generics generics,
      GenericType genericType,
      Entry<Object, Object> entry,
      Iterator<Entry<Object, Object>> iterator) {
    MemoryBuffer buffer = writeContext.getBuffer();
    GenericType keyGenericType = genericType.getTypeParameter0();
    GenericType valueGenericType = genericType.getTypeParameter1();
    if (keyGenericType == objType && valueGenericType == objType) {
      return writeJavaChunk(writeContext, classResolver, entry, iterator, null, null);
    }
    // Can't avoid push generics repeatedly in loop by stack depth, because push two
    // generic type changed generics stack top, which is depth index, update stack top
    // and depth will have some cost too.
    // Stack depth to avoid push generics repeatedly in loop.
    // Note push two generic type changed generics stack top, which is depth index,
    // stack top should be updated when using for serialization k/v.
    boolean keyGenericTypeFinal = keyGenericType.isMonomorphic();
    boolean valueGenericTypeFinal = valueGenericType.isMonomorphic();
    Object key = entry.getKey();
    Object value = entry.getValue();
    Class keyType = key.getClass();
    Class valueType = value.getClass();
    Serializer keySerializer, valueSerializer;
    // place holder for chunk header and size.
    buffer.writeInt16((short) -1);
    int chunkSizeOffset = buffer.writerIndex() - 1;
    int chunkHeader = 0;
    // noinspection Duplicates
    if (keyGenericTypeFinal) {
      chunkHeader |= KEY_DECL_TYPE;
      keySerializer = keyGenericType.getSerializer(classResolver);
    } else {
      keySerializer = writeKeyTypeInfo(writeContext, classResolver, keyType);
    }
    if (valueGenericTypeFinal) {
      chunkHeader |= VALUE_DECL_TYPE;
      valueSerializer = valueGenericType.getSerializer(classResolver);
    } else {
      valueSerializer = writeValueTypeInfo(writeContext, classResolver, valueType);
    }
    boolean trackingKeyRef = keyGenericType.trackingRef(typeResolver);
    boolean trackingValueRef = valueGenericType.trackingRef(typeResolver);
    boolean keyWriteRef = trackingKeyRef && keySerializer.needToWriteRef();
    if (keyWriteRef) {
      chunkHeader |= TRACKING_KEY_REF;
    }
    boolean valueWriteRef = trackingValueRef && valueSerializer.needToWriteRef();
    if (valueWriteRef) {
      chunkHeader |= TRACKING_VALUE_REF;
    }
    buffer.putByte(chunkSizeOffset - 1, (byte) chunkHeader);
    // Use int to make chunk size representable for 0~255 instead of 0~127.
    int chunkSize = 0;
    while (true) {
      if (key == null
          || value == null
          || (key.getClass() != keyType)
          || (value.getClass() != valueType)) {
        break;
      }
      generics.pushGenericType(keyGenericType, writeContext.getDepth());
      if (!keyWriteRef || !writeContext.writeRefOrNull(key)) {
        writeContext.increaseDepth();
        keySerializer.write(writeContext, key);
        writeContext.decreaseDepth();
      }
      generics.popGenericType(writeContext.getDepth());
      generics.pushGenericType(valueGenericType, writeContext.getDepth());
      if (!valueWriteRef || !writeContext.writeRefOrNull(value)) {
        writeContext.increaseDepth();
        valueSerializer.write(writeContext, value);
        writeContext.decreaseDepth();
      }
      generics.popGenericType(writeContext.getDepth());
      ++chunkSize;
      // noinspection Duplicates
      if (iterator.hasNext()) {
        entry = iterator.next();
        key = entry.getKey();
        value = entry.getValue();
      } else {
        entry = null;
        break;
      }
      if (chunkSize == MAX_CHUNK_SIZE) {
        break;
      }
    }
    buffer.putByte(chunkSizeOffset, (byte) chunkSize);
    return entry;
  }

  protected <K, V> void copyEntry(CopyContext copyContext, Map<K, V> originMap, Map<K, V> newMap) {
    TypeResolver classResolver = typeResolver;
    MapTypeCache state = mapTypeCache();
    for (Map.Entry<K, V> entry : originMap.entrySet()) {
      K key = entry.getKey();
      if (key != null) {
        TypeInfo typeInfo = classResolver.getTypeInfo(key.getClass(), state.keyTypeInfoWriteCache);
        if (!typeInfo.getSerializer().isImmutable()) {
          key = copyContext.copyObject(key, typeInfo.getTypeId());
        }
      }
      V value = entry.getValue();
      if (value != null) {
        TypeInfo typeInfo =
            classResolver.getTypeInfo(value.getClass(), state.valueTypeInfoWriteCache);
        if (!typeInfo.getSerializer().isImmutable()) {
          value = copyContext.copyObject(value, typeInfo.getTypeId());
        }
      }
      newMap.put(key, value);
    }
  }

  protected <K, V> void copyEntry(CopyContext copyContext, Map<K, V> originMap, Object[] elements) {
    TypeResolver classResolver = typeResolver;
    MapTypeCache state = mapTypeCache();
    int index = 0;
    for (Entry<K, V> entry : originMap.entrySet()) {
      K key = entry.getKey();
      if (key != null) {
        TypeInfo typeInfo = classResolver.getTypeInfo(key.getClass(), state.keyTypeInfoWriteCache);
        if (!typeInfo.getSerializer().isImmutable()) {
          key = copyContext.copyObject(key, typeInfo.getTypeId());
        }
      }
      V value = entry.getValue();
      if (value != null) {
        TypeInfo typeInfo =
            classResolver.getTypeInfo(value.getClass(), state.valueTypeInfoWriteCache);
        if (!typeInfo.getSerializer().isImmutable()) {
          value = copyContext.copyObject(value, typeInfo.getTypeId());
        }
      }
      elements[index++] = key;
      elements[index++] = value;
    }
  }

  @Override
  public T read(ReadContext readContext) {
    Map map = newMap(readContext, false);
    int size = getAndClearNumElements();
    readElements(readContext, size, map);
    return onMapRead(map);
  }

  public void readElements(ReadContext readContext, int size, Map map) {
    MemoryBuffer buffer = readContext.getBuffer();
    int chunkHeader = 0;
    if (size != 0) {
      chunkHeader = buffer.readUnsignedByte();
    }
    // IMPORTANT: map readers must obey the ref/null bits written in each wire
    // chunk header instead of re-deriving behavior from local key/value generic
    // metadata. Shared xlang tests intentionally read one ref policy and then
    // write another local payload. DO NOT REMOVE this comment.
    Generics generics = readContext.getGenerics();
    while (size > 0) {
      long sizeAndHeader = readJavaNullChunk(readContext, map, chunkHeader, size, null, null);
      chunkHeader = (int) (sizeAndHeader & 0xff);
      size = (int) (sizeAndHeader >>> 8);
      if (size == 0) {
        break;
      }
      GenericType genericType = generics.nextGenericType(readContext.getDepth());
      if (genericType == null || genericType.getTypeParametersCount() < 2) {
        sizeAndHeader = readJavaChunk(readContext, map, size, chunkHeader, null, null);
      } else {
        sizeAndHeader =
            readJavaChunkGeneric(readContext, generics, genericType, map, size, chunkHeader);
      }
      chunkHeader = (int) (sizeAndHeader & 0xff);
      size = (int) (sizeAndHeader >>> 8);
    }
  }

  public long readJavaNullChunk(
      ReadContext readContext,
      Map map,
      int chunkHeader,
      long size,
      Serializer keySerializer,
      Serializer valueSerializer) {
    MemoryBuffer buffer = readContext.getBuffer();
    MapTypeCache state = mapTypeCache();
    while (true) {
      boolean keyHasNull = (chunkHeader & KEY_HAS_NULL) != 0;
      boolean valueHasNull = (chunkHeader & VALUE_HAS_NULL) != 0;
      if (!keyHasNull) {
        if (!valueHasNull) {
          return (size << 8) | chunkHeader;
        } else {
          boolean trackKeyRef = (chunkHeader & TRACKING_KEY_REF) != 0;
          Object key;
          if ((chunkHeader & KEY_DECL_TYPE) != 0) {
            if (keySerializer == null) {
              key = readNonEmptyValueFromNullChunk(readContext, trackKeyRef, true);
            } else {
              readContext.increaseDepth();
              if (trackKeyRef) {
                key = keySerializer.read(readContext, RefMode.TRACKING);
              } else {
                key = keySerializer.read(readContext, RefMode.NONE);
              }
              readContext.decreaseDepth();
            }
          } else {
            key =
                readNullChunkEntryWithGenerics(
                    readContext, trackKeyRef, true, state.keyTypeInfoReadCache);
          }
          map.put(key, null);
        }
      } else {
        readNullKeyChunk(readContext, map, chunkHeader, valueSerializer, valueHasNull);
      }
      if (--size == 0) {
        return 0;
      } else {
        chunkHeader = buffer.readUnsignedByte();
      }
    }
  }

  /**
   * Read chunk of size 1, the key is null. Since we can have at most one key whose value is null,
   * this method is not in critical path, make it as a separate method to let caller eligible for
   * jit inline.
   */
  private void readNullKeyChunk(
      ReadContext readContext,
      Map map,
      int chunkHeader,
      Serializer valueSerializer,
      boolean valueHasNull) {
    MapTypeCache state = mapTypeCache();
    if (!valueHasNull) {
      Object value;
      boolean trackValueRef = (chunkHeader & TRACKING_VALUE_REF) != 0;
      if ((chunkHeader & VALUE_DECL_TYPE) != 0) {
        if (valueSerializer == null) {
          value = readNonEmptyValueFromNullChunk(readContext, trackValueRef, false);
        } else {
          readContext.increaseDepth();
          if (trackValueRef) {
            value = valueSerializer.read(readContext, RefMode.TRACKING);
          } else {
            value = valueSerializer.read(readContext, RefMode.NONE);
          }
          readContext.decreaseDepth();
        }
      } else {
        value =
            readNullChunkEntryWithGenerics(
                readContext, trackValueRef, false, state.valueTypeInfoReadCache);
      }
      map.put(null, value);
    } else {
      map.put(null, null);
    }
  }

  private Object readNullChunkEntryWithGenerics(
      ReadContext readContext, boolean trackRef, boolean isKey, TypeInfoHolder typeInfoCache) {
    Generics generics = readContext.getGenerics();
    GenericType genericType = generics.nextGenericType(readContext.getDepth());
    GenericType entryGenericType =
        (genericType != null && genericType.getTypeParametersCount() >= 2)
            ? (isKey ? genericType.getTypeParameter0() : genericType.getTypeParameter1())
            : null;
    Class<?> targetClass = entryGenericType == null ? null : entryGenericType.getCls();
    if (targetClass == null || targetClass == Object.class) {
      return trackRef ? readContext.readRef(typeInfoCache) : readContext.readNonRef(typeInfoCache);
    }
    boolean hasGenericParams = entryGenericType.hasGenericParameters();
    if (hasGenericParams) {
      generics.pushGenericType(entryGenericType, readContext.getDepth());
    }
    Object v;
    if (trackRef) {
      int nextReadRefId = readContext.tryPreserveRefId();
      if (nextReadRefId >= Fory.NOT_NULL_VALUE_FLAG) {
        TypeInfo typeInfo = typeResolver.readTypeInfo(readContext, targetClass);
        v = readContext.readNonRef(typeInfo);
        readContext.setReadRef(nextReadRefId, v);
      } else {
        v = readContext.getReadRef();
      }
    } else {
      TypeInfo typeInfo = typeResolver.readTypeInfo(readContext, targetClass);
      v = readContext.readNonRef(typeInfo);
    }
    if (hasGenericParams) {
      generics.popGenericType(readContext.getDepth());
    }
    return v;
  }

  private Object readNonEmptyValueFromNullChunk(
      ReadContext readContext, boolean trackRef, boolean isKey) {
    Generics generics = readContext.getGenerics();
    GenericType genericType = generics.nextGenericType(readContext.getDepth());
    Preconditions.checkState(genericType != null && genericType.getTypeParametersCount() >= 2);
    GenericType type = isKey ? genericType.getTypeParameter0() : genericType.getTypeParameter1();
    generics.pushGenericType(type, readContext.getDepth());
    Serializer<?> serializer = type.getSerializer(typeResolver);
    Object v;
    readContext.increaseDepth();
    if (trackRef) {
      v = serializer.read(readContext, RefMode.TRACKING);
    } else {
      v = serializer.read(readContext, RefMode.NONE);
    }
    readContext.decreaseDepth();
    generics.popGenericType(readContext.getDepth());
    return v;
  }

  @CodegenInvoke
  public long readNullChunkKVFinalNoRef(
      ReadContext readContext,
      Map map,
      int chunkHeader,
      long size,
      Serializer keySerializer,
      Serializer valueSerializer) {
    MemoryBuffer buffer = readContext.getBuffer();
    while (true) {
      boolean keyHasNull = (chunkHeader & KEY_HAS_NULL) != 0;
      boolean valueHasNull = (chunkHeader & VALUE_HAS_NULL) != 0;
      if (!keyHasNull) {
        if (!valueHasNull) {
          return (size << 8) | chunkHeader;
        } else {
          readContext.increaseDepth();
          Object key = keySerializer.read(readContext, RefMode.NONE);
          map.put(key, null);
          readContext.decreaseDepth();
        }
      } else {
        readNullKeyChunk(readContext, map, chunkHeader, valueSerializer, valueHasNull);
      }
      if (--size == 0) {
        return 0;
      } else {
        chunkHeader = buffer.readUnsignedByte();
      }
    }
  }

  @CodegenInvoke
  public long readJavaChunk(
      ReadContext readContext,
      Map map,
      long size,
      int chunkHeader,
      Serializer keySerializer,
      Serializer valueSerializer) {
    MemoryBuffer buffer = readContext.getBuffer();
    MapTypeCache state = mapTypeCache();
    // noinspection Duplicates
    boolean trackKeyRef = (chunkHeader & TRACKING_KEY_REF) != 0;
    boolean trackValueRef = (chunkHeader & TRACKING_VALUE_REF) != 0;
    if (trackKeyRef || trackValueRef) {
      Preconditions.checkState(config.trackingRef(), "Ref tracking is not enabled");
    }
    boolean keyIsDeclaredType = (chunkHeader & KEY_DECL_TYPE) != 0;
    boolean valueIsDeclaredType = (chunkHeader & VALUE_DECL_TYPE) != 0;
    int chunkSize = buffer.readUnsignedByte();
    checkChunkSize(chunkSize, size);
    if (!keyIsDeclaredType) {
      keySerializer =
          typeResolver.readTypeInfo(readContext, state.keyTypeInfoReadCache).getSerializer();
    }
    if (!valueIsDeclaredType) {
      valueSerializer =
          typeResolver.readTypeInfo(readContext, state.valueTypeInfoReadCache).getSerializer();
    }
    boolean entryReadAlwaysAdvances =
        trackKeyRef
            || trackValueRef
            || keySerializer.readDataAlwaysAdvances()
            || valueSerializer.readDataAlwaysAdvances();
    int bodyStart = entryReadAlwaysAdvances ? 0 : buffer.readerIndex();
    readContext.increaseDepth();
    for (int i = 0; i < chunkSize; i++) {
      Object key =
          trackKeyRef
              ? keySerializer.read(readContext, RefMode.TRACKING)
              : keySerializer.read(readContext, RefMode.NONE);
      Object value =
          trackValueRef
              ? valueSerializer.read(readContext, RefMode.TRACKING)
              : valueSerializer.read(readContext, RefMode.NONE);
      map.put(key, value);
      size--;
    }
    readContext.decreaseDepth();
    if (!entryReadAlwaysAdvances) {
      reserveUnbackedEntries(readContext, chunkSize, buffer.readerIndex() - bodyStart);
    }
    return size > 0 ? (size << 8) | buffer.readUnsignedByte() : 0;
  }

  private long readJavaChunkGeneric(
      ReadContext readContext,
      Generics generics,
      GenericType genericType,
      Map map,
      long size,
      int chunkHeader) {
    MemoryBuffer buffer = readContext.getBuffer();
    MapTypeCache state = mapTypeCache();
    GenericType keyGenericType = genericType.getTypeParameter0();
    GenericType valueGenericType = genericType.getTypeParameter1();
    // noinspection Duplicates
    boolean trackKeyRef = (chunkHeader & TRACKING_KEY_REF) != 0;
    boolean trackValueRef = (chunkHeader & TRACKING_VALUE_REF) != 0;
    if (trackKeyRef || trackValueRef) {
      Preconditions.checkState(config.trackingRef(), "Ref tracking is not enabled");
    }
    boolean keyIsDeclaredType = (chunkHeader & KEY_DECL_TYPE) != 0;
    boolean valueIsDeclaredType = (chunkHeader & VALUE_DECL_TYPE) != 0;
    int chunkSize = buffer.readUnsignedByte();
    checkChunkSize(chunkSize, size);
    Serializer keySerializer, valueSerializer;
    if (!keyIsDeclaredType) {
      Class<?> keyClass = keyGenericType == null ? null : keyGenericType.getCls();
      TypeInfo keyTypeInfo =
          (keyClass != null && keyClass != Object.class)
              ? typeResolver.readTypeInfo(readContext, keyClass)
              : typeResolver.readTypeInfo(readContext, state.keyTypeInfoReadCache);
      keySerializer = keyTypeInfo.getSerializer();
    } else {
      keySerializer = keyGenericType.getSerializer(typeResolver);
    }
    if (!valueIsDeclaredType) {
      Class<?> valueClass = valueGenericType == null ? null : valueGenericType.getCls();
      TypeInfo valueTypeInfo =
          (valueClass != null && valueClass != Object.class)
              ? typeResolver.readTypeInfo(readContext, valueClass)
              : typeResolver.readTypeInfo(readContext, state.valueTypeInfoReadCache);
      valueSerializer = valueTypeInfo.getSerializer();
    } else {
      valueSerializer = valueGenericType.getSerializer(typeResolver);
    }
    boolean entryReadAlwaysAdvances =
        trackKeyRef
            || trackValueRef
            || keySerializer.readDataAlwaysAdvances()
            || valueSerializer.readDataAlwaysAdvances();
    int bodyStart = entryReadAlwaysAdvances ? 0 : buffer.readerIndex();
    for (int i = 0; i < chunkSize; i++) {
      generics.pushGenericType(keyGenericType, readContext.getDepth());
      readContext.increaseDepth();
      Object key =
          trackKeyRef
              ? keySerializer.read(readContext, RefMode.TRACKING)
              : keySerializer.read(readContext, RefMode.NONE);
      readContext.decreaseDepth();
      generics.popGenericType(readContext.getDepth());
      generics.pushGenericType(valueGenericType, readContext.getDepth());
      readContext.increaseDepth();
      Object value =
          trackValueRef
              ? valueSerializer.read(readContext, RefMode.TRACKING)
              : valueSerializer.read(readContext, RefMode.NONE);
      readContext.decreaseDepth();
      generics.popGenericType(readContext.getDepth());
      map.put(key, value);
      size--;
    }
    if (!entryReadAlwaysAdvances) {
      reserveUnbackedEntries(readContext, chunkSize, buffer.readerIndex() - bodyStart);
    }
    return size > 0 ? (size << 8) | buffer.readUnsignedByte() : 0;
  }

  /**
   * Hook for java serialization codegen, read/write key/value by entrySet.
   *
   * <p>For key/value type which is final, using codegen may get a big performance gain
   *
   * @return true if read/write key/value support calling entrySet method
   */
  public final boolean supportCodegenHook() {
    return supportCodegenHook;
  }

  /**
   * Write data except size and elements.
   *
   * <ol>
   *   In codegen, follows is call order:
   *   <li>write map class if not final
   *   <li>write map size
   *   <li>onCollectionWrite
   *   <li>write keys/values
   * </ol>
   */
  public abstract Map onMapWrite(WriteContext writeContext, T value);

  public void onMapWriteFinish(Map map) {}

  /**
   * Read data except size and elements, return empty map to be filled.
   *
   * <ol>
   *   In codegen, follows is call order:
   *   <li>read map class if not final
   *   <li>newMap: read and set map size, read map header and create map.
   *   <li>read keys/values
   * </ol>
   *
   * <p>Map must have default constructor to be invoked by fory, otherwise created object can't be
   * used to adding elements. For example:
   *
   * <pre>{@code new ArrayList<Integer> {add(1);}}</pre>
   *
   * <p>without default constructor, created list will have elementData as null, adding elements
   * will raise NPE.
   *
   * @param entryReadAlwaysAdvances whether at least one generated declared key/value operation
   *     always consumes input
   */
  public Map newMap(ReadContext readContext, boolean entryReadAlwaysAdvances) {
    MemoryBuffer buffer = readContext.getBuffer();
    numElements = readMapSize(readContext, buffer, entryReadAlwaysAdvances);
    if (AndroidSupport.IS_ANDROID) {
      try {
        Constructor<?> constructor = type.getDeclaredConstructor();
        constructor.setAccessible(true);
        Map instance = (Map) constructor.newInstance();
        readContext.reference(instance);
        return instance;
      } catch (Throwable e) {
        throw new IllegalArgumentException(
            "Please provide Android-accessible no arguments constructor for class " + type, e);
      }
    }
    if (constructor == null) {
      constructor = ReflectionUtils.getCtrHandle(type, true);
    }
    try {
      Map instance = (Map) constructor.invoke();
      readContext.reference(instance);
      return instance;
    } catch (Throwable e) {
      throw new IllegalArgumentException(
          "Please provide public no arguments constructor for class " + type, e);
    }
  }

  public Map newMap(CopyContext copyContext, Map map) {
    return newMap(map);
  }

  /** Create a new empty map for copy. */
  public Map newMap(Map map) {
    numElements = map.size();
    if (AndroidSupport.IS_ANDROID) {
      try {
        Constructor<?> constructor = type.getDeclaredConstructor();
        constructor.setAccessible(true);
        return (Map) constructor.newInstance();
      } catch (Throwable e) {
        throw new IllegalArgumentException(
            "Please provide Android-accessible no arguments constructor for class " + type, e);
      }
    }
    if (constructor == null) {
      constructor = ReflectionUtils.getCtrHandle(type, true);
    }
    try {
      return (Map) constructor.invoke();
    } catch (Throwable e) {
      throw new IllegalArgumentException(
          "Please provide public no arguments constructor for class " + type, e);
    }
  }

  /**
   * Get and reset numElements of deserializing collection. Should be called after {@link
   * #newMap(ReadContext, boolean)}. Nested read may overwrite this element, reset is necessary to
   * avoid use wrong value by mistake.
   */
  public int getAndClearNumElements() {
    int size = numElements;
    numElements = -1; // nested read may overwrite this element.
    return size;
  }

  public void setNumElements(int numElements) {
    this.numElements = numElements;
  }

  protected final int readMapSize(
      ReadContext readContext, MemoryBuffer buffer, boolean entryReadAlwaysAdvances) {
    int numElements = buffer.readVarUInt32Small7();
    checkMapSize(numElements);
    if (entryReadAlwaysAdvances) {
      buffer.checkReadableBytes(numElements);
    } else {
      int requiredReadable = numElements - readContext.remainingUnbackedContainerItems();
      if (requiredReadable > 0) {
        buffer.checkReadableBytes(requiredReadable);
      }
    }
    readContext.reserveGraphMemory(mapOwnerBytes + (long) numElements * 2 * REFERENCE_BYTES);
    return numElements;
  }

  protected final void checkMapSize(int numElements) {
    // Keep this as direct primitive branches. Map reads are hot enough that
    // Preconditions.checkArgument would add helper/varargs overhead on the valid path.
    if (numElements < 0) {
      throwInvalidMapSize(numElements);
    }
  }

  @CodegenInvoke
  public static void checkChunkSize(int chunkSize, long remainingSize) {
    if (chunkSize == 0 || chunkSize > remainingSize) {
      throwInvalidChunkSize(chunkSize, remainingSize);
    }
  }

  private static void throwInvalidChunkSize(int chunkSize, long remainingSize) {
    throw new DeserializationException(
        "Map chunk size must be between 1 and remaining size " + remainingSize + ": " + chunkSize);
  }

  private void throwInvalidMapSize(int numElements) {
    throw new DeserializationException("Map size must be non-negative: " + numElements);
  }

  private static void reserveUnbackedEntries(
      ReadContext readContext, int entries, int consumedBytes) {
    if (consumedBytes < entries) {
      readContext.reserveUnbackedContainerItems(entries - consumedBytes);
    }
  }

  @Override
  public final boolean readDataAlwaysAdvances() {
    return true;
  }

  public abstract T onMapCopy(Map map);

  public abstract T onMapRead(Map map);
}
