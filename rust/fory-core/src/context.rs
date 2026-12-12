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

use crate::buffer::{Reader, Writer};
use crate::config::Config;
use std::collections::HashMap;
use std::mem;

use crate::error::Error;
use crate::meta::{IdentityKind, MetaString};
use crate::resolver::meta_resolver::{MetaReaderResolver, MetaWriterResolver};
use crate::resolver::meta_string_resolver::{MetaStringReaderResolver, MetaStringWriterResolver};
use crate::resolver::type_resolver::NO_USER_TYPE_ID;
use crate::resolver::{RefReader, RefWriter};
use crate::resolver::{TypeInfo, TypeResolver};
use crate::serializer::enum_::NamedEnumVariantMetaTrait;
use crate::serializer::{Serializer, StructSerializer};
use crate::type_id as types;
use crate::TypeId;
use std::rc::Rc;

/// Thread-local context cache with fast path for single Fory instance.
/// Uses (cached_id, context) for O(1) access when using same Fory instance repeatedly.
/// Falls back to HashMap for multiple Fory instances per thread.
pub struct ContextCache<T> {
    /// Fast path: cached context for the most recently used Fory instance
    cached_id: u64,
    cached_context: Option<Box<T>>,
    /// Slow path: HashMap for other Fory instances
    others: HashMap<u64, Box<T>>,
}

impl<T> ContextCache<T> {
    pub fn new() -> Self {
        ContextCache {
            cached_id: u64::MAX,
            cached_context: None,
            others: HashMap::new(),
        }
    }

    #[inline(always)]
    pub fn get_or_insert(&mut self, id: u64, create: impl FnOnce() -> Box<T>) -> &mut T {
        if self.cached_id == id {
            // Fast path: same Fory instance as last time
            return self.cached_context.as_mut().unwrap();
        }

        // Check if we need to swap with cached
        if self.cached_context.is_some() {
            // Move current cached to others
            let old_id = self.cached_id;
            let old_context = self.cached_context.take().unwrap();
            self.others.insert(old_id, old_context);
        }

        // Get or create context for new id
        let context = self.others.remove(&id).unwrap_or_else(create);
        self.cached_id = id;
        self.cached_context = Some(context);
        self.cached_context.as_mut().unwrap()
    }

    /// Like `get_or_insert`, but the create closure returns a Result.
    /// This allows error handling during context creation without pre-fetching resources.
    #[inline(always)]
    pub fn get_or_insert_result<E>(
        &mut self,
        id: u64,
        create: impl FnOnce() -> Result<Box<T>, E>,
    ) -> Result<&mut T, E> {
        if self.cached_id == id {
            // Fast path: same Fory instance as last time
            return Ok(self.cached_context.as_mut().unwrap());
        }
        self.insert_result(id, create)
    }

    // Keep allocation and map updates out of each inlined root operation.
    #[cold]
    #[inline(never)]
    fn insert_result<E>(
        &mut self,
        id: u64,
        create: impl FnOnce() -> Result<Box<T>, E>,
    ) -> Result<&mut T, E> {
        // Check if we need to swap with cached
        if self.cached_context.is_some() {
            // Move current cached to others
            let old_id = self.cached_id;
            let old_context = self.cached_context.take().unwrap();
            self.others.insert(old_id, old_context);
        }

        // Get or create context for new id
        let context = match self.others.remove(&id) {
            Some(ctx) => ctx,
            None => create()?,
        };
        self.cached_id = id;
        self.cached_context = Some(context);
        Ok(self.cached_context.as_mut().unwrap())
    }
}

impl<T> Default for ContextCache<T> {
    fn default() -> Self {
        Self::new()
    }
}

/// Serialization state container used on a single thread at a time.
/// Sharing the same instance across threads simultaneously causes undefined behavior.
#[allow(clippy::needless_lifetimes)]
pub struct WriteContext<'a> {
    // Replicated environment fields (direct access, no Arc indirection for flags)
    type_resolver: TypeResolver,
    compatible: bool,
    share_meta: bool,
    compress_string: bool,
    xlang: bool,
    check_struct_version: bool,
    track_ref: bool,

    // Context-specific fields
    default_writer: Option<Writer<'a>>,
    pub writer: Writer<'a>,
    meta_resolver: MetaWriterResolver,
    meta_string_resolver: MetaStringWriterResolver,
    pub ref_writer: RefWriter,
}

