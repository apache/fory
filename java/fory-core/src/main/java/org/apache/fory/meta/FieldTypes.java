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

package org.apache.fory.meta;

import static org.apache.fory.type.TypeUtils.COLLECTION_TYPE;
import static org.apache.fory.type.TypeUtils.MAP_TYPE;
import static org.apache.fory.type.TypeUtils.arrayClassName;
import static org.apache.fory.type.TypeUtils.collectionOf;
import static org.apache.fory.type.TypeUtils.getArrayComponentInfo;
import static org.apache.fory.type.TypeUtils.getArrayDimensions;
import static org.apache.fory.type.TypeUtils.isOptionalType;
import static org.apache.fory.type.TypeUtils.mapOf;

import java.io.Serializable;
import java.lang.annotation.Annotation;
import java.lang.reflect.Array;
import java.lang.reflect.Field;
import java.util.HashSet;
import java.util.Objects;
import java.util.Set;
import org.apache.fory.collection.BFloat16List;
import org.apache.fory.collection.BoolList;
import org.apache.fory.collection.Float16List;
import org.apache.fory.collection.Float32List;
import org.apache.fory.collection.Float64List;
import org.apache.fory.collection.Int16List;
import org.apache.fory.collection.Int32List;
import org.apache.fory.collection.Int64List;
import org.apache.fory.collection.Int8List;
import org.apache.fory.collection.Tuple2;
import org.apache.fory.collection.UInt16List;
import org.apache.fory.collection.UInt32List;
import org.apache.fory.collection.UInt64List;
import org.apache.fory.collection.UInt8List;
import org.apache.fory.exception.DeserializationException;
import org.apache.fory.exception.InsecureException;
import org.apache.fory.logging.Logger;
import org.apache.fory.logging.LoggerFactory;
import org.apache.fory.memory.MemoryBuffer;
import org.apache.fory.reflect.ReflectionUtils;
import org.apache.fory.reflect.TypeRef;
import org.apache.fory.resolver.ClassResolver;
import org.apache.fory.resolver.TypeInfo;
import org.apache.fory.resolver.TypeResolver;
import org.apache.fory.resolver.XtypeResolver;
import org.apache.fory.serializer.UnknownClass;
import org.apache.fory.type.BFloat16Array;
import org.apache.fory.type.Descriptor;
import org.apache.fory.type.Float16Array;
import org.apache.fory.type.GenericType;
import org.apache.fory.type.ScalaTypes;
import org.apache.fory.type.TypeAnnotationUtils;
import org.apache.fory.type.TypeUtils;
import org.apache.fory.type.Types;
import org.apache.fory.type.union.Union;
import org.apache.fory.util.Preconditions;

public class FieldTypes {
  private static final Logger LOG = LoggerFactory.getLogger(FieldTypes.class);
  private static final int MAX_ARRAY_DIMS = 255;

  /** Returns true if the remote field type can be used for decoding this local descriptor. */
  static boolean useFieldType(Class<?> parsedType, Descriptor descriptor) {
    if (parsedType.isEnum()
        || (ScalaTypes.SCALA_AVAILABLE && ScalaTypes.isScalaEnumType(parsedType))
        || parsedType.isAssignableFrom(descriptor.getRawType())) {
      return true;
    }
    if (parsedType.isArray()) {
      Tuple2<Class<?>, Integer> info = getArrayComponentInfo(parsedType);
      Class<?> rawType = descriptor.getRawType();
      if (!rawType.isArray() || getArrayDimensions(rawType) != info.f1) {
        return false;
      }
      return info.f0.isEnum();
    }
    return false;
  }

  /** Build field type from generics, nested generics will be extracted too. */
  public static FieldType buildFieldType(TypeResolver resolver, Field field) {
    Preconditions.checkNotNull(field);
    TypeRef<?> typeRef = TypeUtils.getFieldTypeRef(field);
    GenericType genericType = resolver.buildGenericType(typeRef);
    return buildFieldType(resolver, new Descriptor(field, typeRef, null, null), genericType);
  }

  /** Build field type from a descriptor, including generated descriptor TypeRef metadata. */
  public static FieldType buildFieldType(TypeResolver resolver, Descriptor descriptor) {
    Preconditions.checkNotNull(descriptor);
    GenericType genericType = resolver.buildGenericType(descriptor.getTypeRef());
    return buildFieldType(resolver, descriptor, genericType);
  }

  /** Build field type from generics, nested generics will be extracted too. */
  private static FieldType buildFieldType(
      TypeResolver resolver, Descriptor descriptor, GenericType genericType) {
    return buildFieldType(resolver, descriptor, genericType, new HashSet<>());
  }

  private static FieldType buildFieldType(
      TypeResolver resolver,
      Descriptor descriptor,
      GenericType genericType,
      Set<String> activeTypes) {
    TypeRef<?> typeRef = genericType.getTypeRef();
    // TypeRef equality intentionally ignores explicit arguments without type-use metadata. Use its
    // semantic key so generated List<List<T>> is not mistaken for a recursive List<T> branch.
    String typeKey = typeRef.getTypeKey();
    if (!activeTypes.add(typeKey)) {
      Preconditions.checkState(descriptor == null);
      // Raw, F-bounded, and mutually recursive container bindings do not always carry TypeRef's
      // explicit-empty recursion marker. End the repeated schema branch as Object.
      return buildFieldTypeNode(resolver, null, GenericType.build(Object.class), activeTypes);
    }
    try {
      return buildFieldTypeNode(resolver, descriptor, genericType, activeTypes);
    } finally {
      activeTypes.remove(typeKey);
    }
  }

