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

package org.apache.fory.resolver;

import static org.apache.fory.meta.Encoders.PACKAGE_DECODER;
import static org.apache.fory.meta.Encoders.TYPE_NAME_DECODER;
import static org.apache.fory.serializer.CodegenSerializer.loadCodegenSerializer;
import static org.apache.fory.serializer.CodegenSerializer.supportCodegenForJavaSerialization;
import static org.apache.fory.type.TypeUtils.OBJECT_TYPE;
import static org.apache.fory.type.Types.INVALID_USER_TYPE_ID;
import static org.apache.fory.type.Types.isUserTypeRegisteredById;

import java.io.Externalizable;
import java.io.IOException;
import java.io.Serializable;
import java.lang.invoke.SerializedLambda;
import java.math.BigDecimal;
import java.math.BigInteger;
import java.nio.ByteBuffer;
import java.nio.charset.Charset;
import java.time.Duration;
import java.time.Instant;
import java.time.LocalDate;
import java.time.LocalDateTime;
import java.time.ZoneId;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Calendar;
import java.util.Collection;
import java.util.Collections;
import java.util.Comparator;
import java.util.Date;
import java.util.EnumSet;
import java.util.HashMap;
import java.util.HashSet;
import java.util.IdentityHashMap;
import java.util.LinkedHashMap;
import java.util.LinkedList;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Objects;
import java.util.Optional;
import java.util.OptionalInt;
import java.util.TimeZone;
import java.util.TreeMap;
import java.util.TreeSet;
import java.util.concurrent.ArrayBlockingQueue;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.LinkedBlockingQueue;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicLong;
import java.util.concurrent.atomic.AtomicReference;
import java.util.function.Supplier;
import javax.annotation.concurrent.NotThreadSafe;
import org.apache.fory.ForyCopyable;
import org.apache.fory.annotation.CodegenInvoke;
import org.apache.fory.annotation.Internal;
import org.apache.fory.builder.CodecUtils;
import org.apache.fory.builder.JITContext;
import org.apache.fory.collection.BFloat16List;
import org.apache.fory.collection.BoolList;
import org.apache.fory.collection.Float16List;
import org.apache.fory.collection.Float32List;
import org.apache.fory.collection.Float64List;
import org.apache.fory.collection.Int16List;
import org.apache.fory.collection.Int32List;
import org.apache.fory.collection.Int64List;
import org.apache.fory.collection.Int8List;
import org.apache.fory.collection.ObjectMap;
import org.apache.fory.collection.Tuple2;
import org.apache.fory.collection.UInt16List;
import org.apache.fory.collection.UInt32List;
import org.apache.fory.collection.UInt64List;
import org.apache.fory.collection.UInt8List;
import org.apache.fory.config.Config;
import org.apache.fory.context.MetaStringReader;
import org.apache.fory.context.MetaStringWriter;
import org.apache.fory.context.ReadContext;
import org.apache.fory.context.WriteContext;
import org.apache.fory.exception.InsecureException;
import org.apache.fory.logging.Logger;
import org.apache.fory.logging.LoggerFactory;
import org.apache.fory.memory.ByteBufferUtil;
import org.apache.fory.memory.MemoryBuffer;
import org.apache.fory.meta.ClassSpec;
import org.apache.fory.meta.EncodedMetaString;
import org.apache.fory.meta.Encoders;
import org.apache.fory.meta.NativeTypeDefEncoder;
import org.apache.fory.meta.TypeDef;
import org.apache.fory.meta.TypeExtMeta;
import org.apache.fory.platform.AndroidSupport;
import org.apache.fory.platform.GraalvmSupport;
import org.apache.fory.reflect.ReflectionUtils;
import org.apache.fory.serializer.ArraySerializers;
import org.apache.fory.serializer.BufferSerializers;
import org.apache.fory.serializer.CodegenSerializer.LazyInitBeanSerializer;
import org.apache.fory.serializer.CompatibleSerializer;
import org.apache.fory.serializer.CopyOnlyObjectSerializer;
import org.apache.fory.serializer.EnumSerializer;
import org.apache.fory.serializer.ExceptionSerializers;
import org.apache.fory.serializer.ExternalizableSerializer;
import org.apache.fory.serializer.ForyCopyableSerializer;
import org.apache.fory.serializer.JavaSerializer;
import org.apache.fory.serializer.JdkProxySerializer;
import org.apache.fory.serializer.LambdaSerializer;
import org.apache.fory.serializer.LocaleSerializer;
import org.apache.fory.serializer.NoneSerializer;
import org.apache.fory.serializer.ObjectSerializer;
import org.apache.fory.serializer.OptionalSerializers;
import org.apache.fory.serializer.PrimitiveArraySerializers;
import org.apache.fory.serializer.PrimitiveSerializers;
import org.apache.fory.serializer.ReplaceResolveSerializer;
import org.apache.fory.serializer.SerializedLambdaSerializer;
import org.apache.fory.serializer.Serializer;
import org.apache.fory.serializer.Serializers;
import org.apache.fory.serializer.Shareable;
import org.apache.fory.serializer.SqlTimeSerializers;
import org.apache.fory.serializer.TimeSerializers;
import org.apache.fory.serializer.UnknownClass;
import org.apache.fory.serializer.UnknownClass.UnknownEmptyStruct;
import org.apache.fory.serializer.UnknownClass.UnknownStruct;
import org.apache.fory.serializer.UnknownClassSerializers;
import org.apache.fory.serializer.UnsignedSerializers;
import org.apache.fory.serializer.collection.ChildContainerSerializers;
import org.apache.fory.serializer.collection.CollectionLikeSerializer;
import org.apache.fory.serializer.collection.CollectionSerializer;
import org.apache.fory.serializer.collection.CollectionSerializers;
import org.apache.fory.serializer.collection.GuavaCollectionSerializers;
import org.apache.fory.serializer.collection.ImmutableCollectionSerializers;
import org.apache.fory.serializer.collection.MapLikeSerializer;
import org.apache.fory.serializer.collection.MapSerializer;
import org.apache.fory.serializer.collection.MapSerializers;
import org.apache.fory.serializer.collection.PrimitiveListSerializers;
import org.apache.fory.serializer.collection.SubListSerializers;
import org.apache.fory.serializer.collection.SynchronizedSerializers;
import org.apache.fory.serializer.collection.UnmodifiableSerializers;
import org.apache.fory.serializer.scala.SingletonCollectionSerializer;
import org.apache.fory.serializer.scala.SingletonMapSerializer;
import org.apache.fory.serializer.scala.SingletonObjectSerializer;
import org.apache.fory.serializer.shim.ProtobufDispatcher;
import org.apache.fory.serializer.shim.ShimDispatcher;
import org.apache.fory.type.BFloat16;
import org.apache.fory.type.BFloat16Array;
import org.apache.fory.type.Descriptor;
import org.apache.fory.type.DescriptorGrouper;
import org.apache.fory.type.Float16;
import org.apache.fory.type.Float16Array;
import org.apache.fory.type.GenericType;
import org.apache.fory.type.ScalaTypes;
import org.apache.fory.type.TypeAnnotationUtils;
import org.apache.fory.type.TypeUtils;
import org.apache.fory.type.Types;
import org.apache.fory.type.union.Union;
import org.apache.fory.type.unsigned.UInt16;
import org.apache.fory.type.unsigned.UInt32;
import org.apache.fory.type.unsigned.UInt64;
import org.apache.fory.type.unsigned.UInt8;
import org.apache.fory.util.ExceptionUtils;
import org.apache.fory.util.Preconditions;
import org.apache.fory.util.StringUtils;
import org.apache.fory.util.function.Functions;
import org.apache.fory.util.record.RecordUtils;

/**
 * Class registry for types of serializing objects, responsible for reading/writing types, setting
 * up relations between serializer and types.
 *
 * <h2>Class ID Space</h2>
 *
 * <p>Fory separates internal IDs (built-in types) from user IDs by storing the internal type tag
 * (ENUM/STRUCT/EXT) in {@code typeId} and keeping the user-registered ID in {@code userTypeId}.
 * User IDs start from 0.
 *
 * <h2>Registration Methods</h2>
 *
 * <ul>
 *   <li>{@link #register(Class)} - Auto-assigns the next available user ID
 *   <li>{@link #register(Class, long)} - Registers with a user-specified ID (0-based)
 *   <li>{@link #register(Class, String, String)} - Registers with namespace and type name
 * </ul>
 *
 * @see #register(Class)
 * @see #register(Class, long)
 */
@NotThreadSafe
@SuppressWarnings({"rawtypes", "unchecked"})
public class ClassResolver extends TypeResolver {
  private static final Logger LOG = LoggerFactory.getLogger(ClassResolver.class);

  public static final int NATIVE_START_ID = Types.BOUND;
  // reserved 5 small internal type ids for future use
  private static final int INTERNAL_TYPE_START_ID = NATIVE_START_ID + 5;
  public static final int VOID_ID = INTERNAL_TYPE_START_ID;
  public static final int CHAR_ID = INTERNAL_TYPE_START_ID + 1;
  // Note: following pre-defined class id should be continuous, since they may be used based range.
  public static final int PRIMITIVE_VOID_ID = INTERNAL_TYPE_START_ID + 2;
  public static final int PRIMITIVE_BOOL_ID = INTERNAL_TYPE_START_ID + 3;
  public static final int PRIMITIVE_INT8_ID = INTERNAL_TYPE_START_ID + 4;
  public static final int PRIMITIVE_CHAR_ID = INTERNAL_TYPE_START_ID + 5;
  public static final int PRIMITIVE_INT16_ID = INTERNAL_TYPE_START_ID + 6;
  public static final int PRIMITIVE_INT32_ID = INTERNAL_TYPE_START_ID + 7;
  public static final int PRIMITIVE_FLOAT32_ID = INTERNAL_TYPE_START_ID + 8;
  public static final int PRIMITIVE_INT64_ID = INTERNAL_TYPE_START_ID + 9;
  public static final int PRIMITIVE_FLOAT64_ID = INTERNAL_TYPE_START_ID + 10;
  public static final int PRIMITIVE_BOOLEAN_ARRAY_ID = INTERNAL_TYPE_START_ID + 11;
  public static final int PRIMITIVE_BYTE_ARRAY_ID = INTERNAL_TYPE_START_ID + 12;
  public static final int PRIMITIVE_CHAR_ARRAY_ID = INTERNAL_TYPE_START_ID + 13;
  public static final int PRIMITIVE_SHORT_ARRAY_ID = INTERNAL_TYPE_START_ID + 14;
  public static final int PRIMITIVE_INT_ARRAY_ID = INTERNAL_TYPE_START_ID + 15;
  public static final int PRIMITIVE_FLOAT_ARRAY_ID = INTERNAL_TYPE_START_ID + 16;
  public static final int PRIMITIVE_LONG_ARRAY_ID = INTERNAL_TYPE_START_ID + 17;
  public static final int PRIMITIVE_DOUBLE_ARRAY_ID = INTERNAL_TYPE_START_ID + 18;
  public static final int STRING_ARRAY_ID = INTERNAL_TYPE_START_ID + 19;
  public static final int OBJECT_ARRAY_ID = INTERNAL_TYPE_START_ID + 20;
  public static final int ARRAYLIST_ID = INTERNAL_TYPE_START_ID + 21;
  public static final int HASHMAP_ID = INTERNAL_TYPE_START_ID + 22;
  public static final int HASHSET_ID = INTERNAL_TYPE_START_ID + 23;
  public static final int CLASS_ID = INTERNAL_TYPE_START_ID + 24;
  public static final int EMPTY_OBJECT_ID = INTERNAL_TYPE_START_ID + 25;
  public static final short LAMBDA_STUB_ID = INTERNAL_TYPE_START_ID + 26;
  public static final short JDK_PROXY_STUB_ID = INTERNAL_TYPE_START_ID + 27;
  public static final short REPLACE_STUB_ID = INTERNAL_TYPE_START_ID + 28;
  public static final int NONEXISTENT_META_SHARED_ID = REPLACE_STUB_ID + 1;

  private final TypeInfo[] typeInfoCache;
  // Every deserialization for unregistered class will query it, performance is important.
  private final ObjectMap<TypeNameBytes, TypeInfo> compositeNameBytes2TypeInfo =
      new ObjectMap<>(16, foryMapLoadFactor);
  private final ShimDispatcher shimDispatcher;

  public ClassResolver(
      Config config,
      ClassLoader classLoader,
      SharedRegistry sharedRegistry,
      JITContext jitContext) {
    super(config, classLoader, sharedRegistry, jitContext);
    typeInfoCache = new TypeInfo[config.maxDepth() + TYPE_INFO_CACHE_DEPTH_SLACK];
    clearTypeInfoCache();
    extRegistry.classIdGenerator = NONEXISTENT_META_SHARED_ID + 1;
    shimDispatcher = new ShimDispatcher(this);
    _addGraalvmClassRegistry(config.getConfigHash(), this);
  }

  private void clearTypeInfoCache() {
    Arrays.fill(typeInfoCache, NIL_TYPE_INFO);
  }

