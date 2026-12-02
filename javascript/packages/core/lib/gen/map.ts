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

import { TypeInfo } from "../typeInfo";
import { CodecBuilder } from "./builder";
import { BaseSerializerGenerator, SerializerGenerator } from "./serializer";
import { CodegenRegistry } from "./router";
import { TypeId, RefFlags, Serializer } from "../type";
import { Scope } from "./scope";
import { AnyHelper } from "./any";
import { ReadContext, WriteContext } from "../context";
import { shouldSkipCompatibleRead } from "../compatible/field";

const REFERENCE_BYTES = 4;
// Conservative lower bound for the retained JavaScript Map owner itself. Key/value slots are
// charged separately by count below; this is not a Fory wire header or a V8 layout probe.
const JS_MAP_OWNER_BYTES = 8 * REFERENCE_BYTES;

type SchemaIdentitySerializer = Serializer & {
  getTypeIdentity?: (value: any) => unknown;
};

function throwInvalidMapChunkSize(chunkSize: number, remaining: number): never {
  throw new Error(`Invalid map chunk size ${chunkSize} for ${remaining} remaining entries.`);
}

const MapFlags = {
  /** Whether track elements ref. */
  TRACKING_REF: 0b1,

  /** Whether collection has null. */
  HAS_NULL: 0b10,

  /** Whether collection elements type is not declare type. */
  DECL_ELEMENT_TYPE: 0b100,
};

class ElementInfo {
  constructor(
    public serializer: Serializer | null,
    public isNull: boolean,
    public trackRef: boolean,
    public typeIdentity: unknown,
  ) {}

  equalTo(other: ElementInfo | null) {
    if (other === null) {
      return false;
    }
    return (
      this.serializer === other.serializer &&
      this.isNull === other.isNull &&
      this.trackRef === other.trackRef &&
      this.typeIdentity === other.typeIdentity
    );
  }
}

class MapChunkWriter {
  private preKeyInfo: ElementInfo | null = null;
  private preValueInfo: ElementInfo | null = null;

  private chunkSize = 0;
  private chunkOffset = 0;
  private header = 0;

  constructor(
    private writeContext: WriteContext,
    private keyDeclared: boolean,
    private valueDeclared: boolean,
  ) {}

  private getHead(keyInfo: ElementInfo, valueInfo: ElementInfo) {
    let flag = 0;
    if (valueInfo.isNull) {
      flag |= MapFlags.HAS_NULL;
    }
    if (valueInfo.trackRef) {
      flag |= MapFlags.TRACKING_REF;
    }
    if (this.valueDeclared) {
      flag |= MapFlags.DECL_ELEMENT_TYPE;
    }
    flag <<= 3;
    if (keyInfo.isNull) {
      flag |= MapFlags.HAS_NULL;
    }
    if (keyInfo.trackRef) {
      flag |= MapFlags.TRACKING_REF;
    }
    if (this.keyDeclared) {
      flag |= MapFlags.DECL_ELEMENT_TYPE;
    }
    return flag;
  }

  private writeHead(keyInfo: ElementInfo, valueInfo: ElementInfo, withOutSize = false) {
    // KV header
    const header = this.getHead(keyInfo, valueInfo);
    // chunkSize default 0 | KV header
    this.writeContext.writer.writeUint8(header);

    if (!withOutSize) {
      // chunkSize, max 255
      this.chunkOffset = this.writeContext.writer.writeGetCursor();
      this.writeContext.writer.writeUint8(0);
    } else {
      this.chunkOffset = 0;
    }
    return header;
  }

  public isFirst() {
    return this.chunkSize === 0 || this.chunkSize === 1;
  }

  next(keyInfo: ElementInfo, valueInfo: ElementInfo) {
    if (keyInfo.isNull || valueInfo.isNull) {
      this.endChunk();
      this.header = this.writeHead(keyInfo, valueInfo, true);
      this.preKeyInfo = keyInfo;
      this.preValueInfo = valueInfo;
      return this.header;
    }
    // max size of chunk is 255
    if (
      this.chunkSize == 255 ||
      this.chunkOffset == 0 ||
      !keyInfo.equalTo(this.preKeyInfo) ||
      !valueInfo.equalTo(this.preValueInfo)
    ) {
      // new chunk
      this.endChunk();
      this.chunkSize++;
      this.preKeyInfo = keyInfo;
      this.preValueInfo = valueInfo;
      return (this.header = this.writeHead(keyInfo, valueInfo));
    }
    this.chunkSize++;
    return this.header;
  }

