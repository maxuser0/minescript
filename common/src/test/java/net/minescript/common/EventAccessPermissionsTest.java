// SPDX-FileCopyrightText: © 2022-2027 Greg Christiana <maxuser@minescript.net>
// SPDX-License-Identifier: GPL-3.0-only

package net.minescript.common;

import static org.junit.jupiter.api.Assertions.*;

import com.google.common.collect.ImmutableList;
import com.google.common.collect.ImmutableSet;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicReference;
import net.minescript.common.mappings.NameMappings;
import net.minescript.common.mappings.NoNameMappings;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.pyjinn.interpreter.JavaAccessPolicy;

public class EventAccessPermissionsTest {
  private static final NameMappings IDENTITY_MAPPINGS = new NoNameMappings();

  private static Config loadConfig(Path tempDir, String configContent) throws Exception {
    Path pyjDir = tempDir.resolve("system").resolve("pyj");
    Files.createDirectories(pyjDir);
    Files.writeString(pyjDir.resolve("minescript.py"), "pass\n");
    Files.writeString(tempDir.resolve("config.txt"), configContent);

    var config =
        new Config(tempDir.toString(), "config.txt", ImmutableList.of(), ImmutableSet.of());
    config.load();
    config.scriptConfig().setPyjinnImportPath(List.of(FilePattern.of(tempDir)));
    return config;
  }

  @Test
  public void defaultsToAllowAllWhenUnconfiguredOrOmitted(@TempDir Path tempDir) throws Exception {
    var config =
        loadConfig(
            tempDir,
            """
            permissions[*] = {
              "max_pyjinn_instructions_per_cycle": 50000
            }
            """);
    assertTrue(config.loadErrors().isEmpty());

    var policy =
        config
            .permissionsConfig()
            .createEventAccessPolicyForScript(tempDir.resolve("any.pyj"), "any.pyj", null);
    assertFalse(policy.failedClosed());
    assertFalse(policy.audit());
    for (String eventName : Minescript.STATIC_EVENT_NAMES) {
      assertTrue(policy.isAllowed(eventName), "Expected default allow for " + eventName);
    }
    assertTrue(policy.isAllowed("render"));
    assertTrue(policy.isAllowed("render_before_sky"));
    assertTrue(policy.isAllowed("render_after_main"));
  }

