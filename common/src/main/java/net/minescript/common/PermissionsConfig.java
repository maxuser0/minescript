// SPDX-FileCopyrightText: © 2022-2026 Greg Christiana <maxuser@minescript.net>
// SPDX-License-Identifier: GPL-3.0-only

package net.minescript.common;

import com.google.gson.JsonArray;
import com.google.gson.JsonElement;
import com.google.gson.JsonObject;
import com.google.gson.JsonParseException;
import com.google.gson.JsonParser;
import java.io.IOException;
import java.math.BigDecimal;
import java.math.RoundingMode;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Duration;
import java.util.ArrayList;
import java.util.Collection;
import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Objects;
import java.util.Set;
import java.util.concurrent.atomic.AtomicLong;
import java.util.function.Consumer;
import java.util.function.Supplier;
import java.util.regex.Pattern;
import org.apache.logging.log4j.LogManager;
import org.apache.logging.log4j.Logger;
import org.pyjinn.interpreter.InstructionLimitHandler;
import org.pyjinn.interpreter.JavaAccessDeniedException;
import org.pyjinn.interpreter.JavaAccessDeniedHandler;
import org.pyjinn.interpreter.JavaAccessPolicy;
import org.pyjinn.interpreter.JavaAccessRules;
import org.pyjinn.interpreter.Script;
import org.pyjinn.interpreter.TimeLimitHandler;

/**
 * Manages unified per-script permissions loaded from {@code permissions[<pattern>] = { ... }}
 * entries in {@code config.txt}.
 *
 * <p>Supported pattern forms are strictly nested by path containment (order-independent):
 *
 * <ul>
 *   <li>Exact script path with or without extension (e.g. {@code foo/bar.pyj}, {@code foo/bar})
 *   <li>Direct children of a literal directory (e.g. {@code foo/*}, or {@code ./*} / {@code .\* }
 *       for the root {@code minescript} directory only)
 *   <li>Transitive descendants of a literal directory (e.g. {@code foo/**}, or {@code **} / {@code
 *       *} for all scripts)
 * </ul>
 *
 * <p>Resolution walks from most specific to least specific with per-field fallback. List fields
 * ({@code java_access}, {@code event_access}) may begin with {@code "inherit"} to splice in rules
 * from the nearest enclosing permissions entry defining that field.
 */
public class PermissionsConfig {
  private static final Logger LOGGER = LogManager.getLogger();

  static final List<String> DEFAULT_SCRIPT_EXTENSIONS = List.of(".pyj", ".py");
  static final String INHERIT_DIRECTIVE = "inherit";
  private static final String RENDER_ALIAS = "render";
  private static final String RENDER_CANONICAL = "render_after_main";
  private static final Pattern EXACT_RENDER_EVENT_RE =
      Pattern.compile("render_(before|after)_[^\\s*]+");
  private static final boolean IS_CASE_INSENSITIVE_OS = isCaseInsensitiveOs();
  private static final BigDecimal MAX_TIME_LIMIT_MILLIS = BigDecimal.valueOf(Long.MAX_VALUE, 6);

  private static final JavaAccessRules FAIL_CLOSED_JAVA_RULES =
      JavaAccessRules.builder().denyAll().onDeniedThrowOutOfScript().build();

  private enum EventMatchKind {
    ALL,
    RENDER_ALL,
    RENDER_BEFORE_ALL,
    RENDER_AFTER_ALL,
    EXACT
  }

  /** A single parsed allow/deny rule in a {@code permissions[...]} {@code event_access} array. */
  static final class EventRule {
    private final boolean allow;
    private final EventMatchKind matchKind;
    private final String exactEventName;

    EventRule(boolean allow, EventMatchKind matchKind, String exactEventName) {
      this.allow = allow;
      this.matchKind = matchKind;
      this.exactEventName = exactEventName;
    }

    boolean allow() {
      return allow;
    }

    EventMatchKind matchKind() {
      return matchKind;
    }

    boolean matches(String canonicalEventName) {
      return switch (matchKind) {
        case ALL -> true;
        case RENDER_ALL -> Minescript.RENDER_EVENT_NAME_RE.matcher(canonicalEventName).matches();
        case RENDER_BEFORE_ALL ->
            canonicalEventName.startsWith("render_before_")
                && Minescript.RENDER_EVENT_NAME_RE.matcher(canonicalEventName).matches();
        case RENDER_AFTER_ALL ->
            canonicalEventName.startsWith("render_after_")
                && Minescript.RENDER_EVENT_NAME_RE.matcher(canonicalEventName).matches();
        case EXACT -> exactEventName.equals(canonicalEventName);
      };
    }
  }

  enum PatternKind {
    EXACT,
    ROOT_DIRECT,
    DIR_DIRECT,
    DIR_TRANSITIVE
  }

  /**
   * Compiled full-component script pattern for {@code permissions[...]}.
   *
   * <p>Globs are restricted to full trailing {@code *} or {@code **} path components so matching
   * entries for any script always form a strictly nested, order-independent chain.
   */
  static final class PermissionPattern {
    private final String rawPattern;
    private final String canonicalKey;
    private final PatternKind kind;
    private final String dir;

    private PermissionPattern(
        String rawPattern, String canonicalKey, PatternKind kind, String dir) {
      this.rawPattern = rawPattern;
      this.canonicalKey = canonicalKey;
      this.kind = kind;
      this.dir = dir;
    }

    static PermissionPattern parse(String rawPattern) {
      if (rawPattern == null || rawPattern.trim().isEmpty()) {
        throw new IllegalArgumentException("permissions[...] requires a non-empty script pattern");
      }
      String trimmed = rawPattern.trim();
      if (trimmed.indexOf('"') >= 0 || trimmed.indexOf('\'') >= 0) {
        throw new IllegalArgumentException(
            "permissions[...] pattern must not contain quotes: \"" + trimmed + "\"");
      }

      String normalized = trimmed.replace('\\', '/');
      if (normalized.endsWith("/") || normalized.contains("//")) {
        throw new IllegalArgumentException(
            "Invalid path syntax in permissions[...]: \"" + trimmed + "\"");
      }
      boolean hadLeadingDotSlash = false;
      while (normalized.startsWith("./")) {
        hadLeadingDotSlash = true;
        normalized = normalized.substring(2);
      }
      if (normalized.isEmpty()) {
        throw new IllegalArgumentException(
            "permissions[...] pattern is empty after normalization: \"" + trimmed + "\"");
      }

      if (normalized.equals("*")) {
        if (hadLeadingDotSlash) {
          return new PermissionPattern(trimmed, "./*", PatternKind.ROOT_DIRECT, "");
        }
        return new PermissionPattern(trimmed, "**", PatternKind.DIR_TRANSITIVE, "");
      }
      if (normalized.equals("**")) {
        return new PermissionPattern(trimmed, "**", PatternKind.DIR_TRANSITIVE, "");
      }

      boolean isAbsolute = normalized.startsWith("/");
      String[] segments = normalized.split("/", -1);
      int startIdx = isAbsolute ? 1 : 0;
      for (int i = startIdx; i < segments.length; ++i) {
        String seg = segments[i];
        if (seg.isEmpty() || seg.equals(".") || seg.equals("..")) {
          throw new IllegalArgumentException(
              "Invalid path segment in permissions[...]: \"" + trimmed + "\"");
        }
        if (seg.indexOf('?') >= 0
            || seg.indexOf('{') >= 0
            || seg.indexOf('}') >= 0
            || seg.indexOf('[') >= 0
            || seg.indexOf(']') >= 0) {
          throw new IllegalArgumentException(
              "Unsupported glob syntax in permissions[...] (only full trailing '*' or '**'"
                  + " components are supported): \""
                  + trimmed
                  + "\"");
        }
        if (seg.indexOf('*') >= 0) {
          boolean isLast = (i == segments.length - 1);
          if (!isLast || (!seg.equals("*") && !seg.equals("**"))) {
            throw new IllegalArgumentException(
                "Globs in permissions[...] must be a full trailing '*' or '**' path component: \""
                    + trimmed
                    + "\"");
          }
        }
      }

      String last = segments[segments.length - 1];
      if (last.equals("*") || last.equals("**")) {
        String dir = parentOf(normalized);
        if (dir.isEmpty()) {
          // Absolute root like "/*" or "/**"
          throw new IllegalArgumentException(
              "Invalid permissions[...] pattern: \"" + trimmed + "\"");
        }
        PatternKind kind = last.equals("*") ? PatternKind.DIR_DIRECT : PatternKind.DIR_TRANSITIVE;
        String canonical = dir + "/" + last;
        return new PermissionPattern(trimmed, canonical, kind, dir);
      }

      return new PermissionPattern(trimmed, normalized, PatternKind.EXACT, parentOf(normalized));
    }

    String rawPattern() {
      return rawPattern;
    }

    String canonicalKey() {
      return canonicalKey;
    }

    PatternKind kind() {
      return kind;
    }

    String dir() {
      return dir;
    }
  }

  /** A single {@code permissions[<pattern>] = { ... }} entry. */
  public static final class PermissionEntry {
    private final PermissionPattern pattern;
    private final String rawJson;
    private final Boolean audit;
    private final boolean inheritJavaAccess;
    private final List<String> javaAccessRules;
    private final boolean inheritEventAccess;
    private final List<EventRule> eventAccessRules;
    private final Long maxPyjinnInstructionsPerCycle;
    private final Long maxPyjinnGlobalInstructions;
    private final boolean hasMaxPyjinnTimePerCycle;
    private final Duration maxPyjinnTimePerCycle;
    private final boolean hasMaxPyjinnGlobalTime;
    private final Duration maxPyjinnGlobalTime;
    private final boolean failedClosed;
    private final String errorMessage;

