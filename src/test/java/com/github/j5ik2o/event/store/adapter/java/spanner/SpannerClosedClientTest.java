package com.github.j5ik2o.event.store.adapter.java.spanner;

import static com.github.j5ik2o.event.store.adapter.java.spanner.SpannerTestFixtures.AID;
import static com.github.j5ik2o.event.store.adapter.java.spanner.SpannerTestFixtures.EMULATOR;
import static com.github.j5ik2o.event.store.adapter.java.spanner.SpannerTestFixtures.config;
import static com.github.j5ik2o.event.store.adapter.java.spanner.SpannerTestFixtures.deleteStore;
import static com.github.j5ik2o.event.store.adapter.java.spanner.SpannerTestFixtures.event;
import static com.github.j5ik2o.event.store.adapter.java.spanner.SpannerTestFixtures.noneStore;
import static com.github.j5ik2o.event.store.adapter.java.spanner.SpannerTestFixtures.open;
import static com.github.j5ik2o.event.store.adapter.java.spanner.SpannerTestFixtures.settings;
import static com.github.j5ik2o.event.store.adapter.java.spanner.SpannerTestFixtures.snapshot;
import static com.github.j5ik2o.event.store.adapter.java.spanner.SpannerTestFixtures.store;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertInstanceOf;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertThrows;

import com.github.j5ik2o.event.store.adapter.java.core.AggregateId;
import com.github.j5ik2o.event.store.adapter.java.core.AsyncEventStore;
import com.github.j5ik2o.event.store.adapter.java.core.BlockingExecution;
import com.github.j5ik2o.event.store.adapter.java.core.ErrorCategory;
import com.github.j5ik2o.event.store.adapter.java.core.EventStore;
import com.github.j5ik2o.event.store.adapter.java.core.EventStoreConfig;
import com.github.j5ik2o.event.store.adapter.java.core.JsonPayloadSerializer;
import com.github.j5ik2o.event.store.adapter.java.core.RetentionFailure;
import com.github.j5ik2o.event.store.adapter.java.core.StorageException;
import com.google.cloud.spanner.DatabaseClient;
import com.google.cloud.spanner.Spanner;
import com.google.cloud.spanner.SpannerException;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicReference;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.function.Executable;

/** Closed Spanner SDK clients fail as {@link ErrorCategory#STORAGE} errors, keeping the cause. */
class SpannerClosedClientTest {

  private static void closeIfOpen(Spanner... services) {
    for (Spanner service : services) {
      if (!service.isClosed()) {
        service.close();
      }
    }
  }

  private static void assertClosedStorageError(
      Executable action, Class<? extends Throwable> expectedCause) {
    StorageException failure = assertThrows(StorageException.class, action);
    assertEquals(ErrorCategory.STORAGE, failure.category());
    assertInstanceOf(expectedCause, failure.getCause());
  }

  private static void assertClosedFutureStorageError(CompletableFuture<?> future) {
    ExecutionException wrapped =
        assertThrows(ExecutionException.class, () -> future.get(5, TimeUnit.SECONDS));
    StorageException failure = assertInstanceOf(StorageException.class, wrapped.getCause());
    assertEquals(ErrorCategory.STORAGE, failure.category());
    assertInstanceOf(IllegalStateException.class, failure.getCause());
  }

  @Test
  void closedClientFailsAllFourOperationsOnAllThreeEntryPointsWithStorageError() throws Exception {
    String prefix = noneStore();
    Spanner service = EMULATOR.newService(options -> {});
    BlockingExecution execution = BlockingExecution.singleWorker(8);
    try {
      SpannerStorage storage =
          SpannerStorage.open(
              SpannerEmulator.client(service), settings(prefix, SpannerRetentionPolicy.none()));
      EventStore<String, String> sync = SpannerEventStore.create(storage, config());
      AsyncEventStore<String, String> async = SpannerEventStore.createAsync(storage, config());
      AsyncEventStore<String, String> offloaded =
          SpannerEventStore.createOffloaded(storage, config(), execution);

      service.close();

      assertClosedStorageError(() -> sync.persistEvent(event(1)), IllegalStateException.class);
      assertClosedStorageError(
          () -> sync.persistEventAndSnapshot(event(1), snapshot(1)), IllegalStateException.class);
      assertClosedStorageError(
          () -> sync.getEventsByIdSinceSeqNr(AID, 0), IllegalStateException.class);
      assertClosedStorageError(() -> sync.getLatestSnapshotById(AID), IllegalStateException.class);

      assertClosedFutureStorageError(async.persistEvent(event(1)));
      assertClosedFutureStorageError(async.persistEventAndSnapshot(event(1), snapshot(1)));
      assertClosedFutureStorageError(async.getEventsByIdSinceSeqNr(AID, 0));
      assertClosedFutureStorageError(async.getLatestSnapshotById(AID));

      assertClosedFutureStorageError(offloaded.persistEvent(event(1)));
      assertClosedFutureStorageError(offloaded.persistEventAndSnapshot(event(1), snapshot(1)));
      assertClosedFutureStorageError(offloaded.getEventsByIdSinceSeqNr(AID, 0));
      assertClosedFutureStorageError(offloaded.getLatestSnapshotById(AID));
    } finally {
      execution.close();
      execution.drained().toCompletableFuture().get(5, TimeUnit.SECONDS);
      if (!service.isClosed()) {
        service.close();
      }
    }
  }

