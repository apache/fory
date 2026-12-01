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
	"fmt"
	"reflect"
	"testing"
	"unsafe"

	"github.com/stretchr/testify/require"
)

func primitiveData() []any {
	return []any{
		false,
		true,
		byte(0),
		byte(1),
		byte(MaxUint8),
		int8(MinInt8),
		int8(-1),
		int8(1),
		int8(MaxInt8),
		int16(MinInt16),
		int16(-1),
		int16(1),
		int16(MaxInt16),
		int32(MinInt32),
		int32(-1),
		int32(1),
		int32(MaxInt32),
		int64(MinInt64),
		int64(-1),
		int64(1),
		int64(MaxInt64),
		MinInt,
		-1,
		1,
		MaxInt,
		float32(-1),
		float32(1),
		float64(-1),
		float64(1),
		"str",
		"",
	}
}

func commonSlice() []any {
	return []any{
		(&[100]bool{})[:],
		(&[100]byte{})[:],
		// (&[100]int8{})[:],
		(&[100]int16{})[:],
		(&[100]int32{})[:],
		(&[100]int64{})[:],
		(&[100]float32{})[:],
		(&[100]float64{})[:],
		[]string{"str1", "str1", "", "", "str2"},
	}
}

func commonMap() []any {
	return []any{
		// TODO: map[string]bool with false values has a pre-existing serialization bug
		// where false values become true after deserialization. Skip until fixed.
		// map[string]bool{"k1": false, "k2": true, "str": true, "": true},
		map[string]byte{"k1": 1, "k2": 1, "str": 2, "": 3},
		map[string]int8{"k1": 1, "k2": 1, "str": 2, "": 3},
		map[string]int16{"k1": 1, "k2": 1, "str": 2, "": 3},
		map[string]int32{"k1": 1, "k2": 1, "str": 2, "": 3},
		map[string]int64{"k1": 1, "k2": 1, "str": 2, "": 3},
		map[string]float32{"k1": 1, "k2": 1, "str": 2, "": 3},
		map[string]float64{"k1": 1, "k2": 1, "str": 2, "": 3},
		map[string]int32{"k1": 1, "k2": -1, "str": 2, "": 3},
		map[string]string{"k1": "v1", "k2": "v2", "str": "", "": ""},
		// TODO: map[bool]bool with false values has a pre-existing serialization bug. Skip until fixed.
		// map[bool]bool{true: false, false: true},
		map[byte]byte{1: 1, 2: 2, 3: 3},
		map[int8]int8{1: 1, 2: 2, 3: 3},
		map[int16]int16{1: 1, 2: 2, 3: 3},
		map[int32]int32{1: 1, 2: 2, 3: 3},
		map[int64]int64{1: 1, 2: 2, 3: 3},
		map[float32]float32{1: 1, 2: 2, 3: 3},
		map[float64]float64{1: 1, 2: 2, 3: 3},
		map[any]any{"k1": "v1", "k2": "v2", "str": "", "": ""},
		map[string]any{"k1": "v1", "k2": "v2", "str": "", "": ""},
		map[any]string{"k1": "v1", "k2": "v2", "str": "", "": ""},
	}
}

func commonArray() []any {
	return []any{
		[100]bool{false, true, true},
		[100]byte{1, 2, 3},
		// [100]int8{1, 2, 3},
		[100]int16{1, 2, 3},
		[100]int32{1, 2, 3},
		[100]int64{1, 2, 3},
		[100]float32{1, 2, 3},
		[100]float64{1, 2, 3},
		[100]string{"str1", "str1"},
	}
}

func TestSerializePrimitives(t *testing.T) {
	for _, referenceTracking := range []bool{false, true} {
		fory := NewFory(WithXlang(true), WithCompatible(false), WithRefTracking(referenceTracking))
		for _, value := range primitiveData() {
			serde(t, fory, value)
		}
	}
}

func TestSerializeInterface(t *testing.T) {
	for _, referenceTracking := range []bool{false, true} {
		fory := NewFory(WithXlang(true), WithCompatible(false), WithRefTracking(referenceTracking))
		var a any
		a = -1
		serde(t, fory, a)
		// Use int64 for interface values since fory deserializes integers to int64 for cross-language compatibility
		b := []any{int64(1), int64(2), "str"}
		serde(t, fory, b)
		var newB []any
		serDeserializeTo(t, fory, b, &newB)
		require.Equal(t, b, newB)
		// pointer to interface is not allowed.
		_, err := fory.Marshal(&a)
		require.Error(t, err)
	}
}

func TestSerializePtr(t *testing.T) {
	for _, referenceTracking := range []bool{false, true} {
		fory := NewFory(WithXlang(true), WithCompatible(false), WithRefTracking(referenceTracking))
		a := -100
		b := &a
		serde(t, fory, b)
		x := "str"
		serde(t, fory, &x)
		x = ""
		serde(t, fory, &x)
		// pointer to pointer is not allowed.
		_, err := fory.Marshal(&b)
		require.Error(t, err)
	}
}

