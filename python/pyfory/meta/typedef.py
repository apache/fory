# Licensed to the Apache Software Foundation (ASF) under one
# or more contributor license agreements.  See the NOTICE file
# distributed with this work for additional information
# regarding copyright ownership.  The ASF licenses this file
# to you under the Apache License, Version 2.0 (the
# "License"); you may not use this file except in compliance
# with the License.  You may obtain a copy of the License at
#
#   http://www.apache.org/licenses/LICENSE-2.0
#
# Unless required by applicable law or agreed to in writing,
# software distributed under the License is distributed on an
# "AS IS" BASIS, WITHOUT WARRANTIES OR CONDITIONS OF ANY
# KIND, either express or implied.  See the License for the
# specific language governing permissions and limitations
# under the License.

import enum
import array
import typing
from collections import abc
from typing import List
from pyfory.annotation import ArrayMeta
from pyfory.types import (
    IdentityKind,
    TypeId,
    is_enum_type,
    is_polymorphic_type,
    is_union_type,
    strip_user_type_identity,
)
from pyfory._fory import NO_USER_TYPE_ID
from pyfory.serialization import Buffer
from pyfory.type_util import get_homogeneous_tuple_elem_type, infer_field
from pyfory.meta.metastring import Encoding
from pyfory.type_util import infer_field_types
from pyfory.type_util import _SEQUENCE_TYPES, _SET_TYPES, _MAPPING_TYPES
from pyfory.lib.mmh3 import hash_buffer
from pyfory.field import MAX_FIELD_ID


# Constants from the Fory 2.0 specification
SMALL_NUM_FIELDS_THRESHOLD = 0b11111
TYPE_DEF_FIELD_BEARING_FLAG = 0b10000000
TYPE_DEF_IDENTITY_SHIFT = 5
TYPE_DEF_IDENTITY_MASK = 0b11
FIELD_NAME_SIZE_THRESHOLD = 0b1111  # 4-bit threshold for field names
BIG_NAME_THRESHOLD = 0b111111  # 6-bit threshold for namespace/typename
COMPRESS_META_FLAG = 0b1 << 8
RESERVED_META_FLAGS = 0b111 << 9
META_SIZE_MASKS = 0xFF
NUM_HASH_BITS = 52
TYPEDEF_HASH_SHIFT = 64 - NUM_HASH_BITS
TYPEDEF_HASH_MASK = ((1 << 64) - 1) ^ ((1 << TYPEDEF_HASH_SHIFT) - 1)
_INT64_MIN = -(1 << 63)
_UINT64_MASK = (1 << 64) - 1

NAMESPACE_ENCODINGS = [
    Encoding.UTF_8,
    Encoding.ALL_TO_LOWER_SPECIAL,
    Encoding.LOWER_UPPER_DIGIT_SPECIAL,
]
TYPE_NAME_ENCODINGS = [
    Encoding.UTF_8,
    Encoding.ALL_TO_LOWER_SPECIAL,
    Encoding.LOWER_UPPER_DIGIT_SPECIAL,
    Encoding.FIRST_TO_LOWER_SPECIAL,
]

# Field name encoding constants
FIELD_NAME_ENCODING_UTF8 = 0b00
FIELD_NAME_ENCODING_ALL_TO_LOWER_SPECIAL = 0b01
FIELD_NAME_ENCODING_LOWER_UPPER_DIGIT_SPECIAL = 0b10
FIELD_NAME_ENCODING_TAG_ID = 0b11
FIELD_NAME_ENCODINGS = [
    Encoding.UTF_8,
    Encoding.ALL_TO_LOWER_SPECIAL,
    Encoding.LOWER_UPPER_DIGIT_SPECIAL,
]

# TAG_ID encoding constants
TAG_ID_SIZE_THRESHOLD = 0b1111  # 4-bit threshold for tag IDs (0-14 inline, 15 = overflow)


def is_struct_typedef_kind(type_id: int) -> bool:
    return type_id in {
        TypeId.STRUCT,
        TypeId.TYPED_STRUCT,
        TypeId.NAMED_STRUCT,
        TypeId.COMPATIBLE_STRUCT,
    }


def is_field_bearing_typedef_kind(type_id: int) -> bool:
    return type_id == TypeId.COMPATIBLE_STRUCT


def is_named_typedef_kind(type_id: int) -> bool:
    return type_id in {
        TypeId.NAMED_STRUCT,
        TypeId.NAMED_ENUM,
        TypeId.NAMED_EXT,
        TypeId.NAMED_UNION,
    }


def xlang_identity_only_kind_code(type_id: int) -> int:
    mapping = {
        TypeId.NAMED_ENUM: 0,
        TypeId.NAMED_STRUCT: 1,
        TypeId.NAMED_EXT: 2,
        TypeId.NAMED_UNION: 3,
    }
    try:
        return mapping[type_id]
    except KeyError as exc:
        raise ValueError(f"Unsupported identity-only TypeDef kind {type_id}") from exc


def xlang_identity_only_type_id(kind_code: int) -> int:
    mapping = {
        0: TypeId.NAMED_ENUM,
        1: TypeId.NAMED_STRUCT,
        2: TypeId.NAMED_EXT,
        3: TypeId.NAMED_UNION,
    }
    try:
        return mapping[kind_code]
    except KeyError as exc:
        raise ValueError(f"Unsupported identity-only TypeDef kind code {kind_code}") from exc


def _normalize_user_type_id(type_id: int) -> int:
    if type_id in {
        TypeId.STRUCT,
        TypeId.TYPED_STRUCT,
        TypeId.COMPATIBLE_STRUCT,
        TypeId.NAMED_STRUCT,
        TypeId.UNKNOWN,
    }:
        return TypeId.STRUCT
    if type_id in {TypeId.ENUM, TypeId.TYPED_ENUM, TypeId.NAMED_ENUM}:
        return TypeId.ENUM
    if type_id in {TypeId.EXT, TypeId.TYPED_EXT, TypeId.NAMED_EXT}:
        return TypeId.EXT
    if type_id in {TypeId.UNION, TypeId.TYPED_UNION, TypeId.NAMED_UNION}:
        return TypeId.UNION
    return type_id


def _typedef_hash_key(header: int) -> int:
    # The wire header can arrive as a signed int64. Normalize before shifting so
    # the protocol's top 52 bits remain the same identity in every Python path.
    return (header & _UINT64_MASK) >> TYPEDEF_HASH_SHIFT


def _typedef_header_hash(encoded: bytes, header_low_bits: int) -> int:
    hash_input = encoded + bytes((header_low_bits & 0xFF, (header_low_bits >> 8) & 0xFF))
    hash_value = hash_buffer(hash_input, 47)[0]
    shifted = (hash_value << TYPEDEF_HASH_SHIFT) & _UINT64_MASK
    if shifted >= (1 << 63):
        shifted -= 1 << 64
    if shifted != _INT64_MIN and shifted < 0:
        shifted = -shifted
    return (shifted & _UINT64_MASK) & TYPEDEF_HASH_MASK


