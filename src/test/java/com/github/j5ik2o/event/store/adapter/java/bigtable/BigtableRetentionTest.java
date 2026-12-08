package com.github.j5ik2o.event.store.adapter.java.bigtable;

import static com.github.j5ik2o.event.store.adapter.java.bigtable.BigtableTestFixtures.AID;
import static com.github.j5ik2o.event.store.adapter.java.bigtable.BigtableTestFixtures.EMULATOR;
import static com.github.j5ik2o.event.store.adapter.java.bigtable.BigtableTestFixtures.deleteStore;
import static com.github.j5ik2o.event.store.adapter.java.bigtable.BigtableTestFixtures.event;
import static com.github.j5ik2o.event.store.adapter.java.bigtable.BigtableTestFixtures.journalKey;
import static com.github.j5ik2o.event.store.adapter.java.bigtable.BigtableTestFixtures.open;
import static com.github.j5ik2o.event.store.adapter.java.bigtable.BigtableTestFixtures.settings;
import static com.github.j5ik2o.event.store.adapter.java.bigtable.BigtableTestFixtures.snapshot;
import static com.github.j5ik2o.event.store.adapter.java.bigtable.BigtableTestFixtures.store;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.github.j5ik2o.event.store.adapter.java.core.AggregateId;
import com.github.j5ik2o.event.store.adapter.java.core.EventStore;
import com.github.j5ik2o.event.store.adapter.java.core.OptimisticLockException;
import com.github.j5ik2o.event.store.adapter.java.core.RetentionPolicy;
import com.google.bigtable.v2.ReadRowsRequest;
import com.google.cloud.bigtable.data.v2.BigtableDataClient;
import com.google.cloud.bigtable.data.v2.BigtableDataSettings;
import com.google.cloud.bigtable.data.v2.models.ConditionalRowMutation;
import com.google.cloud.bigtable.data.v2.models.Filters;
import com.google.cloud.bigtable.data.v2.models.Mutation;
import com.google.cloud.bigtable.data.v2.models.Row;
import com.google.cloud.bigtable.data.v2.models.RowMutation;
import com.google.cloud.bigtable.data.v2.stub.metrics.NoopMetricsProvider;
import com.google.protobuf.ByteString;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;
import java.util.stream.Collectors;
import org.junit.jupiter.api.Test;
import org.threeten.bp.Duration;

/** BT-11 / BT-12 / BT-13: retention retires history in one conditional update and keeps events. */
class BigtableRetentionTest {
  private static String state(BigtableEmulator.Tables t, String aid, long seqNr) {
    return EMULATOR.text(t.journal, journalKey(aid, seqNr), "history", "state");
  }

  private static boolean hasHistoryEnvelope(BigtableEmulator.Tables t, String aid, long seqNr) {
    return EMULATOR.cellCount(t.journal, journalKey(aid, seqNr), "history", "envelope") > 0;
  }

  /** Every journal row is either active with its history or retired without it, never between. */
  private static void assertHistoryRowsAreConsistent(BigtableEmulator.Tables t) {
    for (Row row : EMULATOR.rows(t.journal)) {
      if (row.getKey().size() <= 1) continue;
      String state = EMULATOR.text(t.journal, row.getKey(), "history", "state");
      boolean envelope = EMULATOR.cellCount(t.journal, row.getKey(), "history", "envelope") > 0;
      if ("active".equals(state)) assertTrue(envelope, "active without history " + row.getKey());
      if ("retired".equals(state)) assertTrue(!envelope, "retired with history " + row.getKey());
      assertEquals(1, EMULATOR.cellCount(t.journal, row.getKey(), "event", "envelope"));
    }
  }

  @Test
  void theNewestNSnapshotsStayAndOlderOnesAreRetiredWhileEventsAreKept() {
    BigtableEmulator.Tables t = deleteStore(2);
    EventStore<String, String> store = store(open(t, RetentionPolicy.delete(2)));
    for (long i = 1; i <= 4; i++) store.persistEventAndSnapshot(event(i), snapshot(i));

    assertEquals("retired", state(t, "Order-1", 1));
    assertEquals("retired", state(t, "Order-1", 2));
    assertEquals("active", state(t, "Order-1", 3));
    assertEquals("active", state(t, "Order-1", 4), "the newest tail is written out too");
    assertTrue(!hasHistoryEnvelope(t, "Order-1", 1));
    assertTrue(!hasHistoryEnvelope(t, "Order-1", 2));
    assertTrue(hasHistoryEnvelope(t, "Order-1", 3));
    assertTrue(hasHistoryEnvelope(t, "Order-1", 4));
    for (long i = 1; i <= 3; i++) {
      assertEquals(1, EMULATOR.cellCount(t.journal, journalKey("Order-1", i), "event", "envelope"));
    }
    assertEquals(4, store.getEventsByIdSinceSeqNr(AID, 1).size());
    assertHistoryRowsAreConsistent(t);
  }

