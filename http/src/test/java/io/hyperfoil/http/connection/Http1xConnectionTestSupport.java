package io.hyperfoil.http.connection;

import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

import java.lang.reflect.Field;

import io.netty.util.concurrent.EventExecutor;

final class Http1xConnectionTestSupport {
   private static final Field EXECUTOR;

   static {
      try {
         EXECUTOR = Http1xConnection.class.getDeclaredField("executor");
         EXECUTOR.setAccessible(true);
      } catch (NoSuchFieldException e) {
         throw new ExceptionInInitializerError(e);
      }
   }

   private Http1xConnectionTestSupport() {
   }

   static void useInlineExecutor(Http1xConnection connection) {
      EventExecutor executor = mock(EventExecutor.class);
      when(executor.inEventLoop()).thenReturn(true);
      try {
         EXECUTOR.set(connection, executor);
      } catch (IllegalAccessException e) {
         throw new RuntimeException(e);
      }
   }
}