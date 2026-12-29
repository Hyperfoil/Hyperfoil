package io.hyperfoil.hotrod.steps;

import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertSame;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.lang.reflect.Proxy;
import java.util.HashMap;
import java.util.Map;
import java.util.concurrent.CompletableFuture;
import java.util.function.BiConsumer;
import java.util.function.Supplier;

import org.infinispan.client.hotrod.RemoteCache;
import org.junit.jupiter.api.Test;

import io.hyperfoil.api.session.Session;
import io.hyperfoil.api.statistics.Statistics;
import io.hyperfoil.hotrod.api.HotRodOperation;
import io.hyperfoil.hotrod.api.HotRodRemoteCachePool;
import io.hyperfoil.hotrod.connection.HotRodRemoteCachePoolImpl;
import io.hyperfoil.hotrod.resource.HotRodResource;
import io.netty.util.concurrent.ImmediateEventExecutor;

public class HotRodRequestStepTest {

   @Test
   public void testCompletionCallbackIsReusedAcrossRequests() {
      HotRodRequestStep step = new HotRodRequestStep(1, new HotRodResource.Key(),
            session -> HotRodOperation.GET, session -> "cache", (ctx, name) -> "metric",
            session -> "key", null, false);
      RecordingFuture first = new RecordingFuture();
      RecordingFuture second = new RecordingFuture();
      Session session = fakeSession(first, second);
      step.reserve(session);

      assertTrue(step.invoke(session));
      assertTrue(step.invoke(session));

      assertNotNull(first.callback);
      assertSame(first.callback, second.callback);
   }

   private static Session fakeSession(CompletableFuture<?>... futures) {
      Map<Session.ResourceKey<?>, Session.Resource> resources = new HashMap<>();
      Statistics statistics = new Statistics(System.currentTimeMillis());
      RemoteCache<Object, Object> remoteCache = remoteCache(futures);
      HotRodRemoteCachePool pool = new HotRodRemoteCachePool() {
         @Override
         public void start() {
         }

         @Override
         public void shutdown() {
         }

         @Override
         public HotRodRemoteCachePoolImpl.RemoteCacheWithoutToString<Object, Object> getRemoteCache(String cacheName) {
            return new HotRodRemoteCachePoolImpl.RemoteCacheWithoutToString<>(remoteCache);
         }
      };
      resources.put(HotRodRemoteCachePool.KEY, pool);
      return (Session) Proxy.newProxyInstance(HotRodRequestStepTest.class.getClassLoader(),
            new Class<?>[] { Session.class }, (proxy, method, args) -> {
               switch (method.getName()) {
                  case "declareResource":
                     if (!resources.containsKey(args[0])) {
                        resources.put((Session.ResourceKey<?>) args[0], (Session.Resource) ((Supplier<?>) args[1]).get());
                     }
                     return null;
                  case "getResource":
                     return resources.get(args[0]);
                  case "statistics":
                     return statistics;
                  case "executor":
                     return ImmediateEventExecutor.INSTANCE;
                  case "scheduledStartTimestamp":
                  case "scheduledStartNanoTime":
                     return -1L;
                  case "phaseStartTimestamp":
                     return 0L;
                  case "toString":
                     return "TestSession";
                  case "hashCode":
                     return System.identityHashCode(proxy);
                  case "equals":
                     return proxy == args[0];
                  default:
                     return defaultValue(method.getReturnType());
               }
            });
   }

   @SuppressWarnings("unchecked")
   private static RemoteCache<Object, Object> remoteCache(CompletableFuture<?>[] futures) {
      int[] index = { 0 };
      return (RemoteCache<Object, Object>) Proxy.newProxyInstance(HotRodRequestStepTest.class.getClassLoader(),
            new Class<?>[] { RemoteCache.class }, (proxy, method, args) -> {
               if (method.getName().equals("getAsync") || method.getName().equals("putAsync")) {
                  return futures[index[0]++];
               }
               return defaultValue(method.getReturnType());
            });
   }

   private static Object defaultValue(Class<?> type) {
      if (!type.isPrimitive() || type == void.class) {
         return null;
      } else if (type == boolean.class) {
         return false;
      } else if (type == long.class) {
         return 0L;
      } else if (type == int.class) {
         return 0;
      } else if (type == double.class) {
         return 0D;
      } else if (type == float.class) {
         return 0F;
      } else if (type == short.class) {
         return (short) 0;
      } else if (type == byte.class) {
         return (byte) 0;
      } else {
         return (char) 0;
      }
   }

   private static class RecordingFuture extends CompletableFuture<Object> {
      BiConsumer<? super Object, ? super Throwable> callback;

      @Override
      public CompletableFuture<Object> whenComplete(BiConsumer<? super Object, ? super Throwable> action) {
         this.callback = action;
         return this;
      }
   }
}