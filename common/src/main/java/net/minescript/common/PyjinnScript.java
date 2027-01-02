// SPDX-FileCopyrightText: © 2022-2027 Greg Christiana <maxuser@minescript.net>
// SPDX-License-Identifier: GPL-3.0-only

package net.minescript.common;

import com.google.common.collect.ImmutableList;
import com.google.gson.JsonElement;
import java.nio.file.Path;
import java.nio.file.Paths;
import java.time.Duration;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Optional;
import java.util.concurrent.ConcurrentHashMap;
import java.util.stream.Collectors;
import net.minescript.common.mappings.NameMappings;
import org.apache.logging.log4j.LogManager;
import org.apache.logging.log4j.Logger;
import org.pyjinn.interpreter.JavaAccessPolicy;
import org.pyjinn.interpreter.Script;
import org.pyjinn.parser.PyjinnParser;

public class PyjinnScript {
  private static final Logger LOGGER = LogManager.getLogger();

  private static final Script.PyjDict gameGlobalDict =
      new Script.PyjDict(new ConcurrentHashMap<>());

  private PyjinnScript() {}

  // TODO(maxuser): Merge PyjinnTask into PyjinnJob.
  private static class PyjinnTask implements Task {
    private final Map<Long, Callback> callbackMap = new HashMap<>();
    private final SystemMessageQueue systemMessageQueue;
    private final PermissionsConfig.InstructionLimitPolicy instructionLimitPolicy;
    private final PermissionsConfig.TimeLimitPolicy timeLimitPolicy;

    public record Callback(Script.Environment env, Script.Function function) {}

    public PyjinnTask(
        SystemMessageQueue systemMessageQueue,
        PermissionsConfig.InstructionLimitPolicy instructionLimitPolicy,
        PermissionsConfig.TimeLimitPolicy timeLimitPolicy) {
      this.systemMessageQueue = systemMessageQueue;
      this.instructionLimitPolicy =
          Objects.requireNonNull(instructionLimitPolicy, "instructionLimitPolicy");
      this.timeLimitPolicy = Objects.requireNonNull(timeLimitPolicy, "timeLimitPolicy");
    }

    // TODO(maxuser): Does Task::run make sense for Pyjinn script jobs?
    @Override
    public int run(ScriptConfig.BoundCommand command, JobControl jobControl) {
      return 0;
    }

    /**
     * Sends a return value to the given script function call. Returns true if response succeeds.
     */
    @Override
    public boolean sendResponse(long functionCallId, ScriptValue scriptValue, boolean finalReply) {
      var callback = callbackMap.get(functionCallId);
      if (callback == null) {
        LOGGER.error("No callback found in Pyjinn task for function call {}", functionCallId);
        return false;
      }
      var script = callback.env.script();
      try {
        Minescript.runPyjinnCallback(
            script,
            instructionLimitPolicy,
            timeLimitPolicy,
            () -> callback.function.call(callback.env, scriptValue.get()));
      } catch (Exception e) {
        ScriptExceptionHandler.reportException(systemMessageQueue, e);
        if (ScriptExceptionHandler.containsTimeLimitExceeded(e)) {
          script.exit(3);
        } else if (ScriptExceptionHandler.containsInstructionLimitExceeded(e)) {
          script.exit(2);
        } else if (ScriptExceptionHandler.containsJavaAccessDenied(e)) {
          script.exit(1);
        }
      }
      return true;
    }

    /** Sends an exception to the given script function call. Returns true if response succeeds. */
    @Override
    public boolean sendException(long functionCallId, Exception exception) {
      if (exception instanceof RuntimeException runtimeException) {
        throw runtimeException;
      } else {
        throw new RuntimeException(exception);
      }
    }
  }

  static class PyjinnJob extends Job {
    private static final long ASYNC_FCALL_START_ID = 1000L;

