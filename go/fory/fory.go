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
	"reflect"
	"strconv"
	"strings"
	"unsafe"
)

// ============================================================================
// Errors
// ============================================================================

// ErrNoSerializer indicates no serializer is registered for a type
var ErrNoSerializer = errors.New("fory: no serializer registered for type")

// ErrRegistrationFrozen indicates an attempt to register types or serializers
// after serialization or deserialization has already started.
var ErrRegistrationFrozen = errors.New("fory: registration is frozen after serialization or deserialization has started")

// Public named registration accepts one dotted name; resolver primitives receive
// the split wire metadata components because named TypeDefs store them separately.
func splitRegisteredName(name string) (string, string, error) {
	namespace := ""
	typeName := name
	if idx := strings.LastIndex(name, "."); idx >= 0 {
		namespace = name[:idx]
		typeName = name[idx+1:]
	}
	if typeName == "" {
		return "", "", fmt.Errorf("name must include a non-empty type name")
	}
	return namespace, typeName, nil
}

// ============================================================================
// Constants
// ============================================================================

// Bitmap flags for Fory 2.0 protocol header
const (
	XLangFlag            = 1 << 0
	OutOfBandFlag        = 1 << 1
	ProtocolVersion2Flag = 1 << 6 // bits 6..7 = 01 (Fory 2.0)
	protocolVersionMask  = 0b11 << 6
	headerFlagMask       = ProtocolVersion2Flag | XLangFlag | OutOfBandFlag
)

// ============================================================================
// Config
// ============================================================================

// Config holds configuration options for Fory instances
type Config struct {
	TrackRef                        bool
	MaxDepth                        int
	IsXlang                         bool
	Compatible                      bool // Schema evolution compatibility mode
	MaxGraphMemoryBytes             int64
	MaxUnbackedContainerItems       int64
	MaxTypeFields                   int
	MaxTypeMetaBytes                int
	MaxSchemaVersionsPerType        int
	MaxAverageSchemaVersionsPerType int
}

// defaultConfig returns the default configuration
func defaultConfig() Config {
	return Config{
		TrackRef:                        false, // Match Java's default: reference tracking disabled
		MaxDepth:                        20,
		IsXlang:                         true,
		MaxTypeFields:                   512,
		MaxGraphMemoryBytes:             128 * 1024 * 1024,
		MaxUnbackedContainerItems:       8192,
		MaxTypeMetaBytes:                4096,
		MaxSchemaVersionsPerType:        10,
		MaxAverageSchemaVersionsPerType: 3,
	}
}

// Option is a function that configures a Fory instance
type Option func(*Fory)

// WithTrackRef sets reference tracking mode
func WithTrackRef(enabled bool) Option {
	return func(f *Fory) {
		f.config.TrackRef = enabled
	}
}

// WithRefTracking is deprecated, use WithTrackRef instead
func WithRefTracking(enabled bool) Option {
	return WithTrackRef(enabled)
}

// WithMaxDepth sets the maximum serialization depth
func WithMaxDepth(depth int) Option {
	return func(f *Fory) {
		f.config.MaxDepth = depth
	}
}

// WithMaxGraphMemoryBytes sets an approximate graph-memory gate for one root
// deserialization. It mainly gates materialized slices, maps, arrays, structs,
// and objects. Leaf values such as strings, binary, primitive scalars, and
// dense primitive arrays are gated by unread input bytes instead, and actual
// process memory can be higher.
func WithMaxGraphMemoryBytes(size int64) Option {
	if size <= 0 {
		panic("MaxGraphMemoryBytes must be positive")
	}
	return func(f *Fory) {
		f.config.MaxGraphMemoryBytes = size
	}
}

// WithMaxUnbackedContainerItems limits collection elements and map entries
// whose repeated reads are not backed by input bytes in one root operation.
// Zero is a strict limit.
func WithMaxUnbackedContainerItems(items int64) Option {
	if items < 0 {
		panic("MaxUnbackedContainerItems must be non-negative")
	}
	return func(f *Fory) {
		f.config.MaxUnbackedContainerItems = items
	}
}

// WithXlang sets cross-language serialization mode
func WithXlang(enabled bool) Option {
	return func(f *Fory) {
		f.config.IsXlang = enabled
	}
}

// WithCompatible sets schema evolution compatibility mode
func WithCompatible(enabled bool) Option {
	return func(f *Fory) {
		f.config.Compatible = enabled
		f.compatibleSet = true
	}
}

// WithMaxTypeFields sets the maximum field count limit for schema definition deserialization
func WithMaxTypeFields(size int) Option {
	if size <= 0 {
		panic("MaxTypeFields must be positive")
	}
	return func(f *Fory) {
		f.config.MaxTypeFields = size
	}
}

// WithMaxTypeMetaBytes sets the maximum body size for received type metadata.
func WithMaxTypeMetaBytes(size int) Option {
	if size <= 0 {
		panic("MaxTypeMetaBytes must be positive")
	}
	return func(f *Fory) {
		f.config.MaxTypeMetaBytes = size
	}
}

// WithMaxSchemaVersionsPerType sets the maximum cached remote metadata versions for one logical type.
func WithMaxSchemaVersionsPerType(size int) Option {
	if size <= 0 {
		panic("MaxSchemaVersionsPerType must be positive")
	}
	return func(f *Fory) {
		f.config.MaxSchemaVersionsPerType = size
	}
}

// WithMaxAverageSchemaVersionsPerType sets the average cached remote metadata version limit across cached remote types.
func WithMaxAverageSchemaVersionsPerType(size int) Option {
	if size <= 0 {
		panic("MaxAverageSchemaVersionsPerType must be positive")
	}
	return func(f *Fory) {
		f.config.MaxAverageSchemaVersionsPerType = size
	}
}

// ============================================================================
// Fory - Main serialization instance
// ============================================================================

