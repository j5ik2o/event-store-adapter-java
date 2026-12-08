package com.github.j5ik2o.event.store.adapter.java.mbt;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import java.io.IOException;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.OptionalLong;
import java.util.Set;
import java.util.TreeMap;
import java.util.TreeSet;

final class ItfParser {
  private static final ObjectMapper MAPPER = new ObjectMapper();
  private static final List<String> REQUIRED_VARS =
      Arrays.asList("headSeq", "snapSeq", "snapBits", "writers", "journal", "flags");
  private static final Set<String> UNSUPPORTED_PHASES =
      new HashSet<>(Arrays.asList("ReadHeadOnly", "ReadSnapOnly"));

  private ItfParser() {}

  static ItfTrace parse(Path file, Set<Long> expectedAggregates) throws IOException {
    JsonNode root = MAPPER.readTree(file.toFile());
    return parseNode(root, file.getFileName().toString(), expectedAggregates);
  }

  static ItfTrace parseNode(JsonNode root, String fileName, Set<Long> expectedAggregates) {
    String prefix = resolveStatePrefix(root, fileName);
    JsonNode statesNode = requireField(root, "states", fileName);
    if (!statesNode.isArray() || statesNode.size() < 2) {
      throw new IllegalArgumentException("ITF trace must have at least 2 states: " + fileName);
    }
    Set<Long> normalizedExpected = new TreeSet<>(expectedAggregates);
    List<ItfTrace.State> states = new ArrayList<>(statesNode.size());
    for (int i = 0; i < statesNode.size(); i++) {
      states.add(parseState(statesNode.get(i), i, prefix, fileName, normalizedExpected));
    }
    return new ItfTrace(fileName, prefix, states);
  }

  /**
   * Resolves the state-variable prefix dynamically from {@code vars} (e.g. {@code
   * dynamodb_occ_mbt::occ::} for the parameterized base module, or {@code <main>::occ::} for a
   * direct-import top module).
   */
  static String resolveStatePrefix(JsonNode root, String fileName) {
    JsonNode varsNode = requireField(root, "vars", fileName);
    if (!varsNode.isArray()) {
      throw new IllegalArgumentException("Expected array 'vars' in " + fileName);
    }
    Set<String> allVars = new HashSet<>();
    Set<String> prefixes = new HashSet<>();
    for (JsonNode entry : varsNode) {
      if (!entry.isTextual()) {
        throw new IllegalArgumentException("Non-textual entry in 'vars' of " + fileName);
      }
      String name = entry.asText();
      allVars.add(name);
      if (name.endsWith("::headSeq")) {
        prefixes.add(name.substring(0, name.length() - "headSeq".length()));
      }
    }
    if (prefixes.size() != 1) {
      throw new IllegalArgumentException(
          "Expected unique ::headSeq prefix in " + fileName + ", found: " + prefixes);
    }
    String prefix = prefixes.iterator().next();
    for (String required : REQUIRED_VARS) {
      if (!allVars.contains(prefix + required)) {
        throw new IllegalArgumentException(
            "Missing required state var '" + prefix + required + "' in " + fileName);
      }
    }
    return prefix;
  }

  private static ItfTrace.State parseState(
      JsonNode node,
      int expectedIndex,
      String prefix,
      String fileName,
      Set<Long> expectedAggregates) {
    String ctx = fileName + " state[" + expectedIndex + "]";
    JsonNode actionNode = requireField(node, "mbt::actionTaken", ctx);
    if (!actionNode.isTextual() || actionNode.asText().trim().isEmpty()) {
      throw new IllegalArgumentException("Empty or non-textual mbt::actionTaken at " + ctx);
    }
    JsonNode picksNode = requireField(node, "mbt::nondetPicks", ctx);
    OptionalLong pickedWriter = parseOptionBigInt(requireField(picksNode, "w", ctx), ctx + ".w");
    OptionalLong pickedAggregate = parseOptionBigInt(requireField(picksNode, "a", ctx), ctx + ".a");

    Map<Long, Long> headSeq = parseLongMap(requireField(node, prefix + "headSeq", ctx), ctx);
    Map<Long, Long> snapSeq = parseLongMap(requireField(node, prefix + "snapSeq", ctx), ctx);
    Map<Long, Set<Long>> snapBits = parseBitsMap(requireField(node, prefix + "snapBits", ctx), ctx);
    requireAggregateKeys(headSeq.keySet(), expectedAggregates, ctx + ".headSeq");
    requireAggregateKeys(snapSeq.keySet(), expectedAggregates, ctx + ".snapSeq");
    requireAggregateKeys(snapBits.keySet(), expectedAggregates, ctx + ".snapBits");
    Map<Long, ItfTrace.WriterSnapshot> writers =
        parseWriters(requireField(node, prefix + "writers", ctx), ctx);

    return new ItfTrace.State(
        expectedIndex,
        actionNode.asText(),
        pickedWriter,
        pickedAggregate,
        headSeq,
        snapSeq,
        snapBits,
        writers);
  }

  private static void requireAggregateKeys(
      Set<Long> actualKeys, Set<Long> expectedAggregates, String ctx) {
    if (!actualKeys.equals(expectedAggregates)) {
      throw new IllegalArgumentException(
          "Aggregate key mismatch at "
              + ctx
              + ": expected="
              + expectedAggregates
              + " actual="
              + actualKeys);
    }
  }

