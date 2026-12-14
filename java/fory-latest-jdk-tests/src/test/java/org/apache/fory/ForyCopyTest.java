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

import java.lang.reflect.Field;
import java.lang.reflect.Method;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;
import org.apache.fory.serializer.AbstractObjectSerializer;
import org.apache.fory.serializer.DeferedLazySerializer;
import org.testng.Assert;
import org.testng.annotations.Test;

public class ForyCopyTest {

  @Test
  public void testRecordCopyWithPrebuiltFieldInfos() throws Exception {
    Fory recordFory = Fory.builder().withRefCopy(true).withCodegen(false).build();
    recordFory.register(CopyRecord.class);

    Object serializer = recordFory.getTypeResolver().getSerializer(CopyRecord.class);
    Object actualSerializer = ((DeferedLazySerializer) serializer).resolveSerializer();

    Field allFieldsField = actualSerializer.getClass().getDeclaredField("allFields");
    allFieldsField.setAccessible(true);
    Object fieldInfos = allFieldsField.get(actualSerializer);

    Method setFieldInfos =
        AbstractObjectSerializer.class.getDeclaredMethod("setFieldInfos", fieldInfos.getClass());
    setFieldInfos.setAccessible(true);
    setFieldInfos.invoke(actualSerializer, fieldInfos);

    List<String> values = new ArrayList<>(Arrays.asList("one", "two"));
    CopyRecord original = new CopyRecord("record", values);
    CopyRecord copy = recordFory.copy(original);

    Assert.assertEquals(copy, original);
    Assert.assertNotSame(copy, original);
    Assert.assertNotSame(copy.values(), original.values());

    copy.values().add("three");
    Assert.assertEquals(original.values().size(), 2);
  }

  private record CopyRecord(String name, List<String> values) {}
}