  private static FieldType buildFieldTypeNode(
      TypeResolver resolver,
      Descriptor descriptor,
      GenericType genericType,
      Set<String> activeTypes) {
    Preconditions.checkNotNull(genericType);
    Field field = descriptor == null ? null : descriptor.getField();
    Class<?> rawType = genericType.getCls();
    boolean isXlang = resolver.isCrossLanguage();
    // Get type ID for both xlang and native mode
    // This supports unsigned types and field-configurable compression in both modes
    int typeId;
    Annotation typeAnnotation = descriptor == null ? null : descriptor.getTypeAnnotation();
    boolean primitiveList = TypeUtils.isPrimitiveListClass(rawType);
    boolean primitiveListArray =
        primitiveList && descriptor != null && TypeAnnotationUtils.isArrayType(descriptor);
    boolean boxedListArray =
        isXlang
            && descriptor != null
            && !primitiveList
            && TypeAnnotationUtils.isBoxedListArrayType(descriptor);
    TypeExtMeta typeExtMeta = genericType.getTypeRef().getTypeExtMeta();
    int primitiveArrayTypeIdFromComponentMeta =
        rawType.isArray() && rawType.getComponentType().isPrimitive()
            ? primitiveArrayTypeIdFromComponentMeta(genericType.getTypeRef())
            : Types.UNKNOWN;
    TypeExtMeta primitiveListArgumentMeta =
        primitiveList ? primitiveListArgumentMeta(genericType.getTypeRef()) : null;
    TypeExtMeta primitiveListInlineMeta =
        primitiveList ? primitiveListInlineMeta(genericType.getTypeRef()) : null;
    TypeExtMeta primitiveListElementMeta =
        primitiveListArgumentMeta != null ? primitiveListArgumentMeta : primitiveListInlineMeta;
    int primitiveListElementTypeId =
        primitiveList
            ? primitiveListElementMeta != null
                ? primitiveListElementMeta.typeId()
                : TypeAnnotationUtils.getPrimitiveListElementTypeId(typeAnnotation, rawType, true)
            : Types.UNKNOWN;
    // Primitive-list TypeExtMeta describes the list element wire type. Only @ArrayType changes the
    // top-level schema to a dense primitive array.
    if (primitiveListArray) {
      typeId = TypeAnnotationUtils.getPrimitiveListArrayTypeId(rawType);
    } else if (primitiveList) {
      typeId = Types.LIST;
    } else if (!primitiveList && typeExtMeta != null && typeExtMeta.typeId() != Types.UNKNOWN) {
      typeId = typeExtMeta.typeId();
    } else if (boxedListArray) {
      typeId = TypeAnnotationUtils.getBoxedListArrayTypeId(descriptor);
    } else if (TypeUtils.unwrap(rawType).isPrimitive()) {
      if (field != null) {
        typeId =
            descriptor == null
                ? Types.getDescriptorTypeId(resolver, field)
                : Types.getDescriptorTypeId(resolver, descriptor);
      } else {
        typeId = Types.getTypeId(resolver, rawType);
      }
    } else if (rawType.isArray()
        && rawType.getComponentType().isPrimitive()
        && descriptor != null) {
      // For primitive arrays with type annotations, use getDescriptorTypeId to parse annotation.
      // This allows @UInt8Type etc. to override the default byte[] bytes schema.
      typeId = Types.getDescriptorTypeId(resolver, descriptor);
    } else if (primitiveArrayTypeIdFromComponentMeta != Types.UNKNOWN) {
      typeId = primitiveArrayTypeIdFromComponentMeta;
    } else if (typeAnnotation != null && rawType.isArray() && descriptor != null) {
      typeId = Types.getDescriptorTypeId(resolver, descriptor);
    } else {
      TypeInfo info =
          isXlang && rawType == Object.class ? null : resolver.getTypeInfo(rawType, false);
      if (info != null) {
        // Strip user registration identity (BY_ID/BY_NAME) so outer struct TypeDef bytes and
        // 52-bit header hashes stay invariant under symmetric or asymmetric child registration.
        typeId = Types.stripUserIdentity(info.getTypeId());
      } else if (isXlang) {
        if (rawType.isArray()) {
          Class<?> componentType = rawType.getComponentType();
          if (componentType.isPrimitive()) {
            int elemTypeId = Types.getTypeId(resolver, componentType);
            typeId = Types.getPrimitiveArrayTypeId(elemTypeId);
          } else {
            typeId = Types.LIST;
          }
        } else if (rawType.isEnum()
            || (ScalaTypes.SCALA_AVAILABLE && ScalaTypes.isScalaEnumType(rawType))) {
          typeId = Types.ENUM;
        } else if (resolver.isSet(rawType)) {
          typeId = Types.SET;
        } else if (resolver.isCollection(rawType)) {
          typeId = Types.LIST;
        } else if (resolver.isMap(rawType)) {
          typeId = Types.MAP;
        } else if (Union.class.isAssignableFrom(rawType)) {
          typeId = Types.UNION;
        } else if (rawType != Object.class
            && !rawType.isInterface()
            && !ReflectionUtils.isAbstract(rawType)
            && !UnknownClass.class.isAssignableFrom(rawType)) {
          typeId =
              ((XtypeResolver) resolver).useStructEvolutionForField(rawType)
                  ? Types.COMPATIBLE_STRUCT
                  : Types.STRUCT;
        } else {
          typeId = Types.UNKNOWN;
        }
      } else if (resolver instanceof ClassResolver) {
        typeId = Types.stripUserIdentity(((ClassResolver) resolver).getTypeIdForTypeDef(rawType));
      } else {
        typeId = Types.UNKNOWN;
      }
    }
    // For top-level fields, Descriptor owns explicit wrapper ref metadata from @Ref or generated
    // schema descriptors. When no such metadata exists, native mode uses the declared type default
    // and xlang keeps the protocol default of no wrapper tracking.
    boolean trackingRef;
    if (descriptor != null && isXlang) {
      trackingRef = descriptor.isTrackingRef();
    } else if (descriptor != null && descriptor.hasTrackingRefMetadata()) {
      trackingRef = descriptor.isTrackingRef();
    } else if (descriptor != null) {
      trackingRef = resolver.needToWriteRef(TypeRef.of(rawType));
    } else if (isXlang) {
      trackingRef = typeExtMeta != null && typeExtMeta.trackingRef();
    } else {
      trackingRef = genericType.trackingRef(resolver);
    }
    // For xlang: nullable is false by default for top-level fields.
    // Nested element types are nullable by default to align with cross-language collection
    // semantics.
    // Optional types are nullable (like Rust's Option<T>).
    // For native: non-primitive types are nullable by default.
    boolean nullable;
    if (descriptor != null && field == null) {
      nullable = descriptor.isNullable();
    } else if (isXlang) {
      if (typeExtMeta != null) {
        nullable = typeExtMeta.nullable();
      } else {
        boolean nestedType = descriptor == null;
        nullable = nestedType || isOptionalType(rawType);
      }
    } else {
      // Primitives are never nullable, non-primitives are nullable by default
      // This applies to both top-level fields and nested types (in arrays, collections, maps)
      nullable = !genericType.getCls().isPrimitive();
    }

    // @ForyField makes Java fields required unless @Nullable or type-use metadata marks them
    // nullable. Reference tracking is already resolved above through the Descriptor-owned @Ref bit.
    if (descriptor != null && descriptor.hasForyField()) {
      nullable = descriptor.isNullable();
    }

    boolean isUnionType = Types.isUnionType(typeId);
    if (isUnionType) {
      // Static fields already carry the union schema in their declared field
      // type. TYPED_UNION/NAMED_UNION are only for root or dynamic Any values
      // where the wire must identify the union without field context.
      typeId = Types.UNION;
    }

    if (Types.isPrimitiveArray(typeId)) {
      return new RegisteredFieldType(nullable, trackingRef, typeId, -1);
    }

    if (primitiveList && !primitiveListArray) {
      boolean elementNullable = false;
      boolean elementTrackingRef = false;
      if (primitiveListArgumentMeta != null) {
        elementNullable = primitiveListArgumentMeta.nullable();
        elementTrackingRef = primitiveListArgumentMeta.trackingRef();
      }
      return new CollectionFieldType(
          Types.LIST,
          nullable,
          trackingRef,
          new RegisteredFieldType(
              elementNullable, elementTrackingRef, primitiveListElementTypeId, -1));
    }

    if (COLLECTION_TYPE.isSupertypeOf(genericType.getTypeRef())
        || (isXlang && (resolver.isCollection(rawType) || resolver.isSet(rawType)))) {
      TypeRef<?> elementType = getCollectionElementType(genericType);
      return new CollectionFieldType(
          typeId,
          nullable,
          trackingRef,
          buildFieldType(
              resolver,
              null, // nested fields don't have Field reference
              resolver.buildGenericType(elementType),
              activeTypes));
    } else if (MAP_TYPE.isSupertypeOf(genericType.getTypeRef())
        || (isXlang && resolver.isMap(rawType))) {
      Tuple2<TypeRef<?>, TypeRef<?>> mapKeyValueType = getMapKeyValueType(genericType);
      return new MapFieldType(
          typeId,
          nullable,
          trackingRef,
          buildFieldType(
              resolver,
              null, // nested fields don't have Field reference
              resolver.buildGenericType(mapKeyValueType.f0),
              activeTypes),
          buildFieldType(
              resolver,
              null, // nested fields don't have Field reference
              resolver.buildGenericType(mapKeyValueType.f1),
              activeTypes));
    } else if (isUnionType || Union.class.isAssignableFrom(rawType)) {
      return new UnionFieldType(nullable, trackingRef);
    } else if (Types.isEnumType(typeId)) {
      return new EnumFieldType(nullable, Types.ENUM, -1);
    } else if (TypeUtils.unwrap(rawType).isPrimitive()) {
      // unified basic types for xlang and native mode
      return new RegisteredFieldType(nullable, trackingRef, typeId, -1);
    } else {
      if (rawType.isEnum() || (ScalaTypes.SCALA_AVAILABLE && ScalaTypes.isScalaEnumType(rawType))) {
        return new EnumFieldType(nullable, Types.ENUM, -1);
      }
      if (rawType.isArray()) {
        Class<?> elemType = rawType.getComponentType();
        if (isXlang) {
          if (elemType.isPrimitive()) {
            // For xlang mode, use the typeId we already computed above
            // which respects @UInt8Type etc. annotations.
            return new RegisteredFieldType(nullable, trackingRef, typeId, -1);
          }
          return new CollectionFieldType(
              typeId,
              nullable,
              trackingRef,
              buildFieldType(resolver, null, GenericType.build(elemType), activeTypes));
        } else {
          // For native mode, use Java class IDs for arrays
          if (resolver.isRegisteredById(rawType)) {
            return new RegisteredFieldType(nullable, trackingRef, typeId, -1);
          }
          Tuple2<Class<?>, Integer> arrayComponentInfo = getArrayComponentInfo(rawType);
          return new ArrayFieldType(
              typeId,
              nullable,
              trackingRef,
              buildFieldType(resolver, null, GenericType.build(arrayComponentInfo.f0), activeTypes),
              arrayComponentInfo.f1);
        }
      }
      // Built-in types use RegisteredFieldType; all user-defined types use ObjectFieldType so
      // NativeTypeDef encoding and field order are invariant under user class registration.
      if (!Types.isUserDefinedType(typeId) && resolver.isRegisteredById(rawType)) {
        return new RegisteredFieldType(nullable, trackingRef, typeId, -1);
      } else {
        return new ObjectFieldType(typeId, nullable, trackingRef);
      }
    }
  }

