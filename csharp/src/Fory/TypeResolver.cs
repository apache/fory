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

using System.Collections.Concurrent;
using System.Collections.Immutable;
using System.Reflection;
using System.Runtime.CompilerServices;
using System.Threading;

namespace Apache.Fory;

public sealed class TypeResolver
{
    private static readonly ConcurrentDictionary<Type, Func<TypeResolver, TypeInfo>> GeneratedFactories = new();
    private static readonly MethodInfo CreateTypeInfoFromSerializerTypedMethod =
        typeof(TypeResolver).GetMethod(
            nameof(CreateTypeInfoFromSerializerTyped),
            BindingFlags.NonPublic | BindingFlags.Static)!;
    private static readonly MethodInfo CreateNullableSerializerTypeInfoMethod =
        typeof(TypeResolver).GetMethod(
            nameof(CreateNullableSerializerTypeInfo),
            BindingFlags.NonPublic | BindingFlags.Instance)!;

    // Cache lookup intentionally keys only by ResolverVersion.
    // Keep this entry resolver-independent: do not add TypeResolver references here.
    // ResolverVersion is a deterministic semantic fingerprint only (no resolver identity).
    // This keeps generic cache reuse efficient across equivalent resolver instances,
    // including per-thread resolvers in ThreadSafeFory.
    private sealed class GenericTypeCacheEntry<T>
    {
        public GenericTypeCacheEntry(ulong resolverVersion, TypeInfo typeInfo)
        {
            ResolverVersion = resolverVersion;
            TypeInfo = typeInfo;
        }

        public ulong ResolverVersion { get; }

        public TypeInfo TypeInfo { get; }
    }

    private static class GenericTypeCache<T>
    {
        public static GenericTypeCacheEntry<T>? Entry;
    }
    private static readonly UInt64Map<Type> PrimitiveStringKeyDictionaryCodecs = CreateTypeMap(
        (typeof(string), typeof(StringPrimitiveDictionaryCodec)),
        (typeof(int), typeof(Int32PrimitiveDictionaryCodec)),
        (typeof(long), typeof(Int64PrimitiveDictionaryCodec)),
        (typeof(bool), typeof(BoolPrimitiveDictionaryCodec)),
        (typeof(Half), typeof(Float16PrimitiveDictionaryCodec)),
        (typeof(BFloat16), typeof(BFloat16PrimitiveDictionaryCodec)),
        (typeof(double), typeof(Float64PrimitiveDictionaryCodec)),
        (typeof(float), typeof(Float32PrimitiveDictionaryCodec)),
        (typeof(uint), typeof(UInt32PrimitiveDictionaryCodec)),
        (typeof(ulong), typeof(UInt64PrimitiveDictionaryCodec)),
        (typeof(sbyte), typeof(Int8PrimitiveDictionaryCodec)),
        (typeof(short), typeof(Int16PrimitiveDictionaryCodec)),
        (typeof(ushort), typeof(UInt16PrimitiveDictionaryCodec)));

    private static readonly UInt64Map<Type> PrimitiveSameTypeDictionaryCodecs = CreateTypeMap(
        (typeof(int), typeof(Int32PrimitiveDictionaryCodec)),
        (typeof(long), typeof(Int64PrimitiveDictionaryCodec)),
        (typeof(uint), typeof(UInt32PrimitiveDictionaryCodec)),
        (typeof(ulong), typeof(UInt64PrimitiveDictionaryCodec)));

    private static readonly UInt64Map<Type> PrimitiveListLikeCollectionCodecs = CreateTypeMap(
        (typeof(bool), typeof(BoolPrimitiveDictionaryCodec)),
        (typeof(sbyte), typeof(Int8PrimitiveDictionaryCodec)),
        (typeof(short), typeof(Int16PrimitiveDictionaryCodec)),
        (typeof(int), typeof(Int32PrimitiveDictionaryCodec)),
        (typeof(long), typeof(Int64PrimitiveDictionaryCodec)),
        (typeof(ushort), typeof(UInt16PrimitiveDictionaryCodec)),
        (typeof(uint), typeof(UInt32PrimitiveDictionaryCodec)),
        (typeof(ulong), typeof(UInt64PrimitiveDictionaryCodec)),
        (typeof(Half), typeof(Float16PrimitiveDictionaryCodec)),
        (typeof(BFloat16), typeof(BFloat16PrimitiveDictionaryCodec)),
        (typeof(float), typeof(Float32PrimitiveDictionaryCodec)),
        (typeof(double), typeof(Float64PrimitiveDictionaryCodec)));

    private static readonly UInt64Map<Type> PrimitiveSetCollectionCodecs = CreateTypeMap(
        (typeof(sbyte), typeof(Int8PrimitiveDictionaryCodec)),
        (typeof(short), typeof(Int16PrimitiveDictionaryCodec)),
        (typeof(int), typeof(Int32PrimitiveDictionaryCodec)),
        (typeof(long), typeof(Int64PrimitiveDictionaryCodec)),
        (typeof(ushort), typeof(UInt16PrimitiveDictionaryCodec)),
        (typeof(uint), typeof(UInt32PrimitiveDictionaryCodec)),
        (typeof(ulong), typeof(UInt64PrimitiveDictionaryCodec)),
        (typeof(Half), typeof(Float16PrimitiveDictionaryCodec)),
        (typeof(BFloat16), typeof(BFloat16PrimitiveDictionaryCodec)),
        (typeof(float), typeof(Float32PrimitiveDictionaryCodec)),
        (typeof(double), typeof(Float64PrimitiveDictionaryCodec)));

    private readonly Dictionary<uint, TypeInfo> _byUserTypeId = [];
    private readonly Dictionary<(string NamespaceName, string TypeName), TypeInfo> _byTypeName = [];
    private readonly HashSet<Type> _explicitSerializerTypes = [];
    private readonly UInt64Map<TypeInfo> _typeInfos = new();
    private ulong _versionHash;
    private bool _finalized;
    private bool _frozen;

    private sealed class SkippedUnknownStruct
    {
    }

    private sealed class SkippedUnknownEnum
    {
    }

    private sealed class SkippedUnknownStructSerializer : Serializer<SkippedUnknownStruct>
    {
        public static readonly SkippedUnknownStructSerializer Instance = new();

        public override SkippedUnknownStruct DefaultValue => null!;

        public override void WriteData(WriteContext context, in SkippedUnknownStruct value, bool hasGenerics)
        {
            throw new InvalidOperationException("SkippedUnknownStruct cannot be serialized");
        }

        public override SkippedUnknownStruct ReadData(ReadContext context)
        {
            throw new InvalidOperationException("SkippedUnknownStruct must be skipped via ReadAnyValue/SkipAnyValue");
        }
    }

    private sealed class SkippedUnknownEnumSerializer : Serializer<SkippedUnknownEnum>
    {
        public static readonly SkippedUnknownEnumSerializer Instance = new();

        public override SkippedUnknownEnum DefaultValue => null!;

        public override void WriteData(WriteContext context, in SkippedUnknownEnum value, bool hasGenerics)
        {
            throw new InvalidOperationException("SkippedUnknownEnum cannot be serialized");
        }

        public override SkippedUnknownEnum ReadData(ReadContext context)
        {
            _ = context.Reader.ReadVarUInt32();
            return new SkippedUnknownEnum();
        }
    }

    private static readonly TypeInfo SkipStructBaseTypeInfo =
        TypeInfo.Create(typeof(SkippedUnknownStruct), SkippedUnknownStructSerializer.Instance);
    private static readonly TypeInfo SkipEnumBaseTypeInfo =
        TypeInfo.Create(typeof(SkippedUnknownEnum), SkippedUnknownEnumSerializer.Instance, evolving: false, readDataAlwaysAdvances: true);

    /// <summary>
    /// Registers a generated enum or union serializer factory for a runtime target type.
    /// This method is called by source-generated module initializers.
    /// </summary>
    /// <typeparam name="T">Runtime target type.</typeparam>
    /// <typeparam name="TSerializer">Generated serializer type.</typeparam>
    /// <exception cref="InvalidOperationException">
    /// Thrown when another generated serializer already owns the target type.
    /// </exception>
    public static void RegisterGenerated<T, TSerializer>()
        where TSerializer : Serializer<T>, new()
    {
        RegisterGeneratedFactory(
            typeof(T),
            static _ => TypeInfo.Create(
                typeof(T),
                new TSerializer(),
                evolving: true,
                readDataAlwaysAdvances: true));
    }

    /// <summary>
    /// Registers a generated structural serializer factory for a runtime target type.
    /// This method is called by source-generated module initializers.
    /// </summary>
    /// <typeparam name="T">Runtime target type.</typeparam>
    /// <typeparam name="TSerializer">Generated serializer type.</typeparam>
    /// <param name="evolving">Generated structural schema-evolution setting.</param>
    /// <param name="readDataAlwaysAdvances">Whether every successful generated ReadData call consumes input.</param>
    /// <exception cref="InvalidOperationException">
    /// Thrown when another generated serializer already owns the target type.
    /// </exception>
    public static void RegisterGeneratedStruct<T, TSerializer>(
        bool evolving,
        bool readDataAlwaysAdvances)
        where TSerializer : Serializer<T>, new()
    {
        Func<TypeResolver, TypeInfo> factory = (evolving, readDataAlwaysAdvances) switch
        {
            (true, true) => static _ => TypeInfo.Create(typeof(T), new TSerializer(), true, true),
            (true, false) => static _ => TypeInfo.Create(typeof(T), new TSerializer(), true, false),
            (false, true) => static _ => TypeInfo.Create(typeof(T), new TSerializer(), false, true),
            _ => static _ => TypeInfo.Create(typeof(T), new TSerializer(), false, false),
        };
        RegisterGeneratedFactory(typeof(T), factory);
    }

    private static void RegisterGeneratedFactory(
        Type type,
        Func<TypeResolver, TypeInfo> factory)
    {
        if (!GeneratedFactories.TryAdd(type, factory))
        {
            ThrowDuplicateGeneratedSerializer(type);
        }
    }

    [MethodImpl(MethodImplOptions.NoInlining)]
    private static void ThrowDuplicateGeneratedSerializer(Type type)
    {
        throw new InvalidOperationException(
            $"a generated serializer is already registered for target type {type}");
    }

    private static UInt64Map<Type> CreateTypeMap(params (Type Key, Type Value)[] entries)
    {
        UInt64Map<Type> map = new(entries.Length * 2);
        foreach ((Type key, Type value) in entries)
        {
            map.Set(TypeMapKey.Get(key), value);
        }

        return map;
    }

    public Serializer<T> GetSerializer<T>()
    {
        if (_finalized)
        {
            ulong version = _versionHash;
            GenericTypeCacheEntry<T>? cacheEntry = Volatile.Read(ref GenericTypeCache<T>.Entry);
            if (cacheEntry is not null && cacheEntry.ResolverVersion == version)
            {
                return cacheEntry.TypeInfo.RequireSerializer<T>();
            }
        }

        TypeInfo typeInfo = GetTypeInfo<T>();
        return typeInfo.RequireSerializer<T>();
    }

    public TypeInfo GetTypeInfo(Type type)
    {
        return GetOrCreateTypeInfo(type, null);
    }

    public TypeInfo GetTypeInfo<T>()
    {
        if (_finalized)
        {
            ulong version = _versionHash;
            GenericTypeCacheEntry<T>? cacheEntry = Volatile.Read(ref GenericTypeCache<T>.Entry);
            if (cacheEntry is not null && cacheEntry.ResolverVersion == version)
            {
                return cacheEntry.TypeInfo;
            }
        }

        TypeInfo typeInfo = GetTypeInfo(typeof(T));
        EnsureFinalizedVersion();
        Volatile.Write(
            ref GenericTypeCache<T>.Entry,
            new GenericTypeCacheEntry<T>(_versionHash, typeInfo));
        return typeInfo;
    }

    internal bool IsNoneObject(TypeInfo typeInfo, object? value)
    {
        return typeInfo.IsNullableType && value is null;
    }

    internal static bool NeedToWriteTypeInfoForField(TypeInfo typeInfo)
    {
        return typeInfo.IsDynamicType ||
               typeInfo.UserTypeKind is UserTypeKind.Struct or UserTypeKind.Ext;
    }

    internal static bool NeedToWriteTypeInfoForField(TypeId typeId)
    {
        return typeId is
            TypeId.Struct or
            TypeId.TypedStruct or
            TypeId.NamedStruct or
            TypeId.CompatibleStruct or
            TypeId.Ext or
            TypeId.TypedExt or
            TypeId.NamedExt;
    }

    internal void WriteDataObject(TypeInfo typeInfo, WriteContext context, object? value, bool hasGenerics)
    {
        typeInfo.WriteDataObject(context, value, hasGenerics);
    }

    internal object? ReadDataObject(TypeInfo typeInfo, ReadContext context)
    {
        return typeInfo.ReadDataObject(context);
    }

    internal object? ReadDataObject(TypeInfo typeInfo, ReadContext context, uint refId)
    {
        return typeInfo.ReadReservedRefDataObject(context, refId);
    }

