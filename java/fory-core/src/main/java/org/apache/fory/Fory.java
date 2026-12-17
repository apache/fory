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

package org.apache.fory;

import java.io.IOException;
import java.io.OutputStream;
import java.nio.ByteBuffer;
import java.util.IdentityHashMap;
import java.util.function.Consumer;
import java.util.function.Function;
import javax.annotation.concurrent.NotThreadSafe;
import org.apache.fory.annotation.Internal;
import org.apache.fory.builder.JITContext;
import org.apache.fory.collection.MultiKeyWeakMap;
import org.apache.fory.config.Config;
import org.apache.fory.config.ForyBuilder;
import org.apache.fory.context.CopyContext;
import org.apache.fory.context.MapRefReader;
import org.apache.fory.context.MapRefWriter;
import org.apache.fory.context.MetaReadContext;
import org.apache.fory.context.MetaStringReader;
import org.apache.fory.context.MetaStringWriter;
import org.apache.fory.context.MetaWriteContext;
import org.apache.fory.context.ReadContext;
import org.apache.fory.context.RefReader;
import org.apache.fory.context.RefWriter;
import org.apache.fory.context.WriteContext;
import org.apache.fory.exception.CopyException;
import org.apache.fory.exception.DeserializationException;
import org.apache.fory.exception.ForyException;
import org.apache.fory.exception.SerializationException;
import org.apache.fory.io.ForyInputStream;
import org.apache.fory.io.ForyReadableChannel;
import org.apache.fory.logging.Logger;
import org.apache.fory.logging.LoggerFactory;
import org.apache.fory.memory.MemoryBuffer;
import org.apache.fory.memory.MemoryUtils;
import org.apache.fory.reflect.TypeRef;
import org.apache.fory.resolver.ClassResolver;
import org.apache.fory.resolver.SharedRegistry;
import org.apache.fory.resolver.TypeChecker;
import org.apache.fory.resolver.TypeInfo;
import org.apache.fory.resolver.TypeResolver;
import org.apache.fory.resolver.XtypeResolver;
import org.apache.fory.serializer.BufferCallback;
import org.apache.fory.serializer.BufferObject;
import org.apache.fory.serializer.Serializer;
import org.apache.fory.serializer.SerializerFactory;
import org.apache.fory.type.GenericType;
import org.apache.fory.type.Generics;
import org.apache.fory.type.TypeUtils;
import org.apache.fory.util.ExceptionUtils;
import org.apache.fory.util.Preconditions;
import org.apache.fory.util.StringUtils;

/**
 * Cross-language header layout: 1-byte bitmap.
 *
 * <p>Bit 0: xlang flag, Bit 1: out-of-band flag, Bits 2-5 reserved (0), Bits 6-7 protocol
 * generation (`01` = Fory 2.0, `00` = legacy 1.x rejected).
 *
 * <p>serialize/deserialize are the root object APIs. Nested serialization and deserialization go
 * through {@link WriteContext} and {@link ReadContext}.
 */
@NotThreadSafe
public final class Fory implements BaseFory {
  private static final Logger LOG = LoggerFactory.getLogger(Fory.class);

  public static final byte NULL_FLAG = -3;
  // This flag indicates that object is a not-null value.
  // We don't use another byte to indicate REF, so that we can save one byte.
  public static final byte REF_FLAG = -2;
  // this flag indicates that the object is a non-null value.
  public static final byte NOT_NULL_VALUE_FLAG = -1;
  // this flag indicates that the object is a referencable and first write.
  public static final byte REF_VALUE_FLAG = 0;
  public static final byte NOT_SUPPORT_XLANG = 0;
  private static final byte PROTOCOL_GEN_MASK = (byte) 0xC0;
  private static final byte PROTOCOL_GEN_2 = (byte) 0x40;
  private static final byte isCrossLanguageFlag = 1;
  private static final byte isOutOfBandFlag = 1 << 1;
  private static final byte reservedBitmapFlags = (byte) 0x3C;

  private final Config config;
  private final TypeResolver typeResolver;
  private final SharedRegistry sharedRegistry;
  private final ClassLoader classLoader;
  private final JITContext jitContext;
  private final WriteContext writeContext;
  private final ReadContext readContext;
  private final CopyContext copyContext;
  private final IdentityHashMap<ForyModule, Boolean> installedModules = new IdentityHashMap<>();
  private final byte headerBitmap;
  private final boolean trackingRef;
  private boolean registrationFinished;
  private MemoryBuffer buffer;

