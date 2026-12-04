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
	"errors"
	"fmt"
	"hash/fnv"
	"reflect"
	"strings"
	"time"
	"unsafe"

	"github.com/apache/fory/go/fory/v2/bfloat16"
	"github.com/apache/fory/go/fory/v2/float16"
	"github.com/apache/fory/go/fory/v2/meta"
)

// typePointer extracts the underlying pointer from a reflect.Type for fast cache lookup
// reflect.Type is actually an interface containing a *rtype pointer
func typePointer(t reflect.Type) uintptr {
	// reflect.Type is an interface, and the concrete type is *rtype
	// We use unsafe to extract the data pointer for O(1) cache lookup
	type iface struct {
		_    uintptr // type pointer (itab)
		data uintptr // data pointer (*rtype)
	}
	return (*iface)(unsafe.Pointer(&t)).data
}

const (
	NotSupportCrossLanguage = 0
	useStringValue          = 0
	useStringId             = 1
	SMALL_STRING_THRESHOLD  = 16
	// 0xffffffff is reserved for "unset".
	maxUserTypeID         uint32 = 0xfffffffe
	invalidUserTypeID     uint32 = 0xffffffff
	internalTypeIDLimit          = 0xFF
	minRemoteTypeDefLimit        = 8192
	// Distinct remote logical types are attacker-controlled, so their bound cannot
	// grow with the number of keys already accepted.
	maxRemoteTypeKeys = 8192
)

var (
	interfaceType = reflect.TypeOf((*any)(nil)).Elem()
	stringType    = reflect.TypeOf((*string)(nil)).Elem()
	// Make compilation support tinygo
	stringPtrType = reflect.TypeOf((*string)(nil))
	//stringPtrType      = reflect.TypeOf((**string)(nil)).Elem()
	stringSliceType      = reflect.TypeOf((*[]string)(nil)).Elem()
	byteSliceType        = reflect.TypeOf((*[]byte)(nil)).Elem()
	boolSliceType        = reflect.TypeOf((*[]bool)(nil)).Elem()
	int8SliceType        = reflect.TypeOf((*[]int8)(nil)).Elem()
	int16SliceType       = reflect.TypeOf((*[]int16)(nil)).Elem()
	int32SliceType       = reflect.TypeOf((*[]int32)(nil)).Elem()
	int64SliceType       = reflect.TypeOf((*[]int64)(nil)).Elem()
	intSliceType         = reflect.TypeOf((*[]int)(nil)).Elem()
	uintSliceType        = reflect.TypeOf((*[]uint)(nil)).Elem()
	uint16SliceType      = reflect.TypeOf((*[]uint16)(nil)).Elem()
	uint32SliceType      = reflect.TypeOf((*[]uint32)(nil)).Elem()
	uint64SliceType      = reflect.TypeOf((*[]uint64)(nil)).Elem()
	float32SliceType     = reflect.TypeOf((*[]float32)(nil)).Elem()
	float64SliceType     = reflect.TypeOf((*[]float64)(nil)).Elem()
	float16SliceType     = reflect.TypeOf((*[]float16.Float16)(nil)).Elem()
	bfloat16SliceType    = reflect.TypeOf((*[]bfloat16.BFloat16)(nil)).Elem()
	interfaceSliceType   = reflect.TypeOf((*[]any)(nil)).Elem()
	interfaceMapType     = reflect.TypeOf((*map[any]any)(nil)).Elem()
	stringStringMapType  = reflect.TypeOf((*map[string]string)(nil)).Elem()
	stringInt64MapType   = reflect.TypeOf((*map[string]int64)(nil)).Elem()
	stringIntMapType     = reflect.TypeOf((*map[string]int)(nil)).Elem()
	stringFloat64MapType = reflect.TypeOf((*map[string]float64)(nil)).Elem()
	stringBoolMapType    = reflect.TypeOf((*map[string]bool)(nil)).Elem()
	int32Int32MapType    = reflect.TypeOf((*map[int32]int32)(nil)).Elem()
	int64Int64MapType    = reflect.TypeOf((*map[int64]int64)(nil)).Elem()
	intIntMapType        = reflect.TypeOf((*map[int]int)(nil)).Elem()
	emptyStructType      = reflect.TypeOf((*struct{})(nil)).Elem()
	boolType             = reflect.TypeOf((*bool)(nil)).Elem()
	byteType             = reflect.TypeOf((*byte)(nil)).Elem()
	uint8Type            = reflect.TypeOf((*uint8)(nil)).Elem()
	uint16Type           = reflect.TypeOf((*uint16)(nil)).Elem()
	uint32Type           = reflect.TypeOf((*uint32)(nil)).Elem()
	uint64Type           = reflect.TypeOf((*uint64)(nil)).Elem()
	uintType             = reflect.TypeOf((*uint)(nil)).Elem()
	int8Type             = reflect.TypeOf((*int8)(nil)).Elem()
	int16Type            = reflect.TypeOf((*int16)(nil)).Elem()
	int32Type            = reflect.TypeOf((*int32)(nil)).Elem()
	int64Type            = reflect.TypeOf((*int64)(nil)).Elem()
	intType              = reflect.TypeOf((*int)(nil)).Elem()
	float32Type          = reflect.TypeOf((*float32)(nil)).Elem()
	float64Type          = reflect.TypeOf((*float64)(nil)).Elem()
	float16Type          = reflect.TypeOf((*float16.Float16)(nil)).Elem()
	bfloat16Type         = reflect.TypeOf((*bfloat16.BFloat16)(nil)).Elem()
	dateType             = reflect.TypeOf((*Date)(nil)).Elem()
	timestampType        = reflect.TypeOf((*time.Time)(nil)).Elem()
	durationType         = reflect.TypeOf((*time.Duration)(nil)).Elem()
	decimalType          = reflect.TypeOf((*Decimal)(nil)).Elem()
	genericSetType       = reflect.TypeOf((*Set[any])(nil)).Elem()
)

func joinRegisteredName(namespace, typeName string) string {
	if namespace == "" {
		return typeName
	}
	return namespace + "." + typeName
}

type adaptedTypeEntry struct {
	headerHash uint64
	typeInfo   *TypeInfo
}

type unboundTargetQuotaKey struct {
	targetPtr uintptr
}

type TypeInfo struct {
	Type          reflect.Type
	FullNameBytes []byte
	PkgPathBytes  *MetaStringBytes
	NameBytes     *MetaStringBytes
	IsDynamic     bool
	IsRegistered  bool
	IdentityKind  IdentityKind
	TypeID        uint32
	// User type ID is stored as unsigned uint32; 0xffffffff means unset.
	UserTypeID      uint32
	DispatchId      DispatchId
	Serializer      Serializer
	ValueBytes      int // Cached Type.Size for dynamic pointer materialization owners.
	NeedWriteDef    bool
	NeedWriteRef    bool // Whether this type needs reference tracking
	hashValue       uint64
	localHeaderHash uint64
	adapted         []adaptedTypeEntry
	lastAdaptedHash uint64
	lastAdaptedInfo *TypeInfo
	TypeDef         *TypeDef
}
type (
	namedTypeKey [2]string
)

type nsTypeKey struct {
	Namespace int64
	TypeName  int64
}

type TypeResolver struct {
	typeToSerializers map[reflect.Type]Serializer
	typeToTypeInfo    map[reflect.Type]string
	typeIdToType      map[TypeId]reflect.Type

	fory *Fory
	//metaStringResolver  MetaStringResolver
	isXlang             bool
	metaStringResolver  *MetaStringResolver
	requireRegistration bool
	// Keep the permanent freeze here so Fory and direct resolver registration
	// share one state, independent of root-operation resets.
	frozen bool

	// String mappings
	metaStrToStr     map[string]string
	metaStrToClass   map[string]reflect.Type
	hashToMetaString map[uint64]string

	// Type tracking
	dynamicWrittenMetaStr []string
	typeIDToTypeInfo      map[uint32]*TypeInfo
	userTypeIdToTypeInfo  map[uint32]*TypeInfo
	typeIDCounter         uint32
	dynamicWriteStringID  uint32

	// Class registries
	typesInfo           map[reflect.Type]*TypeInfo
	nsTypeToTypeInfo    map[nsTypeKey]*TypeInfo
	namedTypeToTypeInfo map[namedTypeKey]*TypeInfo

	// Encoders/Decoders
	namespaceEncoder *meta.Encoder
	namespaceDecoder *meta.Decoder
	typeNameEncoder  *meta.Encoder
	typeNameDecoder  *meta.Decoder

	// meta share related
	typeToTypeDef               map[reflect.Type]*TypeDef
	defIdToTypeDef              map[uint64]*TypeDef
	remoteSchemaVersionsByType  map[any]int
	totalAcceptedSchemaVersions int64

	// Fast type cache for O(1) lookup using type pointer
	typePointerCache map[uintptr]*TypeInfo

	// Cache for union type detection to avoid repeated reflect.Implements in hot paths.
	unionTypeCache map[reflect.Type]bool
}

func newTypeResolver(fory *Fory) *TypeResolver {
	r := &TypeResolver{
		typeToSerializers: map[reflect.Type]Serializer{},
		typeIdToType:      map[TypeId]reflect.Type{},
		typeToTypeInfo:    map[reflect.Type]string{},
		fory:              fory,

		isXlang:             fory.config.IsXlang,
		metaStringResolver:  NewMetaStringResolver(),
		requireRegistration: false,

		metaStrToStr:     make(map[string]string),
		metaStrToClass:   make(map[string]reflect.Type),
		hashToMetaString: make(map[uint64]string),

		dynamicWrittenMetaStr: make([]string, 0),
		typeIDToTypeInfo:      make(map[uint32]*TypeInfo),
		userTypeIdToTypeInfo:  make(map[uint32]*TypeInfo),
		typeIDCounter:         300,
		dynamicWriteStringID:  0,

		typesInfo:           make(map[reflect.Type]*TypeInfo),
		nsTypeToTypeInfo:    make(map[nsTypeKey]*TypeInfo),
		namedTypeToTypeInfo: make(map[namedTypeKey]*TypeInfo),

		namespaceEncoder: meta.NewEncoder('.', '_'),
		namespaceDecoder: meta.NewDecoder('.', '_'),
		typeNameEncoder:  meta.NewEncoder('$', '_'),
		typeNameDecoder:  meta.NewDecoder('$', '_'),

		typeToTypeDef:              make(map[reflect.Type]*TypeDef),
		defIdToTypeDef:             make(map[uint64]*TypeDef),
		remoteSchemaVersionsByType: make(map[any]int),
		typePointerCache:           make(map[uintptr]*TypeInfo),
		unionTypeCache:             make(map[reflect.Type]bool),
	}
	// base type info for encode/decode types.
	// composite types info will be constructed dynamically.
	for _, t := range []reflect.Type{
		boolType,
		byteType,
		uint16Type,
		uint32Type,
		uint64Type,
		int8Type,
		int16Type,
		int32Type,
		intType,
		int64Type,
		float32Type,
		float64Type,
		float16Type,
		bfloat16Type,
		stringType,
		dateType,
		timestampType,
		decimalType,
		interfaceType,
		genericSetType,
	} {
		r.typeToTypeInfo[t] = t.String()
	}
	r.initialize()

	return r
}

// TrackRef returns whether reference tracking is enabled for this Fory instance
func (r *TypeResolver) TrackRef() bool {
	return r.fory.config.TrackRef
}

// Compatible returns whether schema evolution compatibility mode is enabled
func (r *TypeResolver) Compatible() bool {
	return r.fory.config.Compatible
}

// IsXlang returns whether xlang (cross-language) mode is enabled
func (r *TypeResolver) IsXlang() bool {
	return r.isXlang
}

// Freeze permanently freezes registration on this TypeResolver.
func (r *TypeResolver) Freeze() {
	r.frozen = true
}

// IsFrozen reports whether registration on this TypeResolver is frozen.
func (r *TypeResolver) IsFrozen() bool {
	return r.frozen
}

func (r *TypeResolver) getTypeInfoByType(type_ reflect.Type) *TypeInfo {
	if type_ == nil {
		return nil
	}
	typePtr := typePointer(type_)
	if cachedInfo, ok := r.typePointerCache[typePtr]; ok {
		return cachedInfo
	}
	info, ok := r.typesInfo[type_]
	if !ok {
		return nil
	}
	if info.Serializer == nil {
		serializer, err := r.createSerializer(type_, false)
		if err != nil {
			return nil
		}
		info.Serializer = serializer
	}
	r.typePointerCache[typePtr] = info
	return info
}

// IsUnionType returns true if the type is a union, using a local cache for performance.
// Note: Fory/TypeResolver are expected to be used single-threaded.
func (r *TypeResolver) IsUnionType(t reflect.Type) bool {
	if t == nil {
		return false
	}
	if v, ok := r.unionTypeCache[t]; ok {
		return v
	}
	base := t
	if info, ok := getOptionalInfo(t); ok {
		base = info.valueType
	}
	if v, ok := r.unionTypeCache[base]; ok {
		r.unionTypeCache[t] = v
		return v
	}

	v := isUnionType(base)
	r.unionTypeCache[t] = v
	r.unionTypeCache[base] = v
	if base.Kind() == reflect.Ptr {
		r.unionTypeCache[base.Elem()] = v
	} else {
		r.unionTypeCache[reflect.PtrTo(base)] = v
	}
	return v
}

