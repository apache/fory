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

package org.apache.fory.serializer.scala

import org.apache.fory.Fory
import org.apache.fory.scala.ForyScala
import org.scalatest.matchers.should.Matchers
import org.scalatest.wordspec.AnyWordSpec

import scala.collection.immutable.NumericRange
import scala.collection.{immutable, mutable}

case class CopyListHolder(names: List[String])

case class CopyFieldsHolder(
    list: List[mutable.ArrayBuffer[String]],
    map: Map[String, Int],
    buffer: mutable.ArrayBuffer[Int],
    range: Range)

class NativeCopyTest extends AnyWordSpec with Matchers {
  private def newFory(compatible: Boolean, refCopy: Boolean = true): Fory =
    ForyScala.builder()
      .withXlang(false)
      .withCompatible(compatible)
      .withRefTracking(true)
      .withRefCopy(refCopy)
      .requireClassRegistration(false)
      .suppressClassRegistrationWarnings(true)
      .build()

  private val immutableKinds: Seq[(String, scala.collection.Iterable[Any])] = Seq(
    "Nil" -> Nil,
    "List" -> List(3, 1, 2),
    "empty Vector" -> Vector.empty[Int],
    "Vector" -> Vector(3, 1, 2),
    "multi-level Vector" -> Vector.tabulate(2000)(identity),
    "Queue" -> immutable.Queue("c", "a", "b"),
    "ArraySeq" -> immutable.ArraySeq("c", "a", "b"),
    "empty Set" -> Set.empty[Int],
    "Set1" -> Set(1),
    "Set2" -> Set(1, 2),
    "Set3" -> Set(1, 2, 3),
    "Set4" -> Set(1, 2, 3, 4),
    "HashSet" -> immutable.HashSet(1, 2, 3, 4, 5, 6),
    "ListSet" -> immutable.ListSet("c", "a", "b"),
    "TreeSet" -> immutable.TreeSet(3, 1, 2),
    "empty Map" -> Map.empty[String, Int],
    "Map1" -> Map("a" -> 1),
    "Map2" -> Map("a" -> 1, "b" -> 2),
    "Map3" -> Map("a" -> 1, "b" -> 2, "c" -> 3),
    "Map4" -> Map("a" -> 1, "b" -> 2, "c" -> 3, "d" -> 4),
    "HashMap" -> immutable.HashMap((1 to 10).map(i => i.toString -> i): _*),
    "ListMap" -> immutable.ListMap("c" -> 1, "a" -> 2, "b" -> 3),
    "TreeSeqMap" -> immutable.TreeSeqMap("c" -> 1, "a" -> 2, "b" -> 3),
    "TreeMap" -> immutable.TreeMap("c" -> 1, "a" -> 2, "b" -> 3),
    "exclusive Range" -> Range(1, 10, 2),
    "inclusive Range" -> Range.inclusive(1, 10),
    "exclusive NumericRange" -> NumericRange(1L, 10L, 2L),
    "inclusive NumericRange" -> NumericRange.inclusive(BigInt(1), BigInt(10), BigInt(1)))

  private val mutableKinds: Seq[(String, scala.collection.Iterable[Any])] = Seq(
    "empty ArrayBuffer" -> mutable.ArrayBuffer.empty[String],
    "ArrayBuffer" -> mutable.ArrayBuffer(3, 1, 2),
    "ListBuffer" -> mutable.ListBuffer("c", "a", "b"),
    "ArrayDeque" -> mutable.ArrayDeque(3, 1, 2),
    "Queue" -> mutable.Queue(3, 1, 2),
    "Stack" -> mutable.Stack(3, 1, 2),
    "ArraySeq" -> mutable.ArraySeq("c", "a", "b"),
    "primitive ArraySeq" -> mutable.ArraySeq(3, 1, 2),
    "HashSet" -> mutable.HashSet(1, 2, 3),
    "LinkedHashSet" -> mutable.LinkedHashSet("c", "a", "b"),
    "TreeSet" -> mutable.TreeSet(3, 1, 2),
    "HashMap" -> mutable.HashMap("a" -> 1, "b" -> 2),
    "LinkedHashMap" -> mutable.LinkedHashMap("c" -> 1, "a" -> 2, "b" -> 3),
    "TreeMap" -> mutable.TreeMap("c" -> 1, "a" -> 2, "b" -> 3))

  private def assertCopied(fory: Fory, value: scala.collection.Iterable[Any]): Unit = {
    val copied = fory.copy(value)
    copied shouldEqual value
    copied.getClass shouldBe value.getClass
    copied.toList shouldEqual value.toList
  }