  endChunk() {
    if (this.chunkOffset > 0) {
      this.writeContext.writer.setUint8Position(this.chunkOffset, this.chunkSize);
      this.chunkSize = 0;
    }
  }
}

export class MapAnySerializer {
  constructor(
    private writeContext: WriteContext,
    private readContext: ReadContext,
    private keySerializer: Serializer | null,
    private valueSerializer: Serializer | null,
    private allowSkipUnbound = false,
  ) {}

  private readDeclaredOrDetectSerializer(expected: Serializer | null): Serializer {
    if (expected !== null) {
      return expected.readTypeInfo() || expected;
    }
    return AnyHelper.detectSerializer(this.readContext, this.allowSkipUnbound);
  }

  private readSerializerWithDepth(serializer: Serializer, fromRef: boolean) {
    this.readContext.incReadDepth();
    const result = serializer.read(fromRef);
    this.readContext.decReadDepth();
    return result;
  }

  private writeFlag(header: number, v: any) {
    if (header & MapFlags.HAS_NULL) {
      return true;
    }
    if (header & MapFlags.TRACKING_REF) {
      const keyRef = this.writeContext.getWrittenRefId(v);
      if (keyRef !== undefined) {
        this.writeContext.writer.writeInt8(RefFlags.RefFlag);
        this.writeContext.writer.writeVarUInt32(keyRef);
        return true;
      } else {
        this.writeContext.writer.writeInt8(RefFlags.RefValueFlag);
        this.writeContext.writeRef(v);
        return false;
      }
    }
    return false;
  }

  write(value: Map<any, any>, keyDeclared: boolean, valueDeclared: boolean) {
    const mapChunkWriter = new MapChunkWriter(this.writeContext, keyDeclared, valueDeclared);
    this.writeContext.writer.writeVarUint32Small7(value.size);
    for (const [k, v] of value.entries()) {
      const keySerializer =
        this.keySerializer !== null
          ? this.keySerializer
          : this.writeContext.typeResolver.getSerializerByData(k);
      const valueSerializer =
        this.valueSerializer !== null
          ? this.valueSerializer
          : this.writeContext.typeResolver.getSerializerByData(v);
      this.writeContext.writer.reserve(
        (keySerializer ? keySerializer.fixedSize : 1) +
          (valueSerializer ? valueSerializer.fixedSize : 1) +
          2,
      );

      const header = mapChunkWriter.next(
        new ElementInfo(
          keySerializer || null,
          k == null,
          keySerializer?.needToWriteRef() || false,
          (keySerializer as SchemaIdentitySerializer | undefined)?.getTypeIdentity?.(k),
        ),
        new ElementInfo(
          valueSerializer || null,
          v == null,
          valueSerializer?.needToWriteRef() || false,
          (valueSerializer as SchemaIdentitySerializer | undefined)?.getTypeIdentity?.(v),
        ),
      );
      const keyHeader = header & 0b111;
      const valueHeader = header >> 3;
      if (mapChunkWriter.isFirst()) {
        if (!(keyHeader & MapFlags.HAS_NULL) && !(valueHeader & MapFlags.HAS_NULL)) {
          if (!(keyHeader & MapFlags.DECL_ELEMENT_TYPE)) {
            keySerializer?.writeTypeInfo(k);
          }
          if (!(valueHeader & MapFlags.DECL_ELEMENT_TYPE)) {
            valueSerializer?.writeTypeInfo(v);
          }
        }
      }

      const includeNone = keyHeader & MapFlags.HAS_NULL || valueHeader & MapFlags.HAS_NULL;
      // A null side preserves the other side's DECL bit; the declared side writes
      // only its body, never another TypeInfo.
      if (!this.writeFlag(keyHeader, k)) {
        if (!includeNone) {
          keySerializer!.write(k);
        } else if (keyHeader & MapFlags.DECL_ELEMENT_TYPE) {
          keySerializer!.write(k);
        } else {
          keySerializer!.writeNoRef(k);
        }
      }
      if (!this.writeFlag(valueHeader, v)) {
        if (!includeNone) {
          valueSerializer!.write(v);
        } else if (valueHeader & MapFlags.DECL_ELEMENT_TYPE) {
          valueSerializer!.write(v);
        } else {
          valueSerializer!.writeNoRef(v);
        }
      }
    }
    mapChunkWriter.endChunk();
  }

