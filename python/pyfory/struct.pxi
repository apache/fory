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

import dataclasses
import typing

from cpython.unicode cimport PyUnicode_InternFromString


cdef uint8_t _BASIC_FIELD_NOT_INLINE = 0xFF
cdef int64_t _STRUCT_REFERENCE_BYTES = sizeof(PyObject*)
# Lower-bound shallow owner costs for retained Python struct shapes. Normal objects retain an
# instance dict for field storage; slotted objects store field references in object slots.
cdef int64_t _SLOTTED_STRUCT_OWNER_BYTES = 4 * sizeof(PyObject*)
cdef int64_t _DICT_BACKED_STRUCT_OWNER_BYTES = 4 * sizeof(PyObject*)
cdef int64_t _INSTANCE_DICT_OWNER_BYTES = 8 * sizeof(PyObject*)


cdef struct FieldRuntimeInfo:
    uint8_t basic_type_id
    uint8_t is_nullable
    uint8_t track_ref
    uint8_t is_dynamic
    uint8_t compatible_scalar
    uint8_t field_exists
    uint8_t assign
    PyObject *field_name
    PyObject *serializer
    PyObject *validation_field_type
    PyObject *expected_typeinfo


@cython.final
cdef class DataClassSerializer(Serializer):
    # The Cython path keeps a compact per-field metadata table so hot struct
    # reads and writes can stay on typed branches instead of repeated Python lookups.
    cdef public dict _type_hints
    cdef public bint _has_slots
    cdef public bint _fields_from_typedef
    cdef public bint _has_missing_fields
    cdef bint _has_validation_fields
    cdef public list _field_names
    cdef public list _serializers
    cdef public dict _nullable_fields
    cdef public dict _ref_fields
    cdef public dict _dynamic_fields
    cdef public list _field_infos
    cdef public dict _field_metas
    cdef public dict _unwrapped_hints
    cdef public int32_t _hash
    cdef public tuple _field_name_interned
    cdef tuple _serializer_owner
    cdef tuple _validation_field_type_owner
    cdef tuple _expected_typeinfo_owner
    cdef public dict _default_values_factory
    cdef public int64_t _graph_memory_bytes
    cdef tuple _missing_field_defaults
    cdef public object _assign_fields
    cdef public object _assigned_field_names
    cdef public object _value_assignable_checker
    cdef public object _value_assigner
    cdef vector[FieldRuntimeInfo] _field_runtime_infos

    def __init__(
        self,
        type_resolver,
        clz: type,
        field_names: list = None,
        serializers: list = None,
        nullable_fields: dict = None,
        dynamic_fields: dict = None,
        ref_fields: dict = None,
        field_infos: list = None,
        fields_from_typedef: bint = False,
        type_hints_override: dict = None,
    ):
        super().__init__(type_resolver, clz)

        from pyfory.lib.mmh3 import hash_buffer
        from pyfory.struct import (
            _extract_field_infos,
            build_default_values_factory,
            compute_struct_fingerprint,
            compute_struct_meta,
            StructFieldSerializerVisitor,
        )
        from pyfory.type_util import get_type_hints, unwrap_optional, infer_field
        from pyfory.types import TypeId, is_primitive_type

        self._type_hints = type_hints_override if type_hints_override is not None else get_type_hints(clz)
        self._has_slots = hasattr(clz, "__slots__")

        self._fields_from_typedef = fields_from_typedef or (field_names is not None and serializers is not None)
        if field_infos is not None:
            self._field_infos = list(field_infos)
            self._field_names = [fi.name for fi in self._field_infos]
            self._serializers = [fi.serializer for fi in self._field_infos]
            self._nullable_fields = {fi.name: fi.nullable for fi in self._field_infos}
            self._ref_fields = {fi.name: fi.runtime_ref_tracking for fi in self._field_infos}
            self._dynamic_fields = {fi.name: fi.dynamic for fi in self._field_infos}
            self._field_metas = {}
        elif self._fields_from_typedef:
            self._field_names = list(field_names)
            self._serializers = list(serializers)
            self._nullable_fields = dict(nullable_fields) if nullable_fields is not None else {}
            self._ref_fields = dict(ref_fields) if ref_fields is not None else {}
            self._dynamic_fields = dict(dynamic_fields) if dynamic_fields is not None else {}
            self._field_infos = []
            self._field_metas = {}
        else:
            self._field_infos, self._field_metas = _extract_field_infos(type_resolver, clz, self._type_hints)
            if self._field_infos:
                self._field_names = [fi.name for fi in self._field_infos]
                self._serializers = [fi.serializer for fi in self._field_infos]
                self._nullable_fields = {fi.name: fi.nullable for fi in self._field_infos}
                self._ref_fields = {fi.name: fi.runtime_ref_tracking for fi in self._field_infos}
                self._dynamic_fields = {fi.name: fi.dynamic for fi in self._field_infos}
            else:
                self._field_names = self._get_field_names(clz)
                self._nullable_fields = dict(nullable_fields) if nullable_fields is not None else {}
                self._ref_fields = {}
                self._dynamic_fields = {}
                if self._field_names and not self._nullable_fields:
                    for field_name in self._field_names:
                        if field_name in self._type_hints:
                            unwrapped_type, is_optional = unwrap_optional(self._type_hints[field_name])
                            self._nullable_fields[field_name] = is_optional or not is_primitive_type(unwrapped_type)
                if serializers is None:
                    self._serializers = [None] * len(self._field_names)
                    visitor = StructFieldSerializerVisitor(type_resolver)
                    for index, key in enumerate(self._field_names):
                        unwrapped_type, _ = unwrap_optional(self._type_hints.get(key, typing.Any))
                        self._serializers[index] = infer_field(key, unwrapped_type, visitor, types_path=[])
                else:
                    self._serializers = list(serializers)

        self._unwrapped_hints = self._compute_unwrapped_hints()
        if self._fields_from_typedef:
            hash_str = compute_struct_fingerprint(
                type_resolver,
                self._field_names,
                self._serializers,
                self._nullable_fields,
                self._field_infos,
            )
            hash_bytes = hash_str.encode("utf-8")
            if len(hash_bytes) == 0:
                self._hash = 47
            else:
                full_hash = hash_buffer(hash_bytes, seed=47)[0]
                type_hash_32 = full_hash & 0xFFFFFFFF
                if full_hash & 0x80000000:
                    type_hash_32 -= 0x100000000
                self._hash = type_hash_32
        else:
            self._hash, self._field_names, self._serializers = compute_struct_meta(
                type_resolver,
                self._field_names,
                self._serializers,
                self._nullable_fields,
                self._field_infos,
            )

        self._field_name_interned = tuple(self._intern_field_name(name) for name in self._field_names)
        self._serializer_owner = tuple(self._serializers)
        if dataclasses.is_dataclass(clz):
            self._default_values_factory = build_default_values_factory(
                type_resolver, self._type_hints, dataclasses.fields(clz)
            )
        else:
            self._default_values_factory = {}
        self._build_fastpath_metadata()
        self._build_missing_field_defaults()
        if self._has_slots:
            self._graph_memory_bytes = (
                _SLOTTED_STRUCT_OWNER_BYTES + <int64_t>len(self._field_names) * _STRUCT_REFERENCE_BYTES
            )
        else:
            # Dict-backed instances retain an instance dict with key and value references per field.
            self._graph_memory_bytes = (
                _DICT_BACKED_STRUCT_OWNER_BYTES
                + _INSTANCE_DICT_OWNER_BYTES
                + <int64_t>len(self._field_names) * 2 * _STRUCT_REFERENCE_BYTES
            )

        if self._has_validation_fields:
            from pyfory.meta.typedef import coerce_assignable_value, is_value_assignable

            self._value_assignable_checker = is_value_assignable
            self._value_assigner = coerce_assignable_value
        else:
            self._value_assignable_checker = None
            self._value_assigner = None

    cdef object _intern_field_name(self, str name):
        cdef bytes encoded = name.encode("utf-8")
        cdef const char *ptr = encoded
        cdef object interned = PyUnicode_InternFromString(ptr)
        if interned is None:
            raise MemoryError("failed to intern field name")
        return interned

    cdef list _get_field_names(self, object clz):
        if hasattr(clz, "__dict__"):
            if dataclasses.is_dataclass(clz):
                return [field.name for field in dataclasses.fields(clz)]
            return sorted(self._type_hints.keys())
        if hasattr(clz, "__slots__"):
            slots = clz.__slots__
            if type(slots) is str:
                return [slots]
            return sorted(slots)
        return []

    cdef dict _compute_unwrapped_hints(self):
        from pyfory.type_util import unwrap_optional

        return {field_name: unwrap_optional(hint)[0] for field_name, hint in self._type_hints.items()}

    cdef inline uint8_t _resolve_basic_type_id(self, Serializer serializer, bint is_dynamic, object compatible_scalar_cls):
        cdef uint8_t type_id
        if is_dynamic or serializer is None:
            return _BASIC_FIELD_NOT_INLINE
        if isinstance(serializer, compatible_scalar_cls):
            return _BASIC_FIELD_NOT_INLINE
        type_id = <uint8_t>self.type_resolver.get_type_info(serializer.type_).type_id
        if type_id == <uint8_t>TypeId.BOOL:
            return type_id
        if type_id == <uint8_t>TypeId.INT8:
            return type_id
        if type_id == <uint8_t>TypeId.INT16:
            return type_id
        if type_id == <uint8_t>TypeId.INT32:
            return type_id
        if type_id == <uint8_t>TypeId.VARINT32:
            return type_id
        if type_id == <uint8_t>TypeId.INT64:
            return type_id
        if type_id == <uint8_t>TypeId.VARINT64:
            return type_id
        if type_id == <uint8_t>TypeId.TAGGED_INT64:
            return type_id
        if type_id == <uint8_t>TypeId.UINT8:
            return type_id
        if type_id == <uint8_t>TypeId.UINT16:
            return type_id
        if type_id == <uint8_t>TypeId.UINT32:
            return type_id
        if type_id == <uint8_t>TypeId.VAR_UINT32:
            return type_id
        if type_id == <uint8_t>TypeId.UINT64:
            return type_id
        if type_id == <uint8_t>TypeId.VAR_UINT64:
            return type_id
        if type_id == <uint8_t>TypeId.TAGGED_UINT64:
            return type_id
        if type_id == <uint8_t>TypeId.FLOAT32:
            return type_id
        if type_id == <uint8_t>TypeId.FLOAT64:
            return type_id
        if type_id == <uint8_t>TypeId.STRING:
            return type_id
        return _BASIC_FIELD_NOT_INLINE

    cdef void _build_fastpath_metadata(self):
        cdef Py_ssize_t i
        cdef object field_name
        cdef Serializer serializer
        cdef set current_fields
        cdef bint is_dynamic
        cdef bint is_nullable
        cdef bint is_tracking_ref
        cdef bint assign
        cdef FieldRuntimeInfo runtime_info
        cdef list validation_field_types
        cdef list expected_typeinfos
        cdef object validation_field_type
        cdef object expected_typeinfo
        cdef dict field_info_by_name
        cdef object fi_obj

        from pyfory.converter import CompatibleScalarFieldSerializer

        self._field_runtime_infos.clear()
        self._has_missing_fields = False
        self._has_validation_fields = False
        self.read_data_always_advances = not self.type_resolver.compatible
        current_fields = set(self._get_field_names(self.type_))
        self._field_runtime_infos.reserve(len(self._field_names))
        field_info_by_name = {fi.name: fi for fi in self._field_infos}
        self._assign_fields = [
            bool(getattr(self._field_infos[i], "assign", True))
            if (self._fields_from_typedef and i < len(self._field_infos))
            else bool(getattr(field_info_by_name.get(self._field_names[i]), "assign", True))
            for i in range(len(self._field_names))
        ]
        self._assigned_field_names = set()
        validation_field_types = []
        expected_typeinfos = []

        for i in range(len(self._field_names)):
            field_name = self._field_names[i]
            serializer = self._serializer_owner[i]
            is_nullable = bool(self._nullable_fields.get(field_name, False))
            is_tracking_ref = bool(self._ref_fields.get(field_name, False))
            is_dynamic = bool(self._dynamic_fields.get(field_name, False))
            assign = bool(self._assign_fields[i])
            if self._fields_from_typedef and i < len(self._field_infos):
                fi_obj = self._field_infos[i]
            else:
                fi_obj = field_info_by_name.get(field_name)
            validation_field_type = getattr(fi_obj, "validation_field_type", None) if fi_obj is not None else None
            expected_typeinfo = getattr(fi_obj, "expected_typeinfo", None) if fi_obj is not None else None
            validation_field_types.append(validation_field_type)
            expected_typeinfos.append(expected_typeinfo)
            if validation_field_type is not None:
                self._has_validation_fields = True
            runtime_info.basic_type_id = self._resolve_basic_type_id(serializer, is_dynamic, CompatibleScalarFieldSerializer)
            runtime_info.is_nullable = 1 if is_nullable else 0
            runtime_info.track_ref = 1 if is_tracking_ref else 0
            runtime_info.is_dynamic = 1 if is_dynamic else 0
            runtime_info.compatible_scalar = 1 if isinstance(serializer, CompatibleScalarFieldSerializer) else 0
            if (
                not self.read_data_always_advances
                and (
                    runtime_info.basic_type_id != _BASIC_FIELD_NOT_INLINE
                    or is_nullable
                    or is_tracking_ref
                    or is_dynamic
                    or (serializer is not None and serializer.read_data_always_advances)
                )
            ):
                self.read_data_always_advances = True
            runtime_info.field_exists = 1 if field_name in current_fields else 0
            runtime_info.assign = 1 if assign else 0
            if runtime_info.field_exists == 0 or runtime_info.assign == 0:
                self._has_missing_fields = True
            if runtime_info.field_exists != 0 and runtime_info.assign != 0:
                self._assigned_field_names.add(field_name)
            runtime_info.field_name = <PyObject *>self._field_name_interned[i]
            runtime_info.serializer = <PyObject *>serializer
            runtime_info.validation_field_type = <PyObject *>validation_field_type if validation_field_type is not None else NULL
            runtime_info.expected_typeinfo = <PyObject *>expected_typeinfo if expected_typeinfo is not None else NULL
            self._field_runtime_infos.push_back(runtime_info)
        self._validation_field_type_owner = tuple(validation_field_types)
        self._expected_typeinfo_owner = tuple(expected_typeinfos)

    cdef void _build_missing_field_defaults(self):
        cdef object missing_fields
        cdef list defaults
        cdef object field_name
        cdef object default_factory

        self._missing_field_defaults = ()
        if not self.type_resolver.compatible or not self._default_values_factory:
            return

        missing_fields = set(self._get_field_names(self.type_)) - self._assigned_field_names
        if not missing_fields:
            return

        defaults = []
        for field_name, default_factory in self._default_values_factory.items():
            if field_name in missing_fields:
                defaults.append((self._intern_field_name(field_name), default_factory))
        self._missing_field_defaults = tuple(defaults)

    cpdef inline write(self, WriteContext write_context, value):
        if not write_context.compatible:
            write_context.write_int32(self._hash)
        if self._has_slots:
            self._write_slots(write_context, value)
        else:
            self._write_dict(write_context, value)
        write_context.try_flush()

    cdef inline void _write_dict(self, WriteContext write_context, object value):
        cdef dict value_dict = value.__dict__
        cdef Py_ssize_t i
        cdef Py_ssize_t field_count = self._field_runtime_infos.size()
        cdef object field_value
        cdef object field_name
        cdef FieldRuntimeInfo *field_info

        for i in range(field_count):
            field_info = &self._field_runtime_infos[i]
            field_name = <object>field_info.field_name
            field_value = value_dict[field_name]
            self._write_field_value(write_context, field_info, field_value)

    cdef inline void _write_slots(self, WriteContext write_context, object value):
        cdef Py_ssize_t i
        cdef Py_ssize_t field_count = self._field_runtime_infos.size()
        cdef object field_name
        cdef object field_value
        cdef FieldRuntimeInfo *field_info

        for i in range(field_count):
            field_info = &self._field_runtime_infos[i]
            field_name = <object>field_info.field_name
            field_value = PyObject_GetAttr(value, field_name)
            self._write_field_value(write_context, field_info, field_value)

    cdef inline void _write_field_value(self, WriteContext write_context, FieldRuntimeInfo *field_info, object field_value):
        cdef uint8_t type_id = field_info.basic_type_id
        cdef bint is_nullable = field_info.is_nullable != 0
        cdef bint is_tracking_ref = field_info.track_ref != 0
        cdef bint is_dynamic = field_info.is_dynamic != 0
        cdef Serializer serializer

        if type_id != _BASIC_FIELD_NOT_INLINE:
            if is_nullable:
                if field_value is None:
                    write_context.write_int8(NULL_FLAG)
                else:
                    write_context.write_int8(NOT_NULL_VALUE_FLAG)
                    Fory_PyWriteBasicFieldToBuffer(field_value, write_context.c_buffer, type_id)
            else:
                Fory_PyWriteBasicFieldToBuffer(field_value, write_context.c_buffer, type_id)
            return

        serializer = <object>field_info.serializer
        if is_tracking_ref:
            if is_dynamic:
                write_context.write_ref(field_value)
            else:
                write_context.write_ref(field_value, serializer=serializer)
            return

        if is_nullable:
            if field_value is None:
                write_context.write_int8(NULL_FLAG)
                return
            write_context.write_int8(NOT_NULL_VALUE_FLAG)
        if is_dynamic:
            write_context.write_no_ref(field_value)
        else:
            write_context.write_no_ref(field_value, serializer=serializer)

    cpdef inline read(self, ReadContext read_context):
        cdef object obj
        cdef int32_t read_hash

        if read_context.policy is not DEFAULT_POLICY:
            read_context.policy.authorize_instantiation(self.type_)

        if not read_context.compatible:
            read_hash = read_context.read_int32()
            if read_hash != self._hash:
                from pyfory.error import TypeNotCompatibleError

                raise TypeNotCompatibleError(
                    f"Hash {read_hash} is not consistent with {self._hash} for type {self.type_}"
                )

        read_context.reserve_graph_memory_c(self._graph_memory_bytes)
        obj = self.type_.__new__(self.type_)
        read_context.reference(obj)
        if self._has_slots:
            self._read_slots(read_context, obj)
        else:
            self._read_dict(read_context, obj)

        if self._missing_field_defaults:
            if self._has_slots:
                self._apply_missing_defaults_slots(obj)
            else:
                self._apply_missing_defaults_dict(obj.__dict__)
        return obj

    cdef inline void _read_dict(self, ReadContext read_context, object obj):
        cdef dict obj_dict = obj.__dict__
        cdef Py_ssize_t i
        cdef Py_ssize_t field_count = self._field_runtime_infos.size()
        cdef object field_value
        cdef object field_name
        cdef FieldRuntimeInfo *field_info

        if not self._has_missing_fields:
            if not self._has_validation_fields:
                for i in range(field_count):
                    field_info = &self._field_runtime_infos[i]
                    field_value = self._read_field_value(read_context, field_info)
                    field_name = <object>field_info.field_name
                    obj_dict[field_name] = field_value
                return
            for i in range(field_count):
                field_info = &self._field_runtime_infos[i]
                field_value = self._read_field_value(read_context, field_info)
                field_name = <object>field_info.field_name
                if field_info.validation_field_type == NULL:
                    obj_dict[field_name] = field_value
                else:
                    obj_dict[field_name] = self._validate_or_default(field_name, field_value, field_info)
            return

        if not self._has_validation_fields:
            for i in range(field_count):
                field_info = &self._field_runtime_infos[i]
                if field_info.field_exists == 0 or field_info.assign == 0:
                    self._read_field_value(read_context, field_info)
                    continue
                field_value = self._read_field_value(read_context, field_info)
                field_name = <object>field_info.field_name
                obj_dict[field_name] = field_value
            return

        for i in range(field_count):
            field_info = &self._field_runtime_infos[i]
            if field_info.field_exists == 0 or field_info.assign == 0:
                self._read_field_value(read_context, field_info)
                continue
            field_value = self._read_field_value(read_context, field_info)
            field_name = <object>field_info.field_name
            if field_info.validation_field_type == NULL:
                obj_dict[field_name] = field_value
            else:
                obj_dict[field_name] = self._validate_or_default(field_name, field_value, field_info)

    cdef inline void _read_slots(self, ReadContext read_context, object obj):
        cdef Py_ssize_t i
        cdef Py_ssize_t field_count = self._field_runtime_infos.size()
        cdef object field_value
        cdef object field_name
        cdef FieldRuntimeInfo *field_info

        if not self._has_missing_fields:
            if not self._has_validation_fields:
                for i in range(field_count):
                    field_info = &self._field_runtime_infos[i]
                    field_value = self._read_field_value(read_context, field_info)
                    field_name = <object>field_info.field_name
                    PyObject_SetAttr(obj, field_name, field_value)
                return
            for i in range(field_count):
                field_info = &self._field_runtime_infos[i]
                field_value = self._read_field_value(read_context, field_info)
                field_name = <object>field_info.field_name
                if field_info.validation_field_type == NULL:
                    PyObject_SetAttr(obj, field_name, field_value)
                else:
                    PyObject_SetAttr(
                        obj,
                        field_name,
                        self._validate_or_default(field_name, field_value, field_info),
                    )
            return

        if not self._has_validation_fields:
            for i in range(field_count):
                field_info = &self._field_runtime_infos[i]
                if field_info.field_exists == 0 or field_info.assign == 0:
                    self._read_field_value(read_context, field_info)
                    continue
                field_value = self._read_field_value(read_context, field_info)
                field_name = <object>field_info.field_name
                PyObject_SetAttr(obj, field_name, field_value)
            return

        for i in range(field_count):
            field_info = &self._field_runtime_infos[i]
            if field_info.field_exists == 0 or field_info.assign == 0:
                self._read_field_value(read_context, field_info)
                continue
            field_value = self._read_field_value(read_context, field_info)
            field_name = <object>field_info.field_name
            if field_info.validation_field_type == NULL:
                PyObject_SetAttr(obj, field_name, field_value)
            else:
                PyObject_SetAttr(
                    obj,
                    field_name,
                    self._validate_or_default(field_name, field_value, field_info),
                )

    cdef inline object _read_field_value(self, ReadContext read_context, FieldRuntimeInfo *field_info):
        cdef uint8_t type_id = field_info.basic_type_id
        cdef bint is_nullable = field_info.is_nullable != 0
        cdef bint is_tracking_ref = field_info.track_ref != 0
        cdef bint is_dynamic = field_info.is_dynamic != 0
        cdef int8_t flag
        cdef Serializer serializer

        if type_id != _BASIC_FIELD_NOT_INLINE:
            if is_nullable and read_context.read_int8() == NULL_FLAG:
                return None
            return Fory_PyReadBasicFieldFromBuffer(read_context.c_buffer, type_id)

        serializer = <object>field_info.serializer
        if is_tracking_ref:
            if is_dynamic:
                if field_info.expected_typeinfo != NULL:
                    return read_context.read_ref_expected(<TypeInfo>field_info.expected_typeinfo)
                return read_context.read_ref()
            return read_context.read_ref(serializer=serializer)
        if is_nullable:
            flag = read_context.read_int8()
            if flag == NULL_FLAG:
                return None
            if field_info.compatible_scalar != 0 and flag != NOT_NULL_VALUE_FLAG:
                from pyfory.error import ForyInvalidDataError

                raise ForyInvalidDataError(f"Invalid compatible scalar null flag: {flag}")
        if is_dynamic:
            if field_info.expected_typeinfo != NULL:
                return read_context.read_no_ref_expected(<TypeInfo>field_info.expected_typeinfo)
            return read_context.read_no_ref()
        return read_context.read_non_ref(serializer)

    cdef inline object _default_field_value(self, object field_name):
        cdef object default_factory = self._default_values_factory.get(field_name)
        if default_factory is None:
            return None
        return default_factory()

    cdef inline object _validate_or_default(self, object field_name, object field_value, FieldRuntimeInfo *field_info):
        if field_info.validation_field_type != NULL:
            if not self._value_assignable_checker(field_value, <object>field_info.validation_field_type):
                return self._default_field_value(field_name)
            return self._value_assigner(field_value, <object>field_info.validation_field_type)
        return field_value

    cdef inline void _apply_missing_defaults_dict(self, dict obj_dict):
        cdef object field_name
        cdef object default_factory

        for field_name, default_factory in self._missing_field_defaults:
            obj_dict[field_name] = default_factory()

    cdef inline void _apply_missing_defaults_slots(self, object obj):
        cdef object field_name
        cdef object default_factory

        for field_name, default_factory in self._missing_field_defaults:
            PyObject_SetAttr(obj, field_name, default_factory())


@cython.final
cdef class DataClassStubSerializer(Serializer):
    # Keep a lazy stub so recursive dataclass registration can install the real
    # serializer on first use without re-entering construction.
    cpdef write(self, WriteContext write_context, value):
        self._replace().write(write_context, value)

    cpdef read(self, ReadContext read_context):
        return self._replace().read(read_context)

    cpdef object _replace(self):
        cdef TypeInfo typeinfo = self.type_resolver.get_type_info(self.type_)
        typeinfo.serializer = DataClassSerializer(self.type_resolver, self.type_)
        return typeinfo.serializer
