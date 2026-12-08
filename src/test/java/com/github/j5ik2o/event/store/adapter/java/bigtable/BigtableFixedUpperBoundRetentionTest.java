package com.github.j5ik2o.event.store.adapter.java.bigtable;

import static com.github.j5ik2o.event.store.adapter.java.bigtable.BigtableTestFixtures.AID;
import static com.github.j5ik2o.event.store.adapter.java.bigtable.BigtableTestFixtures.EMULATOR;
import static com.github.j5ik2o.event.store.adapter.java.bigtable.BigtableTestFixtures.config;
import static com.github.j5ik2o.event.store.adapter.java.bigtable.BigtableTestFixtures.deleteStore;
import static com.github.j5ik2o.event.store.adapter.java.bigtable.BigtableTestFixtures.event;
import static com.github.j5ik2o.event.store.adapter.java.bigtable.BigtableTestFixtures.headSeqNr;
import static com.github.j5ik2o.event.store.adapter.java.bigtable.BigtableTestFixtures.journalKey;
import static com.github.j5ik2o.event.store.adapter.java.bigtable.BigtableTestFixtures.open;
import static com.github.j5ik2o.event.store.adapter.java.bigtable.BigtableTestFixtures.prefix;
import static com.github.j5ik2o.event.store.adapter.java.bigtable.BigtableTestFixtures.snapshot;
import static com.github.j5ik2o.event.store.adapter.java.bigtable.BigtableTestFixtures.store;
import static org.junit.jupiter.api.Assertions.assertAll;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;

import com.github.j5ik2o.event.store.adapter.java.core.AggregateId;
import com.github.j5ik2o.event.store.adapter.java.core.EventEnvelope;
import com.github.j5ik2o.event.store.adapter.java.core.EventStore;
import com.github.j5ik2o.event.store.adapter.java.core.EventStoreConfig;
import com.github.j5ik2o.event.store.adapter.java.core.RetentionFailure;
import com.github.j5ik2o.event.store.adapter.java.core.RetentionPolicy;
import com.google.cloud.bigtable.data.v2.models.Row;
import com.google.cloud.bigtable.data.v2.models.RowCell;
import com.google.protobuf.ByteString;
import java.util.ArrayList;
import java.util.List;
import java.util.stream.Collectors;
import org.junit.jupiter.api.Test;

class BigtableFixedUpperBoundRetentionTest {
  private static final RetentionPolicy KEEP_ONE = RetentionPolicy.delete(1);

  @Test
  void anUnwrittenTailOccupiesOneSlot() {
    observeOldAppend(
        seed(),
        null,
        () -> {
          throw new IllegalStateException("injected failure before the write-out of row 2");
        });
  }

  @Test
  void anActiveTailOccupiesOneSlot() {
    observeOldAppend(seed(), "active", () -> {});
  }

  @Test
  void aWrittenSnapshotWithoutHistoryDoesNotOccupyASlot() {
    BigtableEmulator.Tables t = seed();
    BigtableStorage storage = open(t, KEEP_ONE);
    List<List<Long>> candidates = new ArrayList<>();
    List<RetentionFailure> failures = new ArrayList<>();
    BigtableStorageHooks hooks =
        new BigtableStorageHooks() {
          @Override
          public void journalWriteTail(AggregateId id, long seqNr) {
            // Reproduce a BT-5 journal row created before retention was enabled.
            ByteString key = prefix(id.asString());
            byte[] committed = EMULATOR.bytes(t.head, key, "head", "last_event").toByteArray();
            BigtableAppend.writeJournalRow(storage, key, seqNr, committed, null, true);
          }

          @Override
          public void beforeRetentionDelete(AggregateId id, List<Long> seqNrs) {
            candidates.add(List.copyOf(seqNrs));
          }
        };
    monitoredStore(open(t, KEEP_ONE, hooks), failures)
        .persistEventAndSnapshot(event(2), snapshot(2));
    PhysicalRows after = new PhysicalRows(t);
    System.out.printf(
        "BT11 written tail without history: deleteCalls=%d args=%s retentionFailures=%d %s%n",
        candidates.size(), candidates, failures.size(), after);
    assertAll(
        () -> assertEquals(List.of(), candidates),
        () -> assertEquals(0, failures.size()),
        () -> assertHistory(after.one, "active"),
        () -> assertNotNull(latest(after.two, "event", "envelope")),
        () -> assertEquals("1", text(after.two, "event", "has_snapshot")),
        () -> assertNull(latest(after.two, "history", "state")),
        () -> assertNull(latest(after.two, "history", "envelope")),
        () -> assertEquals(headSeqNr(2), after.head),
        () -> assertEquals(2, after.current));
  }

