/*
 * Licensed to the Apache Software Foundation (ASF) under one
 * or more contributor license agreements.  See the NOTICE file
 * distributed with this work for additional information
 * regarding copyright ownership.  The ASF licenses this file
 * to you under the Apache License, Version 2.0 (the
 * "License"); you may not use this file except in compliance
 * with the License.  You may obtain a copy of the License at
 *
 *   http://www.apache.org/licenses/LICENSE-2.0
 *
 * Unless required by applicable law or agreed to in writing,
 * software distributed under the License is distributed on an
 * "AS IS" BASIS, WITHOUT WARRANTIES OR CONDITIONS OF ANY
 * KIND, either express or implied.  See the License for the
 * specific language governing permissions and limitations
 * under the License.
 */

#include "fory/serialization/fory.h"
#include "gtest/gtest.h"
#include <cstdint>
#include <optional>
#include <string>
#include <utility>
#include <variant>
#include <vector>

using namespace fory::serialization;

// Structs for schema evolution testing
namespace {
using VariantType = std::variant<int, std::string>;

// Old schema: struct with two variant fields
struct OldStruct {
  int id;
  VariantType field1;
  VariantType field2;
  FORY_STRUCT(OldStruct, id, field1, field2);
};

// New schema: struct with only one variant field
struct NewStruct {
  int id;
  VariantType field1;
  FORY_STRUCT(NewStruct, id, field1);
};
} // namespace

// Helper to create a Fory instance
Fory create_fory() {
  return Fory::builder().xlang(false).track_ref(true).compatible(false).build();
}

Fory create_xlang_fory() {
  return Fory::builder().xlang(true).compatible(false).track_ref(true).build();
}

// Test basic variant serialization with primitive types
TEST(VariantSerializerTest, BasicVariant) {
  Fory fory = create_fory();
  using BasicVariant = std::variant<int, std::string, double>;

  // Test with int active
  {
    static const BasicVariant v1(std::in_place_index<0>, 42);
    auto result1 = fory.serialize(v1);
    ASSERT_TRUE(result1.has_value());

    auto read_result1 = fory.deserialize<BasicVariant>(result1.value());
    ASSERT_TRUE(read_result1.has_value()) << read_result1.error().message();
    ASSERT_EQ(read_result1.value().index(), 0);
    ASSERT_EQ(std::get<0>(read_result1.value()), 42);
  }

  // Test with string active
  {
    static const BasicVariant v2(std::in_place_index<1>, "hello");
    auto result2 = fory.serialize(v2);
    ASSERT_TRUE(result2.has_value());

    auto read_result2 = fory.deserialize<BasicVariant>(result2.value());
    ASSERT_TRUE(read_result2.has_value());
    ASSERT_EQ(read_result2.value().index(), 1);
    ASSERT_EQ(std::get<1>(read_result2.value()), "hello");
  }

  // Test with double active
  {
    static const BasicVariant v3(std::in_place_index<2>, 3.14);
    auto result3 = fory.serialize(v3);
    ASSERT_TRUE(result3.has_value());

    auto read_result3 = fory.deserialize<BasicVariant>(result3.value());
    ASSERT_TRUE(read_result3.has_value());
    ASSERT_EQ(read_result3.value().index(), 2);
    ASSERT_DOUBLE_EQ(std::get<2>(read_result3.value()), 3.14);
  }
}

// Test variant with complex types
TEST(VariantSerializerTest, ComplexVariant) {
  Fory fory = create_fory();

  std::variant<std::vector<int>, std::string> v1 =
      std::vector<int>{1, 2, 3, 4, 5};
  auto result = fory.serialize(v1);
  ASSERT_TRUE(result.has_value());

  auto read_result =
      fory.deserialize<std::variant<std::vector<int>, std::string>>(
          result.value());
  ASSERT_TRUE(read_result.has_value());
  ASSERT_EQ(read_result.value().index(), 0);

  auto vec = std::get<0>(read_result.value());
  ASSERT_EQ(vec.size(), 5);
  ASSERT_EQ(vec[0], 1);
  ASSERT_EQ(vec[4], 5);
}

