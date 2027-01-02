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
#include "fory/thirdparty/MurmurHash3.h"
#include "gtest/gtest.h"
#include <any>
#include <cstdint>
#include <cstring>
#include <map>
#include <memory>
#include <optional>
#include <set>
#include <string>
#include <thread>
#include <tuple>
#include <unordered_map>
#include <variant>
#include <vector>

namespace fory20_test {

enum class Color : int32_t { RED = 0, GREEN = 1, BLUE = 2 };

struct Point2D {
  int32_t x = 0;
  int32_t y = 0;

  bool operator==(const Point2D &other) const {
    return x == other.x && y == other.y;
  }
};
FORY_STRUCT(Point2D, x, y);

struct Vector2D {
  int32_t x = 0;
  int32_t y = 0;

  bool operator==(const Vector2D &other) const {
    return x == other.x && y == other.y;
  }
};
FORY_STRUCT(Vector2D, x, y);

struct Point3D {
  int32_t x = 0;
  int32_t y = 0;
  int32_t z = 0;

  bool operator==(const Point3D &other) const {
    return x == other.x && y == other.y && z == other.z;
  }
};
FORY_STRUCT(Point3D, x, y, z);

struct UnregOrder {
  int64_t order_id = 0;
  std::string sku;
  Color color = Color::RED;

  bool operator==(const UnregOrder &other) const {
    return order_id == other.order_id && sku == other.sku &&
           color == other.color;
  }
};
FORY_STRUCT(UnregOrder, order_id, sku, color);

struct UnregUser {
  std::string username;
  int32_t age = 0;

  bool operator==(const UnregUser &other) const {
    return username == other.username && age == other.age;
  }
};
FORY_STRUCT(UnregUser, username, age);

template <typename T> struct PageResult {
  int32_t total = 0;
  std::vector<T> items;
  std::optional<T> featured;

  bool operator==(const PageResult<T> &other) const {
    return total == other.total && items == other.items &&
           featured == other.featured;
  }

  FORY_STRUCT(PageResult, total, items, featured);
};

struct UnregEnvelope {
  std::string tag;
  Point2D origin;
  Color color = Color::RED;
  std::vector<UnregOrder> orders;
  std::map<std::string, Point2D> landmarks;
  std::optional<Point2D> target;
  std::variant<int32_t, Point2D, std::string> choice;

  bool operator==(const UnregEnvelope &other) const {
    return tag == other.tag && origin == other.origin && color == other.color &&
           orders == other.orders && landmarks == other.landmarks &&
           target == other.target && choice == other.choice;
  }
};
FORY_STRUCT(UnregEnvelope, tag, origin, color, orders, landmarks, target,
            choice);

struct EvolvedSender {
  int32_t x = 0;
  int32_t y = 0;
  std::string dropped_text;
  Point3D dropped_nested;

  bool operator==(const EvolvedSender &other) const {
    return x == other.x && y == other.y && dropped_text == other.dropped_text &&
           dropped_nested == other.dropped_nested;
  }
};
FORY_STRUCT(EvolvedSender, x, y, dropped_text, dropped_nested);

struct UnregRefNode {
  int32_t id = 0;
  std::shared_ptr<UnregRefNode> next;
  fory::serialization::SharedWeak<UnregRefNode> parent;
};
FORY_STRUCT(UnregRefNode, id, next, parent);

struct SharedViewPairSame {
  std::shared_ptr<Point2D> first;
  std::shared_ptr<Point2D> second;
};
FORY_STRUCT(SharedViewPairSame, first, second);

struct SharedViewPairMismatch {
  std::shared_ptr<Point2D> first;
  std::shared_ptr<Vector2D> second;
};
FORY_STRUCT(SharedViewPairMismatch, first, second);

struct PolyBase {
  int32_t base_id = 0;
  virtual ~PolyBase() = default;
};
FORY_STRUCT(PolyBase, base_id);

struct PolyDerived : PolyBase {
  std::string label;
};
FORY_STRUCT(PolyDerived, FORY_BASE(PolyBase), label);

struct NonEvolvingFixed {
  int32_t a = 0;
  int32_t b = 0;