    public void WriteObject(
        TypeInfo typeInfo,
        WriteContext context,
        object? value,
        RefMode refMode,
        bool writeTypeInfo,
        bool hasGenerics)
    {
        typeInfo.WriteObject(context, value, refMode, writeTypeInfo, hasGenerics);
    }

    internal object? ReadObject(TypeInfo typeInfo, ReadContext context, RefMode refMode, bool readTypeInfo)
    {
        return typeInfo.ReadObject(context, refMode, readTypeInfo);
    }

    /// <summary>
    /// Reads one recursively materializing typed child after resolving its reference envelope.
    /// </summary>
    /// <remarks>
    /// This is runtime support for generated serializers. Null and existing-reference edges do not
    /// advance nesting depth because they do not materialize another payload.
    /// </remarks>
    [System.ComponentModel.EditorBrowsable(System.ComponentModel.EditorBrowsableState.Never)]
    public T ReadNested<T>(ReadContext context, RefMode refMode, bool readTypeInfo)
    {
        if (typeof(T).IsValueType)
        {
            return ReadNestedValue(GetSerializer<T>(), context, refMode, readTypeInfo);
        }

        return (T)ReadNested(GetTypeInfo<T>(), context, refMode, readTypeInfo)!;
    }

    private T ReadNestedValue<T>(
        Serializer<T> serializer,
        ReadContext context,
        RefMode refMode,
        bool readTypeInfo)
    {
        if (refMode != RefMode.None)
        {
            RefFlag flag = context.RefReader.ReadRefFlag(context.Reader);
            switch (flag)
            {
                case RefFlag.Null:
                    return serializer.DefaultValue;
                case RefFlag.Ref:
                    return context.RefReader.GetRef<T>(
                        context.RefReader.ReadRefId(context.Reader));
                case RefFlag.RefValue:
                    {
                        uint refId = context.RefReader.ReserveRefId();
                        if (readTypeInfo)
                        {
                            ReadTypeInfo(serializer, context);
                        }

                        context.IncreaseReadDepth();
                        object? value = GetTypeInfo<T>()
                            .ReadReservedRefDataObject(context, refId);
                        context.DecreaseReadDepth();
                        return (T)value!;
                    }
                case RefFlag.NotNullValue:
                    break;
                default:
                    throw new RefException($"invalid ref flag {(sbyte)flag}");
            }
        }

        if (readTypeInfo)
        {
            ReadTypeInfo(serializer, context);
        }

        context.IncreaseReadDepth();
        T result = serializer.ReadData(context);
        context.DecreaseReadDepth();
        return result;
    }

    /// <summary>
    /// Reads one recursively materializing typed child body with no reference or type envelope.
    /// </summary>
    /// <remarks>This is runtime support for generated serializers.</remarks>
    [System.ComponentModel.EditorBrowsable(System.ComponentModel.EditorBrowsableState.Never)]
    public T ReadNestedData<T>(ReadContext context)
    {
        return ReadNestedData(GetSerializer<T>(), context);
    }

    /// <summary>
    /// Reads one recursively materializing typed child body with a resolved serializer.
    /// </summary>
    /// <remarks>This is runtime support for generated serializers.</remarks>
    [System.ComponentModel.EditorBrowsable(System.ComponentModel.EditorBrowsableState.Never)]
    public T ReadNestedData<T>(Serializer<T> serializer, ReadContext context)
    {
        context.IncreaseReadDepth();
        T value = serializer.ReadData(context);
        context.DecreaseReadDepth();
        return value;
    }

    internal object? ReadNested(TypeInfo typeInfo, ReadContext context, RefMode refMode, bool readTypeInfo)
    {
        if (refMode != RefMode.None)
        {
            RefFlag flag = context.RefReader.ReadRefFlag(context.Reader);
            switch (flag)
            {
                case RefFlag.Null:
                    return typeInfo.DefaultObject;
                case RefFlag.Ref:
                    {
                        uint refId = context.RefReader.ReadRefId(context.Reader);
                        object? value = context.RefReader.GetRefValue(refId);
                        if (value is null && typeInfo.IsNullableType)
                        {
                            return null;
                        }

                        if (value is not null && typeInfo.Type.IsInstanceOfType(value))
                        {
                            return value;
                        }

                        throw new RefException($"ref_id {refId} has unexpected runtime type");
                    }
                case RefFlag.RefValue:
                    {
                        uint refId = context.RefReader.ReserveRefId();
                        if (readTypeInfo)
                        {
                            ReadTypeInfo(typeInfo, context);
                        }

                        context.IncreaseReadDepth();
                        object? value = typeInfo.ReadReservedRefDataObject(context, refId);
                        context.DecreaseReadDepth();
                        return value;
                    }
                case RefFlag.NotNullValue:
                    break;
                default:
                    throw new RefException($"invalid ref flag {(sbyte)flag}");
            }
        }

        if (readTypeInfo)
        {
            ReadTypeInfo(typeInfo, context);
        }

        context.IncreaseReadDepth();
        object? result = typeInfo.ReadDataObject(context);
        context.DecreaseReadDepth();
        return result;
    }

    internal void WriteTypeInfo(TypeInfo typeInfo, WriteContext context)
    {
        WriteTypeInfoCore(typeInfo.Type, typeInfo, context);
    }

    internal void ReadTypeInfo(TypeInfo typeInfo, ReadContext context)
    {
        Type? nullableType = Nullable.GetUnderlyingType(typeInfo.Type);
        if (nullableType is not null)
        {
            ReadTypeInfoCore(nullableType, GetTypeInfo(nullableType), context);
            return;
        }

        ReadTypeInfoCore(typeInfo.Type, typeInfo, context);
    }

    internal IReadOnlyList<TypeMetaFieldInfo> TypeMetaFields(TypeInfo typeInfo, bool trackRef)
    {
        Type? nullableType = Nullable.GetUnderlyingType(typeInfo.Type);
        if (nullableType is not null)
        {
            return TypeMetaFields(GetTypeInfo(nullableType), trackRef);
        }

        return typeInfo.TypeMetaFields(trackRef);
    }

    [MethodImpl(MethodImplOptions.AggressiveInlining)]
    internal void Freeze()
    {
        if (!_frozen)
        {
            FreezeSlow();
        }
    }

    [MethodImpl(MethodImplOptions.NoInlining)]
    private void FreezeSlow()
    {
        EnsureFinalizedVersion();
        _frozen = true;
    }

    [MethodImpl(MethodImplOptions.AggressiveInlining)]
    private void ThrowIfFrozen()
    {
        if (_frozen)
        {
            ThrowRegistryFrozen();
        }
    }

    [MethodImpl(MethodImplOptions.NoInlining)]
    private static void ThrowRegistryFrozen()
    {
        throw new InvalidOperationException(
            "Cannot register types or serializers after Fory has been used for serialization or deserialization.");
    }

    private TypeInfo GetOrCreateTypeInfo(Type type, TypeInfo? explicitTypeInfo)
    {
        ulong typeKey = TypeMapKey.Get(type);
        if (_typeInfos.TryGetValue(typeKey, out TypeInfo? existing))
        {
            if (explicitTypeInfo is null || ReferenceEquals(existing, explicitTypeInfo))
            {
                return existing;
            }

            if (existing.IsRegistered)
            {
                throw new InvalidDataException($"cannot override serializer for registered type {type}");
            }
        }

        TypeInfo typeInfo = explicitTypeInfo ?? CreateBindingCore(type);
        if (typeInfo.Type != type)
        {
            throw new InvalidDataException($"serializer type mismatch for {type}, got {typeInfo.Type}");
        }

        if (_typeInfos.TryGetValue(typeKey, out TypeInfo? previous))
        {
            typeInfo = typeInfo.WithRegistrationFrom(previous);
        }

        _typeInfos.Set(typeKey, typeInfo);
        if (explicitTypeInfo is not null)
        {
            _explicitSerializerTypes.Add(type);
            ResetPreFreezeVersion();
        }

        return typeInfo;
    }

    internal TypeInfo RegisterSerializer<T, TSerializer>()
        where TSerializer : Serializer<T>, new()
    {
        ThrowIfFrozen();
        TypeInfo typeInfo = TypeInfo.Create(typeof(T), new TSerializer());
        RegisterSerializer(typeof(T), typeInfo);
        return typeInfo;
    }

    internal void RegisterSerializer(Type type, TypeInfo typeInfo)
    {
        ThrowIfFrozen();
        GetOrCreateTypeInfo(type, typeInfo);
    }

    internal void Register(Type type, uint id, TypeInfo? explicitTypeInfo = null)
    {
        ThrowIfFrozen();
        TypeInfo typeInfo = GetOrCreateTypeInfo(type, explicitTypeInfo).WithTypeIdRegistration(id);
        _typeInfos.Set(TypeMapKey.Get(type), typeInfo);
        _byUserTypeId[id] = typeInfo;
        ResetPreFreezeVersion();
    }

    internal static (string NamespaceName, string TypeName) SplitTypeName(string name)
    {
        ArgumentNullException.ThrowIfNull(name);
        if (name.Length == 0)
        {
            throw new ArgumentException("registration name must not be empty", nameof(name));
        }

        int separator = name.LastIndexOf('.');
        if (separator == name.Length - 1)
        {
            throw new ArgumentException("registration name must end with a non-empty type name", nameof(name));
        }

        return separator < 0
            ? (string.Empty, name)
            : (name[..separator], name[(separator + 1)..]);
    }

    internal static void ValidateSplitTypeName(string namespaceName, string typeName)
    {
        ArgumentNullException.ThrowIfNull(namespaceName);
        ArgumentNullException.ThrowIfNull(typeName);
        if (typeName.Length == 0)
        {
            throw new ArgumentException("typeName must not be empty", nameof(typeName));
        }

        if (typeName.Contains(".", StringComparison.Ordinal))
        {
            throw new ArgumentException("typeName must not contain '.'", nameof(typeName));
        }
    }

    internal void Register(Type type, string namespaceName, string typeName, TypeInfo? explicitTypeInfo = null)
    {
        ThrowIfFrozen();
        ValidateSplitTypeName(namespaceName, typeName);
        TypeInfo typeInfo = GetOrCreateTypeInfo(type, explicitTypeInfo);
        MetaString namespaceMeta = MetaStringEncoder.Namespace.Encode(namespaceName, TypeMetaEncodings.NamespaceMetaStringEncodings);
        MetaString typeNameMeta = MetaStringEncoder.TypeName.Encode(typeName, TypeMetaEncodings.TypeNameMetaStringEncodings);
        typeInfo = typeInfo.WithTypeNameRegistration(namespaceMeta, typeNameMeta);
        _typeInfos.Set(TypeMapKey.Get(type), typeInfo);
        _byTypeName[(namespaceName, typeName)] = typeInfo;
        ResetPreFreezeVersion();
    }

    /// <summary>
    /// Returns a finalized semantic resolver version used by generated/static caches.
    /// The version depends solely on pre-freeze registrations and explicit serializers,
    /// so lazy UNBOUND type discovery never invalidates it.
    /// </summary>
    /// <returns>Resolver version token.</returns>
    public ulong VersionHash()
    {
        EnsureFinalizedVersion();
        return _versionHash;
    }

    private void ResetPreFreezeVersion()
    {
        _finalized = false;
        _versionHash = 0;
    }

    private void EnsureFinalizedVersion()
    {
        if (_finalized)
        {
            return;
        }

        _versionHash = ComputeVersionHash();
        _finalized = true;
    }

