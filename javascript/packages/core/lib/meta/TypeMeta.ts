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

import { BinaryWriter } from "../writer";
import { BinaryReader } from "../reader";
import { Encoding, MetaStringDecoder, MetaStringEncoder } from "./MetaString";
import { checkFieldId, TypeInfo } from "../typeInfo";
import { TypeId, TypeIdentityKind } from "../type";
import { x64hash128 } from "../murmurHash3";
import { fromString } from "../platformBuffer";

type TypeResolverLike = {
  computeTypeId(typeInfo: TypeInfo): number;
};

const fieldEncoder = new MetaStringEncoder("$", "_");
const fieldDecoder = new MetaStringDecoder("$", "_");
const pkgEncoder = new MetaStringEncoder(".", "_");
const pkgDecoder = new MetaStringDecoder(".", "_");
const typeNameEncoder = new MetaStringEncoder("$", "_");
const typeNameDecoder = new MetaStringDecoder("$", "_");

const COMPRESS_META_FLAG = 1n << 8n;
const RESERVED_META_FLAGS = 0b111n << 9n;
const META_SIZE_MASKS = 0xff; // low 8 bits
const NUM_HASH_BITS = 52;
const HASH_SHIFT_BITS = 64n - BigInt(NUM_HASH_BITS);
const UINT64_MASK = 0xffffffffffffffffn;
const HEADER_HASH_MASK = UINT64_MASK ^ ((1n << HASH_SHIFT_BITS) - 1n);
const BIG_NAME_THRESHOLD = 0b111111;
const MAX_TYPE_META_NESTING = 128;
const DEFAULT_MAX_TYPE_FIELDS = 512;
const DEFAULT_MAX_TYPE_META_BYTES = 4096;

const PRIMITIVE_TYPE_IDS = [
  TypeId.BOOL,
  TypeId.INT8,
  TypeId.INT16,
  TypeId.INT32,
  TypeId.VARINT32,
  TypeId.INT64,
  TypeId.VARINT64,
  TypeId.TAGGED_INT64,
  TypeId.UINT8,
  TypeId.UINT16,
  TypeId.UINT32,
  TypeId.VAR_UINT32,
  TypeId.UINT64,
  TypeId.VAR_UINT64,
  TypeId.TAGGED_UINT64,
  TypeId.FLOAT8,
  TypeId.FLOAT16,
  TypeId.BFLOAT16,
  TypeId.FLOAT32,
  TypeId.FLOAT64,
];

export const isPrimitiveTypeId = (typeId: number): boolean => {
  return PRIMITIVE_TYPE_IDS.includes(typeId as any);
};

export const refTrackingUnableTypeId = (typeId: number): boolean => {
  // Scalar wire values use value semantics and never consume reference IDs,
  // even when JavaScript represents the carrier, such as Decimal, as an object.
  return (
    PRIMITIVE_TYPE_IDS.includes(typeId as any) ||
    [
      TypeId.STRING,
      TypeId.ENUM,
      TypeId.TYPED_ENUM,
      TypeId.NAMED_ENUM,
      TypeId.DURATION,
      TypeId.DATE,
      TypeId.TIMESTAMP,
      TypeId.DECIMAL,
    ].includes(typeId as any)
  );
};

export function stripFieldTypeId(typeId: number): number {
  switch (typeId) {
    case TypeId.ENUM:
    case TypeId.TYPED_ENUM:
    case TypeId.NAMED_ENUM:
      return TypeId.ENUM;
    case TypeId.STRUCT:
    case TypeId.TYPED_STRUCT:
    case TypeId.NAMED_STRUCT:
      return TypeId.STRUCT;
    case TypeId.COMPATIBLE_STRUCT:
      return TypeId.COMPATIBLE_STRUCT;
    case TypeId.EXT:
    case TypeId.TYPED_EXT:
    case TypeId.NAMED_EXT:
      return TypeId.EXT;
    case TypeId.UNION:
    case TypeId.TYPED_UNION:
    case TypeId.NAMED_UNION:
      return TypeId.UNION;
    default:
      return typeId;
  }
}

function getPrimitiveTypeSize(typeId: number) {
  switch (typeId) {
    case TypeId.BOOL:
      return 1;
    case TypeId.INT8:
      return 1;
    case TypeId.INT16:
      return 2;
    case TypeId.INT32:
      return 4;
    case TypeId.VARINT32:
      return 4;
    case TypeId.INT64:
      return 8;
    case TypeId.VARINT64:
      return 8;
    case TypeId.TAGGED_INT64:
      return 8;
    case TypeId.FLOAT8:
      return 1;
    case TypeId.FLOAT16:
      return 2;
    case TypeId.BFLOAT16:
      return 2;
    case TypeId.FLOAT32:
      return 4;
    case TypeId.FLOAT64:
      return 8;
    case TypeId.UINT8:
      return 1;
    case TypeId.UINT16:
      return 2;
    case TypeId.UINT32:
      return 4;
    case TypeId.VAR_UINT32:
      return 4;
    case TypeId.UINT64:
      return 8;
    case TypeId.VAR_UINT64:
      return 8;
    case TypeId.TAGGED_UINT64:
      return 8;
    default:
      return 0;
  }
}

