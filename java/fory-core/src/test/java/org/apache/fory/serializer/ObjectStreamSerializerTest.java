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
import static org.testng.Assert.assertSame;

import com.google.common.collect.ImmutableList;
import com.google.common.collect.ImmutableMap;
import java.io.IOException;
import java.io.ObjectInputStream;
import java.io.ObjectOutputStream;
import java.io.ObjectStreamField;
import java.io.Serializable;
import java.lang.reflect.Field;
import java.lang.reflect.InvocationTargetException;
import java.lang.reflect.Method;
import java.math.BigInteger;
import java.net.Inet4Address;
import java.net.InetAddress;
import java.net.MalformedURLException;
import java.net.URL;
import java.util.ArrayList;
import java.util.LinkedList;
import java.util.List;
import java.util.TreeMap;
import java.util.TreeSet;
import java.util.Vector;
import java.util.concurrent.ConcurrentHashMap;
import lombok.EqualsAndHashCode;
import org.apache.fory.Fory;
import org.apache.fory.ForyTestBase;
import org.apache.fory.TestUtils;
import org.apache.fory.builder.LayerMarkerClassGenerator;
import org.apache.fory.codegen.CompileUnit;
import org.apache.fory.codegen.JaninoUtils;
import org.apache.fory.collection.LongMap;
import org.apache.fory.collection.ObjectMap;
import org.apache.fory.config.ForyBuilder;
import org.apache.fory.context.MetaReadContext;
import org.apache.fory.context.MetaWriteContext;
import org.apache.fory.context.ReadContext;
import org.apache.fory.exception.ForyException;
import org.apache.fory.exception.InsecureException;
import org.apache.fory.memory.MemoryBuffer;
import org.apache.fory.meta.TypeDef;
import org.apache.fory.resolver.ClassResolver;
import org.apache.fory.resolver.SharedRegistry;
import org.apache.fory.resolver.TypeInfo;
import org.apache.fory.resolver.TypeResolver;
import org.apache.fory.serializer.collection.CollectionSerializers;
import org.apache.fory.serializer.collection.MapSerializers;
import org.apache.fory.serializer.otherpkg.PackageNoArgParent;
import org.apache.fory.type.Types;
import org.apache.fory.util.Preconditions;
import org.testng.Assert;
import org.testng.annotations.DataProvider;
import org.testng.annotations.Test;

public class ObjectStreamSerializerTest extends ForyTestBase {

  @EqualsAndHashCode
  public static class WriteObjectTestClass implements Serializable {
    int count;
    char[] value;

    public WriteObjectTestClass(char[] value) {
      this.count = value.length;
      this.value = value;
    }

    private void writeObject(ObjectOutputStream s) throws IOException {
      s.defaultWriteObject();
      s.writeInt(count);
      s.writeObject(value);
    }

    private void readObject(ObjectInputStream s) throws IOException, ClassNotFoundException {
      s.defaultReadObject();
      count = s.readInt();
      value = (char[]) s.readObject();
    }
  }

  @Test(dataProvider = "javaFory")
  public void testJDKCompatibleCommon(Fory fory) {
    fory.registerSerializer(
        WriteObjectTestClass.class,
        new ObjectStreamSerializer(fory.getTypeResolver(), WriteObjectTestClass.class));
    fory.registerSerializer(
        StringBuilder.class,
        new ObjectStreamSerializer(fory.getTypeResolver(), StringBuilder.class));

    WriteObjectTestClass o = new WriteObjectTestClass(new char[] {'a', 'b'});
    serDeCheckSerializer(fory, o, "ObjectStreamSerializer");
    assertSame(
        fory.getTypeResolver().getSerializerClass(StringBuilder.class),
        ObjectStreamSerializer.class);
    StringBuilder buf = (StringBuilder) serDe(fory, new StringBuilder("abc"));
    assertEquals(buf.toString(), "abc");
  }

  @Test(dataProvider = "foryCopyConfig")
  public void testJDKCompatibleCommonCopy(Fory fory) {
    fory.registerSerializer(
        StringBuilder.class,
        new ObjectStreamSerializer(fory.getTypeResolver(), StringBuilder.class));
    StringBuilder sb = fory.copy(new StringBuilder("abc"));
    assertEquals(sb.toString(), "abc");
  }

  @Test(dataProvider = "javaFory")
  public void testDispatch(Fory fory) {
    WriteObjectTestClass o = new WriteObjectTestClass(new char[] {'a', 'b'});
    serDeCheckSerializer(fory, o, "ObjectStreamSerializer");
  }

  public static class AnnotatedObjectStreamType implements Serializable {
    String name;
    int age;
    transient boolean readObjectCalled;

    public AnnotatedObjectStreamType(String name, int age) {
      this.name = name;
      this.age = age;
    }

    private void writeObject(ObjectOutputStream s) throws IOException {
      s.defaultWriteObject();
    }

    private void readObject(ObjectInputStream s) throws IOException, ClassNotFoundException {
      s.defaultReadObject();
      readObjectCalled = true;
    }
  }

  public static class RegisteredObjectStreamType implements Serializable {
    String name;
    int age;
    transient boolean readObjectCalled;

    public RegisteredObjectStreamType(String name, int age) {
      this.name = name;
      this.age = age;
    }

    private void writeObject(ObjectOutputStream s) throws IOException {
      s.defaultWriteObject();
    }

    private void readObject(ObjectInputStream s) throws IOException, ClassNotFoundException {
      s.defaultReadObject();
      readObjectCalled = true;
    }
  }

  public static class ThrowingNoArgObjectStreamType implements Serializable {
    String name;

    public ThrowingNoArgObjectStreamType() {
      throw new AssertionError("ObjectStream reconstruction must not invoke this constructor");
    }

    public ThrowingNoArgObjectStreamType(String name) {
      this.name = name;
    }

    private void writeObject(ObjectOutputStream s) throws IOException {
      s.defaultWriteObject();
    }

    private void readObject(ObjectInputStream s) throws IOException, ClassNotFoundException {
      s.defaultReadObject();
    }
  }

  public static class SerializableParentCtorType implements Serializable {
    static int noArgCalls;
    String parentName;

    public SerializableParentCtorType() {
      noArgCalls++;
    }

    public SerializableParentCtorType(String parentName) {
      this.parentName = parentName;
    }

    private void writeObject(ObjectOutputStream s) throws IOException {
      s.defaultWriteObject();
    }

    private void readObject(ObjectInputStream s) throws IOException, ClassNotFoundException {
      s.defaultReadObject();
    }
  }

  public static class SerializableChildCtorType extends SerializableParentCtorType {
    String childName;

    public SerializableChildCtorType(String parentName, String childName) {
      super(parentName);
      this.childName = childName;
    }

    private void writeObject(ObjectOutputStream s) throws IOException {
      s.defaultWriteObject();
    }

    private void readObject(ObjectInputStream s) throws IOException, ClassNotFoundException {
      s.defaultReadObject();
    }
  }

  public static class PrivateNoArgParent {
    private PrivateNoArgParent() {}

    public PrivateNoArgParent(String ignored) {}
  }

  public static class InvalidCtorChild extends PrivateNoArgParent implements Serializable {
    String name;

    public InvalidCtorChild(String name) {
      super(name);
      this.name = name;
    }

    private void writeObject(ObjectOutputStream s) throws IOException {
      s.defaultWriteObject();
    }

    private void readObject(ObjectInputStream s) throws IOException, ClassNotFoundException {
      s.defaultReadObject();
    }
  }

  public static class InvalidPackageCtorChild extends PackageNoArgParent implements Serializable {
    String name;

    public InvalidPackageCtorChild(String name) {
      super(name);
      this.name = name;
    }

    private void writeObject(ObjectOutputStream s) throws IOException {
      s.defaultWriteObject();
    }

    private void readObject(ObjectInputStream s) throws IOException, ClassNotFoundException {
      s.defaultReadObject();
    }
  }

  @Test(dataProvider = "javaFory")
  public void testObjectStreamNoArgBypassRead(Fory fory) {
    AnnotatedObjectStreamType annotated =
        serDeCheckSerializer(
            fory, new AnnotatedObjectStreamType("annotated", 1), "ObjectStreamSerializer");
    Assert.assertEquals(annotated.name, "annotated");
    Assert.assertEquals(annotated.age, 1);
    Assert.assertTrue(annotated.readObjectCalled);

    RegisteredObjectStreamType registered =
        serDeCheckSerializer(
            fory, new RegisteredObjectStreamType("registered", 2), "ObjectStreamSerializer");
    Assert.assertEquals(registered.name, "registered");
    Assert.assertEquals(registered.age, 2);
    Assert.assertTrue(registered.readObjectCalled);

    ThrowingNoArgObjectStreamType throwing =
        serDeCheckSerializer(
            fory, new ThrowingNoArgObjectStreamType("throwing"), "ObjectStreamSerializer");
    Assert.assertEquals(throwing.name, "throwing");
  }

  @Test(dataProvider = "javaFory")
  public void testSerializableParentCtor(Fory fory) {
    SerializableParentCtorType.noArgCalls = 0;
    SerializableChildCtorType child = new SerializableChildCtorType("parent", "child");
    SerializableChildCtorType decoded = serDeCheckSerializer(fory, child, "ObjectStreamSerializer");
    Assert.assertEquals(decoded.parentName, "parent");
    Assert.assertEquals(decoded.childName, "child");
    Assert.assertEquals(SerializableParentCtorType.noArgCalls, 0);
  }

  @Test(dataProvider = "javaFory")
  public void testInvalidParentCtor(Fory fory) {
    Assert.assertThrows(ForyException.class, () -> fory.serialize(new InvalidCtorChild("child")));
    Assert.assertThrows(
        ForyException.class, () -> fory.serialize(new InvalidPackageCtorChild("child")));
  }

  @Test(dataProvider = "foryCopyConfig")
  public void testObjectStreamNoArgBypassCopy(Fory fory) {
    AnnotatedObjectStreamType copy = fory.copy(new AnnotatedObjectStreamType("copy", 3));
    Assert.assertEquals(copy.name, "copy");
    Assert.assertEquals(copy.age, 3);

    RegisteredObjectStreamType registeredCopy =
        fory.copy(new RegisteredObjectStreamType("registered-copy", 4));
    Assert.assertEquals(registeredCopy.name, "registered-copy");
    Assert.assertEquals(registeredCopy.age, 4);

    ThrowingNoArgObjectStreamType throwingCopy =
        fory.copy(new ThrowingNoArgObjectStreamType("throwing-copy"));
    Assert.assertEquals(throwingCopy.name, "throwing-copy");
  }

  @Test(dataProvider = "foryCopyConfig")
  public void testSerializableParentCtorCopy(Fory fory) {
    SerializableParentCtorType.noArgCalls = 0;
    SerializableChildCtorType copy = fory.copy(new SerializableChildCtorType("parent", "child"));
    Assert.assertEquals(copy.parentName, "parent");
    Assert.assertEquals(copy.childName, "child");
    Assert.assertEquals(SerializableParentCtorType.noArgCalls, 0);
  }

  @EqualsAndHashCode(callSuper = true)
  public static class WriteObjectTestClass2 extends WriteObjectTestClass {
    private final String data;

