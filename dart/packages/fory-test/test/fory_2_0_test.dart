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

import 'package:fory/fory.dart';
import 'package:test/test.dart';

part 'fory_2_0_test.fory.dart';

@ForyStruct()
enum F2Player { java, flash }

@ForyStruct()
final class F2Image {
  F2Image();

  String uri = '';
  String? title;
  int width = 0;
  int height = 0;
  int size = 0;
}

@ForyStruct()
final class F2Media {
  F2Media();

  String uri = '';
  String? title;
  int width = 0;
  int height = 0;
  String format = '';
  int duration = 0;
  int size = 0;
  int bitrate = 0;
  bool hasBitrate = false;
  List<String> persons = <String>[];
  F2Player player = F2Player.java;
  String? copyright;
}

@ForyStruct()
final class F2MediaContent {
  F2MediaContent();

  F2Media media = F2Media();
  List<F2Image> images = <F2Image>[];
}

@ForyStruct()
final class F2Point2D {
  F2Point2D([this.x = 0.0, this.y = 0.0]);

  double x;
  double y;

  @override
  bool operator ==(Object other) =>
      other is F2Point2D && other.x == x && other.y == y;

  @override
  int get hashCode => Object.hash(x, y);
}

@ForyStruct()
final class F2Vector2D {
  F2Vector2D([this.x = 0.0, this.y = 0.0]);

  double x;
  double y;

  @override
  bool operator ==(Object other) =>
      other is F2Vector2D && other.x == x && other.y == y;

  @override
  int get hashCode => Object.hash(x, y);
}

@ForyStruct()
final class F2Point2DWithZ {
  F2Point2DWithZ();

  double x = 0.0;
  double y = 0.0;
  double z = 0.0;
}

@ForyStruct()
final class F2GeometryPair {
  F2GeometryPair();

  F2Point2D point = F2Point2D();
  F2Vector2D vector = F2Vector2D();
}

@ForyStruct()
final class F2SharedPointHolder {
  F2SharedPointHolder();

  @ForyField(ref: true)
  F2Point2D? first;

  @ForyField(ref: true)
  F2Point2D? second;
}

@ForyStruct()
final class F2CyclicNode {
  F2CyclicNode();

  String label = '';

  @ForyField(ref: true)
  F2CyclicNode? next;
}

@ForyStruct()
final class F2SkipPayload {
  F2SkipPayload([this.tag = '', this.count = 0]);

  String tag;
  int count;
}

@ForyStruct()
final class F2EnvelopeV1 {
  F2EnvelopeV1();

  int id = 0;

  @ForyField(ref: true)
  F2SkipPayload? removedPayload;

  String label = '';
}

@ForyStruct()
final class F2EnvelopeV2 {
  F2EnvelopeV2();

  int id = 0;
  String label = '';
}

@ForyStruct()
final class F2RefEnvelopeV1 {
  F2RefEnvelopeV1();

  @ForyField(ref: true)
  F2SkipPayload? first;

  @ForyField(ref: true)
  F2SkipPayload? second;
}

@ForyStruct()
final class F2RefEnvelopeV2 {
  F2RefEnvelopeV2();

  @ForyField(ref: true)
  F2SkipPayload? second;
}

@ForyStruct(evolving: false)
final class F2FixedRecord {
  F2FixedRecord([this.a = 0, this.b = '']);

  int a;
  String b;
}

final class _F2CustomExt {
  const _F2CustomExt(this.value);

  final int value;

  @override
  bool operator ==(Object other) =>
      other is _F2CustomExt && other.value == value;

  @override
  int get hashCode => value.hashCode;
}

final class _F2CustomExtSerializer extends Serializer<_F2CustomExt> {
  const _F2CustomExtSerializer();

  @override
  void write(WriteContext context, _F2CustomExt value) {
    context.buffer.writeVarInt32(value.value);
  }

  @override
  _F2CustomExt read(ReadContext context) {
    return _F2CustomExt(context.buffer.readVarInt32());
  }
}