export type InnerFieldInfoOptions = {
  key?: InnerFieldInfo;
  value?: InnerFieldInfo;
  inner?: InnerFieldInfo;
};
export interface InnerFieldInfo {
  typeId: number;
  userTypeId: number;
  trackingRef?: boolean;
  nullable?: boolean;
  options?: InnerFieldInfoOptions;
}
export class FieldInfo {
  constructor(
    public fieldName: string,
    public typeId: number,
    public userTypeId = -1,
    public trackingRef = false,
    public nullable = false,
    public options: InnerFieldInfoOptions = {},
    public fieldId = -1,
  ) {}

  getFieldName() {
    return this.fieldName;
  }

  getTypeId() {
    return this.typeId;
  }

  getUserTypeId() {
    return this.userTypeId;
  }

  hasFieldId() {
    return this.fieldId >= 0;
  }

  getFieldId() {
    return this.fieldId;
  }

  static writeTypeId(writer: BinaryWriter, typeInfo: InnerFieldInfo, writeFlags = false) {
    let typeId = stripFieldTypeId(typeInfo.typeId);
    const { trackingRef, nullable } = typeInfo;
    if (writeFlags) {
      typeId = typeId << 2;
      if (nullable) {
        typeId |= 0b10;
      }
      if (trackingRef) {
        typeId |= 0b1;
      }
      writer.writeVarUint32Small7(typeId);
    } else {
      writer.writeUint8(typeId);
    }
    switch (typeInfo.typeId) {
      case TypeId.LIST:
        FieldInfo.writeTypeId(writer, typeInfo.options!.inner!, true);
        break;
      case TypeId.SET:
        FieldInfo.writeTypeId(writer, typeInfo.options!.key!, true);
        break;
      case TypeId.MAP:
        FieldInfo.writeTypeId(writer, typeInfo.options!.key!, true);
        FieldInfo.writeTypeId(writer, typeInfo.options!.value!, true);
        break;
      default:
        break;
    }
  }

  static u8ToEncoding(value: number) {
    switch (value) {
      case 0x00:
        return Encoding.UTF_8;
      case 0x01:
        return Encoding.ALL_TO_LOWER_SPECIAL;
      case 0x02:
        return Encoding.LOWER_UPPER_DIGIT_SPECIAL;
    }
  }
}

const SMALL_NUM_FIELDS_THRESHOLD = 0b11111;
const IDENTITY_KIND_SHIFT = 5;
const FIELD_BEARING_TYPEDEF_FLAG = 0b10000000;
const FIELD_NAME_SIZE_THRESHOLD = 0b1111;

const pkgNameEncoding = [
  Encoding.UTF_8,
  Encoding.ALL_TO_LOWER_SPECIAL,
  Encoding.LOWER_UPPER_DIGIT_SPECIAL,
];
const fieldNameEncoding = [
  Encoding.UTF_8,
  Encoding.ALL_TO_LOWER_SPECIAL,
  Encoding.LOWER_UPPER_DIGIT_SPECIAL,
];
const typeNameEncoding = [
  Encoding.UTF_8,
  Encoding.ALL_TO_LOWER_SPECIAL,
  Encoding.LOWER_UPPER_DIGIT_SPECIAL,
  Encoding.FIRST_TO_LOWER_SPECIAL,
];

function identityOnlyKindCode(typeId: number): number {
  switch (typeId) {
    case TypeId.NAMED_ENUM:
      return 0;
    case TypeId.NAMED_STRUCT:
      return 1;
    case TypeId.NAMED_EXT:
      return 2;
    case TypeId.NAMED_UNION:
      return 3;
    default:
      throw new Error(`unsupported identity-only TypeMeta kind ${typeId}`);
  }
}

function identityOnlyTypeId(kindCode: number): number {
  switch (kindCode) {
    case 0:
      return TypeId.NAMED_ENUM;
    case 1:
      return TypeId.NAMED_STRUCT;
    case 2:
      return TypeId.NAMED_EXT;
    case 3:
      return TypeId.NAMED_UNION;
    default:
      throw new Error(`unsupported TypeMeta kind code ${kindCode}`);
  }
}
// Package-internal key for binding a generated serializer to the concrete
// local metadata owner built during code generation.
export const localTypeMetaSymbol = Symbol("localTypeMeta");

// Package-internal key for the concrete serializer selected when a TypeMeta is
// first validated. Generic metadata hits dispatch through this owner directly.
export const checkedTypeMetaSerializerSymbol = Symbol("checkedTypeMetaSerializer");

// Package-internal key for the primitive wire type owned by a checked TypeMeta
// serializer. Any reads compare this value without inspecting metadata again.
export const checkedTypeMetaWireTypeIdSymbol = Symbol("checkedTypeMetaWireTypeId");

export class TypeMeta {
  // The 52-bit TypeMeta header hash is the checked metadata identity. It is
  // precise in JS Number and already includes the low header bits as hash input;
  // hot cache hits must compare this value directly without extra low-bit state.
  headerHash: number | null;
  dynamicTypeId = -1;
  private readonly compressed: boolean;
  private bytes: Uint8Array | null = null;

  private type: {
    typeId: number;
    identityKind: TypeIdentityKind;
    typeName: string;
    namespace: string;
    userTypeId: number;
  };