  @Test
  void theBoundaryBetweenNAndNPlusOneSnapshotsRetiresExactlyTheOldest() {
    BigtableEmulator.Tables t = deleteStore(2);
    EventStore<String, String> store = store(open(t, RetentionPolicy.delete(2)));

    store.persistEventAndSnapshot(event(1), snapshot(1));
    store.persistEventAndSnapshot(event(2), snapshot(2));
    assertEquals("active", state(t, "Order-1", 1));
    assertEquals("active", state(t, "Order-1", 2));

    store.persistEventAndSnapshot(event(3), snapshot(3));
    assertEquals("retired", state(t, "Order-1", 1));
    assertEquals("active", state(t, "Order-1", 2));
  }

  @Test
  void aKeepCountOfOneRetiresEverythingButTheHead() {
    BigtableEmulator.Tables t = deleteStore(1);
    EventStore<String, String> store = store(open(t, RetentionPolicy.delete(1)));
    for (long i = 1; i <= 3; i++) store.persistEventAndSnapshot(event(i), snapshot(i));

    assertEquals("retired", state(t, "Order-1", 1));
    assertEquals("retired", state(t, "Order-1", 2));
    assertHistoryRowsAreConsistent(t);
  }

  @Test
  void eventsOnlyAppendsAfterSnapshotsNeverLoseHistory() {
    BigtableEmulator.Tables t = deleteStore(2);
    EventStore<String, String> store = store(open(t, RetentionPolicy.delete(2)));
    store.persistEventAndSnapshot(event(1), snapshot(1));
    store.persistEventAndSnapshot(event(2), snapshot(2));

    store.persistEvent(event(3));
    store.persistEvent(event(4));

    assertEquals("active", state(t, "Order-1", 1));
    assertEquals("active", state(t, "Order-1", 2));
    assertTrue(hasHistoryEnvelope(t, "Order-1", 1) && hasHistoryEnvelope(t, "Order-1", 2));
    assertNull(state(t, "Order-1", 3), "an events-only row has no history state");
    assertEquals(
        2, store.getLatestSnapshotById(AID).orElseThrow().snapshot().orElseThrow().seqNr());
    assertHistoryRowsAreConsistent(t);
  }

  @Test
  void aLaterSnapshotAfterEventsOnlyRowsRetiresOnlyTheOldActiveHistory() {
    BigtableEmulator.Tables t = deleteStore(1);
    EventStore<String, String> store = store(open(t, RetentionPolicy.delete(1)));
    store.persistEventAndSnapshot(event(1), snapshot(1));
    store.persistEvent(event(2));
    store.persistEvent(event(3));

    store.persistEventAndSnapshot(event(4), snapshot(4));

    assertEquals("retired", state(t, "Order-1", 1));
    assertNull(state(t, "Order-1", 2));
    assertNull(state(t, "Order-1", 3));
    assertHistoryRowsAreConsistent(t);
  }

  @Test
  void retentionOfOneAggregateNeverTouchesAnother() {
    BigtableEmulator.Tables t = deleteStore(1);
    AggregateId other = AggregateId.of("Order", "2");
    EventStore<String, String> store = store(open(t, RetentionPolicy.delete(1)));
    store.persistEventAndSnapshot(event(other, 1), snapshot(1));
    store.persistEventAndSnapshot(event(other, 2), snapshot(2));
    for (long i = 1; i <= 3; i++) store.persistEventAndSnapshot(event(i), snapshot(i));

    assertEquals("retired", state(t, "Order-2", 1));
    assertEquals("active", state(t, "Order-2", 2));
    assertEquals("retired", state(t, "Order-1", 1));
    assertEquals("retired", state(t, "Order-1", 2));
    assertEquals("active", state(t, "Order-1", 3));
  }