    private final Script script;
    private final PyjinnTask task;
    private final boolean autoExit;
    private long nextFcallId = ASYNC_FCALL_START_ID;
    private boolean isRunningScriptGlobals = false;
    private boolean hasPendingCallbacksAfterExec = false;
    private boolean handlingExit = false;

    public PyjinnJob(
        int jobId,
        Optional<Integer> parentJobId,
        ScriptConfig.BoundCommand command,
        PyjinnTask task,
        Script script,
        Config config,
        SystemMessageQueue systemMessageQueue,
        boolean autoExit,
        Runnable doneCallback) {
      super(
          jobId,
          parentJobId,
          command,
          task,
          config,
          systemMessageQueue,
          Minescript::processMessage,
          doneCallback);
      this.task = task;
      this.script = script;
      this.autoExit = autoExit;
    }

    Script script() {
      return script;
    }

    PermissionsConfig.InstructionLimitPolicy instructionLimitPolicy() {
      return task.instructionLimitPolicy;
    }

    PermissionsConfig.TimeLimitPolicy timeLimitPolicy() {
      return task.timeLimitPolicy;
    }

    @Override
    protected void start() {
      setState(JobState.RUNNING);

      try {
        isRunningScriptGlobals = true;
        script.exec();
        isRunningScriptGlobals = false;
        hasPendingCallbacksAfterExec = !task.callbackMap.isEmpty();
      } catch (Exception e) {
        isRunningScriptGlobals = false;
        ScriptExceptionHandler.reportException(systemMessageQueue, e);
        if (ScriptExceptionHandler.containsTimeLimitExceeded(e)) {
          script.exit(3);
        } else if (ScriptExceptionHandler.containsInstructionLimitExceeded(e)) {
          script.exit(2);
        } else {
          script.exit(1);
        }
        return;
      }

      if (autoExit && !hasPendingCallbacksAfterExec) {
        script.exit(0);
      }
    }

    private void atExit(Integer exitCode) {
      // Ensure that atExit is called at most once.
      if (handlingExit) {
        return;
      }
      try {
        handlingExit = true;
        if (exitCode != null && exitCode.intValue() != 0) {
          // Don't print messages on exit of a child job because it's managed by its parent.
          if (parentJobId().isEmpty()) {
            systemMessageQueue.logUserError(
                jobSummaryWithStatus("Exited with error code " + exitCode));
          }
        } else if (hasPendingCallbacksAfterExec) {
          // Log an info message about the script exits successfully only if the task had pending
          // callbacks immediately after running all global statements.
          if (state() != JobState.KILLED) {
            setState(JobState.DONE);
          }
          // Don't print messages on exit of a child job because it's managed by its parent.
          if (parentJobId().isEmpty()) {
            systemMessageQueue.logUserInfo(toString());
          }
        }
      } finally {
        close();
      }
    }

    @Override
    public void requestKill() {
      super.requestKill();
      script.exit(128);
    }

    @Override
    protected void onClose() {
      // Nothing special to do when closing the Pyjinn job.
    }
  }

  public static PyjinnJob createJob(
      int jobId,
      Optional<Integer> parentJobId,
      ScriptConfig.BoundCommand boundCommand,
      String scriptCode,
      Config config,
      SystemMessageQueue systemMessageQueue,
      NameMappings nameMappings,
      boolean autoExit,
      Runnable doneCallback)
      throws Exception {
    String fallbackName = boundCommand.command().length > 0 ? boundCommand.command()[0] : "<stdin>";
    var accessPolicy =
        config
            .permissionsConfig()
            .createJavaAccessPolicyForScript(
                boundCommand.scriptPath(), fallbackName, systemMessageQueue);
    var eventAccessPolicy =
        config
            .permissionsConfig()
            .createEventAccessPolicyForScript(
                boundCommand.scriptPath(), fallbackName, systemMessageQueue);
    return createJob(
        jobId,
        parentJobId,
        boundCommand,
        scriptCode,
        config,
        systemMessageQueue,
        nameMappings,
        accessPolicy,
        eventAccessPolicy,
        autoExit,
        doneCallback);
  }