  @Override
  public void initialize() {
    extRegistry.objectGenericType = buildGenericType(OBJECT_TYPE);
    registerInternal(LambdaSerializer.ReplaceStub.class, LAMBDA_STUB_ID);
    registerInternal(JdkProxySerializer.ReplaceStub.class, JDK_PROXY_STUB_ID);
    registerInternal(ReplaceResolveSerializer.ReplaceStub.class, REPLACE_STUB_ID);
    registerInternal(void.class, PRIMITIVE_VOID_ID);
    registerInternal(boolean.class, PRIMITIVE_BOOL_ID);
    registerInternal(byte.class, PRIMITIVE_INT8_ID);
    registerInternal(char.class, PRIMITIVE_CHAR_ID);
    registerInternal(short.class, PRIMITIVE_INT16_ID);
    registerInternal(int.class, PRIMITIVE_INT32_ID);
    registerInternal(float.class, PRIMITIVE_FLOAT32_ID);
    registerInternal(long.class, PRIMITIVE_INT64_ID);
    registerInternal(double.class, PRIMITIVE_FLOAT64_ID);
    registerInternal(Void.class, VOID_ID);
    registerInternal(Boolean.class, Types.BOOL);
    registerInternal(Byte.class, Types.INT8);
    registerInternal(Character.class, CHAR_ID);
    registerInternal(Short.class, Types.INT16);
    registerInternal(Integer.class, Types.INT32);
    registerInternal(Float.class, Types.FLOAT32);
    registerInternal(Long.class, Types.INT64);
    registerInternal(Double.class, Types.FLOAT64);
    registerInternal(Float16.class, Types.FLOAT16);
    registerInternal(BFloat16.class, Types.BFLOAT16);
    registerInternal(String.class, Types.STRING);
    registerInternal(UInt8.class, Types.UINT8);
    registerInternal(UInt16.class, Types.UINT16);
    registerInternal(UInt32.class, Types.UINT32);
    registerInternal(UInt64.class, Types.UINT64);
    registerInternal(boolean[].class, PRIMITIVE_BOOLEAN_ARRAY_ID);
    registerInternal(byte[].class, PRIMITIVE_BYTE_ARRAY_ID);
    registerInternal(char[].class, PRIMITIVE_CHAR_ARRAY_ID);
    registerInternal(short[].class, PRIMITIVE_SHORT_ARRAY_ID);
    registerInternal(int[].class, PRIMITIVE_INT_ARRAY_ID);
    registerInternal(float[].class, PRIMITIVE_FLOAT_ARRAY_ID);
    registerInternal(long[].class, PRIMITIVE_LONG_ARRAY_ID);
    registerInternal(double[].class, PRIMITIVE_DOUBLE_ARRAY_ID);
    registerInternal(Float16[].class);
    registerInternal(BFloat16[].class);
    registerInternal(Float16Array.class);
    registerInternal(BFloat16Array.class);
    registerInternal(String[].class, STRING_ARRAY_ID);
    registerInternal(Object[].class, OBJECT_ARRAY_ID);
    registerInternal(BoolList.class, Types.BOOL_ARRAY);
    registerInternal(Int8List.class, Types.INT8_ARRAY);
    registerInternal(Int16List.class, Types.INT16_ARRAY);
    registerInternal(Int32List.class, Types.INT32_ARRAY);
    registerInternal(Int64List.class, Types.INT64_ARRAY);
    registerInternal(UInt8List.class, Types.UINT8_ARRAY);
    registerInternal(UInt16List.class, Types.UINT16_ARRAY);
    registerInternal(UInt32List.class, Types.UINT32_ARRAY);
    registerInternal(UInt64List.class, Types.UINT64_ARRAY);
    registerInternal(Float32List.class, Types.FLOAT32_ARRAY);
    registerInternal(Float64List.class, Types.FLOAT64_ARRAY);
    registerInternal(Float16List.class, Types.FLOAT16_ARRAY);
    registerInternal(BFloat16List.class, Types.BFLOAT16_ARRAY);
    registerInternal(ArrayList.class, ARRAYLIST_ID);
    registerInternal(HashMap.class, HASHMAP_ID);
    registerInternal(HashSet.class, HASHSET_ID);
    registerInternal(Class.class, CLASS_ID);
    registerInternal(Object.class, EMPTY_OBJECT_ID);
    registerCommonUsedClasses();
    registerDefaultClasses();
    addDefaultSerializers();
    shimDispatcher.initialize();
    if (GraalvmSupport.isGraalBuildTime()) {
      classInfoMap.forEach(
          (cls, classInfo) -> {
            if (classInfo.serializer != null) {
              extRegistry.registeredTypeInfos.add(classInfo);
            }
          });
    }
  }

  private void addDefaultSerializers() {
    Config config = this.config;
    // primitive types will be boxed.
    addDefaultSerializer(void.class, new NoneSerializer(config, void.class));
    addDefaultSerializer(String.class, new org.apache.fory.serializer.StringSerializer(config));
    PrimitiveSerializers.registerDefaultSerializers(this);
    UnsignedSerializers.registerDefaultSerializers(this);
    Serializers.registerDefaultSerializers(this);
    PrimitiveArraySerializers.registerDefaultSerializers(this);
    ArraySerializers.registerDefaultSerializers(this);
    PrimitiveListSerializers.registerDefaultSerializers(this);
    TimeSerializers.registerDefaultSerializers(this);
    if (SqlTimeSerializers.isSqlModuleAvailable()) {
      SqlTimeSerializers.registerDefaultSerializers(this);
    } else {
      reserveInternalTypeIds(SqlTimeSerializers.getNumReservedTypeIds());
    }
    OptionalSerializers.registerDefaultSerializers(this);
    CollectionSerializers.registerDefaultSerializers(this);
    MapSerializers.registerDefaultSerializers(this);
    addDefaultSerializer(
        StackTraceElement[].class,
        new ArraySerializers.ObjectArraySerializer(this, StackTraceElement[].class));
    addDefaultSerializer(Locale.class, new LocaleSerializer(config));
    addDefaultSerializer(
        SerializedLambda.class, new SerializedLambdaSerializer(this, SerializedLambda.class));
    addDefaultSerializer(
        LambdaSerializer.ReplaceStub.class,
        new LambdaSerializer(this, LambdaSerializer.ReplaceStub.class));
    addDefaultSerializer(
        JdkProxySerializer.ReplaceStub.class,
        new JdkProxySerializer(this, JdkProxySerializer.ReplaceStub.class));
    addDefaultSerializer(
        ReplaceResolveSerializer.ReplaceStub.class,
        new ReplaceResolveSerializer(this, ReplaceResolveSerializer.ReplaceStub.class));
    SynchronizedSerializers.registerSerializers(this);
    UnmodifiableSerializers.registerSerializers(this);
    ImmutableCollectionSerializers.registerSerializers(this);
    SubListSerializers.registerSerializers(this, true);
    if (config.registerGuavaTypes()) {
      if (GuavaCollectionSerializers.isGuavaAvailable()) {
        GuavaCollectionSerializers.registerDefaultSerializers(this);
      } else {
        reserveInternalTypeIds(GuavaCollectionSerializers.getNumReservedTypeIds());
      }
    }
    if (metaContextShareEnabled) {
      registerInternal(UnknownStruct.class, NONEXISTENT_META_SHARED_ID);
      registerInternalSerializer(
          UnknownStruct.class, new UnknownClassSerializers.UnknownStructSerializer(this, null));
    } else if (config.deserializeUnknownClass()) {
      registerInternal(UnknownEmptyStruct.class);
    }
    registerUnionTypes();
  }

  private void registerUnionTypes() {
    Class<?>[] unionClasses =
        new Class<?>[] {
          org.apache.fory.type.union.Union.class,
          org.apache.fory.type.union.Union2.class,
          org.apache.fory.type.union.Union3.class,
          org.apache.fory.type.union.Union4.class,
          org.apache.fory.type.union.Union5.class,
          org.apache.fory.type.union.Union6.class
        };
    for (Class<?> cls : unionClasses) {
      @SuppressWarnings("unchecked")
      Class<? extends org.apache.fory.type.union.Union> unionCls =
          (Class<? extends org.apache.fory.type.union.Union>) cls;
      org.apache.fory.serializer.UnionSerializer serializer =
          new org.apache.fory.serializer.UnionSerializer(this, unionCls);
      TypeInfo typeInfo =
          new TypeInfo(
              cls,
              null,
              null,
              serializer,
              Types.UNION,
              INVALID_USER_TYPE_ID,
              Types.IDENTITY_UNBOUND);
      classInfoMap.put(cls, typeInfo);
    }
    putInternalTypeInfo(Types.UNION, classInfoMap.get(org.apache.fory.type.union.Union.class));
  }

  private void addDefaultSerializer(Class type, Serializer serializer) {
    registerInternalSerializer(type, serializer);
    registerInternal(type);
  }

  private void reserveInternalTypeIds(int numTypeIds) {
    Preconditions.checkArgument(numTypeIds >= 0, "numTypeIds must be non-negative");
    for (int i = 0; i < numTypeIds; i++) {
      Preconditions.checkArgument(
          extRegistry.classIdGenerator < INTERNAL_NATIVE_ID_LIMIT,
          "Internal type id overflow: %s",
          extRegistry.classIdGenerator);
      while (extRegistry.classIdGenerator < typeIdToTypeInfo.length
          && typeIdToTypeInfo[extRegistry.classIdGenerator] != null) {
        extRegistry.classIdGenerator++;
      }
      Preconditions.checkArgument(
          extRegistry.classIdGenerator < INTERNAL_NATIVE_ID_LIMIT,
          "Internal type id overflow: %s",
          extRegistry.classIdGenerator);
      extRegistry.classIdGenerator++;
    }
  }

  /** Register common class ahead to get smaller class id for serialization. */
  private void registerCommonUsedClasses() {
    registerInternal(LinkedList.class, TreeSet.class);
    registerInternal(LinkedHashMap.class, TreeMap.class);
    registerInternal(Date.class, LocalDateTime.class, Instant.class);
    registerInternal(BigInteger.class, BigDecimal.class);
    registerInternal(Optional.class, OptionalInt.class);
    registerInternal(Boolean[].class, Byte[].class, Short[].class, Character[].class);
    registerInternal(Integer[].class, Float[].class, Long[].class, Double[].class);
  }

  private void registerDefaultClasses() {
    registerInternal(ByteBufferUtil.HEAP_BYTE_BUFFER_CLASS);
    registerInternal(ByteBufferUtil.DIRECT_BYTE_BUFFER_CLASS);
    registerInternal(Comparator.naturalOrder().getClass());
    registerInternal(Comparator.reverseOrder().getClass());
    registerInternal(ConcurrentHashMap.class);
    registerInternal(ArrayBlockingQueue.class);
    registerInternal(LinkedBlockingQueue.class);
    registerInternal(AtomicBoolean.class);
    registerInternal(AtomicInteger.class);
    registerInternal(AtomicLong.class);
    registerInternal(AtomicReference.class);
    registerInternal(EnumSet.allOf(TimeUnit.class).getClass());
    registerInternal(EnumSet.of(TimeUnit.SECONDS).getClass());
    registerInternal(SerializedLambda.class);
    registerInternal(
        Throwable.class,
        StackTraceElement.class,
        StackTraceElement[].class,
        Exception.class,
        RuntimeException.class);
    registerInternal(NullPointerException.class);
    registerInternal(IOException.class);
    registerInternal(IllegalArgumentException.class);
    registerInternal(IllegalStateException.class);
    registerInternal(IndexOutOfBoundsException.class, ArrayIndexOutOfBoundsException.class);
  }

  /**
   * Registers a class with an auto-assigned user ID.
   *
   * <p>The ID is automatically assigned starting from 0 in the user ID space. Each call assigns the
   * next available ID. If the class is already registered, this method does nothing.
   *
   * <p>Example:
   *
   * <pre>{@code
   * fory.register(MyClass.class);      // Gets user ID 0
   * fory.register(AnotherClass.class); // Gets user ID 1
   * }</pre>
   *
   * @param cls the class to register
   */
  @Override
  public void register(Class<?> cls) {
    if (!extRegistry.registeredClassIdMap.containsKey(cls)) {
      while (containsUserTypeId(extRegistry.userIdGenerator)) {
        extRegistry.userIdGenerator++;
      }
      register(cls, extRegistry.userIdGenerator);
    }
  }

  /**
   * Registers a class by its fully qualified name with an auto-assigned user ID.
   *
   * @param className the fully qualified class name
   * @see #register(Class)
   */
  @Override
  public void register(String className) {
    register(loadClassFromLoader(className));
  }

  /**
   * Registers a class by its fully qualified name with a specified user ID.
   *
   * @param className the fully qualified class name
   * @param classId the user ID to assign (0-based, in user ID space)
   * @see #register(Class, long)
   */
  @Override
  public void register(String className, long classId) {
    register(loadClassFromLoader(className), classId);
  }

  /**
   * Registers a class with a user-specified ID.
   *
   * <p>The ID is in the user ID space, starting from 0. The class will store the internal type tag
   * (STRUCT/ENUM/EXT/UNION) in {@code typeId} and the provided value in {@code userTypeId}.
   *
   * @param cls the class to register
   * @param id the user ID to assign (0-based, range [0, 0xfffffffe], 0xffffffff reserved)
   * @throws IllegalArgumentException if the ID is out of valid range or already in use
   */
  @Override
  public void register(Class<?> cls, long id) {
    registerUserImpl(cls, toUserTypeId(id));
  }

  /**
   * Register class with specified namespace and name. If a simpler namespace or type name is
   * registered, the serialized class will have smaller payload size. In many cases, it type name
   * has no conflict, namespace can be left as empty.
   */
  @Override
  public void register(Class<?> cls, String namespace, String name) {
    checkRegisterAllowed();
    Preconditions.checkArgument(!Functions.isLambda(cls));
    Preconditions.checkArgument(!ReflectionUtils.isJdkProxy(cls));
    Preconditions.checkArgument(!cls.isArray());
    Preconditions.checkArgument(
        !name.isEmpty() && !name.contains("."),
        "Type name must be non-empty and must not contain `.` when namespace is provided");
    String fullname = name;
    if (namespace == null) {
      namespace = "";
    }
    if (!StringUtils.isBlank(namespace)) {
      fullname = namespace + "." + name;
    }
    checkRegistration(cls, -1, fullname, false);
    EncodedMetaString nsBytes = sharedRegistry.getPackageEncodedMetaString(namespace);
    EncodedMetaString nameBytes = sharedRegistry.getTypeNameEncodedMetaString(name);
    TypeInfo existingInfo = classInfoMap.get(cls);
    // Serializer registration may precede name registration; do not discard that explicit choice.
    Serializer<?> serializer = existingInfo == null ? null : existingInfo.serializer;
    int typeId = buildNamedTypeId(cls, serializer);
    TypeInfo typeInfo =
        new TypeInfo(
            cls,
            nsBytes,
            nameBytes,
            serializer,
            typeId,
            INVALID_USER_TYPE_ID,
            Types.IDENTITY_BY_NAME);
    if (serializer != null) {
      typeInfo.setSerializer(this, serializer);
    }
    classInfoMap.put(cls, typeInfo);
    compositeNameBytes2TypeInfo.put(new TypeNameBytes(nsBytes, nameBytes), typeInfo);
    extRegistry.registeredClasses.put(fullname, cls);
    registerGraalvmClass(cls);
  }