  @Test
  void aRetiredRowStaysRetiredWithOneStateCellAtTimestampZeroAfterLaterRetention() {
    BigtableEmulator.Tables t = deleteStore(1);
    EventStore<String, String> store = store(open(t, RetentionPolicy.delete(1)));
    for (long i = 1; i <= 5; i++) store.persistEventAndSnapshot(event(i), snapshot(i));

    for (long i = 1; i <= 4; i++) {
      assertEquals("retired", state(t, "Order-1", i));
      assertEquals(1, EMULATOR.cellCount(t.journal, journalKey("Order-1", i), "history", "state"));
      Row row = EMULATOR.row(t.journal, journalKey("Order-1", i));
      assertEquals(
          0L, row.getCells("history", ByteString.copyFromUtf8("state")).get(0).getTimestamp());
    }
    assertHistoryRowsAreConsistent(t);
  }

  @Test
  void aDelayedWriterCannotReviveHistoryThatRetentionAlreadyRetired() {
    BigtableEmulator.Tables t = deleteStore(1);
    EventStore<String, String> fast = store(open(t, RetentionPolicy.delete(1)));
    fast.persistEventAndSnapshot(event(1), snapshot(1));
    boolean[] ran = {false};
    BigtableStorageHooks delayed =
        new BigtableStorageHooks() {
          @Override
          public void journalWritePrevious(AggregateId aggregateId, long seqNr) {
            if (ran[0]) return;
            ran[0] = true;
            // While this writer is stalled before writing row 1, other writers move on and
            // retention retires row 1.
            fast.persistEventAndSnapshot(event(2), snapshot(2));
            fast.persistEventAndSnapshot(event(3), snapshot(3));
          }
        };
    EventStore<String, String> slow = store(open(t, RetentionPolicy.delete(1), delayed));

    assertThrows(
        OptimisticLockException.class, () -> slow.persistEventAndSnapshot(event(2), snapshot(2)));

    assertTrue(ran[0], "the delayed write-out path was really taken");
    assertEquals("retired", state(t, "Order-1", 1));
    assertTrue(!hasHistoryEnvelope(t, "Order-1", 1), "history was not recreated");
    assertHistoryRowsAreConsistent(t);
  }

  @Test
  void aRetentionFailureLeavesTheCommittedAppendAndTheHistoryIntact() {
    BigtableEmulator.Tables t = deleteStore(1);
    List<List<Long>> calls = new ArrayList<>();
    BigtableStorageHooks hooks =
        new BigtableStorageHooks() {
          @Override
          public void beforeRetentionDelete(AggregateId aggregateId, List<Long> seqNrs) {
            calls.add(new ArrayList<>(seqNrs));
            throw new IllegalStateException("injected retention failure");
          }
        };
    EventStore<String, String> store = store(open(t, RetentionPolicy.delete(1), hooks));
    store.persistEventAndSnapshot(event(1), snapshot(1));

    store.persistEventAndSnapshot(event(2), snapshot(2));

    assertEquals(List.of(List.of(1L)), calls, "the retention path really ran once with row 1");
    assertEquals("active", state(t, "Order-1", 1));
    assertTrue(hasHistoryEnvelope(t, "Order-1", 1));
    assertEquals(
        List.of(1L, 2L),
        store.getEventsByIdSinceSeqNr(AID, 1).stream()
            .map(e -> e.seqNr())
            .collect(Collectors.toList()));
  }

  @Test
  void theNextSnapshotWriteRepeatsTheRetentionThatFailedBefore() {
    BigtableEmulator.Tables t = deleteStore(1);
    boolean[] fail = {true};
    BigtableStorageHooks hooks =
        new BigtableStorageHooks() {
          @Override
          public void beforeRetentionDelete(AggregateId aggregateId, List<Long> seqNrs) {
            if (fail[0]) throw new IllegalStateException("injected retention failure");
          }
        };
    EventStore<String, String> store = store(open(t, RetentionPolicy.delete(1), hooks));
    store.persistEventAndSnapshot(event(1), snapshot(1));
    store.persistEventAndSnapshot(event(2), snapshot(2));
    assertEquals("active", state(t, "Order-1", 1));
    fail[0] = false;

    store.persistEventAndSnapshot(event(3), snapshot(3));

    assertEquals("retired", state(t, "Order-1", 1));
    assertEquals("retired", state(t, "Order-1", 2));
  }

