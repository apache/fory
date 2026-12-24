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

import 'dart:collection';
import 'dart:typed_data';

import 'package:fory/src/memory/buffer.dart';
import 'package:fory/src/codegen/generated_registry.dart';
import 'package:fory/src/config.dart';
import 'package:fory/src/context/meta_string_reader.dart';
import 'package:fory/src/context/meta_string_writer.dart';
import 'package:fory/src/context/read_context.dart';
import 'package:fory/src/context/write_context.dart';
import 'package:fory/src/meta/field_info.dart';
import 'package:fory/src/meta/field_type.dart';
import 'package:fory/src/meta/meta_string.dart';
import 'package:fory/src/meta/type_ids.dart';
import 'package:fory/src/meta/type_def.dart';
import 'package:fory/src/meta/type_meta.dart';
import 'package:fory/src/serializer/collection_serializers.dart';
import 'package:fory/src/serializer/enum_serializer.dart';
import 'package:fory/src/serializer/map_serializers.dart';
import 'package:fory/src/serializer/primitive_serializers.dart';
import 'package:fory/src/serializer/scalar_serializers.dart';
import 'package:fory/src/serializer/serializer.dart';
import 'package:fory/src/serializer/serialization_field_info.dart';
import 'package:fory/src/serializer/serializer_support.dart';
import 'package:fory/src/serializer/struct_serializer.dart';
import 'package:fory/src/serializer/time_serializers.dart';
import 'package:fory/src/serializer/typed_array_serializers.dart';
import 'package:fory/src/serializer/union_serializer.dart';
import 'package:fory/src/types/bfloat16.dart';
import 'package:fory/src/types/bool_list.dart';
import 'package:fory/src/types/decimal.dart';
import 'package:fory/src/types/float16.dart';
import 'package:fory/src/types/float32.dart';
import 'package:fory/src/types/int64.dart';
import 'package:fory/src/types/local_date.dart';
import 'package:fory/src/types/timestamp.dart';
import 'package:fory/src/types/uint64.dart';
import 'package:fory/src/util/hash_util.dart';

enum RegistrationKind { builtin, struct, enumType, ext, union }

bool _isIdentityOnlyTypeDefKind(int typeId) =>
    typeId == TypeIds.namedEnum ||
    typeId == TypeIds.namedStruct ||
    typeId == TypeIds.namedExt ||
    typeId == TypeIds.namedUnion;

int _identityOnlyTypeDefKindCode(int typeId) {
  switch (typeId) {
    case TypeIds.namedEnum:
      return 0;
    case TypeIds.namedStruct:
      return 1;
    case TypeIds.namedExt:
      return 2;
    case TypeIds.namedUnion:
      return 3;
    default:
      throw StateError('Unsupported identity-only TypeDef kind $typeId.');
  }
}

int _identityOnlyTypeDefTypeId(int kindCode) {
  switch (kindCode) {
    case 0:
      return TypeIds.namedEnum;
    case 1:
      return TypeIds.namedStruct;
    case 2:
      return TypeIds.namedExt;
    case 3:
      return TypeIds.namedUnion;
    default:
      throw StateError(
        'Unsupported identity-only TypeDef kind code $kindCode.',
      );
  }
}

bool _wireTypeMatchesKind(int wireTypeId, RegistrationKind kind) {
  switch (kind) {
    case RegistrationKind.struct:
      return wireTypeId == TypeIds.struct ||
          wireTypeId == TypeIds.typedStruct ||
          wireTypeId == TypeIds.namedStruct ||
          wireTypeId == TypeIds.compatibleStruct;
    case RegistrationKind.enumType:
      return wireTypeId == TypeIds.enumType ||
          wireTypeId == TypeIds.typedEnum ||
          wireTypeId == TypeIds.namedEnum;
    case RegistrationKind.ext:
      return wireTypeId == TypeIds.ext ||
          wireTypeId == TypeIds.typedExt ||
          wireTypeId == TypeIds.namedExt;
    case RegistrationKind.union:
      return wireTypeId == TypeIds.union ||
          wireTypeId == TypeIds.typedUnion ||
          wireTypeId == TypeIds.namedUnion;
    case RegistrationKind.builtin:
      return false;
  }
}

final class TypeInfo {
  final Type type;
  final RegistrationKind kind;
  final int typeId;
  final bool supportsRef;
  final bool needsRootRef;
  final bool usesNestedTypeDefinitions;
  final bool readDataAlwaysAdvances;
  final bool evolving;
  final List<FieldInfo> fields;
  final Serializer<Object?> serializer;
  StructSerializer? structSerializer;
  final TypeIdentityKind identityKind;
  final int? userTypeId;
  final String? namespace;
  final String? typeName;
  final EncodedMetaString? encodedNamespace;
  final EncodedMetaString? encodedTypeName;
  TypeDef? typeDef;
  CheckedTypeDef? localCheckedTypeDef;
  final TypeDef? remoteTypeDef;
  final bool isSkippedStruct;

  TypeInfo({
    required this.type,
    required this.kind,
    required this.typeId,
    required this.supportsRef,
    required this.needsRootRef,
    required this.usesNestedTypeDefinitions,
    required this.readDataAlwaysAdvances,
    required this.evolving,
    required this.fields,
    required this.serializer,
    required this.structSerializer,
    required this.identityKind,
    required this.userTypeId,
    required this.namespace,
    required this.typeName,
    required this.encodedNamespace,
    required this.encodedTypeName,
    required this.typeDef,
    required this.remoteTypeDef,
    this.localCheckedTypeDef,
    this.isSkippedStruct = false,
  });

  bool get isRegistered => identityKind != TypeIdentityKind.unbound;

  bool get isNamed => identityKind == TypeIdentityKind.byName;

  bool get isCompatibleStruct => kind == RegistrationKind.struct && evolving;

  bool get isBasicValue => TypeIds.isBasicValue(typeId);

  Int64 get cachedTypeDefHeader => remoteTypeDef?.header ?? typeDef!.header;

  Object readSkippedStruct(
    ReadContext context, {
    required bool hasPreservedRef,
  }) {
    return (serializer as _SkippedStructSerializer).readWithRef(
      context,
      hasCurrentPreservedRef: hasPreservedRef,
    );
  }
}

abstract final class _RemoteEnumField {}

abstract final class _RemoteUnionField {}

final class _SkippedUnknownStruct {}

final class _SkippedStructSerializer extends Serializer<Object?> {
  final TypeDef wireTypeDef;

  const _SkippedStructSerializer(this.wireTypeDef);

  @override
  bool get supportsRef => true;

  @override
  @pragma('vm:never-inline')
  void write(WriteContext context, Object? value) {
    throw StateError('Skipped unknown struct cannot be written.');
  }

  @override
  @pragma('vm:never-inline')
  Object read(ReadContext context) {
    final placeholder = _SkippedUnknownStruct();
    for (final field in wireTypeDef.fields) {
      readCompatibleField(context, field);
    }
    return placeholder;
  }

  Object readWithRef(
    ReadContext context, {
    required bool hasCurrentPreservedRef,
  }) {
    final placeholder = _SkippedUnknownStruct();
    if (hasCurrentPreservedRef) {
      context.reference(placeholder);
    }
    for (final field in wireTypeDef.fields) {
      readCompatibleField(context, field);
    }
    return placeholder;
  }
}

final class _SkippedEnumSerializer extends Serializer<Object?> {
  const _SkippedEnumSerializer();

  @override
  bool get supportsRef => false;

  @override
  @pragma('vm:never-inline')
  void write(WriteContext context, Object? value) {
    throw StateError('Skipped unknown enum cannot be written.');
  }

  @override
  Object read(ReadContext context) {
    return context.buffer.readVarUint32();
  }
}

final class _SkippedUnionSerializer extends Serializer<Object?> {
  const _SkippedUnionSerializer();

  @override
  bool get supportsRef => true;

  @override
  @pragma('vm:never-inline')
  void write(WriteContext context, Object? value) {
    throw StateError('Skipped unknown union cannot be written.');
  }

  @override
  Object? read(ReadContext context) {
    context.buffer.readVarUint32();
    return context.readSkipRef();
  }
}

final TypeInfo _skippedEnumTypeInfo = TypeInfo(
  type: _RemoteEnumField,
  kind: RegistrationKind.enumType,
  typeId: TypeIds.enumType,
  supportsRef: false,
  needsRootRef: false,
  usesNestedTypeDefinitions: false,
  readDataAlwaysAdvances: true,
  evolving: false,
  fields: const <FieldInfo>[],
  serializer: const _SkippedEnumSerializer(),
  structSerializer: null,
  identityKind: TypeIdentityKind.unbound,
  userTypeId: null,
  namespace: null,
  typeName: null,
  encodedNamespace: null,
  encodedTypeName: null,
  typeDef: null,
  remoteTypeDef: null,
);

final TypeInfo _skippedUnionTypeInfo = TypeInfo(
  type: _RemoteUnionField,
  kind: RegistrationKind.union,
  typeId: TypeIds.union,
  supportsRef: true,
  needsRootRef: false,
  usesNestedTypeDefinitions: false,
  readDataAlwaysAdvances: true,
  evolving: false,
  fields: const <FieldInfo>[],
  serializer: const _SkippedUnionSerializer(),
  structSerializer: null,
  identityKind: TypeIdentityKind.unbound,
  userTypeId: null,
  namespace: null,
  typeName: null,
  encodedNamespace: null,
  encodedTypeName: null,
  typeDef: null,
  remoteTypeDef: null,
);

final TypeInfo _unknownRemoteEnumTypeInfo = TypeInfo(
  type: _RemoteEnumField,
  kind: RegistrationKind.enumType,
  typeId: TypeIds.enumType,
  supportsRef: false,
  needsRootRef: false,
  usesNestedTypeDefinitions: false,
  readDataAlwaysAdvances: false,
  evolving: false,
  fields: const <FieldInfo>[],
  serializer: const _UnknownRemoteFieldSerializer('enum'),
  structSerializer: null,
  identityKind: TypeIdentityKind.unbound,
  userTypeId: null,
  namespace: null,
  typeName: null,
  encodedNamespace: null,
  encodedTypeName: null,
  typeDef: null,
  remoteTypeDef: null,
);

final TypeInfo _unknownRemoteUnionTypeInfo = TypeInfo(
  type: _RemoteUnionField,
  kind: RegistrationKind.union,
  typeId: TypeIds.union,
  supportsRef: true,
  needsRootRef: false,
  usesNestedTypeDefinitions: false,
  readDataAlwaysAdvances: false,
  evolving: false,
  fields: const <FieldInfo>[],
  serializer: const _UnknownRemoteFieldSerializer('union'),
  structSerializer: null,
  identityKind: TypeIdentityKind.unbound,
  userTypeId: null,
  namespace: null,
  typeName: null,
  encodedNamespace: null,
  encodedTypeName: null,
  typeDef: null,
  remoteTypeDef: null,
);

final class _UnknownRemoteFieldSerializer extends Serializer<Object?> {
  final String kind;

  const _UnknownRemoteFieldSerializer(this.kind);

  @override
  @pragma('vm:never-inline')
  void write(WriteContext context, Object? value) {
    throw StateError('Unknown remote $kind fields cannot be written.');
  }

  @override
  @pragma('vm:never-inline')
  Object? read(ReadContext context) {
    // Remote TypeDef carries only ENUM/UNION here, not the selected codec
    // identity. Null/back-reference envelopes do not call this body. A fresh
    // body must fail before an unrelated local serializer shifts the stream.
    throw StateError(
      'Cannot read an unmatched compatible $kind field without its declared '
      'serializer.',
    );
  }
}

bool usesDeclaredTypeInfo(
  bool compatible,
  FieldType fieldType,
  TypeInfo resolved,
) {
  if (fieldType.isDynamic) {
    return false;
  }
  if (!compatible) {
    return true;
  }
  switch (resolved.kind) {
    case RegistrationKind.builtin:
    case RegistrationKind.enumType:
    case RegistrationKind.union:
      return true;
    case RegistrationKind.struct:
    case RegistrationKind.ext:
      return false;
  }
}

bool _fieldsNeedRootRef(List<FieldInfo> fields) {
  for (final field in fields) {
    if (_fieldTypeNeedsRootRef(field.fieldType)) {
      return true;
    }
  }
  return false;
}

bool _fieldTypeNeedsRootRef(FieldType fieldType) {
  if (fieldType.ref) {
    return true;
  }
  for (final argument in fieldType.arguments) {
    if (_fieldTypeNeedsRootRef(argument)) {
      return true;
    }
  }
  return false;
}

bool _fieldsUseNestedTypeDefinitions(List<FieldInfo> fields) {
  for (final field in fields) {
    if (_fieldTypeUsesNestedTypeDefinitions(field.fieldType)) {
      return true;
    }
  }
  return false;
}

