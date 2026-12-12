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

package org.apache.fory.type;

import java.lang.annotation.Annotation;
import java.lang.reflect.Field;
import org.apache.fory.config.Int64Encoding;
import org.apache.fory.meta.TypeExtMeta;
import org.apache.fory.reflect.TypeRef;
import org.apache.fory.resolver.ClassResolver;
import org.apache.fory.resolver.TypeInfo;
import org.apache.fory.resolver.TypeResolver;
import org.apache.fory.util.Preconditions;

public class Types {

  /** Unknown/polymorphic type marker. */
  public static final int UNKNOWN = 0;

  /** bool: a boolean value (true or false). */
  public static final int BOOL = 1;

  /** int8: an 8-bit signed integer. */
  public static final int INT8 = 2;

  /** int16: a 16-bit signed integer. */
  public static final int INT16 = 3;

  /** int32: a 32-bit signed integer. */
  public static final int INT32 = 4;

  /** A 32-bit signed integer using variable-length encoding. */
  public static final int VARINT32 = 5;

  /** int64: a 64-bit signed integer. */
  public static final int INT64 = 6;

  /** A 64-bit signed integer using variable-length encoding. */
  public static final int VARINT64 = 7;

  /** A 64-bit signed integer using tagged encoding. */
  public static final int TAGGED_INT64 = 8;

  /** uint8: an 8-bit unsigned integer. */
  public static final int UINT8 = 9;

  /** uint16: a 16-bit unsigned integer. */
  public static final int UINT16 = 10;

  /** uint32: a 32-bit unsigned integer. */
  public static final int UINT32 = 11;

  /** A 32-bit unsigned integer using variable-length encoding. */
  public static final int VAR_UINT32 = 12;

  /** uint64: a 64-bit unsigned integer. */
  public static final int UINT64 = 13;

  /** A 64-bit unsigned integer using variable-length encoding. */
  public static final int VAR_UINT64 = 14;

  /** A 64-bit unsigned integer using tagged encoding. */
  public static final int TAGGED_UINT64 = 15;

  /** float8: an 8-bit floating point number. */
  public static final int FLOAT8 = 16;

  /** float16: a 16-bit floating point number. */
  public static final int FLOAT16 = 17;

  /** BFloat16: a 16-bit brain floating point number. */
  public static final int BFLOAT16 = 18;

  /** float32: a 32-bit floating point number. */
  public static final int FLOAT32 = 19;

  /** float64: a 64-bit floating point number including NaN and Infinity. */
  public static final int FLOAT64 = 20;

  /** string: a text string encoded using Latin1/UTF16/UTF-8 encoding. */
  public static final int STRING = 21;

  /** A sequence of objects. */
  public static final int LIST = 22;

  /** An unordered set of unique elements. */
  public static final int SET = 23;

  /**
   * A map of key-value pairs. Mutable types such as `list/map/set/array/tensor/arrow` are not
   * allowed as key of map.
   */
  public static final int MAP = 24;

  /** enum: an unbound enum whose schema identity is supplied by the static target. */
  public static final int ENUM = 25;

  /** typed_enum: an enum registered by numeric user type ID. */
  public static final int TYPED_ENUM = 26;

  /** named_enum: an enum registered by namespace and type name. */
  public static final int NAMED_ENUM = 27;

  /** struct: an unbound non-evolving struct whose schema identity comes from the static target. */
  public static final int STRUCT = 28;

  /** typed_struct: a non-evolving struct registered by numeric user type ID. */
  public static final int TYPED_STRUCT = 29;

  /** named_struct: a non-evolving struct registered by namespace and type name. */
  public static final int NAMED_STRUCT = 30;

  /**
   * compatible_struct: an evolving struct whose wire identity (UNBOUND, BY_ID, or BY_NAME) is
   * encoded in its shared TypeDef header.
   */
  public static final int COMPATIBLE_STRUCT = 31;

