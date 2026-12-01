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

import static org.apache.fory.type.Types.INVALID_USER_TYPE_ID;

import java.lang.invoke.MethodHandle;
import java.lang.reflect.Field;
import java.lang.reflect.Member;
import java.lang.reflect.Type;
import java.time.Instant;
import java.time.LocalDateTime;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collection;
import java.util.Comparator;
import java.util.Date;
import java.util.HashMap;
import java.util.HashSet;
import java.util.IdentityHashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Set;
import java.util.SortedMap;
import java.util.concurrent.ConcurrentHashMap;
import java.util.function.Function;
import org.apache.fory.annotation.CodegenInvoke;
import org.apache.fory.annotation.ForyField;
import org.apache.fory.annotation.ForyStruct;
import org.apache.fory.annotation.ForyStruct.Evolution;
import org.apache.fory.annotation.Internal;
import org.apache.fory.builder.CodecUtils;
import org.apache.fory.builder.Generated.GeneratedCompatibleSerializer;
import org.apache.fory.builder.Generated.GeneratedObjectSerializer;
import org.apache.fory.builder.Generated.GeneratedStaticCompatibleSerializer;
import org.apache.fory.builder.JITContext;
import org.apache.fory.codegen.CodeGenerator;
import org.apache.fory.codegen.Expression;
import org.apache.fory.codegen.Expression.Invoke;
import org.apache.fory.collection.BiMap;
import org.apache.fory.collection.ConcurrentIdentityMap;
import org.apache.fory.collection.IdentityMap;
import org.apache.fory.collection.IdentityObjectIntMap;
import org.apache.fory.collection.LongMap;
import org.apache.fory.collection.Tuple2;
import org.apache.fory.config.Config;
import org.apache.fory.context.MetaReadContext;
import org.apache.fory.context.MetaStringReader;
import org.apache.fory.context.MetaStringWriter;
import org.apache.fory.context.MetaWriteContext;
import org.apache.fory.context.ReadContext;
import org.apache.fory.context.WriteContext;
import org.apache.fory.exception.ClassUnregisteredException;
import org.apache.fory.exception.DeserializationException;
import org.apache.fory.exception.ForyException;
import org.apache.fory.exception.InsecureException;
import org.apache.fory.exception.SerializerUnregisteredException;
import org.apache.fory.logging.Logger;
import org.apache.fory.logging.LoggerFactory;
import org.apache.fory.memory.MemoryBuffer;
import org.apache.fory.meta.ClassSpec;
import org.apache.fory.meta.EncodedMetaString;
import org.apache.fory.meta.TypeDef;
import org.apache.fory.meta.TypeExtMeta;
import org.apache.fory.platform.AndroidSupport;
import org.apache.fory.platform.GraalvmSupport;
import org.apache.fory.reflect.ObjectInstantiator;
import org.apache.fory.reflect.ReflectionUtils;
import org.apache.fory.reflect.TypeRef;
import org.apache.fory.serializer.CodegenSerializer;
import org.apache.fory.serializer.CodegenSerializer.LazyInitBeanSerializer;
import org.apache.fory.serializer.CompatibleSerializer;
import org.apache.fory.serializer.ObjectSerializer;
import org.apache.fory.serializer.PrimitiveSerializers;
import org.apache.fory.serializer.Serializer;
import org.apache.fory.serializer.SerializerFactory;
import org.apache.fory.serializer.Serializers;
import org.apache.fory.serializer.SqlTimeSerializers;
import org.apache.fory.serializer.StaticGeneratedStructSerializer;
import org.apache.fory.serializer.UnknownClass;
import org.apache.fory.serializer.UnknownClass.UnknownEmptyStruct;
import org.apache.fory.serializer.UnknownClass.UnknownStruct;
import org.apache.fory.serializer.UnknownClassSerializers;
import org.apache.fory.serializer.collection.CollectionSerializers;
import org.apache.fory.serializer.collection.MapSerializers;
import org.apache.fory.type.Descriptor;
import org.apache.fory.type.DescriptorBuilder;
import org.apache.fory.type.DescriptorGrouper;
import org.apache.fory.type.GenericType;
import org.apache.fory.type.ScalaTypes;
import org.apache.fory.type.TypeUtils;
import org.apache.fory.type.Types;
import org.apache.fory.type.union.Union;
import org.apache.fory.util.ExceptionUtils;
import org.apache.fory.util.Preconditions;
import org.apache.fory.util.function.Functions;

// Internal type dispatcher.
// Do not use this interface outside fory package
@Internal
@SuppressWarnings({"rawtypes", "unchecked"})
public abstract class TypeResolver {
  private static final Logger LOG = LoggerFactory.getLogger(ClassResolver.class);

  static final TypeInfo NIL_TYPE_INFO =
      new TypeInfo(null, null, null, null, Types.UNKNOWN, INVALID_USER_TYPE_ID);
  // use a lower load factor to minimize hash collision
  static final float foryMapLoadFactor = 0.5f;
  static final String SET_META_WRITE_CONTEXT_MSG =
      "Meta write context must be set on the active write context before serialization.";
  static final String SET_META_READ_CONTEXT_MSG =
      "Meta read context must be set on the active read context before deserialization.";
  // reserved last 5 internal type ids for future use
  static final int INTERNAL_NATIVE_ID_LIMIT = 250;
  private static final GenericType OBJECT_GENERIC_TYPE = GenericType.build(Object.class);
  private static final float TYPE_ID_MAP_LOAD_FACTOR = 0.5f;
  static final int TYPE_INFO_CACHE_DEPTH_SLACK = 10;
  static final long MAX_USER_TYPE_ID = 0xffff_fffEL;
  private static final int MAX_UNSCOPED_META_READ_SLOTS = 65536;

  /** Cached root-target metadata for {@code Fory#deserialize(..., Class)}. */
  @Internal
  public static final class RootTarget {
    public final Class<?> type;
    public final TypeInfo expectedTypeInfo;
    public final GenericType genericType;
    public final boolean needsGenerics;

    RootTarget(
        Class<?> type, TypeInfo expectedTypeInfo, GenericType genericType, boolean needsGenerics) {
      this.type = type;
      this.expectedTypeInfo = expectedTypeInfo;
      this.genericType = genericType;
      this.needsGenerics = needsGenerics;
    }
  }

  private RootTarget cachedRootTarget;

  private static final class TransformedTypeInfo {
    final Class<?> readClass;
    final long typeDefHeaderHash;
    final TypeInfo typeInfo;

    TransformedTypeInfo(Class<?> readClass, long typeDefHeaderHash, TypeInfo typeInfo) {
      this.readClass = readClass;
      this.typeDefHeaderHash = typeDefHeaderHash;
      this.typeInfo = typeInfo;
    }
  }

  final Config config;
  final boolean metaContextShareEnabled;
  final boolean scopedMetaShareEnabled;
  final SharedRegistry sharedRegistry;
  final JITContext jitContext;
  // IdentityMap has better lookup performance, when loadFactor is 0.05f, performance is better
  final IdentityMap<Class<?>, TypeInfo> classInfoMap = new IdentityMap<>(64, foryMapLoadFactor);
  final ExtRegistry extRegistry;
  final ConcurrentIdentityMap<Class<?>, TypeDef> typeDefMap;
  // Map for internal type ids (non-user-defined).
  final TypeInfo[] typeIdToTypeInfo;
  // Map for user-registered type ids, keyed by user id.
  final LongMap<TypeInfo> userTypeIdToTypeInfo = new LongMap<>(4, TYPE_ID_MAP_LOAD_FACTOR);
  // Caches for readTypeInfo(ReadContext) - persist between calls to avoid reloading
  // dynamically created classes that can't be found by Class.forName
  private final TypeInfo[] typeInfoCache;
  private boolean registrationFinished;

  protected TypeResolver(
      Config config,
      ClassLoader classLoader,
      SharedRegistry sharedRegistry,
      JITContext jitContext) {
    this.config = config;
    this.sharedRegistry = sharedRegistry;
    this.jitContext = jitContext;
    metaContextShareEnabled = config.isMetaShareEnabled();
    scopedMetaShareEnabled = config.isScopedMetaShareEnabled();
    extRegistry = new ExtRegistry(classLoader, sharedRegistry);
    typeDefMap = sharedRegistry.typeDefMap;
    int length = isCrossLanguage() ? Types.BOUND : INTERNAL_NATIVE_ID_LIMIT;
    typeIdToTypeInfo = new TypeInfo[length];
    typeInfoCache = new TypeInfo[config.maxDepth() + TYPE_INFO_CACHE_DEPTH_SLACK];
    Arrays.fill(typeInfoCache, NIL_TYPE_INFO);
  }

  public final Config getConfig() {
    return config;
  }

  public final ClassLoader getClassLoader() {
    return extRegistry.classLoader;
  }

  @Internal
  public void checkClassForDeserialization(Class<?> cls) {}

  public final SharedRegistry getSharedRegistry() {
    return sharedRegistry;
  }

  public final JITContext getJITContext() {
    return jitContext;
  }

  public final boolean isRegistrationFinished() {
    return registrationFinished;
  }

  protected final void setRegistrationFinished() {
    registrationFinished = true;
  }

  public final boolean isCrossLanguage() {
    return config.isXlang();
  }

  public final boolean isCompatible() {
    return config.isCompatible();
  }

  public final boolean isShareMeta() {
    return metaContextShareEnabled;
  }

  public final boolean trackingRef() {
    return config.trackingRef();
  }

  public final boolean isStringRefIgnored() {
    return config.isStringRefIgnored();
  }

  public final boolean checkClassVersion() {
    return config.checkClassVersion();
  }

  public final Class<? extends Serializer> getDefaultJDKStreamSerializerType() {
    return config.getDefaultJDKStreamSerializerType();
  }

  protected final void checkRegisterAllowed() {
    if (registrationFinished) {
      throw new ForyException(
          "Cannot register class/serializer after registration has been frozen. Please register "
              + "all classes before invoking top-level `serialize/deserialize/copy` methods of "
              + "Fory.");
    }
  }

  /**
   * Registers a class with an auto-assigned user ID.
   *
   * @param type the class to register
   */
  public abstract void register(Class<?> type);

  /**
   * Registers a class with a user-specified ID. Valid ID range is [0, 0xfffffffe] (0xffffffff is
   * reserved for "unset").
   *
   * @param type the class to register
   * @param id the user ID to assign (0-based)
   */
  public abstract void register(Class<?> type, long id);

  /**
   * Registers a class with a namespace and type name for cross-language serialization.
   *
   * @param type the class to register
   * @param namespace the namespace (can be empty if type name has no conflict)
   * @param typeName the type name; must not contain {@code .}
   */
  public abstract void register(Class<?> type, String namespace, String typeName);

  /** Registers a class by name with an auto-assigned user ID. */
  public void register(String className) {
    register(loadClassFromLoader(className));
  }

  /** Registers a class by name with a user-specified ID. */
  public void register(String className, long classId) {
    register(loadClassFromLoader(className), classId);
  }

  /**
   * Registers a class by name with a namespace and type name. The type name must not contain `.`.
   */
  public void register(String className, String namespace, String typeName) {
    register(loadClassFromLoader(className), namespace, typeName);
  }

  /**
   * Registers {@code runtimeType} to use the already-registered metadata and serializer of {@code
   * canonicalType}.
   *
   * <p>This is only for language runtimes where one source type has multiple JVM runtime classes,
   * such as enum or ADT case classes. The resolver owns the runtime class lookup; the caller owns
   * deciding which runtime classes are aliases.
   */
  @Internal
  public final void registerRuntimeTypeAlias(Class<?> runtimeType, Class<?> canonicalType) {
    Preconditions.checkNotNull(runtimeType, "runtimeType");
    Preconditions.checkNotNull(canonicalType, "canonicalType");
    if (runtimeType == canonicalType) {
      return;
    }
    checkRegisterAllowed();
    TypeInfo canonicalInfo = classInfoMap.get(canonicalType);
    Preconditions.checkArgument(
        canonicalInfo != null,
        "Canonical type must be registered before registering a runtime type alias: "
            + canonicalType.getName());
    TypeInfo existingInfo = classInfoMap.get(runtimeType);
    Preconditions.checkArgument(
        existingInfo == null || existingInfo == canonicalInfo,
        "Runtime type is already registered with different type metadata: "
            + runtimeType.getName());
    String runtimeTypeName = runtimeType.getName();
    Class<?> registeredType = extRegistry.registeredClasses.get(runtimeTypeName);
    Preconditions.checkArgument(
        registeredType == null || registeredType == runtimeType,
        "Runtime type alias name is already registered with different class: " + runtimeTypeName);
    String registeredName = extRegistry.registeredClasses.inverse().get(runtimeType);
    Preconditions.checkArgument(
        registeredName == null || registeredName.equals(runtimeTypeName),
        "Runtime type alias is already registered with different name: " + registeredName);
    classInfoMap.put(runtimeType, canonicalInfo);
    extRegistry.registeredClasses.put(runtimeTypeName, runtimeType);
    registerGraalvmClass(runtimeType);
  }

  /**
   * Registers a union type with a user-specified ID and serializer.
   *
   * @param type the union class to register
   * @param id the user ID to assign (0-based)
   * @param serializer serializer for the union
   */
  public abstract void registerUnion(Class<?> type, long id, Serializer<?> serializer);

  /**
   * Registers a union type with a namespace and type name and serializer.
   *
   * @param type the union class to register
   * @param namespace the namespace (can be empty if type name has no conflict)
   * @param typeName the type name
   * @param serializer serializer for the union
   */
  public abstract void registerUnion(
      Class<?> type, String namespace, String typeName, Serializer<?> serializer);

  /** Registers a non-Java enum type with a user-specified ID and serializer. */
  @Internal
  public abstract void registerEnum(Class<?> type, long id, Serializer<?> serializer);

  /** Registers a non-Java enum type with a namespace, type name, and serializer. */
  @Internal
  public abstract void registerEnum(
      Class<?> type, String namespace, String typeName, Serializer<?> serializer);

  /**
   * Returns the runtime-scoped object instantiator for {@code type}.
   *
   * <p>The instantiator follows the normal Java object model used by Fory serializers. Records use
   * their canonical constructor, while ordinary classes use supported empty construction followed
   * by field restoration.
   */
  @Internal
  public final <T> ObjectInstantiator<T> getObjectInstantiator(Class<T> type) {
    return sharedRegistry.getObjectInstantiator(type);
  }

  /**
   * Registers a custom serializer for a type.
   *
   * @param type the class to register
   * @param serializer the serializer instance to use
   */
  public abstract void registerSerializer(Class<?> type, Serializer<?> serializer);

  /**
   * Registers a custom serializer class for a type.
   *
   * @param type the class to register
   * @param serializerClass the serializer class (will be instantiated by Fory)
   */
  public abstract <T> void registerSerializer(
      Class<T> type, Class<? extends Serializer> serializerClass);

  /**
   * Registers a serializer for internal types (those with fixed IDs in the type system). This
   * method is used for built-in types like ArrayList, HashMap, etc.
   *
   * @param type the class to register
   * @param serializer the serializer to use
   */
  public abstract void registerInternalSerializer(Class<?> type, Serializer<?> serializer);

  /**
   * Freezes the mutable registration phase and switches this resolver to the shared read-only
   * registration maps.
   *
   * <p>Before this method runs, registration data lives in the local mutable maps inside {@link
   * ExtRegistry}. The first caller publishes shared registration maps to {@link SharedRegistry};
   * later callers adopt those same maps. This method is idempotent so top-level runtime entry
   * points can call it defensively.
   */
  public final void finishRegistration() {
    if (registrationFinished) {
      return;
    }
    sharedRegistry.setRegistrationIfAbsent(
        extRegistry.registeredClassIdMap, extRegistry.registeredClasses);
    extRegistry.finishRegistration(
        sharedRegistry.getRegisteredClassIdMap(), sharedRegistry.getRegisteredClasses());
    setRegistrationFinished();
  }

  /**
   * Registers a type (if not already registered) and then registers the serializer class.
   *
   * @param type the class to register
   * @param serializerClass the serializer class (will be instantiated by Fory)
   * @param <T> type of class
   */
  public <T> void registerSerializerAndType(
      Class<T> type, Class<? extends Serializer> serializerClass) {
    if (!isRegistered(type)) {
      register(type);
    }
    registerSerializer(type, serializerClass);
  }

  /**
   * Registers a type (if not already registered) and then registers the serializer instance.
   *
   * @param type the class to register
   * @param serializer the serializer instance to use
   */
  public void registerSerializerAndType(Class<?> type, Serializer<?> serializer) {
    if (!isRegistered(type)) {
      register(type);
    }
    registerSerializer(type, serializer);
  }

  /**
   * Whether to track reference for this type. If false, reference tracing of subclasses may be
   * ignored too.
   */
  public final boolean needToWriteRef(TypeRef<?> typeRef) {
    if (!trackingRef()) {
      return false;
    }
    Class<?> cls = typeRef.getRawType();
    if (cls == String.class && !isCrossLanguage()) {
      // for string, ignore `TypeExtMeta` for java native mode
      return !isStringRefIgnored();
    }
    TypeExtMeta meta = typeRef.getTypeExtMeta();
    if (meta != null) {
      return meta.trackingRef();
    }

    TypeInfo typeInfo = classInfoMap.get(cls);
    if (typeInfo == null || typeInfo.serializer == null) {
      // TODO group related logic together for extendability and consistency.
      return !cls.isEnum();
    } else {
      return typeInfo.serializer.needToWriteRef();
    }
  }

  public final boolean needToWriteTypeDef(Serializer serializer) {
    if (!isCompatible()) {
      return false;
    }
    return isStructSerializer(serializer);
  }

  public final boolean needToWriteTypeDef(Class<? extends Serializer> serializerClass) {
    if (!isCompatible()) {
      return false;
    }
    return isStructSerializerClass(serializerClass);
  }

  public abstract boolean isRegistered(Class<?> cls);

  public abstract boolean isRegisteredById(Class<?> cls);

  public abstract boolean isRegisteredByName(Class<?> cls);

  public abstract boolean isBuildIn(Descriptor descriptor);

  @Internal
  public abstract Comparator<Descriptor> getDescriptorComparator();

  protected DescriptorGrouper configureDescriptorGrouper(DescriptorGrouper descriptorGrouper) {
    return descriptorGrouper;
  }

  public boolean usesPrimitiveFieldOrdering(Descriptor descriptor) {
    Class<?> rawType = descriptor.getRawType();
    return TypeUtils.isPrimitive(rawType) || TypeUtils.isBoxed(rawType);
  }

  public boolean isCollectionDescriptor(Descriptor descriptor) {
    return isCollection(descriptor.getRawType());
  }

  public boolean isMapDescriptor(Descriptor descriptor) {
    return isMap(descriptor.getRawType());
  }

  public abstract boolean isMonomorphic(Descriptor descriptor);

  public abstract boolean isMonomorphic(Class<?> clz);