class TypeDef:
    def __init__(
        self,
        namespace: str,
        typename: str,
        cls: type,
        type_id: int,
        fields: List["FieldInfo"],
        encoded: bytes = None,
        is_compressed: bool = False,
        user_type_id: int = NO_USER_TYPE_ID,
        identity_kind: int = None,
    ):
        self.namespace = namespace
        self.typename = typename
        self.cls = cls
        self.type_id = type_id
        self.user_type_id = user_type_id
        if identity_kind is None:
            if is_named_typedef_kind(type_id):
                identity_kind = IdentityKind.BY_NAME
            elif user_type_id not in {None, NO_USER_TYPE_ID}:
                identity_kind = IdentityKind.BY_ID
            else:
                identity_kind = IdentityKind.UNBOUND
        self.identity_kind = identity_kind
        self.fields = fields
        self.encoded = encoded
        self.is_compressed = is_compressed
        if type(encoded) is bytes and len(encoded) >= 8:
            self.header_hash = _typedef_hash_key(int.from_bytes(encoded[:8], "little", signed=True))
        else:
            self.header_hash = 0

    def is_isomorphic_to(self, other: "TypeDef") -> bool:
        if other is None or self.type_id != other.type_id or len(self.fields) != len(other.fields):
            return False
        for rf, lf in zip(self.fields, other.fields):
            if rf.tag_id != lf.tag_id:
                return False
            if rf.tag_id < 0 and rf.name != lf.name and _snake_to_camel(rf.name) != lf.name:
                return False
            if not _isomorphic_field_type_match(rf.field_type, lf.field_type):
                return False
        return True

    def create_fields_serializer(self, resolver, resolved_field_names=None, local_field_types=None, target_cls=None):
        """Create serializers for each field.

        Args:
            resolver: The type resolver
            resolved_field_names: Optional list of resolved field names (for TAG_ID encoding).
                                  If None, uses field_info.name directly.
            local_field_types: Optional precomputed local field type map.
            target_cls: Optional concrete target class overriding self.cls.
        """
        cls = target_cls if target_cls is not None else self.cls
        field_types = local_field_types
        if field_types is None:
            field_types = infer_field_types(cls, field_nullable=resolver.field_nullable)
        serializers = []
        for i, field_info in enumerate(self.fields):
            # Use resolved name if provided, otherwise use original name
            lookup_name = resolved_field_names[i] if resolved_field_names else field_info.name
            serializer = field_info.field_type.create_serializer(resolver, field_types.get(lookup_name, None))
            serializers.append(serializer)
        return serializers

    def get_field_names(self):
        return [field_info.name for field_info in self.fields]

    def _resolve_field_names_from_tag_ids(self, target_cls=None):
        """Resolve actual field names from TAG_ID encoding or wire field names.

        When TAG_ID encoding is used, field names in the TypeDef are placeholders like "__tag_N__".
        This method looks up the target class's field metadata to find the actual field names
        that correspond to each tag_id.

        For field name encoding (non-TAG_ID), the wire field name may be in snake_case
        (Java's xlang convention) while the Python class may use either snake_case or camelCase.
        This method tries to match the wire name against the Python class fields.

        Returns:
            List of resolved field names (same order as self.fields)
        """
        import dataclasses
        from pyfory.field import extract_field_meta

        cls = target_cls if target_cls is not None else self.cls

        # Build tag_id -> actual field name mapping from the class
        tag_id_to_field_name = {}
        class_field_names = set()
        if cls is not None and dataclasses.is_dataclass(cls):
            for dc_field in dataclasses.fields(cls):
                class_field_names.add(dc_field.name)
                meta = extract_field_meta(dc_field)
                if meta is not None and meta.id >= 0:
                    tag_id_to_field_name[meta.id] = dc_field.name

        # Resolve field names
        resolved_names = []
        for field_info in self.fields:
            if field_info.tag_id >= 0 and field_info.tag_id in tag_id_to_field_name:
                # TAG_ID encoding: use the actual field name from the class
                resolved_names.append(tag_id_to_field_name[field_info.tag_id])
            else:
                # Field name encoding: try to match with class fields
                wire_name = field_info.name
                if wire_name in class_field_names:
                    # Wire name matches class field directly (e.g., snake_case or camelCase)
                    resolved_names.append(wire_name)
                else:
                    # Try converting snake_case to camelCase
                    camel_name = _snake_to_camel(wire_name)
                    if camel_name in class_field_names:
                        resolved_names.append(camel_name)
                    else:
                        # Fallback: use the wire name as-is
                        resolved_names.append(wire_name)
        return resolved_names

    def create_serializer(self, resolver, target_cls=None, type_hints_override=None):
        cls = target_cls if target_cls is not None else self.cls
        if not is_field_bearing_typedef_kind(self.type_id):
            if cls is not None:
                return resolver.get_type_info(cls).serializer
            if is_named_typedef_kind(self.type_id):
                typeinfo = resolver.get_type_info_by_name(self.namespace, self.typename)
                if typeinfo is not None:
                    return typeinfo.serializer
                if self.type_id == TypeId.NAMED_ENUM:
                    from pyfory.serializer import NonExistEnumSerializer

                    return NonExistEnumSerializer(resolver)
                name = f"{self.namespace}.{self.typename}" if self.namespace else self.typename
                raise ValueError(f"TypeDef {name} is not registered")
            return resolver.get_type_info_by_id(self.type_id, user_type_id=self.user_type_id).serializer
        from pyfory.struct import DataClassSerializer, UnknownStruct, UnknownStructSerializer
        from pyfory.struct import FieldInfo as StructFieldInfo
        from pyfory.type_util import get_type_hints, unwrap_optional

        if cls is UnknownStruct:
            return UnknownStructSerializer(resolver, self)

        # Resolve actual field names from TAG_ID encoding if needed
        field_names = self._resolve_field_names_from_tag_ids(target_cls=cls)

        local_field_infos = build_field_infos(resolver, cls, type_hints_override=type_hints_override)
        local_infos_by_name = {field_info.name: field_info for field_info in local_field_infos}
        local_infos_by_tag = {field_info.tag_id: field_info for field_info in local_field_infos if field_info.tag_id >= 0}
        local_field_types = infer_field_types(cls, field_nullable=resolver.field_nullable, type_hints_override=type_hints_override)
        type_hints = type_hints_override if type_hints_override is not None else get_type_hints(cls)
        unknown_struct_typeinfo = resolver.get_type_info(UnknownStruct, create=False)
        runtime_field_infos = []
        for i, field_info in enumerate(self.fields):
            resolved_name = field_names[i]
            local_info = None
            if field_info.tag_id >= 0:
                local_info = local_infos_by_tag.get(field_info.tag_id)
            if local_info is None:
                local_info = local_infos_by_name.get(resolved_name)
            can_assign, validation_field_type = plan_field_assignment(
                field_info.field_type,
                local_info.field_type if local_info is not None else None,
            )
            if local_info is not None and not can_assign:
                from pyfory.error import TypeNotCompatibleError

                raise TypeNotCompatibleError(f"Compatible field {resolved_name!r} cannot be read as local field {local_info.name!r}")
            for_skip = local_info is None or not can_assign
            type_hint = type_hints.get(resolved_name, typing.Any)
            unwrapped_type, _ = unwrap_optional(type_hint, field_nullable=resolver.field_nullable)
            serializer = _create_compatible_field_serializer(
                resolver,
                resolved_name,
                type_hint,
                field_info.field_type,
                local_info.field_type if local_info is not None else None,
                None if for_skip else local_field_types.get(resolved_name, None),
                for_skip=for_skip,
            )
            expected_typeinfo = None
            is_dynamic = is_polymorphic_type(field_info.field_type.type_id)
            if is_dynamic:
                if for_skip:
                    expected_typeinfo = unknown_struct_typeinfo
                elif unwrapped_type is not typing.Any and unwrapped_type is not object:
                    expected_typeinfo = resolver.resolve_field_target_type_info(unwrapped_type)
            runtime_field_infos.append(
                StructFieldInfo(
                    name=resolved_name,
                    index=i,
                    type_hint=type_hint,
                    tag_id=field_info.tag_id,
                    nullable=field_info.field_type.is_nullable,
                    ref=field_info.field_type.is_tracking_ref,
                    dynamic=is_dynamic,
                    runtime_ref_tracking=field_info.field_type.is_tracking_ref,
                    type_id=field_info.field_type.type_id,
                    serializer=serializer,
                    unwrapped_type=unwrapped_type,
                    field_type=field_info.field_type,
                    assign=can_assign,
                    validation_field_type=validation_field_type,
                    expected_typeinfo=expected_typeinfo,
                )
            )

        return DataClassSerializer(
            resolver,
            cls,
            field_infos=runtime_field_infos,
            fields_from_typedef=True,
            type_hints_override=type_hints_override,
        )

    def __repr__(self):
        return (
            f"TypeDef(namespace={self.namespace}, typename={self.typename}, cls={self.cls}, "
            f"type_id={self.type_id}, identity_kind={self.identity_kind}, user_type_id={self.user_type_id}, "
            f"fields={self.fields}, is_compressed={self.is_compressed})"
        )


def _snake_to_camel(s: str) -> str:
    """Convert snake_case to camelCase.

    This reverses Java's lowerCamelToLowerUnderscore conversion:
    - new_object -> newObject
    - old_object -> oldObject
    - my_field_name -> myFieldName

    If there are no underscores, the string is returned unchanged.
    """
    if "_" not in s:
        return s
    parts = s.split("_")
    # First part stays lowercase, rest are capitalized
    return parts[0] + "".join(part.capitalize() for part in parts[1:])


