// SPDX-FileCopyrightText: © 2022-2026 Greg Christiana <maxuser@minescript.net>
// SPDX-License-Identifier: GPL-3.0-only

package net.minescript.common;

import static org.junit.jupiter.api.Assertions.*;

import com.google.common.collect.ImmutableList;
import com.google.common.collect.ImmutableSet;
import java.nio.file.Files;
import java.nio.file.Path;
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
}
