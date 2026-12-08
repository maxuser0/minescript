// SPDX-FileCopyrightText: © 2022-2026 Greg Christiana <maxuser@minescript.net>
// SPDX-License-Identifier: GPL-3.0-only

package net.minescript.common;

import com.google.gson.JsonDeserializationContext;
import com.google.gson.JsonDeserializer;
import com.google.gson.JsonElement;
import com.google.gson.JsonParseException;
import com.google.gson.annotations.JsonAdapter;
import com.google.gson.annotations.SerializedName;
import java.io.IOException;
import java.lang.reflect.Type;
import java.nio.file.Files;
import java.nio.file.Path;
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
import java.util.function.Consumer;
import java.util.function.Supplier;
import java.util.regex.Pattern;
import org.apache.logging.log4j.LogManager;
import org.apache.logging.log4j.Logger;
import org.pyjinn.interpreter.JavaAccessDeniedException;
import org.pyjinn.interpreter.JavaAccessDeniedHandler;
import org.pyjinn.interpreter.JavaAccessPolicy;
import org.pyjinn.interpreter.JavaAccessRules;

/**
 * Manages named {@link JavaAccessRules} policies and per-script policy bindings loaded from {@code
 * config.txt}.
 */
public class JavaAccessConfig {
  private static final Logger LOGGER = LogManager.getLogger();

  private static final boolean IS_CASE_INSENSITIVE_OS = isCaseInsensitiveOs();
  private static final String AUDIT_PREFIX = "audit:";
  private static final List<String> DEFAULT_SCRIPT_EXTENSIONS = List.of(".pyj", ".py");

  private static final JavaAccessRules FAIL_CLOSED_RULES =
      JavaAccessRules.builder().denyAll().onDeniedThrowOutOfScript().build();

  /**
   * Gson deserializer that accepts either a single JSON string or a JSON array of strings for
   * {@code "extends"}.
   */
  static final class StringOrListAdapter implements JsonDeserializer<List<String>> {
    @Override
    public List<String> deserialize(
        JsonElement json, Type typeOfT, JsonDeserializationContext context)
        throws JsonParseException {
      if (json == null || json.isJsonNull()) {
        return List.of();
      }
      if (json.isJsonPrimitive() && json.getAsJsonPrimitive().isString()) {
        return List.of(json.getAsString());
      }
      if (json.isJsonArray()) {
        var array = json.getAsJsonArray();
        var result = new ArrayList<String>(array.size());
        for (JsonElement element : array) {
          if (element == null
              || !element.isJsonPrimitive()
              || !element.getAsJsonPrimitive().isString()) {
            throw new JsonParseException("'extends' array entries must be strings");
          }
          result.add(element.getAsString());
        }
        return List.copyOf(result);
      }
      throw new JsonParseException("'extends' must be a string or array of strings");
    }
  }

  /** JSON-deserializable representation of a {@code java_access_policy[<name>] = { ... }} entry. */
  public record PolicyConfig(
      @SerializedName("extends") @JsonAdapter(StringOrListAdapter.class)
          List<String> extendsPolicies,
      Boolean audit,
      List<String> rules) {
    public PolicyConfig(Boolean audit, List<String> rules) {
      this(List.of(), audit, rules);
    }
  }

  /** Parsed and validated named policy definition. */
  public record PolicyDefinition(
      String name, List<String> extendsPolicies, Boolean audit, List<String> rules) {}

  private enum SpecificityTier {
    CATCH_ALL(1),
    GLOB(2),
    EXACT(3);

    final int rank;

    SpecificityTier(int rank) {
      this.rank = rank;
    }
  }

  /** A single {@code java_access[<pattern>]=<spec>} binding entry. */
  public static final class ScriptBinding {
    private final String rawPattern;
    private final String normalizedPattern;
    private final String rawSpec;
    private final boolean bindingAudit;
    private final List<String> policyNames;
    private final SpecificityTier tier;
    private final int literalPrefixSegments;
    private final int order;
    private final Pattern globRegex;
    private final boolean hasExplicitExtension;

