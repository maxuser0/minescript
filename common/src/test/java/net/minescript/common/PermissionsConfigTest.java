// SPDX-FileCopyrightText: © 2022-2027 Greg Christiana <maxuser@minescript.net>
// SPDX-License-Identifier: GPL-3.0-only

package net.minescript.common;

import static org.junit.jupiter.api.Assertions.*;

import com.google.common.collect.ImmutableList;
import com.google.common.collect.ImmutableSet;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Duration;
import java.util.ArrayList;
import java.util.LinkedHashMap;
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

public class PermissionsConfigTest {

  private static Script runPyjinn(JavaAccessPolicy policy, String code) throws Exception {
    Script script = Script.builder().filename("test.pyj").accessPolicy(policy).build();
    script.compile(PyjinnParser.parse("test.pyj", code), "test.pyj");
    script.exec();
    return script;
  }

  private static Config loadConfig(Path tempDir, String content) throws Exception {
    Files.writeString(tempDir.resolve("config.txt"), content);
    var config =
        new Config(tempDir.toString(), "config.txt", ImmutableList.of(), ImmutableSet.of());
    config.load();
    return config;
  }

  @Test
  public void defaultsToUnrestrictedWhenUnconfigured(@TempDir Path tempDir) throws Exception {
    var config = loadConfig(tempDir, "");
    assertTrue(config.loadErrors().isEmpty());
    assertEquals("<null>", config.getValue("permissions[*]"));
    assertEquals("<null>", config.getValue("permissions[**]"));
    assertThrows(IllegalArgumentException.class, () -> config.getValue("permissions"));
    assertFalse(config.getConfigVariables().contains("config permissions["));
    assertFalse(config.getConfigVariables().contains("config max_pyjinn_instructions_per_cycle["));

    var resolved =
        config.permissionsConfig().resolveJavaAccess(tempDir.resolve("any.pyj"), "any.pyj");
    assertNull(resolved.rules());
    assertFalse(resolved.failedClosed());
    assertTrue(
        resolved
            .createPolicyForScript("any.pyj", null)
            .isAllowed(new AccessRequest(AccessKind.CLASS, "java.lang.Runtime", null, null)));
    assertEquals(-1L, config.maxPyjinnInstructionsPerCycle(tempDir.resolve("any.pyj"), "any.pyj"));
  }