  @Override
  public void registerUnion(Class<?> cls, long userId, Serializer<?> serializer) {
    checkRegisterAllowed();
    int checkedUserId = toUserTypeId(userId);
    Preconditions.checkNotNull(serializer);
    checkRegistration(cls, checkedUserId, cls.getName(), false);
    extRegistry.registeredClassIdMap.put(cls, checkedUserId);
    int typeId = Types.TYPED_UNION;
    TypeInfo typeInfo = classInfoMap.get(cls);
    if (typeInfo == null) {
      typeInfo = new TypeInfo(this, cls, serializer, typeId, checkedUserId);
    } else {
      typeInfo = typeInfo.copy(typeId, checkedUserId);
      typeInfo.setSerializer(this, serializer);
    }
    updateTypeInfo(cls, typeInfo);
    extRegistry.registeredClasses.put(cls.getName(), cls);
    registerGraalvmClass(cls);
  }

  @Override
  public void registerUnion(Class<?> cls, String namespace, String name, Serializer<?> serializer) {
    checkRegisterAllowed();
    Preconditions.checkNotNull(serializer);
    Preconditions.checkArgument(!Functions.isLambda(cls));
    Preconditions.checkArgument(!ReflectionUtils.isJdkProxy(cls));
    Preconditions.checkArgument(!cls.isArray());
    Preconditions.checkArgument(
        !name.isEmpty() && !name.contains("."),
        "Type name must be non-empty and must not contain `.` when namespace is provided");
    String fullname = name;
    if (namespace == null) {
      namespace = "";
    }
    if (!StringUtils.isBlank(namespace)) {
      fullname = namespace + "." + name;
    }
    checkRegistration(cls, -1, fullname, false);
    EncodedMetaString nsBytes = sharedRegistry.getPackageEncodedMetaString(namespace);
    EncodedMetaString nameBytes = sharedRegistry.getTypeNameEncodedMetaString(name);
    int typeId = Types.NAMED_UNION;
    TypeInfo typeInfo = new TypeInfo(cls, nsBytes, nameBytes, serializer, typeId, -1);
    typeInfo.setSerializer(this, serializer);
    classInfoMap.put(cls, typeInfo);
    compositeNameBytes2TypeInfo.put(new TypeNameBytes(nsBytes, nameBytes), typeInfo);
    extRegistry.registeredClasses.put(fullname, cls);
    registerGraalvmClass(cls);
  }

  @Override
  public void registerEnum(Class<?> cls, long userId, Serializer<?> serializer) {
    checkRegisterAllowed();
    int checkedUserId = toUserTypeId(userId);
    Preconditions.checkNotNull(serializer);
    checkRegistration(cls, checkedUserId, cls.getName(), false);
    extRegistry.registeredClassIdMap.put(cls, checkedUserId);
    TypeInfo typeInfo = classInfoMap.get(cls);
    if (typeInfo == null) {
      typeInfo = new TypeInfo(this, cls, serializer, Types.TYPED_ENUM, checkedUserId);
    } else {
      typeInfo = typeInfo.copy(Types.TYPED_ENUM, checkedUserId);
      typeInfo.setSerializer(this, serializer);
    }
    updateTypeInfo(cls, typeInfo);
    extRegistry.registeredClasses.put(cls.getName(), cls);
    registerGraalvmClass(cls);
  }

  @Override
  public void registerEnum(Class<?> cls, String namespace, String name, Serializer<?> serializer) {
    checkRegisterAllowed();
    Preconditions.checkNotNull(serializer);
    Preconditions.checkArgument(!Functions.isLambda(cls));
    Preconditions.checkArgument(!ReflectionUtils.isJdkProxy(cls));
    Preconditions.checkArgument(!cls.isArray());
    Preconditions.checkArgument(
        !name.isEmpty() && !name.contains("."),
        "Type name must be non-empty and must not contain `.` when namespace is provided");
    String fullname = name;
    if (namespace == null) {
      namespace = "";
    }
    if (!StringUtils.isBlank(namespace)) {
      fullname = namespace + "." + name;
    }
    checkRegistration(cls, -1, fullname, false);
    EncodedMetaString nsBytes = sharedRegistry.getPackageEncodedMetaString(namespace);
    EncodedMetaString nameBytes = sharedRegistry.getTypeNameEncodedMetaString(name);
    TypeInfo typeInfo = new TypeInfo(cls, nsBytes, nameBytes, serializer, Types.NAMED_ENUM, -1);
    typeInfo.setSerializer(this, serializer);
    classInfoMap.put(cls, typeInfo);
    compositeNameBytes2TypeInfo.put(new TypeNameBytes(nsBytes, nameBytes), typeInfo);
    extRegistry.registeredClasses.put(fullname, cls);
    registerGraalvmClass(cls);
  }

  /**
   * Registers multiple classes for internal use with auto-assigned internal IDs.
   *
   * <p><b>Internal API</b>: This method is for Fory's internal use only. Users should use {@link
   * #register(Class)} instead.
   *
   * @param classes the classes to register
   */
  public void registerInternal(Class<?>... classes) {
    for (Class<?> cls : classes) {
      registerInternal(cls);
    }
  }

  /**
   * Registers a class for internal use with an auto-assigned internal ID.
   *
   * <p><b>Internal API</b>: This method is for Fory's internal use only. Users should use {@link
   * #register(Class)} instead. Internal IDs are in the range [0, 255].
   *
   * @param cls the class to register
   */
  public void registerInternal(Class<?> cls) {
    if (!extRegistry.registeredClassIdMap.containsKey(cls)) {
      Preconditions.checkArgument(
          extRegistry.classIdGenerator < INTERNAL_NATIVE_ID_LIMIT,
          "Internal type id overflow: %s",
          extRegistry.classIdGenerator);
      while (extRegistry.classIdGenerator < typeIdToTypeInfo.length
          && typeIdToTypeInfo[extRegistry.classIdGenerator] != null) {
        extRegistry.classIdGenerator++;
      }
      Preconditions.checkArgument(
          extRegistry.classIdGenerator < INTERNAL_NATIVE_ID_LIMIT,
          "Internal type id overflow: %s",
          extRegistry.classIdGenerator);
      registerInternal(cls, extRegistry.classIdGenerator);
    }
  }

  /**
   * Registers a class for internal use with a specified internal ID.
   *
   * <p><b>Internal API</b>: This method is for Fory's internal use only. Users should use {@link
   * #register(Class, long)} instead.
   *
   * <p>Internal IDs are reserved for Fory's built-in types and must be in the range [0, 255].
   *
   * @param cls the class to register
   * @param classId the internal ID, must be in range [0, 255]
   * @throws IllegalArgumentException if the ID is out of range or already in use
   */
  public void registerInternal(Class<?> cls, int classId) {
    Preconditions.checkArgument(classId >= 0 && classId < INTERNAL_NATIVE_ID_LIMIT);
    registerInternalImpl(cls, classId);
  }

  private void registerInternalImpl(Class<?> cls, int typeId) {
    checkRegisterAllowed();
    Preconditions.checkArgument(typeId >= 0 && typeId < INTERNAL_NATIVE_ID_LIMIT);
    checkRegistration(cls, typeId, cls.getName(), true);
    extRegistry.registeredClassIdMap.put(cls, typeId);
    TypeInfo typeInfo = classInfoMap.get(cls);
    if (typeInfo != null) {
      typeInfo = typeInfo.copy(typeId, INVALID_USER_TYPE_ID);
    } else {
      typeInfo = new TypeInfo(this, cls, null, typeId, INVALID_USER_TYPE_ID);
    }
    updateTypeInfo(cls, typeInfo);
    extRegistry.registeredClasses.put(cls.getName(), cls);
    registerGraalvmClass(cls);
  }

  private void registerUserImpl(Class<?> cls, int userId) {
    checkRegisterAllowed();
    Preconditions.checkArgument(userId != -1, "User type id 0xffffffff is reserved");
    checkRegistration(cls, userId, cls.getName(), false);
    extRegistry.registeredClassIdMap.put(cls, userId);
    TypeInfo typeInfo = classInfoMap.get(cls);
    // Serializer registration may precede ID registration; it also determines the registered kind.
    int typeId = buildUserTypeId(cls, typeInfo == null ? null : typeInfo.serializer);
    if (typeInfo != null) {
      typeInfo = typeInfo.copy(typeId, userId);
    } else {
      typeInfo = new TypeInfo(this, cls, null, typeId, userId);
    }
    updateTypeInfo(cls, typeInfo);
    extRegistry.registeredClasses.put(cls.getName(), cls);
    registerGraalvmClass(cls);
  }

  private int buildUserTypeId(Class<?> cls, Serializer<?> serializer) {
    if (cls.isEnum()) {
      return Types.TYPED_ENUM;
    } else if (Union.class.isAssignableFrom(cls)) {
      return Types.TYPED_UNION;
    } else if (serializer != null && !isStructSerializer(serializer)) {
      return Types.TYPED_EXT;
    } else if (serializer == null && usesNonStructTypeDef(cls)) {
      // Registered TypeInfo may be created before the natural serializer is materialized. Keep
      // TypeDef classification stable for classes that are known to use non-struct serializers.
      return Types.TYPED_EXT;
    } else {
      return useStructEvolution(cls, metaContextShareEnabled)
          ? Types.COMPATIBLE_STRUCT
          : Types.TYPED_STRUCT;
    }
  }

  @Override
  protected int buildNamedTypeId(Class<?> cls, Serializer<?> serializer) {
    if (!cls.isEnum()) {
      if (serializer instanceof ReplaceResolveSerializer) {
        return REPLACE_STUB_ID;
      }
      if (serializer == null && useReplaceResolveSerializer(cls)) {
        return Types.NAMED_EXT;
      }
    }
    return super.buildNamedTypeId(cls, serializer);
  }

  @Override
  protected int buildUnregisteredTypeId(Class<?> cls, Serializer<?> serializer) {
    if (!isUnboundMode(cls)) {
      return buildNamedTypeId(cls, serializer);
    }
    if (!cls.isEnum()) {
      if (serializer instanceof ReplaceResolveSerializer) {
        return REPLACE_STUB_ID;
      }
      if (serializer == null && useReplaceResolveSerializer(cls)) {
        return Types.EXT;
      }
    }
    return buildUnboundTypeId(cls, serializer);
  }

  private void checkRegistration(Class<?> cls, int classId, String name, boolean internal) {
    if (extRegistry.registeredClassIdMap.containsKey(cls)) {
      throw new IllegalArgumentException(
          String.format(
              "Class %s already registered with id %s.",
              cls, extRegistry.registeredClassIdMap.get(cls)));
    }
    if (classId != -1) {
      if (internal) {
        if (classId < typeIdToTypeInfo.length && typeIdToTypeInfo[classId] != null) {
          throw new IllegalArgumentException(
              String.format(
                  "Class %s with id %s has been registered, registering class %s with same id are"
                      + " not allowed.",
                  typeIdToTypeInfo[classId].getType(), classId, cls.getName()));
        }
      } else {
        TypeInfo existingInfo = userTypeIdToTypeInfo.get(classId);
        if (existingInfo != null) {
          throw new IllegalArgumentException(
              String.format(
                  "Class %s with id %s has been registered, registering class %s with same id are"
                      + " not allowed.",
                  existingInfo.getType(), classId, cls.getName()));
        }
      }
    }
    Class<?> registeredClass = extRegistry.registeredClasses.get(name);
    String registeredName = extRegistry.registeredClasses.inverse().get(cls);
    TypeInfo existingInfo = classInfoMap.get(cls);
    // registerSerializer already trusts this class and publishes its Java name. A later ID or
    // custom-name registration merges into that same class instead of conflicting with it.
    boolean serializerRegistered =
        existingInfo != null
            && existingInfo.type == cls
            && existingInfo.serializer != null
            && extRegistry.registeredClassIdMap.get(cls) == null
            && cls.getName().equals(registeredName);
    if ((registeredClass != null || registeredName != null)
        && (!serializerRegistered || (registeredClass != null && registeredClass != cls))) {
      throw new IllegalArgumentException(
          String.format(
              "Class %s with name %s has been registered, registering class %s with same name are"
                  + " not allowed.",
              registeredClass, name, cls));
    }
  }

  private boolean isInternalRegisteredClassId(Class<?> cls, int classId) {
    if (classId < 0 || classId >= typeIdToTypeInfo.length) {
      return false;
    }
    TypeInfo typeInfo = typeIdToTypeInfo[classId];
    return typeInfo != null && typeInfo.type == cls;
  }

  @Override
  public boolean isRegistered(Class<?> cls) {
    return extRegistry.registeredClassIdMap.get(cls) != null
        || extRegistry.registeredClasses.inverse().get(cls) != null;
  }

  public boolean isRegisteredByName(String name) {
    return extRegistry.registeredClasses.get(name) != null;
  }

  @Override
  public boolean isRegisteredByName(Class<?> cls) {
    return extRegistry.registeredClasses.inverse().get(cls) != null;
  }

  public String getRegisteredName(Class<?> cls) {
    return extRegistry.registeredClasses.inverse().get(cls);
  }

  public Tuple2<String, String> getRegisteredNameTuple(Class<?> cls) {
    String name = extRegistry.registeredClasses.inverse().get(cls);
    Preconditions.checkNotNull(name);
    int index = name.lastIndexOf(".");
    if (index != -1) {
      return Tuple2.of(name.substring(0, index), name.substring(index + 1));
    } else {
      return Tuple2.of("", name);
    }
  }