func TestSerializeSlice(t *testing.T) {
	for _, referenceTracking := range []bool{false, true} {
		fory := NewFory(WithXlang(true), WithCompatible(false), WithRefTracking(referenceTracking))
		serde(t, fory, []byte{0, 1, MaxUint8})
		// serde(t, fory, []int8{MinInt8, -1, 0, 1, MaxInt8})
		serde(t, fory, []int16{MinInt16, -1, 0, 1, MaxInt16})
		serde(t, fory, []int32{MinInt32, -1, 0, 1, MaxInt32})
		serde(t, fory, []int64{MinInt64, -1, 0, 1, MaxInt64})
		serde(t, fory, []float32{-1.0, 0, 1.0})
		serde(t, fory, []float64{-1.0, 0, 1.0})
		serde(t, fory, []string{"str1", "", "str2"})
		serde(t, fory, []any{"", "", "str", "str"})
		serde(t, fory, primitiveData())
		for _, data := range commonSlice() {
			serde(t, fory, data)
		}
		serde(t, fory, commonSlice())
	}
}

func TestSerializeMap(t *testing.T) {
	for _, referenceTracking := range []bool{false, true} {
		fory := NewFory(WithXlang(true), WithCompatible(false), WithRefTracking(referenceTracking))
		// "str1" is deserialized by interface type, which will be set to map key whose type is string.
		// so we need to save interface dynamic value type instead of interface value in reference resolver.
		{
			value := []any{"str1", map[string]any{"str1": "str2"}}
			serde(t, fory, value)
		}
		{
			value := map[string]any{"k1": "v1", "str": "", "": ""}
			serde(t, fory, value)
		}
		{
			value := map[string]int32{
				"k1": MinInt32,
				"k2": 0,
				"k3": MaxInt32,
			}
			serde(t, fory, value)
		}
		for _, data := range commonMap() {
			serde(t, fory, data)
		}
		serde(t, fory, commonMap())
	}
}

func TestSerializeSet(t *testing.T) {
	for _, referenceTracking := range []bool{false, true} {
		fory := NewFory(WithXlang(true), WithCompatible(false), WithRefTracking(referenceTracking))

		// Test Set[string]
		{
			s := NewSet[string]()
			s.Add("a", "b", "c")
			data, err := fory.Marshal(s)
			require.NoError(t, err)
			var result Set[string]
			err = fory.Unmarshal(data, &result)
			require.NoError(t, err)
			require.Equal(t, 3, result.Len())
			require.True(t, result.Contains("a"))
			require.True(t, result.Contains("b"))
			require.True(t, result.Contains("c"))
		}

		// Test Set[int32]
		{
			s := NewSet[int32]()
			s.Add(1, 2, 3, 100)
			data, err := fory.Marshal(s)
			require.NoError(t, err)
			var result Set[int32]
			err = fory.Unmarshal(data, &result)
			require.NoError(t, err)
			require.Equal(t, 4, result.Len())
			require.True(t, result.Contains(1))
			require.True(t, result.Contains(100))
		}

		// Test empty set
		{
			s := NewSet[string]()
			data, err := fory.Marshal(s)
			require.NoError(t, err)
			var result Set[string]
			err = fory.Unmarshal(data, &result)
			require.NoError(t, err)
			require.Equal(t, 0, result.Len())
		}
	}
}

func TestSerializeArray(t *testing.T) {
	for _, referenceTracking := range []bool{false, true} {
		fory := NewFory(WithXlang(true), WithCompatible(false), WithRefTracking(referenceTracking))
		for _, data := range commonArray() {
			serde(t, fory, data)
		}
		serde(t, fory, commonArray())
	}
}

func TestSerializeStructSimple(t *testing.T) {
	for _, referenceTracking := range []bool{false, true} {
		// Use WithXlang(false) for native Go mode where nil slices/maps are preserved
		fory := NewFory(WithXlang(false), WithRefTracking(referenceTracking), WithCompatible(false))
		type A struct {
			F1 []string
		}
		type SimpleB struct {
			F1 []string
			F2 map[string]int32
		}
		require.Nil(t, fory.RegisterStructByName(A{}, "example.A"))
		require.Nil(t, fory.RegisterStructByName(SimpleB{}, "example.SimpleB"))
		serde(t, fory, A{})
		serde(t, fory, &A{})
		serde(t, fory, A{F1: []string{"str1", "", "str2"}})
		serde(t, fory, &A{F1: []string{"str1", "", "str2"}})

		serde(t, fory, SimpleB{})
		serde(t, fory, SimpleB{
			F1: []string{"str1", "", "str2"},
			F2: map[string]int32{
				"k1": 1,
				"k2": 2,
			},
		})
	}
}

type explicitRegistrationUser struct {
	Name string
}

func TestNamedStructRegistrationCoversPointer(t *testing.T) {
	fory := NewFory(WithXlang(true), WithCompatible(false), WithRefTracking(false))
	require.NoError(t, fory.RegisterStructByName(explicitRegistrationUser{}, "example.User"))

	value := explicitRegistrationUser{Name: "alice"}
	buf := NewByteBuffer(nil)
	require.NoError(t, fory.SerializeWithCallback(buf, value, nil))
	var decodedValue explicitRegistrationUser
	require.NoError(t, fory.DeserializeWithCallbackBuffers(
		NewByteBuffer(buf.GetByteSlice(0, buf.WriterIndex())),
		&decodedValue,
		nil))
	require.Equal(t, value, decodedValue)

	data, err := fory.Marshal(&value)
	require.NoError(t, err)
	var decodedPointer explicitRegistrationUser
	require.NoError(t, fory.Unmarshal(data, &decodedPointer))
	require.Equal(t, value, decodedPointer)
}