// Test variant in xlang mode
TEST(VariantSerializerTest, XlangMode) {
  Fory fory = create_xlang_fory();

  std::variant<int, std::string, bool> v = std::string("xlang");
  auto result = fory.serialize(v);
  ASSERT_TRUE(result.has_value());

  auto read_result =
      fory.deserialize<std::variant<int, std::string, bool>>(result.value());
  ASSERT_TRUE(read_result.has_value());
  ASSERT_EQ(read_result.value().index(), 1);
  ASSERT_EQ(std::get<1>(read_result.value()), "xlang");
}

// Test variant with monostate (empty variant)
TEST(VariantSerializerTest, MonostateVariant) {
  Fory fory = create_fory();

  std::variant<std::monostate, int, std::string> v1;
  auto result = fory.serialize(v1);
  ASSERT_TRUE(result.has_value());

  auto read_result =
      fory.deserialize<std::variant<std::monostate, int, std::string>>(
          result.value());
  ASSERT_TRUE(read_result.has_value());
  ASSERT_EQ(read_result.value().index(), 0);
  ASSERT_TRUE(std::holds_alternative<std::monostate>(read_result.value()));
}

// Test nested variants
TEST(VariantSerializerTest, NestedVariant) {
  Fory fory = create_fory();

  using InnerVariant = std::variant<int, std::string>;
  using OuterVariant = std::variant<InnerVariant, double>;

  OuterVariant v = InnerVariant{std::string("nested")};
  auto result = fory.serialize(v);
  ASSERT_TRUE(result.has_value());

  auto read_result = fory.deserialize<OuterVariant>(result.value());
  ASSERT_TRUE(read_result.has_value());
  ASSERT_EQ(read_result.value().index(), 0);

  auto inner = std::get<0>(read_result.value());
  ASSERT_EQ(inner.index(), 1);
  ASSERT_EQ(std::get<1>(inner), "nested");
}

// Test that variant can be skipped in compatible mode for schema evolution
TEST(VariantSerializerTest, SkipInCompatibleMode) {
  constexpr uint32_t type_id = 1;

  // Create first Fory instance and register OldStruct
  auto fory1 = Fory::builder().compatible(true).xlang(true).build();
  fory1.register_struct<OldStruct>(type_id);

  // Serialize with old schema (two variants)
  OldStruct old_data{42, std::string("hello"), 123};
  auto result = fory1.serialize(old_data);
  ASSERT_TRUE(result.has_value()) << result.error().message();

  // Create second Fory instance and register NewStruct with same type_id
  auto fory2 = Fory::builder().compatible(true).xlang(true).build();
  fory2.register_struct<NewStruct>(type_id);

  // Deserialize with new schema (one variant) - should skip field2
  auto read_result = fory2.deserialize<NewStruct>(result.value());
  ASSERT_TRUE(read_result.has_value()) << read_result.error().message();
  ASSERT_EQ(read_result.value().id, 42);
  ASSERT_EQ(read_result.value().field1.index(), 1);
  ASSERT_EQ(std::get<1>(read_result.value().field1), "hello");
}

namespace {
struct XlangUnionCppStruct {
  using UnionType = std::variant<std::string, int64_t>;
  UnionType union_;

  const UnionType &get_union() const { return union_; }
  void set_union(UnionType value) { union_ = std::move(value); }

  bool operator==(const XlangUnionCppStruct &other) const {
    return union_ == other.union_;
  }
  FORY_STRUCT(XlangUnionCppStruct, FORY_PROPERTY(union, get_union, set_union));
};

// Java's StructWithUnion2.union is non-nullable by default in xlang mode.
// This peer models the same field with an explicit @Nullable annotation.
struct XlangUnionNullablePeerStruct {
  using UnionType = std::optional<std::variant<std::string, int64_t>>;
  UnionType union_;

  const UnionType &get_union() const { return union_; }
  void set_union(UnionType value) { union_ = std::move(value); }