  @Test
  public void configLoadsPermissionsSupportsInspectionRejectsChatMutationAndLegacyVars(
      @TempDir Path tempDir) throws Exception {
    var config =
        loadConfig(
            tempDir,
            """
            permissions[*] = {
              "java_access": [
                "deny all",
                "let_script_catch_denials false",
                "allow java.lang.Math"
              ],
              "max_pyjinn_instructions_per_cycle": 50000
            }

            permissions[hud_overlay.pyj] = {
              "java_access": [
                "inherit",
                "allow java.util.ArrayList"
              ],
              "max_pyjinn_instructions_per_cycle": 200000
            }
            """);

    assertTrue(config.loadErrors().isEmpty(), () -> "Unexpected errors: " + config.loadErrors());

    // Read-only inspection works for both [*] and [**] alias.
    assertTrue(config.getValue("permissions[*]").contains("java.lang.Math"));
    assertEquals(config.getValue("permissions[*]"), config.getValue("permissions[**]"));
    assertTrue(config.getValue("permissions[hud_overlay.pyj]").contains("java.util.ArrayList"));
    assertEquals("<null>", config.getValue("permissions[nonexistent.pyj]"));

    var entries = new LinkedHashMap<String, String>();
    config.forEachValue(entries::put);
    assertTrue(entries.containsKey("permissions[*]"));
    assertTrue(entries.containsKey("permissions[hud_overlay.pyj]"));

    // Legacy vars are no longer recognized.
    assertThrows(IllegalArgumentException.class, () -> config.getValue("java_access[*]"));
    assertThrows(IllegalArgumentException.class, () -> config.getValue("java_access_policy[default]"));
    assertThrows(
        IllegalArgumentException.class,
        () -> config.getValue("max_pyjinn_instructions_per_cycle[*]"));

    // Runtime mutation via \config (Config.setValue) is rejected.
    var statuses = new ArrayList<Config.Status>();
    config.setValue("permissions[*]", "{\"java_access\":[\"allow all\"]}", statuses::add);
    config.setValue(
        "permissions[hud_overlay.pyj]",
        "{\"max_pyjinn_instructions_per_cycle\":-1}",
        statuses::add);
    assertEquals(2, statuses.size());
    assertTrue(statuses.stream().noneMatch(Config.Status::success));

    // Original permissions remain intact.
    var hud =
        config
            .permissionsConfig()
            .resolveJavaAccess(tempDir.resolve("hud_overlay.pyj"), "hud_overlay.pyj");
    assertFalse(hud.failedClosed());
    assertTrue(
        hud.rules().isAllowed(new AccessRequest(AccessKind.CLASS, "java.lang.Math", null, null)));
    assertTrue(
        hud.rules()
            .isAllowed(new AccessRequest(AccessKind.CLASS, "java.util.ArrayList", null, null)));
    assertFalse(
        hud.rules()
            .isAllowed(new AccessRequest(AccessKind.CLASS, "java.lang.Runtime", null, null)));
    assertEquals(
        JavaAccessDeniedHandler.Action.THROW_OUT_OF_SCRIPT, hud.rules().onDeniedAction());
    assertEquals(
        200000L,
        config.maxPyjinnInstructionsPerCycle(
            tempDir.resolve("hud_overlay.pyj"), "hud_overlay.pyj"));
  }

  @Test
  public void orderIndependentSpecificityAndRootOnlyWildcard(@TempDir Path tempDir)
      throws Exception {
    // Declare in forward order vs reverse order — resolved results must be identical.
    String forward =
        """
        python = "/usr/bin/python3"

        permissions[sub/deep/foo.pyj] = {
          "max_pyjinn_instructions_per_cycle": 10
        }
        permissions[sub/deep/foo] = {
          "max_pyjinn_instructions_per_cycle": 20
        }
        permissions[sub/deep/*] = {
          "max_pyjinn_instructions_per_cycle": 30
        }
        permissions[sub/deep/**] = {
          "max_pyjinn_instructions_per_cycle": 40
        }
        permissions[sub/**] = {
          "max_pyjinn_instructions_per_cycle": 50
        }
        permissions[./*] = {
          "max_pyjinn_instructions_per_cycle": 60
        }
        permissions[**] = {
          "max_pyjinn_instructions_per_cycle": 70
        }
        """;

    String reversed =
        """
        python = "/usr/bin/python3"

        permissions[*] = {
          "max_pyjinn_instructions_per_cycle": 70
        }
        permissions[.\\*] = {
          "max_pyjinn_instructions_per_cycle": 60
        }
        permissions[sub/**] = {
          "max_pyjinn_instructions_per_cycle": 50
        }
        permissions[sub/deep/**] = {
          "max_pyjinn_instructions_per_cycle": 40
        }
        permissions[sub/deep/*] = {
          "max_pyjinn_instructions_per_cycle": 30
        }
        permissions[sub/deep/foo] = {
          "max_pyjinn_instructions_per_cycle": 20
        }
        permissions[sub/deep/foo.pyj] = {
          "max_pyjinn_instructions_per_cycle": 10
        }
        """;

    for (String content : List.of(forward, reversed)) {
      var config = loadConfig(tempDir, content);
      assertTrue(config.loadErrors().isEmpty(), () -> "Errors: " + config.loadErrors());

      // Exact with extension beats extensionless exact.
      assertEquals(
          10L,
          config.maxPyjinnInstructionsPerCycle(
              tempDir.resolve("sub/deep/foo.pyj"), "sub/deep/foo.pyj"));
      // Extensionless exact matches .py.
      assertEquals(
          20L,
          config.maxPyjinnInstructionsPerCycle(
              tempDir.resolve("sub/deep/foo.py"), "sub/deep/foo.py"));
      // Direct enclosing dir (*) beats transitive enclosing dir (**).
      assertEquals(
          30L,
          config.maxPyjinnInstructionsPerCycle(
              tempDir.resolve("sub/deep/other.pyj"), "sub/deep/other.pyj"));
      // Deeper nested child does NOT match sub/deep/*, falls back to sub/deep/**.
      assertEquals(
          40L,
          config.maxPyjinnInstructionsPerCycle(
              tempDir.resolve("sub/deep/nested/x.pyj"), "sub/deep/nested/x.pyj"));
      // Sibling subdir under sub/ falls back to sub/**.
      assertEquals(
          50L,
          config.maxPyjinnInstructionsPerCycle(
              tempDir.resolve("sub/other.pyj"), "sub/other.pyj"));
      // Direct child of root dir matches [./*] (and [.\*]).
      assertEquals(
          60L,
          config.maxPyjinnInstructionsPerCycle(tempDir.resolve("top.pyj"), "top.pyj"));
      // Subdir without its own rule does NOT match [./*]; falls back to [**] / [*].
      assertEquals(
          70L,
          config.maxPyjinnInstructionsPerCycle(
              tempDir.resolve("unrelated/script.pyj"), "unrelated/script.pyj"));
      // Virtual script (__eval__.pyj) does NOT match [./*]; falls back to [**] / [*].
      assertEquals(70L, config.maxPyjinnInstructionsPerCycle(null, "__eval__.pyj"));

      // getValue normalizes [./*] and [.\*] to the same canonical entry.
      assertEquals(config.getValue("permissions[./*]"), config.getValue("permissions[.\\*]"));
    }
  }