// Fory is the main serialization instance.
// Note: Fory is NOT thread-safe. Use ThreadSafeFory for concurrent use.
type Fory struct {
	config        Config
	metaContext   *MetaContext
	compatibleSet bool

	// Reusable contexts - avoid allocation on each SerializeWithCallback/DeserializeWithCallbackBuffers call
	writeCtx *WriteContext
	readCtx  *ReadContext

	// Resolvers shared between contexts
	typeResolver *TypeResolver
	refResolver  *RefResolver
}

// New creates a new Fory instance with the given options
func New(opts ...Option) *Fory {
	f := &Fory{
		config: defaultConfig(),
	}

	// Apply options
	for _, opt := range opts {
		opt(f)
	}
	f.applyCompatibleDefault()

	// Initialize meta context if compatible mode is enabled
	if f.config.Compatible {
		f.metaContext = &MetaContext{
			typeMap:               make(map[uintptr]uint32),
			readTypeInfos:         make([]*TypeInfo, 0),
			scopedMetaShareEnable: true,
		}
	}

	// Initialize resolvers
	f.typeResolver = newTypeResolver(f)
	f.refResolver = newRefResolver(f.config.TrackRef)

	// Initialize reusable contexts with resolvers
	f.writeCtx = NewWriteContext(f.config.TrackRef, f.config.MaxDepth)
	f.writeCtx.typeResolver = f.typeResolver
	f.writeCtx.refResolver = f.refResolver
	f.writeCtx.compatible = f.config.Compatible
	f.writeCtx.xlang = f.config.IsXlang

	f.readCtx = NewReadContext(f.config.TrackRef)
	f.readCtx.maxDepth = f.config.MaxDepth
	f.readCtx.typeResolver = f.typeResolver
	f.readCtx.refResolver = f.refResolver
	f.readCtx.compatible = f.config.Compatible
	f.readCtx.xlang = f.config.IsXlang
	f.readCtx.rootHeader = ProtocolVersion2Flag
	if f.config.IsXlang {
		f.readCtx.rootHeader |= XLangFlag
	}

	return f
}

func (f *Fory) applyCompatibleDefault() {
	if !f.compatibleSet {
		f.config.Compatible = true
	}
}

// MetaContext returns the meta context for schema evolution
func (f *Fory) MetaContext() *MetaContext {
	return f.metaContext
}

// Freeze permanently freezes registration on this Fory instance.
// Root serialization and deserialization operations freeze registration automatically.
func (f *Fory) Freeze() {
	f.typeResolver.Freeze()
}

// IsFrozen reports whether registration on this Fory instance is frozen.
func (f *Fory) IsFrozen() bool {
	return f.typeResolver.IsFrozen()
}

// GetTypeResolver returns the type resolver for this Fory instance
func (f *Fory) GetTypeResolver() *TypeResolver {
	return f.typeResolver
}

// NewForyWithOptions is an alias for New for backward compatibility
func NewForyWithOptions(opts ...Option) *Fory {
	return New(opts...)
}

// NewFory is an alias for New for backward compatibility
func NewFory(opts ...Option) *Fory {
	return New(opts...)
}

//go:noinline
func validateUserTypeID(typeID uint32) error {
	if typeID > maxUserTypeID {
		return fmt.Errorf("typeID must be in range [0, 0xfffffffe], got %d", typeID)
	}
	return nil
}

// RegisterStruct registers a struct type with a numeric ID for cross-language serialization.
// This is compatible with Java's fory.register(Class, int) method.
// type_ can be either a reflect.Type or an instance of the type
// typeID should be the user type ID in the range 0-0xfffffffe (0xffffffff is reserved for "unset").
// Note: For enum types, use RegisterEnum instead.
//
//go:noinline
func (f *Fory) RegisterStruct(type_ any, typeID uint32) error {
	if f.IsFrozen() {
		return ErrRegistrationFrozen
	}
	if err := validateUserTypeID(typeID); err != nil {
		return err
	}
	var t reflect.Type
	if rt, ok := type_.(reflect.Type); ok {
		t = rt
	} else {
		t = reflect.TypeOf(type_)
		if t.Kind() == reflect.Ptr {
			t = t.Elem()
		}
	}

	// Only struct types are supported via RegisterStruct
	// For enums, use RegisterEnum
	if t.Kind() != reflect.Struct {
		return fmt.Errorf("RegisterStruct only supports struct types; for enum types use RegisterEnum. Got: %v", t.Kind())
	}

	// Determine the internal type ID based on config
	internalTypeID := f.typeResolver.structTypeID(t, IdentityByID)

	return f.typeResolver.RegisterStruct(t, internalTypeID, typeID)
}

// RegisterUnion registers a union type with a numeric ID for cross-language serialization.
// type_ can be either a reflect.Type or an instance of the union type.
// typeID should be the user type ID in the range 0-0xfffffffe (0xffffffff is reserved for "unset").
// serializer must implement union payload encoding/decoding.
//
//go:noinline
func (f *Fory) RegisterUnion(type_ any, typeID uint32, serializer Serializer) error {
	if f.IsFrozen() {
		return ErrRegistrationFrozen
	}
	if serializer == nil {
		return fmt.Errorf("RegisterUnion requires a non-nil serializer")
	}
	if err := validateUserTypeID(typeID); err != nil {
		return err
	}
	var t reflect.Type
	if rt, ok := type_.(reflect.Type); ok {
		t = rt
	} else {
		t = reflect.TypeOf(type_)
		if t.Kind() == reflect.Ptr {
			t = t.Elem()
		}
	}
	if t.Kind() != reflect.Struct {
		return fmt.Errorf("RegisterUnion only supports struct types; got: %v", t.Kind())
	}
	return f.typeResolver.RegisterUnion(t, typeID, serializer)
}

