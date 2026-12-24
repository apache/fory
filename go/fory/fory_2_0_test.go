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
	"testing"

	"github.com/apache/fory/go/fory/v2/optional"
	"github.com/stretchr/testify/require"
)

type f20Point2D struct {
	X int32
	Y int32
}

type f20Vector2D struct {
	X int32
	Y int32
}

type f20Point3D struct {
	X int32
	Y int32
	Z int32
}

type f20NestedLeaf struct {
	Label string
	Score int64
}

type f20Role int32

func (f20Role) ForyEnumMarker() {}

const (
	f20RoleUser f20Role = iota
	f20RoleAdmin
)

type f20Balance int64
type f20Counter uint64

type f20NamedIntAndEnum struct {
	PosBalance  f20Balance
	NegBalance  f20Balance
	BigCounter  f20Counter
	Role        f20Role
	BalanceList []f20Balance
	RoleList    []f20Role
}

type f20NestedContainer struct {
	Leaf    f20NestedLeaf
	LeafPtr *f20NestedLeaf
	OptLeaf optional.Optional[*f20NestedLeaf]
	Role    f20Role
	Roles   []f20Role
	Items   []f20NestedLeaf
	ItemArr [2]f20NestedLeaf
	ByKey   map[string]f20NestedLeaf
	TagSet  Set[f20NestedLeaf]
}

type f20CyclicNode struct {
	ID   int32
	Next *f20CyclicNode
}

type f20Order struct {
	OrderID int64
	Amount  int32
}

type f20User struct {
	UserID int64
	Name   string
}

type f20PageResult[T any] struct {
	Total int32
	Items []T
}

type f20PointAndVector struct {
	P f20Point2D
	V f20Vector2D
}

type f20SharedBase struct {
	A int32
	B string
}

type f20SharedNarrow struct {
	A int32
}

type f20SharedRefSource struct {
	First  *f20SharedBase `fory:"ref"`
	Second *f20SharedBase `fory:"ref"`
}

type f20SharedRefTargetMismatch struct {
	First  *f20SharedNarrow `fory:"ref"`
	Second *f20SharedBase   `fory:"ref"`
}

type f20UnionCase struct {
	caseID uint32
	value  any
}

func (u f20UnionCase) ForyUnionMarker() {}
func (u f20UnionCase) ForyUnionGet() (uint32, any) {
	return u.caseID, u.value
}
func (u *f20UnionCase) ForyUnionSet(caseID uint32, value any) {
	u.caseID = caseID
	u.value = value
}

type f20UnboundUnion struct {
	caseID uint32
	value  any
}

func (f20UnboundUnion) ForyUnionMarker() {}
func (u f20UnboundUnion) ForyUnionGet() (uint32, any) {
	return u.caseID, u.value
}
func (u *f20UnboundUnion) ForyUnionSet(caseID uint32, value any) {
	u.caseID = caseID
	u.value = value
}
func (f20UnboundUnion) ForyUnionCases() []UnionCase {
	return []UnionCase{
		{ID: 0, Type: reflect.TypeOf(int32(0)), TypeID: VARINT32},
		{ID: 1, Type: reflect.TypeOf(f20NestedLeaf{}), TypeID: COMPATIBLE_STRUCT},
	}
}

func TestFory20RootHeaderVersionAndValidation(t *testing.T) {
	fx := New(WithXlang(true), WithCompatible(false))
	dataX, err := fx.Serialize(int32(42))
	require.NoError(t, err)
	require.Equal(t, byte(0x41), dataX[0])

	fn := New(WithXlang(false), WithCompatible(false))
	dataN, err := fn.Serialize(int32(42))
	require.NoError(t, err)
	require.Equal(t, byte(0x40), dataN[0])

	// Reject 1.x headers (0x00, 0x01) and reserved version bits (0x81, 0xC1) and reserved flag bits.
	for _, badHeader := range []byte{0x00, 0x01, 0x02, 0x03, 0x80, 0x81, 0xC0, 0xC1, 0x44, 0x45, 0x51, 0x61} {
		payload := bytes.Clone(dataX)
		payload[0] = badHeader
		var out int32
		err := fx.Deserialize(payload, &out)
		require.Error(t, err, "header 0x%02x must be rejected", badHeader)
	}
}

