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
import builtins
import dataclasses
import decimal
import importlib
import inspect
import marshal
import os
import pickle
import struct
import sys
import types
from typing import Tuple

from pyfory.error import TypeUnregisteredError
from pyfory.serialization import Buffer
from pyfory.resolver import NULL_FLAG, NOT_NULL_VALUE_FLAG
from pyfory.policy import DEFAULT_POLICY
from pyfory.type_util import (
    _is_class_static,
    _is_local_class_static,
    _is_local_module_name,
    _is_module_static,
    _resolve_static_module_attr,
    _resolve_static_module_qualname,
)

try:
    import numpy as np
except ImportError:
    np = None

from pyfory._fory import (
    NOT_NULL_INT64_FLAG,
    BufferObject,
)

_WINDOWS = os.name == "nt"
_REFERENCE_BYTES = struct.calcsize("P")
# Lower-bound shallow owner costs for retained Python objects/tuples/dicts. Field and entry slots
# are charged separately by count below; these are not Fory wire header sizes.
_PY_OBJECT_OWNER_BYTES = 4 * _REFERENCE_BYTES
_TUPLE_OWNER_BYTES = 3 * _REFERENCE_BYTES
_DICT_OWNER_BYTES = 8 * _REFERENCE_BYTES
_SLOTTED_OBJECT_OWNER_BYTES = _PY_OBJECT_OWNER_BYTES
_DICT_BACKED_OBJECT_OWNER_BYTES = _PY_OBJECT_OWNER_BYTES
_INSTANCE_DICT_OWNER_BYTES = _DICT_OWNER_BYTES
_MAX_GRAPH_MEMORY_BYTES = (1 << 63) - 1

from pyfory.serialization import ENABLE_FORY_CYTHON_SERIALIZATION
from pyfory.types import TypeId


def _import_validated_module(policy, module_name, is_local=False):
    policy.validate_module(module_name, is_local=is_local)
    return importlib.import_module(module_name)


def _resolve_validated_module_attr(policy, module_name, attr_name, is_local=False):
    if policy is DEFAULT_POLICY:
        module = _import_validated_module(policy, module_name, is_local=is_local)
        return getattr(module, attr_name)
    module = _import_validated_module(policy, module_name, is_local=_is_local_module_name(module_name))
    return _resolve_static_module_attr(module, attr_name)


def _resolve_validated_module_qualname(policy, module_name, qualname):
    if policy is DEFAULT_POLICY:
        obj = _import_validated_module(policy, module_name, is_local=_is_local_qualname(module_name, qualname))
        for name in qualname.split("."):
            obj = getattr(obj, name)
        return obj
    module = _import_validated_module(policy, module_name, is_local=_is_local_module_name(module_name))
    return _resolve_static_module_qualname(module, qualname, policy)


def _check_non_negative_size(size, kind):
    if size < 0:
        raise ValueError(f"{kind} size {size} must be non-negative")


def _is_local_qualname(module_name, qualname):
    return module_name == "__main__" or "<locals>" in qualname


def _is_local_class(cls):
    return _is_local_qualname(cls.__module__, cls.__qualname__)


def _is_local_receiver(obj):
    cls = obj if isinstance(obj, type) else obj.__class__
    return _is_local_class(cls)


def _is_local_callable(obj):
    if isinstance(obj, type):
        return _is_local_class(obj)
    if isinstance(obj, (types.MethodType, types.BuiltinMethodType)):
        receiver = getattr(obj, "__self__", None)
        if receiver is not None and not inspect.ismodule(receiver):
            return _is_local_receiver(receiver)
    module_name = getattr(obj, "__module__", "")
    qualname = getattr(obj, "__qualname__", getattr(obj, "__name__", ""))
    return _is_local_qualname(module_name, qualname)


def _is_local_receiver_static(obj):
    cls = obj if _is_class_static(obj) else type(obj)
    return _is_local_class_static(cls)


def _is_local_callable_static(obj):
    if _is_class_static(obj):
        return _is_local_class_static(obj)
    obj_type = type(obj)
    if obj_type is types.MethodType or obj_type is types.BuiltinMethodType:
        receiver = object.__getattribute__(obj, "__self__")
        if receiver is not None and not _is_module_static(receiver):
            return _is_local_receiver_static(receiver)
    if (
        obj_type is types.FunctionType
        or obj_type is types.BuiltinFunctionType
        or obj_type is types.MethodDescriptorType
        or obj_type is types.WrapperDescriptorType
    ):
        try:
            module_name = object.__getattribute__(obj, "__module__")
        except AttributeError:
            module_name = ""
        try:
            qualname = object.__getattribute__(obj, "__qualname__")
        except AttributeError:
            qualname = object.__getattribute__(obj, "__name__")
        if type(module_name) is not str or type(qualname) is not str:
            return False
        return _is_local_qualname(module_name, qualname)
    return _is_local_class_static(obj_type)


def _is_bound_method_value_static(obj):
    obj_type = type(obj)
    if obj_type is types.MethodType:
        return True
    if obj_type is types.BuiltinMethodType:
        receiver = object.__getattribute__(obj, "__self__")
        return receiver is not None and not _is_module_static(receiver)
    return False


def _is_bound_method_value(obj):
    if isinstance(obj, types.MethodType):
        return True
    if isinstance(obj, types.BuiltinMethodType):
        receiver = getattr(obj, "__self__", None)
        return receiver is not None and not inspect.ismodule(receiver)
    return False


def _validate_function_value(policy, func, is_local):
    is_class = isinstance(func, type) if policy is DEFAULT_POLICY else _is_class_static(func)
    if is_class:
        policy.validate_class(func, is_local=is_local)
        raise TypeError(f"Function serializer resolved class {func.__module__}.{func.__qualname__}")
    is_method = _is_bound_method_value(func) if policy is DEFAULT_POLICY else _is_bound_method_value_static(func)
    if is_method:
        policy.validate_method(func, is_local=is_local)
        return func
    if not callable(func):
        if policy is not DEFAULT_POLICY:
            raise TypeError("Function serializer resolved non-callable object")
        raise TypeError(f"Function serializer resolved non-callable object {func!r}")
    policy.validate_function(func, is_local=is_local)
    return func


def _authorize_callable_materialization(policy, callable_type, **kwargs):
    if policy is not DEFAULT_POLICY:
        policy.authorize_instantiation(callable_type, **kwargs)


def _require_registered_reduce_type(type_resolver, callable_obj):
    if not isinstance(callable_obj, type):
        raise TypeUnregisteredError("Strict default policy requires a registered concrete reduce type.")
    typeinfo = type_resolver.get_type_info(callable_obj, create=False)
    if typeinfo is None or typeinfo.cls is not callable_obj:
        raise TypeUnregisteredError("Strict default policy requires a registered concrete reduce type.")


def _bind_static_method(obj, method_name):
    cls = obj if isinstance(obj, type) else obj.__class__
    try:
        attr = inspect.getattr_static(obj, method_name)
    except AttributeError as exc:
        raise ValueError(f"Cannot resolve method {method_name!r} safely") from exc

    if isinstance(attr, staticmethod):
        method = attr.__func__
    elif isinstance(attr, classmethod):
        method = types.MethodType(attr.__func__, cls)
    elif isinstance(attr, types.FunctionType):
        method = types.MethodType(attr, obj)
    elif isinstance(attr, (types.MethodType, types.BuiltinMethodType)):
        method = attr
    elif isinstance(attr, (types.MethodDescriptorType, types.WrapperDescriptorType)):
        method = attr.__get__(obj, cls)
    elif callable(attr) and not hasattr(type(attr), "__get__"):
        method = attr
    else:
        raise ValueError(f"Cannot resolve method {method_name!r} safely")
    if not callable(method):
        raise ValueError(f"Resolved method {method_name!r} is not callable")
    return method


def _resolve_validated_bound_method(policy, obj, method_name, is_local):
    if policy is DEFAULT_POLICY:
        return getattr(obj, method_name)
    method = _bind_static_method(obj, method_name)
    policy.validate_method(method, is_local=is_local)
    return method


# Keep the mode switch here instead of inside `_serializer.py`.
# In Cython mode the active hot-path serializer classes, including primitive,
# enum/slice, and collection serializers, must come from `pyfory.serialization`.
# `_serializer.py` and `collection.py` stay pure-Python shims for debugging and
# Python-only execution.
if ENABLE_FORY_CYTHON_SERIALIZATION:
    from pyfory.serialization import (  # noqa: F401 # pylint: disable=unused-import
        Serializer,
        BooleanSerializer,
        ByteSerializer,
        Int16Serializer,
        Int32Serializer,
        Int64Serializer,
        FixedInt32Serializer,
        FixedInt64Serializer,
        Varint32Serializer,
        Varint64Serializer,
        TaggedInt64Serializer,
        Uint8Serializer,
        Uint16Serializer,
        Uint32Serializer,
        VarUint32Serializer,
        Uint64Serializer,
        VarUint64Serializer,
        TaggedUint64Serializer,
        Float32Serializer,
        Float64Serializer,
        Float16Serializer,
        BoolArraySerializer,
        Int8ArraySerializer,
        Int16ArraySerializer,
        Int32ArraySerializer,
        Int64ArraySerializer,
        UInt8ArraySerializer,
        UInt16ArraySerializer,
        UInt32ArraySerializer,
        UInt64ArraySerializer,
        Float16ArraySerializer,
        Float32ArraySerializer,
        Float64ArraySerializer,
        StringSerializer,
        DateSerializer,
        TimestampSerializer,
        DurationSerializer,
        CollectionSerializer,
        ListSerializer,
        TupleSerializer,
        StringArraySerializer,
        SetSerializer,
        MapSerializer,
        EnumSerializer,
        SliceSerializer,
        BFloat16Serializer,
        BFloat16ArraySerializer,
        Numpy1DArraySerializer as _RuntimeNumpy1DArraySerializer,
    )
    from pyfory.union import UnionSerializer  # noqa: F401
