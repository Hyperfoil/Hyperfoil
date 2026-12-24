package io.hyperfoil.e2e;

import java.io.OutputStream;
import java.net.InetSocketAddress;
import java.nio.charset.StandardCharsets;

import com.sun.net.httpserver.HttpServer;

/** A minimal HTTP server used as the target of the HTTP benchmarks. */
public final class TestHttpServer {
   private TestHttpServer() {
   }

   public static void main(String[] args) throws Exception {
      int port = args.length == 0 ? 8080 : Integer.parseInt(args[0]);
      HttpServer server = HttpServer.create(new InetSocketAddress(port), 0);
      server.createContext("/", exchange -> {
         byte[] response = "ok".getBytes(StandardCharsets.UTF_8);
         exchange.sendResponseHeaders(200, response.length);
         try (OutputStream output = exchange.getResponseBody()) {
            output.write(response);
         }
      });
      server.start();
      System.out.println("HTTP server listening on " + port);
      Thread.currentThread().join();
   }
}
