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

package org.apache.fory.builder;

import static org.apache.fory.codegen.CodeGenerator.getPackage;
import static org.apache.fory.codegen.Expression.Invoke.inlineInvoke;
import static org.apache.fory.codegen.Expression.Literal.ofInt;
import static org.apache.fory.codegen.Expression.Literal.ofString;
import static org.apache.fory.codegen.Expression.Reference.fieldRef;
import static org.apache.fory.codegen.ExpressionOptimizer.invokeGenerated;
import static org.apache.fory.codegen.ExpressionUtils.add;
import static org.apache.fory.codegen.ExpressionUtils.bitand;
import static org.apache.fory.codegen.ExpressionUtils.bitor;
import static org.apache.fory.codegen.ExpressionUtils.cast;
import static org.apache.fory.codegen.ExpressionUtils.eq;
import static org.apache.fory.codegen.ExpressionUtils.eqNull;
import static org.apache.fory.codegen.ExpressionUtils.gt;
import static org.apache.fory.codegen.ExpressionUtils.inline;
import static org.apache.fory.codegen.ExpressionUtils.invoke;
import static org.apache.fory.codegen.ExpressionUtils.invokeInline;
import static org.apache.fory.codegen.ExpressionUtils.list;
import static org.apache.fory.codegen.ExpressionUtils.neq;
import static org.apache.fory.codegen.ExpressionUtils.neqNull;
import static org.apache.fory.codegen.ExpressionUtils.not;
import static org.apache.fory.codegen.ExpressionUtils.nullValue;
import static org.apache.fory.codegen.ExpressionUtils.ofEnum;
import static org.apache.fory.codegen.ExpressionUtils.or;
import static org.apache.fory.codegen.ExpressionUtils.shift;
import static org.apache.fory.codegen.ExpressionUtils.subtract;
import static org.apache.fory.codegen.ExpressionUtils.uninline;
import static org.apache.fory.collection.Collections.ofHashSet;
import static org.apache.fory.serializer.CodegenSerializer.LazyInitBeanSerializer;
import static org.apache.fory.serializer.collection.MapFlags.KEY_DECL_TYPE;
import static org.apache.fory.serializer.collection.MapFlags.TRACKING_KEY_REF;
import static org.apache.fory.serializer.collection.MapFlags.TRACKING_VALUE_REF;
import static org.apache.fory.serializer.collection.MapFlags.VALUE_DECL_TYPE;
import static org.apache.fory.serializer.collection.MapLikeSerializer.MAX_CHUNK_SIZE;
import static org.apache.fory.type.TypeUtils.BOOLEAN_TYPE;
import static org.apache.fory.type.TypeUtils.BYTE_TYPE;
import static org.apache.fory.type.TypeUtils.CHAR_TYPE;
import static org.apache.fory.type.TypeUtils.CLASS_TYPE;
import static org.apache.fory.type.TypeUtils.COLLECTION_TYPE;
import static org.apache.fory.type.TypeUtils.DOUBLE_TYPE;
import static org.apache.fory.type.TypeUtils.FLOAT_TYPE;
import static org.apache.fory.type.TypeUtils.INT_TYPE;
import static org.apache.fory.type.TypeUtils.ITERATOR_TYPE;
import static org.apache.fory.type.TypeUtils.LIST_TYPE;
import static org.apache.fory.type.TypeUtils.LONG_TYPE;
import static org.apache.fory.type.TypeUtils.MAP_ENTRY_TYPE;
import static org.apache.fory.type.TypeUtils.MAP_TYPE;
import static org.apache.fory.type.TypeUtils.OBJECT_TYPE;
import static org.apache.fory.type.TypeUtils.PRIMITIVE_BOOLEAN_TYPE;
import static org.apache.fory.type.TypeUtils.PRIMITIVE_BYTE_TYPE;
import static org.apache.fory.type.TypeUtils.PRIMITIVE_INT_TYPE;
import static org.apache.fory.type.TypeUtils.PRIMITIVE_LONG_TYPE;
import static org.apache.fory.type.TypeUtils.PRIMITIVE_SHORT_TYPE;
import static org.apache.fory.type.TypeUtils.PRIMITIVE_VOID_TYPE;
import static org.apache.fory.type.TypeUtils.SET_TYPE;
import static org.apache.fory.type.TypeUtils.SHORT_TYPE;
import static org.apache.fory.type.TypeUtils.STRING_TYPE;
import static org.apache.fory.type.TypeUtils.getRawType;
import static org.apache.fory.type.TypeUtils.isBoxed;
import static org.apache.fory.type.TypeUtils.isPrimitive;
import static org.apache.fory.util.Preconditions.checkArgument;

import java.lang.reflect.Modifier;
import java.util.Collections;
import java.util.HashMap;
import java.util.HashSet;
import java.util.LinkedList;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.StringJoiner;
import java.util.concurrent.ConcurrentHashMap;
import java.util.function.Function;
import java.util.function.Supplier;
import org.apache.fory.Fory;
import org.apache.fory.codegen.Code;
import org.apache.fory.codegen.CodeGenerator;
import org.apache.fory.codegen.CodegenContext;
import org.apache.fory.codegen.Expression;
import org.apache.fory.codegen.Expression.Assign;
import org.apache.fory.codegen.Expression.BitAnd;
import org.apache.fory.codegen.Expression.Break;
import org.apache.fory.codegen.Expression.Cast;
import org.apache.fory.codegen.Expression.ForEach;
import org.apache.fory.codegen.Expression.ForLoop;
import org.apache.fory.codegen.Expression.If;
import org.apache.fory.codegen.Expression.Invoke;
import org.apache.fory.codegen.Expression.ListExpression;
import org.apache.fory.codegen.Expression.Literal;
import org.apache.fory.codegen.Expression.Reference;
import org.apache.fory.codegen.Expression.Return;
import org.apache.fory.codegen.Expression.StaticInvoke;
import org.apache.fory.codegen.Expression.Variable;
import org.apache.fory.codegen.Expression.While;
import org.apache.fory.codegen.ExpressionUtils;
import org.apache.fory.codegen.ExpressionVisitor.ExprHolder;
import org.apache.fory.collection.Tuple2;
import org.apache.fory.config.Config;
import org.apache.fory.context.ReadContext;
import org.apache.fory.context.WriteContext;
import org.apache.fory.memory.MemoryBuffer;
import org.apache.fory.meta.TypeDef;
import org.apache.fory.meta.TypeExtMeta;
import org.apache.fory.platform.GraalvmSupport;
import org.apache.fory.reflect.ObjectInstantiator;
import org.apache.fory.reflect.ReflectionUtils;
import org.apache.fory.reflect.TypeRef;
import org.apache.fory.resolver.ClassResolver;
import org.apache.fory.resolver.RefMode;
import org.apache.fory.resolver.TypeInfo;
import org.apache.fory.resolver.TypeInfoHolder;
import org.apache.fory.resolver.TypeResolver;
import org.apache.fory.serializer.AbstractObjectSerializer;
import org.apache.fory.serializer.CompatibleSerializer;
import org.apache.fory.serializer.DeferedLazySerializer.DeferredLazyObjectSerializer;
import org.apache.fory.serializer.EnumSerializer;
import org.apache.fory.serializer.FieldGroups.SerializationFieldInfo;
import org.apache.fory.serializer.ObjectSerializer;
import org.apache.fory.serializer.PrimitiveSerializers.LongSerializer;
import org.apache.fory.serializer.ReplaceResolveSerializer;
import org.apache.fory.serializer.Serializer;
import org.apache.fory.serializer.StringSerializer;
import org.apache.fory.serializer.UnknownClass.UnknownStruct;
import org.apache.fory.serializer.UnknownClassSerializers;
import org.apache.fory.serializer.collection.CollectionFlags;
import org.apache.fory.serializer.collection.CollectionLikeSerializer;
import org.apache.fory.serializer.collection.CollectionSerializer;
import org.apache.fory.serializer.collection.MapFlags;
import org.apache.fory.serializer.collection.MapLikeSerializer;
import org.apache.fory.serializer.collection.PrimitiveListSerializers;
import org.apache.fory.type.BFloat16;
import org.apache.fory.type.Descriptor;
import org.apache.fory.type.DispatchId;
import org.apache.fory.type.Float16;
import org.apache.fory.type.GenericType;
import org.apache.fory.type.Generics;
import org.apache.fory.type.ScalaTypes;
import org.apache.fory.type.TypeAnnotationUtils;
import org.apache.fory.type.TypeUtils;
import org.apache.fory.type.Types;
import org.apache.fory.util.Preconditions;
import org.apache.fory.util.StringUtils;

/**
 * Generate sequential read/write code for java serialization to speed up performance. It also
 * reduces space overhead introduced by aligning. Codegen only for time-consuming field, others
 * delegate to fory.
 */
@SuppressWarnings("unchecked")
public abstract class BaseObjectCodecBuilder extends CodecBuilder {
  public static final String BUFFER_NAME = "_f_buffer";
  public static final String WRITE_CONTEXT_NAME = "_f_writeContext";
  public static final String READ_CONTEXT_NAME = "_f_readContext";
  public static final String CONSTRUCTOR_TYPE_RESOLVER_NAME = "_f_ctorTypeResolver";
  public static final String TYPE_RESOLVER_NAME = "_f_typeResolver";
  public static final String REF_WRITER_NAME = "_f_refWriter";
  public static final String POJO_CLASS_TYPE_NAME = "_f_classType";
  private static final TypeRef<?> SERIALIZER_TYPE = TypeRef.of(Serializer.class);
  private static final TypeRef<?> COLLECTION_SERIALIZER_TYPE =
      TypeRef.of(CollectionLikeSerializer.class);
  private static final TypeRef<?> MAP_SERIALIZER_TYPE = TypeRef.of(MapLikeSerializer.class);
  private static final TypeRef<?> GENERIC_TYPE = TypeRef.of(GenericType.class);
  private static final TypeRef<?> GENERICS_TYPE = TypeRef.of(Generics.class);
  private static final TypeRef<?> FIELD_INFO_TYPE = TypeRef.of(SerializationFieldInfo.class);

  protected final Fory fory;
  protected final TypeRef<?> concreteTypeResolverType;
  protected final TypeRef<?> concreteRefWriterType;
  protected final Reference typeResolverRef;
  protected final Reference writeContextRef;
  protected final Reference readContextRef;
  protected final Reference refWriterRef;
  protected final TypeResolver typeResolver;
  protected final Config config;
  private final Map<Class<?>, Reference> serializerMap = new HashMap<>();
  private final Map<String, Object> sharedFieldMap = new HashMap<>();
  protected final Class<?> parentSerializerClass;
  private final Map<String, Expression> jitCallbackUpdateFields;
  protected LinkedList<String> walkPath = new LinkedList<>();
  protected final String writeMethodName;
  protected final String readMethodName;
  private final Map<Descriptor, Integer> descriptorDispatchId;

  public BaseObjectCodecBuilder(TypeRef<?> beanType, Fory fory, Class<?> parentSerializerClass) {
    super(new CodegenContext(), beanType);
    this.fory = fory;
    typeResolver = fory.getTypeResolver();
    config = this.typeResolver.getConfig();
    this.parentSerializerClass = parentSerializerClass;
    writeMethodName = "write";
    readMethodName = "read";
    addCommonImports();
    ctx.reserveName(TYPE_RESOLVER_NAME);
    ctx.reserveName(WRITE_CONTEXT_NAME);
    ctx.reserveName(READ_CONTEXT_NAME);
    ctx.reserveName(CONSTRUCTOR_TYPE_RESOLVER_NAME);
    ctx.reserveName(REF_WRITER_NAME);
    // use concrete type to avoid virtual methods call in generated code
    concreteTypeResolverType = TypeRef.of(typeResolver.getClass());
    concreteRefWriterType = TypeRef.of(fory.getWriteContext().getRefWriter().getClass());
    typeResolverRef = fieldRef(TYPE_RESOLVER_NAME, concreteTypeResolverType);
    writeContextRef = new Reference(WRITE_CONTEXT_NAME, TypeRef.of(WriteContext.class), false);
    readContextRef = new Reference(READ_CONTEXT_NAME, TypeRef.of(ReadContext.class), false);
    refWriterRef = new Reference(REF_WRITER_NAME, concreteRefWriterType, false);
    ctx.addField(ctx.type(concreteTypeResolverType), TYPE_RESOLVER_NAME);
    jitCallbackUpdateFields = new HashMap<>();
    descriptorDispatchId = new HashMap<>();
  }

  // Must be static to be shared across the whole process life.
  private static final Map<String, Map<String, Integer>> idGenerator = new ConcurrentHashMap<>();

  public String codecClassName(Class<?> beanClass) {
    String name = ReflectionUtils.getClassNameWithoutPackage(beanClass).replace("$", "_");
    StringBuilder nameBuilder = new StringBuilder(name);
    if (typeResolver.isCrossLanguage()) {
      // Generated classes are different when xlang mode is enabled.
      // So we need to use a different class name for generated serializers.
      nameBuilder.append("Xlang");
    }
    if (typeResolver.trackingRef()) {
      // Generated classes are different when referenceTracking is switched.
      // So we need to use a different name.
      nameBuilder.append("ForyRef");
    } else {
      nameBuilder.append("Fory");
    }
    nameBuilder.append("Codec").append(codecSuffix());
    Map<String, Integer> subGenerator =
        idGenerator.computeIfAbsent(nameBuilder.toString(), k -> new ConcurrentHashMap<>());
    String key = fory.getConfig().getConfigHash() + "_" + CodeGenerator.getClassUniqueId(beanClass);
    Integer id = subGenerator.get(key);
    if (id == null) {
      synchronized (subGenerator) {
        id = subGenerator.computeIfAbsent(key, k -> subGenerator.size());
      }
    }
    nameBuilder.append('_').append(id);
    return nameBuilder.toString();
  }

  public String codecQualifiedClassName(Class<?> beanClass) {
    String pkg = getPackage(beanClass);
    if (StringUtils.isNotBlank(pkg)) {
      return pkg + "." + codecClassName(beanClass);
    } else {
      return codecClassName(beanClass);
    }
  }

  protected abstract String codecSuffix();

  protected <T> T fory(Function<Fory, T> function) {
    return fory.getJITContext().asyncVisitFory(function);
  }

  protected <T> T typeResolver(Function<TypeResolver, T> function) {
    return typeResolver(fory, function);
  }

  protected static <T> T typeResolver(Fory fory, Function<TypeResolver, T> function) {
    return fory.getJITContext().asyncVisitFory(f -> function.apply(f.getTypeResolver()));
  }

  @Override
  protected void cacheObjectInstantiator(Class<?> type) {
    typeResolver.getObjectInstantiator(type);
  }

  @Override
  protected Expression getObjectInstantiator(Class<?> type) {
    cacheObjectInstantiator(type);
    return getOrCreateField(
        false,
        ObjectInstantiator.class,
        ctx.newName("objectInstantiator_" + type.getSimpleName()),
        () ->
            new Invoke(
                typeResolverRef,
                "getObjectInstantiator",
                TypeRef.of(ObjectInstantiator.class),
                getClassExpr(type)));
  }

  protected boolean needWriteRef(TypeRef<?> type) {
    return typeResolver(r -> r.needToWriteRef(type));
  }

  @Override
  public String genCode() {
    ctx.setPackage(getPackage(beanClass));
    String className = codecClassName(beanClass);
    ctx.setClassName(className);
    // don't addImport(beanClass), because user class may name collide.
    ctx.extendsClasses(ctx.type(parentSerializerClass));
    ctx.reserveName(POJO_CLASS_TYPE_NAME);
    Expression encodeExpr = buildEncodeExpression();
    Expression decodeExpr = buildDecodeExpression();
    String constructorCode =
        StringUtils.format(
            ""
                + "super(${typeResolver}, ${cls});\n"
                + "this.${generatedTypeResolver} = (${generatedTypeResolverType}) ${typeResolver};\n"
                + "${typeResolver}.setSerializerIfAbsent(${cls}, this);\n",
            "typeResolver",
            CONSTRUCTOR_TYPE_RESOLVER_NAME,
            "generatedTypeResolver",
            TYPE_RESOLVER_NAME,
            "generatedTypeResolverType",
            ctx.type(concreteTypeResolverType),
            "cls",
            POJO_CLASS_TYPE_NAME);

    ctx.clearExprState();
    String encodeCode = encodeExpr.genCode(ctx).code();
    encodeCode = ctx.optimizeMethodCode(encodeCode);
    encodeCode = encodeCode == null ? "" : encodeCode;
    StringBuilder encodeCodeBuilder =
        new StringBuilder(
            StringUtils.format(
                "${bufferType} ${buffer} = ${writeContext}.getBuffer();\n",
                "bufferType",
                ctx.type(MemoryBuffer.class),
                "buffer",
                BUFFER_NAME,
                "writeContext",
                WRITE_CONTEXT_NAME));
    if (encodeCode.contains(REF_WRITER_NAME)) {
      encodeCodeBuilder.append(
          StringUtils.format(
              "${refWriterType} ${refWriter} = (${refWriterType}) ${writeContext}.getRefWriter();\n",
              "refWriterType",
              ctx.type(concreteRefWriterType),
              "refWriter",
              REF_WRITER_NAME,
              "writeContext",
              WRITE_CONTEXT_NAME));
    }
    encodeCodeBuilder.append(encodeCode);
    encodeCode = encodeCodeBuilder.toString();
    ctx.clearExprState();
    String decodeCode = decodeExpr.genCode(ctx).code();
    decodeCode = ctx.optimizeMethodCode(decodeCode);
    decodeCode = decodeCode == null ? "" : decodeCode;
    decodeCode =
        StringUtils.format(
            "${prefix}${bufferType} ${buffer} = ${readContext}.getBuffer();\n${code}",
            "prefix",
            decodePrefixCode(),
            "bufferType",
            ctx.type(MemoryBuffer.class),
            "buffer",
            BUFFER_NAME,
            "readContext",
            READ_CONTEXT_NAME,
            "code",
            decodeCode);
    ctx.overrideMethod(
        writeMethodName,
        encodeCode,
        void.class,
        WriteContext.class,
        WRITE_CONTEXT_NAME,
        Object.class,
        ROOT_OBJECT_NAME);
    ctx.overrideMethod(
        readMethodName, decodeCode, Object.class, ReadContext.class, READ_CONTEXT_NAME);
    if (generatedReadDataAlwaysAdvances()) {
      ctx.overrideMethod("readDataAlwaysAdvances", "return true;", boolean.class);
    }
    registerJITNotifyCallback();
    ctx.addConstructor(
        constructorCode,
        TypeResolver.class,
        CONSTRUCTOR_TYPE_RESOLVER_NAME,
        Class.class,
        POJO_CLASS_TYPE_NAME);
    return ctx.genCode();
  }

  protected String decodePrefixCode() {
    return "";
  }

  protected boolean generatedReadDataAlwaysAdvances() {
    return false;
  }

  protected static class InvokeHint {
    public boolean genNewMethod;
    public Set<Expression> cutPoints = new HashSet<>();

    public InvokeHint(boolean genNewMethod, Expression... cutPoints) {
      this.genNewMethod = genNewMethod;
      Collections.addAll(this.cutPoints, cutPoints);
    }

    public InvokeHint add(Expression cutPoint) {
      if (cutPoint != null) {
        cutPoints.add(cutPoint);
      }
      return this;
    }

    public InvokeHint copy() {
      InvokeHint invokeHint = new InvokeHint(genNewMethod);
      invokeHint.cutPoints = new HashSet<>(cutPoints);
      return invokeHint;
    }

    @Override
    public String toString() {
      return "InvokeHint{" + "genNewMethod=" + genNewMethod + ", cutPoints=" + cutPoints + '}';
    }
  }

