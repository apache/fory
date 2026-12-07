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
	"reflect"
	"strings"
	"testing"

	"github.com/stretchr/testify/require"
)

type budgetItem struct {
	A int32
}

type budgetSiblings struct {
	A []string
	B []string
}

type budgetGenericNode[T any] struct {
	Value    T
	Children []budgetGenericNode[T]
}

func requireBudgetItemValue(t *testing.T, value any, expected int32) {
	t.Helper()
	switch item := value.(type) {
	case budgetItem:
		require.Equal(t, expected, item.A)
	case *budgetItem:
		require.NotNil(t, item)
		require.Equal(t, expected, item.A)
	default:
		require.Failf(t, "unexpected budget item type", "%T", value)
	}
}

func requireSetHasBudgetItem(t *testing.T, values Set[any], expected int32) {
	t.Helper()
	for value := range values {
		switch item := value.(type) {
		case budgetItem:
			if item.A == expected {
				return
			}
		case *budgetItem:
			if item != nil && item.A == expected {
				return
			}
		}
	}
	require.Fail(t, "set does not contain expected budget item")
}

func graphOwnerSizeOf[T any]() int64 {
	return int64(graphSizeOf[T]())
}

func TestGraphMemoryBudgetConfig(t *testing.T) {
	require.Equal(t, int64(128*1024*1024), New().config.MaxGraphMemoryBytes)
	require.Equal(t, int64(123), New(WithMaxGraphMemoryBytes(123)).config.MaxGraphMemoryBytes)
	require.Panics(t, func() { WithMaxGraphMemoryBytes(0) })
	require.Panics(t, func() { WithMaxGraphMemoryBytes(-2) })
}

func TestGraphMemoryBudgetFixedDefault(t *testing.T) {
	writer := New(WithCompatible(false))
	value := []any{[]any{}, []any{}, []any{}}
	data, err := writer.Serialize(value)
	require.NoError(t, err)

	var out []any
	err = New(WithCompatible(false)).Deserialize(data, &out)
	require.NoError(t, err)
	require.Len(t, out, len(value))
}

func TestGraphBudgetRootKinds(t *testing.T) {
	writer := New(WithCompatible(false))
	values := make([]any, 12000)
	for i := range values {
		values[i] = []any{}
	}
	data, err := writer.Serialize(values)
	require.NoError(t, err)

	var fromBytes []any
	err = New(WithCompatible(false)).Deserialize(data, &fromBytes)
	require.NoError(t, err)
	require.Len(t, fromBytes, len(values))

	var fromStream []any
	err = New(WithCompatible(false)).DeserializeFromReader(bytes.NewReader(data), &fromStream)
	require.NoError(t, err)
	require.Len(t, fromStream, len(values))
}

func TestGraphMemoryBudgetBufferRoots(t *testing.T) {
	writer := New(WithCompatible(false))
	value := []string{"a", "b"}
	data, err := writer.Serialize(value)
	require.NoError(t, err)

	reader := New(WithCompatible(false))
	var fromCallback []string
	err = reader.DeserializeWithCallbackBuffers(NewByteBuffer(data), &fromCallback, nil)
	require.NoError(t, err)
	require.Equal(t, value, fromCallback)

	var fromBuffer []string
	err = reader.DeserializeFrom(NewByteBuffer(data), &fromBuffer)
	require.NoError(t, err)
	require.Equal(t, value, fromBuffer)
}

func TestGraphBudgetOverride(t *testing.T) {
	writer := New(WithCompatible(false))
	values := make([]any, 12000)
	for i := range values {
		values[i] = []any{}
	}
	data, err := writer.Serialize(values)
	require.NoError(t, err)

	var out []any
	err = New(WithCompatible(false), WithMaxGraphMemoryBytes(4*1024*1024)).Deserialize(data, &out)
	require.NoError(t, err)
	require.Len(t, out, len(values))
}

