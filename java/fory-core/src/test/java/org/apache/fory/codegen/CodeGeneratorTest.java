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

package org.apache.fory.codegen;

import static org.testng.Assert.assertEquals;
import static org.testng.Assert.assertNotNull;
import static org.testng.Assert.assertTrue;
import static org.testng.Assert.expectThrows;

import java.lang.reflect.Field;
import java.lang.reflect.InvocationTargetException;
import java.lang.reflect.Method;
import java.net.URLClassLoader;
import java.util.ArrayList;
import java.util.Collections;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.WeakHashMap;
import java.util.concurrent.Callable;
import java.util.concurrent.CyclicBarrier;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.ThreadPoolExecutor;
import java.util.concurrent.TimeUnit;
import org.apache.fory.Fory;
import org.apache.fory.TestUtils;
import org.apache.fory.builder.ObjectCodecBuilder;
import org.apache.fory.collection.MultiKeyWeakMap;
import org.apache.fory.test.bean.Foo;
import org.apache.fory.util.ClassLoaderUtils;
import org.apache.fory.util.ClassLoaderUtils.ByteArrayClassLoader;
import org.apache.fory.util.ClassLoaderUtils.ForyJarClassLoader;
import org.apache.fory.util.DelayedRef;
import org.testng.Assert;
import org.testng.annotations.Test;

@SuppressWarnings({"rawtypes", "unchecked"})
public class CodeGeneratorTest {
  @Test
  public void indentation() {
    Assert.assertEquals(CodeGenerator.indent(null, 2), "");
    Assert.assertEquals(CodeGenerator.alignIndent(null, 2), "");
    Assert.assertEquals(CodeGenerator.indent("first", 2), "  first");
    Assert.assertEquals(CodeGenerator.alignIndent("first", 2), "first");
    Assert.assertEquals(CodeGenerator.indent("first\n", 2), "  first\n");
    Assert.assertEquals(CodeGenerator.alignIndent("first\n\n", 2), "first\n\n");
    Assert.assertEquals(CodeGenerator.indent("first\n\nlast\n\n", 2), "  first\n  \n  last\n");
    Assert.assertEquals(CodeGenerator.alignIndent("first\n\nlast\n\n", 2), "first\n  \n  last\n");
    Assert.assertEquals(CodeGenerator.indent("\nlast", 2), "  \n  last");
    Assert.assertEquals(CodeGenerator.alignIndent("\nlast", 2), "\n  last");
    Assert.assertEquals(CodeGenerator.indent("first\nlast", 0), "first\nlast");
    Assert.assertEquals(CodeGenerator.alignIndent("first\nlast", 0), "first\nlast");
    Assert.assertEquals(CodeGenerator.indent("first\r\nlast", 2), "  first\r\n  last");
  }

  private static WeakHashMap<ClassLoader, DelayedRef<CodeGenerator>> sharedCodeGenerator;
  private static MultiKeyWeakMap<DelayedRef<CodeGenerator>> sharedCodeGenerator2;

  static {
    try {
      Field field1 = CodeGenerator.class.getDeclaredField("sharedCodeGenerator");
      field1.setAccessible(true);
      sharedCodeGenerator = (WeakHashMap) field1.get(null);
      Field field2 = CodeGenerator.class.getDeclaredField("sharedCodeGenerator2");
      field2.setAccessible(true);
      sharedCodeGenerator2 = (MultiKeyWeakMap) field2.get(null);
    } catch (IllegalAccessException | NoSuchFieldException e) {
      throw new RuntimeException(e);
    }
  }

