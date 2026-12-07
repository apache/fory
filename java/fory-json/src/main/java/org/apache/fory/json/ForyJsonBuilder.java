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

package org.apache.fory.json;

import java.util.ArrayList;
import java.util.EnumSet;
import java.util.IdentityHashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import org.apache.fory.json.annotation.JsonByteArray;
import org.apache.fory.json.annotation.JsonLenient;
import org.apache.fory.json.annotation.JsonMixin;
import org.apache.fory.json.annotation.JsonProperty.Include;
import org.apache.fory.json.annotation.JsonProperty.NullHandling;
import org.apache.fory.json.codec.JsonValueCodec;
import org.apache.fory.json.codec.ObjectCodec;
import org.apache.fory.json.resolver.CodecRegistry;
import org.apache.fory.platform.AndroidSupport;
import org.apache.fory.platform.GraalvmSupport;

/**
 * Configures and creates an immutable, thread-safe {@link ForyJson} facade.
 *
 * <p>The builder owns mutable registration state. {@link #build()} snapshots that registry through
 * the created JSON runtime, so later builder registrations do not mutate an existing runtime.
 * Generated object codecs are independently compiled for the concrete String writer, UTF-8 writer,
 * Latin1 reader, UTF16 reader, and UTF-8 reader paths; asynchronous compilation controls when those
 * path-specific replacements are installed, not codec semantics.
 *
 * <p>Defaults omit null object fields, enable code generation and asynchronous compilation where
 * supported, use JavaBean property discovery, use {@link PropertyNamingStrategy#LOWER_CAMEL_CASE},
 * snapshot the current thread context class loader, allow a nesting depth of 20, cache up to 8192
 * common field names in each reader, use twice the available processors as the pooled-state
 * concurrency level, apply a fixed 128 MiB graph-memory gate to each root read, retain writer
 * buffers up to 2 MiB, and install no custom type checker. Field mode disables getter and setter
 * discovery but continues to discover eligible instance fields across the class hierarchy.
 */
public final class ForyJsonBuilder {
  private Include defaultPropertyInclusion = Include.NON_NULL;
  private NullHandling onNullRead = NullHandling.SET;
  private NullHandling onContentNullRead = NullHandling.SET;
  private boolean writeLongAsString;
  private boolean escapeNonAscii;
  private boolean allowUnpairedSurrogates;
  private boolean failOnMissingRequiredProperties;
  private boolean failOnDuplicateProperties;
  private final EnumSet<JsonLenient.Feature> lenientRead =
      EnumSet.noneOf(JsonLenient.Feature.class);
  private JsonByteArray.Format byteArrayFormat = JsonByteArray.Format.BASE64;
  private boolean codegenEnabled = true;
  private boolean asyncCompilationEnabled = true;
  private boolean propertyDiscoveryEnabled = true;
  private PropertyNamingStrategy propertyNamingStrategy = PropertyNamingStrategy.LOWER_CAMEL_CASE;
  private ClassLoader classLoader;
  private int maxDepth = ForyJson.DEFAULT_MAX_DEPTH;
  private int maxCachedFieldNames = ForyJson.DEFAULT_MAX_CACHED_FIELD_NAMES;
  private long maxGraphMemoryBytes = ForyJson.DEFAULT_MAX_GRAPH_MEMORY_BYTES;
  private int concurrencyLevel = Math.max(1, Runtime.getRuntime().availableProcessors() * 2);
  private int bufferSizeLimitBytes = 2 * 1024 * 1024;
  private JsonTypeChecker typeChecker;
  private final CodecRegistry codecRegistry = new CodecRegistry();
  private final Map<Class<?>, Class<?>> mixins = new IdentityHashMap<>();
  private final List<ForyJsonModule> modules = new ArrayList<>();
  private final IdentityHashMap<ForyJsonModule, Boolean> moduleIdentities = new IdentityHashMap<>();

  ForyJsonBuilder() {}