  @Test
  void aCandidateThatAnotherWriterAlreadyRetiredIsLeftAlone() {
    BigtableEmulator.Tables t = deleteStore(1);
    EventStore<String, String> store =
        store(
            open(
                t,
                RetentionPolicy.delete(1),
                new BigtableStorageHooks() {
                  @Override
                  public void beforeRetentionDelete(AggregateId aggregateId, List<Long> seqNrs) {
                    // Another maintenance run retires row 1 between the scan and the update.
                    EMULATOR
                        .data()
                        .checkAndMutateRow(
                            com.google.cloud.bigtable.data.v2.models.ConditionalRowMutation.create(
                                    t.journal, journalKey("Order-1", 1))
                                .condition(
                                    com.google.cloud.bigtable.data.v2.models.Filters.FILTERS.pass())
                                .then(
                                    com.google.cloud.bigtable.data.v2.models.Mutation.create()
                                        .deleteCells("history", ByteString.copyFromUtf8("envelope"))
                                        .deleteCells("history", ByteString.copyFromUtf8("state"))
                                        .setCell(
                                            "history",
                                            ByteString.copyFromUtf8("state"),
                                            0L,
                                            ByteString.copyFromUtf8("retired"))));
                  }
                }));
    store.persistEventAndSnapshot(event(1), snapshot(1));

    store.persistEventAndSnapshot(event(2), snapshot(2));

    assertEquals("retired", state(t, "Order-1", 1));
    assertEquals(1, EMULATOR.cellCount(t.journal, journalKey("Order-1", 1), "history", "state"));
    assertHistoryRowsAreConsistent(t);
  }

  @Test
  void oldestFirstPartialFailurePreservesMonotonicityAndRecoversCompletely() throws Exception {
    BigtableEmulator.Tables t = deleteStore(1);
    boolean[] failAll = {true};
    List<List<Long>> recordedCandidates = new ArrayList<>();
    BigtableStorageHooks failHook =
        new BigtableStorageHooks() {
          @Override
          public void beforeRetentionDelete(AggregateId aggregateId, List<Long> seqNrs) {
            recordedCandidates.add(List.copyOf(seqNrs));
            if (failAll[0]) {
              throw new IllegalStateException("injected failure to accumulate active backlog");
            }
          }
        };
    EventStore<String, String> seedStore = store(open(t, RetentionPolicy.delete(1), failHook));
    for (long i = 1; i <= 4; i++) {
      seedStore.persistEventAndSnapshot(event(i), snapshot(i));
    }
    for (long i = 1; i <= 4; i++) {
      assertEquals("active", state(t, "Order-1", i));
    }

    // Fail right after the first retire (oldest seq=1) via proxy response drop; rows 2..5 stay
    // active, preserving the retired-prefix monotonicity invariant (no active older than retired).
    try (BigtableRecordingProxy proxy =
            new BigtableRecordingProxy(EMULATOR.host(), EMULATOR.port());
        BigtableDataClient data = BigtableEmulator.newDataClient("127.0.0.1", proxy.port(), null)) {
      List<List<Long>> partialCandidates = new ArrayList<>();
      BigtableStorageHooks dropFirst =
          new BigtableStorageHooks() {
            @Override
            public void beforeRetentionDelete(AggregateId aggregateId, List<Long> seqNrs) {
              partialCandidates.add(List.copyOf(seqNrs));
              proxy.dropNextCheckAndMutateResponse();
            }
          };
      EventStore<String, String> partialStore =
          store(
              BigtableStorage.open(
                  data, EMULATOR.admin(), settings(t, RetentionPolicy.delete(1)), dropFirst));
      partialStore.persistEventAndSnapshot(event(5), snapshot(5));

      assertEquals(List.of(List.of(1L, 2L, 3L, 4L)), partialCandidates);
      assertEquals("retired", state(t, "Order-1", 1));
      for (long i = 2; i <= 5; i++) {
        assertEquals("active", state(t, "Order-1", i));
      }
    }

    // Next snapshot write succeeds and recovers all remaining backlog rows without leaks.
    failAll[0] = false;
    seedStore.persistEventAndSnapshot(event(6), snapshot(6));
    for (long i = 1; i <= 5; i++) {
      assertEquals("retired", state(t, "Order-1", i));
      assertTrue(!hasHistoryEnvelope(t, "Order-1", i));
    }
    assertEquals("active", state(t, "Order-1", 6));
    assertHistoryRowsAreConsistent(t);
  }