func (r *TypeResolver) initialize() {
	serializers := []struct {
		reflect.Type
		TypeId
		Serializer
	}{
		{stringType, STRING, stringSerializer{}},
		{stringPtrType, STRING, ptrToStringSerializer{}},
		// Register interface types first so typeIDToTypeInfo maps to generic types
		// that can hold any element type when deserializing into any
		{interfaceSliceType, LIST, mustNewSliceDynSerializer(interfaceType)},
		{interfaceMapType, MAP, mapSerializer{
			type_:              interfaceMapType,
			declaredKeyType:    interfaceMapType.Key(),
			declaredValueType:  interfaceMapType.Elem(),
			declaredKeyBytes:   int(interfaceMapType.Key().Size()),
			declaredValueBytes: int(interfaceMapType.Elem().Size()),
			keyReferencable:    true,
			valueReferencable:  true,
			keyBytes:           int(interfaceMapType.Key().Size()),
			valueBytes:         int(interfaceMapType.Elem().Size()),
			maxLength:          maxGraphCount(int(interfaceMapType.Key().Size()) + int(interfaceMapType.Elem().Size())),
		}},
		// stringSliceType uses dedicated stringSliceSerializer for optimized serialization
		// This ensures CollectionIsDeclElementType is set for Java compatibility
		{stringSliceType, LIST, stringSliceSerializer{}},
		{byteSliceType, BINARY, byteSliceSerializer{}},
		// Map basic type slices to slice serializers for xlang compatibility
		{boolSliceType, BOOL_ARRAY, boolSliceSerializer{}},
		{int8SliceType, INT8_ARRAY, int8SliceSerializer{}},
		{int16SliceType, INT16_ARRAY, int16SliceSerializer{}},
		{int32SliceType, INT32_ARRAY, int32SliceSerializer{}},
		{int64SliceType, INT64_ARRAY, int64SliceSerializer{}},
		{intSliceType, INT64_ARRAY, intSliceSerializer{}}, // int is typically 64-bit
		{uintSliceType, INT64_ARRAY, uintSliceSerializer{}},
		{uint16SliceType, UINT16_ARRAY, uint16SliceSerializer{}},
		{uint32SliceType, UINT32_ARRAY, uint32SliceSerializer{}},
		{uint64SliceType, UINT64_ARRAY, uint64SliceSerializer{}},
		{float32SliceType, FLOAT32_ARRAY, float32SliceSerializer{}},
		{float64SliceType, FLOAT64_ARRAY, float64SliceSerializer{}},
		{float16SliceType, FLOAT16_ARRAY, float16SliceSerializer{}},
		{bfloat16SliceType, BFLOAT16_ARRAY, bfloat16SliceSerializer{}},
		// Register common map types for fast path with optimized serializers
		{stringStringMapType, MAP, stringStringMapSerializer{}},
		{stringInt64MapType, MAP, stringInt64MapSerializer{}},
		{stringIntMapType, MAP, stringIntMapSerializer{}},
		{stringFloat64MapType, MAP, stringFloat64MapSerializer{}},
		{stringBoolMapType, MAP, stringBoolMapSerializer{}}, // map[string]bool is a regular map
		{int32Int32MapType, MAP, int32Int32MapSerializer{}},
		{int64Int64MapType, MAP, int64Int64MapSerializer{}},
		{intIntMapType, MAP, intIntMapSerializer{}},
		// Register primitive types
		{boolType, BOOL, boolSerializer{}},
		{byteType, UINT8, byteSerializer{}},
		{uint16Type, UINT16, uint16Serializer{}},
		{uint32Type, VAR_UINT32, uint32Serializer{}},
		{uint64Type, VAR_UINT64, uint64Serializer{}},
		{uintType, VAR_UINT64, uintSerializer{}},
		{int8Type, INT8, int8Serializer{}},
		{int16Type, INT16, int16Serializer{}},
		{int32Type, VARINT32, int32Serializer{}},
		{int64Type, VARINT64, int64Serializer{}},
		{intType, VARINT64, intSerializer{}}, // int maps to int64 for xlang
		{float32Type, FLOAT32, float32Serializer{}},
		{float64Type, FLOAT64, float64Serializer{}},
		{float16Type, FLOAT16, float16Serializer{}},
		{bfloat16Type, BFLOAT16, bfloat16Serializer{}},
		{dateType, DATE, dateSerializer{}},
		{timestampType, TIMESTAMP, timeSerializer{}},
		{durationType, DURATION, durationSerializer{}},
		{decimalType, DECIMAL, decimalSerializer{}},
		{genericSetType, SET, setSerializer{
			declaredElemType:  genericSetType.Key(),
			type_:             genericSetType,
			keyBytes:          int(genericSetType.Key().Size()),
			valueBytes:        int(genericSetType.Elem().Size()),
			declaredElemBytes: int(genericSetType.Key().Size()),
			maxLength:         maxGraphCount(int(genericSetType.Key().Size()) + int(genericSetType.Elem().Size())),
		}},
	}
	for _, elem := range serializers {
		_, err := r.registerType(elem.Type, uint32(elem.TypeId), IdentityUnbound, invalidUserTypeID, "", "", elem.Serializer, true, false)
		if err != nil {
			panic(fmt.Errorf("init type error: %v", err))
		}
	}

	// Register additional TypeIds for types that support multiple encodings.
	// This allows Go to deserialize data from Java that uses different encoding variants.
	// For example, Java may send UINT32 (fixed) but Go only registered VAR_UINT32 by default.
	// We need to map all encoding variants to the same Go type.
	additionalTypeIds := []struct {
		typeId TypeId
		goType reflect.Type
	}{
		// Byte slice can be encoded as BINARY or UINT8_ARRAY
		{UINT8_ARRAY, byteSliceType},
		// Fixed-size integer encodings (in addition to varint defaults)
		{UINT32, uint32Type},        // Fixed UINT32 (11) → uint32
		{UINT64, uint64Type},        // Fixed UINT64 (13) → uint64
		{TAGGED_UINT64, uint64Type}, // Tagged UINT64 (15) → uint64
		{INT32, int32Type},          // Fixed INT32 (3) → int32
		{INT64, int64Type},          // Fixed INT64 (5) → int64
		{TAGGED_INT64, int64Type},   // Tagged INT64 (7) → int64
	}
	for _, entry := range additionalTypeIds {
		if _, exists := r.typeIDToTypeInfo[uint32(entry.typeId)]; !exists {
			// Get the existing TypeInfo for this Go type and create a reference to it
			if existingInfo, ok := r.typesInfo[entry.goType]; ok {
				r.typeIDToTypeInfo[uint32(entry.typeId)] = existingInfo
			}
		}
	}
}

func (r *TypeResolver) registerSerializer(type_ reflect.Type, typeId TypeId, s Serializer) error {
	if r.frozen {
		return ErrRegistrationFrozen
	}
	if prev, ok := r.typeToSerializers[type_]; ok {
		return fmt.Errorf("type %s already has a serializer %s registered", type_, prev)
	}
	r.typeToSerializers[type_] = s
	// Skip type ID registration for namespaced types, collection types, and primitive array types
	// Collection types (LIST, SET, MAP) can have multiple Go types mapping to them
	// Primitive array types can also have multiple Go types (e.g., []int and []int64 both map to INT64_ARRAY on 64-bit systems)
	// Also skip if type ID already registered (e.g., string and *string both map to STRING)
	if !IsNamespacedType(typeId) && !isCollectionType(typeId) && !isPrimitiveArrayType(typeId) {
		if typeId > NotSupportCrossLanguage {
			if _, ok := r.typeIdToType[typeId]; !ok {
				r.typeIdToType[typeId] = type_
			}
		}
	}
	return nil
}

func validateOptionalFields(type_ reflect.Type) error {
	if type_ == nil {
		return nil
	}
	if type_.Kind() == reflect.Ptr {
		type_ = type_.Elem()
	}
	if type_.Kind() != reflect.Struct {
		return nil
	}
	for i := 0; i < type_.NumField(); i++ {
		field := type_.Field(i)
		if field.PkgPath != "" {
			continue
		}
		parsed, err := parseFieldTag(field)
		if err != nil {
			return err
		}
		if parsed.ignore {
			continue
		}
		optionalInfo, isOptional := getOptionalInfo(field.Type)
		if isOptional {
			if err := validateOptionalValueType(optionalInfo.valueType); err != nil {
				return fmt.Errorf("field %s: %w", field.Name, err)
			}
		}
	}
	return nil
}

// RegisterStruct registers a type with a numeric user type ID for cross-language serialization.
func (r *TypeResolver) RegisterStruct(type_ reflect.Type, typeID TypeId, userTypeID uint32) error {
	if r.frozen {
		return ErrRegistrationFrozen
	}
	// Check if already registered
	if info, ok := r.userTypeIdToTypeInfo[userTypeID]; ok {
		if info.Type == type_ {
			return nil
		}
		return fmt.Errorf("type %s with id %d has been registered", info.Type, userTypeID)
	}

	switch type_.Kind() {
	case reflect.Struct:
		if err := validateForyTags(type_); err != nil {
			return err
		}
		if err := validateOptionalFields(type_); err != nil {
			return err
		}
		// For struct types, check if serializer already registered
		if prev, ok := r.typeToSerializers[type_]; ok {
			return fmt.Errorf("type %s already has a serializer %s registered", type_, prev)
		}

		// Create struct serializer
		tag := type_.Name()
		serializer := newStructSerializer(type_, tag)
		r.typeToSerializers[type_] = serializer
		r.typeToTypeInfo[type_] = "@" + tag

		// Create pointer serializer
		ptrType := reflect.PtrTo(type_)
		ptrSerializer, ok := r.typeToSerializers[ptrType]
		if !ok {
			ptrSerializer = &ptrToValueSerializer{
				valueSerializer: serializer,
				valueBytes:      serializer.valueBytes,
			}
			r.typeToSerializers[ptrType] = ptrSerializer
		}
		r.typeToTypeInfo[ptrType] = "*@" + tag

		// Register value type with fullTypeID
		_, err := r.registerType(type_, uint32(typeID), IdentityByID, userTypeID, "", "", serializer, false, true)
		if err != nil {
			return fmt.Errorf("failed to register type by ID: %w", err)
		}

		// Register pointer type with same fullTypeID (Java treats value and pointer types the same)
		_, err = r.registerType(ptrType, uint32(typeID), IdentityByID, userTypeID, "", "", ptrSerializer, false, true)
		if err != nil {
			return fmt.Errorf("failed to register pointer type by ID: %w", err)
		}

	default:
		return fmt.Errorf("unsupported type for ID registration: %v (use RegisterEnum for enum types)", type_.Kind())
	}

	return nil
}

// RegisterUnion registers a union type with a numeric user type ID for cross-language serialization.
func (r *TypeResolver) RegisterUnion(type_ reflect.Type, userTypeID uint32, serializer Serializer) error {
	if r.frozen {
		return ErrRegistrationFrozen
	}
	if serializer == nil {
		return fmt.Errorf("RegisterUnion requires a non-nil serializer")
	}
	if info, ok := r.userTypeIdToTypeInfo[userTypeID]; ok {
		return fmt.Errorf("type %s with id %d has been registered", info.Type, userTypeID)
	}
	if type_.Kind() != reflect.Struct {
		return fmt.Errorf("RegisterUnion only supports struct types; got: %v", type_.Kind())
	}
	if prev, ok := r.typeToSerializers[type_]; ok {
		return fmt.Errorf("type %s already has a serializer %s registered", type_, prev)
	}

	tag := type_.Name()
	r.typeToSerializers[type_] = serializer
	r.typeToTypeInfo[type_] = "@" + tag

	ptrType := reflect.PtrTo(type_)
	ptrSerializer := &ptrToValueSerializer{valueSerializer: serializer, valueBytes: int(type_.Size())}
	r.typeToSerializers[ptrType] = ptrSerializer
	r.typeToTypeInfo[ptrType] = "*@" + tag

	_, err := r.registerType(type_, uint32(TYPED_UNION), IdentityByID, userTypeID, "", "", serializer, false, true)
	if err != nil {
		return fmt.Errorf("failed to register union by ID: %w", err)
	}
	_, err = r.registerType(ptrType, uint32(TYPED_UNION), IdentityByID, userTypeID, "", "", ptrSerializer, false, true)
	if err != nil {
		return fmt.Errorf("failed to register pointer union by ID: %w", err)
	}
	return nil
}

// RegisterEnum registers an enum type (numeric type in Go) with a user type ID.
func (r *TypeResolver) RegisterEnum(type_ reflect.Type, userTypeID uint32) error {
	if r.frozen {
		return ErrRegistrationFrozen
	}
	// Check if already registered
	if info, ok := r.userTypeIdToTypeInfo[userTypeID]; ok {
		return fmt.Errorf("type %s with id %d has been registered", info.Type, userTypeID)
	}

	// Verify it's a numeric type
	switch type_.Kind() {
	case reflect.Int, reflect.Int8, reflect.Int16, reflect.Int32, reflect.Int64,
		reflect.Uint, reflect.Uint8, reflect.Uint16, reflect.Uint32, reflect.Uint64:
		// OK
	default:
		return fmt.Errorf("RegisterEnum only supports numeric types; got: %v", type_.Kind())
	}

	// Create enum serializer
	serializer := &enumSerializer{type_: type_, typeID: uint32(TYPED_ENUM)}
	tag := type_.Name()

	r.typeToSerializers[type_] = serializer
	r.typeToTypeInfo[type_] = "@" + tag

	// Create TypeInfo with serializer
	typeInfo := &TypeInfo{
		Type:         type_,
		TypeID:       uint32(TYPED_ENUM),
		UserTypeID:   userTypeID,
		IdentityKind: IdentityByID,
		IsRegistered: true,
		Serializer:   serializer,
		ValueBytes:   int(type_.Size()),
		IsDynamic:    isDynamicType(type_),
		DispatchId:   GetDispatchId(type_),
		hashValue:    calcTypeHash(type_),
	}
	r.userTypeIdToTypeInfo[userTypeID] = typeInfo
	r.typesInfo[type_] = typeInfo

	return nil
}

func (r *TypeResolver) registerEnumByName(type_ reflect.Type, namespace, typeName string) error {
	if r.frozen {
		return ErrRegistrationFrozen
	}
	// Check if already registered
	if prev, ok := r.typeToSerializers[type_]; ok {
		return fmt.Errorf("type %s already has a serializer %s registered", type_, prev)
	}
	if typeName == "" {
		return fmt.Errorf("typeName must be non-empty")
	}

	// Verify it's a numeric type
	switch type_.Kind() {
	case reflect.Int, reflect.Int8, reflect.Int16, reflect.Int32, reflect.Int64,
		reflect.Uint, reflect.Uint8, reflect.Uint16, reflect.Uint32, reflect.Uint64:
		// OK
	default:
		return fmt.Errorf("RegisterEnumByName only supports numeric types; got: %v", type_.Kind())
	}

	// Compute type ID for NAMED_ENUM
	typeId := uint32(NAMED_ENUM)

	// Create enum serializer
	serializer := &enumSerializer{type_: type_, typeID: typeId}

	tag := joinRegisteredName(namespace, typeName)

	r.typeToSerializers[type_] = serializer
	r.typeToTypeInfo[type_] = "@" + tag

	// Register the type
	_, err := r.registerType(type_, typeId, IdentityByName, invalidUserTypeID, namespace, typeName, serializer, false, true)
	if err != nil {
		return fmt.Errorf("failed to register enum by name: %w", err)
	}

	return nil
}

func (r *TypeResolver) registerStructByName(type_ reflect.Type, namespace, typeName string) error {
	if r.frozen {
		return ErrRegistrationFrozen
	}
	if prev, ok := r.typeToSerializers[type_]; ok {
		return fmt.Errorf("type %s already has a serializer %s registered", type_, prev)
	}
	if typeName == "" {
		return fmt.Errorf("typeName must be non-empty")
	}
	if err := validateForyTags(type_); err != nil {
		return err
	}
	tag := joinRegisteredName(namespace, typeName)
	serializer := newStructSerializer(type_, tag)
	r.typeToSerializers[type_] = serializer
	// multiple struct with same name defined inside function will have same `type_.String()`, but they are
	// different types. so we use tag to encode type info.
	// tagged type encode as `@$tag`/`*@$tag`.
	r.typeToTypeInfo[type_] = "@" + tag

	ptrType := reflect.PtrTo(type_)
	ptrSerializer := &ptrToValueSerializer{valueSerializer: serializer, valueBytes: int(type_.Size())}
	r.typeToSerializers[ptrType] = ptrSerializer
	// use `ptrToValueSerializer` as default deserializer when deserializing data from other languages.
	r.typeToTypeInfo[ptrType] = "*@" + tag
	internalTypeID := r.structTypeID(type_, IdentityByName)
	userTypeID := invalidUserTypeID
	// For structs registered by name, directly register both their value and pointer types.
	_, err := r.registerType(type_, uint32(internalTypeID), IdentityByName, userTypeID, namespace, typeName, nil, false, true)
	if err != nil {
		return fmt.Errorf("failed to register struct by name: %w", err)
	}
	_, err = r.registerType(ptrType, uint32(internalTypeID), IdentityByName, userTypeID, namespace, typeName, nil, false, true)
	if err != nil {
		return fmt.Errorf("failed to register struct by name: %w", err)
	}
	return nil
}

