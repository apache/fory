// Licensed to the Apache Software Foundation (ASF) under one
// or more contributor license agreements.  See the NOTICE file
// distributed with this work for additional information
// regarding copyright ownership.  The ASF licenses this file
// to you under the Apache License, Version 2.0 (the
// "License"); you may not use this file except in compliance
// with the License.  You may obtain a copy of the License at
//
//   http://www.apache.org/licenses/LICENSE-2.0
//
// Unless required by applicable law or agreed to in writing,
// software distributed under the License is distributed on an
// "AS IS" BASIS, WITHOUT WARRANTIES OR CONDITIONS OF ANY
// KIND, either express or implied.  See the License for the
// specific language governing permissions and limitations
// under the License.

use fory_core::buffer::Writer;
use fory_core::error::Error;
use fory_core::meta::TypeMeta;
use fory_core::resolver::RefFlag;
use fory_core::type_id::config_flags::{IS_CROSS_LANGUAGE_FLAG, PROTOCOL_VERSION_2};
use fory_core::types::{ArcWeak, RcWeak, UnknownCase};
use fory_core::{
    register_trait_type, Fory, ForyObject, ReadContext, Serializer, TypeId, WriteContext,
};
use fory_derive::{ForyEnum, ForyStruct, ForyUnion};
use std::any::Any;
use std::cell::RefCell;
use std::collections::{HashMap, HashSet};
use std::rc::Rc;
use std::sync::{Arc, Mutex};

#[derive(ForyStruct, Debug, Clone, PartialEq)]
struct ChildItem {
    id: i32,
    tag: String,
}

#[derive(ForyStruct, Debug, Clone, PartialEq)]
struct ParentOrder {
    order_id: i64,
    item: ChildItem,
    items: Vec<ChildItem>,
    labels: HashMap<String, ChildItem>,
}

#[derive(ForyEnum, Debug, Clone, Copy, PartialEq, Eq, Default)]
enum Color {
    #[default]
    Red,
    Green,
    Blue,
}

#[derive(ForyUnion, Debug, Clone, PartialEq)]
enum EventUnion {
    #[fory(default, id = 0)]
    Empty,
    #[fory(id = 1)]
    Count(i32),
    #[fory(id = 2)]
    Item(ChildItem),
    #[fory(unknown)]
    Unknown(UnknownCase),
}

#[derive(Debug, Clone, PartialEq, Eq)]
struct CustomToken(String);

impl Serializer for CustomToken {
    type Target = Self;

    fn write_data(value: &Self, context: &mut WriteContext) -> Result<(), Error> {
        String::write_data(&value.0, context)
    }

    fn read_data(context: &mut ReadContext) -> Result<Self, Error> {
        Ok(CustomToken(String::read_data(context)?))
    }

    fn default_value(_context: &mut ReadContext) -> Result<Self, Error> {
        Ok(CustomToken(String::new()))
    }
}

#[derive(ForyStruct, Debug, Clone, PartialEq)]
#[fory(evolving = false)]
struct FixedPoint {
    x: i32,
    y: i32,
}

#[derive(ForyStruct, Debug, Clone, PartialEq)]
struct EmptyStruct {}

#[derive(ForyStruct, Debug, Clone, PartialEq)]
struct WideStruct32 {
    f00: i32,
    f01: i32,
    f02: i32,
    f03: i32,
    f04: i32,
    f05: i32,
    f06: i32,
    f07: i32,
    f08: i32,
    f09: i32,
    f10: i32,
    f11: i32,
    f12: i32,
    f13: i32,
    f14: i32,
    f15: i32,
    f16: i32,
    f17: i32,
    f18: i32,
    f19: i32,
    f20: i32,
    f21: i32,
    f22: i32,
    f23: i32,
    f24: i32,
    f25: i32,
    f26: i32,
    f27: i32,
    f28: i32,
    f29: i32,
    f30: i32,
    f31: i32,
}

#[derive(Copy, Clone)]
enum RegMode {
    Unregistered,
    ById,
    ByName,
}

