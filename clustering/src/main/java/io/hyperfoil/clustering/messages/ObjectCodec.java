/*
 * JBoss, Home of Professional Open Source
 * Copyright 2018 Red Hat Inc. and/or its affiliates and other contributors
 * as indicated by the @authors tag. All rights reserved.
 * See the copyright.txt in the distribution for a
 * full listing of individual contributors.
 *
 * Licensed under the Apache License, Version 2.0 (the "License");
 * you may not use this file except in compliance with the License.
 * You may obtain a copy of the License at
 *
 *     http://www.apache.org/licenses/LICENSE-2.0
 *
 * Unless required by applicable law or agreed to in writing, software
 * distributed under the License is distributed on an "AS IS" BASIS,
 * WITHOUT WARRANTIES OR CONDITIONS OF ANY KIND, either express or implied.
 * See the License for the specific language governing permissions and
 * limitations under the License.
 */

package io.hyperfoil.clustering.messages;

import java.io.IOException;

import io.vertx.core.buffer.Buffer;
import io.vertx.core.eventbus.MessageCodec;

public class ObjectCodec<T> implements MessageCodec<T, T> {

   @Override
   public void encodeToWire(Buffer buffer, T object) {
      // Serialize before touching the buffer: if this fails the buffer must not contain a well-formed frame
      // (a valid length over partial data), as that would send a corrupt message that only fails at the
      // receiver, where the cause is very hard to debug.
      byte[] payload = ObjectSerializer.encode(object);
      buffer.appendInt(payload.length).appendBytes(payload);
   }

   @Override
   public T decodeFromWire(int position, Buffer buffer) {
      int length = buffer.getInt(position);
      byte[] payload = buffer.getBytes(position + Integer.BYTES, position + Integer.BYTES + length);
      try {
         return ObjectSerializer.decode(payload);
      } catch (IOException | ClassNotFoundException e) {
         // The message arrived but cannot be decoded on this node, e.g. because the sender runs a different
         // version. Returning null (instead of throwing) keeps the event bus delivery intact: handlers see a
         // null body and fail the reply, so the sender learns the reason instead of waiting for a reply that
         // never comes.
         e.printStackTrace();
         return null;
      }
   }

   @Override
   public T transform(T object) {
      // We cannot protect the sender against mutation in codec because the encodeToWire is not called
      // synchronously even if the eventBus.send() is invoked from event loop.
      return object;
   }

   @Override
   public String name() {
      // Each codec must have a unique name.
      // This is used to identify a codec when sending a message and for unregistering codecs.
      return this.getClass().getName();
   }

   @Override
   public byte systemCodecID() {
      // Always -1
      return -1;
   }

   public static class ArrayList extends ObjectCodec<java.util.ArrayList> {
      @SuppressWarnings("unchecked")
      @Override
      public java.util.ArrayList transform(java.util.ArrayList object) {
         return new java.util.ArrayList(object);
      }
   }
}
