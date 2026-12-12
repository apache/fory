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
	"reflect"
	"testing"

	"github.com/apache/fory/go/fory/v2/bfloat16"
	"github.com/apache/fory/go/fory/v2/float16"
	"github.com/stretchr/testify/require"
)

func TestTypeResolver(t *testing.T) {
	fory := NewFory(WithTrackRef(false), WithXlang(true), WithCompatible(false))
	typeResolver := fory.typeResolver
	type A struct {
		F1 string
	}
	require.Nil(t, typeResolver.registerStructByName(reflect.TypeOf(A{}), "example", "A"))
	require.Error(t, typeResolver.registerStructByName(reflect.TypeOf(A{}), "example", "A"))
}

func TestUnsignedScalarsSkipRefs(t *testing.T) {
	for _, typeID := range []TypeId{
		UINT8,
		UINT16,
		UINT32,
		UINT64,
		VAR_UINT32,
		VAR_UINT64,
		TAGGED_UINT64,
	} {
		require.False(t, NeedWriteRef(typeID), "type ID %d", typeID)
	}
}

func TestCreateSerializerSliceTypes(t *testing.T) {
	fory := NewFory(WithXlang(false), WithCompatible(false))
	r := newTypeResolver(fory)

	tests := []struct {
		sliceType              reflect.Type
		expectedSerializerType reflect.Type
	}{
		{reflect.TypeOf([]bool{}), reflect.TypeOf(boolSliceSerializer{})},
		{reflect.TypeOf([]int8{}), reflect.TypeOf(int8SliceSerializer{})},
		{reflect.TypeOf([]int16{}), reflect.TypeOf(int16SliceSerializer{})},
		{reflect.TypeOf([]int32{}), reflect.TypeOf(int32SliceSerializer{})},
		{reflect.TypeOf([]int64{}), reflect.TypeOf(int64SliceSerializer{})},
		{reflect.TypeOf([]float32{}), reflect.TypeOf(float32SliceSerializer{})},
		{reflect.TypeOf([]float64{}), reflect.TypeOf(float64SliceSerializer{})},
		{reflect.TypeOf([]int{}), reflect.TypeOf(intSliceSerializer{})},
		{reflect.TypeOf([]uint{}), reflect.TypeOf(uintSliceSerializer{})},
		{reflect.TypeOf([]uint16{}), reflect.TypeOf(uint16SliceSerializer{})},
		{reflect.TypeOf([]float16.Float16{}), reflect.TypeOf(float16SliceSerializer{})},
		{reflect.TypeOf([]bfloat16.BFloat16{}), reflect.TypeOf(bfloat16SliceSerializer{})},
		{reflect.TypeOf([]uint32{}), reflect.TypeOf(uint32SliceSerializer{})},
		{reflect.TypeOf([]uint64{}), reflect.TypeOf(uint64SliceSerializer{})},
		{reflect.TypeOf([]string{}), reflect.TypeOf(stringSliceSerializer{})},
	}

	for _, test := range tests {
		serializer, err := r.createSerializer(test.sliceType, false)
		if err != nil {
			t.Fatalf("Failed to create serializer for %s: %v", test.sliceType, err)
		}

		if reflect.TypeOf(serializer) != test.expectedSerializerType {
			t.Errorf("For type %s, expected serializer of type %s, got %T", test.sliceType, test.expectedSerializerType, serializer)
		}
	}
}