  private static TypeRef<?> getCollectionElementType(GenericType genericType) {
    TypeRef<?> typeRef = genericType.getTypeRef();
    // An explicit empty argument list terminates self-referential container expansion.
    if (typeRef.hasExplicitTypeArguments() && typeRef.getTypeArguments().isEmpty()) {
      return TypeRef.of(Object.class);
    }
    if (COLLECTION_TYPE.isSupertypeOf(typeRef)) {
      // TypeRef normalizes CollectionXXX<A, B, C> extends Collection<C> to semantic element C.
      return TypeUtils.getElementType(typeRef);
    }
    if (genericType.getTypeParametersCount() >= 1) {
      // Non-Java xlang collection types cannot use Java hierarchy resolution.
      return genericType.getTypeParameters()[0].getTypeRef();
    }
    return TypeRef.of(Object.class);
  }

  private static Tuple2<TypeRef<?>, TypeRef<?>> getMapKeyValueType(GenericType genericType) {
    TypeRef<?> typeRef = genericType.getTypeRef();
    // An explicit empty argument list terminates self-referential container expansion.
    if (typeRef.hasExplicitTypeArguments() && typeRef.getTypeArguments().isEmpty()) {
      return Tuple2.of(TypeRef.of(Object.class), TypeRef.of(Object.class));
    }
    if (MAP_TYPE.isSupertypeOf(typeRef)) {
      // TypeRef normalizes MapXXX<A, B, C> extends Map<B, C> to semantic key/value B/C.
      return TypeUtils.getMapKeyValueType(typeRef);
    }
    if (genericType.getTypeParametersCount() >= 2) {
      // Non-Java xlang map types cannot use Java hierarchy resolution.
      return Tuple2.of(
          genericType.getTypeParameters()[0].getTypeRef(),
          genericType.getTypeParameters()[1].getTypeRef());
    }
    return Tuple2.of(TypeRef.of(Object.class), TypeRef.of(Object.class));
  }

  private static TypeExtMeta primitiveListInlineMeta(TypeRef<?> typeRef) {
    TypeExtMeta typeExtMeta = typeRef.getTypeExtMeta();
    return typeExtMeta != null && Types.isPrimitiveType(typeExtMeta.typeId()) ? typeExtMeta : null;
  }

  private static TypeExtMeta primitiveListArgumentMeta(TypeRef<?> typeRef) {
    if (!typeRef.hasExplicitTypeArguments()) {
      return null;
    }
    TypeRef<?> elementType = TypeUtils.getElementType(typeRef);
    TypeExtMeta elementMeta = elementType.getTypeExtMeta();
    return elementMeta != null && Types.isPrimitiveType(elementMeta.typeId()) ? elementMeta : null;
  }

  private static int primitiveArrayTypeIdFromComponentMeta(TypeRef<?> typeRef) {
    TypeRef<?> componentType = typeRef.getComponentType();
    if (componentType == null) {
      return Types.UNKNOWN;
    }
    TypeExtMeta componentMeta = componentType.getTypeExtMeta();
    if (componentMeta == null || componentMeta.typeId() == Types.UNKNOWN) {
      return Types.UNKNOWN;
    }
    return TypeAnnotationUtils.getArrayTypeIdFromDenseElementType(componentType);
  }