func TestGraphBudgetCumulative(t *testing.T) {
	data, err := New(WithCompatible(false)).Serialize([]any{})
	require.NoError(t, err)
	var empty []any
	err = New(WithCompatible(false), WithMaxGraphMemoryBytes(int64(graphSliceOwnerBytes))).Deserialize(data, &empty)
	require.NoError(t, err)
	require.Empty(t, empty)

	data, err = New(WithCompatible(false)).Serialize(NewSet[int32]())
	require.NoError(t, err)
	var emptySet Set[int32]
	err = New(WithCompatible(false), WithMaxGraphMemoryBytes(int64(graphSetOwnerBytes)-1)).Deserialize(data, &emptySet)
	require.Error(t, err)
	require.Contains(t, err.Error(), "maxGraphMemoryBytes")
	err = New(WithCompatible(false), WithMaxGraphMemoryBytes(int64(graphSetOwnerBytes))).Deserialize(data, &emptySet)
	require.NoError(t, err)
	require.Empty(t, emptySet)

	writer := New(WithCompatible(false))
	require.NoError(t, writer.RegisterStructByName(budgetSiblings{}, "test.BudgetSiblings"))
	data, err = writer.Serialize(&budgetSiblings{A: []string{"a"}, B: []string{"b"}})
	require.NoError(t, err)
	reader := New(WithCompatible(false), WithMaxGraphMemoryBytes(int64(graphSliceOwnerBytes)+int64(stringElementBytes)))
	require.NoError(t, reader.RegisterStructByName(budgetSiblings{}, "test.BudgetSiblings"))
	var out budgetSiblings
	err = reader.Deserialize(data, &out)
	require.Error(t, err)
	require.Contains(t, err.Error(), "maxGraphMemoryBytes")
	required := int64(2 * (graphSliceOwnerBytes + stringElementBytes))
	reader = New(WithCompatible(false), WithMaxGraphMemoryBytes(required))
	require.NoError(t, reader.RegisterStructByName(budgetSiblings{}, "test.BudgetSiblings"))
	require.NoError(t, reader.Deserialize(data, &out))
	require.Equal(t, []string{"a"}, out.A)
	require.Equal(t, []string{"b"}, out.B)
}

func TestGraphBudgetGenericSelfReference(t *testing.T) {
	value := budgetGenericNode[string]{
		Value: "root",
		Children: []budgetGenericNode[string]{
			{Value: "child", Children: []budgetGenericNode[string]{}},
		},
	}
	required := int64(graphSliceOwnerBytes) +
		int64(graphSizeOf[budgetGenericNode[string]]()) +
		int64(graphSliceOwnerBytes)

	writer := New(WithCompatible(false))
	require.NoError(t, writer.RegisterStructByName(value, "test.BudgetGenericNodeString"))
	data, err := writer.Serialize(&value)
	require.NoError(t, err)

	reader := New(WithCompatible(false), WithMaxGraphMemoryBytes(required-1))
	require.NoError(t, reader.RegisterStructByName(value, "test.BudgetGenericNodeString"))
	var out budgetGenericNode[string]
	err = reader.Deserialize(data, &out)
	require.Error(t, err)
	require.Contains(t, err.Error(), "maxGraphMemoryBytes")

	reader = New(WithCompatible(false), WithMaxGraphMemoryBytes(required))
	require.NoError(t, reader.RegisterStructByName(value, "test.BudgetGenericNodeString"))
	require.NoError(t, reader.Deserialize(data, &out))
	require.Equal(t, value, out)
}

func TestGraphMemoryBudgetMapAndOverflow(t *testing.T) {
	data, err := New().Serialize(map[string]string{"k": "v"})
	require.NoError(t, err)
	var out map[string]string
	oneEntryBudget := int64(graphMapOwnerBytes) + int64(graphSizeOf[string]()) + int64(graphSizeOf[string]())
	err = New(WithMaxGraphMemoryBytes(oneEntryBudget-1)).Deserialize(data, &out)
	require.Error(t, err)
	require.Contains(t, err.Error(), "maxGraphMemoryBytes")

	ctx := NewReadContext(false)
	require.False(t, ctx.ReserveGraphMemory(-1))
	require.Contains(t, ctx.CheckError().Error(), "non-negative")
}

func TestGraphBudgetSlices(t *testing.T) {
	data, err := New().Serialize([]string{"a"})
	require.NoError(t, err)
	var stringsOut []string
	err = New(WithMaxGraphMemoryBytes(int64(graphSliceOwnerBytes)+int64(graphSizeOf[string]())-1)).Deserialize(data, &stringsOut)
	require.Error(t, err)
	require.Contains(t, err.Error(), "maxGraphMemoryBytes")

	writer := New()
	require.NoError(t, writer.RegisterStructByName(budgetItem{}, "test.BudgetItem"))
	data, err = writer.Serialize([]budgetItem{{A: 1}})
	require.NoError(t, err)
	reader := New(WithMaxGraphMemoryBytes(int64(graphSliceOwnerBytes) + int64(graphSizeOf[budgetItem]()) - 1))
	require.NoError(t, reader.RegisterStructByName(budgetItem{}, "test.BudgetItem"))
	var items []budgetItem
	err = reader.Deserialize(data, &items)
	require.Error(t, err)
	require.Contains(t, err.Error(), "maxGraphMemoryBytes")
	reader = New(WithMaxGraphMemoryBytes(int64(graphSliceOwnerBytes) + int64(graphSizeOf[budgetItem]())))
	require.NoError(t, reader.RegisterStructByName(budgetItem{}, "test.BudgetItem"))
	require.NoError(t, reader.Deserialize(data, &items))
	require.Equal(t, []budgetItem{{A: 1}}, items)
}

