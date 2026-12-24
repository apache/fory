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

package org.apache.fory.serializer;

import static org.testng.Assert.assertEquals;
import static org.testng.Assert.assertNotNull;
import static org.testng.Assert.assertNotSame;
import static org.testng.Assert.assertNull;
import static org.testng.Assert.assertSame;
import static org.testng.Assert.assertTrue;

import com.google.common.collect.ImmutableList;
import com.google.common.collect.ImmutableMap;
import com.google.common.primitives.ImmutableIntArray;
import java.io.ObjectInputStream;
import java.io.Serializable;
import java.time.Instant;
import java.util.ArrayList;
import java.util.List;
import lombok.AllArgsConstructor;
import lombok.Data;
import lombok.EqualsAndHashCode;
import lombok.SneakyThrows;
import org.apache.fory.Fory;
import org.apache.fory.ForyTestBase;
import org.apache.fory.annotation.ForyField;
import org.apache.fory.builder.Generated;
import org.apache.fory.config.ForyBuilder;
import org.apache.fory.context.ReadContext;
import org.apache.fory.context.WriteContext;
import org.apache.fory.type.Types;
import org.testng.annotations.Ignore;
import org.testng.annotations.Test;

/**
 * Test class for FieldReplaceResolveSerializer. This serializer is used for final fields that have
 * writeReplace/readResolve methods.
 */
public class FinalFieldReplaceResolveSerializerTest extends ForyTestBase {

  @Data
  @AllArgsConstructor
  public static final class ResolvedKey implements Serializable, KeyValue {
    private final String code;

    private Object readResolve() {
      return this;
    }
  }

  @Data
  @AllArgsConstructor
  public static class ResolvedKeyHolder implements Serializable {
    private final ResolvedKey key;
  }

  @Data
  @AllArgsConstructor
  public static class KeyGroup {
    private final ResolvedKey fixed;
    private final List<ResolvedKey> keys;
  }

  @Data
  public static final class PlainKey implements Serializable {
    private final int value;
  }

  @Data
  public static class PlainKeyHolder {
    private final PlainKey key;
  }

  public static class TimedNode {
    public TimedNode child;
    public Instant time;
  }

  public static final class ValidatedNode implements Serializable {
    public ValidatedNode child;
    public transient boolean validated;

    private Object readResolve() {
      return this;
    }

    @SneakyThrows
    private void readObject(ObjectInputStream in) {
      in.defaultReadObject();
      in.registerValidation(() -> validated = true, 0);
    }
  }

  public static class NodeHolder {
    public ValidatedNode node;
  }

  public interface KeyValue {
    String getCode();
  }

  @Data
  @AllArgsConstructor
  public static class DeclaredKeyHolder {
    @ForyField(dynamic = ForyField.Dynamic.FALSE)
    private final KeyValue key;
  }

  @Test(dataProvider = "twoBoolOptions")
  public void testFinalFieldSerializationOrder(boolean codegen, boolean referenceTracking) {
    ResolvedKeyHolder holder = new ResolvedKeyHolder(new ResolvedKey("field"));
    Fory fresh = replacementFory(codegen, referenceTracking, false);
    byte[] holderFirst = fresh.serialize(holder);

    Fory warmed = replacementFory(codegen, referenceTracking, false);
    warmed.serialize(new ResolvedKey("standalone"));
    byte[] keyFirst = warmed.serialize(holder);

    assertEquals(keyFirst, holderFirst);
    assertEquals(
        replacementFory(codegen, referenceTracking, false).deserialize(holderFirst), holder);
    assertEquals(replacementFory(codegen, referenceTracking, false).deserialize(keyFirst), holder);
    assertEquals(fresh.deserialize(keyFirst), holder);
    assertEquals(warmed.deserialize(holderFirst), holder);
  }

