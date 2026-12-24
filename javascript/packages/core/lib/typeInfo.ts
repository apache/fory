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

import { ForyTypeInfoSymbol, TypeId, TypeIdentityKind } from "./type";
import { BFloat16Array } from "./types/bfloat16";
import { BoolArray } from "./types/boolArray";
import { Float16Array } from "./types/float16";
import { Decimal } from "./types/decimal";

const targetFields = new WeakMap<new () => any, { [key: string]: TypeInfo }>();
export const MAX_FIELD_ID = (1 << 29) - 1;

/**
 * Whether this container TypeInfo declares concrete element types instead of
 * dynamic `any` elements. Such a TypeInfo is a usage schema for one
 * registration: it needs its own generated serializer and must not replace
 * the dynamic container serializer in the type-id keyed registry.
 */
export function containerDeclaresElementTypes(typeInfo: TypeInfo): boolean {
  if (typeInfo.typeId === TypeId.LIST) {
    const inner = typeInfo.options?.inner;
    return inner !== undefined && inner.typeId !== TypeId.UNKNOWN;
  }
  if (typeInfo.typeId === TypeId.SET) {
    const inner = typeInfo.options?.key;
    return inner !== undefined && inner.typeId !== TypeId.UNKNOWN;
  }
  if (typeInfo.typeId === TypeId.MAP) {
    const key = typeInfo.options?.key;
    const value = typeInfo.options?.value;
    return (
      (key !== undefined && key.typeId !== TypeId.UNKNOWN) ||
      (value !== undefined && value.typeId !== TypeId.UNKNOWN)
    );
  }
  return false;
}

export function checkFieldId(fieldId: number) {
  if (Number.isFinite(fieldId) && fieldId < 0) {
    throw new Error("field id must be non-negative");
  }
  if (!Number.isFinite(fieldId) || !Number.isInteger(fieldId)) {
    throw new Error("field id must be a finite integer");
  }
  if (fieldId > MAX_FIELD_ID) {
    throw new Error(`field id must not exceed ${MAX_FIELD_ID}`);
  }
}

const addField = (target: new () => any, key: string, des: TypeInfo) => {
  if (!targetFields.has(target)) {
    targetFields.set(target, Object.create(null));
  }
  targetFields.get(target)![key] = des;
};

const resolveNameParts = (namespace: string | undefined, typeName: string) => {
  let resolvedNamespace = namespace;
  let resolvedTypeName = typeName;
  if (resolvedNamespace === undefined) {
    const lastDot = typeName.lastIndexOf(".");
    if (lastDot >= 0) {
      resolvedNamespace = typeName.slice(0, lastDot);
      resolvedTypeName = typeName.slice(lastDot + 1);
    }
  }
  if (!resolvedTypeName) {
    throw new Error("type name should include a non-empty type name");
  }
  return {
    namespace: resolvedNamespace || "",
    typeName: resolvedTypeName,
  };
};

// eslint-disable-next-line
class ExtensibleFunction extends Function {
  constructor(f: (target: any, key?: string | { name?: string }) => void) {
    super();
    return Object.setPrototypeOf(f, new.target.prototype);
  }
}

interface TypeInfoOptions {
  props?: { [key: string]: TypeInfo };
  fieldEntries?: Array<{ key: string; typeInfo: TypeInfo }>;
  preserveFieldOrder?: boolean;
  withConstructor?: boolean;
  creator?: Function;
  key?: TypeInfo;
  value?: TypeInfo;
  inner?: TypeInfo;
  enumProps?: { [key: string]: number };
  cases?: { [caseIndex: number]: TypeInfo };
  scalarEncoding?: ScalarEncoding;
}

function isTypeInfoRecord(value: unknown): value is Record<string, TypeInfo> {
  if (typeof value !== "object" || value === null) {
    return false;
  }
  const values = Object.values(value);
  return values.length > 0 && values.every((v) => v instanceof TypeInfo);
}

function isEnumNameInfoObject(
  value: unknown,
): value is { typeId?: number; namespace?: string; typeName?: string } {
  if (typeof value !== "object" || value === null) {
    return false;
  }
  const keys = Object.keys(value);
  if (keys.length === 0) {
    return true;
  }
  for (const key of keys) {
    if (key !== "typeId" && key !== "namespace" && key !== "typeName") {
      return false;
    }
  }
  const obj = value as { typeId?: unknown; namespace?: unknown; typeName?: unknown };
  if ("typeName" in obj || "namespace" in obj) {
    return (
      (obj.typeName === undefined || typeof obj.typeName === "string") &&
      (obj.namespace === undefined || typeof obj.namespace === "string")
    );
  }
  return typeof obj.typeId === "number";
}

/**
 * T is for type matching
 */