#[allow(clippy::needless_lifetimes)]
impl<'a> WriteContext<'a> {
    pub fn new(type_resolver: TypeResolver, config: Config) -> WriteContext<'a> {
        WriteContext {
            type_resolver,
            compatible: config.compatible,
            share_meta: config.share_meta,
            compress_string: config.compress_string,
            xlang: config.xlang,
            check_struct_version: config.check_struct_version,
            track_ref: config.track_ref,
            default_writer: None,
            writer: Writer::from_buffer(Self::get_leak_buffer()),
            meta_resolver: MetaWriterResolver::default(),
            meta_string_resolver: MetaStringWriterResolver::default(),
            ref_writer: RefWriter::new(),
        }
    }

    #[inline(always)]
    fn get_leak_buffer() -> &'static mut Vec<u8> {
        Box::leak(Box::new(vec![]))
    }

    #[inline(always)]
    pub fn attach_writer(&mut self, writer: Writer<'a>) {
        let old = mem::replace(&mut self.writer, writer);
        self.default_writer = Some(old);
    }

    #[inline(always)]
    pub fn detach_writer(&mut self) {
        let default = mem::take(&mut self.default_writer);
        self.writer = default.unwrap();
    }

    /// Get type resolver
    #[inline(always)]
    pub fn get_type_resolver(&self) -> &TypeResolver {
        &self.type_resolver
    }

    #[inline(always)]
    pub fn get_provider_type_info(
        &self,
        provider_type_id: &std::any::TypeId,
    ) -> Result<Rc<TypeInfo>, Error> {
        self.type_resolver.get_provider_type_info(provider_type_id)
    }

    #[inline(always)]
    pub fn get_target_type_info(
        &self,
        target_type_id: &std::any::TypeId,
    ) -> Result<Rc<TypeInfo>, Error> {
        self.type_resolver.get_target_type_info(target_type_id)
    }

    /// Check if compatible mode is enabled
    #[inline(always)]
    pub fn is_compatible(&self) -> bool {
        self.compatible
    }

    /// Check if meta sharing is enabled
    #[inline(always)]
    pub fn is_share_meta(&self) -> bool {
        self.share_meta
    }

    /// Check if string compression is enabled
    #[inline(always)]
    pub fn is_compress_string(&self) -> bool {
        self.compress_string
    }

    /// Check if xlang mode is enabled
    #[inline(always)]
    pub fn is_xlang(&self) -> bool {
        self.xlang
    }

    /// Check if class version checking is enabled
    #[inline(always)]
    pub fn is_check_struct_version(&self) -> bool {
        self.check_struct_version
    }

    /// Check if reference tracking is enabled
    #[inline(always)]
    pub fn is_track_ref(&self) -> bool {
        self.track_ref
    }

    /// Write type meta inline using streaming protocol.
    /// Writes index marker with LSB indicating new type or reference.
    #[inline(always)]
    pub fn write_type_meta(&mut self, type_id: std::any::TypeId) -> Result<(), Error> {
        self.meta_resolver
            .write_type_meta(&mut self.writer, type_id, &self.type_resolver)
    }

    /// Write type meta for a native compatible named enum variant (registered or unregistered).
    #[doc(hidden)]
    #[inline(always)]
    pub fn write_variant_type_meta<V: NamedEnumVariantMetaTrait>(&mut self) -> Result<(), Error> {
        let type_info = self.type_resolver.get_or_init_variant_type_info::<V>()?;
        self.meta_resolver
            .write_resolved_type_meta(&mut self.writer, &type_info)
    }

    /// Write generated struct/enum/union type info without Rust TypeId hash lookups.
    /// Supports both registered and unregistered (UNBOUND) targets via O(1) local slots.
    #[inline(always)]
    pub fn write_struct_type_info<T: StructSerializer>(&mut self) -> Result<(), Error> {
        let type_index = T::type_index();
        let slot = self.type_resolver.get_or_init_local_slot::<T>(type_index)?;
        let type_id = slot.type_info.get_type_id();
        self.writer.write_u8(type_id as u8);
        if type_id == TypeId::COMPATIBLE_STRUCT {
            self.meta_resolver.write_type_meta_by_index(
                &mut self.writer,
                type_index,
                slot.type_info.as_ref(),
            );
            return Ok(());
        }
        match type_id {
            TypeId::TYPED_STRUCT | TypeId::TYPED_ENUM | TypeId::TYPED_EXT | TypeId::TYPED_UNION => {
                self.writer.write_var_u32(slot.type_info.get_user_type_id());
                Ok(())
            }
            TypeId::NAMED_STRUCT | TypeId::NAMED_ENUM | TypeId::NAMED_EXT | TypeId::NAMED_UNION => {
                self.write_named_struct_type_info(type_index)
            }
            // UNBOUND non-compatible STRUCT / ENUM / EXT / UNION carry 1-byte type_id only.
            _ => Ok(()),
        }
    }

    #[cold]
    #[inline(never)]
    fn write_named_struct_type_info(&mut self, type_index: u32) -> Result<(), Error> {
        let share_meta = self.share_meta;
        let slot = self.type_resolver.local_slot_ref(type_index);
        if share_meta {
            self.meta_resolver.write_type_meta_by_index(
                &mut self.writer,
                type_index,
                slot.type_info.as_ref(),
            );
        } else {
            let namespace = slot.type_info.get_namespace();
            let type_name = slot.type_info.get_type_name();
            self.write_meta_string_bytes(namespace)?;
            self.write_meta_string_bytes(type_name)?;
        }
        Ok(())
    }

    /// Write custom EXT serializer type info (registered or UNBOUND).
    #[doc(hidden)]
    #[inline(always)]
    pub fn write_ext_type_info<S: Serializer>(&mut self) -> Result<(), Error> {
        if let Some(type_info) = self
            .type_resolver
            .get_registered_provider_type_info(&std::any::TypeId::of::<S>())
            .cloned()
        {
            self.write_resolved_type_info(type_info.get_type_id() as u32, type_info)?;
            return Ok(());
        }
        self.writer.write_u8(TypeId::EXT as u8);
        Ok(())
    }

    pub fn write_provider_type_info(
        &mut self,
        wire_type_id: u32,
        provider_type_id: std::any::TypeId,
    ) -> Result<Rc<TypeInfo>, Error> {
        let type_info = self
            .type_resolver
            .get_provider_type_info(&provider_type_id)?;
        self.write_resolved_type_info(wire_type_id, type_info)
    }

    pub fn write_target_type_info(
        &mut self,
        wire_type_id: u32,
        target_type_id: std::any::TypeId,
    ) -> Result<Rc<TypeInfo>, Error> {
        let type_info = self.type_resolver.get_target_type_info(&target_type_id)?;
        self.write_resolved_type_info(wire_type_id, type_info)
    }

    #[doc(hidden)]
    #[inline(always)]
    pub fn write_resolved_type_info(
        &mut self,
        wire_type_id: u32,
        type_info: Rc<TypeInfo>,
    ) -> Result<Rc<TypeInfo>, Error> {
        if types::is_internal_type(wire_type_id) {
            self.writer.write_u8(wire_type_id as u8);
            return Ok(type_info);
        }
        let wire_type_id = type_info.get_type_id();
        let namespace = type_info.get_namespace();
        let type_name = type_info.get_type_name();
        self.writer.write_u8(wire_type_id as u8);
        // should be compiled to jump table generation
        match wire_type_id {
            TypeId::TYPED_ENUM | TypeId::TYPED_STRUCT | TypeId::TYPED_EXT | TypeId::TYPED_UNION => {
                let user_type_id = type_info.get_user_type_id();
                self.writer.write_var_u32(user_type_id);
            }
            TypeId::COMPATIBLE_STRUCT => {
                self.meta_resolver
                    .write_resolved_type_meta(&mut self.writer, &type_info)?;
            }
            TypeId::NAMED_ENUM | TypeId::NAMED_EXT | TypeId::NAMED_STRUCT | TypeId::NAMED_UNION => {
                if self.is_share_meta() {
                    self.meta_resolver
                        .write_resolved_type_meta(&mut self.writer, &type_info)?;
                } else {
                    self.write_meta_string_bytes(namespace)?;
                    self.write_meta_string_bytes(type_name)?;
                }
            }
            _ => {
                // UNBOUND ENUM / STRUCT / EXT / UNION or internal types write type_id only.
            }
        }
        Ok(type_info)
    }

    #[inline(always)]
    pub fn write_meta_string_bytes(&mut self, ms: Rc<MetaString>) -> Result<(), Error> {
        self.meta_string_resolver
            .write_meta_string_bytes(&mut self.writer, ms)
    }

    #[inline(always)]
    pub fn reset(&mut self) {
        self.meta_resolver.reset();
        self.meta_string_resolver.reset();
        self.ref_writer.reset();
    }
}