F2MediaContent _sampleMediaContent() {
  return F2MediaContent()
    ..media =
        (F2Media()
          ..uri = 'http://javaone.com/keynote.mpg'
          ..title = 'Javaone Keynote'
          ..width = 640
          ..height = 480
          ..format = 'video/mpg4'
          ..duration = 18000000
          ..size = 58982400
          ..bitrate = 262144
          ..hasBitrate = true
          ..persons = <String>['Bill Gates', 'Steve Jobs']
          ..player = F2Player.java
          ..copyright = 'None')
    ..images = <F2Image>[
      F2Image()
        ..uri = 'http://javaone.com/keynote_large.jpg'
        ..title = 'Javaone Keynote'
        ..width = 1024
        ..height = 768
        ..size = 2,
      F2Image()
        ..uri = 'http://javaone.com/keynote_small.jpg'
        ..title = 'Javaone Keynote'
        ..width = 320
        ..height = 240
        ..size = 1,
    ];
}

void _expectMediaContentEquals(F2MediaContent actual, F2MediaContent expected) {
  expect(actual.media.uri, expected.media.uri);
  expect(actual.media.title, expected.media.title);
  expect(actual.media.width, expected.media.width);
  expect(actual.media.height, expected.media.height);
  expect(actual.media.format, expected.media.format);
  expect(actual.media.duration, expected.media.duration);
  expect(actual.media.size, expected.media.size);
  expect(actual.media.bitrate, expected.media.bitrate);
  expect(actual.media.hasBitrate, expected.media.hasBitrate);
  expect(actual.media.persons, expected.media.persons);
  expect(actual.media.player, expected.media.player);
  expect(actual.media.copyright, expected.media.copyright);
  expect(actual.images.length, expected.images.length);
  for (var i = 0; i < expected.images.length; i += 1) {
    expect(actual.images[i].uri, expected.images[i].uri);
    expect(actual.images[i].title, expected.images[i].title);
    expect(actual.images[i].width, expected.images[i].width);
    expect(actual.images[i].height, expected.images[i].height);
    expect(actual.images[i].size, expected.images[i].size);
  }
}

Fory _buildMediaFory({required bool compatible, required String mode}) {
  final fory = Fory(compatible: compatible);
  switch (mode) {
    case 'unregistered':
      // Registering ONLY the root struct auto-cascades F2Media, F2Image, F2Player as UNBOUND.
      Fory20TestForyModule.register(fory, F2MediaContent);
    case 'by_id':
      Fory20TestForyModule.register(fory, F2Player, id: 100);
      Fory20TestForyModule.register(fory, F2Image, id: 101);
      Fory20TestForyModule.register(fory, F2Media, id: 102);
      Fory20TestForyModule.register(fory, F2MediaContent, id: 103);
    case 'by_name':
      Fory20TestForyModule.register(fory, F2Player, name: 'bench.Player');
      Fory20TestForyModule.register(fory, F2Image, name: 'bench.Image');
      Fory20TestForyModule.register(fory, F2Media, name: 'bench.Media');
      Fory20TestForyModule.register(
        fory,
        F2MediaContent,
        name: 'bench.MediaContent',
      );
    default:
      throw ArgumentError('Unknown mode $mode');
  }
  return fory;
}

