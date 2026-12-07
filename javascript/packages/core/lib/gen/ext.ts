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

import { TypeId } from "../type";
import { Scope } from "./scope";
import { CodecBuilder } from "./builder";
import { TypeInfo } from "../typeInfo";
import { CodegenRegistry } from "./router";
import { BaseSerializerGenerator } from "./serializer";
import { TypeMeta } from "../meta/TypeMeta";

const REFERENCE_BYTES = 4;
// Conservative lower bound for generated JavaScript extension/struct owners themselves. Field
// slots are charged separately; this is not a Fory wire header or a V8 layout probe.
const JS_EXT_OBJECT_OWNER_BYTES = 6 * REFERENCE_BYTES;

class ExtSerializerGenerator extends BaseSerializerGenerator {
  typeInfo: TypeInfo;
  typeMeta: TypeMeta;
  serializerExpr: string;
  ownTypeInfoExpr: string;

  constructor(typeInfo: TypeInfo, builder: CodecBuilder, scope: Scope) {
    super(typeInfo, builder, scope);
    this.typeInfo = typeInfo;
    this.typeMeta = TypeMeta.fromTypeInfo(this.typeInfo, this.builder.resolver);
    this.serializerExpr = this.builder.typeResolver.serializerExpr(typeInfo, this.builder.resolver);
    this.ownTypeInfoExpr = `${this.serializerExpr}.getTypeInfo()`;
  }

  private objectGraphBytes(): number {
    return (
      JS_EXT_OBJECT_OWNER_BYTES +
      Object.keys(this.typeInfo.options?.props ?? {}).length * REFERENCE_BYTES
    );
  }

  write(accessor: string): string {
    return `
      ${this.builder.getOptions("customSerializer")}.write(${this.builder.getWriteContextName()}, ${accessor})
    `;
  }

  read(accessor: (expr: string) => string, refState: string): string {
    const result = this.scope.uniqueName("result");
    return `
      ${this.builder.getReadContextName()}.reserveGraphMemory(${this.objectGraphBytes()});
      ${
        this.typeInfo.options!.withConstructor
          ? `
          const ${result} = new ${this.builder.getOptions("creator")}();
        `
          : `
          const ${result} = {};
        `
      }
      ${this.maybeReference(result, refState)}
      ${this.builder.getOptions("customSerializer")}.read(${this.builder.getReadContextName()}, ${result})
      ${accessor(result)}
    `;
  }

  readNoRef(assignStmt: (v: string) => string, refState: string): string {
    const result = this.scope.uniqueName("result");
    return `
      ${this.readTypeInfo()}
      ${this.builder.getReadContextName()}.incReadDepth();
      let ${result};
      ${this.read((v) => `${result} = ${v}`, refState)};
      ${this.builder.getReadContextName()}.decReadDepth();
      ${assignStmt(result)};
    `;
  }