else:
    from pyfory._serializer import (  # noqa: F401 # pylint: disable=unused-import
        Serializer,
        BooleanSerializer,
        ByteSerializer,
        Int16Serializer,
        Int32Serializer,
        Int64Serializer,
        FixedInt32Serializer,
        FixedInt64Serializer,
        Varint32Serializer,
        Varint64Serializer,
        TaggedInt64Serializer,
        Uint8Serializer,
        Uint16Serializer,
        Uint32Serializer,
        VarUint32Serializer,
        Uint64Serializer,
        VarUint64Serializer,
        TaggedUint64Serializer,
        Float32Serializer,
        Float64Serializer,
        Float16Serializer,
        BoolArraySerializer,
        Int8ArraySerializer,
        Int16ArraySerializer,
        Int32ArraySerializer,
        Int64ArraySerializer,
        UInt8ArraySerializer,
        UInt16ArraySerializer,
        UInt32ArraySerializer,
        UInt64ArraySerializer,
        Float16ArraySerializer,
        Float32ArraySerializer,
        Float64ArraySerializer,
        BFloat16Serializer,
        BFloat16ArraySerializer,
        StringSerializer,
        DateSerializer,
        TimestampSerializer,
        DurationSerializer,
        EnumSerializer,
        SliceSerializer,
    )
    from pyfory.union import UnionSerializer  # noqa: F401
    from pyfory.collection import (
        CollectionSerializer,
        ListSerializer,
        TupleSerializer,
        StringArraySerializer,
        SetSerializer,
        MapSerializer,
    )

    _RuntimeNumpy1DArraySerializer = None

from pyfory.annotation import (
    BFloat16Array,
    BoolArray,
    Float16Array,
    Float32Array,
    Float64Array,
    Int16Array,
    Int32Array,
    Int64Array,
    Int8Array,
    NDArray,
    PyArray,
    UInt16Array,
    UInt32Array,
    UInt64Array,
    UInt8Array,
    Float16,
    Float32,
    Float64,
    Int8,
    Int16,
    Int32,
    Int64,
    UInt8,
    UInt16,
    UInt32,
    UInt64,
)
from pyfory.utils import is_little_endian


class NoneSerializer(Serializer):
    def __init__(self, type_resolver):
        super().__init__(type_resolver, None)
        self.need_to_write_ref = False

    def write(self, buffer, value):
        pass

    def read(self, buffer):
        return None


_MIN_INT64 = -(1 << 63)
_MAX_INT64 = (1 << 63) - 1
_MAX_SMALL_ZIGZAG = (1 << 63) - 1
_MAX_DECIMAL_MAGNITUDE_BYTES = 10_000
_MAX_DECIMAL_MAGNITUDE_DIGITS = 24_083
_MAX_DECIMAL_SCALE = 10_000
_UINT64_MOD = 1 << 64
_DECIMAL_DIGIT_CHUNK_WIDTH = 1000
_DECIMAL_DIGIT_CHUNK_BASE = 10**_DECIMAL_DIGIT_CHUNK_WIDTH


def _int_to_decimal_digits(magnitude: int):
    # Pure-Python _pydecimal converts ints via str(), which hits Python's
    # int_max_str_digits limit (default 4300) for valid Decimals up to
    # 10,000 bytes (~24,083 digits). Convert in 1,000-digit chunks instead.
    chunks = []
    while magnitude >= _DECIMAL_DIGIT_CHUNK_BASE:
        magnitude, rem = divmod(magnitude, _DECIMAL_DIGIT_CHUNK_BASE)
        chunks.append(f"{rem:0{_DECIMAL_DIGIT_CHUNK_WIDTH}d}")
    chunks.append(str(magnitude))
    chunks.reverse()
    return tuple(int(ch) for ch in "".join(chunks))


def _encode_zigzag64(value: int) -> int:
    return (value << 1) ^ (value >> 63)


def _decode_zigzag64(value: int) -> int:
    return (value >> 1) ^ -(value & 1)


def _can_use_small_decimal_encoding(unscaled: int) -> bool:
    if unscaled < _MIN_INT64 or unscaled > _MAX_INT64:
        return False
    return _encode_zigzag64(unscaled) <= _MAX_SMALL_ZIGZAG


def _decimal_parts(value: decimal.Decimal) -> Tuple[int, int]:
    if not value.is_finite():
        raise ValueError(f"Decimal value must be finite, got {value!r}")
    sign, digits, exponent = value.as_tuple()
    scale = -exponent
    if scale < -_MAX_DECIMAL_SCALE or scale > _MAX_DECIMAL_SCALE:
        raise ValueError(
            f"Decimal scale {scale} is outside supported range [-{_MAX_DECIMAL_SCALE}, {_MAX_DECIMAL_SCALE}]",
        )
    # A 10,000-byte coefficient has at most 24,083 decimal digits. Values at
    # that digit boundary still need the writer's exact bit-length check.
    if len(digits) > _MAX_DECIMAL_MAGNITUDE_DIGITS:
        raise ValueError(
            f"Decimal magnitude with {len(digits)} digits exceeds {_MAX_DECIMAL_MAGNITUDE_BYTES} bytes",
        )
    unscaled = 0
    for digit in digits:
        unscaled = unscaled * 10 + digit
    if sign:
        unscaled = -unscaled
    return scale, unscaled


def _decimal_from_parts(scale: int, unscaled: int) -> decimal.Decimal:
    if unscaled == 0:
        digits = (0,)
        sign = 0
    else:
        sign = 1 if unscaled < 0 else 0
        magnitude = abs(unscaled)
        if magnitude.bit_length() <= 63:
            digits = tuple(int(ch) for ch in str(magnitude))
        else:
            try:
                digits = decimal.Decimal(magnitude).as_tuple().digits
            except ValueError:
                digits = _int_to_decimal_digits(magnitude)
    return decimal.Decimal((sign, digits, -scale))


def _write_decimal_parts(write_context, scale: int, unscaled: int):
    if _can_use_small_decimal_encoding(unscaled):
        write_context.write_varint32(scale)
        header = _encode_zigzag64(unscaled) << 1
        _write_var_uint64(write_context, header)
        return
    magnitude_length = (unscaled.bit_length() + 7) // 8
    if magnitude_length > _MAX_DECIMAL_MAGNITUDE_BYTES:
        raise ValueError(
            f"Decimal magnitude length {magnitude_length} exceeds {_MAX_DECIMAL_MAGNITUDE_BYTES} bytes",
        )
    magnitude = abs(unscaled)
    if magnitude == 0:
        raise ValueError("Zero must use the small decimal encoding")
    magnitude_bytes = magnitude.to_bytes(magnitude_length, "little", signed=False)
    meta = (len(magnitude_bytes) << 1) | (1 if unscaled < 0 else 0)
    write_context.write_varint32(scale)
    _write_var_uint64(write_context, (meta << 1) | 1)
    write_context.write_bytes(magnitude_bytes)


def _write_var_uint64(write_context, value: int):
    try:
        write_context.write_var_uint64(value)
    except OverflowError:
        write_context.write_var_uint64(value - _UINT64_MOD)


def _read_decimal_parts(read_context) -> Tuple[int, int]:
    scale = read_context.read_varint32()
    if scale < -_MAX_DECIMAL_SCALE or scale > _MAX_DECIMAL_SCALE:
        raise ValueError(
            f"Decimal scale {scale} is outside supported range [-{_MAX_DECIMAL_SCALE}, {_MAX_DECIMAL_SCALE}]",
        )
    header = read_context.read_var_uint64()
    if header < 0:
        header += _UINT64_MOD
    if (header & 1) == 0:
        return scale, _decode_zigzag64(header >> 1)
    meta = header >> 1
    sign = meta & 1
    length = meta >> 1
    if length <= 0:
        raise ValueError(f"Invalid decimal magnitude length {length}")
    if length > _MAX_DECIMAL_MAGNITUDE_BYTES:
        raise ValueError(
            f"Decimal magnitude length {length} exceeds {_MAX_DECIMAL_MAGNITUDE_BYTES} bytes",
        )
    magnitude_bytes = read_context.read_bytes(length)
    if magnitude_bytes[-1] == 0:
        raise ValueError("Non-canonical decimal magnitude bytes: trailing zero byte")
    magnitude = int.from_bytes(magnitude_bytes, "little", signed=False)
    if magnitude == 0:
        raise ValueError("Big decimal encoding must not represent zero")
    return scale, -magnitude if sign else magnitude


class DecimalSerializer(Serializer):
    def __init__(self, type_resolver, type_):
        super().__init__(type_resolver, type_)
        self.need_to_write_ref = False
        self.read_data_always_advances = True

    def write(self, write_context, value: decimal.Decimal):
        scale, unscaled = _decimal_parts(value)
        _write_decimal_parts(write_context, scale, unscaled)

    def read(self, read_context):
        scale, unscaled = _read_decimal_parts(read_context)
        return _decimal_from_parts(scale, unscaled)


class PandasRangeIndexSerializer(Serializer):
    __slots__ = "_cached"

    def __init__(self, type_resolver):
        import pandas as pd

        super().__init__(type_resolver, pd.RangeIndex)

    def write(self, write_context, value):
        start = value.start
        stop = value.stop
        step = value.step
        if type(start) is int:
            write_context.write_int16(NOT_NULL_INT64_FLAG)
            write_context.write_varint64(start)
        else:
            if start is None:
                write_context.write_int8(NULL_FLAG)
            else:
                write_context.write_int8(NOT_NULL_VALUE_FLAG)
                write_context.write_no_ref(start)
        if type(stop) is int:
            write_context.write_int16(NOT_NULL_INT64_FLAG)
            write_context.write_varint64(stop)
        else:
            if stop is None:
                write_context.write_int8(NULL_FLAG)
            else:
                write_context.write_int8(NOT_NULL_VALUE_FLAG)
                write_context.write_no_ref(stop)
        if type(step) is int:
            write_context.write_int16(NOT_NULL_INT64_FLAG)
            write_context.write_varint64(step)
        else:
            if step is None:
                write_context.write_int8(NULL_FLAG)
            else:
                write_context.write_int8(NOT_NULL_VALUE_FLAG)
                write_context.write_no_ref(step)
        write_context.write_ref(value.dtype)
        write_context.write_ref(value.name)

    def read(self, read_context):
        if read_context.read_int8() == NULL_FLAG:
            start = None
        else:
            start = read_context.read_no_ref()
        if read_context.read_int8() == NULL_FLAG:
            stop = None
        else:
            stop = read_context.read_no_ref()
        if read_context.read_int8() == NULL_FLAG:
            step = None
        else:
            step = read_context.read_no_ref()
        dtype = read_context.read_ref()
        name = read_context.read_ref()
        return self.type_(start, stop, step, dtype=dtype, name=name)


