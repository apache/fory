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

package org.apache.fory.xlang;

import com.google.common.collect.ImmutableMap;
import com.google.common.hash.Hashing;
import java.io.File;
import java.io.IOException;
import java.math.BigDecimal;
import java.math.BigInteger;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardOpenOption;
import java.time.Instant;
import java.time.LocalDate;
import java.util.*;
import java.util.function.BiConsumer;
import java.util.stream.Collectors;
import lombok.Data;
import org.apache.fory.Fory;
import org.apache.fory.ForyTestBase;
import org.apache.fory.annotation.ArrayType;
import org.apache.fory.annotation.ForyField;
import org.apache.fory.annotation.ForyStruct;
import org.apache.fory.annotation.ForyStruct.Evolution;
import org.apache.fory.annotation.Int32Type;
import org.apache.fory.annotation.Int64Type;
import org.apache.fory.annotation.Int8Type;
import org.apache.fory.annotation.Nullable;
import org.apache.fory.annotation.Ref;
import org.apache.fory.annotation.UInt16Type;
import org.apache.fory.annotation.UInt32Type;
import org.apache.fory.annotation.UInt64Type;
import org.apache.fory.annotation.UInt8Type;
import org.apache.fory.codegen.GeneratedClassNames;
import org.apache.fory.collection.BFloat16List;
import org.apache.fory.collection.Float16List;
import org.apache.fory.collection.Int32List;
import org.apache.fory.config.Int32Encoding;
import org.apache.fory.config.Int64Encoding;
import org.apache.fory.context.ReadContext;
import org.apache.fory.context.WriteContext;
import org.apache.fory.exception.DeserializationException;
import org.apache.fory.exception.InvalidDataException;
import org.apache.fory.memory.MemoryBuffer;
import org.apache.fory.memory.MemoryUtils;
import org.apache.fory.meta.FieldInfo;
import org.apache.fory.meta.FieldTypes;
import org.apache.fory.meta.MetaCompressor;
import org.apache.fory.meta.TypeDef;
import org.apache.fory.resolver.TypeInfo;
import org.apache.fory.resolver.TypeResolver;
import org.apache.fory.serializer.DeferedLazySerializer;
import org.apache.fory.serializer.Serializer;
import org.apache.fory.serializer.StaticGeneratedStructSerializer;
import org.apache.fory.test.TestUtils;
import org.apache.fory.type.BFloat16;
import org.apache.fory.type.Float16;
import org.apache.fory.type.Types;
import org.apache.fory.util.MurmurHash3;
import org.testng.Assert;
import org.testng.annotations.BeforeClass;
import org.testng.annotations.Test;

/**
 * Base class for cross-language (xlang) serialization tests.
 *
 * <p>This class provides common test infrastructure for testing Fory serialization compatibility
 * between Java and other languages (Python, Go, Rust, C++, JavaScript, etc.).
 *
 * <p>Subclasses must:
 *
 * <ul>
 *   <li>Implement {@link #ensurePeerReady()} to set up the peer language environment
 *   <li>Implement {@link #buildCommandContext(String, Path)} to build the command for executing
 *       peer tests
 *   <li>Override test methods with {@code @Test} annotation so they can be discovered when running
 *       {@code mvn test -Dtest=SubclassName}
 * </ul>
 *
 * @see PythonXlangTest
 * @see GoXlangTest
 * @see RustXlangTest
 * @see CPPXlangTest
 */
@Test(groups = "xlang")
public abstract class XlangTestBase extends ForyTestBase {

  /**
   * A no-op MetaCompressor that returns data unchanged. Used to disable meta compression for
   * cross-language tests since Rust doesn't support decompression yet.
   */
  static class NoOpMetaCompressor implements MetaCompressor {
    @Override
    public byte[] compress(byte[] data, int offset, int size) {
      // Return a larger array to ensure compression is never "better"
      // This effectively disables compression
      byte[] result = new byte[size + 1];
      System.arraycopy(data, offset, result, 0, size);
      return result;
    }

    @Override
    public byte[] decompress(byte[] data, int offset, int size, int maxOutputSize) {
      // Not needed since we never compress
      if (size > maxOutputSize) {
        throw new InvalidDataException("Metadata exceeds the maximum size.");
      }
      byte[] result = new byte[size];
      System.arraycopy(data, offset, result, 0, size);
      return result;
    }

    @Override
    public int hashCode() {
      return NoOpMetaCompressor.class.hashCode();
    }

    @Override
    public boolean equals(Object obj) {
      return obj instanceof NoOpMetaCompressor;
    }
  }

  protected static class CommandContext {
    private final List<String> command;
    private final Map<String, String> environment;
    private final File workDir;

    protected CommandContext(List<String> command, Map<String, String> environment, File workDir) {
      this.command = Collections.unmodifiableList(new ArrayList<>(command));
      this.environment =
          environment == null ? Collections.emptyMap() : Collections.unmodifiableMap(environment);
      this.workDir = workDir;
    }

    List<String> command() {
      return command;
    }

    Map<String, String> environment() {
      return environment;
    }

    File workDir() {
      return workDir;
    }
  }

  protected static class ExecutionContext {
    private final String caseName;
    private final Path dataFile;
    private final CommandContext commandContext;

    ExecutionContext(String caseName, Path dataFile, CommandContext commandContext) {
      this.caseName = caseName;
      this.dataFile = dataFile;
      this.commandContext = commandContext;
    }

    String caseName() {
      return caseName;
    }

    Path dataFile() {
      return dataFile;
    }

    CommandContext commandContext() {
      return commandContext;
    }
  }

  @BeforeClass
  public void ensurePeerReadyForTests() {
    ensurePeerReady();
  }

  protected static final String EVOLVING_OVERRIDE_NAMESPACE = "test";
  protected static final String EVOLVING_OVERRIDE_STRUCT_TYPE_NAME = "evolving_yes";
  protected static final String FIXED_OVERRIDE_STRUCT_TYPE_NAME = "evolving_off";

  @Data
  @ForyStruct(evolution = Evolution.ENABLED)
  protected static class EvolvingOverrideStruct {
    String f1;
  }

  @Data
  @ForyStruct(evolution = Evolution.DISABLED)
  protected static class FixedOverrideStruct {
    String f1;
  }

  protected abstract void ensurePeerReady();

  protected abstract CommandContext buildCommandContext(String caseName, Path dataFile)
      throws IOException;

  protected Map<String, String> envBuilder(Path dataFile) {
    Map<String, String> envMap = new HashMap<>();
    envMap.put("DATA_FILE", dataFile.toAbsolutePath().toString());
    String dumpCase = System.getenv("FORY_CPP_DUMP_CASE");
    if (dumpCase != null) {
      envMap.put("FORY_CPP_DUMP_CASE", dumpCase);
    }
    String dumpDir = System.getenv("FORY_CPP_DUMP_DIR");
    if (dumpDir != null) {
      envMap.put("FORY_CPP_DUMP_DIR", dumpDir);
    }
    Map<String, String> env = System.getenv();
    for (Map.Entry<String, String> entry : env.entrySet()) {
      if (entry.getKey().toLowerCase().contains("fory")) {
        envMap.put(entry.getKey(), entry.getValue());
      }
    }
    return envMap;
  }

  protected ExecutionContext prepareExecution(String caseName, byte[] payload) throws IOException {
    Path dataFile = createDataFile(caseName, payload);
    return new ExecutionContext(caseName, dataFile, buildCommandContext(caseName, dataFile));
  }

  private Path createDataFile(String caseName, byte[] payload) throws IOException {
    Path dataFile = Files.createTempFile(caseName, "data");
    writeData(dataFile, payload == null ? new byte[0] : payload);
    dataFile.toFile().deleteOnExit();
    return dataFile;
  }

  protected void writeData(Path dataFile, byte[] payload) throws IOException {
    Files.write(
        dataFile,
        payload == null ? new byte[0] : payload,
        StandardOpenOption.CREATE,
        StandardOpenOption.TRUNCATE_EXISTING,
        StandardOpenOption.WRITE);
  }

  protected byte[] readBytes(Path dataFile) throws IOException {
    return Files.readAllBytes(dataFile);
  }

  protected MemoryBuffer readBuffer(Path dataFile) throws IOException {
    return MemoryUtils.wrap(readBytes(dataFile));
  }

  protected void runPeer(ExecutionContext ctx) {
    runPeer(ctx, 60);
  }

  protected void runPeer(ExecutionContext ctx, int timeoutSeconds) {
    Assert.assertTrue(
        executeCommand(
            ctx.commandContext().command(),
            timeoutSeconds,
            ctx.commandContext().environment(),
            ctx.commandContext().workDir()),
        "Failed to execute peer test " + ctx.caseName());
  }

  protected static EvolvingOverrideStruct newEvolvingOverrideStruct() {
    EvolvingOverrideStruct value = new EvolvingOverrideStruct();
    value.setF1("payload");
    return value;
  }

  protected static FixedOverrideStruct newFixedOverrideStruct() {
    FixedOverrideStruct value = new FixedOverrideStruct();
    value.setF1("payload");
    return value;
  }

  protected static void registerStructEvolvingOverrideTypes(Fory fory) {
    fory.register(
        EvolvingOverrideStruct.class,
        EVOLVING_OVERRIDE_NAMESPACE,
        EVOLVING_OVERRIDE_STRUCT_TYPE_NAME);
    fory.register(
        FixedOverrideStruct.class, EVOLVING_OVERRIDE_NAMESPACE, FIXED_OVERRIDE_STRUCT_TYPE_NAME);
  }

  protected static void assertStructEvolvingOverride(Fory fory) {
    TypeInfo evolvingInfo = fory.getTypeResolver().getTypeInfo(EvolvingOverrideStruct.class, false);
    TypeInfo fixedInfo = fory.getTypeResolver().getTypeInfo(FixedOverrideStruct.class, false);
    Assert.assertNotNull(evolvingInfo);
    Assert.assertNotNull(fixedInfo);
    Assert.assertEquals(evolvingInfo.getTypeId(), Types.COMPATIBLE_STRUCT);
    Assert.assertEquals(fixedInfo.getTypeId(), Types.NAMED_STRUCT);
    if ("1".equals(System.getenv("FORY_STATIC_PROCESSOR_CI"))) {
      Serializer<?> fixedSerializer =
          fory.getTypeResolver().getSerializer(FixedOverrideStruct.class);
      if (fixedSerializer instanceof DeferedLazySerializer) {
        fixedSerializer = ((DeferedLazySerializer) fixedSerializer).resolveSerializer();
      }
      Assert.assertTrue(
          fixedSerializer instanceof StaticGeneratedStructSerializer,
          fixedSerializer.getClass().getName());
      Assert.assertEquals(
          fixedSerializer.getClass().getName(),
          GeneratedClassNames.withSuffix(FixedOverrideStruct.class.getName(), "_ForySerializer"));
    }

    EvolvingOverrideStruct evolving = newEvolvingOverrideStruct();
    FixedOverrideStruct fixed = newFixedOverrideStruct();
    byte[] evolvingBytes = fory.serialize(evolving);
    byte[] fixedBytes = fory.serialize(fixed);
    Assert.assertEquals(fory.deserialize(evolvingBytes), evolving);
    Assert.assertEquals(fory.deserialize(fixedBytes), fixed);
  }

  @Test(groups = "xlang")
  public void testBuffer() throws IOException {
    String caseName = "test_buffer";
    MemoryBuffer buffer = MemoryUtils.buffer(32);
    buffer.writeBoolean(true);
    buffer.writeByte(Byte.MAX_VALUE);
    buffer.writeInt16(Short.MAX_VALUE);
    buffer.writeInt32(Integer.MAX_VALUE);
    buffer.writeInt64(Long.MAX_VALUE);
    buffer.writeFloat32(-1.1f);
    buffer.writeFloat64(-1.1);
    buffer.writeVarUInt32(100);
    byte[] bytes = {'a', 'b'};
    buffer.writeInt32(bytes.length);
    buffer.writeBytes(bytes);

    ExecutionContext ctx = prepareExecution(caseName, buffer.getBytes(0, buffer.writerIndex()));
    runPeer(ctx);

    buffer = readBuffer(ctx.dataFile());
    Assert.assertTrue(buffer.readBoolean());
    Assert.assertEquals(buffer.readByte(), Byte.MAX_VALUE);
    Assert.assertEquals(buffer.readInt16(), Short.MAX_VALUE);
    Assert.assertEquals(buffer.readInt32(), Integer.MAX_VALUE);
    Assert.assertEquals(buffer.readInt64(), Long.MAX_VALUE);
    Assert.assertEquals(buffer.readFloat32(), -1.1f, 0.0001);
    Assert.assertEquals(buffer.readFloat64(), -1.1, 0.0001);
    Assert.assertEquals(buffer.readVarUInt32(), 100);
    Assert.assertTrue(Arrays.equals(buffer.readBytes(buffer.readInt32()), bytes));
  }

  @Test(groups = "xlang")
  public void testBufferVar() throws IOException {
    String caseName = "test_buffer_var";
    MemoryBuffer buffer = MemoryUtils.buffer(256);
    int[] varInt32Values = {
      Integer.MIN_VALUE,
      Integer.MIN_VALUE + 1,
      -1000000,
      -1000,
      -128,
      -1,
      0,
      1,
      127,
      128,
      16383,
      16384,
      2097151,
      2097152,
      268435455,
      268435456,
      Integer.MAX_VALUE - 1,
      Integer.MAX_VALUE
    };
    for (int value : varInt32Values) {
      buffer.writeVarInt32(value);
    }

    int[] varUInt32Values = {
      0,
      1,
      127,
      128,
      16383,
      16384,
      2097151,
      2097152,
      268435455,
      268435456,
      Integer.MAX_VALUE - 1,
      Integer.MAX_VALUE
    };
    for (int value : varUInt32Values) {
      buffer.writeVarUInt32(value);
    }

    long[] varUInt64Values = {
      0L,
      1L,
      127L,
      128L,
      16383L,
      16384L,
      2097151L,
      2097152L,
      268435455L,
      268435456L,
      34359738367L,
      34359738368L,
      4398046511103L,
      4398046511104L,
      562949953421311L,
      562949953421312L,
      72057594037927935L,
      72057594037927936L,
      Long.MAX_VALUE,
    };
    for (long value : varUInt64Values) {
      buffer.writeVarUInt64(value);
    }

    long[] varInt64Values = {
      Long.MIN_VALUE,
      Long.MIN_VALUE + 1,
      -1000000000000L,
      -1000000L,
      -1000L,
      -128L,
      -1L,
      0L,
      1L,
      127L,
      1000L,
      1000000L,
      1000000000000L,
      Long.MAX_VALUE - 1,
      Long.MAX_VALUE
    };
    for (long value : varInt64Values) {
      buffer.writeVarInt64(value);
    }

    ExecutionContext ctx = prepareExecution(caseName, buffer.getBytes(0, buffer.writerIndex()));
    runPeer(ctx);

    buffer = readBuffer(ctx.dataFile());
    for (int expected : varInt32Values) {
      int actual = buffer.readVarInt32();
      Assert.assertEquals(actual, expected);
    }
    for (int expected : varUInt32Values) {
      int actual = buffer.readVarUInt32();
      Assert.assertEquals(actual, expected);
    }
    for (long expected : varUInt64Values) {
      long actual = buffer.readVarUInt64();
      Assert.assertEquals(actual, expected);
    }
    for (long expected : varInt64Values) {
      long actual = buffer.readVarInt64();
      Assert.assertEquals(actual, expected);
    }
  }

  @Test(groups = "xlang")
  public void testMurmurHash3() throws IOException {
    String caseName = "test_murmurhash3";
    MemoryBuffer buffer = MemoryUtils.buffer(32);
    byte[] hash1 = Hashing.murmur3_128(47).hashBytes(new byte[] {1, 2, 8}).asBytes();
    buffer.writeBytes(hash1);
    byte[] hash2 =
        Hashing.murmur3_128(47)
            .hashBytes("01234567890123456789".getBytes(StandardCharsets.UTF_8))
            .asBytes();
    buffer.writeBytes(hash2);

    ExecutionContext ctx = prepareExecution(caseName, buffer.getBytes(0, buffer.writerIndex()));
    runPeer(ctx);

    long[] longs = MurmurHash3.murmurhash3_x64_128(new byte[] {1, 2, 8}, 0, 3, 47);
    buffer.writerIndex(0);
    buffer.writeInt64(longs[0]);
    buffer.writeInt64(longs[1]);
    writeData(ctx.dataFile(), buffer.getBytes(0, buffer.writerIndex()));
    runPeer(ctx);
  }

  private void _testStringSerializer(Fory fory, String caseName) throws IOException {
    MemoryBuffer buffer = MemoryUtils.buffer(256);
    String[] testStrings =
        new String[] {
          // Latin1
          "ab",
          "Rust123",
          "Çüéâäàåçêëèïî",
          // UTF16
          "こんにちは",
          "Привет",
          "𝄞🎵🎶",
          // UTF8
          "Hello, 世界",
        };
    for (String s : testStrings) {
      fory.serialize(buffer, s);
    }
    ExecutionContext ctx = prepareExecution(caseName, buffer.getBytes(0, buffer.writerIndex()));
    runPeer(ctx);
    buffer = readBuffer(ctx.dataFile());
    for (String expected : testStrings) {
      String actual = (String) fory.deserialize(buffer);
      Assert.assertEquals(actual, expected);
    }
  }