  @Override
  public boolean isRegisteredById(Class<?> cls) {
    return extRegistry.registeredClassIdMap.get(cls) != null;
  }

  public Integer getRegisteredClassId(Class<?> cls) {
    return extRegistry.registeredClassIdMap.get(cls);
  }

  public Class<?> getRegisteredClass(short id) {
    if (id < typeIdToTypeInfo.length) {
      TypeInfo typeInfo = typeIdToTypeInfo[id];
      if (typeInfo != null) {
        return typeInfo.type;
      }
    }
    return null;
  }

  public Class<?> getRegisteredClass(String className) {
    return extRegistry.registeredClasses.get(className);
  }

  public Class<?> getRegisteredClassByTypeId(int typeId) {
    TypeInfo typeInfo = getRegisteredTypeInfoByTypeId(typeId, -1);
    return typeInfo == null ? null : typeInfo.type;
  }

  public Class<?> getRegisteredClassByTypeId(int typeId, int userTypeId) {
    TypeInfo typeInfo = getRegisteredTypeInfoByTypeId(typeId, userTypeId);
    return typeInfo == null ? null : typeInfo.type;
  }

  public TypeInfo getRegisteredTypeInfoByTypeId(int typeId, int userTypeId) {
    if (Types.isNamedType(typeId) || Types.isUnboundType(typeId)) {
      return null;
    }
    if (isUserTypeRegisteredById(typeId)) {
      if (userTypeId == -1) {
        return null;
      }
      TypeInfo typeInfo = userTypeIdToTypeInfo.get(userTypeId);
      if (typeInfo == null) {
        return null;
      }
      if (typeInfo.typeId != typeId) {
        return null;
      }
      return typeInfo;
    }
    if (typeId < 0 || typeId >= typeIdToTypeInfo.length) {
      return null;
    }
    return typeIdToTypeInfo[typeId];
  }

  public List<Class<?>> getRegisteredClasses() {
    List<Class<?>> classes = new ArrayList<>(extRegistry.registeredClassIdMap.size());
    extRegistry.registeredClassIdMap.forEach((cls, id) -> classes.add(cls));
    return classes;
  }

  public String getTypeAlias(Class<?> cls) {
    Integer id = extRegistry.registeredClassIdMap.get(cls);
    if (id != null) {
      return Integer.toUnsignedString(id);
    }
    String name = extRegistry.registeredClasses.inverse().get(cls);
    if (name != null) {
      return name;
    }
    return cls.getName();
  }

  /**
   * Compute the typeId used in TypeDef without forcing serializer creation. This avoids recursive
   * serializer construction while building class metadata.
   */
  public int getTypeIdForTypeDef(Class<?> cls) {
    TypeInfo typeInfo = classInfoMap.get(cls);
    if (typeInfo != null) {
      return typeInfo.typeId;
    }
    Integer classId = extRegistry.registeredClassIdMap.get(cls);
    if (classId != null) {
      typeInfo = classInfoMap.get(cls);
      if (typeInfo == null) {
        typeInfo = getTypeInfo(cls);
      }
      return typeInfo.typeId;
    }
    boolean unbound = isUnboundMode(cls);
    int typeId =
        usesNonStructTypeDef(cls)
            ? (unbound ? Types.EXT : Types.NAMED_EXT)
            : buildUnregisteredTypeId(cls, null);
    if (unbound) {
      typeInfo =
          new TypeInfo(cls, null, null, null, typeId, INVALID_USER_TYPE_ID, Types.IDENTITY_UNBOUND);
    } else {
      typeInfo =
          new TypeInfo(this, cls, null, typeId, INVALID_USER_TYPE_ID, Types.IDENTITY_BY_NAME);
    }
    classInfoMap.put(cls, typeInfo);
    if (!unbound
        && !config.requireClassRegistration()
        && checkType(cls.getName())
        && typeInfo.namespace != null
        && typeInfo.typeName != null) {
      compositeNameBytes2TypeInfo.put(
          new TypeNameBytes(typeInfo.namespace, typeInfo.typeName), typeInfo);
    }
    return typeId;
  }

  public int getTypeDefRootTypeId(Class<?> cls, boolean hasFieldMetadata) {
    if (hasFieldMetadata) {
      // Preserve the normal TypeInfo/name cache so locally generated or dynamically registered
      // classes can be resolved when the TypeDef is decoded by the same resolver.
      int typeId = getTypeIdForTypeDef(cls);
      if (usesNonStructTypeDef(cls)) {
        // Field metadata does not make collection/map/custom-serializer classes struct-owned.
        // Their natural serializers may delegate field IO internally, but the TypeDef root kind
        // must still resolve to the non-struct serializer family on the reader.
        return normalizeTypeDefRootTypeId(cls, typeId);
      }
      return getFieldMetadataTypeIdForTypeDef(cls);
    }
    TypeInfo typeInfo = classInfoMap.get(cls);
    if (typeInfo != null) {
      return normalizeTypeDefRootTypeId(cls, typeInfo.typeId);
    }
    Integer classId = extRegistry.registeredClassIdMap.get(cls);
    if (classId != null) {
      typeInfo = classInfoMap.get(cls);
      if (typeInfo == null) {
        typeInfo = getTypeInfo(cls);
      }
      return normalizeTypeDefRootTypeId(cls, typeInfo.typeId);
    }
    boolean unbound = isUnboundMode(cls);
    return usesNonStructTypeDef(cls)
        ? (unbound ? Types.EXT : Types.NAMED_EXT)
        : buildUnregisteredTypeId(cls, null);
  }

  private int getFieldMetadataTypeIdForTypeDef(Class<?> cls) {
    Integer classId = extRegistry.registeredClassIdMap.get(cls);
    if (classId != null && !isInternalRegisteredClassId(cls, classId)) {
      return buildUserTypeId(cls, null);
    }
    if (!isUnboundMode(cls)) {
      return super.buildNamedTypeId(cls, null);
    }
    return super.buildUnboundTypeId(cls, null);
  }

  private int normalizeTypeDefRootTypeId(Class<?> cls, int typeId) {
    if (usesNonStructTypeDef(cls)) {
      // Placeholder TypeInfo can be created before the natural serializer is installed.
      // The TypeDef root kind must still select the non-struct serializer family.
      if (Types.isExtType(typeId)) {
        return typeId;
      }
      return isUnboundMode(cls) ? Types.EXT : Types.NAMED_EXT;
    }
    if (isSupportedTypeDefTypeId(typeId)) {
      return typeId;
    }
    return buildUnregisteredTypeId(cls, null);
  }

  private static boolean isSupportedTypeDefTypeId(int typeId) {
    return Types.isUserDefinedType(typeId);
  }

  private boolean usesNonStructTypeDef(Class<?> cls) {
    return !cls.isEnum()
        && (cls.isArray()
            || isCollection(cls)
            || isMap(cls)
            || Externalizable.class.isAssignableFrom(cls)
            || requireJavaSerialization(cls)
            || useReplaceResolveSerializer(cls)
            || Functions.isLambda(cls)
            || (ScalaTypes.SCALA_AVAILABLE && ReflectionUtils.isScalaSingletonObject(cls))
            || Calendar.class.isAssignableFrom(cls)
            || ZoneId.class.isAssignableFrom(cls)
            || TimeZone.class.isAssignableFrom(cls)
            || ByteBuffer.class.isAssignableFrom(cls));
  }

  /**
   * Compute the user type id used in TypeDef without forcing serializer creation. Returns -1 when
   * the class isn't registered by numeric id.
   */
  public int getUserTypeIdForTypeDef(Class<?> cls) {
    TypeInfo typeInfo = classInfoMap.get(cls);
    if (typeInfo != null) {
      return typeInfo.userTypeId;
    }
    Integer classId = extRegistry.registeredClassIdMap.get(cls);
    if (classId != null && !isInternalRegisteredClassId(cls, classId)) {
      return classId;
    }
    return -1;
  }

  @Override
  public boolean isMonomorphic(Descriptor descriptor) {
    if (descriptor.hasForyField()) {
      switch (descriptor.getMorphic()) {
        case TRUE:
          return false;
        case FALSE:
          return true;
        default:
          return isMonomorphic(descriptor.getRawType());
      }
    }
    return isMonomorphic(descriptor.getRawType());
  }

  /**
   * Mark non-inner registered final types as non-final to write class def for those types. Note if
   * a class is registered but not an inner class with inner serializer, it will still be taken as
   * non-final to write class def, so that it can be deserialized by the peer still.
   */
  @Override
  public boolean isMonomorphic(Class<?> clz) {
    if (TypeUtils.isPrimitiveListClass(clz)) {
      return true;
    }
    if (config.isMetaShareEnabled()) {
      // can't create final map/collection type using TypeUtils.mapOf(TypeToken<K>,
      // TypeToken<V>)
      if (!ReflectionUtils.isMonomorphic(clz)) {
        return false;
      }
      if (clz.isArray()) {
        Class<?> component = TypeUtils.getArrayComponent(clz);
        return isMonomorphic(component);
      }
      // Union types (Union2~6) are final classes, treat them as monomorphic
      // so they don't need to read/write type info
      if (Union.class.isAssignableFrom(clz)) {
        return true;
      }
      // if internal registered and final, then taken as morphic
      return (isInternalRegistered(clz) || clz.isEnum());
    }
    return ReflectionUtils.isMonomorphic(clz);
  }

  public boolean isBuildIn(Descriptor descriptor) {
    Class<?> rawType = descriptor.getRawType();
    if (TypeUtils.isPrimitiveListClass(rawType)) {
      return !TypeAnnotationUtils.usesCollectionProtocolForPrimitiveList(
          descriptor.getTypeAnnotation(), rawType);
    }
    int typeId = getDescriptorSortTypeId(descriptor);
    return typeId != Types.UNKNOWN
        && !Types.isUserDefinedType(typeId)
        && typeId != Types.LIST
        && typeId != Types.SET
        && typeId != Types.MAP;
  }

  @Override
  public boolean usesPrimitiveFieldOrdering(Descriptor descriptor) {
    if (super.usesPrimitiveFieldOrdering(descriptor)) {
      return true;
    }
    int typeId = Types.getDescriptorTypeId(this, descriptor);
    return typeId == Types.FLOAT16 || typeId == Types.BFLOAT16;
  }

  @Override
  public boolean isCollectionDescriptor(Descriptor descriptor) {
    Class<?> rawType = descriptor.getRawType();
    if (TypeUtils.isPrimitiveListClass(rawType)) {
      return !TypeAnnotationUtils.isArrayType(descriptor);
    }
    return super.isCollectionDescriptor(descriptor);
  }

  public boolean isInternalRegistered(int classId) {
    if (Types.isUserDefinedType((byte) classId)) {
      return false;
    }
    return classId > 0 && classId < typeIdToTypeInfo.length && typeIdToTypeInfo[classId] != null;
  }

  /** Returns true if <code>cls</code> is fory inner registered class. */
  public boolean isInternalRegistered(Class<?> cls) {
    TypeInfo typeInfo = classInfoMap.get(cls);
    return typeInfo != null && isInternalRegistered(typeInfo.typeId);
  }

  /**
   * Return true if the class has jdk `writeReplace`/`readResolve` method defined, which we need to
   * use {@link ReplaceResolveSerializer}.
   */
  public static boolean useReplaceResolveSerializer(Class<?> clz) {
    // FIXME class with `writeReplace` method defined should be Serializable,
    //  but hessian ignores this check and many existing system are using hessian.
    return (JavaSerializer.getWriteReplaceMethod(clz) != null)
        || JavaSerializer.getReadResolveMethod(clz) != null;
  }

  /**
   * Return true if a class satisfy following requirements.
   * <li>implements {@link Serializable}
   * <li>is not an {@link Enum}
   * <li>is not an array
   * <li>Doesn't have {@code readResolve}/{@code writePlace} method
   * <li>has {@code readObject}/{@code writeObject} method, but doesn't implements {@link
   *     Externalizable}
   * <li/>
   */
  public static boolean requireJavaSerialization(Class<?> clz) {
    if (clz.isEnum() || clz.isArray()) {
      return false;
    }
    if (ReflectionUtils.isDynamicGeneratedCLass(clz)) {
      // use corresponding serializer.
      return false;
    }
    if (!Serializable.class.isAssignableFrom(clz)) {
      return false;
    }
    if (useReplaceResolveSerializer(clz)) {
      return false;
    }
    if (Externalizable.class.isAssignableFrom(clz)) {
      return false;
    } else {
      // `AnnotationInvocationHandler#readObject` may invoke `toString` of object, which may be
      // risky.
      // For example, JsonObject#toString may invoke `getter`.
      // Use fory serialization to avoid this.
      if ("sun.reflect.annotation.AnnotationInvocationHandler".equals(clz.getName())) {
        return false;
      }
      return JavaSerializer.getReadRefMethod(clz) != null
          || JavaSerializer.getWriteObjectMethod(clz) != null;
    }
  }

  /**
   * Register a Serializer.
   *
   * @param type class needed to be serialized/deserialized
   * @param serializerClass serializer class can be created with {@link Serializers#newSerializer}
   * @param <T> type of class
   */
  public <T> void registerSerializer(Class<T> type, Class<? extends Serializer> serializerClass) {
    checkRegisterAllowed();
    checkSerializerRegistration(type, serializerClass);
    registerSerializerImpl(type, Serializers.newSerializer(this, type, serializerClass));
  }

  @Override
  public void registerSerializer(Class<?> type, Serializer<?> serializer) {
    checkRegisterAllowed();
    checkSerializerRegistration(type, serializer.getClass());
    registerSerializerImpl(type, serializer);
  }