bool _fieldTypeUsesNestedTypeDefinitions(FieldType fieldType) {
  if (fieldType.isDynamic || TypeIds.isUserType(fieldType.typeId)) {
    return true;
  }
  for (final argument in fieldType.arguments) {
    if (_fieldTypeUsesNestedTypeDefinitions(argument)) {
      return true;
    }
  }
  return false;
}

bool _fieldsReadDataAlwaysAdvances(List<FieldInfo> fields) {
  for (final field in fields) {
    final fieldType = field.fieldType;
    final typeId = fieldType.typeId;
    if (fieldType.nullable ||
        fieldType.ref ||
        fieldType.isDynamic ||
        TypeIds.isContainer(typeId) ||
        (TypeIds.isBasicValue(typeId) && typeId != TypeIds.none) ||
        typeId == TypeIds.enumType ||
        typeId == TypeIds.typedEnum ||
        typeId == TypeIds.namedEnum ||
        typeId == TypeIds.union ||
        typeId == TypeIds.typedUnion ||
        typeId == TypeIds.namedUnion) {
      return true;
    }
  }
  return false;
}

String? _fieldIdentityError(List<FieldInfo> fields) {
  final fieldsById = <int, FieldInfo>{};
  final fieldsByName = <String, FieldInfo>{};
  for (final field in fields) {
    final id = field.id;
    if (id < -1 || id > TypeResolver._maxFieldId) {
      return 'Field id is outside the protocol range.';
    }
    if (id >= 0) {
      if (field.identifier != id.toString()) {
        return 'Tagged field ${field.name} has textual identifier '
            '${field.identifier}, which must match field id $id.';
      }
      final existing = fieldsById[id];
      if (existing != null) {
        return 'Duplicate field id $id for fields ${existing.name} and '
            '${field.name}.';
      }
      fieldsById[id] = field;
      continue;
    }
    final identifier = field.identifier;
    if (identifier.isEmpty) {
      return 'Field wire name must not be empty.';
    }
    final existing = fieldsByName[identifier];
    if (existing != null) {
      return 'Duplicate field wire name $identifier for fields '
          '${existing.name} and ${field.name}.';
    }
    fieldsByName[identifier] = field;
  }
  return null;
}

List<FieldInfo> _validateLocalFieldInfos(List<FieldInfo> fields) {
  final validated = List<FieldInfo>.unmodifiable(fields);
  final error = _fieldIdentityError(validated);
  if (error != null) {
    throw ArgumentError(error);
  }
  return validated;
}

final class TypeResolver {
  static const int _maxFieldId = (1 << 29) - 1;
  static const int _minRemoteTypeMetaLimit = 8192;
  static const int _maxRemoteTypeMetaKeys = 8192;

  final Config config;
  final TypeMetaDecoder _typeMetaDecoder = const TypeMetaDecoder();
  final ParsedTypeMetaCache _parsedTypeMetaCache = ParsedTypeMetaCache();
  final List<TypeInfo?> _lastNamedTypeById = List<TypeInfo?>.filled(64, null);
  final Map<_BuiltinKey, TypeInfo> _builtinByKey = <_BuiltinKey, TypeInfo>{};
  final List<_NamedTypeReadCacheEntry?> _namedTypeLookupCache =
      List<_NamedTypeReadCacheEntry?>.filled(128, null);
  final Map<Type, TypeInfo> _runtimeTypeValueCache = <Type, TypeInfo>{};
  final Map<Type, TypeInfo> _typeInfoByType = <Type, TypeInfo>{
    _RemoteEnumField: _unknownRemoteEnumTypeInfo,
    _RemoteUnionField: _unknownRemoteUnionTypeInfo,
  };
  final Map<int, TypeInfo> _registeredById = <int, TypeInfo>{};
  final Map<String, TypeInfo> _registeredByName = <String, TypeInfo>{};
  final Map<EncodedMetaString, Map<EncodedMetaString, TypeInfo>>
  _registeredByEncodedName =
      LinkedHashMap<
        EncodedMetaString,
        Map<EncodedMetaString, TypeInfo>
      >.identity();
  final Map<String, EncodedMetaString> _packageMetaStrings =
      <String, EncodedMetaString>{};
  final Map<String, EncodedMetaString> _typeNameMetaStrings =
      <String, EncodedMetaString>{};
  final Map<String, EncodedMetaString> _fieldNameMetaStrings =
      <String, EncodedMetaString>{};
  final Map<_EncodedMetaStringKey, EncodedMetaString>
  _internedEncodedMetaStrings = <_EncodedMetaStringKey, EncodedMetaString>{};
  final Map<String, int> _remoteSchemaVersionsByType = <String, int>{};
  int _totalAcceptedSchemaVersions = 0;
  int _anonymousUnboundSchemaVersions = 0;
  final Map<Type, RootContainerSpec> _rootContainersByType =
      <Type, RootContainerSpec>{};

  TypeResolver(this.config);

  void registerGenerated(
    Type type, {
    int? id,
    String? namespace,
    String? typeName,
  }) {
    final entry = GeneratedTypeCatalog.lookup(type);
    if (entry == null) {
      throw StateError(
        'Type $type has no generated type metadata. '
        'Register it through its generated Fory module first.',
      );
    }
    _registerResolvedSerializer(
      type,
      entry.serializerFactory(),
      switch (entry.kind) {
        GeneratedTypeKind.enumType => RegistrationKind.enumType,
        GeneratedTypeKind.struct => RegistrationKind.struct,
      },
      evolving: entry.evolving,
      fields: entry.fields,
      needsRootRef: entry.needsRootRef,
      usesNestedTypeDefinitions: entry.usesNestedTypeDefinitions,
      readDataAlwaysAdvances: entry.readDataAlwaysAdvances,
      rootContainers: entry.rootContainers,
      id: id,
      namespace: namespace,
      typeName: typeName,
    );
  }

  void registerSerializer(
    Type type,
    Serializer serializer, {
    int? id,
    String? namespace,
    String? typeName,
  }) {
    final registrationKind = _inferKind(serializer);
    _registerResolvedSerializer(
      type,
      serializer as Serializer<Object?>,
      registrationKind,
      id: id,
      namespace: namespace,
      typeName: typeName,
    );
  }

  void finalizeRegistrations() {
    var added = false;
    final visited = Set<TypeInfo>.identity();
    while (true) {
      final pending = <Type>[];
      for (final info in _typeInfoByType.values) {
        if (!visited.add(info)) {
          continue;
        }
        if (info.kind != RegistrationKind.struct) {
          continue;
        }
        for (final field in info.fields) {
          _collectUnboundGeneratedTypes(field.fieldType, pending);
        }
      }
      if (pending.isEmpty) {
        break;
      }
      for (final type in pending) {
        if (_typeInfoByType.containsKey(type)) {
          continue;
        }
        final entry = GeneratedTypeCatalog.lookup(type);
        if (entry == null) {
          continue;
        }
        _registerResolvedSerializer(
          type,
          entry.serializerFactory(),
          switch (entry.kind) {
            GeneratedTypeKind.enumType => RegistrationKind.enumType,
            GeneratedTypeKind.struct => RegistrationKind.struct,
          },
          evolving: entry.evolving,
          fields: entry.fields,
          needsRootRef: entry.needsRootRef,
          usesNestedTypeDefinitions: entry.usesNestedTypeDefinitions,
          readDataAlwaysAdvances: entry.readDataAlwaysAdvances,
          rootContainers: entry.rootContainers,
          rebuildTypeDefs: false,
        );
        added = true;
      }
    }
    if (added) {
      _rebuildRegisteredTypeDefs();
    }
  }

  void _collectUnboundGeneratedTypes(FieldType fieldType, List<Type> pending) {
    if (!fieldType.isDynamic &&
        !TypeIds.isPrimitive(fieldType.typeId) &&
        !TypeIds.isBasicValue(fieldType.typeId) &&
        !TypeIds.isContainer(fieldType.typeId) &&
        fieldType.typeId != TypeIds.unknown) {
      final type = fieldType.type;
      if (!_typeInfoByType.containsKey(type) &&
          GeneratedTypeCatalog.lookup(type) != null) {
        pending.add(type);
      }
    }
    for (final arg in fieldType.arguments) {
      _collectUnboundGeneratedTypes(arg, pending);
    }
  }

  void _registerResolvedSerializer(
    Type type,
    Serializer<Object?> payloadSerializer,
    RegistrationKind registrationKind, {
    bool evolving = true,
    bool? needsRootRef,
    bool? usesNestedTypeDefinitions,
    bool readDataAlwaysAdvances = false,
    List<FieldInfo> fields = const <FieldInfo>[],
    List<RootContainerSpec> rootContainers = const <RootContainerSpec>[],
    int? id,
    String? namespace,
    String? typeName,
    bool rebuildTypeDefs = true,
  }) {
    final name = _resolveRegistrationName(
      id: id,
      namespace: namespace,
      typeName: typeName,
    );
    final identityKind = name.identityKind;
    final resolvedNamespace = name.namespace;
    final resolvedTypeName = name.typeName;
    final encodedNamespace =
        resolvedNamespace == null ? null : packageMetaString(resolvedNamespace);
    final encodedTypeName =
        resolvedTypeName == null ? null : typeNameMetaString(resolvedTypeName);
    final normalizedFields =
        registrationKind == RegistrationKind.struct
            ? _validateLocalFieldInfos(fields)
            : const <FieldInfo>[];
    final resolved = TypeInfo(
      type: type,
      kind: registrationKind,
      typeId: _defaultTypeIdForType(type),
      supportsRef: payloadSerializer.supportsRef,
      needsRootRef:
          registrationKind == RegistrationKind.struct
              ? needsRootRef ?? _fieldsNeedRootRef(normalizedFields)
              : payloadSerializer.supportsRef,
      usesNestedTypeDefinitions:
          registrationKind == RegistrationKind.struct
              ? usesNestedTypeDefinitions ??
                  _fieldsUseNestedTypeDefinitions(normalizedFields)
              : true,
      readDataAlwaysAdvances:
          readDataAlwaysAdvances || registrationKind == RegistrationKind.union,
      evolving: registrationKind == RegistrationKind.struct ? evolving : false,
      fields: normalizedFields,
      serializer: payloadSerializer,
      structSerializer: null,
      identityKind: identityKind,
      userTypeId: id,
      namespace: resolvedNamespace,
      typeName: resolvedTypeName,
      encodedNamespace: encodedNamespace,
      encodedTypeName: encodedTypeName,
      typeDef: null,
      remoteTypeDef: null,
    );
    _rememberResolved(
      type,
      resolved,
      identityKind: identityKind,
      id: id,
      namespace: resolvedNamespace,
      typeName: resolvedTypeName,
      rootContainers: rootContainers,
    );
    if (rebuildTypeDefs) {
      // Pre-use registration order may change direct bindings retained by other
      // registered structs. Rebuild their final metadata on this cold path. The
      // owning Fory instance rejects registration after the first root operation,
      // so no read/write cache can require invalidation here.
      _rebuildRegisteredTypeDefs();
    }
  }

  void _rebuildRegisteredTypeDefs() {
    // Registration is two-stage: first record every TypeInfo, then rebuild
    // local TypeDefs from the complete current registry.
    final seen = Set<TypeInfo>.identity();
    for (final resolved in _typeInfoByType.values) {
      if (!seen.add(resolved)) {
        continue;
      }
      if (identical(resolved, _unknownRemoteEnumTypeInfo) ||
          identical(resolved, _unknownRemoteUnionTypeInfo)) {
        // Wire-only remote field markers participate in ordinary TypeInfo
        // lookup but are not application registrations and have no TypeDef.
        continue;
      }
      final typeDef = _buildTypeDef(
        kind: resolved.kind,
        evolving: resolved.evolving,
        identityKind: resolved.identityKind,
        userTypeId: resolved.userTypeId,
        encodedNamespace: resolved.encodedNamespace,
        encodedTypeName: resolved.encodedTypeName,
        fields: resolved.fields,
      );
      resolved.typeDef = typeDef;
      resolved.localCheckedTypeDef =
          typeDef != null && typeDef.encoded.isNotEmpty
              ? CheckedTypeDef(
                wireTypeDef: typeDef,
                owner: resolved.isRegistered ? resolved : null,
                initialTarget: resolved,
                initialAdapted: resolved,
              )
              : null;
      if (resolved.kind == RegistrationKind.struct) {
        resolved.structSerializer = StructSerializer(
          resolved.serializer,
          typeDef!,
          this,
        );
      }
    }
  }

