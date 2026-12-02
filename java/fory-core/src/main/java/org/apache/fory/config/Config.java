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

package org.apache.fory.config;

import java.io.Serializable;
import java.util.Objects;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.ConcurrentMap;
import java.util.concurrent.atomic.AtomicInteger;
import org.apache.fory.Fory;
import org.apache.fory.meta.MetaCompressor;
import org.apache.fory.serializer.Serializer;
import org.apache.fory.serializer.TimeSerializers;
import org.apache.fory.util.Preconditions;

/** Config for fory, all {@link Fory} related config can be found here. */
@SuppressWarnings({"rawtypes"})
public class Config implements Serializable {
  private final String name;
  private final boolean xlang;
  private final boolean trackingRef;
  private final boolean stringRefIgnored;
  private final boolean timeRefIgnored;
  private final boolean copyRef;
  private final boolean codeGenEnabled;
  private final boolean checkClassVersion;
  private final boolean compatible;
  private final boolean checkJdkClassSerializable;
  private final Class<? extends Serializer> defaultJDKStreamSerializerType;
  private final boolean compressString;
  private final boolean writeNumUtf16BytesForUtf8Encoding;
  private final boolean compressInt;
  private final boolean compressLong;
  private final Int64Encoding longEncoding;
  private final boolean compressIntArray;
  private final boolean compressLongArray;
  private final boolean requireClassRegistration;
  private final boolean suppressClassRegistrationWarnings;
  private final boolean registerGuavaTypes;
  private final boolean metaShareEnabled;
  private final boolean scopedMetaShareEnabled;
  private final MetaCompressor metaCompressor;
  private final boolean asyncCompilationEnabled;
  private final boolean deserializeUnknownClass;
  private final boolean deserializeUnknownClassExplicitlyEnabled;
  private transient int configHash;
  private final UnknownEnumValueStrategy unknownEnumValueStrategy;
  private final boolean serializeEnumByName;
  private final int bufferSizeLimitBytes;
  private final int maxDepth;
  private final int maxTypeFields;
  private final int maxTypeMetaBytes;
  private final int maxSchemaVersionsPerType;
  private final int maxAverageSchemaVersionsPerType;
  private final long maxGraphMemoryBytes;
  private final int maxUnbackedContainerItems;
  private final float mapRefLoadFactor;
  private final boolean forVirtualThread;

  public Config(ForyBuilder builder) {
    name = builder.name;
    xlang = builder.xlang;
    trackingRef = builder.trackingRef;
    stringRefIgnored = !trackingRef || builder.stringRefIgnored;
    timeRefIgnored = !trackingRef || builder.timeRefIgnored;
    copyRef = builder.copyRef;
    compressString = builder.compressString;
    writeNumUtf16BytesForUtf8Encoding = builder.writeNumUtf16BytesForUtf8Encoding;
    compressInt = builder.compressInt;
    longEncoding = builder.longEncoding;
    compressLong = longEncoding != Int64Encoding.FIXED;
    compressIntArray = builder.compressIntArray;
    compressLongArray = builder.compressLongArray;
    requireClassRegistration = builder.requireClassRegistration;
    suppressClassRegistrationWarnings = builder.suppressClassRegistrationWarnings;
    registerGuavaTypes = builder.registerGuavaTypes;
    codeGenEnabled =
        Objects.requireNonNull(builder.codeGenEnabled, "ForyBuilder.finish must resolve codegen");
    checkClassVersion = builder.checkClassVersion;
    compatible = builder.isCompatible();
    checkJdkClassSerializable = builder.checkJdkClassSerializable;
    defaultJDKStreamSerializerType = builder.defaultJDKStreamSerializerType;
    metaShareEnabled = builder.metaShareEnabled;
    scopedMetaShareEnabled = builder.scopedMetaShareEnabled;
    metaCompressor = builder.metaCompressor;
    deserializeUnknownClass = builder.deserializeUnknownClass;
    deserializeUnknownClassExplicitlyEnabled = builder.deserializeUnknownClassExplicitlyEnabled;
    if (deserializeUnknownClass) {
      Preconditions.checkArgument(
          metaShareEnabled || compatible,
          "Configuration error: deserializeUnknownClass=true requires either "
              + "metaShareEnabled=true to access type information OR compatibility mode enabled "
              + "to automatically resolve class schemas.");
    }
    asyncCompilationEnabled = builder.asyncCompilationEnabled;
    unknownEnumValueStrategy = builder.unknownEnumValueStrategy;
    serializeEnumByName = builder.serializeEnumByName;
    bufferSizeLimitBytes = builder.bufferSizeLimitBytes;
    maxDepth = builder.maxDepth;
    maxTypeFields = builder.maxTypeFields;
    maxTypeMetaBytes = builder.maxTypeMetaBytes;
    maxSchemaVersionsPerType = builder.maxSchemaVersionsPerType;
    maxAverageSchemaVersionsPerType = builder.maxAverageSchemaVersionsPerType;
    maxGraphMemoryBytes = builder.maxGraphMemoryBytes;
    maxUnbackedContainerItems = builder.maxUnbackedContainerItems;
    mapRefLoadFactor = builder.mapRefLoadFactor;
    forVirtualThread = builder.forVirtualThread;
  }