// RegisterUnionByName registers a union type by name for cross-language serialization.
// name can include a namespace prefix separated by "." (e.g., "example.Foo").
// type_ can be either a reflect.Type or an instance of the union type.
// serializer must implement union payload encoding/decoding.
//
//go:noinline
func (f *Fory) RegisterUnionByName(type_ any, name string, serializer Serializer) error {
	if f.IsFrozen() {
		return ErrRegistrationFrozen
	}
	if serializer == nil {
		return fmt.Errorf("RegisterUnionByName requires a non-nil serializer")
	}
	var t reflect.Type
	if rt, ok := type_.(reflect.Type); ok {
		t = rt
	} else {
		t = reflect.TypeOf(type_)
		if t.Kind() == reflect.Ptr {
			t = t.Elem()
		}
	}
	if t.Kind() != reflect.Struct {
		return fmt.Errorf("RegisterUnionByName only supports struct types; got: %v", t.Kind())
	}
	namespace, typeName, err := splitRegisteredName(name)
	if err != nil {
		return err
	}
	return f.typeResolver.registerUnionByName(t, namespace, typeName, serializer)
}

// RegisterStructByName registers a struct type by name for cross-language serialization.
// type_ can be either a reflect.Type or an instance of the type.
// name can include a namespace prefix separated by "." (e.g., "example.Foo").
// Note: For enum types, use RegisterEnumByName instead.
//
//go:noinline
func (f *Fory) RegisterStructByName(type_ any, name string) error {
	if f.IsFrozen() {
		return ErrRegistrationFrozen
	}
	var t reflect.Type
	if rt, ok := type_.(reflect.Type); ok {
		t = rt
	} else {
		t = reflect.TypeOf(type_)
		if t.Kind() == reflect.Ptr {
			t = t.Elem()
		}
	}
	if t.Kind() != reflect.Struct {
		return fmt.Errorf("RegisterStructByName only supports struct types; for enum types use RegisterEnumByName. Got: %v", t.Kind())
	}
	namespace, typeName, err := splitRegisteredName(name)
	if err != nil {
		return err
	}
	return f.typeResolver.registerStructByName(t, namespace, typeName)
}

// RegisterEnum registers an enum type with a numeric ID for cross-language serialization.
// In Go, enums are typically defined as int-based types (e.g., type Color int32).
// This method creates an enum serializer that writes/reads the enum value as VarUint32Small7.
// type_ can be either a reflect.Type or an instance of the enum type
// typeID should be the user type ID in the range 0-0xfffffffe (0xffffffff is reserved for "unset").
//
//go:noinline
func (f *Fory) RegisterEnum(type_ any, typeID uint32) error {
	if f.IsFrozen() {
		return ErrRegistrationFrozen
	}
	if err := validateUserTypeID(typeID); err != nil {
		return err
	}
	var t reflect.Type
	if rt, ok := type_.(reflect.Type); ok {
		t = rt
	} else {
		t = reflect.TypeOf(type_)
		if t.Kind() == reflect.Ptr {
			t = t.Elem()
		}
	}

	// Verify it's a numeric type (Go enums are int-based)
	switch t.Kind() {
	case reflect.Int, reflect.Int8, reflect.Int16, reflect.Int32, reflect.Int64,
		reflect.Uint, reflect.Uint8, reflect.Uint16, reflect.Uint32, reflect.Uint64:
		// OK
	default:
		return fmt.Errorf("RegisterEnum only supports numeric types (Go enums); got: %v", t.Kind())
	}

	return f.typeResolver.RegisterEnum(t, typeID)
}

// RegisterEnumByName registers an enum type by name for cross-language serialization.
// In Go, enums are typically defined as int-based types (e.g., type Color int32).
// type_ can be either a reflect.Type or an instance of the enum type.
// name can include a namespace prefix separated by "." (e.g., "example.Color").
//
//go:noinline
func (f *Fory) RegisterEnumByName(type_ any, name string) error {
	if f.IsFrozen() {
		return ErrRegistrationFrozen
	}
	var t reflect.Type
	if rt, ok := type_.(reflect.Type); ok {
		t = rt
	} else {
		t = reflect.TypeOf(type_)
		if t.Kind() == reflect.Ptr {
			t = t.Elem()
		}
	}

	// Verify it's a numeric type (Go enums are int-based)
	switch t.Kind() {
	case reflect.Int, reflect.Int8, reflect.Int16, reflect.Int32, reflect.Int64,
		reflect.Uint, reflect.Uint8, reflect.Uint16, reflect.Uint32, reflect.Uint64:
		// OK
	default:
		return fmt.Errorf("RegisterEnumByName only supports numeric types (Go enums); got: %v", t.Kind())
	}

	namespace, typeName, err := splitRegisteredName(name)
	if err != nil {
		return err
	}
	return f.typeResolver.registerEnumByName(t, namespace, typeName)
}

// RegisterExtension registers a type as an extension type with a numeric ID.
// Extension types use a custom serializer provided by the user.
// typeID should be the user type ID in the range 0-0xfffffffe (0xffffffff is reserved for "unset").
//
//go:noinline
func (f *Fory) RegisterExtension(type_ any, typeID uint32, serializer ExtensionSerializer) error {
	if f.IsFrozen() {
		return ErrRegistrationFrozen
	}
	if err := validateUserTypeID(typeID); err != nil {
		return err
	}
	var t reflect.Type
	if rt, ok := type_.(reflect.Type); ok {
		t = rt
	} else {
		t = reflect.TypeOf(type_)
		if t.Kind() == reflect.Ptr {
			t = t.Elem()
		}
	}
	return f.typeResolver.RegisterExtension(t, typeID, serializer)
}

// RegisterExtensionByName registers an extension type by name for cross-language serialization.
// Extension types use a custom serializer provided by the user.
// This is used for types with custom serializers in cross-language serialization.
//
// Example:
//
//	type MyExtSerializer struct{}
//
//	func (s *MyExtSerializer) Write(buf *ByteBuffer, value any) error {
//	    myExt := value.(MyExt)
//	    buf.WriteVarint32(myExt.Id)
//	    return nil
//	}
//
//	func (s *MyExtSerializer) Read(buf *ByteBuffer) (any, error) {
//	    id := buf.ReadVarint32(err)
//	    return MyExt{Id: id}, nil
//	}
//
//	// Register with custom serializer
//	f.RegisterExtensionByName(MyExt{}, "my_ext", &MyExtSerializer{})
//
//go:noinline
func (f *Fory) RegisterExtensionByName(type_ any, name string, serializer ExtensionSerializer) error {
	if f.IsFrozen() {
		return ErrRegistrationFrozen
	}
	var t reflect.Type
	if rt, ok := type_.(reflect.Type); ok {
		t = rt
	} else {
		t = reflect.TypeOf(type_)
		if t.Kind() == reflect.Ptr {
			t = t.Elem()
		}
	}
	namespace, typeName, err := splitRegisteredName(name)
	if err != nil {
		return err
	}
	return f.typeResolver.registerExtensionByName(t, namespace, typeName, serializer)
}