# Use numpy array or python array module.
_TYPECODE_SPECS = {
    "b": {1: (PyArray[Int8], TypeId.INT8_ARRAY)},
    "B": {1: (PyArray[UInt8], TypeId.UINT8_ARRAY)},
    "h": {2: (PyArray[Int16], TypeId.INT16_ARRAY)},
    "H": {2: (PyArray[UInt16], TypeId.UINT16_ARRAY)},
    "i": {4: (PyArray[Int32], TypeId.INT32_ARRAY)},
    "I": {4: (PyArray[UInt32], TypeId.UINT32_ARRAY)},
    "l": {
        4: (PyArray[Int32], TypeId.INT32_ARRAY),
        8: (PyArray[Int64], TypeId.INT64_ARRAY),
    },
    "L": {
        4: (PyArray[UInt32], TypeId.UINT32_ARRAY),
        8: (PyArray[UInt64], TypeId.UINT64_ARRAY),
    },
    "q": {8: (PyArray[Int64], TypeId.INT64_ARRAY)},
    "Q": {8: (PyArray[UInt64], TypeId.UINT64_ARRAY)},
    "f": {4: (PyArray[Float32], TypeId.FLOAT32_ARRAY)},
    "d": {8: (PyArray[Float64], TypeId.FLOAT64_ARRAY)},
}

_PREFERRED_TYPECODES = {
    TypeId.INT8_ARRAY: ("b",),
    TypeId.UINT8_ARRAY: ("B",),
    TypeId.INT16_ARRAY: ("h",),
    TypeId.UINT16_ARRAY: ("H",),
    TypeId.INT32_ARRAY: ("i", "l"),
    TypeId.UINT32_ARRAY: ("I", "L"),
    TypeId.INT64_ARRAY: ("q", "l"),
    TypeId.UINT64_ARRAY: ("Q", "L"),
    TypeId.FLOAT32_ARRAY: ("f",),
    TypeId.FLOAT64_ARRAY: ("d",),
}


def _build_pyarray_typecode_tables():
    typecodes = {}
    typeid_to_code = {}
    for typecode, by_size in _TYPECODE_SPECS.items():
        try:
            itemsize = array.array(typecode).itemsize
        except (TypeError, ValueError):
            continue
        typed_entry = by_size.get(itemsize)
        if typed_entry is None:
            continue
        ftype, type_id = typed_entry
        typecodes[typecode] = (itemsize, ftype, type_id)
    for type_id, preferred_typecodes in _PREFERRED_TYPECODES.items():
        for typecode in preferred_typecodes:
            entry = typecodes.get(typecode)
            if entry is not None and entry[2] == type_id:
                typeid_to_code[type_id] = typecode
                break
    return typecodes, typeid_to_code


typecode_dict, typeid_code = _build_pyarray_typecode_tables()


class PyArraySerializer(Serializer):
    typecode_dict = typecode_dict
    typecodearray_type = {typecode: ftype for typecode, (_itemsize, ftype, _type_id) in typecode_dict.items()}

    def __init__(self, type_resolver, ftype, type_id: str):
        super().__init__(type_resolver, ftype)
        self.read_data_always_advances = True
        self.typecode = typeid_code[type_id]
        self.itemsize, ftype, self.type_id = typecode_dict[self.typecode]

    def _array_type_id(self, value):
        entry = typecode_dict.get(value.typecode)
        if entry is None:
            raise TypeError(f"Unsupported array.array typecode {value.typecode!r}")
        itemsize, _ftype, type_id = entry
        if value.itemsize != itemsize:
            raise TypeError(f"array.array typecode {value.typecode!r} has itemsize {value.itemsize}, expected {itemsize}")
        return type_id

    def write(self, buffer, value):
        actual_type_id = self._array_type_id(value)
        if actual_type_id != self.type_id:
            raise TypeError(f"array.array typecode {value.typecode!r} maps to type id {actual_type_id}, expected {self.type_id}")
        view = memoryview(value)
        assert view.itemsize == self.itemsize
        assert view.c_contiguous  # TODO handle contiguous
        nbytes = len(value) * self.itemsize
        buffer.write_var_uint32(nbytes)
        if is_little_endian or self.itemsize == 1:
            buffer.write_buffer(value)
        else:
            # Swap bytes on big-endian machines for multi-byte types
            swapped = array.array(self.typecode, value)
            swapped.byteswap()
            buffer.write_buffer(swapped)

    def read(self, buffer):
        data = buffer.read_bytes_and_size()
        arr = array.array(self.typecode, [])
        arr.frombytes(data)
        if not is_little_endian and self.itemsize > 1:
            # Swap bytes on big-endian machines for multi-byte types
            arr.byteswap()
        return arr


FORY_ARRAY_WRAPPERS = {
    TypeId.BOOL_ARRAY: BoolArray,
    TypeId.INT8_ARRAY: Int8Array,
    TypeId.INT16_ARRAY: Int16Array,
    TypeId.INT32_ARRAY: Int32Array,
    TypeId.INT64_ARRAY: Int64Array,
    TypeId.UINT8_ARRAY: UInt8Array,
    TypeId.UINT16_ARRAY: UInt16Array,
    TypeId.UINT32_ARRAY: UInt32Array,
    TypeId.UINT64_ARRAY: UInt64Array,
    TypeId.FLOAT16_ARRAY: Float16Array,
    TypeId.BFLOAT16_ARRAY: BFloat16Array,
    TypeId.FLOAT32_ARRAY: Float32Array,
    TypeId.FLOAT64_ARRAY: Float64Array,
}

FORY_ARRAY_SERIALIZERS = {
    TypeId.BOOL_ARRAY: BoolArraySerializer,
    TypeId.INT8_ARRAY: Int8ArraySerializer,
    TypeId.INT16_ARRAY: Int16ArraySerializer,
    TypeId.INT32_ARRAY: Int32ArraySerializer,
    TypeId.INT64_ARRAY: Int64ArraySerializer,
    TypeId.UINT8_ARRAY: UInt8ArraySerializer,
    TypeId.UINT16_ARRAY: UInt16ArraySerializer,
    TypeId.UINT32_ARRAY: UInt32ArraySerializer,
    TypeId.UINT64_ARRAY: UInt64ArraySerializer,
    TypeId.FLOAT16_ARRAY: Float16ArraySerializer,
    TypeId.BFLOAT16_ARRAY: BFloat16ArraySerializer,
    TypeId.FLOAT32_ARRAY: Float32ArraySerializer,
    TypeId.FLOAT64_ARRAY: Float64ArraySerializer,
}


def fory_array_wrapper_type(type_id):
    return FORY_ARRAY_WRAPPERS[type_id]


def fory_array_serializer_type(type_id):
    return FORY_ARRAY_SERIALIZERS[type_id]


class ForyArrayListAdapterSerializer(Serializer):
    def __init__(self, type_resolver, wrapper_type, wrapper_serializer, field_name=None):
        super().__init__(type_resolver, wrapper_type)
        self.wrapper_type = wrapper_type
        self.wrapper_serializer = wrapper_serializer
        self.field_name = field_name or "<array>"
        self.need_to_write_ref = False
        self.read_data_always_advances = True

    def _copy_list_to_wrapper(self, value):
        if type(value) is not list:
            raise TypeError(f"pyfory.Array list adapter for {self.field_name!r} requires list, got {type(value)!r}")
        wrapper = self.wrapper_type()
        for index, item in enumerate(value):
            try:
                wrapper.append(item)
            except (TypeError, ValueError, OverflowError) as exc:
                raise type(exc)(f"{self.field_name}[{index}] invalid for {self.wrapper_type.__name__}: {exc}") from exc
        return wrapper

    def write(self, buffer, value):
        self.wrapper_serializer.write(buffer, self._copy_list_to_wrapper(value))

    def read(self, buffer):
        return self.wrapper_serializer.read(buffer)


class ForyArrayFieldSerializer(Serializer):
    def __init__(self, type_resolver, wrapper_type, type_id, field_name=None):
        super().__init__(type_resolver, wrapper_type)
        self.wrapper_type = wrapper_type
        self.type_id = type_id
        self.field_name = field_name or "<array>"
        wrapper_serializer_type = fory_array_serializer_type(type_id)
        self.wrapper_serializer = wrapper_serializer_type(type_resolver, wrapper_type)
        self.list_adapter_serializer = ForyArrayListAdapterSerializer(
            type_resolver,
            wrapper_type,
            self.wrapper_serializer,
            self.field_name,
        )
        self.pyarray_serializer = self._build_pyarray_serializer(type_resolver, type_id)
        self.ndarray_serializer = self._build_ndarray_serializer(type_resolver, type_id)
        self.need_to_write_ref = False
        self.read_data_always_advances = True

    def _build_pyarray_serializer(self, type_resolver, type_id):
        typecode = typeid_code.get(type_id)
        if typecode is None:
            return None
        _itemsize, ftype, _type_id = typecode_dict[typecode]
        return PyArraySerializer(type_resolver, ftype, type_id)

    def _build_ndarray_serializer(self, type_resolver, type_id):
        if np is None:
            return None
        for dtype, (
            _itemsize,
            _format,
            ftype,
            dtype_type_id,
        ) in Numpy1DArraySerializer.dtypes_dict.items():
            if dtype_type_id == type_id:
                return Numpy1DArraySerializer(type_resolver, ftype, dtype)
        return None

    def write(self, buffer, value):
        value_type = type(value)
        if value_type is self.wrapper_type:
            self.wrapper_serializer.write(buffer, value)
            return
        if value_type is list:
            self.list_adapter_serializer.write(buffer, value)
            return
        if value_type is array.array:
            if self.pyarray_serializer is None:
                raise TypeError(f"pyfory.Array field {self.field_name!r} does not support array.array for this element type")
            actual_type_id = self.pyarray_serializer._array_type_id(value)
            if actual_type_id != self.type_id:
                raise TypeError(
                    f"pyfory.Array field {self.field_name!r} requires array.array typecode for type id {self.type_id}, got {value.typecode!r}"
                )
            self.pyarray_serializer.write(buffer, value)
            return
        if np is not None and value_type is np.ndarray:
            if self.ndarray_serializer is None:
                raise TypeError(f"pyfory.Array field {self.field_name!r} does not support numpy ndarray for this element type")
            if value.dtype != self.ndarray_serializer.dtype or value.ndim != 1:
                raise TypeError(
                    f"pyfory.Array field {self.field_name!r} requires 1D ndarray with dtype "
                    f"{self.ndarray_serializer.dtype}, got dtype={value.dtype}, ndim={value.ndim}"
                )
            self.ndarray_serializer.write(buffer, value)
            return
        if value is None:
            raise TypeError(f"pyfory.Array field {self.field_name!r} value must not be None")
        raise TypeError(
            f"pyfory.Array field {self.field_name!r} requires {self.wrapper_type.__name__}, list, numpy.ndarray, or array.array, got {type(value)!r}"
        )

    def read(self, buffer):
        return self.wrapper_serializer.read(buffer)