  /** Loads Fory in its own classloader, so the test does not change the shared compiler pool. */
  @Test
  public void testCompilationThreadPoolSize() throws Exception {
    try (URLClassLoader isolate =
        new URLClassLoader(
            TestUtils.forkClassPathUrls(), ClassLoader.getSystemClassLoader().getParent())) {
      Class<?> codeGenerator = isolate.loadClass(CodeGenerator.class.getName());
      Method setSize = codeGenerator.getMethod("seMaxCompilationThreadPoolSize", int.class);
      InvocationTargetException e =
          expectThrows(InvocationTargetException.class, () -> setSize.invoke(null, 0));
      assertTrue(e.getCause() instanceof IllegalArgumentException);
      int presetSize = Math.max(1, Runtime.getRuntime().availableProcessors() / 2) + 1;
      setSize.invoke(null, presetSize);
      ThreadPoolExecutor pool =
          (ThreadPoolExecutor) codeGenerator.getMethod("getCompilationService").invoke(null);
      try {
        assertEquals(pool.getCorePoolSize(), presetSize);
        assertEquals(pool.getMaximumPoolSize(), presetSize);
        for (int size : new int[] {pool.getMaximumPoolSize() + 2, 1}) {
          setSize.invoke(null, size);
          assertEquals(pool.getCorePoolSize(), size);
          assertEquals(pool.getMaximumPoolSize(), size);
        }
      } finally {
        pool.shutdownNow();
      }
    }
  }

  @Test
  public void testGetSharedCodeGenerator() {
    CodeGenerator.getSharedCodeGenerator(getClass().getClassLoader());
    System.gc();
    assertNotNull(sharedCodeGenerator.get(getClass().getClassLoader()).get());
    CodeGenerator.getSharedCodeGenerator(getClass().getClassLoader(), Fory.class.getClassLoader());
    System.gc();
    assertNotNull(
        sharedCodeGenerator2
            .get(new Object[] {getClass().getClassLoader(), Fory.class.getClassLoader()})
            .get());
    CodeGenerator.getSharedCodeGenerator(
        ForyJarClassLoader.getInstance(), getClass().getClassLoader());
    System.gc();
    assertNotNull(
        sharedCodeGenerator2
            .get(new Object[] {ForyJarClassLoader.getInstance(), getClass().getClassLoader()})
            .get());
  }

  @Test
  public void testConcurrentFirstCompilation() throws Exception {
    int callers = 16;
    ExecutorService executor = Executors.newFixedThreadPool(callers);
    try {
      for (int round = 0; round < 100; round++) {
        CodeGenerator generator = new CodeGenerator(getClass().getClassLoader());
        CyclicBarrier start = new CyclicBarrier(callers);
        List<Callable<ClassLoader>> tasks = new ArrayList<>();
        for (int i = 0; i < callers; i++) {
          // Race both independent compilations and callers sharing the same compile result.
          String name = "Generated" + i % 4;
          CompileUnit unit =
              new CompileUnit("demo", name, "package demo; public class " + name + " {}");
          tasks.add(
              () -> {
                start.await(10, TimeUnit.SECONDS);
                ClassLoader loader = generator.compile(unit);
                Assert.assertSame(
                    loader.loadClass(unit.getQualifiedClassName()).getClassLoader(), loader);
                return loader;
              });
        }
        for (Future<ClassLoader> result : executor.invokeAll(tasks, 30, TimeUnit.SECONDS)) {
          Assert.assertSame(result.get(), generator.getClassLoader());
        }
      }
    } finally {
      executor.shutdownNow();
      assertTrue(executor.awaitTermination(30, TimeUnit.SECONDS));
    }
  }

  @Test
  public void tryDuplicateCompileConcurrent() throws Exception {
    ExecutorService executor = Executors.newFixedThreadPool(10);
    ByteArrayClassLoader loader = new ByteArrayClassLoader(new HashMap<>());
    try {
      Callable<ClassLoader> compile = () -> tryDuplicateCompile(loader);
      for (Future<ClassLoader> result :
          executor.invokeAll(Collections.nCopies(1000, compile), 30, TimeUnit.SECONDS)) {
        Assert.assertSame(result.get(), loader);
      }
    } finally {
      executor.shutdownNow();
      assertTrue(executor.awaitTermination(30, TimeUnit.SECONDS));
    }
  }

  @Test
  public void tryDuplicateCompile() {
    tryDuplicateCompile(new ByteArrayClassLoader(new HashMap<>()));
  }