  readTypeInfo(): string {
    const internalTypeId = this.getInternalTypeId();
    const wireTypeId = this.scope.uniqueName("wireTypeId");
    const identityKind = this.typeInfo.identityKind;
    let bodyStmt = "";
    switch (internalTypeId) {
      case TypeId.EXT:
        bodyStmt = `
          if (${wireTypeId} !== ${TypeId.EXT}) {
            ${this.builder.typeMetaResolver.readAsymmetricNonEvolvingTypeInfo(wireTypeId, TypeId.EXT, identityKind)};
          }
        `;
        break;
      case TypeId.TYPED_EXT: {
        const wireUserTypeId = this.scope.uniqueName("wireUserTypeId");
        bodyStmt = `
          if (${wireTypeId} === ${TypeId.TYPED_EXT}) {
            const ${wireUserTypeId} = ${this.builder.reader.readVarUint32Small7()};
            if (${wireUserTypeId} !== ${this.typeInfo.userTypeId}) {
              ${this.builder.typeMetaResolver.throwUserTypeIdMismatch(TypeId.TYPED_EXT, this.typeInfo.userTypeId, wireUserTypeId)};
            }
          } else {
            ${this.builder.typeMetaResolver.readAsymmetricNonEvolvingTypeInfo(wireTypeId, TypeId.TYPED_EXT, identityKind)};
          }
        `;
        break;
      }
      case TypeId.NAMED_EXT: {
        const wireNs = this.scope.uniqueName("wireNs");
        const wireName = this.scope.uniqueName("wireName");
        bodyStmt = `
          if (${wireTypeId} === ${TypeId.NAMED_EXT}) {
            ${
              !this.builder.resolver.isCompatible()
                ? `
                  const ${wireNs} = ${this.builder.metaStringResolver.readNamespace()};
                  const ${wireName} = ${this.builder.metaStringResolver.readTypeName()};
                  if (${wireNs} !== ${CodecBuilder.sourceString(this.typeInfo.namespace)} || ${wireName} !== ${CodecBuilder.sourceString(this.typeInfo.typeName)}) {
                    ${this.builder.typeMetaResolver.throwNamedTypeMismatch(TypeId.NAMED_EXT, this.typeInfo.namespace, this.typeInfo.typeName, wireNs, wireName)};
                  }
                `
                : `${this.builder.typeMetaResolver.readNamedTypeMeta(
                    TypeId.NAMED_EXT,
                    this.typeInfo.namespace,
                    this.typeInfo.typeName,
                    "serializer",
                  )};`
            }
          } else {
            ${this.builder.typeMetaResolver.readAsymmetricNonEvolvingTypeInfo(wireTypeId, TypeId.NAMED_EXT, identityKind)};
          }
        `;
        break;
      }
    }
    return `
      const ${wireTypeId} = ${this.builder.reader.readUint8()};
      ${bodyStmt}
    `;
  }

  readEmbed() {
    const scope = this.scope;
    const builder = this.builder;
    const serializerExpr = this.serializerExpr;
    return new Proxy(
      {},
      {
        get: (target, prop: string) => {
          if (prop === "readWithDepth") {
            return (accessor: (expr: string) => string, refState: string) => {
              const name = scope.declare("ext_ser", serializerExpr);
              const result = scope.uniqueName("result");
              return `
                ${builder.getReadContextName()}.incReadDepth();
                let ${result} = ${name}.read(${refState});
                ${builder.getReadContextName()}.decReadDepth();
                ${accessor(result)};
              `;
            };
          }
          return (accessor: (expr: string) => string, ...args: string[]) => {
            const name = scope.declare("ext_ser", serializerExpr);
            return accessor(`${name}.${prop}(${args.join(",")})`);
          };
        },
      },
    );
  }

  writeEmbed() {
    return new Proxy(
      {},
      {
        get: (target, prop: string) => {
          return (accessor: string) => {
            const name = this.scope.declare("ext_ser", this.serializerExpr);
            return `${name}.${prop}(${accessor})`;
          };
        },
      },
    );
  }

  writeTypeInfo(): string {
    const internalTypeId = this.getInternalTypeId();
    let typeMeta = "";
    let writeUserTypeIdStmt = "";
    switch (internalTypeId) {
      case TypeId.EXT:
        break;
      case TypeId.TYPED_EXT:
        writeUserTypeIdStmt = this.builder.writer.writeVarUint32Small7(this.typeInfo.userTypeId);
        break;
      case TypeId.NAMED_EXT:
        if (!this.builder.resolver.isCompatible()) {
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
        } else {
          const bytes = this.scope.declare(
            "typeInfoBytes",
            `new Uint8Array([${this.typeMeta.toBytes().join(",")}])`,
          );
          typeMeta = this.builder.typeMetaResolver.writeTypeMeta(this.builder.getTypeInfo(), bytes);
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

  getFixedSize(): number {
    return 5;
  }

  getHash(): string {
    return "0";
  }

  getLocalTypeMeta(): TypeMeta | undefined {
    if (this.typeInfo.typeId !== TypeId.NAMED_EXT || !this.builder.resolver.isCompatible()) {
      return undefined;
    }
    this.typeMeta.getHash();
    return this.typeMeta;
  }
}

CodegenRegistry.register(TypeId.EXT, ExtSerializerGenerator);
CodegenRegistry.register(TypeId.TYPED_EXT, ExtSerializerGenerator);
CodegenRegistry.register(TypeId.NAMED_EXT, ExtSerializerGenerator);