    public WriteObjectTestClass2(char[] value, String data) {
      super(value);
      this.data = data;
    }

    private void writeObject(ObjectOutputStream s) throws IOException {
      s.defaultWriteObject();
      s.writeInt(100);
    }

    private void readObject(ObjectInputStream s) throws IOException, ClassNotFoundException {
      // defaultReadObject compatible with putFields
      s.defaultReadObject();
      Preconditions.checkArgument(s.readInt() == 100);
    }
  }

  @EqualsAndHashCode(callSuper = true)
  public static class WriteObjectTestClass3 extends WriteObjectTestClass {
    private String data;

    private static final ObjectStreamField[] serialPersistentFields = {
      new ObjectStreamField("notExist1", Integer.TYPE),
      new ObjectStreamField("notExist2", String.class)
    };

    public WriteObjectTestClass3(char[] value, String data) {
      super(value);
      this.data = data;
    }

    private void writeObject(ObjectOutputStream s) throws IOException {
      s.putFields().put("notExist1", 100);
      s.putFields().put("notExist2", "abc");
      s.writeFields();
      s.writeUTF(data);
    }

    private void readObject(ObjectInputStream s) throws IOException, ClassNotFoundException {
      // defaultReadObject compatible with putFields
      s.defaultReadObject();
      data = s.readUTF();
    }
  }

  @Test(dataProvider = "javaFory")
  public void testJDKCompatiblePutFields(Fory fory) {
    fory.registerSerializer(
        StringBuffer.class, new ObjectStreamSerializer(fory.getTypeResolver(), StringBuffer.class));
    fory.registerSerializer(
        BigInteger.class, new ObjectStreamSerializer(fory.getTypeResolver(), BigInteger.class));
    fory.registerSerializer(
        InetAddress.class, new ObjectStreamSerializer(fory.getTypeResolver(), InetAddress.class));
    fory.registerSerializer(
        Inet4Address.class, new ObjectStreamSerializer(fory.getTypeResolver(), Inet4Address.class));
    fory.registerSerializer(
        WriteObjectTestClass2.class,
        new ObjectStreamSerializer(fory.getTypeResolver(), WriteObjectTestClass2.class));
    fory.registerSerializer(
        WriteObjectTestClass3.class,
        new ObjectStreamSerializer(fory.getTypeResolver(), WriteObjectTestClass3.class));

    assertSame(
        fory.getTypeResolver().getSerializerClass(StringBuffer.class),
        ObjectStreamSerializer.class);
    // test `putFields`
    StringBuffer newStringBuffer = (StringBuffer) serDe(fory, new StringBuffer("abc"));
    assertEquals(newStringBuffer.toString(), "abc");
    BigInteger bigInteger = BigInteger.valueOf(1000);
    serDeCheck(fory, bigInteger);
    InetAddress inetAddress = InetAddress.getLoopbackAddress();
    serDeCheck(fory, inetAddress);
    WriteObjectTestClass2 testClassObj2 = new WriteObjectTestClass2(new char[] {'a', 'b'}, "abc");
    serDeCheck(fory, testClassObj2);
    // test defaultReadObject compatible with putFields.
    WriteObjectTestClass3 testClassObj3 = new WriteObjectTestClass3(new char[] {'a', 'b'}, "abc");
    serDeCheck(fory, testClassObj3);
  }

  @Test(dataProvider = "foryCopyConfig")
  public void testJDKCompatiblePutFieldsCopy(Fory fory) {
    fory.registerSerializer(
        StringBuffer.class, new ObjectStreamSerializer(fory.getTypeResolver(), StringBuffer.class));
    fory.registerSerializer(
        BigInteger.class, new ObjectStreamSerializer(fory.getTypeResolver(), BigInteger.class));
    fory.registerSerializer(
        InetAddress.class, new ObjectStreamSerializer(fory.getTypeResolver(), InetAddress.class));
    fory.registerSerializer(
        Inet4Address.class, new ObjectStreamSerializer(fory.getTypeResolver(), Inet4Address.class));
    fory.registerSerializer(
        WriteObjectTestClass2.class,
        new ObjectStreamSerializer(fory.getTypeResolver(), WriteObjectTestClass2.class));
    fory.registerSerializer(
        WriteObjectTestClass3.class,
        new ObjectStreamSerializer(fory.getTypeResolver(), WriteObjectTestClass3.class));
    StringBuffer newStringBuffer = fory.copy(new StringBuffer("abc"));
    assertEquals(newStringBuffer.toString(), "abc");
    BigInteger bigInteger = BigInteger.valueOf(1000);
    copyCheck(fory, bigInteger);
    InetAddress inetAddress = InetAddress.getLoopbackAddress();
    copyCheck(fory, inetAddress);
    WriteObjectTestClass2 testClassObj2 = new WriteObjectTestClass2(new char[] {'a', 'b'}, "abc");
    copyCheck(fory, testClassObj2);
    // test defaultReadObject compatible with putFields.
    WriteObjectTestClass3 testClassObj3 = new WriteObjectTestClass3(new char[] {'a', 'b'}, "abc");
    copyCheck(fory, testClassObj3);
  }

  @Test(dataProvider = "javaFory")
  public void testJDKCompatibleMap(Fory fory) {
    AsyncTreeMapSubclass map = new AsyncTreeMapSubclass();
    map.put("alpha", "A");
    map.put("beta", "B");
    fory.registerSerializer(
        AsyncTreeMapSubclass.class,
        new MapSerializers.JDKCompatibleMapSerializer<>(
            fory.getTypeResolver(), AsyncTreeMapSubclass.class));

    {
      ObjectStreamSerializer serializer =
          new ObjectStreamSerializer(fory.getTypeResolver(), AsyncTreeMapSubclass.class);
      MemoryBuffer buffer = MemoryBuffer.newHeapBuffer(32);
      withWriteContext(
          fory,
          buffer,
          context -> {
            context.writeRefOrNull(map);
            serializer.write(context, map);
          });
      Object newMap =
          withReadContext(
              fory,
              buffer,
              context -> {
                context.tryPreserveRefId();
                return serializer.read(context);
              });
      assertEquals(buffer.writerIndex(), buffer.readerIndex());
      assertEquals(newMap, map);
      // ConcurrentHashMap internal structure may use jdk serialization, which updates
      // the active read/write contexts.
      fory.reset();
    }
    serDeCheck(fory, map);
    assertSame(
        fory.getTypeResolver().getSerializer(AsyncTreeMapSubclass.class).getClass(),
        MapSerializers.JDKCompatibleMapSerializer.class);
  }

  @Test(dataProvider = "foryCopyConfig")
  public void testJDKCompatibleMapCopy(Fory fory) {
    AsyncTreeMapSubclass map = new AsyncTreeMapSubclass();
    map.put("alpha", "A");
    map.put("beta", "B");
    fory.registerSerializer(
        AsyncTreeMapSubclass.class,
        new MapSerializers.JDKCompatibleMapSerializer<>(
            fory.getTypeResolver(), AsyncTreeMapSubclass.class));
    {
      ObjectStreamSerializer serializer =
          new ObjectStreamSerializer(fory.getTypeResolver(), AsyncTreeMapSubclass.class);
      Object copy = withCopyContext(fory, context -> serializer.copy(context, map));
      assertEquals(copy, map);
    }
    copyCheck(fory, map);
  }

  @Test(dataProvider = "javaFory")
  public void testJDKCompatibleList(Fory fory) {
    fory.registerSerializer(
        ArrayList.class,
        new CollectionSerializers.JDKCompatibleCollectionSerializer<>(
            fory.getTypeResolver(), ArrayList.class));
    fory.registerSerializer(
        LinkedList.class,
        new CollectionSerializers.JDKCompatibleCollectionSerializer<>(
            fory.getTypeResolver(), LinkedList.class));
    fory.registerSerializer(
        Vector.class,
        new CollectionSerializers.JDKCompatibleCollectionSerializer<>(
            fory.getTypeResolver(), Vector.class));
    assertSame(
        fory.getTypeResolver().getSerializerClass(ArrayList.class),
        CollectionSerializers.JDKCompatibleCollectionSerializer.class);
    assertSame(
        fory.getTypeResolver().getSerializerClass(LinkedList.class),
        CollectionSerializers.JDKCompatibleCollectionSerializer.class);
    assertSame(
        fory.getTypeResolver().getSerializerClass(Vector.class),
        CollectionSerializers.JDKCompatibleCollectionSerializer.class);

    List<String> list = new ArrayList<>(ImmutableList.of("a", "b", "c", "d"));
    serDeCheck(fory, list);
    serDeCheck(fory, new LinkedList<>(list));
    serDeCheck(fory, new Vector<>(list));
  }

  @Test(dataProvider = "foryCopyConfig")
  public void testJDKCompatibleListCopy(Fory fory) {
    fory.registerSerializer(
        ArrayList.class,
        new CollectionSerializers.JDKCompatibleCollectionSerializer<>(
            fory.getTypeResolver(), ArrayList.class));
    fory.registerSerializer(
        LinkedList.class,
        new CollectionSerializers.JDKCompatibleCollectionSerializer<>(
            fory.getTypeResolver(), LinkedList.class));
    fory.registerSerializer(
        Vector.class,
        new CollectionSerializers.JDKCompatibleCollectionSerializer<>(
            fory.getTypeResolver(), Vector.class));
    List<String> list = new ArrayList<>(ImmutableList.of("a", "b", "c", "d"));
    copyCheck(fory, list);
    copyCheck(fory, new LinkedList<>(list));
    copyCheck(fory, new Vector<>(list));
  }

  @Test(dataProvider = "enableCodegen")
  public void testJDKCompatibleCircularReference(boolean enableCodegen) {
    Fory fory =
        Fory.builder()
            .withXlang(false)
            .requireClassRegistration(false)
            .withRefTracking(true)
            .withCodegen(enableCodegen)
            .withCompatible(false)
            .build();
    fory.registerSerializer(
        ConcurrentHashMap.class,
        new MapSerializers.JDKCompatibleMapSerializer<>(
            fory.getTypeResolver(), ConcurrentHashMap.class));
    {
      ObjectStreamSerializer serializer =
          new ObjectStreamSerializer(fory.getTypeResolver(), ConcurrentHashMap.class);
      MemoryBuffer buffer = MemoryBuffer.newHeapBuffer(32);
      ConcurrentHashMap<String, Object> map =
          new ConcurrentHashMap<>(
              ImmutableMap.of(
                  "k1", 1,
                  "k2", 2));
      map.put("k3", map);
      withWriteContext(
          fory,
          buffer,
          context -> {
            context.writeRefOrNull(map);
            serializer.write(context, map);
          });
      @SuppressWarnings("unchecked")
      ConcurrentHashMap<String, Object> newMap =
          (ConcurrentHashMap<String, Object>)
              withReadContext(
                  fory,
                  buffer,
                  context -> {
                    context.tryPreserveRefId();
                    return serializer.read(context);
                  });
      assertEquals(buffer.writerIndex(), buffer.readerIndex());
      assertSame(newMap.get("k3"), newMap);
      assertEquals(newMap.get("k2"), map.get("k2"));
    }
  }