    private ulong ComputeVersionHash()
    {
        const ulong offsetBasis = 14695981039346656037UL;
        const ulong prime = 1099511628211UL;

        static ulong MixByte(ulong hash, byte value)
        {
            const ulong p = 1099511628211UL;
            return (hash ^ value) * p;
        }

        static ulong MixBool(ulong hash, bool value)
        {
            return MixByte(hash, value ? (byte)1 : (byte)0);
        }

        static ulong MixUInt32(ulong hash, uint value)
        {
            hash = MixByte(hash, unchecked((byte)(value & 0xFF)));
            hash = MixByte(hash, unchecked((byte)((value >> 8) & 0xFF)));
            hash = MixByte(hash, unchecked((byte)((value >> 16) & 0xFF)));
            hash = MixByte(hash, unchecked((byte)((value >> 24) & 0xFF)));
            return hash;
        }

        static ulong MixUInt64(ulong hash, ulong value)
        {
            hash = MixByte(hash, unchecked((byte)(value & 0xFF)));
            hash = MixByte(hash, unchecked((byte)((value >> 8) & 0xFF)));
            hash = MixByte(hash, unchecked((byte)((value >> 16) & 0xFF)));
            hash = MixByte(hash, unchecked((byte)((value >> 24) & 0xFF)));
            hash = MixByte(hash, unchecked((byte)((value >> 32) & 0xFF)));
            hash = MixByte(hash, unchecked((byte)((value >> 40) & 0xFF)));
            hash = MixByte(hash, unchecked((byte)((value >> 48) & 0xFF)));
            hash = MixByte(hash, unchecked((byte)((value >> 56) & 0xFF)));
            return hash;
        }

        static ulong MixString(ulong hash, string? value)
        {
            if (value is null)
            {
                return MixUInt32(hash, uint.MaxValue);
            }

            hash = MixUInt32(hash, unchecked((uint)value.Length));
            for (int i = 0; i < value.Length; i++)
            {
                char c = value[i];
                hash = MixByte(hash, unchecked((byte)(c & 0xFF)));
                hash = MixByte(hash, unchecked((byte)(c >> 8)));
            }

            return hash;
        }

        static ulong MixFieldType(ulong hash, TypeMetaFieldType fieldType)
        {
            hash = MixUInt32(hash, fieldType.TypeId);
            hash = MixBool(hash, fieldType.Nullable);
            hash = MixBool(hash, fieldType.TrackRef);
            hash = MixUInt32(hash, unchecked((uint)fieldType.Generics.Count));
            for (int i = 0; i < fieldType.Generics.Count; i++)
            {
                hash = MixFieldType(hash, fieldType.Generics[i]);
            }

            return hash;
        }

        ulong hash = offsetBasis;
        hash = MixBool(hash, true);

        // Hash only explicit registrations and custom serializers so lazy UNBOUND type
        // materialization after registration freeze never mutates the semantic version.
        Dictionary<Type, TypeInfo> configured = [];
        foreach (TypeInfo info in _byUserTypeId.Values)
        {
            configured[info.Type] = info;
        }

        foreach (TypeInfo info in _byTypeName.Values)
        {
            configured[info.Type] = info;
        }

        foreach (Type explicitType in _explicitSerializerTypes)
        {
            if (_typeInfos.TryGetValue(TypeMapKey.Get(explicitType), out TypeInfo? info))
            {
                configured[info.Type] = info;
            }
        }

        List<TypeInfo> typeInfos = new(configured.Values);
        typeInfos.Sort(static (left, right) =>
            StringComparer.Ordinal.Compare(
                left.Type.AssemblyQualifiedName ?? left.Type.FullName ?? left.Type.Name,
                right.Type.AssemblyQualifiedName ?? right.Type.FullName ?? right.Type.Name));
        hash = MixUInt32(hash, unchecked((uint)typeInfos.Count));
        foreach (TypeInfo info in typeInfos)
        {
            hash = MixString(hash, info.Type.AssemblyQualifiedName ?? info.Type.FullName ?? info.Type.Name);
            hash = MixString(hash, info.SerializerType.AssemblyQualifiedName ?? info.SerializerType.FullName ?? info.SerializerType.Name);
            hash = MixUInt32(hash, info.BuiltInTypeId.HasValue ? (uint)info.BuiltInTypeId.Value + 1u : 0u);
            hash = MixUInt32(hash, info.UserTypeKind.HasValue ? (uint)info.UserTypeKind.Value + 1u : 0u);
            hash = MixBool(hash, info.IsDynamicType);
            hash = MixBool(hash, info.IsNullableType);
            hash = MixBool(hash, info.IsRefType);
            hash = MixBool(hash, info.Evolving);
            hash = MixBool(hash, info.IsRegistered);
            hash = MixBool(hash, info.RegisterByName);

            if (info.IsRegistered && info.RegisterByName)
            {
                hash = MixString(hash, info.NamespaceName?.Value);
                hash = MixString(hash, info.TypeName?.Value);
            }
            else if (info.IsRegistered)
            {
                hash = MixUInt32(hash, info.UserTypeId ?? 0u);
            }

            if (info.UserTypeKind.HasValue && info.UserTypeKind.Value == UserTypeKind.Struct)
            {
                for (int i = 0; i < 2; i++)
                {
                    bool trackRef = i == 1;
                    hash = MixBool(hash, trackRef);
                    IReadOnlyList<TypeMetaFieldInfo> fields = TypeMetaFields(info, trackRef);
                    hash = MixUInt32(hash, unchecked((uint)fields.Count));
                    for (int fieldIdx = 0; fieldIdx < fields.Count; fieldIdx++)
                    {
                        TypeMetaFieldInfo field = fields[fieldIdx];
                        hash = MixUInt32(hash, field.FieldId >= 0 ? (uint)field.FieldId + 1u : 0u);
                        hash = MixString(hash, field.FieldName);
                        hash = MixFieldType(hash, field.FieldType);
                    }
                }

                if (info.IsRegistered)
                {
                    TypeId wireTypeId = ResolveWireTypeId(
                        info.UserTypeKind.Value,
                        info.IsRegistered,
                        info.RegisterByName,
                        compatible: true,
                        info.Evolving);
                    hash = MixUInt32(hash, (uint)wireTypeId);
                    if (info.HasWireTypeMeta)
                    {
                        hash = MixUInt64(hash, info.GetTypeMetaHeaderHash(trackRef: false));
                        hash = MixUInt64(hash, info.GetTypeMetaHeaderHash(trackRef: true));
                    }
                }
            }
        }

        if (hash == 0)
        {
            hash = prime;
        }

        return hash;
    }

    internal TypeInfo? GetRegisteredTypeInfo(Type type)
    {
        if (_typeInfos.TryGetValue(TypeMapKey.Get(type), out TypeInfo? typeInfo) && typeInfo.IsRegistered)
        {
            return typeInfo;
        }

        return null;
    }

    internal TypeInfo RequireRegisteredTypeInfo(Type type)
    {
        TypeInfo? info = GetRegisteredTypeInfo(type);
        if (info is not null)
        {
            return info;
        }

        throw new TypeNotRegisteredException($"{type} is not registered");
    }

    internal void WriteTypeInfo<T>(Serializer<T> serializer, WriteContext context)
    {
        Type type = typeof(T);
        if (type == typeof(object))
        {
            throw new InvalidDataException("dynamic Any value type info is runtime-only");
        }

        Type? nullableType = Nullable.GetUnderlyingType(type);
        if (nullableType is not null)
        {
            WriteTypeInfoCore(nullableType, GetTypeInfo(nullableType), context);
            return;
        }

        TypeInfo typeInfo = GetTypeInfo<T>();
        WriteTypeInfoCore(type, typeInfo, context);
    }

    private void WriteTypeInfoCore(Type type, TypeInfo typeInfo, WriteContext context)
    {
        if (typeInfo.BuiltInTypeId.HasValue)
        {
            context.Writer.WriteUInt8((byte)typeInfo.BuiltInTypeId.Value);
            return;
        }

        if (!typeInfo.UserTypeKind.HasValue)
        {
            throw new InvalidDataException($"type {type} has runtime-only type info");
        }

        TypeInfo info = typeInfo;
        TypeId wireTypeId = ResolveWireTypeId(
            info.UserTypeKind.Value,
            info.IsRegistered,
            info.RegisterByName,
            context.Compatible,
            info.Evolving);
        context.Writer.WriteUInt8((byte)wireTypeId);
        switch (wireTypeId)
        {
            case TypeId.CompatibleStruct:
                {
                    TypeInfo.TypeMetaCacheEntry typeMeta = info.GetTypeMetaCacheEntry(context.TrackRef);
                    context.WriteTypeMeta(type, typeMeta.EncodedBytes);
                    return;
                }
            case TypeId.NamedEnum:
            case TypeId.NamedStruct:
            case TypeId.NamedExt:
            case TypeId.NamedUnion:
                WriteNamedTypeInfo(type, info, context);
                return;
            case TypeId.TypedEnum:
            case TypeId.TypedStruct:
            case TypeId.TypedExt:
            case TypeId.TypedUnion:
                if (!info.UserTypeId.HasValue)
                {
                    throw new InvalidDataException("missing user type id for id-registered type");
                }

                context.Writer.WriteVarUInt32(info.UserTypeId.Value);
                return;
            default:
                return;
        }
    }

    private void WriteNamedTypeInfo(Type type, TypeInfo typeInfo, WriteContext context)
    {
        if (context.Compatible)
        {
            TypeInfo.TypeMetaCacheEntry typeMeta = typeInfo.GetTypeMetaCacheEntry(context.TrackRef);
            context.WriteTypeMeta(type, typeMeta.EncodedBytes);
            return;
        }

        if (!typeInfo.NamespaceName.HasValue || !typeInfo.TypeName.HasValue)
        {
            throw new InvalidDataException("missing type name metadata for name-registered type");
        }

        WriteMetaString(
            context,
            typeInfo.NamespaceName.Value,
            TypeMetaEncodings.NamespaceMetaStringEncodings,
            MetaStringEncoder.Namespace);
        WriteMetaString(
            context,
            typeInfo.TypeName.Value,
            TypeMetaEncodings.TypeNameMetaStringEncodings,
            MetaStringEncoder.TypeName);
    }

    /// <summary>
    /// Reads and validates type metadata for the specified serializer without reading the value body.
    /// </summary>
    /// <param name="serializer">Serializer that owns the expected type metadata.</param>
    /// <param name="context">Read context.</param>
    public void ReadTypeInfo<T>(Serializer<T> serializer, ReadContext context)
    {
        Type type = typeof(T);
        if (type == typeof(object))
        {
            TypeInfo anyTypeInfo = ReadAnyTypeInfo(context);
            context.SetReadTypeInfo(type, anyTypeInfo);
            return;
        }

        Type? nullableType = Nullable.GetUnderlyingType(type);
        if (nullableType is not null)
        {
            ReadTypeInfoCore(nullableType, GetTypeInfo(nullableType), context);
            return;
        }

        TypeInfo typeInfo = GetTypeInfo<T>();
        ReadTypeInfoCore(type, typeInfo, context);
    }

    private void ReadTypeInfoCore(Type type, TypeInfo typeInfo, ReadContext context)
    {
        uint rawTypeId = context.Reader.ReadUInt8();
        if (!IsKnownTypeId(rawTypeId))
        {
            throw new InvalidDataException($"unknown type id {rawTypeId}");
        }

        TypeId typeId = (TypeId)rawTypeId;
        if (typeInfo.BuiltInTypeId.HasValue)
        {
            if (typeId != typeInfo.BuiltInTypeId.Value)
            {
                throw new TypeMismatchException((uint)typeInfo.BuiltInTypeId.Value, rawTypeId);
            }

            return;
        }

        if (!typeInfo.UserTypeKind.HasValue)
        {
            throw new InvalidDataException($"type {type} has runtime-only type info");
        }

        TypeInfo info = typeInfo;
        UserTypeKind declaredKind = info.UserTypeKind.Value;
        if (context.Compatible &&
            declaredKind == UserTypeKind.Struct &&
            typeId == TypeId.CompatibleStruct)
        {
            ReadTargetCompatibleStructTypeMeta(type, info, context);
            return;
        }

        bool compatible = context.Compatible;
        if (!IsAllowedWireType(typeId, declaredKind, compatible))
        {
            TypeId expected = ResolveWireTypeId(
                declaredKind,
                info.IsRegistered,
                info.RegisterByName,
                compatible,
                info.Evolving);
            throw new TypeMismatchException((uint)expected, rawTypeId);
        }

        switch (typeId)
        {
            case TypeId.NamedEnum:
            case TypeId.NamedStruct:
            case TypeId.NamedExt:
            case TypeId.NamedUnion:
                ReadNamedTypeInfo(info, typeId, declaredKind, compatible, context);
                return;
            case TypeId.TypedEnum:
            case TypeId.TypedStruct:
            case TypeId.TypedExt:
            case TypeId.TypedUnion:
                {
                    uint remoteUserTypeId = context.Reader.ReadVarUInt32();
                    if (info.IsRegistered)
                    {
                        if (info.RegisterByName)
                        {
                            throw new InvalidDataException(
                                "received id-registered type info for name-registered local type");
                        }

                        if (!info.UserTypeId.HasValue)
                        {
                            throw new InvalidDataException("missing user type id for id-registered local type");
                        }

                        if (remoteUserTypeId != info.UserTypeId.Value)
                        {
                            throw new TypeMismatchException(info.UserTypeId.Value, remoteUserTypeId);
                        }
                    }

                    return;
                }
            default:
                // UNBOUND non-evolving wire types (Enum, Struct, Ext, Union) carry no identity bytes.
                return;
        }
    }

    [MethodImpl(MethodImplOptions.AggressiveInlining)]
    private void ReadTargetCompatibleStructTypeMeta(Type type, TypeInfo info, ReadContext context)
    {
        // Operation-local refs carry the checked metadata bound on their first occurrence.
        if (context.TryReadTypeMetaRef(out int index, out CheckedTypeMeta checkedTypeMeta))
        {
            if (checkedTypeMeta.TryGetAdapted(type, out TypeMeta backrefAdapted))
            {
                context.StoreTypeMeta(type, backrefAdapted);
                return;
            }

            TypeMeta resolved = ResolveBackrefCompatibleTypeMeta(checkedTypeMeta, info, context);
            context.StoreTypeMeta(type, resolved);
            return;
        }

        ulong header = context.Reader.ReadUInt64();
        ulong headerHash = header >> TypeMetaConstants.TypeMetaHashShift;
        TypeMeta? localTypeMeta = null;
        if (info.HasWireTypeMeta)
        {
            TypeInfo.TypeMetaCacheEntry local = info.GetTypeMetaCacheEntry(context.TrackRef);
            localTypeMeta = local.TypeMeta;
            // L0 local target hit: single 52-bit hash compare skips body with zero cache lookup/parse.
            if (local.HeaderHash == headerHash)
            {
                TypeMeta.SkipBody(context.Reader, header);
                context.StoreTypeMetaRef(local.CheckedTypeMeta, index);
                context.StoreTypeMeta(type, local.TypeMeta);
                return;
            }
        }

        if (context.TryGetTypeMetaByHash(headerHash, out checkedTypeMeta))
        {
            TypeMeta.SkipBody(context.Reader, header);
            if (checkedTypeMeta.TryGetAdapted(type, out TypeMeta cachedAdapted))
            {
                context.StoreTypeMetaRef(checkedTypeMeta, index);
                context.StoreTypeMeta(type, cachedAdapted);
                return;
            }

            TypeMeta adapted = AdaptCheckedCompatibleTypeMeta(checkedTypeMeta, info, localTypeMeta, context);
            context.StoreTypeMetaRef(checkedTypeMeta, index);
            context.StoreTypeMeta(type, adapted);
            return;
        }

        ReadRemoteCompatibleTypeMeta(type, info, localTypeMeta, context, index);
    }

