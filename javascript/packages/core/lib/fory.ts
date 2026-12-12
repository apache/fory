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

import TypeResolver from "./typeResolver";
import {
  ConfigFlags,
  Serializer,
  Config,
  ForyTypeInfoSymbol,
  WithForyClsInfo,
  TypeId,
  TypeIdentityKind,
  CustomSerializer,
} from "./type";
import { containerDeclaresElementTypes, InputType, ResultType, TypeInfo } from "./typeInfo";
import { Gen } from "./gen";
import { PlatformBuffer } from "./platformBuffer";
import { ReadContext, WriteContext } from "./context";

const DEFAULT_DEPTH_LIMIT = 50 as const;
const MIN_DEPTH_LIMIT = 2 as const;
const DEFAULT_MAX_TYPE_FIELDS = 512 as const;
const DEFAULT_MAX_TYPE_META_BYTES = 4096 as const;
const DEFAULT_MAX_SCHEMA_VERSIONS_PER_TYPE = 10 as const;
const DEFAULT_MAX_AVERAGE_SCHEMA_VERSIONS_PER_TYPE = 3 as const;
const DEFAULT_MAX_GRAPH_MEMORY_BYTES = 128 * 1024 * 1024;
const DEFAULT_MAX_UNBACKED_CONTAINER_ITEMS = 8192 as const;
export default class Fory {
  readonly typeResolver: TypeResolver;
  readonly anySerializer: Serializer;
  readonly config: Config;
  readonly writeContext: WriteContext;
  readonly readContext: ReadContext;
  private registrationOpen = true;
  private readonly rootSerializers = new WeakMap<Serializer, (data: any) => PlatformBuffer>();

  private readonly rootDeserializers = new WeakMap<Serializer, (bytes: Uint8Array) => any>();
  private readonly targetRootSerializers = new WeakMap<object, (data: any) => PlatformBuffer>();
  private readonly targetRootDeserializers = new WeakMap<object, (bytes: Uint8Array) => any>();

  constructor(config?: Partial<Config>) {
    this.config = this.initConfig(config);
    const maxDepth = this.config.maxDepth ?? DEFAULT_DEPTH_LIMIT;
    if (!Number.isInteger(maxDepth) || maxDepth < MIN_DEPTH_LIMIT) {
      throw new Error(`maxDepth must be an integer >= ${MIN_DEPTH_LIMIT} but got ${maxDepth}`);
    }
    this.typeResolver = new TypeResolver(this.config);
    this.writeContext = new WriteContext(
      this.typeResolver,
      this.config.hps === undefined ? undefined : { hps: this.config.hps },
    );
    this.readContext = new ReadContext(this.typeResolver, this.config);
    this.typeResolver.bindContexts(this.writeContext, this.readContext);
    this.typeResolver.init();
    this.anySerializer = this.typeResolver.getSerializerById(TypeId.UNKNOWN);
  }

  private initConfig(config: Partial<Config> | undefined) {
    const maxTypeFields = config?.maxTypeFields ?? DEFAULT_MAX_TYPE_FIELDS;
    if (!Number.isSafeInteger(maxTypeFields) || maxTypeFields <= 0) {
      throw new Error(`maxTypeFields must be a positive safe integer but got ${maxTypeFields}`);
    }
    const maxTypeMetaBytes = config?.maxTypeMetaBytes ?? DEFAULT_MAX_TYPE_META_BYTES;
    if (!Number.isSafeInteger(maxTypeMetaBytes) || maxTypeMetaBytes <= 0) {
      throw new Error(
        `maxTypeMetaBytes must be a positive safe integer but got ${maxTypeMetaBytes}`,
      );
    }
    const maxSchemaVersionsPerType =
      config?.maxSchemaVersionsPerType ?? DEFAULT_MAX_SCHEMA_VERSIONS_PER_TYPE;
    if (!Number.isSafeInteger(maxSchemaVersionsPerType) || maxSchemaVersionsPerType <= 0) {
      throw new Error(
        `maxSchemaVersionsPerType must be a positive safe integer but got ${maxSchemaVersionsPerType}`,
      );
    }
    const maxAverageSchemaVersionsPerType =
      config?.maxAverageSchemaVersionsPerType ?? DEFAULT_MAX_AVERAGE_SCHEMA_VERSIONS_PER_TYPE;
    if (
      !Number.isSafeInteger(maxAverageSchemaVersionsPerType) ||
      maxAverageSchemaVersionsPerType <= 0
    ) {
      throw new Error(
        `maxAverageSchemaVersionsPerType must be a positive safe integer but got ${maxAverageSchemaVersionsPerType}`,
      );
    }
    const maxGraphMemoryBytes = config?.maxGraphMemoryBytes ?? DEFAULT_MAX_GRAPH_MEMORY_BYTES;
    if (!Number.isSafeInteger(maxGraphMemoryBytes) || maxGraphMemoryBytes <= 0) {
      throw new Error(
        `maxGraphMemoryBytes must be in range [1, ${Number.MAX_SAFE_INTEGER}] but got ${maxGraphMemoryBytes}`,
      );
    }
    const maxUnbackedContainerItems =
      config?.maxUnbackedContainerItems ?? DEFAULT_MAX_UNBACKED_CONTAINER_ITEMS;
    if (!Number.isSafeInteger(maxUnbackedContainerItems) || maxUnbackedContainerItems < 0) {
      throw new Error(
        `maxUnbackedContainerItems must be in range [0, ${Number.MAX_SAFE_INTEGER}] but got ${maxUnbackedContainerItems}`,
      );
    }
    return {
      ref: Boolean(config?.ref),
      useSliceString: Boolean(config?.useSliceString),
      maxDepth: config?.maxDepth,
      maxGraphMemoryBytes,
      maxUnbackedContainerItems,
      maxTypeFields,
      maxTypeMetaBytes,
      maxSchemaVersionsPerType,
      maxAverageSchemaVersionsPerType,
      hooks: config?.hooks || {},
      compatible: config?.compatible ?? true,
      hps: config?.hps,
    };
  }

