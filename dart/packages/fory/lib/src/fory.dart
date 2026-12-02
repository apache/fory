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

import 'package:meta/meta.dart';

import 'package:fory/src/codegen/generated_registry.dart';
import 'package:fory/src/memory/buffer.dart';
import 'package:fory/src/config.dart';
import 'package:fory/src/context/meta_string_reader.dart';
import 'package:fory/src/context/meta_string_writer.dart';
import 'package:fory/src/context/read_context.dart';
import 'package:fory/src/context/ref_reader.dart';
import 'package:fory/src/context/ref_writer.dart';
import 'package:fory/src/context/write_context.dart';
import 'package:fory/src/resolver/type_resolver.dart';
import 'package:fory/src/serializer/serializer.dart';

/// Root facade for Apache Fory xlang serialization in Dart.
///
/// Typical usage is:
/// 1. create a [Fory] instance
/// 2. register generated types or register custom serializers
/// 3. call [serialize] and [deserialize]
///
/// The Dart runtime only supports xlang payloads.
final class Fory {
  static const int _xlangHeaderFlag = 0x01;
  static const int _outOfBandHeaderFlag = 0x02;
  static const int _protocolGenMask = 0xc0;
  static const int _protocolGenV2 = 0x40;
  static const int _xlangV2Header = _protocolGenV2 | _xlangHeaderFlag;
  static const int _knownHeaderFlags =
      _protocolGenMask | _xlangHeaderFlag | _outOfBandHeaderFlag;

  late final Buffer _readBuffer;
  late final Buffer _writeBuffer;
  late final WriteContext _writeContext;
  late final ReadContext _readContext;
  late final TypeResolver _typeResolver;
  bool _registrationOpen = true;

  /// Creates a runtime configured by direct constructor options.
  ///
  /// The same instance can be reused across many operations. Each operation
  /// resets its transient read/write state before work starts.
  Fory({
    bool compatible = true,
    bool checkStructVersion = true,
    int maxDepth = Config.defaultMaxDepth,
    int maxTypeFields = Config.defaultMaxTypeFields,
    int maxTypeMetaBytes = Config.defaultMaxTypeMetaBytes,
    int maxSchemaVersionsPerType = Config.defaultMaxSchemaVersionsPerType,
    int maxAverageSchemaVersionsPerType =
        Config.defaultMaxAverageSchemaVersionsPerType,
    int maxGraphMemoryBytes = Config.defaultMaxGraphMemoryBytes,
    int maxUnbackedContainerItems = Config.defaultMaxUnbackedContainerItems,
  }) {
    final config = Config(
      compatible: compatible,
      checkStructVersion: checkStructVersion,
      maxDepth: maxDepth,
      maxTypeFields: maxTypeFields,
      maxTypeMetaBytes: maxTypeMetaBytes,
      maxSchemaVersionsPerType: maxSchemaVersionsPerType,
      maxAverageSchemaVersionsPerType: maxAverageSchemaVersionsPerType,
      maxGraphMemoryBytes: maxGraphMemoryBytes,
      maxUnbackedContainerItems: maxUnbackedContainerItems,
    );
    _readBuffer = Buffer();
    _writeBuffer = Buffer();
    _typeResolver = TypeResolver(config);
    _writeContext = WriteContext(
      config,
      _typeResolver,
      RefWriter(),
      MetaStringWriter(),
    );
    _readContext = ReadContext(
      config,
      _typeResolver,
      RefReader(),
      MetaStringReader(_typeResolver),
    );
  }

  /// Serializes [value] into a new byte array.
  ///
  /// Set [trackRef] to `true` only when the root value is a graph or container
  /// that needs shared-reference tracking and there is no field metadata to
  /// request it. Annotated fields should still use `@ForyField(ref: true)`.
  Uint8List serialize(Object? value, {bool trackRef = false}) {
    _writeBuffer.clear();
    serializeTo(value, _writeBuffer, trackRef: trackRef);
    return Uint8List.fromList(_writeBuffer.toBytes());
  }

