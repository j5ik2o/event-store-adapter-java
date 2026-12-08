package com.github.j5ik2o.event.store.adapter.java.mbt;

import com.github.j5ik2o.event.store.adapter.java.core.EventEnvelope;
import com.github.j5ik2o.event.store.adapter.java.core.EventStore;
import com.github.j5ik2o.event.store.adapter.java.core.SnapshotEnvelope;
import com.github.j5ik2o.event.store.adapter.java.core.SnapshotReadResult;
import com.github.j5ik2o.event.store.adapter.java.mbt.ItfTrace.State;
import com.github.j5ik2o.event.store.adapter.java.mbt.ItfTrace.WriterSnapshot;
import com.github.j5ik2o.event.store.adapter.java.mbt.MbtModels.MbtAggregate;
import com.github.j5ik2o.event.store.adapter.java.mbt.MbtModels.MbtEvent;
import com.github.j5ik2o.event.store.adapter.java.mbt.MbtModels.StoreBackend;
import com.github.j5ik2o.event.store.adapter.java.mbt.MbtModels.StoreSession;
import com.github.j5ik2o.event.store.adapter.java.mbt.MbtStateVerifier.StepContext;
import com.github.j5ik2o.event.store.adapter.java.mbt.QuintRunner.ProfileConfig;
import java.io.IOException;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.TreeSet;

final class MbtReplayEngine {
  private MbtReplayEngine() {}

  static final class ReplaySummary {
    int traces;
    int steps;
    int eventOnlyCommits;
    int eventAndSnapCommits;
    int conflicts;
    int retries;
    int retrySuccesses;
    int gapRejects;
    int zeroSeqRejects;
    int mismatchSnapRejects;
    long elapsedMs;
  }

  private static final class WriterLocal {
    long aid;
    long observedHeadSeq;
    boolean observedHasSnap;
    long observedSnapSeq;
    Set<Long> observedSnapBits = new TreeSet<>();
    long loadedSeqNr;
    Set<Long> loadedBits = new TreeSet<>();
  }

  static ReplaySummary replayAll(ProfileConfig profile, List<ItfTrace> traces, StoreBackend backend)
      throws IOException {
    ReplaySummary summary = new ReplaySummary();
    long startNanos = System.nanoTime();
    for (ItfTrace trace : traces) {
      replayTrace(profile, trace, backend, summary);
    }
    summary.elapsedMs = (System.nanoTime() - startNanos) / 1_000_000L;
    return summary;
  }

  private static void replayTrace(
      ProfileConfig profile, ItfTrace trace, StoreBackend backend, ReplaySummary summary)
      throws IOException {
    try (StoreSession session = backend.open()) {
      EventStore<MbtEvent, MbtAggregate> store = session.store();
      Map<Long, WriterLocal> writers = new HashMap<>();
      summary.traces++;
      for (int i = 1; i < trace.states.size(); i++) {
        State prev = trace.states.get(i - 1);
        State curr = trace.states.get(i);
        StepContext ctx =
            new StepContext(profile, backend.name(), trace.fileName, i, curr.actionTaken);
        summary.steps++;
        executeStep(ctx, prev, curr, store, writers, summary);
        MbtStateVerifier.verifyStoreState(ctx, curr, store);
      }
    }
  }

  private static void executeStep(
      StepContext ctx,
      State prev,
      State curr,
      EventStore<MbtEvent, MbtAggregate> store,
      Map<Long, WriterLocal> writers,
      ReplaySummary summary) {
    long w =
        curr.pickedWriter.orElseThrow(() ->
            new AssertionError("Missing nondetPick w at " + ctx.traceFile + " step=" + ctx.step));
    WriterLocal wl = writers.computeIfAbsent(w, ignored -> new WriterLocal());
    WriterSnapshot prevW = prev.writers.get(w);
    WriterSnapshot expW = curr.writers.get(w);

    switch (ctx.action) {
      case "readLatestSnapshot":
        runReadLatestSnapshot(ctx, curr, store, wl, expW);
        return;
      case "retryReadLatestSnapshot":
        summary.retries++;
        ctx.assertEq("prev.phase", "Conflict", prevW.phase);
        ctx.assertEq("writer.aid", prevW.aid, wl.aid);
        runSnapshotRead(ctx, store, wl, wl.aid, expW);
        return;
      case "readEventsSince":
        ctx.assertEq("writer.aid", prevW.aid, wl.aid);
        runReadEventsSince(ctx, store, wl, expW);
        return;
      case "persistEvent":
        ctx.assertEq("writer.aid", prevW.aid, wl.aid);
        runPersistEvent(ctx, store, writers, w, wl, prevW, expW, summary);
        return;
      case "persistEventAndSnapshot":
        ctx.assertEq("writer.aid", prevW.aid, wl.aid);
        runPersistEventAndSnapshot(ctx, store, writers, w, wl, prevW, expW, summary);
        return;
      case "finishReadOnly":
        ctx.assertEq("writer.aid", prevW.aid, wl.aid);
        writers.put(w, new WriterLocal());
        return;
      case "attemptGapWrite":
        summary.gapRejects++;
        runAttemptGapWrite(ctx, prev, curr, store, expW);
        return;
      case "attemptZeroSeqWrite":
        summary.zeroSeqRejects++;
        runAttemptZeroSeqWrite(ctx, curr, store, expW);
        return;
      case "attemptMismatchedSnapshotWrite":
        summary.mismatchSnapRejects++;
        ctx.assertEq("writer.aid", prevW.aid, wl.aid);
        runAttemptMismatchedSnapshotWrite(ctx, store, wl, expW);
        return;
      default:
        throw new AssertionError("Unsupported action: " + ctx.action);
    }
  }