  /**
   * Sets the default property inclusion to {@code ALWAYS} when true or {@code NON_NULL} when false.
   *
   * <p>This method and {@link #defaultPropertyInclusion(Include)} update the same setting; the last
   * call wins. Explicit property inclusion overrides the default.
   */
  public ForyJsonBuilder writeNullFields(boolean writeNullFields) {
    defaultPropertyInclusion = writeNullFields ? Include.ALWAYS : Include.NON_NULL;
    return this;
  }

  /**
   * Sets inclusion for properties without an explicit property or class inclusion policy.
   *
   * <p>The default is {@code NON_NULL}. {@code NON_EMPTY} additionally omits empty CharSequence
   * values, arrays, collections, maps, and absent JDK Optional values, plus None and supported
   * strict Scala collections when the Scala module is installed. Root values and container entries
   * are not filtered. Built-in Java empty checks bypass codecs; other values use the selected
   * codec's {@code isEmpty}, whose default is false. Kotlin properties follow this policy even when
   * omission changes the value restored by a constructor default or causes a missing-property read
   * failure. Other language models may retain properties needed for reconstruction.
   *
   * <p>{@link Include#NON_DEFAULT} is rejected here: default omission requires explicit property
   * authorization through {@link org.apache.fory.json.annotation.JsonProperty#include()} or class
   * authorization through {@link org.apache.fory.json.annotation.JsonInclude}. The caller must
   * confirm stable defaults, side-effect-safe evaluation, and equivalent missing-field recovery.
   *
   * @throws IllegalArgumentException if inclusion is {@code DEFAULT} or {@code NON_DEFAULT}
   * @throws NullPointerException if inclusion is null
   */
  public ForyJsonBuilder defaultPropertyInclusion(Include inclusion) {
    Objects.requireNonNull(inclusion, "inclusion");
    if (inclusion == Include.DEFAULT) {
      throw new IllegalArgumentException("Default property inclusion must be concrete");
    }
    if (inclusion == Include.NON_DEFAULT) {
      throw new IllegalArgumentException(
          "NON_DEFAULT requires explicit @JsonProperty or @JsonInclude authorization on the model");
    }
    defaultPropertyInclusion = inclusion;
    return this;
  }

  /**
   * Sets the default handling of explicit JSON null property values. Defaults to {@code SET}.
   * Property {@link org.apache.fory.json.annotation.JsonProperty#onNullRead()} overrides it. {@code
   * SKIP} preserves the current field value or existing missing-creator-argument behavior; it does
   * not fabricate defaults. Root null values and writing are unaffected.
   *
   * @throws IllegalArgumentException if handling is {@code DEFAULT}
   * @throws NullPointerException if handling is null
   */
  public ForyJsonBuilder onNullRead(NullHandling handling) {
    requireConcreteNullHandling(handling);
    onNullRead = handling;
    return this;
  }

  /**
   * Sets the default handling of explicit null elements and map values in Fory-owned containers,
   * including root containers. Defaults to {@code SET}. Property {@link
   * org.apache.fory.json.annotation.JsonProperty#onContentNullRead()} overrides the immediate
   * container's setting. Complete custom codecs retain their representation. Writing is unaffected.
   *
   * @throws IllegalArgumentException if handling is {@code DEFAULT}
   * @throws NullPointerException if handling is null
   */
  public ForyJsonBuilder onContentNullRead(NullHandling handling) {
    requireConcreteNullHandling(handling);
    onContentNullRead = handling;
    return this;
  }

  private static void requireConcreteNullHandling(NullHandling handling) {
    Objects.requireNonNull(handling, "handling");
    if (handling == NullHandling.DEFAULT) {
      throw new IllegalArgumentException("Builder null handling must be concrete");
    }
  }