  private constructor(
    private fields: FieldInfo[],
    type: {
      typeId: number;
      identityKind?: TypeIdentityKind;
      typeName: string;
      namespace: string;
      userTypeId: number;
    },
    headerHash?: number,
    compressed = false,
  ) {
    const identityKind =
      type.identityKind !== undefined
        ? type.identityKind
        : type.userTypeId !== undefined && type.userTypeId !== -1
          ? TypeIdentityKind.BY_ID
          : TypeId.isNamedType(type.typeId) || type.typeName !== ""
            ? TypeIdentityKind.BY_NAME
            : TypeIdentityKind.UNBOUND;
    this.type = {
      typeId: type.typeId,
      identityKind,
      typeName: type.typeName,
      namespace: type.namespace,
      userTypeId: type.userTypeId,
    };
    this.headerHash = headerHash ?? null;
    this.compressed = compressed;
  }

  getHash() {
    if (this.headerHash === null) {
      this.toBytes();
    }
    return this.headerHash!;
  }

  computeStructFingerprint(fields: FieldInfo[]) {
    let fieldInfos: Array<[FieldInfo, string, string]> = [];
    for (const field of fields) {
      let fieldIdentifier = "";
      if (field.hasFieldId()) {
        fieldIdentifier = `${field.getFieldId()}`;
      } else {
        fieldIdentifier = TypeMeta.toSnakeCase(field.getFieldName());
      }
      fieldInfos.push([
        field,
        fieldIdentifier,
        this.computeFieldTypeFingerprint(field, true, true),
      ]);
    }
    fieldInfos = fieldInfos.sort((a, b) => TypeMeta.compareFieldSortKey(a[0], b[0]));
    let result = "";
    for (const fieldInfo of fieldInfos) {
      result += `${fieldInfo[1]},${fieldInfo[2]};`;
    }
    return result;
  }

  private computeFieldTypeFingerprint(
    field: InnerFieldInfo,
    includeRef: boolean,
    includeNullable: boolean,
  ) {
    const ref = includeRef && field.trackingRef ? "1" : "0";
    const nullable = includeNullable && field.nullable ? "1" : "0";
    let result = `${this.fingerprintTypeId(field.typeId)},${ref},${nullable}`;
    if (field.typeId === TypeId.LIST) {
      result += `[${this.computeFieldTypeFingerprint(field.options!.inner!, false, false)}]`;
    } else if (field.typeId === TypeId.SET) {
      result += `[${this.computeFieldTypeFingerprint(field.options!.key!, false, false)}]`;
    } else if (field.typeId === TypeId.MAP) {
      result += `[${this.computeFieldTypeFingerprint(field.options!.key!, false, false)}|${this.computeFieldTypeFingerprint(field.options!.value!, false, false)}]`;
    }
    return result;
  }

  private fingerprintTypeId(typeId: number) {
    if (
      TypeId.userDefinedType(typeId) ||
      typeId === TypeId.UNION ||
      typeId === TypeId.TYPED_UNION ||
      typeId === TypeId.NAMED_UNION
    ) {
      return TypeId.UNKNOWN;
    }
    return typeId;
  }

  computeStructHash() {
    const fields = TypeMeta.groupFieldsByType(this.fields);
    const fingerprint = this.computeStructFingerprint(fields);
    const bytes = fromString(fingerprint);
    const hashLong = x64hash128(bytes, 47).getBigInt64(0);
    const result = Number(BigInt.asIntN(32, hashLong));
    return result;
  }

  static fromTypeInfo(typeInfo: TypeInfo, typeResolver?: TypeResolverLike) {
    let fieldInfo: FieldInfo[] = [];
    if (TypeId.structType(typeInfo.typeId)) {
      const structTypeInfo = typeInfo;
      const usedFieldIds = new Set<number>();
      fieldInfo = Object.entries(structTypeInfo.options!.props!).map(
        ([fieldName, propTypeInfo]) => {
          const rawFieldTypeId = typeResolver
            ? typeResolver.computeTypeId(propTypeInfo)
            : TypeId.structType(propTypeInfo.typeId) && propTypeInfo.evolving
              ? TypeId.COMPATIBLE_STRUCT
              : propTypeInfo.typeId;
          const fieldTypeId = stripFieldTypeId(rawFieldTypeId);
          const { trackingRef, nullable, id, userTypeId, options } = propTypeInfo;
          const fieldId = id;
          if (fieldId !== -1) {
            checkFieldId(fieldId);
            if (usedFieldIds.has(fieldId)) {
              throw new Error(`Duplicate field id ${fieldId}`);
            }
            usedFieldIds.add(fieldId);
          }
          return new FieldInfo(
            fieldName,
            fieldTypeId,
            userTypeId,
            trackingRef,
            nullable,
            options!,
            fieldId,
          );
        },
      );
    }
    fieldInfo = TypeMeta.groupFieldsByType(fieldInfo);

    const resolvedTypeId = typeResolver
      ? typeResolver.computeTypeId(typeInfo)
      : TypeId.structType(typeInfo.typeId) && typeInfo.evolving
        ? TypeId.COMPATIBLE_STRUCT
        : typeInfo.typeId;
    return new TypeMeta(fieldInfo, {
      typeId: resolvedTypeId,
      identityKind: typeInfo.identityKind,
      namespace: typeInfo.namespace,
      typeName: typeInfo.typeName,
      userTypeId: typeInfo.userTypeId ?? -1,
    });
  }