  @Test
  void anUnknownPhysicalHistoryStateStillFailsRetention() {
    BigtableEmulator.Tables t = seed();
    store(open(t, KEEP_ONE)).persistEventAndSnapshot(event(2), snapshot(2));
    EMULATOR.put(
        t.journal,
        journalKey(AID.asString(), 2),
        "history",
        "state",
        ByteString.copyFromUtf8("invalid"));
    List<List<Long>> candidates = new ArrayList<>();
    BigtableStorageHooks hooks =
        new BigtableStorageHooks() {
          @Override
          public void beforeRetentionDelete(AggregateId id, List<Long> seqNrs) {
            candidates.add(List.copyOf(seqNrs));
          }
        };
    RetentionFailure failure =
        BigtableRetention.retain(open(t, KEEP_ONE, hooks), AID, 2).orElseThrow();
    assertEquals(
        "invalid bigtable data: a journal row holds an unknown history state",
        failure.cause().getMessage());
    assertEquals(List.of(), candidates);
  }

  @Test
  void aRetiredTailLeavesTheOlderActiveRowProtected() {
    BigtableEmulator.Tables t = seed();
    List<List<Long>> newerCandidates = new ArrayList<>();
    List<RetentionFailure> newerFailures = new ArrayList<>();
    BigtableStorageHooks hooks =
        new BigtableStorageHooks() {
          @Override
          public void beforeRetentionDelete(AggregateId id, List<Long> seqNrs) {
            newerCandidates.add(List.copyOf(seqNrs));
            // Abort B's oldest-first retention before it retires anything, then retire only row 2
            // directly on the emulator to construct a retired tail (row 2) above an active row 1.
            throw new IllegalStateException("injected failure before B retires");
          }
        };
    EventStore<String, String> newer = monitoredStore(open(t, KEEP_ONE, hooks), newerFailures);
    observeOldAppend(
        t,
        "retired",
        () -> {
          // A has committed 2. Its tail-write hook resumes only after B returns and row 2 is
          // retired directly while row 1 stays active.
          newer.persistEventAndSnapshot(event(3), snapshot(3));
          EMULATOR
              .data()
              .checkAndMutateRow(
                  com.google.cloud.bigtable.data.v2.models.ConditionalRowMutation.create(
                          t.journal, journalKey(AID.asString(), 2))
                      .condition(com.google.cloud.bigtable.data.v2.models.Filters.FILTERS.pass())
                      .then(
                          com.google.cloud.bigtable.data.v2.models.Mutation.create()
                              .deleteCells("history", ByteString.copyFromUtf8("envelope"))
                              .deleteCells("history", ByteString.copyFromUtf8("state"))
                              .setCell(
                                  "history",
                                  ByteString.copyFromUtf8("state"),
                                  0L,
                                  ByteString.copyFromUtf8("retired"))));
          PhysicalRows beforeResume = new PhysicalRows(t);
          System.out.printf(
              "BT11 before A resumes: B(h=3) deleteCalls=%d args=%s retentionFailures=%d %s%n",
              newerCandidates.size(), newerCandidates, newerFailures.size(), beforeResume);
          assertAll(
              "setup before resuming A",
              () -> assertEquals(List.of(List.of(1L, 2L)), newerCandidates),
              () -> assertEquals(1, newerFailures.size()),
              () -> beforeResume.assertRows(3, "active", "retired"),
              () -> assertHistory(readJournal(t, 3), "active"));
        });
    Row newerTail = readJournal(t, 3);
    System.out.printf("BT11 after A(h=2) returned: row3=%s%n", describe(newerTail));
    assertHistory(newerTail, "active");
  }

  private static BigtableEmulator.Tables seed() {
    BigtableEmulator.Tables t = deleteStore(1);
    store(open(t, KEEP_ONE)).persistEventAndSnapshot(event(1), snapshot(1));
    return t;
  }

  private static EventStore<String, String> monitoredStore(
      BigtableStorage storage, List<RetentionFailure> failures) {
    EventStoreConfig<String, String> serializers = config();
    return BigtableEventStore.create(
        storage,
        EventStoreConfig.<String, String>builder()
            .payloadSerializer(serializers.payloadSerializer())
            .snapshotSerializer(serializers.snapshotSerializer())
            .retentionFailureListener(failures::add)
            .build());
  }

