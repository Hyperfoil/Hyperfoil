package io.hyperfoil.clustering.messages;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;

import java.io.IOException;
import java.io.UncheckedIOException;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;

import org.junit.jupiter.api.Test;

/**
 * Tests the transport-neutral serializer on its own, without the Vert.x event-bus frame that
 * {@link ObjectCodec} adds around it.
 */
public class ObjectSerializerTest {

   @Test
   public void shouldRoundTripAMessage() throws Exception {
      AgentHello hello = new AgentHello("agent", "node", "deployment", "0042");

      AgentHello decoded = ObjectSerializer.decode(ObjectSerializer.encode(hello));

      assertEquals("agent", decoded.name());
      assertEquals("node", decoded.nodeId());
      assertEquals("deployment", decoded.deploymentId());
      assertEquals("0042", decoded.runId());
   }

   @Test
   public void shouldRoundTripALargePayload() throws Exception {
      List<String> big = new ArrayList<>();
      for (int i = 0; i < 5000; ++i) {
         big.add("entry-" + i);
      }

      assertEquals(big, ObjectSerializer.decode(ObjectSerializer.encode(big)));
   }

   @Test
   public void shouldThrowWhenTheObjectIsNotSerializable() {
      assertThrows(UncheckedIOException.class, () -> ObjectSerializer.encode(new Object()));
   }

   @Test
   public void shouldThrowWhenThePayloadIsCorrupt() {
      byte[] garbage = { 0x0a, 0x0b, 0x0c, 0x0d, 0x0e };

      assertThrows(IOException.class, () -> ObjectSerializer.decode(garbage));
   }

   @Test
   public void shouldThrowWhenThePayloadIsTruncated() {
      byte[] bytes = ObjectSerializer.encode("hello");

      assertThrows(IOException.class, () -> ObjectSerializer.decode(Arrays.copyOf(bytes, bytes.length / 2)));
   }
}