  public static PyjinnJob createJob(
      int jobId,
      Optional<Integer> parentJobId,
      ScriptConfig.BoundCommand boundCommand,
      String scriptCode,
      Config config,
      SystemMessageQueue systemMessageQueue,
      NameMappings nameMappings,
      JavaAccessPolicy accessPolicy,
      boolean autoExit,
      Runnable doneCallback)
      throws Exception {
    String fallbackName =
        boundCommand.command().length > 0 ? boundCommand.command()[0] : "<stdin>";
    var eventAccessPolicy =
        config
            .permissionsConfig()
            .createEventAccessPolicyForScript(
                boundCommand.scriptPath(), fallbackName, systemMessageQueue);
    return createJob(
        jobId,
        parentJobId,
        boundCommand,
        scriptCode,
        config,
        systemMessageQueue,
        nameMappings,
        accessPolicy,
        eventAccessPolicy,
        autoExit,
        doneCallback);
  }

  public static PyjinnJob createJob(
      int jobId,
      Optional<Integer> parentJobId,
      ScriptConfig.BoundCommand boundCommand,
      String scriptCode,
      Config config,
      SystemMessageQueue systemMessageQueue,
      NameMappings nameMappings,
      JavaAccessPolicy accessPolicy,
      PermissionsConfig.EventAccessPolicy eventAccessPolicy,
      boolean autoExit,
      Runnable doneCallback)
      throws Exception {
    String fallbackName =
        boundCommand.command().length > 0 ? boundCommand.command()[0] : "<stdin>";
    var instructionLimitPolicy =
        config
            .permissionsConfig()
            .createInstructionLimitPolicyForScript(
                boundCommand.scriptPath(), fallbackName, systemMessageQueue);
    var timeLimitPolicy =
        config
            .permissionsConfig()
            .createTimeLimitPolicyForScript(
                boundCommand.scriptPath(), fallbackName, systemMessageQueue);
    return createJob(
        jobId,
        parentJobId,
        boundCommand,
        scriptCode,
        config,
        systemMessageQueue,
        nameMappings,
        accessPolicy,
        eventAccessPolicy,
        instructionLimitPolicy,
        timeLimitPolicy,
        autoExit,
        doneCallback);
  }

  public static PyjinnJob createJob(
      int jobId,
      Optional<Integer> parentJobId,
      ScriptConfig.BoundCommand boundCommand,
      String scriptCode,
      Config config,
      SystemMessageQueue systemMessageQueue,
      NameMappings nameMappings,
      JavaAccessPolicy accessPolicy,
      long maxInstructionsPerCycle,
      boolean autoExit,
      Runnable doneCallback)
      throws Exception {
    String fallbackName =
        boundCommand.command().length > 0 ? boundCommand.command()[0] : "<stdin>";
    var eventAccessPolicy =
        config
            .permissionsConfig()
            .createEventAccessPolicyForScript(
                boundCommand.scriptPath(), fallbackName, systemMessageQueue);
    return createJob(
        jobId,
        parentJobId,
        boundCommand,
        scriptCode,
        config,
        systemMessageQueue,
        nameMappings,
        accessPolicy,
        eventAccessPolicy,
        PermissionsConfig.InstructionLimitPolicy.enforcing(maxInstructionsPerCycle),
        PermissionsConfig.TimeLimitPolicy.unlimited(),
        autoExit,
        doneCallback);
  }