    PermissionEntry(
        PermissionPattern pattern,
        String rawJson,
        Boolean audit,
        boolean inheritJavaAccess,
        List<String> javaAccessRules,
        boolean inheritEventAccess,
        List<EventRule> eventAccessRules,
        Long maxPyjinnInstructionsPerCycle,
        Long maxPyjinnGlobalInstructions,
        boolean hasMaxPyjinnTimePerCycle,
        Duration maxPyjinnTimePerCycle,
        boolean hasMaxPyjinnGlobalTime,
        Duration maxPyjinnGlobalTime,
        boolean failedClosed,
        String errorMessage) {
      this.pattern = pattern;
      this.rawJson = rawJson;
      this.audit = audit;
      this.inheritJavaAccess = inheritJavaAccess;
      this.javaAccessRules = javaAccessRules == null ? null : List.copyOf(javaAccessRules);
      this.inheritEventAccess = inheritEventAccess;
      this.eventAccessRules = eventAccessRules == null ? null : List.copyOf(eventAccessRules);
      this.maxPyjinnInstructionsPerCycle = maxPyjinnInstructionsPerCycle;
      this.maxPyjinnGlobalInstructions = maxPyjinnGlobalInstructions;
      this.hasMaxPyjinnTimePerCycle = hasMaxPyjinnTimePerCycle;
      this.maxPyjinnTimePerCycle = maxPyjinnTimePerCycle;
      this.hasMaxPyjinnGlobalTime = hasMaxPyjinnGlobalTime;
      this.maxPyjinnGlobalTime = maxPyjinnGlobalTime;
      this.failedClosed = failedClosed;
      this.errorMessage = errorMessage;
    }

    PermissionPattern pattern() {
      return pattern;
    }

    public String rawPattern() {
      return pattern.rawPattern();
    }

    public String canonicalKey() {
      return pattern.canonicalKey();
    }

    public String rawJson() {
      return rawJson;
    }

    public Boolean audit() {
      return audit;
    }

    public boolean inheritJavaAccess() {
      return inheritJavaAccess;
    }

    public List<String> javaAccessRules() {
      return javaAccessRules;
    }

    public boolean inheritEventAccess() {
      return inheritEventAccess;
    }

    List<EventRule> eventAccessRules() {
      return eventAccessRules;
    }

    public Long maxPyjinnInstructionsPerCycle() {
      return maxPyjinnInstructionsPerCycle;
    }

    public Long maxPyjinnGlobalInstructions() {
      return maxPyjinnGlobalInstructions;
    }

    public boolean hasMaxPyjinnTimePerCycle() {
      return hasMaxPyjinnTimePerCycle;
    }

    public Duration maxPyjinnTimePerCycle() {
      return maxPyjinnTimePerCycle;
    }

    public boolean hasMaxPyjinnGlobalTime() {
      return hasMaxPyjinnGlobalTime;
    }

    public Duration maxPyjinnGlobalTime() {
      return maxPyjinnGlobalTime;
    }

    public boolean failedClosed() {
      return failedClosed;
    }

    public String errorMessage() {
      return errorMessage;
    }

    PermissionEntry markFailedClosed(String error) {
      return new PermissionEntry(
          pattern,
          rawJson,
          /* audit= */ false,
          /* inheritJavaAccess= */ false,
          /* javaAccessRules= */ null,
          /* inheritEventAccess= */ false,
          /* eventAccessRules= */ null,
          /* maxPyjinnInstructionsPerCycle= */ null,
          /* maxPyjinnGlobalInstructions= */ null,
          /* hasMaxPyjinnTimePerCycle= */ false,
          /* maxPyjinnTimePerCycle= */ null,
          /* hasMaxPyjinnGlobalTime= */ false,
          /* maxPyjinnGlobalTime= */ null,
          /* failedClosed= */ true,
          error);
    }
  }

  /** Resolved Java access policy for a specific script invocation. */
  public record ResolvedJavaAccess(
      String policyLabel, JavaAccessRules rules, boolean audit, boolean failedClosed) {

    public static final ResolvedJavaAccess UNRESTRICTED =
        new ResolvedJavaAccess("<unrestricted>", null, false, false);

    public JavaAccessPolicy createPolicyForScript(
        String scriptName, SystemMessageQueue systemMessageQueue) {
      if (rules == null) {
        return JavaAccessPolicy.allowAll();
      }
      if (audit && !failedClosed) {
        return new AuditingJavaAccessPolicy(scriptName, policyLabel, rules, systemMessageQueue);
      }
      return rules;
    }
  }

  /** Resolved event access policy for a specific script invocation. */
  public record ResolvedEventAccess(
      String policyLabel,
      List<EventRule> rules,
      boolean audit,
      boolean failedClosed,
      boolean allowAll) {

    public static final ResolvedEventAccess UNRESTRICTED =
        new ResolvedEventAccess("<unrestricted>", List.of(), false, false, true);

    public EventAccessPolicy createPolicyForScript(
        String scriptName, SystemMessageQueue systemMessageQueue) {
      if (allowAll) {
        return new EventAccessPolicy(
            scriptName, policyLabel, List.of(), false, false, true, systemMessageQueue);
      }
      return new EventAccessPolicy(
          scriptName,
          policyLabel,
          rules,
          audit && !failedClosed,
          failedClosed,
          false,
          systemMessageQueue);
    }
  }

  /** Per-script policy enforcing (or auditing) event listener registrations. */
  public static final class EventAccessPolicy {
    private static final EventAccessPolicy ALLOW_ALL =
        new EventAccessPolicy("<script>", "<unrestricted>", List.of(), false, false, true, null);

    private final String scriptName;
    private final String policyLabel;
    private final List<EventRule> rules;
    private final boolean audit;
    private final boolean failedClosed;
    private final boolean allowAll;
    private final SystemMessageQueue systemMessageQueue;
    private final Set<String> reportedDeniedEvents =
        Collections.synchronizedSet(new LinkedHashSet<>());

    EventAccessPolicy(
        String scriptName,
        String policyLabel,
        List<EventRule> rules,
        boolean audit,
        boolean failedClosed,
        boolean allowAll,
        SystemMessageQueue systemMessageQueue) {
      this.scriptName = Objects.requireNonNull(scriptName, "scriptName");
      this.policyLabel = Objects.requireNonNull(policyLabel, "policyLabel");
      this.rules = List.copyOf(rules);
      this.audit = audit && !failedClosed;
      this.failedClosed = failedClosed;
      this.allowAll = allowAll;
      this.systemMessageQueue = systemMessageQueue;
    }

    public static EventAccessPolicy allowAll() {
      return ALLOW_ALL;
    }

    public String scriptName() {
      return scriptName;
    }

    public String policyLabel() {
      return policyLabel;
    }

    public boolean audit() {
      return audit;
    }

    public boolean failedClosed() {
      return failedClosed;
    }

    /** Returns whether the configured rules permit {@code eventName} (ignoring audit mode). */
    public boolean isAllowed(String eventName) {
      if (allowAll) {
        return true;
      }
      if (failedClosed || rules.isEmpty() || eventName == null) {
        return false;
      }
      String canonical = normalizeEventName(eventName);
      boolean allowed = startsWithSpecificDenial(rules);
      for (EventRule rule : rules) {
        if (rule.matches(canonical)) {
          allowed = rule.allow();
        }
      }
      return allowed;
    }

    /**
     * Checks whether {@code eventName} may be registered by this script. In audit mode, logs each
     * unique would-be denied event once and permits registration to continue; otherwise throws
     * {@link EventAccessDeniedException}.
     */
    public void checkAllowed(String eventName) {
      if (isAllowed(eventName)) {
        return;
      }
      if (audit) {
        String canonical = normalizeEventName(eventName);
        if (reportedDeniedEvents.add(canonical)) {
          ScriptExceptionHandler.reportEventAccessAudit(
              systemMessageQueue, scriptName, policyLabel, canonical);
        }
        return;
      }
      throw new EventAccessDeniedException(eventName, scriptName, policyLabel);
    }

    /** Returns the deduplicated would-be denied event names recorded in audit mode so far. */
    public List<String> recordedDeniedEvents() {
      synchronized (reportedDeniedEvents) {
        return List.copyOf(reportedDeniedEvents);
      }
    }

    private static boolean startsWithSpecificDenial(List<EventRule> rules) {
      if (rules.isEmpty()) {
        return false;
      }
      EventRule first = rules.get(0);
      return !first.allow() && first.matchKind() != EventMatchKind.ALL;
    }
  }

  /** Resolved Pyjinn instruction limit policy for a specific script invocation. */
  public record ResolvedInstructionLimit(
      String policyLabel,
      String globalPolicyLabel,
      long maxInstructionsPerCycle,
      Long maxGlobalInstructions,
      boolean audit,
      boolean failedClosed) {

    public static final ResolvedInstructionLimit UNLIMITED =
        new ResolvedInstructionLimit(
            "<unrestricted>", "<unrestricted>", Script.UNLIMITED_INSTRUCTIONS, null, false, false);

    public long effectiveMaxGlobalInstructions() {
      return maxGlobalInstructions != null ? maxGlobalInstructions : maxInstructionsPerCycle;
    }

    public InstructionLimitPolicy createPolicyForScript(
        String scriptName, SystemMessageQueue systemMessageQueue) {
      if (maxInstructionsPerCycle == Script.UNLIMITED_INSTRUCTIONS
          && effectiveMaxGlobalInstructions() == Script.UNLIMITED_INSTRUCTIONS
          && !failedClosed) {
        return InstructionLimitPolicy.unlimited();
      }
      return new InstructionLimitPolicy(
          scriptName,
          policyLabel,
          globalPolicyLabel,
          maxInstructionsPerCycle,
          maxGlobalInstructions,
          audit && !failedClosed,
          failedClosed,
          systemMessageQueue);
    }
  }