class DynamicPyArraySerializer(Serializer):
    """Serializer for dynamic Python arrays that handles any typecode."""

    def __init__(self, type_resolver, cls):
        super().__init__(type_resolver, cls)
        self.read_data_always_advances = True

    def write(self, buffer, value):
        try:
            itemsize, ftype, type_id = typecode_dict[value.typecode]
        except KeyError as exc:
            raise TypeError(f"Unsupported array.array typecode {value.typecode!r}") from exc
        if value.itemsize != itemsize:
            raise TypeError(f"array.array typecode {value.typecode!r} has itemsize {value.itemsize}, expected {itemsize}")
        view = memoryview(value)
        nbytes = len(value) * itemsize
        buffer.write_uint8(type_id)
        buffer.write_var_uint32(nbytes)
        if not view.c_contiguous:
            data = value.tobytes()
            if not is_little_endian and itemsize > 1:
                swapped = array.array(value.typecode, [])
                swapped.frombytes(data)
                swapped.byteswap()
                data = swapped.tobytes()
            buffer.write_bytes(data)
        elif is_little_endian or itemsize == 1:
            buffer.write_buffer(value)
        else:
            # Swap bytes on big-endian machines for multi-byte types
            swapped = array.array(value.typecode, value)
            swapped.byteswap()
            buffer.write_buffer(swapped)

    def read(self, buffer):
        type_id = buffer.read_uint8()
        typecode = typeid_code[type_id]
        itemsize = typecode_dict[typecode][0]
        data = buffer.read_bytes_and_size()
        arr = array.array(typecode, [])
        arr.frombytes(data)
        if not is_little_endian and itemsize > 1:
            arr.byteswap()
        return arr


if np:
    _np_dtypes_dict = (
        {
            np.dtype(np.bool_): (1, "?", NDArray[bool], TypeId.BOOL_ARRAY),
            np.dtype(np.int8): (1, "b", NDArray[Int8], TypeId.INT8_ARRAY),
            np.dtype(np.uint8): (1, "B", NDArray[UInt8], TypeId.UINT8_ARRAY),
            np.dtype(np.int16): (2, "h", NDArray[Int16], TypeId.INT16_ARRAY),
            np.dtype(np.int32): (4, "i", NDArray[Int32], TypeId.INT32_ARRAY),
            np.dtype(np.int64): (8, "l", NDArray[Int64], TypeId.INT64_ARRAY),
            np.dtype(np.uint16): (2, "H", NDArray[UInt16], TypeId.UINT16_ARRAY),
            np.dtype(np.uint32): (4, "I", NDArray[UInt32], TypeId.UINT32_ARRAY),
            np.dtype(np.uint64): (8, "L", NDArray[UInt64], TypeId.UINT64_ARRAY),
            np.dtype(np.float16): (2, "e", NDArray[Float16], TypeId.FLOAT16_ARRAY),
            np.dtype(np.float32): (4, "f", NDArray[Float32], TypeId.FLOAT32_ARRAY),
            np.dtype(np.float64): (8, "d", NDArray[Float64], TypeId.FLOAT64_ARRAY),
        }
        if not _WINDOWS
        else {
            np.dtype(np.bool_): (1, "?", NDArray[bool], TypeId.BOOL_ARRAY),
            np.dtype(np.int8): (1, "b", NDArray[Int8], TypeId.INT8_ARRAY),
            np.dtype(np.uint8): (1, "B", NDArray[UInt8], TypeId.UINT8_ARRAY),
            np.dtype(np.int16): (2, "h", NDArray[Int16], TypeId.INT16_ARRAY),
            np.dtype(np.int32): (4, "l", NDArray[Int32], TypeId.INT32_ARRAY),
            np.dtype(np.int64): (8, "q", NDArray[Int64], TypeId.INT64_ARRAY),
            np.dtype(np.uint16): (2, "H", NDArray[UInt16], TypeId.UINT16_ARRAY),
            np.dtype(np.uint32): (4, "L", NDArray[UInt32], TypeId.UINT32_ARRAY),
            np.dtype(np.uint64): (8, "Q", NDArray[UInt64], TypeId.UINT64_ARRAY),
            np.dtype(np.float16): (2, "e", NDArray[Float16], TypeId.FLOAT16_ARRAY),
            np.dtype(np.float32): (4, "f", NDArray[Float32], TypeId.FLOAT32_ARRAY),
            np.dtype(np.float64): (8, "d", NDArray[Float64], TypeId.FLOAT64_ARRAY),
        }
    )
else:
    _np_dtypes_dict = {}
_np_typeid_to_dtype = {type_id: dtype for dtype, (_, _, _, type_id) in _np_dtypes_dict.items()}


class Numpy1DArraySerializer(Serializer):
    dtypes_dict = _np_dtypes_dict

    def __init__(self, type_resolver, ftype, dtype):
        super().__init__(type_resolver, ftype)
        self.read_data_always_advances = True
        self.dtype = dtype
        self.itemsize, self.typecode, _, self.type_id = _np_dtypes_dict[self.dtype]

    def write(self, buffer, value):
        assert value.itemsize == self.itemsize
        view = memoryview(value)
        try:
            assert view.format == self.typecode
        except AssertionError as e:
            raise e
        assert view.itemsize == self.itemsize
        nbytes = len(value) * self.itemsize
        buffer.write_var_uint32(nbytes)
        if self.dtype == np.dtype("bool") or not view.c_contiguous:
            if not is_little_endian and self.itemsize > 1:
                # Swap bytes on big-endian machines for multi-byte types
                buffer.write_bytes(value.astype(value.dtype.newbyteorder("<")).tobytes())
            else:
                buffer.write_bytes(value.tobytes())
        elif is_little_endian or self.itemsize == 1:
            buffer.write_buffer(value)
        else:
            # Swap bytes on big-endian machines for multi-byte types
            buffer.write_bytes(value.astype(value.dtype.newbyteorder("<")).tobytes())

    def read(self, buffer):
        data = buffer.read_bytes_and_size()
        arr = np.frombuffer(data, dtype=self.dtype.newbyteorder("<"))
        if self.itemsize > 1:
            if is_little_endian:
                # Normalize to native byte order to keep view.format stable.
                arr = arr.view(self.dtype)
            else:
                # Convert from little-endian to native byte order.
                arr = arr.astype(self.dtype)
        return arr


def _is_numpy_1d_array_serializer(serializer):
    return isinstance(serializer, Numpy1DArraySerializer) or (
        _RuntimeNumpy1DArraySerializer is not None and isinstance(serializer, _RuntimeNumpy1DArraySerializer)
    )


class NDArraySerializer(Serializer):
    def __init__(self, type_resolver, type_):
        super().__init__(type_resolver, type_)
        self.read_data_always_advances = True

    def write(self, buffer, value):
        # Write concrete 1D primitive ndarray using type id + bytes payload.
        dtype_info = _np_dtypes_dict.get(value.dtype)
        if dtype_info is None or value.ndim != 1:
            raise NotImplementedError(f"Unsupported ndarray: dtype={value.dtype}, ndim={value.ndim}")
        itemsize, _typecode, _ftype, type_id = dtype_info
        view = memoryview(value)
        nbytes = len(value) * itemsize
        buffer.write_uint8(type_id)
        buffer.write_var_uint32(nbytes)
        if value.dtype == np.dtype("bool") or not view.c_contiguous:
            if not is_little_endian and itemsize > 1:
                buffer.write_bytes(value.astype(value.dtype.newbyteorder("<")).tobytes())
            else:
                buffer.write_bytes(value.tobytes())
        elif is_little_endian or itemsize == 1:
            buffer.write_buffer(value)
        else:
            buffer.write_bytes(value.astype(value.dtype.newbyteorder("<")).tobytes())

    def read(self, buffer):
        type_id = buffer.read_uint8()
        dtype = _np_typeid_to_dtype.get(type_id)
        if dtype is None:
            raise NotImplementedError(f"Unsupported ndarray type id: {type_id}")
        data = buffer.read_bytes_and_size()
        arr = np.frombuffer(data, dtype=dtype.newbyteorder("<"))
        if dtype.itemsize > 1:
            if is_little_endian:
                arr = arr.view(dtype)
            else:
                arr = arr.astype(dtype)
        return arr


def _object_ndarray_element_count(shape):
    if 0 in shape:
        return 0
    max_elements = (_MAX_GRAPH_MEMORY_BYTES - _PY_OBJECT_OWNER_BYTES) // _REFERENCE_BYTES
    element_count = 1
    for dim in shape:
        if element_count > max_elements // dim:
            raise ValueError("Estimated graph memory overflow")
        element_count *= dim
    return element_count


