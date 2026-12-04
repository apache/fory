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
import { RefFlags, TypeId, TypeIdentityKind } from "../type";
import { Scope } from "./scope";
import { AnyHelper } from "./any";
import { TypeMeta } from "../meta/TypeMeta";

class UnionSerializerGenerator extends BaseSerializerGenerator {
  typeInfo: TypeInfo;
  typeMeta: TypeMeta | undefined;
  detectedSerializer: string;
  writerSerializer: string;
  caseTypesVar: string;
  caseGenerators = new Map<string, SerializerGenerator>();

  constructor(typeInfo: TypeInfo, builder: CodecBuilder, scope: Scope) {
    super(typeInfo, builder, scope);
    this.typeInfo = typeInfo;
    this.typeMeta =
      typeInfo.typeId === TypeId.NAMED_UNION && builder.resolver.isCompatible()
        ? TypeMeta.fromTypeInfo(typeInfo, builder.resolver)
        : undefined;
    this.detectedSerializer = this.scope.declareVar("detectedSerializer", "null");
    this.writerSerializer = this.scope.declareVar("writerSerializer", "null");

    // Build case-to-type mapping from typeInfo.options.cases
    const cases = typeInfo.options?.cases;
    if (cases) {
      const caseEntries: string[] = [];
      for (const [caseIdx, caseTypeInfo] of Object.entries(cases)) {
        const ti = caseTypeInfo as TypeInfo;
        const isUnbound =
          TypeId.userDefinedType(ti._typeId) && ti.identityKind === TypeIdentityKind.UNBOUND;
        const unboundSlot = isUnbound ? this.builder.resolver.getUnboundSlot(ti) : -1;
        const isNamed = ti.identityKind === TypeIdentityKind.BY_NAME;
        const named = isNamed ? CodecBuilder.sourceString(ti.named) : "null";
        caseEntries.push(
          `${caseIdx}: { typeId: ${ti.typeId}, userTypeId: ${ti.userTypeId ?? -1}, named: ${named}, unboundSlot: ${unboundSlot} }`,
        );
        this.caseGenerators.set(
          caseIdx,
          CodegenRegistry.newGeneratorByTypeInfo(ti, this.builder, this.scope),
        );
      }
      this.caseTypesVar = this.scope.declareVar("caseTypes", `{ ${caseEntries.join(", ")} }`);
    } else {
      this.caseTypesVar = this.scope.declareVar("caseTypes", "null");
    }
  }

  needToWriteRef(): boolean {
    return false;
  }

  private writeCaseValue(caseGenerator: SerializerGenerator, unionValue: string) {
    const existsId = this.scope.uniqueName("existsId");
    const caseWriter = caseGenerator.writeEmbed();
    if (caseGenerator.needToWriteRef()) {
      return `
        const ${existsId} = ${this.builder.referenceResolver.getWrittenRefId(unionValue)};
        if (typeof ${existsId} === "number") {
          ${this.builder.writer.writeInt8(RefFlags.RefFlag)}
          ${this.builder.writer.writeVarUInt32(existsId)}
        } else {
          ${this.builder.writer.writeInt8(RefFlags.RefValueFlag)}
          ${this.builder.referenceResolver.writeRef(unionValue)}
          ${caseWriter.writeNoRef(unionValue)}
        }
      `;
    }
    return `
      ${this.builder.writer.writeInt8(RefFlags.NotNullValueFlag)}
      ${caseWriter.writeNoRef(unionValue)}
    `;
  }

  private writeDynamicCaseValue(unionValue: string, caseInfo: string) {
    return `
      if (${caseInfo}) {
        ${this.writerSerializer} = ${caseInfo}.unboundSlot >= 0
          ? ${this.builder.getTypeResolverName()}.getSerializerByUnboundSlot(${caseInfo}.unboundSlot)
          : ${caseInfo}.named
            ? ${this.builder.getTypeResolverName()}.getSerializerByName(${caseInfo}.named)
            : ${this.builder.getTypeResolverName()}.getSerializerById(${caseInfo}.typeId, ${caseInfo}.userTypeId);
      } else {
        ${this.writerSerializer} = ${this.builder.getExternal(AnyHelper.name)}.getSerializer(${this.builder.getWriteContextName()}, ${unionValue});
      }
      if (${this.writerSerializer}.needToWriteRef()) {
        const existsId = ${this.builder.referenceResolver.getWrittenRefId(unionValue)};
        if (typeof existsId === "number") {
          ${this.builder.writer.writeInt8(RefFlags.RefFlag)}
          ${this.builder.writer.writeVarUInt32("existsId")}
        } else {
          ${this.builder.writer.writeInt8(RefFlags.RefValueFlag)}
          ${this.builder.referenceResolver.writeRef(unionValue)}
          ${this.writerSerializer}.writeTypeInfo();
          ${this.writerSerializer}.write(${unionValue});
        }
      } else {
        ${this.builder.writer.writeInt8(RefFlags.NotNullValueFlag)}
        ${this.writerSerializer}.writeTypeInfo();
        ${this.writerSerializer}.write(${unionValue});
      }
    `;
  }

