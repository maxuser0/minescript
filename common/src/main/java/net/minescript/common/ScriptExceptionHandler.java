// SPDX-FileCopyrightText: © 2022-2027 Greg Christiana <maxuser@minescript.net>
// SPDX-License-Identifier: GPL-3.0-only

package net.minescript.common;

import java.lang.reflect.InvocationTargetException;
import java.math.BigDecimal;
import java.math.RoundingMode;
import java.time.Duration;
import org.apache.logging.log4j.LogManager;
import org.apache.logging.log4j.Logger;
import org.pyjinn.interpreter.InstructionLimitExceededException;
import org.pyjinn.interpreter.JavaAccessDeniedException;
import org.pyjinn.interpreter.JavaAccessPolicy;
import org.pyjinn.interpreter.PyjException;
import org.pyjinn.interpreter.Script;
import org.pyjinn.interpreter.TimeLimitExceededException;

class ScriptExceptionHandler {
  private static final Logger LOGGER = LogManager.getLogger();

  public static void reportException(SystemMessageQueue systemMessageQueue, Throwable e) {
    systemMessageQueue.logUserError(prettyPrintScriptException(e, /* toplevelException= */ true));
    LOGGER.error("Script exception:", e);
  }

  public static void reportException(SystemMessageQueue systemMessageQueue, Job job, Throwable e) {
    var jobSummary = job.jobSummary();
    systemMessageQueue.logUserError(
        "Script exception in job %s:\n %s"
            .formatted(jobSummary, prettyPrintScriptException(e, /* toplevelException= */ true)));
    LOGGER.error("Script exception in job %s:".formatted(jobSummary), e);
  }

  /**
   * Formats a {@link JavaAccessPolicy.AccessRequest} as a copy-pasteable {@code allow ...} rule
   * string suitable for a {@code java_access_policy} JSON block in {@code config.txt}.
   */
  public static String formatAllowRule(JavaAccessPolicy.AccessRequest request) {
    return "allow " + formatAccessTarget(request);
  }

  private static String formatAccessTarget(JavaAccessPolicy.AccessRequest request) {
    return switch (request.kind()) {
      case CONSTRUCTOR -> request.prettyClassName() + "::new";
      case METHOD, FIELD -> request.prettyClassName() + "::" + request.memberName();
      case CLASS, PROXY -> request.prettyClassName();
    };
  }

  /**
   * Reports a deduplicated audit-mode access denial to the user chat and {@code latest.log} with a
   * ready-to-copy {@code "allow ..."} rule for {@code config.txt}.
   */
  public static void reportJavaAccessAudit(
      SystemMessageQueue systemMessageQueue,
      String scriptName,
      String policyLabel,
      JavaAccessPolicy.AccessRequest request,
      String allowRule) {
    String message =
        "[java_access audit] %s (%s): would deny %s %s — to allow in config.txt: \"%s\""
            .formatted(
                scriptName, policyLabel, request.kind(), formatAccessTarget(request), allowRule);
    if (systemMessageQueue != null) {
      systemMessageQueue.logUserInfo("{}", message);
    } else {
      LOGGER.warn("{}", message);
    }
  }

  /**
   * Reports a deduplicated audit-mode event access denial to the user chat and {@code latest.log}
   * with a ready-to-copy event rule for {@code config.txt}.
   */
  public static void reportEventAccessAudit(
      SystemMessageQueue systemMessageQueue,
      String scriptName,
      String policyLabel,
      String eventName) {
    String message =
        "[event_access audit] %s (%s): would deny event '%s' — to allow in config.txt: \"%s\""
            .formatted(scriptName, policyLabel, eventName, eventName);
    if (systemMessageQueue != null) {
      systemMessageQueue.logUserInfo("{}", message);
    } else {
      LOGGER.warn("{}", message);
    }
  }

  /**
   * Reports a new peak audit-mode instruction limit exceedance to the user chat and {@code
   * latest.log} with a ready-to-copy {@code max_pyjinn_global_instructions} or {@code
   * max_pyjinn_instructions_per_cycle} setting for {@code config.txt}.
   */
  public static void reportInstructionLimitAudit(
      SystemMessageQueue systemMessageQueue,
      String scriptName,
      String policyLabel,
      boolean isGlobal,
      long instructionsExecuted,
      long instructionLimit) {
    String fieldName =
        isGlobal ? "max_pyjinn_global_instructions" : "max_pyjinn_instructions_per_cycle";
    String scope = isGlobal ? "global execution ran" : "cycle executed";
    String message =
        ("[%s audit] %s (%s): %s %d instructions (limit %d) — to allow in config.txt: \"%s\": %d")
            .formatted(
                fieldName,
                scriptName,
                policyLabel,
                scope,
                instructionsExecuted,
                instructionLimit,
                fieldName,
                instructionsExecuted);
    if (systemMessageQueue != null) {
      systemMessageQueue.logUserInfo("{}", message);
    } else {
      LOGGER.warn("{}", message);
    }
  }