// eslint-disable-next-line
export class TypeInfo<T = unknown> extends ExtensibleFunction {
  dynamicTypeId = -1;
  named = "";
  namespace = "";
  typeName = "";
  userTypeId = -1;
  identityKind: TypeIdentityKind = TypeIdentityKind.UNBOUND;
  evolving = true;
  options?: TypeInfoOptions;
  _typeId: number;
  nullable: boolean = false;
  schemaOwner: TypeInfo;

  setNullable(v: boolean) {
    this.nullable = v;
    return this;
  }
  trackingRef?: boolean;
  setTrackingRef(v: boolean) {
    this.trackingRef = v;
    return this;
  }
  id = -1;
  setId(v: number) {
    checkFieldId(v);
    this.id = v;
    return this;
  }
  dynamic?: Dynamic;
  setDynamic(v: Dynamic) {
    this.dynamic = v;
    return this;
  }

  initMeta(target: new () => any) {
    if (!target.prototype) {
      target.prototype = {};
    }
    if (!this.options) {
      this.options = {};
    }
    this.options!.withConstructor = true;
    this.options!.creator = target;
    const props = this.options!.props ?? (this.options!.props = Object.create(null));
    Object.assign(props, targetFields.get(target) || {});
    const that = this;
    Object.defineProperties(target.prototype, {
      [ForyTypeInfoSymbol]: {
        get() {
          return {
            structTypeInfo: that,
          };
        },
        enumerable: false,
        set(_) {
          throw new Error("fory type info is readonly");
        },
      },
    });
  }

  public freeze() {
    Object.defineProperties(this, {
      named: { writable: false, configurable: false },
      namespace: { writable: false, configurable: false },
      typeName: { writable: false, configurable: false },
      userTypeId: { writable: false, configurable: false },
      identityKind: { writable: false, configurable: false },
      evolving: { writable: false, configurable: false },
      options: { writable: false, configurable: false },
      _typeId: { writable: false, configurable: false },
      nullable: { writable: false, configurable: false },
      schemaOwner: { writable: false, configurable: false },
    });
    Object.freeze(this.options);
    if (this.options?.props) {
      Object.freeze(this.options!.props);
    }
    if (this.options?.enumProps) {
      Object.freeze(this.options!.enumProps);
    }
  }

  public constructor(typeId: number, userTypeId = -1) {
    super(function (target: any, key?: string | { name?: string }) {
      if (key === undefined) {
        that.initMeta(target);
      } else {
        const keyString = typeof key === "string" ? key : key?.name;
        if (!keyString) {
          throw new Error("Decorators can only be placed on classes and fields");
        }
        addField(target.constructor, keyString, that);
      }
    });
    // eslint-disable-next-line
    const that = this;
    if (userTypeId !== -1) {
      if (!Number.isInteger(userTypeId) || userTypeId < 0 || userTypeId > 0xfffffffe) {
        throw new Error("userTypeId must be in range [0, 0xfffffffe]");
      }
      this.identityKind = TypeIdentityKind.BY_ID;
    } else if (TypeId.isNamedType(typeId)) {
      this.identityKind = TypeIdentityKind.BY_NAME;
    }
    this._typeId = typeId;
    this.userTypeId = userTypeId;
    this.schemaOwner = this;
  }

  clone() {
    const result = new TypeInfo(this._typeId, this.userTypeId);
    result.named = this.named;
    result.namespace = this.namespace;
    result.typeName = this.typeName;
    result.identityKind = this.identityKind;
    result.evolving = this.evolving;
    result.options = { ...this.options };
    result.dynamicTypeId = this.dynamicTypeId;
    result.nullable = this.nullable;
    result.trackingRef = this.trackingRef;
    result.id = this.id;
    result.dynamic = this.dynamic;
    result.schemaOwner = this.schemaOwner;
    return result;
  }

  get typeId() {
    return this._typeId;
  }

  isNamedType() {
    return this.identityKind === TypeIdentityKind.BY_NAME;
  }

  isRegistered() {
    return this.identityKind !== TypeIdentityKind.UNBOUND;
  }

  static fromNonParam<T>(typeId: number) {
    return new TypeInfo<{
      type: T;
    }>(typeId);
  }