  @Test
  public void evaluatesAllowlistDenylistEmptyArrayAndRenderWildcards(@TempDir Path tempDir)
      throws Exception {
    var config =
        loadConfig(
            tempDir,
            """
            permissions[all.pyj] = { "event_access": ["*"] }
            permissions[minus_all.pyj] = { "event_access": ["-*"] }
            permissions[empty.pyj] = { "event_access": [] }
            permissions[allowlist.pyj] = { "event_access": ["tick", "chat", "render"] }
            permissions[denylist_explicit.pyj] = {
              "event_access": ["*", "-serverbound_packet", "-clientbound_packet"]
            }
            permissions[denylist_implicit.pyj] = {
              "event_access": ["-serverbound_packet", "-clientbound_packet"]
            }
            permissions[render_only_main.pyj] = {
              "event_access": ["*", "-render_*", "render"]
            }
            permissions[render_after_only.pyj] = {
              "event_access": ["render_*", "-render_before_*"]
            }
            permissions[clear_then_tick.pyj] = { "event_access": ["-*", "tick"] }
            permissions[cancel_out.pyj] = { "event_access": ["tick", "-tick"] }
            permissions[exact_render.pyj] = {
              "event_access": ["render_before_sky", "render_after_clouds"]
            }
            """);
    assertTrue(config.loadErrors().isEmpty(), () -> "Errors: " + config.loadErrors());

    var perms = config.permissionsConfig();

    assertTrue(perms.createEventAccessPolicyForScript(tempDir.resolve("all.pyj"), "all.pyj", null)
        .isAllowed("serverbound_packet"));

    for (String name : List.of("minus_all.pyj", "empty.pyj")) {
      var p = perms.createEventAccessPolicyForScript(tempDir.resolve(name), name, null);
      assertFalse(p.isAllowed("tick"), "Expected deny tick for " + name);
      assertFalse(p.isAllowed("render"), "Expected deny render for " + name);
      assertFalse(p.isAllowed("render_after_main"), "Expected deny render_after_main for " + name);
    }

    var allowlist =
        perms.createEventAccessPolicyForScript(
            tempDir.resolve("allowlist.pyj"), "allowlist.pyj", null);
    assertTrue(allowlist.isAllowed("tick"));
    assertTrue(allowlist.isAllowed("chat"));
    assertTrue(allowlist.isAllowed("render"));
    assertTrue(allowlist.isAllowed("render_after_main"));
    assertFalse(allowlist.isAllowed("render_before_main"));
    assertFalse(allowlist.isAllowed("key"));

    for (String name : List.of("denylist_explicit.pyj", "denylist_implicit.pyj")) {
      var p = perms.createEventAccessPolicyForScript(tempDir.resolve(name), name, null);
      assertTrue(p.isAllowed("tick"));
      assertTrue(p.isAllowed("render_after_main"));
      assertFalse(p.isAllowed("serverbound_packet"));
      assertFalse(p.isAllowed("clientbound_packet"));
    }

    var renderOnlyMain =
        perms.createEventAccessPolicyForScript(
            tempDir.resolve("render_only_main.pyj"), "render_only_main.pyj", null);
    assertTrue(renderOnlyMain.isAllowed("tick"));
    assertTrue(renderOnlyMain.isAllowed("render"));
    assertTrue(renderOnlyMain.isAllowed("render_after_main"));
    assertFalse(renderOnlyMain.isAllowed("render_before_main"));
    assertFalse(renderOnlyMain.isAllowed("render_after_clouds"));

    var renderAfterOnly =
        perms.createEventAccessPolicyForScript(
            tempDir.resolve("render_after_only.pyj"), "render_after_only.pyj", null);
    assertFalse(renderAfterOnly.isAllowed("tick"));
    assertFalse(renderAfterOnly.isAllowed("render_before_main"));
    assertTrue(renderAfterOnly.isAllowed("render"));
    assertTrue(renderAfterOnly.isAllowed("render_after_weather"));

    var clearThenTick =
        perms.createEventAccessPolicyForScript(
            tempDir.resolve("clear_then_tick.pyj"), "clear_then_tick.pyj", null);
    assertTrue(clearThenTick.isAllowed("tick"));
    assertFalse(clearThenTick.isAllowed("chat"));

    var cancelOut =
        perms.createEventAccessPolicyForScript(
            tempDir.resolve("cancel_out.pyj"), "cancel_out.pyj", null);
    assertFalse(cancelOut.isAllowed("tick"));

    var exactRender =
        perms.createEventAccessPolicyForScript(
            tempDir.resolve("exact_render.pyj"), "exact_render.pyj", null);
    assertTrue(exactRender.isAllowed("render_before_sky"));
    assertTrue(exactRender.isAllowed("render_after_clouds"));
    assertFalse(exactRender.isAllowed("render_after_main"));
  }