func (r *TypeResolver) registerUnionByName(
	type_ reflect.Type,
	namespace string,
	typeName string,
	serializer Serializer,
) error {
	if r.frozen {
		return ErrRegistrationFrozen
	}
	if serializer == nil {
		return fmt.Errorf("RegisterUnionByName requires a non-nil serializer")
	}
	if prev, ok := r.typeToSerializers[type_]; ok {
		return fmt.Errorf("type %s already has a serializer %s registered", type_, prev)
	}
	if type_.Kind() != reflect.Struct {
		return fmt.Errorf("RegisterUnionByName only supports struct types; got: %v", type_.Kind())
	}
	if typeName == "" {
		return fmt.Errorf("typeName must be non-empty")
	}
	tag := joinRegisteredName(namespace, typeName)
	r.typeToSerializers[type_] = serializer
	r.typeToTypeInfo[type_] = "@" + tag

	ptrType := reflect.PtrTo(type_)
	ptrSerializer := &ptrToValueSerializer{valueSerializer: serializer, valueBytes: int(type_.Size())}
	r.typeToSerializers[ptrType] = ptrSerializer
	r.typeToTypeInfo[ptrType] = "*@" + tag

	typeId := uint32(NAMED_UNION)
	_, err := r.registerType(type_, typeId, IdentityByName, invalidUserTypeID, namespace, typeName, serializer, false, true)
	if err != nil {
		return fmt.Errorf("failed to register union by name: %w", err)
	}
	_, err = r.registerType(ptrType, typeId, IdentityByName, invalidUserTypeID, namespace, typeName, ptrSerializer, false, true)
	if err != nil {
		return fmt.Errorf("failed to register pointer union by name: %w", err)
	}
	return nil
}

func (r *TypeResolver) registerExtensionByName(
	type_ reflect.Type,
	namespace string,
	typeName string,
	userSerializer ExtensionSerializer,
) error {
	if r.frozen {
		return ErrRegistrationFrozen
	}
	if userSerializer == nil {
		return fmt.Errorf("serializer cannot be nil for extension type %s", type_)
	}
	if prev, ok := r.typeToSerializers[type_]; ok {
		return fmt.Errorf("type %s already has a serializer %s registered", type_, prev)
	}
	if typeName == "" {
		return fmt.Errorf("typeName must be non-empty")
	}
	tag := joinRegisteredName(namespace, typeName)

	// Create adapter wrapping the user's ExtensionSerializer
	serializer := &extensionSerializerAdapter{type_: type_, typeTag: tag, userSerial: userSerializer}
	r.typeToSerializers[type_] = serializer
	r.typeToTypeInfo[type_] = "@" + tag

	ptrType := reflect.PtrTo(type_)
	ptrSerializer := &ptrToValueSerializer{valueSerializer: serializer, valueBytes: int(type_.Size())}
	r.typeToSerializers[ptrType] = ptrSerializer
	r.typeToTypeInfo[ptrType] = "*@" + tag

	// Use NAMED_EXT type ID for extension types
	typeId := uint32(NAMED_EXT)

	// Register both value and pointer types
	_, err := r.registerType(type_, typeId, IdentityByName, invalidUserTypeID, namespace, typeName, nil, false, true)
	if err != nil {
		return fmt.Errorf("failed to register extension type: %w", err)
	}
	_, err = r.registerType(ptrType, typeId, IdentityByName, invalidUserTypeID, namespace, typeName, nil, false, true)
	if err != nil {
		return fmt.Errorf("failed to register extension type: %w", err)
	}
	return nil
}

// RegisterExtension registers a type as an extension type with a numeric ID.
func (r *TypeResolver) RegisterExtension(
	type_ reflect.Type,
	userTypeID uint32,
	userSerializer ExtensionSerializer,
) error {
	if r.frozen {
		return ErrRegistrationFrozen
	}
	if userTypeID > maxUserTypeID {
		return fmt.Errorf("typeID must be in range [0, 0xfffffffe], got %d", userTypeID)
	}
	if info, ok := r.userTypeIdToTypeInfo[userTypeID]; ok {
		return fmt.Errorf("type %s with id %d has been registered", info.Type, userTypeID)
	}
	if userSerializer == nil {
		return fmt.Errorf("serializer cannot be nil for extension type %s", type_)
	}
	if prev, ok := r.typeToSerializers[type_]; ok {
		return fmt.Errorf("type %s already has a serializer %s registered", type_, prev)
	}

	// Create adapter wrapping the user's ExtensionSerializer
	serializer := &extensionSerializerAdapter{type_: type_, typeTag: "", userSerial: userSerializer}
	r.typeToSerializers[type_] = serializer

	ptrType := reflect.PtrTo(type_)
	ptrSerializer := &ptrToValueSerializer{valueSerializer: serializer, valueBytes: int(type_.Size())}
	r.typeToSerializers[ptrType] = ptrSerializer

	// Register type info for both value and pointer types
	typeInfo := &TypeInfo{
		Type:         type_,
		TypeID:       uint32(TYPED_EXT),
		UserTypeID:   userTypeID,
		IdentityKind: IdentityByID,
		IsRegistered: true,
		Serializer:   serializer,
		ValueBytes:   int(type_.Size()),
		NeedWriteRef: NeedWriteRef(TYPED_EXT),
	}
	ptrInfo := &TypeInfo{
		Type:         ptrType,
		TypeID:       uint32(TYPED_EXT),
		UserTypeID:   userTypeID,
		IdentityKind: IdentityByID,
		IsRegistered: true,
		Serializer:   ptrSerializer,
		ValueBytes:   int(type_.Size()),
		NeedWriteRef: NeedWriteRef(TYPED_EXT),
	}
	r.userTypeIdToTypeInfo[userTypeID] = typeInfo
	r.typesInfo[type_] = typeInfo
	r.typesInfo[ptrType] = ptrInfo

	return nil
}

func (r *TypeResolver) getSerializerByType(type_ reflect.Type, mapInStruct bool) (Serializer, error) {
	if serializer, ok := r.typeToSerializers[type_]; !ok {
		if serializer, err := r.createSerializer(type_, mapInStruct); err != nil {
			return nil, err
		} else {
			r.typeToSerializers[type_] = serializer
			return serializer, nil
		}
	} else {
		return serializer, nil
	}
}

// getTypeIdByType returns the TypeId for a given type, or 0 if not found in typesInfo.
// This is used to get the type ID without calling Serializer.TypeId().
func (r *TypeResolver) getTypeIdByType(type_ reflect.Type) TypeId {
	if info, ok := getOptionalInfo(type_); ok {
		type_ = info.valueType
	}
	if info, ok := r.typesInfo[type_]; ok {
		return TypeId(info.TypeID)
	}
	if type_ != nil && type_.Kind() == reflect.Ptr {
		if info, ok := r.typesInfo[type_.Elem()]; ok {
			return TypeId(info.TypeID)
		}
	}
	return 0
}

// getSerializerByTypeID returns the serializer for a given type ID, or nil if not found.
func (r *TypeResolver) getSerializerByTypeID(typeID uint32) Serializer {
	// First try to get the type from typeIdToType
	if t, ok := r.typeIdToType[TypeId(typeID)]; ok {
		if serializer, ok := r.typeToSerializers[t]; ok {
			return serializer
		}
	}
	// Also check typeIDToTypeInfo for the type
	if info, ok := r.typeIDToTypeInfo[typeID]; ok {
		if serializer, ok := r.typeToSerializers[info.Type]; ok {
			return serializer
		}
	}
	return nil
}

// GetTypeInfo returns the TypeInfo for value, creating local serializer metadata when needed.
func (r *TypeResolver) GetTypeInfo(value reflect.Value, create bool) (*TypeInfo, error) {
	if value.Kind() == reflect.Interface {
		value = value.Elem()
	}
	if !value.IsValid() {
		return nil, fmt.Errorf("invalid reflect.Value")
	}
	type_ := value.Type()
	typePtr := typePointer(type_)
	if cachedInfo, ok := r.typePointerCache[typePtr]; ok {
		return cachedInfo, nil
	}
	return r.getOrCreateTypeInfoByType(type_)
}

func (r *TypeResolver) getOrCreateLocalStructTypeInfo(type_ reflect.Type) (*TypeInfo, error) {
	if type_ == nil {
		return nil, fmt.Errorf("nil struct type")
	}
	typePtr := typePointer(type_)
	if cachedInfo, ok := r.typePointerCache[typePtr]; ok {
		return cachedInfo, nil
	}
	if info, ok := r.typesInfo[type_]; ok && info.Serializer != nil {
		r.typePointerCache[typePtr] = info
		return info, nil
	}

	isPtr := type_.Kind() == reflect.Ptr
	baseType := type_
	if isPtr {
		baseType = type_.Elem()
	}
	if baseType.Kind() != reflect.Struct || isUnionType(baseType) ||
		baseType == dateType || baseType == timestampType || baseType == decimalType {
		return nil, fmt.Errorf("type %s is not a user struct", type_)
	}

	// If base struct is already registered or cached, create matching pointer TypeInfo if needed.
	if baseInfo, ok := r.typesInfo[baseType]; ok {
		if baseInfo.Serializer == nil {
			ser, err := r.createSerializer(baseType, false)
			if err != nil {
				return nil, err
			}
			baseInfo.Serializer = ser
		}
		r.typePointerCache[typePointer(baseType)] = baseInfo
		if !isPtr {
			return baseInfo, nil
		}
		ptrSer, ok := r.typeToSerializers[type_]
		if !ok {
			ptrSer = &ptrToValueSerializer{valueSerializer: baseInfo.Serializer, valueBytes: int(baseType.Size())}
			r.typeToSerializers[type_] = ptrSer
		}
		ptrInfo := &TypeInfo{
			Type:            type_,
			FullNameBytes:   baseInfo.FullNameBytes,
			PkgPathBytes:    baseInfo.PkgPathBytes,
			NameBytes:       baseInfo.NameBytes,
			IsDynamic:       baseInfo.IsDynamic,
			IsRegistered:    baseInfo.IsRegistered,
			IdentityKind:    baseInfo.IdentityKind,
			TypeID:          baseInfo.TypeID,
			UserTypeID:      baseInfo.UserTypeID,
			DispatchId:      baseInfo.DispatchId,
			Serializer:      ptrSer,
			ValueBytes:      baseInfo.ValueBytes,
			NeedWriteDef:    baseInfo.NeedWriteDef,
			NeedWriteRef:    baseInfo.NeedWriteRef,
			hashValue:       baseInfo.hashValue,
			localHeaderHash: baseInfo.localHeaderHash,
			TypeDef:         baseInfo.TypeDef,
		}
		r.typesInfo[type_] = ptrInfo
		r.typePointerCache[typePtr] = ptrInfo
		return ptrInfo, nil
	}

	// Lazily materialize local UNBOUND metadata for an unregistered struct.
	// This does NOT mutate dynamic registries (userTypeIdToTypeInfo, namedTypeToTypeInfo,
	// nsTypeToTypeInfo) and is therefore valid even after registration is frozen.
	if err := validateForyTags(baseType); err != nil {
		return nil, err
	}
	if err := validateOptionalFields(baseType); err != nil {
		return nil, err
	}

	typeID := uint32(r.structTypeID(baseType, IdentityUnbound))
	structSer := newStructSerializer(baseType, baseType.Name())
	structSer.typeID = typeID
	structSer.userTypeID = invalidUserTypeID

	ptrType := reflect.PtrTo(baseType)
	ptrSer := &ptrToValueSerializer{valueSerializer: structSer, valueBytes: structSer.valueBytes}

	valInfo := &TypeInfo{
		Type:         baseType,
		TypeID:       typeID,
		UserTypeID:   invalidUserTypeID,
		IdentityKind: IdentityUnbound,
		IsRegistered: false,
		Serializer:   structSer,
		ValueBytes:   int(baseType.Size()),
		IsDynamic:    false,
		DispatchId:   GetDispatchId(baseType),
		hashValue:    calcTypeHash(baseType),
		NeedWriteRef: NeedWriteRef(TypeId(typeID)),
	}
	ptrInfo := &TypeInfo{
		Type:         ptrType,
		TypeID:       typeID,
		UserTypeID:   invalidUserTypeID,
		IdentityKind: IdentityUnbound,
		IsRegistered: false,
		Serializer:   ptrSer,
		ValueBytes:   int(baseType.Size()),
		IsDynamic:    false,
		DispatchId:   GetDispatchId(ptrType),
		hashValue:    calcTypeHash(ptrType),
		NeedWriteRef: NeedWriteRef(TypeId(typeID)),
	}

	// Publish value and pointer entries before any recursive field resolution can occur.
	r.typeToSerializers[baseType] = structSer
	r.typeToSerializers[ptrType] = ptrSer
	r.typesInfo[baseType] = valInfo
	r.typesInfo[ptrType] = ptrInfo
	r.typePointerCache[typePointer(baseType)] = valInfo
	r.typePointerCache[typePointer(ptrType)] = ptrInfo

	if isPtr {
		return ptrInfo, nil
	}
	return valInfo, nil
}