  /**
   * If a serializer exists before, it will be replaced by new serializer.
   *
   * @param type class needed to be serialized/deserialized
   * @param serializer serializer for object of {@code type}
   */
  @Override
  public void registerInternalSerializer(Class<?> type, Serializer<?> serializer) {
    Integer classId = extRegistry.registeredClassIdMap.get(type);
    if (classId != null && !isInternalRegisteredClassId(type, classId)) {
      throw new IllegalArgumentException(
          String.format(
              "Class %s is not registered with an internal id (< %d).",
              type, INTERNAL_NATIVE_ID_LIMIT));
    }
    if (classId != null) {
      Preconditions.checkArgument(
          classId >= 0 && classId < INTERNAL_NATIVE_ID_LIMIT,
          "Internal type id overflow: %s",
          classId);
    }
    if (classId == null) {
      registerInternal(type);
    }
    // Internal serializers are owned by the resolver path, not by their runtime package name.
    // Android/R8 may obfuscate Fory packages, so package text is not a stable internal marker.
    registerSerializerImpl(type, serializer);
  }

  private void registerSerializerImpl(Class<?> type, Serializer<?> serializer) {
    checkRegisterAllowed();
    // Serializer registration trusts the Java name, but must not replace an existing custom name.
    if (extRegistry.registeredClasses.inverse().get(type) == null) {
      extRegistry.registeredClasses.put(type.getName(), type);
    }
    TypeInfo existingTypeInfo = classInfoMap.get(type);
    boolean localOverride = existingTypeInfo != null && existingTypeInfo.serializer != null;
    boolean shareable = serializer instanceof Shareable;
    if (shareable && !localOverride) {
      serializer = sharedRegistry.cacheRegisteredSerializer(type, serializer);
    }
    addSerializer(type, serializer);
    TypeInfo typeInfo = classInfoMap.get(type);
    if (shareable && !localOverride) {
      TypeInfo sharedTypeInfo = sharedRegistry.cacheRegisteredTypeInfo(type, typeInfo);
      if (sharedTypeInfo != typeInfo) {
        typeInfo = sharedTypeInfo;
        updateTypeInfo(type, typeInfo);
        clearTypeInfoCache();
      }
    }
    if (typeInfo.namespace != null && typeInfo.typeName != null) {
      compositeNameBytes2TypeInfo.put(
          new TypeNameBytes(typeInfo.namespace, typeInfo.typeName), typeInfo);
    }
    // in order to support custom serializer for abstract or interface.
    if (!type.isPrimitive() && (ReflectionUtils.isAbstract(type) || type.isInterface())) {
      extRegistry.abstractTypeInfo.put(type, typeInfo);
      extRegistry.registeredTypeInfos.add(typeInfo);
    }
  }

  private void checkSerializerRegistration(Class<?> type, Class<?> serializerClass) {
    boolean replaceResolveSerializer =
        ReplaceResolveSerializer.class.isAssignableFrom(serializerClass)
            && useReplaceResolveSerializer(type);
    if (isCollection(type) || Collection.class.isAssignableFrom(type)) {
      if (!CollectionLikeSerializer.class.isAssignableFrom(serializerClass)
          && !replaceResolveSerializer) {
        throw new IllegalArgumentException(
            String.format(
                "Serializer %s is not supported for collection type %s. Use %s instead.",
                serializerClass.getName(),
                type.getName(),
                CollectionSerializers.JDKCompatibleCollectionSerializer.class.getName()));
      }
    }
    if (isMap(type) || Map.class.isAssignableFrom(type)) {
      if (!MapLikeSerializer.class.isAssignableFrom(serializerClass) && !replaceResolveSerializer) {
        throw new IllegalArgumentException(
            String.format(
                "Serializer %s is not supported for map type %s. Use %s instead.",
                serializerClass.getName(),
                type.getName(),
                MapSerializers.JDKCompatibleMapSerializer.class.getName()));
      }
    }
  }

  /**
   * Set the serializer for <code>cls</code>, overwrite serializer if exists. Note if class info is
   * already related with a class, this method should try to reuse that class info, otherwise jit
   * callback to update serializer won't take effect in some cases since it can't change that
   * classinfo.
   */
  @Override
  public <T> void setSerializer(Class<T> cls, Serializer<T> serializer) {
    addSerializer(cls, serializer);
  }

  /**
   * Set serializer to avoid circular error when there is a serializer query for fields by {@link
   * #readSharedClassMeta} and {@link #getSerializer(Class)} which access current creating
   * serializer. This method is used to avoid overwriting existing serializer for class when
   * creating a data serializer for serialization of parts fields of a class.
   */
  @Override
  public <T> void setSerializerIfAbsent(Class<T> cls, Serializer<T> serializer) {
    Serializer<T> s = getSerializer(cls, false);
    if (s == null) {
      setSerializer(cls, serializer);
    }
  }

  /** Clear serializer associated with <code>cls</code> if not null. */
  public void clearSerializer(Class<?> cls) {
    TypeInfo typeInfo = classInfoMap.get(cls);
    if (typeInfo != null) {
      typeInfo.setSerializer(this, null);
    }
  }

  /** Add serializer for specified class. */
  public void addSerializer(Class<?> type, Serializer<?> serializer) {
    Preconditions.checkNotNull(serializer);
    TypeInfo typeInfo;
    Integer classId = extRegistry.registeredClassIdMap.get(type);
    boolean registered = classId != null;
    if (registered) {
      int id = classId;
      boolean internal = isInternalRegisteredClassId(type, id);
      int typeId = internal ? id : buildUserTypeId(type, serializer);
      typeInfo = classInfoMap.get(type);
      if (typeInfo == null) {
        typeInfo =
            new TypeInfo(
                this,
                type,
                null,
                typeId,
                internal ? INVALID_USER_TYPE_ID : id,
                Types.IDENTITY_BY_ID);
      } else {
        typeInfo =
            typeInfo.copy(typeId, internal ? INVALID_USER_TYPE_ID : id, Types.IDENTITY_BY_ID);
      }
      updateTypeInfo(type, typeInfo);
    } else {
      boolean unbound = isUnboundMode(type);
      int typeId = buildUnregisteredTypeId(type, serializer);
      byte identityKind = unbound ? Types.IDENTITY_UNBOUND : Types.IDENTITY_BY_NAME;
      typeInfo = classInfoMap.get(type);
      if (typeInfo == null) {
        if (unbound) {
          typeInfo =
              new TypeInfo(
                  type, null, null, null, typeId, INVALID_USER_TYPE_ID, Types.IDENTITY_UNBOUND);
        } else {
          typeInfo =
              new TypeInfo(this, type, null, typeId, INVALID_USER_TYPE_ID, Types.IDENTITY_BY_NAME);
        }
      } else {
        typeInfo = typeInfo.copy(typeId, INVALID_USER_TYPE_ID, identityKind);
      }
      if (typeId == REPLACE_STUB_ID) {
        classInfoMap.put(type, typeInfo);
      } else {
        updateTypeInfo(type, typeInfo);
      }
      // Automatic serializer creation may publish only a name accepted earlier by isSecure.
      // Explicit registerSerializer publishes below in registerSerializerImpl as a trust event.
      if (!unbound
          && !config.requireClassRegistration()
          && (extRegistry.typeChecker == DEFAULT_TYPE_CHECKER
              || sharedRegistry.isTypeAccepted(type.getName()))
          && typeInfo.namespace != null
          && typeInfo.typeName != null) {
        compositeNameBytes2TypeInfo.put(
            new TypeNameBytes(typeInfo.namespace, typeInfo.typeName), typeInfo);
      }
    }
    typeInfo.setSerializer(this, serializer);
  }

  @SuppressWarnings("unchecked")
  public <T> Serializer<T> getSerializer(Class<T> cls, boolean createIfNotExist) {
    Preconditions.checkNotNull(cls);
    if (createIfNotExist) {
      return getSerializer(cls);
    }
    TypeInfo typeInfo = classInfoMap.get(cls);
    return typeInfo == null ? null : (Serializer<T>) typeInfo.serializer;
  }

  /** Get or create serializer for <code>cls</code>. */
  @Override
  @SuppressWarnings("unchecked")
  public <T> Serializer<T> getSerializer(Class<T> cls) {
    Preconditions.checkNotNull(cls);
    return (Serializer<T>) getOrUpdateTypeInfo(cls).serializer;
  }

  /**
   * Return serializer without generics for specified class. The cast of Serializer to subclass
   * serializer with generic is easy to raise compiler error for javac, so just use raw type.
   */
  @Internal
  @CodegenInvoke
  @Override
  public Serializer<?> getRawSerializer(Class<?> cls) {
    Preconditions.checkNotNull(cls);
    return getOrUpdateTypeInfo(cls).serializer;
  }

  @Override
  public Class<? extends Serializer> getSerializerClass(Class<?> cls) {
    boolean codegen = config.isCodeGenEnabled() && supportCodegenForJavaSerialization(cls);
    return getSerializerClass(cls, codegen);
  }

  public Class<? extends Serializer> getSerializerClass(Class<?> cls, boolean codegen) {
    if (!cls.isEnum() && (ReflectionUtils.isAbstract(cls) || cls.isInterface())) {
      throw new UnsupportedOperationException(
          String.format("Class %s doesn't support serialization.", cls));
    }
    if (cls == StackTraceElement.class) {
      return ExceptionSerializers.StackTraceElementSerializer.class;
    }
    if (Throwable.class.isAssignableFrom(cls)) {
      return ExceptionSerializers.ExceptionSerializer.class;
    }
    Class<? extends Serializer> serializerClass = getSerializerClassFromGraalvmRegistry(cls);
    if (serializerClass != null) {
      return serializerClass;
    }
    cls = TypeUtils.boxedType(cls);
    TypeInfo typeInfo = classInfoMap.get(cls);
    if (typeInfo != null && typeInfo.serializer != null) {
      // Note: need to check `classInfo.serializer != null`, because sometimes `cls` is already
      // serialized, which will create a class info with serializer null, see `#writeClassInternal`
      return getGraalvmSerializerClass(typeInfo.serializer);
    } else {
      Serializer serializer = createSerializerFromFactory(cls);
      if (serializer != null) {
        return serializer.getClass();
      }
      if (UnknownClass.isUnknowClass(cls)) {
        return UnknownClassSerializers.getSerializer(this, "Unknown", cls).getClass();
      }
      if (cls.isArray()) {
        return ArraySerializers.ObjectArraySerializer.class;
      } else if (cls.isEnum()) {
        return EnumSerializer.class;
      } else if (Enum.class.isAssignableFrom(cls) && cls != Enum.class) {
        // handles an enum value that is an inner class. Eg: enum A {b{}};
        return EnumSerializer.class;
      } else if (EnumSet.class.isAssignableFrom(cls)) {
        return CollectionSerializers.EnumSetSerializer.class;
      } else if (Charset.class.isAssignableFrom(cls)) {
        return Serializers.CharsetSerializer.class;
      } else if (ReflectionUtils.isJdkProxy(cls)) {
        if (JavaSerializer.getWriteReplaceMethod(cls) != null) {
          return ReplaceResolveSerializer.class;
        } else {
          return JdkProxySerializer.class;
        }
      } else if (Functions.isLambda(cls)) {
        return LambdaSerializer.class;
      } else if (Calendar.class.isAssignableFrom(cls)) {
        return TimeSerializers.CalendarSerializer.class;
      } else if (ZoneId.class.isAssignableFrom(cls)) {
        return TimeSerializers.ZoneIdSerializer.class;
      } else if (TimeZone.class.isAssignableFrom(cls)) {
        return TimeSerializers.TimeZoneSerializer.class;
      } else if (ByteBuffer.class.isAssignableFrom(cls)) {
        return BufferSerializers.ByteBufferSerializer.class;
      }
      if (shimDispatcher.contains(cls)) {
        return shimDispatcher.getSerializer(cls).getClass();
      }
      serializerClass = ProtobufDispatcher.getSerializerClass(cls);
      if (serializerClass != null) {
        return serializerClass;
      }
      if (config.registerGuavaTypes()) {
        serializerClass = GuavaCollectionSerializers.getSerializerClass(cls);
        if (serializerClass != null) {
          return serializerClass;
        }
      }
      if (config.checkJdkClassSerializable()) {
        if (cls.getName().startsWith("java") && !(Serializable.class.isAssignableFrom(cls))) {
          throw new UnsupportedOperationException(
              String.format("Class %s doesn't support serialization.", cls));
        }
      }
      if (ScalaTypes.SCALA_AVAILABLE && ReflectionUtils.isScalaSingletonObject(cls)) {
        if (isCollection(cls)) {
          return SingletonCollectionSerializer.class;
        } else if (isMap(cls)) {
          return SingletonMapSerializer.class;
        } else {
          return SingletonObjectSerializer.class;
        }
      }
      if (isCollection(cls)) {
        // Serializer of common collection such as ArrayList/LinkedList should be registered
        // already.
        serializerClass = ChildContainerSerializers.getCollectionSerializerClass(cls);
        if (serializerClass != null) {
          return serializerClass;
        }
        if (Externalizable.class.isAssignableFrom(cls)
            || requireJavaSerialization(cls)
            || useReplaceResolveSerializer(cls)) {
          return CollectionSerializers.JDKCompatibleCollectionSerializer.class;
        }
        if (!isCrossLanguage()) {
          return CollectionSerializers.DefaultJavaCollectionSerializer.class;
        } else {
          return CollectionSerializer.class;
        }
      } else if (isMap(cls)) {
        // Serializer of common map such as HashMap/LinkedHashMap should be registered already.
        serializerClass = ChildContainerSerializers.getMapSerializerClass(cls);
        if (serializerClass != null) {
          return serializerClass;
        }
        if (!isCrossLanguage() && cls == IdentityHashMap.class) {
          return MapSerializers.IdentityHashMapSerializer.class;
        }
        if (Externalizable.class.isAssignableFrom(cls)
            || requireJavaSerialization(cls)
            || useReplaceResolveSerializer(cls)) {
          return MapSerializers.JDKCompatibleMapSerializer.class;
        }
        if (!isCrossLanguage()) {
          return MapSerializers.DefaultJavaMapSerializer.class;
        } else {
          return MapSerializer.class;
        }
      }
      if (isCrossLanguage()) {
        if (!config.suppressClassRegistrationWarnings()) {
          LOG.warnOnce("Class {} isn't supported for cross-language serialization.", cls);
        }
      }
      if (useReplaceResolveSerializer(cls)) {
        return ReplaceResolveSerializer.class;
      }
      if (Externalizable.class.isAssignableFrom(cls)) {
        return ExternalizableSerializer.class;
      }
      if (requireJavaSerialization(cls)) {
        return getJavaSerializer(cls);
      }
      Class<?> clz = cls;
      return getObjectSerializerClass(
          cls,
          metaContextShareEnabled,
          codegen,
          new JITContext.SerializerJITCallback<Class<? extends Serializer>>() {
            @Override
            public void onSuccess(Class<? extends Serializer> result) {
              setSerializer(clz, Serializers.newSerializer(ClassResolver.this, clz, result));
              clearTypeInfoCache();
              Preconditions.checkState(getSerializer(clz).getClass() == result);
            }

            @Override
            public Object id() {
              return clz;
            }
          });
    }
  }