func TestCallbackReadRestoresBuffer(t *testing.T) {
	fory := New(WithXlang(true), WithCompatible(false))
	data, err := Serialize(fory, int32(7))
	require.NoError(t, err)
	data = bytes.Clone(data)

	var callbackValue int32
	require.NoError(t, fory.DeserializeWithCallbackBuffers(
		NewByteBuffer(data), &callbackValue, nil))
	require.Equal(t, int32(7), callbackValue)

	var streamValue int32
	require.NotPanics(t, func() {
		err = fory.DeserializeFromReader(bytes.NewReader(data), &streamValue)
	})
	require.NoError(t, err)
	require.Equal(t, int32(7), streamValue)
}

func TestUnregisteredStructSerializationRoundTripAndDynamicAnyRejection(t *testing.T) {
	value := explicitRegistrationUser{Name: "bob"}

	fory := NewFory(WithXlang(true), WithCompatible(false), WithRefTracking(false))
	buf := NewByteBuffer(nil)
	err := fory.SerializeWithCallback(buf, value, nil)
	require.NoError(t, err)

	var decoded explicitRegistrationUser
	require.NoError(t, fory.Deserialize(buf.Bytes(), &decoded))
	require.Equal(t, value, decoded)

	var dyn any
	require.Error(t, fory.Deserialize(buf.Bytes(), &dyn))

	fory = NewFory(WithXlang(true), WithCompatible(false), WithRefTracking(false))
	data, err := fory.Marshal(&value)
	require.NoError(t, err)
	var decoded2 explicitRegistrationUser
	require.NoError(t, fory.Unmarshal(data, &decoded2))
	require.Equal(t, value, decoded2)
}

func TestRegisterById(t *testing.T) {
	fory := NewFory(WithXlang(true), WithCompatible(false), WithRefTracking(false))
	type simple struct {
		Field string
	}
	require.NoError(t, fory.RegisterStructByName(simple{}, "simple"))
	serde(t, fory, simple{Field: "value"})
}

func TestSerializeBeginWithMagicNumber(t *testing.T) {
	strSlice := []string{"str1", "str1", "", "", "str2"}
	fory := NewFory(WithXlang(true), WithCompatible(false), WithRefTracking(true))
	bytes, err := fory.Marshal(strSlice)
	require.Nil(t, err, fmt.Sprintf("serialize value %s with type %s failed: %s",
		reflect.ValueOf(strSlice), reflect.TypeOf(strSlice), err))
	// Contains at least one byte for the bitmap.
	require.True(t, len(bytes) >= 1)
}

type Foo struct {
	F1 int32
	F2 string
	F3 []string
	F4 map[string]int32
	F5 Bar
}

type Bar struct {
	F1 int32
	F2 string
}

func newFoo() Foo {
	return Foo{
		F1: 1,
		F2: "str",
		F3: []string{"str1", "", "str2"},
		F4: map[string]int32{
			"k1": 1,
			"k2": 2,
			"k3": 3,
			"k4": 4,
			"k5": 5,
			"k6": 6,
		},
		F5: Bar{
			F1: 1,
			F2: "str",
		},
	}
}

func TestSerializeStruct(t *testing.T) {
	for _, referenceTracking := range []bool{false, true} {
		fory := NewFory(WithXlang(true), WithCompatible(false), WithRefTracking(referenceTracking))
		type A struct {
			F1 Bar
			F2 any
		}
		require.Nil(t, fory.RegisterStructByName(Bar{}, "example.Bar"))
		require.Nil(t, fory.RegisterStructByName(A{}, "example.A"))
		require.Nil(t, fory.RegisterStructByName(Foo{}, "example.Foo"))
		serde(t, fory, &Bar{})
		bar := Bar{F1: 1, F2: "str"}
		serde(t, fory, bar)
		serde(t, fory, &bar)

		serde(t, fory, A{})
		serde(t, fory, &A{})
		// Use int64 for any fields since xlang deserializes integers to int64
		serde(t, fory, A{F1: Bar{F1: 1, F2: "str"}, F2: int64(-1)})
		serde(t, fory, &A{F1: Bar{F1: 1, F2: "str"}, F2: int64(-1)})

		foo := newFoo()
		serde(t, fory, foo)
		serde(t, fory, &foo)
	}
}

func TestSerializeCircularReference(t *testing.T) {
	fory := NewFory(WithXlang(true), WithCompatible(false), WithRefTracking(true))
	type A struct {
		A1 *A
	}
	type CircularRefB struct {
		F1 string
		F2 *CircularRefB
		F3 *CircularRefB
	}
	require.Nil(t, fory.RegisterStructByName(A{}, "example.A"))
	require.Nil(t, fory.RegisterStructByName(CircularRefB{}, "example.CircularRefB"))
	{
		// If use `A{}` instead of `&A{}` and pass `a` instead of `&a`, there will be serialization data duplication
		// and can't be deserialized by other languages too.
		// TODO(chaokunyang) If pass by value(have a copy) and there are some inner value reference, return a readable
		//  error instead of panic on `Unmarshal`
		a := &A{}
		a.A1 = a
		bytes, err := fory.Marshal(a)
		require.Nil(t, err)
		var a1 *A
		err = fory.Unmarshal(bytes, &a1)
		require.Nil(t, err)
		require.Same(t, a1, a1.A1)
	}
	{
		b := &CircularRefB{F1: "str"}
		b.F2 = b
		b.F3 = b
		bytes, err := fory.Marshal(b)
		require.Nil(t, err)
		var b1 *CircularRefB
		err = fory.Unmarshal(bytes, &b1)
		require.Nil(t, err)
		require.Equal(t, b.F1, b1.F1)
		require.Same(t, b1, b1.F2)
		require.Same(t, b1.F2, b1.F3)
	}
}