  private readElement(
    header: number,
    serializer: Serializer | null,
    expectedSerializer: Serializer | null,
  ) {
    const includeNone = header & MapFlags.HAS_NULL;
    // IMPORTANT: map readers must obey the sender-written key/value ref bit in
    // the wire header. Local TypeScript metadata must not override that
    // decision while reading. Shared xlang tests intentionally deserialize one
    // ref policy and then serialize another local payload. DO NOT REMOVE this
    // comment.
    const trackingRef = header & MapFlags.TRACKING_REF;

    if (includeNone) {
      return null;
    }
    if (!trackingRef) {
      serializer =
        serializer == null ? this.readDeclaredOrDetectSerializer(expectedSerializer) : serializer;
      return this.readSerializerWithDepth(serializer!, false);
    }

    const flag = this.readContext.reader.readInt8();
    switch (flag) {
      case RefFlags.RefValueFlag:
        serializer =
          serializer == null ? this.readDeclaredOrDetectSerializer(expectedSerializer) : serializer;
        return this.readSerializerWithDepth(serializer!, true);
      case RefFlags.RefFlag:
        return this.readContext.getReadRef(this.readContext.reader.readVarUInt32());
      case RefFlags.NullFlag:
        return null;
      case RefFlags.NotNullValueFlag:
        serializer =
          serializer == null ? this.readDeclaredOrDetectSerializer(expectedSerializer) : serializer;
        return this.readSerializerWithDepth(serializer!, false);
    }
  }

  read(fromRef: boolean): any {
    let count = this.readContext.reader.readVarUint32Small7();
    this.readContext.reserveGraphMemory(JS_MAP_OWNER_BYTES + count * 2 * REFERENCE_BYTES);
    this.readContext.checkUnbackedContainerAllocation(count);
    const result = new Map();
    if (fromRef) {
      this.readContext.reference(result);
    }
    while (count > 0) {
      const header = this.readContext.reader.readUint8();
      const valueHeader = (header >> 3) & 0b111;
      const keyHeader = header & 0b111;
      let chunkSize = 0;
      if (valueHeader & MapFlags.HAS_NULL || keyHeader & MapFlags.HAS_NULL) {
        chunkSize = 1;
      } else {
        chunkSize = this.readContext.reader.readUint8();
      }
      if (chunkSize < 1 || chunkSize > count) {
        throwInvalidMapChunkSize(chunkSize, count);
      }
      let keySerializer = this.keySerializer;
      let valueSerializer = this.valueSerializer;

      if (!(keyHeader & MapFlags.HAS_NULL) && !(valueHeader & MapFlags.HAS_NULL)) {
        if (!(keyHeader & MapFlags.DECL_ELEMENT_TYPE)) {
          keySerializer = this.readDeclaredOrDetectSerializer(this.keySerializer);
        }

        if (!(valueHeader & MapFlags.DECL_ELEMENT_TYPE)) {
          valueSerializer = this.readDeclaredOrDetectSerializer(this.valueSerializer);
        }
      } else {
        // A non-declared side beside null carries its TypeInfo inline with that element.
        // Clear the local declared serializer so readElement consumes the wire TypeInfo.
        if (!(keyHeader & MapFlags.DECL_ELEMENT_TYPE)) {
          keySerializer = null;
        }
        if (!(valueHeader & MapFlags.DECL_ELEMENT_TYPE)) {
          valueSerializer = null;
        }
      }

      const entryReadAlwaysAdvances =
        Boolean(keyHeader & MapFlags.HAS_NULL) ||
        Boolean(valueHeader & MapFlags.HAS_NULL) ||
        Boolean(keyHeader & MapFlags.TRACKING_REF) ||
        Boolean(valueHeader & MapFlags.TRACKING_REF) ||
        keySerializer?.readDataAlwaysAdvances === true ||
        valueSerializer?.readDataAlwaysAdvances === true;
      const checkpoint = entryReadAlwaysAdvances ? 0 : this.readContext.reader.readGetCursor();

      for (let index = 0; index < chunkSize; index++) {
        const key = this.readElement(keyHeader, keySerializer, this.keySerializer);
        const value = this.readElement(valueHeader, valueSerializer, this.valueSerializer);
        result.set(key, value);
        count--;
      }
      if (!entryReadAlwaysAdvances) {
        this.readContext.settleUnbackedContainerItems(chunkSize, checkpoint);
      }
    }
    return result;
  }
}