fn build_fory(xlang: bool, compatible: bool, reg: RegMode) -> Fory {
    let mut fory = Fory::builder()
        .xlang(xlang)
        .compatible(compatible)
        .track_ref(false)
        .build();
    match reg {
        RegMode::Unregistered => {}
        RegMode::ById => {
            fory.register::<ChildItem>(101).unwrap();
            fory.register::<ParentOrder>(102).unwrap();
            fory.register::<Color>(103).unwrap();
            fory.register_union::<EventUnion>(104).unwrap();
            fory.register_serializer::<CustomToken>(105).unwrap();
            fory.register::<FixedPoint>(106).unwrap();
            fory.register::<EmptyStruct>(107).unwrap();
            fory.register::<WideStruct32>(108).unwrap();
        }
        RegMode::ByName => {
            fory.register_by_name::<ChildItem>("v2.ChildItem").unwrap();
            fory.register_by_name::<ParentOrder>("v2.ParentOrder")
                .unwrap();
            fory.register_by_name::<Color>("v2.Color").unwrap();
            fory.register_union_by_name::<EventUnion>("v2.EventUnion")
                .unwrap();
            fory.register_serializer_by_name::<CustomToken>("v2.CustomToken")
                .unwrap();
            fory.register_by_name::<FixedPoint>("v2.FixedPoint")
                .unwrap();
            fory.register_by_name::<EmptyStruct>("v2.EmptyStruct")
                .unwrap();
            fory.register_by_name::<WideStruct32>("v2.WideStruct32")
                .unwrap();
        }
    }
    fory
}

#[test]
fn matrix_4x2_struct_nested_enum_union_ext() {
    let order = ParentOrder {
        order_id: 9001,
        item: ChildItem {
            id: 1,
            tag: "alpha".to_string(),
        },
        items: vec![
            ChildItem {
                id: 2,
                tag: "beta".to_string(),
            },
            ChildItem {
                id: 3,
                tag: "gamma".to_string(),
            },
        ],
        labels: HashMap::from([(
            "primary".to_string(),
            ChildItem {
                id: 4,
                tag: "delta".to_string(),
            },
        )]),
    };
    let wide = WideStruct32 {
        f00: 0,
        f01: 1,
        f02: 2,
        f03: 3,
        f04: 4,
        f05: 5,
        f06: 6,
        f07: 7,
        f08: 8,
        f09: 9,
        f10: 10,
        f11: 11,
        f12: 12,
        f13: 13,
        f14: 14,
        f15: 15,
        f16: 16,
        f17: 17,
        f18: 18,
        f19: 19,
        f20: 20,
        f21: 21,
        f22: 22,
        f23: 23,
        f24: 24,
        f25: 25,
        f26: 26,
        f27: 27,
        f28: 28,
        f29: 29,
        f30: 30,
        f31: 31,
    };
    let union_val = EventUnion::Item(ChildItem {
        id: 77,
        tag: "inside_union".to_string(),
    });
    let fixed = FixedPoint { x: 10, y: -20 };
    let token = CustomToken("secret-token".to_string());

    let pairs = [
        (RegMode::Unregistered, RegMode::Unregistered),
        (RegMode::ById, RegMode::ById),
        (RegMode::ByName, RegMode::ByName),
        (RegMode::ById, RegMode::Unregistered),
        (RegMode::Unregistered, RegMode::ById),
        (RegMode::ByName, RegMode::Unregistered),
        (RegMode::Unregistered, RegMode::ByName),
    ];

    for xlang in [false, true] {
        for compatible in [false, true] {
            for (writer_reg, reader_reg) in pairs {
                let writer = build_fory(xlang, compatible, writer_reg);
                let reader = build_fory(xlang, compatible, reader_reg);

                let bytes = writer.serialize(&order).unwrap();
                let decoded: ParentOrder = reader.deserialize(&bytes).unwrap();
                assert_eq!(decoded, order);

                let bytes = writer.serialize(&Color::Blue).unwrap();
                let decoded: Color = reader.deserialize(&bytes).unwrap();
                assert_eq!(decoded, Color::Blue);

                let bytes = writer.serialize(&union_val).unwrap();
                let decoded: EventUnion = reader.deserialize(&bytes).unwrap();
                assert_eq!(decoded, union_val);

                let bytes = writer.serialize(&token).unwrap();
                let decoded: CustomToken = reader.deserialize(&bytes).unwrap();
                assert_eq!(decoded, token);

                let bytes = writer.serialize(&fixed).unwrap();
                let decoded: FixedPoint = reader.deserialize(&bytes).unwrap();
                assert_eq!(decoded, fixed);

                let bytes = writer.serialize(&EmptyStruct {}).unwrap();
                let decoded: EmptyStruct = reader.deserialize(&bytes).unwrap();
                assert_eq!(decoded, EmptyStruct {});

                let bytes = writer.serialize(&wide).unwrap();
                let decoded: WideStruct32 = reader.deserialize(&bytes).unwrap();
                assert_eq!(decoded, wide);
            }
        }
    }
}

