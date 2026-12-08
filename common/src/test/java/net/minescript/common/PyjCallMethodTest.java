// SPDX-FileCopyrightText: © 2022-2026 Greg Christiana <maxuser@minescript.net>
// SPDX-License-Identifier: GPL-3.0-only

package net.minescript.common;

import static org.junit.jupiter.api.Assertions.*;

import com.google.common.collect.ImmutableList;
import com.google.common.collect.ImmutableSet;
import com.google.gson.JsonArray;
import com.google.gson.JsonElement;
import com.google.gson.JsonNull;
import com.google.gson.JsonObject;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.concurrent.atomic.AtomicInteger;
import net.minescript.common.mappings.NoNameMappings;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.pyjinn.interpreter.JavaAccessPolicy;
import org.pyjinn.interpreter.Script;
import org.pyjinn.parser.PyjinnParser;

public class PyjCallMethodTest {
  public enum SampleEnum {
    ALPHA,
    BETA
  }

  public static class SamplePojo {
    public int publicField = 7;
  }

  private static ResourceTracker<Object> newTracker(Path tempDir) {
    var config =
        new Config(tempDir.toString(), "config.txt", ImmutableList.of(), ImmutableSet.of());
    return new ResourceTracker<>(Object.class, /* jobId= */ 1, config);
  }

  @Test
  public void javaTypeInfoMemberFieldNamesAndDefaultObjectArray(@TempDir Path tempDir)
      throws Exception {
    var objects = newTracker(tempDir);
    var mappings = new NoNameMappings();

    // ArrayList instance
    long listId = objects.retain(new ArrayList<>(List.of("a", "b")));
    JsonObject listInfo =
        Minescript.javaTypeInfo(
                objects, new ScriptFunctionCall.ArgList("java_type_info", List.of(listId)))
            .getAsJsonObject();
    assertEquals("java.util.ArrayList", listInfo.get("class_name").getAsString());
    assertFalse(listInfo.get("is_array").getAsBoolean());
    assertFalse(listInfo.get("is_enum").getAsBoolean());
    assertTrue(listInfo.get("is_iterable").getAsBoolean());
    assertTrue(listInfo.get("is_collection").getAsBoolean());
    assertFalse(listInfo.get("is_pyj_object").getAsBoolean());
    assertFalse(listInfo.get("is_pyj_function").getAsBoolean());

    // Enum class with as_class=true
    long enumClassId = objects.retain(SampleEnum.class);
    JsonObject enumInfo =
        Minescript.javaTypeInfo(
                objects,
                new ScriptFunctionCall.ArgList("java_type_info", List.of(enumClassId, true)))
            .getAsJsonObject();
    assertTrue(enumInfo.get("is_enum").getAsBoolean());
    assertFalse(enumInfo.get("is_array").getAsBoolean());

    // Array instance created with element_type = 0 (defaults to Object.class)
    long strId = objects.retain("item");
    long arrId =
        Minescript.javaNewArray(
                objects,
                mappings,
                JavaAccessPolicy.allowAll(),
                new ScriptFunctionCall.ArgList("java_new_array", List.of(0L, strId, 0L)))
            .getAsLong();
    Object arrObj = objects.getById(arrId);
    assertInstanceOf(Object[].class, arrObj);
    assertArrayEquals(new Object[] {"item", null}, (Object[]) arrObj);
    JsonObject arrInfo =
        Minescript.javaTypeInfo(
                objects, new ScriptFunctionCall.ArgList("java_type_info", List.of(arrId)))
            .getAsJsonObject();
    assertTrue(arrInfo.get("is_array").getAsBoolean());

    // java_member and java_field_names with of_instance=true
    long pojoId = objects.retain(new SamplePojo());
    long memberId =
        Minescript.javaMember(
                objects,
                new ScriptFunctionCall.ArgList(
                    "java_member", List.of(pojoId, "publicField", true)))
            .getAsLong();
    assertNotNull(objects.getById(memberId));

    JsonArray fields =
        Minescript.javaFieldNames(
                objects,
                mappings,
                JavaAccessPolicy.allowAll(),
                new ScriptFunctionCall.ArgList("java_field_names", List.of(pojoId, true)))
            .getAsJsonArray();
    var fieldNames = new ArrayList<String>();
    fields.forEach(e -> fieldNames.add(e.getAsString()));
    assertTrue(fieldNames.contains("publicField"));
  }

