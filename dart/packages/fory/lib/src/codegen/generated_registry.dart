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

import 'package:meta/meta.dart';

import 'package:fory/src/meta/field_info.dart';
import 'package:fory/src/serializer/serializer.dart';

enum GeneratedTypeKind { enumType, struct }

@internal
final class RootContainerSpec {
  final Type containerType;
  final int containerTypeId;
  final Type elementType;
  final bool elementNullable;
  final Type? keyType;
  final int? keyTypeId;
  final Object Function(Object raw) castContainer;

  const RootContainerSpec({
    required this.containerType,
    required this.containerTypeId,
    required this.elementType,
    required this.elementNullable,
    this.keyType,
    this.keyTypeId,
    required this.castContainer,
  });
}

@internal
final class GeneratedTypeEntry {
  final GeneratedTypeKind kind;
  final Serializer<Object?> Function() serializerFactory;
  final bool evolving;
  final bool needsRootRef;
  final bool usesNestedTypeDefinitions;
  final bool readDataAlwaysAdvances;
  final List<FieldInfo> fields;
  final List<RootContainerSpec> rootContainers;

  const GeneratedTypeEntry({
    required this.kind,
    required this.serializerFactory,
    this.evolving = true,
    this.needsRootRef = false,
    this.usesNestedTypeDefinitions = true,
    this.readDataAlwaysAdvances = false,
    this.fields = const <FieldInfo>[],
    this.rootContainers = const <RootContainerSpec>[],
  });
}

@internal
abstract final class GeneratedTypeCatalog {
  static final Map<Type, GeneratedTypeEntry> _byType =
      <Type, GeneratedTypeEntry>{};

  static void remember(Type type, GeneratedTypeEntry entry) {
    _byType[type] = entry;
  }

  static GeneratedTypeEntry? lookup(Type type) {
    return _byType[type];
  }
}
