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

package org.apache.fory.meta;

import java.io.ObjectStreamClass;
import java.io.Serializable;
import java.lang.reflect.Field;
import java.util.ArrayList;
import java.util.Collection;
import java.util.HashMap;
import java.util.IdentityHashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.stream.Collectors;
import org.apache.fory.annotation.Internal;
import org.apache.fory.builder.CompatibleCodecBuilder;
import org.apache.fory.config.ForyBuilder;
import org.apache.fory.exception.DeserializationException;
import org.apache.fory.logging.Logger;
import org.apache.fory.logging.LoggerFactory;
import org.apache.fory.memory.MemoryBuffer;
import org.apache.fory.reflect.ReflectionUtils;
import org.apache.fory.resolver.ClassResolver;
import org.apache.fory.resolver.SharedRegistry;
import org.apache.fory.resolver.TypeResolver;
import org.apache.fory.resolver.XtypeResolver;
import org.apache.fory.serializer.CompatibleSerializer;
import org.apache.fory.serializer.UnknownClass;
import org.apache.fory.type.Descriptor;
import org.apache.fory.type.DescriptorBuilder;
import org.apache.fory.type.Types;
import org.apache.fory.util.Preconditions;
import org.apache.fory.util.StringUtils;

/**
 * Serializable class definition to be sent to other process. So if sender peer and receiver peer
 * has different class definition for same class, such as add/remove fields, we can use this
 * definition to create different serializer to support back/forward compatibility.
 *
 * <p>Note that:
 * <li>If a class is already registered, this definition will contain class id only.
 * <li>Sending class definition is not cheap, should be sent with some kind of meta share mechanism.
 * <li>{@link ObjectStreamClass} doesn't contain any non-primitive field type info, which is not
 *     enough to create serializer in receiver.
 *
 * @see CompatibleCodecBuilder
 * @see ForyBuilder#withCompatible(boolean)
 * @see CompatibleSerializer
 * @see ForyBuilder#withMetaShare
 */
public class TypeDef implements Serializable {
  private static final Logger LOG = LoggerFactory.getLogger(TypeDef.class);

  static final int COMPRESS_META_FLAG = 0b1 << 8;
  static final long RESERVED_META_FLAGS = 0b111L << 9;
  // low 8 bits
  static final int META_SIZE_MASKS = 0xff;
  static final int NUM_HASH_BITS = 52;
  static final String UNBOUND_LAYER_PREFIX = "$fory_layer$";
  static final String UNBOUND_CLASS_NAME = "$fory_unbound";

  private final ClassSpec classSpec;
  private final List<FieldInfo> fieldsInfo;
  // Complete wire header. Its top 52 bits are the schema identity; its low 12 bits describe the
  // encoded frame.
  private final long id;
  private final byte[] encoded;
  private final boolean readDataAlwaysAdvances;

  TypeDef(ClassSpec classSpec, List<FieldInfo> fieldsInfo, long id, byte[] encoded) {
    this.classSpec = classSpec;
    this.fieldsInfo = fieldsInfo;
    this.id = id;
    this.encoded = encoded;
    boolean readDataAlwaysAdvances = false;
    for (FieldInfo fieldInfo : fieldsInfo) {
      if (fieldInfo.getFieldType().fieldReadAlwaysAdvances()) {
        readDataAlwaysAdvances = true;
        break;
      }
    }
    this.readDataAlwaysAdvances = readDataAlwaysAdvances;
  }

  /** Returns the protocol-defined 52-bit schema identity from a wire header. */
  @Internal
  public static long headerHash(long header) {
    return header >>> (Long.SIZE - NUM_HASH_BITS);
  }

  public static void skipTypeDef(MemoryBuffer buffer, long header) {
    // Header-cache hits intentionally treat the current body as opaque bytes and skip by the size
    // in the current header. Parsed TypeDefs are published to the cache only after successful body
    // parse and 52-bit metadata-hash validation; cache hits must not reparse, rehash, allocate, or
    // otherwise materialize that body.
    int size = (int) (header & META_SIZE_MASKS);
    if (size == META_SIZE_MASKS) {
      skipExtendedTypeDef(buffer, size);
      return;
    }
    buffer.checkReadableBytes(size);
    buffer.increaseReaderIndex(size);
  }

