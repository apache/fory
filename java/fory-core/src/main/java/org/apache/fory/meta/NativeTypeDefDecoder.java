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

import static org.apache.fory.meta.Encoders.fieldNameEncodings;
import static org.apache.fory.meta.Encoders.pkgEncodings;
import static org.apache.fory.meta.Encoders.typeNameEncodings;
import static org.apache.fory.meta.NativeTypeDefEncoder.BIG_NAME_THRESHOLD;
import static org.apache.fory.meta.NativeTypeDefEncoder.NUM_CLASS_THRESHOLD;
import static org.apache.fory.meta.TypeDef.COMPRESS_META_FLAG;
import static org.apache.fory.meta.TypeDef.META_SIZE_MASKS;

import java.util.ArrayList;
import java.util.HashSet;
import java.util.List;
import java.util.Set;
import org.apache.fory.annotation.ForyField;
import org.apache.fory.collection.Tuple2;
import org.apache.fory.exception.DeserializationException;
import org.apache.fory.memory.MemoryBuffer;
import org.apache.fory.meta.FieldTypes.FieldType;
import org.apache.fory.meta.MetaString.Encoding;
import org.apache.fory.resolver.ClassResolver;
import org.apache.fory.resolver.TypeResolver;
import org.apache.fory.serializer.UnknownClass;
import org.apache.fory.type.Types;
import org.apache.fory.util.Preconditions;

/**
 * An decoder which decode binary into {@link TypeDef}. See spec documentation:
 * docs/specification/java_serialization_spec.md <a
 * href="https://fory.apache.org/docs/specification/fory_java_serialization_spec">...</a>
 */
class NativeTypeDefDecoder {
  static Tuple2<byte[], byte[]> decodeTypeDefBuf(
      MemoryBuffer inputBuffer, TypeResolver resolver, long id) {
    if ((id & TypeDef.RESERVED_META_FLAGS) != 0) {
      throw new DeserializationException("Invalid TypeDef global header");
    }
    MemoryBuffer encoded = MemoryBuffer.newHeapBuffer(64);
    encoded.writeInt64(id);
    int size = (int) (id & META_SIZE_MASKS);
    if (size == META_SIZE_MASKS) {
      int moreSize = inputBuffer.readVarUInt32Small14();
      if (moreSize < 0 || moreSize > Integer.MAX_VALUE - size) {
        throw new DeserializationException("Invalid TypeDef metadata size " + moreSize);
      }
      encoded.writeVarUInt32(moreSize);
      size += moreSize;
    }
    checkTypeMetaBodySize(size, resolver.getConfig().maxTypeMetaBytes());
    // Keep this as the first body materialization: readBytes checks readable
    // bytes before allocating/copying. The size limit above is not proof that
    // the declared bytes exist in the input.
    byte[] encodedTypeDef = inputBuffer.readBytes(size);
    encoded.writeBytes(encodedTypeDef);
    if ((id & COMPRESS_META_FLAG) != 0) {
      encodedTypeDef =
          resolver
              .getConfig()
              .getMetaCompressor()
              .decompress(encodedTypeDef, 0, size, resolver.getConfig().maxTypeMetaBytes());
    }
    return Tuple2.of(encodedTypeDef, encoded.getBytes(0, encoded.writerIndex()));
  }

  static void checkTypeMetaBodySize(int size, int maxTypeMetaBytes) {
    if (size > maxTypeMetaBytes) {
      throw new DeserializationException(
          "Type metadata body size "
              + size
              + " exceeds maxTypeMetaBytes "
              + maxTypeMetaBytes
              + ". The data may be malicious. If the data is not malicious, please increase "
              + "maxTypeMetaBytes.");
    }
  }

  static void checkTypeMetaFieldCount(long fieldCount, int maxTypeFields) {
    if (fieldCount > maxTypeFields) {
      throw new DeserializationException(
          "Type metadata field count "
              + fieldCount
              + " exceeds maxTypeFields "
              + maxTypeFields
              + ". The data may be malicious. If the data is not malicious, please increase "
              + "maxTypeFields.");
    }
  }