  /**
   * Per-script policy configuring {@link Script.Builder#maxInstructionsPerCycle(long)} and {@link
   * Script.Builder#maxGlobalInstructions(long)} and, when {@code audit} is enabled, non-enforcing
   * peak instruction reporting via {@link InstructionLimitHandler#continueExecution()} and {@link
   * Script.Builder#onExecutionCycleComplete(Consumer)}.
   */
  public static final class InstructionLimitPolicy {
    private static final InstructionLimitPolicy UNLIMITED =
        new InstructionLimitPolicy(
            "<script>",
            "<unrestricted>",
            "<unrestricted>",
            Script.UNLIMITED_INSTRUCTIONS,
            null,
            false,
            false,
            null);

    private final String scriptName;
    private final String policyLabel;
    private final String globalPolicyLabel;
    private final long maxInstructionsPerCycle;
    private final Long maxGlobalInstructions;
    private final boolean audit;
    private final boolean failedClosed;
    private final SystemMessageQueue systemMessageQueue;
    private final AtomicLong peakExceededCycleInstructions = new AtomicLong(0);
    private final AtomicLong peakExceededGlobalInstructions = new AtomicLong(0);
    private final ThreadLocal<Boolean> suppressPerCallbackAudit =
        ThreadLocal.withInitial(() -> Boolean.FALSE);

    InstructionLimitPolicy(
        String scriptName,
        String policyLabel,
        String globalPolicyLabel,
        long maxInstructionsPerCycle,
        Long maxGlobalInstructions,
        boolean audit,
        boolean failedClosed,
        SystemMessageQueue systemMessageQueue) {
      this.scriptName = Objects.requireNonNull(scriptName, "scriptName");
      this.policyLabel = Objects.requireNonNull(policyLabel, "policyLabel");
      this.globalPolicyLabel = Objects.requireNonNull(globalPolicyLabel, "globalPolicyLabel");
      this.maxInstructionsPerCycle = maxInstructionsPerCycle;
      this.maxGlobalInstructions = maxGlobalInstructions;
      long effectiveGlobal =
          maxGlobalInstructions != null ? maxGlobalInstructions : maxInstructionsPerCycle;
      this.audit =
          audit
              && !failedClosed
              && (maxInstructionsPerCycle != Script.UNLIMITED_INSTRUCTIONS
                  || effectiveGlobal != Script.UNLIMITED_INSTRUCTIONS);
      this.failedClosed = failedClosed;
      this.systemMessageQueue = systemMessageQueue;
    }

    public static InstructionLimitPolicy unlimited() {
      return UNLIMITED;
    }

    public static InstructionLimitPolicy enforcing(long maxInstructionsPerCycle) {
      if (maxInstructionsPerCycle == Script.UNLIMITED_INSTRUCTIONS) {
        return UNLIMITED;
      }
      return new InstructionLimitPolicy(
          "<script>", "<explicit>", "<explicit>", maxInstructionsPerCycle, null, false, false, null);
    }

    public String scriptName() {
      return scriptName;
    }

    public String policyLabel() {
      return policyLabel;
    }

    public String globalPolicyLabel() {
      return globalPolicyLabel;
    }

    public long maxInstructionsPerCycle() {
      return maxInstructionsPerCycle;
    }

    public long effectiveMaxGlobalInstructions() {
      return maxGlobalInstructions != null ? maxGlobalInstructions : maxInstructionsPerCycle;
    }

    public boolean audit() {
      return audit;
    }

    public boolean failedClosed() {
      return failedClosed;
    }

    /** Returns the highest non-global cycle instruction count exceeding the limit so far, or 0. */
    public long peakExceededInstructions() {
      return peakExceededCycleInstructions.get();
    }

    /** Returns the highest global-statement instruction count exceeding the limit so far, or 0. */
    public long peakExceededGlobalInstructions() {
      return peakExceededGlobalInstructions.get();
    }

    /** Configures the given {@link Script.Builder} with this instruction limit policy. */
    public void applyTo(Script.Builder builder) {
      builder.maxInstructionsPerCycle(maxInstructionsPerCycle);
      if (maxGlobalInstructions != null) {
        builder.maxGlobalInstructions(maxGlobalInstructions);
      }
      if (audit) {
        builder
            .instructionLimitHandler(InstructionLimitHandler.continueExecution())
            .onExecutionCycleComplete(this::onExecutionCycleComplete);
      }
    }

    boolean setSuppressPerCallbackAudit(boolean suppress) {
      boolean prev = suppressPerCallbackAudit.get();
      suppressPerCallbackAudit.set(suppress);
      return prev;
    }

    void onExecutionCycleComplete(Script.ExecutionCycle cycle) {
      if (!cycle.instructionLimitExceeded()) {
        return;
      }
      if (!cycle.isGlobal() && suppressPerCallbackAudit.get()) {
        return;
      }
      recordExceededCycle(cycle.isGlobal(), cycle.instructionsExecuted(), cycle.instructionLimit());
    }

    void recordExceededCycle(boolean isGlobal, long count, long instructionLimit) {
      if (!audit) {
        return;
      }
      AtomicLong peak = isGlobal ? peakExceededGlobalInstructions : peakExceededCycleInstructions;
      long prev;
      do {
        prev = peak.get();
        if (count <= prev) {
          return;
        }
      } while (!peak.compareAndSet(prev, count));
      ScriptExceptionHandler.reportInstructionLimitAudit(
          systemMessageQueue,
          scriptName,
          isGlobal ? globalPolicyLabel : policyLabel,
          isGlobal,
          count,
          instructionLimit);
    }
  }

  /** Resolved Pyjinn wall-clock time limit policy for a specific script invocation. */
  public record ResolvedTimeLimit(
      String policyLabel,
      String globalPolicyLabel,
      Duration maxTimePerCycle,
      boolean hasMaxGlobalTime,
      Duration maxGlobalTime,
      boolean audit,
      boolean failedClosed) {

    public static final ResolvedTimeLimit UNLIMITED =
        new ResolvedTimeLimit(
            "<unrestricted>",
            "<unrestricted>",
            Script.UNLIMITED_TIME,
            false,
            Script.UNLIMITED_TIME,
            false,
            false);

    public Duration effectiveMaxGlobalTime() {
      return hasMaxGlobalTime ? maxGlobalTime : maxTimePerCycle;
    }

    public TimeLimitPolicy createPolicyForScript(
        String scriptName, SystemMessageQueue systemMessageQueue) {
      if (maxTimePerCycle == Script.UNLIMITED_TIME
          && effectiveMaxGlobalTime() == Script.UNLIMITED_TIME
          && !failedClosed) {
        return TimeLimitPolicy.unlimited();
      }
      return new TimeLimitPolicy(
          scriptName,
          policyLabel,
          globalPolicyLabel,
          maxTimePerCycle,
          hasMaxGlobalTime,
          maxGlobalTime,
          audit && !failedClosed,
          failedClosed,
          systemMessageQueue);
    }
  }

  /**
   * Per-script policy configuring {@link Script.Builder#maxTimePerCycle(Duration)} and {@link
   * Script.Builder#maxGlobalTime(Duration)} and, when {@code audit} is enabled, non-enforcing peak
   * duration reporting via {@link TimeLimitHandler#continueExecution()} and {@link
   * Script.Builder#onExecutionCycleComplete(Consumer)}.
   */
  public static final class TimeLimitPolicy {
    private static final TimeLimitPolicy UNLIMITED =
        new TimeLimitPolicy(
            "<script>",
            "<unrestricted>",
            "<unrestricted>",
            Script.UNLIMITED_TIME,
            false,
            Script.UNLIMITED_TIME,
            false,
            false,
            null);

    private final String scriptName;
    private final String policyLabel;
    private final String globalPolicyLabel;
    private final Duration maxTimePerCycle;
    private final boolean hasMaxGlobalTime;
    private final Duration maxGlobalTime;
    private final boolean audit;
    private final boolean failedClosed;
    private final SystemMessageQueue systemMessageQueue;
    private final AtomicLong peakExceededCycleNanos = new AtomicLong(-1L);
    private final AtomicLong peakExceededGlobalNanos = new AtomicLong(-1L);
    private final ThreadLocal<Boolean> suppressPerCallbackAudit =
        ThreadLocal.withInitial(() -> Boolean.FALSE);

    TimeLimitPolicy(
        String scriptName,
        String policyLabel,
        String globalPolicyLabel,
        Duration maxTimePerCycle,
        boolean hasMaxGlobalTime,
        Duration maxGlobalTime,
        boolean audit,
        boolean failedClosed,
        SystemMessageQueue systemMessageQueue) {
      this.scriptName = Objects.requireNonNull(scriptName, "scriptName");
      this.policyLabel = Objects.requireNonNull(policyLabel, "policyLabel");
      this.globalPolicyLabel = Objects.requireNonNull(globalPolicyLabel, "globalPolicyLabel");
      this.maxTimePerCycle = maxTimePerCycle;
      this.hasMaxGlobalTime = hasMaxGlobalTime;
      this.maxGlobalTime = maxGlobalTime;
      Duration effectiveGlobal = hasMaxGlobalTime ? maxGlobalTime : maxTimePerCycle;
      this.audit =
          audit
              && !failedClosed
              && (maxTimePerCycle != Script.UNLIMITED_TIME
                  || effectiveGlobal != Script.UNLIMITED_TIME);
      this.failedClosed = failedClosed;
      this.systemMessageQueue = systemMessageQueue;
    }

