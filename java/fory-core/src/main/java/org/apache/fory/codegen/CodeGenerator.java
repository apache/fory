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

import java.util.ArrayList;
import java.util.Arrays;
import java.util.HashMap;
import java.util.HashSet;
import java.util.IdentityHashMap;
import java.util.List;
import java.util.Map;
import java.util.StringJoiner;
import java.util.WeakHashMap;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.LinkedBlockingQueue;
import java.util.concurrent.ThreadPoolExecutor;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.locks.Condition;
import java.util.concurrent.locks.ReentrantLock;
import org.apache.fory.annotation.Internal;
import org.apache.fory.builder.AccessorHelper;
import org.apache.fory.builder.Generated;
import org.apache.fory.collection.Collections;
import org.apache.fory.collection.MultiKeyWeakMap;
import org.apache.fory.logging.Logger;
import org.apache.fory.logging.LoggerFactory;
import org.apache.fory.platform.AndroidSupport;
import org.apache.fory.platform.GraalvmSupport;
import org.apache.fory.reflect.ReflectionUtils;
import org.apache.fory.util.ClassLoaderUtils;
import org.apache.fory.util.ClassLoaderUtils.ByteArrayClassLoader;
import org.apache.fory.util.DelayedRef;
import org.apache.fory.util.Preconditions;
import org.apache.fory.util.StringUtils;
import org.apache.fory.util.concurrency.DirectExecutorService;
import org.apache.fory.util.concurrency.ForyJitCompilerThreadFactory;

/**
 * Code generator will take a list of {@link CompileUnit} and compile it into a list of classes.
 *
 * <p>The compilation will be executed in a thread-pool parallel for speed.
 */
public class CodeGenerator {
  private static final Logger LOG = LoggerFactory.getLogger(CodeGenerator.class);

  private static final String CODE_DIR_KEY = "FORY_CODE_DIR";
  private static final String DELETE_CODE_ON_EXIT_KEY = "FORY_DELETE_CODE_ON_EXIT";

  // This is the default value of HugeMethodLimit in the OpenJDK HotSpot JVM,
  // beyond which methods will be rejected from JIT compilation
  static final int DEFAULT_JVM_HUGE_METHOD_LIMIT = 8000;

  static final int DEFAULT_JVM_INLINE_METHOD_LIMIT = 325;

  // The max valid length of method parameters in JVM.
  static final int MAX_JVM_METHOD_PARAMS_LENGTH = 255;

  // FIXME The classloaders will only be reclaimed when the generated class are not be referenced.
  // FIXME CodeGenerator may reference to classloader, thus cause circular reference, neither can
  //  be gc.
  private static final WeakHashMap<ClassLoader, DelayedRef<CodeGenerator>> sharedCodeGenerator =
      new WeakHashMap<>();
  private static final MultiKeyWeakMap<DelayedRef<CodeGenerator>> sharedCodeGenerator2 =
      new MultiKeyWeakMap<>();

  // Guards `compileLockOwners` and `blockedCompiles`. The wait-for graph is JVM-wide: a thread can
  // hold compile locks of generators for different class loaders.
  private static final ReentrantLock compileGraphLock = new ReentrantLock();
  // Signalled whenever a compile state is unlocked.
  private static final Condition compileStateUnlocked = compileGraphLock.newCondition();
  // Compile states locked through `lock(CompileState)`, mapped to the thread holding them.
  private static final Map<CompileState, CompileLockOwner> compileLockOwners =
      new IdentityHashMap<>();
  // Threads waiting for the lock of a compile state, mapped to that state. With
  // `compileLockOwners`, this is the wait-for graph of the compile locks.
  private static final Map<Thread, CompileState> blockedCompiles = new HashMap<>();

  // use this package when bean class name starts with java.
  private static final String FALLBACK_PACKAGE = Generated.class.getPackage().getName();
  public static final boolean ENABLE_FORY_GENERATED_CLASS_UNIQUE_ID;
  // Zero selects a default from the CPU count when the pool is created. This class is initialized
  // at native-image build time, so a static initializer would size the pool for the build machine.
  private static int maxPoolSize;
  private static ExecutorService compilationExecutorService;