  public static TypeDef decodeTypeDef(ClassResolver resolver, MemoryBuffer buffer, long id) {
    return decodeTypeDef(resolver, buffer, id, true);
  }

  static TypeDef decodeTypeDef(
      ClassResolver resolver, MemoryBuffer buffer, long id, boolean resolveRootClass) {
    Tuple2<byte[], byte[]> decoded = decodeTypeDefBuf(buffer, resolver, id);
    MemoryBuffer typeDefBuf = MemoryBuffer.fromByteArray(decoded.f0);
    int bodyHeader = typeDefBuf.readByte() & 0xff;
    int rootTypeId = nativeTypeId(bodyHeader >>> 4);
    int numClasses = bodyHeader & NUM_CLASS_THRESHOLD;
    if (numClasses == NUM_CLASS_THRESHOLD) {
      int extraClasses = typeDefBuf.readVarUInt32Small7();
      if (extraClasses < 0 || extraClasses > Integer.MAX_VALUE - NUM_CLASS_THRESHOLD - 1) {
        throw new DeserializationException("Invalid TypeDef class count");
      }
      numClasses += extraClasses;
    }
    numClasses += 1;
    String className;
    List<FieldInfo> classFields = new ArrayList<>();
    ClassSpec classSpec = null;
    Class<?> rootClass = null;
    byte rootIdentityKind = Types.IDENTITY_UNBOUND;
    int maxTypeFields = resolver.getConfig().maxTypeFields();
    long totalFields = 0;
    for (int i = 0; i < numClasses; i++) {
      // Fory 2.0 layer header: (num_fields << 2) | identity_kind (00=UNBOUND, 01=BY_ID, 10=BY_NAME)
      int currentClassHeader = typeDefBuf.readVarUInt32Small7();
      if (currentClassHeader < 0) {
        throw new DeserializationException("Invalid TypeDef field count");
      }
      int identityKindInt = currentClassHeader & 0b11;
      if (identityKindInt == 3) {
        throw new DeserializationException("Invalid TypeDef layer identity kind 3");
      }
      byte identityKind = (byte) identityKindInt;
      int numFields = currentClassHeader >>> 2;
      totalFields += numFields;
      checkTypeMetaFieldCount(totalFields, maxTypeFields);
      Class<?> currentClass = null;
      if (identityKind == Types.IDENTITY_UNBOUND) {
        className = TypeDef.UNBOUND_LAYER_PREFIX + i;
        if (i == numClasses - 1) {
          classSpec =
              new ClassSpec(
                  className,
                  Types.isEnumType(rootTypeId),
                  false,
                  0,
                  rootTypeId,
                  Types.INVALID_USER_TYPE_ID,
                  Types.IDENTITY_UNBOUND);
          classSpec.type = UnknownClass.UnknownStruct.class;
        }
      } else if (identityKind == Types.IDENTITY_BY_ID) {
        int typeId = typeDefBuf.readUInt8();
        int userTypeId = Types.INVALID_USER_TYPE_ID;
        if (Types.isUserTypeRegisteredById(typeId)) {
          userTypeId = typeDefBuf.readVarUInt32();
        }
        Class<?> cls = resolver.getRegisteredClassByTypeId(typeId, userTypeId);
        if (cls == null) {
          classSpec =
              new ClassSpec(
                  UnknownClass.UnknownStruct.class,
                  i == numClasses - 1 ? rootTypeId : typeId,
                  userTypeId,
                  Types.IDENTITY_BY_ID);
          className = classSpec.entireClassName;
        } else {
          className = cls.getName();
          classSpec =
              new ClassSpec(
                  cls, i == numClasses - 1 ? rootTypeId : typeId, userTypeId, Types.IDENTITY_BY_ID);
          currentClass = cls;
        }
      } else {
        String pkg = readPkgName(typeDefBuf);
        String typeName = readTypeName(typeDefBuf);
        ClassSpec decodedSpec = Encoders.decodePkgAndClass(pkg, typeName);
        className = decodedSpec.entireClassName;
        if (i == numClasses - 1 && !resolveRootClass) {
          classSpec =
              new ClassSpec(
                  className,
                  decodedSpec.isEnum,
                  decodedSpec.isArray,
                  decodedSpec.dimension,
                  rootTypeId,
                  Types.INVALID_USER_TYPE_ID,
                  Types.IDENTITY_BY_NAME);
        } else if (resolver.isRegisteredByName(className)) {
          Class<?> cls = resolver.getRegisteredClass(className);
          className = cls.getName();
          int typeId = i == numClasses - 1 ? rootTypeId : resolver.getTypeIdForTypeDef(cls);
          classSpec =
              new ClassSpec(
                  cls, typeId, resolver.getUserTypeIdForTypeDef(cls), Types.IDENTITY_BY_NAME);
          currentClass = cls;
        } else if (i == numClasses - 1) {
          // Only the root layer represents a dynamic object type. Non-root layers only label field
          // ownership, so compatible matching uses their wire names without loading those classes.
          // `loadClassForMeta` keeps name-level checks before Class.forName; do not replace this
          // metadata path with direct class loading from the remote TypeDef name.
          Class<?> cls =
              resolver.loadClassForMeta(
                  decodedSpec.entireClassName, decodedSpec.isEnum, decodedSpec.dimension);
          if (UnknownClass.isUnknowClass(cls)) {
            int decodedTypeId;
            if (decodedSpec.isEnum) {
              decodedTypeId = Types.NAMED_ENUM;
            } else {
              decodedTypeId =
                  resolver.isCompatible() ? Types.COMPATIBLE_STRUCT : Types.NAMED_STRUCT;
            }
            int typeId = i == numClasses - 1 ? rootTypeId : decodedTypeId;
            classSpec =
                new ClassSpec(
                    decodedSpec.entireClassName,
                    decodedSpec.isEnum,
                    decodedSpec.isArray,
                    decodedSpec.dimension,
                    typeId,
                    Types.INVALID_USER_TYPE_ID,
                    Types.IDENTITY_BY_NAME);
            classSpec.type = cls;
            className = classSpec.entireClassName;
          } else {
            int typeId = i == numClasses - 1 ? rootTypeId : resolver.getTypeIdForTypeDef(cls);
            classSpec =
                new ClassSpec(
                    cls, typeId, resolver.getUserTypeIdForTypeDef(cls), Types.IDENTITY_BY_NAME);
            className = classSpec.entireClassName;
            currentClass = cls;
          }
        }
      }
      if (i == numClasses - 1) {
        rootClass = resolveRootClass ? currentClass : null;
        rootIdentityKind = identityKind;
      }
      List<FieldInfo> fieldInfos = readFieldsInfo(typeDefBuf, resolver, className, numFields);
      classFields.addAll(fieldInfos);
    }
    validateTagIds(classFields);
    Preconditions.checkNotNull(classSpec);
    boolean hasFieldMetadata = !classFields.isEmpty();
    // Native TypeDef can carry class-layer fields even when the root wire type is an enum,
    // map, or other non-struct wrapper. Validate the resolved root class kind instead.
    if (rootClass != null) {
      if (!hasFieldMetadata && Types.isExtType(rootTypeId)) {
        // Extension roots need their actual serializer: a metadata-only TypeInfo may still have
        // a provisional struct kind. Resolve and retain it through the normal owner here, not
        // while building field metadata, which can recurse into serializer construction.
        resolver.getTypeInfo(rootClass);
      }
      int expectedRootTypeId = resolver.getTypeDefRootTypeId(rootClass, hasFieldMetadata);
      if (!isCompatibleRootKind(
          expectedRootTypeId, rootTypeId, rootIdentityKind == Types.IDENTITY_BY_NAME)) {
        throw new DeserializationException(
            "TypeDef root kind does not match the decoded class: class="
                + rootClass.getName()
                + ", expected="
                + expectedRootTypeId
                + ", actual="
                + rootTypeId
                + ", identityKind="
                + rootIdentityKind);
      }
    }
    if (typeDefBuf.remaining() != 0) {
      throw new DeserializationException("Invalid TypeDef metadata size");
    }
    validateParsedTypeDefHash(id, decoded.f1);
    return new TypeDef(classSpec, classFields, id, decoded.f1);
  }