// Reset clears internal state for reuse
func (f *Fory) Reset() {
	f.writeCtx.Reset()
	f.readCtx.Reset()
	if f.metaContext != nil {
		f.metaContext.Reset()
	}
}

// ============================================================================
// Serialization Method API
// ============================================================================

// Serialize serializes polymorphic values where concrete type is unknown.
// Uses runtime type dispatch to find the appropriate serializer.
//
// IMPORTANT: The returned byte slice is a zero-copy view of the internal buffer.
// It will be invalidated on the next Serialize/Marshal call on this Fory instance.
// If you need to retain the data, clone it:
//
//	data, _ := f.Serialize(value)
//	safeCopy := bytes.Clone(data)
//
// For thread-safe usage, use threadsafe.Fory which copies the data internally.
func (f *Fory) Serialize(value any) ([]byte, error) {
	f.Freeze()
	defer f.resetWriteState()
	if !validateRootDecimal(f.writeCtx.Err(), value) {
		return nil, f.writeCtx.TakeError()
	}
	// WriteData protocol header
	writeHeader(f.writeCtx, f.config)

	// Serialize the value - TypeMeta is written inline using streaming protocol
	reflValue := reflect.ValueOf(value)
	// if it's struct kind, must be pointer to struct, otherwise error
	if reflValue.Kind() == reflect.Struct {
		reflType := reflValue.Type()
		if reflType != dateReflectType && reflType != timeReflectType {
			return nil, fmt.Errorf("Serialize struct %s directly is disallowed, use pointer to struct (*%s) instead",
				reflValue.Type(), reflValue.Type())
		}
	}
	f.writeCtx.WriteValue(reflValue, f.rootRefMode(), true)
	if f.writeCtx.HasError() {
		return nil, f.writeCtx.TakeError()
	}

	return f.writeCtx.buffer.GetByteSlice(0, f.writeCtx.buffer.writerIndex), nil
}

func (f *Fory) rootRefMode() RefMode {
	if f.config.TrackRef {
		return RefModeTracking
	}
	return RefModeNullOnly
}

// Deserialize deserializes data directly into the provided target value.
// The target must be a pointer to the value to deserialize into.
func (f *Fory) Deserialize(data []byte, v any) error {
	f.Freeze()
	defer f.resetReadState()
	f.readCtx.SetData(data)
	target := reflect.ValueOf(v).Elem()
	f.readCtx.remainingGraphMemoryBytes = f.config.MaxGraphMemoryBytes
	f.readCtx.remainingUnbackedContainerItems = f.config.MaxUnbackedContainerItems

	readHeader(f.readCtx)
	if f.readCtx.HasError() {
		return f.readCtx.TakeError()
	}

	f.readCtx.ReadValue(target, f.rootRefMode(), true)
	if f.readCtx.HasError() {
		return f.readCtx.TakeError()
	}

	return nil
}

// resetReadState resets read context state without allocation
func (f *Fory) resetReadState() {
	f.readCtx.Reset()
	if f.metaContext != nil {
		f.metaContext.Reset()
	}
}

// resetWriteState resets write context state without allocation
func (f *Fory) resetWriteState() {
	f.writeCtx.Reset()
	if f.metaContext != nil {
		f.metaContext.Reset()
	}
}

// SerializeTo serializes a value and appends the bytes to the provided buffer.
// This is useful when you need to write multiple serialized values to the same buffer.
// Returns error if serialization fails.
func (f *Fory) SerializeTo(buf *ByteBuffer, value any) error {
	f.Freeze()
	defer f.resetWriteState()
	if !validateRootDecimal(f.writeCtx.Err(), value) {
		return f.writeCtx.TakeError()
	}

	// Temporarily swap buffer
	origBuffer := f.writeCtx.buffer
	f.writeCtx.buffer = buf

	// Write protocol header
	writeHeader(f.writeCtx, f.config)

	// Fast path for pointer-to-struct types (bypasses ptrToValueSerializer wrapper)
	rv := reflect.ValueOf(value)
	if rv.Kind() == reflect.Ptr && !rv.IsNil() && rv.Elem().Kind() == reflect.Struct && !f.config.TrackRef {
		// Get TypeInfo using fast pointer cache
		elemValue := rv.Elem()
		typeInfo, err := f.typeResolver.GetTypeInfo(rv, true)
		if err == nil && typeInfo != nil && typeInfo.Serializer != nil {
			// Write not-null flag and type ID directly
			buf.WriteInt8(NotNullValueFlag)
			f.typeResolver.WriteTypeInfo(buf, typeInfo, f.writeCtx.Err())
			// Call the underlying struct serializer's WriteData directly
			if ptrSer, ok := typeInfo.Serializer.(*ptrToValueSerializer); ok {
				ptrSer.valueSerializer.WriteData(f.writeCtx, elemValue)
			} else {
				typeInfo.Serializer.WriteData(f.writeCtx, elemValue)
			}
			if f.writeCtx.HasError() {
				f.writeCtx.buffer = origBuffer
				return f.writeCtx.TakeError()
			}
			f.writeCtx.buffer = origBuffer
			return nil
		}
	}

	// Standard path - TypeMeta is written inline using streaming protocol
	f.writeCtx.WriteValue(rv, f.rootRefMode(), true)
	if f.writeCtx.HasError() {
		f.writeCtx.buffer = origBuffer
		return f.writeCtx.TakeError()
	}

	// Restore original buffer
	f.writeCtx.buffer = origBuffer
	return nil
}

