package io.hyperfoil.clustering.jgroups;

import static org.junit.jupiter.api.Assertions.assertEquals;

import java.util.LinkedHashSet;
import java.util.Set;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;

import org.junit.jupiter.api.Test;

import io.vertx.core.Promise;
import io.vertx.core.spi.cluster.RegistrationInfo;

/**
 * This test proves why the {@code pendingOps} queue in {@code join()} is strictly necessary.
 * (See the field Javadoc on {@code JGroupsClusterManager.pendingOps}).
 * <p>
 * <b>The Problem (Race Condition):</b>
 * <ul>
 * <li>Node A is already in the cluster and has saved data.</li>
 * <li>Node B joins and starts downloading Node A's data (a state pull).</li>
 * <li>While Node B is still downloading, Node A saves new data and sends a small update (a delta).</li>
 * <li>This small update can travel faster and arrive at Node B <i>before</i> the download finishes.</li>
 * </ul>
 * If Node B saves this small update first, it will think the main downloaded data is "old" and reject it.
 * Node B would then permanently lose all of Node A's previous data.
 * <p>
 * <b>The Solution:</b>
 * The {@code pendingOps} queue holds these small updates safely until the large download finishes.
 * <p>
 * <b>How this test works:</b>
 * Normally, when a new node joins, older nodes automatically send their full data. We disable that
 * automatic send here to force the new node to use the manual state pull mechanism. Then, we manually pause
 * the new node right before it finishes the download, and wait until the small update is observed in the
 * joiner's pendingOps queue before resuming.
 */
public class JoinPullRaceTest extends ClusterManagerTestBase {
   private static final String FEED = "join-pull-race-feed";

   @Test
   public void joinerMustNotLoseDataWhenPullRacesWithMutate() throws Exception {
      CountDownLatch pullPaused = new CountDownLatch(1);
      CountDownLatch resumePull = new CountDownLatch(1);
      // Counted when the racing update of Step 3 is observed in the joiner's pendingOps queue.
      CountDownLatch deltaQueued = new CountDownLatch(1);
      String cluster = "join-pull-race";

      // Step 1: Node A (owner) already has data before Node B joins.
      // We configure it to fail when it tries to send its full data automatically.
      // This forces Node B to download the data manually using a state pull.
      JGroupsClusterManager owner = join(cluster, () -> {
         throw new RuntimeException("simulated loss of the owner's view-triggered announcement");
      });
      Set<RegistrationInfo> initialData = new LinkedHashSet<>();
      for (int seq = 1; seq <= 5; seq++) {
         RegistrationInfo reg = new RegistrationInfo(owner.getNodeId(), seq, false);
         addRegistration(owner, FEED, reg);
         initialData.add(reg);
      }

      // Step 2: Start Node B (joiner) manually so our test does not get stuck waiting.
      // Node B will pull Node A's data and then PAUSE right before saving it.
      JGroupsClusterManager joiner = newManager(cluster, null, () -> {
         pullPaused.countDown();
         try {
            if (!resumePull.await(AWAIT_MS, TimeUnit.MILLISECONDS)) {
               throw new AssertionError("Test timed out waiting to resume the pull");
            }
         } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            throw new AssertionError(e);
         }
      }, () -> {
         // Only updates that arrive while the pull is paused can be the one Step 3 sends; ignoring
         // anything earlier keeps the latch from being counted down by an unrelated queue event.
         if (pullPaused.getCount() == 0) {
            deltaQueued.countDown();
         }
      });
      Promise<Void> joinPromise = Promise.promise();
      joiner.join(joinPromise);

      if (!pullPaused.await(AWAIT_MS, TimeUnit.MILLISECONDS)) {
         throw new AssertionError("join() never paused before applying the pulled state");
      }

      // Step 3: While Node B is paused, Node A adds a new entry and sends a small update.
      RegistrationInfo newerData = new RegistrationInfo(owner.getNodeId(), 6, false);
      try {
         assertEquals(1, deltaQueued.getCount(), "an update queued behind the parked pull before Step 3 sent one");
         addRegistration(owner, FEED, newerData);

         // Wait until the update is actually sitting in Node B's queue: if pendingOps ever stops
         // queueing behind a pull, the update is applied straight away and this fails.
         if (!deltaQueued.await(AWAIT_MS, TimeUnit.MILLISECONDS)) {
            throw new AssertionError("the racing update was never queued behind the join pull");
         }
      } finally {
         // Step 4: Resume Node B, also on the failure path above, so a parked pull never outlives the test.
         resumePull.countDown();
      }
      await(joinPromise.future());

      // Step 5: Verify the results. If pendingOps was broken, Node B would have rejected
      // the downloaded data and lost entries 1 to 5.
      Set<RegistrationInfo> expectedData = new LinkedHashSet<>(initialData);
      expectedData.add(newerData);
      assertRegistrations("Joiner must have all data, proving pendingOps queued the concurrent delta", joiner, FEED,
            expectedData);
   }
}