  Seq(true, false).foreach { compatible =>
    s"native copy (compatible=$compatible)" should {
      val fory = newFory(compatible)

      immutableKinds.foreach { case (name, value) =>
        s"copy immutable $name" in {
          assertCopied(fory, value)
        }
      }

      mutableKinds.foreach { case (name, value) =>
        s"copy mutable $name" in {
          assertCopied(fory, value)
          fory.copy(value) should not be theSameInstanceAs(value)
        }
      }

      "copy a case class with a List field" in {
        val value = CopyListHolder(List("a", "b"))
        fory.copy(value) shouldEqual value
      }

      "deep copy case class collection fields" in {
        val value = CopyFieldsHolder(
          List(mutable.ArrayBuffer("a")), Map("k" -> 1), mutable.ArrayBuffer(1, 2), 1 to 3)
        val copied = fory.copy(value)
        copied shouldEqual value
        copied.buffer should not be theSameInstanceAs(value.buffer)
        copied.list.head should not be theSameInstanceAs(value.list.head)
      }

      "deep copy mutable elements of immutable collections" in {
        val element = mutable.ArrayBuffer("a")
        val list = fory.copy(List(element))
        val set = fory.copy(Set(element))
        val map = fory.copy(Map("k" -> element))
        element += "b"
        list shouldEqual List(mutable.ArrayBuffer("a"))
        set shouldEqual Set(mutable.ArrayBuffer("a"))
        map shouldEqual Map("k" -> mutable.ArrayBuffer("a"))
      }

      "preserve custom ordering of sorted collections" in {
        val reverse = Ordering.Int.reverse
        val set = fory.copy(immutable.TreeSet(1, 3, 2)(reverse))
        (set + 4).toList shouldEqual List(4, 3, 2, 1)
        val map = fory.copy(immutable.TreeMap(1 -> "a", 2 -> "b")(reverse))
        (map + (3 -> "c")).keys.toList shouldEqual List(3, 2, 1)
        val mutableSet = fory.copy(mutable.TreeSet(1, 3, 2)(reverse))
        (mutableSet += 4).toList shouldEqual List(4, 3, 2, 1)
        val mutableMap = fory.copy(mutable.TreeMap(1 -> "a", 2 -> "b")(reverse))
        (mutableMap += (3 -> "c")).keys.toList shouldEqual List(3, 2, 1)
      }

      "preserve custom ordering when elements are copied" in {
        val reverse = Ordering.Int.reverse
        val element = mutable.ArrayBuffer("a")
        val map = fory.copy(immutable.TreeMap(1 -> element, 2 -> element)(reverse))
        map(1) should not be theSameInstanceAs(element)
        (map + (3 -> element)).keys.toList shouldEqual List(3, 2, 1)
        val keys: scala.collection.SortedSet[Int] =
          fory.copy(mutable.TreeMap(1 -> "a", 3 -> "c", 2 -> "b")(reverse).keySet)
        keys.toList shouldEqual List(3, 2, 1)
      }

      "preserve shared references" in {
        val shared = mutable.ArrayBuffer("a")
        val copied = fory.copy(List(shared, shared))
        copied.head should not be theSameInstanceAs(shared)
        copied.head shouldBe theSameInstanceAs(copied(1))
      }

      // Compare identity directly: a matcher failure would render the cyclic value.
      "copy cyclic mutable sequences" in {
        val buffer = mutable.ArrayBuffer.empty[AnyRef]
        buffer += buffer
        val copied = fory.copy(buffer)
        (copied eq buffer) shouldBe false
        (copied.head eq copied) shouldBe true
      }

      "copy cyclic fixed-size mutable sequences" in {
        val array = mutable.ArraySeq[AnyRef](null)
        array(0) = array
        val copied = fory.copy(array)
        (copied eq array) shouldBe false
        (copied(0) eq copied) shouldBe true
      }

      "copy cyclic mutable maps" in {
        val map = mutable.LinkedHashMap.empty[String, AnyRef]
        map.put("self", map)
        val copied = fory.copy(map)
        (copied eq map) shouldBe false
        (copied("self") eq copied) shouldBe true
      }

      "copy cycles entered through immutable collections" in {
        val buffer = mutable.ArrayBuffer.empty[AnyRef]
        val list = List[AnyRef](buffer)
        val map = Map[String, AnyRef]("k" -> buffer)
        buffer += list
        buffer += map
        val copiedList = fory.copy(list)
        (copiedList eq list) shouldBe false
        (copiedList.head.asInstanceOf[mutable.ArrayBuffer[AnyRef]](0) eq copiedList) shouldBe true
        val copiedMap = fory.copy(map)
        (copiedMap eq map) shouldBe false
        (copiedMap("k").asInstanceOf[mutable.ArrayBuffer[AnyRef]](1) eq copiedMap) shouldBe true
      }

      "copy collections without reference copy" in {
        val withoutRefCopy = newFory(compatible, refCopy = false)
        assertCopied(withoutRefCopy, List(1, 2))
        assertCopied(withoutRefCopy, mutable.ArrayBuffer(1, 2))
        assertCopied(withoutRefCopy, Map("a" -> 1))
      }
    }
  }
}