  static fromExt<T = any>(
    nameInfo?:
      | {
          typeId?: number;
          namespace?: string;
          typeName?: string;
          withConstructor?: boolean;
        }
      | string
      | number,
    {
      withConstructor = false,
    }: {
      withConstructor?: boolean;
    } = {},
  ) {
    let typeId: number | undefined;
    let namespace: string | undefined;
    let typeName: string | undefined;
    let resolvedWithConstructor = withConstructor;
    if (typeof nameInfo === "string") {
      typeName = nameInfo;
    } else if (typeof nameInfo === "number") {
      typeId = nameInfo;
    } else if (nameInfo !== undefined) {
      namespace = nameInfo.namespace;
      typeName = nameInfo.typeName;
      typeId = nameInfo.typeId;
      if (nameInfo.withConstructor !== undefined) {
        resolvedWithConstructor = nameInfo.withConstructor;
      }
    }
    if (typeId !== undefined && (typeName !== undefined || namespace !== undefined)) {
      throw new Error(`type name ${typeName} and id ${typeId} should not be set at the same time`);
    }
    if (namespace !== undefined && !typeName) {
      throw new Error("type name should include a non-empty type name");
    }
    let finalTypeId: number;
    let userTypeId = -1;
    let identityKind = TypeIdentityKind.UNBOUND;
    if (typeId !== undefined) {
      finalTypeId = TypeId.TYPED_EXT;
      userTypeId = typeId;
      identityKind = TypeIdentityKind.BY_ID;
    } else if (typeName !== undefined) {
      const resolved = resolveNameParts(namespace, typeName);
      namespace = resolved.namespace;
      typeName = resolved.typeName;
      finalTypeId = TypeId.NAMED_EXT;
      identityKind = TypeIdentityKind.BY_NAME;
    } else {
      finalTypeId = TypeId.EXT;
    }
    const typeInfo = new TypeInfo<T>(finalTypeId, userTypeId);
    typeInfo.identityKind = identityKind;
    typeInfo.options = {
      withConstructor: resolvedWithConstructor,
    };
    typeInfo.namespace = namespace || "";
    typeInfo.typeName = identityKind === TypeIdentityKind.BY_NAME ? typeName! : "";
    typeInfo.named =
      identityKind === TypeIdentityKind.BY_NAME ? `${typeInfo.namespace}$${typeInfo.typeName}` : "";
    return typeInfo as TypeInfo<T>;
  }

  static fromStruct<T = any>(
    nameInfo?:
      | {
          typeId?: number;
          namespace?: string;
          typeName?: string;
          evolving?: boolean;
        }
      | Record<string, TypeInfo>
      | string
      | number,
    propsOrOpts?:
      | Record<string, TypeInfo>
      | {
          withConstructor?: boolean;
          evolving?: boolean;
        },
    {
      withConstructor = false,
    }: {
      withConstructor?: boolean;
    } = {},
  ) {
    let typeId: number | undefined;
    let namespace: string | undefined;
    let typeName: string | undefined;
    let evolving = true;
    let props: Record<string, TypeInfo> | undefined;
    let resolvedWithConstructor = withConstructor;

    if (typeof nameInfo === "string") {
      typeName = nameInfo;
      props = propsOrOpts as Record<string, TypeInfo> | undefined;
    } else if (typeof nameInfo === "number") {
      typeId = nameInfo;
      props = propsOrOpts as Record<string, TypeInfo> | undefined;
    } else if (isTypeInfoRecord(nameInfo)) {
      props = nameInfo;
      const opts = propsOrOpts as { withConstructor?: boolean; evolving?: boolean } | undefined;
      if (opts !== undefined) {
        if (opts.withConstructor !== undefined) {
          resolvedWithConstructor = opts.withConstructor;
        }
        if (opts.evolving !== undefined) {
          evolving = opts.evolving;
        }
      }
    } else if (nameInfo !== undefined) {
      const info = nameInfo as {
        typeId?: number;
        namespace?: string;
        typeName?: string;
        evolving?: boolean;
      };
      namespace = info.namespace;
      typeName = info.typeName;
      typeId = info.typeId;
      evolving = info.evolving ?? true;
      props = propsOrOpts as Record<string, TypeInfo> | undefined;
    }

    if (typeId !== undefined && (typeName !== undefined || namespace !== undefined)) {
      throw new Error(`type name ${typeName} and id ${typeId} should not be set at the same time`);
    }
    if (namespace !== undefined && !typeName) {
      throw new Error("type name should include a non-empty type name");
    }
    let finalTypeId: number;
    let userTypeId = -1;
    let identityKind = TypeIdentityKind.UNBOUND;
    if (typeId !== undefined) {
      finalTypeId = TypeId.TYPED_STRUCT;
      userTypeId = typeId;
      identityKind = TypeIdentityKind.BY_ID;
    } else if (typeName !== undefined) {
      const resolved = resolveNameParts(namespace, typeName);
      namespace = resolved.namespace;
      typeName = resolved.typeName;
      finalTypeId = TypeId.NAMED_STRUCT;
      identityKind = TypeIdentityKind.BY_NAME;
    } else {
      finalTypeId = TypeId.STRUCT;
    }
    const typeInfo = new TypeInfo<T>(finalTypeId, userTypeId);
    typeInfo.identityKind = identityKind;
    typeInfo.options = {
      props: props || {},
      withConstructor: resolvedWithConstructor,
    };
    typeInfo.evolving = evolving;
    typeInfo.namespace = namespace || "";
    typeInfo.typeName = identityKind === TypeIdentityKind.BY_NAME ? typeName! : "";
    typeInfo.named =
      identityKind === TypeIdentityKind.BY_NAME ? `${typeInfo.namespace}$${typeInfo.typeName}` : "";
    return typeInfo as TypeInfo<T>;
  }