  public static PyjinnJob createJob(
      int jobId,
      Optional<Integer> parentJobId,
      ScriptConfig.BoundCommand boundCommand,
      String scriptCode,
      Config config,
      SystemMessageQueue systemMessageQueue,
      NameMappings nameMappings,
      JavaAccessPolicy accessPolicy,
      Duration maxTimePerCycle,
      boolean autoExit,
      Runnable doneCallback)
      throws Exception {
    String fallbackName =
        boundCommand.command().length > 0 ? boundCommand.command()[0] : "<stdin>";
    var eventAccessPolicy =
        config
            .permissionsConfig()
            .createEventAccessPolicyForScript(
                boundCommand.scriptPath(), fallbackName, systemMessageQueue);
    return createJob(
        jobId,
        parentJobId,
        boundCommand,
        scriptCode,
        config,
        systemMessageQueue,
        nameMappings,
        accessPolicy,
        eventAccessPolicy,
        PermissionsConfig.InstructionLimitPolicy.unlimited(),
        PermissionsConfig.TimeLimitPolicy.enforcing(maxTimePerCycle),
        autoExit,
        doneCallback);
  }

  public static PyjinnJob createJob(
      int jobId,
      Optional<Integer> parentJobId,
      ScriptConfig.BoundCommand boundCommand,
      String scriptCode,
      Config config,
      SystemMessageQueue systemMessageQueue,
      NameMappings nameMappings,
      JavaAccessPolicy accessPolicy,
      PermissionsConfig.EventAccessPolicy eventAccessPolicy,
      long maxInstructionsPerCycle,
      boolean autoExit,
      Runnable doneCallback)
      throws Exception {
    return createJob(
        jobId,
        parentJobId,
        boundCommand,
        scriptCode,
        config,
        systemMessageQueue,
        nameMappings,
        accessPolicy,
        eventAccessPolicy,
        PermissionsConfig.InstructionLimitPolicy.enforcing(maxInstructionsPerCycle),
        PermissionsConfig.TimeLimitPolicy.unlimited(),
        autoExit,
        doneCallback);
  }

  public static PyjinnJob createJob(
      int jobId,
      Optional<Integer> parentJobId,
      ScriptConfig.BoundCommand boundCommand,
      String scriptCode,
      Config config,
      SystemMessageQueue systemMessageQueue,
      NameMappings nameMappings,
      JavaAccessPolicy accessPolicy,
      PermissionsConfig.EventAccessPolicy eventAccessPolicy,
      PermissionsConfig.InstructionLimitPolicy instructionLimitPolicy,
      boolean autoExit,
      Runnable doneCallback)
      throws Exception {
    return createJob(
        jobId,
        parentJobId,
        boundCommand,
        scriptCode,
        config,
        systemMessageQueue,
        nameMappings,
        accessPolicy,
        eventAccessPolicy,
        instructionLimitPolicy,
        PermissionsConfig.TimeLimitPolicy.unlimited(),
        autoExit,
        doneCallback);
  }

  public static PyjinnJob createJob(
      int jobId,
      Optional<Integer> parentJobId,
      ScriptConfig.BoundCommand boundCommand,
      String scriptCode,
      Config config,
      SystemMessageQueue systemMessageQueue,
      NameMappings nameMappings,
      JavaAccessPolicy accessPolicy,
      PermissionsConfig.EventAccessPolicy eventAccessPolicy,
      PermissionsConfig.InstructionLimitPolicy instructionLimitPolicy,
      PermissionsConfig.TimeLimitPolicy timeLimitPolicy,
      boolean autoExit,
      Runnable doneCallback)
      throws Exception {
    var script =
        loadScript(
            boundCommand.command(),
            scriptCode,
            config.scriptConfig().pyjinnImportPath(),
            nameMappings,
            accessPolicy,
            eventAccessPolicy,
            instructionLimitPolicy,
            timeLimitPolicy);
    var job =
        new PyjinnJob(
            jobId,
            parentJobId,
            boundCommand,
            new PyjinnTask(systemMessageQueue, instructionLimitPolicy, timeLimitPolicy),
            script,
            config,
            systemMessageQueue,
            autoExit,
            doneCallback);

    script.vars.__setitem__("job", job);
    script.vars.__setitem__("game", gameGlobalDict);
    script.redirectStdout(job::processStdout);
    script.redirectStderr(job::processStderr);
    script.atExit(job::atExit);

    return job;
  }