  private static void skipExtendedTypeDef(MemoryBuffer buffer, int baseSize) {
    int extendedSize = buffer.readVarUInt32Small14();
    if (extendedSize < 0 || extendedSize > Integer.MAX_VALUE - baseSize) {
      throw new DeserializationException("Invalid TypeDef metadata size " + extendedSize);
    }
    int size = baseSize + extendedSize;
    buffer.checkReadableBytes(size);
    buffer.increaseReaderIndex(size);
  }

  /**
   * Returns class name.
   *
   * @see Class#getName()
   */
  public String getClassName() {
    return classSpec.entireClassName;
  }

  public ClassSpec getClassSpec() {
    return classSpec;
  }

  /** Returns this schema bound to the concrete root class accepted by its metadata owner. */
  @Internal
  public TypeDef bindRootClass(Class<?> rootClass) {
    if (classSpec.type == rootClass) {
      return this;
    }
    ClassSpec boundClassSpec =
        new ClassSpec(
            classSpec.entireClassName,
            classSpec.isEnum,
            classSpec.isArray,
            classSpec.dimension,
            classSpec.typeId,
            classSpec.userTypeId,
            classSpec.identityKind);
    boundClassSpec.type = rootClass;
    return new TypeDef(boundClassSpec, fieldsInfo, id, encoded);
  }

  /** Contain all fields info including all parent classes. */
  public List<FieldInfo> getFieldsInfo() {
    return fieldsInfo;
  }

  /** Returns the complete wire header; use {@link #headerHash(long)} for schema identity. */
  public long getId() {
    return id;
  }

  public byte[] getEncoded() {
    return encoded;
  }

  public int getFieldCount() {
    return fieldsInfo.size();
  }

  /** Returns whether this exact schema's {@code readData} operation always consumes input. */
  @Internal
  public boolean readDataAlwaysAdvances() {
    return readDataAlwaysAdvances;
  }

  public boolean isUnbound() {
    return classSpec.identityKind == Types.IDENTITY_UNBOUND;
  }

  public boolean isRegisteredById() {
    return classSpec.identityKind == Types.IDENTITY_BY_ID;
  }

  public boolean isNamed() {
    return classSpec.identityKind == Types.IDENTITY_BY_NAME;
  }

  public boolean isCompatible() {
    return classSpec.typeId == Types.COMPATIBLE_STRUCT;
  }

  /**
   * Returns true if this TypeDef carries only type identity without field schema metadata (such as
   * non-evolving {@code NAMED_STRUCT}, {@code NAMED_ENUM}, {@code NAMED_EXT}, or {@code
   * NAMED_UNION} in meta-share mode).
   */
  public boolean isIdentityOnly() {
    return Types.isNamedType(classSpec.typeId) && fieldsInfo.isEmpty();
  }

  public boolean isStructSchemaKind() {
    return Types.isStructType(classSpec.typeId);
  }

  public int getUserTypeId() {
    Preconditions.checkArgument(isRegisteredById(), "Only BY_ID types have user type id");
    return classSpec.userTypeId;
  }

