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
import { TypeId, MaxUInt32 } from "../type";
import { Scope } from "./scope";
import { TypeMeta } from "../meta/TypeMeta";

class EnumSerializerGenerator extends BaseSerializerGenerator {
  typeInfo: TypeInfo;
  typeMeta: TypeMeta | undefined;

  constructor(typeInfo: TypeInfo, builder: CodecBuilder, scope: Scope) {
    super(typeInfo, builder, scope);
    this.typeInfo = typeInfo;
    this.typeMeta =
      typeInfo.typeId === TypeId.NAMED_ENUM && builder.resolver.isCompatible()
        ? TypeMeta.fromTypeInfo(typeInfo, builder.resolver)
        : undefined;
  }

  private getEnumEntries(): Array<[string, string | number]> {
    const enumProps = this.typeInfo.options?.enumProps;
    if (!enumProps) {
      return [];
    }
    return Object.entries(enumProps).filter(([key, value]) => {
      return !(typeof value === "string" && Number.isInteger(Number(key)));
    });
  }

  private useExplicitNumericWireValues(entries: Array<[string, string | number]>): boolean {
    if (entries.length < 1) {
      throw new Error("An enum must contain at least one field");
    }
    const seen = new Set<number>();
    for (const [, value] of entries) {
      if (typeof value === "string") {
        return false;
      }
      if (!Number.isInteger(value) || value > MaxUInt32 || value < 0) {
        throw new Error("Enum value must be a valid uint32");
      }
      if (seen.has(value)) {
        throw new Error("Enum numeric values must be unique");
      }
      seen.add(value);
    }
    return true;
  }

  write(accessor: string): string {
    if (!this.typeInfo.options?.enumProps) {
      return this.builder.writer.writeVarUInt32(accessor);
    }
    const enumEntries = this.getEnumEntries();
    const useExplicitNumericWireValues = this.useExplicitNumericWireValues(enumEntries);
    return `
        ${enumEntries
          .map(([, value], index) => {
            if (typeof value !== "string" && typeof value !== "number") {
              throw new Error("Enum value must be string or number");
            }
            if (typeof value === "number") {
              if (value > MaxUInt32 || value < 0) {
                throw new Error("Enum value must be a valid uint32");
              }
            }
            const safeValue = typeof value === "string" ? CodecBuilder.sourceString(value) : value;
            const wireValue = useExplicitNumericWireValues ? safeValue : index;
            return ` if (${accessor} === ${safeValue}) {
                    ${this.builder.writer.writeVarUInt32(wireValue)}
                }`;
          })
          .join(" else ")}
        else {
            throw new Error("Enum received an unexpected value: " + ${accessor});
        }
    `;
  }

  readTypeInfo(): string {
    const internalTypeId = this.getInternalTypeId();
    const wireTypeId = this.scope.uniqueName("wireTypeId");
    const identityKind = this.typeInfo.identityKind;
    let bodyStmt = "";
    switch (internalTypeId) {
      case TypeId.ENUM:
        bodyStmt = `
          if (${wireTypeId} !== ${TypeId.ENUM}) {
            ${this.builder.typeMetaResolver.readAsymmetricNonEvolvingTypeInfo(wireTypeId, TypeId.ENUM, identityKind)};
          }
        `;
        break;
      case TypeId.TYPED_ENUM: {
        const wireUserTypeId = this.scope.uniqueName("wireUserTypeId");
        bodyStmt = `
          if (${wireTypeId} === ${TypeId.TYPED_ENUM}) {
            const ${wireUserTypeId} = ${this.builder.reader.readVarUint32Small7()};
            if (${wireUserTypeId} !== ${this.typeInfo.userTypeId}) {
              ${this.builder.typeMetaResolver.throwUserTypeIdMismatch(TypeId.TYPED_ENUM, this.typeInfo.userTypeId, wireUserTypeId)};
            }
          } else {
            ${this.builder.typeMetaResolver.readAsymmetricNonEvolvingTypeInfo(wireTypeId, TypeId.TYPED_ENUM, identityKind)};
          }
        `;
        break;
      }
      case TypeId.NAMED_ENUM: {
        const wireNs = this.scope.uniqueName("wireNs");
        const wireName = this.scope.uniqueName("wireName");
        bodyStmt = `
          if (${wireTypeId} === ${TypeId.NAMED_ENUM}) {
            ${
              this.builder.resolver.isCompatible()
                ? `${this.builder.typeMetaResolver.readNamedTypeMeta(
                    TypeId.NAMED_ENUM,
                    this.typeInfo.namespace,
                    this.typeInfo.typeName,
                  )};`
                : `
                  const ${wireNs} = ${this.builder.metaStringResolver.readNamespace()};
                  const ${wireName} = ${this.builder.metaStringResolver.readTypeName()};
                  if (${wireNs} !== ${CodecBuilder.sourceString(this.typeInfo.namespace)} || ${wireName} !== ${CodecBuilder.sourceString(this.typeInfo.typeName)}) {
                    ${this.builder.typeMetaResolver.throwNamedTypeMismatch(TypeId.NAMED_ENUM, this.typeInfo.namespace, this.typeInfo.typeName, wireNs, wireName)};
                  }
                `
            }
          } else {
            ${this.builder.typeMetaResolver.readAsymmetricNonEvolvingTypeInfo(wireTypeId, TypeId.NAMED_ENUM, identityKind)};
          }
        `;
        break;
      }
      default:
        break;
    }
    return `
      const ${wireTypeId} = ${this.builder.reader.readUint8()};
      ${bodyStmt}
    `;
  }

