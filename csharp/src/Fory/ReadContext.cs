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

using System.Runtime.CompilerServices;

namespace Apache.Fory;

internal sealed class CheckedTypeMeta
{
    private readonly bool _isSharedLocal;
    private Type? _lastTargetType;
    private TypeMeta? _lastAdaptedTypeMeta;
    private Type[]? _adaptedTargetTypes;
    private TypeMeta[]? _adaptedTypeMetas;
    private int _adaptedCount;

    internal CheckedTypeMeta(
        TypeMeta typeMeta,
        TypeInfo? owner,
        Type? initialTargetType = null,
        TypeMeta? initialAdaptedTypeMeta = null,
        bool isSharedLocal = false)
    {
        TypeMeta = typeMeta;
        Owner = owner;
        _isSharedLocal = isSharedLocal;
        if (initialTargetType is not null && initialAdaptedTypeMeta is not null)
        {
            _lastTargetType = initialTargetType;
            _lastAdaptedTypeMeta = initialAdaptedTypeMeta;
        }
    }

    internal TypeMeta TypeMeta { get; }

    internal TypeInfo? Owner { get; }

    internal bool IsSharedLocal => _isSharedLocal;

    [MethodImpl(MethodImplOptions.AggressiveInlining)]
    internal bool TryGetAdapted(Type targetType, out TypeMeta adapted)
    {
        if (ReferenceEquals(_lastTargetType, targetType))
        {
            adapted = _lastAdaptedTypeMeta!;
            return true;
        }

        if (_isSharedLocal || _adaptedCount == 0)
        {
            adapted = null!;
            return false;
        }

        return TryGetAdaptedSlow(targetType, out adapted);
    }

    [MethodImpl(MethodImplOptions.NoInlining)]
    private bool TryGetAdaptedSlow(Type targetType, out TypeMeta adapted)
    {
        Type[]? targetTypes = _adaptedTargetTypes;
        TypeMeta[]? typeMetas = _adaptedTypeMetas;
        if (targetTypes is not null && typeMetas is not null)
        {
            for (int i = 0; i < _adaptedCount; i++)
            {
                if (ReferenceEquals(targetTypes[i], targetType))
                {
                    adapted = typeMetas[i];
                    _lastTargetType = targetType;
                    _lastAdaptedTypeMeta = adapted;
                    return true;
                }
            }
        }

        adapted = null!;
        return false;
    }

    internal void StoreAdapted(Type targetType, TypeMeta adapted)
    {
        // Shared local TypeMeta entries on TypeInfo are immutable across Fory instances and threads.
        if (_isSharedLocal)
        {
            return;
        }

        if (_lastTargetType is null)
        {
            _lastTargetType = targetType;
            _lastAdaptedTypeMeta = adapted;
            return;
        }

        if (ReferenceEquals(_lastTargetType, targetType))
        {
            _lastAdaptedTypeMeta = adapted;
            return;
        }

        if (_adaptedTargetTypes is null)
        {
            _adaptedTargetTypes = [_lastTargetType, targetType];
            _adaptedTypeMetas = [_lastAdaptedTypeMeta!, adapted];
            _adaptedCount = 2;
            _lastTargetType = targetType;
            _lastAdaptedTypeMeta = adapted;
            return;
        }

        for (int i = 0; i < _adaptedCount; i++)
        {
            if (ReferenceEquals(_adaptedTargetTypes[i], targetType))
            {
                _adaptedTypeMetas![i] = adapted;
                _lastTargetType = targetType;
                _lastAdaptedTypeMeta = adapted;
                return;
            }
        }

        if (_adaptedCount == _adaptedTargetTypes.Length)
        {
            int newLength = _adaptedTargetTypes.Length * 2;
            Array.Resize(ref _adaptedTargetTypes, newLength);
            Array.Resize(ref _adaptedTypeMetas, newLength);
        }

        _adaptedTargetTypes[_adaptedCount] = targetType;
        _adaptedTypeMetas![_adaptedCount] = adapted;
        _adaptedCount++;
        _lastTargetType = targetType;
        _lastAdaptedTypeMeta = adapted;
    }
}