class PythonNDArraySerializer(NDArraySerializer):
    def write(self, write_context, value):
        dtype_info = _np_dtypes_dict.get(value.dtype)
        if dtype_info is not None and value.ndim == 1:
            super().write(write_context, value)
            return

        dtype = value.dtype
        write_context.write_string(dtype.str)
        write_context.write_var_uint32(len(value.shape))
        for dim in value.shape:
            write_context.write_var_uint32(dim)
        if dtype.kind == "O":
            write_context.write_varint32(len(value))
            for item in value:
                write_context.write_ref(item)
        else:
            write_context.write_buffer_object(NDArrayBufferObject(value))

    def read(self, read_context):
        reader_index = read_context.get_reader_index()
        type_id = read_context.read_uint8()
        dtype = _np_typeid_to_dtype.get(type_id)
        if dtype is not None:
            data = read_context.read_bytes_and_size()
            arr = np.frombuffer(data, dtype=dtype.newbyteorder("<"))
            if dtype.itemsize > 1:
                if is_little_endian:
                    arr = arr.view(dtype)
                else:
                    arr = arr.astype(dtype)
            return arr

        read_context.set_reader_index(reader_index)
        dtype = np.dtype(read_context.read_string())
        ndim = read_context.read_var_uint32()
        _check_non_negative_size(ndim, "ndarray dimension")
        shape = tuple(read_context.read_var_uint32() for _ in range(ndim))
        if dtype.kind == "O":
            if ndim == 0:
                raise ValueError("Object ndarray must have at least one dimension")
            length = read_context.read_varint32()
            _check_non_negative_size(length, "ndarray object")
            if length != shape[0]:
                raise ValueError(f"Object ndarray length {length} does not match declared first dimension {shape[0]}")
            element_count = _object_ndarray_element_count(shape)
            read_context.reserve_graph_memory(_PY_OBJECT_OWNER_BYTES + element_count * _REFERENCE_BYTES)
            read_context.check_readable_bytes(length)
            items = [read_context.read_ref() for _ in range(length)]
            if ndim > 1:
                row_shape = shape[1:]
                for index, item in enumerate(items):
                    if not isinstance(item, np.ndarray) or item.dtype != dtype or item.shape != row_shape:
                        raise ValueError(f"Object ndarray row {index} does not match declared dtype {dtype} and shape {row_shape}")
            value = np.empty(shape, dtype=object)
            if length:
                value[:] = items
            return value
        for dim in shape:
            _check_non_negative_size(dim, "ndarray dimension")
        fory_buf = read_context.read_buffer_object()
        if isinstance(fory_buf, memoryview):
            return np.frombuffer(fory_buf, dtype=dtype).reshape(shape)
        elif isinstance(fory_buf, bytes):
            return np.frombuffer(fory_buf, dtype=dtype).reshape(shape)
        return np.frombuffer(fory_buf.to_pybytes(), dtype=dtype).reshape(shape)


class BytesSerializer(Serializer):
    def __init__(self, type_resolver, type_):
        super().__init__(type_resolver, type_)
        self.read_data_always_advances = True

    def write(self, write_context, value):
        if write_context.buffer_callback is None:
            write_context.write_bytes_and_size(value)
            return
        write_context.write_buffer_object(BytesBufferObject(value))

    def read(self, read_context):
        if not read_context.peer_out_of_band_enabled:
            return read_context.read_bytes_and_size()
        fory_buf = read_context.read_buffer_object()
        if isinstance(fory_buf, memoryview):
            return bytes(fory_buf)
        elif isinstance(fory_buf, bytes):
            return fory_buf
        return fory_buf.to_pybytes()


class BytesBufferObject(BufferObject):
    __slots__ = ("binary",)

    def __init__(self, binary: bytes):
        self.binary = binary

    def total_bytes(self) -> int:
        return len(self.binary)

    def write_to(self, stream):
        if hasattr(stream, "write_bytes"):
            stream.write_bytes(self.binary)
        else:
            stream.write(self.binary)

    def getbuffer(self) -> memoryview:
        return memoryview(self.binary)


class PickleBufferSerializer(Serializer):
    def write(self, write_context, value):
        write_context.write_buffer_object(PickleBufferObject(value))

    def read(self, read_context):
        fory_buf = read_context.read_buffer_object()
        if isinstance(fory_buf, (bytes, memoryview, bytearray, Buffer)):
            return pickle.PickleBuffer(fory_buf)
        return pickle.PickleBuffer(fory_buf.to_pybytes())


class PickleBufferObject(BufferObject):
    __slots__ = ("pickle_buffer",)

    def __init__(self, pickle_buffer):
        self.pickle_buffer = pickle_buffer

    def total_bytes(self) -> int:
        return len(self.pickle_buffer.raw())

    def write_to(self, stream):
        raw = self.pickle_buffer.raw()
        if hasattr(stream, "write_buffer"):
            stream.write_buffer(raw)
        else:
            stream.write(bytes(raw) if isinstance(raw, memoryview) else raw)

    def getbuffer(self) -> memoryview:
        raw = self.pickle_buffer.raw()
        if isinstance(raw, memoryview):
            return raw
        return memoryview(bytes(raw))


class NDArrayBufferObject(BufferObject):
    __slots__ = ("array", "dtype", "shape")

    def __init__(self, array):
        self.array = array
        self.dtype = array.dtype
        self.shape = array.shape

    def total_bytes(self) -> int:
        return self.array.nbytes

    def write_to(self, stream):
        data = self.array.tobytes()
        if hasattr(stream, "write_buffer"):
            stream.write_buffer(data)
        else:
            stream.write(data)

    def getbuffer(self) -> memoryview:
        if self.array.flags.c_contiguous:
            if self.dtype.kind in ("M", "m"):
                # NumPy cannot export temporal dtypes through the buffer protocol.
                # Their dtype and shape are already encoded separately; expose the
                # same storage as bytes, including for zero-dimensional arrays.
                return memoryview(self.array.reshape(-1).view(np.uint8))
            return memoryview(self.array.data)
        return memoryview(self.array.tobytes())


class NamedTupleSerializer(Serializer):
    """Serialize Python named tuples in field order and reconstruct their concrete type."""

    def __init__(self, type_resolver, cls):
        super().__init__(type_resolver, cls)
        self._field_count = len(cls._fields)
        self._graph_memory_bytes = _TUPLE_OWNER_BYTES + self._field_count * _REFERENCE_BYTES
        self.read_data_always_advances = self._field_count > 0

    def write(self, write_context, value):
        # Named tuple fields live in tuple storage, not their empty __slots__.
        for item in value:
            write_context.write_ref(item)

    def read(self, read_context):
        if read_context.policy is not DEFAULT_POLICY:
            read_context.policy.authorize_instantiation(self.type_)
        read_context.reserve_graph_memory(self._graph_memory_bytes)
        read_context.check_readable_bytes(self._field_count)
        # Immutable fields must be supplied to __new__, rather than assigned
        # after creating an empty instance as for ordinary Python objects.
        fields = [read_context.read_ref() for _ in range(self._field_count)]
        return self.type_(*fields)


class StatefulSerializer(Serializer):
    """
    Serializer for objects that support __getstate__ and __setstate__.
    Uses Fory's native serialization for better cross-language support.
    """

    def __init__(self, type_resolver, cls):
        super().__init__(type_resolver, cls)
        self.cls = cls
        # Cache the method references as fields in the serializer.
        self._getnewargs_ex = getattr(cls, "__getnewargs_ex__", None)
        self._getnewargs = getattr(cls, "__getnewargs__", None)

    def write(self, write_context, value):
        state = value.__getstate__()
        args = ()
        kwargs = {}
        if self._getnewargs_ex is not None:
            args, kwargs = self._getnewargs_ex(value)
        elif self._getnewargs is not None:
            args = self._getnewargs(value)

        # Serialize constructor arguments first
        write_context.write_ref(args)
        write_context.write_ref(kwargs)

        # Then serialize the state
        write_context.write_ref(state)

    def read(self, read_context):
        args = read_context.read_ref()
        kwargs = read_context.read_ref()
        state = read_context.read_ref()

        read_context.policy.authorize_instantiation(self.cls)
        if args or kwargs:
            # Case 1: __getnewargs__ was used. Re-create by calling __init__.
            obj = self.cls(*args, **kwargs)
        else:
            # Case 2: Only __getstate__ was used. Create without calling __init__.
            read_context.reserve_graph_memory(_PY_OBJECT_OWNER_BYTES)
            obj = self.cls.__new__(self.cls)

        if state is not None:
            read_context.policy.intercept_setstate(obj, state)
            obj.__setstate__(state)
        return obj


class _DefaultPolicyStatefulSerializer(StatefulSerializer):
    def read(self, read_context):
        args = read_context.read_ref()
        kwargs = read_context.read_ref()
        state = read_context.read_ref()

        if args or kwargs:
            # Case 1: __getnewargs__ was used. Re-create by calling __init__.
            obj = self.cls(*args, **kwargs)
        else:
            # Case 2: Only __getstate__ was used. Create without calling __init__.
            read_context.reserve_graph_memory(_PY_OBJECT_OWNER_BYTES)
            obj = self.cls.__new__(self.cls)

        if state is not None:
            obj.__setstate__(state)
        return obj


