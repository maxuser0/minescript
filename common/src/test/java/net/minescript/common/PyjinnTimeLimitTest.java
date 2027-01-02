// SPDX-FileCopyrightText: © 2022-2026 Greg Christiana <maxuser@minescript.net>
// SPDX-License-Identifier: GPL-3.0-only

package net.minescript.common;

import static org.junit.jupiter.api.Assertions.*;

import com.google.common.collect.ImmutableList;
import com.google.common.collect.ImmutableSet;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Duration;
import java.util.List;
import java.util.Optional;
import java.util.Set;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;
import net.minescript.common.mappings.NameMappings;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.pyjinn.interpreter.Script;
import org.pyjinn.interpreter.TimeLimitExceededException;

public class PyjinnTimeLimitTest {

  public static class TimeHelper {
    public static void sleepMillis(long millis) throws InterruptedException {
      Thread.sleep(millis);
    }
  }

  private static final NameMappings IDENTITY_MAPPINGS =
      new NameMappings() {
        @Override
        public String getRuntimeClassName(String prettyClassName) {
          return prettyClassName;
        }

        @Override
        public String getPrettyClassName(String runtimeClassName) {
          return runtimeClassName;
        }

        @Override
        public String getRuntimeFieldName(Class<?> clazz, String prettyFieldName) {
          return prettyFieldName;
        }

        @Override
        public Set<String> getPrettyFieldNames(Class<?> clazz) {
          return Set.of();
        }

        @Override
        public Set<String> getRuntimeMethodNames(Class<?> clazz, String prettyMethodName) {
          return Set.of(prettyMethodName);
        }

        @Override
        public Set<String> getPrettyMethodNames(Class<?> clazz) {
          return Set.of();
        }
      };

  private static final LevelRenderContext DUMMY_RENDER_CONTEXT =
      new LevelRenderContext(null, false, null, null, false);

  private Config savedConfig;

  @BeforeEach
  public void setUp() {
    savedConfig = Minescript.config;
    Minescript.config = null;
  }

  @AfterEach
  public void tearDown() {
    Minescript.onRenderEnd();
    Minescript.clearJobsForTesting();
    Minescript.config = savedConfig;
    Thread.interrupted();
  }

  private Config createTestConfig(Path tempDir, String configTxt) throws Exception {
    Path pyjDir = tempDir.resolve("system/pyj");
    Files.createDirectories(pyjDir);
    Files.writeString(pyjDir.resolve("minescript.py"), "pass\n");
    Files.writeString(tempDir.resolve("config.txt"), configTxt);

    var config =
        new Config(tempDir.toString(), "config.txt", ImmutableList.of(), ImmutableSet.of());
    config.load();
    config.scriptConfig().setPyjinnImportPath(List.of(FilePattern.of(tempDir)));
    return config;
  }

  private PyjinnScript.PyjinnJob startJobFromConfig(
      Path tempDir,
      Config config,
      int jobId,
      String filename,
      String code,
      SystemMessageQueue queue,
      AtomicInteger exitCodeOut)
      throws Exception {
    var boundCommand =
        new ScriptConfig.BoundCommand(
            tempDir.resolve(filename), new String[] {filename}, ScriptRedirect.Pair.DEFAULTS);
    var job =
        PyjinnScript.createJob(
            jobId,
            Optional.empty(),
            boundCommand,
            code,
            config,
            queue,
            IDENTITY_MAPPINGS,
            /* autoExit= */ false,
            () -> Minescript.unregisterJobForTesting(jobId));
    job.script().atExit(exitCodeOut::set);
    Minescript.registerJobForTesting(job);
    job.start();
    return job;
  }

  private static void runRenderFrame(String... passes) {
    Minescript.onRenderBegin(DUMMY_RENDER_CONTEXT);
    try {
      for (String pass : passes) {
        Minescript.onRenderPassBegin(pass);
        Minescript.onRenderPassEnd(pass);
      }
    } finally {
      Minescript.onRenderEnd();
    }
  }