  @Test(dataProvider = "foryCopyConfig")
  public void testJDKCompatibleCircularReference(Fory fory) {
    {
      ObjectStreamSerializer serializer =
          new ObjectStreamSerializer(fory.getTypeResolver(), ConcurrentHashMap.class);
      ConcurrentHashMap<String, Object> map =
          new ConcurrentHashMap<>(
              ImmutableMap.of(
                  "k1", 1,
                  "k2", 2));
      map.put("k3", map);
      @SuppressWarnings("unchecked")
      ConcurrentHashMap<String, Object> newMap =
          (ConcurrentHashMap<String, Object>)
              withCopyContext(fory, context -> serializer.copy(context, map));
      assertSame(newMap.get("k3"), newMap);
      assertEquals(newMap.get("k2"), map.get("k2"));
    }
  }

  public abstract static class ValidationTestClass1 implements Serializable {
    transient int state;
    String str;

    public ValidationTestClass1(String str) {
      this.str = str;
    }

    private void writeObject(ObjectOutputStream s) throws IOException {
      s.defaultWriteObject();
    }

    private void readObject(ObjectInputStream s) throws IOException, ClassNotFoundException {
      s.defaultReadObject();
      s.registerValidation(() -> ValidationTestClass1.this.state = getStateInternal(), 0);
    }

    protected abstract int getStateInternal();
  }

  public static class ValidationTestClass2 extends ValidationTestClass1 {
    int realState;

    public ValidationTestClass2(String str, int realState) {
      super(str);
      this.realState = realState;
    }

    @Override
    protected int getStateInternal() {
      return realState;
    }
  }

  @Test(dataProvider = "javaFory")
  public void testObjectInputValidation(Fory fory) {
    // ObjectStreamSerializer serializer = new ObjectStreamSerializer(fory, HTMLDocument.class);
    // MemoryBuffer buffer = MemoryBuffer.newHeapBuffer(32);
    // HTMLDocument document = new HTMLDocument();
    // context.writeRefOrNull(document);
    // serializer.write(buffer, document);
    // context.tryPreserveRefId();
    // HTMLDocument newDocument = (HTMLDocument) serializer.read(buffer);
    fory.registerSerializer(
        ValidationTestClass2.class,
        new ObjectStreamSerializer(fory.getTypeResolver(), ValidationTestClass2.class));
    int realState = 100;
    String str = "abc";
    ValidationTestClass2 obj = new ValidationTestClass2(str, realState);
    ValidationTestClass2 obj2 = (ValidationTestClass2) serDe(fory, obj);
    assertEquals(obj2.realState, realState);
    assertEquals(obj2.str, str);
    // assert validation callback work.
    assertEquals(obj2.state, realState);
  }

  @Test(dataProvider = "foryCopyConfig")
  public void testObjectInputValidationCopy(Fory fory) {
    fory.registerSerializer(
        ValidationTestClass2.class,
        new ObjectStreamSerializer(fory.getTypeResolver(), ValidationTestClass2.class));
    int realState = 100;
    String str = "abc";
    ValidationTestClass2 obj = new ValidationTestClass2(str, realState);
    ValidationTestClass2 obj2 = fory.copy(obj);
    assertEquals(obj2.realState, realState);
    assertEquals(obj2.str, str);
  }

  @EqualsAndHashCode(callSuper = true)
  public static class WriteObjectTestClass4 extends WriteObjectTestClass {

    public WriteObjectTestClass4(char[] value) {
      super(value);
    }

    private Object writeReplace() {
      return this;
    }

    private Object readResolve() {
      return this;
    }
  }

  @Test(dataProvider = "javaFory")
  public void testWriteObjectReplace(Fory fory) throws MalformedURLException {
    fory.registerSerializer(
        WriteObjectTestClass4.class,
        new ObjectStreamSerializer(fory.getTypeResolver(), WriteObjectTestClass4.class));

    Assert.assertEquals(
        serDeCheckSerializer(fory, new URL("http://test"), "ReplaceResolve"),
        new URL("http://test"));
    WriteObjectTestClass4 testClassObj4 = new WriteObjectTestClass4(new char[] {'a', 'b'});
    serDeCheckSerializer(fory, testClassObj4, "ObjectStreamSerializer");
  }

  @Test(dataProvider = "foryCopyConfig")
  public void testWriteObjectReplaceCopy(Fory fory) throws MalformedURLException {
    fory.registerSerializer(
        WriteObjectTestClass4.class,
        new ObjectStreamSerializer(fory.getTypeResolver(), WriteObjectTestClass4.class));
    copyCheck(fory, new URL("http://test"));
    WriteObjectTestClass4 testClassObj4 = new WriteObjectTestClass4(new char[] {'a', 'b'});
    copyCheck(fory, testClassObj4);
  }

  // ==================== Schema Evolution Tests ====================

  @DataProvider
  public static Object[][] compatibleModeProvider() {
    return new Object[][] {{true}, {false}};
  }

  // ==================== Layer Count Evolution Tests ====================

  /** Base class for layer count tests - single layer. */
  @EqualsAndHashCode
  public static class SingleLayerClass implements Serializable {
    private String name;
    private int value;

    public SingleLayerClass() {}

    public SingleLayerClass(String name, int value) {
      this.name = name;
      this.value = value;
    }

    private void writeObject(ObjectOutputStream s) throws IOException {
      s.defaultWriteObject();
    }

    private void readObject(ObjectInputStream s) throws IOException, ClassNotFoundException {
      s.defaultReadObject();
    }
  }

  /** Two-layer class hierarchy - parent. */
  @EqualsAndHashCode
  public static class TwoLayerParent implements Serializable {
    protected String parentName;
    protected int parentValue;

    public TwoLayerParent() {}

    public TwoLayerParent(String parentName, int parentValue) {
      this.parentName = parentName;
      this.parentValue = parentValue;
    }

    private void writeObject(ObjectOutputStream s) throws IOException {
      s.defaultWriteObject();
    }

    private void readObject(ObjectInputStream s) throws IOException, ClassNotFoundException {
      s.defaultReadObject();
    }
  }

  /** Two-layer class hierarchy - child. */
  @EqualsAndHashCode(callSuper = true)
  public static class TwoLayerChild extends TwoLayerParent {
    private String childName;
    private double childValue;

    public TwoLayerChild() {}

    public TwoLayerChild(String parentName, int parentValue, String childName, double childValue) {
      super(parentName, parentValue);
      this.childName = childName;
      this.childValue = childValue;
    }

    private void writeObject(ObjectOutputStream s) throws IOException {
      s.defaultWriteObject();
    }

    private void readObject(ObjectInputStream s) throws IOException, ClassNotFoundException {
      s.defaultReadObject();
    }
  }

  /** Three-layer class hierarchy - grandchild. */
  @EqualsAndHashCode(callSuper = true)
  public static class ThreeLayerGrandchild extends TwoLayerChild {
    private String grandchildName;
    private long grandchildValue;

    public ThreeLayerGrandchild() {}

    public ThreeLayerGrandchild(
        String parentName,
        int parentValue,
        String childName,
        double childValue,
        String grandchildName,
        long grandchildValue) {
      super(parentName, parentValue, childName, childValue);
      this.grandchildName = grandchildName;
      this.grandchildValue = grandchildValue;
    }

    private void writeObject(ObjectOutputStream s) throws IOException {
      s.defaultWriteObject();
    }

    private void readObject(ObjectInputStream s) throws IOException, ClassNotFoundException {
      s.defaultReadObject();
    }
  }

  @Test(dataProvider = "javaFory")
  public void testSingleLayerSerialization(Fory fory) {
    fory.registerSerializer(
        SingleLayerClass.class,
        new ObjectStreamSerializer(fory.getTypeResolver(), SingleLayerClass.class));
    SingleLayerClass obj = new SingleLayerClass("test", 42);
    serDeCheckSerializer(fory, obj, "ObjectStreamSerializer");
  }

  @Test(dataProvider = "javaFory")
  public void testTwoLayerSerialization(Fory fory) {
    fory.registerSerializer(
        TwoLayerChild.class,
        new ObjectStreamSerializer(fory.getTypeResolver(), TwoLayerChild.class));
    TwoLayerChild obj = new TwoLayerChild("parent", 10, "child", 3.14);
    serDeCheckSerializer(fory, obj, "ObjectStreamSerializer");
  }

  @Test(dataProvider = "javaFory")
  public void testThreeLayerSerialization(Fory fory) {
    fory.registerSerializer(
        ThreeLayerGrandchild.class,
        new ObjectStreamSerializer(fory.getTypeResolver(), ThreeLayerGrandchild.class));
    ThreeLayerGrandchild obj =
        new ThreeLayerGrandchild("parent", 10, "child", 3.14, "grandchild", 100L);
    serDeCheckSerializer(fory, obj, "ObjectStreamSerializer");
  }

  // ==================== Field Schema Evolution Tests ====================

  /** Class with fields that may evolve - version 1. */
  @EqualsAndHashCode
  public static class FieldEvolutionV1 implements Serializable {
    private String name;
    private int oldField;

    public FieldEvolutionV1() {}

    public FieldEvolutionV1(String name, int oldField) {
      this.name = name;
      this.oldField = oldField;
    }

    private void writeObject(ObjectOutputStream s) throws IOException {
      s.defaultWriteObject();
    }

    private void readObject(ObjectInputStream s) throws IOException, ClassNotFoundException {
      s.defaultReadObject();
    }
  }

  /** Class with additional fields - version 2 (reader has more fields). */
  @EqualsAndHashCode
  public static class FieldEvolutionV2 implements Serializable {
    private String name;
    private int oldField;
    private String newField; // Added field
    private double extraField; // Added field

    public FieldEvolutionV2() {}

    public FieldEvolutionV2(String name, int oldField, String newField, double extraField) {
      this.name = name;
      this.oldField = oldField;
      this.newField = newField;
      this.extraField = extraField;
    }

    private void writeObject(ObjectOutputStream s) throws IOException {
      s.defaultWriteObject();
    }

    private void readObject(ObjectInputStream s) throws IOException, ClassNotFoundException {
      s.defaultReadObject();
    }
  }

  @Test(dataProvider = "javaFory")
  public void testFieldEvolutionSameSchema(Fory fory) {
    fory.registerSerializer(
        FieldEvolutionV1.class,
        new ObjectStreamSerializer(fory.getTypeResolver(), FieldEvolutionV1.class));
    FieldEvolutionV1 obj = new FieldEvolutionV1("test", 42);
    serDeCheckSerializer(fory, obj, "ObjectStreamSerializer");
  }

  // ==================== PutFields/DefaultReadObject Tests ====================

  /** Class that uses putFields for writing. */
  @EqualsAndHashCode
  public static class PutFieldsWriter implements Serializable {
    private String actualField;
    private int actualValue;

    // Define serialPersistentFields to control serialization format
    private static final ObjectStreamField[] serialPersistentFields = {
      new ObjectStreamField("serializedName", String.class),
      new ObjectStreamField("serializedValue", Integer.TYPE)
    };

    public PutFieldsWriter() {}