class ReduceSerializer(Serializer):
    """
    Serializer for objects that support __reduce__ or __reduce_ex__.
    Uses Fory's native serialization for better cross-language support.
    Has higher precedence than StatefulSerializer.
    """

    def __init__(self, type_resolver, cls):
        super().__init__(type_resolver, cls)
        self.cls = cls
        # Cache the method references as fields in the serializer.
        self._reduce_ex = getattr(cls, "__reduce_ex__", None)
        self._reduce = getattr(cls, "__reduce__", None)
        self._getnewargs_ex = getattr(cls, "__getnewargs_ex__", None)
        self._getnewargs = getattr(cls, "__getnewargs__", None)

    def _validate_global_object(self, policy, obj):
        if policy is DEFAULT_POLICY:
            if isinstance(obj, type):
                policy.validate_class(obj, is_local=_is_local_class(obj))
            elif _is_bound_method_value(obj):
                policy.validate_method(obj, is_local=_is_local_callable(obj))
            elif isinstance(obj, (types.FunctionType, types.BuiltinFunctionType)):
                policy.validate_function(obj, is_local=_is_local_callable(obj))
            return obj

        obj_type = type(obj)
        if _is_class_static(obj):
            policy.validate_class(obj, is_local=_is_local_class_static(obj))
        elif _is_bound_method_value_static(obj):
            policy.validate_method(obj, is_local=_is_local_callable_static(obj))
        elif obj_type is types.FunctionType or obj_type is types.BuiltinFunctionType:
            policy.validate_function(obj, is_local=_is_local_callable_static(obj))
        return obj

    def _resolve_global_name(self, read_context, global_name):
        policy = read_context.policy
        if "." in global_name:
            module_name, obj_name = global_name.rsplit(".", 1)
        else:
            module_name, obj_name = "builtins", global_name
        if self.type_resolver.strict and policy is DEFAULT_POLICY:
            # Authorize the wire-selected name before importing its module. Import hooks and module
            # __getattr__ can execute code, so resolving an unregistered name is already too late.
            if module_name == self.cls.__module__ and obj_name == self.cls.__name__:
                return self.cls
            raise TypeUnregisteredError(
                f"Reduce global value {module_name}.{obj_name} is not the registered reduce owner. "
                "Configure a DeserializationPolicy that explicitly authorizes it."
            )
        try:
            obj = _resolve_validated_module_attr(
                policy,
                module_name,
                obj_name,
                is_local=_is_local_qualname(module_name, obj_name),
            )
        except AttributeError:
            raise ValueError(f"Cannot resolve global name: {global_name}")
        return self._validate_global_object(policy, obj)

    def write(self, write_context, value):
        # Try __reduce_ex__ first (with protocol 5 for pickle5 out-of-band buffer support), then __reduce__
        # Check if the object has a custom __reduce_ex__ method (not just the default from object)
        if hasattr(value, "__reduce_ex__") and value.__class__.__reduce_ex__ is not object.__reduce_ex__:
            try:
                reduce_result = value.__reduce_ex__(5)
            except TypeError:
                # Some objects don't support protocol argument
                reduce_result = value.__reduce_ex__()
        elif hasattr(value, "__reduce__"):
            reduce_result = value.__reduce__()
        else:
            raise ValueError(f"Object {value} has no __reduce__ or __reduce_ex__ method")

        # Handle different __reduce__ return formats
        if isinstance(reduce_result, str):
            # Case 1: Just a global name (simple case).
            # Standard __reduce__ string results (such as Python 3.15 sentinels like
            # dataclasses.MISSING) are relative to the object's module.
            if "." not in reduce_result:
                module_name = getattr(value, "__module__", None)
                if isinstance(module_name, str) and module_name:
                    module = sys.modules.get(module_name)
                    if module is not None and getattr(module, reduce_result, None) is value:
                        reduce_result = f"{module_name}.{reduce_result}"
            reduce_data = (0, reduce_result)
        elif isinstance(reduce_result, tuple):
            if len(reduce_result) == 2:
                # Case 2: (callable, args)
                callable_obj, args = reduce_result
                reduce_data = (1, callable_obj, args)
            elif len(reduce_result) == 3:
                # Case 3: (callable, args, state)
                callable_obj, args, state = reduce_result
                reduce_data = (1, callable_obj, args, state)
            elif len(reduce_result) == 4:
                # Case 4: (callable, args, state, listitems)
                callable_obj, args, state, listitems = reduce_result
                reduce_data = (1, callable_obj, args, state, listitems)
            elif len(reduce_result) == 5:
                # Case 5: (callable, args, state, listitems, dictitems)
                callable_obj, args, state, listitems, dictitems = reduce_result
                reduce_data = (
                    1,
                    callable_obj,
                    args,
                    state,
                    listitems,
                    dictitems,
                )
            else:
                raise ValueError(f"Invalid __reduce__ result length: {len(reduce_result)}")
        else:
            raise ValueError(f"Invalid __reduce__ result type: {type(reduce_result)}")
        write_context.write_var_uint32(len(reduce_data))
        for item in reduce_data:
            write_context.write_ref(item)

    def read(self, read_context):
        reduce_data_num_items = read_context.read_var_uint32()
        if reduce_data_num_items > 6:
            raise ValueError(f"Invalid reduce data length: {reduce_data_num_items}")
        reduce_data = [None] * 6
        for i in range(reduce_data_num_items):
            reduce_data[i] = read_context.read_ref()

        if reduce_data[0] == 0:
            # Case 1: Global name
            return self._resolve_global_name(read_context, reduce_data[1])
        elif reduce_data[0] == 1:
            # Case 2-5: Callable with args and optional state/items
            callable_obj = reduce_data[1]
            if self.type_resolver.strict and read_context.policy is DEFAULT_POLICY:
                # Callable carriers perform their own early checks, but this final gate also
                # rejects callable instances and any future carrier before interception or call.
                _require_registered_reduce_type(self.type_resolver, callable_obj)
            args = reduce_data[2] or ()
            state = reduce_data[3]
            listitems = reduce_data[4]
            dictitems = reduce_data[5] if len(reduce_data) > 5 else None

            obj = read_context.policy.intercept_reduce_call(callable_obj, args)
            if obj is None:
                # Create the object using the callable and args
                if isinstance(callable_obj, type):
                    read_context.policy.authorize_instantiation(callable_obj)
                read_context.reserve_graph_memory(_PY_OBJECT_OWNER_BYTES)
                obj = callable_obj(*args)

            # Restore state if present
            if state is not None:
                read_context.policy.intercept_setstate(obj, state)
                if hasattr(obj, "__setstate__"):
                    obj.__setstate__(state)
                else:
                    # Fallback: update __dict__ directly
                    if hasattr(obj, "__dict__"):
                        obj.__dict__.update(state)

            # Restore list items if present
            if listitems is not None:
                obj.extend(listitems)

            # Restore dict items if present
            if dictitems is not None:
                for key, value in dictitems:
                    obj[key] = value

            result = read_context.policy.inspect_reduced_object(obj)
            if result is not None:
                obj = result
            return obj
        else:
            raise ValueError(f"Invalid reduce data format flag: {reduce_data[0]}")


# Python 3.14 stores lazy class annotations in an internal function that closes
# over the class namespace. Serialize materialized annotations instead so the
# class dictionary does not contain a self-reference through that closure.
__skip_class_attr_names__ = (
    "__module__",
    "__qualname__",
    "__dict__",
    "__weakref__",
    "__annotate__",
    "__annotate_func__",
    "__annotations_cache__",
)


class TypeSerializer(Serializer):
    """Serializer for Python type objects (classes), including local classes."""

    def __init__(self, type_resolver, cls):
        super().__init__(type_resolver, cls)
        self.cls = cls

    def write(self, write_context, value):
        module_name = value.__module__
        qualname = value.__qualname__

        if module_name == "__main__" or "<locals>" in qualname:
            write_context.write_int8(1)
            self._serialize_local_class(write_context, value)
            return
        write_context.write_int8(0)
        write_context.write_string(module_name)
        write_context.write_string(qualname)

    def read(self, read_context):
        class_type = read_context.read_int8()
        policy = read_context.policy

        if class_type == 1:
            if self.type_resolver.strict and policy is DEFAULT_POLICY:
                raise TypeUnregisteredError(
                    "Strict default policy does not allow a wire-defined local class. "
                    "Configure a DeserializationPolicy that explicitly authorizes it."
                )
            return self._deserialize_local_class(read_context)
        module_name = read_context.read_string()
        qualname = read_context.read_string()
        if self.type_resolver.strict and policy is DEFAULT_POLICY:
            # The registered concrete class, not the carrier `type`, owns this authorization.
            # Resolve it from registration state before an attacker-selected import or getattr.
            cls = self.type_resolver._get_type_by_python_name(module_name, qualname)
            if cls is None:
                raise TypeUnregisteredError(f"Python class {module_name}.{qualname} is not registered.")
            return cls
        cls = _resolve_validated_module_qualname(policy, module_name, qualname)
        is_class = isinstance(cls, type) if policy is DEFAULT_POLICY else _is_class_static(cls)
        if not is_class:
            raise TypeError(f"Type serializer resolved non-class object {module_name}.{qualname}")
        is_local = _is_local_class(cls) if policy is DEFAULT_POLICY else _is_local_class_static(cls)
        policy.validate_class(cls, is_local=is_local)
        return cls

    def _serialize_local_class(self, write_context, cls):
        """Serialize a local class by capturing its creation context."""
        assert self.type_resolver.track_ref, "Reference tracking must be enabled for local classes serialization"
        module = cls.__module__
        qualname = cls.__qualname__
        write_context.write_string(module)
        write_context.write_string(qualname)
        bases = cls.__bases__
        write_context.write_var_uint32(len(bases))
        for base in bases:
            write_context.write_ref(base)

        # Serialize class dictionary (excluding special attributes)
        # FunctionSerializer will automatically handle methods with closures
        class_dict = {}
        attr_names, class_methods = [], []
        for attr_name, attr_value in cls.__dict__.items():
            # Skip special attributes that are handled by type() constructor
            if attr_name in __skip_class_attr_names__:
                continue
            if isinstance(attr_value, classmethod):
                attr_names.append(attr_name)
                class_methods.append(attr_value)
            else:
                class_dict[attr_name] = attr_value
        write_context.write_var_uint32(len(class_methods))
        for i in range(len(class_methods)):
            write_context.write_string(attr_names[i])
            class_method = class_methods[i]
            write_context.write_ref(class_method.__func__)

        if (
            "__annotations__" in cls.__dict__
            or "__annotations_cache__" in cls.__dict__
            or "__annotate__" in cls.__dict__
            or "__annotate_func__" in cls.__dict__
        ):
            class_dict["__annotations__"] = dict(getattr(cls, "__annotations__", {}))

        write_context.write_ref(class_dict)

    def _deserialize_local_class(self, read_context):
        """Deserialize a local class by recreating it with the captured context."""
        assert self.type_resolver.track_ref, "Reference tracking must be enabled for local classes deserialization"
        module = read_context.read_string()
        qualname = read_context.read_string()
        name = qualname.rsplit(".", 1)[-1]
        ref_id = read_context.last_preserved_ref_id()

        num_bases = read_context.read_var_uint32()
        assert 0 <= num_bases <= 255, f"Invalid number of bases for local class: {num_bases}"
        read_context.reserve_graph_memory(_TUPLE_OWNER_BYTES + num_bases * _REFERENCE_BYTES)
        # The bases tuple is built from per-item reads, so no readable-byte guard is needed here;
        # graph reservation covers the bases tuple retained by the created class.
        bases = tuple(read_context.read_ref() for _ in range(num_bases))
        read_context.policy.authorize_instantiation(type, module=module, qualname=qualname, bases=bases)
        read_context.reserve_graph_memory(_PY_OBJECT_OWNER_BYTES)
        cls = type(name, bases, {})
        read_context.set_read_ref(ref_id, cls)
        read_context.policy.validate_class(cls, is_local=True)

        num_class_methods = read_context.read_var_uint32()
        _check_non_negative_size(num_class_methods, "local class method")
        policy = read_context.policy
        use_default_policy = policy is DEFAULT_POLICY
        for _ in range(num_class_methods):
            attr_name = read_context.read_string()
            _authorize_callable_materialization(policy, types.MethodType, method_name=attr_name)
            func = read_context.read_ref()
            read_context.reserve_graph_memory(_PY_OBJECT_OWNER_BYTES)
            method = types.MethodType(func, cls)
            if not use_default_policy:
                policy.validate_method(method, is_local=True)
            setattr(cls, attr_name, method)
        class_dict = read_context.read_ref()
        for k, v in class_dict.items():
            setattr(cls, k, v)

        # Set module and qualname
        cls.__module__ = module
        cls.__qualname__ = qualname
        read_context.policy.validate_class(cls, is_local=True)
        return cls