  private static boolean isCompatibleRootKind(
      int expectedTypeId, int actualTypeId, boolean allowIdentityDifference) {
    if (expectedTypeId == actualTypeId) {
      return true;
    }
    if (allowIdentityDifference) {
      return Types.stripUserIdentity(expectedTypeId) == Types.stripUserIdentity(actualTypeId)
          || (Types.isStructType(expectedTypeId) && Types.isStructType(actualTypeId));
    }
    return isStructCompatibilityVariant(expectedTypeId, actualTypeId);
  }

  private static boolean isStructCompatibilityVariant(int expectedTypeId, int actualTypeId) {
    return (expectedTypeId == Types.TYPED_STRUCT || expectedTypeId == Types.COMPATIBLE_STRUCT)
        && (actualTypeId == Types.TYPED_STRUCT || actualTypeId == Types.COMPATIBLE_STRUCT);
  }

  static int nativeTypeId(int kindCode) {
    switch (kindCode) {
      case 0:
        return Types.STRUCT;
      case 1:
        return Types.TYPED_STRUCT;
      case 2:
        return Types.NAMED_STRUCT;
      case 3:
        return Types.COMPATIBLE_STRUCT;
      case 4:
        return Types.ENUM;
      case 5:
        return Types.TYPED_ENUM;
      case 6:
        return Types.NAMED_ENUM;
      case 7:
        return Types.EXT;
      case 8:
        return Types.TYPED_EXT;
      case 9:
        return Types.NAMED_EXT;
      case 10:
        return Types.UNION;
      case 11:
        return Types.TYPED_UNION;
      case 12:
        return Types.NAMED_UNION;
      default:
        throw new DeserializationException("Unsupported TypeDef kind code " + kindCode);
    }
  }

