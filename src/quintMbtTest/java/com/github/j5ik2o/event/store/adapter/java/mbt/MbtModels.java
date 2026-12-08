package com.github.j5ik2o.event.store.adapter.java.mbt;

import com.github.j5ik2o.event.store.adapter.java.core.AggregateId;
import com.github.j5ik2o.event.store.adapter.java.core.AsyncEventStore;
import com.github.j5ik2o.event.store.adapter.java.core.BlockingExecution;
import com.github.j5ik2o.event.store.adapter.java.core.EventEnvelope;
import com.github.j5ik2o.event.store.adapter.java.core.EventStore;
import com.github.j5ik2o.event.store.adapter.java.core.EventStoreConfig;
import com.github.j5ik2o.event.store.adapter.java.core.JsonPayloadSerializer;
import com.github.j5ik2o.event.store.adapter.java.core.SnapshotEnvelope;
import com.github.j5ik2o.event.store.adapter.java.core.SnapshotReadResult;
import com.github.j5ik2o.event.store.adapter.java.memory.MemoryEventStore;
import com.github.j5ik2o.event.store.adapter.java.memory.MemoryStorage;
import com.github.j5ik2o.event.store.adapter.java.sqlite.SqliteEventStore;
import com.github.j5ik2o.event.store.adapter.java.sqlite.SqliteStorage;
import com.github.j5ik2o.event.store.adapter.java.sqlite.SqliteStorageConfig;
import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.List;
import java.util.Optional;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CompletionException;
import java.util.stream.Collectors;
import java.util.stream.Stream;

final class MbtModels {
  private MbtModels() {}

  public static final class MbtEvent {
    public long seqNr;

    public MbtEvent() {}

    public MbtEvent(long seqNr) {
      this.seqNr = seqNr;
    }
  }

  /**
   * Test-only aggregate carrying {@code appliedSeqNrs} (corresponding to Quint {@code SeqBits})
   * round-tripped through {@link JsonPayloadSerializer}.
   */
  public static final class MbtAggregate {
    public List<Long> appliedSeqNrs;

    public MbtAggregate() {
      this.appliedSeqNrs = new ArrayList<>();
    }

    public MbtAggregate(List<Long> appliedSeqNrs) {
      this.appliedSeqNrs = new ArrayList<>(appliedSeqNrs);
    }
  }

  interface StoreSession extends AutoCloseable {
    EventStore<MbtEvent, MbtAggregate> store();

    @Override
    void close() throws IOException;
  }

  interface StoreBackend {
    String name();

    StoreSession open() throws IOException;
  }

  static EventStoreConfig<MbtEvent, MbtAggregate> storeConfig() {
    return EventStoreConfig.<MbtEvent, MbtAggregate>builder()
        .payloadSerializer(JsonPayloadSerializer.of(MbtEvent.class))
        .snapshotSerializer(JsonPayloadSerializer.of(MbtAggregate.class))
        .build();
  }

  static StoreBackend memorySync() {
    return named(
        "memory-sync",
        () ->
            session(
                MemoryEventStore.create(MemoryStorage.create(), storeConfig()), null, null, null));
  }

  static StoreBackend memoryAsync() {
    return named(
        "memory-async",
        () ->
            session(
                new AsyncToSyncStore(
                    MemoryEventStore.createAsync(MemoryStorage.create(), storeConfig())),
                null,
                null,
                null));
  }

  static StoreBackend sqliteSync() {
    return named("sqlite-sync", () -> openSqlite("sync"));
  }

  static StoreBackend sqliteAsync() {
    return named("sqlite-async", () -> openSqlite("async"));
  }

  static StoreBackend sqliteOffloaded() {
    return named("sqlite-offloaded", () -> openSqlite("offloaded"));
  }

