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
	"fmt"
	"reflect"
)

const (
	CollectionDefaultFlag          = 0b0000
	CollectionTrackingRef          = 0b0001
	CollectionHasNull              = 0b0010
	CollectionIsDeclElementType    = 0b0100
	CollectionIsSameType           = 0b1000
	CollectionDeclSameType         = CollectionIsSameType | CollectionIsDeclElementType
	unbackedContainerCheckInterval = 1024
)

func checkUnbackedContainerAllocation(ctx *ReadContext, count int) bool {
	required := int64(count) - ctx.remainingUnbackedContainerItems
	if required <= 0 {
		return true
	}
	return ctx.Buffer().CheckReadable(int(required), ctx.Err())
}

func needsElemTypeInfo(typeID TypeId) bool {
	switch typeID {
	case STRUCT, TYPED_STRUCT, COMPATIBLE_STRUCT, NAMED_STRUCT, EXT, TYPED_EXT, NAMED_EXT:
		return true
	default:
		return false
	}
}

// writeSliceRefAndType handles reference and type writing for slice serializers.
// Returns true if the value was already written (nil or ref), false if data should be written.
func writeSliceRefAndType(ctx *WriteContext, refMode RefMode, writeType bool, value reflect.Value, typeId TypeId) bool {
	switch refMode {
	case RefModeTracking:
		if value.Kind() == reflect.Slice && value.IsNil() {
			ctx.Buffer().WriteInt8(NullFlag)
			return true
		}
		refWritten, err := ctx.RefResolver().WriteRefOrNull(ctx.Buffer(), value)
		if err != nil {
			ctx.SetError(FromError(err))
			return true
		}
		if refWritten {
			return true
		}
	case RefModeNullOnly:
		if value.Kind() == reflect.Slice && value.IsNil() {
			ctx.Buffer().WriteInt8(NullFlag)
			return true
		}
		ctx.Buffer().WriteInt8(NotNullValueFlag)
	}
	if writeType {
		ctx.Buffer().WriteUint8(uint8(typeId))
	}
	return false
}

// readSliceOrArrayRef handles null and reference framing for LIST wire values.
// Array targets publish a slice view so back-references share caller-owned storage.
func readSliceOrArrayRef(ctx *ReadContext, refMode RefMode, value reflect.Value) bool {
	buf := ctx.Buffer()
	ctxErr := ctx.Err()
	switch refMode {
	case RefModeTracking:
		refID, refErr := ctx.RefResolver().TryPreserveRefId(buf)
		if refErr != nil {
			ctx.SetError(FromError(refErr))
			return true
		}
		if refID < int32(NotNullValueFlag) {
			if refID == int32(NullFlag) {
				return true
			}
			obj := ctx.RefResolver().GetReadObject(refID)
			if !obj.IsValid() {
				ctx.SetError(InvalidRefIdError(refID))
				return true
			}
			if value.Kind() != reflect.Array {
				assignReadRef(ctx, refID, value)
				return true
			}
			if obj.Kind() != reflect.Array && obj.Kind() != reflect.Slice {
				ctx.SetError(DeserializationErrorf("array reference owner must be an array or slice, got %v", obj.Kind()))
				return true
			}
			if obj.Len() != value.Len() {
				ctx.SetError(DeserializationErrorf("array reference owner length %d does not match target length %d", obj.Len(), value.Len()))
				return true
			}
			if obj.Type().Elem() != value.Type().Elem() {
				ctx.SetError(DeserializationErrorf("array reference owner element type %v does not match target element type %v", obj.Type().Elem(), value.Type().Elem()))
				return true
			}
			reflect.Copy(value, obj)
			return true
		}
		if refID >= 0 && value.Kind() == reflect.Array {
			if !value.CanAddr() {
				ctx.SetError(DeserializationErrorf("array reference target %v is not addressable", value.Type()))
				return true
			}
			if !publishReadRef(ctx, refID, value.Slice(0, value.Len())) {
				return true
			}
		}
	case RefModeNullOnly:
		flag := buf.ReadInt8(ctxErr)
		if flag == NullFlag {
			return true
		}
	}
	return false
}