  @Test(groups = "xlang")
  public void testStringSerializer() throws Exception {
    String caseName = "test_string_serializer";
    Fory fory = Fory.builder().withXlang(true).withCompatible(true).withCodegen(false).build();
    _testStringSerializer(fory, caseName);
    Fory foryCompress =
        Fory.builder()
            .withXlang(true)
            .withCompatible(true)
            .withCodegen(false)
            .withStringCompressed(true)
            .withWriteNumUtf16BytesForUtf8Encoding(false)
            .build();
    _testStringSerializer(foryCompress, caseName);
  }

  enum Color {
    Green,
    Red,
    Blue,
    White,
  }

  @Test(groups = "xlang")
  public void testCrossLanguageSerializer() throws Exception {
    String caseName = "test_cross_language_serializer";
    List<String> strList = Arrays.asList("hello", "world");
    Set<String> strSet = new HashSet<>(strList);
    Map<String, String> strMap = new HashMap<>();
    strMap.put("hello", "world");
    strMap.put("foo", "bar");
    Color color = Color.White;

    Fory fory = Fory.builder().withXlang(true).withCompatible(true).withCodegen(false).build();
    fory.register(Color.class, 101);
    MemoryBuffer buffer = MemoryUtils.buffer(64);
    fory.serialize(buffer, true);
    fory.serialize(buffer, false);
    fory.serialize(buffer, -1);
    fory.serialize(buffer, Byte.MAX_VALUE);
    fory.serialize(buffer, Byte.MIN_VALUE);
    fory.serialize(buffer, Short.MAX_VALUE);
    fory.serialize(buffer, Short.MIN_VALUE);
    fory.serialize(buffer, Integer.MAX_VALUE);
    fory.serialize(buffer, Integer.MIN_VALUE);
    fory.serialize(buffer, Long.MAX_VALUE);
    fory.serialize(buffer, Long.MIN_VALUE);
    fory.serialize(buffer, -1.f);
    fory.serialize(buffer, -1.d);
    fory.serialize(buffer, "str");
    LocalDate day = LocalDate.of(2021, 11, 23);
    fory.serialize(buffer, day);
    Instant instant = Instant.ofEpochSecond(100);
    // A Date must use the same timestamp body that peers and dynamic Java reads map to Instant.
    fory.serialize(buffer, Date.from(instant));
    fory.serialize(buffer, new boolean[] {true, false});
    fory.serialize(buffer, new byte[] {1, Byte.MAX_VALUE});
    fory.serialize(buffer, new short[] {1, Short.MAX_VALUE});
    fory.serialize(buffer, new int[] {1, Integer.MAX_VALUE});
    fory.serialize(buffer, new long[] {1, Long.MAX_VALUE});
    fory.serialize(buffer, new float[] {1.f, 2.f});
    fory.serialize(buffer, new double[] {1.0, 2.0});
    fory.serialize(buffer, strList);
    fory.serialize(buffer, strSet);
    fory.serialize(buffer, strMap);
    fory.serialize(buffer, color);

    BiConsumer<MemoryBuffer, Boolean> function =
        (MemoryBuffer buf, Boolean useToString) -> {
          assertStringEquals(fory.deserialize(buf), true, useToString);
          assertStringEquals(fory.deserialize(buf), false, useToString);
          assertStringEquals(fory.deserialize(buf), -1, useToString);
          assertStringEquals(fory.deserialize(buf), Byte.MAX_VALUE, useToString);
          assertStringEquals(fory.deserialize(buf), Byte.MIN_VALUE, useToString);
          assertStringEquals(fory.deserialize(buf), Short.MAX_VALUE, useToString);
          assertStringEquals(fory.deserialize(buf), Short.MIN_VALUE, useToString);
          assertStringEquals(fory.deserialize(buf), Integer.MAX_VALUE, useToString);
          assertStringEquals(fory.deserialize(buf), Integer.MIN_VALUE, useToString);
          assertStringEquals(fory.deserialize(buf), Long.MAX_VALUE, useToString);
          assertStringEquals(fory.deserialize(buf), Long.MIN_VALUE, useToString);
          assertStringEquals(fory.deserialize(buf), -1.f, useToString);
          assertStringEquals(fory.deserialize(buf), -1.d, useToString);
          assertStringEquals(fory.deserialize(buf), "str", useToString);
          assertStringEquals(fory.deserialize(buf), day, useToString);
          assertStringEquals(fory.deserialize(buf), instant, useToString);
          assertStringEquals(fory.deserialize(buf), new boolean[] {true, false}, false);
          assertStringEquals(fory.deserialize(buf), new byte[] {1, Byte.MAX_VALUE}, false);
          assertStringEquals(fory.deserialize(buf), new short[] {1, Short.MAX_VALUE}, false);
          assertStringEquals(fory.deserialize(buf), new int[] {1, Integer.MAX_VALUE}, false);
          assertStringEquals(fory.deserialize(buf), new long[] {1, Long.MAX_VALUE}, false);
          assertStringEquals(fory.deserialize(buf), new float[] {1.f, 2.f}, false);
          assertStringEquals(fory.deserialize(buf), new double[] {1.0, 2.0}, false);
          assertStringEquals(fory.deserialize(buf), strList, useToString);
          assertStringEquals(fory.deserialize(buf), strSet, useToString);
          assertStringEquals(fory.deserialize(buf), strMap, useToString);
          assertStringEquals(fory.deserialize(buf), color, useToString);
        };
    function.accept(buffer, false);
    ExecutionContext ctx = prepareExecution(caseName, buffer.getBytes(0, buffer.writerIndex()));
    runPeer(ctx);
    MemoryBuffer buffer2 = readBuffer(ctx.dataFile());
    function.accept(buffer2, true);
  }

  @Data
  @ForyStruct
  static class Item {
    String name;
  }

  @Data
  @ForyStruct
  static class SimpleStruct {
    HashMap<Integer, Double> f1;

    @ForyField(id = 15)
    int f2;

    Item f3;
    String f4;
    Color f5;
    List<String> f6;

    @ForyField(id = 65551)
    int f7;

    int f8; // Changed from Integer to int to match Rust

    @ForyField(id = 536870911)
    int last; // Changed from Integer to int to match Rust
  }

  @Data
  @ForyStruct
  static class ExactFieldTags {
    @ForyField(id = 15)
    int first;

    @ForyField(id = 65551)
    int second;

    @ForyField(id = 536870911)
    int last;
  }

  @Test(
      groups = {"xlang", "field-tag"},
      dataProvider = "enableCodegenParallel")
  public void testExactFieldTags(boolean enableCodegen) throws IOException {
    Fory fory =
        Fory.builder().withXlang(true).withCompatible(false).withCodegen(enableCodegen).build();
    fory.register(ExactFieldTags.class, 104);
    ExactFieldTags value = new ExactFieldTags();
    value.first = 39;
    value.second = 40;
    value.last = 41;
    serDeCheck(fory, value);

    MemoryBuffer buffer = MemoryUtils.buffer(64);
    fory.serialize(buffer, value);
    ExecutionContext ctx =
        prepareExecution("test_exact_field_tags", buffer.getBytes(0, buffer.writerIndex()));
    runPeer(ctx);
    Assert.assertEquals(fory.deserialize(readBuffer(ctx.dataFile())), value);
  }

  @Test(groups = "xlang", dataProvider = "enableCodegenParallel")
  public void testSimpleStruct(boolean enableCodegen) throws java.io.IOException {
    String caseName = "test_simple_struct";
    Fory fory =
        Fory.builder().withXlang(true).withCompatible(true).withCodegen(enableCodegen).build();
    fory.register(Color.class, 101);
    fory.register(Item.class, 102);
    fory.register(SimpleStruct.class, 103);

    Item item = new Item();
    item.name = "item";
    HashMap<Integer, Double> f1 = new HashMap<>();
    f1.put(1, 1.0);
    f1.put(2, 2.0);
    SimpleStruct obj = new SimpleStruct();
    obj.f1 = f1;
    obj.f2 = 39;
    obj.f3 = item;
    obj.f4 = "f4";
    obj.f5 = Color.White;
    obj.f6 = Collections.singletonList("f6");
    obj.f7 = 40;
    obj.f8 = 41;
    obj.last = 42;

    serDeCheck(fory, obj);

    MemoryBuffer buffer = MemoryUtils.buffer(64);
    fory.serialize(buffer, obj);

    ExecutionContext ctx = prepareExecution(caseName, buffer.getBytes(0, buffer.writerIndex()));
    runPeer(ctx);
    MemoryBuffer buffer2 = readBuffer(ctx.dataFile());
    Assert.assertEquals(fory.deserialize(buffer2), obj);
  }

  @Test(groups = "xlang", dataProvider = "enableCodegenParallel")
  public void testSimpleNamedStruct(boolean enableCodegen) throws java.io.IOException {
    String caseName = "test_named_simple_struct";
    Fory fory =
        Fory.builder().withXlang(true).withCompatible(true).withCodegen(enableCodegen).build();
    fory.register(Color.class, "demo", "color");
    fory.register(Item.class, "demo", "item");
    fory.register(SimpleStruct.class, "demo", "simple_struct");

    Item item = new Item();
    item.name = "item";
    HashMap<Integer, Double> f1 = new HashMap<>();
    f1.put(1, 1.0);
    f1.put(2, 2.0);
    SimpleStruct obj = new SimpleStruct();
    obj.f1 = f1;
    obj.f2 = 39;
    obj.f3 = item;
    obj.f4 = "f4";
    obj.f5 = Color.White;
    obj.f6 = Collections.singletonList("f6");
    obj.f7 = 40;
    obj.f8 = 41;
    obj.last = 42;

    serDeCheck(fory, obj);
    MemoryBuffer buffer = MemoryUtils.buffer(64);
    fory.serialize(buffer, obj);

    ExecutionContext ctx = prepareExecution(caseName, buffer.getBytes(0, buffer.writerIndex()));
    runPeer(ctx);
    MemoryBuffer buffer2 = readBuffer(ctx.dataFile());
    Assert.assertEquals(fory.deserialize(buffer2), obj);
  }

  @Test(groups = "xlang", dataProvider = "enableCodegenParallel")
  public void testUnregisteredSimpleStruct(boolean enableCodegen) throws java.io.IOException {
    String caseName = "test_unregistered_simple_struct";
    Fory fory =
        Fory.builder().withXlang(true).withCompatible(true).withCodegen(enableCodegen).build();

    Item item = new Item();
    item.name = "item";
    HashMap<Integer, Double> f1 = new HashMap<>();
    f1.put(1, 1.0);
    f1.put(2, 2.0);
    SimpleStruct obj = new SimpleStruct();
    obj.f1 = f1;
    obj.f2 = 39;
    obj.f3 = item;
    obj.f4 = "f4";
    obj.f5 = Color.White;
    obj.f6 = Collections.singletonList("f6");
    obj.f7 = 40;
    obj.f8 = 41;
    obj.last = 42;

    MemoryBuffer buffer = MemoryUtils.buffer(64);
    fory.serialize(buffer, obj);
    byte[] bytes = buffer.getBytes(0, buffer.writerIndex());
    Assert.assertEquals(bytes[0], (byte) 0x41);
    Assert.assertEquals(fory.deserialize(bytes, SimpleStruct.class), obj);

    ExecutionContext ctx = prepareExecution(caseName, bytes);
    runPeer(ctx);
    MemoryBuffer buffer2 = readBuffer(ctx.dataFile());
    Assert.assertEquals(fory.deserialize(buffer2, SimpleStruct.class), obj);
  }

  @Test(groups = "xlang", dataProvider = "enableCodegenParallel")
  public void testAsymmetricSimpleStruct(boolean enableCodegen) throws java.io.IOException {
    String caseName = "test_asymmetric_simple_struct";
    Fory fory =
        Fory.builder().withXlang(true).withCompatible(true).withCodegen(enableCodegen).build();
    fory.register(Color.class, 101);
    fory.register(Item.class, 102);
    fory.register(SimpleStruct.class, 103);

    Item item = new Item();
    item.name = "item";
    HashMap<Integer, Double> f1 = new HashMap<>();
    f1.put(1, 1.0);
    f1.put(2, 2.0);
    SimpleStruct obj = new SimpleStruct();
    obj.f1 = f1;
    obj.f2 = 39;
    obj.f3 = item;
    obj.f4 = "f4";
    obj.f5 = Color.White;
    obj.f6 = Collections.singletonList("f6");
    obj.f7 = 40;
    obj.f8 = 41;
    obj.last = 42;

    MemoryBuffer buffer = MemoryUtils.buffer(64);
    fory.serialize(buffer, obj);
    byte[] bytes = buffer.getBytes(0, buffer.writerIndex());
    Assert.assertEquals(bytes[0], (byte) 0x41);

    ExecutionContext ctx = prepareExecution(caseName, bytes);
    runPeer(ctx);
    MemoryBuffer buffer2 = readBuffer(ctx.dataFile());
    Assert.assertEquals(fory.deserialize(buffer2, SimpleStruct.class), obj);
  }

  @Test(groups = "xlang", dataProvider = "enableCodegenParallel")
  public void testStructEvolvingOverride(boolean enableCodegen) throws java.io.IOException {
    String caseName = "test_struct_evolving_override";
    Fory fory =
        Fory.builder().withXlang(true).withCompatible(true).withCodegen(enableCodegen).build();
    registerStructEvolvingOverrideTypes(fory);
    assertStructEvolvingOverride(fory);

    EvolvingOverrideStruct evolving = newEvolvingOverrideStruct();
    FixedOverrideStruct fixed = newFixedOverrideStruct();
    MemoryBuffer buffer = MemoryUtils.buffer(64);
    fory.serialize(buffer, evolving);
    fory.serialize(buffer, fixed);

    ExecutionContext ctx = prepareExecution(caseName, buffer.getBytes(0, buffer.writerIndex()));
    runPeer(ctx);
    MemoryBuffer buffer2 = readBuffer(ctx.dataFile());
    Assert.assertEquals(fory.deserialize(buffer2), evolving);
    Assert.assertEquals(fory.deserialize(buffer2), fixed);
    Assert.assertEquals(buffer2.remaining(), 0);
  }

  @Test(groups = "xlang", dataProvider = "enableCodegenParallel")
  public void testList(boolean enableCodegen) throws java.io.IOException {
    String caseName = "test_list";
    Fory fory =
        Fory.builder().withXlang(true).withCompatible(true).withCodegen(enableCodegen).build();
    fory.register(Item.class, 102);
    MemoryBuffer buffer = MemoryUtils.buffer(64);
    List<String> strList = Arrays.asList("a", "b");
    List<String> strList2 = Arrays.asList(null, "b");
    Item item = new Item();
    item.name = "a";
    Item item2 = new Item();
    item2.name = "b";
    Item item3 = new Item();
    item3.name = "c";
    List<Item> itemList = Arrays.asList(item, item2);
    List<Item> itemList2 = Arrays.asList(null, item3);
    fory.serialize(buffer, strList);
    fory.serialize(buffer, strList2);
    fory.serialize(buffer, itemList);
    fory.serialize(buffer, itemList2);

    serDeCheck(fory, strList);
    serDeCheck(fory, strList2);
    serDeCheck(fory, itemList);
    serDeCheck(fory, itemList2);

    ExecutionContext ctx = prepareExecution(caseName, buffer.getBytes(0, buffer.writerIndex()));
    runPeer(ctx);
    MemoryBuffer buffer2 = readBuffer(ctx.dataFile());
    Assert.assertEquals(fory.deserialize(buffer2), strList);
    assertEqualsNullTolerant(fory.deserialize(buffer2), strList2);
    Assert.assertEquals(fory.deserialize(buffer2), itemList);
    assertEqualsNullTolerant(fory.deserialize(buffer2), itemList2);
  }

  @Test(groups = "xlang", dataProvider = "enableCodegenParallel")
  public void testMap(boolean enableCodegen) throws java.io.IOException {
    String caseName = "test_map";
    Fory fory =
        Fory.builder().withXlang(true).withCompatible(true).withCodegen(enableCodegen).build();
    fory.register(Item.class, 102);
    MemoryBuffer buffer = MemoryUtils.buffer(64);
    Map<String, String> strMap = new HashMap<>();
    strMap.put("k1", "v1");
    strMap.put(null, "v2");
    strMap.put("k3", null);
    strMap.put("k4", "v4");
    Item item = new Item();
    item.name = "item1";
    Item item2 = new Item();
    item2.name = "item2";
    Item item3 = new Item();
    item3.name = "item3";
    Map<String, Item> itemMap = new HashMap<>();
    itemMap.put("k1", item);
    itemMap.put(null, item2);
    itemMap.put("k3", null);
    itemMap.put("k4", item3);

    serDeCheck(fory, strMap);
    serDeCheck(fory, itemMap);

    fory.serialize(buffer, strMap);
    fory.serialize(buffer, itemMap);
    ExecutionContext ctx = prepareExecution(caseName, buffer.getBytes(0, buffer.writerIndex()));
    runPeer(ctx);
    MemoryBuffer buffer2 = readBuffer(ctx.dataFile());
    assertEqualsNullTolerant(fory.deserialize(buffer2), strMap);
    assertEqualsNullTolerant(fory.deserialize(buffer2), itemMap);
  }

  @ForyStruct
  static class Item1 {
    int f1;
    int f2;
    Integer f3;
    Integer f4;
    Integer f5;
    Integer f6;
  }