  @Test
  public void perFieldFallbackAndMultiLevelEventInherit(@TempDir Path tempDir) throws Exception {
    var config =
        loadConfig(
            tempDir,
            """
            permissions[**] = {
              "audit": true,
              "event_access": ["*", "-serverbound_packet", "-clientbound_packet"],
              "max_pyjinn_instructions_per_cycle": 50000
            }

            permissions[tools/**] = {
              "event_access": ["inherit", "-render_*", "render"]
            }

            permissions[tools/net/*] = {
              "audit": false,
              "event_access": ["inherit", "serverbound_packet"]
            }

            permissions[tools/net/sniffer.pyj] = {
              "event_access": ["inherit", "clientbound_packet"]
            }

            permissions[tools/net/limit_only.pyj] = {
              "max_pyjinn_instructions_per_cycle": 200000
            }

            permissions[untrusted/**] = {
              "audit": false,
              "event_access": ["tick", "chat"]
            }
            """);
    assertTrue(config.loadErrors().isEmpty(), () -> "Errors: " + config.loadErrors());

    var perms = config.permissionsConfig();

    // tools/net/sniffer.pyj chains ** -> tools/** -> tools/net/* -> tools/net/sniffer.pyj.
    var sniffer =
        perms.createEventAccessPolicyForScript(
            tempDir.resolve("tools/net/sniffer.pyj"), "tools/net/sniffer.pyj", null);
    assertFalse(sniffer.audit()); // inherited from tools/net/*
    assertTrue(sniffer.isAllowed("tick"));
    assertTrue(sniffer.isAllowed("serverbound_packet"));
    assertTrue(sniffer.isAllowed("clientbound_packet"));
    assertTrue(sniffer.isAllowed("render"));
    assertFalse(sniffer.isAllowed("render_before_sky"));

    // tools/net/limit_only.pyj omits event_access -> inherits tools/net/* -> tools/** -> **.
    var limitOnly =
        perms.createEventAccessPolicyForScript(
            tempDir.resolve("tools/net/limit_only.pyj"), "tools/net/limit_only.pyj", null);
    assertTrue(limitOnly.isAllowed("serverbound_packet"));
    assertFalse(limitOnly.isAllowed("clientbound_packet"));
    assertFalse(limitOnly.isAllowed("render_before_sky"));
    assertEquals(
        200000L,
        config.maxPyjinnInstructionsPerCycle(
            tempDir.resolve("tools/net/limit_only.pyj"), "tools/net/limit_only.pyj"));

    // untrusted/a.pyj omits "inherit" -> clean slate.
    var untrusted =
        perms.createEventAccessPolicyForScript(
            tempDir.resolve("untrusted/a.pyj"), "untrusted/a.pyj", null);
    assertFalse(untrusted.audit());
    assertTrue(untrusted.isAllowed("tick"));
    assertTrue(untrusted.isAllowed("chat"));
    assertFalse(untrusted.isAllowed("key"));
  }

  @Test
  public void rejectsInvalidEventAccessSyntaxAndMissingInheritAncestors(@TempDir Path tempDir)
      throws Exception {
    var config =
        loadConfig(
            tempDir,
            """
            # Non-array string is rejected (must be a JSON array of strings):
            permissions[string_not_array.pyj] = {
              "event_access": "tick, chat"
            }

            # Unknown event name:
            permissions[bad_event.pyj] = {
              "event_access": ["tick", "bogus_event"]
            }

            # Misplaced "inherit" (must be first):
            permissions[bad_inherit_pos.pyj] = {
              "event_access": ["tick", "inherit"]
            }

            # Unsupported "none" and "+" prefix are rejected:
            permissions[bad_none.pyj] = { "event_access": ["none"] }
            permissions[bad_plus_event.pyj] = { "event_access": ["+tick"] }
            permissions[bad_plus_star.pyj] = { "event_access": ["+*"] }
            permissions[bad_render.pyj] = { "event_access": ["render_after_foo*bar"] }

            # Root cannot inherit event_access:
            permissions[*] = {
              "audit": true,
              "event_access": ["inherit", "-chat"]
            }
            """);

    assertEquals(8, config.loadErrors().size(), () -> "Errors: " + config.loadErrors());

    var perms = config.permissionsConfig();
    var queue = new SystemMessageQueue();
    for (String bad :
        List.of(
            "string_not_array.pyj",
            "bad_event.pyj",
            "bad_inherit_pos.pyj",
            "bad_none.pyj",
            "bad_plus_event.pyj",
            "bad_plus_star.pyj",
            "bad_render.pyj",
            "any.pyj")) {
      var policy = perms.createEventAccessPolicyForScript(tempDir.resolve(bad), bad, queue);
      assertTrue(policy.failedClosed(), "Expected fail-closed for " + bad);
      assertFalse(policy.audit(), "Fail-closed must never downgrade to audit for " + bad);
      assertFalse(policy.isAllowed("tick"));
      assertThrows(EventAccessDeniedException.class, () -> policy.checkAllowed("tick"));
    }

    // Non-root entry inheriting when no enclosing entry defines event_access fails closed.
    var orphanConfig =
        loadConfig(
            tempDir,
            """
            permissions[**] = {
              "max_pyjinn_instructions_per_cycle": 50000
            }
            permissions[orphan.pyj] = {
              "event_access": ["inherit", "-chat"]
            }
            """);
    assertEquals(1, orphanConfig.loadErrors().size(), () -> "Errors: " + orphanConfig.loadErrors());
    assertTrue(
        orphanConfig
            .permissionsConfig()
            .resolveEventAccess(tempDir.resolve("orphan.pyj"), "orphan.pyj")
            .failedClosed());
  }