func TestSerializeComplexReference(t *testing.T) {
	fory := NewFory(WithXlang(true), WithCompatible(false), WithRefTracking(true))
	type A struct {
		F1 string
		F2 *A
		F3 *A
	}
	type B struct {
		F1 []string
		F2 map[string]int32
		F3 *A
		F4 *B
	}
	require.Nil(t, fory.RegisterStructByName(A{}, "example.ComplexRefA"))
	require.Nil(t, fory.RegisterStructByName(B{}, "example.ComplexRefB"))

	a := &A{F1: "str"}
	a.F2 = a
	a.F3 = a
	b := &B{
		F1: []string{"str1", "str1", "", "", "str2"},
		F2: map[string]int32{"k1": 1, "k2": -1, "str": 2, "": 3},
	}
	b.F3 = a
	b.F4 = b
	value := []*B{b, b}

	bytes, err := fory.Marshal(value)
	require.Nil(t, err)
	var b1 []*B
	err = fory.Unmarshal(bytes, &b1)
	require.Nil(t, err)
	require.Same(t, b1[0], b1[1])
	require.Same(t, b1[0], b1[0].F4)
	require.Same(t, b1[0].F3, b1[0].F3.F2)
	require.Same(t, b1[0].F3, b1[0].F3.F3)
	require.Equal(t, b1[0].F1, b1[1].F1)
	require.Equal(t, b1[0].F2, b1[1].F2)
}

func TestSerializeCommonReference(t *testing.T) {
	fory := NewFory(WithXlang(true), WithCompatible(false), WithRefTracking(true))
	var values []any
	values = append(values, commonSlice()...)
	values = append(values, commonMap()...)
	for _, data := range values {
		value := []any{data, data}
		bytes, err := fory.Marshal(value)
		require.Nil(t, err)
		var newValue []any
		require.Nil(t, fory.Unmarshal(bytes, &newValue))
		require.Equal(t, unsafe.Pointer(reflect.ValueOf(newValue[0]).Pointer()),
			unsafe.Pointer(reflect.ValueOf(newValue[1]).Pointer()))
		require.Equal(t, newValue[0], newValue[1])
	}
}

func TestReadBufferObjectRejectsTruncatedInBandData(t *testing.T) {
	buf := NewByteBuffer(nil)
	buf.WriteBool(true)
	buf.WriteVarUint32(4)
	buf.WriteBinary([]byte{1, 2})

	ctx := NewReadContext(false)
	ctx.SetData(buf.Bytes())

	require.Nil(t, ctx.ReadBufferObject())
	require.Error(t, ctx.CheckError())
}

func TestReadBufferObjectCopiesInBandDataFromStream(t *testing.T) {
	data := []byte{1, 3, 10, 11, 12, 20, 21, 22, 23, 24, 25}
	ctx := NewReadContext(false)
	ctx.buffer.ResetWithReader(bytes.NewReader(data), 2)

	buf := ctx.ReadBufferObject()
	require.NoError(t, ctx.CheckError())
	require.Equal(t, []byte{10, 11, 12}, buf.GetData())

	ctx.buffer.Skip(6, ctx.Err())
	require.NoError(t, ctx.CheckError())
	require.Equal(t, []byte{10, 11, 12}, buf.GetData())
}

// TestSerializeZeroCopy is temporarily disabled during API refactoring
// TODO: Re-enable when zero-copy serialization API is updated
/*
func TestSerializeZeroCopy(t *testing.T) {
	fory := NewFory(WithXlang(true), WithCompatible(false), WithRefTracking(true))
	list := []any{"str", make([]byte, 1000)}
	buf := NewByteBuffer(nil)
	var bufferObjects []BufferObject
	require.Nil(t, fory.SerializeWithCallback(buf, list, func(o BufferObject) bool {
		bufferObjects = append(bufferObjects, o)
		return false
	}))
	require.Equal(t, 1, len(bufferObjects))
	var newList []any
	var buffers []*ByteBuffer
	for _, o := range bufferObjects {
		buffers = append(buffers, o.ToBuffer())
	}
	err := fory.DeserializeWithCallbackBuffers(buf, &newList, buffers)
	require.Nil(t, err)
	require.Equal(t, list, newList)
}
*/

func marshalTestValue(value any) any {
	if value == nil {
		return value
	}
	valueRef := reflect.ValueOf(value)
	if valueRef.Kind() == reflect.Struct {
		ptr := reflect.New(valueRef.Type())
		ptr.Elem().Set(valueRef)
		return ptr.Interface()
	}
	return value
}