  /** Returns the name for Fory serialization. */
  public String getName() {
    return name;
  }

  public boolean isXlang() {
    return xlang;
  }

  public boolean trackingRef() {
    return trackingRef;
  }

  /**
   * Returns true if copy value by ref, and false copy by value.
   *
   * <p>If this option is false, shared reference will be copied into different object, and circular
   * reference copy will raise stack overflow exception.
   *
   * <p>If this option is enabled, the copy performance will be slower.
   */
  public boolean copyRef() {
    return copyRef;
  }

  public boolean isStringRefIgnored() {
    return stringRefIgnored;
  }

  /** ignore Enum Deserialize array out of bounds return null. */
  public boolean deserializeUnknownEnumValueAsNull() {
    return unknownEnumValueStrategy == UnknownEnumValueStrategy.RETURN_NULL;
  }

  public UnknownEnumValueStrategy getUnknownEnumValueStrategy() {
    return unknownEnumValueStrategy;
  }

  /** deserialize and serialize enum by name. */
  public boolean serializeEnumByName() {
    return serializeEnumByName;
  }

  /**
   * Whether ignore reference tracking of all time types registered in {@link TimeSerializers} and
   * subclasses of those types when ref tracking is enabled.
   *
   * <p>If ignored, ref tracking of every time type can be enabled by invoke {@link
   * Fory#registerSerializer(Class, Serializer)}, ex:
   *
   * <pre>
   *   fory.registerSerializer(Date.class, new DateSerializer(fory.getConfig(), true));
   * </pre>
   *
   * <p>Note that enabling ref tracking should happen before serializer codegen of any types which
   * contains time fields. Otherwise, those fields will still skip ref tracking.
   */
  public boolean isTimeRefIgnored() {
    return timeRefIgnored;
  }

  public boolean checkClassVersion() {
    return checkClassVersion;
  }

  /** Returns whether class schema compatibility mode is enabled. */
  public boolean isCompatible() {
    return compatible;
  }

  public boolean checkJdkClassSerializable() {
    return checkJdkClassSerializable;
  }

  public boolean compressString() {
    return compressString;
  }

  public boolean writeNumUtf16BytesForUtf8Encoding() {
    return writeNumUtf16BytesForUtf8Encoding;
  }

  public boolean compressInt() {
    return compressInt;
  }

  public boolean compressLong() {
    return compressLong;
  }

  /** Returns long encoding. */
  public Int64Encoding longEncoding() {
    return longEncoding;
  }

  public boolean compressIntArray() {
    return compressIntArray;
  }