  public Class<? extends Serializer> getObjectSerializerClass(
      Class<?> cls, JITContext.SerializerJITCallback<Class<? extends Serializer>> callback) {
    boolean codegen = config.isCodeGenEnabled() && supportCodegenForJavaSerialization(cls);
    return getObjectSerializerClass(cls, false, codegen, callback);
  }

  public Class<? extends Serializer> getObjectSerializerClass(
      Class<?> cls,
      boolean shareMeta,
      boolean codegen,
      JITContext.SerializerJITCallback<Class<? extends Serializer>> callback) {
    if (GraalvmSupport.isGraalRuntime()) {
      Class<? extends Serializer> serializerClass =
          getObjectSerializerClassFromGraalvmRegistry(cls);
      if (serializerClass != null) {
        return serializerClass;
      }
    }
    if (ReflectionUtils.isJdkProxy(cls)) {
      return JdkProxySerializer.class;
    }
    Class<? extends Serializer> staticSerializerClass =
        getStaticGeneratedStructSerializerClass(cls);
    if (staticSerializerClass != null && shouldPreferStaticGeneratedSerializer(cls)) {
      return staticSerializerClass;
    }
    if (codegen) {
      if (extRegistry.getClassCtx.contains(cls)) {
        // avoid potential recursive call for seq codec generation.
        return LazyInitBeanSerializer.class;
      } else {
        try {
          extRegistry.getClassCtx.add(cls);
          return getJITContext()
              .registerSerializerJITCallback(
                  () -> ObjectSerializer.class,
                  () ->
                      org.apache.fory.serializer.CodegenSerializer.loadCodegenSerializer(
                          ClassResolver.this, cls),
                  callback);
        } finally {
          extRegistry.getClassCtx.remove(cls);
        }
      }
    } else {
      if (codegen) {
        LOG.infoOnce("Object of type {} can't be serialized by jit", cls);
      }
      return staticSerializerClass == null ? ObjectSerializer.class : staticSerializerClass;
    }
  }

  public Class<? extends Serializer> getJavaSerializer(Class<?> clz) {
    if (Collection.class.isAssignableFrom(clz)) {
      return CollectionSerializers.JDKCompatibleCollectionSerializer.class;
    } else if (Map.class.isAssignableFrom(clz)) {
      return MapSerializers.JDKCompatibleMapSerializer.class;
    } else {
      if (useReplaceResolveSerializer(clz)) {
        return ReplaceResolveSerializer.class;
      }
      return getDefaultJDKStreamSerializerType();
    }
  }

  // Invoked by fory JIT.
  @Override
  public TypeInfo getTypeInfo(Class<?> cls) {
    TypeInfo typeInfo = classInfoMap.get(cls);
    if (typeInfo == null || typeInfo.serializer == null) {
      typeInfo = createTypeInfo(cls);
    }
    return typeInfo;
  }

  public TypeInfo getTypeInfo(short classId) {
    TypeInfo typeInfo = typeIdToTypeInfo[classId];
    assert typeInfo != null : classId;
    if (typeInfo.serializer == null) {
      addSerializer(typeInfo.type, createSerializer(typeInfo.type));
      typeInfo = classInfoMap.get(typeInfo.type);
    }
    return typeInfo;
  }

  /** Get classinfo by cache, update cache if miss. */
  @Override
  public TypeInfo getTypeInfo(Class<?> cls, TypeInfoHolder classInfoHolder) {
    TypeInfo typeInfo = classInfoHolder.typeInfo;
    if (typeInfo.getType() != cls) {
      typeInfo = classInfoMap.get(cls);
      if (typeInfo == null || typeInfo.serializer == null) {
        typeInfo = createTypeInfo(cls);
      }
      classInfoHolder.typeInfo = typeInfo;
    }
    assert typeInfo.serializer != null;
    return typeInfo;
  }

  /**
   * Get class information, create class info if not found and `createTypeInfoIfNotFound` is true.
   *
   * @param cls which class to get class info.
   * @param createTypeInfoIfNotFound whether create class info if not found.
   * @return Class info.
   */
  @Override
  public TypeInfo getTypeInfo(Class<?> cls, boolean createTypeInfoIfNotFound) {
    if (createTypeInfoIfNotFound) {
      return getOrUpdateTypeInfo(cls);
    }
    if (extRegistry.getClassCtx.contains(cls)) {
      return null;
    } else {
      return classInfoMap.get(cls);
    }
  }

  @Internal
  public TypeInfo getOrUpdateTypeInfo(Class<?> cls) {
    return getOrUpdateTypeInfo(cls, 0);
  }

  private TypeInfo getOrUpdateTypeInfo(Class<?> cls, int depth) {
    TypeInfo typeInfo = typeInfoCache[depth];
    if (typeInfo.type != cls) {
      typeInfo = classInfoMap.get(cls);
      if (typeInfo == null || typeInfo.serializer == null) {
        typeInfo = createTypeInfo(cls);
      }
      typeInfoCache[depth] = typeInfo;
    }
    return typeInfo;
  }

  private TypeInfo createTypeInfo(Class<?> cls) {
    Class<?> enumClass = cls.getSuperclass();
    if (enumClass != null && enumClass.isEnum()) {
      // Enum constants with class bodies have synthetic runtime subclasses. Their wire identity is
      // the declaring enum, so its registered ID or class name must be used instead of `$1`.
      return getTypeInfo(enumClass);
    }
    addSerializer(cls, createSerializer(cls));
    return Objects.requireNonNull(classInfoMap.get(cls));
  }

  public <T> Serializer<T> createSerializerSafe(Class<T> cls, Supplier<Serializer<T>> func) {
    Serializer serializer = getSerializer(cls, false);
    try {
      return func.get();
    } catch (Throwable t) {
      // Some serializer may set itself in constructor as serializer, but the
      // constructor failed later. For example, some final type field doesn't
      // support serialization.
      resetSerializer(cls, serializer);
      ExceptionUtils.throwException(t);
      throw new IllegalStateException("unreachable");
    }
  }

  private Serializer createSerializer(Class<?> cls) {
    DisallowedList.checkNotInDisallowedList(TypeUtils.getComponentIfArray(cls).getName());
    boolean secure = isSecure(cls);
    if (!secure && !isUnboundDataClass(cls)) {
      if (getSerializerClass(cls, false) == ObjectSerializer.class) {
        Serializer serializer = new CopyOnlyObjectSerializer<>(this, cls);
        if (ForyCopyable.class.isAssignableFrom(cls)) {
          serializer = new ForyCopyableSerializer<>(config, cls, serializer);
        }
        return serializer;
      }
      throw new InsecureException(generateSecurityMsg(cls));
    } else if (secure) {
      if (!config.suppressClassRegistrationWarnings()
          && !Functions.isLambda(cls)
          && !ReflectionUtils.isJdkProxy(cls)
          && extRegistry.registeredClassIdMap.get(cls) == null
          && extRegistry.registeredClasses.inverse().get(cls) == null
          && !hasGraalvmSerializerClass(cls)
          && !shimDispatcher.contains(cls)
          && !extRegistry.isTypeCheckerSet()) {
        LOG.warnOnce(generateSecurityMsg(cls));
      }
    }

    Serializer factorySerializer = createSerializerFromFactory(cls);
    if (factorySerializer != null) {
      return factorySerializer;
    }

    Serializer<?> shimSerializer = shimDispatcher.getSerializer(cls);
    if (shimSerializer != null) {
      return shimSerializer;
    }

    // support custom serializer for abstract or interface.
    if (!extRegistry.abstractTypeInfo.isEmpty()) {
      Class<?> tmpCls = cls;
      while (tmpCls != null && tmpCls != Object.class) {
        TypeInfo abstractClass;
        if ((abstractClass = extRegistry.abstractTypeInfo.get(tmpCls.getSuperclass())) != null) {
          return abstractClass.serializer;
        }
        for (Class<?> tmpI : tmpCls.getInterfaces()) {
          if ((abstractClass = extRegistry.abstractTypeInfo.get(tmpI)) != null) {
            return abstractClass.serializer;
          }
        }
        tmpCls = tmpCls.getSuperclass();
      }
    }

    Class<? extends Serializer> serializerClass = getSerializerClass(cls);
    Serializer serializer = newSerializer(cls, serializerClass);
    if (ForyCopyable.class.isAssignableFrom(cls)) {
      serializer = new ForyCopyableSerializer<>(config, cls, serializer);
    }
    return serializer;
  }

  private Class<? extends Serializer> getSerializerClassForGraalvmBuild(Class<?> cls) {
    Class<? extends Serializer> serializerClass = getSerializerClass(cls, false);
    boolean canUseCodegen =
        serializerClass == ObjectSerializer.class
            && config.isCodeGenEnabled()
            && supportCodegenForJavaSerialization(cls);
    if (canUseCodegen) {
      serializerClass = loadCodegenSerializer(this, cls);
    }
    return serializerClass;
  }

  private Class<? extends Serializer> getObjectSerializerClassForGraalvmBuild(Class<?> cls) {
    if (config.isCodeGenEnabled() && supportCodegenForJavaSerialization(cls)) {
      return loadCodegenSerializer(this, cls);
    }
    return ObjectSerializer.class;
  }

  private boolean needsGraalvmObjectSerializerClass(
      Class<?> cls, Class<? extends Serializer> serializerClass) {
    if (serializerClass == ReplaceResolveSerializer.class) {
      return !Externalizable.class.isAssignableFrom(cls)
          && JavaSerializer.getReadRefMethod(cls, true) == null
          && JavaSerializer.getWriteObjectMethod(cls, true) == null;
    }
    return serializerClass == CollectionSerializers.DefaultJavaCollectionSerializer.class
        || serializerClass == MapSerializers.DefaultJavaMapSerializer.class;
  }

  private Class<? extends Serializer> getCompatibleDeserializerClassForGraalvmBuild(
      Class<?> cls, TypeDef typeDef) {
    Class<? extends Serializer> serializerClass =
        getGraalvmClassRegistry().getDeserializerClass(typeDef.getId());
    if (serializerClass != null) {
      return serializerClass;
    }
    return CodecUtils.loadOrGenCompatibleCodecClass(this, cls, typeDef);
  }

  private void registerGraalvmSerializerClass(Class<?> cls) {
    TypeInfo typeInfo = classInfoMap.get(cls);
    Preconditions.checkNotNull(typeInfo);
    Class<? extends Serializer> serializerClass =
        typeInfo.serializer != null
            ? getGraalvmSerializerClass(typeInfo.serializer)
            : getSerializerClassForGraalvmBuild(cls);
    getGraalvmClassRegistry().putSerializerClass(cls, serializerClass);
    if (needsGraalvmObjectSerializerClass(cls, serializerClass)) {
      getGraalvmClassRegistry()
          .putObjectSerializerClass(cls, getObjectSerializerClassForGraalvmBuild(cls));
    }
    if (metaContextShareEnabled && needToWriteTypeDef(serializerClass)) {
      TypeDef typeDef = typeInfo.typeDef;
      if (typeDef == null) {
        typeDef = buildTypeDef(typeInfo, serializerClass);
      }
      getGraalvmClassRegistry()
          .putDeserializerClass(
              typeDef.getId(), getCompatibleDeserializerClassForGraalvmBuild(cls, typeDef));
      getGraalvmClassRegistry()
          .putCompatibleDeserializerClass(
              cls, CodecUtils.loadOrGenStaticCompatibleCodecClass(this, cls, typeDef));
    }
    clearTypeInfoCache();
    if (RecordUtils.isRecord(cls)) {
      RecordUtils.getRecordConstructor(cls);
      RecordUtils.getRecordComponents(cls);
    }
    if (needsGraalvmObjectInstantiator(cls, serializerClass)) {
      getObjectInstantiator(cls);
    }
  }

  private boolean needsGraalvmObjectInstantiator(
      Class<?> cls, Class<? extends Serializer> serializerClass) {
    if (cls.isArray()) {
      return false;
    }
    return serializerClass == ObjectSerializer.class
        || serializerClass == CompatibleSerializer.class
        || serializerClass == ReplaceResolveSerializer.class
        || serializerClass == CollectionSerializers.DefaultJavaCollectionSerializer.class
        || serializerClass == MapSerializers.DefaultJavaMapSerializer.class;
  }

  private void createSerializer0(Class<?> cls) {
    if (GraalvmSupport.isGraalBuildTime()) {
      registerGraalvmSerializerClass(cls);
      return;
    }
    TypeInfo typeInfo = getTypeInfo(cls);
    if (metaContextShareEnabled && needToWriteTypeDef(typeInfo.serializer)) {
      TypeDef typeDef = typeInfo.typeDef;
      if (typeDef == null) {
        typeDef = buildTypeDef(typeInfo);
      }
      buildMetaSharedTypeInfo(typeDef);
    }
  }