  /**
   * Read the 8-byte type meta header and extract the body size.
   * Returns the raw header without advancing past the body.
   */
  static readHeader(reader: BinaryReader): bigint {
    return reader.readUint64();
  }

  /**
   * Skip the type meta body bytes after the header has already been read.
   */
  static skipBody(reader: BinaryReader, header: bigint) {
    const metaSize = TypeMeta.readMetaSize(reader, header);
    reader.readSkip(metaSize);
  }

  /**
   * Skip the type meta body after the caller has matched the full validated
   * header key. Only the low header bits are needed to decode the body-size field.
   * Cache-hit skips must not allocate or materialize the opaque metadata body.
   */
  static skipBodyByHeaderLow(reader: BinaryReader, headerLow: number) {
    const metaSize = TypeMeta.readMetaSizeFromLow(reader, headerLow);
    reader.readSkip(metaSize);
  }

  static fromBytes(reader: BinaryReader): TypeMeta {
    return TypeMeta.fromBytesAfterHeader(reader, TypeMeta.readHeader(reader));
  }

  /**
   * Parse the type meta body after the header has already been consumed
   * by readHeader(). Used by ReadContext to avoid re-reading the header.
   */
  static fromBytesAfterHeader(
    reader: BinaryReader,
    header: bigint,
    maxTypeFields = DEFAULT_MAX_TYPE_FIELDS,
    maxTypeMetaBytes = DEFAULT_MAX_TYPE_META_BYTES,
  ): TypeMeta {
    TypeMeta.validateGlobalHeader(header);
    const metaSize = TypeMeta.readMetaSize(reader, header);
    TypeMeta.checkTypeMetaBytes(metaSize, maxTypeMetaBytes);
    const compressed = false;
    const headerHash = Number(header >> HASH_SHIFT_BITS);

    // Size limits are not byte-availability proof. Keep this readable-byte
    // check before parsing, slicing, copying, or caching data from metaSize.
    reader.checkReadableBytes(metaSize);
    // Parse through an exact zero-copy view of the declared metadata body.
    // Otherwise a malformed inner length can consume bytes from the following
    // root value before the final body-size check rejects the metadata.
    const body = reader.bufferRef(metaSize);
    const bodyReader = new BinaryReader({});
    bodyReader.reset(body);
    const classHeader = bodyReader.readUint8();
    const isFieldBearing = (classHeader & FIELD_BEARING_TYPEDEF_FLAG) !== 0;
    let numFields = 0;

    let typeId: number;
    let identityKind: TypeIdentityKind;
    let userTypeId = -1;
    let namespace = "";
    let typeName = "";

    if (isFieldBearing) {
      const idBits = (classHeader >>> IDENTITY_KIND_SHIFT) & 0b11;
      if (idBits === 3) {
        throw new Error("invalid TypeMeta identity kind");
      }
      identityKind = idBits as TypeIdentityKind;
      typeId = TypeId.COMPATIBLE_STRUCT;
      numFields = classHeader & SMALL_NUM_FIELDS_THRESHOLD;
      if (numFields === SMALL_NUM_FIELDS_THRESHOLD) {
        numFields += bodyReader.readVarUInt32();
      }
      TypeMeta.checkTypeFields(numFields, maxTypeFields);
      if (identityKind === TypeIdentityKind.BY_ID) {
        userTypeId = bodyReader.readVarUInt32();
      } else if (identityKind === TypeIdentityKind.BY_NAME) {
        namespace = this.readPkgName(bodyReader);
        typeName = this.readTypeName(bodyReader);
      }
    } else {
      if ((classHeader & 0b01110000) !== 0) {
        throw new Error("invalid TypeMeta kind header");
      }
      typeId = identityOnlyTypeId(classHeader & 0b1111);
      identityKind = TypeIdentityKind.BY_NAME;
      namespace = this.readPkgName(bodyReader);
      typeName = this.readTypeName(bodyReader);
    }

    // Read fields
    if (numFields > metaSize - bodyReader.readGetCursor()) {
      throw new Error("TypeMeta field count exceeds metadata body size");
    }
    const fields: FieldInfo[] = [];
    let fieldIds: Set<number> | undefined;
    for (let i = 0; i < numFields; i++) {
      const fieldInfo = this.readFieldInfo(bodyReader);
      if (fieldInfo.hasFieldId()) {
        const fieldId = fieldInfo.getFieldId();
        if (fieldIds?.has(fieldId)) {
          throw new Error(`Duplicate field id ${fieldId}`);
        }
        if (fieldIds === undefined) {
          fieldIds = new Set();
        }
        fieldIds.add(fieldId);
      }
      fields.push(fieldInfo);
    }

    // Create a basic TypeInfo for the decoded type
    const typeInfo = {
      typeId,
      identityKind,
      namespace,
      typeName,
      userTypeId,
    };

    const consumed = bodyReader.readGetCursor();
    if (consumed !== metaSize) {
      throw new Error(`unexpected TypeMeta body size: expected ${metaSize}, consumed ${consumed}`);
    }
    TypeMeta.validateParsedBodyHash(header, body);

    return new TypeMeta(fields, typeInfo, headerHash, compressed);
  }