  private record MinescriptModuleHandler(
      ImmutableList<FilePattern> pyjinnImportPath,
      PermissionsConfig.EventAccessPolicy eventAccessPolicy)
      implements Script.ModuleHandler {
    @Override
    public void onParseImport(Script.Module module, Script.Import importModules) {
      for (var importedModule : importModules.modules()) {
        switch (importedModule.name()) {
          case "minescript":
          case "system.pyj.minescript":
            module.globals().set("__has_explicit_minescript_import__", true);
            return;
        }
      }
    }

    @Override
    public void onParseImport(Script.Module module, Script.ImportFrom fromModule) {
      switch (fromModule.module()) {
        case "minescript":
        case "system.pyj.minescript":
          module.globals().set("__has_explicit_minescript_import__", true);
          return;
      }
    }

    private static Path minescriptDir = Paths.get("minescript");

    @Override
    public Path getModulePath(String name) {
      Path relativeImportPath = Script.ModuleHandler.super.getModulePath(name);
      for (FilePattern dir : pyjinnImportPath) {
        Optional<Path> resolvedPath =
            FilePattern.of(minescriptDir).and(dir).and(relativeImportPath).resolvePath();
        if (resolvedPath.isPresent()) {
          Path path = resolvedPath.get();
          LOGGER.info("Resolved import of {} to {}", name, path);
          return path;
        }
      }
      throw new IllegalArgumentException(
          "No module named '%s' (%s) found in import dirs: %s"
              .formatted(name, relativeImportPath, pyjinnImportPath));
    }

    @Override
    public void onCompileModule(Script.Module module) {
      addMinescriptBuiltins(module);
    }

    private void addMinescriptBuiltins(Script.Module module) {
      LOGGER.info("Running Minescript module handler for Pyjinn module: {}", module.name());
      // The canonical module name is the filename relative to the Minecraft dir without the ".py"
      // extension and dir separators replaced with dots.
      if (module.name().equals("minescript.system.pyj.minescript")) {
        LOGGER.info("Adding built-in functions to Minescript Pyjinn module");
        module.globals().set("add_event_listener", new AddEventListener(eventAccessPolicy));
        module.globals().set("remove_event_listener", new RemoveEventListener());
      } else if (module.name().equals("__main__")
          && !(Boolean) module.globals().vars().get("__has_explicit_minescript_import__", false)) {
        LOGGER.info("Adding implicit import of Minescript Pyjinn module");
        module
            .globals()
            .globalStatements()
            .add(
                0,
                new Script.ImportFrom(
                    -1,
                    "system.pyj.minescript",
                    List.of(new Script.ImportName("*", Optional.empty()))));
        module.globals().set("add_event_listener", new AddEventListener(eventAccessPolicy));
        module.globals().set("remove_event_listener", new RemoveEventListener());
      }
    }
  }

  public static Script loadScript(
      String[] argv,
      String scriptCode,
      ImmutableList<FilePattern> pyjinnImportPath,
      NameMappings nameMappings)
      throws Exception {
    return loadScript(
        argv, scriptCode, pyjinnImportPath, nameMappings, JavaAccessPolicy.allowAll());
  }

  public static Script loadScript(
      String[] argv,
      String scriptCode,
      ImmutableList<FilePattern> pyjinnImportPath,
      NameMappings nameMappings,
      JavaAccessPolicy accessPolicy)
      throws Exception {
    return loadScript(
        argv,
        scriptCode,
        pyjinnImportPath,
        nameMappings,
        accessPolicy,
        Script.UNLIMITED_INSTRUCTIONS);
  }

