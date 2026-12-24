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

use std::collections::HashMap;

use fory_core::fory::Fory;
use fory_core::TypeId;
use fory_derive::ForyStruct;

// Test 1: Simple struct with one primitive field, non-compatible mode
#[test]
fn test_one_field_primitive_non_compatible() {
    #[derive(ForyStruct, Debug, PartialEq)]
    struct Data {
        value: i32,
    }

    let mut fory = Fory::builder().xlang(false).compatible(false).build();
    fory.register::<Data>(100).unwrap();
    let data = Data { value: 42 };
    let bytes = fory.serialize(&data).unwrap();
    let result: Data = fory.deserialize(&bytes).unwrap();
    assert_eq!(data, result);
}

// Test 2: Simple struct with one String field, non-compatible mode
#[test]
fn test_one_field_string_non_compatible() {
    #[derive(ForyStruct, Debug, PartialEq)]
    struct Data {
        name: String,
    }

    let mut fory = Fory::builder().xlang(false).compatible(false).build();
    fory.register::<Data>(101).unwrap();
    let data = Data {
        name: String::from("hello"),
    };
    let bytes = fory.serialize(&data).unwrap();
    let result: Data = fory.deserialize(&bytes).unwrap();
    assert_eq!(data, result);
}

// Test 3: Compatible mode - serialize with one field, deserialize with different type
#[test]
fn test_compatible_field_type_change() {
    #[derive(ForyStruct, Debug)]
    struct Data1 {
        value: i32,
    }

    #[derive(ForyStruct, Debug)]
    struct Data2 {
        value: Option<i32>,
    }

    let mut fory1 = Fory::builder().xlang(false).compatible(true).build();
    let mut fory2 = Fory::builder().xlang(false).compatible(true).build();
    fory1.register::<Data1>(100).unwrap();
    fory2.register::<Data2>(100).unwrap();

    let data1 = Data1 { value: 42 };
    let bytes = fory1.serialize(&data1).unwrap();
    let result: Data2 = fory2.deserialize(&bytes).unwrap();
    assert_eq!(result.value.unwrap(), 42i32);
}

#[test]
fn test_struct_evolving_override() {
    #[derive(ForyStruct, Debug, PartialEq)]
    struct Evolving {
        id: i32,
    }

    #[derive(ForyStruct, Debug, PartialEq)]
    #[fory(evolving = false)]
    struct Fixed {
        id: i32,
    }

    let mut fory = Fory::builder()
        .xlang(true)
        .compatible(true)
        .track_ref(false)
        .build();
    fory.register::<Evolving>(100).unwrap();
    fory.register::<Fixed>(101).unwrap();

    let evolving = Evolving { id: 123 };
    let evolving_bytes = fory.serialize(&evolving).unwrap();
    assert!(evolving_bytes.len() > 2);
    assert_eq!(evolving_bytes[2], TypeId::COMPATIBLE_STRUCT as u8);

    let fixed = Fixed { id: 123 };
    let fixed_bytes = fory.serialize(&fixed).unwrap();
    assert!(fixed_bytes.len() > 2);
    assert_eq!(fixed_bytes[2], TypeId::TYPED_STRUCT as u8);
    assert!(fixed_bytes.len() < evolving_bytes.len());

    let evolving_result: Evolving = fory.deserialize(&evolving_bytes).unwrap();
    assert_eq!(evolving, evolving_result);

    let fixed_result: Fixed = fory.deserialize(&fixed_bytes).unwrap();
    assert_eq!(fixed, fixed_result);
}

// Test 4: Compatible mode - serialize with field, deserialize with empty struct
#[test]
fn test_compatible_to_empty_struct() {
    #[derive(ForyStruct, Debug)]
    struct DataWithField {
        value: i32,
        name: String,
    }

    #[derive(ForyStruct, Debug)]
    struct EmptyData {}

    let mut fory1 = Fory::builder().xlang(false).compatible(true).build();
    let mut fory2 = Fory::builder().xlang(false).compatible(true).build();
    fory1.register::<DataWithField>(101).unwrap();
    fory2.register::<EmptyData>(101).unwrap();

    let data1 = DataWithField {
        value: 42,
        name: String::from("test"),
    };
    let bytes = fory1.serialize(&data1).unwrap();
    let _result: EmptyData = fory2.deserialize(&bytes).unwrap();
    // If we get here without panic, the test passes
}

// Test 5: Compatible mode - empty struct to struct with fields (fields get defaults)
#[test]
fn test_compatible_from_empty_struct() {
    #[derive(ForyStruct, Debug)]
    struct EmptyData {}

    #[derive(ForyStruct, Debug)]
    struct DataWithField {
        value: i32,
        name: String,
    }

    let mut fory1 = Fory::builder().xlang(false).compatible(true).build();
    let mut fory2 = Fory::builder().xlang(false).compatible(true).build();
    fory1.register::<EmptyData>(102).unwrap();
    fory2.register::<DataWithField>(102).unwrap();

    let data1 = EmptyData {};
    let bytes = fory1.serialize(&data1).unwrap();
    let result: DataWithField = fory2.deserialize(&bytes).unwrap();
    assert_eq!(result.value, 0); // Default for i32
    assert_eq!(result.name, String::default()); // Default for String
}