  private String generateSecurityMsg(Class<?> cls) {
    String tpl =
        "%s is not registered, please check whether it's the type you want to serialize or "
            + "a **vulnerability**. If safe, you should invoke `Fory#register` to register class, "
            + " which will have better performance by skipping classname serialization. "
            + "If your env is 100%% secure, you can also avoid this exception by disabling class "
            + "registration check using `ForyBuilder#requireClassRegistration(false)`";
    return String.format(tpl, cls);
  }

  private boolean isUnboundDataClass(Class<?> cls) {
    if (cls.isPrimitive()) {
      return true;
    }
    if (cls.isArray()) {
      Class<?> component = TypeUtils.getArrayComponent(cls);
      return component.isPrimitive() || isSecure(component) || isUnboundDataClass(component);
    }
    if (extRegistry.isTypeCheckerSet() && !checkType(cls.getName())) {
      return false;
    }
    if (cls.isEnum() || (cls.getSuperclass() != null && cls.getSuperclass().isEnum())) {
      return true;
    }
    if (Union.class.isAssignableFrom(cls)) {
      return true;
    }
    if (cls.isInterface()
        || ReflectionUtils.isAbstract(cls)
        || cls == Class.class
        || UnknownClass.class.isAssignableFrom(cls)
        || Throwable.class.isAssignableFrom(cls)
        || Functions.isLambda(cls)
        || ReflectionUtils.isJdkProxy(cls)
        || Externalizable.class.isAssignableFrom(cls)
        || requireJavaSerialization(cls)
        || useReplaceResolveSerializer(cls)
        || isCollection(cls)
        || isMap(cls)) {
      return false;
    }
    String name = cls.getName();
    return !name.startsWith("java.")
        && !name.startsWith("javax.")
        && !name.startsWith("sun.")
        && !name.startsWith("jdk.")
        && !name.startsWith("com.sun.");
  }

  public boolean isUnboundMode(Class<?> cls) {
    return config.requireClassRegistration() && !isSecure(cls);
  }

  private boolean isSecure(Class<?> cls) {
    if (extRegistry.registeredClasses.inverse().get(cls) != null
        || hasGraalvmSerializerClass(cls)
        || shimDispatcher.contains(cls)) {
      return true;
    }
    if (config.requireClassRegistration() && DefaultJdkClassAllowList.contains(cls.getName())) {
      return true;
    }
    if (cls.isArray()) {
      if (!config.requireClassRegistration()) {
        return checkType(cls.getName());
      }
      return isSecure(TypeUtils.getArrayComponent(cls));
    }
    if (config.requireClassRegistration()) {
      return Functions.isLambda(cls)
          || ReflectionUtils.isJdkProxy(cls)
          || extRegistry.registeredClassIdMap.get(cls) != null
          || shimDispatcher.contains(cls);
    } else {
      return checkType(cls.getName());
    }
  }

  /**
   * Write class info to <code>buffer</code>. TODO(chaokunyang): The method should try to write
   * aligned data to reduce cpu instruction overhead. `writeTypeInfo` is the last step before
   * serializing object, if this writes are aligned, then later serialization will be more
   * efficient.
   */
  public void writeClassAndUpdateCache(WriteContext writeContext, Class<?> cls) {
    MemoryBuffer buffer = writeContext.getBuffer();
    // fast path for common type
    if (cls == Integer.class) {
      buffer.writeVarUInt32Small7(Types.INT32);
    } else if (cls == Long.class) {
      buffer.writeVarUInt32Small7(Types.INT64);
    } else {
      writeTypeInfo(writeContext, getOrUpdateTypeInfo(cls, writeContext.getDepth()));
    }
  }

  // The jit-compiled native code for this method will be too big for inline, so we generated
  // `getTypeInfo`
  // in fory-jit, see `BaseSeqCodecBuilder#writeAndGetTypeInfo`
  // public TypeInfo writeTypeInfo(MemoryBuffer buffer, Class<?> cls, TypeInfoHolder
  // classInfoHolder)
  // {
  //   TypeInfo classInfo = getTypeInfo(cls, classInfoHolder);
  //   writeTypeInfo(buffer, classInfo);
  //   return classInfo;
  // }

  @Override
  protected TypeDef buildTypeDef(TypeInfo typeInfo) {
    return buildTypeDef(typeInfo, typeInfo.serializer.getClass());
  }

  private TypeDef buildTypeDef(TypeInfo typeInfo, Class<? extends Serializer> serializerClass) {
    TypeDef typeDef;
    Preconditions.checkArgument(
        serializerClass != UnknownClassSerializers.UnknownStructSerializer.class);
    // Meta sharing needs the struct field schema even when compatible mode is disabled.
    if (isStructSerializerClass(serializerClass) || needsCollectionFieldTypeDef(serializerClass)) {
      // Default collection/map serializers remain non-struct roots, but their wrapper fields still
      // need TypeDef metadata so remote compatible readers can evolve those fields.
      typeDef = typeDefMap.computeIfAbsent(typeInfo.type, cls -> TypeDef.buildTypeDef(this, cls));
    } else {
      // Field schemas may already exist for class layers or metadata probes. An empty serializer
      // root has a different shape and belongs to TypeInfo, not the class's field-schema map.
      typeDef =
          cacheTypeDef(
              NativeTypeDefEncoder.buildTypeDefWithFieldInfos(
                  this, typeInfo.type, Collections.emptyList()));
    }
    typeInfo.setTypeDef(typeDef);
    return typeDef;
  }

  private static boolean needsCollectionFieldTypeDef(Class<? extends Serializer> serializerClass) {
    return serializerClass == CollectionSerializers.DefaultJavaCollectionSerializer.class
        || serializerClass == MapSerializers.DefaultJavaMapSerializer.class;
  }

  /**
   * Write classname for java serialization. Note that the object of provided class can be
   * non-serializable, and class with writeReplace/readResolve defined won't be skipped. For
   * serializable object, {@link #writeTypeInfo(WriteContext, TypeInfo)} should be invoked.
   */
  public void writeClassInternal(WriteContext writeContext, Class<?> cls) {
    TypeInfo typeInfo = classInfoMap.get(cls);
    if (typeInfo == null) {
      typeInfo = buildClassInfo(cls);
    }
    writeClassInternal(writeContext, typeInfo);
  }

  public void writeClassInternal(WriteContext writeContext, TypeInfo typeInfo) {
    MemoryBuffer buffer = writeContext.getBuffer();
    int typeId = typeInfo.typeId;
    boolean writeById = typeId != REPLACE_STUB_ID && typeInfo.isRegisteredById();
    if (writeById) {
      buffer.writeVarUInt32Small7(typeId << 1);
      switch (typeId) {
        case Types.TYPED_ENUM:
        case Types.TYPED_STRUCT:
        case Types.COMPATIBLE_STRUCT:
        case Types.TYPED_EXT:
        case Types.TYPED_UNION:
          buffer.writeVarUInt32(typeInfo.userTypeId);
          break;
        default:
          break;
      }
    } else {
      // let the lowermost bit of next byte be set, so the deserialization can know
      // whether need to read class by name in advance
      EncodedMetaString namespace = typeInfo.namespace;
      EncodedMetaString typeName = typeInfo.typeName;
      if (namespace == null || typeName == null) {
        Tuple2<String, String> pkgAndName = Encoders.encodePkgAndClass(typeInfo.type);
        namespace = sharedRegistry.getPackageEncodedMetaString(pkgAndName.f0);
        typeName = sharedRegistry.getTypeNameEncodedMetaString(pkgAndName.f1);
      }
      MetaStringWriter metaStringWriter = writeContext.getMetaStringWriter();
      metaStringWriter.writeMetaStringWithFlag(buffer, namespace);
      metaStringWriter.writeMetaString(buffer, typeName);
    }
  }

  private TypeInfo buildClassInfo(Class<?> cls) {
    TypeInfo typeInfo;
    Integer classId = extRegistry.registeredClassIdMap.get(cls);
    // Don't create serializer in case the object for class is non-serializable,
    // Or class is abstract or interface.
    int typeId;
    int userTypeId = INVALID_USER_TYPE_ID;
    byte identityKind;
    if (classId == null) {
      boolean unbound = isUnboundMode(cls);
      typeId = buildUnregisteredTypeId(cls, null);
      identityKind = unbound ? Types.IDENTITY_UNBOUND : Types.IDENTITY_BY_NAME;
    } else {
      boolean internal = isInternalRegisteredClassId(cls, classId);
      typeId = internal ? classId : buildUserTypeId(cls, null);
      userTypeId = internal ? INVALID_USER_TYPE_ID : classId;
      identityKind = Types.IDENTITY_BY_ID;
    }
    typeInfo = new TypeInfo(this, cls, null, typeId, userTypeId, identityKind);
    classInfoMap.put(cls, typeInfo);
    return typeInfo;
  }

  /**
   * Read a serialized Java class token.
   *
   * <p>For named-class tokens, this method enforces deserialization class policy before returning
   * the class, including the disallowed list and registration or TypeChecker checks. Registered
   * type-id tokens resolve directly to the explicitly trusted class.
   *
   * <p>Note that the object of the class can be non-serializable. For serializable object, {@link
   * #readTypeInfo(ReadContext)} or {@link #readTypeInfo(ReadContext, TypeInfoHolder)} should be
   * invoked.
   */
  public Class<?> readClassInternal(ReadContext readContext) {
    MemoryBuffer buffer = readContext.getBuffer();
    int header = buffer.readVarUInt32Small14();
    if ((header & 0b1) != 0) {
      // let the lowermost bit of next byte be set, so the deserialization can know
      // whether need to read class by name in advance
      MetaStringReader metaStringReader = readContext.getMetaStringReader();
      EncodedMetaString packageBytes = metaStringReader.readMetaStringWithFlag(buffer, header);
      EncodedMetaString simpleClassNameBytes = metaStringReader.readMetaString(buffer);
      return loadBytesToTypeInfo(packageBytes, simpleClassNameBytes).type;
    }
    int typeId = header >>> 1;
    switch (typeId) {
      case Types.TYPED_ENUM:
      case Types.TYPED_STRUCT:
      case Types.COMPATIBLE_STRUCT:
      case Types.TYPED_EXT:
      case Types.TYPED_UNION:
        return getTypeInfoByTypeIdForReadClassInternal(typeId, buffer.readVarUInt32()).type;
      default:
        TypeInfo internalTypeInfoByTypeId = getInternalTypeInfoByTypeId(typeId);
        Preconditions.checkNotNull(internalTypeInfoByTypeId);
        return internalTypeInfoByTypeId.type;
    }
  }

  private TypeInfo getTypeInfoByTypeIdForReadClassInternal(int typeId, int userTypeId) {
    TypeInfo typeInfo;
    if (userTypeId != INVALID_USER_TYPE_ID) {
      typeInfo = userTypeIdToTypeInfo.get(userTypeId);
    } else {
      typeInfo = getInternalTypeInfoByTypeId(typeId);
    }
    Preconditions.checkArgument(typeInfo != null, "Type id %s not registered", typeId);
    return typeInfo;
  }

  @Override
  protected TypeInfo loadBytesToTypeInfoIfKnown(
      int typeId, EncodedMetaString packageBytes, EncodedMetaString simpleClassNameBytes) {
    TypeNameBytes typeNameBytes = new TypeNameBytes(packageBytes, simpleClassNameBytes);
    TypeInfo typeInfo = compositeNameBytes2TypeInfo.get(typeNameBytes);
    if (typeInfo != null) {
      return typeInfo;
    }
    String packageName = packageBytes.decode(PACKAGE_DECODER);
    String className = simpleClassNameBytes.decode(TYPE_NAME_DECODER);
    ClassSpec classSpec = Encoders.decodePkgAndClass(packageName, className);
    Class<?> cls = extRegistry.registeredClasses.get(classSpec.entireClassName);
    if (cls == null) {
      cls = loadRegisteredArray(classSpec.entireClassName);
    }
    if (cls == null && !config.requireClassRegistration()) {
      return populateBytesToTypeInfo(typeNameBytes, packageBytes, simpleClassNameBytes, false);
    }
    if (cls == null) {
      return null;
    }
    checkClassForDeserialization(cls);
    TypeInfo existing = classInfoMap.get(cls);
    if (existing != null) {
      compositeNameBytes2TypeInfo.put(typeNameBytes, existing);
      return existing;
    }
    int resolvedTypeId = buildNamedTypeId(cls, null);
    typeInfo =
        new TypeInfo(
            cls,
            packageBytes,
            simpleClassNameBytes,
            null,
            resolvedTypeId,
            INVALID_USER_TYPE_ID,
            Types.IDENTITY_BY_NAME);
    classInfoMap.put(cls, typeInfo);
    compositeNameBytes2TypeInfo.put(typeNameBytes, typeInfo);
    return typeInfo;
  }

  @Override
  protected TypeInfo loadBytesToTypeInfo(
      EncodedMetaString packageBytes, EncodedMetaString simpleClassNameBytes) {
    TypeNameBytes typeNameBytes = new TypeNameBytes(packageBytes, simpleClassNameBytes);
    TypeInfo typeInfo = compositeNameBytes2TypeInfo.get(typeNameBytes);
    // An exact hit returns the stored result, including an UnknownClass placeholder. It must not
    // re-resolve the missed wire name from class-keyed state or a loader.
    if (typeInfo == null) {
      typeInfo =
          populateBytesToTypeInfo(
              typeNameBytes, packageBytes, simpleClassNameBytes, config.deserializeUnknownClass());
    }
    // Note: Don't create serializer here - this method is used by both readTypeInfo
    // (which needs serializer) and readClassInternal (which doesn't need serializer).
    // Serializer creation is handled by ensureSerializerForTypeInfo in TypeResolver.
    return typeInfo;
  }