  private static String[] splitRegistrationName(String name) {
    Preconditions.checkNotNull(name);
    String namespace = "";
    String typeName = name;
    int idx = name.lastIndexOf('.');
    if (idx >= 0) {
      namespace = name.substring(0, idx);
      typeName = name.substring(idx + 1);
    }
    Preconditions.checkArgument(!typeName.isEmpty(), "Name must include a non-empty type name");
    return new String[] {namespace, typeName};
  }

  public Fory(ForyBuilder builder, ClassLoader classLoader) {
    this(builder, classLoader, null);
  }

  public Fory(ForyBuilder builder, ClassLoader classLoader, SharedRegistry sharedRegistry) {
    // Prefer the explicit constructor argument over retaining loader state on the builder used to
    // create thread-safe factories.
    config = new Config(builder);
    if (sharedRegistry == null) {
      sharedRegistry = new SharedRegistry();
    }
    sharedRegistry.setRemoteSchemaLimits(
        config.maxSchemaVersionsPerType(), config.maxAverageSchemaVersionsPerType());
    if (classLoader == null) {
      classLoader = Thread.currentThread().getContextClassLoader();
      if (classLoader == null) {
        classLoader = Fory.class.getClassLoader();
      }
    }
    this.sharedRegistry = sharedRegistry;
    this.classLoader = classLoader;
    headerBitmap = (byte) (PROTOCOL_GEN_2 | (config.isXlang() ? isCrossLanguageFlag : 0));
    trackingRef = config.trackingRef();
    RefWriter refWriter;
    RefReader refReader;
    if (config.trackingRef()) {
      refWriter = new MapRefWriter(config.mapRefLoadFactor());
      refReader = new MapRefReader();
    } else {
      refWriter = new RefWriter.NoRefWriter();
      refReader = new RefReader.NoRefReader();
    }
    jitContext = new JITContext(this);
    typeResolver =
        config.isXlang()
            ? new XtypeResolver(config, classLoader, sharedRegistry, jitContext)
            : new ClassResolver(config, classLoader, sharedRegistry, jitContext);
    typeResolver.initialize();
    TypeChecker configuredTypeChecker = builder.getTypeChecker();
    if (configuredTypeChecker != null) {
      typeResolver.setTypeChecker(configuredTypeChecker);
    }
    MetaStringWriter metaStringWriter = new MetaStringWriter();
    MetaStringReader metaStringReader = new MetaStringReader(sharedRegistry);
    writeContext =
        new WriteContext(config, new Generics(), typeResolver, refWriter, metaStringWriter);
    readContext =
        new ReadContext(config, new Generics(), typeResolver, refReader, metaStringReader);
    copyContext = new CopyContext(typeResolver, config.copyRef());
    LOG.info("Created new fory {}", this);
  }

  @Override
  public void register(Class<?> cls) {
    checkRegisterAllowed();
    getTypeResolver().register(cls);
  }

  @Override
  public void register(Class<?> cls, int id) {
    checkRegisterAllowed();
    getTypeResolver().register(cls, Integer.toUnsignedLong(id));
  }

  /**
   * Register class with given type name, this method will have bigger serialization time/space cost
   * compared to register by id.
   */
  @Override
  public void register(Class<?> cls, String name) {
    checkRegisterAllowed();
    String[] parts = splitRegistrationName(name);
    register(cls, parts[0], parts[1]);
  }

  public void register(Class<?> cls, String namespace, String typeName) {
    checkRegisterAllowed();
    getTypeResolver().register(cls, namespace, typeName);
  }

  @Override
  public void register(String className) {
    checkRegisterAllowed();
    getTypeResolver().register(className);
  }

  @Override
  public void register(String className, int classId) {
    checkRegisterAllowed();
    getTypeResolver().register(className, Integer.toUnsignedLong(classId));
  }

  @Override
  public void register(String className, String name) {
    checkRegisterAllowed();
    String[] parts = splitRegistrationName(name);
    getTypeResolver().register(className, parts[0], parts[1]);
  }

  @Override
  public void register(String className, String namespace, String typeName) {
    checkRegisterAllowed();
    getTypeResolver().register(className, namespace, typeName);
  }

