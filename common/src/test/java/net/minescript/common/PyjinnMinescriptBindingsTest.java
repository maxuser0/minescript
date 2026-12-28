// SPDX-FileCopyrightText: © 2022-2026 Greg Christiana <maxuser@minescript.net>
// SPDX-License-Identifier: GPL-3.0-only

package net.minescript.common;

import static org.junit.jupiter.api.Assertions.*;

import com.google.common.collect.ImmutableList;
import com.google.common.collect.ImmutableSet;
import java.io.File;
import java.lang.reflect.Modifier;
import java.nio.charset.StandardCharsets;
import java.nio.file.Path;
import java.util.Arrays;
import java.util.List;
import java.util.Optional;
import java.util.Set;
import java.util.concurrent.atomic.AtomicReference;
import java.util.regex.Matcher;
import java.util.regex.Pattern;
import net.minescript.common.dataclasses.JobInfo;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.pyjinn.interpreter.JavaAccessPolicy;
import org.pyjinn.interpreter.Script;
import org.pyjinn.parser.PyjinnParser;

public class PyjinnMinescriptBindingsTest {

  private static String readPyjMinescriptResource() throws Exception {
    try (var in =
        PyjinnMinescriptBindingsTest.class.getResourceAsStream("/system/pyj/minescript.py")) {
      assertNotNull(in, "Resource /system/pyj/minescript.py not found");
      return new String(in.readAllBytes(), StandardCharsets.UTF_8);
    }
  }

  private static void assertMethodResolves(String methodName, Class<?>... paramTypes) {
    var diagnostics = new Script.TypeChecker.Diagnostics(name -> name);
    var resolved =
        Script.TypeChecker.findBestMatchingMethod(
            Minescript.class,
            /* isStaticMethod= */ true,
            (cls, name) -> Set.of(name),
            name -> name,
            JavaAccessPolicy.allowAll(),
            methodName,
            paramTypes.clone(),
            diagnostics);
    assertTrue(
        resolved.isPresent(),
        () ->
            "Failed to resolve Minescript."
                + methodName
                + "("
                + Arrays.toString(paramTypes)
                + "):\n"
                + diagnostics.createException().getMessage());
  }

  @Test
  public void pyjMinescriptDoesNotUseMcallAndEveryDirectCallMatchesPublicStaticMethod()
      throws Exception {
    String source = readPyjMinescriptResource();
    assertFalse(source.contains("__mcall__"), "system/pyj/minescript.py should not use __mcall__");
    assertFalse(
        source.contains("Minescript.call("),
        "system/pyj/minescript.py should not call Minescript.call");

    // Verify Pyjinn can parse system/pyj/minescript.py cleanly.
    assertDoesNotThrow(() -> PyjinnParser.parse("system/pyj/minescript.py", source));

    // Verify every Minescript.<method>(...) referenced in system/pyj/minescript.py exists as a
    // public static method on Minescript.
    Pattern callPattern = Pattern.compile("\\bMinescript\\.([A-Za-z_][A-Za-z0-9_]*)\\s*\\(");
    Matcher matcher = callPattern.matcher(source);
    int callCount = 0;
    while (matcher.find()) {
      String methodName = matcher.group(1);
      callCount++;
      boolean found =
          Arrays.stream(Minescript.class.getMethods())
              .anyMatch(
                  m ->
                      m.getName().equals(methodName)
                          && Modifier.isPublic(m.getModifiers())
                          && Modifier.isStatic(m.getModifiers()));
      assertTrue(
          found,
          "Expected public static method Minescript."
              + methodName
              + " referenced in system/pyj/minescript.py");
    }
    assertTrue(
        callCount >= 47, "Expected at least 47 Minescript.<method>(...) calls, found " + callCount);
  }