  @Test
  void concurrentWritersWithHeldRetireResponsePreserveKeepCountWithoutLeaks() throws Exception {
    BigtableEmulator.Tables t = deleteStore(2);
    // Accumulate 5 active snapshots (1..5) by failing retention during seeding.
    BigtableStorageHooks failHook =
        new BigtableStorageHooks() {
          @Override
          public void beforeRetentionDelete(AggregateId aggregateId, List<Long> seqNrs) {
            throw new IllegalStateException("seed backlog");
          }
        };
    EventStore<String, String> seeder = store(open(t, RetentionPolicy.delete(2), failHook));
    for (long i = 1; i <= 5; i++) {
      seeder.persistEventAndSnapshot(event(i), snapshot(i));
    }

    CountDownLatch writerAEnteredRetire = new CountDownLatch(1);
    try (BigtableRecordingProxy proxy =
            new BigtableRecordingProxy(EMULATOR.host(), EMULATOR.port());
        BigtableDataClient shortDeadlineData =
            newDataClientWithShortMutateTimeout("127.0.0.1", proxy.port())) {
      BigtableStorageHooks writerAHooks =
          new BigtableStorageHooks() {
            @Override
            public void beforeRetentionDelete(AggregateId aggregateId, List<Long> seqNrs) {
              proxy.holdNextCheckAndMutateResponse();
              writerAEnteredRetire.countDown();
            }
          };
      BigtableStorage writerAStorage =
          BigtableStorage.open(
              shortDeadlineData,
              EMULATOR.admin(),
              settings(t, RetentionPolicy.delete(2)),
              writerAHooks);
      EventStore<String, String> writerB = store(open(t, RetentionPolicy.delete(2)));

      ExecutorService pool = Executors.newSingleThreadExecutor();
      try {
        // Writer A runs retention at h=5 and hangs on retire(1) (emulator applies retire(1),
        // proxy holds the response until A hits its deadline).
        Future<?> writerAFuture =
            pool.submit(() -> BigtableRetention.retain(writerAStorage, AID, 5));
        assertTrue(writerAEnteredRetire.await(10, TimeUnit.SECONDS));

        // Concurrently, Writer B commits h=6 and runs retention to completion.
        writerB.persistEventAndSnapshot(event(6), snapshot(6));
        writerAFuture.get(15, TimeUnit.SECONDS);
      } finally {
        pool.shutdownNow();
      }
    }

    // Newest keep=2 snapshots (5, 6) are protected; all older snapshots (1..4) are retired.
    for (long i = 1; i <= 4; i++) {
      assertEquals("retired", state(t, "Order-1", i), "row " + i + " must be retired");
      assertTrue(!hasHistoryEnvelope(t, "Order-1", i));
    }
    assertEquals("active", state(t, "Order-1", 5));
    assertEquals("active", state(t, "Order-1", 6));
    assertHistoryRowsAreConsistent(t);
  }

  @Test
  void legacyDescendingGapStillProtectsNewestKeepSnapshots() {
    BigtableEmulator.Tables t = deleteStore(2);
    BigtableStorageHooks failHook =
        new BigtableStorageHooks() {
          @Override
          public void beforeRetentionDelete(AggregateId aggregateId, List<Long> seqNrs) {
            throw new IllegalStateException("seed backlog");
          }
        };
    EventStore<String, String> seeder = store(open(t, RetentionPolicy.delete(2), failHook));
    for (long i = 1; i <= 4; i++) {
      seeder.persistEventAndSnapshot(event(i), snapshot(i));
    }
    // Simulate a legacy descending-order writer failing mid-loop: row 2 retired while row 1 active.
    EMULATOR
        .data()
        .checkAndMutateRow(
            ConditionalRowMutation.create(t.journal, journalKey("Order-1", 2))
                .condition(Filters.FILTERS.pass())
                .then(
                    Mutation.create()
                        .deleteCells("history", ByteString.copyFromUtf8("envelope"))
                        .deleteCells("history", ByteString.copyFromUtf8("state"))
                        .setCell(
                            "history",
                            ByteString.copyFromUtf8("state"),
                            0L,
                            ByteString.copyFromUtf8("retired"))));

    EventStore<String, String> store = store(open(t, RetentionPolicy.delete(2)));
    store.persistEventAndSnapshot(event(5), snapshot(5));
    store.persistEventAndSnapshot(event(6), snapshot(6));

    // BT-11 safety holds unconditionally: newest keep=2 snapshots (5, 6) stay active.
    assertEquals("retired", state(t, "Order-1", 2));
    assertEquals("retired", state(t, "Order-1", 3));
    assertEquals("retired", state(t, "Order-1", 4));
    assertEquals("active", state(t, "Order-1", 5));
    assertEquals("active", state(t, "Order-1", 6));
    assertHistoryRowsAreConsistent(t);
  }