  public abstract TypeInfo getTypeInfo(Class<?> cls);

  public abstract TypeInfo getTypeInfo(Class<?> cls, boolean createIfAbsent);

  public abstract TypeInfo getTypeInfo(Class<?> cls, TypeInfoHolder classInfoHolder);

  /**
   * Writes class info to buffer using the Fory 2.0 unified type system.
   *
   * <p>Encoding:
   *
   * <ul>
   *   <li>ENUM/STRUCT/EXT/UNION (UNBOUND): just the 1-byte type ID
   *   <li>TYPED_ENUM/TYPED_STRUCT/TYPED_EXT/TYPED_UNION: 1-byte type ID + varuint32 userTypeId
   *   <li>COMPATIBLE_STRUCT: 1-byte type ID + shared TypeDef (carries UNBOUND/BY_ID/BY_NAME)
   *   <li>NAMED_ENUM/NAMED_STRUCT/NAMED_EXT/NAMED_UNION: MetaStrings or identity-only shared
   *       TypeDef when meta-share is enabled
   *   <li>Other built-in types: just the 1-byte type ID
   * </ul>
   */
  public final void writeTypeInfo(WriteContext writeContext, TypeInfo typeInfo) {
    MemoryBuffer buffer = writeContext.getBuffer();
    int typeId = typeInfo.getTypeId();
    buffer.writeUInt8(typeId);
    switch (typeId) {
      case Types.TYPED_ENUM:
      case Types.TYPED_STRUCT:
      case Types.TYPED_EXT:
      case Types.TYPED_UNION:
        buffer.writeVarUInt32(typeInfo.userTypeId);
        break;
      case Types.COMPATIBLE_STRUCT:
        writeSharedClassMeta(writeContext, buffer, typeInfo);
        break;
      case Types.NAMED_ENUM:
      case Types.NAMED_STRUCT:
      case Types.NAMED_EXT:
      case Types.NAMED_UNION:
        if (!metaContextShareEnabled) {
          Preconditions.checkNotNull(typeInfo.namespace);
          MetaStringWriter metaStringWriter = writeContext.getMetaStringWriter();
          metaStringWriter.writeMetaString(buffer, typeInfo.namespace);
          Preconditions.checkNotNull(typeInfo.typeName);
          metaStringWriter.writeMetaString(buffer, typeInfo.typeName);
        } else {
          writeSharedClassMeta(writeContext, buffer, typeInfo);
        }
        break;
      default:
        break;
    }
  }

  // Generated exact-class branches call this only after code generation resolves the TypeInfo to a
  // compatible struct id. The wire body stays in writeSharedClassMeta; this helper only skips the
  // generic type-id switch.
  @Internal
  public final void writeCompatibleTypeInfo(
      WriteContext writeContext, MemoryBuffer buffer, TypeInfo typeInfo) {
    assert typeInfo.typeId == Types.COMPATIBLE_STRUCT;
    buffer.writeUInt8(Types.COMPATIBLE_STRUCT);
    writeSharedClassMeta(writeContext, buffer, typeInfo);
  }

  private static boolean isCompatibleStructTypeId(int typeId) {
    return typeId == Types.COMPATIBLE_STRUCT;
  }

  static int toUserTypeId(long userTypeId) {
    Preconditions.checkArgument(
        userTypeId >= 0 && userTypeId <= MAX_USER_TYPE_ID,
        "User type id must be in range [0, 0xfffffffe]");
    return (int) userTypeId;
  }

  /**
   * Native code for ClassResolver.writeTypeInfo is too big to inline, so inline it manually.
   *
   * <p>See `already compiled into a big method` in <a
   * href="https://wiki.openjdk.org/display/HotSpot/Server+Compiler+Inlining+Messages">Server+Compiler+Inlining+Messages</a>
   */
  // Note: Thread safe for jit thread to call.
  public Expression writeClassExpr(
      Expression classResolverRef, Expression buffer, Expression classInfo) {
    return new Invoke(classResolverRef, "writeTypeInfo", buffer, classInfo);
  }

  // Note: Thread safe for jit thread to call.
  public Expression writeExactClassExpr(
      Expression classResolverRef,
      Expression writeContext,
      Expression buffer,
      Expression classInfo,
      Class<?> cls) {
    TypeInfo typeInfo = getTypeInfo(cls);
    if (isCompatibleStructTypeId(typeInfo.typeId)) {
      return new Invoke(
          classResolverRef, "writeCompatibleTypeInfo", writeContext, buffer, classInfo);
    }
    return writeClassExpr(classResolverRef, writeContext, classInfo);
  }

  /**
   * Writes shared class metadata using the meta-share protocol. Protocol: If class already written,
   * writes {@code (index << 1) | 1} (reference). If new class, writes {@code (index << 1)} followed
   * by TypeDef bytes.
   *
   * <p>This method is shared between XtypeResolver and ClassResolver.
   */
  protected final void writeSharedClassMeta(WriteContext writeContext, TypeInfo typeInfo) {
    MemoryBuffer buffer = writeContext.getBuffer();
    writeSharedClassMeta(writeContext, buffer, typeInfo);
  }

  private void writeSharedClassMeta(
      WriteContext writeContext, MemoryBuffer buffer, TypeInfo typeInfo) {
    MetaWriteContext metaWriteContext = writeContext.getMetaWriteContext();
    assert metaWriteContext != null : SET_META_WRITE_CONTEXT_MSG;
    IdentityObjectIntMap<Class<?>> classMap = metaWriteContext.classMap;
    int newId = classMap.size;
    int id = classMap.putOrGet(typeInfo.type, newId);
    if (id >= 0) {
      // Reference to previously written type: (index << 1) | 1, LSB=1
      buffer.writeVarUInt32((id << 1) | 1);
    } else {
      // New type: index << 1, LSB=0, followed by TypeDef bytes inline
      buffer.writeVarUInt32(newId << 1);
      TypeDef typeDef = typeInfo.typeDef;
      if (typeDef == null) {
        typeDef = buildTypeDef(typeInfo);
      }
      buffer.writeBytes(typeDef.getEncoded());
    }
  }

  /**
   * Build TypeDef for the given TypeInfo. Used by writeSharedClassMeta when the typeDef is not yet
   * created.
   */
  protected abstract TypeDef buildTypeDef(TypeInfo typeInfo);

  /**
   * Resolves and caches the root target metadata for {@code Fory#deserialize(..., Class)} in a
   * single-slot inline cache.
   */
  @Internal
  public final RootTarget resolveRootTarget(Class<?> type) {
    RootTarget cached = cachedRootTarget;
    if (cached != null && cached.type == type) {
      return cached;
    }
    return resolveRootTargetSlow(type);
  }

  private RootTarget resolveRootTargetSlow(Class<?> type) {
    boolean needsGenerics =
        type.getTypeParameters().length > 0
            || type.isArray()
            || isCollection(type)
            || isMap(type)
            || TypeUtils.isPrimitiveListClass(type)
            || Union.class.isAssignableFrom(type)
            || type == Date.class
            || type == Instant.class
            || type == LocalDateTime.class
            || (SqlTimeSerializers.isSqlModuleAvailable()
                && (type == TypeUtils.SQL_DATE_TYPE.getRawType()
                    || type == TypeUtils.TIMESTAMP_TYPE.getRawType()));
    TypeInfo expectedTypeInfo = null;
    if (type != UnknownStruct.class
        && !type.isInterface()
        && (type.isEnum()
            || (ScalaTypes.SCALA_AVAILABLE && ScalaTypes.isScalaEnumType(type))
            || !ReflectionUtils.isAbstract(type))) {
      expectedTypeInfo = classInfoMap.get(type);
      if (expectedTypeInfo == null || expectedTypeInfo.serializer == null) {
        expectedTypeInfo = getTypeInfo(type);
      }
    }
    GenericType genericType = needsGenerics ? buildGenericType(type) : null;
    RootTarget resolved = new RootTarget(type, expectedTypeInfo, genericType, needsGenerics);
    cachedRootTarget = resolved;
    return resolved;
  }

  /**
   * Reads class info from buffer using the unified type system (dynamic / untyped read).
   *
   * <p>Note: {@link #readTypeInfo(ReadContext, TypeInfo)} is faster and binds {@code UNBOUND}
   * user-defined types to the caller's static target.
   */
  public final TypeInfo readTypeInfo(ReadContext readContext) {
    MemoryBuffer buffer = readContext.getBuffer();
    int depth = readContext.getDepth();
    TypeInfo cachedTypeInfo = typeInfoCache[depth];
    int typeId = buffer.readUInt8();
    TypeInfo typeInfo;
    switch (typeId) {
      case Types.ENUM:
      case Types.STRUCT:
      case Types.EXT:
        throwUnboundDynamicTypeError(typeId);
        return null;
      case Types.UNION:
        typeInfo = getInternalTypeInfoByTypeId(Types.UNION);
        if (typeInfo == null) {
          throwUnboundDynamicTypeError(typeId);
        }
        break;
      case Types.TYPED_ENUM:
      case Types.TYPED_STRUCT:
      case Types.TYPED_EXT:
      case Types.TYPED_UNION:
        typeInfo = readRegisteredTypeInfo(typeId, buffer.readVarUInt32(), cachedTypeInfo);
        break;
      case Types.COMPATIBLE_STRUCT:
        typeInfo = readSharedClassTypeInfoDynamic(readContext, cachedTypeInfo, null);
        return typeInfo.serializer == null ? ensureSerializerForTypeInfo(typeInfo) : typeInfo;
      case Types.NAMED_ENUM:
      case Types.NAMED_STRUCT:
      case Types.NAMED_EXT:
      case Types.NAMED_UNION:
        if (!metaContextShareEnabled) {
          typeInfo = readTypeInfoFromBytes(readContext, cachedTypeInfo, typeId);
        } else {
          typeInfo = readSharedClassTypeInfoDynamic(readContext, cachedTypeInfo, null);
          return typeInfo.serializer == null ? ensureSerializerForTypeInfo(typeInfo) : typeInfo;
        }
        break;
      case Types.LIST:
        typeInfo = readListTypeInfo(readContext);
        break;
      case Types.TIMESTAMP:
        typeInfo = readTimestampTypeInfo(readContext);
        break;
      default:
        typeInfo = Objects.requireNonNull(getInternalTypeInfoByTypeId(typeId));
    }
    if (typeInfo.serializer == null) {
      typeInfo = ensureSerializerForTypeInfo(typeInfo);
    }
    typeInfoCache[depth] = typeInfo;
    return typeInfo;
  }

  /**
   * Read class info from buffer using a target class. Binds {@code UNBOUND} types and adapts
   * compatible/asymmetric schemas to {@code targetClass}.
   */
  public final TypeInfo readTypeInfo(ReadContext readContext, Class<?> targetClass) {
    if (targetClass == null || targetClass == Object.class) {
      return readTypeInfo(readContext);
    }
    if (targetClass == UnknownStruct.class) {
      return readTypeInfoForSkip(readContext);
    }
    if (targetClass.isInterface()
        || (!targetClass.isEnum()
            && !(ScalaTypes.SCALA_AVAILABLE && ScalaTypes.isScalaEnumType(targetClass))
            && ReflectionUtils.isAbstract(targetClass))) {
      return readTypeInfoForPolymorphicTarget(readContext, targetClass);
    }
    TypeInfo expectedTypeInfo = classInfoMap.get(targetClass);
    if (expectedTypeInfo == null) {
      expectedTypeInfo = getTypeInfo(targetClass);
    }
    return readTypeInfo(readContext, expectedTypeInfo);
  }

  /**
   * Read class info from buffer with a pre-resolved static target {@link TypeInfo}. Serves as both
   * the L0 fast-path cache and the static target owner for {@code UNBOUND} and asymmetric reads.
   */
  @CodegenInvoke
  public final TypeInfo readTypeInfo(ReadContext readContext, TypeInfo expectedTypeInfo) {
    if (expectedTypeInfo == null || expectedTypeInfo == NIL_TYPE_INFO) {
      return readTypeInfo(readContext);
    }
    if (expectedTypeInfo.type == UnknownStruct.class) {
      return readTypeInfoForSkip(readContext);
    }
    MemoryBuffer buffer = readContext.getBuffer();
    int typeId = buffer.readUInt8();
    TypeInfo typeInfo;
    switch (typeId) {
      case Types.COMPATIBLE_STRUCT:
        return readSharedClassTypeInfoForTarget(readContext, expectedTypeInfo);
      case Types.ENUM:
        typeInfo = bindUnboundEnumTarget(expectedTypeInfo);
        break;
      case Types.STRUCT:
        typeInfo = bindUnboundStructTarget(expectedTypeInfo);
        break;
      case Types.EXT:
        typeInfo = bindUnboundExtTarget(expectedTypeInfo);
        break;
      case Types.UNION:
        typeInfo = bindUnboundUnionTarget(expectedTypeInfo);
        break;
      case Types.TYPED_ENUM:
      case Types.TYPED_STRUCT:
      case Types.TYPED_EXT:
      case Types.TYPED_UNION:
        typeInfo =
            readRegisteredTypeInfoForTarget(typeId, buffer.readVarUInt32(), expectedTypeInfo);
        break;
      case Types.NAMED_ENUM:
      case Types.NAMED_STRUCT:
      case Types.NAMED_EXT:
      case Types.NAMED_UNION:
        if (!metaContextShareEnabled) {
          typeInfo = readTypeInfoFromBytesForTarget(readContext, expectedTypeInfo, typeId);
        } else {
          return readSharedClassTypeInfoForTarget(readContext, expectedTypeInfo);
        }
        break;
      case Types.LIST:
        typeInfo = readListTypeInfo(readContext);
        break;
      case Types.TIMESTAMP:
        typeInfo = readTimestampTypeInfo(readContext);
        break;
      default:
        typeInfo = Objects.requireNonNull(getInternalTypeInfoByTypeId(typeId));
    }
    if (typeInfo.serializer == null) {
      typeInfo = ensureSerializerForTypeInfo(typeInfo);
    }
    return typeInfo;
  }

  /**
   * Read class info from buffer with TypeInfoHolder cache (dynamic / untyped read). Updates the
   * holder on cache miss.
   */
  @CodegenInvoke
  public final TypeInfo readTypeInfo(ReadContext readContext, TypeInfoHolder classInfoHolder) {
    MemoryBuffer buffer = readContext.getBuffer();
    int typeId = buffer.readUInt8();
    TypeInfo cachedTypeInfo = classInfoHolder.typeInfo;
    TypeInfo typeInfo;
    switch (typeId) {
      case Types.ENUM:
      case Types.STRUCT:
      case Types.EXT:
        throwUnboundDynamicTypeError(typeId);
        return null;
      case Types.UNION:
        typeInfo = getInternalTypeInfoByTypeId(Types.UNION);
        if (typeInfo == null) {
          throwUnboundDynamicTypeError(typeId);
        }
        break;
      case Types.TYPED_ENUM:
      case Types.TYPED_STRUCT:
      case Types.TYPED_EXT:
      case Types.TYPED_UNION:
        typeInfo = readRegisteredTypeInfo(typeId, buffer.readVarUInt32(), cachedTypeInfo);
        break;
      case Types.COMPATIBLE_STRUCT:
        typeInfo = readSharedClassTypeInfoDynamic(readContext, cachedTypeInfo, classInfoHolder);
        return typeInfo.serializer == null ? ensureSerializerForTypeInfo(typeInfo) : typeInfo;
      case Types.NAMED_ENUM:
      case Types.NAMED_STRUCT:
      case Types.NAMED_EXT:
      case Types.NAMED_UNION:
        if (!metaContextShareEnabled) {
          typeInfo = readTypeInfoFromBytes(readContext, cachedTypeInfo, typeId);
        } else {
          typeInfo = readSharedClassTypeInfoDynamic(readContext, cachedTypeInfo, classInfoHolder);
          return typeInfo.serializer == null ? ensureSerializerForTypeInfo(typeInfo) : typeInfo;
        }
        break;
      case Types.LIST:
        typeInfo = readListTypeInfo(readContext);
        break;
      case Types.TIMESTAMP:
        typeInfo = readTimestampTypeInfo(readContext);
        break;
      default:
        typeInfo = Objects.requireNonNull(getInternalTypeInfoByTypeId(typeId));
    }
    // Do not return internal TypeInfo above before this check: lazy codegen can briefly clear a
    // cached TypeInfo serializer while resolving recursive serializers.
    if (typeInfo.serializer == null) {
      typeInfo = ensureSerializerForTypeInfo(typeInfo);
    }
    if (typeInfo != cachedTypeInfo) {
      classInfoHolder.typeInfo = typeInfo;
    }
    return typeInfo;
  }

  private TypeInfo readTypeInfoForPolymorphicTarget(ReadContext readContext, Class<?> targetClass) {
    MemoryBuffer buffer = readContext.getBuffer();
    int depth = readContext.getDepth();
    TypeInfo cachedTypeInfo = typeInfoCache[depth];
    int typeId = buffer.readUInt8();
    TypeInfo typeInfo;
    switch (typeId) {
      case Types.ENUM:
      case Types.STRUCT:
      case Types.EXT:
        throwUnboundDynamicTypeError(typeId);
        return null;
      case Types.UNION:
        typeInfo = getInternalTypeInfoByTypeId(Types.UNION);
        if (typeInfo == null) {
          throwUnboundDynamicTypeError(typeId);
        }
        break;
      case Types.TYPED_ENUM:
      case Types.TYPED_STRUCT:
      case Types.TYPED_EXT:
      case Types.TYPED_UNION:
        typeInfo = readRegisteredTypeInfo(typeId, buffer.readVarUInt32(), cachedTypeInfo);
        break;
      case Types.COMPATIBLE_STRUCT:
        typeInfo = readSharedClassMeta(readContext, targetClass, cachedTypeInfo);
        return typeInfo.serializer == null ? ensureSerializerForTypeInfo(typeInfo) : typeInfo;
      case Types.NAMED_ENUM:
      case Types.NAMED_STRUCT:
      case Types.NAMED_EXT:
      case Types.NAMED_UNION:
        if (!metaContextShareEnabled) {
          typeInfo = readTypeInfoFromBytes(readContext, cachedTypeInfo, typeId);
        } else {
          typeInfo = readSharedClassMeta(readContext, targetClass, cachedTypeInfo);
          return typeInfo.serializer == null ? ensureSerializerForTypeInfo(typeInfo) : typeInfo;
        }
        break;
      case Types.LIST:
        typeInfo = readListTypeInfo(readContext);
        break;
      case Types.TIMESTAMP:
        typeInfo = readTimestampTypeInfo(readContext);
        break;
      default:
        typeInfo = Objects.requireNonNull(getInternalTypeInfoByTypeId(typeId));
    }
    if (typeInfo.serializer == null) {
      typeInfo = ensureSerializerForTypeInfo(typeInfo);
    }
    typeInfoCache[depth] = typeInfo;
    return typeInfo;
  }