  @Test
  public void perFieldFallbackAndMultiLevelInherit(@TempDir Path tempDir) throws Exception {
    var config =
        loadConfig(
            tempDir,
            """
            permissions[**] = {
              "audit": true,
              "java_access": [
                "deny all",
                "let_script_catch_denials false",
                "allow java.lang.Math"
              ],
              "max_pyjinn_instructions_per_cycle": 50000
            }

            permissions[tools/**] = {
              "java_access": [
                "inherit",
                "allow java.util.List"
              ],
              "max_pyjinn_instructions_per_cycle": 150000
            }

            permissions[tools/net/*] = {
              "audit": false
            }

            permissions[tools/net/app.pyj] = {
              "java_access": [
                "inherit",
                "allow java.lang.String"
              ]
            }

            permissions[untrusted/**] = {
              "audit": false,
              "java_access": [
                "deny all"
              ]
            }
            """);
    assertTrue(config.loadErrors().isEmpty(), () -> "Errors: " + config.loadErrors());

    var perms = config.permissionsConfig();

    // tools/net/app.pyj:
    // - java_access inherits tools/net/app.pyj -> tools/** -> ** (skips tools/net/* which omits it)
    // - audit comes from tools/net/* (false)
    // - max_pyjinn_instructions_per_cycle falls back to tools/** (150000)
    Path appPath = tempDir.resolve("tools/net/app.pyj");
    var appJava = perms.resolveJavaAccess(appPath, "tools/net/app.pyj");
    assertFalse(appJava.failedClosed());
    assertFalse(appJava.audit());
    assertTrue(
        appJava.rules().isAllowed(new AccessRequest(AccessKind.CLASS, "java.lang.Math", null, null)));
    assertTrue(
        appJava.rules().isAllowed(new AccessRequest(AccessKind.CLASS, "java.util.List", null, null)));
    assertTrue(
        appJava
            .rules()
            .isAllowed(new AccessRequest(AccessKind.CLASS, "java.lang.String", null, null)));
    assertFalse(
        appJava
            .rules()
            .isAllowed(new AccessRequest(AccessKind.CLASS, "java.lang.Runtime", null, null)));
    assertEquals(150000L, perms.resolveMaxPyjinnInstructionsPerCycle(appPath, "tools/net/app.pyj"));

    // tools/other.pyj inherits audit=true from **, java_access from tools/** -> **, limit 150000.
    Path otherPath = tempDir.resolve("tools/other.pyj");
    var otherJava = perms.resolveJavaAccess(otherPath, "tools/other.pyj");
    assertTrue(otherJava.audit());
    assertTrue(
        otherJava
            .rules()
            .isAllowed(new AccessRequest(AccessKind.CLASS, "java.util.List", null, null)));
    assertFalse(
        otherJava
            .rules()
            .isAllowed(new AccessRequest(AccessKind.CLASS, "java.lang.String", null, null)));

    // untrusted/x.pyj omits "inherit" -> clean slate (does NOT inherit Math from **),
    // while still inheriting max_pyjinn_instructions_per_cycle=50000 from **.
    Path untrustedPath = tempDir.resolve("untrusted/x.pyj");
    var untrustedJava = perms.resolveJavaAccess(untrustedPath, "untrusted/x.pyj");
    assertFalse(untrustedJava.audit());
    assertFalse(
        untrustedJava
            .rules()
            .isAllowed(new AccessRequest(AccessKind.CLASS, "java.lang.Math", null, null)));
    assertEquals(
        50000L, perms.resolveMaxPyjinnInstructionsPerCycle(untrustedPath, "untrusted/x.pyj"));
  }

