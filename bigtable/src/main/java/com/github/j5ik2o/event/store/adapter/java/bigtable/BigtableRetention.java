package com.github.j5ik2o.event.store.adapter.java.bigtable;

import com.github.j5ik2o.event.store.adapter.java.core.AggregateId;
import com.github.j5ik2o.event.store.adapter.java.core.RetentionFailure;
import com.github.j5ik2o.event.store.adapter.java.core.RetentionMode;
import com.google.cloud.bigtable.data.v2.models.Filters;
import com.google.cloud.bigtable.data.v2.models.Mutation;
import com.google.cloud.bigtable.data.v2.models.Row;
import com.google.protobuf.ByteString;
import java.util.ArrayList;
import java.util.Collections;
import java.util.List;
import java.util.Optional;
import java.util.OptionalLong;
import java.util.TreeSet;

/**
 * Snapshot history retention (BT-11, BT-12, BT-13). Old history rows are retired in one conditional
 * update each; events and the retired marker stay. A failure is returned as a value and never
 * changes the committed append.
 */
final class BigtableRetention {
  static final long MAX_PAGE_SIZE = 1024L;

  private BigtableRetention() {}

  /** Computes the initial reverse-scan page size in [3, MAX_PAGE_SIZE] without int overflow. */
  static long initialPageSize(int keep) {
    return Math.min((long) keep + 2L, MAX_PAGE_SIZE);
  }

  static Optional<RetentionFailure> retain(BigtableStorage storage, AggregateId id, long h) {
    RetentionMode mode = storage.config.retentionPolicy().mode().get();
    try {
      int keep = storage.config.retentionPolicy().keepCount().getAsInt();
      ByteString prefix = storage.prefix(id.asString());
      TreeSet<Long> history = readHistory(storage, id, prefix, h, keep);
      List<Long> expired = new ArrayList<>();
      int index = 0;
      for (Long seqNr : history) {
        if (index++ >= keep) {
          expired.add(seqNr);
        }
      }
      if (expired.isEmpty()) {
        return Optional.empty();
      }
      // Retire oldest-first so partial failures and concurrent writers preserve the retired-prefix
      // monotonicity invariant (no active row older than a retired row).
      Collections.reverse(expired);
      storage.hooks.beforeRetentionDelete(id, expired);
      for (long seqNr : expired) {
        retire(storage, prefix, seqNr);
      }
      return Optional.empty();
    } catch (RuntimeException failure) {
      return Optional.of(new RetentionFailure(id, mode, failure));
    }
  }

  /**
   * Active history in [1, h] read in reverse pages until the first retired boundary or seq 1,
   * including the committed tail if it has yet to be written out.
   */
  private static TreeSet<Long> readHistory(
      BigtableStorage storage, AggregateId id, ByteString prefix, long h, int keep) {
    Filters.Filter stateFilter =
        BigtableRows.latestCellOf(BigtableRows.HISTORY, BigtableRows.STATE);
    // BT-5 leaves the event cell on every written row, including one with no history state.
    Filters.Filter firstPageFilter =
        Filters.FILTERS
            .interleave()
            .filter(stateFilter)
            .filter(
                Filters.FILTERS
                    .chain()
                    .filter(Filters.FILTERS.key().exactMatch(BigtableKey.journalRowKey(prefix, h)))
                    .filter(BigtableRows.latestCellOf(BigtableRows.EVENT, BigtableRows.ENVELOPE))
                    .filter(Filters.FILTERS.value().strip()));
    ByteString start = BigtableKey.journalRowKey(prefix, 1);
    List<Long> active = new ArrayList<>();
    boolean tailWritten = false;
    long upperExclusive = h + 1;
    long pageSize = initialPageSize(keep);
    while (upperExclusive > 1) {
      Filters.Filter filter = upperExclusive == h + 1 ? firstPageFilter : stateFilter;
      List<Row> rows =
          BigtableRows.readRangeReverse(
              storage.data,
              storage.config.journalTableId(),
              start,
              BigtableKey.journalRowKey(prefix, upperExclusive),
              filter,
              pageSize);
      boolean sawRetired = false;
      long minSeq = upperExclusive;
      for (Row row : rows) {
        OptionalLong seqOpt = BigtableKey.journalSeqNr(prefix, row.getKey());
        if (!seqOpt.isPresent()) {
          throw BigtableRead.invalid("a journal row key does not hold a seq_nr");
        }
        long seq = seqOpt.getAsLong();
        if (seq >= minSeq) {
          throw BigtableRead.invalid("a reverse journal scan returned an out-of-order seq_nr");
        }
        minSeq = seq;
        if (seq == h) {
          tailWritten = true;
        }
        ByteString state = BigtableRows.value(row, BigtableRows.HISTORY, BigtableRows.STATE);
        if (BigtableRows.ACTIVE.equals(state)) {
          active.add(seq);
        } else if (BigtableRows.RETIRED.equals(state)) {
          sawRetired = true;
          break;
        } else if (state != null) {
          throw BigtableRead.invalid("a journal row holds an unknown history state");
        }
      }
      if (sawRetired || rows.size() < pageSize || minSeq <= 1) {
        break;
      }
      upperExclusive = minSeq;
      pageSize = Math.min(pageSize * 2L, MAX_PAGE_SIZE);
    }
    Collections.reverse(active);
    TreeSet<Long> history = new TreeSet<>(Collections.reverseOrder());
    history.addAll(storage.hooks.readHistory(id, active));
    if (!tailWritten) {
      history.add(h);
    }
    return history;
  }

  /**
   * Deletes the history envelope and marks the row retired, in one conditional update that applies
   * only while the state is active. The event cells are kept.
   */
  private static void retire(BigtableStorage storage, ByteString prefix, long seqNr) {
    Mutation retire = Mutation.create().deleteCells(BigtableRows.HISTORY, BigtableRows.ENVELOPE);
    BigtableRows.replaceCell(
        retire, BigtableRows.HISTORY, BigtableRows.STATE, BigtableRows.RETIRED);
    BigtableRows.checkAndMutate(
        storage.data,
        storage.config.journalTableId(),
        BigtableKey.journalRowKey(prefix, seqNr),
        BigtableRows.latestCellEquals(
            BigtableRows.HISTORY, BigtableRows.STATE, BigtableRows.ACTIVE),
        retire,
        null);
  }
}