public sealed class ReadContext
{
    private const long MinRemoteTypeMetaVersions = 8192;
    private const int MaxRemoteTypeMetaKeys = 8192;

    private readonly ReusableArray<CheckedTypeMeta> _typeMetaRefs = new();
    private readonly UInt64Map<CheckedTypeMeta> _typeMetasByHash = new();
    private CheckedTypeMeta? _firstTypeMetaRef;
    private bool _hasFirstTypeMetaRef;

    private readonly List<MetaString> _readMetaStrings = [];

    internal readonly UInt64Map<TypeInfo> _readTypeInfoByType = new();
    private readonly int _maxDynamicReadDepth;
    internal Type? _typeMetaType;
    internal TypeMeta? _typeMeta;
    internal UInt64Map<TypeMeta>? _typeMetaByType;
    internal Type? _cachedTypeMetaType;
    internal TypeMeta? _cachedTypeMeta;
    private int _remainingDynamicReadDepth;
    private readonly Dictionary<object, int> _remoteSchemaVersionsByType = [];
    private readonly Config _config;
    private long _totalAcceptedSchemaVersions;
    private int _anonymousUnboundSchemaVersions;
    internal long _remainingGraphMemoryBytes;
    internal long _remainingUnbackedContainerItems;

    public ReadContext(
        ByteReader reader,
        TypeResolver typeResolver,
        Config config)
    {
        ArgumentNullException.ThrowIfNull(config);

        Reader = reader;
        TypeResolver = typeResolver;
        TrackRef = config.TrackRef;
        Compatible = config.Compatible;
        CheckStructVersion = config.CheckStructVersion;
        RefReader = new RefReader();
        _maxDynamicReadDepth = config.MaxDepth;
        _remainingDynamicReadDepth = _maxDynamicReadDepth;
        _config = config;
    }

    public ByteReader Reader { get; private set; }

    public TypeResolver TypeResolver { get; }

    public bool TrackRef { get; }

    public bool Compatible { get; }

    public bool CheckStructVersion { get; }

    /// <summary>
    /// Low-level reference table reader used by generated and concrete serializers.
    /// </summary>
    public RefReader RefReader { get; }

    /// <summary>
    /// Reserves estimated graph memory for the current root deserialization.
    /// </summary>
    /// <remarks>
    /// Serializer owners compute owner-specific formulas and pass raw bytes here. This
    /// accounting does not replace byte-availability checks before backing allocation.
    /// </remarks>
    [MethodImpl(MethodImplOptions.AggressiveInlining)]
    public void ReserveGraphMemory(long bytes)
    {
        long remaining = _remainingGraphMemoryBytes - bytes;
        // Failed root reads reset this context, so keep the common valid reserve to one subtract and
        // one store; invalid or exceeded reserves repair nothing and throw from the cold path.
        _remainingGraphMemoryBytes = remaining;
        if ((bytes | remaining) < 0)
        {
            ThrowInvalidGraphMemoryReserve(bytes, remaining + bytes);
            return;
        }
    }

    [MethodImpl(MethodImplOptions.AggressiveInlining)]
    public void ReserveGraphMemory(int bytes)
    {
        long remaining = _remainingGraphMemoryBytes - bytes;
        _remainingGraphMemoryBytes = remaining;
        if (((long)bytes | remaining) < 0)
        {
            ThrowInvalidGraphMemoryReserve(bytes, remaining + bytes);
            return;
        }
    }

    [MethodImpl(MethodImplOptions.AggressiveInlining)]
    public void ReserveGraphMemory(uint bytes)
    {
        long remaining = _remainingGraphMemoryBytes - bytes;
        _remainingGraphMemoryBytes = remaining;
        if (remaining < 0)
        {
            ThrowInvalidGraphMemoryReserve(bytes, remaining + bytes);
            return;
        }
    }