  private static validateGlobalHeader(header: bigint) {
    if ((header & RESERVED_META_FLAGS) !== 0n) {
      throw new Error("invalid TypeMeta global header");
    }
    if ((header & COMPRESS_META_FLAG) !== 0n) {
      throw new Error("compressed TypeMeta is not supported yet");
    }
  }

  private static readMetaSize(reader: BinaryReader, header: bigint): number {
    return TypeMeta.readMetaSizeFromLow(reader, Number(header & BigInt(META_SIZE_MASKS)));
  }

  private static readMetaSizeFromLow(reader: BinaryReader, headerLow: number): number {
    let metaSize = headerLow & META_SIZE_MASKS;
    if (metaSize === META_SIZE_MASKS) {
      metaSize += reader.readVarUInt32();
    }
    return metaSize;
  }

  private static checkTypeMetaBytes(metaSize: number, maxTypeMetaBytes: number) {
    if (metaSize > maxTypeMetaBytes) {
      throw new Error(
        `Type metadata body size ${metaSize} exceeds maxTypeMetaBytes ${maxTypeMetaBytes}. ` +
          "The data may be malicious. If the data is not malicious, please increase maxTypeMetaBytes.",
      );
    }
  }

  private static checkTypeFields(numFields: number, maxTypeFields: number) {
    if (numFields > maxTypeFields) {
      throw new Error(
        `Type metadata field count ${numFields} exceeds maxTypeFields ${maxTypeFields}. ` +
          "The data may be malicious. If the data is not malicious, please increase maxTypeFields.",
      );
    }
  }

  private static validateParsedBodyHash(header: bigint, body: Uint8Array) {
    const expectedHeaderHash = TypeMeta.headerHashBits(body, header & ~HEADER_HASH_MASK);
    const actualHeaderHash = header & HEADER_HASH_MASK;
    if (expectedHeaderHash !== actualHeaderHash) {
      throw new Error("TypeMeta metadata hash mismatch");
    }
  }

  private static readFieldInfo(reader: BinaryReader): FieldInfo {
    const header = reader.readInt8();
    const encodingFlags = (header >>> 6) & 0b11;
    let size = (header >>> 2) & 0b1111;
    const bigSize = size === FIELD_NAME_SIZE_THRESHOLD;
    const nullable = (header & 0b10) > 0;
    const trackingRef = (header & 0b1) > 0;
    if (bigSize) {
      size += reader.readVarUint32Small7();
    }

    // Read type ID
    const { typeId, userTypeId, options } = this.readTypeId(reader);

    let fieldName: string;
    let fieldId = -1;
    if (encodingFlags === 3) {
      fieldId = size;
      checkFieldId(fieldId);
      fieldName = `$tag${fieldId}`;
    } else {
      // Read field name
      const encoding = FieldInfo.u8ToEncoding(encodingFlags);

      fieldName = fieldDecoder.decode(reader, size + 1, encoding || Encoding.UTF_8);
      fieldName = TypeMeta.lowerUnderscoreToLowerCamelCase(fieldName);
    }

    return new FieldInfo(fieldName, typeId, userTypeId, trackingRef, nullable, options, fieldId);
  }

  private static readTypeId(reader: BinaryReader, readFlag = false, depth = 0): InnerFieldInfo {
    if (depth > MAX_TYPE_META_NESTING) {
      throw new Error(`TypeMeta nesting depth limit exceeded: ${depth} > ${MAX_TYPE_META_NESTING}`);
    }
    const options: InnerFieldInfoOptions = {};
    let nullable = false;
    let trackingRef = false;
    if (readFlag) {
      let typeId = reader.readVarUint32Small7();
      nullable = Boolean(typeId & 0b10);
      trackingRef = Boolean(typeId & 0b1);
      typeId = stripFieldTypeId(typeId >> 2);
      this.readNestedTypeInfo(reader, typeId, options, depth);
      return { typeId, userTypeId: -1, nullable, trackingRef, options };
    }
    const typeId = stripFieldTypeId(reader.readUint8());
    this.readNestedTypeInfo(reader, typeId, options, depth);
    return { typeId, userTypeId: -1, nullable, trackingRef, options };
  }

  private static readNestedTypeInfo(
    reader: BinaryReader,
    typeId: number,
    options: InnerFieldInfoOptions,
    depth: number,
  ) {
    switch (typeId) {
      case TypeId.LIST:
        options.inner = this.readTypeId(reader, true, depth + 1);
        break;
      case TypeId.SET:
        options.key = this.readTypeId(reader, true, depth + 1);
        break;
      case TypeId.MAP:
        options.key = this.readTypeId(reader, true, depth + 1);
        options.value = this.readTypeId(reader, true, depth + 1);
        break;
      default:
        break;
    }
  }

  private static readPkgName(reader: BinaryReader): string {
    return this.readName(reader, pkgNameEncoding, pkgDecoder);
  }

  private static readTypeName(reader: BinaryReader): string {
    return this.readName(reader, typeNameEncoding, typeNameDecoder);
  }