class FieldInfo:
    def __init__(self, name: str, field_type: "FieldType", defined_class: str, tag_id: int = -1):
        if tag_id < -1 or tag_id > MAX_FIELD_ID:
            raise ValueError(f"tag_id must be -1 or in [0, {MAX_FIELD_ID}], got {tag_id}")
        self.name = name
        self.field_type = field_type
        self.defined_class = defined_class
        self.tag_id = tag_id  # -1 is the internal no-ID sentinel, >=0 = use tag ID encoding

    def uses_tag_id(self) -> bool:
        """Returns True if this field uses TAG_ID encoding."""
        return self.tag_id >= 0

    def write(self, buffer: Buffer):
        self.field_type.write(buffer, True)

    @classmethod
    def read(cls, buffer: Buffer, resolver):
        field_type = FieldType.read(buffer, resolver)
        # Note: name and defined_class would need to be read from the buffer
        # This is a simplified version
        return cls("", field_type, "")

    def __repr__(self):
        return f"FieldInfo(name={self.name}, field_type={self.field_type}, defined_class={self.defined_class}, tag_id={self.tag_id})"


class FieldType:
    def __init__(
        self,
        type_id: int,
        is_monomorphic: bool,
        is_nullable: bool,
        is_tracking_ref: bool,
        user_type_id: int = NO_USER_TYPE_ID,
    ):
        self.type_id = type_id
        self.user_type_id = user_type_id
        self.is_monomorphic = is_monomorphic
        self.is_nullable = is_nullable
        self.is_tracking_ref = is_tracking_ref
        self.tracking_ref_override = None

    def write(self, buffer: Buffer, write_flags: bool = True):
        xtype_id = self.type_id
        if write_flags:
            xtype_id = xtype_id << 2
            if self.is_nullable:
                xtype_id |= 0b10
            if self.is_tracking_ref:
                xtype_id |= 0b1
            buffer.write_var_uint32(xtype_id)
        else:
            buffer.write_uint8(xtype_id)
        # Handle nested types
        if self.type_id in [TypeId.LIST, TypeId.SET]:
            self.element_type.write(buffer, True)
        elif self.type_id == TypeId.MAP:
            self.key_type.write(buffer, True)
            self.value_type.write(buffer, True)

    @classmethod
    def read(cls, buffer: Buffer, resolver):
        xtype_id = buffer.read_var_uint32()
        is_tracking_ref = (xtype_id & 0b1) != 0
        is_nullable = (xtype_id & 0b10) != 0
        xtype_id = xtype_id >> 2
        return cls.read_with_type(buffer, resolver, xtype_id, is_nullable, is_tracking_ref)

    @classmethod
    def read_with_type(
        cls,
        buffer: Buffer,
        resolver,
        xtype_id: int,
        is_nullable: bool,
        is_tracking_ref: bool,
    ):
        user_type_id = NO_USER_TYPE_ID
        if xtype_id in [TypeId.LIST, TypeId.SET]:
            element_type = cls.read(buffer, resolver)
            return CollectionFieldType(xtype_id, True, is_nullable, is_tracking_ref, element_type)
        elif xtype_id == TypeId.MAP:
            key_type = cls.read(buffer, resolver)
            value_type = cls.read(buffer, resolver)
            return MapFieldType(xtype_id, True, is_nullable, is_tracking_ref, key_type, value_type)
        elif xtype_id == TypeId.UNKNOWN:
            return DynamicFieldType(xtype_id, False, is_nullable, is_tracking_ref, user_type_id=user_type_id)
        else:
            # For primitive types, determine if they are monomorphic based on the type
            is_monomorphic = not is_polymorphic_type(xtype_id)
            return FieldType(
                xtype_id,
                is_monomorphic,
                is_nullable,
                is_tracking_ref,
                user_type_id=user_type_id,
            )

    def create_serializer(self, resolver, type_, for_skip: bool = False):
        # Handle list wrapper
        if isinstance(type_, list):
            type_ = type_[0]
        if self.type_id in _ARRAY_TYPE_IDS:
            array_meta = type_ if isinstance(type_, ArrayMeta) else None
            if array_meta is None and type_ is not None:
                from pyfory.type_util import unwrap_array

                array_meta = unwrap_array(type_)
            if array_meta is not None:
                from pyfory.struct import StructFieldSerializerVisitor

                return StructFieldSerializerVisitor(resolver).visit_array(
                    "<array>",
                    array_meta.element_type,
                    array_meta.carrier,
                )
        if is_union_type(self.type_id):
            if type_ is None:
                return None
            try:
                return resolver.get_type_info(cls=type_).serializer
            except Exception:
                return None
        # Types that need to be handled dynamically during deserialization
        # For these types, we don't know the concrete type at compile time
        if self.type_id in (
            TypeId.EXT,
            TypeId.TYPED_EXT,
            TypeId.NAMED_EXT,
            TypeId.STRUCT,
            TypeId.TYPED_STRUCT,
            TypeId.NAMED_STRUCT,
            TypeId.COMPATIBLE_STRUCT,
            TypeId.UNKNOWN,
        ):
            if type_ is None:
                return None
            target_info = resolver.resolve_field_target_type_info(type_)
            return None if target_info is None else target_info.serializer
        if is_enum_type(self.type_id):
            try:
                if isinstance(type_, type) and issubclass(type_, enum.Enum):
                    return resolver.get_type_info(cls=type_).serializer
            except Exception:
                pass
            from pyfory.serializer import NonExistEnumSerializer

            return NonExistEnumSerializer(resolver)
        typeinfo = resolver.get_type_info_by_id(self.type_id)
        return typeinfo.serializer

    def __repr__(self):
        return (
            f"FieldType(type_id={self.type_id}, user_type_id={self.user_type_id}, "
            f"is_monomorphic={self.is_monomorphic}, is_nullable={self.is_nullable}, "
            f"is_tracking_ref={self.is_tracking_ref})"
        )


_COMPATIBLE_MAP_CHILD_TYPES = frozenset((TypeId.COMPATIBLE_STRUCT,))


class CollectionFieldType(FieldType):
    def __init__(
        self,
        type_id: int,
        is_monomorphic: bool,
        is_nullable: bool,
        is_tracking_ref: bool,
        element_type: FieldType,
    ):
        super().__init__(type_id, is_monomorphic, is_nullable, is_tracking_ref)
        self.element_type = element_type

    def create_serializer(self, resolver, type_, for_skip: bool = False):
        from pyfory.serializer import ListSerializer, SetSerializer, TupleSerializer

        declared_root_type = type_
        elem_type = None
        if isinstance(type_, list):
            declared_root_type = type_[0]
        if isinstance(declared_root_type, tuple):
            if declared_root_type:
                declared_root_type, *extra = declared_root_type
                elem_type = extra[0] if extra else None
        elif type_ and not isinstance(type_, ArrayMeta) and len(type_) >= 2:
            elem_type = type_[1]
        elem_serializer = self.element_type.create_serializer(resolver, elem_type, for_skip=for_skip)
        elem_type_info = None
        if for_skip and elem_serializer is None:
            from pyfory.struct import UnknownStruct

            elem_type_info = resolver.get_type_info(UnknownStruct, create=False)
        elif elem_type is not None:
            unwrapped_elem = elem_type[0] if isinstance(elem_type, list) else elem_type
            elem_type_info = resolver.resolve_field_target_type_info(unwrapped_elem)
        elem_override = getattr(self.element_type, "tracking_ref_override", None)
        if self.type_id == TypeId.LIST:
            if declared_root_type in (tuple, typing.Tuple):
                return TupleSerializer(resolver, tuple, elem_serializer, elem_override, elem_type_info=elem_type_info)
            if declared_root_type in (abc.Sequence, abc.MutableSequence):
                from pyfory.collection import SequenceSerializer

                return SequenceSerializer(resolver, list, elem_serializer, elem_override, elem_type_info=elem_type_info)
            return ListSerializer(resolver, list, elem_serializer, elem_override, elem_type_info=elem_type_info)
        elif self.type_id == TypeId.SET:
            if declared_root_type in (abc.Set, abc.MutableSet):
                from pyfory.collection import SetCollectionSerializer

                return SetCollectionSerializer(resolver, set, elem_serializer, elem_override, elem_type_info=elem_type_info)
            return SetSerializer(resolver, set, elem_serializer, elem_override, elem_type_info=elem_type_info)
        else:
            raise ValueError(f"Unknown collection type: {self.type_id}")


