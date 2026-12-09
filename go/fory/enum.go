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
	"math"
	"reflect"
)

// EnumMarker marks Go numeric enum types so unregistered enums serialize as Fory ENUM
// ordinals rather than ordinary named integer types.
type EnumMarker interface {
	ForyEnumMarker()
}

// enumSerializer serializes Go enum types (which are typically int-based types)
// For xlang serialization, enums are written as VarUint32Small7 of their ordinal value
type enumSerializer struct {
	type_  reflect.Type
	typeID uint32 // Full type ID including user ID
}

func (s *enumSerializer) WriteData(ctx *WriteContext, value reflect.Value) {
	// Convert the enum value to its integer ordinal
	var ordinal uint32
	switch value.Kind() {
	case reflect.Int, reflect.Int8, reflect.Int16, reflect.Int32, reflect.Int64:
		v := value.Int()
		if v < 0 || v > math.MaxUint32 {
			ctx.SetError(SerializationErrorf("enum value %d out of uint32 ordinal range", v))
			return
		}
		ordinal = uint32(v)
	case reflect.Uint, reflect.Uint8, reflect.Uint16, reflect.Uint32, reflect.Uint64:
		v := value.Uint()
		if v > math.MaxUint32 {
			ctx.SetError(SerializationErrorf("enum value %d out of uint32 ordinal range", v))
			return
		}
		ordinal = uint32(v)
	default:
		ctx.SetError(SerializationErrorf("enum serializer: unsupported kind %v", value.Kind()))
		return
	}
	ctx.buffer.WriteVarUint32Small7(ordinal)
}

func (s *enumSerializer) Write(ctx *WriteContext, refMode RefMode, writeType bool, hasGenerics bool, value reflect.Value) {
	if refMode != RefModeNone {
		ctx.buffer.WriteInt8(NotNullValueFlag)
	}
	if writeType {
		// For NAMED_ENUM, need to write type info including namespace and typename meta strings
		typeInfo, err := ctx.TypeResolver().GetTypeInfo(value, true)
		if err != nil {
			ctx.SetError(FromError(err))
			return
		}
		ctx.TypeResolver().WriteTypeInfo(ctx.buffer, typeInfo, ctx.Err())
	}
	s.WriteData(ctx, value)
}

func (s *enumSerializer) ReadData(ctx *ReadContext, value reflect.Value) {
	err := ctx.Err()
	ordinal := ctx.buffer.ReadVarUint32Small7(err)
	if ctx.HasError() {
		return
	}

	// Set the value based on the underlying kind
	switch value.Kind() {
	case reflect.Int, reflect.Int8, reflect.Int16, reflect.Int32, reflect.Int64:
		value.SetInt(int64(ordinal))
	case reflect.Uint, reflect.Uint8, reflect.Uint16, reflect.Uint32, reflect.Uint64:
		value.SetUint(uint64(ordinal))
	default:
		ctx.SetError(DeserializationErrorf("enum serializer: unsupported kind %v", value.Kind()))
	}
}

func (s *enumSerializer) Read(ctx *ReadContext, refMode RefMode, readType bool, hasGenerics bool, value reflect.Value) {
	err := ctx.Err()
	if refMode != RefModeNone {
		if ctx.buffer.ReadInt8(err) == NullFlag {
			return
		}
	}
	if readType {
		typeID := uint32(ctx.buffer.ReadUint8(err))
		if ctx.HasError() {
			return
		}
		internalID := TypeId(typeID)
		if !isEnumTypeId(internalID) {
			ctx.SetError(TypeMismatchError(internalID, ENUM))
			return
		}
		typeInfo := ctx.TypeResolver().readTypeInfoWithTypeID(ctx.buffer, typeID, s.type_, err)
		if ctx.HasError() {
			return
		}
		if typeInfo == nil || typeInfo.Type != s.type_ {
			var actualType reflect.Type
			if typeInfo != nil {
				actualType = typeInfo.Type
			}
			ctx.SetError(DeserializationErrorf("enum type mismatch: expected %v, got %v", s.type_, actualType))
			return
		}
	}
	if ctx.HasError() {
		return
	}
	s.ReadData(ctx, value)
}

func (s *enumSerializer) ReadWithTypeInfo(ctx *ReadContext, refMode RefMode, typeInfo *TypeInfo, value reflect.Value) {
	s.Read(ctx, refMode, false, false, value)
}

func (s *enumSerializer) GetType() reflect.Type {
	return s.type_
}