  static {
    boolean useUniqueId = StringUtils.isBlank(CodeGenerator.getCodeDir());
    String flagValue =
        System.getProperty(
            "fory.enable_fory_generated_class_unique_id",
            System.getenv("ENABLE_FORY_GENERATED_CLASS_UNIQUE_ID"));
    if (flagValue != null) {
      useUniqueId = "true".equals(flagValue);
    }
    ENABLE_FORY_GENERATED_CLASS_UNIQUE_ID = useUniqueId;
  }

  private ClassLoader classLoader;
  private final Object classLoaderLock;
  private final ConcurrentHashMap<String, CompileState> parallelCompileState;
  private final ConcurrentHashMap<String, DefineState> parallelDefineStatusLock;

  public CodeGenerator(ClassLoader classLoader) {
    Preconditions.checkNotNull(classLoader);
    this.classLoader = classLoader;
    parallelCompileState = new ConcurrentHashMap<>();
    parallelDefineStatusLock = new ConcurrentHashMap<>();
    classLoaderLock = new Object();
  }

  /** Compiles one unit and installs its verified direct invocation bridges before publication. */
  @Internal
  public ClassLoader compileDirect(CompileUnit unit, JaninoUtils.DirectInvocation... invocations) {
    return compile(
        Arrays.asList(unit), compileState -> compileState.lock.lock(), unit, invocations);
  }

  /**
   * Compile code, return as a new classloader. If the class of a compilation unit already exists in
   * previous classloader, skip the corresponding compilation unit.
   *
   * @param units compile units
   */
  public ClassLoader compile(CompileUnit... units) {
    return compile(Arrays.asList(units), null, null, null);
  }

  public ClassLoader compile(List<CompileUnit> units, CompileCallback callback) {
    return compile(units, callback, null, null);
  }

  // A null callback locks the compile state with `lock(CompileState)`.
  private ClassLoader compile(
      List<CompileUnit> units,
      CompileCallback callback,
      CompileUnit directUnit,
      JaninoUtils.DirectInvocation[] invocations) {
    checkRuntimeCodegenSupported();
    List<CompileUnit> compileUnits = new ArrayList<>();
    ClassLoader parentClassLoader;
    // Note: avoid deadlock between classloader lock, compiler lock,
    // jit lock and class-def lock.
    synchronized (classLoaderLock) { // protect classLoader.
      for (CompileUnit unit : units) {
        if (!classExists(classLoader, unit.getQualifiedClassName())) {
          compileUnits.add(unit);
        }
      }
      if (compileUnits.isEmpty()) {
        return classLoader;
      }
      parentClassLoader = classLoader;
    }
    CompileState compileState = getCompileState(compileUnits);
    if (callback != null) {
      callback.lock(compileState);
    } else if (!lock(compileState)) {
      // Generating a codec compiles the codecs of the classes it refers to, and classes can refer
      // to each other. The thread holding these units waits for a unit this thread holds, so
      // waiting here would deadlock. Compile them in this thread too; `defineClasses` keeps the
      // first definition of each class.
      return defineClasses(toBytecode(parentClassLoader, compileUnits, directUnit, invocations));
    }
    Map<String, byte[]> classes;
    if (compileState.finished) {
      classes = compileState.result;
      unlock(compileState, callback);
    } else {
      try {
        classes = toBytecode(parentClassLoader, compileUnits, directUnit, invocations);
        compileState.result = classes;
        compileState.finished = true;
      } finally {
        unlock(compileState, callback);
      }
    }
    return defineClasses(classes);
  }

  private static Map<String, byte[]> toBytecode(
      ClassLoader parentClassLoader,
      List<CompileUnit> compileUnits,
      CompileUnit directUnit,
      JaninoUtils.DirectInvocation[] invocations) {
    Map<String, byte[]> classes =
        JaninoUtils.toBytecode(parentClassLoader, compileUnits.toArray(new CompileUnit[0]));
    if (directUnit != null && invocations.length != 0) {
      String classFile = directUnit.getQualifiedClassName().replace('.', '/') + ".class";
      byte[] bytecode = classes.get(classFile);
      if (bytecode == null) {
        throw new CodegenException("Missing generated direct invocation class " + classFile);
      }
      classes.put(classFile, JaninoUtils.installDirectInvocations(bytecode, invocations));
    }
    return classes;
  }