// readSliceRefAndType handles reference and type reading for slice serializers.
// Returns (true, 0) if a reference was resolved (value already set).
// Returns (false, typeId) if data should be written and typeId was read (if readType=true).
func readSliceRefAndType(ctx *ReadContext, refMode RefMode, readType bool, value reflect.Value) (bool, uint32) {
	done := readSliceOrArrayRef(ctx, refMode, value)
	if done || ctx.HasError() {
		return true, 0
	}
	var typeId uint32
	if readType {
		typeId = uint32(ctx.Buffer().ReadUint8(ctx.Err()))
	}
	return false, typeId
}

// Helper function to check if a value is null/nil
func isNull(v reflect.Value) bool {
	// Zero value (Invalid kind) is considered null
	if !v.IsValid() {
		return true
	}
	switch v.Kind() {
	case reflect.Ptr, reflect.Interface, reflect.Slice, reflect.Map, reflect.Func:
		return v.IsNil() // Check if reference types are nil
	default:
		return false // Value types are never null
	}
}

func publishOuterSliceRef(ctx *ReadContext, refMode RefMode, value reflect.Value) {
	// Publish only after ReadData installs the final slice header. Even a zero-length
	// owner must consume its pending ID so a following back-reference can resolve it.
	if refMode == RefModeTracking && value.Kind() == reflect.Slice && !ctx.HasError() {
		ctx.RefResolver().Reference(value)
	}
}

// sliceSerializer serialize a slice whose elem is not an interface or pointer to interface.
// Use newSliceSerializer to create instances with proper type validation.
// This serializer uses LIST protocol for non-primitive element types.
type sliceSerializer struct {
	type_          reflect.Type
	elemSerializer Serializer
	elemTypeInfo   *TypeInfo
	referencable   bool
	elemBytes      int
	maxLength      int64
}

// newSliceSerializer creates a sliceSerializer for slices with concrete element types.
// It returns an error if the element type is an interface, pointer to interface, or a built-in primitive type.
// Built-in primitive numeric types (bool, int8, int16, int32, int64, uint8, float32, float64) must use
// dedicated primitive slice serializers that use ARRAY protocol (binary size + binary).
func newSliceSerializer(type_ reflect.Type, elemSerializer Serializer, xlang bool) (*sliceSerializer, error) {
	elem := type_.Elem()
	if elem.Kind() == reflect.Interface {
		return nil, fmt.Errorf("sliceSerializer does not support interface element type: %v", type_)
	}
	if elem.Kind() == reflect.Ptr && elem.Elem().Kind() == reflect.Interface {
		return nil, fmt.Errorf("sliceSerializer does not support pointer to interface element type: %v", type_)
	}
	// Built-in primitive numeric types must use dedicated primitive slice serializers (ARRAY protocol)
	if isBuiltinPrimitiveElem(elem) {
		switch elem.Kind() {
		case reflect.Bool, reflect.Int8, reflect.Int16, reflect.Int32, reflect.Int64,
			reflect.Uint8, reflect.Float32, reflect.Float64:
			return nil, fmt.Errorf("sliceSerializer does not support primitive element type %v: use dedicated primitive slice serializer", type_)
		}
	}
	elemBytes := int(elem.Size())
	return &sliceSerializer{
		type_:          type_,
		elemSerializer: elemSerializer,
		referencable:   isRefType(elem, xlang),
		elemBytes:      elemBytes,
		maxLength:      maxGraphCount(elemBytes),
	}, nil
}

func (s *sliceSerializer) WriteData(ctx *WriteContext, value reflect.Value) {
	s.writeDataWithGenerics(ctx, value, false)
}