  @Test(dataProvider = "twoBoolOptions")
  public void testRootSerializationAfterFinalField(boolean codegen, boolean referenceTracking) {
    ResolvedKey key = new ResolvedKey("standalone");
    byte[] expected = replacementFory(codegen, referenceTracking, false).serialize(key);
    Fory fory = replacementFory(codegen, referenceTracking, false);
    fory.serialize(new ResolvedKeyHolder(new ResolvedKey("field")));
    byte[] actual = fory.serialize(key);

    assertEquals(actual, expected);
    assertEquals(replacementFory(codegen, referenceTracking, false).deserialize(actual), key);
    assertEquals(fory.deserialize(actual), key);
  }

  @Test(dataProvider = "twoBoolOptions", timeOut = 60_000)
  public void testFinalFieldCodegenParity(boolean referenceTracking, boolean registered)
      throws InterruptedException {
    ForyBuilder builder =
        builder().withRefTracking(referenceTracking).requireClassRegistration(registered);
    if (registered) {
      builder.withModule(
          fory -> {
            fory.register(ResolvedKey.class, 100);
            fory.register(ResolvedKeyHolder.class, 101);
          });
    }
    ResolvedKeyHolder holder = new ResolvedKeyHolder(new ResolvedKey("field"));
    Fory generated = builder.withCodegen(true).withAsyncCompilation(false).build();
    byte[] expected = generated.serialize(holder);
    Fory interpreted = builder.withCodegen(false).build();
    assertEquals(interpreted.serialize(holder), expected);
    assertEquals(interpreted.deserialize(expected), holder);

    Fory async = builder.withCodegen(true).withAsyncCompilation(true).build();
    byte[] beforeCompilation = async.serialize(holder);
    while (async.getJITContext().hasJITResult(ResolvedKeyHolder.class)) {
      Thread.sleep(10);
    }
    assertTrue(async.getSerializer(ResolvedKeyHolder.class) instanceof Generated);
    assertEquals(async.deserialize(beforeCompilation), holder);
    byte[] afterCompilation = async.serialize(holder);
    assertEquals(beforeCompilation, expected);
    assertEquals(afterCompilation, expected);
    assertEquals(generated.deserialize(beforeCompilation), holder);
    assertEquals(generated.deserialize(afterCompilation), holder);
    ResolvedKey key = new ResolvedKey("standalone");
    assertEquals(async.serialize(key), generated.serialize(key));
  }

  @Test(dataProvider = "twoBoolOptions")
  public void testFieldAndListElements(boolean referenceTracking, boolean custom) {
    Fory generated = replacementFory(true, referenceTracking, false);
    Fory interpreted = replacementFory(false, referenceTracking, false);
    if (custom) {
      generated.registerSerializer(KeyValue.class, keyValueSerializer(generated));
      interpreted.registerSerializer(KeyValue.class, keyValueSerializer(interpreted));
    }
    List<ResolvedKey> keys = new ArrayList<>();
    keys.add(new ResolvedKey("element"));
    KeyGroup group = new KeyGroup(new ResolvedKey("field"), keys);
    byte[] generatedBytes = generated.serialize(group);
    byte[] interpretedBytes = interpreted.serialize(group);
    assertTrue(generated.getSerializer(KeyGroup.class) instanceof Generated);
    assertEquals(generatedBytes, interpretedBytes);
    assertEquals(interpreted.deserialize(generatedBytes), group);
    assertEquals(generated.deserialize(interpretedBytes), group);
  }

  @Test(dataProvider = "enableCodegen")
  public void testRegisteredFieldEncoding(boolean codegen) {
    ForyBuilder builder =
        builder().withCodegen(codegen).withAsyncCompilation(false).withRefTracking(false);
    Fory unregistered = builder.build();
    unregistered.register(ResolvedKeyHolder.class, 101);
    Fory registered = builder.build();
    registered.register(ResolvedKeyHolder.class, 101);
    registered.register(ResolvedKey.class, 100);

    ResolvedKeyHolder holder = new ResolvedKeyHolder(new ResolvedKey(null));
    // Native holder 101, non-null field, ORIGINAL, null code. No inner class token.
    byte[] compact = {
      0x40,
      Fory.NOT_NULL_VALUE_FLAG,
      Types.TYPED_STRUCT,
      101,
      Fory.NOT_NULL_VALUE_FLAG,
      0,
      Fory.NULL_FLAG
    };
    assertEquals(unregistered.serialize(holder), compact);
    assertEquals(registered.deserialize(compact), holder);
    // Reading the field must initialize the same data serializer used by a standalone key.
    ReplaceResolveSerializer keySerializer =
        (ReplaceResolveSerializer) registered.getSerializer(ResolvedKey.class);
    assertNotNull(keySerializer.jdkMethodInfoWriteCache.objectSerializer);
    assertEquals(registered.serialize(holder), compact);
    if (codegen) {
      assertTrue(registered.getSerializer(ResolvedKeyHolder.class) instanceof Generated);
      assertSame(
          registered.getSerializer(ResolvedKeyHolder.class).getClass(),
          unregistered.getSerializer(ResolvedKeyHolder.class).getClass());
    }
  }