  /**
   * Returns true if this remote schema has the exact same field order, identifiers, field types
   * (including nullability/ref flags), and (for native mode) class-layer partitioning as {@code
   * localDef}. Used to promote asymmetric-registration reads directly to the target's fast reader.
   */
  @Internal
  public boolean isIsomorphicFields(TypeDef localDef, boolean isXlang) {
    if (localDef == null) {
      return false;
    }
    List<FieldInfo> remoteFields = this.fieldsInfo;
    List<FieldInfo> localFields = localDef.fieldsInfo;
    int size = remoteFields.size();
    if (size != localFields.size()) {
      return false;
    }
    if (size == 0) {
      return true;
    }
    Map<String, Integer> remoteLayerIndices = null;
    Map<String, Integer> localLayerIndices = null;
    if (!isXlang) {
      remoteLayerIndices = new HashMap<>();
      localLayerIndices = new HashMap<>();
    }
    for (int i = 0; i < size; i++) {
      FieldInfo rf = remoteFields.get(i);
      FieldInfo lf = localFields.get(i);
      if (rf.hasFieldId() != lf.hasFieldId()) {
        return false;
      }
      if (rf.hasFieldId()) {
        if (rf.getFieldId() != lf.getFieldId()) {
          return false;
        }
      } else {
        if (isXlang) {
          if (!StringUtils.lowerCamelToLowerUnderscore(rf.getFieldName())
              .equals(StringUtils.lowerCamelToLowerUnderscore(lf.getFieldName()))) {
            return false;
          }
        } else if (!rf.getFieldName().equals(lf.getFieldName())) {
          return false;
        }
      }
      if (!Objects.equals(rf.getFieldType(), lf.getFieldType())) {
        return false;
      }
      if (!isXlang) {
        Integer remoteLayer = remoteLayerIndices.get(rf.getDefinedClass());
        if (remoteLayer == null) {
          remoteLayer = remoteLayerIndices.size();
          remoteLayerIndices.put(rf.getDefinedClass(), remoteLayer);
        }
        Integer localLayer = localLayerIndices.get(lf.getDefinedClass());
        if (localLayer == null) {
          localLayer = localLayerIndices.size();
          localLayerIndices.put(lf.getDefinedClass(), localLayer);
        }
        if (remoteLayer.intValue() != localLayer.intValue()) {
          return false;
        }
      }
    }
    return true;
  }

  @Override
  public boolean equals(Object o) {
    if (o == null || getClass() != o.getClass()) {
      return false;
    }
    TypeDef typeDef = (TypeDef) o;
    return id == typeDef.id
        && Objects.equals(classSpec, typeDef.classSpec)
        && Objects.equals(fieldsInfo, typeDef.fieldsInfo);
  }

  @Override
  public int hashCode() {
    return Objects.hash(classSpec.entireClassName, fieldsInfo, id);
  }

  @Override
  public String toString() {
    return "TypeDef{"
        + "className='"
        + classSpec.entireClassName
        + '\''
        + ", fieldsInfo="
        + fieldsInfo
        + ", id="
        + id
        + '}';
  }

  /**
   * Compute diff between this (decoded/remote) TypeDef and a local TypeDef. Returns a string
   * describing the differences, or null if they are identical.
   */
  public String computeDiff(TypeDef localDef) {
    if (localDef == null) {
      return "Local TypeDef is null (type not registered locally)";
    }
    StringBuilder diff = new StringBuilder();

    // Compare class names
    if (!Objects.equals(this.classSpec.entireClassName, localDef.classSpec.entireClassName)) {
      diff.append("  className: remote=")
          .append(this.classSpec.entireClassName)
          .append(", local=")
          .append(localDef.classSpec.entireClassName)
          .append("\n");
    }

    // Build field maps for comparison
    Map<String, FieldInfo> remoteFields = new HashMap<>();
    for (FieldInfo fi : this.fieldsInfo) {
      remoteFields.put(fieldKey(fi), fi);
    }
    Map<String, FieldInfo> localFields = new HashMap<>();
    for (FieldInfo fi : localDef.fieldsInfo) {
      localFields.put(fieldKey(fi), fi);
    }

    // Find fields only in remote
    for (String fieldKey : remoteFields.keySet()) {
      if (!localFields.containsKey(fieldKey)) {
        FieldInfo remoteField = remoteFields.get(fieldKey);
        diff.append("  field '")
            .append(fieldLabel(remoteField))
            .append("': only in remote, type=")
            .append(remoteField.getFieldType())
            .append("\n");
      }
    }

    // Find fields only in local
    for (String fieldKey : localFields.keySet()) {
      if (!remoteFields.containsKey(fieldKey)) {
        FieldInfo localField = localFields.get(fieldKey);
        diff.append("  field '")
            .append(fieldLabel(localField))
            .append("': only in local, type=")
            .append(localField.getFieldType())
            .append("\n");
      }
    }

    // Compare common fields
    for (String fieldKey : remoteFields.keySet()) {
      if (localFields.containsKey(fieldKey)) {
        FieldInfo remoteField = remoteFields.get(fieldKey);
        FieldInfo localField = localFields.get(fieldKey);
        if (!Objects.equals(remoteField.getFieldType(), localField.getFieldType())) {
          diff.append("  field '")
              .append(fieldLabel(remoteField))
              .append("': type mismatch, remote=")
              .append(remoteField.getFieldType())
              .append(", local=")
              .append(localField.getFieldType())
              .append("\n");
        }
      }
    }

    // Compare field order
    if (this.fieldsInfo.size() == localDef.fieldsInfo.size()) {
      boolean orderDifferent = false;
      for (int i = 0; i < this.fieldsInfo.size(); i++) {
        if (!Objects.equals(
            fieldKey(this.fieldsInfo.get(i)), fieldKey(localDef.fieldsInfo.get(i)))) {
          orderDifferent = true;
          break;
        }
      }
      if (orderDifferent) {
        diff.append("  field order differs:\n");
        diff.append("    remote: [");
        for (int i = 0; i < this.fieldsInfo.size(); i++) {
          if (i > 0) {
            diff.append(", ");
          }
          diff.append(fieldLabel(this.fieldsInfo.get(i)));
        }
        diff.append("]\n");
        diff.append("    local:  [");
        for (int i = 0; i < localDef.fieldsInfo.size(); i++) {
          if (i > 0) {
            diff.append(", ");
          }
          diff.append(fieldLabel(localDef.fieldsInfo.get(i)));
        }
        diff.append("]\n");
      }
    }

    return diff.length() > 0 ? diff.toString() : null;
  }