  @Test
  public void allDirectScriptFunctionsResolveWithPyjinnRuntimeTypes() {
    assertMethodResolves("execute", String.class);
    assertMethodResolves("echo", String.class);
    assertMethodResolves("echoJson", String.class);
    assertMethodResolves("chat", String.class);
    assertMethodResolves("log", String.class);

    assertMethodResolves("screenshot", PyjinnScript.PyjinnJob.class, String.class);
    assertMethodResolves("screenshot", PyjinnScript.PyjinnJob.class, null);
    assertMethodResolves("jobInfo", PyjinnScript.PyjinnJob.class);

    assertMethodResolves("playerName");
    assertMethodResolves("playerPosition");
    assertMethodResolves("playerHandItems");
    assertMethodResolves("playerInventory");
    assertMethodResolves("playerInventorySlotToHotbar", Integer.class);
    assertMethodResolves("playerInventorySelectSlot", Integer.class);

    assertMethodResolves("pressKeyBind", String.class, Boolean.class);
    assertMethodResolves("playerPressForward", Boolean.class);
    assertMethodResolves("playerPressBackward", Boolean.class);
    assertMethodResolves("playerPressLeft", Boolean.class);
    assertMethodResolves("playerPressRight", Boolean.class);
    assertMethodResolves("playerPressJump", Boolean.class);
    assertMethodResolves("playerPressSprint", Boolean.class);
    assertMethodResolves("playerPressSneak", Boolean.class);
    assertMethodResolves("playerPressPickItem", Boolean.class);
    assertMethodResolves("playerPressUse", Boolean.class);
    assertMethodResolves("playerPressAttack", Boolean.class);
    assertMethodResolves("playerPressSwapHands", Boolean.class);
    assertMethodResolves("playerPressDrop", Boolean.class);

    assertMethodResolves("playerOrientation");
    assertMethodResolves("playerSetOrientation", Integer.class, Integer.class);
    assertMethodResolves("playerSetOrientation", Double.class, Double.class);
    assertMethodResolves("playerGetTargetedBlock", Integer.class);
    assertMethodResolves("playerGetTargetedBlock", Double.class);
    assertMethodResolves("playerGetTargetedEntity", Integer.class, Boolean.class);
    assertMethodResolves("playerGetTargetedEntity", Double.class, Boolean.class);
    assertMethodResolves("playerHealth");
    assertMethodResolves("player", Boolean.class);

    // players() with defaults (all nulls) and with mixed Pyjinn int/float/list/tuple/Double[] args
    assertMethodResolves("players", Boolean.class, null, null, null, null, null, null, null, null);
    assertMethodResolves(
        "players",
        Boolean.class,
        String.class,
        String.class,
        Script.PyjList.class,
        Script.PyjTuple.class,
        Integer.class,
        Double.class,
        String.class,
        Integer.class);
    assertMethodResolves(
        "players",
        Boolean.class,
        null,
        null,
        Double[].class,
        double[].class,
        Double.class,
        Integer.class,
        null,
        Long.class);

    // entities() with defaults and with mixed Pyjinn args
    assertMethodResolves(
        "entities", Boolean.class, null, null, null, null, null, null, null, null, null);
    assertMethodResolves(
        "entities",
        Boolean.class,
        String.class,
        String.class,
        String.class,
        Script.PyjTuple.class,
        Script.PyjList.class,
        Integer.class,
        Double.class,
        String.class,
        Integer.class);

    assertMethodResolves("versionInfo");
    assertMethodResolves("worldInfo");
    assertMethodResolves("getScoreboard");
    assertMethodResolves("getBlock", Integer.class, Integer.class, Integer.class);
    assertMethodResolves("getBlockList", Script.PyjList.class);
    assertMethodResolves("getBlockList", Script.PyjTuple.class);
    assertMethodResolves("getBlockList", List.class);
    assertMethodResolves(
        "getBlockRegion", Script.PyjTuple.class, Script.PyjList.class, Boolean.class);
    assertMethodResolves("getBlockRegion", int[].class, int[].class, Boolean.class);
    assertMethodResolves("screenName");
    assertMethodResolves("showChatScreen", Boolean.class, String.class);
    assertMethodResolves("showChatScreen", Boolean.class, null);
    assertMethodResolves("appendChatHistory", String.class);
    assertMethodResolves("chatInput");
    assertMethodResolves("setChatInput", null, null, null);
    assertMethodResolves("setChatInput", String.class, Integer.class, Integer.class);
    assertMethodResolves("containerGetItems");
    assertMethodResolves("playerLookAt", Integer.class, Integer.class, Integer.class);
    assertMethodResolves("playerLookAt", Double.class, Double.class, Double.class);
  }