  protected static List<BigDecimal> decimalValues() {
    return Arrays.asList(
        BigDecimal.ZERO,
        new BigDecimal(BigInteger.ZERO, 3),
        BigDecimal.ONE,
        BigDecimal.ONE.negate(),
        BigDecimal.valueOf(12345, 2),
        new BigDecimal(BigInteger.valueOf(Long.MAX_VALUE), 0),
        new BigDecimal(BigInteger.valueOf(Long.MIN_VALUE), 0),
        new BigDecimal(BigInteger.valueOf(4611686018427387903L), 0),
        new BigDecimal(BigInteger.valueOf(-4611686018427387904L), 0),
        new BigDecimal(BigInteger.valueOf(Long.MAX_VALUE).add(BigInteger.ONE), 0),
        new BigDecimal(BigInteger.valueOf(Long.MIN_VALUE).subtract(BigInteger.ONE), 0),
        new BigDecimal(new BigInteger("123456789012345678901234567890123456789"), 37),
        new BigDecimal(new BigInteger("-123456789012345678901234567890123456789"), -17));
  }

  @Test(groups = "xlang", dataProvider = "enableCodegenParallel")
  public void testInteger(boolean enableCodegen) throws java.io.IOException {
    String caseName = "test_integer";
    Fory fory =
        Fory.builder().withXlang(true).withCompatible(true).withCodegen(enableCodegen).build();
    fory.register(Item1.class, 101);
    Item1 item1 = new Item1();
    int f1 = 1;
    int f2 = 2;
    Integer f3 = 3;
    Integer f4 = 4;
    // Use 0 instead of null for xlang mode with non-nullable default
    // Go uses int (not *int), so null is not allowed
    Integer f5 = 0;
    Integer f6 = 0;
    item1.f1 = f1;
    item1.f2 = f2;
    item1.f3 = f3;
    item1.f4 = f4;
    item1.f5 = f5;
    item1.f6 = f6;
    MemoryBuffer buffer = MemoryBuffer.newHeapBuffer(32);
    fory.serialize(buffer, item1);
    fory.serialize(buffer, f1);
    fory.serialize(buffer, f2);
    fory.serialize(buffer, f3);
    fory.serialize(buffer, f4);
    fory.serialize(buffer, f5);
    fory.serialize(buffer, f6);

    ExecutionContext ctx = prepareExecution(caseName, buffer.getBytes(0, buffer.writerIndex()));
    runPeer(ctx);

    MemoryBuffer buffer2 = readBuffer(ctx.dataFile());
    Item1 newItem1 = (Item1) fory.deserialize(buffer2);
    Assert.assertEquals(newItem1.f1, 1);
    Assert.assertEquals(newItem1.f2, 2);
    Assert.assertEquals(newItem1.f3, 3);
    Assert.assertEquals(newItem1.f4, 4);
    // With non-nullable (xlang default), 0 should round-trip correctly
    Assert.assertEquals(newItem1.f5, (Integer) 0);
    Assert.assertEquals(newItem1.f6, (Integer) 0);
    Assert.assertEquals(fory.deserialize(buffer2), 1);
    Assert.assertEquals(fory.deserialize(buffer2), 2);
    Assert.assertEquals(fory.deserialize(buffer2), 3);
    Assert.assertEquals(fory.deserialize(buffer2), 4);
    Assert.assertEquals(fory.deserialize(buffer2), 0);
    Assert.assertEquals(fory.deserialize(buffer2), 0);
  }

  @Test(groups = "xlang", dataProvider = "enableCodegenParallel")
  public void testDecimal(boolean enableCodegen) throws java.io.IOException {
    String caseName = "test_decimal";
    Fory fory =
        Fory.builder().withXlang(true).withCompatible(true).withCodegen(enableCodegen).build();
    List<BigDecimal> values = decimalValues();
    MemoryBuffer buffer = MemoryUtils.buffer(64);
    for (BigDecimal value : values) {
      fory.serialize(buffer, value);
    }
    ExecutionContext ctx = prepareExecution(caseName, buffer.getBytes(0, buffer.writerIndex()));
    runPeer(ctx);
    MemoryBuffer result = readBuffer(ctx.dataFile());
    for (BigDecimal value : values) {
      Assert.assertEquals(fory.deserialize(result), value);
    }
  }

  @Test(groups = "xlang", dataProvider = "enableCodegenParallel")
  public void testItem(boolean enableCodegen) throws java.io.IOException {
    String caseName = "test_item";
    Fory fory =
        Fory.builder().withXlang(true).withCompatible(true).withCodegen(enableCodegen).build();
    fory.register(Item.class, 102);

    Item item1 = new Item();
    item1.name = "test_item_1";
    Item item2 = new Item();
    item2.name = "test_item_2";
    Item item3 = new Item();
    // Use empty string instead of null - xlang mode uses non-nullable by default
    // Go strings are always non-nil (empty string for "no value")
    item3.name = "";

    serDeCheck(fory, item1);
    serDeCheck(fory, item2);
    serDeCheck(fory, item3);

    MemoryBuffer buffer = MemoryUtils.buffer(64);
    fory.serialize(buffer, item1);
    fory.serialize(buffer, item2);
    fory.serialize(buffer, item3);

    ExecutionContext ctx = prepareExecution(caseName, buffer.getBytes(0, buffer.writerIndex()));
    runPeer(ctx);

    MemoryBuffer buffer2 = readBuffer(ctx.dataFile());
    Item readItem1 = (Item) fory.deserialize(buffer2);
    Assert.assertEquals(readItem1.name, "test_item_1");
    Item readItem2 = (Item) fory.deserialize(buffer2);
    Assert.assertEquals(readItem2.name, "test_item_2");
    Item readItem3 = (Item) fory.deserialize(buffer2);
    // With non-nullable (xlang default), empty string should round-trip correctly
    Assert.assertEquals(readItem3.name, "");
  }

  @Test(groups = "xlang", dataProvider = "enableCodegenParallel")
  public void testColor(boolean enableCodegen) throws java.io.IOException {
    String caseName = "test_color";
    Fory fory =
        Fory.builder().withXlang(true).withCompatible(true).withCodegen(enableCodegen).build();
    fory.register(Color.class, 101);

    MemoryBuffer buffer = MemoryUtils.buffer(32);
    fory.serialize(buffer, Color.Green);
    fory.serialize(buffer, Color.Red);
    fory.serialize(buffer, Color.Blue);
    fory.serialize(buffer, Color.White);

    ExecutionContext ctx = prepareExecution(caseName, buffer.getBytes(0, buffer.writerIndex()));
    runPeer(ctx);

    MemoryBuffer buffer2 = readBuffer(ctx.dataFile());
    Assert.assertEquals(fory.deserialize(buffer2), Color.Green);
    Assert.assertEquals(fory.deserialize(buffer2), Color.Red);
    Assert.assertEquals(fory.deserialize(buffer2), Color.Blue);
    Assert.assertEquals(fory.deserialize(buffer2), Color.White);
  }

  // Union xlang test - Java Union2 <-> statically typed union field peers
  //
  // Union fields in xlang mode follow a special format:
  // - Peers write: ref_flag + union_data (no type_id, since Union fields skip type info)
  // - Java reads: null_flag + union_data (directly calls UnionSerializer.read())
  // - Java Union2 exposes zero-based API indexes, which are valid wire case ids
  //
  // AbstractObjectSerializer.readFinalObjectFieldValue and readOtherFieldValue
  // have special handling for Union types to skip reading type_id.
  @Data
  @ForyStruct
  static class StructWithUnion2 {
    org.apache.fory.type.union.Union2<String, Long> union;
  }

  @Test(groups = "xlang", dataProvider = "enableCodegenParallel")
  public void testUnionXlang(boolean enableCodegen) throws java.io.IOException {
    String caseName = "test_union_xlang";
    Fory fory =
        Fory.builder().withXlang(true).withCompatible(true).withCodegen(enableCodegen).build();
    fory.register(StructWithUnion2.class, 301);

    // Create Union with String value (API index 0, wire case id 0)
    StructWithUnion2 struct1 = new StructWithUnion2();
    struct1.union = org.apache.fory.type.union.Union2.ofT1("hello");

    // Create Union with Long value (API index 1, wire case id 1)
    StructWithUnion2 struct2 = new StructWithUnion2();
    struct2.union = org.apache.fory.type.union.Union2.ofT2(42L);

    MemoryBuffer buffer = MemoryUtils.buffer(64);
    fory.serialize(buffer, struct1);
    fory.serialize(buffer, struct2);

    ExecutionContext ctx = prepareExecution(caseName, buffer.getBytes(0, buffer.writerIndex()));
    runPeer(ctx);

    MemoryBuffer buffer2 = readBuffer(ctx.dataFile());
    StructWithUnion2 readStruct1 = (StructWithUnion2) fory.deserialize(buffer2);
    Assert.assertEquals(readStruct1.union.getValue(), "hello");
    Assert.assertEquals(readStruct1.union.getIndex(), 0);

    StructWithUnion2 readStruct2 = (StructWithUnion2) fory.deserialize(buffer2);
    Assert.assertEquals(readStruct2.union.getValue(), 42L);
    Assert.assertEquals(readStruct2.union.getIndex(), 1);
  }

  @Data
  @ForyStruct
  static class StructWithList {
    List<String> items;
  }

  @Test(groups = "xlang", dataProvider = "enableCodegenParallel")
  public void testStructWithList(boolean enableCodegen) throws java.io.IOException {
    String caseName = "test_struct_with_list";
    Fory fory =
        Fory.builder().withXlang(true).withCompatible(true).withCodegen(enableCodegen).build();
    fory.register(StructWithList.class, 201);

    StructWithList struct1 = new StructWithList();
    struct1.items = Arrays.asList("a", "b", "c");

    StructWithList struct2 = new StructWithList();
    struct2.items = Arrays.asList("x", null, "z");

    MemoryBuffer buffer = MemoryUtils.buffer(64);
    fory.serialize(buffer, struct1);
    fory.serialize(buffer, struct2);

    byte[] allBytes = buffer.getBytes(0, buffer.writerIndex());
    ExecutionContext ctx = prepareExecution(caseName, allBytes);
    runPeer(ctx);

    MemoryBuffer buffer2 = readBuffer(ctx.dataFile());
    StructWithList readStruct1 = (StructWithList) fory.deserialize(buffer2);
    Assert.assertEquals(readStruct1.items, Arrays.asList("a", "b", "c"));
    StructWithList readStruct2 = (StructWithList) fory.deserialize(buffer2);
    assertEqualsNullTolerant(readStruct2.items, struct2.items);
  }

  @Data
  @ForyStruct
  static class StructWithMap {
    Map<String, String> data;
  }

  @Data
  @ForyStruct
  static class SignedNestedAnnotatedContainerSchemaConsistent {
    Map<
            @Int32Type(encoding = Int32Encoding.FIXED) Integer,
            List<@Int64Type(encoding = Int64Encoding.TAGGED) Long>>
        values;
  }

  protected void testSignedNestedAnnotatedContainerSchemaConsistent(boolean enableCodegen)
      throws java.io.IOException {
    String caseName = "test_signed_nested_annotated_container_schema_consistent";
    Fory fory =
        Fory.builder().withXlang(true).withCompatible(false).withCodegen(enableCodegen).build();
    fory.register(SignedNestedAnnotatedContainerSchemaConsistent.class, 803);

    SignedNestedAnnotatedContainerSchemaConsistent obj =
        new SignedNestedAnnotatedContainerSchemaConsistent();
    obj.values = new LinkedHashMap<>();
    obj.values.put(-7, Arrays.asList(7L, -1000000000L));
    obj.values.put(3, Collections.singletonList(42L));

    serDeCheck(fory, obj);

    MemoryBuffer buffer = MemoryBuffer.newHeapBuffer(512);
    fory.serialize(buffer, obj);
    ExecutionContext ctx = prepareExecution(caseName, buffer.getBytes(0, buffer.writerIndex()));
    runPeer(ctx);

    MemoryBuffer buffer2 = readBuffer(ctx.dataFile());
    SignedNestedAnnotatedContainerSchemaConsistent result =
        (SignedNestedAnnotatedContainerSchemaConsistent) fory.deserialize(buffer2);
    Assert.assertEquals(result, obj);
  }

  @Data
  @ForyStruct
  static class SignedNestedAnnotatedContainerCompatible {
    Map<
            @Int32Type(encoding = Int32Encoding.FIXED) Integer,
            List<@Int64Type(encoding = Int64Encoding.TAGGED) Long>>
        values;
  }

  protected void testSignedNestedAnnotatedContainerCompatible(boolean enableCodegen)
      throws java.io.IOException {
    String caseName = "test_signed_nested_annotated_container_compatible";
    Fory fory =
        Fory.builder()
            .withXlang(true)
            .withCompatible(true)
            .withCodegen(enableCodegen)
            .withMetaCompressor(new NoOpMetaCompressor())
            .build();
    fory.register(SignedNestedAnnotatedContainerCompatible.class, 804);

    SignedNestedAnnotatedContainerCompatible obj = new SignedNestedAnnotatedContainerCompatible();
    obj.values = new LinkedHashMap<>();
    obj.values.put(-7, Arrays.asList(7L, -1000000000L));
    obj.values.put(3, Collections.singletonList(42L));

    serDeCheck(fory, obj);

    MemoryBuffer buffer = MemoryBuffer.newHeapBuffer(512);
    fory.serialize(buffer, obj);
    ExecutionContext ctx = prepareExecution(caseName, buffer.getBytes(0, buffer.writerIndex()));
    runPeer(ctx);

    MemoryBuffer buffer2 = readBuffer(ctx.dataFile());
    SignedNestedAnnotatedContainerCompatible result =
        (SignedNestedAnnotatedContainerCompatible) fory.deserialize(buffer2);
    Assert.assertEquals(result, obj);
  }

  @Data
  @ForyStruct
  static class NestedAnnotatedContainerSchemaConsistent {
    Map<
            @UInt32Type(encoding = Int32Encoding.FIXED) Long,
            List<@UInt64Type(encoding = Int64Encoding.TAGGED) Long>>
        values;
  }

  protected void testNestedAnnotatedContainerSchemaConsistent(boolean enableCodegen)
      throws java.io.IOException {
    String caseName = "test_nested_annotated_container_schema_consistent";
    Fory fory =
        Fory.builder().withXlang(true).withCompatible(false).withCodegen(enableCodegen).build();
    fory.register(NestedAnnotatedContainerSchemaConsistent.class, 801);

    NestedAnnotatedContainerSchemaConsistent obj = new NestedAnnotatedContainerSchemaConsistent();
    obj.values = new LinkedHashMap<>();
    obj.values.put(4000000000L, Arrays.asList(7L, 1000000000L));
    obj.values.put(3L, Collections.singletonList(42L));

    serDeCheck(fory, obj);

    MemoryBuffer buffer = MemoryBuffer.newHeapBuffer(512);
    fory.serialize(buffer, obj);
    ExecutionContext ctx = prepareExecution(caseName, buffer.getBytes(0, buffer.writerIndex()));
    runPeer(ctx);

    MemoryBuffer buffer2 = readBuffer(ctx.dataFile());
    NestedAnnotatedContainerSchemaConsistent result =
        (NestedAnnotatedContainerSchemaConsistent) fory.deserialize(buffer2);
    Assert.assertEquals(result, obj);
  }

  @Data
  @ForyStruct
  static class NestedAnnotatedContainerCompatible {
    Map<
            @UInt32Type(encoding = Int32Encoding.FIXED) Long,
            List<@UInt64Type(encoding = Int64Encoding.TAGGED) Long>>
        values;
  }

  @Data
  @ForyStruct
  static class ManualSchemaKindStruct {
    public List<Integer> orderedValues;

    @ArrayType public List<Integer> denseValues;

    public int[] primitiveValues;

    public byte[] payload;

    public @Int8Type byte[] signedBytes;

    public @UInt8Type byte[] unsignedBytes;
  }

  protected void testManualSchemaKindStruct(boolean enableCodegen) throws java.io.IOException {
    assertManualSchemaKindStruct(enableCodegen, false);
  }

  private void assertManualSchemaKindStruct(boolean enableCodegen, boolean compatible) {
    Fory fory =
        Fory.builder()
            .withXlang(true)
            .withCompatible(compatible)
            .withCodegen(enableCodegen)
            .withMetaCompressor(new NoOpMetaCompressor())
            .build();
    fory.register(ManualSchemaKindStruct.class, 805);

    TypeDef typeDef = TypeDef.buildTypeDef(fory.getTypeResolver(), ManualSchemaKindStruct.class);
    FieldTypes.CollectionFieldType orderedValues =
        assertManualCollection(manualFieldType(typeDef, "orderedValues"), Types.LIST);
    assertManualRegistered(orderedValues.getElementType(), Types.VARINT32);
    assertManualRegistered(manualFieldType(typeDef, "denseValues"), Types.INT32_ARRAY);
    assertManualRegistered(manualFieldType(typeDef, "primitiveValues"), Types.INT32_ARRAY);
    assertManualRegistered(manualFieldType(typeDef, "payload"), Types.BINARY);
    assertManualRegistered(manualFieldType(typeDef, "signedBytes"), Types.INT8_ARRAY);
    assertManualRegistered(manualFieldType(typeDef, "unsignedBytes"), Types.UINT8_ARRAY);

    ManualSchemaKindStruct value = new ManualSchemaKindStruct();
    value.orderedValues = Arrays.asList(1, 128, 16_384);
    value.denseValues = Arrays.asList(4, 5, 6);
    value.primitiveValues = new int[] {7, 8, 9};
    value.payload = new byte[] {1, 2, 3};
    value.signedBytes = new byte[] {-1, 0, 1};
    value.unsignedBytes = new byte[] {(byte) 0xff, 0, 1};

    ManualSchemaKindStruct copy = (ManualSchemaKindStruct) xserDe(fory, value);
    Assert.assertEquals(copy.orderedValues, value.orderedValues);
    assertManualIntegralListEquals(copy.denseValues, value.denseValues);
    Assert.assertEquals(copy.primitiveValues, value.primitiveValues);
    Assert.assertEquals(copy.payload, value.payload);
    Assert.assertEquals(copy.signedBytes, value.signedBytes);
    Assert.assertEquals(copy.unsignedBytes, value.unsignedBytes);
  }