class ModuleSerializer(Serializer):
    """Serializer for python module"""

    def __init__(self, type_resolver):
        super().__init__(type_resolver, types.ModuleType)

    def write(self, buffer, value):
        buffer.write_string(value.__name__)

    def read(self, read_context):
        mod_name = read_context.read_string()
        return _import_validated_module(read_context.policy, mod_name, is_local=_is_local_qualname(mod_name, ""))


class MappingProxySerializer(Serializer):
    def __init__(self, type_resolver):
        super().__init__(type_resolver, types.MappingProxyType)

    def write(self, write_context, value):
        write_context.write_ref(dict(value))

    def read(self, read_context):
        return types.MappingProxyType(read_context.read_ref())


class FunctionSerializer(Serializer):
    """Serializer for function objects

    This serializer captures all the necessary information to recreate a function:
    - Function code
    - Function name
    - Module name
    - Closure variables
    - Global variables
    - Default arguments
    - Function attributes

    The code object is serialized with marshal, and all other components
    (defaults, globals, closure cells, attrs) go through Fory’s own
    write_ref/read_ref pipeline to ensure proper type registration
    and reference tracking.
    """

    # Cache for function attributes that are handled separately
    _FUNCTION_ATTRS = frozenset(
        (
            "__code__",
            "__name__",
            "__defaults__",
            "__closure__",
            "__globals__",
            "__module__",
            "__qualname__",
        )
    )

    def _serialize_function(self, write_context, func):
        """Serialize a function by capturing all its components."""
        # Get function metadata
        instance = getattr(func, "__self__", None)
        if instance is not None and not inspect.ismodule(instance):
            # Handle bound methods
            self_obj = instance
            func_name = func.__name__
            # Serialize as a tuple (is_method, self_obj, method_name)
            write_context.write_int8(0)
            write_context.write_ref(self_obj)
            write_context.write_string(func_name)
            return

        # Regular function or lambda
        code = func.__code__
        module = func.__module__
        qualname = func.__qualname__

        if "<locals>" not in qualname and module != "__main__":
            write_context.write_int8(1)
            write_context.write_string(module)
            write_context.write_string(qualname)
            return

        write_context.write_int8(2)
        write_context.write_string(module)
        write_context.write_string(qualname)

        defaults = func.__defaults__
        closure = func.__closure__
        globals_dict = func.__globals__

        # Instead of trying to serialize the code object in parts, use marshal
        # which is specifically designed for code objects
        marshalled_code = marshal.dumps(code)
        write_context.write_bytes_and_size(marshalled_code)

        # Serialize defaults (or None if no defaults)
        # Write whether defaults exist
        write_context.write_bool(defaults is not None)
        if defaults is not None:
            write_context.write_var_uint32(len(defaults))
            for default_value in defaults:
                write_context.write_ref(default_value)

        # Handle closure
        # We need to serialize both the closure values and the fact that there is a closure
        # The code object's co_freevars tells us what variables are in the closure
        write_context.write_bool(closure is not None)
        write_context.write_var_uint32(len(code.co_freevars) if code.co_freevars else 0)

        if closure:
            for cell in closure:
                write_context.write_ref(cell.cell_contents)

        # Serialize free variable names as a list of strings
        # Convert tuple to list since tuple might not be registered
        freevars_list = list(code.co_freevars) if code.co_freevars else []
        write_context.write_var_uint32(len(freevars_list))
        for name in freevars_list:
            write_context.write_string(name)

        # Handle globals
        # Identify which globals are actually used by the function
        global_names = set()
        for name in code.co_names:
            if name in globals_dict and not hasattr(builtins, name):
                global_names.add(name)

        # Add any globals referenced by nested functions in co_consts
        for const in code.co_consts:
            if isinstance(const, types.CodeType):
                for name in const.co_names:
                    if name in globals_dict and not hasattr(builtins, name):
                        global_names.add(name)

        # Create and serialize a dictionary with only the necessary globals
        globals_to_serialize = {name: globals_dict[name] for name in global_names if name in globals_dict}
        write_context.write_ref(globals_to_serialize)

        # Handle additional attributes
        attrs = {}
        for attr in dir(func):
            if attr.startswith("__") and attr.endswith("__"):
                continue
            if attr in self._FUNCTION_ATTRS:
                continue
            try:
                attrs[attr] = getattr(func, attr)
            except (AttributeError, TypeError):
                pass

        write_context.write_ref(attrs)

    def _deserialize_function(self, read_context):
        """Deserialize a function from its components."""

        func_type_id = read_context.read_int8()
        if self.type_resolver.strict and read_context.policy is DEFAULT_POLICY:
            # Registering the FunctionType carrier does not authorize a wire-selected function.
            # Reject before reading any receiver, import name, or marshalled code.
            raise TypeUnregisteredError("Strict default policy does not allow Python function carriers.")
        if func_type_id == 0:
            policy = read_context.policy
            _authorize_callable_materialization(policy, types.MethodType)
            self_obj = read_context.read_ref()
            method_name = read_context.read_string()
            if policy is DEFAULT_POLICY:
                read_context.reserve_graph_memory(_PY_OBJECT_OWNER_BYTES)
                return getattr(self_obj, method_name)
            method = _resolve_validated_bound_method(policy, self_obj, method_name, is_local=_is_local_receiver(self_obj))
            read_context.reserve_graph_memory(_PY_OBJECT_OWNER_BYTES)
            return method

        if func_type_id == 1:
            module = read_context.read_string()
            qualname = read_context.read_string()
            policy = read_context.policy
            mod = _resolve_validated_module_qualname(policy, module, qualname)
            is_local = _is_local_callable(mod) if policy is DEFAULT_POLICY else _is_local_callable_static(mod)
            return _validate_function_value(policy, mod, is_local=is_local)

        module = read_context.read_string()
        qualname = read_context.read_string()
        policy = read_context.policy
        module_is_local = _is_local_qualname(module, qualname) if policy is DEFAULT_POLICY else _is_local_module_name(module)
        mod = _import_validated_module(policy, module, is_local=module_is_local)
        _authorize_callable_materialization(
            policy,
            types.FunctionType,
            module=module,
            qualname=qualname,
            is_local=True,
        )
        name = qualname.rsplit(".")[-1]

        marshalled_code = read_context.read_bytes_and_size()
        read_context.reserve_graph_memory(_PY_OBJECT_OWNER_BYTES)
        code = marshal.loads(marshalled_code)

        has_defaults = read_context.read_bool()
        defaults = None
        if has_defaults:
            num_defaults = read_context.read_var_uint32()
            _check_non_negative_size(num_defaults, "function default")
            default_values = []
            for _ in range(num_defaults):
                default_values.append(read_context.read_ref())
            read_context.reserve_graph_memory(_TUPLE_OWNER_BYTES + num_defaults * _REFERENCE_BYTES)
            defaults = tuple(default_values)

        has_closure = read_context.read_bool()
        num_freevars = read_context.read_var_uint32()
        _check_non_negative_size(num_freevars, "function closure")
        closure = None

        closure_values = []
        if has_closure:
            for _ in range(num_freevars):
                closure_values.append(read_context.read_ref())

            read_context.reserve_graph_memory(_TUPLE_OWNER_BYTES + num_freevars * (_REFERENCE_BYTES + _PY_OBJECT_OWNER_BYTES))
            closure = tuple(types.CellType(value) for value in closure_values)

        num_freevars = read_context.read_var_uint32()
        _check_non_negative_size(num_freevars, "function free variable")
        freevars = []
        for _ in range(num_freevars):
            freevars.append(read_context.read_string())

        globals_dict = read_context.read_ref()

        # Create a globals dictionary with module's globals as the base
        func_global_entries = len(mod.__dict__) if mod else 0
        if isinstance(globals_dict, dict):
            func_global_entries = max(func_global_entries, len(globals_dict))
        has_builtins = (mod is not None and "__builtins__" in mod.__dict__) or (isinstance(globals_dict, dict) and "__builtins__" in globals_dict)
        if not has_builtins:
            func_global_entries += 1
        read_context.reserve_graph_memory(_DICT_OWNER_BYTES + func_global_entries * 2 * _REFERENCE_BYTES)
        func_globals = {}
        if mod:
            func_globals.update(mod.__dict__)

        func_globals.update(globals_dict)

        # Ensure __builtins__ is available
        if "__builtins__" not in func_globals:
            func_globals["__builtins__"] = builtins

        read_context.reserve_graph_memory(_PY_OBJECT_OWNER_BYTES)
        func = types.FunctionType(code, func_globals, name, defaults, closure)

        func.__module__ = module
        func.__qualname__ = qualname

        attrs = read_context.read_ref()
        for attr_name, attr_value in attrs.items():
            setattr(func, attr_name, attr_value)

        return _validate_function_value(read_context.policy, func, is_local=True)

    def write(self, write_context, value):
        self._serialize_function(write_context, value)

    def read(self, read_context):
        return self._deserialize_function(read_context)