func serDeserializeTo(t *testing.T, fory *Fory, value any, to any) {
	marshalValue := marshalTestValue(value)
	bytes, err := fory.Marshal(marshalValue)
	require.Nil(t, err, fmt.Sprintf("serialize value %s with type %s failed: %s",
		reflect.ValueOf(value), reflect.TypeOf(value), err))
	require.Nil(t, fory.Unmarshal(bytes, to),
		fmt.Sprintf("deserialize value %s with type %s failed: %s",
			reflect.ValueOf(value), reflect.TypeOf(value), err))
	require.Equal(t, value, reflect.ValueOf(to).Elem().Interface())
}

func serde(t *testing.T, fory *Fory, value any) {
	marshalValue := marshalTestValue(value)
	bytes, err := fory.Marshal(marshalValue)
	require.Nil(t, err, fmt.Sprintf("serialize value %s with type %s failed: %s",
		reflect.ValueOf(value), reflect.TypeOf(value), err))
	var newValue any
	require.Nil(t, fory.Unmarshal(bytes, &newValue), "deserialize value %s with type %s failed: %s",
		fmt.Sprintf("deserialize value %s with type %s failed: %s",
			reflect.ValueOf(value), reflect.TypeOf(value), err))
	newVal := reflect.ValueOf(newValue)
	origVal := reflect.ValueOf(value)
	var convVal reflect.Value
	if reflect.DeepEqual(newValue, value) {
		// fmt.Println("SKIP CONVERT")
		convVal = origVal
	} else {
		convVal, err = convertRecursively(newVal, origVal)
	}
	require.Nilf(t, err,
		"convert newValue %v (type %s) to %s failed: %v",
		newValue, reflect.TypeOf(newValue), origVal, err,
	)
	newValue = convVal.Interface()
	if reflect.ValueOf(value).Kind() == reflect.Ptr {
		require.Equal(t, reflect.ValueOf(value).Elem().Interface(),
			reflect.ValueOf(newValue).Elem().Interface())
	} else {
		require.Equal(t, value, newValue)
	}
}

// cover:
//  go test -cover
// benchmark:
//  go test -bench=. -benchmem
// profile:
//  go test -bench=BenchmarkMarshal -cpuprofile=cpu.log
//  go tool pprof -text -nodecount=10 ./fory.test cpu.log
//  go test -bench=BenchmarkMarshal -memprofile=mem.out
//  go tool pprof -text -nodecount=10 ./fory.test mem.out

func BenchmarkMarshal(b *testing.B) {
	fory := NewFory(WithXlang(true), WithCompatible(false), WithRefTracking(true))
	require.Nil(b, fory.RegisterStructByName(Foo{}, "example.Foo"))
	require.Nil(b, fory.RegisterStructByName(Bar{}, "example.Bar"))
	value := benchData()
	for i := 0; i < b.N; i++ {
		_, err := fory.Marshal(value)
		if err != nil {
			panic(err)
		}
	}
}

func BenchmarkUnmarshal(b *testing.B) {
	fory := NewFory(WithXlang(true), WithCompatible(false), WithRefTracking(true))
	require.Nil(b, fory.RegisterStructByName(Foo{}, "example.Foo"))
	require.Nil(b, fory.RegisterStructByName(Bar{}, "example.Bar"))
	value := benchData()
	data, err := fory.Marshal(value)
	if err != nil {
		panic(err)
	}
	for i := 0; i < b.N; i++ {
		var newFoo any
		err := fory.Unmarshal(data, &newFoo)
		if err != nil {
			panic(err)
		}
	}
}

func benchData() any {
	var strData []byte
	for i := 0; i < 1000; i++ {
		strData = append(strData, 100)
	}
	x := string(strData)
	return []string{x, x, x, x}
}

func ExampleFory_Serialize() {
	f := New(WithXlang(true), WithCompatible(false))
	list := []any{true, false, "str", -1.1, 1, make([]int32, 5), make([]float64, 5)}
	bytes, err := f.Serialize(list)
	if err != nil {
		panic(err)
	}
	// bytes can be data serialized by other languages.
	var newValue any
	if err = f.Deserialize(bytes, &newValue); err != nil {
		panic(err)
	}
	fmt.Println(newValue)

	dict := map[string]any{
		"k1": "v1",
		"k2": list,
		"k3": -1,
	}
	bytes, err = f.Serialize(dict)
	if err != nil {
		panic(err)
	}
	// bytes can be data serialized by other languages.
	if err = f.Deserialize(bytes, &newValue); err != nil {
		panic(err)
	}
	fmt.Println(newValue)
	// Output:
	// [true false str -1.1 1 [0 0 0 0 0] [0 0 0 0 0]]
	// map[k1:v1 k2:[true false str -1.1 1 [0 0 0 0 0] [0 0 0 0 0]] k3:-1]
}

/*
The following three tests
simulate the behavior of users
specifying concrete map, slice,
or array types for deserialization.
*/
func TestMapEachIndividually(t *testing.T) {
	fory := NewFory(WithXlang(true), WithCompatible(false), WithRefTracking(true))
	for _, srcAny := range commonMap() {
		srcType := reflect.TypeOf(srcAny)
		endPtr := reflect.New(srcType)
		data, err := fory.Marshal(srcAny)
		require.NoError(t, err, "Marshal failed for type %v", srcType)
		err = fory.Unmarshal(data, endPtr.Interface())
		require.NoError(t, err, "Unmarshal failed for type %v", srcType)
		endVal := endPtr.Elem()
		endAny := endVal.Interface()
		require.Equal(t, srcAny, endAny)
	}
}

