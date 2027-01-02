// SPDX-FileCopyrightText: © 2022-2026 Greg Christiana <maxuser@minescript.net>
// SPDX-License-Identifier: GPL-3.0-only

package net.minescript.common;

import static org.junit.jupiter.api.Assertions.*;

import com.google.common.collect.ImmutableList;
import com.google.common.collect.ImmutableSet;
import java.io.IOException;
import java.lang.classfile.Annotation;
import java.lang.classfile.AnnotationElement;
import java.lang.classfile.AnnotationValue;
import java.lang.classfile.Attributes;
import java.lang.classfile.ClassFile;
import java.lang.classfile.ClassModel;
import java.lang.classfile.MethodModel;
import java.lang.classfile.instruction.InvokeInstruction;
import java.lang.reflect.AccessFlag;
import java.nio.file.Path;
import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Queue;
import java.util.Set;
import java.util.UUID;
import net.minecraft.ChatFormatting;
import net.minecraft.client.gui.components.ChatComponent;
import net.minecraft.client.multiplayer.ClientPacketListener;
import net.minecraft.client.multiplayer.chat.ChatListener;
import net.minecraft.network.chat.Component;
import net.minecraft.network.chat.contents.objects.PlayerSprite;
import net.minecraft.world.item.component.ResolvableProfile;
import net.minescript.common.events.ChatEvent;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

public class ChatComponentMixinTest {
  private static final String CHAT_COMPONENT_INTERNAL =
      "net/minecraft/client/gui/components/ChatComponent";
  private static final String CHAT_LISTENER_INTERNAL =
      "net/minecraft/client/multiplayer/chat/ChatListener";
  private static final String CLIENT_PACKET_LISTENER_INTERNAL =
      "net/minecraft/client/multiplayer/ClientPacketListener";
  private static final String CHAT_COMPONENT_MIXIN_INTERNAL =
      "net/minescript/common/mixin/ChatComponentMixin";

  private static final String ADD_CLIENT_SYSTEM_MESSAGE =
      "addClientSystemMessage(Lnet/minecraft/network/chat/Component;)V";
  private static final String ADD_SERVER_SYSTEM_MESSAGE =
      "addServerSystemMessage(Lnet/minecraft/network/chat/Component;)V";
  private static final String ADD_PLAYER_MESSAGE =
      "addPlayerMessage(Lnet/minecraft/network/chat/Component;"
          + "Lnet/minecraft/network/chat/MessageSignature;"
          + "Lnet/minecraft/client/multiplayer/chat/GuiMessageTag;)V";

  private static ClassModel parseClass(String internalName) throws IOException {
    String resource = "/" + internalName + ".class";
    try (var in = ChatComponentMixinTest.class.getResourceAsStream(resource)) {
      assertNotNull(in, "Could not load class resource: " + resource);
      return ClassFile.of().parse(in.readAllBytes());
    }
  }

  private static List<Annotation> allAnnotations(MethodModel method) {
    List<Annotation> result = new ArrayList<>();
    method
        .findAttribute(Attributes.runtimeVisibleAnnotations())
        .ifPresent(a -> result.addAll(a.annotations()));
    method
        .findAttribute(Attributes.runtimeInvisibleAnnotations())
        .ifPresent(a -> result.addAll(a.annotations()));
    return result;
  }

  private static List<Annotation> allAnnotations(ClassModel cls) {
    List<Annotation> result = new ArrayList<>();
    cls.findAttribute(Attributes.runtimeVisibleAnnotations())
        .ifPresent(a -> result.addAll(a.annotations()));
    cls.findAttribute(Attributes.runtimeInvisibleAnnotations())
        .ifPresent(a -> result.addAll(a.annotations()));
    return result;
  }

  private static Optional<AnnotationValue> elementValue(Annotation annotation, String name) {
    for (AnnotationElement elem : annotation.elements()) {
      if (elem.name().stringValue().equals(name)) {
        return Optional.of(elem.value());
      }
    }
    return Optional.empty();
  }