func TestFory20IdentityKind3AndNamedStructZeroFields(t *testing.T) {
	// Reserved identity_kind = 0b11 in field-bearing TypeDef must be rejected.
	f := New(WithXlang(true), WithCompatible(true))
	body := []byte{TypeDefFieldBearingFlag | (0b11 << TypeDefIdentityKindShift)}
	frame, header := typeDefTestFrame(t, body, false)
	_, err := decodeTypeDef(f, frame, header)
	require.Error(t, err)
	require.Contains(t, err.Error(), "reserved TypeDef identity kind 3")

	// NAMED_STRUCT identity-only TypeDef must carry 0 fields on the wire.
	type fixedNamed struct {
		A int32
		B string
	}
	f2 := New(WithXlang(true), WithCompatible(false))
	require.NoError(t, f2.RegisterStructByName(fixedNamed{}, "test.FixedNamed"))
	td, err := buildTypeDef(f2, reflect.ValueOf(fixedNamed{}))
	require.NoError(t, err)
	require.Equal(t, uint32(NAMED_STRUCT), td.typeId)
	require.Empty(t, td.fieldDefs)
}

func TestFory20FourByTwoRegistrationMatrix(t *testing.T) {
	type regMode int
	const (
		modeUnreg regMode = iota
		modeByID
		modeByName
	)
	setup := func(f *Fory, m regMode) {
		switch m {
		case modeByID:
			require.NoError(t, f.RegisterStruct(f20NestedLeaf{}, 501))
		case modeByName:
			require.NoError(t, f.RegisterStructByName(f20NestedLeaf{}, "f20.NestedLeaf"))
		}
	}

	input := f20NestedLeaf{Label: "hello-2.0", Score: 987654321}
	for _, xlang := range []bool{true, false} {
		for _, compat := range []bool{false, true} {
			for _, writerMode := range []regMode{modeUnreg, modeByID, modeByName} {
				for _, readerMode := range []regMode{modeUnreg, modeByID, modeByName} {
					writer := New(WithXlang(xlang), WithCompatible(compat))
					reader := New(WithXlang(xlang), WithCompatible(compat))
					setup(writer, writerMode)
					setup(reader, readerMode)

					data, err := writer.Serialize(&input)
					require.NoError(t, err)
					dataCopy := bytes.Clone(data)

					// Verify wire TypeId for unregistered non-compatible is 1-byte STRUCT with no identity bytes.
					if writerMode == modeUnreg && !compat {
						require.Equal(t, byte(STRUCT), dataCopy[2])
					}
					if writerMode == modeUnreg && compat {
						require.Equal(t, byte(COMPATIBLE_STRUCT), dataCopy[2])
					}

					var out f20NestedLeaf
					require.NoError(t, reader.Deserialize(dataCopy, &out))
					require.Equal(t, input, out)

					// Generic API Deserialize[T] must also work.
					var outGeneric f20NestedLeaf
					require.NoError(t, Deserialize(reader, dataCopy, &outGeneric))
					require.Equal(t, input, outGeneric)
				}
			}
		}
	}
}

