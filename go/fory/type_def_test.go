// Licensed to the Apache Software Foundation (ASF) under one
// or more contributor license agreements.  See the NOTICE file
// distributed with this work for additional information
// regarding copyright ownership.  The ASF licenses this file
// to you under the Apache License, Version 2.0 (the
// "License"); you may not use this file except in compliance
// with the License.  You may obtain a copy of the License at
//
//   http://www.apache.org/licenses/LICENSE-2.0
//
// Unless required by applicable law or agreed to in writing,
// software distributed under the License is distributed on an
// "AS IS" BASIS, WITHOUT WARRANTIES OR CONDITIONS OF ANY
// KIND, either express or implied.  See the License for the
// specific language governing permissions and limitations
// under the License.

package fory

import (
	"bytes"
	"compress/zlib"
	"reflect"
	"testing"

	"github.com/apache/fory/go/fory/v2/meta"
	"github.com/apache/fory/go/fory/v2/optional"
	"github.com/stretchr/testify/assert"
	"github.com/stretchr/testify/require"
)

// Test structs for encoding/decoding
type SimpleStruct struct {
	ID   int32
	Name string
}

type SliceStruct struct {
	ID    int32
	Items []string
}

type typeDefOwnerEnumA int32

type typeDefOwnerEnumB int32

type SchemaLimitBad struct {
	Value string
}

type SchemaLimitExtra struct {
	Extra int32
}

type lateTypeDefExt struct {
	Value int32
}

type lateTypeDefHolder struct {
	Value lateTypeDefExt
}

type lateTypeDefExtSerializer struct{}

func (lateTypeDefExtSerializer) WriteData(ctx *WriteContext, value reflect.Value) {
	ctx.Buffer().WriteInt32(int32(value.FieldByName("Value").Int()))
}

func (lateTypeDefExtSerializer) ReadData(ctx *ReadContext, value reflect.Value) {
	value.FieldByName("Value").SetInt(int64(ctx.Buffer().ReadInt32(ctx.Err())))
}

type NestedSliceStruct struct {
	ID      int32
	Matrix  [][]int
	Records [][]string
}

type MapStruct struct {
	ID   int32
	Data map[string]int
}

type ComplexStruct struct {
	ID       int32
	SliceMap map[string][]int
	MapSlice []map[string]int
}

// TestTypeDefEncodingDecodingTableDriven tests encoding and decoding of TypeDef
// This ensure the peer can successfully encode and decode the same TypeDef, and obtain appropriate serializer to read or skip data
func TestTypeDefEncodingDecoding(t *testing.T) {
	tests := []struct {
		name       string
		tagName    string
		testStruct any
	}{
		{
			name:    "SimpleStruct with basic fields",
			tagName: "example.SimpleStruct",
			testStruct: SimpleStruct{
				ID:   42,
				Name: "test",
			},
		},
		{
			name:    "SliceStruct with basic items",
			tagName: "example.SliceStruct",
			testStruct: SliceStruct{
				ID:    100,
				Items: []string{"item1", "item2", "item3"},
			},
		},
		{
			name:    "NestedSliceStruct with nested collections",
			tagName: "example.NestedSliceStruct",
			testStruct: NestedSliceStruct{
				ID:      200,
				Matrix:  [][]int{{1, 2}, {3, 4}},
				Records: [][]string{{"a", "b"}, {"c", "d"}},
			},
		},
		{
			name:    "MapStruct with map fields",
			tagName: "example.MapStruct",
			testStruct: MapStruct{
				ID:   300,
				Data: map[string]int{"key1": 1, "key2": 2},
			},
		},
		{
			name:    "ComplexStruct with complex nested types",
			tagName: "example.ComplexStruct",
			testStruct: ComplexStruct{
				ID:       400,
				SliceMap: map[string][]int{"list1": {1, 2, 3}, "list2": {4, 5, 6}},
				MapSlice: []map[string]int{{"a": 1}, {"b": 2}},
			},
		},
	}

	for _, tt := range tests {
		t.Run(tt.name, func(t *testing.T) {
			fory := NewFory(WithXlang(false), WithRefTracking(false), WithCompatible(false))

			if err := fory.RegisterStructByName(tt.testStruct, tt.tagName); err != nil {
				t.Fatalf("Failed to register tag type: %v", err)
			}

			structValue := reflect.ValueOf(tt.testStruct)
			originalTypeDef, err := buildTypeDef(fory, structValue)
			if err != nil {
				t.Fatalf("Failed to build TypeDef: %v", err)
			}

			buffer := NewByteBuffer(make([]byte, 0, 256))
			readErr := &Error{}
			originalTypeDef.writeTypeDef(buffer, readErr)

			decodedTypeDef := readTypeDef(fory, buffer, int64(buffer.ReadInt64(readErr)), readErr)
			if readErr.HasError() {
				t.Fatalf("Failed to decode TypeDef: %v", readErr.Error())
			}

			// basic checks
			assert.True(t, decodedTypeDef.typeId == originalTypeDef.typeId || decodedTypeDef.typeId == -originalTypeDef.typeId, "TypeId mismatch")
			assert.Equal(t, originalTypeDef.registerByName(), decodedTypeDef.registerByName(), "RegisterStructByName mismatch")
			assert.Equal(t, originalTypeDef.identityKind, decodedTypeDef.identityKind, "IdentityKind mismatch")
			assert.Equal(t, originalTypeDef.compressed, decodedTypeDef.compressed, "Compressed flag mismatch")
			assert.Equal(t, len(originalTypeDef.fieldDefs), len(decodedTypeDef.fieldDefs), "Field count mismatch")

			for i, originalField := range originalTypeDef.fieldDefs {
				checkFieldDef(t, originalField, decodedTypeDef.fieldDefs[i])
			}
		})
	}
}

func TestTypeDefUsesLateRegisteredFieldType(t *testing.T) {
	fory := NewFory(WithXlang(false), WithCompatible(true))
	require.NoError(t, fory.RegisterStructByName(lateTypeDefHolder{}, "example.LateTypeDefHolder"))
	require.NoError(t, fory.RegisterExtensionByName(lateTypeDefExt{}, "example.LateTypeDefExt", lateTypeDefExtSerializer{}))

	typeDef, err := fory.typeResolver.getTypeDef(reflect.TypeOf(lateTypeDefHolder{}), true)
	require.NoError(t, err)
	require.Len(t, typeDef.fieldDefs, 1)
	require.Equal(t, TypeId(EXT), typeDef.fieldDefs[0].typeSpec.TypeId())
}

func checkFieldDef(t *testing.T, original, decoded FieldDef) {
	assert.Equal(t, original.name, decoded.name, "Field name mismatch")
	assert.Equal(t, original.nameEncoding, decoded.nameEncoding, "Field name encoding mismatch")
	assert.Equal(t, original.nullable, decoded.nullable, "Field nullable mismatch")
	assert.Equal(t, original.trackRef, decoded.trackRef, "Field trackRef mismatch")
	checkTypeSpecRecursively(t, original.typeSpec, decoded.typeSpec, original.name, false)
}