  @Test
  public void rejectsInvalidGlobsDuplicatesBadFieldsAndMissingInheritAncestors(
      @TempDir Path tempDir) throws Exception {
    var config =
        loadConfig(
            tempDir,
            """
            # Invalid partial-component globs and bad patterns:
            permissions[foo/b*/*] = { "max_pyjinn_instructions_per_cycle": 100 }
            permissions[foo/*r/*] = { "max_pyjinn_instructions_per_cycle": 100 }
            permissions[foo/*.pyj] = { "max_pyjinn_instructions_per_cycle": 100 }
            permissions[*.py] = { "max_pyjinn_instructions_per_cycle": 100 }
            permissions[foo/*/bar] = { "max_pyjinn_instructions_per_cycle": 100 }
            permissions[foo/**/bar] = { "max_pyjinn_instructions_per_cycle": 100 }
            permissions[foo/?] = { "max_pyjinn_instructions_per_cycle": 100 }
            permissions[foo/{a,b}] = { "max_pyjinn_instructions_per_cycle": 100 }
            permissions["quoted"] = { "max_pyjinn_instructions_per_cycle": 100 }
            permissions[] = { "max_pyjinn_instructions_per_cycle": 100 }
            permissions = { "max_pyjinn_instructions_per_cycle": 100 }

            # Duplicate canonical key (* and ** are aliases):
            permissions[*] = { "java_access": ["allow all"] }
            permissions[**] = { "java_access": ["deny all"] }

            # Duplicate ./foo/* and foo/*:
            permissions[dup/*] = { "max_pyjinn_instructions_per_cycle": 100 }
            permissions[./dup/*] = { "max_pyjinn_instructions_per_cycle": 200 }

            # Misplaced "inherit" (not first element):
            permissions[bad_inherit_pos.pyj] = {
              "java_access": ["allow java.lang.Math", "inherit"]
            }

            # Unknown JSON field:
            permissions[unknown_field.pyj] = {
              "java_acess": ["deny all"]
            }

            # Invalid instruction limit:
            permissions[bad_limit.pyj] = {
              "max_pyjinn_instructions_per_cycle": -2
            }
            """);

    // Every malformed / duplicate line above produces a load error.
    assertEquals(16, config.loadErrors().size(), () -> "Errors: " + config.loadErrors());

    var perms = config.permissionsConfig();

    // Duplicate [*]/[**] fails closed across java_access and instructions.
    var rootFailed = perms.resolveJavaAccess(tempDir.resolve("any.pyj"), "any.pyj");
    assertTrue(rootFailed.failedClosed());
    assertFalse(rootFailed.audit());
    assertFalse(
        rootFailed
            .rules()
            .isAllowed(new AccessRequest(AccessKind.CLASS, "java.lang.Math", null, null)));
    assertEquals(
        JavaAccessDeniedHandler.Action.THROW_OUT_OF_SCRIPT, rootFailed.rules().onDeniedAction());
    assertEquals(0L, perms.resolveMaxPyjinnInstructionsPerCycle(tempDir.resolve("any.pyj"), "any"));

    // Duplicate dup/* fails closed.
    assertTrue(perms.resolveJavaAccess(tempDir.resolve("dup/a.pyj"), "dup/a.pyj").failedClosed());
    assertEquals(
        0L, perms.resolveMaxPyjinnInstructionsPerCycle(tempDir.resolve("dup/a.pyj"), "dup/a.pyj"));

    // Misplaced inherit, unknown field, and bad limit all fail closed.
    for (String bad : List.of("bad_inherit_pos.pyj", "unknown_field.pyj", "bad_limit.pyj")) {
      var res = perms.resolveJavaAccess(tempDir.resolve(bad), bad);
      assertTrue(res.failedClosed(), "Expected fail-closed for " + bad);
      assertEquals(0L, perms.resolveMaxPyjinnInstructionsPerCycle(tempDir.resolve(bad), bad));

      var queue = new SystemMessageQueue();
      perms.createJavaAccessPolicyForScript(tempDir.resolve(bad), bad, queue);
      Message errorMsg = queue.poll();
      assertNotNull(errorMsg, "Expected fail-closed error message for " + bad);
      assertTrue(errorMsg.value().contains("failed closed"));
      assertTrue(errorMsg.value().contains("\"color\":\"red\""));
    }
  }