  register<T>(
    constructor: new () => T,
    customSerializer: CustomSerializer<T>,
  ): {
    serializer: Serializer;
    serialize(data: InputType<T> | null): PlatformBuffer;
    deserialize(bytes: Uint8Array): ResultType<T>;
  };
  register<T extends TypeInfo>(
    typeInfo: T,
  ): {
    serializer: Serializer;
    serialize(data: InputType<T> | null): PlatformBuffer;
    deserialize(bytes: Uint8Array): ResultType<T>;
  };
  register<T extends new () => any>(
    constructor: T,
  ): {
    serializer: Serializer;
    serialize(data: Partial<InstanceType<T>> | null): PlatformBuffer;
    deserialize(bytes: Uint8Array): InstanceType<T> | null;
  };
  register(constructor: any, customSerializer?: CustomSerializer<any>) {
    if (!this.registrationOpen) {
      throw new Error(
        "Cannot register types after serialization or deserialization has started on this Fory instance",
      );
    }
    let serializer: Serializer;
    if (constructor.prototype?.[ForyTypeInfoSymbol]) {
      const typeInfo: TypeInfo = (constructor.prototype[ForyTypeInfoSymbol] as WithForyClsInfo)
        .structTypeInfo;
      typeInfo.freeze();
      serializer = new Gen(this.typeResolver, {
        creator: constructor,
        customSerializer,
      }).generateSerializer(typeInfo);
      this.typeResolver.registerSerializer(typeInfo, serializer);
    } else {
      const typeInfo = constructor;
      typeInfo.freeze();
      serializer = new Gen(this.typeResolver, {
        customSerializer,
      }).generateSerializer(typeInfo);
      if (!containerDeclaresElementTypes(typeInfo)) {
        // A declared-element container serializer is bound to this
        // registration only; publishing it under the bare container type id
        // would replace the dynamic container serializer.
        this.typeResolver.registerSerializer(typeInfo, serializer);
      }
    }
    return {
      serializer,
      serialize: this.getRootSerializer(serializer),
      deserialize: this.getRootDeserializer(serializer),
    };
  }

  private resolveTargetSerializer(target: Serializer | TypeInfo | (new () => any)): Serializer {
    if (target === this.anySerializer || typeof (target as Serializer)?.readRef === "function") {
      return target as Serializer;
    }
    if (
      !(target instanceof TypeInfo) &&
      typeof target === "function" &&
      target.prototype?.[ForyTypeInfoSymbol]
    ) {
      const typeInfo: TypeInfo = (target.prototype[ForyTypeInfoSymbol] as WithForyClsInfo)
        .structTypeInfo;
      if (typeInfo.identityKind !== TypeIdentityKind.UNBOUND) {
        const registered = this.typeResolver.getSerializerByTypeInfo(typeInfo);
        if (!registered?._initialized) {
          throw new Error(
            `Type ${typeInfo.named || typeInfo.userTypeId} must be registered before first use`,
          );
        }
        return registered;
      }
      return this.typeResolver.getOrGenerateUnboundSerializer(typeInfo, target);
    }
    if (target instanceof TypeInfo) {
      if (
        TypeId.userDefinedType(target.typeId) &&
        target.identityKind !== TypeIdentityKind.UNBOUND
      ) {
        const registered = this.typeResolver.getSerializerByTypeInfo(target);
        if (!registered?._initialized) {
          throw new Error(
            `Type ${target.named || target.userTypeId} must be registered before first use`,
          );
        }
        return registered;
      }
      return this.typeResolver.getOrGenerateUnboundSerializer(target);
    }
    throw new Error("Expected a Fory Serializer, TypeInfo, or decorated class");
  }

