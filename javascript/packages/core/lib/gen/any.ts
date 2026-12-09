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
import { BaseSerializerGenerator } from "./serializer";
import { CodegenRegistry } from "./router";
import { RefFlags, Serializer, TypeId } from "../type";
import { Scope } from "./scope";
import { ReadContext, WriteContext } from "../context";
import { shouldSkipCompatibleRead } from "../compatible/field";

function buildNamedTypeKey(ns: string, typeName: string) {
  return `${ns}$${typeName}`;
}

type TypeMetaReadContext = {
  readTypeMetaSerializer(expectedWireTypeId: number, allowSkipUnbound?: boolean): Serializer;
};

function readCheckedTypeMetaSerializer(
  readContext: ReadContext,
  expectedWireTypeId: number,
  allowSkipUnbound = false,
) {
  return (readContext as unknown as TypeMetaReadContext).readTypeMetaSerializer(
    expectedWireTypeId,
    allowSkipUnbound,
  );
}

export class AnyHelper {
  static detectSerializer(readContext: ReadContext, allowSkipUnbound = false) {
    const reader = readContext.reader;
    const typeResolver = readContext.typeResolver;
    const typeId = reader.readUint8();
    let userTypeId = -1;
    if (TypeId.needsUserTypeId(typeId)) {
      userTypeId = reader.readVarUint32Small7();
    }
    let serializer: Serializer | undefined;

    switch (typeId) {
      case TypeId.COMPATIBLE_STRUCT:
        serializer = readCheckedTypeMetaSerializer(readContext, typeId, allowSkipUnbound);
        break;
      case TypeId.ENUM:
        if (!allowSkipUnbound) {
          throw new Error(
            `Cannot dynamically deserialize UNBOUND typeId ${typeId} without a declared target type`,
          );
        }
        serializer = typeResolver.getSerializerById(TypeId.ENUM);
        break;
      case TypeId.STRUCT:
      case TypeId.EXT:
      case TypeId.UNION:
        throw new Error(
          `Cannot dynamically deserialize UNBOUND typeId ${typeId} without a declared target type`,
        );
      case TypeId.TYPED_ENUM:
        serializer = typeResolver.getSerializerById(typeId, userTypeId);
        if (!serializer && allowSkipUnbound) {
          serializer = typeResolver.getSerializerById(TypeId.ENUM);
        }
        break;
      case TypeId.NAMED_ENUM:
      case TypeId.NAMED_UNION:
      case TypeId.NAMED_EXT:
      case TypeId.NAMED_STRUCT:
        if (readContext.isCompatible()) {
          serializer = readCheckedTypeMetaSerializer(readContext, typeId, allowSkipUnbound);
        } else {
          const ns = readContext.readNamespace();
          const typeName = readContext.readTypeName();
          serializer = typeResolver.getSerializerByName(buildNamedTypeKey(ns, typeName));
          if (!serializer && allowSkipUnbound && typeId === TypeId.NAMED_ENUM) {
            serializer = typeResolver.getSerializerById(TypeId.ENUM);
          }
        }
        break;
      case TypeId.LIST:
      case TypeId.SET:
      case TypeId.MAP:
        serializer = allowSkipUnbound
          ? typeResolver.getSkipContainerSerializer(typeId)
          : typeResolver.getSerializerById(typeId, userTypeId);
        break;
      default:
        serializer = typeResolver.getSerializerById(typeId, userTypeId);
        break;
    }
    if (!serializer) {
      throw new Error(`can't find implements of typeId: ${typeId}`);
    }
    return serializer;
  }

  static getSerializer(writeContext: WriteContext, v: any) {
    if (v === null || v === undefined) {
      throw new Error("can not guess the type of null or undefined");
    }

    const serializer = writeContext.typeResolver.getSerializerByData(v);
    if (!serializer) {
      throw new Error(`Failed to detect the Fory serializer from JavaScript type: ${typeof v}`);
    }
    writeContext.writer.reserve(serializer.fixedSize);
    return serializer;
  }
}

class AnySerializerGenerator extends BaseSerializerGenerator {
  typeInfo: TypeInfo;
  detectedSerializer: string;
  writerSerializer: string;
  constructor(typeInfo: TypeInfo, builder: CodecBuilder, scope: Scope) {
    super(typeInfo, builder, scope);
    this.typeInfo = typeInfo;
    this.detectedSerializer = this.scope.declareVar("detectedSerializer", "null");
    this.writerSerializer = this.scope.declareVar("writerSerializer", "null");
  }

  write(accessor: string): string {
    return `
      ${this.writerSerializer}.write(${accessor});;
    `;
  }

  writeRef(accessor: string): string {
    return `
      if (${accessor} === null || ${accessor} === undefined) {
        ${this.builder.writer.writeInt8(RefFlags.NullFlag)}
      } else {
        ${this.writerSerializer} = ${this.builder.getExternal(AnyHelper.name)}.getSerializer(${this.builder.getWriteContextName()}, ${accessor});
        ${this.writerSerializer}.writeRef(${accessor});
      }
    `;
  }

  writeTypeInfo(accessor: string): string {
    return `
      ${this.writerSerializer} = ${this.builder.getExternal(AnyHelper.name)}.getSerializer(${this.builder.getWriteContextName()}, ${accessor});
      ${this.writerSerializer}.writeTypeInfo();
    `;
  }

  readTypeInfo(): string {
    const allowSkip = shouldSkipCompatibleRead(this.typeInfo) ? ", true" : "";
    return `
      ${this.detectedSerializer} = ${this.builder.getExternal(AnyHelper.name)}.detectSerializer(${this.builder.getReadContextName()}${allowSkip});
    `;
  }

  read(assignStmt: (v: string) => string, refState: string): string {
    return assignStmt(`${this.detectedSerializer}.read(${refState});`);
  }

  getFixedSize(): number {
    return 11;
  }
}

CodegenRegistry.register(TypeId.UNKNOWN, AnySerializerGenerator);
CodegenRegistry.registerExternal(AnyHelper);