  private static Set<String> invokedMethods(MethodModel method) {
    Set<String> calls = new HashSet<>();
    method
        .code()
        .ifPresent(
            code -> {
              for (var elem : code) {
                if (elem instanceof InvokeInstruction invoke) {
                  calls.add(
                      invoke.owner().asInternalName()
                          + "#"
                          + invoke.name().stringValue()
                          + invoke.type().stringValue());
                }
              }
            });
    return calls;
  }

  private static MethodModel requireMethod(ClassModel cls, String name, String descriptor) {
    return cls.methods().stream()
        .filter(
            m ->
                m.methodName().stringValue().equals(name)
                    && m.methodType().stringValue().equals(descriptor))
        .findFirst()
        .orElseThrow(
            () ->
                new AssertionError(
                    "Missing method "
                        + name
                        + descriptor
                        + " on "
                        + cls.thisClass().asInternalName()));
  }

  @Test
  public void chatComponentMixinHooksAllChatEntryPointsWithoutOverlap() throws Exception {
    ClassModel mixinClass = parseClass(CHAT_COMPONENT_MIXIN_INTERNAL);
    ClassModel chatComponentClass = parseClass(CHAT_COMPONENT_INTERNAL);

    // Verify @Mixin targets ChatComponent.
    Annotation mixinAnn =
        allAnnotations(mixinClass).stream()
            .filter(a -> a.className().stringValue().equals("Lorg/spongepowered/asm/mixin/Mixin;"))
            .findFirst()
            .orElseThrow(() -> new AssertionError("ChatComponentMixin missing @Mixin annotation"));
    var targetClasses =
        ((AnnotationValue.OfArray) elementValue(mixinAnn, "value").orElseThrow()).values();
    assertEquals(1, targetClasses.size());
    assertEquals(
        "L" + CHAT_COMPONENT_INTERNAL + ";",
        ((AnnotationValue.OfClass) targetClasses.get(0)).className().stringValue());

    // Collect all @Inject target signatures on ChatComponentMixin and verify each handler.
    Set<String> injectedTargets = new HashSet<>();
    for (MethodModel method : mixinClass.methods()) {
      for (Annotation ann : allAnnotations(method)) {
        if (!ann.className()
            .stringValue()
            .equals("Lorg/spongepowered/asm/mixin/injection/Inject;")) {
          continue;
        }
        assertTrue(
            ((AnnotationValue.OfBoolean) elementValue(ann, "cancellable").orElseThrow())
                .booleanValue(),
            "Expected cancellable=true on " + method.methodName().stringValue());

        var atValues =
            ((AnnotationValue.OfArray) elementValue(ann, "at").orElseThrow()).values();
        assertEquals(1, atValues.size());
        Annotation atAnn = ((AnnotationValue.OfAnnotation) atValues.get(0)).annotation();
        assertEquals(
            "HEAD",
            ((AnnotationValue.OfString) elementValue(atAnn, "value").orElseThrow()).stringValue());

        var methodValues =
            ((AnnotationValue.OfArray) elementValue(ann, "method").orElseThrow()).values();
        for (AnnotationValue val : methodValues) {
          injectedTargets.add(((AnnotationValue.OfString) val).stringValue());
        }

        Set<String> calls = invokedMethods(method);
        assertTrue(
            calls.contains(
                "net/minescript/common/Minescript#onClientChatReceived"
                    + "(Lnet/minecraft/network/chat/Component;)Z"),
            "Expected handler "
                + method.methodName().stringValue()
                + " to call Minescript.onClientChatReceived");
        assertTrue(
            calls.contains(
                "org/spongepowered/asm/mixin/injection/callback/CallbackInfo#cancel()V"),
            "Expected handler "
                + method.methodName().stringValue()
                + " to cancel CallbackInfo when Minescript cancels the message");
      }
    }

    Set<String> expectedTargets =
        Set.of(ADD_CLIENT_SYSTEM_MESSAGE, ADD_SERVER_SYSTEM_MESSAGE, ADD_PLAYER_MESSAGE);
    assertEquals(expectedTargets, injectedTargets);

    // Every public add*Message entry point on ChatComponent must be covered by the mixin.
    Set<String> publicAddMessageMethods = new HashSet<>();
    for (MethodModel method : chatComponentClass.methods()) {
      String name = method.methodName().stringValue();
      if (method.flags().has(AccessFlag.PUBLIC)
          && name.startsWith("add")
          && name.endsWith("Message")) {
        publicAddMessageMethods.add(name + method.methodType().stringValue());
      }
    }
    assertEquals(expectedTargets, publicAddMessageMethods);

    // Verify none of the three hooked methods delegate to another hooked method (no duplicates).
    for (String target : expectedTargets) {
      int paren = target.indexOf('(');
      MethodModel m =
          requireMethod(chatComponentClass, target.substring(0, paren), target.substring(paren));
      Set<String> calls = invokedMethods(m);
      for (String other : expectedTargets) {
        assertFalse(
            calls.contains(CHAT_COMPONENT_INTERNAL + "#" + other),
            "Hooked method " + target + " unexpectedly delegates to " + other);
      }
    }
  }

