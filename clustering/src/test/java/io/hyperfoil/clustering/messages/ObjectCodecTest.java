package io.hyperfoil.clustering.messages;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;

import java.io.UncheckedIOException;
import java.util.ArrayList;
import java.util.List;

import org.junit.jupiter.api.Test;

import io.vertx.core.buffer.Buffer;

/**
 * Tests the codec. We test with non-empty buffers because Vert.x writes
 * headers into the buffer before our payload.
 */
public class ObjectCodecTest {
   private final ObjectCodec<Object> codec = new ObjectCodec<>();

   private Object roundTrip(Object object, int leadingBytes) {
      Buffer buffer = Buffer.buffer();
      for (int i = 0; i < leadingBytes; ++i) {
         buffer.appendByte((byte) 0xAB);
      }
      codec.encodeToWire(buffer, object);
      return codec.decodeFromWire(leadingBytes, buffer);
   }

   @Test
   public void shouldRoundTripFromTheStartOfTheBuffer() {
      assertEquals("hello", roundTrip("hello", 0));
   }

   @Test
   public void shouldRoundTripAfterExistingContent() {
      assertEquals("hello", roundTrip("hello", 7));
   }

   @Test
   public void shouldNotDisturbWhatWasAlreadyInTheBuffer() {
      Buffer buffer = Buffer.buffer().appendByte((byte) 0xAB).appendByte((byte) 0xCD);

      codec.encodeToWire(buffer, "hello");

      assertEquals((byte) 0xAB, buffer.getByte(0));
      assertEquals((byte) 0xCD, buffer.getByte(1));
   }

   @Test
   public void shouldWriteTheLengthOfExactlyWhatFollows() {
      Buffer buffer = Buffer.buffer();

      codec.encodeToWire(buffer, "hello");

      assertEquals(buffer.length() - Integer.BYTES, buffer.getInt(0), "length prefix must cover the payload");
   }

   /**
    * Tests a large payload to ensure buffer resizing works correctly.
    */
   @Test
   public void shouldRoundTripAPayloadLargerThanTheInitialBuffer() {
      List<String> big = new ArrayList<>();
      for (int i = 0; i < 5000; ++i) {
         big.add("entry-" + i);
      }

      assertEquals(big, roundTrip(big, 3));
   }

   /**
    * A partially written object must not reach the wire as a well-formed frame: the send has to fail where the
    * unserializable object is, not later at the receiver.
    */
   @Test
   public void shouldFailTheSendWithoutLeavingAFrameBehind() {
      Buffer buffer = Buffer.buffer();

      assertThrows(UncheckedIOException.class, () -> codec.encodeToWire(buffer, new Object()));
      assertEquals(0, buffer.length(), "a failed encode must not leave a frame behind");
   }

   /**
    * A payload that cannot be decoded on this node, e.g. because the sender runs a different version, must
    * surface as a null body rather than a thrown exception: handlers rely on the null body to fail the reply
    * and tell the sender why, instead of leaving it waiting for a reply that never comes.
    */
   @Test
   public void shouldReturnNullBodyWhenThePayloadCannotBeDecoded() {
      byte[] garbage = { 0x0a, 0x0b, 0x0c, 0x0d, 0x0e };
      Buffer buffer = Buffer.buffer().appendInt(garbage.length).appendBytes(garbage);

      assertNull(codec.decodeFromWire(0, buffer));
   }

   @Test
   public void shouldRoundTripBackToBackPayloadsInOneBuffer() {
      Buffer buffer = Buffer.buffer();

      codec.encodeToWire(buffer, "first");
      int second = buffer.length();
      codec.encodeToWire(buffer, "second");

      assertEquals("first", codec.decodeFromWire(0, buffer));
      assertEquals("second", codec.decodeFromWire(second, buffer));
   }
}