  static fromWithOptions<T, T2>(typeId: number, options: T2) {
    const typeInfo = new TypeInfo<{
      type: T;
      options: T2;
    }>(typeId);
    typeInfo.options = options as any;
    return typeInfo;
  }

  static fromEnum<T>(
    nameInfo?:
      | {
          typeId?: number;
          namespace?: string;
          typeName?: string;
        }
      | { [key: string]: any }
      | string
      | number,
    props?: { [key: string]: any },
  ) {
    let typeId: number | undefined;
    let namespace: string | undefined;
    let typeName: string | undefined;
    let enumProps = props;
    if (typeof nameInfo === "string") {
      typeName = nameInfo;
    } else if (typeof nameInfo === "number") {
      typeId = nameInfo;
    } else if (nameInfo !== undefined) {
      if (props !== undefined || isEnumNameInfoObject(nameInfo)) {
        const info = nameInfo as { typeId?: number; namespace?: string; typeName?: string };
        namespace = info.namespace;
        typeName = info.typeName;
        typeId = info.typeId;
      } else {
        enumProps = nameInfo as { [key: string]: any };
      }
    }
    if (typeId !== undefined && (typeName !== undefined || namespace !== undefined)) {
      throw new Error(`type name ${typeName} and id ${typeId} should not be set at the same time`);
    }
    if (namespace !== undefined && !typeName) {
      throw new Error("type name should include a non-empty type name");
    }
    let finalTypeId: number;
    let userTypeId = -1;
    let identityKind = TypeIdentityKind.UNBOUND;
    if (typeId !== undefined) {
      finalTypeId = TypeId.TYPED_ENUM;
      userTypeId = typeId;
      identityKind = TypeIdentityKind.BY_ID;
    } else if (typeName !== undefined) {
      const resolved = resolveNameParts(namespace, typeName);
      namespace = resolved.namespace;
      typeName = resolved.typeName;
      finalTypeId = TypeId.NAMED_ENUM;
      identityKind = TypeIdentityKind.BY_NAME;
    } else {
      finalTypeId = TypeId.ENUM;
    }
    const typeInfo = new TypeInfo<T>(finalTypeId, userTypeId);
    typeInfo.identityKind = identityKind;
    typeInfo.options = {
      enumProps,
    };
    typeInfo.namespace = namespace || "";
    typeInfo.typeName = identityKind === TypeIdentityKind.BY_NAME ? typeName! : "";
    typeInfo.named =
      identityKind === TypeIdentityKind.BY_NAME ? `${typeInfo.namespace}$${typeInfo.typeName}` : "";
    return typeInfo;
  }
}

export enum Dynamic {
  TRUE = "TRUE",
  FALSE = "FALSE",
  AUTO = "AUTO",
}

type ScalarEncoding = "fixed" | "varint" | "tagged";

type IntegerEncodingOptions = {
  encoding?: ScalarEncoding;
};

const scalarTypeInfo = <T extends number>(typeId: T, scalarEncoding?: ScalarEncoding) => {
  const typeInfo = TypeInfo.fromNonParam<T>(typeId);
  if (scalarEncoding !== undefined) {
    typeInfo.options = { scalarEncoding };
  }
  return typeInfo;
};

const typeIdForInt32Encoding = (options?: IntegerEncodingOptions) => {
  switch (options?.encoding ?? "varint") {
    case "fixed":
      return TypeId.INT32;
    case "varint":
      return TypeId.VARINT32;
    default:
      throw new Error("int32 supports only fixed or varint encoding");
  }
};

const typeIdForInt64Encoding = (options?: IntegerEncodingOptions) => {
  switch (options?.encoding ?? "varint") {
    case "fixed":
      return TypeId.INT64;
    case "varint":
      return TypeId.VARINT64;
    case "tagged":
      return TypeId.TAGGED_INT64;
    default:
      throw new Error("unsupported int64 encoding");
  }
};

const typeIdForUInt32Encoding = (options?: IntegerEncodingOptions) => {
  switch (options?.encoding ?? "varint") {
    case "fixed":
      return TypeId.UINT32;
    case "varint":
      return TypeId.VAR_UINT32;
    default:
      throw new Error("uint32 supports only fixed or varint encoding");
  }
};

const typeIdForUInt64Encoding = (options?: IntegerEncodingOptions) => {
  switch (options?.encoding ?? "varint") {
    case "fixed":
      return TypeId.UINT64;
    case "varint":
      return TypeId.VAR_UINT64;
    case "tagged":
      return TypeId.TAGGED_UINT64;
    default:
      throw new Error("unsupported uint64 encoding");
  }
};