  @Test
  public void systemChatRoutingDeliversChatMessagesAndExcludesOverlays() throws Exception {
    ClassModel packetListenerClass = parseClass(CLIENT_PACKET_LISTENER_INTERNAL);
    ClassModel chatListenerClass = parseClass(CHAT_LISTENER_INTERNAL);

    // ClientPacketListener.handleSystemChat dispatches overlay vs non-overlay packets separately.
    MethodModel handleSystemChat =
        requireMethod(
            packetListenerClass,
            "handleSystemChat",
            "(Lnet/minecraft/network/protocol/game/ClientboundSystemChatPacket;)V");
    Set<String> packetCalls = invokedMethods(handleSystemChat);
    assertTrue(
        packetCalls.contains(
            CHAT_LISTENER_INTERNAL + "#handleSystemMessage(Lnet/minecraft/network/chat/Component;Z)V"));
    assertTrue(
        packetCalls.contains(
            CHAT_LISTENER_INTERNAL + "#handleOverlay(Lnet/minecraft/network/chat/Component;)V"));

    // ChatListener.handleSystemMessage forwards remote SystemChat to addServerSystemMessage and
    // local system messages to addClientSystemMessage.
    MethodModel handleSystemMessage =
        requireMethod(
            chatListenerClass,
            "handleSystemMessage",
            "(Lnet/minecraft/network/chat/Component;Z)V");
    Set<String> sysMsgCalls = invokedMethods(handleSystemMessage);
    assertTrue(sysMsgCalls.contains(CHAT_COMPONENT_INTERNAL + "#" + ADD_SERVER_SYSTEM_MESSAGE));
    assertTrue(sysMsgCalls.contains(CHAT_COMPONENT_INTERNAL + "#" + ADD_CLIENT_SYSTEM_MESSAGE));

    // Actionbar overlays route through handleOverlay and must not touch ChatComponent.
    MethodModel handleOverlay =
        requireMethod(
            chatListenerClass, "handleOverlay", "(Lnet/minecraft/network/chat/Component;)V");
    Set<String> overlayCalls = invokedMethods(handleOverlay);
    assertTrue(
        overlayCalls.stream().noneMatch(c -> c.startsWith(CHAT_COMPONENT_INTERNAL + "#")),
        "Actionbar overlay path unexpectedly calls ChatComponent: " + overlayCalls);
    assertTrue(
        overlayCalls.stream().anyMatch(c -> c.contains("#setOverlayMessage(")),
        "Expected handleOverlay to update the HUD overlay message");

    // Verify ChatComponent class is loadable on the runtime classpath.
    assertNotNull(ChatComponent.class);
    assertNotNull(ClientPacketListener.class);
    assertNotNull(ChatListener.class);
  }