  bool operator==(const XlangUnionNullablePeerStruct &other) const {
    return union_ == other.union_;
  }
  FORY_STRUCT(XlangUnionNullablePeerStruct,
              FORY_PROPERTY(union, get_union, set_union));
};
} // namespace

TEST(VariantSerializerTest, XlangCompatibleStructWithUnionProperty) {
  auto fory_cpp = Fory::builder().xlang(true).compatible(true).build();
  ASSERT_TRUE(fory_cpp.register_struct<XlangUnionCppStruct>(301).ok());

  auto fory_peer = Fory::builder().xlang(true).compatible(true).build();
  ASSERT_TRUE(
      fory_peer.register_struct<XlangUnionNullablePeerStruct>(301).ok());

  XlangUnionCppStruct expected1;
  expected1.union_ = std::string("hello");
  XlangUnionCppStruct expected2;
  expected2.union_ = static_cast<int64_t>(42);

  // 1. Nullable peer -> non-nullable C++ struct
  XlangUnionNullablePeerStruct peer1;
  peer1.union_ = std::variant<std::string, int64_t>(std::string("hello"));
  XlangUnionNullablePeerStruct peer2;
  peer2.union_ = std::variant<std::string, int64_t>(static_cast<int64_t>(42));

  auto bytes1 = fory_peer.serialize(peer1);
  ASSERT_TRUE(bytes1.ok()) << bytes1.error().to_string();
  auto decoded1 = fory_cpp.deserialize<XlangUnionCppStruct>(bytes1.value());
  ASSERT_TRUE(decoded1.ok()) << decoded1.error().to_string();
  ASSERT_EQ(decoded1.value().union_.index(), 0u);
  EXPECT_EQ(decoded1.value(), expected1);

  auto bytes2 = fory_peer.serialize(peer2);
  ASSERT_TRUE(bytes2.ok()) << bytes2.error().to_string();
  auto decoded2 = fory_cpp.deserialize<XlangUnionCppStruct>(bytes2.value());
  ASSERT_TRUE(decoded2.ok()) << decoded2.error().to_string();
  ASSERT_EQ(decoded2.value().union_.index(), 1u);
  EXPECT_EQ(decoded2.value(), expected2);

  // 2. Nullable peer null value -> non-nullable C++ struct keeps default value
  XlangUnionNullablePeerStruct peer_null;
  auto bytes_null = fory_peer.serialize(peer_null);
  ASSERT_TRUE(bytes_null.ok()) << bytes_null.error().to_string();
  auto decoded_null =
      fory_cpp.deserialize<XlangUnionCppStruct>(bytes_null.value());
  ASSERT_TRUE(decoded_null.ok()) << decoded_null.error().to_string();
  ASSERT_EQ(decoded_null.value().union_.index(), 0u);
  EXPECT_EQ(decoded_null.value(), XlangUnionCppStruct{});

  // 3. Non-nullable C++ struct -> nullable peer
  auto back1 = fory_cpp.serialize(decoded1.value());
  ASSERT_TRUE(back1.ok()) << back1.error().to_string();
  auto peer_back1 =
      fory_peer.deserialize<XlangUnionNullablePeerStruct>(back1.value());
  ASSERT_TRUE(peer_back1.ok()) << peer_back1.error().to_string();
  ASSERT_TRUE(peer_back1.value().union_.has_value());
  ASSERT_EQ(peer_back1.value().union_->index(), 0u);
  EXPECT_EQ(peer_back1.value(), peer1);

  auto back2 = fory_cpp.serialize(decoded2.value());
  ASSERT_TRUE(back2.ok()) << back2.error().to_string();
  auto peer_back2 =
      fory_peer.deserialize<XlangUnionNullablePeerStruct>(back2.value());
  ASSERT_TRUE(peer_back2.ok()) << peer_back2.error().to_string();
  ASSERT_TRUE(peer_back2.value().union_.has_value());
  ASSERT_EQ(peer_back2.value().union_->index(), 1u);
  EXPECT_EQ(peer_back2.value(), peer2);
}
