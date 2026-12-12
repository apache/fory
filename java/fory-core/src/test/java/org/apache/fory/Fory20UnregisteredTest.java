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

import static org.testng.Assert.assertEquals;
import static org.testng.Assert.assertNotNull;
import static org.testng.Assert.assertSame;
import static org.testng.Assert.assertThrows;
import static org.testng.Assert.assertTrue;

import java.io.Externalizable;
import java.io.IOException;
import java.io.ObjectInput;
import java.io.ObjectInputStream;
import java.io.ObjectOutput;
import java.io.ObjectOutputStream;
import java.io.Serializable;
import java.util.Arrays;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Set;
import lombok.AllArgsConstructor;
import lombok.Data;
import lombok.NoArgsConstructor;
import org.apache.fory.annotation.ForyField;
import org.apache.fory.annotation.Nullable;
import org.apache.fory.annotation.Ref;
import org.apache.fory.context.MetaReadContext;
import org.apache.fory.context.MetaWriteContext;
import org.apache.fory.exception.ClassUnregisteredException;
import org.apache.fory.exception.ForyException;
import org.apache.fory.exception.InsecureException;
import org.apache.fory.memory.MemoryBuffer;
import org.apache.fory.reflect.TypeRef;
import org.apache.fory.serializer.UnknownClass.UnknownStruct;
import org.apache.fory.type.Types;
import org.apache.fory.type.union.Union;
import org.apache.fory.type.union.Union2;
import org.testng.annotations.DataProvider;
import org.testng.annotations.Test;

public class Fory20UnregisteredTest extends ForyTestBase {

  public enum Status {
    CREATED,
    PAID,
    SHIPPED
  }

  @Data
  @NoArgsConstructor
  @AllArgsConstructor
  public static class Item {
    public String sku;
    public int qty;
    public double price;
  }

  @Data
  @NoArgsConstructor
  @AllArgsConstructor
  public static class Order {
    public long id;
    public String customer;
    public Status status;
    @Nullable public Item primaryItem;
    @Nullable public List<Item> items;
    @Nullable public Map<String, Item> itemByCode;
  }

  @Data
  @NoArgsConstructor
  @AllArgsConstructor
  public static class OrderV2 {
    public long id;
    public String customer;
    public Status status;
    public String extraNote;
  }

  @Data
  @NoArgsConstructor
  @AllArgsConstructor
  public static class Point2D {
    public double x;
    public double y;
  }

  @Data
  @NoArgsConstructor
  @AllArgsConstructor
  public static class Vector2D {
    public double x;
    public double y;
  }

  @Data
  @NoArgsConstructor
  @AllArgsConstructor
  public static class PointAndVector {
    public Point2D point;
    public Vector2D vector;
  }

  @Data
  @NoArgsConstructor
  @AllArgsConstructor
  public static class PageResult<T> {
    public int total;
    public T primary;
    public List<T> items;
    public Map<String, T> byKey;
  }

  @Data
  @NoArgsConstructor
  @AllArgsConstructor
  public static class ComplexEnvelope {
    public PageResult<Item> page;
    public Union2<Item, Order> choice;
    public Item[] itemArray;
    public Map<String, List<Item>> grouped;
  }

  @Data
  @NoArgsConstructor
  @AllArgsConstructor
  public static class BaseEntity {
    public long id;
    public String label;
  }

  public static class SubEntity extends BaseEntity {
    public String detail;

    public SubEntity() {}

    public SubEntity(long id, String label, String detail) {
      super(id, label);
      this.detail = detail;
    }

    @Override
    public boolean equals(Object o) {
      if (this == o) {
        return true;
      }
      if (!(o instanceof SubEntity)) {
        return false;
      }
      if (!super.equals(o)) {
        return false;
      }
      SubEntity subEntity = (SubEntity) o;
      return Objects.equals(detail, subEntity.detail);
    }

    @Override
    public int hashCode() {
      return Objects.hash(super.hashCode(), detail);
    }
  }