  protected void registerJITNotifyCallback() {
    // build encode/decode expr before add constructor to fill up jitCallbackUpdateFields.
    if (!jitCallbackUpdateFields.isEmpty()) {
      StringJoiner stringJoiner = new StringJoiner(", ", "registerJITNotifyCallback(this,", ");\n");
      for (Map.Entry<String, Expression> entry : jitCallbackUpdateFields.entrySet()) {
        Code.ExprCode exprCode = entry.getValue().genCode(ctx);
        if (StringUtils.isNotBlank(exprCode.code())) {
          stringJoiner.add(exprCode.code());
        }
        stringJoiner.add("\"" + entry.getKey() + "\"");
        stringJoiner.add(exprCode.value().toString());
      }
      // add this code after field serialization initialization to avoid
      // it overrides field updates by this callback.
      ctx.addInitCode(stringJoiner.toString());
    }
  }

  /**
   * Add common imports to reduce generated code size to speed up jit. Since user class are
   * qualified, there won't be any conflict even if user class has the same name as fory classes.
   *
   * @see CodeGenerator#getClassUniqueId
   */
  protected void addCommonImports() {
    ctx.addImports(Fory.class, MemoryBuffer.class, WriteContext.class, ReadContext.class);
    ctx.addImports(TypeInfo.class, TypeInfoHolder.class, ClassResolver.class);
    ctx.addImport(Generated.class);
    ctx.addImports(LazyInitBeanSerializer.class, EnumSerializer.class);
    ctx.addImports(Serializer.class, StringSerializer.class);
    ctx.addImports(ObjectSerializer.class, CompatibleSerializer.class);
    ctx.addImports(CollectionLikeSerializer.class, MapLikeSerializer.class);
  }

  /**
   * Returns an expression that serialize an nullable <code>inputObject</code> to <code>buffer
   * </code>.
   */
  protected Expression serializeFor(
      Expression inputObject, Expression buffer, TypeRef<?> typeRef, boolean generateNewMethod) {
    return serializeFor(inputObject, buffer, typeRef, null, generateNewMethod);
  }

  protected Expression serializeFor(
      Expression inputObject,
      Expression buffer,
      TypeRef<?> typeRef,
      Expression serializer,
      boolean generateNewMethod) {
    if (needWriteRef(typeRef)) {
      return new If(
          not(writeRefOrNull(buffer, inputObject)),
          serializeForNotNull(inputObject, buffer, typeRef, serializer, generateNewMethod));
    } else {
      // if typeToken is not final, ref tracking of subclass will be ignored too.
      if (typeRef.isPrimitive()) {
        return serializeForNotNull(inputObject, buffer, typeRef, serializer, generateNewMethod);
      }
      Expression action =
          new ListExpression(
              new Invoke(
                  buffer, "writeByte", new Literal(Fory.NOT_NULL_VALUE_FLAG, PRIMITIVE_BYTE_TYPE)),
              serializeForNotNull(inputObject, buffer, typeRef, serializer, generateNewMethod));
      return new If(
          eqNull(inputObject),
          new Invoke(buffer, "writeByte", new Literal(Fory.NULL_FLAG, PRIMITIVE_BYTE_TYPE)),
          action);
    }
  }

  protected Expression serializeField(
      Expression fieldValue, Expression buffer, Descriptor descriptor) {
    TypeRef<?> typeRef = descriptor.getTypeRef();
    boolean nullable = descriptor.isNullable();
    // descriptor.isTrackingRef() already includes the needWriteRef check
    boolean useRefTracking = descriptor.isTrackingRef();

    if (useRefTracking) {
      return new If(
          not(writeRefOrNull(buffer, fieldValue)),
          serializeForNotNullForField(fieldValue, buffer, descriptor, null));
    } else {
      // if typeToken is not final, ref tracking of subclass will be ignored too.
      if (typeRef.isPrimitive()) {
        return serializeForNotNullForField(fieldValue, buffer, descriptor, null);
      }
      if (nullable) {
        Expression action =
            new ListExpression(
                new Invoke(buffer, "writeByte", Literal.ofByte(Fory.NOT_NULL_VALUE_FLAG)),
                serializeForNotNullForField(fieldValue, buffer, descriptor, null));
        return new If(
            eqNull(fieldValue),
            new Invoke(buffer, "writeByte", Literal.ofByte(Fory.NULL_FLAG)),
            action);
      } else {
        return serializeForNotNullForField(fieldValue, buffer, descriptor, null);
      }
    }
  }

  private Expression serializeForNotNullForField(
      Expression inputObject, Expression buffer, Descriptor descriptor, Expression serializer) {
    TypeRef<?> typeRef = descriptor.getTypeRef();
    Class<?> clz = getRawType(typeRef);
    if (isPrimitiveLikeDescriptor(descriptor, clz)) {
      return serializePrimitiveField(inputObject, buffer, descriptor);
    } else {
      if (clz == String.class) {
        return StringSerializer.writeStringExpr(
            getOrCreateStringSerializer(), buffer, inputObject, config.compressString());
      }
      Expression action;
      if (usesPrimitiveListArrayProtocol(descriptor)) {
        serializer = getPrimitiveListArraySerializer(clz);
        action = serializeForNotNullObjectForField(inputObject, buffer, descriptor, serializer);
      } else if (useCollectionSerialization(descriptor)) {
        TypeRef<?> elementType = null;
        if (usesPrimitiveListCollectionProtocol(descriptor)) {
          serializer = getPrimitiveListCollectionSerializer(clz);
          elementType = TypeAnnotationUtils.getPrimitiveListElementTypeRef(descriptor);
        }
        action =
            serializeForCollection(buffer, inputObject, typeRef, serializer, true, elementType);
      } else if (useMapSerialization(typeRef)) {
        action = serializeForMap(buffer, inputObject, typeRef, serializer, true);
      } else {
        action = serializeForNotNullObjectForField(inputObject, buffer, descriptor, serializer);
      }
      return action;
    }
  }

  private Expression serializePrimitiveField(
      Expression inputObject, Expression buffer, Descriptor descriptor) {
    int dispatchId = getNumericDescriptorDispatchId(descriptor);
    switch (dispatchId) {
      case DispatchId.BOOL:
        return new Invoke(buffer, "writeBoolean", inputObject);
      case DispatchId.INT8:
        return new Invoke(buffer, "writeByte", inputObject);
      case DispatchId.UINT8:
        return new Invoke(buffer, "writeByte", primitiveIntValue(inputObject, descriptor));
      case DispatchId.CHAR:
        return new Invoke(buffer, "writeChar", inputObject);
      case DispatchId.INT16:
        return new Invoke(buffer, "writeInt16", inputObject);
      case DispatchId.UINT16:
        return new Invoke(buffer, "writeInt16", primitiveShortValue(inputObject, descriptor));
      case DispatchId.INT32:
        return new Invoke(buffer, "writeInt32", inputObject);
      case DispatchId.UINT32:
        return new Invoke(buffer, "writeInt32", primitiveIntValue(inputObject, descriptor));
      case DispatchId.VARINT32:
        return new Invoke(buffer, "writeVarInt32", inputObject);
      case DispatchId.VAR_UINT32:
        return new Invoke(buffer, "writeVarUInt32", primitiveIntValue(inputObject, descriptor));
      case DispatchId.INT64:
      case DispatchId.UINT64:
        return new Invoke(buffer, "writeInt64", inputObject);
      case DispatchId.VARINT64:
        return new Invoke(buffer, "writeVarInt64", inputObject);
      case DispatchId.TAGGED_INT64:
        return new Invoke(buffer, "writeTaggedInt64", inputObject);
      case DispatchId.VAR_UINT64:
        return new Invoke(buffer, "writeVarUInt64", inputObject);
      case DispatchId.TAGGED_UINT64:
        return new Invoke(buffer, "writeTaggedUInt64", inputObject);
      case DispatchId.FLOAT32:
        return new Invoke(buffer, "writeFloat32", inputObject);
      case DispatchId.FLOAT64:
        return new Invoke(buffer, "writeFloat64", inputObject);
      case DispatchId.FLOAT16:
        return new Invoke(buffer, "writeInt16", new Invoke(inputObject, "toBits", SHORT_TYPE));
      case DispatchId.BFLOAT16:
        return new Invoke(buffer, "writeInt16", new Invoke(inputObject, "toBits", SHORT_TYPE));
      default:
        throw new IllegalStateException("Unsupported dispatchId: " + dispatchId);
    }
  }

  private Expression primitiveShortValue(Expression inputObject, Descriptor descriptor) {
    return inputObject.type().isPrimitive()
        ? cast(inputObject, PRIMITIVE_SHORT_TYPE)
        : new Invoke(
            boxedNumericValue(inputObject, descriptor), "shortValue", PRIMITIVE_SHORT_TYPE);
  }

  private Expression primitiveShortValue(Expression inputObject, TypeRef<?> typeRef) {
    return inputObject.type().isPrimitive()
        ? cast(inputObject, PRIMITIVE_SHORT_TYPE)
        : new Invoke(boxedNumericValue(inputObject, typeRef), "shortValue", PRIMITIVE_SHORT_TYPE);
  }

  private Expression primitiveIntValue(Expression inputObject, Descriptor descriptor) {
    return inputObject.type().isPrimitive()
        ? cast(inputObject, PRIMITIVE_INT_TYPE)
        : new Invoke(boxedNumericValue(inputObject, descriptor), "intValue", PRIMITIVE_INT_TYPE);
  }

  private Expression primitiveIntValue(Expression inputObject, TypeRef<?> typeRef) {
    return inputObject.type().isPrimitive()
        ? cast(inputObject, PRIMITIVE_INT_TYPE)
        : new Invoke(boxedNumericValue(inputObject, typeRef), "intValue", PRIMITIVE_INT_TYPE);
  }

  private Expression boxedNumericValue(Expression inputObject, Descriptor descriptor) {
    return boxedNumericValue(inputObject, descriptor.getTypeRef());
  }

  private Expression boxedNumericValue(Expression inputObject, TypeRef<?> typeRef) {
    return Number.class.isAssignableFrom(getRawType(inputObject.type()))
        ? inputObject
        : cast(inputObject, typeRef);
  }

  private Expression serializePrimitive(
      Expression inputObject, Expression buffer, TypeRef<?> typeRef) {
    TypeExtMeta extMeta = typeRef.getTypeExtMeta();
    if (extMeta != null) {
      switch (extMeta.typeId()) {
        case Types.INT8:
          return new Invoke(buffer, "writeByte", inputObject);
        case Types.UINT8:
          return new Invoke(buffer, "writeByte", primitiveIntValue(inputObject, typeRef));
        case Types.INT16:
          return new Invoke(buffer, "writeInt16", inputObject);
        case Types.UINT16:
          return new Invoke(buffer, "writeInt16", primitiveShortValue(inputObject, typeRef));
        case Types.INT32:
          return new Invoke(buffer, "writeInt32", inputObject);
        case Types.UINT32:
          return new Invoke(buffer, "writeInt32", primitiveIntValue(inputObject, typeRef));
        case Types.VARINT32:
          return new Invoke(buffer, "writeVarInt32", inputObject);
        case Types.VAR_UINT32:
          return new Invoke(buffer, "writeVarUInt32", primitiveIntValue(inputObject, typeRef));
        case Types.INT64:
        case Types.UINT64:
          return new Invoke(buffer, "writeInt64", inputObject);
        case Types.VARINT64:
          return new Invoke(buffer, "writeVarInt64", inputObject);
        case Types.TAGGED_INT64:
          return new Invoke(buffer, "writeTaggedInt64", inputObject);
        case Types.VAR_UINT64:
          return new Invoke(buffer, "writeVarUInt64", inputObject);
        case Types.TAGGED_UINT64:
          return new Invoke(buffer, "writeTaggedUInt64", inputObject);
        default:
          break;
      }
    }
    return serializePrimitive(inputObject, buffer, getRawType(typeRef));
  }

  private Expression serializePrimitive(Expression inputObject, Expression buffer, Class<?> clz) {
    // for primitive, inline call here to avoid java boxing, rather call corresponding serializer.
    if (clz == byte.class || clz == Byte.class) {
      return new Invoke(buffer, "writeByte", inputObject);
    } else if (clz == boolean.class || clz == Boolean.class) {
      return new Invoke(buffer, "writeBoolean", inputObject);
    } else if (clz == char.class || clz == Character.class) {
      return new Invoke(buffer, "writeChar", inputObject);
    } else if (clz == short.class || clz == Short.class) {
      return new Invoke(buffer, "writeInt16", inputObject);
    } else if (clz == int.class || clz == Integer.class) {
      String func = config.compressInt() ? "writeVarInt32" : "writeInt32";
      return new Invoke(buffer, func, inputObject);
    } else if (clz == long.class || clz == Long.class) {
      return LongSerializer.writeInt64(buffer, inputObject, config.longEncoding(), true);
    } else if (clz == float.class || clz == Float.class) {
      return new Invoke(buffer, "writeFloat32", inputObject);
    } else if (clz == double.class || clz == Double.class) {
      return new Invoke(buffer, "writeFloat64", inputObject);
    } else {
      throw new IllegalStateException("impossible");
    }
  }

  private Expression serializeForNotNullObjectForField(
      Expression inputObject, Expression buffer, Descriptor descriptor, Expression serializer) {
    TypeRef<?> typeRef = descriptor.getTypeRef();
    Class<?> clz = getRawType(typeRef);
    if (isEnumType(clz)) {
      Expression enumSerializer = serializer == null ? getSerializerForField(clz) : serializer;
      if (hasEnumValueMethods(enumSerializer)) {
        Class<?> serializerClass = getRawType(enumSerializer.type());
        Expression value =
            EnumSerializer.class.isAssignableFrom(serializerClass)
                ? cast(inputObject, TypeRef.of(Enum.class))
                : inputObject;
        return new Invoke(enumSerializer, "writeValue", writeContextRef(), buffer, value);
      }
      return new Invoke(enumSerializer, writeMethodName, writeContextRef(), inputObject);
    }
    if (serializer != null) {
      return new Invoke(serializer, writeMethodName, writeContextRef(), inputObject);
    }
    if (isMonomorphic(descriptor)) {
      // Use descriptor to get the appropriate serializer
      serializer = getSerializerForField(clz);
      return new Invoke(serializer, writeMethodName, writeContextRef(), inputObject);
    } else {
      return writeForNotNullNonFinalObject(inputObject, buffer, typeRef);
    }
  }

  private Expression getSerializerForField(Class<?> cls) {
    if (!SerializationFieldInfo.isFinalReplacementField(typeResolver, cls)) {
      return getOrCreateSerializer(cls);
    }
    // Built-in leaves such as Instant also declare writeReplace. Keep their concrete read
    // return type so the generated reader does not charge them an extra level of depth.
    TypeInfo resolved = typeResolver(r -> r.getTypeInfo(cls, false));
    if (resolved != null
        && !Types.isUserDefinedType(resolved.getTypeId())
        && !(resolved.getSerializer() instanceof ReplaceResolveSerializer)) {
      return getOrCreateSerializer(cls);
    }
    // A container element of the same class still needs the resolver's serializer. Generated
    // classes are shared across registries, so select the field codec in the constructor.
    String key = "replacementField:" + cls.getName();
    Reference field = fieldMap.get(key);
    if (field == null) {
      String name = ctx.newName("replacementFieldSerializer");
      Expression info =
          inlineInvoke(typeResolverRef, "getTypeInfo", classInfoTypeRef, getClassExpr(cls));
      ctx.addField(
          true,
          ctx.type(Serializer.class),
          name,
          new StaticInvoke(
              SerializationFieldInfo.class,
              "getFieldSerializer",
              SERIALIZER_TYPE,
              typeResolverRef,
              info));
      field = fieldRef(name, SERIALIZER_TYPE);
      fieldMap.put(key, field);
    }
    return field;
  }

  private static boolean isEnumType(Class<?> cls) {
    return cls != Enum.class && Enum.class.isAssignableFrom(cls);
  }

  private static boolean hasEnumValueMethods(Expression serializer) {
    Class<?> serializerClass = getRawType(serializer.type());
    // UnknownEnumSerializer is enum-shaped but does not extend EnumSerializer.
    return EnumSerializer.class.isAssignableFrom(serializerClass)
        || UnknownClassSerializers.UnknownEnumSerializer.class.isAssignableFrom(serializerClass);
  }

  protected Expression serializeForNullable(
      Expression inputObject, Expression buffer, TypeRef<?> typeRef, boolean nullable) {
    return serializeForNullable(inputObject, buffer, typeRef, null, false, nullable);
  }

  protected Expression serializeForNullable(
      Expression inputObject,
      Expression buffer,
      TypeRef<?> typeRef,
      Expression serializer,
      boolean generateNewMethod,
      boolean nullable) {
    if (needWriteRef(typeRef)) {
      return new If(
          not(writeRefOrNull(buffer, inputObject)),
          serializeForNotNull(inputObject, buffer, typeRef, serializer, generateNewMethod));
    } else {
      // if typeToken is not final, ref tracking of subclass will be ignored too.
      if (typeRef.isPrimitive()) {
        return serializeForNotNull(inputObject, buffer, typeRef, serializer, generateNewMethod);
      }
      if (nullable) {
        Expression action =
            new ListExpression(
                new Invoke(buffer, "writeByte", Literal.ofByte(Fory.NOT_NULL_VALUE_FLAG)),
                serializeForNotNull(inputObject, buffer, typeRef, serializer, generateNewMethod));
        return new If(
            eqNull(inputObject),
            new Invoke(buffer, "writeByte", Literal.ofByte(Fory.NULL_FLAG)),
            action);
      } else {
        return serializeForNotNull(inputObject, buffer, typeRef, serializer, generateNewMethod);
      }
    }
  }

  protected Expression writeRefOrNull(Expression buffer, Expression object) {
    return inlineInvoke(refWriterRef(), "writeRefOrNull", PRIMITIVE_BOOLEAN_TYPE, buffer, object);
  }

  protected Expression serializeForNotNull(
      Expression inputObject, Expression buffer, TypeRef<?> typeRef) {
    boolean genNewMethod = useCollectionSerialization(typeRef) || useMapSerialization(typeRef);
    return serializeForNotNull(inputObject, buffer, typeRef, null, genNewMethod);
  }

  /**
   * Returns an expression that serialize an not null <code>inputObject</code> to <code>buffer
   * </code>.
   */
  private Expression serializeForNotNull(
      Expression inputObject, Expression buffer, TypeRef<?> typeRef, boolean generateNewMethod) {
    return serializeForNotNull(inputObject, buffer, typeRef, null, generateNewMethod);
  }

  private Expression serializeForNotNull(
      Expression inputObject, Expression buffer, TypeRef<?> typeRef, Expression serializer) {
    boolean genNewMethod = useCollectionSerialization(typeRef) || useMapSerialization(typeRef);
    return serializeForNotNull(inputObject, buffer, typeRef, serializer, genNewMethod);
  }

  private Expression serializeForNotNull(
      Expression inputObject,
      Expression buffer,
      TypeRef<?> typeRef,
      Expression serializer,
      boolean generateNewMethod) {
    Class<?> clz = getRawType(typeRef);
    if (isPrimitive(clz) || isBoxed(clz)) {
      return serializePrimitive(inputObject, buffer, typeRef);
    } else {
      if (clz == String.class) {
        return StringSerializer.writeStringExpr(
            getOrCreateStringSerializer(), buffer, inputObject, config.compressString());
      }
      Expression action;
      // this is different from ITERABLE_TYPE in RowCodecBuilder. In row-format we don't need to
      // ensure
      // class consistence, we only need to ensure interface consistence. But in java serialization,
      // we need to ensure class consistence.
      if (useCollectionSerialization(typeRef)) {
        action =
            serializeForCollection(buffer, inputObject, typeRef, serializer, generateNewMethod);
      } else if (useMapSerialization(typeRef)) {
        action = serializeForMap(buffer, inputObject, typeRef, serializer, generateNewMethod);
      } else {
        action = serializeForNotNullObject(inputObject, buffer, typeRef, serializer);
      }
      return action;
    }
  }