  private writeDeclaredCases(caseIndex: string, unionValue: string, caseInfo: string) {
    if (this.caseGenerators.size === 0) {
      return this.writeDynamicCaseValue(unionValue, caseInfo);
    }
    const caseStatements = Array.from(this.caseGenerators.entries()).map(
      ([caseIdx, caseGenerator]) => `
      case ${caseIdx}:
        ${this.writeCaseValue(caseGenerator, unionValue)}
        break;
    `,
    );
    return `
      if (${caseInfo}) {
        switch (${caseIndex}) {
          ${caseStatements.join("\n")}
          default:
            ${this.writeDynamicCaseValue(unionValue, caseInfo)}
        }
      } else {
        ${this.writeDynamicCaseValue(unionValue, caseInfo)}
      }
    `;
  }

  write(accessor: string): string {
    const caseIndex = this.scope.uniqueName("caseIndex");
    const unionValue = this.scope.uniqueName("unionValue");
    const caseInfo = this.scope.uniqueName("caseInfo");
    return `
      const ${caseIndex} = ${accessor} && ${accessor}.case != null ? ${accessor}.case : 0;
      ${this.builder.writer.writeVarUInt32(caseIndex)}
      const ${unionValue} = ${accessor} && ${accessor}.value != null ? ${accessor}.value : null;
      if (${unionValue} === null || ${unionValue} === undefined) {
        ${this.builder.writer.writeInt8(RefFlags.NullFlag)}
      } else {
        const ${caseInfo} = ${this.caseTypesVar} ? ${this.caseTypesVar}[${caseIndex}] : null;
        ${this.writeDeclaredCases(caseIndex, unionValue, caseInfo)}
      }
    `;
  }

  private readDynamicCaseValue(unionValue: string, refFlag: string) {
    return `
      ${this.detectedSerializer} = ${this.builder.getExternal(AnyHelper.name)}.detectSerializer(${this.builder.getReadContextName()});
      ${this.builder.getReadContextName()}.incReadDepth();
      ${unionValue} = ${this.detectedSerializer}.read(${refFlag} === ${RefFlags.RefValueFlag});
      ${this.builder.getReadContextName()}.decReadDepth();
    `;
  }

  private readDeclaredCases(
    caseIndex: string,
    unionValue: string,
    refFlag: string,
    caseInfo: string,
  ) {
    if (this.caseGenerators.size === 0) {
      return this.readDynamicCaseValue(unionValue, refFlag);
    }
    const caseStatements = Array.from(this.caseGenerators.entries()).map(
      ([caseIdx, caseGenerator]) => `
      case ${caseIdx}:
        ${caseGenerator.readEmbed().readNoRef((v: string) => `${unionValue} = ${v}`, `${refFlag} === ${RefFlags.RefValueFlag}`)}
        break;
    `,
    );
    return `
      const ${caseInfo} = ${this.caseTypesVar} ? ${this.caseTypesVar}[${caseIndex}] : null;
      if (${caseInfo}) {
        switch (${caseIndex}) {
          ${caseStatements.join("\n")}
          default:
            ${this.readDynamicCaseValue(unionValue, refFlag)}
        }
      } else {
        ${this.readDynamicCaseValue(unionValue, refFlag)}
      }
    `;
  }

  read(assignStmt: (v: string) => string, refState: string): string {
    const caseIndex = this.scope.uniqueName("caseIndex");
    const refFlag = this.scope.uniqueName("refFlag");
    const unionValue = this.scope.uniqueName("unionValue");
    const caseInfo = this.scope.uniqueName("caseInfo");
    const result = this.scope.uniqueName("result");
    return `
      const ${caseIndex} = ${this.builder.reader.readVarUInt32()};
      const ${refFlag} = ${this.builder.reader.readInt8()};
      const ${result} = { case: ${caseIndex}, value: null };
      ${this.maybeReference(result, refState)}
      let ${unionValue} = null;
      switch (${refFlag}) {
        case ${RefFlags.NullFlag}:
          ${unionValue} = null;
          break;
        case ${RefFlags.RefFlag}:
          ${unionValue} = ${this.builder.referenceResolver.getReadRef(this.builder.reader.readVarUInt32())};
          break;
        case ${RefFlags.NotNullValueFlag}:
        case ${RefFlags.RefValueFlag}:
          ${this.readDeclaredCases(caseIndex, unionValue, refFlag, caseInfo)}
          break;
      }
      ${result}.value = ${unionValue};
      ${assignStmt(result)}
    `;
  }