    [MethodImpl(MethodImplOptions.NoInlining)]
    private void ThrowInvalidGraphMemoryReserve(long bytes, long remaining)
    {
        if (bytes < 0)
        {
            throw new InvalidDataException("graph memory estimate overflows");
        }

        throw new InvalidDataException(
            $"estimated graph memory request {bytes} bytes exceeds MaxGraphMemoryBytes remaining budget {remaining} bytes out of effective limit {_config.MaxGraphMemoryBytes} bytes");
    }

    [MethodImpl(MethodImplOptions.AggressiveInlining)]
    internal void CheckUnbackedContainerAllocation(int count)
    {
        long requiredReadable = count - _remainingUnbackedContainerItems;
        if (requiredReadable > 0)
        {
            Reader.CheckBound((int)requiredReadable);
        }
    }

    [MethodImpl(MethodImplOptions.AggressiveInlining)]
    internal void SettleUnbackedContainerItems(int items, int bytesRead)
    {
        int unbackedItems = items - bytesRead;
        if (unbackedItems <= 0)
        {
            return;
        }

        long remaining = _remainingUnbackedContainerItems - unbackedItems;
        _remainingUnbackedContainerItems = remaining;
        if (remaining < 0)
        {
            ThrowUnbackedContainerLimit();
        }
    }

    [MethodImpl(MethodImplOptions.NoInlining)]
    private void ThrowUnbackedContainerLimit()
    {
        throw new InvalidDataException(
            $"count-driven container work exceeds MaxUnbackedContainerItems {_config.MaxUnbackedContainerItems}");
    }

    internal void ResetFor(ByteReader reader)
    {
        Reader = reader;
        Reset();
    }

    internal CheckedTypeMeta? GetTypeMetaRef(int index)
    {
        if (index < 0)
        {
            return null;
        }

        if (index == 0)
        {
            return _hasFirstTypeMetaRef ? _firstTypeMetaRef : null;
        }

        return _typeMetaRefs.Get(index - 1);
    }

    internal void StoreTypeMetaRef(CheckedTypeMeta typeMeta, int index)
    {
        if (index < 0)
        {
            throw new InvalidDataException("negative type meta index");
        }

        if (index == 0)
        {
            _firstTypeMetaRef = typeMeta;
            _hasFirstTypeMetaRef = true;
            return;
        }

        if (!_hasFirstTypeMetaRef)
        {
            throw new InvalidDataException(
                $"type meta index gap: index={index}, missing index 0");
        }

        int listIndex = index - 1;
        if (listIndex == _typeMetaRefs.Count)
        {
            _typeMetaRefs.Add(typeMeta);
            return;
        }

        if (listIndex < _typeMetaRefs.Count)
        {
            _typeMetaRefs.Set(listIndex, typeMeta);
            return;
        }

        throw new InvalidDataException(
            $"type meta index gap: index={index}, count={_typeMetaRefs.Count + 1}");
    }

    internal bool TryGetTypeMetaByHash(ulong headerHash, out CheckedTypeMeta typeMeta)
    {
        // This map is the sole accepted remote-metadata owner. Entries are published only after
        // cold validation and limit checks. A hit therefore skips parsing, validation, and
        // accounting; exact-local metadata uses its local concrete owner without cache publish.
        if (_typeMetasByHash.TryGetValue(headerHash, out CheckedTypeMeta? cached) &&
            cached is not null)
        {
            typeMeta = cached;
            return true;
        }

        typeMeta = null!;
        return false;
    }

