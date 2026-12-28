// SPDX-FileCopyrightText: © 2022-2026 Greg Christiana <maxuser@minescript.net>
// SPDX-License-Identifier: GPL-3.0-only

package net.minescript.common;

import static org.junit.jupiter.api.Assertions.*;

import com.google.common.collect.ImmutableList;
import com.google.common.collect.ImmutableSet;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.pyjinn.interpreter.JavaAccessDeniedException;
import org.pyjinn.interpreter.JavaAccessDeniedHandler;
import org.pyjinn.interpreter.JavaAccessPolicy;
import org.pyjinn.interpreter.JavaAccessPolicy.AccessKind;
import org.pyjinn.interpreter.JavaAccessPolicy.AccessRequest;
import org.pyjinn.interpreter.Script;
import org.pyjinn.parser.PyjinnParser;

public class JavaAccessConfigTest {

  private static Script runPyjinn(JavaAccessPolicy policy, String code) throws Exception {
    Script script = Script.builder().filename("test.pyj").accessPolicy(policy).build();
    script.compile(PyjinnParser.parse("test.pyj", code), "test.pyj");
    script.exec();
    return script;
  }

  @Test
  public void configLoadsJsonPoliciesAndBindingsAndRejectsChatMutation(@TempDir Path tempDir)
      throws Exception {
    Path configFile = tempDir.resolve("config.txt");
    Files.writeString(
        configFile,
        """
        java_access_policy[default] = {
          "rules": [
            "deny all",
            "let_script_catch_denials false",
            "allow java.lang.Math"
          ]
        }

        java_access_policy[extra_list] = {
          "rules": [
            "allow java.util.ArrayList"
          ]
        }

        # Old syntax and quoted keys should be ignored/rejected.
        java_access_policy = {
          "name": "legacy_ignored",
          "rules": [
            "allow all"
          ]
        }
        java_access_policy["quoted_rejected"] = {
          "rules": [
            "allow all"
          ]
        }

        java_access[*] = default
        java_access[hud_overlay.pyj] = default, extra_list
        """);

    var config =
        new Config(tempDir.toString(), "config.txt", ImmutableList.of(), ImmutableSet.of());
    config.load();

    // Read-only inspection works per policy and per binding.
    assertEquals("default", config.getValue("java_access[*]"));
    assertEquals("default, extra_list", config.getValue("java_access[hud_overlay.pyj]"));
    assertTrue(config.getValue("java_access_policy[extra_list]").contains("java.util.ArrayList"));
    assertEquals("<null>", config.getValue("java_access_policy[nonexistent]"));
    assertFalse(config.javaAccessConfig().policies().containsKey("legacy_ignored"));
    assertFalse(config.javaAccessConfig().policies().containsKey("quoted_rejected"));
    assertFalse(config.javaAccessConfig().policies().containsKey("\"quoted_rejected\""));
    assertThrows(IllegalArgumentException.class, () -> config.getValue("java_access_policy"));

    // Runtime mutation via \config (Config.setValue) is rejected.
    var statuses = new ArrayList<Config.Status>();
    config.setValue("java_access_policy[hack]", "{\"rules\":[\"allow all\"]}", statuses::add);
    config.setValue("java_access_policy[default]", "{\"rules\":[\"allow all\"]}", statuses::add);
    config.setValue("java_access[*]", "hack", statuses::add);
    config.setValue("java_access[hud_overlay.pyj]", "hack", statuses::add);
    assertEquals(4, statuses.size());
    assertTrue(statuses.stream().noneMatch(Config.Status::success));

    // Original policies remain intact.
    assertEquals("default", config.getValue("java_access[*]"));
    var hudResolved =
        config.javaAccessConfig().resolve(tempDir.resolve("hud_overlay.pyj"), "hud_overlay.pyj");
    assertNotNull(hudResolved.rules());
    assertTrue(
        hudResolved
            .rules()
            .isAllowed(new AccessRequest(AccessKind.CLASS, "java.lang.Math", null, null)));
    assertTrue(
        hudResolved
            .rules()
            .isAllowed(new AccessRequest(AccessKind.CLASS, "java.util.ArrayList", null, null)));
    assertFalse(
        hudResolved
            .rules()
            .isAllowed(new AccessRequest(AccessKind.CLASS, "java.lang.Runtime", null, null)));
    assertEquals(
        JavaAccessDeniedHandler.Action.THROW_OUT_OF_SCRIPT, hudResolved.rules().onDeniedAction());
  }