const isDenseArrayTypeId = (typeId: number) =>
  typeId >= TypeId.BOOL_ARRAY && typeId <= TypeId.FLOAT64_ARRAY;

const denseArrayTypeInfo = <T extends number>(typeId: T) => TypeInfo.fromNonParam<T>(typeId);

type Props<T> = T extends {
  options: {
    props?: infer T2 extends { [key: string]: any };
  };
}
  ? {
      [P in keyof T2]?: InputType<T2[P]> | null;
    }
  : unknown;

type InnerProps<T> = T extends {
  options: {
    inner: infer T2 extends TypeInfo;
  };
}
  ? (InputType<T2> | null)[]
  : unknown;

type MapProps<T> = T extends {
  options: {
    key: infer T2 extends TypeInfo;
    value: infer T3 extends TypeInfo;
  };
}
  ? Map<InputType<T2>, InputType<T3> | null>
  : unknown;

type Value<T> = T extends { [s: string]: infer T2 } ? T2 : unknown;

type EnumProps<T> = T extends {
  options: {
    inner: infer T2;
  };
}
  ? Value<T2>
  : unknown;

type SetProps<T> = T extends {
  options: {
    key: infer T2 extends TypeInfo;
  };
}
  ? Set<InputType<T2> | null>
  : unknown;

export type InputType<T> = T extends TypeInfo<infer M> ? HintInput<M> : unknown;

export type HintInput<T> = T extends {
  type: typeof TypeId.STRUCT;
}
  ? Props<T>
  : T extends {
        type: typeof TypeId.STRING;
      }
    ? string
    : T extends {
          type:
            | (typeof TypeId)["INT8"]
            | typeof TypeId.INT16
            | typeof TypeId.INT32
            | typeof TypeId.VARINT32
            | typeof TypeId.UINT8
            | typeof TypeId.UINT16
            | typeof TypeId.UINT32
            | typeof TypeId.UINT64
            | typeof TypeId.VAR_UINT64
            | typeof TypeId.VAR_UINT32
            | typeof TypeId.FLOAT8
            | typeof TypeId.FLOAT16
            | typeof TypeId.BFLOAT16
            | typeof TypeId.FLOAT32
            | typeof TypeId.FLOAT64;
        }
      ? number
      : T extends {
            type:
              | typeof TypeId.VARINT64
              | typeof TypeId.TAGGED_INT64
              | typeof TypeId.INT64
              | typeof TypeId.UINT64
              | typeof TypeId.VAR_UINT64
              | typeof TypeId.TAGGED_UINT64;
          }
        ? bigint
        : T extends {
              type: typeof TypeId.MAP;
            }
          ? MapProps<T>
          : T extends {
                type: typeof TypeId.SET;
              }
            ? SetProps<T>
            : T extends {
                  type: typeof TypeId.LIST;
                }
              ? InnerProps<T>
              : T extends {
                    type: typeof TypeId.BOOL;
                  }
                ? boolean
                : T extends {
                      type: typeof TypeId.DURATION;
                    }
                  ? Date
                  : T extends {
                        type: typeof TypeId.DECIMAL;
                      }
                    ? Decimal
                    : T extends {
                          type: typeof TypeId.TIMESTAMP;
                        }
                      ? number
                      : T extends {
                            type: typeof TypeId.BINARY;
                          }
                        ? Uint8Array
                        : T extends {
                              type: typeof TypeId.BOOL_ARRAY;
                            }
                          ? BoolArray | boolean[]
                          : T extends {
                                type: typeof TypeId.INT8_ARRAY;
                              }
                            ? Int8Array
                            : T extends {
                                  type: typeof TypeId.INT16_ARRAY;
                                }
                              ? Int16Array
                              : T extends {
                                    type: typeof TypeId.INT32_ARRAY;
                                  }
                                ? Int32Array
                                : T extends {
                                      type: typeof TypeId.INT64_ARRAY;
                                    }
                                  ? BigInt64Array
                                  : T extends {
                                        type: typeof TypeId.UINT8_ARRAY;
                                      }
                                    ? Uint8Array
                                    : T extends {
                                          type: typeof TypeId.UINT16_ARRAY;
                                        }
                                      ? Uint16Array
                                      : T extends {
                                            type: typeof TypeId.UINT32_ARRAY;
                                          }
                                        ? Uint32Array
                                        : T extends {
                                              type: typeof TypeId.UINT64_ARRAY;
                                            }
                                          ? BigUint64Array
                                          : T extends {
                                                type: typeof TypeId.FLOAT16_ARRAY;
                                              }
                                            ? Float16Array | number[]
                                            : T extends {
                                                  type: typeof TypeId.BFLOAT16_ARRAY;
                                                }
                                              ? BFloat16Array | number[]
                                              : T extends {
                                                    type: typeof TypeId.FLOAT32_ARRAY;
                                                  }
                                                ? Float32Array
                                                : T extends {
                                                      type: typeof TypeId.FLOAT64_ARRAY;
                                                    }
                                                  ? Float64Array
                                                  : T extends {
                                                        type: typeof TypeId.ENUM;
                                                      }
                                                    ? EnumProps<T>
                                                    : any;