    public PutFieldsWriter(String actualField, int actualValue) {
      this.actualField = actualField;
      this.actualValue = actualValue;
    }

    private void writeObject(ObjectOutputStream s) throws IOException {
      ObjectOutputStream.PutField fields = s.putFields();
      fields.put("serializedName", actualField);
      fields.put("serializedValue", actualValue);
      s.writeFields();
    }

    private void readObject(ObjectInputStream s) throws IOException, ClassNotFoundException {
      // Using defaultReadObject - expects fields named in serialPersistentFields
      s.defaultReadObject();
    }
  }

  /** Class that uses defaultWriteObject and getFields for reading. */
  @EqualsAndHashCode
  public static class DefaultWriteGetFieldsReader implements Serializable {
    private String name;
    private int value;
    private transient String computed;

    public DefaultWriteGetFieldsReader() {}

    public DefaultWriteGetFieldsReader(String name, int value) {
      this.name = name;
      this.value = value;
      this.computed = name + ":" + value;
    }

    private void writeObject(ObjectOutputStream s) throws IOException {
      s.defaultWriteObject();
    }

    private void readObject(ObjectInputStream s) throws IOException, ClassNotFoundException {
      ObjectInputStream.GetField fields = s.readFields();
      name = (String) fields.get("name", null);
      value = fields.get("value", 0);
      computed = name + ":" + value;
    }
  }

  @Test(dataProvider = "compatibleModeProvider")
  public void testPutFieldsWithDefaultReadObject(boolean compatible) {
    Fory fory =
        Fory.builder()
            .withXlang(false)
            .requireClassRegistration(false)
            .withRefTracking(true)
            .withCompatible(compatible)
            .build();
    fory.registerSerializer(
        PutFieldsWriter.class,
        new ObjectStreamSerializer(fory.getTypeResolver(), PutFieldsWriter.class));

    PutFieldsWriter obj = new PutFieldsWriter("testName", 123);
    MemoryBuffer buffer = MemoryBuffer.newHeapBuffer(256);
    fory.serialize(buffer, obj);

    // Deserialize - defaultReadObject should handle the putFields format
    buffer.readerIndex(0);
    PutFieldsWriter result = (PutFieldsWriter) fory.deserialize(buffer);
    // Note: actualField/actualValue won't be populated directly since
    // serialPersistentFields maps to different names
  }

  @Test(dataProvider = "compatibleModeProvider")
  public void testDefaultWriteObjectWithGetFields(boolean compatible) {
    Fory fory =
        Fory.builder()
            .withXlang(false)
            .requireClassRegistration(false)
            .withRefTracking(true)
            .withCompatible(compatible)
            .build();
    fory.registerSerializer(
        DefaultWriteGetFieldsReader.class,
        new ObjectStreamSerializer(fory.getTypeResolver(), DefaultWriteGetFieldsReader.class));

    DefaultWriteGetFieldsReader obj = new DefaultWriteGetFieldsReader("test", 42);
    assertEquals(obj.computed, "test:42");

    MemoryBuffer buffer = MemoryBuffer.newHeapBuffer(256);
    fory.serialize(buffer, obj);

    buffer.readerIndex(0);
    DefaultWriteGetFieldsReader result = (DefaultWriteGetFieldsReader) fory.deserialize(buffer);
    assertEquals(result.name, "test");
    assertEquals(result.value, 42);
    assertEquals(result.computed, "test:42");
  }

  // ==================== SerialPersistentFields Inconsistency Tests ====================

  /** Writer class with specific serialPersistentFields. */
  @EqualsAndHashCode
  public static class SerialFieldsWriter implements Serializable {
    private String data;
    private int number;

    // Define custom serialPersistentFields
    private static final ObjectStreamField[] serialPersistentFields = {
      new ObjectStreamField("customData", String.class),
      new ObjectStreamField("customNumber", Integer.TYPE),
      new ObjectStreamField("extraField", Long.TYPE) // Extra field not in actual class
    };

    public SerialFieldsWriter() {}

    public SerialFieldsWriter(String data, int number) {
      this.data = data;
      this.number = number;
    }

    private void writeObject(ObjectOutputStream s) throws IOException {
      ObjectOutputStream.PutField fields = s.putFields();
      fields.put("customData", data);
      fields.put("customNumber", number);
      fields.put("extraField", 999L);
      s.writeFields();
    }

    private void readObject(ObjectInputStream s) throws IOException, ClassNotFoundException {
      ObjectInputStream.GetField fields = s.readFields();
      data = (String) fields.get("customData", null);
      number = fields.get("customNumber", 0);
      // extraField is read but not stored
    }
  }

  @Test(dataProvider = "compatibleModeProvider")
  public void testSerialPersistentFieldsInconsistentWithReader(boolean compatible) {
    Fory fory =
        Fory.builder()
            .withXlang(false)
            .requireClassRegistration(false)
            .withRefTracking(true)
            .withCompatible(compatible)
            .build();
    fory.registerSerializer(
        SerialFieldsWriter.class,
        new ObjectStreamSerializer(fory.getTypeResolver(), SerialFieldsWriter.class));

    SerialFieldsWriter obj = new SerialFieldsWriter("testData", 42);
    MemoryBuffer buffer = MemoryBuffer.newHeapBuffer(256);
    fory.serialize(buffer, obj);

    buffer.readerIndex(0);
    SerialFieldsWriter result = (SerialFieldsWriter) fory.deserialize(buffer);
    assertEquals(result.data, "testData");
    assertEquals(result.number, 42);
  }

  /** Class that writes with defaultWriteObject but has serialPersistentFields defined. */
  @EqualsAndHashCode
  public static class MixedSerializationClass implements Serializable {
    private String name;
    private int value;

    // serialPersistentFields different from actual fields
    private static final ObjectStreamField[] serialPersistentFields = {
      new ObjectStreamField("name", String.class),
      new ObjectStreamField("value", Integer.TYPE),
      new ObjectStreamField("nonExistentField", Double.TYPE)
    };

    public MixedSerializationClass() {}

    public MixedSerializationClass(String name, int value) {
      this.name = name;
      this.value = value;
    }

    private void writeObject(ObjectOutputStream s) throws IOException {
      ObjectOutputStream.PutField fields = s.putFields();
      fields.put("name", name);
      fields.put("value", value);
      fields.put("nonExistentField", 3.14);
      s.writeFields();
    }

    private void readObject(ObjectInputStream s) throws IOException, ClassNotFoundException {
      ObjectInputStream.GetField fields = s.readFields();
      name = (String) fields.get("name", null);
      value = fields.get("value", 0);
      // nonExistentField is ignored
    }
  }

  @Test(dataProvider = "compatibleModeProvider")
  public void testMixedSerialization(boolean compatible) {
    Fory fory =
        Fory.builder()
            .withXlang(false)
            .requireClassRegistration(false)
            .withRefTracking(true)
            .withCompatible(compatible)
            .build();
    fory.registerSerializer(
        MixedSerializationClass.class,
        new ObjectStreamSerializer(fory.getTypeResolver(), MixedSerializationClass.class));

    MixedSerializationClass obj = new MixedSerializationClass("test", 42);
    MemoryBuffer buffer = MemoryBuffer.newHeapBuffer(256);
    fory.serialize(buffer, obj);

    buffer.readerIndex(0);
    MixedSerializationClass result = (MixedSerializationClass) fory.deserialize(buffer);
    assertEquals(result.name, "test");
    assertEquals(result.value, 42);
  }

  // ==================== Complex Hierarchy Schema Evolution Tests ====================

  /** Parent class with putFields writer. */
  public static class HierarchyParentPutFields implements Serializable {
    protected String parentData;

    private static final ObjectStreamField[] serialPersistentFields = {
      new ObjectStreamField("parentData", String.class),
      new ObjectStreamField("extraParentField", Integer.TYPE)
    };

    public HierarchyParentPutFields() {}

    public HierarchyParentPutFields(String parentData) {
      this.parentData = parentData;
    }

    private void writeObject(ObjectOutputStream s) throws IOException {
      ObjectOutputStream.PutField fields = s.putFields();
      fields.put("parentData", parentData);
      fields.put("extraParentField", 100);
      s.writeFields();
    }

    private void readObject(ObjectInputStream s) throws IOException, ClassNotFoundException {
      ObjectInputStream.GetField fields = s.readFields();
      parentData = (String) fields.get("parentData", null);
    }
  }

  /** Child class with defaultWriteObject. */
  @EqualsAndHashCode(callSuper = false)
  public static class HierarchyChildDefault extends HierarchyParentPutFields {
    private String childData;
    private int childValue;

    public HierarchyChildDefault() {}

    public HierarchyChildDefault(String parentData, String childData, int childValue) {
      super(parentData);
      this.childData = childData;
      this.childValue = childValue;
    }

    private void writeObject(ObjectOutputStream s) throws IOException {
      s.defaultWriteObject();
    }

    private void readObject(ObjectInputStream s) throws IOException, ClassNotFoundException {
      s.defaultReadObject();
    }

    @Override
    public boolean equals(Object o) {
      if (this == o) return true;
      if (o == null || getClass() != o.getClass()) return false;
      HierarchyChildDefault that = (HierarchyChildDefault) o;
      return childValue == that.childValue
          && java.util.Objects.equals(parentData, that.parentData)
          && java.util.Objects.equals(childData, that.childData);
    }

    @Override
    public int hashCode() {
      return java.util.Objects.hash(parentData, childData, childValue);
    }
  }

  @Test(dataProvider = "compatibleModeProvider")
  public void testHierarchyMixedSerialization(boolean compatible) {
    Fory fory =
        Fory.builder()
            .withXlang(false)
            .requireClassRegistration(false)
            .withRefTracking(true)
            .withCompatible(compatible)
            .build();
    fory.registerSerializer(
        HierarchyChildDefault.class,
        new ObjectStreamSerializer(fory.getTypeResolver(), HierarchyChildDefault.class));

    HierarchyChildDefault obj = new HierarchyChildDefault("parent", "child", 42);
    MemoryBuffer buffer = MemoryBuffer.newHeapBuffer(256);
    fory.serialize(buffer, obj);

    buffer.readerIndex(0);
    HierarchyChildDefault result = (HierarchyChildDefault) fory.deserialize(buffer);
    assertEquals(result.parentData, "parent");
    assertEquals(result.childData, "child");
    assertEquals(result.childValue, 42);
  }

  @Test
  public void testObjectStreamExpectedParentLayer() {
    Fory writerFory =
        Fory.builder()
            .withXlang(false)
            .withRefTracking(true)
            .withCodegen(false)
            .withMetaShare(true)
            .withCompatible(false)
            .build();
    writerFory.register(HierarchyChildDefault.class);
    writerFory.registerSerializer(
        HierarchyChildDefault.class,
        new ObjectStreamSerializer(writerFory.getTypeResolver(), HierarchyChildDefault.class));

    Fory readerFory =
        Fory.builder()
            .withXlang(false)
            .withRefTracking(true)
            .withCodegen(false)
            .withMetaShare(true)
            .withCompatible(false)
            .build();
    readerFory.register(HierarchyChildDefault.class);
    readerFory.registerSerializer(
        HierarchyChildDefault.class,
        new ObjectStreamSerializer(readerFory.getTypeResolver(), HierarchyChildDefault.class));
    writerFory.setMetaWriteContext(new MetaWriteContext());
    readerFory.setMetaReadContext(new MetaReadContext());

    HierarchyChildDefault obj = new HierarchyChildDefault("parent", "child", 42);
    HierarchyChildDefault result =
        (HierarchyChildDefault) readerFory.deserialize(writerFory.serialize(obj));
    assertEquals(result.parentData, "parent");
    assertEquals(result.childData, "child");
    assertEquals(result.childValue, 42);
  }