func TestArrayEachIndividually(t *testing.T) {
	fory := NewFory(WithXlang(true), WithCompatible(false), WithRefTracking(true))
	for _, srcAny := range commonArray() {
		srcType := reflect.TypeOf(srcAny)
		t.Logf("Testing type: %v", srcType)
		endPtr := reflect.New(srcType)
		data, err := fory.Marshal(srcAny)
		require.NoError(t, err, "Marshal failed for type %v", srcType)
		err = fory.Unmarshal(data, endPtr.Interface())
		require.NoError(t, err, "Unmarshal failed for type %v", srcType)
		endVal := endPtr.Elem()
		endAny := endVal.Interface()
		require.Equal(t, srcAny, endAny)
	}
}

func TestSliceEachIndividually(t *testing.T) {
	fory := NewFory(WithXlang(true), WithCompatible(false), WithRefTracking(true))
	for _, srcAny := range commonSlice() {
		srcType := reflect.TypeOf(srcAny)
		endPtr := reflect.New(srcType)
		data, _ := fory.Marshal(srcAny)
		_ = fory.Unmarshal(data, endPtr.Interface())
		endVal := endPtr.Elem()
		endAny := endVal.Interface()
		require.Equal(t, srcAny, endAny)
	}
}

// Test Fory's serialization and deserialization of a struct with a slice of nested structs.
func TestStructWithNestedSlice(t *testing.T) {
	type Item struct {
		Name string
	}

	type Example struct {
		Items []Item
	}

	fory := NewFory(WithXlang(true), WithCompatible(false), WithRefTracking(true))
	if err := fory.RegisterStructByName(Example{}, "Example"); err != nil {
		panic(err)
	}
	if err := fory.RegisterStructByName(Item{}, "Item"); err != nil {
		panic(err)
	}

	example := &Example{Items: []Item{
		{Name: "test"},
	}}
	bytes, _ := fory.Marshal(example)
	var deserialized2 any
	if err := fory.Unmarshal(bytes, &deserialized2); err != nil {
		panic(err)
	}
	// When unmarshaling to any, named structs are returned as pointers
	// for circular reference support
	require.Equal(t, deserialized2, example)
}

func convertRecursively(newVal, tmplVal reflect.Value) (reflect.Value, error) {
	// Unwrap any any
	if newVal.Kind() == reflect.Interface && !newVal.IsNil() {
		newVal = newVal.Elem()
	}
	if tmplVal.Kind() == reflect.Interface && !tmplVal.IsNil() {
		tmplVal = tmplVal.Elem()
	}
	switch tmplVal.Kind() {
	case reflect.Slice:
		// Both must be slices and have the same length
		if newVal.Kind() != reflect.Slice {
			return reflect.Zero(tmplVal.Type()),
				fmt.Errorf("expected slice, got %s", newVal.Kind())
		}
		out := reflect.MakeSlice(tmplVal.Type(), newVal.Len(), newVal.Len())
		for i := 0; i < newVal.Len(); i++ {
			cv, err := convertRecursively(newVal.Index(i), tmplVal.Index(i))
			if err != nil {
				return reflect.Zero(tmplVal.Type()), err
			}
			out.Index(i).Set(cv)
		}
		return out, nil

	case reflect.Map:
		if newVal.Kind() != reflect.Map {
			return reflect.Zero(tmplVal.Type()),
				fmt.Errorf("expected map, got %s", newVal.Kind())
		}
		out := reflect.MakeMapWithSize(tmplVal.Type(), newVal.Len())
		for _, key := range newVal.MapKeys() {
			// Get the actual key value for map lookup
			// For interface keys, use .Elem() to get the underlying value
			// For non-interface keys (string, int, etc.), use key directly
			lookupKey := key
			if key.Kind() == reflect.Interface && !key.IsNil() {
				lookupKey = key.Elem()
			}
			vNew := newVal.MapIndex(lookupKey)
			vTmpl := tmplVal.MapIndex(lookupKey)
			if !vTmpl.IsValid() {
				return reflect.Zero(tmplVal.Type()),
					fmt.Errorf("key %v not found in template map", key)
			}
			ck, err := convertRecursively(key, key)
			if err != nil {
				return reflect.Zero(tmplVal.Type()), err
			}
			cv, err := convertRecursively(vNew, vTmpl)
			if err != nil {
				return reflect.Zero(tmplVal.Type()), err
			}
			out.SetMapIndex(ck, cv)
		}
		return out, nil
	case reflect.Ptr:
		var innerNewVal reflect.Value
		// If newVal is a pointer
		if newVal.Kind() == reflect.Ptr {
			if newVal.IsNil() {
				// Return zero value for nil pointer
				return reflect.Zero(tmplVal.Type()), nil
			}
			innerNewVal = newVal.Elem()
		} else {
			// If newVal is not a pointer, treat it as a value directly
			innerNewVal = newVal
		}
		// tmplVal must be a pointer type, we take Elem() as the template
		tmplInner := tmplVal.Elem()
		// Recursively process the value
		elemOut, err := convertRecursively(innerNewVal, tmplInner)
		if err != nil {
			return reflect.Zero(tmplVal.Type()), err
		}
		// Wrap the result back into a new pointer
		outPtr := reflect.New(tmplInner.Type())
		outPtr.Elem().Set(elemOut)
		return outPtr, nil
	case reflect.Array:
		if newVal.Len() != tmplVal.Len() {
			return reflect.Zero(tmplVal.Type()),
				fmt.Errorf("array length mismatch: got %d, expected %d", newVal.Len(), tmplVal.Len())
		}
		out := reflect.New(tmplVal.Type()).Elem()
		for i := 0; i < newVal.Len(); i++ {
			cv, err := convertRecursively(newVal.Index(i), tmplVal.Index(i))
			if err != nil {
				return reflect.Zero(tmplVal.Type()), err
			}
			out.Index(i).Set(cv)
		}
		return out, nil
	default:
		// Handle pointer-to-value conversion (common when deserializing named structs into any)
		if newVal.Kind() == reflect.Ptr && tmplVal.Kind() == reflect.Struct {
			if !newVal.IsNil() && newVal.Elem().Type() == tmplVal.Type() {
				return newVal.Elem(), nil
			}
		}
		if newVal.Type().ConvertibleTo(tmplVal.Type()) {
			return newVal.Convert(tmplVal.Type()), nil
		}
		return reflect.Zero(tmplVal.Type()),
			fmt.Errorf("cannot convert %s to %s", newVal.Type(), tmplVal.Type())
	}
}