class MapFieldType(FieldType):
    def __init__(
        self,
        type_id: int,
        is_monomorphic: bool,
        is_nullable: bool,
        is_tracking_ref: bool,
        key_type: FieldType,
        value_type: FieldType,
    ):
        super().__init__(type_id, is_monomorphic, is_nullable, is_tracking_ref)
        self.key_type = key_type
        self.value_type = value_type

    def create_serializer(self, resolver, type_, for_skip: bool = False):
        key_type, value_type = None, None
        if type_ and len(type_) >= 2:
            key_type = type_[1]
        if type_ and len(type_) >= 3:
            value_type = type_[2]
        key_serializer = self.key_type.create_serializer(resolver, key_type, for_skip=for_skip)
        value_serializer = self.value_type.create_serializer(resolver, value_type, for_skip=for_skip)
        key_type_info = None
        value_type_info = None
        if for_skip:
            from pyfory.struct import UnknownStruct

            skip_info = resolver.get_type_info(UnknownStruct, create=False)
            if key_serializer is None:
                key_type_info = skip_info
            if value_serializer is None:
                value_type_info = skip_info
        else:
            if key_type is not None:
                unwrapped_key = key_type[0] if isinstance(key_type, list) else key_type
                key_type_info = resolver.resolve_field_target_type_info(unwrapped_key)
            if value_type is not None:
                unwrapped_val = value_type[0] if isinstance(value_type, list) else value_type
                value_type_info = resolver.resolve_field_target_type_info(unwrapped_val)
        # The outer TypeDef records only the nested user-type kind, not its
        # schema version. Compatible map chunks must therefore carry child
        # TypeInfo so the reader selects the matching remote schema codec.
        key_write_type_info = resolver.compatible and self.key_type.type_id in _COMPATIBLE_MAP_CHILD_TYPES
        value_write_type_info = resolver.compatible and self.value_type.type_id in _COMPATIBLE_MAP_CHILD_TYPES
        key_override = getattr(self.key_type, "tracking_ref_override", None)
        value_override = getattr(self.value_type, "tracking_ref_override", None)
        from pyfory.serializer import MapSerializer

        if type_ and type_[0] in (abc.Mapping, abc.MutableMapping):
            from pyfory.collection import MappingSerializer

            MapSerializer = MappingSerializer
        return MapSerializer(
            resolver,
            dict,
            key_serializer,
            value_serializer,
            key_override,
            value_override,
            key_write_type_info,
            value_write_type_info,
            key_type_info=key_type_info,
            value_type_info=value_type_info,
        )

    def __repr__(self):
        return (
            f"MapFieldType(type_id={self.type_id}, is_monomorphic={self.is_monomorphic}, is_nullable={self.is_nullable}, "
            f"is_tracking_ref={self.is_tracking_ref}, key_type={self.key_type}, value_type={self.value_type})"
        )


class DynamicFieldType(FieldType):
    def __init__(
        self,
        type_id: int,
        is_monomorphic: bool,
        is_nullable: bool,
        is_tracking_ref: bool,
        user_type_id: int = NO_USER_TYPE_ID,
    ):
        super().__init__(
            type_id,
            is_monomorphic,
            is_nullable,
            is_tracking_ref,
            user_type_id=user_type_id,
        )

    def create_serializer(self, resolver, type_, for_skip: bool = False):
        # For dynamic field types (UNKNOWN, STRUCT, etc.), default to None so
        # type info is written/read at runtime for cross-language compatibility.
        # Exception: union fields are declared, so we should use the union serializer
        # to write/read the union payload correctly.
        if isinstance(type_, list):
            type_ = type_[0]
        assert not is_union_type(self.type_id), (
            "Union fields don't write field type info, \
            they are not dynamic field types"
        )
        if self.type_id != TypeId.UNKNOWN:
            return FieldType.create_serializer(self, resolver, type_, for_skip=for_skip)
        return None

    def __repr__(self):
        return f"DynamicFieldType(type_id={self.type_id}, is_monomorphic={self.is_monomorphic}, is_nullable={self.is_nullable}, is_tracking_ref={self.is_tracking_ref})"


_ARRAY_TYPE_IDS = frozenset(
    (
        TypeId.BOOL_ARRAY,
        TypeId.INT8_ARRAY,
        TypeId.INT16_ARRAY,
        TypeId.INT32_ARRAY,
        TypeId.INT64_ARRAY,
        TypeId.UINT8_ARRAY,
        TypeId.UINT16_ARRAY,
        TypeId.UINT32_ARRAY,
        TypeId.UINT64_ARRAY,
        TypeId.FLOAT16_ARRAY,
        TypeId.BFLOAT16_ARRAY,
        TypeId.FLOAT32_ARRAY,
        TypeId.FLOAT64_ARRAY,
    )
)

_ARRAY_ELEMENT_TYPE_IDS = {
    TypeId.BOOL_ARRAY: TypeId.BOOL,
    TypeId.INT8_ARRAY: TypeId.INT8,
    TypeId.INT16_ARRAY: TypeId.INT16,
    TypeId.INT32_ARRAY: TypeId.INT32,
    TypeId.INT64_ARRAY: TypeId.INT64,
    TypeId.UINT8_ARRAY: TypeId.UINT8,
    TypeId.UINT16_ARRAY: TypeId.UINT16,
    TypeId.UINT32_ARRAY: TypeId.UINT32,
    TypeId.UINT64_ARRAY: TypeId.UINT64,
    TypeId.FLOAT16_ARRAY: TypeId.FLOAT16,
    TypeId.BFLOAT16_ARRAY: TypeId.BFLOAT16,
    TypeId.FLOAT32_ARRAY: TypeId.FLOAT32,
    TypeId.FLOAT64_ARRAY: TypeId.FLOAT64,
}


def _list_array_element_type_matches(list_field_type: FieldType, array_field_type: FieldType, *, require_unframed_element: bool) -> bool:
    array_element_type_id = _ARRAY_ELEMENT_TYPE_IDS.get(array_field_type.type_id)
    if array_element_type_id is None:
        return False
    if list_field_type.is_nullable or list_field_type.is_tracking_ref or array_field_type.is_nullable or array_field_type.is_tracking_ref:
        return False
    element_type = list_field_type.element_type
    if element_type is None:
        return False
    # Nullable element schema is allowed for list<T?> -> array<T>; actual null
    # payload elements fail in the dense-array reader. Ref-tracked element
    # framing is rejected here because this path stays primitive-only.
    if require_unframed_element and element_type.is_tracking_ref:
        return False
    return list_field_type.type_id == TypeId.LIST and _list_element_type_matches_array_element(element_type.type_id, array_element_type_id)


def _list_element_type_matches_array_element(list_element_type_id: TypeId, array_element_type_id: TypeId) -> bool:
    if list_element_type_id == array_element_type_id:
        return True
    list_domain = _INT_TYPE_DOMAINS.get(list_element_type_id)
    return list_domain is not None and list_domain == _INT_TYPE_DOMAINS.get(array_element_type_id)


def _is_root_list_array_pair(remote_field_type: FieldType, local_field_type: FieldType) -> bool:
    if local_field_type is None:
        return False
    if remote_field_type.type_id == TypeId.LIST and local_field_type.type_id in _ARRAY_TYPE_IDS:
        return _list_array_element_type_matches(remote_field_type, local_field_type, require_unframed_element=True)
    if local_field_type.type_id == TypeId.LIST and remote_field_type.type_id in _ARRAY_TYPE_IDS:
        return _list_array_element_type_matches(local_field_type, remote_field_type, require_unframed_element=False)
    return False


def _is_root_list_array_shape_pair(remote_field_type: FieldType, local_field_type: FieldType) -> bool:
    if local_field_type is None:
        return False
    return (
        remote_field_type.type_id == TypeId.LIST
        and local_field_type.type_id in _ARRAY_TYPE_IDS
        or local_field_type.type_id == TypeId.LIST
        and remote_field_type.type_id in _ARRAY_TYPE_IDS
    )


def _remote_list_to_local_array_allowed(remote_field_type: FieldType, local_field_type: FieldType) -> bool:
    return (
        remote_field_type.type_id == TypeId.LIST
        and local_field_type.type_id in _ARRAY_TYPE_IDS
        and _list_array_element_type_matches(remote_field_type, local_field_type, require_unframed_element=True)
    )