  /** ext: an unbound custom-serializer type whose serializer is bound by the static target. */
  public static final int EXT = 32;

  /** typed_ext: a custom-serializer type registered by numeric user type ID. */
  public static final int TYPED_EXT = 33;

  /** named_ext: a custom-serializer type registered by namespace and type name. */
  public static final int NAMED_EXT = 34;

  /** union: an unbound tagged union value whose schema identity is not embedded. */
  public static final int UNION = 35;

  /** typed_union: a union value with embedded numeric union type ID. */
  public static final int TYPED_UNION = 36;

  /** named_union: a union value with embedded union type name/TypeDef. */
  public static final int NAMED_UNION = 37;

  /** Represents an empty/unit value with no data (e.g., for empty union alternatives). */
  public static final int NONE = 38;

  /**
   * An absolute length of time, independent of any calendar/timezone, as a count of nanoseconds.
   */
  public static final int DURATION = 39;

  /**
   * A point in time, independent of any calendar/timezone, as a count of nanoseconds. The count is
   * relative to an epoch at UTC midnight on January 1, 1970.
   */
  public static final int TIMESTAMP = 40;

  /**
   * A naive date without timezone. The count is days relative to an epoch at UTC midnight on Jan 1,
   * 1970.
   */
  public static final int DATE = 41;

  /** Exact decimal value represented as an integer value in two's complement. */
  public static final int DECIMAL = 42;

  /** A variable-length array of bytes. */
  public static final int BINARY = 43;

  /**
   * A multidimensional array where every sub-array can have different sizes but all have the same
   * type. Only numeric components allowed. Other arrays will be taken as List. The implementation
   * should support interoperability between array and list.
   */
  public static final int ARRAY = 44;

  /** One dimensional bool array. */
  public static final int BOOL_ARRAY = 45;

  /** One dimensional int8 array. */
  public static final int INT8_ARRAY = 46;

  /** One dimensional int16 array. */
  public static final int INT16_ARRAY = 47;

  /** One dimensional int32 array. */
  public static final int INT32_ARRAY = 48;

  /** One dimensional int64 array. */
  public static final int INT64_ARRAY = 49;

  /** One dimensional uint8 array. */
  public static final int UINT8_ARRAY = 50;

  /** One dimensional uint16 array. */
  public static final int UINT16_ARRAY = 51;

  /** One dimensional uint32 array. */
  public static final int UINT32_ARRAY = 52;

  /** One dimensional uint64 array. */
  public static final int UINT64_ARRAY = 53;

  /** One dimensional float8 array. */
  public static final int FLOAT8_ARRAY = 54;

  /** One dimensional float16 array. */
  public static final int FLOAT16_ARRAY = 55;

  /** One dimensional BFloat16 array. */
  public static final int BFLOAT16_ARRAY = 56;

  /** One dimensional float32 array. */
  public static final int FLOAT32_ARRAY = 57;

  /** One dimensional float64 array. */
  public static final int FLOAT64_ARRAY = 58;

  /** Bound value for range checks (types with id &gt;= BOUND are not internal types). */
  public static final int BOUND = 64;

  public static final int INVALID_USER_TYPE_ID = -1;

  /** 2-bit wire identity kinds used in Fory 2.0 TypeDef headers and TypeInfo ownership. */
  public static final byte IDENTITY_UNBOUND = 0;

  public static final byte IDENTITY_BY_ID = 1;
  public static final byte IDENTITY_BY_NAME = 2;

  // Helper methods
  public static boolean isNamedType(int value) {
    switch (value) {
      case NAMED_STRUCT:
      case NAMED_ENUM:
      case NAMED_EXT:
      case NAMED_UNION:
        return true;
      default:
        return false;
    }
  }

  /** Return true if type is a non-evolving unbound user type with no wire identity bytes. */
  public static boolean isUnboundType(int typeId) {
    switch (typeId) {
      case ENUM:
      case STRUCT:
      case EXT:
      case UNION:
        return true;
      default:
        return false;
    }
  }