  public abstract static class FieldType implements Serializable {
    private static final int KIND_OBJECT = 0;
    private static final int KIND_MAP = 1;
    private static final int KIND_COLLECTION = 2;
    private static final int KIND_ARRAY = 3;
    private static final int KIND_ENUM = 4;
    private static final int KIND_REGISTERED = 5;

    protected final int typeId;
    protected final int userTypeId;
    protected final boolean nullable;
    protected final boolean trackingRef;

    public FieldType(int typeId, int userTypeId, boolean nullable, boolean trackingRef) {
      this.trackingRef = trackingRef;
      this.nullable = nullable;
      this.typeId = typeId;
      this.userTypeId = userTypeId;
    }

    public boolean trackingRef() {
      return trackingRef;
    }

    public boolean nullable() {
      return nullable;
    }

    public int getTypeId() {
      return typeId;
    }

    boolean fieldReadAlwaysAdvances() {
      return nullable || trackingRef;
    }

    private int typeKind() {
      if (this instanceof RegisteredFieldType) {
        return KIND_REGISTERED;
      }
      if (this instanceof EnumFieldType) {
        return KIND_ENUM;
      }
      if (this instanceof ArrayFieldType) {
        return KIND_ARRAY;
      }
      if (this instanceof CollectionFieldType) {
        return KIND_COLLECTION;
      }
      if (this instanceof MapFieldType) {
        return KIND_MAP;
      }
      return KIND_OBJECT;
    }

    /**
     * Convert a serializable field type to type token. If field type is a generic type with
     * generics, the generics will be built up recursively. The final leaf object type will be built
     * from class id or class stub.
     */
    public abstract TypeRef<?> toTypeToken(TypeResolver classResolver, TypeRef<?> declared);

    public String getTypeName(TypeResolver resolver, TypeRef<?> typeRef) {
      return typeRef.getType().getTypeName();
    }

    @Override
    public boolean equals(Object o) {
      if (this == o) {
        return true;
      }
      if (o == null || getClass() != o.getClass()) {
        return false;
      }
      FieldType fieldType = (FieldType) o;
      return trackingRef == fieldType.trackingRef && nullable == fieldType.nullable;
    }

    @Override
    public int hashCode() {
      return Objects.hash(nullable, trackingRef);
    }

    /** Write field type info. */
    public void write(MemoryBuffer buffer, boolean writeHeader) {
      // Header format:
      // - bit 0: trackingRef
      // - bit 1: nullable
      // - bits 2+: type kind
      byte header = (byte) ((nullable ? 0b10 : 0) | (trackingRef ? 0b1 : 0));
      byte kindHeader = (byte) ((typeKind() << 2) | (writeHeader ? header : 0));
      if (this instanceof RegisteredFieldType) {
        int typeId = ((RegisteredFieldType) this).getTypeId();
        buffer.writeUInt8(kindHeader);
        buffer.writeUInt8(typeId);
      } else if (this instanceof EnumFieldType) {
        buffer.writeUInt8(kindHeader);
      } else if (this instanceof ArrayFieldType) {
        ArrayFieldType arrayFieldType = (ArrayFieldType) this;
        buffer.writeUInt8(kindHeader);
        buffer.writeVarUInt32Small7(arrayFieldType.getDimensions());
        (arrayFieldType).getComponentType().write(buffer);
      } else if (this instanceof CollectionFieldType) {
        buffer.writeUInt8(kindHeader);
        // TODO remove it when new collection deserialization jit finished.
        ((CollectionFieldType) this).getElementType().write(buffer);
      } else if (this instanceof MapFieldType) {
        buffer.writeUInt8(kindHeader);
        // TODO remove it when new map deserialization jit finished.
        MapFieldType mapFieldType = (MapFieldType) this;
        mapFieldType.getKeyType().write(buffer);
        mapFieldType.getValueType().write(buffer);
      } else {
        Preconditions.checkArgument(
            this instanceof ObjectFieldType || this instanceof UnionFieldType);
        buffer.writeUInt8(kindHeader);
      }
    }

    public void write(MemoryBuffer buffer) {
      write(buffer, true);
    }

    public static FieldType read(MemoryBuffer buffer, TypeResolver resolver) {
      return read(buffer, resolver, 0, resolver.getConfig().maxDepth());
    }

    /** Read field type info. */
    public static FieldType read(
        MemoryBuffer buffer,
        TypeResolver resolver,
        boolean nullable,
        boolean trackingRef,
        int kind) {
      return read(
          buffer, resolver, nullable, trackingRef, kind, 0, resolver.getConfig().maxDepth());
    }

    private static FieldType read(
        MemoryBuffer buffer, TypeResolver resolver, int depth, int maxDepth) {
      int header = buffer.readUInt8();
      boolean trackingRef = (header & 0b1) != 0;
      boolean nullable = (header & 0b10) != 0;
      int kind = header >>> 2;
      return read(buffer, resolver, nullable, trackingRef, kind, depth, maxDepth);
    }

    private static FieldType read(
        MemoryBuffer buffer,
        TypeResolver resolver,
        boolean nullable,
        boolean trackingRef,
        int kind,
        int depth,
        int maxDepth) {
      if (kind == KIND_OBJECT) {
        return new ObjectFieldType(Types.UNKNOWN, nullable, trackingRef);
      } else if (kind == KIND_MAP) {
        checkDepth(depth, maxDepth);
        return new MapFieldType(
            -1,
            nullable,
            trackingRef,
            read(buffer, resolver, depth + 1, maxDepth),
            read(buffer, resolver, depth + 1, maxDepth));
      } else if (kind == KIND_COLLECTION) {
        checkDepth(depth, maxDepth);
        return new CollectionFieldType(
            -1, nullable, trackingRef, read(buffer, resolver, depth + 1, maxDepth));
      } else if (kind == KIND_ARRAY) {
        int dimensions = buffer.readVarUInt32Small7();
        if (dimensions <= 0 || dimensions > MAX_ARRAY_DIMS) {
          throw new DeserializationException("Invalid array dimensions in TypeDef: " + dimensions);
        }
        checkDepth(depth, maxDepth);
        return new ArrayFieldType(
            -1, nullable, trackingRef, read(buffer, resolver, depth + 1, maxDepth), dimensions);
      } else if (kind == KIND_ENUM) {
        return new EnumFieldType(nullable, -1, -1);
      } else if (kind == KIND_REGISTERED) {
        int actualTypeId = buffer.readUInt8();
        return new RegisteredFieldType(nullable, trackingRef, actualTypeId, -1);
      }
      throw new IllegalStateException("Unexpected field type kind: " + kind);
    }