void main() {
  group('Fory 2.0 protocol and unregistered serialization', () {
    test('emits 0x41 header and rejects 1.x and reserved generations', () {
      final fory = Fory();
      final bytes = fory.serialize('hello-v2');
      expect(bytes[0], 0x41);
      expect(fory.deserialize<String>(bytes), 'hello-v2');

      for (final bad in <int>[0x00, 0x01, 0x40, 0x81, 0xc1]) {
        final mutated = Uint8List.fromList(bytes)..[0] = bad;
        expect(() => fory.deserialize<String>(mutated), throwsStateError);
      }
    });

    test('MediaContent 14-combo registration & asymmetric matrix', () {
      final sample = _sampleMediaContent();
      const combos = <(String, String)>[
        ('unregistered', 'unregistered'),
        ('by_id', 'by_id'),
        ('by_name', 'by_name'),
        ('unregistered', 'by_id'),
        ('unregistered', 'by_name'),
        ('by_id', 'unregistered'),
        ('by_name', 'unregistered'),
      ];

      for (final compatible in <bool>[false, true]) {
        for (final (writerMode, readerMode) in combos) {
          final writer = _buildMediaFory(
            compatible: compatible,
            mode: writerMode,
          );
          final reader = _buildMediaFory(
            compatible: compatible,
            mode: readerMode,
          );
          final bytes = writer.serialize(sample);
          final decoded = reader.deserialize<F2MediaContent>(bytes);
          _expectMediaContentEquals(decoded, sample);
        }

        // Unregistered wire payload is strictly smaller than BY_NAME payload.
        final unregBytes = _buildMediaFory(
          compatible: compatible,
          mode: 'unregistered',
        ).serialize(sample);
        final byNameBytes = _buildMediaFory(
          compatible: compatible,
          mode: 'by_name',
        ).serialize(sample);
        expect(unregBytes.length, lessThan(byNameBytes.length));
      }
    });

    test(
      'Point2D/Vector2D identical layout collision, evolution, and Any rejection',
      () {
        final fory = Fory(compatible: true);
        Fory20TestForyModule.register(fory, F2Point2D);
        Fory20TestForyModule.register(fory, F2Vector2D);
        Fory20TestForyModule.register(fory, F2Point2DWithZ);
        Fory20TestForyModule.register(fory, F2GeometryPair);

        final pointBytes = fory.serialize(F2Point2D(3.5, -2.25));
        final vectorBytes = fory.serialize(F2Vector2D(7.0, 8.0));

        // Same L1 wire TypeDef hash must adapt independently to each target.
        expect(fory.deserialize<F2Point2D>(pointBytes), F2Point2D(3.5, -2.25));
        expect(fory.deserialize<F2Vector2D>(vectorBytes), F2Vector2D(7.0, 8.0));
        expect(
          fory.deserialize<F2Vector2D>(pointBytes),
          F2Vector2D(3.5, -2.25),
        );

        // Evolution between unregistered structs.
        final evolved = fory.deserialize<F2Point2DWithZ>(pointBytes);
        expect(evolved.x, 3.5);
        expect(evolved.y, -2.25);
        expect(evolved.z, 0.0);

        final shrunk = fory.deserialize<F2Point2D>(
          fory.serialize(
            F2Point2DWithZ()
              ..x = 1.0
              ..y = 2.0
              ..z = 9.0,
          ),
        );
        expect(shrunk, F2Point2D(1.0, 2.0));

        // Nested pair with both Point2D and Vector2D sharing wire TypeDef ref.
        final pair =
            F2GeometryPair()
              ..point = F2Point2D(1.5, 2.5)
              ..vector = F2Vector2D(3.5, 4.5);
        final decodedPair = fory.deserialize<F2GeometryPair>(
          fory.serialize(pair),
        );
        expect(decodedPair.point, F2Point2D(1.5, 2.5));
        expect(decodedPair.vector, F2Vector2D(3.5, 4.5));

        // Dynamic Object? must reject UNBOUND TypeDef even after it is cached.
        expect(() => fory.deserialize<Object?>(pointBytes), throwsStateError);
      },
    );

    test('unregistered shared references and cyclic graphs', () {
      final fory = Fory(compatible: true);
      Fory20TestForyModule.register(fory, F2SharedPointHolder);
      Fory20TestForyModule.register(fory, F2CyclicNode);

      final shared = F2Point2D(9.0, 10.0);
      final holder =
          F2SharedPointHolder()
            ..first = shared
            ..second = shared;
      final decodedHolder = fory.deserialize<F2SharedPointHolder>(
        fory.serialize(holder),
      );
      expect(decodedHolder.first, shared);
      expect(identical(decodedHolder.first, decodedHolder.second), isTrue);

      final a = F2CyclicNode()..label = 'a';
      final b = F2CyclicNode()..label = 'b';
      a.next = b;
      b.next = a;
      final decodedA = fory.deserialize<F2CyclicNode>(fory.serialize(a));
      expect(decodedA.label, 'a');
      expect(decodedA.next?.label, 'b');
      expect(identical(decodedA.next?.next, decodedA), isTrue);
    });

    test('unregistered root containers List, List?, Set, Map', () {
      for (final compatible in <bool>[false, true]) {
        final fory = Fory(compatible: compatible);
        Fory20TestForyModule.register(fory, F2Point2D);

        final points = <F2Point2D>[F2Point2D(1, 2), F2Point2D(3, 4)];
        final decodedList = fory.deserialize<List<F2Point2D>>(
          fory.serialize(points),
        );
        expect(decodedList, points);

        final nullablePoints = <F2Point2D?>[
          F2Point2D(1, 2),
          null,
          F2Point2D(5, 6),
        ];
        final decodedNullable = fory.deserialize<List<F2Point2D?>>(
          fory.serialize(nullablePoints),
        );
        expect(decodedNullable, nullablePoints);

        final pointSet = <F2Point2D>{F2Point2D(1, 2), F2Point2D(3, 4)};
        final decodedSet = fory.deserialize<Set<F2Point2D>>(
          fory.serialize(pointSet),
        );
        expect(decodedSet, pointSet);

        final stringMap = <String, F2Point2D>{
          'origin': F2Point2D(0, 0),
          'unit': F2Point2D(1, 1),
        };
        final decodedStringMap = fory.deserialize<Map<String, F2Point2D>>(
          fory.serialize(stringMap),
        );
        expect(decodedStringMap, stringMap);

        final intMap = <int, F2Point2D>{1: F2Point2D(1, 2), 2: F2Point2D(3, 4)};
        final decodedIntMap = fory.deserialize<Map<int, F2Point2D>>(
          fory.serialize(intMap),
        );
        expect(decodedIntMap, intMap);
      }
    });

    test(
      'unregistered enum, non-evolving struct, and custom ext serializer',
      () {
        for (final compatible in <bool>[false, true]) {
          final fory = Fory(compatible: compatible);
          Fory20TestForyModule.register(fory, F2Player);
          Fory20TestForyModule.register(fory, F2FixedRecord);
          fory.registerSerializer(_F2CustomExt, const _F2CustomExtSerializer());

          final enumBytes = fory.serialize(F2Player.flash);
          expect(fory.deserialize<F2Player>(enumBytes), F2Player.flash);
          expect(() => fory.deserialize<Object?>(enumBytes), throwsStateError);

          final fixedBytes = fory.serialize(F2FixedRecord(42, 'fixed'));
          final fixedDecoded = fory.deserialize<F2FixedRecord>(fixedBytes);
          expect(fixedDecoded.a, 42);
          expect(fixedDecoded.b, 'fixed');
          expect(() => fory.deserialize<Object?>(fixedBytes), throwsStateError);

          final extBytes = fory.serialize(const _F2CustomExt(99));
          expect(
            fory.deserialize<_F2CustomExt>(extBytes),
            const _F2CustomExt(99),
          );
          expect(() => fory.deserialize<Object?>(extBytes), throwsStateError);
        }
      },
    );

    test(
      'compatible skip of removed unregistered struct and ref-mismatch check',
      () {
        final writer = Fory(compatible: true);
        Fory20TestForyModule.register(writer, F2EnvelopeV1);
        final reader = Fory(compatible: true);
        Fory20TestForyModule.register(reader, F2EnvelopeV2);

        final v1 =
            F2EnvelopeV1()
              ..id = 77
              ..removedPayload = F2SkipPayload('secret', 999)
              ..label = 'survived';
        final decoded = reader.deserialize<F2EnvelopeV2>(writer.serialize(v1));
        expect(decoded.id, 77);
        expect(decoded.label, 'survived');

        // When a skipped unregistered struct is later backreferenced by a typed
        // field, the reader must fail cleanly rather than corrupting types.
        final refWriter = Fory(compatible: true);
        Fory20TestForyModule.register(refWriter, F2RefEnvelopeV1);
        final refReader = Fory(compatible: true);
        Fory20TestForyModule.register(refReader, F2RefEnvelopeV2);
        final sharedPayload = F2SkipPayload('shared', 123);
        final refV1 =
            F2RefEnvelopeV1()
              ..first = sharedPayload
              ..second = sharedPayload;
        expect(
          () => refReader.deserialize<F2RefEnvelopeV2>(
            refWriter.serialize(refV1),
          ),
          throwsA(anything),
        );
      },
    );

    test(
      'registerAll binds library types as UNBOUND and freezes after use',
      () {
        final fory = Fory(compatible: true);
        Fory20TestForyModule.registerAll(fory);

        final point = fory.deserialize<F2Point2D>(
          fory.serialize(F2Point2D(2, 3)),
        );
        expect(point, F2Point2D(2, 3));

        // Post-use registration must throw after success.
        expect(
          () => Fory20TestForyModule.register(fory, F2Vector2D, id: 500),
          throwsStateError,
        );

        // Post-use registration must throw even after a failed root op.
        final failedFory = Fory();
        expect(
          () => failedFory.deserialize<Object?>(Uint8List(0)),
          throwsA(anything),
        );
        expect(
          () => Fory20TestForyModule.register(failedFory, F2Point2D),
          throwsStateError,
        );
      },
    );
  });
}