  writeTypeInfo(): string {
    const internalTypeId = this.typeInfo._typeId;
    let writeUserTypeIdStmt = "";
    let typeMeta = "";
    switch (internalTypeId) {
      case TypeId.UNION:
        break;
      case TypeId.TYPED_UNION:
        writeUserTypeIdStmt = this.builder.writer.writeVarUint32Small7(this.typeInfo.userTypeId);
        break;
      case TypeId.NAMED_UNION:
        if (this.builder.resolver.isCompatible()) {
          const bytes = this.scope.declare(
            "unionTypeInfoBytes",
            `new Uint8Array([${this.typeMeta!.toBytes().join(",")}])`,
          );
          const serializerExpr = `${this.builder.getTypeResolverName()}.getSerializerByName(${CodecBuilder.sourceString(this.typeInfo.named!)})`;
          typeMeta = this.builder.typeMetaResolver.writeTypeMeta(
            `${serializerExpr}.getTypeInfo()`,
            bytes,
          );
        } else {
          const nsBytes = this.scope.declare(
            "unionNsBytes",
            this.builder.metaStringResolver.encodeNamespace(this.typeInfo.namespace),
          );
          const typeNameBytes = this.scope.declare(
            "unionTypeNameBytes",
            this.builder.metaStringResolver.encodeTypeName(this.typeInfo.typeName),
          );
          typeMeta = `
            ${this.builder.metaStringResolver.writeBytes(nsBytes)}
            ${this.builder.metaStringResolver.writeBytes(typeNameBytes)}
          `;
        }
        break;
    }
    return `
      ${this.builder.writer.writeUint8(this.getTypeId())};
      ${writeUserTypeIdStmt}
      ${typeMeta}
    `;
  }

  readTypeInfo(): string {
    const internalTypeId = this.typeInfo._typeId;
    const wireTypeId = this.scope.uniqueName("wireTypeId");
    const identityKind = this.typeInfo.identityKind;
    let bodyStmt = "";
    switch (internalTypeId) {
      case TypeId.UNION:
        bodyStmt = `
          if (${wireTypeId} !== ${TypeId.UNION}) {
            ${this.builder.typeMetaResolver.readAsymmetricNonEvolvingTypeInfo(wireTypeId, TypeId.UNION, identityKind)};
          }
        `;
        break;
      case TypeId.TYPED_UNION: {
        const wireUserTypeId = this.scope.uniqueName("wireUserTypeId");
        bodyStmt = `
          if (${wireTypeId} === ${TypeId.TYPED_UNION}) {
            const ${wireUserTypeId} = ${this.builder.reader.readVarUint32Small7()};
            if (${wireUserTypeId} !== ${this.typeInfo.userTypeId}) {
              ${this.builder.typeMetaResolver.throwUserTypeIdMismatch(TypeId.TYPED_UNION, this.typeInfo.userTypeId, wireUserTypeId)};
            }
          } else {
            ${this.builder.typeMetaResolver.readAsymmetricNonEvolvingTypeInfo(wireTypeId, TypeId.TYPED_UNION, identityKind)};
          }
        `;
        break;
      }
      case TypeId.NAMED_UNION: {
        const wireNs = this.scope.uniqueName("wireNs");
        const wireName = this.scope.uniqueName("wireName");
        bodyStmt = `
          if (${wireTypeId} === ${TypeId.NAMED_UNION}) {
            ${
              this.builder.resolver.isCompatible()
                ? `${this.builder.typeMetaResolver.readNamedTypeMeta(
                    TypeId.NAMED_UNION,
                    this.typeInfo.namespace,
                    this.typeInfo.typeName,
                  )};`
                : `
                  const ${wireNs} = ${this.builder.metaStringResolver.readNamespace()};
                  const ${wireName} = ${this.builder.metaStringResolver.readTypeName()};
                  if (${wireNs} !== ${CodecBuilder.sourceString(this.typeInfo.namespace)} || ${wireName} !== ${CodecBuilder.sourceString(this.typeInfo.typeName)}) {
                    ${this.builder.typeMetaResolver.throwNamedTypeMismatch(TypeId.NAMED_UNION, this.typeInfo.namespace, this.typeInfo.typeName, wireNs, wireName)};
                  }
                `
            }
          } else {
            ${this.builder.typeMetaResolver.readAsymmetricNonEvolvingTypeInfo(wireTypeId, TypeId.NAMED_UNION, identityKind)};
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

  getFixedSize(): number {
    return 12;
  }

  getTypeId() {
    return this.typeInfo._typeId;
  }

  getLocalTypeMeta(): TypeMeta | undefined {
    this.typeMeta?.getHash();
    return this.typeMeta;
  }
}

CodegenRegistry.register(TypeId.UNION, UnionSerializerGenerator);
CodegenRegistry.register(TypeId.TYPED_UNION, UnionSerializerGenerator);
CodegenRegistry.register(TypeId.NAMED_UNION, UnionSerializerGenerator);