  /** Return true if type is a non-evolving user type followed by inline varuint32 userTypeId. */
  public static boolean isTypedUserType(int typeId) {
    switch (typeId) {
      case TYPED_ENUM:
      case TYPED_STRUCT:
      case TYPED_EXT:
      case TYPED_UNION:
        return true;
      default:
        return false;
    }
  }

  /** Return true if type carries a numeric user type ID when encoded with BY_ID identity. */
  public static boolean isUserTypeRegisteredById(int typeId) {
    switch (typeId) {
      case TYPED_ENUM:
      case TYPED_STRUCT:
      case COMPATIBLE_STRUCT:
      case TYPED_EXT:
      case TYPED_UNION:
        return true;
      default:
        return false;
    }
  }

  /** Strip user registration identity (BY_ID/BY_NAME) to canonical field-schema category. */
  public static int stripUserIdentity(int typeId) {
    switch (typeId) {
      case TYPED_ENUM:
      case NAMED_ENUM:
        return ENUM;
      case TYPED_STRUCT:
      case NAMED_STRUCT:
        return STRUCT;
      case TYPED_EXT:
      case NAMED_EXT:
        return EXT;
      case TYPED_UNION:
      case NAMED_UNION:
        return UNION;
      default:
        return typeId;
    }
  }

  public static boolean isStructType(int value) {
    return value == STRUCT
        || value == TYPED_STRUCT
        || value == NAMED_STRUCT
        || value == COMPATIBLE_STRUCT;
  }

  public static boolean isExtType(int value) {
    assert value < 0xff;
    return value == EXT || value == TYPED_EXT || value == NAMED_EXT;
  }

  public static boolean isEnumType(int value) {
    assert value < 0xff;
    return value == ENUM || value == TYPED_ENUM || value == NAMED_ENUM;
  }

  public static boolean isUnionType(int value) {
    assert value < 0xff;
    return value == UNION || value == TYPED_UNION || value == NAMED_UNION;
  }

  public static boolean isUserDefinedType(int typeId) {
    return typeId >= ENUM && typeId <= NAMED_UNION;
  }

  public static boolean isPrimitiveType(int typeId) {
    return typeId >= BOOL && typeId <= FLOAT64;
  }

  public static boolean isPrimitiveArray(int typeId) {
    // noinspection Duplicates
    switch (typeId) {
      case BOOL_ARRAY:
      case INT8_ARRAY:
      case INT16_ARRAY:
      case INT32_ARRAY:
      case INT64_ARRAY:
      case UINT8_ARRAY:
      case UINT16_ARRAY:
      case UINT32_ARRAY:
      case UINT64_ARRAY:
      case FLOAT8_ARRAY:
      case FLOAT16_ARRAY:
      case BFLOAT16_ARRAY:
      case FLOAT32_ARRAY:
      case FLOAT64_ARRAY:
        return true;
      default:
        return false;
    }
  }

  public static int getPrimitiveArrayTypeId(int typeId) {
    switch (typeId) {
      case BOOL:
        return BOOL_ARRAY;
      case INT8:
        return INT8_ARRAY;
      case INT16:
        return INT16_ARRAY;
      case INT32:
      case VARINT32:
        return INT32_ARRAY;
      case INT64:
      case VARINT64:
        return INT64_ARRAY;
      case UINT8:
        return UINT8_ARRAY;
      case UINT16:
        return UINT16_ARRAY;
      case UINT32:
        return UINT32_ARRAY;
      case UINT64:
        return UINT64_ARRAY;
      case FLOAT8:
        return FLOAT8_ARRAY;
      case FLOAT16:
        return FLOAT16_ARRAY;
      case BFLOAT16:
        return BFLOAT16_ARRAY;
      case FLOAT32:
        return FLOAT32_ARRAY;
      case FLOAT64:
        return FLOAT64_ARRAY;
      default:
        throw new IllegalArgumentException(
            String.format("Type id %d is not a primitive id", typeId));
    }
  }