  @Override
  public void register(ForyModule module) {
    Preconditions.checkNotNull(module);
    if (installedModules.containsKey(module)) {
      return;
    }
    checkRegisterAllowed();
    installedModules.put(module, Boolean.TRUE);
    try {
      module.install(this);
    } catch (RuntimeException | Error e) {
      installedModules.remove(module);
      throw e;
    }
  }

  @Override
  public void registerUnion(Class<?> cls, int id, Serializer<?> serializer) {
    checkRegisterAllowed();
    getTypeResolver().registerUnion(cls, Integer.toUnsignedLong(id), serializer);
  }

  @Override
  public void registerUnion(Class<?> cls, String name, Serializer<?> serializer) {
    checkRegisterAllowed();
    String[] parts = splitRegistrationName(name);
    getTypeResolver().registerUnion(cls, parts[0], parts[1], serializer);
  }

  @Override
  public void registerUnion(
      Class<?> cls, String namespace, String typeName, Serializer<?> serializer) {
    checkRegisterAllowed();
    getTypeResolver().registerUnion(cls, namespace, typeName, serializer);
  }

  @Override
  public <T> void registerSerializer(Class<T> type, Class<? extends Serializer> serializerClass) {
    checkRegisterAllowed();
    getTypeResolver().registerSerializer(type, serializerClass);
  }

  @Override
  public void registerSerializer(Class<?> type, Serializer<?> serializer) {
    checkRegisterAllowed();
    getTypeResolver().registerSerializer(type, serializer);
  }

  @Override
  public void registerSerializer(
      Class<?> type, Function<TypeResolver, Serializer<?>> serializerCreator) {
    checkRegisterAllowed();
    getTypeResolver().registerSerializer(type, serializerCreator.apply(typeResolver));
  }

  @Override
  public <T> void registerSerializerAndType(
      Class<T> type, Class<? extends Serializer> serializerClass) {
    checkRegisterAllowed();
    getTypeResolver().registerSerializerAndType(type, serializerClass);
  }

  @Override
  public void registerSerializerAndType(Class<?> type, Serializer<?> serializer) {
    checkRegisterAllowed();
    getTypeResolver().registerSerializerAndType(type, serializer);
  }

  @Override
  public void registerSerializerAndType(
      Class<?> type, Function<TypeResolver, Serializer<?>> serializerCreator) {
    checkRegisterAllowed();
    getTypeResolver().registerSerializerAndType(type, serializerCreator.apply(typeResolver));
  }

  @Override
  public void registerSerializerFactory(SerializerFactory serializerFactory) {
    checkRegisterAllowed();
    typeResolver.registerSerializerFactory(serializerFactory);
  }

  public <T> Serializer<T> getSerializer(Class<T> cls) {
    Preconditions.checkNotNull(cls);
    return typeResolver.getSerializer(cls);
  }

  private void ensureRegistrationFinished() {
    if (!registrationFinished) {
      finishRegistration();
    }
  }

  private void finishRegistration() {
    registrationFinished = true;
    typeResolver.finishRegistration();
  }

  @Override
  public byte[] serialize(Object obj) {
    MemoryBuffer buf = getBuffer();
    buf.writerIndex(0);
    serialize(buf, obj, null);
    byte[] bytes = buf.getBytes(0, buf.writerIndex());
    resetBuffer();
    return bytes;
  }

  @Override
  public byte[] serialize(Object obj, BufferCallback callback) {
    MemoryBuffer buf = getBuffer();
    buf.writerIndex(0);
    serialize(buf, obj, callback);
    byte[] bytes = buf.getBytes(0, buf.writerIndex());
    resetBuffer();
    return bytes;
  }

  @Override
  public MemoryBuffer serialize(MemoryBuffer buffer, Object obj) {
    return serialize(buffer, obj, null);
  }

  @Override
  public MemoryBuffer serialize(MemoryBuffer buffer, Object obj, BufferCallback callback) {
    ensureRegistrationFinished();
    writeContext.prepare(buffer, callback);
    try {
      byte bitmap = headerBitmap;
      if (callback != null) {
        bitmap |= isOutOfBandFlag;
      }
      buffer.writeByte(bitmap);
      try {
        jitContext.lock();
        if (writeContext.getDepth() > 0) {
          throwDepthSerializationException();
        }
        writeContext.writeRootRef(obj);
        return buffer;
      } catch (Throwable t) {
        throw processSerializationError(t);
      } finally {
        jitContext.unlock();
      }
    } finally {
      writeContext.reset();
    }
  }