func TestFory20UnregisteredNestedContainersAndEnums(t *testing.T) {
	leaf1 := f20NestedLeaf{Label: "alpha", Score: 11}
	leaf2 := f20NestedLeaf{Label: "beta", Score: 22}
	tagSet := NewSet[f20NestedLeaf]()
	tagSet.Add(leaf1, leaf2)

	input := f20NestedContainer{
		Leaf:    leaf1,
		LeafPtr: &leaf2,
		OptLeaf: optional.Some(&leaf1),
		Role:    f20RoleAdmin,
		Roles:   []f20Role{f20RoleUser, f20RoleAdmin},
		Items:   []f20NestedLeaf{leaf1, leaf2},
		ItemArr: [2]f20NestedLeaf{leaf2, leaf1},
		ByKey:   map[string]f20NestedLeaf{"k1": leaf1, "k2": leaf2},
		TagSet:  tagSet,
	}

	for _, compat := range []bool{false, true} {
		f := New(WithXlang(true), WithCompatible(compat), WithTrackRef(true))
		data, err := f.Serialize(&input)
		require.NoError(t, err)

		var out f20NestedContainer
		require.NoError(t, f.Deserialize(bytes.Clone(data), &out))
		require.Equal(t, input, out)

		// Standalone unregistered containers at root.
		sliceData, err := f.Serialize([]f20NestedLeaf{leaf1, leaf2})
		require.NoError(t, err)
		var outSlice []f20NestedLeaf
		require.NoError(t, f.Deserialize(bytes.Clone(sliceData), &outSlice))
		require.Equal(t, []f20NestedLeaf{leaf1, leaf2}, outSlice)

		mapData, err := f.Serialize(map[string]f20NestedLeaf{"only": leaf1})
		require.NoError(t, err)
		var outMap map[string]f20NestedLeaf
		require.NoError(t, f.Deserialize(bytes.Clone(mapData), &outMap))
		require.Equal(t, map[string]f20NestedLeaf{"only": leaf1}, outMap)

		setData, err := f.Serialize(tagSet)
		require.NoError(t, err)
		var outSet Set[f20NestedLeaf]
		require.NoError(t, f.Deserialize(bytes.Clone(setData), &outSet))
		require.Equal(t, tagSet, outSet)
	}
}

func TestFory20Point2DVector2DStructuralCollisionAndDynamicIsolation(t *testing.T) {
	f := New(WithXlang(true), WithCompatible(true))

	// Both Point2D and Vector2D are unregistered and structurally identical (X, Y int32).
	p := f20Point2D{X: 3, Y: 4}
	v := f20Vector2D{X: 30, Y: 40}

	pData, err := f.Serialize(&p)
	require.NoError(t, err)
	pBytes := bytes.Clone(pData)

	vData, err := f.Serialize(&v)
	require.NoError(t, err)
	vBytes := bytes.Clone(vData)

	// Decoding into Point2D and Vector2D must stay isolated (L0/L1/L2 decoupling).
	var pOut f20Point2D
	require.NoError(t, f.Deserialize(pBytes, &pOut))
	require.Equal(t, p, pOut)

	var vOut f20Vector2D
	require.NoError(t, f.Deserialize(vBytes, &vOut))
	require.Equal(t, v, vOut)

	// Cross-decoding UNBOUND Point2D into Vector2D works by declared target type.
	var vFromP f20Vector2D
	require.NoError(t, f.Deserialize(pBytes, &vFromP))
	require.Equal(t, f20Vector2D{X: 3, Y: 4}, vFromP)

	// Schema evolution: Point3D -> Point2D and Point2D -> Point3D (both unregistered).
	p3 := f20Point3D{X: 7, Y: 8, Z: 9}
	p3Data, err := f.Serialize(&p3)
	require.NoError(t, err)
	var p2FromP3 f20Point2D
	require.NoError(t, f.Deserialize(bytes.Clone(p3Data), &p2FromP3))
	require.Equal(t, f20Point2D{X: 7, Y: 8}, p2FromP3)

	var p3FromP2 f20Point3D
	require.NoError(t, f.Deserialize(pBytes, &p3FromP2))
	require.Equal(t, f20Point3D{X: 3, Y: 4, Z: 0}, p3FromP2)

	// Both Point2D and Vector2D inside one struct.
	pv := f20PointAndVector{P: p, V: v}
	pvData, err := f.Serialize(&pv)
	require.NoError(t, err)
	var pvOut f20PointAndVector
	require.NoError(t, f.Deserialize(bytes.Clone(pvData), &pvOut))
	require.Equal(t, pv, pvOut)

	// Dynamic `any` MUST reject UNBOUND even after Point2D/Vector2D warmed the caches!
	var dyn any
	require.Error(t, f.Deserialize(pBytes, &dyn))
	require.Nil(t, dyn)
}

