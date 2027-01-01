// SPDX-FileCopyrightText: © 2022-2026 Greg Christiana <maxuser@minescript.net>
// SPDX-License-Identifier: GPL-3.0-only

package net.minescript.common;

import static org.junit.jupiter.api.Assertions.*;

import com.google.common.collect.ImmutableList;
import com.google.common.collect.ImmutableSet;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

public class ConfigCommandTest {

  @Test
  public void supportsBracketedAndLegacyCommandSyntax(@TempDir Path tempDir) throws Exception {
    Path configFile = tempDir.resolve("config.txt");
    Files.writeString(
        configFile,
        """
        # New bracketed syntax (extension in brackets, omitted from JSON).
        command[.lua] = {
          "command": ["lua", "{command}", "{args}"],
          "environment": ["LUA_PATH={minescript_dir}/?.lua"]
        }

        # New bracketed syntax with matching redundant extension in JSON is accepted.
        command[.rb] = {
          "extension": ".rb",
          "command": ["ruby", "{command}", "{args}"],
          "environment": []
        }

        # Legacy syntax remains supported for backward compatibility.
        command = {
          "extension": ".js",
          "command": ["node", "{command}", "{args}"],
          "environment": []
        }
        """);

    var config =
        new Config(tempDir.toString(), "config.txt", ImmutableList.of(), ImmutableSet.of());
    config.load();
    assertTrue(config.loadErrors().isEmpty(), () -> "Unexpected load errors: " + config.loadErrors());

    var extensions = config.scriptConfig().configuredFileExtensions();
    assertTrue(extensions.contains(".lua"));
    assertTrue(extensions.contains(".rb"));
    assertTrue(extensions.contains(".js"));

    // Verify executable command generation for bracketed .lua entry.
    var luaExec =
        config
            .scriptConfig()
            .getExecutableCommand(
                new ScriptConfig.BoundCommand(
                    tempDir.resolve("demo.lua"),
                    new String[] {"demo", "arg1"},
                    ScriptRedirect.Pair.DEFAULTS));
    assertNotNull(luaExec);
    assertArrayEquals(
        new String[] {"lua", tempDir.resolve("demo.lua").toString(), "arg1"}, luaExec.command());

    // getValue supports both command[<ext>] and legacy "command".
    assertTrue(config.getValue("command[.lua]").contains("\"lua\""));
    assertTrue(config.getValue("command[.js]").contains("\"node\""));
    assertEquals("<null>", config.getValue("command[.missing]"));
    assertTrue(config.getValue("command").contains("\"lua\""));
    assertTrue(config.getValue("command").contains("\"node\""));

    // forEachValue reports entries under command[<ext>].
    var entries = new LinkedHashMap<String, String>();
    config.forEachValue(entries::put);
    assertTrue(entries.containsKey("command[.lua]"));
    assertTrue(entries.containsKey("command[.rb]"));
    assertTrue(entries.containsKey("command[.js]"));
  }

  @Test
  public void rejectsInvalidBracketedCommandDefinitions(@TempDir Path tempDir) throws Exception {
    Path configFile = tempDir.resolve("config.txt");
    Files.writeString(
        configFile,
        """
        command[] = {
          "command": ["lua", "{command}", "{args}"]
        }
        command[".quoted"] = {
          "command": ["lua", "{command}", "{args}"]
        }
        command[no_dot] = {
          "command": ["lua", "{command}", "{args}"]
        }
        command[.pyj] = {
          "command": ["python", "{command}", "{args}"]
        }
        command[.lua] = {
          "extension": ".js",
          "command": ["lua", "{command}", "{args}"]
        }
        """);

    var config =
        new Config(tempDir.toString(), "config.txt", ImmutableList.of(), ImmutableSet.of());
    config.load();

    assertEquals(5, config.loadErrors().size(), () -> "Errors: " + config.loadErrors());
    assertFalse(config.scriptConfig().configuredFileExtensions().contains(".lua"));
    assertFalse(config.scriptConfig().configuredFileExtensions().contains("no_dot"));
    assertFalse(config.scriptConfig().configuredFileExtensions().contains("\".quoted\""));
    assertEquals("<null>", config.getValue("command[.lua]"));
  }