  protected void testNestedAnnotatedContainerCompatible(boolean enableCodegen)
      throws java.io.IOException {
    String caseName = "test_nested_annotated_container_compatible";
    Fory fory =
        Fory.builder()
            .withXlang(true)
            .withCompatible(true)
            .withCodegen(enableCodegen)
            .withMetaCompressor(new NoOpMetaCompressor())
            .build();
    fory.register(NestedAnnotatedContainerCompatible.class, 802);

    NestedAnnotatedContainerCompatible obj = new NestedAnnotatedContainerCompatible();
    obj.values = new LinkedHashMap<>();
    obj.values.put(4000000000L, Arrays.asList(7L, 1000000000L));
    obj.values.put(3L, Collections.singletonList(42L));

    serDeCheck(fory, obj);

    MemoryBuffer buffer = MemoryBuffer.newHeapBuffer(512);
    fory.serialize(buffer, obj);
    ExecutionContext ctx = prepareExecution(caseName, buffer.getBytes(0, buffer.writerIndex()));
    runPeer(ctx);

    MemoryBuffer buffer2 = readBuffer(ctx.dataFile());
    NestedAnnotatedContainerCompatible result =
        (NestedAnnotatedContainerCompatible) fory.deserialize(buffer2);
    Assert.assertEquals(result, obj);
  }

  @Test(groups = "xlang", dataProvider = "enableCodegenParallel")
  public void testStructWithMap(boolean enableCodegen) throws java.io.IOException {
    String caseName = "test_struct_with_map";
    Fory fory =
        Fory.builder().withXlang(true).withCompatible(true).withCodegen(enableCodegen).build();
    fory.register(StructWithMap.class, 202);

    StructWithMap struct1 = new StructWithMap();
    struct1.data = new HashMap<>();
    struct1.data.put("key1", "value1");
    struct1.data.put("key2", "value2");

    StructWithMap struct2 = new StructWithMap();
    struct2.data = new HashMap<>();
    struct2.data.put("k1", null);
    struct2.data.put(null, "v2");

    MemoryBuffer buffer = MemoryUtils.buffer(64);
    fory.serialize(buffer, struct1);
    fory.serialize(buffer, struct2);

    ExecutionContext ctx = prepareExecution(caseName, buffer.getBytes(0, buffer.writerIndex()));
    runPeer(ctx);

    MemoryBuffer buffer2 = readBuffer(ctx.dataFile());
    StructWithMap readStruct1 = (StructWithMap) fory.deserialize(buffer2);
    Assert.assertEquals(readStruct1.data.get("key1"), "value1");
    Assert.assertEquals(readStruct1.data.get("key2"), "value2");
    StructWithMap readStruct2 = (StructWithMap) fory.deserialize(buffer2);
    assertEqualsNullTolerant(readStruct2.data, struct2.data);
  }

  @Data
  @ForyStruct
  static class MyStruct {
    int id;

    public MyStruct() {}

    public MyStruct(int id) {
      this.id = id;
    }
  }

  @Data
  static class MyExt {
    int id;

    public MyExt(int id) {
      this.id = id;
    }

    public MyExt() {}
  }

  private static class MyExtSerializer extends Serializer<MyExt> {

    public MyExtSerializer(TypeResolver typeResolver, Class<MyExt> cls) {
      super(typeResolver.getConfig(), cls);
    }

    @Override
    public void write(WriteContext writeContext, MyExt value) {
      MemoryBuffer buffer = writeContext.getBuffer();
      System.out.println("Writer Index Before write myext: " + buffer.writerIndex());
      buffer.writeVarInt32(value.id);
      System.out.println("Write id " + value.id);
    }

    @SuppressWarnings("unchecked")
    @Override
    public MyExt read(ReadContext readContext) {
      MemoryBuffer buffer = readContext.getBuffer();
      MyExt obj = new MyExt();
      obj.id = buffer.readVarInt32();
      return obj;
    }
  }

  @Data
  @ForyStruct
  static class MyWrapper {
    Color color;
    MyExt myExt;
    MyStruct myStruct;
  }

  @Data
  @ForyStruct
  static class EmptyWrapper {}

  private void _testSkipCustom(Fory fory1, Fory fory2, String caseName) throws IOException {
    MyWrapper wrapper = new MyWrapper();
    wrapper.color = Color.White;
    MyStruct myStruct = new MyStruct(42);
    wrapper.myExt = new MyExt(43);
    wrapper.myStruct = myStruct;

    serDeCheck(fory1, wrapper);

    byte[] serialize = fory1.serialize(wrapper);
    ExecutionContext ctx = prepareExecution(caseName, serialize);
    runPeer(ctx);
    MemoryBuffer buffer2 = readBuffer(ctx.dataFile());
    EmptyWrapper newWrapper = (EmptyWrapper) fory2.deserialize(buffer2);
    Assert.assertEquals(newWrapper, new EmptyWrapper());
  }

  @Test(groups = "xlang", dataProvider = "enableCodegenParallel")
  public void testSkipIdCustom(boolean enableCodegen) throws java.io.IOException {
    String caseName = "test_skip_id_custom";
    Fory fory1 =
        Fory.builder().withXlang(true).withCompatible(true).withCodegen(enableCodegen).build();
    fory1.register(Color.class, 101);
    fory1.register(MyStruct.class, 102);
    fory1.register(MyExt.class, 103);
    fory1.registerSerializer(MyExt.class, MyExtSerializer.class);
    fory1.register(MyWrapper.class, 104);
    Fory fory2 =
        Fory.builder().withXlang(true).withCompatible(true).withCodegen(enableCodegen).build();
    fory2.register(MyExt.class, 103);
    fory2.registerSerializer(MyExt.class, MyExtSerializer.class);
    fory2.register(EmptyWrapper.class, 104);
    _testSkipCustom(fory1, fory2, caseName);
  }

  @Test(groups = "xlang", dataProvider = "enableCodegenParallel")
  public void testSkipNameCustom(boolean enableCodegen) throws java.io.IOException {
    String caseName = "test_skip_name_custom";
    Fory fory1 =
        Fory.builder().withXlang(true).withCompatible(true).withCodegen(enableCodegen).build();
    fory1.register(Color.class, "color");
    fory1.register(MyStruct.class, "my_struct");
    fory1.register(MyExt.class, "my_ext");
    fory1.registerSerializer(MyExt.class, MyExtSerializer.class);
    fory1.register(MyWrapper.class, "my_wrapper");
    Fory fory2 =
        Fory.builder().withXlang(true).withCompatible(true).withCodegen(enableCodegen).build();
    fory2.register(MyExt.class, "my_ext");
    fory2.registerSerializer(MyExt.class, MyExtSerializer.class);
    fory2.register(EmptyWrapper.class, "my_wrapper");
    _testSkipCustom(fory1, fory2, caseName);
  }

  @Test(groups = "xlang", dataProvider = "enableCodegenParallel")
  public void testConsistentNamed(boolean enableCodegen) throws java.io.IOException {
    String caseName = "test_consistent_named";
    Fory fory =
        Fory.builder()
            .withXlang(true)
            .withCompatible(false)
            .withCodegen(enableCodegen)
            .withClassVersionCheck(true)
            .build();
    fory.register(Color.class, "color");
    fory.register(MyStruct.class, "my_struct");
    fory.register(MyExt.class, "my_ext");
    fory.registerSerializer(MyExt.class, MyExtSerializer.class);

    MyStruct myStruct = new MyStruct(42);
    MyExt myExt = new MyExt(43);
    MemoryBuffer buffer = MemoryBuffer.newHeapBuffer(64);
    for (int i = 0; i < 3; i++) {
      fory.serialize(buffer, Color.White);
    }
    for (int i = 0; i < 3; i++) {
      fory.serialize(buffer, myStruct);
    }
    for (int i = 0; i < 3; i++) {
      fory.serialize(buffer, myExt);
    }
    byte[] bytes = buffer.getBytes(0, buffer.writerIndex());
    ExecutionContext ctx = prepareExecution(caseName, bytes);
    runPeer(ctx);
    MemoryBuffer buffer2 = readBuffer(ctx.dataFile());
    for (int i = 0; i < 3; i++) {
      Object deserialized = fory.deserialize(buffer2);
      System.out.println("deserialized: " + deserialized);
      Assert.assertEquals(deserialized, Color.White);
    }
    for (int i = 0; i < 3; i++) {
      Assert.assertEquals(fory.deserialize(buffer2), myStruct);
    }
    for (int i = 0; i < 3; i++) {
      Assert.assertEquals(fory.deserialize(buffer2), myExt);
    }
  }

  @Data
  @ForyStruct
  static class VersionCheckStruct {
    int f1;

    @Nullable String f2;

    double f3;
  }

  @Test(groups = "xlang", dataProvider = "enableCodegenParallel")
  public void testStructVersionCheck(boolean enableCodegen) throws java.io.IOException {
    String caseName = "test_struct_version_check";
    Fory fory =
        Fory.builder()
            .withXlang(true)
            .withCompatible(false)
            .withCodegen(enableCodegen)
            .withClassVersionCheck(true)
            .build();
    fory.register(VersionCheckStruct.class, 201);

    VersionCheckStruct obj = new VersionCheckStruct();
    obj.f1 = 10;
    obj.f2 = "test";
    obj.f3 = 3.2;

    serDeCheck(fory, obj);

    MemoryBuffer buffer = MemoryBuffer.newHeapBuffer(32);
    fory.serialize(buffer, obj);
    byte[] bytes = buffer.getBytes(0, buffer.writerIndex());
    ExecutionContext ctx = prepareExecution(caseName, bytes);
    runPeer(ctx);
    MemoryBuffer buffer2 = readBuffer(ctx.dataFile());
    Assert.assertEquals(fory.deserialize(buffer2), obj);
  }

  // ============================================================================
  // Polymorphic Container Tests - Test List/Map with interface element types
  // ============================================================================

  /** Base interface for polymorphic testing */
  public interface Animal {
    int getAge();

    String speak();
  }

  @Data
  @ForyStruct
  public static class Dog implements Animal {
    int age;

    @Nullable String name;

    @Override
    public int getAge() {
      return age;
    }

    @Override
    public String speak() {
      return "Woof";
    }
  }

  @Data
  @ForyStruct
  public static class Cat implements Animal {
    int age;
    int lives;

    @Override
    public int getAge() {
      return age;
    }

    @Override
    public String speak() {
      return "Meow";
    }
  }

  @Data
  @ForyStruct
  static class AnimalListHolder {
    List<Animal> animals;
  }

  @Data
  @ForyStruct
  static class AnimalMapHolder {
    // Using snake_case field name to test fallback lookup in TypeDef.getDescriptors()
    Map<String, Animal> animal_map;
  }

  @Test(groups = "xlang", dataProvider = "enableCodegenParallel")
  public void testPolymorphicList(boolean enableCodegen) throws java.io.IOException {
    String caseName = "test_polymorphic_list";
    Fory fory =
        Fory.builder().withXlang(true).withCompatible(true).withCodegen(enableCodegen).build();
    // Register concrete types, not the interface
    fory.register(Dog.class, 302);
    fory.register(Cat.class, 303);
    fory.register(AnimalListHolder.class, 304);

    // Part 1: Test List<Animal> with mixed types directly
    Dog dog = new Dog();
    dog.age = 3;
    dog.name = "Buddy";
    Cat cat = new Cat();
    cat.age = 5;
    cat.lives = 9;
    List<Animal> animals = Arrays.asList(dog, cat);

    // Part 2: Test List<Animal> as struct field
    AnimalListHolder holder = new AnimalListHolder();
    Dog dog2 = new Dog();
    dog2.age = 2;
    dog2.name = "Rex";
    Cat cat2 = new Cat();
    cat2.age = 4;
    cat2.lives = 7;
    holder.animals = Arrays.asList(dog2, cat2);

    MemoryBuffer buffer = MemoryUtils.buffer(128);
    fory.serialize(buffer, animals);
    fory.serialize(buffer, holder);

    byte[] allBytes = buffer.getBytes(0, buffer.writerIndex());
    ExecutionContext ctx = prepareExecution(caseName, allBytes);
    runPeer(ctx);

    MemoryBuffer buffer2 = readBuffer(ctx.dataFile());
    List<Animal> readAnimals = (List<Animal>) fory.deserialize(buffer2);
    Assert.assertEquals(readAnimals.size(), 2);
    Assert.assertTrue(readAnimals.get(0) instanceof Dog);
    Assert.assertEquals(((Dog) readAnimals.get(0)).name, "Buddy");
    Assert.assertEquals(readAnimals.get(0).getAge(), 3);
    Assert.assertTrue(readAnimals.get(1) instanceof Cat);
    Assert.assertEquals(((Cat) readAnimals.get(1)).lives, 9);
    Assert.assertEquals(readAnimals.get(1).getAge(), 5);

    AnimalListHolder readHolder = (AnimalListHolder) fory.deserialize(buffer2);
    Assert.assertEquals(readHolder.animals.size(), 2);
    Assert.assertTrue(readHolder.animals.get(0) instanceof Dog);
    Assert.assertEquals(((Dog) readHolder.animals.get(0)).name, "Rex");
    Assert.assertTrue(readHolder.animals.get(1) instanceof Cat);
    Assert.assertEquals(((Cat) readHolder.animals.get(1)).lives, 7);
  }

  @Test(groups = "xlang", dataProvider = "enableCodegenParallel")
  public void testPolymorphicMap(boolean enableCodegen) throws java.io.IOException {
    String caseName = "test_polymorphic_map";
    Fory fory =
        Fory.builder().withXlang(true).withCompatible(true).withCodegen(enableCodegen).build();
    fory.register(Dog.class, 302);
    fory.register(Cat.class, 303);
    fory.register(AnimalMapHolder.class, 305);

    // Part 1: Test Map<String, Animal> with mixed types directly
    Dog dog = new Dog();
    dog.age = 2;
    dog.name = "Rex";
    Cat cat = new Cat();
    cat.age = 4;
    cat.lives = 9;
    Map<String, Animal> animalMap = new HashMap<>();
    animalMap.put("dog1", dog);
    animalMap.put("cat1", cat);

    // Part 2: Test Map<String, Animal> as struct field
    AnimalMapHolder holder = new AnimalMapHolder();
    Dog dog2 = new Dog();
    dog2.age = 1;
    dog2.name = "Fido";
    Cat cat2 = new Cat();
    cat2.age = 3;
    cat2.lives = 8;
    holder.animal_map = new HashMap<>();
    holder.animal_map.put("myDog", dog2);
    holder.animal_map.put("myCat", cat2);

    MemoryBuffer buffer = MemoryUtils.buffer(128);
    fory.serialize(buffer, animalMap);
    fory.serialize(buffer, holder);

    ExecutionContext ctx = prepareExecution(caseName, buffer.getBytes(0, buffer.writerIndex()));
    runPeer(ctx);

    MemoryBuffer buffer2 = readBuffer(ctx.dataFile());
    Map<String, Animal> readAnimalMap = (Map<String, Animal>) fory.deserialize(buffer2);
    Assert.assertEquals(readAnimalMap.size(), 2);
    Assert.assertTrue(readAnimalMap.get("dog1") instanceof Dog);
    Assert.assertEquals(((Dog) readAnimalMap.get("dog1")).name, "Rex");
    Assert.assertTrue(readAnimalMap.get("cat1") instanceof Cat);
    Assert.assertEquals(((Cat) readAnimalMap.get("cat1")).lives, 9);

    AnimalMapHolder readHolder = (AnimalMapHolder) fory.deserialize(buffer2);
    Assert.assertEquals(readHolder.animal_map.size(), 2);
    Assert.assertTrue(readHolder.animal_map.get("myDog") instanceof Dog);
    Assert.assertEquals(((Dog) readHolder.animal_map.get("myDog")).name, "Fido");
    Assert.assertTrue(readHolder.animal_map.get("myCat") instanceof Cat);
    Assert.assertEquals(((Cat) readHolder.animal_map.get("myCat")).lives, 8);
  }

  /**
   * Execute an external command.
   *
   * @return Whether the command succeeded.
   */
  private boolean executeCommand(
      List<String> command, int waitTimeoutSeconds, Map<String, String> env, File workDir) {
    ImmutableMap<String, String> mergedEnv =
        ImmutableMap.<String, String>builder()
            .putAll(env)
            .put("ENABLE_CROSS_LANGUAGE_TESTS", "true")
            .build();
    return TestUtils.executeCommand(command, waitTimeoutSeconds, mergedEnv, workDir);
  }