  private TypeInfo readTypeInfoForSkip(ReadContext readContext) {
    MemoryBuffer buffer = readContext.getBuffer();
    int typeId = buffer.readUInt8();
    TypeInfo typeInfo;
    switch (typeId) {
      case Types.COMPATIBLE_STRUCT:
        return readSharedClassTypeInfoForSkip(readContext);
      case Types.ENUM:
        return getUnknownEnumTypeInfo();
      case Types.UNION:
        typeInfo = getInternalTypeInfoByTypeId(Types.UNION);
        if (typeInfo != null) {
          return typeInfo;
        }
        throwUnboundDynamicTypeError(typeId);
        return null;
      case Types.STRUCT:
      case Types.EXT:
        throw new DeserializationException(
            "Cannot skip non-evolving unbound type " + typeId + " without schema metadata");
      case Types.TYPED_ENUM:
        {
          int userTypeId = buffer.readVarUInt32();
          TypeInfo registered = userTypeIdToTypeInfo.get(userTypeId);
          return registered != null ? ensureSerializer(registered) : getUnknownEnumTypeInfo();
        }
      case Types.TYPED_UNION:
        {
          int userTypeId = buffer.readVarUInt32();
          TypeInfo registered = userTypeIdToTypeInfo.get(userTypeId);
          if (registered != null) {
            return ensureSerializer(registered);
          }
          typeInfo = getInternalTypeInfoByTypeId(Types.UNION);
          if (typeInfo != null) {
            return typeInfo;
          }
          throwUnboundDynamicTypeError(typeId);
          return null;
        }
      case Types.TYPED_STRUCT:
      case Types.TYPED_EXT:
        typeInfo = readRegisteredTypeInfo(typeId, buffer.readVarUInt32(), NIL_TYPE_INFO);
        break;
      case Types.NAMED_ENUM:
      case Types.NAMED_STRUCT:
      case Types.NAMED_EXT:
      case Types.NAMED_UNION:
        if (!metaContextShareEnabled) {
          typeInfo = readTypeInfoFromBytesForSkip(readContext, typeId);
        } else {
          return readSharedClassTypeInfoForSkip(readContext);
        }
        break;
      case Types.LIST:
        typeInfo = readListTypeInfo(readContext);
        break;
      case Types.TIMESTAMP:
        typeInfo = readTimestampTypeInfo(readContext);
        break;
      default:
        typeInfo = Objects.requireNonNull(getInternalTypeInfoByTypeId(typeId));
    }
    return ensureSerializer(typeInfo);
  }

  private TypeInfo ensureSerializer(TypeInfo typeInfo) {
    return typeInfo.serializer == null ? ensureSerializerForTypeInfo(typeInfo) : typeInfo;
  }

  private TypeInfo getUnknownEnumTypeInfo() {
    TypeInfo info = classInfoMap.get(UnknownClass.UnknownEnum.class);
    if (info == null || info.serializer == null) {
      info =
          new TypeInfo(
              UnknownClass.UnknownEnum.class,
              null,
              null,
              new UnknownClassSerializers.UnknownEnumSerializer(this),
              Types.ENUM,
              INVALID_USER_TYPE_ID,
              Types.IDENTITY_UNBOUND);
      classInfoMap.put(UnknownClass.UnknownEnum.class, info);
    }
    return info;
  }

  private TypeInfo bindUnboundEnumTarget(TypeInfo expectedTypeInfo) {
    if (Types.isEnumType(expectedTypeInfo.typeId) || expectedTypeInfo.type.isEnum()) {
      return expectedTypeInfo;
    }
    throw new DeserializationException(
        "Wire type ENUM (UNBOUND) does not match target " + expectedTypeInfo.type.getName());
  }

  private TypeInfo bindUnboundStructTarget(TypeInfo expectedTypeInfo) {
    if (Types.isStructType(expectedTypeInfo.typeId)) {
      return expectedTypeInfo;
    }
    throw new DeserializationException(
        "Wire type STRUCT (UNBOUND) does not match target " + expectedTypeInfo.type.getName());
  }

  private TypeInfo bindUnboundExtTarget(TypeInfo expectedTypeInfo) {
    if (Types.isExtType(expectedTypeInfo.typeId) || expectedTypeInfo.type.isArray()) {
      return expectedTypeInfo;
    }
    throw new DeserializationException(
        "Wire type EXT (UNBOUND) does not match target " + expectedTypeInfo.type.getName());
  }

  private TypeInfo bindUnboundUnionTarget(TypeInfo expectedTypeInfo) {
    if (Types.isUnionType(expectedTypeInfo.typeId)
        || org.apache.fory.type.union.Union.class.isAssignableFrom(expectedTypeInfo.type)) {
      return expectedTypeInfo;
    }
    throw new DeserializationException(
        "Wire type UNION (UNBOUND) does not match target " + expectedTypeInfo.type.getName());
  }

  private void throwUnboundDynamicTypeError(int typeId) {
    String msg =
        "Cannot deserialize unbound wire type "
            + typeId
            + " without a static target type. Pass the target Class/TypeRef to deserialize(...) "
            + "or register the type.";
    if (isCrossLanguage()) {
      throw new ClassUnregisteredException(msg);
    }
    throw new InsecureException(msg);
  }

  /**
   * Rejects writing an unregistered {@code UNBOUND} subclass into a non-evolving typed field where
   * the reader would bind the declared base class and leave subclass fields unread in the stream.
   */
  @CodegenInvoke
  public final void checkNonEvolvingUnboundSubclass(
      Class<?> declaredClass, TypeInfo actualTypeInfo) {
    if (!isCompatible()
        && actualTypeInfo.isUnbound()
        && actualTypeInfo.type != declaredClass
        && declaredClass != Object.class) {
      throwNonEvolvingUnboundSubclassError(declaredClass, actualTypeInfo.type);
    }
  }

  private void throwNonEvolvingUnboundSubclassError(Class<?> declaredClass, Class<?> actualClass) {
    String msg =
        "Cannot serialize unregistered subclass "
            + actualClass.getName()
            + " for non-evolving declared field type "
            + declaredClass.getName()
            + ". Register "
            + actualClass.getName()
            + " or enable compatible mode.";
    if (isCrossLanguage()) {
      throw new ClassUnregisteredException(msg);
    }
    throw new InsecureException(msg);
  }

  private TypeInfo readRegisteredTypeInfo(int typeId, int userTypeId, TypeInfo cachedTypeInfo) {
    TypeInfo typeInfo = cachedTypeInfo;
    if (typeInfo.typeId != typeId || typeInfo.userTypeId != userTypeId) {
      typeInfo = userTypeIdToTypeInfo.get(userTypeId);
      if (typeInfo == null) {
        String msg = "User type id " + Integer.toUnsignedString(userTypeId) + " is not registered";
        if (isCrossLanguage()) {
          throw new ClassUnregisteredException(msg);
        }
        throw new InsecureException(msg);
      }
    }
    return typeInfo;
  }

  private TypeInfo readRegisteredTypeInfoForTarget(
      int typeId, int userTypeId, TypeInfo expectedTypeInfo) {
    if (expectedTypeInfo.typeId == typeId && expectedTypeInfo.userTypeId == userTypeId) {
      return expectedTypeInfo;
    }
    TypeInfo registered = userTypeIdToTypeInfo.get(userTypeId);
    if (registered != null) {
      return registered;
    }
    // Asymmetric non-evolving registration: sender registered by ID, receiver did not register.
    if (matchesNonEvolvingCategory(typeId, expectedTypeInfo)) {
      return expectedTypeInfo;
    }
    throw new DeserializationException(
        "Unregistered wire type "
            + typeId
            + " (userTypeId="
            + Integer.toUnsignedString(userTypeId)
            + ") does not match expected target "
            + expectedTypeInfo.type.getName());
  }

  private static boolean matchesNonEvolvingCategory(int wireTypeId, TypeInfo expectedTypeInfo) {
    int expectedTypeId = expectedTypeInfo.typeId;
    int wireCategory = Types.stripUserIdentity(wireTypeId);
    int expectedCategory = Types.stripUserIdentity(expectedTypeId);
    if (wireCategory == expectedCategory) {
      return true;
    }
    return Types.isStructType(wireTypeId) && Types.isStructType(expectedTypeId);
  }

  /**
   * Read class info from bytes with cache optimization. Uses the cached namespace and type name
   * bytes to avoid map lookups when the class is the same as the cached one.
   */
  protected final TypeInfo readTypeInfoFromBytes(
      ReadContext readContext, TypeInfo typeInfoCache, int header) {
    MemoryBuffer buffer = readContext.getBuffer();
    EncodedMetaString typeNameBytesCache = typeInfoCache != null ? typeInfoCache.typeName : null;
    EncodedMetaString namespaceBytes;
    EncodedMetaString simpleClassNameBytes;

    MetaStringReader metaStringReader = readContext.getMetaStringReader();
    if (typeNameBytesCache != null) {
      // Use cache for faster comparison
      EncodedMetaString packageNameBytesCache = typeInfoCache.namespace;
      namespaceBytes = metaStringReader.readMetaString(buffer, packageNameBytesCache);
      assert packageNameBytesCache != null;
      simpleClassNameBytes = metaStringReader.readMetaString(buffer, typeNameBytesCache);

      // MetaStringReader returns the provided cache object only when the wire identity matches. A
      // big meta string's hash is its complete identity and is validated before first publication.
      if (typeNameBytesCache == simpleClassNameBytes && packageNameBytesCache == namespaceBytes) {
        return typeInfoCache;
      }
    } else {
      // No cache available, read fresh
      namespaceBytes = metaStringReader.readMetaString(buffer);
      simpleClassNameBytes = metaStringReader.readMetaString(buffer);
    }

    // Load class info from bytes (subclass-specific).
    return loadBytesToTypeInfo(header, namespaceBytes, simpleClassNameBytes);
  }

  private TypeInfo readTypeInfoFromBytesForTarget(
      ReadContext readContext, TypeInfo expectedTypeInfo, int wireTypeId) {
    MemoryBuffer buffer = readContext.getBuffer();
    EncodedMetaString typeNameBytesCache = expectedTypeInfo.typeName;
    EncodedMetaString namespaceBytes;
    EncodedMetaString simpleClassNameBytes;
    MetaStringReader metaStringReader = readContext.getMetaStringReader();
    if (typeNameBytesCache != null) {
      EncodedMetaString packageNameBytesCache = expectedTypeInfo.namespace;
      namespaceBytes = metaStringReader.readMetaString(buffer, packageNameBytesCache);
      assert packageNameBytesCache != null;
      simpleClassNameBytes = metaStringReader.readMetaString(buffer, typeNameBytesCache);
      if (typeNameBytesCache == simpleClassNameBytes && packageNameBytesCache == namespaceBytes) {
        return expectedTypeInfo;
      }
    } else {
      namespaceBytes = metaStringReader.readMetaString(buffer);
      simpleClassNameBytes = metaStringReader.readMetaString(buffer);
    }
    TypeInfo resolved =
        loadBytesToTypeInfoIfKnown(wireTypeId, namespaceBytes, simpleClassNameBytes);
    if (resolved != null) {
      return resolved;
    }
    // Asymmetric non-evolving registration: sender registered by name, receiver did not register.
    if (matchesNonEvolvingCategory(wireTypeId, expectedTypeInfo)) {
      return expectedTypeInfo;
    }
    return loadBytesToTypeInfo(wireTypeId, namespaceBytes, simpleClassNameBytes);
  }

  private TypeInfo readTypeInfoFromBytesForSkip(ReadContext readContext, int wireTypeId) {
    MemoryBuffer buffer = readContext.getBuffer();
    MetaStringReader metaStringReader = readContext.getMetaStringReader();
    EncodedMetaString namespaceBytes = metaStringReader.readMetaString(buffer);
    EncodedMetaString simpleClassNameBytes = metaStringReader.readMetaString(buffer);
    TypeInfo resolved =
        loadBytesToTypeInfoIfKnown(wireTypeId, namespaceBytes, simpleClassNameBytes);
    if (resolved != null) {
      return resolved;
    }
    if (wireTypeId == Types.NAMED_ENUM) {
      return getUnknownEnumTypeInfo();
    }
    if (wireTypeId == Types.NAMED_UNION) {
      TypeInfo unionInfo = getInternalTypeInfoByTypeId(Types.UNION);
      if (unionInfo != null) {
        return unionInfo;
      }
    }
    return loadBytesToTypeInfo(wireTypeId, namespaceBytes, simpleClassNameBytes);
  }

  /**
   * Resolves a wire `(namespace, typeName)` pair if it is already registered or loadable under
   * non-strict native mode, returning {@code null} instead of throwing when unregistered so static
   * target / compatible-skip callers can handle asymmetric registration without exception overhead.
   */
  protected TypeInfo loadBytesToTypeInfoIfKnown(
      int typeId, EncodedMetaString namespaceBytes, EncodedMetaString simpleClassNameBytes) {
    return null;
  }

  public final TypeInfo readSharedClassMeta(ReadContext readContext, Class<?> targetClass) {
    return readSharedClassMeta(readContext, targetClass, null);
  }

  private TypeInfo readSharedClassMeta(
      ReadContext readContext, Class<?> targetClass, TypeInfo cachedTypeInfo) {
    TypeInfo typeInfo =
        readSharedClassTypeInfoDynamic(readContext, cachedTypeInfo, null, targetClass);
    Class<?> readClass = typeInfo.getType();
    if (targetClass != null && targetClass != readClass) {
      return getTargetTypeInfo(typeInfo, targetClass);
    }
    return typeInfo;
  }

  private TypeInfo readSharedClassTypeInfoDynamic(
      ReadContext readContext, TypeInfo cachedTypeInfo, TypeInfoHolder classInfoHolder) {
    return readSharedClassTypeInfoDynamic(readContext, cachedTypeInfo, classInfoHolder, null);
  }

  private TypeInfo readSharedClassTypeInfoDynamic(
      ReadContext readContext,
      TypeInfo cachedTypeInfo,
      TypeInfoHolder classInfoHolder,
      Class<?> polymorphicTarget) {
    MemoryBuffer buffer = readContext.getBuffer();
    MetaReadContext metaReadContext = readContext.getMetaReadContext();
    assert metaReadContext != null : SET_META_READ_CONTEXT_MSG;
    int indexMarker = buffer.readVarUInt32Small14();
    if ((indexMarker & 1) == 1) {
      TypeInfo typeInfo = getMetaReadTypeInfo(metaReadContext, indexMarker >>> 1);
      if (typeInfo.identityKind == Types.IDENTITY_UNBOUND || typeInfo.type == UnknownStruct.class) {
        return checkDynamicSlotSlow(typeInfo);
      }
      return typeInfo;
    }
    long header = buffer.readInt64();
    long headerHash = TypeDef.headerHash(header);
    // Keep the L0 inline hit path compact so HotSpot C2 inlines it into readTypeInfo/readRootRef.
    // Entries stored in typeInfoCache/classInfoHolder are already validated as dynamic-safe.
    if (cachedTypeInfo != null && cachedTypeInfo.localHeaderHash == headerHash) {
      TypeDef.skipTypeDef(buffer, header);
      addMetaReadTypeInfo(metaReadContext, cachedTypeInfo);
      return cachedTypeInfo;
    }
    return readSharedClassTypeInfoDynamicSlow(
        readContext,
        buffer,
        metaReadContext,
        header,
        headerHash,
        cachedTypeInfo,
        classInfoHolder,
        polymorphicTarget);
  }

  private TypeInfo checkDynamicSlotSlow(TypeInfo typeInfo) {
    if (typeInfo.isUnbound()) {
      return handleDynamicUnboundSlot(typeInfo);
    }
    if (typeInfo.type == UnknownStruct.class && !config.deserializeUnknownClass()) {
      throwUnregisteredDynamicWireType(typeInfo);
    }
    return typeInfo;
  }

  private TypeInfo readSharedClassTypeInfoDynamicSlow(
      ReadContext readContext,
      MemoryBuffer buffer,
      MetaReadContext metaReadContext,
      long header,
      long headerHash,
      TypeInfo cachedTypeInfo,
      TypeInfoHolder classInfoHolder,
      Class<?> polymorphicTarget) {
    TypeInfo typeInfo = extRegistry.typeInfoByHeaderHash.get(headerHash);
    boolean cacheTypeInfo = true;
    if (typeInfo != null) {
      TypeDef.skipTypeDef(buffer, header);
    } else {
      typeInfo = readSharedTypeDefInfoDynamic(buffer, header, headerHash, polymorphicTarget);
      cacheTypeInfo = extRegistry.typeInfoByHeaderHash.get(headerHash) == typeInfo;
    }
    if (typeInfo.isUnbound()) {
      addMetaReadTypeInfo(metaReadContext, typeInfo);
      return handleDynamicUnboundSlot(typeInfo);
    }
    if (typeInfo.type == UnknownStruct.class && !config.deserializeUnknownClass()) {
      addMetaReadTypeInfo(metaReadContext, typeInfo);
      throwUnregisteredDynamicWireType(typeInfo);
    }
    if (cacheTypeInfo && typeInfo != cachedTypeInfo) {
      if (classInfoHolder == null) {
        typeInfoCache[readContext.getDepth()] = typeInfo;
      } else {
        classInfoHolder.typeInfo = typeInfo;
      }
    }
    addMetaReadTypeInfo(metaReadContext, typeInfo);
    return typeInfo;
  }

  private TypeInfo handleDynamicUnboundSlot(TypeInfo slot) {
    if (config.isDeserializeUnknownClassExplicitlyEnabled()) {
      return ensureUnknownStructSerializer(slot);
    }
    throwUnboundDynamicTypeError(Types.COMPATIBLE_STRUCT);
    return null;
  }

  private void throwUnregisteredDynamicWireType(TypeInfo slot) {
    String name = slot.typeDef != null ? slot.typeDef.getClassName() : "unknown";
    if (isCrossLanguage()) {
      throw new ClassUnregisteredException(name);
    }
    throw new InsecureException(String.format("Class %s is not registered.", name));
  }