  public ClassLoader tryDuplicateCompile(ClassLoader loader) {
    CodeGenerator codeGenerator = CodeGenerator.getSharedCodeGenerator(loader);
    ObjectCodecBuilder codecBuilder =
        new ObjectCodecBuilder(
            Foo.class,
            Fory.builder()
                .withXlang(false)
                .requireClassRegistration(false)
                .withCompatible(false)
                .build());
    CompileUnit compileUnit =
        new CompileUnit(
            Foo.class.getPackage().getName(),
            codecBuilder.codecClassName(Foo.class),
            codecBuilder::genCode);
    ClassLoader loader1 = codeGenerator.compile(compileUnit);
    ClassLoader loader2 = codeGenerator.compile(compileUnit);
    Assert.assertSame(loader1, loader2);
    return loader1;
  }

  @Test
  public void tryDefineClassesInClassLoader() {
    ByteArrayClassLoader loader = new ByteArrayClassLoader(new HashMap<>());
    ObjectCodecBuilder codecBuilder =
        new ObjectCodecBuilder(
            Foo.class,
            Fory.builder()
                .withXlang(false)
                .requireClassRegistration(false)
                .withCompatible(false)
                .build());
    CompileUnit compileUnit =
        new CompileUnit(
            Foo.class.getPackage().getName(),
            codecBuilder.codecClassName(Foo.class),
            codecBuilder::genCode);
    Map<String, byte[]> byteCodeMap = JaninoUtils.toBytecode(loader, compileUnit);
    byte[] byteCodes = byteCodeMap.get(CodeGenerator.classFilepath(compileUnit));
    Assert.assertNotNull(
        ClassLoaderUtils.tryDefineClassesInClassLoader(
            CodeGenerator.fullClassName(compileUnit), null, loader, byteCodes));
    Assert.assertNull(
        ClassLoaderUtils.tryDefineClassesInClassLoader(
            CodeGenerator.fullClassName(compileUnit), null, loader, byteCodes));
  }

  @Test
  public void classFilepath() {
    String p =
        CodeGenerator.classFilepath(
            new CompileUnit(Foo.class.getPackage().getName(), Foo.class.getSimpleName(), ""));
    Assert.assertEquals(
        p,
        String.format(
            "%s/%s.class",
            Foo.class.getPackage().getName().replace(".", "/"), Foo.class.getSimpleName()));
  }

  @Test
  public void fullClassName() {
    CompileUnit unit =
        new CompileUnit(Foo.class.getPackage().getName(), Foo.class.getSimpleName(), "");
    Assert.assertEquals(CodeGenerator.fullClassName(unit), Foo.class.getName());
  }

  @Test
  public void testCompile() throws Exception {
    CodeGenerator codeGenerator = CodeGenerator.getSharedCodeGenerator(getClass().getClassLoader());
    CompileUnit unit1 =
        new CompileUnit(
            "demo.pkg1",
            "A",
            (""
                + "package demo.pkg1;\n"
                + "public class A {\n"
                + "  public static String hello() { return \"HELLO\"; }\n"
                + "}"));
    ClassLoader classLoader = codeGenerator.compile(unit1);
    Assert.assertEquals(classLoader.loadClass("demo.pkg1.A").getSimpleName(), "A");
    Assert.assertNotEquals(classLoader, getClass().getClassLoader());
    Assert.assertEquals(classLoader.getClass(), ClassLoaderUtils.ByteArrayClassLoader.class);
  }

  @Test
  public void testMultiCompile() throws Exception {
    CodeGenerator codeGenerator = new CodeGenerator(getClass().getClassLoader());
    CompileUnit unit1 =
        new CompileUnit(
            "demo.pkg1",
            "A",
            (""
                + "package demo.pkg1;\n"
                + "import demo.pkg2.*;\n"
                + "public class A {\n"
                + "  public static String main() { return B.hello(); }\n"
                + "  public static String hello() { return \"HELLO\"; }\n"
                + "}"));
    CompileUnit unit2 =
        new CompileUnit(
            "demo.pkg2",
            "B",
            (""
                + "package demo.pkg2;\n"
                + "import demo.pkg1.*;\n"
                + "public class B {\n"
                + "  public static String hello() { return A.hello(); }\n"
                + "}"));
    ClassLoader classLoader = codeGenerator.compile(unit1, unit2);
    Assert.assertEquals(
        "HELLO", classLoader.loadClass("demo.pkg1.A").getMethod("main").invoke(null));
    ClassLoader classLoader2 = codeGenerator.compile(unit1, unit2);
    Assert.assertSame(classLoader, classLoader2);
  }
}