    public final void writeCrossLanguage(MemoryBuffer buffer, boolean writeFlags) {
      if (writeFlags) {
        int typeId = (this.typeId << 2);
        if (nullable) {
          typeId |= 0b10;
        }
        if (trackingRef) {
          typeId |= 0b1;
        }
        buffer.writeVarUInt32Small7(typeId);
      } else {
        buffer.writeUInt8(this.typeId);
      }
      // Use the original typeId for the switch (not the one with flags)
      switch (this.typeId) {
        case Types.LIST:
        case Types.SET:
          ((CollectionFieldType) this).getElementType().writeCrossLanguage(buffer, true);
          break;
        case Types.MAP:
          MapFieldType mapFieldType = (MapFieldType) this;
          mapFieldType.getKeyType().writeCrossLanguage(buffer, true);
          mapFieldType.getValueType().writeCrossLanguage(buffer, true);
          break;
        default:
          {
          }
      }
    }

    public static FieldType readCrossLanguage(MemoryBuffer buffer, XtypeResolver resolver) {
      return readCrossLanguage(buffer, resolver, 0, resolver.getConfig().maxDepth());
    }

    public static FieldType readCrossLanguage(
        MemoryBuffer buffer,
        XtypeResolver resolver,
        int typeId,
        boolean nullable,
        boolean trackingRef) {
      return readCrossLanguage(
          buffer, resolver, typeId, nullable, trackingRef, 0, resolver.getConfig().maxDepth());
    }

    private static FieldType readCrossLanguage(
        MemoryBuffer buffer, XtypeResolver resolver, int depth, int maxDepth) {
      int typeId = buffer.readVarUInt32Small7();
      boolean trackingRef = (typeId & 0b1) != 0;
      boolean nullable = (typeId & 0b10) != 0;
      typeId = typeId >>> 2;
      return readCrossLanguage(buffer, resolver, typeId, nullable, trackingRef, depth, maxDepth);
    }

    private static FieldType readCrossLanguage(
        MemoryBuffer buffer,
        XtypeResolver resolver,
        int typeId,
        boolean nullable,
        boolean trackingRef,
        int depth,
        int maxDepth) {
      switch (typeId) {
        case Types.LIST:
        case Types.SET:
          checkDepth(depth, maxDepth);
          return new CollectionFieldType(
              typeId,
              nullable,
              trackingRef,
              readCrossLanguage(buffer, resolver, depth + 1, maxDepth));
        case Types.MAP:
          checkDepth(depth, maxDepth);
          return new MapFieldType(
              typeId,
              nullable,
              trackingRef,
              readCrossLanguage(buffer, resolver, depth + 1, maxDepth),
              readCrossLanguage(buffer, resolver, depth + 1, maxDepth));
        case Types.ENUM:
          return new EnumFieldType(nullable, typeId, -1);
        case Types.UNION:
          return new UnionFieldType(nullable, trackingRef);
        case Types.UNKNOWN:
          return new ObjectFieldType(typeId, nullable, trackingRef);
        default:
          {
            if (Types.isPrimitiveType(typeId)) {
              // unsigned types share same class with signed numeric types, so unsigned types are
              // not registered.
              return new RegisteredFieldType(nullable, trackingRef, typeId, -1);
            }
            if (!Types.isUserDefinedType((byte) typeId)) {
              TypeInfo typeInfo = resolver.getXtypeInfo(typeId);
              if (typeInfo == null) {
                // Type not registered locally - this can happen in compatible mode
                // when remote sends a type ID that's not registered here.
                // Fall back to ObjectFieldType to handle gracefully.
                LOG.warn("Type {} not registered locally, treating as ObjectFieldType", typeId);
                return new ObjectFieldType(typeId, nullable, trackingRef);
              }
              return new RegisteredFieldType(nullable, trackingRef, typeId, -1);
            } else {
              return new ObjectFieldType(typeId, nullable, trackingRef);
            }
          }
      }
    }

    private static void checkDepth(int depth, int maxDepth) {
      // Container nodes consume depth; a leaf after maxDepth containers remains valid.
      if (depth >= maxDepth) {
        throw new DeserializationException(
            "Field type metadata nesting exceeds max depth "
                + maxDepth
                + ". The data may be malicious. If the data is not malicious, please increase "
                + "ForyBuilder#withMaxDepth.");
      }
    }
  }

  /** Class for field type which is registered. */
  public static class RegisteredFieldType extends FieldType {
    public RegisteredFieldType(boolean nullable, boolean trackingRef, int typeId, int userTypeId) {
      super(typeId, userTypeId, nullable, trackingRef);
      Preconditions.checkArgument(typeId > 0);
    }

    public int getTypeId() {
      return typeId;
    }

    @Override
    boolean fieldReadAlwaysAdvances() {
      if (super.fieldReadAlwaysAdvances()
          || Types.isPrimitiveType(typeId)
          || Types.isPrimitiveArray(typeId)) {
        return true;
      }
      switch (typeId) {
        case Types.STRING:
        case Types.DURATION:
        case Types.TIMESTAMP:
        case Types.DATE:
        case Types.DECIMAL:
        case Types.BINARY:
          return true;
        default:
          return false;
      }
    }