    public static TimeLimitPolicy unlimited() {
      return UNLIMITED;
    }

    public static TimeLimitPolicy enforcing(Duration maxTimePerCycle) {
      if (maxTimePerCycle == Script.UNLIMITED_TIME) {
        return UNLIMITED;
      }
      return new TimeLimitPolicy(
          "<script>",
          "<explicit>",
          "<explicit>",
          maxTimePerCycle,
          false,
          Script.UNLIMITED_TIME,
          false,
          false,
          null);
    }

    public static TimeLimitPolicy enforcing(Duration maxTimePerCycle, Duration maxGlobalTime) {
      if (maxTimePerCycle == Script.UNLIMITED_TIME && maxGlobalTime == Script.UNLIMITED_TIME) {
        return UNLIMITED;
      }
      return new TimeLimitPolicy(
          "<script>",
          "<explicit>",
          "<explicit>",
          maxTimePerCycle,
          true,
          maxGlobalTime,
          false,
          false,
          null);
    }

    public String scriptName() {
      return scriptName;
    }

    public String policyLabel() {
      return policyLabel;
    }

    public String globalPolicyLabel() {
      return globalPolicyLabel;
    }

    public Duration maxTimePerCycle() {
      return maxTimePerCycle;
    }

    public Duration effectiveMaxGlobalTime() {
      return hasMaxGlobalTime ? maxGlobalTime : maxTimePerCycle;
    }

    public boolean audit() {
      return audit;
    }

    public boolean failedClosed() {
      return failedClosed;
    }

    /** Returns the highest non-global cycle duration exceeding the limit so far, or ZERO. */
    public Duration peakExceededTime() {
      long nanos = peakExceededCycleNanos.get();
      return nanos < 0 ? Duration.ZERO : Duration.ofNanos(nanos);
    }

    /** Returns the highest global-statement duration exceeding the limit so far, or ZERO. */
    public Duration peakExceededGlobalTime() {
      long nanos = peakExceededGlobalNanos.get();
      return nanos < 0 ? Duration.ZERO : Duration.ofNanos(nanos);
    }

    /** Configures the given {@link Script.Builder} with this wall-time limit policy. */
    public void applyTo(Script.Builder builder) {
      builder.maxTimePerCycle(maxTimePerCycle);
      if (hasMaxGlobalTime) {
        builder.maxGlobalTime(maxGlobalTime);
      }
      if (audit) {
        builder
            .timeLimitHandler(TimeLimitHandler.continueExecution())
            .onExecutionCycleComplete(this::onExecutionCycleComplete);
      }
    }

    boolean setSuppressPerCallbackAudit(boolean suppress) {
      boolean prev = suppressPerCallbackAudit.get();
      suppressPerCallbackAudit.set(suppress);
      return prev;
    }

    void onExecutionCycleComplete(Script.ExecutionCycle cycle) {
      if (!cycle.timeLimitExceeded()) {
        return;
      }
      if (!cycle.isGlobal() && suppressPerCallbackAudit.get()) {
        return;
      }
      recordExceededCycle(cycle.isGlobal(), cycle.elapsedTime(), cycle.timeLimit());
    }

    void recordExceededCycle(boolean isGlobal, Duration elapsedTime, Duration timeLimit) {
      if (!audit || elapsedTime == null || timeLimit == null) {
        return;
      }
      AtomicLong peak = isGlobal ? peakExceededGlobalNanos : peakExceededCycleNanos;
      long elapsedNanos = elapsedTime.toNanos();
      long prev;
      do {
        prev = peak.get();
        if (elapsedNanos <= prev) {
          return;
        }
      } while (!peak.compareAndSet(prev, elapsedNanos));
      ScriptExceptionHandler.reportTimeLimitAudit(
          systemMessageQueue,
          scriptName,
          isGlobal ? globalPolicyLabel : policyLabel,
          isGlobal,
          elapsedTime,
          timeLimit);
    }
  }

  /**
   * Configures the given {@link Script.Builder} with both instruction and wall-time limit policies,
   * composing their audit-mode {@code onExecutionCycleComplete} callbacks so neither clobbers the
   * other.
   */
  public static void applyExecutionLimits(
      Script.Builder builder,
      InstructionLimitPolicy instructionLimitPolicy,
      TimeLimitPolicy timeLimitPolicy) {
    Objects.requireNonNull(builder, "builder");
    Objects.requireNonNull(instructionLimitPolicy, "instructionLimitPolicy");
    Objects.requireNonNull(timeLimitPolicy, "timeLimitPolicy");

    builder.maxInstructionsPerCycle(instructionLimitPolicy.maxInstructionsPerCycle);
    if (instructionLimitPolicy.maxGlobalInstructions != null) {
      builder.maxGlobalInstructions(instructionLimitPolicy.maxGlobalInstructions);
    }
    if (instructionLimitPolicy.audit()) {
      builder.instructionLimitHandler(InstructionLimitHandler.continueExecution());
    }

    // When both policies failed closed from the same malformed permissions[...] entry,
    // instructionLimitPolicy already blocks execution at 0 instructions (exit code 2),
    // so avoid arming a 0ms time limit that would preempt it with TimeLimitExceededException.
    if (!(instructionLimitPolicy.failedClosed() && timeLimitPolicy.failedClosed())) {
      builder.maxTimePerCycle(timeLimitPolicy.maxTimePerCycle);
      if (timeLimitPolicy.hasMaxGlobalTime) {
        builder.maxGlobalTime(timeLimitPolicy.maxGlobalTime);
      }
      if (timeLimitPolicy.audit()) {
        builder.timeLimitHandler(TimeLimitHandler.continueExecution());
      }
    }

    Consumer<Script.ExecutionCycle> cycleHandler = null;
    if (instructionLimitPolicy.audit()) {
      cycleHandler = instructionLimitPolicy::onExecutionCycleComplete;
    }
    if (timeLimitPolicy.audit()) {
      Consumer<Script.ExecutionCycle> timeHandler = timeLimitPolicy::onExecutionCycleComplete;
      cycleHandler = cycleHandler == null ? timeHandler : cycleHandler.andThen(timeHandler);
    }
    if (cycleHandler != null) {
      builder.onExecutionCycleComplete(cycleHandler);
    }
  }

  /**
   * Non-enforcing auditing wrapper around {@link JavaAccessRules}. Records each unique would-be
   * denied {@code allow ...} rule at most once per script instance and permits execution to
   * continue so all needed rules can be discovered in a single run.
   */
  public static final class AuditingJavaAccessPolicy implements JavaAccessPolicy {
    private final String scriptName;
    private final String policyLabel;
    private final JavaAccessRules delegate;
    private final SystemMessageQueue systemMessageQueue;
    private final Set<String> reportedAllowRules =
        Collections.synchronizedSet(new LinkedHashSet<>());

    public AuditingJavaAccessPolicy(
        String scriptName,
        String policyLabel,
        JavaAccessRules delegate,
        SystemMessageQueue systemMessageQueue) {
      this.scriptName = Objects.requireNonNull(scriptName, "scriptName");
      this.policyLabel = Objects.requireNonNull(policyLabel, "policyLabel");
      this.delegate = Objects.requireNonNull(delegate, "delegate");
      this.systemMessageQueue = systemMessageQueue;
    }

    @Override
    public boolean isAllowed(AccessRequest request) {
      if (delegate.isAllowed(request)) {
        return true;
      }
      String allowRule = ScriptExceptionHandler.formatAllowRule(request);
      if (reportedAllowRules.add(allowRule)) {
        ScriptExceptionHandler.reportJavaAccessAudit(
            systemMessageQueue, scriptName, policyLabel, request, allowRule);
      }
      return true;
    }

    @Override
    public JavaAccessDeniedHandler.Action onAccessDenied(JavaAccessDeniedException exception) {
      return delegate.onAccessDenied(exception);
    }

    /** Returns the deduplicated {@code allow ...} rules recorded for this script so far. */
    public List<String> recordedAllowRules() {
      synchronized (reportedAllowRules) {
        return List.copyOf(reportedAllowRules);
      }
    }
  }

  private final Path absMinescriptDir;
  private final Supplier<? extends Collection<String>> scriptExtensionsSupplier;
  private final Map<String, PermissionEntry> entriesByKey = new LinkedHashMap<>();

  public PermissionsConfig(Path absMinescriptDir) {
    this(absMinescriptDir, () -> DEFAULT_SCRIPT_EXTENSIONS);
  }

  public PermissionsConfig(
      Path absMinescriptDir, Supplier<? extends Collection<String>> scriptExtensionsSupplier) {
    this.absMinescriptDir = Objects.requireNonNull(absMinescriptDir, "absMinescriptDir");
    this.scriptExtensionsSupplier =
        Objects.requireNonNull(scriptExtensionsSupplier, "scriptExtensionsSupplier");
  }

