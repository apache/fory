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

from pathlib import Path

from fory_compiler.frontend.fdl.lexer import Lexer
from fory_compiler.frontend.fdl.parser import Parser
from fory_compiler.generators.base import GeneratorOptions
from fory_compiler.generators.cpp import CppGenerator
from fory_compiler.generators.dart import DartGenerator
from fory_compiler.generators.go import GoGenerator
from fory_compiler.generators.java import JavaGenerator
from fory_compiler.ir.validator import SchemaValidator


SCHEMA_SOURCE = """
option enable_auto_type_id = false;
package demo;

enum Color [id=101] {
    RED = 0;
    BLUE = 1;
}

enum NamedColor {
    GREEN = 0;
}

message IdPayload [id=201] {
    int32 value = 1;
}

message NamedPayload {
    string name = 1;
}

message FixedPayload [id=202, evolving=false] {
    int32 count = 1;
}

message FixedNamedPayload [evolving=false] {
    int32 count = 1;
}

union DemoUnion [id=301] {
    Color id_color = 1;
    NamedColor named_color = 2;
    IdPayload id_payload = 3;
    NamedPayload named_payload = 4;
    FixedPayload fixed_payload = 5;
    FixedNamedPayload fixed_named_payload = 6;
}
"""


def parse_schema(source: str):
    schema = Parser(Lexer(source).tokenize()).parse()
    validator = SchemaValidator(schema)
    assert validator.validate(), validator.errors
    return schema


def test_go_generator_uses_fory_2_0_type_ids():
    schema = parse_schema(SCHEMA_SOURCE)
    files = GoGenerator(schema, GeneratorOptions(output_dir=Path("/tmp"))).generate()
    content = "\n".join(f.content for f in files)

    assert "NAMED_COMPATIBLE_STRUCT" not in content
    assert "fory.COMPATIBLE_STRUCT" in content
    assert "fory.TYPED_ENUM" in content
    assert "fory.NAMED_ENUM" in content
    assert "fory.TYPED_STRUCT" in content
    assert "fory.NAMED_STRUCT" in content
    assert "func (Color) ForyEnumMarker() {}" in content
    assert "func (NamedColor) ForyEnumMarker() {}" in content
    assert "func (u DemoUnion) ForyUnionCases() []fory.UnionCase {" in content


def test_dart_generator_uses_fory_2_0_enum_type_id():
    schema = parse_schema(SCHEMA_SOURCE)
    files = DartGenerator(schema, GeneratorOptions(output_dir=Path("/tmp"))).generate()
    content = "\n".join(f.content for f in files)

    assert "TypeIds.enumById" not in content
    assert "TypeIds.enumType" in content


def test_cpp_generator_uses_fory_2_0_union_type_info_helpers():
    schema = parse_schema(SCHEMA_SOURCE)
    gen = CppGenerator(schema, GeneratorOptions(output_dir=Path("/tmp")))
    files = gen.generate()
    content = "\n".join(f.content for f in files)

    assert '#include "fory/serialization/union_serializer.h"' in content
    assert "FORY_UNION(" in content
    assert "fory.register_union<DemoUnion>(301);" in content

    serializer_content = "\n".join(gen.generate_union_serializer(schema.unions[0], []))
    assert "write_union_type_info<" in serializer_content
    assert "read_union_type_info_for<" in serializer_content
    assert (
        "write_any_type_info(static_cast<uint32_t>(TypeId::TYPED_UNION)"
        not in serializer_content
    )


def test_java_generator_uses_fory_2_0_union_case_type_ids():
    schema = parse_schema(SCHEMA_SOURCE)
    files = JavaGenerator(schema, GeneratorOptions(output_dir=Path("/tmp"))).generate()
    content = "\n".join(f.content for f in files)

    assert "Types.TYPED_ENUM" in content
    assert "Types.NAMED_ENUM" in content
    assert "Types.TYPED_STRUCT" in content
    assert "Types.NAMED_STRUCT" in content
