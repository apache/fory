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

import { MetaStringReader, MetaStringWriter } from "../packages/core/lib/context";
import {
  Encoding,
  MetaStringDecoder,
  MetaStringEncoder,
} from "../packages/core/lib/meta/MetaString";
import { BinaryReader } from "../packages/core/lib/reader";
import { BinaryWriter } from "../packages/core/lib/writer";
import { describe, expect, test } from "@jest/globals";

function readerFor(bytes: Uint8Array): BinaryReader {
  const reader = new BinaryReader({});
  reader.reset(bytes);
  return reader;
}

describe("meta string", () => {
  test("rejects a trailing uppercase marker", () => {
    const encoded = new MetaStringEncoder("$", "_").encodeByEncoding(
      "|",
      Encoding.ALL_TO_LOWER_SPECIAL,
    );
    const reader = readerFor(encoded.getBytes());
    const decoder = new MetaStringDecoder("$", "_");

    expect(() =>
      decoder.decode(reader, encoded.getBytes().length, Encoding.ALL_TO_LOWER_SPECIAL),
    ).toThrow("Malformed ALL_TO_LOWER_SPECIAL encoding: trailing uppercase marker");
  });

  test("round trips dynamic references", () => {
    const metaStringWriter = new MetaStringWriter();
    const first = metaStringWriter.encodeTypeName("first");
    const second = metaStringWriter.encodeTypeName("second");
    const writer = new BinaryWriter({});
    metaStringWriter.writeBytes(writer, first);
    metaStringWriter.writeBytes(writer, second);
    metaStringWriter.writeBytes(writer, first);

    const reader = readerFor(writer.dump());
    const metaStringReader = new MetaStringReader();
    expect(metaStringReader.readTypeName(reader)).toBe("first");
    expect(metaStringReader.readTypeName(reader)).toBe("second");
    expect(metaStringReader.readTypeName(reader)).toBe("first");
  });

  test("writes a hash for strings over 16 bytes", () => {
    const metaStringWriter = new MetaStringWriter();
    const namespace = metaStringWriter.encodeNamespace("com.example.someverylongpackagename");
    const encodedBytes = namespace.bytes.getBytes();
    expect(encodedBytes.length).toBe(22);
    const writer = new BinaryWriter({});
    metaStringWriter.writeBytes(writer, namespace);
    metaStringWriter.writeBytes(writer, namespace);
    const bytes = writer.dump();

    // Header, little-endian hash, encoded bytes, then a reference to string 0.
    expect(bytes.length).toBe(1 + 8 + 22 + 1);
    expect(bytes[0]).toBe(22 << 1);
    // The hash low byte is the encoding; the other seven bytes equal Java's
    // EncodedMetaString hash for the same encoded bytes.
    expect(bytes[1]).toBe(namespace.bytes.getEncoding());
    expect(Array.from(bytes.subarray(2, 9))).toEqual([0xf3, 0xd9, 0xa8, 0xa8, 0xf3, 0x54, 0x4a]);
    expect(Array.from(bytes.subarray(9, 31))).toEqual(Array.from(encodedBytes));
    expect(bytes[31]).toBe((1 << 1) | 1);

    const reader = readerFor(bytes);
    const metaStringReader = new MetaStringReader();
    expect(metaStringReader.readNamespace(reader)).toBe("com.example.someverylongpackagename");
    expect(metaStringReader.readNamespace(reader)).toBe("com.example.someverylongpackagename");
  });

  test("reads the hash layout written by Java", () => {
    // Java's frame for the same namespace, with encoding ALL_TO_LOWER_SPECIAL (4) in the hash low byte.
    const javaFrame = new Uint8Array([
      0x2c, 0x04, 0xf3, 0xd9, 0xa8, 0xa8, 0xf3, 0x54, 0x4a, 0x09, 0xcc, 0xd1, 0x2e, 0x06, 0x3d,
      0x64, 0xd4, 0x9c, 0xc2, 0x54, 0x91, 0xc2, 0xdc, 0xd3, 0x3c, 0x02, 0x50, 0x0c, 0x46, 0x81,
      0x84,
    ]);
    const reader = readerFor(javaFrame);
    expect(new MetaStringReader().readNamespace(reader)).toBe(
      "com.example.someverylongpackagename",
    );
    expect(reader.readGetCursor()).toBe(javaFrame.length);
  });
});