  @Test
  public void pyjBridgeCoversScriptGlobalsObjectsCallablesContainersAndConstructors(
      @TempDir Path tempDir) throws Exception {
    Script script = Script.builder().filename("test.pyj").build();
    var exitCode = new AtomicInteger(-1);
    script.atExit(code -> exitCode.set(code == null ? 0 : code));
    script.compile(
        PyjinnParser.parse(
            "test.pyj",
            """
            x = 42

            class Greeter:
              def __init__(self, prefix):
                self.prefix = prefix
                self.empty = None
              def greet(self, name):
                return self.prefix + " " + name
              def returns_none(self):
                return None

            def add(a, b=10):
              return a + b

            g = Greeter("Hello")
            items = [10, 20, 30]
            mapping = {"k": "v"}
            """),
        "test.pyj");
    script.exec();

    var objects = newTracker(tempDir);
    long scriptId = objects.retain(script);

    // pyj_script_get & pyj_script_set
    long xHandle =
        Minescript.pyjScriptGet(
                objects, new ScriptFunctionCall.ArgList("pyj_script_get", List.of(scriptId, "x")))
            .getAsLong();
    assertEquals(42, objects.getById(xHandle));

    long newValHandle = objects.retain(99);
    Minescript.pyjScriptSet(
        objects,
        new ScriptFunctionCall.ArgList("pyj_script_set", List.of(scriptId, "x", newValHandle)));
    assertEquals(99, script.get("x"));

    // pyj_getattr (present value, present null, absent)
    long objId =
        Minescript.pyjScriptGet(
                objects, new ScriptFunctionCall.ArgList("pyj_script_get", List.of(scriptId, "g")))
            .getAsLong();
    JsonObject objInfo =
        Minescript.javaTypeInfo(
                objects, new ScriptFunctionCall.ArgList("java_type_info", List.of(objId)))
            .getAsJsonObject();
    assertTrue(objInfo.get("is_pyj_object").getAsBoolean());

    JsonArray prefixAttr =
        Minescript.pyjGetAttr(
                objects, new ScriptFunctionCall.ArgList("pyj_getattr", List.of(objId, "prefix")))
            .getAsJsonArray();
    assertEquals("Hello", objects.getById(prefixAttr.get(0).getAsLong()));

    JsonArray nullAttr =
        Minescript.pyjGetAttr(
                objects, new ScriptFunctionCall.ArgList("pyj_getattr", List.of(objId, "empty")))
            .getAsJsonArray();
    assertEquals(0L, nullAttr.get(0).getAsLong());

    assertEquals(
        JsonNull.INSTANCE,
        Minescript.pyjGetAttr(
            objects, new ScriptFunctionCall.ArgList("pyj_getattr", List.of(objId, "missing"))));

    // pyj_call_method (defined, returns None, undefined, invalid target)
    long argId = objects.retain("World");
    JsonArray greetArray =
        Minescript.pyjCallMethod(
                objects,
                new ScriptFunctionCall.ArgList(
                    "pyj_call_method", List.of(objId, scriptId, "greet", argId)))
            .getAsJsonArray();
    assertEquals("Hello World", objects.getById(greetArray.get(0).getAsLong()));

    JsonArray noneArray =
        Minescript.pyjCallMethod(
                objects,
                new ScriptFunctionCall.ArgList(
                    "pyj_call_method", List.of(objId, scriptId, "returns_none")))
            .getAsJsonArray();
    assertEquals(0L, noneArray.get(0).getAsLong());

    assertEquals(
        JsonNull.INSTANCE,
        Minescript.pyjCallMethod(
            objects,
            new ScriptFunctionCall.ArgList(
                "pyj_call_method", List.of(objId, scriptId, "nonexistent_method"))));

    long strId = objects.retain("not a PyjObject");
    assertThrows(
        IllegalArgumentException.class,
        () ->
            Minescript.pyjCallMethod(
                objects,
                new ScriptFunctionCall.ArgList(
                    "pyj_call_method", List.of(strId, scriptId, "greet"))));

    // pyj_call with positional + keyword args
    long addFnId =
        Minescript.pyjScriptGet(
                objects, new ScriptFunctionCall.ArgList("pyj_script_get", List.of(scriptId, "add")))
            .getAsLong();
    assertTrue(
        Minescript.javaTypeInfo(
                objects, new ScriptFunctionCall.ArgList("java_type_info", List.of(addFnId)))
            .getAsJsonObject()
            .get("is_pyj_function")
            .getAsBoolean());

    long aId = objects.retain(5);
    long bId = objects.retain(7);
    long sumDefault =
        Minescript.pyjCall(
                objects,
                new ScriptFunctionCall.ArgList("pyj_call", List.of(addFnId, scriptId, List.of(aId))))
            .getAsLong();
    assertEquals(15, objects.getById(sumDefault));

    long sumKwarg =
        Minescript.pyjCall(
                objects,
                new ScriptFunctionCall.ArgList(
                    "pyj_call", List.of(addFnId, scriptId, List.of(aId), Map.of("b", bId))))
            .getAsLong();
    assertEquals(12, objects.getById(sumKwarg));

    // pyj_len, pyj_getitem, pyj_contains
    long itemsId =
        Minescript.pyjScriptGet(
                objects,
                new ScriptFunctionCall.ArgList("pyj_script_get", List.of(scriptId, "items")))
            .getAsLong();
    JsonObject itemsInfo =
        Minescript.javaTypeInfo(
                objects, new ScriptFunctionCall.ArgList("java_type_info", List.of(itemsId)))
            .getAsJsonObject();
    assertTrue(itemsInfo.get("is_pyj_lengthable").getAsBoolean());
    assertTrue(itemsInfo.get("is_pyj_item_getter").getAsBoolean());
    assertTrue(itemsInfo.get("is_pyj_item_container").getAsBoolean());
    assertEquals(
        3,
        Minescript.pyjLen(objects, new ScriptFunctionCall.ArgList("pyj_len", List.of(itemsId)))
            .getAsInt());
    long idx1 = objects.retain(1);
    long elem1 =
        Minescript.pyjGetItem(
                objects, new ScriptFunctionCall.ArgList("pyj_getitem", List.of(itemsId, idx1)))
            .getAsLong();
    assertEquals(20, objects.getById(elem1));
    long twentyId = objects.retain(20);
    assertTrue(
        Minescript.pyjContains(
                objects, new ScriptFunctionCall.ArgList("pyj_contains", List.of(itemsId, twentyId)))
            .getAsBoolean());

    // pyj_tuple & pyj_list (including null elements!)
    long tupleId =
        Minescript.pyjTuple(
                objects, new ScriptFunctionCall.ArgList("pyj_tuple", List.of(aId, 0L)))
            .getAsLong();
    assertInstanceOf(Script.PyjTuple.class, objects.getById(tupleId));
    assertEquals(
        2,
        Minescript.pyjLen(objects, new ScriptFunctionCall.ArgList("pyj_len", List.of(tupleId)))
            .getAsInt());

    long pyjListId =
        Minescript.pyjList(
                objects, new ScriptFunctionCall.ArgList("pyj_list", List.of(aId, 0L, bId)))
            .getAsLong();
    assertInstanceOf(Script.PyjList.class, objects.getById(pyjListId));
    assertEquals(
        3,
        Minescript.pyjLen(objects, new ScriptFunctionCall.ArgList("pyj_len", List.of(pyjListId)))
            .getAsInt());

    // pyj_script_exit
    Minescript.pyjScriptExit(
        objects, new ScriptFunctionCall.ArgList("pyj_script_exit", List.of(scriptId, 0)));
    assertEquals(0, exitCode.get());
  }
}