  /**
   * Writes signed 64-bit integer values owned by Fory's built-in JSON codecs as quoted decimal
   * strings. This includes {@code long}/{@link Long}, {@code AtomicLong}, {@code AtomicLongArray},
   * {@code OptionalLong}, and generic containers whose declared value is {@code Long}. Disabled by
   * default.
   *
   * <p>This setting also applies to corresponding 64-bit unsigned scalar bindings installed by a
   * language module. Exact custom codecs and occurrence-level codec or format annotations retain
   * ownership of their complete representation.
   */
  public ForyJsonBuilder writeLongAsString(boolean writeLongAsString) {
    this.writeLongAsString = writeLongAsString;
    return this;
  }

  /**
   * Escapes characters above U+007F in JSON string values and names. Disabled by default.
   *
   * <p>Escapes use lowercase hexadecimal digits, with supplementary characters represented by two
   * UTF-16 surrogate escapes. This applies to String, UTF-8, stream, and pretty output. Raw JSON
   * supplied by the caller is preserved unchanged. Reading is unaffected.
   *
   * <p>The setting is fixed when {@link #build()} is called. Reuse two instances when both output
   * policies are needed.
   */
  public ForyJsonBuilder escapeNonAscii(boolean escapeNonAscii) {
    this.escapeNonAscii = escapeNonAscii;
    return this;
  }

  /**
   * Accepts unpaired UTF-16 surrogates in JSON strings and names. By default, reads and structured
   * writes reject unpaired surrogates.
   *
   * <p>When enabled, reading decodes each <code>&#92;uXXXX</code> escape independently: an escaped
   * surrogate without its partner becomes that single {@code char} in the decoded value, and a raw
   * unpaired surrogate in {@code String} input is kept as is. Byte input must still be valid UTF-8,
   * which cannot encode a surrogate. Writing emits an unpaired surrogate in a {@code String} or
   * {@code char} value or map key as a lowercase <code>&#92;uXXXX</code> escape, so String, UTF-8,
   * stream, and pretty output all read back to the same value. Paired surrogates are read and
   * written as before. Property names and subtype names declared in code still reject unpaired
   * surrogates.
   *
   * <p>Callers must supply a complete, valid JSON value for raw writes such as {@code
   * @JsonRawValue}.
   *
   * <p>The setting is fixed when {@link #build()} is called.
   */
  public ForyJsonBuilder allowUnpairedSurrogates(boolean allowUnpairedSurrogates) {
    this.allowUnpairedSurrogates = allowUnpairedSurrogates;
    return this;
  }

  /**
   * Rejects missing required constructor or factory properties. Disabled by default.
   *
   * <p>Declared language defaults and existing optional/container defaults still apply. Ordinary
   * properties without declared defaults must appear instead of receiving zero, false, or null.
   * Explicit JSON null remains subject to the existing type and nullability rules. Ignored
   * properties, ordinary no-argument beans, and post-constructor properties keep their existing
   * behavior. This setting applies to Fory-owned object codecs, including nested objects.
   *
   * <p>Writing is unaffected. An inclusion policy that omits a required property can produce JSON
   * rejected by an instance with this setting enabled.
   */
  public ForyJsonBuilder failOnMissingRequiredProperties(boolean enabled) {
    failOnMissingRequiredProperties = enabled;
    return this;
  }

  /**
   * Rejects a known property that appears twice in one JSON object. Disabled by default, so the
   * last occurrence wins.
   *
   * <p>Known properties are read-enabled fields, setters, creator parameters, and names flattened
   * in by {@link org.apache.fory.json.annotation.JsonUnwrapped}. An explicit null counts as an
   * occurrence. Unknown and ignored names and Any entries are not checked. {@link
   * org.apache.fory.json.annotation.JsonDuplicateProperties} on a class overrides this setting for
   * that class. This setting applies to Fory-owned object codecs, including nested objects. Writing
   * is unaffected.
   */
  public ForyJsonBuilder failOnDuplicateProperties(boolean enabled) {
    failOnDuplicateProperties = enabled;
    return this;
  }

