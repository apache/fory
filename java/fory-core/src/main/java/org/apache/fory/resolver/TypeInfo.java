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

import org.apache.fory.collection.Tuple2;
import org.apache.fory.meta.EncodedMetaString;
import org.apache.fory.meta.Encoders;
import org.apache.fory.meta.TypeDef;
import org.apache.fory.reflect.ReflectionUtils;
import org.apache.fory.serializer.Serializer;
import org.apache.fory.type.Types;
import org.apache.fory.util.function.Functions;

/**
 * This class put together object type related information to reduce array/map loop up when
 * serialization.
 */
public class TypeInfo {
  static final class AdaptedTypeInfo {
    final long headerHash;
    final TypeInfo wireTypeInfo;
    final TypeInfo adaptedTypeInfo;

    AdaptedTypeInfo(long headerHash, TypeInfo wireTypeInfo, TypeInfo adaptedTypeInfo) {
      this.headerHash = headerHash;
      this.wireTypeInfo = wireTypeInfo;
      this.adaptedTypeInfo = adaptedTypeInfo;
    }
  }

  final Class<?> type;
  final EncodedMetaString namespace;
  final EncodedMetaString typeName;
  // Fory type ID for both native and xlang modes.
  // - Types 0-58: Shared internal & user-defined wire type IDs (< Types.BOUND = 64)
  // - Types 69-250: Native-only internal types (VOID_ID, CHAR_ID, etc.)
  final int typeId;
  // User-registered type ID stored as unsigned int. -1 (0xffffffff) means "unset".
  final int userTypeId;
  // Wire identity kind: Types.IDENTITY_UNBOUND (0), IDENTITY_BY_ID (1), or IDENTITY_BY_NAME (2).
  final byte identityKind;
  Serializer<?> serializer;
  TypeDef typeDef;
  // Cached 52-bit schema identity of `typeDef` (`-1L` when `typeDef == null`). Enables a single
  // primitive compare in the L0 fast path without dereferencing `typeDef`.
  long localHeaderHash = -1L;
  boolean needToWriteTypeDef;
  // L2 per-target adapted layout cache (primitive long linear array, bounded by
  // maxSchemaVersionsPerType). Remains null on the same-schema hot path.
  AdaptedTypeInfo[] adaptedByHash;

  TypeInfo(
      Class<?> type,
      EncodedMetaString namespace,
      EncodedMetaString typeName,
      Serializer<?> serializer,
      int typeId,
      int userTypeId) {
    this(
        type,
        namespace,
        typeName,
        serializer,
        typeId,
        userTypeId,
        inferIdentityKind(typeId, userTypeId, typeName));
  }

  TypeInfo(
      Class<?> type,
      EncodedMetaString namespace,
      EncodedMetaString typeName,
      Serializer<?> serializer,
      int typeId,
      int userTypeId,
      byte identityKind) {
    this.type = type;
    this.namespace = namespace;
    this.typeName = typeName;
    this.typeId = typeId;
    this.userTypeId = userTypeId;
    this.identityKind = identityKind;
    this.serializer = serializer;
  }

  /**
   * Creates a TypeInfo for deserialization with a TypeDef. Used when reading class meta from stream
   * where the TypeDef specifies the field layout.
   *
   * @param type the class
   * @param typeDef the class definition from stream
   */
  public TypeInfo(Class<?> type, TypeDef typeDef) {
    this.type = type;
    this.typeDef = typeDef;
    this.localHeaderHash = typeDef == null ? -1L : TypeDef.headerHash(typeDef.getId());
    this.namespace = null;
    this.typeName = null;
    this.serializer = null;
    this.typeId = typeDef == null ? Types.UNKNOWN : typeDef.getClassSpec().typeId;
    this.userTypeId =
        typeDef == null ? Types.INVALID_USER_TYPE_ID : typeDef.getClassSpec().userTypeId;
    this.identityKind =
        typeDef == null ? Types.IDENTITY_UNBOUND : typeDef.getClassSpec().identityKind;
  }

  TypeInfo(
      TypeResolver classResolver,
      Class<?> type,
      Serializer<?> serializer,
      int typeId,
      int userTypeId) {
    this(
        classResolver,
        type,
        serializer,
        typeId,
        userTypeId,
        inferIdentityKind(typeId, userTypeId, null));
  }