def _isomorphic_field_type_match(remote_field_type: FieldType, local_field_type: FieldType) -> bool:
    if (
        remote_field_type.is_nullable != local_field_type.is_nullable
        or remote_field_type.is_tracking_ref != local_field_type.is_tracking_ref
        or remote_field_type.type_id != local_field_type.type_id
    ):
        return False
    remote_type_id = remote_field_type.type_id
    if remote_type_id in (TypeId.LIST, TypeId.SET):
        return _isomorphic_field_type_match(
            remote_field_type.element_type,
            local_field_type.element_type,
        )
    if remote_type_id == TypeId.MAP:
        return _isomorphic_field_type_match(remote_field_type.key_type, local_field_type.key_type) and _isomorphic_field_type_match(
            remote_field_type.value_type, local_field_type.value_type
        )
    return True


def _exact_field_type_match(remote_field_type: FieldType, local_field_type: FieldType) -> bool:
    if (
        remote_field_type.is_nullable != local_field_type.is_nullable
        or remote_field_type.is_tracking_ref != local_field_type.is_tracking_ref
        or _normalize_user_type_id(remote_field_type.type_id) != _normalize_user_type_id(local_field_type.type_id)
    ):
        return False
    remote_type_id = remote_field_type.type_id
    local_type_id = local_field_type.type_id
    if remote_type_id in (TypeId.LIST, TypeId.SET):
        return local_type_id == remote_type_id and _exact_field_type_match(
            remote_field_type.element_type,
            local_field_type.element_type,
        )
    if remote_type_id == TypeId.MAP:
        return (
            local_type_id == TypeId.MAP
            and _exact_field_type_match(remote_field_type.key_type, local_field_type.key_type)
            and _exact_field_type_match(remote_field_type.value_type, local_field_type.value_type)
        )
    return True


def _compatible_field_type_match(remote_field_type: FieldType, local_field_type: FieldType, top_level: bool = True) -> bool:
    if local_field_type is None:
        return False
    remote_type_id = remote_field_type.type_id
    local_type_id = local_field_type.type_id
    if top_level and _is_bytes_uint8_array_pair(remote_type_id, local_type_id):
        return True
    if top_level and _is_root_list_array_pair(remote_field_type, local_field_type):
        return True
    if remote_type_id in _COMPATIBLE_SCALAR_TYPE_IDS or local_type_id in _COMPATIBLE_SCALAR_TYPE_IDS:
        return remote_type_id == local_type_id
    if _normalize_user_type_id(remote_type_id) != _normalize_user_type_id(local_type_id):
        return False
    if remote_type_id in (TypeId.LIST, TypeId.SET):
        return _compatible_field_type_match(
            remote_field_type.element_type,
            local_field_type.element_type,
            False,
        )
    if remote_type_id == TypeId.MAP:
        return _compatible_field_type_match(
            remote_field_type.key_type,
            local_field_type.key_type,
            False,
        ) and _compatible_field_type_match(
            remote_field_type.value_type,
            local_field_type.value_type,
            False,
        )
    return True


def _payload_shape_matches(remote_field_type: FieldType, local_field_type: FieldType, top_level: bool = True) -> bool:
    return _compatible_field_type_match(remote_field_type, local_field_type, top_level)


def _payload_shape_needs_local_carrier(remote_field_type: FieldType, local_field_type: FieldType, top_level: bool = True) -> bool:
    remote_type_id = remote_field_type.type_id
    local_type_id = local_field_type.type_id
    if top_level and _is_bytes_uint8_array_pair(remote_type_id, local_type_id):
        return True
    if top_level and _is_root_list_array_pair(remote_field_type, local_field_type):
        return True
    if remote_type_id != local_type_id:
        return False
    if remote_type_id in _ARRAY_TYPE_IDS:
        return True
    if remote_type_id in (TypeId.LIST, TypeId.SET):
        return _payload_shape_needs_local_carrier(remote_field_type.element_type, local_field_type.element_type, False)
    if remote_type_id == TypeId.MAP:
        return _payload_shape_needs_local_carrier(
            remote_field_type.key_type,
            local_field_type.key_type,
            False,
        ) or _payload_shape_needs_local_carrier(remote_field_type.value_type, local_field_type.value_type, False)
    return False


def _create_local_typehint_serializer(resolver, field_name, type_hint):
    from pyfory.struct import StructFieldSerializerVisitor
    from pyfory.type_util import infer_field, unwrap_optional

    unwrapped_type, _ = unwrap_optional(type_hint, field_nullable=resolver.field_nullable)
    return infer_field(field_name, unwrapped_type, StructFieldSerializerVisitor(resolver))


def _can_direct_read_integer_scalar(remote_field_type: FieldType, local_field_type: FieldType) -> bool:
    if remote_field_type.is_nullable or local_field_type.is_nullable:
        return False
    if remote_field_type.is_tracking_ref or local_field_type.is_tracking_ref:
        return False
    remote_domain = _INT_TYPE_DOMAINS.get(remote_field_type.type_id)
    local_domain = _INT_TYPE_DOMAINS.get(local_field_type.type_id)
    if remote_domain is None or local_domain is None:
        return False
    remote_signed, remote_bits = remote_domain
    local_signed, local_bits = local_domain
    return remote_signed == local_signed and remote_bits <= local_bits


def _create_compatible_field_serializer(
    resolver,
    field_name,
    type_hint,
    remote_field_type: FieldType,
    local_field_type: typing.Optional[FieldType],
    local_declared_type,
    for_skip: bool = False,
):
    if _is_root_list_array_shape_pair(remote_field_type, local_field_type) and not _is_root_list_array_pair(
        remote_field_type,
        local_field_type,
    ):
        from pyfory.error import TypeNotCompatibleError

        raise TypeNotCompatibleError(f"Field {field_name!r} has unsupported list/array schema mismatch")

    if _is_root_list_array_pair(remote_field_type, local_field_type):
        from pyfory.converter import (
            CompatibleArrayToListFieldSerializer,
            CompatibleListToArrayFieldSerializer,
        )
        from pyfory.serializer import (
            ForyArrayFieldSerializer,
            fory_array_wrapper_type,
        )

        if remote_field_type.type_id == TypeId.LIST:
            if not _remote_list_to_local_array_allowed(remote_field_type, local_field_type):
                return remote_field_type.create_serializer(resolver, local_declared_type, for_skip=for_skip)
            target_serializer = _create_local_typehint_serializer(resolver, field_name, type_hint)
            if target_serializer is None:
                wrapper_type = fory_array_wrapper_type(local_field_type.type_id)
                target_serializer = ForyArrayFieldSerializer(
                    resolver,
                    wrapper_type,
                    local_field_type.type_id,
                    field_name,
                )
            elem_serializer = remote_field_type.element_type.create_serializer(resolver, None, for_skip=for_skip)
            return CompatibleListToArrayFieldSerializer(
                resolver,
                target_serializer,
                elem_serializer,
                remote_field_type.element_type.type_id,
                field_name,
            )

        remote_wrapper_type = fory_array_wrapper_type(remote_field_type.type_id)
        remote_serializer = ForyArrayFieldSerializer(
            resolver,
            remote_wrapper_type,
            remote_field_type.type_id,
            field_name,
        )
        elem_serializer = local_field_type.element_type.create_serializer(resolver, None)
        return CompatibleArrayToListFieldSerializer(resolver, remote_serializer, elem_serializer)

    if _payload_shape_matches(remote_field_type, local_field_type) and _payload_shape_needs_local_carrier(remote_field_type, local_field_type):
        serializer = _create_local_typehint_serializer(resolver, field_name, type_hint)
        if serializer is not None:
            return serializer
    if local_field_type is not None:
        from pyfory.converter import CompatibleScalarFieldSerializer, supports_compatible_scalar_conversion

        exact_scalar_field_type = (
            remote_field_type.type_id == local_field_type.type_id
            and remote_field_type.is_nullable == local_field_type.is_nullable
            and remote_field_type.is_tracking_ref == local_field_type.is_tracking_ref
        )
        if (
            not remote_field_type.is_tracking_ref
            and not local_field_type.is_tracking_ref
            and not exact_scalar_field_type
            and supports_compatible_scalar_conversion(remote_field_type.type_id, local_field_type.type_id)
        ):
            if _can_direct_read_integer_scalar(remote_field_type, local_field_type):
                return remote_field_type.create_serializer(resolver, local_declared_type, for_skip=for_skip)
            remote_serializer = remote_field_type.create_serializer(resolver, local_declared_type, for_skip=for_skip)
            return CompatibleScalarFieldSerializer(
                resolver,
                remote_serializer,
                remote_field_type.type_id,
                local_field_type.type_id,
                field_name,
            )
    return remote_field_type.create_serializer(resolver, local_declared_type, for_skip=for_skip)