  /**
   * Locks {@code state} unless waiting for it would deadlock. Code generation runs while the unit's
   * lock is held and may compile other units, so a thread can wait for one unit while holding
   * another. Returns false if the thread holding {@code state} waits, directly or through other
   * threads, for a unit the current thread holds.
   */
  private static boolean lock(CompileState state) {
    Thread current = Thread.currentThread();
    compileGraphLock.lock();
    try {
      while (!state.lock.tryLock()) {
        // Follow the owner, the state it waits for, that state's owner, and so on. Every step
        // after the first passes a blocked thread, so a longer walk is a cycle without this thread.
        CompileLockOwner owner = compileLockOwners.get(state);
        for (int i = 0; owner != null && i <= blockedCompiles.size(); i++) {
          if (owner.thread == current) {
            return false;
          }
          CompileState waitedState = blockedCompiles.get(owner.thread);
          owner = waitedState == null ? null : compileLockOwners.get(waitedState);
        }
        blockedCompiles.put(current, state);
        try {
          compileStateUnlocked.awaitUninterruptibly();
        } finally {
          blockedCompiles.remove(current);
        }
      }
      CompileLockOwner owner = compileLockOwners.get(state);
      if (owner == null) {
        compileLockOwners.put(state, new CompileLockOwner(current));
      } else {
        owner.holdCount++;
      }
      return true;
    } finally {
      compileGraphLock.unlock();
    }
  }

  private static void unlock(CompileState state, CompileCallback callback) {
    compileGraphLock.lock();
    try {
      if (callback == null && --compileLockOwners.get(state).holdCount == 0) {
        compileLockOwners.remove(state);
      }
      state.lock.unlock();
      compileStateUnlocked.signalAll();
    } finally {
      compileGraphLock.unlock();
    }
  }

  private static final class CompileLockOwner {
    final Thread thread;
    int holdCount = 1;

    CompileLockOwner(Thread thread) {
      this.thread = thread;
    }
  }

  /**
   * Define classes in classloader, create a new classloader if classes can' be loaded into previous
   * classloader.
   */
  private ClassLoader defineClasses(Map<String, byte[]> classes) {
    if (classes.isEmpty()) {
      return getClassLoader();
    }
    ClassLoader resultClassLoader = null;
    boolean isByteArrayClassLoader;
    synchronized (classLoaderLock) {
      isByteArrayClassLoader = classLoader instanceof ByteArrayClassLoader;
      if (isByteArrayClassLoader) {
        resultClassLoader = classLoader;
      }
    }
    if (isByteArrayClassLoader) {
      for (Map.Entry<String, byte[]> entry : classes.entrySet()) {
        String className = fullClassNameFromClassFilePath(entry.getKey());
        DefineState defineState = getDefineState(className);
        // Avoid multi-compile unit classes define operation collision with single compile unit.
        if (!defineState.defined) { // class not defined yet.
          synchronized (defineState.lock) {
            if (!defineState.defined) { // class not defined yet.
              // Even if multiple compile unit is inter-dependent, they can still be defined
              // separately.
              ((ByteArrayClassLoader) (resultClassLoader))
                  .defineClassPublic(className, entry.getValue());
              defineState.defined = true;
            }
          }
        }
      }
    } else {
      synchronized (classLoaderLock) {
        ByteArrayClassLoader bytesClassLoader = new ByteArrayClassLoader(classes, classLoader);
        for (String k : classes.keySet()) {
          String className = fullClassNameFromClassFilePath(k);
          DefineState defineState = getDefineState(className);
          defineState.defined = true; // avoid duplicate def throws LinkError.
        }
        // Set up a class loader that finds and defined the generated classes.
        classLoader = bytesClassLoader;
        resultClassLoader = bytesClassLoader;
      }
    }
    return resultClassLoader;
  }

  public CompletableFuture<Class<?>[]> asyncCompile(CompileUnit... compileUnits) {
    checkRuntimeCodegenSupported();
    ExecutorService executorService = getCompilationService();
    return CompletableFuture.supplyAsync(
        () -> {
          ClassLoader loader = compile(compileUnits);
          return Arrays.stream(compileUnits)
              .map(
                  compileUnit -> {
                    try {
                      return (Class<?>) loader.loadClass(compileUnit.getQualifiedClassName());
                    } catch (ClassNotFoundException e) {
                      throw new IllegalStateException(
                          "Impossible because we just compiled class", e);
                    }
                  })
              .toArray(Class<?>[]::new);
        },
        executorService);
  }