export class MapSerializerGenerator extends BaseSerializerGenerator {
  typeInfo: TypeInfo;
  keyGenerator: SerializerGenerator;
  valueGenerator: SerializerGenerator;

  constructor(typeInfo: TypeInfo, builder: CodecBuilder, scope: Scope) {
    super(typeInfo, builder, scope);
    this.typeInfo = typeInfo;
    this.keyGenerator = CodegenRegistry.newGeneratorByTypeInfo(
      this.typeInfo.options!.key!,
      this.builder,
      this.scope,
    );
    this.valueGenerator = CodegenRegistry.newGeneratorByTypeInfo(
      this.typeInfo.options!.value!,
      this.builder,
      this.scope,
    );
  }

  private isAny() {
    const keyTypeId = this.typeInfo.options?.key!.typeId;
    const valueTypeId = this.typeInfo.options?.value!.typeId;
    return (
      keyTypeId === TypeId.UNKNOWN ||
      valueTypeId === TypeId.UNKNOWN ||
      !TypeId.isBuiltin(keyTypeId!) ||
      !TypeId.isBuiltin(valueTypeId!)
    );
  }

  private useDeclaredType(typeInfo: TypeInfo) {
    const serializer = this.builder.resolver.getSerializerByTypeInfo(typeInfo);
    // Forward registrations expose a placeholder whose metadata is unavailable until the codec
    // is registered. Keep the declared schema until that serializer is initialized.
    const readWriteTypeInfo = serializer?._initialized ? serializer.getTypeInfo() : typeInfo;
    // Evolving structs need per-chunk TypeInfo so a compatible reader can discard a removed map
    // field. A fixed-schema serializer deliberately keeps the declared form: evolving=false is its
    // same-schema size and speed opt-out, even when the field declaration is only a placeholder.
    return (
      typeInfo.typeId !== TypeId.UNKNOWN &&
      (!this.builder.resolver.isCompatible() ||
        !TypeId.structType(readWriteTypeInfo.typeId) ||
        !readWriteTypeInfo.evolving)
    );
  }

  private writeSpecificType(accessor: string) {
    const k = this.scope.uniqueName("k");
    const v = this.scope.uniqueName("v");
    let keyHeader = this.keyGenerator.needToWriteRef() ? MapFlags.TRACKING_REF : 0;
    keyHeader |= MapFlags.DECL_ELEMENT_TYPE;
    let valueHeader = this.valueGenerator.needToWriteRef() ? MapFlags.TRACKING_REF : 0;
    valueHeader |= MapFlags.DECL_ELEMENT_TYPE;
    const lastKeyIsNull = this.scope.uniqueName("lastKeyIsNull");
    const lastValueIsNull = this.scope.uniqueName("lastValueIsNull");
    const chunkSize = this.scope.uniqueName("chunkSize");
    const chunkSizeOffset = this.scope.uniqueName("chunkSizeOffset");
    const keyRef = this.scope.uniqueName("keyRef");
    const valueRef = this.scope.uniqueName("valueRef");

    return `
      ${this.builder.writer.writeVarUint32Small7(`${accessor}.size`)}
      ${this.builder.writer.reserve(
        `${this.keyGenerator.getFixedSize() + this.valueGenerator.getFixedSize() + 2} * ${accessor}.size`,
      )};
      let ${lastKeyIsNull} = false;
      let ${lastValueIsNull} = false;
      let ${chunkSize} = 0;
      let ${chunkSizeOffset} = 0;

      for (const [${k}, ${v}] of ${accessor}.entries()) {
        let keyIsNull = ${k} === null || ${k} === undefined;
        let valueIsNull = ${v} === null || ${v} === undefined;
        if (${lastKeyIsNull} !== keyIsNull || ${lastValueIsNull} !== valueIsNull || ${chunkSize} === 0 || ${chunkSize} === 255 || keyIsNull || valueIsNull) {
          if (${chunkSize} > 0) {
            ${this.builder.writer.setUint8Position(`${chunkSizeOffset}`, chunkSize)};
            ${chunkSize} = 0;
          }
          if (keyIsNull || valueIsNull) {
            ${this.builder.writer.writeUint8(
              `((${valueHeader} | (valueIsNull ? ${MapFlags.HAS_NULL} : 0)) << 3) | (${keyHeader} | (keyIsNull ? ${MapFlags.HAS_NULL} : 0))`,
            )}
          } else {
            ${chunkSizeOffset} = ${this.builder.writer.writeGetCursor()} + 1;
            ${this.builder.writer.writeUint16(
              `((${valueHeader} | (valueIsNull ? ${MapFlags.HAS_NULL} : 0)) << 3) | (${keyHeader} | (keyIsNull ? ${MapFlags.HAS_NULL} : 0))`,
            )}
          }
          ${lastKeyIsNull} = keyIsNull;
          ${lastValueIsNull} = valueIsNull;
        }
        if (!keyIsNull) {
          ${
            this.keyGenerator.needToWriteRef()
              ? `
              const ${keyRef} = ${this.builder.referenceResolver.getWrittenRefId(k)};
              if (${keyRef} !== undefined) {
                ${this.builder.writer.writeInt8(RefFlags.RefFlag)};
                ${this.builder.writer.writeVarUInt32(keyRef)};
              } else {
                ${this.builder.writer.writeInt8(RefFlags.RefValueFlag)};
                ${this.builder.referenceResolver.writeRef(k)}
                ${this.keyGenerator.writeEmbed().write(k)}
              }
          `
              : this.keyGenerator.writeEmbed().write(k)
          }
        }

        if (!valueIsNull) {
          ${
            this.valueGenerator.needToWriteRef()
              ? `
              const ${valueRef} = ${this.builder.referenceResolver.getWrittenRefId(v)};
              if (${valueRef} !== undefined) {
                ${this.builder.writer.writeInt8(RefFlags.RefFlag)};
                ${this.builder.writer.writeVarUInt32(valueRef)};
              } else {
                ${this.builder.writer.writeInt8(RefFlags.RefValueFlag)};
                ${this.builder.referenceResolver.writeRef(v)}
                ${this.valueGenerator.writeEmbed().write(v)};
              }
          `
              : this.valueGenerator.writeEmbed().write(v)
          }
        }
        if (!keyIsNull && !valueIsNull) {
          ${chunkSize}++;
        }
      }
      if (${chunkSize} > 0) {
        ${this.builder.writer.setUint8Position(`${chunkSizeOffset}`, chunkSize)};
      }
    `;
  }