func (r *TypeResolver) getOrCreateLocalUnionTypeInfo(type_ reflect.Type) (*TypeInfo, error) {
	if type_ == nil {
		return nil, fmt.Errorf("nil type")
	}
	typePtr := typePointer(type_)
	if cachedInfo, ok := r.typePointerCache[typePtr]; ok && cachedInfo.Serializer != nil {
		return cachedInfo, nil
	}
	if info, ok := r.typesInfo[type_]; ok && info.Serializer != nil {
		r.typePointerCache[typePtr] = info
		return info, nil
	}

	isPtr := type_.Kind() == reflect.Ptr
	baseType := type_
	if isPtr {
		baseType = type_.Elem()
	}
	if baseType.Kind() != reflect.Struct || !isUnionType(baseType) {
		return nil, fmt.Errorf("type %s is not a union type", type_)
	}

	// If base union is already registered or cached, create matching pointer TypeInfo if needed.
	if baseInfo, ok := r.typesInfo[baseType]; ok && baseInfo.Serializer != nil {
		r.typePointerCache[typePointer(baseType)] = baseInfo
		if !isPtr {
			return baseInfo, nil
		}
		ptrSer, ok := r.typeToSerializers[type_]
		if !ok {
			ptrSer = &ptrToValueSerializer{valueSerializer: baseInfo.Serializer, valueBytes: int(baseType.Size())}
			r.typeToSerializers[type_] = ptrSer
		}
		ptrInfo := &TypeInfo{
			Type:            type_,
			FullNameBytes:   baseInfo.FullNameBytes,
			PkgPathBytes:    baseInfo.PkgPathBytes,
			NameBytes:       baseInfo.NameBytes,
			IsDynamic:       baseInfo.IsDynamic,
			IsRegistered:    baseInfo.IsRegistered,
			IdentityKind:    baseInfo.IdentityKind,
			TypeID:          baseInfo.TypeID,
			UserTypeID:      baseInfo.UserTypeID,
			DispatchId:      baseInfo.DispatchId,
			Serializer:      ptrSer,
			ValueBytes:      baseInfo.ValueBytes,
			NeedWriteDef:    baseInfo.NeedWriteDef,
			NeedWriteRef:    baseInfo.NeedWriteRef,
			hashValue:       baseInfo.hashValue,
			localHeaderHash: baseInfo.localHeaderHash,
			TypeDef:         baseInfo.TypeDef,
		}
		r.typesInfo[type_] = ptrInfo
		r.typePointerCache[typePtr] = ptrInfo
		return ptrInfo, nil
	}

	// Lazily materialize local UNBOUND metadata for an unregistered union that describes its cases.
	// This does NOT mutate dynamic registries (userTypeIdToTypeInfo, namedTypeToTypeInfo,
	// nsTypeToTypeInfo) and is therefore valid even after registration is frozen.
	ptrType := reflect.PtrTo(baseType)
	var desc UnionDescriptor
	if baseType.Implements(unionDescriptorType) {
		desc = reflect.Zero(baseType).Interface().(UnionDescriptor)
	} else if ptrType.Implements(unionDescriptorType) {
		desc = reflect.New(baseType).Interface().(UnionDescriptor)
	} else {
		return nil, fmt.Errorf("union type %s must implement UnionDescriptor or be registered explicitly", baseType)
	}
	unionSer := NewUnionSerializer(desc.ForyUnionCases()...)
	if unionSer.initErr != nil {
		return nil, unionSer.initErr
	}
	ptrSer := &ptrToValueSerializer{valueSerializer: unionSer, valueBytes: int(baseType.Size())}

	valInfo := &TypeInfo{
		Type:         baseType,
		TypeID:       uint32(UNION),
		UserTypeID:   invalidUserTypeID,
		IdentityKind: IdentityUnbound,
		IsRegistered: false,
		Serializer:   unionSer,
		ValueBytes:   int(baseType.Size()),
		IsDynamic:    false,
		DispatchId:   GetDispatchId(baseType),
		hashValue:    calcTypeHash(baseType),
		NeedWriteRef: NeedWriteRef(UNION),
	}
	ptrInfo := &TypeInfo{
		Type:         ptrType,
		TypeID:       uint32(UNION),
		UserTypeID:   invalidUserTypeID,
		IdentityKind: IdentityUnbound,
		IsRegistered: false,
		Serializer:   ptrSer,
		ValueBytes:   int(baseType.Size()),
		IsDynamic:    false,
		DispatchId:   GetDispatchId(ptrType),
		hashValue:    calcTypeHash(ptrType),
		NeedWriteRef: NeedWriteRef(UNION),
	}

	// Publish value and pointer entries before lazy case initialization can recurse.
	r.typeToSerializers[baseType] = unionSer
	r.typeToSerializers[ptrType] = ptrSer
	r.typesInfo[baseType] = valInfo
	r.typesInfo[ptrType] = ptrInfo
	r.typePointerCache[typePointer(baseType)] = valInfo
	r.typePointerCache[typePointer(ptrType)] = ptrInfo

	if isPtr {
		return ptrInfo, nil
	}
	return valInfo, nil
}

func primitiveSerializerForType(t reflect.Type) (Serializer, TypeId, bool) {
	if t == durationType {
		return durationSerializer{}, DURATION, true
	}
	if isUnregisteredEnumType(t) {
		return &enumSerializer{type_: t, typeID: uint32(ENUM)}, ENUM, true
	}
	switch t.Kind() {
	case reflect.Bool:
		return boolSerializer{}, BOOL, true
	case reflect.Int8:
		return int8Serializer{}, INT8, true
	case reflect.Int16:
		return int16Serializer{}, INT16, true
	case reflect.Int32:
		return int32Serializer{}, VARINT32, true
	case reflect.Int64:
		return int64Serializer{}, VARINT64, true
	case reflect.Int:
		return intSerializer{}, VARINT64, true
	case reflect.Uint8:
		return byteSerializer{}, UINT8, true
	case reflect.Uint16:
		if t == float16Type {
			return float16Serializer{}, FLOAT16, true
		}
		if t == bfloat16Type {
			return bfloat16Serializer{}, BFLOAT16, true
		}
		return uint16Serializer{}, UINT16, true
	case reflect.Uint32:
		return uint32Serializer{}, VAR_UINT32, true
	case reflect.Uint64:
		return uint64Serializer{}, VAR_UINT64, true
	case reflect.Uint:
		return uintSerializer{}, VAR_UINT64, true
	case reflect.Float32:
		return float32Serializer{}, FLOAT32, true
	case reflect.Float64:
		return float64Serializer{}, FLOAT64, true
	case reflect.String:
		return stringSerializer{}, STRING, true
	default:
		return nil, UNKNOWN, false
	}
}

func (r *TypeResolver) getOrCreateTypeInfoByType(type_ reflect.Type) (*TypeInfo, error) {
	if type_ == nil {
		return nil, fmt.Errorf("nil type")
	}
	typePtr := typePointer(type_)
	if cachedInfo, ok := r.typePointerCache[typePtr]; ok {
		return cachedInfo, nil
	}
	if info, ok := r.typesInfo[type_]; ok {
		if info.Serializer == nil {
			serializer, err := r.createSerializer(type_, false)
			if err != nil {
				return nil, fmt.Errorf("failed to create serializer: %w", err)
			}
			info.Serializer = serializer
		}
		r.typePointerCache[typePtr] = info
		return info, nil
	}

	if optInfo, ok := getOptionalInfo(type_); ok {
		elemInfo, err := r.getOrCreateTypeInfoByType(optInfo.valueType)
		if err != nil {
			return nil, err
		}
		ser, err := r.createSerializer(type_, false)
		if err != nil {
			return nil, err
		}
		info := &TypeInfo{
			Type:         type_,
			TypeID:       elemInfo.TypeID,
			UserTypeID:   elemInfo.UserTypeID,
			IdentityKind: elemInfo.IdentityKind,
			IsRegistered: elemInfo.IsRegistered,
			Serializer:   ser,
			ValueBytes:   int(type_.Size()),
			NeedWriteRef: elemInfo.NeedWriteRef,
			DispatchId:   GetDispatchId(type_),
			hashValue:    calcTypeHash(type_),
		}
		r.typesInfo[type_] = info
		r.typePointerCache[typePtr] = info
		return info, nil
	}

	switch type_.Kind() {
	case reflect.Interface:
		return nil, fmt.Errorf("interface types must be registered explicitly")
	case reflect.Struct:
		if isUnionType(type_) {
			return r.getOrCreateLocalUnionTypeInfo(type_)
		}
		return r.getOrCreateLocalStructTypeInfo(type_)
	case reflect.Ptr:
		elemType := type_.Elem()
		if elemType.Kind() == reflect.Struct && isUnionType(elemType) {
			return r.getOrCreateLocalUnionTypeInfo(type_)
		}
		if elemType.Kind() == reflect.Struct && !isUnionType(elemType) &&
			elemType != dateType && elemType != timestampType && elemType != decimalType {
			return r.getOrCreateLocalStructTypeInfo(type_)
		}
		if elemInfo, ok := r.typesInfo[elemType]; ok {
			elemSerializer := elemInfo.Serializer
			if elemSerializer == nil {
				var err error
				elemSerializer, err = r.getSerializerByType(elemType, false)
				if err != nil {
					return nil, err
				}
			}
			var ptrSerializer Serializer
			if elemType.Kind() == reflect.Interface {
				ptrSerializer = &ptrToInterfaceSerializer{}
			} else {
				ptrSerializer = &ptrToValueSerializer{valueSerializer: elemSerializer, valueBytes: int(elemType.Size())}
			}
			ptrInfo := &TypeInfo{
				Type:            type_,
				FullNameBytes:   elemInfo.FullNameBytes,
				PkgPathBytes:    elemInfo.PkgPathBytes,
				NameBytes:       elemInfo.NameBytes,
				IsDynamic:       elemInfo.IsDynamic,
				IsRegistered:    elemInfo.IsRegistered,
				IdentityKind:    elemInfo.IdentityKind,
				TypeID:          elemInfo.TypeID,
				UserTypeID:      elemInfo.UserTypeID,
				DispatchId:      elemInfo.DispatchId,
				Serializer:      ptrSerializer,
				ValueBytes:      elemInfo.ValueBytes,
				NeedWriteDef:    elemInfo.NeedWriteDef,
				NeedWriteRef:    elemInfo.NeedWriteRef,
				hashValue:       elemInfo.hashValue,
				localHeaderHash: elemInfo.localHeaderHash,
				TypeDef:         elemInfo.TypeDef,
			}
			r.typesInfo[type_] = ptrInfo
			r.typePointerCache[typePtr] = ptrInfo
			return ptrInfo, nil
		}
		if elemType.Kind() == reflect.Interface {
			ptrInfo := &TypeInfo{
				Type:       type_,
				TypeID:     0,
				UserTypeID: invalidUserTypeID,
				Serializer: &ptrToInterfaceSerializer{},
				ValueBytes: int(type_.Size()),
				IsDynamic:  true,
			}
			r.typesInfo[type_] = ptrInfo
			r.typePointerCache[typePtr] = ptrInfo
			return ptrInfo, nil
		}
		elemInfo, err := r.getOrCreateTypeInfoByType(elemType)
		if err != nil {
			return nil, fmt.Errorf("pointer element type %v: %w", elemType, err)
		}
		ptrSerializer := &ptrToValueSerializer{valueSerializer: elemInfo.Serializer, valueBytes: int(elemType.Size())}
		ptrInfo := &TypeInfo{
			Type:         type_,
			TypeID:       elemInfo.TypeID,
			UserTypeID:   elemInfo.UserTypeID,
			IdentityKind: elemInfo.IdentityKind,
			IsRegistered: elemInfo.IsRegistered,
			Serializer:   ptrSerializer,
			ValueBytes:   int(elemType.Size()),
			NeedWriteRef: elemInfo.NeedWriteRef,
		}
		r.typesInfo[type_] = ptrInfo
		r.typePointerCache[typePtr] = ptrInfo
		return ptrInfo, nil
	case reflect.Array:
		elem := type_.Elem()
		var arrayTypeID uint32
		var serializer Serializer
		if isBuiltinPrimitiveElem(elem) {
			switch elem.Kind() {
			case reflect.Bool:
				arrayTypeID = BOOL_ARRAY
				serializer = boolArraySerializer{arrayType: type_}
			case reflect.Int8:
				arrayTypeID = INT8_ARRAY
				serializer = int8ArraySerializer{arrayType: type_}
			case reflect.Int16:
				arrayTypeID = INT16_ARRAY
				serializer = int16ArraySerializer{arrayType: type_}
			case reflect.Int32:
				arrayTypeID = INT32_ARRAY
				serializer = int32ArraySerializer{arrayType: type_}
			case reflect.Int64:
				arrayTypeID = INT64_ARRAY
				serializer = int64ArraySerializer{arrayType: type_}
			case reflect.Uint8:
				arrayTypeID = BINARY
				serializer = uint8ArraySerializer{arrayType: type_}
			case reflect.Float32:
				arrayTypeID = FLOAT32_ARRAY
				serializer = float32ArraySerializer{arrayType: type_}
			case reflect.Float64:
				arrayTypeID = FLOAT64_ARRAY
				serializer = float64ArraySerializer{arrayType: type_}
			case reflect.Int:
				if intSize == 8 {
					arrayTypeID = INT64_ARRAY
					serializer = int64ArraySerializer{arrayType: type_}
				} else {
					arrayTypeID = INT32_ARRAY
					serializer = int32ArraySerializer{arrayType: type_}
				}
			case reflect.Uint16:
				if elem == float16Type {
					arrayTypeID = FLOAT16_ARRAY
					serializer = float16ArraySerializer{arrayType: type_}
				} else if elem == bfloat16Type {
					arrayTypeID = BFLOAT16_ARRAY
					serializer = bfloat16ArraySerializer{arrayType: type_}
				} else {
					arrayTypeID = UINT16_ARRAY
					serializer = uint16ArraySerializer{arrayType: type_}
				}
			case reflect.Uint32:
				arrayTypeID = UINT32_ARRAY
				serializer = uint32ArraySerializer{arrayType: type_}
			case reflect.Uint64:
				arrayTypeID = UINT64_ARRAY
				serializer = uint64ArraySerializer{arrayType: type_}
			case reflect.Uint:
				if intSize == 8 {
					arrayTypeID = UINT64_ARRAY
					serializer = uint64ArraySerializer{arrayType: type_}
				} else {
					arrayTypeID = UINT32_ARRAY
					serializer = uint32ArraySerializer{arrayType: type_}
				}
			}
		}
		if serializer == nil {
			arrayTypeID = LIST
			var err error
			serializer, err = r.createSerializer(type_, false)
			if err != nil {
				return nil, err
			}
		}
		arrayInfo := &TypeInfo{
			Type:         type_,
			TypeID:       arrayTypeID,
			UserTypeID:   invalidUserTypeID,
			Serializer:   serializer,
			ValueBytes:   int(type_.Size()),
			NeedWriteRef: NeedWriteRef(TypeId(arrayTypeID)),
		}
		r.typesInfo[type_] = arrayInfo
		r.typePointerCache[typePtr] = arrayInfo
		return arrayInfo, nil
	case reflect.Slice:
		ser, err := r.createSerializer(type_, false)
		if err != nil {
			return nil, err
		}
		typeID := uint32(LIST)
		elem := type_.Elem()
		if isBuiltinPrimitiveElem(elem) {
			switch elem.Kind() {
			case reflect.Bool:
				typeID = BOOL_ARRAY
			case reflect.Int8:
				typeID = INT8_ARRAY
			case reflect.Int16:
				typeID = INT16_ARRAY
			case reflect.Int32:
				typeID = INT32_ARRAY
			case reflect.Int64, reflect.Int:
				typeID = INT64_ARRAY
			case reflect.Uint8:
				typeID = BINARY
			case reflect.Uint16:
				if elem == float16Type {
					typeID = FLOAT16_ARRAY
				} else if elem == bfloat16Type {
					typeID = BFLOAT16_ARRAY
				} else {
					typeID = UINT16_ARRAY
				}
			case reflect.Uint32:
				typeID = UINT32_ARRAY
			case reflect.Uint64, reflect.Uint:
				typeID = UINT64_ARRAY
			case reflect.Float32:
				typeID = FLOAT32_ARRAY
			case reflect.Float64:
				typeID = FLOAT64_ARRAY
			}
		}
		info := &TypeInfo{
			Type:         type_,
			TypeID:       typeID,
			UserTypeID:   invalidUserTypeID,
			Serializer:   ser,
			ValueBytes:   int(type_.Size()),
			DispatchId:   GetDispatchId(type_),
			hashValue:    calcTypeHash(type_),
			NeedWriteRef: NeedWriteRef(TypeId(typeID)),
		}
		r.typeToSerializers[type_] = ser
		r.typesInfo[type_] = info
		r.typePointerCache[typePtr] = info
		return info, nil
	case reflect.Map:
		ser, err := r.createSerializer(type_, false)
		if err != nil {
			return nil, err
		}
		typeID := uint32(MAP)
		if isSetReflectType(type_) {
			typeID = uint32(SET)
		}
		info := &TypeInfo{
			Type:         type_,
			TypeID:       typeID,
			UserTypeID:   invalidUserTypeID,
			Serializer:   ser,
			ValueBytes:   int(type_.Size()),
			DispatchId:   GetDispatchId(type_),
			hashValue:    calcTypeHash(type_),
			NeedWriteRef: NeedWriteRef(TypeId(typeID)),
		}
		r.typeToSerializers[type_] = ser
		r.typesInfo[type_] = info
		r.typePointerCache[typePtr] = info
		return info, nil
	default:
		if ser, typeID, ok := primitiveSerializerForType(type_); ok {
			info := &TypeInfo{
				Type:         type_,
				TypeID:       uint32(typeID),
				UserTypeID:   invalidUserTypeID,
				Serializer:   ser,
				ValueBytes:   int(type_.Size()),
				DispatchId:   GetDispatchId(type_),
				hashValue:    calcTypeHash(type_),
				NeedWriteRef: NeedWriteRef(typeID),
			}
			r.typeToSerializers[type_] = ser
			r.typesInfo[type_] = info
			r.typePointerCache[typePtr] = info
			return info, nil
		}
		return nil, fmt.Errorf("type %v not supported", type_)
	}
}