  EncodedMetaString packageMetaString(String value) {
    return _packageMetaStrings.putIfAbsent(
      value,
      () => _canonicalMetaString(encodePackageMetaString(value)),
    );
  }

  EncodedMetaString typeNameMetaString(String value) {
    return _typeNameMetaStrings.putIfAbsent(
      value,
      () => _canonicalMetaString(encodeTypeNameMetaString(value)),
    );
  }

  EncodedMetaString fieldNameMetaString(String value) {
    return _fieldNameMetaStrings.putIfAbsent(
      value,
      () => _canonicalMetaString(encodeFieldNameMetaString(value)),
    );
  }

  EncodedMetaString internEncodedMetaString(
    Uint8List bytes, {
    required int encoding,
  }) {
    if (bytes.isEmpty) {
      return EncodedMetaString.empty;
    }
    final key = _EncodedMetaStringKey(encoding, bytes);
    final existing = _internedEncodedMetaStrings[key];
    if (existing != null) {
      return existing;
    }
    final encoded = EncodedMetaString(bytes, encoding);
    _internedEncodedMetaStrings[key] = encoded;
    return encoded;
  }

  EncodedMetaString canonicalizeEncodedMetaString(EncodedMetaString candidate) {
    if (candidate.bytes.isEmpty) {
      return EncodedMetaString.empty;
    }
    final key = _EncodedMetaStringKey(candidate.encoding, candidate.bytes);
    return _internedEncodedMetaStrings[key] ?? candidate;
  }

  TypeInfo resolveValue(Object value) {
    final runtimeType = value.runtimeType;
    final cached = _runtimeTypeValueCache[runtimeType];
    if (cached != null) {
      return cached;
    }
    final resolved = _resolveValueSlow(value, runtimeType);
    _runtimeTypeValueCache[runtimeType] = resolved;
    return resolved;
  }

  TypeInfo _resolveValueSlow(Object value, Type runtimeType) {
    final registered = _typeInfoByType[runtimeType];
    if (registered != null) {
      return registered;
    }
    if (value is bool) {
      return _builtin(bool, TypeIds.boolType);
    }
    // Native Int64 is represented as `int`; web still needs this branch to
    // keep explicit wrapper values on the Int64 API while using varint64 wire
    // format by default, the same as plain Dart int.
    // ignore: unnecessary_type_check
    if (value is Int64 && value is! int) {
      return _builtin(Int64, TypeIds.varInt64);
    }
    if (value is int) {
      return _builtin(int, TypeIds.varInt64);
    }
    if (value is Uint64) {
      return _builtin(Uint64, TypeIds.varUint64);
    }
    if (value is Float32) {
      return _builtin(Float32, TypeIds.float32);
    }
    if (value is double) {
      return _builtin(double, TypeIds.float64);
    }
    if (value is String) {
      return _builtin(String, TypeIds.string);
    }
    if (value is Decimal) {
      return _builtin(Decimal, TypeIds.decimal);
    }
    if (value is Uint8List) {
      return _builtin(Uint8List, TypeIds.binary);
    }
    if (value is BoolList && value.preservesArraySchema) {
      return _builtin(BoolList, TypeIds.boolArray);
    }
    if (value is Int8List) {
      return _builtin(Int8List, TypeIds.int8Array);
    }
    if (value is Int16List) {
      return _builtin(Int16List, TypeIds.int16Array);
    }
    if (value is Int32List) {
      return _builtin(Int32List, TypeIds.int32Array);
    }
    if (value is Int64List) {
      return _builtin(Int64List, TypeIds.int64Array);
    }
    if (value is Uint16List) {
      return _builtin(Uint16List, TypeIds.uint16Array);
    }
    if (value is Uint32List) {
      return _builtin(Uint32List, TypeIds.uint32Array);
    }
    if (value is Uint64List) {
      return _builtin(Uint64List, TypeIds.uint64Array);
    }
    if (value is Float16List) {
      return _builtin(Float16List, TypeIds.float16Array);
    }
    if (value is Bfloat16List) {
      return _builtin(Bfloat16List, TypeIds.bfloat16Array);
    }
    if (value is Float32List) {
      return _builtin(Float32List, TypeIds.float32Array);
    }
    if (value is Float64List) {
      return _builtin(Float64List, TypeIds.float64Array);
    }
    if (value is List) {
      return _builtin(List, TypeIds.list);
    }
    if (value is Set) {
      return _builtin(Set, TypeIds.set);
    }
    if (value is Map) {
      return _builtin(Map, TypeIds.map);
    }
    if (value is LocalDate) {
      return _builtin(LocalDate, TypeIds.date);
    }
    if (value is Duration) {
      return _builtin(Duration, TypeIds.duration);
    }
    if (value is Timestamp) {
      return _builtin(Timestamp, TypeIds.timestamp);
    }
    if (value is DateTime) {
      return _builtin(DateTime, TypeIds.timestamp);
    }
    throw StateError(
      'Type $runtimeType is not registered. Register generated types with '
      'their generated Fory module, or register a serializer explicitly.',
    );
  }

  TypeInfo? tryResolveFieldType(FieldType fieldType) {
    switch (fieldType.typeId) {
      case TypeIds.boolType:
      case TypeIds.int8:
      case TypeIds.int16:
      case TypeIds.int32:
      case TypeIds.varInt32:
      case TypeIds.int64:
      case TypeIds.varInt64:
      case TypeIds.taggedInt64:
      case TypeIds.uint8:
      case TypeIds.uint16:
      case TypeIds.uint32:
      case TypeIds.varUint32:
      case TypeIds.uint64:
      case TypeIds.varUint64:
      case TypeIds.taggedUint64:
      case TypeIds.bfloat16:
      case TypeIds.float16:
      case TypeIds.float32:
      case TypeIds.float64:
      case TypeIds.string:
      case TypeIds.list:
      case TypeIds.set:
      case TypeIds.map:
      case TypeIds.none:
      case TypeIds.binary:
      case TypeIds.duration:
      case TypeIds.timestamp:
      case TypeIds.date:
      case TypeIds.decimal:
      case TypeIds.boolArray:
      case TypeIds.int8Array:
      case TypeIds.int16Array:
      case TypeIds.int32Array:
      case TypeIds.int64Array:
      case TypeIds.uint8Array:
      case TypeIds.uint16Array:
      case TypeIds.uint32Array:
      case TypeIds.uint64Array:
      case TypeIds.float16Array:
      case TypeIds.bfloat16Array:
      case TypeIds.float32Array:
      case TypeIds.float64Array:
        return _builtin(_builtinTypeForFieldType(fieldType), fieldType.typeId);
      default:
        return _typeInfoByType[fieldType.type];
    }
  }

  TypeInfo resolveFieldType(FieldType fieldType) {
    final resolved = tryResolveFieldType(fieldType);
    if (resolved == null) {
      throw StateError('Type ${fieldType.type} is not registered.');
    }
    return resolved;
  }

  TypeInfo resolveUserById(int id) {
    final resolved = _registeredById[id];
    if (resolved == null) {
      throw StateError('Unknown registered type id $id.');
    }
    return resolved;
  }

  TypeInfo resolveUserByName(String namespace, String typeName) {
    final resolved = _registeredByName[_nameKey(namespace, typeName)];
    if (resolved == null) {
      throw StateError('Unknown named type $namespace.$typeName.');
    }
    return resolved;
  }

  TypeInfo resolvedRegisteredType(Type type) {
    final resolved = _typeInfoByType[type];
    if (resolved == null) {
      throw StateError('Type $type is not registered.');
    }
    return resolved;
  }

  TypeInfo? expectedRootType<T>() => _typeInfoByType[T];

  RootContainerSpec? expectedRootContainer<T>() => _rootContainersByType[T];

  FieldType fieldTypeForRootContainer(RootContainerSpec spec) {
    final elementResolved = _typeInfoByType[spec.elementType];
    final elementTypeId =
        elementResolved != null
            ? _strippedFieldTypeIdForResolved(elementResolved)
            : TypeIds.unknown;
    final elementFieldType = FieldType(
      type: spec.elementType,
      typeId: elementTypeId,
      nullable: spec.elementNullable,
      ref: false,
      dynamic: null,
      arguments: const <FieldType>[],
    );
    if (spec.containerTypeId == TypeIds.map) {
      final keyFieldType = FieldType(
        type: spec.keyType!,
        typeId: spec.keyTypeId!,
        nullable: false,
        ref: false,
        dynamic: null,
        arguments: const <FieldType>[],
      );
      return FieldType(
        type: spec.containerType,
        typeId: TypeIds.map,
        nullable: false,
        ref: false,
        dynamic: null,
        arguments: <FieldType>[keyFieldType, elementFieldType],
      );
    }
    return FieldType(
      type: spec.containerType,
      typeId: spec.containerTypeId,
      nullable: false,
      ref: false,
      dynamic: null,
      arguments: <FieldType>[elementFieldType],
    );
  }

  TypeInfo resolveUserByEncodedName(
    EncodedMetaString namespace,
    EncodedMetaString typeName,
  ) {
    final resolved = _registeredByEncodedName[namespace]?[typeName];
    if (resolved == null) {
      throw StateError(
        'Unknown named type ${decodePackageMetaString(namespace.bytes, namespace.encoding)}.'
        '${decodeTypeNameMetaString(typeName.bytes, typeName.encoding)}.',
      );
    }
    return resolved;
  }

  TypeInfo resolveUserByEncodedNameCached(
    int typeId,
    EncodedMetaString namespace,
    EncodedMetaString typeName,
  ) {
    final slot =
        _namedTypeLookupCacheIndex(typeId, namespace, typeName) &
        (_namedTypeLookupCache.length - 1);
    final cached = _namedTypeLookupCache[slot];
    if (cached != null &&
        cached.typeId == typeId &&
        identical(cached.namespace, namespace) &&
        identical(cached.typeName, typeName)) {
      return cached.resolved;
    }
    final resolved = resolveUserByEncodedName(namespace, typeName);
    _namedTypeLookupCache[slot] = _NamedTypeReadCacheEntry(
      typeId,
      namespace,
      typeName,
      resolved,
    );
    if (typeId < _lastNamedTypeById.length) {
      _lastNamedTypeById[typeId] = resolved;
    }
    return resolved;
  }

  SerializationFieldInfo serializationFieldInfo(
    FieldInfo field, {
    required int index,
  }) {
    final fieldType = field.fieldType;
    if (fieldType.isDynamic || (fieldType.isPrimitive && !fieldType.nullable)) {
      return SerializationFieldInfo(
        field: field,
        index: index,
        declaredTypeInfo: null,
        usesDeclaredType: false,
      );
    }
    final declaredTypeInfo = tryResolveFieldType(fieldType);
    return SerializationFieldInfo(
      field: field,
      index: index,
      declaredTypeInfo: declaredTypeInfo,
      usesDeclaredType:
          declaredTypeInfo != null
              ? usesDeclaredTypeInfo(
                config.compatible,
                fieldType,
                declaredTypeInfo,
              )
              : false,
    );
  }

  TypeMeta typeMetaForResolved(TypeInfo resolved) {
    final typeId = _typeIdFor(resolved);
    return TypeMeta(
      resolvedType: resolved,
      typeId: typeId,
      hasTypeDef: _hasTypeDef(typeId),
    );
  }

  TypeDef typeDefForResolved(TypeInfo resolved, {List<FieldInfo>? fields}) {
    final localTypeDef = resolved.typeDef;
    if (localTypeDef == null) {
      throw StateError('Type ${resolved.type} does not have TypeDef metadata.');
    }
    if (fields == null || identical(fields, localTypeDef.fields)) {
      return localTypeDef;
    }
    return _buildTypeDef(
      kind: resolved.kind,
      evolving: resolved.evolving,
      identityKind: resolved.identityKind,
      userTypeId: resolved.userTypeId,
      encodedNamespace: resolved.encodedNamespace,
      encodedTypeName: resolved.encodedTypeName,
      fields: fields,
    )!;
  }

  void writeTypeMeta(
    Buffer buffer,
    TypeInfo resolved, {
    required LinkedHashMap<TypeDef, int> typeDefIds,
    required MetaStringWriter metaStringWriter,
  }) {
    final typeId = _typeIdFor(resolved);
    if (_hasTypeDef(typeId)) {
      buffer.writeVarUint32Small7(typeId);
      _writeTypeDef(buffer, resolved.typeDef!, typeDefIds: typeDefIds);
      return;
    }
    if (_hasUserTypeId(typeId)) {
      buffer.writeVarUint32Small7(typeId);
      buffer.writeVarUint32(resolved.userTypeId!);
      return;
    }
    buffer.writeVarUint32Small7(typeId);
    if (_hasEncodedName(typeId)) {
      metaStringWriter.writeMetaString(buffer, resolved.encodedNamespace!);
      metaStringWriter.writeMetaString(buffer, resolved.encodedTypeName!);
    }
  }