// DeserializeFrom deserializes data from an existing buffer directly into the provided target value.
// The buffer's reader index is advanced as data is read.
// This is useful when reading multiple serialized values from the same buffer.
func (f *Fory) DeserializeFrom(buf *ByteBuffer, v any) error {
	f.Freeze()
	// Reset contexts for each independent serialized object
	defer f.resetReadState()

	// Temporarily swap buffer
	origBuffer := f.readCtx.buffer
	f.readCtx.buffer = buf
	target := reflect.ValueOf(v).Elem()
	f.readCtx.remainingGraphMemoryBytes = f.config.MaxGraphMemoryBytes
	f.readCtx.remainingUnbackedContainerItems = f.config.MaxUnbackedContainerItems

	readHeader(f.readCtx)
	if f.readCtx.HasError() {
		f.readCtx.buffer = origBuffer
		return f.readCtx.TakeError()
	}

	// Deserialize the value - TypeMeta is read inline using streaming protocol
	f.readCtx.ReadValue(target, f.rootRefMode(), true)
	if f.readCtx.HasError() {
		f.readCtx.buffer = origBuffer
		return f.readCtx.TakeError()
	}

	// Restore original buffer
	f.readCtx.buffer = origBuffer

	return nil
}

// Marshal serializes a value to bytes.
//
// IMPORTANT: The returned byte slice is a zero-copy view of the internal buffer.
// It will be invalidated on the next Serialize/Marshal call on this Fory instance.
// If you need to retain the data, clone it:
//
//	data, _ := f.Marshal(value)
//	safeCopy := bytes.Clone(data)
//
// For thread-safe usage, use threadsafe.Fory which copies the data internally.
func (f *Fory) Marshal(v any) ([]byte, error) {
	f.Freeze()
	return f.Serialize(v)
}

// Unmarshal deserializes bytes into the provided value.
func (f *Fory) Unmarshal(data []byte, v any) error {
	f.Freeze()
	return f.Deserialize(data, v)
}

// SerializeWithCallback serializes a value to buffer (for streaming/cross-language use).
// The third parameter is an optional callback for buffer objects (can be nil).
// If callback is provided, it will be called for each BufferObject during serialization.
// Return true from callback to write in-band, false for out-of-band.
func (f *Fory) SerializeWithCallback(buffer *ByteBuffer, v any, callback func(BufferObject) bool) error {
	f.Freeze()
	buf := f.writeCtx.buffer
	defer func() {
		// Reset internal state but NOT the buffer - caller manages buffer state
		// This allows streaming multiple values to the same buffer
		f.writeCtx.ResetState()
		f.writeCtx.buffer = buf
		if f.metaContext != nil {
			f.metaContext.Reset()
		}
		// Set up buffer callback for out-of-band serialization
		if callback != nil {
			f.writeCtx.bufferCallback = nil
			f.writeCtx.outOfBand = false
		}
	}()
	if !validateRootDecimal(f.writeCtx.Err(), v) {
		return f.writeCtx.TakeError()
	}
	f.writeCtx.buffer = buffer
	if f.metaContext != nil {
		f.metaContext.Reset()
	}
	// Set up buffer callback for out-of-band serialization
	if callback != nil {
		f.writeCtx.bufferCallback = callback
		f.writeCtx.outOfBand = true
	}

	// WriteData protocol header
	writeHeader(f.writeCtx, f.config)

	// Serialize the value - TypeMeta is written inline using streaming protocol
	f.writeCtx.WriteValue(reflect.ValueOf(v), f.rootRefMode(), true)
	if f.writeCtx.HasError() {
		return f.writeCtx.TakeError()
	}

	return nil
}

// DeserializeWithCallbackBuffers deserializes from buffer into the provided value (for streaming/cross-language use).
// The third parameter is optional external buffers for out-of-band data (can be nil).
func (f *Fory) DeserializeWithCallbackBuffers(buffer *ByteBuffer, v any, buffers []*ByteBuffer) error {
	f.Freeze()
	// Use the caller buffer only for this root; later stream roots reuse the
	// original internal buffer.
	origBuffer := f.readCtx.buffer
	f.readCtx.buffer = buffer
	defer func() {
		f.readCtx.Reset()
		if f.metaContext != nil {
			f.metaContext.Reset()
		}
		f.readCtx.buffer = origBuffer
		f.readCtx.outOfBandBuffers = nil
	}()
	// Set up out-of-band buffers if provided
	if buffers != nil {
		f.readCtx.outOfBandBuffers = buffers
	}

	// v must be a pointer so we can deserialize into it
	if v == nil {
		return fmt.Errorf("v cannot be nil")
	}
	rv := reflect.ValueOf(v)
	if rv.Kind() != reflect.Ptr {
		return fmt.Errorf("v must be a pointer, got %v", rv.Kind())
	}
	if rv.IsNil() {
		return fmt.Errorf("v must be a non-nil pointer")
	}

	target := rv.Elem()
	f.readCtx.remainingGraphMemoryBytes = f.config.MaxGraphMemoryBytes
	f.readCtx.remainingUnbackedContainerItems = f.config.MaxUnbackedContainerItems

	// ReadData and validate header
	readHeader(f.readCtx)
	if f.readCtx.HasError() {
		return f.readCtx.TakeError()
	}

	// Deserialize the value - TypeMeta is read inline using streaming protocol
	f.readCtx.ReadValue(target, f.rootRefMode(), true)
	if f.readCtx.HasError() {
		return f.readCtx.TakeError()
	}

	return nil
}

// serializeReflectValue serializes a reflect.Value directly, avoiding boxing overhead.
// This is used by Serialize[T] fallback path to avoid struct copy.
// For structs, the value must be a pointer to struct, not struct value.
//
//go:noinline
func (f *Fory) serializeReflectValue(value reflect.Value) ([]byte, error) {
	// Check that structs are passed as pointers
	if value.Kind() == reflect.Struct {
		return nil, fmt.Errorf("cannot serialize struct %s directly, use pointer to struct (*%s) instead", value.Type(), value.Type())
	}

	// Serialize the value - TypeMeta is written inline using streaming protocol
	f.writeCtx.WriteValue(value, f.rootRefMode(), true)
	if f.writeCtx.HasError() {
		return nil, f.writeCtx.TakeError()
	}

	return f.writeCtx.buffer.GetByteSlice(0, f.writeCtx.buffer.writerIndex), nil
}