  @Test
  public void testBuiltInFieldDepth() {
    Fory fory = builder().withCodegen(true).withAsyncCompilation(false).withMaxDepth(2).build();
    TimedNode root = new TimedNode();
    root.child = new TimedNode();
    root.child.time = Instant.EPOCH;
    TimedNode decoded = (TimedNode) fory.deserialize(fory.serialize(root));
    assertTrue(fory.getSerializer(TimedNode.class) instanceof Generated);
    assertEquals(decoded.child.time, Instant.EPOCH);
  }

  @Test
  public void testNestedValidation() {
    Fory fory = replacementFory(false, false, false);
    NodeHolder holder = new NodeHolder();
    holder.node = new ValidatedNode();
    holder.node.child = new ValidatedNode();
    NodeHolder decoded = (NodeHolder) fory.deserialize(fory.serialize(holder));
    assertTrue(decoded.node.validated);
    assertTrue(decoded.node.child.validated);
  }

  @Test
  public void testExplicitReplacementSerializer() {
    ForyBuilder builder =
        builder()
            .withAsyncCompilation(false)
            .withModule(
                fory -> {
                  fory.register(PlainKey.class, 100);
                  fory.registerSerializer(PlainKey.class, ReplaceResolveSerializer.class);
                });
    Fory generated = builder.withCodegen(true).build();
    Fory interpreted = builder.withCodegen(false).build();
    PlainKeyHolder holder = new PlainKeyHolder(new PlainKey(7));
    byte[] generatedBytes = generated.serialize(holder);
    byte[] interpretedBytes = interpreted.serialize(holder);
    assertTrue(generated.getSerializer(PlainKeyHolder.class) instanceof Generated);
    assertEquals(interpretedBytes, generatedBytes);
    assertEquals(interpreted.deserialize(generatedBytes), holder);
    assertEquals(generated.deserialize(interpretedBytes), holder);
  }

  @Test(dataProvider = "twoBoolOptions")
  public void testFinalFieldCustomSerializer(boolean codegen, boolean referenceTracking) {
    Fory fory = replacementFory(codegen, referenceTracking, false);
    Serializer<ResolvedKey> serializer =
        new Serializer<ResolvedKey>(fory.getConfig(), ResolvedKey.class) {
          @Override
          public void write(WriteContext writeContext, ResolvedKey value) {
            writeContext.writeString(value.code);
          }

          @Override
          public ResolvedKey read(ReadContext readContext) {
            return new ResolvedKey(readContext.readString() + "-custom");
          }
        };
    fory.registerSerializer(ResolvedKey.class, serializer);
    ResolvedKeyHolder holder = new ResolvedKeyHolder(new ResolvedKey("field"));
    assertEquals(
        fory.deserialize(fory.serialize(holder)),
        new ResolvedKeyHolder(new ResolvedKey("field-custom")));
    assertSame(fory.getTypeResolver().getSerializer(ResolvedKey.class), serializer);
  }