_SIGNED_INT8_TYPE_IDS = frozenset((TypeId.INT8,))
_SIGNED_INT16_TYPE_IDS = frozenset((TypeId.INT16,))
_SIGNED_INT32_TYPE_IDS = frozenset((TypeId.INT32, TypeId.VARINT32))
_SIGNED_INT64_TYPE_IDS = frozenset((TypeId.INT64, TypeId.VARINT64, TypeId.TAGGED_INT64))
_UNSIGNED_INT8_TYPE_IDS = frozenset((TypeId.UINT8,))
_UNSIGNED_INT16_TYPE_IDS = frozenset((TypeId.UINT16,))
_UNSIGNED_INT32_TYPE_IDS = frozenset((TypeId.UINT32, TypeId.VAR_UINT32))
_UNSIGNED_INT64_TYPE_IDS = frozenset((TypeId.UINT64, TypeId.VAR_UINT64, TypeId.TAGGED_UINT64))
_INT_TYPE_DOMAINS = {type_id: (True, 32) for type_id in _SIGNED_INT32_TYPE_IDS}
_INT_TYPE_DOMAINS.update({type_id: (True, 8) for type_id in _SIGNED_INT8_TYPE_IDS})
_INT_TYPE_DOMAINS.update({type_id: (True, 16) for type_id in _SIGNED_INT16_TYPE_IDS})
_INT_TYPE_DOMAINS.update({type_id: (True, 64) for type_id in _SIGNED_INT64_TYPE_IDS})
_INT_TYPE_DOMAINS.update({type_id: (False, 8) for type_id in _UNSIGNED_INT8_TYPE_IDS})
_INT_TYPE_DOMAINS.update({type_id: (False, 16) for type_id in _UNSIGNED_INT16_TYPE_IDS})
_INT_TYPE_DOMAINS.update({type_id: (False, 32) for type_id in _UNSIGNED_INT32_TYPE_IDS})
_INT_TYPE_DOMAINS.update({type_id: (False, 64) for type_id in _UNSIGNED_INT64_TYPE_IDS})
_COMPATIBLE_SCALAR_TYPE_IDS = frozenset(
    (TypeId.BOOL, TypeId.STRING, TypeId.FLOAT16, TypeId.BFLOAT16, TypeId.FLOAT32, TypeId.FLOAT64, TypeId.DECIMAL)
) | frozenset(_INT_TYPE_DOMAINS)
_INT_RANGES = {
    (True, 8): (-(1 << 7), (1 << 7) - 1),
    (True, 16): (-(1 << 15), (1 << 15) - 1),
    (True, 32): (-(1 << 31), (1 << 31) - 1),
    (True, 64): (-(1 << 63), (1 << 63) - 1),
    (False, 8): (0, (1 << 8) - 1),
    (False, 16): (0, (1 << 16) - 1),
    (False, 32): (0, (1 << 32) - 1),
    (False, 64): (0, (1 << 64) - 1),
}


def _requires_nullable_validation(remote_field_type: FieldType, local_field_type: FieldType) -> bool:
    return remote_field_type.is_nullable and not local_field_type.is_nullable


def _is_bytes_uint8_array_pair(remote_type_id: int, local_type_id: int) -> bool:
    return (remote_type_id == TypeId.BINARY and local_type_id == TypeId.UINT8_ARRAY) or (
        remote_type_id == TypeId.UINT8_ARRAY and local_type_id == TypeId.BINARY
    )


def _field_type_assignment(remote_field_type: FieldType, local_field_type: FieldType, top_level: bool = True) -> typing.Tuple[bool, bool]:
    if local_field_type is None:
        return False, False
    needs_validation = _requires_nullable_validation(remote_field_type, local_field_type)
    remote_type_id = remote_field_type.type_id
    local_type_id = local_field_type.type_id
    if top_level and local_type_id == TypeId.UNKNOWN:
        return True, needs_validation
    if top_level and remote_type_id == TypeId.UNKNOWN:
        return True, True
    if top_level and _is_root_list_array_pair(remote_field_type, local_field_type):
        return True, True
    if top_level and _is_bytes_uint8_array_pair(remote_type_id, local_type_id):
        return True, True
    if top_level:
        from pyfory.converter import supports_compatible_scalar_conversion

        scalar_pair = _is_compatible_scalar_type_id(remote_type_id) and _is_compatible_scalar_type_id(local_type_id)
        if scalar_pair:
            if remote_field_type.is_tracking_ref != local_field_type.is_tracking_ref:
                return False, False
            if (remote_field_type.is_tracking_ref or local_field_type.is_tracking_ref) and (
                remote_type_id != local_type_id or remote_field_type.is_nullable != local_field_type.is_nullable
            ):
                return False, False
            if (
                not remote_field_type.is_tracking_ref
                and remote_type_id == local_type_id
                and remote_field_type.is_nullable != local_field_type.is_nullable
            ):
                return True, needs_validation
        if (
            not remote_field_type.is_tracking_ref
            and not local_field_type.is_tracking_ref
            and supports_compatible_scalar_conversion(remote_type_id, local_type_id)
        ):
            return True, needs_validation
    return _compatible_field_type_match(remote_field_type, local_field_type), needs_validation


def _is_compatible_scalar_type_id(type_id: TypeId) -> bool:
    return type_id in _COMPATIBLE_SCALAR_TYPE_IDS


def plan_field_assignment(
    remote_field_type: FieldType, local_field_type: typing.Optional[FieldType]
) -> typing.Tuple[bool, typing.Optional[FieldType]]:
    assignable, needs_validation = _field_type_assignment(remote_field_type, local_field_type)
    if not assignable:
        return False, None
    return True, local_field_type if needs_validation else None


def _validate_int_value(value, type_id: int) -> bool:
    domain = _INT_TYPE_DOMAINS.get(type_id)
    if domain is None:
        return True
    if type(value) is not int:
        return False
    min_value, max_value = _INT_RANGES[domain]
    return min_value <= value <= max_value


def _numpy_uint8_type():
    try:
        import numpy as np

        return np, np.ndarray, np.dtype(np.uint8)
    except ImportError:
        return None, None, None


def _is_bytes_like(value) -> bool:
    return isinstance(value, (bytes, bytearray, memoryview))


def _is_fory_uint8_array(value) -> bool:
    try:
        from pyfory import serialization

        return type(value) is serialization.UInt8Array
    except AttributeError:
        return False


def _is_uint8_array_like(value) -> bool:
    if _is_fory_uint8_array(value):
        return True
    if isinstance(value, array.array):
        return value.typecode == "B"
    np, ndarray, uint8_dtype = _numpy_uint8_type()
    return np is not None and isinstance(value, ndarray) and value.ndim == 1 and value.dtype == uint8_dtype


def _bytes_from_uint8_value(value) -> bytes:
    if isinstance(value, bytes):
        return value
    if isinstance(value, bytearray):
        return bytes(value)
    if isinstance(value, memoryview):
        return value.tobytes()
    if _is_fory_uint8_array(value):
        return bytes(value)
    if isinstance(value, array.array) and value.typecode == "B":
        return value.tobytes()
    if _is_uint8_array_like(value):
        return value.tobytes()
    raise TypeError(f"Expected bytes or array<uint8> compatible value, got {type(value)!r}")


def _uint8_array_from_bytes(value):
    data = _bytes_from_uint8_value(value)
    from pyfory import serialization

    return serialization.UInt8Array(data)


def is_value_assignable(value, local_field_type: FieldType) -> bool:
    if value is None:
        return local_field_type.is_nullable
    type_id = local_field_type.type_id
    if type_id == TypeId.UNKNOWN:
        return True
    if type_id in (TypeId.LIST, TypeId.SET, TypeId.MAP):
        return _is_value_assignable(value, local_field_type, {})
    if type_id in _INT_TYPE_DOMAINS:
        return _validate_int_value(value, type_id)
    if type_id in (TypeId.BINARY, TypeId.UINT8_ARRAY):
        return _is_bytes_like(value) or _is_uint8_array_like(value)
    if type_id == TypeId.BOOL:
        return type(value) is bool
    if type_id in (TypeId.FLOAT32, TypeId.FLOAT64):
        return type(value) is float
    if type_id == TypeId.STRING:
        return type(value) is str
    return True