  private static String fieldKey(FieldInfo fieldInfo) {
    if (fieldInfo.hasFieldId()) {
      return "id:" + fieldInfo.getFieldId();
    }
    return "name:" + fieldInfo.getFieldName();
  }

  private static String fieldLabel(FieldInfo fieldInfo) {
    if (fieldInfo.hasFieldId()) {
      String name = fieldInfo.getFieldName();
      if (name == null || name.startsWith("$tag")) {
        return "id=" + fieldInfo.getFieldId();
      }
      return name + "(id=" + fieldInfo.getFieldId() + ")";
    }
    return fieldInfo.getFieldName();
  }

  /** Write class definition to buffer. */
  public void writeTypeDef(MemoryBuffer buffer) {
    buffer.writeBytes(encoded, 0, encoded.length);
  }

  /** Read class definition from buffer. */
  public static TypeDef readTypeDef(TypeResolver resolver, MemoryBuffer buffer) {
    if (resolver.isCrossLanguage()) {
      return TypeDefDecoder.decodeTypeDef((XtypeResolver) resolver, buffer, buffer.readInt64());
    }
    return NativeTypeDefDecoder.decodeTypeDef((ClassResolver) resolver, buffer, buffer.readInt64());
  }

  /** Decode an encoded class definition. */
  public static TypeDef readTypeDef(TypeResolver resolver, byte[] encoded) {
    return readTypeDef(resolver, MemoryBuffer.fromByteArray(encoded));
  }

  /** Read class definition from buffer. */
  public static TypeDef readTypeDef(TypeResolver resolver, MemoryBuffer buffer, long header) {
    if (resolver.isCrossLanguage()) {
      return TypeDefDecoder.decodeTypeDef((XtypeResolver) resolver, buffer, header);
    }
    return NativeTypeDefDecoder.decodeTypeDef((ClassResolver) resolver, buffer, header);
  }

  /**
   * Read class definition from buffer without resolving the root class in native mode, so
   * target-guided adaptation and compatible skip can handle unknown/unregistered BY_NAME schemas
   * under strict class registration policies.
   */
  @Internal
  public static TypeDef readTypeDefWithoutRootClass(
      TypeResolver resolver, MemoryBuffer buffer, long header) {
    if (resolver.isCrossLanguage()) {
      return TypeDefDecoder.decodeTypeDef((XtypeResolver) resolver, buffer, header);
    }
    return NativeTypeDefDecoder.decodeTypeDef((ClassResolver) resolver, buffer, header, false);
  }

  /** Decode a native class definition without resolving its root class. */
  @Internal
  public static TypeDef readTypeDefWithoutRootClass(ClassResolver resolver, byte[] encoded) {
    MemoryBuffer buffer = MemoryBuffer.fromByteArray(encoded);
    return NativeTypeDefDecoder.decodeTypeDef(resolver, buffer, buffer.readInt64(), false);
  }