#[test]
fn native_unregistered_rich_enum_variants_and_evolution() {
    #[derive(ForyUnion, Debug, PartialEq)]
    enum RichEnumV1 {
        #[fory(default)]
        Unit,
        Tuple(i32, String),
        Named {
            a: i32,
            b: String,
            extra: i64,
        },
    }

    #[derive(ForyUnion, Debug, PartialEq)]
    enum RichEnumV2 {
        #[fory(default)]
        Unit,
        Tuple(i32, String),
        Named {
            a: i32,
            b: String,
            added: i32,
        },
    }

    for compatible in [false, true] {
        let fory = Fory::builder().xlang(false).compatible(compatible).build();
        for value in [
            RichEnumV1::Unit,
            RichEnumV1::Tuple(7, "tuple".to_string()),
            RichEnumV1::Named {
                a: 11,
                b: "named".to_string(),
                extra: 99,
            },
        ] {
            let bytes = fory.serialize(&value).unwrap();
            let decoded: RichEnumV1 = fory.deserialize(&bytes).unwrap();
            assert_eq!(decoded, value);
        }
    }

    // Schema evolution on unregistered native named enum variant in compatible mode.
    let fory = Fory::builder().xlang(false).compatible(true).build();
    let v1 = RichEnumV1::Named {
        a: 19,
        b: "evolved".to_string(),
        extra: 12345,
    };
    let bytes = fory.serialize(&v1).unwrap();
    let v2: RichEnumV2 = fory.deserialize(&bytes).unwrap();
    assert_eq!(
        v2,
        RichEnumV2::Named {
            a: 19,
            b: "evolved".to_string(),
            added: 0,
        }
    );
}

#[test]
fn structural_collision_point2d_vector2d_and_evolution() {
    #[derive(ForyStruct, Debug, PartialEq)]
    struct Point2D {
        x: f64,
        y: f64,
    }

    #[derive(ForyStruct, Debug, PartialEq)]
    struct Vector2D {
        x: f64,
        y: f64,
    }

    #[derive(ForyStruct, Debug, PartialEq)]
    struct Ray {
        origin: Point2D,
        dir: Vector2D,
    }

    #[derive(ForyStruct, Debug, PartialEq)]
    struct Point2DEvolved {
        x: f64,
        y: f64,
        label: String,
    }

    #[derive(ForyStruct, Debug, PartialEq)]
    struct Vector2DEvolved {
        x: f64,
        z: f64,
    }

    #[derive(ForyStruct, Debug, PartialEq)]
    struct RayEvolved {
        origin: Point2DEvolved,
        dir: Vector2DEvolved,
    }

    // 1. Both Point2D and Vector2D unregistered with identical UNBOUND TypeMeta hashes.
    let fory = Fory::builder().xlang(true).compatible(true).build();
    let ray = Ray {
        origin: Point2D { x: 1.5, y: 2.5 },
        dir: Vector2D { x: 3.5, y: 4.5 },
    };
    let bytes = fory.serialize(&ray).unwrap();
    let decoded: Ray = fory.deserialize(&bytes).unwrap();
    assert_eq!(decoded, ray);

    // 2. Two targets with different schemas adapting the exact same UNBOUND wire TypeMeta
    //    (verifies L1 wire stub is never polluted by L2 per-target adaptation).
    let evolved: RayEvolved = fory.deserialize(&bytes).unwrap();
    assert_eq!(
        evolved,
        RayEvolved {
            origin: Point2DEvolved {
                x: 1.5,
                y: 2.5,
                label: String::new(),
            },
            dir: Vector2DEvolved { x: 3.5, z: 0.0 },
        }
    );
    // Repeat to verify L2 cache hits for both targets remain isolated.
    let evolved_again: RayEvolved = fory.deserialize(&bytes).unwrap();
    assert_eq!(evolved_again, evolved);

    // 3. Stream back-reference sharing: peer writes Point2D twice (second uses stream ref 0)
    //    and reader decodes as (Point2D, Vector2D) in a struct!
    #[derive(ForyStruct, Debug, PartialEq)]
    struct TwoPoints {
        origin: Point2D,
        dir: Point2D,
    }
    let shared_stream_bytes = fory
        .serialize(&TwoPoints {
            origin: Point2D { x: 7.0, y: 8.0 },
            dir: Point2D { x: 9.0, y: 10.0 },
        })
        .unwrap();
    let decoded_ray: Ray = fory.deserialize(&shared_stream_bytes).unwrap();
    assert_eq!(
        decoded_ray,
        Ray {
            origin: Point2D { x: 7.0, y: 8.0 },
            dir: Vector2D { x: 9.0, y: 10.0 },
        }
    );
    let decoded_evolved: RayEvolved = fory.deserialize(&shared_stream_bytes).unwrap();
    assert_eq!(
        decoded_evolved,
        RayEvolved {
            origin: Point2DEvolved {
                x: 7.0,
                y: 8.0,
                label: String::new(),
            },
            dir: Vector2DEvolved { x: 9.0, z: 0.0 },
        }
    );
}