  @Test
  public void auditModeDeduplicatesEventAccessDenialsWithoutBlocking(@TempDir Path tempDir)
      throws Exception {
    var config =
        loadConfig(
            tempDir,
            """
            permissions[audited.pyj] = {
              "audit": true,
              "event_access": ["tick"]
            }
            """);
    assertTrue(config.loadErrors().isEmpty());

    var queue = new SystemMessageQueue();
    var policy1 =
        config
            .permissionsConfig()
            .createEventAccessPolicyForScript(
                tempDir.resolve("audited.pyj"), "audited.pyj", queue);
    assertTrue(policy1.audit());

    // Allowed event is not audited; repeated denied events are allowed in audit mode and reported
    // once per unique canonical event name.
    assertDoesNotThrow(() -> policy1.checkAllowed("tick"));
    assertDoesNotThrow(() -> policy1.checkAllowed("chat"));
    assertDoesNotThrow(() -> policy1.checkAllowed("chat"));
    assertDoesNotThrow(() -> policy1.checkAllowed("render"));
    assertDoesNotThrow(() -> policy1.checkAllowed("render_after_main"));

    assertEquals(List.of("chat", "render_after_main"), policy1.recordedDeniedEvents());

    var messages = new ArrayList<String>();
    Message msg;
    while ((msg = queue.poll()) != null) {
      messages.add(msg.value());
    }
    assertEquals(2, messages.size());
    assertTrue(messages.get(0).contains("[event_access audit]"));
    assertTrue(messages.get(0).contains("chat"));
    assertTrue(messages.get(1).contains("render_after_main"));

    // Fresh script invocation gets fresh deduplication state.
    var policy2 =
        config
            .permissionsConfig()
            .createEventAccessPolicyForScript(
                tempDir.resolve("audited.pyj"), "audited.pyj", new SystemMessageQueue());
    assertDoesNotThrow(() -> policy2.checkAllowed("chat"));
    assertEquals(List.of("chat"), policy2.recordedDeniedEvents());
  }