    ScriptBinding(
        String rawPattern,
        String normalizedPattern,
        String rawSpec,
        boolean bindingAudit,
        List<String> policyNames,
        SpecificityTier tier,
        int literalPrefixSegments,
        int order,
        Pattern globRegex,
        boolean hasExplicitExtension) {
      this.rawPattern = rawPattern;
      this.normalizedPattern = normalizedPattern;
      this.rawSpec = rawSpec;
      this.bindingAudit = bindingAudit;
      this.policyNames = List.copyOf(policyNames);
      this.tier = tier;
      this.literalPrefixSegments = literalPrefixSegments;
      this.order = order;
      this.globRegex = globRegex;
      this.hasExplicitExtension = hasExplicitExtension;
    }

    public String rawPattern() {
      return rawPattern;
    }

    public String rawSpec() {
      return rawSpec;
    }

    public boolean bindingAudit() {
      return bindingAudit;
    }

    public List<String> policyNames() {
      return policyNames;
    }

    boolean matches(String scriptId, String scriptIdWithoutExt) {
      return switch (tier) {
        case CATCH_ALL -> true;
        case EXACT ->
            equalsPath(normalizedPattern, scriptId)
                || (scriptIdWithoutExt != null && equalsPath(normalizedPattern, scriptIdWithoutExt));
        case GLOB ->
            globRegex.matcher(scriptId).matches()
                || (!hasExplicitExtension
                    && scriptIdWithoutExt != null
                    && globRegex.matcher(scriptIdWithoutExt).matches());
      };
    }

    /**
     * Returns positive if {@code this} is higher priority than {@code other}: exact > glob (more
     * literal prefix segments > fewer) > catch-all, with later order winning ties.
     */
    int comparePriorityTo(ScriptBinding other) {
      int cmp = Integer.compare(this.tier.rank, other.tier.rank);
      if (cmp != 0) {
        return cmp;
      }
      if (this.tier == SpecificityTier.GLOB) {
        cmp = Integer.compare(this.literalPrefixSegments, other.literalPrefixSegments);
        if (cmp != 0) {
          return cmp;
        }
      }
      return Integer.compare(this.order, other.order);
    }
  }