  private TypeInfo readSharedClassTypeInfoForSkip(ReadContext readContext) {
    MemoryBuffer buffer = readContext.getBuffer();
    MetaReadContext metaReadContext = readContext.getMetaReadContext();
    assert metaReadContext != null : SET_META_READ_CONTEXT_MSG;
    int indexMarker = buffer.readVarUInt32Small14();
    if ((indexMarker & 1) == 1) {
      TypeInfo slot = getMetaReadTypeInfo(metaReadContext, indexMarker >>> 1);
      return slot.isUnbound() ? ensureUnknownStructSerializer(slot) : ensureSerializer(slot);
    }
    long header = buffer.readInt64();
    long headerHash = TypeDef.headerHash(header);
    TypeInfo typeInfo = extRegistry.typeInfoByHeaderHash.get(headerHash);
    if (typeInfo != null) {
      TypeDef.skipTypeDef(buffer, header);
      addMetaReadTypeInfo(metaReadContext, typeInfo);
      return typeInfo.isUnbound()
          ? ensureUnknownStructSerializer(typeInfo)
          : ensureSerializer(typeInfo);
    }
    TypeDef cachedWireDef = sharedRegistry.remoteTypeDefByHeaderHash.get(headerHash);
    if (cachedWireDef != null) {
      TypeDef.skipTypeDef(buffer, header);
      typeInfo =
          cachedWireDef.isUnbound()
              ? cacheWireUnboundTypeInfo(cachedWireDef, headerHash)
              : buildCachedMetaSharedTypeInfo(cachedWireDef);
      addMetaReadTypeInfo(metaReadContext, typeInfo);
      return typeInfo.isUnbound()
          ? ensureUnknownStructSerializer(typeInfo)
          : ensureSerializer(typeInfo);
    }
    TypeDef remoteTypeDef = TypeDef.readTypeDef(this, buffer, header);
    if (remoteTypeDef.isUnbound()) {
      typeInfo =
          buildCheckedUnboundWireTypeInfo(
              remoteTypeDef, SharedRegistry.ANONYMOUS_UNBOUND_QUOTA_KEY);
      addMetaReadTypeInfo(metaReadContext, typeInfo);
      return ensureUnknownStructSerializer(typeInfo);
    }
    if (remoteTypeDef.getClassSpec().type == UnknownStruct.class) {
      // Unregistered BY_ID/BY_NAME struct being skipped in a removed field: skip safely even if
      // deserializeUnknownClass is false.
      typeInfo = buildCheckedSkipUnknownTypeInfo(remoteTypeDef);
      addMetaReadTypeInfo(metaReadContext, typeInfo);
      return ensureSerializer(typeInfo);
    }
    typeInfo = buildCheckedMetaSharedTypeInfo(remoteTypeDef);
    addMetaReadTypeInfo(metaReadContext, typeInfo);
    return ensureSerializer(typeInfo);
  }

  private TypeInfo readSharedClassTypeInfoForTarget(
      ReadContext readContext, TypeInfo expectedTypeInfo) {
    MemoryBuffer buffer = readContext.getBuffer();
    MetaReadContext metaReadContext = readContext.getMetaReadContext();
    assert metaReadContext != null : SET_META_READ_CONTEXT_MSG;
    int indexMarker = buffer.readVarUInt32Small14();
    if ((indexMarker & 1) == 1) {
      TypeInfo slot = getMetaReadTypeInfo(metaReadContext, indexMarker >>> 1);
      long expectedHash = expectedTypeInfo.localHeaderHash;
      // L0 back-ref hit: exact target match OR same 52-bit schema hash (handles Point2D/Vector2D
      // hash sharing cleanly by returning expectedTypeInfo instead of slot).
      if (slot == expectedTypeInfo
          || (expectedHash != -1L && slot.localHeaderHash == expectedHash)) {
        return expectedTypeInfo.serializer != null
            ? expectedTypeInfo
            : ensureSerializerForTypeInfo(expectedTypeInfo);
      }
      return resolveTargetFromSlot(slot, expectedTypeInfo);
    }
    long header = buffer.readInt64();
    long headerHash = TypeDef.headerHash(header);
    // L0 inline local hit: 1 primitive compare, skip body, 0 map lookup, 0 allocation.
    if (headerHash == expectedTypeInfo.localHeaderHash) {
      TypeDef.skipTypeDef(buffer, header);
      addMetaReadTypeInfo(metaReadContext, expectedTypeInfo);
      return expectedTypeInfo.serializer != null
          ? expectedTypeInfo
          : ensureSerializerForTypeInfo(expectedTypeInfo);
    }
    return readSharedClassTypeInfoForTargetSlow(
        readContext, buffer, metaReadContext, header, headerHash, expectedTypeInfo);
  }

  private TypeInfo readSharedClassTypeInfoForTargetSlow(
      ReadContext readContext,
      MemoryBuffer buffer,
      MetaReadContext metaReadContext,
      long header,
      long headerHash,
      TypeInfo expectedTypeInfo) {
    // L2 per-target adapted hit: tiny primitive-long linear array on expectedTypeInfo (0 alloc).
    TypeInfo.AdaptedTypeInfo[] adapted = expectedTypeInfo.adaptedByHash;
    if (adapted != null) {
      for (int i = 0; i < adapted.length; i++) {
        TypeInfo.AdaptedTypeInfo entry = adapted[i];
        if (entry.headerHash == headerHash) {
          TypeDef.skipTypeDef(buffer, header);
          addMetaReadTypeInfo(metaReadContext, entry.wireTypeInfo);
          TypeInfo result = entry.adaptedTypeInfo;
          return result.serializer != null ? result : ensureSerializerForTypeInfo(result);
        }
      }
    }
    Class<?> targetClass = expectedTypeInfo.type;
    // Lazily populate localHeaderHash once on first read for this target so all later reads hit L0.
    if (expectedTypeInfo.localHeaderHash == -1L
        && !UnknownClass.class.isAssignableFrom(TypeUtils.getComponentIfArray(targetClass))
        && !targetClass.isInterface()
        && (targetClass.isEnum() || !ReflectionUtils.isAbstract(targetClass))) {
      TypeDef localDef = ensureLocalTypeDef(expectedTypeInfo);
      if (localDef != null && expectedTypeInfo.localHeaderHash == headerHash) {
        TypeDef.skipTypeDef(buffer, header);
        // Publish concrete local owner to hash cache ONLY when registered (non-UNBOUND); UNBOUND
        // concrete classes must never occupy the global hash map (Point2D vs Vector2D isolation).
        if (!expectedTypeInfo.isUnbound()) {
          extRegistry.typeInfoByHeaderHash.put(headerHash, expectedTypeInfo);
        }
        addMetaReadTypeInfo(metaReadContext, expectedTypeInfo);
        return ensureSerializer(expectedTypeInfo);
      }
    }
    // Check L1 resolver-local checked wire cache.
    TypeInfo wireTypeInfo = extRegistry.typeInfoByHeaderHash.get(headerHash);
    if (wireTypeInfo != null) {
      TypeDef.skipTypeDef(buffer, header);
      addMetaReadTypeInfo(metaReadContext, wireTypeInfo);
      return adaptWireTypeInfoToTarget(wireTypeInfo, expectedTypeInfo, headerHash, true);
    }
    // Check L1 SharedRegistry checked remote wire cache.
    TypeDef sharedWireDef = sharedRegistry.remoteTypeDefByHeaderHash.get(headerHash);
    if (sharedWireDef != null) {
      TypeDef.skipTypeDef(buffer, header);
      wireTypeInfo =
          sharedWireDef.isUnbound()
              ? cacheWireUnboundTypeInfo(sharedWireDef, headerHash)
              : buildCachedMetaSharedTypeInfo(sharedWireDef);
      addMetaReadTypeInfo(metaReadContext, wireTypeInfo);
      return adaptWireTypeInfoToTarget(wireTypeInfo, expectedTypeInfo, headerHash, true);
    }
    // Cold miss: parse, validate flags/limits/52-bit hash, and check policy.
    TypeDef remoteTypeDef = TypeDef.readTypeDef(this, buffer, header);
    boolean cacheable;
    if (remoteTypeDef.isUnbound()) {
      wireTypeInfo = buildCheckedUnboundWireTypeInfo(remoteTypeDef, targetClass);
      cacheable = extRegistry.typeInfoByHeaderHash.get(headerHash) == wireTypeInfo;
    } else {
      Class<?> resolvedWireClass = loadClassIfKnown(remoteTypeDef.getClassSpec());
      if (resolvedWireClass == null) {
        // Asymmetric registration: sender sent BY_NAME or unregistered BY_ID, receiver did not
        // register the wire type, and caller supplied a concrete target. Do not load unknown
        // class names; validate kind compatibility and adapt field metadata to targetClass.
        if (!remoteTypeDef.isStructSchemaKind()
            && !matchesNonEvolvingCategory(remoteTypeDef.getClassSpec().typeId, expectedTypeInfo)) {
          throw new DeserializationException(
              "Remote metadata type "
                  + remoteTypeDef.getClassName()
                  + " does not match expected type "
                  + targetClass.getName());
        }
        wireTypeInfo = buildCheckedSkipUnknownTypeInfo(remoteTypeDef);
        cacheable = extRegistry.typeInfoByHeaderHash.get(headerHash) == wireTypeInfo;
      } else {
        checkTargetTypeDefForConcreteTarget(remoteTypeDef, resolvedWireClass, expectedTypeInfo);
        wireTypeInfo = buildCheckedMetaSharedTypeInfo(remoteTypeDef);
        cacheable = extRegistry.typeInfoByHeaderHash.get(headerHash) == wireTypeInfo;
        if (cacheable && !wireTypeInfo.isUnbound() && wireTypeInfo.type != UnknownStruct.class) {
          typeInfoCache[readContext.getDepth()] = wireTypeInfo;
        }
      }
    }
    addMetaReadTypeInfo(metaReadContext, wireTypeInfo);
    return adaptWireTypeInfoToTarget(wireTypeInfo, expectedTypeInfo, headerHash, cacheable);
  }

  private TypeInfo resolveTargetFromSlot(TypeInfo slot, TypeInfo expectedTypeInfo) {
    long slotHash = slot.localHeaderHash;
    if (expectedTypeInfo.localHeaderHash == -1L) {
      ensureLocalTypeDef(expectedTypeInfo);
      if (slotHash != -1L && expectedTypeInfo.localHeaderHash == slotHash) {
        return ensureSerializer(expectedTypeInfo);
      }
    }
    if (slotHash != -1L) {
      TypeInfo.AdaptedTypeInfo[] adapted = expectedTypeInfo.adaptedByHash;
      if (adapted != null) {
        for (int i = 0; i < adapted.length; i++) {
          TypeInfo.AdaptedTypeInfo entry = adapted[i];
          if (entry.headerHash == slotHash) {
            TypeInfo result = entry.adaptedTypeInfo;
            return result.serializer == null ? ensureSerializerForTypeInfo(result) : result;
          }
        }
      }
    }
    boolean cacheable =
        slotHash != -1L
            && (slot.type != UnknownStruct.class
                || extRegistry.typeInfoByHeaderHash.get(slotHash) == slot);
    return adaptWireTypeInfoToTarget(slot, expectedTypeInfo, slotHash, cacheable);
  }

  private TypeInfo adaptWireTypeInfoToTarget(
      TypeInfo wireTypeInfo, TypeInfo expectedTypeInfo, long headerHash, boolean cacheable) {
    Class<?> targetClass = expectedTypeInfo.type;
    Class<?> wireClass = wireTypeInfo.type;
    // Polymorphic or exact registered match ONLY when wire carried an explicit identity
    // (BY_ID/BY_NAME). An UNBOUND slot carries no nominal class identity and always binds to
    // targetClass.
    if (!wireTypeInfo.isUnbound()
        && wireClass != null
        && (wireClass == targetClass
            || (!UnknownClass.isUnknowClass(wireClass)
                && targetClass.isAssignableFrom(wireClass)))) {
      TypeInfo resolved = ensureSerializer(wireTypeInfo);
      if (cacheable && headerHash != -1L) {
        putAdaptedTypeInfo(expectedTypeInfo, headerHash, wireTypeInfo, resolved);
      }
      return resolved;
    }
    TypeDef remoteTypeDef = wireTypeInfo.typeDef;
    if (remoteTypeDef == null) {
      throw new DeserializationException(
          "Remote metadata type "
              + (wireClass == null ? "unknown" : wireClass.getName())
              + " does not match expected type "
              + targetClass.getName());
    }
    // Identity-only non-struct NAMED_* TypeDef with unregistered remote name: asymmetric fallback
    // to expectedTypeInfo if category matches.
    if (!remoteTypeDef.isStructSchemaKind()) {
      if (wireClass == UnknownStruct.class
          && matchesNonEvolvingCategory(remoteTypeDef.getClassSpec().typeId, expectedTypeInfo)) {
        TypeInfo resolved = ensureSerializer(expectedTypeInfo);
        if (cacheable && headerHash != -1L) {
          putAdaptedTypeInfo(expectedTypeInfo, headerHash, wireTypeInfo, resolved);
        }
        return resolved;
      }
      throw new DeserializationException(
          "Remote metadata type "
              + (wireClass == null ? remoteTypeDef.getClassName() : wireClass.getName())
              + " does not match expected type "
              + targetClass.getName());
    }
    // Non-evolving NAMED_STRUCT identity-only TypeDef (0 fields): bind directly to targetClass
    // when fields are absent and target is a struct.
    if (!remoteTypeDef.isCompatible() && remoteTypeDef.getFieldsInfo().isEmpty()) {
      TypeInfo resolved = ensureSerializer(expectedTypeInfo);
      if (cacheable && headerHash != -1L) {
        putAdaptedTypeInfo(expectedTypeInfo, headerHash, wireTypeInfo, resolved);
      }
      return resolved;
    }
    // Isomorphic fast-path promotion: if remote fields match targetClass's local schema
    // field-for-field (typical for asymmetric registration), bind targetClass's fast direct
    // serializer instead of generating a compatible adapter.
    TypeDef localTypeDef = ensureLocalTypeDef(expectedTypeInfo);
    TypeInfo localWithSerializer = ensureSerializer(expectedTypeInfo);
    if (localTypeDef != null
        && isStructSerializer(localWithSerializer.serializer)
        && remoteTypeDef.isIsomorphicFields(localTypeDef, isCrossLanguage())) {
      if (cacheable && headerHash != -1L) {
        putAdaptedTypeInfo(expectedTypeInfo, headerHash, wireTypeInfo, localWithSerializer);
      }
      return localWithSerializer;
    }
    TypeInfo adapted =
        getMetaSharedTypeInfo(
            remoteTypeDef.replaceRootClassTo(this, targetClass), targetClass, cacheable);
    adapted = ensureSerializer(adapted);
    if (cacheable && headerHash != -1L) {
      putAdaptedTypeInfo(expectedTypeInfo, headerHash, wireTypeInfo, adapted);
    }
    return adapted;
  }

  private void putAdaptedTypeInfo(
      TypeInfo targetTypeInfo, long headerHash, TypeInfo wireTypeInfo, TypeInfo adaptedTypeInfo) {
    TypeInfo.AdaptedTypeInfo[] existing = targetTypeInfo.adaptedByHash;
    int maxVersions = config.maxSchemaVersionsPerType();
    if (existing != null) {
      for (int i = 0; i < existing.length; i++) {
        if (existing[i].headerHash == headerHash) {
          return;
        }
      }
      if (existing.length >= maxVersions) {
        return;
      }
      TypeInfo.AdaptedTypeInfo[] next = new TypeInfo.AdaptedTypeInfo[existing.length + 1];
      System.arraycopy(existing, 0, next, 0, existing.length);
      next[existing.length] =
          new TypeInfo.AdaptedTypeInfo(headerHash, wireTypeInfo, adaptedTypeInfo);
      targetTypeInfo.adaptedByHash = next;
    } else {
      targetTypeInfo.adaptedByHash =
          new TypeInfo.AdaptedTypeInfo[] {
            new TypeInfo.AdaptedTypeInfo(headerHash, wireTypeInfo, adaptedTypeInfo)
          };
    }
  }

  private TypeDef ensureLocalTypeDef(TypeInfo typeInfo) {
    TypeDef typeDef = typeInfo.typeDef;
    if (typeDef != null) {
      return typeDef;
    }
    Class<?> cls = typeInfo.type;
    if (cls == null
        || UnknownClass.class.isAssignableFrom(TypeUtils.getComponentIfArray(cls))
        || cls.isInterface()
        || (!cls.isEnum() && ReflectionUtils.isAbstract(cls))) {
      return null;
    }
    if (typeInfo.serializer == null) {
      typeInfo = ensureSerializerForTypeInfo(typeInfo);
    }
    if (typeInfo.typeDef != null) {
      return typeInfo.typeDef;
    }
    return buildTypeDef(typeInfo);
  }

  private TypeInfo cacheWireUnboundTypeInfo(TypeDef wireTypeDef, long headerHash) {
    TypeInfo existing = extRegistry.typeInfoByHeaderHash.get(headerHash);
    if (existing != null) {
      return existing;
    }
    TypeInfo wireInfo =
        new TypeInfo(
            UnknownStruct.class,
            null,
            null,
            null,
            wireTypeDef.getClassSpec().typeId,
            INVALID_USER_TYPE_ID,
            Types.IDENTITY_UNBOUND);
    wireInfo.setTypeDef(wireTypeDef);
    extRegistry.typeInfoByHeaderHash.put(headerHash, wireInfo);
    return wireInfo;
  }

  private TypeInfo buildCheckedUnboundWireTypeInfo(TypeDef remoteTypeDef, Object quotaKey) {
    long headerHash = TypeDef.headerHash(remoteTypeDef.getId());
    TypeInfo wireInfo =
        new TypeInfo(
            UnknownStruct.class,
            null,
            null,
            null,
            remoteTypeDef.getClassSpec().typeId,
            INVALID_USER_TYPE_ID,
            Types.IDENTITY_UNBOUND);
    wireInfo.setTypeDef(remoteTypeDef);
    if (!sharedRegistry.canCacheRemoteTypeDef(remoteTypeDef, quotaKey)) {
      return wireInfo;
    }
    TypeDef cached = sharedRegistry.getOrCreateRemoteTypeDef(remoteTypeDef, quotaKey);
    if (cached != remoteTypeDef) {
      return cacheWireUnboundTypeInfo(cached, headerHash);
    }
    if (sharedRegistry.remoteTypeDefByHeaderHash.containsKey(headerHash)) {
      extRegistry.typeInfoByHeaderHash.put(headerHash, wireInfo);
    }
    return wireInfo;
  }

  private TypeInfo buildCheckedSkipUnknownTypeInfo(TypeDef remoteTypeDef) {
    long headerHash = TypeDef.headerHash(remoteTypeDef.getId());
    Object quotaKey = remoteTypeKey(remoteTypeDef);
    TypeInfo wireInfo =
        new TypeInfo(
            UnknownStruct.class,
            null,
            null,
            new UnknownClassSerializers.UnknownStructSerializer(this, remoteTypeDef),
            remoteTypeDef.getClassSpec().typeId,
            remoteTypeDef.getClassSpec().userTypeId,
            remoteTypeDef.getClassSpec().identityKind);
    wireInfo.setTypeDef(remoteTypeDef);
    if (!sharedRegistry.canCacheRemoteTypeDef(remoteTypeDef, quotaKey)) {
      return wireInfo;
    }
    TypeDef cached = sharedRegistry.getOrCreateRemoteTypeDef(remoteTypeDef, quotaKey);
    if (cached != remoteTypeDef) {
      return buildCachedMetaSharedTypeInfo(cached);
    }
    if (sharedRegistry.remoteTypeDefByHeaderHash.containsKey(headerHash)) {
      extRegistry.typeInfoByHeaderHash.put(headerHash, wireInfo);
    }
    return wireInfo;
  }