  private static void checkRuntimeCodegenSupported() {
    if (AndroidSupport.IS_ANDROID) {
      throw new UnsupportedOperationException(
          "Fory runtime code generation is unsupported on Android; "
              + "interpreter serializers must be used.");
    }
  }

  /**
   * Sets the thread count of the compiler pool that runs async compilation and descriptor warm-up.
   * The default is half the available processors, at least 1. A call after the pool exists resizes
   * it: extra threads exit when they finish their current task.
   *
   * @param maxCompilationThreadPoolSize thread count, at least 1
   */
  public static synchronized void seMaxCompilationThreadPoolSize(int maxCompilationThreadPoolSize) {
    Preconditions.checkArgument(
        maxCompilationThreadPoolSize >= 1,
        "Compilation thread pool size must be at least 1: " + maxCompilationThreadPoolSize);
    if (compilationExecutorService instanceof ThreadPoolExecutor) {
      ThreadPoolExecutor executor = (ThreadPoolExecutor) compilationExecutorService;
      // ThreadPoolExecutor requires core <= max after each setter call.
      if (maxCompilationThreadPoolSize > executor.getMaximumPoolSize()) {
        executor.setMaximumPoolSize(maxCompilationThreadPoolSize);
        executor.setCorePoolSize(maxCompilationThreadPoolSize);
      } else {
        executor.setCorePoolSize(maxCompilationThreadPoolSize);
        executor.setMaximumPoolSize(maxCompilationThreadPoolSize);
      }
    }
    maxPoolSize = maxCompilationThreadPoolSize;
  }

  public static synchronized ExecutorService getCompilationService() {
    if (compilationExecutorService == null) {
      if (GraalvmSupport.isGraalBuildTime()) {
        // GraalVM build time can't reachable thread.
        return compilationExecutorService = new DirectExecutorService();
      }
      int poolSize =
          maxPoolSize > 0
              ? maxPoolSize
              : Math.max(1, Runtime.getRuntime().availableProcessors() / 2);
      ThreadPoolExecutor executor =
          new ThreadPoolExecutor(
              poolSize,
              poolSize,
              5L,
              TimeUnit.SECONDS,
              new LinkedBlockingQueue<>(),
              new ForyJitCompilerThreadFactory(),
              (r, e) -> LOG.warn("Task {} rejected from {}", r.toString(), e));
      // Normally task won't be rejected by executor, since we used an unbound queue.
      // But when we shut down executor for debug, it'll be rejected by executor,
      // in such cases we just ignore the reject exception by log it.
      // Idle threads time out and all threads are daemons, so the pool needs no shutdown hook. A
      // hook would keep Fory's classloader reachable until JVM exit.
      executor.allowCoreThreadTimeOut(true);
      compilationExecutorService = executor;
    }
    return compilationExecutorService;
  }

  public ClassLoader getClassLoader() {
    synchronized (classLoaderLock) {
      return classLoader;
    }
  }

  private CompileState getCompileState(List<CompileUnit> toCompile) {
    return parallelCompileState.computeIfAbsent(
        getCompileLockKey(toCompile), k -> new CompileState());
  }

  private String getCompileLockKey(List<CompileUnit> toCompile) {
    if (toCompile.size() == 1) {
      return toCompile.get(0).getQualifiedClassName();
    } else {
      StringJoiner joiner = new StringJoiner(",");
      for (CompileUnit unit : toCompile) {
        joiner.add(unit.getQualifiedClassName());
      }
      return joiner.toString();
    }
  }

  private static class DefineState {
    final Object lock;
    volatile boolean defined;

    private DefineState() {
      this.lock = new Object();
    }
  }

  private DefineState getDefineState(String className) {
    return parallelDefineStatusLock.computeIfAbsent(className, k -> new DefineState());
  }

  private boolean classExists(ClassLoader loader, String className) {
    try {
      loader.loadClass(className);
      return true;
    } catch (ClassNotFoundException e) {
      return false;
    }
  }