  @Test
  public void globalTimeLimitAbortsSpinAndBlockingSleepWithExitCode3(@TempDir Path tempDir)
      throws Exception {
    var config =
        createTestConfig(
            tempDir,
            """
            permissions[spin.pyj] = {
              "max_pyjinn_global_milliseconds": 40
            }
            permissions[sleep.pyj] = {
              "max_pyjinn_global_milliseconds": 50
            }
            """);
    assertTrue(config.loadErrors().isEmpty());

    // 1. Infinite Pyjinn loop exits promptly with code 3.
    var spinExit = new AtomicInteger(-1);
    long spinStart = System.nanoTime();
    var spinJob =
        startJobFromConfig(
            tempDir,
            config,
            201,
            "spin.pyj",
            """
            while True:
              pass
            """,
            new SystemMessageQueue(),
            spinExit);
    long spinElapsedMs = TimeUnit.NANOSECONDS.toMillis(System.nanoTime() - spinStart);
    assertEquals(3, spinExit.get());
    assertTrue(spinElapsedMs < 2000, "Expected prompt abort, took " + spinElapsedMs + " ms");
    assertFalse(Thread.currentThread().isInterrupted());
    assertFalse(Minescript.hasJobForTesting(201));
    spinJob.requestKill();

    // 2. Blocking Java call (Thread.sleep) is interrupted by watchdog and exits with code 3.
    var sleepExit = new AtomicInteger(-1);
    long sleepStart = System.nanoTime();
    var sleepJob =
        startJobFromConfig(
            tempDir,
            config,
            202,
            "sleep.pyj",
            """
            TimeHelper = JavaClass('net.minescript.common.PyjinnTimeLimitTest$TimeHelper')
            TimeHelper.sleepMillis(10000)
            """,
            new SystemMessageQueue(),
            sleepExit);
    long sleepElapsedMs = TimeUnit.NANOSECONDS.toMillis(System.nanoTime() - sleepStart);
    assertEquals(3, sleepExit.get());
    assertTrue(sleepElapsedMs < 2000, "Watchdog should interrupt 10s sleep; took " + sleepElapsedMs);
    assertFalse(
        Thread.currentThread().isInterrupted(),
        "Watchdog interrupt must not leak to host thread");
    assertFalse(Minescript.hasJobForTesting(202));
    sleepJob.requestKill();
  }

  @Test
  public void distinctExitCodesForJavaAccessInstructionLimitAndTimeLimit(@TempDir Path tempDir)
      throws Exception {
    var config =
        createTestConfig(
            tempDir,
            """
            permissions[deny.pyj] = {
              "java_access": ["deny all"]
            }
            permissions[instr.pyj] = {
              "max_pyjinn_global_instructions": 1000,
              "max_pyjinn_instructions_per_cycle": 50
            }
            permissions[time.pyj] = {
              "max_pyjinn_global_milliseconds": 1000,
              "max_pyjinn_milliseconds_per_cycle": 30
            }
            """);
    assertTrue(config.loadErrors().isEmpty());

    // 1. JavaAccessDeniedException in callback -> exit code 1.
    var denyExit = new AtomicInteger(-1);
    var denyJob =
        startJobFromConfig(
            tempDir,
            config,
            203,
            "deny.pyj",
            """
            def on_tick(event):
              JavaClass('java.lang.Runtime')
            add_event_listener('tick', on_tick)
            """,
            new SystemMessageQueue(),
            denyExit);
    assertEquals(-1, denyExit.get());
    Minescript.onClientWorldTick();
    assertEquals(1, denyExit.get());
    denyJob.requestKill();

    // 2. InstructionLimitExceededException in callback -> exit code 2.
    var instrExit = new AtomicInteger(-1);
    var instrJob =
        startJobFromConfig(
            tempDir,
            config,
            204,
            "instr.pyj",
            """
            def on_tick(event):
              total = 0
              for i in range(100):
                total += i
            add_event_listener('tick', on_tick)
            """,
            new SystemMessageQueue(),
            instrExit);
    assertEquals(-1, instrExit.get());
    Minescript.onClientWorldTick();
    assertEquals(2, instrExit.get());
    instrJob.requestKill();

    // 3. TimeLimitExceededException in callback -> exit code 3.
    var timeExit = new AtomicInteger(-1);
    var timeJob =
        startJobFromConfig(
            tempDir,
            config,
            205,
            "time.pyj",
            """
            TimeHelper = JavaClass('net.minescript.common.PyjinnTimeLimitTest$TimeHelper')
            def on_tick(event):
              TimeHelper.sleepMillis(5000)
            add_event_listener('tick', on_tick)
            """,
            new SystemMessageQueue(),
            timeExit);
    assertEquals(-1, timeExit.get());
    Minescript.onClientWorldTick();
    assertEquals(3, timeExit.get());
    assertFalse(Thread.currentThread().isInterrupted());
    timeJob.requestKill();
  }