  private Object xserDe(Fory fory, Object obj) {
    byte[] bytes = fory.serialize(obj);
    return fory.deserialize(bytes);
  }

  private static FieldTypes.FieldType manualFieldType(TypeDef typeDef, String fieldName) {
    for (FieldInfo fieldInfo : typeDef.getFieldsInfo()) {
      if (fieldInfo.getFieldName().equals(fieldName)) {
        return fieldInfo.getFieldType();
      }
    }
    throw new AssertionError("No field named " + fieldName + " in " + typeDef);
  }

  private static FieldTypes.CollectionFieldType assertManualCollection(
      FieldTypes.FieldType fieldType, int typeId) {
    Assert.assertTrue(fieldType instanceof FieldTypes.CollectionFieldType, fieldType.toString());
    Assert.assertEquals(fieldType.getTypeId(), typeId);
    return (FieldTypes.CollectionFieldType) fieldType;
  }

  private static void assertManualRegistered(FieldTypes.FieldType fieldType, int typeId) {
    Assert.assertTrue(fieldType instanceof FieldTypes.RegisteredFieldType, fieldType.toString());
    Assert.assertEquals(((FieldTypes.RegisteredFieldType) fieldType).getTypeId(), typeId);
  }

  private static void assertManualIntegralListEquals(
      List<? extends Number> actual, List<? extends Number> expected) {
    Assert.assertEquals(actual.size(), expected.size());
    for (int i = 0; i < actual.size(); i++) {
      Assert.assertEquals(actual.get(i).longValue(), expected.get(i).longValue());
    }
  }

  // ============================================================================
  // String Field Struct Tests - Test schema evolution with string fields
  // ============================================================================

  @Data
  @ForyStruct
  static class EmptyStruct {}

  @Data
  @ForyStruct
  static class OneStringFieldStruct {
    @Nullable String f1;
  }

  @Data
  @ForyStruct
  static class TwoStringFieldStruct {
    String f1;
    String f2;
  }

  @Data
  @ForyStruct
  static class ReducedPrecisionFloatStruct {
    Float16 float16Value;
    BFloat16 bfloat16Value;
    Float16List float16Array;
    BFloat16List bfloat16Array;
  }

  protected static ReducedPrecisionFloatStruct newReducedPrecisionFloatStruct() {
    ReducedPrecisionFloatStruct value = new ReducedPrecisionFloatStruct();
    value.float16Value = Float16.fromBits((short) 0x3E00);
    value.bfloat16Value = BFloat16.fromBits((short) 0x3FC0);
    value.float16Array =
        new Float16List(new short[] {(short) 0x0000, (short) 0x3C00, (short) 0xBC00});
    value.bfloat16Array =
        new BFloat16List(new short[] {(short) 0x0000, (short) 0x3F80, (short) 0xBF80});
    return value;
  }

  protected static void assertReducedPrecisionFloatStruct(ReducedPrecisionFloatStruct value) {
    Assert.assertNotNull(value);
    Assert.assertNotNull(value.float16Value);
    Assert.assertNotNull(value.bfloat16Value);
    Assert.assertEquals(value.float16Value.toBits(), (short) 0x3E00);
    Assert.assertEquals(value.bfloat16Value.toBits(), (short) 0x3FC0);
    Assert.assertNotNull(value.float16Array);
    Assert.assertNotNull(value.bfloat16Array);
    Assert.assertEquals(value.float16Array.size(), 3);
    Assert.assertEquals(value.bfloat16Array.size(), 3);
    Assert.assertEquals(value.float16Array.getShort(0), (short) 0x0000);
    Assert.assertEquals(value.float16Array.getShort(1), (short) 0x3C00);
    Assert.assertEquals(value.float16Array.getShort(2), (short) 0xBC00);
    Assert.assertEquals(value.bfloat16Array.getShort(0), (short) 0x0000);
    Assert.assertEquals(value.bfloat16Array.getShort(1), (short) 0x3F80);
    Assert.assertEquals(value.bfloat16Array.getShort(2), (short) 0xBF80);
  }

  @Data
  @ForyStruct
  static class XlangCompatibleInt32ListField {
    @ForyField(id = 1)
    @Int32Type(encoding = Int32Encoding.FIXED)
    Int32List values;
  }

  @Data
  @ForyStruct
  static class XlangCompatibleNullableInt32ListField {
    @ForyField(id = 1)
    List<Integer> values;
  }

  @Data
  @ForyStruct
  static class XlangCompatibleInt32ArrayField {
    @ForyField(id = 1)
    int[] values;
  }

  protected static XlangCompatibleInt32ListField newCompatibleInt32ListField(int... values) {
    XlangCompatibleInt32ListField value = new XlangCompatibleInt32ListField();
    value.values = new Int32List(values);
    return value;
  }

  protected static XlangCompatibleNullableInt32ListField newCompatibleNullableInt32ListField(
      Integer... values) {
    XlangCompatibleNullableInt32ListField value = new XlangCompatibleNullableInt32ListField();
    value.values = Arrays.asList(values);
    return value;
  }

  protected static XlangCompatibleInt32ArrayField newCompatibleInt32ArrayField(int... values) {
    XlangCompatibleInt32ArrayField value = new XlangCompatibleInt32ArrayField();
    value.values = values;
    return value;
  }

  protected static Fory compatibleListArrayFory(Class<?> type, boolean enableCodegen) {
    Fory fory =
        Fory.builder().withXlang(true).withCompatible(true).withCodegen(enableCodegen).build();
    fory.register(type, 901);
    return fory;
  }

  private static void assertIntArrayEquals(int[] actual, int... expected) {
    Assert.assertNotNull(actual);
    Assert.assertTrue(
        Arrays.equals(actual, expected),
        "Expected " + Arrays.toString(expected) + ", got " + Arrays.toString(actual));
  }

  protected void assertCompatibleListToArrayPeerCarrier(String caseName, boolean enableCodegen)
      throws java.io.IOException {
    Fory listFory = compatibleListArrayFory(XlangCompatibleInt32ListField.class, enableCodegen);
    Fory arrayFory = compatibleListArrayFory(XlangCompatibleInt32ArrayField.class, enableCodegen);
    MemoryBuffer buffer = MemoryBuffer.newHeapBuffer(256);
    listFory.serialize(buffer, newCompatibleInt32ListField(7, 8, 9));
    ExecutionContext ctx = prepareExecution(caseName, buffer.getBytes(0, buffer.writerIndex()));
    runPeer(ctx);
    XlangCompatibleInt32ArrayField arrayResult =
        (XlangCompatibleInt32ArrayField) arrayFory.deserialize(readBuffer(ctx.dataFile()));
    assertIntArrayEquals(arrayResult.values, 7, 8, 9);
  }

  protected void testListArrayCompatibleRead(boolean enableCodegen) throws java.io.IOException {
    Fory listFory = compatibleListArrayFory(XlangCompatibleInt32ListField.class, enableCodegen);
    Fory nullableListFory =
        compatibleListArrayFory(XlangCompatibleNullableInt32ListField.class, enableCodegen);
    Fory arrayFory = compatibleListArrayFory(XlangCompatibleInt32ArrayField.class, enableCodegen);

    XlangCompatibleInt32ListField listValue = newCompatibleInt32ListField(1, -2, 3);
    MemoryBuffer buffer = MemoryBuffer.newHeapBuffer(256);
    listFory.serialize(buffer, listValue);
    ExecutionContext ctx =
        prepareExecution(
            "test_list_array_compatible_list_to_array", buffer.getBytes(0, buffer.writerIndex()));
    runPeer(ctx);
    XlangCompatibleInt32ArrayField arrayResult =
        (XlangCompatibleInt32ArrayField) arrayFory.deserialize(readBuffer(ctx.dataFile()));
    assertIntArrayEquals(arrayResult.values, 1, -2, 3);

    XlangCompatibleInt32ListField emptyListValue = newCompatibleInt32ListField();
    buffer = MemoryBuffer.newHeapBuffer(128);
    listFory.serialize(buffer, emptyListValue);
    ctx =
        prepareExecution(
            "test_list_array_compatible_list_to_array", buffer.getBytes(0, buffer.writerIndex()));
    runPeer(ctx);
    XlangCompatibleInt32ArrayField emptyArrayResult =
        (XlangCompatibleInt32ArrayField) arrayFory.deserialize(readBuffer(ctx.dataFile()));
    assertIntArrayEquals(emptyArrayResult.values);

    XlangCompatibleInt32ArrayField arrayValue = newCompatibleInt32ArrayField(4, 5, 6);
    buffer = MemoryBuffer.newHeapBuffer(256);
    arrayFory.serialize(buffer, arrayValue);
    ctx =
        prepareExecution(
            "test_list_array_compatible_array_to_list", buffer.getBytes(0, buffer.writerIndex()));
    runPeer(ctx);
    XlangCompatibleInt32ListField listResult =
        (XlangCompatibleInt32ListField) listFory.deserialize(readBuffer(ctx.dataFile()));
    Assert.assertEquals(listResult.values, Arrays.asList(4, 5, 6));

    XlangCompatibleInt32ArrayField emptyArrayValue = newCompatibleInt32ArrayField();
    buffer = MemoryBuffer.newHeapBuffer(128);
    arrayFory.serialize(buffer, emptyArrayValue);
    ctx =
        prepareExecution(
            "test_list_array_compatible_array_to_list", buffer.getBytes(0, buffer.writerIndex()));
    runPeer(ctx);
    XlangCompatibleInt32ListField emptyListResult =
        (XlangCompatibleInt32ListField) listFory.deserialize(readBuffer(ctx.dataFile()));
    Assert.assertEquals(emptyListResult.values, Collections.emptyList());

    XlangCompatibleNullableInt32ListField nullableListWithoutNulls =
        newCompatibleNullableInt32ListField(1, 2, 3);
    buffer = MemoryBuffer.newHeapBuffer(256);
    nullableListFory.serialize(buffer, nullableListWithoutNulls);
    byte[] nullableListWithoutNullsPayload = buffer.getBytes(0, buffer.writerIndex());
    XlangCompatibleInt32ArrayField nullableArrayResult =
        (XlangCompatibleInt32ArrayField)
            arrayFory.deserialize(MemoryUtils.wrap(nullableListWithoutNullsPayload));
    assertIntArrayEquals(nullableArrayResult.values, 1, 2, 3);
    ctx =
        prepareExecution(
            "test_list_array_compatible_list_to_array", nullableListWithoutNullsPayload);
    runPeer(ctx);
    XlangCompatibleInt32ArrayField peerNullableArrayResult =
        (XlangCompatibleInt32ArrayField) arrayFory.deserialize(readBuffer(ctx.dataFile()));
    assertIntArrayEquals(peerNullableArrayResult.values, 1, 2, 3);

    XlangCompatibleNullableInt32ListField nullableListWithNull =
        newCompatibleNullableInt32ListField(1, null, 3);
    buffer = MemoryBuffer.newHeapBuffer(256);
    nullableListFory.serialize(buffer, nullableListWithNull);
    byte[] nullableListWithNullPayload = buffer.getBytes(0, buffer.writerIndex());
    Assert.expectThrows(
        DeserializationException.class,
        () -> arrayFory.deserialize(MemoryUtils.wrap(nullableListWithNullPayload)));
    ctx =
        prepareExecution(
            "test_list_array_compatible_nullable_list_to_array_error", nullableListWithNullPayload);
    runPeer(ctx);
    Path nullableDataFile = ctx.dataFile();
    Assert.expectThrows(
        DeserializationException.class, () -> arrayFory.deserialize(readBuffer(nullableDataFile)));
  }

  @Test(groups = "xlang", dataProvider = "enableCodegenParallel")
  public void testOneStringFieldSchemaConsistent(boolean enableCodegen) throws java.io.IOException {
    String caseName = "test_one_string_field_schema";
    Fory fory =
        Fory.builder().withXlang(true).withCompatible(false).withCodegen(enableCodegen).build();
    fory.register(OneStringFieldStruct.class, 200);

    OneStringFieldStruct obj = new OneStringFieldStruct();
    obj.f1 = "hello";

    MemoryBuffer buffer = MemoryBuffer.newHeapBuffer(64);
    fory.serialize(buffer, obj);

    ExecutionContext ctx = prepareExecution(caseName, buffer.getBytes(0, buffer.writerIndex()));
    runPeer(ctx);

    MemoryBuffer buffer2 = readBuffer(ctx.dataFile());
    OneStringFieldStruct result = (OneStringFieldStruct) fory.deserialize(buffer2);
    Assert.assertEquals(result.f1, "hello");
  }

  @Test(groups = "xlang", dataProvider = "enableCodegenParallel")
  public void testOneStringFieldCompatible(boolean enableCodegen) throws java.io.IOException {
    String caseName = "test_one_string_field_compatible";
    Fory fory =
        Fory.builder().withXlang(true).withCompatible(true).withCodegen(enableCodegen).build();
    fory.register(OneStringFieldStruct.class, 200);

    OneStringFieldStruct obj = new OneStringFieldStruct();
    obj.f1 = "hello";

    serDeCheck(fory, obj);

    MemoryBuffer buffer = MemoryBuffer.newHeapBuffer(64);
    fory.serialize(buffer, obj);

    ExecutionContext ctx = prepareExecution(caseName, buffer.getBytes(0, buffer.writerIndex()));
    runPeer(ctx);

    MemoryBuffer buffer2 = readBuffer(ctx.dataFile());
    OneStringFieldStruct result = (OneStringFieldStruct) fory.deserialize(buffer2);
    Assert.assertEquals(result.f1, "hello");
  }

  @Test(groups = "xlang", dataProvider = "enableCodegenParallel")
  public void testTwoStringFieldCompatible(boolean enableCodegen) throws java.io.IOException {
    String caseName = "test_two_string_field_compatible";
    Fory fory =
        Fory.builder().withXlang(true).withCompatible(true).withCodegen(enableCodegen).build();
    fory.register(TwoStringFieldStruct.class, 201);

    TwoStringFieldStruct obj = new TwoStringFieldStruct();
    obj.f1 = "first";
    obj.f2 = "second";

    serDeCheck(fory, obj);

    MemoryBuffer buffer = MemoryBuffer.newHeapBuffer(64);
    fory.serialize(buffer, obj);

    ExecutionContext ctx = prepareExecution(caseName, buffer.getBytes(0, buffer.writerIndex()));
    runPeer(ctx);

    MemoryBuffer buffer2 = readBuffer(ctx.dataFile());
    TwoStringFieldStruct result = (TwoStringFieldStruct) fory.deserialize(buffer2);
    Assert.assertEquals(result.f1, "first");
    Assert.assertEquals(result.f2, "second");
  }

  @Test(groups = "xlang", dataProvider = "enableCodegenParallel")
  public void testSchemaEvolutionCompatible(boolean enableCodegen) throws java.io.IOException {
    String caseName = "test_schema_evolution_compatible";
    // Fory for TwoStringFieldStruct
    Fory fory2 =
        Fory.builder().withXlang(true).withCompatible(true).withCodegen(enableCodegen).build();
    fory2.register(TwoStringFieldStruct.class, 200);

    // Fory for EmptyStruct and OneStringFieldStruct with same type ID
    Fory foryEmpty =
        Fory.builder().withXlang(true).withCompatible(true).withCodegen(enableCodegen).build();
    foryEmpty.register(EmptyStruct.class, 200);

    Fory fory1 =
        Fory.builder().withXlang(true).withCompatible(true).withCodegen(enableCodegen).build();
    fory1.register(OneStringFieldStruct.class, 200);

    // Test 1: Serialize TwoStringFieldStruct, deserialize as Empty
    TwoStringFieldStruct obj2 = new TwoStringFieldStruct();
    obj2.f1 = "first";
    obj2.f2 = "second";

    MemoryBuffer buffer = MemoryBuffer.newHeapBuffer(128);
    fory2.serialize(buffer, obj2);

    ExecutionContext ctx = prepareExecution(caseName, buffer.getBytes(0, buffer.writerIndex()));
    runPeer(ctx);

    MemoryBuffer buffer2 = readBuffer(ctx.dataFile());

    // Deserialize as EmptyStruct (should skip all fields)
    EmptyStruct emptyResult = (EmptyStruct) foryEmpty.deserialize(buffer2);
    Assert.assertNotNull(emptyResult);

    // Test 2: Serialize OneStringFieldStruct, deserialize as TwoStringFieldStruct
    OneStringFieldStruct obj1 = new OneStringFieldStruct();
    obj1.f1 = "only_one";

    buffer = MemoryBuffer.newHeapBuffer(64);
    fory1.serialize(buffer, obj1);
    byte[] javaBytes = buffer.getBytes(0, buffer.writerIndex());
    String caseName2 = "test_schema_evolution_compatible_reverse";
    ExecutionContext ctx2 = prepareExecution(caseName2, javaBytes);
    runPeer(ctx2);

    MemoryBuffer buffer3 = readBuffer(ctx2.dataFile());
    TwoStringFieldStruct result2 = (TwoStringFieldStruct) fory2.deserialize(buffer3);
    Assert.assertEquals(result2.f1, "only_one");
    // Go uses empty string for missing fields (Go string can't be null)
    // Rust uses Option<String>, so missing fields are None/null
    Assert.assertTrue(
        result2.f2 == null || result2.f2.isEmpty(),
        "Expected null or empty string but got: " + result2.f2);
  }