    @Override
    public TypeRef<?> toTypeToken(TypeResolver resolver, TypeRef<?> declared) {
      Class<?> cls;
      int internalTypeId = typeId;
      if (declared != null
          && internalTypeId == Types.ENUM
          && (declared.getRawType().isEnum()
              || (ScalaTypes.SCALA_AVAILABLE
                  && ScalaTypes.isScalaEnumType(declared.getRawType())))) {
        return TypeRef.of(
            declared.getRawType(), typeExtMeta(typeId, nullable, trackingRef, declared));
      }
      if (Types.isPrimitiveType(internalTypeId)) {
        if (declared != null) {
          TypeInfo declaredInfo = resolver.getTypeInfo(declared.getRawType(), false);
          if (declaredInfo != null && declaredInfo.getTypeId() == typeId) {
            return TypeRef.of(
                declared.getRawType(), typeExtMeta(typeId, nullable, trackingRef, declared));
          }
        }
        cls = Types.getClassForTypeId(internalTypeId);
        if (declared == null) {
          // For primitive types, ensure we use the correct primitive/boxed form
          // based on the nullable flag, not the declared type
          if (!nullable) {
            // nullable=false means the source was primitive, use primitive type
            cls = TypeUtils.unwrap(cls);
          } else {
            // nullable=true means the source was boxed, use boxed type
            cls = TypeUtils.wrap(cls);
          }
        } else {
          if (TypeUtils.unwrap(declared.getRawType()) == TypeUtils.unwrap(cls)) {
            // we still need correct type, the `read/write` should use `nullable` of `Descriptor`
            // for serialization
            cls = declared.getRawType();
          }
        }
        return TypeRef.of(cls, typeExtMeta(typeId, nullable, trackingRef, declared));
      }
      if (Types.isPrimitiveArray(internalTypeId)) {
        if (declared != null) {
          Class<?> declaredRaw = declared.getRawType();
          if (declaredRaw.isArray()) {
            return TypeRef.of(declaredRaw, typeExtMeta(typeId, nullable, trackingRef, declared));
          }
          Class<?> listClass = getPrimitiveListClass(internalTypeId);
          if (listClass != null && listClass.isAssignableFrom(declaredRaw)) {
            return TypeRef.of(declaredRaw, typeExtMeta(typeId, nullable, trackingRef, declared));
          }
        }
        cls = getPrimitiveArrayClass(internalTypeId);
        if (cls != null) {
          return TypeRef.of(cls, new TypeExtMeta(typeId, nullable, trackingRef));
        }
      }
      if (Types.isUserDefinedType((byte) internalTypeId)) {
        if (declared != null) {
          return TypeRef.of(
              declared.getRawType(), typeExtMeta(typeId, nullable, trackingRef, declared));
        }
        LOG.warn("Class {} not registered, take it as Struct type for deserialization.", typeId);
        boolean isEnum = internalTypeId == Types.ENUM;
        cls = UnknownClass.getUnknowClass(isEnum, 0, resolver.isShareMeta());
        return TypeRef.of(cls, new TypeExtMeta(typeId, nullable, trackingRef));
      }
      if (declared != null) {
        TypeInfo declaredInfo = resolver.getTypeInfo(declared.getRawType(), false);
        if (declaredInfo != null && declaredInfo.getTypeId() == typeId) {
          // Built-in carriers such as Date and Instant share a wire type but need their own
          // serializers to materialize the declared field type.
          return TypeRef.of(
              declared.getRawType(), typeExtMeta(typeId, nullable, trackingRef, declared));
        }
      }
      if (resolver instanceof XtypeResolver) {
        TypeInfo xtypeInfo = ((XtypeResolver) resolver).getXtypeInfo(typeId);
        Preconditions.checkNotNull(xtypeInfo);
        cls = xtypeInfo.getType();
      } else {
        cls = ((ClassResolver) resolver).getRegisteredClassByTypeId(typeId);
      }
      if (cls == null) {
        LOG.warn("Class {} not registered, take it as Struct type for deserialization.", typeId);
        boolean isEnum = internalTypeId == Types.ENUM;
        cls = UnknownClass.getUnknowClass(isEnum, 0, resolver.isShareMeta());
      }
      return TypeRef.of(cls, typeExtMeta(typeId, nullable, trackingRef, declared));
    }

    @Override
    public String getTypeName(TypeResolver resolver, TypeRef<?> typeRef) {
      // Some registered class may not be registered on peer class, we always use
      // registered id to keep consistent order.
      // Note that this is only used for fields sort in native mode.
      // For xlang mode, we always sort fields by type id in
      if (resolver instanceof ClassResolver) {
        ClassResolver classResolver = (ClassResolver) resolver;
        // Peer class may not register this class id, which will introduce inconsistent field order
        if (classResolver.isInternalRegistered(typeId)) {
          return String.valueOf(typeId);
        } else {
          return "Registered";
        }
      }
      return String.valueOf(typeId);
    }

    @Override
    public boolean equals(Object o) {
      if (this == o) {
        return true;
      }
      if (o == null || getClass() != o.getClass()) {
        return false;
      }
      if (!super.equals(o)) {
        return false;
      }
      RegisteredFieldType that = (RegisteredFieldType) o;
      return typeId == that.typeId && userTypeId == that.userTypeId;
    }

    @Override
    public int hashCode() {
      return Objects.hash(super.hashCode(), typeId, userTypeId);
    }

    @Override
    public String toString() {
      return "RegisteredFieldType{"
          + "nullable="
          + nullable()
          + ", trackingRef="
          + trackingRef()
          + ", typeId="
          + typeId
          + ", userTypeId="
          + userTypeId
          + '}';
    }
  }

  private static Class<?> getPrimitiveArrayClass(int typeId) {
    switch (typeId) {
      case Types.BOOL_ARRAY:
        return boolean[].class;
      case Types.INT8_ARRAY:
      case Types.UINT8_ARRAY:
        return byte[].class;
      case Types.INT16_ARRAY:
      case Types.UINT16_ARRAY:
        return short[].class;
      case Types.INT32_ARRAY:
      case Types.UINT32_ARRAY:
        return int[].class;
      case Types.INT64_ARRAY:
      case Types.UINT64_ARRAY:
        return long[].class;
      case Types.FLOAT32_ARRAY:
        return float[].class;
      case Types.FLOAT16_ARRAY:
        return Float16Array.class;
      case Types.BFLOAT16_ARRAY:
        return BFloat16Array.class;
      case Types.FLOAT64_ARRAY:
        return double[].class;
      default:
        return null;
    }
  }

  static Class<?> getPrimitiveListClassForElementType(int typeId) {
    switch (typeId) {
      case Types.BOOL:
        return BoolList.class;
      case Types.INT8:
        return Int8List.class;
      case Types.UINT8:
        return UInt8List.class;
      case Types.INT16:
        return Int16List.class;
      case Types.UINT16:
        return UInt16List.class;
      case Types.INT32:
      case Types.VARINT32:
        return Int32List.class;
      case Types.UINT32:
      case Types.VAR_UINT32:
        return UInt32List.class;
      case Types.INT64:
      case Types.VARINT64:
      case Types.TAGGED_INT64:
        return Int64List.class;
      case Types.UINT64:
      case Types.VAR_UINT64:
      case Types.TAGGED_UINT64:
        return UInt64List.class;
      case Types.FLOAT32:
        return Float32List.class;
      case Types.FLOAT16:
        return Float16List.class;
      case Types.BFLOAT16:
        return BFloat16List.class;
      case Types.FLOAT64:
        return Float64List.class;
      default:
        return null;
    }
  }

  private static Class<?> getPrimitiveListClass(int typeId) {
    switch (typeId) {
      case Types.BOOL_ARRAY:
        return BoolList.class;
      case Types.INT8_ARRAY:
        return Int8List.class;
      case Types.UINT8_ARRAY:
        return UInt8List.class;
      case Types.INT16_ARRAY:
        return Int16List.class;
      case Types.UINT16_ARRAY:
        return UInt16List.class;
      case Types.INT32_ARRAY:
        return Int32List.class;
      case Types.UINT32_ARRAY:
        return UInt32List.class;
      case Types.INT64_ARRAY:
        return Int64List.class;
      case Types.UINT64_ARRAY:
        return UInt64List.class;
      case Types.FLOAT32_ARRAY:
        return Float32List.class;
      case Types.FLOAT16_ARRAY:
        return Float16List.class;
      case Types.BFLOAT16_ARRAY:
        return BFloat16List.class;
      case Types.FLOAT64_ARRAY:
        return Float64List.class;
      default:
        return null;
    }
  }