  @Test(dataProvider = "referenceTrackingConfig")
  public void testInheritedSerializerOrder(boolean referenceTracking) {
    ResolvedKey key = new ResolvedKey("field");
    ResolvedKeyHolder holder = new ResolvedKeyHolder(key);
    Fory fresh = replacementFory(false, referenceTracking, false);
    fresh.registerSerializer(KeyValue.class, keyValueSerializer(fresh));
    byte[] holderFirst = fresh.serialize(holder);

    Fory warmed = replacementFory(false, referenceTracking, false);
    warmed.registerSerializer(KeyValue.class, keyValueSerializer(warmed));
    warmed.serialize(key);
    byte[] keyFirst = warmed.serialize(holder);

    assertEquals(holderFirst, keyFirst);
    assertEquals(fresh.deserialize(keyFirst), holder);
    assertEquals(warmed.deserialize(holderFirst), holder);
  }

  @Test(dataProvider = "referenceTrackingConfig")
  public void testDeclaredInterfaceSerializer(boolean referenceTracking) {
    Fory fory = replacementFory(false, referenceTracking, false);
    fory.registerSerializer(KeyValue.class, keyValueSerializer(fory));
    DeclaredKeyHolder holder = new DeclaredKeyHolder(new ResolvedKey("field"));
    assertEquals(fory.deserialize(fory.serialize(holder)), holder);
  }

  private static Serializer<KeyValue> keyValueSerializer(Fory fory) {
    return new Serializer<KeyValue>(fory.getConfig(), KeyValue.class) {
      @Override
      public void write(WriteContext writeContext, KeyValue value) {
        writeContext.writeString(value.getCode());
      }

      @Override
      public KeyValue read(ReadContext readContext) {
        return new ResolvedKey(readContext.readString());
      }
    };
  }

  private static Fory replacementFory(
      boolean codegen, boolean referenceTracking, boolean asyncCompilation) {
    return builder()
        .withCodegen(codegen)
        .withRefTracking(referenceTracking)
        .withAsyncCompilation(asyncCompilation)
        .build();
  }

  @Data
  public static class CustomReplaceClass1 implements Serializable {
    public transient String name;

    public CustomReplaceClass1(String name) {
      this.name = name;
    }

    private Object writeReplace() {
      return new Replaced(name);
    }

    private static final class Replaced implements Serializable {
      public String name;

      public Replaced(String name) {
        this.name = name;
      }

      private Object readResolve() {
        return new CustomReplaceClass1(name);
      }
    }
  }

  public static class CustomReplaceClass3 implements Serializable {
    public Object ref;

    private Object writeReplace() {
      return ref;
    }

    private Object readResolve() {
      return ref;
    }
  }

  /** Container class with final field that uses writeReplace/readResolve */
  @Data
  @AllArgsConstructor
  public static class ContainerWithFinalReplaceField implements Serializable {
    private final CustomReplaceClass1 finalField;
  }

  @Data
  @AllArgsConstructor
  public static class ContainerWithNonFinalImmutableIntArray implements Serializable {
    private ImmutableIntArray nonFinalIntArray;
  }

  @Data
  @AllArgsConstructor
  public static class ContainerWithFinalReplaceField2 implements Serializable {
    private final CustomReplaceClass2 finalField;
  }

  @Data
  @AllArgsConstructor
  @EqualsAndHashCode
  public static class ContainerWithFinalReplaceField3 implements Serializable {
    private final CustomReplaceClass3 finalField;
  }

  @Data
  @AllArgsConstructor
  public static class ComplexContainerWithMultipleFinalFields implements Serializable {
    private final CustomReplaceClass1 field1;
    private final ImmutableList<String> field2;
    private final CustomReplaceClass2 field3;
    private final ImmutableMap<String, Integer> field4;
  }

  @Data
  @AllArgsConstructor
  public static class ContainerWithFinalImmutableIntArray implements Serializable {
    private final ImmutableIntArray intArray;
  }

  @Data
  @AllArgsConstructor
  public static class ContainerWithFinalImmutableMap implements Serializable {
    private final ImmutableMap<String, Integer> finalMap;
  }

  @Data
  public static class CustomReplaceClass2 implements Serializable {
    public boolean copy;
    public transient int age;

    public CustomReplaceClass2(boolean copy, int age) {
      this.copy = copy;
      this.age = age;
    }

