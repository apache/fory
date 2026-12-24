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

use crate::context::{ReadContext, WriteContext};
use crate::error::Error;
use crate::resolver::TypeInfo;
use crate::serializer::StructSerializer;
use crate::type_id::TypeId;
use crate::util::ENABLE_FORY_DEBUG_OUTPUT;
use std::any::Any;
use std::rc::Rc;

#[inline(always)]
pub fn actual_type_id(_type_id: u32, register_by_name: bool, compatible: bool) -> u32 {
    if compatible {
        TypeId::COMPATIBLE_STRUCT as u32
    } else if register_by_name {
        TypeId::NAMED_STRUCT as u32
    } else {
        TypeId::TYPED_STRUCT as u32
    }
}

#[inline(always)]
pub fn write_type_info_fast<T: StructSerializer>(context: &mut WriteContext) -> Result<(), Error> {
    context.write_struct_type_info::<T>()
}

#[inline(always)]
pub fn read_type_info(context: &mut ReadContext) -> Result<(), Error> {
    context.read_any_type_info()?;
    Ok(())
}

/// Resolve compatible Struct metadata for a homogeneous group (collection/map/array/field).
///
/// Returns `Ok(None)` on L0 local hash hit, L2 isomorphic promotion, or non-evolving wire struct,
/// so the caller invokes `T::read_data` directly with zero `Rc::clone`.
#[doc(hidden)]
#[inline(always)]
pub fn read_compatible_group_type_info<T: StructSerializer>(
    context: &mut ReadContext,
) -> Result<Option<Rc<TypeInfo>>, Error> {
    context.read_compatible_struct_meta_for::<T>()
}

/// Read a compatible struct value using L0/L1/L2 decoupled metadata resolution.
#[doc(hidden)]
#[inline(always)]
pub fn read_compatible_struct<T: StructSerializer>(
    context: &mut ReadContext,
) -> Result<T::Target, Error> {
    match context.read_compatible_struct_meta_for::<T>()? {
        None => T::read_data(context),
        Some(type_info) => T::read_compatible(context, &type_info),
    }
}

/// Read a compatible struct value using a pre-read wire `TypeInfo` (from homogeneous groups or tuples).
#[doc(hidden)]
#[inline(always)]
pub fn read_compatible_with_type_info<T: StructSerializer>(
    context: &mut ReadContext,
    type_info: &Rc<TypeInfo>,
) -> Result<T::Target, Error> {
    if type_info.get_harness().target_type_id() == Some(T::metadata_target_type_id()) {
        if type_info.has_exact_local_schema() {
            return T::read_data(context);
        }
        return T::read_compatible(context, type_info);
    }
    match context.adapt_struct_meta_for::<T>(type_info)? {
        None => T::read_data(context),
        Some(adapted) => T::read_compatible(context, &adapted),
    }
}

#[inline(always)]
pub fn read_type_info_fast<T: StructSerializer>(context: &mut ReadContext) -> Result<(), Error> {
    if context.is_compatible() {
        let _ = context.read_compatible_struct_meta_for::<T>()?;
        return Ok(());
    }
    context.read_non_compatible_struct_type_info_for::<T>()
}

#[doc(hidden)]
#[cold]
#[inline(never)]
pub fn invalid_ref_flag(ref_flag: i8) -> Error {
    Error::invalid_ref(format!("Unknown ref flag, value:{ref_flag}"))
}

pub type BeforeWriteFieldFunc =
    fn(struct_name: &str, field_name: &str, field_value: &dyn Any, context: &mut WriteContext);
pub type AfterWriteFieldFunc =
    fn(struct_name: &str, field_name: &str, field_value: &dyn Any, context: &mut WriteContext);
pub type BeforeReadFieldFunc = fn(struct_name: &str, field_name: &str, context: &mut ReadContext);
pub type AfterReadFieldFunc =
    fn(struct_name: &str, field_name: &str, field_value: &dyn Any, context: &mut ReadContext);

