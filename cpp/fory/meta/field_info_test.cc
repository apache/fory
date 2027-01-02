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

#include "gtest/gtest.h"

#include "fory/meta/field.h"
#include "fory/meta/field_info.h"
#include <cstdint>
#include <type_traits>

namespace fory {

namespace test {

struct A {
  int x;
  float y;
  bool z;
  FORY_STRUCT(A, x, y, z);
};

TEST(FieldInfo, Simple) {
  A a;
  constexpr auto info = meta::fory_field_info(a);

  static_assert(info.Size == 3);

  static_assert(info.Name == "A");

  static_assert(info.Names[0] == "x");
  static_assert(info.Names[1] == "y");
  static_assert(info.Names[2] == "z");

  static_assert(std::get<0>(decltype(info)::ptrs()) == &A::x);
  static_assert(std::get<1>(decltype(info)::ptrs()) == &A::y);
  static_assert(std::get<2>(decltype(info)::ptrs()) == &A::z);
}

struct B {
  A a;
  int hidden;
  FORY_STRUCT(B, a);
};

TEST(FieldInfo, Hidden) {
  B b;
  constexpr auto info = meta::fory_field_info(b);

  static_assert(info.Size == 1);

  static_assert(info.Name == "B");

  static_assert(info.Names[0] == "a");

  static_assert(std::get<0>(decltype(info)::ptrs()) == &B::a);
}

struct C {
  const int32_t &value() const { return value_; }
  int32_t &value() { return value_; }
  C &value(int32_t v) {
    value_ = v;
    return *this;
  }

  const int32_t &get_count() const { return count_; }
  C &set_count(int32_t v) {
    count_ = v;
    return *this;
  }

  int32_t value_ = 0;
  int32_t count_ = 0;

  FORY_STRUCT(C, FORY_PROPERTY(value),
              FORY_PROPERTY(count, get_count, set_count, fory::F(7).varint()));
};

struct Empty {
  FORY_STRUCT(Empty);
};

#define FIELDS()
struct EmptyFromMacro {
  FORY_STRUCT(EmptyFromMacro, FIELDS());
};
#undef FIELDS

TEST(FieldInfo, Empty) {
  Empty empty;
  constexpr auto info = meta::fory_field_info(empty);

  static_assert(info.Size == 0);
  static_assert(info.Name == "Empty");
}

TEST(FieldInfo, EmptyFromMacro) {
  EmptyFromMacro empty;
  constexpr auto info = meta::fory_field_info(empty);

  static_assert(info.Size == 0);
  static_assert(info.Name == "EmptyFromMacro");
}

struct Base {
  int id;
  FORY_STRUCT(Base, id);
};

struct Derived : Base {
  int extra;
  FORY_STRUCT(Derived, FORY_BASE(Base), extra);
};

struct Wide {
  int f0;
  int f1;
  int f2;
  int f3;
  int f4;
  int f5;
  int f6;
  int f7;
  int f8;
  int f9;
  int f10;
  int f11;
  int f12;
  int f13;
  int f14;
  int f15;
  int f16;
  int f17;
  int f18;
  int f19;
  int f20;
  int f21;
  int f22;
  int f23;
  int f24;
  int f25;
  int f26;
  int f27;
  int f28;
  int f29;
  int f30;
  int f31;
  int f32;
  int f33;
  int f34;
  int f35;
  int f36;
  int f37;
  int f38;
  int f39;
  int f40;
  int f41;
  int f42;
  int f43;
  int f44;
  int f45;
  int f46;
  int f47;
  int f48;
  int f49;
  int f50;
  int f51;
  int f52;
  int f53;
  int f54;
  int f55;
  int f56;
  int f57;
  int f58;
  int f59;
  int f60;
  int f61;
  int f62;
  int f63;
  FORY_STRUCT(Wide, f0, f1, f2, f3, f4, f5, f6, f7, f8, f9, f10, f11, f12, f13,
              f14, f15, f16, f17, f18, f19, f20, f21, f22, f23, f24, f25, f26,
              f27, f28, f29, f30, f31, f32, f33, f34, f35, f36, f37, f38, f39,
              f40, f41, f42, f43, f44, f45, f46, f47, f48, f49, f50, f51, f52,
              f53, f54, f55, f56, f57, f58, f59, f60, f61, f62, f63);
};

TEST(FieldInfo, SixtyFourFields) {
  Wide wide;
  constexpr auto info = meta::fory_field_info(wide);

  static_assert(info.Size == 64);
  static_assert(info.Names[0] == "f0");
  static_assert(info.Names[63] == "f63");
  static_assert(std::get<0>(decltype(info)::ptrs()) == &Wide::f0);
  static_assert(std::get<63>(decltype(info)::ptrs()) == &Wide::f63);
}

TEST(FieldInfo, Base) {
  Derived derived;
  derived.id = 7;
  constexpr auto info = meta::fory_field_info(derived);

  static_assert(info.Size == 2);
  static_assert(info.Names[0] == "id");
  static_assert(info.Names[1] == "extra");

  auto entries = decltype(info)::ptrs();
  EXPECT_EQ(field_value_get(derived, std::get<0>(entries)), 7);
}

TEST(FieldInfo, Property) {
  C c;
  constexpr auto info = meta::fory_field_info(c);

  static_assert(info.Size == 2);
  static_assert(info.Names[0] == "value");
  static_assert(info.Names[1] == "count");

  using ValueEntry = decltype(std::get<0>(decltype(info)::ptrs()));
  using CountEntry = decltype(std::get<1>(decltype(info)::ptrs()));
  static_assert(meta::IsPropertyDescriptorV<ValueEntry>);
  static_assert(meta::IsPropertyDescriptorV<CountEntry>);
  static_assert(std::is_same_v<meta::FieldRawTypeT<C, ValueEntry>, int32_t>);
  static_assert(std::is_same_v<meta::FieldRawTypeT<C, CountEntry>, int32_t>);
  static_assert(std::get<1>(decltype(info)::entries).meta.id_ == 7);
  static_assert(std::get<1>(decltype(info)::entries).meta.encoding_ ==
                Encoding::Varint);

  auto entries = decltype(info)::ptrs();
  field_value_set(c, std::get<0>(entries), 11);
  field_value_set(c, std::get<1>(entries), 22);
  EXPECT_EQ(field_value_get(c, std::get<0>(entries)), 11);
  EXPECT_EQ(field_value_get(c, std::get<1>(entries)), 22);
}

} // namespace test

} // namespace fory

int main(int argc, char **argv) {
  ::testing::InitGoogleTest(&argc, argv);
  return RUN_ALL_TESTS();
}