  @Test
  public void separateGlobalAndPerCycleTimeLimitsAndZeroCycleLimit(@TempDir Path tempDir)
      throws Exception {
    var config =
        createTestConfig(
            tempDir,
            """
            permissions[**] = {
              "max_pyjinn_global_milliseconds": 500,
              "max_pyjinn_milliseconds_per_cycle": 30
            }
            permissions[unlimited_init.pyj] = {
              "max_pyjinn_global_milliseconds": null
            }
            permissions[global_only/*] = {
              "max_pyjinn_global_milliseconds": 40,
              "max_pyjinn_milliseconds_per_cycle": null
            }
            permissions[zero_cycle.pyj] = {
              "max_pyjinn_global_milliseconds": null,
              "max_pyjinn_milliseconds_per_cycle": 0
            }
            """);
    assertTrue(config.loadErrors().isEmpty());

    // 1. Heavy global init (60ms < 500ms) succeeds under **, while tick callback (> 30ms) exits 3.
    var heavyInitExit = new AtomicInteger(-1);
    var heavyInitJob =
        startJobFromConfig(
            tempDir,
            config,
            210,
            "heavy_init.pyj",
            """
            TimeHelper = JavaClass('net.minescript.common.PyjinnTimeLimitTest$TimeHelper')
            TimeHelper.sleepMillis(60)
            init_done = True

            def on_tick(event):
              TimeHelper.sleepMillis(1000)

            add_event_listener('tick', on_tick)
            """,
            new SystemMessageQueue(),
            heavyInitExit);
    try {
      assertEquals(-1, heavyInitExit.get());
      assertEquals(true, heavyInitJob.script().get("init_done"));
      assertEquals(Duration.ofMillis(500), heavyInitJob.script().maxGlobalTime());
      assertEquals(Duration.ofMillis(30), heavyInitJob.script().maxTimePerCycle());

      Minescript.onClientWorldTick();
      assertEquals(3, heavyInitExit.get());
    } finally {
      heavyInitJob.requestKill();
    }

    // 2. global_only/ok.pyj: fast init succeeds and slow tick callback succeeds (cycle = null).
    var globalOnlyOkExit = new AtomicInteger(-1);
    var globalOnlyOkJob =
        startJobFromConfig(
            tempDir,
            config,
            211,
            "global_only/ok.pyj",
            """
            TimeHelper = JavaClass('net.minescript.common.PyjinnTimeLimitTest$TimeHelper')
            tick_done = False

            def on_tick(event):
              global tick_done
              TimeHelper.sleepMillis(70)
              tick_done = True

            add_event_listener('tick', on_tick)
            """,
            new SystemMessageQueue(),
            globalOnlyOkExit);
    try {
      assertEquals(-1, globalOnlyOkExit.get());
      assertEquals(Duration.ofMillis(40), globalOnlyOkJob.script().maxGlobalTime());
      assertNull(globalOnlyOkJob.script().maxTimePerCycle());

      Minescript.onClientWorldTick();
      assertEquals(-1, globalOnlyOkExit.get());
      assertEquals(true, globalOnlyOkJob.script().get("tick_done"));
    } finally {
      globalOnlyOkJob.requestKill();
    }

    // 3. global_only/slow_init.pyj: slow global init exceeds 40ms -> exits with code 3.
    var globalOnlyExceedExit = new AtomicInteger(-1);
    var globalOnlyExceedJob =
        startJobFromConfig(
            tempDir,
            config,
            212,
            "global_only/slow_init.pyj",
            """
            TimeHelper = JavaClass('net.minescript.common.PyjinnTimeLimitTest$TimeHelper')
            TimeHelper.sleepMillis(1000)
            """,
            new SystemMessageQueue(),
            globalOnlyExceedExit);
    try {
      assertEquals(3, globalOnlyExceedExit.get());
    } finally {
      globalOnlyExceedJob.requestKill();
    }

    // 4. zero_cycle.pyj: global init (null) registers listener, tick callback (0ms) exits 3
    //    without running its body.
    var zeroExit = new AtomicInteger(-1);
    var zeroJob =
        startJobFromConfig(
            tempDir,
            config,
            213,
            "zero_cycle.pyj",
            """
            ran = False
            def on_tick(event):
              global ran
              ran = True
            add_event_listener('tick', on_tick)
            """,
            new SystemMessageQueue(),
            zeroExit);
    try {
      assertEquals(-1, zeroExit.get());
      assertNull(zeroJob.script().maxGlobalTime());
      assertEquals(Duration.ZERO, zeroJob.script().maxTimePerCycle());

      Minescript.onClientWorldTick();
      assertEquals(3, zeroExit.get());
      assertEquals(false, zeroJob.script().get("ran"));
    } finally {
      zeroJob.requestKill();
    }
  }