  @Test
  public void inheritWithoutEnclosingDefinitionIsLoadErrorAndFailsClosed(@TempDir Path tempDir)
      throws Exception {
    var config =
        loadConfig(
            tempDir,
            """
            # Root [*] cannot inherit from anything:
            permissions[*] = {
              "java_access": ["inherit", "allow java.lang.Math"]
            }

            # Child inheriting when parent has no java_access (or parent failed closed):
            permissions[sub/*] = {
              "java_access": ["inherit", "allow java.util.List"]
            }
            """);

    assertEquals(2, config.loadErrors().size(), () -> "Errors: " + config.loadErrors());
    assertTrue(
        config.loadErrors().stream()
            .anyMatch(e -> e.contains("permissions[*]") && e.contains("no enclosing")));

    assertTrue(
        config
            .permissionsConfig()
            .resolveJavaAccess(tempDir.resolve("top.pyj"), "top.pyj")
            .failedClosed());
    assertTrue(
        config
            .permissionsConfig()
            .resolveJavaAccess(tempDir.resolve("sub/a.pyj"), "sub/a.pyj")
            .failedClosed());

    // Non-root entry inheriting when no enclosing entry defines java_access at all:
    var noRootConfig =
        loadConfig(
            tempDir,
            """
            permissions[**] = {
              "max_pyjinn_instructions_per_cycle": 50000
            }
            permissions[orphan.pyj] = {
              "java_access": ["inherit", "allow java.lang.Math"]
            }
            """);
    assertEquals(1, noRootConfig.loadErrors().size(), () -> "Errors: " + noRootConfig.loadErrors());
    assertTrue(
        noRootConfig
            .permissionsConfig()
            .resolveJavaAccess(tempDir.resolve("orphan.pyj"), "orphan.pyj")
            .failedClosed());
    // Unrelated script still resolves normally against permissions[**].
    assertFalse(
        noRootConfig
            .permissionsConfig()
            .resolveJavaAccess(tempDir.resolve("other.pyj"), "other.pyj")
            .failedClosed());
    assertEquals(
        50000L,
        noRootConfig.maxPyjinnInstructionsPerCycle(tempDir.resolve("other.pyj"), "other.pyj"));
  }