func TestFory20GenericInstantiationIsolation(t *testing.T) {
	f := New(WithXlang(true), WithCompatible(true))

	orderPage := f20PageResult[f20Order]{
		Total: 2,
		Items: []f20Order{{OrderID: 1, Amount: 100}, {OrderID: 2, Amount: 200}},
	}
	userPage := f20PageResult[f20User]{
		Total: 1,
		Items: []f20User{{UserID: 7, Name: "alice"}},
	}

	orderData, err := f.Serialize(&orderPage)
	require.NoError(t, err)
	orderBytes := bytes.Clone(orderData)

	userData, err := f.Serialize(&userPage)
	require.NoError(t, err)
	userBytes := bytes.Clone(userData)

	var outOrder f20PageResult[f20Order]
	require.NoError(t, f.Deserialize(orderBytes, &outOrder))
	require.Equal(t, orderPage, outOrder)

	var outUser f20PageResult[f20User]
	require.NoError(t, f.Deserialize(userBytes, &outUser))
	require.Equal(t, userPage, outUser)
}

func TestFory20UnregisteredCyclicAndSharedRefTypeMismatch(t *testing.T) {
	f := New(WithXlang(true), WithCompatible(true), WithTrackRef(true))

	// Self-referential unregistered cyclic struct.
	a := &f20CyclicNode{ID: 1}
	b := &f20CyclicNode{ID: 2, Next: a}
	a.Next = b

	data, err := f.Serialize(a)
	require.NoError(t, err)

	var out *f20CyclicNode
	require.NoError(t, f.Deserialize(bytes.Clone(data), &out))
	require.NotNil(t, out)
	require.Equal(t, int32(1), out.ID)
	require.NotNil(t, out.Next)
	require.Equal(t, int32(2), out.Next.ID)
	require.Same(t, out, out.Next.Next)

	// Shared-reference target type mismatch MUST error cleanly instead of silently losing fields.
	shared := &f20SharedBase{A: 99, B: "full"}
	src := f20SharedRefSource{First: shared, Second: shared}
	srcData, err := f.Serialize(&src)
	require.NoError(t, err)

	var mismatched f20SharedRefTargetMismatch
	err = f.Deserialize(bytes.Clone(srcData), &mismatched)
	require.Error(t, err)
	require.Contains(t, err.Error(), "not assignable")
}

func TestFory20UnionWithUnregisteredStructCase(t *testing.T) {
	f := New(WithXlang(true), WithCompatible(true))
	unionSer := NewUnionSerializer(
		UnionCase{ID: 0, Type: reflect.TypeOf(int32(0)), TypeID: VARINT32},
		UnionCase{ID: 1, Type: reflect.TypeOf(f20NestedLeaf{}), TypeID: COMPATIBLE_STRUCT},
	)
	require.NoError(t, f.RegisterUnion(f20UnionCase{}, 801, unionSer))

	orig := f20UnionCase{caseID: 1, value: f20NestedLeaf{Label: "in-union", Score: 77}}
	data, err := f.Serialize(&orig)
	require.NoError(t, err)

	var out f20UnionCase
	require.NoError(t, f.Deserialize(bytes.Clone(data), &out))
	require.Equal(t, orig, out)
}

func TestFory20UnboundQuotaSaturationUncached(t *testing.T) {
	type v1 struct{ A int32 }
	type v2 struct {
		A int32
		B int32
	}
	type v3 struct {
		A int32
		C string
	}
	type target struct {
		A int32
	}

	writer := New(WithXlang(true), WithCompatible(true))
	d1, err := writer.Serialize(&v1{A: 1})
	require.NoError(t, err)
	b1 := bytes.Clone(d1)
	d2, err := writer.Serialize(&v2{A: 2, B: 20})
	require.NoError(t, err)
	b2 := bytes.Clone(d2)
	d3, err := writer.Serialize(&v3{A: 3, C: "three"})
	require.NoError(t, err)
	b3 := bytes.Clone(d3)

	// Cap cached remote schema versions per target to 1; extra schemas must still decode uncached.
	reader := New(WithXlang(true), WithCompatible(true), WithMaxSchemaVersionsPerType(1))
	var out target
	require.NoError(t, reader.Deserialize(b1, &out))
	require.Equal(t, int32(1), out.A)
	require.NoError(t, reader.Deserialize(b2, &out))
	require.Equal(t, int32(2), out.A)
	require.NoError(t, reader.Deserialize(b3, &out))
	require.Equal(t, int32(3), out.A)
	require.LessOrEqual(t, len(reader.typeResolver.defIdToTypeDef), 1)
	require.Empty(t, reader.MetaContext().readTypeInfos)
}