func TestGraphBudgetDynamicStructs(t *testing.T) {
	writer := New(WithCompatible(false))
	require.NoError(t, writer.RegisterStructByName(budgetItem{}, "test.BudgetItem"))
	itemBytes := int64(reflect.TypeOf(budgetItem{}).Size())

	sliceData, err := writer.Serialize([]any{budgetItem{A: 1}})
	require.NoError(t, err)
	sliceBudget := int64(graphSliceOwnerBytes) + int64(reflect.TypeOf([]any{}).Elem().Size())
	reader := New(WithCompatible(false), WithMaxGraphMemoryBytes(sliceBudget))
	require.NoError(t, reader.RegisterStructByName(budgetItem{}, "test.BudgetItem"))
	var sliceOut []any
	err = reader.Deserialize(sliceData, &sliceOut)
	require.Error(t, err)
	require.Contains(t, err.Error(), "maxGraphMemoryBytes")
	reader = New(WithCompatible(false), WithMaxGraphMemoryBytes(sliceBudget+itemBytes))
	require.NoError(t, reader.RegisterStructByName(budgetItem{}, "test.BudgetItem"))
	require.NoError(t, reader.Deserialize(sliceData, &sliceOut))
	requireBudgetItemValue(t, sliceOut[0], 1)

	mapData, err := writer.Serialize(map[string]any{"k": budgetItem{A: 2}})
	require.NoError(t, err)
	mapType := reflect.TypeOf(map[string]any{})
	mapBudget := int64(graphMapOwnerBytes) + int64(mapType.Key().Size()) + int64(mapType.Elem().Size())
	reader = New(WithCompatible(false), WithMaxGraphMemoryBytes(mapBudget))
	require.NoError(t, reader.RegisterStructByName(budgetItem{}, "test.BudgetItem"))
	var mapOut map[string]any
	err = reader.Deserialize(mapData, &mapOut)
	require.Error(t, err)
	require.Contains(t, err.Error(), "maxGraphMemoryBytes")
	reader = New(WithCompatible(false), WithMaxGraphMemoryBytes(mapBudget+itemBytes))
	require.NoError(t, reader.RegisterStructByName(budgetItem{}, "test.BudgetItem"))
	require.NoError(t, reader.Deserialize(mapData, &mapOut))
	requireBudgetItemValue(t, mapOut["k"], 2)

	set := NewSet[any]()
	set.Add(budgetItem{A: 3})
	setData, err := writer.Serialize(set)
	require.NoError(t, err)
	setType := reflect.TypeOf(Set[any]{})
	setBudget := int64(graphSetOwnerBytes) + int64(setType.Key().Size()) + int64(setType.Elem().Size())
	reader = New(WithCompatible(false), WithMaxGraphMemoryBytes(setBudget))
	require.NoError(t, reader.RegisterStructByName(budgetItem{}, "test.BudgetItem"))
	var setOut Set[any]
	err = reader.Deserialize(setData, &setOut)
	require.Error(t, err)
	require.Contains(t, err.Error(), "maxGraphMemoryBytes")
	reader = New(WithCompatible(false), WithMaxGraphMemoryBytes(setBudget+itemBytes))
	require.NoError(t, reader.RegisterStructByName(budgetItem{}, "test.BudgetItem"))
	require.NoError(t, reader.Deserialize(setData, &setOut))
	requireSetHasBudgetItem(t, setOut, 3)

	mixedSet := NewSet[any]()
	mixedSet.Add(budgetItem{A: 4}, "leaf")
	mixedSetData, err := writer.Serialize(mixedSet)
	require.NoError(t, err)
	mixedSetBudget := int64(graphSetOwnerBytes) + 2*(int64(setType.Key().Size())+int64(setType.Elem().Size()))
	reader = New(WithCompatible(false), WithMaxGraphMemoryBytes(mixedSetBudget))
	require.NoError(t, reader.RegisterStructByName(budgetItem{}, "test.BudgetItem"))
	var mixedSetOut Set[any]
	err = reader.Deserialize(mixedSetData, &mixedSetOut)
	require.Error(t, err)
	require.Contains(t, err.Error(), "maxGraphMemoryBytes")
	reader = New(WithCompatible(false), WithMaxGraphMemoryBytes(mixedSetBudget+itemBytes))
	require.NoError(t, reader.RegisterStructByName(budgetItem{}, "test.BudgetItem"))
	require.NoError(t, reader.Deserialize(mixedSetData, &mixedSetOut))
	requireSetHasBudgetItem(t, mixedSetOut, 4)
}