  @pragma('vm:prefer-inline')
  bool _hasUserTypeId(int typeId) =>
      typeId == TypeIds.typedEnum ||
      typeId == TypeIds.typedStruct ||
      typeId == TypeIds.typedExt ||
      typeId == TypeIds.typedUnion;

  @pragma('vm:prefer-inline')
  bool _hasTypeDef(int typeId) =>
      typeId == TypeIds.compatibleStruct ||
      (config.compatible &&
          (typeId == TypeIds.namedEnum ||
              typeId == TypeIds.namedStruct ||
              typeId == TypeIds.namedExt ||
              typeId == TypeIds.namedUnion));

  @pragma('vm:prefer-inline')
  bool _hasEncodedName(int typeId) =>
      typeId == TypeIds.namedEnum ||
      typeId == TypeIds.namedStruct ||
      typeId == TypeIds.namedExt ||
      typeId == TypeIds.namedUnion;

  @pragma('vm:prefer-inline')
  int _typeIdFor(TypeInfo resolved) {
    switch (resolved.kind) {
      case RegistrationKind.builtin:
        return resolved.typeId;
      case RegistrationKind.enumType:
        return switch (resolved.identityKind) {
          TypeIdentityKind.unbound => TypeIds.enumType,
          TypeIdentityKind.byId => TypeIds.typedEnum,
          TypeIdentityKind.byName => TypeIds.namedEnum,
        };
      case RegistrationKind.ext:
        return switch (resolved.identityKind) {
          TypeIdentityKind.unbound => TypeIds.ext,
          TypeIdentityKind.byId => TypeIds.typedExt,
          TypeIdentityKind.byName => TypeIds.namedExt,
        };
      case RegistrationKind.union:
        return switch (resolved.identityKind) {
          TypeIdentityKind.unbound => TypeIds.union,
          TypeIdentityKind.byId => TypeIds.typedUnion,
          TypeIdentityKind.byName => TypeIds.namedUnion,
        };
      case RegistrationKind.struct:
        if (config.compatible && resolved.evolving) {
          return TypeIds.compatibleStruct;
        }
        return switch (resolved.identityKind) {
          TypeIdentityKind.unbound => TypeIds.struct,
          TypeIdentityKind.byId => TypeIds.typedStruct,
          TypeIdentityKind.byName => TypeIds.namedStruct,
        };
    }
  }

  @pragma('vm:prefer-inline')
  TypeInfo readTypeMeta(
    Buffer buffer, {
    TypeInfo? expectedNamedType,
    required List<CheckedTypeDef> sharedTypes,
    required MetaStringReader metaStringReader,
    bool allowSkipUnknown = false,
  }) {
    final expected = expectedNamedType;
    if (expected != null && _hasTypeDef(_typeIdFor(expected))) {
      final resolved = readExpectedTypeDefMeta(
        buffer,
        expected,
        sharedTypes: sharedTypes,
      );
      if (resolved != null) {
        return resolved;
      }
    }
    final typeMeta = _typeMetaDecoder.read(
      buffer,
      config: config,
      resolveBuiltinTypeId: resolveBuiltinTypeId,
      resolveUserById: (wireTypeId, id) {
        final registered = _registeredById[id];
        if (registered != null) {
          if (expected != null &&
              !identical(registered.type, expected.type) &&
              expected.isRegistered) {
            // Check exact expected identity when wire carries a registered id
            // for a different type than the declared concrete target.
            if (!_wireTypeMatchesKind(wireTypeId, registered.kind)) {
              throw StateError(
                'Wire type id $wireTypeId does not match registered ${registered.type}.',
              );
            }
          }
          return registered;
        }
        if (expected != null && !expected.isRegistered) {
          if (!_wireTypeMatchesKind(wireTypeId, expected.kind)) {
            throw StateError(
              'Wire type id $wireTypeId does not match expected ${expected.type}.',
            );
          }
          return expected;
        }
        if (allowSkipUnknown) {
          if (wireTypeId == TypeIds.typedEnum) {
            return _skippedEnumTypeInfo;
          }
          if (wireTypeId == TypeIds.typedUnion) {
            return _skippedUnionTypeInfo;
          }
        }
        throw StateError('Unknown registered type id $id.');
      },
      resolveUserByEncodedNameCached: (wireTypeId, namespace, typeName) {
        final registered = _registeredByEncodedName[namespace]?[typeName];
        if (registered != null) {
          return registered;
        }
        if (expected != null && !expected.isRegistered) {
          if (!_wireTypeMatchesKind(wireTypeId, expected.kind)) {
            throw StateError(
              'Wire type id $wireTypeId does not match expected ${expected.type}.',
            );
          }
          return expected;
        }
        if (allowSkipUnknown) {
          if (wireTypeId == TypeIds.namedEnum) {
            return _skippedEnumTypeInfo;
          }
          if (wireTypeId == TypeIds.namedUnion) {
            return _skippedUnionTypeInfo;
          }
        }
        return resolveUserByEncodedNameCached(wireTypeId, namespace, typeName);
      },
      resolveUnboundNonEvolving: (wireTypeId) {
        if (expected != null) {
          if (!_wireTypeMatchesKind(wireTypeId, expected.kind)) {
            throw StateError(
              'Wire type id $wireTypeId does not match expected ${expected.type}.',
            );
          }
          return expected;
        }
        if (allowSkipUnknown) {
          if (wireTypeId == TypeIds.enumType) {
            return _skippedEnumTypeInfo;
          }
          if (wireTypeId == TypeIds.union) {
            return _skippedUnionTypeInfo;
          }
        }
        throw StateError(
          'Cannot dynamically deserialize UNBOUND type id $wireTypeId '
          'without a declared target type.',
        );
      },
      expectedNamedType: (typeId) {
        if (expected != null && _matchesNamedTypeId(expected, typeId)) {
          return expected;
        }
        return typeId < _lastNamedTypeById.length
            ? _lastNamedTypeById[typeId]
            : null;
      },
      readTypeDef:
          (wireTypeId) => _readTypeDef(
            buffer,
            wireTypeId: wireTypeId,
            sharedTypes: sharedTypes,
            expected: expected,
            allowSkipUnknown: allowSkipUnknown,
          ),
      readPackageMetaString:
          ([expected]) => metaStringReader.readMetaString(buffer, expected),
      readTypeNameMetaString:
          ([expected]) => metaStringReader.readMetaString(buffer, expected),
    );
    if (typeMeta.hasEncodedName && expected == null && !allowSkipUnknown) {
      _rememberNamedType(typeMeta.typeId, typeMeta.resolvedType);
    }
    return typeMeta.resolvedType;
  }

  TypeInfo? readExpectedTypeDefMeta(
    Buffer buffer,
    TypeInfo expected, {
    required List<CheckedTypeDef> sharedTypes,
  }) {
    final start = bufferReaderIndex(buffer);
    final typeId = buffer.readVarUint32Small7();
    final expectedWireTypeId = _typeIdFor(expected);
    if (typeId != expectedWireTypeId) {
      // Allow cross-kind evolving/named TypeDef combinations when compatible.
      if (!(typeId == TypeIds.compatibleStruct &&
              expected.isCompatibleStruct &&
              config.compatible) &&
          !(config.compatible &&
              _isIdentityOnlyTypeDefKind(typeId) &&
              _wireTypeMatchesKind(typeId, expected.kind))) {
        bufferSetReaderIndex(buffer, start);
        return null;
      }
    } else if (!_hasTypeDef(typeId)) {
      bufferSetReaderIndex(buffer, start);
      return null;
    }
    final marker = buffer.readVarUint32Small14();
    if ((marker & 1) == 1) {
      final entry = sharedTypes[marker >>> 1];
      final adapted = entry.adaptedFor(expected);
      if (adapted != null) {
        return adapted;
      }
      return _resolveCheckedTypeDefForTarget(
        entry,
        expected,
        wireTypeId: typeId,
      );
    }
    final headerValue = buffer.readInt64();
    final expectedTypeDef = expected.typeDef;
    if (expectedTypeDef != null &&
        expectedTypeDef.encoded.isNotEmpty &&
        TypeHeader.sameHash(expectedTypeDef.header, headerValue)) {
      // The expected local TypeInfo owns this 52-bit TypeDef hash. The current
      // size bits only bound and skip this frame; do not validate its low flags,
      // rehash its body, or publish to ParsedTypeMetaCache.
      TypeHeader.skipBody(buffer, headerValue);
      sharedTypes.add(expected.localCheckedTypeDef!);
      return expected;
    }
    final header = TypeHeader(headerValue);
    final cached = _parsedTypeMetaCache.lookup(header);
    if (cached != null) {
      // The checked cache owns the 52-bit identity. The current size bits only
      // bound and skip this frame; the miss path owns low-flag/body/hash/schema
      // validation before publication.
      final resolved =
          cached.adaptedFor(expected) ??
          _resolveCheckedTypeDefForTarget(cached, expected, wireTypeId: typeId);
      header.skipRemaining(buffer);
      sharedTypes.add(cached);
      return resolved;
    }
    final result = _readTypeDefWithHeaderForTarget(
      buffer,
      header,
      wireTypeId: typeId,
      expected: expected,
    );
    sharedTypes.add(result.entry);
    return result.adapted;
  }

  void _writeTypeDef(
    Buffer buffer,
    TypeDef typeDef, {
    required LinkedHashMap<TypeDef, int> typeDefIds,
  }) {
    final index = typeDefIds[typeDef];
    if (index != null) {
      buffer.writeVarUint32((index << 1) | 1);
      return;
    }
    final newIndex = typeDefIds.length;
    typeDefIds[typeDef] = newIndex;
    buffer.writeVarUint32(newIndex << 1);
    buffer.writeBytes(typeDef.encoded);
  }

  TypeDef? _buildTypeDef({
    required RegistrationKind kind,
    required bool evolving,
    required TypeIdentityKind identityKind,
    required int? userTypeId,
    required EncodedMetaString? encodedNamespace,
    required EncodedMetaString? encodedTypeName,
    required List<FieldInfo> fields,
  }) {
    final isFieldBearing = kind == RegistrationKind.struct && evolving;
    final wireTypeId = _typeDefWireTypeId(
      kind,
      identityKind: identityKind,
      evolving: evolving,
    );
    if (!isFieldBearing && identityKind != TypeIdentityKind.byName) {
      // Non-evolving UNBOUND and BY_ID types never write wire TypeDefs.
      // Structs still retain a local TypeDef for field metadata and schemaHash.
      if (kind == RegistrationKind.struct) {
        return TypeDef(
          evolving: false,
          wireTypeId: wireTypeId,
          identityKind: identityKind,
          userTypeId: userTypeId,
          encodedNamespace: encodedNamespace,
          encodedTypeName: encodedTypeName,
          fields: fields,
          header: Int64(0),
          encoded: Uint8List(0),
        );
      }
      return null;
    }
    final encoded = _encodeTypeDef(
      kind: kind,
      evolving: evolving,
      identityKind: identityKind,
      wireTypeId: wireTypeId,
      userTypeId: userTypeId,
      encodedNamespace: encodedNamespace,
      encodedTypeName: encodedTypeName,
      fields: isFieldBearing ? fields : const <FieldInfo>[],
    );
    final header = Buffer.wrap(encoded).readInt64();
    return TypeDef(
      evolving: evolving,
      wireTypeId: wireTypeId,
      identityKind: identityKind,
      userTypeId: userTypeId,
      encodedNamespace: encodedNamespace,
      encodedTypeName: encodedTypeName,
      fields: fields,
      header: header,
      encoded: encoded,
    );
  }