export type ResultType<T> = T extends TypeInfo<infer M> ? HintResult<M> : HintResult<T>;

export type HintResult<T> = T extends never
  ? any
  : T extends {
        type: typeof TypeId.STRUCT;
      }
    ? Props<T>
    : T extends {
          type: typeof TypeId.STRING;
        }
      ? string
      : T extends {
            type:
              | typeof TypeId.INT8
              | typeof TypeId.INT16
              | typeof TypeId.INT32
              | typeof TypeId.VARINT32
              | typeof TypeId.UINT8
              | typeof TypeId.UINT16
              | typeof TypeId.UINT32
              | typeof TypeId.VAR_UINT32
              | typeof TypeId.FLOAT8
              | typeof TypeId.FLOAT16
              | typeof TypeId.BFLOAT16
              | typeof TypeId.FLOAT32
              | typeof TypeId.FLOAT64;
          }
        ? number
        : T extends {
              type:
                | typeof TypeId.TAGGED_INT64
                | typeof TypeId.INT64
                | typeof TypeId.UINT64
                | typeof TypeId.VAR_UINT64
                | typeof TypeId.TAGGED_UINT64;
            }
          ? bigint
          : T extends {
                type: typeof TypeId.MAP;
              }
            ? MapProps<T>
            : T extends {
                  type: typeof TypeId.SET;
                }
              ? SetProps<T>
              : T extends {
                    type: typeof TypeId.LIST;
                  }
                ? InnerProps<T>
                : T extends {
                      type: typeof TypeId.BOOL;
                    }
                  ? boolean
                  : T extends {
                        type: typeof TypeId.DURATION;
                      }
                    ? number
                    : T extends {
                          type: typeof TypeId.DECIMAL;
                        }
                      ? Decimal
                      : T extends {
                            type: typeof TypeId.DATE;
                          }
                        ? Date | number
                        : T extends {
                              type: typeof TypeId.TIMESTAMP;
                            }
                          ? number
                          : T extends {
                                type: typeof TypeId.BINARY;
                              }
                            ? Uint8Array
                            : T extends {
                                  type: typeof TypeId.BOOL_ARRAY;
                                }
                              ? BoolArray
                              : T extends {
                                    type: typeof TypeId.INT8_ARRAY;
                                  }
                                ? Int8Array
                                : T extends {
                                      type: typeof TypeId.INT16_ARRAY;
                                    }
                                  ? Int16Array
                                  : T extends {
                                        type: typeof TypeId.INT32_ARRAY;
                                      }
                                    ? Int32Array
                                    : T extends {
                                          type: typeof TypeId.INT64_ARRAY;
                                        }
                                      ? BigInt64Array
                                      : T extends {
                                            type: typeof TypeId.UINT8_ARRAY;
                                          }
                                        ? Uint8Array
                                        : T extends {
                                              type: typeof TypeId.UINT16_ARRAY;
                                            }
                                          ? Uint16Array
                                          : T extends {
                                                type: typeof TypeId.UINT32_ARRAY;
                                              }
                                            ? Uint32Array
                                            : T extends {
                                                  type: typeof TypeId.UINT64_ARRAY;
                                                }
                                              ? BigUint64Array
                                              : T extends {
                                                    type: typeof TypeId.FLOAT16_ARRAY;
                                                  }
                                                ? Float16Array
                                                : T extends {
                                                      type: typeof TypeId.BFLOAT16_ARRAY;
                                                    }
                                                  ? BFloat16Array
                                                  : T extends {
                                                        type: typeof TypeId.FLOAT32_ARRAY;
                                                      }
                                                    ? Float32Array
                                                    : T extends {
                                                          type: typeof TypeId.FLOAT64_ARRAY;
                                                        }
                                                      ? Float64Array
                                                      : T extends {
                                                            type: typeof TypeId.ENUM;
                                                          }
                                                        ? EnumProps<T>
                                                        : unknown;