  public static int getPrimitiveTypeSize(int typeId) {
    switch (typeId) {
      case BOOL:
      case INT8:
      case UINT8:
      case FLOAT8:
        return 1;
      case INT16:
      case UINT16:
      case FLOAT16:
      case BFLOAT16:
        return 2;
      case INT32:
      case VARINT32:
      case UINT32:
      case VAR_UINT32:
      case FLOAT32:
        return 4;
      case INT64:
      case VARINT64:
      case TAGGED_INT64:
      case UINT64:
      case VAR_UINT64:
      case TAGGED_UINT64:
      case FLOAT64:
        return 8;
      default:
        throw new IllegalArgumentException("Type id " + typeId + " must be primitive");
    }
  }

  public static int getDescriptorTypeId(TypeResolver resolver, Field field) {
    if (TypeAnnotationUtils.isBoxedListArrayType(field)) {
      return TypeAnnotationUtils.getBoxedListArrayTypeId(field);
    }
    Annotation annotation = Descriptor.getAnnotation(field);
    Class<?> rawType = field.getType();
    if (TypeUtils.isPrimitiveListClass(rawType)) {
      if (TypeAnnotationUtils.isArrayType(field)) {
        return TypeAnnotationUtils.getPrimitiveListArrayTypeId(rawType);
      }
      return TypeAnnotationUtils.getPrimitiveListTypeId(annotation, rawType);
    }
    if (rawType.isArray()
        && rawType.getComponentType().isPrimitive()
        && TypeAnnotationUtils.isArrayType(field)) {
      return TypeAnnotationUtils.getArrayTypeIdFromElementType(
          TypeRef.of(rawType.getComponentType()));
    }
    if (annotation != null) {
      int primitiveListTypeId = TypeAnnotationUtils.getPrimitiveListTypeId(annotation, rawType);
      if (primitiveListTypeId != Types.UNKNOWN) {
        return primitiveListTypeId;
      }
      return TypeAnnotationUtils.getTypeId(annotation, rawType);
    } else {
      int unionTypeId = getUnionDescriptorTypeId(resolver, rawType);
      if (unionTypeId != -1) {
        return unionTypeId;
      }
      return getTypeId(resolver, rawType);
    }
  }

  public static int getDescriptorTypeId(TypeResolver resolver, Descriptor d) {
    if (TypeAnnotationUtils.isBoxedListArrayType(d)) {
      return TypeAnnotationUtils.getBoxedListArrayTypeId(d);
    }
    TypeRef<?> typeRef = d.getTypeRef();
    Class<?> rawType = typeRef.getRawType();
    if (TypeUtils.isPrimitiveListClass(rawType)) {
      if (TypeAnnotationUtils.isArrayType(d)) {
        return TypeAnnotationUtils.getPrimitiveListArrayTypeId(rawType);
      }
      return TypeAnnotationUtils.getPrimitiveListTypeId(d.getTypeAnnotation(), rawType);
    }
    if (rawType.isArray()
        && rawType.getComponentType().isPrimitive()
        && TypeAnnotationUtils.isArrayType(d)) {
      return TypeAnnotationUtils.getArrayTypeIdFromElementType(
          TypeRef.of(rawType.getComponentType()));
    }
    TypeExtMeta extMeta = typeRef.getTypeExtMeta();
    if (extMeta != null && extMeta.typeId() != Types.UNKNOWN) {
      return extMeta.typeId();
    } else {
      TypeRef<?> componentType = typeRef.getComponentType();
      if (rawType.isArray() && componentType != null) {
        TypeExtMeta componentMeta = componentType.getTypeExtMeta();
        if (componentMeta != null && componentMeta.typeId() != Types.UNKNOWN) {
          int arrayTypeId =
              TypeAnnotationUtils.getArrayTypeIdFromElementTypeId(componentMeta.typeId());
          if (arrayTypeId != Types.UNKNOWN) {
            return arrayTypeId;
          }
        }
      }
      Annotation typeAnnotation = d.getTypeAnnotation();
      if (typeAnnotation != null) {
        int primitiveListTypeId =
            TypeAnnotationUtils.getPrimitiveListTypeId(typeAnnotation, rawType);
        if (primitiveListTypeId != Types.UNKNOWN) {
          return primitiveListTypeId;
        }
        return TypeAnnotationUtils.getTypeId(typeAnnotation, rawType);
      } else {
        int unionTypeId = getUnionDescriptorTypeId(resolver, rawType);
        if (unionTypeId != -1) {
          return unionTypeId;
        }
        return getTypeId(resolver, rawType);
      }
    }
  }