  /**
   * Reports a new peak audit-mode wall-time limit exceedance to the user chat and {@code
   * latest.log} with a ready-to-copy {@code max_pyjinn_global_milliseconds} or {@code
   * max_pyjinn_milliseconds_per_cycle} setting for {@code config.txt}.
   */
  public static void reportTimeLimitAudit(
      SystemMessageQueue systemMessageQueue,
      String scriptName,
      String policyLabel,
      boolean isGlobal,
      Duration elapsedTime,
      Duration timeLimit) {
    String fieldName =
        isGlobal ? "max_pyjinn_global_milliseconds" : "max_pyjinn_milliseconds_per_cycle";
    String scope = isGlobal ? "global execution took" : "cycle took";
    String elapsedMs = formatElapsedMilliseconds(elapsedTime);
    String limitMs = formatConfiguredMilliseconds(timeLimit);
    String message =
        ("[%s audit] %s (%s): %s %s ms (limit %s ms) — to allow in config.txt: \"%s\": %s")
            .formatted(
                fieldName,
                scriptName,
                policyLabel,
                scope,
                elapsedMs,
                limitMs,
                fieldName,
                elapsedMs);
    if (systemMessageQueue != null) {
      systemMessageQueue.logUserInfo("{}", message);
    } else {
      LOGGER.warn("{}", message);
    }
  }

  private static String formatElapsedMilliseconds(Duration duration) {
    long nanos = Math.max(0L, duration.toNanos());
    if (nanos == 0L) {
      return "0";
    }
    return BigDecimal.valueOf(nanos, 6)
        .setScale(3, RoundingMode.CEILING)
        .stripTrailingZeros()
        .toPlainString();
  }

  private static String formatConfiguredMilliseconds(Duration duration) {
    long nanos = Math.max(0L, duration.toNanos());
    if (nanos == 0L) {
      return "0";
    }
    return BigDecimal.valueOf(nanos, 6).stripTrailingZeros().toPlainString();
  }

  /** Returns true if {@code t} is or wraps a {@link JavaAccessDeniedException}. */
  static boolean containsJavaAccessDenied(Throwable t) {
    return findJavaAccessDenied(t) != null;
  }

  /** Unwraps and returns the first {@link JavaAccessDeniedException} in {@code t}, or null. */
  static JavaAccessDeniedException findJavaAccessDenied(Throwable t) {
    return findCause(t, JavaAccessDeniedException.class);
  }

  /** Returns true if {@code t} is or wraps an {@link InstructionLimitExceededException}. */
  static boolean containsInstructionLimitExceeded(Throwable t) {
    return findInstructionLimitExceeded(t) != null;
  }

  /**
   * Unwraps and returns the first {@link InstructionLimitExceededException} in {@code t}, or null.
   */
  static InstructionLimitExceededException findInstructionLimitExceeded(Throwable t) {
    return findCause(t, InstructionLimitExceededException.class);
  }

  /** Returns true if {@code t} is or wraps a {@link TimeLimitExceededException}. */
  static boolean containsTimeLimitExceeded(Throwable t) {
    return findTimeLimitExceeded(t) != null;
  }

  /** Unwraps and returns the first {@link TimeLimitExceededException} in {@code t}, or null. */
  static TimeLimitExceededException findTimeLimitExceeded(Throwable t) {
    return findCause(t, TimeLimitExceededException.class);
  }

  private static <T extends Throwable> T findCause(Throwable t, Class<T> targetType) {
    Throwable current = t;
    while (current != null) {
      if (targetType.isInstance(current)) {
        return targetType.cast(current);
      }
      final Throwable next;
      if (current instanceof PyjException pe && pe.thrown instanceof Throwable thrown) {
        next = thrown;
      } else if (current instanceof InvocationTargetException ite) {
        next = ite.getTargetException();
      } else {
        next = current.getCause();
      }
      if (next == current) {
        break;
      }
      current = next;
    }
    return null;
  }

  private static String prettyPrintScriptException(Throwable e, boolean toplevelException) {
    var out = new StringBuilder();
    if (toplevelException) {
      out.append("Traceback (most recent call last):\n");
    }
    var frames = e.getStackTrace();
    for (int i = frames.length - 1; i >= 0; --i) {
      var frame = frames[i];
      var filename = frame.getFileName();
      if (filename == null) {
        continue;
      }
      if (filename.toLowerCase().endsWith(".py") || filename.toLowerCase().endsWith(".pyj")) {
        out.append("  File \"%s\", line %d\n".formatted(filename, frame.getLineNumber()));
      }
    }

    Throwable cause = e.getCause();
    if (cause == null && e instanceof PyjException pe && pe.thrown instanceof Throwable thrown) {
      cause = thrown;
    }
    if (cause == null) {
      // Print the exception message for only the root cause.
      if (e instanceof Script.InterpreterException interpreterException) {
        out.append(interpreterException.getShortMessage());
      } else if (e instanceof JavaAccessDeniedException denied) {
        out.append(denied.toString());
        out.append(
            "\n  To allow in config.txt: \"%s\"".formatted(formatAllowRule(denied.request())));
      } else {
        out.append(e.toString());
      }
      out.append("\n");
    } else {
      out.append(prettyPrintScriptException(cause, /* toplevelException= */ false));
    }
    return out.toString();
  }
}