func TestGraphMemoryBudgetStructOwners(t *testing.T) {
	writer := New(WithCompatible(false))
	require.NoError(t, writer.RegisterStructByName(budgetItem{}, "test.BudgetItem"))
	data, err := writer.Serialize(&budgetItem{A: 7})
	require.NoError(t, err)

	required := graphOwnerSizeOf[budgetItem]()
	reader := New(WithCompatible(false), WithMaxGraphMemoryBytes(required-1))
	require.NoError(t, reader.RegisterStructByName(budgetItem{}, "test.BudgetItem"))
	var out *budgetItem
	err = reader.Deserialize(data, &out)
	require.Error(t, err)
	require.Contains(t, err.Error(), "maxGraphMemoryBytes")

	reader = New(WithCompatible(false), WithMaxGraphMemoryBytes(required))
	require.NoError(t, reader.RegisterStructByName(budgetItem{}, "test.BudgetItem"))
	require.NoError(t, reader.Deserialize(data, &out))
	require.Equal(t, int32(7), out.A)

	reader = New(WithCompatible(false), WithMaxGraphMemoryBytes(1))
	require.NoError(t, reader.RegisterStructByName(budgetItem{}, "test.BudgetItem"))
	var outValue budgetItem
	require.NoError(t, reader.Deserialize(data, &outValue))
	require.Equal(t, int32(7), outValue.A)

	reader = New(WithCompatible(false), WithMaxGraphMemoryBytes(1))
	require.NoError(t, reader.RegisterStructByName(budgetItem{}, "test.BudgetItem"))
	require.NoError(t, reader.DeserializeFromReader(bytes.NewReader(data), &outValue))
	require.Equal(t, int32(7), outValue.A)

	reader = New(WithCompatible(false), WithMaxGraphMemoryBytes(1))
	require.NoError(t, reader.RegisterStructByName(budgetItem{}, "test.BudgetItem"))
	require.NoError(t, reader.DeserializeFromStream(NewInputStream(bytes.NewReader(data)), &outValue))
	require.Equal(t, int32(7), outValue.A)
}

func TestGraphBudgetSkipsDense(t *testing.T) {
	f := New(WithMaxGraphMemoryBytes(1))

	stringData, err := New().Serialize(strings.Repeat("x", 128))
	require.NoError(t, err)
	var s string
	require.NoError(t, f.Deserialize(stringData, &s))
	require.Len(t, s, 128)

	bytesData, err := New().Serialize([]byte{1, 2, 3, 4})
	require.NoError(t, err)
	var b []byte
	require.NoError(t, f.Deserialize(bytesData, &b))
	require.Equal(t, []byte{1, 2, 3, 4}, b)

	intsData, err := New().Serialize([]int32{1, 2, 3, 4})
	require.NoError(t, err)
	var ints []int32
	require.NoError(t, f.Deserialize(intsData, &ints))
	require.Equal(t, []int32{1, 2, 3, 4}, ints)
}

func TestGraphBudgetFixedArray(t *testing.T) {
	data, err := New(WithCompatible(false)).Serialize([1]string{"value"})
	require.NoError(t, err)

	var out [1]string
	err = New(WithCompatible(false), WithMaxGraphMemoryBytes(1)).Deserialize(data, &out)
	require.NoError(t, err)
	require.Equal(t, [1]string{"value"}, out)
}

func TestGraphBudgetByteChecks(t *testing.T) {
	buf := NewByteBuffer(nil)
	buf.WriteByte_(ProtocolVersion2Flag | XLangFlag)
	buf.WriteInt8(NotNullValueFlag)
	buf.WriteUint8(uint8(LIST))
	buf.WriteLength(1024)
	buf.WriteInt8(int8(CollectionIsSameType))
	buf.WriteUint8(uint8(STRING))

	var stringsOut []string
	err := New(WithMaxGraphMemoryBytes(8*1024*1024)).Deserialize(buf.Bytes(), &stringsOut)
	require.Error(t, err)
	require.Contains(t, err.Error(), "buffer out of bound")

	buf = NewByteBuffer(nil)
	buf.WriteByte_(ProtocolVersion2Flag | XLangFlag)
	buf.WriteInt8(NotNullValueFlag)
	buf.WriteUint8(uint8(INT32_ARRAY))
	buf.WriteLength(4096)

	var ints []int32
	err = New(WithMaxGraphMemoryBytes(8*1024*1024)).Deserialize(buf.Bytes(), &ints)
	require.Error(t, err)
	require.Contains(t, err.Error(), "buffer out of bound")
}