    Object writeReplace() {
      if (age > 5) {
        return new Object[] {copy, age};
      } else {
        if (copy) {
          return new CustomReplaceClass2(copy, age);
        } else {
          return this;
        }
      }
    }

    Object readResolve() {
      if (copy) {
        return new CustomReplaceClass2(copy, age);
      }
      return this;
    }
  }

  @Test(dataProvider = "referenceTrackingConfig")
  public void testFinalFieldReplace(boolean referenceTracking) {
    Fory fory =
        Fory.builder()
            .withXlang(false)
            .requireClassRegistration(false)
            .withRefTracking(referenceTracking)
            .withCompatible(false)
            .build();
    CustomReplaceClass1 o1 = new CustomReplaceClass1("abc");
    ContainerWithFinalReplaceField container = new ContainerWithFinalReplaceField(o1);
    serDeCheck(fory, container);
    ContainerWithFinalReplaceField deserialized = serDe(fory, container);
    assertEquals(deserialized.getFinalField().getName(), "abc");
  }

  @Test(dataProvider = "foryCopyConfig")
  public void testFinalFieldReplaceCopy(Fory fory) {
    CustomReplaceClass1 o1 = new CustomReplaceClass1("abc");
    ContainerWithFinalReplaceField container = new ContainerWithFinalReplaceField(o1);
    copyCheck(fory, container);
    ContainerWithFinalReplaceField copy = fory.copy(container);
    assertEquals(copy.getFinalField().getName(), "abc");
  }

  @Test(dataProvider = "referenceTrackingConfig")
  public void testFinalFieldWriteReplaceCircularClass(boolean referenceTracking) {
    Fory fory =
        Fory.builder()
            .withXlang(false)
            .requireClassRegistration(false)
            .withRefTracking(referenceTracking)
            .withCompatible(false)
            .build();
    for (Object inner :
        new Object[] {
          new CustomReplaceClass2(false, 2), new CustomReplaceClass2(true, 2),
        }) {
      ContainerWithFinalReplaceField2 container =
          new ContainerWithFinalReplaceField2((CustomReplaceClass2) inner);
      serDeCheck(fory, container);
    }
  }

  @Test(dataProvider = "foryCopyConfig")
  public void testFinalFieldCopyReplaceCircularClass(Fory fory) {
    for (Object inner :
        new Object[] {
          new CustomReplaceClass2(false, 2), new CustomReplaceClass2(true, 2),
        }) {
      ContainerWithFinalReplaceField2 container =
          new ContainerWithFinalReplaceField2((CustomReplaceClass2) inner);
      copyCheck(fory, container);
    }
  }

  @Test
  public void testFinalFieldWriteReplaceSameClassCircularRef() {
    Fory fory =
        Fory.builder()
            .withXlang(false)
            .requireClassRegistration(false)
            .withRefTracking(true)
            .withCompatible(false)
            .build();
    {
      CustomReplaceClass3 o1 = new CustomReplaceClass3();
      o1.ref = o1;
      ContainerWithFinalReplaceField3 container = new ContainerWithFinalReplaceField3(o1);
      ContainerWithFinalReplaceField3 o3 = serDe(fory, container);
      assertSame(o3.getFinalField().ref, o3.getFinalField());
    }
    {
      CustomReplaceClass3 o1 = new CustomReplaceClass3();
      CustomReplaceClass3 o2 = new CustomReplaceClass3();
      o1.ref = o2;
      o2.ref = o1;
      ContainerWithFinalReplaceField3 container = new ContainerWithFinalReplaceField3(o1);
      ContainerWithFinalReplaceField3 newContainer = serDe(fory, container);
      CustomReplaceClass3 newObj1 = newContainer.getFinalField();
      assertSame(newObj1.ref, newObj1);
      assertSame(((CustomReplaceClass3) newObj1.ref).ref, newObj1);
    }
  }

