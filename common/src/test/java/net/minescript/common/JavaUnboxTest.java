// SPDX-FileCopyrightText: © 2022-2026 Greg Christiana <maxuser@minescript.net>
// SPDX-License-Identifier: GPL-3.0-only

package net.minescript.common;

import static org.junit.jupiter.api.Assertions.*;

import com.google.common.collect.ImmutableList;
import com.google.common.collect.ImmutableSet;
import com.google.gson.Gson;
import com.google.gson.GsonBuilder;
import com.google.gson.JsonArray;
import com.google.gson.JsonElement;
import com.google.gson.JsonNull;
import java.nio.file.Path;
import java.util.List;
import java.util.concurrent.atomic.AtomicBoolean;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

public class JavaUnboxTest {
  private static final Gson GSON = new GsonBuilder().serializeNulls().create();

  private static ResourceTracker<Object> newTracker(Path tempDir) {
    var config =
        new Config(tempDir.toString(), "config.txt", ImmutableList.of(), ImmutableSet.of());
    return new ResourceTracker<>(Object.class, /* jobId= */ 1, config);
  }

  private static JsonElement unbox(ResourceTracker<Object> objects, long id) {
    return Minescript.javaUnbox(objects, new ScriptFunctionCall.ArgList("java_unbox", List.of(id)));
  }

  private static JsonElement unbox(ResourceTracker<Object> objects, long id, boolean release) {
    return Minescript.javaUnbox(
        objects, new ScriptFunctionCall.ArgList("java_unbox", List.of(id, release)));
  }

  @Test
  public void unboxesNullAndPrimitivesAndStrings(@TempDir Path tempDir) {
    var objects = newTracker(tempDir);

    // Handle 0 (null) with release=true must not throw or attempt to release ID 0.
    JsonArray nullZero = unbox(objects, 0L, /* release= */ true).getAsJsonArray();
    assertEquals("null", nullZero.get(0).getAsString());
    assertTrue(nullZero.get(1).isJsonNull());

    // Non-zero handle pointing to null is unboxed and released when release=true.
    long retainedNull = objects.retain(null);
    JsonArray nullHandle = unbox(objects, retainedNull, /* release= */ true).getAsJsonArray();
    assertEquals("null", nullHandle.get(0).getAsString());
    assertTrue(nullHandle.get(1).isJsonNull());
    assertThrows(IllegalStateException.class, () -> objects.getById(retainedNull));

    // Boolean
    long boolId = objects.retain(Boolean.TRUE);
    JsonArray boolResult = unbox(objects, boolId, /* release= */ true).getAsJsonArray();
    assertEquals("bool", boolResult.get(0).getAsString());
    assertTrue(boolResult.get(1).getAsBoolean());
    assertThrows(IllegalStateException.class, () -> objects.getById(boolId));

    // Integer (without release keeps handle alive)
    long intId = objects.retain(42);
    JsonArray intResult = unbox(objects, intId).getAsJsonArray();
    assertEquals("int", intResult.get(0).getAsString());
    assertEquals(42, intResult.get(1).getAsInt());
    assertEquals(42, objects.getById(intId));

    // Float & Double (including non-finite values, which must serialize cleanly with default Gson)
    long floatId = objects.retain(1.5f);
    JsonArray floatResult = unbox(objects, floatId, /* release= */ true).getAsJsonArray();
    assertEquals("float", floatResult.get(0).getAsString());
    assertEquals(1.5f, floatResult.get(1).getAsFloat());
    assertDoesNotThrow(() -> GSON.toJson(floatResult));

    long nanFloatId = objects.retain(Float.NaN);
    JsonArray nanFloatResult = unbox(objects, nanFloatId, /* release= */ true).getAsJsonArray();
    assertEquals("float", nanFloatResult.get(0).getAsString());
    assertEquals("NaN", nanFloatResult.get(1).getAsString());
    assertDoesNotThrow(() -> GSON.toJson(nanFloatResult));

    long infDoubleId = objects.retain(Double.NEGATIVE_INFINITY);
    JsonArray infDoubleResult = unbox(objects, infDoubleId, /* release= */ true).getAsJsonArray();
    assertEquals("double", infDoubleResult.get(0).getAsString());
    assertEquals("-Infinity", infDoubleResult.get(1).getAsString());
    assertDoesNotThrow(() -> GSON.toJson(infDoubleResult));

    // String
    long strId = objects.retain("hello");
    JsonArray strResult = unbox(objects, strId, /* release= */ true).getAsJsonArray();
    assertEquals("str", strResult.get(0).getAsString());
    assertEquals("hello", strResult.get(1).getAsString());
  }

  @Test
  public void doesNotUnboxInvokeToStringOrReleaseNonPrimitives(@TempDir Path tempDir) {
    var objects = newTracker(tempDir);
    var toStringCalled = new AtomicBoolean(false);
    Object customObject =
        new Object() {
          @Override
          public String toString() {
            toStringCalled.set(true);
            throw new AssertionError("java_unbox must never invoke toString()");
          }
        };

    long customId = objects.retain(customObject);
    JsonElement result = unbox(objects, customId, /* release= */ true);
    assertEquals(JsonNull.INSTANCE, result);
    assertFalse(toStringCalled.get());
    // Handle must remain retained when not unboxed, even with release=true.
    assertSame(customObject, objects.getById(customId));

    // Long is intentionally kept as a JavaObject (matching legacy from_java_handle behavior).
    long longId = objects.retain(123L);
    assertEquals(JsonNull.INSTANCE, unbox(objects, longId, /* release= */ true));
    assertEquals(123L, objects.getById(longId));
  }
}