    internal CheckedTypeMeta StoreRemoteTypeMeta(
        ulong headerHash,
        TypeMeta typeMeta,
        TypeInfo? owner,
        Type? targetType = null,
        TypeMeta? adaptedTypeMeta = null,
        bool isAnonymousSkip = false)
    {
        if (_typeMetasByHash.TryGetValue(headerHash, out CheckedTypeMeta? cached) &&
            cached is not null)
        {
            if (targetType is not null && adaptedTypeMeta is not null)
            {
                TryCacheTargetAdaptation(cached, targetType, adaptedTypeMeta);
            }

            return cached;
        }

        if (typeMeta.IdentityKind == IdentityKind.Unbound && (isAnonymousSkip || targetType is null))
        {
            CheckedTypeMeta anonChecked = new(typeMeta, owner: null);
            if (_anonymousUnboundSchemaVersions < _config.MaxSchemaVersionsPerType)
            {
                _typeMetasByHash.Set(headerHash, anonChecked);
                _anonymousUnboundSchemaVersions++;
            }

            return anonChecked;
        }

        object? typeKey = TypeMetaCacheKey(typeMeta, targetType);
        CheckedTypeMeta checkedTypeMeta = new(typeMeta, owner, targetType, adaptedTypeMeta);
        // Full caches still decode valid metadata; only the root reference table retains it.
        if (typeKey is not null)
        {
            _typeMetasByHash.Set(headerHash, checkedTypeMeta);
            RecordRemoteTypeMetaVersion(typeKey);
        }

        return checkedTypeMeta;
    }

    internal void TryCacheTargetAdaptation(
        CheckedTypeMeta checkedTypeMeta,
        Type targetType,
        TypeMeta adaptedTypeMeta)
    {
        if (checkedTypeMeta.IsSharedLocal)
        {
            return;
        }

        if (checkedTypeMeta.TypeMeta.IdentityKind == IdentityKind.Unbound)
        {
            object? typeKey = TypeMetaCacheKey(checkedTypeMeta.TypeMeta, targetType);
            if (typeKey is null)
            {
                return;
            }

            checkedTypeMeta.StoreAdapted(targetType, adaptedTypeMeta);
            RecordRemoteTypeMetaVersion(typeKey);
            return;
        }

        checkedTypeMeta.StoreAdapted(targetType, adaptedTypeMeta);
    }

    [System.Runtime.CompilerServices.MethodImpl(System.Runtime.CompilerServices.MethodImplOptions.NoInlining)]
    private object? TypeMetaCacheKey(TypeMeta typeMeta, Type? targetType = null)
    {
        object typeKey;
        if (typeMeta.IdentityKind == IdentityKind.ByName)
        {
            typeKey = $"{typeMeta.NamespaceName.Value}\0{typeMeta.TypeName.Value}";
        }
        else if (typeMeta.IdentityKind == IdentityKind.ById && typeMeta.UserTypeId.HasValue)
        {
            typeKey = typeMeta.UserTypeId.Value;
        }
        else if (typeMeta.IdentityKind == IdentityKind.Unbound && targetType is not null)
        {
            typeKey = targetType;
        }
        else
        {
            throw new InvalidDataException("remote metadata is missing type identity");
        }
        bool hasTypeKey =
            _remoteSchemaVersionsByType.TryGetValue(typeKey, out int versionsForType);
        if (!hasTypeKey &&
            _remoteSchemaVersionsByType.Count >= MaxRemoteTypeMetaKeys)
        {
            return null;
        }

        int maxSchemaVersionsPerType = _config.MaxSchemaVersionsPerType;
        if (versionsForType >= maxSchemaVersionsPerType)
        {
            return null;
        }

        long acceptedTypeCount = !hasTypeKey
            ? _remoteSchemaVersionsByType.Count + 1
            : _remoteSchemaVersionsByType.Count;
        int maxAverageSchemaVersionsPerType = _config.MaxAverageSchemaVersionsPerType;
        if (_totalAcceptedSchemaVersions >= MinRemoteTypeMetaVersions &&
            _totalAcceptedSchemaVersions / acceptedTypeCount >= maxAverageSchemaVersionsPerType)
        {
            return null;
        }

        return typeKey;
    }

    private void RecordRemoteTypeMetaVersion(object typeKey)
    {
        _remoteSchemaVersionsByType.TryGetValue(typeKey, out int versionsForType);
        _remoteSchemaVersionsByType[typeKey] = versionsForType + 1;
        _totalAcceptedSchemaVersions++;
    }

    internal MetaString? GetReadMetaString(int index)
    {
        return index >= 0 && index < _readMetaStrings.Count ? _readMetaStrings[index] : null;
    }

    internal void AppendReadMetaString(MetaString value)
    {
        _readMetaStrings.Add(value);
    }