  public boolean compressLongArray() {
    return compressLongArray;
  }

  public int bufferSizeLimitBytes() {
    return bufferSizeLimitBytes;
  }

  public boolean requireClassRegistration() {
    return requireClassRegistration;
  }

  /**
   * Whether suppress class registration warnings. The warnings can be used for security audit, but
   * may be annoying.
   */
  public boolean suppressClassRegistrationWarnings() {
    return suppressClassRegistrationWarnings;
  }

  public boolean registerGuavaTypes() {
    return registerGuavaTypes;
  }

  /**
   * Returns default serializer type for class which implements jdk serialization method such as
   * `writeObject/readObject`.
   */
  public Class<? extends Serializer> getDefaultJDKStreamSerializerType() {
    return defaultJDKStreamSerializerType;
  }

  public boolean isMetaShareEnabled() {
    return metaShareEnabled;
  }

  /**
   * Scoped meta share focuses on a single serialization process. Metadata created or identified
   * during this process is exclusive to it and is not shared with by other serializations.
   */
  public boolean isScopedMetaShareEnabled() {
    return scopedMetaShareEnabled;
  }

  /**
   * Returns a {@link MetaCompressor} to compress class metadata such as field names and types. The
   * returned {@link MetaCompressor} should be thread safe.
   */
  public MetaCompressor getMetaCompressor() {
    return metaCompressor;
  }

  /**
   * Whether deserialize/skip data of un-existed class. If not enabled, an exception will be thrown
   * if class not exist.
   */
  public boolean deserializeUnknownClass() {
    return deserializeUnknownClass;
  }

  /**
   * Returns true only when {@link ForyBuilder#withDeserializeUnknownClass(boolean)} was explicitly
   * enabled by the caller. Dynamic {@code Any} / untyped root reads reject {@code UNBOUND} structs
   * unless this explicit opt-in is enabled.
   */
  public boolean isDeserializeUnknownClassExplicitlyEnabled() {
    return deserializeUnknownClassExplicitlyEnabled;
  }

  /**
   * Whether JIT is enabled.
   *
   * @see #isAsyncCompilationEnabled
   */
  public boolean isCodeGenEnabled() {
    return codeGenEnabled;
  }

  /**
   * Whether enable async compilation. If enabled, serialization will use interpreter mode
   * serialization first and switch to jit serialization after async serializer jit for a class \ is
   * finished.
   */
  public boolean isAsyncCompilationEnabled() {
    return asyncCompilationEnabled;
  }

  /** Returns max depth for deserialization, when depth exceeds, an exception will be thrown. */
  public int maxDepth() {
    return maxDepth;
  }

  /** Returns the maximum number of fields accepted in one received struct TypeDef. */
  public int maxTypeFields() {
    return maxTypeFields;
  }

  /** Returns the maximum body size accepted for one received TypeDef. */
  public int maxTypeMetaBytes() {
    return maxTypeMetaBytes;
  }

  /** Returns the maximum cached remote metadata versions for one logical type. */
  public int maxSchemaVersionsPerType() {
    return maxSchemaVersionsPerType;
  }

  /** Returns the maximum average cached remote metadata versions across logical types. */
  public int maxAverageSchemaVersionsPerType() {
    return maxAverageSchemaVersionsPerType;
  }

  /** Returns the approximate root-operation graph-memory gate in bytes. */
  public long maxGraphMemoryBytes() {
    return maxGraphMemoryBytes;
  }

  /** Returns the root-operation allowance for container items not backed by input bytes. */
  public int maxUnbackedContainerItems() {
    return maxUnbackedContainerItems;
  }

  /** Returns loadFactor of MacRef's writtenObjects. */
  public float mapRefLoadFactor() {
    return mapRefLoadFactor;
  }

  public boolean forVirtualThread() {
    return forVirtualThread;
  }