    [MethodImpl(MethodImplOptions.NoInlining)]
    private TypeMeta ResolveBackrefCompatibleTypeMeta(
        CheckedTypeMeta checkedTypeMeta,
        TypeInfo info,
        ReadContext context)
    {
        if (info.IsRegistered &&
            checkedTypeMeta.Owner is not null &&
            !ReferenceEquals(checkedTypeMeta.Owner.Type, info.Type))
        {
            ThrowTypeMetaOwnerMismatch(info.Type);
        }

        TypeMeta wireMeta = checkedTypeMeta.TypeMeta;
        ValidateRemoteTypeMetaForTarget(wireMeta, info, TypeId.CompatibleStruct);
        TypeMeta? localTypeMeta = null;
        if (info.HasWireTypeMeta)
        {
            TypeInfo.TypeMetaCacheEntry local = info.GetTypeMetaCacheEntry(context.TrackRef);
            if (local.HeaderHash == wireMeta.HeaderHash)
            {
                return local.TypeMeta;
            }

            localTypeMeta = local.TypeMeta;
        }

        // If the backref points at a shared immutable local CheckedTypeMeta from another type
        // (e.g. UNBOUND Point2D followed by Vector2D), check/cache on the per-ReadContext entry.
        if (checkedTypeMeta.IsSharedLocal)
        {
            if (context.TryGetTypeMetaByHash(wireMeta.HeaderHash, out CheckedTypeMeta perContext))
            {
                if (perContext.TryGetAdapted(info.Type, out TypeMeta existing))
                {
                    return existing;
                }

                TypeMeta adaptedExisting = wireMeta.AdaptToLocal(TypeMetaFields(info, context.TrackRef), localTypeMeta);
                context.TryCacheTargetAdaptation(perContext, info.Type, adaptedExisting);
                return adaptedExisting;
            }

            TypeMeta adapted = wireMeta.AdaptToLocal(TypeMetaFields(info, context.TrackRef), localTypeMeta);
            _ = context.StoreRemoteTypeMeta(wireMeta.HeaderHash, wireMeta, owner: null, info.Type, adapted);
            return adapted;
        }

        TypeMeta adaptedBackref = wireMeta.AdaptToLocal(TypeMetaFields(info, context.TrackRef), localTypeMeta);
        context.TryCacheTargetAdaptation(checkedTypeMeta, info.Type, adaptedBackref);
        return adaptedBackref;
    }

    [MethodImpl(MethodImplOptions.NoInlining)]
    private TypeMeta AdaptCheckedCompatibleTypeMeta(
        CheckedTypeMeta checkedTypeMeta,
        TypeInfo info,
        TypeMeta? localTypeMeta,
        ReadContext context)
    {
        if (info.IsRegistered &&
            checkedTypeMeta.Owner is not null &&
            !ReferenceEquals(checkedTypeMeta.Owner.Type, info.Type))
        {
            ThrowTypeMetaOwnerMismatch(info.Type);
        }

        TypeMeta wireMeta = checkedTypeMeta.TypeMeta;
        ValidateRemoteTypeMetaForTarget(wireMeta, info, TypeId.CompatibleStruct);
        TypeMeta adapted = wireMeta.AdaptToLocal(TypeMetaFields(info, context.TrackRef), localTypeMeta);
        context.TryCacheTargetAdaptation(checkedTypeMeta, info.Type, adapted);
        return adapted;
    }

    [MethodImpl(MethodImplOptions.NoInlining)]
    private void ReadRemoteCompatibleTypeMeta(
        Type type,
        TypeInfo info,
        TypeMeta? localTypeMeta,
        ReadContext context,
        int index)
    {
        context.Reader.MoveBack(sizeof(ulong));
        TypeMeta remoteTypeMeta = context.DecodeTypeMeta();
        ValidateRemoteTypeMetaForTarget(remoteTypeMeta, info, TypeId.CompatibleStruct);
        TypeMeta adapted = remoteTypeMeta.AdaptToLocal(TypeMetaFields(info, context.TrackRef), localTypeMeta);
        TypeInfo? owner = ResolveOwnerForRemoteCompatibleTypeMeta(remoteTypeMeta, info, adapted, context);
        CheckedTypeMeta checkedTypeMeta = context.StoreRemoteTypeMeta(
            remoteTypeMeta.HeaderHash,
            remoteTypeMeta,
            owner,
            type,
            adapted);
        context.StoreTypeMetaRef(checkedTypeMeta, index);
        context.StoreTypeMeta(type, adapted);
    }

    private TypeInfo? ResolveOwnerForRemoteCompatibleTypeMeta(
        TypeMeta remoteTypeMeta,
        TypeInfo targetInfo,
        TypeMeta targetAdapted,
        ReadContext context)
    {
        if (remoteTypeMeta.IdentityKind == IdentityKind.Unbound)
        {
            return null;
        }

        if (targetInfo.IsRegistered)
        {
            return targetInfo.WithWireTypeInfo(TypeId.CompatibleStruct, targetAdapted);
        }

        if (TryGetLocalTypeInfo(remoteTypeMeta, out TypeInfo registeredLocal) &&
            registeredLocal.UserTypeKind == UserTypeKind.Struct)
        {
            TypeMeta? regLocalMeta = registeredLocal.HasWireTypeMeta
                ? registeredLocal.GetTypeMetaCacheEntry(context.TrackRef).TypeMeta
                : null;
            TypeMeta regAdapted = remoteTypeMeta.AdaptToLocal(
                TypeMetaFields(registeredLocal, context.TrackRef),
                regLocalMeta);
            return registeredLocal.WithWireTypeInfo(TypeId.CompatibleStruct, regAdapted);
        }

        return null;
    }

    private void ReadNamedTypeInfo(
        TypeInfo typeInfo,
        TypeId wireTypeId,
        UserTypeKind declaredKind,
        bool compatible,
        ReadContext context)
    {
        if (compatible)
        {
            if (context.TryReadTypeMetaRef(out int index, out CheckedTypeMeta checkedTypeMeta))
            {
                ValidateCachedNamedMetaForTarget(checkedTypeMeta, typeInfo, wireTypeId);
                return;
            }

            ulong header = context.Reader.ReadUInt64();
            ulong headerHash = header >> TypeMetaConstants.TypeMetaHashShift;
            if (typeInfo.IsRegistered && typeInfo.RegisterByName)
            {
                TypeInfo.TypeMetaCacheEntry local = typeInfo.GetTypeMetaCacheEntry(context.TrackRef);
                if (local.HeaderHash == headerHash)
                {
                    TypeMeta.SkipBody(context.Reader, header);
                    context.StoreTypeMetaRef(local.CheckedTypeMeta, index);
                    return;
                }
            }

            if (context.TryGetTypeMetaByHash(headerHash, out checkedTypeMeta))
            {
                ValidateCachedNamedMetaForTarget(checkedTypeMeta, typeInfo, wireTypeId);
                TypeMeta.SkipBody(context.Reader, header);
                context.StoreTypeMetaRef(checkedTypeMeta, index);
                return;
            }

            context.Reader.MoveBack(sizeof(ulong));
            TypeMeta remoteTypeMeta = context.DecodeTypeMeta();
            ValidateRemoteTypeMetaForTarget(remoteTypeMeta, typeInfo, wireTypeId);
            TypeInfo? owner = null;
            if (typeInfo.IsRegistered)
            {
                owner = typeInfo.WithWireTypeInfo(wireTypeId, remoteTypeMeta);
            }
            else if (TryGetLocalTypeInfo(remoteTypeMeta, out TypeInfo regLocal) &&
                     regLocal.UserTypeKind == declaredKind)
            {
                owner = regLocal.WithWireTypeInfo(wireTypeId, remoteTypeMeta);
            }

            checkedTypeMeta = context.StoreRemoteTypeMeta(
                remoteTypeMeta.HeaderHash,
                remoteTypeMeta,
                owner);
            context.StoreTypeMetaRef(checkedTypeMeta, index);
            return;
        }

        MetaString namespaceName = ReadMetaString(
            context,
            MetaStringDecoder.Namespace,
            TypeMetaEncodings.NamespaceMetaStringEncodings);
        MetaString typeName = ReadMetaString(
            context,
            MetaStringDecoder.TypeName,
            TypeMetaEncodings.TypeNameMetaStringEncodings);
        if (!typeInfo.IsRegistered)
        {
            // Asymmetric registration: unregistered target accepts named wire identity.
            return;
        }

        if (!typeInfo.RegisterByName || !typeInfo.NamespaceName.HasValue || !typeInfo.TypeName.HasValue)
        {
            throw new InvalidDataException("received name-registered type info for id-registered local type");
        }

        if (namespaceName.Value != typeInfo.NamespaceName.Value.Value ||
            typeName.Value != typeInfo.TypeName.Value.Value)
        {
            throw new InvalidDataException(
                $"type name mismatch: expected {typeInfo.NamespaceName.Value.Value}::{typeInfo.TypeName.Value.Value}, got {namespaceName.Value}::{typeName.Value}");
        }
    }

    [MethodImpl(MethodImplOptions.AggressiveInlining)]
    private static void ValidateCachedNamedMetaForTarget(
        CheckedTypeMeta checkedTypeMeta,
        TypeInfo expected,
        TypeId wireTypeId)
    {
        if (expected.IsRegistered)
        {
            TypeInfo? owner = checkedTypeMeta.Owner;
            if (owner is not null &&
                ReferenceEquals(owner.Type, expected.Type) &&
                owner.WireTypeId == wireTypeId)
            {
                return;
            }

            ThrowTypeMetaOwnerMismatch(expected.Type);
            return;
        }

        if (!checkedTypeMeta.TypeMeta.TypeId.HasValue ||
            (TypeId)checkedTypeMeta.TypeMeta.TypeId.Value != wireTypeId)
        {
            ThrowTypeMetaOwnerMismatch(expected.Type);
        }
    }

    [MethodImpl(MethodImplOptions.NoInlining)]
    private static void ThrowTypeMetaOwnerMismatch(Type expectedType)
    {
        throw new InvalidDataException(
            $"cached TypeMeta owner does not match expected type {expectedType}");
    }

    internal static TypeId ResolveWireTypeId(
        UserTypeKind declaredKind,
        bool isRegistered,
        bool registerByName,
        bool compatible,
        bool evolving = true)
    {
        if (!isRegistered)
        {
            return declaredKind switch
            {
                UserTypeKind.Struct => compatible && evolving ? TypeId.CompatibleStruct : TypeId.Struct,
                UserTypeKind.Enum => TypeId.Enum,
                UserTypeKind.Ext => TypeId.Ext,
                UserTypeKind.TypedUnion => TypeId.Union,
                _ => throw new InvalidDataException($"unknown user type kind {declaredKind}"),
            };
        }

        if (registerByName)
        {
            return declaredKind switch
            {
                UserTypeKind.Struct => compatible && evolving ? TypeId.CompatibleStruct : TypeId.NamedStruct,
                UserTypeKind.Enum => TypeId.NamedEnum,
                UserTypeKind.Ext => TypeId.NamedExt,
                UserTypeKind.TypedUnion => TypeId.NamedUnion,
                _ => throw new InvalidDataException($"unknown user type kind {declaredKind}"),
            };
        }

        return declaredKind switch
        {
            UserTypeKind.Struct => compatible && evolving ? TypeId.CompatibleStruct : TypeId.TypedStruct,
            UserTypeKind.Enum => TypeId.TypedEnum,
            UserTypeKind.Ext => TypeId.TypedExt,
            UserTypeKind.TypedUnion => TypeId.TypedUnion,
            _ => throw new InvalidDataException($"unknown user type kind {declaredKind}"),
        };
    }

    private static bool IsKnownTypeId(uint rawTypeId)
    {
        return rawTypeId <= (uint)TypeId.Float64Array;
    }

    private static bool IsAllowedWireType(
        TypeId actualWireType,
        UserTypeKind declaredKind,
        bool compatible)
    {
        return declaredKind switch
        {
            UserTypeKind.Struct => compatible
                ? actualWireType is TypeId.Struct or TypeId.TypedStruct or TypeId.NamedStruct or TypeId.CompatibleStruct
                : actualWireType is TypeId.Struct or TypeId.TypedStruct or TypeId.NamedStruct,
            UserTypeKind.Enum => actualWireType is TypeId.Enum or TypeId.TypedEnum or TypeId.NamedEnum,
            UserTypeKind.Ext => actualWireType is TypeId.Ext or TypeId.TypedExt or TypeId.NamedExt,
            UserTypeKind.TypedUnion => actualWireType is TypeId.Union or TypeId.TypedUnion or TypeId.NamedUnion,
            _ => false,
        };
    }