fn default_before_write_field(
    struct_name: &str,
    field_name: &str,
    _field_value: &dyn Any,
    context: &mut WriteContext,
) {
    if ENABLE_FORY_DEBUG_OUTPUT {
        println!(
            "before_write_field:\tstruct={struct_name},\tfield={field_name},\twriter_len={}",
            context.writer.len()
        );
    }
}

fn default_after_write_field(
    struct_name: &str,
    field_name: &str,
    _field_value: &dyn Any,
    context: &mut WriteContext,
) {
    if ENABLE_FORY_DEBUG_OUTPUT {
        println!(
            "after_write_field:\tstruct={struct_name},\tfield={field_name},\twriter_len={}",
            context.writer.len()
        );
    }
}

fn default_before_read_field(struct_name: &str, field_name: &str, context: &mut ReadContext) {
    if ENABLE_FORY_DEBUG_OUTPUT {
        println!(
            "before_read_field:\tstruct={struct_name},\tfield={field_name},\treader_cursor={}",
            context.reader.get_cursor()
        );
    }
}

fn default_after_read_field(
    struct_name: &str,
    field_name: &str,
    _field_value: &dyn Any,
    context: &mut ReadContext,
) {
    if ENABLE_FORY_DEBUG_OUTPUT {
        println!(
            "after_read_field:\tstruct={struct_name},\tfield={field_name},\treader_cursor={}",
            context.reader.get_cursor()
        );
    }
}

static mut BEFORE_WRITE_FIELD_FUNC: BeforeWriteFieldFunc = default_before_write_field;
static mut AFTER_WRITE_FIELD_FUNC: AfterWriteFieldFunc = default_after_write_field;
static mut BEFORE_READ_FIELD_FUNC: BeforeReadFieldFunc = default_before_read_field;
static mut AFTER_READ_FIELD_FUNC: AfterReadFieldFunc = default_after_read_field;

pub fn set_before_write_field_func(func: BeforeWriteFieldFunc) {
    unsafe { BEFORE_WRITE_FIELD_FUNC = func }
}

pub fn set_after_write_field_func(func: AfterWriteFieldFunc) {
    unsafe { AFTER_WRITE_FIELD_FUNC = func }
}

pub fn set_before_read_field_func(func: BeforeReadFieldFunc) {
    unsafe { BEFORE_READ_FIELD_FUNC = func }
}

pub fn set_after_read_field_func(func: AfterReadFieldFunc) {
    unsafe { AFTER_READ_FIELD_FUNC = func }
}

pub fn reset_struct_debug_hooks() {
    unsafe {
        BEFORE_WRITE_FIELD_FUNC = default_before_write_field;
        AFTER_WRITE_FIELD_FUNC = default_after_write_field;
        BEFORE_READ_FIELD_FUNC = default_before_read_field;
        AFTER_READ_FIELD_FUNC = default_after_read_field;
    }
}

/// Debug method to hook into struct serialization
pub fn struct_before_write_field(
    struct_name: &str,
    field_name: &str,
    field_value: &dyn Any,
    context: &mut WriteContext,
) {
    unsafe { BEFORE_WRITE_FIELD_FUNC(struct_name, field_name, field_value, context) }
}

/// Debug method to hook into struct serialization
pub fn struct_after_write_field(
    struct_name: &str,
    field_name: &str,
    field_value: &dyn Any,
    context: &mut WriteContext,
) {
    unsafe { AFTER_WRITE_FIELD_FUNC(struct_name, field_name, field_value, context) }
}

/// Debug method to hook into struct deserialization
pub fn struct_before_read_field(struct_name: &str, field_name: &str, context: &mut ReadContext) {
    unsafe { BEFORE_READ_FIELD_FUNC(struct_name, field_name, context) }
}

/// Debug method to hook into struct deserialization
pub fn struct_after_read_field(
    struct_name: &str,
    field_name: &str,
    field_value: &dyn Any,
    context: &mut ReadContext,
) {
    unsafe { AFTER_READ_FIELD_FUNC(struct_name, field_name, field_value, context) }
}