  @Data
  @NoArgsConstructor
  @AllArgsConstructor
  public static class HolderWithBase {
    @ForyField(dynamic = ForyField.Dynamic.TRUE)
    public BaseEntity entity;
  }

  @Data
  @NoArgsConstructor
  @AllArgsConstructor
  public static class SharedRefSender {
    @Ref public Order first;
    @Ref public Order second;
  }

  @Data
  @NoArgsConstructor
  @AllArgsConstructor
  public static class SharedRefMismatchReceiver {
    @Ref private OrderV2 first;
    @Ref private Order second;
  }

  public static class CustomReadObjectClass implements Serializable {
    public int x = 1;

    private void writeObject(ObjectOutputStream out) throws IOException {
      out.defaultWriteObject();
    }

    private void readObject(ObjectInputStream in) throws IOException, ClassNotFoundException {
      in.defaultReadObject();
    }
  }

  public static class CustomExternalizableClass implements Externalizable {
    public int x = 1;

    public CustomExternalizableClass() {}

    @Override
    public void writeExternal(ObjectOutput out) throws IOException {
      out.writeInt(x);
    }

    @Override
    public void readExternal(ObjectInput in) throws IOException {
      x = in.readInt();
    }
  }

  public static class CustomBlockedException extends RuntimeException {
    public CustomBlockedException() {
      super("blocked");
    }
  }

  private static Order sampleOrder() {
    Item i1 = new Item("SKU-1", 2, 19.5);
    Item i2 = new Item("SKU-2", 5, 3.25);
    Map<String, Item> byCode = new HashMap<>();
    byCode.put("a", i1);
    byCode.put("b", i2);
    return new Order(42L, "alice", Status.PAID, i1, Arrays.asList(i1, i2), byCode);
  }

  @DataProvider
  public static Object[][] modesMatrix() {
    return new Object[][] {
      {true, true, true, false},
      {true, true, false, false},
      {true, false, true, false},
      {true, false, false, false},
      {true, true, true, true},
      {false, true, true, false},
      {false, true, false, false},
      {false, false, true, false},
      {false, false, false, false},
      {false, true, true, true},
    };
  }

  @Test(dataProvider = "modesMatrix")
  public void testUnregisteredOrderAndContainers(
      boolean xlang, boolean compatible, boolean codegen, boolean refTracking) {
    Fory fory =
        Fory.builder()
            .withXlang(xlang)
            .withCompatible(compatible)
            .withCodegen(codegen)
            .withRefTracking(refTracking)
            .requireClassRegistration(true)
            .build();

    Order order = sampleOrder();
    byte[] orderBytes = fory.serialize(order);
    // Verify Fory 2.0 header generation bits (bits 6..7 == 01).
    int expectedHeader = xlang ? 0x41 : 0x40;
    assertEquals(orderBytes[0] & 0xff, expectedHeader);

    Order decoded = fory.deserialize(orderBytes, Order.class);
    assertEquals(decoded, order);

    // Dynamic untyped deserialization MUST reject UNBOUND root payloads.
    Class<? extends RuntimeException> expectedDynamicErr =
        xlang ? ClassUnregisteredException.class : InsecureException.class;
    assertThrows(expectedDynamicErr, () -> fory.deserialize(orderBytes));

    // Root TypeRef<List<Order>>, TypeRef<Set<Order>>, TypeRef<Map<String, Order>>.
    List<Order> orders =
        Arrays.asList(order, new Order(43L, "bob", Status.SHIPPED, null, null, null));
    byte[] listBytes = fory.serialize(orders);
    List<Order> decodedList = fory.deserialize(listBytes, new TypeRef<List<Order>>() {});
    assertEquals(decodedList, orders);

    Set<Item> itemSet = new HashSet<>(Arrays.asList(new Item("A", 1, 1.0), new Item("B", 2, 2.0)));
    byte[] setBytes = fory.serialize(itemSet);
    Set<Item> decodedSet = fory.deserialize(setBytes, new TypeRef<Set<Item>>() {});
    assertEquals(decodedSet, itemSet);

    Map<String, Item> itemMap = new HashMap<>();
    itemMap.put("k1", new Item("S1", 3, 9.0));
    itemMap.put(null, new Item("S-null", 1, 0.5));
    itemMap.put("k2", null);
    byte[] mapBytes = fory.serialize(itemMap);
    Map<String, Item> decodedMap = fory.deserialize(mapBytes, new TypeRef<Map<String, Item>>() {});
    assertEquals(decodedMap, itemMap);

    // Object array of unregistered struct.
    Item[] itemArr = new Item[] {new Item("X", 7, 4.5), new Item("Y", 8, 5.5)};
    byte[] arrBytes = fory.serialize(itemArr);
    Item[] decodedArr = fory.deserialize(arrBytes, Item[].class);
    assertEquals(decodedArr, itemArr);

    // Unregistered enum root.
    byte[] enumBytes = fory.serialize(Status.SHIPPED);
    assertEquals(fory.deserialize(enumBytes, Status.class), Status.SHIPPED);
    assertThrows(expectedDynamicErr, () -> fory.deserialize(enumBytes));
  }