  /** Read encoded class definition bytes from buffer. */
  public static byte[] readTypeDefBytes(TypeResolver resolver, MemoryBuffer buffer, long header) {
    if (resolver.isCrossLanguage()) {
      if ((header & COMPRESS_META_FLAG) != 0) {
        throw new DeserializationException("Compressed xlang TypeDef is not supported");
      }
      return NativeTypeDefDecoder.decodeTypeDefBuf(buffer, resolver, header).f1;
    }
    return NativeTypeDefDecoder.decodeTypeDefBuf(buffer, resolver, header).f1;
  }

  /**
   * Consolidate fields of <code>typeDef</code> with <code>cls</code>. If some field exists in
   * <code>cls</code> but not in <code>typeDef</code>, it won't be returned in final collection. If
   * some field exists in <code>typeDef</code> but not in <code> cls</code>, it will be added to
   * final collection.
   *
   * @param cls class load in current process.
   */
  public List<Descriptor> getDescriptors(TypeResolver resolver, Class<?> cls) {
    SharedRegistry sharedRegistry = resolver.getSharedRegistry();
    return sharedRegistry.getOrCreateTypeDefDescriptors(
        this, cls, () -> buildDescriptors(resolver, cls));
  }

  private List<Descriptor> buildDescriptors(TypeResolver resolver, Class<?> cls) {
    Collection<Descriptor> fieldDescriptors = resolver.getFieldDescriptors(cls, true);
    return buildDescriptors(resolver, cls, fieldDescriptors);
  }

