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

package org.apache.fory.collection;

import java.lang.ref.Reference;
import java.lang.ref.ReferenceQueue;
import java.lang.ref.WeakReference;
import java.lang.reflect.Field;
import java.net.URL;
import java.net.URLClassLoader;
import java.util.Set;
import java.util.concurrent.FutureTask;
import org.apache.fory.logging.Logger;
import org.apache.fory.logging.LoggerFactory;
import org.apache.fory.platform.internal._JDKAccess;
import org.testng.Assert;
import org.testng.SkipException;
import org.testng.annotations.Test;

public class MultiKeyWeakMapTest {
  private static final Logger LOG = LoggerFactory.getLogger(MultiKeyWeakMapTest.class);

  @SuppressWarnings("unchecked")
  @Test(timeOut = 60000)
  public void testMap() throws Exception {
    if (_JDKAccess.IS_OPEN_J9) {
      throw new SkipException("OpenJ9 unsupported");
    }
    MultiKeyWeakMap<Object> map = new MultiKeyWeakMap<>();
    Field referencesField = MultiKeyWeakMap.class.getDeclaredField("REFERENCES");
    referencesField.setAccessible(true);
    Set<Reference<?>> references = (Set<Reference<?>>) referencesField.get(null);
    System.gc();
    Thread.sleep(50);
    LOG.info("Before references: {}", references);
    int size = references.size();
    Object o1 = new Object();
    Object o2 = new Object();
    map.put(new Object[] {o1, o2}, true);

    o1 = null;
    o2 = null;
    System.gc();

    // `references` is global and may contain references put by others.
    while (references.size() != size) {
      Thread.sleep(10);
      System.gc();
      LOG.info("wait object gc, references: {}", references);
    }
  }

  @Test(timeOut = 15000)
  public void testReleasedClassLoaderCanBeCollected() throws Exception {
    if (_JDKAccess.IS_OPEN_J9) {
      throw new SkipException("OpenJ9 unsupported");
    }
    ReferenceQueue<ClassLoader> queue = new ReferenceQueue<>();
    WeakReference<ClassLoader> loader = useMapFromIsolatedLoader(queue);
    for (int i = 0; i < 50; i++) {
      System.gc();
      if (queue.remove(100) == loader) {
        return;
      }
    }
    Assert.fail("A released loader remains reachable after using MultiKeyWeakMap");
  }

  private static WeakReference<ClassLoader> useMapFromIsolatedLoader(
      ReferenceQueue<ClassLoader> queue) throws Exception {
    URL location = MultiKeyWeakMap.class.getProtectionDomain().getCodeSource().getLocation();
    ClassLoader parent = ClassLoader.getSystemClassLoader().getParent();
    try (URLClassLoader loader = new URLClassLoader(new URL[] {location}, parent)) {
      FutureTask<Void> work =
          new FutureTask<>(
              () -> {
                Class<?> type = loader.loadClass(MultiKeyWeakMap.class.getName());
                Object map = type.getConstructor().newInstance();
                type.getMethod("put", Object[].class, Object.class)
                    .invoke(map, new Object[] {new Object[] {new Object()}, true});
                return null;
              });
      Thread thread = new Thread(work);
      thread.setContextClassLoader(loader);
      thread.start();
      work.get();
      thread.join();
      Class<?> type = loader.loadClass("org.apache.fory.Fory");
      type.getMethod("shutdownClassLoaderResources").invoke(null);
      type.getMethod("shutdownClassLoaderResources").invoke(null);
      return new WeakReference<>(loader, queue);
    }
  }
}