  Uint8List _encodeTypeDef({
    required RegistrationKind kind,
    required bool evolving,
    required TypeIdentityKind identityKind,
    required int wireTypeId,
    required int? userTypeId,
    required EncodedMetaString? encodedNamespace,
    required EncodedMetaString? encodedTypeName,
    required List<FieldInfo> fields,
  }) {
    final metaBuffer = Buffer();
    final isFieldBearing = wireTypeId == TypeIds.compatibleStruct;
    if (!isFieldBearing && fields.isNotEmpty) {
      throw StateError(
        'Identity-only TypeDef $wireTypeId cannot carry field metadata.',
      );
    }
    var classHeader = 0;
    metaBuffer.writeByte(0xff);
    if (isFieldBearing) {
      final inlineFieldCount =
          fields.length >= typeDefSmallFieldCountThreshold
              ? typeDefSmallFieldCountThreshold
              : fields.length;
      classHeader =
          typeDefFieldBearingFlag |
          (identityKind.index << typeDefIdentityKindShift) |
          inlineFieldCount;
      if (fields.length >= typeDefSmallFieldCountThreshold) {
        metaBuffer.writeVarUint32Small7(
          fields.length - typeDefSmallFieldCountThreshold,
        );
      }
      switch (identityKind) {
        case TypeIdentityKind.unbound:
          break;
        case TypeIdentityKind.byId:
          metaBuffer.writeVarUint32(userTypeId!);
        case TypeIdentityKind.byName:
          _writeTypeDefName(
            metaBuffer,
            encodedNamespace!.bytes,
            encoding: packageNameCompactEncoding(encodedNamespace.encoding),
          );
          _writeTypeDefName(
            metaBuffer,
            encodedTypeName!.bytes,
            encoding: typeNameCompactEncoding(encodedTypeName.encoding),
          );
      }
      for (final field in fields) {
        _writeTypeDefField(metaBuffer, field);
      }
    } else {
      if (identityKind != TypeIdentityKind.byName) {
        throw StateError('Identity-only TypeDef requires BY_NAME identity.');
      }
      classHeader = _identityOnlyTypeDefKindCode(wireTypeId);
      _writeTypeDefName(
        metaBuffer,
        encodedNamespace!.bytes,
        encoding: packageNameCompactEncoding(encodedNamespace.encoding),
      );
      _writeTypeDefName(
        metaBuffer,
        encodedTypeName!.bytes,
        encoding: typeNameCompactEncoding(encodedTypeName.encoding),
      );
    }
    metaBuffer.toBytes()[0] = classHeader;
    final body = metaBuffer.toBytes();
    final buffer = Buffer();
    buffer.writeInt64(typeDefHeader(body));
    if (body.length >= 0xff) {
      buffer.writeVarUint32(body.length - 0xff);
    }
    buffer.writeBytes(body);
    return buffer.toBytes();
  }

  void _writeTypeDefField(Buffer target, FieldInfo field) {
    final fieldType = field.fieldType;
    final usesTag = field.id >= 0;
    final encodedName = usesTag ? null : fieldNameMetaString(field.identifier);
    var size = usesTag ? field.id : encodedName!.bytes.length - 1;
    var header = fieldType.ref ? 1 : 0;
    if (fieldType.nullable) {
      header |= 1 << 1;
    }
    header |=
        ((size >= typeDefBigFieldNameThreshold
                ? typeDefBigFieldNameThreshold
                : size) <<
            2);
    header |=
        ((usesTag ? 3 : fieldNameCompactEncoding(encodedName!.encoding)) << 6);
    target.writeByte(header);
    if (size >= typeDefBigFieldNameThreshold) {
      target.writeVarUint32Small7(size - typeDefBigFieldNameThreshold);
    }
    _writeTypeDefFieldType(target, fieldType, writeFlags: false);
    if (!usesTag) {
      target.writeBytes(encodedName!.bytes);
    }
  }

  void _writeTypeDefFieldType(
    Buffer target,
    FieldType fieldType, {
    required bool writeFlags,
  }) {
    final typeId = _typeDefFieldTypeId(fieldType);
    if (writeFlags) {
      var encoded = typeId << 2;
      if (fieldType.nullable) {
        encoded |= 1 << 1;
      }
      if (fieldType.ref) {
        encoded |= 1;
      }
      target.writeVarUint32Small7(encoded);
    } else {
      target.writeUint8(typeId);
    }
    if (typeId == TypeIds.list || typeId == TypeIds.set) {
      _writeTypeDefFieldType(
        target,
        fieldType.arguments.single,
        writeFlags: true,
      );
    } else if (typeId == TypeIds.map) {
      _writeTypeDefFieldType(target, fieldType.arguments[0], writeFlags: true);
      _writeTypeDefFieldType(target, fieldType.arguments[1], writeFlags: true);
    }
  }

  void _writeTypeDefName(
    Buffer target,
    List<int> bytes, {
    required int encoding,
  }) {
    if (bytes.length >= typeDefBigNameThreshold) {
      target.writeByte((typeDefBigNameThreshold << 2) | encoding);
      target.writeVarUint32Small7(bytes.length - typeDefBigNameThreshold);
    } else {
      target.writeByte((bytes.length << 2) | encoding);
    }
    target.writeBytes(bytes);
  }

  int _typeDefWireTypeId(
    RegistrationKind kind, {
    required TypeIdentityKind identityKind,
    required bool evolving,
  }) {
    switch (kind) {
      case RegistrationKind.struct:
        if (evolving) {
          return TypeIds.compatibleStruct;
        }
        return switch (identityKind) {
          TypeIdentityKind.unbound => TypeIds.struct,
          TypeIdentityKind.byId => TypeIds.typedStruct,
          TypeIdentityKind.byName => TypeIds.namedStruct,
        };
      case RegistrationKind.enumType:
        return switch (identityKind) {
          TypeIdentityKind.unbound => TypeIds.enumType,
          TypeIdentityKind.byId => TypeIds.typedEnum,
          TypeIdentityKind.byName => TypeIds.namedEnum,
        };
      case RegistrationKind.ext:
        return switch (identityKind) {
          TypeIdentityKind.unbound => TypeIds.ext,
          TypeIdentityKind.byId => TypeIds.typedExt,
          TypeIdentityKind.byName => TypeIds.namedExt,
        };
      case RegistrationKind.union:
        return switch (identityKind) {
          TypeIdentityKind.unbound => TypeIds.union,
          TypeIdentityKind.byId => TypeIds.typedUnion,
          TypeIdentityKind.byName => TypeIds.namedUnion,
        };
      case RegistrationKind.builtin:
        throw StateError('Built-in types do not write TypeDef metadata.');
    }
  }

  int _strippedFieldTypeIdForResolved(TypeInfo resolved) {
    switch (resolved.kind) {
      case RegistrationKind.enumType:
        return TypeIds.enumType;
      case RegistrationKind.union:
        return TypeIds.union;
      case RegistrationKind.ext:
        return TypeIds.ext;
      case RegistrationKind.struct:
        return resolved.evolving ? TypeIds.compatibleStruct : TypeIds.struct;
      case RegistrationKind.builtin:
        return resolved.typeId;
    }
  }

  int _typeDefFieldTypeId(FieldType fieldType) {
    if (fieldType.typeId == TypeIds.unknown) {
      return TypeIds.unknown;
    }
    if (TypeIds.isPrimitive(fieldType.typeId) ||
        TypeIds.isContainer(fieldType.typeId) ||
        fieldType.typeId == TypeIds.string ||
        fieldType.typeId == TypeIds.binary ||
        fieldType.typeId == TypeIds.date ||
        fieldType.typeId == TypeIds.duration ||
        fieldType.typeId == TypeIds.timestamp ||
        fieldType.typeId == TypeIds.decimal) {
      return fieldType.typeId;
    }
    // FieldType in Fory 2.0 strips registration identity and retains only
    // semantic kind (ENUM, STRUCT/COMPATIBLE_STRUCT, EXT, UNION).
    final resolved = tryResolveFieldType(fieldType);
    if (resolved != null && resolved.kind != RegistrationKind.builtin) {
      return _strippedFieldTypeIdForResolved(resolved);
    }
    switch (fieldType.typeId) {
      case TypeIds.enumType:
      case TypeIds.typedEnum:
      case TypeIds.namedEnum:
        return TypeIds.enumType;
      case TypeIds.struct:
      case TypeIds.typedStruct:
      case TypeIds.namedStruct:
        return TypeIds.struct;
      case TypeIds.compatibleStruct:
        return TypeIds.compatibleStruct;
      case TypeIds.ext:
      case TypeIds.typedExt:
      case TypeIds.namedExt:
        return TypeIds.ext;
      case TypeIds.union:
      case TypeIds.typedUnion:
      case TypeIds.namedUnion:
        return TypeIds.union;
      default:
        return fieldType.ref ? TypeIds.unknown : fieldType.typeId;
    }
  }

  @pragma('vm:prefer-inline')
  TypeMeta _readTypeDef(
    Buffer buffer, {
    required int wireTypeId,
    required List<CheckedTypeDef> sharedTypes,
    TypeInfo? expected,
    bool allowSkipUnknown = false,
  }) {
    final marker = buffer.readVarUint32Small14();
    final isRef = (marker & 1) == 1;
    final index = marker >>> 1;
    if (isRef) {
      final entry = sharedTypes[index];
      final resolved = _resolveEntry(
        entry,
        wireTypeId: wireTypeId,
        expected: expected,
        allowSkipUnknown: allowSkipUnknown,
      );
      return TypeMeta(
        resolvedType: resolved,
        typeId: wireTypeId,
        hasTypeDef: true,
      );
    }
    final headerValue = buffer.readInt64();
    if (expected != null) {
      final expectedTypeDef = expected.typeDef;
      if (expectedTypeDef != null &&
          expectedTypeDef.encoded.isNotEmpty &&
          TypeHeader.sameHash(expectedTypeDef.header, headerValue)) {
        TypeHeader.skipBody(buffer, headerValue);
        sharedTypes.add(expected.localCheckedTypeDef!);
        return TypeMeta(
          resolvedType: expected,
          typeId: wireTypeId,
          hasTypeDef: true,
        );
      }
    }
    final header = TypeHeader(headerValue);
    final cached = _parsedTypeMetaCache.lookup(header);
    if (cached != null) {
      final resolved = _resolveEntry(
        cached,
        wireTypeId: wireTypeId,
        expected: expected,
        allowSkipUnknown: allowSkipUnknown,
      );
      header.skipRemaining(buffer);
      sharedTypes.add(cached);
      return TypeMeta(
        resolvedType: resolved,
        typeId: wireTypeId,
        hasTypeDef: true,
      );
    }
    if (expected != null) {
      final result = _readTypeDefWithHeaderForTarget(
        buffer,
        header,
        wireTypeId: wireTypeId,
        expected: expected,
      );
      sharedTypes.add(result.entry);
      return TypeMeta(
        resolvedType: result.adapted,
        typeId: wireTypeId,
        hasTypeDef: true,
      );
    }
    final result = _readDynamicOrSkipTypeDefWithHeader(
      buffer,
      header,
      wireTypeId: wireTypeId,
      allowSkipUnknown: allowSkipUnknown,
    );
    sharedTypes.add(result.entry);
    return TypeMeta(
      resolvedType: result.resolved,
      typeId: wireTypeId,
      hasTypeDef: true,
    );
  }

  @pragma('vm:prefer-inline')
  TypeInfo _resolveEntry(
    CheckedTypeDef entry, {
    required int wireTypeId,
    required TypeInfo? expected,
    required bool allowSkipUnknown,
  }) {
    if (expected != null) {
      final adapted = entry.adaptedFor(expected);
      if (adapted != null) {
        return adapted;
      }
      return _resolveCheckedTypeDefForTarget(
        entry,
        expected,
        wireTypeId: wireTypeId,
      );
    }
    final owner = entry.owner;
    if (owner != null) {
      final adapted = entry.adaptedFor(owner);
      if (adapted != null) {
        return adapted;
      }
      return _resolveCheckedTypeDefForTarget(
        entry,
        owner,
        wireTypeId: wireTypeId,
      );
    }
    if (allowSkipUnknown) {
      return _skippedTypeInfoForChecked(entry, wireTypeId: wireTypeId);
    }
    _throwUnregisteredDynamicTypeDef(entry.wireTypeDef);
  }

  @pragma('vm:never-inline')
  Never _throwUnregisteredDynamicTypeDef(TypeDef wireTypeDef) {
    switch (wireTypeDef.identityKind) {
      case TypeIdentityKind.unbound:
        throw StateError(
          'Cannot dynamically deserialize UNBOUND type without a declared target type.',
        );
      case TypeIdentityKind.byId:
        throw StateError(
          'Unknown registered type id ${wireTypeDef.userTypeId}.',
        );
      case TypeIdentityKind.byName:
        final ns = wireTypeDef.encodedNamespace;
        final name = wireTypeDef.encodedTypeName;
        throw StateError(
          'Unknown named type '
          '${ns == null ? '' : decodePackageMetaString(ns.bytes, ns.encoding)}.'
          '${name == null ? '' : decodeTypeNameMetaString(name.bytes, name.encoding)}.',
        );
    }
  }