// getOrCreateLocalTargetTypeInfo returns local target metadata (registered or lazy UNBOUND struct)
// without failing on non-struct/non-user types.
func (r *TypeResolver) getOrCreateLocalTargetTypeInfo(baseType reflect.Type) *TypeInfo {
	if baseType == nil {
		return nil
	}
	typePtr := typePointer(baseType)
	if cachedInfo, ok := r.typePointerCache[typePtr]; ok {
		return cachedInfo
	}
	if info := r.getTypeInfoByType(baseType); info != nil {
		return info
	}
	if baseType.Kind() == reflect.Struct && isUnionType(baseType) {
		info, err := r.getOrCreateLocalUnionTypeInfo(baseType)
		if err == nil {
			return info
		}
		return nil
	}
	if baseType.Kind() == reflect.Struct && !isUnionType(baseType) &&
		baseType != dateType && baseType != timestampType && baseType != decimalType {
		info, err := r.getOrCreateLocalStructTypeInfo(baseType)
		if err == nil {
			return info
		}
	}
	return nil
}

func (r *TypeResolver) registerType(
	type_ reflect.Type,
	typeID uint32,
	identityKind IdentityKind,
	userTypeID uint32,
	namespace string,
	typeName string,
	serializer Serializer,
	internal bool,
	isRegistered bool,
) (*TypeInfo, error) {
	// Input validation
	if type_ == nil {
		panic("nil type")
	}
	if typeName == "" && namespace != "" {
		panic("namespace provided without typeName")
	}
	if internal && typeID > internalTypeIDLimit {
		panic(fmt.Sprintf("internal type id overflow: %d", typeID))
	}
	if internal && serializer != nil {
		if err := r.registerSerializer(type_, TypeId(typeID), serializer); err != nil {
			panic(fmt.Errorf("impossible error: %s", err))
		}
	}
	// Serializer initialization
	if !internal && serializer == nil {
		var err error
		serializer = r.typeToSerializers[type_] // Check pre-registered serializers
		if serializer == nil {
			// Create new serializer if not found
			if serializer, err = r.createSerializer(type_, false); err != nil {
				panic(fmt.Sprintf("failed to create serializer: %v", err))
			}
		}
	}

	// Encode type metadata strings
	var nsBytes, typeBytes *MetaStringBytes
	if typeName != "" {
		// Handle namespace extraction from typeName if needed
		if namespace == "" {
			if lastDot := strings.LastIndex(typeName, "."); lastDot != -1 {
				namespace = typeName[:lastDot]
				typeName = typeName[lastDot+1:]
			}
		}

		nsMeta, _ := r.namespaceEncoder.EncodePackage(namespace)
		if nsBytes = r.metaStringResolver.GetMetaStrBytes(&nsMeta); nsBytes == nil {
			panic("failed to encode namespace")
		}

		typeMeta, _ := r.typeNameEncoder.EncodeTypeName(typeName)
		if typeBytes = r.metaStringResolver.GetMetaStrBytes(&typeMeta); typeBytes == nil {
			panic("failed to encode type name")
		}
	}

	// Build complete type information structure
	valueBytes := 0
	if type_ != nil {
		valueBytes = int(type_.Size())
	}
	typeInfo := &TypeInfo{
		Type:         type_,
		TypeID:       typeID,
		UserTypeID:   userTypeID,
		IdentityKind: identityKind,
		IsRegistered: isRegistered,
		Serializer:   serializer,
		ValueBytes:   valueBytes,
		PkgPathBytes: nsBytes,   // Encoded namespace bytes
		NameBytes:    typeBytes, // Encoded type name bytes
		IsDynamic:    isDynamicType(type_),
		DispatchId:   GetDispatchId(type_), // Static type ID for fast path
		hashValue:    calcTypeHash(type_),  // Precomputed hash for fast lookups
		NeedWriteRef: NeedWriteRef(TypeId(typeID)),
	}
	if structSer, ok := serializer.(*structSerializer); ok {
		structSer.typeID = typeID
		structSer.userTypeID = userTypeID
	}
	// Update resolver caches:
	r.typesInfo[type_] = typeInfo
	if isRegistered && typeName != "" {
		nameKey := [2]string{namespace, typeName}
		// For struct types, prefer value type over pointer type in namedTypeToTypeInfo
		// This prevents pointer type from overwriting value type registration
		if existing, exists := r.namedTypeToTypeInfo[nameKey]; !exists {
			r.namedTypeToTypeInfo[nameKey] = typeInfo
		} else if type_.Kind() != reflect.Ptr && existing.Type.Kind() == reflect.Ptr {
			r.namedTypeToTypeInfo[nameKey] = typeInfo
		}
		// Cache by hashed namespace/name bytes
		r.nsTypeToTypeInfo[nsTypeKey{nsBytes.Hashcode, typeBytes.Hashcode}] = typeInfo
	}

	// Cache by type ID (for cross-language support)
	if isRegistered &&
		(isTypedUserType(TypeId(typeID)) || (TypeId(typeID) == COMPATIBLE_STRUCT && identityKind == IdentityByID)) &&
		userTypeID != invalidUserTypeID {
		if _, ok := r.userTypeIdToTypeInfo[userTypeID]; !ok {
			r.userTypeIdToTypeInfo[userTypeID] = typeInfo
		}
	} else if !isUserDefinedType(TypeId(typeID)) {
		if _, ok := r.typeIDToTypeInfo[typeID]; !ok {
			r.typeIDToTypeInfo[typeID] = typeInfo
		}
	}
	return typeInfo, nil
}

func calcTypeHash(type_ reflect.Type) uint64 {
	// Implement proper hash calculation based on type
	h := fnv.New64a()
	h.Write([]byte(type_.PkgPath()))
	h.Write([]byte(type_.Name()))
	h.Write([]byte(type_.Kind().String()))
	return h.Sum64()
}

func (r *TypeResolver) metaShareEnabled() bool {
	return r.fory != nil && r.fory.metaContext != nil && r.fory.config.Compatible
}

func (r *TypeResolver) structTypeID(type_ reflect.Type, identityKind IdentityKind) TypeId {
	useCompatible := r.metaShareEnabled()
	if useCompatible {
		if evolving, ok := structEvolvingOverride(type_); ok && !evolving {
			useCompatible = false
		}
	}
	if useCompatible {
		return COMPATIBLE_STRUCT
	}
	switch identityKind {
	case IdentityByID:
		return TYPED_STRUCT
	case IdentityByName:
		return NAMED_STRUCT
	default:
		return STRUCT
	}
}

func (r *TypeResolver) structFieldTypeID(type_ reflect.Type) TypeId {
	useCompatible := r.metaShareEnabled()
	if useCompatible {
		if evolving, ok := structEvolvingOverride(type_); ok && !evolving {
			useCompatible = false
		}
	}
	if useCompatible {
		return COMPATIBLE_STRUCT
	}
	return STRUCT
}

// WriteTypeInfo writes type info to buffer.
func (r *TypeResolver) WriteTypeInfo(buffer *ByteBuffer, typeInfo *TypeInfo, err *Error) {
	if typeInfo == nil {
		return
	}
	typeID := typeInfo.TypeID
	buffer.WriteUint8(uint8(typeID))

	// Fory 2.0 orthogonal wire TypeId framing:
	// - ENUM/STRUCT/EXT/UNION (UNBOUND): 1-byte type ID only
	// - TYPED_ENUM/TYPED_STRUCT/TYPED_EXT/TYPED_UNION: 1-byte type ID + varuint32 userTypeID
	// - COMPATIBLE_STRUCT: 1-byte type ID + shared TypeDef (UNBOUND, BY_ID, or BY_NAME)
	// - NAMED_ENUM/NAMED_STRUCT/NAMED_EXT/NAMED_UNION: shared identity-only TypeDef or MetaStrings
	switch TypeId(typeID) {
	case TYPED_ENUM, TYPED_STRUCT, TYPED_EXT, TYPED_UNION:
		buffer.WriteVarUint32(typeInfo.UserTypeID)
	case COMPATIBLE_STRUCT:
		r.writeSharedTypeMeta(buffer, typeInfo, err)
	case NAMED_ENUM, NAMED_STRUCT, NAMED_EXT, NAMED_UNION:
		if r.metaShareEnabled() {
			r.writeSharedTypeMeta(buffer, typeInfo, err)
			return
		}
		r.metaStringResolver.WriteMetaStringBytes(buffer, typeInfo.PkgPathBytes, err)
		r.metaStringResolver.WriteMetaStringBytes(buffer, typeInfo.NameBytes, err)
	default:
		break
	}
}

func (r *TypeResolver) writeSharedTypeMeta(buffer *ByteBuffer, typeInfo *TypeInfo, err *Error) {
	context := r.fory.MetaContext()
	key := typePointer(typeInfo.Type)
	writeTypeDefInline := func() {
		typeDef := typeInfo.TypeDef
		if typeDef == nil {
			var typeDefErr error
			typeDef, typeDefErr = r.localTypeDef(typeInfo)
			if typeDefErr != nil {
				err.SetError(typeDefErr)
				return
			}
		}
		typeDef.writeTypeDef(buffer, err)
	}
	writeTypeDefWithZeroMarker := func() {
		typeDef := typeInfo.TypeDef
		if typeDef == nil {
			var typeDefErr error
			typeDef, typeDefErr = r.localTypeDef(typeInfo)
			if typeDefErr != nil {
				err.SetError(typeDefErr)
				return
			}
		}
		buffer.WriteUint8(0)
		typeDef.writeTypeDef(buffer, err)
	}
	if !context.typeMapActive {
		if !context.hasFirstType {
			context.hasFirstType = true
			context.firstTypePtr = key
			// New type: index << 1, LSB=0, followed by TypeDef bytes inline
			writeTypeDefWithZeroMarker()
			return
		}
		if key == context.firstTypePtr {
			// Reference to first type: (0 << 1) | 1
			buffer.WriteUint8(1)
			return
		}
		context.typeMapActive = true
		if context.typeMap == nil {
			context.typeMap = make(map[uintptr]uint32, 8)
		} else if len(context.typeMap) != 0 {
			for k := range context.typeMap {
				delete(context.typeMap, k)
			}
		}
		context.typeMap[context.firstTypePtr] = 0
	} else if key == context.firstTypePtr {
		buffer.WriteUint8(1)
		return
	}

	if index, exists := context.typeMap[key]; exists {
		// Reference to previously written type: (index << 1) | 1, LSB=1
		marker := (index << 1) | 1
		if marker < 0x80 {
			buffer.WriteUint8(uint8(marker))
		} else {
			buffer.WriteVarUint32(marker)
		}
		return
	}

	// New type: index << 1, LSB=0, followed by TypeDef bytes inline
	newIndex := uint32(len(context.typeMap))
	marker := newIndex << 1
	if marker < 0x80 {
		buffer.WriteUint8(uint8(marker))
	} else {
		buffer.WriteVarUint32(marker)
	}
	context.typeMap[key] = newIndex
	writeTypeDefInline()
}

func (r *TypeResolver) getTypeDef(typ reflect.Type, create bool) (*TypeDef, error) {
	// Normalize pointer types to their element type for consistent caching.
	if typ.Kind() == reflect.Ptr {
		typ = typ.Elem()
	}

	if existingTypeDef, exists := r.typeToTypeDef[typ]; exists {
		return existingTypeDef, nil
	}

	if !create {
		return nil, fmt.Errorf("TypeDef not found for type %s", typ)
	}

	zero := reflect.Zero(typ)
	typeDef, err := buildTypeDef(r.fory, zero)
	if err != nil {
		return nil, err
	}
	r.typeToTypeDef[typ] = typeDef
	return typeDef, nil
}

//go:noinline
func (r *TypeResolver) remoteTypeDefCacheKey(td *TypeDef, targetType reflect.Type) (any, error) {
	var typeKey any
	switch td.identityKind {
	case IdentityByName:
		if td.nsName == nil || td.typeName == nil {
			return nil, fmt.Errorf("named remote metadata is missing namespace or type name")
		}
		namespace, err := r.namespaceDecoder.Decode(td.nsName.Data, td.nsName.Encoding)
		if err != nil {
			return nil, err
		}
		typeName, err := r.typeNameDecoder.Decode(td.typeName.Data, td.typeName.Encoding)
		if err != nil {
			return nil, err
		}
		typeKey = namespace + "\x00" + typeName
	case IdentityByID:
		typeKey = td.userTypeId
	case IdentityUnbound:
		if targetType != nil {
			typeKey = unboundTargetQuotaKey{targetPtr: typePointer(targetType)}
		} else {
			typeKey = unboundTargetQuotaKey{targetPtr: 0}
		}
	default:
		return nil, fmt.Errorf("invalid TypeDef identity kind %d", td.identityKind)
	}
	versionsForType := r.remoteSchemaVersionsByType[typeKey]
	if versionsForType == 0 && len(r.remoteSchemaVersionsByType) >= maxRemoteTypeKeys {
		return nil, nil
	}
	if versionsForType >= r.fory.config.MaxSchemaVersionsPerType {
		return nil, nil
	}
	acceptedTypeCount := len(r.remoteSchemaVersionsByType)
	if versionsForType == 0 {
		acceptedTypeCount++
	}
	if r.totalAcceptedSchemaVersions >= int64(minRemoteTypeDefLimit) &&
		r.totalAcceptedSchemaVersions/int64(acceptedTypeCount) >=
			int64(r.fory.config.MaxAverageSchemaVersionsPerType) {
		return nil, nil
	}
	return typeKey, nil
}

func (r *TypeResolver) recordRemoteTypeDef(typeKey any) {
	versionsForType := r.remoteSchemaVersionsByType[typeKey]
	r.remoteSchemaVersionsByType[typeKey] = versionsForType + 1
	r.totalAcceptedSchemaVersions++
}

func (r *TypeResolver) ensureLocalHeaderHash(localInfo *TypeInfo) (uint64, bool) {
	if localInfo == nil {
		return 0, false
	}
	if localInfo.localHeaderHash != 0 {
		return localInfo.localHeaderHash, true
	}
	localTd, err := r.localTypeDef(localInfo)
	if err != nil || localTd == nil {
		return 0, false
	}
	if localTd.headerHash == 0 {
		h, ok := encodedTypeDefIdentity(localTd.encoded)
		if !ok {
			return 0, false
		}
		localTd.headerHash = h
	}
	localInfo.localHeaderHash = localTd.headerHash
	return localInfo.localHeaderHash, true
}

func (r *TypeResolver) cacheAdaptedTypeInfo(localInfo *TypeInfo, identity uint64, adapted *TypeInfo) {
	if localInfo == nil || adapted == nil {
		return
	}
	for i := range localInfo.adapted {
		if localInfo.adapted[i].headerHash == identity {
			localInfo.adapted[i].typeInfo = adapted
			localInfo.lastAdaptedHash = identity
			localInfo.lastAdaptedInfo = adapted
			return
		}
	}
	if len(localInfo.adapted) < r.fory.config.MaxSchemaVersionsPerType {
		localInfo.adapted = append(localInfo.adapted, adaptedTypeEntry{
			headerHash: identity,
			typeInfo:   adapted,
		})
	}
	localInfo.lastAdaptedHash = identity
	localInfo.lastAdaptedInfo = adapted
}