def _is_value_assignable(value, local_field_type: FieldType, completed) -> bool:
    # Keep the memo completed-only so cycles retain normal Python recursion failure.
    key = (id(value), id(local_field_type))
    result = completed.get(key)
    if result is not None:
        return result
    type_id = local_field_type.type_id
    if value is None:
        result = local_field_type.is_nullable
    elif type_id == TypeId.UNKNOWN:
        result = True
    elif type_id in (TypeId.LIST, TypeId.SET):
        if not isinstance(value, (list, tuple, set)):
            result = False
        else:
            result = all(_is_value_assignable(element, local_field_type.element_type, completed) for element in value)
    elif type_id == TypeId.MAP:
        if not isinstance(value, dict):
            result = False
        else:
            result = all(
                _is_value_assignable(key, local_field_type.key_type, completed)
                and _is_value_assignable(map_value, local_field_type.value_type, completed)
                for key, map_value in value.items()
            )
    else:
        result = is_value_assignable(value, local_field_type)
    completed[key] = result
    return result


def coerce_assignable_value(value, local_field_type: FieldType):
    if value is None:
        return None
    type_id = local_field_type.type_id
    if type_id == TypeId.BINARY:
        return _bytes_from_uint8_value(value)
    if type_id == TypeId.UINT8_ARRAY and _is_bytes_like(value):
        return _uint8_array_from_bytes(value)
    if type_id in (TypeId.LIST, TypeId.SET, TypeId.MAP):
        return _coerce_assignable_value(value, local_field_type, {})
    return value


def _coerce_assignable_value(value, local_field_type: FieldType, completed):
    # Keep the memo completed-only so cycles retain normal Python recursion failure.
    key = (id(value), id(local_field_type))
    try:
        return completed[key]
    except KeyError:
        pass
    if value is None:
        result = None
        completed[key] = result
        return result
    type_id = local_field_type.type_id
    if type_id == TypeId.LIST:
        # Compatible readers already budget and publish builtin container owners.
        # Preserve them below; allocate replacements only for mismatched carriers.
        if type(value) is list:
            for index, element in enumerate(value):
                converted = _coerce_assignable_value(element, local_field_type.element_type, completed)
                if converted is not element:
                    value[index] = converted
            result = value
        else:
            result = [_coerce_assignable_value(element, local_field_type.element_type, completed) for element in value]
    elif type_id == TypeId.SET:
        if type(value) is set:
            changes = None
            for element in value:
                converted = _coerce_assignable_value(element, local_field_type.element_type, completed)
                if converted is not element:
                    if changes is None:
                        changes = []
                    changes.append((element, converted))
            if changes is not None:
                for element, _ in changes:
                    value.remove(element)
                for _, converted in changes:
                    value.add(converted)
            result = value
        else:
            result = {_coerce_assignable_value(element, local_field_type.element_type, completed) for element in value}
    elif type_id == TypeId.MAP:
        if type(value) is dict:
            rebuild = False
            for map_key, map_value in value.items():
                converted_key = _coerce_assignable_value(map_key, local_field_type.key_type, completed)
                converted_value = _coerce_assignable_value(map_value, local_field_type.value_type, completed)
                if converted_key is not map_key or converted_value is not map_value:
                    rebuild = True
                    break
            if rebuild:
                items = list(value.items())
                value.clear()
                for map_key, map_value in items:
                    converted_key = _coerce_assignable_value(map_key, local_field_type.key_type, completed)
                    converted_value = _coerce_assignable_value(map_value, local_field_type.value_type, completed)
                    value[converted_key] = converted_value
            result = value
        else:
            result = {
                _coerce_assignable_value(map_key, local_field_type.key_type, completed): _coerce_assignable_value(
                    map_value, local_field_type.value_type, completed
                )
                for map_key, map_value in value.items()
            }
    else:
        result = coerce_assignable_value(value, local_field_type)
    completed[key] = result
    return result


def build_field_infos(type_resolver, cls, type_hints_override=None):
    """Build field information for the class.

    Extracts field metadata from pyfory.field() if present, including tag_id,
    nullable, and ref settings.
    """
    from pyfory.struct import _sort_fields, StructTypeIdVisitor, get_field_names
    from pyfory.type_util import unwrap_optional
    from pyfory.field import extract_field_meta
    import dataclasses

    from pyfory.type_util import get_type_hints

    type_hints = type_hints_override if type_hints_override is not None else get_type_hints(cls)
    field_names = get_field_names(cls, type_hints=type_hints)

    # Extract field metadata from dataclass fields if available
    field_metas = {}
    if dataclasses.is_dataclass(cls):
        for dc_field in dataclasses.fields(cls):
            meta = extract_field_meta(dc_field)
            if meta is not None:
                field_metas[dc_field.name] = meta

    field_infos = []
    nullable_map = {}
    visitor = StructTypeIdVisitor(type_resolver, cls)
    field_nullable = type_resolver.field_nullable
    global_ref_tracking = type_resolver.track_ref

    for field_name in field_names:
        field_type_hint = type_hints.get(field_name, typing.Any)
        unwrapped_type, is_optional = unwrap_optional(field_type_hint, field_nullable=field_nullable)

        # Get field metadata if available
        fory_meta = field_metas.get(field_name)
        if fory_meta is not None and fory_meta.ignore:
            # Skip ignored fields
            continue

        # Determine nullable: Optional[T] stays nullable even when field metadata
        # exists only to carry a tag id or default.
        if fory_meta is not None:
            is_nullable = fory_meta.nullable or is_optional or field_nullable
        else:
            # Default behavior: Optional[T] fields are nullable. Global field_nullable
            # can force nullable for all fields.
            is_nullable = is_optional or field_nullable

        # Determine ref tracking: field.ref AND global track_ref
        if fory_meta is not None:
            is_tracking_ref = fory_meta.ref and global_ref_tracking
        else:
            # By default, field-level ref tracking is off unless explicitly annotated.
            is_tracking_ref = False

        # Get tag_id from metadata (-1 if not specified)
        tag_id = fory_meta.id if fory_meta is not None else -1

        nullable_map[field_name] = is_nullable
        field_type = build_field_type_with_ref(
            type_resolver,
            field_name,
            unwrapped_type,
            visitor,
            is_nullable,
            is_tracking_ref,
        )
        field_info = FieldInfo(field_name, field_type, cls.__name__, tag_id)
        field_infos.append(field_info)

    field_types = infer_field_types(cls, field_nullable=field_nullable, type_hints_override=type_hints_override)
    serializers = [field_info.field_type.create_serializer(type_resolver, field_types.get(field_info.name, None)) for field_info in field_infos]

    # Get just the field names for sorting
    current_field_names = [fi.name for fi in field_infos]
    sorted_field_names, serializers = _sort_fields(
        type_resolver,
        current_field_names,
        serializers,
        nullable_map,
        field_infos,
    )
    field_infos_map = {field_info.name: field_info for field_info in field_infos}
    new_field_infos = []
    for field_name in sorted_field_names:
        field_info = field_infos_map[field_name]
        new_field_infos.append(field_info)
    return new_field_infos


def build_field_type_with_ref(
    type_resolver,
    field_name: str,
    type_hint,
    visitor,
    is_nullable=False,
    is_tracking_ref=True,
):
    """Build field type from type hint with explicit ref tracking control."""
    type_ids = infer_field(field_name, type_hint, visitor)
    try:
        return build_field_type_from_type_ids_with_ref(
            type_resolver,
            field_name,
            type_ids,
            visitor,
            is_nullable,
            is_tracking_ref,
            type_hint=type_hint,
        )
    except Exception as e:
        raise TypeError(f"Error building field type for field: {field_name} with type hint: {type_hint} in class: {visitor.cls}") from e