  private static readName(
    reader: BinaryReader,
    encodings: Encoding[],
    decoder: MetaStringDecoder,
  ): string {
    const header = reader.readUint8();
    const encodingIndex = header & 0b11;
    let size = (header >> 2) & 0b111111;

    if (size === BIG_NAME_THRESHOLD) {
      size += reader.readVarUint32Small7();
    }

    const encoding = encodings[encodingIndex];
    return decoder.decode(reader, size, encoding);
  }

  getTypeId(): number {
    return this.type.typeId;
  }

  getIdentityKind(): TypeIdentityKind {
    return this.type.identityKind;
  }

  getNs(): string {
    return this.type.namespace;
  }

  getTypeName(): string {
    return this.type.typeName;
  }

  getUserTypeId(): number {
    return this.type.userTypeId;
  }

  getFieldInfo(): FieldInfo[] {
    return this.fields;
  }

  remapFieldNames(localProps: Record<string, TypeInfo> | undefined): FieldInfo[] {
    if (!localProps) {
      return this.fields;
    }

    const localNameById = new Map<number, string>();
    const localNameByNormalized = new Map<string, string>();
    for (const [fieldName, typeInfo] of Object.entries(localProps)) {
      if (typeInfo.id !== -1) {
        checkFieldId(typeInfo.id);
        localNameById.set(typeInfo.id, fieldName);
      }
      const normalized = TypeMeta.toSnakeCase(fieldName);
      if (!localNameByNormalized.has(normalized)) {
        localNameByNormalized.set(normalized, fieldName);
      }
    }

    return this.fields.map((fieldInfo) => {
      let resolvedName = fieldInfo.getFieldName();
      if (fieldInfo.hasFieldId()) {
        const localName = localNameById.get(fieldInfo.getFieldId());
        if (localName) {
          resolvedName = localName;
        }
      } else if (Object.prototype.hasOwnProperty.call(localProps, resolvedName)) {
        resolvedName = fieldInfo.getFieldName();
      } else {
        const normalized = TypeMeta.toSnakeCase(resolvedName);
        const localName = localNameByNormalized.get(normalized);
        if (localName) {
          resolvedName = localName;
        }
      }
      if (resolvedName === fieldInfo.getFieldName()) {
        return fieldInfo;
      }
      return new FieldInfo(
        resolvedName,
        fieldInfo.typeId,
        fieldInfo.userTypeId,
        fieldInfo.trackingRef,
        fieldInfo.nullable,
        fieldInfo.options,
        fieldInfo.fieldId,
      );
    });
  }

  toBytes() {
    if (this.compressed) {
      throw new Error("compressed TypeMeta is not supported yet");
    }
    if (this.bytes !== null) {
      return this.bytes;
    }

    const writer = new BinaryWriter({});
    writer.writeUint8(-1); // placeholder for header, update later
    const isFieldBearing = this.type.typeId === TypeId.COMPATIBLE_STRUCT;
    let currentClassHeader: number;
    if (isFieldBearing) {
      currentClassHeader =
        FIELD_BEARING_TYPEDEF_FLAG |
        (this.type.identityKind << IDENTITY_KIND_SHIFT) |
        Math.min(this.fields.length, SMALL_NUM_FIELDS_THRESHOLD);
      if (this.fields.length >= SMALL_NUM_FIELDS_THRESHOLD) {
        writer.writeVarUInt32(this.fields.length - SMALL_NUM_FIELDS_THRESHOLD);
      }
      if (this.type.identityKind === TypeIdentityKind.BY_ID) {
        if (this.type.userTypeId === undefined || this.type.userTypeId === -1) {
          throw new Error(`userTypeId required for typeId ${this.type.typeId}`);
        }
        writer.writeVarUInt32(this.type.userTypeId);
      } else if (this.type.identityKind === TypeIdentityKind.BY_NAME) {
        this.writePkgName(writer, this.type.namespace);
        this.writeTypeName(writer, this.type.typeName);
      }
    } else {
      if (this.type.identityKind !== TypeIdentityKind.BY_NAME) {
        throw new Error(
          `non-evolving TypeMeta ${this.type.typeId} only encodes NAMED_* identity-only metadata`,
        );
      }
      currentClassHeader = identityOnlyKindCode(this.type.typeId);
      this.writePkgName(writer, this.type.namespace);
      this.writeTypeName(writer, this.type.typeName);
    }

    // Update header at position 0
    writer.setUint8Position(0, currentClassHeader);

    // Write fields info (only for field-bearing COMPATIBLE_STRUCT; NAMED_STRUCT carries 0 fields)
    if (isFieldBearing) {
      this.writeFieldsInfo(writer, this.fields);
    }

    const buffer = writer.dump();

    this.bytes = this.prependHeader(buffer, false);
    return this.bytes;
  }

  writePkgName(writer: BinaryWriter, pkg: string) {
    const pkgMetaString = pkgEncoder.encodeByEncodings(pkg, pkgNameEncoding);
    const encoded = pkgMetaString.getBytes();
    const encoding = pkgMetaString.getEncoding();
    this.writeName(writer, encoded, pkgNameEncoding.indexOf(encoding));
  }

  writeTypeName(writer: BinaryWriter, typeName: string) {
    const metaString = typeNameEncoder.encodeByEncodings(typeName, typeNameEncoding);
    const encoded = metaString.getBytes();
    const encoding = metaString.getEncoding();
    this.writeName(writer, encoded, typeNameEncoding.indexOf(encoding));
  }

