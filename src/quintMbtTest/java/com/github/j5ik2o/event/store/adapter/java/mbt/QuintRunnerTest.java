package com.github.j5ik2o.event.store.adapter.java.mbt;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.fasterxml.jackson.databind.ObjectMapper;
import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.Arrays;
import java.util.Collections;
import org.junit.jupiter.api.Test;

final class QuintRunnerTest {
  private static final ObjectMapper MAPPER = new ObjectMapper();

  @Test
  void timesOutWhenChildKeepsStdoutOpen() {
    long startNanos = System.nanoTime();
    AssertionError error =
        assertThrows(
            AssertionError.class, () -> QuintRunner.runProcess(Arrays.asList("sleep", "3"), 1));
    long elapsedMs = (System.nanoTime() - startNanos) / 1_000_000L;
    assertTrue(error.getMessage().contains("timed out"), error.getMessage());
    assertTrue(
        elapsedMs < 2_500L, "Expected timeout before sleep finished, took " + elapsedMs + "ms");
  }

  @Test
  void matchesExactVersionLineOnly() {
    assertTrue(QuintRunner.matchesExpectedVersion("0.32.0\n"));
    assertFalse(QuintRunner.matchesExpectedVersion("0.32.0-rc.1\n"));
    assertFalse(QuintRunner.matchesExpectedVersion("10.32.0\n"));
  }

  @Test
  void preservesExecutablePathContainingSpaces() throws IOException {
    Path dir = Files.createTempDirectory("quint path with spaces ");
    Path fakeBin = dir.resolve("quint");
    try {
      Files.createFile(fakeBin);
      assertEquals(
          Collections.singletonList(fakeBin.toString()),
          QuintRunner.parseCommand(fakeBin.toString()));
    } finally {
      Files.deleteIfExists(fakeBin);
      Files.deleteIfExists(dir);
    }
  }

  @Test
  void rejectsDuplicateMapKeysAndMissingAggregatesInItf() throws IOException {
    String dupKeyJson =
        "{\"vars\":[\"m::occ::headSeq\",\"m::occ::snapSeq\",\"m::occ::snapBits\","
            + "\"m::occ::writers\",\"m::occ::journal\",\"m::occ::flags\"],"
            + "\"states\":["
            + "{\"mbt::actionTaken\":\"init\",\"mbt::nondetPicks\":{\"w\":{\"tag\":\"None\",\"value\":{\"#tup\":[]}},\"a\":{\"tag\":\"None\",\"value\":{\"#tup\":[]}}},"
            + "\"m::occ::headSeq\":{\"#map\":[[{\"#bigint\":\"1\"},{\"#bigint\":\"0\"}],[{\"#bigint\":\"1\"},{\"#bigint\":\"1\"}]]},"
            + "\"m::occ::snapSeq\":{\"#map\":[[{\"#bigint\":\"1\"},{\"#bigint\":\"0\"}]]},"
            + "\"m::occ::snapBits\":{\"#map\":[[{\"#bigint\":\"1\"},{\"s1\":false,\"s2\":false,\"s3\":false,\"s4\":false,\"s5\":false}]]},"
            + "\"m::occ::writers\":{\"#map\":[]}},"
            + "{\"mbt::actionTaken\":\"init\",\"mbt::nondetPicks\":{\"w\":{\"tag\":\"None\",\"value\":{\"#tup\":[]}},\"a\":{\"tag\":\"None\",\"value\":{\"#tup\":[]}}},"
            + "\"m::occ::headSeq\":{\"#map\":[[{\"#bigint\":\"1\"},{\"#bigint\":\"0\"}]]},"
            + "\"m::occ::snapSeq\":{\"#map\":[[{\"#bigint\":\"1\"},{\"#bigint\":\"0\"}]]},"
            + "\"m::occ::snapBits\":{\"#map\":[[{\"#bigint\":\"1\"},{\"s1\":false,\"s2\":false,\"s3\":false,\"s4\":false,\"s5\":false}]]},"
            + "\"m::occ::writers\":{\"#map\":[]}}]}";
    IllegalArgumentException dupErr =
        assertThrows(
            IllegalArgumentException.class,
            () ->
                ItfParser.parseNode(
                    MAPPER.readTree(dupKeyJson), "dup.itf.json", Collections.singleton(1L)));
    assertTrue(dupErr.getMessage().contains("Duplicate #map key"), dupErr.getMessage());

    String missingAggJson =
        dupKeyJson.replace(
            "[{\"#bigint\":\"1\"},{\"#bigint\":\"0\"}],[{\"#bigint\":\"1\"},{\"#bigint\":\"1\"}]",
            "[{\"#bigint\":\"1\"},{\"#bigint\":\"0\"}]");
    IllegalArgumentException missingErr =
        assertThrows(
            IllegalArgumentException.class,
            () ->
                ItfParser.parseNode(
                    MAPPER.readTree(missingAggJson),
                    "missing.itf.json",
                    new java.util.HashSet<>(Arrays.asList(1L, 2L))));
    assertTrue(missingErr.getMessage().contains("Aggregate key mismatch"), missingErr.getMessage());
  }
}