#[allow(clippy::needless_lifetimes)]
impl<'a> Drop for WriteContext<'a> {
    fn drop(&mut self) {
        unsafe {
            drop(Box::from_raw(self.writer.bf));
        }
    }
}

/// Deserialization state container used on a single thread at a time.
/// Sharing the same instance across threads simultaneously causes undefined behavior.
pub struct ReadContext<'a> {
    // Replicated environment fields (direct access, no Arc indirection for flags)
    type_resolver: TypeResolver,
    config: Config,
    compatible: bool,
    share_meta: bool,
    xlang: bool,
    max_dyn_depth: u32,
    check_struct_version: bool,
    check_string_read: bool,
    pub(crate) remaining_graph_memory_bytes: usize,
    pub(crate) remaining_unbacked_container_items: usize,

    // Context-specific fields
    pub reader: Reader<'a>,
    pub meta_resolver: MetaReaderResolver,
    meta_string_resolver: MetaStringReaderResolver,
    pub ref_reader: RefReader,
    current_depth: u32,
}

impl<'a> ReadContext<'a> {
    pub fn new(type_resolver: TypeResolver, config: Config) -> ReadContext<'a> {
        ReadContext {
            type_resolver,
            config: config.clone(),
            compatible: config.compatible,
            share_meta: config.share_meta,
            xlang: config.xlang,
            max_dyn_depth: config.max_dyn_depth,
            check_struct_version: config.check_struct_version,
            check_string_read: config.check_string_read,
            remaining_graph_memory_bytes: 0,
            remaining_unbacked_container_items: 0,
            reader: Reader::default(),
            meta_resolver: MetaReaderResolver::default(),
            meta_string_resolver: MetaStringReaderResolver::default(),
            ref_reader: RefReader::new(),
            current_depth: 0,
        }
    }

    /// Get type resolver
    #[inline(always)]
    pub fn get_type_resolver(&self) -> &TypeResolver {
        &self.type_resolver
    }

    /// Check if compatible mode is enabled
    #[inline(always)]
    pub fn is_compatible(&self) -> bool {
        self.compatible
    }

    /// Check if meta sharing is enabled
    #[inline(always)]
    pub fn is_share_meta(&self) -> bool {
        self.share_meta
    }

    /// Check if xlang mode is enabled
    #[inline(always)]
    pub fn is_xlang(&self) -> bool {
        self.xlang
    }

    /// Check if class version checking is enabled
    #[inline(always)]
    pub fn is_check_struct_version(&self) -> bool {
        self.check_struct_version
    }

    /// Check if UTF-8 string payload validation is enabled.
    #[inline(always)]
    pub fn is_check_string_read(&self) -> bool {
        self.check_string_read
    }

    /// Get maximum dynamic depth
    #[inline(always)]
    pub fn max_dyn_depth(&self) -> u32 {
        self.max_dyn_depth
    }

    #[inline(always)]
    pub fn attach_reader(&mut self, reader: Reader<'a>) {
        self.reader = reader;
    }

    #[inline(always)]
    #[doc(hidden)]
    pub fn reserve_graph_memory(&mut self, bytes: usize) -> Result<(), Error> {
        let remaining = self.remaining_graph_memory_bytes;
        if bytes > remaining {
            return Err(graph_memory_exceeded(
                bytes,
                remaining,
                self.config.max_graph_memory_bytes,
            ));
        }
        self.remaining_graph_memory_bytes = remaining - bytes;
        Ok(())
    }

    #[inline(always)]
    #[doc(hidden)]
    pub fn remaining_unbacked_container_items(&self) -> usize {
        self.remaining_unbacked_container_items
    }

    #[inline(always)]
    #[doc(hidden)]
    pub fn reserve_unbacked_container_items(&mut self, items: usize) -> Result<(), Error> {
        let remaining = self.remaining_unbacked_container_items;
        if items > remaining {
            return Err(unbacked_container_items_exceeded(items, remaining));
        }
        self.remaining_unbacked_container_items = remaining - items;
        Ok(())
    }

    #[inline(always)]
    pub fn detach_reader(&mut self) -> Reader<'_> {
        mem::take(&mut self.reader)
    }

    #[inline(always)]
    pub fn get_type_info_by_index(&self, type_index: usize) -> Result<&Rc<TypeInfo>, Error> {
        self.meta_resolver.get(type_index).ok_or_else(|| {
            Error::type_error(format!("TypeInfo not found for type index: {}", type_index))
        })
    }

    #[inline(always)]
    pub fn get_meta(&self, type_index: usize) -> Result<&Rc<TypeInfo>, Error> {
        self.get_type_info_by_index(type_index)
    }

    /// Read type meta inline using streaming protocol.
    /// Returns the TypeInfo for this type.
    #[inline(always)]
    pub fn read_type_meta(&mut self) -> Result<Rc<TypeInfo>, Error> {
        self.meta_resolver
            .read_type_meta(&mut self.reader, &self.type_resolver, &self.config)
    }

    #[inline(always)]
    fn read_type_meta_for(&mut self, expected: &Rc<TypeInfo>) -> Result<Rc<TypeInfo>, Error> {
        self.meta_resolver.read_type_meta_for(
            &mut self.reader,
            &self.type_resolver,
            &self.config,
            expected,
        )
    }

    #[inline(always)]
    fn read_struct_type_meta_for(
        &mut self,
        expected: &Rc<TypeInfo>,
    ) -> Result<Rc<TypeInfo>, Error> {
        self.meta_resolver.read_struct_type_meta_for(
            &mut self.reader,
            &self.type_resolver,
            &self.config,
            expected,
        )
    }

    pub fn read_any_type_info(&mut self) -> Result<Rc<TypeInfo>, Error> {
        self.read_any_type_info_with_expected(None, false)
    }

    #[inline(always)]
    pub(crate) fn read_type_info_for(
        &mut self,
        expected_target: std::any::TypeId,
    ) -> Result<Rc<TypeInfo>, Error> {
        let expected = self.type_resolver.get_target_type_info(&expected_target)?;
        self.read_any_type_info_with_expected(Some(&expected), false)
    }

    #[inline(always)]
    pub(crate) fn read_struct_type_info_for(
        &mut self,
        expected_target: std::any::TypeId,
    ) -> Result<Rc<TypeInfo>, Error> {
        let expected = self.type_resolver.get_target_type_info(&expected_target)?;
        self.read_any_type_info_with_expected(Some(&expected), true)
    }

    /// Read compatible struct type metadata for concrete target `T` using its O(1) local slot.
    ///
    /// Returns `Ok(None)` when `T::read_data` can be invoked directly (L0 local hash hit, L2
    /// isomorphic promotion, or non-evolving `STRUCT` / `TYPED_STRUCT` / `NAMED_STRUCT` wire frame).
    /// Returns `Ok(Some(adapted))` when evolved field remapping via `T::read_compatible` is needed.
    #[inline(always)]
    pub(crate) fn read_compatible_struct_meta_for<T: StructSerializer>(
        &mut self,
    ) -> Result<Option<Rc<TypeInfo>>, Error> {
        let type_index = T::type_index();
        let _ = self.type_resolver.get_or_init_local_slot::<T>(type_index)?;
        let wire_type_id = self.reader.read_u8()? as u32;
        if wire_type_id == types::COMPATIBLE_STRUCT {
            return self.meta_resolver.read_struct_meta_for_slot(
                &mut self.reader,
                &mut self.type_resolver,
                &self.config,
                type_index,
            );
        }
        self.read_non_compatible_struct_after_type_id::<T>(type_index, wire_type_id)?;
        Ok(None)
    }

    /// Adapt an already-read raw wire `TypeInfo` (for example from a tuple reading a homogeneous
    /// list) to concrete target `T`, using `T`'s L2 local-slot cache.
    #[inline(never)]
    pub(crate) fn adapt_struct_meta_for<T: StructSerializer>(
        &mut self,
        wire_info: &Rc<TypeInfo>,
    ) -> Result<Option<Rc<TypeInfo>>, Error> {
        let type_index = T::type_index();
        let _ = self.type_resolver.get_or_init_local_slot::<T>(type_index)?;
        self.meta_resolver.adapt_struct_meta_for_slot(
            wire_info,
            &mut self.type_resolver,
            &self.config,
            type_index,
        )
    }

    /// Read non-compatible struct type info for concrete target `T` (registered or unregistered).
    #[inline(always)]
    pub(crate) fn read_non_compatible_struct_type_info_for<T: StructSerializer>(
        &mut self,
    ) -> Result<(), Error> {
        let type_index = T::type_index();
        let _ = self.type_resolver.get_or_init_local_slot::<T>(type_index)?;
        let wire_type_id = self.reader.read_u8()? as u32;
        self.read_non_compatible_struct_after_type_id::<T>(type_index, wire_type_id)
    }

    #[inline(always)]
    fn read_non_compatible_struct_after_type_id<T: StructSerializer>(
        &mut self,
        type_index: u32,
        wire_type_id: u32,
    ) -> Result<(), Error> {
        match wire_type_id {
            types::STRUCT => Ok(()),
            types::TYPED_STRUCT => {
                let remote_user_type_id = self.reader.read_var_u32()?;
                let local_user_type_id = self
                    .type_resolver
                    .local_slot_ref(type_index)
                    .type_info
                    .get_user_type_id();
                if local_user_type_id != NO_USER_TYPE_ID
                    && remote_user_type_id == local_user_type_id
                {
                    return Ok(());
                }
                let local = self
                    .type_resolver
                    .local_slot_ref(type_index)
                    .type_info
                    .clone();
                self.validate_typed_wire_identity(
                    remote_user_type_id,
                    T::metadata_target_type_id(),
                    Some(&local),
                    types::TYPED_STRUCT,
                )
            }
            types::NAMED_STRUCT => {
                let local = self
                    .type_resolver
                    .local_slot_ref(type_index)
                    .type_info
                    .clone();
                self.read_and_validate_named_wire_identity(
                    T::metadata_target_type_id(),
                    Some(&local),
                    types::NAMED_STRUCT,
                )
            }
            _ => Err(Error::type_mismatch(
                self.type_resolver
                    .local_slot_ref(type_index)
                    .type_info
                    .get_type_id() as u32,
                wire_type_id,
            )),
        }
    }

    /// Read enum or xlang-union type info for concrete target `T` (registered or unregistered).
    #[inline(always)]
    pub(crate) fn read_enum_type_info_for<T: StructSerializer>(&mut self) -> Result<(), Error> {
        let type_index = T::type_index();
        let _ = self.type_resolver.get_or_init_local_slot::<T>(type_index)?;
        let wire_type_id = self.reader.read_u8()? as u32;
        let is_xlang_union = self.is_xlang() && T::static_type_id() == TypeId::UNION;
        let (unbound_id, typed_id, named_id) = if is_xlang_union {
            (types::UNION, types::TYPED_UNION, types::NAMED_UNION)
        } else {
            (types::ENUM, types::TYPED_ENUM, types::NAMED_ENUM)
        };
        if wire_type_id == unbound_id {
            return Ok(());
        }
        if wire_type_id == typed_id {
            let remote_user_type_id = self.reader.read_var_u32()?;
            let local_user_type_id = self
                .type_resolver
                .local_slot_ref(type_index)
                .type_info
                .get_user_type_id();
            if local_user_type_id != NO_USER_TYPE_ID && remote_user_type_id == local_user_type_id {
                return Ok(());
            }
            let local = self
                .type_resolver
                .local_slot_ref(type_index)
                .type_info
                .clone();
            return self.validate_typed_wire_identity(
                remote_user_type_id,
                T::metadata_target_type_id(),
                Some(&local),
                typed_id,
            );
        }
        if wire_type_id == named_id {
            let local = self
                .type_resolver
                .local_slot_ref(type_index)
                .type_info
                .clone();
            return self.read_and_validate_named_wire_identity(
                T::metadata_target_type_id(),
                Some(&local),
                named_id,
            );
        }
        Err(Error::type_mismatch(
            self.type_resolver
                .local_slot_ref(type_index)
                .type_info
                .get_type_id() as u32,
            wire_type_id,
        ))
    }

    /// Read custom EXT serializer type info for `S` (registered or unregistered).
    #[inline(always)]
    pub(crate) fn read_ext_type_info_for<S: Serializer>(&mut self) -> Result<(), Error> {
        let wire_type_id = self.reader.read_u8()? as u32;
        match wire_type_id {
            types::EXT => Ok(()),
            types::TYPED_EXT => {
                let remote_user_type_id = self.reader.read_var_u32()?;
                let local = self
                    .type_resolver
                    .get_registered_provider_type_info(&std::any::TypeId::of::<S>())
                    .cloned();
                if let Some(ref local_info) = local {
                    let local_uid = local_info.get_user_type_id();
                    if local_uid != NO_USER_TYPE_ID && local_uid == remote_user_type_id {
                        return Ok(());
                    }
                }
                self.validate_typed_wire_identity(
                    remote_user_type_id,
                    S::metadata_target_type_id(),
                    local.as_ref(),
                    types::TYPED_EXT,
                )
            }
            types::NAMED_EXT => {
                let local = self
                    .type_resolver
                    .get_registered_provider_type_info(&std::any::TypeId::of::<S>())
                    .cloned();
                self.read_and_validate_named_wire_identity(
                    S::metadata_target_type_id(),
                    local.as_ref(),
                    types::NAMED_EXT,
                )
            }
            _ => Err(Error::type_mismatch(types::EXT, wire_type_id)),
        }
    }

    #[inline(never)]
    fn validate_typed_wire_identity(
        &self,
        remote_user_type_id: u32,
        expected_target: std::any::TypeId,
        local: Option<&Rc<TypeInfo>>,
        expected_wire_id: u32,
    ) -> Result<(), Error> {
        if let Some(local_info) = local {
            let local_user_type_id = local_info.get_user_type_id();
            if local_user_type_id != NO_USER_TYPE_ID && remote_user_type_id != local_user_type_id {
                return Err(Error::type_error(format!(
                    "User type id mismatch: local {} vs remote {}",
                    local_user_type_id, remote_user_type_id
                )));
            }
        }
        if let Some(resolved) = self
            .type_resolver
            .get_user_type_info_by_id(remote_user_type_id)
        {
            let resolved_target = resolved.get_harness().target_type_id();
            if resolved_target != Some(expected_target) {
                return Err(Error::type_error(
                    "resolved TypeInfo target does not match declared target",
                ));
            }
            let resolved_tid = resolved.get_type_id() as u32;
            let same_category = match expected_wire_id {
                types::TYPED_STRUCT => types::is_struct_type_id(resolved_tid),
                types::TYPED_ENUM => {
                    matches!(
                        resolved_tid,
                        types::ENUM | types::TYPED_ENUM | types::NAMED_ENUM
                    )
                }
                types::TYPED_UNION => matches!(
                    resolved_tid,
                    types::UNION | types::TYPED_UNION | types::NAMED_UNION
                ),
                types::TYPED_EXT => types::is_ext_type_id(resolved_tid),
                _ => resolved_tid == expected_wire_id,
            };
            if !same_category {
                return Err(Error::type_mismatch(expected_wire_id, resolved_tid));
            }
            return Ok(());
        }
        let local_registered =
            local.is_some_and(|info| info.identity_kind() != IdentityKind::Unbound);
        if !local_registered {
            // Mixed mode: writer registered by ID, local reader is unregistered.
            return Ok(());
        }
        Err(Error::type_error(format!(
            "User type id mismatch: remote {} does not match local registration",
            remote_user_type_id
        )))
    }

    #[inline(never)]
    fn read_and_validate_named_wire_identity(
        &mut self,
        expected_target: std::any::TypeId,
        local: Option<&Rc<TypeInfo>>,
        expected_named_id: u32,
    ) -> Result<(), Error> {
        let local_registered =
            local.is_some_and(|info| info.identity_kind() != IdentityKind::Unbound);
        if self.is_share_meta() {
            let wire_info = match local {
                Some(local_info) if local_info.identity_kind() == IdentityKind::ByName => {
                    self.read_type_meta_for(local_info)?
                }
                _ => self.read_type_meta()?,
            };
            let wire_meta_id = wire_info.get_type_meta_ref().get_type_id();
            let category_ok = if expected_named_id == types::NAMED_STRUCT {
                types::is_struct_type_id(wire_meta_id)
            } else {
                wire_meta_id == expected_named_id
            };
            if !category_ok {
                return Err(Error::type_mismatch(expected_named_id, wire_meta_id));
            }
            match wire_info.get_harness().target_type_id() {
                Some(resolved) if resolved == expected_target => Ok(()),
                Some(_) => Err(Error::type_error(
                    "resolved TypeInfo target does not match declared target",
                )),
                None if !local_registered => Ok(()),
                None => Err(Error::type_error(
                    "resolved TypeInfo target does not match declared target",
                )),
            }
        } else {
            let namespace = self.read_meta_string()?.to_owned();
            let type_name = self.read_meta_string()?.to_owned();
            let rc_namespace = Rc::from(namespace.clone());
            let rc_type_name = Rc::from(type_name.clone());
            let resolved = self
                .type_resolver
                .get_type_info_by_meta_string_name(rc_namespace, rc_type_name)
                .or_else(|| {
                    self.type_resolver.get_type_info_by_name(
                        namespace.original.as_str(),
                        type_name.original.as_str(),
                    )
                });
            match resolved {
                Some(resolved_info) => {
                    if resolved_info.get_harness().target_type_id() != Some(expected_target) {
                        return Err(Error::type_error(
                            "resolved TypeInfo target does not match declared target",
                        ));
                    }
                    let resolved_tid = resolved_info.get_type_id() as u32;
                    let category_ok = if expected_named_id == types::NAMED_STRUCT {
                        types::is_struct_type_id(resolved_tid)
                    } else {
                        resolved_tid == expected_named_id
                    };
                    if !category_ok {
                        return Err(Error::type_mismatch(expected_named_id, resolved_tid));
                    }
                    Ok(())
                }
                None if !local_registered => Ok(()),
                None => Err(Error::type_error(format!(
                    "Name harness not found: namespace='{}', type='{}'",
                    namespace.original, type_name.original
                ))),
            }
        }
    }

    /// Look up registered or lazy UNBOUND metadata for a native compatible named enum variant.
    #[doc(hidden)]
    #[inline(always)]
    pub fn get_or_init_variant_type_info<V: NamedEnumVariantMetaTrait>(
        &mut self,
    ) -> Result<Rc<TypeInfo>, Error> {
        self.type_resolver.get_or_init_variant_type_info::<V>()
    }

    fn read_any_type_info_with_expected(
        &mut self,
        expected: Option<&Rc<TypeInfo>>,
        allow_structural_stub: bool,
    ) -> Result<Rc<TypeInfo>, Error> {
        let fory_type_id = self.reader.read_u8()? as u32;
        // should be compiled to jump table generation
        let type_info = match fory_type_id {
            types::TYPED_ENUM | types::TYPED_STRUCT | types::TYPED_EXT | types::TYPED_UNION => {
                let user_type_id = self.reader.read_var_u32()?;
                self.type_resolver
                    .get_user_type_info_by_id(user_type_id)
                    .ok_or_else(|| Error::type_error("ID harness not found"))?
            }
            types::COMPATIBLE_STRUCT => {
                // Read type meta inline using streaming protocol
                return match expected {
                    Some(expected) if allow_structural_stub => {
                        self.read_struct_type_meta_for(expected)
                    }
                    Some(expected) => self.read_type_meta_for(expected),
                    None => self.read_type_meta(),
                };
            }
            types::NAMED_ENUM | types::NAMED_EXT | types::NAMED_STRUCT | types::NAMED_UNION => {
                if self.is_share_meta() {
                    // Read type meta inline using streaming protocol
                    return match expected {
                        Some(expected) if allow_structural_stub => {
                            self.read_struct_type_meta_for(expected)
                        }
                        Some(expected) => self.read_type_meta_for(expected),
                        None => self.read_type_meta(),
                    };
                } else {
                    self.read_named_type_info()?
                }
            }
            types::ENUM | types::STRUCT | types::EXT | types::UNION => {
                return Err(Error::type_error(
                    "unregistered UNBOUND type cannot be deserialized dynamically without a declared target",
                ));
            }
            _ => self
                .type_resolver
                .get_type_info_by_id(fory_type_id)
                .ok_or_else(|| Error::type_error("ID harness not found"))?,
        };
        if let Some(expected) = expected {
            let expected_target = expected
                .get_harness()
                .target_type_id()
                .ok_or_else(|| Error::type_error("expected TypeInfo has no concrete target"))?;
            let resolved_target = type_info.get_harness().target_type_id();
            if resolved_target != Some(expected_target)
                && !(allow_structural_stub && resolved_target.is_none())
            {
                return Err(Error::type_error(
                    "resolved TypeInfo target does not match declared target",
                ));
            }
        }
        Ok(type_info)
    }

    // Name decoding and resolver fallback allocate; keep them out of the common ID and compatible
    // dispatch body without marking successful named dispatch as cold.
    #[inline(never)]
    fn read_named_type_info(&mut self) -> Result<Rc<TypeInfo>, Error> {
        let namespace = self.read_meta_string()?.to_owned();
        let type_name = self.read_meta_string()?.to_owned();
        let rc_namespace = Rc::from(namespace.clone());
        let rc_type_name = Rc::from(type_name.clone());
        self.type_resolver
            .get_type_info_by_meta_string_name(rc_namespace, rc_type_name)
            .or_else(|| {
                self.type_resolver
                    .get_type_info_by_name(namespace.original.as_str(), type_name.original.as_str())
            })
            .ok_or_else(|| {
                Error::type_error(format!(
                    "Name harness not found: namespace='{}', type='{}'",
                    namespace.original, type_name.original
                ))
            })
    }

    #[inline(always)]
    pub fn get_provider_type_info(
        &self,
        provider_type_id: &std::any::TypeId,
    ) -> Result<Rc<TypeInfo>, Error> {
        self.type_resolver.get_provider_type_info(provider_type_id)
    }

    #[inline(always)]
    pub fn get_target_type_info(
        &self,
        target_type_id: &std::any::TypeId,
    ) -> Result<Rc<TypeInfo>, Error> {
        self.type_resolver.get_target_type_info(target_type_id)
    }

    #[inline(always)]
    pub fn read_meta_string(&mut self) -> Result<&MetaString, Error> {
        self.meta_string_resolver.read_meta_string(&mut self.reader)
    }

    #[inline(always)]
    pub fn inc_depth(&mut self) -> Result<(), Error> {
        self.current_depth += 1;
        if self.current_depth > self.max_dyn_depth() {
            return Err(Error::depth_exceed(format!(
                "Maximum dynamic object nesting depth ({}) exceeded. Current depth: {}. \
                    This may indicate a circular reference or overly deep object graph. \
                    Consider increasing max_dyn_depth if this is expected.",
                self.max_dyn_depth(),
                self.current_depth
            )));
        }
        Ok(())
    }

    #[inline(always)]
    pub fn dec_depth(&mut self) {
        // Nested readers decrement only after their child completed successfully. An error keeps
        // the failed path's depth until the root reset owns all read-side cleanup.
        self.current_depth = self.current_depth.saturating_sub(1);
    }

    #[inline(always)]
    pub fn reset(&mut self) {
        self.meta_resolver.reset();
        self.meta_string_resolver.reset();
        self.ref_reader.reset();
        // Root reset is the only failure-cleanup owner for read depth.
        self.current_depth = 0;
        self.remaining_unbacked_container_items = 0;
    }
}

#[cold]
#[inline(never)]
fn graph_memory_exceeded(bytes: usize, remaining: usize, limit: usize) -> Error {
    Error::invalid_data(format!(
        "estimated graph memory request {} bytes exceeds max_graph_memory_bytes remaining budget {} bytes out of effective limit {} bytes",
        bytes, remaining, limit
    ))
}

#[cold]
#[inline(never)]
fn unbacked_container_items_exceeded(items: usize, remaining: usize) -> Error {
    Error::invalid_data(format!(
        "container read work request {items} items exceeds max_unbacked_container_items remaining budget {remaining} items"
    ))
}