  @Test(groups = "xlang", dataProvider = "enableCodegenParallel")
  public void testReducedPrecisionFloatStruct(boolean enableCodegen) throws java.io.IOException {
    String caseName = "test_reduced_precision_float_struct";
    Fory fory =
        Fory.builder().withXlang(true).withCompatible(false).withCodegen(enableCodegen).build();
    fory.register(ReducedPrecisionFloatStruct.class, 213);

    ReducedPrecisionFloatStruct obj = newReducedPrecisionFloatStruct();
    assertReducedPrecisionFloatStruct((ReducedPrecisionFloatStruct) xserDe(fory, obj));

    MemoryBuffer buffer = MemoryBuffer.newHeapBuffer(128);
    fory.serialize(buffer, obj);

    ExecutionContext ctx = prepareExecution(caseName, buffer.getBytes(0, buffer.writerIndex()));
    runPeer(ctx);

    MemoryBuffer buffer2 = readBuffer(ctx.dataFile());
    ReducedPrecisionFloatStruct result = (ReducedPrecisionFloatStruct) fory.deserialize(buffer2);
    assertReducedPrecisionFloatStruct(result);
  }

  @Test(groups = "xlang", dataProvider = "enableCodegenParallel")
  public void testReducedPrecisionFloatStructCompatibleFieldSkip(boolean enableCodegen)
      throws java.io.IOException {
    String caseName = "test_reduced_precision_float_struct_compatible_skip";
    Fory fory =
        Fory.builder()
            .withXlang(true)
            .withCompatible(true)
            .withCodegen(enableCodegen)
            .withMetaCompressor(new NoOpMetaCompressor())
            .build();
    fory.register(ReducedPrecisionFloatStruct.class, 213);

    Fory foryEmpty =
        Fory.builder()
            .withXlang(true)
            .withCompatible(true)
            .withCodegen(enableCodegen)
            .withMetaCompressor(new NoOpMetaCompressor())
            .build();
    foryEmpty.register(EmptyStruct.class, 213);

    ReducedPrecisionFloatStruct obj = newReducedPrecisionFloatStruct();
    MemoryBuffer buffer = MemoryBuffer.newHeapBuffer(128);
    fory.serialize(buffer, obj);

    ExecutionContext ctx = prepareExecution(caseName, buffer.getBytes(0, buffer.writerIndex()));
    runPeer(ctx);

    MemoryBuffer buffer2 = readBuffer(ctx.dataFile());
    EmptyStruct result = (EmptyStruct) foryEmpty.deserialize(buffer2);
    Assert.assertNotNull(result);
  }

  // Enum field structs for testing
  enum TestEnum {
    VALUE_A,
    VALUE_B,
    VALUE_C
  }

  @Data
  @ForyStruct
  static class OneEnumFieldStruct {
    TestEnum f1;
  }

  @Data
  @ForyStruct
  static class TwoEnumFieldStruct {
    TestEnum f1;
    TestEnum f2;
  }

  @Test(groups = "xlang", dataProvider = "enableCodegenParallel")
  public void testOneEnumFieldSchemaConsistent(boolean enableCodegen) throws java.io.IOException {
    String caseName = "test_one_enum_field_schema";
    Fory fory =
        Fory.builder().withXlang(true).withCompatible(false).withCodegen(enableCodegen).build();
    fory.register(TestEnum.class, 210);
    fory.register(OneEnumFieldStruct.class, 211);

    OneEnumFieldStruct obj = new OneEnumFieldStruct();
    obj.f1 = TestEnum.VALUE_B;

    MemoryBuffer buffer = MemoryBuffer.newHeapBuffer(64);
    fory.serialize(buffer, obj);

    ExecutionContext ctx = prepareExecution(caseName, buffer.getBytes(0, buffer.writerIndex()));
    runPeer(ctx);

    MemoryBuffer buffer2 = readBuffer(ctx.dataFile());
    OneEnumFieldStruct result = (OneEnumFieldStruct) fory.deserialize(buffer2);
    Assert.assertEquals(result.f1, TestEnum.VALUE_B);
  }

  @Test(groups = "xlang", dataProvider = "enableCodegenParallel")
  public void testOneEnumFieldCompatible(boolean enableCodegen) throws java.io.IOException {
    String caseName = "test_one_enum_field_compatible";
    Fory fory =
        Fory.builder().withXlang(true).withCompatible(true).withCodegen(enableCodegen).build();
    fory.register(TestEnum.class, 210);
    fory.register(OneEnumFieldStruct.class, 211);

    OneEnumFieldStruct obj = new OneEnumFieldStruct();
    obj.f1 = TestEnum.VALUE_A;

    MemoryBuffer buffer = MemoryBuffer.newHeapBuffer(64);
    fory.serialize(buffer, obj);

    ExecutionContext ctx = prepareExecution(caseName, buffer.getBytes(0, buffer.writerIndex()));
    runPeer(ctx);

    MemoryBuffer buffer2 = readBuffer(ctx.dataFile());
    OneEnumFieldStruct result = (OneEnumFieldStruct) fory.deserialize(buffer2);
    Assert.assertEquals(result.f1, TestEnum.VALUE_A);
  }

  @Test(groups = "xlang", dataProvider = "enableCodegenParallel")
  public void testTwoEnumFieldCompatible(boolean enableCodegen) throws java.io.IOException {
    String caseName = "test_two_enum_field_compatible";
    Fory fory =
        Fory.builder().withXlang(true).withCompatible(true).withCodegen(enableCodegen).build();
    fory.register(TestEnum.class, 210);
    fory.register(TwoEnumFieldStruct.class, 212);

    TwoEnumFieldStruct obj = new TwoEnumFieldStruct();
    obj.f1 = TestEnum.VALUE_A;
    obj.f2 = TestEnum.VALUE_C;

    MemoryBuffer buffer = MemoryBuffer.newHeapBuffer(64);
    fory.serialize(buffer, obj);

    ExecutionContext ctx = prepareExecution(caseName, buffer.getBytes(0, buffer.writerIndex()));
    runPeer(ctx);

    MemoryBuffer buffer2 = readBuffer(ctx.dataFile());
    TwoEnumFieldStruct result = (TwoEnumFieldStruct) fory.deserialize(buffer2);
    Assert.assertEquals(result.f1, TestEnum.VALUE_A);
    Assert.assertEquals(result.f2, TestEnum.VALUE_C);
  }

  @Test(groups = "xlang", dataProvider = "enableCodegenParallel")
  public void testEnumSchemaEvolutionCompatible(boolean enableCodegen) throws java.io.IOException {
    String caseName = "test_enum_schema_evolution_compatible";
    // Fory for TwoEnumFieldStruct
    Fory fory2 =
        Fory.builder().withXlang(true).withCompatible(true).withCodegen(enableCodegen).build();
    fory2.register(TestEnum.class, 210);
    fory2.register(TwoEnumFieldStruct.class, 211);

    // Fory for EmptyStruct and OneEnumFieldStruct with same type ID
    Fory foryEmpty =
        Fory.builder().withXlang(true).withCompatible(true).withCodegen(enableCodegen).build();
    foryEmpty.register(TestEnum.class, 210);
    foryEmpty.register(EmptyStruct.class, 211);

    Fory fory1 =
        Fory.builder().withXlang(true).withCompatible(true).withCodegen(enableCodegen).build();
    fory1.register(TestEnum.class, 210);
    fory1.register(OneEnumFieldStruct.class, 211);

    // Test 1: Serialize TwoEnumFieldStruct, deserialize as Empty
    TwoEnumFieldStruct obj2 = new TwoEnumFieldStruct();
    obj2.f1 = TestEnum.VALUE_A;
    obj2.f2 = TestEnum.VALUE_B;

    MemoryBuffer buffer = MemoryBuffer.newHeapBuffer(128);
    fory2.serialize(buffer, obj2);

    ExecutionContext ctx = prepareExecution(caseName, buffer.getBytes(0, buffer.writerIndex()));
    runPeer(ctx);

    MemoryBuffer buffer2 = readBuffer(ctx.dataFile());

    // Deserialize as EmptyStruct (should skip all fields)
    EmptyStruct emptyResult = (EmptyStruct) foryEmpty.deserialize(buffer2);
    Assert.assertNotNull(emptyResult);

    // Test 2: Serialize OneEnumFieldStruct, deserialize as TwoEnumFieldStruct
    OneEnumFieldStruct obj1 = new OneEnumFieldStruct();
    obj1.f1 = TestEnum.VALUE_C;

    buffer = MemoryBuffer.newHeapBuffer(64);
    fory1.serialize(buffer, obj1);

    // Debug: print Java output bytes
    byte[] javaBytes = buffer.getBytes(0, buffer.writerIndex());
    String caseName2 = "test_enum_schema_evolution_compatible_reverse";
    ExecutionContext ctx2 = prepareExecution(caseName2, javaBytes);
    runPeer(ctx2);

    MemoryBuffer buffer3 = readBuffer(ctx2.dataFile());
    // Debug: print Go output bytes
    byte[] goBytes = buffer3.getBytes(0, buffer3.size());
    TwoEnumFieldStruct result2 = (TwoEnumFieldStruct) fory2.deserialize(buffer3);
    Assert.assertEquals(result2.f1, TestEnum.VALUE_C);
    // With non-nullable (xlang default), peer writes zero value for nil pointers.
    // So f2 should be VALUE_A (ordinal 0), not null.
    // Go is an exception: it writes null for nil pointers (@Nullable by default).
    Assert.assertEquals(result2.f2, TestEnum.VALUE_A);
  }

  // ============================================================================
  // Nullable Field Tests - Comprehensive nullable field testing
  // ============================================================================

  /**
   * Comprehensive struct for testing nullable fields in SCHEMA_CONSISTENT mode (compatible=false).
   *
   * <p>Fields are organized as:
   *
   * <ul>
   *   <li>Base non-nullable fields: byte, short, int, long, float, double, bool, string, list, set,
   *       map
   *   <li>Nullable fields (first half - boxed numeric types): Integer, Long, Float
   *   <li>Nullable fields (second half - @ForyField): Double, Boolean, String, List, Set, Map
   * </ul>
   */
  @Data
  @ForyStruct
  static class NullableComprehensiveSchemaConsistent {
    // Base non-nullable primitive fields
    byte byteField;
    short shortField;
    int intField;
    long longField;
    float floatField;
    double doubleField;
    boolean boolField;

    // Base non-nullable reference fields
    String stringField;
    List<String> listField;
    Set<String> setField;
    Map<String, String> mapField;

    // Nullable fields - first half using boxed types
    @Nullable Integer nullableInt;

    @Nullable Long nullableLong;

    @Nullable Float nullableFloat;

    // Nullable fields - second half using @ForyField annotation
    @Nullable Double nullableDouble;

    @Nullable Boolean nullableBool;

    @Nullable String nullableString;

    @Nullable List<String> nullableList;

    @Nullable Set<String> nullableSet;

    @Nullable Map<String, String> nullableMap;
  }

  @Test(groups = "xlang", dataProvider = "enableCodegenParallel")
  public void testNullableFieldSchemaConsistentNotNull(boolean enableCodegen)
      throws java.io.IOException {
    String caseName = "test_nullable_field_schema_consistent_not_null";
    Fory fory =
        Fory.builder().withXlang(true).withCompatible(false).withCodegen(enableCodegen).build();
    fory.register(NullableComprehensiveSchemaConsistent.class, 401);

    NullableComprehensiveSchemaConsistent obj = new NullableComprehensiveSchemaConsistent();
    // Base non-nullable primitive fields
    obj.byteField = 1;
    obj.shortField = 2;
    obj.intField = 42;
    obj.longField = 123456789L;
    obj.floatField = 1.5f;
    obj.doubleField = 2.5;
    obj.boolField = true;

    // Base non-nullable reference fields
    obj.stringField = "hello";
    obj.listField = Arrays.asList("a", "b", "c");
    obj.setField = new HashSet<>(Arrays.asList("x", "y"));
    obj.mapField = new HashMap<>();
    obj.mapField.put("key1", "value1");
    obj.mapField.put("key2", "value2");

    // Nullable fields - all have values (first half - boxed)
    obj.nullableInt = 100;
    obj.nullableLong = 200L;
    obj.nullableFloat = 1.5f;

    // Nullable fields - all have values (second half - @ForyField)
    obj.nullableDouble = 2.5;
    obj.nullableBool = false;
    obj.nullableString = "nullable_value";
    obj.nullableList = Arrays.asList("p", "q");
    obj.nullableSet = new HashSet<>(Arrays.asList("m", "n"));
    obj.nullableMap = new HashMap<>();
    obj.nullableMap.put("nk1", "nv1");

    // First verify Java serialization works
    serDeCheck(fory, obj);

    MemoryBuffer buffer = MemoryBuffer.newHeapBuffer(512);
    fory.serialize(buffer, obj);

    ExecutionContext ctx = prepareExecution(caseName, buffer.getBytes(0, buffer.writerIndex()));
    runPeer(ctx);

    MemoryBuffer buffer2 = readBuffer(ctx.dataFile());
    NullableComprehensiveSchemaConsistent result =
        (NullableComprehensiveSchemaConsistent) fory.deserialize(buffer2);
    Assert.assertEquals(result, obj);
  }

  @Test(groups = "xlang", dataProvider = "enableCodegenParallel")
  public void testNullableFieldSchemaConsistentNull(boolean enableCodegen)
      throws java.io.IOException {
    String caseName = "test_nullable_field_schema_consistent_null";
    Fory fory =
        Fory.builder().withXlang(true).withCompatible(false).withCodegen(enableCodegen).build();
    fory.register(NullableComprehensiveSchemaConsistent.class, 401);

    NullableComprehensiveSchemaConsistent obj = new NullableComprehensiveSchemaConsistent();
    // Base non-nullable primitive fields - must have values
    obj.byteField = 1;
    obj.shortField = 2;
    obj.intField = 42;
    obj.longField = 123456789L;
    obj.floatField = 1.5f;
    obj.doubleField = 2.5;
    obj.boolField = true;

    // Base non-nullable reference fields - must have values
    obj.stringField = "hello";
    obj.listField = Arrays.asList("a", "b", "c");
    obj.setField = new HashSet<>(Arrays.asList("x", "y"));
    obj.mapField = new HashMap<>();
    obj.mapField.put("key1", "value1");
    obj.mapField.put("key2", "value2");

    // Nullable fields - all null (first half - boxed)
    obj.nullableInt = null;
    obj.nullableLong = null;
    obj.nullableFloat = null;

    // Nullable fields - all null (second half - @ForyField)
    obj.nullableDouble = null;
    obj.nullableBool = null;
    obj.nullableString = null;
    obj.nullableList = null;
    obj.nullableSet = null;
    obj.nullableMap = null;

    // First verify Java serialization works
    serDeCheck(fory, obj);

    MemoryBuffer buffer = MemoryBuffer.newHeapBuffer(512);
    fory.serialize(buffer, obj);

    ExecutionContext ctx = prepareExecution(caseName, buffer.getBytes(0, buffer.writerIndex()));
    runPeer(ctx);

    MemoryBuffer buffer2 = readBuffer(ctx.dataFile());
    NullableComprehensiveSchemaConsistent result =
        (NullableComprehensiveSchemaConsistent) fory.deserialize(buffer2);
    Assert.assertEquals(result, obj);
  }

  /**
   * Comprehensive struct for testing nullable fields in COMPATIBLE mode.
   *
   * <p>Fields are organized as:
   *
   * <ul>
   *   <li>Base non-nullable fields: byte, short, int, long, float, double, bool, boxed types,
   *       string, list, set, map
   *   <li>Nullable group 1 (boxed types): Integer, Long, Float, Double, Boolean
   *   <li>Nullable group 2 (@ForyField): String, List, Set, Map
   * </ul>
   *
   * <p>In other languages, group 1 fields should be nullable, group 2 fields should be not-null.
   */
  @Data
  @ForyStruct
  static class NullableComprehensiveCompatible {
    // Base non-nullable primitive fields
    byte byteField;
    short shortField;
    int intField;
    long longField;
    float floatField;
    double doubleField;
    boolean boolField;

    // Base non-nullable boxed fields (not nullable by default in xlang)
    Integer boxedInt;
    Long boxedLong;
    Float boxedFloat;
    Double boxedDouble;
    Boolean boxedBool;

    // Base non-nullable reference fields
    String stringField;
    List<String> listField;
    Set<String> setField;
    Map<String, String> mapField;

    // Nullable group 1 - boxed types with @Nullable
    @Nullable Integer nullableInt1;

    @Nullable Long nullableLong1;

    @Nullable Float nullableFloat1;

    @Nullable Double nullableDouble1;

    @Nullable Boolean nullableBool1;

    // Nullable group 2 - reference types with @Nullable
    @Nullable String nullableString2;

    @Nullable List<String> nullableList2;

    @Nullable Set<String> nullableSet2;

    @Nullable Map<String, String> nullableMap2;
  }