  private static Map<Long, ItfTrace.WriterSnapshot> parseWriters(JsonNode node, String ctx) {
    Map<Long, JsonNode> raw = parseMapEntries(node, ctx + ".writers");
    Map<Long, ItfTrace.WriterSnapshot> result = new TreeMap<>();
    for (Map.Entry<Long, JsonNode> entry : raw.entrySet()) {
      JsonNode w = entry.getValue();
      String wCtx = ctx + ".writers[" + entry.getKey() + "]";
      String phase = parseVariantTag(requireField(w, "phase", wCtx), wCtx + ".phase");
      if (UNSUPPORTED_PHASES.contains(phase)) {
        throw new IllegalArgumentException(
            "Unsupported 2-phase writer state " + phase + " at " + wCtx);
      }
      result.put(
          entry.getKey(),
          new ItfTrace.WriterSnapshot(
              phase,
              parseBigInt(requireField(w, "aid", wCtx), wCtx + ".aid"),
              parseBigInt(requireField(w, "observedHeadSeq", wCtx), wCtx + ".observedHeadSeq"),
              requireBool(w, "observedHasSnap", wCtx),
              parseBigInt(requireField(w, "observedSnapSeq", wCtx), wCtx + ".observedSnapSeq"),
              parseSeqBits(requireField(w, "observedSnapBits", wCtx), wCtx + ".observedSnapBits"),
              parseBigInt(requireField(w, "loadedSeqNr", wCtx), wCtx + ".loadedSeqNr"),
              parseSeqBits(requireField(w, "loadedBits", wCtx), wCtx + ".loadedBits"),
              requireBool(w, "hadConflict", wCtx),
              parseVariantTag(requireField(w, "lastError", wCtx), wCtx + ".lastError")));
    }
    return result;
  }

  private static Map<Long, Long> parseLongMap(JsonNode node, String ctx) {
    Map<Long, JsonNode> entries = parseMapEntries(node, ctx);
    Map<Long, Long> out = new TreeMap<>();
    for (Map.Entry<Long, JsonNode> entry : entries.entrySet()) {
      out.put(entry.getKey(), parseBigInt(entry.getValue(), ctx));
    }
    return out;
  }

  private static Map<Long, Set<Long>> parseBitsMap(JsonNode node, String ctx) {
    Map<Long, JsonNode> entries = parseMapEntries(node, ctx);
    Map<Long, Set<Long>> out = new TreeMap<>();
    for (Map.Entry<Long, JsonNode> entry : entries.entrySet()) {
      out.put(entry.getKey(), parseSeqBits(entry.getValue(), ctx));
    }
    return out;
  }

  private static Map<Long, JsonNode> parseMapEntries(JsonNode node, String ctx) {
    JsonNode pairs = node.get("#map");
    if (pairs == null || !pairs.isArray()) {
      throw new IllegalArgumentException("Expected ITF #map at " + ctx + ", got: " + node);
    }
    Map<Long, JsonNode> map = new TreeMap<>();
    for (JsonNode pair : pairs) {
      if (!pair.isArray() || pair.size() != 2) {
        throw new IllegalArgumentException("Expected 2-element map entry at " + ctx);
      }
      long key = parseBigInt(pair.get(0), ctx);
      if (map.containsKey(key)) {
        throw new IllegalArgumentException("Duplicate #map key " + key + " at " + ctx);
      }
      map.put(key, pair.get(1));
    }
    return map;
  }

  private static Set<Long> parseSeqBits(JsonNode node, String ctx) {
    Set<Long> bits = new TreeSet<>();
    for (int k = 1; k <= 5; k++) {
      if (requireBool(node, "s" + k, ctx)) {
        bits.add((long) k);
      }
    }
    return bits;
  }

  private static OptionalLong parseOptionBigInt(JsonNode node, String ctx) {
    String tag = parseVariantTag(node, ctx);
    if ("None".equals(tag)) {
      return OptionalLong.empty();
    }
    if ("Some".equals(tag)) {
      return OptionalLong.of(parseBigInt(requireField(node, "value", ctx), ctx + ".value"));
    }
    throw new IllegalArgumentException("Unexpected Option tag '" + tag + "' at " + ctx);
  }

  private static String parseVariantTag(JsonNode node, String ctx) {
    JsonNode tag = node.get("tag");
    if (tag == null || !tag.isTextual() || tag.asText().isEmpty() || !node.has("value")) {
      throw new IllegalArgumentException("Invalid ITF variant at " + ctx + ": " + node);
    }
    return tag.asText();
  }

  private static long parseBigInt(JsonNode node, String ctx) {
    JsonNode raw = node.get("#bigint");
    if (raw == null || !raw.isTextual()) {
      throw new IllegalArgumentException("Expected ITF #bigint at " + ctx + ", got: " + node);
    }
    return Long.parseLong(raw.asText());
  }

  private static boolean requireBool(JsonNode obj, String field, String ctx) {
    JsonNode value = requireField(obj, field, ctx);
    if (!value.isBoolean()) {
      throw new IllegalArgumentException("Expected boolean '" + field + "' at " + ctx);
    }
    return value.asBoolean();
  }

  private static JsonNode requireField(JsonNode obj, String field, String ctx) {
    JsonNode value = obj == null ? null : obj.get(field);
    if (value == null || value.isNull()) {
      throw new IllegalArgumentException("Missing field '" + field + "' at " + ctx);
    }
    return value;
  }
}