    private object? ReadRegisteredValue(TypeInfo typeInfo, ReadContext context, TypeMeta? typeMeta)
    {
        return ReadRegisteredValue(typeInfo, context, typeMeta, hasRef: false, refId: 0);
    }

    private object? ReadRegisteredValue(
        TypeInfo typeInfo,
        ReadContext context,
        TypeMeta? typeMeta,
        bool hasRef,
        uint refId)
    {
        if (typeMeta is not null)
        {
            context.StoreTypeMeta(typeInfo.Type, typeMeta);
        }

        return hasRef ? ReadDataObject(typeInfo, context, refId) : ReadObject(typeInfo, context, RefMode.None, false);
    }

    internal TypeInfo ReadAnyTypeInfo(ReadContext context)
    {
        return ReadDynamicTypeInfo(context, allowUnknownSkip: false);
    }

    internal TypeInfo ReadSkipTypeInfo(ReadContext context)
    {
        return ReadDynamicTypeInfo(context, allowUnknownSkip: true);
    }

    private TypeInfo ReadDynamicTypeInfo(ReadContext context, bool allowUnknownSkip)
    {
        uint rawTypeId = context.Reader.ReadUInt8();
        if (!IsKnownTypeId(rawTypeId))
        {
            throw new InvalidDataException($"unknown type id {rawTypeId}");
        }

        TypeId wireTypeId = (TypeId)rawTypeId;
        switch (wireTypeId)
        {
            case TypeId.CompatibleStruct:
                return ReadAnyTypeMetaInfo(wireTypeId, context.Compatible, context, allowUnknownSkip);
            case TypeId.NamedEnum:
            case TypeId.NamedStruct:
            case TypeId.NamedExt:
            case TypeId.NamedUnion:
                return ReadNamedAnyTypeInfo(wireTypeId, context, allowUnknownSkip);
            case TypeId.TypedStruct:
            case TypeId.TypedEnum:
            case TypeId.TypedExt:
            case TypeId.TypedUnion:
                return ResolveAnyUserTypeInfo(wireTypeId, context.Reader.ReadVarUInt32(), context.Compatible, allowUnknownSkip);
            case TypeId.Enum:
                if (allowUnknownSkip)
                {
                    return SkipEnumBaseTypeInfo.WithWireTypeInfo(TypeId.Enum);
                }

                throw new TypeNotRegisteredException($"unregistered wire type {wireTypeId} requires a declared target type");
            case TypeId.Struct:
            case TypeId.Ext:
                throw new TypeNotRegisteredException($"unregistered wire type {wireTypeId} requires a declared target type");
            default:
                return ResolveAnyBuiltInTypeInfo(wireTypeId);
        }
    }

    private TypeInfo ReadNamedAnyTypeInfo(TypeId wireTypeId, ReadContext context, bool allowUnknownSkip)
    {
        if (context.Compatible)
        {
            return ReadAnyTypeMetaInfo(wireTypeId, compatible: true, context, allowUnknownSkip);
        }

        MetaString namespaceName = ReadMetaString(
            context,
            MetaStringDecoder.Namespace,
            TypeMetaEncodings.NamespaceMetaStringEncodings);
        MetaString typeName = ReadMetaString(
            context,
            MetaStringDecoder.TypeName,
            TypeMetaEncodings.TypeNameMetaStringEncodings);
        return ResolveAnyUserTypeInfo(wireTypeId, namespaceName.Value, typeName.Value, compatible: false, allowUnknownSkip);
    }

    private TypeInfo ReadAnyTypeMetaInfo(TypeId wireTypeId, bool compatible, ReadContext context, bool allowUnknownSkip)
    {
        if (context.TryReadTypeMetaRef(out int index, out CheckedTypeMeta checkedTypeMeta))
        {
            return ResolveDynamicCheckedTypeMeta(checkedTypeMeta, wireTypeId, context, allowUnknownSkip);
        }

        ulong header = context.Reader.ReadUInt64();
        ulong headerHash = header >> TypeMetaConstants.TypeMetaHashShift;
        if (context.TryGetTypeMetaByHash(headerHash, out checkedTypeMeta))
        {
            // Header-cache hits intentionally skip without rehashing. Entries reach this cache only
            // after successful TypeMeta body validation. Do not add body/hash/schema-limit work here.
            TypeMeta.SkipBody(context.Reader, header);
            context.StoreTypeMetaRef(checkedTypeMeta, index);
            return ResolveDynamicCheckedTypeMeta(checkedTypeMeta, wireTypeId, context, allowUnknownSkip);
        }

        context.Reader.MoveBack(sizeof(ulong));
        TypeMeta typeMeta = context.DecodeTypeMeta();
        ValidateTypeMetaWireType(typeMeta, wireTypeId);
        if (typeMeta.IdentityKind == IdentityKind.Unbound)
        {
            if (!allowUnknownSkip || wireTypeId != TypeId.CompatibleStruct)
            {
                throw new TypeNotRegisteredException(
                    "unregistered UNBOUND type cannot be deserialized without a declared target type");
            }

            checkedTypeMeta = context.StoreRemoteTypeMeta(
                typeMeta.HeaderHash,
                typeMeta,
                owner: null,
                isAnonymousSkip: true);
            context.StoreTypeMetaRef(checkedTypeMeta, index);
            return SkipStructBaseTypeInfo.WithWireTypeInfo(TypeId.CompatibleStruct, typeMeta);
        }

        if (!TryGetLocalTypeInfo(typeMeta, out TypeInfo resolvedInfo))
        {
            if (allowUnknownSkip)
            {
                if (wireTypeId == TypeId.CompatibleStruct)
                {
                    checkedTypeMeta = context.StoreRemoteTypeMeta(typeMeta.HeaderHash, typeMeta, owner: null);
                    context.StoreTypeMetaRef(checkedTypeMeta, index);
                    return SkipStructBaseTypeInfo.WithWireTypeInfo(TypeId.CompatibleStruct, typeMeta);
                }

                if (wireTypeId == TypeId.NamedEnum)
                {
                    checkedTypeMeta = context.StoreRemoteTypeMeta(typeMeta.HeaderHash, typeMeta, owner: null);
                    context.StoreTypeMetaRef(checkedTypeMeta, index);
                    return SkipEnumBaseTypeInfo.WithWireTypeInfo(TypeId.NamedEnum);
                }
            }

            if (typeMeta.IdentityKind == IdentityKind.ByName)
            {
                throw new TypeNotRegisteredException($"namespace={typeMeta.NamespaceName.Value}, type={typeMeta.TypeName.Value}");
            }

            throw new TypeNotRegisteredException($"user_type_id={typeMeta.UserTypeId}");
        }

        ValidateAnyReadWireType(resolvedInfo, wireTypeId, compatible);
        TypeInfo localInfo = GetTypeInfo(resolvedInfo.Type);
        TypeMeta? localTypeMeta = null;
        if (localInfo.HasWireTypeMeta)
        {
            TypeInfo.TypeMetaCacheEntry local = localInfo.GetTypeMetaCacheEntry(context.TrackRef);
            localTypeMeta = local.TypeMeta;
            // This first miss is already decoded and policy-resolved. The 52-bit hash alone selects
            // the local schema owner; local hits are not remote-cache entries or schema versions.
            if (local.HeaderHash == typeMeta.HeaderHash)
            {
                checkedTypeMeta = local.CheckedTypeMeta;
                resolvedInfo = RequireAnyMetaOwner(checkedTypeMeta, wireTypeId);
                context.StoreTypeMetaRef(checkedTypeMeta, index);
                if (wireTypeId == TypeId.CompatibleStruct)
                {
                    context.StoreTypeMeta(resolvedInfo.Type, local.TypeMeta);
                }

                return resolvedInfo;
            }
        }

        TypeMeta adapted = wireTypeId == TypeId.CompatibleStruct
            ? typeMeta.AdaptToLocal(TypeMetaFields(resolvedInfo, context.TrackRef), localTypeMeta)
            : typeMeta;
        resolvedInfo = resolvedInfo.WithWireTypeInfo(wireTypeId, adapted);
        checkedTypeMeta = context.StoreRemoteTypeMeta(
            typeMeta.HeaderHash,
            typeMeta,
            resolvedInfo,
            resolvedInfo.Type,
            adapted);
        resolvedInfo = RequireAnyMetaOwner(checkedTypeMeta, wireTypeId);
        context.StoreTypeMetaRef(checkedTypeMeta, index);
        if (wireTypeId == TypeId.CompatibleStruct)
        {
            context.StoreTypeMeta(resolvedInfo.Type, resolvedInfo.GetTypeMeta() ?? adapted);
        }

        return resolvedInfo;
    }

    private static TypeInfo ResolveDynamicCheckedTypeMeta(
        CheckedTypeMeta checkedTypeMeta,
        TypeId wireTypeId,
        ReadContext context,
        bool allowUnknownSkip)
    {
        TypeInfo? owner = checkedTypeMeta.Owner;
        if (owner is not null)
        {
            if (owner.WireTypeId != wireTypeId)
            {
                ThrowAnyMetaOwnerMismatch();
            }

            if (wireTypeId == TypeId.CompatibleStruct)
            {
                context.StoreTypeMeta(owner.Type, owner.GetTypeMeta() ?? checkedTypeMeta.TypeMeta);
            }

            return owner;
        }

        if (allowUnknownSkip)
        {
            if (wireTypeId == TypeId.CompatibleStruct &&
                checkedTypeMeta.TypeMeta.TypeId == (uint)TypeId.CompatibleStruct)
            {
                return SkipStructBaseTypeInfo.WithWireTypeInfo(TypeId.CompatibleStruct, checkedTypeMeta.TypeMeta);
            }

            if (wireTypeId == TypeId.NamedEnum &&
                checkedTypeMeta.TypeMeta.TypeId == (uint)TypeId.NamedEnum)
            {
                return SkipEnumBaseTypeInfo.WithWireTypeInfo(TypeId.NamedEnum);
            }
        }

        if (checkedTypeMeta.TypeMeta.IdentityKind == IdentityKind.Unbound)
        {
            throw new TypeNotRegisteredException(
                "unregistered UNBOUND type cannot be deserialized without a declared target type");
        }

        ThrowAnyMetaOwnerMismatch();
        return null!;
    }

    [MethodImpl(MethodImplOptions.AggressiveInlining)]
    private static TypeInfo RequireAnyMetaOwner(
        CheckedTypeMeta checkedTypeMeta,
        TypeId wireTypeId)
    {
        TypeInfo? owner = checkedTypeMeta.Owner;
        if (owner is not null &&
            owner.WireTypeId == wireTypeId)
        {
            return owner;
        }

        ThrowAnyMetaOwnerMismatch();
        return null!;
    }

    [MethodImpl(MethodImplOptions.NoInlining)]
    private static void ThrowAnyMetaOwnerMismatch()
    {
        throw new InvalidDataException("cached TypeMeta owner does not match the current wire type");
    }

    internal object? ReadAnyValue(TypeInfo typeInfo, ReadContext context)
    {
        return ReadAnyValue(typeInfo, context, hasRef: false, refId: 0);
    }

    internal object? ReadAnyValue(TypeInfo typeInfo, ReadContext context, uint refId)
    {
        // ReadAnyValue is the shared self-describing payload entry for object/Any,
        // UnknownCase, and compatible field skipping. The Any envelope is not a
        // nesting boundary; only payloads that can recursively contain values
        // advance depth. If a nested read fails, the root context reset owns
        // cleanup of partially advanced depth and type-info state.
        return ReadAnyValue(typeInfo, context, hasRef: true, refId);
    }

    internal void SkipAnyValue(TypeInfo typeInfo, ReadContext context)
    {
        if (ReferenceEquals(typeInfo.Type, typeof(SkippedUnknownStruct)))
        {
            SkipUnknownStructFields(typeInfo.GetTypeMeta()!, context);
            return;
        }

        if (ReferenceEquals(typeInfo.Type, typeof(SkippedUnknownEnum)))
        {
            _ = context.Reader.ReadVarUInt32();
            return;
        }

        // Untracked compatible skips must not create or reserve a discarded CLR box. RefValue
        // skips use ReadAnyValue instead because their box is published to the reference table.
        TypeId wireTypeId = typeInfo.WireTypeId
                            ?? throw new InvalidDataException($"missing read wire type for {typeInfo.Type}");
        switch (wireTypeId)
        {
            case TypeId.Int32:
                _ = context.Reader.ReadInt32();
                return;
            case TypeId.Int64:
                _ = context.Reader.ReadInt64();
                return;
            case TypeId.TaggedInt64:
                _ = context.Reader.ReadTaggedInt64();
                return;
            case TypeId.UInt32:
                _ = context.Reader.ReadUInt32();
                return;
            case TypeId.UInt64:
                _ = context.Reader.ReadUInt64();
                return;
            case TypeId.TaggedUInt64:
                _ = context.Reader.ReadTaggedUInt64();
                return;
            case TypeId.List:
            case TypeId.Set:
            case TypeId.Union:
                _ = ReadNestedAnyData(typeInfo, context, hasRef: false, refId: 0);
                return;
            case TypeId.Map:
                _ = ReadNestedAnyMap(context, hasRef: false, refId: 0);
                return;
            case TypeId.Struct:
            case TypeId.TypedStruct:
            case TypeId.Ext:
            case TypeId.TypedExt:
            case TypeId.TypedUnion:
            case TypeId.NamedStruct:
            case TypeId.NamedExt:
            case TypeId.NamedUnion:
            case TypeId.CompatibleStruct:
                SkipNestedRegisteredValue(typeInfo, context, typeInfo.GetTypeMeta());
                return;
            case TypeId.Enum:
            case TypeId.TypedEnum:
            case TypeId.NamedEnum:
                SkipRegisteredValue(typeInfo, context, typeInfo.GetTypeMeta());
                return;
            case TypeId.None:
                return;
            default:
                typeInfo.SkipDataObject(context);
                return;
        }
    }