// ============================================================================
// Protocol Header
// ============================================================================

// writeHeader writes the Fory 2.0 protocol header
func writeHeader(ctx *WriteContext, config Config) {
	var bitmap byte = ProtocolVersion2Flag
	if config.IsXlang {
		bitmap |= XLangFlag
	}
	if ctx.outOfBand {
		bitmap |= OutOfBandFlag
	}
	ctx.buffer.WriteByte_(bitmap)
}

// readHeader reads and validates the Fory 2.0 protocol header
// Sets error on ctx if header is invalid (use ctx.HasError() to check)
func readHeader(ctx *ReadContext) {
	err := ctx.Err()
	bitmap := ctx.buffer.ReadByte(err)
	if ctx.HasError() {
		return
	}
	if bitmap == ctx.rootHeader {
		return
	}
	readHeaderSlow(ctx, bitmap)
}

//go:noinline
func readHeaderSlow(ctx *ReadContext, bitmap byte) {
	if (bitmap & protocolVersionMask) != ProtocolVersion2Flag {
		ctx.SetError(DeserializationErrorf("unsupported Fory protocol version in root header bitmap 0x%02x", bitmap))
		return
	}
	if bitmap&^headerFlagMask != 0 {
		ctx.SetError(DeserializationErrorf("unsupported root header bitmap 0x%02x", bitmap))
		return
	}
	if ((bitmap & XLangFlag) != 0) != ctx.xlang {
		ctx.SetError(DeserializationErrorf("header bitmap mismatch at xlang bit"))
		return
	}
	if (bitmap&OutOfBandFlag) != 0 && ctx.outOfBandBuffers == nil {
		ctx.SetError(DeserializationErrorf("out-of-band buffers are required by root header"))
		return
	}
}

// ============================================================================
// Generic Serialization API
// ============================================================================