  @Test
  public void configuresPermissionsInConfigFileOnlyAndRejectsLegacyVars(@TempDir Path tempDir)
      throws Exception {
    Path configFile = tempDir.resolve("config.txt");
    Files.writeString(configFile, "");

    var config =
        new Config(tempDir.toString(), "config.txt", ImmutableList.of(), ImmutableSet.of());
    config.load();
    assertTrue(config.loadErrors().isEmpty());
    assertEquals(-1L, config.maxPyjinnInstructionsPerCycle(tempDir.resolve("any.pyj"), "any"));
    assertEquals("<null>", config.getValue("permissions[*]"));
    assertThrows(IllegalArgumentException.class, () -> config.getValue("permissions"));
    assertFalse(config.getConfigVariables().contains("config permissions["));
    assertFalse(config.getConfigVariables().contains("config max_pyjinn_instructions_per_cycle["));

    // Load default [*], directory wildcards, and per-script overrides from config.txt.
    Files.writeString(
        configFile,
        """
        permissions[*] = {
          "max_pyjinn_instructions_per_cycle": 50000
        }
        permissions[tools/*] = {
          "max_pyjinn_instructions_per_cycle": 200000
        }
        permissions[tools/heavy] = {
          "max_pyjinn_instructions_per_cycle": 900000
        }
        permissions[foo] = {
          "max_pyjinn_instructions_per_cycle": -1
        }
        permissions[bar.pyj] = {
          "max_pyjinn_instructions_per_cycle": 12000
        }
        """);
    var loadedConfig =
        new Config(tempDir.toString(), "config.txt", ImmutableList.of(), ImmutableSet.of());
    loadedConfig.load();
    assertTrue(
        loadedConfig.loadErrors().isEmpty(),
        () -> "Unexpected errors: " + loadedConfig.loadErrors());

    assertTrue(loadedConfig.getValue("permissions[*]").contains("50000"));
    assertTrue(loadedConfig.getValue("permissions[foo]").contains("-1"));
    assertTrue(loadedConfig.getValue("permissions[bar.pyj]").contains("12000"));
    assertTrue(loadedConfig.getValue("permissions[tools/*]").contains("200000"));

    assertEquals(
        50000L,
        loadedConfig.maxPyjinnInstructionsPerCycle(tempDir.resolve("other.pyj"), "other"));
    assertEquals(
        -1L, loadedConfig.maxPyjinnInstructionsPerCycle(tempDir.resolve("foo.pyj"), "foo"));
    assertEquals(
        12000L, loadedConfig.maxPyjinnInstructionsPerCycle(tempDir.resolve("bar.pyj"), "bar"));
    assertEquals(
        200000L,
        loadedConfig.maxPyjinnInstructionsPerCycle(
            tempDir.resolve("tools/helper.pyj"), "tools/helper"));
    assertEquals(
        900000L,
        loadedConfig.maxPyjinnInstructionsPerCycle(
            tempDir.resolve("tools/heavy.pyj"), "tools/heavy"));
    assertEquals(50000L, loadedConfig.maxPyjinnInstructionsPerCycle(null, "__eval__.pyj"));

    // Runtime updates via \config (setValue) are rejected for permissions[...].
    var statuses = new ArrayList<Config.Status>();
    loadedConfig.setValue(
        "permissions[*]", "{\"max_pyjinn_instructions_per_cycle\": 0}", statuses::add);
    loadedConfig.setValue(
        "permissions[foo]", "{\"max_pyjinn_instructions_per_cycle\": 7777}", statuses::add);
    loadedConfig.setValue("max_pyjinn_instructions_per_cycle[*]", "0", statuses::add);
    assertEquals(3, statuses.size());
    assertTrue(statuses.stream().noneMatch(Config.Status::success));
    assertEquals(
        50000L,
        loadedConfig.maxPyjinnInstructionsPerCycle(tempDir.resolve("other.pyj"), "other"));
    assertEquals(
        -1L, loadedConfig.maxPyjinnInstructionsPerCycle(tempDir.resolve("foo.pyj"), "foo"));
  }
}