  TypeInfo(
      TypeResolver classResolver,
      Class<?> type,
      Serializer<?> serializer,
      int typeId,
      int userTypeId,
      byte identityKind) {
    this.type = type;
    this.serializer = serializer;
    needToWriteTypeDef = serializer != null && classResolver.needToWriteTypeDef(serializer);
    boolean needsNameMetaString =
        identityKind == Types.IDENTITY_BY_NAME || typeId == ClassResolver.REPLACE_STUB_ID;
    if (type != null && needsNameMetaString) {
      Tuple2<String, String> tuple2 = Encoders.encodePkgAndClass(type);
      this.namespace = classResolver.sharedRegistry.getPackageEncodedMetaString(tuple2.f0);
      this.typeName = classResolver.sharedRegistry.getTypeNameEncodedMetaString(tuple2.f1);
    } else {
      this.namespace = null;
      this.typeName = null;
    }
    if (type != null) {
      boolean isLambda = Functions.isLambda(type);
      boolean isProxy = typeId != ClassResolver.REPLACE_STUB_ID && ReflectionUtils.isJdkProxy(type);
      if (isLambda) {
        typeId = ClassResolver.LAMBDA_STUB_ID;
        identityKind = Types.IDENTITY_BY_ID;
      }
      if (isProxy) {
        typeId = ClassResolver.JDK_PROXY_STUB_ID;
        identityKind = Types.IDENTITY_BY_ID;
      }
    }
    this.typeId = typeId;
    this.userTypeId = userTypeId;
    this.identityKind = identityKind;
  }

  private static byte inferIdentityKind(int typeId, int userTypeId, EncodedMetaString typeName) {
    if (userTypeId != Types.INVALID_USER_TYPE_ID) {
      return Types.IDENTITY_BY_ID;
    }
    if (Types.isUnboundType(typeId)) {
      return Types.IDENTITY_UNBOUND;
    }
    if (Types.isNamedType(typeId)) {
      return Types.IDENTITY_BY_NAME;
    }
    if (typeId == Types.COMPATIBLE_STRUCT) {
      return typeName != null ? Types.IDENTITY_BY_NAME : Types.IDENTITY_UNBOUND;
    }
    return Types.IDENTITY_BY_ID;
  }

  public TypeInfo copy(int typeId) {
    if (typeId == this.typeId) {
      return this;
    }
    return new TypeInfo(type, namespace, typeName, serializer, typeId, userTypeId, identityKind);
  }

  public TypeInfo copy(int typeId, int userTypeId) {
    byte nextIdentityKind =
        userTypeId != Types.INVALID_USER_TYPE_ID
            ? Types.IDENTITY_BY_ID
            : (Types.isUnboundType(typeId)
                ? Types.IDENTITY_UNBOUND
                : (Types.isNamedType(typeId) ? Types.IDENTITY_BY_NAME : identityKind));
    if (typeId == this.typeId
        && userTypeId == this.userTypeId
        && nextIdentityKind == this.identityKind) {
      return this;
    }
    return new TypeInfo(
        type, namespace, typeName, serializer, typeId, userTypeId, nextIdentityKind);
  }

  public TypeInfo copy(int typeId, int userTypeId, byte identityKind) {
    if (typeId == this.typeId
        && userTypeId == this.userTypeId
        && identityKind == this.identityKind) {
      return this;
    }
    return new TypeInfo(type, namespace, typeName, serializer, typeId, userTypeId, identityKind);
  }

  public Class<?> getType() {
    return type;
  }

  public TypeDef getTypeDef() {
    return typeDef;
  }

  void setTypeDef(TypeDef typeDef) {
    this.typeDef = typeDef;
    this.localHeaderHash = typeDef == null ? -1L : TypeDef.headerHash(typeDef.getId());
  }

  /** Returns the fory type ID for this class. */
  public int getTypeId() {
    return typeId;
  }

  public int getUserTypeId() {
    return userTypeId;
  }

  public byte getIdentityKind() {
    return identityKind;
  }

  public boolean isUnbound() {
    return identityKind == Types.IDENTITY_UNBOUND;
  }

  public boolean isRegisteredById() {
    return identityKind == Types.IDENTITY_BY_ID;
  }

  public boolean isNamed() {
    return identityKind == Types.IDENTITY_BY_NAME;
  }

  @SuppressWarnings("unchecked")
  public <T> Serializer<T> getSerializer() {
    return (Serializer<T>) serializer;
  }

  public void setSerializer(Serializer<?> serializer) {
    this.serializer = serializer;
  }

  void setSerializer(TypeResolver resolver, Serializer<?> serializer) {
    this.serializer = serializer;
    needToWriteTypeDef = serializer != null && resolver.needToWriteTypeDef(serializer);
  }

  public String decodeNamespace() {
    return namespace.decode(PACKAGE_DECODER);
  }

  public String decodeTypeName() {
    return typeName.decode(TYPE_NAME_DECODER);
  }

  @Override
  public String toString() {
    return "TypeInfo{"
        + "cls="
        + type
        + ", serializer="
        + serializer
        + ", typeId="
        + typeId
        + ", userTypeId="
        + userTypeId
        + '}';
  }
}
