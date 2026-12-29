package io.hyperfoil.http.connection;

import java.util.ArrayDeque;

import io.hyperfoil.http.api.HttpRequest;

/**
 * The requests in flight on one HTTP/1.x connection, in the order they were sent.
 * Requests leave the queue only at the head. Use it only from the connection's event loop.
 */
final class InflightQueue {
   private final ArrayDeque<HttpRequest> requests;

   InflightQueue(int capacity) {
      requests = new ArrayDeque<>(capacity);
   }

   void add(HttpRequest request) {
      requests.add(request);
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
}