// Serialize - type T inferred, serializer auto-resolved.
// The serializer handles its own ref/type info writing internally.
// Uses fast serializers for supported non-struct types. Structs must
// be registered explicitly before serialization.
// Note: For structs, T must be a pointer to struct (*MyStruct), not struct value.
//
// IMPORTANT: The returned byte slice is a zero-copy view of the internal buffer.
// It will be invalidated on the next Serialize call on this Fory instance.
// If you need to retain the data, clone it:
//
//	data, _ := fory.Serialize(f, value)
//	safeCopy := bytes.Clone(data)
//
// For thread-safe usage, use threadsafe.Serialize which copies the data internally.
func Serialize[T any](f *Fory, value T) ([]byte, error) {
	f.Freeze()
	defer f.resetWriteState()
	v := any(value)
	if !validateRootDecimal(f.writeCtx.Err(), v) {
		return nil, f.writeCtx.TakeError()
	}
	// WriteData protocol header
	writeHeader(f.writeCtx, f.config)

	// Fast path: type switch for common types (Go compiler can optimize this)
	var err error
	switch val := v.(type) {
	case bool:
		f.writeCtx.buffer.WriteInt8(NotNullValueFlag)
		f.writeCtx.WriteTypeId(BOOL)
		f.writeCtx.buffer.WriteBool(val)
	case int8:
		f.writeCtx.buffer.WriteInt8(NotNullValueFlag)
		f.writeCtx.WriteTypeId(INT8)
		f.writeCtx.buffer.WriteInt8(val)
	case int16:
		f.writeCtx.buffer.WriteInt8(NotNullValueFlag)
		f.writeCtx.WriteTypeId(INT16)
		f.writeCtx.buffer.WriteInt16(val)
	case int32:
		f.writeCtx.buffer.WriteInt8(NotNullValueFlag)
		f.writeCtx.WriteTypeId(VARINT32)
		f.writeCtx.buffer.WriteVarint32(val)
	case int64:
		f.writeCtx.buffer.WriteInt8(NotNullValueFlag)
		f.writeCtx.WriteTypeId(VARINT64)
		f.writeCtx.buffer.WriteVarint64(val)
	case int:
		f.writeCtx.buffer.WriteInt8(NotNullValueFlag)
		if strconv.IntSize == 64 {
			f.writeCtx.WriteTypeId(VARINT64)
			f.writeCtx.buffer.WriteVarint64(int64(val))
		} else {
			f.writeCtx.WriteTypeId(VARINT32)
			f.writeCtx.buffer.WriteVarint32(int32(val))
		}
	case float32:
		f.writeCtx.buffer.WriteInt8(NotNullValueFlag)
		f.writeCtx.WriteTypeId(FLOAT32)
		f.writeCtx.buffer.WriteFloat32(val)
	case float64:
		f.writeCtx.buffer.WriteInt8(NotNullValueFlag)
		f.writeCtx.WriteTypeId(FLOAT64)
		f.writeCtx.buffer.WriteFloat64(val)
	case Decimal:
		f.writeCtx.buffer.WriteInt8(NotNullValueFlag)
		f.writeCtx.WriteTypeId(DECIMAL)
		writeValidDecimalParts(f.writeCtx.buffer, val.Scale, &val.Unscaled)
	case string:
		f.writeCtx.buffer.WriteInt8(NotNullValueFlag)
		f.writeCtx.WriteTypeId(STRING)
		f.writeCtx.buffer.WriteVarUint32(uint32(len(val)))
		if len(val) > 0 {
			f.writeCtx.buffer.WriteBinary(unsafe.Slice(unsafe.StringData(val), len(val)))
		}
	case []byte:
		f.writeCtx.buffer.WriteInt8(NotNullValueFlag)
		f.writeCtx.WriteTypeId(BINARY)
		f.writeCtx.buffer.WriteLength(len(val))
		f.writeCtx.buffer.WriteBinary(val)
	case []int8:
		f.writeCtx.buffer.WriteInt8(NotNullValueFlag)
		f.writeCtx.WriteTypeId(INT8_ARRAY)
		WriteInt8Slice(f.writeCtx.buffer, val)
	case []int16:
		f.writeCtx.buffer.WriteInt8(NotNullValueFlag)
		f.writeCtx.WriteTypeId(INT16_ARRAY)
		WriteInt16Slice(f.writeCtx.buffer, val)
	case []int32:
		f.writeCtx.buffer.WriteInt8(NotNullValueFlag)
		f.writeCtx.WriteTypeId(INT32_ARRAY)
		WriteInt32Slice(f.writeCtx.buffer, val)
	case []int64:
		f.writeCtx.buffer.WriteInt8(NotNullValueFlag)
		f.writeCtx.WriteTypeId(INT64_ARRAY)
		WriteInt64Slice(f.writeCtx.buffer, val)
	case []int:
		f.writeCtx.buffer.WriteInt8(NotNullValueFlag)
		if strconv.IntSize == 64 {
			f.writeCtx.WriteTypeId(INT64_ARRAY)
		} else {
			f.writeCtx.WriteTypeId(INT32_ARRAY)
		}
		WriteIntSlice(f.writeCtx.buffer, val)
	case []float32:
		f.writeCtx.buffer.WriteInt8(NotNullValueFlag)
		f.writeCtx.WriteTypeId(FLOAT32_ARRAY)
		WriteFloat32Slice(f.writeCtx.buffer, val)
	case []float64:
		f.writeCtx.buffer.WriteInt8(NotNullValueFlag)
		f.writeCtx.WriteTypeId(FLOAT64_ARRAY)
		WriteFloat64Slice(f.writeCtx.buffer, val)
	case []bool:
		f.writeCtx.buffer.WriteInt8(NotNullValueFlag)
		f.writeCtx.WriteTypeId(BOOL_ARRAY)
		WriteBoolSlice(f.writeCtx.buffer, val)
	case map[string]string:
		f.writeCtx.buffer.WriteInt8(NotNullValueFlag)
		f.writeCtx.WriteTypeId(MAP)
		writeMapStringString(f.writeCtx.buffer, val, false)
	case map[string]int64:
		f.writeCtx.buffer.WriteInt8(NotNullValueFlag)
		f.writeCtx.WriteTypeId(MAP)
		writeMapStringInt64(f.writeCtx.buffer, val, false)
	case map[string]int32:
		f.writeCtx.buffer.WriteInt8(NotNullValueFlag)
		f.writeCtx.WriteTypeId(MAP)
		writeMapStringInt32(f.writeCtx.buffer, val, false)
	case map[string]int:
		f.writeCtx.buffer.WriteInt8(NotNullValueFlag)
		f.writeCtx.WriteTypeId(MAP)
		writeMapStringInt(f.writeCtx.buffer, val, false)
	case map[string]float64:
		f.writeCtx.buffer.WriteInt8(NotNullValueFlag)
		f.writeCtx.WriteTypeId(MAP)
		writeMapStringFloat64(f.writeCtx.buffer, val, false)
	case map[string]bool:
		f.writeCtx.buffer.WriteInt8(NotNullValueFlag)
		f.writeCtx.WriteTypeId(MAP)
		writeMapStringBool(f.writeCtx.buffer, val, false)
	case map[int32]int32:
		f.writeCtx.buffer.WriteInt8(NotNullValueFlag)
		f.writeCtx.WriteTypeId(MAP)
		writeMapInt32Int32(f.writeCtx.buffer, val, false)
	case map[int64]int64:
		f.writeCtx.buffer.WriteInt8(NotNullValueFlag)
		f.writeCtx.WriteTypeId(MAP)
		writeMapInt64Int64(f.writeCtx.buffer, val, false)
	case map[int]int:
		f.writeCtx.buffer.WriteInt8(NotNullValueFlag)
		f.writeCtx.WriteTypeId(MAP)
		writeMapIntInt(f.writeCtx.buffer, val, false)
	default:
		// Fall back to the fast serializer path.
		return f.serializeReflectValue(reflect.ValueOf(v))
	}

	if err != nil {
		return nil, err
	}

	// Return copy of buffer data
	return f.writeCtx.buffer.GetByteSlice(0, f.writeCtx.buffer.writerIndex), nil
}