  public static synchronized CodeGenerator getSharedCodeGenerator(ClassLoader... classLoaders) {
    DelayedRef<CodeGenerator> codeGeneratorWeakRef = sharedCodeGenerator2.get(classLoaders);
    CodeGenerator codeGenerator = codeGeneratorWeakRef != null ? codeGeneratorWeakRef.get() : null;
    if (codeGenerator == null) {
      codeGenerator = new CodeGenerator(new ClassLoaderUtils.ComposedClassLoader(classLoaders));
      sharedCodeGenerator2.put(classLoaders, new DelayedRef<>(codeGenerator));
    }
    return codeGenerator;
  }

  public static synchronized CodeGenerator getSharedCodeGenerator(ClassLoader classLoader) {
    if (classLoader == null) {
      classLoader = CodeGenerator.class.getClassLoader();
    }
    DelayedRef<CodeGenerator> ref = sharedCodeGenerator.get(classLoader);
    CodeGenerator codeGenerator = ref != null ? ref.get() : null;
    if (codeGenerator == null) {
      codeGenerator = new CodeGenerator(classLoader);
      sharedCodeGenerator.put(classLoader, new DelayedRef<>(codeGenerator));
    }
    return codeGenerator;
  }

  /**
   * Can't create a codec class that has package starts with java, which throws
   * java.lang.SecurityException: Prohibited package name.<br>
   * Caution: The runtime package is defined by package name and classloader. see {@link
   * AccessorHelper}.
   */
  public static String getPackage(Class<?> cls) {
    String pkg = ReflectionUtils.getPackage(cls);
    if (pkg.startsWith("java.")) {
      return FALLBACK_PACKAGE;
    } else {
      return pkg;
    }
  }

  public static String getClassUniqueId(Class<?> cls) {
    if (!ENABLE_FORY_GENERATED_CLASS_UNIQUE_ID) {
      return "";
    }
    // classLoader will be null for jdk classes.
    ClassLoader classLoader = cls.getClassLoader();
    // Hashcode may be negative in open-j9 jdk. While using `abs` to remove sign works fine too.
    // it's still possible that hashCodes of two objects only differ in sign.
    if (classLoader == null) {
      return String.valueOf(cls.hashCode()).replace("-", "_");
    } else {
      return String.format("%s_%s", classLoader.hashCode(), cls.hashCode()).replace("-", "_");
    }
  }

  public static String getCodeDir() {
    return System.getProperty(CODE_DIR_KEY, System.getenv(CODE_DIR_KEY));
  }

  static boolean deleteCodeOnExit() {
    boolean deleteCodeOnExit = StringUtils.isBlank(getCodeDir());
    String deleteCodeOnExitStr =
        System.getProperty(DELETE_CODE_ON_EXIT_KEY, System.getenv(DELETE_CODE_ON_EXIT_KEY));
    if (deleteCodeOnExitStr != null) {
      deleteCodeOnExit = Boolean.parseBoolean(deleteCodeOnExitStr);
    }
    return deleteCodeOnExit;
  }

  public static String classFilepath(CompileUnit unit) {
    return classFilepath(fullClassName(unit));
  }

  public static String classFilepath(String pkg, String className) {
    return classFilepath(pkg + "." + className);
  }

  public static String classFilepath(String fullClassName) {
    int index = fullClassName.lastIndexOf(".");
    if (index >= 0) {
      return String.format(
          "%s/%s.class",
          fullClassName.substring(0, index).replace(".", "/"), fullClassName.substring(index + 1));
    } else {
      return fullClassName + ".class";
    }
  }

  public static String fullClassName(CompileUnit unit) {
    return unit.pkg + "." + unit.mainClassName;
  }

  public static String fullClassNameFromClassFilePath(String classFilePath) {
    return classFilePath.substring(0, classFilePath.length() - ".class".length()).replace("/", ".");
  }

  /** align code to have 4 spaces indent. */
  public static String alignIndent(String code) {
    return alignIndent(code, 4);
  }

  /** align code to have {@code numSpaces} spaces indent. */
  public static String alignIndent(String code, int numSpaces) {
    return indent(code, numSpaces, false);
  }

  static String indent(String code) {
    return indent(code, 2);
  }

  /** The implementation shouldn't add redundant newline separator. */
  static String indent(String code, int numSpaces) {
    return indent(code, numSpaces, true);
  }