  @Override
  public void serialize(OutputStream outputStream, Object obj) {
    serializeToStream(outputStream, buf -> serialize(buf, obj, null));
  }

  @Override
  public void serialize(OutputStream outputStream, Object obj, BufferCallback callback) {
    serializeToStream(outputStream, buf -> serialize(buf, obj, callback));
  }

  private ForyException processSerializationError(Throwable e) {
    if (!config.trackingRef()) {
      String msg =
          "Object may contain circular references, please enable ref tracking "
              + "by `ForyBuilder#withRefTracking(true)`";
      String rawMessage = e.getMessage();
      if (StringUtils.isNotBlank(rawMessage)) {
        msg += ": " + rawMessage;
      }
      if (e instanceof StackOverflowError) {
        e = ExceptionUtils.trySetStackOverflowErrorMessage((StackOverflowError) e, msg);
      }
    }
    if (!(e instanceof ForyException)) {
      e = new SerializationException(e);
    }
    throw (ForyException) e;
  }

  private ForyException processCopyError(Throwable e) {
    if (!config.copyRef()) {
      String msg =
          "Object may contain circular references, please enable ref tracking "
              + "by `ForyBuilder#withRefCopy(true)`";
      if (e instanceof StackOverflowError) {
        e = ExceptionUtils.trySetStackOverflowErrorMessage((StackOverflowError) e, msg);
      }
    }
    if (!(e instanceof ForyException)) {
      throw new CopyException(e);
    }
    throw (ForyException) e;
  }

  @Override
  public Object deserialize(byte[] bytes) {
    return deserialize(MemoryUtils.wrap(bytes), (Iterable<MemoryBuffer>) null);
  }

  @Override
  public Object deserialize(ByteBuffer byteBuffer) {
    return deserialize(MemoryUtils.wrap(byteBuffer));
  }

  @Override
  public <T> T deserialize(byte[] bytes, Class<T> type) {
    return deserialize(MemoryUtils.wrap(bytes), type);
  }

  @Override
  public <T> T deserialize(MemoryBuffer buffer, Class<T> type) {
    ensureRegistrationFinished();
    byte bitmap = buffer.readByte();
    if (bitmap != headerBitmap) {
      checkHeaderBitmapWithoutOutOfBand(bitmap);
    }
    readContext.prepare(buffer, null, false);
    try {
      try {
        jitContext.lock();
        if (readContext.getDepth() > 0) {
          throwDepthDeserializationException();
        }
        return deserializeByType(buffer, type);
      } finally {
        jitContext.unlock();
      }
    } catch (Throwable t) {
      throw ExceptionUtils.handleReadFailed(this, t);
    } finally {
      readContext.reset();
    }
  }

  @Override
  public <T> T deserialize(ForyInputStream inputStream, Class<T> type) {
    try {
      return deserialize(inputStream.getBuffer(), type);
    } finally {
      inputStream.shrinkBuffer();
    }
  }

  @Override
  public <T> T deserialize(ForyReadableChannel channel, Class<T> type) {
    return deserialize(channel.getBuffer(), type);
  }

  @Override
  public <T> T deserialize(byte[] bytes, TypeRef<T> typeRef) {
    return deserialize(MemoryUtils.wrap(bytes), typeRef);
  }

  @Override
  public <T> T deserialize(MemoryBuffer buffer, TypeRef<T> typeRef) {
    Preconditions.checkNotNull(typeRef, "typeRef must not be null");
    ensureRegistrationFinished();
    byte bitmap = buffer.readByte();
    if (bitmap != headerBitmap) {
      checkHeaderBitmapWithoutOutOfBand(bitmap);
    }
    readContext.prepare(buffer, null, false);
    try {
      try {
        jitContext.lock();
        if (readContext.getDepth() > 0) {
          throwDepthDeserializationException();
        }
        return deserializeByTypeRef(buffer, typeRef);
      } finally {
        jitContext.unlock();
      }
    } catch (Throwable t) {
      throw ExceptionUtils.handleReadFailed(this, t);
    } finally {
      readContext.reset();
    }
  }

  @Override
  public <T> T deserialize(ForyInputStream inputStream, TypeRef<T> typeRef) {
    try {
      return deserialize(inputStream.getBuffer(), typeRef);
    } finally {
      inputStream.shrinkBuffer();
    }
  }

