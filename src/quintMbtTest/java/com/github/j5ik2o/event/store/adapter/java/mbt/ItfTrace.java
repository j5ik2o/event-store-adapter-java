package com.github.j5ik2o.event.store.adapter.java.mbt;

import java.util.Collections;
import java.util.List;
import java.util.Map;
import java.util.OptionalLong;
import java.util.Set;
import java.util.TreeMap;
import java.util.TreeSet;

final class ItfTrace {
  final String fileName;
  final String statePrefix;
  final List<State> states;

  ItfTrace(String fileName, String statePrefix, List<State> states) {
    this.fileName = fileName;
    this.statePrefix = statePrefix;
    this.states = Collections.unmodifiableList(states);
  }

  static final class State {
    final int index;
    final String actionTaken;
    final OptionalLong pickedWriter;
    final OptionalLong pickedAggregate;
    final Map<Long, Long> headSeq;
    final Map<Long, Long> snapSeq;
    final Map<Long, Set<Long>> snapBits;
    final Map<Long, WriterSnapshot> writers;

    State(
        int index,
        String actionTaken,
        OptionalLong pickedWriter,
        OptionalLong pickedAggregate,
        Map<Long, Long> headSeq,
        Map<Long, Long> snapSeq,
        Map<Long, Set<Long>> snapBits,
        Map<Long, WriterSnapshot> writers) {
      this.index = index;
      this.actionTaken = actionTaken;
      this.pickedWriter = pickedWriter;
      this.pickedAggregate = pickedAggregate;
      this.headSeq = Collections.unmodifiableMap(new TreeMap<>(headSeq));
      this.snapSeq = Collections.unmodifiableMap(new TreeMap<>(snapSeq));
      this.snapBits = Collections.unmodifiableMap(new TreeMap<>(snapBits));
      this.writers = Collections.unmodifiableMap(new TreeMap<>(writers));
    }
  }

  static final class WriterSnapshot {
    final String phase;
    final long aid;
    final long observedHeadSeq;
    final boolean observedHasSnap;
    final long observedSnapSeq;
    final Set<Long> observedSnapBits;
    final long loadedSeqNr;
    final Set<Long> loadedBits;
    final boolean hadConflict;
    final String lastError;

    WriterSnapshot(
        String phase,
        long aid,
        long observedHeadSeq,
        boolean observedHasSnap,
        long observedSnapSeq,
        Set<Long> observedSnapBits,
        long loadedSeqNr,
        Set<Long> loadedBits,
        boolean hadConflict,
        String lastError) {
      this.phase = phase;
      this.aid = aid;
      this.observedHeadSeq = observedHeadSeq;
      this.observedHasSnap = observedHasSnap;
      this.observedSnapSeq = observedSnapSeq;
      this.observedSnapBits = Collections.unmodifiableSet(new TreeSet<>(observedSnapBits));
      this.loadedSeqNr = loadedSeqNr;
      this.loadedBits = Collections.unmodifiableSet(new TreeSet<>(loadedBits));
      this.hadConflict = hadConflict;
      this.lastError = lastError;
    }
  }
}