  writeName(writer: BinaryWriter, encoded: Uint8Array, encoding: number) {
    const bigSize = encoded.length >= BIG_NAME_THRESHOLD;
    if (bigSize) {
      const header = (BIG_NAME_THRESHOLD << 2) | encoding;
      writer.writeUint8(header);
      writer.writeVarUint32Small7(encoded.length - BIG_NAME_THRESHOLD);
    } else {
      const header = (encoded.length << 2) | encoding;
      writer.writeUint8(header);
    }
    writer.buffer(encoded);
  }

  writeFieldName(writer: BinaryWriter, fieldName: string) {
    const name = TypeMeta.lowerCamelToLowerUnderscore(fieldName);
    const metaString = fieldEncoder.encodeByEncodings(name, fieldNameEncoding);
    const encoded = metaString.getBytes();
    const encoding = fieldNameEncoding.indexOf(metaString.getEncoding());
    this.writeName(writer, encoded, encoding);
  }

  private writeFieldsInfo(writer: BinaryWriter, fields: FieldInfo[]) {
    let fieldIds: Set<number> | undefined;
    for (const fieldInfo of fields) {
      // header: 2 bits field name encoding + 4 bits size + nullability flag + ref tracking flag
      let header = fieldInfo.trackingRef ? 1 : 0;
      header |= fieldInfo.nullable ? 0b10 : 0b00;
      let size: number;
      let encodingFlags: number;
      let encoded: Uint8Array | null = null;

      if (fieldInfo.hasFieldId()) {
        size = fieldInfo.getFieldId();
        checkFieldId(size);
        if (fieldIds?.has(size)) {
          throw new Error(`Duplicate field id ${size}`);
        }
        if (fieldIds === undefined) {
          fieldIds = new Set();
        }
        fieldIds.add(size);
        encodingFlags = 3; // TAG_ID encoding
      } else {
        // Convert camelCase to snake_case for xlang compatibility
        const fieldName = TypeMeta.lowerCamelToLowerUnderscore(fieldInfo.getFieldName());
        const metaString = fieldEncoder.encodeByEncodings(fieldName, fieldNameEncoding);
        encodingFlags = fieldNameEncoding.indexOf(metaString.getEncoding());
        encoded = metaString.getBytes();
        size = encoded.length - 1;
      }

      header |= encodingFlags << 6;
      const bigSize = size >= FIELD_NAME_SIZE_THRESHOLD;

      if (bigSize) {
        header |= 0b00111100;
        writer.writeInt8(header);
        writer.writeVarUint32Small7(size - FIELD_NAME_SIZE_THRESHOLD);
      } else {
        header |= size << 2;
        writer.writeInt8(header);
      }

      FieldInfo.writeTypeId(writer, fieldInfo);
      // Write field name if not using field ID
      if (!fieldInfo.hasFieldId() && encoded) {
        writer.buffer(encoded);
      }
    }
  }

  static lowerUnderscoreToLowerCamelCase(lowerUnderscore: string) {
    if (lowerUnderscore === "__proto__") {
      return lowerUnderscore;
    }
    let result = "";
    const length = lowerUnderscore.length;

    let fromIndex = 0;
    let index;

    while ((index = lowerUnderscore.indexOf("_", fromIndex)) !== -1) {
      // 拼接下划线前的内容
      result += lowerUnderscore.substring(fromIndex, index);

      if (length > index + 1) {
        const symbol = lowerUnderscore.charAt(index + 1);
        // 判断是否为小写字母
        if (symbol >= "a" && symbol <= "z") {
          result += symbol.toUpperCase();
          fromIndex = index + 2;
          continue;
        }
      }

      fromIndex = index + 1;
    }

    // 处理剩余部分
    if (fromIndex < length) {
      result += lowerUnderscore.substring(fromIndex, length);
    }

    return result;
  }

  static lowerCamelToLowerUnderscore(lowerCamel: string) {
    if (lowerCamel === "__proto__") {
      return lowerCamel;
    }
    let result = "";
    const length = lowerCamel.length;
    let fromIndex = 0;

    for (let i = 0; i < length; i++) {
      const symbol = lowerCamel.charAt(i);

      // 检查是否为大写字母
      if (symbol >= "A" && symbol <= "Z") {
        // 拼接从上一个索引到当前大写字母前的部分，加下划线，加小写化后的字母
        result += lowerCamel.substring(fromIndex, i);
        result += "_";
        result += symbol.toLowerCase();
        // 更新起始索引
        fromIndex = i + 1;
      }
    }

    // 处理剩余部分
    if (fromIndex < length) {
      result += lowerCamel.substring(fromIndex, length);
    }

    return result;
  }

  private static buildHeader(buffer: Uint8Array, isCompressed: boolean) {
    let headerLowBits = BigInt(Math.min(buffer.length, META_SIZE_MASKS));
    if (isCompressed) {
      headerLowBits |= COMPRESS_META_FLAG;
    }
    const header = TypeMeta.headerHashBits(buffer, headerLowBits) | headerLowBits;
    return {
      header: BigInt.asUintN(64, header),
      headerHash: Number(header >> HASH_SHIFT_BITS),
    };
  }