  @Test
  public void enforcesEventAccessForPyjinnScriptsAndEmbeddedLoad(@TempDir Path tempDir)
      throws Exception {
    var config =
        loadConfig(
            tempDir,
            """
            permissions[restricted.pyj] = {
              "event_access": ["tick", "render"]
            }
            permissions[__eval__] = {
              "event_access": ["key"]
            }
            permissions[audited_pyj.pyj] = {
              "audit": true,
              "event_access": ["tick"]
            }
            """);
    assertTrue(config.loadErrors().isEmpty(), () -> "Errors: " + config.loadErrors());

    var systemMessageQueue = new SystemMessageQueue();

    String scriptCode =
        """
        tick_id = add_event_listener("tick", lambda e: None)
        render_id = add_event_listener("render", lambda e: None)
        chat_error = ""
        sky_error = ""
        try:
          add_event_listener("chat", lambda e: None)
        except Exception as e:
          chat_error = str(e)
        try:
          add_event_listener("render_before_sky", lambda e: None)
        except Exception as e:
          sky_error = str(e)
        remove_event_listener(tick_id)
        remove_event_listener(render_id)
        """;

    var boundCommand =
        new ScriptConfig.BoundCommand(
            tempDir.resolve("restricted.pyj"),
            new String[] {"restricted.pyj"},
            ScriptRedirect.Pair.DEFAULTS);
    var exitCode = new AtomicInteger(-1);
    var job =
        PyjinnScript.createJob(
            /* jobId= */ 501,
            Optional.empty(),
            boundCommand,
            scriptCode,
            config,
            systemMessageQueue,
            IDENTITY_MAPPINGS,
            /* autoExit= */ true,
            () -> {});
    job.script().atExit(exitCode::set);
    try {
      job.start();
      assertEquals(0, exitCode.get());
      String chatError = (String) job.script().get("chat_error");
      String skyError = (String) job.script().get("sky_error");
      assertTrue(chatError.contains("Event access denied"), () -> "Got: " + chatError);
      assertTrue(chatError.contains("chat"), () -> "Got: " + chatError);
      assertTrue(skyError.contains("Event access denied"), () -> "Got: " + skyError);
      assertTrue(skyError.contains("render_before_sky"), () -> "Got: " + skyError);
      assertFalse(
          Minescript.eventDispatchers.containsKey("render_before_sky"),
          "Denied render event must not create a dispatcher entry");
    } finally {
      job.requestKill();
    }

    // Uncaught EventAccessDeniedException fails a Pyjinn job with exit code 1.
    var uncaughtExit = new AtomicInteger(-1);
    var uncaughtJob =
        PyjinnScript.createJob(
            /* jobId= */ 502,
            Optional.empty(),
            boundCommand,
            "add_event_listener('serverbound_packet', lambda e: None)\n",
            config,
            systemMessageQueue,
            IDENTITY_MAPPINGS,
            /* autoExit= */ true,
            () -> {});
    uncaughtJob.script().atExit(uncaughtExit::set);
    try {
      uncaughtJob.start();
      assertEquals(1, uncaughtExit.get());
    } finally {
      uncaughtJob.requestKill();
    }

    // Audit mode permits denied event registration in Pyjinn and logs an audit message.
    var auditQueue = new SystemMessageQueue();
    var auditExit = new AtomicInteger(-1);
    var auditJob =
        PyjinnScript.createJob(
            /* jobId= */ 503,
            Optional.empty(),
            new ScriptConfig.BoundCommand(
                tempDir.resolve("audited_pyj.pyj"),
                new String[] {"audited_pyj.pyj"},
                ScriptRedirect.Pair.DEFAULTS),
            """
            lid = add_event_listener("chat", lambda e: None)
            remove_event_listener(lid)
            """,
            config,
            auditQueue,
            IDENTITY_MAPPINGS,
            /* autoExit= */ true,
            () -> {});
    auditJob.script().atExit(auditExit::set);
    try {
      auditJob.start();
      assertEquals(0, auditExit.get());
      Message auditMsg = auditQueue.poll();
      assertNotNull(auditMsg);
      assertTrue(auditMsg.value().contains("[event_access audit]"));
      assertTrue(auditMsg.value().contains("chat"));
    } finally {
      auditJob.requestKill();
    }

    // Embedded script via Minescript.loadPyjinnScript resolves permissions[__eval__] even when
    // sharing script.vars["job"] with another launcher PyjinnJob.
    Config prevConfig = Minescript.config;
    var prevMappingsLoader = Minescript.mappingsLoader;
    try {
      Minescript.config = config;
      Minescript.mappingsLoader =
          new net.minescript.common.mappings.MappingsLoader("test", "test", false) {
            @Override
            public NameMappings get() {
              return IDENTITY_MAPPINGS;
            }
          };
      var evalScript =
          Minescript.loadPyjinnScript(
              List.of("__eval__.pyj"),
              """
              lid = add_event_listener("key", lambda e: None)
              remove_event_listener(lid)
              add_event_listener("tick", lambda e: None)
              """);
      evalScript.vars.__setitem__("job", job);
      EventAccessDeniedException thrown =
          assertThrows(EventAccessDeniedException.class, evalScript::exec);
      assertEquals("tick", thrown.eventName());
      assertEquals("__eval__.pyj", thrown.scriptName());
    } finally {
      Minescript.config = prevConfig;
      Minescript.mappingsLoader = prevMappingsLoader;
    }
  }

