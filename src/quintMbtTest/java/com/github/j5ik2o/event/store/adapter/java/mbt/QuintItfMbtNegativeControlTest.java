package com.github.j5ik2o.event.store.adapter.java.mbt;

import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.github.j5ik2o.event.store.adapter.java.core.AggregateId;
import com.github.j5ik2o.event.store.adapter.java.core.ContractViolationException;
import com.github.j5ik2o.event.store.adapter.java.core.EventEnvelope;
import com.github.j5ik2o.event.store.adapter.java.core.EventStore;
import com.github.j5ik2o.event.store.adapter.java.core.EventStoreInputValidation;
import com.github.j5ik2o.event.store.adapter.java.core.OptimisticLockException;
import com.github.j5ik2o.event.store.adapter.java.core.SnapshotEnvelope;
import com.github.j5ik2o.event.store.adapter.java.core.SnapshotReadResult;
import com.github.j5ik2o.event.store.adapter.java.mbt.MbtModels.MbtAggregate;
import com.github.j5ik2o.event.store.adapter.java.mbt.MbtModels.MbtEvent;
import com.github.j5ik2o.event.store.adapter.java.mbt.MbtModels.StoreBackend;
import com.github.j5ik2o.event.store.adapter.java.mbt.MbtModels.StoreSession;
import com.github.j5ik2o.event.store.adapter.java.mbt.QuintRunner.GeneratedTraces;
import com.github.j5ik2o.event.store.adapter.java.memory.MemoryEventStore;
import com.github.j5ik2o.event.store.adapter.java.memory.MemoryStorage;
import java.io.IOException;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.Optional;
import java.util.OptionalLong;
import java.util.function.Function;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;

final class QuintItfMbtNegativeControlTest {
  private static GeneratedTraces generated;
  private static List<ItfTrace> traces;

  @BeforeAll
  static void generateTraces() throws IOException, InterruptedException {
    generated = QuintRunner.generate(QuintItfMbtTest.HIGH_CONTENTION);
    traces = new ArrayList<>(generated.files.size());
    for (Path file : generated.files) {
      traces.add(ItfParser.parse(file, QuintItfMbtTest.HIGH_CONTENTION.aggregateIds));
    }
  }

  @AfterAll
  static void cleanupTraces() throws IOException {
    if (generated != null) {
      generated.close();
    }
  }

  @Test
  void detectsSwallowedOptimisticLockConflict() {
    StoreBackend broken =
        wrapMemory(
            "nc-swallow-occ",
            inner ->
                new DelegatingStore(inner) {
                  @Override
                  public void persistEvent(EventEnvelope<MbtEvent> event) {
                    try {
                      inner.persistEvent(event);
                    } catch (OptimisticLockException swallowedForNegativeControl) {
                      return;
                    }
                  }

                  @Override
                  public void persistEventAndSnapshot(
                      EventEnvelope<MbtEvent> event, SnapshotEnvelope<MbtAggregate> snapshot) {
                    try {
                      inner.persistEventAndSnapshot(event, snapshot);
                    } catch (OptimisticLockException swallowedForNegativeControl) {
                      return;
                    }
                  }
                });
    AssertionError error =
        assertThrows(
            AssertionError.class,
            () -> MbtReplayEngine.replayAll(QuintItfMbtTest.HIGH_CONTENTION, traces, broken));
    assertTrue(error.getMessage().contains("expected=OptimisticLock actual=NoError"));
  }

  @Test
  void detectsDroppedSnapshotPersistence() {
    StoreBackend broken =
        wrapMemory(
            "nc-drop-snapshot",
            inner ->
                new DelegatingStore(inner) {
                  @Override
                  public void persistEventAndSnapshot(
                      EventEnvelope<MbtEvent> event, SnapshotEnvelope<MbtAggregate> snapshot) {
                    EventStoreInputValidation.checkEventAndSnapshot(event, snapshot);
                    inner.persistEvent(event);
                  }
                });
    AssertionError error =
        assertThrows(
            AssertionError.class,
            () -> MbtReplayEngine.replayAll(QuintItfMbtTest.HIGH_CONTENTION, traces, broken));
    assertTrue(error.getMessage().contains("store.snapSeq"));
  }

  @Test
  void detectsMisclassifiedContractViolation() {
    StoreBackend broken =
        wrapMemory(
            "nc-misclassify-contract",
            inner ->
                new DelegatingStore(inner) {
                  @Override
                  public void persistEvent(EventEnvelope<MbtEvent> event) {
                    try {
                      inner.persistEvent(event);
                    } catch (ContractViolationException ex) {
                      throw new OptimisticLockException(
                          event.aggregateId(), event.seqNr(), OptionalLong.empty(), ex);
                    }
                  }

                  @Override
                  public void persistEventAndSnapshot(
                      EventEnvelope<MbtEvent> event, SnapshotEnvelope<MbtAggregate> snapshot) {
                    try {
                      inner.persistEventAndSnapshot(event, snapshot);
                    } catch (ContractViolationException ex) {
                      throw new OptimisticLockException(
                          event.aggregateId(), event.seqNr(), OptionalLong.empty(), ex);
                    }
                  }
                });
    AssertionError error =
        assertThrows(
            AssertionError.class,
            () -> MbtReplayEngine.replayAll(QuintItfMbtTest.HIGH_CONTENTION, traces, broken));
    assertTrue(error.getMessage().contains("actual=OptimisticLock"));
  }

  private static StoreBackend wrapMemory(
      String name,
      Function<EventStore<MbtEvent, MbtAggregate>, EventStore<MbtEvent, MbtAggregate>> wrapper) {
    return new StoreBackend() {
      @Override
      public String name() {
        return name;
      }

      @Override
      public StoreSession open() {
        EventStore<MbtEvent, MbtAggregate> inner =
            MemoryEventStore.create(MemoryStorage.create(), MbtModels.storeConfig());
        EventStore<MbtEvent, MbtAggregate> wrapped = wrapper.apply(inner);
        return new StoreSession() {
          @Override
          public EventStore<MbtEvent, MbtAggregate> store() {
            return wrapped;
          }

          @Override
          public void close() {}
        };
      }
    };
  }

  private abstract static class DelegatingStore implements EventStore<MbtEvent, MbtAggregate> {
    private final EventStore<MbtEvent, MbtAggregate> delegate;

    DelegatingStore(EventStore<MbtEvent, MbtAggregate> delegate) {
      this.delegate = delegate;
    }

    @Override
    public void persistEvent(EventEnvelope<MbtEvent> event) {
      delegate.persistEvent(event);
    }

    @Override
    public void persistEventAndSnapshot(
        EventEnvelope<MbtEvent> event, SnapshotEnvelope<MbtAggregate> snapshot) {
      delegate.persistEventAndSnapshot(event, snapshot);
    }

    @Override
    public Optional<SnapshotReadResult<MbtAggregate>> getLatestSnapshotById(AggregateId id) {
      return delegate.getLatestSnapshotById(id);
    }

    @Override
    public List<EventEnvelope<MbtEvent>> getEventsByIdSinceSeqNr(AggregateId id, long seqNr) {
      return delegate.getEventsByIdSinceSeqNr(id, seqNr);
    }
  }
}