func checkTypeSpecRecursively(t *testing.T, original, decoded *TypeSpec, path string, compareRootFlags bool) {
	assert.NotNil(t, original, "original type spec must not be nil at path %s", path)
	assert.NotNil(t, decoded, "decoded type spec must not be nil at path %s", path)
	if original == nil || decoded == nil {
		return
	}
	assert.Equal(t, original.TypeId(), decoded.TypeId(), "TypeSpec TypeId mismatch at path: %s", path)
	if compareRootFlags {
		assert.Equal(t, original.Nullable, decoded.Nullable, "TypeSpec Nullable mismatch at path: %s", path)
		assert.Equal(t, original.TrackRef, decoded.TrackRef, "TypeSpec TrackRef mismatch at path: %s", path)
	}
	switch original.TypeId() {
	case LIST, SET:
		checkTypeSpecRecursivelyOrNil(t, original.Element, decoded.Element, path+"[]", true)
	case MAP:
		checkTypeSpecRecursivelyOrNil(t, original.Key, decoded.Key, path+"[key]", true)
		checkTypeSpecRecursivelyOrNil(t, original.Value, decoded.Value, path+"[value]", true)
	}
}

func checkTypeSpecRecursivelyOrNil(t *testing.T, original, decoded *TypeSpec, path string, compareRootFlags bool) {
	if original == nil || decoded == nil {
		assert.Equal(t, original == nil, decoded == nil, "TypeSpec nil mismatch at path: %s", path)
		return
	}
	checkTypeSpecRecursively(t, original, decoded, path, compareRootFlags)
}

func typeDefTestBodyWithoutFields() []byte {
	buffer := NewByteBuffer(nil)
	buffer.WriteByte(TypeDefFieldBearingFlag | byte(IdentityByID<<TypeDefIdentityKindShift))
	buffer.WriteVarUint32(0)
	return buffer.Bytes()
}

func typeDefTestFrame(t *testing.T, body []byte, compressed bool) (*ByteBuffer, int64) {
	t.Helper()
	bodyBuffer := NewByteBuffer(nil)
	bodyBuffer.WriteBinary(body)
	frame, err := prependGlobalHeader(bodyBuffer, compressed)
	require.NoError(t, err)
	readErr := &Error{}
	header := frame.ReadInt64(readErr)
	require.NoError(t, readErr.CheckError())
	return frame, header
}

func sharedTypeDefFrame(header int64, body []byte) *ByteBuffer {
	buffer := NewByteBuffer(nil)
	buffer.WriteVarUint32(0)
	buffer.WriteInt64(header)
	buffer.WriteBinary(body)
	return NewByteBuffer(buffer.Bytes())
}

func alternateNamedTypeDef(
	t *testing.T, fory *Fory, type_ reflect.Type, namespace, typeName string,
) *TypeDef {
	t.Helper()
	localTd, err := fory.typeResolver.getTypeDef(type_, true)
	require.NoError(t, err)
	nsData := []byte(namespace)
	nameData := []byte(typeName)
	nsBytes := NewMetaStringBytes(nsData, ComputeMetaStringHash(nsData, meta.UTF_8))
	nameBytes := NewMetaStringBytes(nameData, ComputeMetaStringHash(nameData, meta.UTF_8))
	remoteTd := NewTypeDef(
		localTd.typeId,
		localTd.identityKind,
		localTd.userTypeId,
		nsBytes,
		nameBytes,
		localTd.compressed,
		localTd.fieldDefs,
	)
	remoteTd.encoded, err = encodingTypeDef(fory.typeResolver, remoteTd)
	require.NoError(t, err)
	localIdentity, ok := encodedTypeDefIdentity(localTd.encoded)
	require.True(t, ok)
	remoteIdentity, ok := encodedTypeDefIdentity(remoteTd.encoded)
	require.True(t, ok)
	require.NotEqual(t, localIdentity, remoteIdentity)
	return remoteTd
}

func deflateTypeDefTestBody(t *testing.T, body []byte) []byte {
	t.Helper()
	var compressed bytes.Buffer
	writer := zlib.NewWriter(&compressed)
	_, err := writer.Write(body)
	require.NoError(t, err)
	require.NoError(t, writer.Close())
	return compressed.Bytes()
}

// Item1 struct with mixed nullable (pointer) and non-nullable (primitive) fields
type Item1 struct {
	F1 int32
	F2 int32
	F3 *int32
	F4 *int32
	F5 int32  // Non-nullable: null → 0 per test expectation
	F6 *int32 // Nullable: null stays nil
}

// TestTypeDefNullableFields verifies that pointer fields are correctly encoded as nullable
// and primitive fields are encoded as non-nullable in TypeDef
func TestTypeDefNullableFields(t *testing.T) {
	fory := NewFory(WithXlang(false), WithRefTracking(false), WithCompatible(true))

	// Register the type
	if err := fory.RegisterStructByName(Item1{}, "test.Item1"); err != nil {
		t.Fatalf("Failed to register type: %v", err)
	}

	// Create test instance with some pointer fields set, some nil
	v3, v4, v6 := int32(30), int32(40), int32(60)
	testItem := Item1{
		F1: 10,
		F2: 20,
		F3: &v3,
		F4: &v4,
		F5: 50,
		F6: &v6,
	}

	// Build TypeDef
	structValue := reflect.ValueOf(testItem)
	typeDef, err := buildTypeDef(fory, structValue)
	if err != nil {
		t.Fatalf("Failed to build TypeDef: %v", err)
	}

	// Expected nullable status for each field:
	// F1, F2, F5 = int32 = non-nullable
	// F3, F4, F6 = *int32 = nullable
	expectedNullable := map[string]bool{
		"f1": false, // int32
		"f2": false, // int32
		"f3": true,  // *int32
		"f4": true,  // *int32
		"f5": false, // int32
		"f6": true,  // *int32
	}

	// Verify original TypeDef has correct nullable flags
	t.Run("Original TypeDef nullable flags", func(t *testing.T) {
		for _, fieldDef := range typeDef.fieldDefs {
			expected, ok := expectedNullable[fieldDef.name]
			if !ok {
				t.Errorf("Unexpected field name: %s", fieldDef.name)
				continue
			}
			assert.Equal(t, expected, fieldDef.nullable,
				"Field %s nullable mismatch: expected %v, got %v",
				fieldDef.name, expected, fieldDef.nullable)
		}
	})

	// Encode and decode TypeDef, then verify nullable flags are preserved
	t.Run("Encoded/Decoded TypeDef nullable flags", func(t *testing.T) {
		buffer := NewByteBuffer(make([]byte, 0, 256))
		readErr := &Error{}
		typeDef.writeTypeDef(buffer, readErr)

		decodedTypeDef := readTypeDef(fory, buffer, int64(buffer.ReadInt64(readErr)), readErr)
		if readErr.HasError() {
			t.Fatalf("Failed to decode TypeDef: %v", readErr.Error())
		}

		// Verify decoded TypeDef has correct nullable flags
		for _, fieldDef := range decodedTypeDef.fieldDefs {
			expected, ok := expectedNullable[fieldDef.name]
			if !ok {
				t.Errorf("Unexpected field name in decoded TypeDef: %s", fieldDef.name)
				continue
			}
			assert.Equal(t, expected, fieldDef.nullable,
				"Decoded field %s nullable mismatch: expected %v, got %v",
				fieldDef.name, expected, fieldDef.nullable)
		}
	})

	// Test with nil pointer fields
	t.Run("TypeDef with nil pointer fields", func(t *testing.T) {
		testItemWithNils := Item1{
			F1: 10,
			F2: 20,
			F3: nil, // nil pointer
			F4: &v4,
			F5: 50,
			F6: nil, // nil pointer
		}

		structValue := reflect.ValueOf(testItemWithNils)
		typeDefWithNils, err := buildTypeDef(fory, structValue)
		if err != nil {
			t.Fatalf("Failed to build TypeDef with nils: %v", err)
		}

		// Nullable flags should be the same regardless of actual values
		for _, fieldDef := range typeDefWithNils.fieldDefs {
			expected, ok := expectedNullable[fieldDef.name]
			if !ok {
				t.Errorf("Unexpected field name: %s", fieldDef.name)
				continue
			}
			assert.Equal(t, expected, fieldDef.nullable,
				"Field %s nullable mismatch (with nils): expected %v, got %v",
				fieldDef.name, expected, fieldDef.nullable)
		}
	})
}