  @Override
  public boolean equals(Object o) {
    if (this == o) {
      return true;
    }
    if (o == null || getClass() != o.getClass()) {
      return false;
    }
    Config config = (Config) o;
    return Objects.equals(name, config.name)
        && trackingRef == config.trackingRef
        && mapRefLoadFactor == config.mapRefLoadFactor
        && stringRefIgnored == config.stringRefIgnored
        && timeRefIgnored == config.timeRefIgnored
        && copyRef == config.copyRef
        && codeGenEnabled == config.codeGenEnabled
        && checkClassVersion == config.checkClassVersion
        && checkJdkClassSerializable == config.checkJdkClassSerializable
        && compressString == config.compressString
        && writeNumUtf16BytesForUtf8Encoding == config.writeNumUtf16BytesForUtf8Encoding
        && compressInt == config.compressInt
        && compressLong == config.compressLong
        && compressIntArray == config.compressIntArray
        && compressLongArray == config.compressLongArray
        && bufferSizeLimitBytes == config.bufferSizeLimitBytes
        && requireClassRegistration == config.requireClassRegistration
        && suppressClassRegistrationWarnings == config.suppressClassRegistrationWarnings
        && registerGuavaTypes == config.registerGuavaTypes
        && metaShareEnabled == config.metaShareEnabled
        && scopedMetaShareEnabled == config.scopedMetaShareEnabled
        && Objects.equals(metaCompressor, config.metaCompressor)
        && asyncCompilationEnabled == config.asyncCompilationEnabled
        && deserializeUnknownClass == config.deserializeUnknownClass
        && deserializeUnknownClassExplicitlyEnabled
            == config.deserializeUnknownClassExplicitlyEnabled
        && xlang == config.xlang
        && compatible == config.compatible
        && maxTypeFields == config.maxTypeFields
        && maxTypeMetaBytes == config.maxTypeMetaBytes
        && maxSchemaVersionsPerType == config.maxSchemaVersionsPerType
        && maxAverageSchemaVersionsPerType == config.maxAverageSchemaVersionsPerType
        && maxGraphMemoryBytes == config.maxGraphMemoryBytes
        && maxUnbackedContainerItems == config.maxUnbackedContainerItems
        && Objects.equals(defaultJDKStreamSerializerType, config.defaultJDKStreamSerializerType)
        && longEncoding == config.longEncoding
        && forVirtualThread == config.forVirtualThread;
  }

  @Override
  public int hashCode() {
    return Objects.hash(
        name,
        xlang,
        mapRefLoadFactor,
        trackingRef,
        stringRefIgnored,
        timeRefIgnored,
        copyRef,
        codeGenEnabled,
        checkClassVersion,
        compatible,
        checkJdkClassSerializable,
        defaultJDKStreamSerializerType,
        compressString,
        writeNumUtf16BytesForUtf8Encoding,
        compressInt,
        compressLong,
        longEncoding,
        compressIntArray,
        compressLongArray,
        bufferSizeLimitBytes,
        requireClassRegistration,
        suppressClassRegistrationWarnings,
        registerGuavaTypes,
        maxTypeFields,
        maxTypeMetaBytes,
        maxSchemaVersionsPerType,
        maxAverageSchemaVersionsPerType,
        maxGraphMemoryBytes,
        maxUnbackedContainerItems,
        metaShareEnabled,
        scopedMetaShareEnabled,
        metaCompressor,
        asyncCompilationEnabled,
        deserializeUnknownClass,
        deserializeUnknownClassExplicitlyEnabled,
        forVirtualThread);
  }

  private static final AtomicInteger counter = new AtomicInteger(0);
  // Different config instance with equality will be hold only one instance, no memory
  // leak will happen.
  private static final ConcurrentMap<Config, Integer> configIdMap = new ConcurrentHashMap<>();

  public int getConfigHash() {
    if (configHash == 0) {
      configHash = configIdMap.computeIfAbsent(this, k -> counter.incrementAndGet());
    }
    return configHash;
  }
}