    private static void SkipUnknownStructFields(TypeMeta wireTypeMeta, ReadContext context)
    {
        context.IncreaseReadDepth();
        IReadOnlyList<TypeMetaFieldInfo> fields = wireTypeMeta.Fields;
        for (int i = 0; i < fields.Count; i++)
        {
            FieldSkipper.SkipFieldValue(context, fields[i].FieldType);
        }

        context.DecreaseReadDepth();
    }

    private object? ReadAnyValue(TypeInfo typeInfo, ReadContext context, bool hasRef, uint refId)
    {
        if (ReferenceEquals(typeInfo.Type, typeof(SkippedUnknownStruct)))
        {
            context.IncreaseReadDepth();
            object? skippedObj = null;
            if (hasRef)
            {
                context.ReserveGraphMemory(2L * IntPtr.Size);
                skippedObj = new SkippedUnknownStruct();
                context.RefReader.StoreRefAt(refId, skippedObj);
            }

            IReadOnlyList<TypeMetaFieldInfo> fields = typeInfo.GetTypeMeta()!.Fields;
            for (int i = 0; i < fields.Count; i++)
            {
                FieldSkipper.SkipFieldValue(context, fields[i].FieldType);
            }

            context.DecreaseReadDepth();
            return skippedObj;
        }

        if (ReferenceEquals(typeInfo.Type, typeof(SkippedUnknownEnum)))
        {
            _ = context.Reader.ReadVarUInt32();
            return null;
        }

        TypeId wireTypeId = typeInfo.WireTypeId
                            ?? throw new InvalidDataException($"missing read wire type for {typeInfo.Type}");
        switch (wireTypeId)
        {
            case TypeId.Int32:
                return StoreBoxedAny(context, hasRef, refId, context.Reader.ReadInt32());
            case TypeId.Int64:
                return StoreBoxedAny(context, hasRef, refId, context.Reader.ReadInt64());
            case TypeId.TaggedInt64:
                return StoreBoxedAny(context, hasRef, refId, context.Reader.ReadTaggedInt64());
            case TypeId.UInt32:
                return StoreBoxedAny(context, hasRef, refId, context.Reader.ReadUInt32());
            case TypeId.UInt64:
                return StoreBoxedAny(context, hasRef, refId, context.Reader.ReadUInt64());
            case TypeId.TaggedUInt64:
                return StoreBoxedAny(context, hasRef, refId, context.Reader.ReadTaggedUInt64());
            case TypeId.List:
            case TypeId.Set:
            case TypeId.Union:
                return ReadNestedAnyData(typeInfo, context, hasRef, refId);
            case TypeId.Map:
                return ReadNestedAnyMap(context, hasRef, refId);
            case TypeId.Struct:
            case TypeId.TypedStruct:
            case TypeId.Ext:
            case TypeId.TypedExt:
            case TypeId.TypedUnion:
            case TypeId.NamedStruct:
            case TypeId.NamedExt:
            case TypeId.NamedUnion:
            case TypeId.CompatibleStruct:
                return ReadNestedRegisteredValue(typeInfo, context, typeInfo.GetTypeMeta(), hasRef, refId);
            case TypeId.Enum:
            case TypeId.TypedEnum:
            case TypeId.NamedEnum:
                return ReadRegisteredValue(typeInfo, context, typeInfo.GetTypeMeta(), hasRef, refId);
            case TypeId.None:
                return null;
            default:
                return hasRef ? ReadDataObject(typeInfo, context, refId) : ReadDataObject(typeInfo, context);
        }
    }

    private static object StoreBoxedAny<T>(
        ReadContext context,
        bool hasRef,
        uint refId,
        T value)
        where T : struct
    {
        context.ReserveGraphMemory(TypeInfo.BoxedValueBytes<T>());
        object boxed = value;
        if (hasRef)
        {
            context.RefReader.StoreRefAt(refId, boxed);
        }

        return boxed;
    }

    private object? ReadNestedAnyData(TypeInfo typeInfo, ReadContext context, bool hasRef, uint refId)
    {
        context.IncreaseReadDepth();
        object? value = hasRef ? ReadDataObject(typeInfo, context, refId) : ReadDataObject(typeInfo, context);
        context.DecreaseReadDepth();
        return value;
    }

    private object ReadNestedAnyMap(ReadContext context, bool hasRef, uint refId)
    {
        context.IncreaseReadDepth();
        object value = hasRef ? DynamicContainerCodec.ReadMapPayload(context, refId) : DynamicContainerCodec.ReadMapPayload(context);
        context.DecreaseReadDepth();
        return value;
    }

    private object? ReadNestedRegisteredValue(
        TypeInfo typeInfo,
        ReadContext context,
        TypeMeta? typeMeta,
        bool hasRef,
        uint refId)
    {
        context.IncreaseReadDepth();
        object? value = ReadRegisteredValue(typeInfo, context, typeMeta, hasRef, refId);
        context.DecreaseReadDepth();
        return value;
    }

    private void SkipNestedRegisteredValue(
        TypeInfo typeInfo,
        ReadContext context,
        TypeMeta? typeMeta)
    {
        context.IncreaseReadDepth();
        SkipRegisteredValue(typeInfo, context, typeMeta);
        context.DecreaseReadDepth();
    }

    private void SkipRegisteredValue(
        TypeInfo typeInfo,
        ReadContext context,
        TypeMeta? typeMeta)
    {
        if (typeMeta is not null)
        {
            context.StoreTypeMeta(typeInfo.Type, typeMeta);
        }

        typeInfo.SkipDataObject(context);
    }

    private TypeInfo ResolveAnyUserTypeInfo(TypeId wireTypeId, uint userTypeId, bool compatible, bool allowUnknownSkip)
    {
        if (!_byUserTypeId.TryGetValue(userTypeId, out TypeInfo? typeInfo))
        {
            if (allowUnknownSkip && wireTypeId == TypeId.TypedEnum)
            {
                return SkipEnumBaseTypeInfo.WithWireTypeInfo(TypeId.TypedEnum);
            }

            throw new TypeNotRegisteredException($"user_type_id={userTypeId}");
        }

        ValidateAnyReadWireType(typeInfo, wireTypeId, compatible);
        return typeInfo.WithWireTypeInfo(wireTypeId);
    }

    private TypeInfo ResolveAnyUserTypeInfo(
        TypeId wireTypeId,
        string namespaceName,
        string typeName,
        bool compatible,
        bool allowUnknownSkip)
    {
        if (!_byTypeName.TryGetValue((namespaceName, typeName), out TypeInfo? typeInfo))
        {
            if (allowUnknownSkip && wireTypeId == TypeId.NamedEnum)
            {
                return SkipEnumBaseTypeInfo.WithWireTypeInfo(TypeId.NamedEnum);
            }

            throw new TypeNotRegisteredException($"namespace={namespaceName}, type={typeName}");
        }

        ValidateAnyReadWireType(typeInfo, wireTypeId, compatible);
        return typeInfo.WithWireTypeInfo(wireTypeId);
    }

    private void ValidateAnyReadWireType(TypeInfo typeInfo, TypeId wireTypeId, bool compatible)
    {
        if (!typeInfo.UserTypeKind.HasValue)
        {
            return;
        }

        if (!IsAllowedWireType(wireTypeId, typeInfo.UserTypeKind.Value, compatible))
        {
            throw new InvalidDataException(
                $"wire type {wireTypeId} is not valid for registered type {typeInfo.Type}");
        }

        if (wireTypeId is TypeId.NamedEnum or TypeId.NamedStruct or TypeId.NamedExt or TypeId.NamedUnion)
        {
            if (!typeInfo.RegisterByName)
            {
                throw new InvalidDataException(
                    $"wire type {wireTypeId} is not valid for id-registered type {typeInfo.Type}");
            }
        }
        else if (wireTypeId is TypeId.TypedEnum or TypeId.TypedStruct or TypeId.TypedExt or TypeId.TypedUnion)
        {
            if (typeInfo.RegisterByName)
            {
                throw new InvalidDataException(
                    $"wire type {wireTypeId} is not valid for name-registered type {typeInfo.Type}");
            }
        }
    }

    private TypeInfo ResolveAnyBuiltInTypeInfo(TypeId wireTypeId)
    {
        return wireTypeId switch
        {
            TypeId.Bool => GetTypeInfo<bool>().WithWireTypeInfo(wireTypeId),
            TypeId.Int8 => GetTypeInfo<sbyte>().WithWireTypeInfo(wireTypeId),
            TypeId.Int16 => GetTypeInfo<short>().WithWireTypeInfo(wireTypeId),
            TypeId.Int32 or TypeId.VarInt32 => GetTypeInfo<int>().WithWireTypeInfo(wireTypeId),
            TypeId.Int64 or TypeId.VarInt64 or TypeId.TaggedInt64 => GetTypeInfo<long>().WithWireTypeInfo(wireTypeId),
            TypeId.UInt8 => GetTypeInfo<byte>().WithWireTypeInfo(wireTypeId),
            TypeId.UInt16 => GetTypeInfo<ushort>().WithWireTypeInfo(wireTypeId),
            TypeId.UInt32 or TypeId.VarUInt32 => GetTypeInfo<uint>().WithWireTypeInfo(wireTypeId),
            TypeId.UInt64 or TypeId.VarUInt64 or TypeId.TaggedUInt64 => GetTypeInfo<ulong>().WithWireTypeInfo(wireTypeId),
            TypeId.Float16 => GetTypeInfo<Half>().WithWireTypeInfo(wireTypeId),
            TypeId.BFloat16 => GetTypeInfo<BFloat16>().WithWireTypeInfo(wireTypeId),
            TypeId.Float32 => GetTypeInfo<float>().WithWireTypeInfo(wireTypeId),
            TypeId.Float64 => GetTypeInfo<double>().WithWireTypeInfo(wireTypeId),
            TypeId.String => GetTypeInfo<string>().WithWireTypeInfo(wireTypeId),
            TypeId.Decimal => GetTypeInfo<ForyDecimal>().WithWireTypeInfo(wireTypeId),
            TypeId.Date => GetTypeInfo<DateOnly>().WithWireTypeInfo(wireTypeId),
            TypeId.Timestamp => GetTypeInfo<DateTimeOffset>().WithWireTypeInfo(wireTypeId),
            TypeId.Duration => GetTypeInfo<TimeSpan>().WithWireTypeInfo(wireTypeId),
            TypeId.Binary or TypeId.UInt8Array => GetTypeInfo<byte[]>().WithWireTypeInfo(wireTypeId),
            TypeId.BoolArray => GetTypeInfo<bool[]>().WithWireTypeInfo(wireTypeId),
            TypeId.Int8Array => GetTypeInfo<sbyte[]>().WithWireTypeInfo(wireTypeId),
            TypeId.Int16Array => GetTypeInfo<short[]>().WithWireTypeInfo(wireTypeId),
            TypeId.Int32Array => GetTypeInfo<int[]>().WithWireTypeInfo(wireTypeId),
            TypeId.Int64Array => GetTypeInfo<long[]>().WithWireTypeInfo(wireTypeId),
            TypeId.UInt16Array => GetTypeInfo<ushort[]>().WithWireTypeInfo(wireTypeId),
            TypeId.UInt32Array => GetTypeInfo<uint[]>().WithWireTypeInfo(wireTypeId),
            TypeId.UInt64Array => GetTypeInfo<ulong[]>().WithWireTypeInfo(wireTypeId),
            TypeId.Float16Array => GetTypeInfo<Half[]>().WithWireTypeInfo(wireTypeId),
            TypeId.BFloat16Array => GetTypeInfo<BFloat16[]>().WithWireTypeInfo(wireTypeId),
            TypeId.Float32Array => GetTypeInfo<float[]>().WithWireTypeInfo(wireTypeId),
            TypeId.Float64Array => GetTypeInfo<double[]>().WithWireTypeInfo(wireTypeId),
            TypeId.List => GetTypeInfo<List<object?>>().WithWireTypeInfo(wireTypeId),
            TypeId.Set => GetTypeInfo<HashSet<object?>>().WithWireTypeInfo(wireTypeId),
            TypeId.Map => GetTypeInfo<NullableKeyDictionary<object, object?>>().WithWireTypeInfo(wireTypeId),
            TypeId.Union => GetTypeInfo<Union>().WithWireTypeInfo(wireTypeId),
            TypeId.None => GetTypeInfo<object?>().WithWireTypeInfo(wireTypeId),
            _ => throw new InvalidDataException($"unsupported dynamic type id {wireTypeId}"),
        };
    }