  @pragma('vm:never-inline')
  TypeInfo _skippedTypeInfoForChecked(
    CheckedTypeDef entry, {
    required int wireTypeId,
  }) {
    if (wireTypeId == TypeIds.compatibleStruct) {
      final existing = entry.skippedStructTypeInfo;
      if (existing != null) {
        return existing;
      }
      final wireTypeDef = entry.wireTypeDef;
      final skipped = TypeInfo(
        type: _SkippedUnknownStruct,
        kind: RegistrationKind.struct,
        typeId: TypeIds.compatibleStruct,
        supportsRef: true,
        needsRootRef: false,
        usesNestedTypeDefinitions: true,
        readDataAlwaysAdvances: _fieldsReadDataAlwaysAdvances(
          wireTypeDef.fields,
        ),
        evolving: true,
        fields: wireTypeDef.fields,
        serializer: _SkippedStructSerializer(wireTypeDef),
        structSerializer: null,
        identityKind: wireTypeDef.identityKind,
        userTypeId: wireTypeDef.userTypeId,
        namespace: null,
        typeName: null,
        encodedNamespace: wireTypeDef.encodedNamespace,
        encodedTypeName: wireTypeDef.encodedTypeName,
        typeDef: null,
        remoteTypeDef: wireTypeDef,
        isSkippedStruct: true,
      );
      entry.skippedStructTypeInfo = skipped;
      return skipped;
    }
    if (wireTypeId == TypeIds.namedEnum) {
      return _skippedEnumTypeInfo;
    }
    if (wireTypeId == TypeIds.namedUnion) {
      return _skippedUnionTypeInfo;
    }
    _throwUnregisteredDynamicTypeDef(entry.wireTypeDef);
  }

  @pragma('vm:never-inline')
  TypeDef _decodeWireTypeDef(Buffer buffer, TypeHeader header) {
    header.validateGlobal();
    final metaSize = header.readMetaSize(buffer);
    if (metaSize > config.maxTypeMetaBytes) {
      throw StateError(
        'Type metadata body size $metaSize exceeds maxTypeMetaBytes '
        '${config.maxTypeMetaBytes}. The data may be malicious. If the data '
        'is not malicious, please increase maxTypeMetaBytes.',
      );
    }
    // maxTypeMetaBytes is only a size cap. Prove the declared body bytes are
    // readable before readBytes allocates/copies from the attacker-controlled size.
    buffer.checkReadableBytes(metaSize);
    final metaBody = buffer.readBytes(metaSize);
    final metaBytes = Buffer.wrap(metaBody);
    final classHeader = metaBytes.readUint8();
    final isFieldBearing = (classHeader & typeDefFieldBearingFlag) != 0;
    var fieldCount = 0;
    TypeIdentityKind identityKind;
    int wireTypeId;
    if (isFieldBearing) {
      final idBits =
          (classHeader & typeDefIdentityKindMask) >>> typeDefIdentityKindShift;
      if (idBits == 3) {
        throw StateError('Invalid TypeDef identity kind bits 0b11.');
      }
      identityKind = TypeIdentityKind.values[idBits];
      wireTypeId = TypeIds.compatibleStruct;
      fieldCount = classHeader & typeDefSmallFieldCountThreshold;
      if (fieldCount == typeDefSmallFieldCountThreshold) {
        fieldCount += metaBytes.readVarUint32Small7();
      }
      if (fieldCount > config.maxTypeFields) {
        throw StateError(
          'Type metadata field count $fieldCount exceeds maxTypeFields '
          '${config.maxTypeFields}. The data may be malicious. If the data '
          'is not malicious, please increase maxTypeFields.',
        );
      }
    } else {
      if ((classHeader & 0x70) != 0) {
        throw StateError('Invalid TypeDef kind header.');
      }
      wireTypeId = _identityOnlyTypeDefTypeId(classHeader & 0x0f);
      identityKind = TypeIdentityKind.byName;
    }
    EncodedMetaString? encodedNamespace;
    EncodedMetaString? encodedTypeName;
    int? userTypeId;
    switch (identityKind) {
      case TypeIdentityKind.unbound:
        break;
      case TypeIdentityKind.byId:
        userTypeId = metaBytes.readVarUint32();
      case TypeIdentityKind.byName:
        encodedNamespace = _readTypeDefName(metaBytes, packageNameEncoding);
        encodedTypeName = _readTypeDefName(metaBytes, typeNameEncoding);
    }
    if (fieldCount > metaBytes.readableBytes) {
      throw StateError(
        'Type metadata field count exceeds available body bytes.',
      );
    }
    final fields = <FieldInfo>[];
    for (var i = 0; i < fieldCount; i += 1) {
      fields.add(_readTypeDefField(metaBytes));
    }
    if (!isFieldBearing && fields.isNotEmpty) {
      throw StateError('Identity-only TypeDef cannot carry field metadata.');
    }
    if (metaBytes.readableBytes != 0) {
      throw StateError('Invalid TypeDef metadata size.');
    }
    header.validateBodyHash(metaBody);
    if (isFieldBearing) {
      final error = _fieldIdentityError(fields);
      if (error != null) {
        throw StateError('Invalid remote TypeDef: $error');
      }
    }
    return TypeDef(
      evolving: isFieldBearing,
      wireTypeId: wireTypeId,
      identityKind: identityKind,
      userTypeId: userTypeId,
      encodedNamespace: encodedNamespace,
      encodedTypeName: encodedTypeName,
      fields:
          isFieldBearing
              ? List<FieldInfo>.unmodifiable(fields)
              : const <FieldInfo>[],
      header: header.value,
      encoded: Uint8List(0),
    );
  }

  TypeInfo? _tryLookupRegisteredOwner(TypeDef wireTypeDef) {
    switch (wireTypeDef.identityKind) {
      case TypeIdentityKind.unbound:
        return null;
      case TypeIdentityKind.byId:
        return _registeredById[wireTypeDef.userTypeId!];
      case TypeIdentityKind.byName:
        return _registeredByEncodedName[wireTypeDef
            .encodedNamespace!]?[wireTypeDef.encodedTypeName!];
    }
  }

  void _validateWireTypeDefForTarget(
    TypeDef wireTypeDef,
    TypeInfo expected, {
    required int wireTypeId,
  }) {
    if (!_wireTypeMatchesKind(wireTypeDef.wireTypeId, expected.kind)) {
      throw StateError(
        'TypeDef kind ${wireTypeDef.wireTypeId} does not match expected ${expected.type}.',
      );
    }
    if (wireTypeDef.wireTypeId != wireTypeId) {
      throw StateError(
        'TypeDef wire kind ${wireTypeDef.wireTypeId} does not match frame type $wireTypeId.',
      );
    }
    if (wireTypeDef.wireTypeId == TypeIds.compatibleStruct &&
        !expected.evolving) {
      throw StateError(
        'Non-evolving struct ${expected.type} cannot decode COMPATIBLE_STRUCT metadata.',
      );
    }
    if (expected.isRegistered) {
      switch (wireTypeDef.identityKind) {
        case TypeIdentityKind.unbound:
          // Asymmetric Registered reader <- Unregistered writer is allowed.
          break;
        case TypeIdentityKind.byId:
          if (expected.identityKind != TypeIdentityKind.byId ||
              expected.userTypeId != wireTypeDef.userTypeId) {
            throw StateError(
              'TypeDef owner mismatch: expected ${expected.type} '
              '(id=${expected.userTypeId}), got id=${wireTypeDef.userTypeId}.',
            );
          }
        case TypeIdentityKind.byName:
          if (expected.identityKind != TypeIdentityKind.byName ||
              !identical(
                wireTypeDef.encodedNamespace,
                expected.encodedNamespace,
              ) ||
              !identical(
                wireTypeDef.encodedTypeName,
                expected.encodedTypeName,
              )) {
            throw StateError('TypeDef owner mismatch for ${expected.type}.');
          }
      }
    } else if (wireTypeDef.identityKind != TypeIdentityKind.unbound) {
      final owner = _tryLookupRegisteredOwner(wireTypeDef);
      if (owner != null && !identical(owner.type, expected.type)) {
        throw StateError(
          'TypeDef owner mismatch: expected ${expected.type}, got ${owner.type}.',
        );
      }
    }
  }

  @pragma('vm:never-inline')
  TypeInfo _adaptWireTypeDefForTarget(
    TypeDef wireTypeDef,
    TypeInfo target, {
    required bool persistent,
  }) {
    if (wireTypeDef.wireTypeId != TypeIds.compatibleStruct) {
      return target;
    }
    final localTypeDef = target.typeDef;
    if (localTypeDef != null &&
        localTypeDef.encoded.isNotEmpty &&
        TypeHeader.sameHash(localTypeDef.header, wireTypeDef.header)) {
      return target;
    }
    final localStructSerializer = target.structSerializer;
    if (localStructSerializer != null &&
        localStructSerializer.isIsomorphicRemoteTypeDef(wireTypeDef)) {
      // Isomorphic Fast-Path Promotion: remote fields match local fields in
      // exact order and type (differing only by wire identity). Reuse local
      // exact TypeInfo so generated exact-layout readers execute directly.
      return target;
    }
    final remoteResolved = TypeInfo(
      type: target.type,
      kind: target.kind,
      typeId: target.typeId,
      supportsRef: target.supportsRef,
      needsRootRef: target.needsRootRef,
      usesNestedTypeDefinitions: target.usesNestedTypeDefinitions,
      readDataAlwaysAdvances: _fieldsReadDataAlwaysAdvances(wireTypeDef.fields),
      evolving: target.evolving,
      fields: target.fields,
      serializer: target.serializer,
      // An overflow schema must not populate the registered serializer's layout cache.
      structSerializer:
          !persistent
              ? StructSerializer(target.serializer, localTypeDef!, this)
              : localStructSerializer,
      identityKind: target.identityKind,
      userTypeId: target.userTypeId,
      namespace: target.namespace,
      typeName: target.typeName,
      encodedNamespace: target.encodedNamespace,
      encodedTypeName: target.encodedTypeName,
      typeDef: target.typeDef,
      localCheckedTypeDef: target.localCheckedTypeDef,
      remoteTypeDef: wireTypeDef,
    );
    remoteResolved.structSerializer?.validateCompatibleTypeInfo(remoteResolved);
    return remoteResolved;
  }

  @pragma('vm:never-inline')
  TypeInfo _resolveCheckedTypeDefForTarget(
    CheckedTypeDef entry,
    TypeInfo expected, {
    required int wireTypeId,
  }) {
    _validateWireTypeDefForTarget(
      entry.wireTypeDef,
      expected,
      wireTypeId: wireTypeId,
    );
    final header = TypeHeader(entry.header);
    final isCached = identical(_parsedTypeMetaCache.lookup(header), entry);
    var allowPersist = isCached;
    String? unboundKey;
    if (allowPersist &&
        entry.wireTypeDef.identityKind == TypeIdentityKind.unbound) {
      unboundKey = _typeDefCacheKey(
        wireTypeDef: entry.wireTypeDef,
        target: expected,
      );
      allowPersist = unboundKey != null;
    }
    final adapted = _adaptWireTypeDefForTarget(
      entry.wireTypeDef,
      expected,
      persistent: allowPersist,
    );
    if (allowPersist) {
      entry.rememberAdaptation(expected, adapted);
      if (unboundKey != null) {
        _recordRemoteTypeDef(unboundKey);
      }
    }
    return adapted;
  }

  @pragma('vm:never-inline')
  ({CheckedTypeDef entry, TypeInfo adapted}) _readTypeDefWithHeaderForTarget(
    Buffer buffer,
    TypeHeader header, {
    required int wireTypeId,
    required TypeInfo expected,
  }) {
    final wireTypeDef = _decodeWireTypeDef(buffer, header);
    _validateWireTypeDefForTarget(
      wireTypeDef,
      expected,
      wireTypeId: wireTypeId,
    );
    final localTypeDef = expected.typeDef;
    if (localTypeDef != null &&
        localTypeDef.encoded.isNotEmpty &&
        TypeHeader.sameHash(localTypeDef.header, header.value)) {
      return (entry: expected.localCheckedTypeDef!, adapted: expected);
    }
    final owner = _tryLookupRegisteredOwner(wireTypeDef);
    final remoteSchemaKey = _typeDefCacheKey(
      wireTypeDef: wireTypeDef,
      target: expected,
    );
    final adapted = _adaptWireTypeDefForTarget(
      wireTypeDef,
      expected,
      persistent: remoteSchemaKey != null,
    );
    final entry = CheckedTypeDef(
      wireTypeDef: wireTypeDef,
      owner: owner,
      initialTarget: expected,
      initialAdapted: adapted,
    );
    if (remoteSchemaKey != null) {
      _parsedTypeMetaCache.remember(header, entry);
      _recordRemoteTypeDef(remoteSchemaKey);
    }
    return (entry: entry, adapted: adapted);
  }

