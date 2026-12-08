package com.github.j5ik2o.event.store.adapter.java.bigtable;

import static com.github.j5ik2o.event.store.adapter.java.bigtable.BigtableTestFixtures.AID;
import static com.github.j5ik2o.event.store.adapter.java.bigtable.BigtableTestFixtures.EMULATOR;
import static com.github.j5ik2o.event.store.adapter.java.bigtable.BigtableTestFixtures.config;
import static com.github.j5ik2o.event.store.adapter.java.bigtable.BigtableTestFixtures.event;
import static com.github.j5ik2o.event.store.adapter.java.bigtable.BigtableTestFixtures.noneStore;
import static com.github.j5ik2o.event.store.adapter.java.bigtable.BigtableTestFixtures.open;
import static com.github.j5ik2o.event.store.adapter.java.bigtable.BigtableTestFixtures.settings;
import static com.github.j5ik2o.event.store.adapter.java.bigtable.BigtableTestFixtures.snapshot;
import static com.github.j5ik2o.event.store.adapter.java.bigtable.BigtableTestFixtures.store;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertInstanceOf;
import static org.junit.jupiter.api.Assertions.assertThrows;

import com.github.j5ik2o.event.store.adapter.java.core.AggregateId;
import com.github.j5ik2o.event.store.adapter.java.core.AsyncEventStore;
import com.github.j5ik2o.event.store.adapter.java.core.BlockingExecution;
import com.github.j5ik2o.event.store.adapter.java.core.ErrorCategory;
import com.github.j5ik2o.event.store.adapter.java.core.EventStore;
import com.github.j5ik2o.event.store.adapter.java.core.RetentionPolicy;
import com.github.j5ik2o.event.store.adapter.java.core.StorageException;
import com.google.api.gax.rpc.UnavailableException;
import com.google.cloud.bigtable.admin.v2.BigtableTableAdminClient;
import com.google.cloud.bigtable.data.v2.BigtableDataClient;
import com.google.cloud.bigtable.data.v2.BigtableDataSettings;
import com.google.cloud.bigtable.data.v2.stub.metrics.NoopMetricsProvider;
import java.io.IOException;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.RejectedExecutionException;
import java.util.concurrent.TimeUnit;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.function.Executable;

/** Closed Bigtable SDK clients fail as {@link ErrorCategory#STORAGE} errors, keeping the cause. */
class BigtableClosedClientTest {
  private static BigtableDataClient newDataClient() throws IOException {
    return BigtableDataClient.create(
        BigtableDataSettings.newBuilderForEmulator(EMULATOR.host(), EMULATOR.port())
            .setProjectId(BigtableEmulator.PROJECT)
            .setInstanceId(BigtableEmulator.INSTANCE)
            .setMetricsProvider(NoopMetricsProvider.INSTANCE)
            .build());
  }

  private static BigtableTableAdminClient newAdminClient() throws IOException {
    return BigtableEmulator.newAdminClient(EMULATOR.host(), EMULATOR.port(), null);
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
    assertInstanceOf(RejectedExecutionException.class, failure.getCause());
  }

  @Test
  void closedDataClientFailsAllFourOperationsOnAllThreeEntryPointsWithStorageError()
      throws Exception {
    BigtableEmulator.Tables t = noneStore();
    BigtableDataClient data = newDataClient();
    BigtableTableAdminClient admin = newAdminClient();
    BlockingExecution execution = BlockingExecution.singleWorker(8);
    try {
      BigtableStorage storage =
          BigtableStorage.open(data, admin, settings(t, RetentionPolicy.none()));
      EventStore<String, String> sync = BigtableEventStore.create(storage, config());
      AsyncEventStore<String, String> async = BigtableEventStore.createAsync(storage, config());
      AsyncEventStore<String, String> offloaded =
          BigtableEventStore.createOffloaded(storage, config(), execution);

      data.close();

      assertClosedStorageError(() -> sync.persistEvent(event(1)), RejectedExecutionException.class);
      assertClosedStorageError(
          () -> sync.persistEventAndSnapshot(event(1), snapshot(1)),
          RejectedExecutionException.class);
      assertClosedStorageError(
          () -> sync.getEventsByIdSinceSeqNr(AID, 0), RejectedExecutionException.class);
      assertClosedStorageError(
          () -> sync.getLatestSnapshotById(AID), RejectedExecutionException.class);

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
      data.close();
      admin.close();
    }
  }

  @Test
  void closingDataClientMidOperationFailsReadRangeAndCheckAndMutateWithStorageError()
      throws Exception {
    BigtableEmulator.Tables t = noneStore();
    try (BigtableDataClient commitData = newDataClient();
        BigtableDataClient readData = newDataClient();
        BigtableTableAdminClient admin = newAdminClient()) {
      BigtableStorage commitStorage =
          BigtableStorage.open(
              commitData,
              admin,
              settings(t, RetentionPolicy.none()),
              new BigtableStorageHooks() {
                @Override
                public void beforeCommit(AggregateId aggregateId, long seqNr) {
                  commitData.close();
                }
              });
      assertClosedStorageError(
          () -> BigtableEventStore.create(commitStorage, config()).persistEvent(event(1)),
          UnavailableException.class);

      EventStore<String, String> seeded = store(open(t, RetentionPolicy.none()));
      seeded.persistEvent(event(1));
      seeded.persistEvent(event(2));

      BigtableStorage readStorage =
          BigtableStorage.open(
              readData,
              admin,
              settings(t, RetentionPolicy.none()),
              new BigtableStorageHooks() {
                @Override
                public void beforeReadEvents(AggregateId aggregateId) {
                  readData.close();
                }
              });
      assertClosedStorageError(
          () -> BigtableEventStore.create(readStorage, config()).getEventsByIdSinceSeqNr(AID, 0),
          RejectedExecutionException.class);
    }
  }

  @Test
  void closedClientsFailOpenAndInitializeWithStorageError() throws Exception {
    BigtableEmulator.Tables t = noneStore();
    try (BigtableDataClient closedData = newDataClient();
        BigtableDataClient openData = newDataClient();
        BigtableTableAdminClient closedAdmin = newAdminClient();
        BigtableTableAdminClient openAdmin = newAdminClient()) {
      closedData.close();
      closedAdmin.close();

      assertClosedStorageError(
          () -> BigtableStorage.open(closedData, openAdmin, settings(t, RetentionPolicy.none())),
          RejectedExecutionException.class);
      assertClosedStorageError(
          () -> BigtableStorage.open(openData, closedAdmin, settings(t, RetentionPolicy.none())),
          RejectedExecutionException.class);
      assertClosedStorageError(
          () -> BigtableStorage.initialize(closedData, settings(t, RetentionPolicy.none())),
          RejectedExecutionException.class);
    }
  }
}
