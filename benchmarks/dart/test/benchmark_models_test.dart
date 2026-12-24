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

import 'package:protobuf/protobuf.dart' as protobuf;
import 'package:test/test.dart';

import 'package:fory_dart_benchmark/src/models.dart';
import 'package:fory_dart_benchmark/src/protobuf_convert.dart';
import 'package:fory_dart_benchmark/src/workloads.dart';

void main() {
  test('compatible benchmark models round trip through generated serializers',
      () {
    expectRoundTrip<NumericStruct, protobuf.GeneratedMessage>(
      createNumericStruct(),
      toPbStruct,
    );
    expectRoundTrip<Sample, protobuf.GeneratedMessage>(
      createSample(),
      toPbSample,
    );
    expectRoundTrip<MediaContent, protobuf.GeneratedMessage>(
      createMediaContent(),
      toPbMediaContent,
    );
    expectRoundTrip<NumericStructList, protobuf.GeneratedMessage>(
      createNumericStructList(),
      toPbNumericStructList,
    );
    expectRoundTrip<SampleList, protobuf.GeneratedMessage>(
      createSampleList(),
      toPbSampleList,
    );
    expectRoundTrip<MediaContentList, protobuf.GeneratedMessage>(
      createMediaContentList(),
      toPbMediaContentList,
    );
  });

  test('benchmark fory sizes stay aligned with the C++ reference payloads', () {
    final fory = newBenchmarkFory();
    final unregisteredFory = newBenchmarkUnregisteredWriterFory();
    final definitions = buildBenchmarkDefinitions();
    final expectedSizes = <String, int>{
      'struct': 78,
      'sample': 445,
      'mediacontent': 362,
      'structlist': 255,
      'samplelist': 1978,
      'mediacontentlist': 1531,
      'mediacontent_unregistered': 359,
      'mediacontentlist_unregistered': 1527,
    };

    for (final definition in definitions) {
      final activeFory = definition.unregistered ? unregisteredFory : fory;
      final benchmark = definition.instantiate(
        writerFory: activeFory,
        readerFory: activeFory,
        schemaMismatch: false,
      );
      expect(
        benchmark.forySize,
        expectedSizes[benchmark.dataType],
        reason: 'Unexpected Fory size for ${benchmark.dataType}.',
      );
    }
  });
}

void expectRoundTrip<T, P extends protobuf.GeneratedMessage>(
  T value,
  P Function(T value) toProto,
) {
  final fory = newBenchmarkFory();
  final bytes = fory.serialize(value);
  final decoded = fory.deserialize<T>(bytes);
  expect(
    toProto(decoded).writeToBuffer(),
    orderedEquals(toProto(value).writeToBuffer()),
  );
}
