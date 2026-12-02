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
TypeDef decoder for xlang serialization.

This module implements the decoding of TypeDef objects according to the xlang serialization specification.
"""

from typing import List

# Python 3.8 must be able to evaluate these annotations at runtime.

from pyfory.serialization import Buffer
from pyfory.meta.typedef import TypeDef, FieldInfo, FieldType
from pyfory.meta.typedef import (
    SMALL_NUM_FIELDS_THRESHOLD,
    TYPE_DEF_FIELD_BEARING_FLAG,
    TYPE_DEF_IDENTITY_SHIFT,
    TYPE_DEF_IDENTITY_MASK,
    FIELD_NAME_SIZE_THRESHOLD,
    BIG_NAME_THRESHOLD,
    COMPRESS_META_FLAG,
    RESERVED_META_FLAGS,
    META_SIZE_MASKS,
    TYPEDEF_HASH_MASK,
    FIELD_NAME_ENCODINGS,
    NAMESPACE_ENCODINGS,
    TYPE_NAME_ENCODINGS,
    FIELD_NAME_ENCODING_TAG_ID,
    TAG_ID_SIZE_THRESHOLD,
    xlang_identity_only_type_id,
    _typedef_header_hash,
    _UINT64_MASK,
)
from pyfory.types import IdentityKind, TypeId
from pyfory._fory import NO_USER_TYPE_ID
from pyfory.meta.metastring import MetaStringDecoder, Encoding


MAX_TYPEDEF_BODY_SIZE = (1 << 31) - 1


# Meta string decoders
NAMESPACE_DECODER = MetaStringDecoder(".", "_")
TYPENAME_DECODER = MetaStringDecoder("$", "_")
FIELD_NAME_DECODER = MetaStringDecoder("$", "_")


def skip_typedef(buffer: Buffer, header) -> None:
    """
    Skip a TypeDef from the buffer.
    """
    # Extract components from header
    meta_size = header & META_SIZE_MASKS
    # If meta size is at maximum, read additional size
    if meta_size == META_SIZE_MASKS:
        extended_size = buffer.read_var_uint32()
        if extended_size > MAX_TYPEDEF_BODY_SIZE - meta_size:
            raise ValueError("Invalid TypeDef metadata size")
        meta_size += extended_size
    # Header-cache hits must skip opaque metadata without materializing the body.
    # The skipped size is attacker-controlled, so do not replace this with
    # read_bytes or any allocation-backed helper.
    buffer.skip(meta_size)


def decode_typedef(buffer: Buffer, resolver, header=None) -> TypeDef:
    """
    Decode a TypeDef from the buffer.

    Args:
        buffer: The buffer containing the encoded TypeDef.
        resolver: The type resolver.

    Returns:
        The decoded TypeDef.
    """
    # Read global binary header
    if header is None:
        header = buffer.read_int64()

    # Extract components from header
    if header & RESERVED_META_FLAGS:
        raise ValueError("Invalid TypeDef global header")
    meta_size = header & META_SIZE_MASKS
    is_compressed = (header & COMPRESS_META_FLAG) != 0
    if is_compressed:
        raise ValueError("Compressed xlang TypeDef is not supported")

    # If meta size is at maximum, read additional size
    has_extended_size = meta_size == META_SIZE_MASKS
    extended_size = 0
    if meta_size == META_SIZE_MASKS:
        extended_size = buffer.read_var_uint32()
        if extended_size > MAX_TYPEDEF_BODY_SIZE - meta_size:
            raise ValueError("Invalid TypeDef metadata size")
        meta_size += extended_size
    max_type_meta_bytes = resolver.config.max_type_meta_bytes
    if meta_size > max_type_meta_bytes:
        raise ValueError(
            f"Type metadata body size {meta_size} exceeds max_type_meta_bytes {max_type_meta_bytes}. "
            "The data may be malicious. If the data is not malicious, please increase max_type_meta_bytes."
        )

    # Keep read_bytes before Buffer.allocate: it proves the declared body bytes
    # are readable before we allocate/copy using the attacker-controlled size.
    encoded_meta_data = buffer.read_bytes(meta_size)
    encoded = Buffer.allocate(meta_size + 16)
    encoded.write_int64(header)
    if has_extended_size:
        encoded.write_var_uint32(extended_size)
    encoded.write_bytes(encoded_meta_data)
    meta_data = encoded_meta_data

    # Create a new buffer for meta data
    meta_buffer = Buffer(meta_data)

    # Read meta header (Fory 2.0):
    # - bit 7 = 1 (field-bearing COMPATIBLE_STRUCT): [1][identity_kind:2][num_fields:5]
    # - bit 7 = 0 (identity-only NAMED_*): [0][000][kind_code:4]
    meta_header = meta_buffer.read_uint8()

    is_field_bearing = (meta_header & TYPE_DEF_FIELD_BEARING_FLAG) != 0
    num_fields = 0
    user_type_id = NO_USER_TYPE_ID

    if is_field_bearing:
        identity_kind = (meta_header >> TYPE_DEF_IDENTITY_SHIFT) & TYPE_DEF_IDENTITY_MASK
        if identity_kind == 3:
            raise ValueError("Invalid TypeDef identity kind 3")
        type_id = TypeId.COMPATIBLE_STRUCT
        num_fields = meta_header & SMALL_NUM_FIELDS_THRESHOLD
        if num_fields == SMALL_NUM_FIELDS_THRESHOLD:
            num_fields += meta_buffer.read_var_uint32()
        max_type_fields = resolver.config.max_type_fields
        if num_fields > max_type_fields:
            raise ValueError(
                f"Type metadata field count {num_fields} exceeds max_type_fields {max_type_fields}. "
                "The data may be malicious. If the data is not malicious, please increase max_type_fields."
            )
    else:
        if meta_header & 0b01110000:
            raise ValueError("Invalid TypeDef kind header")
        type_id = xlang_identity_only_type_id(meta_header & 0b1111)
        identity_kind = IdentityKind.BY_NAME

    # Read type identity
    if identity_kind == IdentityKind.BY_NAME:
        namespace = read_namespace(meta_buffer)
        typename = read_typename(meta_buffer)
    elif identity_kind == IdentityKind.BY_ID:
        user_type_id = meta_buffer.read_var_uint32()
        namespace = "fory"
        typename = f"UnknownStruct{user_type_id if user_type_id != NO_USER_TYPE_ID else type_id}"
    else:
        # IdentityKind.UNBOUND carries zero identity bytes on wire.
        namespace = ""
        typename = "UnboundStruct"
    name = namespace + "." + typename if namespace else typename

    field_infos = read_fields_info(meta_buffer, resolver, name, num_fields)
    if not is_field_bearing and field_infos:
        raise ValueError("Identity-only TypeDef cannot carry field metadata")
    if meta_buffer.get_reader_index() != meta_buffer.size():
        raise ValueError("Invalid TypeDef metadata size")
    _validate_parsed_typedef_hash(header, encoded_meta_data)

    # Class binding belongs to the resolver after the schema has been fully
    # validated. Decoding metadata must never load or manufacture a Python class.
    type_def = TypeDef(
        namespace,
        typename,
        None,
        type_id,
        field_infos,
        encoded.to_bytes(0, encoded.get_writer_index()),
        is_compressed,
        user_type_id=user_type_id,
        identity_kind=identity_kind,
    )
    return type_def


def _validate_parsed_typedef_hash(header: int, encoded_meta_data: bytes) -> None:
    header_bits = header & _UINT64_MASK
    if _typedef_header_hash(encoded_meta_data, header_bits & ~TYPEDEF_HASH_MASK) != (header_bits & TYPEDEF_HASH_MASK):
        raise ValueError("Invalid TypeDef metadata hash")


def read_namespace(buffer: Buffer) -> str:
    """Read namespace from the buffer."""
    return read_meta_string(buffer, NAMESPACE_DECODER, NAMESPACE_ENCODINGS, "namespace")


def read_typename(buffer: Buffer) -> str:
    """Read typename from the buffer."""
    return read_meta_string(buffer, TYPENAME_DECODER, TYPE_NAME_ENCODINGS, "type name")


def read_meta_string(buffer: Buffer, decoder: MetaStringDecoder, encodings: List[Encoding], name_kind: str) -> str:
    """Read a big meta string (namespace/typename) from the buffer using 6-bit size field."""
    # Read encoding and length combined in first byte
    header = buffer.read_uint8()

    # Extract encoding (2 bits) and size (6 bits)
    encoding_value = header & 0b11
    size_value = (header >> 2) & 0b111111

    if encoding_value >= len(encodings):
        raise ValueError(f"Invalid TypeDef {name_kind} encoding {encoding_value}")
    encoding = encodings[encoding_value]

    # Read length - same logic as encoder
    length = 0
    if size_value >= BIG_NAME_THRESHOLD:
        length = size_value - BIG_NAME_THRESHOLD + buffer.read_var_uint32()
    else:
        length = size_value

    # Read encoded data
    if length > 0:
        encoded_data = buffer.read_bytes(length)
        return decoder.decode(encoded_data, encoding)
    else:
        return ""


def read_fields_info(buffer: Buffer, resolver, defined_class: str, num_fields: int) -> List[FieldInfo]:
    """Read field information from the buffer."""
    field_infos = []
    tag_ids = None
    for _ in range(num_fields):
        field_info = read_field_info(buffer, resolver, defined_class)
        if field_info.tag_id >= 0:
            if tag_ids is None:
                tag_ids = set()
            if field_info.tag_id in tag_ids:
                raise ValueError(f"Duplicate TypeDef field tag ID {field_info.tag_id}")
            tag_ids.add(field_info.tag_id)
        field_infos.append(field_info)
    return field_infos


def read_field_info(buffer: Buffer, resolver, defined_class: str) -> FieldInfo:
    """Read a single field info from the buffer.

    Field header format (8 bits) - aligned with Java TypeDefDecoder (for xlang):
    - bit 0: ref tracking flag
    - bit 1: nullable flag
    - bits 2-5: size (4 bits, 0-14 inline, 15 = overflow)
    - bits 6-7: encoding type (0b00-10 = field name, 0b11 = TAG_ID)

    For TAG_ID encoding:
    - size field contains tag_id (0-14 inline, 15 = overflow)
    - No field name bytes to read

    For field name encoding:
    - size field contains (encoded_size - 1)
    - Type info followed by field name meta string bytes
    """
    # Read field header
    header = buffer.read_uint8()

    # Extract common flags from bits 0-1
    is_tracking_ref = (header & 0b01) != 0
    is_nullable = (header & 0b10) != 0

    # Extract size (bits 2-5) and encoding type (bits 6-7)
    size_or_tag = (header >> 2) & 0b1111
    encoding_type = (header >> 6) & 0b11

    if encoding_type == FIELD_NAME_ENCODING_TAG_ID:
        # TAG_ID encoding
        if size_or_tag >= TAG_ID_SIZE_THRESHOLD:
            tag_id = TAG_ID_SIZE_THRESHOLD + buffer.read_var_uint32()
        else:
            tag_id = size_or_tag

        # Read field type info (no field name to read for TAG_ID)
        xtype_id = buffer.read_uint8()
        field_type = FieldType.read_with_type(buffer, resolver, xtype_id, is_nullable, is_tracking_ref)

        # For TAG_ID encoding, use tag_id as field name placeholder
        field_name = f"__tag_{tag_id}__"
        return FieldInfo(field_name, field_type, defined_class, tag_id)
    else:
        # Field name encoding
        field_name_size = size_or_tag
        if field_name_size >= FIELD_NAME_SIZE_THRESHOLD:
            field_name_size = FIELD_NAME_SIZE_THRESHOLD + buffer.read_var_uint32()
        field_name_size += 1  # Add 1 to convert from (size-1) to actual size
        encoding = FIELD_NAME_ENCODINGS[encoding_type]

        # Read field type info BEFORE field name (matching Java TypeDefDecoder order)
        xtype_id = buffer.read_uint8()
        field_type = FieldType.read_with_type(buffer, resolver, xtype_id, is_nullable, is_tracking_ref)

        # Read field name meta string
        # Keep the wire field name as-is; TypeDef._resolve_field_names_from_tag_ids()
        # will handle matching against the Python class's field names (which may be
        # snake_case or camelCase depending on Python conventions used)
        field_name_bytes = buffer.read_bytes(field_name_size)
        field_name = FIELD_NAME_DECODER.decode(field_name_bytes, encoding)
        return FieldInfo(field_name, field_type, defined_class, -1)