#[test]
fn generic_struct_slot_isolation_p0_3() {
    #[derive(ForyStruct, Debug, PartialEq)]
    struct OrderItem {
        order_no: i64,
    }

    #[derive(ForyStruct, Debug, PartialEq)]
    struct UserItem {
        username: String,
    }

    #[derive(ForyStruct, Debug, PartialEq)]
    struct PageResult<T: Serializer<Target = T>> {
        total: i32,
        items: Vec<T>,
    }

    for compatible in [false, true] {
        let fory = Fory::builder().xlang(true).compatible(compatible).build();
        let order_page = PageResult {
            total: 2,
            items: vec![OrderItem { order_no: 10 }, OrderItem { order_no: 20 }],
        };
        let user_page = PageResult {
            total: 1,
            items: vec![UserItem {
                username: "alice".to_string(),
            }],
        };

        // Alternate repeatedly on the same Fory instance to prove PageResult<OrderItem> and
        // PageResult<UserItem> own distinct process-unique local slots and never collide.
        for _ in 0..3 {
            let b_order = fory.serialize(&order_page).unwrap();
            let b_user = fory.serialize(&user_page).unwrap();
            let d_order: PageResult<OrderItem> = fory.deserialize(&b_order).unwrap();
            let d_user: PageResult<UserItem> = fory.deserialize(&b_user).unwrap();
            assert_eq!(d_order, order_page);
            assert_eq!(d_user, user_page);
        }
    }
}

#[test]
fn root_generic_containers_unregistered() {
    #[derive(ForyStruct, Debug, Clone, PartialEq, Eq, Hash)]
    struct Key {
        id: i32,
    }

    for compatible in [false, true] {
        let fory = Fory::builder()
            .xlang(true)
            .compatible(compatible)
            .track_ref(true)
            .build();

        let vec_val = vec![
            ChildItem {
                id: 1,
                tag: "a".to_string(),
            },
            ChildItem {
                id: 2,
                tag: "b".to_string(),
            },
        ];
        assert_eq!(
            fory.deserialize::<Vec<ChildItem>>(&fory.serialize(&vec_val).unwrap())
                .unwrap(),
            vec_val
        );

        let set_val = HashSet::from([Key { id: 1 }, Key { id: 2 }]);
        assert_eq!(
            fory.deserialize::<HashSet<Key>>(&fory.serialize(&set_val).unwrap())
                .unwrap(),
            set_val
        );

        let map_val = HashMap::from([("k".to_string(), vec_val[0].clone())]);
        assert_eq!(
            fory.deserialize::<HashMap<String, ChildItem>>(&fory.serialize(&map_val).unwrap())
                .unwrap(),
            map_val
        );

        let arr_val = [vec_val[0].clone(), vec_val[1].clone()];
        assert_eq!(
            fory.deserialize::<[ChildItem; 2]>(&fory.serialize(&arr_val).unwrap())
                .unwrap(),
            arr_val
        );

        let tup_val = (vec_val[0].clone(), Key { id: 9 });
        assert_eq!(
            fory.deserialize::<(ChildItem, Key)>(&fory.serialize(&tup_val).unwrap())
                .unwrap(),
            tup_val
        );

        let rc_val = Rc::new(vec_val[0].clone());
        let rc_bytes = fory.serialize(&rc_val).unwrap();
        assert_eq!(
            fory.deserialize::<Rc<ChildItem>>(&rc_bytes).unwrap(),
            rc_val
        );

        let arc_val = Arc::new(vec_val[1].clone());
        let arc_bytes = fory.serialize(&arc_val).unwrap();
        assert_eq!(
            fory.deserialize::<Arc<ChildItem>>(&arc_bytes).unwrap(),
            arc_val
        );

        let shared_vec = vec![rc_val.clone(), rc_val.clone()];
        let decoded_shared: Vec<Rc<ChildItem>> = fory
            .deserialize(&fory.serialize(&shared_vec).unwrap())
            .unwrap();
        assert_eq!(decoded_shared.len(), 2);
        assert!(Rc::ptr_eq(&decoded_shared[0], &decoded_shared[1]));
    }
}