  /**
   * Registers and validates a {@code permissions[<pattern>] = { ... }} entry.
   *
   * <p>Duplicate canonical keys (such as specifying both {@code permissions[*]} and {@code
   * permissions[**]}) or invalid JSON bodies mark that key as failed closed before throwing {@link
   * IllegalArgumentException}.
   */
  public synchronized void addEntry(String rawPattern, String rawJson) {
    PermissionPattern pattern = PermissionPattern.parse(rawPattern);
    String mapKey = normalizeLookupKey(pattern.canonicalKey());
    String trimmedJson = rawJson == null ? "" : rawJson.trim();

    PermissionEntry existing = entriesByKey.get(mapKey);
    if (existing != null) {
      String error =
          "Duplicate permissions entry: permissions[%s] conflicts with permissions[%s]"
              .formatted(pattern.rawPattern(), existing.rawPattern());
      entriesByKey.put(mapKey, existing.markFailedClosed(error));
      throw new IllegalArgumentException(error);
    }

    try {
      PermissionEntry entry = parseJsonEntry(pattern, trimmedJson);
      entriesByKey.put(mapKey, entry);
    } catch (IllegalArgumentException | JsonParseException e) {
      entriesByKey.put(
          mapKey,
          new PermissionEntry(
              pattern,
              trimmedJson,
              /* audit= */ false,
              /* inheritJavaAccess= */ false,
              /* javaAccessRules= */ null,
              /* inheritEventAccess= */ false,
              /* eventAccessRules= */ null,
              /* maxPyjinnInstructionsPerCycle= */ null,
              /* maxPyjinnGlobalInstructions= */ null,
              /* hasMaxPyjinnTimePerCycle= */ false,
              /* maxPyjinnTimePerCycle= */ null,
              /* hasMaxPyjinnGlobalTime= */ false,
              /* maxPyjinnGlobalTime= */ null,
              /* failedClosed= */ true,
              e.getMessage()));
      throw e;
    }
  }

  /**
   * Validates cross-entry {@code "inherit"} references after {@code config.txt} finishes loading.
   * Entries using {@code "inherit"} without a valid enclosing entry defining that field are marked
   * failed closed and reported via {@code errorReporter}.
   */
  public synchronized void validate(Consumer<String> errorReporter) {
    var reported = new LinkedHashSet<String>();
    Consumer<String> reportOnce =
        msg -> {
          if (reported.add(msg)) {
            errorReporter.accept(msg);
          }
        };

    var toFailClosed = new LinkedHashMap<String, String>();
    for (var mapEntry : entriesByKey.entrySet()) {
      String key = mapEntry.getKey();
      PermissionEntry entry = mapEntry.getValue();
      if (entry.failedClosed()) {
        continue;
      }
      if (entry.inheritJavaAccess()) {
        String error = validateInheritChainForJavaAccess(entry);
        if (error != null) {
          toFailClosed.putIfAbsent(key, error);
          reportOnce.accept(error);
        }
      }
      if (entry.inheritEventAccess()) {
        String error = validateInheritChainForEventAccess(entry);
        if (error != null) {
          toFailClosed.putIfAbsent(key, error);
          reportOnce.accept(error);
        }
      }
    }

    for (var fail : toFailClosed.entrySet()) {
      PermissionEntry existing = entriesByKey.get(fail.getKey());
      if (existing != null) {
        entriesByKey.put(fail.getKey(), existing.markFailedClosed(fail.getValue()));
      }
    }
  }

  private String validateInheritChainForJavaAccess(PermissionEntry entry) {
    List<String> enclosingKeys = enclosingKeysForPattern(entry.pattern());
    for (String ancestorKey : enclosingKeys) {
      PermissionEntry ancestor = entriesByKey.get(normalizeLookupKey(ancestorKey));
      if (ancestor == null) {
        continue;
      }
      if (ancestor.failedClosed()) {
        return "permissions[%s] inherits java_access from failed-closed permissions[%s]"
            .formatted(entry.rawPattern(), ancestor.rawPattern());
      }
      if (ancestor.javaAccessRules() != null) {
        if (!ancestor.inheritJavaAccess()) {
          return null;
        }
        // Ancestor also uses "inherit"; keep walking up the enclosing chain.
      }
    }
    return ("permissions[%s] uses 'inherit' in java_access, but no enclosing permissions entry"
            + " defines java_access")
        .formatted(entry.rawPattern());
  }

  private String validateInheritChainForEventAccess(PermissionEntry entry) {
    List<String> enclosingKeys = enclosingKeysForPattern(entry.pattern());
    for (String ancestorKey : enclosingKeys) {
      PermissionEntry ancestor = entriesByKey.get(normalizeLookupKey(ancestorKey));
      if (ancestor == null) {
        continue;
      }
      if (ancestor.failedClosed()) {
        return "permissions[%s] inherits event_access from failed-closed permissions[%s]"
            .formatted(entry.rawPattern(), ancestor.rawPattern());
      }
      if (ancestor.eventAccessRules() != null) {
        if (!ancestor.inheritEventAccess()) {
          return null;
        }
        // Ancestor also uses "inherit"; keep walking up the enclosing chain.
      }
    }
    return ("permissions[%s] uses 'inherit' in event_access, but no enclosing permissions entry"
            + " defines event_access")
        .formatted(entry.rawPattern());
  }

  public synchronized List<PermissionEntry> entries() {
    return List.copyOf(entriesByKey.values());
  }

  /**
   * Returns the raw JSON configured for {@code rawPattern} (matching by canonical pattern key), or
   * null if not configured.
   */
  public synchronized String getEntryJson(String rawPattern) {
    if (rawPattern == null || rawPattern.trim().isEmpty()) {
      return null;
    }
    try {
      PermissionPattern parsed = PermissionPattern.parse(rawPattern);
      PermissionEntry entry = entriesByKey.get(normalizeLookupKey(parsed.canonicalKey()));
      return entry != null ? entry.rawJson() : null;
    } catch (IllegalArgumentException e) {
      return null;
    }
  }

  /**
   * Resolves the effective {@link ResolvedJavaAccess} for the given script by walking matching
   * {@code permissions[...]} entries from most specific to least specific.
   */
  public synchronized ResolvedJavaAccess resolveJavaAccess(Path scriptPath, String fallbackName) {
    List<PermissionEntry> chain = matchingEntries(scriptPath, fallbackName);
    if (chain.isEmpty()) {
      return ResolvedJavaAccess.UNRESTRICTED;
    }

    Boolean resolvedAudit = null;
    for (PermissionEntry entry : chain) {
      if (entry.failedClosed()) {
        break;
      }
      if (entry.audit() != null) {
        resolvedAudit = entry.audit();
        break;
      }
    }

    var layers = new ArrayList<PermissionEntry>();
    boolean needAncestor = false;
    for (PermissionEntry entry : chain) {
      if (entry.failedClosed()) {
        String label =
            "permissions[%s] (%s)".formatted(entry.rawPattern(), entry.errorMessage());
        return new ResolvedJavaAccess(
            label, FAIL_CLOSED_JAVA_RULES, /* audit= */ false, /* failedClosed= */ true);
      }
      if (entry.javaAccessRules() != null) {
        layers.add(entry);
        if (entry.inheritJavaAccess()) {
          needAncestor = true;
        } else {
          needAncestor = false;
          break;
        }
      }
    }

    if (layers.isEmpty()) {
      return ResolvedJavaAccess.UNRESTRICTED;
    }
    if (needAncestor) {
      PermissionEntry first = layers.get(0);
      String label =
          ("permissions[%s] (uses 'inherit' in java_access, but no enclosing permissions entry"
                  + " defines java_access)")
              .formatted(first.rawPattern());
      return new ResolvedJavaAccess(
          label, FAIL_CLOSED_JAVA_RULES, /* audit= */ false, /* failedClosed= */ true);
    }

    var builder = JavaAccessRules.builder();
    for (int i = layers.size() - 1; i >= 0; --i) {
      builder.parse(layers.get(i).javaAccessRules().stream());
    }

    String label = formatPolicyLabel(layers);
    boolean effectiveAudit = resolvedAudit != null && resolvedAudit;
    return new ResolvedJavaAccess(label, builder.build(), effectiveAudit, /* failedClosed= */ false);
  }

  /** Convenience helper resolving and instantiating a per-script {@link JavaAccessPolicy}. */
  public JavaAccessPolicy createJavaAccessPolicyForScript(
      Path scriptPath, String fallbackName, SystemMessageQueue systemMessageQueue) {
    String displayName = resolveScriptId(scriptPath, fallbackName);
    ResolvedJavaAccess resolved = resolveJavaAccess(scriptPath, fallbackName);
    if (resolved.failedClosed()) {
      String message =
          "Java access policy failed closed for '%s': %s (check config.txt and logs/latest.log)"
              .formatted(displayName, resolved.policyLabel());
      if (systemMessageQueue != null) {
        systemMessageQueue.logUserError("{}", message);
      } else {
        LOGGER.error("{}", message);
      }
    }
    return resolved.createPolicyForScript(displayName, systemMessageQueue);
  }

  /**
   * Resolves the effective {@link ResolvedEventAccess} for the given script by walking matching
   * {@code permissions[...]} entries from most specific to least specific.
   */
  public synchronized ResolvedEventAccess resolveEventAccess(
      Path scriptPath, String fallbackName) {
    List<PermissionEntry> chain = matchingEntries(scriptPath, fallbackName);
    if (chain.isEmpty()) {
      return ResolvedEventAccess.UNRESTRICTED;
    }

    Boolean resolvedAudit = null;
    for (PermissionEntry entry : chain) {
      if (entry.failedClosed()) {
        break;
      }
      if (entry.audit() != null) {
        resolvedAudit = entry.audit();
        break;
      }
    }

    var layers = new ArrayList<PermissionEntry>();
    boolean needAncestor = false;
    for (PermissionEntry entry : chain) {
      if (entry.failedClosed()) {
        String label =
            "permissions[%s] (%s)".formatted(entry.rawPattern(), entry.errorMessage());
        return new ResolvedEventAccess(
            label, List.of(), /* audit= */ false, /* failedClosed= */ true, /* allowAll= */ false);
      }
      if (entry.eventAccessRules() != null) {
        layers.add(entry);
        if (entry.inheritEventAccess()) {
          needAncestor = true;
        } else {
          needAncestor = false;
          break;
        }
      }
    }

    if (layers.isEmpty()) {
      return ResolvedEventAccess.UNRESTRICTED;
    }
    if (needAncestor) {
      PermissionEntry first = layers.get(0);
      String label =
          ("permissions[%s] (uses 'inherit' in event_access, but no enclosing permissions entry"
                  + " defines event_access)")
              .formatted(first.rawPattern());
      return new ResolvedEventAccess(
          label, List.of(), /* audit= */ false, /* failedClosed= */ true, /* allowAll= */ false);
    }

    var combinedRules = new ArrayList<EventRule>();
    for (int i = layers.size() - 1; i >= 0; --i) {
      combinedRules.addAll(layers.get(i).eventAccessRules());
    }

    String label = formatPolicyLabel(layers);
    boolean effectiveAudit = resolvedAudit != null && resolvedAudit;
    return new ResolvedEventAccess(
        label, List.copyOf(combinedRules), effectiveAudit, /* failedClosed= */ false, false);
  }