  bool operator==(const NonEvolvingFixed &other) const {
    return a == other.a && b == other.b;
  }
};
FORY_STRUCT(NonEvolvingFixed, a, b);

struct UnregExtValue {
  int32_t code = 0;

  bool operator==(const UnregExtValue &other) const {
    return code == other.code;
  }
};

} // namespace fory20_test

FORY_STRUCT_EVOLVING(fory20_test::NonEvolvingFixed, false);

namespace fory {
namespace serialization {

template <> struct Serializer<fory20_test::UnregExtValue> {
  static constexpr TypeId type_id = TypeId::EXT;
  static constexpr bool read_data_always_advances = true;

  static void write_type_info(WriteContext &ctx) {
    auto res = ctx.write_ext_type_info<fory20_test::UnregExtValue>();
    if (FORY_PREDICT_FALSE(!res.ok())) {
      ctx.set_error(std::move(res).error());
    }
  }

  static void read_type_info(ReadContext &ctx) {
    ctx.read_ext_type_info_for<fory20_test::UnregExtValue>(ctx.error());
  }

  static void write(const fory20_test::UnregExtValue &value, WriteContext &ctx,
                    RefMode ref_mode, bool write_type, bool = false) {
    write_not_null_ref_flag(ctx, ref_mode);
    if (write_type) {
      write_type_info(ctx);
      if (FORY_PREDICT_FALSE(ctx.has_error())) {
        return;
      }
    }
    write_data(value, ctx);
  }

  static void write_data(const fory20_test::UnregExtValue &value,
                         WriteContext &ctx) {
    ctx.write_var_int32(value.code);
  }

  static void write_data_generic(const fory20_test::UnregExtValue &value,
                                 WriteContext &ctx, bool) {
    write_data(value, ctx);
  }

  static fory20_test::UnregExtValue read(ReadContext &ctx, RefMode ref_mode,
                                         bool read_type) {
    bool has_value = read_null_only_flag(ctx, ref_mode);
    if (ctx.has_error() || !has_value) {
      return {};
    }
    if (read_type) {
      read_type_info(ctx);
      if (FORY_PREDICT_FALSE(ctx.has_error())) {
        return {};
      }
    }
    return read_data(ctx);
  }

  static fory20_test::UnregExtValue read_data(ReadContext &ctx) {
    fory20_test::UnregExtValue out;
    out.code = ctx.read_var_int32(ctx.error());
    return out;
  }

  static fory20_test::UnregExtValue
  read_with_type_info(ReadContext &ctx, RefMode ref_mode, const TypeInfo &) {
    return read(ctx, ref_mode, false);
  }
};

} // namespace serialization
} // namespace fory

