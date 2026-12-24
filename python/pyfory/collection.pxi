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

"""
High-performance Cython collection serializers.

These stay separate from the pure-Python collection serializers because list/tuple
bulk IO, primitive collection fast paths, and chunked map encoding all benefit
from direct Cython access to the active WriteContext / ReadContext.
"""

cdef int8_t COLL_DEFAULT_FLAG = 0b0
cdef int8_t COLL_TRACKING_REF = 0b1
cdef int8_t COLL_HAS_NULL = 0b10
cdef int8_t COLL_IS_DECL_ELEMENT_TYPE = 0b100
cdef int8_t COLL_IS_SAME_TYPE = 0b1000

cdef int MAX_CHUNK_SIZE = 255
cdef int8_t TRACKING_KEY_REF = 0b1
cdef int8_t KEY_HAS_NULL = 0b10
cdef int8_t KEY_DECL_TYPE = 0b100
cdef int8_t TRACKING_VALUE_REF = 0b1000
cdef int8_t VALUE_HAS_NULL = 0b10000
cdef int8_t VALUE_DECL_TYPE = 0b100000
cdef int8_t KV_NULL = KEY_HAS_NULL | VALUE_HAS_NULL
cdef int8_t NULL_KEY_VALUE_DECL_TYPE = KEY_HAS_NULL | VALUE_DECL_TYPE
cdef int8_t NULL_KEY_VALUE_DECL_TYPE_TRACKING_REF = KEY_HAS_NULL | VALUE_DECL_TYPE | TRACKING_VALUE_REF
cdef int8_t NULL_VALUE_KEY_DECL_TYPE = VALUE_HAS_NULL | KEY_DECL_TYPE
cdef int8_t NULL_VALUE_KEY_DECL_TYPE_TRACKING_REF = VALUE_HAS_NULL | KEY_DECL_TYPE | TRACKING_KEY_REF
cdef int64_t _REFERENCE_BYTES = sizeof(PyObject*)
# Lower-bound shallow owner costs for retained Python collection objects. Element, key, and value
# slots are charged separately by count below; these are not Fory wire header sizes.
cdef int64_t _LIST_OWNER_BYTES = 4 * sizeof(PyObject*)
cdef int64_t _TUPLE_OWNER_BYTES = 3 * sizeof(PyObject*)
cdef int64_t _SET_OWNER_BYTES = 6 * sizeof(PyObject*)
cdef int64_t _DICT_OWNER_BYTES = 8 * sizeof(PyObject*)
cdef int64_t _UNBACKED_CONTAINER_CHECK_INTERVAL = 1024
ctypedef PyObject *PyObjectPtr


cdef extern from *:
    """
    static inline void fory_list_set_size(PyObject *list, Py_ssize_t size) {
#if PY_VERSION_HEX >= 0x030900A4
      Py_SET_SIZE(list, size);
#else
      Py_SIZE(list) = size;
#endif
    }
    static inline Py_ssize_t fory_list_allocated(PyObject *list) {
      return ((PyListObject *)list)->allocated;
    }
    """
    void fory_list_set_size(object list_, Py_ssize_t size) noexcept
    Py_ssize_t fory_list_allocated(object list_) noexcept


cdef void raise_invalid_map_chunk_size(int chunk_size, int remaining):
    raise ValueError(
        f"Invalid map chunk size {chunk_size}, remaining entries {remaining}"
    )


cdef void raise_missing_declared_serializer(uint8_t owner):
    if owner == 0:
        raise ValueError("Missing serializer for declared collection element type")
    if owner == 1:
        raise ValueError("Missing serializer for declared map key type")
    raise ValueError("Missing serializer for declared map value type")


cdef void raise_modified_published_list():
    raise ValueError("Published list was modified while being deserialized")


cdef inline bint prepare_published_list(
    list list_, RefReader ref_reader
) noexcept:
    if not ref_reader.track_ref or ref_reader.last_preserved_ref_id() == NOT_NULL_VALUE_FLAG:
        return False
    # PyList_New leaves NULL slots. Keep the reserved backing store, but expose
    # only the initialized prefix while a child can reach this list by REF. If
    # a child fails, list cleanup therefore decrefs only that valid prefix.
    fory_list_set_size(list_, 0)
    return True


cdef inline int append_reserved_list_item(
    list list_, Py_ssize_t index, object item
) except -1:
    cdef PyObject **items
    if Py_SIZE(list_) != index or fory_list_allocated(list_) <= index:
        raise_modified_published_list()
    # A policy-approved child can call Python before returning. Reload the
    # backing pointer after that call so a reentrant mutation cannot stale it.
    items = fory_sequence_get_items(list_)
    Py_INCREF(item)
    items[index] = <PyObject *>item
    fory_list_set_size(list_, index + 1)
    return 0


cdef inline void ensure_container_allocation(ReadContext read_context, int64_t count):
    cdef int64_t required = count - read_context.remaining_unbacked_container_items
    if required > 0:
        read_context.check_readable_bytes_c(<int32_t>required)


cdef inline void settle_unbacked_container_items(
    ReadContext read_context,
    int64_t completed,
    uint32_t start_index,
):
    cdef int64_t consumed = <int64_t>read_context.c_buffer.reader_index() - start_index
    if completed > consumed:
        read_context.reserve_unbacked_container_items_c(completed - consumed)


cdef class ListSerializer


cdef inline bint needs_element_type_info(uint8_t type_id):
    return (
        type_id == <uint8_t>TypeId.STRUCT
        or type_id == <uint8_t>TypeId.TYPED_STRUCT
        or type_id == <uint8_t>TypeId.NAMED_STRUCT
        or type_id == <uint8_t>TypeId.COMPATIBLE_STRUCT
        or type_id == <uint8_t>TypeId.EXT
        or type_id == <uint8_t>TypeId.TYPED_EXT
        or type_id == <uint8_t>TypeId.NAMED_EXT
    )