  static void validateParsedTypeDefHash(long id, byte[] encoded) {
    int size = (int) (id & META_SIZE_MASKS);
    int bodyOffset = Long.BYTES;
    if (size == META_SIZE_MASKS) {
      MemoryBuffer encodedBuffer = MemoryBuffer.fromByteArray(encoded);
      encodedBuffer.readerIndex(Long.BYTES);
      int moreSize = encodedBuffer.readVarUInt32Small14();
      size += moreSize;
      bodyOffset = encodedBuffer.readerIndex();
    }
    if (encoded.length - bodyOffset != size) {
      throw new DeserializationException("Invalid TypeDef encoded size");
    }
    long hashMask = -1L << (Long.SIZE - TypeDef.NUM_HASH_BITS);
    long expectedHeaderHash =
        NativeTypeDefEncoder.computeTypeDefHashBits(encoded, bodyOffset, size, id & ~hashMask);
    long actualHeaderHash = id & hashMask;
    if (expectedHeaderHash != actualHeaderHash) {
      throw new DeserializationException("Invalid TypeDef metadata hash");
    }
  }

  private static List<FieldInfo> readFieldsInfo(
      MemoryBuffer buffer, ClassResolver resolver, String className, int numFields) {
    List<FieldInfo> fieldInfos = new ArrayList<>();
    for (int i = 0; i < numFields; i++) {
      int header = buffer.readByte() & 0xff;
      //  `3 bits size + 2 bits field name encoding + nullability flag + ref tracking flag`
      int encodingFlags = (header >>> 2) & 0b11;
      boolean useTagID = encodingFlags == 3;
      int inlineSize = header >>> 4;
      long size = inlineSize;
      int tagId = useTagID ? inlineSize : -1;
      if (inlineSize == 7) {
        int extendedSize = buffer.readVarUInt32Small7();
        if (useTagID) {
          if (Integer.compareUnsigned(extendedSize, ForyField.MAX_ID - inlineSize) > 0) {
            throw new DeserializationException("TypeDef field tag ID out of range");
          }
          tagId += extendedSize;
        } else {
          size += Integer.toUnsignedLong(extendedSize);
        }
      }
      if (!useTagID) {
        size += 1;
        if (size > Integer.MAX_VALUE) {
          throw new DeserializationException("Invalid TypeDef field name size");
        }
      }

      // Read field name or tag ID
      String fieldName;
      if (useTagID) {
        // Use placeholder field name since tag ID is used for identification
        fieldName = "$tag" + tagId;
      } else {
        Encoding encoding = fieldNameEncodings[encodingFlags];
        fieldName = Encoders.FIELD_NAME_DECODER.decode(buffer.readBytes((int) size), encoding);
      }

      boolean nullable = (header & 0b010) != 0;
      boolean trackingRef = (header & 0b001) != 0;
      int kindHeader = buffer.readUInt8();
      int kind = kindHeader >>> 2;
      FieldType fieldType =
          FieldTypes.FieldType.read(buffer, resolver, nullable, trackingRef, kind);

      if (useTagID) {
        fieldInfos.add(new FieldInfo(className, fieldName, fieldType, tagId));
      } else {
        fieldInfos.add(new FieldInfo(className, fieldName, fieldType));
      }
    }
    return fieldInfos;
  }