// TestTypeDefFieldCountOOMPanic verifies that decodeTypeDef rejects a crafted payload
// whose fieldCount (2 billion) far exceeds the hard cap and available buffer bytes,
// returning an error instead of performing the unbounded make([]FieldDef, fieldCount)
// allocation that would OOM-crash the process.
func TestTypeDefFieldCountOOMPanic(t *testing.T) {
	fory := NewFory(WithXlang(false), WithCompatible(false))

	buffer := NewByteBuffer(make([]byte, 0, 8))
	buffer.WriteByte(TypeDefFieldBearingFlag | byte(IdentityByID<<TypeDefIdentityKindShift) | SmallNumFieldsThreshold)
	buffer.WriteVarUint32(2000000000)
	buffer.SetReaderIndex(0)

	_, err := decodeTypeDef(fory, buffer, int64(buffer.WriterIndex()))
	if err == nil {
		t.Fatal("expected error for oversized fieldCount, got nil")
	}
}

func TestTypeDefRejectsMaxTypeFields(t *testing.T) {
	writer := NewFory(WithXlang(false), WithCompatible(true))
	require.NoError(t, writer.RegisterStructByName(SimpleStruct{}, "example.SimpleStruct"))
	typeDef, err := buildTypeDef(writer, reflect.ValueOf(SimpleStruct{}))
	require.NoError(t, err)
	buffer := NewByteBuffer(typeDef.encoded)
	readErr := &Error{}
	header := buffer.ReadInt64(readErr)
	require.NoError(t, readErr.CheckError())

	reader := NewFory(WithXlang(false), WithCompatible(true), WithMaxTypeFields(1))
	_, err = decodeTypeDef(reader, buffer, header)
	require.Error(t, err)
	require.Contains(t, err.Error(), "MaxTypeFields")
}

func TestTypeDefRejectsMaxTypeMetaBytes(t *testing.T) {
	writer := NewFory(WithXlang(false), WithCompatible(true))
	require.NoError(t, writer.RegisterStructByName(SimpleStruct{}, "example.SimpleStruct"))
	typeDef, err := buildTypeDef(writer, reflect.ValueOf(SimpleStruct{}))
	require.NoError(t, err)
	buffer := NewByteBuffer(typeDef.encoded)
	readErr := &Error{}
	header := buffer.ReadInt64(readErr)
	require.NoError(t, readErr.CheckError())

	reader := NewFory(WithXlang(false), WithCompatible(true), WithMaxTypeMetaBytes(1))
	_, err = decodeTypeDef(reader, buffer, header)
	require.Error(t, err)
	require.Contains(t, err.Error(), "MaxTypeMetaBytes")
}

func TestTypeDefRejectsReservedGlobalHeaderBits(t *testing.T) {
	fory := NewFory(WithXlang(false), WithCompatible(false))
	buffer := NewByteBuffer(nil)
	buffer.WriteByte(TypeDefFieldBearingFlag | byte(IdentityByID<<TypeDefIdentityKindShift))
	buffer.WriteVarUint32(0)
	buffer.SetReaderIndex(0)

	_, err := decodeTypeDef(fory, buffer, int64(RESERVED_META_BITS|uint64(buffer.WriterIndex())))
	if err == nil {
		t.Fatal("expected error for reserved TypeDef global header bits")
	}
}

func TestTypeDefRejectsReservedNonStructKindBits(t *testing.T) {
	fory := NewFory(WithXlang(false), WithCompatible(false))
	body := []byte{0b0001_0000}
	frame, header := typeDefTestFrame(t, body, false)

	_, err := decodeTypeDef(fory, frame, header)
	if err == nil {
		t.Fatal("expected error for reserved non-struct TypeDef kind bits")
	}
}

func TestTypeDefRejectsTrailingMetadataBytes(t *testing.T) {
	fory := NewFory(WithXlang(false), WithCompatible(false))
	meta := NewByteBuffer(nil)
	meta.WriteByte(TypeDefFieldBearingFlag | byte(IdentityByID<<TypeDefIdentityKindShift))
	meta.WriteVarUint32(0)
	meta.WriteByte(0xff)

	buffer := NewByteBuffer(nil)
	_, writeErr := buffer.Write(meta.Bytes())
	if writeErr != nil {
		t.Fatalf("failed to write type def metadata: %v", writeErr)
	}
	buffer.SetReaderIndex(0)

	_, err := decodeTypeDef(fory, buffer, int64(len(meta.Bytes())))
	if err == nil {
		t.Fatal("expected error for trailing TypeDef metadata bytes")
	}
}

func TestTypeDefExtendedFieldCountHeaderDoesNotSetRegisterByName(t *testing.T) {
	fields := make([]FieldDef, 32)
	for i := range fields {
		fields[i] = FieldDef{
			typeSpec: NewSimpleTypeSpec(INT32),
			tagID:    int32(i + 1),
		}
	}
	typeDef := NewTypeDef(uint32(COMPATIBLE_STRUCT), IdentityByID, 700, nil, nil, false, fields)
	buffer := NewByteBuffer(nil)

	require.NoError(t, writeMetaHeader(buffer, typeDef))
	header := buffer.Bytes()[0]
	require.Equal(t, byte(TypeDefFieldBearingFlag|byte(IdentityByID<<TypeDefIdentityKindShift)|SmallNumFieldsThreshold), header)
	require.Equal(t, IdentityByID, IdentityKind((header&TypeDefIdentityKindMask)>>TypeDefIdentityKindShift))
}