func TestCreateSerializerArrayTypes(t *testing.T) {
	fory := NewFory(WithXlang(false), WithCompatible(false))
	r := newTypeResolver(fory)

	var expectedIntArraySerializerType reflect.Type
	if reflect.TypeOf(int(0)).Size() == 8 {
		expectedIntArraySerializerType = reflect.TypeOf(int64ArraySerializer{})
	} else {
		expectedIntArraySerializerType = reflect.TypeOf(int32ArraySerializer{})
	}

	var expectedUintArraySerializerType reflect.Type
	if reflect.TypeOf(uint(0)).Size() == 8 {
		expectedUintArraySerializerType = reflect.TypeOf(uint64ArraySerializer{})
	} else {
		expectedUintArraySerializerType = reflect.TypeOf(uint32ArraySerializer{})
	}

	tests := []struct {
		arrayType              reflect.Type
		expectedSerializerType reflect.Type
	}{
		{reflect.TypeOf([4]bool{}), reflect.TypeOf(boolArraySerializer{})},
		{reflect.TypeOf([4]int8{}), reflect.TypeOf(int8ArraySerializer{})},
		{reflect.TypeOf([4]int16{}), reflect.TypeOf(int16ArraySerializer{})},
		{reflect.TypeOf([4]int32{}), reflect.TypeOf(int32ArraySerializer{})},
		{reflect.TypeOf([4]int64{}), reflect.TypeOf(int64ArraySerializer{})},
		{reflect.TypeOf([4]float32{}), reflect.TypeOf(float32ArraySerializer{})},
		{reflect.TypeOf([4]float64{}), reflect.TypeOf(float64ArraySerializer{})},
		{reflect.TypeOf([4]int{}), expectedIntArraySerializerType},
		{reflect.TypeOf([4]uint{}), expectedUintArraySerializerType},
		{reflect.TypeOf([4]byte{}), reflect.TypeOf(uint8ArraySerializer{})},
		{reflect.TypeOf([4]uint16{}), reflect.TypeOf(uint16ArraySerializer{})},
		{reflect.TypeOf([4]float16.Float16{}), reflect.TypeOf(float16ArraySerializer{})},
		{reflect.TypeOf([4]bfloat16.BFloat16{}), reflect.TypeOf(bfloat16ArraySerializer{})},
		{reflect.TypeOf([4]uint32{}), reflect.TypeOf(uint32ArraySerializer{})},
		{reflect.TypeOf([4]uint64{}), reflect.TypeOf(uint64ArraySerializer{})},
	}

	for _, test := range tests {
		serializer, err := r.createSerializer(test.arrayType, false)
		if err != nil {
			t.Fatalf("Failed to create serializer for %s: %v", test.arrayType, err)
		}

		if reflect.TypeOf(serializer) != test.expectedSerializerType {
			t.Errorf("For type %s, expected serializer of type %s, got %T", test.arrayType, test.expectedSerializerType, serializer)
		}
	}
}

func TestSliceSerializerReducedPrecision(t *testing.T) {
	fory := NewFory(WithXlang(false), WithCompatible(false))
	r := newTypeResolver(fory)

	serializer, err := r.getSliceSerializer(reflect.TypeOf([]float16.Float16{}))
	require.NoError(t, err)
	require.IsType(t, float16SliceSerializer{}, serializer)

	serializer, err = r.getSliceSerializer(reflect.TypeOf([]bfloat16.BFloat16{}))
	require.NoError(t, err)
	require.IsType(t, bfloat16SliceSerializer{}, serializer)
}

func TestArraySerializerReducedPrecision(t *testing.T) {
	fory := NewFory(WithXlang(false), WithCompatible(false))
	r := newTypeResolver(fory)

	serializer, err := r.getArraySerializer(reflect.TypeOf([4]float16.Float16{}))
	require.NoError(t, err)
	require.IsType(t, float16ArraySerializer{}, serializer)

	serializer, err = r.getArraySerializer(reflect.TypeOf([4]bfloat16.BFloat16{}))
	require.NoError(t, err)
	require.IsType(t, bfloat16ArraySerializer{}, serializer)
}

func TestReducedPrecisionArrayTypeIDs(t *testing.T) {
	fory := NewFory(WithXlang(true), WithCompatible(false))
	r := newTypeResolver(fory)

	float16Info, err := r.GetTypeInfo(reflect.ValueOf([2]float16.Float16{}), true)
	require.NoError(t, err)
	require.Equal(t, uint32(FLOAT16_ARRAY), float16Info.TypeID)
	require.IsType(t, float16ArraySerializer{}, float16Info.Serializer)

	bfloat16Info, err := r.GetTypeInfo(reflect.ValueOf([2]bfloat16.BFloat16{}), true)
	require.NoError(t, err)
	require.Equal(t, uint32(BFLOAT16_ARRAY), bfloat16Info.TypeID)
	require.IsType(t, bfloat16ArraySerializer{}, bfloat16Info.Serializer)
}
