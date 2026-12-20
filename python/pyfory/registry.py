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

import array
import dataclasses
import datetime
import decimal
import enum
import functools
import inspect
import logging
import pickle
import types
import typing
from enum import Enum

from pyfory import ENABLE_FORY_CYTHON_SERIALIZATION
from pyfory.error import TypeUnregisteredError
from pyfory.field import extract_object_meta

from pyfory.serializer import (
    Serializer,
    Numpy1DArraySerializer,
    NDArraySerializer,
    PythonNDArraySerializer,
    PyArraySerializer,
    DynamicPyArraySerializer,
    NoneSerializer,
    BooleanSerializer,
    ByteSerializer,
    Int16Serializer,
    Int32Serializer,
    Int64Serializer,
    FixedInt32Serializer,
    FixedInt64Serializer,
    TaggedInt64Serializer,
    Uint8Serializer,
    Uint16Serializer,
    Uint32Serializer,
    VarUint32Serializer,
    Uint64Serializer,
    VarUint64Serializer,
    TaggedUint64Serializer,
    Float16Serializer,
    Float32Serializer,
    Float64Serializer,
    BFloat16Serializer,
    StringSerializer,
    DecimalSerializer,
    DateSerializer,
    TimestampSerializer,
    DurationSerializer,
    BytesSerializer,
    ListSerializer,
    TupleSerializer,
    NamedTupleSerializer,
    MapSerializer,
    SetSerializer,
    NonExistEnum,
    EnumSerializer,
    SliceSerializer,
    StatefulSerializer,
    _DefaultPolicyStatefulSerializer,
    ReduceSerializer,
    FunctionSerializer,
    ObjectSerializer,
    _DefaultPolicyObjectSerializer,
    TypeSerializer,
    ModuleSerializer,
    MappingProxySerializer,
    MethodSerializer,
    _StaticOrClassMethodSerializer,
    UnsupportedSerializer,
    NativeFuncMethodSerializer,
    PickleBufferSerializer,
    UnionSerializer,
    fory_array_serializer_type,
)
from pyfory.policy import DEFAULT_POLICY
from pyfory.collection import _ContainerSubclassSerializer, _create_collection_serializer, _create_container_subclass_serializer
from pyfory.serialization import (
    Serializer as CythonSerializer,
)
from pyfory.annotation import (
    BFloat16Array,
    Float32,
    Float64,
    FixedInt32,
    FixedInt64,
    FixedUInt32,
    FixedUInt64,
    BoolArray,
    Float16Array,
    Float32Array,
    Float64Array,
    Int8,
    Int16Array,
    Int16,
    Int32Array,
    Int32,
    Int64Array,
    Int64,
    Int8Array,
    TaggedInt64,
    TaggedUInt64,
    UInt8,
    UInt16Array,
    UInt16,
    UInt32Array,
    UInt32,
    UInt64Array,
    UInt64,
    UInt8Array,
    BFloat16,
    Float16,
)
from pyfory.meta.metastring import MetaStringEncoder, MetaStringDecoder
from pyfory.meta.meta_compressor import DeflaterMetaCompressor
from pyfory.context import EncodedMetaString
from pyfory.types import (
    IdentityKind,
    TypeId,
    is_enum_type,
    is_ext_type,
    is_struct_type,
    is_typed_user_type,
    is_unbound_user_type,
    is_union_type,
    is_user_type,
    needs_user_type_id,
)
from pyfory.type_util import (
    _MAPPING_TYPES,
    _SEQUENCE_TYPES,
    _SET_TYPES,
    _get_args,
    _get_origin,
    get_homogeneous_tuple_elem_type,
    load_class,
    normalize_fory_type,
    record_class_factory,
    resolve_generic_type_hints,
    unwrap_optional,
    unwrap_ref,
)
from pyfory._fory import (
    DYNAMIC_TYPE_ID,
    # preserve 0 as flag for type id not set in TypeInfo`
    NO_TYPE_ID,
    NO_USER_TYPE_ID,
)
from pyfory.meta.typedef import (
    TypeDef,
    _typedef_hash_key,
    is_field_bearing_typedef_kind,
)
from pyfory.meta.typedef_decoder import decode_typedef, skip_typedef
from pyfory.meta.typedef_encoder import encode_typedef

try:
    import numpy as np
except ImportError:
    np = None

logger = logging.getLogger(__name__)
namespace_decoder = MetaStringDecoder(".", "_")
typename_decoder = MetaStringDecoder("$", "_")
MIN_REMOTE_TYPE_DEF_LIMIT = 8192
_MAX_REMOTE_TYPE_DEF_KEYS = 8192
MAX_ANONYMOUS_SCHEMA_VERSIONS = 64
MAX_CACHED_ENCODED_META_STRINGS = 8192
MAX_CACHED_ENCODED_META_STRING_LENGTH = 2048
_MAX_WIRE_TYPE_INFO_ALIASES = 8192
_AMBIGUOUS_PYTHON_TYPE = object()

_NO_REF_NUMERIC_TYPE_IDS = frozenset(
    {
        TypeId.INT8,
        TypeId.INT16,
        TypeId.INT32,
        TypeId.VARINT32,
        TypeId.INT64,
        TypeId.VARINT64,
        TypeId.TAGGED_INT64,
        TypeId.UINT8,
        TypeId.UINT16,
        TypeId.UINT32,
        TypeId.VAR_UINT32,
        TypeId.UINT64,
        TypeId.VAR_UINT64,
        TypeId.TAGGED_UINT64,
        TypeId.FLOAT16,
        TypeId.FLOAT32,
        TypeId.FLOAT64,
        TypeId.BFLOAT16,
    }
)


def _accepts_n_positional_args(factory, nargs: int) -> bool:
    try:
        signature = inspect.signature(factory)
        parameters = tuple(signature.parameters.values())
    except (TypeError, ValueError):
        try:
            signature = inspect.signature(factory.__init__)
            parameters = tuple(signature.parameters.values())[1:]
        except (AttributeError, TypeError, ValueError):
            if inspect.isclass(factory) and issubclass(factory, (Serializer, CythonSerializer)):
                return nargs == 2
            raise TypeError(f"Unable to inspect serializer constructor for {factory!r}")
    min_args = 0
    max_args = 0
    has_varargs = False
    for parameter in parameters:
        if parameter.kind in (inspect.Parameter.POSITIONAL_ONLY, inspect.Parameter.POSITIONAL_OR_KEYWORD):
            max_args += 1
            if parameter.default is inspect._empty:
                min_args += 1
        elif parameter.kind == inspect.Parameter.VAR_POSITIONAL:
            has_varargs = True
    if nargs < min_args:
        return False
    if has_varargs:
        return True
    return nargs <= max_args


def _construct_serializer(serializer_factory, type_resolver, cls):
    for nargs, args in (
        (2, (type_resolver, cls)),
        (1, (type_resolver,)),
        (0, ()),
    ):
        if _accepts_n_positional_args(serializer_factory, nargs):
            return serializer_factory(*args)
    raise TypeError(f"Unsupported serializer constructor for {serializer_factory!r}; expected `(type_resolver, cls)`, `(type_resolver)`, or `()`.")


def _split_registration_name(name: str):
    if name is None:
        return None, None
    if not isinstance(name, str):
        raise TypeError(f"name must be a string, got {type(name).__name__}")
    if not name or name.endswith("."):
        raise ValueError("name must not be empty or end with '.'")
    namespace, separator, typename = name.rpartition(".")
    if not separator:
        namespace = ""
        typename = name
    return namespace, typename


if ENABLE_FORY_CYTHON_SERIALIZATION:
    from pyfory.serialization import TypeInfo
else:

    class TypeInfo:
        __slots__ = (
            "cls",
            "type_id",
            "user_type_id",
            "serializer",
            "namespace_bytes",
            "typename_bytes",
            "dynamic_type",
            "type_def",
            "identity_kind",
            "is_registered",
            "local_header_hash",
            "_target_key",
            "_type_hints_override",
            "_last_adapted_hash",
            "_last_adapted_info",
            "_adapted_hashes",
            "_adapted_infos",
        )

        def __init__(
            self,
            cls: type = None,
            type_id: int = NO_TYPE_ID,
            user_type_id: int = NO_USER_TYPE_ID,
            serializer: Serializer = None,
            namespace_bytes=None,
            typename_bytes=None,
            dynamic_type: bool = False,
            type_def: TypeDef = None,
            identity_kind: int = IdentityKind.BY_ID,
            is_registered: bool = True,
            local_header_hash: int = 0,
            target_key=None,
            type_hints_override=None,
        ):
            self.cls = cls
            self.type_id = type_id
            self.user_type_id = user_type_id
            self.serializer = serializer
            self.namespace_bytes = namespace_bytes
            self.typename_bytes = typename_bytes
            self.dynamic_type = dynamic_type
            self.type_def = type_def
            self.identity_kind = identity_kind
            self.is_registered = is_registered
            if local_header_hash:
                self.local_header_hash = local_header_hash
            elif type_def is not None:
                self.local_header_hash = type_def.header_hash
            else:
                self.local_header_hash = 0
            self._target_key = cls if target_key is None else target_key
            self._type_hints_override = type_hints_override
            self._last_adapted_hash = 0
            self._last_adapted_info = None
            self._adapted_hashes = None
            self._adapted_infos = None

        def get_adapted_type_info(self, hash_key: int):
            if hash_key != 0 and self._last_adapted_hash == hash_key:
                return self._last_adapted_info
            hashes = self._adapted_hashes
            if hashes is not None:
                for i, h in enumerate(hashes):
                    if h == hash_key:
                        info = self._adapted_infos[i]
                        self._last_adapted_hash = hash_key
                        self._last_adapted_info = info
                        return info
            return None

        def cache_adapted_type_info(self, hash_key: int, info, max_versions: int = 0):
            if hash_key == 0:
                return
            if self._adapted_hashes is None:
                self._adapted_hashes = [hash_key]
                self._adapted_infos = [info]
                self._last_adapted_hash = hash_key
                self._last_adapted_info = info
                return
            for i, h in enumerate(self._adapted_hashes):
                if h == hash_key:
                    self._adapted_infos[i] = info
                    self._last_adapted_hash = hash_key
                    self._last_adapted_info = info
                    return
            if max_versions > 0 and len(self._adapted_hashes) >= max_versions:
                return
            self._adapted_hashes.append(hash_key)
            self._adapted_infos.append(info)
            self._last_adapted_hash = hash_key
            self._last_adapted_info = info

        def __repr__(self):
            return f"TypeInfo(cls={self.cls}, type_id={self.type_id}, user_type_id={self.user_type_id}, serializer={self.serializer})"

        def decode_namespace(self) -> str:
            if self.namespace_bytes is None:
                return ""
            return self.namespace_bytes.decode(namespace_decoder)

        def decode_typename(self) -> str:
            if self.typename_bytes is None:
                return ""
            return self.typename_bytes.decode(typename_decoder)