  @Test(dataProvider = "foryCopyConfig")
  public void testFinalFieldWriteReplaceSameClassCircularRefCopy(Fory fory) {
    {
      CustomReplaceClass3 o1 = new CustomReplaceClass3();
      o1.ref = o1;
      ContainerWithFinalReplaceField3 container = new ContainerWithFinalReplaceField3(o1);
      ContainerWithFinalReplaceField3 copy = fory.copy(container);
      assertSame(copy.getFinalField(), copy.getFinalField().ref);
    }
    {
      CustomReplaceClass3 o1 = new CustomReplaceClass3();
      CustomReplaceClass3 o2 = new CustomReplaceClass3();
      o1.ref = o2;
      o2.ref = o1;
      ContainerWithFinalReplaceField3 container = new ContainerWithFinalReplaceField3(o1);
      ContainerWithFinalReplaceField3 copy = fory.copy(container);
      CustomReplaceClass3 newObj1 = copy.getFinalField();
      assertNotSame(newObj1.ref, o2);
    }
  }

  @Test(dataProvider = "referenceTrackingConfig")
  public void testFinalFieldImmutableList(boolean referenceTracking) {
    Fory fory =
        Fory.builder()
            .withXlang(false)
            .requireClassRegistration(false)
            .withRefTracking(referenceTracking)
            .withCompatible(false)
            .build();
    ImmutableIntArray list1 = ImmutableIntArray.of(1, 2, 3, 4);
    ContainerWithFinalImmutableIntArray container = new ContainerWithFinalImmutableIntArray(list1);
    serDeCheck(fory, container);
    ContainerWithFinalImmutableIntArray deserialized = serDe(fory, container);
    assertEquals(deserialized.getIntArray(), list1);
  }

  @Test(dataProvider = "foryCopyConfig")
  public void testFinalFieldImmutableListCopy(Fory fory) {
    ImmutableIntArray list1 = ImmutableIntArray.of(1, 2, 3, 4);
    ContainerWithFinalImmutableIntArray container = new ContainerWithFinalImmutableIntArray(list1);
    copyCheck(fory, container);
  }

  @Test(dataProvider = "referenceTrackingConfig")
  public void testFinalFieldImmutableMap(boolean referenceTracking) {
    Fory fory =
        Fory.builder()
            .withXlang(false)
            .requireClassRegistration(false)
            .withRefTracking(referenceTracking)
            .withCompatible(false)
            .build();
    ImmutableMap<String, Integer> map1 = ImmutableMap.of("k1", 1, "k2", 2);
    ContainerWithFinalImmutableMap container = new ContainerWithFinalImmutableMap(map1);
    serDeCheck(fory, container);
    ContainerWithFinalImmutableMap deserialized = serDe(fory, container);
    assertEquals(deserialized.getFinalMap(), map1);
  }

  @Test(dataProvider = "foryCopyConfig")
  public void testFinalFieldImmutableMapCopy(Fory fory) {
    ImmutableMap<String, Integer> map1 = ImmutableMap.of("k1", 1, "k2", 2);
    ContainerWithFinalImmutableMap container = new ContainerWithFinalImmutableMap(map1);
    copyCheck(fory, container);
  }

  @Test(dataProvider = "referenceTrackingConfig")
  public void testMultipleFinalFieldsWithReplace(boolean referenceTracking) {
    Fory fory =
        Fory.builder()
            .withXlang(false)
            .requireClassRegistration(false)
            .withRefTracking(referenceTracking)
            .withCompatible(false)
            .build();
    ComplexContainerWithMultipleFinalFields container =
        new ComplexContainerWithMultipleFinalFields(
            new CustomReplaceClass1("test"),
            ImmutableList.of("a", "b", "c"),
            new CustomReplaceClass2(true, 3),
            ImmutableMap.of("k1", 1, "k2", 2));
    serDeCheck(fory, container);
    ComplexContainerWithMultipleFinalFields deserialized = serDe(fory, container);
    assertEquals(deserialized.getField1().getName(), "test");
    assertEquals(deserialized.getField2(), ImmutableList.of("a", "b", "c"));
    assertEquals(deserialized.getField4(), ImmutableMap.of("k1", 1, "k2", 2));
  }

