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

import 'dart:typed_data';

import 'package:fory/src/meta/field_info.dart';
import 'package:fory/src/meta/meta_string.dart';
import 'package:fory/src/types/int64.dart';

enum TypeIdentityKind { unbound, byId, byName }

final class TypeDef {
  final bool evolving;
  final int wireTypeId;
  final TypeIdentityKind identityKind;
  final int? userTypeId;
  final EncodedMetaString? encodedNamespace;
  final EncodedMetaString? encodedTypeName;
  final List<FieldInfo> fields;
  final Int64 header;
  final Uint8List encoded;

  const TypeDef({
    required this.evolving,
    required this.wireTypeId,
    required this.identityKind,
    required this.userTypeId,
    required this.encodedNamespace,
    required this.encodedTypeName,
    required this.fields,
    required this.header,
    required this.encoded,
  });
}
