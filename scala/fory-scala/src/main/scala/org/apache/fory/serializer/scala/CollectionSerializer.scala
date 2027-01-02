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

import org.apache.fory.context.CopyContext
import org.apache.fory.context.ReadContext
import org.apache.fory.context.WriteContext
import org.apache.fory.resolver.TypeResolver
import org.apache.fory.serializer.collection.CollectionLikeSerializer

import java.util
import scala.collection.{Factory, Iterable, mutable}

/**
 * Serializer for scala collection.
 *
 * The main processes for collection serialization:
 * <li>`onCollectionWrite`: write collection size and scala collection factory, then
 * return a [[java.util.Collection]] adapter for fory java collection framework to invoke.</li>
 * <li>Fory java collection framework write all collection elements by fory protocol.</li>
 *
 * The main processes for collection deserialization:
 * <li>`newCollection`: read and set collection size, read collection factory,
 * create a new [[java.util.Collection]] adapter with the collection builder
 * by factory for java collection framework to invoke.
 * </li>
 * <li>Fory java collection framework read all collection elements by fory protocol,
 * invoke [[java.util.Collection#add]] to add it into builder.</li>
 * <li>`onCollectionRead`: create scala collection from builder.</li>
 */
abstract class AbstractScalaCollectionSerializer[A, T <: Iterable[A]](
    typeResolver: TypeResolver,
    cls: Class[T])
  extends CollectionLikeSerializer[T](typeResolver, cls) {
  private val ReferenceBytes = 4L
  // Lower-bound shallow owner cost for the retained Scala collection wrapper itself. Element
  // slots are charged separately by count below; this is not a Fory wire header size.
  private val ScalaCollectionOwnerBytes = 3L * ReferenceBytes

  override def onCollectionWrite(
      writeContext: WriteContext,
      value: T): util.Collection[_]

  override def newCollection(
      readContext: ReadContext,
      elementReadAlwaysAdvances: Boolean): util.Collection[_] = {
    val buffer = readContext.getBuffer
    val numElements = buffer.readVarUInt32Small7()
    checkCollectionSize(numElements)
    readContext.reserveGraphMemory(ScalaCollectionOwnerBytes + numElements.toLong * ReferenceBytes)
    setNumElements(numElements)
    val factory = readContext.readRef().asInstanceOf[Factory[A, T]]
    if (elementReadAlwaysAdvances) {
      buffer.checkReadableBytes(numElements)
    } else {
      val requiredReadable = numElements - readContext.remainingUnbackedContainerItems()
      if (requiredReadable > 0) {
        buffer.checkReadableBytes(requiredReadable)
      }
    }
    val builder = factory.newBuilder
    builder.sizeHint(numElements)
    new JavaCollectionBuilder[A, T](builder)
  }

  override def onCollectionRead(collection: util.Collection[_]): T = {
    collection.asInstanceOf[JavaCollectionBuilder[A, T]].builder.result()
  }

  override def copy(copyContext: CopyContext, value: T): T = {
    val copied: Any = value match {
      case _: mutable.Growable[_] =>
        val result = value.empty
        // Publish before copying elements so that cyclic references resolve to the copy.
        copyContext.reference[Any](value, result)
        val growable = result.asInstanceOf[mutable.Growable[A]]
        value.foreach(e => growable.addOne(copyContext.copyObject(e)))
        result
      case seq: mutable.IndexedSeq[A @unchecked] =>
        // Fixed-size sequences such as ArraySeq; clone keeps the array element type.
        val result = seq.clone()
        copyContext.reference[Any](value, result)
        seq.indices.foreach(i => result.update(i, copyContext.copyObject(seq(i))))
        result
      case _ =>
        copyImmutable(copyContext, value)
    }
    copied.asInstanceOf[T]
  }

  private def copyImmutable(copyContext: CopyContext, value: T): Any = {
    var changed = false
    val elements = mutable.ArrayBuffer.empty[A]
    value.foreach { e =>
      val copied = copyContext.copyObject(e)
      changed |= copied.asInstanceOf[AnyRef] ne e.asInstanceOf[AnyRef]
      elements += copied
    }
    // A cycle through a mutable element may already have copied this value.
    val existing = copyContext.getCopyObject[Any](value)
    if (existing != null) return existing
    value match {
      case _: scala.collection.immutable.Iterable[_] if !changed => value
      // Adding to `empty` keeps the ordering of sorted sets.
      case set: scala.collection.immutable.Set[A @unchecked] => elements.foldLeft(set.empty)(_ + _)
      case set: scala.collection.SortedSet[A @unchecked] =>
        set.sortedIterableFactory.from(elements)(set.ordering)
      case _ => value.iterableFactory.from(elements)
    }
  }
}