  @Test(groups = "xlang", dataProvider = "enableCodegenParallel")
  public void testNullableFieldCompatibleNotNull(boolean enableCodegen) throws java.io.IOException {
    String caseName = "test_nullable_field_compatible_not_null";
    Fory fory =
        Fory.builder()
            .withXlang(true)
            .withCompatible(true)
            .withCodegen(enableCodegen)
            .withMetaCompressor(new NoOpMetaCompressor())
            .build();
    fory.register(NullableComprehensiveCompatible.class, 402);

    NullableComprehensiveCompatible obj = new NullableComprehensiveCompatible();
    // Base non-nullable primitive fields
    obj.byteField = 1;
    obj.shortField = 2;
    obj.intField = 42;
    obj.longField = 123456789L;
    obj.floatField = 1.5f;
    obj.doubleField = 2.5;
    obj.boolField = true;

    // Base non-nullable boxed fields
    obj.boxedInt = 10;
    obj.boxedLong = 20L;
    obj.boxedFloat = 1.1f;
    obj.boxedDouble = 2.2;
    obj.boxedBool = true;

    // Base non-nullable reference fields
    obj.stringField = "hello";
    obj.listField = Arrays.asList("a", "b", "c");
    obj.setField = new HashSet<>(Arrays.asList("x", "y"));
    obj.mapField = new HashMap<>();
    obj.mapField.put("key1", "value1");
    obj.mapField.put("key2", "value2");

    // Nullable group 1 - all have values
    obj.nullableInt1 = 100;
    obj.nullableLong1 = 200L;
    obj.nullableFloat1 = 1.5f;
    obj.nullableDouble1 = 2.5;
    obj.nullableBool1 = false;

    // Nullable group 2 - all have values
    obj.nullableString2 = "nullable_value";
    obj.nullableList2 = Arrays.asList("p", "q");
    obj.nullableSet2 = new HashSet<>(Arrays.asList("m", "n"));
    obj.nullableMap2 = new HashMap<>();
    obj.nullableMap2.put("nk1", "nv1");

    // First verify Java serialization works
    serDeCheck(fory, obj);

    MemoryBuffer buffer = MemoryBuffer.newHeapBuffer(1024);
    fory.serialize(buffer, obj);

    ExecutionContext ctx = prepareExecution(caseName, buffer.getBytes(0, buffer.writerIndex()));
    runPeer(ctx);

    MemoryBuffer buffer2 = readBuffer(ctx.dataFile());
    NullableComprehensiveCompatible result =
        (NullableComprehensiveCompatible) fory.deserialize(buffer2);
    Assert.assertEquals(result, obj);
  }

  @Test(groups = "xlang", dataProvider = "enableCodegenParallel")
  public void testNullableFieldCompatibleNull(boolean enableCodegen) throws java.io.IOException {
    String caseName = "test_nullable_field_compatible_null";
    Fory fory =
        Fory.builder()
            .withXlang(true)
            .withCompatible(true)
            .withCodegen(enableCodegen)
            .withMetaCompressor(new NoOpMetaCompressor())
            .build();
    fory.register(NullableComprehensiveCompatible.class, 402);

    NullableComprehensiveCompatible obj = new NullableComprehensiveCompatible();
    // Base non-nullable primitive fields - must have values
    obj.byteField = 1;
    obj.shortField = 2;
    obj.intField = 42;
    obj.longField = 123456789L;
    obj.floatField = 1.5f;
    obj.doubleField = 2.5;
    obj.boolField = true;

    // Base non-nullable boxed fields - must have values
    obj.boxedInt = 10;
    obj.boxedLong = 20L;
    obj.boxedFloat = 1.1f;
    obj.boxedDouble = 2.2;
    obj.boxedBool = true;

    // Base non-nullable reference fields - must have values
    obj.stringField = "hello";
    obj.listField = Arrays.asList("a", "b", "c");
    obj.setField = new HashSet<>(Arrays.asList("x", "y"));
    obj.mapField = new HashMap<>();
    obj.mapField.put("key1", "value1");
    obj.mapField.put("key2", "value2");

    // Nullable group 1 - all null
    obj.nullableInt1 = null;
    obj.nullableLong1 = null;
    obj.nullableFloat1 = null;
    obj.nullableDouble1 = null;
    obj.nullableBool1 = null;

    // Nullable group 2 - all null
    obj.nullableString2 = null;
    obj.nullableList2 = null;
    obj.nullableSet2 = null;
    obj.nullableMap2 = null;

    // First verify Java serialization works
    serDeCheck(fory, obj);

    MemoryBuffer buffer = MemoryBuffer.newHeapBuffer(1024);
    fory.serialize(buffer, obj);

    ExecutionContext ctx = prepareExecution(caseName, buffer.getBytes(0, buffer.writerIndex()));
    runPeer(ctx);

    MemoryBuffer buffer2 = readBuffer(ctx.dataFile());
    NullableComprehensiveCompatible result =
        (NullableComprehensiveCompatible) fory.deserialize(buffer2);

    // Build expected object: when Rust re-serializes, its non-nullable fields
    // send default values (0, false, empty) instead of null.
    // Java should receive these default values, not null.
    NullableComprehensiveCompatible expected = new NullableComprehensiveCompatible();
    // Base non-nullable fields - unchanged
    expected.byteField = obj.byteField;
    expected.shortField = obj.shortField;
    expected.intField = obj.intField;
    expected.longField = obj.longField;
    expected.floatField = obj.floatField;
    expected.doubleField = obj.doubleField;
    expected.boolField = obj.boolField;
    expected.boxedInt = obj.boxedInt;
    expected.boxedLong = obj.boxedLong;
    expected.boxedFloat = obj.boxedFloat;
    expected.boxedDouble = obj.boxedDouble;
    expected.boxedBool = obj.boxedBool;
    expected.stringField = obj.stringField;
    expected.listField = obj.listField;
    expected.setField = obj.setField;
    expected.mapField = obj.mapField;
    // Nullable group 1 - Rust's non-nullable fields send defaults
    expected.nullableInt1 = 0;
    expected.nullableLong1 = 0L;
    expected.nullableFloat1 = 0.0f;
    expected.nullableDouble1 = 0.0;
    expected.nullableBool1 = false;
    // Nullable group 2 - Rust's non-nullable fields send empty values
    expected.nullableString2 = "";
    expected.nullableList2 = new ArrayList<>();
    expected.nullableSet2 = new HashSet<>();
    expected.nullableMap2 = new HashMap<>();

    Assert.assertEquals(result, expected);
  }

  @SuppressWarnings({"unchecked", "rawtypes"})
  private void assertStringEquals(Object actual, Object expected, boolean useToString) {
    if (useToString) {
      if (expected instanceof Map) {
        Map actualMap =
            (Map)
                ((Map) actual)
                    .entrySet().stream()
                        .collect(
                            Collectors.toMap(
                                (Map.Entry e) -> e.getKey().toString(),
                                (Map.Entry e) -> e.getValue().toString()));
        Map expectedMap =
            (Map)
                ((Map) expected)
                    .entrySet().stream()
                        .collect(
                            Collectors.toMap(
                                (Map.Entry e) -> e.getKey().toString(),
                                (Map.Entry e) -> e.getValue().toString()));
        Assert.assertEquals(actualMap, expectedMap);
      } else if (expected instanceof Set) {
        Object actualSet =
            ((Set) actual).stream().map(Object::toString).collect(Collectors.toSet());
        Object expectedSet =
            ((Set) expected).stream().map(Object::toString).collect(Collectors.toSet());
        Assert.assertEquals(actualSet, expectedSet);
      } else {
        Assert.assertEquals(actual.toString(), expected.toString());
      }
    } else {
      Assert.assertEquals(actual, expected);
    }
  }

  /**
   * Assert equality with null-tolerance for cross-language tests. Go strings cannot be null, so
   * null strings become empty strings "". This method first tries direct comparison, then
   * normalizes null to empty string and compares again. Prints normalized values on mismatch.
   */
  protected void assertEqualsNullTolerant(Object actual, Object expected) {
    // First try direct comparison
    if (Objects.equals(actual, expected)) {
      return;
    }

    // Normalize and compare
    Object normalizedActual = normalizeNulls(actual);
    Object normalizedExpected = normalizeNulls(expected);

    if (!Objects.equals(normalizedActual, normalizedExpected)) {
      System.out.println("Assertion failed after null normalization:");
      System.out.println("  Expected (normalized): " + normalizedExpected);
      System.out.println("  Actual (normalized):   " + normalizedActual);
      Assert.fail(
          "Values differ even after null normalization.\n"
              + "Expected: "
              + expected
              + "\nActual: "
              + actual
              + "\nNormalized expected: "
              + normalizedExpected
              + "\nNormalized actual: "
              + normalizedActual);
    }
  }

  // ============================================================================
  // Reference Tracking Tests - Test struct field reference sharing
  // ============================================================================

  /**
   * Inner struct for reference tracking tests in SCHEMA_CONSISTENT mode (compatible=false). A
   * simple struct with id and name fields.
   */
  @Data
  @ForyStruct
  static class RefInnerSchemaConsistent {
    int id;
    String name;
  }

  /**
   * Outer struct for reference tracking tests in SCHEMA_CONSISTENT mode. Contains two fields that
   * can point to the same RefInnerSchemaConsistent instance. Both fields have ref tracking enabled.
   */
  @Data
  @ForyStruct
  static class RefOuterSchemaConsistent {
    @Nullable
    @ForyField(dynamic = ForyField.Dynamic.FALSE)
    @Ref
    RefInnerSchemaConsistent inner1;

    @Nullable
    @ForyField(dynamic = ForyField.Dynamic.FALSE)
    @Ref
    RefInnerSchemaConsistent inner2;
  }

  /**
   * Test reference tracking in SCHEMA_CONSISTENT mode (compatible=false). Creates an outer struct
   * with two fields pointing to the same inner struct instance. Verifies that after
   * serialization/deserialization across languages, both fields still reference the same object.
   */
  @Test(groups = "xlang", dataProvider = "enableCodegenParallel")
  public void testRefSchemaConsistent(boolean enableCodegen) throws java.io.IOException {
    String caseName = "test_ref_schema_consistent";
    Fory fory =
        Fory.builder()
            .withXlang(true)
            .withCompatible(false)
            .withRefTracking(true)
            .withCodegen(enableCodegen)
            .build();
    fory.register(RefInnerSchemaConsistent.class, 501);
    fory.register(RefOuterSchemaConsistent.class, 502);

    // Create inner struct
    RefInnerSchemaConsistent inner = new RefInnerSchemaConsistent();
    inner.id = 42;
    inner.name = "shared_inner";

    // Create outer struct with both fields pointing to the same inner struct
    RefOuterSchemaConsistent outer = new RefOuterSchemaConsistent();
    outer.inner1 = inner;
    outer.inner2 = inner; // Same reference as inner1

    // Verify Java serialization preserves reference identity
    byte[] javaBytes = fory.serialize(outer);
    RefOuterSchemaConsistent javaResult = (RefOuterSchemaConsistent) fory.deserialize(javaBytes);
    Assert.assertSame(
        javaResult.inner1, javaResult.inner2, "Java: inner1 and inner2 should be same object");
    Assert.assertEquals(javaResult.inner1.id, 42);
    Assert.assertEquals(javaResult.inner1.name, "shared_inner");

    MemoryBuffer buffer = MemoryBuffer.newHeapBuffer(256);
    fory.serialize(buffer, outer);

    ExecutionContext ctx = prepareExecution(caseName, buffer.getBytes(0, buffer.writerIndex()));
    runPeer(ctx);

    MemoryBuffer buffer2 = readBuffer(ctx.dataFile());
    RefOuterSchemaConsistent result = (RefOuterSchemaConsistent) fory.deserialize(buffer2);

    // Verify reference identity is preserved after cross-language round-trip
    Assert.assertSame(
        result.inner1,
        result.inner2,
        "After xlang round-trip: inner1 and inner2 should be same object");
    Assert.assertEquals(result.inner1.id, 42);
    Assert.assertEquals(result.inner1.name, "shared_inner");
  }

  /**
   * Inner struct for reference tracking tests in COMPATIBLE mode (compatible=true). A simple struct
   * with id and name fields.
   */
  @Data
  @ForyStruct
  static class RefInnerCompatible {
    int id;
    String name;
  }

  /**
   * Outer struct for reference tracking tests in COMPATIBLE mode. Contains two fields that can
   * point to the same RefInnerCompatible instance. Both fields have ref tracking enabled.
   */
  @Data
  @ForyStruct
  static class RefOuterCompatible {
    @Nullable @Ref RefInnerCompatible inner1;

    @Nullable @Ref RefInnerCompatible inner2;
  }

  /**
   * Test reference tracking in COMPATIBLE mode (compatible=true). Creates an outer struct with two
   * fields pointing to the same inner struct instance. Verifies that after
   * serialization/deserialization across languages, both fields still reference the same object.
   */
  @Test(groups = "xlang", dataProvider = "enableCodegenParallel")
  public void testRefCompatible(boolean enableCodegen) throws java.io.IOException {
    String caseName = "test_ref_compatible";
    Fory fory =
        Fory.builder()
            .withXlang(true)
            .withCompatible(true)
            .withRefTracking(true)
            .withCodegen(enableCodegen)
            .withMetaCompressor(new NoOpMetaCompressor())
            .build();
    fory.register(RefInnerCompatible.class, 503);
    fory.register(RefOuterCompatible.class, 504);

    // Create inner struct
    RefInnerCompatible inner = new RefInnerCompatible();
    inner.id = 99;
    inner.name = "compatible_shared";

    // Create outer struct with both fields pointing to the same inner struct
    RefOuterCompatible outer = new RefOuterCompatible();
    outer.inner1 = inner;
    outer.inner2 = inner; // Same reference as inner1

    // Verify Java serialization preserves reference identity
    byte[] javaBytes = fory.serialize(outer);
    RefOuterCompatible javaResult = (RefOuterCompatible) fory.deserialize(javaBytes);
    Assert.assertSame(
        javaResult.inner1, javaResult.inner2, "Java: inner1 and inner2 should be same object");
    Assert.assertEquals(javaResult.inner1.id, 99);
    Assert.assertEquals(javaResult.inner1.name, "compatible_shared");

    MemoryBuffer buffer = MemoryBuffer.newHeapBuffer(256);
    fory.serialize(buffer, outer);

    ExecutionContext ctx = prepareExecution(caseName, buffer.getBytes(0, buffer.writerIndex()));
    runPeer(ctx);

    MemoryBuffer buffer2 = readBuffer(ctx.dataFile());
    RefOuterCompatible result = (RefOuterCompatible) fory.deserialize(buffer2);

    // Verify reference identity is preserved after cross-language round-trip
    Assert.assertSame(
        result.inner1,
        result.inner2,
        "After xlang round-trip: inner1 and inner2 should be same object");
    Assert.assertEquals(result.inner1.id, 99);
    Assert.assertEquals(result.inner1.name, "compatible_shared");
  }

  // ============================================================================
  // Collection Element Reference Override Tests
  // ============================================================================

  @Data
  @ForyStruct
  static class RefOverrideElement {
    int id;
    String name;
  }

  @Data
  @ForyStruct
  static class RefOverrideContainer {
    List<@Ref(enable = false) RefOverrideElement> listField;
    Set<@Ref(enable = false) RefOverrideElement> setField;
    Map<String, @Ref(enable = false) RefOverrideElement> mapField;
  }

  @Test(groups = "xlang", dataProvider = "enableCodegenParallel")
  public void testCollectionElementRefOverride(boolean enableCodegen) throws java.io.IOException {
    String caseName = "test_collection_element_ref_override";
    Fory fory =
        Fory.builder()
            .withXlang(true)
            .withCompatible(false)
            .withRefTracking(true)
            .withCodegen(enableCodegen)
            .build();
    fory.register(RefOverrideElement.class, 701);
    fory.register(RefOverrideContainer.class, 702);

    RefOverrideElement element = new RefOverrideElement();
    element.id = 7;
    element.name = "shared_element";

    RefOverrideContainer container = new RefOverrideContainer();
    container.listField = Arrays.asList(element, element);
    container.setField = new HashSet<>(Collections.singleton(element));
    container.mapField = new HashMap<>();
    container.mapField.put("k1", element);
    container.mapField.put("k2", element);

    // Java round-trip should not preserve element identity due to @Ref(enable=false)
    byte[] javaBytes = fory.serialize(container);
    RefOverrideContainer javaResult = (RefOverrideContainer) fory.deserialize(javaBytes);
    Assert.assertNotSame(
        javaResult.listField.get(0),
        javaResult.listField.get(1),
        "Java: list elements should not share ref when disabled");
    RefOverrideElement javaSetElement = javaResult.setField.iterator().next();
    Assert.assertNotSame(
        javaResult.listField.get(0),
        javaSetElement,
        "Java: set element should not share ref with list element when disabled");
    Assert.assertNotSame(
        javaResult.mapField.get("k1"),
        javaResult.mapField.get("k2"),
        "Java: map values should not share ref when disabled");
    Assert.assertNotSame(
        javaSetElement,
        javaResult.mapField.get("k1"),
        "Java: set element should not share ref with map value when disabled");

    MemoryBuffer buffer = MemoryBuffer.newHeapBuffer(256);
    fory.serialize(buffer, container);

    ExecutionContext ctx = prepareExecution(caseName, buffer.getBytes(0, buffer.writerIndex()));
    runPeer(ctx);

    MemoryBuffer buffer2 = readBuffer(ctx.dataFile());
    RefOverrideContainer result = (RefOverrideContainer) fory.deserialize(buffer2);

    // The peer's local schema keeps default ref-tracked element semantics. The critical
    // requirement is that it must deserialize the Java payload using the ref metadata written on
    // the wire rather than its own local field metadata, then it serializes a new payload that
    // intentionally reuses one shared object across the list, set, and map.
    RefOverrideElement first = result.listField.get(0);
    RefOverrideElement setElement = result.setField.iterator().next();
    Assert.assertSame(
        result.listField.get(1), first, "After xlang round-trip: list elements should share ref");
    Assert.assertSame(
        setElement,
        first,
        "After xlang round-trip: set element should share ref with list element");
    Assert.assertSame(
        result.mapField.get("k1"),
        first,
        "After xlang round-trip: map value k1 should share ref with list element");
    Assert.assertSame(
        result.mapField.get("k2"),
        first,
        "After xlang round-trip: map value k2 should share ref with list element");
    Assert.assertSame(
        result.mapField.get("k1"),
        result.mapField.get("k2"),
        "After xlang round-trip: map values should share ref");
    Assert.assertEquals(first.id, 7);
    Assert.assertEquals(first.name, "shared_element");
  }