def build_field_type_from_type_ids_with_ref(
    type_resolver,
    field_name: str,
    type_ids,
    visitor,
    is_nullable=False,
    is_tracking_ref=True,
    type_hint=None,
):
    """Build field type from type IDs with explicit ref tracking control."""
    from pyfory.type_util import unwrap_ref
    from pyfory.type_util import unwrap_optional

    type_id = type_ids[0]
    if type_id is None:
        type_id = TypeId.UNKNOWN
    # Fory 2.0 FieldType strips registration identity (TYPED_*/NAMED_* -> base)
    # while preserving COMPATIBLE_STRUCT vs STRUCT so registered/unregistered
    # TypeDefs produce identical field descriptors and schema hashes.
    type_id = strip_user_type_identity(type_id)
    assert type_id >= 0, f"Unknown type: {type_id} for field: {field_name}"
    morphic = not is_polymorphic_type(type_id)
    if type_id in [TypeId.SET, TypeId.LIST]:
        elem_hint = None
        elem_nullable = False
        elem_ref_override = None
        if type_hint is not None:
            origin = typing.get_origin(type_hint) if hasattr(typing, "get_origin") else getattr(type_hint, "__origin__", None)
            if origin in _SEQUENCE_TYPES + _SET_TYPES:
                args = typing.get_args(type_hint) if hasattr(typing, "get_args") else getattr(type_hint, "__args__", ())
                if args:
                    elem_hint, elem_ref_override = unwrap_ref(args[0])
                    elem_hint, elem_nullable = unwrap_optional(elem_hint)
            elif origin in (tuple, typing.Tuple):
                tuple_elem_hint = get_homogeneous_tuple_elem_type(type_hint)
                if tuple_elem_hint is not None:
                    elem_hint, elem_ref_override = unwrap_ref(tuple_elem_hint)
                    elem_hint, elem_nullable = unwrap_optional(elem_hint)
        elem_tracking_ref = is_tracking_ref
        if elem_ref_override is not None:
            elem_tracking_ref = elem_ref_override and type_resolver.track_ref
        elem_type = build_field_type_from_type_ids_with_ref(
            type_resolver,
            field_name,
            type_ids[1],
            visitor,
            is_nullable=elem_nullable,
            is_tracking_ref=elem_tracking_ref,
            type_hint=elem_hint,
        )
        if elem_ref_override is not None:
            elem_type.tracking_ref_override = elem_ref_override
        return CollectionFieldType(type_id, morphic, is_nullable, is_tracking_ref, elem_type)
    elif type_id == TypeId.MAP:
        key_hint = None
        value_hint = None
        key_nullable = False
        value_nullable = False
        key_ref_override = None
        value_ref_override = None
        if type_hint is not None:
            origin = typing.get_origin(type_hint) if hasattr(typing, "get_origin") else getattr(type_hint, "__origin__", None)
            if origin in _MAPPING_TYPES:
                args = typing.get_args(type_hint) if hasattr(typing, "get_args") else getattr(type_hint, "__args__", ())
                if len(args) >= 2:
                    key_hint, key_ref_override = unwrap_ref(args[0])
                    key_hint, key_nullable = unwrap_optional(key_hint)
                    value_hint, value_ref_override = unwrap_ref(args[1])
                    value_hint, value_nullable = unwrap_optional(value_hint)
        key_tracking_ref = is_tracking_ref
        if key_ref_override is not None:
            key_tracking_ref = key_ref_override and type_resolver.track_ref
        value_tracking_ref = is_tracking_ref
        if value_ref_override is not None:
            value_tracking_ref = value_ref_override and type_resolver.track_ref
        key_type = build_field_type_from_type_ids_with_ref(
            type_resolver,
            field_name,
            type_ids[1],
            visitor,
            is_nullable=key_nullable,
            is_tracking_ref=key_tracking_ref,
            type_hint=key_hint,
        )
        value_type = build_field_type_from_type_ids_with_ref(
            type_resolver,
            field_name,
            type_ids[2],
            visitor,
            is_nullable=value_nullable,
            is_tracking_ref=value_tracking_ref,
            type_hint=value_hint,
        )
        if key_ref_override is not None:
            key_type.tracking_ref_override = key_ref_override
        if value_ref_override is not None:
            value_type.tracking_ref_override = value_ref_override
        return MapFieldType(type_id, morphic, is_nullable, is_tracking_ref, key_type, value_type)
    elif type_id in (
        TypeId.UNKNOWN,
        TypeId.EXT,
        TypeId.STRUCT,
        TypeId.COMPATIBLE_STRUCT,
    ):
        return DynamicFieldType(type_id, False, is_nullable, is_tracking_ref, user_type_id=NO_USER_TYPE_ID)
    else:
        if type_id <= 0 or type_id >= TypeId.BOUND:
            raise TypeError(f"Unknown type: {type_id} for field: {field_name}")
        # union/enum go here too
        return FieldType(type_id, morphic, is_nullable, is_tracking_ref, user_type_id=NO_USER_TYPE_ID)


def build_field_type(type_resolver, field_name: str, type_hint, visitor, is_nullable=False):
    """Build field type from type hint."""
    type_ids = infer_field(field_name, type_hint, visitor)
    try:
        return build_field_type_from_type_ids(
            type_resolver,
            field_name,
            type_ids,
            visitor,
            is_nullable,
            type_hint=type_hint,
        )
    except Exception as e:
        raise TypeError(f"Error building field type for field: {field_name} with type hint: {type_hint} in class: {visitor.cls}") from e


def build_field_type_from_type_ids(type_resolver, field_name: str, type_ids, visitor, is_nullable=False, type_hint=None):
    from pyfory.type_util import unwrap_optional, unwrap_ref

    tracking_ref = type_resolver.track_ref
    type_id = type_ids[0]
    if type_id is None:
        type_id = TypeId.UNKNOWN
    type_id = strip_user_type_identity(type_id)
    assert type_id >= 0, f"Unknown type: {type_id} for field: {field_name}"
    morphic = not is_polymorphic_type(type_id)
    if type_id in [TypeId.SET, TypeId.LIST]:
        elem_hint = None
        elem_nullable = False
        if type_hint is not None:
            origin = typing.get_origin(type_hint) if hasattr(typing, "get_origin") else getattr(type_hint, "__origin__", None)
            if origin in _SEQUENCE_TYPES + _SET_TYPES:
                args = typing.get_args(type_hint) if hasattr(typing, "get_args") else getattr(type_hint, "__args__", ())
                if args:
                    elem_hint, _ = unwrap_ref(args[0])
                    elem_hint, elem_nullable = unwrap_optional(elem_hint)
            elif origin in (tuple, typing.Tuple):
                tuple_elem_hint = get_homogeneous_tuple_elem_type(type_hint)
                if tuple_elem_hint is not None:
                    elem_hint, _ = unwrap_ref(tuple_elem_hint)
                    elem_hint, elem_nullable = unwrap_optional(elem_hint)
        elem_type = build_field_type_from_type_ids(
            type_resolver,
            field_name,
            type_ids[1],
            visitor,
            is_nullable=elem_nullable,
            type_hint=elem_hint,
        )
        return CollectionFieldType(type_id, morphic, is_nullable, tracking_ref, elem_type)
    elif type_id == TypeId.MAP:
        key_hint = None
        value_hint = None
        key_nullable = False
        value_nullable = False
        if type_hint is not None:
            origin = typing.get_origin(type_hint) if hasattr(typing, "get_origin") else getattr(type_hint, "__origin__", None)
            if origin in _MAPPING_TYPES:
                args = typing.get_args(type_hint) if hasattr(typing, "get_args") else getattr(type_hint, "__args__", ())
                if len(args) >= 2:
                    key_hint, _ = unwrap_ref(args[0])
                    key_hint, key_nullable = unwrap_optional(key_hint)
                    value_hint, _ = unwrap_ref(args[1])
                    value_hint, value_nullable = unwrap_optional(value_hint)
        key_type = build_field_type_from_type_ids(
            type_resolver,
            field_name,
            type_ids[1],
            visitor,
            is_nullable=key_nullable,
            type_hint=key_hint,
        )
        value_type = build_field_type_from_type_ids(
            type_resolver,
            field_name,
            type_ids[2],
            visitor,
            is_nullable=value_nullable,
            type_hint=value_hint,
        )
        return MapFieldType(type_id, morphic, is_nullable, tracking_ref, key_type, value_type)
    elif type_id in (
        TypeId.UNKNOWN,
        TypeId.EXT,
        TypeId.STRUCT,
        TypeId.COMPATIBLE_STRUCT,
    ):
        return DynamicFieldType(type_id, False, is_nullable, tracking_ref, user_type_id=NO_USER_TYPE_ID)
    else:
        if type_id <= 0 or type_id >= TypeId.BOUND:
            raise TypeError(f"Unknown type: {type_id} for field: {field_name}")
        return FieldType(type_id, morphic, is_nullable, tracking_ref, user_type_id=NO_USER_TYPE_ID)
