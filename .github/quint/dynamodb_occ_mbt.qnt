// -*- mode: Bluespec; -*-
//
// event-store-adapter-java 向け Quint ITF トレース再生 MBT 用ラッパー。
// 既存の .github/quint/dynamodb_occ.qnt を無変更のまま qualified import し、
// Memory / SQLite の単一原子読取り API（getLatestSnapshotById）に対応する
// 単一ステップ遷移 stepMbt と 2 プロファイルを提供する。
module dynamodb_occ_mbt {
  const AGGREGATES: Set[int]
  const WRITERS: Set[int]
  const MAX_SEQ: int

  import dynamodb_occ(
    AGGREGATES = AGGREGATES,
    WRITERS = WRITERS,
    MAX_SEQ = MAX_SEQ,
    CHECK_HEAD_OCC = true,
    CHECK_JOURNAL_NOT_EXISTS = true,
    CHECK_SNAPSHOT_SEQ_MATCH = true,
    ATOMIC_TX = true,
    REPLAY_FROM_SNAP_PLUS_ONE = true
  ) as occ from "./dynamodb_occ"

  action readLatestSnapshot(w: int, a: int): bool = all {
    WRITERS.contains(w),
    AGGREGATES.contains(a),
    occ::writers.get(w).phase == occ::Idle,
    val hSeq = occ::headSeq.get(a)
    val curSnapSeq = occ::snapSeq.get(a)
    val hasSnap = hSeq > 0 and curSnapSeq > 0
    val obsSnapSeq = if (hasSnap) curSnapSeq else 0
    val obsSnapBits = if (hasSnap) occ::snapBits.get(a) else occ::emptyBits
    val nextW = {
      ...occ::idleWriter,
      phase: occ::SnapshotReadDone,
      aid: a,
      observedHeadSeq: hSeq,
      observedHasSnap: hasSnap,
      observedSnapSeq: obsSnapSeq,
      observedSnapBits: obsSnapBits,
    }
    all {
      occ::journal' = occ::journal,
      occ::headSeq' = occ::headSeq,
      occ::headLastEventId' = occ::headLastEventId,
      occ::snapSeq' = occ::snapSeq,
      occ::snapBits' = occ::snapBits,
      occ::writers' = occ::writers.put(w, nextW),
      occ::nextEventId' = occ::nextEventId,
      occ::commitLog' = occ::commitLog,
      occ::commitCount' = occ::commitCount,
      occ::flags' = occ::flags,
    },
  }

  action retryReadLatestSnapshot(w: int): bool = all {
    WRITERS.contains(w),
    occ::writers.get(w).phase == occ::Conflict,
    val curW = occ::writers.get(w)
    val a = curW.aid
    val hSeq = occ::headSeq.get(a)
    val curSnapSeq = occ::snapSeq.get(a)
    val hasSnap = hSeq > 0 and curSnapSeq > 0
    val obsSnapSeq = if (hasSnap) curSnapSeq else 0
    val obsSnapBits = if (hasSnap) occ::snapBits.get(a) else occ::emptyBits
    val nextW = {
      ...occ::idleWriter,
      phase: occ::SnapshotReadDone,
      aid: a,
      observedHeadSeq: hSeq,
      observedHasSnap: hasSnap,
      observedSnapSeq: obsSnapSeq,
      observedSnapBits: obsSnapBits,
      hadConflict: true,
    }
    all {
      occ::journal' = occ::journal,
      occ::headSeq' = occ::headSeq,
      occ::headLastEventId' = occ::headLastEventId,
      occ::snapSeq' = occ::snapSeq,
      occ::snapBits' = occ::snapBits,
      occ::writers' = occ::writers.put(w, nextW),
      occ::nextEventId' = occ::nextEventId,
      occ::commitLog' = occ::commitLog,
      occ::commitCount' = occ::commitCount,
      occ::flags' = occ::flags,
    },
  }

  action readEventsSince(w: int): bool = occ::readEventsSince(w)
  action persistEvent(w: int): bool = occ::persistEvent(w)
  action persistEventAndSnapshot(w: int): bool = occ::persistEventAndSnapshot(w)
  action finishReadOnly(w: int): bool = occ::finishReadOnly(w)
  action attemptGapWrite(w: int, a: int): bool = occ::attemptGapWrite(w, a)
  action attemptZeroSeqWrite(w: int, a: int): bool = occ::attemptZeroSeqWrite(w, a)
  action attemptMismatchedSnapshotWrite(w: int): bool = occ::attemptMismatchedSnapshotWrite(w)

  action init: bool = occ::init

  action stepMbt: bool = any {
    {
      nondet w = WRITERS.oneOf()
      nondet a = AGGREGATES.oneOf()
      readLatestSnapshot(w, a)
    },
    {
      nondet w = WRITERS.oneOf()
      readEventsSince(w)
    },
    {
      nondet w = WRITERS.oneOf()
      persistEvent(w)
    },
    {
      nondet w = WRITERS.oneOf()
      persistEventAndSnapshot(w)
    },
    {
      nondet w = WRITERS.oneOf()
      retryReadLatestSnapshot(w)
    },
    {
      nondet w = WRITERS.oneOf()
      finishReadOnly(w)
    },
    {
      nondet w = WRITERS.oneOf()
      nondet a = AGGREGATES.oneOf()
      attemptGapWrite(w, a)
    },
    {
      nondet w = WRITERS.oneOf()
      nondet a = AGGREGATES.oneOf()
      attemptZeroSeqWrite(w, a)
    },
    {
      nondet w = WRITERS.oneOf()
      attemptMismatchedSnapshotWrite(w)
    },
  }

  action step: bool = stepMbt
  val safety: bool = occ::safety
}

module dynamodbOccMbt {
  import dynamodb_occ_mbt(
    AGGREGATES = 1.to(2),
    WRITERS = 1.to(3),
    MAX_SEQ = 4
  ).*
}

module dynamodbOccMbtHighContention {
  import dynamodb_occ_mbt(
    AGGREGATES = Set(1),
    WRITERS = 1.to(3),
    MAX_SEQ = 5
  ).*
}