  @Test
  public void multipleCallbacksInSameRenderFrameShareTimeBudgetAndResetBetweenFrames(
      @TempDir Path tempDir) throws Exception {
    var config =
        createTestConfig(
            tempDir,
            """
            permissions[frame_burst.pyj] = {
              "max_pyjinn_global_milliseconds": 1000,
              "max_pyjinn_milliseconds_per_cycle": 50
            }
            permissions[frame_ok.pyj] = {
              "max_pyjinn_global_milliseconds": 1000,
              "max_pyjinn_milliseconds_per_cycle": 100
            }
            """);
    assertTrue(config.loadErrors().isEmpty());

    // 1. 10 callbacks each sleeping 15ms in the same render frame exceed 50ms combined -> exit 3.
    var burstExit = new AtomicInteger(-1);
    var burstJob =
        startJobFromConfig(
            tempDir,
            config,
            220,
            "frame_burst.pyj",
            """
            TimeHelper = JavaClass('net.minescript.common.PyjinnTimeLimitTest$TimeHelper')
            runs = 0
            def work(event):
              global runs
              TimeHelper.sleepMillis(15)
              runs += 1

            for i in range(10):
              add_event_listener('render', work)
            """,
            new SystemMessageQueue(),
            burstExit);
    try {
      assertEquals(-1, burstExit.get());
      runRenderFrame("main");
      assertEquals(3, burstExit.get());
      int runs = (Integer) burstJob.script().get("runs");
      assertTrue(runs > 0 && runs < 10, "Expected partial progress before limit, got runs=" + runs);
      assertFalse(Minescript.hasJobForTesting(220));

      // Subsequent frame does not run cancelled listeners.
      runRenderFrame("main");
      assertEquals(runs, burstJob.script().get("runs"));
    } finally {
      burstJob.requestKill();
    }

    // 2. Callback sleeping 15ms once per frame stays under 100ms across 10 consecutive frames
    //    (150ms total > 100ms), proving the budget resets between frames.
    var okExit = new AtomicInteger(-1);
    var okJob =
        startJobFromConfig(
            tempDir,
            config,
            221,
            "frame_ok.pyj",
            """
            TimeHelper = JavaClass('net.minescript.common.PyjinnTimeLimitTest$TimeHelper')
            runs = 0
            def work(event):
              global runs
              TimeHelper.sleepMillis(15)
              runs += 1

            add_event_listener('render', work)
            """,
            new SystemMessageQueue(),
            okExit);
    try {
      for (int frame = 1; frame <= 10; ++frame) {
        runRenderFrame("main");
        assertEquals(-1, okExit.get());
        assertEquals(frame, okJob.script().get("runs"));
      }
    } finally {
      okJob.requestKill();
    }
  }

