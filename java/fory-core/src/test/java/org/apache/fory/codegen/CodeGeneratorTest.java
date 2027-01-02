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
import static org.testng.Assert.assertFalse;
import static org.testng.Assert.assertNotNull;
import static org.testng.Assert.assertSame;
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
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.CyclicBarrier;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.ThreadPoolExecutor;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.TimeoutException;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicReference;
import java.util.concurrent.locks.ReentrantLock;
import org.apache.fory.Fory;
import org.apache.fory.TestUtils;
import org.apache.fory.builder.ObjectCodecBuilder;
import org.apache.fory.collection.MultiKeyWeakMap;
import org.apache.fory.reflect.ReflectionUtils;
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
  private static ReentrantLock compileGraphLock;
  private static Map<CompileState, Object> compileLockOwners;
  private static Map<Thread, CompileState> blockedCompiles;

  static {
    try {
      Field field1 = CodeGenerator.class.getDeclaredField("sharedCodeGenerator");
      field1.setAccessible(true);
      sharedCodeGenerator = (WeakHashMap) field1.get(null);
      Field field2 = CodeGenerator.class.getDeclaredField("sharedCodeGenerator2");
      field2.setAccessible(true);
      sharedCodeGenerator2 = (MultiKeyWeakMap) field2.get(null);
      Field field3 = CodeGenerator.class.getDeclaredField("compileGraphLock");
      field3.setAccessible(true);
      compileGraphLock = (ReentrantLock) field3.get(null);
      Field field4 = CodeGenerator.class.getDeclaredField("blockedCompiles");
      field4.setAccessible(true);
      blockedCompiles = (Map) field4.get(null);
      Field field5 = CodeGenerator.class.getDeclaredField("compileLockOwners");
      field5.setAccessible(true);
      compileLockOwners = (Map) field5.get(null);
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

  @Test
  public void testNestedCompileCycle() throws Exception {
    // Each thread holds the lock of its own unit while generating its code, and the code
    // generation compiles the other thread's unit, as a codec builder compiles field codecs.
    CodeGenerator generator = new CodeGenerator(getClass().getClassLoader());
    String pkg = "demo.cycle2";
    CyclicBarrier barrier = new CyclicBarrier(2);
    compileConcurrently(
        generator,
        nestingUnit(generator, pkg, "A", "B", barrier),
        nestingUnit(generator, pkg, "B", "A", barrier));
  }

  @Test
  public void testNestedCompileCycleThreeThreads() throws Exception {
    CodeGenerator generator = new CodeGenerator(getClass().getClassLoader());
    String pkg = "demo.cycle3";
    CyclicBarrier barrier = new CyclicBarrier(3);
    compileConcurrently(
        generator,
        nestingUnit(generator, pkg, "A", "B", barrier),
        nestingUnit(generator, pkg, "B", "C", barrier),
        nestingUnit(generator, pkg, "C", "A", barrier));
  }

  @Test
  public void testNestedCompileCycleTwoGenerators() throws Exception {
    // Classes of two class loaders that refer to each other are compiled by two generators.
    CodeGenerator first = new CodeGenerator(getClass().getClassLoader());
    CodeGenerator second = new CodeGenerator(getClass().getClassLoader());
    String pkg = "demo.cycle2gen";
    CyclicBarrier barrier = new CyclicBarrier(2);
    ExecutorService executor = Executors.newFixedThreadPool(2, CodeGeneratorTest::daemonThread);
    try {
      Future<ClassLoader> a =
          executor.submit(() -> first.compile(nestingUnit(second, pkg, "A", "B", barrier)));
      Future<ClassLoader> b =
          executor.submit(() -> second.compile(nestingUnit(first, pkg, "B", "A", barrier)));
      try {
        assertLoads(a.get(30, TimeUnit.SECONDS), first, pkg + ".A");
        assertLoads(b.get(30, TimeUnit.SECONDS), second, pkg + ".B");
      } catch (TimeoutException e) {
        throw new AssertionError("Nested compiles in different threads deadlocked", e);
      }
      assertNoCompileLockOwner(first);
      assertNoCompileLockOwner(second);
    } finally {
      executor.shutdownNow();
    }
  }

  @Test
  public void testNestedCompileWait() throws Exception {
    CodeGenerator generator = new CodeGenerator(getClass().getClassLoader());
    String pkg = "demo.shared";
    AtomicInteger sharedCodeGenerations = new AtomicInteger();
    CountDownLatch sharedStarted = new CountDownLatch(1);
    CountDownLatch releaseShared = new CountDownLatch(1);
    CompileUnit shared =
        new CompileUnit(
            pkg,
            "Shared",
            () -> {
              sharedCodeGenerations.incrementAndGet();
              sharedStarted.countDown();
              await(releaseShared);
              return emptyClassCode(pkg, "Shared");
            });
    CompileUnit sharedCopy =
        new CompileUnit(
            pkg,
            "Shared",
            () -> {
              sharedCodeGenerations.incrementAndGet();
              return emptyClassCode(pkg, "Shared");
            });
    CompileUnit first = nestingUnit(generator, pkg, "First", shared);
    CompileUnit second = nestingUnit(generator, pkg, "Second", sharedCopy);
    ExecutorService executor = Executors.newFixedThreadPool(2, CodeGeneratorTest::daemonThread);
    try {
      Future<ClassLoader> firstResult = executor.submit(() -> generator.compile(first));
      await(sharedStarted);
      AtomicReference<Thread> secondThread = new AtomicReference<>();
      Future<ClassLoader> secondResult =
          executor.submit(
              () -> {
                secondThread.set(Thread.currentThread());
                return generator.compile(second);
              });
      // The second thread must wait for the first one to finish `Shared`, not compile it again.
      awaitWaiting(secondThread);
      assertFalse(secondResult.isDone());
      releaseShared.countDown();
      assertLoads(firstResult.get(30, TimeUnit.SECONDS), generator, pkg + ".First");
      assertLoads(secondResult.get(30, TimeUnit.SECONDS), generator, pkg + ".Second");
      assertEquals(sharedCodeGenerations.get(), 1);
      assertNoCompileLockOwner(generator);
    } finally {
      releaseShared.countDown();
      executor.shutdownNow();
    }
  }

  @Test
  public void testCustomCallbackCompileWait() throws Exception {
    CodeGenerator generator = new CodeGenerator(getClass().getClassLoader());
    String pkg = "demo.callback";
    AtomicInteger callbackCalls = new AtomicInteger();
    CountDownLatch started = new CountDownLatch(1);
    CountDownLatch release = new CountDownLatch(1);
    CompileUnit unit =
        new CompileUnit(
            pkg,
            "A",
            () -> {
              started.countDown();
              await(release);
              return emptyClassCode(pkg, "A");
            });
    ExecutorService executor = Executors.newFixedThreadPool(2, CodeGeneratorTest::daemonThread);
    try {
      Future<ClassLoader> first =
          executor.submit(
              () ->
                  generator.compile(
                      Collections.singletonList(unit),
                      state -> {
                        callbackCalls.incrementAndGet();
                        state.lock.lock();
                      }));
      await(started);
      AtomicReference<Thread> secondThread = new AtomicReference<>();
      Future<ClassLoader> second =
          executor.submit(
              () -> {
                secondThread.set(Thread.currentThread());
                return generator.compile(new CompileUnit(pkg, "A", emptyClassCode(pkg, "A")));
              });
      awaitWaiting(secondThread);
      assertFalse(second.isDone());
      release.countDown();
      assertLoads(first.get(30, TimeUnit.SECONDS), generator, pkg + ".A");
      assertLoads(second.get(30, TimeUnit.SECONDS), generator, pkg + ".A");
      assertEquals(callbackCalls.get(), 1);
      assertNoCompileLockOwner(generator);
    } finally {
      release.countDown();
      executor.shutdownNow();
    }
  }

  @Test
  public void testReentrantCompile() throws Exception {
    CodeGenerator generator = new CodeGenerator(getClass().getClassLoader());
    String pkg = "demo.reentrant";
    AtomicReference<Thread> ownerAfterNestedCompile = new AtomicReference<>();
    CompileUnit unit =
        new CompileUnit(
            pkg,
            "A",
            () -> {
              generator.compile(new CompileUnit(pkg, "A", emptyClassCode(pkg, "A")));
              ownerAfterNestedCompile.set(compileLockOwner(compileState(generator, pkg + ".A")));
              return emptyClassCode(pkg, "A");
            });
    assertLoads(generator.compile(unit), generator, pkg + ".A");
    assertSame(ownerAfterNestedCompile.get(), Thread.currentThread());
    assertNoCompileLockOwner(generator);
  }

  private static CompileState compileState(CodeGenerator generator, String className) {
    return compileStates(generator).get(className);
  }

  private static Map<String, CompileState> compileStates(CodeGenerator generator) {
    return (Map<String, CompileState>)
        ReflectionUtils.getObjectFieldValue(generator, "parallelCompileState");
  }

  private static Thread compileLockOwner(CompileState state) {
    compileGraphLock.lock();
    try {
      Object owner = compileLockOwners.get(state);
      return owner == null ? null : (Thread) ReflectionUtils.getObjectFieldValue(owner, "thread");
    } finally {
      compileGraphLock.unlock();
    }
  }

  /** No thread may stay recorded as holding or waiting for a compile lock after compiling. */
  private static void assertNoCompileLockOwner(CodeGenerator generator) {
    compileGraphLock.lock();
    try {
      for (CompileState state : compileStates(generator).values()) {
        assertFalse(compileLockOwners.containsKey(state));
        assertFalse(blockedCompiles.containsValue(state));
      }
    } finally {
      compileGraphLock.unlock();
    }
  }

  private static String emptyClassCode(String pkg, String name) {
    return "package " + pkg + ";\npublic class " + name + " {}";
  }

  /**
   * Returns a unit whose code generation first compiles a unit of class {@code nested}. The barrier
   * makes every thread hold its own unit's lock before any of them compiles the nested one.
   */
  private static CompileUnit nestingUnit(
      CodeGenerator generator, String pkg, String name, String nested, CyclicBarrier barrier) {
    return new CompileUnit(
        pkg,
        name,
        () -> {
          try {
            barrier.await(30, TimeUnit.SECONDS);
          } catch (Exception e) {
            throw new RuntimeException(e);
          }
          generator.compile(new CompileUnit(pkg, nested, emptyClassCode(pkg, nested)));
          return emptyClassCode(pkg, name);
        });
  }

  private static CompileUnit nestingUnit(
      CodeGenerator generator, String pkg, String name, CompileUnit nested) {
    return new CompileUnit(
        pkg,
        name,
        () -> {
          generator.compile(nested);
          return emptyClassCode(pkg, name);
        });
  }

  private static void compileConcurrently(CodeGenerator generator, CompileUnit... units)
      throws Exception {
    ExecutorService executor =
        Executors.newFixedThreadPool(units.length, CodeGeneratorTest::daemonThread);
    try {
      List<Future<ClassLoader>> results = new ArrayList<>();
      for (CompileUnit unit : units) {
        results.add(executor.submit(() -> generator.compile(unit)));
      }
      for (int i = 0; i < units.length; i++) {
        ClassLoader loader;
        try {
          loader = results.get(i).get(30, TimeUnit.SECONDS);
        } catch (TimeoutException e) {
          throw new AssertionError("Nested compiles in different threads deadlocked", e);
        }
        assertLoads(loader, generator, units[i].getQualifiedClassName());
      }
      assertNoCompileLockOwner(generator);
    } finally {
      executor.shutdownNow();
    }
  }

  private static void assertLoads(ClassLoader loader, CodeGenerator generator, String className)
      throws ClassNotFoundException {
    assertSame(
        loader.loadClass(className), generator.getClassLoader().loadClass(className), className);
  }

  private static void await(CountDownLatch latch) {
    try {
      assertTrue(latch.await(30, TimeUnit.SECONDS));
    } catch (InterruptedException e) {
      throw new RuntimeException(e);
    }
  }

  private static void awaitWaiting(AtomicReference<Thread> thread) throws InterruptedException {
    long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(30);
    while (thread.get() == null || thread.get().getState() != Thread.State.WAITING) {
      assertTrue(System.nanoTime() < deadline, "compile did not wait");
      Thread.sleep(1);
    }
  }

  private static Thread daemonThread(Runnable runnable) {
    Thread thread = new Thread(runnable);
    thread.setDaemon(true);
    return thread;
  }
}