    internal TypeMeta ReadTypeMeta()
    {
        if (TryReadTypeMetaRef(out int index, out CheckedTypeMeta checkedTypeMeta))
        {
            return checkedTypeMeta.TypeMeta;
        }

        ulong header = Reader.ReadUInt64();
        ulong headerHash = header >> TypeMetaConstants.TypeMetaHashShift;
        if (TryGetTypeMetaByHash(headerHash, out checkedTypeMeta))
        {
            // Header-cache hits intentionally skip without rehashing. Entries reach this cache only
            // after successful TypeMeta body validation. Do not add body/hash/schema-limit/exact-local
            // checks here; the miss path owns them before cache publish.
            TypeMeta.SkipBody(Reader, header);
            StoreTypeMetaRef(checkedTypeMeta, index);
            return checkedTypeMeta.TypeMeta;
        }

        Reader.MoveBack(sizeof(ulong));
        TypeMeta typeMeta = DecodeTypeMeta();
        if (TypeResolver.TryGetLocalTypeInfo(typeMeta, out TypeInfo exactLocal) &&
            exactLocal.HasWireTypeMeta)
        {
            TypeInfo.TypeMetaCacheEntry local = exactLocal.GetTypeMetaCacheEntry(TrackRef);
            // DecodeTypeMeta validated this first miss. The 52-bit hash alone selects the local
            // schema identity; do not compare the encoded body or publish a local hit remotely.
            if (local.HeaderHash == typeMeta.HeaderHash)
            {
                checkedTypeMeta = local.CheckedTypeMeta;
                typeMeta = checkedTypeMeta.TypeMeta;
            }
            else
            {
                // A local id/name lookup alone does not authorize the received wire kind or shape.
                // Only TypeResolver may bind a concrete owner after its full policy validation.
                checkedTypeMeta = StoreRemoteTypeMeta(typeMeta.HeaderHash, typeMeta, owner: null);
            }
        }
        else
        {
            checkedTypeMeta = StoreRemoteTypeMeta(
                typeMeta.HeaderHash,
                typeMeta,
                owner: null,
                isAnonymousSkip: typeMeta.IdentityKind == IdentityKind.Unbound);
        }
        StoreTypeMetaRef(checkedTypeMeta, index);
        return checkedTypeMeta.TypeMeta;
    }

    internal bool TryReadTypeMetaRef(out int index, out CheckedTypeMeta typeMeta)
    {
        uint indexMarker = Reader.ReadVarUInt32();
        bool isRef = (indexMarker & 1) == 1;
        index = checked((int)(indexMarker >> 1));
        if (isRef)
        {
            CheckedTypeMeta? cached = GetTypeMetaRef(index);
            if (cached is null)
            {
                throw new InvalidDataException($"unknown type meta ref index {index}");
            }

            typeMeta = cached;
            return true;
        }

        typeMeta = null!;
        return false;
    }

    [System.Runtime.CompilerServices.MethodImpl(System.Runtime.CompilerServices.MethodImplOptions.NoInlining)]
    internal TypeMeta DecodeTypeMeta()
    {
        return TypeMeta.Decode(Reader, _config.MaxTypeFields, _config.MaxTypeMetaBytes, _config.MaxDepth);
    }

    internal void StoreTypeMeta(Type type, TypeMeta typeMeta)
    {
        ulong typeKey = TypeMapKey.Get(type);
        if (_cachedTypeMetaType == type && ReferenceEquals(_cachedTypeMeta, typeMeta))
        {
            return;
        }

        if (ReferenceEquals(_typeMetaType, type))
        {
            if (ReferenceEquals(_typeMeta, typeMeta))
            {
                _cachedTypeMetaType = type;
                _cachedTypeMeta = typeMeta;
                return;
            }

            _typeMeta = typeMeta;
            _cachedTypeMetaType = type;
            _cachedTypeMeta = typeMeta;
            return;
        }

        if (_typeMetaType is null)
        {
            _typeMetaType = type;
            _typeMeta = typeMeta;
            _cachedTypeMetaType = type;
            _cachedTypeMeta = typeMeta;
            return;
        }

        if (_typeMetaByType is null)
        {
            _typeMetaByType = new UInt64Map<TypeMeta>();
            if (_typeMeta is not null)
            {
                _typeMetaByType.Set(TypeMapKey.Get(_typeMetaType!), _typeMeta);
            }
        }
        else if (_typeMetaByType.TryGetValue(typeKey, out TypeMeta? existing) &&
                 ReferenceEquals(existing, typeMeta))
        {
            _cachedTypeMetaType = type;
            _cachedTypeMeta = typeMeta;
            return;
        }

        _typeMetaByType.Set(typeKey, typeMeta);
        _cachedTypeMetaType = type;
        _cachedTypeMeta = typeMeta;
    }