  @Test
  public void specificityPrecedenceAndOptionalPyjExtension(@TempDir Path tempDir) {
    var accessConfig = new JavaAccessConfig(tempDir);
    accessConfig.addPolicy(
        "catchall", new JavaAccessConfig.PolicyConfig(null, List.of("deny all")));
    accessConfig.addPolicy(
        "dir_glob",
        new JavaAccessConfig.PolicyConfig(null, List.of("deny all", "allow java.lang.Math")));
    accessConfig.addPolicy(
        "deep_glob",
        new JavaAccessConfig.PolicyConfig(null, List.of("deny all", "allow java.util.List")));
    accessConfig.addPolicy(
        "exact1",
        new JavaAccessConfig.PolicyConfig(null, List.of("deny all", "allow java.lang.String")));
    accessConfig.addPolicy(
        "exact2",
        new JavaAccessConfig.PolicyConfig(null, List.of("deny all", "allow java.lang.Integer")));

    // Register exact BEFORE glob and catch-all to verify most-specific-wins beats file order.
    accessConfig.addBinding("sub/deep/foo", "exact1");
    accessConfig.addBinding("sub/deep/foo.pyj", "exact2"); // Tie on exact -> last-match-wins
    accessConfig.addBinding("sub/deep/*.pyj", "deep_glob");
    accessConfig.addBinding("sub/**", "dir_glob");
    accessConfig.addBinding("*", "catchall");

    // Exact match wins over glob and *, and later exact binding wins tie.
    var exactResolved =
        accessConfig.resolve(tempDir.resolve("sub/deep/foo.pyj"), "sub/deep/foo.pyj");
    assertEquals("exact2", exactResolved.policyLabel());

    // More-specific glob (sub/deep/*.pyj) wins over broader glob (sub/**).
    var deepGlobResolved =
        accessConfig.resolve(tempDir.resolve("sub/deep/bar.pyj"), "sub/deep/bar.pyj");
    assertEquals("deep_glob", deepGlobResolved.policyLabel());

    // Directory glob (sub/**) wins over catch-all (*).
    var dirGlobResolved = accessConfig.resolve(tempDir.resolve("sub/other.pyj"), "sub/other.pyj");
    assertEquals("dir_glob", dirGlobResolved.policyLabel());

    // Unmatched script falls back to catch-all (*).
    var fallbackResolved = accessConfig.resolve(tempDir.resolve("top.pyj"), "top.pyj");
    assertEquals("catchall", fallbackResolved.policyLabel());

    // Embedded / virtual scripts match without needing an on-disk path.
    accessConfig.addBinding("__eval__", "dir_glob");
    accessConfig.addBinding("__interpreter__", "deep_glob");
    accessConfig.addBinding("custom_embedded", "exact1");
    assertEquals("dir_glob", accessConfig.resolve(null, "__eval__.pyj").policyLabel());
    assertEquals("deep_glob", accessConfig.resolve(null, "__interpreter__.pyj").policyLabel());
    assertEquals("exact1", accessConfig.resolve(null, "custom_embedded.pyj").policyLabel());

    // Python parent script path for eval_pyjinn_script / import_pyjinn_script.
    accessConfig.addBinding("helpers/caller.py", "exact1");
    assertEquals(
        "exact1",
        accessConfig.resolve(tempDir.resolve("helpers/caller.py"), "<eval>").policyLabel());
  }

