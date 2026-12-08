package com.github.j5ik2o.event.store.adapter.java.mbt;

import com.github.j5ik2o.event.store.adapter.java.core.AggregateId;
import com.github.j5ik2o.event.store.adapter.java.core.ContractViolationException;
import com.github.j5ik2o.event.store.adapter.java.core.ErrorCategory;
import com.github.j5ik2o.event.store.adapter.java.core.EventEnvelope;
import com.github.j5ik2o.event.store.adapter.java.core.EventStore;
import com.github.j5ik2o.event.store.adapter.java.core.OptimisticLockException;
import com.github.j5ik2o.event.store.adapter.java.core.SnapshotEnvelope;
import com.github.j5ik2o.event.store.adapter.java.core.SnapshotReadResult;
import com.github.j5ik2o.event.store.adapter.java.mbt.ItfTrace.State;
import com.github.j5ik2o.event.store.adapter.java.mbt.MbtModels.MbtAggregate;
import com.github.j5ik2o.event.store.adapter.java.mbt.MbtModels.MbtEvent;
import com.github.j5ik2o.event.store.adapter.java.mbt.QuintRunner.ProfileConfig;
import java.time.Instant;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Set;
import java.util.TreeSet;
import java.util.stream.Collectors;

final class MbtStateVerifier {
  private static final Instant FIXED_OCCURRED_AT = Instant.parse("2026-01-01T00:00:00Z");

  private MbtStateVerifier() {}

  static final class StepContext {
    final ProfileConfig profile;
    final String backend;
    final String traceFile;
    final int step;
    final String action;

    StepContext(ProfileConfig profile, String backend, String traceFile, int step, String action) {
      this.profile = profile;
      this.backend = backend;
      this.traceFile = traceFile;
      this.step = step;
      this.action = action;
    }

    void assertEq(String field, Object expected, Object actual) {
      if (!Objects.equals(expected, actual)) {
        throw new AssertionError(
            String.format(
                "MBT mismatch: profile=%s backend=%s seed=%d maxSteps=%d nTraces=%d"
                    + " trace=%s step=%d action=%s field=%s expected=%s actual=%s"
                    + " | reproduce: %s",
                profile.mainModule,
                backend,
                profile.seed,
                profile.maxSteps,
                profile.traceCount,
                traceFile,
                step,
                action,
                field,
                expected,
                actual,
                profile.reproduceCommand()));
      }
    }
  }

  static void verifyStoreState(
      StepContext ctx, State curr, EventStore<MbtEvent, MbtAggregate> store) {
    for (Map.Entry<Long, Long> entry : curr.headSeq.entrySet()) {
      long aid = entry.getKey();
      long expHead = entry.getValue();
      long expSnap = curr.snapSeq.get(aid);
      Set<Long> expBits = curr.snapBits.get(aid);

      SnapshotReadResult<MbtAggregate> snapRes =
          store.getLatestSnapshotById(aggregateId(aid)).orElse(null);
      long actHead = snapRes == null ? 0L : snapRes.headSeqNr();
      SnapshotEnvelope<MbtAggregate> snap =
          snapRes == null ? null : snapRes.snapshot().orElse(null);
      long actSnap = snap == null ? 0L : snap.seqNr();
      Set<Long> actBits =
          snap == null ? new TreeSet<>() : new TreeSet<>(snap.aggregate().appliedSeqNrs);

      ctx.assertEq("store.headSeq(a=" + aid + ")", expHead, actHead);
      ctx.assertEq("store.snapSeq(a=" + aid + ")", expSnap, actSnap);
      ctx.assertEq("store.snapBits(a=" + aid + ")", expBits, actBits);

      List<Long> actSeqs =
          store.getEventsByIdSinceSeqNr(aggregateId(aid), 1).stream()
              .map(EventEnvelope::seqNr)
              .collect(Collectors.toList());
      List<Long> expSeqs = new ArrayList<>();
      for (long s = 1; s <= expHead; s++) {
        expSeqs.add(s);
      }
      ctx.assertEq("store.journal(a=" + aid + ")", expSeqs, actSeqs);
    }
  }

  static EventEnvelope<MbtEvent> buildEvent(long aid, long seqNr) {
    return EventEnvelope.<MbtEvent>builder()
        .aggregateId(aggregateId(aid))
        .seqNr(seqNr)
        .occurredAt(FIXED_OCCURRED_AT)
        .manifest("MbtEvent")
        .payload(new MbtEvent(seqNr))
        .build();
  }

  static AggregateId aggregateId(long aid) {
    return AggregateId.of("order", "agg-" + aid);
  }

  static String classifyException(Throwable failure) {
    if (failure instanceof OptimisticLockException) {
      if (((OptimisticLockException) failure).category() != ErrorCategory.OPTIMISTIC_LOCK) {
        throw new AssertionError("Unexpected category for OptimisticLockException");
      }
      return "OptimisticLock";
    }
    if (failure instanceof ContractViolationException) {
      ContractViolationException cve = (ContractViolationException) failure;
      if (cve.category() != ErrorCategory.CONTRACT_VIOLATION) {
        throw new AssertionError("Unexpected category for ContractViolationException");
      }
      switch (cve.rule()) {
        case "W-6":
          return "ContractViolationZeroSeq";
        case "W-8":
          return "ContractViolationGap";
        case "W-9":
          return "ContractViolationSnapSeq";
        default:
          throw new AssertionError("Unexpected ContractViolation rule: " + cve.rule(), failure);
      }
    }
    throw new AssertionError(
        "Unexpected exception: " + failure.getClass().getName() + ": " + failure.getMessage(),
        failure);
  }
}