  private TypeInfo ensureUnknownStructSerializer(TypeInfo slot) {
    if (slot.type == UnknownStruct.class && slot.serializer != null) {
      return slot;
    }
    TypeDef td = slot.typeDef;
    if (td == null) {
      throwUnboundDynamicTypeError(Types.COMPATIBLE_STRUCT);
    }
    if (slot.type == UnknownStruct.class) {
      slot.setSerializer(this, new UnknownClassSerializers.UnknownStructSerializer(this, td));
      return slot;
    }
    // Slot was an L0 concrete UNBOUND TypeInfo (e.g., Point2D) referenced from a removed field or
    // explicit UnknownStruct dynamic read; materialize an UnknownStruct wrapper without mutating
    // the local Point2D TypeInfo.
    TypeInfo skipInfo =
        new TypeInfo(
            UnknownStruct.class,
            null,
            null,
            new UnknownClassSerializers.UnknownStructSerializer(this, td),
            Types.COMPATIBLE_STRUCT,
            INVALID_USER_TYPE_ID,
            Types.IDENTITY_UNBOUND);
    skipInfo.setTypeDef(td);
    return skipInfo;
  }

  private TypeInfo readSharedTypeDefInfoDynamic(
      MemoryBuffer buffer, long header, long headerHash, Class<?> targetClass) {
    TypeDef typeDef = sharedRegistry.remoteTypeDefByHeaderHash.get(headerHash);
    if (typeDef != null) {
      TypeDef.skipTypeDef(buffer, header);
      return typeDef.isUnbound()
          ? cacheWireUnboundTypeInfo(typeDef, headerHash)
          : buildCachedMetaSharedTypeInfo(typeDef);
    }
    // Local schema resolution belongs to a cache miss. Repeating it before the cache lookups
    // sends every scoped read through the shared TypeDef maps, even after all types are known.
    if (targetClass != null) {
      TypeDef localTypeDef = matchingLocalTypeDef(headerHash, targetClass);
      if (localTypeDef != null) {
        TypeDef.skipTypeDef(buffer, header);
        return getOrCreateLocalTypeInfo(localTypeDef, targetClass);
      }
    }
    typeDef = TypeDef.readTypeDef(this, buffer, header);
    if (typeDef.isUnbound()) {
      return buildCheckedUnboundWireTypeInfo(typeDef, SharedRegistry.ANONYMOUS_UNBOUND_QUOTA_KEY);
    }
    // The target check is needed only for a newly parsed TypeDef, before it can be
    // cached or counted. Cache hits were already accepted; the caller applies target
    // adaptation after resolving TypeInfo.
    if (targetClass != null) {
      checkTargetTypeDef(typeDef, targetClass);
    }
    return buildCheckedMetaSharedTypeInfo(typeDef);
  }

  private void addMetaReadTypeInfo(MetaReadContext metaReadContext, TypeInfo typeInfo) {
    if (!scopedMetaShareEnabled
        && metaReadContext.readTypeInfos.size >= MAX_UNSCOPED_META_READ_SLOTS) {
      throwMetaReadSlotLimitExceeded();
    }
    metaReadContext.readTypeInfos.add(typeInfo);
  }

  private static void throwMetaReadSlotLimitExceeded() {
    throw new InsecureException(
        "Unscoped MetaReadContext exceeded maximum slot limit " + MAX_UNSCOPED_META_READ_SLOTS);
  }

  private static TypeInfo getMetaReadTypeInfo(MetaReadContext metaReadContext, int index) {
    if (index < 0 || index >= metaReadContext.readTypeInfos.size) {
      throw new ForyException("Invalid class metadata reference id " + index);
    }
    TypeInfo typeInfo = metaReadContext.readTypeInfos.get(index);
    if (typeInfo == null) {
      throw new ForyException("Invalid class metadata reference id " + index);
    }
    return typeInfo;
  }

  private TypeInfo getTargetTypeInfo(TypeInfo typeInfo, Class<?> targetClass) {
    TransformedTypeInfo[] infos = extRegistry.transformedTypeInfo.get(targetClass);
    Class<?> readClass = typeInfo.getType();
    long typeDefHeaderHash = transformCacheTypeDefHeaderHash(typeInfo);
    if (infos != null) {
      // It's ok to use loop here since most of case the array size will be 1.
      for (TransformedTypeInfo info : infos) {
        if (info.readClass == readClass && info.typeDefHeaderHash == typeDefHeaderHash) {
          return info.typeInfo;
        }
      }
    }
    return transformTypeInfo(typeInfo, targetClass, typeDefHeaderHash);
  }

  private void checkTargetTypeDef(TypeDef typeDef, Class<?> targetClass) {
    Class<?> readClass = loadClass(typeDef.getClassSpec());
    checkClassForDeserialization(readClass);
    if (!typeDef.isStructSchemaKind()
        && readClass != targetClass
        && !targetClass.isAssignableFrom(readClass)) {
      throw new ForyException(
          "Remote metadata type "
              + readClass.getName()
              + " does not match expected type "
              + targetClass.getName());
    }
  }

  private void checkTargetTypeDefForConcreteTarget(
      TypeDef typeDef, Class<?> readClass, TypeInfo expectedTypeInfo) {
    Class<?> targetClass = expectedTypeInfo.type;
    checkClassForDeserialization(readClass);
    if (!typeDef.isStructSchemaKind()
        && readClass != targetClass
        && !targetClass.isAssignableFrom(readClass)) {
      if (readClass == UnknownStruct.class
          && matchesNonEvolvingCategory(typeDef.getClassSpec().typeId, expectedTypeInfo)) {
        return;
      }
      throw new ForyException(
          "Remote metadata type "
              + readClass.getName()
              + " does not match expected type "
              + targetClass.getName());
    }
  }

  private Class<?> loadClassIfKnown(ClassSpec classSpec) {
    if (classSpec.type != null) {
      return classSpec.type == UnknownStruct.class ? null : classSpec.type;
    }
    String className = classSpec.entireClassName;
    Class<?> cls = extRegistry.registeredClasses.get(className);
    if (cls != null) {
      return cls;
    }
    if (isCrossLanguage() || config.requireClassRegistration()) {
      if (!isCrossLanguage() && DefaultJdkClassAllowList.contains(className)) {
        return loadClass(classSpec);
      }
      return null;
    }
    if (!checkType(className)) {
      throw new InsecureException(
          String.format("Class %s is forbidden for deserialization.", className));
    }
    DisallowedList.checkNotInDisallowedList(className);
    try {
      return loadClassFromLoader(className);
    } catch (IllegalStateException e) {
      return null;
    }
  }

  private static long transformCacheTypeDefHeaderHash(TypeInfo typeInfo) {
    TypeDef typeDef = typeInfo.getTypeDef();
    return typeDef == null ? 0 : TypeDef.headerHash(typeDef.getId());
  }

  private TypeInfo transformTypeInfo(
      TypeInfo typeInfo, Class<?> targetClass, long typeDefHeaderHash) {
    Class<?> readClass = typeInfo.getType();
    boolean cacheTypeInfo =
        typeInfo.getTypeDef() == null
            || extRegistry.typeInfoByHeaderHash.get(typeDefHeaderHash) == typeInfo;
    TypeInfo newTypeInfo;
    // Select a local schema only once for this source/target cache entry. Target-specific
    // TypeInfo must not replace the source owner in the hash-only metadata cache.
    TypeDef localTypeDef = matchingLocalTypeDef(typeDefHeaderHash, targetClass);
    // Keep assignable target matches cached here. Calling Class.isAssignableFrom for every
    // collection element is a hot-path regression for wildcard/object element targets.
    if (localTypeDef != null) {
      newTypeInfo = createMetaSharedTypeInfo(localTypeDef, targetClass, true);
    } else if (targetClass.isAssignableFrom(readClass)) {
      newTypeInfo = typeInfo;
    } else {
      TypeDef typeDef = typeInfo.getTypeDef();
      if (typeDef == null || !typeDef.isStructSchemaKind()) {
        throw new ForyException(
            "Remote metadata type "
                + readClass.getName()
                + " does not match expected type "
                + targetClass.getName());
      }
      // similar to create serializer for `UnknownStruct`
      newTypeInfo =
          getMetaSharedTypeInfo(
              typeDef.replaceRootClassTo(this, targetClass), targetClass, cacheTypeInfo);
    }
    if (!cacheTypeInfo) {
      return newTypeInfo;
    }
    TransformedTypeInfo[] infos = extRegistry.transformedTypeInfo.get(targetClass);
    int size = infos == null ? 0 : infos.length;
    TransformedTypeInfo[] newInfos = new TransformedTypeInfo[size + 1];
    if (size > 0) {
      System.arraycopy(infos, 0, newInfos, 0, size);
    }
    newInfos[size] = new TransformedTypeInfo(readClass, typeDefHeaderHash, newTypeInfo);
    extRegistry.transformedTypeInfo.put(targetClass, newInfos);
    return newTypeInfo;
  }

  /**
   * Load class info from namespace and type name bytes. Subclasses implement this to resolve the
   * class and create/lookup TypeInfo.
   *
   * <p>Note: This method should NOT create serializers. It's used by both readTypeInfo (which needs
   * serializers) and readClassInternal (which doesn't need serializers). Use {@link
   * #ensureSerializerForTypeInfo} after calling this if a serializer is needed.
   */
  protected abstract TypeInfo loadBytesToTypeInfo(
      EncodedMetaString namespaceBytes, EncodedMetaString simpleClassNameBytes);

  /**
   * Load class info from namespace and type name bytes, with the type id from the stream.
   * Subclasses can override this to use the incoming type id (e.g. NAMED_EXT/NAMED_ENUM).
   */
  protected TypeInfo loadBytesToTypeInfo(
      int typeId, EncodedMetaString namespaceBytes, EncodedMetaString simpleClassNameBytes) {
    return loadBytesToTypeInfo(namespaceBytes, simpleClassNameBytes);
  }

  /**
   * Ensure the TypeInfo has a serializer set. Called after loading class info for deserialization.
   * If the class is abstract/interface or can't be serialized, this may throw an exception.
   *
   * @param typeInfo the class info to ensure has a serializer
   * @return the TypeInfo with serializer set (may be the same instance or a different one)
   */
  protected abstract TypeInfo ensureSerializerForTypeInfo(TypeInfo typeInfo);

  protected TypeInfo readListTypeInfo(ReadContext readContext) {
    return getInternalTypeInfoByTypeId(Types.LIST);
  }

  protected TypeInfo readTimestampTypeInfo(ReadContext readContext) {
    return getInternalTypeInfoByTypeId(Types.TIMESTAMP);
  }

  protected final TypeInfo getInternalTypeInfoByTypeId(int typeId) {
    if (typeId < 0 || typeId >= typeIdToTypeInfo.length) {
      return null;
    }
    return typeIdToTypeInfo[typeId];
  }

  protected void updateTypeInfo(Class<?> cls, TypeInfo typeInfo) {
    // make `extRegistry.registeredClassIdMap` and `classInfoMap` share same classInfo
    // instances.
    classInfoMap.put(cls, typeInfo);
    if (typeInfo.userTypeId != INVALID_USER_TYPE_ID) {
      // serializer will be set lazily in `addSerializer` method if it's null.
      putUserTypeInfo(typeInfo.userTypeId, typeInfo);
    } else {
      if (Types.isUserDefinedType((byte) typeInfo.typeId)) {
        return;
      }
      putInternalTypeInfo(typeInfo.typeId, typeInfo);
    }
  }

  protected final void putInternalTypeInfo(int typeId, TypeInfo typeInfo) {
    typeIdToTypeInfo[typeId] = typeInfo;
  }

  protected final void putUserTypeInfo(int userId, TypeInfo typeInfo) {
    userTypeIdToTypeInfo.put(userId, typeInfo);
  }

  protected final boolean containsUserTypeId(int userId) {
    return userTypeIdToTypeInfo.containsKey(userId);
  }

  final TypeInfo buildMetaSharedTypeInfo(TypeDef typeDef) {
    long headerHash = TypeDef.headerHash(typeDef.getId());
    Class<?> cls = loadClass(typeDef.getClassSpec());
    checkClassForDeserialization(cls);
    TypeDef localTypeDef = matchingLocalTypeDef(headerHash, cls);
    if (localTypeDef != null) {
      return getOrCreateLocalTypeInfo(localTypeDef, cls);
    }
    TypeInfo typeInfo = extRegistry.typeInfoByHeaderHash.get(headerHash);
    return typeInfo != null ? typeInfo : cacheMetaSharedTypeInfo(typeDef, cls);
  }

  private TypeInfo cacheMetaSharedTypeInfo(TypeDef typeDef, Class<?> cls) {
    TypeInfo typeInfo = createMetaSharedTypeInfo(typeDef, cls, true);
    if (cls == UnknownStruct.class || (!typeInfo.isUnbound() && !typeDef.isUnbound())) {
      extRegistry.typeInfoByHeaderHash.put(TypeDef.headerHash(typeDef.getId()), typeInfo);
    }
    return typeInfo;
  }

  private TypeInfo getOrCreateLocalTypeInfo(TypeDef localTypeDef, Class<?> cls) {
    if (localTypeDef.isUnbound()) {
      return createMetaSharedTypeInfo(localTypeDef, cls, true);
    }
    long headerHash = TypeDef.headerHash(localTypeDef.getId());
    TypeInfo typeInfo = extRegistry.typeInfoByHeaderHash.get(headerHash);
    // Reuse the source schema owner across scoped reads. Target adaptations are cached separately
    // in transformedTypeInfo and must not replace this hash-only entry.
    if (typeInfo != null && typeInfo.getType() == cls && typeInfo.getTypeDef() == localTypeDef) {
      return typeInfo;
    }
    return cacheMetaSharedTypeInfo(localTypeDef, cls);
  }

  private TypeInfo buildCachedMetaSharedTypeInfo(TypeDef typeDef) {
    long headerHash = TypeDef.headerHash(typeDef.getId());
    TypeInfo typeInfo = extRegistry.typeInfoByHeaderHash.get(headerHash);
    if (typeInfo != null) {
      return typeInfo;
    }
    // A checked cache entry was bound to this concrete class before publication. Do not reopen
    // class loading or deserialization policy on a header-hash hit.
    return cacheMetaSharedTypeInfo(typeDef, typeDef.getClassSpec().type);
  }

  private TypeInfo createMetaSharedTypeInfo(TypeDef typeDef, Class<?> cls, boolean cacheTypeInfo) {
    TypeInfo typeInfo;
    if (!typeDef.isStructSchemaKind()
        && !UnknownClass.class.isAssignableFrom(TypeUtils.getComponentIfArray(cls))) {
      typeInfo =
          typeDef.getFieldsInfo().isEmpty()
              ? getTypeInfo(cls)
              : getMetaSharedTypeInfo(typeDef, cls, cacheTypeInfo);
    } else if (ClassResolver.useReplaceResolveSerializer(cls)) {
      // For classes with writeReplace/readResolve, use their natural serializer
      // (ReplaceResolveSerializer) instead of CompatibleSerializer
      typeInfo = getTypeInfo(cls);
    } else {
      typeInfo = getMetaSharedTypeInfo(typeDef, cls, cacheTypeInfo);
    }
    return typeInfo;
  }

  private TypeInfo buildCheckedMetaSharedTypeInfo(TypeDef typeDef) {
    Class<?> cls = loadClass(typeDef.getClassSpec());
    // A wire TypeDef may create a compatible serializer; check the class before counting it.
    checkClassForDeserialization(cls);
    TypeDef localTypeDef = matchingLocalTypeDef(TypeDef.headerHash(typeDef.getId()), cls);
    if (localTypeDef != null) {
      // This resolver cache stores the concrete owner selected by the schema hash. Shared remote
      // TypeDef state and schema-version accounting remain untouched for an exact-local match.
      return getOrCreateLocalTypeInfo(localTypeDef, cls);
    }
    Object remoteTypeKey = remoteTypeKey(typeDef);
    if (!sharedRegistry.canCacheRemoteTypeDef(typeDef, remoteTypeKey)) {
      // Overflow still validates compatibility, but must not retain metadata or generate
      // schema-specific classes in a persistent code generator/classloader.
      return createMetaSharedTypeInfo(typeDef, cls, false);
    }
    TypeInfo typeInfo = createMetaSharedTypeInfo(typeDef, cls, true);
    TypeDef cachedTypeDef = sharedRegistry.getOrCreateRemoteTypeDef(typeDef, remoteTypeKey);
    if (cachedTypeDef != typeDef) {
      return cacheMetaSharedTypeInfo(cachedTypeDef, cls);
    }
    long headerHash = TypeDef.headerHash(typeDef.getId());
    // Another resolver sharing the registry can fill the quota while this serializer is built.
    if (sharedRegistry.remoteTypeDefByHeaderHash.containsKey(headerHash)) {
      extRegistry.typeInfoByHeaderHash.put(headerHash, typeInfo);
    }
    return typeInfo;
  }

  private TypeDef matchingLocalTypeDef(long headerHash, Class<?> cls) {
    // UnknownStruct has no local metadata to compare against; building it would change
    // open-world unknown-type semantics.
    if (UnknownClass.class.isAssignableFrom(TypeUtils.getComponentIfArray(cls))) {
      return null;
    }
    // A declared polymorphic target can be an unregistered interface or abstract class. It has no
    // concrete local metadata owner, so do not materialize a TypeDef merely to probe for a hit.
    TypeInfo typeInfo = getTypeInfo(cls, false);
    if (typeInfo == null) {
      return null;
    }
    TypeDef localTypeDef = typeInfo.typeDef;
    if (localTypeDef == null && typeInfo.serializer != null) {
      localTypeDef = buildTypeDef(typeInfo);
    }
    if (localTypeDef != null && TypeDef.headerHash(localTypeDef.getId()) == headerHash) {
      return localTypeDef;
    }
    // Class layers can use a field schema independently of the serializer's root definition.
    // Keep this probe metadata-only: creating serializers here changes registration/codegen order.
    localTypeDef = getTypeDef(cls, true);
    return TypeDef.headerHash(localTypeDef.getId()) == headerHash ? localTypeDef : null;
  }