  /** Convenience helper resolving and instantiating a per-script {@link EventAccessPolicy}. */
  public EventAccessPolicy createEventAccessPolicyForScript(
      Path scriptPath, String fallbackName, SystemMessageQueue systemMessageQueue) {
    String displayName = resolveScriptId(scriptPath, fallbackName);
    ResolvedEventAccess resolved = resolveEventAccess(scriptPath, fallbackName);
    if (resolved.failedClosed()) {
      String message =
          "Event access policy failed closed for '%s': %s (check config.txt and logs/latest.log)"
              .formatted(displayName, resolved.policyLabel());
      if (systemMessageQueue != null) {
        systemMessageQueue.logUserError("{}", message);
      } else {
        LOGGER.error("{}", message);
      }
    }
    return resolved.createPolicyForScript(displayName, systemMessageQueue);
  }

  /**
   * Resolves the effective {@link ResolvedInstructionLimit} for the given script by walking
   * matching {@code permissions[...]} entries from most specific to least specific.
   */
  public synchronized ResolvedInstructionLimit resolveInstructionLimit(
      Path scriptPath, String fallbackName) {
    List<PermissionEntry> chain = matchingEntries(scriptPath, fallbackName);
    if (chain.isEmpty()) {
      return ResolvedInstructionLimit.UNLIMITED;
    }

    Boolean resolvedAudit = null;
    for (PermissionEntry entry : chain) {
      if (entry.failedClosed()) {
        break;
      }
      if (entry.audit() != null) {
        resolvedAudit = entry.audit();
        break;
      }
    }

    Long resolvedCycleLimit = null;
    String cycleLabel = "<unrestricted>";
    for (PermissionEntry entry : chain) {
      if (entry.failedClosed()) {
        String label =
            "permissions[%s] (%s)".formatted(entry.rawPattern(), entry.errorMessage());
        return new ResolvedInstructionLimit(
            label, label, 0L, 0L, /* audit= */ false, /* failedClosed= */ true);
      }
      if (entry.maxPyjinnInstructionsPerCycle() != null) {
        resolvedCycleLimit = entry.maxPyjinnInstructionsPerCycle();
        cycleLabel = "permissions[" + entry.rawPattern() + "]";
        break;
      }
    }

    Long resolvedGlobalLimit = null;
    String globalLabel = null;
    for (PermissionEntry entry : chain) {
      if (entry.failedClosed()) {
        String label =
            "permissions[%s] (%s)".formatted(entry.rawPattern(), entry.errorMessage());
        return new ResolvedInstructionLimit(
            label, label, 0L, 0L, /* audit= */ false, /* failedClosed= */ true);
      }
      if (entry.maxPyjinnGlobalInstructions() != null) {
        resolvedGlobalLimit = entry.maxPyjinnGlobalInstructions();
        globalLabel = "permissions[" + entry.rawPattern() + "]";
        break;
      }
    }

    if (resolvedCycleLimit == null && resolvedGlobalLimit == null) {
      return ResolvedInstructionLimit.UNLIMITED;
    }

    long effectiveCycleLimit =
        resolvedCycleLimit != null ? resolvedCycleLimit : Script.UNLIMITED_INSTRUCTIONS;
    long effectiveGlobalLimit =
        resolvedGlobalLimit != null ? resolvedGlobalLimit : effectiveCycleLimit;
    boolean effectiveAudit =
        resolvedAudit != null
            && resolvedAudit
            && (effectiveCycleLimit != Script.UNLIMITED_INSTRUCTIONS
                || effectiveGlobalLimit != Script.UNLIMITED_INSTRUCTIONS);
    String effectiveGlobalLabel = globalLabel != null ? globalLabel : cycleLabel;
    return new ResolvedInstructionLimit(
        cycleLabel,
        effectiveGlobalLabel,
        effectiveCycleLimit,
        resolvedGlobalLimit,
        effectiveAudit,
        /* failedClosed= */ false);
  }

  /**
   * Convenience helper resolving and instantiating a per-script {@link InstructionLimitPolicy}.
   */
  public InstructionLimitPolicy createInstructionLimitPolicyForScript(
      Path scriptPath, String fallbackName, SystemMessageQueue systemMessageQueue) {
    String displayName = resolveScriptId(scriptPath, fallbackName);
    ResolvedInstructionLimit resolved = resolveInstructionLimit(scriptPath, fallbackName);
    if (resolved.failedClosed()) {
      String message =
          ("Instruction limit policy failed closed for '%s': %s (check config.txt and"
                  + " logs/latest.log)")
              .formatted(displayName, resolved.policyLabel());
      if (systemMessageQueue != null) {
        systemMessageQueue.logUserError("{}", message);
      } else {
        LOGGER.error("{}", message);
      }
    }
    return resolved.createPolicyForScript(displayName, systemMessageQueue);
  }

  /**
   * Resolves {@code max_pyjinn_instructions_per_cycle} for the given script by walking matching
   * {@code permissions[...]} entries from most specific to least specific.
   *
   * <p>Returns {@code 0} if a matching entry failed closed before a valid limit was found, or
   * {@link Script#UNLIMITED_INSTRUCTIONS} ({@code -1}) if no matching entry specifies a limit.
   */
  public synchronized long resolveMaxPyjinnInstructionsPerCycle(
      Path scriptPath, String fallbackName) {
    return resolveInstructionLimit(scriptPath, fallbackName).maxInstructionsPerCycle();
  }

  /**
   * Resolves {@code max_pyjinn_global_instructions} for the given script by walking matching
   * {@code permissions[...]} entries from most specific to least specific, falling back to {@code
   * max_pyjinn_instructions_per_cycle} when not explicitly configured.
   */
  public synchronized long resolveMaxPyjinnGlobalInstructions(
      Path scriptPath, String fallbackName) {
    return resolveInstructionLimit(scriptPath, fallbackName).effectiveMaxGlobalInstructions();
  }

  /**
   * Resolves the effective {@link ResolvedTimeLimit} for the given script by walking matching
   * {@code permissions[...]} entries from most specific to least specific.
   */
  public synchronized ResolvedTimeLimit resolveTimeLimit(Path scriptPath, String fallbackName) {
    List<PermissionEntry> chain = matchingEntries(scriptPath, fallbackName);
    if (chain.isEmpty()) {
      return ResolvedTimeLimit.UNLIMITED;
    }

    Boolean resolvedAudit = null;
    for (PermissionEntry entry : chain) {
      if (entry.failedClosed()) {
        break;
      }
      if (entry.audit() != null) {
        resolvedAudit = entry.audit();
        break;
      }
    }

    boolean hasResolvedCycleTime = false;
    Duration resolvedCycleTime = Script.UNLIMITED_TIME;
    String cycleLabel = "<unrestricted>";
    for (PermissionEntry entry : chain) {
      if (entry.failedClosed()) {
        String label =
            "permissions[%s] (%s)".formatted(entry.rawPattern(), entry.errorMessage());
        return new ResolvedTimeLimit(
            label,
            label,
            Duration.ZERO,
            /* hasMaxGlobalTime= */ true,
            Duration.ZERO,
            /* audit= */ false,
            /* failedClosed= */ true);
      }
      if (entry.hasMaxPyjinnTimePerCycle()) {
        hasResolvedCycleTime = true;
        resolvedCycleTime = entry.maxPyjinnTimePerCycle();
        cycleLabel = "permissions[" + entry.rawPattern() + "]";
        break;
      }
    }

    boolean hasResolvedGlobalTime = false;
    Duration resolvedGlobalTime = Script.UNLIMITED_TIME;
    String globalLabel = null;
    for (PermissionEntry entry : chain) {
      if (entry.failedClosed()) {
        String label =
            "permissions[%s] (%s)".formatted(entry.rawPattern(), entry.errorMessage());
        return new ResolvedTimeLimit(
            label,
            label,
            Duration.ZERO,
            /* hasMaxGlobalTime= */ true,
            Duration.ZERO,
            /* audit= */ false,
            /* failedClosed= */ true);
      }
      if (entry.hasMaxPyjinnGlobalTime()) {
        hasResolvedGlobalTime = true;
        resolvedGlobalTime = entry.maxPyjinnGlobalTime();
        globalLabel = "permissions[" + entry.rawPattern() + "]";
        break;
      }
    }

    if (!hasResolvedCycleTime && !hasResolvedGlobalTime) {
      return ResolvedTimeLimit.UNLIMITED;
    }

    Duration effectiveCycleTime =
        hasResolvedCycleTime ? resolvedCycleTime : Script.UNLIMITED_TIME;
    Duration effectiveGlobalTime =
        hasResolvedGlobalTime ? resolvedGlobalTime : effectiveCycleTime;
    boolean effectiveAudit =
        resolvedAudit != null
            && resolvedAudit
            && (effectiveCycleTime != Script.UNLIMITED_TIME
                || effectiveGlobalTime != Script.UNLIMITED_TIME);
    String effectiveGlobalLabel = globalLabel != null ? globalLabel : cycleLabel;
    return new ResolvedTimeLimit(
        cycleLabel,
        effectiveGlobalLabel,
        effectiveCycleTime,
        hasResolvedGlobalTime,
        resolvedGlobalTime,
        effectiveAudit,
        /* failedClosed= */ false);
  }