  @Test
  public void onClientChatReceivedDeliversSystemChatWithPlayerHeadAndPlayerChatOnce(
      @TempDir Path tempDir) throws Exception {
    Config previousConfig = Minescript.config;
    var job = new RecordingJobControl(/* jobId= */ 4242);
    long listenerId = 9001L;
    long streamCallId = 9002L;
    try {
      Minescript.config =
          new Config(tempDir.toString(), "config.txt", ImmutableList.of(), ImmutableSet.of());
      Minescript.registerEventListener(job, listenerId, "chat", Map.of());
      Minescript.startEventListener(job, streamCallId, "chat", listenerId);

      // SystemChat message containing a PlayerHead (ObjectContents / PlayerSprite) component,
      // matching the reproducer in issue #89.
      Component unknownPlayerHead =
          Component.object(
              new PlayerSprite(ResolvableProfile.createUnresolved(UUID.randomUUID()), true));
      Component systemChatWithHead =
          Component.literal("«")
              .append(unknownPlayerHead)
              .append(Component.literal("kill988» 是的"));
      assertFalse(Minescript.onClientChatReceived(systemChatWithHead));
      assertEquals(1, job.receivedEvents.size());
      assertEquals("chat", job.receivedEvents.get(0).type);
      assertEquals("«[unknown player head]kill988» 是的", job.receivedEvents.get(0).message);

      // SystemChat message with a named PlayerSprite and nested styled components.
      Component namedPlayerHead =
          Component.object(new PlayerSprite(ResolvableProfile.createUnresolved("Steve"), true));
      Component styledSystemChat =
          Component.empty()
              .append(namedPlayerHead)
              .append(Component.literal(" Server announcement").withStyle(ChatFormatting.GOLD));
      assertFalse(Minescript.onClientChatReceived(styledSystemChat));
      assertEquals(2, job.receivedEvents.size());
      assertEquals("[Steve head] Server announcement", job.receivedEvents.get(1).message);

      // Regular player chat message continues to be delivered once.
      Component playerChat = Component.literal("<Alex> hello world");
      assertFalse(Minescript.onClientChatReceived(playerChat));
      assertEquals(3, job.receivedEvents.size());
      assertEquals("<Alex> hello world", job.receivedEvents.get(2).message);
    } finally {
      job.cancelOperation(listenerId);
      Minescript.config = previousConfig;
    }
  }

  private static final class RecordingJobControl implements JobControl {
    private final int jobId;
    private final Map<Long, Operation> operations = new HashMap<>();
    private final List<ChatEvent> receivedEvents = new ArrayList<>();

    RecordingJobControl(int jobId) {
      this.jobId = jobId;
    }

    @Override
    public int jobId() {
      return jobId;
    }

    @Override
    public Optional<Integer> parentJobId() {
      return Optional.empty();
    }

    @Override
    public ScriptConfig.BoundCommand boundCommand() {
      return null;
    }

    @Override
    public JobState state() {
      return JobState.RUNNING;
    }

    @Override
    public String jobSummary() {
      return "test-job-" + jobId;
    }

    @Override
    public void yield() {}

    @Override
    public boolean suspend() {
      return false;
    }

    @Override
    public boolean resume() {
      return false;
    }

    @Override
    public void requestKill() {}

    @Override
    public Queue<Message> renderQueue() {
      return new ArrayDeque<>();
    }

    @Override
    public Queue<Message> tickQueue() {
      return new ArrayDeque<>();
    }

    @Override
    public boolean respond(long functionCallId, ScriptValue value, boolean finalReply) {
      if (value.get() instanceof ChatEvent chatEvent) {
        receivedEvents.add(chatEvent);
      }
      return true;
    }

    @Override
    public boolean raiseException(long functionCallId, Exception exception) {
      return true;
    }

    @Override
    public void processStdout(String text) {}

    @Override
    public void processStderr(String text) {}

    @Override
    public void addOperation(long opId, Operation op) {
      operations.put(opId, op);
    }

    @Override
    public boolean cancelOperation(long opId) {
      Operation op = operations.remove(opId);
      if (op != null) {
        op.cancel();
        return true;
      }
      return false;
    }

    @Override
    public void logJobException(Exception e) {}
  }
}