  @Test
  public void commaSeparatedCompositionUsesLastMatchWinsForDirectivesAndAudit(
      @TempDir Path tempDir) {
    var accessConfig = new JavaAccessConfig(tempDir);
    accessConfig.addPolicy(
        "base",
        new JavaAccessConfig.PolicyConfig(
            /* audit= */ true,
            List.of(
                "deny all",
                "let_script_catch_denials false",
                "allow java.lang.Math",
                "deny java.lang.Math::random")));
    accessConfig.addPolicy(
        "override",
        new JavaAccessConfig.PolicyConfig(
            /* audit= */ null, // inherits base audit=true
            List.of("let_script_catch_denials true", "allow java.lang.Math::random")));
    accessConfig.addPolicy(
        "enforce_off",
        new JavaAccessConfig.PolicyConfig(/* audit= */ false, List.of("allow java.util.List")));

    accessConfig.addBinding("a.pyj", "base, override");
    accessConfig.addBinding("b.pyj", "base, enforce_off");
    accessConfig.addBinding("c.pyj", "audit:base, enforce_off");

    var a = accessConfig.resolve(tempDir.resolve("a.pyj"), "a.pyj");
    assertTrue(a.audit());
    assertEquals(JavaAccessDeniedHandler.Action.THROW_INTO_SCRIPT, a.rules().onDeniedAction());
    assertTrue(
        a.rules()
            .isAllowed(
                new AccessRequest(AccessKind.METHOD, "java.lang.Math", "random", Math.class)));

    var b = accessConfig.resolve(tempDir.resolve("b.pyj"), "b.pyj");
    assertFalse(b.audit());

    // Binding-level audit: prefix forces audit mode on even when last policy had audit=false.
    var c = accessConfig.resolve(tempDir.resolve("c.pyj"), "c.pyj");
    assertTrue(c.audit());
  }

  @Test
  public void defaultWithoutBindingsAllowsAllAndUnknownPolicyFailsClosed(@TempDir Path tempDir) {
    var emptyConfig = new JavaAccessConfig(tempDir);
    var unrestricted = emptyConfig.resolve(tempDir.resolve("any.pyj"), "any.pyj");
    assertNull(unrestricted.rules());
    assertTrue(
        unrestricted
            .createPolicyForScript("any.pyj", null)
            .isAllowed(new AccessRequest(AccessKind.CLASS, "java.lang.Runtime", null, null)));

    var badConfig = new JavaAccessConfig(tempDir);
    badConfig.addBinding("untrusted.pyj", "missing_policy");
    var validationErrors = new ArrayList<String>();
    badConfig.validateBindings(validationErrors::add);
    assertEquals(1, validationErrors.size());

    var failedClosed = badConfig.resolve(tempDir.resolve("untrusted.pyj"), "untrusted.pyj");
    assertTrue(failedClosed.failedClosed());
    assertFalse(
        failedClosed
            .rules()
            .isAllowed(new AccessRequest(AccessKind.CLASS, "java.lang.Math", null, null)));
    assertEquals(
        JavaAccessDeniedHandler.Action.THROW_OUT_OF_SCRIPT, failedClosed.rules().onDeniedAction());
  }

  @Test
  public void auditingPolicyDeduplicatesPerScriptAndEmitsCopyPasteableRules(@TempDir Path tempDir)
      throws Exception {
    var accessConfig = new JavaAccessConfig(tempDir);
    accessConfig.addPolicy(
        "strict",
        new JavaAccessConfig.PolicyConfig(
            /* audit= */ false, List.of("deny all", "allow java.lang.Math::abs")));
    accessConfig.addBinding("audited.pyj", "audit:strict");

    var queue = new SystemMessageQueue();
    var policy1 =
        (JavaAccessConfig.AuditingJavaAccessPolicy)
            accessConfig.createPolicyForScript(
                tempDir.resolve("audited.pyj"), "audited.pyj", queue);

    // Run a script that repeatedly accesses denied classes/methods/constructors in a loop.
    Script script1 =
        runPyjinn(
            policy1,
            """
            Math = JavaClass('java.lang.Math')
            SB = JavaClass('java.lang.StringBuilder')
            total = 0
            for i in range(5):
              total += Math.abs(-i)
              total += Math.max(i, 1)
              sb = SB('x')
              total += sb.length()
            """);
    assertEquals(10 + 11 + 5, script1.get("total"));

    // Allowed Math::abs is not audited; repeated denied ops are deduplicated to one entry each.
    assertEquals(
        List.of(
            "allow java.lang.StringBuilder",
            "allow java.lang.Math::max",
            "allow java.lang.StringBuilder::new",
            "allow java.lang.StringBuilder::length"),
        policy1.recordedAllowRules());

    var messages = new ArrayList<String>();
    Message msg;
    while ((msg = queue.poll()) != null) {
      messages.add(msg.value());
    }
    assertEquals(4, messages.size());
    assertTrue(messages.stream().anyMatch(m -> m.contains("\\\"allow java.lang.Math::max\\\"")));
    assertTrue(
        messages.stream().anyMatch(m -> m.contains("\\\"allow java.lang.StringBuilder::new\\\"")));

    // A second script execution gets fresh per-script deduplication state.
    var policy2 =
        (JavaAccessConfig.AuditingJavaAccessPolicy)
            accessConfig.createPolicyForScript(
                tempDir.resolve("audited.pyj"), "audited.pyj", new SystemMessageQueue());
    runPyjinn(policy2, "x = JavaClass('java.lang.Math').max(2, 5)");
    assertEquals(List.of("allow java.lang.Math::max"), policy2.recordedAllowRules());
  }