  /// Serializes a non-null builtin [value] using the explicit xlang [typeId].
  ///
  /// This is the advanced escape hatch for root values whose xlang type must
  /// stay narrower than their Dart carrier type, such as writing a Dart `int`
  /// as xlang `VAR_INT32`. [typeId] must identify a builtin xlang type.
  Uint8List serializeBuiltin(
    Object value, {
    required int typeId,
    bool trackRef = false,
  }) {
    _writeBuffer.clear();
    serializeBuiltinTo(value, _writeBuffer, typeId: typeId, trackRef: trackRef);
    return Uint8List.fromList(_writeBuffer.toBytes());
  }

  /// Serializes [value] into [buffer].
  ///
  /// The target [buffer] is cleared before bytes are written. [trackRef] has
  /// the same root-level semantics as [serialize].
  void serializeTo(Object? value, Buffer buffer, {bool trackRef = false}) {
    if (_registrationOpen) {
      _freezeRegistration();
    }
    buffer.clear();
    _writeContext.prepare(buffer, trackRef: trackRef);
    try {
      buffer.writeUint8(_xlangV2Header);
      _writeContext.writeRootValue(value, trackRef: trackRef);
    } finally {
      _writeContext.reset();
    }
  }

  /// Serializes a non-null builtin [value] into [buffer] using the explicit
  /// xlang [typeId].
  ///
  /// The target [buffer] is cleared before bytes are written. [typeId] must
  /// identify a builtin xlang type.
  void serializeBuiltinTo(
    Object value,
    Buffer buffer, {
    required int typeId,
    bool trackRef = false,
  }) {
    if (_registrationOpen) {
      _freezeRegistration();
    }
    buffer.clear();
    _writeContext.prepare(buffer, trackRef: trackRef);
    try {
      buffer.writeUint8(_xlangV2Header);
      _writeContext.writeRootBuiltinValue(
        value,
        typeId: typeId,
        trackRef: trackRef,
      );
    } finally {
      _writeContext.reset();
    }
  }

  /// Deserializes [bytes] and then checks that the result is assignable to [T].
  ///
  /// When [T] is a locally registered struct/enum/ext/union (including an
  /// unregistered static codec bound via `register(Type)`), [T] also supplies
  /// the declared target type for Fory 2.0 `UNBOUND` wire payloads.
  T deserialize<T>(Uint8List bytes) {
    if (_registrationOpen) {
      _freezeRegistration();
    }
    _readBuffer.wrap(bytes);
    _readContext.prepare(_readBuffer);
    try {
      final header = _readBuffer.readUint8();
      if (header != _xlangV2Header) {
        _throwInvalidRootHeader(header);
      }
      final value = _readContext.readRefAs<T>();
      if (value is T) {
        return value;
      }
      throw StateError(
        'Deserialized value has type ${value.runtimeType}, expected $T.',
      );
    } finally {
      _readContext.reset();
    }
  }

  /// Deserializes a value from [buffer] and checks that it is assignable to
  /// [T].
  ///
  /// The wire metadata normally determines the decoded value type. Supplying
  /// [T] also preserves typed root `Int64` values for varint64 payloads and
  /// supplies the declared target type for Fory 2.0 `UNBOUND` wire payloads.
  ///
  /// Only xlang payloads are supported. This method consumes bytes from the
  /// current reader position of [buffer].
  T deserializeFrom<T>(Buffer buffer) {
    if (_registrationOpen) {
      _freezeRegistration();
    }
    final fullBytes = bufferBytes(buffer);
    if (bufferWriterIndex(buffer) == fullBytes.length) {
      return _deserializeBuffer<T>(buffer);
    }
    // ByteData bounds must match writerIndex so a malformed value cannot read
    // unwritten capacity. The public Buffer owner is restored after the root.
    final fullView = bufferByteData(buffer);
    final limitedBytes = bufferLimitToWriter(buffer);
    try {
      return _deserializeBuffer<T>(buffer);
    } finally {
      if (identical(bufferBytes(buffer), limitedBytes)) {
        bufferRestoreStorage(buffer, fullBytes, fullView);
      }
    }
  }