  protected boolean useCollectionSerialization(TypeRef<?> typeRef) {
    return useCollectionSerialization(TypeUtils.getRawType(typeRef));
  }

  protected boolean useCollectionSerialization(Descriptor descriptor) {
    return typeResolver(r -> r.isCollectionDescriptor(descriptor));
  }

  protected boolean useCollectionSerialization(Class<?> type) {
    return typeResolver(r -> r.isCollection(type));
  }

  protected boolean useMapSerialization(TypeRef<?> typeRef) {
    return useMapSerialization(TypeUtils.getRawType(typeRef));
  }

  protected boolean useMapSerialization(Class<?> type) {
    return typeResolver(r -> r.isMap(type));
  }

  protected int getNumericDescriptorDispatchId(Descriptor descriptor) {
    int dispatchId =
        descriptorDispatchId.computeIfAbsent(
            descriptor, d -> DispatchId.getDispatchId(typeResolver, d));
    Class<?> rawType = descriptor.getRawType();
    Preconditions.checkArgument(
        TypeUtils.unwrap(rawType).isPrimitive()
            || dispatchId == DispatchId.FLOAT16
            || dispatchId == DispatchId.BFLOAT16);
    return dispatchId;
  }

  private boolean isPrimitiveLikeDescriptor(Descriptor descriptor, Class<?> rawType) {
    if (isPrimitive(rawType) || isBoxed(rawType)) {
      return true;
    }
    return rawType == Float16.class || rawType == BFloat16.class;
  }

  /**
   * Whether the provided type should be taken as final. Although the <code>clz</code> can be final,
   * the method can still return false. For example, we return false in meta share mode to write
   * class defs for the non-inner final types.
   */
  protected boolean isMonomorphic(Class<?> clz) {
    return typeResolver(r -> r.isMonomorphic(clz));
  }

  protected boolean isMonomorphic(TypeRef<?> typeRef) {
    return isMonomorphic(typeRef.getRawType());
  }

  protected boolean isMonomorphic(Descriptor descriptor) {
    return typeResolver(r -> r.isMonomorphic(descriptor));
  }

  protected Expression serializeForNotNullObject(
      Expression inputObject, Expression buffer, TypeRef<?> typeRef, Expression serializer) {
    Class<?> clz = getRawType(typeRef);
    if (serializer != null) {
      return new Invoke(serializer, writeMethodName, writeContextRef(), inputObject);
    }
    if (isMonomorphic(clz)) {
      serializer = getOrCreateSerializer(clz);
      return new Invoke(serializer, writeMethodName, writeContextRef(), inputObject);
    } else {
      return writeForNotNullNonFinalObject(inputObject, buffer, typeRef);
    }
  }

  // Note that `CompatibleCodecBuilder` may mark some final objects as non-final.
  protected Expression writeForNotNullNonFinalObject(
      Expression inputObject, Expression buffer, TypeRef<?> typeRef) {
    Class<?> clz = getRawType(typeRef);
    Expression clsExpr = new Invoke(inputObject, "getClass", "cls", CLASS_TYPE);
    ListExpression writeClassAndObject = new ListExpression();
    Expression exactClassWrite = exactClassWrite(inputObject, buffer, clz);
    Tuple2<Reference, Boolean> classInfoRef = addTypeInfoField(clz);
    Expression classInfo = classInfoRef.f0;
    if (classInfoRef.f1) {
      writeClassAndObject.add(
          new If(
              neq(new Invoke(classInfo, "getType", CLASS_TYPE), clsExpr),
              new Assign(
                  classInfo,
                  inlineInvoke(typeResolverRef, "getTypeInfo", classInfoTypeRef, clsExpr))));
    }
    if (!typeResolver.isCompatible() && clz != Object.class) {
      writeClassAndObject.add(
          new Invoke(
              typeResolverRef, "checkNonEvolvingUnboundSubclass", getClassExpr(clz), classInfo));
    }
    writeClassAndObject.add(
        typeResolver(r -> r.writeClassExpr(typeResolverRef, writeContextRef(), classInfo)));
    writeClassAndObject.add(
        new Invoke(
            invokeInline(classInfo, "getSerializer", getSerializerType(clz)),
            writeMethodName,
            PRIMITIVE_VOID_TYPE,
            writeContextRef(),
            inputObject));
    Expression write =
        exactClassWrite == null
            ? writeClassAndObject
            : new If(eq(clsExpr, getClassExpr(clz)), exactClassWrite, writeClassAndObject, false);
    return invokeGenerated(
        ctx, writeCutPoints(buffer, inputObject), write, "writeClassAndObject", false);
  }

  private Expression exactClassWrite(Expression inputObject, Expression buffer, Class<?> clz) {
    if (clz.isInterface() || Modifier.isAbstract(clz.getModifiers())) {
      return null;
    }
    Reference typeInfo = addExactTypeInfoField(clz);
    Expression serializer = getOrCreateSerializer(clz);
    return new ListExpression(
        typeResolver(
            r -> r.writeExactClassExpr(typeResolverRef, writeContextRef(), buffer, typeInfo, clz)),
        new Invoke(
            serializer, writeMethodName, PRIMITIVE_VOID_TYPE, writeContextRef(), inputObject));
  }

  protected Expression writeTypeInfo(
      Expression buffer, Expression clsExpr, Class<?> declaredClass, boolean returnSerializer) {
    ListExpression writeClassAction = new ListExpression();
    Tuple2<Reference, Boolean> classInfoRef = addTypeInfoField(declaredClass);
    Expression classInfo = classInfoRef.f0;
    writeClassAction.add(
        new If(
            neq(inlineInvoke(classInfo, "getType", CLASS_TYPE), clsExpr),
            new Assign(
                classInfo,
                inlineInvoke(typeResolverRef, "getTypeInfo", classInfoTypeRef, clsExpr))));
    writeClassAction.add(
        typeResolver(r -> r.writeClassExpr(typeResolverRef, writeContextRef(), classInfo)));
    if (returnSerializer) {
      writeClassAction.add(
          invoke(classInfo, "getSerializer", "serializer", getSerializerType(declaredClass)));
    }
    return writeClassAction;
  }

  /**
   * Returns a serializer expression which will be used to call write/read method to avoid virtual
   * methods calls in most situations.
   */
  protected Expression getOrCreateSerializer(Class<?> cls) {
    // Not need to check cls final, take collection writeSameTypeElements as an example.
    // Preconditions.checkArgument(isMonomorphic(cls), cls);
    Reference serializerRef = serializerMap.get(cls);
    if (serializerRef == null) {
      // potential recursive call for seq codec generation is handled in `getSerializerClass`.
      Class<? extends Serializer> serializerClass = typeResolver(r -> r.getSerializerClass(cls));
      TypeInfo typeInfo = typeResolver(r -> r.getTypeInfo(cls, false));
      // Another registry using this generated class may supply a custom serializer for the hook.
      if (serializerClass == ReplaceResolveSerializer.class
          || (typeInfo != null && Types.isExtType(typeInfo.getTypeId()))) {
        serializerClass = Serializer.class;
      }

      Preconditions.checkNotNull(serializerClass, "Unsupported for class " + cls);
      if (!ReflectionUtils.isPublic(serializerClass)) {
        // TODO(chaokunyang) add jdk17+ unexported class check.
        // non-public class can't be accessed in generated class.
        serializerClass = Serializer.class;
      } else if (isHiddenClass(serializerClass)) {
        // Hidden generated serializers are represented by their Class object but cannot be named
        // or loaded from Java source, so generated fields must use the stable Serializer type.
        serializerClass = Serializer.class;
      } else {
        ClassLoader beanClassClassLoader = beanClass.getClassLoader();
        if (beanClassClassLoader == null) {
          beanClassClassLoader = Thread.currentThread().getContextClassLoader();
          if (beanClassClassLoader == null) {
            beanClassClassLoader = Fory.class.getClassLoader();
          }
        }
        try {
          beanClassClassLoader.loadClass(serializerClass.getName());
        } catch (ClassNotFoundException e) {
          // If `cls` is loaded in another class different from `beanClassClassLoader`,
          // then serializerClass is loaded in another class different from `beanClassClassLoader`.
          serializerClass = LazyInitBeanSerializer.class;
        }
        if (serializerClass == LazyInitBeanSerializer.class
            || serializerClass == ObjectSerializer.class
            || serializerClass == CompatibleSerializer.class
            || serializerClass == DeferredLazyObjectSerializer.class) {
          // field init may get jit serializer, which will cause cast exception if not use base
          // type.
          serializerClass = Serializer.class;
        }
      }
      if (useCollectionSerialization(cls)
          && !CollectionLikeSerializer.class.isAssignableFrom(serializerClass)) {
        serializerClass = CollectionLikeSerializer.class;
      } else if (useMapSerialization(cls)
          && !MapLikeSerializer.class.isAssignableFrom(serializerClass)) {
        serializerClass = MapLikeSerializer.class;
      }
      Expression fieldTypeExpr = getClassExpr(cls);
      // Don't invoke `Serializer.newSerializer` here, since it(ex. ObjectSerializer) may set itself
      // as global serializer, which overwrite serializer updates in jit callback.
      Expression newSerializerExpr =
          inlineInvoke(typeResolverRef, "getRawSerializer", SERIALIZER_TYPE, fieldTypeExpr);
      String name = ctx.newName(StringUtils.uncapitalize(serializerClass.getSimpleName()));
      // It's ok it jit already finished and this method return false, in such cases
      // `serializerClass` is already jit generated class.
      boolean hasJITResult = fory.getJITContext().hasJITResult(cls);
      if (hasJITResult) {
        jitCallbackUpdateFields.put(name, getClassExpr(cls));
        ctx.addField(
            false, ctx.type(Serializer.class), name, cast(newSerializerExpr, SERIALIZER_TYPE));
        serializerRef = new Reference(name, SERIALIZER_TYPE, false);
      } else {
        TypeRef<? extends Serializer> serializerTypeRef = TypeRef.of(serializerClass);
        ctx.addField(
            true, ctx.type(serializerClass), name, cast(newSerializerExpr, serializerTypeRef));
        serializerRef = fieldRef(name, serializerTypeRef);
      }
      serializerMap.put(cls, serializerRef);
    }
    return serializerRef;
  }

  private static boolean isHiddenClass(Class<?> cls) {
    try {
      return (Boolean) Class.class.getMethod("isHidden").invoke(cls);
    } catch (ReflectiveOperationException | RuntimeException e) {
      return false;
    }
  }

  protected Expression getOrCreateStringSerializer() {
    return getOrCreateSerializer(String.class);
  }

  protected Expression getClassExpr(Class<?> cls) {
    if (sourcePublicAccessible(cls)) {
      return Literal.ofClass(cls);
    } else {
      String name = cls.getName();
      if (cls.isArray()) {
        Tuple2<Class<?>, Integer> info = TypeUtils.getArrayComponentInfo(cls);
        name = StringUtils.repeat("a", info.f1) + "_" + info.f0.getName();
      }
      name = name.replace(".", "_");
      return staticClassFieldExpr(cls, "__class__" + name);
    }
  }

  private final Map<TypeRef<?>, String> namesForSharedGenericTypeFields = new HashMap<>();

  protected Expression getGenericTypeField(TypeRef<?> typeRef) {
    // create a field name from generic type, so multiple call of same generic type will reuse the
    // same field.
    String name =
        namesForSharedGenericTypeFields.computeIfAbsent(
            typeRef,
            k -> {
              String prefix;
              if (typeRef.getRawType().isArray()) {
                Tuple2<Class<?>, Integer> info =
                    TypeUtils.getArrayComponentInfo(typeRef.getRawType());
                prefix = info.f0.getSimpleName() + "_arr" + info.f1;
              } else {
                prefix = typeRef.getRawType().getSimpleName();
              }
              return StringUtils.uncapitalize(prefix) + namesForSharedGenericTypeFields.size();
            });

    String rawKey = typeRef.getTypeKey();
    String lookupKey =
        typeResolver(
            r -> {
              GenericType gt = r.getGenericTypeInStruct(beanClass, rawKey);
              if (gt.getCls() != Object.class || typeRef.getRawType() == Object.class) {
                return rawKey;
              }
              return TypeRef.of(typeRef.getType()).getTypeKey();
            });
    return getOrCreateField(
        false,
        GenericType.class,
        name,
        () ->
            new Invoke(
                typeResolverRef,
                "getGenericTypeInStruct",
                GENERIC_TYPE,
                beanClassExpr(),
                ofString(lookupKey)));
  }

  /**
   * The boolean value in tuple indicates whether the classinfo needs update.
   *
   * @return false for tuple field1 if the classinfo doesn't need update.
   */
  protected Tuple2<Reference, Boolean> addTypeInfoField(Class<?> cls) {
    Expression classInfoExpr;
    boolean needUpdate = !ReflectionUtils.isMonomorphic(cls);
    String key;
    if (!needUpdate) {
      key = "classInfo:" + cls;
    } else {
      key = "classInfo:" + cls + walkPath;
    }
    Tuple2<Reference, Boolean> classInfoRef = (Tuple2<Reference, Boolean>) sharedFieldMap.get(key);
    if (classInfoRef != null) {
      return classInfoRef;
    }
    if (!needUpdate) {
      Expression clsExpr = getClassExpr(cls);
      classInfoExpr = inlineInvoke(typeResolverRef, "getTypeInfo", classInfoTypeRef, clsExpr);
      // Use `ctx.freshName(cls)` to avoid wrong name for arr type.
      String name = ctx.newName(ctx.newName(cls) + "TypeInfo");
      ctx.addField(true, ctx.type(TypeInfo.class), name, classInfoExpr);
      classInfoRef = Tuple2.of(fieldRef(name, classInfoTypeRef), false);
    } else {
      classInfoExpr = inlineInvoke(typeResolverRef, "nilTypeInfo", classInfoTypeRef);
      String name = ctx.newName(cls, "TypeInfo");
      ctx.addField(false, ctx.type(TypeInfo.class), name, classInfoExpr);
      // Can't use fieldRef, since the field is not final.
      classInfoRef = Tuple2.of(new Reference(name, classInfoTypeRef), true);
    }
    sharedFieldMap.put(key, classInfoRef);
    return classInfoRef;
  }

  protected Reference addExactTypeInfoField(Class<?> cls) {
    String key = "exactClassInfo:" + cls;
    Reference reference = (Reference) sharedFieldMap.get(key);
    if (reference != null) {
      return reference;
    }
    Expression classInfoExpr =
        inlineInvoke(typeResolverRef, "getTypeInfo", classInfoTypeRef, getClassExpr(cls));
    String name = ctx.newName(ctx.newName(cls) + "ExactTypeInfo");
    ctx.addField(true, ctx.type(TypeInfo.class), name, classInfoExpr);
    reference = fieldRef(name, classInfoTypeRef);
    sharedFieldMap.put(key, reference);
    return reference;
  }

  protected Reference addTypeInfoHolderField(Class<?> cls) {
    return addTypeInfoHolderField(cls, "TypeInfoHolder");
  }

  private Reference addTypeInfoHolderField(Class<?> cls, String fieldSuffix) {
    // Final type need to write classinfo when meta share enabled.
    String fieldKey;
    if (ReflectionUtils.isMonomorphic(cls)) {
      fieldKey = fieldSuffix + ":" + cls;
    } else {
      fieldKey = fieldSuffix + ":" + cls + walkPath;
    }
    Reference reference = (Reference) sharedFieldMap.get(fieldKey);
    if (reference != null) {
      return reference;
    }
    Expression classInfoHolderExpr =
        inlineInvoke(typeResolverRef, "nilTypeInfoHolder", classInfoHolderTypeRef);
    String name = ctx.newName(cls, fieldSuffix);
    ctx.addField(true, ctx.type(TypeInfoHolder.class), name, classInfoHolderExpr);
    // The class info field read only once, no need to shallow.
    reference = new Reference(name, classInfoHolderTypeRef);
    sharedFieldMap.put(fieldKey, reference);
    return reference;
  }

  protected Reference addWriteTypeInfoHolderField(Class<?> cls) {
    // Compatible reads may retain remote schema metadata. Keep generated collection writes on a
    // distinct local cache even when both paths have the same class and walk path.
    return addTypeInfoHolderField(cls, "WriteTypeInfoHolder");
  }

  protected Expression readTypeInfo(Class<?> cls, Expression ignored) {
    return readTypeInfo(cls, ignored, true);
  }

  protected Expression readTypeInfo(Class<?> cls, Expression ignored, boolean inlineReadTypeInfo) {
    if (cls == UnknownStruct.class) {
      Expression unknownCls = Literal.ofClass(UnknownStruct.class);
      return inlineReadTypeInfo
          ? inlineInvoke(
              typeResolverRef, "readTypeInfo", classInfoTypeRef, readContextRef, unknownCls)
          : new Invoke(
              typeResolverRef, "readTypeInfo", classInfoTypeRef, readContextRef, unknownCls);
    }
    if (cls != null
        && cls != Object.class
        && !cls.isInterface()
        && (cls.isEnum()
            || (ScalaTypes.SCALA_AVAILABLE && ScalaTypes.isScalaEnumType(cls))
            || !ReflectionUtils.isAbstract(cls))
        && typeResolver(r -> r.isSerializable(cls))) {
      Reference classInfoRef = addExactTypeInfoField(cls);
      if (inlineReadTypeInfo) {
        return inlineInvoke(
            typeResolverRef, "readTypeInfo", classInfoTypeRef, readContextRef, classInfoRef);
      } else {
        return new Invoke(
            typeResolverRef, "readTypeInfo", classInfoTypeRef, readContextRef, classInfoRef);
      }
    }
    Reference classInfoHolderRef = addTypeInfoHolderField(cls);
    if (inlineReadTypeInfo) {
      return inlineInvoke(
          typeResolverRef, "readTypeInfo", classInfoTypeRef, readContextRef, classInfoHolderRef);
    } else {
      return new Invoke(
          typeResolverRef, "readTypeInfo", classInfoTypeRef, readContextRef, classInfoHolderRef);
    }
  }

  protected TypeRef<?> getSerializerType(TypeRef<?> objType) {
    return getSerializerType(objType.getRawType());
  }

  protected TypeRef<?> getSerializerType(Class<?> objType) {
    if (useCollectionSerialization(objType)) {
      return COLLECTION_SERIALIZER_TYPE;
    } else if (useMapSerialization(objType)) {
      return MAP_SERIALIZER_TYPE;
    }
    return SERIALIZER_TYPE;
  }

  /**
   * Return an expression to write a collection to <code>buffer</code>. This expression can have
   * better efficiency for final element type. For final element type, it doesn't have to write
   * class info, no need to forward to <code>fory</code>.
   *
   * @param generateNewMethod Generated code for nested container will be greater than 325 bytes,
   *     which is not possible for inlining, and if code is bigger, jit compile may also be skipped.
   */
  protected Expression serializeForCollection(
      Expression buffer,
      Expression collection,
      TypeRef<?> typeRef,
      Expression serializer,
      boolean generateNewMethod) {
    return serializeForCollection(buffer, collection, typeRef, serializer, generateNewMethod, null);
  }