#[test]
fn shared_ref_cycles_and_type_mismatch_rejection() {
    // 1. Valid unregistered cyclic graphs via Rc<RefCell<..>>/RcWeak and Arc<Mutex<..>>/ArcWeak.
    #[derive(ForyStruct, Debug)]
    struct RcNode {
        id: i32,
        next: RcWeak<RefCell<RcNode>>,
    }

    #[derive(ForyStruct, Debug)]
    struct ArcNode {
        id: i32,
        next: ArcWeak<Mutex<ArcNode>>,
    }

    for compatible in [false, true] {
        let fory = Fory::builder()
            .xlang(false)
            .compatible(compatible)
            .track_ref(true)
            .build();

        let rc_node = Rc::new(RefCell::new(RcNode {
            id: 42,
            next: RcWeak::new(),
        }));
        rc_node.borrow_mut().next = RcWeak::from(&rc_node);
        let rc_bytes = fory.serialize(&rc_node).unwrap();
        let rc_decoded: Rc<RefCell<RcNode>> = fory.deserialize(&rc_bytes).unwrap();
        assert_eq!(rc_decoded.borrow().id, 42);
        let upgraded = rc_decoded.borrow().next.upgrade().unwrap();
        assert!(Rc::ptr_eq(&rc_decoded, &upgraded));

        let arc_node = Arc::new(Mutex::new(ArcNode {
            id: 84,
            next: ArcWeak::new(),
        }));
        arc_node.lock().unwrap().next = ArcWeak::from(&arc_node);
        let arc_bytes = fory.serialize(&arc_node).unwrap();
        let arc_decoded: Arc<Mutex<ArcNode>> = fory.deserialize(&arc_bytes).unwrap();
        assert_eq!(arc_decoded.lock().unwrap().id, 84);
        let upgraded = arc_decoded.lock().unwrap().next.upgrade().unwrap();
        assert!(Arc::ptr_eq(&arc_decoded, &upgraded));
    }

    // 2. Shared-ref type mismatch: writer serializes the same Rc/Arc object twice,
    //    reader binds the first occurrence to SmallView and expects FullView on the back-ref.
    //    Must return Err for Rc, Arc, RcWeak, AND ArcWeak!
    #[derive(ForyStruct, Debug)]
    struct FullView {
        id: i32,
        secret: String,
    }

    #[derive(ForyStruct, Debug)]
    struct SmallView {
        id: i32,
    }

    #[derive(ForyStruct, Debug)]
    struct WireRcHolder {
        first: Rc<FullView>,
        second: Rc<FullView>,
    }

    #[derive(ForyStruct, Debug)]
    struct ReaderRcMismatch {
        first: Rc<SmallView>,
        second: Rc<FullView>,
    }

    #[derive(ForyStruct, Debug)]
    struct WireRcWeakHolder {
        first: Rc<FullView>,
        second: RcWeak<FullView>,
    }

    #[derive(ForyStruct, Debug)]
    struct ReaderRcWeakMismatch {
        first: Rc<SmallView>,
        second: RcWeak<FullView>,
    }

    #[derive(ForyStruct, Debug)]
    struct WireArcHolder {
        first: Arc<FullView>,
        second: Arc<FullView>,
    }

    #[derive(ForyStruct, Debug)]
    struct ReaderArcMismatch {
        first: Arc<SmallView>,
        second: Arc<FullView>,
    }

    #[derive(ForyStruct, Debug)]
    struct WireArcWeakHolder {
        first: Arc<FullView>,
        second: ArcWeak<FullView>,
    }

    #[derive(ForyStruct, Debug)]
    struct ReaderArcWeakMismatch {
        first: Arc<SmallView>,
        second: ArcWeak<FullView>,
    }

    let fory = Fory::builder()
        .xlang(false)
        .compatible(true)
        .track_ref(true)
        .build();

    let shared_rc = Rc::new(FullView {
        id: 1,
        secret: "top".to_string(),
    });
    let bytes = fory
        .serialize(&WireRcHolder {
            first: shared_rc.clone(),
            second: shared_rc.clone(),
        })
        .unwrap();
    assert!(fory.deserialize::<ReaderRcMismatch>(&bytes).is_err());

    let bytes = fory
        .serialize(&WireRcWeakHolder {
            first: shared_rc.clone(),
            second: RcWeak::from(&shared_rc),
        })
        .unwrap();
    assert!(fory.deserialize::<ReaderRcWeakMismatch>(&bytes).is_err());

    let shared_arc = Arc::new(FullView {
        id: 2,
        secret: "secret".to_string(),
    });
    let bytes = fory
        .serialize(&WireArcHolder {
            first: shared_arc.clone(),
            second: shared_arc.clone(),
        })
        .unwrap();
    assert!(fory.deserialize::<ReaderArcMismatch>(&bytes).is_err());

    let bytes = fory
        .serialize(&WireArcWeakHolder {
            first: shared_arc.clone(),
            second: ArcWeak::from(&shared_arc),
        })
        .unwrap();
    assert!(fory.deserialize::<ReaderArcWeakMismatch>(&bytes).is_err());
}