  @pragma('vm:never-inline')
  ({CheckedTypeDef entry, TypeInfo resolved})
  _readDynamicOrSkipTypeDefWithHeader(
    Buffer buffer,
    TypeHeader header, {
    required int wireTypeId,
    required bool allowSkipUnknown,
  }) {
    final wireTypeDef = _decodeWireTypeDef(buffer, header);
    if (wireTypeDef.wireTypeId != wireTypeId) {
      throw StateError(
        'TypeDef wire kind ${wireTypeDef.wireTypeId} does not match frame type $wireTypeId.',
      );
    }
    final owner = _tryLookupRegisteredOwner(wireTypeDef);
    if (owner != null) {
      _validateWireTypeDefForTarget(wireTypeDef, owner, wireTypeId: wireTypeId);
      final localTypeDef = owner.typeDef;
      if (localTypeDef != null &&
          localTypeDef.encoded.isNotEmpty &&
          TypeHeader.sameHash(localTypeDef.header, header.value)) {
        return (entry: owner.localCheckedTypeDef!, resolved: owner);
      }
      final remoteSchemaKey = _typeDefCacheKey(
        wireTypeDef: wireTypeDef,
        target: owner,
      );
      final adapted = _adaptWireTypeDefForTarget(
        wireTypeDef,
        owner,
        persistent: remoteSchemaKey != null,
      );
      final entry = CheckedTypeDef(
        wireTypeDef: wireTypeDef,
        owner: owner,
        initialTarget: owner,
        initialAdapted: adapted,
      );
      if (remoteSchemaKey != null) {
        _parsedTypeMetaCache.remember(header, entry);
        _recordRemoteTypeDef(remoteSchemaKey);
      }
      return (entry: entry, resolved: adapted);
    }
    if (!allowSkipUnknown) {
      _throwUnregisteredDynamicTypeDef(wireTypeDef);
    }
    final entry = CheckedTypeDef(wireTypeDef: wireTypeDef, owner: null);
    final skipped = _skippedTypeInfoForChecked(entry, wireTypeId: wireTypeId);
    if (wireTypeDef.identityKind == TypeIdentityKind.unbound) {
      if (_anonymousUnboundSchemaVersions < config.maxSchemaVersionsPerType) {
        _parsedTypeMetaCache.remember(header, entry);
        _anonymousUnboundSchemaVersions += 1;
      }
    } else {
      final remoteSchemaKey = _typeDefCacheKey(
        wireTypeDef: wireTypeDef,
        target: null,
      );
      if (remoteSchemaKey != null) {
        _parsedTypeMetaCache.remember(header, entry);
        _recordRemoteTypeDef(remoteSchemaKey);
      }
    }
    return (entry: entry, resolved: skipped);
  }

  @pragma('vm:never-inline')
  String? _typeDefCacheKey({
    required TypeDef wireTypeDef,
    required TypeInfo? target,
  }) {
    final String key;
    switch (wireTypeDef.identityKind) {
      case TypeIdentityKind.byId:
        key = 'i${wireTypeDef.userTypeId}';
      case TypeIdentityKind.byName:
        final ns = wireTypeDef.encodedNamespace;
        final name = wireTypeDef.encodedTypeName;
        final nsStr =
            ns == null ? '' : decodePackageMetaString(ns.bytes, ns.encoding);
        final nameStr =
            name == null
                ? ''
                : decodeTypeNameMetaString(name.bytes, name.encoding);
        key = 'n$nsStr\u0000$nameStr';
      case TypeIdentityKind.unbound:
        if (target == null) {
          return null;
        }
        key = 'u${identityHashCode(target)}';
    }
    final versionsForType = _remoteSchemaVersionsByType[key] ?? 0;
    if (versionsForType >= config.maxSchemaVersionsPerType) {
      return null;
    }
    if (versionsForType == 0 &&
        _remoteSchemaVersionsByType.length >= _maxRemoteTypeMetaKeys) {
      return null;
    }
    final acceptedTypeCount =
        versionsForType == 0
            ? _remoteSchemaVersionsByType.length + 1
            : _remoteSchemaVersionsByType.length;
    // Division preserves `total >= typeCount * average` without producing an
    // unsafe integer on Dart's JavaScript targets.
    if (_totalAcceptedSchemaVersions >= _minRemoteTypeMetaLimit &&
        _totalAcceptedSchemaVersions ~/ acceptedTypeCount >=
            config.maxAverageSchemaVersionsPerType) {
      return null;
    }
    return key;
  }

  void _recordRemoteTypeDef(String key) {
    final versionsForType = _remoteSchemaVersionsByType[key] ?? 0;
    _remoteSchemaVersionsByType[key] = versionsForType + 1;
    _totalAcceptedSchemaVersions += 1;
  }

  EncodedMetaString _readTypeDefName(
    Buffer source,
    int Function(int compactEncoding) decodeEncoding,
  ) {
    final header = source.readUint8();
    final compactEncoding = header & 0x03;
    var size = header >>> 2;
    if (size == typeDefBigNameThreshold) {
      size += source.readVarUint32Small7();
    }
    source.checkReadableBytes(size);
    return canonicalizeEncodedMetaString(
      EncodedMetaString(
        Uint8List.fromList(source.readBytes(size)),
        decodeEncoding(compactEncoding),
      ),
    );
  }

  FieldInfo _readTypeDefField(Buffer source) {
    final fieldHeader = source.readByte();
    final encoding = (fieldHeader >>> 6) & 0x03;
    final fieldRef = (fieldHeader & 1) == 1;
    final fieldNullable = (fieldHeader & (1 << 1)) != 0;
    var size = (fieldHeader >> 2) & 0x0f;
    if (size == typeDefBigFieldNameThreshold) {
      size += source.readVarUint32Small7();
    }
    size += 1;
    final isTag = encoding == 3;
    final tagId = isTag ? size - 1 : -1;
    if (tagId > _maxFieldId) {
      throw StateError('Field id exceeds the protocol range.');
    }
    final fieldType = _readTypeDefFieldType(
      source,
      typeId: source.readUint8(),
      nullable: fieldNullable,
      ref: fieldRef,
    );
    final String identifier;
    if (isTag) {
      identifier = tagId.toString();
    } else {
      source.checkReadableBytes(size);
      identifier = decodeFieldName(source.readBytes(size), encoding);
    }
    return FieldInfo(
      name: identifier,
      identifier: identifier,
      id: tagId,
      fieldType: fieldType,
    );
  }

  FieldType _readTypeDefFieldType(
    Buffer source, {
    required int typeId,
    required bool nullable,
    required bool ref,
    int nestedDepth = 0,
  }) {
    if (nestedDepth > config.maxDepth) {
      _throwTypeDefDepthExceeded();
    }
    final arguments = <FieldType>[];
    if (typeId == TypeIds.list || typeId == TypeIds.set) {
      arguments.add(_readNestedFieldType(source, nestedDepth + 1));
    } else if (typeId == TypeIds.map) {
      arguments.add(_readNestedFieldType(source, nestedDepth + 1));
      arguments.add(_readNestedFieldType(source, nestedDepth + 1));
    }
    return FieldType(
      type:
          typeId == TypeIds.enumType ||
                  typeId == TypeIds.typedEnum ||
                  typeId == TypeIds.namedEnum
              ? _RemoteEnumField
              : typeId == TypeIds.union ||
                  typeId == TypeIds.typedUnion ||
                  typeId == TypeIds.namedUnion
              ? _RemoteUnionField
              : Object,
      declaredTypeName: null,
      typeId: typeId,
      nullable: nullable,
      ref: ref,
      dynamic: typeId == TypeIds.unknown && !ref ? true : null,
      arguments: arguments,
    );
  }

  FieldType _readNestedFieldType(Buffer source, int nestedDepth) {
    final encoded = source.readVarUint32Small7();
    return _readTypeDefFieldType(
      source,
      typeId: encoded >>> 2,
      nullable: ((encoded >> 1) & 1) == 1,
      ref: (encoded & 1) == 1,
      nestedDepth: nestedDepth,
    );
  }

  @pragma('vm:never-inline')
  Never _throwTypeDefDepthExceeded() {
    throw StateError(
      'TypeDef field depth exceeded maxDepth ${config.maxDepth}.',
    );
  }

  TypeInfo resolveBuiltinTypeId(int typeId) {
    switch (typeId) {
      case TypeIds.boolType:
        return _builtin(bool, TypeIds.boolType);
      case TypeIds.int8:
        return _builtin(int, TypeIds.int8);
      case TypeIds.int16:
        return _builtin(int, TypeIds.int16);
      case TypeIds.int32:
        return _builtin(int, TypeIds.int32);
      case TypeIds.varInt32:
        return _builtin(int, TypeIds.varInt32);
      case TypeIds.int64:
        return _builtin(Int64, TypeIds.int64);
      case TypeIds.varInt64:
        return _builtin(int, TypeIds.varInt64);
      case TypeIds.taggedInt64:
        return _builtin(Int64, TypeIds.taggedInt64);
      case TypeIds.uint8:
        return _builtin(int, TypeIds.uint8);
      case TypeIds.uint16:
        return _builtin(int, TypeIds.uint16);
      case TypeIds.uint32:
        return _builtin(int, TypeIds.uint32);
      case TypeIds.varUint32:
        return _builtin(int, TypeIds.varUint32);
      case TypeIds.uint64:
        return _builtin(Uint64, TypeIds.uint64);
      case TypeIds.varUint64:
        return _builtin(Uint64, TypeIds.varUint64);
      case TypeIds.taggedUint64:
        return _builtin(Uint64, TypeIds.taggedUint64);
      case TypeIds.float16:
        return _builtin(double, TypeIds.float16);
      case TypeIds.bfloat16:
        return _builtin(double, TypeIds.bfloat16);
      case TypeIds.float32:
        return _builtin(Float32, TypeIds.float32);
      case TypeIds.float64:
        return _builtin(double, TypeIds.float64);
      case TypeIds.string:
        return _builtin(String, TypeIds.string);
      case TypeIds.list:
        return _builtin(List, TypeIds.list);
      case TypeIds.set:
        return _builtin(Set, TypeIds.set);
      case TypeIds.map:
        return _builtin(Map, TypeIds.map);
      case TypeIds.none:
        return _builtin(Null, TypeIds.none);
      case TypeIds.decimal:
        return _builtin(Decimal, TypeIds.decimal);
      case TypeIds.binary:
        return _builtin(Uint8List, TypeIds.binary);
      case TypeIds.date:
        return _builtin(LocalDate, TypeIds.date);
      case TypeIds.duration:
        return _builtin(Duration, TypeIds.duration);
      case TypeIds.timestamp:
        return _builtin(DateTime, TypeIds.timestamp);
      case TypeIds.boolArray:
        return _builtin(BoolList, TypeIds.boolArray);
      case TypeIds.int8Array:
        return _builtin(Int8List, TypeIds.int8Array);
      case TypeIds.int16Array:
        return _builtin(Int16List, TypeIds.int16Array);
      case TypeIds.int32Array:
        return _builtin(Int32List, TypeIds.int32Array);
      case TypeIds.int64Array:
        return _builtin(Int64List, TypeIds.int64Array);
      case TypeIds.uint8Array:
        return _builtin(Uint8List, TypeIds.uint8Array);
      case TypeIds.uint16Array:
        return _builtin(Uint16List, TypeIds.uint16Array);
      case TypeIds.uint32Array:
        return _builtin(Uint32List, TypeIds.uint32Array);
      case TypeIds.uint64Array:
        return _builtin(Uint64List, TypeIds.uint64Array);
      case TypeIds.float16Array:
        return _builtin(Float16List, TypeIds.float16Array);
      case TypeIds.bfloat16Array:
        return _builtin(Bfloat16List, TypeIds.bfloat16Array);
      case TypeIds.float32Array:
        return _builtin(Float32List, TypeIds.float32Array);
      case TypeIds.float64Array:
        return _builtin(Float64List, TypeIds.float64Array);
      default:
        throw StateError('Unsupported builtin type id $typeId.');
    }
  }

  TypeInfo resolveExpectedRootType<T>(TypeInfo resolved) {
    if ((_isType<T, Int64>() || _isType<T, Int64?>()) &&
        resolved.typeId == TypeIds.varInt64) {
      return _builtin(Int64, TypeIds.varInt64);
    }
    return resolved;
  }

  TypeInfo _builtin(Type type, int typeId) {
    final key = _BuiltinKey(type, typeId);
    final cached = _builtinByKey[key];
    if (cached != null) {
      return cached;
    }
    final resolved = TypeInfo(
      type: type,
      kind: RegistrationKind.builtin,
      typeId: typeId,
      supportsRef: TypeIds.supportsRef(typeId),
      needsRootRef: false,
      usesNestedTypeDefinitions: false,
      readDataAlwaysAdvances: typeId != TypeIds.none,
      evolving: false,
      fields: const <FieldInfo>[],
      serializer: _builtinSerializerFor(typeId, type),
      structSerializer: null,
      identityKind: TypeIdentityKind.unbound,
      userTypeId: null,
      namespace: null,
      typeName: null,
      encodedNamespace: null,
      encodedTypeName: null,
      typeDef: null,
      remoteTypeDef: null,
    );
    _builtinByKey[key] = resolved;
    return resolved;
  }