  /**
   * Class for collection field type, which store collection element type information. Nested
   * collection/map generics example:
   *
   * <pre>{@code
   * new TypeToken<Collection<Map<String, String>>>() {}
   * }</pre>
   */
  public static class CollectionFieldType extends FieldType {
    private final FieldType elementType;

    public CollectionFieldType(
        int typeId, boolean nullable, boolean trackingRef, FieldType elementType) {
      super(typeId, -1, nullable, trackingRef);
      this.elementType = elementType;
    }

    public FieldType getElementType() {
      return elementType;
    }

    @Override
    boolean fieldReadAlwaysAdvances() {
      return true;
    }

    @Override
    public TypeRef<?> toTypeToken(TypeResolver resolver, TypeRef<?> declared) {
      Class<?> declaredClass;
      TypeRef<?> declElementType;
      if (declared == null) {
        declaredClass = null;
        declElementType = null;
      } else {
        declaredClass = declared.getRawType();
        if (declaredClass.isArray()) {
          declElementType = TypeRef.of(declaredClass.getComponentType());
        } else {
          declElementType = TypeUtils.getElementType(declared);
        }
        if (declElementType.hasWildcard()) {
          // handle generic bound
          declElementType = declElementType.resolveAllWildcards();
        }
      }
      TypeRef<?> elementType = this.elementType.toTypeToken(resolver, declElementType);
      if (declared == null) {
        return collectionOf(elementType, TypeExtMeta.of(typeId, nullable, trackingRef));
      }
      if (!declaredClass.isArray()) {
        TypeExtMeta extMeta = typeExtMeta(typeId, nullable, trackingRef, declared);
        if (declElementType.equals(elementType)
            && Objects.equals(declared.getTypeExtMeta(), extMeta)) {
          return declared;
        }
        return TypeRef.ofSemanticTypeArguments(
            declared.getType(), extMeta, java.util.Collections.singletonList(elementType), null);
      }
      // Build array type from element type
      // elementType could be base type (int) or intermediate array (int[])
      // Calculate how many dimensions to add
      int declaredDimensions = getArrayDimensions(declaredClass);
      Class<?> elemRawType = elementType.getRawType();
      int elementDimensions = elemRawType.isArray() ? getArrayDimensions(elemRawType) : 0;
      int dimensionsToAdd = declaredDimensions - elementDimensions;
      TypeRef<?> currentType = elementType;
      for (int i = 0; i < dimensionsToAdd; i++) {
        Class<?> arrayClass = Array.newInstance(currentType.getRawType(), 0).getClass();
        // Apply field metadata (nullable, trackingRef) to outermost array only
        TypeExtMeta meta =
            (i == dimensionsToAdd - 1)
                ? typeExtMeta(typeId, nullable, trackingRef, declared)
                : currentType.getTypeExtMeta();
        currentType = TypeRef.of(arrayClass, meta);
      }
      return currentType;
    }

    @Override
    public boolean equals(Object o) {
      if (this == o) {
        return true;
      }
      if (o == null || getClass() != o.getClass()) {
        return false;
      }
      if (!super.equals(o)) {
        return false;
      }
      CollectionFieldType that = (CollectionFieldType) o;
      return Objects.equals(elementType, that.elementType);
    }

    @Override
    public int hashCode() {
      return Objects.hash(super.hashCode(), elementType);
    }

    @Override
    public String toString() {
      return "CollectionFieldType{"
          + "elementType="
          + elementType
          + ", nullable="
          + nullable()
          + ", trackingRef="
          + trackingRef()
          + '}';
    }
  }

  /**
   * Class for map field type, which store map key/value type information. Nested map generics
   * example:
   *
   * <pre>{@code
   * new TypeToken<Map<List<String>>, String>() {}
   * }</pre>
   */
  public static class MapFieldType extends FieldType {
    private final FieldType keyType;
    private final FieldType valueType;

    public MapFieldType(
        int typeId, boolean nullable, boolean trackingRef, FieldType keyType, FieldType valueType) {
      super(typeId, -1, nullable, trackingRef);
      this.keyType = keyType;
      this.valueType = valueType;
    }

    public FieldType getKeyType() {
      return keyType;
    }

    public FieldType getValueType() {
      return valueType;
    }

    @Override
    boolean fieldReadAlwaysAdvances() {
      return true;
    }

    @Override
    public TypeRef<?> toTypeToken(TypeResolver classResolver, TypeRef<?> declared) {
      TypeRef<?> keyDecl = null;
      TypeRef<?> valueDecl = null;
      if (declared != null) {
        Tuple2<TypeRef<?>, TypeRef<?>> mapKeyValueType = TypeUtils.getMapKeyValueType(declared);
        keyDecl = mapKeyValueType.f0;
        valueDecl = mapKeyValueType.f1;
        if (keyDecl.hasWildcard()) {
          // handle generic bound
          keyDecl = keyDecl.resolveAllWildcards();
        }
        if (valueDecl.hasWildcard()) {
          // handle generic bound
          valueDecl = valueDecl.resolveAllWildcards();
        }
        TypeExtMeta extMeta = typeExtMeta(typeId, nullable, trackingRef, declared);
        TypeRef<?> keyTypeRef = keyType.toTypeToken(classResolver, keyDecl);
        TypeRef<?> valueTypeRef = valueType.toTypeToken(classResolver, valueDecl);
        if (keyDecl.equals(keyTypeRef)
            && valueDecl.equals(valueTypeRef)
            && Objects.equals(declared.getTypeExtMeta(), extMeta)) {
          return declared;
        }
        return TypeRef.ofSemanticTypeArguments(
            declared.getType(), extMeta, java.util.Arrays.asList(keyTypeRef, valueTypeRef), null);
      }
      return mapOf(
          keyType.toTypeToken(classResolver, keyDecl),
          valueType.toTypeToken(classResolver, valueDecl),
          TypeExtMeta.of(typeId, nullable, trackingRef));
    }

    @Override
    public boolean equals(Object o) {
      if (this == o) {
        return true;
      }
      if (o == null || getClass() != o.getClass()) {
        return false;
      }
      if (!super.equals(o)) {
        return false;
      }
      MapFieldType that = (MapFieldType) o;
      return Objects.equals(keyType, that.keyType) && Objects.equals(valueType, that.valueType);
    }

    @Override
    public int hashCode() {
      return Objects.hash(super.hashCode(), keyType, valueType);
    }

    @Override
    public String toString() {
      return "MapFieldType{"
          + "keyType="
          + keyType
          + ", valueType="
          + valueType
          + ", nullable="
          + nullable()
          + ", trackingRef="
          + trackingRef()
          + '}';
    }
  }

