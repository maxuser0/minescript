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
import java.util.Optional;
import java.util.Set;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicReference;
import net.minescript.common.mappings.NameMappings;
import net.minescript.common.mappings.NoNameMappings;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.pyjinn.interpreter.JavaAccessDeniedException;
import org.pyjinn.interpreter.JavaAccessPolicy;
import org.pyjinn.interpreter.JavaAccessRules;

public class PythonJavaAccessTest {
  private static final AtomicBoolean CLINIT_RAN = new AtomicBoolean(false);

  public static class ClinitProbe {
    static {
      CLINIT_RAN.set(true);
    }
  }

  public static class SampleFields {
    public int allowedField = 11;
    public int deniedField = 22;
  }

  private static Config newConfig(Path tempDir) {
    return new Config(tempDir.toString(), "config.txt", ImmutableList.of(), ImmutableSet.of());
  }

  private static ResourceTracker<Object> newTracker(Path tempDir) {
    return new ResourceTracker<>(Object.class, /* jobId= */ 1, newConfig(tempDir));
  }

  @Test
  public void gatesClassConstructorMethodFieldToStringNamesAndArray(@TempDir Path tempDir)
      throws Exception {
    var objects = newTracker(tempDir);
    var mappings = new NoNameMappings();
    var policy =
        JavaAccessRules.builder()
            .parse(
                List.of(
                        "deny all",
                        "let_script_catch_denials false",
                        "allow java.lang.Math::abs",
                        "allow java.lang.Math::PI",
                        "allow java.lang.StringBuilder::new",
                        "allow java.lang.StringBuilder::length",
                        "allow java.util.List::get",
                        "allow " + SampleFields.class.getName() + "::allowedField")
                    .stream())
            .build();

    // java_class: allowed vs denied (and denied class must NOT run static initializer)
    long mathClassId =
        Minescript.javaClass(
                objects,
                mappings,
                policy,
                new ScriptFunctionCall.ArgList("java_class", List.of("java.lang.Math")))
            .getAsLong();
    assertSame(Math.class, objects.getById(mathClassId));

    assertThrows(
        JavaAccessDeniedException.class,
        () ->
            Minescript.javaClass(
                objects,
                mappings,
                policy,
                new ScriptFunctionCall.ArgList("java_class", List.of(ClinitProbe.class.getName()))));
    assertFalse(CLINIT_RAN.get(), "Denied class must not be loaded or initialized");

    // java_new_instance: allowed StringBuilder::new vs denied ArrayList::new
    long sbCtorId = objects.retain(new Minescript.ClassConstructor(StringBuilder.class));
    long argHello = objects.retain("abc");
    long sbId =
        Minescript.javaNewInstance(
                objects,
                mappings,
                policy,
                new ScriptFunctionCall.ArgList("java_new_instance", List.of(sbCtorId, argHello)))
            .getAsLong();
    assertEquals("abc", objects.getById(sbId).toString());

    long listCtorId = objects.retain(new Minescript.ClassConstructor(ArrayList.class));
    assertThrows(
        JavaAccessDeniedException.class,
        () ->
            Minescript.javaNewInstance(
                objects,
                mappings,
                policy,
                new ScriptFunctionCall.ArgList("java_new_instance", List.of(listCtorId))));

    // java_call_method: static allowed (Math::abs) vs denied (Math::max)
    long absMember =
        Minescript.javaMember(
                objects,
                new ScriptFunctionCall.ArgList("java_member", List.of(mathClassId, "abs")))
            .getAsLong();
    long negFive = objects.retain(-5);
    long absResult =
        Minescript.javaCallMethod(
                objects,
                mappings,
                policy,
                new ScriptFunctionCall.ArgList("java_call_method", List.of(0L, absMember, negFive)))
            .getAsLong();
    assertEquals(5, objects.getById(absResult));

    long maxMember =
        Minescript.javaMember(
                objects,
                new ScriptFunctionCall.ArgList("java_member", List.of(mathClassId, "max")))
            .getAsLong();
    long two = objects.retain(2);
    assertThrows(
        JavaAccessDeniedException.class,
        () ->
            Minescript.javaCallMethod(
                objects,
                mappings,
                policy,
                new ScriptFunctionCall.ArgList(
                    "java_call_method", List.of(0L, maxMember, negFive, two))));

    // java_call_method: instance allowed (StringBuilder::length) vs denied (StringBuilder::append)
    long lenMember =
        Minescript.javaMember(
                objects,
                new ScriptFunctionCall.ArgList("java_member", List.of(sbId, "length", true)))
            .getAsLong();
    long lenResult =
        Minescript.javaCallMethod(
                objects,
                mappings,
                policy,
                new ScriptFunctionCall.ArgList("java_call_method", List.of(sbId, lenMember)))
            .getAsLong();
    assertEquals(3, objects.getById(lenResult));

    long appendMember =
        Minescript.javaMember(
                objects,
                new ScriptFunctionCall.ArgList("java_member", List.of(sbId, "append", true)))
            .getAsLong();
    assertThrows(
        JavaAccessDeniedException.class,
        () ->
            Minescript.javaCallMethod(
                objects,
                mappings,
                policy,
                new ScriptFunctionCall.ArgList(
                    "java_call_method", List.of(sbId, appendMember, argHello))));

    // Interface-allowed method (java.util.List::get) on internal subclass (ImmutableCollections$ListN)
    // works with java_field_names(..., of_instance=true) and java_call_method.
    long immutableListId = objects.retain(List.of("first", "second"));
    assertDoesNotThrow(
        () ->
            Minescript.javaFieldNames(
                objects,
                mappings,
                policy,
                new ScriptFunctionCall.ArgList(
                    "java_field_names", List.of(immutableListId, true))));
    long getMember =
        Minescript.javaMember(
                objects,
                new ScriptFunctionCall.ArgList("java_member", List.of(immutableListId, "get", true)))
            .getAsLong();
    long zero = objects.retain(0);
    long firstElem =
        Minescript.javaCallMethod(
                objects,
                mappings,
                policy,
                new ScriptFunctionCall.ArgList(
                    "java_call_method", List.of(immutableListId, getMember, zero)))
            .getAsLong();
    assertEquals("first", objects.getById(firstElem));

    // java_access_field: static (Math::PI allowed, Math::E denied) & instance (SampleFields)
    long piMember =
        Minescript.javaMember(
                objects, new ScriptFunctionCall.ArgList("java_member", List.of(mathClassId, "PI")))
            .getAsLong();
    long piResult =
        Minescript.javaAccessField(
                objects,
                mappings,
                policy,
                new ScriptFunctionCall.ArgList("java_access_field", List.of(mathClassId, piMember)))
            .getAsLong();
    assertEquals(Math.PI, objects.getById(piResult));

    long eMember =
        Minescript.javaMember(
                objects, new ScriptFunctionCall.ArgList("java_member", List.of(mathClassId, "E")))
            .getAsLong();
    assertThrows(
        JavaAccessDeniedException.class,
        () ->
            Minescript.javaAccessField(
                objects,
                mappings,
                policy,
                new ScriptFunctionCall.ArgList("java_access_field", List.of(mathClassId, eMember))));

    long fieldsObjId = objects.retain(new SampleFields());
    long allowedFieldMember =
        Minescript.javaMember(
                objects,
                new ScriptFunctionCall.ArgList(
                    "java_member", List.of(fieldsObjId, "allowedField", true)))
            .getAsLong();
    long allowedFieldResult =
        Minescript.javaAccessField(
                objects,
                mappings,
                policy,
                new ScriptFunctionCall.ArgList(
                    "java_access_field", List.of(fieldsObjId, allowedFieldMember)))
            .getAsLong();
    assertEquals(11, objects.getById(allowedFieldResult));

    long deniedFieldMember =
        Minescript.javaMember(
                objects,
                new ScriptFunctionCall.ArgList(
                    "java_member", List.of(fieldsObjId, "deniedField", true)))
            .getAsLong();
    assertThrows(
        JavaAccessDeniedException.class,
        () ->
            Minescript.javaAccessField(
                objects,
                mappings,
                policy,
                new ScriptFunctionCall.ArgList(
                    "java_access_field", List.of(fieldsObjId, deniedFieldMember))));

    // java_to_string: null is allowed; arbitrary denied object must NOT invoke toString()
    assertEquals(
        "null",
        Minescript.javaToString(
                objects,
                mappings,
                policy,
                new ScriptFunctionCall.ArgList("java_to_string", List.of(0L)))
            .getAsString());
    var toStringInvoked = new AtomicBoolean(false);
    long probeId =
        objects.retain(
            new Object() {
              @Override
              public String toString() {
                toStringInvoked.set(true);
                return "secret";
              }
            });
    assertThrows(
        JavaAccessDeniedException.class,
        () ->
            Minescript.javaToString(
                objects,
                mappings,
                policy,
                new ScriptFunctionCall.ArgList("java_to_string", List.of(probeId))));
    assertFalse(toStringInvoked.get());

    // java_field_names(cls) and java_method_names(cls) check AccessKind.CLASS
    long runtimeClassId = objects.retain(Runtime.class);
    assertThrows(
        JavaAccessDeniedException.class,
        () ->
            Minescript.javaFieldNames(
                objects,
                mappings,
                policy,
                new ScriptFunctionCall.ArgList("java_field_names", List.of(runtimeClassId))));
    assertThrows(
        JavaAccessDeniedException.class,
        () ->
            Minescript.javaMethodNames(
                objects,
                mappings,
                policy,
                new ScriptFunctionCall.ArgList("java_method_names", List.of(runtimeClassId))));
    assertDoesNotThrow(
        () ->
            Minescript.javaMethodNames(
                objects,
                mappings,
                policy,
                new ScriptFunctionCall.ArgList("java_method_names", List.of(mathClassId))));

    // java_new_array: element_type=0 (Object.class) and primitive int.class allowed; Runtime.class denied
    assertDoesNotThrow(
        () ->
            Minescript.javaNewArray(
                objects,
                mappings,
                policy,
                new ScriptFunctionCall.ArgList("java_new_array", List.of(0L, negFive))));
    long intClassId = objects.retain(int.class);
    assertDoesNotThrow(
        () ->
            Minescript.javaNewArray(
                objects,
                mappings,
                policy,
                new ScriptFunctionCall.ArgList("java_new_array", List.of(intClassId, negFive))));
    assertThrows(
        JavaAccessDeniedException.class,
        () ->
            Minescript.javaNewArray(
                objects,
                mappings,
                policy,
                new ScriptFunctionCall.ArgList("java_new_array", List.of(runtimeClassId))));
  }