  deserialize<T extends TypeInfo>(bytes: Uint8Array, target: T): ResultType<T>;
  deserialize<T extends new () => any>(bytes: Uint8Array, target: T): InstanceType<T> | null;
  deserialize<T = any>(bytes: Uint8Array, serializer?: Serializer): T | null;
  deserialize<T = any>(
    bytes: Uint8Array,
    target: Serializer | TypeInfo | (new () => any) = this.anySerializer,
  ): T | null {
    const cached = this.targetRootDeserializers.get(target);
    if (cached !== undefined) {
      return cached(bytes);
    }
    return this.deserializeSlow(bytes, target);
  }

  private deserializeSlow(bytes: Uint8Array, target: Serializer | TypeInfo | (new () => any)) {
    if (this.registrationOpen) {
      this.registrationOpen = false;
    }
    const serializer = this.resolveTargetSerializer(target);
    const readContext = this.readContext;
    const reader = readContext.reader;
    const rootHeader = ConfigFlags.xlangV2Header;
    const rootDeserializer = (input: Uint8Array) => {
      readContext.reset(input);
      try {
        const bitmap = reader.readUint8();
        if (bitmap !== rootHeader) {
          this.throwInvalidRootHeader(bitmap);
        }
        return serializer.readRef();
      } finally {
        readContext.resetReadDepth();
      }
    };
    this.targetRootDeserializers.set(target, rootDeserializer);
    return rootDeserializer(bytes);
  }

  private throwInvalidRootHeader(bitmap: number): never {
    if ((bitmap & ConfigFlags.protocolGenMask) !== ConfigFlags.protocolGenV2) {
      throw new Error(
        `unsupported protocol generation in root header bitmap 0x${bitmap.toString(16)}`,
      );
    }
    const knownFlags =
      ConfigFlags.protocolGenMask | ConfigFlags.isCrossLanguageFlag | ConfigFlags.isOutOfBandFlag;
    if ((bitmap & ~knownFlags) !== 0) {
      throw new Error(`unsupported root header bitmap 0x${bitmap.toString(16)}`);
    }
    if ((bitmap & ConfigFlags.isCrossLanguageFlag) === 0) {
      throw new Error("support crosslanguage mode only");
    }
    throw new Error("outofband mode is not supported now");
  }

  private getRootSerializer(serializer: Serializer) {
    let rootSerializer = this.rootSerializers.get(serializer);
    if (rootSerializer !== undefined) {
      return rootSerializer;
    }
    const writeContext = this.writeContext;
    const writer = writeContext.writer;
    const rootHeader = ConfigFlags.xlangV2Header;
    rootSerializer = (data: any) => {
      if (this.registrationOpen) {
        this.registrationOpen = false;
      }
      writeContext.reset();
      writer.writeUint8(rootHeader);
      writer.reserve(serializer.fixedSize);
      serializer.writeRef(data);
      return writer.dump();
    };
    this.rootSerializers.set(serializer, rootSerializer);
    return rootSerializer;
  }

  private getRootDeserializer(serializer: Serializer) {
    let rootDeserializer = this.rootDeserializers.get(serializer);
    if (rootDeserializer !== undefined) {
      return rootDeserializer;
    }
    const readContext = this.readContext;
    const reader = readContext.reader;
    const rootSerializer =
      TypeId.userDefinedType(serializer.getTypeId()) ||
      containerDeclaresElementTypes(serializer.getTypeInfo())
        ? serializer
        : this.anySerializer;
    const rootHeader = ConfigFlags.xlangV2Header;
    rootDeserializer = (bytes: Uint8Array) => {
      if (this.registrationOpen) {
        this.registrationOpen = false;
      }
      readContext.reset(bytes);
      try {
        const bitmap = reader.readUint8();
        if (bitmap !== rootHeader) {
          this.throwInvalidRootHeader(bitmap);
        }
        return rootSerializer.readRef();
      } finally {
        readContext.resetReadDepth();
      }
    };
    this.rootDeserializers.set(serializer, rootDeserializer);
    return rootDeserializer;
  }

  serialize<T extends TypeInfo>(data: InputType<T> | null, target: T): PlatformBuffer;
  serialize<T extends new () => any>(
    data: Partial<InstanceType<T>> | null,
    target: T,
  ): PlatformBuffer;
  serialize<T = any>(data: T, serializer?: Serializer): PlatformBuffer;
  serialize<T = any>(
    data: T,
    target: Serializer | TypeInfo | (new () => any) = this.anySerializer,
  ) {
    const cached = this.targetRootSerializers.get(target);
    if (cached !== undefined) {
      return cached(data);
    }
    return this.serializeSlow(data, target);
  }

  private serializeSlow(data: any, target: Serializer | TypeInfo | (new () => any)) {
    if (this.registrationOpen) {
      this.registrationOpen = false;
    }
    const serializer = this.resolveTargetSerializer(target);
    const rootSerializer = this.getRootSerializer(serializer);
    this.targetRootSerializers.set(target, rootSerializer);
    return rootSerializer(data);
  }
}