  protected Expression serializeForCollection(
      Expression buffer,
      Expression collection,
      TypeRef<?> typeRef,
      Expression serializer,
      boolean generateNewMethod,
      TypeRef<?> elementTypeOverride) {
    // get serializer, write class info if necessary.
    if (serializer == null) {
      Class<?> clz = getRawType(typeRef);
      if (isMonomorphic(clz)) {
        serializer = getOrCreateSerializer(clz);
      } else {
        ListExpression writeClassAction = new ListExpression();
        Tuple2<Reference, Boolean> classInfoRef = addTypeInfoField(clz);
        Expression classInfo = classInfoRef.f0;
        Expression clsExpr = new Invoke(collection, "getClass", "cls", CLASS_TYPE);
        writeClassAction.add(
            new If(
                neq(new Invoke(classInfo, "getType", CLASS_TYPE), clsExpr),
                new Assign(
                    classInfo,
                    inlineInvoke(typeResolverRef, "getTypeInfo", classInfoTypeRef, clsExpr))));
        writeClassAction.add(
            typeResolver(r -> r.writeClassExpr(typeResolverRef, writeContextRef(), classInfo)));
        writeClassAction.add(
            new Return(invokeInline(classInfo, "getSerializer", getSerializerType(typeRef))));
        // Spit this into a separate method to avoid method too big to inline.
        serializer =
            invokeGenerated(
                ctx,
                writeCutPoints(buffer, collection),
                writeClassAction,
                "writeCollectionTypeInfo",
                false);
      }
    } else if (!TypeRef.of(CollectionLikeSerializer.class).isSupertypeOf(serializer.type())) {
      serializer = cast(serializer, TypeRef.of(CollectionLikeSerializer.class), "colSerializer");
    }
    TypeRef<?> elementType =
        elementTypeOverride == null ? getElementType(typeRef) : elementTypeOverride;
    // write collection data.
    Expression ifExpr =
        new If(
            inlineInvoke(serializer, "supportCodegenHook", PRIMITIVE_BOOLEAN_TYPE),
            writeCollectionData(buffer, collection, serializer, elementType),
            new Invoke(serializer, writeMethodName, writeContextRef(), collection));
    // Wrap collection and ifExpr in a ListExpression to ensure collection is evaluated before the
    // If. This is necessary because 'collection' is used in both branches of the If expression.
    // Without this, the code generator would assign collection to a variable inside the
    // then-branch, and then try to use that variable name in the else-branch where it's out of
    // scope.
    ListExpression actions = new ListExpression(collection, ifExpr);
    if (generateNewMethod) {
      return invokeGenerated(
          ctx, writeCutPoints(buffer, collection, serializer), actions, "writeCollection", false);
    }
    return actions;
  }

  private TypeRef<?> getElementType(TypeRef<?> typeRef) {
    TypeRef<?> elementType = TypeUtils.getElementType(typeRef);
    if (elementType.equals(typeRef)) {
      elementType = OBJECT_TYPE;
    }
    return elementType;
  }

  private boolean usesPrimitiveListCollectionProtocol(Descriptor descriptor) {
    return TypeUtils.isPrimitiveListClass(descriptor.getRawType())
        && typeResolver(r -> r.isCollectionDescriptor(descriptor));
  }

  private boolean usesPrimitiveListArrayProtocol(Descriptor descriptor) {
    return TypeUtils.isPrimitiveListClass(descriptor.getRawType())
        && TypeAnnotationUtils.isArrayType(descriptor);
  }

  private Expression getPrimitiveListCollectionSerializer(Class<?> cls) {
    return getOrCreateField(
        false,
        CollectionLikeSerializer.class,
        StringUtils.uncapitalize(cls.getSimpleName()) + "CollectionSerializer",
        () ->
            new Expression.NewInstance(
                TypeRef.of(CollectionSerializer.class), typeResolverRef, getClassExpr(cls)));
  }

  private Expression getPrimitiveListArraySerializer(Class<?> cls) {
    return getOrCreateField(
        false,
        Serializer.class,
        StringUtils.uncapitalize(cls.getSimpleName()) + "ArraySerializer",
        () ->
            new StaticInvoke(
                PrimitiveListSerializers.class,
                "createArraySerializer",
                SERIALIZER_TYPE,
                typeResolverRef,
                getClassExpr(cls)));
  }

  protected Expression writeCollectionData(
      Expression buffer, Expression collection, Expression serializer, TypeRef<?> elementType) {
    Invoke onCollectionWrite =
        new Invoke(
            serializer,
            "onCollectionWrite",
            TypeUtils.collectionOf(elementType),
            writeContextRef(),
            collection);
    boolean isList = List.class.isAssignableFrom(getRawType(collection.type()));
    collection =
        isList ? new Cast(onCollectionWrite.inline(), LIST_TYPE, "list") : onCollectionWrite;
    Expression size = new Invoke(collection, "size", PRIMITIVE_INT_TYPE);
    walkPath.add(elementType.toString());
    ListExpression builder = new ListExpression();
    Class<?> elemClass = TypeUtils.getRawType(elementType);
    boolean trackingRef = needWriteRef(elementType);
    Tuple2<Expression, Invoke> writeElementsHeader =
        writeElementsHeader(elemClass, trackingRef, serializer, buffer, collection);
    Expression flags = writeElementsHeader.f0;
    builder.add(flags);
    boolean finalType = isMonomorphic(elemClass);
    if (finalType) {
      if (trackingRef) {
        builder.add(
            writeContainerElements(elementType, true, null, null, buffer, collection, size));
      } else {
        Expression declSameNoNull =
            eq(flags, ofInt(CollectionFlags.DECL_SAME_TYPE_NOT_HAS_NULL), "declSameNoNull");
        Literal hasNullFlag = ofInt(CollectionFlags.HAS_NULL);
        Expression hasNull = eq(new BitAnd(flags, hasNullFlag), hasNullFlag, "hasNull");
        builder.add(
            declSameNoNull,
            hasNull,
            new If(
                declSameNoNull,
                writeContainerElements(elementType, false, null, null, buffer, collection, size),
                writeContainerElements(elementType, false, null, hasNull, buffer, collection, size),
                false));
      }
    } else {
      Literal flag = ofInt(CollectionFlags.IS_SAME_TYPE);
      Expression sameElementClass = eq(new BitAnd(flags, flag), flag, "sameElementClass");
      builder.add(sameElementClass);
      //  if ((flags & Flags.NOT_DECL_ELEMENT_TYPE) == Flags.NOT_DECL_ELEMENT_TYPE)
      Literal isDeclTypeFlag = ofInt(CollectionFlags.IS_DECL_ELEMENT_TYPE);
      Expression isDeclType = eq(new BitAnd(flags, isDeclTypeFlag), isDeclTypeFlag);
      Expression elemSerializer; // make it in scope of `if(sameElementClass)`
      boolean maybeDecl = typeResolver(r -> r.isSerializable(elemClass));
      TypeRef<?> serializerType = getSerializerType(elementType);
      if (maybeDecl) {
        elemSerializer =
            new If(
                isDeclType,
                cast(getOrCreateSerializer(elemClass), serializerType),
                cast(writeElementsHeader.f1.inline(), serializerType),
                false,
                serializerType);
      } else {
        elemSerializer = cast(writeElementsHeader.f1.inline(), serializerType);
      }
      elemSerializer = uninline(elemSerializer);
      Expression action;
      if (trackingRef) {
        // declared elem type may be Object, but all actual elem are same type,
        // and they don't track ref, so we still need actual ref flags.
        Literal trackingRefFlag = ofInt(CollectionFlags.TRACKING_REF);
        Expression trackRef = eq(new BitAnd(flags, trackingRefFlag), trackingRefFlag, "trackRef");
        Literal hasNullFlag = ofInt(CollectionFlags.HAS_NULL);
        Expression hasNull = eq(new BitAnd(flags, hasNullFlag), hasNullFlag, "hasNull");
        builder.add(trackRef);
        builder.add(hasNull);
        ListExpression writeBuilder = new ListExpression(elemSerializer);
        writeBuilder.add(
            new If(
                trackRef,
                writeContainerElements(
                    elementType, true, elemSerializer, null, buffer, collection, size),
                writeContainerElements(
                    elementType, false, elemSerializer, hasNull, buffer, collection, size),
                false));
        Set<Expression> cutPoint = writeCutPoints(buffer, collection, size, trackRef, hasNull);
        if (maybeDecl) {
          cutPoint.add(flags);
        }
        Expression differentTypeWrite =
            new If(
                trackRef,
                writeContainerElements(elementType, true, null, null, buffer, collection, size),
                writeContainerElements(elementType, false, null, hasNull, buffer, collection, size),
                false);
        action =
            new If(
                sameElementClass,
                invokeGenerated(ctx, cutPoint, writeBuilder, "sameElementClassWrite", false),
                differentTypeWrite);
      } else {
        // if declared elem type don't track ref, all elements must not write ref.
        Expression declSameNoNull =
            eq(flags, ofInt(CollectionFlags.DECL_SAME_TYPE_NOT_HAS_NULL), "declSameNoNull");
        Literal hasNullFlag = ofInt(CollectionFlags.HAS_NULL);
        Expression hasNull = eq(new BitAnd(flags, hasNullFlag), hasNullFlag, "hasNull");
        builder.add(declSameNoNull, hasNull);
        Expression declaredNoNullWrite = null;
        if (maybeDecl) {
          declaredNoNullWrite =
              invokeGenerated(
                  ctx,
                  writeCutPoints(buffer, collection, size),
                  writeContainerElements(
                      elementType,
                      false,
                      cast(getOrCreateSerializer(elemClass), serializerType),
                      null,
                      buffer,
                      collection,
                      size),
                  "declSameNoNullWrite",
                  false);
        }
        ListExpression writeBuilder = new ListExpression(elemSerializer);
        writeBuilder.add(
            writeContainerElements(
                elementType, false, elemSerializer, hasNull, buffer, collection, size));
        Set<Expression> cutPoint = writeCutPoints(buffer, collection, size, hasNull);
        if (maybeDecl) {
          cutPoint.add(flags);
        }
        action =
            new If(
                sameElementClass,
                invokeGenerated(ctx, cutPoint, writeBuilder, "sameElementClassWrite", false),
                writeContainerElements(
                    elementType, false, null, hasNull, buffer, collection, size));
        if (declaredNoNullWrite != null) {
          action = new If(declSameNoNull, declaredNoNullWrite, action, false);
        }
      }
      builder.add(action);
    }
    walkPath.removeLast();
    return new ListExpression(
        onCollectionWrite,
        new If(gt(size, ofInt(0)), builder),
        new Invoke(serializer, "onCollectionWriteFinish", collection));
  }

  /**
   * Write collection elements header: flags and maybe elements classinfo. Keep this consistent with
   * `CollectionLikeSerializer#writeElementsHeader`.
   *
   * @return Tuple(flags, Nullable ( element serializer))
   */
  private Tuple2<Expression, Invoke> writeElementsHeader(
      Class<?> elementType,
      boolean trackingRef,
      Expression collectionSerializer,
      Expression buffer,
      Expression value) {
    if (isMonomorphic(elementType)) {
      Expression bitmap;
      if (trackingRef) {
        bitmap =
            new ListExpression(
                new Invoke(buffer, "writeByte", ofInt(CollectionFlags.DECL_SAME_TYPE_TRACKING_REF)),
                ofInt(CollectionFlags.DECL_SAME_TYPE_TRACKING_REF));
      } else {
        bitmap =
            new Invoke(
                collectionSerializer, "writeNullabilityHeader", PRIMITIVE_INT_TYPE, buffer, value);
      }
      return Tuple2.of(bitmap, null);
    } else {
      Expression elementTypeExpr = getClassExpr(elementType);
      Expression classInfoHolder = addWriteTypeInfoHolderField(elementType);
      Expression bitmap;
      if (trackingRef) {
        if (elementType == Object.class) {
          bitmap =
              new Invoke(
                  collectionSerializer,
                  "writeTypeHeader",
                  PRIMITIVE_INT_TYPE,
                  writeContextRef(),
                  value,
                  classInfoHolder);
        } else {
          bitmap =
              new Invoke(
                  collectionSerializer,
                  "writeTypeHeader",
                  PRIMITIVE_INT_TYPE,
                  writeContextRef(),
                  value,
                  elementTypeExpr,
                  classInfoHolder);
        }
      } else {
        bitmap =
            new Invoke(
                collectionSerializer,
                "writeTypeNullabilityHeader",
                PRIMITIVE_INT_TYPE,
                writeContextRef(),
                value,
                elementTypeExpr,
                classInfoHolder);
      }
      Invoke serializer = new Invoke(classInfoHolder, "getSerializer", SERIALIZER_TYPE);
      return Tuple2.of(bitmap, serializer);
    }
  }

  private Expression writeContainerElements(
      TypeRef<?> elementType,
      boolean trackingRef,
      Expression serializer,
      Expression hasNull,
      Expression buffer,
      Expression collection,
      Expression size) {
    ExprHolder exprHolder =
        ExprHolder.of("buffer", buffer, "hasNull", hasNull, "serializer", serializer);
    // If `List#get` raise UnsupportedException, we should make this collection class un-jit able.
    boolean isList = List.class.isAssignableFrom(getRawType(collection.type()));
    if (isList) {
      exprHolder.add("list", collection);
      return new ForLoop(
          new Literal(0, PRIMITIVE_INT_TYPE),
          size,
          new Literal(1, PRIMITIVE_INT_TYPE),
          i -> {
            Invoke elem = new Invoke(exprHolder.get("list"), "get", OBJECT_TYPE, false, i);
            return writeContainerElement(
                exprHolder.get("buffer"),
                elem,
                elementType,
                trackingRef,
                exprHolder.get("hasNull"),
                exprHolder.get("serializer"));
          });
    } else {
      return new ForEach(
          collection,
          false,
          (i, elem) ->
              writeContainerElement(
                  exprHolder.get("buffer"),
                  elem,
                  elementType,
                  trackingRef,
                  exprHolder.get("hasNull"),
                  exprHolder.get("serializer")));
    }
  }

  private Expression writeContainerElement(
      Expression buffer,
      Expression elem,
      TypeRef<?> elementType,
      boolean trackingRef,
      Expression hasNull,
      Expression elemSerializer) {
    boolean generateNewMethod =
        useCollectionSerialization(elementType) || useMapSerialization(elementType);
    Class<?> rawType = getRawType(elementType);
    boolean finalType = isMonomorphic(rawType);
    elem = tryCastIfPublic(elem, elementType);
    Expression write;
    if (trackingRef) {
      if (finalType) {
        write =
            new If(
                not(writeRefOrNull(buffer, elem)),
                serializeForNotNull(elem, buffer, elementType, generateNewMethod));
      } else {
        write =
            new If(
                not(writeRefOrNull(buffer, elem)),
                serializeForNotNull(elem, buffer, elementType, elemSerializer, generateNewMethod));
      }
    } else {
      if (hasNull != null) {
        Expression writeNotNullInNullBranch =
            finalType
                ? serializeForNotNull(elem, buffer, elementType, generateNewMethod)
                : serializeForNotNull(elem, buffer, elementType, elemSerializer, generateNewMethod);
        Expression writeNotNull =
            finalType
                ? serializeForNotNull(elem, buffer, elementType, generateNewMethod)
                : serializeForNotNull(elem, buffer, elementType, elemSerializer, generateNewMethod);
        write =
            new If(
                hasNull,
                new If(
                    eqNull(elem),
                    new Invoke(buffer, "writeByte", Literal.ofByte(Fory.NULL_FLAG)),
                    new ListExpression(
                        new Invoke(buffer, "writeByte", Literal.ofByte(Fory.NOT_NULL_VALUE_FLAG)),
                        writeNotNullInNullBranch)),
                writeNotNull,
                false);
      } else {
        write =
            finalType
                ? serializeForNotNull(elem, buffer, elementType, generateNewMethod)
                : serializeForNotNull(elem, buffer, elementType, elemSerializer, generateNewMethod);
      }
    }
    return new ListExpression(elem, write);
  }

  /**
   * Return an expression to write a map to <code>buffer</code>. This expression can have better
   * efficiency for final key/value type. For final key/value type, it doesn't have to write class
   * info, no need to forward to <code>fory</code>.
   */
  protected Expression serializeForMap(
      Expression buffer,
      Expression map,
      TypeRef<?> typeRef,
      Expression serializer,
      boolean generateNewMethod) {
    if (serializer == null) {
      Class<?> clz = getRawType(typeRef);
      if (isMonomorphic(clz)) {
        serializer = getOrCreateSerializer(clz);
      } else {
        ListExpression writeClassAction = new ListExpression();
        Tuple2<Reference, Boolean> classInfoRef = addTypeInfoField(clz);
        Expression classInfo = classInfoRef.f0;
        Expression clsExpr = new Invoke(map, "getClass", "cls", CLASS_TYPE);
        writeClassAction.add(
            new If(
                neq(new Invoke(classInfo, "getType", CLASS_TYPE), clsExpr),
                new Assign(
                    classInfo,
                    inlineInvoke(typeResolverRef, "getTypeInfo", classInfoTypeRef, clsExpr))));
        // Note: writeClassExpr is thread safe.
        writeClassAction.add(
            typeResolver(r -> r.writeClassExpr(typeResolverRef, writeContextRef(), classInfo)));
        writeClassAction.add(
            new Return(invokeInline(classInfo, "getSerializer", MAP_SERIALIZER_TYPE)));
        // Spit this into a separate method to avoid method too big to inline.
        serializer =
            invokeGenerated(
                ctx, writeCutPoints(buffer, map), writeClassAction, "writeMapTypeInfo", false);
      }
    } else if (!MapLikeSerializer.class.isAssignableFrom(serializer.type().getRawType())) {
      serializer = cast(serializer, TypeRef.of(MapLikeSerializer.class), "mapSerializer");
    }
    Expression ifExpr =
        new If(
            inlineInvoke(serializer, "supportCodegenHook", PRIMITIVE_BOOLEAN_TYPE),
            jitWriteMap(buffer, map, serializer, typeRef),
            new Invoke(serializer, writeMethodName, writeContextRef(), map));
    // Wrap map and ifExpr in a ListExpression to ensure map is evaluated before the If.
    // This is necessary because 'map' is used in both branches of the If expression.
    // Without this, the code generator would assign map to a variable inside the then-branch,
    // and then try to use that variable name in the else-branch where it's out of scope.
    Expression write = new ListExpression(map, ifExpr);
    if (generateNewMethod) {
      return invokeGenerated(
          ctx, writeCutPoints(buffer, map, serializer), write, "writeMap", false);
    }
    return write;
  }

  private Tuple2<TypeRef<?>, TypeRef<?>> getMapKeyValueType(TypeRef<?> typeRef) {
    Tuple2<TypeRef<?>, TypeRef<?>> keyValueType = TypeUtils.getMapKeyValueType(typeRef);
    TypeRef<?> keyType = keyValueType.f0;
    TypeRef<?> valueType = keyValueType.f1;
    if (keyType.equals(typeRef)) {
      keyType = OBJECT_TYPE;
    }
    if (valueType.equals(typeRef)) {
      valueType = OBJECT_TYPE;
    }
    return Tuple2.of(keyType, valueType);
  }