cdef class CollectionSerializer(Serializer):
    # Element serializers may be Cython or pure-Python implementations.
    cdef Serializer elem_serializer
    cdef int8_t elem_tracking_ref
    cdef object elem_type
    cdef TypeInfo elem_type_info
    cdef TypeInfo _expected_elem_type_info

    def __init__(self, type_resolver, type_, elem_serializer=None, elem_tracking_ref=None, elem_type_info=None):
        super().__init__(type_resolver, type_)
        self.read_data_always_advances = True
        self.elem_serializer = elem_serializer
        if elem_tracking_ref is not None:
            self.elem_tracking_ref = <int8_t>(1 if elem_tracking_ref else 0)
        else:
            self.elem_tracking_ref = -1
        if elem_serializer is None:
            self.elem_type = None
            self.elem_type_info = self.type_resolver.get_type_info(None)
            self._expected_elem_type_info = elem_type_info
        else:
            self.elem_type = elem_serializer.type_
            self.elem_type_info = (
                elem_type_info if elem_type_info is not None else self.type_resolver.get_type_info(self.elem_type)
            )
            self._expected_elem_type_info = self.elem_type_info
            if elem_tracking_ref is None:
                self.elem_tracking_ref = <int8_t>elem_serializer.need_to_write_ref

    cdef inline TypeInfo write_header(self, WriteContext write_context, value, int8_t *collect_flag_ptr):
        cdef int8_t collect_flag = COLL_DEFAULT_FLAG
        cdef object elem_type = self.elem_type
        cdef TypeInfo elem_type_info = self.elem_type_info
        cdef bint has_null = False
        cdef bint has_same_type = True
        cdef PyObject **items = fory_sequence_get_items(value)
        cdef PyObject *item
        cdef PyTypeObject *first_type = NULL
        cdef Py_ssize_t i
        cdef Py_ssize_t size = Py_SIZE(value)

        if elem_type is None:
            if items != NULL:
                for i in range(size):
                    item = items[i]
                    if item == <PyObject *>None:
                        has_null = True
                        continue
                    if first_type == NULL:
                        first_type = item.ob_type
                    elif has_same_type and item.ob_type != first_type:
                        has_same_type = False
                if first_type != NULL:
                    elem_type = <object>first_type
            else:
                for item_obj in value:
                    if item_obj is None:
                        has_null = True
                        continue
                    if elem_type is None:
                        elem_type = type(item_obj)
                    elif has_same_type and type(item_obj) is not elem_type:
                        has_same_type = False
            if has_same_type:
                collect_flag |= COLL_IS_SAME_TYPE
                if elem_type is not None:
                    elem_type_info = self.type_resolver.get_type_info(elem_type)
        else:
            collect_flag |= COLL_IS_SAME_TYPE
            if not needs_element_type_info(elem_type_info.type_id):
                collect_flag |= COLL_IS_DECL_ELEMENT_TYPE
            if items != NULL:
                for i in range(size):
                    if items[i] == <PyObject *>None:
                        has_null = True
                        break
            else:
                for item_obj in value:
                    if item_obj is None:
                        has_null = True
                        break

        if has_null:
            collect_flag |= COLL_HAS_NULL
        if write_context.track_ref:
            if self.elem_tracking_ref == 1:
                collect_flag |= COLL_TRACKING_REF
            elif self.elem_tracking_ref == -1:
                if not has_same_type or elem_type_info.serializer.need_to_write_ref:
                    collect_flag |= COLL_TRACKING_REF

        write_context.write_var_uint32(size)
        write_context.write_int8(collect_flag)
        if has_same_type and (collect_flag & COLL_IS_DECL_ELEMENT_TYPE) == 0:
            self.type_resolver.write_type_info(write_context, elem_type_info)
        collect_flag_ptr[0] = collect_flag
        return elem_type_info

    cpdef write(self, WriteContext write_context, value):
        cdef int8_t collect_flag
        cdef TypeInfo elem_type_info
        cdef Serializer elem_serializer

        if len(value) == 0:
            write_context.write_var_uint32(0)
            return

        elem_type_info = self.write_header(write_context, value, &collect_flag)
        elem_serializer = self.elem_serializer
        if (collect_flag & COLL_IS_DECL_ELEMENT_TYPE) == 0 or elem_serializer is None:
            elem_serializer = elem_type_info.serializer

        if (collect_flag & COLL_IS_SAME_TYPE) != 0:
            if (collect_flag & COLL_HAS_NULL) == 0:
                if Fory_CanUsePrimitiveCollectionFastpath(elem_type_info.type_id):
                    self._write_primitive_fastpath(write_context, value, elem_type_info.type_id)
                elif (collect_flag & COLL_TRACKING_REF) == 0:
                    self._write_same_type_no_ref(write_context, value, elem_serializer)
                else:
                    self._write_same_type_ref(write_context, value, elem_serializer)
            elif (collect_flag & COLL_TRACKING_REF) != 0:
                self._write_same_type_ref(write_context, value, elem_serializer)
            else:
                self._write_same_type_has_null(write_context, value, elem_serializer)
            return

        self._write_different_types(write_context, value, collect_flag)

    cdef inline void _write_primitive_fastpath(self, WriteContext write_context, value, uint8_t type_id):
        Fory_PyPrimitiveCollectionWriteToBuffer(value, write_context.c_buffer, type_id)

    cdef inline void _read_primitive_fastpath(self, ReadContext read_context, int64_t len_, object collection_, uint8_t type_id):
        Fory_PyPrimitiveCollectionReadFromBuffer(collection_, read_context.c_buffer, len_, type_id)

    cpdef _write_same_type_no_ref(self, WriteContext write_context, value, Serializer serializer):
        cdef PyObject **items = fory_sequence_get_items(value)
        cdef Py_ssize_t i
        cdef Py_ssize_t size
        if items != NULL:
            size = Py_SIZE(value)
            for i in range(size):
                serializer.write(write_context, <object>items[i])
            return
        for item in value:
            serializer.write(write_context, item)

    cpdef _read_same_type_no_ref(self, ReadContext read_context, int64_t len_, object collection_, Serializer serializer):
        cdef PyObject **items = fory_sequence_get_items(collection_)
        cdef bint is_list = type(collection_) is list
        cdef int64_t i
        cdef object obj
        read_context.increase_depth()
        if items != NULL:
            if is_list and Py_SIZE(collection_) == 0:
                for i in range(len_):
                    obj = read_context.read_non_ref(serializer)
                    append_reserved_list_item(collection_, i, obj)
                read_context.decrease_depth()
                return
            for i in range(len_):
                obj = read_context.read_non_ref(serializer)
                Py_INCREF(obj)
                if is_list:
                    PyList_SET_ITEM(collection_, i, obj)
                else:
                    PyTuple_SET_ITEM(collection_, i, obj)
            read_context.decrease_depth()
            return
        for i in range(len_):
            self._add_element(collection_, i, read_context.read_non_ref(serializer))
        read_context.decrease_depth()

    cdef void _read_same_type_no_ref_guarded(
        self,
        ReadContext read_context,
        int64_t len_,
        object collection_,
        Serializer serializer,
    ):
        cdef PyObject **items = fory_sequence_get_items(collection_)
        cdef bint is_list = type(collection_) is list
        cdef int64_t i
        cdef int64_t window_items = 0
        cdef uint32_t window_start = read_context.c_buffer.reader_index()
        cdef object obj
        read_context.increase_depth()
        if items != NULL:
            if is_list and Py_SIZE(collection_) == 0:
                for i in range(len_):
                    obj = read_context.read_non_ref(serializer)
                    append_reserved_list_item(collection_, i, obj)
                    window_items += 1
                    if window_items == _UNBACKED_CONTAINER_CHECK_INTERVAL:
                        settle_unbacked_container_items(read_context, window_items, window_start)
                        window_start = read_context.c_buffer.reader_index()
                        window_items = 0
            else:
                for i in range(len_):
                    obj = read_context.read_non_ref(serializer)
                    Py_INCREF(obj)
                    if is_list:
                        PyList_SET_ITEM(collection_, i, obj)
                    else:
                        PyTuple_SET_ITEM(collection_, i, obj)
                    window_items += 1
                    if window_items == _UNBACKED_CONTAINER_CHECK_INTERVAL:
                        settle_unbacked_container_items(read_context, window_items, window_start)
                        window_start = read_context.c_buffer.reader_index()
                        window_items = 0
        else:
            for i in range(len_):
                self._add_element(collection_, i, read_context.read_non_ref(serializer))
                window_items += 1
                if window_items == _UNBACKED_CONTAINER_CHECK_INTERVAL:
                    settle_unbacked_container_items(read_context, window_items, window_start)
                    window_start = read_context.c_buffer.reader_index()
                    window_items = 0
        if window_items != 0:
            settle_unbacked_container_items(read_context, window_items, window_start)
        read_context.decrease_depth()

    cpdef _write_same_type_has_null(self, WriteContext write_context, value, Serializer serializer):
        cdef PyObject **items = fory_sequence_get_items(value)
        cdef PyObject *item
        cdef Py_ssize_t i
        cdef Py_ssize_t size
        if items != NULL:
            size = Py_SIZE(value)
            for i in range(size):
                item = items[i]
                if item == <PyObject *>None:
                    write_context.write_int8(NULL_FLAG)
                else:
                    write_context.write_int8(NOT_NULL_VALUE_FLAG)
                    serializer.write(write_context, <object>item)
            return
        for item_obj in value:
            if item_obj is None:
                write_context.write_int8(NULL_FLAG)
            else:
                write_context.write_int8(NOT_NULL_VALUE_FLAG)
                serializer.write(write_context, item_obj)

    cpdef _read_same_type_has_null(self, ReadContext read_context, int64_t len_, object collection_, Serializer serializer):
        cdef int8_t flag
        cdef PyObject **items = fory_sequence_get_items(collection_)
        cdef bint is_list = type(collection_) is list
        cdef int64_t i
        cdef object obj
        read_context.increase_depth()
        if items != NULL:
            if is_list and Py_SIZE(collection_) == 0:
                for i in range(len_):
                    flag = read_context.read_int8()
                    if flag == NULL_FLAG:
                        obj = None
                    else:
                        obj = read_context.read_non_ref(serializer)
                    append_reserved_list_item(collection_, i, obj)
                read_context.decrease_depth()
                return
            for i in range(len_):
                flag = read_context.read_int8()
                if flag == NULL_FLAG:
                    obj = None
                else:
                    obj = read_context.read_non_ref(serializer)
                Py_INCREF(obj)
                if is_list:
                    PyList_SET_ITEM(collection_, i, obj)
                else:
                    PyTuple_SET_ITEM(collection_, i, obj)
            read_context.decrease_depth()
            return
        for i in range(len_):
            flag = read_context.read_int8()
            if flag == NULL_FLAG:
                self._add_element(collection_, i, None)
            else:
                self._add_element(collection_, i, read_context.read_non_ref(serializer))
        read_context.decrease_depth()

    cpdef _write_same_type_ref(self, WriteContext write_context, value, Serializer serializer):
        cdef RefWriter ref_writer = write_context.ref_writer
        # Hoist the raw CBuffer* once for the loop. Ref tracking only needs
        # primitive flag writes here, so it should not bounce through Buffer.
        cdef CBuffer * c_buffer = write_context.c_buffer
        cdef PyObject **items = fory_sequence_get_items(value)
        cdef Py_ssize_t i
        cdef Py_ssize_t size
        if items != NULL:
            size = Py_SIZE(value)
            for i in range(size):
                item_obj = <object>items[i]
                if not ref_writer.write_ref_or_null(c_buffer, item_obj):
                    serializer.write(write_context, item_obj)
            return
        for item_obj in value:
            if not ref_writer.write_ref_or_null(c_buffer, item_obj):
                serializer.write(write_context, item_obj)

    cpdef _read_same_type_ref(self, ReadContext read_context, int64_t len_, object collection_, Serializer serializer):
        cdef RefReader ref_reader = read_context.ref_reader
        # Keep a local Buffer for the ref-tracking loop so the reader can reuse
        # the same typed buffer/error carrier on each flag read.
        cdef Buffer buffer = read_context.buffer
        cdef PyObject **items = fory_sequence_get_items(collection_)
        cdef bint is_list = type(collection_) is list
        cdef int64_t i
        cdef int32_t ref_id
        cdef object obj
        read_context.increase_depth()
        if items != NULL:
            if is_list and Py_SIZE(collection_) == 0:
                for i in range(len_):
                    ref_id = ref_reader.try_preserve_ref_id(buffer)
                    if ref_id < NOT_NULL_VALUE_FLAG:
                        obj = ref_reader.get_read_ref()
                    else:
                        obj = serializer.read(read_context)
                        ref_reader.set_read_ref(ref_id, obj)
                    append_reserved_list_item(collection_, i, obj)
                read_context.decrease_depth()
                return
            for i in range(len_):
                ref_id = ref_reader.try_preserve_ref_id(buffer)
                if ref_id < NOT_NULL_VALUE_FLAG:
                    obj = ref_reader.get_read_ref()
                else:
                    obj = serializer.read(read_context)
                    ref_reader.set_read_ref(ref_id, obj)
                Py_INCREF(obj)
                if is_list:
                    PyList_SET_ITEM(collection_, i, obj)
                else:
                    PyTuple_SET_ITEM(collection_, i, obj)
            read_context.decrease_depth()
            return
        for i in range(len_):
            ref_id = ref_reader.try_preserve_ref_id(buffer)
            if ref_id < NOT_NULL_VALUE_FLAG:
                obj = ref_reader.get_read_ref()
            else:
                obj = serializer.read(read_context)
                ref_reader.set_read_ref(ref_id, obj)
            self._add_element(collection_, i, obj)
        read_context.decrease_depth()

    cpdef _write_different_types(self, WriteContext write_context, value, int8_t collect_flag):
        cdef bint tracking_ref = (collect_flag & COLL_TRACKING_REF) != 0
        cdef bint has_null = (collect_flag & COLL_HAS_NULL) != 0
        cdef RefWriter ref_writer = write_context.ref_writer
        # This path mixes primitive fast branches with ref tracking, so keep the
        # raw CBuffer* local for the ref flag writes.
        cdef CBuffer * c_buffer = write_context.c_buffer
        cdef TypeInfo typeinfo
        cdef PyObject **items = fory_sequence_get_items(value)
        cdef Py_ssize_t size = Py_SIZE(value)
        cdef Py_ssize_t i
        cdef PyObject *item
        cdef PyTypeObject *item_type
        cdef object item_obj

        if tracking_ref:
            if items != NULL:
                for i in range(size):
                    item = items[i]
                    item_obj = <object> item
                    item_type = item.ob_type
                    if item_type == <PyTypeObject *> str:
                        write_context.write_int16(NOT_NULL_STRING_FLAG)
                        write_context.write_string(item_obj)
                    elif item_type == <PyTypeObject *> int:
                        write_context.write_int8(NOT_NULL_VALUE_FLAG)
                        typeinfo = self.type_resolver.get_type_info(<object> item_type)
                        self.type_resolver.write_type_info(write_context, typeinfo)
                        typeinfo.serializer.write(write_context, item_obj)
                    elif item_type == <PyTypeObject *> bool:
                        write_context.write_int16(NOT_NULL_BOOL_FLAG)
                        write_context.write_bool(item_obj)
                    elif item_type == <PyTypeObject *> float:
                        write_context.write_int16(NOT_NULL_FLOAT64_FLAG)
                        write_context.write_double(item_obj)
                    else:
                        if not ref_writer.write_ref_or_null(c_buffer, item_obj):
                            typeinfo = self.type_resolver.get_type_info(<object> item_type)
                            self.type_resolver.write_type_info(write_context, typeinfo)
                            typeinfo.serializer.write(write_context, item_obj)
                return
            for item_obj in value:
                if type(item_obj) is str:
                    write_context.write_int16(NOT_NULL_STRING_FLAG)
                    write_context.write_string(item_obj)
                elif type(item_obj) is int:
                    write_context.write_int8(NOT_NULL_VALUE_FLAG)
                    typeinfo = self.type_resolver.get_type_info(int)
                    self.type_resolver.write_type_info(write_context, typeinfo)
                    typeinfo.serializer.write(write_context, item_obj)
                elif type(item_obj) is bool:
                    write_context.write_int16(NOT_NULL_BOOL_FLAG)
                    write_context.write_bool(item_obj)
                elif type(item_obj) is float:
                    write_context.write_int16(NOT_NULL_FLOAT64_FLAG)
                    write_context.write_double(item_obj)
                else:
                    if not ref_writer.write_ref_or_null(c_buffer, item_obj):
                        typeinfo = self.type_resolver.get_type_info(type(item_obj))
                        self.type_resolver.write_type_info(write_context, typeinfo)
                        typeinfo.serializer.write(write_context, item_obj)
            return
        if not has_null:
            if items != NULL:
                for i in range(size):
                    item = items[i]
                    item_obj = <object> item
                    typeinfo = self.type_resolver.get_type_info(<object> item.ob_type)
                    self.type_resolver.write_type_info(write_context, typeinfo)
                    typeinfo.serializer.write(write_context, item_obj)
                return
            for item_obj in value:
                typeinfo = self.type_resolver.get_type_info(type(item_obj))
                self.type_resolver.write_type_info(write_context, typeinfo)
                typeinfo.serializer.write(write_context, item_obj)
            return
        if items != NULL:
            for i in range(size):
                item = items[i]
                if item == <PyObject *>None:
                    write_context.write_int8(NULL_FLAG)
                else:
                    item_obj = <object> item
                    write_context.write_int8(NOT_NULL_VALUE_FLAG)
                    typeinfo = self.type_resolver.get_type_info(<object> item.ob_type)
                    self.type_resolver.write_type_info(write_context, typeinfo)
                    typeinfo.serializer.write(write_context, item_obj)
            return
        for item_obj in value:
            if item_obj is None:
                write_context.write_int8(NULL_FLAG)
            else:
                write_context.write_int8(NOT_NULL_VALUE_FLAG)
                typeinfo = self.type_resolver.get_type_info(type(item_obj))
                self.type_resolver.write_type_info(write_context, typeinfo)
                typeinfo.serializer.write(write_context, item_obj)

    cpdef _add_element(self, object collection_, int64_t index, object element):
        raise NotImplementedError


