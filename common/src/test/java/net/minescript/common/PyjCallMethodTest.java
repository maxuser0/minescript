// SPDX-FileCopyrightText: © 2022-2026 Greg Christiana <maxuser@minescript.net>
// SPDX-License-Identifier: GPL-3.0-only

package net.minescript.common;

import static org.junit.jupiter.api.Assertions.*;

import com.google.common.collect.ImmutableList;
import com.google.common.collect.ImmutableSet;
import com.google.gson.JsonArray;
import com.google.gson.JsonElement;
import com.google.gson.JsonNull;
import java.nio.file.Path;
import java.util.List;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.pyjinn.interpreter.Script;
import org.pyjinn.parser.PyjinnParser;

public class PyjCallMethodTest {
  private static ResourceTracker<Object> newTracker(Path tempDir) {
    var config =
        new Config(tempDir.toString(), "config.txt", ImmutableList.of(), ImmutableSet.of());
    return new ResourceTracker<>(Object.class, /* jobId= */ 1, config);
  }

  @Test
  public void callsDefinedAndNullReturningAndUndefinedMethods(@TempDir Path tempDir)
      throws Exception {
    Script script = Script.builder().filename("test.pyj").build();
    script.compile(
        PyjinnParser.parse(
            "test.pyj",
            """
            class Greeter:
              def __init__(self, prefix):
                self.prefix = prefix
              def greet(self, name):
                return self.prefix + " " + name
              def returns_none(self):
                return None

            g = Greeter("Hello")
            """),
        "test.pyj");
    script.exec();

    var objects = newTracker(tempDir);
    long objId = objects.retain(script.get("g"));
    long envId = objects.retain(script.mainModule().globals());
    long argId = objects.retain("World");

    // Defined method with arg returns 1-element array with retained result handle.
    JsonElement greetResult =
        Minescript.pyjCallMethod(
            objects,
            new ScriptFunctionCall.ArgList(
                "pyj_call_method", List.of(objId, envId, "greet", argId)));
    JsonArray greetArray = greetResult.getAsJsonArray();
    assertEquals(1, greetArray.size());
    long resultHandle = greetArray.get(0).getAsLong();
    assertTrue(resultHandle > 0);
    assertEquals("Hello World", objects.getById(resultHandle));

    // Defined method returning None returns [0] (null handle) instead of JsonNull.
    JsonElement noneResult =
        Minescript.pyjCallMethod(
            objects,
            new ScriptFunctionCall.ArgList(
                "pyj_call_method", List.of(objId, envId, "returns_none")));
    JsonArray noneArray = noneResult.getAsJsonArray();
    assertEquals(1, noneArray.size());
    assertEquals(0L, noneArray.get(0).getAsLong());

    // Undefined method returns JsonNull.INSTANCE (never retains UNDEFINED_RESULT).
    JsonElement missingResult =
        Minescript.pyjCallMethod(
            objects,
            new ScriptFunctionCall.ArgList(
                "pyj_call_method", List.of(objId, envId, "nonexistent_method")));
    assertEquals(JsonNull.INSTANCE, missingResult);

    // Non-PyjObject target fails with IllegalArgumentException.
    long strId = objects.retain("not a PyjObject");
    assertThrows(
        IllegalArgumentException.class,
        () ->
            Minescript.pyjCallMethod(
                objects,
                new ScriptFunctionCall.ArgList(
                    "pyj_call_method", List.of(strId, envId, "greet"))));
  }
}