//go:noinline
func (r *TypeResolver) resolveMetaBackRefSlow(
	info *TypeInfo,
	wireTypeID TypeId,
	expectedType reflect.Type,
	forSkip bool,
	err *Error,
) *TypeInfo {
	if info == nil {
		err.SetError(DeserializationError("missing TypeInfo for metadata back-reference"))
		return nil
	}
	if TypeId(info.TypeID) != wireTypeID {
		err.SetError(DeserializationErrorf(
			"metadata back-reference kind %d does not match wire type ID %d", info.TypeID, wireTypeID))
		return nil
	}
	if expectedType == nil {
		// Untargeted dynamic read or skip: never leak a target-bound TypeInfo for an UNBOUND
		// or unregistered wire TypeDef into dynamic any!
		if info.IdentityKind == IdentityUnbound ||
			(info.TypeDef != nil && info.TypeDef.identityKind == IdentityUnbound) {
			if forSkip && info.TypeDef != nil {
				return info.TypeDef.getSkipTypeInfo()
			}
			err.SetError(DeserializationErrorf("cannot materialize UNBOUND metadata back-reference without target type"))
			return nil
		}
		if info.TypeDef != nil && info.TypeDef.type_ == nil {
			if forSkip {
				return info.TypeDef.getSkipTypeInfo()
			}
			ti, buildErr := info.TypeDef.getOrBuildTypeInfo(r)
			if buildErr != nil {
				err.SetError(buildErr)
				return nil
			}
			return ti
		}
		if info.Serializer == nil && !forSkip {
			err.SetError(fmt.Errorf("TypeInfo has nil Serializer (type=%v, typeID=%d)", info.Type, info.TypeID))
			return nil
		}
		return info
	}

	baseExpected := expectedType
	for baseExpected.Kind() == reflect.Ptr {
		baseExpected = baseExpected.Elem()
	}
	if info.Type == baseExpected && info.Serializer != nil {
		return info
	}
	// If the wire metadata carried a registered local identity that resolves to a different
	// concrete type, reject the mismatch.
	if info.IsRegistered && info.Type != nil {
		actualBase := info.Type
		for actualBase.Kind() == reflect.Ptr {
			actualBase = actualBase.Elem()
		}
		if actualBase != baseExpected {
			err.SetError(DeserializationErrorf(
				"wire concrete type %v does not match declared type %v", info.Type, baseExpected))
			return nil
		}
		return info
	}
	// UNBOUND or unregistered remote TypeDef shared across distinct structural targets
	// (e.g., Point2D and Vector2D sharing an UNBOUND TypeDef back-ref).
	td := info.TypeDef
	if td == nil && info.Type != nil {
		td, _ = r.localTypeDef(info)
	}
	if td == nil {
		err.SetError(DeserializationErrorf("wire type cannot be materialized as %v", expectedType))
		return nil
	}
	if td.identityKind != IdentityUnbound && td.type_ != nil && td.type_ != baseExpected {
		err.SetError(DeserializationErrorf(
			"wire concrete type %v does not match declared type %v", td.type_, baseExpected))
		return nil
	}
	return r.resolveCachedTypeDef(td, baseExpected, forSkip, err)
}

func (r *TypeResolver) resolveCachedTypeDef(
	td *TypeDef,
	baseExpected reflect.Type,
	forSkip bool,
	err *Error,
) *TypeInfo {
	if baseExpected == nil {
		if td.identityKind == IdentityUnbound {
			if forSkip {
				return td.getSkipTypeInfo()
			}
			err.SetError(DeserializationErrorf("cannot materialize UNBOUND wire type without target type"))
			return nil
		}
		if forSkip && td.type_ == nil {
			return td.getSkipTypeInfo()
		}
		ti, buildErr := td.getOrBuildTypeInfo(r)
		if buildErr != nil {
			err.SetError(buildErr)
			return nil
		}
		return ti
	}
	if td.identityKind != IdentityUnbound && td.type_ != nil && td.type_ != baseExpected {
		err.SetError(DeserializationErrorf(
			"wire concrete type %v does not match declared type %v", td.type_, baseExpected))
		return nil
	}
	localInfo := r.getOrCreateLocalTargetTypeInfo(baseExpected)
	if localInfo != nil && td.headerHash != 0 {
		if TypeId(localInfo.TypeID) == TypeId(td.typeId) {
			if localHash, ok := r.ensureLocalHeaderHash(localInfo); ok && localHash == td.headerHash {
				return localInfo
			}
		}
		if localInfo.lastAdaptedHash == td.headerHash && localInfo.lastAdaptedInfo != nil &&
			TypeId(localInfo.lastAdaptedInfo.TypeID) == TypeId(td.typeId) {
			return localInfo.lastAdaptedInfo
		}
		for i := range localInfo.adapted {
			if localInfo.adapted[i].headerHash == td.headerHash &&
				TypeId(localInfo.adapted[i].typeInfo.TypeID) == TypeId(td.typeId) {
				adapted := localInfo.adapted[i].typeInfo
				localInfo.lastAdaptedHash = td.headerHash
				localInfo.lastAdaptedInfo = adapted
				return adapted
			}
		}
	}
	adapted, buildErr := td.buildTypeInfoForTarget(r, baseExpected)
	if buildErr != nil {
		err.SetError(buildErr)
		return nil
	}
	if localInfo != nil && td.headerHash != 0 {
		r.cacheAdaptedTypeInfo(localInfo, td.headerHash, adapted)
	}
	return adapted
}

func (r *TypeResolver) readSharedTypeMeta(
	buffer *ByteBuffer, wireTypeID TypeId, expectedType reflect.Type, forSkip bool, err *Error,
) *TypeInfo {
	context := r.fory.MetaContext()
	if context == nil {
		err.SetError(fmt.Errorf("MetaContext is nil - ensure compatible mode is enabled"))
		return nil
	}

	// Read index marker using streaming protocol
	indexMarker := buffer.ReadVarUint32(err)
	if err.HasError() {
		return nil
	}

	isRef := (indexMarker & 1) == 1
	index := int32(indexMarker >> 1)

	if isRef {
		// Reference to previously read type
		if index < 0 || index >= int32(len(context.readTypeInfos)) {
			err.SetError(fmt.Errorf("TypeInfo not found for index %d (have %d type infos)", index, len(context.readTypeInfos)))
			return nil
		}
		info := context.readTypeInfos[index]
		// Fast path: exact target match with matching wire kind.
		if expectedType != nil && info.Type == expectedType && info.Serializer != nil && TypeId(info.TypeID) == wireTypeID {
			return info
		}
		return r.resolveMetaBackRefSlow(info, wireTypeID, expectedType, forSkip, err)
	}

	// New type - read TypeDef header inline
	id := buffer.ReadInt64(err)
	if err.HasError() {
		return nil
	}
	identity := typeDefIdentity(id)

	var baseExpected reflect.Type
	if expectedType != nil {
		baseExpected = expectedType
		for baseExpected.Kind() == reflect.Ptr {
			baseExpected = baseExpected.Elem()
		}
		if localInfo := r.getOrCreateLocalTargetTypeInfo(baseExpected); localInfo != nil {
			// L0: exact local schema identity match (1 integer compare, skips body, no remote cache).
			if TypeId(localInfo.TypeID) == wireTypeID {
				if localHash, ok := r.ensureLocalHeaderHash(localInfo); ok && localHash == identity {
					skipTypeDef(buffer, id, err)
					if err.HasError() {
						return nil
					}
					context.readTypeInfos = append(context.readTypeInfos, localInfo)
					return localInfo
				}
			}
			// L2 1-slot hot hit: previously validated & adapted non-local schema for this target.
			if localInfo.lastAdaptedHash == identity && localInfo.lastAdaptedInfo != nil &&
				TypeId(localInfo.lastAdaptedInfo.TypeID) == wireTypeID {
				skipTypeDef(buffer, id, err)
				if err.HasError() {
					return nil
				}
				context.readTypeInfos = append(context.readTypeInfos, localInfo.lastAdaptedInfo)
				return localInfo.lastAdaptedInfo
			}
			// L2 linear scan over primitive uint64 hashes on this local target.
			for i := range localInfo.adapted {
				if localInfo.adapted[i].headerHash == identity &&
					TypeId(localInfo.adapted[i].typeInfo.TypeID) == wireTypeID {
					skipTypeDef(buffer, id, err)
					if err.HasError() {
						return nil
					}
					adapted := localInfo.adapted[i].typeInfo
					localInfo.lastAdaptedHash = identity
					localInfo.lastAdaptedInfo = adapted
					context.readTypeInfos = append(context.readTypeInfos, adapted)
					return adapted
				}
			}
		}
	}

	// L1: target-independent checked wire TypeDef cache.
	existingTd, exists := r.defIdToTypeDef[identity]
	if !exists {
		return r.readTypeDefInfo(buffer, id, wireTypeID, context, baseExpected, forSkip, err)
	}
	if TypeId(existingTd.typeId) != wireTypeID {
		err.SetError(DeserializationErrorf(
			"TypeDef kind %d does not match wire type ID %d", existingTd.typeId, wireTypeID))
		return nil
	}
	// The top 52 header bits are the checked TypeDef identity. Low header bits describe only
	// the current frame; skipTypeDef consumes its current size form without revalidation.
	skipTypeDef(buffer, id, err)
	if err.HasError() {
		return nil
	}
	typeInfo := r.resolveCachedTypeDef(existingTd, baseExpected, forSkip, err)
	if err.HasError() {
		return nil
	}
	context.readTypeInfos = append(context.readTypeInfos, typeInfo)
	return typeInfo
}

//go:noinline
func (r *TypeResolver) readTypeDefInfo(
	buffer *ByteBuffer,
	id int64,
	wireTypeID TypeId,
	context *MetaContext,
	baseExpected reflect.Type,
	forSkip bool,
	err *Error,
) *TypeInfo {
	td := readTypeDef(r.fory, buffer, id, err)
	if err.HasError() {
		return nil
	}
	if TypeId(td.typeId) != wireTypeID {
		err.SetError(DeserializationErrorf(
			"TypeDef kind %d does not match wire type ID %d", td.typeId, wireTypeID))
		return nil
	}
	if baseExpected != nil && td.type_ != nil && td.type_ != baseExpected {
		// Reject a resolved concrete-owner mismatch before publishing any persistent or
		// root-local remote metadata state.
		err.SetError(DeserializationErrorf(
			"wire concrete type %v does not match declared type %v", td.type_, baseExpected))
		return nil
	}
	identity := typeDefIdentity(id)
	if localOwner := r.localTypeInfoForTypeDef(td); localOwner != nil {
		if localHash, ok := r.ensureLocalHeaderHash(localOwner); ok && localHash == identity {
			if baseExpected != nil {
				serializerForConcreteType(baseExpected, localOwner, err)
				if err.HasError() {
					return nil
				}
			}
			// Exact local metadata is a root-local owner. Only a validated non-local TypeDef
			// may enter the persistent remote checked cache or schema-version accounting.
			context.readTypeInfos = append(context.readTypeInfos, localOwner)
			return localOwner
		}
	}
	typeKey, limitErr := r.remoteTypeDefCacheKey(td, baseExpected)
	if limitErr != nil {
		err.SetError(limitErr)
		return nil
	}
	var typeInfo *TypeInfo
	if baseExpected != nil {
		var buildErr error
		typeInfo, buildErr = td.buildTypeInfoForTarget(r, baseExpected)
		if buildErr != nil {
			err.SetError(buildErr)
			return nil
		}
	} else if forSkip && td.type_ == nil {
		typeInfo = td.getSkipTypeInfo()
	} else {
		var buildErr error
		typeInfo, buildErr = td.getOrBuildTypeInfo(r)
		if buildErr != nil {
			err.SetError(buildErr)
			return nil
		}
	}
	// Quotas limit retention only; root metadata references keep uncached owners alive.
	if typeKey != nil {
		r.defIdToTypeDef[identity] = td
		r.recordRemoteTypeDef(typeKey)
		if baseExpected != nil {
			if localTarget := r.getOrCreateLocalTargetTypeInfo(baseExpected); localTarget != nil {
				r.cacheAdaptedTypeInfo(localTarget, identity, typeInfo)
			}
		}
	}
	context.readTypeInfos = append(context.readTypeInfos, typeInfo)
	return typeInfo
}

func (r *TypeResolver) localTypeInfoForTypeDef(td *TypeDef) *TypeInfo {
	var typeInfo *TypeInfo
	switch td.identityKind {
	case IdentityByName:
		if td.nsName == nil || td.typeName == nil {
			return nil
		}
		typeInfo = r.nsTypeToTypeInfo[nsTypeKey{td.nsName.Hashcode, td.typeName.Hashcode}]
		if typeInfo == nil {
			namespace, nsErr := r.namespaceDecoder.Decode(td.nsName.Data, td.nsName.Encoding)
			typeName, nameErr := r.typeNameDecoder.Decode(td.typeName.Data, td.typeName.Encoding)
			if nsErr == nil && nameErr == nil {
				typeInfo = r.namedTypeToTypeInfo[[2]string{namespace, typeName}]
			}
		}
	case IdentityByID:
		if td.userTypeId != invalidUserTypeID {
			typeInfo = r.userTypeIdToTypeInfo[td.userTypeId]
		}
	default:
		return nil
	}
	if typeInfo == nil {
		return nil
	}
	if typeInfo.Type != nil && typeInfo.Type.Kind() == reflect.Ptr {
		if valueInfo := r.typesInfo[typeInfo.Type.Elem()]; valueInfo != nil {
			typeInfo = valueInfo
		}
	}
	return typeInfo
}

func (r *TypeResolver) localTypeDef(typeInfo *TypeInfo) (*TypeDef, error) {
	if typeInfo == nil || typeInfo.Type == nil {
		return nil, nil
	}
	if typeInfo.TypeDef != nil {
		if typeInfo.localHeaderHash == 0 && typeInfo.TypeDef.headerHash != 0 {
			typeInfo.localHeaderHash = typeInfo.TypeDef.headerHash
		}
		return typeInfo.TypeDef, nil
	}
	type_ := typeInfo.Type
	if type_.Kind() == reflect.Ptr {
		type_ = type_.Elem()
	}
	typeDef, err := r.getTypeDef(type_, true)
	if err == nil {
		typeInfo.TypeDef = typeDef
		if typeDef != nil && typeDef.headerHash != 0 {
			typeInfo.localHeaderHash = typeDef.headerHash
		}
	}
	return typeDef, err
}