  @Test(dataProvider = "modesMatrix")
  public void testParameterizedPageResultAndComplexEnvelope(
      boolean xlang, boolean compatible, boolean codegen, boolean refTracking) {
    Fory fory =
        Fory.builder()
            .withXlang(xlang)
            .withCompatible(compatible)
            .withCodegen(codegen)
            .withRefTracking(refTracking)
            .requireClassRegistration(true)
            .build();

    Item i1 = new Item("P1", 1, 10.0);
    Item i2 = new Item("P2", 2, 20.0);
    Map<String, Item> byKey = new HashMap<>();
    byKey.put("first", i1);
    byKey.put("second", i2);
    PageResult<Item> page = new PageResult<>(2, i1, Arrays.asList(i1, i2), byKey);

    byte[] pageBytes = fory.serialize(page);
    PageResult<Item> decodedPage = fory.deserialize(pageBytes, new TypeRef<PageResult<Item>>() {});
    assertEquals(decodedPage, page);

    Map<String, List<Item>> grouped = new HashMap<>();
    grouped.put("g1", Arrays.asList(i1, i2));
    grouped.put(null, Arrays.asList(i2));
    ComplexEnvelope envelope =
        new ComplexEnvelope(page, Union2.ofT1(i1), new Item[] {i1, i2}, grouped);
    byte[] envBytes = fory.serialize(envelope);
    ComplexEnvelope decodedEnv = fory.deserialize(envBytes, ComplexEnvelope.class);
    assertEquals(decodedEnv, envelope);

    ComplexEnvelope envelope2 =
        new ComplexEnvelope(page, Union2.ofT2(sampleOrder()), new Item[] {i1}, grouped);
    byte[] envBytes2 = fory.serialize(envelope2);
    ComplexEnvelope decodedEnv2 = fory.deserialize(envBytes2, ComplexEnvelope.class);
    assertEquals(decodedEnv2, envelope2);
  }

  @DataProvider
  public static Object[][] asymmetricMatrix() {
    String[] modes = new String[] {"UNBOUND", "BY_ID", "BY_NAME"};
    Object[][] rows = new Object[modes.length * modes.length * 2][4];
    int idx = 0;
    for (boolean compatible : new boolean[] {true, false}) {
      for (String writerMode : modes) {
        for (String readerMode : modes) {
          rows[idx++] = new Object[] {compatible, writerMode, readerMode, true};
        }
      }
    }
    return rows;
  }

  private static void configureRegistration(Fory fory, String mode, int idOffset) {
    if ("BY_ID".equals(mode)) {
      fory.register(Order.class, 10 + idOffset);
      fory.register(Item.class, 11 + idOffset);
      fory.register(Status.class, 12 + idOffset);
    } else if ("BY_NAME".equals(mode)) {
      fory.register(Order.class, "demo", "Order");
      fory.register(Item.class, "demo", "Item");
      fory.register(Status.class, "demo", "Status");
    }
  }