  // TODO(chaokunyang) if TypeDef is consistent with class in this process,
  //  use existing serializer instead.
  private TypeInfo getMetaSharedTypeInfo(TypeDef typeDef, Class<?> clz, boolean cacheTypeInfo) {
    if (clz == UnknownEmptyStruct.class) {
      clz = UnknownStruct.class;
    }
    Class<?> cls = clz;
    int streamTypeId = typeDef.getClassSpec().typeId;
    if (Types.isExtType(streamTypeId) || Types.isUnionType(streamTypeId) || cls.isEnum()) {
      TypeInfo localTypeInfo = getTypeInfo(cls);
      if ((Types.isExtType(streamTypeId) && !Types.isExtType(localTypeInfo.typeId))
          || (Types.isUnionType(streamTypeId) && !Types.isUnionType(localTypeInfo.typeId))) {
        throw new SerializerUnregisteredException(typeDef.getClassName());
      }
      Serializer<?> serializer = newMetaSharedExtSerializer(cls, typeDef, localTypeInfo);
      if (serializer != null) {
        TypeInfo typeInfo =
            new TypeInfo(
                this,
                cls,
                null,
                localTypeInfo.typeId,
                typeDef.getClassSpec().userTypeId,
                localTypeInfo.getIdentityKind());
        typeInfo.setTypeDef(typeDef);
        typeInfo.setSerializer(this, serializer);
        return typeInfo;
      }
      return localTypeInfo;
    }
    Integer classId = extRegistry.registeredClassIdMap.get(cls);
    int typeId;
    byte identityKind;
    if (cls == UnknownStruct.class) {
      typeId =
          typeDef.getClassSpec().typeId != Types.UNKNOWN
              ? typeDef.getClassSpec().typeId
              : Types.COMPATIBLE_STRUCT;
      identityKind = typeDef.getClassSpec().identityKind;
    } else if (classId != null) {
      TypeInfo registeredInfo = classInfoMap.get(cls);
      if (registeredInfo == null) {
        registeredInfo = getTypeInfo(cls);
      }
      typeId = registeredInfo.typeId;
      identityKind = registeredInfo.getIdentityKind();
    } else {
      TypeInfo cachedInfo = classInfoMap.get(cls);
      if (cachedInfo != null) {
        typeId = cachedInfo.typeId;
        identityKind = cachedInfo.getIdentityKind();
      } else {
        typeId = buildUnregisteredTypeId(cls, null);
        identityKind =
            (isCrossLanguage() || config.requireClassRegistration())
                ? Types.IDENTITY_UNBOUND
                : Types.IDENTITY_BY_NAME;
      }
    }
    if (typeDef.isUnbound()) {
      identityKind = Types.IDENTITY_UNBOUND;
    }
    TypeInfo typeInfo =
        new TypeInfo(this, cls, null, typeId, typeDef.getClassSpec().userTypeId, identityKind);
    typeInfo.setTypeDef(typeDef);
    if (UnknownClass.class.isAssignableFrom(TypeUtils.getComponentIfArray(cls))) {
      if (cls == UnknownStruct.class) {
        typeInfo.setSerializer(
            this, new UnknownClassSerializers.UnknownStructSerializer(this, typeDef));
        // Ensure UnknownStruct is registered so writeTypeInfo emits a placeholder typeId
        // that UnknownStructSerializer can rewrite to the original typeId.
        if (!isCrossLanguage()) {
          Preconditions.checkNotNull(classId);
        }
      } else {
        typeInfo.serializer =
            UnknownClassSerializers.getSerializer(this, typeDef.getClassName(), cls);
      }
      return typeInfo;
    }
    if (clz.isArray() || cls.isEnum() || typeDef.isIdentityOnly()) {
      return getTypeInfo(cls);
    }
    if (ReflectionUtils.isAbstract(cls) || cls.isInterface()) {
      // Compatible serializers allocate their root type during read. A meta-share TypeDef may name
      // an abstract declared field type, but the actual value must be read through concrete runtime
      // type metadata or a concrete target-class transformation.
      return typeInfo;
    }
    StaticGeneratedStructSerializer<?> copiedStaticSerializer =
        copyRegisteredStaticGeneratedStructSerializer(cls, typeDef);
    if (copiedStaticSerializer != null) {
      typeInfo.setSerializer(this, copiedStaticSerializer);
      return typeInfo;
    }
    Class<? extends Serializer> sc =
        getCompatibleDeserializerClassFromGraalvmRegistry(cls, typeDef);
    if (sc == null) {
      if (GraalvmSupport.isGraalBuildTime() && config.isCodeGenEnabled()) {
        sc = loadGraalvmCompatibleDeserializerClass(cls, typeDef);
      } else if (AndroidSupport.IS_ANDROID
          || !config.isCodeGenEnabled()
          || shouldPreferStaticGeneratedSerializer(cls)) {
        sc = getStaticGeneratedStructSerializerClass(cls);
      }
      if (sc == null && requiresStaticGeneratedSerializer(cls)) {
        throw missingStaticGeneratedSerializer(cls);
      }
      if (sc == null && AndroidSupport.IS_ANDROID) {
        sc = CompatibleSerializer.class;
      } else if (sc == null && GraalvmSupport.isGraalRuntime()) {
        sc = CompatibleSerializer.class;
        LOG.warnOnce(
            "Can't generate class at runtime in graalvm for class def {}, use {} instead",
            typeDef,
            sc);
      } else if (sc == null && config.isCodeGenEnabled() && cacheTypeInfo) {
        sc =
            jitContext.registerSerializerJITCallback(
                () -> CompatibleSerializer.class,
                () -> CodecUtils.loadOrGenCompatibleCodecClass(this, cls, typeDef),
                c ->
                    typeInfo.setSerializer(
                        this, newGeneratedCompatibleSerializer(cls, c, typeDef)));
      } else if (sc == null) {
        sc = CompatibleSerializer.class;
      }
    }
    if (GraalvmSupport.isGraalBuildTime()
        && GeneratedCompatibleSerializer.class.isAssignableFrom(sc)) {
      getGraalvmClassRegistry().putIfAbsentDeserializerClass(typeDef.getId(), sc);
      typeInfo.setSerializer(this, new CompatibleSerializer(this, cls, typeDef));
      return typeInfo;
    }
    if (GraalvmSupport.isGraalBuildTime()
        && GeneratedStaticCompatibleSerializer.class.isAssignableFrom(sc)) {
      getGraalvmClassRegistry().putCompatibleDeserializerClass(cls, sc);
      typeInfo.setSerializer(this, new CompatibleSerializer(this, cls, typeDef));
      return typeInfo;
    }
    if (StaticGeneratedStructSerializer.class.isAssignableFrom(sc)) {
      typeInfo.setSerializer(this, newStaticGeneratedStructSerializer(sc, cls, typeDef));
    } else if (sc == CompatibleSerializer.class) {
      typeInfo.setSerializer(this, new CompatibleSerializer(this, cls, typeDef));
    } else if (GeneratedCompatibleSerializer.class.isAssignableFrom(sc)) {
      typeInfo.setSerializer(this, newGeneratedCompatibleSerializer(cls, sc, typeDef));
    } else {
      typeInfo.setSerializer(this, Serializers.newSerializer(this, cls, sc));
    }
    return typeInfo;
  }

  private Serializer<?> newMetaSharedExtSerializer(
      Class<?> cls, TypeDef typeDef, TypeInfo localTypeInfo) {
    if (typeDef.getFieldsInfo().isEmpty()) {
      return null;
    }
    Serializer<?> serializer = localTypeInfo.getSerializer();
    Class<?> serializerClass = serializer.getClass();
    if (serializerClass == CollectionSerializers.DefaultJavaCollectionSerializer.class) {
      return new CollectionSerializers.DefaultJavaCollectionSerializer<>(this, cls, typeDef);
    }
    if (serializerClass == MapSerializers.DefaultJavaMapSerializer.class) {
      return new MapSerializers.DefaultJavaMapSerializer<>(this, cls, typeDef);
    }
    return null;
  }

  private Serializer<?> newGeneratedCompatibleSerializer(
      Class<?> cls, Class<? extends Serializer> serializerClass, TypeDef typeDef) {
    try {
      // Generated serializers can live in non-open application modules. Use Fory's trusted
      // lookup owner instead of reflective setAccessible, which JPMS would reject there.
      MethodHandle constructor =
          ReflectionUtils.getCtrHandle(
              serializerClass, TypeResolver.class, Class.class, TypeDef.class);
      return (Serializer<?>) constructor.invoke(this, cls, typeDef);
    } catch (Throwable e) {
      throw ExceptionUtils.throwException(e);
    }
  }

  private Class<? extends Serializer> loadGraalvmCompatibleDeserializerClass(
      Class<?> cls, TypeDef typeDef) {
    if (TypeDef.headerHash(typeDef.getId())
        == TypeDef.headerHash(TypeDef.buildTypeDef(this, cls).getId())) {
      return CodecUtils.loadOrGenCompatibleCodecClass(this, cls, typeDef);
    }
    return CodecUtils.loadOrGenStaticCompatibleCodecClass(this, cls, typeDef);
  }

  protected int buildNamedTypeId(Class<?> cls, Serializer<?> serializer) {
    if (cls.isEnum()) {
      return Types.NAMED_ENUM;
    }
    if (Union.class.isAssignableFrom(cls)) {
      return Types.NAMED_UNION;
    }
    if (serializer != null && !isStructSerializer(serializer)) {
      return Types.NAMED_EXT;
    }
    if (useStructEvolution(cls, isCompatible() && metaContextShareEnabled)) {
      return Types.COMPATIBLE_STRUCT;
    }
    return Types.NAMED_STRUCT;
  }

  protected int buildUnboundTypeId(Class<?> cls, Serializer<?> serializer) {
    if (cls.isEnum()) {
      return Types.ENUM;
    }
    if (Union.class.isAssignableFrom(cls)) {
      return Types.UNION;
    }
    if (serializer != null && !isStructSerializer(serializer)) {
      return Types.EXT;
    }
    if (useStructEvolution(cls, isCompatible() && metaContextShareEnabled)) {
      return Types.COMPATIBLE_STRUCT;
    }
    return Types.STRUCT;
  }

  protected int buildUnregisteredTypeId(Class<?> cls, Serializer<?> serializer) {
    if (isCrossLanguage() || config.requireClassRegistration()) {
      return buildUnboundTypeId(cls, serializer);
    }
    return buildNamedTypeId(cls, serializer);
  }

  public boolean useStructEvolution(Class<?> cls, boolean inheritedEvolutionEnabled) {
    Evolution evolution = getStructEvolution(cls);
    if (evolution == Evolution.DISABLED) {
      return false;
    }
    if (inheritedEvolutionEnabled) {
      return true;
    }
    if (evolution == Evolution.ENABLED) {
      throw new IllegalStateException(
          String.format(
              "Class %s is annotated with @ForyStruct(evolution = ENABLED), but this Fory "
                  + "instance is not configured to write schema evolution metadata",
              cls.getName()));
    }
    return false;
  }

  private Evolution getStructEvolution(Class<?> cls) {
    if (cls == null) {
      return Evolution.INHERIT;
    }
    ForyStruct annotation = cls.getAnnotation(ForyStruct.class);
    if (annotation == null) {
      return Evolution.INHERIT;
    }
    if (annotation.evolution() != Evolution.INHERIT) {
      return annotation.evolution();
    }
    return annotation.evolving() ? Evolution.INHERIT : Evolution.DISABLED;
  }

  protected static boolean isStructSerializer(Serializer<?> serializer) {
    return serializer instanceof GeneratedObjectSerializer
        || serializer instanceof GeneratedCompatibleSerializer
        || serializer instanceof LazyInitBeanSerializer
        || serializer instanceof ObjectSerializer
        || serializer instanceof CompatibleSerializer
        || serializer instanceof StaticGeneratedStructSerializer;
  }

  protected static boolean isStructSerializerClass(Class<? extends Serializer> serializerClass) {
    return GeneratedObjectSerializer.class.isAssignableFrom(serializerClass)
        || GeneratedCompatibleSerializer.class.isAssignableFrom(serializerClass)
        || LazyInitBeanSerializer.class.isAssignableFrom(serializerClass)
        || ObjectSerializer.class.isAssignableFrom(serializerClass)
        || CompatibleSerializer.class.isAssignableFrom(serializerClass)
        || StaticGeneratedStructSerializer.class.isAssignableFrom(serializerClass);
  }

  protected TypeDef readTypeDef(MemoryBuffer buffer, long header) {
    TypeDef readTypeDef = TypeDef.readTypeDef(this, buffer, header);
    return cacheTypeDef(readTypeDef);
  }

  final Class<?> loadClass(ClassSpec classSpec) {
    if (classSpec.type != null) {
      return classSpec.type;
    }
    return loadClass(classSpec.entireClassName, classSpec.isEnum, classSpec.dimension);
  }

  final Class<?> loadClass(String className, boolean isEnum, int arrayDims) {
    return loadClass(className, isEnum, arrayDims, config.deserializeUnknownClass());
  }

  @Internal
  public Class<?> loadClass(String className) {
    return loadClass(className, false, -1, false);
  }

  final Class<?> loadClass(
      String className, boolean isEnum, int arrayDims, boolean deserializeUnknownClass) {
    // Exact registeredClasses hits are trusted for both ID and name registrations; after a miss,
    // never reverse-map class-keyed state to infer another accepted name.
    Class<?> cls = extRegistry.registeredClasses.get(className);
    if (cls != null) {
      return cls;
    }
    if (config.requireClassRegistration() && !DefaultJdkClassAllowList.contains(className)) {
      if (deserializeUnknownClass) {
        return UnknownClass.getUnknowClass(className, isEnum, arrayDims, metaContextShareEnabled);
      }
      throw new InsecureException(String.format("Class %s is not registered.", className));
    }
    if (!checkType(className)) {
      throw new InsecureException(
          String.format("Class %s is forbidden for deserialization.", className));
    }
    DisallowedList.checkNotInDisallowedList(className);
    try {
      return loadClassFromLoader(className);
    } catch (IllegalStateException e) {
      if (deserializeUnknownClass) {
        if (!config.suppressClassRegistrationWarnings()) {
          LOG.warnOnce(e.getMessage());
        }
        return UnknownClass.getUnknowClass(className, isEnum, arrayDims, metaContextShareEnabled);
      }
      throw e;
    }
  }

  protected final Class<?> loadClassFromLoader(String className) {
    try {
      return Class.forName(className, false, extRegistry.classLoader);
    } catch (ClassNotFoundException e) {
      try {
        return Class.forName(className, false, Thread.currentThread().getContextClassLoader());
      } catch (ClassNotFoundException ex) {
        String msg =
            String.format(
                "Class %s not found from classloaders [%s, %s]",
                className, extRegistry.classLoader, Thread.currentThread().getContextClassLoader());
        throw new IllegalStateException(msg, ex);
      }
    }
  }

  public abstract <T> Serializer<T> getSerializer(Class<T> cls);

  public final Serializer<?> getSerializer(TypeRef<?> typeRef) {
    Class<?> rawType = typeRef.getRawType();
    TypeExtMeta typeExtMeta = typeRef.getTypeExtMeta();
    if (typeExtMeta != null
        && typeExtMeta.typeId() != Types.UNKNOWN
        && !Types.isUserDefinedType(typeExtMeta.typeId())) {
      if (isCrossLanguage()) {
        TypeInfo typeInfo = getInternalTypeInfoByTypeId(typeExtMeta.typeId());
        if (typeInfo != null && typeInfo.getSerializer() != null) {
          return typeInfo.getSerializer();
        }
      } else {
        Serializer<?> serializer = getNativeTypedValueSerializer(typeExtMeta.typeId(), rawType);
        if (serializer != null) {
          return serializer;
        }
      }
    }
    return getSerializer(rawType);
  }

  private Serializer<?> getNativeTypedValueSerializer(int typeId, Class<?> rawType) {
    // Native TypeExtMeta on a field wrapper is schema metadata, but on primitive-list elements it
    // is the element wire type. These type ids are shared by native and xlang modes; wider built-in
    // ids such as DECIMAL/BINARY are intentionally left to the native declared/raw type serializer.
    switch (typeId) {
      case Types.BOOL:
      case Types.STRING:
        return getSerializer(rawType);
      case Types.INT8:
        return new PrimitiveSerializers.ByteSerializer(config, rawType);
      case Types.UINT8:
        return new PrimitiveSerializers.UInt8Serializer(config);
      case Types.INT16:
        return new PrimitiveSerializers.ShortSerializer(config, rawType);
      case Types.UINT16:
        return new PrimitiveSerializers.UInt16Serializer(config);
      case Types.INT32:
        return new PrimitiveSerializers.FixedInt32Serializer(config);
      case Types.VARINT32:
        return new PrimitiveSerializers.VarInt32Serializer(config);
      case Types.UINT32:
        return new PrimitiveSerializers.FixedUInt32Serializer(config);
      case Types.VAR_UINT32:
        return new PrimitiveSerializers.VarUInt32Serializer(config);
      case Types.INT64:
        return new PrimitiveSerializers.FixedInt64Serializer(config);
      case Types.VARINT64:
        return new PrimitiveSerializers.VarInt64Serializer(config);
      case Types.TAGGED_INT64:
        return new PrimitiveSerializers.TaggedInt64Serializer(config);
      case Types.UINT64:
        return new PrimitiveSerializers.FixedUInt64Serializer(config);
      case Types.VAR_UINT64:
        return new PrimitiveSerializers.VarUInt64Serializer(config);
      case Types.TAGGED_UINT64:
        return new PrimitiveSerializers.TaggedUInt64Serializer(config);
      case Types.FLOAT16:
        return new PrimitiveSerializers.Float16Serializer(config, rawType);
      case Types.BFLOAT16:
        return new PrimitiveSerializers.BFloat16Serializer(config, rawType);
      case Types.FLOAT32:
        return new PrimitiveSerializers.FloatSerializer(config, rawType);
      case Types.FLOAT64:
        return new PrimitiveSerializers.DoubleSerializer(config, rawType);
      default:
        return null;
    }
  }

  public abstract Serializer<?> getRawSerializer(Class<?> cls);

  public abstract <T> void setSerializer(Class<T> cls, Serializer<T> serializer);

  public abstract <T> void setSerializerIfAbsent(Class<T> cls, Serializer<T> serializer);

  /**
   * Reset serializer if {@code serializer} is not null, otherwise clear serializer for {@code cls}.
   */
  public <T> void resetSerializer(Class<T> cls, Serializer<T> serializer) {
    if (serializer == null) {
      TypeInfo typeInfo = getTypeInfo(cls, false);
      if (typeInfo != null) {
        typeInfo.setSerializer(this, null);
      }
    } else {
      setSerializer(cls, serializer);
    }
  }

  public final TypeInfo getTypeInfoByTypeId(int typeId) {
    if (Types.isUserDefinedType((byte) typeId)) {
      throw new IllegalArgumentException(
          "User type id must be provided to resolve user-defined type " + typeId);
    }
    return getInternalTypeInfoByTypeId(typeId);
  }

  public final Serializer<?> getSerializerByTypeId(int typeId) {
    return getTypeInfoByTypeId(typeId).getSerializer();
  }

  public final TypeInfo nilTypeInfo() {
    return NIL_TYPE_INFO;
  }

  public final TypeInfoHolder nilTypeInfoHolder() {
    return new TypeInfoHolder(NIL_TYPE_INFO);
  }