  @Test
  public void hostRenderTimeAndOtherScriptsDoNotTriggerScriptWatchdogOrConsumeItsBudget(
      @TempDir Path tempDir) throws Exception {
    var config =
        createTestConfig(
            tempDir,
            """
            permissions[fast_timed.pyj] = {
              "max_pyjinn_global_milliseconds": 1000,
              "max_pyjinn_milliseconds_per_cycle": 25
            }
            """);
    assertTrue(config.loadErrors().isEmpty());

    // Script A has a tight 25ms per-cycle limit and fast render + tick callbacks.
    var fastExit = new AtomicInteger(-1);
    var fastJob =
        startJobFromConfig(
            tempDir,
            config,
            230,
            "fast_timed.pyj",
            """
            render_runs = 0
            tick_runs = 0
            def on_render(event):
              global render_runs
              render_runs += 1
            def on_tick(event):
              global tick_runs
              tick_runs += 1
            add_event_listener('render', on_render)
            add_event_listener('tick', on_tick)
            """,
            new SystemMessageQueue(),
            fastExit);

    // Script B has no time limit and sleeps 80ms in its tick callback.
    var slowExit = new AtomicInteger(-1);
    var slowJob =
        startJobFromConfig(
            tempDir,
            config,
            231,
            "slow_unlimited.pyj",
            """
            TimeHelper = JavaClass('net.minescript.common.PyjinnTimeLimitTest$TimeHelper')
            completed = 0
            def on_tick(event):
              global completed
              TimeHelper.sleepMillis(80)
              completed += 1
            add_event_listener('tick', on_tick)
            """,
            new SystemMessageQueue(),
            slowExit);

    try {
      // 1. Simulate 80ms of Minecraft rendering between onRenderBegin and onRenderPassEnd("main").
      //    Must NOT interrupt the render thread and must NOT kill fast_timed.pyj (25ms budget).
      Minescript.onRenderBegin(DUMMY_RENDER_CONTEXT);
      try {
        Thread.sleep(80);
        assertFalse(
            Thread.currentThread().isInterrupted(),
            "Script watchdog must not interrupt host render thread");
        Minescript.onRenderPassBegin("main");
        Minescript.onRenderPassEnd("main");
      } finally {
        Minescript.onRenderEnd();
      }
      assertEquals(-1, fastExit.get());
      assertEquals(1, fastJob.script().get("render_runs"));
      assertFalse(Thread.currentThread().isInterrupted());

      // 2. Run a tick where slow_unlimited.pyj sleeps 80ms alongside fast_timed.pyj (25ms budget).
      //    Neither script should be interrupted or killed.
      Minescript.onClientWorldTick();
      assertEquals(-1, slowExit.get());
      assertEquals(1, slowJob.script().get("completed"));
      assertEquals(-1, fastExit.get());
      assertEquals(1, fastJob.script().get("tick_runs"));
      assertFalse(Thread.currentThread().isInterrupted());
    } finally {
      fastJob.requestKill();
      slowJob.requestKill();
    }
  }