func TestTypeDefFieldTagDomain(t *testing.T) {
	field := FieldDef{typeSpec: NewSimpleTypeSpec(INT32), tagID: maxTypeDefTagID}
	buffer := NewByteBuffer(nil)
	require.NoError(t, writeFieldDef(nil, buffer, field))
	buffer.SetReaderIndex(0)
	decoded, err := readFieldDef(nil, buffer)
	require.NoError(t, err)
	require.Equal(t, maxTypeDefTagID, decoded.tagID)

	field.tagID = TagIDUseFieldName - 1
	require.Error(t, writeFieldDef(nil, NewByteBuffer(nil), field))
	field.tagID = maxTypeDefTagID + 1
	require.Error(t, writeFieldDef(nil, NewByteBuffer(nil), field))

	buffer = NewByteBuffer(nil)
	require.NoError(t, buffer.WriteByte(byte(FieldNameEncodingTagID<<6|0x0F<<2)))
	buffer.WriteVarUint32(uint32(maxTypeDefTagID+1) - FieldNameSizeThreshold)
	NewSimpleTypeSpec(INT32).write(buffer)
	buffer.SetReaderIndex(0)
	_, err = readFieldDef(nil, buffer)
	require.Error(t, err)
}

func TestTypeDefRejectsMetadataHashMismatch(t *testing.T) {
	fory := NewFory(WithXlang(false), WithCompatible(false))
	body := typeDefTestBodyWithoutFields()
	buffer := NewByteBuffer(nil)
	buffer.WriteBinary(body)
	buffer.SetReaderIndex(0)

	_, err := decodeTypeDef(fory, buffer, int64(len(body)))
	require.Error(t, err)
	require.Contains(t, err.Error(), "metadata hash")
}

func TestTypeDefHeaderHashIncludesHeaderLowBits(t *testing.T) {
	fory := NewFory(WithXlang(false), WithCompatible(false))
	body := typeDefTestBodyWithoutFields()
	_, header := typeDefTestFrame(t, body, false)

	hashMask := ^uint64(0)
	hashMask <<= uint(64 - NUM_HASH_BITS)
	bodyOnlyHash := bodyOnlyTypeDefHeaderHash(body)
	require.NotEqual(t, uint64(header)&hashMask, bodyOnlyHash)
	rewrittenHeader := int64(bodyOnlyHash | (uint64(header) &^ hashMask))
	buffer := NewByteBuffer(nil)
	buffer.WriteBinary(body)
	buffer.SetReaderIndex(0)

	_, err := decodeTypeDef(fory, buffer, rewrittenHeader)
	require.Error(t, err)
	require.Contains(t, err.Error(), "metadata hash")
}

func TestTypeDefRejectsCompressedMetadata(t *testing.T) {
	decoded := typeDefTestBodyWithoutFields()
	compressed := deflateTypeDefTestBody(t, decoded)
	fory := NewFory(WithXlang(false), WithCompatible(false))
	frame, header := typeDefTestFrame(t, compressed, true)

	_, err := decodeTypeDef(fory, frame, header)
	require.Error(t, err)
	require.Contains(t, err.Error(), "compressed xlang TypeDef")
}

func TestRemoteTypeDefCacheHit(t *testing.T) {
	fory := NewFory(WithXlang(false), WithCompatible(true))
	remoteTd := remoteSchemaLimitTypeDef(t, SimpleStruct{}, "remote.Cache")

	headerErr := &Error{}
	header := NewByteBuffer(remoteTd.encoded).ReadInt64(headerErr)
	require.NoError(t, headerErr.CheckError())
	identity := typeDefIdentity(header)
	require.NotContains(t, fory.typeResolver.defIdToTypeDef, identity)

	require.NoError(t, readRemoteTypeDef(t, fory, remoteTd))
	cachedTd := fory.typeResolver.defIdToTypeDef[identity]
	require.NotNil(t, cachedTd)
	cachedTypeInfo, err := cachedTd.getOrBuildTypeInfo(fory.typeResolver)
	require.NoError(t, err)
	require.Equal(t, int64(1), fory.typeResolver.totalAcceptedSchemaVersions)
	fory.MetaContext().Reset()

	originalSize := int(header & META_SIZE_MASK)
	require.Less(t, originalSize+1, META_SIZE_MASK)
	differentBody := make([]byte, originalSize+1)
	differentHeader := int64(identity<<12 | uint64(len(differentBody)))
	buffer := sharedTypeDefFrame(differentHeader, differentBody)
	readErr := &Error{}
	typeInfo := fory.typeResolver.readSharedTypeMeta(buffer, COMPATIBLE_STRUCT, nil, false, readErr)
	require.NoError(t, readErr.CheckError())
	require.Same(t, typeInfo, cachedTypeInfo)
	require.Equal(t, len(buffer.GetData()), buffer.ReaderIndex())
	require.Same(t, cachedTd, fory.typeResolver.defIdToTypeDef[identity])
	require.Equal(t, int64(1), fory.typeResolver.totalAcceptedSchemaVersions)
	require.Len(t, fory.MetaContext().readTypeInfos, 1)
}

func TestExpectedTypeDefHashHit(t *testing.T) {
	fory := NewFory(WithXlang(false), WithCompatible(true))
	require.NoError(t, fory.RegisterStructByName(SimpleStruct{}, "example.SimpleStruct"))
	expectedType := reflect.TypeOf(SimpleStruct{})
	localTd, err := fory.typeResolver.getTypeDef(expectedType, true)
	require.NoError(t, err)

	remoteTd := remoteSchemaLimitTypeDef(t, SliceStruct{}, "remote.Cache")
	headerErr := &Error{}
	header := NewByteBuffer(remoteTd.encoded).ReadInt64(headerErr)
	require.NoError(t, headerErr.CheckError())
	identity := typeDefIdentity(header)
	require.NoError(t, readRemoteTypeDef(t, fory, remoteTd))
	cachedRemote := fory.typeResolver.defIdToTypeDef[identity]
	require.NotNil(t, cachedRemote)
	require.NotSame(t, localTd, cachedRemote)
	require.Equal(t, int64(1), fory.typeResolver.totalAcceptedSchemaVersions)
	fory.MetaContext().Reset()

	localHeaderErr := &Error{}
	localHeader := NewByteBuffer(localTd.encoded).ReadInt64(localHeaderErr)
	require.NoError(t, localHeaderErr.CheckError())
	localLow := uint64(localHeader) & 0xfff
	rewrittenLocal := NewByteBuffer(nil)
	rewrittenLocal.WriteInt64(int64(identity<<12 | localLow))
	rewrittenLocal.WriteBinary(localTd.encoded[8:])
	localTd.encoded = rewrittenLocal.Bytes()
	localTd.headerHash = identity
	fory.typeResolver.typesInfo[expectedType].localHeaderHash = identity

	localSize := int(localHeader & META_SIZE_MASK)
	require.Less(t, localSize+1, META_SIZE_MASK)
	differentBody := make([]byte, localSize+1)
	differentHeader := int64(identity<<12 | uint64(RESERVED_META_BITS) | uint64(len(differentBody)))
	sharedFrame := sharedTypeDefFrame(differentHeader, differentBody)
	wire := NewByteBuffer(nil)
	wire.WriteUint8(uint8(localTd.typeId))
	wire.WriteBinary(sharedFrame.GetData())
	buffer := NewByteBuffer(wire.Bytes())

	readErr := &Error{}
	serializer := fory.typeResolver.readTypeInfoForType(buffer, expectedType, readErr)
	require.NoError(t, readErr.CheckError())
	require.Same(t, fory.typeResolver.typeToSerializers[expectedType], serializer)
	require.Equal(t, len(buffer.GetData()), buffer.ReaderIndex())
	require.Same(t, cachedRemote, fory.typeResolver.defIdToTypeDef[identity])
	require.Equal(t, int64(1), fory.typeResolver.totalAcceptedSchemaVersions)
	require.Len(t, fory.MetaContext().readTypeInfos, 1)
}