  write(accessor: string): string {
    const anySerializer = this.builder.getExternal(MapAnySerializer.name);
    if (!this.isAny()) {
      return this.writeSpecificType(accessor);
    }
    const innerSerializer = (innerTypeInfo: TypeInfo) => {
      return this.scope.declare(
        "map_inner_ser",
        this.builder.typeResolver.serializerExpr(innerTypeInfo, this.builder.resolver),
      );
    };
    return `new (${anySerializer})(${this.builder.getWriteContextName()}, ${this.builder.getReadContextName()}, ${
      this.typeInfo.options!.key!.typeId !== TypeId.UNKNOWN
        ? innerSerializer(this.typeInfo.options!.key!)
        : null
    }, ${
      this.typeInfo.options!.value!.typeId !== TypeId.UNKNOWN
        ? innerSerializer(this.typeInfo.options!.value!)
        : null
    }).write(${accessor}, ${this.useDeclaredType(
      this.typeInfo.options!.key!,
    )}, ${this.useDeclaredType(this.typeInfo.options!.value!)})`;
  }

  private readSpecificType(accessor: (expr: string) => string, refState: string) {
    const count = this.scope.uniqueName("count");
    const result = this.scope.uniqueName("result");
    const checkpoint = this.scope.uniqueName("checkpoint");
    const entryReadAlwaysAdvances = this.scope.uniqueName("entryReadAlwaysAdvances");
    const staticReadDataAlwaysAdvances =
      this.keyGenerator.readDataAlwaysAdvances() || this.valueGenerator.readDataAlwaysAdvances();
    // Skip depth tracking for leaf key/value types.
    const keyIsLeaf = TypeId.isLeafTypeId(this.keyGenerator.getTypeId()!);
    const valueIsLeaf = TypeId.isLeafTypeId(this.valueGenerator.getTypeId()!);
    const readKey = (assignStmt: (x: string) => string, refState: string) => {
      return keyIsLeaf
        ? this.keyGenerator.read(assignStmt, refState)
        : this.keyGenerator.readWithDepth(assignStmt, refState);
    };
    const readValue = (assignStmt: (x: string) => string, refState: string) => {
      return valueIsLeaf
        ? this.valueGenerator.read(assignStmt, refState)
        : this.valueGenerator.readWithDepth(assignStmt, refState);
    };
    const anyHelper = this.builder.getExternal(AnyHelper.name);
    const invalidChunkSize = this.builder.getExternal(throwInvalidMapChunkSize.name);
    const readContextName = this.builder.getReadContextName();
    const keySerializer = this.scope.uniqueName("keySerializer");
    const valueSerializer = this.scope.uniqueName("valueSerializer");
    const keyDeclaredType = this.scope.uniqueName("keyDeclaredType");
    const valueDeclaredType = this.scope.uniqueName("valueDeclaredType");
    const readDynamic = (
      serializer: string,
      assignStmt: (x: string) => string,
      refState: string,
    ) => `
      ${readContextName}.incReadDepth();
      ${assignStmt(`${serializer}.read(${refState})`)}
      ${readContextName}.decReadDepth();
    `;
    const allowSkipArg = shouldSkipCompatibleRead(this.typeInfo) ? ", true" : "";

    return `
      let ${count} = ${this.builder.reader.readVarUint32Small7()};
      ${readContextName}.reserveGraphMemory(${JS_MAP_OWNER_BYTES} + ${count} * 2 * ${REFERENCE_BYTES});
      ${
        staticReadDataAlwaysAdvances
          ? this.builder.reader.checkReadableBytes(count)
          : `${readContextName}.checkUnbackedContainerAllocation(${count});`
      }
      const ${result} = new Map();
      if (${refState}) {
        ${this.builder.referenceResolver.reference(result)}
      }
      while (${count} > 0) {
        const header = ${this.builder.reader.readUint8()};
        const keyHeader = header & 0b111;
        const valueHeader = (header >> 3) & 0b111;
        const keyIncludeNone = keyHeader & ${MapFlags.HAS_NULL};
        const keyTrackingRef = keyHeader & ${MapFlags.TRACKING_REF};
        const valueIncludeNone = valueHeader & ${MapFlags.HAS_NULL};
        const valueTrackingRef = valueHeader & ${MapFlags.TRACKING_REF};
        const ${keyDeclaredType} = keyHeader & ${MapFlags.DECL_ELEMENT_TYPE};
        const ${valueDeclaredType} = valueHeader & ${MapFlags.DECL_ELEMENT_TYPE};
        let chunkSize = 1;
        if (!keyIncludeNone && !valueIncludeNone) {
          chunkSize = ${this.builder.reader.readUint8()};
        }
        if (chunkSize < 1 || chunkSize > ${count}) {
          ${invalidChunkSize}(chunkSize, ${count});
        }
        let ${keySerializer} = null;
        let ${valueSerializer} = null;
        if (!keyIncludeNone && !valueIncludeNone) {
          if (!${keyDeclaredType}) {
            ${keySerializer} = ${anyHelper}.detectSerializer(${readContextName}${allowSkipArg});
          }
          if (!${valueDeclaredType}) {
            ${valueSerializer} = ${anyHelper}.detectSerializer(${readContextName}${allowSkipArg});
          }
        }
        ${
          staticReadDataAlwaysAdvances
            ? ""
            : `
              const ${entryReadAlwaysAdvances} = Boolean(keyIncludeNone) || Boolean(valueIncludeNone) ||
                Boolean(keyTrackingRef) || Boolean(valueTrackingRef) ||
                ${keySerializer}?.readDataAlwaysAdvances === true ||
                ${valueSerializer}?.readDataAlwaysAdvances === true;
              const ${checkpoint} = ${entryReadAlwaysAdvances} ? 0 : ${this.builder.reader.readGetCursor()};
            `
        }
        for (let index = 0; index < chunkSize; index++) {
          let key;
          let value;
          if (keyIncludeNone) {
             key = null;
          } else if (keyTrackingRef) {
            const flag = ${this.builder.reader.readInt8()};
            switch (flag) {
              case ${RefFlags.RefValueFlag}:
                if (${keyDeclaredType}) {
                  ${readKey((x) => `key = ${x}`, "true")}
                } else {
                  if (!${keySerializer}) {
                    ${keySerializer} = ${anyHelper}.detectSerializer(${readContextName}${allowSkipArg});
                  }
                  ${readDynamic(keySerializer, (x) => `key = ${x}`, "true")}
                }
                break;
              case ${RefFlags.RefFlag}:
                key = ${this.builder.referenceResolver.getReadRef(this.builder.reader.readVarUInt32())}
                break;
              case ${RefFlags.NullFlag}:
                key = null;
                break;
              case ${RefFlags.NotNullValueFlag}:
                if (${keyDeclaredType}) {
                  ${readKey((x) => `key = ${x}`, "false")}
                } else {
                  if (!${keySerializer}) {
                    ${keySerializer} = ${anyHelper}.detectSerializer(${readContextName}${allowSkipArg});
                  }
                  ${readDynamic(keySerializer, (x) => `key = ${x}`, "false")}
                }
                break;
            }
          } else {
              if (${keyDeclaredType}) {
                ${readKey((x) => `key = ${x}`, "false")}
              } else {
                if (!${keySerializer}) {
                  ${keySerializer} = ${anyHelper}.detectSerializer(${readContextName}${allowSkipArg});
                }
                ${readDynamic(keySerializer, (x) => `key = ${x}`, "false")}
              }
          }
          
          if (valueIncludeNone) {
            value = null;
          } else if (valueTrackingRef) {
            const flag = ${this.builder.reader.readInt8()};
            switch (flag) {
              case ${RefFlags.RefValueFlag}:
                if (${valueDeclaredType}) {
                  ${readValue((x) => `value = ${x}`, "true")}
                } else {
                  if (!${valueSerializer}) {
                    ${valueSerializer} = ${anyHelper}.detectSerializer(${readContextName}${allowSkipArg});
                  }
                  ${readDynamic(valueSerializer, (x) => `value = ${x}`, "true")}
                }
                break;
              case ${RefFlags.RefFlag}:
                value = ${this.builder.referenceResolver.getReadRef(this.builder.reader.readVarUInt32())}
                break;
              case ${RefFlags.NullFlag}:
                value = null;
                break;
              case ${RefFlags.NotNullValueFlag}:
                if (${valueDeclaredType}) {
                  ${readValue((x) => `value = ${x}`, "false")}
                } else {
                  if (!${valueSerializer}) {
                    ${valueSerializer} = ${anyHelper}.detectSerializer(${readContextName}${allowSkipArg});
                  }
                  ${readDynamic(valueSerializer, (x) => `value = ${x}`, "false")}
                }
                break;
            }
          } else {
            if (${valueDeclaredType}) {
              ${readValue((x) => `value = ${x}`, "false")}
            } else {
              if (!${valueSerializer}) {
                ${valueSerializer} = ${anyHelper}.detectSerializer(${readContextName}${allowSkipArg});
              }
              ${readDynamic(valueSerializer, (x) => `value = ${x}`, "false")}
            }
          }
          
          ${result}.set(
            key,
            value
          );
          ${count}--;
        }
        ${
          staticReadDataAlwaysAdvances
            ? ""
            : `
              if (!${entryReadAlwaysAdvances}) {
                ${readContextName}.settleUnbackedContainerItems(chunkSize, ${checkpoint});
              }
            `
        }
      }
      ${accessor(result)}
    `;
  }

