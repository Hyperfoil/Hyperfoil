package io.hyperfoil.clustering.messages;

import java.io.ByteArrayInputStream;
import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.ObjectInputStream;
import java.io.ObjectOutputStream;
import java.io.UncheckedIOException;

/**
 * Transport-neutral serialization of cluster messages: {@code byte[]} <-> message object, using Java serialization.
 * <p>
 * This is the single encoding core for the message classes in this package. Transports frame it as they need:
 * {@link ObjectCodec} prefixes it with the payload length for the Vert.x event bus; other transports (e.g. JGroups)
 * can carry the returned array as the message payload directly.
 */
public final class ObjectSerializer {
   private ObjectSerializer() {
   }

   /**
    * Serializes a message into a newly allocated array.
    *
    * @throws UncheckedIOException if the object cannot be serialized. The message must not be sent in that case:
    *         the caller aborts the run rather than report results with a silently dropped message.
    */
   public static byte[] encode(Object object) {
      ByteArrayOutputStream bos = new ByteArrayOutputStream();
      try (ObjectOutputStream out = new ObjectOutputStream(bos)) {
         out.writeObject(object);
      } catch (IOException e) {
         // Do not return partial data: a message that cannot be fully serialized must not reach the wire,
         // as the receiver could not make sense of it and the failure would be very hard to debug there.
         throw new UncheckedIOException(
               "Cannot serialize " + (object == null ? "null" : object.getClass().getName()), e);
      }
      return bos.toByteArray();
   }

   /**
    * Deserializes a message from its {@link #encode(Object)} form.
    *
    * @throws IOException if the payload is truncated or corrupt.
    * @throws ClassNotFoundException if a class in the payload is unknown to this node, e.g. when the sender runs
    *         a different Hyperfoil version.
    */
   @SuppressWarnings("unchecked")
   public static <T> T decode(byte[] bytes) throws IOException, ClassNotFoundException {
      try (ObjectInputStream in = new ObjectInputStream(new ByteArrayInputStream(bytes))) {
         return (T) in.readObject();
      }
   }
}