  private Expression jitWriteMap(
      Expression buffer, Expression map, Expression serializer, TypeRef<?> typeRef) {
    Tuple2<TypeRef<?>, TypeRef<?>> keyValueType = getMapKeyValueType(typeRef);
    TypeRef<?> keyType = keyValueType.f0;
    TypeRef<?> valueType = keyValueType.f1;
    map =
        new Invoke(
            serializer, "onMapWrite", TypeUtils.mapOf(keyType, valueType), writeContextRef(), map);
    Expression iterator =
        new Invoke(inlineInvoke(map, "entrySet", SET_TYPE), "iterator", ITERATOR_TYPE);
    Expression entry = cast(inlineInvoke(iterator, "next", OBJECT_TYPE), MAP_ENTRY_TYPE, "entry");
    boolean keyMonomorphic = isMonomorphic(keyType);
    boolean valueMonomorphic = isMonomorphic(valueType);
    boolean inline = keyMonomorphic && valueMonomorphic;
    Class<?> keyTypeRawType = keyType.getRawType();
    Class<?> valueTypeRawType = valueType.getRawType();
    boolean trackingKeyRef = needWriteRef(keyType);
    boolean trackingValueRef = needWriteRef(valueType);
    Tuple2<Expression, Expression> mapKVSerializer =
        getMapKVSerializer(keyTypeRawType, valueTypeRawType);
    Expression keySerializer = mapKVSerializer.f0;
    Expression valueSerializer = mapKVSerializer.f1;
    While whileAction =
        new While(
            neqNull(entry),
            () -> {
              boolean hasGenerics =
                  keyTypeRawType != Object.class || valueTypeRawType != Object.class;
              String method = hasGenerics ? "writeJavaNullChunkGeneric" : "writeJavaNullChunk";
              GenericType keyGenericType = typeResolver(r -> r.buildGenericType(keyType));
              GenericType valueGenericType = typeResolver(r -> r.buildGenericType(valueType));
              if (keyGenericType.hasGenericParameters()
                  || valueGenericType.hasGenericParameters()) {
                method = "writeJavaNullChunkGeneric";
              } else if (keyMonomorphic && valueMonomorphic) {
                if (!trackingKeyRef && !trackingValueRef) {
                  method = "writeNullChunkKVFinalNoRef";
                } else {
                  method = "writeJavaNullChunk";
                }
              }
              Expression writeNullChunk;
              if (method.equals("writeJavaNullChunkGeneric")) {
                writeNullChunk =
                    inlineInvoke(
                        serializer,
                        method,
                        MAP_ENTRY_TYPE,
                        writeContextRef(),
                        entry,
                        iterator,
                        getGenericTypeField(keyType),
                        getGenericTypeField(valueType));
              } else {
                writeNullChunk =
                    inlineInvoke(
                        serializer,
                        method,
                        MAP_ENTRY_TYPE,
                        writeContextRef(),
                        entry,
                        iterator,
                        keySerializer,
                        valueSerializer);
              }
              Expression writeChunk = writeChunk(buffer, entry, iterator, keyType, valueType);
              return new ListExpression(
                  new Assign(entry, writeNullChunk),
                  new If(
                      neqNull(entry), inline ? writeChunk : new Assign(entry, inline(writeChunk))));
            });
    return new ListExpression(
        new If(not(inlineInvoke(map, "isEmpty", PRIMITIVE_BOOLEAN_TYPE)), whileAction),
        new Invoke(serializer, "onMapWriteFinish", map));
  }

  private Tuple2<Expression, Expression> getMapKVSerializer(Class<?> keyType, Class<?> valueType) {
    Expression keySerializer, valueSerializer;
    boolean keyMonomorphic = isMonomorphic(keyType);
    boolean valueMonomorphic = isMonomorphic(valueType);
    if (keyMonomorphic && valueMonomorphic) {
      keySerializer = getOrCreateSerializer(keyType);
      valueSerializer = getOrCreateSerializer(valueType);
    } else if (keyMonomorphic) {
      keySerializer = getOrCreateSerializer(keyType);
      valueSerializer = nullValue(SERIALIZER_TYPE);
    } else if (valueMonomorphic) {
      keySerializer = nullValue(SERIALIZER_TYPE);
      valueSerializer = getOrCreateSerializer(valueType);
    } else {
      keySerializer = nullValue(SERIALIZER_TYPE);
      valueSerializer = nullValue(SERIALIZER_TYPE);
    }
    return Tuple2.of(keySerializer, valueSerializer);
  }

  private TypeRef<?> getMapChunkLocalType(TypeRef<?> typeRef) {
    Class<?> rawType = typeRef.getRawType();
    if (sourcePublicAccessible(rawType)) {
      return typeRef;
    }
    return TypeRef.of(CodeGenerator.getSourcePublicAccessibleParentClass(rawType));
  }

  private TypeRef<?> mapChunkLocalType(TypeRef<?> typeRef, boolean monomorphic) {
    if (monomorphic || useCollectionSerialization(typeRef) || useMapSerialization(typeRef)) {
      return getMapChunkLocalType(typeRef);
    }
    return OBJECT_TYPE;
  }

  private Expression mapEntryRead(Expression entry, String methodName, TypeRef<?> localType) {
    Expression value = inlineInvoke(entry, methodName, OBJECT_TYPE);
    if (localType.equals(OBJECT_TYPE)) {
      return value;
    }
    return new Cast(value, localType, "mapEntryValue", true, false);
  }

  private Expression mapEntryLocal(
      Expression entry, String methodName, String namePrefix, TypeRef<?> localType) {
    if (localType.equals(OBJECT_TYPE)) {
      return new Invoke(entry, methodName, namePrefix, OBJECT_TYPE);
    }
    return new Cast(
        inlineInvoke(entry, methodName, OBJECT_TYPE), localType, namePrefix, false, false);
  }

  private Expression writeMapChunkElement(
      Expression value,
      Expression buffer,
      TypeRef<?> typeRef,
      Expression serializer,
      boolean monomorphic) {
    if (!monomorphic && value.type().equals(OBJECT_TYPE)) {
      // Dynamic non-container chunks already wrote runtime type info. Keep the local as Object so
      // raw maps with a value outside the declared generic type do not fail before that serializer
      // gets the value.
      return new Invoke(serializer, writeMethodName, writeContextRef(), value);
    }
    return serializeForNotNull(value, buffer, typeRef, serializer);
  }

  protected Expression writeChunk(
      Expression buffer,
      Expression entry,
      Expression iterator,
      TypeRef<?> keyType,
      TypeRef<?> valueType) {
    ListExpression expressions = new ListExpression();
    boolean keyMonomorphic = isMonomorphic(keyType);
    boolean valueMonomorphic = isMonomorphic(valueType);
    Class<?> keyTypeRawType = keyType.getRawType();
    Class<?> valueTypeRawType = valueType.getRawType();
    TypeRef<?> keyLocalType = mapChunkLocalType(keyType, keyMonomorphic);
    TypeRef<?> valueLocalType = mapChunkLocalType(valueType, valueMonomorphic);
    Expression key =
        keyMonomorphic
            ? new Variable("key", keyLocalType)
            : mapEntryLocal(entry, "getKey", "key", keyLocalType);
    Expression value =
        valueMonomorphic
            ? new Variable("value", valueLocalType)
            : mapEntryLocal(entry, "getValue", "value", valueLocalType);
    Expression keyTypeExpr =
        keyMonomorphic
            ? getClassExpr(keyTypeRawType)
            : new Invoke(key, "getClass", "keyType", CLASS_TYPE);
    Expression valueTypeExpr =
        valueMonomorphic
            ? getClassExpr(valueTypeRawType)
            : new Invoke(value, "getClass", "valueType", CLASS_TYPE);
    Expression writePlaceHolder = new Invoke(buffer, "writeInt16", Literal.ofShort((short) -1));
    Expression chunkSizeOffset =
        subtract(
            inlineInvoke(buffer, "writerIndex", PRIMITIVE_INT_TYPE), ofInt(1), "chunkSizeOffset");
    expressions.add(
        key,
        value,
        keyTypeExpr,
        valueTypeExpr,
        writePlaceHolder,
        chunkSizeOffset,
        writePlaceHolder,
        chunkSizeOffset);

    Expression chunkHeader;
    Expression keySerializer, valueSerializer;
    boolean trackingKeyRef = needWriteRef(keyType);
    boolean trackingValueRef = needWriteRef(valueType);
    Expression keyWriteRef = Literal.ofBoolean(trackingKeyRef);
    Expression valueWriteRef = Literal.ofBoolean(trackingValueRef);
    boolean inline = keyMonomorphic && valueMonomorphic;
    if (keyMonomorphic && valueMonomorphic) {
      keySerializer = getOrCreateSerializer(keyTypeRawType);
      valueSerializer = getOrCreateSerializer(valueTypeRawType);
      int header = KEY_DECL_TYPE | VALUE_DECL_TYPE;
      if (trackingKeyRef) {
        header |= TRACKING_KEY_REF;
      }
      if (trackingValueRef) {
        header |= TRACKING_VALUE_REF;
      }
      chunkHeader = ofInt(header);
      expressions.add(chunkHeader);
    } else if (keyMonomorphic) {
      int header = KEY_DECL_TYPE;
      if (trackingKeyRef) {
        header |= TRACKING_KEY_REF;
      }
      keySerializer = getOrCreateSerializer(keyTypeRawType);
      walkPath.add("value:" + valueType);
      valueSerializer = writeTypeInfo(buffer, valueTypeExpr, valueTypeRawType, true);
      walkPath.removeLast();
      chunkHeader = ExpressionUtils.ofInt("chunkHeader", header);
      expressions.add(chunkHeader);
      if (trackingValueRef) {
        // value type may be subclass and not track ref.
        valueWriteRef =
            new Invoke(valueSerializer, "needToWriteRef", "valueWriteRef", PRIMITIVE_BOOLEAN_TYPE);
        expressions.add(
            new If(
                valueWriteRef,
                new Assign(chunkHeader, bitor(chunkHeader, ofInt(TRACKING_VALUE_REF)))));
      }
    } else if (valueMonomorphic) {
      walkPath.add("key:" + keyType);
      keySerializer = writeTypeInfo(buffer, keyTypeExpr, keyTypeRawType, true);
      walkPath.removeLast();
      valueSerializer = getOrCreateSerializer(valueTypeRawType);
      int header = VALUE_DECL_TYPE;
      if (trackingValueRef) {
        header |= TRACKING_VALUE_REF;
      }
      chunkHeader = ExpressionUtils.ofInt("chunkHeader", header);
      expressions.add(chunkHeader);
      if (trackingKeyRef) {
        // key type may be subclass and not track ref.
        keyWriteRef =
            new Invoke(keySerializer, "needToWriteRef", "keyWriteRef", PRIMITIVE_BOOLEAN_TYPE);
        expressions.add(
            new If(
                keyWriteRef, new Assign(chunkHeader, bitor(chunkHeader, ofInt(TRACKING_KEY_REF)))));
      }
    } else {
      walkPath.add("key:" + keyType);
      keySerializer = writeTypeInfo(buffer, keyTypeExpr, keyTypeRawType, true);
      walkPath.removeLast();
      walkPath.add("value:" + valueType);
      valueSerializer = writeTypeInfo(buffer, valueTypeExpr, valueTypeRawType, true);
      walkPath.removeLast();
      chunkHeader = ExpressionUtils.ofInt("chunkHeader", 0);
      expressions.add(chunkHeader);
      if (trackingKeyRef) {
        // key type may be subclass and not track ref.
        keyWriteRef =
            new Invoke(keySerializer, "needToWriteRef", "keyWriteRef", PRIMITIVE_BOOLEAN_TYPE);
        expressions.add(
            new If(
                keyWriteRef, new Assign(chunkHeader, bitor(chunkHeader, ofInt(TRACKING_KEY_REF)))));
      }
      if (trackingValueRef) {
        // key type may be subclass and not track ref.
        valueWriteRef =
            new Invoke(valueSerializer, "needToWriteRef", "valueWriteRef", PRIMITIVE_BOOLEAN_TYPE);
        expressions.add(
            new If(
                valueWriteRef,
                new Assign(chunkHeader, bitor(chunkHeader, ofInt(TRACKING_VALUE_REF)))));
      }
    }
    Expression chunkSize = ExpressionUtils.ofInt("chunkSize", 0);
    expressions.add(
        keySerializer,
        valueSerializer,
        keyWriteRef,
        valueWriteRef,
        new Invoke(buffer, "putByte", subtract(chunkSizeOffset, ofInt(1)), chunkHeader),
        chunkSize);
    Expression keyWriteRefExpr = keyWriteRef;
    Expression valueWriteRefExpr = valueWriteRef;
    While writeLoop =
        new While(
            Literal.ofBoolean(true),
            () -> {
              // Map.Entry is public but generated codecs may be package peers of non-public key or
              // value types. Invoke as Object, then cast with this builder's source-access rules.
              Expression keyAssign = new Assign(key, mapEntryRead(entry, "getKey", keyLocalType));
              Expression valueAssign =
                  new Assign(value, mapEntryRead(entry, "getValue", valueLocalType));
              Expression breakCondition;
              if (keyMonomorphic && valueMonomorphic) {
                breakCondition = or(eqNull(key), eqNull(value));
              } else if (keyMonomorphic) {
                breakCondition =
                    or(
                        eqNull(key),
                        eqNull(value),
                        neq(inlineInvoke(value, "getClass", CLASS_TYPE), valueTypeExpr));
              } else if (valueMonomorphic) {
                breakCondition =
                    or(
                        eqNull(key),
                        eqNull(value),
                        neq(inlineInvoke(key, "getClass", CLASS_TYPE), keyTypeExpr));
              } else {
                breakCondition =
                    or(
                        eqNull(key),
                        eqNull(value),
                        neq(inlineInvoke(key, "getClass", CLASS_TYPE), keyTypeExpr),
                        neq(inlineInvoke(value, "getClass", CLASS_TYPE), valueTypeExpr));
              }
              Expression writeKey =
                  writeMapChunkElement(key, buffer, keyType, keySerializer, keyMonomorphic);
              if (trackingKeyRef) {
                writeKey =
                    new If(
                        or(
                            not(keyWriteRefExpr),
                            not(
                                inlineInvoke(
                                    writeContextRef(),
                                    "writeRefOrNull",
                                    PRIMITIVE_BOOLEAN_TYPE,
                                    key))),
                        writeKey);
              }
              Expression writeValue =
                  writeMapChunkElement(value, buffer, valueType, valueSerializer, valueMonomorphic);
              if (trackingValueRef) {
                writeValue =
                    new If(
                        or(
                            not(valueWriteRefExpr),
                            not(
                                inlineInvoke(
                                    writeContextRef(),
                                    "writeRefOrNull",
                                    PRIMITIVE_BOOLEAN_TYPE,
                                    value))),
                        writeValue);
              }
              return new ListExpression(
                  keyAssign,
                  valueAssign,
                  new If(breakCondition, new Break()),
                  writeKey,
                  writeValue,
                  new Assign(chunkSize, add(chunkSize, ofInt(1))),
                  new If(
                      inlineInvoke(iterator, "hasNext", PRIMITIVE_BOOLEAN_TYPE),
                      new Assign(
                          entry, cast(inlineInvoke(iterator, "next", OBJECT_TYPE), MAP_ENTRY_TYPE)),
                      list(new Assign(entry, new Literal(null, MAP_ENTRY_TYPE)), new Break())),
                  new If(eq(chunkSize, ofInt(MAX_CHUNK_SIZE)), new Break()));
            });
    expressions.add(writeLoop, new Invoke(buffer, "putByte", chunkSizeOffset, chunkSize));
    if (!inline) {
      expressions.add(new Return(entry));
      // method too big, spilt it into a new method.
      // Generate similar signature as `MapLikeSerializer.writeJavaChunk`(
      //   MemoryBuffer buffer,
      //   Entry<Object, Object> entry,
      //   Iterator<Entry<Object, Object>> iterator,
      //   Serializer keySerializer,
      //   Serializer valueSerializer
      //  )
      Set<Expression> params = writeCutPoints(buffer, entry, iterator);
      return invokeGenerated(ctx, params, expressions, "writeChunk", false);
    }
    return expressions;
  }

  protected Expression tryPreserveRefId(Expression buffer) {
    return invokeReadContext("tryPreserveRefId", "refId", PRIMITIVE_INT_TYPE);
  }

  /**
   * Returns an expression that deserialize a nullable <code>inputObject</code> from <code>buffer
   * </code>.
   *
   * @param callback is used to consume the deserialized value to avoid an extra condition branch.
   */
  protected Expression deserializeFor(
      Expression buffer,
      TypeRef<?> typeRef,
      Function<Expression, Expression> callback,
      InvokeHint invokeHint) {
    if (typeResolver(r -> r.needToWriteRef(typeRef))) {
      return readRef(buffer, callback, () -> deserializeForNotNull(buffer, typeRef, invokeHint));
    } else {
      if (typeRef.isPrimitive()) {
        Expression value = deserializeForNotNull(buffer, typeRef, invokeHint);
        // Should put value expr ahead to avoid generated code in wrong scope.
        return new ListExpression(value, callback.apply(value));
      }
      return readNullableField(
          buffer, typeRef, callback, () -> deserializeForNotNull(buffer, typeRef, invokeHint));
    }
  }

  protected Expression deserializeForNullableField(
      Expression buffer,
      Descriptor descriptor,
      Function<Expression, Expression> callback,
      boolean nullable) {
    TypeRef<?> typeRef = descriptor.getTypeRef();
    if (typeResolver(r -> r.needToWriteRef(typeRef))) {
      return readRef(
          buffer, callback, () -> deserializeForNotNullForField(buffer, descriptor, null));
    } else {
      if (typeRef.isPrimitive() && !nullable) {
        // Only skip null check if BOTH: local type is primitive AND sender didn't write null flag
        Expression value = deserializeForNotNullForField(buffer, descriptor, null);
        // Should put value expr ahead to avoid generated code in wrong scope.
        return new ListExpression(value, callback.apply(value));
      }
      return readNullableField(
          buffer,
          descriptor,
          callback,
          () -> deserializeForNotNullForField(buffer, descriptor, null),
          nullable);
    }
  }

  private Expression readRef(
      Expression buffer,
      Function<Expression, Expression> callback,
      Supplier<Expression> deserializeForNotNull) {
    Expression refId = tryPreserveRefId(buffer);
    // indicates that the object is first read.
    Expression needDeserialize =
        ExpressionUtils.egt(refId, new Literal(Fory.NOT_NULL_VALUE_FLAG, PRIMITIVE_BYTE_TYPE));
    Expression deserializedValue = deserializeForNotNull.get();
    Expression setReadRef = invokeReadContext("setReadRef", refId, deserializedValue);
    Expression readValue = inlineInvokeReadContext("getReadRef", OBJECT_TYPE);
    // use false to ignore null
    return new If(
        needDeserialize,
        callback.apply(new ListExpression(refId, deserializedValue, setReadRef, deserializedValue)),
        callback.apply(readValue),
        false);
  }

  private Expression readNullableField(
      Expression buffer,
      TypeRef<?> typeRef,
      Function<Expression, Expression> callback,
      Supplier<Expression> deserializeForNotNull) {
    Expression notNull =
        neq(
            inlineInvoke(buffer, "readByte", PRIMITIVE_BYTE_TYPE),
            new Literal(Fory.NULL_FLAG, PRIMITIVE_BYTE_TYPE));
    Expression value = deserializeForNotNull.get();
    // use false to ignore null.
    return new If(notNull, callback.apply(value), callback.apply(nullValue(typeRef)), false);
  }

  private Expression readNullableField(
      Expression buffer,
      Descriptor descriptor,
      Function<Expression, Expression> callback,
      Supplier<Expression> deserializeForNotNull,
      boolean nullable) {
    if (nullable) {
      Expression notNull =
          neq(
              inlineInvoke(buffer, "readByte", PRIMITIVE_BYTE_TYPE),
              Literal.ofByte(Fory.NULL_FLAG));
      Expression value = deserializeForNotNull.get();
      // When local field is primitive but remote was nullable (boxed), use default value
      // instead of null. This handles compatibility between boxed/primitive field types.
      Expression nullExpr =
          nullValue(
              descriptor.getField() != null
                  ? descriptor.getField().getType()
                  : descriptor.getRawType());
      // use false to ignore null.
      return new If(notNull, callback.apply(value), callback.apply(nullExpr), false);
    } else {
      Expression value = deserializeForNotNull.get();
      return callback.apply(value);
    }
  }

