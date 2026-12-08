package com.github.j5ik2o.event.store.adapter.java.mbt;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.Paths;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collections;
import java.util.Comparator;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.TreeSet;
import java.util.concurrent.TimeUnit;
import java.util.stream.Collectors;
import java.util.stream.Stream;

final class QuintRunner {
  static final String EXPECTED_VERSION = "0.32.0";
  static final Path DEFAULT_SPEC = Paths.get(".github/quint/dynamodb_occ_mbt.qnt");

  private QuintRunner() {}

  static final class ProfileConfig {
    final String mainModule;
    final Set<Long> aggregateIds;
    final long seed;
    final int maxSteps;
    final int traceCount;

    ProfileConfig(
        String mainModule, Set<Long> aggregateIds, long seed, int maxSteps, int traceCount) {
      this.mainModule = mainModule;
      this.aggregateIds = Collections.unmodifiableSet(new TreeSet<>(aggregateIds));
      this.seed = seed;
      this.maxSteps = maxSteps;
      this.traceCount = traceCount;
    }

    String reproduceCommand() {
      String cmd =
          resolveCommand().stream().map(QuintRunner::shellQuote).collect(Collectors.joining(" "));
      return String.format(
          "%s run %s --main=%s --invariant=safety --mbt --seed=%d --max-steps=%d"
              + " --max-samples=%d --n-traces=%d"
              + " --out-itf=\"${OUT_DIR:-/tmp/quint-mbt}/trace_{seq}.itf.json\"",
          cmd, DEFAULT_SPEC, mainModule, seed, maxSteps, traceCount, traceCount);
    }
  }

  static final class GeneratedTraces implements AutoCloseable {
    final ProfileConfig profile;
    final Path directory;
    final List<Path> files;

    GeneratedTraces(ProfileConfig profile, Path directory, List<Path> files) {
      this.profile = profile;
      this.directory = directory;
      this.files = files;
    }

    @Override
    public void close() throws IOException {
      deleteDirectory(directory);
    }
  }

  static List<String> resolveCommand() {
    String raw = System.getProperty("quint.cmd");
    if (raw == null || raw.trim().isEmpty()) {
      raw = System.getenv("QUINT_CMD");
    }
    return parseCommand(raw);
  }

  static List<String> parseCommand(String raw) {
    if (raw == null || raw.trim().isEmpty()) {
      return Collections.singletonList("quint");
    }
    String trimmed = raw.trim();
    if (Files.isRegularFile(Paths.get(trimmed))) {
      return Collections.singletonList(trimmed);
    }
    return Arrays.asList(trimmed.split("\\s+"));
  }

  static boolean matchesExpectedVersion(String output) {
    return Arrays.stream(output.split("\\R")).map(String::trim).anyMatch(EXPECTED_VERSION::equals);
  }

  static void assertExpectedVersion() throws IOException, InterruptedException {
    List<String> cmd = new ArrayList<>(resolveCommand());
    cmd.add("--version");
    String output = runProcess(cmd, 30);
    if (!matchesExpectedVersion(output)) {
      throw new AssertionError("Expected quint " + EXPECTED_VERSION + " but got: " + output.trim());
    }
  }

  static GeneratedTraces generate(ProfileConfig profile) throws IOException, InterruptedException {
    assertExpectedVersion();
    Path outDir = Files.createTempDirectory("quint-mbt-" + profile.mainModule + "-");
    try {
      List<String> cmd = new ArrayList<>(resolveCommand());
      cmd.add("run");
      cmd.add(DEFAULT_SPEC.toAbsolutePath().toString());
      cmd.add("--main=" + profile.mainModule);
      cmd.add("--invariant=safety");
      cmd.add("--mbt");
      cmd.add("--seed=" + profile.seed);
      cmd.add("--max-steps=" + profile.maxSteps);
      cmd.add("--max-samples=" + profile.traceCount);
      cmd.add("--n-traces=" + profile.traceCount);
      cmd.add("--out-itf=" + outDir.resolve("trace_{seq}.itf.json").toAbsolutePath());
      runProcess(cmd, 120);
      List<Path> files;
      try (Stream<Path> list = Files.list(outDir)) {
        files =
            list.filter(p -> p.getFileName().toString().endsWith(".itf.json"))
                .sorted(Comparator.comparing(p -> p.getFileName().toString()))
                .collect(Collectors.toList());
      }
      if (files.size() != profile.traceCount) {
        throw new AssertionError(
            "Expected "
                + profile.traceCount
                + " ITF files for "
                + profile.mainModule
                + ", found "
                + files.size());
      }
      return new GeneratedTraces(profile, outDir, files);
    } catch (IOException | InterruptedException | RuntimeException | Error failure) {
      deleteQuietly(outDir, failure);
      throw failure;
    }
  }

  static String runProcess(List<String> cmd, long timeoutSec)
      throws IOException, InterruptedException {
    Path outputFile = Files.createTempFile("quint-mbt-proc-", ".log");
    Process process = null;
    try {
      ProcessBuilder pb = new ProcessBuilder(cmd);
      pb.redirectErrorStream(true);
      pb.redirectOutput(outputFile.toFile());
      configureEnvironment(pb.environment());
      process = pb.start();
      boolean finished = process.waitFor(timeoutSec, TimeUnit.SECONDS);
      if (!finished) {
        terminateProcess(process);
        String partial = readOutputQuietly(outputFile);
        throw new AssertionError(
            "Command timed out after " + timeoutSec + "s: " + cmd + "\n" + partial);
      }
      String output = new String(Files.readAllBytes(outputFile), StandardCharsets.UTF_8);
      if (process.exitValue() != 0) {
        throw new AssertionError(
            "Command failed (exit=" + process.exitValue() + "): " + cmd + "\n" + output);
      }
      return output;
    } catch (InterruptedException interrupted) {
      terminateProcess(process);
      throw interrupted;
    } catch (IOException | RuntimeException | Error failure) {
      terminateProcess(process);
      throw failure;
    } finally {
      Files.deleteIfExists(outputFile);
    }
  }

  private static void configureEnvironment(Map<String, String> env) {
    env.put("FORCE_COLOR", "0");
    env.put("NO_COLOR", "1");
    String quintHome = System.getProperty("quint.home");
    if (quintHome != null && !quintHome.trim().isEmpty()) {
      env.put("QUINT_HOME", quintHome.trim());
    }
  }

  private static void terminateProcess(Process process) {
    if (process == null || !process.isAlive()) {
      return;
    }
    process.destroyForcibly();
    boolean interrupted = false;
    long deadlineNanos = System.nanoTime() + TimeUnit.SECONDS.toNanos(5);
    while (process.isAlive()) {
      long remainingNanos = deadlineNanos - System.nanoTime();
      if (remainingNanos <= 0L) {
        break;
      }
      try {
        process.waitFor(remainingNanos, TimeUnit.NANOSECONDS);
      } catch (InterruptedException ignored) {
        interrupted = true;
      }
    }
    if (interrupted) {
      Thread.currentThread().interrupt();
    }
  }

  private static String readOutputQuietly(Path file) {
    try {
      return new String(Files.readAllBytes(file), StandardCharsets.UTF_8);
    } catch (IOException ignored) {
      return "";
    }
  }

  private static String shellQuote(String token) {
    if (token.matches("[A-Za-z0-9_./:@=-]+")) {
      return token;
    }
    return "'" + token.replace("'", "'\"'\"'") + "'";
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

  private static void deleteQuietly(Path dir, Throwable primary) {
    try {
      deleteDirectory(dir);
    } catch (IOException cleanupError) {
      primary.addSuppressed(cleanupError);
    }
  }
}
