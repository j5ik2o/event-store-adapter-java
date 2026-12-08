package com.github.j5ik2o.event.store.adapter.java.mbt;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.github.j5ik2o.event.store.adapter.java.mbt.MbtModels.StoreBackend;
import com.github.j5ik2o.event.store.adapter.java.mbt.MbtReplayEngine.ReplaySummary;
import com.github.j5ik2o.event.store.adapter.java.mbt.QuintRunner.GeneratedTraces;
import com.github.j5ik2o.event.store.adapter.java.mbt.QuintRunner.ProfileConfig;
import java.io.IOException;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collections;
import java.util.HashSet;
import java.util.List;
import java.util.Set;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;

final class QuintItfMbtTest {
  static final ProfileConfig STANDARD =
      new ProfileConfig("dynamodbOccMbt", new HashSet<>(Arrays.asList(1L, 2L)), 7L, 30, 30);
  static final ProfileConfig HIGH_CONTENTION =
      new ProfileConfig("dynamodbOccMbtHighContention", Collections.singleton(1L), 7L, 30, 30);

  private static GeneratedTraces standardGenerated;
  private static GeneratedTraces highContentionGenerated;
  private static List<ItfTrace> standardTraces;
  private static List<ItfTrace> highContentionTraces;

  @BeforeAll
  static void generateTraces() throws IOException, InterruptedException {
    standardGenerated = QuintRunner.generate(STANDARD);
    highContentionGenerated = QuintRunner.generate(HIGH_CONTENTION);
    standardTraces = parseAll(standardGenerated.files, STANDARD.aggregateIds);
    highContentionTraces = parseAll(highContentionGenerated.files, HIGH_CONTENTION.aggregateIds);
  }

  @AfterAll
  static void cleanupTraces() throws IOException {
    if (standardGenerated != null) {
      standardGenerated.close();
    }
    if (highContentionGenerated != null) {
      highContentionGenerated.close();
    }
  }

  @Test
  void replaysStandardAndHighContentionAcrossAllLocalBackends() throws IOException {
    List<StoreBackend> backends =
        Arrays.asList(
            MbtModels.memorySync(),
            MbtModels.memoryAsync(),
            MbtModels.sqliteSync(),
            MbtModels.sqliteAsync(),
            MbtModels.sqliteOffloaded());
    for (StoreBackend backend : backends) {
      ReplaySummary std = MbtReplayEngine.replayAll(STANDARD, standardTraces, backend);
      assertMetrics(STANDARD, backend.name(), std);
      ReplaySummary hc = MbtReplayEngine.replayAll(HIGH_CONTENTION, highContentionTraces, backend);
      assertMetrics(HIGH_CONTENTION, backend.name(), hc);
    }
  }

  @Test
  void sameSeedReproducesIdenticalVarsAndStates() throws IOException, InterruptedException {
    ObjectMapper mapper = new ObjectMapper();
    try (GeneratedTraces run1 = QuintRunner.generate(STANDARD);
        GeneratedTraces run2 = QuintRunner.generate(STANDARD)) {
      assertEquals(run1.files.size(), run2.files.size());
      for (int i = 0; i < run1.files.size(); i++) {
        JsonNode root1 = mapper.readTree(run1.files.get(i).toFile());
        JsonNode root2 = mapper.readTree(run2.files.get(i).toFile());
        assertEquals(root1.get("vars"), root2.get("vars"), "vars mismatch at index " + i);
        assertEquals(root1.get("states"), root2.get("states"), "states mismatch at index " + i);
      }
    }
  }

  private static void assertMetrics(ProfileConfig profile, String backend, ReplaySummary s) {
    assertEquals(profile.traceCount, s.traces);
    assertEquals(profile.traceCount * profile.maxSteps, s.steps);
    assertTrue(s.conflicts > 0, "Expected OCC conflicts in " + profile.mainModule);
    assertTrue(s.retries > 0, "Expected retryReadLatestSnapshot in " + profile.mainModule);
    assertTrue(s.retrySuccesses > 0, "Expected retry commit success in " + profile.mainModule);
    System.out.printf(
        "MBT PASS %-28s %-16s traces=%d steps=%d ms=%d evOnly=%d evSnap=%d conflicts=%d"
            + " retries=%d retryOk=%d gap=%d zero=%d misSnap=%d%n",
        profile.mainModule,
        backend,
        s.traces,
        s.steps,
        s.elapsedMs,
        s.eventOnlyCommits,
        s.eventAndSnapCommits,
        s.conflicts,
        s.retries,
        s.retrySuccesses,
        s.gapRejects,
        s.zeroSeqRejects,
        s.mismatchSnapRejects);
  }

  private static List<ItfTrace> parseAll(List<Path> files, Set<Long> expectedAggregates)
      throws IOException {
    List<ItfTrace> traces = new ArrayList<>(files.size());
    for (Path file : files) {
      traces.add(ItfParser.parse(file, expectedAggregates));
    }
    return traces;
  }
}