  @Test
  void multiPageBacklogRecoveryRetiresAllExpiredAcrossPages() throws Exception {
    BigtableEmulator.Tables t = deleteStore(3);
    BigtableStorage storage = open(t, RetentionPolicy.delete(3));
    AggregateId id = AggregateId.of("Order", "backlog-pages");
    ByteString prefix = storage.prefix(id.asString());
    seedDenseJournal(storage, t.journal, id, prefix, 100, 4, 20);

    try (BigtableRecordingProxy proxy =
            new BigtableRecordingProxy(EMULATOR.host(), EMULATOR.port());
        BigtableDataClient data = BigtableEmulator.newDataClient("127.0.0.1", proxy.port(), null)) {
      BigtableStorage proxied =
          BigtableStorage.open(data, EMULATOR.admin(), settings(t, RetentionPolicy.delete(3)));
      int readCountBefore = proxy.callsTo(BigtableRecordingProxy.READ_ROWS).size();
      assertTrue(BigtableRetention.retain(proxied, id, 100).isEmpty());
      List<BigtableRecordingProxy.Call> allReads = proxy.callsTo(BigtableRecordingProxy.READ_ROWS);
      List<BigtableRecordingProxy.Call> reads = allReads.subList(readCountBefore, allReads.size());
      assertTrue(reads.size() >= 2, "must paginate across 21-row active backlog");
      for (BigtableRecordingProxy.Call call : reads) {
        ReadRowsRequest req = ReadRowsRequest.parseFrom(call.requests.get(0));
        assertTrue(req.getReversed());
        assertTrue(req.getRowsLimit() > 0 && req.getRowsLimit() <= BigtableRetention.MAX_PAGE_SIZE);
      }
    }

    for (long s = 1; s <= 88; s++) {
      if (s == 1 || s % 4 == 0) {
        assertEquals("retired", state(t, id.asString(), s), "row " + s + " must be retired");
      }
    }
    assertEquals("active", state(t, id.asString(), 92));
    assertEquals("active", state(t, id.asString(), 96));
    assertEquals("active", state(t, id.asString(), 100));
    assertHistoryRowsAreConsistent(t);
  }

  @Test
  void reverseScanWithManyEventOnlyRowsAndStructuralProxyBoundsIndependentOfHeight()
      throws Exception {
    // Structural performance regression check (S3) + L88 event-only rows check:
    // steady-state retention issues exactly 1 reversed ReadRows with rows_limit = keep + 2
    // regardless of aggregate height (h=100 vs h=3600) or event-only row spacing.
    assertSteadyStateScanStructure(100, 4, 3);
    assertSteadyStateScanStructure(3600, 4, 3);
    assertSteadyStateScanStructure(120, 20, 3);
  }

  @Test
  void initialPageSizePromotesToLongAndStaysPositiveAndLimitMustBePositive() {
    assertEquals(3L, BigtableRetention.initialPageSize(1));
    assertEquals(5L, BigtableRetention.initialPageSize(3));
    assertEquals(1024L, BigtableRetention.initialPageSize(1022));
    assertEquals(1024L, BigtableRetention.initialPageSize(2048));
    assertEquals(1024L, BigtableRetention.initialPageSize(Integer.MAX_VALUE));
    BigtableEmulator.Tables t = deleteStore(1);
    BigtableStorage storage = open(t, RetentionPolicy.delete(1));
    ByteString prefix = storage.prefix("Order-limit-check");
    assertThrows(
        IllegalArgumentException.class,
        () ->
            BigtableRows.readRangeReverse(
                storage.data,
                t.journal,
                BigtableKey.journalRowKey(prefix, 1),
                BigtableKey.journalRowKey(prefix, 2),
                BigtableRows.latestCellOf(BigtableRows.HISTORY, BigtableRows.STATE),
                0L));
  }