class NativeFuncMethodSerializer(Serializer):
    def write(self, write_context, func):
        name = func.__name__
        write_context.write_string(name)
        obj = getattr(func, "__self__", None)
        if obj is None or inspect.ismodule(obj):
            write_context.write_bool(True)
            module = func.__module__
            write_context.write_string(module)
        else:
            write_context.write_bool(False)
            write_context.write_ref(obj)

    def read(self, read_context):
        if self.type_resolver.strict and read_context.policy is DEFAULT_POLICY:
            # Reject before reading the attacker-selected function or method name and receiver.
            raise TypeUnregisteredError("Strict default policy does not allow native callable carriers.")
        name = read_context.read_string()
        if read_context.read_bool():
            module = read_context.read_string()
            policy = read_context.policy
            func = _resolve_validated_module_attr(
                policy,
                module,
                name,
                is_local=_is_local_qualname(module, name),
            )
            is_local = _is_local_callable(func) if policy is DEFAULT_POLICY else _is_local_callable_static(func)
            func = _validate_function_value(policy, func, is_local=is_local)
        else:
            policy = read_context.policy
            _authorize_callable_materialization(policy, types.MethodType, method_name=name)
            obj = read_context.read_ref()
            if policy is DEFAULT_POLICY:
                read_context.reserve_graph_memory(_PY_OBJECT_OWNER_BYTES)
                func = getattr(obj, name)
            else:
                func = _resolve_validated_bound_method(policy, obj, name, is_local=_is_local_receiver(obj))
                read_context.reserve_graph_memory(_PY_OBJECT_OWNER_BYTES)
        return func


class MethodSerializer(Serializer):
    """Serializer for bound method objects."""

    def __init__(self, type_resolver, cls):
        super().__init__(type_resolver, cls)
        self.cls = cls
        self._use_default_policy = type_resolver.policy is DEFAULT_POLICY

    def write(self, write_context, value):
        instance = value.__self__
        method_name = value.__func__.__name__

        write_context.write_ref(instance)
        write_context.write_string(method_name)

    def read(self, read_context):
        if self.type_resolver.strict and read_context.policy is DEFAULT_POLICY:
            # Reject before reading an attacker-selected receiver or method name.
            raise TypeUnregisteredError("Strict default policy does not allow method carriers.")
        _authorize_callable_materialization(read_context.policy, self.cls)
        instance = read_context.read_ref()
        method_name = read_context.read_string()

        if self._use_default_policy:
            read_context.reserve_graph_memory(_PY_OBJECT_OWNER_BYTES)
            return getattr(instance, method_name)
        method = _resolve_validated_bound_method(
            read_context.policy,
            instance,
            method_name,
            is_local=_is_local_receiver(instance),
        )
        read_context.reserve_graph_memory(_PY_OBJECT_OWNER_BYTES)
        return method


class _StaticOrClassMethodSerializer(Serializer):
    """Serializer for built-in staticmethod and classmethod descriptors."""

    def write(self, write_context, value):
        write_context.write_ref(value.__func__)

    def read(self, read_context):
        # Python 3.15 requires the wrapped callable at construction time because
        # staticmethod.__new__ and classmethod.__new__ no longer accept zero args.
        _authorize_callable_materialization(read_context.policy, self.type_)
        func = read_context.read_ref()
        read_context.reserve_graph_memory(_PY_OBJECT_OWNER_BYTES)
        return self.type_(func)


class ObjectSerializer(Serializer):
    """Serializer for regular Python objects.
    It serializes objects based on `__dict__` or `__slots__`.
    """

    def __init__(self, type_resolver, clz: type):
        super().__init__(type_resolver, clz)
        # If the class defines __slots__, compute and store a sorted list once
        slots = getattr(clz, "__slots__", None)
        self._slot_field_names = None
        if slots is not None:
            # __slots__ can be a string or iterable of strings
            if isinstance(slots, str):
                slots = [slots]
            self._slot_field_names = sorted(slots)
        if self._slot_field_names is None:
            # Dict-backed objects retain an instance dict with key and value references per field.
            self._graph_memory_owner_bytes = _DICT_BACKED_OBJECT_OWNER_BYTES + _INSTANCE_DICT_OWNER_BYTES
            self._graph_memory_field_bytes = 2 * _REFERENCE_BYTES
        else:
            self._graph_memory_owner_bytes = _SLOTTED_OBJECT_OWNER_BYTES
            self._graph_memory_field_bytes = _REFERENCE_BYTES

    def write(self, write_context, value):
        if self._slot_field_names is not None:
            sorted_field_names = self._slot_field_names
        else:
            value_dict = getattr(value, "__dict__", None)
            sorted_field_names = [] if value_dict is None else sorted(value_dict.keys())

        write_context.write_var_uint32(len(sorted_field_names))
        for field_name in sorted_field_names:
            write_context.write_string(field_name)
            field_value = getattr(value, field_name)
            write_context.write_ref(field_value)

    def read(self, read_context):
        policy = read_context.policy
        policy.authorize_instantiation(self.type_)
        num_fields = read_context.read_var_uint32()
        _check_non_negative_size(num_fields, "object field")
        read_context.reserve_graph_memory(self._graph_memory_owner_bytes + num_fields * self._graph_memory_field_bytes)
        obj = self.type_.__new__(self.type_)
        read_context.reference(obj)
        state = {}
        for _ in range(num_fields):
            field_name = read_context.read_string()
            field_value = read_context.read_ref()
            state[field_name] = field_value
        policy.intercept_setstate(obj, state)
        for field_name, field_value in state.items():
            setattr(obj, field_name, field_value)
        return obj


class _DefaultPolicyObjectSerializer(ObjectSerializer):
    def read(self, read_context):
        num_fields = read_context.read_var_uint32()
        _check_non_negative_size(num_fields, "object field")
        read_context.reserve_graph_memory(self._graph_memory_owner_bytes + num_fields * self._graph_memory_field_bytes)
        obj = self.type_.__new__(self.type_)
        read_context.reference(obj)
        for _ in range(num_fields):
            field_name = read_context.read_string()
            field_value = read_context.read_ref()
            setattr(obj, field_name, field_value)
        return obj


@dataclasses.dataclass
class NonExistEnum:
    value: int = -1
    name: str = ""


class NonExistEnumSerializer(Serializer):
    def __init__(self, type_resolver):
        super().__init__(type_resolver, NonExistEnum)
        self.need_to_write_ref = False
        self.read_data_always_advances = True

    @classmethod
    def support_subclass(cls) -> bool:
        return True

    def write(self, buffer, value):
        buffer.write_var_uint32(value.value)

    def read(self, buffer):
        value = buffer.read_var_uint32()
        return NonExistEnum(value=value)


class UnsupportedSerializer(Serializer):
    def write(self, write_context, value):
        write_context.handle_unsupported_write(value)

    def read(self, read_context):
        return read_context.handle_unsupported_read()


__all__ = [
    # Base serializers (imported)
    "Serializer",
    # Primitive serializers (imported)
    "BooleanSerializer",
    "ByteSerializer",
    "Int16Serializer",
    "Int32Serializer",
    "Int64Serializer",
    "FixedInt32Serializer",
    "FixedInt64Serializer",
    "Varint32Serializer",
    "Varint64Serializer",
    "TaggedInt64Serializer",
    "Uint8Serializer",
    "Uint16Serializer",
    "Uint32Serializer",
    "VarUint32Serializer",
    "Uint64Serializer",
    "VarUint64Serializer",
    "TaggedUint64Serializer",
    "Float16Serializer",
    "BoolArraySerializer",
    "Int8ArraySerializer",
    "Int16ArraySerializer",
    "Int32ArraySerializer",
    "Int64ArraySerializer",
    "UInt8ArraySerializer",
    "UInt16ArraySerializer",
    "UInt32ArraySerializer",
    "UInt64ArraySerializer",
    "Float16ArraySerializer",
    "BFloat16ArraySerializer",
    "Float32ArraySerializer",
    "Float64ArraySerializer",
    "Float32Serializer",
    "Float64Serializer",
    "BFloat16Serializer",
    "StringSerializer",
    "DateSerializer",
    "TimestampSerializer",
    "DurationSerializer",
    # Collection serializers (imported)
    "CollectionSerializer",
    "ListSerializer",
    "TupleSerializer",
    "NamedTupleSerializer",
    "StringArraySerializer",
    "SetSerializer",
    "MapSerializer",
    # Enum and slice serializers (imported)
    "EnumSerializer",
    "SliceSerializer",
    "UnionSerializer",
    # None serializer
    "NoneSerializer",
    # Pandas serializers
    "PandasRangeIndexSerializer",
    # Array serializers
    "FORY_ARRAY_SERIALIZERS",
    "FORY_ARRAY_WRAPPERS",
    "ForyArrayFieldSerializer",
    "ForyArrayListAdapterSerializer",
    "fory_array_serializer_type",
    "fory_array_wrapper_type",
    "PyArraySerializer",
    "DynamicPyArraySerializer",
    "Numpy1DArraySerializer",
    "NDArraySerializer",
    # Bytes serializers
    "BytesSerializer",
    "BytesBufferObject",
    "PickleBufferSerializer",
    "PickleBufferObject",
    "NDArrayBufferObject",
    # Object serializers
    "StatefulSerializer",
    "ReduceSerializer",
    "TypeSerializer",
    "ModuleSerializer",
    "MappingProxySerializer",
    "ObjectSerializer",
    # Function serializers
    "FunctionSerializer",
    "NativeFuncMethodSerializer",
    "MethodSerializer",
    # Enum helpers
    "NonExistEnum",
    "NonExistEnumSerializer",
    # Unsupported
    "UnsupportedSerializer",
    # Constants
    "typecode_dict",
    "typeid_code",
]