  Serializer<Object?> _builtinSerializerFor(int typeId, Type type) {
    switch (typeId) {
      case TypeIds.boolType:
        return boolSerializer as Serializer<Object?>;
      case TypeIds.int8:
        return int8Serializer as Serializer<Object?>;
      case TypeIds.int16:
        return int16Serializer as Serializer<Object?>;
      case TypeIds.int32:
        return int32Serializer as Serializer<Object?>;
      case TypeIds.varInt32:
        return varInt32Serializer as Serializer<Object?>;
      case TypeIds.int64:
        return int64Serializer as Serializer<Object?>;
      case TypeIds.varInt64:
        return varInt64Serializer as Serializer<Object?>;
      case TypeIds.taggedInt64:
        return taggedInt64Serializer as Serializer<Object?>;
      case TypeIds.uint8:
        return uint8Serializer as Serializer<Object?>;
      case TypeIds.uint16:
        return uint16Serializer as Serializer<Object?>;
      case TypeIds.uint32:
        return uint32Serializer as Serializer<Object?>;
      case TypeIds.varUint32:
        return varUint32Serializer as Serializer<Object?>;
      case TypeIds.uint64:
        return uint64Serializer as Serializer<Object?>;
      case TypeIds.varUint64:
        return varUint64Serializer as Serializer<Object?>;
      case TypeIds.taggedUint64:
        return taggedUint64Serializer as Serializer<Object?>;
      case TypeIds.float16:
        return float16Serializer as Serializer<Object?>;
      case TypeIds.bfloat16:
        return bfloat16Serializer as Serializer<Object?>;
      case TypeIds.float32:
        return float32Serializer as Serializer<Object?>;
      case TypeIds.float64:
        return float64Serializer as Serializer<Object?>;
      case TypeIds.string:
        return stringSerializer as Serializer<Object?>;
      case TypeIds.none:
        return noneSerializer as Serializer<Object?>;
      case TypeIds.decimal:
        return decimalSerializer as Serializer<Object?>;
      case TypeIds.binary:
      case TypeIds.uint8Array:
        return binarySerializer as Serializer<Object?>;
      case TypeIds.boolArray:
        return boolArraySerializer as Serializer<Object?>;
      case TypeIds.int8Array:
        return int8ArraySerializer as Serializer<Object?>;
      case TypeIds.int16Array:
        return int16ArraySerializer as Serializer<Object?>;
      case TypeIds.int32Array:
        return int32ArraySerializer as Serializer<Object?>;
      case TypeIds.int64Array:
        return int64ArraySerializer as Serializer<Object?>;
      case TypeIds.uint16Array:
        return uint16ArraySerializer as Serializer<Object?>;
      case TypeIds.uint32Array:
        return uint32ArraySerializer as Serializer<Object?>;
      case TypeIds.uint64Array:
        return uint64ArraySerializer as Serializer<Object?>;
      case TypeIds.float16Array:
        return float16ArraySerializer as Serializer<Object?>;
      case TypeIds.bfloat16Array:
        return bfloat16ArraySerializer as Serializer<Object?>;
      case TypeIds.float32Array:
        return float32ArraySerializer as Serializer<Object?>;
      case TypeIds.float64Array:
        return float64ArraySerializer as Serializer<Object?>;
      case TypeIds.list:
        return listSerializer as Serializer<Object?>;
      case TypeIds.set:
        return setSerializer as Serializer<Object?>;
      case TypeIds.map:
        return mapSerializer as Serializer<Object?>;
      case TypeIds.date:
        return localDateSerializer as Serializer<Object?>;
      case TypeIds.duration:
        return durationSerializer as Serializer<Object?>;
      case TypeIds.timestamp:
        if (type == Timestamp) {
          return timestampSerializer as Serializer<Object?>;
        }
        return dateTimeSerializer as Serializer<Object?>;
      default:
        throw StateError('Unsupported builtin type id $typeId.');
    }
  }

  RegistrationKind _inferKind(Serializer serializer) {
    if (serializer is EnumSerializer) {
      return RegistrationKind.enumType;
    }
    if (serializer is UnionSerializer) {
      return RegistrationKind.union;
    }
    return RegistrationKind.ext;
  }

  int _defaultTypeIdForType(Type type) {
    if (type == bool) {
      return TypeIds.boolType;
    }
    if (type == int) {
      return TypeIds.varInt64;
    }
    if (type == Int64) {
      return TypeIds.varInt64;
    }
    if (type == Int64List) {
      return TypeIds.int64Array;
    }
    if (type == Uint64) {
      return TypeIds.varUint64;
    }
    if (type == Uint64List) {
      return TypeIds.uint64Array;
    }
    if (type == BoolList) {
      return TypeIds.list;
    }
    if (type == Float32) {
      return TypeIds.float32;
    }
    if (type == Decimal) {
      return TypeIds.decimal;
    }
    if (type == Float16List) {
      return TypeIds.float16Array;
    }
    if (type == Bfloat16List) {
      return TypeIds.bfloat16Array;
    }
    if (type == double) {
      return TypeIds.float64;
    }
    if (type == String) {
      return TypeIds.string;
    }
    if (type == Null) {
      return TypeIds.none;
    }
    if (type == List) {
      return TypeIds.list;
    }
    if (type == Set) {
      return TypeIds.set;
    }
    if (type == Map) {
      return TypeIds.map;
    }
    if (type == Uint8List) {
      return TypeIds.binary;
    }
    if (type == Duration) {
      return TypeIds.duration;
    }
    if (type == Timestamp) {
      return TypeIds.timestamp;
    }
    if (type == DateTime) {
      return TypeIds.timestamp;
    }
    if (type == LocalDate) {
      return TypeIds.date;
    }
    return TypeIds.unknown;
  }

  void _rememberResolved(
    Type type,
    TypeInfo resolved, {
    required TypeIdentityKind identityKind,
    required int? id,
    required String? namespace,
    required String? typeName,
    required List<RootContainerSpec> rootContainers,
  }) {
    _typeInfoByType[type] = resolved;
    _runtimeTypeValueCache.remove(type);
    for (final spec in rootContainers) {
      _rootContainersByType[spec.containerType] = spec;
    }
    switch (identityKind) {
      case TypeIdentityKind.unbound:
        // Never publish UNBOUND types into dynamic id/name lookup tables.
        return;
      case TypeIdentityKind.byId:
        _registeredById[id!] = resolved;
        return;
      case TypeIdentityKind.byName:
        _registeredByName[_nameKey(namespace!, typeName!)] = resolved;
        (_registeredByEncodedName[resolved.encodedNamespace!] ??=
                LinkedHashMap<EncodedMetaString, TypeInfo>.identity())[resolved
                .encodedTypeName!] =
            resolved;
    }
  }

  ({TypeIdentityKind identityKind, String? namespace, String? typeName})
  _resolveRegistrationName({
    required int? id,
    required String? namespace,
    required String? typeName,
  }) {
    final hasNumeric = id != null;
    final hasNamed = namespace != null || typeName != null;
    if (hasNumeric && hasNamed) {
      throw ArgumentError('Cannot specify both id and name.');
    }
    if (!hasNumeric && !hasNamed) {
      return (
        identityKind: TypeIdentityKind.unbound,
        namespace: null,
        typeName: null,
      );
    }
    if (namespace != null && typeName == null) {
      throw ArgumentError('typeName is required when namespace is provided.');
    }
    if (typeName == null) {
      return (
        identityKind: TypeIdentityKind.byId,
        namespace: null,
        typeName: null,
      );
    }
    var resolvedNamespace = namespace;
    var resolvedTypeName = typeName;
    if (resolvedNamespace == null) {
      final lastDot = typeName.lastIndexOf('.');
      if (lastDot >= 0) {
        resolvedNamespace = typeName.substring(0, lastDot);
        resolvedTypeName = typeName.substring(lastDot + 1);
      } else {
        resolvedNamespace = '';
      }
    }
    if (resolvedTypeName.isEmpty) {
      throw ArgumentError('name must include a non-empty type name.');
    }
    return (
      identityKind: TypeIdentityKind.byName,
      namespace: resolvedNamespace,
      typeName: resolvedTypeName,
    );
  }

  static String _nameKey(String namespace, String typeName) =>
      '$namespace::$typeName';

  EncodedMetaString _canonicalMetaString(EncodedMetaString encoded) {
    return internEncodedMetaString(encoded.bytes, encoding: encoded.encoding);
  }

  void _rememberNamedType(int typeId, TypeInfo resolved) {
    if (typeId < _lastNamedTypeById.length) {
      _lastNamedTypeById[typeId] = resolved;
    }
    final namespace = resolved.encodedNamespace;
    final typeName = resolved.encodedTypeName;
    if (namespace == null || typeName == null) {
      return;
    }
    final slot =
        _namedTypeLookupCacheIndex(typeId, namespace, typeName) &
        (_namedTypeLookupCache.length - 1);
    _namedTypeLookupCache[slot] = _NamedTypeReadCacheEntry(
      typeId,
      namespace,
      typeName,
      resolved,
    );
  }

  int _namedTypeLookupCacheIndex(
    int typeId,
    EncodedMetaString namespace,
    EncodedMetaString typeName,
  ) {
    return Object.hash(typeId, namespace.hash, typeName.hash);
  }

  Type _builtinTypeForFieldType(FieldType fieldType) {
    switch (fieldType.typeId) {
      case TypeIds.int64:
      case TypeIds.varInt64:
      case TypeIds.taggedInt64:
      case TypeIds.uint64:
      case TypeIds.varUint64:
      case TypeIds.taggedUint64:
      case TypeIds.int64Array:
      case TypeIds.uint64Array:
        break;
      default:
        return fieldType.type;
    }
    final declaredTypeName = fieldType.declaredTypeName;
    if (declaredTypeName != null) {
      if (_matchesDeclaredTypeName(declaredTypeName, 'Int64')) {
        return Int64;
      }
      if (_matchesDeclaredTypeName(declaredTypeName, 'Uint64')) {
        return Uint64;
      }
      if (_matchesDeclaredTypeName(declaredTypeName, 'Int64List')) {
        return Int64List;
      }
      if (_matchesDeclaredTypeName(declaredTypeName, 'Uint64List')) {
        return Uint64List;
      }
    }
    return fieldType.type;
  }

  bool _matchesDeclaredTypeName(String declaredTypeName, String typeName) {
    return declaredTypeName == typeName ||
        declaredTypeName.endsWith('.$typeName');
  }

  bool _matchesNamedTypeId(TypeInfo resolved, int typeId) {
    if (!resolved.isNamed) {
      return false;
    }
    switch (resolved.kind) {
      case RegistrationKind.enumType:
        return typeId == TypeIds.namedEnum;
      case RegistrationKind.struct:
        return typeId == TypeIds.namedStruct;
      case RegistrationKind.ext:
        return typeId == TypeIds.namedExt;
      case RegistrationKind.union:
        return typeId == TypeIds.namedUnion;
      case RegistrationKind.builtin:
        return false;
    }
  }
}

bool _isType<T, U>() => T == U;

final class _BuiltinKey {
  final Type type;
  final int typeId;

  const _BuiltinKey(this.type, this.typeId);

  @override
  bool operator ==(Object other) =>
      identical(this, other) ||
      other is _BuiltinKey && other.type == type && other.typeId == typeId;

  @override
  int get hashCode => Object.hash(type, typeId);
}

final class _NamedTypeReadCacheEntry {
  final int typeId;
  final EncodedMetaString namespace;
  final EncodedMetaString typeName;
  final TypeInfo resolved;

  const _NamedTypeReadCacheEntry(
    this.typeId,
    this.namespace,
    this.typeName,
    this.resolved,
  );
}

final class _EncodedMetaStringKey {
  final int encoding;
  final Uint8List bytes;
  final int _hashCode;

  _EncodedMetaStringKey(this.encoding, this.bytes)
    : _hashCode = Object.hash(encoding, Object.hashAll(bytes));

  @override
  int get hashCode => _hashCode;

  @override
  bool operator ==(Object other) {
    if (other is! _EncodedMetaStringKey || other.encoding != encoding) {
      return false;
    }
    if (identical(other.bytes, bytes)) {
      return true;
    }
    if (other.bytes.length != bytes.length) {
      return false;
    }
    for (var index = 0; index < bytes.length; index += 1) {
      if (other.bytes[index] != bytes[index]) {
        return false;
      }
    }
    return true;
  }
}