  @Test
  public void onDeniedBehaviorAndExceptionReportingAndExecuteSeparation(@TempDir Path tempDir)
      throws Exception {
    var accessConfig = new JavaAccessConfig(tempDir);
    accessConfig.addPolicy(
        "hard_deny",
        new JavaAccessConfig.PolicyConfig(
            false, List.of("deny all", "let_script_catch_denials false")));
    accessConfig.addPolicy(
        "soft_deny",
        new JavaAccessConfig.PolicyConfig(
            false, List.of("deny all", "let_script_catch_denials true")));
    accessConfig.addBinding("hard.pyj", "hard_deny");
    accessConfig.addBinding("soft.pyj", "soft_deny");

    // let_script_catch_denials false bypasses try/except.
    var hardPolicy =
        accessConfig.createPolicyForScript(tempDir.resolve("hard.pyj"), "hard.pyj", null);
    var deniedEx =
        assertThrows(
            JavaAccessDeniedException.class,
            () ->
                runPyjinn(
                    hardPolicy,
                    """
                    try:
                      JavaClass('java.lang.Runtime')
                    except Exception:
                      pass
                    """));
    assertTrue(ScriptExceptionHandler.containsJavaAccessDenied(deniedEx));

    var queue = new SystemMessageQueue();
    ScriptExceptionHandler.reportException(queue, deniedEx);
    String formatted = queue.poll().value();
    assertTrue(formatted.contains("To allow in config.txt: \\\"allow java.lang.Runtime\\\""));

    // let_script_catch_denials true is catchable inside the script.
    var softPolicy =
        accessConfig.createPolicyForScript(tempDir.resolve("soft.pyj"), "soft.pyj", null);
    Script softCaught =
        runPyjinn(
            softPolicy,
            """
            caught = False
            try:
              JavaClass('java.lang.Runtime')
            except Exception:
              caught = True
            """);
    assertEquals(true, softCaught.get("caught"));

    // Uncaught let_script_catch_denials true is still recognized by containsJavaAccessDenied.
    var uncaughtEx =
        assertThrows(
            Exception.class, () -> runPyjinn(softPolicy, "JavaClass('java.lang.Runtime')"));
    assertTrue(ScriptExceptionHandler.containsJavaAccessDenied(uncaughtEx));

    // Minescript.call() has been removed so policies control each Minescript::<method> directly.
    assertTrue(
        java.util.Arrays.stream(Minescript.class.getMethods())
            .noneMatch(m -> m.getName().equals("call")),
        "Minescript.call() should not be exposed");

    // Minescript::execute can be denied independently while allowing other Minescript methods.
    accessConfig.addPolicy(
        "no_exec",
        new JavaAccessConfig.PolicyConfig(
            false,
            List.of(
                "deny all",
                "let_script_catch_denials false",
                "allow net.minescript.common.Minescript::log",
                "deny net.minescript.common.Minescript::execute")));
    accessConfig.addBinding("no_exec.pyj", "no_exec");
    var noExecPolicy =
        accessConfig.createPolicyForScript(tempDir.resolve("no_exec.pyj"), "no_exec.pyj", null);
    assertDoesNotThrow(
        () ->
            runPyjinn(
                noExecPolicy,
                """
                M = JavaClass('net.minescript.common.Minescript')
                M.log('allowed log call')
                """));
    assertThrows(
        JavaAccessDeniedException.class,
        () ->
            runPyjinn(
                noExecPolicy,
                """
                M = JavaClass('net.minescript.common.Minescript')
                M.execute('\\\\help')
                """));
  }