// Deserialize deserializes data directly into the provided target.
// Takes pointer to avoid interface heap allocation and enable direct writes.
// For primitive types, this writes directly to the target pointer.
// For slices, it reuses existing capacity when possible.
// For structs, it reads directly into the struct fields.
// Note: Fory instance is NOT thread-safe. Use ThreadSafeFory for concurrent use.
func Deserialize[T any](f *Fory, data []byte, target *T) error {
	f.Freeze()
	// Generic roots share the same reusable read and metadata owners as the
	// method API, so both entry and every exit must start from a root-clean state.
	f.resetReadState()
	defer f.resetReadState()
	f.readCtx.SetData(data)
	f.readCtx.remainingGraphMemoryBytes = f.config.MaxGraphMemoryBytes
	f.readCtx.remainingUnbackedContainerItems = f.config.MaxUnbackedContainerItems

	var targetVal reflect.Value
	var targetType reflect.Type
	switch any(target).(type) {
	case *bool, *int8, *int16, *int32, *int64, *int, *float32, *float64, *string,
		*[]byte, *[]int8, *[]int16, *[]int32, *[]int64, *[]int, *[]float32, *[]float64, *[]bool:
	default:
		targetVal = reflect.ValueOf(target).Elem()
		targetType = targetVal.Type()
	}

	// ReadData and validate header
	readHeader(f.readCtx)
	if f.readCtx.HasError() {
		return f.readCtx.TakeError()
	}

	// Fast path: type switch for common types (Go compiler can optimize this)
	// For primitives, read null flag, skip type ID, then read value from buffer
	buf := f.readCtx.buffer
	err := f.readCtx.Err()
	switch t := any(target).(type) {
	case *bool:
		_ = buf.ReadInt8(err) // null flag
		if !f.readCtx.readExpectedTypeID(BOOL) {
			return f.readCtx.CheckError()
		}
		*t = buf.ReadBool(err)
		return f.readCtx.CheckError()
	case *int8:
		_ = buf.ReadInt8(err)
		if !f.readCtx.readExpectedTypeID(INT8) {
			return f.readCtx.CheckError()
		}
		*t = buf.ReadInt8(err)
		return f.readCtx.CheckError()
	case *int16:
		_ = buf.ReadInt8(err)
		if !f.readCtx.readExpectedTypeID(INT16) {
			return f.readCtx.CheckError()
		}
		*t = buf.ReadInt16(err)
		return f.readCtx.CheckError()
	case *int32:
		_ = buf.ReadInt8(err)
		if !f.readCtx.readExpectedTypeID(VARINT32) {
			return f.readCtx.CheckError()
		}
		*t = buf.ReadVarint32(err)
		return f.readCtx.CheckError()
	case *int64:
		_ = buf.ReadInt8(err)
		if !f.readCtx.readExpectedTypeID(VARINT64) {
			return f.readCtx.CheckError()
		}
		*t = buf.ReadVarint64(err)
		return f.readCtx.CheckError()
	case *int:
		_ = buf.ReadInt8(err)
		if strconv.IntSize == 32 {
			if !f.readCtx.readExpectedTypeID(VARINT32) {
				return f.readCtx.CheckError()
			}
			*t = int(buf.ReadVarint32(err))
			return f.readCtx.CheckError()
		}
		if !f.readCtx.readExpectedTypeID(VARINT64) {
			return f.readCtx.CheckError()
		}
		*t = int(buf.ReadVarint64(err))
		return f.readCtx.CheckError()
	case *float32:
		_ = buf.ReadInt8(err)
		if !f.readCtx.readExpectedTypeID(FLOAT32) {
			return f.readCtx.CheckError()
		}
		*t = buf.ReadFloat32(err)
		return f.readCtx.CheckError()
	case *float64:
		_ = buf.ReadInt8(err)
		if !f.readCtx.readExpectedTypeID(FLOAT64) {
			return f.readCtx.CheckError()
		}
		*t = buf.ReadFloat64(err)
		return f.readCtx.CheckError()
	case *string:
		_ = buf.ReadInt8(err) // null flag
		if !f.readCtx.readExpectedTypeID(STRING) {
			return f.readCtx.CheckError()
		}
		*t = f.readCtx.ReadString()
		return f.readCtx.CheckError()
	case *[]byte:
		*t = f.readCtx.ReadByteSlice(RefModeNullOnly, true)
		return f.readCtx.CheckError()
	case *[]int8:
		*t = f.readCtx.ReadInt8Slice(RefModeNullOnly, true)
		return f.readCtx.CheckError()
	case *[]int16:
		*t = f.readCtx.ReadInt16Slice(RefModeNullOnly, true)
		return f.readCtx.CheckError()
	case *[]int32:
		*t = f.readCtx.ReadInt32Slice(RefModeNullOnly, true)
		return f.readCtx.CheckError()
	case *[]int64:
		*t = f.readCtx.ReadInt64Slice(RefModeNullOnly, true)
		return f.readCtx.CheckError()
	case *[]int:
		*t = f.readCtx.ReadIntSlice(RefModeNullOnly, true)
		return f.readCtx.CheckError()
	case *[]float32:
		*t = f.readCtx.ReadFloat32Slice(RefModeNullOnly, true)
		return f.readCtx.CheckError()
	case *[]float64:
		*t = f.readCtx.ReadFloat64Slice(RefModeNullOnly, true)
		return f.readCtx.CheckError()
	case *[]bool:
		*t = f.readCtx.ReadBoolSlice(RefModeNullOnly, true)
		return f.readCtx.CheckError()
	case *map[string]string:
		*t = f.readCtx.ReadStringStringMap(RefModeNullOnly, true)
		return f.readCtx.CheckError()
	case *map[string]int64:
		*t = f.readCtx.ReadStringInt64Map(RefModeNullOnly, true)
		return f.readCtx.CheckError()
	case *map[string]int32:
		*t = f.readCtx.ReadStringInt32Map(RefModeNullOnly, true)
		return f.readCtx.CheckError()
	case *map[string]int:
		*t = f.readCtx.ReadStringIntMap(RefModeNullOnly, true)
		return f.readCtx.CheckError()
	case *map[string]float64:
		*t = f.readCtx.ReadStringFloat64Map(RefModeNullOnly, true)
		return f.readCtx.CheckError()
	case *map[string]bool:
		*t = f.readCtx.ReadStringBoolMap(RefModeNullOnly, true)
		return f.readCtx.CheckError()
	case *map[int32]int32:
		*t = f.readCtx.ReadInt32Int32Map(RefModeNullOnly, true)
		return f.readCtx.CheckError()
	case *map[int64]int64:
		*t = f.readCtx.ReadInt64Int64Map(RefModeNullOnly, true)
		return f.readCtx.CheckError()
	case *map[int]int:
		*t = f.readCtx.ReadIntIntMap(RefModeNullOnly, true)
		return f.readCtx.CheckError()
	default:
		// Slow path: use serializer-based deserialization
		if !targetVal.IsValid() {
			targetVal = reflect.ValueOf(target).Elem()
			targetType = targetVal.Type()
		}
		if targetType.Kind() == reflect.Interface {
			f.readCtx.ReadValue(targetVal, f.rootRefMode(), true)
			return f.readCtx.CheckError()
		}
		if typeInfo := f.readCtx.getTypeInfoByType(targetType); typeInfo != nil && typeInfo.Serializer != nil {
			typeInfo.Serializer.Read(f.readCtx, f.rootRefMode(), true, false, targetVal)
			return f.readCtx.CheckError()
		}
		serializer, err := f.typeResolver.getSerializerByType(targetType, false)
		if err != nil {
			return fmt.Errorf("failed to get serializer for type %v: %w", targetType, err)
		}
		serializer.Read(f.readCtx, f.rootRefMode(), true, false, targetVal)
		return f.readCtx.CheckError()
	}
}