  @Override
  public <T> T deserialize(ForyReadableChannel channel, TypeRef<T> typeRef) {
    return deserialize(channel.getBuffer(), typeRef);
  }

  @Override
  public Object deserialize(byte[] bytes, Iterable<MemoryBuffer> outOfBandBuffers) {
    return deserialize(MemoryUtils.wrap(bytes), outOfBandBuffers);
  }

  @Override
  public Object deserialize(MemoryBuffer buffer) {
    return deserialize(buffer, (Iterable<MemoryBuffer>) null);
  }

  /**
   * Deserialize <code>obj</code> from a <code>buffer</code> and <code>outOfBandBuffers</code>.
   *
   * @param buffer serialized data. If the provided buffer start address is aligned with 4 bytes,
   *     the bulk read will be more efficient.
   * @param outOfBandBuffers If <code>buffers</code> is not None, it should be an iterable of
   *     buffer-enabled objects that is consumed each time the pickle stream references an
   *     out-of-band {@link BufferObject}. Such buffers have been given in order to the
   *     `bufferCallback` of a Fory object. If <code>outOfBandBuffers</code> is null (the default),
   *     then the buffers are taken from the serialized stream, assuming they are serialized there.
   *     It is an error for <code>outOfBandBuffers</code> to be null if the serialized stream was
   *     produced with a non-null `bufferCallback`.
   */
  @Override
  public Object deserialize(MemoryBuffer buffer, Iterable<MemoryBuffer> outOfBandBuffers) {
    ensureRegistrationFinished();
    byte bitmap = buffer.readByte();
    boolean peerOutOfBandEnabled = false;
    if (bitmap != headerBitmap) {
      peerOutOfBandEnabled = checkHeaderBitmap(bitmap);
    }
    if (peerOutOfBandEnabled) {
      Preconditions.checkNotNull(
          outOfBandBuffers,
          "outOfBandBuffers shouldn't be null when the serialized stream is "
              + "produced with bufferCallback not null.");
    } else {
      Preconditions.checkArgument(
          outOfBandBuffers == null,
          "outOfBandBuffers should be null when the serialized stream is "
              + "produced with bufferCallback null.");
    }
    readContext.prepare(
        buffer, peerOutOfBandEnabled ? outOfBandBuffers : null, peerOutOfBandEnabled);
    try {
      try {
        jitContext.lock();
        if (readContext.getDepth() > 0) {
          throwDepthDeserializationException();
        }
        return readContext.readRootRef();
      } finally {
        jitContext.unlock();
      }
    } catch (Throwable t) {
      throw ExceptionUtils.handleReadFailed(this, t);
    } finally {
      readContext.reset();
    }
  }

  @Override
  public Object deserialize(ForyInputStream inputStream) {
    return deserialize(inputStream, (Iterable<MemoryBuffer>) null);
  }

  @Override
  public Object deserialize(ForyInputStream inputStream, Iterable<MemoryBuffer> outOfBandBuffers) {
    try {
      MemoryBuffer buf = inputStream.getBuffer();
      return deserialize(buf, outOfBandBuffers);
    } finally {
      inputStream.shrinkBuffer();
    }
  }

  @Override
  public Object deserialize(ForyReadableChannel channel) {
    return deserialize(channel, (Iterable<MemoryBuffer>) null);
  }

  @Override
  public Object deserialize(ForyReadableChannel channel, Iterable<MemoryBuffer> outOfBandBuffers) {
    MemoryBuffer buf = channel.getBuffer();
    return deserialize(buf, outOfBandBuffers);
  }

  @SuppressWarnings("unchecked")
  private <T> T deserializeByType(MemoryBuffer buffer, Class<T> type) {
    if (type == null || type == Object.class) {
      return (T) readContext.readRootRef();
    }
    TypeResolver.RootTarget rootTarget = typeResolver.resolveRootTarget(type);
    TypeInfo expected = rootTarget.expectedTypeInfo;
    if (!trackingRef && !rootTarget.needsGenerics && expected != null) {
      if (buffer.readByte() == NULL_FLAG) {
        return null;
      }
      TypeInfo typeInfo = typeResolver.readTypeInfo(readContext, expected);
      Object value = readContext.readNonRef(typeInfo);
      if (value != null && !type.isInstance(value)) {
        checkRootTargetTypeMismatch(type, value);
      }
      return (T) value;
    }
    return deserializeByTypeSlow(buffer, type, rootTarget);
  }