  private Expression deserializeRef(
      Expression buffer, TypeRef<?> typeRef, Expression serializer, InvokeHint invokeHint) {
    Class<?> cls = getRawType(typeRef);
    if (isPrimitive(cls) || isBoxed(cls)) {
      throw new IllegalStateException("Primitive type don't track ref: " + typeRef);
    } else {
      if (cls == String.class) {
        return read(getOrCreateStringSerializer(), buffer, RefMode.TRACKING, STRING_TYPE);
      }
      if (useCollectionSerialization(typeRef)) {
        return readRef(
            buffer,
            Function.identity(),
            () -> deserializeForCollection(buffer, typeRef, serializer, invokeHint));
      } else if (useMapSerialization(typeRef)) {
        return readRef(
            buffer,
            Function.identity(),
            () -> deserializeForMap(buffer, typeRef, serializer, invokeHint));
      } else {
        Expression obj;
        if (serializer != null) {
          obj = read(serializer, buffer, RefMode.TRACKING, OBJECT_TYPE);
        } else if (isMonomorphic(cls)) {
          Expression newSerializer = getOrCreateSerializer(cls);
          Class<?> returnType =
              ReflectionUtils.getReturnType(getRawType(newSerializer.type()), readMethodName);
          obj = read(newSerializer, buffer, RefMode.TRACKING, TypeRef.of(returnType));
        } else {
          obj =
              readRef(
                  buffer, Function.identity(), () -> readForNotNullNonFinal(buffer, typeRef, null));
        }
        return wrapWithGenericTypeIfNeeded(typeRef, cls, obj);
      }
    }
  }

  private Expression wrapWithGenericTypeIfNeeded(
      TypeRef<?> typeRef, Class<?> cls, Expression readExpr) {
    if (!typeRef.hasExplicitTypeArguments() || cls.isArray()) {
      return readExpr;
    }
    Expression genericTypeField = getGenericTypeField(typeRef);
    Expression genericsRef = inlineInvokeReadContext("getGenerics", GENERICS_TYPE);
    Expression depthExpr = inlineInvokeReadContext("getDepth", PRIMITIVE_INT_TYPE);
    Expression push = new Invoke(genericsRef, "pushGenericType", genericTypeField, depthExpr);
    Expression pop = new Invoke(genericsRef, "popGenericType", depthExpr);
    Expression value = uninline(readExpr);
    return new ListExpression(push, value, pop, value);
  }

  protected Expression deserializeForNotNull(
      Expression buffer, TypeRef<?> typeRef, InvokeHint invokeHint) {
    return deserializeForNotNull(buffer, typeRef, null, invokeHint);
  }

  /**
   * Return an expression that deserialize an not null <code>inputObject</code> from <code>buffer
   * </code>.
   *
   * @param invokeHint for generate new method to cut off dependencies.
   */
  protected Expression deserializeForNotNull(
      Expression buffer, TypeRef<?> typeRef, Expression serializer, InvokeHint invokeHint) {
    Class<?> cls = getRawType(typeRef);
    if (isPrimitive(cls) || isBoxed(cls)) {
      return deserializePrimitive(buffer, typeRef);
    } else {
      if (cls == String.class) {
        return StringSerializer.readStringExpr(
            getOrCreateStringSerializer(), buffer, config.compressString());
      }
      Expression obj;
      if (useCollectionSerialization(typeRef)) {
        obj = deserializeForCollection(buffer, typeRef, serializer, invokeHint);
      } else if (useMapSerialization(typeRef)) {
        obj = deserializeForMap(buffer, typeRef, serializer, invokeHint);
      } else {
        if (serializer != null) {
          obj = read(serializer, buffer, OBJECT_TYPE);
        } else if (isMonomorphic(cls)) {
          serializer = getOrCreateSerializer(cls);
          Class<?> returnType =
              ReflectionUtils.getReturnType(getRawType(serializer.type()), readMethodName);
          obj = read(serializer, buffer, TypeRef.of(returnType));
        } else {
          obj = readForNotNullNonFinal(buffer, typeRef, serializer);
        }
        obj = wrapWithGenericTypeIfNeeded(typeRef, cls, obj);
      }
      return obj;
    }
  }

  private Expression deserializeForNotNullNoRef(
      Expression buffer, TypeRef<?> typeRef, Expression serializer, InvokeHint invokeHint) {
    Expression value = deserializeForNotNull(buffer, typeRef, serializer, invokeHint);
    if (needWriteRef(TypeRef.of(typeRef.getRawType()))) {
      Expression preserveStubRefId =
          invokeReadContext("preserveRefId", new Literal(-1, PRIMITIVE_INT_TYPE));
      return new ListExpression(preserveStubRefId, value);
    }
    return value;
  }

  protected Expression deserializeField(
      Expression buffer, Descriptor descriptor, Function<Expression, Expression> callback) {
    if (hasCompatibleCollectionArrayRead(descriptor)) {
      Expression value = deserializeCompatibleListArrayField(descriptor);
      return new ListExpression(value, callback.apply(value));
    }
    if (isTypeVariableField(descriptor)) {
      Expression fieldInfo = typeVariableFieldInfo(descriptor);
      Expression value =
          new StaticInvoke(
              AbstractObjectSerializer.class,
              "readTypeVariableField",
              OBJECT_TYPE,
              readContextRef(),
              typeResolverRef,
              fieldInfo);
      return new ListExpression(value, callback.apply(value));
    }
    TypeRef<?> typeRef = descriptor.getTypeRef();
    boolean nullable = descriptor.isNullable();
    // descriptor.isTrackingRef() already includes the needWriteRef check
    boolean useRefTracking = descriptor.isTrackingRef();
    // Check if the TYPE normally needs ref tracking, ignoring field-level metadata.
    // When global ref tracking is enabled, serializers call reference() at the end.
    // If field has trackingRef=false but the type's serializer calls reference(),
    // we need to push a stub -1 so reference() can pop it and skip setReadRef.
    // Use raw type without metadata to check type-level ref tracking.
    boolean serializerCallsReference = needWriteRef(TypeRef.of(typeRef.getRawType()));

    if (useRefTracking) {
      return readRef(
          buffer, callback, () -> deserializeForNotNullForField(buffer, descriptor, null));
    } else {
      if (!nullable) {
        Expression value = deserializeForNotNullForField(buffer, descriptor, null);

        if (serializerCallsReference) {
          // When field-wrapper ref tracking is disabled but global ref tracking is enabled, the
          // serializer will call reference().
          // We need to preserve a -1 id so that when the deserializer calls reference(),
          // it will pop this -1 and skip the setReadRef call.
          Expression preserveStubRefId =
              invokeReadContext("preserveRefId", new Literal(-1, PRIMITIVE_INT_TYPE));
          return new ListExpression(preserveStubRefId, value, callback.apply(value));
        }
        return new ListExpression(value, callback.apply(value));
      }

      // Get local field type to handle primitive/boxed compatibility
      java.lang.reflect.Field field = descriptor.getField();
      Class<?> localFieldType = field != null ? field.getType() : null;
      Expression readNullableExpr =
          readNullableField(
              buffer,
              descriptor,
              callback,
              () -> deserializeForNotNullForField(buffer, descriptor, null),
              true);

      if (serializerCallsReference) {
        Expression preserveStubRefId =
            invokeReadContext("preserveRefId", new Literal(-1, PRIMITIVE_INT_TYPE));
        return new ListExpression(preserveStubRefId, readNullableExpr);
      }
      return readNullableExpr;
    }
  }

  protected boolean isTypeVariableField(Descriptor descriptor) {
    if (beanClass.getTypeParameters().length == 0) {
      return false;
    }
    java.lang.reflect.Field field = descriptor.getField();
    if (field == null) {
      return false;
    }
    return AbstractObjectSerializer.containsTypeVariable(field.getGenericType());
  }

  protected Expression typeVariableFieldInfo(Descriptor descriptor) {
    String fieldName = descriptor.getName();
    return getOrCreateField(
        false,
        SerializationFieldInfo.class,
        "_f_tv_" + fieldName,
        () ->
            new StaticInvoke(
                AbstractObjectSerializer.class,
                "buildTypeVariableFieldInfo",
                FIELD_INFO_TYPE,
                typeResolverRef,
                beanClassExpr(),
                ofString(fieldName)));
  }

  protected Expression deserializeCompatibleListArrayField(Descriptor descriptor) {
    TypeExtMeta extMeta = descriptor.getTypeRef().getTypeExtMeta();
    boolean nullable = extMeta == null ? descriptor.isNullable() : extMeta.nullable();
    // Descriptor owns field-wrapper reference tracking through @Ref or generated metadata.
    boolean trackingRef = descriptor.isTrackingRef();
    Class<?> targetType =
        descriptor.getField() == null ? descriptor.getRawType() : descriptor.getField().getType();
    return new StaticInvoke(
        CompatibleSerializer.class,
        "readCompatibleCollectionArrayField",
        OBJECT_TYPE,
        readContextRef(),
        Literal.ofBoolean(trackingRef),
        Literal.ofBoolean(nullable),
        Literal.ofInt(
            CompatibleSerializer.compatibleCollectionArrayReadMode(typeResolver, descriptor)),
        Literal.ofInt(
            CompatibleSerializer.compatibleCollectionArrayTypeId(typeResolver, descriptor)),
        Literal.ofInt(
            CompatibleSerializer.compatibleCollectionElementTypeId(typeResolver, descriptor)),
        Literal.ofClass(targetType));
  }

  protected boolean hasCompatibleCollectionArrayRead(Descriptor descriptor) {
    return CompatibleSerializer.hasCompatibleCollectionArrayRead(typeResolver, descriptor);
  }

  protected TypeRef<?> compatibleLocalTypeRef(Descriptor descriptor) {
    // Compatible collection/array metadata may keep the peer wire shape in TypeRef. Generated
    // setters must cast to the local carrier that readCompatibleCollectionArrayField materializes.
    return descriptor.getField() == null
        ? TypeRef.of(descriptor.getRawType())
        : TypeRef.of(descriptor.getField().getGenericType());
  }

  protected TypeRef<?> readValueTypeRef(Descriptor descriptor) {
    return hasCompatibleCollectionArrayRead(descriptor)
        ? compatibleLocalTypeRef(descriptor)
        : descriptor.getTypeRef();
  }

  private Expression deserializeForNotNullForField(
      Expression buffer, Descriptor descriptor, Expression serializer) {
    TypeRef<?> typeRef = descriptor.getTypeRef();
    Class<?> cls = getRawType(typeRef);
    if (isPrimitiveLikeDescriptor(descriptor, cls)) {
      return deserializePrimitiveField(buffer, descriptor);
    } else {
      if (cls == String.class) {
        return StringSerializer.readStringExpr(
            getOrCreateStringSerializer(), buffer, config.compressString());
      }
      if (isEnumType(cls)) {
        Expression enumSerializer = serializer == null ? getSerializerForField(cls) : serializer;
        if (!hasEnumValueMethods(enumSerializer)) {
          return cast(
              new Invoke(enumSerializer, readMethodName, OBJECT_TYPE, readContextRef()),
              TypeRef.of(Enum.class));
        }
        return new Invoke(
            enumSerializer, "readValue", TypeRef.of(Enum.class), readContextRef(), buffer);
      }
      Expression obj;
      if (usesPrimitiveListArrayProtocol(descriptor)) {
        serializer = getPrimitiveListArraySerializer(cls);
        obj = cast(inline(read(serializer, buffer, OBJECT_TYPE)), typeRef);
      } else if (useCollectionSerialization(descriptor)) {
        TypeRef<?> elementType = null;
        if (usesPrimitiveListCollectionProtocol(descriptor)) {
          serializer = getPrimitiveListCollectionSerializer(cls);
          elementType = TypeAnnotationUtils.getPrimitiveListElementTypeRef(descriptor);
        }
        InvokeHint invokeHint = new InvokeHint(true, buffer);
        invokeHint.add(serializer);
        obj = deserializeForCollection(buffer, typeRef, serializer, invokeHint, elementType);
      } else if (useMapSerialization(typeRef)) {
        InvokeHint invokeHint = new InvokeHint(true, buffer);
        invokeHint.add(serializer);
        obj = deserializeForMap(buffer, typeRef, serializer, invokeHint);
      } else {
        if (serializer != null) {
          obj = read(serializer, buffer, OBJECT_TYPE);
        } else if (isMonomorphic(descriptor)) {
          // Use descriptor to get the appropriate serializer
          serializer = getSerializerForField(cls);
          Class<?> returnType =
              ReflectionUtils.getReturnType(getRawType(serializer.type()), readMethodName);
          obj = read(serializer, buffer, TypeRef.of(returnType));
        } else {
          obj = readForNotNullNonFinal(buffer, typeRef, serializer);
        }
        obj = wrapWithGenericTypeIfNeeded(typeRef, cls, obj);
      }
      return obj;
    }
  }

  private Expression deserializePrimitiveField(Expression buffer, Descriptor descriptor) {
    int dispatchId = getNumericDescriptorDispatchId(descriptor);
    boolean isPrimitive = descriptor.getRawType().isPrimitive();
    switch (dispatchId) {
      case DispatchId.BOOL:
        return new Invoke(
            buffer, "readBoolean", isPrimitive ? PRIMITIVE_BOOLEAN_TYPE : BOOLEAN_TYPE);
      case DispatchId.INT8:
        return new Invoke(buffer, "readByte", isPrimitive ? PRIMITIVE_BYTE_TYPE : BYTE_TYPE);
      case DispatchId.UINT8:
        return unsignedByteValue(
            descriptor, new Invoke(buffer, "readByte", PRIMITIVE_BYTE_TYPE), isPrimitive);
      case DispatchId.CHAR:
        return isPrimitive ? readChar(buffer) : new Invoke(buffer, "readChar", CHAR_TYPE);
      case DispatchId.INT16:
        return isPrimitive ? readInt16(buffer) : new Invoke(buffer, readInt16Func(), SHORT_TYPE);
      case DispatchId.UINT16:
        return unsignedShortValue(descriptor, readInt16(buffer), isPrimitive);
      case DispatchId.INT32:
        return isPrimitive ? readInt32(buffer) : new Invoke(buffer, readIntFunc(), INT_TYPE);
      case DispatchId.UINT32:
        return unsignedIntValue(descriptor, readInt32(buffer), isPrimitive);
      case DispatchId.VARINT32:
        return isPrimitive
            ? readVarInt32(buffer)
            : new Invoke(buffer, readVarInt32Func(), INT_TYPE);
      case DispatchId.VAR_UINT32:
        return unsignedIntValue(
            descriptor, new Invoke(buffer, "readVarUInt32", PRIMITIVE_INT_TYPE), isPrimitive);
      case DispatchId.INT64:
      case DispatchId.UINT64:
        return isPrimitive ? readInt64(buffer) : new Invoke(buffer, readLongFunc(), LONG_TYPE);
      case DispatchId.VARINT64:
        return new Invoke(buffer, "readVarInt64", isPrimitive ? PRIMITIVE_LONG_TYPE : LONG_TYPE);
      case DispatchId.TAGGED_INT64:
        return new Invoke(buffer, "readTaggedInt64", isPrimitive ? PRIMITIVE_LONG_TYPE : LONG_TYPE);
      case DispatchId.VAR_UINT64:
        return new Invoke(buffer, "readVarUInt64", isPrimitive ? PRIMITIVE_LONG_TYPE : LONG_TYPE);
      case DispatchId.TAGGED_UINT64:
        return new Invoke(
            buffer, "readTaggedUInt64", isPrimitive ? PRIMITIVE_LONG_TYPE : LONG_TYPE);
      case DispatchId.FLOAT32:
        return isPrimitive
            ? readFloat32(buffer)
            : new Invoke(buffer, readFloat32Func(), FLOAT_TYPE);
      case DispatchId.FLOAT64:
        return isPrimitive
            ? readFloat64(buffer)
            : new Invoke(buffer, readFloat64Func(), DOUBLE_TYPE);
      case DispatchId.FLOAT16:
        return new StaticInvoke(
            Float16.class, "fromBits", TypeRef.of(Float16.class), readInt16(buffer));
      case DispatchId.BFLOAT16:
        return new StaticInvoke(
            BFloat16.class, "fromBits", TypeRef.of(BFloat16.class), readInt16(buffer));
      default:
        throw new IllegalStateException("Unsupported dispatchId: " + dispatchId);
    }
  }

  private Expression unsignedByteValue(Descriptor descriptor, Expression value, boolean primitive) {
    return unsignedByteValue(descriptor.getTypeRef(), value, primitive);
  }

  private Expression unsignedByteValue(TypeRef<?> typeRef, Expression value, boolean primitive) {
    return unsignedPrimitiveCarrier(
        typeRef,
        new StaticInvoke(
            Byte.class, "toUnsignedInt", primitive ? PRIMITIVE_INT_TYPE : INT_TYPE, value),
        primitive);
  }

  private Expression unsignedShortValue(
      Descriptor descriptor, Expression value, boolean primitive) {
    return unsignedShortValue(descriptor.getTypeRef(), value, primitive);
  }

  private Expression unsignedShortValue(TypeRef<?> typeRef, Expression value, boolean primitive) {
    return unsignedPrimitiveCarrier(
        typeRef,
        new StaticInvoke(
            Short.class, "toUnsignedInt", primitive ? PRIMITIVE_INT_TYPE : INT_TYPE, value),
        primitive);
  }

  private Expression unsignedIntValue(Descriptor descriptor, Expression value, boolean primitive) {
    return unsignedIntValue(descriptor.getTypeRef(), value, primitive);
  }

  private Expression unsignedIntValue(TypeRef<?> typeRef, Expression value, boolean primitive) {
    return unsignedPrimitiveCarrier(
        typeRef,
        new StaticInvoke(
            Integer.class, "toUnsignedLong", primitive ? PRIMITIVE_LONG_TYPE : LONG_TYPE, value),
        primitive);
  }

  private Expression unsignedPrimitiveCarrier(
      Descriptor descriptor, Expression value, boolean primitive) {
    return unsignedPrimitiveCarrier(descriptor.getTypeRef(), value, primitive);
  }

  private Expression unsignedPrimitiveCarrier(
      TypeRef<?> typeRef, Expression value, boolean primitive) {
    return primitive ? cast(value, typeRef) : value;
  }

  private Expression deserializePrimitive(Expression buffer, TypeRef<?> typeRef) {
    TypeExtMeta extMeta = typeRef.getTypeExtMeta();
    if (extMeta != null) {
      boolean primitive = typeRef.isPrimitive();
      switch (extMeta.typeId()) {
        case Types.INT8:
          return new Invoke(buffer, "readByte", primitive ? PRIMITIVE_BYTE_TYPE : BYTE_TYPE);
        case Types.UINT8:
          return unsignedByteValue(
              typeRef, new Invoke(buffer, "readByte", PRIMITIVE_BYTE_TYPE), primitive);
        case Types.INT16:
          return primitive ? readInt16(buffer) : new Invoke(buffer, readInt16Func(), SHORT_TYPE);
        case Types.UINT16:
          return unsignedShortValue(typeRef, readInt16(buffer), primitive);
        case Types.INT32:
          return primitive ? readInt32(buffer) : new Invoke(buffer, readIntFunc(), INT_TYPE);
        case Types.UINT32:
          return unsignedIntValue(typeRef, readInt32(buffer), primitive);
        case Types.VARINT32:
          return primitive
              ? readVarInt32(buffer)
              : new Invoke(buffer, readVarInt32Func(), INT_TYPE);
        case Types.VAR_UINT32:
          return unsignedIntValue(
              typeRef, new Invoke(buffer, "readVarUInt32", PRIMITIVE_INT_TYPE), primitive);
        case Types.INT64:
        case Types.UINT64:
          return primitive ? readInt64(buffer) : new Invoke(buffer, readLongFunc(), LONG_TYPE);
        case Types.VARINT64:
          return new Invoke(buffer, "readVarInt64", primitive ? PRIMITIVE_LONG_TYPE : LONG_TYPE);
        case Types.TAGGED_INT64:
          return new Invoke(buffer, "readTaggedInt64", primitive ? PRIMITIVE_LONG_TYPE : LONG_TYPE);
        case Types.VAR_UINT64:
          return new Invoke(buffer, "readVarUInt64", primitive ? PRIMITIVE_LONG_TYPE : LONG_TYPE);
        case Types.TAGGED_UINT64:
          return new Invoke(
              buffer, "readTaggedUInt64", primitive ? PRIMITIVE_LONG_TYPE : LONG_TYPE);
        default:
          break;
      }
    }
    return deserializePrimitive(buffer, getRawType(typeRef));
  }