func (s *sliceSerializer) writeDataWithGenerics(ctx *WriteContext, value reflect.Value, hasGenerics bool) {
	length := value.Len()
	buf := ctx.Buffer()

	// WriteData length
	buf.WriteVarUint32(uint32(length))
	if length == 0 {
		return
	}

	elemType := s.type_.Elem()
	elemTypeInfo := s.elemTypeInfo
	if elemTypeInfo == nil {
		elemTypeInfo, _ = ctx.TypeResolver().getOrCreateTypeInfoByType(elemType)
		s.elemTypeInfo = elemTypeInfo
	}
	elemDeclared := hasGenerics
	if elemDeclared && elemTypeInfo != nil && needsElemTypeInfo(TypeId(elemTypeInfo.TypeID)) {
		elemDeclared = false
	}

	// Determine collection flags. User/ext elements still write TypeInfo so
	// nested compatible struct readers can classify the element schema.
	collectFlag := CollectionIsSameType
	if elemDeclared {
		collectFlag |= CollectionIsDeclElementType
	}
	hasNull := false
	isPointerElem := elemType.Kind() == reflect.Ptr

	// Check for null values first (only applicable for pointer element types)
	if isPointerElem {
		for i := 0; i < length; i++ {
			elem := value.Index(i)
			if elem.IsNil() {
				hasNull = true
				break
			}
		}
	}

	if hasNull {
		collectFlag |= CollectionHasNull
	}
	trackRefs := ctx.TrackRef() && s.referencable
	if trackRefs {
		collectFlag |= CollectionTrackingRef
	}
	buf.WriteInt8(int8(collectFlag))

	// Write element type info unless the element schema fully declares it.
	if !elemDeclared {
		ctx.TypeResolver().WriteTypeInfo(buf, elemTypeInfo, ctx.Err())
	}

	// WriteData elements
	trackRefs = (collectFlag & CollectionTrackingRef) != 0
	elemRefMode := RefModeNone
	if trackRefs {
		elemRefMode = RefModeTracking
	}

	// Serialize elements with ref tracking or nulls handling
	declaredGenericDispatch := hasGenerics && serializerNeedsGenericDispatch(s.elemSerializer)
	if !trackRefs && !hasNull {
		if declaredGenericDispatch {
			for i := 0; i < length; i++ {
				s.elemSerializer.Write(ctx, RefModeNone, false, true, value.Index(i))
				if ctx.HasError() {
					return
				}
			}
		} else {
			for i := 0; i < length; i++ {
				s.elemSerializer.WriteData(ctx, value.Index(i))
				if ctx.HasError() {
					return
				}
			}
		}
		return
	}

	for i := 0; i < length; i++ {
		elem := value.Index(i)

		// Handle null values (only for pointer element types)
		if hasNull && elem.IsNil() {
			if trackRefs {
				// When tracking refs, the element serializer will write the null flag
				s.elemSerializer.Write(ctx, elemRefMode, false, false, elem)
			} else {
				buf.WriteInt8(NullFlag)
			}
			continue
		}

		if trackRefs {
			// Use Write with ref tracking enabled
			// The element serializer will handle writing ref flags
			s.elemSerializer.Write(ctx, elemRefMode, false, declaredGenericDispatch, elem)
		} else if hasNull {
			// When hasNull is set but trackRefs is not, write NotNullValueFlag before data
			buf.WriteInt8(NotNullValueFlag)
			if declaredGenericDispatch {
				s.elemSerializer.Write(ctx, RefModeNone, false, true, elem)
			} else {
				s.elemSerializer.WriteData(ctx, elem)
			}
		} else {
			// No ref tracking and no nulls: directly write data
			if declaredGenericDispatch {
				s.elemSerializer.Write(ctx, RefModeNone, false, true, elem)
			} else {
				s.elemSerializer.WriteData(ctx, elem)
			}
		}
		if ctx.HasError() {
			return
		}
	}
}

func (s *sliceSerializer) Write(ctx *WriteContext, refMode RefMode, writeType bool, hasGenerics bool, value reflect.Value) {
	done := writeSliceRefAndType(ctx, refMode, writeType, value, LIST)
	if done || ctx.HasError() {
		return
	}
	s.writeDataWithGenerics(ctx, value, hasGenerics)
}