cdef inline object get_next_element(
    ReadContext read_context,
    Buffer buffer,
    RefReader ref_reader,
    TypeResolver type_resolver,
    TypeInfo expected_typeinfo=None,
):
    cdef int32_t ref_id = ref_reader.try_preserve_ref_id(buffer)
    cdef TypeInfo typeinfo
    cdef object obj
    if ref_id < NOT_NULL_VALUE_FLAG:
        return ref_reader.get_read_ref()
    typeinfo = type_resolver.read_type_info(read_context, expected_typeinfo)
    obj = typeinfo.serializer.read(read_context)
    ref_reader.set_read_ref(ref_id, obj)
    return obj


cdef class ListSerializer(CollectionSerializer):
    cpdef read(self, ReadContext read_context):
        # Hoist Buffer once for the entire collection read. The element loops
        # below hit the buffer repeatedly and should not reload it from the
        # context on every scalar read.
        cdef Buffer buffer = read_context.buffer
        cdef int32_t len_ = buffer.read_var_uint32()
        cdef list list_
        cdef int8_t collect_flag
        cdef TypeInfo typeinfo
        cdef TypeResolver type_resolver = self.type_resolver
        cdef RefReader ref_reader = read_context.ref_reader
        cdef Serializer elem_serializer = self.elem_serializer
        cdef uint8_t type_id = 0
        cdef bint tracking_ref
        cdef bint has_null
        cdef int8_t head_flag
        cdef int32_t ref_id
        cdef int64_t i
        cdef int64_t graph_bytes
        cdef bint element_read_always_advances
        cdef bint published_list = False
        if len_ < 0:
            raise ValueError("Container element count is negative")
        graph_bytes = _LIST_OWNER_BYTES + <int64_t>len_ * _REFERENCE_BYTES
        read_context.reserve_graph_memory_c(graph_bytes)
        if len_ == 0:
            list_ = PyList_New(0)
            return list_

        collect_flag = buffer.read_int8()
        # IMPORTANT: collection readers must obey the ref/null bits written on
        # the wire, not local Python/Cython element metadata that may imply a
        # different ref policy. Shared xlang tests intentionally deserialize
        # one ref policy and then serialize another local payload. DO NOT
        # REMOVE this comment.
        if (
            collect_flag == (COLL_IS_SAME_TYPE | COLL_IS_DECL_ELEMENT_TYPE)
            and elem_serializer is not None
            and elem_serializer.read_data_always_advances
        ):
            read_context.check_readable_bytes_c(len_)
            list_ = PyList_New(len_)
            type_id = self.elem_type_info.type_id
            if Fory_CanUsePrimitiveCollectionFastpath(type_id):
                self._read_primitive_fastpath(read_context, len_, list_, type_id)
                read_context.reference(list_)
                return list_
            published_list = prepare_published_list(list_, ref_reader)
            read_context.reference(list_)
            self._read_same_type_no_ref(read_context, len_, list_, elem_serializer)
            return list_
        if (collect_flag & COLL_IS_SAME_TYPE) != 0:
            if (collect_flag & COLL_IS_DECL_ELEMENT_TYPE) == 0:
                typeinfo = type_resolver.read_type_info(
                    read_context,
                    self._expected_elem_type_info,
                )
                elem_serializer = typeinfo.serializer
            else:
                if elem_serializer is None:
                    raise_missing_declared_serializer(0)
                typeinfo = self.elem_type_info
        element_read_always_advances = (
            (collect_flag & (COLL_TRACKING_REF | COLL_HAS_NULL)) != 0
            or (collect_flag & COLL_IS_SAME_TYPE) == 0
            or elem_serializer.read_data_always_advances
        )
        if element_read_always_advances:
            read_context.check_readable_bytes_c(len_)
        else:
            ensure_container_allocation(read_context, len_)
        list_ = PyList_New(len_)
        if (collect_flag & (COLL_IS_SAME_TYPE | COLL_HAS_NULL)) == COLL_IS_SAME_TYPE:
            type_id = typeinfo.type_id
            if Fory_CanUsePrimitiveCollectionFastpath(type_id):
                self._read_primitive_fastpath(read_context, len_, list_, type_id)
                read_context.reference(list_)
                return list_
        published_list = prepare_published_list(list_, ref_reader)
        read_context.reference(list_)
        if (collect_flag & COLL_IS_SAME_TYPE) != 0:
            if (collect_flag & COLL_HAS_NULL) == 0:
                if (collect_flag & COLL_TRACKING_REF) == 0:
                    if element_read_always_advances:
                        self._read_same_type_no_ref(read_context, len_, list_, elem_serializer)
                    else:
                        self._read_same_type_no_ref_guarded(read_context, len_, list_, elem_serializer)
                else:
                    self._read_same_type_ref(read_context, len_, list_, elem_serializer)
            elif (collect_flag & COLL_TRACKING_REF) != 0:
                self._read_same_type_ref(read_context, len_, list_, elem_serializer)
            else:
                self._read_same_type_has_null(read_context, len_, list_, elem_serializer)
            return list_

        read_context.increase_depth()
        tracking_ref = (collect_flag & COLL_TRACKING_REF) != 0
        has_null = (collect_flag & COLL_HAS_NULL) != 0
        if tracking_ref:
            for i in range(len_):
                elem = get_next_element(read_context, buffer, ref_reader, type_resolver, self._expected_elem_type_info)
                if published_list:
                    append_reserved_list_item(list_, i, elem)
                else:
                    Py_INCREF(elem)
                    PyList_SET_ITEM(list_, i, elem)
            read_context.decrease_depth()
            return list_
        if not has_null:
            for i in range(len_):
                typeinfo = type_resolver.read_type_info(read_context, self._expected_elem_type_info)
                type_id = typeinfo.type_id
                if type_id == <uint8_t>TypeId.STRING:
                    elem = buffer.read_string()
                elif type_id == <uint8_t>TypeId.INT8:
                    elem = buffer.read_int8()
                elif type_id == <uint8_t>TypeId.INT16:
                    elem = buffer.read_int16()
                elif type_id == <uint8_t>TypeId.INT32:
                    elem = buffer.read_int32()
                elif type_id == <uint8_t>TypeId.BOOL:
                    elem = buffer.read_bool()
                elif type_id == <uint8_t>TypeId.FLOAT64:
                    elem = buffer.read_double()
                else:
                    elem = read_context.read_non_ref(typeinfo.serializer)
                if published_list:
                    append_reserved_list_item(list_, i, elem)
                else:
                    Py_INCREF(elem)
                    PyList_SET_ITEM(list_, i, elem)
            read_context.decrease_depth()
            return list_
        for i in range(len_):
            head_flag = buffer.read_int8()
            if head_flag == NULL_FLAG:
                elem = None
            else:
                typeinfo = type_resolver.read_type_info(read_context, self._expected_elem_type_info)
                type_id = typeinfo.type_id
                if type_id == <uint8_t>TypeId.STRING:
                    elem = buffer.read_string()
                elif type_id == <uint8_t>TypeId.INT8:
                    elem = buffer.read_int8()
                elif type_id == <uint8_t>TypeId.INT16:
                    elem = buffer.read_int16()
                elif type_id == <uint8_t>TypeId.INT32:
                    elem = buffer.read_int32()
                elif type_id == <uint8_t>TypeId.BOOL:
                    elem = buffer.read_bool()
                elif type_id == <uint8_t>TypeId.FLOAT64:
                    elem = buffer.read_double()
                else:
                    elem = read_context.read_non_ref(typeinfo.serializer)
            if published_list:
                append_reserved_list_item(list_, i, elem)
            else:
                Py_INCREF(elem)
                PyList_SET_ITEM(list_, i, elem)
        read_context.decrease_depth()
        return list_

    cpdef _add_element(self, object collection_, int64_t index, object element):
        Py_INCREF(element)
        PyList_SET_ITEM(collection_, index, element)