  @Test
  public void extendsSupportsSingleStringListDiamondAndOrderIndependence(@TempDir Path tempDir)
      throws Exception {
    Path configFile = tempDir.resolve("config.txt");
    Files.writeString(
        configFile,
        """
        # Child defined before its parents (order-independent) with array extends (diamond).
        java_access_policy[diamond] = {
          "extends": ["allow_random", "extra_list"],
          "rules": [
            "allow java.lang.String"
          ]
        }

        # Single-string extends.
        java_access_policy[allow_random] = {
          "extends": "base",
          "rules": [
            "let_script_catch_denials true",
            "allow java.lang.Math::random"
          ]
        }

        java_access_policy[extra_list] = {
          "extends": "base",
          "audit": false,
          "rules": [
            "allow java.util.ArrayList"
          ]
        }

        java_access_policy[base] = {
          "audit": true,
          "rules": [
            "deny all",
            "let_script_catch_denials false",
            "allow java.lang.Math",
            "deny java.lang.Math::random"
          ]
        }

        # Invalid extends JSON types are rejected on load.
        java_access_policy[bad_type] = {
          "extends": 123,
          "rules": []
        }
        java_access_policy[bad_elem] = {
          "extends": ["base", 456],
          "rules": []
        }

        java_access[single.pyj] = allow_random
        java_access[diamond.pyj] = diamond
        java_access[overlap.pyj] = base, allow_random
        """);

    var config =
        new Config(tempDir.toString(), "config.txt", ImmutableList.of(), ImmutableSet.of());
    config.load();

    assertFalse(config.javaAccessConfig().policies().containsKey("bad_type"));
    assertFalse(config.javaAccessConfig().policies().containsKey("bad_elem"));

    // Single-string extends inherits base audit=true and rules, overrides let_script_catch_denials
    // and Math::random.
    var single = config.javaAccessConfig().resolve(tempDir.resolve("single.pyj"), "single.pyj");
    assertFalse(single.failedClosed());
    assertTrue(single.audit());
    assertEquals(JavaAccessDeniedHandler.Action.THROW_INTO_SCRIPT, single.rules().onDeniedAction());
    assertTrue(
        single
            .rules()
            .isAllowed(new AccessRequest(AccessKind.METHOD, "java.lang.Math", "abs", Math.class)));
    assertTrue(
        single
            .rules()
            .isAllowed(
                new AccessRequest(AccessKind.METHOD, "java.lang.Math", "random", Math.class)));

    // Diamond: base is applied once before allow_random and extra_list, so extra_list's shared
    // ancestor 'base' does NOT clobber allow_random's 'allow java.lang.Math::random'.
    var diamond = config.javaAccessConfig().resolve(tempDir.resolve("diamond.pyj"), "diamond.pyj");
    assertFalse(diamond.failedClosed());
    assertFalse(diamond.audit()); // extra_list set audit=false after allow_random inherited true
    assertTrue(
        diamond
            .rules()
            .isAllowed(
                new AccessRequest(AccessKind.METHOD, "java.lang.Math", "random", Math.class)));
    assertTrue(
        diamond
            .rules()
            .isAllowed(new AccessRequest(AccessKind.CLASS, "java.util.ArrayList", null, null)));
    assertTrue(
        diamond
            .rules()
            .isAllowed(new AccessRequest(AccessKind.CLASS, "java.lang.String", null, null)));
    assertFalse(
        diamond
            .rules()
            .isAllowed(new AccessRequest(AccessKind.CLASS, "java.lang.Runtime", null, null)));

    // Overlapping comma-separated binding (base, allow_random) does not re-apply base after
    // allow_random.
    var overlap = config.javaAccessConfig().resolve(tempDir.resolve("overlap.pyj"), "overlap.pyj");
    assertTrue(
        overlap
            .rules()
            .isAllowed(
                new AccessRequest(AccessKind.METHOD, "java.lang.Math", "random", Math.class)));
  }