func (r *TypeResolver) createSerializer(type_ reflect.Type, mapInStruct bool) (s Serializer, err error) {
	if info, ok := getOptionalInfo(type_); ok {
		optionalType := type_
		if optionalType.Kind() == reflect.Ptr {
			optionalType = optionalType.Elem()
		}
		if err := validateOptionalValueType(info.valueType); err != nil {
			return nil, err
		}
		valueSerializer, err := r.getSerializerByType(info.valueType, false)
		if err != nil {
			return nil, err
		}
		if valueSerializer == nil {
			return nil, fmt.Errorf("no serializer found for optional element type %s", info.valueType)
		}
		return newOptionalSerializer(optionalType, info, valueSerializer), nil
	}
	kind := type_.Kind()
	switch kind {
	case reflect.Ptr:
		elemType := type_.Elem()
		elemKind := elemType.Kind()

		// Check for pointer to pointer (not supported)
		if elemKind == reflect.Ptr {
			return nil, fmt.Errorf("pointer to pointer is not supported but got type %s", type_)
		}

		// Check for pointer to interface
		if elemKind == reflect.Interface {
			return &ptrToInterfaceSerializer{}, nil
		}

		// For pointer to slice/map, just use the element type's serializer directly
		// because slices and maps are already reference types in Go
		if elemKind == reflect.Slice || elemKind == reflect.Map {
			return r.getSerializerByType(elemType, mapInStruct)
		}

		// Pointer to concrete value (struct, primitive, etc.)
		valueSerializer, err := r.getSerializerByType(elemType, false)
		if err != nil {
			return nil, err
		}
		if valueSerializer == nil {
			return nil, fmt.Errorf("no serializer found for element type %s", elemType)
		}
		return &ptrToValueSerializer{valueSerializer: valueSerializer, valueBytes: int(elemType.Size())}, nil
	case reflect.Slice:
		elem := type_.Elem()
		// Use optimized primitive slice serializers only for built-in primitive types
		// (not user-defined named numeric/string types such as enums).
		if isBuiltinPrimitiveElem(elem) {
			switch elem.Kind() {
			case reflect.Bool:
				return boolSliceSerializer{}, nil
			case reflect.Int8:
				return int8SliceSerializer{}, nil
			case reflect.Int16:
				return int16SliceSerializer{}, nil
			case reflect.Int32:
				return int32SliceSerializer{}, nil
			case reflect.Int64:
				return int64SliceSerializer{}, nil
			case reflect.Float32:
				return float32SliceSerializer{}, nil
			case reflect.Float64:
				return float64SliceSerializer{}, nil
			case reflect.Int:
				return intSliceSerializer{}, nil
			case reflect.Uint:
				return uintSliceSerializer{}, nil
			case reflect.Uint8:
				// []byte uses byteSliceSerializer
				return byteSliceSerializer{}, nil
			case reflect.Uint16:
				// Check for fory.Float16 (aliased to uint16)
				if elem == float16Type {
					return float16SliceSerializer{}, nil
				}
				// Check for fory.BFloat16 (aliased to uint16)
				if elem == bfloat16Type {
					return bfloat16SliceSerializer{}, nil
				}
				return uint16SliceSerializer{}, nil
			case reflect.Uint32:
				return uint32SliceSerializer{}, nil
			case reflect.Uint64:
				return uint64SliceSerializer{}, nil
			case reflect.String:
				return stringSliceSerializer{}, nil
			}
		}
		// For dynamic types, use dynamic slice serializer
		if isDynamicType(elem) {
			return newSliceDynSerializer(elem)
		} else {
			elemSerializer, err := r.getSerializerByType(type_.Elem(), false)
			if err != nil {
				return nil, err
			}
			// Always use xlang mode (LIST typeId) for non-primitive slices
			return newSliceSerializer(type_, elemSerializer, r.isXlang)
		}
	case reflect.Array:
		elem := type_.Elem()
		// For built-in primitive arrays, use the array serializers from array_primitive.go
		if isBuiltinPrimitiveElem(elem) {
			elemKind := elem.Kind()
			switch elemKind {
			case reflect.Bool:
				return boolArraySerializer{arrayType: type_}, nil
			case reflect.Int8:
				return int8ArraySerializer{arrayType: type_}, nil
			case reflect.Int16:
				return int16ArraySerializer{arrayType: type_}, nil
			case reflect.Int32:
				return int32ArraySerializer{arrayType: type_}, nil
			case reflect.Int64:
				return int64ArraySerializer{arrayType: type_}, nil
			case reflect.Uint8:
				return uint8ArraySerializer{arrayType: type_}, nil
			case reflect.Float32:
				return float32ArraySerializer{arrayType: type_}, nil
			case reflect.Float64:
				return float64ArraySerializer{arrayType: type_}, nil
			case reflect.Int:
				// Platform-dependent int type - use int32 or int64 array serializer
				if reflect.TypeOf(int(0)).Size() == 8 {
					return int64ArraySerializer{arrayType: type_}, nil
				}
				return int32ArraySerializer{arrayType: type_}, nil
			case reflect.Uint16:
				// Check for fory.Float16 (aliased to uint16)
				if elem == float16Type {
					return float16ArraySerializer{arrayType: type_}, nil
				}
				// Check for fory.BFloat16 (aliased to uint16)
				if elem == bfloat16Type {
					return bfloat16ArraySerializer{arrayType: type_}, nil
				}
				return uint16ArraySerializer{arrayType: type_}, nil
			case reflect.Uint32:
				return uint32ArraySerializer{arrayType: type_}, nil
			case reflect.Uint64:
				return uint64ArraySerializer{arrayType: type_}, nil
			case reflect.Uint:
				// Platform-dependent uint type - use uint32 or uint64 array serializer
				// Wire format uses INT32_ARRAY or INT64_ARRAY respectively
				if reflect.TypeOf(uint(0)).Size() == 8 {
					return uint64ArraySerializer{arrayType: type_}, nil
				}
				return uint32ArraySerializer{arrayType: type_}, nil
			}
		}

		if elem.Kind() == reflect.Interface || (elem.Kind() == reflect.Ptr && elem.Elem().Kind() == reflect.Interface) {
			return newArrayDynSerializer(elem)
		} else {
			elemSerializer, err := r.getSerializerByType(type_.Elem(), false)
			if err != nil {
				return nil, err
			}
			return &arrayConcreteValueSerializer{
				type_:          type_,
				elemSerializer: elemSerializer,
				referencable:   isRefType(type_.Elem(), r.isXlang),
			}, nil
		}
	case reflect.Map:
		// Check if this is a Set type (map[T]struct{} where value is empty struct)
		// This includes both fory.Set[T] and raw map[T]struct{}
		if isSetReflectType(type_) {
			keyBytes := int(type_.Key().Size())
			valueBytes := int(type_.Elem().Size())
			return setSerializer{
				declaredElemType:  type_.Key(),
				type_:             type_,
				keyBytes:          keyBytes,
				valueBytes:        valueBytes,
				declaredElemBytes: keyBytes,
				maxLength:         maxGraphCount(keyBytes + valueBytes),
			}, nil
		}
		hasKeySerializer, hasValueSerializer := !isDynamicType(type_.Key()), !isDynamicType(type_.Elem())
		// Determine key/value referencability using isRefType which handles xlang mode
		keyReferencable := isRefType(type_.Key(), r.isXlang)
		valueReferencable := isRefType(type_.Elem(), r.isXlang)
		if hasKeySerializer || hasValueSerializer {
			var keySerializer, valueSerializer Serializer
			keyDeclType := false
			valueDeclType := false
			if hasKeySerializer {
				keySerializer, err = r.getSerializerByType(type_.Key(), false)
				if err != nil {
					return nil, err
				}
				keyTypeID := r.getTypeIdByType(type_.Key())
				if keyTypeID == 0 {
					keyTypeID = typeIdFromKind(type_.Key())
				}
				keyDeclType = !needsElemTypeInfo(keyTypeID)
			}
			if hasValueSerializer {
				valueSerializer, err = r.getSerializerByType(type_.Elem(), false)
				if err != nil {
					return nil, err
				}
				valTypeID := r.getTypeIdByType(type_.Elem())
				if valTypeID == 0 {
					valTypeID = typeIdFromKind(type_.Elem())
				}
				valueDeclType = !needsElemTypeInfo(valTypeID)
			}
			return &mapSerializer{
				type_:              type_,
				declaredKeyType:    type_.Key(),
				declaredValueType:  type_.Elem(),
				declaredKeyBytes:   int(type_.Key().Size()),
				declaredValueBytes: int(type_.Elem().Size()),
				keySerializer:      keySerializer,
				valueSerializer:    valueSerializer,
				keyDeclType:        keyDeclType,
				valueDeclType:      valueDeclType,
				keyReferencable:    keyReferencable,
				valueReferencable:  valueReferencable,
				hasGenerics:        mapInStruct,
				keyBytes:           int(type_.Key().Size()),
				valueBytes:         int(type_.Elem().Size()),
				maxLength:          maxGraphCount(int(type_.Key().Size()) + int(type_.Elem().Size())),
			}, nil
		}
		return mapSerializer{
			type_:              type_,
			declaredKeyType:    type_.Key(),
			declaredValueType:  type_.Elem(),
			declaredKeyBytes:   int(type_.Key().Size()),
			declaredValueBytes: int(type_.Elem().Size()),
			keyReferencable:    keyReferencable,
			valueReferencable:  valueReferencable,
			hasGenerics:        mapInStruct,
			keyBytes:           int(type_.Key().Size()),
			valueBytes:         int(type_.Elem().Size()),
			maxLength:          maxGraphCount(int(type_.Key().Size()) + int(type_.Elem().Size())),
		}, nil
	case reflect.Struct:
		serializer := r.typeToSerializers[type_]
		if serializer != nil {
			return serializer, nil
		}
		if isUnionType(type_) {
			info, unionErr := r.getOrCreateLocalUnionTypeInfo(type_)
			if unionErr != nil {
				return nil, unionErr
			}
			return info.Serializer, nil
		}
		info, structErr := r.getOrCreateLocalStructTypeInfo(type_)
		if structErr != nil {
			return nil, structErr
		}
		return info.Serializer, nil
	}
	if ser, _, ok := primitiveSerializerForType(type_); ok {
		return ser, nil
	}
	return nil, fmt.Errorf("type %s not supported", type_.String())
}

// getSliceSerializer returns the appropriate serializer for a slice type.
// For built-in primitive element types, it returns the dedicated primitive slice serializer
// that uses ARRAY protocol.
// For non-primitive element types, it returns sliceSerializer (LIST protocol).
func (r *TypeResolver) getSliceSerializer(sliceType reflect.Type) (Serializer, error) {
	if sliceType.Kind() != reflect.Slice {
		return nil, fmt.Errorf("expected slice type but got %s", sliceType.Kind())
	}
	elemType := sliceType.Elem()
	// For built-in primitive element types, use dedicated primitive slice serializers (ARRAY protocol)
	if isBuiltinPrimitiveElem(elemType) {
		switch elemType.Kind() {
		case reflect.Bool:
			return boolSliceSerializer{}, nil
		case reflect.Int8:
			return int8SliceSerializer{}, nil
		case reflect.Int16:
			return int16SliceSerializer{}, nil
		case reflect.Int32:
			return int32SliceSerializer{}, nil
		case reflect.Int64:
			return int64SliceSerializer{}, nil
		case reflect.Uint8:
			return byteSliceSerializer{}, nil
		case reflect.Uint16:
			if elemType == float16Type {
				return float16SliceSerializer{}, nil
			}
			if elemType == bfloat16Type {
				return bfloat16SliceSerializer{}, nil
			}
			return uint16SliceSerializer{}, nil
		case reflect.Uint32:
			return uint32SliceSerializer{}, nil
		case reflect.Uint64:
			return uint64SliceSerializer{}, nil
		case reflect.Float32:
			return float32SliceSerializer{}, nil
		case reflect.Float64:
			return float64SliceSerializer{}, nil
		case reflect.Int:
			return intSliceSerializer{}, nil
		case reflect.Uint:
			return uintSliceSerializer{}, nil
		}
	}
	if isDynamicType(elemType) {
		return mustNewSliceDynSerializer(elemType), nil
	}
	// For non-primitive element types, use sliceSerializer
	elemSerializer, err := r.getSerializerByType(elemType, false)
	if err != nil {
		return nil, err
	}
	return newSliceSerializer(sliceType, elemSerializer, r.isXlang)
}

// getArraySerializer returns the appropriate serializer for an array type.
// For built-in primitive element types, it returns the dedicated primitive array serializer (ARRAY protocol).
// For non-primitive element types, it returns sliceSerializer (LIST protocol).
func (r *TypeResolver) getArraySerializer(arrayType reflect.Type) (Serializer, error) {
	if arrayType.Kind() != reflect.Array {
		return nil, fmt.Errorf("expected array type but got %s", arrayType.Kind())
	}
	elemType := arrayType.Elem()
	// For built-in primitive element types, use dedicated primitive array serializers (ARRAY protocol)
	if isBuiltinPrimitiveElem(elemType) {
		switch elemType.Kind() {
		case reflect.Bool:
			return boolArraySerializer{arrayType: arrayType}, nil
		case reflect.Int8:
			return int8ArraySerializer{arrayType: arrayType}, nil
		case reflect.Int16:
			return int16ArraySerializer{arrayType: arrayType}, nil
		case reflect.Int32:
			return int32ArraySerializer{arrayType: arrayType}, nil
		case reflect.Int64:
			return int64ArraySerializer{arrayType: arrayType}, nil
		case reflect.Uint8:
			return uint8ArraySerializer{arrayType: arrayType}, nil
		case reflect.Uint16:
			if elemType == float16Type {
				return float16ArraySerializer{arrayType: arrayType}, nil
			}
			if elemType == bfloat16Type {
				return bfloat16ArraySerializer{arrayType: arrayType}, nil
			}
			return uint16ArraySerializer{arrayType: arrayType}, nil
		case reflect.Uint32:
			return uint32ArraySerializer{arrayType: arrayType}, nil
		case reflect.Uint64:
			return uint64ArraySerializer{arrayType: arrayType}, nil
		case reflect.Float32:
			return float32ArraySerializer{arrayType: arrayType}, nil
		case reflect.Float64:
			return float64ArraySerializer{arrayType: arrayType}, nil
		case reflect.Int:
			// Platform-dependent int type
			if reflect.TypeOf(int(0)).Size() == 8 {
				return int64ArraySerializer{arrayType: arrayType}, nil
			}
			return int32ArraySerializer{arrayType: arrayType}, nil
		case reflect.Uint:
			if reflect.TypeOf(uint(0)).Size() == 8 {
				return uint64ArraySerializer{arrayType: arrayType}, nil
			}
			return uint32ArraySerializer{arrayType: arrayType}, nil
		}
	}
	if elemType.Kind() == reflect.Interface || (elemType.Kind() == reflect.Ptr && elemType.Elem().Kind() == reflect.Interface) {
		return newArrayDynSerializer(elemType)
	}
	// For non-primitive element types, use sliceSerializer
	elemSerializer, err := r.getSerializerByType(elemType, false)
	if err != nil {
		return nil, err
	}
	return newSliceSerializer(arrayType, elemSerializer, r.isXlang)
}

func isDynamicType(type_ reflect.Type) bool {
	return type_.Kind() == reflect.Interface || (type_.Kind() == reflect.Ptr && (type_.Elem().Kind() == reflect.Ptr ||
		type_.Elem().Kind() == reflect.Interface))
}