  private static String indent(String code, int numSpaces, boolean indentFirstLine) {
    if (code == null) {
      return "";
    }
    int end = code.length();
    while (end > 0 && code.charAt(end - 1) == '\n') {
      end--;
    }
    int lines = 1;
    for (int i = code.indexOf('\n'); i >= 0 && i < end; i = code.indexOf('\n', i + 1)) {
      lines++;
    }
    if (!indentFirstLine && lines == 1) {
      return code;
    }
    if (end == 0) {
      return "";
    }
    int spaces = Math.max(0, numSpaces);
    StringBuilder codeBuilder =
        new StringBuilder(end + 1 + spaces * (indentFirstLine ? lines : lines - 1));
    int start = 0;
    while (start < end) {
      if (indentFirstLine || start != 0) {
        for (int i = 0; i < spaces; i++) {
          codeBuilder.append(' ');
        }
      }
      int newline = code.indexOf('\n', start);
      if (newline < 0 || newline >= end) {
        codeBuilder.append(code, start, end);
        break;
      }
      codeBuilder.append(code, start, newline + 1);
      start = newline + 1;
    }
    // Preserve the generated layout without allocating a String for every source line.
    if (end < code.length()) {
      codeBuilder.append('\n');
    }
    return codeBuilder.toString();
  }

  /**
   * Create spaces.
   *
   * @param numSpaces spaces num
   * @return a string of numSpaces spaces
   */
  static String spaces(int numSpaces) {
    StringBuilder builder = new StringBuilder();
    for (int i = 0; i < numSpaces; i++) {
      builder.append(' ');
    }
    return builder.toString();
  }

  static void appendNewlineIfNeeded(StringBuilder sb) {
    if (sb.length() > 0 && sb.charAt(sb.length() - 1) != '\n') {
      sb.append('\n');
    }
  }

  static StringBuilder stripLastNewline(StringBuilder sb) {
    int length = sb.length();
    Preconditions.checkArgument(length > 0 && sb.charAt(length - 1) == '\n');
    sb.deleteCharAt(length - 1);
    return sb;
  }

  static StringBuilder stripIfHasLastNewline(StringBuilder sb) {
    int length = sb.length();
    if (length > 0 && sb.charAt(length - 1) == '\n') {
      sb.deleteCharAt(length - 1);
    }
    return sb;
  }

  private static final Map<Class<?>, Boolean> sourcePublicLevelAccessible =
      Collections.newClassKeyCacheMap();

  public static Class<?> getSourcePublicAccessibleParentClass(Class<?> clz) {
    while (!sourcePublicAccessible(clz)) {
      clz = clz.getSuperclass();
    }
    return clz;
  }

  /** Returns true if class is public accessible from source. */
  public static boolean sourcePublicAccessible(Class<?> clz) {
    return sourcePublicLevelAccessible.computeIfAbsent(
        clz, CodeGenerator::classSourcePublicAccessible);
  }

  private static boolean classSourcePublicAccessible(Class<?> clz) {
    if (clz.isPrimitive()) {
      return true;
    }
    if (!ReflectionUtils.isPublic(clz)) {
      return false;
    }
    return sourcePkgLevelAccessible(clz);
  }

  private static final Map<Class<?>, Boolean> sourcePkgLevelAccessible =
      Collections.newClassKeyCacheMap();

  /** Returns true if class is package level accessible from source. */
  public static boolean sourcePkgLevelAccessible(Class<?> clz) {
    return sourcePkgLevelAccessible.computeIfAbsent(
        clz, CodeGenerator::classSourcePkgLevelAccessible);
  }

  private static boolean classSourcePkgLevelAccessible(Class<?> clz) {
    if (clz.isPrimitive()) {
      return true;
    }
    try {
      if (clz.getCanonicalName() == null) {
        return false;
      }
    } catch (InternalError e) {
      // getCanonicalName for scala type `A$B$C` may fail
      return false;
    }

    // Scala may produce class name like: xxx.SomePackageObject.package$SomeClass
    HashSet<String> set = Collections.ofHashSet(clz.getCanonicalName().split("\\."));
    return !Collections.hasIntersection(set, CodegenContext.JAVA_RESERVED_WORDS);
  }
}