  @Test
  public void javaClassNormalizesObfuscatedRuntimeNameBeforeCheckingPolicy(@TempDir Path tempDir) {
    var objects = newTracker(tempDir);
    // Simulate a mapping where runtime "obf.SecretClass" maps to pretty "net.minecraft.Secret".
    NameMappings fakeMappings =
        new NameMappings() {
          @Override
          public String getRuntimeClassName(String prettyClassName) {
            return "net.minecraft.Secret".equals(prettyClassName)
                ? "obf.SecretClass"
                : prettyClassName;
          }

          @Override
          public String getPrettyClassName(String runtimeClassName) {
            return "obf.SecretClass".equals(runtimeClassName)
                ? "net.minecraft.Secret"
                : runtimeClassName;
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

    var policy =
        JavaAccessRules.builder()
            .parse(List.of("allow all", "deny net.minecraft.Secret").stream())
            .build();

    // Passing the obfuscated runtime name directly must still match "deny net.minecraft.Secret".
    var denied =
        assertThrows(
            JavaAccessDeniedException.class,
            () ->
                Minescript.javaClass(
                    objects,
                    fakeMappings,
                    policy,
                    new ScriptFunctionCall.ArgList("java_class", List.of("obf.SecretClass"))));
    assertEquals("net.minecraft.Secret", denied.request().prettyClassName());
  }

  @Test
  public void auditModeDeduplicatesPythonJavaAccessChecks(@TempDir Path tempDir) throws Exception {
    var accessConfig = new JavaAccessConfig(tempDir);
    accessConfig.addPolicy(
        "strict",
        new JavaAccessConfig.PolicyConfig(
            /* audit= */ false, List.of("deny all", "allow java.lang.Math::abs")));
    accessConfig.addBinding("audited.py", "audit:strict");

    var queue = new SystemMessageQueue();
    var policy =
        (JavaAccessConfig.AuditingJavaAccessPolicy)
            accessConfig.createPolicyForScript(tempDir.resolve("audited.py"), "audited.py", queue);

    var objects = newTracker(tempDir);
    var mappings = new NoNameMappings();
    long mathClassId =
        Minescript.javaClass(
                objects,
                mappings,
                policy,
                new ScriptFunctionCall.ArgList("java_class", List.of("java.lang.Math")))
            .getAsLong();
    long maxMember =
        Minescript.javaMember(
                objects, new ScriptFunctionCall.ArgList("java_member", List.of(mathClassId, "max")))
            .getAsLong();
    long one = objects.retain(1);
    long two = objects.retain(2);

    // Call denied Math::max repeatedly; audit mode permits it and records it once.
    for (int i = 0; i < 3; ++i) {
      long resultId =
          Minescript.javaCallMethod(
                  objects,
                  mappings,
                  policy,
                  new ScriptFunctionCall.ArgList("java_call_method", List.of(0L, maxMember, one, two)))
              .getAsLong();
      assertEquals(2, objects.getById(resultId));
    }

    // Calling java_field_names(obj, of_instance=true) must NOT emit spurious audit entries.
    long fieldsObjId = objects.retain(new SampleFields());
    Minescript.javaFieldNames(
        objects,
        mappings,
        policy,
        new ScriptFunctionCall.ArgList("java_field_names", List.of(fieldsObjId, true)));

    assertEquals(List.of("allow java.lang.Math::max"), policy.recordedAllowRules());
  }

  @Test
  public void handleJavaAccessDeniedKillsJobOnThrowOutAndRaisesWithHintOnThrowInto(
      @TempDir Path tempDir) {
    var config = newConfig(tempDir);
    var request =
        new JavaAccessPolicy.AccessRequest(
            JavaAccessPolicy.AccessKind.CLASS, "java.lang.Runtime", null, null);
    var denied = new JavaAccessDeniedException(request);

    // 1. THROW_OUT_OF_SCRIPT: reports to chat/log and kills the job without calling sendException.
    var hardSentException = new AtomicReference<Exception>();
    Task hardTask =
        new Task() {
          @Override
          public int run(ScriptConfig.BoundCommand command, JobControl jobControl) {
            return 0;
          }

          @Override
          public boolean sendResponse(long fcid, ScriptValue value, boolean finalReply) {
            return true;
          }

          @Override
          public boolean sendException(long fcid, Exception exception) {
            hardSentException.set(exception);
            return true;
          }
        };
    var hardPolicy =
        JavaAccessRules.builder().denyAll().onDeniedThrowOutOfScript().build();
    var hardQueue = new SystemMessageQueue();
    var hardJob =
        new Job.SubprocessJob(
            1,
            Optional.empty(),
            new ScriptConfig.BoundCommand(
                tempDir.resolve("hard.py"), new String[] {"hard"}, ScriptRedirect.Pair.DEFAULTS),
            hardTask,
            config,
            hardQueue,
            (j, fn, id, a) -> {},
            hardPolicy,
            () -> {});
    hardJob.setState(JobState.RUNNING);

    Minescript.handleJavaAccessDenied(hardJob, 42L, denied, hardQueue);
    assertEquals(JobState.KILLED, hardJob.state());
    assertNull(hardSentException.get());
    Message hardMsg = hardQueue.poll();
    assertNotNull(hardMsg);
    assertTrue(hardMsg.value().contains("To allow in config.txt: \\\"allow java.lang.Runtime\\\""));

    // 2. THROW_INTO_SCRIPT: keeps job RUNNING and sends JavaAccessDeniedException with hint to Python.
    var softSentException = new AtomicReference<Exception>();
    Task softTask =
        new Task() {
          @Override
          public int run(ScriptConfig.BoundCommand command, JobControl jobControl) {
            return 0;
          }

          @Override
          public boolean sendResponse(long fcid, ScriptValue value, boolean finalReply) {
            return true;
          }

          @Override
          public boolean sendException(long fcid, Exception exception) {
            softSentException.set(exception);
            return true;
          }
        };
    var softPolicy =
        JavaAccessRules.builder().denyAll().onDeniedThrowIntoScript().build();
    var softQueue = new SystemMessageQueue();
    var softJob =
        new Job.SubprocessJob(
            2,
            Optional.empty(),
            new ScriptConfig.BoundCommand(
                tempDir.resolve("soft.py"), new String[] {"soft"}, ScriptRedirect.Pair.DEFAULTS),
            softTask,
            config,
            softQueue,
            (j, fn, id, a) -> {},
            softPolicy,
            () -> {});
    softJob.setState(JobState.RUNNING);

    Minescript.handleJavaAccessDenied(softJob, 43L, denied, softQueue);
    assertEquals(JobState.RUNNING, softJob.state());
    assertInstanceOf(JavaAccessDeniedException.class, softSentException.get());
    assertTrue(
        softSentException
            .get()
            .getMessage()
            .contains("To allow in config.txt: \"allow java.lang.Runtime\""));
  }

  @Test
  public void extensionlessAndGlobBindingsMatchPythonScripts(@TempDir Path tempDir) {
    var accessConfig = new JavaAccessConfig(tempDir);
    accessConfig.addPolicy("p_all", new JavaAccessConfig.PolicyConfig(null, List.of("deny all")));
    accessConfig.addPolicy(
        "p_root_py",
        new JavaAccessConfig.PolicyConfig(null, List.of("deny all", "allow java.lang.Math")));
    accessConfig.addPolicy(
        "p_any_py",
        new JavaAccessConfig.PolicyConfig(null, List.of("deny all", "allow java.util.List")));
    accessConfig.addPolicy(
        "p_exact",
        new JavaAccessConfig.PolicyConfig(null, List.of("deny all", "allow java.lang.String")));
    accessConfig.addPolicy(
        "p_py_only",
        new JavaAccessConfig.PolicyConfig(null, List.of("deny all", "allow java.lang.Integer")));

    accessConfig.addBinding("*", "p_all");
    accessConfig.addBinding("**.py", "p_any_py");
    accessConfig.addBinding("*.py", "p_root_py");
    accessConfig.addBinding("sub/tool", "p_exact");
    accessConfig.addBinding("only_py.py", "p_py_only");

    // Extensionless "sub/tool" matches both sub/tool.py and sub/tool.pyj.
    assertEquals(
        "p_exact", accessConfig.resolve(tempDir.resolve("sub/tool.py"), "sub/tool.py").policyLabel());
    assertEquals(
        "p_exact",
        accessConfig.resolve(tempDir.resolve("sub/tool.pyj"), "sub/tool.pyj").policyLabel());

    // Explicit "only_py.py" matches .py but NOT .pyj.
    assertEquals(
        "p_py_only",
        accessConfig.resolve(tempDir.resolve("only_py.py"), "only_py.py").policyLabel());
    assertEquals(
        "p_all",
        accessConfig.resolve(tempDir.resolve("only_py.pyj"), "only_py.pyj").policyLabel());

    // Root .py matches *.py (tie on glob literalPrefix=0 -> later *.py beats earlier **.py).
    assertEquals(
        "p_root_py", accessConfig.resolve(tempDir.resolve("top.py"), "top.py").policyLabel());
    // Subdirectory .py does not match *.py, falls back to **.py.
    assertEquals(
        "p_any_py",
        accessConfig.resolve(tempDir.resolve("nested/script.py"), "nested/script.py").policyLabel());
  }

  @Test
  public void configDerivesOptionalExtensionsFromScriptConfigOrderIndependently(
      @TempDir Path tempDir) throws Exception {
    Path configFile = tempDir.resolve("config.txt");
    Files.writeString(
        configFile,
        """
        java_access_policy[default] = {
          "rules": ["deny all"]
        }
        java_access_policy[custom] = {
          "rules": ["deny all", "allow java.lang.Math"]
        }

        # Declared BEFORE the custom `command` entry to verify order independence.
        java_access[*] = default
        java_access[sub/runner] = custom

        command = {
          "extension": ".lua",
          "command": ["lua", "{command}", "{args}"],
          "environment": []
        }
        """);

    var config =
        new Config(tempDir.toString(), "config.txt", ImmutableList.of(), ImmutableSet.of());
    config.load();
    assertTrue(config.loadErrors().isEmpty(), () -> "Unexpected load errors: " + config.loadErrors());

    // Extensionless binding matches built-in .pyj and custom-configured .lua.
    assertEquals(
        "custom",
        config
            .javaAccessConfig()
            .resolve(tempDir.resolve("sub/runner.pyj"), "sub/runner.pyj")
            .policyLabel());
    assertEquals(
        "custom",
        config
            .javaAccessConfig()
            .resolve(tempDir.resolve("sub/runner.lua"), "sub/runner.lua")
            .policyLabel());

    // Unconfigured extension (.rb) is NOT stripped, so it falls back to catch-all.
    assertEquals(
        "default",
        config
            .javaAccessConfig()
            .resolve(tempDir.resolve("sub/runner.rb"), "sub/runner.rb")
            .policyLabel());
  }
}