  /** Convenience helper resolving and instantiating a per-script {@link TimeLimitPolicy}. */
  public TimeLimitPolicy createTimeLimitPolicyForScript(
      Path scriptPath, String fallbackName, SystemMessageQueue systemMessageQueue) {
    String displayName = resolveScriptId(scriptPath, fallbackName);
    ResolvedTimeLimit resolved = resolveTimeLimit(scriptPath, fallbackName);
    if (resolved.failedClosed()) {
      String message =
          ("Time limit policy failed closed for '%s': %s (check config.txt and logs/latest.log)")
              .formatted(displayName, resolved.policyLabel());
      if (systemMessageQueue != null) {
        systemMessageQueue.logUserError("{}", message);
      } else {
        LOGGER.error("{}", message);
      }
    }
    return resolved.createPolicyForScript(displayName, systemMessageQueue);
  }

  /**
   * Resolves {@code max_pyjinn_milliseconds_per_cycle} for the given script by walking matching
   * {@code permissions[...]} entries from most specific to least specific.
   *
   * <p>Returns {@link Duration#ZERO} if a matching entry failed closed before a valid limit was
   * found, or {@link Script#UNLIMITED_TIME} ({@code null}) if no matching entry specifies a limit.
   */
  public synchronized Duration resolveMaxPyjinnTimePerCycle(Path scriptPath, String fallbackName) {
    return resolveTimeLimit(scriptPath, fallbackName).maxTimePerCycle();
  }

  /**
   * Resolves {@code max_pyjinn_global_milliseconds} for the given script by walking matching {@code
   * permissions[...]} entries from most specific to least specific, falling back to {@code
   * max_pyjinn_milliseconds_per_cycle} when not explicitly configured.
   */
  public synchronized Duration resolveMaxPyjinnGlobalTime(Path scriptPath, String fallbackName) {
    return resolveTimeLimit(scriptPath, fallbackName).effectiveMaxGlobalTime();
  }

  private List<PermissionEntry> matchingEntries(Path scriptPath, String fallbackName) {
    if (entriesByKey.isEmpty()) {
      return List.of();
    }
    List<String> candidateKeys = candidateKeysForScript(scriptPath, fallbackName);
    var result = new ArrayList<PermissionEntry>();
    for (String key : candidateKeys) {
      PermissionEntry entry = entriesByKey.get(normalizeLookupKey(key));
      if (entry != null) {
        result.add(entry);
      }
    }
    return result;
  }

  private List<String> candidateKeysForScript(Path scriptPath, String fallbackName) {
    var keys = new ArrayList<String>();
    final String scriptId;
    final boolean isVirtual;
    final boolean isUnderMinescript;

    if (scriptPath != null) {
      Path canonicalScript = canonicalizeBestEffort(scriptPath);
      Path canonicalBase = canonicalizeBestEffort(absMinescriptDir);
      if (canonicalScript.startsWith(canonicalBase)) {
        scriptId = normalizeSlashes(canonicalBase.relativize(canonicalScript).toString());
        isVirtual = false;
        isUnderMinescript = true;
      } else {
        scriptId = normalizeSlashes(canonicalScript.toString());
        isVirtual = false;
        isUnderMinescript = false;
      }
    } else {
      scriptId =
          (fallbackName != null && !fallbackName.isEmpty())
              ? normalizeSlashes(fallbackName)
              : "<stdin>";
      isVirtual = true;
      isUnderMinescript = false;
    }

    keys.add(scriptId);
    String withoutExt = stripScriptExtension(scriptId);
    if (withoutExt != null) {
      keys.add(withoutExt);
    }

    if (!isVirtual) {
      String dir = parentOf(scriptId);
      if (dir.isEmpty()) {
        if (isUnderMinescript) {
          keys.add("./*");
        }
      } else {
        keys.add(dir + "/*");
        String cur = dir;
        while (!cur.isEmpty() && !cur.equals("/")) {
          keys.add(cur + "/**");
          cur = parentOf(cur);
        }
      }
    }

    keys.add("**");
    return keys;
  }

  private List<String> enclosingKeysForPattern(PermissionPattern pattern) {
    var keys = new ArrayList<String>();
    switch (pattern.kind()) {
      case DIR_TRANSITIVE -> {
        if (pattern.dir().isEmpty()) {
          // Global ** has no enclosing ancestor.
          return List.of();
        }
        String cur = parentOf(pattern.dir());
        while (!cur.isEmpty() && !cur.equals("/")) {
          keys.add(cur + "/**");
          cur = parentOf(cur);
        }
        keys.add("**");
      }
      case ROOT_DIRECT -> keys.add("**");
      case DIR_DIRECT -> {
        String cur = pattern.dir();
        while (!cur.isEmpty() && !cur.equals("/")) {
          keys.add(cur + "/**");
          cur = parentOf(cur);
        }
        keys.add("**");
      }
      case EXACT -> {
        String withoutExt = stripScriptExtension(pattern.canonicalKey());
        if (withoutExt != null) {
          keys.add(withoutExt);
        }
        String dir = pattern.dir();
        if (dir.isEmpty()) {
          keys.add("./*");
        } else {
          keys.add(dir + "/*");
          String cur = dir;
          while (!cur.isEmpty() && !cur.equals("/")) {
            keys.add(cur + "/**");
            cur = parentOf(cur);
          }
        }
        keys.add("**");
      }
    }
    return keys;
  }

  private static PermissionEntry parseJsonEntry(PermissionPattern pattern, String rawJson) {
    if (rawJson == null || rawJson.isEmpty()) {
      throw new IllegalArgumentException(
          "permissions[" + pattern.rawPattern() + "] must be a JSON object");
    }
    JsonElement root = JsonParser.parseString(rawJson);
    if (root == null || !root.isJsonObject()) {
      throw new IllegalArgumentException(
          "permissions[" + pattern.rawPattern() + "] must be a JSON object");
    }
    JsonObject obj = root.getAsJsonObject();

    Boolean audit = null;
    boolean inheritJavaAccess = false;
    List<String> javaAccessRules = null;
    boolean inheritEventAccess = false;
    List<EventRule> eventAccessRules = null;
    Long maxInstructions = null;
    Long maxGlobalInstructions = null;
    boolean hasMaxTimePerCycle = false;
    Duration maxTimePerCycle = null;
    boolean hasMaxGlobalTime = false;
    Duration maxGlobalTime = null;

    for (var field : obj.entrySet()) {
      String key = field.getKey();
      JsonElement val = field.getValue();
      switch (key) {
        case "audit" -> {
          if (val == null || !val.isJsonPrimitive() || !val.getAsJsonPrimitive().isBoolean()) {
            throw new IllegalArgumentException(
                "permissions[" + pattern.rawPattern() + "] 'audit' must be a boolean");
          }
          audit = val.getAsBoolean();
        }
        case "java_access" -> {
          var parsed = parseJavaAccessArray(pattern.rawPattern(), val);
          inheritJavaAccess = parsed.inherit();
          javaAccessRules = parsed.rules();
        }
        case "event_access" -> {
          var parsed = parseEventAccessArray(pattern.rawPattern(), val);
          inheritEventAccess = parsed.inherit();
          eventAccessRules = parsed.rules();
        }
        case "max_pyjinn_instructions_per_cycle" ->
            maxInstructions = parseInstructionLimit(pattern.rawPattern(), key, val);
        case "max_pyjinn_global_instructions" ->
            maxGlobalInstructions = parseInstructionLimit(pattern.rawPattern(), key, val);
        case "max_pyjinn_milliseconds_per_cycle" -> {
          hasMaxTimePerCycle = true;
          maxTimePerCycle = parseTimeLimitMillis(pattern.rawPattern(), key, val);
        }
        case "max_pyjinn_global_milliseconds" -> {
          hasMaxGlobalTime = true;
          maxGlobalTime = parseTimeLimitMillis(pattern.rawPattern(), key, val);
        }
        default ->
            throw new IllegalArgumentException(
                "Unknown field in permissions[" + pattern.rawPattern() + "]: \"" + key + "\"");
      }
    }

    return new PermissionEntry(
        pattern,
        rawJson,
        audit,
        inheritJavaAccess,
        javaAccessRules,
        inheritEventAccess,
        eventAccessRules,
        maxInstructions,
        maxGlobalInstructions,
        hasMaxTimePerCycle,
        maxTimePerCycle,
        hasMaxGlobalTime,
        maxGlobalTime,
        /* failedClosed= */ false,
        /* errorMessage= */ null);
  }