trait DynamicEntity: ForyObject {
    fn item_id(&self) -> i32;
}

impl DynamicEntity for ChildItem {
    fn item_id(&self) -> i32 {
        self.id
    }
}

register_trait_type!(DynamicEntity, ChildItem);

#[test]
fn dynamic_any_and_trait_reject_unbound() {
    let mut reg_fory = Fory::builder().xlang(true).compatible(true).build();
    reg_fory.register::<ChildItem>(777).unwrap();
    let registered_box: Box<dyn DynamicEntity> = Box::new(ChildItem {
        id: 99,
        tag: "r".to_string(),
    });
    let registered_bytes = reg_fory.serialize(&registered_box).unwrap();
    let decoded_box: Box<dyn DynamicEntity> = reg_fory.deserialize(&registered_bytes).unwrap();
    assert_eq!(decoded_box.item_id(), 99);

    let writer_compat = Fory::builder().xlang(true).compatible(true).build();
    let writer_noncompat = Fory::builder().xlang(true).compatible(false).build();
    let reader_compat = Fory::builder().xlang(true).compatible(true).build();
    let reader_noncompat = Fory::builder().xlang(true).compatible(false).build();

    let unbound_compat_struct = writer_compat
        .serialize(&ChildItem {
            id: 1,
            tag: "u".to_string(),
        })
        .unwrap();
    let unbound_struct = writer_noncompat
        .serialize(&ChildItem {
            id: 1,
            tag: "u".to_string(),
        })
        .unwrap();
    let unbound_enum = writer_noncompat.serialize(&Color::Green).unwrap();
    let unbound_ext = writer_noncompat
        .serialize(&CustomToken("x".to_string()))
        .unwrap();
    let unbound_union = writer_noncompat.serialize(&EventUnion::Count(3)).unwrap();

    assert!(reader_compat
        .deserialize::<Box<dyn Any>>(&unbound_compat_struct)
        .is_err());
    assert!(reader_compat
        .deserialize::<Rc<dyn Any>>(&unbound_compat_struct)
        .is_err());
    assert!(reader_compat
        .deserialize::<Arc<dyn Any + Send + Sync>>(&unbound_compat_struct)
        .is_err());
    assert!(reader_compat
        .deserialize::<Box<dyn DynamicEntity>>(&unbound_compat_struct)
        .is_err());
    for bytes in [&unbound_struct, &unbound_enum, &unbound_ext, &unbound_union] {
        assert!(reader_noncompat.deserialize::<Box<dyn Any>>(bytes).is_err());
        assert!(reader_noncompat.deserialize::<Rc<dyn Any>>(bytes).is_err());
        assert!(reader_noncompat
            .deserialize::<Arc<dyn Any + Send + Sync>>(bytes)
            .is_err());
        assert!(reader_noncompat
            .deserialize::<Box<dyn DynamicEntity>>(bytes)
            .is_err());
    }
}