  private List<Descriptor> buildDescriptors(
      TypeResolver resolver, Class<?> cls, Collection<Descriptor> fieldDescriptors) {
    boolean isXlang = resolver.isCrossLanguage();
    Map<String, Descriptor> descriptorsMap = new HashMap<>();
    Map<Integer, Descriptor> fieldIdToDescriptorMap = new HashMap<>();
    Map<String, Descriptor> xlangNameDescriptors = null;

    if (isXlang) {
      xlangNameDescriptors = new HashMap<>();
      // Xlang TypeDef flattens inherited fields and does not encode their Java declaring class.
      // Reuse the encoder's shadow/collision selection so name-based fields bind by the same
      // language-neutral identifier on both the schema and local descriptor sides.
      List<Descriptor> xlangDescriptors =
          TypeDefEncoder.dropShadowedXlangNameFields(cls, new ArrayList<>(fieldDescriptors));
      for (Descriptor descriptor : xlangDescriptors) {
        if (!descriptor.hasForyFieldId()) {
          xlangNameDescriptors.put(descriptor.getSnakeCaseName(), descriptor);
        }
      }
    }

    for (Descriptor descriptor : fieldDescriptors) {
      String fullName = descriptor.getDeclaringClass() + "." + descriptor.getName();
      if (descriptorsMap.put(fullName, descriptor) != null) {
        throw new IllegalStateException("Duplicate key");
      }
      if (descriptor.hasForyFieldId()) {
        int fieldId = descriptor.getForyFieldId();
        if (fieldIdToDescriptorMap.containsKey(fieldId)) {
          throw new IllegalArgumentException(
              "Duplicate field id "
                  + fieldId
                  + " for field "
                  + descriptor.getName()
                  + " in class "
                  + cls.getName());
        }
        fieldIdToDescriptorMap.put(fieldId, descriptor);
      }
    }
    Map<String, UnboundLayerAlignment> unboundLayerAlignments = null;
    List<String> localLayerNames = null;
    IdentityHashMap<Descriptor, Boolean> matchedUnboundDescriptors = null;
    if (!isXlang) {
      boolean hasUnboundLayer = false;
      for (FieldInfo fi : fieldsInfo) {
        if (fi.getDefinedClass().startsWith(UNBOUND_LAYER_PREFIX)) {
          hasUnboundLayer = true;
          break;
        }
      }
      if (hasUnboundLayer) {
        List<String> remoteLayers = new ArrayList<>();
        for (FieldInfo fi : fieldsInfo) {
          String dc = fi.getDefinedClass();
          if (remoteLayers.isEmpty() || !remoteLayers.get(remoteLayers.size() - 1).equals(dc)) {
            remoteLayers.add(dc);
          }
        }
        Map<String, Boolean> declaringClassSet = new HashMap<>();
        for (Descriptor d : fieldDescriptors) {
          declaringClassSet.put(d.getDeclaringClass(), Boolean.TRUE);
        }
        localLayerNames = new ArrayList<>();
        Map<String, Integer> localLayerIndexMap = new HashMap<>();
        for (Class<?> clz : ReflectionUtils.getAllClasses(cls, true)) {
          if (declaringClassSet.containsKey(clz.getName())) {
            localLayerIndexMap.put(clz.getName(), localLayerNames.size());
            localLayerNames.add(clz.getName());
          }
        }
        if (localLayerNames.isEmpty()) {
          localLayerIndexMap.put(cls.getName(), 0);
          localLayerNames.add(cls.getName());
        }
        // Align the full remote layer sequence against local layers using registered/named layers
        // as monotonic anchors so anonymous layers between anchors stay bound to their own segment.
        int remoteCount = remoteLayers.size();
        int localCount = localLayerNames.size();
        List<int[]> anchors = new ArrayList<>();
        anchors.add(new int[] {-1, -1});
        int prevLocalAnchor = -1;
        for (int r = 0; r < remoteCount; r++) {
          String remoteLayer = remoteLayers.get(r);
          if (!remoteLayer.startsWith(UNBOUND_LAYER_PREFIX)) {
            Integer localIdx = localLayerIndexMap.get(remoteLayer);
            if (localIdx != null && localIdx > prevLocalAnchor) {
              anchors.add(new int[] {r, localIdx});
              prevLocalAnchor = localIdx;
            }
          }
        }
        anchors.add(new int[] {remoteCount, localCount});
        unboundLayerAlignments = new HashMap<>();
        for (int a = 0; a < anchors.size() - 1; a++) {
          int remoteStart = anchors.get(a)[0] + 1;
          int remoteEnd = anchors.get(a + 1)[0];
          int localStart = anchors.get(a)[1] + 1;
          int localEnd = anchors.get(a + 1)[1];
          int remoteLen = remoteEnd - remoteStart;
          int localLen = localEnd - localStart;
          boolean exact = remoteLen == localLen;
          for (int r = remoteStart; r < remoteEnd; r++) {
            String remoteLayer = remoteLayers.get(r);
            if (remoteLayer.startsWith(UNBOUND_LAYER_PREFIX)) {
              int localIdx =
                  exact ? (localStart + (r - remoteStart)) : (localEnd - (remoteEnd - r));
              unboundLayerAlignments.put(
                  remoteLayer, new UnboundLayerAlignment(localIdx, localStart, localEnd, exact));
            }
          }
        }
        matchedUnboundDescriptors = new IdentityHashMap<>();
      }
    }

    List<Descriptor> descriptors = new ArrayList<>(fieldsInfo.size());
    Collection<Descriptor> remoteDescriptors = null;
    Map<String, Descriptor> remoteDescriptorsMap = null;
    Map<Integer, Descriptor> remoteFieldIdToDescriptorMap = null;
    Map<String, Map<String, Descriptor>> remoteDefinedClassDescriptors = new HashMap<>();
    Map<String, Map<Integer, Descriptor>> remoteDefinedClassFieldIds = new HashMap<>();
    for (FieldInfo fieldInfo : fieldsInfo) {
      Descriptor descriptor;
      if (fieldInfo.hasFieldId()) {
        descriptor = fieldIdToDescriptorMap.get(fieldInfo.getFieldId());
      } else if (isXlang) {
        descriptor =
            xlangNameDescriptors.get(
                StringUtils.lowerCamelToLowerUnderscore(fieldInfo.getFieldName()));
      } else {
        String fieldName = fieldInfo.getFieldName();
        String definedClass = fieldInfo.getDefinedClass();
        if (unboundLayerAlignments != null && definedClass.startsWith(UNBOUND_LAYER_PREFIX)) {
          UnboundLayerAlignment alignment = unboundLayerAlignments.get(definedClass);
          descriptor = null;
          if (alignment != null) {
            if (alignment.localIdx >= alignment.segmentLocalStart
                && alignment.localIdx < alignment.segmentLocalEnd) {
              Descriptor candidate =
                  descriptorsMap.get(localLayerNames.get(alignment.localIdx) + "." + fieldName);
              if (candidate != null && !matchedUnboundDescriptors.containsKey(candidate)) {
                descriptor = candidate;
              }
            }
            if (descriptor == null && !alignment.exactSegment) {
              // Search closest-to-leaf first within the anchor-bounded local segment only.
              for (int idx = alignment.segmentLocalEnd - 1;
                  idx >= alignment.segmentLocalStart;
                  idx--) {
                Descriptor candidate =
                    descriptorsMap.get(localLayerNames.get(idx) + "." + fieldName);
                if (candidate != null && !matchedUnboundDescriptors.containsKey(candidate)) {
                  descriptor = candidate;
                  break;
                }
              }
            }
            if (descriptor != null) {
              matchedUnboundDescriptors.put(descriptor, Boolean.TRUE);
            }
          }
        } else {
          // Match the wire declaring-class name before any compatibility fallback attempts to
          // resolve that name as a class.
          descriptor = descriptorsMap.get(definedClass + "." + fieldName);
        }
      }
      boolean remoteOnly = false;
      if (descriptor == null) {
        if (remoteDescriptors == null) {
          remoteDescriptors = tryLoadRemoteDescriptors(resolver, cls);
          if (remoteDescriptors != null) {
            remoteDescriptorsMap = new HashMap<>();
            remoteFieldIdToDescriptorMap = new HashMap<>();
            populateDescriptorMaps(
                remoteDescriptors, remoteDescriptorsMap, remoteFieldIdToDescriptorMap);
          }
        }
        if (remoteDescriptors != null) {
          if (fieldInfo.hasFieldId()) {
            descriptor = remoteFieldIdToDescriptorMap.get(fieldInfo.getFieldId());
          } else {
            descriptor =
                remoteDescriptorsMap.get(
                    fieldInfo.getDefinedClass() + "." + fieldInfo.getFieldName());
          }
          remoteOnly = descriptor != null;
        }
        if (descriptor == null) {
          String definedClass = fieldInfo.getDefinedClass();
          Map<String, Descriptor> definedClassDescriptors =
              remoteDefinedClassDescriptors.get(definedClass);
          Map<Integer, Descriptor> definedClassFieldIds =
              remoteDefinedClassFieldIds.get(definedClass);
          if (definedClassDescriptors == null) {
            Collection<Descriptor> descriptorsForDefinedClass =
                tryLoadDescriptorsForClassName(resolver, definedClass, cls);
            if (descriptorsForDefinedClass != null) {
              definedClassDescriptors = new HashMap<>();
              definedClassFieldIds = new HashMap<>();
              populateDescriptorMaps(
                  descriptorsForDefinedClass, definedClassDescriptors, definedClassFieldIds);
              remoteDefinedClassDescriptors.put(definedClass, definedClassDescriptors);
              remoteDefinedClassFieldIds.put(definedClass, definedClassFieldIds);
            }
          }
          if (definedClassDescriptors != null) {
            if (fieldInfo.hasFieldId()) {
              descriptor = definedClassFieldIds.get(fieldInfo.getFieldId());
            } else {
              descriptor =
                  definedClassDescriptors.get(
                      fieldInfo.getDefinedClass() + "." + fieldInfo.getFieldName());
            }
            remoteOnly = descriptor != null;
          }
        }
      }
      Descriptor resolved = fieldInfo.toDescriptor(resolver, descriptor);
      if (remoteOnly) {
        resolved =
            new DescriptorBuilder(resolved)
                .field(null)
                .readMethod(null)
                .writeMethod(null)
                .fieldConverter(null)
                .build();
      }
      descriptors.add(resolved);
    }
    return descriptors;
  }