  /** Resolved policy configuration for a specific script invocation. */
  public record ResolvedPolicy(
      String policyLabel, JavaAccessRules rules, boolean audit, boolean failedClosed) {

    public static final ResolvedPolicy UNRESTRICTED =
        new ResolvedPolicy("<unrestricted>", null, false, false);

    /**
     * Creates a fresh {@link JavaAccessPolicy} instance for a single script execution. When audit
     * mode is enabled, each script gets its own deduplicating {@link AuditingJavaAccessPolicy}.
     */
    public JavaAccessPolicy createPolicyForScript(
        String scriptName, SystemMessageQueue systemMessageQueue) {
      if (rules == null) {
        return JavaAccessPolicy.allowAll();
      }
      if (audit) {
        return new AuditingJavaAccessPolicy(scriptName, policyLabel, rules, systemMessageQueue);
      }
      return rules;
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
  private final Map<String, PolicyDefinition> policies = new LinkedHashMap<>();
  private final List<ScriptBinding> bindings = new ArrayList<>();

  public JavaAccessConfig(Path absMinescriptDir) {
    this(absMinescriptDir, () -> DEFAULT_SCRIPT_EXTENSIONS);
  }

  public JavaAccessConfig(
      Path absMinescriptDir, Supplier<? extends Collection<String>> scriptExtensionsSupplier) {
    this.absMinescriptDir = Objects.requireNonNull(absMinescriptDir, "absMinescriptDir");
    this.scriptExtensionsSupplier =
        Objects.requireNonNull(scriptExtensionsSupplier, "scriptExtensionsSupplier");
  }

  /**
   * Registers and validates a named policy definition from {@code java_access_policy[<name>] = {
   * ... }}.
   */
  public void addPolicy(String rawName, PolicyConfig config) {
    if (rawName == null || rawName.trim().isEmpty()) {
      throw new IllegalArgumentException("java_access_policy[...] requires a non-empty policy name");
    }
    String name = rawName.trim();
    if (name.indexOf(',') >= 0
        || name.indexOf(':') >= 0
        || name.indexOf('"') >= 0
        || name.indexOf('\'') >= 0
        || containsWhitespace(name)) {
      throw new IllegalArgumentException(
          "java_access_policy name must not contain quotes, whitespace, ',', or ':': \""
              + name
              + "\"");
    }
    if (config == null) {
      throw new IllegalArgumentException(
          "java_access_policy[" + name + "] must be a JSON object");
    }

    List<String> parentNames = new ArrayList<>();
    if (config.extendsPolicies() != null) {
      for (String rawParent : config.extendsPolicies()) {
        if (rawParent == null || rawParent.trim().isEmpty()) {
          throw new IllegalArgumentException(
              "java_access_policy[" + name + "] contains an empty policy name in 'extends'");
        }
        String parent = rawParent.trim();
        if (parent.indexOf(',') >= 0
            || parent.indexOf(':') >= 0
            || parent.indexOf('"') >= 0
            || parent.indexOf('\'') >= 0
            || containsWhitespace(parent)) {
          throw new IllegalArgumentException(
              "java_access_policy["
                  + name
                  + "] has invalid parent name in 'extends': \""
                  + parent
                  + "\"");
        }
        parentNames.add(parent);
      }
    }

    List<String> sanitizedRules = new ArrayList<>();
    if (config.rules() != null) {
      for (String rule : config.rules()) {
        if (rule != null) {
          sanitizedRules.add(rule);
        }
      }
    }

    // Validate rule syntax eagerly so mistakes in config.txt are reported immediately on load.
    JavaAccessRules.builder().parse(sanitizedRules.stream()).build();

    var definition =
        new PolicyDefinition(
            name, List.copyOf(parentNames), config.audit(), List.copyOf(sanitizedRules));
    if (policies.put(name, definition) != null) {
      LOGGER.warn("Replacing existing java_access_policy[{}] definition", name);
    }
  }

  /** Registers a {@code java_access[<pattern>]=<spec>} binding entry. */
  public void addBinding(String rawPattern, String rawSpec) {
    if (rawPattern == null || rawPattern.trim().isEmpty()) {
      throw new IllegalArgumentException("java_access[...] requires a non-empty script pattern");
    }
    if (rawSpec == null || rawSpec.trim().isEmpty()) {
      throw new IllegalArgumentException("java_access[" + rawPattern + "] requires a policy spec");
    }

    String normalizedPattern = normalizePathPattern(rawPattern);
    if (normalizedPattern.isEmpty()) {
      throw new IllegalArgumentException("java_access[...] pattern is empty after normalization");
    }

    String spec = rawSpec.trim();
    boolean bindingAudit = false;
    String remainingSpec = spec;
    if (remainingSpec.regionMatches(
        /* ignoreCase= */ true, 0, AUDIT_PREFIX, 0, AUDIT_PREFIX.length())) {
      bindingAudit = true;
      remainingSpec = remainingSpec.substring(AUDIT_PREFIX.length()).trim();
    }
    if (remainingSpec.isEmpty()) {
      throw new IllegalArgumentException(
          "java_access[" + rawPattern + "] is missing policy name(s) after 'audit:'");
    }

    String[] parts = remainingSpec.split(",", -1);
    var policyNames = new ArrayList<String>(parts.length);
    for (String part : parts) {
      String trimmed = part.trim();
      if (trimmed.isEmpty()) {
        throw new IllegalArgumentException(
            "java_access[" + rawPattern + "] contains an empty policy name in: \"" + rawSpec + "\"");
      }
      policyNames.add(trimmed);
    }

    final SpecificityTier tier;
    final int literalPrefixSegments;
    final Pattern globRegex;
    if (normalizedPattern.equals("*") || normalizedPattern.equals("**")) {
      tier = SpecificityTier.CATCH_ALL;
      literalPrefixSegments = 0;
      globRegex = null;
    } else if (isGlobPattern(normalizedPattern)) {
      tier = SpecificityTier.GLOB;
      literalPrefixSegments = countLiteralPrefixSegments(normalizedPattern);
      globRegex = compileGlobPattern(normalizedPattern);
    } else {
      tier = SpecificityTier.EXACT;
      literalPrefixSegments = 0;
      globRegex = null;
    }

    boolean hasExplicitExtension = hasExplicitExtension(normalizedPattern);
    bindings.add(
        new ScriptBinding(
            rawPattern.trim(),
            normalizedPattern,
            spec,
            bindingAudit,
            policyNames,
            tier,
            literalPrefixSegments,
            bindings.size(),
            globRegex,
            hasExplicitExtension));
  }

  /**
   * Validates that all policy {@code extends} references and {@code java_access[...]} bindings
   * resolve without missing policies or inheritance cycles. Called after {@code config.txt}
   * finishes loading.
   */
  public void validateBindings(Consumer<String> errorReporter) {
    var reportedErrors = new LinkedHashSet<String>();
    Consumer<String> reportOnce =
        msg -> {
          if (reportedErrors.add(msg)) {
            errorReporter.accept(msg);
          }
        };

    for (var policy : policies.values()) {
      for (String parentName : policy.extendsPolicies()) {
        if (!policies.containsKey(parentName)) {
          reportOnce.accept(
              "java_access_policy["
                  + policy.name()
                  + "] extends unknown java_access_policy: \""
                  + parentName
                  + "\"");
        }
      }
      var visiting = new LinkedHashSet<String>();
      var visited = new LinkedHashSet<String>();
      var expanded = new ArrayList<PolicyDefinition>();
      expandPolicy(
          policy.name(),
          visiting,
          visited,
          expanded,
          error -> {
            if (error.startsWith("Cyclic ")) {
              reportOnce.accept(error);
            }
          });
    }

    for (var binding : bindings) {
      for (String policyName : binding.policyNames()) {
        if (!policies.containsKey(policyName)) {
          reportOnce.accept(
              "java_access["
                  + binding.rawPattern()
                  + "] references unknown java_access_policy: \""
                  + policyName
                  + "\"");
        }
      }
    }
  }

  public Map<String, PolicyDefinition> policies() {
    return Collections.unmodifiableMap(policies);
  }

  public List<ScriptBinding> bindings() {
    return Collections.unmodifiableList(bindings);
  }

  /** Returns the raw spec of the last binding registered for {@code rawPattern}, or null. */
  public String getBindingSpec(String rawPattern) {
    String normalized = normalizePathPattern(rawPattern);
    for (int i = bindings.size() - 1; i >= 0; --i) {
      var binding = bindings.get(i);
      if (equalsPath(binding.normalizedPattern, normalized)) {
        return binding.rawSpec();
      }
    }
    return null;
  }

  /**
   * Resolves the highest-priority {@link ResolvedPolicy} for the given script.
   *
   * @param scriptPath on-disk path of the script (may be null for virtual/embedded scripts like
   *     {@code __eval__.pyj}).
   * @param fallbackName script name used when {@code scriptPath} is null.
   */
  public ResolvedPolicy resolve(Path scriptPath, String fallbackName) {
    if (bindings.isEmpty()) {
      return ResolvedPolicy.UNRESTRICTED;
    }

    String scriptId = resolveScriptId(scriptPath, fallbackName);
    String scriptIdWithoutExt = stripScriptExtension(scriptId);

    ScriptBinding best = null;
    for (var binding : bindings) {
      if (binding.matches(scriptId, scriptIdWithoutExt)) {
        if (best == null || binding.comparePriorityTo(best) > 0) {
          best = binding;
        }
      }
    }

    if (best == null) {
      return ResolvedPolicy.UNRESTRICTED;
    }

    var expandedPolicies = new ArrayList<PolicyDefinition>();
    var visited = new LinkedHashSet<String>();
    var visiting = new LinkedHashSet<String>();
    String[] resolutionError = {null};
    for (String policyName : best.policyNames()) {
      if (!expandPolicy(
          policyName,
          visiting,
          visited,
          expandedPolicies,
          err -> {
            if (resolutionError[0] == null) {
              resolutionError[0] = err;
            }
          })) {
        return new ResolvedPolicy(
            "java_access[" + best.rawPattern() + "] = " + best.rawSpec() + " (" + resolutionError[0] + ")",
            FAIL_CLOSED_RULES,
            /* audit= */ false,
            /* failedClosed= */ true);
      }
    }

    var builder = JavaAccessRules.builder();
    boolean effectiveAudit = false;
    for (PolicyDefinition def : expandedPolicies) {
      builder.parse(def.rules().stream());
      if (def.audit() != null) {
        effectiveAudit = def.audit();
      }
    }
    if (best.bindingAudit()) {
      effectiveAudit = true;
    }

    return new ResolvedPolicy(
        best.rawSpec(), builder.build(), effectiveAudit, /* failedClosed= */ false);
  }

  /**
   * Depth-first topological expansion of {@code policyName} and its {@code extends} ancestors.
   * Already-expanded policies in {@code visited} are skipped so shared diamond ancestors are
   * applied once before their descendants. Returns false on missing policy or cycle.
   */
  private boolean expandPolicy(
      String policyName,
      Set<String> visiting,
      Set<String> visited,
      List<PolicyDefinition> out,
      Consumer<String> errorReporter) {
    if (visited.contains(policyName)) {
      return true;
    }
    if (visiting.contains(policyName)) {
      var cycle = new ArrayList<String>();
      boolean inCycle = false;
      for (String name : visiting) {
        if (name.equals(policyName)) {
          inCycle = true;
        }
        if (inCycle) {
          cycle.add(name);
        }
      }
      cycle.add(policyName);
      errorReporter.accept(
          "Cyclic java_access_policy inheritance: " + String.join(" -> ", cycle));
      return false;
    }

    PolicyDefinition def = policies.get(policyName);
    if (def == null) {
      errorReporter.accept("unknown policy: " + policyName);
      return false;
    }

    visiting.add(policyName);
    for (String parentName : def.extendsPolicies()) {
      if (!expandPolicy(parentName, visiting, visited, out, errorReporter)) {
        visiting.remove(policyName);
        return false;
      }
    }
    visiting.remove(policyName);
    visited.add(policyName);
    out.add(def);
    return true;
  }

  /** Convenience helper resolving and instantiating a per-script {@link JavaAccessPolicy}. */
  public JavaAccessPolicy createPolicyForScript(
      Path scriptPath, String fallbackName, SystemMessageQueue systemMessageQueue) {
    String displayName = resolveScriptId(scriptPath, fallbackName);
    ResolvedPolicy resolved = resolve(scriptPath, fallbackName);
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

  String resolveScriptId(Path scriptPath, String fallbackName) {
    if (scriptPath != null) {
      Path canonicalScript = canonicalizeBestEffort(scriptPath);
      Path canonicalBase = canonicalizeBestEffort(absMinescriptDir);
      if (canonicalScript.startsWith(canonicalBase)) {
        return normalizePathPattern(canonicalBase.relativize(canonicalScript).toString());
      }
      return normalizePathPattern(canonicalScript.toString());
    }
    if (fallbackName != null && !fallbackName.isEmpty()) {
      return normalizePathPattern(fallbackName);
    }
    return "<stdin>";
  }

  private static Path canonicalizeBestEffort(Path path) {
    Path abs = path.toAbsolutePath().normalize();
    try {
      return abs.toRealPath();
    } catch (IOException e) {
      // Walk up to the nearest existing ancestor so parent symlinks (e.g. /var -> /private/var on
      // macOS) resolve consistently even if the target file does not exist on disk.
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

  private static String normalizePathPattern(String path) {
    String normalized = path.trim().replace('\\', '/');
    while (normalized.startsWith("./")) {
      normalized = normalized.substring(2);
    }
    return normalized;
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

  private static boolean hasExplicitExtension(String normalizedPattern) {
    int lastSlash = normalizedPattern.lastIndexOf('/');
    String lastSegment = lastSlash >= 0 ? normalizedPattern.substring(lastSlash + 1) : normalizedPattern;
    int lastDot = lastSegment.lastIndexOf('.');
    return lastDot > 0 && lastDot < lastSegment.length() - 1;
  }

  private static boolean isGlobPattern(String s) {
    return s.indexOf('*') >= 0
        || s.indexOf('?') >= 0
        || s.indexOf('{') >= 0
        || s.indexOf('[') >= 0;
  }

  private static int countLiteralPrefixSegments(String normalizedPattern) {
    String[] segments = normalizedPattern.split("/");
    int count = 0;
    for (String seg : segments) {
      if (seg.isEmpty()) {
        continue;
      }
      if (isGlobPattern(seg)) {
        break;
      }
      count++;
    }
    return count;
  }

  private static Pattern compileGlobPattern(String glob) {
    var regex = new StringBuilder(glob.length() * 2 + 4);
    regex.append('^');
    int inBraceGroup = 0;
    for (int i = 0; i < glob.length(); ++i) {
      char c = glob.charAt(i);
      switch (c) {
        case '*' -> {
          if (i + 1 < glob.length() && glob.charAt(i + 1) == '*') {
            if (i + 2 < glob.length() && glob.charAt(i + 2) == '/') {
              regex.append("(?:.*/)?");
              i += 2;
            } else {
              regex.append(".*");
              i += 1;
            }
          } else {
            regex.append("[^/]*");
          }
        }
        case '?' -> regex.append("[^/]");
        case '{' -> {
          inBraceGroup++;
          regex.append("(?:");
        }
        case '}' -> {
          if (inBraceGroup > 0) {
            inBraceGroup--;
            regex.append(')');
          } else {
            regex.append("\\}");
          }
        }
        case ',' -> {
          if (inBraceGroup > 0) {
            regex.append('|');
          } else {
            regex.append(',');
          }
        }
        case '[' -> {
          int close = glob.indexOf(']', i + 1);
          if (close > i + 1) {
            String body = glob.substring(i + 1, close);
            if (body.startsWith("!")) {
              body = "^" + body.substring(1);
            }
            regex.append('[').append(body).append(']');
            i = close;
          } else {
            regex.append("\\[");
          }
        }
        case '\\', '.', '+', '(', ')', '^', '$', '|' -> regex.append('\\').append(c);
        default -> regex.append(c);
      }
    }
    regex.append('$');
    int flags = IS_CASE_INSENSITIVE_OS ? Pattern.CASE_INSENSITIVE : 0;
    return Pattern.compile(regex.toString(), flags);
  }

  private static boolean equalsPath(String a, String b) {
    return IS_CASE_INSENSITIVE_OS ? a.equalsIgnoreCase(b) : a.equals(b);
  }

  private static boolean containsWhitespace(String s) {
    for (int i = 0; i < s.length(); ++i) {
      if (Character.isWhitespace(s.charAt(i))) {
        return true;
      }
    }
    return false;
  }

  private static boolean isCaseInsensitiveOs() {
    String os = System.getProperty("os.name", "").toLowerCase(Locale.ROOT);
    return os.contains("win") || os.contains("mac");
  }
}