#[test]
fn protocol_header_identity_kind_freeze_and_quota() {
    let xlang_fory = Fory::builder().xlang(true).compatible(true).build();
    let native_fory = Fory::builder().xlang(false).compatible(true).build();

    // 1. Reject 1.x headers (version 00), reserved versions (10/11), reserved bits, OOB flag.
    for bad_header in [
        0x00u8, // 1.x native
        0x01u8, // 1.x xlang
        0x80u8, // reserved version 10
        0x81u8, 0xC0u8, // reserved version 11
        0xC1u8, 0x44u8, // reserved bit 2
        0x45u8, 0x48u8, // reserved bit 3
        0x42u8, // OOB
        0x43u8, // OOB + xlang
    ] {
        let bytes = [
            bad_header,
            RefFlag::NotNullValue as i8 as u8,
            TypeId::INT32 as u8,
            0,
            0,
            0,
            0,
        ];
        assert!(xlang_fory.deserialize::<i32>(&bytes).is_err());
        assert!(native_fory.deserialize::<i32>(&bytes).is_err());
    }

    // 2. Reject reserved identity_kind = 3 in TypeMeta body header (0b1110_0000 = 0xE0).
    let mut bad_meta_frame = Vec::new();
    {
        let mut w = Writer::from_buffer(&mut bad_meta_frame);
        w.write_u8(PROTOCOL_VERSION_2 | IS_CROSS_LANGUAGE_FLAG);
        w.write_i8(RefFlag::NotNullValue as i8);
        w.write_u8(TypeId::COMPATIBLE_STRUCT as u8);
        w.write_var_u32(0); // new inline TypeMeta
        let body = [0xE0u8]; // bit7=1, identity_kind=3 (reserved), num_fields=0
        let mut hash_input = Vec::with_capacity(3);
        hash_input.extend_from_slice(&body);
        hash_input.push(1);
        hash_input.push(0);
        let h = fory_core::util::murmurhash3_x64_128(&hash_input, 47).0 as i64;
        let header = (h.wrapping_shl(12).wrapping_abs()) | 1;
        w.write_i64(header);
        w.write_bytes(&body);
    }
    assert!(xlang_fory
        .deserialize::<EmptyStruct>(&bad_meta_frame)
        .is_err());

    // 3. Registration freeze after successful op AND after failed op.
    let mut frozen_after_ok = Fory::builder().xlang(true).compatible(true).build();
    let _ = frozen_after_ok.serialize(&123i32).unwrap();
    assert!(frozen_after_ok.register::<ChildItem>(500).is_err());

    let mut frozen_after_err = Fory::builder().xlang(true).compatible(true).build();
    assert!(frozen_after_err.deserialize::<i32>(&[0x01u8]).is_err());
    assert!(frozen_after_err.register::<ChildItem>(501).is_err());

    // 4. Quota saturation for UNBOUND remote schemas: continues decoding safely past limit.
    let reader = Fory::builder()
        .xlang(true)
        .compatible(true)
        .max_schema_versions_per_type(2)
        .build();
    for i in 0..5u32 {
        let mut frame = Vec::new();
        let meta = TypeMeta::new(
            TypeId::COMPATIBLE_STRUCT as u32,
            u32::MAX,
            fory_core::meta::MetaString::get_empty().clone(),
            fory_core::meta::MetaString::get_empty().clone(),
            false,
            vec![fory_core::meta::FieldInfo::new(
                &format!("extra_{i}"),
                fory_core::meta::FieldType::new(TypeId::INT32 as u32, false, vec![]),
            )],
        )
        .unwrap();
        let mut w = Writer::from_buffer(&mut frame);
        w.write_u8(PROTOCOL_VERSION_2 | IS_CROSS_LANGUAGE_FLAG);
        w.write_i8(RefFlag::NotNullValue as i8);
        w.write_u8(TypeId::COMPATIBLE_STRUCT as u8);
        w.write_var_u32(0);
        w.write_bytes(meta.get_bytes());
        w.write_i32(i as i32);
        let decoded: EmptyStruct = reader.deserialize(&frame).unwrap();
        assert_eq!(decoded, EmptyStruct {});
    }
}