  public static class LayerEvolutionBase implements Serializable {
    public String base;

    private void writeObject(ObjectOutputStream s) throws IOException {
      s.defaultWriteObject();
    }

    private void readObject(ObjectInputStream s) throws IOException, ClassNotFoundException {
      s.defaultReadObject();
    }
  }

  public static class LayerOverflowValue implements Serializable {
    public int value;
    public transient LayerOverflowValue child;

    private void writeObject(ObjectOutputStream stream) throws IOException {
      stream.writeObject(child);
      stream.defaultWriteObject();
    }

    private void readObject(ObjectInputStream stream) throws IOException, ClassNotFoundException {
      child = (LayerOverflowValue) stream.readObject();
      stream.defaultReadObject();
    }
  }

  @Test
  public void testLayerOverflowReuse() throws Exception {
    Fory reader =
        Fory.builder()
            .withXlang(false)
            .withCompatible(true)
            .withScopedMetaShare(true)
            .withCodegen(false)
            .withMaxSchemaVersionsPerType(1)
            .build();
    reader.register(LayerOverflowValue.class, 4000);
    ObjectStreamSerializer serializer =
        new ObjectStreamSerializer(reader.getTypeResolver(), LayerOverflowValue.class);
    reader.registerSerializer(LayerOverflowValue.class, serializer);
    byte[] first = layerOverflowBytes("extraA", 17);
    byte[] overflow = layerOverflowBytes("extraB", 29);
    assertEquals(((LayerOverflowValue) reader.deserialize(first)).value, 17);
    LongMap<TypeInfo> cache = TestUtils.getFieldValue(serializer, "typeInfoByHeaderHash");
    for (int i = 0; i < 2; i++) {
      LayerOverflowValue decoded = (LayerOverflowValue) reader.deserialize(overflow);
      assertEquals(decoded.value, 29);
      assertEquals(decoded.child.value, 30);
      assertEquals(cache.size, 1);
      byte[] truncated = java.util.Arrays.copyOf(overflow, overflow.length - 1);
      Assert.assertThrows(() -> reader.deserialize(truncated));
      assertEquals(cache.size, 1);
    }
    assertEquals(((LayerOverflowValue) reader.deserialize(first)).value, 17);
  }

  private static byte[] layerOverflowBytes(String extra, int value) throws Exception {
    String packageName = LayerOverflowValue.class.getPackage().getName();
    String className = "ObjectStreamSerializerTest$LayerOverflowValue";
    // Use javac so private instance serialization hooks remain available to lookup.
    Class<?> type =
        ClassUtils.loadClass(
            packageName,
            className,
            "package "
                + packageName
                + "; public class "
                + className
                + " implements java.io.Serializable { public int value; public int "
                + extra
                + "; public transient "
                + className
                + " child;"
                + " private void writeObject(java.io.ObjectOutputStream s) throws java.io.IOException {"
                + " s.writeObject(child); s.defaultWriteObject(); }"
                + " private void readObject(java.io.ObjectInputStream s) throws java.io.IOException, ClassNotFoundException {"
                + " child = ("
                + className
                + ") s.readObject(); s.defaultReadObject(); } }");
    Fory writer =
        Fory.builder()
            .withXlang(false)
            .withCompatible(true)
            .withScopedMetaShare(true)
            .withCodegen(false)
            .withClassLoader(type.getClassLoader())
            .build();
    writer.register(type, 4000);
    writer.registerSerializer(type, new ObjectStreamSerializer(writer.getTypeResolver(), type));
    Object root = type.getConstructor().newInstance();
    Object child = type.getConstructor().newInstance();
    type.getField("value").setInt(root, value);
    type.getField("value").setInt(child, value + 1);
    type.getField("child").set(root, child);
    return writer.serialize(root);
  }

  public static class LayerEvolutionReceiverOnly extends LayerEvolutionBase {
    public transient boolean noDataCalled;

    private void readObjectNoData() {
      noDataCalled = true;
    }
  }

  public static class LayerEvolutionChild extends LayerEvolutionReceiverOnly {
    public String child;
  }

  public static class LayerNameCacheWriter extends LayerEvolutionChild {
    private String name = "test";
    private int value = 42;

    private void writeObject(ObjectOutputStream s) throws IOException {
      s.defaultWriteObject();
    }

    private void readObject(ObjectInputStream s) throws IOException, ClassNotFoundException {
      s.defaultReadObject();
    }
  }

  @Test
  public void testLayerEvolution() throws Exception {
    String packageName = getClass().getPackage().getName();
    String classPrefix = "ObjectStreamSerializerTest$LayerEvolution";
    ClassLoader writerLoader =
        JaninoUtils.compile(
            new ClassLoader(null) {},
            new CompileUnit(
                packageName,
                classPrefix + "Base",
                "package "
                    + packageName
                    + "; public class "
                    + classPrefix
                    + "Base implements java.io.Serializable {"
                    + " public String base;"
                    + " private void writeObject(java.io.ObjectOutputStream s)"
                    + " throws java.io.IOException { s.defaultWriteObject(); }"
                    + " private void readObject(java.io.ObjectInputStream s)"
                    + " throws java.io.IOException, ClassNotFoundException {"
                    + " s.defaultReadObject(); } }"),
            new CompileUnit(
                packageName,
                classPrefix + "SenderOnly",
                "package "
                    + packageName
                    + "; public class "
                    + classPrefix
                    + "SenderOnly extends "
                    + classPrefix
                    + "Base { public String sender; }"),
            new CompileUnit(
                packageName,
                classPrefix + "Child",
                "package "
                    + packageName
                    + "; public class "
                    + classPrefix
                    + "Child extends "
                    + classPrefix
                    + "SenderOnly { public String child; public "
                    + classPrefix
                    + "Child() {"
                    + " base = \"base\"; sender = \"sender\"; child = \"child\"; } }"));
    Class<?> writerType = writerLoader.loadClass(packageName + "." + classPrefix + "Child");
    Assert.assertTrue(ClassResolver.requireJavaSerialization(LayerEvolutionChild.class));
    Fory writer =
        Fory.builder()
            .withXlang(false)
            .withClassLoader(writerLoader)
            .withCodegen(false)
            .withMetaShare(true)
            .withCompatible(false)
            .build();
    writer.register(writerType);
    writer.registerSerializer(
        writerType, new ObjectStreamSerializer(writer.getTypeResolver(), writerType));
    writer.setMetaWriteContext(new MetaWriteContext());
    byte[] bytes = writer.serialize(writerType.getConstructor().newInstance());

    Fory reader =
        Fory.builder()
            .withXlang(false)
            .withCodegen(false)
            .withMetaShare(true)
            .withCompatible(false)
            .build();
    reader.register(LayerEvolutionChild.class);
    reader.registerSerializer(
        LayerEvolutionChild.class,
        new ObjectStreamSerializer(reader.getTypeResolver(), LayerEvolutionChild.class));
    reader.setMetaReadContext(new MetaReadContext());

    LayerEvolutionChild result = (LayerEvolutionChild) reader.deserialize(bytes);
    assertEquals(result.base, "base");
    assertEquals(result.child, "child");
    assertEquals(result.noDataCalled, true);
  }

  @Test
  public void testLayerNameCacheBound() {
    Assert.assertTrue(ClassResolver.requireJavaSerialization(LayerNameCacheWriter.class));
    Assert.assertTrue(ClassResolver.requireJavaSerialization(SingleLayerClass.class));
    Fory writer =
        Fory.builder()
            .withXlang(false)
            .withCodegen(false)
            .withMetaShare(true)
            .withCompatible(false)
            .build();
    writer.register(LayerNameCacheWriter.class);
    writer.registerSerializer(
        LayerNameCacheWriter.class,
        new ObjectStreamSerializer(writer.getTypeResolver(), LayerNameCacheWriter.class));
    writer.setMetaWriteContext(new MetaWriteContext());

    Fory reader =
        Fory.builder()
            .withXlang(false)
            .withCodegen(false)
            .withMetaShare(true)
            .withCompatible(false)
            .build();
    reader.register(SingleLayerClass.class);
    ObjectStreamSerializer readerSerializer =
        new ObjectStreamSerializer(reader.getTypeResolver(), SingleLayerClass.class);
    reader.registerSerializer(SingleLayerClass.class, readerSerializer);
    reader.setMetaReadContext(new MetaReadContext());

    byte[] bytes = writer.serialize(new LayerNameCacheWriter());
    SingleLayerClass result = (SingleLayerClass) reader.deserialize(bytes);
    assertEquals(result, new SingleLayerClass("test", 42));
    ObjectMap<?, ?> cache = TestUtils.getFieldValue(readerSerializer, "layerClassNameCache");
    assertEquals(cache.size, 2);

    reader.setMetaReadContext(new MetaReadContext());
    result = (SingleLayerClass) reader.deserialize(bytes);
    assertEquals(result, new SingleLayerClass("test", 42));
    assertEquals(cache.size, 2);
  }

  @Test
  public void testLayerTypeDefName() {
    Fory fory =
        Fory.builder()
            .withXlang(false)
            .requireClassRegistration(false)
            .withCodegen(false)
            .withMetaShare(true)
            .withCompatible(false)
            .build();
    ClassResolver classResolver = (ClassResolver) fory.getTypeResolver();
    ObjectStreamSerializer serializer =
        new ObjectStreamSerializer(classResolver, SingleLayerClass.class);
    TypeDef typeDef = classResolver.getTypeDef(MixedSerializationClass.class, false);
    CompatibleLayerSerializer<?> layerSerializer =
        new CompatibleLayerSerializer<>(
            classResolver,
            MixedSerializationClass.class,
            typeDef,
            LayerMarkerClassGenerator.getOrCreate(MixedSerializationClass.class, 0));
    MemoryBuffer buffer = MemoryBuffer.newHeapBuffer(256);
    fory.setMetaWriteContext(new MetaWriteContext());
    withWriteContext(
        fory,
        buffer,
        writeContext -> {
          buffer.writeInt16((short) 1);
          classResolver.writeClassInternal(writeContext, SingleLayerClass.class);
          layerSerializer.writeLayerClassMeta(writeContext);
        });

    fory.setMetaReadContext(new MetaReadContext());
    ForyException error =
        Assert.expectThrows(
            ForyException.class, () -> withReadContext(fory, buffer, serializer::read));
    Assert.assertTrue(error.getMessage().contains("does not match its TypeDef"));
    ConcurrentHashMap<?, ?> remoteTypeDefs =
        TestUtils.getFieldValue(classResolver.getSharedRegistry(), "remoteTypeDefByHeaderHash");
    assertEquals(remoteTypeDefs.size(), 0);
  }