  @Test
  public void auditingPolicyDeduplicatesPerScriptAndEmitsCopyPasteableRules(@TempDir Path tempDir)
      throws Exception {
    var config =
        loadConfig(
            tempDir,
            """
            permissions[audited.pyj] = {
              "audit": true,
              "java_access": [
                "deny all",
                "allow java.lang.Math::abs"
              ]
            }
            """);
    assertTrue(config.loadErrors().isEmpty());

    var queue = new SystemMessageQueue();
    var policy1 =
        (PermissionsConfig.AuditingJavaAccessPolicy)
            config
                .permissionsConfig()
                .createJavaAccessPolicyForScript(
                    tempDir.resolve("audited.pyj"), "audited.pyj", queue);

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
        (PermissionsConfig.AuditingJavaAccessPolicy)
            config
                .permissionsConfig()
                .createJavaAccessPolicyForScript(
                    tempDir.resolve("audited.pyj"), "audited.pyj", new SystemMessageQueue());
    runPyjinn(policy2, "x = JavaClass('java.lang.Math').max(2, 5)");
    assertEquals(List.of("allow java.lang.Math::max"), policy2.recordedAllowRules());
  }

  @Test
  public void onDeniedBehaviorAndExceptionReportingAndExecuteSeparation(@TempDir Path tempDir)
      throws Exception {
    var config =
        loadConfig(
            tempDir,
            """
            permissions[hard.pyj] = {
              "java_access": ["deny all", "let_script_catch_denials false"]
            }
            permissions[soft.pyj] = {
              "java_access": ["deny all", "let_script_catch_denials true"]
            }
            permissions[no_exec.pyj] = {
              "java_access": [
                "deny all",
                "let_script_catch_denials false",
                "allow net.minescript.common.Minescript::log",
                "deny net.minescript.common.Minescript::execute"
              ]
            }
            """);
    assertTrue(config.loadErrors().isEmpty());

    var perms = config.permissionsConfig();

    // let_script_catch_denials false bypasses try/except.
    var hardPolicy =
        perms.createJavaAccessPolicyForScript(tempDir.resolve("hard.pyj"), "hard.pyj", null);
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
        perms.createJavaAccessPolicyForScript(tempDir.resolve("soft.pyj"), "soft.pyj", null);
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

    var uncaughtEx =
        assertThrows(
            Exception.class, () -> runPyjinn(softPolicy, "JavaClass('java.lang.Runtime')"));
    assertTrue(ScriptExceptionHandler.containsJavaAccessDenied(uncaughtEx));

    assertTrue(
        java.util.Arrays.stream(Minescript.class.getMethods())
            .noneMatch(m -> m.getName().equals("call")),
        "Minescript.call() should not be exposed");

    var noExecPolicy =
        perms.createJavaAccessPolicyForScript(tempDir.resolve("no_exec.pyj"), "no_exec.pyj", null);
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
  public void configRecordsLoadErrorsAndReloadClearsThem(@TempDir Path tempDir) throws Exception {
    Path configFile = tempDir.resolve("config.txt");
    Files.writeString(
        configFile,
        """
        ticks_per_cycle = not_an_int
        permissions[*] = {
          "java_access": [
            "allow all",
            "deny java.lang.System::exit""
          ]
        }
        """);

    var config =
        new Config(tempDir.toString(), "config.txt", ImmutableList.of(), ImmutableSet.of());
    assertTrue(config.load());
    assertEquals(2, config.loadErrors().size(), () -> "Errors: " + config.loadErrors());
    assertTrue(
        config.loadErrors().stream()
            .anyMatch(e -> e.contains("Unable to parse ticks_per_cycle as integer")));
    assertTrue(
        config.loadErrors().stream()
            .anyMatch(e -> e.contains("Failed to configure permissions[*]")));

    // Subsequent load without modifying config.txt is skipped and preserves recorded errors.
    assertFalse(config.load());
    assertEquals(2, config.loadErrors().size());

    // Fixing config.txt and advancing mtime triggers reload and clears errors.
    Files.writeString(
        configFile,
        """
        ticks_per_cycle = 1
        permissions[*] = {
          "java_access": [
            "allow all",
            "deny java.lang.System::exit"
          ]
        }
        """);
    Files.setLastModifiedTime(
        configFile, java.nio.file.attribute.FileTime.fromMillis(System.currentTimeMillis() + 2000));
    assertTrue(config.load());
    assertTrue(config.loadErrors().isEmpty());
  }

  @Test
  public void parsesAndResolvesPyjinnTimeLimitsWithPerFieldFallbackAndFailClosed(
      @TempDir Path tempDir) throws Exception {
    var config =
        loadConfig(
            tempDir,
            """
            permissions[**] = {
              "max_pyjinn_global_milliseconds": 500,
              "max_pyjinn_milliseconds_per_cycle": 12.5
            }
            permissions[sub/**] = {
              "max_pyjinn_milliseconds_per_cycle": 0.5
            }
            permissions[sub/unlimited_global.pyj] = {
              "max_pyjinn_global_milliseconds": null
            }
            permissions[sub/unlimited_all.pyj] = {
              "max_pyjinn_global_milliseconds": null,
              "max_pyjinn_milliseconds_per_cycle": null
            }
            permissions[sub/zero.pyj] = {
              "max_pyjinn_milliseconds_per_cycle": 0,
              "max_pyjinn_global_milliseconds": 0.0
            }
            permissions[sub/tiny.pyj] = {
              "max_pyjinn_milliseconds_per_cycle": 0.0000001,
              "max_pyjinn_global_milliseconds": 1.5e2
            }
            permissions[cycle_only/*] = {
              "max_pyjinn_milliseconds_per_cycle": 25
            }
            permissions[bad_neg.pyj] = {
              "max_pyjinn_milliseconds_per_cycle": -1
            }
            permissions[bad_neg_float.pyj] = {
              "max_pyjinn_global_milliseconds": -0.1
            }
            permissions[bad_str.pyj] = {
              "max_pyjinn_milliseconds_per_cycle": "10ms"
            }
            permissions[bad_bool.pyj] = {
              "max_pyjinn_global_milliseconds": true
            }
            permissions[bad_overflow.pyj] = {
              "max_pyjinn_global_milliseconds": 1e20
            }
            """);

    assertEquals(5, config.loadErrors().size(), () -> "Errors: " + config.loadErrors());

    var perms = config.permissionsConfig();

    // Top-level script inherits both from [**].
    assertEquals(
        Duration.ofNanos(12_500_000L),
        config.maxPyjinnTimePerCycle(tempDir.resolve("a.pyj"), "a.pyj"));
    assertEquals(
        Duration.ofMillis(500), config.maxPyjinnGlobalTime(tempDir.resolve("a.pyj"), "a.pyj"));

    // Per-field fallback: sub/a.pyj overrides per-cycle to 0.5ms and inherits global 500ms from **.
    assertEquals(
        Duration.ofNanos(500_000L),
        config.maxPyjinnTimePerCycle(tempDir.resolve("sub/a.pyj"), "sub/a.pyj"));
    assertEquals(
        Duration.ofMillis(500),
        config.maxPyjinnGlobalTime(tempDir.resolve("sub/a.pyj"), "sub/a.pyj"));

    // Explicit null overrides inherited global limit to unlimited while retaining cycle limit.
    assertEquals(
        Duration.ofNanos(500_000L),
        config.maxPyjinnTimePerCycle(
            tempDir.resolve("sub/unlimited_global.pyj"), "sub/unlimited_global.pyj"));
    assertNull(
        config.maxPyjinnGlobalTime(
            tempDir.resolve("sub/unlimited_global.pyj"), "sub/unlimited_global.pyj"));

    // Both explicitly null -> completely unlimited.
    assertNull(
        config.maxPyjinnTimePerCycle(
            tempDir.resolve("sub/unlimited_all.pyj"), "sub/unlimited_all.pyj"));
    assertNull(
        config.maxPyjinnGlobalTime(
            tempDir.resolve("sub/unlimited_all.pyj"), "sub/unlimited_all.pyj"));

    // Zero (int and float) maps to Duration.ZERO.
    assertEquals(
        Duration.ZERO,
        config.maxPyjinnTimePerCycle(tempDir.resolve("sub/zero.pyj"), "sub/zero.pyj"));
    assertEquals(
        Duration.ZERO, config.maxPyjinnGlobalTime(tempDir.resolve("sub/zero.pyj"), "sub/zero.pyj"));

    // Sub-nanosecond positive value clamps to 1ns (never silently becomes Duration.ZERO);
    // scientific notation parses cleanly.
    assertEquals(
        Duration.ofNanos(1),
        config.maxPyjinnTimePerCycle(tempDir.resolve("sub/tiny.pyj"), "sub/tiny.pyj"));
    assertEquals(
        Duration.ofMillis(150),
        config.maxPyjinnGlobalTime(tempDir.resolve("sub/tiny.pyj"), "sub/tiny.pyj"));

    // Invalid time limits fail closed to Duration.ZERO and report an error.
    for (String bad :
        List.of(
            "bad_neg.pyj",
            "bad_neg_float.pyj",
            "bad_str.pyj",
            "bad_bool.pyj",
            "bad_overflow.pyj")) {
      var resolved = perms.resolveTimeLimit(tempDir.resolve(bad), bad);
      assertTrue(resolved.failedClosed(), "Expected fail-closed for " + bad);
      assertFalse(resolved.audit());
      assertEquals(Duration.ZERO, resolved.maxTimePerCycle());
      assertEquals(Duration.ZERO, resolved.effectiveMaxGlobalTime());

      var queue = new SystemMessageQueue();
      perms.createTimeLimitPolicyForScript(tempDir.resolve(bad), bad, queue);
      Message errorMsg = queue.poll();
      assertNotNull(errorMsg, "Expected fail-closed error message for " + bad);
      assertTrue(errorMsg.value().contains("failed closed"));
    }

    // Separate config without global limit: global falls back to per-cycle, and null per-cycle
    // overrides both to unlimited.
    Path fbDir = Files.createDirectories(tempDir.resolve("fallback"));
    var cycleFallbackConfig =
        loadConfig(
            fbDir,
            """
            permissions[**] = {
              "max_pyjinn_milliseconds_per_cycle": 20
            }
            permissions[unbounded.pyj] = {
              "max_pyjinn_milliseconds_per_cycle": null
            }
            permissions[global_only.pyj] = {
              "max_pyjinn_milliseconds_per_cycle": null,
              "max_pyjinn_global_milliseconds": 75.25
            }
            """);
    assertTrue(cycleFallbackConfig.loadErrors().isEmpty());
    assertEquals(
        Duration.ofMillis(20),
        cycleFallbackConfig.maxPyjinnTimePerCycle(fbDir.resolve("a.pyj"), "a.pyj"));
    assertEquals(
        Duration.ofMillis(20),
        cycleFallbackConfig.maxPyjinnGlobalTime(fbDir.resolve("a.pyj"), "a.pyj"));
    assertNull(
        cycleFallbackConfig.maxPyjinnTimePerCycle(
            fbDir.resolve("unbounded.pyj"), "unbounded.pyj"));
    assertNull(
        cycleFallbackConfig.maxPyjinnGlobalTime(fbDir.resolve("unbounded.pyj"), "unbounded.pyj"));
    assertNull(
        cycleFallbackConfig.maxPyjinnTimePerCycle(
            fbDir.resolve("global_only.pyj"), "global_only.pyj"));
    assertEquals(
        Duration.ofNanos(75_250_000L),
        cycleFallbackConfig.maxPyjinnGlobalTime(
            fbDir.resolve("global_only.pyj"), "global_only.pyj"));
  }
}