  @SuppressWarnings("unchecked")
  private <T> T deserializeByTypeSlow(
      MemoryBuffer buffer, Class<T> type, TypeResolver.RootTarget rootTarget) {
    if (rootTarget.needsGenerics) {
      // The outer root operation resets generic state after failure; balance this push here only
      // after a successful read.
      readContext.getGenerics().pushGenericType(rootTarget.genericType, readContext.getDepth());
    }
    Object value;
    if (trackingRef) {
      RefReader refReader = readContext.getRefReader();
      int nextReadRefId = refReader.tryPreserveRefId(buffer);
      if (nextReadRefId < NOT_NULL_VALUE_FLAG) {
        value = refReader.getReadRef();
      } else {
        TypeInfo typeInfo =
            rootTarget.expectedTypeInfo != null
                ? typeResolver.readTypeInfo(readContext, rootTarget.expectedTypeInfo)
                : typeResolver.readTypeInfo(readContext, type);
        value = readContext.readNonRef(typeInfo);
        refReader.setReadRef(nextReadRefId, value);
      }
    } else {
      byte headFlag = buffer.readByte();
      if (headFlag == NULL_FLAG) {
        value = null;
      } else {
        TypeInfo typeInfo =
            rootTarget.expectedTypeInfo != null
                ? typeResolver.readTypeInfo(readContext, rootTarget.expectedTypeInfo)
                : typeResolver.readTypeInfo(readContext, type);
        value = readContext.readNonRef(typeInfo);
      }
    }
    if (rootTarget.needsGenerics) {
      readContext.getGenerics().popGenericType(readContext.getDepth());
    }
    if (value != null && !type.isInstance(value)) {
      checkRootTargetTypeMismatch(type, value);
    }
    return (T) value;
  }

  @SuppressWarnings("unchecked")
  private <T> T deserializeByTypeRef(MemoryBuffer buffer, TypeRef<T> typeRef) {
    Class<?> rawType = typeRef.getRawType();
    if (rawType == Object.class) {
      return (T) readContext.readRootRef();
    }
    GenericType genericType = typeResolver.buildGenericType(typeRef);
    readContext.getGenerics().pushGenericType(genericType, readContext.getDepth());
    Object value;
    if (trackingRef) {
      RefReader refReader = readContext.getRefReader();
      int nextReadRefId = refReader.tryPreserveRefId(buffer);
      if (nextReadRefId < NOT_NULL_VALUE_FLAG) {
        value = refReader.getReadRef();
      } else {
        TypeInfo typeInfo = typeResolver.readTypeInfo(readContext, rawType);
        value = readContext.readNonRef(typeInfo);
        refReader.setReadRef(nextReadRefId, value);
      }
    } else {
      byte headFlag = buffer.readByte();
      if (headFlag == NULL_FLAG) {
        value = null;
      } else {
        TypeInfo typeInfo = typeResolver.readTypeInfo(readContext, rawType);
        value = readContext.readNonRef(typeInfo);
      }
    }
    readContext.getGenerics().popGenericType(readContext.getDepth());
    if (value != null && !rawType.isInstance(value)) {
      checkRootTargetTypeMismatch(rawType, value);
    }
    return (T) value;
  }

  private static void checkRootTargetTypeMismatch(Class<?> type, Object value) {
    if (type.isPrimitive() && TypeUtils.wrap(type).isInstance(value)) {
      return;
    }
    throw new ClassCastException(
        "Cannot cast deserialized " + value.getClass().getName() + " to " + type.getName());
  }

  private void checkHeaderBitmapWithoutOutOfBand(byte bitmap) {
    if (checkHeaderBitmap(bitmap)) {
      throw new IllegalArgumentException("Out of band buffers not passed in when deserializing");
    }
  }