class SharedRegistry:
    __slots__ = ("_metastr_to_bytes", "_encoded_metastrings")

    def __init__(self):
        self._metastr_to_bytes = {}
        self._encoded_metastrings = {}

    def get_encoded_meta_string(self, metastr) -> EncodedMetaString:
        encoded_meta_string = self._metastr_to_bytes.get(metastr)
        if encoded_meta_string is not None:
            return encoded_meta_string
        data = metastr.encoded_data
        length = len(data)
        if length == 0:
            encoded_meta_string = EncodedMetaString(b"", 0)
        elif length <= 16:
            if length <= 8:
                v1 = int.from_bytes(data, "little", signed=False)
                v2 = 0
            else:
                v1 = int.from_bytes(data[:8], "little", signed=False)
                v2 = int.from_bytes(data[8:], "little", signed=False)
            from pyfory.context import hash_small_metastring

            hashcode = hash_small_metastring(v1, v2, length, metastr.encoding.value)
            encoded_meta_string = self.get_or_create_encoded_meta_string(data, hashcode)
        else:
            from pyfory.lib.mmh3 import hash_buffer

            hashcode = hash_buffer(data, seed=47)[0]
            hashcode = (hashcode >> 8 << 8) | (metastr.encoding.value & 0xFF)
            encoded_meta_string = self.get_or_create_encoded_meta_string(data, hashcode)
        if length <= MAX_CACHED_ENCODED_META_STRING_LENGTH and len(self._metastr_to_bytes) < MAX_CACHED_ENCODED_META_STRINGS:
            self._metastr_to_bytes[metastr] = encoded_meta_string
        return encoded_meta_string

    def get_or_create_encoded_meta_string(self, data: bytes, hashcode: int) -> EncodedMetaString:
        if len(data) == 0:
            return EncodedMetaString(b"", 0)
        key = (hashcode, data)
        encoded_meta_string = self._encoded_metastrings.get(key)
        if encoded_meta_string is None:
            encoded_meta_string = EncodedMetaString(data, hashcode)
            if len(data) <= MAX_CACHED_ENCODED_META_STRING_LENGTH and len(self._encoded_metastrings) < MAX_CACHED_ENCODED_META_STRINGS:
                self._encoded_metastrings[key] = encoded_meta_string
        return encoded_meta_string