namespace fory {
namespace serialization {
namespace {

using namespace fory20_test;

enum class RegMode { Unregistered, ById, ByName };

template <typename T> void apply_struct_reg(Fory &fory, RegMode mode) {
  if (mode == RegMode::ById) {
    ASSERT_TRUE(fory.register_struct<T>(1001).ok());
  } else if (mode == RegMode::ByName) {
    ASSERT_TRUE(fory.register_struct<T>("demo", "Point2D").ok());
  }
}

TEST(Fory20Test, FourByTwoMatrixXlangAndNative) {
  const Point2D sample{17, -42};
  for (bool xlang : {true, false}) {
    for (bool compatible : {false, true}) {
      for (RegMode writer_mode :
           {RegMode::Unregistered, RegMode::ById, RegMode::ByName}) {
        for (RegMode reader_mode :
             {RegMode::Unregistered, RegMode::ById, RegMode::ByName}) {
          // Cross-registration (BY_ID vs BY_NAME) in non-compatible mode
          // intentionally rejects conflicting registered identities.
          if (!compatible && writer_mode != RegMode::Unregistered &&
              reader_mode != RegMode::Unregistered &&
              writer_mode != reader_mode) {
            auto writer =
                Fory::builder().xlang(xlang).compatible(compatible).build();
            auto reader =
                Fory::builder().xlang(xlang).compatible(compatible).build();
            apply_struct_reg<Point2D>(writer, writer_mode);
            apply_struct_reg<Point2D>(reader, reader_mode);
            auto bytes = writer.serialize(sample);
            ASSERT_TRUE(bytes.ok()) << bytes.error().to_string();
            auto decoded = reader.deserialize<Point2D>(bytes.value().data(),
                                                       bytes.value().size());
            EXPECT_FALSE(decoded.ok());
            continue;
          }

          auto writer =
              Fory::builder().xlang(xlang).compatible(compatible).build();
          auto reader =
              Fory::builder().xlang(xlang).compatible(compatible).build();
          apply_struct_reg<Point2D>(writer, writer_mode);
          apply_struct_reg<Point2D>(reader, reader_mode);

          auto bytes = writer.serialize(sample);
          ASSERT_TRUE(bytes.ok()) << bytes.error().to_string();
          EXPECT_EQ(bytes.value()[0], xlang ? 0x41 : 0x40);

          auto decoded = reader.deserialize<Point2D>(bytes.value().data(),
                                                     bytes.value().size());
          ASSERT_TRUE(decoded.ok())
              << "xlang=" << xlang << " compatible=" << compatible
              << " writer=" << static_cast<int>(writer_mode)
              << " reader=" << static_cast<int>(reader_mode)
              << " err=" << decoded.error().to_string();
          EXPECT_EQ(decoded.value(), sample);
        }
      }
    }
  }
}

TEST(Fory20Test, ConflictingRegistrationsRejected) {
  for (bool compatible : {false, true}) {
    // Wire BY_ID=1001 resolves locally to Vector2D, reading into Point2D
    // (unregistered or registered as 1002) must fail.
    auto writer = Fory::builder().xlang(true).compatible(compatible).build();
    ASSERT_TRUE(writer.register_struct<Point2D>(1001).ok());
    auto bytes = writer.serialize(Point2D{1, 2});
    ASSERT_TRUE(bytes.ok());

    auto reader_unreg =
        Fory::builder().xlang(true).compatible(compatible).build();
    ASSERT_TRUE(reader_unreg.register_struct<Vector2D>(1001).ok());
    EXPECT_FALSE(
        reader_unreg
            .deserialize<Point2D>(bytes.value().data(), bytes.value().size())
            .ok());

    auto reader_other_id =
        Fory::builder().xlang(true).compatible(compatible).build();
    ASSERT_TRUE(reader_other_id.register_struct<Point2D>(1002).ok());
    ASSERT_TRUE(reader_other_id.register_struct<Vector2D>(1001).ok());
    EXPECT_FALSE(
        reader_other_id
            .deserialize<Point2D>(bytes.value().data(), bytes.value().size())
            .ok());

    // Wire BY_NAME("demo","Taken") resolves locally to Vector2D, reading into
    // Point2D must fail.
    auto writer_name =
        Fory::builder().xlang(true).compatible(compatible).build();
    ASSERT_TRUE(writer_name.register_struct<Point2D>("demo", "Taken").ok());
    auto name_bytes = writer_name.serialize(Point2D{3, 4});
    ASSERT_TRUE(name_bytes.ok());

    auto reader_name =
        Fory::builder().xlang(true).compatible(compatible).build();
    ASSERT_TRUE(reader_name.register_struct<Vector2D>("demo", "Taken").ok());
    EXPECT_FALSE(reader_name
                     .deserialize<Point2D>(name_bytes.value().data(),
                                           name_bytes.value().size())
                     .ok());
  }
}

TEST(Fory20Test, UnregisteredNestedStructsEnumsContainersVariantsAndExt) {
  for (bool compatible : {false, true}) {
    auto fory = Fory::builder().xlang(true).compatible(compatible).build();

    UnregEnvelope env;
    env.tag = "fory-2.0";
    env.origin = Point2D{10, 20};
    env.color = Color::BLUE;
    env.orders = {UnregOrder{101, "alpha", Color::GREEN},
                  UnregOrder{202, "beta", Color::RED}};
    env.landmarks = {{"home", Point2D{1, 2}}, {"work", Point2D{3, 4}}};
    env.target = Point2D{99, 100};
    env.choice = Point2D{7, 8};

    auto bytes = fory.serialize(env);
    ASSERT_TRUE(bytes.ok()) << bytes.error().to_string();
    auto decoded = fory.deserialize<UnregEnvelope>(bytes.value().data(),
                                                   bytes.value().size());
    ASSERT_TRUE(decoded.ok()) << decoded.error().to_string();
    EXPECT_EQ(decoded.value(), env);

    // Top-level unregistered enum, ext, containers, tuple.
    auto enum_bytes = fory.serialize(Color::GREEN);
    ASSERT_TRUE(enum_bytes.ok());
    EXPECT_EQ(enum_bytes.value()[2], static_cast<uint8_t>(TypeId::ENUM));
    auto decoded_enum = fory.deserialize<Color>(enum_bytes.value().data(),
                                                enum_bytes.value().size());
    ASSERT_TRUE(decoded_enum.ok());
    EXPECT_EQ(decoded_enum.value(), Color::GREEN);

    auto ext_bytes = fory.serialize(UnregExtValue{777});
    ASSERT_TRUE(ext_bytes.ok());
    EXPECT_EQ(ext_bytes.value()[2], static_cast<uint8_t>(TypeId::EXT));
    auto decoded_ext = fory.deserialize<UnregExtValue>(
        ext_bytes.value().data(), ext_bytes.value().size());
    ASSERT_TRUE(decoded_ext.ok());
    EXPECT_EQ(decoded_ext.value(), UnregExtValue{777});

    std::vector<UnregOrder> order_list = env.orders;
    auto list_bytes = fory.serialize(order_list);
    ASSERT_TRUE(list_bytes.ok());
    auto decoded_list = fory.deserialize<std::vector<UnregOrder>>(
        list_bytes.value().data(), list_bytes.value().size());
    ASSERT_TRUE(decoded_list.ok());
    EXPECT_EQ(decoded_list.value(), order_list);

    std::tuple<Point2D, Color, UnregExtValue> tup{Point2D{5, 6}, Color::BLUE,
                                                  UnregExtValue{12}};
    auto tup_bytes = fory.serialize(tup);
    ASSERT_TRUE(tup_bytes.ok());
    auto decoded_tup =
        fory.deserialize<std::tuple<Point2D, Color, UnregExtValue>>(
            tup_bytes.value().data(), tup_bytes.value().size());
    ASSERT_TRUE(decoded_tup.ok());
    EXPECT_EQ(decoded_tup.value(), tup);
  }
}

TEST(Fory20Test, StructuralCollisionAndEvolutionL2Isolation) {
  auto fory = Fory::builder().xlang(true).compatible(true).build();

  // Same UNBOUND wire TypeMeta deserialized into Point2D, Vector2D, and
  // Point3D on the same Fory instance without L1/L2 cross-contamination.
  auto pt_bytes = fory.serialize(Point2D{11, 22});
  ASSERT_TRUE(pt_bytes.ok());
  EXPECT_EQ(pt_bytes.value()[2],
            static_cast<uint8_t>(TypeId::COMPATIBLE_STRUCT));

  for (int i = 0; i < 3; ++i) {
    auto as_point = fory.deserialize<Point2D>(pt_bytes.value().data(),
                                              pt_bytes.value().size());
    ASSERT_TRUE(as_point.ok()) << as_point.error().to_string();
    EXPECT_EQ(as_point.value(), (Point2D{11, 22}));

    auto as_vec = fory.deserialize<Vector2D>(pt_bytes.value().data(),
                                             pt_bytes.value().size());
    ASSERT_TRUE(as_vec.ok()) << as_vec.error().to_string();
    EXPECT_EQ(as_vec.value(), (Vector2D{11, 22}));

    auto as_pt3 = fory.deserialize<Point3D>(pt_bytes.value().data(),
                                            pt_bytes.value().size());
    ASSERT_TRUE(as_pt3.ok()) << as_pt3.error().to_string();
    EXPECT_EQ(as_pt3.value(), (Point3D{11, 22, 0}));
  }

  // Evolved sender with extra nested unregistered struct field skipped cleanly.
  EvolvedSender sender{33, 44, "skip-me", Point3D{1, 2, 3}};
  auto evolved_bytes = fory.serialize(sender);
  ASSERT_TRUE(evolved_bytes.ok());
  auto decoded_pt = fory.deserialize<Point2D>(evolved_bytes.value().data(),
                                              evolved_bytes.value().size());
  ASSERT_TRUE(decoded_pt.ok()) << decoded_pt.error().to_string();
  EXPECT_EQ(decoded_pt.value(), (Point2D{33, 44}));
}

TEST(Fory20Test, TemplateStructSlotIsolation) {
  for (bool compatible : {false, true}) {
    auto fory = Fory::builder().xlang(true).compatible(compatible).build();
    PageResult<UnregOrder> order_page{
        2,
        {UnregOrder{1, "A", Color::RED}, UnregOrder{2, "B", Color::BLUE}},
        UnregOrder{1, "A", Color::RED}};
    PageResult<UnregUser> user_page{
        2, {UnregUser{"alice", 30}, UnregUser{"bob", 40}}, std::nullopt};

    auto order_bytes = fory.serialize(order_page);
    ASSERT_TRUE(order_bytes.ok()) << order_bytes.error().to_string();
    auto user_bytes = fory.serialize(user_page);
    ASSERT_TRUE(user_bytes.ok()) << user_bytes.error().to_string();

    auto decoded_orders = fory.deserialize<PageResult<UnregOrder>>(
        order_bytes.value().data(), order_bytes.value().size());
    ASSERT_TRUE(decoded_orders.ok()) << decoded_orders.error().to_string();
    EXPECT_EQ(decoded_orders.value(), order_page);

    auto decoded_users = fory.deserialize<PageResult<UnregUser>>(
        user_bytes.value().data(), user_bytes.value().size());
    ASSERT_TRUE(decoded_users.ok()) << decoded_users.error().to_string();
    EXPECT_EQ(decoded_users.value(), user_page);
  }
}

TEST(Fory20Test, UnregisteredSharedRefCyclesAndTypeMismatch) {
  for (bool compatible : {false, true}) {
    auto fory = Fory::builder()
                    .xlang(true)
                    .compatible(compatible)
                    .track_ref(true)
                    .build();

    auto root = std::make_shared<UnregRefNode>();
    root->id = 1;
    auto child = std::make_shared<UnregRefNode>();
    child->id = 2;
    root->next = child;
    child->parent = SharedWeak<UnregRefNode>::from(root);

    auto bytes = fory.serialize(root);
    ASSERT_TRUE(bytes.ok()) << bytes.error().to_string();
    auto decoded = fory.deserialize<std::shared_ptr<UnregRefNode>>(
        bytes.value().data(), bytes.value().size());
    ASSERT_TRUE(decoded.ok()) << decoded.error().to_string();
    ASSERT_NE(decoded.value(), nullptr);
    EXPECT_EQ(decoded.value()->id, 1);
    ASSERT_NE(decoded.value()->next, nullptr);
    EXPECT_EQ(decoded.value()->next->id, 2);
    EXPECT_EQ(decoded.value()->next->parent.upgrade(), decoded.value());

    // Shared reference bound to Point2D first, then requested as Vector2D
    // must fail cleanly via RefReader type verification.
    auto shared_pt = std::make_shared<Point2D>(Point2D{5, 9});
    SharedViewPairSame pair{shared_pt, shared_pt};
    auto pair_bytes = fory.serialize(pair);
    ASSERT_TRUE(pair_bytes.ok()) << pair_bytes.error().to_string();

    auto ok_pair = fory.deserialize<SharedViewPairSame>(
        pair_bytes.value().data(), pair_bytes.value().size());
    ASSERT_TRUE(ok_pair.ok()) << ok_pair.error().to_string();
    EXPECT_EQ(ok_pair.value().first, ok_pair.value().second);

    auto bad_pair = fory.deserialize<SharedViewPairMismatch>(
        pair_bytes.value().data(), pair_bytes.value().size());
    EXPECT_FALSE(bad_pair.ok());
  }
}

TEST(Fory20Test, DynamicAnyAndPolymorphicRejectUnbound) {
  for (bool compatible : {false, true}) {
    auto writer = Fory::builder().xlang(true).compatible(compatible).build();
    auto bytes = writer.serialize(Point2D{7, 9});
    ASSERT_TRUE(bytes.ok());

    auto reader = Fory::builder().xlang(true).compatible(compatible).build();
    ASSERT_TRUE(reader.register_struct<PolyDerived>(500).ok());
    ASSERT_TRUE(register_any_type<PolyDerived>(reader.type_resolver()).ok());

    auto any_res = reader.deserialize<std::any>(bytes.value().data(),
                                                bytes.value().size());
    EXPECT_FALSE(any_res.ok());

    auto poly_res = reader.deserialize<std::shared_ptr<PolyBase>>(
        bytes.value().data(), bytes.value().size());
    EXPECT_FALSE(poly_res.ok());
  }
}

TEST(Fory20Test, ProtocolHeaderAndReservedIdentityKindValidation) {
  auto fory = Fory::builder().xlang(true).compatible(true).build();
  auto valid = fory.serialize<int32_t>(42);
  ASSERT_TRUE(valid.ok());
  EXPECT_EQ(valid.value()[0], 0x41);

  for (uint8_t bad_header : std::vector<uint8_t>{0x00, 0x01, 0x03, 0x40, 0x42,
                                                 0x43, 0x45, 0x81, 0xC1}) {
    std::vector<uint8_t> bytes = valid.value();
    bytes[0] = bad_header;
    auto res = fory.deserialize<int32_t>(bytes.data(), bytes.size());
    EXPECT_FALSE(res.ok()) << "header=0x" << std::hex
                           << static_cast<int>(bad_header);
  }

  // Reserved identity_kind = 3 (bits 5..6 = 11 -> 0xE0) in field-bearing
  // TypeMeta body header must be rejected.
  Buffer body;
  body.write_uint8(0xE0); // bit7=1, identity_kind=3 (reserved), num_fields=0
  const uint32_t meta_size = body.writer_index();
  uint64_t header = meta_size;
  std::vector<uint8_t> hash_input(meta_size + 2);
  std::memcpy(hash_input.data(), body.data(), meta_size);
  hash_input[meta_size] = static_cast<uint8_t>(header);
  hash_input[meta_size + 1] = static_cast<uint8_t>(header >> 8);
  int64_t hash_out[2] = {0, 0};
  MurmurHash3_x64_128(hash_input.data(), static_cast<int>(hash_input.size()),
                      47, hash_out);
  uint64_t shifted = static_cast<uint64_t>(hash_out[0]) << 12;
  if (static_cast<int64_t>(shifted) < 0) {
    shifted = ~shifted + 1;
  }
  header |= shifted & (UINT64_MAX << 12);
  Buffer encoded;
  encoded.write_int64(static_cast<int64_t>(header));
  encoded.write_bytes(body.data(), meta_size);
  auto parsed = TypeMeta::from_bytes(encoded, nullptr);
  EXPECT_FALSE(parsed.ok());
}

TEST(Fory20Test, NamedNonEvolvingStructWritesIdentityOnlyMeta) {
  auto fory = Fory::builder().xlang(true).compatible(true).build();
  ASSERT_TRUE(fory.register_struct<NonEvolvingFixed>("fixed", "Pair").ok());
  auto bytes = fory.serialize(NonEvolvingFixed{10, 20});
  ASSERT_TRUE(bytes.ok()) << bytes.error().to_string();
  EXPECT_EQ(bytes.value()[2], static_cast<uint8_t>(TypeId::NAMED_STRUCT));

  auto info = fory.type_resolver().get_type_info<NonEvolvingFixed>();
  ASSERT_TRUE(info.ok());
  ASSERT_GT(info.value()->type_def.size(), sizeof(uint64_t));
  // bit7=0, kind_code=1 (NAMED_STRUCT, 0 fields on wire)
  EXPECT_EQ(info.value()->type_def[sizeof(uint64_t)], 0x01);

  auto decoded = fory.deserialize<NonEvolvingFixed>(bytes.value().data(),
                                                    bytes.value().size());
  ASSERT_TRUE(decoded.ok()) << decoded.error().to_string();
  EXPECT_EQ(decoded.value(), (NonEvolvingFixed{10, 20}));
}

TEST(Fory20Test, RegistrationFreezeAfterFailedDeserializeAndMultiThread) {
  // Single-threaded Fory freezes even when first deserialize fails.
  auto fory = Fory::builder().xlang(true).compatible(true).build();
  uint8_t bad_bytes[] = {0x01};
  EXPECT_FALSE(fory.deserialize<Point2D>(bad_bytes, sizeof(bad_bytes)).ok());
  EXPECT_FALSE(fory.register_struct<Point2D>(1).ok());

  // Unregistered structs still work after freeze.
  auto bytes = fory.serialize(Point2D{4, 5});
  ASSERT_TRUE(bytes.ok());
  auto decoded =
      fory.deserialize<Point2D>(bytes.value().data(), bytes.value().size());
  ASSERT_TRUE(decoded.ok());
  EXPECT_EQ(decoded.value(), (Point2D{4, 5}));

  // ThreadSafeFory concurrent unregistered serde + freeze.
  auto ts_fory =
      Fory::builder().xlang(true).compatible(true).build_thread_safe();
  auto first = ts_fory.serialize(Point2D{1, 2});
  ASSERT_TRUE(first.ok());
  EXPECT_FALSE(ts_fory.register_struct<Point2D>(1).ok());

  std::vector<std::thread> threads;
  for (int t = 0; t < 4; ++t) {
    threads.emplace_back([&ts_fory, t]() {
      for (int i = 0; i < 50; ++i) {
        Point2D p{t * 100 + i, -i};
        auto out = ts_fory.serialize(p);
        ASSERT_TRUE(out.ok());
        auto in = ts_fory.deserialize<Point2D>(out.value().data(),
                                               out.value().size());
        ASSERT_TRUE(in.ok());
        EXPECT_EQ(in.value(), p);
      }
    });
  }
  for (auto &th : threads) {
    th.join();
  }
}

TEST(Fory20Test, UnboundSchemaQuotaSaturationStillDecodes) {
  auto reader = Fory::builder()
                    .xlang(true)
                    .compatible(true)
                    .max_schema_versions_per_type(1)
                    .build();
  auto writer = Fory::builder().xlang(true).compatible(true).build();

  auto b1 = writer.serialize(Point2D{1, 2});
  auto b2 = writer.serialize(Point3D{3, 4, 5});
  auto b3 = writer.serialize(EvolvedSender{6, 7, "hi", Point3D{8, 9, 10}});
  ASSERT_TRUE(b1.ok());
  ASSERT_TRUE(b2.ok());
  ASSERT_TRUE(b3.ok());

  // First UNBOUND schema consumes the single cached slot; subsequent distinct
  // UNBOUND schemas overflow cleanly into root-local storage and still decode.
  auto d1 = reader.deserialize<Point2D>(b1.value().data(), b1.value().size());
  auto d2 = reader.deserialize<Point2D>(b2.value().data(), b2.value().size());
  auto d3 = reader.deserialize<Point2D>(b3.value().data(), b3.value().size());
  ASSERT_TRUE(d1.ok()) << d1.error().to_string();
  ASSERT_TRUE(d2.ok()) << d2.error().to_string();
  ASSERT_TRUE(d3.ok()) << d3.error().to_string();
  EXPECT_EQ(d1.value(), (Point2D{1, 2}));
  EXPECT_EQ(d2.value(), (Point2D{3, 4}));
  EXPECT_EQ(d3.value(), (Point2D{6, 7}));

  // Also verify L2 slot.adapted stays bounded by max_schema_versions_per_type
  // both when adapting overflow wire schemas and when adapting multiple
  // distinct named wire schemas to the same unregistered target.
  auto named_writer = Fory::builder().xlang(true).compatible(true).build();
  ASSERT_TRUE(named_writer.register_struct<Point3D>("ns", "WireA").ok());
  ASSERT_TRUE(named_writer.register_struct<EvolvedSender>("ns", "WireB").ok());
  auto n1 = named_writer.serialize(std::vector<Point3D>{Point3D{10, 20, 30}});
  auto n2 = named_writer.serialize(
      std::vector<EvolvedSender>{EvolvedSender{40, 50, "x", Point3D{1, 2, 3}}});
  ASSERT_TRUE(n1.ok());
  ASSERT_TRUE(n2.ok());

  auto v1 = reader.deserialize<std::vector<Point2D>>(n1.value().data(),
                                                     n1.value().size());
  ASSERT_TRUE(v1.ok()) << v1.error().to_string();
  ASSERT_EQ(v1.value().size(), 1u);
  EXPECT_EQ(v1.value()[0], (Point2D{10, 20}));

  auto v2 = reader.deserialize<std::vector<Point2D>>(n2.value().data(),
                                                     n2.value().size());
  ASSERT_TRUE(v2.ok()) << v2.error().to_string();
  ASSERT_EQ(v2.value().size(), 1u);
  EXPECT_EQ(v2.value()[0], (Point2D{40, 50}));

  // Directly inspect LocalTypeSlot::adapted on a ReadContext with quota 1.
  Config cfg;
  cfg.xlang = true;
  cfg.compatible = true;
  cfg.max_schema_versions_per_type = 1;
  ReadContext ctx(cfg, std::make_unique<TypeResolver>());
  auto ti_a = named_writer.type_resolver().get_type_info<Point3D>();
  auto ti_b = named_writer.type_resolver().get_type_info<EvolvedSender>();
  ASSERT_TRUE(ti_a.ok());
  ASSERT_TRUE(ti_b.ok());
  for (const auto *ti : {ti_a.value(), ti_b.value()}) {
    Buffer buf;
    buf.write_var_uint32(0); // inline TypeDef marker (LSB=0)
    buf.write_bytes(ti->type_def.data(),
                    static_cast<uint32_t>(ti->type_def.size()));
    buf.reader_index(0);
    ctx.attach(buf);
    auto wire_res = ctx.read_type_meta();
    ASSERT_TRUE(wire_res.ok()) << wire_res.error().to_string();
    Error err;
    const TypeInfo *adapted =
        ctx.adapt_struct_meta_for<Point2D>(wire_res.value(), err);
    ASSERT_TRUE(err.ok()) << err.to_string();
    ASSERT_NE(adapted, nullptr);
    ctx.detach();
    ctx.reset();
  }
  auto slot_res = ctx.type_resolver().get_or_init_local_slot<Point2D>();
  ASSERT_TRUE(slot_res.ok());
  EXPECT_EQ(slot_res.value()->adapted.size(), 1u);
}

TEST(Fory20Test, CompatibleValueVectorOfPolymorphicBaseWriterOnlyRegistered) {
  PolyBase first;
  first.base_id = 11;
  PolyBase second;
  second.base_id = 22;
  PolyBase third;
  third.base_id = 33;
  std::vector<PolyBase> input{first, second, third};

  for (bool use_named : {false, true}) {
    auto writer = Fory::builder().xlang(true).compatible(true).build();
    if (use_named) {
      ASSERT_TRUE(writer.register_struct<PolyBase>("test", "PolyBase").ok());
    } else {
      ASSERT_TRUE(writer.register_struct<PolyBase>(501).ok());
    }

    auto bytes = writer.serialize(input);
    ASSERT_TRUE(bytes.ok()) << bytes.error().to_string();

    // Reader intentionally does not register PolyBase.
    auto reader = Fory::builder().xlang(true).compatible(true).build();
    auto decoded = reader.deserialize<std::vector<PolyBase>>(
        bytes.value().data(), bytes.value().size());
    ASSERT_TRUE(decoded.ok()) << decoded.error().to_string();
    ASSERT_EQ(decoded.value().size(), input.size());
    for (size_t i = 0; i < input.size(); ++i) {
      EXPECT_EQ(decoded.value()[i].base_id, input[i].base_id);
    }
  }
}

} // namespace
} // namespace serialization
} // namespace fory