  @Test(dataProvider = "asymmetricMatrix")
  public void testAsymmetricRegistrationMatrixXlang(
      boolean compatible, String writerMode, String readerMode, boolean codegen) {
    Fory writer =
        Fory.builder()
            .withXlang(true)
            .withCompatible(compatible)
            .withCodegen(codegen)
            .requireClassRegistration(true)
            .build();
    Fory reader =
        Fory.builder()
            .withXlang(true)
            .withCompatible(compatible)
            .withCodegen(codegen)
            .requireClassRegistration(true)
            .build();
    configureRegistration(writer, writerMode, 0);
    configureRegistration(reader, readerMode, 0);

    Order order = sampleOrder();
    byte[] bytes = writer.serialize(order);
    Order decoded = reader.deserialize(bytes, Order.class);
    assertEquals(decoded, order);
  }

  @Test
  public void testPoint2DVector2DIdenticalSchemaIsolation() {
    for (boolean xlang : new boolean[] {true, false}) {
      Fory fory =
          Fory.builder()
              .withXlang(xlang)
              .withCompatible(true)
              .withCodegen(true)
              .requireClassRegistration(true)
              .build();
      Point2D p = new Point2D(1.5, 2.5);
      Vector2D v = new Vector2D(3.5, 4.5);

      byte[] pBytes = fory.serialize(p);
      byte[] vBytes = fory.serialize(v);
      assertEquals(fory.deserialize(pBytes, Point2D.class), p);
      assertEquals(fory.deserialize(vBytes, Vector2D.class), v);
      // Structural cross-binding works for UNBOUND compatible schemas.
      Vector2D pAsVec = fory.deserialize(pBytes, Vector2D.class);
      assertEquals(pAsVec, new Vector2D(1.5, 2.5));

      // Dynamic untyped deserialization MUST still reject UNBOUND even after concrete targets
      // materialized under the same 52-bit hash!
      Class<? extends RuntimeException> expectedDynamicErr =
          xlang ? ClassUnregisteredException.class : InsecureException.class;
      assertThrows(expectedDynamicErr, () -> fory.deserialize(pBytes));
      assertThrows(expectedDynamicErr, () -> fory.deserialize(vBytes));

      // Same payload containing BOTH Point2D and Vector2D sharing a MetaReadContext back-ref.
      PointAndVector pv = new PointAndVector(p, v);
      byte[] pvBytes = fory.serialize(pv);
      PointAndVector decodedPv = fory.deserialize(pvBytes, PointAndVector.class);
      assertEquals(decodedPv, pv);
      assertSame(decodedPv.point.getClass(), Point2D.class);
      assertSame(decodedPv.vector.getClass(), Vector2D.class);
    }
  }

  @Test
  public void testJavaNativeMultiLayerUnboundInheritanceAndEvolution() {
    for (boolean codegen : new boolean[] {true, false}) {
      Fory fory =
          Fory.builder()
              .withXlang(false)
              .withCompatible(true)
              .withCodegen(codegen)
              .requireClassRegistration(true)
              .build();
      SubEntity entity = new SubEntity(7L, "parent-label", "child-detail");
      byte[] bytes = fory.serialize(entity);
      assertEquals(fory.deserialize(bytes, SubEntity.class), entity);
      assertThrows(InsecureException.class, () -> fory.deserialize(bytes));
    }
  }

  @Test
  public void testUnboundCompatibleSchemaEvolution() {
    for (boolean xlang : new boolean[] {true, false}) {
      Fory writer =
          Fory.builder()
              .withXlang(xlang)
              .withCompatible(true)
              .requireClassRegistration(true)
              .build();
      Fory reader =
          Fory.builder()
              .withXlang(xlang)
              .withCompatible(true)
              .requireClassRegistration(true)
              .build();
      Order order = sampleOrder();
      byte[] bytes = writer.serialize(order);
      OrderV2 v2 = reader.deserialize(bytes, OrderV2.class);
      assertEquals(v2.id, order.id);
      assertEquals(v2.customer, order.customer);
      assertEquals(v2.status, order.status);
    }
  }