  @Test
  public void enforcesEventAccessForPythonSubprocessJobsAndChildPyjinn(@TempDir Path tempDir)
      throws Exception {
    var config =
        loadConfig(
            tempDir,
            """
            permissions[*] = {
              "event_access": ["*", "-serverbound_packet", "-clientbound_packet"]
            }
            permissions[restricted.py] = {
              "event_access": ["chat", "tick"]
            }
            """);
    assertTrue(config.loadErrors().isEmpty(), () -> "Errors: " + config.loadErrors());

    Config prevConfig = Minescript.config;
    Minescript.config = config;
    try {
      var raisedException = new AtomicReference<Exception>();
      var responseValue = new AtomicReference<ScriptValue>();
      Task recordingTask =
          new Task() {
            @Override
            public int run(ScriptConfig.BoundCommand command, JobControl jobControl) {
              return 0;
            }

            @Override
            public boolean sendResponse(
                long functionCallId, ScriptValue scriptValue, boolean finalReply) {
              responseValue.set(scriptValue);
              return true;
            }

            @Override
            public boolean sendException(long functionCallId, Exception exception) {
              raisedException.set(exception);
              return true;
            }
          };

      Path scriptPath = tempDir.resolve("restricted.py");
      var eventPolicy =
          config
              .permissionsConfig()
              .createEventAccessPolicyForScript(
                  scriptPath, "restricted.py", new SystemMessageQueue());
      var job =
          new Job.SubprocessJob(
              /* jobId= */ 601,
              Optional.empty(),
              new ScriptConfig.BoundCommand(
                  scriptPath, new String[] {"restricted.py"}, ScriptRedirect.Pair.DEFAULTS),
              recordingTask,
              config,
              new SystemMessageQueue(),
              Minescript::processScriptFunction,
              JavaAccessPolicy.allowAll(),
              eventPolicy,
              () -> {});

      try {
        // Allowed event ("chat") succeeds and registers listener.
        Minescript.processScriptFunction(
            job, "register_event_listener", 10L, List.of("chat", Map.of()));
        assertNull(raisedException.get());
        assertNotNull(responseValue.get());
        var chatOpId = new JobOperationId(601, 10L);
        var chatListener = Minescript.eventDispatchers.get("chat").get(chatOpId);
        assertNotNull(chatListener);
        chatListener.cancel();

        // Denied static event ("key") raises EventAccessDeniedException and does not register.
        raisedException.set(null);
        responseValue.set(null);
        Minescript.processScriptFunction(
            job, "register_event_listener", 11L, List.of("key", Map.of()));
        assertInstanceOf(EventAccessDeniedException.class, raisedException.get());
        var denied = (EventAccessDeniedException) raisedException.get();
        assertEquals("key", denied.eventName());
        assertEquals("restricted.py", denied.scriptName());
        assertNull(Minescript.eventDispatchers.get("key").get(new JobOperationId(601, 11L)));

        // Denied render event raises EventAccessDeniedException without polluting eventDispatchers.
        raisedException.set(null);
        Minescript.processScriptFunction(
            job, "register_event_listener", 12L, List.of("render_after_denied_py_test", Map.of()));
        assertInstanceOf(EventAccessDeniedException.class, raisedException.get());
        assertFalse(Minescript.eventDispatchers.containsKey("render_after_denied_py_test"));

        // Unknown event still raises IllegalArgumentException (not EventAccessDeniedException).
        raisedException.set(null);
        Minescript.processScriptFunction(
            job, "register_event_listener", 13L, List.of("nonexistent_event", Map.of()));
        assertInstanceOf(IllegalArgumentException.class, raisedException.get());

        // Child Pyjinn job inheriting the parent Python job's EventAccessPolicy enforces the same
        // restrictions (allows "tick", denies "key").
        var childCommand =
            new ScriptConfig.BoundCommand(
                scriptPath, new String[] {"<eval>"}, ScriptRedirect.Pair.DEFAULTS);
        var childExit = new AtomicInteger(-1);
        var childJob =
            PyjinnScript.createJob(
                /* jobId= */ 602,
                Optional.of(job.jobId()),
                childCommand,
                """
                lid = add_event_listener("tick", lambda e: None)
                remove_event_listener(lid)
                add_event_listener("key", lambda e: None)
                """,
                config,
                new SystemMessageQueue(),
                IDENTITY_MAPPINGS,
                job.javaAccessPolicy(),
                job.eventAccessPolicy(),
                /* autoExit= */ false,
                () -> {});
        childJob.script().atExit(childExit::set);
        try {
          childJob.start();
          assertEquals(1, childExit.get());
        } finally {
          childJob.requestKill();
        }
      } finally {
        job.close();
      }
    } finally {
      Minescript.config = prevConfig;
    }
  }
}