  private Expression deserializePrimitive(Expression buffer, Class<?> cls) {
    // for primitive, inline call here to avoid java boxing
    if (cls == byte.class || cls == Byte.class) {
      return new Invoke(buffer, "readByte", PRIMITIVE_BYTE_TYPE);
    } else if (cls == boolean.class || cls == Boolean.class) {
      return new Invoke(buffer, "readBoolean", PRIMITIVE_BOOLEAN_TYPE);
    } else if (cls == char.class || cls == Character.class) {
      return readChar(buffer);
    } else if (cls == short.class || cls == Short.class) {
      return readInt16(buffer);
    } else if (cls == int.class || cls == Integer.class) {
      return config.compressInt() ? readVarInt32(buffer) : readInt32(buffer);
    } else if (cls == long.class || cls == Long.class) {
      return LongSerializer.readInt64(buffer, config.longEncoding());
    } else if (cls == float.class || cls == Float.class) {
      return readFloat32(buffer);
    } else if (cls == double.class || cls == Double.class) {
      return readFloat64(buffer);
    } else {
      throw new IllegalStateException("impossible");
    }
  }

  protected Expression read(Expression serializer, Expression buffer, TypeRef<?> returnType) {
    return read(serializer, buffer, RefMode.NONE, returnType);
  }

  protected Expression read(
      Expression serializer, Expression buffer, RefMode refMode, TypeRef<?> returnType) {
    Class<?> type = returnType.getRawType();
    Expression read;
    if (refMode == RefMode.NONE) {
      read = new Invoke(serializer, readMethodName, returnType, readContextRef());
    } else {
      // janino take inherited generic method return type as return type of erased `T`.
      read = new Invoke(serializer, readMethodName, OBJECT_TYPE, readContextRef(), ofEnum(refMode));
      read = cast(inline(read), returnType);
    }
    if (ReflectionUtils.isMonomorphic(type)
        && type.getTypeParameters().length == 0
        && !TypeUtils.hasExpandableLeafs(type)) {
      return read;
    }
    read = uninline(read);
    return new ListExpression(
        invokeReadContext("increaseDepth"), read, invokeReadContext("decreaseDepth"), read);
  }

  protected Expression readForNotNullNonFinal(
      Expression buffer, TypeRef<?> typeRef, Expression serializer) {
    if (serializer == null) {
      Expression classInfo = readTypeInfo(typeRef.getRawType(), buffer);
      serializer = inlineInvoke(classInfo, "getSerializer", SERIALIZER_TYPE);
    }
    return read(serializer, buffer, OBJECT_TYPE);
  }

  /**
   * Return an expression to deserialize a collection from <code>buffer</code>. Must keep consistent
   * with {@link BaseObjectCodecBuilder#serializeForCollection}
   */
  protected Expression deserializeForCollection(
      Expression buffer, TypeRef<?> typeRef, Expression serializer, InvokeHint invokeHint) {
    return deserializeForCollection(buffer, typeRef, serializer, invokeHint, null);
  }

  protected Expression deserializeForCollection(
      Expression buffer,
      TypeRef<?> typeRef,
      Expression serializer,
      InvokeHint invokeHint,
      TypeRef<?> elementTypeOverride) {
    TypeRef<?> elementType =
        elementTypeOverride == null ? getElementType(typeRef) : elementTypeOverride;
    if (serializer == null) {
      Class<?> cls = getRawType(typeRef);
      if (isMonomorphic(cls)) {
        serializer = getOrCreateSerializer(cls);
      } else {
        Expression classInfo = readTypeInfo(cls, buffer);
        serializer =
            invoke(classInfo, "getSerializer", "collectionSerializer", COLLECTION_SERIALIZER_TYPE);
      }
    } else {
      checkArgument(
          CollectionLikeSerializer.class.isAssignableFrom(serializer.type().getRawType()),
          "Expected CollectionLikeSerializer but got %s",
          serializer.type());
    }
    Invoke supportHook = inlineInvoke(serializer, "supportCodegenHook", PRIMITIVE_BOOLEAN_TYPE);
    boolean elementReadAlwaysAdvances =
        isMonomorphic(elementType.getRawType())
            && registeredReadDataAlwaysAdvances(elementType.getRawType());
    Expression collection =
        new Invoke(
            serializer,
            "newCollection",
            COLLECTION_TYPE,
            readContextRef,
            Literal.ofBoolean(elementReadAlwaysAdvances));
    Expression size = new Invoke(serializer, "getAndClearNumElements", "size", PRIMITIVE_INT_TYPE);
    // Do not add an ArrayList-specific branch here: it pushes generated code over 325 bytes, and
    // List#add is more likely to inline when the call site has only one receiver subclass.
    Expression hookRead = readCollectionCodegen(buffer, collection, size, elementType);
    hookRead = new Invoke(serializer, "onCollectionRead", OBJECT_TYPE, hookRead);
    Expression fallbackAction = read(serializer, buffer, OBJECT_TYPE);
    if (typeRef.hasExplicitTypeArguments()) {
      fallbackAction = wrapWithGenericTypeIfNeeded(typeRef, typeRef.getRawType(), fallbackAction);
    }
    Expression fallbackRead =
        invokeGenerated(
            ctx,
            readCutPoints(buffer, serializer),
            new ListExpression(fallbackAction, new Return(fallbackAction)),
            "readCollectionFallback",
            false);
    Expression action =
        new If(supportHook, new ListExpression(collection, hookRead), fallbackRead, false);
    if (invokeHint != null && invokeHint.genNewMethod) {
      invokeHint.add(buffer);
      invokeHint.add(readContextRef());
      return invokeGenerated(
          ctx,
          invokeHint.cutPoints,
          new ListExpression(action, new Return(action)),
          "readCollection",
          false);
    }
    return action;
  }

  protected Expression readCollectionCodegen(
      Expression buffer, Expression collection, Expression size, TypeRef<?> elementType) {
    ListExpression builder = new ListExpression();
    // The flags byte is the next encoded byte. Use the checked read path so truncated
    // buffer-backed or stream-backed input fails before advancing the reader index.
    Expression flags =
        cast(new Invoke(buffer, "readByte", PRIMITIVE_BYTE_TYPE), PRIMITIVE_INT_TYPE);
    builder.add(flags);
    Class<?> elemClass = TypeUtils.getRawType(elementType);
    walkPath.add(elementType.toString());
    boolean finalType = isMonomorphic(elemClass);
    boolean trackingRef =
        typeResolver.trackingRef() && !(isPrimitive(elemClass) || isBoxed(elemClass));
    Literal trackingRefFlag = ofInt(CollectionFlags.TRACKING_REF);
    Expression trackRef = eq(new BitAnd(flags, trackingRefFlag), trackingRefFlag, "trackRef");
    if (finalType) {
      Literal hasNullFlag = ofInt(CollectionFlags.HAS_NULL);
      Expression hasNull = eq(new BitAnd(flags, hasNullFlag), hasNullFlag, "hasNull");
      if (trackingRef) {
        builder.add(
            trackRef,
            new If(
                trackRef,
                readContainerElements(elementType, true, null, null, buffer, collection, size),
                readSameTypeContainerElements(elementType, null, hasNull, buffer, collection, size),
                false));
      } else {
        builder.add(
            hasNull,
            readSameTypeContainerElements(elementType, null, hasNull, buffer, collection, size));
      }
    } else {
      Literal isSameTypeFlag = ofInt(CollectionFlags.IS_SAME_TYPE);
      Expression sameElementClass =
          eq(new BitAnd(flags, isSameTypeFlag), isSameTypeFlag, "sameElementClass");
      //  if ((flags & Flags.NOT_DECL_ELEMENT_TYPE) == Flags.NOT_DECL_ELEMENT_TYPE)
      Literal isDeclTypeFlag = ofInt(CollectionFlags.IS_DECL_ELEMENT_TYPE);
      Expression isDeclType = eq(new BitAnd(flags, isDeclTypeFlag), isDeclTypeFlag);
      Invoke remoteSerializer =
          inlineInvoke(readTypeInfo(elemClass, buffer), "getSerializer", SERIALIZER_TYPE);
      TypeRef<?> serializerType = getSerializerType(elementType);
      boolean maybeDecl = typeResolver(r -> r.isSerializable(elemClass));
      Expression remoteElemSerializer = uninline(cast(remoteSerializer.inline(), serializerType));
      Expression declaredElemSerializer =
          maybeDecl ? cast(getOrCreateSerializer(elemClass), serializerType) : null;
      boolean declaredElementReadAlwaysAdvances =
          maybeDecl && registeredReadDataAlwaysAdvances(elemClass);
      builder.add(sameElementClass);
      Literal hasNullFlag = ofInt(CollectionFlags.HAS_NULL);
      Expression hasNull = eq(new BitAnd(flags, hasNullFlag), hasNullFlag, "hasNull");
      builder.add(hasNull);
      ListExpression remoteSameTypeRead =
          new ListExpression(
              remoteElemSerializer,
              readResolvedContainerElements(
                  elementType,
                  remoteElemSerializer,
                  hasNull,
                  buffer,
                  collection,
                  size,
                  trackingRef,
                  trackRef,
                  false));
      Expression sameTypeRead = remoteSameTypeRead;
      if (maybeDecl) {
        // Keep remote serializer resolution and its guarded fallback outside the generated local
        // declared-type method. Inlining both branches can push that common method past HotSpot's
        // 325-byte inline limit even though the declared branch has compile-time progress proof.
        Expression remoteRead =
            invokeGenerated(
                ctx,
                readCutPoints(buffer, collection, size, hasNull, trackRef),
                remoteSameTypeRead,
                "remoteSameTypeElemsRead",
                false);
        sameTypeRead =
            new If(
                isDeclType,
                readResolvedContainerElements(
                    elementType,
                    declaredElemSerializer,
                    hasNull,
                    buffer,
                    collection,
                    size,
                    trackingRef,
                    trackRef,
                    declaredElementReadAlwaysAdvances),
                remoteRead,
                false);
      }
      Expression action;
      if (trackingRef) {
        Set<Expression> cutPoint = readCutPoints(buffer, collection, size);
        Expression differentElemTypeRead =
            invokeGenerated(
                ctx,
                cutPoint,
                readContainerElements(elementType, true, null, null, buffer, collection, size),
                "differentTypeElemsRead",
                false);
        Set<Expression> noRefCutPoint = readCutPoints(buffer, collection, size, hasNull);
        Expression noRefDifferentTypeElemsRead =
            invokeGenerated(
                ctx,
                noRefCutPoint,
                readContainerElements(elementType, false, null, hasNull, buffer, collection, size),
                "differentTypeElemsNoRefRead",
                false);
        Expression diffTypeRead =
            new If(trackRef, differentElemTypeRead, noRefDifferentTypeElemsRead, false);
        builder.add(trackRef);
        action = new If(sameElementClass, sameTypeRead, diffTypeRead);
      } else {
        Set<Expression> cutPoint = readCutPoints(buffer, collection, size, hasNull);
        Expression differentTypeElemsRead =
            invokeGenerated(
                ctx,
                cutPoint,
                readContainerElements(elementType, false, null, hasNull, buffer, collection, size),
                "differentTypeElemsRead",
                false);
        action = new If(sameElementClass, sameTypeRead, differentTypeElemsRead);
      }
      builder.add(action);
    }
    walkPath.removeLast();
    // place newCollection as last as expr value
    return new ListExpression(size, collection, new If(gt(size, ofInt(0)), builder), collection);
  }

  private Expression readResolvedContainerElements(
      TypeRef<?> elementType,
      Expression serializer,
      Expression hasNull,
      Expression buffer,
      Expression collection,
      Expression size,
      boolean trackingRef,
      Expression trackRef,
      boolean elementReadAlwaysAdvances) {
    Expression noRefRead =
        readSameTypeContainerElements(
            elementType, serializer, hasNull, buffer, collection, size, elementReadAlwaysAdvances);
    if (!trackingRef) {
      return noRefRead;
    }
    return new If(
        trackRef,
        readContainerElements(elementType, true, serializer, null, buffer, collection, size),
        noRefRead,
        false);
  }

  private Expression readContainerElements(
      TypeRef<?> elementType,
      boolean trackingRef,
      Expression serializer,
      Expression hasNull,
      Expression buffer,
      Expression collection,
      Expression size) {
    ExprHolder exprHolder =
        ExprHolder.of(
            "collection",
            collection,
            "buffer",
            buffer,
            "hasNull",
            hasNull,
            "serializer",
            serializer);
    Expression start = new Literal(0, PRIMITIVE_INT_TYPE);
    Expression step = new Literal(1, PRIMITIVE_INT_TYPE);
    return new ForLoop(
        start,
        size,
        step,
        i ->
            readContainerElement(
                exprHolder.get("buffer"),
                elementType,
                trackingRef,
                exprHolder.get("hasNull"),
                exprHolder.get("serializer"),
                v -> new Invoke(exprHolder.get("collection"), "add", inline(v))));
  }

  private Expression readSameTypeContainerElements(
      TypeRef<?> elementType,
      Expression serializer,
      Expression hasNull,
      Expression buffer,
      Expression collection,
      Expression size) {
    return readSameTypeContainerElements(
        elementType,
        serializer,
        hasNull,
        buffer,
        collection,
        size,
        serializer == null && registeredReadDataAlwaysAdvances(elementType.getRawType()));
  }

  private Expression readSameTypeContainerElements(
      TypeRef<?> elementType,
      Expression serializer,
      Expression hasNull,
      Expression buffer,
      Expression collection,
      Expression size,
      boolean elementReadAlwaysAdvances) {
    if (elementReadAlwaysAdvances) {
      return readContainerElements(
          elementType, false, serializer, hasNull, buffer, collection, size);
    }
    Expression guarded =
        readGuardedContainerElements(elementType, serializer, buffer, collection, size);
    if (serializer != null) {
      guarded =
          invokeGenerated(
              ctx,
              readCutPoints(buffer, collection, size, serializer),
              guarded,
              "guardedElemsRead",
              false);
      guarded =
          new If(
              inlineInvoke(serializer, "readDataAlwaysAdvances", PRIMITIVE_BOOLEAN_TYPE),
              readContainerElements(
                  elementType, false, serializer, Literal.False, buffer, collection, size),
              guarded,
              false);
    }
    return hasNull == null
        ? guarded
        : new If(
            hasNull,
            readContainerElements(
                elementType, false, serializer, Literal.True, buffer, collection, size),
            guarded,
            false);
  }

  protected final boolean registeredReadDataAlwaysAdvances(Class<?> type) {
    TypeInfo typeInfo = typeResolver(r -> r.getTypeInfo(type, false));
    Serializer<?> serializer = typeInfo == null ? null : typeInfo.getSerializer();
    if (serializer == null) {
      return false;
    }
    boolean inspectDeclaredStruct =
        serializer instanceof DeferredLazyObjectSerializer
            || serializer instanceof LazyInitBeanSerializer
            || serializer instanceof ObjectSerializer;
    if (!inspectDeclaredStruct) {
      return serializer.readDataAlwaysAdvances();
    }
    // Deferred/lazy serializers describe construction timing, not the generated body shape.
    // Inspect the declared schema here so codegen does not retain guarded loops for ordinary
    // Structs whose primitive, string, or container fields already prove input progress.
    TypeDef typeDef = typeInfo.getTypeDef();
    if (typeDef == null) {
      typeDef = typeResolver(r -> r.getTypeDef(type, true));
    }
    return typeDef.readDataAlwaysAdvances();
  }

  private Expression readGuardedContainerElements(
      TypeRef<?> elementType,
      Expression serializer,
      Expression buffer,
      Expression collection,
      Expression size) {
    Variable checkpointItem = new Variable("checkpointItem", ofInt(0));
    Variable checkpointByte =
        new Variable(
            "checkpointByte", new Invoke(buffer, "readerIndex", "readerIndex", PRIMITIVE_INT_TYPE));
    ExprHolder holder =
        ExprHolder.of(
            "buffer",
            buffer,
            "collection",
            collection,
            "serializer",
            serializer,
            "checkpointItem",
            checkpointItem,
            "checkpointByte",
            checkpointByte);
    ForLoop loop =
        new ForLoop(
            ofInt(0),
            size,
            ofInt(1),
            i -> {
              Expression completed = inline(add(i, ofInt(1)));
              return list(
                  readContainerElement(
                      holder.get("buffer"),
                      elementType,
                      false,
                      Literal.False,
                      holder.get("serializer"),
                      v -> new Invoke(holder.get("collection"), "add", inline(v))),
                  new If(
                      eq(bitand(completed, ofInt(1023)), ofInt(0)),
                      settleUnbackedContainerItems(holder, completed)));
            });
    return list(
        checkpointItem,
        checkpointByte,
        loop,
        new If(neq(checkpointItem, size), settleUnbackedContainerItems(holder, size)));
  }

  private Expression settleUnbackedContainerItems(ExprHolder holder, Expression completed) {
    Variable currentByte =
        new Variable(
            "currentByte",
            new Invoke(holder.get("buffer"), "readerIndex", "readerIndex", PRIMITIVE_INT_TYPE));
    Variable processed =
        new Variable("processed", subtract(completed, holder.get("checkpointItem")));
    Variable consumed =
        new Variable("consumed", subtract(currentByte, holder.get("checkpointByte")));
    return list(
        currentByte,
        processed,
        consumed,
        new If(
            gt(processed, consumed),
            invokeReadContext("reserveUnbackedContainerItems", subtract(processed, consumed))),
        new Assign(holder.get("checkpointItem"), completed),
        new Assign(holder.get("checkpointByte"), currentByte));
  }

  private Expression readContainerElement(
      Expression buffer,
      TypeRef<?> elementType,
      boolean trackingRef,
      Expression hasNull,
      Expression elemSerializer,
      Function<Expression, Expression> callback) {
    boolean genNewMethod =
        useCollectionSerialization(elementType) || useMapSerialization(elementType);
    InvokeHint invokeHint = new InvokeHint(genNewMethod, buffer);
    Class<?> rawType = getRawType(elementType);
    boolean finalType = isMonomorphic(rawType);
    Expression read;
    if (finalType) {
      if (trackingRef) {
        read = callback.apply(deserializeRef(buffer, elementType, null, invokeHint));
      } else {
        invokeHint.add(hasNull);
        read =
            new If(
                hasNull,
                deserializeFor(buffer, elementType, callback, invokeHint.copy()),
                callback.apply(
                    deserializeForNotNullNoRef(buffer, elementType, null, invokeHint.copy())));
      }
    } else {
      invokeHint.add(elemSerializer);
      if (trackingRef) {
        // eager callback, no need to use ExprHolder.
        read = callback.apply(deserializeRef(buffer, elementType, elemSerializer, invokeHint));
      } else {
        invokeHint.add(hasNull);
        read =
            new If(
                hasNull,
                readNullableField(
                    buffer,
                    elementType,
                    callback,
                    () ->
                        deserializeForNotNullNoRef(
                            buffer, elementType, elemSerializer, invokeHint.copy())),
                callback.apply(
                    deserializeForNotNullNoRef(
                        buffer, elementType, elemSerializer, invokeHint.copy())));
      }
    }
    return read;
  }