  private boolean checkHeaderBitmap(byte bitmap) {
    int protocolGen = bitmap & PROTOCOL_GEN_MASK;
    if (protocolGen != PROTOCOL_GEN_2) {
      if (protocolGen == 0) {
        throw new IllegalArgumentException(
            "Unsupported Fory 1.x wire payload (header 0x"
                + Integer.toHexString(Byte.toUnsignedInt(bitmap))
                + "); Fory 2.0 requires protocol generation 1 (0x40).");
      }
      throw new IllegalArgumentException(
          "Unsupported Fory wire protocol generation in header 0x"
              + Integer.toHexString(Byte.toUnsignedInt(bitmap)));
    }
    Preconditions.checkArgument(
        (bitmap & reservedBitmapFlags) == 0,
        "Serialized payload uses reserved header bitmap flags 0x%s",
        Integer.toHexString(Byte.toUnsignedInt((byte) (bitmap & reservedBitmapFlags))));
    boolean payloadCrossLanguage = (bitmap & isCrossLanguageFlag) == isCrossLanguageFlag;
    Preconditions.checkArgument(
        payloadCrossLanguage == config.isXlang(),
        "Serialized payload xlang flag %s does not match this Fory mode %s",
        payloadCrossLanguage,
        config.isXlang());
    return (bitmap & isOutOfBandFlag) == isOutOfBandFlag;
  }

  @Override
  public <T> T copy(T obj) {
    ensureRegistrationFinished();
    try {
      return copyContext.copyObject(obj);
    } catch (Throwable e) {
      throw processCopyError(e);
    } finally {
      copyContext.reset();
    }
  }

  private void serializeToStream(OutputStream outputStream, Consumer<MemoryBuffer> function) {
    MemoryBuffer buf = getBuffer();
    buf.writerIndex(0);
    function.accept(buf);
    try {
      byte[] bytes = buf.getHeapMemory();
      if (bytes != null) {
        outputStream.write(bytes, 0, buf.writerIndex());
      } else {
        outputStream.write(buf.getBytes(0, buf.writerIndex()));
      }
      outputStream.flush();
    } catch (IOException e) {
      throw new SerializationException(e);
    } finally {
      resetBuffer();
    }
  }

  public MemoryBuffer getBuffer() {
    MemoryBuffer buf = buffer;
    if (buf == null) {
      buf = buffer = MemoryBuffer.newHeapBuffer(64);
    }
    return buf;
  }

  public void resetBuffer() {
    MemoryBuffer buf = buffer;
    if (buf != null && buf.size() > config.bufferSizeLimitBytes()) {
      buffer = MemoryBuffer.newHeapBuffer(config.bufferSizeLimitBytes());
    }
  }

  public void reset() {
    writeContext.reset();
    readContext.reset();
    copyContext.reset();
  }

  private void throwDepthSerializationException() {
    String method = "WriteContext#writeXXX";
    throw new SerializationException(
        String.format(
            "Nested call Fory.serializeXXX is not allowed when serializing, Please use %s instead",
            method));
  }

  private void throwDepthDeserializationException() {
    String method = "ReadContext#readXXX";
    throw new DeserializationException(
        String.format(
            "Nested call Fory.deserializeXXX is not allowed when deserializing, Please use %s instead",
            method));
  }

  @Override
  public void ensureSerializersCompiled() {
    getTypeResolver().ensureSerializersCompiled();
  }

  public JITContext getJITContext() {
    return jitContext;
  }

  /**
   * Don't use this API for type resolving and dispatch, methods on returned resolver has
   * polymorphic invoke cost.
   */
  @Internal
  public TypeResolver getTypeResolver() {
    return typeResolver;
  }

  public WriteContext getWriteContext() {
    return writeContext;
  }

  public ReadContext getReadContext() {
    return readContext;
  }

  public void setMetaWriteContext(MetaWriteContext metaWriteContext) {
    writeContext.setMetaWriteContext(metaWriteContext);
  }

  public void setMetaReadContext(MetaReadContext metaReadContext) {
    readContext.setMetaReadContext(metaReadContext);
  }

  public ClassLoader getClassLoader() {
    return classLoader;
  }

  @Internal
  SharedRegistry getSharedRegistry() {
    return sharedRegistry;
  }

  private void checkRegisterAllowed() {
    if (typeResolver.isRegistrationFinished()) {
      throw new ForyException(
          "Cannot register class/serializer after registration has been frozen. Please register "
              + "all classes before invoking top-level `serialize/deserialize/copy` methods of "
              + "Fory.");
    }
  }

  public Config getConfig() {
    return config;
  }

  /**
   * Requests shutdown of the shared weak-key cache cleaner for this defining class loader.
   *
   * <p>Call this only when retiring the class loader, after all its Fory users have stopped. This
   * operation is permanent and idempotent and does not wait for the cleaner to exit.
   */
  public static void shutdownClassLoaderResources() {
    MultiKeyWeakMap.shutdownCleaner();
  }

  public static ForyBuilder builder() {
    return new ForyBuilder();
  }
}