  @Test
  public void testLayerHeaderHashHit() throws Exception {
    Fory fory =
        Fory.builder()
            .withXlang(false)
            .requireClassRegistration(false)
            .withCodegen(false)
            .withMetaShare(true)
            .withCompatible(true)
            .build();
    TypeResolver typeResolver = fory.getTypeResolver();
    ObjectStreamSerializer serializer =
        new ObjectStreamSerializer(typeResolver, SingleLayerClass.class);
    TypeDef localTypeDef = typeResolver.getTypeDef(SingleLayerClass.class, false);
    TypeInfo localTypeInfo = new TypeInfo(SingleLayerClass.class, localTypeDef);
    long headerHash = TypeDef.headerHash(localTypeDef.getId());
    LongMap<TypeInfo> cache = TestUtils.getFieldValue(serializer, "typeInfoByHeaderHash");
    TypeInfo remoteOwner = new TypeInfo(MixedSerializationClass.class, localTypeDef);
    cache.put(headerHash, remoteOwner);
    Method readLayerTypeInfo =
        ObjectStreamSerializer.class.getDeclaredMethod(
            "readLayerTypeInfo",
            TypeResolver.class,
            MemoryBuffer.class,
            String.class,
            Class.class,
            TypeInfo.class,
            long.class);
    readLayerTypeInfo.setAccessible(true);

    long currentHeader = (localTypeDef.getId() & ~0xfffL) | 7;
    MemoryBuffer body = MemoryBuffer.fromByteArray(new byte[7]);
    TypeInfo first =
        (TypeInfo)
            readLayerTypeInfo.invoke(
                serializer,
                typeResolver,
                body,
                SingleLayerClass.class.getName(),
                SingleLayerClass.class,
                localTypeInfo,
                currentHeader);

    assertSame(first.getType(), SingleLayerClass.class);
    assertSame(first.getTypeDef(), localTypeDef);
    assertSame(cache.get(headerHash), remoteOwner);
    assertEquals(body.readerIndex(), body.size());

    MemoryBuffer secondBody = MemoryBuffer.fromByteArray(new byte[9]);
    long secondHeader = (localTypeDef.getId() & ~0xfffL) | 9;
    TypeInfo second =
        (TypeInfo)
            readLayerTypeInfo.invoke(
                serializer,
                typeResolver,
                secondBody,
                SingleLayerClass.class.getName(),
                SingleLayerClass.class,
                localTypeInfo,
                secondHeader);
    assertSame(second.getType(), SingleLayerClass.class);
    assertSame(second.getTypeDef(), localTypeDef);
    assertSame(cache.get(headerHash), remoteOwner);
    assertEquals(secondBody.readerIndex(), secondBody.size());

    MemoryBuffer truncated = MemoryBuffer.fromByteArray(new byte[8]);
    InvocationTargetException error =
        Assert.expectThrows(
            InvocationTargetException.class,
            () ->
                readLayerTypeInfo.invoke(
                    serializer,
                    typeResolver,
                    truncated,
                    SingleLayerClass.class.getName(),
                    SingleLayerClass.class,
                    localTypeInfo,
                    secondHeader));
    Assert.assertTrue(error.getCause() instanceof IndexOutOfBoundsException);
  }

  @Test
  public void testLocalLayerSerializerReuse() throws Exception {
    Fory writer =
        Fory.builder()
            .withXlang(false)
            .withCodegen(false)
            .withMetaShare(true)
            .withCompatible(false)
            .build();
    writer.register(SingleLayerClass.class);
    writer.registerSerializer(
        SingleLayerClass.class,
        new ObjectStreamSerializer(writer.getTypeResolver(), SingleLayerClass.class));
    writer.setMetaWriteContext(new MetaWriteContext());
    byte[] firstBytes = writer.serialize(new SingleLayerClass("first", 1));
    writer.setMetaWriteContext(new MetaWriteContext());
    byte[] secondBytes = writer.serialize(new SingleLayerClass("second", 2));

    Fory reader =
        Fory.builder()
            .withXlang(false)
            .withCodegen(false)
            .withMetaShare(true)
            .withCompatible(false)
            .build();
    reader.register(SingleLayerClass.class);
    ObjectStreamSerializer serializer =
        new ObjectStreamSerializer(reader.getTypeResolver(), SingleLayerClass.class);
    reader.registerSerializer(SingleLayerClass.class, serializer);
    Object[] slotsInfos = TestUtils.getFieldValue(serializer, "slotsInfos");
    Object slot = slotsInfos[0];
    CompatibleLayerSerializerBase localSerializer =
        TestUtils.getFieldValue(slot, "slotsSerializer");

    reader.setMetaReadContext(new MetaReadContext());
    assertEquals(reader.deserialize(firstBytes), new SingleLayerClass("first", 1));

    boolean[] replacementUsed = {false};
    CompatibleLayerSerializerBase replacement =
        new CompatibleLayerSerializer<SingleLayerClass>(
            reader.getTypeResolver(),
            SingleLayerClass.class,
            localSerializer.getLayerTypeDef(),
            LayerMarkerClassGenerator.getOrCreate(SingleLayerClass.class, 0)) {
          @Override
          public SingleLayerClass readAndSetFields(ReadContext context, SingleLayerClass value) {
            replacementUsed[0] = true;
            return super.readAndSetFields(context, value);
          }
        };
    Field slotsSerializer = slot.getClass().getDeclaredField("slotsSerializer");
    slotsSerializer.setAccessible(true);
    slotsSerializer.set(slot, replacement);

    reader.setMetaReadContext(new MetaReadContext());
    assertEquals(reader.deserialize(secondBytes), new SingleLayerClass("second", 2));
    Assert.assertTrue(replacementUsed[0]);
    LongMap<TypeInfo> cache = TestUtils.getFieldValue(serializer, "typeInfoByHeaderHash");
    assertEquals(cache.size, 0);
  }

  @Test
  public void testSenderLayerOwner() throws Exception {
    Fory fory =
        Fory.builder()
            .withXlang(false)
            .requireClassRegistration(false)
            .withCodegen(false)
            .withMetaShare(true)
            .withCompatible(true)
            .build();
    TypeResolver typeResolver = fory.getTypeResolver();
    ObjectStreamSerializer serializer =
        new ObjectStreamSerializer(typeResolver, MixedSerializationClass.class);
    TypeDef typeDef = typeResolver.getTypeDef(SingleLayerClass.class, false);
    long headerHash = TypeDef.headerHash(typeDef.getId());
    Method readLayerTypeInfo =
        ObjectStreamSerializer.class.getDeclaredMethod(
            "readLayerTypeInfo",
            TypeResolver.class,
            MemoryBuffer.class,
            String.class,
            Class.class,
            TypeInfo.class,
            long.class);
    readLayerTypeInfo.setAccessible(true);
    MemoryBuffer layerFrame = MemoryBuffer.fromByteArray(typeDef.getEncoded());
    long header = layerFrame.readInt64();

    TypeInfo senderOnly =
        (TypeInfo)
            readLayerTypeInfo.invoke(
                serializer,
                typeResolver,
                layerFrame,
                SingleLayerClass.class.getName(),
                null,
                null,
                header);

    assertSame(senderOnly.getType(), UnknownClass.UnknownStruct.class);
    LongMap<TypeInfo> layerCache = TestUtils.getFieldValue(serializer, "typeInfoByHeaderHash");
    Assert.assertNull(layerCache.get(headerHash));
    ConcurrentHashMap<?, ?> remoteTypeDefs =
        TestUtils.getFieldValue(typeResolver.getSharedRegistry(), "remoteTypeDefByHeaderHash");
    Assert.assertFalse(remoteTypeDefs.containsKey(headerHash));

    MemoryBuffer dynamicFrame = MemoryBuffer.newHeapBuffer(typeDef.getEncoded().length + 4);
    dynamicFrame.writeUInt8(Types.COMPATIBLE_STRUCT);
    dynamicFrame.writeVarUInt32(0);
    dynamicFrame.writeBytes(typeDef.getEncoded());
    fory.setMetaReadContext(new MetaReadContext());
    TypeInfo dynamic = withReadContext(fory, dynamicFrame, typeResolver::readTypeInfo);

    assertSame(dynamic.getType(), SingleLayerClass.class);
    Assert.assertFalse(remoteTypeDefs.containsKey(headerHash));
  }

  @Test
  public void testLayerInstanceOwnerMismatch() throws Exception {
    Fory fory =
        Fory.builder()
            .withXlang(false)
            .requireClassRegistration(false)
            .withCodegen(false)
            .withMetaShare(true)
            .withCompatible(true)
            .build();
    fory.register(SingleLayerClass.class, "test", "SharedLayer");
    TypeResolver typeResolver = fory.getTypeResolver();
    ObjectStreamSerializer serializer =
        new ObjectStreamSerializer(typeResolver, SingleLayerClass.class);
    TypeDef remoteTypeDef = namedRemoteTypeDef(TwoLayerParent.class);
    long headerHash = TypeDef.headerHash(remoteTypeDef.getId());
    TypeDef localTypeDef = typeResolver.getTypeDef(SingleLayerClass.class, false);
    assertEquals(
        ((ClassResolver) typeResolver).getRegisteredName(SingleLayerClass.class),
        remoteTypeDef.getClassName());
    assertSame(remoteTypeDef.getClassSpec().type, TwoLayerParent.class);
    Assert.assertNotEquals(TypeDef.headerHash(localTypeDef.getId()), headerHash);
    TypeInfo remoteOwner = new TypeInfo(TwoLayerParent.class, remoteTypeDef);
    LongMap<TypeInfo> cache = TestUtils.getFieldValue(serializer, "typeInfoByHeaderHash");
    cache.put(headerHash, remoteOwner);
    Method readLayerTypeInfo =
        ObjectStreamSerializer.class.getDeclaredMethod(
            "readLayerTypeInfo",
            TypeResolver.class,
            MemoryBuffer.class,
            String.class,
            Class.class,
            TypeInfo.class,
            long.class);
    readLayerTypeInfo.setAccessible(true);
    long currentHeader = (remoteTypeDef.getId() & ~0xfffL) | 4;
    MemoryBuffer body = MemoryBuffer.fromByteArray(new byte[4]);

    TypeInfo localTypeInfo = new TypeInfo(SingleLayerClass.class, localTypeDef);
    InvocationTargetException error =
        Assert.expectThrows(
            InvocationTargetException.class,
            () ->
                readLayerTypeInfo.invoke(
                    serializer,
                    typeResolver,
                    body,
                    remoteTypeDef.getClassName(),
                    SingleLayerClass.class,
                    localTypeInfo,
                    currentHeader));

    Assert.assertTrue(error.getCause() instanceof ForyException);
    assertSame(cache.get(headerHash), remoteOwner);
  }