  public final GenericType buildGenericType(TypeRef<?> typeRef) {
    return GenericType.build(
        typeRef,
        t -> {
          if (t.getClass() == Class.class) {
            return isMonomorphic((Class<?>) t);
          } else {
            return isMonomorphic(TypeUtils.getRawType(t));
          }
        });
  }

  public final GenericType buildGenericType(Type type) {
    GenericType genericType = extRegistry.genericTypes.get(type);
    if (genericType != null) {
      return genericType;
    }
    GenericType newGenericType =
        GenericType.build(
            type,
            t -> {
              if (t.getClass() == Class.class) {
                return isMonomorphic((Class<?>) t);
              } else {
                return isMonomorphic(TypeUtils.getRawType(t));
              }
            });
    extRegistry.genericTypes.put(type, newGenericType);
    return newGenericType;
  }

  @CodegenInvoke
  public GenericType getGenericTypeInStruct(Class<?> cls, String genericTypeStr) {
    Map<String, GenericType> map =
        extRegistry.classGenericTypes.computeIfAbsent(cls, this::buildGenericMap);
    GenericType genericType = map.get(genericTypeStr);
    if (genericType != null) {
      return genericType;
    }
    if (genericTypeStr.indexOf('#') >= 0) {
      genericType = map.get(stripTypeExtMetaFromKey(genericTypeStr));
      if (genericType != null) {
        return genericType;
      }
    }
    return OBJECT_GENERIC_TYPE;
  }

  private static String stripTypeExtMetaFromKey(String key) {
    StringBuilder sb = new StringBuilder(key.length());
    int i = 0;
    int len = key.length();
    while (i < len) {
      char c = key.charAt(i);
      if (c == '#') {
        i++;
        while (i < len) {
          char m = key.charAt(i);
          if (m == '<' || m == '>' || m == ',' || m == '[') {
            break;
          }
          i++;
        }
      } else {
        sb.append(c);
        i++;
      }
    }
    return sb.toString();
  }

  public abstract void initialize();

  public abstract void ensureSerializersCompiled();

  public final TypeDef getTypeDef(Class<?> cls, boolean resolveParent) {
    if (resolveParent) {
      return cacheTypeDef(typeDefMap.computeIfAbsent(cls, k -> TypeDef.buildTypeDef(this, cls)));
    }
    return cacheTypeDef(
        extRegistry.currentLayerTypeDef.computeIfAbsent(
            cls, key -> TypeDef.buildTypeDef(this, key, false)));
  }

  public final TypeDef cacheTypeDef(TypeDef typeDef) {
    if (typeDef.isUnbound()) {
      // UNBOUND local classes with identical schemas (e.g. Point2D vs Vector2D) share the same
      // 52-bit hash and must not collide in SharedRegistry's hash-keyed local TypeDef cache.
      return typeDef;
    }
    return sharedRegistry.getOrCreateTypeDef(typeDef);
  }

  @Internal
  public final TypeDef cacheRemoteTypeDef(TypeDef typeDef) {
    return sharedRegistry.getOrCreateRemoteTypeDef(typeDef, remoteTypeKey(typeDef));
  }

  @Internal
  public final TypeDef getCheckedRemoteTypeDef(long headerHash) {
    return sharedRegistry.remoteTypeDefByHeaderHash.get(headerHash);
  }

  private static Object remoteTypeKey(TypeDef typeDef) {
    if (typeDef.isUnbound()) {
      return SharedRegistry.ANONYMOUS_UNBOUND_QUOTA_KEY;
    }
    if (typeDef.isNamed()) {
      return typeDef.getClassSpec().entireClassName;
    }
    return typeDef.getClassSpec().userTypeId;
  }

  public final boolean isSerializable(Class<?> cls) {
    // Enums are always serializable, even if abstract (enums with abstract methods)
    if (cls.isEnum()) {
      return true;
    }
    if (ReflectionUtils.isAbstract(cls) || cls.isInterface()) {
      return false;
    }
    try {
      TypeInfo typeInfo = classInfoMap.get(cls);
      Serializer<?> serializer = null;
      if (typeInfo != null) {
        serializer = typeInfo.serializer;
      }
      getSerializerClass(cls, false);
      if (typeInfo != null && serializer == null) {
        typeInfo.serializer = null;
      }
      return true;
    } catch (Throwable t) {
      return false;
    }
  }

  public abstract Class<? extends Serializer> getSerializerClass(Class<?> cls);

  public abstract Class<? extends Serializer> getSerializerClass(Class<?> cls, boolean codegen);

  /**
   * Get the serializer class for object serialization with JIT support. This is used by both
   * ClassResolver and XtypeResolver for creating object serializers.
   */
  public Class<? extends Serializer> getObjectSerializerClass(
      Class<?> cls,
      boolean shareMeta,
      boolean codegen,
      JITContext.SerializerJITCallback<Class<? extends Serializer>> callback) {
    Class<? extends Serializer> staticGeneratedSerializer =
        getStaticGeneratedStructSerializerClass(cls);
    if (staticGeneratedSerializer != null && shouldPreferStaticGeneratedSerializer(cls)) {
      return staticGeneratedSerializer;
    }
    if (requiresStaticGeneratedSerializer(cls)) {
      throw missingStaticGeneratedSerializer(cls);
    }
    if (codegen) {
      if (extRegistry.getClassCtx.contains(cls)) {
        // avoid potential recursive call for seq codec generation.
        return CodegenSerializer.LazyInitBeanSerializer.class;
      } else {
        try {
          extRegistry.getClassCtx.add(cls);
          return jitContext.registerSerializerJITCallback(
              () -> ObjectSerializer.class,
              () -> CodegenSerializer.loadCodegenSerializer(this, cls),
              callback);
        } finally {
          extRegistry.getClassCtx.remove(cls);
        }
      }
    } else {
      return staticGeneratedSerializer == null ? ObjectSerializer.class : staticGeneratedSerializer;
    }
  }

  public final boolean isCollection(Class<?> cls) {
    if (TypeUtils.isPrimitiveListClass(cls)) {
      return false;
    }
    if (Collection.class.isAssignableFrom(cls)) {
      return true;
    }
    if (ScalaTypes.SCALA_AVAILABLE) {
      // Scala map is scala iterable too.
      if (ScalaTypes.getScalaMapType().isAssignableFrom(cls)) {
        return false;
      }
      return ScalaTypes.getScalaIterableType().isAssignableFrom(cls);
    } else {
      return false;
    }
  }

  public final boolean isSet(Class<?> cls) {
    if (Set.class.isAssignableFrom(cls)) {
      return true;
    }
    if (ScalaTypes.SCALA_AVAILABLE) {
      // Scala map is scala iterable too.
      if (ScalaTypes.getScalaMapType().isAssignableFrom(cls)) {
        return false;
      }
      return ScalaTypes.getScalaSetType().isAssignableFrom(cls);
    } else {
      return false;
    }
  }

  public final boolean isMap(Class<?> cls) {
    if (cls == UnknownStruct.class) {
      return false;
    }
    return Map.class.isAssignableFrom(cls)
        || (ScalaTypes.SCALA_AVAILABLE && ScalaTypes.getScalaMapType().isAssignableFrom(cls));
  }

  @Internal
  public final DescriptorGrouper createDescriptorGrouper(TypeDef typeDef, Class<?> cls) {
    return createDescriptorGrouper(typeDef, cls, false, null);
  }

  @Internal
  public final DescriptorGrouper createDescriptorGrouper(
      TypeDef typeDef,
      Class<?> cls,
      boolean descriptorsGroupedOrdered,
      Function<Descriptor, Descriptor> descriptorUpdator) {
    return sharedRegistry.getOrCreateTypeDefDescriptorGrouper(
        typeDef,
        cls,
        descriptorsGroupedOrdered,
        descriptorUpdator,
        () ->
            buildDescriptorGrouper(
                typeDef.getDescriptors(this, cls), descriptorsGroupedOrdered, descriptorUpdator));
  }

  @Internal
  public final DescriptorGrouper getFieldDescriptorGrouper(
      Class<?> clz, boolean searchParent, boolean descriptorsGroupedOrdered) {
    return getFieldDescriptorGrouper(clz, searchParent, descriptorsGroupedOrdered, null);
  }

  @Internal
  public final DescriptorGrouper getFieldDescriptorGrouper(
      Class<?> clz,
      boolean searchParent,
      boolean descriptorsGroupedOrdered,
      Function<Descriptor, Descriptor> descriptorUpdator) {
    return sharedRegistry.getOrCreateFieldDescriptorGrouper(
        clz,
        searchParent,
        descriptorsGroupedOrdered,
        descriptorUpdator,
        () ->
            buildDescriptorGrouper(
                getFieldDescriptors(clz, searchParent),
                descriptorsGroupedOrdered,
                descriptorUpdator));
  }

  @Internal
  public List<Descriptor> getFieldDescriptors(Class<?> clz, boolean searchParent) {
    return sharedRegistry.getOrCreateFieldDescriptors(
        clz, searchParent, () -> buildFieldDescriptors(clz, searchParent));
  }

  private DescriptorGrouper buildDescriptorGrouper(
      Collection<Descriptor> descriptors,
      boolean descriptorsGroupedOrdered,
      Function<Descriptor, Descriptor> descriptorUpdator) {
    return configureDescriptorGrouper(
            DescriptorGrouper.createDescriptorGrouper(
                this::usesPrimitiveFieldOrdering,
                this::isBuildIn,
                this::isCollectionDescriptor,
                this::isMapDescriptor,
                descriptors,
                descriptorsGroupedOrdered,
                descriptorUpdator,
                getPrimitiveComparator(),
                getDescriptorComparator()))
        .sort();
  }

  @Internal
  public final DescriptorGrouper groupDescriptors(
      Collection<Descriptor> descriptors,
      boolean descriptorsGroupedOrdered,
      Function<Descriptor, Descriptor> descriptorUpdator) {
    return buildDescriptorGrouper(descriptors, descriptorsGroupedOrdered, descriptorUpdator);
  }

  private List<Descriptor> buildFieldDescriptors(Class<?> clz, boolean searchParent) {
    List<Descriptor> registeredStaticDescriptors =
        getRegisteredStaticGeneratedStructDescriptors(clz);
    if (registeredStaticDescriptors != null) {
      return normalizeFieldDescriptors(clz, searchParent, registeredStaticDescriptors);
    }
    if (shouldPreferStaticGeneratedSerializer(clz)) {
      List<Descriptor> staticDescriptors = getStaticGeneratedStructDescriptors(clz);
      if (staticDescriptors != null) {
        return normalizeFieldDescriptors(clz, searchParent, staticDescriptors);
      }
    }
    if (requiresStaticGeneratedSerializer(clz)) {
      throw missingStaticGeneratedSerializer(clz);
    }
    SortedMap<Member, Descriptor> allDescriptors = getAllDescriptorsMap(clz, searchParent);
    List<Descriptor> descriptors = new ArrayList<>(allDescriptors.size());
    for (Map.Entry<Member, Descriptor> entry : allDescriptors.entrySet()) {
      Member member = entry.getKey();
      if (member instanceof Field) {
        descriptors.add(entry.getValue());
      }
    }
    return buildFieldDescriptors(clz, searchParent, descriptors);
  }

  private List<Descriptor> buildFieldDescriptors(
      Class<?> clz, boolean searchParent, List<Descriptor> descriptors) {
    List<Descriptor> result = new ArrayList<>(descriptors.size());
    boolean globalRefTracking = trackingRef();
    boolean isXlang = isCrossLanguage();

    for (Descriptor descriptor : descriptors) {
      if (!searchParent && !descriptor.getDeclaringClass().equals(clz.getName())) {
        continue;
      }
      // Compute the final isTrackingRef value:
      // For xlang mode: reference tracking is disabled by default and only @Ref enables it.
      // For Java mode: @Ref explicitly overrides the type-based default in both directions.
      boolean ref = globalRefTracking;
      if (globalRefTracking) {
        if (isXlang) {
          ref = descriptor.isTrackingRef();
        } else {
          if (descriptor.hasTrackingRefMetadata()) {
            ref = descriptor.isTrackingRef();
          } else {
            ref = needToWriteRef(TypeRef.of(descriptor.getRawType()));
          }
        }
      }
      boolean nullable = isFieldNullable(descriptor);
      boolean needsUpdate =
          ref != descriptor.isTrackingRef() || nullable != descriptor.isNullable();

      if (needsUpdate) {
        Descriptor newDescriptor =
            new DescriptorBuilder(descriptor).inferredTrackingRef(ref).nullable(nullable).build();
        result.add(newDescriptor);
      } else {
        result.add(descriptor);
      }
    }
    return result;
  }

  @Internal
  public final List<Descriptor> normalizeFieldDescriptors(
      Class<?> clz, boolean searchParent, List<Descriptor> descriptors) {
    return buildFieldDescriptors(clz, searchParent, descriptors);
  }

  protected final Class<? extends Serializer> getStaticGeneratedStructSerializerClass(
      Class<?> cls) {
    if (GraalvmSupport.isGraalBuildTime() || GraalvmSupport.isGraalRuntime()) {
      return null;
    }
    Class<? extends StaticGeneratedStructSerializer> serializerClass =
        sharedRegistry.staticGeneratedSerializerRegistry.getSerializerClass(cls, isCrossLanguage());
    return serializerClass == null ? null : serializerClass.asSubclass(Serializer.class);
  }

  protected final StaticGeneratedStructSerializer<?> newStaticGeneratedStructSerializer(
      Class<? extends Serializer> serializerClass, Class<?> cls, TypeDef typeDef) {
    StaticGeneratedStructSerializer<?> serializer =
        sharedRegistry.staticGeneratedSerializerRegistry.newSerializer(
            this, cls, serializerClass.asSubclass(StaticGeneratedStructSerializer.class), typeDef);
    if (serializer != null) {
      return serializer;
    }
    if (requiresStaticGeneratedSerializer(cls) || shouldPreferStaticGeneratedSerializer(cls)) {
      throw new ForyException(
          "Static generated serializer for "
              + cls.getName()
              + " was required but "
              + serializerClass.getName()
              + " could not be constructed");
    }
    if (GeneratedStaticCompatibleSerializer.class.isAssignableFrom(serializerClass)) {
      return newRuntimeStaticCompatibleSerializer(serializerClass, cls, typeDef);
    }
    throw new ForyException(
        "Static generated serializer for "
            + cls.getName()
            + " resolved to "
            + serializerClass.getName()
            + " but could not be constructed");
  }

  private StaticGeneratedStructSerializer<?> newRuntimeStaticCompatibleSerializer(
      Class<? extends Serializer> serializerClass, Class<?> cls, TypeDef typeDef) {
    try {
      // Generated serializers can live in non-open application modules. Use Fory's trusted
      // lookup owner instead of reflective setAccessible, which JPMS would reject there.
      MethodHandle constructor =
          ReflectionUtils.getCtrHandle(
              serializerClass, TypeResolver.class, Class.class, TypeDef.class);
      return (StaticGeneratedStructSerializer<?>) constructor.invoke(this, cls, typeDef);
    } catch (Throwable e) {
      throw ExceptionUtils.throwException(e);
    }
  }

  protected final Serializer<?> newSerializer(
      Class<?> cls, Class<? extends Serializer> serializerClass) {
    if (StaticGeneratedStructSerializer.class.isAssignableFrom(serializerClass)) {
      TypeDef localTypeDef = isShareMeta() ? getTypeDef(cls, true) : null;
      return newStaticGeneratedStructSerializer(
          serializerClass,
          cls,
          localTypeDef != null && !localTypeDef.isIdentityOnly() ? localTypeDef : null);
    }
    return Serializers.newSerializer(this, cls, serializerClass);
  }

  private List<Descriptor> getStaticGeneratedStructDescriptors(Class<?> cls) {
    if (GraalvmSupport.isGraalBuildTime() || GraalvmSupport.isGraalRuntime()) {
      return null;
    }
    return sharedRegistry.staticGeneratedSerializerRegistry.getGeneratedDescriptors(
        cls, isCrossLanguage());
  }

  private List<Descriptor> getRegisteredStaticGeneratedStructDescriptors(Class<?> cls) {
    TypeInfo typeInfo = getTypeInfo(cls, false);
    if (typeInfo == null
        || !(typeInfo.getSerializer() instanceof StaticGeneratedStructSerializer)) {
      return null;
    }
    return ((StaticGeneratedStructSerializer<?>) typeInfo.getSerializer())
        .getGeneratedDescriptors();
  }

  private StaticGeneratedStructSerializer<?> copyRegisteredStaticGeneratedStructSerializer(
      Class<?> cls, TypeDef typeDef) {
    TypeInfo typeInfo = getTypeInfo(cls, false);
    if (typeInfo == null
        || !(typeInfo.getSerializer() instanceof StaticGeneratedStructSerializer)) {
      return null;
    }
    return ((StaticGeneratedStructSerializer<?>) typeInfo.getSerializer())
        .copySerializer(this, cls, typeDef);
  }

  protected final boolean shouldPreferStaticGeneratedSerializer(Class<?> cls) {
    return AndroidSupport.IS_ANDROID || isKotlinClass(cls);
  }

  private boolean requiresStaticGeneratedSerializer(Class<?> cls) {
    // Kotlin xlang descriptor metadata is owned by KSP/static serializers. Java reflection cannot
    // recover Kotlin source nullability or nested @Ref metadata, including mutable IDL classes.
    return isCrossLanguage() && isKotlinClass(cls);
  }

  private ForyException missingStaticGeneratedSerializer(Class<?> cls) {
    return new ForyException(
        "Static generated serializer for Kotlin struct "
            + cls.getName()
            + " was required but "
            + StaticGeneratedSerializerRegistry.generatedSerializerBinaryName(
                cls, StaticGeneratedSerializerRegistry.Mode.XLANG)
            + " was not found. Ensure annotation processing or KSP ran and generated R8 rules "
            + "were packaged.");
  }

  private static boolean isKotlinClass(Class<?> cls) {
    for (java.lang.annotation.Annotation annotation : cls.getAnnotations()) {
      if (annotation.annotationType().getName().equals("kotlin.Metadata")) {
        return true;
      }
    }
    return false;
  }

  /**
   * Gets the sort key for a field descriptor.
   *
   * <p>If the field has a {@link ForyField} annotation with id &gt;= 0, returns the id as text.
   * Otherwise, returns the snake_case field name. {@link #compareFieldSortKey} performs the
   * protocol comparison so tagged fields sort numerically before name-based fields.
   *
   * @param descriptor the field descriptor
   * @return the sort key text (tag ID as text or snake_case name)
   */
  protected static String getFieldSortKey(Descriptor descriptor) {
    if (descriptor.hasForyFieldId()) {
      return String.valueOf(descriptor.getForyFieldId());
    }
    String name = descriptor.getName();
    if (name != null && name.startsWith("$tag")) {
      String tagId = name.substring(4);
      if (!tagId.isEmpty()) {
        return tagId;
      }
    }
    return descriptor.getSnakeCaseName();
  }