@cython.final
cdef class TupleSerializer(CollectionSerializer):
    cpdef read(self, ReadContext read_context):
        # Hoist Buffer once for the entire collection read. The element loops
        # below hit the buffer repeatedly and should not reload it from the
        # context on every scalar read.
        cdef Buffer buffer = read_context.buffer
        cdef int32_t len_ = buffer.read_var_uint32()
        cdef tuple tuple_
        cdef int8_t collect_flag
        cdef TypeInfo typeinfo
        cdef TypeResolver type_resolver = self.type_resolver
        cdef RefReader ref_reader = read_context.ref_reader
        cdef Serializer elem_serializer = self.elem_serializer
        cdef uint8_t type_id = 0
        cdef bint tracking_ref
        cdef bint has_null
        cdef int8_t head_flag
        cdef int64_t i
        cdef int64_t graph_bytes
        cdef bint element_read_always_advances
        if len_ < 0:
            raise ValueError("Container element count is negative")
        graph_bytes = _TUPLE_OWNER_BYTES + <int64_t>len_ * _REFERENCE_BYTES
        read_context.reserve_graph_memory_c(graph_bytes)
        if len_ == 0:
            tuple_ = PyTuple_New(0)
            return tuple_

        collect_flag = buffer.read_int8()
        if (
            collect_flag == (COLL_IS_SAME_TYPE | COLL_IS_DECL_ELEMENT_TYPE)
            and elem_serializer is not None
            and elem_serializer.read_data_always_advances
        ):
            read_context.check_readable_bytes_c(len_)
            tuple_ = PyTuple_New(len_)
            type_id = self.elem_type_info.type_id
            if Fory_CanUsePrimitiveCollectionFastpath(type_id):
                self._read_primitive_fastpath(read_context, len_, tuple_, type_id)
                return tuple_
            self._read_same_type_no_ref(read_context, len_, tuple_, elem_serializer)
            return tuple_
        if (collect_flag & COLL_IS_SAME_TYPE) != 0:
            if (collect_flag & COLL_IS_DECL_ELEMENT_TYPE) == 0:
                typeinfo = type_resolver.read_type_info(
                    read_context,
                    self._expected_elem_type_info,
                )
                elem_serializer = typeinfo.serializer
            else:
                if elem_serializer is None:
                    raise_missing_declared_serializer(0)
                typeinfo = self.elem_type_info
        element_read_always_advances = (
            (collect_flag & (COLL_TRACKING_REF | COLL_HAS_NULL)) != 0
            or (collect_flag & COLL_IS_SAME_TYPE) == 0
            or elem_serializer.read_data_always_advances
        )
        if element_read_always_advances:
            read_context.check_readable_bytes_c(len_)
        else:
            ensure_container_allocation(read_context, len_)
        tuple_ = PyTuple_New(len_)
        if (collect_flag & COLL_IS_SAME_TYPE) != 0:
            if (collect_flag & COLL_HAS_NULL) == 0:
                type_id = typeinfo.type_id
                if Fory_CanUsePrimitiveCollectionFastpath(type_id):
                    self._read_primitive_fastpath(read_context, len_, tuple_, type_id)
                    return tuple_
                if (collect_flag & COLL_TRACKING_REF) == 0:
                    if element_read_always_advances:
                        self._read_same_type_no_ref(read_context, len_, tuple_, elem_serializer)
                    else:
                        self._read_same_type_no_ref_guarded(read_context, len_, tuple_, elem_serializer)
                else:
                    self._read_same_type_ref(read_context, len_, tuple_, elem_serializer)
            elif (collect_flag & COLL_TRACKING_REF) != 0:
                self._read_same_type_ref(read_context, len_, tuple_, elem_serializer)
            else:
                self._read_same_type_has_null(read_context, len_, tuple_, elem_serializer)
            return tuple_

        read_context.increase_depth()
        tracking_ref = (collect_flag & COLL_TRACKING_REF) != 0
        has_null = (collect_flag & COLL_HAS_NULL) != 0
        if tracking_ref:
            for i in range(len_):
                elem = get_next_element(read_context, buffer, ref_reader, type_resolver, self._expected_elem_type_info)
                Py_INCREF(elem)
                PyTuple_SET_ITEM(tuple_, i, elem)
            read_context.decrease_depth()
            return tuple_
        if not has_null:
            for i in range(len_):
                typeinfo = type_resolver.read_type_info(read_context, self._expected_elem_type_info)
                type_id = typeinfo.type_id
                if type_id == <uint8_t>TypeId.STRING:
                    elem = buffer.read_string()
                elif type_id == <uint8_t>TypeId.INT8:
                    elem = buffer.read_int8()
                elif type_id == <uint8_t>TypeId.INT16:
                    elem = buffer.read_int16()
                elif type_id == <uint8_t>TypeId.INT32:
                    elem = buffer.read_int32()
                elif type_id == <uint8_t>TypeId.BOOL:
                    elem = buffer.read_bool()
                elif type_id == <uint8_t>TypeId.FLOAT64:
                    elem = buffer.read_double()
                else:
                    elem = read_context.read_non_ref(typeinfo.serializer)
                Py_INCREF(elem)
                PyTuple_SET_ITEM(tuple_, i, elem)
            read_context.decrease_depth()
            return tuple_
        for i in range(len_):
            head_flag = buffer.read_int8()
            if head_flag == NULL_FLAG:
                elem = None
            else:
                typeinfo = type_resolver.read_type_info(read_context, self._expected_elem_type_info)
                type_id = typeinfo.type_id
                if type_id == <uint8_t>TypeId.STRING:
                    elem = buffer.read_string()
                elif type_id == <uint8_t>TypeId.INT8:
                    elem = buffer.read_int8()
                elif type_id == <uint8_t>TypeId.INT16:
                    elem = buffer.read_int16()
                elif type_id == <uint8_t>TypeId.INT32:
                    elem = buffer.read_int32()
                elif type_id == <uint8_t>TypeId.BOOL:
                    elem = buffer.read_bool()
                elif type_id == <uint8_t>TypeId.FLOAT64:
                    elem = buffer.read_double()
                else:
                    elem = read_context.read_non_ref(typeinfo.serializer)
            Py_INCREF(elem)
            PyTuple_SET_ITEM(tuple_, i, elem)
        read_context.decrease_depth()
        return tuple_

    cpdef _add_element(self, object collection_, int64_t index, object element):
        Py_INCREF(element)
        PyTuple_SET_ITEM(collection_, index, element)


