// SPDX-FileCopyrightText: © 2022-2026 Greg Christiana <maxuser@minescript.net>
// SPDX-License-Identifier: GPL-3.0-only

package net.minescript.common;

import static org.junit.jupiter.api.Assertions.*;

import com.google.common.collect.ImmutableList;
import com.google.common.collect.ImmutableSet;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;
import java.util.Optional;
import java.util.Set;
import java.util.concurrent.atomic.AtomicInteger;
import net.minescript.common.mappings.NameMappings;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.pyjinn.interpreter.JavaAccessDeniedHandler;
import org.pyjinn.interpreter.JavaAccessPolicy;

public class PyjinnExecutionCycleTest {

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
    // Ensure no render cycle or leftover test jobs remain registered.
    Minescript.onRenderEnd();
    Minescript.clearJobsForTesting();
    Minescript.config = savedConfig;
  }

  private Config createTestConfig(Path tempDir) throws Exception {
    Path pyjDir = tempDir.resolve("system/pyj");
    Files.createDirectories(pyjDir);
    // Minimal minescript stub so implicit `from system.pyj.minescript import *` succeeds without
    // consuming a large instruction budget during script.exec().
    Files.writeString(pyjDir.resolve("minescript.py"), "pass\n");
    Files.writeString(tempDir.resolve("config.txt"), "");

    var config =
        new Config(tempDir.toString(), "config.txt", ImmutableList.of(), ImmutableSet.of());
    config.load();
    config.scriptConfig().setPyjinnImportPath(List.of(FilePattern.of(tempDir)));
    return config;
  }

  private PyjinnScript.PyjinnJob startPyjinnJob(
      Path tempDir,
      int jobId,
      String filename,
      String code,
      JavaAccessPolicy accessPolicy,
      long maxInstructionsPerCycle,
      AtomicInteger exitCodeOut)
      throws Exception {
    var config = createTestConfig(tempDir);
    var systemMessageQueue = new SystemMessageQueue();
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
            systemMessageQueue,
            IDENTITY_MAPPINGS,
            accessPolicy,
            maxInstructionsPerCycle,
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
  public void multipleZeroDelayTimeoutsInSameRenderFrameShareBudgetAndExitWithCode2(
      @TempDir Path tempDir) throws Exception {
    var exitCode = new AtomicInteger(-1);
    String code =
        """
        _System = JavaClass('java.lang.System')
        runs = 0

        def set_timeout(callback, timer_millis):
          listener_id = -1
          activation_time = _System.currentTimeMillis() + timer_millis
          def on_render(event):
            nonlocal listener_id
            if _System.currentTimeMillis() >= activation_time:
              try:
                callback()
              finally:
                remove_event_listener(listener_id)
          listener_id = add_event_listener('render', on_render)
          return listener_id

        def work():
          global runs
          total = 0
          for i in range(15):
            total += i
          runs += 1

        # Registration fits within 1000 instructions, and any single callback fits well within
        # 1000 instructions, but 30 callbacks in the same render frame exceed 1000 combined.
        for i in range(30):
          set_timeout(work, 0)
        """;

    var job =
        startPyjinnJob(
            tempDir,
            101,
            "timeout_burst.pyj",
            code,
            JavaAccessPolicy.allowAll(),
            /* maxInstructionsPerCycle= */ 1000,
            exitCode);

    // Registration itself succeeded without hitting the limit.
    assertEquals(-1, exitCode.get());
    assertEquals(0, job.script().get("runs"));

    runRenderFrame("main");

    // Combined callbacks exceeded the shared frame budget and exited with code 2.
    assertEquals(2, exitCode.get());
    int runs = (Integer) job.script().get("runs");
    assertTrue(runs > 0 && runs < 30, "Expected partial progress before limit, got runs=" + runs);
    assertFalse(Minescript.hasJobForTesting(101));

    // Subsequent render frame does not execute any remaining cancelled listeners.
    runRenderFrame("main");
    assertEquals(runs, job.script().get("runs"));
  }

  @Test
  public void callbacksAcrossMultipleRenderPassesInSameFrameShareBudget(@TempDir Path tempDir)
      throws Exception {
    var exitCode = new AtomicInteger(-1);
    String code =
        """
        before_runs = 0
        after_runs = 0

        def work_before(event):
          global before_runs
          s = 0
          for i in range(25):
            s += i
          before_runs += 1

        def work_after(event):
          global after_runs
          s = 0
          for i in range(25):
            s += i
          after_runs += 1

        add_event_listener('render_before_main', work_before)
        add_event_listener('render_after_main', work_after)
        """;

    // Each callback takes ~150-200 instructions; individually both fit in 260, but together across
    // render_before_main and render_after_main in the same frame they exceed 260.
    var job =
        startPyjinnJob(
            tempDir,
            102,
            "multi_pass.pyj",
            code,
            JavaAccessPolicy.allowAll(),
            /* maxInstructionsPerCycle= */ 260,
            exitCode);

    assertEquals(-1, exitCode.get());

    runRenderFrame("main");

    assertEquals(1, job.script().get("before_runs"));
    assertEquals(0, job.script().get("after_runs"));
    assertEquals(2, exitCode.get());
  }

  @Test
  public void separateRenderFramesReceiveFreshInstructionBudgets(@TempDir Path tempDir)
      throws Exception {
    var exitCode = new AtomicInteger(-1);
    String code =
        """
        runs = 0
        def on_render(event):
          global runs
          s = 0
          for i in range(10):
            s += i
          runs += 1

        add_event_listener('render', on_render)
        """;

    var job =
        startPyjinnJob(
            tempDir,
            103,
            "multi_frame.pyj",
            code,
            JavaAccessPolicy.allowAll(),
            /* maxInstructionsPerCycle= */ 150,
            exitCode);

    // 10 frames combined far exceed 150 instructions, but each frame stays within 150.
    for (int frame = 1; frame <= 10; ++frame) {
      runRenderFrame("main");
      assertEquals(-1, exitCode.get());
      assertEquals(frame, job.script().get("runs"));
    }
  }

  @Test
  public void multipleTickCallbacksInSameTickShareBudgetAndFreshBudgetNextTick(
      @TempDir Path tempDir) throws Exception {
    // Part 1: single tick callback stays within budget across 10 consecutive ticks.
    var okExitCode = new AtomicInteger(-1);
    String okCode =
        """
        ticks = 0
        def on_tick(event):
          global ticks
          s = 0
          for i in range(10):
            s += i
          ticks += 1

        add_event_listener('tick', on_tick)
        """;
    var okJob =
        startPyjinnJob(
            tempDir,
            104,
            "tick_ok.pyj",
            okCode,
            JavaAccessPolicy.allowAll(),
            /* maxInstructionsPerCycle= */ 150,
            okExitCode);

    for (int t = 1; t <= 10; ++t) {
      Minescript.onClientWorldTick();
      assertEquals(-1, okExitCode.get());
      assertEquals(t, okJob.script().get("ticks"));
    }
    okJob.requestKill();

    // Part 2: 20 tick callbacks in the same tick exceed the shared budget and exit with code 2.
    var burstExitCode = new AtomicInteger(-1);
    String burstCode =
        """
        runs = 0
        def work(event):
          global runs
          s = 0
          for i in range(10):
            s += i
          runs += 1

        for i in range(20):
          add_event_listener('tick', work)
        """;
    var burstJob =
        startPyjinnJob(
            tempDir,
            105,
            "tick_burst.pyj",
            burstCode,
            JavaAccessPolicy.allowAll(),
            /* maxInstructionsPerCycle= */ 400,
            burstExitCode);

    assertEquals(-1, burstExitCode.get());
    Minescript.onClientWorldTick();

    assertEquals(2, burstExitCode.get());
    int runs = (Integer) burstJob.script().get("runs");
    assertTrue(runs > 0 && runs < 20, "Expected partial progress before limit, got runs=" + runs);
    assertFalse(Minescript.hasJobForTesting(105));

    // Next tick does not invoke any cancelled listeners.
    Minescript.onClientWorldTick();
    assertEquals(runs, burstJob.script().get("runs"));
  }

  @Test
  public void leakedRenderBeginRecoversAndDistinctScriptsHaveIndependentBudgets(
      @TempDir Path tempDir) throws Exception {
    var runawayExitCode = new AtomicInteger(-1);
    var healthyExitCode = new AtomicInteger(-1);

    var runawayJob =
        startPyjinnJob(
            tempDir,
            106,
            "runaway.pyj",
            """
            runs = 0
            def work(event):
              global runs
              s = 0
              for i in range(10):
                s += i
              runs += 1

            for i in range(20):
              add_event_listener('render', work)
            """,
            JavaAccessPolicy.allowAll(),
            /* maxInstructionsPerCycle= */ 400,
            runawayExitCode);

    var healthyJob =
        startPyjinnJob(
            tempDir,
            110,
            "healthy.pyj",
            """
            runs = 0
            def work(event):
              global runs
              s = 0
              for i in range(10):
                s += i
              runs += 1

            add_event_listener('render', work)
            """,
            JavaAccessPolicy.allowAll(),
            /* maxInstructionsPerCycle= */ 150,
            healthyExitCode);

    // Simulate a prior frame whose onRenderEnd() was never called.
    Minescript.onRenderBegin(DUMMY_RENDER_CONTEXT);

    // Calling onRenderBegin() again closes the leaked prior cycles cleanly and opens fresh ones.
    runRenderFrame("main");

    assertEquals(2, runawayExitCode.get());
    int runs = (Integer) runawayJob.script().get("runs");
    assertTrue(runs > 0 && runs < 20, "Expected partial progress before limit, got runs=" + runs);

    // The other script is unaffected and continues getting fresh budgets on subsequent frames.
    assertEquals(-1, healthyExitCode.get());
    assertEquals(1, healthyJob.script().get("runs"));
    runRenderFrame("main");
    assertEquals(-1, healthyExitCode.get());
    assertEquals(2, healthyJob.script().get("runs"));
  }

  @Test
  public void sendResponseUsesDistinctExitCodesForInstructionLimitVsJavaAccessDenied(
      @TempDir Path tempDir) throws Exception {
    // 1. JavaAccessDeniedException -> exit code 1.
    var deniedExitCode = new AtomicInteger(-1);
    JavaAccessPolicy denyAllHard =
        new JavaAccessPolicy() {
          @Override
          public boolean isAllowed(AccessRequest request) {
            return false;
          }

          @Override
          public JavaAccessDeniedHandler.Action onAccessDenied(
              org.pyjinn.interpreter.JavaAccessDeniedException exception) {
            return JavaAccessDeniedHandler.Action.THROW_OUT_OF_SCRIPT;
          }
        };
    startPyjinnJob(
        tempDir,
        107,
        "denied_cb.pyj",
        """
        def on_tick(event):
          JavaClass('java.lang.Runtime')

        add_event_listener('tick', on_tick)
        """,
        denyAllHard,
        /* maxInstructionsPerCycle= */ 1000,
        deniedExitCode);

    Minescript.onClientWorldTick();
    assertEquals(1, deniedExitCode.get());

    // 2. InstructionLimitExceededException -> exit code 2.
    var limitExitCode = new AtomicInteger(-1);
    startPyjinnJob(
        tempDir,
        108,
        "limit_cb.pyj",
        """
        def on_tick(event):
          while True:
            pass

        add_event_listener('tick', on_tick)
        """,
        JavaAccessPolicy.allowAll(),
        /* maxInstructionsPerCycle= */ 100,
        limitExitCode);

    Minescript.onClientWorldTick();
    assertEquals(2, limitExitCode.get());

    // 3. Ordinary script exception -> reported without exiting the script.
    var ordinaryExitCode = new AtomicInteger(-1);
    var ordinaryJob =
        startPyjinnJob(
            tempDir,
            109,
            "ordinary_err.pyj",
            """
            calls = 0
            def on_tick(event):
              global calls
              calls += 1
              if calls == 1:
                raise Exception('transient')

            add_event_listener('tick', on_tick)
            """,
            JavaAccessPolicy.allowAll(),
            /* maxInstructionsPerCycle= */ 1000,
            ordinaryExitCode);

    Minescript.onClientWorldTick();
    assertEquals(-1, ordinaryExitCode.get());
    assertEquals(1, ordinaryJob.script().get("calls"));

    Minescript.onClientWorldTick();
    assertEquals(-1, ordinaryExitCode.get());
    assertEquals(2, ordinaryJob.script().get("calls"));
  }

  @Test
  public void createJobUsesConfigMaxPyjinnInstructionsPerCycle(@TempDir Path tempDir)
      throws Exception {
    Path pyjDir = tempDir.resolve("system/pyj");
    Files.createDirectories(pyjDir);
    Files.writeString(pyjDir.resolve("minescript.py"), "pass\n");
    Files.writeString(
        tempDir.resolve("config.txt"),
        """
        permissions[*] = {
          "max_pyjinn_instructions_per_cycle": 100
        }
        permissions[unbounded] = {
          "max_pyjinn_instructions_per_cycle": -1
        }
        """);

    var config =
        new Config(tempDir.toString(), "config.txt", ImmutableList.of(), ImmutableSet.of());
    config.load();
    config.scriptConfig().setPyjinnImportPath(List.of(FilePattern.of(tempDir)));
    assertEquals(
        100L,
        config.maxPyjinnInstructionsPerCycle(tempDir.resolve("from_config.pyj"), "from_config"));
    assertEquals(
        -1L, config.maxPyjinnInstructionsPerCycle(tempDir.resolve("unbounded.pyj"), "unbounded"));

    var exitCode = new AtomicInteger(-1);
    var boundedJob =
        PyjinnScript.createJob(
            111,
            Optional.empty(),
            new ScriptConfig.BoundCommand(
                tempDir.resolve("from_config.pyj"),
                new String[] {"from_config"},
                ScriptRedirect.Pair.DEFAULTS),
            """
            while True:
              pass
            """,
            config,
            new SystemMessageQueue(),
            IDENTITY_MAPPINGS,
            JavaAccessPolicy.allowAll(),
            /* autoExit= */ false,
            () -> Minescript.unregisterJobForTesting(111));
    assertEquals(100L, boundedJob.script().maxInstructionsPerCycle());
    boundedJob.script().atExit(exitCode::set);
    Minescript.registerJobForTesting(boundedJob);
    boundedJob.start();
    assertEquals(2, exitCode.get());

    var unboundedExitCode = new AtomicInteger(-1);
    var unboundedJob =
        PyjinnScript.createJob(
            114,
            Optional.empty(),
            new ScriptConfig.BoundCommand(
                tempDir.resolve("unbounded.pyj"),
                new String[] {"unbounded"},
                ScriptRedirect.Pair.DEFAULTS),
            """
            total = 0
            for i in range(100):
              total += i
            """,
            config,
            new SystemMessageQueue(),
            IDENTITY_MAPPINGS,
            JavaAccessPolicy.allowAll(),
            /* autoExit= */ false,
            () -> Minescript.unregisterJobForTesting(114));
    assertEquals(-1L, unboundedJob.script().maxInstructionsPerCycle());
    unboundedJob.script().atExit(unboundedExitCode::set);
    Minescript.registerJobForTesting(unboundedJob);
    unboundedJob.start();
    assertEquals(-1, unboundedExitCode.get());
    assertEquals(4950, unboundedJob.script().get("total"));
  }

  @Test
  public void multipleListenersOnNonTickNonRenderEventShareBudget(@TempDir Path tempDir)
      throws Exception {
    // Part 1: single clientbound_packet listener succeeds across 10 separate packet events.
    var okExitCode = new AtomicInteger(-1);
    var okJob =
        startPyjinnJob(
            tempDir,
            112,
            "packet_ok.pyj",
            """
            count = 0
            def on_packet(event):
              global count
              s = 0
              for i in range(10):
                s += i
              count += 1

            add_event_listener('clientbound_packet', on_packet)
            """,
            JavaAccessPolicy.allowAll(),
            /* maxInstructionsPerCycle= */ 150,
            okExitCode);

    for (int i = 1; i <= 10; ++i) {
      assertTrue(Minescript.onClientboundPacket(null, null));
      assertEquals(-1, okExitCode.get());
      assertEquals(i, okJob.script().get("count"));
    }
    okJob.requestKill();

    // Part 2: 20 clientbound_packet listeners on a single packet event share one cycle budget
    // and exit with code 2 when their combined instructions exceed the limit.
    var burstExitCode = new AtomicInteger(-1);
    var burstJob =
        startPyjinnJob(
            tempDir,
            113,
            "packet_burst.pyj",
            """
            runs = 0
            def work(event):
              global runs
              s = 0
              for i in range(10):
                s += i
              runs += 1

            for i in range(20):
              add_event_listener('clientbound_packet', work)
            """,
            JavaAccessPolicy.allowAll(),
            /* maxInstructionsPerCycle= */ 400,
            burstExitCode);

    assertEquals(-1, burstExitCode.get());
    Minescript.onClientboundPacket(null, null);

    assertEquals(2, burstExitCode.get());
    int runs = (Integer) burstJob.script().get("runs");
    assertTrue(runs > 0 && runs < 20, "Expected partial progress before limit, got runs=" + runs);
    assertFalse(Minescript.hasJobForTesting(113));
  }

  @Test
  public void auditModeContinuesExecutionAndReportsMonotonicallyIncreasingPeak(
      @TempDir Path tempDir) throws Exception {
    Path pyjDir = tempDir.resolve("system/pyj");
    Files.createDirectories(pyjDir);
    Files.writeString(pyjDir.resolve("minescript.py"), "pass\n");
    Files.writeString(
        tempDir.resolve("config.txt"),
        """
        permissions[**] = {
          "audit": true
        }
        permissions[sub/*] = {
          "max_pyjinn_instructions_per_cycle": 50
        }
        permissions[sub/strict.pyj] = {
          "audit": false
        }
        permissions[broken.pyj] = {
          "unknown_field": true
        }
        """);

    var config =
        new Config(tempDir.toString(), "config.txt", ImmutableList.of(), ImmutableSet.of());
    config.load();
    config.scriptConfig().setPyjinnImportPath(List.of(FilePattern.of(tempDir)));
    assertEquals(1, config.loadErrors().size(), () -> "Errors: " + config.loadErrors());

    // 1. Audited script inherits audit=true from [**] and limit=50 from [sub/*]:
    //    - tick 1: small work (under 50) -> no report
    //    - tick 2: 20 iterations (> 50) -> reports first peak
    //    - tick 3: 15 iterations (> 50, <= peak) -> no duplicate report
    //    - tick 4: 40 iterations (> previous peak) -> reports new higher peak
    var auditQueue = new SystemMessageQueue();
    var auditExit = new AtomicInteger(-1);
    var auditJob =
        PyjinnScript.createJob(
            120,
            Optional.empty(),
            new ScriptConfig.BoundCommand(
                tempDir.resolve("sub/audited.pyj"),
                new String[] {"sub/audited.pyj"},
                ScriptRedirect.Pair.DEFAULTS),
            """
            step = 0
            completed_steps = 0
            def on_tick(event):
              global step, completed_steps
              step += 1
              iters = 0
              if step == 1:
                iters = 1
              elif step == 2:
                iters = 20
              elif step == 3:
                iters = 15
              elif step == 4:
                iters = 40
              total = 0
              for i in range(iters):
                total += i
              completed_steps += 1

            add_event_listener('tick', on_tick)
            """,
            config,
            auditQueue,
            IDENTITY_MAPPINGS,
            /* autoExit= */ false,
            () -> Minescript.unregisterJobForTesting(120));
    auditJob.script().atExit(auditExit::set);
    Minescript.registerJobForTesting(auditJob);
    try {
      auditJob.start();
      assertEquals(-1, auditExit.get());
      // Drain any report if top-level exec happened to exceed 50 (it shouldn't, ~10 instructions).
      assertNull(auditQueue.poll());

      // Tick 1: under limit -> no report.
      Minescript.onClientWorldTick();
      assertEquals(1, auditJob.script().get("completed_steps"));
      assertNull(auditQueue.poll());

      // Tick 2: exceeds limit -> first peak reported, script still running.
      Minescript.onClientWorldTick();
      assertEquals(2, auditJob.script().get("completed_steps"));
      assertEquals(-1, auditExit.get());
      Message peak1 = auditQueue.poll();
      assertNotNull(peak1);
      assertTrue(peak1.value().contains("[max_pyjinn_instructions_per_cycle audit]"));
      assertTrue(peak1.value().contains("sub/audited.pyj"));
      assertTrue(peak1.value().contains("limit 50"));
      assertNull(auditQueue.poll());

      // Tick 3: exceeds limit with fewer iterations than tick 2 -> no new report.
      Minescript.onClientWorldTick();
      assertEquals(3, auditJob.script().get("completed_steps"));
      assertEquals(-1, auditExit.get());
      assertNull(auditQueue.poll());

      // Tick 4: exceeds previous peak -> new higher peak reported.
      Minescript.onClientWorldTick();
      assertEquals(4, auditJob.script().get("completed_steps"));
      assertEquals(-1, auditExit.get());
      Message peak2 = auditQueue.poll();
      assertNotNull(peak2);
      assertTrue(peak2.value().contains("[max_pyjinn_instructions_per_cycle audit]"));
      assertNotEquals(peak1.value(), peak2.value());
      assertNull(auditQueue.poll());
    } finally {
      auditJob.requestKill();
    }

    // 2. sub/strict.pyj overrides audit=false while inheriting limit=50 -> exits with code 2.
    var strictExit = new AtomicInteger(-1);
    var strictJob =
        PyjinnScript.createJob(
            121,
            Optional.empty(),
            new ScriptConfig.BoundCommand(
                tempDir.resolve("sub/strict.pyj"),
                new String[] {"sub/strict.pyj"},
                ScriptRedirect.Pair.DEFAULTS),
            """
            total = 0
            for i in range(50):
              total += i
            """,
            config,
            new SystemMessageQueue(),
            IDENTITY_MAPPINGS,
            /* autoExit= */ false,
            () -> Minescript.unregisterJobForTesting(121));
    strictJob.script().atExit(strictExit::set);
    Minescript.registerJobForTesting(strictJob);
    try {
      strictJob.start();
      assertEquals(2, strictExit.get());
    } finally {
      strictJob.requestKill();
    }

    // 3. Failed-closed broken.pyj never downgrades to audit mode (enforces 0 and exits with 2).
    var brokenExit = new AtomicInteger(-1);
    var brokenJob =
        PyjinnScript.createJob(
            122,
            Optional.empty(),
            new ScriptConfig.BoundCommand(
                tempDir.resolve("broken.pyj"),
                new String[] {"broken.pyj"},
                ScriptRedirect.Pair.DEFAULTS),
            "x = 1\n",
            config,
            new SystemMessageQueue(),
            IDENTITY_MAPPINGS,
            /* autoExit= */ false,
            () -> Minescript.unregisterJobForTesting(122));
    brokenJob.script().atExit(brokenExit::set);
    Minescript.registerJobForTesting(brokenJob);
    try {
      brokenJob.start();
      assertEquals(2, brokenExit.get());
    } finally {
      brokenJob.requestKill();
    }
  }

  @Test
  public void supportsSeparateMaxPyjinnGlobalInstructionsAndAuditMode(@TempDir Path tempDir)
      throws Exception {
    Path pyjDir = tempDir.resolve("system/pyj");
    Files.createDirectories(pyjDir);
    Files.writeString(pyjDir.resolve("minescript.py"), "pass\n");
    Files.writeString(
        tempDir.resolve("config.txt"),
        """
        permissions[**] = {
          "max_pyjinn_global_instructions": 500,
          "max_pyjinn_instructions_per_cycle": 50
        }
        permissions[override_cycle.pyj] = {
          "max_pyjinn_instructions_per_cycle": 200
        }
        permissions[unlimited_init.pyj] = {
          "max_pyjinn_global_instructions": -1
        }
        permissions[global_only/*] = {
          "max_pyjinn_global_instructions": 50,
          "max_pyjinn_instructions_per_cycle": -1
        }
        permissions[audited_both.pyj] = {
          "audit": true,
          "max_pyjinn_global_instructions": 40,
          "max_pyjinn_instructions_per_cycle": 50
        }
        permissions[bad_global.pyj] = {
          "max_pyjinn_global_instructions": -2
        }
        """);

    var config =
        new Config(tempDir.toString(), "config.txt", ImmutableList.of(), ImmutableSet.of());
    config.load();
    config.scriptConfig().setPyjinnImportPath(List.of(FilePattern.of(tempDir)));
    assertEquals(1, config.loadErrors().size(), () -> "Errors: " + config.loadErrors());

    // Per-field fallback: override_cycle.pyj inherits max_pyjinn_global_instructions=500 from **.
    assertEquals(
        500L,
        config.maxPyjinnGlobalInstructions(
            tempDir.resolve("override_cycle.pyj"), "override_cycle.pyj"));
    assertEquals(
        200L,
        config.maxPyjinnInstructionsPerCycle(
            tempDir.resolve("override_cycle.pyj"), "override_cycle.pyj"));
    // Explicit -1 on unlimited_init.pyj overrides **'s 500 while keeping cycle limit 50.
    assertEquals(
        -1L,
        config.maxPyjinnGlobalInstructions(
            tempDir.resolve("unlimited_init.pyj"), "unlimited_init.pyj"));
    assertEquals(
        50L,
        config.maxPyjinnInstructionsPerCycle(
            tempDir.resolve("unlimited_init.pyj"), "unlimited_init.pyj"));
    // Bad value fails closed to 0 for both global and per-cycle.
    assertEquals(
        0L,
        config.maxPyjinnGlobalInstructions(tempDir.resolve("bad_global.pyj"), "bad_global.pyj"));
    assertEquals(
        0L,
        config.maxPyjinnInstructionsPerCycle(tempDir.resolve("bad_global.pyj"), "bad_global.pyj"));

    // 1. Heavy global init (< 500) succeeds under **, while tick callback (> 50) exits with 2.
    var heavyInitExit = new AtomicInteger(-1);
    var heavyInitJob =
        PyjinnScript.createJob(
            130,
            Optional.empty(),
            new ScriptConfig.BoundCommand(
                tempDir.resolve("heavy_init.pyj"),
                new String[] {"heavy_init.pyj"},
                ScriptRedirect.Pair.DEFAULTS),
            """
            init_sum = 0
            for i in range(25):
              init_sum += i

            def on_tick(event):
              s = 0
              for i in range(25):
                s += i

            add_event_listener('tick', on_tick)
            """,
            config,
            new SystemMessageQueue(),
            IDENTITY_MAPPINGS,
            /* autoExit= */ false,
            () -> Minescript.unregisterJobForTesting(130));
    heavyInitJob.script().atExit(heavyInitExit::set);
    Minescript.registerJobForTesting(heavyInitJob);
    try {
      heavyInitJob.start();
      assertEquals(-1, heavyInitExit.get());
      assertEquals(300, heavyInitJob.script().get("init_sum"));
      assertEquals(500L, heavyInitJob.script().maxGlobalInstructions());
      assertEquals(50L, heavyInitJob.script().maxInstructionsPerCycle());

      Minescript.onClientWorldTick();
      assertEquals(2, heavyInitExit.get());
    } finally {
      heavyInitJob.requestKill();
    }

    // 2. global_only/script.pyj: small init succeeds and heavy callback succeeds (cycle = -1),
    //    while heavy global init exits with 2.
    var globalOnlyOkExit = new AtomicInteger(-1);
    var globalOnlyOkJob =
        PyjinnScript.createJob(
            131,
            Optional.empty(),
            new ScriptConfig.BoundCommand(
                tempDir.resolve("global_only/ok.pyj"),
                new String[] {"global_only/ok.pyj"},
                ScriptRedirect.Pair.DEFAULTS),
            """
            tick_sum = 0
            def on_tick(event):
              global tick_sum
              for i in range(40):
                tick_sum += i

            add_event_listener('tick', on_tick)
            """,
            config,
            new SystemMessageQueue(),
            IDENTITY_MAPPINGS,
            /* autoExit= */ false,
            () -> Minescript.unregisterJobForTesting(131));
    globalOnlyOkJob.script().atExit(globalOnlyOkExit::set);
    Minescript.registerJobForTesting(globalOnlyOkJob);
    try {
      globalOnlyOkJob.start();
      assertEquals(-1, globalOnlyOkExit.get());
      Minescript.onClientWorldTick();
      assertEquals(-1, globalOnlyOkExit.get());
      assertEquals(780, globalOnlyOkJob.script().get("tick_sum"));
    } finally {
      globalOnlyOkJob.requestKill();
    }

    var globalOnlyExceedExit = new AtomicInteger(-1);
    var globalOnlyExceedJob =
        PyjinnScript.createJob(
            132,
            Optional.empty(),
            new ScriptConfig.BoundCommand(
                tempDir.resolve("global_only/exceed.pyj"),
                new String[] {"global_only/exceed.pyj"},
                ScriptRedirect.Pair.DEFAULTS),
            """
            s = 0
            for i in range(40):
              s += i
            """,
            config,
            new SystemMessageQueue(),
            IDENTITY_MAPPINGS,
            /* autoExit= */ false,
            () -> Minescript.unregisterJobForTesting(132));
    globalOnlyExceedJob.script().atExit(globalOnlyExceedExit::set);
    Minescript.registerJobForTesting(globalOnlyExceedJob);
    try {
      globalOnlyExceedJob.start();
      assertEquals(2, globalOnlyExceedExit.get());
    } finally {
      globalOnlyExceedJob.requestKill();
    }

    // 3. Audit mode tracks global and per-cycle peaks independently: even when global peak > tick
    //    peak, both are reported with their respective config field names.
    var auditQueue = new SystemMessageQueue();
    var auditExit = new AtomicInteger(-1);
    var auditJob =
        PyjinnScript.createJob(
            133,
            Optional.empty(),
            new ScriptConfig.BoundCommand(
                tempDir.resolve("audited_both.pyj"),
                new String[] {"audited_both.pyj"},
                ScriptRedirect.Pair.DEFAULTS),
            """
            init_sum = 0
            for i in range(30):
              init_sum += i

            tick_sum = 0
            def on_tick(event):
              global tick_sum
              for i in range(15):
                tick_sum += i

            add_event_listener('tick', on_tick)
            """,
            config,
            auditQueue,
            IDENTITY_MAPPINGS,
            /* autoExit= */ false,
            () -> Minescript.unregisterJobForTesting(133));
    auditJob.script().atExit(auditExit::set);
    Minescript.registerJobForTesting(auditJob);
    try {
      auditJob.start();
      assertEquals(-1, auditExit.get());
      assertEquals(435, auditJob.script().get("init_sum"));
      Message globalAudit = auditQueue.poll();
      assertNotNull(globalAudit);
      assertTrue(
          globalAudit.value().contains("[max_pyjinn_global_instructions audit]"),
          () -> "Got: " + globalAudit.value());
      assertTrue(globalAudit.value().contains("limit 40"));
      assertTrue(globalAudit.value().contains("\\\"max_pyjinn_global_instructions\\\":"));
      assertNull(auditQueue.poll());

      Minescript.onClientWorldTick();
      assertEquals(-1, auditExit.get());
      assertEquals(105, auditJob.script().get("tick_sum"));
      Message cycleAudit = auditQueue.poll();
      assertNotNull(cycleAudit);
      assertTrue(
          cycleAudit.value().contains("[max_pyjinn_instructions_per_cycle audit]"),
          () -> "Got: " + cycleAudit.value());
      assertTrue(cycleAudit.value().contains("limit 50"));
      assertTrue(cycleAudit.value().contains("\\\"max_pyjinn_instructions_per_cycle\\\":"));
      assertNull(auditQueue.poll());
    } finally {
      auditJob.requestKill();
    }
  }
}