  @Test
  public void auditModeTracksGlobalAndPerCycleTimePeaksAndComposesWithInstructionAudit(
      @TempDir Path tempDir) throws Exception {
    var config =
        createTestConfig(
            tempDir,
            """
            permissions[audited_time.pyj] = {
              "audit": true,
              "max_pyjinn_global_milliseconds": 20,
              "max_pyjinn_milliseconds_per_cycle": 20
            }
            permissions[audited_both.pyj] = {
              "audit": true,
              "max_pyjinn_instructions_per_cycle": 60,
              "max_pyjinn_milliseconds_per_cycle": 25
            }
            """);
    assertTrue(config.loadErrors().isEmpty());

    // 1. Time audit mode: global and per-cycle peaks tracked independently & monotonically,
    //    without interrupting blocking sleeps.
    var timeQueue = new SystemMessageQueue();
    var timeExit = new AtomicInteger(-1);
    var timeJob =
        startJobFromConfig(
            tempDir,
            config,
            240,
            "audited_time.pyj",
            """
            TimeHelper = JavaClass('net.minescript.common.PyjinnTimeLimitTest$TimeHelper')
            TimeHelper.sleepMillis(45)
            init_done = True

            step = 0
            completed_steps = 0
            def on_tick(event):
              global step, completed_steps
              step += 1
              if step == 1:
                pass
              elif step == 2:
                TimeHelper.sleepMillis(60)
              elif step == 3:
                TimeHelper.sleepMillis(30)
              elif step == 4:
                TimeHelper.sleepMillis(130)
              completed_steps += 1

            add_event_listener('tick', on_tick)
            """,
            timeQueue,
            timeExit);
    try {
      assertEquals(-1, timeExit.get());
      assertEquals(true, timeJob.script().get("init_done"));

      Message globalAudit = timeQueue.poll();
      assertNotNull(globalAudit);
      assertTrue(
          globalAudit.value().contains("[max_pyjinn_global_milliseconds audit]"),
          () -> "Got: " + globalAudit.value());
      assertTrue(globalAudit.value().contains("limit 20 ms"));
      assertTrue(globalAudit.value().contains("\\\"max_pyjinn_global_milliseconds\\\":"));
      assertNull(timeQueue.poll());

      // Tick 1: fast (< 20ms) -> no report.
      Minescript.onClientWorldTick();
      assertEquals(1, timeJob.script().get("completed_steps"));
      assertNull(timeQueue.poll());

      // Tick 2: ~60ms (> 20ms) -> first peak reported, script still running.
      Minescript.onClientWorldTick();
      assertEquals(2, timeJob.script().get("completed_steps"));
      assertEquals(-1, timeExit.get());
      Message peak1 = timeQueue.poll();
      assertNotNull(peak1);
      assertTrue(
          peak1.value().contains("[max_pyjinn_milliseconds_per_cycle audit]"),
          () -> "Got: " + peak1.value());
      assertTrue(peak1.value().contains("limit 20 ms"));
      assertTrue(peak1.value().contains("\\\"max_pyjinn_milliseconds_per_cycle\\\":"));
      assertNull(timeQueue.poll());

      // Tick 3: ~30ms (> 20ms, < ~60ms peak) -> no duplicate report.
      Minescript.onClientWorldTick();
      assertEquals(3, timeJob.script().get("completed_steps"));
      assertNull(timeQueue.poll());

      // Tick 4: ~130ms (> previous peak) -> new higher peak reported.
      Minescript.onClientWorldTick();
      assertEquals(4, timeJob.script().get("completed_steps"));
      Message peak2 = timeQueue.poll();
      assertNotNull(peak2);
      assertTrue(peak2.value().contains("[max_pyjinn_milliseconds_per_cycle audit]"));
      assertNotEquals(peak1.value(), peak2.value());
      assertNull(timeQueue.poll());
    } finally {
      timeJob.requestKill();
    }

    // 2. Combined instruction + time audit: neither clobbers the other, and each fires only when
    //    its own limit is exceeded.
    var bothQueue = new SystemMessageQueue();
    var bothExit = new AtomicInteger(-1);
    var bothJob =
        startJobFromConfig(
            tempDir,
            config,
            241,
            "audited_both.pyj",
            """
            TimeHelper = JavaClass('net.minescript.common.PyjinnTimeLimitTest$TimeHelper')
            step = 0
            def on_tick(event):
              global step
              step += 1
              if step == 1:
                # Exceed instructions (> 60) quickly (< 25ms).
                s = 0
                for i in range(30):
                  s += i
              elif step == 2:
                # Exceed time (> 25ms) with very few instructions (< 60).
                TimeHelper.sleepMillis(50)

            add_event_listener('tick', on_tick)
            """,
            bothQueue,
            bothExit);
    try {
      assertEquals(-1, bothExit.get());
      // Drain any global audit messages (init is tiny, should be none).
      assertNull(bothQueue.poll());

      // Tick 1: only instruction limit exceeded.
      Minescript.onClientWorldTick();
      Message instrMsg = bothQueue.poll();
      assertNotNull(instrMsg);
      assertTrue(
          instrMsg.value().contains("[max_pyjinn_instructions_per_cycle audit]"),
          () -> "Got: " + instrMsg.value());
      assertNull(bothQueue.poll(), "Time audit should not fire when only instructions exceeded");

      // Tick 2: only time limit exceeded.
      Minescript.onClientWorldTick();
      Message timeMsg = bothQueue.poll();
      assertNotNull(timeMsg);
      assertTrue(
          timeMsg.value().contains("[max_pyjinn_milliseconds_per_cycle audit]"),
          () -> "Got: " + timeMsg.value());
      assertNull(
          bothQueue.poll(), "Instruction audit should not fire when only time limit exceeded");
    } finally {
      bothJob.requestKill();
    }
  }

  @Test
  public void loadPyjinnScriptAppliesConfiguredTimeLimitsToVirtualScripts(@TempDir Path tempDir)
      throws Exception {
    var config =
        createTestConfig(
            tempDir,
            """
            permissions[__eval__.pyj] = {
              "max_pyjinn_global_milliseconds": 40
            }
            """);
    assertTrue(config.loadErrors().isEmpty());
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

      Script script =
          Minescript.loadPyjinnScript(
              List.of("__eval__.pyj"),
              """
              TimeHelper = JavaClass('net.minescript.common.PyjinnTimeLimitTest$TimeHelper')
              TimeHelper.sleepMillis(5000)
              """);
      assertEquals(Duration.ofMillis(40), script.maxGlobalTime());
      assertNull(script.maxTimePerCycle());
      assertThrows(TimeLimitExceededException.class, script::exec);
      assertFalse(Thread.currentThread().isInterrupted());
    } finally {
      Minescript.mappingsLoader = prevMappingsLoader;
    }
  }
}