  @Test
  void closingClientMidOperationFailsWriteAndReadsWithStorageError() {
    String prefix = noneStore();
    try (SpannerEmulator.IsolatedStore commitStore =
        EMULATOR.createIsolatedStore(
            null, SpannerEmulator.ConfigRow.matching(null, "delete", null))) {
      Spanner commitService = EMULATOR.newService(options -> {});
      Spanner readEventsService = EMULATOR.newService(options -> {});
      Spanner readSnapshotService = EMULATOR.newService(options -> {});
      try {
        SpannerStorage commitStorage =
            SpannerStorage.open(
                commitStore.client(commitService),
                settings(commitStore.prefix(), SpannerRetentionPolicy.none()),
                new SpannerStorageHooks() {
                  @Override
                  public void beforeCommit(AggregateId aggregateId) {
                    commitService.close();
                  }
                });
        assertClosedStorageError(
            () -> store(commitStorage).persistEvent(event(1)), SpannerException.class);

        EventStore<String, String> seeded = store(open(prefix, SpannerRetentionPolicy.none()));
        seeded.persistEventAndSnapshot(event(1), snapshot(1));

        SpannerStorage readEventsStorage =
            SpannerStorage.open(
                SpannerEmulator.client(readEventsService),
                settings(prefix, SpannerRetentionPolicy.none()),
                new SpannerStorageHooks() {
                  @Override
                  public void beforeReadEvents(AggregateId aggregateId) {
                    readEventsService.close();
                  }
                });
        assertClosedStorageError(
            () -> store(readEventsStorage).getEventsByIdSinceSeqNr(AID, 0), SpannerException.class);

        SpannerStorage readSnapshotStorage =
            SpannerStorage.open(
                SpannerEmulator.client(readSnapshotService),
                settings(prefix, SpannerRetentionPolicy.none()),
                new SpannerStorageHooks() {
                  @Override
                  public void beforeReadSnapshot(AggregateId aggregateId) {
                    readSnapshotService.close();
                  }
                });
        assertClosedStorageError(
            () -> store(readSnapshotStorage).getLatestSnapshotById(AID), SpannerException.class);
      } finally {
        closeIfOpen(commitService, readEventsService, readSnapshotService);
      }
    }
  }

  @Test
  void closedClientFailsOpenForBothFreshAndWarmedClientsWithStorageError() {
    String prefix = noneStore();
    Spanner fresh = EMULATOR.newService(options -> {});
    Spanner warmed = EMULATOR.newService(options -> {});
    try {
      DatabaseClient freshClient = SpannerEmulator.client(fresh);
      fresh.close();
      assertClosedStorageError(
          () -> SpannerStorage.open(freshClient, settings(prefix, SpannerRetentionPolicy.none())),
          SpannerException.class);

      DatabaseClient warmedClient = SpannerEmulator.client(warmed);
      SpannerStorage.open(warmedClient, settings(prefix, SpannerRetentionPolicy.none()));
      warmed.close();
      assertClosedStorageError(
          () -> SpannerStorage.open(warmedClient, settings(prefix, SpannerRetentionPolicy.none())),
          IllegalStateException.class);
    } finally {
      closeIfOpen(fresh, warmed);
    }
  }

  @Test
  void closingClientBeforeRetentionStartsNotifiesStorageErrorAndKeepsAppend() {
    String prefix = deleteStore(1);
    EventStore<String, String> seeded = store(open(prefix, SpannerRetentionPolicy.delete(1)));
    seeded.persistEventAndSnapshot(event(1), snapshot(1));

    AtomicReference<RetentionFailure> notified = new AtomicReference<>();
    Spanner service = EMULATOR.newService(options -> {});
    try {
      SpannerStorage storage =
          SpannerStorage.open(
              SpannerEmulator.client(service),
              settings(prefix, SpannerRetentionPolicy.delete(1)),
              new SpannerStorageHooks() {
                @Override
                public void afterCommit(AggregateId aggregateId) {
                  service.close();
                }
              });
      EventStoreConfig<String, String> storeConfig =
          EventStoreConfig.<String, String>builder()
              .payloadSerializer(JsonPayloadSerializer.of(String.class))
              .snapshotSerializer(JsonPayloadSerializer.of(String.class))
              .retentionFailureListener(notified::set)
              .build();
      SpannerEventStore.create(storage, storeConfig).persistEventAndSnapshot(event(2), snapshot(2));
    } finally {
      closeIfOpen(service);
    }

    RetentionFailure retentionFailure = notified.get();
    assertNotNull(retentionFailure);
    StorageException cause = assertInstanceOf(StorageException.class, retentionFailure.cause());
    assertEquals(ErrorCategory.STORAGE, cause.category());
    assertInstanceOf(IllegalStateException.class, cause.getCause());
    assertEquals(2, seeded.getEventsByIdSinceSeqNr(AID, 0).size());
  }
}