  protected static int compareFieldSortKey(Descriptor d1, Descriptor d2) {
    Integer id1 = getFieldSortId(d1);
    Integer id2 = getFieldSortId(d2);
    int c;
    if (id1 != null && id2 != null) {
      c = Integer.compare(id1, id2);
    } else if (id1 != null) {
      c = -1;
    } else if (id2 != null) {
      c = 1;
    } else {
      c = getFieldSortKey(d1).compareTo(getFieldSortKey(d2));
    }
    if (c == 0) {
      // Field name duplicate in super/child classes.
      c = d1.getDeclaringClass().compareTo(d2.getDeclaringClass());
      if (c == 0) {
        // Final tie-breaker: use actual field name to distinguish fields with same tag ID.
        // This ensures Comparator contract is satisfied (returns 0 only for same object).
        c = d1.getName().compareTo(d2.getName());
      }
    }
    return c;
  }

  protected static boolean hasFieldSortId(Descriptor descriptor) {
    return getFieldSortId(descriptor) != null;
  }

  private static Integer getFieldSortId(Descriptor descriptor) {
    if (descriptor.hasForyFieldId()) {
      return descriptor.getForyFieldId();
    }
    String name = descriptor.getName();
    if (name != null && name.startsWith("$tag")) {
      String tagId = name.substring(4);
      if (!tagId.isEmpty()) {
        try {
          return Integer.parseInt(tagId);
        } catch (NumberFormatException ignored) {
          // Fall back to string sorting for non-numeric synthetic tag names.
        }
      }
    }
    return null;
  }

  /**
   * When compress disabled, sort primitive descriptors from largest to smallest, if size is the
   * same, sort by field name to fix order.
   *
   * <p>When compress enabled, sort primitive descriptors from largest to smallest but let compress
   * fields ends in tail. if size is the same, sort by field name to fix order.
   */
  public Comparator<Descriptor> getPrimitiveComparator() {
    return (d1, d2) -> {
      int typeId1 = Types.getDescriptorTypeId(this, d1);
      int typeId2 = Types.getDescriptorTypeId(this, d2);
      boolean t1Compress = Types.isCompressedType(typeId1);
      boolean t2Compress = Types.isCompressedType(typeId2);
      if ((t1Compress && t2Compress) || (!t1Compress && !t2Compress)) {
        int c = getPrimitiveFieldSize(d2) - getPrimitiveFieldSize(d1);
        if (c == 0) {
          c = typeId1 - typeId2;
          // noinspection Duplicates
          if (c == 0) {
            c = compareFieldSortKey(d1, d2);
            if (c == 0) {
              // Field name duplicate in super/child classes.
              c = d1.getDeclaringClass().compareTo(d2.getDeclaringClass());
              if (c == 0) {
                // Final tie-breaker: use actual field name to distinguish fields with same tag ID.
                // This ensures Comparator contract is satisfied (returns 0 only for same object).
                c = d1.getName().compareTo(d2.getName());
              }
            }
          }
          return c;
        }
        return c;
      }
      if (t1Compress) {
        return 1;
      }
      // t2 compress
      return -1;
    };
  }

  private int getPrimitiveFieldSize(Descriptor descriptor) {
    int typeId = Types.getDescriptorTypeId(this, descriptor);
    if (Types.isPrimitiveType(typeId)) {
      return Types.getPrimitiveTypeSize(typeId);
    }
    Class<?> rawType = descriptor.getRawType();
    if (TypeUtils.isPrimitive(rawType) || TypeUtils.isBoxed(rawType)) {
      return TypeUtils.getSizeOfPrimitiveType(TypeUtils.unwrap(rawType));
    }
    return Types.getPrimitiveTypeSize(typeId);
  }

  /**
   * Get the nullable flag for a field, respecting xlang mode.
   *
   * <p>For xlang mode (SERIALIZATION): use xlang defaults unless type-use metadata overrides:
   *
   * <ul>
   *   <li>If @Nullable is present on the field type: return true
   *   <li>Otherwise: return true only for Optional types, false for all other non-primitives
   * </ul>
   *
   * <p>Descriptors without a backing Java {@link Field} already carry schema-owned nullability, for
   * example TypeDef descriptors and static descriptors emitted by annotation processors or Scala
   * macro derivation.
   *
   * <p>For native reflected descriptors: value fields are nullable by default.
   *
   * <p>Important: this must match the TypeDef metadata for the same descriptor source. Xlang local
   * descriptors use xlang defaults, native reflected descriptors use native nullable-by-default
   * semantics, and descriptors rebuilt from TypeDef preserve the remote schema bit.
   */
  private boolean isFieldNullable(Descriptor descriptor) {
    Class<?> rawType = descriptor.getTypeRef().getRawType();
    if (rawType.isPrimitive()) {
      return false;
    }
    TypeExtMeta typeExtMeta = descriptor.getTypeRef().getTypeExtMeta();
    if (typeExtMeta != null) {
      return typeExtMeta.nullable();
    }
    if (descriptor.getField() == null) {
      return descriptor.isNullable();
    }
    if (isCrossLanguage()) {
      // For xlang mode: apply xlang defaults
      // This must match what TypeDefEncoder.buildFieldType uses for TypeDef metadata
      // Default for xlang: false for all non-primitives, except Optional types
      return TypeUtils.isOptionalType(rawType);
    }
    return descriptor.hasForyField() ? descriptor.isNullable() : true;
  }

  // thread safe
  private SortedMap<Member, Descriptor> getAllDescriptorsMap(Class<?> clz, boolean searchParent) {
    // when jit thread query this, it is already built by serialization main thread.
    return extRegistry.descriptorsCache.computeIfAbsent(
        Tuple2.of(clz, searchParent), t -> Descriptor.getAllDescriptorsMap(clz, searchParent));
  }

  /**
   * Build a map of nested generic type name to generic type for all fields in the class.
   *
   * @param cls the class to build the map of nested generic type name to generic type for all
   *     fields in the class
   * @return a map of nested generic type name to generic type for all fields in the class
   */
  protected final Map<String, GenericType> buildGenericMap(Class<?> cls) {
    Map<String, GenericType> map = new HashMap<>();
    Map<String, GenericType> map2 = new HashMap<>();
    for (Field field : ReflectionUtils.getFields(cls, true)) {
      TypeRef<?> typeRef = TypeUtils.getFieldTypeRef(field);
      GenericType genericType = buildGenericType(typeRef);
      TypeUtils.applyFieldRefTrackingOverride(genericType, field, trackingRef());
      buildGenericMap(map, genericType);
      buildGenericMap(map2, typeRef);
    }
    for (Map.Entry<String, GenericType> entry : map2.entrySet()) {
      map.putIfAbsent(entry.getKey(), entry.getValue());
    }
    return map;
  }

  private void buildGenericMap(Map<String, GenericType> map, TypeRef<?> typeRef) {
    String typeKey = typeRef.getTypeKey();
    if (map.containsKey(typeKey)) {
      return;
    }
    GenericType built = buildGenericType(typeRef);
    map.put(typeKey, built);
    if (typeRef.hasTypeExtMeta()) {
      map.putIfAbsent(TypeRef.of(typeRef.getType()).getTypeKey(), built);
    }
    Class<?> rawType = typeRef.getRawType();
    if (TypeUtils.isMap(rawType)) {
      Tuple2<TypeRef<?>, TypeRef<?>> kvTypes = TypeUtils.getMapKeyValueType(typeRef);
      buildGenericMap(map, kvTypes.f0);
      buildGenericMap(map, kvTypes.f1);
    } else if (TypeUtils.isCollection(rawType)) {
      TypeRef<?> elementType = TypeUtils.getElementType(typeRef);
      buildGenericMap(map, elementType);
    } else if (rawType.isArray()) {
      TypeRef<?> arrayComponent = TypeUtils.getArrayComponent(typeRef);
      buildGenericMap(map, arrayComponent);
    } else if (typeRef.hasExplicitTypeArguments()) {
      for (TypeRef<?> arg : typeRef.getTypeArguments()) {
        buildGenericMap(map, arg);
      }
    }
  }

  private void buildGenericMap(Map<String, GenericType> map, GenericType genericType) {
    String typeKey = genericType.getTypeRef().getTypeKey();
    if (map.containsKey(typeKey)) {
      return;
    }
    map.put(typeKey, genericType);
    for (GenericType t : genericType.getTypeParameters()) {
      buildGenericMap(map, t);
    }
  }

  public void setTypeChecker(TypeChecker typeChecker) {
    TypeChecker newChecker = typeChecker == null ? DEFAULT_TYPE_CHECKER : typeChecker;
    if (newChecker instanceof AllowListChecker) {
      ((AllowListChecker) newChecker).addListener(this);
    }
    TypeChecker oldChecker = extRegistry.typeChecker;
    if (oldChecker != newChecker && oldChecker instanceof AllowListChecker) {
      ((AllowListChecker) oldChecker).removeListener(this);
    }
    sharedRegistry.clearCheckerCache();
    extRegistry.typeChecker = newChecker;
  }

  final boolean checkType(String className) {
    TypeChecker typeChecker = extRegistry.typeChecker;
    if (typeChecker == DEFAULT_TYPE_CHECKER) {
      return true;
    }
    if (sharedRegistry.isTypeAccepted(className)) {
      return true;
    }
    if (!typeChecker.checkType(this, className)) {
      return false;
    }
    sharedRegistry.markTypeAccepted(className);
    return true;
  }

  final void clearCheckerCache() {
    sharedRegistry.clearCheckerCache();
  }

  public void registerSerializerFactory(SerializerFactory serializerFactory) {
    extRegistry.serializerFactories.add(Preconditions.checkNotNull(serializerFactory));
  }

  public CodeGenerator getCodeGenerator(ClassLoader... loaders) {
    return extRegistry.codeGeneratorMap.get(Arrays.asList(loaders));
  }

  public CodeGenerator getOrCreateCodeGenerator(
      ClassLoader[] loaders, Function<ClassLoader[], CodeGenerator> factory) {
    ClassLoader[] keyLoaders = Arrays.copyOf(loaders, loaders.length);
    List<ClassLoader> key = Arrays.asList(keyLoaders);
    return extRegistry.codeGeneratorMap.computeIfAbsent(key, unused -> factory.apply(keyLoaders));
  }

  public void setCodeGenerator(ClassLoader loader, CodeGenerator codeGenerator) {
    setCodeGenerator(new ClassLoader[] {loader}, codeGenerator);
  }

  public void setCodeGenerator(ClassLoader[] loaders, CodeGenerator codeGenerator) {
    extRegistry.codeGeneratorMap.putIfAbsent(
        Arrays.asList(Arrays.copyOf(loaders, loaders.length)), codeGenerator);
  }

  protected final Serializer<?> createSerializerFromFactory(Class<?> cls) {
    ArrayList<SerializerFactory> serializerFactories = extRegistry.serializerFactories;
    for (int i = 0; i < serializerFactories.size(); i++) {
      Serializer<?> serializer = serializerFactories.get(i).createSerializer(this, cls);
      if (serializer != null) {
        return serializer;
      }
    }
    return null;
  }

  public void resetRead() {}

  public void resetWrite() {}

  protected final void clearGraalvmTypeInfoSerializer(TypeInfo typeInfo) {
    if (typeInfo != null
        && typeInfo.serializer != null
        && !extRegistry.registeredTypeInfos.contains(typeInfo)) {
      typeInfo.serializer = null;
    }
  }

  protected final void clearGraalvmGeneratedTypeInfoSerializers() {
    classInfoMap.forEach((cls, typeInfo) -> clearGraalvmTypeInfoSerializer(typeInfo));
    for (TypeInfo typeInfo : typeIdToTypeInfo) {
      clearGraalvmTypeInfoSerializer(typeInfo);
    }
    userTypeIdToTypeInfo.forEach((id, typeInfo) -> clearGraalvmTypeInfoSerializer(typeInfo));
    extRegistry.typeInfoByHeaderHash.forEach(
        (headerHash, typeInfo) -> clearGraalvmTypeInfoSerializer(typeInfo));
  }

  protected final void registerGraalvmClass(Class<?> cls) {
    GraalvmSupport.registerClass(cls);
  }

  protected final boolean hasGraalvmSerializerClass(Class<?> cls) {
    return GraalvmSupport.isGraalRuntime() && getGraalvmClassRegistry().hasSerializerClass(cls);
  }

  protected final Class<? extends Serializer> getObjectSerializerClassFromGraalvmRegistry(
      Class<?> cls) {
    return getGraalvmClassRegistry().getObjectSerializerClass(cls);
  }

  // CHECKSTYLE.OFF:MethodName
  public static void _addGraalvmClassRegistry(int foryConfigHash, ClassResolver classResolver) {
    // CHECKSTYLE.ON:MethodName
    if (GraalvmSupport.isGraalBuildTime()) {
      GraalvmSupport.GraalvmClassRegistry registry =
          GraalvmSupport.getClassRegistry(foryConfigHash);
      registry.addResolver(classResolver);
    }
  }

  final GraalvmSupport.GraalvmClassRegistry getGraalvmClassRegistry() {
    return GraalvmSupport.getClassRegistry(config.getConfigHash());
  }

  final Class<? extends Serializer> getGraalvmSerializerClass(Serializer serializer) {
    if (GraalvmSupport.IN_GRAALVM_NATIVE_IMAGE && serializer instanceof LazyInitBeanSerializer) {
      return ((CodegenSerializer.LazyInitBeanSerializer<?>) serializer)
          .loadGeneratedSerializerClass();
    }
    return serializer.getClass();
  }

  final Class<? extends Serializer> getSerializerClassFromGraalvmRegistry(Class<?> cls) {
    GraalvmSupport.GraalvmClassRegistry registry = getGraalvmClassRegistry();
    Class<? extends Serializer> serializerClass = registry.getSerializerClass(cls);
    if (serializerClass != null) {
      return serializerClass;
    }
    List<TypeResolver> resolvers = registry.getResolvers();
    if (!resolvers.isEmpty()) {
      for (TypeResolver resolver : resolvers) {
        if (resolver != this) {
          TypeInfo typeInfo = resolver.getTypeInfo(cls, false);
          if (typeInfo != null && typeInfo.serializer != null) {
            return resolver.getGraalvmSerializerClass(typeInfo.serializer);
          }
        }
      }
    }
    if (GraalvmSupport.isGraalRuntime()) {
      if (cls.isArray() || Functions.isLambda(cls) || ReflectionUtils.isJdkProxy(cls)) {
        return null;
      }
      throw new RuntimeException(String.format("Class %s is not registered", cls));
    }
    return null;
  }

  protected final Class<? extends Serializer> getCompatibleDeserializerClassFromGraalvmRegistry(
      Class<?> cls, TypeDef typeDef) {
    GraalvmSupport.GraalvmClassRegistry registry = getGraalvmClassRegistry();
    Class<? extends Serializer> deserializerClass = registry.getDeserializerClass(typeDef.getId());
    if (deserializerClass != null) {
      return deserializerClass;
    }
    deserializerClass = registry.getCompatibleDeserializerClass(cls);
    if (deserializerClass != null
        && (!GraalvmSupport.isGraalBuildTime()
            || TypeDef.headerHash(typeDef.getId())
                != TypeDef.headerHash(TypeDef.buildTypeDef(this, cls).getId()))) {
      return deserializerClass;
    }
    if (!registry.hasResolvers()) {
      return null;
    }
    if (GraalvmSupport.isGraalRuntime()) {
      if (Functions.isLambda(cls) || ReflectionUtils.isJdkProxy(cls)) {
        return null;
      }
      throw new RuntimeException(
          String.format(
              "Class %s is not registered, registered classes: %s",
              cls, registry.getDeserializerClasses()));
    }
    return null;
  }

  public GenericType getObjectGenericType() {
    return extRegistry.objectGenericType;
  }

  static final TypeChecker DEFAULT_TYPE_CHECKER = (resolver, className) -> true;

  class ExtRegistry {
    // Here we set it to 1 to avoid calculating it again in `register(Class<?> cls)`.
    int classIdGenerator = 1;
    int userIdGenerator = 0;
    final ArrayList<SerializerFactory> serializerFactories = new ArrayList<>();
    final LongMap<TypeInfo> typeInfoByHeaderHash = new LongMap<>(2, 0.5f);
    // cache absTypeInfo, support custom serializer for abstract or interface.
    // IdentityHashMap is more memory efficient than fory IdentityMap, and this is not in hotpath
    // for query
    final IdentityHashMap<Class<?>, TypeInfo> abstractTypeInfo = new IdentityHashMap<>();
    final IdentityHashMap<Class<?>, TransformedTypeInfo[]> transformedTypeInfo =
        new IdentityHashMap<>();
    // avoid potential recursive call for seq codec generation.
    // ex. A->field1: B, B.field1: A
    final Set<Class<?>> getClassCtx = new HashSet<>();
    TypeChecker typeChecker = DEFAULT_TYPE_CHECKER;
    GenericType objectGenericType;

    final Map<Type, GenericType> genericTypes = new HashMap<>();
    final Map<Class, Map<String, GenericType>> classGenericTypes = new HashMap<>();
    // will be clear after ensureSerializersCompiled
    final Set<TypeInfo> registeredTypeInfos = new HashSet<>(isCrossLanguage() ? 4 : 180);
    boolean ensureSerializersCompiled;

    // shared across multiple fory instances.
    IdentityHashMap<Class<?>, Integer> registeredClassIdMap =
        new IdentityHashMap<>(isCrossLanguage() ? 4 : 200);
    BiMap<String, Class<?>> registeredClasses =
        BiMap.newHashIdentityBiMap(isCrossLanguage() ? 4 : 200);
    final ConcurrentIdentityMap<Class<?>, TypeDef> currentLayerTypeDef;
    // TODO(chaokunyang) Better to  use soft reference, see ObjectStreamClass.
    final ConcurrentHashMap<Tuple2<Class<?>, Boolean>, SortedMap<Member, Descriptor>>
        descriptorsCache;
    final ConcurrentHashMap<List<ClassLoader>, CodeGenerator> codeGeneratorMap;
    final ClassLoader classLoader;

    ExtRegistry(ClassLoader classLoader, SharedRegistry sharedRegistry) {
      this.classLoader = classLoader;
      currentLayerTypeDef = sharedRegistry.currentLayerTypeDef;
      descriptorsCache = sharedRegistry.descriptorsCache;
      codeGeneratorMap = sharedRegistry.codeGeneratorMap;
    }

    void finishRegistration(
        IdentityHashMap<Class<?>, Integer> sharedRegisteredClassIdMap,
        BiMap<String, Class<?>> sharedRegisteredClasses) {
      registeredClassIdMap = sharedRegisteredClassIdMap;
      registeredClasses = sharedRegisteredClasses;
    }

    public boolean isTypeCheckerSet() {
      return typeChecker != DEFAULT_TYPE_CHECKER;
    }
  }
}