  private static headerHashBits(buffer: Uint8Array, headerLowBits: bigint) {
    const hashInput = new Uint8Array(buffer.length + 2);
    hashInput.set(buffer);
    hashInput[buffer.length] = Number(headerLowBits & 0xffn);
    hashInput[buffer.length + 1] = Number((headerLowBits >> 8n) & 0xffn);
    const hash = x64hash128(hashInput, 47);
    // Read the high 64 bits of the 128-bit MurmurHash3 as a SIGNED
    // int64 to match pyfory (`hash_buffer()[0]` unpacks `int64_t[0]`),
    // java (`murmurhash3_x64_128(...)[0]` returns `long`), and rust
    // (`.0 as i64`). Reading the same bytes as unsigned via two
    // uint32 halves produces a different value after
    // `<< (64 - NUM_HASH_BITS); abs()` whenever the hash's high bit
    // is set -- unsigned BigInt can't go negative, so its sign-check
    // is always false and the abs is a no-op. Signed int64 here
    // matches the canonical behaviour of the other xlang bindings.
    let header = BigInt.asIntN(64, hash.getBigInt64(0, false) << HASH_SHIFT_BITS);
    if (header < 0n) {
      header = -header;
    }
    return BigInt.asUintN(64, header) & HEADER_HASH_MASK;
  }

  private prependHeader(buffer: Uint8Array, isCompressed: boolean): Uint8Array {
    const metaSize = buffer.length;
    const { header, headerHash } = TypeMeta.buildHeader(buffer, isCompressed);
    this.headerHash = headerHash;

    const writer = new BinaryWriter({});
    writer.writeUint64(header);

    if (metaSize >= META_SIZE_MASKS) {
      writer.writeVarUInt32(metaSize - META_SIZE_MASKS);
    }

    writer.buffer(buffer);
    return writer.dump();
  }

  static toSnakeCase(name: string) {
    const result = [];
    const chars = Array.from(name);

    for (let i = 0; i < chars.length; i++) {
      const c = chars[i];
      if (c >= "A" && c <= "Z") {
        if (i > 0) {
          const prevUpper = chars[i - 1] >= "A" && chars[i - 1] <= "Z";
          const nextUpperOrEnd =
            i + 1 >= chars.length || (chars[i + 1] >= "A" && chars[i + 1] <= "Z");

          if (!prevUpper || !nextUpperOrEnd) {
            result.push("_");
          }
        }
        result.push(c.toLowerCase());
      } else {
        result.push(c);
      }
    }
    return result.join("");
  }

  static getFieldSortKey(i: { fieldName: string; fieldId: number }) {
    if (i.fieldId >= 0) {
      return `${i.fieldId}`;
    }
    return TypeMeta.toSnakeCase(i.fieldName);
  }

  static compareOrdinal(a: string, b: string) {
    if (a === b) {
      return 0;
    }
    return a < b ? -1 : 1;
  }

  static compareFieldSortKey(
    a: { fieldName: string; fieldId: number },
    b: { fieldName: string; fieldId: number },
  ) {
    if (a.fieldId >= 0 && b.fieldId >= 0) {
      return a.fieldId - b.fieldId;
    }
    if (a.fieldId >= 0) {
      return -1;
    }
    if (b.fieldId >= 0) {
      return 1;
    }
    return TypeMeta.compareOrdinal(TypeMeta.getFieldSortKey(a), TypeMeta.getFieldSortKey(b));
  }

  static groupFieldsByType<
    T extends {
      fieldName: string;
      nullable?: boolean;
      typeId: number;
      fieldId: number;
    },
  >(typeInfos: Array<T>): Array<T> {
    const primitiveFields: Array<T> = [];
    const nullablePrimitiveFields: Array<T> = [];
    const nonPrimitiveFields: Array<T> = [];

    for (const typeInfo of typeInfos) {
      const typeId = typeInfo.typeId;

      if (isPrimitiveTypeId(typeId) && typeInfo.nullable) {
        nullablePrimitiveFields.push(typeInfo);
        continue;
      }

      // Check if it's a primitive type
      if (isPrimitiveTypeId(typeId)) {
        primitiveFields.push(typeInfo);
        continue;
      }

      nonPrimitiveFields.push(typeInfo);
    }

    // Sort functions
    const primitiveComparator = (a: T, b: T) => {
      // Sort by type_id ascending, then by name ascending
      const t1Compress = TypeId.isCompressedType(a.typeId);
      const t2Compress = TypeId.isCompressedType(b.typeId);

      if ((t1Compress && t2Compress) || (!t1Compress && !t2Compress)) {
        const sizea = getPrimitiveTypeSize(a.typeId);
        const sizeb = getPrimitiveTypeSize(b.typeId);
        // return nameSorter(a, b);

        let c = sizeb - sizea;
        if (c === 0) {
          c = a.typeId - b.typeId;
          // noinspection Duplicates
          if (c == 0) {
            return nameSorter(a, b);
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

    const nameSorter = (a: T, b: T) => TypeMeta.compareFieldSortKey(a, b);

    primitiveFields.sort(primitiveComparator);
    nullablePrimitiveFields.sort(primitiveComparator);
    nonPrimitiveFields.sort(nameSorter);

    return [primitiveFields, nullablePrimitiveFields, nonPrimitiveFields].flat();
  }
}