func TestFory20UnboundMetaBackRefDynamicRejected(t *testing.T) {
	type typedAndDyn struct {
		First  f20Point2D
		Second any
	}
	writer := New(WithXlang(true), WithCompatible(true))
	data, err := writer.Serialize(&typedAndDyn{
		First:  f20Point2D{X: 1, Y: 2},
		Second: f20Point2D{X: 3, Y: 4},
	})
	require.NoError(t, err)
	wireBytes := bytes.Clone(data)

	// Warm f20Point2D on reader so First takes the L0 hit path and appends localInfo to MetaContext.
	reader := New(WithXlang(true), WithCompatible(true))
	pBytes, err := writer.Serialize(&f20Point2D{X: 7, Y: 8})
	require.NoError(t, err)
	var warmed f20Point2D
	require.NoError(t, reader.Deserialize(bytes.Clone(pBytes), &warmed))

	// Second is dynamic any referencing the same UNBOUND meta index; must reject rather than
	// materializing an unregistered concrete Go struct into any.
	var out typedAndDyn
	err = reader.Deserialize(wireBytes, &out)
	require.Error(t, err)
}

func TestFory20UnboundMetaBackRefDistinctTargetsAfterL0Hit(t *testing.T) {
	// Write a struct with two identical f20Point2D fields so the second uses a stream meta back-ref,
	// then decode into f20PointAndVector (P: f20Point2D, V: f20Vector2D) after warming f20Point2D on L0.
	type twoPoints struct {
		P f20Point2D
		V f20Point2D
	}
	writer := New(WithXlang(true), WithCompatible(true))
	data, err := writer.Serialize(&twoPoints{
		P: f20Point2D{X: 10, Y: 20},
		V: f20Point2D{X: 30, Y: 40},
	})
	require.NoError(t, err)
	wireBytes := bytes.Clone(data)

	reader := New(WithXlang(true), WithCompatible(true))
	// Warm f20Point2D so decoding P hits L0 and stores localInfo in MetaContext.readTypeInfos.
	pBytes, err := writer.Serialize(&f20Point2D{X: 1, Y: 2})
	require.NoError(t, err)
	var warmed f20Point2D
	require.NoError(t, reader.Deserialize(bytes.Clone(pBytes), &warmed))

	var out f20PointAndVector
	require.NoError(t, reader.Deserialize(wireBytes, &out))
	require.Equal(t, f20Point2D{X: 10, Y: 20}, out.P)
	require.Equal(t, f20Vector2D{X: 30, Y: 40}, out.V)
}

