package com.github.j5ik2o.event.store.adapter.java.mbt;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.Paths;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Comparator;
import java.util.List;
import java.util.Map;
import java.util.concurrent.TimeUnit;
import java.util.stream.Collectors;
import java.util.stream.Stream;

final class QuintRunner {
  static final String EXPECTED_VERSION = "0.32.0";
  static final Path DEFAULT_SPEC = Paths.get(".github/quint/dynamodb_occ_mbt.qnt");

  private QuintRunner() {}

  static final class ProfileConfig {
    final String mainModule;
    final long seed;
    final int maxSteps;
    final int traceCount;

    ProfileConfig(String mainModule, long seed, int maxSteps, int traceCount) {
      this.mainModule = mainModule;
      this.seed = seed;
      this.maxSteps = maxSteps;
      this.traceCount = traceCount;
    }

    String reproduceCommand() {
      return String.format(
          "quint run %s --main=%s --invariant=safety --mbt --seed=%d --max-steps=%d"
              + " --max-samples=%d --n-traces=%d --out-itf=<dir>/trace_{seq}.itf.json",
          DEFAULT_SPEC, mainModule, seed, maxSteps, traceCount, traceCount);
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
      try (Stream<Path> walk = Files.walk(directory)) {
        List<Path> paths = walk.sorted(Comparator.reverseOrder()).collect(Collectors.toList());
        for (Path path : paths) {
          Files.deleteIfExists(path);
        }
      }
    }
  }

  static List<String> resolveCommand() {
    String raw = System.getProperty("quint.cmd");
    if (raw == null || raw.trim().isEmpty()) {
      raw = System.getenv("QUINT_CMD");
    }
    if (raw == null || raw.trim().isEmpty()) {
      return Arrays.asList("quint");
    }
    return Arrays.asList(raw.trim().split("\\s+"));
  }

  static void assertExpectedVersion() throws IOException, InterruptedException {
    List<String> cmd = new ArrayList<>(resolveCommand());
    cmd.add("--version");
    String output = runProcess(cmd, 30);
    if (!output.contains(EXPECTED_VERSION)) {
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

  private static String runProcess(List<String> cmd, long timeoutSec)
      throws IOException, InterruptedException {
    ProcessBuilder pb = new ProcessBuilder(cmd);
    pb.redirectErrorStream(true);
    Map<String, String> env = pb.environment();
    env.put("FORCE_COLOR", "0");
    env.put("NO_COLOR", "1");
    String quintHome = System.getProperty("quint.home");
    if (quintHome != null && !quintHome.trim().isEmpty()) {
      env.put("QUINT_HOME", quintHome.trim());
    }
    Process process = pb.start();
    byte[] raw = process.getInputStream().readAllBytes();
    boolean finished = process.waitFor(timeoutSec, TimeUnit.SECONDS);
    if (!finished) {
      process.destroyForcibly();
      throw new AssertionError("Command timed out after " + timeoutSec + "s: " + cmd);
    }
    String output = new String(raw, StandardCharsets.UTF_8);
    if (process.exitValue() != 0) {
      throw new AssertionError(
          "Command failed (exit=" + process.exitValue() + "): " + cmd + "\n" + output);
    }
    return output;
  }

  private static void deleteQuietly(Path dir, Throwable primary) {
    try (Stream<Path> walk = Files.walk(dir)) {
      List<Path> paths = walk.sorted(Comparator.reverseOrder()).collect(Collectors.toList());
      for (Path path : paths) {
        Files.deleteIfExists(path);
      }
    } catch (IOException cleanupError) {
      primary.addSuppressed(cleanupError);
    }
  }
}