  @Test
  public void testSharedRefMismatchRejectsTypeCorruption() {
    for (boolean xlang : new boolean[] {true, false}) {
      for (boolean codegen : new boolean[] {true, false}) {
        Fory writer =
            Fory.builder()
                .withXlang(xlang)
                .withCompatible(true)
                .withRefTracking(true)
                .withCodegen(codegen)
                .requireClassRegistration(true)
                .build();
        Fory reader =
            Fory.builder()
                .withXlang(xlang)
                .withCompatible(true)
                .withRefTracking(true)
                .withCodegen(codegen)
                .requireClassRegistration(true)
                .build();
        Order shared = sampleOrder();
        byte[] bytes = writer.serialize(new SharedRefSender(shared, shared));
        assertThrows(
            RuntimeException.class,
            () -> reader.deserialize(bytes, SharedRefMismatchReceiver.class));
      }
    }
  }

  @Test
  public void testNonEvolvingUnboundSubclassWriteRejected() {
    for (boolean xlang : new boolean[] {true, false}) {
      Fory nonEvolving =
          Fory.builder()
              .withXlang(xlang)
              .withCompatible(false)
              .requireClassRegistration(true)
              .build();
      HolderWithBase holder = new HolderWithBase(new SubEntity(1L, "a", "b"));
      Class<? extends RuntimeException> expected =
          xlang ? ClassUnregisteredException.class : InsecureException.class;
      assertThrows(expected, () -> nonEvolving.serialize(holder));

      // Compatible mode allows writing UNBOUND subclasses with schema metadata.
      Fory evolving =
          Fory.builder()
              .withXlang(xlang)
              .withCompatible(true)
              .requireClassRegistration(true)
              .build();
      byte[] bytes = evolving.serialize(holder);
      HolderWithBase decoded = evolving.deserialize(bytes, HolderWithBase.class);
      assertEquals(decoded.entity.id, 1L);
      assertEquals(decoded.entity.label, "a");
    }
  }

  @Test
  public void testUnscopedMetaContextReuseAndUnknownOptIn() {
    Fory writer =
        Fory.builder()
            .withXlang(true)
            .withCompatible(true)
            .withScopedMetaShare(false)
            .requireClassRegistration(true)
            .build();
    Fory reader =
        Fory.builder()
            .withXlang(true)
            .withCompatible(true)
            .withScopedMetaShare(false)
            .requireClassRegistration(true)
            .build();
    MetaWriteContext writeCtx = new MetaWriteContext();
    MetaReadContext readCtx = new MetaReadContext();
    Order o1 = sampleOrder();
    Order o2 = new Order(99L, "carol", Status.CREATED, new Item("Z", 1, 1.0), null, null);

    writer.setMetaWriteContext(writeCtx);
    byte[] b1 = writer.serialize(o1);
    writer.setMetaWriteContext(writeCtx);
    byte[] b2 = writer.serialize(o2);
    assertTrue(b2.length < b1.length);

    reader.setMetaReadContext(readCtx);
    assertEquals(reader.deserialize(b1, Order.class), o1);
    reader.setMetaReadContext(readCtx);
    assertEquals(reader.deserialize(b2, Order.class), o2);

    // Explicit withDeserializeUnknownClass(true) materializes UNBOUND into UnknownStruct.
    Fory unknownReader =
        Fory.builder()
            .withXlang(true)
            .withCompatible(true)
            .withDeserializeUnknownClass(true)
            .requireClassRegistration(true)
            .build();
    Fory scopedWriter =
        Fory.builder().withXlang(true).withCompatible(true).requireClassRegistration(true).build();
    Object unknown = unknownReader.deserialize(scopedWriter.serialize(o1));
    assertTrue(unknown instanceof UnknownStruct);
  }