  @Test
  public void testLayerGlobalOwnerMismatch() throws Exception {
    Fory fory =
        Fory.builder()
            .withXlang(false)
            .requireClassRegistration(false)
            .withCodegen(false)
            .withMetaShare(true)
            .withCompatible(true)
            .build();
    fory.register(SingleLayerClass.class, "test", "SharedLayer");
    TypeResolver typeResolver = fory.getTypeResolver();
    ObjectStreamSerializer serializer =
        new ObjectStreamSerializer(typeResolver, SingleLayerClass.class);
    TypeDef remoteTypeDef = namedRemoteTypeDef(TwoLayerParent.class);
    typeResolver.cacheRemoteTypeDef(remoteTypeDef);
    long headerHash = TypeDef.headerHash(remoteTypeDef.getId());
    TypeDef localTypeDef = typeResolver.getTypeDef(SingleLayerClass.class, false);
    assertEquals(
        ((ClassResolver) typeResolver).getRegisteredName(SingleLayerClass.class),
        remoteTypeDef.getClassName());
    assertSame(remoteTypeDef.getClassSpec().type, TwoLayerParent.class);
    Assert.assertNotEquals(TypeDef.headerHash(localTypeDef.getId()), headerHash);
    Method readLayerTypeInfo =
        ObjectStreamSerializer.class.getDeclaredMethod(
            "readLayerTypeInfo",
            TypeResolver.class,
            MemoryBuffer.class,
            String.class,
            Class.class,
            TypeInfo.class,
            long.class);
    readLayerTypeInfo.setAccessible(true);
    long currentHeader = (remoteTypeDef.getId() & ~0xfffL) | 4;
    MemoryBuffer body = MemoryBuffer.fromByteArray(new byte[4]);
    TypeInfo localTypeInfo = new TypeInfo(SingleLayerClass.class, localTypeDef);

    InvocationTargetException error =
        Assert.expectThrows(
            InvocationTargetException.class,
            () ->
                readLayerTypeInfo.invoke(
                    serializer,
                    typeResolver,
                    body,
                    remoteTypeDef.getClassName(),
                    SingleLayerClass.class,
                    localTypeInfo,
                    currentHeader));

    Assert.assertTrue(error.getCause() instanceof ForyException);
    LongMap<TypeInfo> cache = TestUtils.getFieldValue(serializer, "typeInfoByHeaderHash");
    Assert.assertNull(cache.get(headerHash));
  }

  private static TypeDef namedRemoteTypeDef(Class<?> owner) {
    Fory writer =
        Fory.builder()
            .withXlang(false)
            .requireClassRegistration(false)
            .withCodegen(false)
            .withMetaShare(true)
            .withCompatible(true)
            .build();
    writer.register(owner, "test", "SharedLayer");
    ClassResolver resolver = (ClassResolver) writer.getTypeResolver();
    TypeDef localTypeDef = resolver.getTypeDef(owner, false);
    return TypeDef.readTypeDefWithoutRootClass(resolver, localTypeDef.getEncoded())
        .bindRootClass(owner);
  }

  @Test
  public void testLayerTypeInfoName() {
    Fory writer =
        Fory.builder()
            .withXlang(false)
            .withCodegen(false)
            .withMetaShare(true)
            .withCompatible(false)
            .build();
    writer.register(SingleLayerClass.class);
    writer.registerSerializer(
        SingleLayerClass.class,
        new ObjectStreamSerializer(writer.getTypeResolver(), SingleLayerClass.class));
    MetaWriteContext metaWriteContext = new MetaWriteContext();
    writer.setMetaWriteContext(metaWriteContext);
    byte[] fullTypeDef = writer.serialize(new SingleLayerClass("value", 1));
    writer.setMetaWriteContext(metaWriteContext);
    byte[] typeDefReference = writer.serialize(new SingleLayerClass("value", 1));

    Fory referenceReader =
        Fory.builder()
            .withXlang(false)
            .withCodegen(false)
            .withMetaShare(true)
            .withCompatible(false)
            .build();
    referenceReader.register(SingleLayerClass.class);
    referenceReader.register(MixedSerializationClass.class);
    referenceReader.registerSerializer(
        SingleLayerClass.class,
        new ObjectStreamSerializer(referenceReader.getTypeResolver(), SingleLayerClass.class));
    TypeInfo wrongTypeInfo =
        new TypeInfo(
            MixedSerializationClass.class,
            referenceReader.getTypeResolver().getTypeDef(MixedSerializationClass.class, false));
    MetaReadContext metaReadContext = new MetaReadContext();
    referenceReader.setMetaReadContext(metaReadContext);
    referenceReader.deserialize(fullTypeDef);
    assertEquals(metaReadContext.readTypeInfos.size, 1);
    metaReadContext.readTypeInfos.set(0, wrongTypeInfo);
    referenceReader.setMetaReadContext(metaReadContext);
    ForyException referenceError =
        Assert.expectThrows(
            ForyException.class, () -> referenceReader.deserialize(typeDefReference));
    Assert.assertTrue(referenceError.getMessage().contains("does not match its TypeDef"));
  }

  @Test
  public void testNamedLayerTypeInfoReference() {
    Fory writer =
        Fory.builder()
            .withXlang(false)
            .withCodegen(false)
            .withMetaShare(true)
            .withCompatible(false)
            .build();
    writer.register(SingleLayerClass.class, "test", "SingleLayer");
    writer.registerSerializer(
        SingleLayerClass.class,
        new ObjectStreamSerializer(writer.getTypeResolver(), SingleLayerClass.class));
    MetaWriteContext metaWriteContext = new MetaWriteContext();
    writer.setMetaWriteContext(metaWriteContext);
    byte[] fullTypeDef = writer.serialize(new SingleLayerClass("first", 1));
    writer.setMetaWriteContext(metaWriteContext);
    byte[] typeDefReference = writer.serialize(new SingleLayerClass("second", 2));

    Fory reader =
        Fory.builder()
            .withXlang(false)
            .withCodegen(false)
            .withMetaShare(true)
            .withCompatible(false)
            .build();
    reader.register(SingleLayerClass.class, "test", "SingleLayer");
    reader.registerSerializer(
        SingleLayerClass.class,
        new ObjectStreamSerializer(reader.getTypeResolver(), SingleLayerClass.class));
    MetaReadContext metaReadContext = new MetaReadContext();
    reader.setMetaReadContext(metaReadContext);
    assertEquals(reader.deserialize(fullTypeDef), new SingleLayerClass("first", 1));
    reader.setMetaReadContext(metaReadContext);
    assertEquals(reader.deserialize(typeDefReference), new SingleLayerClass("second", 2));
  }

  @Test
  public void testObjectStreamRejectsParentRoot() {
    Fory writerFory =
        Fory.builder()
            .withXlang(false)
            .requireClassRegistration(false)
            .withRefTracking(true)
            .withCodegen(false)
            .withCompatible(false)
            .build();
    writerFory.registerSerializer(
        HierarchyParentPutFields.class,
        new ObjectStreamSerializer(writerFory.getTypeResolver(), HierarchyParentPutFields.class));

    Fory readerFory =
        Fory.builder()
            .withXlang(false)
            .withRefTracking(true)
            .withCodegen(false)
            .withCompatible(false)
            .build();
    readerFory.register(HierarchyChildDefault.class);
    readerFory.registerSerializer(
        HierarchyChildDefault.class,
        new ObjectStreamSerializer(readerFory.getTypeResolver(), HierarchyChildDefault.class));

    byte[] bytes = writerFory.serialize(new HierarchyParentPutFields("parent"));
    Assert.assertThrows(InsecureException.class, () -> readerFory.deserialize(bytes));
  }

  // ==================== Cross-Fory Instance Schema Tests ====================

  @Test(dataProvider = "compatibleModeProvider")
  public void testCrossForyInstanceSerialization(boolean compatible) {
    // Writer Fory instance
    Fory writerFory =
        Fory.builder()
            .withXlang(false)
            .requireClassRegistration(false)
            .withRefTracking(true)
            .withCompatible(compatible)
            .build();
    writerFory.registerSerializer(
        MixedSerializationClass.class,
        new ObjectStreamSerializer(writerFory.getTypeResolver(), MixedSerializationClass.class));

    // Reader Fory instance (separate instance)
    Fory readerFory =
        Fory.builder()
            .withXlang(false)
            .requireClassRegistration(false)
            .withRefTracking(true)
            .withCompatible(compatible)
            .build();
    readerFory.registerSerializer(
        MixedSerializationClass.class,
        new ObjectStreamSerializer(readerFory.getTypeResolver(), MixedSerializationClass.class));

    // Serialize with writer
    MixedSerializationClass obj = new MixedSerializationClass("crossTest", 99);
    byte[] bytes = writerFory.serialize(obj);

    // Deserialize with reader
    MixedSerializationClass result = (MixedSerializationClass) readerFory.deserialize(bytes);
    assertEquals(result.name, "crossTest");
    assertEquals(result.value, 99);
  }

  @Test(dataProvider = "compatibleModeProvider")
  public void testObjectStreamReadersReuseValidatedTypeDefCache(boolean compatible) {
    ForyBuilder builder =
        Fory.builder()
            .withXlang(false)
            .requireClassRegistration(false)
            .withRefTracking(true)
            .withCompatible(compatible)
            .withMetaShare(true);
    finishBuilder(builder);
    SharedRegistry sharedRegistry = new SharedRegistry();
    Fory writerFory =
        new Fory(builder, ObjectStreamSerializerTest.class.getClassLoader(), sharedRegistry);
    Fory readerFory1 =
        new Fory(builder, ObjectStreamSerializerTest.class.getClassLoader(), sharedRegistry);
    Fory readerFory2 =
        new Fory(builder, ObjectStreamSerializerTest.class.getClassLoader(), sharedRegistry);
    writerFory.registerSerializer(
        MixedSerializationClass.class,
        new ObjectStreamSerializer(writerFory.getTypeResolver(), MixedSerializationClass.class));
    readerFory1.registerSerializer(
        MixedSerializationClass.class,
        new ObjectStreamSerializer(readerFory1.getTypeResolver(), MixedSerializationClass.class));
    readerFory2.registerSerializer(
        MixedSerializationClass.class,
        new ObjectStreamSerializer(readerFory2.getTypeResolver(), MixedSerializationClass.class));

    writerFory.setMetaWriteContext(new MetaWriteContext());
    byte[] bytes = writerFory.serialize(new MixedSerializationClass("shared", 7));

    readerFory1.setMetaReadContext(new MetaReadContext());
    MixedSerializationClass result1 = (MixedSerializationClass) readerFory1.deserialize(bytes);
    readerFory2.setMetaReadContext(new MetaReadContext());
    MixedSerializationClass result2 = (MixedSerializationClass) readerFory2.deserialize(bytes);

    assertEquals(result1.name, "shared");
    assertEquals(result1.value, 7);
    assertEquals(result2.name, "shared");
    assertEquals(result2.value, 7);
  }