func TestGenericTypeDefIdentityLocalHit(t *testing.T) {
	fory := NewFory(WithXlang(false), WithCompatible(true))
	require.NoError(t, fory.RegisterStructByName(SimpleStruct{}, "example.Shared"))
	localInfo := fory.typeResolver.typesInfo[reflect.TypeOf(SimpleStruct{})]
	require.NotNil(t, localInfo)
	localTd, err := fory.typeResolver.localTypeDef(localInfo)
	require.NoError(t, err)
	require.NotNil(t, localTd)

	sender := NewFory(WithXlang(false), WithCompatible(true))
	require.NoError(t, sender.RegisterStructByName(SliceStruct{}, "example.Shared"))
	remoteTd, err := buildTypeDef(sender, reflect.ValueOf(SliceStruct{}))
	require.NoError(t, err)
	remoteHeaderErr := &Error{}
	remoteHeader := NewByteBuffer(remoteTd.encoded).ReadInt64(remoteHeaderErr)
	require.NoError(t, remoteHeaderErr.CheckError())
	identity := typeDefIdentity(remoteHeader)

	localHeaderErr := &Error{}
	localHeader := NewByteBuffer(localTd.encoded).ReadInt64(localHeaderErr)
	require.NoError(t, localHeaderErr.CheckError())
	localLow := uint64(localHeader) & 0xfff
	remoteLow := uint64(remoteHeader) & 0xfff
	if localLow == remoteLow {
		localLow ^= RESERVED_META_BITS
	}
	rewrittenLocal := NewByteBuffer(nil)
	rewrittenLocal.WriteInt64(int64(identity<<12 | localLow))
	rewrittenLocal.WriteBinary(localTd.encoded[8:])
	localTd.encoded = rewrittenLocal.Bytes()
	localTd.headerHash = identity
	localInfo.localHeaderHash = identity
	require.NotEqual(t, remoteLow, localLow)
	require.False(t, bytes.Equal(localTd.encoded, remoteTd.encoded))

	readErr := &Error{}
	typeInfo := fory.typeResolver.readSharedTypeMeta(
		sharedTypeDefFrame(remoteHeader, remoteTd.encoded[8:]), COMPATIBLE_STRUCT, nil, false, readErr)
	require.NoError(t, readErr.CheckError())
	require.Same(t, localInfo, typeInfo)
	require.NotContains(t, fory.typeResolver.defIdToTypeDef, identity)
	require.Zero(t, fory.typeResolver.totalAcceptedSchemaVersions)
	require.Len(t, fory.MetaContext().readTypeInfos, 1)

	fory.MetaContext().Reset()
	readErr = &Error{}
	typeInfo = fory.typeResolver.readSharedTypeMeta(
		sharedTypeDefFrame(remoteHeader, remoteTd.encoded[8:]), COMPATIBLE_STRUCT, nil, false, readErr)
	require.NoError(t, readErr.CheckError())
	require.Same(t, localInfo, typeInfo)
	require.NotContains(t, fory.typeResolver.defIdToTypeDef, identity)
	require.Zero(t, fory.typeResolver.totalAcceptedSchemaVersions)
	require.Len(t, fory.MetaContext().readTypeInfos, 1)
}

func TestTypeDefCacheHitTruncatedBody(t *testing.T) {
	fory := NewFory(WithXlang(false), WithCompatible(true))
	remoteTd := remoteSchemaLimitTypeDef(t, SimpleStruct{}, "remote.Cache")

	headerErr := &Error{}
	header := NewByteBuffer(remoteTd.encoded).ReadInt64(headerErr)
	require.NoError(t, headerErr.CheckError())
	identity := typeDefIdentity(header)

	require.NoError(t, readRemoteTypeDef(t, fory, remoteTd))
	cachedTd := fory.typeResolver.defIdToTypeDef[identity]
	require.NotNil(t, cachedTd)
	require.Equal(t, int64(1), fory.typeResolver.totalAcceptedSchemaVersions)
	fory.MetaContext().Reset()

	originalSize := int(header & META_SIZE_MASK)
	require.Less(t, originalSize+2, META_SIZE_MASK)
	declaredSize := originalSize + 2
	truncatedBody := make([]byte, declaredSize-1)
	truncatedHeader := int64(identity<<12 | uint64(RESERVED_META_BITS) | uint64(declaredSize))
	truncated := sharedTypeDefFrame(truncatedHeader, truncatedBody)
	readErr := &Error{}
	require.Nil(t, fory.typeResolver.readSharedTypeMeta(truncated, COMPATIBLE_STRUCT, nil, false, readErr))
	require.Equal(t, ErrKindBufferOutOfBound, readErr.Kind())
	require.Same(t, cachedTd, fory.typeResolver.defIdToTypeDef[identity])
	require.Equal(t, int64(1), fory.typeResolver.totalAcceptedSchemaVersions)
	require.Empty(t, fory.MetaContext().readTypeInfos)
}