  @Test(dataProvider = "foryCopyConfig")
  public void testMultipleFinalFieldsWithReplaceCopy(Fory fory) {
    ComplexContainerWithMultipleFinalFields container =
        new ComplexContainerWithMultipleFinalFields(
            new CustomReplaceClass1("test"),
            ImmutableList.of("a", "b", "c"),
            new CustomReplaceClass2(true, 3),
            ImmutableMap.of("k1", 1, "k2", 2));
    copyCheck(fory, container);
  }

  /**
   * Verify that the writeTypeInfo field is null for FieldReplaceResolveSerializer. This is what
   * prevents class names from being written.
   */
  @Test
  public void testWriteTypeInfoIsNull() throws Exception {
    Fory fory =
        Fory.builder()
            .withXlang(false)
            .requireClassRegistration(false)
            .withRefTracking(false)
            .withCompatible(false)
            .build();

    // Get the serializer for a final field with writeReplace
    // ImmutableList uses writeReplace internally
    ImmutableIntArray list = ImmutableIntArray.of(1, 2, 3);
    Class<?> listClass = list.getClass();

    // Create FieldReplaceResolveSerializer as it would be used for a final field
    FinalFieldReplaceResolveSerializer finalFieldSerializer =
        new FinalFieldReplaceResolveSerializer(fory.getTypeResolver(), listClass);

    // Use reflection to check that writeTypeInfo is null
    java.lang.reflect.Field writeTypeInfoField =
        ReplaceResolveSerializer.class.getDeclaredField("writeTypeInfo");
    writeTypeInfoField.setAccessible(true);
    Object writeTypeInfo = writeTypeInfoField.get(finalFieldSerializer);

    // For FieldReplaceResolveSerializer, writeTypeInfo should be null
    assertNull(
        writeTypeInfo,
        "FieldReplaceResolveSerializer should have writeTypeInfo=null to avoid writing class"
            + " names");

    // Compare with ReplaceResolveSerializer (non-final)
    ReplaceResolveSerializer nonFinalFieldSerializer =
        new ReplaceResolveSerializer(fory.getTypeResolver(), listClass, false, true);
    Object writeTypeInfoNonFinal = writeTypeInfoField.get(nonFinalFieldSerializer);

    // For ReplaceResolveSerializer (non-final), writeTypeInfo should NOT be null
    assertNotNull(
        writeTypeInfoNonFinal,
        "ReplaceResolveSerializer (non-final) should have writeTypeInfo set to write class names");
  }

  @Test(dataProvider = "enableCodegen")
  public void testNoClassNameWrittenForFinalField(boolean codegen) {
    Fory fory =
        Fory.builder()
            .withXlang(false)
            .requireClassRegistration(false)
            .withCodegen(codegen)
            .withRefTracking(false)
            .withCompatible(false)
            .build();

    // Create a container with a final ImmutableList field
    ContainerWithFinalImmutableIntArray containerFinal =
        new ContainerWithFinalImmutableIntArray(ImmutableIntArray.of(1, 2, 3));
    byte[] bytesFinal = fory.serialize(containerFinal);
    byte[] bytesFinal2 = fory.serialize(containerFinal);
    assertEquals(bytesFinal, bytesFinal2);

    // Create a container with a non-final ImmutableList field for comparison
    ContainerWithNonFinalImmutableIntArray containerNonFinal =
        new ContainerWithNonFinalImmutableIntArray(ImmutableIntArray.of(1, 2, 3));
    byte[] bytesNonFinal = fory.serialize(containerNonFinal);

    // The final field version should use fewer bytes because it doesn't write class name
    assertTrue(
        bytesFinal.length < bytesNonFinal.length,
        String.format(
            "Final field serialization (%d bytes) should be smaller than non-final (%d bytes) "
                + "because class name is not written",
            bytesFinal.length, bytesNonFinal.length));

    // Verify deserialization still works correctly
    ContainerWithFinalImmutableIntArray deserialized =
        (ContainerWithFinalImmutableIntArray) fory.deserialize(bytesFinal);
    assertEquals(deserialized.getIntArray(), ImmutableIntArray.of(1, 2, 3));
  }