  @Test
  public void directPyjinnCallsAndExternalProcessScriptFunctionWork(@TempDir Path tempDir)
      throws Exception {
    // Direct Pyjinn execution of Minescript methods that do not require a live Minecraft client.
    Script script = Script.builder().filename("direct_test.pyj").build();
    script.compile(
        PyjinnParser.parse(
            "direct_test.pyj",
            """
            Minescript = JavaClass('net.minescript.common.Minescript')
            Minescript.log('direct log from pyjinn')
            jobs = Minescript.jobInfo(None)
            jobs_len = len(jobs)

            bad_screenshot = False
            try:
              Minescript.screenshot(None, 'sub' + JavaClass('java.io.File').separator + 'shot.png')
            except Exception:
              bad_screenshot = True

            bad_region = False
            try:
              Minescript.getBlockRegion((1, 2), (3, 4, 5), True)
            except Exception:
              bad_region = True

            bad_chat_input = False
            try:
              Minescript.setChatInput(None, 1.5, None)
            except Exception:
              bad_chat_input = True
            """),
        "direct_test.pyj");
    script.exec();

    assertEquals(0, script.get("jobs_len"));
    assertEquals(true, script.get("bad_screenshot"));
    assertEquals(true, script.get("bad_region"));
    assertEquals(true, script.get("bad_chat_input"));

    // Verify external Python script path (processScriptFunction -> runExternalScriptFunction)
    // still dispatches script functions by string name.
    var config =
        new Config(tempDir.toString(), "config.txt", ImmutableList.of(), ImmutableSet.of());
    Minescript.config = config;
    var lastResponse = new AtomicReference<ScriptValue>();
    var lastException = new AtomicReference<Exception>();
    Task task =
        new Task() {
          @Override
          public int run(ScriptConfig.BoundCommand command, JobControl jobControl) {
            return 0;
          }

          @Override
          public boolean sendResponse(long fcid, ScriptValue value, boolean finalReply) {
            lastResponse.set(value);
            return true;
          }

          @Override
          public boolean sendException(long fcid, Exception exception) {
            lastException.set(exception);
            return true;
          }
        };
    var job =
        new Job.SubprocessJob(
            1,
            Optional.empty(),
            new ScriptConfig.BoundCommand(
                tempDir.resolve("external.py"),
                new String[] {"external"},
                ScriptRedirect.Pair.DEFAULTS),
            task,
            config,
            new SystemMessageQueue(),
            Minescript::processScriptFunction,
            JavaAccessPolicy.allowAll(),
            () -> {});

    Minescript.processScriptFunction(job, "log", 0L, List.of("external log message"));
    assertNull(lastException.get());

    Minescript.processScriptFunction(job, "job_info", 1L, List.of());
    assertNull(lastException.get());
    assertNotNull(lastResponse.get());
    assertEquals("[]", lastResponse.get().toString());

    // Invalid filename separator via external string dispatch still raises
    // IllegalArgumentException.
    Minescript.processScriptFunction(
        job, "screenshot", 2L, List.of("dir" + File.separator + "shot.png"));
    assertInstanceOf(IllegalArgumentException.class, lastException.get());

    // Direct Java call returns JobInfo[].
    JobInfo[] directJobs = Minescript.jobInfo(null);
    assertNotNull(directJobs);
    assertEquals(0, directJobs.length);
  }
}