  @Test
  public void testProtocolHeaderGenerationAndReservedIdentityKindRejection() {
    Fory xlang = Fory.builder().withXlang(true).withCompatible(true).build();
    Fory nativeFory = Fory.builder().withXlang(false).withCompatible(true).build();

    // Reject 1.x headers (0x00, 0x01) and reserved generations (0x80, 0x81, 0xC0, 0xC1).
    for (int badHeader : new int[] {0x00, 0x01, 0x80, 0x81, 0xC0, 0xC1}) {
      byte[] badPayload = new byte[] {(byte) badHeader, 0, 0, 0};
      assertThrows(IllegalArgumentException.class, () -> xlang.deserialize(badPayload));
      assertThrows(IllegalArgumentException.class, () -> nativeFory.deserialize(badPayload));
    }
  }

  @Test
  public void testSecurityNegativeAndRegistrationFreeze() {
    Fory nativeStrict =
        Fory.builder().withXlang(false).withCompatible(true).requireClassRegistration(true).build();
    assertThrows(
        InsecureException.class, () -> nativeStrict.serialize(new CustomReadObjectClass()));
    assertThrows(
        InsecureException.class, () -> nativeStrict.serialize(new CustomExternalizableClass()));
    assertThrows(
        InsecureException.class, () -> nativeStrict.serialize(new CustomBlockedException()));

    // Post-use registration freeze even after a failed root operation.
    Fory frozenAfterFail =
        Fory.builder().withXlang(false).withCompatible(true).requireClassRegistration(true).build();
    assertThrows(
        InsecureException.class, () -> frozenAfterFail.serialize(new CustomBlockedException()));
    assertThrows(ForyException.class, () -> frozenAfterFail.register(Order.class));

    // ThreadLocalFory & ThreadPoolFory TypeRef<T> overloads.
    ThreadSafeFory tlFory =
        Fory.builder()
            .withXlang(true)
            .withCompatible(true)
            .requireClassRegistration(true)
            .buildThreadLocalFory();
    ThreadSafeFory poolFory =
        Fory.builder()
            .withXlang(true)
            .withCompatible(true)
            .requireClassRegistration(true)
            .buildThreadSafeForyPool(2);
    List<Item> list = Arrays.asList(new Item("T1", 1, 1.5));
    byte[] bytes = tlFory.serialize(list);
    assertEquals(tlFory.deserialize(bytes, new TypeRef<List<Item>>() {}), list);
    assertEquals(poolFory.deserialize(bytes, new TypeRef<List<Item>>() {}), list);
    assertNotNull(
        poolFory.deserialize(MemoryBuffer.fromByteArray(bytes), new TypeRef<List<Item>>() {}));
  }

  public static final class CustomUnregUnion extends Union {
    public CustomUnregUnion(int index, Object value) {
      super(index, value);
    }

    public CustomUnregUnion(int index, Object value, int valueTypeId) {
      super(index, value, valueTypeId);
    }
  }

  @Data
  @NoArgsConstructor
  @AllArgsConstructor
  public static class NativeSkipByNameSender {
    public int keep;
    public Point2D removed;
  }

  @Data
  @NoArgsConstructor
  @AllArgsConstructor
  public static class NativeSkipByNameReceiver {
    public int keep;
  }

  @Test
  public void testUnregisteredCustomUnionSubclassXlang() {
    for (boolean compatible : new boolean[] {false, true}) {
      Fory fory =
          Fory.builder()
              .withXlang(true)
              .withCompatible(compatible)
              .requireClassRegistration(true)
              .build();
      CustomUnregUnion input = new CustomUnregUnion(0, "hello", Types.STRING);
      byte[] bytes = fory.serialize(input);
      assertEquals(bytes[2], (byte) Types.UNION);
      CustomUnregUnion out = fory.deserialize(bytes, CustomUnregUnion.class);
      assertEquals(out.getIndex(), 0);
      assertEquals(out.getValue(), "hello");
      // Dynamic untyped read MUST reject unbound wire Types.UNION (35).
      assertThrows(RuntimeException.class, () -> fory.deserialize(bytes));
    }
  }