func TestPointerTypeDefOwnerMismatch(t *testing.T) {
	fory := NewFory(WithXlang(false), WithCompatible(true), WithTrackRef(false))
	require.NoError(t, fory.RegisterStructByName(SimpleStruct{}, "test.PointerA"))
	require.NoError(t, fory.RegisterStructByName(SliceStruct{}, "test.PointerB"))
	remoteTd := alternateNamedTypeDef(
		t, fory, reflect.TypeOf(SliceStruct{}), "test", "PointerB")
	identity, ok := encodedTypeDefIdentity(remoteTd.encoded)
	require.True(t, ok)

	ptrType := reflect.TypeOf((*SimpleStruct)(nil))
	serializer, err := fory.typeResolver.getSerializerByType(ptrType, false)
	require.NoError(t, err)
	ptrSerializer, ok := serializer.(*ptrToValueSerializer)
	require.True(t, ok)

	wire := NewByteBuffer(nil)
	wire.WriteUint8(uint8(remoteTd.typeId))
	wire.WriteVarUint32(0)
	writeErr := &Error{}
	remoteTd.writeTypeDef(wire, writeErr)
	require.NoError(t, writeErr.CheckError())
	fory.readCtx.SetData(wire.Bytes())
	var target *SimpleStruct
	ptrSerializer.Read(
		fory.readCtx, RefModeNone, true, false, reflect.ValueOf(&target).Elem())
	readErr := fory.readCtx.CheckError()
	require.Error(t, readErr)
	require.Contains(t, readErr.Error(), "does not match declared type")
	require.Nil(t, target)
	require.Empty(t, fory.MetaContext().readTypeInfos)
	require.NotContains(t, fory.typeResolver.defIdToTypeDef, identity)
	require.Zero(t, fory.typeResolver.totalAcceptedSchemaVersions)
}

func TestEnumTypeDefOwnerMismatch(t *testing.T) {
	fory := NewFory(WithXlang(true), WithCompatible(true), WithTrackRef(false))
	require.NoError(t, fory.RegisterEnumByName(typeDefOwnerEnumA(0), "test.EnumA"))
	require.NoError(t, fory.RegisterEnumByName(typeDefOwnerEnumB(0), "test.EnumB"))
	remoteTd := alternateNamedTypeDef(
		t, fory, reflect.TypeOf(typeDefOwnerEnumB(0)), "test", "EnumB")
	identity, ok := encodedTypeDefIdentity(remoteTd.encoded)
	require.True(t, ok)

	serializer, err := fory.typeResolver.getSerializerByType(
		reflect.TypeOf(typeDefOwnerEnumA(0)), false)
	require.NoError(t, err)
	enumSerializer, ok := serializer.(*enumSerializer)
	require.True(t, ok)

	wire := NewByteBuffer(nil)
	wire.WriteUint8(uint8(remoteTd.typeId))
	wire.WriteVarUint32(0)
	writeErr := &Error{}
	remoteTd.writeTypeDef(wire, writeErr)
	require.NoError(t, writeErr.CheckError())
	fory.readCtx.SetData(wire.Bytes())
	var target typeDefOwnerEnumA
	enumSerializer.Read(
		fory.readCtx, RefModeNone, true, false, reflect.ValueOf(&target).Elem())
	readErr := fory.readCtx.CheckError()
	require.Error(t, readErr)
	require.Contains(t, readErr.Error(), "does not match declared type")
	require.Empty(t, fory.MetaContext().readTypeInfos)
	require.NotContains(t, fory.typeResolver.defIdToTypeDef, identity)
	require.Zero(t, fory.typeResolver.totalAcceptedSchemaVersions)
}

func TestOptionalTypeDefOwnerMismatch(t *testing.T) {
	fory := NewFory(WithXlang(false), WithCompatible(true), WithTrackRef(false))
	require.NoError(t, fory.RegisterStructByName(SimpleStruct{}, "test.OptionalA"))
	require.NoError(t, fory.RegisterStructByName(SliceStruct{}, "test.OptionalB"))
	remoteTd := alternateNamedTypeDef(
		t, fory, reflect.TypeOf(SliceStruct{}), "test", "OptionalB")
	identity, ok := encodedTypeDefIdentity(remoteTd.encoded)
	require.True(t, ok)

	optionalType := reflect.TypeOf(optional.None[*SimpleStruct]())
	serializer, err := fory.typeResolver.getSerializerByType(optionalType, false)
	require.NoError(t, err)
	optionalSerializer, ok := serializer.(*optionalSerializer)
	require.True(t, ok)

	wire := NewByteBuffer(nil)
	wire.WriteUint8(uint8(remoteTd.typeId))
	wire.WriteVarUint32(0)
	writeErr := &Error{}
	remoteTd.writeTypeDef(wire, writeErr)
	require.NoError(t, writeErr.CheckError())
	fory.readCtx.SetData(wire.Bytes())
	target := optional.None[*SimpleStruct]()
	optionalSerializer.Read(
		fory.readCtx, RefModeNone, true, false, reflect.ValueOf(&target).Elem())
	readErr := fory.readCtx.CheckError()
	require.Error(t, readErr)
	require.Contains(t, readErr.Error(), "does not match declared type")
	require.True(t, target.IsNone())
	require.Empty(t, fory.MetaContext().readTypeInfos)
	require.NotContains(t, fory.typeResolver.defIdToTypeDef, identity)
	require.Zero(t, fory.typeResolver.totalAcceptedSchemaVersions)
}

func TestSliceElementTypeDefMismatch(t *testing.T) {
	fory := NewFory(WithXlang(false), WithCompatible(true), WithTrackRef(false))
	require.NoError(t, fory.RegisterStructByName(SimpleStruct{}, "test.SliceA"))
	require.NoError(t, fory.RegisterStructByName(SliceStruct{}, "test.SliceB"))
	remoteTd := remoteSchemaLimitTypeDef(t, SchemaLimitExtra{}, "test.SliceB")
	identity, ok := encodedTypeDefIdentity(remoteTd.encoded)
	require.True(t, ok)

	sliceType := reflect.TypeOf([]SimpleStruct{})
	serializer, err := fory.typeResolver.getSerializerByType(sliceType, false)
	require.NoError(t, err)
	sliceSerializer, ok := serializer.(*sliceSerializer)
	require.True(t, ok)

	wire := NewByteBuffer(nil)
	wire.WriteVarUint32(1)
	wire.WriteInt8(int8(CollectionIsSameType))
	wire.WriteUint8(uint8(remoteTd.typeId))
	wire.WriteVarUint32(0)
	writeErr := &Error{}
	remoteTd.writeTypeDef(wire, writeErr)
	require.NoError(t, writeErr.CheckError())
	fory.readCtx.SetData(wire.Bytes())
	fory.readCtx.remainingGraphMemoryBytes = fory.config.MaxGraphMemoryBytes
	var target []SimpleStruct
	sliceSerializer.ReadData(fory.readCtx, reflect.ValueOf(&target).Elem())
	readErr := fory.readCtx.CheckError()
	require.Error(t, readErr)
	require.Contains(t, readErr.Error(), "does not match declared type")
	require.Nil(t, target)
	require.Empty(t, fory.MetaContext().readTypeInfos)
	require.NotContains(t, fory.typeResolver.defIdToTypeDef, identity)
	require.Zero(t, fory.typeResolver.totalAcceptedSchemaVersions)
}