class TypeResolver:
    __slots__ = (
        "xlang",
        "track_ref",
        "strict",
        "compatible",
        "field_nullable",
        "policy",
        "config",
        "shared_registry",
        "_type_id_counter",
        "_types_info",
        "_python_name_to_type",
        "_metastr_to_type",
        "_hash_to_type_info",
        "_ns_type_to_type_info",
        "_named_type_to_type_info",
        "namespace_encoder",
        "namespace_decoder",
        "typename_encoder",
        "typename_decoder",
        "meta_compressor",
        "require_registration",
        "_type_id_to_type_info",
        "_user_type_id_to_type_info",
        "_used_user_type_ids",
        "_local_type_info_by_hash",
        "_meta_shared_type_info",
        "_checked_unbound_type_defs",
        "_remote_schema_versions_by_type",
        "_total_accepted_schema_versions",
        "_anonymous_schema_versions",
        "_target_type_infos",
        "_frozen",
        "meta_share",
        "_internal_py_serializer_map",
        "_actual_type_resolver",
    )

    def __init__(self, config, *, shared_registry):
        self.config = config
        self.xlang = config.xlang
        self.track_ref = config.track_ref
        self.strict = config.strict
        self.compatible = config.compatible
        self.field_nullable = config.field_nullable
        self.policy = config.policy
        self.shared_registry = shared_registry
        self.require_registration = self.strict
        self._metastr_to_type = dict()
        self._hash_to_type_info = dict()
        self._type_id_to_type_info = dict()
        self._user_type_id_to_type_info = dict()
        self._used_user_type_ids = set()
        self._type_id_counter = 64
        # hold objects to avoid gc, since `flat_hash_map/vector` doesn't
        # hold python reference.
        self._types_info = dict()
        # Only strict default-policy resolution consumes this index; custom and
        # non-strict configurations retain their policy path without its cost.
        self._python_name_to_type = {} if self.strict and self.policy is DEFAULT_POLICY else None
        self._ns_type_to_type_info = dict()
        self._named_type_to_type_info = dict()
        self.namespace_encoder = MetaStringEncoder(".", "_")
        self.namespace_decoder = MetaStringDecoder(".", "_")
        # This registration-owned index contains concrete local schema owners,
        # never accepted remote metadata or remote schema-version state.
        self._local_type_info_by_hash = {}
        self._meta_shared_type_info = {}
        self._checked_unbound_type_defs = {}
        self._remote_schema_versions_by_type = {}
        self._total_accepted_schema_versions = 0
        self._anonymous_schema_versions = 0
        self._target_type_infos = {}
        self._frozen = False
        self.typename_encoder = MetaStringEncoder("$", "_")
        self.typename_decoder = MetaStringDecoder("$", "_")
        self.meta_compressor = config.meta_compressor if config.meta_compressor is not None else DeflaterMetaCompressor()
        self.meta_share = config.meta_share
        self._internal_py_serializer_map = {}
        self._actual_type_resolver = self

    def freeze(self):
        self._frozen = True

    def _check_not_frozen(self):
        if self._frozen:
            raise RuntimeError("Cannot register types or serializers after the first serialize/deserialize operation")

    def _set_actual_resolver(self, type_resolver):
        # Cython mode injects the compiled companion before initialize() so all
        # serializers created during registration bind to the single active
        # Cython resolver instead of manufacturing per-serializer wrappers.
        self._actual_type_resolver = type_resolver

    def initialize(self):
        self._initialize_common()
        if not self.xlang:
            self._initialize_py()
        else:
            self._initialize_xlang()

    def _initialize_py(self):
        register = functools.partial(self._register_type, internal=True)
        register(tuple, serializer=TupleSerializer)
        register(slice, serializer=SliceSerializer)
        if np is not None:
            register(np.ndarray, serializer=PythonNDArraySerializer)
        register(array.array, serializer=DynamicPyArraySerializer)
        register(types.MappingProxyType, serializer=MappingProxySerializer)
        register(pickle.PickleBuffer, serializer=PickleBufferSerializer)
        if not self.require_registration:
            register(types.ModuleType, serializer=ModuleSerializer)
            self._internal_py_serializer_map = {
                ReduceSerializer: (self._stub_cls("__Reduce__"), self._next_type_id()),
                TypeSerializer: (self._stub_cls("__Type__"), self._next_type_id()),
                MethodSerializer: (self._stub_cls("__Method__"), self._next_type_id()),
                FunctionSerializer: (
                    self._stub_cls("__Function__"),
                    self._next_type_id(),
                ),
                NativeFuncMethodSerializer: (
                    self._stub_cls("__NativeFunction__"),
                    self._next_type_id(),
                ),
            }
            for serializer, (
                stub_cls,
                type_id,
            ) in self._internal_py_serializer_map.items():
                register(stub_cls, serializer=serializer, type_id=type_id)

    @staticmethod
    def _stub_cls(name: str):
        return record_class_factory(name, [])

    def _initialize_xlang(self):
        register = functools.partial(self._register_type, internal=True)
        register(array.array, type_id=DYNAMIC_TYPE_ID, serializer=DynamicPyArraySerializer)
        if np is not None:
            register(np.ndarray, type_id=DYNAMIC_TYPE_ID, serializer=NDArraySerializer)

    def _initialize_common(self):
        register = functools.partial(self._register_type, internal=True)
        register(type(None), type_id=TypeId.NONE, serializer=NoneSerializer)
        # Also register None value to map to type(None) for get_type_info(None) calls
        self._types_info[None] = self._types_info[type(None)]
        register(bool, type_id=TypeId.BOOL, serializer=BooleanSerializer)
        # Signed integers
        # Note: Int32/Int64 use VARINT32/VARINT64 for xlang compatibility (matches Java/Rust)
        # FixedInt32/FixedInt64 use INT32/INT64 for fixed-width encoding
        register(Int8, type_id=TypeId.INT8, serializer=ByteSerializer)
        register(Int16, type_id=TypeId.INT16, serializer=Int16Serializer)
        register(Int32, type_id=TypeId.VARINT32, serializer=Int32Serializer)
        register(FixedInt32, type_id=TypeId.INT32, serializer=FixedInt32Serializer)
        register(Int64, type_id=TypeId.VARINT64, serializer=Int64Serializer)
        register(int, type_id=TypeId.VARINT64, serializer=Int64Serializer)
        register(FixedInt64, type_id=TypeId.INT64, serializer=FixedInt64Serializer)
        register(TaggedInt64, type_id=TypeId.TAGGED_INT64, serializer=TaggedInt64Serializer)
        # Unsigned integers
        register(UInt8, type_id=TypeId.UINT8, serializer=Uint8Serializer)
        register(UInt16, type_id=TypeId.UINT16, serializer=Uint16Serializer)
        register(UInt32, type_id=TypeId.VAR_UINT32, serializer=VarUint32Serializer)
        register(FixedUInt32, type_id=TypeId.UINT32, serializer=Uint32Serializer)
        register(UInt64, type_id=TypeId.VAR_UINT64, serializer=VarUint64Serializer)
        register(FixedUInt64, type_id=TypeId.UINT64, serializer=Uint64Serializer)
        register(TaggedUInt64, type_id=TypeId.TAGGED_UINT64, serializer=TaggedUint64Serializer)
        # Floats
        register(
            Float32,
            type_id=TypeId.FLOAT32,
            serializer=Float32Serializer,
        )
        register(
            Float64,
            type_id=TypeId.FLOAT64,
            serializer=Float64Serializer,
        )
        register(float, type_id=TypeId.FLOAT64, serializer=Float64Serializer)
        register(
            Float16,
            type_id=TypeId.FLOAT16,
            serializer=Float16Serializer,
        )
        register(BFloat16, type_id=TypeId.BFLOAT16, serializer=BFloat16Serializer)
        register(str, type_id=TypeId.STRING, serializer=StringSerializer)
        register(decimal.Decimal, type_id=TypeId.DECIMAL, serializer=DecimalSerializer)
        register(datetime.datetime, type_id=TypeId.TIMESTAMP, serializer=TimestampSerializer)
        register(datetime.timedelta, type_id=TypeId.DURATION, serializer=DurationSerializer)
        register(datetime.date, type_id=TypeId.DATE, serializer=DateSerializer)
        register(bytes, type_id=TypeId.BINARY, serializer=BytesSerializer)
        for wrapper, type_id in (
            (BoolArray, TypeId.BOOL_ARRAY),
            (Int8Array, TypeId.INT8_ARRAY),
            (Int16Array, TypeId.INT16_ARRAY),
            (Int32Array, TypeId.INT32_ARRAY),
            (Int64Array, TypeId.INT64_ARRAY),
            (UInt8Array, TypeId.UINT8_ARRAY),
            (UInt16Array, TypeId.UINT16_ARRAY),
            (UInt32Array, TypeId.UINT32_ARRAY),
            (UInt64Array, TypeId.UINT64_ARRAY),
            (Float16Array, TypeId.FLOAT16_ARRAY),
            (BFloat16Array, TypeId.BFLOAT16_ARRAY),
            (Float32Array, TypeId.FLOAT32_ARRAY),
            (Float64Array, TypeId.FLOAT64_ARRAY),
        ):
            serializer_type = fory_array_serializer_type(type_id)
            register(
                wrapper,
                type_id=type_id,
                serializer=serializer_type(self._actual_type_resolver, wrapper),
            )
        pyarray_ftypes = set()
        for itemsize, ftype, typeid in PyArraySerializer.typecode_dict.values():
            if ftype in pyarray_ftypes:
                continue
            pyarray_ftypes.add(ftype)
            register(
                ftype,
                type_id=typeid,
                serializer=PyArraySerializer(self._actual_type_resolver, ftype, typeid),
            )
        if np:
            for dtype, (
                itemsize,
                format,
                ftype,
                typeid,
            ) in Numpy1DArraySerializer.dtypes_dict.items():
                register(
                    ftype,
                    type_id=typeid,
                    serializer=Numpy1DArraySerializer(self._actual_type_resolver, ftype, dtype),
                )
        register(list, type_id=TypeId.LIST, serializer=ListSerializer)
        register(set, type_id=TypeId.SET, serializer=SetSerializer)
        register(dict, type_id=TypeId.MAP, serializer=MapSerializer)
        if self.meta_share:
            from pyfory.struct import UnknownStruct, UnknownStructSerializer

            register(
                UnknownStruct,
                type_id=DYNAMIC_TYPE_ID,
                serializer=UnknownStructSerializer(self._actual_type_resolver),
            )

    def register_type(
        self,
        cls,
        *,
        type_id: int = None,
        name: str = None,
        serializer=None,
    ):
        self._check_not_frozen()
        namespace, typename = _split_registration_name(name)
        return self._register_type(
            cls,
            type_id=type_id,
            namespace=namespace,
            typename=typename,
            serializer=serializer,
        )

    def register_union(
        self,
        cls,
        *,
        type_id: int = None,
        name: str = None,
        serializer=None,
    ):
        self._check_not_frozen()
        namespace, typename = _split_registration_name(name)
        if serializer is None:
            raise TypeError("register_union requires a serializer")
        if serializer is not None and not isinstance(serializer, Serializer):
            serializer = _construct_serializer(
                serializer,
                self._actual_type_resolver,
                cls,
            )
        if typename is not None and type_id is not None:
            raise TypeError(f"type name {typename} and id {type_id} should not be set at the same time")
        if typename is None and type_id is None:
            type_id = self._next_type_id()
        if typename is None:
            if type_id < 0 or type_id > 0xFFFFFFFE:
                raise ValueError(f"user_type_id must be in range [0, 0xfffffffe], got {type_id}")
            user_type_id = type_id
            type_id = TypeId.TYPED_UNION
            identity_kind = IdentityKind.BY_ID
        else:
            user_type_id = NO_USER_TYPE_ID
            type_id = TypeId.NAMED_UNION
            identity_kind = IdentityKind.BY_NAME
        return self.__register_type(
            cls,
            type_id=type_id,
            user_type_id=user_type_id,
            namespace=namespace,
            typename=typename,
            serializer=serializer,
            internal=False,
            identity_kind=identity_kind,
            is_registered=True,
        )

    def _register_type(
        self,
        cls,
        *,
        type_id: int = None,
        user_type_id: int = NO_USER_TYPE_ID,
        namespace: str = None,
        typename: str = None,
        serializer=None,
        internal=False,
    ):
        """Register type with given type id or typename. If typename is not None, it will be used for
        cross-language serialization."""
        if not internal:
            self._check_not_frozen()
        cls = normalize_fory_type(cls)
        if internal:
            if type_id is not None and type_id >= 0 and type_id > 0xFF:
                raise ValueError(f"Internal type id overflow: {type_id}")
        else:
            if type_id is not None and (type_id < 0 or type_id > 0xFFFFFFFE):
                raise ValueError(f"user_type_id must be in range [0, 0xfffffffe], got {type_id}")
            if user_type_id not in {None, NO_USER_TYPE_ID} and (user_type_id < 0 or user_type_id > 0xFFFFFFFE):
                raise ValueError(f"user_type_id must be in range [0, 0xfffffffe], got {user_type_id}")
        if serializer is not None and not isinstance(serializer, Serializer):
            serializer = _construct_serializer(
                serializer,
                self._actual_type_resolver,
                cls,
            )
        existing = self._types_info.get(cls)
        if (
            existing is not None
            and existing.is_registered
            and type_id is None
            and typename is None
            and namespace is None
            and serializer is None
            and user_type_id in {None, NO_USER_TYPE_ID}
        ):
            return existing
        if serializer is None and self.xlang:
            serializer_cls = self._subclass_serializer_type(cls)
            if serializer_cls is not None:
                serializer = serializer_cls(self._actual_type_resolver, cls)
        if serializer is None and self.xlang and cls not in self._types_info:
            collection_info = self._collection_type_info(cls)
            if collection_info is not None:
                if type_id is not None or typename is not None or namespace is not None:
                    self._types_info.pop(cls)
                    raise TypeError("Xlang collections use built-in type IDs; use an explicit serializer for a named or numbered extension")
                return collection_info
        if serializer is None and not self.xlang and isinstance(cls, type) and issubclass(cls, (list, set, dict)):
            # Select before assigning the registration kind, including inherited
            # custom codecs and reconstruction hooks, so these owners use EXT.
            serializer = self._create_serializer(cls)
        if serializer is None and not self.xlang and issubclass(cls, tuple) and hasattr(cls, "_fields"):
            serializer = self._create_serializer(cls)
        n_params = len({typename, type_id, None}) - 1
        if n_params == 0 and typename is None:
            type_id = self._next_type_id()
        if n_params == 2:
            raise TypeError(f"type name {typename} and id {type_id} should not be set at the same time")
        if existing is not None and existing.is_registered:
            raise TypeError(f"{cls} registered already")
        return self._register_xtype(
            cls,
            type_id=type_id,
            user_type_id=user_type_id,
            namespace=namespace,
            typename=typename,
            serializer=serializer,
            internal=internal,
        )

    def _register_xtype(
        self,
        cls,
        *,
        type_id: int = None,
        user_type_id: int = NO_USER_TYPE_ID,
        namespace: str = None,
        typename: str = None,
        serializer=None,
        internal=False,
    ):
        object_meta = extract_object_meta(cls)
        evolving = True
        if object_meta is not None:
            evolving = object_meta.evolving
        identity_kind = IdentityKind.BY_ID
        if internal:
            identity_kind = IdentityKind.BY_ID
        elif serializer is None:
            if issubclass(cls, enum.Enum):
                serializer = EnumSerializer(self._actual_type_resolver, cls)
                if type_id is None:
                    type_id = TypeId.NAMED_ENUM
                    user_type_id = NO_USER_TYPE_ID
                    identity_kind = IdentityKind.BY_NAME
                else:
                    user_type_id = type_id
                    type_id = TypeId.TYPED_ENUM
                    identity_kind = IdentityKind.BY_ID
            else:
                serializer = None
                if self.meta_share and evolving:
                    if type_id is None:
                        type_id = TypeId.COMPATIBLE_STRUCT
                        user_type_id = NO_USER_TYPE_ID
                        identity_kind = IdentityKind.BY_NAME
                    else:
                        user_type_id = type_id
                        type_id = TypeId.COMPATIBLE_STRUCT
                        identity_kind = IdentityKind.BY_ID
                else:
                    if type_id is None:
                        type_id = TypeId.NAMED_STRUCT
                        user_type_id = NO_USER_TYPE_ID
                        identity_kind = IdentityKind.BY_NAME
                    else:
                        user_type_id = type_id
                        type_id = TypeId.TYPED_STRUCT
                        identity_kind = IdentityKind.BY_ID
        else:
            if type_id is None:
                type_id = TypeId.NAMED_EXT
                user_type_id = NO_USER_TYPE_ID
                identity_kind = IdentityKind.BY_NAME
            else:
                user_type_id = type_id
                type_id = TypeId.TYPED_EXT
                identity_kind = IdentityKind.BY_ID

        return self.__register_type(
            cls,
            type_id=type_id,
            user_type_id=user_type_id,
            serializer=serializer,
            namespace=namespace,
            typename=typename,
            internal=internal,
            identity_kind=identity_kind,
            is_registered=True,
        )

    def __register_type(
        self,
        cls,
        *,
        type_id: int = None,
        user_type_id: int = NO_USER_TYPE_ID,
        namespace: str = None,
        typename: str = None,
        serializer: Serializer = None,
        internal: bool = False,
        identity_kind: int = IdentityKind.BY_ID,
        is_registered: bool = True,
    ):
        dynamic_type = type_id is not None and type_id < 0
        # In metashare mode, for struct types, we want to keep serializer=None
        # so that _set_type_info will be called to create the TypeDef-based serializer
        # This applies to both types registered by name and by ID
        should_create_serializer = not internal and serializer is None and not (self.meta_share and type_id is not None and is_struct_type(type_id))

        if should_create_serializer:
            serializer = self._create_serializer(cls)
        if serializer is not None and type_id in _NO_REF_NUMERIC_TYPE_IDS:
            serializer.need_to_write_ref = False

        if typename is None:
            typeinfo = TypeInfo(
                cls,
                type_id,
                user_type_id,
                serializer,
                None,
                None,
                dynamic_type,
                identity_kind=identity_kind,
                is_registered=is_registered,
            )
        else:
            if namespace is None:
                splits = typename.rsplit(".", 1)
                if len(splits) == 2:
                    namespace, typename = splits
                else:
                    namespace = ""  # Use empty string for consistency with lookup
            if not typename:
                raise ValueError("type name must not be empty")
            ns_metastr = self.namespace_encoder.encode(namespace or "")
            ns_meta_bytes = self.shared_registry.get_encoded_meta_string(ns_metastr)
            type_metastr = self.typename_encoder.encode(typename)
            type_meta_bytes = self.shared_registry.get_encoded_meta_string(type_metastr)
            typeinfo = TypeInfo(
                cls,
                type_id,
                user_type_id,
                serializer,
                ns_meta_bytes,
                type_meta_bytes,
                dynamic_type,
                identity_kind=identity_kind,
                is_registered=is_registered,
            )
            self._named_type_to_type_info[(namespace, typename)] = typeinfo
            self._ns_type_to_type_info[(ns_meta_bytes, type_meta_bytes)] = typeinfo
        self._types_info[cls] = typeinfo
        if type_id is not None and type_id != 0:
            if needs_user_type_id(type_id, identity_kind) and user_type_id not in {None, NO_USER_TYPE_ID}:
                existing = self._user_type_id_to_type_info.get(user_type_id)
                if existing is not None and existing.cls is not cls:
                    raise TypeError(f"user_type_id {user_type_id} already registered for {existing.cls}")
                if user_type_id not in self._user_type_id_to_type_info or not internal:
                    self._user_type_id_to_type_info[user_type_id] = typeinfo
                self._used_user_type_ids.add(user_type_id)
            elif not is_user_type(type_id):
                if type_id not in self._type_id_to_type_info or not internal:
                    self._type_id_to_type_info[type_id] = typeinfo
        self._types_info[cls] = typeinfo
        if is_registered:
            self._index_python_type(cls)
        return typeinfo

    def _index_python_type(self, cls):
        if self._python_name_to_type is None or not isinstance(cls, type):
            return
        # Bypass custom metaclass hooks on this registration-owned cold path. On
        # Python 3.14, inspect.getattr_static returns type's descriptor for __qualname__.
        key = (
            type.__getattribute__(cls, "__module__"),
            type.__getattribute__(cls, "__qualname__"),
        )
        existing = self._python_name_to_type.get(key)
        if existing is None:
            self._python_name_to_type[key] = cls
        elif existing is not cls:
            self._python_name_to_type[key] = _AMBIGUOUS_PYTHON_TYPE

    def _next_type_id(self):
        type_id = self._type_id_counter = self._type_id_counter + 1
        while type_id in self._used_user_type_ids:
            type_id = self._type_id_counter = self._type_id_counter + 1
        return type_id

    def register_serializer(self, cls, serializer):
        self._check_not_frozen()
        cls = normalize_fory_type(cls)
        assert isinstance(cls, type) or type(cls) is int, cls
        if cls not in self._types_info or not self._types_info[cls].is_registered:
            raise TypeUnregisteredError(f"{cls} not registered")
        typeinfo = self._types_info[cls]
        if typeinfo.serializer is serializer:
            return
        prev_type_id = typeinfo.type_id
        prev_user_type_id = typeinfo.user_type_id
        prev_identity_kind = typeinfo.identity_kind
        if needs_user_type_id(prev_type_id, prev_identity_kind) and prev_user_type_id not in {None, NO_USER_TYPE_ID}:
            self._user_type_id_to_type_info.pop(prev_user_type_id, None)
        elif self._type_id_to_type_info.get(prev_type_id) is typeinfo:
            # Collection aliases share a built-in wire ID, whose reader must
            # survive promotion of the concrete class to an extension.
            self._type_id_to_type_info.pop(prev_type_id, None)
        if typeinfo.serializer is not serializer:
            if typeinfo.typename_bytes is not None:
                typeinfo.type_id = TypeId.NAMED_EXT
                typeinfo.user_type_id = NO_USER_TYPE_ID
                typeinfo.identity_kind = IdentityKind.BY_NAME
            else:
                typeinfo.type_id = TypeId.TYPED_EXT
                typeinfo.identity_kind = IdentityKind.BY_ID
                if typeinfo.user_type_id in {None, NO_USER_TYPE_ID}:
                    typeinfo.user_type_id = self._next_type_id()
                    self._used_user_type_ids.add(typeinfo.user_type_id)
            typeinfo.type_def = None
            typeinfo.local_header_hash = 0
            typeinfo.serializer = serializer
        if needs_user_type_id(typeinfo.type_id, typeinfo.identity_kind) and typeinfo.user_type_id not in {None, NO_USER_TYPE_ID}:
            self._user_type_id_to_type_info[typeinfo.user_type_id] = typeinfo
        elif not is_user_type(typeinfo.type_id):
            self._type_id_to_type_info[typeinfo.type_id] = typeinfo

    def get_serializer(self, cls: type):
        """
        Returns
        -------
            Returns or create serializer for the provided type
        """
        return self.get_type_info(cls).serializer

    @staticmethod
    def _has_custom_reduce(cls) -> bool:
        return (hasattr(cls, "__reduce__") and cls.__reduce__ is not object.__reduce__) or (
            hasattr(cls, "__reduce_ex__") and cls.__reduce_ex__ is not object.__reduce_ex__
        )

    def _create_unbound_type_info(self, cls):
        """Lazily create a local UNBOUND TypeInfo for an unregistered plain dataclass/enum/union.

        This entry is stored ONLY in `_types_info` (never in dynamic ID/name registries) so
        untyped dynamic sites never resolve unregistered types while declared targets do.
        """
        if isinstance(cls, type) and issubclass(cls, enum.Enum):
            serializer = EnumSerializer(self._actual_type_resolver, cls)
            typeinfo = TypeInfo(
                cls,
                TypeId.ENUM,
                NO_USER_TYPE_ID,
                serializer,
                None,
                None,
                False,
                None,
                identity_kind=IdentityKind.UNBOUND,
                is_registered=False,
            )
            self._types_info[cls] = typeinfo
            return typeinfo
        if isinstance(cls, type) and dataclasses.is_dataclass(cls) and not inspect.isabstract(cls):
            if self.strict and self._has_custom_reduce(cls):
                raise TypeUnregisteredError(f"{cls} has custom reduce hooks and must be registered explicitly")
            object_meta = extract_object_meta(cls)
            evolving = object_meta.evolving if object_meta is not None else True
            type_id = TypeId.COMPATIBLE_STRUCT if (self.meta_share and evolving) else TypeId.STRUCT
            typeinfo = TypeInfo(
                cls,
                type_id,
                NO_USER_TYPE_ID,
                None,
                None,
                None,
                False,
                None,
                identity_kind=IdentityKind.UNBOUND,
                is_registered=False,
            )
            self._types_info[cls] = typeinfo
            self._set_type_info(typeinfo)
            return typeinfo
        origin = _get_origin(cls)
        if origin is typing.Union or (hasattr(types, "UnionType") and isinstance(cls, types.UnionType)):
            args = [arg for arg in _get_args(cls) if arg is not type(None)]
            if len(args) == 0:
                return self.get_type_info(type(None))
            if len(args) == 1:
                return self.get_type_info(args[0])
            serializer = UnionSerializer(self._actual_type_resolver, cls, args)
            typeinfo = TypeInfo(
                cls,
                TypeId.UNION,
                NO_USER_TYPE_ID,
                serializer,
                None,
                None,
                False,
                None,
                identity_kind=IdentityKind.UNBOUND,
                is_registered=False,
            )
            self._types_info[cls] = typeinfo
            return typeinfo
        return None

    def get_type_info(self, cls, create=True):
        cls = normalize_fory_type(cls)
        if cls is tuple and self.xlang:
            return self.get_type_info(list, create=create)
        type_info = self._types_info.get(cls)
        if type_info is not None:
            if type_info.serializer is None:
                self._set_type_info(type_info)
            return type_info
        elif not create:
            return None
        if cls is NonExistEnum:
            return self._get_nonexist_enum_type_info()
        if self.xlang:
            collection_info = self._collection_type_info(cls)
            if collection_info is not None:
                return collection_info
        # Fory 2.0: in xlang mode (any strict) and native strict=True mode,
        # unregistered plain dataclasses, enums, and typing.Unions lazily use UNBOUND.
        if self.xlang or self.require_registration:
            unbound_info = self._create_unbound_type_info(cls)
            if unbound_info is not None:
                return unbound_info
            raise TypeUnregisteredError(f"{cls} not registered")
        logger.info("Type %s not registered", cls)
        serializer = self._create_serializer(cls)
        type_id = None
        identity_kind = IdentityKind.BY_NAME
        if not self.xlang:
            if isinstance(serializer, EnumSerializer):
                type_id = TypeId.NAMED_ENUM
            elif isinstance(
                serializer,
                (
                    ObjectSerializer,
                    StatefulSerializer,
                    NamedTupleSerializer,
                    _ContainerSubclassSerializer,
                    _StaticOrClassMethodSerializer,
                ),
            ):
                type_id = TypeId.NAMED_EXT
            elif self._internal_py_serializer_map.get(type(serializer)) is not None:
                type_id = self._internal_py_serializer_map.get(type(serializer))[1]
                identity_kind = IdentityKind.BY_ID
            if not self.require_registration:
                from pyfory import struct as struct_module

                data_class_types = tuple(
                    c
                    for c in (
                        getattr(struct_module, "DataClassSerializer", None),
                        getattr(struct_module, "DataClassStubSerializer", None),
                    )
                    if c is not None
                )
                if data_class_types and isinstance(serializer, data_class_types):
                    object_meta = extract_object_meta(cls)
                    evolving = object_meta.evolving if object_meta is not None else True
                    if self.meta_share and evolving:
                        type_id = TypeId.COMPATIBLE_STRUCT
                        serializer = None
                    else:
                        type_id = TypeId.NAMED_STRUCT
        if type_id is None:
            raise TypeUnregisteredError(f"{cls} must be registered using `fory.register_type` API")
        typeinfo = self.__register_type(
            cls,
            type_id=type_id,
            namespace=cls.__module__,
            typename=cls.__qualname__,
            serializer=serializer,
            identity_kind=identity_kind,
            is_registered=True,
        )
        if typeinfo.serializer is None:
            self._set_type_info(typeinfo)
        return typeinfo

    def resolve_target_type_info(self, target_type):
        """Resolve an explicit root or container target type to its TypeInfo."""
        if target_type is None or target_type is typing.Any or target_type is object:
            return None
        unwrapped, _ = unwrap_optional(target_type)
        if unwrapped is typing.Any or unwrapped is object:
            return None
        normalized = normalize_fory_type(unwrapped)
        cached = self._types_info.get(normalized)
        if cached is not None:
            if cached.serializer is None:
                self._set_type_info(cached)
            return cached
        cached = self._target_type_infos.get(normalized)
        if cached is not None:
            if cached.serializer is None:
                self._set_type_info(cached)
            return cached
        origin = _get_origin(normalized)
        args = _get_args(normalized)
        if origin is not None:
            if origin is typing.Union or (hasattr(types, "UnionType") and isinstance(normalized, types.UnionType)):
                alt_types = [arg for arg in args if arg is not type(None)]
                if len(alt_types) == 0:
                    return self.get_type_info(type(None))
                if len(alt_types) == 1:
                    return self.resolve_target_type_info(alt_types[0])
                serializer = UnionSerializer(self._actual_type_resolver, normalized, alt_types)
                info = TypeInfo(
                    normalized,
                    TypeId.UNION,
                    NO_USER_TYPE_ID,
                    serializer,
                    None,
                    None,
                    False,
                    None,
                    identity_kind=IdentityKind.UNBOUND,
                    is_registered=False,
                    target_key=normalized,
                )
                self._target_type_infos[normalized] = info
                return info
            if origin in _SEQUENCE_TYPES and args:
                elem_type, elem_ref = unwrap_ref(args[0])
                elem_type, _ = unwrap_optional(elem_type)
                elem_info = self.resolve_field_target_type_info(elem_type)
                elem_ser = None if elem_info is None else elem_info.serializer
                if origin in (typing.Sequence, typing.MutableSequence) or origin.__name__ in ("Sequence", "MutableSequence"):
                    from pyfory.collection import SequenceSerializer

                    ser = SequenceSerializer(self._actual_type_resolver, list, elem_ser, elem_ref, elem_type_info=elem_info)
                else:
                    ser = ListSerializer(self._actual_type_resolver, list, elem_ser, elem_ref, elem_type_info=elem_info)
                info = TypeInfo(
                    list,
                    TypeId.LIST,
                    NO_USER_TYPE_ID,
                    ser,
                    None,
                    None,
                    False,
                    None,
                    identity_kind=IdentityKind.BY_ID,
                    is_registered=False,
                    target_key=normalized,
                )
                self._target_type_infos[normalized] = info
                return info
            if origin in _SET_TYPES and args:
                elem_type, elem_ref = unwrap_ref(args[0])
                elem_type, _ = unwrap_optional(elem_type)
                elem_info = self.resolve_field_target_type_info(elem_type)
                elem_ser = None if elem_info is None else elem_info.serializer
                if origin in (typing.AbstractSet, typing.MutableSet) or origin.__name__ in ("Set", "MutableSet"):
                    from pyfory.collection import SetCollectionSerializer

                    ser = SetCollectionSerializer(self._actual_type_resolver, set, elem_ser, elem_ref, elem_type_info=elem_info)
                else:
                    ser = SetSerializer(self._actual_type_resolver, set, elem_ser, elem_ref, elem_type_info=elem_info)
                info = TypeInfo(
                    set,
                    TypeId.SET,
                    NO_USER_TYPE_ID,
                    ser,
                    None,
                    None,
                    False,
                    None,
                    identity_kind=IdentityKind.BY_ID,
                    is_registered=False,
                    target_key=normalized,
                )
                self._target_type_infos[normalized] = info
                return info
            if origin in (tuple, typing.Tuple) and args:
                elem_type = get_homogeneous_tuple_elem_type(args)
                if elem_type is not None:
                    elem_type, elem_ref = unwrap_ref(elem_type)
                    elem_type, _ = unwrap_optional(elem_type)
                    elem_info = self.resolve_field_target_type_info(elem_type)
                    elem_ser = None if elem_info is None else elem_info.serializer
                    ser = TupleSerializer(self._actual_type_resolver, tuple, elem_ser, elem_ref, elem_type_info=elem_info)
                    tuple_tid = TypeId.LIST if self.xlang else self.get_type_info(tuple).type_id
                    info = TypeInfo(
                        tuple,
                        tuple_tid,
                        NO_USER_TYPE_ID,
                        ser,
                        None,
                        None,
                        False,
                        None,
                        identity_kind=IdentityKind.BY_ID,
                        is_registered=False,
                        target_key=normalized,
                    )
                    self._target_type_infos[normalized] = info
                    return info
                return self.get_type_info(list if self.xlang else tuple)
            if origin in _MAPPING_TYPES and len(args) >= 2:
                key_type, key_ref = unwrap_ref(args[0])
                key_type, _ = unwrap_optional(key_type)
                val_type, val_ref = unwrap_ref(args[1])
                val_type, _ = unwrap_optional(val_type)
                key_info = self.resolve_field_target_type_info(key_type)
                val_info = self.resolve_field_target_type_info(val_type)
                key_ser = None if key_info is None else key_info.serializer
                val_ser = None if val_info is None else val_info.serializer
                key_write_ti = self.compatible and key_info is not None and key_info.type_id == TypeId.COMPATIBLE_STRUCT
                val_write_ti = self.compatible and val_info is not None and val_info.type_id == TypeId.COMPATIBLE_STRUCT
                if origin in (typing.Mapping, typing.MutableMapping) or origin.__name__ in ("Mapping", "MutableMapping"):
                    from pyfory.collection import MappingSerializer

                    map_cls = MappingSerializer
                else:
                    map_cls = MapSerializer
                ser = map_cls(
                    self._actual_type_resolver,
                    dict,
                    key_ser,
                    val_ser,
                    key_ref,
                    val_ref,
                    key_write_ti,
                    val_write_ti,
                    key_type_info=key_info,
                    value_type_info=val_info,
                )
                info = TypeInfo(
                    dict,
                    TypeId.MAP,
                    NO_USER_TYPE_ID,
                    ser,
                    None,
                    None,
                    False,
                    None,
                    identity_kind=IdentityKind.BY_ID,
                    is_registered=False,
                    target_key=normalized,
                )
                self._target_type_infos[normalized] = info
                return info
            if isinstance(origin, type) and dataclasses.is_dataclass(origin) and not inspect.isabstract(origin):
                if self.strict and self._has_custom_reduce(origin):
                    raise TypeUnregisteredError(f"{origin} has custom reduce hooks and must be registered explicitly")
                _, hints = resolve_generic_type_hints(normalized)
                base_info = self._types_info.get(origin)
                if base_info is not None and base_info.is_registered:
                    tid = base_info.type_id
                    uid = base_info.user_type_id
                    ikind = base_info.identity_kind
                    ns_b = base_info.namespace_bytes
                    tn_b = base_info.typename_bytes
                else:
                    object_meta = extract_object_meta(origin)
                    evolving = object_meta.evolving if object_meta is not None else True
                    tid = TypeId.COMPATIBLE_STRUCT if (self.meta_share and evolving) else TypeId.STRUCT
                    uid = NO_USER_TYPE_ID
                    ikind = IdentityKind.UNBOUND
                    ns_b = None
                    tn_b = None
                info = TypeInfo(
                    origin,
                    tid,
                    uid,
                    None,
                    ns_b,
                    tn_b,
                    False,
                    None,
                    identity_kind=ikind,
                    is_registered=False,
                    target_key=normalized,
                    type_hints_override=hints,
                )
                self._target_type_infos[normalized] = info
                self._set_type_info(info)
                return info
        if isinstance(normalized, type) and inspect.isabstract(normalized):
            if self.xlang:
                collection_info = self._collection_type_info(normalized)
                if collection_info is not None:
                    return collection_info
            return None
        return self.get_type_info(normalized, create=True)

    def resolve_field_target_type_info(self, target_type):
        """Resolve a field/element annotation to a target TypeInfo, or None if dynamic/abstract."""
        if target_type is None or target_type is typing.Any or target_type is object:
            return None
        if isinstance(target_type, (tuple, list, typing.TypeVar)):
            return None
        unwrapped, _ = unwrap_optional(target_type)
        origin = _get_origin(unwrapped)
        if origin is typing.Union or (hasattr(types, "UnionType") and isinstance(unwrapped, types.UnionType)):
            # typing.Union[A, B] fields are polymorphic (wire carries the active branch's TypeId,
            # not TypeId.UNION), so leave them dynamic.
            return None
        try:
            return self.resolve_target_type_info(target_type)
        except (TypeUnregisteredError, TypeError):
            return None

    def _collection_type_info(self, cls):
        if self._subclass_serializer_type(cls) is not None:
            return None
        serializer = _create_collection_serializer(self._actual_type_resolver, cls)
        if serializer is None:
            return None
        builtin_info = self._types_info[serializer.type_]
        # Only the writer's concrete-type cache gets this entry. The wire ID
        # still resolves to the built-in owner, never an arbitrary ABC class.
        typeinfo = TypeInfo(cls, builtin_info.type_id, NO_USER_TYPE_ID, serializer, None, None, False)
        self._types_info[cls] = typeinfo
        return typeinfo

    def _set_type_info(self, typeinfo):
        serializer_type_resolver = self._actual_type_resolver
        type_id = typeinfo.type_id
        if is_struct_type(type_id):
            from pyfory.struct import DataClassSerializer, DataClassStubSerializer

            # Set a stub serializer FIRST to break recursion for self-referencing types.
            # get_type_info() only calls _set_type_info when serializer is None,
            # so setting stub first prevents re-entry for circular type references.
            if typeinfo.serializer is None:
                typeinfo.serializer = DataClassStubSerializer(serializer_type_resolver, typeinfo.cls)

            if self.meta_share and type_id == TypeId.COMPATIBLE_STRUCT:
                type_def = encode_typedef(
                    serializer_type_resolver,
                    typeinfo.cls,
                    include_fields=True,
                    typeinfo=typeinfo,
                    type_hints_override=typeinfo._type_hints_override,
                )
                if type_def is not None:
                    typeinfo.type_def = type_def
                    typeinfo.local_header_hash = type_def.header_hash
                    typeinfo.serializer = type_def.create_serializer(
                        serializer_type_resolver,
                        target_cls=typeinfo.cls,
                        type_hints_override=typeinfo._type_hints_override,
                    )
                else:
                    typeinfo.serializer = DataClassSerializer(
                        serializer_type_resolver,
                        typeinfo.cls,
                        type_hints_override=typeinfo._type_hints_override,
                    )
            else:
                if self.meta_share and type_id == TypeId.NAMED_STRUCT and typeinfo.type_def is None:
                    type_def = encode_typedef(
                        serializer_type_resolver,
                        typeinfo.cls,
                        include_fields=False,
                        typeinfo=typeinfo,
                    )
                    typeinfo.type_def = type_def
                    typeinfo.local_header_hash = type_def.header_hash
                typeinfo.serializer = DataClassSerializer(
                    serializer_type_resolver,
                    typeinfo.cls,
                    type_hints_override=typeinfo._type_hints_override,
                )
        else:
            if typeinfo.serializer is None:
                typeinfo.serializer = self._create_serializer(typeinfo.cls)
            if self.meta_share and typeinfo.type_def is None and typeinfo.identity_kind == IdentityKind.BY_NAME:
                type_def = encode_typedef(
                    serializer_type_resolver,
                    typeinfo.cls,
                    include_fields=False,
                    typeinfo=typeinfo,
                )
                typeinfo.type_def = type_def
                typeinfo.local_header_hash = type_def.header_hash

        return typeinfo

    def _subclass_serializer_type(self, cls):
        for base in getattr(cls, "__mro__", ()):
            typeinfo = self._types_info.get(base)
            if typeinfo is not None and typeinfo.serializer is not None and typeinfo.serializer.support_subclass():
                return type(typeinfo.serializer)
        return None

    def _create_serializer(self, cls):
        serializer_type_resolver = self._actual_type_resolver
        use_default_policy = serializer_type_resolver.policy is DEFAULT_POLICY
        # Check if it's a Union type first
        origin = typing.get_origin(cls) if hasattr(typing, "get_origin") else getattr(cls, "__origin__", None)
        if origin is typing.Union:
            # Extract alternative types from Union
            args = typing.get_args(cls) if hasattr(typing, "get_args") else getattr(cls, "__args__", ())
            # Filter out NoneType as it's handled separately via ref tracking
            alternative_types = [arg for arg in args if arg is not type(None)]
            if len(alternative_types) == 0:
                # Union with only None is equivalent to NoneType
                return NoneSerializer(serializer_type_resolver)
            elif len(alternative_types) == 1:
                # Optional[T] should use the serializer for T
                return self.get_serializer(alternative_types[0])
            else:
                # Real union with multiple alternatives
                return UnionSerializer(serializer_type_resolver, cls, alternative_types)

        serializer_cls = self._subclass_serializer_type(cls)
        if serializer_cls is not None:
            serializer = serializer_cls(serializer_type_resolver, cls)
        else:
            if not self.xlang:
                serializer = _create_container_subclass_serializer(serializer_type_resolver, cls)
                if serializer is not None:
                    return serializer
            if cls is types.FunctionType:
                # Use FunctionSerializer for function types (including lambdas)
                serializer = FunctionSerializer(serializer_type_resolver, cls)
            elif dataclasses.is_dataclass(cls):
                # lazy create serializer to handle nested struct fields.
                from pyfory.struct import DataClassStubSerializer

                serializer = DataClassStubSerializer(serializer_type_resolver, cls)
            elif issubclass(cls, enum.Enum):
                serializer = EnumSerializer(serializer_type_resolver, cls)
            elif ("builtin_function_or_method" in str(cls) or "cython_function_or_method" in str(cls)) and "<locals>" not in str(cls):
                serializer = NativeFuncMethodSerializer(serializer_type_resolver, cls)
            elif cls is type(self.initialize):
                # Handle bound method objects
                serializer = MethodSerializer(serializer_type_resolver, cls)
            elif cls in (staticmethod, classmethod):
                serializer = _StaticOrClassMethodSerializer(serializer_type_resolver, cls)
            elif issubclass(cls, type):
                # Handle Python type objects and metaclass such as numpy._DTypeMeta(i.e. np.dtype)
                serializer = TypeSerializer(serializer_type_resolver, cls)
            elif cls is array.array:
                # Handle array.array objects with DynamicPyArraySerializer
                # Note: This will use DynamicPyArraySerializer for all array.array objects
                serializer = DynamicPyArraySerializer(serializer_type_resolver, cls)
            elif (hasattr(cls, "__reduce__") and cls.__reduce__ is not object.__reduce__) or (
                hasattr(cls, "__reduce_ex__") and cls.__reduce_ex__ is not object.__reduce_ex__
            ):
                # Use ReduceSerializer for objects that have custom __reduce__ or __reduce_ex__ methods
                # This has higher precedence than StatefulSerializer and ObjectSerializer
                # Only use it for objects with custom reduce methods, not default ones from the object
                serializer = ReduceSerializer(serializer_type_resolver, cls)
            elif hasattr(cls, "__getstate__") and hasattr(cls, "__setstate__"):
                # Use StatefulSerializer for objects that support __getstate__ and __setstate__
                serializer_cls = _DefaultPolicyStatefulSerializer if use_default_policy else StatefulSerializer
                serializer = serializer_cls(serializer_type_resolver, cls)
            elif not self.xlang and issubclass(cls, tuple) and hasattr(cls, "_fields"):
                serializer = NamedTupleSerializer(serializer_type_resolver, cls)
            elif hasattr(cls, "__dict__") or hasattr(cls, "__slots__"):
                serializer_cls = _DefaultPolicyObjectSerializer if use_default_policy else ObjectSerializer
                serializer = serializer_cls(serializer_type_resolver, cls)
            else:
                # c-extension types will go to here
                serializer = UnsupportedSerializer(serializer_type_resolver, cls)
        return serializer

    def is_registered_by_name(self, cls):
        cls = normalize_fory_type(cls)
        typeinfo = self._types_info.get(cls)
        if typeinfo is None or not typeinfo.is_registered:
            return False
        return typeinfo.identity_kind == IdentityKind.BY_NAME

    def is_registered_by_id(self, cls=None, type_id=None, user_type_id=NO_USER_TYPE_ID):
        if cls is not None:
            cls = normalize_fory_type(cls)
            typeinfo = self._types_info.get(cls)
            if typeinfo is None or not typeinfo.is_registered:
                return False
            return typeinfo.identity_kind == IdentityKind.BY_ID
        else:
            if type_id is None:
                return False
            if is_typed_user_type(type_id) or (type_id == TypeId.COMPATIBLE_STRUCT and user_type_id not in {None, NO_USER_TYPE_ID}):
                if user_type_id in {None, NO_USER_TYPE_ID}:
                    return False
                return user_type_id in self._user_type_id_to_type_info
            return type_id in self._type_id_to_type_info

    def get_registered_name(self, cls):
        cls = normalize_fory_type(cls)
        typeinfo = self._types_info.get(cls)
        assert typeinfo is not None, f"{cls} not registered"
        return typeinfo.decode_namespace(), typeinfo.decode_typename()

    def get_registered_id(self, cls):
        cls = normalize_fory_type(cls)
        typeinfo = self._types_info.get(cls)
        assert typeinfo is not None, f"{cls} not registered"
        return typeinfo.type_id

    def get_registered_user_type_id(self, cls):
        cls = normalize_fory_type(cls)
        typeinfo = self._types_info.get(cls)
        assert typeinfo is not None, f"{cls} not registered"
        return typeinfo.user_type_id

    def get_registered_type_ids(self, cls):
        cls = normalize_fory_type(cls)
        typeinfo = self._types_info.get(cls)
        assert typeinfo is not None, f"{cls} not registered"
        return typeinfo.type_id, typeinfo.user_type_id

    def _load_metabytes_to_type_info(self, ns_metabytes, type_metabytes):
        typeinfo = self._ns_type_to_type_info.get((ns_metabytes, type_metabytes))
        if typeinfo is not None:
            return typeinfo
        ns = ns_metabytes.decode(self.namespace_decoder)
        typename = type_metabytes.decode(self.typename_decoder)
        # the hash computed between languages may be different.
        typeinfo = self._named_type_to_type_info.get((ns, typename))
        if typeinfo is None and typename and not self.strict:
            alt_typename = typename[0].upper() + typename[1:]
            typeinfo = self._named_type_to_type_info.get((ns, alt_typename))
        if typeinfo is not None:
            self._cache_wire_type_info(ns_metabytes, type_metabytes, typeinfo)
            return typeinfo
        if self.strict:
            name = ns + "." + typename if ns else typename
            raise TypeUnregisteredError(f"{name} not registered")
        cls = load_class(ns + "#" + typename, policy=self.policy)
        typeinfo = self.get_type_info(cls)
        self._cache_wire_type_info(ns_metabytes, type_metabytes, typeinfo)
        return typeinfo

    def _cache_wire_type_info(self, ns_metabytes, type_metabytes, typeinfo):
        # Canonical app registrations populate this map directly. Bound only
        # extra wire spellings resolved from input.
        if len(self._ns_type_to_type_info) < len(self._named_type_to_type_info) + _MAX_WIRE_TYPE_INFO_ALIASES:
            self._ns_type_to_type_info[(ns_metabytes, type_metabytes)] = typeinfo

    def write_type_info(self, write_context, typeinfo):
        buffer = write_context.buffer
        if typeinfo.dynamic_type:
            return
        type_id = typeinfo.type_id
        buffer.write_uint8(type_id)
        if type_id == TypeId.COMPATIBLE_STRUCT:
            self.write_shared_type_meta(write_context, typeinfo)
            return
        if is_typed_user_type(type_id):
            if typeinfo.user_type_id in {None, NO_USER_TYPE_ID}:
                raise TypeError(f"user_type_id required for type_id {type_id}")
            buffer.write_var_uint32(typeinfo.user_type_id)
            return
        if TypeId.is_namespaced_type(type_id):
            if self.meta_share:
                self.write_shared_type_meta(write_context, typeinfo)
            else:
                write_context.meta_string_writer.write_encoded_meta_string(buffer, typeinfo.namespace_bytes)
                write_context.meta_string_writer.write_encoded_meta_string(buffer, typeinfo.typename_bytes)

    @staticmethod
    def _is_skip_target(expected_typeinfo) -> bool:
        if expected_typeinfo is None:
            return False
        from pyfory.struct import UnknownStruct

        return expected_typeinfo.cls is UnknownStruct

    @staticmethod
    def _is_compatible_target_cls(actual_cls, expected_cls) -> bool:
        if actual_cls is expected_cls:
            return True
        return isinstance(actual_cls, type) and isinstance(expected_cls, type) and issubclass(actual_cls, expected_cls)

    def _matches_expected_non_evolving_kind(self, wire_type_id, expected_typeinfo) -> bool:
        if is_enum_type(wire_type_id):
            return isinstance(expected_typeinfo.cls, type) and issubclass(expected_typeinfo.cls, Enum)
        if is_struct_type(wire_type_id):
            return is_struct_type(expected_typeinfo.type_id)
        if is_ext_type(wire_type_id):
            return is_ext_type(expected_typeinfo.type_id)
        if is_union_type(wire_type_id):
            return is_union_type(expected_typeinfo.type_id)
        return False

    def _resolve_unbound_non_evolving_type_info(self, type_id, expected_typeinfo):
        if expected_typeinfo is None:
            raise TypeUnregisteredError(f"Unregistered type id {type_id} requires a declared target type")
        if self._is_skip_target(expected_typeinfo):
            if type_id == TypeId.ENUM:
                return self._get_nonexist_enum_type_info()
            raise TypeUnregisteredError(f"Cannot skip non-evolving UNBOUND type id {type_id}")
        if self._matches_expected_non_evolving_kind(type_id, expected_typeinfo):
            if expected_typeinfo.serializer is None:
                self._set_type_info(expected_typeinfo)
            return expected_typeinfo
        raise TypeError(f"Wire type id {type_id} is incompatible with declared target {expected_typeinfo.cls}")

    def _resolve_typed_user_type_info(self, type_id, user_type_id, expected_typeinfo):
        reg = self._user_type_id_to_type_info.get(user_type_id)
        if expected_typeinfo is None:
            if reg is not None:
                if reg.serializer is None:
                    self._set_type_info(reg)
                return reg
            if type_id == TypeId.TYPED_ENUM:
                return self._get_nonexist_enum_type_info()
            raise TypeUnregisteredError(f"type id {type_id} (user {user_type_id}) not registered")
        if self._is_skip_target(expected_typeinfo):
            if reg is not None:
                if reg.serializer is None:
                    self._set_type_info(reg)
                return reg
            if type_id == TypeId.TYPED_ENUM:
                return self._get_nonexist_enum_type_info()
            raise TypeUnregisteredError(f"type id {type_id} (user {user_type_id}) not registered")
        if reg is not None:
            if self._is_compatible_target_cls(reg.cls, expected_typeinfo.cls):
                if reg.serializer is None:
                    self._set_type_info(reg)
                return reg
            raise TypeError(f"Registered type {reg.cls} does not match declared target {expected_typeinfo.cls}")
        if self._matches_expected_non_evolving_kind(type_id, expected_typeinfo):
            if expected_typeinfo.serializer is None:
                self._set_type_info(expected_typeinfo)
            return expected_typeinfo
        raise TypeError(f"Wire type id {type_id} (user {user_type_id}) is incompatible with declared target {expected_typeinfo.cls}")

    def _resolve_named_non_meta_share_type_info(self, type_id, ns_metabytes, type_metabytes, expected_typeinfo):
        typeinfo = self._ns_type_to_type_info.get((ns_metabytes, type_metabytes))
        ns = None
        typename = None
        if typeinfo is None:
            ns = ns_metabytes.decode(self.namespace_decoder)
            typename = type_metabytes.decode(self.typename_decoder)
            typeinfo = self._named_type_to_type_info.get((ns, typename))
            cache_alias = True
            if typeinfo is None and not self.strict:
                if typename:
                    alt_typename = typename[0].upper() + typename[1:]
                    typeinfo = self._named_type_to_type_info.get((ns, alt_typename))
                if typeinfo is None and not ns and "." in typename:
                    split_ns, split_typename = typename.rsplit(".", 1)
                    typeinfo = self._named_type_to_type_info.get((split_ns, split_typename))
                    if typeinfo is None:
                        ns, typename = split_ns, split_typename
                if typeinfo is None and typename:
                    matches = [info for (reg_ns, reg_typename), info in self._named_type_to_type_info.items() if reg_typename == typename]
                    if len(matches) == 1:
                        typeinfo = matches[0]
                        cache_alias = False
            if typeinfo is not None and cache_alias:
                self._cache_wire_type_info(ns_metabytes, type_metabytes, typeinfo)
        if typeinfo is not None:
            if typeinfo.serializer is None:
                self._set_type_info(typeinfo)
            if expected_typeinfo is None or self._is_skip_target(expected_typeinfo):
                return typeinfo
            if self._is_compatible_target_cls(typeinfo.cls, expected_typeinfo.cls):
                return typeinfo
            raise TypeError(f"Registered type {typeinfo.cls} does not match declared target {expected_typeinfo.cls}")
        if expected_typeinfo is not None:
            if self._is_skip_target(expected_typeinfo):
                if type_id == TypeId.NAMED_ENUM:
                    return self._get_nonexist_enum_type_info()
            elif self._matches_expected_non_evolving_kind(type_id, expected_typeinfo):
                if expected_typeinfo.serializer is None:
                    self._set_type_info(expected_typeinfo)
                return expected_typeinfo
            else:
                raise TypeError(f"Wire type id {type_id} is incompatible with declared target {expected_typeinfo.cls}")
        if not self.strict and not self.xlang:
            cls = load_class((ns or "") + "#" + (typename or ""), policy=self.policy)
            typeinfo = self.get_type_info(cls)
            self._cache_wire_type_info(ns_metabytes, type_metabytes, typeinfo)
            return typeinfo
        if type_id == TypeId.NAMED_ENUM:
            return self._get_nonexist_enum_type_info()
        name = ns + "." + typename if ns else typename
        raise TypeUnregisteredError(f"{name} not registered")

    def read_type_info(self, read_context, expected_typeinfo=None):
        buffer = read_context.buffer
        type_id = buffer.read_uint8()
        if type_id == TypeId.COMPATIBLE_STRUCT:
            return self.read_shared_type_meta(
                read_context,
                type_id=type_id,
                expected_typeinfo=expected_typeinfo,
            )
        if TypeId.is_namespaced_type(type_id):
            if self.meta_share:
                return self.read_shared_type_meta(
                    read_context,
                    type_id=type_id,
                    expected_typeinfo=expected_typeinfo,
                )
            ns_metabytes = read_context.meta_string_reader.read_encoded_meta_string(buffer)
            type_metabytes = read_context.meta_string_reader.read_encoded_meta_string(buffer)
            return self._resolve_named_non_meta_share_type_info(type_id, ns_metabytes, type_metabytes, expected_typeinfo)
        if is_typed_user_type(type_id):
            user_type_id = buffer.read_var_uint32()
            return self._resolve_typed_user_type_info(type_id, user_type_id, expected_typeinfo)
        if is_unbound_user_type(type_id):
            return self._resolve_unbound_non_evolving_type_info(type_id, expected_typeinfo)
        if expected_typeinfo is not None:
            if expected_typeinfo.type_id == type_id and not expected_typeinfo.is_registered:
                return expected_typeinfo
            if is_user_type(expected_typeinfo.type_id) and not self._is_skip_target(expected_typeinfo):
                raise TypeError(f"Expected target {expected_typeinfo.cls}, got wire type_id {type_id}")
        return self.get_type_info_by_id(type_id)

    def get_type_info_by_id(self, type_id, user_type_id=NO_USER_TYPE_ID):
        """Get typeinfo by type_id. Never returns None.

        For unknown ENUM types, returns NonExistEnum typeinfo.
        For other unknown types, raises TypeUnregisteredError.
        """
        if is_typed_user_type(type_id) or (type_id == TypeId.COMPATIBLE_STRUCT and user_type_id not in {None, NO_USER_TYPE_ID}):
            if user_type_id in {None, NO_USER_TYPE_ID}:
                raise TypeUnregisteredError(f"type id {type_id} missing user_type_id")
            typeinfo = self._user_type_id_to_type_info.get(user_type_id)
        else:
            typeinfo = self._type_id_to_type_info.get(type_id)
        if typeinfo is not None:
            if typeinfo.serializer is None:
                self._set_type_info(typeinfo)
            return typeinfo
        if type_id in (TypeId.ENUM, TypeId.TYPED_ENUM):
            return self._get_nonexist_enum_type_info()
        raise TypeUnregisteredError(f"type id {type_id} (user {user_type_id}) not registered")

    def _get_nonexist_enum_type_info(self):
        """Get or create TypeInfo for NonExistEnum to handle unknown enum types."""
        from pyfory.serializer import NonExistEnum, NonExistEnumSerializer

        typeinfo = self._types_info.get(NonExistEnum)
        if typeinfo is None:
            serializer = NonExistEnumSerializer(self._actual_type_resolver)
            typeinfo = TypeInfo(NonExistEnum, TypeId.ENUM, NO_USER_TYPE_ID, serializer, None, None, False)
            self._types_info[NonExistEnum] = typeinfo
            self._index_python_type(NonExistEnum)
        return typeinfo

    def get_type_info_by_name(self, namespace, typename):
        """Get typeinfo by namespace and typename."""
        return self._named_type_to_type_info.get((namespace, typename))

    def _get_type_by_python_name(self, module, qualname):
        """Return an already registered Python class without importing attacker-selected code."""
        if self._python_name_to_type is None:
            return None
        cls = self._python_name_to_type.get((module, qualname))
        return None if cls is _AMBIGUOUS_PYTHON_TYPE else cls

    def get_meta_compressor(self):
        return self.meta_compressor

    def write_shared_type_meta(self, write_context, typeinfo):
        """Write shared type meta information."""
        buffer = write_context.buffer
        meta_context = write_context.meta_share_context
        assert meta_context is not None, "Meta share write context must be set when compatible mode is enabled"
        type_key = typeinfo._target_key
        index = meta_context.class_map.get(type_key)
        if index is not None:
            buffer.write_var_uint32((index << 1) | 1)
            return
        index = len(meta_context.class_map)
        meta_context.class_map[type_key] = index
        buffer.write_var_uint32(index << 1)
        type_def = typeinfo.type_def
        if type_def is None:
            self._set_type_info(typeinfo)
            type_def = typeinfo.type_def
        buffer.write_bytes(type_def.encoded)

    def _write_unknown_struct_type_info(self, write_context, type_def):
        """Write value-owned Struct metadata for the fixed UnknownStruct class."""
        if type_def.type_id != TypeId.COMPATIBLE_STRUCT:
            raise TypeError("UnknownStruct requires a shared Struct TypeDef")
        encoded = type_def.encoded
        if type(encoded) is not bytes or len(encoded) < 8:
            raise TypeError("UnknownStruct requires an encoded TypeDef")
        meta_context = write_context.meta_share_context
        if meta_context is None:
            raise TypeError("UnknownStruct requires compatible metadata sharing")
        buffer = write_context.buffer
        buffer.write_uint8(type_def.type_id)
        index = meta_context.class_map.get(type_def)
        if index is not None:
            buffer.write_var_uint32((index << 1) | 1)
            return
        index = len(meta_context.class_map)
        meta_context.class_map[type_def] = index
        buffer.write_var_uint32(index << 1)
        buffer.write_bytes(encoded)

    def read_shared_type_meta(self, read_context, type_id=None, expected_typeinfo=None):
        """Read shared type meta information."""
        buffer = read_context.buffer
        meta_context = read_context.meta_share_context
        assert meta_context is not None, "Meta share read context must be set when compatible mode is enabled"
        if type_id is None:
            type_id = buffer.read_uint8()
        index_marker = buffer.read_var_uint32()
        is_ref = (index_marker & 1) == 1
        index = index_marker >> 1
        if is_ref:
            slot = meta_context.read_type_infos[index]
            if expected_typeinfo is None:
                if slot.type_def is not None and slot.type_def.identity_kind == IdentityKind.UNBOUND:
                    raise TypeUnregisteredError("Unregistered UNBOUND type cannot be deserialized without a target type")
                if not slot.is_registered and slot.type_def is not None and not self._is_skip_target(slot):
                    return self._resolve_non_unbound_typedef_for_target(slot.type_def, None)
                return slot
            if slot._target_key is expected_typeinfo._target_key:
                return slot
            return self._resolve_meta_backref_slow(slot, expected_typeinfo)
        typeinfo = self._read_and_build_type_info(buffer, expected_typeinfo)
        meta_context.read_type_infos.append(typeinfo)
        return typeinfo

    def _resolve_meta_backref_slow(self, slot, expected_typeinfo):
        if expected_typeinfo.local_header_hash != 0 and slot.local_header_hash == expected_typeinfo.local_header_hash:
            return expected_typeinfo
        if slot.local_header_hash != 0:
            adapted = expected_typeinfo.get_adapted_type_info(slot.local_header_hash)
            if adapted is not None:
                return adapted
        if slot.type_def is not None:
            if slot.type_def.identity_kind == IdentityKind.UNBOUND:
                return self._resolve_unbound_typedef_for_target(slot.type_def, expected_typeinfo)
            return self._resolve_non_unbound_typedef_for_target(slot.type_def, expected_typeinfo)
        if self._is_skip_target(expected_typeinfo) or self._is_compatible_target_cls(slot.cls, expected_typeinfo.cls):
            return slot
        raise TypeError("Type metadata owner does not match the declared type")

    def _build_type_info_from_typedef(self, type_def, target_cls=None, is_registered=False, target_key=None, type_hints_override=None):
        """Build TypeInfo from TypeDef using TypeDef's create_serializer method."""
        cls = target_cls if target_cls is not None else type_def.cls
        serializer = type_def.create_serializer(self._actual_type_resolver, target_cls=cls, type_hints_override=type_hints_override)
        ns_metastr = self.namespace_encoder.encode(type_def.namespace or "")
        ns_meta_bytes = self.shared_registry.get_encoded_meta_string(ns_metastr)
        type_metastr = self.typename_encoder.encode(type_def.typename or "")
        type_meta_bytes = self.shared_registry.get_encoded_meta_string(type_metastr)
        return TypeInfo(
            cls,
            type_def.type_id,
            type_def.user_type_id,
            serializer,
            ns_meta_bytes,
            type_meta_bytes,
            False,
            type_def,
            identity_kind=type_def.identity_kind,
            is_registered=is_registered,
            local_header_hash=type_def.header_hash,
            target_key=cls if target_key is None else target_key,
            type_hints_override=type_hints_override,
        )

    def _local_type_info_for_typedef(self, type_def):
        if type_def.identity_kind == IdentityKind.BY_NAME:
            type_info = self.get_type_info_by_name(type_def.namespace, type_def.typename)
            if type_info is not None and type_info.type_id != type_def.type_id:
                raise ValueError("TypeDef kind does not match registered type metadata")
            return type_info
        if type_def.identity_kind == IdentityKind.BY_ID:
            if type_def.user_type_id not in {None, NO_USER_TYPE_ID}:
                type_info = self._user_type_id_to_type_info.get(type_def.user_type_id)
                if type_info is not None and type_info.type_id != type_def.type_id:
                    raise ValueError("TypeDef kind does not match registered type metadata")
                return type_info
        return None

    def _bind_local_type_def(self, type_def, type_info):
        type_def.cls = type_info.cls
        if type_def.identity_kind != IdentityKind.BY_NAME:
            type_def.namespace = type_info.decode_namespace()
            type_def.typename = type_info.decode_typename()

    def _remote_type_def_key(self, type_def):
        if type_def.identity_kind == IdentityKind.BY_NAME:
            return (type_def.namespace or "", type_def.typename)
        if type_def.identity_kind == IdentityKind.BY_ID:
            return type_def.user_type_id
        return None

    def _type_def_cache_key(self, type_key):
        versions_for_type = self._remote_schema_versions_by_type.get(type_key, 0)
        accepted_type_count = len(self._remote_schema_versions_by_type)
        if versions_for_type == 0:
            # This owner persists across roots. Bound new logical remote types
            # before any checked metadata or quota state can be published.
            if accepted_type_count >= _MAX_REMOTE_TYPE_DEF_KEYS:
                return None
            accepted_type_count += 1
        max_schema_versions_per_type = self.config.max_schema_versions_per_type
        if versions_for_type >= max_schema_versions_per_type:
            return None
        max_average_schema_versions_per_type = self.config.max_average_schema_versions_per_type
        if (
            self._total_accepted_schema_versions >= MIN_REMOTE_TYPE_DEF_LIMIT
            and self._total_accepted_schema_versions // accepted_type_count >= max_average_schema_versions_per_type
        ):
            return None
        return type_key

    def _remote_type_def_cache_key(self, type_def):
        key = self._remote_type_def_key(type_def)
        if key is None:
            return None
        return self._type_def_cache_key(key)

    def _record_remote_type_def(self, type_key):
        versions_for_type = self._remote_schema_versions_by_type.get(type_key, 0)
        self._remote_schema_versions_by_type[type_key] = versions_for_type + 1
        self._total_accepted_schema_versions += 1

    def _adapt_typedef_to_target(self, type_def, expected_typeinfo, cache_in_l2: bool = True):
        if self._is_skip_target(expected_typeinfo):
            from pyfory.struct import UnknownStruct

            if not is_field_bearing_typedef_kind(type_def.type_id):
                if type_def.type_id == TypeId.NAMED_ENUM:
                    return self._get_nonexist_enum_type_info()
                raise TypeUnregisteredError(f"Cannot skip non-evolving TypeDef kind {type_def.type_id}")
            adapted = self._build_type_info_from_typedef(type_def, target_cls=UnknownStruct, is_registered=False, target_key=UnknownStruct)
            if cache_in_l2:
                expected_typeinfo.cache_adapted_type_info(type_def.header_hash, adapted, MAX_ANONYMOUS_SCHEMA_VERSIONS)
            return adapted
        if not is_field_bearing_typedef_kind(type_def.type_id):
            if self._matches_expected_non_evolving_kind(type_def.type_id, expected_typeinfo):
                if expected_typeinfo.serializer is None:
                    self._set_type_info(expected_typeinfo)
                if cache_in_l2:
                    expected_typeinfo.cache_adapted_type_info(type_def.header_hash, expected_typeinfo, self.config.max_schema_versions_per_type)
                return expected_typeinfo
            raise TypeError(f"TypeDef kind {type_def.type_id} is incompatible with declared target {expected_typeinfo.cls}")
        if not is_struct_type(expected_typeinfo.type_id):
            raise TypeError(f"COMPATIBLE_STRUCT cannot be adapted to non-struct target {expected_typeinfo.cls}")
        if expected_typeinfo.serializer is None or expected_typeinfo.type_def is None:
            self._set_type_info(expected_typeinfo)
        # Isomorphic Fast-Path Promotion: when field layouts match identically
        # (e.g., asymmetric registration), reuse the target's direct serializer.
        if expected_typeinfo.type_def is not None and type_def.is_isomorphic_to(expected_typeinfo.type_def):
            serializer = expected_typeinfo.serializer
        else:
            serializer = type_def.create_serializer(
                self._actual_type_resolver,
                target_cls=expected_typeinfo.cls,
                type_hints_override=expected_typeinfo._type_hints_override,
            )
        adapted = TypeInfo(
            expected_typeinfo.cls,
            type_def.type_id,
            type_def.user_type_id,
            serializer,
            expected_typeinfo.namespace_bytes,
            expected_typeinfo.typename_bytes,
            False,
            type_def,
            identity_kind=type_def.identity_kind,
            is_registered=False,
            local_header_hash=type_def.header_hash,
            target_key=expected_typeinfo._target_key,
            type_hints_override=expected_typeinfo._type_hints_override,
        )
        if cache_in_l2:
            expected_typeinfo.cache_adapted_type_info(type_def.header_hash, adapted, self.config.max_schema_versions_per_type)
        return adapted

    def _resolve_unbound_typedef_for_target(self, type_def, expected_typeinfo):
        if expected_typeinfo is None:
            raise TypeUnregisteredError("Unregistered UNBOUND type cannot be deserialized without a target type")
        hash_key = type_def.header_hash
        if expected_typeinfo.local_header_hash != 0 and expected_typeinfo.local_header_hash == hash_key:
            return expected_typeinfo
        adapted = expected_typeinfo.get_adapted_type_info(hash_key)
        if adapted is not None:
            return adapted
        if self._is_skip_target(expected_typeinfo):
            can_cache = self._anonymous_schema_versions < MAX_ANONYMOUS_SCHEMA_VERSIONS
            if can_cache:
                self._anonymous_schema_versions += 1
            return self._adapt_typedef_to_target(type_def, expected_typeinfo, cache_in_l2=can_cache)
        type_key = self._type_def_cache_key(("unbound", expected_typeinfo._target_key))
        adapted = self._adapt_typedef_to_target(type_def, expected_typeinfo, cache_in_l2=type_key is not None)
        if type_key is not None:
            self._record_remote_type_def(type_key)
        return adapted

    def _resolve_existing_type_info_for_target(self, type_info, expected_typeinfo):
        if expected_typeinfo is None:
            return type_info
        if self._is_skip_target(expected_typeinfo):
            if self._is_skip_target(type_info) or type_info.is_registered:
                return type_info
            return self._adapt_typedef_to_target(type_info.type_def, expected_typeinfo, cache_in_l2=True)
        if self._is_skip_target(type_info):
            # Cached UnknownStruct entry for an unregistered BY_ID/BY_NAME wire schema;
            # adapt to the concrete target and store in target's L2 cache.
            return self._adapt_typedef_to_target(type_info.type_def, expected_typeinfo, cache_in_l2=True)
        if self._is_compatible_target_cls(type_info.cls, expected_typeinfo.cls):
            if type_info is not expected_typeinfo and type_info.local_header_hash != 0:
                expected_typeinfo.cache_adapted_type_info(type_info.local_header_hash, type_info, self.config.max_schema_versions_per_type)
            return type_info
        if not expected_typeinfo.is_registered and type_info.type_def is not None and is_field_bearing_typedef_kind(type_info.type_def.type_id):
            return self._adapt_typedef_to_target(type_info.type_def, expected_typeinfo, cache_in_l2=True)
        raise TypeError("Type metadata owner does not match the declared type")

    def _resolve_non_unbound_typedef_for_target(self, type_def, expected_typeinfo):
        hash_key = type_def.header_hash
        existing = self._local_type_info_by_hash.get(hash_key)
        if existing is not None:
            return self._resolve_existing_type_info_for_target(existing, expected_typeinfo)
        existing = self._meta_shared_type_info.get(hash_key)
        if existing is not None:
            return self._resolve_existing_type_info_for_target(existing, expected_typeinfo)
        return self._bind_and_build_non_unbound_typedef(type_def, hash_key, expected_typeinfo)

    def _read_and_build_type_info(self, buffer, expected_typeinfo=None):
        """Read TypeDef inline from buffer and build TypeInfo.

        Used for streaming meta share where TypeDef is written inline.
        """
        header = buffer.read_int64()
        hash_key = _typedef_hash_key(header)
        if expected_typeinfo is not None:
            if expected_typeinfo.local_header_hash == hash_key and hash_key != 0:
                # L0 local target hit: single integer compare skips body with zero lookup/parse/quota.
                skip_typedef(buffer, header)
                return expected_typeinfo
            adapted = expected_typeinfo.get_adapted_type_info(hash_key)
            if adapted is not None:
                # L2 per-target adapted cache hit.
                skip_typedef(buffer, header)
                return adapted
        type_info = self._local_type_info_by_hash.get(hash_key)
        if type_info is not None:
            skip_typedef(buffer, header)
            return self._resolve_existing_type_info_for_target(type_info, expected_typeinfo)
        type_info = self._meta_shared_type_info.get(hash_key)
        if type_info is not None:
            # L1 checked remote cache hit for BY_ID/BY_NAME. The top 52 bits are
            # the protocol identity; low 12 bits only size and skip the current frame.
            skip_typedef(buffer, header)
            return self._resolve_existing_type_info_for_target(type_info, expected_typeinfo)
        unbound_type_def = self._checked_unbound_type_defs.get(hash_key)
        if unbound_type_def is not None:
            # L1 checked remote cache hit for UNBOUND. Target-independent TypeDef
            # never binds globally; resolve against the current site's target.
            skip_typedef(buffer, header)
            return self._resolve_unbound_typedef_for_target(unbound_type_def, expected_typeinfo)
        return self._read_uncached_type_info(buffer, header, expected_typeinfo)

    def _read_uncached_type_info(self, buffer, header, expected_typeinfo=None):
        hash_key = _typedef_hash_key(header)
        type_def = decode_typedef(buffer, self, header=header)
        if type_def.identity_kind == IdentityKind.UNBOUND:
            if expected_typeinfo is None:
                raise TypeUnregisteredError("Unregistered UNBOUND type cannot be deserialized without a target type")
            if self._is_skip_target(expected_typeinfo):
                can_cache = self._anonymous_schema_versions < MAX_ANONYMOUS_SCHEMA_VERSIONS
                if can_cache:
                    self._anonymous_schema_versions += 1
                    self._checked_unbound_type_defs[hash_key] = type_def
                return self._adapt_typedef_to_target(type_def, expected_typeinfo, cache_in_l2=can_cache)
            if expected_typeinfo.type_def is None:
                self._set_type_info(expected_typeinfo)
            if expected_typeinfo.local_header_hash == hash_key and hash_key != 0:
                return expected_typeinfo
            type_key = self._type_def_cache_key(("unbound", expected_typeinfo._target_key))
            adapted = self._adapt_typedef_to_target(type_def, expected_typeinfo, cache_in_l2=type_key is not None)
            if type_key is not None:
                self._checked_unbound_type_defs[hash_key] = type_def
                self._record_remote_type_def(type_key)
            return adapted
        return self._bind_and_build_non_unbound_typedef(type_def, hash_key, expected_typeinfo)

    def _bind_and_build_non_unbound_typedef(self, type_def, hash_key, expected_typeinfo=None):
        local_type_info = self._local_type_info_for_typedef(type_def)
        if local_type_info is not None:
            if local_type_info.type_def is None:
                self._set_type_info(local_type_info)
            if expected_typeinfo is not None and not self._is_skip_target(expected_typeinfo):
                if not self._is_compatible_target_cls(local_type_info.cls, expected_typeinfo.cls):
                    if not expected_typeinfo.is_registered and is_field_bearing_typedef_kind(type_def.type_id):
                        type_key = self._remote_type_def_cache_key(type_def)
                        adapted = self._adapt_typedef_to_target(type_def, expected_typeinfo, cache_in_l2=type_key is not None)
                        if type_key is not None:
                            self._record_remote_type_def(type_key)
                        return adapted
                    raise TypeError("Type metadata owner does not match the declared type")
            if local_type_info.local_header_hash == hash_key and hash_key != 0:
                # Registration owns this expected local schema. It is not a
                # validated remote entry and must not enter the persistent cache.
                self._local_type_info_by_hash[hash_key] = local_type_info
                if (
                    expected_typeinfo is not None
                    and not self._is_skip_target(expected_typeinfo)
                    and local_type_info._target_key is not expected_typeinfo._target_key
                ):
                    expected_typeinfo.cache_adapted_type_info(hash_key, local_type_info, self.config.max_schema_versions_per_type)
                return local_type_info
            type_key = self._remote_type_def_cache_key(type_def)
            self._bind_local_type_def(type_def, local_type_info)
            type_info = self._build_type_info_from_typedef(type_def, target_cls=local_type_info.cls, is_registered=True)
            if type_key is not None:
                self._meta_shared_type_info[hash_key] = type_info
                self._record_remote_type_def(type_key)
                if expected_typeinfo is not None and not self._is_skip_target(expected_typeinfo) and type_info is not expected_typeinfo:
                    expected_typeinfo.cache_adapted_type_info(hash_key, type_info, self.config.max_schema_versions_per_type)
            return type_info

        # Wire BY_ID / BY_NAME is NOT registered locally.
        if not is_field_bearing_typedef_kind(type_def.type_id):
            if expected_typeinfo is not None and not self._is_skip_target(expected_typeinfo):
                type_key = self._remote_type_def_cache_key(type_def)
                adapted = self._adapt_typedef_to_target(type_def, expected_typeinfo, cache_in_l2=type_key is not None)
                if type_key is not None:
                    self._record_remote_type_def(type_key)
                return adapted
            if type_def.type_id == TypeId.NAMED_ENUM:
                return self._get_nonexist_enum_type_info()
            name = type_def.namespace + "." + type_def.typename if type_def.namespace else type_def.typename
            raise ValueError(f"TypeDef {name} is not registered")

        from pyfory.struct import UnknownStruct

        type_key = self._remote_type_def_cache_key(type_def)
        # Compatible metadata authorizes only this fixed framework owner for dynamic
        # sites; it never loads or manufactures the sender-named Python class.
        type_def.cls = UnknownStruct
        unknown_info = self._build_type_info_from_typedef(type_def, target_cls=UnknownStruct, is_registered=False, target_key=UnknownStruct)
        if type_key is not None:
            self._meta_shared_type_info[hash_key] = unknown_info
            self._record_remote_type_def(type_key)
        if expected_typeinfo is None or self._is_skip_target(expected_typeinfo):
            return unknown_info
        return self._adapt_typedef_to_target(type_def, expected_typeinfo, cache_in_l2=type_key is not None)