  private static void populateDescriptorMaps(
      Collection<Descriptor> descriptors,
      Map<String, Descriptor> descriptorsMap,
      Map<Integer, Descriptor> fieldIdToDescriptorMap) {
    for (Descriptor descriptor : descriptors) {
      descriptorsMap.put(descriptor.getDeclaringClass() + "." + descriptor.getName(), descriptor);
      if (descriptor.hasForyFieldId()) {
        fieldIdToDescriptorMap.put(descriptor.getForyFieldId(), descriptor);
      }
    }
  }

  private Collection<Descriptor> tryLoadRemoteDescriptors(
      TypeResolver resolver, Class<?> localCls) {
    if (resolver.isCrossLanguage()
        || !(resolver instanceof ClassResolver)
        || UnknownClass.isUnknowClass(localCls)
        || isUnbound()
        || classSpec.entireClassName.startsWith(UNBOUND_LAYER_PREFIX)) {
      return null;
    }
    try {
      Class<?> remoteCls =
          ((ClassResolver) resolver)
              .loadClassForMeta(classSpec.entireClassName, classSpec.isEnum, classSpec.dimension);
      if (remoteCls == localCls || UnknownClass.class.isAssignableFrom(remoteCls)) {
        return null;
      }
      // Native TypeDef collection/map metadata intentionally does not carry Java implementation
      // classes. When the writer class is locally loadable, use its descriptors only to recover
      // descriptor-owned payload details such as primitive-list carriers; accessors are cleared
      // before the descriptor is returned so compatible readers still skip remote-only fields.
      return resolver.getFieldDescriptors(remoteCls, true);
    } catch (RuntimeException e) {
      return null;
    }
  }

