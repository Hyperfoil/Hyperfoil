package io.hyperfoil.http.connection;

import java.util.ArrayDeque;
import java.util.concurrent.atomic.AtomicInteger;

import io.hyperfoil.http.api.HttpRequest;

/**
 * The requests in flight on one HTTP/1.x connection, in the order they were sent, and their
 * in-flight ids. Requests leave the queue only at the head, so the position of a request gives
 * its id. Use it only from the connection's event loop.
 */
final class InflightQueue {
   private final ArrayDeque<HttpRequest> requests;
   private final long idPrefix = InflightIds.nextPrefix();
   // Number of requests ever added to the queue; the next request gets it as its local id.
   // Requests leave the queue only at the head, so the queue holds the local ids from
   // sentCount - requests.size() to sentCount - 1, in order.
   private int sentCount;

   InflightQueue(int capacity) {
      requests = new ArrayDeque<>(capacity);
   }

   /**
    * Adds the request at the tail and gives it its in-flight id.
    */
   void add(HttpRequest request) {
      requests.add(request);
      request.setInflightId(InflightIds.compose(idPrefix, sentCount++));
   }

   /**
    * Returns the in-flight id of the request at the head. Call it before the request is
    * removed. The result has no meaning when the queue is empty.
    */
   long headId() {
      return InflightIds.compose(idPrefix, sentCount - requests.size());
   }

   HttpRequest poll() {
      return requests.poll();
   }

   HttpRequest peek() {
      return requests.peek();
   }

   HttpRequest peekLast() {
      return requests.peekLast();
   }

   boolean contains(HttpRequest request) {
      return requests.contains(request);
   }

   int size() {
      return requests.size();
   }

   @Override
   public String toString() {
      return requests.toString();
   }

   /**
    * Builds the ids that connections pass to {@link io.hyperfoil.http.api.HttpRequest#setInflightId}.
    * The high 31 bits identify the connection and the low 32 bits hold the connection-local id: the
    * request sequence for HTTP/1.x or the stream id for HTTP/2. So the ids are unique across
    * connections and never negative. A connection takes its prefix once, so giving an id to a
    * request does not allocate.
    */
   private static final class InflightIds {
      private static final AtomicInteger CONNECTION_IDS = new AtomicInteger();
      private static final long LOCAL_ID_MASK = 0xffff_ffffL;

      private InflightIds() {
      }

      static long nextPrefix() {
         return ((long) (CONNECTION_IDS.getAndIncrement() & Integer.MAX_VALUE)) << 32;
      }

      static long compose(long prefix, int localId) {
         return prefix | (localId & LOCAL_ID_MASK);
      }
   }
}