#[test]
fn test_compatible_vec_to_empty_struct() {
    #[derive(ForyStruct, Debug)]
    struct DataWithField {
        value: Vec<i32>,
        name: String,
    }

    #[derive(ForyStruct, Debug)]
    struct EmptyData {}

    let mut fory1 = Fory::builder().xlang(false).compatible(true).build();
    let mut fory2 = Fory::builder().xlang(false).compatible(true).build();
    fory1.register::<DataWithField>(101).unwrap();
    fory2.register::<EmptyData>(101).unwrap();

    let data1 = DataWithField {
        value: vec![32],
        name: String::from("test"),
    };
    let bytes = fory1.serialize(&data1).unwrap();
    let _result: EmptyData = fory2.deserialize(&bytes).unwrap();
    // If we get here without panic, the test passes
}

#[test]
fn test_compatible_map_to_empty_struct() {
    #[derive(ForyStruct, Debug)]
    struct DataWithField {
        value: HashMap<String, i32>,
        name: String,
    }

    #[derive(ForyStruct, Debug)]
    struct EmptyData {}

    let mut fory1 = Fory::builder().xlang(false).compatible(true).build();
    let mut fory2 = Fory::builder().xlang(false).compatible(true).build();
    fory1.register::<DataWithField>(101).unwrap();
    fory2.register::<EmptyData>(101).unwrap();

    let data1 = DataWithField {
        value: HashMap::from([(String::from("k1"), 1i32), (String::from("k2"), 2i32)]),
        name: String::from("test"),
    };
    let bytes = fory1.serialize(&data1).unwrap();
    let _result: EmptyData = fory2.deserialize(&bytes).unwrap();
    // If we get here without panic, the test passes
}

#[test]
fn test_struct_with_float16_fields() {
    use fory_core::types::float16::float16;

    #[derive(ForyStruct, Debug)]
    struct Float16Data {
        scalar: float16,
        vec_field: Vec<float16>,
        arr_field: [float16; 3],
    }

    let mut fory = Fory::builder().xlang(false).compatible(false).build();
    fory.register::<Float16Data>(200).unwrap();

    let obj = Float16Data {
        scalar: float16::from_f32(1.5),
        vec_field: vec![
            float16::from_f32(1.0),
            float16::from_f32(2.0),
            float16::INFINITY,
        ],
        arr_field: [float16::from_f32(-1.0), float16::MAX, float16::ZERO],
    };

    let bin = fory.serialize(&obj).unwrap();
    let obj2: Float16Data = fory.deserialize(&bin).expect("deserialize Float16Data");

    assert_eq!(obj2.scalar.to_bits(), float16::from_f32(1.5).to_bits());
    assert_eq!(obj2.vec_field.len(), 3);
    assert_eq!(
        obj2.vec_field[0].to_bits(),
        float16::from_f32(1.0).to_bits()
    );
    assert!(obj2.vec_field[2].is_infinite() && obj2.vec_field[2].is_sign_positive());
    assert_eq!(
        obj2.arr_field[0].to_bits(),
        float16::from_f32(-1.0).to_bits()
    );
    assert_eq!(obj2.arr_field[1].to_bits(), float16::MAX.to_bits());
    assert_eq!(obj2.arr_field[2].to_bits(), float16::ZERO.to_bits());
}

#[test]
fn test_struct_with_bfloat16_fields() {
    use fory_core::types::bfloat16::bfloat16;

    #[derive(ForyStruct, Debug)]
    struct BFloat16Data {
        scalar: bfloat16,
        vec_field: Vec<bfloat16>,
        arr_field: [bfloat16; 3],
    }

    let mut fory = Fory::builder().xlang(false).compatible(false).build();
    fory.register::<BFloat16Data>(201).unwrap();

    let obj = BFloat16Data {
        scalar: bfloat16::from_f32(1.5),
        vec_field: vec![
            bfloat16::from_f32(1.0),
            bfloat16::from_f32(2.0),
            bfloat16::INFINITY,
        ],
        arr_field: [bfloat16::from_f32(-1.0), bfloat16::MAX, bfloat16::ZERO],
    };

    let bin = fory.serialize(&obj).unwrap();
    let obj2: BFloat16Data = fory.deserialize(&bin).expect("deserialize BFloat16Data");

    assert_eq!(obj2.scalar.to_bits(), bfloat16::from_f32(1.5).to_bits());
    assert_eq!(obj2.vec_field.len(), 3);
    assert_eq!(
        obj2.vec_field[0].to_bits(),
        bfloat16::from_f32(1.0).to_bits()
    );
    assert!(obj2.vec_field[2].is_infinite() && !obj2.vec_field[2].is_sign_negative());
    assert_eq!(
        obj2.arr_field[0].to_bits(),
        bfloat16::from_f32(-1.0).to_bits()
    );
    assert_eq!(obj2.arr_field[1].to_bits(), bfloat16::MAX.to_bits());
    assert_eq!(obj2.arr_field[2].to_bits(), bfloat16::ZERO.to_bits());
}