  private static void assertSteadyStateScanStructure(int height, int snapInterval, int keep)
      throws Exception {
    BigtableEmulator.Tables t = deleteStore(keep);
    BigtableStorage storage = open(t, RetentionPolicy.delete(keep));
    AggregateId id = AggregateId.of("Order", "struct-" + height + "-" + snapInterval);
    ByteString prefix = storage.prefix(id.asString());
    // Make the last (keep + 1) snapshots active so retention retires exactly 1 row and stops at
    // the immediately preceding retired row in 1 RPC.
    long activeFrom = height - (long) keep * snapInterval;
    seedDenseJournal(storage, t.journal, id, prefix, height, snapInterval, activeFrom);

    try (BigtableRecordingProxy proxy =
            new BigtableRecordingProxy(EMULATOR.host(), EMULATOR.port());
        BigtableDataClient data = BigtableEmulator.newDataClient("127.0.0.1", proxy.port(), null)) {
      BigtableStorage proxied =
          BigtableStorage.open(data, EMULATOR.admin(), settings(t, RetentionPolicy.delete(keep)));
      int readCountBefore = proxy.callsTo(BigtableRecordingProxy.READ_ROWS).size();
      assertTrue(BigtableRetention.retain(proxied, id, height).isEmpty());
      List<BigtableRecordingProxy.Call> allReads = proxy.callsTo(BigtableRecordingProxy.READ_ROWS);
      List<BigtableRecordingProxy.Call> reads = allReads.subList(readCountBefore, allReads.size());
      assertEquals(1, reads.size(), "steady-state retention must use exactly 1 ReadRows RPC");
      ReadRowsRequest req = ReadRowsRequest.parseFrom(reads.get(0).requests.get(0));
      assertTrue(req.getReversed(), "ReadRowsRequest.reversed must be true");
      assertEquals(
          BigtableRetention.initialPageSize(keep),
          req.getRowsLimit(),
          "ReadRowsRequest.rows_limit must equal keep + 2");
    }

    assertEquals("retired", state(t, id.asString(), activeFrom));
    assertEquals("active", state(t, id.asString(), height));
  }

  private static void seedDenseJournal(
      BigtableStorage storage,
      String table,
      AggregateId id,
      ByteString prefix,
      int height,
      int snapInterval,
      long activeFromSeq) {
    byte[] ev = BigtableEnvelope.encodeEvent(id.asString(), 1L, 1_000_000L, "E", "p".getBytes());
    byte[] sn = BigtableEnvelope.encodeSnapshot(1L, "S", "s".getBytes());
    for (long s = 1; s <= height; s++) {
      boolean isSnap = (s == 1 || s == height || s % snapInterval == 0);
      RowMutation rm =
          RowMutation.create(table, BigtableKey.journalRowKey(prefix, s))
              .setCell(BigtableRows.EVENT, BigtableRows.ENVELOPE, 0L, ByteString.copyFrom(ev))
              .setCell(
                  BigtableRows.EVENT, BigtableRows.HAS_SNAPSHOT, 0L, BigtableRows.flag(isSnap));
      if (isSnap) {
        boolean active = s >= activeFromSeq;
        rm.setCell(
            BigtableRows.HISTORY,
            BigtableRows.STATE,
            0L,
            active ? BigtableRows.ACTIVE : BigtableRows.RETIRED);
        if (active) {
          rm.setCell(BigtableRows.HISTORY, BigtableRows.ENVELOPE, 0L, ByteString.copyFrom(sn));
        }
      }
      storage.data.mutateRow(rm);
    }
  }

  private static BigtableDataClient newDataClientWithShortMutateTimeout(String host, int port)
      throws Exception {
    BigtableDataSettings.Builder builder =
        BigtableDataSettings.newBuilderForEmulator(host, port)
            .setProjectId(BigtableEmulator.PROJECT)
            .setInstanceId(BigtableEmulator.INSTANCE)
            .setMetricsProvider(NoopMetricsProvider.INSTANCE);
    builder
        .stubSettings()
        .checkAndMutateRowSettings()
        .setSimpleTimeoutNoRetries(Duration.ofSeconds(1));
    return BigtableDataClient.create(builder.build());
  }
}