  @Test
  public void testNativeByNameStrictSkipAndAsymmetricTarget() {
    Fory writer =
        Fory.builder().withXlang(false).withCompatible(true).requireClassRegistration(true).build();
    writer.register(Point2D.class, "remote", "Point2D");
    writer.register(NativeSkipByNameSender.class, "remote", "Envelope");

    Fory reader =
        Fory.builder()
            .withXlang(false)
            .withCompatible(true)
            .requireClassRegistration(true)
            .withDeserializeUnknownClass(false)
            .build();
    // Asymmetric native BY_NAME -> concrete target under strict registration & no unknown classes.
    byte[] pointBytes = writer.serialize(new Point2D(3.5, 4.5));
    Vector2D adapted = reader.deserialize(pointBytes, Vector2D.class);
    assertEquals(adapted, new Vector2D(3.5, 4.5));

    // Compatible skip of unregistered BY_NAME removed field under strict registration.
    byte[] envelopeBytes = writer.serialize(new NativeSkipByNameSender(99, new Point2D(1.0, 2.0)));
    NativeSkipByNameReceiver skipped =
        reader.deserialize(envelopeBytes, NativeSkipByNameReceiver.class);
    assertEquals(skipped.keep, 99);
  }

  public static class ThreeLayerBaseV1 {
    public int x;
  }

  public static class ThreeLayerMidV1 extends ThreeLayerBaseV1 {
    public int z;
  }

  public static class ThreeLayerLeafV1 extends ThreeLayerMidV1 {
    public int y;
  }

  public static class ThreeLayerBaseV2 {
    public int x;
  }

  public static class ThreeLayerMidV2 extends ThreeLayerBaseV2 {
    public int z;
    public int x;
  }

  public static class ThreeLayerLeafV2 extends ThreeLayerMidV2 {
    public int y;
  }

  public static class ShadowBase {
    public int x;
  }

  public static class ShadowMid extends ShadowBase {
    public int z;
  }

  public static class ShadowLeaf extends ShadowMid {
    public int x;
  }

  @Test
  public void testJavaNativeThreeLayerAnchorPreservesSuperFieldWithShadowing() {
    for (boolean codegen : new boolean[] {true, false}) {
      // V1 -> V2: Base -> Mid (registered by ID) -> Leaf, where V2 adds shadowing Mid.x.
      Fory writer =
          Fory.builder()
              .withXlang(false)
              .withCompatible(true)
              .withCodegen(codegen)
              .requireClassRegistration(true)
              .build();
      writer.register(ThreeLayerMidV1.class, 4201);

      Fory reader =
          Fory.builder()
              .withXlang(false)
              .withCompatible(true)
              .withCodegen(codegen)
              .requireClassRegistration(true)
              .build();
      reader.register(ThreeLayerMidV2.class, 4201);

      ThreeLayerLeafV1 v1 = new ThreeLayerLeafV1();
      ((ThreeLayerBaseV1) v1).x = 11;
      v1.z = 22;
      v1.y = 33;
      byte[] v1Bytes = writer.serialize(v1);

      ThreeLayerLeafV2 v2 = reader.deserialize(v1Bytes, ThreeLayerLeafV2.class);
      assertEquals(((ThreeLayerBaseV2) v2).x, 11);
      assertEquals(((ThreeLayerMidV2) v2).x, 0);
      assertEquals(v2.z, 22);
      assertEquals(v2.y, 33);

      // Unchanged 3-layer hierarchy with shadowed Base.x and Leaf.x and registered Mid.
      Fory sameSchema =
          Fory.builder()
              .withXlang(false)
              .withCompatible(true)
              .withCodegen(codegen)
              .requireClassRegistration(true)
              .build();
      sameSchema.register(ShadowMid.class, 4202);

      ShadowLeaf src = new ShadowLeaf();
      ((ShadowBase) src).x = 101;
      src.z = 202;
      src.x = 303;
      byte[] shadowBytes = sameSchema.serialize(src);
      ShadowLeaf decoded = sameSchema.deserialize(shadowBytes, ShadowLeaf.class);
      assertEquals(((ShadowBase) decoded).x, 101);
      assertEquals(decoded.z, 202);
      assertEquals(decoded.x, 303);
    }
  }
}