  private static void runReadLatestSnapshot(
      StepContext ctx,
      State curr,
      EventStore<MbtEvent, MbtAggregate> store,
      WriterLocal wl,
      WriterSnapshot expW) {
    long aid =
        curr.pickedAggregate.orElseThrow(
            () -> new AssertionError("Missing nondetPick a for readLatestSnapshot"));
    wl.aid = aid;
    runSnapshotRead(ctx, store, wl, aid, expW);
  }

  private static void runSnapshotRead(
      StepContext ctx,
      EventStore<MbtEvent, MbtAggregate> store,
      WriterLocal wl,
      long aid,
      WriterSnapshot expW) {
    SnapshotReadResult<MbtAggregate> result =
        store.getLatestSnapshotById(MbtStateVerifier.aggregateId(aid)).orElse(null);
    if (result == null) {
      wl.observedHeadSeq = 0;
      wl.observedHasSnap = false;
      wl.observedSnapSeq = 0;
      wl.observedSnapBits = new TreeSet<>();
    } else {
      wl.observedHeadSeq = result.headSeqNr();
      SnapshotEnvelope<MbtAggregate> snap = result.snapshot().orElse(null);
      if (snap != null) {
        wl.observedHasSnap = true;
        wl.observedSnapSeq = snap.seqNr();
        wl.observedSnapBits = new TreeSet<>(snap.aggregate().appliedSeqNrs);
      } else {
        wl.observedHasSnap = false;
        wl.observedSnapSeq = 0;
        wl.observedSnapBits = new TreeSet<>();
      }
    }
    ctx.assertEq("observedHeadSeq", expW.observedHeadSeq, wl.observedHeadSeq);
    ctx.assertEq("observedHasSnap", expW.observedHasSnap, wl.observedHasSnap);
    ctx.assertEq("observedSnapSeq", expW.observedSnapSeq, wl.observedSnapSeq);
    ctx.assertEq("observedSnapBits", expW.observedSnapBits, wl.observedSnapBits);
  }

  private static void runReadEventsSince(
      StepContext ctx,
      EventStore<MbtEvent, MbtAggregate> store,
      WriterLocal wl,
      WriterSnapshot expW) {
    long startSeq = wl.observedHeadSeq == 0 ? 1 : (wl.observedHasSnap ? wl.observedSnapSeq + 1 : 1);
    long baseSeq = wl.observedHeadSeq == 0 ? 0 : (wl.observedHasSnap ? wl.observedSnapSeq : 0);
    Set<Long> restored =
        (wl.observedHeadSeq == 0 || !wl.observedHasSnap)
            ? new TreeSet<>()
            : new TreeSet<>(wl.observedSnapBits);
    List<EventEnvelope<MbtEvent>> events =
        store.getEventsByIdSinceSeqNr(MbtStateVerifier.aggregateId(wl.aid), startSeq);
    long restoredSeq = baseSeq;
    for (EventEnvelope<MbtEvent> event : events) {
      restored.add(event.seqNr());
      if (event.seqNr() > restoredSeq) {
        restoredSeq = event.seqNr();
      }
    }
    wl.loadedSeqNr = restoredSeq;
    wl.loadedBits = restored;
    ctx.assertEq("loadedSeqNr", expW.loadedSeqNr, wl.loadedSeqNr);
    ctx.assertEq("loadedBits", expW.loadedBits, wl.loadedBits);
  }