    public TypeMeta? GetTypeMeta<T>()
    {
        return GetTypeMeta(typeof(T));
    }

    private TypeMeta? GetTypeMeta(Type type)
    {
        ulong typeKey = TypeMapKey.Get(type);
        if (_cachedTypeMetaType == type && _cachedTypeMeta is not null)
        {
            return _cachedTypeMeta;
        }

        if (ReferenceEquals(_typeMetaType, type) &&
            _typeMeta is not null)
        {
            _cachedTypeMetaType = type;
            _cachedTypeMeta = _typeMeta;
            return _typeMeta;
        }

        if (_typeMetaByType is null ||
            !_typeMetaByType.TryGetValue(typeKey, out TypeMeta? typeMeta) ||
            typeMeta is null)
        {
            return null;
        }

        _cachedTypeMetaType = type;
        _cachedTypeMeta = typeMeta;
        return typeMeta;
    }

    internal void SetReadTypeInfo(Type type, TypeInfo typeInfo)
    {
        _readTypeInfoByType.Set(TypeMapKey.Get(type), typeInfo);
    }

    internal TypeInfo? GetReadTypeInfo(Type type)
    {
        return _readTypeInfoByType.TryGetValue(TypeMapKey.Get(type), out TypeInfo? typeInfo) ? typeInfo : null;
    }

    internal void ClearReadTypeInfo(Type type)
    {
        _readTypeInfoByType.Remove(TypeMapKey.Get(type));
    }

    [MethodImpl(MethodImplOptions.AggressiveInlining)]
    internal void IncreaseReadDepth()
    {
        // Keep a countdown so the successful nested hot path needs one state load/store and a
        // sign check. Failed roots retain the negative value until root-owned reset restores it.
        int remaining = _remainingDynamicReadDepth - 1;
        _remainingDynamicReadDepth = remaining;
        if (remaining < 0)
        {
            ThrowReadDepthExceeded(_maxDynamicReadDepth - remaining);
        }
    }

    [MethodImpl(MethodImplOptions.NoInlining)]
    private void ThrowReadDepthExceeded(int depth)
    {
        throw new InvalidDataException(
            $"maximum dynamic object nesting depth ({_maxDynamicReadDepth}) exceeded. current depth: {depth}");
    }

    [MethodImpl(MethodImplOptions.AggressiveInlining)]
    internal void DecreaseReadDepth()
    {
        _remainingDynamicReadDepth += 1;
    }

    internal int CurrentReadDepth => _maxDynamicReadDepth - _remainingDynamicReadDepth;

    internal void ResetReadDepth()
    {
        _remainingDynamicReadDepth = _maxDynamicReadDepth;
    }

    internal void Reset()
    {
        RefReader.Reset();
        _typeMetaType = null;
        _typeMeta = null;
        // Empty keys prevent stale lookup; retained values are bounded by reusable table capacity.
        _typeMetaByType?.ClearKeys();
        _readTypeInfoByType.ClearKeys();
        _cachedTypeMetaType = null;
        _cachedTypeMeta = null;
        ResetReadDepth();
        _firstTypeMetaRef = null;
        _hasFirstTypeMetaRef = false;
        _typeMetaRefs.Clear();
        _readMetaStrings.Clear();
        _remainingUnbackedContainerItems = 0;
    }
}