  private static void observeOldAppend(
      BigtableEmulator.Tables t, String tailState, Runnable onTail) {
    List<List<Long>> visible = new ArrayList<>();
    List<List<Long>> candidates = new ArrayList<>();
    List<RetentionFailure> failures = new ArrayList<>();
    List<PhysicalRows> scanned = new ArrayList<>();
    BigtableStorageHooks hooks =
        new BigtableStorageHooks() {
          @Override
          public void journalWriteTail(AggregateId id, long seqNr) {
            assertEquals(2, seqNr);
            onTail.run();
          }

          @Override
          public List<Long> readHistory(AggregateId id, List<Long> actualHistory) {
            visible.add(List.copyOf(actualHistory));
            PhysicalRows rows = new PhysicalRows(t);
            scanned.add(rows);
            System.out.printf("BT11 at A(h=2) scan: visible=%s %s%n", actualHistory, rows);
            return actualHistory;
          }

          @Override
          public void beforeRetentionDelete(AggregateId id, List<Long> seqNrs) {
            candidates.add(List.copyOf(seqNrs));
            System.out.printf("BT11 at A(h=2) beforeRetentionDelete: args=%s%n", seqNrs);
          }
        };
    EventStore<String, String> old = monitoredStore(open(t, KEEP_ONE, hooks), failures);
    old.persistEventAndSnapshot(event(2), snapshot(2));
    PhysicalRows after = new PhysicalRows(t);
    System.out.printf(
        "BT11 after A(h=2) returned: deleteCalls=%d args=%s retentionFailures=%d %s%n",
        candidates.size(), candidates, failures.size(), after);

    boolean retiredTail = "retired".equals(tailState);
    int currentHead = retiredTail ? 3 : 2;
    List<Long> expectedVisible =
        "active".equals(tailState) ? List.of(1L, 2L) : retiredTail ? List.of() : List.of(1L);
    List<String> eventPayloads =
        old.getEventsByIdSinceSeqNr(AID, 1).stream()
            .map(EventEnvelope::payload)
            .collect(Collectors.toList());
    String currentSnapshot =
        old.getLatestSnapshotById(AID).orElseThrow().snapshot().orElseThrow().aggregate();
    System.out.printf(
        "BT11 read after A(h=2): events=%s currentSnapshot=%s%n", eventPayloads, currentSnapshot);
    assertAll(
        "BT-11 fixed at 2 and BT-12 physical cells",
        () ->
            assertEquals(List.of(expectedVisible), visible, "physical active numbers at A's scan"),
        () -> scanned.get(0).assertRows(currentHead, "active", tailState),
        () -> assertEquals(0, failures.size(), "A's retention failures"),
        () -> assertEquals(retiredTail ? 0 : 1, candidates.size(), "A's delete hook calls"),
        () ->
            assertEquals(
                retiredTail ? List.of() : List.of(List.of(1L)), candidates, "A's candidates"),
        () -> after.assertRows(currentHead, retiredTail ? "active" : "retired", tailState),
        () ->
            assertEquals(
                retiredTail
                    ? List.of("event-1", "event-2", "event-3")
                    : List.of("event-1", "event-2"),
                eventPayloads),
        () -> assertEquals("snapshot-" + currentHead, currentSnapshot));
  }

  private static Row readJournal(BigtableEmulator.Tables t, long seqNr) {
    return EMULATOR.row(t.journal, journalKey(AID.asString(), seqNr));
  }

  private static ByteString latest(Row row, String family, String qualifier) {
    List<RowCell> cells = row.getCells(family, ByteString.copyFromUtf8(qualifier));
    return cells.isEmpty() ? null : cells.get(0).getValue();
  }

  private static String text(Row row, String family, String qualifier) {
    ByteString value = latest(row, family, qualifier);
    return value == null ? null : value.toStringUtf8();
  }

  private static void assertHistory(Row row, String expectedState) {
    if (expectedState == null) {
      assertNull(row, "unwritten journal row");
      return;
    }
    assertNotNull(row);
    assertAll(
        () -> assertEquals(expectedState, text(row, "history", "state"), "latest history:state"),
        () ->
            assertEquals(
                "active".equals(expectedState),
                latest(row, "history", "envelope") != null,
                "history:envelope present"),
        () -> assertNotNull(latest(row, "event", "envelope"), "event:envelope"),
        () -> assertEquals("1", text(row, "event", "has_snapshot"), "event:has_snapshot"));
  }

  private static String describe(Row row) {
    if (row == null) return "absent";
    return String.format(
        "%s(historyEnvelope=%s,eventEnvelope=%s,hasSnapshot=%s)",
        text(row, "history", "state"),
        latest(row, "history", "envelope") != null,
        latest(row, "event", "envelope") != null,
        text(row, "event", "has_snapshot"));
  }

  private static final class PhysicalRows {
    final Row one;
    final Row two;
    final String head;
    final long current;

    PhysicalRows(BigtableEmulator.Tables t) {
      one = readJournal(t, 1);
      two = readJournal(t, 2);
      Row h = EMULATOR.row(t.head, prefix(AID.asString()));
      head = text(h, "head", "seq_nr");
      current =
          BigtableEnvelope.decodeSnapshot(latest(h, "snapshot", "current").toByteArray()).seqNr();
    }

    void assertRows(int expectedHead, String expectedOne, String expectedTwo) {
      assertAll(
          () -> assertEquals(headSeqNr(expectedHead), head),
          () -> assertEquals(expectedHead, current),
          () -> assertHistory(one, expectedOne),
          () -> assertHistory(two, expectedTwo));
    }

    @Override
    public String toString() {
      return String.format(
          "head=%s current=%d row1=%s row2=%s", head, current, describe(one), describe(two));
    }
  }
}