func TestCheckedTypeDefSize32BitLimit(t *testing.T) {
	const maxInt32 = uint64(1<<31 - 1)
	extraAtLimit := uint32(maxInt32 - META_SIZE_MASK)

	size, ok := checkedTypeDefSize(META_SIZE_MASK, extraAtLimit, maxInt32)
	require.True(t, ok)
	require.Equal(t, int(maxInt32), size)

	_, ok = checkedTypeDefSize(META_SIZE_MASK, extraAtLimit+1, maxInt32)
	require.False(t, ok)
	_, ok = checkedTypeDefSize(META_SIZE_MASK, ^uint32(0), maxInt32)
	require.False(t, ok)
}

func TestSkipTypeDefExtendedSizeIntRange(t *testing.T) {
	buffer := NewByteBuffer(nil)
	buffer.WriteVarUint32(^uint32(0))
	var err Error

	skipTypeDef(buffer, META_SIZE_MASK, &err)
	require.Error(t, err.CheckError())
	if intSize == 32 {
		require.Contains(t, err.Error(), "supported int range")
	} else {
		require.Equal(t, ErrKindBufferOutOfBound, err.Kind())
	}
}

func TestRemoteSchemaOverflowIsUncached(t *testing.T) {
	fory := NewFory(WithXlang(false), WithCompatible(true), WithMaxSchemaVersionsPerType(1))
	first := remoteSchemaLimitTypeDef(t, SimpleStruct{}, "example.Shared")
	second := remoteSchemaLimitTypeDef(t, SliceStruct{}, "example.Shared")

	require.NoError(t, readRemoteTypeDef(t, fory, first))
	require.NoError(t, readRemoteTypeDef(t, fory, second))
	require.NoError(t, readRemoteTypeDef(t, fory, second))
	require.Len(t, fory.typeResolver.defIdToTypeDef, 1)
	require.Equal(t, int64(1), fory.typeResolver.totalAcceptedSchemaVersions)
}

func TestSchemaOverflowRootReuse(t *testing.T) {
	type Local struct{ ID int32 }
	type Pair struct{ First, Second any }
	reader := NewFory(WithCompatible(true), WithMaxSchemaVersionsPerType(1))
	require.NoError(t, reader.RegisterStructByName(Local{}, "test.SchemaValue"))
	require.NoError(t, reader.RegisterStructByName(Pair{}, "test.SchemaPair"))
	encode := func(value, first, second any) []byte {
		writer := NewFory(WithCompatible(true))
		require.NoError(t, writer.RegisterStructByName(value, "test.SchemaValue"))
		require.NoError(t, writer.RegisterStructByName(Pair{}, "test.SchemaPair"))
		data, err := writer.Serialize(&Pair{first, second})
		require.NoError(t, err)
		return data
	}
	first := encode(SimpleStruct{}, &SimpleStruct{ID: 17, Name: "first"}, &SimpleStruct{ID: 19, Name: "second"})
	overflow := encode(SliceStruct{}, &SliceStruct{ID: 29, Items: []string{"a"}}, &SliceStruct{ID: 31, Items: []string{"b"}})
	var result Pair
	require.NoError(t, reader.Deserialize(first, &result))
	for i := 0; i < 2; i++ {
		require.NoError(t, reader.Deserialize(overflow, &result))
		require.Equal(t, &Local{29}, result.First)
		require.Equal(t, &Local{31}, result.Second)
		require.Empty(t, reader.metaContext.readTypeInfos)
		require.Error(t, reader.Deserialize(overflow[:len(overflow)-1], &result))
		require.Empty(t, reader.metaContext.readTypeInfos)
		require.Len(t, reader.typeResolver.defIdToTypeDef, 1)
	}
	require.NoError(t, reader.Deserialize(first, &result))
	require.Equal(t, &Local{17}, result.First)
}

func TestRemoteSchemaLimitKeepsUnknownTypesSeparate(t *testing.T) {
	fory := NewFory(WithXlang(false), WithCompatible(true), WithMaxSchemaVersionsPerType(1))
	first := remoteSchemaLimitTypeDef(t, SimpleStruct{}, "example.UnknownA")
	second := remoteSchemaLimitTypeDef(t, SliceStruct{}, "example.UnknownB")

	require.NoError(t, readRemoteTypeDef(t, fory, first))
	require.NoError(t, readRemoteTypeDef(t, fory, second))
}

func TestRemoteSchemaCheckDoesNotConsumeLimit(t *testing.T) {
	fory := NewFory(WithXlang(false), WithCompatible(true), WithMaxSchemaVersionsPerType(1))
	checked := remoteSchemaLimitTypeDef(t, SchemaLimitBad{}, "example.Accepted")
	valid := remoteSchemaLimitTypeDef(t, SchemaLimitExtra{}, "example.Accepted")

	typeKey, err := fory.typeResolver.remoteTypeDefCacheKey(checked, nil)
	require.NoError(t, err)
	require.NotNil(t, typeKey)
	require.NoError(t, readRemoteTypeDef(t, fory, valid))
}

func TestRemoteNonStructTypeDefUsesLimit(t *testing.T) {
	fory := NewFory(WithXlang(false), WithCompatible(true), WithMaxSchemaVersionsPerType(1))
	first := remoteNamedEnumTypeDef(t, namedAuditEnum(0), "example.RemoteEnum")
	second := NewTypeDef(uint32(NAMED_EXT), IdentityByName, invalidUserTypeID, first.nsName, first.typeName, false, nil)

	typeKey, err := fory.typeResolver.remoteTypeDefCacheKey(first, nil)
	require.NoError(t, err)
	fory.typeResolver.recordRemoteTypeDef(typeKey)

	typeKey, err = fory.typeResolver.remoteTypeDefCacheKey(second, nil)
	require.NoError(t, err)
	require.Nil(t, typeKey)
}

func TestExactLocalNonStructTypeDefBypassesLimit(t *testing.T) {
	fory := NewFory(WithXlang(true), WithCompatible(true), WithMaxSchemaVersionsPerType(1))
	require.NoError(t, fory.RegisterEnumByName(namedAuditEnum(0), "example.RemoteEnum"))
	exact, err := buildTypeDef(fory, reflect.ValueOf(namedAuditEnum(0)))
	require.NoError(t, err)
	require.NoError(t, readRemoteTypeDef(t, fory, exact))

	second := NewTypeDef(uint32(NAMED_EXT), IdentityByName, invalidUserTypeID, exact.nsName, exact.typeName, false, nil)
	_, err = fory.typeResolver.remoteTypeDefCacheKey(second, nil)
	require.NoError(t, err)
}

func remoteSchemaLimitTypeDef(t *testing.T, value any, name string) *TypeDef {
	t.Helper()
	sender := NewFory(WithXlang(false), WithCompatible(true))
	require.NoError(t, sender.RegisterStructByName(value, name))
	typeDef, err := buildTypeDef(sender, reflect.ValueOf(value))
	require.NoError(t, err)
	return typeDef
}