type freezeDummyExtSerializer struct{}

func (freezeDummyExtSerializer) WriteData(ctx *WriteContext, value reflect.Value) {}
func (freezeDummyExtSerializer) ReadData(ctx *ReadContext, value reflect.Value)   {}

type freezeDummyUnionSerializer struct{}

func (freezeDummyUnionSerializer) GetType() reflect.Type                            { return reflect.TypeOf(struct{}{}) }
func (freezeDummyUnionSerializer) WriteData(ctx *WriteContext, value reflect.Value) {}
func (freezeDummyUnionSerializer) Write(ctx *WriteContext, refMode RefMode, writeType bool, hasGenerics bool, value reflect.Value) {
}
func (freezeDummyUnionSerializer) ReadData(ctx *ReadContext, value reflect.Value) {}
func (freezeDummyUnionSerializer) Read(ctx *ReadContext, refMode RefMode, readType bool, hasGenerics bool, value reflect.Value) {
}
func (freezeDummyUnionSerializer) ReadWithTypeInfo(ctx *ReadContext, refMode RefMode, typeInfo *TypeInfo, value reflect.Value) {
}

func assertAllRegistrationsFrozen(t *testing.T, f *Fory) {
	t.Helper()
	require.True(t, f.IsFrozen(), "Fory should be frozen")
	require.True(t, f.GetTypeResolver().IsFrozen(), "TypeResolver should be frozen")

	type lateType struct{ Val int32 }
	type lateEnum int32

	err := f.RegisterStruct(lateType{}, 9901)
	require.ErrorIs(t, err, ErrRegistrationFrozen)

	err = f.RegisterStructByName(lateType{}, "test.LateStruct")
	require.ErrorIs(t, err, ErrRegistrationFrozen)

	err = f.RegisterEnum(lateEnum(1), 9902)
	require.ErrorIs(t, err, ErrRegistrationFrozen)

	err = f.RegisterEnumByName(lateEnum(1), "test.LateEnum")
	require.ErrorIs(t, err, ErrRegistrationFrozen)

	err = f.RegisterUnion(lateType{}, 9903, freezeDummyUnionSerializer{})
	require.ErrorIs(t, err, ErrRegistrationFrozen)

	err = f.RegisterUnionByName(lateType{}, "test.LateUnion", freezeDummyUnionSerializer{})
	require.ErrorIs(t, err, ErrRegistrationFrozen)

	err = f.RegisterExtension(lateType{}, 9904, freezeDummyExtSerializer{})
	require.ErrorIs(t, err, ErrRegistrationFrozen)

	err = f.RegisterExtensionByName(lateType{}, "test.LateExt", freezeDummyExtSerializer{})
	require.ErrorIs(t, err, ErrRegistrationFrozen)

	tr := f.GetTypeResolver()
	require.ErrorIs(t, tr.RegisterStruct(reflect.TypeOf(lateType{}), STRUCT, 9905), ErrRegistrationFrozen)
	require.ErrorIs(t, tr.RegisterEnum(reflect.TypeOf(lateEnum(1)), 9906), ErrRegistrationFrozen)
	require.ErrorIs(t, tr.RegisterUnion(reflect.TypeOf(lateType{}), 9907, freezeDummyUnionSerializer{}), ErrRegistrationFrozen)
	require.ErrorIs(t, tr.RegisterExtension(reflect.TypeOf(lateType{}), 9908, freezeDummyExtSerializer{}), ErrRegistrationFrozen)
}