  public static Script loadScript(
      String[] argv,
      String scriptCode,
      ImmutableList<FilePattern> pyjinnImportPath,
      NameMappings nameMappings,
      JavaAccessPolicy accessPolicy,
      long maxInstructionsPerCycle)
      throws Exception {
    return loadScript(
        argv,
        scriptCode,
        pyjinnImportPath,
        nameMappings,
        accessPolicy,
        PermissionsConfig.EventAccessPolicy.allowAll(),
        maxInstructionsPerCycle);
  }

  public static Script loadScript(
      String[] argv,
      String scriptCode,
      ImmutableList<FilePattern> pyjinnImportPath,
      NameMappings nameMappings,
      JavaAccessPolicy accessPolicy,
      PermissionsConfig.EventAccessPolicy eventAccessPolicy,
      long maxInstructionsPerCycle)
      throws Exception {
    return loadScript(
        argv,
        scriptCode,
        pyjinnImportPath,
        nameMappings,
        accessPolicy,
        eventAccessPolicy,
        PermissionsConfig.InstructionLimitPolicy.enforcing(maxInstructionsPerCycle));
  }

  public static Script loadScript(
      String[] argv,
      String scriptCode,
      ImmutableList<FilePattern> pyjinnImportPath,
      NameMappings nameMappings,
      JavaAccessPolicy accessPolicy,
      PermissionsConfig.EventAccessPolicy eventAccessPolicy,
      PermissionsConfig.InstructionLimitPolicy instructionLimitPolicy)
      throws Exception {
    return loadScript(
        argv,
        scriptCode,
        pyjinnImportPath,
        nameMappings,
        accessPolicy,
        eventAccessPolicy,
        instructionLimitPolicy,
        PermissionsConfig.TimeLimitPolicy.unlimited());
  }

  public static Script loadScript(
      String[] argv,
      String scriptCode,
      ImmutableList<FilePattern> pyjinnImportPath,
      NameMappings nameMappings,
      JavaAccessPolicy accessPolicy,
      PermissionsConfig.EventAccessPolicy eventAccessPolicy,
      PermissionsConfig.InstructionLimitPolicy instructionLimitPolicy,
      PermissionsConfig.TimeLimitPolicy timeLimitPolicy)
      throws Exception {
    final String scriptFilename;
    if (argv[0].toLowerCase().endsWith(".pyj")) {
      scriptFilename = argv[0];
    } else {
      scriptFilename = argv[0] + ".pyj";
    }

    var moduleHandler =
        new MinescriptModuleHandler(
            pyjinnImportPath, Objects.requireNonNull(eventAccessPolicy, "eventAccessPolicy"));
    var scriptBuilder =
        Script.builder()
            .filename(scriptFilename)
            .classLoader(PyjinnScript.class.getClassLoader())
            .moduleHandler(moduleHandler)
            .toRuntimeClassName(nameMappings::getRuntimeClassName)
            .toPrettyClassName(nameMappings::getPrettyClassName)
            .toRuntimeFieldName(nameMappings::getRuntimeFieldName)
            .toRuntimeMethodNames(nameMappings::getRuntimeMethodNames)
            .accessPolicy(accessPolicy);
    PermissionsConfig.applyExecutionLimits(scriptBuilder, instructionLimitPolicy, timeLimitPolicy);
    var script = scriptBuilder.build();

    script.vars.__setitem__("sys_version", Script.versionInfo().toString());
    script.vars.__setitem__("sys_argv", argv);

    // When a script is created for a PyjinnJob, the script's stdout and stderr will be redirected
    // to the chat. But by default, log the output in case this script isn't running within a
    // PyjinnJob.
    script.redirectStdout(s -> LOGGER.info("[{} stdout] {}", scriptFilename, s));
    script.redirectStderr(s -> LOGGER.info("[{} stderr] {}", scriptFilename, s));
    script.setZombieCallbackHandler(
        (String zombieScriptName, String callable, int count) -> {
          if (count == 1 || count % 10000 == 0) {
            LOGGER.warn(
                "[zombie callback] Invocation of {} (count: {}) defined in script that already"
                    + " exited: {}",
                callable,
                count,
                zombieScriptName);
          }
        });

    JsonElement scriptAst = PyjinnParser.parse(scriptFilename, scriptCode);
    script.compile(scriptAst, scriptFilename);
    return script;
  }