  @Test(groups = "xlang", dataProvider = "enableCodegenParallel")
  public void testCollectionElementRefRemoteTracking(boolean enableCodegen)
      throws java.io.IOException {
    String caseName = "test_collection_element_ref_remote_tracking";
    Fory fory =
        Fory.builder()
            .withXlang(true)
            .withCompatible(false)
            .withRefTracking(true)
            .withCodegen(enableCodegen)
            .build();
    fory.register(RefOverrideElement.class, 701);
    fory.register(RefOverrideContainer.class, 702);

    ExecutionContext ctx = prepareExecution(caseName, new byte[0]);
    runPeer(ctx);

    MemoryBuffer buffer = readBuffer(ctx.dataFile());
    RefOverrideContainer result = (RefOverrideContainer) fory.deserialize(buffer);

    // IMPORTANT: the peer intentionally writes a shared-reference payload with
    // its default local ref-tracked schema. Java reads that payload using
    // @Ref(enable=false) element annotations, but it must still reconstruct the
    // shared identity from the wire metadata instead of forcing its local
    // annotation. DO NOT remove this comment.
    RefOverrideElement first = result.listField.get(0);
    RefOverrideElement setElement = result.setField.iterator().next();
    Assert.assertSame(
        result.listField.get(1),
        first,
        "After xlang round-trip: list elements should share ref from remote metadata");
    Assert.assertSame(
        setElement,
        first,
        "After xlang round-trip: set element should share ref from remote metadata");
    Assert.assertSame(
        result.mapField.get("k1"),
        first,
        "After xlang round-trip: map value k1 should share ref with list element");
    Assert.assertSame(
        result.mapField.get("k2"),
        first,
        "After xlang round-trip: map value k2 should share ref with list element");
    Assert.assertSame(
        result.mapField.get("k1"),
        result.mapField.get("k2"),
        "After xlang round-trip: map values should share ref from remote metadata");
    Assert.assertEquals(first.id, 7);
    Assert.assertEquals(first.name, "shared_element");
  }

  // ============================================================================
  // Circular Reference Tests - Test self-referencing struct serialization
  // ============================================================================

  /**
   * Struct for circular reference tests. Contains a self-referencing field and a string field. The
   * 'selfRef' field points back to the same object, creating a circular reference. Note: Using
   * 'selfRef' instead of 'self' because 'self' is a reserved keyword in Rust.
   */
  @Data
  @ForyStruct
  static class CircularRefStruct {
    String name;

    @Nullable @Ref CircularRefStruct selfRef;
  }

  /**
   * Test circular reference in SCHEMA_CONSISTENT mode (compatible=false). Creates a struct where
   * the 'selfRef' field points back to the same object. Verifies that after
   * serialization/deserialization across languages, the circular reference is preserved.
   */
  @Test(groups = "xlang", dataProvider = "enableCodegenParallel")
  public void testCircularRefSchemaConsistent(boolean enableCodegen) throws java.io.IOException {
    String caseName = "test_circular_ref_schema_consistent";
    Fory fory =
        Fory.builder()
            .withXlang(true)
            .withCompatible(false)
            .withRefTracking(true)
            .withCodegen(enableCodegen)
            .build();
    fory.register(CircularRefStruct.class, 601);

    // Create struct with circular reference (selfRef points to itself)
    CircularRefStruct obj = new CircularRefStruct();
    obj.name = "circular_test";
    obj.selfRef = obj; // Circular reference

    // Verify Java serialization preserves circular reference
    byte[] javaBytes = fory.serialize(obj);
    CircularRefStruct javaResult = (CircularRefStruct) fory.deserialize(javaBytes);
    Assert.assertSame(javaResult, javaResult.selfRef, "Java: selfRef should point to same object");
    Assert.assertEquals(javaResult.name, "circular_test");

    MemoryBuffer buffer = MemoryBuffer.newHeapBuffer(256);
    fory.serialize(buffer, obj);

    ExecutionContext ctx = prepareExecution(caseName, buffer.getBytes(0, buffer.writerIndex()));
    runPeer(ctx);

    MemoryBuffer buffer2 = readBuffer(ctx.dataFile());
    CircularRefStruct result = (CircularRefStruct) fory.deserialize(buffer2);

    // Verify circular reference is preserved after cross-language round-trip
    Assert.assertSame(
        result, result.selfRef, "After xlang round-trip: selfRef should point to same object");
    Assert.assertEquals(result.name, "circular_test");
  }

  /**
   * Test circular reference in COMPATIBLE mode (compatible=true). Creates a struct where the
   * 'selfRef' field points back to the same object. Verifies that circular references work with
   * schema evolution support.
   */
  @Test(groups = "xlang", dataProvider = "enableCodegenParallel")
  public void testCircularRefCompatible(boolean enableCodegen) throws java.io.IOException {
    String caseName = "test_circular_ref_compatible";
    Fory fory =
        Fory.builder()
            .withXlang(true)
            .withCompatible(true)
            .withRefTracking(true)
            .withCodegen(enableCodegen)
            .withMetaCompressor(new NoOpMetaCompressor())
            .build();
    fory.register(CircularRefStruct.class, 602);

    // Create struct with circular reference (selfRef points to itself)
    CircularRefStruct obj = new CircularRefStruct();
    obj.name = "compatible_circular";
    obj.selfRef = obj; // Circular reference

    // Verify Java serialization preserves circular reference
    byte[] javaBytes = fory.serialize(obj);
    CircularRefStruct javaResult = (CircularRefStruct) fory.deserialize(javaBytes);
    Assert.assertSame(javaResult, javaResult.selfRef, "Java: selfRef should point to same object");
    Assert.assertEquals(javaResult.name, "compatible_circular");

    MemoryBuffer buffer = MemoryBuffer.newHeapBuffer(256);
    fory.serialize(buffer, obj);

    ExecutionContext ctx = prepareExecution(caseName, buffer.getBytes(0, buffer.writerIndex()));
    runPeer(ctx);

    MemoryBuffer buffer2 = readBuffer(ctx.dataFile());
    CircularRefStruct result = (CircularRefStruct) fory.deserialize(buffer2);

    // Verify circular reference is preserved after cross-language round-trip
    Assert.assertSame(
        result, result.selfRef, "After xlang round-trip: selfRef should point to same object");
    Assert.assertEquals(result.name, "compatible_circular");
  }

  /** Normalize null values to empty strings in collections and maps recursively. */
  private Object normalizeNulls(Object obj) {
    if (obj == null) {
      return "";
    }
    if (obj instanceof String) {
      return obj;
    }
    if (obj instanceof List) {
      List<?> list = (List<?>) obj;
      List<Object> normalized = new ArrayList<>(list.size());
      for (Object elem : list) {
        normalized.add(normalizeNulls(elem));
      }
      return normalized;
    }
    if (obj instanceof Set) {
      Set<?> set = (Set<?>) obj;
      Set<Object> normalized = new HashSet<>();
      for (Object elem : set) {
        normalized.add(normalizeNulls(elem));
      }
      return normalized;
    }
    if (obj instanceof Map) {
      Map<?, ?> map = (Map<?, ?>) obj;
      Map<Object, Object> normalized = new HashMap<>();
      for (Map.Entry<?, ?> entry : map.entrySet()) {
        Object key = normalizeNulls(entry.getKey());
        Object value = normalizeNulls(entry.getValue());
        normalized.put(key, value);
      }
      return normalized;
    }
    // For other objects, return as-is
    return obj;
  }

  // ==================== Unsigned Number Tests ====================

  /**
   * Test struct for unsigned number schema consistent tests. Contains all unsigned numeric types
   * with different encoding options.
   */
  @Data
  @ForyStruct
  static class UnsignedSchemaConsistent {
    // Primitive unsigned fields (use Field suffix to avoid reserved keywords in Rust/Go)
    @UInt8Type int u8Field;

    @UInt16Type int u16Field;

    @UInt32Type long u32VarField;

    @UInt32Type(encoding = Int32Encoding.FIXED)
    long u32FixedField;

    @UInt64Type(encoding = Int64Encoding.VARINT)
    long u64VarField;

    @UInt64Type(encoding = Int64Encoding.FIXED)
    long u64FixedField;

    @UInt64Type(encoding = Int64Encoding.TAGGED)
    long u64TaggedField;

    // Boxed nullable unsigned fields
    @Nullable @UInt8Type Integer u8NullableField;

    @Nullable @UInt16Type Integer u16NullableField;

    @Nullable @UInt32Type Long u32VarNullableField;

    @Nullable
    @UInt32Type(encoding = Int32Encoding.FIXED)
    Long u32FixedNullableField;

    @Nullable
    @UInt64Type(encoding = Int64Encoding.VARINT)
    Long u64VarNullableField;

    @Nullable
    @UInt64Type(encoding = Int64Encoding.FIXED)
    Long u64FixedNullableField;

    @Nullable
    @UInt64Type(encoding = Int64Encoding.TAGGED)
    Long u64TaggedNullableField;
  }

  @Data
  @ForyStruct
  static class UnsignedSchemaConsistentSimple {
    @UInt64Type(encoding = Int64Encoding.TAGGED)
    long u64Tagged;

    @Nullable
    @UInt64Type(encoding = Int64Encoding.TAGGED)
    Long u64TaggedNullable;
  }

  @Test(groups = "xlang", dataProvider = "enableCodegenParallel")
  public void testUnsignedSchemaConsistentSimple(boolean enableCodegen) throws java.io.IOException {
    String caseName = "test_unsigned_schema_consistent_simple";
    Fory fory =
        Fory.builder().withXlang(true).withCompatible(false).withCodegen(enableCodegen).build();
    fory.register(UnsignedSchemaConsistentSimple.class, 1);
    UnsignedSchemaConsistentSimple obj = new UnsignedSchemaConsistentSimple();
    obj.u64Tagged = 1000000000L; // Within tagged range
    obj.u64TaggedNullable = 500000000L; // Within tagged range
    // First verify Java serialization works
    Assert.assertEquals(xserDe(fory, obj), obj);

    MemoryBuffer buffer = MemoryBuffer.newHeapBuffer(512);
    fory.serialize(buffer, obj);
    ExecutionContext ctx = prepareExecution(caseName, buffer.getBytes(0, buffer.writerIndex()));
    runPeer(ctx);
    MemoryBuffer buffer2 = readBuffer(ctx.dataFile());
    UnsignedSchemaConsistentSimple result =
        (UnsignedSchemaConsistentSimple) fory.deserialize(buffer2);
    Assert.assertEquals(result, obj);
  }

  @Test(groups = "xlang", dataProvider = "enableCodegenParallel")
  public void testUnsignedSchemaConsistent(boolean enableCodegen) throws java.io.IOException {
    String caseName = "test_unsigned_schema_consistent";
    Fory fory =
        Fory.builder().withXlang(true).withCompatible(false).withCodegen(enableCodegen).build();
    fory.register(UnsignedSchemaConsistent.class, 501);

    UnsignedSchemaConsistent obj = new UnsignedSchemaConsistent();
    // Primitive fields
    obj.u8Field = 200;
    obj.u16Field = 60000;
    obj.u32VarField = 3000000000L;
    obj.u32FixedField = 4000000000L;
    obj.u64VarField = 10000000000L;
    obj.u64FixedField = 15000000000L;
    obj.u64TaggedField = 1000000000L; // Within tagged range

    // Nullable boxed fields with values
    obj.u8NullableField = 128;
    obj.u16NullableField = 40000;
    obj.u32VarNullableField = 2500000000L;
    obj.u32FixedNullableField = 3500000000L;
    obj.u64VarNullableField = 8000000000L;
    obj.u64FixedNullableField = 12000000000L;
    obj.u64TaggedNullableField = 500000000L;

    // First verify Java serialization works
    serDeCheck(fory, obj);

    MemoryBuffer buffer = MemoryBuffer.newHeapBuffer(512);
    fory.serialize(buffer, obj);

    byte[] javaBytes = buffer.getBytes(0, buffer.writerIndex());
    System.out.printf("Java output size: %d bytes%n", javaBytes.length);
    System.out.printf("Java output hex: %s%n", bytesToHex(javaBytes));

    ExecutionContext ctx = prepareExecution(caseName, javaBytes);
    runPeer(ctx);

    MemoryBuffer buffer2 = readBuffer(ctx.dataFile());
    byte[] goBytes = buffer2.getBytes(0, buffer2.size());
    System.out.printf("Go output size: %d bytes%n", goBytes.length);
    System.out.printf("Go output hex: %s%n", bytesToHex(goBytes));

    UnsignedSchemaConsistent result = (UnsignedSchemaConsistent) fory.deserialize(buffer2);
    Assert.assertEquals(result, obj);
  }

  private static String bytesToHex(byte[] bytes) {
    StringBuilder sb = new StringBuilder();
    for (byte b : bytes) {
      sb.append(String.format("%02x", b));
    }
    return sb.toString();
  }

  /**
   * Test struct for unsigned number schema compatible tests (Java side). Group 1: non-nullable
   * primitive fields. Group 2: nullable boxed fields with "2" suffix. Other languages flip
   * nullability: Group 1 is Optional, Group 2 is non-Optional.
   */
  @Data
  @ForyStruct
  static class UnsignedSchemaCompatible {
    // Group 1: Primitive unsigned fields (non-nullable in Java, Optional in other languages)
    @UInt8Type int u8Field1;

    @UInt16Type int u16Field1;

    @UInt32Type long u32VarField1;

    @UInt32Type(encoding = Int32Encoding.FIXED)
    long u32FixedField1;

    @UInt64Type(encoding = Int64Encoding.VARINT)
    long u64VarField1;

    @UInt64Type(encoding = Int64Encoding.FIXED)
    long u64FixedField1;

    @UInt64Type(encoding = Int64Encoding.TAGGED)
    long u64TaggedField1;

    // Group 2: Nullable boxed fields (nullable in Java, non-Optional in other languages)
    @Nullable @UInt8Type Integer u8Field2;

    @Nullable @UInt16Type Integer u16Field2;

    @Nullable @UInt32Type Long u32VarField2;

    @Nullable
    @UInt32Type(encoding = Int32Encoding.FIXED)
    Long u32FixedField2;

    @Nullable
    @UInt64Type(encoding = Int64Encoding.VARINT)
    Long u64VarField2;

    @Nullable
    @UInt64Type(encoding = Int64Encoding.FIXED)
    Long u64FixedField2;

    @Nullable
    @UInt64Type(encoding = Int64Encoding.TAGGED)
    Long u64TaggedField2;
  }

  @Test(groups = "xlang", dataProvider = "enableCodegenParallel")
  public void testUnsignedSchemaCompatible(boolean enableCodegen) throws java.io.IOException {
    String caseName = "test_unsigned_schema_compatible";
    Fory fory =
        Fory.builder()
            .withXlang(true)
            .withCompatible(true)
            .withCodegen(enableCodegen)
            .withMetaCompressor(new NoOpMetaCompressor())
            .build();
    fory.register(UnsignedSchemaCompatible.class, 502);

    UnsignedSchemaCompatible obj = new UnsignedSchemaCompatible();
    // Group 1: Primitive fields
    obj.u8Field1 = 200;
    obj.u16Field1 = 60000;
    obj.u32VarField1 = 3000000000L;
    obj.u32FixedField1 = 4000000000L;
    obj.u64VarField1 = 10000000000L;
    obj.u64FixedField1 = 15000000000L;
    obj.u64TaggedField1 = 1000000000L;

    // Group 2: Nullable boxed fields with values
    obj.u8Field2 = 128;
    obj.u16Field2 = 40000;
    obj.u32VarField2 = 2500000000L;
    obj.u32FixedField2 = 3500000000L;
    obj.u64VarField2 = 8000000000L;
    obj.u64FixedField2 = 12000000000L;
    obj.u64TaggedField2 = 500000000L;

    // First verify Java serialization works
    serDeCheck(fory, obj);

    MemoryBuffer buffer = MemoryBuffer.newHeapBuffer(1024);
    fory.serialize(buffer, obj);

    ExecutionContext ctx = prepareExecution(caseName, buffer.getBytes(0, buffer.writerIndex()));
    runPeer(ctx);

    MemoryBuffer buffer2 = readBuffer(ctx.dataFile());
    UnsignedSchemaCompatible result = (UnsignedSchemaCompatible) fory.deserialize(buffer2);
    Assert.assertEquals(result, obj);
  }
}