  public static class EnumFieldType extends FieldType {
    public EnumFieldType(boolean nullable, int typeId, int userTypeId) {
      super(typeId, userTypeId, nullable, false);
    }

    @Override
    boolean fieldReadAlwaysAdvances() {
      return true;
    }

    @Override
    public TypeRef<?> toTypeToken(TypeResolver classResolver, TypeRef<?> declared) {
      if (declared != null) {
        return TypeRef.of(
            declared.getRawType(), typeExtMeta(Types.ENUM, nullable, false, declared));
      }
      return TypeRef.of(UnknownClass.UnknownEnum.class);
    }

    @Override
    public String getTypeName(TypeResolver resolver, TypeRef<?> typeRef) {
      return "Enum";
    }

    @Override
    public String toString() {
      return "EnumFieldType{"
          + "typeId="
          + typeId
          + ", userTypeId="
          + userTypeId
          + ", nullable="
          + nullable
          + '}';
    }
  }

  public static class ArrayFieldType extends FieldType {
    private final FieldType componentType;
    private final int dimensions;

    public ArrayFieldType(
        int typeId,
        boolean nullable,
        boolean trackingRef,
        FieldType componentType,
        int dimensions) {
      super(typeId, -1, nullable, trackingRef);
      this.componentType = componentType;
      this.dimensions = dimensions;
    }

    @Override
    boolean fieldReadAlwaysAdvances() {
      return true;
    }

    @Override
    public TypeRef<?> toTypeToken(TypeResolver classResolver, TypeRef<?> declared) {
      while (declared != null && declared.isArray()) {
        declared = declared.getComponentType();
      }
      TypeRef<?> componentTypeRef = componentType.toTypeToken(classResolver, declared);
      Class<?> componentRawType = componentTypeRef.getRawType();
      int totalDimensions =
          dimensions + (componentRawType.isArray() ? getArrayDimensions(componentRawType) : 0);
      if (UnknownClass.class.isAssignableFrom(TypeUtils.getComponentIfArray(componentRawType))
          && totalDimensions > 6) {
        throw new InsecureException("Input-derived arrays cannot exceed 6 dimensions.");
      }
      Class<?> arrayType;
      if (classResolver.getConfig().requireClassRegistration() && totalDimensions <= 6) {
        // The component was already resolved from exact trusted state. Derive only the bounded
        // array shape here so a custom registration name is not replaced with Class.getName().
        arrayType = Array.newInstance(componentRawType, new int[dimensions]).getClass();
      } else {
        // Non-strict reads must pass the complete descriptor to TypeChecker. Strict arrays above
        // six dimensions reach loadClass only so an exact array registration can satisfy them.
        arrayType = classResolver.loadClass(arrayClassName(componentRawType, dimensions));
      }
      return TypeRef.of(arrayType, typeExtMeta(typeId, nullable, trackingRef, declared));
    }

    @Override
    public String getTypeName(TypeResolver resolver, TypeRef<?> typeRef) {
      // For native mode, this return same `Array` type to ensure consistent order even some array
      // type
      // is not exist on current deserialization process.
      // For primitive/registered array, it goes to RegisteredFieldType.
      return "Array";
    }

    public int getDimensions() {
      return dimensions;
    }

    public FieldType getComponentType() {
      return componentType;
    }

    @Override
    public boolean equals(Object o) {
      if (this == o) {
        return true;
      }
      if (o == null || getClass() != o.getClass()) {
        return false;
      }
      if (!super.equals(o)) {
        return false;
      }
      ArrayFieldType that = (ArrayFieldType) o;
      return dimensions == that.dimensions && Objects.equals(componentType, that.componentType);
    }

    @Override
    public int hashCode() {
      return Objects.hash(super.hashCode(), componentType, dimensions);
    }

    @Override
    public String toString() {
      return "ArrayFieldType{"
          + "componentType="
          + componentType
          + ", dimensions="
          + dimensions
          + ", nullable="
          + nullable
          + ", trackingRef="
          + trackingRef
          + '}';
    }
  }

  /** Class for field type which isn't registered and not collection/map type too. */
  public static class ObjectFieldType extends FieldType {

    public ObjectFieldType(int typeId, boolean nullable, boolean trackingRef) {
      super(typeId, -1, nullable, trackingRef);
    }

    @Override
    public TypeRef<?> toTypeToken(TypeResolver classResolver, TypeRef<?> declared) {
      // When `declared == null`, this field is absent from the local target (compatible skip) or
      // inside UnknownStruct; bind it to UnknownStruct so compatible skip can safely consume
      // UNBOUND structs without relaxing dynamic `Object` fields (where `declared != null`).
      if (declared != null) {
        return TypeRef.of(
            declared.getType(),
            typeExtMeta(typeId, nullable, trackingRef, declared),
            declared.hasExplicitTypeArguments() ? declared.getTypeArguments() : null,
            declared.isArray() ? declared.getComponentType() : null);
      }
      Class<?> clz = classResolver.isShareMeta() ? UnknownClass.UnknownStruct.class : Object.class;
      return TypeRef.of(clz, typeExtMeta(typeId, nullable, trackingRef, null));
    }

    @Override
    public String getTypeName(TypeResolver resolver, TypeRef<?> typeRef) {
      // When fields not exist on deserializing struct, we can't know its actual field type,
      // sort based on actual type name will incur inconsistent fields order
      return "Object";
    }

    @Override
    public String toString() {
      return "ObjectFieldType{"
          + "typeId="
          + typeId
          + ", nullable="
          + nullable
          + ", trackingRef="
          + trackingRef
          + '}';
    }
  }

  private static TypeExtMeta typeExtMeta(
      int typeId, boolean nullable, boolean trackingRef, TypeRef<?> declared) {
    TypeExtMeta declaredMeta = declared == null ? null : declared.getTypeExtMeta();
    return TypeExtMeta.of(
        typeId,
        nullable,
        trackingRef,
        declaredMeta != null && declaredMeta.nullableWrapper(),
        declaredMeta != null && declaredMeta.covariant());
  }

  /** Class for Union field type. Union types use declared type. */
  public static class UnionFieldType extends FieldType {

    public UnionFieldType(boolean nullable, boolean trackingRef) {
      super(Types.UNION, -1, nullable, trackingRef);
    }

    @Override
    boolean fieldReadAlwaysAdvances() {
      return true;
    }

    @Override
    public TypeRef<?> toTypeToken(TypeResolver classResolver, TypeRef<?> declared) {
      // Union types use the declared field type directly
      if (declared != null) {
        return declared;
      }
      // Fallback to base Union class if no declared type
      return TypeRef.of(
          org.apache.fory.type.union.Union.class, new TypeExtMeta(typeId, nullable, trackingRef));
    }

    @Override
    public String toString() {
      return "UnionFieldType{" + "nullable=" + nullable + ", trackingRef=" + trackingRef + '}';
    }
  }
}