  private static StoreSession openSqlite(String mode) throws IOException {
    Path dir = Files.createTempDirectory("quint-mbt-sqlite-");
    SqliteStorage storage = null;
    try {
      Path dbFile = dir.resolve("events.db");
      SqliteStorageConfig cfg = SqliteStorageConfig.builder().build();
      SqliteStorage.initialize(dbFile, cfg);
      storage = SqliteStorage.open(dbFile, cfg);
      if ("sync".equals(mode)) {
        return session(SqliteEventStore.create(storage, storeConfig()), storage, null, dir);
      }
      if ("async".equals(mode)) {
        return session(
            new AsyncToSyncStore(SqliteEventStore.createAsync(storage, storeConfig())),
            storage,
            null,
            dir);
      }
      BlockingExecution exec = BlockingExecution.singleWorker(16);
      return session(
          new AsyncToSyncStore(SqliteEventStore.createOffloaded(storage, storeConfig(), exec)),
          storage,
          exec,
          dir);
    } catch (RuntimeException | Error failure) {
      if (storage != null) {
        try {
          storage.close();
        } catch (RuntimeException | Error closeFailure) {
          failure.addSuppressed(closeFailure);
        }
      }
      deleteDirectoryQuietly(dir, failure);
      throw failure;
    }
  }

  private static StoreBackend named(String name, SessionOpener opener) {
    return new StoreBackend() {
      @Override
      public String name() {
        return name;
      }

      @Override
      public StoreSession open() throws IOException {
        return opener.open();
      }
    };
  }

  private interface SessionOpener {
    StoreSession open() throws IOException;
  }

  private static StoreSession session(
      EventStore<MbtEvent, MbtAggregate> store,
      SqliteStorage storage,
      BlockingExecution execution,
      Path tempDir) {
    return new StoreSession() {
      @Override
      public EventStore<MbtEvent, MbtAggregate> store() {
        return store;
      }

      @Override
      public void close() throws IOException {
        Throwable primary = null;
        if (execution != null) {
          try {
            execution.close();
            execution.drained().toCompletableFuture().join();
          } catch (RuntimeException | Error failure) {
            primary = failure;
          }
        }
        if (storage != null) {
          try {
            storage.close();
          } catch (RuntimeException | Error failure) {
            if (primary == null) {
              primary = failure;
            } else {
              primary.addSuppressed(failure);
            }
          }
        }
        if (tempDir != null) {
          try {
            deleteDirectory(tempDir);
          } catch (IOException | RuntimeException | Error failure) {
            if (primary == null) {
              primary = failure;
            } else {
              primary.addSuppressed(failure);
            }
          }
        }
        if (primary instanceof IOException) {
          throw (IOException) primary;
        }
        if (primary instanceof RuntimeException) {
          throw (RuntimeException) primary;
        }
        if (primary instanceof Error) {
          throw (Error) primary;
        }
      }
    };
  }

  private static void deleteDirectory(Path dir) throws IOException {
    if (!Files.exists(dir)) {
      return;
    }
    try (Stream<Path> walk = Files.walk(dir)) {
      List<Path> paths = walk.sorted(Comparator.reverseOrder()).collect(Collectors.toList());
      for (Path path : paths) {
        Files.deleteIfExists(path);
      }
    }
  }

  private static void deleteDirectoryQuietly(Path dir, Throwable primary) {
    try {
      deleteDirectory(dir);
    } catch (IOException cleanupFailure) {
      primary.addSuppressed(cleanupFailure);
    }
  }

  static final class AsyncToSyncStore implements EventStore<MbtEvent, MbtAggregate> {
    private final AsyncEventStore<MbtEvent, MbtAggregate> delegate;

    AsyncToSyncStore(AsyncEventStore<MbtEvent, MbtAggregate> delegate) {
      this.delegate = delegate;
    }

    private static <T> T await(CompletableFuture<T> future) {
      try {
        return future.join();
      } catch (CompletionException ex) {
        if (ex.getCause() instanceof RuntimeException) {
          throw (RuntimeException) ex.getCause();
        }
        throw ex;
      }
    }

    @Override
    public void persistEvent(EventEnvelope<MbtEvent> event) {
      await(delegate.persistEvent(event));
    }

    @Override
    public void persistEventAndSnapshot(
        EventEnvelope<MbtEvent> event, SnapshotEnvelope<MbtAggregate> snapshot) {
      await(delegate.persistEventAndSnapshot(event, snapshot));
    }

    @Override
    public Optional<SnapshotReadResult<MbtAggregate>> getLatestSnapshotById(AggregateId id) {
      return await(delegate.getLatestSnapshotById(id));
    }

    @Override
    public List<EventEnvelope<MbtEvent>> getEventsByIdSinceSeqNr(AggregateId id, long seqNr) {
      return await(delegate.getEventsByIdSinceSeqNr(id, seqNr));
    }
  }
}