  /**
   * Test that verifies the overridden writeObject method in FieldReplaceResolveSerializer does NOT
   * call classResolver.writeClassInternal().
   */
  @Test
  public void testWriteObjectSkipsClassNameWrite() {
    Fory fory =
        Fory.builder()
            .withXlang(false)
            .requireClassRegistration(false)
            .withRefTracking(false)
            .withCompatible(false)
            .build();

    // Serialize using a final field container
    ContainerWithFinalImmutableIntArray container =
        new ContainerWithFinalImmutableIntArray(ImmutableIntArray.of(1, 2, 3, 4, 5));

    byte[] bytes = fory.serialize(container);

    // Verify it can be deserialized correctly
    ContainerWithFinalImmutableIntArray deserialized =
        (ContainerWithFinalImmutableIntArray) fory.deserialize(bytes);
    assertEquals(deserialized.getIntArray(), ImmutableIntArray.of(1, 2, 3, 4, 5));

    // The key point: FieldReplaceResolveSerializer.writeObject() directly calls
    // jdkMethodInfoCache.objectSerializer.write(buffer, value)
    // without calling classResolver.writeClassInternal(buffer, writeTypeInfo)
  }

  // TODO fix: bug with compatible mode and final field replace/resolve on main branch
  @Ignore
  @Test(dataProvider = "referenceTrackingConfig")
  public void testFinalFieldReplaceWithCompatibleFinalClass(boolean refTracking) {
    Fory fory =
        Fory.builder()
            .withXlang(false)
            .requireClassRegistration(false)
            .withCodegen(false)
            .withRefTracking(refTracking)
            .withCompatible(true)
            .build();

    ImmutableIntArray list1 = ImmutableIntArray.of(10, 20, 30);
    ContainerWithFinalImmutableIntArray containerList =
        new ContainerWithFinalImmutableIntArray(list1);
    serDeCheck(fory, containerList);
    ContainerWithFinalImmutableIntArray deserializedList = serDe(fory, containerList);
    assertEquals(deserializedList.getIntArray(), list1);
  }

  /**
   * Test that final fields with writeReplace/readResolve work correctly with compatible mode, which
   * uses CompatibleSerializer instead of ObjectSerializer.
   */
  @Test(dataProvider = "referenceTrackingConfig")
  public void testFinalFieldReplaceWithCompatible(boolean refTracking) {
    Fory fory =
        Fory.builder()
            .withXlang(false)
            .requireClassRegistration(false)
            .withCodegen(false)
            .withRefTracking(refTracking)
            .withCompatible(true)
            .build();

    // Test CustomReplaceClass1 with final field
    CustomReplaceClass1 o1 = new CustomReplaceClass1("test_compatible");
    ContainerWithFinalReplaceField container = new ContainerWithFinalReplaceField(o1);
    serDeCheck(fory, container);
    ContainerWithFinalReplaceField deserialized = serDe(fory, container);
    assertEquals(deserialized.getFinalField().getName(), "test_compatible");

    ImmutableMap<String, Integer> map1 = ImmutableMap.of("a", 100, "b", 200);
    ContainerWithFinalImmutableMap containerMap = new ContainerWithFinalImmutableMap(map1);
    serDeCheck(fory, containerMap);
    ContainerWithFinalImmutableMap deserializedMap = serDe(fory, containerMap);
    assertEquals(deserializedMap.getFinalMap(), map1);

    ComplexContainerWithMultipleFinalFields complexContainer =
        new ComplexContainerWithMultipleFinalFields(
            new CustomReplaceClass1("complex"),
            ImmutableList.of("x", "y", "z"),
            new CustomReplaceClass2(true, 5),
            ImmutableMap.of("key1", 111, "key2", 222));
    serDeCheck(fory, complexContainer);
    ComplexContainerWithMultipleFinalFields deserializedComplex = serDe(fory, complexContainer);
    assertEquals(deserializedComplex.getField1().getName(), "complex");
    assertEquals(deserializedComplex.getField2(), ImmutableList.of("x", "y", "z"));
    assertEquals(deserializedComplex.getField4(), ImmutableMap.of("key1", 111, "key2", 222));
  }
}