  private static void runPersistEvent(
      StepContext ctx,
      EventStore<MbtEvent, MbtAggregate> store,
      Map<Long, WriterLocal> writers,
      long w,
      WriterLocal wl,
      WriterSnapshot prevW,
      WriterSnapshot expW,
      ReplaySummary summary) {
    long nextSeq = wl.loadedSeqNr + 1;
    EventEnvelope<MbtEvent> event = MbtStateVerifier.buildEvent(wl.aid, nextSeq);
    String actualError = "NoError";
    try {
      store.persistEvent(event);
      summary.eventOnlyCommits++;
      if (prevW.hadConflict) {
        summary.retrySuccesses++;
      }
    } catch (RuntimeException ex) {
      actualError = MbtStateVerifier.classifyException(ex);
      if ("OptimisticLock".equals(actualError)) {
        summary.conflicts++;
      }
    }
    ctx.assertEq("error", expW.lastError, actualError);
    if ("NoError".equals(actualError)) {
      writers.put(w, new WriterLocal());
    }
  }

  private static void runPersistEventAndSnapshot(
      StepContext ctx,
      EventStore<MbtEvent, MbtAggregate> store,
      Map<Long, WriterLocal> writers,
      long w,
      WriterLocal wl,
      WriterSnapshot prevW,
      WriterSnapshot expW,
      ReplaySummary summary) {
    long nextSeq = wl.loadedSeqNr + 1;
    Set<Long> nextBits = new TreeSet<>(wl.loadedBits);
    nextBits.add(nextSeq);
    EventEnvelope<MbtEvent> event = MbtStateVerifier.buildEvent(wl.aid, nextSeq);
    SnapshotEnvelope<MbtAggregate> snapshot =
        SnapshotEnvelope.<MbtAggregate>builder()
            .seqNr(nextSeq)
            .manifest("MbtAggregate")
            .aggregate(new MbtAggregate(new ArrayList<>(nextBits)))
            .build();
    String actualError = "NoError";
    try {
      store.persistEventAndSnapshot(event, snapshot);
      summary.eventAndSnapCommits++;
      if (prevW.hadConflict) {
        summary.retrySuccesses++;
      }
    } catch (RuntimeException ex) {
      actualError = MbtStateVerifier.classifyException(ex);
      if ("OptimisticLock".equals(actualError)) {
        summary.conflicts++;
      }
    }
    ctx.assertEq("error", expW.lastError, actualError);
    if ("NoError".equals(actualError)) {
      writers.put(w, new WriterLocal());
    }
  }

  private static void runAttemptGapWrite(
      StepContext ctx,
      State prev,
      State curr,
      EventStore<MbtEvent, MbtAggregate> store,
      WriterSnapshot expW) {
    long aid =
        curr.pickedAggregate.orElseThrow(
            () -> new AssertionError("Missing nondetPick a for attemptGapWrite"));
    long gapSeq = prev.headSeq.get(aid) + 2;
    String actualError = "NoError";
    try {
      store.persistEvent(MbtStateVerifier.buildEvent(aid, gapSeq));
    } catch (RuntimeException ex) {
      actualError = MbtStateVerifier.classifyException(ex);
    }
    ctx.assertEq("error", expW.lastError, actualError);
  }

  private static void runAttemptZeroSeqWrite(
      StepContext ctx, State curr, EventStore<MbtEvent, MbtAggregate> store, WriterSnapshot expW) {
    long aid =
        curr.pickedAggregate.orElseThrow(
            () -> new AssertionError("Missing nondetPick a for attemptZeroSeqWrite"));
    String actualError = "NoError";
    try {
      EventEnvelope<MbtEvent> event = MbtStateVerifier.buildEvent(aid, 0);
      store.persistEvent(event);
    } catch (RuntimeException ex) {
      actualError = MbtStateVerifier.classifyException(ex);
    }
    ctx.assertEq("error", expW.lastError, actualError);
  }

  private static void runAttemptMismatchedSnapshotWrite(
      StepContext ctx,
      EventStore<MbtEvent, MbtAggregate> store,
      WriterLocal wl,
      WriterSnapshot expW) {
    long nextSeq = wl.loadedSeqNr + 1;
    EventEnvelope<MbtEvent> event = MbtStateVerifier.buildEvent(wl.aid, nextSeq);
    SnapshotEnvelope<MbtAggregate> snapshot =
        SnapshotEnvelope.<MbtAggregate>builder()
            .seqNr(nextSeq + 1)
            .manifest("MbtAggregate")
            .aggregate(new MbtAggregate(new ArrayList<>(wl.loadedBits)))
            .build();
    String actualError = "NoError";
    try {
      store.persistEventAndSnapshot(event, snapshot);
    } catch (RuntimeException ex) {
      actualError = MbtStateVerifier.classifyException(ex);
    }
    ctx.assertEq("error", expW.lastError, actualError);
  }
}