/**
 * A Iterable adapter to wrap scala iterable into a [[java.lang.Iterable]].
 */
private trait JavaIterable[A] extends java.lang.Iterable[A] {
  override def iterator(): util.Iterator[A] = new util.Iterator[A] {
    private val iterator = createIterator()

    override def hasNext: Boolean = iterator.hasNext

    override def next(): A = iterator.next
  }

  protected def createIterator(): Iterator[A]
}

/**
 * A Collection adapter which wrap scala iterable into a [[java.util.Collection]].
 */
private class CollectionAdapter[A, T](coll: scala.collection.Iterable[A])
  extends util.AbstractCollection[A] with JavaIterable[A] {
  private var length: Int = -1

  override def size: Int = {
    if (length < 0) {
      length = coll.size
    }
    length
  }

  override protected def createIterator(): Iterator[A] = coll.iterator

  override def spliterator(): util.Spliterator[A] = super.spliterator()
}

/**
 * A List adapter which wrap scala Seq into a [[java.util.List]].
 */
private class ListAdapter[A](coll: scala.collection.Seq[A])
  extends util.AbstractList[A] with JavaIterable[A] {
  override def get(index: Int): A = coll(index)

  override protected def createIterator(): Iterator[A] = coll.iterator

  override def spliterator(): util.Spliterator[A] = super.spliterator()

  override def size(): Int = coll.size
}

/**
 * A Collection adapter which build scala collection from elements.
 */
private class JavaCollectionBuilder[A, T](val builder: mutable.Builder[A, T])
  extends util.AbstractCollection[A] {
  override def add(e: A): Boolean = {
    builder.addOne(e)
    true
  }

  override def iterator(): util.Iterator[A] = ???

  override def size(): Int = ???
}

/**
 * Serializer for scala iterables.
 */
class ScalaCollectionSerializer[A, T <: Iterable[A]] (typeResolver: TypeResolver, cls: Class[T])
  extends AbstractScalaCollectionSerializer[A, T](typeResolver, cls) {
  override def onCollectionWrite(
      writeContext: WriteContext,
      value: T): util.Collection[_] = {
    val buffer = writeContext.getBuffer
    val factory: Factory[A, Any] = value.iterableFactory.iterableFactory
    val adapter = new CollectionAdapter[A, T](value)
    buffer.writeVarUInt32Small7(adapter.size)
    writeContext.writeRef(factory)
    adapter
  }
}

/**
 * Serializer for scala sorted set.
 */
class ScalaSortedSetSerializer[A, T <: scala.collection.SortedSet[A]](
    typeResolver: TypeResolver,
    cls: Class[T])
  extends AbstractScalaCollectionSerializer[A, T](typeResolver, cls) {
  override def onCollectionWrite(
      writeContext: WriteContext,
      value: T): util.Collection[_] = {
    val buffer = writeContext.getBuffer
    buffer.writeVarUInt32Small7(value.size)
    val factory = value.sortedIterableFactory.evidenceIterableFactory[Any](
      value.ordering.asInstanceOf[Ordering[Any]])
    writeContext.writeRef(factory)
    new CollectionAdapter[A, T](value)
  }
}

/**
 * Serializer for scala Seq.
 */
class ScalaSeqSerializer[A, T <: scala.collection.Seq[A]](
    typeResolver: TypeResolver,
    cls: Class[T])
  extends AbstractScalaCollectionSerializer[A, T](typeResolver, cls)  {
  override def onCollectionWrite(
      writeContext: WriteContext,
      value: T): util.Collection[_] = {
    val buffer = writeContext.getBuffer
    buffer.writeVarUInt32Small7(value.size)
    val factory: Factory[A, Any] = value.iterableFactory.iterableFactory
    writeContext.writeRef(factory)
    new ListAdapter[Any](value)
  }
}