  private static Duration parseTimeLimitMillis(
      String rawPattern, String fieldName, JsonElement val) {
    if (val == null || val.isJsonNull()) {
      return Script.UNLIMITED_TIME;
    }
    if (!val.isJsonPrimitive() || !val.getAsJsonPrimitive().isNumber()) {
      throw new IllegalArgumentException(
          "permissions["
              + rawPattern
              + "] '"
              + fieldName
              + "' must be a non-negative number or null");
    }
    String raw = val.getAsJsonPrimitive().getAsString();
    final BigDecimal millis;
    try {
      millis = new BigDecimal(raw);
    } catch (NumberFormatException e) {
      throw new IllegalArgumentException(
          "permissions["
              + rawPattern
              + "] '"
              + fieldName
              + "' must be a non-negative number or null, got: "
              + raw);
    }
    if (millis.signum() < 0) {
      throw new IllegalArgumentException(
          "permissions[" + rawPattern + "] '" + fieldName + "' must be >= 0 or null, got: " + raw);
    }
    if (millis.signum() == 0) {
      return Duration.ZERO;
    }
    if (millis.compareTo(MAX_TIME_LIMIT_MILLIS) > 0) {
      throw new IllegalArgumentException(
          "permissions["
              + rawPattern
              + "] '"
              + fieldName
              + "' exceeds maximum supported duration: "
              + raw);
    }
    long nanos = millis.movePointRight(6).setScale(0, RoundingMode.HALF_UP).longValueExact();
    if (nanos == 0L) {
      nanos = 1L;
    }
    return Duration.ofNanos(nanos);
  }

  private static long parseInstructionLimit(String rawPattern, String fieldName, JsonElement val) {
    if (val == null || !val.isJsonPrimitive() || !val.getAsJsonPrimitive().isNumber()) {
      throw new IllegalArgumentException(
          "permissions[" + rawPattern + "] '" + fieldName + "' must be an integer >= -1");
    }
    try {
      long parsed = Long.parseLong(val.getAsJsonPrimitive().getAsString());
      if (parsed < Script.UNLIMITED_INSTRUCTIONS) {
        throw new IllegalArgumentException(
            "permissions[" + rawPattern + "] '" + fieldName + "' must be >= -1, got: " + parsed);
      }
      return parsed;
    } catch (NumberFormatException e) {
      throw new IllegalArgumentException(
          "permissions[" + rawPattern + "] '" + fieldName + "' must be an integer >= -1, got: "
              + val);
    }
  }

  private record ParsedRuleList<T>(boolean inherit, List<T> rules) {}

  private static ParsedRuleList<String> parseJavaAccessArray(String rawPattern, JsonElement val) {
    if (val == null || !val.isJsonArray()) {
      throw new IllegalArgumentException(
          "permissions[" + rawPattern + "] 'java_access' must be a JSON array of strings");
    }
    JsonArray array = val.getAsJsonArray();
    boolean inherit = false;
    var rules = new ArrayList<String>(array.size());
    for (int i = 0; i < array.size(); ++i) {
      JsonElement elem = array.get(i);
      if (elem == null || !elem.isJsonPrimitive() || !elem.getAsJsonPrimitive().isString()) {
        throw new IllegalArgumentException(
            "permissions[" + rawPattern + "] 'java_access' entries must be strings");
      }
      String rule = elem.getAsString();
      if (rule.trim().equals(INHERIT_DIRECTIVE)) {
        if (i != 0) {
          throw new IllegalArgumentException(
              "permissions["
                  + rawPattern
                  + "] 'inherit' in java_access must be the first element");
        }
        inherit = true;
      } else {
        rules.add(rule);
      }
    }

    // Validate rule syntax eagerly so mistakes in config.txt are reported immediately on load.
    JavaAccessRules.builder().parse(rules.stream()).build();
    return new ParsedRuleList<>(inherit, List.copyOf(rules));
  }

  private static ParsedRuleList<EventRule> parseEventAccessArray(
      String rawPattern, JsonElement val) {
    if (val == null || !val.isJsonArray()) {
      throw new IllegalArgumentException(
          "permissions[" + rawPattern + "] 'event_access' must be a JSON array of strings");
    }
    JsonArray array = val.getAsJsonArray();
    boolean inherit = false;
    var rules = new ArrayList<EventRule>(array.size());
    for (int i = 0; i < array.size(); ++i) {
      JsonElement elem = array.get(i);
      if (elem == null || !elem.isJsonPrimitive() || !elem.getAsJsonPrimitive().isString()) {
        throw new IllegalArgumentException(
            "permissions[" + rawPattern + "] 'event_access' entries must be strings");
      }
      String token = elem.getAsString().trim();
      if (token.isEmpty()) {
        throw new IllegalArgumentException(
            "permissions[" + rawPattern + "] 'event_access' contains an empty entry");
      }
      if (token.equals(INHERIT_DIRECTIVE)) {
        if (i != 0) {
          throw new IllegalArgumentException(
              "permissions["
                  + rawPattern
                  + "] 'inherit' in event_access must be the first element");
        }
        inherit = true;
      } else {
        rules.add(parseEventRule(rawPattern, token));
      }
    }
    return new ParsedRuleList<>(inherit, List.copyOf(rules));
  }

  private static EventRule parseEventRule(String rawPattern, String token) {
    if (token.equals("*")) {
      return new EventRule(/* allow= */ true, EventMatchKind.ALL, null);
    }

    final boolean allow;
    final String target;
    if (token.startsWith("-")) {
      allow = false;
      target = token.substring(1);
    } else {
      allow = true;
      target = token;
    }

    if (target.isEmpty() || target.equals(INHERIT_DIRECTIVE)) {
      throw new IllegalArgumentException(
          "Invalid event_access rule in permissions[" + rawPattern + "]: \"" + token + "\"");
    }
    if (target.equals("*")) {
      return new EventRule(allow, EventMatchKind.ALL, null);
    }
    if (target.equals("render_*")) {
      return new EventRule(allow, EventMatchKind.RENDER_ALL, null);
    }
    if (target.equals("render_before_*")) {
      return new EventRule(allow, EventMatchKind.RENDER_BEFORE_ALL, null);
    }
    if (target.equals("render_after_*")) {
      return new EventRule(allow, EventMatchKind.RENDER_AFTER_ALL, null);
    }

    String canonical = normalizeEventName(target);
    if (Minescript.STATIC_EVENT_NAMES.contains(canonical)
        || EXACT_RENDER_EVENT_RE.matcher(canonical).matches()) {
      return new EventRule(allow, EventMatchKind.EXACT, canonical);
    }

    throw new IllegalArgumentException(
        "Unknown event type in permissions[" + rawPattern + "] event_access: \"" + token + "\"");
  }

  static String normalizeEventName(String eventName) {
    return RENDER_ALIAS.equals(eventName) ? RENDER_CANONICAL : eventName;
  }

  private static String formatPolicyLabel(List<PermissionEntry> layers) {
    if (layers.size() == 1) {
      return "permissions[" + layers.get(0).rawPattern() + "]";
    }
    var sb = new StringBuilder();
    for (int i = 0; i < layers.size(); ++i) {
      if (i > 0) {
        sb.append(" -> ");
      }
      sb.append("permissions[").append(layers.get(i).rawPattern()).append(']');
    }
    return sb.toString();
  }

  String resolveScriptId(Path scriptPath, String fallbackName) {
    if (scriptPath != null) {
      Path canonicalScript = canonicalizeBestEffort(scriptPath);
      Path canonicalBase = canonicalizeBestEffort(absMinescriptDir);
      if (canonicalScript.startsWith(canonicalBase)) {
        return normalizeSlashes(canonicalBase.relativize(canonicalScript).toString());
      }
      return normalizeSlashes(canonicalScript.toString());
    }
    if (fallbackName != null && !fallbackName.isEmpty()) {
      return normalizeSlashes(fallbackName);
    }
    return "<stdin>";
  }

  private String stripScriptExtension(String path) {
    Collection<String> extensions = scriptExtensionsSupplier.get();
    if (extensions == null) {
      return null;
    }
    String bestMatch = null;
    for (String ext : extensions) {
      if (ext != null
          && !ext.isEmpty()
          && path.length() > ext.length()
          && (bestMatch == null || ext.length() > bestMatch.length())
          && path.regionMatches(
              /* ignoreCase= */ true, path.length() - ext.length(), ext, 0, ext.length())) {
        bestMatch = ext;
      }
    }
    return bestMatch == null ? null : path.substring(0, path.length() - bestMatch.length());
  }

  private static String parentOf(String path) {
    int lastSlash = path.lastIndexOf('/');
    if (lastSlash < 0) {
      return "";
    }
    if (lastSlash == 0) {
      return "/";
    }
    return path.substring(0, lastSlash);
  }

  private static String normalizeSlashes(String path) {
    String normalized = path.trim().replace('\\', '/');
    while (normalized.startsWith("./")) {
      normalized = normalized.substring(2);
    }
    return normalized;
  }

  private static String normalizeLookupKey(String canonicalKey) {
    return IS_CASE_INSENSITIVE_OS ? canonicalKey.toLowerCase(Locale.ROOT) : canonicalKey;
  }

  private static Path canonicalizeBestEffort(Path path) {
    Path abs = path.toAbsolutePath().normalize();
    try {
      return abs.toRealPath();
    } catch (IOException e) {
      Path current = abs;
      var trailing = new ArrayList<Path>();
      while (current != null && !Files.exists(current)) {
        Path fileName = current.getFileName();
        if (fileName == null) {
          return abs;
        }
        trailing.add(fileName);
        current = current.getParent();
      }
      if (current == null) {
        return abs;
      }
      try {
        Path resolved = current.toRealPath();
        for (int i = trailing.size() - 1; i >= 0; --i) {
          resolved = resolved.resolve(trailing.get(i));
        }
        return resolved;
      } catch (IOException ignored) {
        return abs;
      }
    }
  }

  private static boolean isCaseInsensitiveOs() {
    String os = System.getProperty("os.name", "").toLowerCase(Locale.ROOT);
    return os.contains("win") || os.contains("mac");
  }
}