func remoteNamedEnumTypeDef(t *testing.T, value any, name string) *TypeDef {
	t.Helper()
	sender := NewFory(WithXlang(true), WithCompatible(true))
	require.NoError(t, sender.RegisterEnumByName(value, name))
	typeDef, err := buildTypeDef(sender, reflect.ValueOf(value))
	require.NoError(t, err)
	return typeDef
}

func readRemoteTypeDef(t *testing.T, fory *Fory, typeDef *TypeDef) error {
	t.Helper()
	buffer := NewByteBuffer(nil)
	buffer.WriteVarUint32(0)
	writeErr := &Error{}
	typeDef.writeTypeDef(buffer, writeErr)
	require.NoError(t, writeErr.CheckError())

	readErr := &Error{}
	typeInfo := fory.typeResolver.readSharedTypeMeta(buffer, TypeId(typeDef.typeId), nil, false, readErr)
	if err := readErr.CheckError(); err != nil {
		return err
	}
	require.NotNil(t, typeInfo)
	return nil
}

func TestDecodeTypeDefFallbackNamedTypeCachesLookup(t *testing.T) {
	fory := NewFory(WithXlang(false), WithCompatible(true))
	require.NoError(t, fory.RegisterStructByName(SimpleStruct{}, "example.SimpleStruct"))
	typeDef, err := buildTypeDef(fory, reflect.ValueOf(SimpleStruct{}))
	require.NoError(t, err)
	require.NotNil(t, typeDef.nsName)
	require.NotNil(t, typeDef.typeName)

	nameKey := nsTypeKey{typeDef.nsName.Hashcode, typeDef.typeName.Hashcode}
	delete(fory.typeResolver.nsTypeToTypeInfo, nameKey)
	info := fory.typeResolver.namedTypeToTypeInfo[[2]string{"example", "SimpleStruct"}]
	require.NotNil(t, info)
	require.NotContains(t, fory.typeResolver.nsTypeToTypeInfo, nameKey)

	buffer := NewByteBuffer(nil)
	readErr := &Error{}
	typeDef.writeTypeDef(buffer, readErr)
	require.NoError(t, readErr.CheckError())
	header := buffer.ReadInt64(readErr)
	require.NoError(t, readErr.CheckError())
	decoded := readTypeDef(fory, buffer, header, readErr)
	require.NoError(t, readErr.CheckError())
	require.NotNil(t, decoded)
	require.Contains(t, fory.typeResolver.nsTypeToTypeInfo, nameKey)
}

func TestTypeDefRejectsNamespaceLengthBeyondMetadata(t *testing.T) {
	fory := NewFory(WithXlang(false), WithCompatible(false))
	meta := NewByteBuffer(nil)
	meta.WriteByte(TypeDefFieldBearingFlag | byte(IdentityByName<<TypeDefIdentityKindShift))
	meta.WriteByte(byte(BIG_NAME_THRESHOLD << 2))
	meta.WriteVarUint32Small7(100)
	frame, header := typeDefTestFrame(t, meta.Bytes(), false)

	_, err := decodeTypeDef(fory, frame, header)
	require.Error(t, err)
	require.Contains(t, err.Error(), "namespace length")
}

func TestTypeDefRejectsFieldNameLengthBeyondMetadata(t *testing.T) {
	fory := NewFory(WithXlang(false), WithCompatible(false))
	meta := NewByteBuffer(nil)
	meta.WriteByte(TypeDefFieldBearingFlag | byte(IdentityByID<<TypeDefIdentityKindShift) | 1)
	meta.WriteVarUint32(0)
	meta.WriteByte(0x0F << 2)
	meta.WriteVarUint32(100)
	meta.WriteUint8(uint8(INT32))
	frame, header := typeDefTestFrame(t, meta.Bytes(), false)

	_, err := decodeTypeDef(fory, frame, header)
	require.Error(t, err)
	require.Contains(t, err.Error(), "field name length")
}

func TestTypeDefRejectsMalformedName(t *testing.T) {
	tests := []struct {
		name     string
		cacheHit bool
	}{
		{name: "cache miss"},
		{name: "hash cache hit", cacheHit: true},
	}
	for _, test := range tests {
		t.Run(test.name, func(t *testing.T) {
			fory := NewFory(WithXlang(false), WithCompatible(false))
			if test.cacheHit {
				require.NoError(t, fory.RegisterStructByName(SimpleStruct{}, "example.SimpleStruct"))
				info := fory.typeResolver.namedTypeToTypeInfo[[2]string{"example", "SimpleStruct"}]
				require.NotNil(t, info)
				key := nsTypeKey{
					ComputeMetaStringHash(nil, meta.ALL_TO_LOWER_SPECIAL),
					ComputeMetaStringHash([]byte{0x80}, meta.FIRST_TO_LOWER_SPECIAL),
				}
				fory.typeResolver.nsTypeToTypeInfo[key] = info
			}

			body := NewByteBuffer(nil)
			body.WriteByte(TypeDefFieldBearingFlag | byte(IdentityByName<<TypeDefIdentityKindShift))
			body.WriteByte(1)        // Empty namespace using ALL_TO_LOWER_SPECIAL.
			body.WriteByte(1<<2 | 3) // One-byte typename using FIRST_TO_LOWER_SPECIAL.
			body.WriteByte(0x80)
			frame, header := typeDefTestFrame(t, body.Bytes(), false)

			_, err := decodeTypeDef(fory, frame, header)
			require.Error(t, err)
			require.Contains(t, err.Error(), "missing first character")
		})
	}
}

func bodyOnlyTypeDefHeaderHash(data []byte) uint64 {
	hash := int64(Murmur3Sum64WithSeed(data, 47) << (64 - NUM_HASH_BITS))
	if hash < 0 {
		hash = -hash
	}
	hashMask := ^uint64(0)
	hashMask <<= uint(64 - NUM_HASH_BITS)
	return uint64(hash) & hashMask
}

// TestTypeDefNestedRecursionStackOverflowPanic verifies that readFieldTypeWithFlags
// rejects a crafted payload with 20 million nested LIST types, returning an error
// at depth 64 instead of recursing until a goroutine stack overflow crashes the process.
func TestTypeDefNestedRecursionStackOverflowPanic(t *testing.T) {
	depth := 20000000
	buffer := NewByteBuffer(make([]byte, 0, depth*2))
	for i := 0; i < depth; i++ {
		buffer.WriteVarUint32Small7(uint32(LIST) << 2)
	}
	buffer.WriteVarUint32Small7(uint32(INT32) << 2)
	buffer.SetReaderIndex(0)

	bufErr := &Error{}
	_, err := readFieldTypeWithFlags(buffer, 0, defaultConfig().MaxDepth, bufErr)
	if err == nil {
		t.Fatal("expected error for excessive nesting depth, got nil")
	}
}