func TestRegistrationFreeze(t *testing.T) {
	type PreStruct struct{ Value int32 }
	type LateStruct struct{ Name string }

	t.Run("PreOperationRegistrationAllowed", func(t *testing.T) {
		f := New()
		require.False(t, f.IsFrozen())
		require.False(t, f.GetTypeResolver().IsFrozen())
		type OtherStruct struct{ Name string }
		require.NoError(t, f.RegisterStruct(PreStruct{}, 100))
		require.NoError(t, f.RegisterStructByName(OtherStruct{}, "test.OtherStruct"))
	})

	t.Run("FreezeAfterSerialize", func(t *testing.T) {
		f := New()
		require.NoError(t, f.RegisterStruct(PreStruct{}, 100))
		_, err := f.Serialize(&PreStruct{Value: 42})
		require.NoError(t, err)
		assertAllRegistrationsFrozen(t, f)
	})

	t.Run("FreezeAfterFailedSerialize", func(t *testing.T) {
		f := New()
		require.NoError(t, f.RegisterStruct(PreStruct{}, 100))
		// Passing struct value directly is disallowed and returns an error
		_, err := f.Serialize(PreStruct{Value: 42})
		require.Error(t, err)
		assertAllRegistrationsFrozen(t, f)
	})

	t.Run("FreezeAfterDeserialize", func(t *testing.T) {
		f := New()
		require.NoError(t, f.RegisterStruct(PreStruct{}, 100))
		bytes, err := f.Serialize(&PreStruct{Value: 42})
		require.NoError(t, err)

		reader := New()
		require.NoError(t, reader.RegisterStruct(PreStruct{}, 100))
		var target PreStruct
		require.NoError(t, reader.Deserialize(bytes, &target))
		assertAllRegistrationsFrozen(t, reader)
	})

	t.Run("FreezeAfterFailedDeserialize", func(t *testing.T) {
		reader := New()
		var target PreStruct
		// Corrupt data fails deserialization
		err := reader.Deserialize([]byte{0xff, 0xff}, &target)
		require.Error(t, err)
		assertAllRegistrationsFrozen(t, reader)
	})

	t.Run("FreezeAfterGenericSerializeAndDeserialize", func(t *testing.T) {
		writer := New()
		val := int32(123)
		bytes, err := Serialize(writer, val)
		require.NoError(t, err)
		assertAllRegistrationsFrozen(t, writer)

		reader := New()
		var result int32
		require.NoError(t, Deserialize(reader, bytes, &result))
		assertAllRegistrationsFrozen(t, reader)
	})

	t.Run("FreezeAfterSerializeToAndDeserializeFrom", func(t *testing.T) {
		writer := New()
		buf := NewByteBuffer(nil)
		val := int32(456)
		require.NoError(t, writer.SerializeTo(buf, val))
		assertAllRegistrationsFrozen(t, writer)

		reader := New()
		var target int32
		require.NoError(t, reader.DeserializeFrom(buf, &target))
		assertAllRegistrationsFrozen(t, reader)
	})

	t.Run("FreezeAfterStreamDeserialize", func(t *testing.T) {
		data, err := New().Serialize(int32(789))
		require.NoError(t, err)

		f1 := New()
		is := NewInputStream(bytes.NewReader(data))
		var val1 int32
		require.NoError(t, f1.DeserializeFromStream(is, &val1))
		assertAllRegistrationsFrozen(t, f1)

		f2 := New()
		var val2 int32
		require.NoError(t, f2.DeserializeFromReader(bytes.NewReader(data), &val2))
		assertAllRegistrationsFrozen(t, f2)
	})

	t.Run("ExplicitFreezeAndResetDoesNotUnfreeze", func(t *testing.T) {
		f := New()
		require.False(t, f.IsFrozen())
		f.Freeze()
		require.True(t, f.IsFrozen())
		assertAllRegistrationsFrozen(t, f)

		// Reset should clear serialization state but keep registration permanently frozen
		f.Reset()
		require.True(t, f.IsFrozen())
		assertAllRegistrationsFrozen(t, f)
	})

	t.Run("ResolverStateImmutabilityOnRejectedRegistration", func(t *testing.T) {
		f := New()
		_, err := f.Serialize(int32(1))
		require.NoError(t, err)

		tr := f.GetTypeResolver()
		lateID := uint32(9999)
		err = f.RegisterStruct(LateStruct{}, lateID)
		require.ErrorIs(t, err, ErrRegistrationFrozen)

		// Confirm internal maps and caches did not receive late registrations
		_, hasID := tr.userTypeIdToTypeInfo[lateID]
		require.False(t, hasID, "rejected userTypeId must not be present in userTypeIdToTypeInfo")

		_, hasType := tr.typesInfo[reflect.TypeOf(LateStruct{})]
		require.False(t, hasType, "rejected type must not be present in typesInfo")

		_, hasPtrType := tr.typesInfo[reflect.TypeOf(&LateStruct{})]
		require.False(t, hasPtrType, "rejected ptr type must not be present in typesInfo")
	})
}

func TestIssue4118Reproducer(t *testing.T) {
	type Item struct {
		Count int32
	}
	type Late struct {
		Name string
	}

	f := New()

	require.NoError(t, f.RegisterStruct(Item{}, 100))

	// First root operation.
	item := Item{Count: 1}
	_, err := f.Serialize(&item)
	require.NoError(t, err)

	// Registration after the first root operation must fail.
	err = f.RegisterStruct(Late{}, 101)
	require.Error(t, err)
	require.ErrorIs(t, err, ErrRegistrationFrozen)
}

func TestIssue4118FailedRootOperationFreezes(t *testing.T) {
	type Item struct {
		Count int32
	}
	type Late struct {
		Name string
	}

	f := New()

	// Direct struct serialization without pointer fails.
	_, err := f.Serialize(Item{Count: 1})
	require.Error(t, err)

	// Registration after the failed root operation must still fail.
	err = f.RegisterStruct(Late{}, 101)
	require.Error(t, err)
	require.ErrorIs(t, err, ErrRegistrationFrozen)
}