  /**
   * Sets the lenient read features applied to every object property without its own or its class's
   * {@link JsonLenient} declaration. No feature is enabled by default, so reading is strict.
   *
   * <p>Each call replaces the previous set. A feature applies only to properties whose type and
   * Fory-owned representation it fits; see {@link JsonLenient} for the exact behavior. Root values,
   * map values, and optional contents are not affected. Writing is unaffected.
   *
   * @throws NullPointerException if the array or one of its features is null
   */
  public ForyJsonBuilder lenientRead(JsonLenient.Feature... features) {
    Objects.requireNonNull(features, "features");
    EnumSet<JsonLenient.Feature> selected = EnumSet.noneOf(JsonLenient.Feature.class);
    for (JsonLenient.Feature feature : features) {
      selected.add(Objects.requireNonNull(feature, "feature"));
    }
    lenientRead.clear();
    lenientRead.addAll(selected);
    return this;
  }

  /**
   * Sets the default representation for {@code byte[]} roots, properties, and container values in
   * both reading and writing. The default is {@link JsonByteArray.Format#BASE64}.
   *
   * <p>{@link JsonByteArray} on a property or its Mixin overrides this setting. Custom occurrence
   * codecs and language-module unsigned arrays retain their own representation. Base16 writes
   * lowercase hexadecimal digits without a prefix and accepts either case when reading. Numeric
   * arrays use signed values in {@code [-128, 127]}. Formats are not detected automatically.
   *
   * @throws NullPointerException if format is null
   */
  public ForyJsonBuilder byteArrayFormat(JsonByteArray.Format format) {
    byteArrayFormat = Objects.requireNonNull(format, "format");
    return this;
  }

  /**
   * Enables generated object codecs for supported classes. Enabled by default and automatically
   * disabled on Android. A GraalVM Native Image includes generated codecs for the default
   * configuration and for each reachable {@link org.apache.fory.json.annotation.ForyJsonProvider}
   * configuration. Models without a matching generated codec use the interpreted codec.
   */
  public ForyJsonBuilder withCodegen(boolean codegenEnabled) {
    this.codegenEnabled = codegenEnabled;
    return this;
  }

  /**
   * Enables asynchronous runtime compilation for generated object codecs. Enabled by default and
   * automatically disabled when code generation is unavailable.
   */
  public ForyJsonBuilder withAsyncCompilation(boolean asyncCompilationEnabled) {
    this.asyncCompilationEnabled = asyncCompilationEnabled;
    return this;
  }

  /**
   * Enables field mode, where JSON object members are discovered from Java fields only. When
   * disabled, Fory JSON uses the default JavaBean property model: public getters, public setters,
   * and eligible fields are merged as JSON object members.
   */
  public ForyJsonBuilder withFieldMode(boolean fieldMode) {
    this.propertyDiscoveryEnabled = !fieldMode;
    return this;
  }

  /**
   * Sets the naming strategy applied to logical properties without an explicit JSON name.
   *
   * <p>The default is {@link PropertyNamingStrategy#LOWER_CAMEL_CASE}. A non-empty {@code
   * JsonProperty} value is already a JSON name and bypasses the strategy.
   *
   * @throws NullPointerException if {@code propertyNamingStrategy} is null
   */
  public ForyJsonBuilder withPropertyNamingStrategy(PropertyNamingStrategy propertyNamingStrategy) {
    this.propertyNamingStrategy =
        Objects.requireNonNull(propertyNamingStrategy, "propertyNamingStrategy");
    return this;
  }

  /**
   * Sets the fixed class loader used to resolve {@code JsonSubTypes.Type.className} entries.
   *
   * <p>If this method is not called, {@link #build()} snapshots the calling thread's context class
   * loader and falls back to the loader that defined {@link ForyJson} when the context loader is
   * null. The resulting runtime never consults a changing thread context loader.
   *
   * @throws NullPointerException if {@code classLoader} is null
   */
  public ForyJsonBuilder withClassLoader(ClassLoader classLoader) {
    this.classLoader = Objects.requireNonNull(classLoader, "classLoader");
    return this;
  }