func (s *sliceSerializer) Read(ctx *ReadContext, refMode RefMode, readType bool, hasGenerics bool, value reflect.Value) {
	done, typeId := readSliceRefAndType(ctx, refMode, readType, value)
	if done || ctx.HasError() {
		return
	}
	if readType && typeId != uint32(LIST) {
		ctx.SetError(DeserializationErrorf("slice type mismatch: expected LIST (%d), got %d", LIST, typeId))
		return
	}
	s.ReadData(ctx, value)
}

func (s *sliceSerializer) ReadWithTypeInfo(ctx *ReadContext, refMode RefMode, typeInfo *TypeInfo, value reflect.Value) {
	// typeInfo is already read, don't read it again
	s.Read(ctx, refMode, false, false, value)
}

func (s *sliceSerializer) ReadData(ctx *ReadContext, value reflect.Value) {
	if ctx.HasError() || !ctx.enterDepth() {
		return
	}
	buf := ctx.Buffer()
	ctxErr := ctx.Err()
	length := ctx.ReadCollectionLength()
	if ctx.HasError() {
		return
	}
	isArrayType := value.Type().Kind() == reflect.Array
	if isArrayType && length != value.Len() {
		ctx.SetError(DeserializationErrorf("array length %d does not match serialized length %d", value.Len(), length))
		return
	}

	if !isArrayType {
		if length < 0 {
			ctx.SetError(DeserializationErrorf("negative graph element count: %d", length))
			return
		}
		if int64(length) > s.maxLength {
			ctx.SetError(DeserializationErrorf("graph memory estimate overflows: length=%d elementBytes=%d", length, s.elemBytes))
			return
		}
		if !ctx.ReserveGraphMemory(int64(graphSliceOwnerBytes) + int64(length)*int64(s.elemBytes)) {
			return
		}
	}
	if length == 0 {
		if !isArrayType {
			value.Set(reflect.MakeSlice(value.Type(), 0, 0))
			ctx.RefResolver().Reference(value)
		}
		ctx.decDepth()
		return
	}

	// ReadData collection flags
	collectFlag := buf.ReadInt8(ctxErr)
	if ctx.HasError() {
		return
	}

	elemSerializer := s.elemSerializer

	// ReadData element type info if present in buffer.
	if (collectFlag & CollectionIsSameType) != 0 {
		if (collectFlag & CollectionIsDeclElementType) == 0 {
			elemType := value.Type().Elem()
			typeID := uint32(buf.ReadUint8(ctxErr))
			if ctxErr.HasError() {
				return
			}
			elemTypeInfo := ctx.TypeResolver().readTypeInfoWithTypeID(
				buf, typeID, elemType, ctxErr)
			elemSerializer = serializerForConcreteType(elemType, elemTypeInfo, ctxErr)
			if ctxErr.HasError() {
				return
			}
			_, elemSerializer = wrapMapSerializerIfNeeded(
				ctx, elemType, elemTypeInfo.Type, elemSerializer, elemTypeInfo.ValueBytes)
			if ctx.HasError() {
				return
			}
			if elemType.Kind() != reflect.Ptr {
				if ptrSer, ok := elemSerializer.(*ptrToValueSerializer); ok {
					elemSerializer = ptrSer.valueSerializer
				}
			}
		}
	}
	if ctx.HasError() {
		return
	}

	// IMPORTANT: collection readers must obey the TRACKING_REF bit written on the
	// wire, not whatever the local field annotation or inferred Go type would
	// prefer. Shared xlang tests intentionally deserialize a payload written with
	// one ref policy and then reserialize with another. DO NOT REMOVE this
	// comment during cleanup or refactors.
	trackRefs := (collectFlag & CollectionTrackingRef) != 0
	hasNull := (collectFlag & CollectionHasNull) != 0
	declaredGenericDispatch := (collectFlag&CollectionIsDeclElementType) != 0 && serializerNeedsGenericDispatch(elemSerializer)
	elementReadAlwaysAdvances := trackRefs || hasNull || serializerReadDataAlwaysAdvances(elemSerializer)

	// Handle slice vs array allocation
	if !isArrayType {
		if elementReadAlwaysAdvances {
			if !buf.CheckReadable(length, ctxErr) {
				return
			}
		} else if !checkUnbackedContainerAllocation(ctx, length) {
			return
		}
		// For slices, allocate or resize as needed
		if value.Cap() < length {
			value.Set(reflect.MakeSlice(value.Type(), length, length))
		} else if value.Len() < length {
			value.Set(value.Slice(0, length))
		}
	}
	if !isArrayType {
		ctx.RefResolver().Reference(value)
	}

	elemRefMode := RefModeNone
	if trackRefs {
		elemRefMode = RefModeTracking
	}

	if !trackRefs && !hasNull {
		if declaredGenericDispatch {
			if !elementReadAlwaysAdvances {
				checkpoint := buf.logicalReaderIndex()
				for i := 0; i < length; i++ {
					elem := value.Index(i)
					elemSerializer.Read(ctx, RefModeNone, false, true, elem)
					if ctx.HasError() {
						return
					}
					if (i+1)&(unbackedContainerCheckInterval-1) == 0 {
						if !ctx.settleUnbackedContainerItems(unbackedContainerCheckInterval, checkpoint) {
							return
						}
						checkpoint = buf.logicalReaderIndex()
					}
				}
				if tail := length & (unbackedContainerCheckInterval - 1); tail != 0 {
					if !ctx.settleUnbackedContainerItems(tail, checkpoint) {
						return
					}
				}
				ctx.decDepth()
				return
			}
			for i := 0; i < length; i++ {
				elem := value.Index(i)
				elemSerializer.Read(ctx, RefModeNone, false, true, elem)
				if ctx.HasError() {
					return
				}
			}
		} else {
			if !elementReadAlwaysAdvances {
				checkpoint := buf.logicalReaderIndex()
				for i := 0; i < length; i++ {
					elem := value.Index(i)
					elemSerializer.ReadData(ctx, elem)
					if ctx.HasError() {
						return
					}
					if (i+1)&(unbackedContainerCheckInterval-1) == 0 {
						if !ctx.settleUnbackedContainerItems(unbackedContainerCheckInterval, checkpoint) {
							return
						}
						checkpoint = buf.logicalReaderIndex()
					}
				}
				if tail := length & (unbackedContainerCheckInterval - 1); tail != 0 {
					if !ctx.settleUnbackedContainerItems(tail, checkpoint) {
						return
					}
				}
				ctx.decDepth()
				return
			}
			for i := 0; i < length; i++ {
				elem := value.Index(i)
				elemSerializer.ReadData(ctx, elem)
				if ctx.HasError() {
					return
				}
			}
		}
		ctx.decDepth()
		return
	}

	// Slow path: general deserialization with ref tracking or nulls
	for i := 0; i < length; i++ {
		elem := value.Index(i)

		if trackRefs {
			// When trackRefs is true, elemSerializer will read the ref flag via TryPreserveRefId
			// For pointer types, elemSerializer will handle allocation and reference tracking
			elemSerializer.Read(ctx, elemRefMode, false, declaredGenericDispatch, elem)
		} else if hasNull {
			// When hasNull is set, read a flag byte for each element:
			// - NullFlag (-3) for null elements
			// - NotNullValueFlag (-1) + data for non-null elements
			refFlag := buf.ReadInt8(ctxErr)
			if refFlag == NullFlag {
				// Element is null, leave slice element as nil (zero value)
				continue
			}
			// refFlag should be NotNullValueFlag, now read the actual data
			if declaredGenericDispatch {
				elemSerializer.Read(ctx, RefModeNone, false, true, elem)
			} else {
				elemSerializer.ReadData(ctx, elem)
			}
		} else {
			// No ref tracking and no nulls: directly read data
			if declaredGenericDispatch {
				elemSerializer.Read(ctx, RefModeNone, false, true, elem)
			} else {
				elemSerializer.ReadData(ctx, elem)
			}
		}
		if ctx.HasError() {
			return
		}
	}
	ctx.decDepth()
}