  @Test(dataProvider = "compatibleModeProvider")
  public void testObjectStreamUsesRegisteredLocalType(boolean compatible) {
    ForyBuilder builder =
        Fory.builder()
            .withXlang(false)
            .requireClassRegistration(false)
            .withRefTracking(true)
            .withCompatible(compatible)
            .withMetaShare(true);
    finishBuilder(builder);
    SharedRegistry sharedRegistry = new SharedRegistry();
    Fory writerFory =
        new Fory(builder, ObjectStreamSerializerTest.class.getClassLoader(), sharedRegistry);
    Fory readerFory =
        new Fory(builder, ObjectStreamSerializerTest.class.getClassLoader(), sharedRegistry);
    writerFory.registerSerializer(
        MixedSerializationClass.class,
        new ObjectStreamSerializer(writerFory.getTypeResolver(), MixedSerializationClass.class));
    readerFory.registerSerializer(
        MixedSerializationClass.class,
        new ObjectStreamSerializer(readerFory.getTypeResolver(), MixedSerializationClass.class));

    writerFory.setMetaWriteContext(new MetaWriteContext());
    byte[] bytes = writerFory.serialize(new MixedSerializationClass("blocked", 11));
    readerFory
        .getTypeResolver()
        .setTypeChecker(
            (resolver, className) -> !className.equals(MixedSerializationClass.class.getName()));
    readerFory.setMetaReadContext(new MetaReadContext());

    MixedSerializationClass result = (MixedSerializationClass) readerFory.deserialize(bytes);
    assertEquals(result.name, "blocked");
    assertEquals(result.value, 11);
  }

  // ==================== Default Value Tests ====================

  /** Class to test default values when fields are missing. */
  @EqualsAndHashCode
  public static class DefaultValueClass implements Serializable {
    private String stringField;
    private int intField;
    private boolean boolField;
    private double doubleField;
    private Object objectField;

    public DefaultValueClass() {}

    public DefaultValueClass(
        String stringField,
        int intField,
        boolean boolField,
        double doubleField,
        Object objectField) {
      this.stringField = stringField;
      this.intField = intField;
      this.boolField = boolField;
      this.doubleField = doubleField;
      this.objectField = objectField;
    }

    private void writeObject(ObjectOutputStream s) throws IOException {
      s.defaultWriteObject();
    }

    private void readObject(ObjectInputStream s) throws IOException, ClassNotFoundException {
      ObjectInputStream.GetField fields = s.readFields();
      stringField = (String) fields.get("stringField", "defaultString");
      intField = fields.get("intField", -1);
      boolField = fields.get("boolField", true);
      doubleField = fields.get("doubleField", 99.9);
      objectField = fields.get("objectField", "defaultObject");
    }
  }

  private static void finishBuilder(ForyBuilder builder) {
    try {
      Method finish = ForyBuilder.class.getDeclaredMethod("finish");
      finish.setAccessible(true);
      finish.invoke(builder);
    } catch (ReflectiveOperationException e) {
      throw new AssertionError(e);
    }
  }

  @Test(dataProvider = "compatibleModeProvider")
  public void testDefaultValues(boolean compatible) {
    Fory fory =
        Fory.builder()
            .withXlang(false)
            .requireClassRegistration(false)
            .withRefTracking(true)
            .withCompatible(compatible)
            .build();
    fory.registerSerializer(
        DefaultValueClass.class,
        new ObjectStreamSerializer(fory.getTypeResolver(), DefaultValueClass.class));

    DefaultValueClass obj = new DefaultValueClass("test", 42, false, 3.14, "objValue");
    MemoryBuffer buffer = MemoryBuffer.newHeapBuffer(256);
    fory.serialize(buffer, obj);

    buffer.readerIndex(0);
    DefaultValueClass result = (DefaultValueClass) fory.deserialize(buffer);
    assertEquals(result.stringField, "test");
    assertEquals(result.intField, 42);
    assertEquals(result.boolField, false);
    assertEquals(result.doubleField, 3.14, 0.001);
    assertEquals(result.objectField, "objValue");
  }

  // ==================== Nested Object Tests ====================

  /** Nested serializable class. */
  @EqualsAndHashCode
  public static class NestedClass implements Serializable {
    private String nestedValue;

    public NestedClass() {}

    public NestedClass(String nestedValue) {
      this.nestedValue = nestedValue;
    }

    private void writeObject(ObjectOutputStream s) throws IOException {
      s.defaultWriteObject();
    }

    private void readObject(ObjectInputStream s) throws IOException, ClassNotFoundException {
      s.defaultReadObject();
    }
  }

  /** Container class with nested objects. */
  @EqualsAndHashCode
  public static class ContainerClass implements Serializable {
    private String containerName;
    private NestedClass nested;
    private List<NestedClass> nestedList;

    public ContainerClass() {}

    public ContainerClass(String containerName, NestedClass nested, List<NestedClass> nestedList) {
      this.containerName = containerName;
      this.nested = nested;
      this.nestedList = nestedList;
    }

    private void writeObject(ObjectOutputStream s) throws IOException {
      s.defaultWriteObject();
    }

    private void readObject(ObjectInputStream s) throws IOException, ClassNotFoundException {
      s.defaultReadObject();
    }
  }

  @Test(dataProvider = "compatibleModeProvider")
  public void testNestedObjectSerialization(boolean compatible) {
    Fory fory =
        Fory.builder()
            .withXlang(false)
            .requireClassRegistration(false)
            .withRefTracking(true)
            .withCompatible(compatible)
            .build();
    fory.registerSerializer(
        NestedClass.class, new ObjectStreamSerializer(fory.getTypeResolver(), NestedClass.class));
    fory.registerSerializer(
        ContainerClass.class,
        new ObjectStreamSerializer(fory.getTypeResolver(), ContainerClass.class));

    NestedClass nested = new NestedClass("nestedValue");
    List<NestedClass> nestedList = new ArrayList<>();
    nestedList.add(new NestedClass("list1"));
    nestedList.add(new NestedClass("list2"));
    ContainerClass obj = new ContainerClass("container", nested, nestedList);

    MemoryBuffer buffer = MemoryBuffer.newHeapBuffer(512);
    fory.serialize(buffer, obj);

    buffer.readerIndex(0);
    ContainerClass result = (ContainerClass) fory.deserialize(buffer);
    assertEquals(result.containerName, "container");
    assertEquals(result.nested.nestedValue, "nestedValue");
    assertEquals(result.nestedList.size(), 2);
    assertEquals(result.nestedList.get(0).nestedValue, "list1");
    assertEquals(result.nestedList.get(1).nestedValue, "list2");
  }

  public static class AsyncTreeSetSubclass extends TreeSet<String> {
    public AsyncTreeSetSubclass() {}
  }

  public static class AsyncTreeMapSubclass extends TreeMap<String, String> {
    public AsyncTreeMapSubclass() {}
  }

  // ==================== Circular Reference in Custom Serialization ====================

  /** Class with potential circular reference. */
  public static class CircularRefClass implements Serializable {
    private String name;
    private CircularRefClass reference;

    public CircularRefClass() {}

    public CircularRefClass(String name) {
      this.name = name;
    }

    public void setReference(CircularRefClass reference) {
      this.reference = reference;
    }

    private void writeObject(ObjectOutputStream s) throws IOException {
      s.defaultWriteObject();
    }

    private void readObject(ObjectInputStream s) throws IOException, ClassNotFoundException {
      s.defaultReadObject();
    }
  }

  @Test(dataProvider = "compatibleModeProvider")
  public void testCircularReferenceInCustomSerialization(boolean compatible) {
    Fory fory =
        Fory.builder()
            .withXlang(false)
            .requireClassRegistration(false)
            .withRefTracking(true)
            .withCompatible(compatible)
            .build();
    fory.registerSerializer(
        CircularRefClass.class,
        new ObjectStreamSerializer(fory.getTypeResolver(), CircularRefClass.class));

    CircularRefClass obj1 = new CircularRefClass("obj1");
    CircularRefClass obj2 = new CircularRefClass("obj2");
    obj1.setReference(obj2);
    obj2.setReference(obj1); // Circular reference

    MemoryBuffer buffer = MemoryBuffer.newHeapBuffer(512);
    fory.serialize(buffer, obj1);

    buffer.readerIndex(0);
    CircularRefClass result = (CircularRefClass) fory.deserialize(buffer);
    assertEquals(result.name, "obj1");
    assertEquals(result.reference.name, "obj2");
    assertSame(result.reference.reference, result); // Verify circular reference preserved
  }

  // ==================== All Primitive Types Test ====================

  /** Class with all primitive types using putFields/getFields. */
  @EqualsAndHashCode
  public static class AllPrimitivesClass implements Serializable {
    private byte byteVal;
    private short shortVal;
    private int intVal;
    private long longVal;
    private float floatVal;
    private double doubleVal;
    private char charVal;
    private boolean boolVal;

    public AllPrimitivesClass() {}

    public AllPrimitivesClass(
        byte byteVal,
        short shortVal,
        int intVal,
        long longVal,
        float floatVal,
        double doubleVal,
        char charVal,
        boolean boolVal) {
      this.byteVal = byteVal;
      this.shortVal = shortVal;
      this.intVal = intVal;
      this.longVal = longVal;
      this.floatVal = floatVal;
      this.doubleVal = doubleVal;
      this.charVal = charVal;
      this.boolVal = boolVal;
    }

    private void writeObject(ObjectOutputStream s) throws IOException {
      ObjectOutputStream.PutField fields = s.putFields();
      fields.put("byteVal", byteVal);
      fields.put("shortVal", shortVal);
      fields.put("intVal", intVal);
      fields.put("longVal", longVal);
      fields.put("floatVal", floatVal);
      fields.put("doubleVal", doubleVal);
      fields.put("charVal", charVal);
      fields.put("boolVal", boolVal);
      s.writeFields();
    }

    private void readObject(ObjectInputStream s) throws IOException, ClassNotFoundException {
      ObjectInputStream.GetField fields = s.readFields();
      byteVal = fields.get("byteVal", (byte) 0);
      shortVal = fields.get("shortVal", (short) 0);
      intVal = fields.get("intVal", 0);
      longVal = fields.get("longVal", 0L);
      floatVal = fields.get("floatVal", 0.0f);
      doubleVal = fields.get("doubleVal", 0.0);
      charVal = fields.get("charVal", '\0');
      boolVal = fields.get("boolVal", false);
    }
  }

  @Test(dataProvider = "compatibleModeProvider")
  public void testAllPrimitiveTypes(boolean compatible) {
    Fory fory =
        Fory.builder()
            .withXlang(false)
            .requireClassRegistration(false)
            .withRefTracking(true)
            .withCompatible(compatible)
            .build();
    fory.registerSerializer(
        AllPrimitivesClass.class,
        new ObjectStreamSerializer(fory.getTypeResolver(), AllPrimitivesClass.class));

    AllPrimitivesClass obj =
        new AllPrimitivesClass((byte) 1, (short) 2, 3, 4L, 5.5f, 6.6, 'A', true);

    MemoryBuffer buffer = MemoryBuffer.newHeapBuffer(256);
    fory.serialize(buffer, obj);

    buffer.readerIndex(0);
    AllPrimitivesClass result = (AllPrimitivesClass) fory.deserialize(buffer);
    assertEquals(result.byteVal, (byte) 1);
    assertEquals(result.shortVal, (short) 2);
    assertEquals(result.intVal, 3);
    assertEquals(result.longVal, 4L);
    assertEquals(result.floatVal, 5.5f, 0.001f);
    assertEquals(result.doubleVal, 6.6, 0.001);
    assertEquals(result.charVal, 'A');
    assertEquals(result.boolVal, true);
  }
}