  /** Sets the maximum nested JSON object/array depth allowed while reading or writing. */
  public ForyJsonBuilder maxDepth(int maxDepth) {
    if (maxDepth < 1) {
      throw new IllegalArgumentException("maxDepth must be positive");
    }
    this.maxDepth = maxDepth;
    return this;
  }

  /**
   * Sets the maximum number of unescaped ASCII object field names of up to 16 characters cached by
   * each JSON reader.
   *
   * <p>The default is {@link ForyJson#DEFAULT_MAX_CACHED_FIELD_NAMES}. The supported range is 0
   * through 536870912, inclusive; zero disables field-name caching. Other field names are parsed
   * normally without being cached. The limit does not restrict accepted JSON input.
   */
  public ForyJsonBuilder withMaxCachedFieldNames(int maxCachedFieldNames) {
    JsonConfig.validateMaxCachedFieldNames(maxCachedFieldNames);
    this.maxCachedFieldNames = maxCachedFieldNames;
    return this;
  }

  /**
   * Sets the approximate graph-memory gate for one root deserialization.
   *
   * <p>The estimate covers materialized object, collection, map, reference-array, and
   * primitive-array owners. Leaf values such as strings, numbers, and binary data are not charged.
   * A {@code byte[]} handled by a binary or Base64 codec remains a binary leaf. The default is a
   * fixed 128 MiB; actual process memory can be higher than this limit.
   *
   * @param maxGraphMemoryBytes a positive byte limit
   * @throws IllegalArgumentException if {@code maxGraphMemoryBytes} is not positive
   */
  public ForyJsonBuilder withMaxGraphMemoryBytes(long maxGraphMemoryBytes) {
    JsonConfig.validateMaxGraphMemoryBytes(maxGraphMemoryBytes);
    this.maxGraphMemoryBytes = maxGraphMemoryBytes;
    return this;
  }

  /**
   * Sets the maximum number of root operations that can execute concurrently.
   *
   * <p>Additional callers wait until an execution state becomes available.
   */
  public ForyJsonBuilder withConcurrencyLevel(int concurrencyLevel) {
    if (concurrencyLevel < 1) {
      throw new IllegalArgumentException("concurrencyLevel must be positive");
    }
    this.concurrencyLevel = concurrencyLevel;
    return this;
  }

  /**
   * Sets the maximum retained capacity of each reusable output or string-decoding byte buffer.
   *
   * <p>This bounds retained buffer capacity after a root operation; it does not limit JSON input or
   * output size or the total memory used by this instance.
   */
  public ForyJsonBuilder withBufferSizeLimitBytes(int bufferSizeLimitBytes) {
    if (bufferSizeLimitBytes < 1) {
      throw new IllegalArgumentException("bufferSizeLimitBytes must be positive");
    }
    this.bufferSizeLimitBytes = bufferSizeLimitBytes;
    return this;
  }

  /**
   * Registers an exact custom JSON codec for {@code type}, replacing an earlier registration.
   *
   * <p>The same codec instance may be called concurrently by pooled JSON states and must therefore
   * be thread-safe. Building snapshots the registration map, although the registered codec objects
   * themselves are intentionally shared.
   *
   * <p>Resolver-owned {@link ObjectCodec} instances cannot be registered directly. Register a
   * {@link JsonCodecFactory} that creates the object codec for the receiving resolver instead.
   *
   * <p>Exact registration is rejected for primitive and boxed scalar types, {@link String}, {@link
   * CharSequence}, {@link Number}, standard big-number, UUID, and {@code java.time} scalar types,
   * plus {@code byte[]}, {@code String[]}, and {@code long[]}. Those types are owned by dedicated
   * reader/writer operations. Occurrence annotations such as {@code JsonCodec} remain supported.
   */
  public <T> ForyJsonBuilder registerCodec(Class<T> type, JsonValueCodec<T> codec) {
    codecRegistry.register(type, codec);
    return this;
  }