func (r *TypeResolver) lookupTypeInfoByMetaBytes(
	nsBytes, typeBytes *MetaStringBytes,
	compositeKey nsTypeKey,
	err *Error,
) (*TypeInfo, string, string, bool) {
	if typeInfo, exists := r.nsTypeToTypeInfo[compositeKey]; exists {
		if sameMetaStringBytes(nsBytes, typeInfo.PkgPathBytes) &&
			sameMetaStringBytes(typeBytes, typeInfo.NameBytes) {
			return typeInfo, "", "", true
		}
	}

	ns, decErr := r.namespaceDecoder.Decode(nsBytes.Data, nsBytes.Encoding)
	if decErr != nil {
		err.SetError(fmt.Errorf("namespace decode failed: %w", decErr))
		return nil, "", "", false
	}

	typeName, decErr := r.typeNameDecoder.Decode(typeBytes.Data, typeBytes.Encoding)
	if decErr != nil {
		err.SetError(fmt.Errorf("typename decode failed: %w", decErr))
		return nil, "", "", false
	}

	nameKey := [2]string{ns, typeName}
	if typeInfo, exists := r.namedTypeToTypeInfo[nameKey]; exists {
		r.nsTypeToTypeInfo[compositeKey] = typeInfo
		return typeInfo, ns, typeName, true
	}

	return nil, ns, typeName, false
}

func (r *TypeResolver) resolveAsymmetricTarget(
	wireTypeID TypeId,
	expectedType reflect.Type,
	err *Error,
) *TypeInfo {
	if expectedType == nil {
		err.SetError(DeserializationErrorf("cannot deserialize wire type %d without declared target type", wireTypeID))
		return nil
	}
	baseExpected := expectedType
	for baseExpected.Kind() == reflect.Ptr {
		baseExpected = baseExpected.Elem()
	}
	switch {
	case isStructTypeId(wireTypeID):
		info, structErr := r.getOrCreateLocalStructTypeInfo(baseExpected)
		if structErr != nil {
			err.SetError(DeserializationErrorf("wire type %d cannot be materialized as %v: %v", wireTypeID, expectedType, structErr))
			return nil
		}
		return info
	case isEnumTypeId(wireTypeID):
		if !isNumericKind(baseExpected.Kind()) {
			err.SetError(DeserializationErrorf("wire enum type %d cannot be materialized as %v", wireTypeID, expectedType))
			return nil
		}
		if localInfo := r.getTypeInfoByType(baseExpected); localInfo != nil &&
			localInfo.Serializer != nil && isEnumTypeId(TypeId(localInfo.TypeID)) {
			return localInfo
		}
		return &TypeInfo{
			Type:         baseExpected,
			TypeID:       uint32(ENUM),
			UserTypeID:   invalidUserTypeID,
			IdentityKind: IdentityUnbound,
			Serializer:   &enumSerializer{type_: baseExpected, typeID: uint32(ENUM)},
			ValueBytes:   int(baseExpected.Size()),
		}
	case isExtTypeId(wireTypeID):
		if localInfo := r.getTypeInfoByType(baseExpected); localInfo != nil &&
			localInfo.Serializer != nil && isExtTypeId(TypeId(localInfo.TypeID)) {
			return localInfo
		}
		err.SetError(DeserializationErrorf("wire ext type %d cannot be materialized as %v", wireTypeID, expectedType))
		return nil
	case isUnionTypeId(wireTypeID):
		if localInfo := r.getTypeInfoByType(baseExpected); localInfo != nil &&
			localInfo.Serializer != nil && isUnionTypeId(TypeId(localInfo.TypeID)) {
			return localInfo
		}
		if localInfo, unionErr := r.getOrCreateLocalUnionTypeInfo(baseExpected); unionErr == nil && localInfo != nil {
			return localInfo
		}
		err.SetError(DeserializationErrorf("wire union type %d cannot be materialized as %v", wireTypeID, expectedType))
		return nil
	default:
		err.SetError(DeserializationErrorf("wire type %d cannot be materialized as %v", wireTypeID, expectedType))
		return nil
	}
}

// ReadTypeInfo reads type info from buffer and returns it.
func (r *TypeResolver) ReadTypeInfo(buffer *ByteBuffer, err *Error) *TypeInfo {
	return r.readTypeInfoWithExpectedType(buffer, nil, err)
}

func (r *TypeResolver) readTypeInfoWithExpectedType(
	buffer *ByteBuffer, expectedType reflect.Type, err *Error,
) *TypeInfo {
	typeID := uint32(buffer.ReadUint8(err))
	if err.HasError() {
		return nil
	}
	return r.readTypeInfoWithTypeID(buffer, typeID, expectedType, err)
}

// readTypeInfoWithTypeID reads type info when the typeID has already been read from buffer.
// This is used by collection serializers that read typeID separately before deciding how to proceed.
func (r *TypeResolver) readTypeInfoWithTypeID(
	buffer *ByteBuffer, typeID uint32, expectedType reflect.Type, err *Error,
) *TypeInfo {
	return r.readTypeInfoWithTypeIDMode(buffer, typeID, expectedType, false, err)
}

func (r *TypeResolver) readTypeInfoWithTypeIDForSkip(
	buffer *ByteBuffer, typeID uint32, err *Error,
) *TypeInfo {
	return r.readTypeInfoWithTypeIDMode(buffer, typeID, nil, true, err)
}

func (r *TypeResolver) readTypeInfoWithTypeIDMode(
	buffer *ByteBuffer, typeID uint32, expectedType reflect.Type, forSkip bool, err *Error,
) *TypeInfo {
	internalTypeID := TypeId(typeID)

	switch internalTypeID {
	case TYPED_ENUM, TYPED_STRUCT, TYPED_EXT, TYPED_UNION:
		userTypeID := buffer.ReadVarUint32(err)
		if err.HasError() {
			return nil
		}
		if typeInfo, exists := r.userTypeIdToTypeInfo[userTypeID]; exists {
			if expectedType != nil {
				serializerForConcreteType(expectedType, typeInfo, err)
				if err.HasError() {
					return nil
				}
			}
			return typeInfo
		}
		if forSkip {
			return &TypeInfo{
				TypeID:       typeID,
				UserTypeID:   userTypeID,
				IdentityKind: IdentityByID,
			}
		}
		if expectedType != nil {
			return r.resolveAsymmetricTarget(internalTypeID, expectedType, err)
		}
		err.SetError(DeserializationErrorf("unregistered user type id %d (typeID: %d)", userTypeID, typeID))
		return nil
	case ENUM, STRUCT, EXT, UNION:
		// UNBOUND non-evolving user types emit 1-byte TypeId only (no identity bytes on wire).
		if forSkip {
			return &TypeInfo{
				TypeID:       typeID,
				UserTypeID:   invalidUserTypeID,
				IdentityKind: IdentityUnbound,
			}
		}
		if expectedType != nil {
			return r.resolveAsymmetricTarget(internalTypeID, expectedType, err)
		}
		err.SetError(DeserializationErrorf("cannot deserialize UNBOUND type %d without declared target type", typeID))
		return nil
	case COMPATIBLE_STRUCT:
		return r.readSharedTypeMeta(buffer, COMPATIBLE_STRUCT, expectedType, forSkip, err)
	case NAMED_ENUM, NAMED_STRUCT, NAMED_EXT, NAMED_UNION:
		if r.metaShareEnabled() {
			return r.readSharedTypeMeta(buffer, internalTypeID, expectedType, forSkip, err)
		}
		nsBytes := r.metaStringResolver.ReadMetaStringBytes(buffer, err)
		if err.HasError() {
			return nil
		}
		typeBytes := r.metaStringResolver.ReadMetaStringBytes(buffer, err)
		if err.HasError() {
			return nil
		}
		compositeKey := nsTypeKey{nsBytes.Hashcode, typeBytes.Hashcode}
		typeInfo, ns, typeName, found := r.lookupTypeInfoByMetaBytes(nsBytes, typeBytes, compositeKey, err)
		if err.HasError() {
			return nil
		}
		if found {
			if expectedType != nil {
				serializerForConcreteType(expectedType, typeInfo, err)
				if err.HasError() {
					return nil
				}
			}
			return typeInfo
		}
		if forSkip {
			return &TypeInfo{
				TypeID:       typeID,
				UserTypeID:   invalidUserTypeID,
				IdentityKind: IdentityByName,
				PkgPathBytes: nsBytes,
				NameBytes:    typeBytes,
			}
		}
		if expectedType != nil {
			return r.resolveAsymmetricTarget(internalTypeID, expectedType, err)
		}
		fullName := typeName
		if ns != "" {
			fullName = ns + "." + typeName
		}
		err.SetError(fmt.Errorf("unregistered type: %s (typeID: %d)", fullName, typeID))
		return nil
	default:
		break
	}

	// Handle simple type IDs (non-namespaced built-in types)
	if typeInfo, exists := r.typeIDToTypeInfo[typeID]; exists {
		return typeInfo
	}

	// Handle UNKNOWN type (0) - used for polymorphic types
	if typeID == 0 {
		return &TypeInfo{
			Type:       interfaceType,
			TypeID:     typeID,
			DispatchId: UnknownDispatchId,
		}
	}

	err.SetError(DeserializationErrorf("unknown type id: %d", typeID))
	return nil
}

// consumeTypeInfoForCodec advances TypeInfo framing when the caller already
// owns an explicitly selected body codec. Non-shared names need no registry
// lookup; shared metadata still goes through its cache owner so later indexes
// remain valid.
func (r *TypeResolver) consumeTypeInfoForCodec(buffer *ByteBuffer, err *Error) {
	typeID := TypeId(buffer.ReadUint8(err))
	if err.HasError() {
		return
	}
	switch typeID {
	case TYPED_ENUM, TYPED_STRUCT, TYPED_EXT, TYPED_UNION:
		buffer.ReadVarUint32(err)
	case COMPATIBLE_STRUCT:
		r.readSharedTypeMeta(buffer, COMPATIBLE_STRUCT, nil, true, err)
	case NAMED_ENUM, NAMED_STRUCT, NAMED_EXT, NAMED_UNION:
		if r.metaShareEnabled() {
			r.readSharedTypeMeta(buffer, typeID, nil, true, err)
			return
		}
		r.metaStringResolver.ReadMetaStringBytes(buffer, err)
		if err.HasError() {
			return
		}
		r.metaStringResolver.ReadMetaStringBytes(buffer, err)
	}
}

// readTypeInfoForType reads type info when the expected struct type is already known.
// It enforces registered concrete-type identity when present while allowing 4x2 asymmetric
// registered/unregistered reads via the declared target type.
func (r *TypeResolver) readTypeInfoForType(buffer *ByteBuffer, expectedType reflect.Type, err *Error) Serializer {
	typeID := uint32(buffer.ReadUint8(err))
	if err.HasError() {
		return nil
	}
	internalTypeID := TypeId(typeID)
	switch internalTypeID {
	case STRUCT:
		// UNBOUND non-evolving struct: 1-byte TypeId only.
		info, structErr := r.getOrCreateLocalStructTypeInfo(expectedType)
		if structErr != nil {
			err.SetError(structErr)
			return nil
		}
		return info.Serializer
	case TYPED_STRUCT:
		userTypeID := buffer.ReadVarUint32(err)
		if err.HasError() {
			return nil
		}
		if regInfo, exists := r.userTypeIdToTypeInfo[userTypeID]; exists {
			return serializerForConcreteType(expectedType, regInfo, err)
		}
		info, structErr := r.getOrCreateLocalStructTypeInfo(expectedType)
		if structErr != nil {
			err.SetError(structErr)
			return nil
		}
		return info.Serializer
	case NAMED_STRUCT:
		if r.metaShareEnabled() {
			typeInfo := r.readSharedTypeMeta(buffer, NAMED_STRUCT, expectedType, false, err)
			if err.HasError() {
				return nil
			}
			return typeInfo.Serializer
		}
		nsBytes := r.metaStringResolver.ReadMetaStringBytes(buffer, err)
		if err.HasError() {
			return nil
		}
		typeBytes := r.metaStringResolver.ReadMetaStringBytes(buffer, err)
		if err.HasError() {
			return nil
		}
		compositeKey := nsTypeKey{nsBytes.Hashcode, typeBytes.Hashcode}
		regInfo, _, _, found := r.lookupTypeInfoByMetaBytes(nsBytes, typeBytes, compositeKey, err)
		if err.HasError() {
			return nil
		}
		if found {
			return serializerForConcreteType(expectedType, regInfo, err)
		}
		info, structErr := r.getOrCreateLocalStructTypeInfo(expectedType)
		if structErr != nil {
			err.SetError(structErr)
			return nil
		}
		return info.Serializer
	case COMPATIBLE_STRUCT:
		typeInfo := r.readSharedTypeMeta(buffer, COMPATIBLE_STRUCT, expectedType, false, err)
		if err.HasError() {
			return nil
		}
		return typeInfo.Serializer
	default:
		return nil
	}
}

// serializerForConcreteType rejects assignable-but-different concrete types because
// struct serializers may use offsets that are valid only for their exact Go type.
func serializerForConcreteType(expectedType reflect.Type, typeInfo *TypeInfo, err *Error) Serializer {
	if typeInfo != nil && typeInfo.Type == expectedType && typeInfo.Serializer != nil {
		return typeInfo.Serializer
	}
	return serializerForConcreteTypeSlow(expectedType, typeInfo, err)
}

//go:noinline
func serializerForConcreteTypeSlow(expectedType reflect.Type, typeInfo *TypeInfo, err *Error) Serializer {
	if expectedType == nil || typeInfo == nil || typeInfo.Type == nil || typeInfo.Serializer == nil {
		err.SetError(DeserializationErrorf("wire type cannot be materialized as %v", expectedType))
		return nil
	}
	actualType := typeInfo.Type
	for expectedType.Kind() == reflect.Ptr {
		expectedType = expectedType.Elem()
	}
	for actualType.Kind() == reflect.Ptr {
		actualType = actualType.Elem()
	}
	if actualType != expectedType {
		err.SetError(DeserializationErrorf(
			"wire concrete type %v does not match declared type %v", typeInfo.Type, expectedType))
		return nil
	}
	return typeInfo.Serializer
}

func (r *TypeResolver) getTypeInfoById(id uint32) (*TypeInfo, error) {
	if typeInfo, exists := r.typeIDToTypeInfo[id]; exists {
		return typeInfo, nil
	} else {
		return nil, fmt.Errorf("typeInfo of typeID %d not found", id)
	}
}

func (r *TypeResolver) resetWrite() {
	// Reset meta string resolver to ensure each serialization is independent
	r.metaStringResolver.ResetWrite()
}

func (r *TypeResolver) resetRead() {
	// Reset meta string resolver to ensure each deserialization is independent
	r.metaStringResolver.ResetRead()
}

// ErrTypeMismatch indicates a type ID mismatch during deserialization
var ErrTypeMismatch = errors.New("fory: type ID mismatch")

// MetaContext holds metadata for schema evolution and type sharing
type MetaContext struct {
	typeMap               map[uintptr]uint32 // For writing: tracks written types
	readTypeInfos         []*TypeInfo        // For reading: types read inline
	scopedMetaShareEnable bool
	firstTypePtr          uintptr
	hasFirstType          bool
	typeMapActive         bool
}

// IsScopedMetaShareEnabled returns whether scoped meta share is enabled
func (m *MetaContext) IsScopedMetaShareEnabled() bool {
	return m.scopedMetaShareEnable
}

// Reset clears the meta context for reuse
func (m *MetaContext) Reset() {
	m.hasFirstType = false
	m.typeMapActive = false
	m.firstTypePtr = 0
	// Logical reset prevents stale lookup; later roots overwrite the reusable slots.
	// Retention follows the largest root table, not all previously received schemas.
	if m.readTypeInfos != nil {
		m.readTypeInfos = m.readTypeInfos[:0]
	}
}