  /**
   * Return an expression to deserialize a map from <code>buffer</code>. Must keep consistent with
   * {@link BaseObjectCodecBuilder#serializeForMap}
   */
  protected Expression deserializeForMap(
      Expression buffer, TypeRef<?> typeRef, Expression serializer, InvokeHint invokeHint) {
    Tuple2<TypeRef<?>, TypeRef<?>> keyValueType = getMapKeyValueType(typeRef);
    TypeRef<?> keyType = keyValueType.f0;
    TypeRef<?> valueType = keyValueType.f1;
    if (serializer == null) {
      Class<?> cls = getRawType(typeRef);
      if (isMonomorphic(cls)) {
        serializer = getOrCreateSerializer(cls);
      } else {
        Expression classInfo = readTypeInfo(cls, buffer);
        serializer = invoke(classInfo, "getSerializer", "mapSerializer", MAP_SERIALIZER_TYPE);
      }
    } else {
      checkArgument(
          MapLikeSerializer.class.isAssignableFrom(serializer.type().getRawType()),
          "Expected MapLikeSerializer but got %s",
          serializer.type());
    }
    Expression mapSerializer = serializer;
    Invoke supportHook = inlineInvoke(serializer, "supportCodegenHook", PRIMITIVE_BOOLEAN_TYPE);
    ListExpression expressions = new ListExpression();
    Class<?> keyCls = keyType.getRawType();
    Class<?> valueCls = valueType.getRawType();
    boolean keyMonomorphic = isMonomorphic(keyCls);
    boolean valueMonomorphic = isMonomorphic(valueCls);
    boolean entryReadAlwaysAdvances =
        (keyMonomorphic && registeredReadDataAlwaysAdvances(keyCls))
            || (valueMonomorphic && registeredReadDataAlwaysAdvances(valueCls));
    Expression newMap =
        new Invoke(
            serializer,
            "newMap",
            MAP_TYPE,
            readContextRef,
            Literal.ofBoolean(entryReadAlwaysAdvances));
    Expression size = new Invoke(serializer, "getAndClearNumElements", "size", PRIMITIVE_INT_TYPE);
    Expression chunkHeader =
        new If(
            eq(size, ofInt(0)),
            ofInt(0),
            inlineInvoke(buffer, "readUnsignedByte", PRIMITIVE_INT_TYPE));
    expressions.add(newMap, size, chunkHeader);
    boolean refKey = needWriteRef(keyType);
    boolean refValue = needWriteRef(valueType);
    boolean inline = keyMonomorphic && valueMonomorphic && (!refKey || !refValue);
    Tuple2<Expression, Expression> mapKVSerializer = getMapKVSerializer(keyCls, valueCls);
    Expression keySerializer = mapKVSerializer.f0;
    Expression valueSerializer = mapKVSerializer.f1;
    boolean keyHasGenerics = keyType.hasExplicitTypeArguments();
    boolean valueHasGenerics = valueType.hasExplicitTypeArguments();
    boolean needsNullChunkGenerics =
        keyHasGenerics
            || valueHasGenerics
            || (!keyMonomorphic && keyCls != Object.class)
            || (!valueMonomorphic && valueCls != Object.class);
    Expression nullChunkKeySerializer = keyHasGenerics ? nullValue(SERIALIZER_TYPE) : keySerializer;
    Expression nullChunkValueSerializer =
        valueHasGenerics ? nullValue(SERIALIZER_TYPE) : valueSerializer;
    Expression mapGenericTypeField = needsNullChunkGenerics ? getGenericTypeField(typeRef) : null;
    While chunksLoop =
        new While(
            gt(size, ofInt(0)),
            () -> {
              ListExpression exprs = new ListExpression();
              String method = "readJavaNullChunk";
              if (!needsNullChunkGenerics && keyMonomorphic && valueMonomorphic) {
                if (!refKey && !refValue) {
                  method = "readNullChunkKVFinalNoRef";
                }
              }
              if (needsNullChunkGenerics) {
                Expression hasNullKv = neq(bitand(chunkHeader, ofInt(MapFlags.KV_NULL)), ofInt(0));
                Expression genericsRef = inlineInvokeReadContext("getGenerics", GENERICS_TYPE);
                Expression depthExpr = inlineInvokeReadContext("getDepth", PRIMITIVE_INT_TYPE);
                Expression sizeAndHeader =
                    new Invoke(
                        mapSerializer,
                        method,
                        "sizeAndHeader",
                        PRIMITIVE_LONG_TYPE,
                        false,
                        readContextRef,
                        newMap,
                        chunkHeader,
                        size,
                        nullChunkKeySerializer,
                        nullChunkValueSerializer);
                ListExpression nullChunkBody =
                    new ListExpression(
                        new Invoke(genericsRef, "pushGenericType", mapGenericTypeField, depthExpr),
                        new Invoke(readContextRef, "increaseDepth"),
                        sizeAndHeader,
                        new Invoke(readContextRef, "decreaseDepth"),
                        new Invoke(genericsRef, "popGenericType", depthExpr),
                        new Assign(
                            chunkHeader,
                            cast(bitand(sizeAndHeader, ofInt(0xff)), PRIMITIVE_INT_TYPE)),
                        new Assign(size, cast(shift(">>>", sizeAndHeader, 8), PRIMITIVE_INT_TYPE)));
                exprs.add(new If(hasNullKv, nullChunkBody));
              } else {
                Expression sizeAndHeader =
                    new Invoke(
                        mapSerializer,
                        method,
                        "sizeAndHeader",
                        PRIMITIVE_LONG_TYPE,
                        false,
                        readContextRef,
                        newMap,
                        chunkHeader,
                        size,
                        keySerializer,
                        valueSerializer);
                exprs.add(
                    new Assign(
                        chunkHeader, cast(bitand(sizeAndHeader, ofInt(0xff)), PRIMITIVE_INT_TYPE)),
                    new Assign(size, cast(shift(">>>", sizeAndHeader, 8), PRIMITIVE_INT_TYPE)));
              }
              exprs.add(new If(eq(size, ofInt(0)), new Break()));
              Expression sizeAndHeader2 =
                  readChunk(buffer, newMap, size, keyType, valueType, chunkHeader);
              if (inline) {
                exprs.add(sizeAndHeader2);
              } else {
                exprs.add(
                    new Assign(
                        chunkHeader, cast(bitand(sizeAndHeader2, ofInt(0xff)), PRIMITIVE_INT_TYPE)),
                    new Assign(size, cast(shift(">>>", sizeAndHeader2, 8), PRIMITIVE_INT_TYPE)));
              }
              return exprs;
            });
    Set<Expression> chunkLoopCutPoints =
        readCutPoints(
            buffer, newMap, chunkHeader, size, mapSerializer, keySerializer, valueSerializer);
    Expression chunkLoopExpr =
        invokeGenerated(ctx, chunkLoopCutPoints, chunksLoop, "readMapChunks", false);
    expressions.add(chunkLoopExpr, newMap);
    // first newMap to create map, last newMap as expr value
    Expression map = inlineInvoke(serializer, "onMapRead", OBJECT_TYPE, expressions);
    Expression action = new If(supportHook, map, read(serializer, buffer, OBJECT_TYPE), false);
    if (invokeHint != null && invokeHint.genNewMethod) {
      invokeHint.add(buffer);
      invokeHint.add(serializer);
      invokeHint.add(readContextRef());
      return invokeGenerated(
          ctx,
          invokeHint.cutPoints,
          new ListExpression(action, new Return(action)),
          "readMap",
          false);
    }
    return action;
  }

  private boolean mayTrackRefForCollectionRead(Class<?> type) {
    if (!typeResolver.trackingRef()) {
      return false;
    }
    if (type.isPrimitive() || isBoxed(type)) {
      return false;
    }
    // 1. for xlang, other language may send serialized string with ref tracking, we skip string ref
    // because string is used commonly, we don't want introduce extra check ref header in data,
    // because the
    // writer is also java, and it won't write string ref if `StringRefIgnored`.
    // 2. we can't use `needWriteRef`, the collection/map read must follow ref track header
    // in serialized data. other language may write ref for elements even `needWriteRef` return
    // false
    if (type == String.class && !typeResolver.isCrossLanguage()) {
      return !fory.getConfig().isStringRefIgnored();
    }
    return true;
  }

  private Expression readChunk(
      Expression buffer,
      Expression map,
      Expression size,
      TypeRef<?> keyType,
      TypeRef<?> valueType,
      Expression chunkHeader) {
    boolean keyMonomorphic = isMonomorphic(keyType);
    boolean valueMonomorphic = isMonomorphic(valueType);
    Class<?> keyTypeRawType = keyType.getRawType();
    Class<?> valueTypeRawType = valueType.getRawType();
    boolean trackingKeyRef = mayTrackRefForCollectionRead(keyTypeRawType);
    boolean trackingValueRef = mayTrackRefForCollectionRead(valueTypeRawType);
    boolean inline =
        keyMonomorphic && valueMonomorphic && (!needWriteRef(keyType) || !needWriteRef(valueType));
    ListExpression expressions = new ListExpression(buffer);
    Expression trackKeyRefRaw = neq(bitand(chunkHeader, ofInt(TRACKING_KEY_REF)), ofInt(0));
    Expression trackValueRefRaw = neq(bitand(chunkHeader, ofInt(TRACKING_VALUE_REF)), ofInt(0));
    Expression trackKeyRef = trackingKeyRef ? uninline(trackKeyRefRaw) : trackKeyRefRaw;
    Expression trackValueRef = trackingValueRef ? uninline(trackValueRefRaw) : trackValueRefRaw;
    Expression keyIsDeclaredType = neq(bitand(chunkHeader, ofInt(KEY_DECL_TYPE)), ofInt(0));
    Expression valueIsDeclaredType = neq(bitand(chunkHeader, ofInt(VALUE_DECL_TYPE)), ofInt(0));
    Expression chunkSize = new Invoke(buffer, "readUnsignedByte", "chunkSize", PRIMITIVE_INT_TYPE);
    expressions.add(
        chunkSize, new StaticInvoke(MapLikeSerializer.class, "checkChunkSize", chunkSize, size));
    if (trackingKeyRef) {
      expressions.add(trackKeyRef);
    }
    if (trackingValueRef) {
      expressions.add(trackValueRef);
    }

    Expression keySerializer, valueSerializer;
    if (!keyMonomorphic && !valueMonomorphic) {
      keySerializer = readOrGetSerializerForDeclaredType(buffer, keyTypeRawType, keyIsDeclaredType);
      valueSerializer =
          readOrGetSerializerForDeclaredType(buffer, valueTypeRawType, valueIsDeclaredType);
    } else if (!keyMonomorphic) {
      keySerializer = readOrGetSerializerForDeclaredType(buffer, keyTypeRawType, keyIsDeclaredType);
      valueSerializer = getOrCreateSerializer(valueTypeRawType);
    } else if (!valueMonomorphic) {
      keySerializer = getOrCreateSerializer(keyTypeRawType);
      valueSerializer =
          readOrGetSerializerForDeclaredType(buffer, valueTypeRawType, valueIsDeclaredType);
    } else {
      keySerializer = getOrCreateSerializer(keyTypeRawType);
      valueSerializer = getOrCreateSerializer(valueTypeRawType);
    }
    Expression keySerializerExpr = uninline(keySerializer);
    Expression valueSerializerExpr = uninline(valueSerializer);
    expressions.add(keySerializerExpr, valueSerializerExpr);
    ForLoop readKeyValues =
        new ForLoop(
            ofInt(0),
            chunkSize,
            ofInt(1),
            i -> {
              boolean genKeyMethod =
                  useCollectionSerialization(keyType) || useMapSerialization(keyType);
              boolean genValueMethod =
                  useCollectionSerialization(valueType) || useMapSerialization(valueType);
              walkPath.add("key:" + keyType);
              Expression keyAction, valueAction;
              InvokeHint keyHint = new InvokeHint(genKeyMethod);
              InvokeHint valueHint = new InvokeHint(genValueMethod);
              if (genKeyMethod) {
                keyHint.add(keySerializerExpr);
              }
              if (genValueMethod) {
                valueHint.add(valueSerializerExpr);
              }
              if (trackingKeyRef) {
                keyAction =
                    new If(
                        trackKeyRef,
                        deserializeRef(buffer, keyType, keySerializerExpr, keyHint),
                        deserializeForNotNullNoRef(buffer, keyType, keySerializerExpr, keyHint),
                        false);
              } else {
                keyAction = deserializeForNotNull(buffer, keyType, keySerializerExpr, keyHint);
              }
              walkPath.removeLast();
              walkPath.add("value:" + valueType);
              if (trackingValueRef) {
                valueAction =
                    new If(
                        trackValueRef,
                        deserializeRef(buffer, valueType, valueSerializerExpr, valueHint),
                        deserializeForNotNullNoRef(
                            buffer, valueType, valueSerializerExpr, valueHint),
                        false);
              } else {
                valueAction =
                    deserializeForNotNull(buffer, valueType, valueSerializerExpr, valueHint);
              }
              walkPath.removeLast();
              return list(
                  new Invoke(map, "put", keyAction, valueAction),
                  new Assign(size, subtract(size, ofInt(1))));
            });
    boolean keyReadDataAlwaysAdvances =
        keyMonomorphic && registeredReadDataAlwaysAdvances(keyTypeRawType);
    boolean valueReadDataAlwaysAdvances =
        valueMonomorphic && registeredReadDataAlwaysAdvances(valueTypeRawType);
    if (keyReadDataAlwaysAdvances || valueReadDataAlwaysAdvances) {
      expressions.add(readKeyValues);
    } else {
      Expression entryReadAlwaysAdvances = null;
      if (trackingKeyRef) {
        entryReadAlwaysAdvances = trackKeyRef;
      }
      if (trackingValueRef) {
        entryReadAlwaysAdvances =
            entryReadAlwaysAdvances == null
                ? trackValueRef
                : or(entryReadAlwaysAdvances, trackValueRef);
      }
      if (!keyMonomorphic) {
        Expression keyAdvances =
            inlineInvoke(keySerializerExpr, "readDataAlwaysAdvances", PRIMITIVE_BOOLEAN_TYPE);
        if (registeredReadDataAlwaysAdvances(keyTypeRawType)) {
          keyAdvances = or(keyIsDeclaredType, keyAdvances);
        }
        entryReadAlwaysAdvances =
            entryReadAlwaysAdvances == null
                ? keyAdvances
                : or(entryReadAlwaysAdvances, keyAdvances);
      }
      if (!valueMonomorphic) {
        Expression valueAdvances =
            inlineInvoke(valueSerializerExpr, "readDataAlwaysAdvances", PRIMITIVE_BOOLEAN_TYPE);
        if (registeredReadDataAlwaysAdvances(valueTypeRawType)) {
          valueAdvances = or(valueIsDeclaredType, valueAdvances);
        }
        entryReadAlwaysAdvances =
            entryReadAlwaysAdvances == null
                ? valueAdvances
                : or(entryReadAlwaysAdvances, valueAdvances);
      }
      expressions.add(
          guardUnbackedMapEntries(buffer, chunkSize, readKeyValues, entryReadAlwaysAdvances));
    }

    if (inline) {
      expressions.add(
          new If(
              gt(size, ofInt(0)),
              new Assign(
                  chunkHeader, inlineInvoke(buffer, "readUnsignedByte", PRIMITIVE_INT_TYPE))));
      return expressions;
    } else {
      Expression returnSizeAndHeader =
          new If(
              gt(size, ofInt(0)),
              new Return(
                  (bitor(
                      shift("<<", size, 8),
                      inlineInvoke(buffer, "readUnsignedByte", PRIMITIVE_INT_TYPE)))),
              new Return(ofInt(0)));
      expressions.add(returnSizeAndHeader);
      // method too big, spilt it into a new method.
      // Generate similar signature as `MapLikeSerializer.writeJavaChunk`(
      //   MemoryBuffer buffer,
      //   long size,
      //   int chunkHeader,
      //   Serializer keySerializer,
      //   Serializer valueSerializer
      //  )
      Set<Expression> params = readCutPoints(buffer, size, chunkHeader, map);
      return invokeGenerated(ctx, params, expressions, "readChunk", false);
    }
  }

  private Expression guardUnbackedMapEntries(
      Expression buffer,
      Expression chunkSize,
      Expression readEntries,
      Expression entryReadAlwaysAdvances) {
    Variable bodyStart;
    ListExpression result = new ListExpression();
    if (entryReadAlwaysAdvances == null) {
      bodyStart =
          new Variable(
              "bodyStart", new Invoke(buffer, "readerIndex", "readerIndex", PRIMITIVE_INT_TYPE));
    } else {
      Variable progress = new Variable("entryReadAlwaysAdvances", entryReadAlwaysAdvances);
      result.add(progress);
      bodyStart =
          new Variable(
              "bodyStart",
              new If(
                  progress,
                  ofInt(-1),
                  new Invoke(buffer, "readerIndex", "readerIndex", PRIMITIVE_INT_TYPE),
                  false,
                  PRIMITIVE_INT_TYPE));
    }
    result.add(bodyStart, readEntries);
    Variable currentByte =
        new Variable(
            "currentByte", new Invoke(buffer, "readerIndex", "readerIndex", PRIMITIVE_INT_TYPE));
    Variable consumed = new Variable("consumed", subtract(currentByte, bodyStart));
    Expression settle =
        list(
            currentByte,
            consumed,
            new If(
                gt(chunkSize, consumed),
                invokeReadContext("reserveUnbackedContainerItems", subtract(chunkSize, consumed))));
    result.add(
        entryReadAlwaysAdvances == null ? settle : new If(neq(bodyStart, ofInt(-1)), settle));
    return result;
  }

  private Expression readOrGetSerializerForDeclaredType(
      Expression buffer, Class<?> type, Expression isDeclaredType) {
    if (isMonomorphic(type)) {
      return getOrCreateSerializer(type);
    }
    TypeRef<?> serializerType = getSerializerType(type);
    if (ReflectionUtils.isAbstract(type) || type.isInterface()) {
      return invoke(readTypeInfo(type, buffer), "getSerializer", "serializer", serializerType);
    } else {
      return new If(
          isDeclaredType,
          getOrCreateSerializer(type),
          invokeInline(readTypeInfo(type, buffer), "getSerializer", serializerType),
          false);
    }
  }

  @Override
  protected Expression beanClassExpr() {
    if (GraalvmSupport.isGraalBuildTime()) {
      return staticBeanClassExpr();
    }
    // Serializer has a `type` field.
    return new Reference("super.type", CLASS_TYPE);
  }

  protected Expression writeContextRef() {
    return writeContextRef;
  }

  protected Expression readContextRef() {
    return readContextRef;
  }

  protected Invoke invokeWriteContext(String methodName, Expression... arguments) {
    return invokeWriteContext(methodName, PRIMITIVE_VOID_TYPE, arguments);
  }

  protected Invoke invokeWriteContext(
      String methodName, TypeRef<?> returnType, Expression... arguments) {
    return new Invoke(writeContextRef(), methodName, "", returnType, false, false, arguments);
  }

  protected Invoke inlineInvokeWriteContext(
      String methodName, TypeRef<?> returnType, Expression... arguments) {
    return Invoke.inlineInvoke(writeContextRef(), methodName, returnType, false, arguments);
  }

  protected Invoke invokeReadContext(String methodName, Expression... arguments) {
    return invokeReadContext(methodName, "", PRIMITIVE_VOID_TYPE, arguments);
  }

  protected Invoke invokeReadContext(
      String methodName, TypeRef<?> returnType, Expression... arguments) {
    return invokeReadContext(methodName, "", returnType, arguments);
  }

  protected Invoke invokeReadContext(
      String methodName, String returnNamePrefix, TypeRef<?> returnType, Expression... arguments) {
    return new Invoke(
        readContextRef(), methodName, returnNamePrefix, returnType, false, false, arguments);
  }

  protected Invoke inlineInvokeReadContext(
      String methodName, TypeRef<?> returnType, Expression... arguments) {
    return Invoke.inlineInvoke(readContextRef(), methodName, returnType, false, arguments);
  }

  protected Set<Expression> writeCutPoints(Expression... expressions) {
    Set<Expression> cutPoints = ofHashSet(expressions);
    cutPoints.add(writeContextRef());
    cutPoints.add(refWriterRef());
    return cutPoints;
  }

  protected Set<Expression> readCutPoints(Expression... expressions) {
    Set<Expression> cutPoints = ofHashSet(expressions);
    cutPoints.add(readContextRef());
    return cutPoints;
  }

  protected Expression refWriterRef() {
    return refWriterRef;
  }
}