  private Collection<Descriptor> tryLoadDescriptorsForClassName(
      TypeResolver resolver, String className, Class<?> localCls) {
    if (resolver.isCrossLanguage()
        || !(resolver instanceof ClassResolver)
        || UnknownClass.isUnknowClass(localCls)
        || className.startsWith(UNBOUND_LAYER_PREFIX)
        || UNBOUND_CLASS_NAME.equals(className)) {
      return null;
    }
    try {
      Class<?> remoteCls = ((ClassResolver) resolver).loadClassForMeta(className, false, -1);
      if (remoteCls == localCls || UnknownClass.class.isAssignableFrom(remoteCls)) {
        return null;
      }
      return resolver.getFieldDescriptors(remoteCls, true);
    } catch (RuntimeException e) {
      return null;
    }
  }

  public static TypeDef buildTypeDef(TypeResolver resolver, Class<?> cls) {
    return buildTypeDef(resolver, cls, true);
  }

  public static TypeDef buildTypeDef(TypeResolver resolver, Class<?> cls, boolean resolveParent) {
    if (resolver.isCrossLanguage()) {
      return TypeDefEncoder.buildTypeDef((XtypeResolver) resolver, cls);
    }
    return NativeTypeDefEncoder.buildTypeDefFromDescriptors(
        (ClassResolver) resolver,
        cls,
        NativeTypeDefEncoder.buildDescriptors(resolver, cls, resolveParent),
        resolveParent);
  }

  /** Build class definition from fields of class. */
  static TypeDef buildTypeDef(ClassResolver classResolver, Class<?> type, List<Field> fields) {
    return NativeTypeDefEncoder.buildTypeDef(classResolver, type, fields);
  }

  public TypeDef replaceRootClassTo(TypeResolver resolver, Class<?> targetCls) {
    if (isUnbound()) {
      return this;
    }
    String name = targetCls.getName();
    List<FieldInfo> fieldInfos =
        fieldsInfo.stream()
            .map(
                fieldInfo -> {
                  if (fieldInfo.definedClass.equals(classSpec.entireClassName)) {
                    return new FieldInfo(
                        name, fieldInfo.fieldName, fieldInfo.fieldType, fieldInfo.fieldId);
                  } else {
                    return fieldInfo;
                  }
                })
            .collect(Collectors.toList());
    // Keep the remote class spec/id/encoded metadata. Compatible readers still need the remote
    // schema identity to rebuild descriptor order; only root field ownership is rewritten so local
    // field matching by declaring class keeps the existing target-class semantics.
    return new TypeDef(classSpec, fieldInfos, id, encoded);
  }

  private static final class UnboundLayerAlignment {
    final int localIdx;
    final int segmentLocalStart;
    final int segmentLocalEnd;
    final boolean exactSegment;

    UnboundLayerAlignment(
        int localIdx, int segmentLocalStart, int segmentLocalEnd, boolean exactSegment) {
      this.localIdx = localIdx;
      this.segmentLocalStart = segmentLocalStart;
      this.segmentLocalEnd = segmentLocalEnd;
      this.exactSegment = exactSegment;
    }
  }
}