  private static int getUnionDescriptorTypeId(TypeResolver resolver, Class<?> rawType) {
    TypeInfo typeInfo = resolver.getTypeInfo(rawType, false);
    if (typeInfo == null) {
      return -1;
    }
    int typeId = typeInfo.getTypeId();
    if (Types.isUnionType(typeId)) {
      return Types.UNION;
    }
    return -1;
  }

  public static int getTypeId(TypeResolver resolver, Class<?> clz) {
    Class<?> unwrapped = TypeUtils.unwrap(clz);
    if (unwrapped == char.class) {
      Preconditions.checkArgument(!resolver.isCrossLanguage(), "Char is not support for xlang");
      return clz.isPrimitive() ? ClassResolver.PRIMITIVE_CHAR_ID : ClassResolver.CHAR_ID;
    }
    if (unwrapped.isPrimitive()) {
      if (unwrapped == boolean.class) {
        return Types.BOOL;
      } else if (unwrapped == byte.class) {
        return Types.INT8;
      } else if (unwrapped == short.class) {
        return Types.INT16;
      } else if (unwrapped == int.class) {
        return resolver.getConfig().compressInt() ? Types.VARINT32 : Types.INT32;
      } else if (unwrapped == long.class) {
        Int64Encoding encoding = resolver.getConfig().longEncoding();
        return encoding == Int64Encoding.FIXED
            ? Types.INT64
            : encoding == Int64Encoding.VARINT ? Types.VARINT64 : Types.TAGGED_INT64;
      } else if (unwrapped == float.class) {
        return Types.FLOAT32;
      } else if (unwrapped == double.class) {
        return Types.FLOAT64;
      }
    }
    TypeInfo typeInfo = resolver.getTypeInfo(clz, false);
    if (typeInfo != null) {
      return typeInfo.getTypeId();
    }
    return Types.UNKNOWN;
  }

  public static Class<?> getClassForTypeId(int typeId) {
    switch (typeId) {
      case BOOL:
        return Boolean.class;
      case INT8:
        return Byte.class;
      case UINT8:
        return Integer.class;
      case INT16:
        return Short.class;
      case UINT16:
        return Integer.class;
      case INT32:
      case VARINT32:
        return Integer.class;
      case UINT32:
      case VAR_UINT32:
        return Long.class;
      case INT64:
      case VARINT64:
      case TAGGED_INT64:
      case UINT64:
      case VAR_UINT64:
      case TAGGED_UINT64:
        return Long.class;
      case FLOAT8:
        return Float.class;
      case BFLOAT16:
        return BFloat16.class;
      case FLOAT16:
        return Float16.class;
      case FLOAT32:
        return Float.class;
      case FLOAT64:
        return Double.class;
      case STRING:
        return String.class;
      default:
        return null;
    }
  }

  public static boolean isCompressedType(int typeId) {
    switch (typeId) {
      case VARINT32:
      case VAR_UINT32:
      case VARINT64:
      case VAR_UINT64:
      case TAGGED_INT64:
      case TAGGED_UINT64:
        return true;
      default:
        return false;
    }
  }
}