  T _deserializeBuffer<T>(Buffer buffer) {
    _readContext.prepare(buffer);
    try {
      final header = buffer.readUint8();
      if (header != _xlangV2Header) {
        _throwInvalidRootHeader(header);
      }
      final value = _readContext.readRefAs<T>();
      if (value is T) {
        return value;
      }
      throw StateError(
        'Deserialized value has type ${value.runtimeType}, expected $T.',
      );
    } finally {
      _readContext.reset();
    }
  }

  @pragma('vm:never-inline')
  void _freezeRegistration() {
    _registrationOpen = false;
    _typeResolver.finalizeRegistrations();
  }

  @pragma('vm:never-inline')
  Never _throwInvalidRootHeader(int header) {
    if ((header & _protocolGenMask) != _protocolGenV2) {
      throw StateError(
        'Unsupported protocol generation in root header bitmap '
        '0x${header.toRadixString(16)}.',
      );
    }
    if ((header & ~_knownHeaderFlags) != 0) {
      throw StateError(
        'Unsupported root header bitmap 0x${header.toRadixString(16)}.',
      );
    }
    if ((header & _outOfBandHeaderFlag) != 0) {
      throw StateError(
        'Out-of-band buffers are not supported by the Dart runtime.',
      );
    }
    throw StateError('Only xlang payloads are supported by the Dart runtime.');
  }

  /// Registers a generated type.
  ///
  /// Registration modes:
  /// - pass [id] for id-based registration,
  /// - pass [name] for name-based registration, or
  /// - omit both [id] and [name] to bind the local static codec as an
  ///   unregistered Fory 2.0 `UNBOUND` type (declared-type serialization without
  ///   dynamic `Object?` registration).
  ///
  /// [name] may include a namespace prefix separated by `.`, such as
  /// `example.Person`. The final segment is the type name.
  ///
  /// Generated struct and enum registration should normally flow through the
  /// generated Fory module, which installs generated metadata into the
  /// internal registry before calling this method. For custom serializers,
  /// including unions, use [registerSerializer]. Registration is permanently
  /// closed when this instance starts its first root serialization or
  /// deserialization operation.
  void register(Type type, {int? id, String? name}) {
    _checkRegistrationOpen();
    _typeResolver.registerGenerated(
      type,
      id: id,
      namespace: null,
      typeName: name,
    );
  }

  /// Registers a custom serializer for [type].
  ///
  /// Registration modes:
  /// - pass [id] for id-based registration,
  /// - pass [name] for name-based registration, or
  /// - omit both [id] and [name] to bind the local static codec as an
  ///   unregistered Fory 2.0 `UNBOUND` type.
  ///
  /// [name] may include a namespace prefix separated by `.`, such as
  /// `example.Person`. The final segment is the type name.
  ///
  /// This is the advanced escape hatch for external types, custom unions, or
  /// custom wire behavior. Prefer [register] for generated types. Registration
  /// is permanently closed when this instance starts its first root
  /// serialization or deserialization operation.
  void registerSerializer(
    Type type,
    Serializer serializer, {
    int? id,
    String? name,
  }) {
    _checkRegistrationOpen();
    _typeResolver.registerSerializer(
      type,
      serializer,
      id: id,
      namespace: null,
      typeName: name,
    );
  }

  /// Registers generated metadata without mutating the shared catalog after
  /// this instance's registration boundary has closed.
  @internal
  void registerGenerated(
    Type type,
    GeneratedTypeEntry entry, {
    int? id,
    String? name,
    void Function()? rememberLibrarySchemas,
  }) {
    _checkRegistrationOpen();
    rememberLibrarySchemas?.call();
    GeneratedTypeCatalog.remember(type, entry);
    _typeResolver.registerGenerated(
      type,
      id: id,
      namespace: null,
      typeName: name,
    );
  }

  void _checkRegistrationOpen() {
    if (!_registrationOpen) {
      throw StateError(
        'Types and serializers must be registered before the first root '
        'serialization or deserialization operation.',
      );
    }
  }
}