  writeTypeInfo(): string {
    const internalTypeId = this.getInternalTypeId();
    let typeMeta = "";
    let writeUserTypeIdStmt = "";
    switch (internalTypeId) {
      case TypeId.ENUM:
        break;
      case TypeId.TYPED_ENUM:
        writeUserTypeIdStmt = this.builder.writer.writeVarUint32Small7(this.typeInfo.userTypeId);
        break;
      case TypeId.NAMED_ENUM:
        if (this.builder.resolver.isCompatible()) {
          const bytes = this.scope.declare(
            "enumTypeInfoBytes",
            `new Uint8Array([${this.typeMeta!.toBytes().join(",")}])`,
          );
          const ownerTypeInfo = this.typeInfo.named
            ? `${this.builder.typeResolver.getSerializerByName(this.typeInfo.named)}.getTypeInfo()`
            : this.builder.getTypeInfo();
          typeMeta = this.builder.typeMetaResolver.writeTypeMeta(ownerTypeInfo, bytes);
        } else {
          const typeInfo = this.typeInfo;
          const nsBytes = this.scope.declare(
            "nsBytes",
            this.builder.metaStringResolver.encodeNamespace(typeInfo.namespace),
          );
          const typeNameBytes = this.scope.declare(
            "typeNameBytes",
            this.builder.metaStringResolver.encodeTypeName(typeInfo.typeName),
          );
          typeMeta = `
              ${this.builder.metaStringResolver.writeBytes(nsBytes)}
              ${this.builder.metaStringResolver.writeBytes(typeNameBytes)}
            `;
        }
        break;
      default:
        break;
    }
    return ` 
        ${this.builder.writer.writeUint8(this.getTypeId())};
        ${writeUserTypeIdStmt}
        ${typeMeta}
      `;
  }

  read(accessor: (expr: string) => string): string {
    if (!this.typeInfo.options?.enumProps) {
      const result = this.scope.uniqueName("enum_result");
      return `
        const ${result} = ${this.builder.reader.readVarUInt32()};
        ${accessor(result)}
      `;
    }
    const enumEntries = this.getEnumEntries();
    const useExplicitNumericWireValues = this.useExplicitNumericWireValues(enumEntries);
    const enumValue = this.scope.uniqueName("enum_v");
    const result = this.scope.uniqueName("enum_result");
    return `
        const ${enumValue} = ${this.builder.reader.readVarUInt32()};
        let ${result};
        switch(${enumValue}) {
            ${enumEntries
              .map(([, value], index) => {
                if (typeof value !== "string" && typeof value !== "number") {
                  throw new Error("Enum value must be string or number");
                }
                if (typeof value === "number") {
                  if (value > MaxUInt32 || value < 0) {
                    throw new Error("Enum value must be a valid uint32");
                  }
                }
                const safeValue =
                  typeof value === "string" ? CodecBuilder.sourceString(value) : `${value}`;
                const wireValue = useExplicitNumericWireValues ? safeValue : `${index}`;
                return `
                case ${wireValue}:
                    ${result} = ${safeValue};
                    break;
                `;
              })
              .join("\n")}
            default:
                throw new Error("Enum received an unexpected value: " + ${enumValue});
        }
        ${accessor(result)}
    `;
  }

  getFixedSize(): number {
    return 7;
  }

  getLocalTypeMeta(): TypeMeta | undefined {
    this.typeMeta?.getHash();
    return this.typeMeta;
  }
}

CodegenRegistry.register(TypeId.ENUM, EnumSerializerGenerator);
CodegenRegistry.register(TypeId.TYPED_ENUM, EnumSerializerGenerator);
CodegenRegistry.register(TypeId.NAMED_ENUM, EnumSerializerGenerator);