@cython.final
cdef class StringArraySerializer(ListSerializer):
    def __init__(self, type_resolver, type_):
        super().__init__(type_resolver, type_, StringSerializer(type_resolver, str))


@cython.final
cdef class SetSerializer(CollectionSerializer):
    cpdef read(self, ReadContext read_context):
        cdef set instance
        cdef int32_t len_
        cdef int8_t collect_flag
        cdef TypeInfo typeinfo
        cdef TypeResolver type_resolver = self.type_resolver
        cdef RefReader ref_reader = read_context.ref_reader
        # Hoist Buffer once for the entire collection read. The element loops
        # below hit the buffer repeatedly and should not reload it from the
        # context on every scalar read.
        cdef Buffer buffer = read_context.buffer
        cdef Serializer elem_serializer = self.elem_serializer
        cdef uint8_t type_id = 0
        cdef bint tracking_ref
        cdef bint has_null
        cdef int8_t head_flag
        cdef int32_t ref_id
        cdef int64_t i
        cdef int64_t graph_bytes
        cdef bint element_read_always_advances

        len_ = buffer.read_var_uint32()
        if len_ < 0:
            raise ValueError("Container element count is negative")
        graph_bytes = _SET_OWNER_BYTES + <int64_t>len_ * _REFERENCE_BYTES
        read_context.reserve_graph_memory_c(graph_bytes)
        if len_ == 0:
            instance = set()
            read_context.reference(instance)
            return instance
        collect_flag = buffer.read_int8()
        if (
            collect_flag == (COLL_IS_SAME_TYPE | COLL_IS_DECL_ELEMENT_TYPE)
            and elem_serializer is not None
            and elem_serializer.read_data_always_advances
        ):
            read_context.check_readable_bytes_c(len_)
            instance = set()
            read_context.reference(instance)
            type_id = self.elem_type_info.type_id
            if Fory_CanUsePrimitiveCollectionFastpath(type_id):
                self._read_primitive_fastpath(read_context, len_, instance, type_id)
                return instance
            self._read_same_type_no_ref(read_context, len_, instance, elem_serializer)
            return instance
        if (collect_flag & COLL_IS_SAME_TYPE) != 0:
            if (collect_flag & COLL_IS_DECL_ELEMENT_TYPE) == 0:
                typeinfo = type_resolver.read_type_info(read_context, self._expected_elem_type_info)
                elem_serializer = typeinfo.serializer
            else:
                if elem_serializer is None:
                    raise_missing_declared_serializer(0)
                typeinfo = self.elem_type_info
        element_read_always_advances = (
            (collect_flag & (COLL_TRACKING_REF | COLL_HAS_NULL)) != 0
            or (collect_flag & COLL_IS_SAME_TYPE) == 0
            or elem_serializer.read_data_always_advances
        )
        if element_read_always_advances:
            read_context.check_readable_bytes_c(len_)
        else:
            ensure_container_allocation(read_context, len_)
        instance = set()
        read_context.reference(instance)
        if (collect_flag & COLL_IS_SAME_TYPE) != 0:
            if (collect_flag & COLL_HAS_NULL) == 0:
                type_id = typeinfo.type_id
                if Fory_CanUsePrimitiveCollectionFastpath(type_id):
                    self._read_primitive_fastpath(read_context, len_, instance, type_id)
                    return instance
                if (collect_flag & COLL_TRACKING_REF) == 0:
                    if element_read_always_advances:
                        self._read_same_type_no_ref(read_context, len_, instance, elem_serializer)
                    else:
                        self._read_same_type_no_ref_guarded(read_context, len_, instance, elem_serializer)
                else:
                    self._read_same_type_ref(read_context, len_, instance, elem_serializer)
            elif (collect_flag & COLL_TRACKING_REF) != 0:
                self._read_same_type_ref(read_context, len_, instance, elem_serializer)
            else:
                self._read_same_type_has_null(read_context, len_, instance, elem_serializer)
            return instance

        read_context.increase_depth()
        tracking_ref = (collect_flag & COLL_TRACKING_REF) != 0
        has_null = (collect_flag & COLL_HAS_NULL) != 0
        if tracking_ref:
            for _ in range(len_):
                instance.add(get_next_element(read_context, buffer, ref_reader, type_resolver, self._expected_elem_type_info))
            read_context.decrease_depth()
            return instance
        if not has_null:
            for _ in range(len_):
                typeinfo = type_resolver.read_type_info(read_context, self._expected_elem_type_info)
                type_id = typeinfo.type_id
                if type_id == <uint8_t>TypeId.STRING:
                    instance.add(buffer.read_string())
                elif type_id == <uint8_t>TypeId.INT8:
                    instance.add(buffer.read_int8())
                elif type_id == <uint8_t>TypeId.INT16:
                    instance.add(buffer.read_int16())
                elif type_id == <uint8_t>TypeId.INT32:
                    instance.add(buffer.read_int32())
                elif type_id == <uint8_t>TypeId.BOOL:
                    instance.add(buffer.read_bool())
                elif type_id == <uint8_t>TypeId.FLOAT64:
                    instance.add(buffer.read_double())
                else:
                    instance.add(read_context.read_non_ref(typeinfo.serializer))
            read_context.decrease_depth()
            return instance
        for _ in range(len_):
            head_flag = buffer.read_int8()
            if head_flag == NULL_FLAG:
                instance.add(None)
            else:
                typeinfo = type_resolver.read_type_info(read_context, self._expected_elem_type_info)
                type_id = typeinfo.type_id
                if type_id == <uint8_t>TypeId.STRING:
                    instance.add(buffer.read_string())
                elif type_id == <uint8_t>TypeId.INT8:
                    instance.add(buffer.read_int8())
                elif type_id == <uint8_t>TypeId.INT16:
                    instance.add(buffer.read_int16())
                elif type_id == <uint8_t>TypeId.INT32:
                    instance.add(buffer.read_int32())
                elif type_id == <uint8_t>TypeId.BOOL:
                    instance.add(buffer.read_bool())
                elif type_id == <uint8_t>TypeId.FLOAT64:
                    instance.add(buffer.read_double())
                else:
                    instance.add(read_context.read_non_ref(typeinfo.serializer))
        read_context.decrease_depth()
        return instance

    cpdef _add_element(self, object collection_, int64_t index, object element):
        collection_.add(element)