  private static void validateTagIds(List<FieldInfo> fields) {
    Set<Integer> tagIds = null;
    for (FieldInfo field : fields) {
      if (field.hasFieldId()) {
        if (tagIds == null) {
          tagIds = new HashSet<>();
        }
        if (!tagIds.add(field.getFieldId())) {
          throw new DeserializationException(
              "Duplicate TypeDef field tag ID " + field.getFieldId());
        }
      }
    }
  }

  static String readPkgName(MemoryBuffer buffer) {
    // - Package name encoding(omitted when class is registered):
    //    - encoding algorithm: `UTF_8/ALL_TO_LOWER_SPECIAL/LOWER_UPPER_DIGIT_SPECIAL`
    //    - Header: `6 bits size | 2 bits encoding flags`.
    //      The `6 bits size: 0~63`  will be used to indicate size `0~63`,
    //      the value `63` the size need more byte to read, the encoding will encode `size - 63` as
    // a varint next.
    return readName(Encoders.PACKAGE_DECODER, buffer, pkgEncodings, "namespace");
  }

  static String readTypeName(MemoryBuffer buffer) {
    // - Class name encoding(omitted when class is registered):
    //     - encoding algorithm:
    // `UTF_8/LOWER_UPPER_DIGIT_SPECIAL/FIRST_TO_LOWER_SPECIAL/ALL_TO_LOWER_SPECIAL`
    //     - header: `6 bits size | 2 bits encoding flags`.
    //      The `6 bits size: 0~63`  will be used to indicate size `0~63`,
    //       the value `63` the size need more byte to read, the encoding will encode `size - 63` as
    // a varint next.
    return readName(Encoders.TYPE_NAME_DECODER, buffer, typeNameEncodings, "type name");
  }

  private static String readName(
      MetaStringDecoder decoder, MemoryBuffer buffer, Encoding[] encodings, String nameKind) {
    int header = buffer.readByte() & 0xff;
    int encodingFlags = header & 0b11;
    if (encodingFlags >= encodings.length) {
      throw new DeserializationException(
          "Invalid TypeDef " + nameKind + " encoding " + encodingFlags);
    }
    Encoding encoding = encodings[encodingFlags];
    int size = header >> 2;
    if (size == BIG_NAME_THRESHOLD) {
      int extendedSize = buffer.readVarUInt32Small7();
      if (extendedSize < 0 || extendedSize > Integer.MAX_VALUE - BIG_NAME_THRESHOLD) {
        throw new DeserializationException("Invalid TypeDef " + nameKind + " size");
      }
      size = extendedSize + BIG_NAME_THRESHOLD;
    }
    return decoder.decode(buffer.readBytes(size), encoding);
  }
}