    internal bool TryGetLocalTypeInfo(TypeMeta typeMeta, out TypeInfo typeInfo)
    {
        if (typeMeta.IdentityKind == IdentityKind.ByName)
        {
            return _byTypeName.TryGetValue(
                (typeMeta.NamespaceName.Value, typeMeta.TypeName.Value),
                out typeInfo!);
        }

        if (typeMeta.IdentityKind == IdentityKind.ById && typeMeta.UserTypeId.HasValue)
        {
            return _byUserTypeId.TryGetValue(typeMeta.UserTypeId.Value, out typeInfo!);
        }

        typeInfo = null!;
        return false;
    }

    private static void ValidateRemoteTypeMetaForTarget(
        TypeMeta remoteTypeMeta,
        TypeInfo localInfo,
        TypeId actualWireTypeId)
    {
        ValidateTypeMetaWireType(remoteTypeMeta, actualWireTypeId);
        if (remoteTypeMeta.IdentityKind == IdentityKind.Unbound)
        {
            if (actualWireTypeId != TypeId.CompatibleStruct)
            {
                throw new InvalidDataException("UNBOUND TypeMeta is valid only for COMPATIBLE_STRUCT");
            }

            return;
        }

        if (!localInfo.IsRegistered)
        {
            // Asymmetric registration: unregistered target accepts registered wire identity.
            return;
        }

        if (remoteTypeMeta.IdentityKind == IdentityKind.ByName)
        {
            if (!localInfo.RegisterByName || !localInfo.NamespaceName.HasValue || !localInfo.TypeName.HasValue)
            {
                throw new InvalidDataException(
                    "received name-registered compatible metadata for id-registered local type");
            }

            if (remoteTypeMeta.NamespaceName.Value != localInfo.NamespaceName.Value.Value)
            {
                throw new InvalidDataException(
                    $"namespace mismatch: expected {localInfo.NamespaceName.Value.Value}, got {remoteTypeMeta.NamespaceName.Value}");
            }

            if (remoteTypeMeta.TypeName.Value != localInfo.TypeName.Value.Value)
            {
                throw new InvalidDataException(
                    $"type name mismatch: expected {localInfo.TypeName.Value.Value}, got {remoteTypeMeta.TypeName.Value}");
            }
        }
        else if (remoteTypeMeta.IdentityKind == IdentityKind.ById)
        {
            if (localInfo.RegisterByName)
            {
                throw new InvalidDataException(
                    "received id-registered compatible metadata for name-registered local type");
            }

            if (!remoteTypeMeta.UserTypeId.HasValue)
            {
                throw new InvalidDataException("missing user type id in compatible type metadata");
            }

            if (!localInfo.UserTypeId.HasValue)
            {
                throw new InvalidDataException("missing local user type id metadata for id-registered type");
            }

            if (remoteTypeMeta.UserTypeId.Value != localInfo.UserTypeId.Value)
            {
                throw new TypeMismatchException(localInfo.UserTypeId.Value, remoteTypeMeta.UserTypeId.Value);
            }
        }
    }

    private static void ValidateTypeMetaWireType(TypeMeta remoteTypeMeta, TypeId actualWireTypeId)
    {
        if (!remoteTypeMeta.TypeId.HasValue || !IsKnownTypeId(remoteTypeMeta.TypeId.Value))
        {
            throw new InvalidDataException("missing or unknown TypeMeta kind");
        }

        if ((TypeId)remoteTypeMeta.TypeId.Value != actualWireTypeId)
        {
            throw new TypeMismatchException((uint)actualWireTypeId, remoteTypeMeta.TypeId.Value);
        }
    }

    private static void WriteMetaString(
        WriteContext context,
        MetaString value,
        IReadOnlyList<MetaStringEncoding> encodings,
        MetaStringEncoder encoder)
    {
        MetaString normalized = encodings.Contains(value.Encoding)
            ? value
            : encoder.Encode(value.Value, encodings);
        if (!encodings.Contains(normalized.Encoding))
        {
            throw new EncodingException("failed to normalize meta string encoding");
        }

        byte[] bytes = normalized.Bytes;
        (uint index, bool isNew) = context.AssignMetaStringIndexIfAbsent(normalized);
        if (isNew)
        {
            context.Writer.WriteVarUInt32((uint)(bytes.Length << 1));
            if (bytes.Length > 16)
            {
                context.Writer.WriteInt64(unchecked((long)MetaStringHash(normalized)));
            }
            else if (bytes.Length > 0)
            {
                context.Writer.WriteUInt8((byte)normalized.Encoding);
            }

            context.Writer.WriteBytes(bytes);
        }
        else
        {
            context.Writer.WriteVarUInt32(((index + 1) << 1) | 1);
        }
    }

    private static MetaString ReadMetaString(
        ReadContext context,
        MetaStringDecoder decoder,
        IReadOnlyList<MetaStringEncoding> encodings)
    {
        uint header = context.Reader.ReadVarUInt32();
        int length = checked((int)(header >> 1));
        bool isRef = (header & 1) == 1;
        if (isRef)
        {
            int index = length - 1;
            MetaString? cached = context.GetReadMetaString(index);
            if (cached is null)
            {
                throw new InvalidDataException($"unknown meta string ref index {index}");
            }

            return cached.Value;
        }

        MetaString value;
        if (length == 0)
        {
            value = MetaString.Empty(decoder.SpecialChar1, decoder.SpecialChar2);
        }
        else
        {
            MetaStringEncoding encoding;
            if (length > 16)
            {
                long hash = context.Reader.ReadInt64();
                byte rawEncoding = unchecked((byte)(hash & 0xFF));
                encoding = (MetaStringEncoding)rawEncoding;
            }
            else
            {
                encoding = (MetaStringEncoding)context.Reader.ReadUInt8();
            }

            if (!encodings.Contains(encoding))
            {
                throw new InvalidDataException($"meta string encoding {encoding} not allowed in this context");
            }

            byte[] bytes = context.Reader.ReadBytes(length);
            value = decoder.Decode(bytes, encoding);
        }

        context.AppendReadMetaString(value);
        return value;
    }

    private static ulong MetaStringHash(MetaString metaString)
    {
        (ulong h1, _) = MurmurHash3.X64_128(metaString.Bytes, 47);
        long hash = unchecked((long)h1);
        if (hash != long.MinValue)
        {
            hash = Math.Abs(hash);
        }

        ulong result = unchecked((ulong)hash);
        if (result == 0)
        {
            result += 256;
        }

        result &= 0xffffffffffffff00;
        result |= (byte)metaString.Encoding;
        return result;
    }

    private TypeInfo CreateBindingCore(Type type)
    {
        if (GeneratedFactories.TryGetValue(type, out Func<TypeResolver, TypeInfo>? generatedFactory))
        {
            return generatedFactory(this);
        }

        TypeInfo typeInfo = CreateFrameworkBinding(type);
        if (Nullable.GetUnderlyingType(type) is not null)
        {
            // Nullable<T>.ReadData delegates to the currently registered T serializer. Keep the
            // fact conservative because T may have an explicitly registered zero-byte codec.
            return typeInfo;
        }

        if (typeInfo.BuiltInTypeId is TypeId builtInTypeId &&
            builtInTypeId is not TypeId.Unknown and not TypeId.None)
        {
            return typeInfo.WithAdvancingReadData();
        }

        if (typeInfo.UserTypeKind is UserTypeKind.Enum or UserTypeKind.TypedUnion)
        {
            return typeInfo.WithAdvancingReadData();
        }

        return typeInfo;
    }