@cython.final
cdef class MapSerializer(Serializer):
    # Map serializers can point at either Cython or Python serializer instances.
    cdef Serializer key_serializer
    cdef Serializer value_serializer
    cdef Serializer key_write_serializer
    cdef Serializer value_write_serializer
    cdef TypeInfo key_type_info
    cdef TypeInfo value_type_info
    cdef bint key_tracking_ref
    cdef bint value_tracking_ref
    cdef FlatIntMap[uint64_t, PyObjectPtr] _key_typeinfo_cache
    cdef FlatIntMap[uint64_t, PyObjectPtr] _value_typeinfo_cache

    def __init__(
        self,
        type_resolver,
        type_,
        key_serializer=None,
        value_serializer=None,
        key_tracking_ref=None,
        value_tracking_ref=None,
        key_write_type_info=False,
        value_write_type_info=False,
        key_type_info=None,
        value_type_info=None,
    ):
        super().__init__(type_resolver, type_)
        self.read_data_always_advances = True
        self.key_serializer = key_serializer
        self.value_serializer = value_serializer
        # Compatible evolving child schemas need dynamic write framing, while this
        # reader must still accept declared chunks from an exact peer.
        self.key_write_serializer = None if key_write_type_info else key_serializer
        self.value_write_serializer = None if value_write_type_info else value_serializer
        if key_type_info is not None:
            self.key_type_info = key_type_info
        elif key_serializer is not None:
            self.key_type_info = type_resolver.get_type_info(key_serializer.type_, create=False)
        else:
            self.key_type_info = None
        if value_type_info is not None:
            self.value_type_info = value_type_info
        elif value_serializer is not None:
            self.value_type_info = type_resolver.get_type_info(value_serializer.type_, create=False)
        else:
            self.value_type_info = None
        self._key_typeinfo_cache = FlatIntMap[uint64_t, PyObjectPtr](4)
        self._value_typeinfo_cache = FlatIntMap[uint64_t, PyObjectPtr](4)
        self.key_tracking_ref = False
        self.value_tracking_ref = False
        if key_serializer is not None:
            self.key_tracking_ref = key_serializer.need_to_write_ref
            if key_tracking_ref is not None:
                self.key_tracking_ref = bool(key_tracking_ref) and type_resolver.track_ref
        if value_serializer is not None:
            self.value_tracking_ref = value_serializer.need_to_write_ref
            if value_tracking_ref is not None:
                self.value_tracking_ref = bool(value_tracking_ref) and type_resolver.track_ref

    cpdef inline write(self, WriteContext write_context, o):
        cdef dict obj = o
        cdef int32_t length = len(obj)
        write_context.write_var_uint32(length)
        if length == 0:
            return
        cdef int64_t key_addr
        cdef int64_t value_addr
        cdef Py_ssize_t pos = 0
        cdef RefWriter ref_writer = write_context.ref_writer
        cdef Serializer key_serializer = self.key_write_serializer
        cdef Serializer value_serializer = self.value_write_serializer
        cdef object key
        cdef object value
        cdef type key_cls
        cdef type value_cls
        cdef type key_serializer_type
        cdef type value_serializer_type
        cdef uint64_t key_cls_addr
        cdef uint64_t value_cls_addr
        cdef PyObjectPtr key_typeinfo_ptr
        cdef PyObjectPtr value_typeinfo_ptr
        cdef TypeInfo key_type_info
        cdef TypeInfo value_type_info
        cdef int32_t chunk_size_offset
        cdef int32_t chunk_header
        cdef int32_t chunk_size
        cdef bint key_write_ref
        cdef bint value_write_ref
        # Map chunking needs Buffer for header patching and raw CBuffer* for the
        # ref-flag fast path.
        cdef Buffer buffer = write_context.buffer
        cdef CBuffer * c_buffer = write_context.c_buffer
        cdef int has_next = PyDict_Next(obj, &pos, <PyObject **>&key_addr, <PyObject **>&value_addr)
        while has_next != 0:
            key = int2obj(key_addr)
            Py_INCREF(key)
            value = int2obj(value_addr)
            Py_INCREF(value)
            while has_next != 0:
                if key is not None:
                    if value is not None:
                        break
                    if key_serializer is not None:
                        key_write_ref = self.key_tracking_ref == 1
                        if key_write_ref:
                            write_context.write_int8(NULL_VALUE_KEY_DECL_TYPE_TRACKING_REF)
                            if not ref_writer.write_ref_or_null(c_buffer, key):
                                key_serializer.write(write_context, key)
                        else:
                            write_context.write_int8(NULL_VALUE_KEY_DECL_TYPE)
                            key_serializer.write(write_context, key)
                    else:
                        write_context.write_int8(VALUE_HAS_NULL | TRACKING_KEY_REF)
                        write_context.write_ref(key)
                else:
                    if value is not None:
                        if value_serializer is not None:
                            value_write_ref = self.value_tracking_ref == 1
                            if value_write_ref:
                                write_context.write_int8(NULL_KEY_VALUE_DECL_TYPE_TRACKING_REF)
                                if not ref_writer.write_ref_or_null(c_buffer, value):
                                    value_serializer.write(write_context, value)
                            else:
                                write_context.write_int8(NULL_KEY_VALUE_DECL_TYPE)
                                value_serializer.write(write_context, value)
                        else:
                            write_context.write_int8(KEY_HAS_NULL | TRACKING_VALUE_REF)
                            write_context.write_ref(value)
                    else:
                        write_context.write_int8(KV_NULL)
                has_next = PyDict_Next(obj, &pos, <PyObject **>&key_addr, <PyObject **>&value_addr)
                if has_next == 0:
                    break
                key = int2obj(key_addr)
                Py_INCREF(key)
                value = int2obj(value_addr)
                Py_INCREF(value)
            if has_next == 0:
                break
            key_cls = type(key)
            value_cls = type(value)
            write_context.enter_flush_barrier()
            write_context.write_int16(-1)
            chunk_size_offset = buffer.get_writer_index() - 1
            chunk_header = 0
            if key_serializer is not None:
                chunk_header |= KEY_DECL_TYPE
            else:
                key_cls_addr = <uint64_t><uintptr_t><PyObject *> key_cls
                key_typeinfo_ptr = self._key_typeinfo_cache[key_cls_addr]
                if key_typeinfo_ptr == NULL:
                    key_type_info = self.type_resolver.get_type_info(key_cls)
                    self._key_typeinfo_cache[key_cls_addr] = <PyObject *> key_type_info
                else:
                    key_type_info = <TypeInfo> key_typeinfo_ptr
                self.type_resolver.write_type_info(write_context, key_type_info)
                key_serializer = key_type_info.serializer
            if value_serializer is not None:
                chunk_header |= VALUE_DECL_TYPE
            else:
                value_cls_addr = <uint64_t><uintptr_t><PyObject *> value_cls
                value_typeinfo_ptr = self._value_typeinfo_cache[value_cls_addr]
                if value_typeinfo_ptr == NULL:
                    value_type_info = self.type_resolver.get_type_info(value_cls)
                    self._value_typeinfo_cache[value_cls_addr] = <PyObject *> value_type_info
                else:
                    value_type_info = <TypeInfo> value_typeinfo_ptr
                self.type_resolver.write_type_info(write_context, value_type_info)
                value_serializer = value_type_info.serializer
            if self.key_serializer is not None:
                key_write_ref = self.key_tracking_ref == 1
            else:
                key_write_ref = key_serializer.need_to_write_ref
            if self.value_serializer is not None:
                value_write_ref = self.value_tracking_ref == 1
            else:
                value_write_ref = value_serializer.need_to_write_ref
            if key_write_ref:
                chunk_header |= TRACKING_KEY_REF
            if value_write_ref:
                chunk_header |= TRACKING_VALUE_REF
            buffer.put_uint8(chunk_size_offset - 1, chunk_header)
            key_serializer_type = type(key_serializer)
            value_serializer_type = type(value_serializer)
            chunk_size = 0
            while True:
                if key is None or value is None or type(key) is not key_cls or type(value) is not value_cls:
                    break
                if not key_write_ref or not ref_writer.write_ref_or_null(c_buffer, key):
                    if key_cls is str:
                        write_context.write_string(key)
                    elif key_serializer_type is Int64Serializer or key_serializer_type is Varint64Serializer:
                        write_context.write_varint64(key)
                    elif key_serializer_type is FixedInt64Serializer:
                        write_context.write_int64(key)
                    elif key_serializer_type is TaggedInt64Serializer:
                        write_context.write_tagged_int64(key)
                    elif key_serializer_type is Float64Serializer:
                        write_context.write_double(key)
                    elif key_serializer_type is Int32Serializer or key_serializer_type is Varint32Serializer:
                        write_context.write_varint32(key)
                    elif key_serializer_type is FixedInt32Serializer:
                        write_context.write_int32(key)
                    elif key_serializer_type is Float32Serializer:
                        write_context.write_float(key)
                    elif key_serializer_type is BooleanSerializer:
                        write_context.write_bool(key)
                    elif key_serializer_type is ByteSerializer:
                        write_context.write_int8(key)
                    elif key_serializer_type is Int16Serializer:
                        write_context.write_int16(key)
                    elif key_serializer_type is Uint8Serializer:
                        write_context.write_uint8(key)
                    elif key_serializer_type is Uint16Serializer:
                        write_context.write_uint16(key)
                    elif key_serializer_type is Uint32Serializer:
                        write_context.write_uint32(key)
                    elif key_serializer_type is VarUint32Serializer:
                        write_context.write_var_uint32(key)
                    elif key_serializer_type is Uint64Serializer:
                        write_context.write_uint64(key)
                    elif key_serializer_type is VarUint64Serializer:
                        write_context.write_var_uint64(key)
                    elif key_serializer_type is TaggedUint64Serializer:
                        write_context.write_tagged_uint64(key)
                    else:
                        key_serializer.write(write_context, key)
                if not value_write_ref or not ref_writer.write_ref_or_null(c_buffer, value):
                    if value_cls is str:
                        write_context.write_string(value)
                    elif value_serializer_type is Int64Serializer or value_serializer_type is Varint64Serializer:
                        write_context.write_varint64(value)
                    elif value_serializer_type is FixedInt64Serializer:
                        write_context.write_int64(value)
                    elif value_serializer_type is TaggedInt64Serializer:
                        write_context.write_tagged_int64(value)
                    elif value_serializer_type is Float64Serializer:
                        write_context.write_double(value)
                    elif value_serializer_type is Int32Serializer or value_serializer_type is Varint32Serializer:
                        write_context.write_varint32(value)
                    elif value_serializer_type is FixedInt32Serializer:
                        write_context.write_int32(value)
                    elif value_serializer_type is Float32Serializer:
                        write_context.write_float(value)
                    elif value_serializer_type is BooleanSerializer:
                        write_context.write_bool(value)
                    elif value_serializer_type is ByteSerializer:
                        write_context.write_int8(value)
                    elif value_serializer_type is Int16Serializer:
                        write_context.write_int16(value)
                    elif value_serializer_type is Uint8Serializer:
                        write_context.write_uint8(value)
                    elif value_serializer_type is Uint16Serializer:
                        write_context.write_uint16(value)
                    elif value_serializer_type is Uint32Serializer:
                        write_context.write_uint32(value)
                    elif value_serializer_type is VarUint32Serializer:
                        write_context.write_var_uint32(value)
                    elif value_serializer_type is Uint64Serializer:
                        write_context.write_uint64(value)
                    elif value_serializer_type is VarUint64Serializer:
                        write_context.write_var_uint64(value)
                    elif value_serializer_type is TaggedUint64Serializer:
                        write_context.write_tagged_uint64(value)
                    else:
                        value_serializer.write(write_context, value)
                chunk_size += 1
                has_next = PyDict_Next(obj, &pos, <PyObject **>&key_addr, <PyObject **>&value_addr)
                if has_next == 0:
                    break
                if chunk_size == MAX_CHUNK_SIZE:
                    break
                key = int2obj(key_addr)
                Py_INCREF(key)
                value = int2obj(value_addr)
                Py_INCREF(value)
            key_serializer = self.key_write_serializer
            value_serializer = self.value_write_serializer
            buffer.put_uint8(chunk_size_offset, chunk_size)
            write_context.exit_flush_barrier()
            write_context.try_flush()

    cpdef inline read(self, ReadContext read_context):
        cdef int32_t size = read_context.read_var_uint32()
        cdef int32_t ref_id
        cdef dict map_
        cdef int8_t chunk_header = 0
        cdef int64_t graph_bytes
        cdef bint entry_read_data_always_advances
        if size < 0:
            raise ValueError("Map entry count is negative")
        graph_bytes = _DICT_OWNER_BYTES + <int64_t>size * (2 * _REFERENCE_BYTES)
        read_context.reserve_graph_memory_c(graph_bytes)
        if size == 0:
            map_ = {}
        else:
            entry_read_data_always_advances = (
                self.key_write_serializer is not None
                and self.key_write_serializer.read_data_always_advances
            ) or (
                self.value_write_serializer is not None
                and self.value_write_serializer.read_data_always_advances
            )
            if entry_read_data_always_advances:
                read_context.check_readable_bytes_c(size)
            else:
                ensure_container_allocation(read_context, size)
            chunk_header = read_context.read_uint8()
            map_ = _PyDict_NewPresized(size)
        cdef RefReader ref_reader = read_context.ref_reader
        cdef Serializer key_serializer = self.key_serializer
        cdef Serializer value_serializer = self.value_serializer
        cdef object key
        cdef object value
        cdef bint key_has_null
        cdef bint value_has_null
        cdef bint track_key_ref
        cdef bint track_value_ref
        cdef bint key_is_declared_type
        cdef bint value_is_declared_type
        cdef bint entry_read_always_advances
        cdef uint32_t chunk_start
        cdef type key_serializer_type
        cdef type value_serializer_type
        cdef int32_t chunk_size
        # Keep Buffer local for the chunk loop so ref reads reuse the same typed
        # buffer/error carrier without reloading read_context.buffer.
        cdef Buffer buffer = read_context.buffer
        read_context.reference(map_)
        read_context.increase_depth()
        while size > 0:
            while True:
                key_has_null = (chunk_header & KEY_HAS_NULL) != 0
                value_has_null = (chunk_header & VALUE_HAS_NULL) != 0
                if not key_has_null and not value_has_null:
                    break
                if not key_has_null:
                    track_key_ref = (chunk_header & TRACKING_KEY_REF) != 0
                    if (chunk_header & KEY_DECL_TYPE) != 0:
                        key_serializer = self.key_serializer
                        if key_serializer is None:
                            raise_missing_declared_serializer(1)
                        if track_key_ref:
                            ref_id = ref_reader.try_preserve_ref_id(buffer)
                            if ref_id < NOT_NULL_VALUE_FLAG:
                                key = ref_reader.get_read_ref()
                            else:
                                key = self._read_obj(key_serializer, read_context)
                                ref_reader.set_read_ref(ref_id, key)
                        else:
                            key = self._read_obj_no_ref(key_serializer, read_context)
                    else:
                        if self.key_type_info is not None:
                            key = read_context.read_ref_expected(self.key_type_info)
                        else:
                            key = read_context.read_ref()
                    map_[key] = None
                elif not value_has_null:
                    track_value_ref = (chunk_header & TRACKING_VALUE_REF) != 0
                    if (chunk_header & VALUE_DECL_TYPE) != 0:
                        value_serializer = self.value_serializer
                        if value_serializer is None:
                            raise_missing_declared_serializer(2)
                        if track_value_ref:
                            ref_id = ref_reader.try_preserve_ref_id(buffer)
                            if ref_id < NOT_NULL_VALUE_FLAG:
                                value = ref_reader.get_read_ref()
                            else:
                                value = self._read_obj(value_serializer, read_context)
                                ref_reader.set_read_ref(ref_id, value)
                        else:
                            value = self._read_obj_no_ref(value_serializer, read_context)
                    else:
                        if self.value_type_info is not None:
                            value = read_context.read_ref_expected(self.value_type_info)
                        else:
                            value = read_context.read_ref()
                    map_[None] = value
                else:
                    map_[None] = None
                size -= 1
                if size == 0:
                    read_context.decrease_depth()
                    return map_
                chunk_header = read_context.read_uint8()
            # IMPORTANT: map readers must obey the sender-written key/value ref
            # bits in the wire header. Local Python/Cython serializer choices
            # must not override that decision while reading. Shared xlang tests
            # intentionally deserialize one ref policy and then serialize
            # another local payload. DO NOT REMOVE this comment.
            track_key_ref = (chunk_header & TRACKING_KEY_REF) != 0
            track_value_ref = (chunk_header & TRACKING_VALUE_REF) != 0
            key_is_declared_type = (chunk_header & KEY_DECL_TYPE) != 0
            value_is_declared_type = (chunk_header & VALUE_DECL_TYPE) != 0
            chunk_size = read_context.read_uint8()
            if chunk_size == 0 or chunk_size > size:
                raise_invalid_map_chunk_size(chunk_size, size)
            if key_is_declared_type:
                key_serializer = self.key_serializer
                if key_serializer is None:
                    raise_missing_declared_serializer(1)
            else:
                key_serializer = self.type_resolver.read_type_info(read_context, self.key_type_info).serializer
            if value_is_declared_type:
                value_serializer = self.value_serializer
                if value_serializer is None:
                    raise_missing_declared_serializer(2)
            else:
                value_serializer = self.type_resolver.read_type_info(read_context, self.value_type_info).serializer
            entry_read_always_advances = (
                track_key_ref
                or track_value_ref
                or key_serializer.read_data_always_advances
                or value_serializer.read_data_always_advances
            )
            if not entry_read_always_advances:
                chunk_start = read_context.c_buffer.reader_index()
            key_serializer_type = type(key_serializer)
            value_serializer_type = type(value_serializer)
            for _ in range(chunk_size):
                if track_key_ref:
                    ref_id = ref_reader.try_preserve_ref_id(buffer)
                    if ref_id < NOT_NULL_VALUE_FLAG:
                        key = ref_reader.get_read_ref()
                    else:
                        key = self._read_obj(key_serializer, read_context)
                        ref_reader.set_read_ref(ref_id, key)
                else:
                    if key_serializer_type is StringSerializer:
                        key = read_context.read_string()
                    elif key_serializer_type is Int64Serializer or key_serializer_type is Varint64Serializer:
                        key = read_context.read_varint64()
                    elif key_serializer_type is FixedInt64Serializer:
                        key = read_context.read_int64()
                    elif key_serializer_type is TaggedInt64Serializer:
                        key = read_context.read_tagged_int64()
                    elif key_serializer_type is Float64Serializer:
                        key = read_context.read_double()
                    elif key_serializer_type is Int32Serializer or key_serializer_type is Varint32Serializer:
                        key = read_context.read_varint32()
                    elif key_serializer_type is FixedInt32Serializer:
                        key = read_context.read_int32()
                    elif key_serializer_type is Float32Serializer:
                        key = read_context.read_float()
                    elif key_serializer_type is BooleanSerializer:
                        key = read_context.read_bool()
                    elif key_serializer_type is ByteSerializer:
                        key = read_context.read_int8()
                    elif key_serializer_type is Int16Serializer:
                        key = read_context.read_int16()
                    elif key_serializer_type is Uint8Serializer:
                        key = read_context.read_uint8()
                    elif key_serializer_type is Uint16Serializer:
                        key = read_context.read_uint16()
                    elif key_serializer_type is Uint32Serializer:
                        key = read_context.read_uint32()
                    elif key_serializer_type is VarUint32Serializer:
                        key = read_context.read_var_uint32()
                    elif key_serializer_type is Uint64Serializer:
                        key = read_context.read_uint64()
                    elif key_serializer_type is VarUint64Serializer:
                        key = read_context.read_var_uint64()
                    elif key_serializer_type is TaggedUint64Serializer:
                        key = read_context.read_tagged_uint64()
                    else:
                        key = read_context.read_non_ref(key_serializer)
                if track_value_ref:
                    ref_id = ref_reader.try_preserve_ref_id(buffer)
                    if ref_id < NOT_NULL_VALUE_FLAG:
                        value = ref_reader.get_read_ref()
                    else:
                        value = self._read_obj(value_serializer, read_context)
                        ref_reader.set_read_ref(ref_id, value)
                else:
                    if value_serializer_type is StringSerializer:
                        value = read_context.read_string()
                    elif value_serializer_type is Int64Serializer or value_serializer_type is Varint64Serializer:
                        value = read_context.read_varint64()
                    elif value_serializer_type is FixedInt64Serializer:
                        value = read_context.read_int64()
                    elif value_serializer_type is TaggedInt64Serializer:
                        value = read_context.read_tagged_int64()
                    elif value_serializer_type is Float64Serializer:
                        value = read_context.read_double()
                    elif value_serializer_type is Int32Serializer or value_serializer_type is Varint32Serializer:
                        value = read_context.read_varint32()
                    elif value_serializer_type is FixedInt32Serializer:
                        value = read_context.read_int32()
                    elif value_serializer_type is Float32Serializer:
                        value = read_context.read_float()
                    elif value_serializer_type is BooleanSerializer:
                        value = read_context.read_bool()
                    elif value_serializer_type is ByteSerializer:
                        value = read_context.read_int8()
                    elif value_serializer_type is Int16Serializer:
                        value = read_context.read_int16()
                    elif value_serializer_type is Uint8Serializer:
                        value = read_context.read_uint8()
                    elif value_serializer_type is Uint16Serializer:
                        value = read_context.read_uint16()
                    elif value_serializer_type is Uint32Serializer:
                        value = read_context.read_uint32()
                    elif value_serializer_type is VarUint32Serializer:
                        value = read_context.read_var_uint32()
                    elif value_serializer_type is Uint64Serializer:
                        value = read_context.read_uint64()
                    elif value_serializer_type is VarUint64Serializer:
                        value = read_context.read_var_uint64()
                    elif value_serializer_type is TaggedUint64Serializer:
                        value = read_context.read_tagged_uint64()
                    else:
                        value = read_context.read_non_ref(value_serializer)
                map_[key] = value
                size -= 1
            if not entry_read_always_advances:
                settle_unbacked_container_items(read_context, chunk_size, chunk_start)
            if size != 0:
                chunk_header = read_context.read_uint8()
        read_context.decrease_depth()
        return map_

    cdef inline void _write_obj(self, Serializer serializer, WriteContext write_context, object obj):
        serializer.write(write_context, obj)

    cdef inline object _read_obj(self, Serializer serializer, ReadContext read_context):
        return serializer.read(read_context)

    cdef inline object _read_obj_no_ref(self, Serializer serializer, ReadContext read_context):
        return read_context.read_non_ref(serializer)


SubMapSerializer = MapSerializer