  /**
   * Registers a resolver-owned complete codec factory for one exact class.
   *
   * <p>The exact type restrictions documented by {@link #registerCodec(Class, JsonValueCodec)}
   * apply to this registration as well.
   */
  public <T> ForyJsonBuilder registerCodec(Class<T> type, JsonCodecFactory factory) {
    codecRegistry.registerFactory(type, factory);
    return this;
  }

  /** Adds an immutable JSON module to this builder. Repeating the same instance is ignored. */
  public ForyJsonBuilder withModule(ForyJsonModule module) {
    Objects.requireNonNull(module, "module");
    if (moduleIdentities.put(module, Boolean.TRUE) == null) {
      modules.add(module);
    }
    return this;
  }

  /**
   * Registers the JSON Mixin declared by {@code mixinType} for its exact target class.
   *
   * <p>Registering another Mixin for the same target replaces the previous registration. Existing
   * {@link ForyJson} instances retain their immutable configuration snapshot. Only the final source
   * for each target is structurally resolved when {@link #build()} creates the runtime; a
   * superseded source is not resolved.
   *
   * @throws NullPointerException if {@code mixinType} is null
   * @throws IllegalArgumentException if {@code mixinType} has no readable {@link JsonMixin}
   *     declaration
   */
  public ForyJsonBuilder registerMixin(Class<?> mixinType) {
    mixins.put(ModuleInstaller.mixinTarget(mixinType), mixinType);
    return this;
  }

  /**
   * Sets the JSON type checker. Pass {@code null} to allow all non-disallowed classes.
   *
   * <p>The checker must be thread-safe because one {@link ForyJson} instance can be used
   * concurrently.
   *
   * <p>For an empty {@code JsonSubTypes.value}, the checker filters exact classes from the inferred
   * sealed closure. Rejecting every candidate is an error. A non-empty subtype table is an exact
   * declaration and fails if the checker rejects an entry.
   */
  public ForyJsonBuilder withTypeChecker(JsonTypeChecker typeChecker) {
    this.typeChecker = typeChecker;
    return this;
  }

  /** Builds a JSON runtime from the current builder state. */
  public ForyJson build() {
    return new ForyJson(buildConfig());
  }

  JsonConfig buildConfig() {
    ClassLoader fixedClassLoader = classLoader;
    if (fixedClassLoader == null) {
      fixedClassLoader = Thread.currentThread().getContextClassLoader();
      if (fixedClassLoader == null) {
        fixedClassLoader = ForyJson.class.getClassLoader();
      }
    }
    boolean effectiveCodegen = codegenEnabled && !AndroidSupport.IS_ANDROID;
    boolean effectiveAsyncCompilation =
        asyncCompilationEnabled && effectiveCodegen && !GraalvmSupport.IN_GRAALVM_NATIVE_IMAGE;
    ModuleInstaller.InstalledModules installed =
        ModuleInstaller.install(new ArrayList<>(modules), codecRegistry, mixins);
    return new JsonConfig(
        defaultPropertyInclusion,
        onNullRead,
        onContentNullRead,
        writeLongAsString,
        escapeNonAscii,
        allowUnpairedSurrogates,
        failOnMissingRequiredProperties,
        failOnDuplicateProperties,
        lenientRead,
        byteArrayFormat,
        effectiveCodegen,
        effectiveAsyncCompilation,
        propertyDiscoveryEnabled,
        propertyNamingStrategy,
        fixedClassLoader,
        maxDepth,
        maxCachedFieldNames,
        maxGraphMemoryBytes,
        concurrencyLevel,
        bufferSizeLimitBytes,
        installed.codecs,
        installed.mixins,
        installed.factories,
        installed.factoryIdentities,
        typeChecker);
  }
}