    private TypeInfo CreateFrameworkBinding(Type type)
    {

        if (type == typeof(bool))
        {
            return TypeInfo.Create(type, new BoolSerializer());
        }

        if (type == typeof(sbyte))
        {
            return TypeInfo.Create(type, new Int8Serializer());
        }

        if (type == typeof(short))
        {
            return TypeInfo.Create(type, new Int16Serializer());
        }

        if (type == typeof(int))
        {
            return TypeInfo.Create(type, new Int32Serializer());
        }

        if (type == typeof(long))
        {
            return TypeInfo.Create(type, new Int64Serializer());
        }

        if (type == typeof(byte))
        {
            return TypeInfo.Create(type, new UInt8Serializer());
        }

        if (type == typeof(ushort))
        {
            return TypeInfo.Create(type, new UInt16Serializer());
        }

        if (type == typeof(uint))
        {
            return TypeInfo.Create(type, new UInt32Serializer());
        }

        if (type == typeof(ulong))
        {
            return TypeInfo.Create(type, new UInt64Serializer());
        }

        if (type == typeof(float))
        {
            return TypeInfo.Create(type, new Float32Serializer());
        }

        if (type == typeof(Half))
        {
            return TypeInfo.Create(type, new Float16Serializer());
        }

        if (type == typeof(BFloat16))
        {
            return TypeInfo.Create(type, new BFloat16Serializer());
        }

        if (type == typeof(double))
        {
            return TypeInfo.Create(type, new Float64Serializer());
        }

        if (type == typeof(string))
        {
            return TypeInfo.Create(type, new StringSerializer());
        }

        if (type == typeof(ForyDecimal))
        {
            return TypeInfo.Create(type, new ForyDecimalSerializer());
        }

        if (type == typeof(decimal))
        {
            return TypeInfo.Create(type, new DecimalSerializer());
        }

        if (type == typeof(byte[]))
        {
            return TypeInfo.Create(type, new BinarySerializer());
        }

        if (type == typeof(bool[]))
        {
            return TypeInfo.Create(type, new BoolArraySerializer());
        }

        if (type == typeof(sbyte[]))
        {
            return TypeInfo.Create(type, new Int8ArraySerializer());
        }

        if (type == typeof(short[]))
        {
            return TypeInfo.Create(type, new Int16ArraySerializer());
        }

        if (type == typeof(int[]))
        {
            return TypeInfo.Create(type, new Int32ArraySerializer());
        }

        if (type == typeof(long[]))
        {
            return TypeInfo.Create(type, new Int64ArraySerializer());
        }

        if (type == typeof(ushort[]))
        {
            return TypeInfo.Create(type, new UInt16ArraySerializer());
        }

        if (type == typeof(uint[]))
        {
            return TypeInfo.Create(type, new UInt32ArraySerializer());
        }

        if (type == typeof(ulong[]))
        {
            return TypeInfo.Create(type, new UInt64ArraySerializer());
        }

        if (type == typeof(float[]))
        {
            return TypeInfo.Create(type, new Float32ArraySerializer());
        }

        if (type == typeof(Half[]))
        {
            return TypeInfo.Create(type, new Float16ArraySerializer());
        }

        if (type == typeof(BFloat16[]))
        {
            return TypeInfo.Create(type, new BFloat16ArraySerializer());
        }

        if (type == typeof(double[]))
        {
            return TypeInfo.Create(type, new Float64ArraySerializer());
        }

        if (type == typeof(DateOnly))
        {
            return TypeInfo.Create(type, new DateOnlySerializer());
        }

        if (type == typeof(DateTimeOffset))
        {
            return TypeInfo.Create(type, new DateTimeOffsetSerializer());
        }

        if (type == typeof(DateTime))
        {
            return TypeInfo.Create(type, new DateTimeSerializer());
        }

        if (type == typeof(TimeSpan))
        {
            return TypeInfo.Create(type, new TimeSpanSerializer());
        }

        if (type == typeof(List<bool>))
        {
            return TypeInfo.Create(type, new ListBoolSerializer());
        }

        if (type == typeof(List<sbyte>))
        {
            return TypeInfo.Create(type, new ListInt8Serializer());
        }

        if (type == typeof(List<short>))
        {
            return TypeInfo.Create(type, new ListInt16Serializer());
        }

        if (type == typeof(List<int>))
        {
            return TypeInfo.Create(type, new ListIntSerializer());
        }

        if (type == typeof(List<long>))
        {
            return TypeInfo.Create(type, new ListLongSerializer());
        }

        if (type == typeof(List<byte>))
        {
            return TypeInfo.Create(type, new ListUInt8Serializer());
        }

        if (type == typeof(List<ushort>))
        {
            return TypeInfo.Create(type, new ListUInt16Serializer());
        }

        if (type == typeof(List<uint>))
        {
            return TypeInfo.Create(type, new ListUIntSerializer());
        }

        if (type == typeof(List<ulong>))
        {
            return TypeInfo.Create(type, new ListULongSerializer());
        }

        if (type == typeof(List<float>))
        {
            return TypeInfo.Create(type, new ListFloatSerializer());
        }

        if (type == typeof(List<Half>))
        {
            return TypeInfo.Create(type, new ListHalfSerializer());
        }

        if (type == typeof(List<BFloat16>))
        {
            return TypeInfo.Create(type, new ListBFloat16Serializer());
        }

        if (type == typeof(List<double>))
        {
            return TypeInfo.Create(type, new ListDoubleSerializer());
        }

        if (type == typeof(List<string>))
        {
            return TypeInfo.Create(type, new ListStringSerializer());
        }

        if (type == typeof(List<DateOnly>))
        {
            return TypeInfo.Create(type, new ListDateOnlySerializer());
        }

        if (type == typeof(List<DateTimeOffset>))
        {
            return TypeInfo.Create(type, new ListDateTimeOffsetSerializer());
        }

        if (type == typeof(List<DateTime>))
        {
            return TypeInfo.Create(type, new ListDateTimeSerializer());
        }

        if (type == typeof(List<TimeSpan>))
        {
            return TypeInfo.Create(type, new ListTimeSpanSerializer());
        }

        if (type == typeof(HashSet<sbyte>))
        {
            return TypeInfo.Create(type, new SetInt8Serializer());
        }

        if (type == typeof(HashSet<short>))
        {
            return TypeInfo.Create(type, new SetInt16Serializer());
        }

        if (type == typeof(HashSet<int>))
        {
            return TypeInfo.Create(type, new SetIntSerializer());
        }

        if (type == typeof(HashSet<long>))
        {
            return TypeInfo.Create(type, new SetLongSerializer());
        }

        if (type == typeof(HashSet<byte>))
        {
            return TypeInfo.Create(type, new SetUInt8Serializer());
        }

        if (type == typeof(HashSet<ushort>))
        {
            return TypeInfo.Create(type, new SetUInt16Serializer());
        }

        if (type == typeof(HashSet<uint>))
        {
            return TypeInfo.Create(type, new SetUIntSerializer());
        }

        if (type == typeof(HashSet<ulong>))
        {
            return TypeInfo.Create(type, new SetULongSerializer());
        }

        if (type == typeof(HashSet<float>))
        {
            return TypeInfo.Create(type, new SetFloatSerializer());
        }

        if (type == typeof(HashSet<double>))
        {
            return TypeInfo.Create(type, new SetDoubleSerializer());
        }

        TypeInfo? primitiveCollectionTypeInfo = TryCreatePrimitiveCollectionTypeInfo(type);
        if (primitiveCollectionTypeInfo is not null)
        {
            return primitiveCollectionTypeInfo;
        }

        TypeInfo? primitiveDictionaryTypeInfo = TryCreatePrimitiveDictionaryTypeInfo(type);
        if (primitiveDictionaryTypeInfo is not null)
        {
            return primitiveDictionaryTypeInfo;
        }

        if (type == typeof(object))
        {
            return TypeInfo.Create(type, new DynamicAnyObjectSerializer());
        }

        if (typeof(Union).IsAssignableFrom(type))
        {
            Type serializerType = typeof(UnionSerializer<>).MakeGenericType(type);
            return CreateTypeInfo(type, serializerType);
        }

        if (type.IsEnum)
        {
            Type serializerType = typeof(EnumSerializer<>).MakeGenericType(type);
            return CreateTypeInfo(type, serializerType);
        }

        if (type.IsArray)
        {
            Type elementType = type.GetElementType()!;
            Type serializerType = typeof(ArraySerializer<>).MakeGenericType(elementType);
            return CreateTypeInfo(type, serializerType);
        }

        if (type.IsGenericType)
        {
            Type genericType = type.GetGenericTypeDefinition();
            Type[] genericArgs = type.GetGenericArguments();
            if (genericType == typeof(Nullable<>))
            {
                return CreateNullableTypeInfo(genericArgs[0]);
            }

            if (genericType == typeof(List<>))
            {
                Type serializerType = typeof(ListSerializer<>).MakeGenericType(genericArgs[0]);
                return CreateTypeInfo(type, serializerType);
            }

            if (genericType == typeof(HashSet<>))
            {
                Type serializerType = typeof(SetSerializer<>).MakeGenericType(genericArgs[0]);
                return CreateTypeInfo(type, serializerType);
            }

            if (genericType == typeof(SortedSet<>))
            {
                Type serializerType = typeof(SortedSetSerializer<>).MakeGenericType(genericArgs[0]);
                return CreateTypeInfo(type, serializerType);
            }

            if (genericType == typeof(ImmutableHashSet<>))
            {
                Type serializerType = typeof(ImmutableHashSetSerializer<>).MakeGenericType(genericArgs[0]);
                return CreateTypeInfo(type, serializerType);
            }

            if (genericType == typeof(LinkedList<>))
            {
                Type serializerType = typeof(LinkedListSerializer<>).MakeGenericType(genericArgs[0]);
                return CreateTypeInfo(type, serializerType);
            }

            if (genericType == typeof(Queue<>))
            {
                Type serializerType = typeof(QueueSerializer<>).MakeGenericType(genericArgs[0]);
                return CreateTypeInfo(type, serializerType);
            }

            if (genericType == typeof(Stack<>))
            {
                Type serializerType = typeof(StackSerializer<>).MakeGenericType(genericArgs[0]);
                return CreateTypeInfo(type, serializerType);
            }

            if (genericType == typeof(Dictionary<,>))
            {
                Type serializerType = typeof(DictionarySerializer<,>).MakeGenericType(genericArgs[0], genericArgs[1]);
                return CreateTypeInfo(type, serializerType);
            }

            if (genericType == typeof(SortedDictionary<,>))
            {
                Type serializerType = typeof(SortedDictionarySerializer<,>).MakeGenericType(genericArgs[0], genericArgs[1]);
                return CreateTypeInfo(type, serializerType);
            }

            if (genericType == typeof(SortedList<,>))
            {
                Type serializerType = typeof(SortedListSerializer<,>).MakeGenericType(genericArgs[0], genericArgs[1]);
                return CreateTypeInfo(type, serializerType);
            }

            if (genericType == typeof(ConcurrentDictionary<,>))
            {
                Type serializerType = typeof(ConcurrentDictionarySerializer<,>).MakeGenericType(genericArgs[0], genericArgs[1]);
                return CreateTypeInfo(type, serializerType);
            }

            if (genericType == typeof(NullableKeyDictionary<,>))
            {
                Type serializerType = typeof(NullableKeyDictionarySerializer<,>).MakeGenericType(genericArgs[0], genericArgs[1]);
                return CreateTypeInfo(type, serializerType);
            }
        }

        throw new TypeNotRegisteredException($"No serializer available for {type}");
    }

    private TypeInfo? TryCreatePrimitiveCollectionTypeInfo(Type type)
    {
        if (!type.IsGenericType)
        {
            return null;
        }

        Type genericType = type.GetGenericTypeDefinition();
        Type elementType = type.GetGenericArguments()[0];
        if ((genericType == typeof(LinkedList<>) ||
             genericType == typeof(Queue<>) ||
             genericType == typeof(Stack<>)) &&
            PrimitiveListLikeCollectionCodecs.TryGetValue(TypeMapKey.Get(elementType), out Type? listLikeCodec))
        {
            Type serializerType = genericType == typeof(LinkedList<>)
                ? typeof(PrimitiveLinkedListSerializer<,>).MakeGenericType(elementType, listLikeCodec)
                : genericType == typeof(Queue<>)
                    ? typeof(PrimitiveQueueSerializer<,>).MakeGenericType(elementType, listLikeCodec)
                    : typeof(PrimitiveStackSerializer<,>).MakeGenericType(elementType, listLikeCodec);
            return CreateTypeInfo(type, serializerType);
        }

        if ((genericType == typeof(SortedSet<>) ||
             genericType == typeof(ImmutableHashSet<>)) &&
            PrimitiveSetCollectionCodecs.TryGetValue(TypeMapKey.Get(elementType), out Type? setCodec))
        {
            Type serializerType = genericType == typeof(SortedSet<>)
                ? typeof(PrimitiveSortedSetSerializer<,>).MakeGenericType(elementType, setCodec)
                : typeof(PrimitiveImmutableHashSetSerializer<,>).MakeGenericType(elementType, setCodec);
            return CreateTypeInfo(type, serializerType);
        }

        return null;
    }

    private TypeInfo? TryCreatePrimitiveDictionaryTypeInfo(Type type)
    {
        if (!type.IsGenericType)
        {
            return null;
        }

        Type genericType = type.GetGenericTypeDefinition();
        if (genericType != typeof(Dictionary<,>) &&
            genericType != typeof(SortedDictionary<,>) &&
            genericType != typeof(SortedList<,>) &&
            genericType != typeof(ConcurrentDictionary<,>))
        {
            return null;
        }

        Type[] genericArgs = type.GetGenericArguments();
        Type keyType = genericArgs[0];
        Type valueType = genericArgs[1];

        if (keyType == typeof(string) &&
            PrimitiveStringKeyDictionaryCodecs.TryGetValue(TypeMapKey.Get(valueType), out Type? valueCodecType))
        {
            Type serializerType = genericType == typeof(Dictionary<,>)
                ? typeof(PrimitiveStringKeyDictionarySerializer<,>).MakeGenericType(valueType, valueCodecType)
                : genericType == typeof(SortedDictionary<,>)
                    ? typeof(PrimitiveStringKeySortedDictionarySerializer<,>).MakeGenericType(valueType, valueCodecType)
                    : genericType == typeof(SortedList<,>)
                        ? typeof(PrimitiveStringKeySortedListSerializer<,>).MakeGenericType(valueType, valueCodecType)
                        : typeof(PrimitiveStringKeyConcurrentDictionarySerializer<,>).MakeGenericType(valueType, valueCodecType);
            return CreateTypeInfo(type, serializerType);
        }

        if (keyType == valueType &&
            PrimitiveSameTypeDictionaryCodecs.TryGetValue(TypeMapKey.Get(valueType), out Type? sameTypeCodec))
        {
            Type serializerType = genericType == typeof(Dictionary<,>)
                ? typeof(PrimitiveSameTypeDictionarySerializer<,>).MakeGenericType(valueType, sameTypeCodec)
                : genericType == typeof(SortedDictionary<,>)
                    ? typeof(PrimitiveSameTypeSortedDictionarySerializer<,>).MakeGenericType(valueType, sameTypeCodec)
                    : genericType == typeof(SortedList<,>)
                        ? typeof(PrimitiveSameTypeSortedListSerializer<,>).MakeGenericType(valueType, sameTypeCodec)
                        : typeof(PrimitiveSameTypeConcurrentDictionarySerializer<,>).MakeGenericType(valueType, sameTypeCodec);
            return CreateTypeInfo(type, serializerType);
        }

        return null;
    }

    private TypeInfo CreateTypeInfo(Type expectedType, Type serializerType)
    {
        object serializer;
        try
        {
            serializer = Activator.CreateInstance(serializerType)
                ?? throw new InvalidDataException($"failed to create serializer for {serializerType}");
        }
        catch (Exception ex)
        {
            throw new InvalidDataException($"failed to create serializer for {serializerType}: {ex.Message}");
        }

        return CreateTypeInfo(expectedType, serializer);
    }

    private static TypeInfo CreateTypeInfo(Type expectedType, object serializer)
    {
        Type? valueType = ResolveSerializerValueType(serializer.GetType());
        if (valueType is null)
        {
            throw new InvalidDataException($"{serializer.GetType()} is not a serializer");
        }

        if (valueType != expectedType)
        {
            throw new InvalidDataException($"serializer type mismatch for {expectedType}, got {valueType}");
        }

        MethodInfo createMethod = CreateTypeInfoFromSerializerTypedMethod.MakeGenericMethod(valueType);
        return (TypeInfo)createMethod.Invoke(null, [serializer])!;
    }

    private static TypeInfo CreateTypeInfoFromSerializerTyped<T>(object serializerObject)
    {
        if (serializerObject is not Serializer<T> serializer)
        {
            throw new InvalidDataException($"serializer type mismatch for {typeof(T)}");
        }

        return TypeInfo.Create(typeof(T), serializer);
    }

    private TypeInfo CreateNullableTypeInfo(Type valueType)
    {
        MethodInfo createMethod = CreateNullableSerializerTypeInfoMethod.MakeGenericMethod(valueType);
        return (TypeInfo)createMethod.Invoke(this, null)!;
    }

    private TypeInfo CreateNullableSerializerTypeInfo<T>() where T : struct
    {
        return TypeInfo.Create(typeof(T?), new NullableSerializer<T>());
    }

    private static Type? ResolveSerializerValueType(Type serializerType)
    {
        Type? current = serializerType;
        while (current is not null)
        {
            if (current.IsGenericType && current.GetGenericTypeDefinition() == typeof(Serializer<>))
            {
                return current.GetGenericArguments()[0];
            }

            current = current.BaseType;
        }

        return null;
    }

    private static MetaString ReadMetaString(ByteReader reader, MetaStringDecoder decoder, IReadOnlyList<MetaStringEncoding> encodings)
    {
        byte header = reader.ReadUInt8();
        int encodingIndex = header & 0b11;
        if (encodingIndex >= encodings.Count)
        {
            throw new InvalidDataException("invalid meta string encoding index");
        }

        int length = header >> 2;
        if (length >= 0b11_1111)
        {
            length = 0b11_1111 + (int)reader.ReadVarUInt32();
        }

        byte[] bytes = reader.ReadBytes(length);
        return decoder.Decode(bytes, encodings[encodingIndex]);
    }
}
