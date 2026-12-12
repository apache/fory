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

package org.apache.fory.serializer.kotlin

import org.apache.fory.Fory
import org.apache.fory.kotlin.deserialize
import org.testng.Assert.assertEquals
import org.testng.Assert.assertThrows
import org.testng.annotations.Test

/** Test class for generic Kotlin data classes. See https://github.com/apache/fory/issues/2768 */
data class Change<T>(val old: T? = null, val new: T? = null)

class GenericDataClassTest {

  @Test
  fun testGenericDataClassSerialization() {
    val fory =
      Fory.builder()
        .requireClassRegistration(true)
        .withCodegen(true)
        .withXlang(false)
        .withRefTracking(false)
        .withCompatible(false)
        .build()

    fory.register(Change::class.java)

    val change = Change("A", "B")

    val serializedChange = fory.serialize(change)

    val deserializedChange = fory.deserialize(serializedChange, Change::class.java)

    assertEquals(change, deserializedChange)
  }

  @Test
  fun testGenericDataClassWithNullValues() {
    val fory =
      Fory.builder()
        .requireClassRegistration(true)
        .withCodegen(true)
        .withXlang(false)
        .withRefTracking(false)
        .withCompatible(false)
        .build()

    fory.register(Change::class.java)

    val change = Change<String>(old = null, new = "B")

    val serializedChange = fory.serialize(change)

    val deserializedChange = fory.deserialize(serializedChange, Change::class.java)

    assertEquals(change, deserializedChange)
  }

  @Test
  fun testGenericDataClassWithIntValues() {
    val fory =
      Fory.builder()
        .requireClassRegistration(true)
        .withCodegen(true)
        .withXlang(false)
        .withRefTracking(false)
        .withCompatible(false)
        .build()

    fory.register(Change::class.java)

    val change = Change(1, 2)

    val serializedChange = fory.serialize(change)

    val deserializedChange = fory.deserialize(serializedChange, Change::class.java)

    assertEquals(change, deserializedChange)
  }

  @Test
  fun testRegisterDottedName() {
    val fory =
      Fory.builder()
        .requireClassRegistration(true)
        .withCodegen(true)
        .withXlang(false)
        .withRefTracking(false)
        .withCompatible(false)
        .build()

    KotlinSerializers.registerType(fory, Change::class.java, "kotlin.Change")

    val typeInfo = fory.typeResolver.getTypeInfo(Change::class.java)
    assertEquals(typeInfo.decodeNamespace(), "kotlin")
    assertEquals(typeInfo.decodeTypeName(), "Change")
    assertThrows(IllegalArgumentException::class.java) {
      KotlinSerializers.registerType(
        Fory.builder()
          .withXlang(false)
          .requireClassRegistration(true)
          .withCompatible(false)
          .build(),
        Change::class.java,
        "kotlin",
        "Bad.Name",
      )
    }
  }

  @Test
  fun testUnregisteredReifiedDeserialize() {
    data class UnregItem(val sku: String, val qty: Int)
    for (compatible in listOf(false, true)) {
      val fory =
        Fory.builder()
          .withXlang(false)
          .withCompatible(compatible)
          .requireClassRegistration(true)
          .build()
      KotlinSerializers.registerSerializers(fory)
      val item = UnregItem("SKU-KT", 3)
      val itemBytes = fory.serialize(item)
      assertEquals(fory.deserialize<UnregItem>(itemBytes), item)

      val items = listOf(item, UnregItem("SKU-KT-2", 7))
      val listBytes = fory.serialize(items)
      assertEquals(fory.deserialize<List<UnregItem>>(listBytes), items)

      val change = Change(item, UnregItem("SKU-KT-3", 9))
      val changeBytes = fory.serialize(change)
      assertEquals(fory.deserialize<Change<UnregItem>>(changeBytes), change)
    }
  }
}