  @Test
  public void extendsDetectsCyclesAndMissingParentsAndFailsClosed(@TempDir Path tempDir) {
    var accessConfig = new JavaAccessConfig(tempDir);
    accessConfig.addPolicy(
        "cycle_a", new JavaAccessConfig.PolicyConfig(List.of("cycle_b"), false, List.of()));
    accessConfig.addPolicy(
        "cycle_b", new JavaAccessConfig.PolicyConfig(List.of("cycle_a"), false, List.of()));
    accessConfig.addPolicy(
        "self_cycle", new JavaAccessConfig.PolicyConfig(List.of("self_cycle"), false, List.of()));
    accessConfig.addPolicy(
        "dangling", new JavaAccessConfig.PolicyConfig(List.of("missing_parent"), false, List.of()));

    accessConfig.addBinding("c.pyj", "cycle_a");
    accessConfig.addBinding("s.pyj", "self_cycle");
    accessConfig.addBinding("d.pyj", "dangling");

    var errors = new ArrayList<String>();
    accessConfig.validateBindings(errors::add);
    assertTrue(errors.stream().anyMatch(e -> e.contains("Cyclic") && e.contains("cycle_a")));
    assertTrue(errors.stream().anyMatch(e -> e.contains("Cyclic") && e.contains("self_cycle")));
    assertTrue(errors.stream().anyMatch(e -> e.contains("missing_parent")));

    for (String name : List.of("c.pyj", "s.pyj", "d.pyj")) {
      var resolved = accessConfig.resolve(tempDir.resolve(name), name);
      assertTrue(resolved.failedClosed(), "Expected fail-closed for " + name);
      assertFalse(
          resolved
              .rules()
              .isAllowed(new AccessRequest(AccessKind.CLASS, "java.lang.Math", null, null)));
      assertEquals(
          JavaAccessDeniedHandler.Action.THROW_OUT_OF_SCRIPT, resolved.rules().onDeniedAction());

      var queue = new SystemMessageQueue();
      accessConfig.createPolicyForScript(tempDir.resolve(name), name, queue);
      Message errorMsg = queue.poll();
      assertNotNull(
          errorMsg, "Expected fail-closed error message in SystemMessageQueue for " + name);
      assertTrue(errorMsg.value().contains("failed closed"));
      assertTrue(errorMsg.value().contains("\"color\":\"red\""));
    }
  }

  @Test
  public void configRecordsLoadErrorsAndReportsReloadStatus(@TempDir Path tempDir)
      throws Exception {
    Path configFile = tempDir.resolve("config.txt");
    Files.writeString(
        configFile,
        """
        ticks_per_cycle = not_an_int
        java_access_policy[default] = {
          "rules": [
            "allow all",
            "deny java.lang.System::exit""
          ]
        }
        java_access[*] = default
        """);

    var config =
        new Config(tempDir.toString(), "config.txt", ImmutableList.of(), ImmutableSet.of());
    assertTrue(config.load());
    assertEquals(3, config.loadErrors().size());
    assertTrue(
        config.loadErrors().stream()
            .anyMatch(e -> e.contains("Unable to parse ticks_per_cycle as integer")));
    assertTrue(
        config.loadErrors().stream()
            .anyMatch(e -> e.contains("Failed to configure java_access_policy[default]")));
    assertTrue(
        config.loadErrors().stream()
            .anyMatch(e -> e.contains("references unknown java_access_policy: \"default\"")));

    // Subsequent load without modifying config.txt is skipped and preserves recorded errors.
    assertFalse(config.load());
    assertEquals(3, config.loadErrors().size());

    // Fixing config.txt and advancing mtime triggers reload and clears errors.
    Files.writeString(
        configFile,
        """
        ticks_per_cycle = 1
        java_access_policy[default] = {
          "rules": [
            "allow all",
            "deny java.lang.System::exit"
          ]
        }
        java_access[*] = default
        """);
    Files.setLastModifiedTime(
        configFile, java.nio.file.attribute.FileTime.fromMillis(System.currentTimeMillis() + 2000));
    assertTrue(config.load());
    assertTrue(config.loadErrors().isEmpty());
  }
}