  public static class AddEventListener implements Script.Function {
    private final PermissionsConfig.EventAccessPolicy eventAccessPolicy;

    public AddEventListener() {
      this(PermissionsConfig.EventAccessPolicy.allowAll());
    }

    public AddEventListener(PermissionsConfig.EventAccessPolicy eventAccessPolicy) {
      this.eventAccessPolicy = Objects.requireNonNull(eventAccessPolicy, "eventAccessPolicy");
    }

    @Override
    public Object call(Script.Environment env, Object... params) {
      expectMinParams(params, 2);
      expectMaxParams(params, 3);
      if (!(params[0] instanceof String eventName)) {
        throw new IllegalArgumentException(
            "Expected first param to add_event_listener to be string (event type) but got "
                + params[0].toString());
      }

      // Interpret "render" as a shorthand for "render_after_main".
      if ("render".equals(eventName)) {
        eventName = "render_after_main";
      }

      if (!Minescript.isKnownEventName(eventName)) {
        throw new IllegalArgumentException(
            "Unsupported event type: \"%s\". Must be one of: %s"
                .formatted(
                    eventName,
                    Minescript.STATIC_EVENT_NAMES.stream()
                        .map(s -> '"' + s + '"')
                        .sorted()
                        .collect(Collectors.joining(", "))));
      }

      eventAccessPolicy.checkAllowed(eventName);

      var kwargs =
          (params.length > 2 && params[2] instanceof Script.KeywordArgs ka)
              ? ka
              : new Script.KeywordArgs();

      try {
        Script script = env.script();
        var job = (PyjinnJob) script.vars.__getitem__("job");
        long listenerId = job.nextFcallId++;

        // registerEventListener() and startEventListener() were split to accomodate the semantics
        // of externally executed (Python) scripts, because the "register" call was to return a
        // handle to the calling script to refer to the listener while the "start" has no return
        // value (Minescript::runExternalScriptFunction returns Optional.empty()) to indicate that
        // it's an async operation that will return value(s) at a later time.

        if (params[1] instanceof Script.Function callback) {
          job.task.callbackMap.put(listenerId, new PyjinnTask.Callback(env, callback));
          Minescript.registerEventListener(job, listenerId, eventName, kwargs);
          Minescript.startEventListener(job, listenerId, eventName, listenerId);
        } else {
          throw new IllegalArgumentException(
              "Expected second param to `add_event_listener` to be callable but got %s"
                  .formatted(params[1]));
        }
        return listenerId;
      } catch (Exception e) {
        throw new RuntimeException(e);
      }
    }
  }

  public static class RemoveEventListener implements Script.Function {
    @Override
    public Object call(Script.Environment env, Object... params) {
      expectNumParams(params, 1);
      if (params[0] instanceof Number listenerNum) {
        try {
          Script script = env.script();
          var job = (PyjinnJob) script.vars.__getitem__("job");
          Long listenerId = listenerNum.longValue();
          job.cancelOperation(listenerId);
          var removedListener = job.task.callbackMap.remove(listenerId);
          if (removedListener != null) {
            // If this is the last listener being removed and the job is no longer running global
            // statements, then kill the job.
            if (job.autoExit && job.task.callbackMap.isEmpty() && !job.isRunningScriptGlobals) {
              script.exit(0);
            }
            return true;
          } else {
            return false;
          }
        } catch (Exception e) {
          throw new RuntimeException(e);
        }
      } else {
        throw new IllegalArgumentException(
            "Expected param to `remove_event_listener` to be java.lang.Long but got %s"
                .formatted(params[0]));
      }
    }
  }
}