func TestFory20NamedIntegersPreserveRangeAlongsideUnregisteredEnum(t *testing.T) {
	for _, compatible := range []bool{true, false} {
		writer := New(WithXlang(true), WithCompatible(compatible))
		reader := New(WithXlang(true), WithCompatible(compatible))

		orig := f20NamedIntAndEnum{
			PosBalance:  f20Balance(1 << 40),
			NegBalance:  f20Balance(-1),
			BigCounter:  f20Counter((uint64(1) << 50) + 12345),
			Role:        f20RoleAdmin,
			BalanceList: []f20Balance{f20Balance(-(1 << 45)), f20Balance(-1), f20Balance(1 << 42)},
			RoleList:    []f20Role{f20RoleUser, f20RoleAdmin},
		}
		data, err := writer.Serialize(&orig)
		require.NoError(t, err)

		var out f20NamedIntAndEnum
		require.NoError(t, reader.Deserialize(bytes.Clone(data), &out))
		require.Equal(t, orig, out)

		// Verify root round-trips and wire type IDs distinguish named integers from marked enums.
		bal := f20Balance(1 << 40)
		balBytes, err := writer.Serialize(bal)
		require.NoError(t, err)
		require.Equal(t, uint8(VARINT64), balBytes[2])
		var balOut f20Balance
		require.NoError(t, reader.Deserialize(bytes.Clone(balBytes), &balOut))
		require.Equal(t, bal, balOut)

		negBal := f20Balance(-1)
		negBytes, err := writer.Serialize(negBal)
		require.NoError(t, err)
		var negOut f20Balance
		require.NoError(t, reader.Deserialize(bytes.Clone(negBytes), &negOut))
		require.Equal(t, negBal, negOut)

		roleBytes, err := writer.Serialize(f20RoleAdmin)
		require.NoError(t, err)
		require.Equal(t, uint8(ENUM), roleBytes[2])
		var roleOut f20Role
		require.NoError(t, reader.Deserialize(bytes.Clone(roleBytes), &roleOut))
		require.Equal(t, f20RoleAdmin, roleOut)

		// Marked enum with out-of-range ordinal must return a controlled serialization error.
		invalidRole := f20Role(-1)
		_, err = writer.Serialize(invalidRole)
		require.Error(t, err)
	}
}

func TestFory20UnboundUnionRoundTrip(t *testing.T) {
	for _, compatible := range []bool{true, false} {
		writer := New(WithXlang(true), WithCompatible(compatible))
		reader := New(WithXlang(true), WithCompatible(compatible))

		primOrig := f20UnboundUnion{caseID: 0, value: int32(-123456)}
		primBytes, err := writer.Serialize(&primOrig)
		require.NoError(t, err)
		// Byte 0: root header, Byte 1: ref flag, Byte 2: wire type id (UNION)
		require.Equal(t, uint8(UNION), primBytes[2])

		var primOut f20UnboundUnion
		require.NoError(t, reader.Deserialize(bytes.Clone(primBytes), &primOut))
		require.Equal(t, primOrig, primOut)

		structOrig := f20UnboundUnion{
			caseID: 1,
			value:  f20NestedLeaf{Label: "unbound-union-leaf", Score: 99},
		}
		structBytes, err := writer.Serialize(&structOrig)
		require.NoError(t, err)
		require.Equal(t, uint8(UNION), structBytes[2])

		var structOut f20UnboundUnion
		require.NoError(t, reader.Deserialize(bytes.Clone(structBytes), &structOut))
		require.Equal(t, structOrig, structOut)

		// Dynamic any read must reject an UNBOUND UNION with no registered identity.
		var dynOut any
		require.Error(t, reader.Deserialize(bytes.Clone(structBytes), &dynOut))

		// Struct holding an unregistered union field must also round-trip cleanly.
		type unionHolder struct {
			Tag   string
			Value f20UnboundUnion
		}
		holderOrig := unionHolder{Tag: "holder", Value: structOrig}
		holderBytes, err := writer.Serialize(&holderOrig)
		require.NoError(t, err)
		var holderOut unionHolder
		require.NoError(t, reader.Deserialize(bytes.Clone(holderBytes), &holderOut))
		require.Equal(t, holderOrig, holderOut)
	}

	// Asymmetric: registered union writer -> unregistered UnionDescriptor reader.
	regWriter := New(WithXlang(true), WithCompatible(true))
	require.NoError(t, regWriter.RegisterUnion(
		f20UnboundUnion{},
		812,
		NewUnionSerializer(f20UnboundUnion{}.ForyUnionCases()...),
	))
	unregReader := New(WithXlang(true), WithCompatible(true))
	asymOrig := f20UnboundUnion{caseID: 1, value: f20NestedLeaf{Label: "asym-union", Score: 55}}
	asymBytes, err := regWriter.Serialize(&asymOrig)
	require.NoError(t, err)
	require.Equal(t, uint8(TYPED_UNION), asymBytes[2])

	var asymOut f20UnboundUnion
	require.NoError(t, unregReader.Deserialize(bytes.Clone(asymBytes), &asymOut))
	require.Equal(t, asymOrig, asymOut)
}