  read(accessor: (expr: string) => string, refState: string): string {
    const anySerializer = this.builder.getExternal(MapAnySerializer.name);
    if (!this.isAny()) {
      return this.readSpecificType(accessor, refState);
    }
    const innerSerializer = (innerTypeInfo: TypeInfo) => {
      return this.scope.declare(
        "map_inner_ser",
        this.builder.typeResolver.serializerExpr(innerTypeInfo, this.builder.resolver),
      );
    };
    const allowSkip = shouldSkipCompatibleRead(this.typeInfo);
    return accessor(
      `new (${anySerializer})(${this.builder.getWriteContextName()}, ${this.builder.getReadContextName()}, ${
        this.typeInfo.options!.key!.typeId! !== TypeId.UNKNOWN
          ? innerSerializer(this.typeInfo.options!.key!)
          : null
      }, ${
        this.typeInfo.options!.value!.typeId !== TypeId.UNKNOWN
          ? innerSerializer(this.typeInfo.options!.value!)
          : null
      }, ${allowSkip}).read(${refState})`,
    );
  }

  getFixedSize(): number {
    return 7;
  }
}

CodegenRegistry.registerExternal(MapAnySerializer);
CodegenRegistry.registerExternal(throwInvalidMapChunkSize);
CodegenRegistry.register(TypeId.MAP, MapSerializerGenerator);