  @Override
  protected TypeInfo ensureSerializerForTypeInfo(TypeInfo typeInfo) {
    if (typeInfo.serializer == null) {
      Class<?> cls = typeInfo.type;
      // An enum may be abstract when its constants implement abstract methods, but it still uses
      // EnumSerializer directly.
      if (cls != null && !cls.isEnum() && (ReflectionUtils.isAbstract(cls) || cls.isInterface())) {
        return typeInfo;
      }
      // Get or create TypeInfo with serializer
      TypeInfo newTypeInfo = getTypeInfo(typeInfo.type);
      // Update the cache with the correct TypeInfo that has a serializer
      if (typeInfo.typeName != null) {
        TypeNameBytes typeNameBytes = new TypeNameBytes(typeInfo.namespace, typeInfo.typeName);
        compositeNameBytes2TypeInfo.put(typeNameBytes, newTypeInfo);
      }
      return newTypeInfo;
    }
    return typeInfo;
  }

  private TypeInfo populateBytesToTypeInfo(
      TypeNameBytes typeNameBytes,
      EncodedMetaString packageBytes,
      EncodedMetaString simpleClassNameBytes,
      boolean deserializeUnknownClass) {
    String packageName = packageBytes.decode(PACKAGE_DECODER);
    String className = simpleClassNameBytes.decode(TYPE_NAME_DECODER);
    ClassSpec classSpec = Encoders.decodePkgAndClass(packageName, className);
    Class<?> cls = extRegistry.registeredClasses.get(classSpec.entireClassName);
    if (cls == null) {
      cls = loadRegisteredArray(classSpec.entireClassName);
    }
    if (cls == null) {
      cls =
          loadClass(
              classSpec.entireClassName,
              classSpec.isEnum,
              classSpec.dimension,
              deserializeUnknownClass);
    }
    boolean unknownClass = UnknownClass.class.isAssignableFrom(TypeUtils.getComponentIfArray(cls));
    if (!unknownClass) {
      checkClassForDeserialization(cls);
    }
    int typeId = buildNamedTypeId(cls, null);
    TypeInfo typeInfo =
        new TypeInfo(
            cls,
            packageBytes,
            simpleClassNameBytes,
            null,
            typeId,
            INVALID_USER_TYPE_ID,
            Types.IDENTITY_BY_NAME);
    if (unknownClass) {
      typeInfo.serializer =
          UnknownClassSerializers.getSerializer(this, classSpec.entireClassName, cls);
    } else {
      // don't create serializer here, if the class is an interface,
      // there won't be serializer since interface has no instance.
      if (!classInfoMap.containsKey(cls)) {
        classInfoMap.put(cls, typeInfo);
      }
    }
    compositeNameBytes2TypeInfo.put(typeNameBytes, typeInfo);
    return typeInfo;
  }

  @Internal
  @Override
  public void checkClassForDeserialization(Class<?> cls) {
    if (UnknownClass.class.isAssignableFrom(TypeUtils.getComponentIfArray(cls))) {
      return;
    }
    DisallowedList.checkNotInDisallowedList(TypeUtils.getComponentIfArray(cls).getName());
    if (!isSecure(cls)) {
      throw new InsecureException(generateSecurityMsg(cls));
    }
  }

  @Internal
  @Override
  public Class<?> loadClass(String className) {
    Class<?> cls = extRegistry.registeredClasses.get(className);
    if (cls == null) {
      cls = loadRegisteredArray(className);
    }
    return cls != null ? cls : super.loadClass(className);
  }

  public Class<?> loadClassForMeta(String className, boolean isEnum, int arrayDims) {
    String pkg = ReflectionUtils.getPackage(className);
    String typeName = ReflectionUtils.getClassNameWithoutPackage(className);
    EncodedMetaString pkgBytes = sharedRegistry.getPackageEncodedMetaString(pkg);
    EncodedMetaString typeBytes = sharedRegistry.getTypeNameEncodedMetaString(typeName);
    TypeInfo cachedInfo = compositeNameBytes2TypeInfo.get(new TypeNameBytes(pkgBytes, typeBytes));
    if (cachedInfo != null) {
      return cachedInfo.type;
    }
    Class<?> cls = extRegistry.registeredClasses.get(className);
    if (cls == null) {
      cls = loadRegisteredArray(className);
    }
    if (cls != null) {
      return cls;
    }
    return loadClass(className, isEnum, arrayDims, config.deserializeUnknownClass());
  }

  private Class<?> loadRegisteredArray(String className) {
    if (!className.startsWith("[")) {
      return null;
    }
    boolean requireRegistration = config.requireClassRegistration();
    if (!requireRegistration && !checkType(className)) {
      throw new InsecureException(
          String.format("Class %s is forbidden for deserialization.", className));
    }
    Tuple2<String, Integer> componentInfo = TypeUtils.getArrayComponentInfo(className);
    String componentName = componentInfo.f0;
    if (componentName == null) {
      return null;
    }
    if (className.charAt(componentInfo.f1) == 'L') {
      DisallowedList.checkNotInDisallowedList(componentName);
      if (requireRegistration && extRegistry.registeredClasses.get(componentName) == null) {
        return null;
      }
    }
    if (componentInfo.f1 > 6) {
      throw new InsecureException(
          String.format("Array class %s must be registered when dimensions exceed 6.", className));
    }
    return requireRegistration ? loadClassFromLoader(className) : null;
  }

  // buildGenericType, nilTypeInfo, nilTypeInfoHolder are inherited from TypeResolver

  public GenericType getObjectGenericType() {
    return extRegistry.objectGenericType;
  }

  public TypeInfo newTypeInfo(Class<?> cls, Serializer<?> serializer, int typeId) {
    return new TypeInfo(this, cls, serializer, typeId, getUserTypeIdForTypeDef(cls));
  }

  public boolean isPrimitive(int classId) {
    return classId >= PRIMITIVE_VOID_ID && classId <= PRIMITIVE_FLOAT64_ID;
  }

  private int getDescriptorSortTypeId(Descriptor d) {
    int sortTypeId = getLogicalDescriptorSortTypeId(d);
    if (sortTypeId != Types.UNKNOWN) {
      return sortTypeId;
    }
    if (isCollectionDescriptor(d)) {
      return Types.LIST;
    }
    Class<?> rawType = d.getRawType();
    if (rawType != null && (rawType.isEnum() || rawType == UnknownClass.UnknownEnum.class)) {
      return Types.ENUM;
    }
    if (rawType != null && isMap(rawType)) {
      return Types.MAP;
    }
    try {
      int parsed = Integer.parseInt(d.getTypeName());
      return Types.isUserDefinedType(parsed) ? Types.UNKNOWN : parsed;
    } catch (NumberFormatException ignored) {
      int descTypeId = Types.getDescriptorTypeId(this, d);
      return Types.isUserDefinedType(descTypeId) ? Types.UNKNOWN : descTypeId;
    }
  }

  private int getLogicalDescriptorSortTypeId(Descriptor descriptor) {
    Class<?> rawType = descriptor.getRawType();
    if (rawType == null) {
      return Types.UNKNOWN;
    }
    if (isCollectionDescriptor(descriptor)) {
      return isSet(rawType) ? Types.SET : Types.LIST;
    }
    if (rawType.isArray() && !rawType.getComponentType().isPrimitive()) {
      return Types.LIST;
    }
    if (isMap(rawType)) {
      return Types.MAP;
    }
    if (rawType.isEnum() || rawType == UnknownClass.UnknownEnum.class) {
      return Types.ENUM;
    }
    if (TypeUtils.isPrimitiveListClass(rawType)) {
      if (TypeAnnotationUtils.isArrayType(descriptor)) {
        return TypeAnnotationUtils.getPrimitiveListArrayTypeId(rawType);
      }
      return Types.LIST;
    }
    TypeExtMeta extMeta = descriptor.getTypeRef().getTypeExtMeta();
    if (extMeta != null && extMeta.typeId() != Types.UNKNOWN) {
      int typeId = extMeta.typeId();
      if (typeId < Types.BOUND) {
        return typeId;
      }
    }
    if (TypeAnnotationUtils.isBoxedListArrayType(descriptor)) {
      return TypeAnnotationUtils.getBoxedListArrayTypeId(descriptor);
    }
    if (rawType.isArray() && rawType.getComponentType().isPrimitive()) {
      int annotatedTypeId = Types.getDescriptorTypeId(this, descriptor);
      if (annotatedTypeId > Types.UNKNOWN && annotatedTypeId < Types.BOUND) {
        return annotatedTypeId;
      }
      return getPrimitiveArraySortTypeId(rawType);
    }
    return getBuiltinSortTypeId(rawType);
  }

  private int getPrimitiveArraySortTypeId(Class<?> rawType) {
    if (rawType == boolean[].class) {
      return Types.BOOL_ARRAY;
    }
    if (rawType == byte[].class) {
      return Types.BINARY;
    }
    if (rawType == short[].class) {
      return Types.INT16_ARRAY;
    }
    if (rawType == int[].class) {
      return Types.INT32_ARRAY;
    }
    if (rawType == long[].class) {
      return Types.INT64_ARRAY;
    }
    if (rawType == float[].class) {
      return Types.FLOAT32_ARRAY;
    }
    if (rawType == double[].class) {
      return Types.FLOAT64_ARRAY;
    }
    return Types.UNKNOWN;
  }

  private int getBuiltinSortTypeId(Class<?> rawType) {
    if (rawType == Float16Array.class) {
      return Types.FLOAT16_ARRAY;
    }
    if (rawType == BFloat16Array.class) {
      return Types.BFLOAT16_ARRAY;
    }
    if (rawType == byte[].class || ByteBuffer.class.isAssignableFrom(rawType)) {
      return Types.BINARY;
    }
    if (rawType == Duration.class) {
      return Types.DURATION;
    }
    if (rawType == Instant.class || rawType == LocalDateTime.class || rawType == Date.class) {
      return Types.TIMESTAMP;
    }
    if (rawType == LocalDate.class) {
      return Types.DATE;
    }
    if (rawType == BigDecimal.class || rawType == BigInteger.class) {
      return Types.DECIMAL;
    }
    TypeInfo typeInfo = getTypeInfo(rawType, false);
    int typeId = typeInfo == null ? Types.UNKNOWN : typeInfo.getTypeId();
    return typeId > Types.UNKNOWN && typeId < Types.BOUND && !Types.isUserDefinedType(typeId)
        ? typeId
        : Types.UNKNOWN;
  }

  @Override
  protected DescriptorGrouper configureDescriptorGrouper(DescriptorGrouper descriptorGrouper) {
    return descriptorGrouper.setOtherDescriptorComparator(TypeResolver::compareFieldSortKey);
  }

  /**
   * Creates a comparator for sorting descriptors by logical internal type id and field name/id.
   * Native compatible mode intentionally follows the xlang/spec field order, so equal type-id
   * groups must not reintroduce Java raw-type ordering.
   */
  public Comparator<Descriptor> createTypeAndNameComparator() {
    return (d1, d2) -> {
      int c = Integer.compare(getDescriptorSortTypeId(d1), getDescriptorSortTypeId(d2));
      if (c == 0) {
        c = compareFieldSortKey(d1, d2);
        if (c == 0) {
          c = d1.getDeclaringClass().compareTo(d2.getDeclaringClass());
          if (c == 0) {
            c = d1.getName().compareTo(d2.getName());
          }
        }
      }
      return c;
    };
  }

  @Override
  public Comparator<Descriptor> getDescriptorComparator() {
    return createTypeAndNameComparator();
  }

  /**
   * Ensure all compilation for serializers and accessors even for lazy initialized serializers.
   * This method will block until all compilation is done.
   *
   * <p>Note that this method should be invoked after all registrations and invoked only once.
   * Repeated invocations will have no effect.
   */
  @Override
  public void ensureSerializersCompiled() {
    if (extRegistry.ensureSerializersCompiled) {
      return;
    }
    extRegistry.ensureSerializersCompiled = true;
    try {
      getJITContext().lock();
      // Lambda and JdkProxy serializers use java.lang.Class which is not supported in xlang mode
      if (!isCrossLanguage()) {
        Class<?> lambdaSerializerType =
            AndroidSupport.IS_ANDROID
                ? LambdaSerializer.ReplaceStub.class
                : LambdaSerializer.STUB_LAMBDA_CLASS;
        Serializers.newSerializer(this, lambdaSerializerType, LambdaSerializer.class);
        Serializers.newSerializer(
            this, JdkProxySerializer.SUBT_PROXY.getClass(), JdkProxySerializer.class);
      }
      classInfoMap.forEach(
          (cls, classInfo) -> {
            registerGraalvmClass(cls);
            if (classInfo.serializer == null) {
              if (isSerializable(classInfo.type)) {
                createSerializer0(cls);
              }
              if (cls.isArray()) {
                // Also create serializer for the component type if it's serializable
                Class<?> componentType = TypeUtils.getArrayComponent(cls);
                if (isSerializable(componentType)) {
                  createSerializer0(componentType);
                }
              }
            }
            // Always ensure array class serializers and their component type serializers
            // are registered in GraalVM registry, since ObjectArraySerializer needs
            // the component type serializer at construction time
            if (cls.isArray() && GraalvmSupport.isGraalBuildTime()) {
              // First ensure component type serializer is registered if it's serializable
              Class<?> componentType = TypeUtils.getArrayComponent(cls);
              if (isSerializable(componentType)) {
                createSerializer0(componentType);
              }
              // Then register the array serializer
              createSerializer0(cls);
            }
            if (GraalvmSupport.isGraalBuildTime() && classInfo.serializer != null) {
              getGraalvmClassRegistry()
                  .putSerializerClass(cls, getGraalvmSerializerClass(classInfo.serializer));
            }
          });
      if (GraalvmSupport.isGraalBuildTime()) {
        clearTypeInfoCache();
        clearGraalvmGeneratedTypeInfoSerializers();
        compositeNameBytes2TypeInfo.forEach(
            (typeNameBytes, typeInfo) -> clearGraalvmTypeInfoSerializer(typeInfo));
        getGraalvmClassRegistry().clearResolvers();
      }
      // clear it to reduce memory footprint for massive virtual threads.
      extRegistry.registeredTypeInfos.clear();
    } finally {
      getJITContext().unlock();
    }
  }
}