function structTypeInfo<T extends { [key: string]: TypeInfo }>(
  props: T,
  options?: {
    withConstructor?: boolean;
    evolving?: boolean;
  },
): TypeInfo<{
  type: typeof TypeId.STRUCT;
  options: {
    props: T;
  };
}>;
function structTypeInfo<T extends { [key: string]: TypeInfo }>(
  nameInfo?:
    | {
        typeId?: number;
        namespace?: string;
        typeName?: string;
        evolving?: boolean;
      }
    | string
    | number,
  props?: T,
  options?: {
    withConstructor?: boolean;
  },
): TypeInfo<{
  type: typeof TypeId.STRUCT;
  options: {
    props: T;
  };
}>;
function structTypeInfo<T extends { [key: string]: TypeInfo }>(
  nameInfo?: any,
  propsOrOpts?: any,
  {
    withConstructor = false,
  }: {
    withConstructor?: boolean;
  } = {},
) {
  return TypeInfo.fromStruct<{
    type: typeof TypeId.STRUCT;
    options: {
      props: T;
    };
  }>(nameInfo, propsOrOpts, {
    withConstructor,
  });
}

export const Type = {
  any() {
    return TypeInfo.fromNonParam<typeof TypeId.UNKNOWN>(TypeId.UNKNOWN);
  },
  list<T extends TypeInfo>(inner: T) {
    return TypeInfo.fromWithOptions<typeof TypeId.LIST, { inner: T }>(TypeId.LIST, {
      inner,
    });
  },
  map<T1 extends TypeInfo, T2 extends TypeInfo>(key: T1, value: T2) {
    if (isDenseArrayTypeId(key.typeId)) {
      throw new Error("Dense array schema is not valid as a map key type");
    }
    return TypeInfo.fromWithOptions<
      typeof TypeId.MAP,
      {
        key: T1;
        value: T2;
      }
    >(TypeId.MAP, {
      key,
      value,
    });
  },
  set<T extends TypeInfo>(key: T) {
    return TypeInfo.fromWithOptions<
      typeof TypeId.SET,
      {
        key: T;
      }
    >(TypeId.SET, {
      key,
    });
  },
  enum<T1 extends { [key: string]: any }>(
    nameInfo?:
      | {
          typeId?: number;
          namespace?: string;
          typeName?: string;
        }
      | T1
      | string
      | number,
    t1?: T1,
  ) {
    return TypeInfo.fromEnum<{
      type: typeof TypeId.ENUM;
      options: {
        enumProps: T1;
      };
    }>(nameInfo, t1);
  },
  ext<T extends { [key: string]: TypeInfo }>(
    nameInfo?:
      | {
          typeId?: number;
          namespace?: string;
          typeName?: string;
          withConstructor?: boolean;
        }
      | string
      | number,
    {
      withConstructor = false,
    }: {
      withConstructor?: boolean;
    } = {},
  ) {
    return TypeInfo.fromExt<{
      type: typeof TypeId.EXT;
      options: {
        props: T;
      };
    }>(nameInfo, {
      withConstructor,
    });
  },
  struct: structTypeInfo,
  union(
    idOrCases?:
      | number
      | string
      | { namespace?: string; typeName?: string }
      | { [caseIndex: number]: TypeInfo },
    cases?: { [caseIndex: number]: TypeInfo },
  ) {
    let typeInfo: TypeInfo;
    if (typeof idOrCases === "number") {
      typeInfo = new TypeInfo<typeof TypeId.TYPED_UNION>(TypeId.TYPED_UNION, idOrCases);
      if (cases) {
        typeInfo.options = { cases };
      }
    } else if (typeof idOrCases === "string") {
      const resolved = resolveNameParts(undefined, idOrCases);
      typeInfo = new TypeInfo<typeof TypeId.NAMED_UNION>(TypeId.NAMED_UNION);
      typeInfo.identityKind = TypeIdentityKind.BY_NAME;
      typeInfo.namespace = resolved.namespace;
      typeInfo.typeName = resolved.typeName;
      typeInfo.named = `${typeInfo.namespace}$${typeInfo.typeName}`;
      if (cases) {
        typeInfo.options = { cases };
      }
    } else if (idOrCases && ("namespace" in idOrCases || "typeName" in idOrCases)) {
      const nameInfo = idOrCases as { namespace?: string; typeName?: string };
      if (!nameInfo.typeName) {
        throw new Error("type name should be set for named union");
      }
      const resolved = resolveNameParts(nameInfo.namespace, nameInfo.typeName);
      typeInfo = new TypeInfo<typeof TypeId.NAMED_UNION>(TypeId.NAMED_UNION);
      typeInfo.identityKind = TypeIdentityKind.BY_NAME;
      typeInfo.namespace = resolved.namespace;
      typeInfo.typeName = resolved.typeName;
      typeInfo.named = `${typeInfo.namespace}$${typeInfo.typeName}`;
      if (cases) {
        typeInfo.options = { cases };
      }
    } else {
      typeInfo = new TypeInfo<typeof TypeId.UNION>(TypeId.UNION);
      typeInfo.identityKind = TypeIdentityKind.UNBOUND;
      if (idOrCases) {
        typeInfo.options = { cases: idOrCases as { [caseIndex: number]: TypeInfo } };
      }
    }
    return typeInfo;
  },
  string() {
    return TypeInfo.fromNonParam<typeof TypeId.STRING>(TypeId.STRING);
  },
  bool() {
    return TypeInfo.fromNonParam<typeof TypeId.BOOL>(TypeId.BOOL);
  },
  int8() {
    return TypeInfo.fromNonParam<typeof TypeId.INT8>(TypeId.INT8);
  },
  int16() {
    return TypeInfo.fromNonParam<typeof TypeId.INT16>(TypeId.INT16);
  },
  int32(options?: IntegerEncodingOptions) {
    return scalarTypeInfo(typeIdForInt32Encoding(options), options?.encoding);
  },
  int64(options?: IntegerEncodingOptions) {
    return scalarTypeInfo(typeIdForInt64Encoding(options), options?.encoding);
  },
  float16() {
    return TypeInfo.fromNonParam<typeof TypeId.FLOAT16>(TypeId.FLOAT16);
  },
  bfloat16() {
    return TypeInfo.fromNonParam<typeof TypeId.BFLOAT16>(TypeId.BFLOAT16);
  },
  float32() {
    return TypeInfo.fromNonParam<typeof TypeId.FLOAT32>(TypeId.FLOAT32);
  },
  float64() {
    return TypeInfo.fromNonParam<typeof TypeId.FLOAT64>(TypeId.FLOAT64);
  },
  uint8() {
    return TypeInfo.fromNonParam<typeof TypeId.UINT8>(TypeId.UINT8);
  },
  uint16() {
    return TypeInfo.fromNonParam<typeof TypeId.UINT16>(TypeId.UINT16);
  },
  uint32(options?: IntegerEncodingOptions) {
    return scalarTypeInfo(typeIdForUInt32Encoding(options), options?.encoding);
  },
  uint64(options?: IntegerEncodingOptions) {
    return scalarTypeInfo(typeIdForUInt64Encoding(options), options?.encoding);
  },
  binary() {
    return TypeInfo.fromNonParam<typeof TypeId.BINARY>(TypeId.BINARY);
  },
  duration() {
    return TypeInfo.fromNonParam<typeof TypeId.DURATION>(TypeId.DURATION);
  },
  date() {
    return TypeInfo.fromNonParam<typeof TypeId.DATE>(TypeId.DATE);
  },
  timestamp() {
    return TypeInfo.fromNonParam<typeof TypeId.TIMESTAMP>(TypeId.TIMESTAMP);
  },
  decimal() {
    return TypeInfo.fromNonParam<typeof TypeId.DECIMAL>(TypeId.DECIMAL);
  },
  boolArray() {
    return denseArrayTypeInfo<typeof TypeId.BOOL_ARRAY>(TypeId.BOOL_ARRAY);
  },
  int8Array() {
    return denseArrayTypeInfo<typeof TypeId.INT8_ARRAY>(TypeId.INT8_ARRAY);
  },
  int16Array() {
    return denseArrayTypeInfo<typeof TypeId.INT16_ARRAY>(TypeId.INT16_ARRAY);
  },
  int32Array() {
    return denseArrayTypeInfo<typeof TypeId.INT32_ARRAY>(TypeId.INT32_ARRAY);
  },
  int64Array() {
    return denseArrayTypeInfo<typeof TypeId.INT64_ARRAY>(TypeId.INT64_ARRAY);
  },
  uint8Array() {
    return denseArrayTypeInfo<typeof TypeId.UINT8_ARRAY>(TypeId.UINT8_ARRAY);
  },
  uint16Array() {
    return denseArrayTypeInfo<typeof TypeId.UINT16_ARRAY>(TypeId.UINT16_ARRAY);
  },
  uint32Array() {
    return denseArrayTypeInfo<typeof TypeId.UINT32_ARRAY>(TypeId.UINT32_ARRAY);
  },
  uint64Array() {
    return denseArrayTypeInfo<typeof TypeId.UINT64_ARRAY>(TypeId.UINT64_ARRAY);
  },
  float16Array() {
    return denseArrayTypeInfo<typeof TypeId.FLOAT16_ARRAY>(TypeId.FLOAT16_ARRAY);
  },
  bfloat16Array() {
    return denseArrayTypeInfo<typeof TypeId.BFLOAT16_ARRAY>(TypeId.BFLOAT16_ARRAY);
  },
  float32Array() {
    return denseArrayTypeInfo<typeof TypeId.FLOAT32_ARRAY>(TypeId.FLOAT32_ARRAY);
  },
  float64Array() {
    return denseArrayTypeInfo<typeof TypeId.FLOAT64_ARRAY>(TypeId.FLOAT64_ARRAY);
  },
};
