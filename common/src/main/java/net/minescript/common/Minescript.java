// SPDX-FileCopyrightText: © 2022-2027 Greg Christiana <maxuser@minescript.net>
// SPDX-License-Identifier: GPL-3.0-only

package net.minescript.common;

import static net.minescript.common.CommandSyntax.parseCommand;
import static net.minescript.common.CommandSyntax.quoteCommand;
import static net.minescript.common.CommandSyntax.quoteString;

import com.google.common.collect.ImmutableList;
import com.google.common.collect.ImmutableSet;
import com.google.gson.Gson;
import com.google.gson.GsonBuilder;
import com.google.gson.JsonArray;
import com.google.gson.JsonElement;
import com.google.gson.JsonNull;
import com.google.gson.JsonObject;
import com.google.gson.JsonParser;
import com.google.gson.JsonPrimitive;
import com.mojang.blaze3d.platform.InputConstants;
import com.mojang.serialization.JsonOps;
import io.netty.channel.ChannelFutureListener;
import java.io.BufferedReader;
import java.io.File;
import java.io.FileReader;
import java.io.FileWriter;
import java.io.IOException;
import java.io.InputStreamReader;
import java.lang.reflect.Array;
import java.nio.file.Files;
import java.nio.file.InvalidPathException;
import java.nio.file.Path;
import java.nio.file.Paths;
import java.time.Duration;
import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collection;
import java.util.Collections;
import java.util.Deque;
import java.util.HashMap;
import java.util.HashSet;
import java.util.IdentityHashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Optional;
import java.util.OptionalDouble;
import java.util.OptionalInt;
import java.util.OptionalLong;
import java.util.Queue;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.function.Function;
import java.util.function.Predicate;
import java.util.regex.Pattern;
import java.util.stream.Collectors;
import net.minecraft.SharedConstants;
import net.minecraft.client.KeyMapping;
import net.minecraft.client.Minecraft;
import net.minecraft.client.Screenshot;
import net.minecraft.client.gui.components.EditBox;
import net.minecraft.client.gui.screens.ChatScreen;
import net.minecraft.client.gui.screens.Screen;
import net.minecraft.client.gui.screens.inventory.AbstractContainerScreen;
import net.minecraft.client.multiplayer.ClientPacketListener;
import net.minecraft.client.renderer.debug.DebugRenderer;
import net.minecraft.commands.arguments.EntityAnchorArgument;
import net.minecraft.core.BlockPos;
import net.minecraft.core.RegistryAccess;
import net.minecraft.network.Connection;
import net.minecraft.network.chat.Component;
import net.minecraft.network.chat.ComponentSerialization;
import net.minecraft.network.protocol.Packet;
import net.minecraft.world.entity.Entity;
import net.minecraft.world.InteractionHand;
import net.minecraft.world.inventory.AbstractContainerMenu;
import net.minecraft.world.inventory.ContainerInput;
import net.minecraft.world.inventory.Slot;
import net.minecraft.world.item.ItemStack;
import net.minecraft.world.level.Level;
import net.minecraft.world.level.LevelAccessor;
import net.minecraft.world.level.block.state.BlockState;
import net.minecraft.world.level.chunk.ChunkAccess;
import net.minecraft.world.phys.BlockHitResult;
import net.minecraft.world.phys.HitResult;
import net.minecraft.world.phys.Vec3;
import net.minecraft.world.timeline.Timeline;
import net.minecraft.world.timeline.Timelines;
import net.minescript.common.CommandSyntax.Token;
import net.minescript.common.blocks.BlockPositionReader;
import net.minescript.common.blocks.BlockRegionReader;
import net.minescript.common.blocks.BlockSequenceReader;
import net.minescript.common.dataclasses.*;
import net.minescript.common.events.*;
import net.minescript.common.mappings.*;
import org.apache.logging.log4j.LogManager;
import org.apache.logging.log4j.Logger;
import org.lwjgl.sdl.SDLKeyboard;
import org.pyjinn.interpreter.InstructionLimitExceededException;
import org.pyjinn.interpreter.JavaAccessDeniedException;
import org.pyjinn.interpreter.JavaAccessDeniedHandler;
import org.pyjinn.interpreter.JavaAccessPolicy;
import org.pyjinn.interpreter.JavaAccessPolicy.AccessKind;
import org.pyjinn.interpreter.JavaAccessPolicy.AccessRequest;
import org.pyjinn.interpreter.Script;
import org.pyjinn.interpreter.TimeLimitExceededException;

public class Minescript {
  static final Logger LOGGER = LogManager.getLogger();

  public static Config config;

  // MINESCRIPT_DIR is relative to the minecraft directory which is the working directory.
  private static final String MINESCRIPT_DIR = "minescript";

  private enum FileOverwritePolicy {
    DO_NOT_OVERWRITE,
    OVERWRITTE
  }

  private static Platform platform;
  private static String version;
  private static Thread worldListenerThread;
  public static MappingsLoader mappingsLoader;

  public static void init(Platform platform) {
    Minescript.platform = platform;
    LOGGER.info("Starting Minescript on OS: {}", System.getProperty("os.name"));
    if (new File(MINESCRIPT_DIR).mkdir()) {
      LOGGER.info("Created minescript dir");
    }

    final String blockpacksDir = Paths.get(MINESCRIPT_DIR, "blockpacks").toString();
    if (new File(blockpacksDir).mkdir()) {
      LOGGER.info("Created minescript blockpacks dir");
    }

    var undoDir = new File(Paths.get(MINESCRIPT_DIR, "undo").toString());
    if (undoDir.exists()) {
      int numDeletedFiles = 0;
      LOGGER.info("Deleting undo files from previous run...");
      for (var undoFile : undoDir.listFiles()) {
        if (undoFile.getName().endsWith(".txt") || undoFile.getName().endsWith(".zip")) {
          if (undoFile.delete()) {
            ++numDeletedFiles;
          }
        }
      }
      LOGGER.info("{} undo file(s) deleted.", numDeletedFiles);
    }

    String lastRunVersion = getLastRunVersion();
    Minescript.version = getCurrentVersion();
    if (!version.equals(lastRunVersion)) {
      LOGGER.info(
          "Current version ({}) does not match last run version ({})",
          Minescript.version,
          lastRunVersion);

      LOGGER.info("Deleting files from version `{}` of Minescript...", lastRunVersion);
      deleteObsoleteFiles();

      LOGGER.info(
          "Loading files for current version `{}` of Minescript from jar resources...", version);
      loadMinescriptResources();
    }

    worldListenerThread =
        new Thread(Minescript::runWorldListenerThread, "minescript-world-listener");
    worldListenerThread.setDaemon(true);
    worldListenerThread.start();

    Path minescriptDir = Paths.get(System.getProperty("user.dir"), MINESCRIPT_DIR);
    if (System.getProperty("os.name").startsWith("Windows")) {
      copyJarResourceToFile(
          "windows_config.txt", minescriptDir, "config.txt", FileOverwritePolicy.DO_NOT_OVERWRITE);
    } else {
      copyJarResourceToFile(
          "posix_config.txt", minescriptDir, "config.txt", FileOverwritePolicy.DO_NOT_OVERWRITE);
    }

    config =
        new Config(MINESCRIPT_DIR, "config.txt", BUILTIN_COMMANDS, IGNORE_DIRS_FOR_COMPLETIONS);
    config.load();

    boolean isMinecraftClassObfuscated =
        !Minecraft.class.getName().equals("net.minecraft.client.Minecraft");
    mappingsLoader =
        new MappingsLoader(
            SharedConstants.getCurrentVersion().name(),
            platform.modLoaderName(),
            isMinecraftClassObfuscated);
    try {
      mappingsLoader.load();
    } catch (Exception e) {
      LOGGER.error("Error loading mappings: {}", e.toString());
    }
  }

  public static void reloadMappings() throws Exception {
    mappingsLoader.load();
  }

  // TODO(maxuser): Allow this to be controlled via config.
  public static void enableDebugPyjinnLogging(boolean enable) {
    if (enable) {
      Script.setDebugLogger(
          (message, args) -> LOGGER.info("Pyjinn debug output: " + message.formatted(args)));
    } else {
      Script.setDebugLogger((message, args) -> {});
    }
  }

  private static void deleteObsoleteFiles() {
    Path minescriptDir = Paths.get(System.getProperty("user.dir"), MINESCRIPT_DIR);
    Path systemDir = minescriptDir.resolve("system");
    Path libDir = systemDir.resolve("lib");
    Path execDir = systemDir.resolve("exec");

    // Delete files that used to be stored directly within the `minescript` dir in legacy versions.
    deleteMinescriptFile(minescriptDir, "version.txt");
    deleteMinescriptFile(minescriptDir, "minescript.py");
    deleteMinescriptFile(libDir, "minescript.pyj"); // File appeared here before 5.0a4
    deleteMinescriptFile(minescriptDir, "minescript_runtime.py");
    deleteMinescriptFile(minescriptDir, "help.py");
    deleteMinescriptFile(minescriptDir, "copy.py");
    deleteMinescriptFile(minescriptDir, "paste.py");
    deleteMinescriptFile(minescriptDir, "eval.py");

    // Delete Python files replaced by Pyjinn equivalents in v5.0.
    deleteMinescriptFile(execDir, "eval.py");
  }

  private static void loadMinescriptResources() {
    Path systemDir = Paths.get(MINESCRIPT_DIR, "system");
    Path libDir = systemDir.resolve("lib");
    Path pyjDir = systemDir.resolve("pyj");
    Path execDir = systemDir.resolve("exec");

    new File(libDir.toString()).mkdirs();
    new File(pyjDir.toString()).mkdirs();
    new File(execDir.toString()).mkdirs();

    copyJarResourceToFile("version.txt", systemDir, FileOverwritePolicy.OVERWRITTE);
    copyJarResourceToFile("system/lib/minescript.py", libDir, FileOverwritePolicy.OVERWRITTE);
    copyJarResourceToFile("system/lib/java.py", libDir, FileOverwritePolicy.OVERWRITTE);
    copyJarResourceToFile(
        "system/lib/minescript_runtime.py", libDir, FileOverwritePolicy.OVERWRITTE);
    copyJarResourceToFile("system/pyj/minescript.py", pyjDir, FileOverwritePolicy.OVERWRITTE);
    copyJarResourceToFile("system/pyj/sys.py", pyjDir, FileOverwritePolicy.OVERWRITTE);
    copyJarResourceToFile("system/pyj/math.py", pyjDir, FileOverwritePolicy.OVERWRITTE);
    copyJarResourceToFile("system/pyj/json.py", pyjDir, FileOverwritePolicy.OVERWRITTE);
    copyJarResourceToFile("system/pyj/pathlib.py", pyjDir, FileOverwritePolicy.OVERWRITTE);
    copyJarResourceToFile("system/pyj/atexit.py", pyjDir, FileOverwritePolicy.OVERWRITTE);
    copyJarResourceToFile("system/exec/help.py", execDir, FileOverwritePolicy.OVERWRITTE);
    copyJarResourceToFile("system/exec/copy_blocks.py", execDir, FileOverwritePolicy.OVERWRITTE);
    copyJarResourceToFile("system/exec/paste.py", execDir, FileOverwritePolicy.OVERWRITTE);
    copyJarResourceToFile(
        "system/exec/install_mappings.pyj", execDir, FileOverwritePolicy.OVERWRITTE);
    copyJarResourceToFile("system/exec/eval.pyj", execDir, FileOverwritePolicy.OVERWRITTE);
    copyJarResourceToFile("system/exec/pyeval.py", execDir, FileOverwritePolicy.OVERWRITTE);
    copyJarResourceToFile("system/exec/interpreter.pyj", execDir, FileOverwritePolicy.OVERWRITTE);
    copyJarResourceToFile("system/exec/pyinterpreter.py", execDir, FileOverwritePolicy.OVERWRITTE);
  }

  private static void deleteMinescriptFile(Path dir, String fileName) {
    var fileToDelete = new File(dir.resolve(fileName).toString());
    if (fileToDelete.exists()) {
      if (fileToDelete.delete()) {
        LOGGER.info("Deleted obsolete file: `{}`", fileToDelete.getPath());
      }
    }
  }

  private static void cancelOrphanedOperations(
      Set<Integer> jobIdsToKeep, EventDispatcher eventDispatcher) {
    if (!eventDispatcher.isEmpty()) {
      LOGGER.info(
          "Cancelling orphaned operations when exiting world (excluding jobs with 'world' event"
              + " listeners): {}",
          eventDispatcher.entrySet().stream()
              .filter(e -> !jobIdsToKeep.contains(e.getValue().jobId()))
              .map(e -> String.format("%s %s", e.getValue().name(), e.getKey()))
              .collect(Collectors.toList()));

      // Stash values in a new list so that the operations map isn't modified while being
      // iterated/streamed, because Job.Operation::cancel removes a listener from the map.
      new ArrayList<>(eventDispatcher.values())
          .stream()
              .forEach(
                  op -> {
                    if (!jobIdsToKeep.contains(op.jobId())) {
                      op.cancel();
                    }
                  });
    }
  }

  private static void killAllJobs() {
    // Find all the jobs that have "world" event listeners and keep them alive.
    var jobIdsToKeep =
        new HashSet<>(worldListeners.keySet().stream().map(key -> key.jobId()).toList());

    for (var job : jobs.getMap().values()) {
      if (jobIdsToKeep.contains(job.jobId())) {
        LOGGER.info(
            "Keeping job alive because it has a world event listener: {}", job.jobSummary());
      } else {
        LOGGER.info("Killing job that has no world event listener: {}", job.jobSummary());
        job.requestKill();
      }
    }

    // Job operations should have been cleaned up when killing jobs, but the jobs killed above might
    // still be in the process of shutting down, or operations may have been leaked accidentally.
    // Clear any leaked operations here.
    for (var dispatcher : eventDispatchers.values()) {
      cancelOrphanedOperations(jobIdsToKeep, dispatcher);
    }

    customNickname = null;
  }

  private static AtomicBoolean autorunHandled = new AtomicBoolean(false);

  private static void runWorldListenerThread() {
    final int millisToSleep = 1000;
    var minecraft = Minecraft.getInstance();
    boolean noWorld = (minecraft.level == null);
    while (true) {
      boolean noWorldNow = (minecraft.level == null);
      if (noWorld != noWorldNow) {
        if (noWorldNow) {
          // TODO(maxuser): It's not safe to call these listeners outside of the render thread. Can
          // this be processed on the render thread even when there's no current world? Where would
          // job stdout and stderr show up? Redirected to the log file?
          onWorldConnectionChange(false);
          autorunHandled.set(false);
          LOGGER.info("Exited world");
          killAllJobs();
          systemMessageQueue.clear();
        } else {
          LOGGER.info("Entered world");
          onWorldConnectionChange(true);
        }
        noWorld = noWorldNow;
      }
      try {
        Thread.sleep(millisToSleep);
      } catch (InterruptedException e) {
        systemMessageQueue.logException(e);
      }
    }
  }

  private static void onWorldConnectionChange(boolean connected) {
    if (worldListeners.isEmpty()) {
      return;
    }
    var cycles = openPyjinnExecutionCycles();
    try {
      ScriptValue eventValue = null;
      for (var listener : worldListeners.values()) {
        if (listener.isActive()) {
          if (eventValue == null) {
            var event = new WorldEvent();
            event.connected = connected;
            event.time = System.currentTimeMillis() / 1000.;
            eventValue = ScriptValue.of(event);
          }
          listener.respond(eventValue);
        }
      }
    } finally {
      closePyjinnExecutionCycles(cycles);
    }
  }

  private static Gson GSON = new GsonBuilder().serializeNulls().create();

  private static String getCurrentVersion() {
    try (var in = Minescript.class.getResourceAsStream("/version.txt");
        var reader = new BufferedReader(new InputStreamReader(in))) {
      return reader.readLine().strip();
    } catch (IOException e) {
      LOGGER.error("Exception loading version resource: {}", e.toString());
      return "";
    }
  }

  private static final String LEGACY_VERSION = "legacy";

  private static String getLastRunVersion() {
    Path legacyVersionPath = Paths.get(MINESCRIPT_DIR, "version.txt");
    if (Files.exists(legacyVersionPath)) {
      return LEGACY_VERSION; // Doesn't matter what's in the legacy version file. It's out of date.
    }

    Path versionPath = Paths.get(MINESCRIPT_DIR, "system", "version.txt");
    if (!Files.exists(versionPath)) {
      return "";
    }
    try {
      return Files.readString(versionPath).strip();
    } catch (IOException e) {
      LOGGER.error("Exception loading version file: {}", e.toString());
      return "";
    }
  }

  /** Copies resource from jar to a same-named file in the minescript dir.. */
  private static void copyJarResourceToFile(
      String resourcePath, Path dir, FileOverwritePolicy overwritePolicy) {
    // The rhs expression works even when '/' isn't found, because -1 + 1 = 0.
    String filename = resourcePath.substring(resourcePath.lastIndexOf('/') + 1);
    copyJarResourceToFile(resourcePath, dir, filename, overwritePolicy);
  }

  /** Copies resource from jar to a file in the minescript dir. */
  private static void copyJarResourceToFile(
      String resourceName, Path dir, String fileName, FileOverwritePolicy overwritePolicy) {
    Path filePath = dir.resolve(fileName);
    if (Files.exists(filePath)) {
      switch (overwritePolicy) {
        case OVERWRITTE:
          try {
            Files.delete(filePath);
          } catch (IOException e) {
            LOGGER.error("Failed to delete file to be overwritten: {}", filePath);
            return;
          }
          LOGGER.info("Deleted outdated file: {}", filePath);
          break;
        case DO_NOT_OVERWRITE:
          return;
      }
    }
    try (var in = Minescript.class.getResourceAsStream("/" + resourceName);
        var reader = new BufferedReader(new InputStreamReader(in));
        var writer = new FileWriter(filePath.toString())) {
      reader.transferTo(writer);
      LOGGER.info("Copied jar resource \"{}\" to \"{}\"", resourceName, filePath);
    } catch (IOException e) {
      LOGGER.error("Failed to copy jar resource \"{}\" to \"{}\"", resourceName, filePath);
    }
  }

  private static final ImmutableList<String> BUILTIN_COMMANDS =
      ImmutableList.of(
          "help",
          "ls",
          "copy",
          "jobs",
          "suspend",
          "z", // alias for suspend
          "resume",
          "killjob",
          "undo",
          "which",
          "config",
          "reload_mappings",
          "reload_minescript_resources");

  private static final ImmutableSet<String> IGNORE_DIRS_FOR_COMPLETIONS =
      ImmutableSet.of("blockpacks", "undo");

  private static final Pattern TILDE_RE = Pattern.compile("^~([-\\+]?)([0-9]*)$");

  private static String tildeParamToNumber(String param, double playerPosition) {
    var match = TILDE_RE.matcher(param);
    if (match.find()) {
      return String.valueOf(
          (int) playerPosition
              + (match.group(1).equals("-") ? -1 : 1)
                  * (match.group(2).isEmpty() ? 0 : Integer.valueOf(match.group(2))));
    } else {
      systemMessageQueue.logUserError("Cannot parse tilde-param: \"{}\"", param);
      return String.valueOf((int) playerPosition);
    }
  }

  private static String[] substituteMinecraftVars(String[] originalCommand) {
    String[] command = Arrays.copyOf(originalCommand, originalCommand.length);
    var player = Minecraft.getInstance().player;
    List<Integer> tildeParamPositions = new ArrayList<>();
    int consecutiveTildes = 0;
    for (int i = 0; i < command.length; ++i) {
      if (TILDE_RE.matcher(command[i]).find()) {
        consecutiveTildes++;
        tildeParamPositions.add(i);
      } else {
        if (consecutiveTildes % 3 != 0) {
          systemMessageQueue.logUserError(
              "Expected number of consecutive tildes to be a multple of 3, but got {}.",
              consecutiveTildes);
          break;
        }
        consecutiveTildes = 0;
      }

      if (command[i].matches(".*\\$x\\b.*")) {
        LOGGER.info("$x matched command arg[" + i + "]: \"" + command[i] + "\"");
        command[i] = command[i].replaceAll("\\$x\\b", String.valueOf(player.getX()));
        LOGGER.info("command arg[" + i + "] substituted: \"" + command[i] + "\"");
      }
      if (command[i].matches(".*\\$y\\b.*")) {
        LOGGER.info("$y matched command arg[" + i + "]: \"" + command[i] + "\"");
        command[i] = command[i].replaceAll("\\$y\\b", String.valueOf(player.getY()));
        LOGGER.info("command arg[" + i + "] substituted: \"" + command[i] + "\"");
      }
      if (command[i].matches(".*\\$z\\b.*")) {
        LOGGER.info("$z matched command arg[" + i + "]: \"" + command[i] + "\"");
        command[i] = command[i].replaceAll("\\$z\\b", String.valueOf(player.getZ()));
        LOGGER.info("command arg[" + i + "] substituted: \"" + command[i] + "\"");
      }
    }

    if (consecutiveTildes % 3 != 0) {
      systemMessageQueue.logUserError(
          "Expected number of consecutive tildes to be a multple of 3, but got {}.",
          consecutiveTildes);
      return command;
    }

    // Substitute x, y, z into tildeParamPositions.
    int tildeCount = 0;
    for (int tildePos : tildeParamPositions) {
      switch (tildeCount++ % 3) {
        case 0:
          command[tildePos] = tildeParamToNumber(command[tildePos], player.getX());
          break;
        case 1:
          command[tildePos] = tildeParamToNumber(command[tildePos], player.getY());
          break;
        case 2:
          command[tildePos] = tildeParamToNumber(command[tildePos], player.getZ());
          break;
      }
    }

    return command;
  }

  interface UndoableAction {
    int originalJobId();

    void onOriginalJobDone();

    String[] originalCommand();

    String[] derivativeCommand();

    void processCommandToUndo(Level level, Message output);

    void enqueueCommands(Queue<Message> messageQueue);
  }

  static class UndoableActionBlockPack implements UndoableAction {
    private static String UNDO_DIR = Paths.get(MINESCRIPT_DIR, "undo").toString();

    private volatile int originalJobId; // ID of the job that this undoes.
    private String[] originalCommand;
    private final long startTimeMillis;
    private BlockPacker blockpacker = new BlockPacker();
    private final Set<Position> blocks = new HashSet<>();
    private String blockpackFilename;
    private boolean undone = false;

    // coords and pos are reused to avoid lots of small object instantiations.
    private int[] coords = new int[6];
    private BlockPos.MutableBlockPos pos = new BlockPos.MutableBlockPos();

    private static class Position {
      public final int x;
      public final int y;
      public final int z;

      public Position(int x, int y, int z) {
        this.x = x;
        this.y = y;
        this.z = z;
      }

      @Override
      public int hashCode() {
        return Objects.hash(x, y, z);
      }

      @Override
      public boolean equals(Object o) {
        if (this == o) {
          return true;
        }
        if (!(o instanceof Position)) {
          return false;
        }
        Position other = (Position) o;
        return x == other.x && y == other.y && z == other.z;
      }
    }

    public UndoableActionBlockPack(int originalJobId, String[] originalCommand) {
      this.originalJobId = originalJobId;
      this.originalCommand = originalCommand;
      this.startTimeMillis = System.currentTimeMillis();
    }

    public int originalJobId() {
      return originalJobId;
    }

    public synchronized void onOriginalJobDone() {
      originalJobId = -1;

      if (!blocks.isEmpty()) {
        // Write undo BlockPack to a file and clear in-memory commands queue.
        new File(UNDO_DIR).mkdirs();
        blockpackFilename = Paths.get(UNDO_DIR, startTimeMillis + ".zip").toString();
        blockpacker.comments().put("source command", "undo");
        blockpacker.comments().put("command to undo", quoteCommand(originalCommand));
        var blockpack = blockpacker.pack();
        try {
          blockpack.writeZipFile(blockpackFilename);
        } catch (Exception e) {
          systemMessageQueue.logException(e);
        }
        blockpacker = null;
        blocks.clear();
      }
    }

    public String[] originalCommand() {
      return originalCommand;
    }

    public String[] derivativeCommand() {
      String[] derivative = new String[2];
      derivative[0] = "\\undo";
      derivative[1] = "(" + String.join(" ", originalCommand) + ")";
      return derivative;
    }

    public synchronized void processCommandToUndo(Level level, Message output) {
      if (output.type() != Message.Type.MINECRAFT_COMMAND) {
        return;
      }
      String command = output.value();
      if (command.startsWith("setblock ") && getSetblockCoords(command, coords)) {
        String block =
            BlockPositionReader.getBlockStateString(
                level, pos.set(coords[0], coords[1], coords[2]));
        if (block != null) {
          if (!addBlockToUndoQueue(coords[0], coords[1], coords[2], block)) {
            return;
          }
        }
      } else if (command.startsWith("fill ") && getFillCoords(command, coords)) {
        int x0 = coords[0];
        int y0 = coords[1];
        int z0 = coords[2];
        int x1 = coords[3];
        int y1 = coords[4];
        int z1 = coords[5];
        for (int x = x0; x <= x1; x++) {
          for (int y = y0; y <= y1; y++) {
            for (int z = z0; z <= z1; z++) {
              String block = BlockPositionReader.getBlockStateString(level, pos.set(x, y, z));
              if (block != null) {
                if (!addBlockToUndoQueue(x, y, z, block)) {
                  return;
                }
              }
            }
          }
        }
      }
    }

    private boolean addBlockToUndoQueue(int x, int y, int z, String block) {
      if (undone) {
        LOGGER.error(
            "Cannot add command to undoable action after already undone: {}",
            String.join(" ", originalCommand));
        return false;
      }
      // For a given position, add only the first block, because that's the
      // block that needs to be restored at that position during an undo operation.
      if (blocks.add(new Position(x, y, z))) {
        blockpacker.setblock(x, y, z, block);
      }
      return true;
    }

    public synchronized void enqueueCommands(Queue<Message> messageQueue) {
      undone = true;
      int[] nullRotation = null;
      int[] nullOffset = null;
      if (blockpackFilename == null) {
        blockpacker
            .pack()
            .getBlockCommands(
                nullRotation, nullOffset, s -> messageQueue.add(Message.createMinecraftCommand(s)));
        blockpacker = null;
        blocks.clear();
      } else {
        try {
          BlockPack.readZipFile(blockpackFilename)
              .getBlockCommands(
                  nullRotation,
                  nullOffset,
                  s -> messageQueue.add(Message.createMinecraftCommand(s)));
        } catch (Exception e) {
          systemMessageQueue.logException(e);
        }
      }
    }
  }

  static class UndoTask implements Task {
    private final UndoableAction undo;

    public UndoTask(UndoableAction undo) {
      this.undo = undo;
    }

    @Override
    public int run(ScriptConfig.BoundCommand command, JobControl job) {
      undo.enqueueCommands(job.tickQueue());
      return 0;
    }
  }

  static class JobManager {
    private final Map<Integer, JobControl> jobMap = new ConcurrentHashMap<>();
    private int nextJobId = 1;

    // Map from ID of original job (not an undo) to its corresponding undo, if applicable.
    private final Map<Integer, UndoableAction> jobUndoMap =
        new ConcurrentHashMap<Integer, UndoableAction>();

    private final Deque<UndoableAction> undoStack = new ArrayDeque<>();

    public void createPyjinnJob(ScriptConfig.BoundCommand command, List<Token> nextCommand) {
      try {
        String scriptCode = Files.readString(command.scriptPath());
        int jobId = allocateJobId();
        var job =
            PyjinnScript.createJob(
                jobId,
                /* parentJobId= */ Optional.empty(),
                command,
                scriptCode,
                config,
                systemMessageQueue,
                mappingsLoader.get(),
                /* autoExit= */ true,
                () -> finishJob(jobId, nextCommand));
        jobMap.put(job.jobId(), job);
        job.start();
      } catch (Exception e) {
        systemMessageQueue.logException(e);
      }
    }

    public Script createPyjinnSubjob(
        Job.SubprocessJob parentJob, long opId, String scriptName, String scriptCode)
        throws Exception {
      var parentCommand = parentJob.boundCommand();
      var childCommand =
          new ScriptConfig.BoundCommand(
              parentCommand.scriptPath(), new String[] {scriptName}, parentCommand.redirects());
      int jobId = allocateJobId();
      var scriptJob =
          PyjinnScript.createJob(
              jobId,
              Optional.of(parentJob.jobId()),
              childCommand,
              scriptCode,
              config,
              systemMessageQueue,
              mappingsLoader.get(),
              parentJob.javaAccessPolicy(),
              parentJob.eventAccessPolicy(),
              /* autoExit= */ false,
              () -> finishJob(jobId, /* nextCommand= */ List.of()));
      jobMap.put(scriptJob.jobId(), scriptJob);
      parentJob.addOperation(opId, new PyjinnScriptOperation(scriptName, scriptJob));
      scriptJob.start();
      return scriptJob.script();
    }

    private class PyjinnScriptOperation implements Job.Operation {
      private final String name;
      private final PyjinnScript.PyjinnJob job;
      private final AtomicBoolean done = new AtomicBoolean(false);

      PyjinnScriptOperation(String name, PyjinnScript.PyjinnJob job) {
        this.name = name;
        this.job = job;
        job.script().atExit(status -> done.set(true));
      }

      @Override
      public String name() {
        return name;
      }

      @Override
      public void suspend() {
        job.suspend();
      }

      @Override
      public boolean resumeAndCheckDone() {
        job.resume();
        return done.get();
      }

      @Override
      public void cancel() {
        job.script().exit(0);
      }
    }

    public void createSubprocessJob(ScriptConfig.BoundCommand command, List<Token> nextCommand) {
      int jobId = allocateJobId();
      String fallbackName = command.command().length > 0 ? command.command()[0] : "<stdin>";
      var accessPolicy =
          config
              .permissionsConfig()
              .createJavaAccessPolicyForScript(
                  command.scriptPath(), fallbackName, systemMessageQueue);
      var eventAccessPolicy =
          config
              .permissionsConfig()
              .createEventAccessPolicyForScript(
                  command.scriptPath(), fallbackName, systemMessageQueue);
      var job =
          new Job.SubprocessJob(
              jobId,
              /* parentJobId= */ Optional.empty(),
              command,
              new SubprocessTask(config),
              config,
              systemMessageQueue,
              Minescript::processScriptFunction,
              accessPolicy,
              eventAccessPolicy,
              () -> finishJob(jobId, nextCommand));
      var undo = new UndoableActionBlockPack(job.jobId(), command.command());
      jobUndoMap.put(job.jobId(), undo);
      undoStack.addFirst(undo);
      jobMap.put(job.jobId(), job);
      job.start();
    }

    public Optional<UndoableAction> getUndoForJob(JobControl job) {
      var undo = jobUndoMap.get(job.jobId());
      if (undo == null) {
        return Optional.empty();
      }
      return Optional.of(undo);
    }

    public void startUndo() {
      var undo = undoStack.pollFirst();
      if (undo == null) {
        systemMessageQueue.logUserError("The undo stack is empty.");
        return;
      }

      // If the job being undone is still alive, kill it.
      int originalJobId = undo.originalJobId();
      if (originalJobId != -1) {
        var job = jobMap.get(undo.originalJobId());
        if (job != null) {
          job.requestKill();
        }
      }

      // TODO(maxuser): Migrate undo to Job.InprocessJob.
      int jobId = allocateJobId();
      var undoJob =
          new Job.SubprocessJob(
              jobId,
              /* parentJobId= */ Optional.empty(),
              new ScriptConfig.BoundCommand(
                  null, undo.derivativeCommand(), ScriptRedirect.Pair.DEFAULTS),
              new UndoTask(undo),
              config,
              systemMessageQueue,
              Minescript::processScriptFunction,
              JavaAccessPolicy.allowAll(),
              PermissionsConfig.EventAccessPolicy.allowAll(),
              () -> finishJob(jobId, Collections.emptyList()));
      jobMap.put(undoJob.jobId(), undoJob);
      undoJob.start();
    }

    private synchronized int allocateJobId() {
      if (jobMap.isEmpty()) {
        nextJobId = 1;
      }
      return nextJobId++;
    }

    private void finishJob(int jobId, List<Token> nextCommand) {
      var undo = jobUndoMap.remove(jobId);
      if (undo != null) {
        undo.onOriginalJobDone();
      }
      jobMap.remove(jobId);
      runParsedMinescriptCommand(nextCommand);
    }

    public Map<Integer, JobControl> getMap() {
      return jobMap;
    }
  }

  private static JobManager jobs = new JobManager();

  static void registerJobForTesting(JobControl job) {
    jobs.getMap().put(job.jobId(), job);
  }

  static void unregisterJobForTesting(int jobId) {
    jobs.getMap().remove(jobId);
  }

  static boolean hasJobForTesting(int jobId) {
    return jobs.getMap().containsKey(jobId);
  }

  static void clearJobsForTesting() {
    for (var job : List.copyOf(jobs.getMap().values())) {
      job.requestKill();
    }
    jobs.getMap().clear();
  }

  public static final SystemMessageQueue systemMessageQueue = new SystemMessageQueue();

  public static Script loadPyjinnScript(List<String> scriptCommand, String scriptCode)
      throws Exception {
    String[] argv = scriptCommand.toArray(String[]::new);
    String scriptName = argv.length > 0 ? argv[0] : "<stdin>";
    String normalizedScriptName =
        scriptName.toLowerCase().endsWith(".pyj") ? scriptName : scriptName + ".pyj";
    var accessPolicy =
        config
            .permissionsConfig()
            .createJavaAccessPolicyForScript(
                /* scriptPath= */ null, normalizedScriptName, systemMessageQueue);
    var eventAccessPolicy =
        config
            .permissionsConfig()
            .createEventAccessPolicyForScript(
                /* scriptPath= */ null, normalizedScriptName, systemMessageQueue);
    var instructionLimitPolicy =
        config
            .permissionsConfig()
            .createInstructionLimitPolicyForScript(
                /* scriptPath= */ null, normalizedScriptName, systemMessageQueue);
    var timeLimitPolicy =
        config
            .permissionsConfig()
            .createTimeLimitPolicyForScript(
                /* scriptPath= */ null, normalizedScriptName, systemMessageQueue);
    return PyjinnScript.loadScript(
        argv,
        scriptCode,
        config.scriptConfig().pyjinnImportPath(),
        mappingsLoader.get(),
        accessPolicy,
        eventAccessPolicy,
        instructionLimitPolicy,
        timeLimitPolicy);
  }

  private static boolean checkMinescriptDir() {
    Path minescriptDir = Paths.get(System.getProperty("user.dir"), MINESCRIPT_DIR);
    if (!Files.isDirectory(minescriptDir)) {
      systemMessageQueue.logUserError(
          "Minescript folder is missing. It should have been created at: {}", minescriptDir);
      return false;
    }
    return true;
  }

  public enum ParamType {
    INT,
    BOOL,
    STRING,
    VAR_ARGS // matches any number of optional args at the end of the arg list
  }

  private static boolean checkParamTypes(String[] command, ParamType... types) {
    if (types.length == 0 || types[types.length - 1] != ParamType.VAR_ARGS) {
      // No terminating varargs param.
      if (command.length - 1 != types.length) {
        return false;
      }
    } else {
      // Formal params have a terminating varargs param. The command name (which isn't a param) at
      // command[0] and varargs at types[types.length - 1] don't count toward the number of params
      // to compare. (Technically there's no need to subtract one from each side, but being more
      // explicit about what's being compared is arguably more clear.)
      if (command.length - 1 < types.length - 1) {
        return false;
      }
    }

    for (int i = 0; i < types.length; i++) {
      if (types[i] == ParamType.VAR_ARGS) {
        break;
      }
      String param = command[i + 1];
      switch (types[i]) {
        case INT:
          try {
            Integer.valueOf(param);
          } catch (NumberFormatException e) {
            return false;
          }
          break;
        case BOOL:
          if (!param.equals("true") && !param.equals("false")) {
            return false;
          }
          break;
        case STRING:
          // Do nothing. String params are always valid.
          break;
      }
    }
    return true;
  }

  private static String getParamsAsString(String[] command) {
    var result = new StringBuilder();
    for (int i = 1; i < command.length; i++) {
      if (result.length() > 0) {
        result.append(' ');
      }
      result.append(quoteString(command[i]));
    }
    return result.toString();
  }

  private static void listJobs(boolean allJobs) {
    if (jobs.getMap().isEmpty()) {
      systemMessageQueue.logUserInfo("There are no jobs running.");
      return;
    }
    for (var job : jobs.getMap().values()) {
      if (allJobs || job.parentJobId().isEmpty()) {
        systemMessageQueue.logUserInfo(job.toString());
      }
    }
  }

  private static void suspendJob(OptionalInt jobId) {
    if (jobId.isPresent()) {
      // Suspend specified job.
      var job = jobs.getMap().get(jobId.getAsInt());
      if (job == null) {
        systemMessageQueue.logUserError(
            "No job with ID {}. Use \\jobs to list jobs.", jobId.getAsInt());
        return;
      }
      if (job.suspend()) {
        systemMessageQueue.logUserInfo("Job suspended: {}", job.jobSummary());
      }
    } else {
      // Suspend all jobs.
      for (var job : jobs.getMap().values()) {
        if (job.suspend()) {
          systemMessageQueue.logUserInfo("Job suspended: {}", job.jobSummary());
        }
      }
    }
  }

  private static void resumeJob(OptionalInt jobId) {
    if (jobId.isPresent()) {
      // Resume specified job.
      var job = jobs.getMap().get(jobId.getAsInt());
      if (job == null) {
        systemMessageQueue.logUserError(
            "No job with ID {}. Use \\jobs to list jobs.", jobId.getAsInt());
        return;
      }
      if (job.resume()) {
        systemMessageQueue.logUserInfo("Job resumed: {}", job.jobSummary());
      }
    } else {
      // Resume all jobs.
      for (var job : jobs.getMap().values()) {
        if (job.resume()) {
          systemMessageQueue.logUserInfo("Job resumed: {}", job.jobSummary());
        }
      }
    }
  }

  private static void killJob(int jobId) {
    if (jobId == -1) {
      // Special pseudo job ID -1 kills all jobs.
      for (var job : jobs.getMap().values()) {
        job.requestKill();
      }
      return;
    }
    var job = jobs.getMap().get(jobId);
    if (job == null) {
      systemMessageQueue.logUserError("No job with ID {}. Use \\jobs to list jobs.", jobId);
      return;
    }
    job.requestKill();
    systemMessageQueue.logUserInfo("Removed job: {}", job.jobSummary());
  }

  private static Pattern SETBLOCK_COMMAND_RE =
      Pattern.compile("setblock ([^ ]+) ([^ ]+) ([^ ]+).*");

  private static boolean getSetblockCoords(String setblockCommand, int[] coords) {
    var match = SETBLOCK_COMMAND_RE.matcher(setblockCommand);
    if (!match.find()) {
      return false;
    }
    if (setblockCommand.contains("~")) {
      systemMessageQueue.logUserInfo("Warning: /setblock commands with ~ syntax cannot be undone.");
      systemMessageQueue.logUserInfo("           Use minescript.player_position() instead.");
      return false;
    }
    try {
      coords[0] = Integer.valueOf(match.group(1));
      coords[1] = Integer.valueOf(match.group(2));
      coords[2] = Integer.valueOf(match.group(3));
    } catch (NumberFormatException e) {
      systemMessageQueue.logUserError(
          "Error: invalid number format for /setblock coordinates: {} {} {}",
          match.group(1),
          match.group(2),
          match.group(3));
      return false;
    }
    return true;
  }

  private static Pattern FILL_COMMAND_RE =
      Pattern.compile("fill ([^ ]+) ([^ ]+) ([^ ]+) ([^ ]+) ([^ ]+) ([^ ]+).*");

  private static boolean getFillCoords(String fillCommand, int[] coords) {
    var match = FILL_COMMAND_RE.matcher(fillCommand);
    if (!match.find()) {
      return false;
    }
    if (fillCommand.contains("~")) {
      systemMessageQueue.logUserError("Warning: /fill commands with ~ syntax cannot be undone.");
      systemMessageQueue.logUserError("           Use minescript.player_position() instead.");
      return false;
    }
    coords[0] = Integer.valueOf(match.group(1));
    coords[1] = Integer.valueOf(match.group(2));
    coords[2] = Integer.valueOf(match.group(3));
    coords[3] = Integer.valueOf(match.group(4));
    coords[4] = Integer.valueOf(match.group(5));
    coords[5] = Integer.valueOf(match.group(6));
    return true;
  }

  public static final String[] EMPTY_STRING_ARRAY = {};

  private static void runMinescriptCommand(String commandLine) {
    try {
      if (!checkMinescriptDir()) {
        return;
      }

      // Check if config needs to be reloaded.
      if (config.load()) {
        reportConfigLoadErrors();
      }

      List<Token> tokens = parseCommand(commandLine);

      if (tokens.isEmpty()) {
        systemMessageQueue.add(
            Message.fromJsonFormattedText(
                "{\"text\":\"Technoblade never dies.\",\"color\":\"dark_red\",\"bold\":true}"));
        return;
      }

      runParsedMinescriptCommand(tokens);

    } catch (RuntimeException e) {
      systemMessageQueue.logException(e);
    }
  }

  private static boolean printBuiltinHelp(String command) {
    switch (command) {
      case "help":
        systemMessageQueue.logUserInfo("{} (built-in command)", command);
        systemMessageQueue.logUserInfo("Usage: \\help [command]");
        systemMessageQueue.logUserInfo("Prints documentation for the given command,");
        systemMessageQueue.logUserInfo("or this documentation if no command is given.");
        return true;
      case "ls":
        systemMessageQueue.logUserInfo("{} (built-in command)", command);
        systemMessageQueue.logUserInfo("Usage: \\ls");
        systemMessageQueue.logUserInfo("Lists available commands.");
        return true;
      case "copy":
        systemMessageQueue.logUserInfo("{} (built-in command)", command);
        systemMessageQueue.logUserInfo("Usage: \\copy ...");
        systemMessageQueue.logUserInfo("Alias for the built-in `copy_blocks` script.");
        return true;
      case "jobs":
        systemMessageQueue.logUserInfo("{} (built-in command)", command);
        systemMessageQueue.logUserInfo("Usage: \\jobs [all]");
        systemMessageQueue.logUserInfo("Lists currently running (or suspended) script jobs.");
        return true;
      case "suspend":
        systemMessageQueue.logUserInfo("{} (built-in command) (alias: `z`)", command);
        systemMessageQueue.logUserInfo("Usage: \\suspend [jobID]");
        systemMessageQueue.logUserInfo(
            "Suspends the job with the given ID, or all jobs if none given.");
        return true;
      case "z":
        systemMessageQueue.logUserInfo("{} (built-in command)", command);
        systemMessageQueue.logUserInfo("Usage: \\z [jobID]");
        systemMessageQueue.logUserInfo("Alias for `\\suspend [jobID]`.");
        return true;
      case "resume":
        systemMessageQueue.logUserInfo("{} (built-in command)", command);
        systemMessageQueue.logUserInfo("Usage: \\resume [jobID]");
        systemMessageQueue.logUserInfo("Resumes the suspended job with the given ID.");
        return true;
      case "killjob":
        systemMessageQueue.logUserInfo("{} (built-in command)", command);
        systemMessageQueue.logUserInfo("Usage: \\killjob [jobID]");
        systemMessageQueue.logUserInfo("Kills the job with the given ID.");
        return true;
      case "undo":
        systemMessageQueue.logUserInfo("{} (built-in command)", command);
        systemMessageQueue.logUserInfo("Usage: \\undo");
        systemMessageQueue.logUserInfo(
            "Undoes the setblock and fill commands of the most recent job.");
        systemMessageQueue.logUserInfo("`undo` can be run multiple times to undo multiple jobs.");
        return true;
      case "which":
        systemMessageQueue.logUserInfo("{} (built-in command)", command);
        systemMessageQueue.logUserInfo("Usage: \\which [command]");
        systemMessageQueue.logUserInfo("Prints the location of the given command.");
        return true;
      case "config":
        systemMessageQueue.logUserInfo("{} (built-in command)", command);
        systemMessageQueue.logUserInfo("Usage: \\config [name [value]]");
        systemMessageQueue.logUserInfo("`\\config`: lists all config values");
        systemMessageQueue.logUserInfo("`\\config name`: echoes the value of the named variable");
        systemMessageQueue.logUserInfo(
            "`\\config name value`: sets the value of the named variable");
        return true;
      case "reload_mappings":
        systemMessageQueue.logUserInfo("{} (built-in command)", command);
        systemMessageQueue.logUserInfo("Usage: \\reload_mappings");
        systemMessageQueue.logUserInfo("Reloads mappings files from `minescript/mappings` dir.");
        return true;
      case "reload_minescript_resources":
        systemMessageQueue.logUserInfo("{} (built-in command)", command);
        systemMessageQueue.logUserInfo("Usage: \\reload_minescript_resources");
        systemMessageQueue.logUserInfo(
            "Reloads resources from the Minescript jar to the `minescript` dir.");
        return true;
      default:
        return false;
    }
  }

  private static void runParsedMinescriptCommand(List<Token> tokens) {
    if (tokens.isEmpty()) {
      return;
    }

    try {
      // Split the token list on the first semicolon token, if there is one.
      int semicolonPos = tokens.indexOf(Token.semicolon());
      List<Token> nextCommand = Collections.emptyList();
      if (semicolonPos != -1) {
        nextCommand = tokens.subList(semicolonPos + 1, tokens.size());
        tokens = tokens.subList(0, semicolonPos);
      }
      if (tokens.isEmpty()) {
        runParsedMinescriptCommand(nextCommand);
        return;
      }

      List<String> tokenStrings = tokens.stream().map(Token::toString).collect(Collectors.toList());
      String[] command = substituteMinecraftVars(tokenStrings.toArray(EMPTY_STRING_ARRAY));

      switch (command[0]) {
        case "help":
          if (checkParamTypes(command)) {
            printBuiltinHelp("help");
            runParsedMinescriptCommand(nextCommand);
            return;
          } else if (!checkParamTypes(command, ParamType.STRING)) {
            systemMessageQueue.logUserError(
                "Expected one param (command name), instead got `{}`", getParamsAsString(command));
            runParsedMinescriptCommand(nextCommand);
            return;
          } else if (printBuiltinHelp(command[1])) {
            runParsedMinescriptCommand(nextCommand);
            return;
          }
          // Handle below as an external script command via `help.py`.
          break;

        case "jobs":
          boolean noParams = checkParamTypes(command);
          boolean allParam = checkParamTypes(command, ParamType.STRING) && command[1].equals("all");
          if (noParams || allParam) {
            listJobs(allParam);
          } else {
            systemMessageQueue.logUserError(
                "Expected no params, instead got `{}`", getParamsAsString(command));
          }
          runParsedMinescriptCommand(nextCommand);
          return;

        case "suspend":
        case "z":
          if (checkParamTypes(command)) {
            suspendJob(OptionalInt.empty());
          } else if (checkParamTypes(command, ParamType.INT)) {
            suspendJob(OptionalInt.of(Integer.valueOf(command[1])));
          } else {
            systemMessageQueue.logUserError(
                "Expected no params or 1 param of type integer, instead got `{}`",
                getParamsAsString(command));
          }
          runParsedMinescriptCommand(nextCommand);
          return;

        case "resume":
          if (checkParamTypes(command)) {
            resumeJob(OptionalInt.empty());
          } else if (checkParamTypes(command, ParamType.INT)) {
            resumeJob(OptionalInt.of(Integer.valueOf(command[1])));
          } else {
            systemMessageQueue.logUserError(
                "Expected no params or 1 param of type integer, instead got `{}`",
                getParamsAsString(command));
          }
          runParsedMinescriptCommand(nextCommand);
          return;

        case "killjob":
          if (checkParamTypes(command, ParamType.INT)) {
            killJob(Integer.valueOf(command[1]));
          } else {
            systemMessageQueue.logUserError(
                "Expected 1 param of type integer, instead got `{}`", getParamsAsString(command));
          }
          runParsedMinescriptCommand(nextCommand);
          return;

        case "undo":
          if (checkParamTypes(command)) {
            jobs.startUndo();
          } else {
            systemMessageQueue.logUserError(
                "Expected no params or 1 param of type integer, instead got `{}`",
                getParamsAsString(command));
          }
          runParsedMinescriptCommand(nextCommand);
          return;

        case "which":
          if (checkParamTypes(command, ParamType.STRING)) {
            String arg = command[1];
            if (BUILTIN_COMMANDS.contains(arg)) {
              systemMessageQueue.logUserInfo("Built-in command: `{}`", arg);
            } else {
              Path commandPath = config.scriptConfig().resolveCommandPath(arg);
              if (commandPath == null) {
                systemMessageQueue.logUserInfo("Command `{}` not found.", arg);
              } else {
                systemMessageQueue.logUserInfo(commandPath.toString());
              }
            }
          } else {
            systemMessageQueue.logUserError(
                "Expected 1 param of type string, instead got `{}`", getParamsAsString(command));
          }
          runParsedMinescriptCommand(nextCommand);
          return;

        case "config":
          if (command.length == 1) {
            systemMessageQueue.logUserInfo("Minescript config:");
            config.forEachValue(
                (name, value) -> systemMessageQueue.logUserInfo("  {} = \"{}\"", name, value));
          } else if (command.length == 2) {
            String name = command[1];
            try {
              systemMessageQueue.logUserInfo("{} = \"{}\"", name, config.getValue(name));
            } catch (IllegalArgumentException e) {
              systemMessageQueue.logUserError("{}", e.getMessage());
            }
          } else if (command.length == 3) {
            String name = command[1];
            String value = command[2];
            int[] infoMessages = new int[1]; // wrap in an array to allow mutable int in lambda
            config.setValue(
                name,
                value,
                status -> {
                  if (status.success()) {
                    systemMessageQueue.logUserInfo(status.message());
                    ++infoMessages[0];
                  } else {
                    systemMessageQueue.logUserError(status.message());
                  }
                });
            if (infoMessages[0] > 0) {
              systemMessageQueue.logUserInfo(
                  "(Note: Config value will revert when config.txt is reloaded.)");
            }
          } else {
            systemMessageQueue.logUserError(
                "Expected 2 or fewer params, instead got `{}`", getParamsAsString(command));
          }
          runParsedMinescriptCommand(nextCommand);
          return;

        case "reload_mappings":
          try {
            reloadMappings();
            systemMessageQueue.logUserInfo("Reloaded mappings from `minescript/mappings`.");
          } catch (Exception e) {
            systemMessageQueue.logException(e);
          }
          runParsedMinescriptCommand(nextCommand);
          return;

        case "reload_minescript_resources":
          loadMinescriptResources();
          systemMessageQueue.logUserInfo("Reloaded resources from Minescript jar.");
          runParsedMinescriptCommand(nextCommand);
          return;

        case "NullPointerException":
          // This is for testing purposes only. Throw NPE only if we're in debug mode.
          if (config.debugOutput()) {
            String s = null;
            systemMessageQueue.logUserError("Length of a null string is {}", s.length());
          }
      }

      // Rename "copy" to "copy_blocks" for backward compatibility since copy.py was renamed to
      // copy_blocks.py.
      if ("copy".equals(command[0])) {
        command[0] = "copy_blocks";
      }

      Path commandPath = config.scriptConfig().resolveCommandPath(command[0]);
      if (commandPath == null) {
        systemMessageQueue.logUserInfo("Minescript built-in commands:");
        for (String builtin : BUILTIN_COMMANDS) {
          systemMessageQueue.logUserInfo("  {}", builtin);
        }
        systemMessageQueue.logUserInfo("");
        systemMessageQueue.logUserInfo("Minescript command directories:");
        Path minescriptDir = Paths.get(System.getProperty("user.dir"), MINESCRIPT_DIR);
        for (FilePattern commandDir : config.scriptConfig().commandPath()) {
          var path = FilePattern.of(minescriptDir).and(commandDir);
          systemMessageQueue.logUserInfo("  {}", path);
        }
        if (!command[0].equals("ls")) {
          systemMessageQueue.logUserError("No Minescript command named \"{}\"", command[0]);
        }
        runParsedMinescriptCommand(nextCommand);
        return;
      }

      var redirects = ScriptRedirect.parseAndRemoveRedirects(tokenStrings);

      // Reassign command based on potentially updated tokenStrings.
      command = substituteMinecraftVars(tokenStrings.toArray(EMPTY_STRING_ARRAY));

      var boundCommand = new ScriptConfig.BoundCommand(commandPath, command, redirects);

      if (commandPath.getFileName().toString().toLowerCase().endsWith(".pyj")) {
        try {
          jobs.createPyjinnJob(boundCommand, nextCommand);
        } catch (Exception e) {
          systemMessageQueue.logException(e);
        }
        return;
      }

      jobs.createSubprocessJob(boundCommand, nextCommand);

    } catch (RuntimeException e) {
      systemMessageQueue.logException(e);
    }
  }

  private static long worldRenderEventCounter = 0;
  private static long clientTickEventCounter = 0;

  private static int BACKSLASH_KEY = InputConstants.KEY_BACKSLASH;
  private static int ESCAPE_KEY = InputConstants.KEY_ESCAPE;
  public static int ENTER_KEY = InputConstants.KEY_RETURN;
  private static int TAB_KEY = InputConstants.KEY_TAB;
  private static int BACKSPACE_KEY = InputConstants.KEY_BACKSPACE;
  private static int UP_ARROW_KEY = InputConstants.KEY_UP;
  private static int DOWN_ARROW_KEY = InputConstants.KEY_DOWN;

  private static String insertSubstring(String original, int position, String insertion) {
    return original.substring(0, position) + insertion + original.substring(position);
  }

  private static String eraseChar(String original, int position) {
    if (original.isEmpty() || position == 0) {
      return original;
    }
    String modified = original.substring(0, position - 1);
    if (position < original.length()) {
      modified += original.substring(position);
    }
    return modified;
  }

  private static String longestCommonPrefix(List<String> strings) {
    if (strings.isEmpty()) {
      return "";
    }
    String longest = strings.get(0);
    for (int i = 1; i < strings.size(); i++) {
      String string = strings.get(i);
      int end = Math.min(string.length(), longest.length());
      if (end < longest.length()) {
        longest = longest.substring(0, end);
      }
      for (int j = 0; j < end; j++) {
        if (string.charAt(j) != longest.charAt(j)) {
          longest = longest.substring(0, j);
          break;
        }
      }
    }
    return longest;
  }

  private static List<String> commandSuggestions = new ArrayList<>();

  public static void onKeyboardEvent(int key, int scanCode, int action, int modifiers) {
    if (keyEventListeners.isEmpty()) {
      return;
    }
    var cycles = openPyjinnExecutionCycles();
    try {
      ScriptValue eventValue = null;
      for (var entry : keyEventListeners.entrySet()) {
        var listener = entry.getValue();
        if (listener.isActive()) {
          if (eventValue == null) {
            String screenName = getScreenName().orElse(null);
            long timeMillis = System.currentTimeMillis();
            var event = new KeyEvent();
            event.key = key;
            event.scan_code = scanCode;
            event.action = action;
            event.modifiers = modifiers;
            event.time = timeMillis / 1000.;
            event.screen = screenName;
            eventValue = ScriptValue.of(event);
          }
          if (config != null && config.debugOutput()) {
            LOGGER.info("Forwarding key event to listener {}: {}", entry.getKey(), eventValue);
          }
          listener.respond(eventValue);
        }
      }
    } finally {
      closePyjinnExecutionCycles(cycles);
    }
  }

  public static void onMouseClick(int button, int action, int modifiers, double x, double y) {
    if (mouseEventListeners.isEmpty()) {
      return;
    }
    var cycles = openPyjinnExecutionCycles();
    try {
      ScriptValue eventValue = null;
      for (var entry : mouseEventListeners.entrySet()) {
        var listener = entry.getValue();
        if (listener.isActive()) {
          if (eventValue == null) {
            String screenName = getScreenName().orElse(null);
            long timeMillis = System.currentTimeMillis();
            var event = new MouseEvent();
            event.button = button;
            event.action = action;
            event.modifiers = modifiers;
            event.time = timeMillis / 1000.;
            event.x = x;
            event.y = y;
            event.screen = screenName;
            eventValue = ScriptValue.of(event);
          }
          if (config != null && config.debugOutput()) {
            LOGGER.info("Forwarding mouse event to listener {}: {}", entry.getKey(), eventValue);
          }
          listener.respond(eventValue);
        }
      }
    } finally {
      closePyjinnExecutionCycles(cycles);
    }
  }

  private static LevelRenderContext levelRenderContext = null;
  private static PyjinnCycleScope renderExecutionCycles = null;

  private static final ThreadLocal<Deque<PyjinnCycleScope>> activePyjinnCycleScopes =
      ThreadLocal.withInitial(ArrayDeque::new);

  private static final class TimedScriptBudget {
    final Script script;
    final PermissionsConfig.InstructionLimitPolicy instructionLimitPolicy;
    final PermissionsConfig.TimeLimitPolicy timeLimitPolicy;
    final long maxTimePerCycleNanos;
    final long maxInstructionsPerCycle;
    long totalElapsedNanos = 0;
    long totalInstructions = 0;
    int callbackCount = 0;
    boolean inCallback = false;

    TimedScriptBudget(
        Script script,
        PermissionsConfig.InstructionLimitPolicy instructionLimitPolicy,
        PermissionsConfig.TimeLimitPolicy timeLimitPolicy) {
      this.script = script;
      this.instructionLimitPolicy = instructionLimitPolicy;
      this.timeLimitPolicy = timeLimitPolicy;
      Duration maxTime = script.maxTimePerCycle();
      this.maxTimePerCycleNanos = maxTime != null ? maxTime.toNanos() : -1L;
      this.maxInstructionsPerCycle = script.maxInstructionsPerCycle();
    }
  }

  private static final class PyjinnCycleScope {
    List<Script.ExecutionCycle> instructionOnlyCycles;
    IdentityHashMap<Script, TimedScriptBudget> timedBudgets;
    boolean closed;
  }

  public static void onRenderBegin(LevelRenderContext context) {
    if (config != null && config.debugOutput()) {
      LOGGER.info("Begin render frame");
    }
    closeRenderExecutionCycles();
    levelRenderContext = context;
    renderExecutionCycles = openPyjinnExecutionCycles();
  }

  public static void onRenderEnd() {
    try {
      levelRenderContext = null;
      if (config != null && config.debugOutput()) {
        LOGGER.info("End render frame");
      }

      if (config != null && ++worldRenderEventCounter % config.ticksPerCycle() == 0) {
        var minecraft = Minecraft.getInstance();
        var player = minecraft != null ? minecraft.player : null;
        if (player != null && !jobs.getMap().isEmpty()) {
          processMessageQueue(false /* processSystemMessages */, job -> job.renderQueue().poll());
        }
      }
    } finally {
      closeRenderExecutionCycles();
    }
  }

  private static TimedScriptBudget findActiveTimedBudget(Script script) {
    Deque<PyjinnCycleScope> stack = activePyjinnCycleScopes.get();
    for (PyjinnCycleScope scope : stack) {
      if (scope.timedBudgets != null) {
        TimedScriptBudget budget = scope.timedBudgets.get(script);
        if (budget != null) {
          return budget;
        }
      }
    }
    return null;
  }

  static void runPyjinnCallback(
      Script script,
      PermissionsConfig.InstructionLimitPolicy instructionLimitPolicy,
      PermissionsConfig.TimeLimitPolicy timeLimitPolicy,
      Runnable invocation) {
    if (script.maxTimePerCycle() == Script.UNLIMITED_TIME) {
      invocation.run();
      return;
    }
    TimedScriptBudget budget = findActiveTimedBudget(script);
    if (budget == null || budget.inCallback) {
      invocation.run();
      return;
    }

    if (!timeLimitPolicy.audit()
        && budget.maxTimePerCycleNanos > 0
        && budget.totalElapsedNanos >= budget.maxTimePerCycleNanos) {
      throw new TimeLimitExceededException(script.maxTimePerCycle());
    }
    if (!instructionLimitPolicy.audit()
        && budget.maxInstructionsPerCycle > 0
        && budget.totalInstructions >= budget.maxInstructionsPerCycle) {
      throw new InstructionLimitExceededException(budget.maxInstructionsPerCycle);
    }

    budget.inCallback = true;
    boolean prevSuppressTime = timeLimitPolicy.setSuppressPerCallbackAudit(true);
    boolean prevSuppressInstr = instructionLimitPolicy.setSuppressPerCallbackAudit(true);
    Script.ExecutionCycle cycle = script.openExecutionCycle();
    RuntimeException thrown = null;
    try {
      invocation.run();
    } catch (RuntimeException e) {
      thrown = e;
    } finally {
      try {
        cycle.close();
      } finally {
        timeLimitPolicy.setSuppressPerCallbackAudit(prevSuppressTime);
        instructionLimitPolicy.setSuppressPerCallbackAudit(prevSuppressInstr);
        budget.inCallback = false;
        budget.totalElapsedNanos += cycle.elapsedTime().toNanos();
        budget.totalInstructions += cycle.instructionsExecuted();
        budget.callbackCount++;
      }
    }

    if (thrown != null
        && (ScriptExceptionHandler.containsTimeLimitExceeded(thrown)
            || ScriptExceptionHandler.containsInstructionLimitExceeded(thrown))) {
      throw thrown;
    }
    if (!timeLimitPolicy.audit()
        && budget.maxTimePerCycleNanos >= 0
        && (budget.maxTimePerCycleNanos == 0
            ? budget.totalInstructions > 0
            : budget.totalElapsedNanos >= budget.maxTimePerCycleNanos)) {
      throw new TimeLimitExceededException(script.maxTimePerCycle());
    }
    if (!instructionLimitPolicy.audit()
        && budget.maxInstructionsPerCycle >= 0
        && budget.totalInstructions > budget.maxInstructionsPerCycle) {
      throw new InstructionLimitExceededException(budget.maxInstructionsPerCycle);
    }
    if (thrown != null) {
      throw thrown;
    }
  }

  private static PyjinnCycleScope openPyjinnExecutionCycles() {
    PyjinnCycleScope scope = null;
    try {
      for (var job : jobs.getMap().values()) {
        if (job instanceof PyjinnScript.PyjinnJob pyjinnJob) {
          var script = pyjinnJob.script();
          if (script.maxTimePerCycle() != Script.UNLIMITED_TIME) {
            if (findActiveTimedBudget(script) == null) {
              if (scope == null) {
                scope = new PyjinnCycleScope();
              }
              if (scope.timedBudgets == null) {
                scope.timedBudgets = new IdentityHashMap<>();
              }
              scope.timedBudgets.put(
                  script,
                  new TimedScriptBudget(
                      script, pyjinnJob.instructionLimitPolicy(), pyjinnJob.timeLimitPolicy()));
            }
          } else if (script.maxInstructionsPerCycle() != Script.UNLIMITED_INSTRUCTIONS) {
            if (scope == null) {
              scope = new PyjinnCycleScope();
            }
            if (scope.instructionOnlyCycles == null) {
              scope.instructionOnlyCycles = new ArrayList<>();
            }
            scope.instructionOnlyCycles.add(script.openExecutionCycle());
          }
        }
      }
      if (scope != null) {
        activePyjinnCycleScopes.get().push(scope);
      }
      return scope;
    } catch (RuntimeException e) {
      closePyjinnExecutionCycles(scope);
      throw e;
    }
  }

  private static void closePyjinnExecutionCycles(PyjinnCycleScope scope) {
    if (scope == null || scope.closed) {
      return;
    }
    scope.closed = true;
    Deque<PyjinnCycleScope> stack = activePyjinnCycleScopes.get();
    stack.removeFirstOccurrence(scope);
    if (stack.isEmpty()) {
      activePyjinnCycleScopes.remove();
    }

    RuntimeException firstException = null;
    if (scope.instructionOnlyCycles != null) {
      for (var cycle : scope.instructionOnlyCycles) {
        try {
          cycle.close();
        } catch (RuntimeException e) {
          if (firstException == null) {
            firstException = e;
          } else {
            firstException.addSuppressed(e);
          }
        }
      }
    }
    if (scope.timedBudgets != null) {
      for (TimedScriptBudget budget : scope.timedBudgets.values()) {
        if (budget.callbackCount == 0) {
          continue;
        }
        try {
          if (budget.timeLimitPolicy.audit()
              && budget.maxTimePerCycleNanos >= 0
              && (budget.maxTimePerCycleNanos == 0
                  ? budget.totalInstructions > 0
                  : budget.totalElapsedNanos >= budget.maxTimePerCycleNanos)) {
            budget.timeLimitPolicy.recordExceededCycle(
                /* isGlobal= */ false,
                Duration.ofNanos(budget.totalElapsedNanos),
                budget.script.maxTimePerCycle());
          }
          if (budget.instructionLimitPolicy.audit()
              && budget.maxInstructionsPerCycle >= 0
              && budget.totalInstructions > budget.maxInstructionsPerCycle) {
            budget.instructionLimitPolicy.recordExceededCycle(
                /* isGlobal= */ false,
                budget.totalInstructions,
                budget.maxInstructionsPerCycle);
          }
        } catch (RuntimeException e) {
          if (firstException == null) {
            firstException = e;
          } else {
            firstException.addSuppressed(e);
          }
        }
      }
    }
    if (firstException != null) {
      throw firstException;
    }
  }

  private static void closeRenderExecutionCycles() {
    if (renderExecutionCycles != null) {
      var cycles = renderExecutionCycles;
      renderExecutionCycles = null;
      closePyjinnExecutionCycles(cycles);
    }
  }

  /** Invoke listeners registered for {@code "render_before_" + pass} events. */
  public static void onRenderPassBegin(String pass) {
    if (levelRenderContext != null) {
      onRender("render_before_" + pass);
      if (config != null && config.debugOutput()) {
        LOGGER.info("Begin render pass: {}", pass);
      }
    }
  }

  /** Invoke listeners registered for {@code "render_after_" + pass} events. */
  public static void onRenderPassEnd(String pass) {
    if (levelRenderContext != null) {
      onRender("render_after_" + pass);
      if (config != null && config.debugOutput()) {
        LOGGER.info("End render pass: {}", pass);
      }
    }
  }

  private static long lastRenderEventWarningTimeMillis = 0;

  // Process render event listeners from Pyjinn scripts.
  private static void onRender(String renderEvent) {
    final EventDispatcher renderEventDispatcher;
    try {
      renderEventDispatcher = getDispatcherForEventName(renderEvent);
    } catch (Exception e) {
      long nowMillis = System.currentTimeMillis();
      if (nowMillis - lastRenderEventWarningTimeMillis > 60_000) {
        LOGGER.warn("Render exception (rate-limited to 1 per minute):", e);
        lastRenderEventWarningTimeMillis = nowMillis;
      }
      return;
    }
    ScriptValue eventValue = null;
    for (var entry : renderEventDispatcher.entrySet()) {
      var listener = entry.getValue();
      if (listener.isActive()) {
        if (eventValue == null) {
          var event = new RenderEvent();
          event.context = levelRenderContext;
          event.time = System.currentTimeMillis() / 1000.;
          eventValue = ScriptValue.of(event);
        }
        listener.respond(eventValue);
      }
    }
  }

  /**
   * Called when a packet is sent to the server. Notifies serverbound packet listeners and allows
   * them to cancel the packet.
   *
   * @param connection the connection over which the packet is sent
   * @param packet the packet being sent to the server
   * @param sendListener an optional listener to be notified when the packet is sent
   * @param flush whether to flush the packet immediately
   * @return true if the packet should be processed, false if it was cancelled by a listener
   */
  public static boolean onServerboundPacket(
      Connection connection, Packet<?> packet, ChannelFutureListener sendListener, boolean flush) {
    if (serverboundPacketListeners.isEmpty()) {
      return true;
    }
    boolean cancel = false;
    var cycles = openPyjinnExecutionCycles();
    try {
      ServerboundPacketEvent event = null;
      ScriptValue eventValue = null;
      for (var entry : serverboundPacketListeners.entrySet()) {
        var listener = entry.getValue();
        if (listener.isActive()) {
          if (eventValue == null) {
            event = new ServerboundPacketEvent();
            event.connection = connection;
            event.packet = packet;
            event.listener = sendListener;
            event.flush = flush;
            event.time = System.currentTimeMillis() / 1000.;
            eventValue = ScriptValue.of(event);
          }
          listener.respond(eventValue);
          if (event.cancelled()) {
            cancel = true;
          }
        }
      }
    } finally {
      closePyjinnExecutionCycles(cycles);
    }
    return !cancel;
  }

  /**
   * Called when a packet is received from the server. Notifies clientbound packet listeners and
   * allows them to cancel the packet.
   *
   * @param clientPacketListener the client packet listener
   * @param packet the packet received from the server
   * @return true if the packet should be processed, false if it was cancelled by a listener
   */
  public static boolean onClientboundPacket(
      ClientPacketListener clientPacketListener, Packet<?> packet) {
    if (clientboundPacketListeners.isEmpty()) {
      return true;
    }
    boolean cancel = false;
    var cycles = openPyjinnExecutionCycles();
    try {
      ClientboundPacketEvent event = null;
      ScriptValue eventValue = null;
      for (var entry : clientboundPacketListeners.entrySet()) {
        var listener = entry.getValue();
        if (listener.isActive()) {
          if (eventValue == null) {
            event = new ClientboundPacketEvent();
            event.listener = clientPacketListener;
            event.packet = packet;
            event.time = System.currentTimeMillis() / 1000.;
            eventValue = ScriptValue.of(event);
          }
          listener.respond(eventValue);
          if (event.cancelled()) {
            cancel = true;
          }
        }
      }
    } finally {
      closePyjinnExecutionCycles(cycles);
    }
    return !cancel;
  }

  private static EditBox chatEditBox = null;
  private static boolean reportedChatEditBoxError = false;

  public static void setChatScreenInput(EditBox input) {
    chatEditBox = input;
  }

  private static boolean checkChatScreenInput() {
    if (chatEditBox == null) {
      if (!reportedChatEditBoxError) {
        reportedChatEditBoxError = true;
        systemMessageQueue.logUserError(
            "Minescript internal error: Expected ChatScreen.input to be initialized by"
                + " ChatScreen.init(), but it's null instead. Minescript commands sent through"
                + " chat will not be interpreted as commands, and sent as normal chats instead.");
      }
      return false;
    }
    return true;
  }

  private static final ImmutableSet<String> COMMANDS_WITH_FIRST_PARAM_COMPLETIONS =
      ImmutableSet.of("config", "help", "which");

  private static String getCompletableCommand(String input) {
    String[] words = input.split("\\s+", -1);
    if (words.length > 1 && COMMANDS_WITH_FIRST_PARAM_COMPLETIONS.contains(words[0])) {
      return words[0] + " " + words[1];
    }
    return words.length > 0 ? words[0] : "";
  }

  private static List<String> getCommandCompletions(String command) {
    try {
      if (command.equals("config") || command.startsWith("config ")) {
        return config.getConfigVariables().stream()
            .filter(s -> s.startsWith(command))
            .sorted()
            .collect(Collectors.toList());
      } else if (command.equals("help") || command.startsWith("help ")) {
        return config.scriptConfig().findCommandPrefixMatches("").stream()
            .sorted()
            .map(s -> "help " + s)
            .filter(s -> s.startsWith(command))
            .collect(Collectors.toList());
      } else if (command.equals("which") || command.startsWith("which ")) {
        return config.scriptConfig().findCommandPrefixMatches("").stream()
            .sorted()
            .map(s -> "which " + s)
            .filter(s -> s.startsWith(command))
            .collect(Collectors.toList());
      } else {
        var completions = config.scriptConfig().findCommandPrefixMatches(command);
        completions.sort(null);
        return completions;
      }
    } catch (InvalidPathException e) {
      LOGGER.warn("Exception while finding command completions: {}", e.toString());
      return new ArrayList<>();
    }
  }

  public static boolean onKeyboardKeyPressed(Screen screen, int key) {
    boolean cancel = false;
    if (screen != null && screen instanceof ChatScreen) {
      if (!checkChatScreenInput()) {
        return cancel;
      }
      if (key == UP_ARROW_KEY || key == DOWN_ARROW_KEY) {
        return cancel;
      }
      String value = chatEditBox.getValue();
      if (!value.startsWith("\\")) {
        if ((key == ENTER_KEY || key == config.secondaryEnterKeyCode())
            && !value.startsWith("/")
            && (customNickname != null || matchesChatInterceptor(value))) {
          cancel = true;
          chatEditBox.setValue("");
          onClientChat(value);
          screen.onClose();
        }
        return cancel;
      }
      if (key == ENTER_KEY || key == config.secondaryEnterKeyCode()) {
        cancel = true;
        String text = chatEditBox.getValue();
        chatEditBox.setValue("");
        onClientChat(text);
        screen.onClose();
        return cancel;
      }
      int cursorPos = chatEditBox.getCursorPosition();
      if (key == BACKSPACE_KEY) {
        value = eraseChar(value, cursorPos);
      } else if (key != TAB_KEY
          && key != ENTER_KEY
          && (config == null || key != config.secondaryEnterKeyCode())
          && key != ESCAPE_KEY) {
        int keycode = SDLKeyboard.SDL_GetKeyFromScancode(key, (short) 0, false);
        if (keycode >= 32 && keycode < 127) {
          // TODO(maxuser): use chatEditBox.setSuggestion(String) to set suggestion?
          // TODO(maxuser): detect upper vs lower case properly
          String extraChar = Character.toString((char) keycode).toLowerCase();
          value = insertSubstring(value, cursorPos, extraChar);
        }
      }
      if (value.stripTrailing().length() > 0) {
        String command = getCompletableCommand(value.substring(1));
        if (key == TAB_KEY && !commandSuggestions.isEmpty()) {
          // User hit tab key and there are completions to apply to the chat edit text.
          cancel = true;
          if (cursorPos == command.length() + 1) {
            // Insert the remainder of the completed command.
            String maybeTrailingSpace =
                ((cursorPos < value.length() && value.charAt(cursorPos) == ' ')
                        || commandSuggestions.size() > 1
                        || commandSuggestions.get(0).endsWith(File.separator))
                    ? ""
                    : " ";
            try {
              chatEditBox.insertText(
                  longestCommonPrefix(commandSuggestions).substring(command.length())
                      + maybeTrailingSpace);
            } catch (StringIndexOutOfBoundsException e) {
              systemMessageQueue.logUserError(
                  "Minescript internal error: "
                      + "StringIndexOutOfBoundsException from "
                      + "(longestCommonPrefix([\"{}\"]) = \"{}\").substring(\"{}\".length() = {})",
                  String.join("\", \"", commandSuggestions),
                  longestCommonPrefix(commandSuggestions),
                  command,
                  command.length());
              return cancel;
            }
            if (commandSuggestions.size() > 1) {
              chatEditBox.setTextColor(0xff5ee8e8); // cyan for partial completion
            } else {
              chatEditBox.setTextColor(0xff5ee85e); // green for full completion
            }
            commandSuggestions = new ArrayList<>();
            return cancel;
          }
        }
        // User is typing a command, so highlight the command text in aqua when the user has typed a
        // partial (prefix) match, and in green for a full match.
        var completions = getCommandCompletions(command);
        final boolean hasFullMatch = completions.contains(command);
        if (completions.size() == 1 && hasFullMatch) {
          chatEditBox.setTextColor(0xff5ee85e); // green
          commandSuggestions = new ArrayList<>();
        } else if (command.isEmpty() || command.equals("\\")) {
          chatEditBox.setTextColor(0xffaaaaaa); // light gray
          commandSuggestions = new ArrayList<>();
        } else {
          List<String> newCommandSuggestions = new ArrayList<>();
          newCommandSuggestions.addAll(completions);
          if (!newCommandSuggestions.isEmpty()) {
            if (!newCommandSuggestions.equals(commandSuggestions)) {
              if (key == TAB_KEY || config.incrementalCommandSuggestions()) {
                if (key == TAB_KEY) {
                  cancel = true;
                }
                systemMessageQueue.add(Message.formatAsJsonColoredText("completions:", "aqua"));
                for (String suggestion : newCommandSuggestions) {
                  systemMessageQueue.add(
                      Message.formatAsJsonColoredText("  " + suggestion, "aqua"));
                }
              }
              commandSuggestions = newCommandSuggestions;
            }
            if (hasFullMatch) {
              chatEditBox.setTextColor(0xff5ee85e); // green
            } else {
              chatEditBox.setTextColor(0xff5ee8e8); // cyan
            }
          } else {
            chatEditBox.setTextColor(0xffe85e5e); // red
            commandSuggestions = new ArrayList<>();
          }
        }
      }
    }
    return cancel;
  }

  private static boolean loggedMethodNameFallback = false;

  public static void onKeyInput(int key) {
    var minecraft = Minecraft.getInstance();
    var screen = minecraft.gui.screen();
    if (screen == null && key == BACKSLASH_KEY) {
      minecraft.gui.setScreen(new ChatScreen("\\", /* isDraft= */ false));
    }
  }

  private static Pattern CHAT_WHISPER_MESSAGE_RE = Pattern.compile("You whisper to [^ :]+: (.*)");

  public static boolean onClientChatReceived(Component message) {
    boolean cancel = false;
    String text = message.getString();
    if (!chatEventListeners.isEmpty()) {
      var cycles = openPyjinnExecutionCycles();
      try {
        ScriptValue eventValue = null;
        var iter = chatEventListeners.entrySet().iterator();
        while (iter.hasNext()) {
          var entry = iter.next();
          var listener = entry.getValue();
          if (listener.isActive()) {
            if (eventValue == null) {
              var event = new ChatEvent();
              event.type = "chat";
              event.message = text;
              event.time = System.currentTimeMillis() / 1000.;
              eventValue = ScriptValue.of(event);
            }
            if (config != null && config.debugOutput()) {
              LOGGER.info("Forwarding chat message to listener {}: {}", entry.getKey(), eventValue);
            }
            listener.respond(eventValue);
          }
        }
      } finally {
        closePyjinnExecutionCycles(cycles);
      }
    }

    if (config != null && config.minescriptOnChatReceivedEvent()) {
      // Respond to messages like this one sent from a command block:
      // [execute as Dev run tell Dev \eval 1+2]
      var matcher = CHAT_WHISPER_MESSAGE_RE.matcher(text);
      if (matcher.find() && matcher.group(1).startsWith("\\")) {
        var command = matcher.group(1);
        LOGGER.info("Processing command from received chat event: {}", command);
        runMinescriptCommand(command.substring(1));
        cancel = true;
      }
    }

    return cancel;
  }

  private static int chunkCoordToWorldCoord(int x) {
    return (x >= 0) ? (16 * x) : (16 * (x + 1) - 1);
  }

  private static void handleChunkEvent(int chunkX, int chunkZ, boolean loaded) {
    if (chunkEventListeners.isEmpty()) {
      return;
    }
    var cycles = openPyjinnExecutionCycles();
    try {
      ScriptValue eventValue = null;
      for (var handler : chunkEventListeners.values()) {
        if (handler.isActive()) {
          if (eventValue == null) {
            int worldX = chunkCoordToWorldCoord(chunkX);
            int worldZ = chunkCoordToWorldCoord(chunkZ);
            var event = new ChunkEvent();
            event.loaded = loaded;
            event.x_min = worldX;
            event.z_min = worldZ;
            event.x_max = worldX + 15;
            event.z_max = worldZ + 15;
            event.time = System.currentTimeMillis() / 1000.;
            eventValue = ScriptValue.of(event);
          }
          handler.respond(eventValue);
        }
      }
    } finally {
      closePyjinnExecutionCycles(cycles);
    }
  }

  public static void onChunkLoad(LevelAccessor chunkLevel, ChunkAccess chunk) {
    int chunkX = chunk.getPos().x();
    int chunkZ = chunk.getPos().z();
    if (config.debugOutput()) {
      LOGGER.info("world {} chunk loaded: {} {}", chunkLevel.hashCode(), chunkX, chunkZ);
    }
    var iter = chunkLoadEventListeners.entrySet().iterator();
    while (iter.hasNext()) {
      var entry = iter.next();
      var listener = entry.getValue();
      if (listener.onChunkLoaded(chunkLevel, chunkX, chunkZ)) {
        iter.remove();
      }
    }

    handleChunkEvent(chunkX, chunkZ, true);
  }

  public static void onChunkUnload(LevelAccessor chunkLevel, ChunkAccess chunk) {
    int chunkX = chunk.getPos().x();
    int chunkZ = chunk.getPos().z();
    if (config.debugOutput()) {
      LOGGER.info("world {} chunk unloaded: {} {}", chunkLevel.hashCode(), chunkX, chunkZ);
    }
    for (var entry : chunkLoadEventListeners.entrySet()) {
      var listener = entry.getValue();
      listener.onChunkUnloaded(chunkLevel, chunkX, chunkZ);
    }

    handleChunkEvent(chunkX, chunkZ, false);
  }

  private static boolean matchesChatInterceptor(String message) {
    for (var interceptor : chatInterceptors.values()) {
      if (interceptor.applies(message)) {
        return true;
      }
    }
    return false;
  }

  private static boolean applyChatInterceptors(String message) {
    for (var interceptor : chatInterceptors.values()) {
      if (interceptor.applies(message)) {
        var event = new ChatEvent();
        event.type = "outgoing_chat_intercept";
        event.message = message;
        event.time = System.currentTimeMillis() / 1000.;
        interceptor.respond(ScriptValue.of(event));
        return true;
      }
    }
    return false;
  }

  public static boolean onClientChat(String message) {
    boolean cancel = false;
    var minecraft = Minecraft.getInstance();
    if (message.startsWith("\\")) {
      minecraft.gui.hud.getChat().addRecentChat(message);

      LOGGER.info("Processing command from chat event: {}", message);
      runMinescriptCommand(message.substring(1));
      cancel = true;
    } else if (!message.startsWith("/") && applyChatInterceptors(message)) {
      cancel = true;
    } else if (customNickname != null && !message.startsWith("/")) {
      String tellrawCommand = "tellraw @a " + String.format(customNickname, message);
      systemMessageQueue.add(Message.createMinecraftCommand(tellrawCommand));
      var chat = minecraft.gui.hud.getChat();
      // TODO(maxuser): There appears to be a bug truncating the chat HUD command history. It might
      // be that onClientChat(...) can get called on a different thread from what other callers are
      // expecting, thereby corrupting the history. Verify whether this gets called on the same
      // thread as onClientWorldTick() or other events.
      chat.addRecentChat(message);
      cancel = true;
    }
    return cancel;
  }

  private static class ServerBlockList {
    private final Path serverBlockListPath;
    private boolean lastCheckedValue = true;
    private String lastCheckedServerName = "";
    private String lastCheckedServerIp = "";
    private long lastCheckedTime = 0;

    public ServerBlockList() {
      serverBlockListPath = Paths.get(MINESCRIPT_DIR, "server_block_list.txt");
    }

    public boolean areCommandsAllowedForServer(String serverName, String serverIp) {
      if (!Files.exists(serverBlockListPath)) {
        return true;
      }

      if (serverName.equals(lastCheckedServerName)
          && serverIp.equals(lastCheckedServerIp)
          && new File(serverBlockListPath.toString()).lastModified() < lastCheckedTime) {
        return lastCheckedValue;
      }

      lastCheckedServerName = serverName;
      lastCheckedServerIp = serverIp;
      lastCheckedTime = System.currentTimeMillis();

      LOGGER.info("{} modified since last checked; refreshing...", serverBlockListPath.toString());
      try (var reader = new BufferedReader(new FileReader(serverBlockListPath.toString()))) {
        var line = reader.readLine();
        while (line != null) {
          line = line.replaceAll("#.*$", "").strip();
          if (line.equals(serverName) || line.equals(serverIp)) {
            LOGGER.info(
                "Found server match in {}, commands disabled: {}",
                serverBlockListPath.toString(),
                line);
            lastCheckedValue = false;
            return lastCheckedValue;
          }
          line = reader.readLine();
        }
      } catch (IOException e) {
        systemMessageQueue.logException(e);
      }
      LOGGER.info(
          "No server match in {}, commands enabled: {} / {}",
          serverBlockListPath.toString(),
          serverName,
          serverIp);
      lastCheckedValue = true;
      return lastCheckedValue;
    }
  }

  private static ServerBlockList serverBlockList = new ServerBlockList();

  private static EventDispatcher tickEventListeners = new EventDispatcher();
  private static EventDispatcher keyEventListeners = new EventDispatcher();
  private static EventDispatcher mouseEventListeners = new EventDispatcher();
  private static EventDispatcher chatEventListeners = new EventDispatcher();
  private static EventDispatcher chatInterceptors =
      new EventDispatcher(Minescript::getOutgoingChatInterceptFilter);
  private static EventDispatcher addEntityEventListeners = new EventDispatcher();
  private static EventDispatcher blockUpdateEventListeners = new EventDispatcher();
  private static EventDispatcher takeItemEventListeners = new EventDispatcher();
  private static EventDispatcher damageEventListeners = new EventDispatcher();
  private static EventDispatcher explosionEventListeners = new EventDispatcher();
  private static EventDispatcher chunkEventListeners = new EventDispatcher();
  private static EventDispatcher worldListeners = new EventDispatcher();
  private static EventDispatcher serverboundPacketListeners = new EventDispatcher();
  private static EventDispatcher clientboundPacketListeners = new EventDispatcher();

  static Map<String, EventDispatcher> eventDispatchers = new HashMap<>();

  static {
    eventDispatchers.put("tick", tickEventListeners);
    eventDispatchers.put("key", keyEventListeners);
    eventDispatchers.put("mouse", mouseEventListeners);
    eventDispatchers.put("chat", chatEventListeners);
    eventDispatchers.put("outgoing_chat_intercept", chatInterceptors);
    eventDispatchers.put("add_entity", addEntityEventListeners);
    eventDispatchers.put("block_update", blockUpdateEventListeners);
    eventDispatchers.put("take_item", takeItemEventListeners);
    eventDispatchers.put("damage", damageEventListeners);
    eventDispatchers.put("explosion", explosionEventListeners);
    eventDispatchers.put("chunk", chunkEventListeners);
    eventDispatchers.put("world", worldListeners);
    eventDispatchers.put("serverbound_packet", serverboundPacketListeners);
    eventDispatchers.put("clientbound_packet", clientboundPacketListeners);
  }

  static final ImmutableSet<String> STATIC_EVENT_NAMES =
      ImmutableSet.copyOf(eventDispatchers.keySet());

  // Pattern for event names before/after render passes, e.g:
  // "clear", "sky", "main", "particles", "clouds", "weather", "late_debug"
  static Pattern RENDER_EVENT_NAME_RE = Pattern.compile("render_(before|after)_.*");

  /** Returns true if {@code eventName} is a supported static or render event name. */
  static boolean isKnownEventName(String eventName) {
    return eventName != null
        && (STATIC_EVENT_NAMES.contains(eventName)
            || RENDER_EVENT_NAME_RE.matcher(eventName).matches());
  }

  /** Returns the event dispatcher for the given event name, or {@code null}. */
  static EventDispatcher getDispatcherForEventName(String eventName) throws Exception {
    var dispatcher = eventDispatchers.get(eventName);
    if (dispatcher == null) {
      synchronized (eventDispatchers) {
        if (RENDER_EVENT_NAME_RE.matcher(eventName).matches()) {
          dispatcher = new EventDispatcher();
          eventDispatchers.put(eventName, dispatcher);
        } else {
          throw new IllegalArgumentException("No event named '%s'".formatted(eventName));
        }
      }
    }
    return dispatcher;
  }

  private static Map<JobOperationId, ChunkLoadEventListener> chunkLoadEventListeners =
      new ConcurrentHashMap<JobOperationId, ChunkLoadEventListener>();

  private static Optional<Predicate<Object>> getOutgoingChatInterceptFilter(
      Map<String, Object> listenerArgs) {
    String eventName = "outgoing_chat_intercept";
    Optional<Predicate<Object>> filter = Optional.empty();
    Object prefixArg = listenerArgs.get("prefix");
    Object patternArg = listenerArgs.get("pattern");
    if (prefixArg != null && patternArg != null) {
      throw new IllegalArgumentException("Only one of `prefix` and `pattern` can be specified");
    }
    if (prefixArg != null) {
      if (prefixArg instanceof String prefix) {
        filter = Optional.of(o -> o instanceof String s && s.startsWith(prefix));
      } else {
        throw new IllegalArgumentException(
            "Expected keyword arg `prefix` to event listener of `%s` to be string but got `%s`"
                .formatted(eventName, prefixArg));
      }
    } else if (patternArg != null) {
      if (patternArg instanceof String patternString) {
        Pattern pattern = Pattern.compile(patternString);
        filter = Optional.of(o -> o instanceof String s && pattern.matcher(s).matches());
      } else {
        throw new IllegalArgumentException(
            "Expected keyword arg `pattern` to event listener of `%s` to be string but got `%s`"
                .formatted(eventName, patternArg));
      }
    }
    return filter;
  }

  public static void onAddEntityEvent(Entity entity) {
    if (addEntityEventListeners.isEmpty()) {
      return;
    }
    var cycles = openPyjinnExecutionCycles();
    try {
      ScriptValue eventValue = null;
      for (var handler : addEntityEventListeners.values()) {
        if (handler.isActive()) {
          if (eventValue == null) {
            boolean includeNbt = false;
            var event = new AddEntityEvent();
            event.entity =
                new EntityExporter(entityPositionInterpolation(), includeNbt).export(entity);
            event.time = System.currentTimeMillis() / 1000.;
            eventValue = ScriptValue.of(event);
          }
          handler.respond(eventValue);
        }
      }
    } finally {
      closePyjinnExecutionCycles(cycles);
    }
  }

  public static void onBlockUpdateEvent(BlockPos pos, BlockState newState) {
    if (blockUpdateEventListeners.isEmpty()) {
      return;
    }
    var minecraft = Minecraft.getInstance();
    var level = minecraft.level;
    var cycles = openPyjinnExecutionCycles();
    try {
      ScriptValue eventValue = null;
      for (var handler : blockUpdateEventListeners.values()) {
        if (handler.isActive()) {
          if (eventValue == null) {
            var event = new BlockUpdateEvent();
            event.position[0] = pos.getX();
            event.position[1] = pos.getY();
            event.position[2] = pos.getZ();

            // TODO(maxuser): If a block changes due to local player's mouse click or key press,
            // the block can change locally before the BlockUpdate packet is received by the client.
            // Maybe track the current block during mouse and key events via
            // minecraft.getCameraEntity().pick(...). (see player_get_targeted_block())
            event.old_state = BlockPositionReader.getBlockStateString(level, pos);
            event.new_state = BlockPositionReader.blockStateToString(newState);
            event.time = System.currentTimeMillis() / 1000.;
            eventValue = ScriptValue.of(event);
          }
          handler.respond(eventValue);
        }
      }
    } finally {
      closePyjinnExecutionCycles(cycles);
    }
  }

  public static void onTakeItemEvent(Entity player, Entity item, int amount) {
    if (takeItemEventListeners.isEmpty()) {
      return;
    }
    var cycles = openPyjinnExecutionCycles();
    try {
      ScriptValue eventValue = null;
      for (var handler : takeItemEventListeners.values()) {
        if (handler.isActive()) {
          if (eventValue == null) {
            boolean includeNbt = false;
            var event = new TakeItemEvent();
            event.player_uuid = player.getUUID().toString();
            event.item = new EntityExporter(entityPositionInterpolation(), includeNbt).export(item);
            event.amount = amount;
            event.time = System.currentTimeMillis() / 1000.;
            eventValue = ScriptValue.of(event);
          }
          handler.respond(eventValue);
        }
      }
    } finally {
      closePyjinnExecutionCycles(cycles);
    }
  }

  public static void onDamageEvent(Entity entity, Entity cause, String source) {
    if (damageEventListeners.isEmpty()) {
      return;
    }
    var cycles = openPyjinnExecutionCycles();
    try {
      ScriptValue eventValue = null;
      for (var handler : damageEventListeners.values()) {
        if (handler.isActive()) {
          if (eventValue == null) {
            var event = new DamageEvent();
            event.entity_uuid = entity.getUUID().toString();
            event.cause_uuid = cause == null ? null : cause.getUUID().toString();
            event.source = source;
            event.time = System.currentTimeMillis() / 1000.;
            eventValue = ScriptValue.of(event);
          }
          handler.respond(eventValue);
        }
      }
    } finally {
      closePyjinnExecutionCycles(cycles);
    }
  }

  public static void onExplosionEvent(double x, double y, double z, List<BlockPos> toExplode) {
    if (explosionEventListeners.isEmpty()) {
      return;
    }
    var minecraft = Minecraft.getInstance();
    var level = minecraft.level;
    var cycles = openPyjinnExecutionCycles();
    try {
      ScriptValue eventValue = null;
      for (var handler : explosionEventListeners.values()) {
        if (handler.isActive()) {
          if (eventValue == null) {
            var event = new ExplosionEvent();

            var blockpacker = new BlockPacker();
            for (var pos : toExplode) {
              String block = BlockPositionReader.getBlockStateString(level, pos);
              if (block != null) {
                blockpacker.setblock(pos.getX(), pos.getY(), pos.getZ(), block);
              }
            }
            String encodedBlockpack = blockpacker.pack().toBase64EncodedString();

            event.position[0] = x;
            event.position[1] = y;
            event.position[2] = z;

            event.blockpack_base64 = encodedBlockpack;
            event.time = System.currentTimeMillis() / 1000.;
            eventValue = ScriptValue.of(event);
          }
          handler.respond(eventValue);
        }
      }
    } finally {
      closePyjinnExecutionCycles(cycles);
    }
  }

  private static String customNickname = null;

  private static boolean areCommandsAllowed() {
    var minecraft = Minecraft.getInstance();
    var serverData = minecraft.getCurrentServer();
    return serverData == null
        || serverBlockList.areCommandsAllowedForServer(serverData.name, serverData.ip);
  }

  private static void processMinecraftCommand(String command) {
    var minecraft = Minecraft.getInstance();
    var connection = minecraft.player.connection;
    if (!areCommandsAllowed()) {
      LOGGER.info("Minecraft command blocked for server: /{}", command);
      return;
    }
    connection.sendCommand(command);
  }

  private static void processChatMessage(String message) {
    var minecraft = Minecraft.getInstance();
    var connection = minecraft.player.connection;
    connection.sendChat(message);
  }

  private static void processPlainText(String text) {
    var minecraft = Minecraft.getInstance();
    var chat = minecraft.gui.hud.getChat();
    chat.addClientSystemMessage(Component.nullToEmpty(text));
  }

  private static void processJsonFormattedText(String text) {
    var minecraft = Minecraft.getInstance();
    var chat = minecraft.gui.hud.getChat();

    JsonElement jsonElement = JsonParser.parseString(text);
    var component =
        (Component)
            ComponentSerialization.CODEC
                .parse(
                    RegistryAccess.EMPTY.createSerializationContext(JsonOps.INSTANCE), jsonElement)
                .resultOrPartial(
                    string ->
                        LOGGER.warn("Failed to parse JSON-formatted text '{}': {}", text, string))
                .orElse(null);
    chat.addClientSystemMessage(component);
  }

  static void processMessage(Message message) {
    switch (message.type()) {
      case MINECRAFT_COMMAND:
        processMinecraftCommand(message.value());
        return;

      case MINESCRIPT_COMMAND:
        LOGGER.info("Processing command: {}", message.value());
        // TODO(maxuser): If there's a parent job that spawned this command, pass along the parent
        // job so that suspending or killing the parent job also suspends or kills the child job.
        // Also, child jobs are listed from `jobs` command and increment the job counter, but should
        // they?  This speaks to the conceptual distinction between "shell job" and "process" which
        // currently isn't established.
        runMinescriptCommand(message.value());
        return;

      case CHAT_MESSAGE:
        processChatMessage(message.value());
        return;

      case PLAIN_TEXT:
        processPlainText(message.value());
        return;

      case JSON_FORMATTED_TEXT:
        processJsonFormattedText(message.value());
        return;
    }
  }

  // String key: KeyMapping.getName()
  private static final Map<String, InputConstants.Key> keyBinds = new ConcurrentHashMap<>();

  public static void setKeyBind(String keyMappingName, InputConstants.Key key) {
    LOGGER.info("Set key binding: {} -> {}", keyMappingName, key);
    keyBinds.put(keyMappingName, key);
  }

  public static void pressKeyBind(String keyMappingName, boolean pressed) {
    var key = keyBinds.get(keyMappingName);
    if (key == null) {
      throw new IllegalArgumentException(
          String.format(
              "No key mapping with name `%s`; assigned values are: %s",
              keyMappingName, String.join(", ", keyBinds.keySet().toArray(String[]::new))));
    }
    if (pressed) {
      KeyMapping.set(key, true);
      KeyMapping.click(key);
    } else {
      KeyMapping.set(key, false);
    }
  }

  public static String getWorldName() {
    var minecraft = Minecraft.getInstance();
    var serverData = minecraft.getCurrentServer();
    var serverName = serverData == null ? null : serverData.name;
    var server = minecraft.getSingleplayerServer();
    var saveProperties = server == null ? null : server.getWorldData();
    String saveName = saveProperties == null ? null : saveProperties.getLevelName();
    return serverName == null ? saveName : serverName;
  }

  public static Optional<String> getScreenName() {
    var minecraft = Minecraft.getInstance();
    var screen = minecraft.gui.screen();
    if (screen == null) {
      return Optional.empty();
    }
    String name = screen.getTitle().getString();
    if (name.isEmpty()) {
      name = mappingsLoader.get().getPrettyClassName(screen.getClass().getName());
    }
    return Optional.of(name);
  }

  private static final Optional<JsonElement> OPTIONAL_JSON_NULL = Optional.of(JsonNull.INSTANCE);

  private static final JsonElement JSON_TRUE = new JsonPrimitive(true);

  private static final Optional<JsonElement> OPTIONAL_JSON_TRUE = Optional.of(JSON_TRUE);

  public static void processScriptFunction(
      Job.SubprocessJob job, String functionName, long funcCallId, List<?> parsedArgs) {
    var funcCall = new ScriptFunctionCall(functionName, parsedArgs);
    try {
      Optional<JsonElement> response = runExternalScriptFunction(job, funcCallId, funcCall);
      if (response.isPresent()) {
        job.respond(funcCallId, response.map(json -> ScriptValue.fromJson(json)).get(), true);
      }
      if (config.debugOutput()) {
        LOGGER.info(
            "(debug) Script function {} `{}`: {}  ->  {}",
            funcCallId,
            functionName,
            parsedArgs,
            response.map(JsonElement::toString).orElse("<no response>"));
      }
    } catch (Exception e) {
      var denied = ScriptExceptionHandler.findJavaAccessDenied(e);
      if (denied != null) {
        handleJavaAccessDenied(job, funcCallId, denied, systemMessageQueue);
        return;
      }
      if (funcCallId == 0) {
        // Functions with call ID 0 do not wait for return values and cannot catch
        // exceptions. So, log the exception to the chat and log file, attributed to
        // the job and function name.
        job.logJobException(
            new RuntimeException(
                String.format(
                    "Exception while calling script function `%s` with args %s: %s",
                    functionName, funcCall.args(), e.toString())));
      } else {
        job.raiseException(funcCallId, e);
      }
    }
  }

  static void handleJavaAccessDenied(
      Job.SubprocessJob job,
      long funcCallId,
      JavaAccessDeniedException denied,
      SystemMessageQueue messageQueue) {
    var action = job.javaAccessPolicy().onAccessDenied(denied);
    if (action == JavaAccessDeniedHandler.Action.THROW_OUT_OF_SCRIPT) {
      ScriptExceptionHandler.reportException(messageQueue, job, denied);
      job.requestKill();
      return;
    }
    if (funcCallId == 0) {
      ScriptExceptionHandler.reportException(messageQueue, job, denied);
      return;
    }
    String hint =
        "\n  To allow in config.txt: \"%s\""
            .formatted(ScriptExceptionHandler.formatAllowRule(denied.request()));
    String message = denied.getMessage() == null ? hint.stripLeading() : denied.getMessage() + hint;
    var withHint = new JavaAccessDeniedException(denied.request(), message);
    withHint.setStackTrace(denied.getStackTrace());
    job.raiseException(funcCallId, withHint);
  }

  static void registerEventListener(
      JobControl job, long funcCallId, String eventName, Map<String, Object> listenerArgs)
      throws Exception {
    if (!isKnownEventName(eventName)) {
      throw new IllegalArgumentException("No event named '%s'".formatted(eventName));
    }
    if (job instanceof Job.SubprocessJob subprocessJob) {
      subprocessJob.eventAccessPolicy().checkAllowed(eventName);
    }
    var jobOpId = new JobOperationId(job.jobId(), funcCallId);
    var eventDispatcher = getDispatcherForEventName(eventName);
    if (eventDispatcher.containsKey(jobOpId)) {
      throw new IllegalStateException(
          "Failed to create event listener because function call ID '%s' is already registered for job '%s': %s"
              .formatted(funcCallId, job.jobSummary()));
    }
    LOGGER.info(
        "Creating `{}` listener {} for `{}` with args {}",
        eventName,
        funcCallId,
        job,
        listenerArgs);
    var listener = new EventListener(job, eventName, () -> eventDispatcher.remove(jobOpId));
    eventDispatcher.addListener(jobOpId, listenerArgs, listener);
  }

  /** Executes a Minescript command (if prefixed with {@code \}) or a Minecraft command. */
  public static void execute(String command) {
    if (command.startsWith("\\")) {
      runMinescriptCommand(command.substring(1));
    } else {
      processMinecraftCommand(command.startsWith("/") ? command.substring(1) : command);
    }
  }

  public static void echo(String message) {
    processPlainText(message);
  }

  public static void echoJson(String jsonText) {
    processJsonFormattedText(jsonText);
  }

  public static void chat(String message) {
    processChatMessage(message);
  }

  public static void log(String message) {
    LOGGER.info(message);
  }

  public static boolean screenshot(JobControl job, String filename) {
    if (filename != null) {
      if (filename.contains(File.separator)) {
        throw new IllegalArgumentException(
            String.format(
                "`screenshot` does not support filenames with `%s` character.", File.separator));
      }
      int length = filename.length();
      if (length > 4 && !filename.substring(length - 4).toLowerCase().equals(".png")) {
        filename += ".png";
      }
    }

    var minecraft = Minecraft.getInstance();
    Screenshot.grab(
        minecraft.gameDirectory,
        filename,
        minecraft.gameRenderer.mainRenderTarget(),
        /* downScale= */ 1,
        message -> {
          if (job != null) {
            job.log(message.getString());
          } else {
            systemMessageQueue.logUserInfo("{}", message.getString());
          }
        });
    return true;
  }

  public static JobInfo[] jobInfo(JobControl job) {
    var result = new ArrayList<JobInfo>();
    jobs.getMap().entrySet().stream()
        .sorted(Map.Entry.comparingByKey())
        .map(Map.Entry::getValue)
        .forEach(
            j -> {
              Path path = j.boundCommand().scriptPath();
              result.add(
                  new JobInfo(
                      j.jobId(),
                      j.boundCommand().command(),
                      path == null ? null : path.toString(),
                      j.state().name(),
                      j.parentJobId().orElse(null),
                      j == job));
            });
    return result.toArray(JobInfo[]::new);
  }

  public static String playerName() {
    return Minecraft.getInstance().player.getName().getString();
  }

  public static Double[] playerPosition() {
    var player = Minecraft.getInstance().player;
    return new Double[] {player.getX(), player.getY(), player.getZ()};
  }

  public static HandItems playerHandItems() {
    var minecraft = Minecraft.getInstance();
    var world = minecraft.level;
    var player = minecraft.player;
    var handItems = new HandItems();
    handItems.main_hand =
        ItemStackData.of(
            player.getMainHandItem(), OptionalInt.empty(), false, world.registryAccess());
    handItems.off_hand =
        ItemStackData.of(
            player.getOffhandItem(), OptionalInt.empty(), false, world.registryAccess());
    return handItems;
  }

  public static ItemStackData[] playerInventory() {
    var minecraft = Minecraft.getInstance();
    var world = minecraft.level;
    var player = minecraft.player;
    var inventory = player.getInventory();
    var result = new ArrayList<ItemStackData>();
    int selectedSlot = inventory.getSelectedSlot();
    for (int i = 0; i < inventory.getContainerSize(); i++) {
      var itemStack = inventory.getItem(i);
      if (itemStack.getCount() > 0) {
        result.add(
            ItemStackData.of(
                itemStack, OptionalInt.of(i), i == selectedSlot, world.registryAccess()));
      }
    }
    return result.toArray(ItemStackData[]::new);
  }

  public static int playerInventorySlotToHotbar(int slot) {
    var minecraft = Minecraft.getInstance();
    var player = minecraft.player;
    var inventory = player.getInventory();
    var menu = player.containerMenu;
    int menuSlot =
        menu.findSlot(inventory, slot)
            .orElseThrow(
                () ->
                    new IllegalArgumentException(
                        "Inventory slot " + slot + " is not available in the current menu"));
    int selectedSlot = inventory.getSelectedSlot();
    minecraft.gameMode.handleContainerInput(
        menu.containerId, menuSlot, selectedSlot, ContainerInput.SWAP, player);
    return selectedSlot;
  }

  public static int playerInventorySelectSlot(int slot) {
    var inventory = Minecraft.getInstance().player.getInventory();
    int previouslySelectedSlot = inventory.getSelectedSlot();
    inventory.setSelectedSlot(slot);
    return previouslySelectedSlot;
  }

  public static void playerPressForward(boolean pressed) {
    pressKeyBind(Minecraft.getInstance().options.keyUp.getName(), pressed);
  }

  public static void playerPressBackward(boolean pressed) {
    pressKeyBind(Minecraft.getInstance().options.keyDown.getName(), pressed);
  }

  public static void playerPressLeft(boolean pressed) {
    pressKeyBind(Minecraft.getInstance().options.keyLeft.getName(), pressed);
  }

  public static void playerPressRight(boolean pressed) {
    pressKeyBind(Minecraft.getInstance().options.keyRight.getName(), pressed);
  }

  public static void playerPressJump(boolean pressed) {
    pressKeyBind(Minecraft.getInstance().options.keyJump.getName(), pressed);
  }

  public static void playerPressSprint(boolean pressed) {
    pressKeyBind(Minecraft.getInstance().options.keySprint.getName(), pressed);
  }

  public static void playerPressSneak(boolean pressed) {
    pressKeyBind(Minecraft.getInstance().options.keyShift.getName(), pressed);
  }

  public static void playerPressPickItem(boolean pressed) {
    pressKeyBind(Minecraft.getInstance().options.keyPickItem.getName(), pressed);
  }

  public static void playerPressUse(boolean pressed) {
    pressKeyBind(Minecraft.getInstance().options.keyUse.getName(), pressed);
  }

  public static void playerPressAttack(boolean pressed) {
    pressKeyBind(Minecraft.getInstance().options.keyAttack.getName(), pressed);
  }

  public static void playerPressSwapHands(boolean pressed) {
    pressKeyBind(Minecraft.getInstance().options.keySwapOffhand.getName(), pressed);
  }

  public static void playerPressDrop(boolean pressed) {
    pressKeyBind(Minecraft.getInstance().options.keyDrop.getName(), pressed);
  }

  public static Float[] playerOrientation() {
    var player = Minecraft.getInstance().player;
    return new Float[] {player.getYRot(), player.getXRot()};
  }

  public static boolean playerSetOrientation(double yaw, double pitch) {
    var player = Minecraft.getInstance().player;
    player.setYRot((float) yaw);
    player.setXRot((float) pitch);
    return true;
  }

  public static TargetedBlock playerGetTargetedBlock(double maxDistance) {
    // See minecraft.client.gui.hud.DebugHud for implementation of F3 debug screen.
    var minecraft = Minecraft.getInstance();
    var player = minecraft.player;
    var entity = minecraft.getCameraEntity();
    var blockHit = entity.pick(maxDistance, 0.0f, false);
    if (blockHit.getType() == HitResult.Type.BLOCK) {
      var hitResult = (BlockHitResult) blockHit;
      var blockPos = hitResult.getBlockPos();
      double playerDistance =
          Math3d.computeDistance(
              player.getX(),
              player.getY(),
              player.getZ(),
              blockPos.getX(),
              blockPos.getY(),
              blockPos.getZ());
      Level level = minecraft.level;
      String block = BlockPositionReader.getBlockStateString(level, blockPos);
      var targetedBlock = new TargetedBlock();
      targetedBlock.position[0] = blockPos.getX();
      targetedBlock.position[1] = blockPos.getY();
      targetedBlock.position[2] = blockPos.getZ();
      targetedBlock.distance = playerDistance;
      targetedBlock.side = hitResult.getDirection().toString();
      targetedBlock.type = block;
      return targetedBlock;
    } else {
      return null;
    }
  }

  public static EntityData playerGetTargetedEntity(double maxDistance, boolean nbt) {
    var player = Minecraft.getInstance().player;
    return DebugRenderer.getTargetedEntity(player, (int) maxDistance)
        .map(e -> new EntityExporter(entityPositionInterpolation(), nbt).export(e))
        .orElse(null);
  }

  public static float playerHealth() {
    return Minecraft.getInstance().player.getHealth();
  }

  public static EntityData player(boolean nbt) {
    var player = Minecraft.getInstance().player;
    return new EntityExporter(entityPositionInterpolation(), nbt).export(player);
  }

  public static EntityData[] players(
      boolean nbt,
      String uuid,
      String name,
      Object position,
      Object offset,
      Number minDistance,
      Number maxDistance,
      String sort,
      Number limit) {
    var world = Minecraft.getInstance().level;
    return selectEntities(
        "players",
        world.players(),
        nbt,
        uuid,
        name,
        /* type= */ null,
        position,
        offset,
        minDistance,
        maxDistance,
        sort,
        limit);
  }

  public static EntityData[] entities(
      boolean nbt,
      String uuid,
      String name,
      String type,
      Object position,
      Object offset,
      Number minDistance,
      Number maxDistance,
      String sort,
      Number limit) {
    var world = Minecraft.getInstance().level;
    return selectEntities(
        "entities",
        world.entitiesForRendering(),
        nbt,
        uuid,
        name,
        type,
        position,
        offset,
        minDistance,
        maxDistance,
        sort,
        limit);
  }

  private static EntityData[] selectEntities(
      String functionName,
      Iterable<? extends Entity> sourceEntities,
      boolean nbt,
      String uuid,
      String name,
      String type,
      Object position,
      Object offset,
      Number minDistance,
      Number maxDistance,
      String sort,
      Number limit) {
    Optional<List<Double>> pos =
        toOptionalDoubleListWithSize(functionName, "position", position, 3);
    Optional<List<Double>> off = toOptionalDoubleListWithSize(functionName, "offset", offset, 3);
    OptionalDouble minDist =
        minDistance == null ? OptionalDouble.empty() : OptionalDouble.of(minDistance.doubleValue());
    OptionalDouble maxDist =
        maxDistance == null ? OptionalDouble.empty() : OptionalDouble.of(maxDistance.doubleValue());
    Optional<EntitySelection.SortType> sortType =
        sort == null
            ? Optional.empty()
            : Optional.of(EntitySelection.SortType.valueOf(sort.toUpperCase()));
    OptionalInt limitInt =
        limit == null
            ? OptionalInt.empty()
            : OptionalInt.of(
                ScriptFunctionCall.ArgList.getStrictIntValue(limit)
                    .orElseThrow(
                        () ->
                            new IllegalArgumentException(
                                String.format(
                                    "`%s` expected limit to be int but got: %s",
                                    functionName, limit))));
    return new EntityExporter(entityPositionInterpolation(), nbt)
        .export(
            new EntitySelection(
                    Optional.ofNullable(uuid),
                    Optional.ofNullable(name),
                    Optional.ofNullable(type),
                    pos,
                    off,
                    minDist,
                    maxDist,
                    sortType,
                    limitInt)
                .selectFrom(sourceEntities));
  }

  public static VersionInfo versionInfo() throws Exception {
    var minecraft = Minecraft.getInstance();
    var result = new VersionInfo();
    result.minecraft = SharedConstants.getCurrentVersion().name();
    result.minescript = Minescript.version;
    result.mod_loader = platform.modLoaderName();
    result.launcher = minecraft.getLaunchedVersion();
    result.os_name = System.getProperty("os.name");
    result.os_version = System.getProperty("os.version");
    result.minecraft_class_name = Minecraft.class.getName();
    result.pyjinn = Script.versionInfo().toString();
    return result;
  }

  public static WorldInfo worldInfo() {
    var minecraft = Minecraft.getInstance();
    var world = minecraft.level;
    var levelProperties = world.getLevelData();
    var difficulty = levelProperties.getDifficulty();
    var serverData = minecraft.getCurrentServer();
    var serverAddress = serverData == null ? "localhost" : serverData.ip;

    var result = new WorldInfo();
    result.game_ticks = levelProperties.getGameTime();
    result.raining = world.isRaining();
    result.thundering = world.isThundering();
    world
        .registryAccess()
        .get(Timelines.OVERWORLD_DAY)
        .ifPresent(
            timeline -> {
              result.day_ticks =
                  ((Timeline) timeline.value()).getCurrentTicks(world.clockManager());
            });

    var spawnPos = levelProperties.getRespawnData().globalPos().pos();
    result.spawn[0] = spawnPos.getX();
    result.spawn[1] = spawnPos.getY();
    result.spawn[2] = spawnPos.getZ();

    result.hardcore = levelProperties.isHardcore();
    result.difficulty = difficulty.getSerializedName();
    result.name = getWorldName();
    result.address = serverAddress;
    var dimensionKey = world.dimension().toString();
    result.dimension =
        dimensionKey.substring(dimensionKey.lastIndexOf('/') + 2, dimensionKey.length() - 1);
    return result;
  }

  public static ScoreboardData getScoreboard() {
    var world = Minecraft.getInstance().level;
    var scoreboard = world.getScoreboard();
    var objective = scoreboard.getDisplayObjective(net.minecraft.world.scores.DisplaySlot.SIDEBAR);
    if (objective == null) {
      return null;
    }
    var playerScores = scoreboard.listPlayerScores(objective);
    var entries = new ArrayList<ScoreboardEntry>();
    for (var playerScore : playerScores) {
      String owner = playerScore.owner();
      int score = playerScore.value();
      // Get the display text by checking if the owner belongs to a team
      // Servers often use teams to set the visible text via prefix/suffix
      var team = scoreboard.getPlayersTeam(owner);
      String displayText;
      if (team != null) {
        // Team exists - get prefix + suffix which contains the visible text
        var prefix = team.getPlayerPrefix();
        var suffix = team.getPlayerSuffix();
        String prefixStr = prefix != null ? prefix.getString() : "";
        String suffixStr = suffix != null ? suffix.getString() : "";
        displayText = prefixStr + suffixStr;
        // If still empty, fall back to owner name
        if (displayText.isEmpty()) {
          var ownerName = playerScore.ownerName();
          displayText = ownerName != null ? ownerName.getString() : owner;
        }
      } else {
        // No team - use ownerName if available, otherwise owner
        var ownerName = playerScore.ownerName();
        displayText = ownerName != null ? ownerName.getString() : owner;
      }
      entries.add(new ScoreboardEntry(owner, score, displayText));
    }
    Collections.sort(entries, (a, b) -> Integer.compare(b.score, a.score));
    return new ScoreboardData(
        objective.getName(),
        objective.getDisplayName().getString(),
        entries.toArray(ScoreboardEntry[]::new));
  }

  public static String getBlock(int x, int y, int z) {
    Level level = Minecraft.getInstance().level;
    return BlockPositionReader.getBlockStateString(level, new BlockPos(x, y, z));
  }

  public static String[] getBlockList(Object positions) {
    return BlockSequenceReader.toStringArray(Minecraft.getInstance().level, positions);
  }

  public static BlockRegion getBlockRegion(Object pos1, Object pos2, boolean safetyLimit) {
    var minPos = toIntListWithSize("get_block_region", "min_pos", pos1, 3);
    var maxPos = toIntListWithSize("get_block_region", "max_pos", pos2, 3);
    final int numBlocks =
        (Math.abs(minPos.get(0) - maxPos.get(0)) + 1)
            * (Math.abs(minPos.get(1) - maxPos.get(1)) + 1)
            * (Math.abs(minPos.get(2) - maxPos.get(2)) + 1);
    String[] blocks = new String[numBlocks];
    var blockReader =
        BlockRegionReader.withBounds(
            minPos.get(0),
            minPos.get(1),
            minPos.get(2),
            maxPos.get(0),
            maxPos.get(1),
            maxPos.get(2),
            safetyLimit);
    blockReader.readBlocks(new BlockRegionConsumer(blocks));
    var blockRegion = new BlockRegion();
    blockRegion.min_pos = new int[] {blockReader.xMin(), blockReader.yMin(), blockReader.zMin()};
    blockRegion.max_pos = new int[] {blockReader.xMax(), blockReader.yMax(), blockReader.zMax()};
    blockRegion.blocks = blocks;
    return blockRegion;
  }

  public static String screenName() {
    return getScreenName().orElse(null);
  }

  public static boolean showChatScreen(boolean show, String prompt) {
    var minecraft = Minecraft.getInstance();
    var screen = minecraft.gui.screen();
    if (show) {
      if (screen == null) {
        minecraft.gui.setScreen(new ChatScreen("", /* isDraft= */ false));
      }
      if (prompt != null && checkChatScreenInput()) {
        chatEditBox.setValue(prompt);
      }
      return true;
    } else {
      if (screen != null && screen instanceof ChatScreen) {
        screen.onClose();
        return true;
      } else {
        return false;
      }
    }
  }

  public static void appendChatHistory(String message) {
    Minecraft.getInstance().gui.hud.getChat().addRecentChat(message);
  }

  public static Object[] chatInput() {
    return new Object[] {chatEditBox.getValue(), chatEditBox.getCursorPosition()};
  }

  public static void setChatInput(String text, Number position, Number color) {
    if (text != null) {
      chatEditBox.setValue(text);
    }
    if (position != null) {
      int pos =
          ScriptFunctionCall.ArgList.getStrictIntValue(position)
              .orElseThrow(
                  () ->
                      new IllegalArgumentException(
                          "`set_chat_input` expected position to be int but got: " + position));
      chatEditBox.setCursorPosition(pos);
    }
    if (color != null) {
      int rgb =
          ScriptFunctionCall.ArgList.getStrictIntValue(color)
              .orElseThrow(
                  () ->
                      new IllegalArgumentException(
                          "`set_chat_input` expected color to be int but got: " + color));
      // If the high byte (alpha) is zero, promote to 0xFF so it's fully opaque
      // instead of fully invsible.
      if ((rgb & 0xFF000000) == 0) {
        rgb |= 0xFF000000;
      }
      chatEditBox.setTextColor(rgb);
    }
  }

  public static ItemStackData[] containerGetItems() {
    var minecraft = Minecraft.getInstance();
    var world = minecraft.level;
    Screen screen = minecraft.gui.screen();
    if (screen instanceof AbstractContainerScreen<?> handledScreen) {
      AbstractContainerMenu screenHandler = handledScreen.getMenu();
      Slot[] slots = screenHandler.slots.toArray(new Slot[0]);
      var result = new ArrayList<ItemStackData>();
      for (Slot slot : slots) {
        ItemStack itemStack = slot.getItem();
        if (itemStack.isEmpty()) {
          continue;
        }
        result.add(
            ItemStackData.of(itemStack, OptionalInt.of(slot.index), false, world.registryAccess()));
      }
      return result.toArray(ItemStackData[]::new);
    } else {
      return null;
    }
  }

  public static boolean playerLookAt(double x, double y, double z) {
    Minecraft.getInstance().player.lookAt(EntityAnchorArgument.Anchor.EYES, new Vec3(x, y, z));
    return true;
  }

  private static List<Integer> toIntListWithSize(
      String functionName, String argName, Object value, int expectedSize) {
    final List<?> list;
    if (value instanceof Script.PyjList pyjList) {
      list = Script.getJavaList(pyjList);
    } else if (value instanceof Script.PyjTuple pyjTuple) {
      list = Arrays.asList(Script.getJavaArray(pyjTuple));
    } else if (value instanceof int[] array) {
      if (array.length != expectedSize) {
        throw new IllegalArgumentException(
            String.format(
                "`%s` expected %s to be list of %d ints but got array of length %d",
                functionName, argName, expectedSize, array.length));
      }
      List<Integer> intList = new ArrayList<>(expectedSize);
      for (int i : array) {
        intList.add(i);
      }
      return intList;
    } else if (value instanceof Object[] array) {
      list = Arrays.asList(array);
    } else if (value instanceof List<?> javaList) {
      list = javaList;
    } else {
      throw new IllegalArgumentException(
          String.format(
              "`%s` expected %s to be list of %d ints but got: %s",
              functionName, argName, expectedSize, value));
    }

    if (list.size() != expectedSize) {
      throw new IllegalArgumentException(
          String.format(
              "`%s` expected %s to be list of %d ints but got: %s",
              functionName, argName, expectedSize, list));
    }
    List<Integer> intList = new ArrayList<>(expectedSize);
    for (var element : list) {
      var asInt = ScriptFunctionCall.ArgList.getStrictIntValue(element);
      if (asInt.isEmpty()) {
        throw new IllegalArgumentException(
            String.format(
                "`%s` expected %s to be list of %d ints but got: %s",
                functionName, argName, expectedSize, list));
      }
      intList.add(asInt.getAsInt());
    }
    return intList;
  }

  private static Optional<List<Double>> toOptionalDoubleListWithSize(
      String functionName, String argName, Object value, int expectedSize) {
    if (value == null) {
      return Optional.empty();
    }
    final List<?> list;
    if (value instanceof Script.PyjList pyjList) {
      list = Script.getJavaList(pyjList);
    } else if (value instanceof Script.PyjTuple pyjTuple) {
      list = Arrays.asList(Script.getJavaArray(pyjTuple));
    } else if (value instanceof double[] array) {
      if (array.length != expectedSize) {
        throw new IllegalArgumentException(
            String.format(
                "`%s` expected %s to be list of %d floats but got array of length %d",
                functionName, argName, expectedSize, array.length));
      }
      List<Double> doubleList = new ArrayList<>(expectedSize);
      for (double d : array) {
        doubleList.add(d);
      }
      return Optional.of(doubleList);
    } else if (value instanceof float[] array) {
      if (array.length != expectedSize) {
        throw new IllegalArgumentException(
            String.format(
                "`%s` expected %s to be list of %d floats but got array of length %d",
                functionName, argName, expectedSize, array.length));
      }
      List<Double> doubleList = new ArrayList<>(expectedSize);
      for (float f : array) {
        doubleList.add((double) f);
      }
      return Optional.of(doubleList);
    } else if (value instanceof int[] array) {
      if (array.length != expectedSize) {
        throw new IllegalArgumentException(
            String.format(
                "`%s` expected %s to be list of %d floats but got array of length %d",
                functionName, argName, expectedSize, array.length));
      }
      List<Double> doubleList = new ArrayList<>(expectedSize);
      for (int i : array) {
        doubleList.add((double) i);
      }
      return Optional.of(doubleList);
    } else if (value instanceof Object[] array) {
      list = Arrays.asList(array);
    } else if (value instanceof List<?> javaList) {
      list = javaList;
    } else {
      throw new IllegalArgumentException(
          String.format(
              "`%s` expected %s to be list of %d floats but got: %s",
              functionName, argName, expectedSize, value));
    }

    if (list.size() != expectedSize) {
      throw new IllegalArgumentException(
          String.format(
              "`%s` expected %s to be list of %d floats but got: %s",
              functionName, argName, expectedSize, list));
    }
    List<Double> doubleList = new ArrayList<>(expectedSize);
    for (var element : list) {
      var asDouble = ScriptFunctionCall.ArgList.getDoubleValue(element);
      if (asDouble.isEmpty()) {
        throw new IllegalArgumentException(
            String.format(
                "`%s` expected %s to be list of %d floats but got: %s",
                functionName, argName, expectedSize, list));
      }
      doubleList.add(asDouble.getAsDouble());
    }
    return Optional.of(doubleList);
  }

  private static class BlockRegionConsumer implements BlockRegionReader.BlockConsumer {
    private String[] blocks;
    private int index = 0;

    public BlockRegionConsumer(String[] blocks) {
      this.blocks = blocks;
    }

    @Override
    public void setblock(int x, int y, int z, String block) {
      blocks[index++] = block;
    }

    @Override
    public void setAir(int x, int y, int z) {
      blocks[index++] = null;
    }

    @Override
    public void reportBlockError(int x, int y, int z, String error) {
      blocks[index++] = null;
      systemMessageQueue.logUserError(error);
    }
  }

  private static ScriptValue runScriptFunction(
      JobControl job, long funcCallId, ScriptFunctionCall functionCall) throws Exception {
    final String functionName = functionCall.name();
    final ScriptFunctionCall.ArgList args = functionCall.args();

    switch (functionName) {
      case "player_position":
        args.expectSize(0);
        return ScriptValue.of(playerPosition());

      case "player_name":
        args.expectSize(0);
        return ScriptValue.of(playerName());

      case "getblock":
        {
          args.expectSize(3);
          String block =
              getBlock(
                  args.getConvertibleInt(0), args.getConvertibleInt(1), args.getConvertibleInt(2));
          return block != null ? ScriptValue.of(block) : ScriptValue.NULL;
        }

      case "getblocklist":
        args.expectSize(1);
        return ScriptValue.of(getBlockList(args.get(0)));

      case "get_block_region":
        args.expectArgs("min_pos", "max_pos", "safety_limit");
        return ScriptValue.of(
            getBlockRegion(
                args.getIntListWithSize(0, 3), args.getIntListWithSize(1, 3), args.getBoolean(2)));

      case "unregister_event_handler":
        {
          args.expectArgs("handler_id");
          long handlerId = args.getStrictLong(0);
          return ScriptValue.of(job.cancelOperation(handlerId));
        }

      case "set_nickname":
        {
          args.expectSize(1);
          if (args.get(0) == null) {
            systemMessageQueue.logUserInfo(
                "Chat nickname reset to default; was {}",
                customNickname == null ? "default already" : quoteString(customNickname));
            customNickname = null;
          } else {
            String arg = args.get(0).toString();
            if (!arg.contains("%s")) {
              throw new IllegalArgumentException(
                  "Expected nickname to contain %s as a placeholder for message text but got: "
                      + arg);
            }
            systemMessageQueue.logUserInfo("Chat nickname set to {}.", quoteString(arg));
            customNickname = arg;
          }
          return ScriptValue.TRUE;
        }

      case "player_hand_items":
        args.expectSize(0);
        return ScriptValue.of(playerHandItems());

      case "player_inventory":
        args.expectSize(0);
        return ScriptValue.of(playerInventory());

      case "player_inventory_slot_to_hotbar":
        args.expectSize(1);
        return ScriptValue.of(playerInventorySlotToHotbar(args.getStrictInt(0)));

      case "player_inventory_select_slot":
        args.expectSize(1);
        return ScriptValue.of(playerInventorySelectSlot(args.getStrictInt(0)));

      case "press_key_bind":
        args.expectSize(2);
        pressKeyBind(args.getString(0), args.getBoolean(1));
        return ScriptValue.TRUE;

      case "player_press_forward":
        args.expectSize(1);
        playerPressForward(args.getBoolean(0));
        return ScriptValue.TRUE;

      case "player_press_backward":
        args.expectSize(1);
        playerPressBackward(args.getBoolean(0));
        return ScriptValue.TRUE;

      case "player_press_left":
        args.expectSize(1);
        playerPressLeft(args.getBoolean(0));
        return ScriptValue.TRUE;

      case "player_press_right":
        args.expectSize(1);
        playerPressRight(args.getBoolean(0));
        return ScriptValue.TRUE;

      case "player_press_jump":
        args.expectSize(1);
        playerPressJump(args.getBoolean(0));
        return ScriptValue.TRUE;

      case "player_press_sprint":
        args.expectSize(1);
        playerPressSprint(args.getBoolean(0));
        return ScriptValue.TRUE;

      case "player_press_sneak":
        args.expectSize(1);
        playerPressSneak(args.getBoolean(0));
        return ScriptValue.TRUE;

      case "player_press_pick_item":
        args.expectSize(1);
        playerPressPickItem(args.getBoolean(0));
        return ScriptValue.TRUE;

      case "player_press_use":
        args.expectSize(1);
        playerPressUse(args.getBoolean(0));
        return ScriptValue.TRUE;

      case "player_press_attack":
        args.expectSize(1);
        playerPressAttack(args.getBoolean(0));
        return ScriptValue.TRUE;

      case "player_press_swap_hands":
        args.expectSize(1);
        playerPressSwapHands(args.getBoolean(0));
        return ScriptValue.TRUE;

      case "player_press_drop":
        args.expectSize(1);
        playerPressDrop(args.getBoolean(0));
        return ScriptValue.TRUE;

      case "player_orientation":
        args.expectSize(0);
        return ScriptValue.of(playerOrientation());

      case "player_set_orientation":
        args.expectSize(2);
        return ScriptValue.of(playerSetOrientation(args.getDouble(0), args.getDouble(1)));

      case "player_get_targeted_block":
        {
          args.expectSize(1);
          var targetedBlock = playerGetTargetedBlock(args.getDouble(0));
          return targetedBlock != null ? ScriptValue.of(targetedBlock) : ScriptValue.NULL;
        }

      case "player_get_targeted_entity":
        {
          args.expectArgs("max_distance", "nbt");
          var targetedEntity = playerGetTargetedEntity(args.getDouble(0), args.getBoolean(1));
          return targetedEntity != null ? ScriptValue.of(targetedEntity) : ScriptValue.NULL;
        }

      case "player_health":
        return ScriptValue.of(playerHealth());

      case "player":
        args.expectArgs("nbt");
        return ScriptValue.of(player(args.getBoolean(0)));

      case "players":
        {
          args.expectArgs(
              "nbt",
              "uuid",
              "name",
              "position",
              "offset",
              "min_distance",
              "max_distance",
              "sort",
              "limit");
          var minDistance = args.getOptionalDouble(5);
          var maxDistance = args.getOptionalDouble(6);
          var limit = args.getOptionalStrictInt(8);
          return ScriptValue.of(
              players(
                  args.getBoolean(0),
                  args.getOptionalString(1).orElse(null),
                  args.getOptionalString(2).orElse(null),
                  args.getOptionalDoubleListWithSize(3, 3).orElse(null),
                  args.getOptionalDoubleListWithSize(4, 3).orElse(null),
                  minDistance.isPresent() ? minDistance.getAsDouble() : null,
                  maxDistance.isPresent() ? maxDistance.getAsDouble() : null,
                  args.getOptionalString(7).orElse(null),
                  limit.isPresent() ? limit.getAsInt() : null));
        }

      case "entities":
        {
          args.expectArgs(
              "nbt",
              "uuid",
              "name",
              "type",
              "position",
              "offset",
              "min_distance",
              "max_distance",
              "sort",
              "limit");
          var minDistance = args.getOptionalDouble(6);
          var maxDistance = args.getOptionalDouble(7);
          var limit = args.getOptionalStrictInt(9);
          return ScriptValue.of(
              entities(
                  args.getBoolean(0),
                  args.getOptionalString(1).orElse(null),
                  args.getOptionalString(2).orElse(null),
                  args.getOptionalString(3).orElse(null),
                  args.getOptionalDoubleListWithSize(4, 3).orElse(null),
                  args.getOptionalDoubleListWithSize(5, 3).orElse(null),
                  minDistance.isPresent() ? minDistance.getAsDouble() : null,
                  maxDistance.isPresent() ? maxDistance.getAsDouble() : null,
                  args.getOptionalString(8).orElse(null),
                  limit.isPresent() ? limit.getAsInt() : null));
        }

      case "version_info":
        args.expectSize(0);
        return ScriptValue.of(versionInfo());

      case "world_info":
        args.expectSize(0);
        return ScriptValue.of(worldInfo());

      case "get_scoreboard":
        {
          args.expectSize(0);
          var scoreboard = getScoreboard();
          return scoreboard != null ? ScriptValue.of(scoreboard) : ScriptValue.NULL;
        }

      case "screenshot":
        args.expectArgs("filename");
        return ScriptValue.of(screenshot(job, args.get(0) == null ? null : args.getString(0)));

      case "screen_name":
        {
          if (!args.isEmpty()) {
            throw new IllegalArgumentException("Expected no params but got: " + args.toString());
          }
          String name = screenName();
          return name != null ? ScriptValue.of(name) : ScriptValue.NULL;
        }

      case "container_get_items": // List of Items in Chest
        {
          if (!args.isEmpty()) {
            throw new IllegalArgumentException("Expected no params but got: " + args.toString());
          }
          var items = containerGetItems();
          return items != null ? ScriptValue.of(items) : ScriptValue.NULL;
        }

      case "container_click_slot": // Click a slot in the container
        {
          args.expectSize(3);
          int slotIndex = args.getStrictInt(0);
          int button = args.getStrictInt(1); // 0 = left, 1 = right, 2 = middle
          boolean shift = args.getBoolean(2);
          
          Screen screen = minecraft.screen;
          if (screen instanceof AbstractContainerScreen<?> containerScreen) {
            AbstractContainerMenu container = containerScreen.getMenu();
            if (slotIndex < 0 || slotIndex >= container.slots.size()) {
              throw new IllegalArgumentException("Invalid slot index: " + slotIndex);
            }
            
            // Simulate the click action
            int clickType = shift ? 1 : 0; // 0 = PICKUP, 1 = QUICK_MOVE
            minecraft.gameMode.handleInventoryMouseClick(
                container.containerId, slotIndex, button, 
                net.minecraft.world.inventory.ClickType.values()[clickType], player);
            return ScriptValue.TRUE;
          } else {
            return ScriptValue.FALSE;
          }
        }

      case "container_swap_slots": // Swap items between two slots
        {
          args.expectSize(2);
          int slot1 = args.getStrictInt(0);
          int slot2 = args.getStrictInt(1);
          
          Screen screen = minecraft.screen;
          if (screen instanceof AbstractContainerScreen<?> containerScreen) {
            AbstractContainerMenu container = containerScreen.getMenu();
            if (slot1 < 0 || slot1 >= container.slots.size() || 
                slot2 < 0 || slot2 >= container.slots.size()) {
              throw new IllegalArgumentException("Invalid slot indices");
            }
            
            // Pick up from slot1
            minecraft.gameMode.handleInventoryMouseClick(
                container.containerId, slot1, 0, 
                net.minecraft.world.inventory.ClickType.PICKUP, player);
            // Place in slot2
            minecraft.gameMode.handleInventoryMouseClick(
                container.containerId, slot2, 0, 
                net.minecraft.world.inventory.ClickType.PICKUP, player);
            // If slot2 had an item, place it back in slot1
            if (!container.getCarried().isEmpty()) {
              minecraft.gameMode.handleInventoryMouseClick(
                  container.containerId, slot1, 0, 
                  net.minecraft.world.inventory.ClickType.PICKUP, player);
            }
            return ScriptValue.TRUE;
          } else {
            return ScriptValue.FALSE;
          }
        }

      case "container_get_slot": // Get a specific slot's item
        {
          args.expectSize(1);
          int slotIndex = args.getStrictInt(0);
          
          Screen screen = minecraft.screen;
          if (screen instanceof AbstractContainerScreen<?> containerScreen) {
            AbstractContainerMenu container = containerScreen.getMenu();
            if (slotIndex < 0 || slotIndex >= container.slots.size()) {
              throw new IllegalArgumentException("Invalid slot index: " + slotIndex);
            }
            
            Slot slot = container.slots.get(slotIndex);
            ItemStack itemStack = slot.getItem();
            if (itemStack.isEmpty()) {
              return ScriptValue.NULL;
            }
            return ScriptValue.of(ItemStackData.of(itemStack, OptionalInt.of(slotIndex), false));
          } else {
            return ScriptValue.NULL;
          }
        }

      case "container_close": // Close the current container
        {
          if (!args.isEmpty()) {
            throw new IllegalArgumentException("Expected no params but got: " + args.toString());
          }
          
          Screen screen = minecraft.screen;
          if (screen instanceof AbstractContainerScreen<?>) {
            player.closeContainer();
            return ScriptValue.TRUE;
          } else {
            return ScriptValue.FALSE;
          }
        }

      case "container_get_info": // Get container information
        {
          if (!args.isEmpty()) {
            throw new IllegalArgumentException("Expected no params but got: " + args.toString());
          }
          
          Screen screen = minecraft.screen;
          if (screen instanceof AbstractContainerScreen<?> containerScreen) {
            AbstractContainerMenu container = containerScreen.getMenu();
            var info = new HashMap<String, Object>();
            info.put("container_id", container.containerId);
            info.put("slot_count", container.slots.size());
            info.put("title", containerScreen.getTitle().getString());
            
            // Count player inventory vs container slots
            int playerSlots = 0;
            int containerSlots = 0;
            for (Slot slot : container.slots) {
              if (slot.container == player.getInventory()) {
                playerSlots++;
              } else {
                containerSlots++;
              }
            }
            info.put("player_slots", playerSlots);
            info.put("container_slots", containerSlots);
            
            return ScriptValue.of(info, () -> new Gson().toJsonTree(info));
          } else {
            return ScriptValue.NULL;
          }
        }

      case "container_find_item": // Find slots containing a specific item
        {
          args.expectSize(1);
          String itemId = args.getString(0);
          
          Screen screen = minecraft.screen;
          if (screen instanceof AbstractContainerScreen<?> containerScreen) {
            AbstractContainerMenu container = containerScreen.getMenu();
            var slots = new ArrayList<Integer>();
            
            for (int i = 0; i < container.slots.size(); i++) {
              ItemStack itemStack = container.slots.get(i).getItem();
              if (!itemStack.isEmpty()) {
                String stackItemId = itemStack.getItem().toString();
                if (stackItemId.contains(itemId) || 
                    itemStack.getHoverName().getString().toLowerCase().contains(itemId.toLowerCase())) {
                  slots.add(i);
                }
              }
            }
            
            return ScriptValue.of(slots.toArray(Integer[]::new));
          } else {
            return ScriptValue.of(new Integer[0]);
          }
        }

      case "container_open": // Open a container at a block position
        {
          args.expectSize(3);
          int x = args.getStrictInt(0);
          int y = args.getStrictInt(1);
          int z = args.getStrictInt(2);
          
          BlockPos pos = new BlockPos(x, y, z);
          BlockState blockState = minecraft.level.getBlockState(pos);
          String blockName = blockState.getBlock().toString();
          
          // Check if block has a container OR is a crafting table
          if (blockState.hasBlockEntity() || blockName.contains("crafting_table")) {
            // Right-click the block to open its container/GUI
            BlockHitResult hitResult = new BlockHitResult(
                Vec3.atCenterOf(pos), 
                net.minecraft.core.Direction.UP, 
                pos, 
                false
            );
            
            minecraft.gameMode.useItemOn(
                player,
                net.minecraft.world.InteractionHand.MAIN_HAND,
                hitResult
            );
            
            return ScriptValue.TRUE;
          } else {
            return ScriptValue.FALSE;
          }
        }

      case "player_look_at": // Look at x, y, z
        args.expectSize(3);
        return ScriptValue.of(
            playerLookAt(args.getDouble(0), args.getDouble(1), args.getDouble(2)));

      case "show_chat_screen":
        {
          args.expectSize(2);
          boolean show = args.getBoolean(0);
          var promptObj = args.get(1);
          String prompt = promptObj == null ? null : promptObj.toString();
          return showChatScreen(show, prompt) ? ScriptValue.TRUE : ScriptValue.FALSE;
        }

      case "job_info":
        args.expectSize(0);
        return ScriptValue.ofNullables(jobInfo(job));

      case "append_chat_history":
        args.expectSize(1);
        appendChatHistory(args.getString(0));
        return ScriptValue.NULL;

      case "chat_input":
        args.expectSize(0);
        return ScriptValue.of(chatInput());

      case "set_chat_input":
        {
          args.expectSize(3);
          var position = args.getOptionalStrictInt(1);
          var color = args.getOptionalStrictInt(2);
          setChatInput(
              args.getOptionalString(0).orElse(null),
              position.isPresent() ? position.getAsInt() : null,
              color.isPresent() ? color.getAsInt() : null);
          return ScriptValue.NULL;
        }
    }

    throw new IllegalArgumentException(
        String.format("Unknown function `%s` called from job: %s", functionName, job.jobSummary()));
  }

  /**
   * Run no-return script function that has no return value when called from an external script.
   *
   * <p>No-return script functions are fire-and-forget when requested from an external script.
   *
   * @return true if a no-return script function was executed, false otherwise.
   */
  private static boolean runNoReturnScriptFunction(ScriptFunctionCall functionCall) {
    final String functionName = functionCall.name();
    final ScriptFunctionCall.ArgList args = functionCall.args();

    switch (functionName) {
      case "execute":
        {
          args.expectArgs("command");
          execute(args.getString(0));
          return true;
        }

      case "echo_json":
        {
          args.expectArgs("json_text");
          echoJson(args.getString(0));
          return true;
        }

      case "echo":
        {
          // Try to parse as a single string arg, and if that fails, fall back to string list.
          String message;
          try {
            args.expectSize(1);
            message = args.getString(0);
          } catch (IllegalArgumentException e) {
            message =
                String.join(
                    " ",
                    args.rawArgs().stream()
                        .map(Object::toString)
                        .collect(Collectors.toList())
                        .toArray(String[]::new));
          }

          echo(message);
          return true;
        }

      case "chat":
        {
          // Try to parse as a single string arg, and if that fails, fall back to string list.
          String message;
          try {
            args.expectSize(1);
            message = args.getString(0);
          } catch (IllegalArgumentException e) {
            message =
                String.join(
                    " ",
                    args.rawArgs().stream()
                        .map(Object::toString)
                        .collect(Collectors.toList())
                        .toArray(String[]::new));
          }

          chat(message);
          return true;
        }

      case "log":
        {
          // Try to parse as a single string arg, and if that fails, fall back to string list.
          String message;
          try {
            args.expectSize(1);
            message = args.getString(0);
          } catch (IllegalArgumentException e) {
            message =
                String.join(
                    " ",
                    args.rawArgs().stream()
                        .map(Object::toString)
                        .collect(Collectors.toList())
                        .toArray(String[]::new));
          }

          log(message);
          return true;
        }
    }
    return false;
  }

  static void startEventListener(JobControl job, long funcCallId, String eventName, long listenerId)
      throws Exception {
    var eventDispatcher = getDispatcherForEventName(eventName);
    var jobOpId = new JobOperationId(job.jobId(), listenerId);
    var listener = eventDispatcher.get(jobOpId);
    if (listener == null) {
      throw new IllegalStateException(
          "No %s listener found with requested ID: %s".formatted(eventName, jobOpId.toString()));
    }
    job.addOperation(listenerId, listener);
    listener.start(funcCallId);
  }

  /** Returns a JSON response if a script function is called. */
  private static Optional<JsonElement> runExternalScriptFunction(
      Job.SubprocessJob job, long funcCallId, ScriptFunctionCall functionCall) throws Exception {
    final String functionName = functionCall.name();
    final ScriptFunctionCall.ArgList args = functionCall.args();

    switch (functionName) {
      case "register_event_listener":
        {
          args.expectArgs("event_name", "kwargs");
          String eventName = args.getString(0);
          var kwargs = args.getStringKeyMap(1);
          registerEventListener(job, funcCallId, eventName, kwargs);
          return Optional.of(new JsonPrimitive(funcCallId));
        }

      case "start_event_listener":
        {
          args.expectArgs("event_name", "listener_id");
          String eventName = args.getString(0);
          long listenerId = args.getStrictLong(1);
          startEventListener(job, funcCallId, eventName, listenerId);
          return Optional.empty();
        }

      case "blockpack_read_world":
        {
          // Python function signature:
          //    (pos1: BlockPos, pos2: BlockPos,
          //     rotation: Rotation = None, offset: BlockPos = None,
          //     comments: Dict[str, str] = {}, safety_limit: bool = True) -> int
          args.expectSize(6);

          var pos1 = args.getIntListWithSize(0, 3);
          var pos2 = args.getIntListWithSize(1, 3);

          int[] rotation = null;
          if (args.get(2) != null) {
            rotation = args.getIntListWithSize(2, 9).stream().mapToInt(Integer::intValue).toArray();
          }

          int[] offset = null;
          if (args.get(3) != null) {
            offset = args.getIntListWithSize(3, 3).stream().mapToInt(Integer::intValue).toArray();
          }

          var comments = args.getConvertibleStringMap(4);
          boolean safetyLimit = args.getBoolean(5);

          var blockpacker = new BlockPacker();
          var blockConsumer = new BlockPack.TransformedBlockConsumer(rotation, offset, blockpacker);
          var blockReader =
              BlockRegionReader.withBounds(
                  pos1.get(0),
                  pos1.get(1),
                  pos1.get(2),
                  pos2.get(0),
                  pos2.get(1),
                  pos2.get(2),
                  safetyLimit);
          blockReader.readBlocks(
              new BlockRegionReader.BlockConsumer() {
                @Override
                public void setblock(int x, int y, int z, String block) {
                  blockConsumer.setblock(x, y, z, block);
                }

                @Override
                public void setAir(int x, int y, int z) {}

                @Override
                public void reportBlockError(int x, int y, int z, String error) {
                  systemMessageQueue.logUserError(error);
                }
              });
          blockpacker.comments().putAll(comments);
          var blockpack = blockpacker.pack();
          long key = job.blockpacks.retain(blockpack);
          return Optional.of(new JsonPrimitive(key));
        }

      case "blockpack_read_file":
        {
          // Python function signature:
          //    (filename: str) -> int
          args.expectSize(1);
          String blockpackFilename = args.getString(0);
          var blockpack = BlockPack.readZipFile(blockpackFilename);
          long key = job.blockpacks.retain(blockpack);
          return Optional.of(new JsonPrimitive(key));
        }

      case "blockpack_import_data":
        {
          // Python function signature:
          //    (base64_data: str) -> int
          args.expectSize(1);
          String base64Data = args.getString(0);
          var blockpack = BlockPack.fromBase64EncodedString(base64Data);
          long key = job.blockpacks.retain(blockpack);
          return Optional.of(new JsonPrimitive(key));
        }

      case "blockpack_block_bounds":
        {
          // Python function signature:
          //    (blockpack_id) -> Tuple[Tuple[int, int, int], Tuple[int, int, int]]
          args.expectSize(1);
          long blockpackId = args.getStrictLong(0);
          var blockpack = job.blockpacks.getById(blockpackId);
          if (blockpack == null) {
            throw new IllegalStateException(
                String.format("`%s` failed to find BlockPack[%d]", functionName, blockpackId));
          }

          int[] bounds = blockpack.blockBounds();

          var minBound = new JsonArray();
          minBound.add(bounds[0]);
          minBound.add(bounds[1]);
          minBound.add(bounds[2]);

          var maxBound = new JsonArray();
          maxBound.add(bounds[3]);
          maxBound.add(bounds[4]);
          maxBound.add(bounds[5]);

          var result = new JsonArray();
          result.add(minBound);
          result.add(maxBound);
          return Optional.of(result);
        }

      case "blockpack_comments":
        {
          // Python function signature:
          //    (blockpack_id) -> Dict[str, str]
          args.expectSize(1);
          long blockpackId = args.getStrictLong(0);
          var blockpack = job.blockpacks.getById(blockpackId);
          if (blockpack == null) {
            throw new IllegalStateException(
                String.format("`%s` Failed to find BlockPack[%d]", functionName, blockpackId));
          }
          return Optional.of(GSON.toJsonTree(blockpack.comments()));
        }

      case "blockpack_write_world":
        {
          // Python function signature:
          //    (blockpack_id: int, rotation: Rotation = None, offset: BlockPos = None) -> bool
          args.expectSize(3);

          long blockpackId = args.getStrictLong(0);

          int[] rotation = null;
          if (args.get(1) != null) {
            rotation = args.getIntListWithSize(1, 9).stream().mapToInt(Integer::intValue).toArray();
          }

          int[] offset = null;
          if (args.get(2) != null) {
            offset = args.getIntListWithSize(2, 3).stream().mapToInt(Integer::intValue).toArray();
          }

          var blockpack = job.blockpacks.getById(blockpackId);
          if (blockpack == null) {
            throw new IllegalStateException(
                String.format(
                    "`%s` failed to find BlockPack[%d] to write to world",
                    functionName, blockpackId));
          }

          blockpack.getBlockCommands(
              rotation, offset, s -> job.tickQueue().add(Message.createMinecraftCommand(s)));
          return OPTIONAL_JSON_TRUE;
        }

      case "blockpack_write_file":
        {
          // Python function signature:
          //    (blockpack_id: int, filename: str) -> bool
          args.expectSize(2);
          long blockpackId = args.getStrictLong(0);
          String blockpackFilename = args.getString(1);

          var blockpack = job.blockpacks.getById(blockpackId);
          if (blockpack == null) {
            throw new IllegalStateException(
                String.format(
                    "`%s` failed to find BlockPack[%d] to write to file `%s`",
                    functionName, blockpackId, blockpackFilename));
          }

          blockpack.writeZipFile(blockpackFilename);
          return OPTIONAL_JSON_TRUE;
        }

      case "blockpack_export_data":
        {
          // Python function signature:
          //    (blockpack_id: int) -> str
          args.expectSize(1);
          long blockpackId = args.getStrictLong(0);
          var blockpack = job.blockpacks.getById(blockpackId);
          if (blockpack == null) {
            throw new IllegalStateException(
                String.format(
                    "`%s` failed to find BlockPack[%d] from which to export data",
                    functionName, blockpackId));
          }
          return Optional.of(new JsonPrimitive(blockpack.toBase64EncodedString()));
        }

      case "blockpack_delete":
        {
          // Python function signature:
          //    (blockpack_id: int) -> bool
          args.expectSize(1);
          long blockpackId = args.getStrictLong(0);
          var blockpack = job.blockpacks.releaseById(blockpackId);
          if (blockpack == null) {
            throw new IllegalStateException(
                String.format(
                    "`%s` failed to find BlockPack[%d] to delete", functionName, blockpackId));
          }
          return OPTIONAL_JSON_TRUE;
        }

      case "blockpacker_create":
        // Python function signature:
        //    () -> int
        return Optional.of(new JsonPrimitive(job.blockpackers.retain(new BlockPacker())));

      case "blockpacker_add_blocks":
        {
          // Python function signature:
          //    (blockpacker_id: int, base_pos: BlockPos,
          //     base64_setblocks: str, base64_fills: str, blocks: List[str]) -> bool
          args.expectSize(5);
          long blockpackerId = args.getStrictLong(0);
          List<Integer> basePos = args.getIntListWithSize(1, 3);
          String setblocksBase64 = args.getString(2);
          String fillsBase64 = args.getString(3);
          List<String> blocks = args.getConvertibleStringList(4);

          var blockpacker = job.blockpackers.getById(blockpackerId);
          if (blockpacker == null) {
            throw new IllegalStateException(
                String.format("`%s` failed to find BlockPacker[%d]", functionName, blockpackerId));
          }

          blockpacker.addBlocks(
              basePos.get(0), basePos.get(1), basePos.get(2), setblocksBase64, fillsBase64, blocks);
          return OPTIONAL_JSON_TRUE;
        }

      case "blockpacker_add_blockpack":
        {
          // Python function signature:
          //    (blockpacker_id: int, blockpack_id: int,
          //     rotation: Rotation = None, offset: BlockPos = None) -> bool
          args.expectSize(4);

          long blockpackerId = args.getStrictLong(0);
          long blockpackId = args.getStrictLong(1);

          int[] rotation = null;
          if (args.get(2) != null) {
            rotation = args.getIntListWithSize(2, 9).stream().mapToInt(Integer::intValue).toArray();
          }

          int[] offset = null;
          if (args.get(3) != null) {
            offset = args.getIntListWithSize(3, 3).stream().mapToInt(Integer::intValue).toArray();
          }

          var blockpacker = job.blockpackers.getById(blockpackerId);
          if (blockpacker == null) {
            throw new IllegalStateException(
                String.format("`%s` failed to find BlockPacker[%d]", functionName, blockpackerId));
          }

          var blockpack = job.blockpacks.getById(blockpackId);
          if (blockpack == null) {
            throw new IllegalStateException(
                String.format("`%s` failed to find BlockPack[%d]", functionName, blockpackId));
          }

          blockpack.getBlocks(
              new BlockPack.TransformedBlockConsumer(rotation, offset, blockpacker));

          return OPTIONAL_JSON_TRUE;
        }

      case "blockpacker_pack":
        {
          // Python function signature:
          //    (blockpacker_id: int, comments: Dict[str, str]) -> int
          args.expectSize(2);
          long blockpackerId = args.getStrictLong(0);
          var comments = args.getConvertibleStringMap(1);

          var blockpacker = job.blockpackers.getById(blockpackerId);
          if (blockpacker == null) {
            throw new IllegalStateException(
                String.format("`%s` failed to find BlockPacker[%d]", functionName, blockpackerId));
          }

          blockpacker.comments().putAll(comments);
          return Optional.of(new JsonPrimitive(job.blockpacks.retain(blockpacker.pack())));
        }

      case "blockpacker_delete":
        {
          // Python function signature:
          //    (blockpacker_id: int) -> bool
          args.expectSize(1);
          long blockpackerId = args.getStrictLong(0);

          var blockpacker = job.blockpackers.releaseById(blockpackerId);
          if (blockpacker == null) {
            throw new IllegalStateException(
                String.format("`%s` failed to find BlockPacker[%d]", functionName, blockpackerId));
          }
          return OPTIONAL_JSON_TRUE;
        }

      case "await_loaded_region":
        {
          args.expectSize(4);
          int arg0 = args.getStrictInt(0);
          int arg1 = args.getStrictInt(1);
          int arg2 = args.getStrictInt(2);
          int arg3 = args.getStrictInt(3);
          var jobOpId = new JobOperationId(job.jobId(), funcCallId);
          var listener =
              new ChunkLoadEventListener(
                  arg0,
                  arg1,
                  arg2,
                  arg3,
                  (boolean success, boolean removeFromListeners) -> {
                    // TODO(maxuser): The calling convention should be respected within Job::respond
                    // so that it's applied universally for all async script functions, not just for
                    // this one.
                    job.respond(
                        funcCallId,
                        ScriptValue.fromJson(
                            functionCall.callingConvention()
                                    == ScriptFunctionCall.CallingConvention.JAVA
                                ? new JsonPrimitive(job.objects.retain(success))
                                : new JsonPrimitive(success)),
                        true);
                    job.removeOperation(funcCallId);
                    if (removeFromListeners) {
                      chunkLoadEventListeners.remove(jobOpId);
                    }
                  });
          listener.updateChunkStatuses();
          if (!listener.checkFullyLoaded()) {
            job.addOperation(funcCallId, listener);
            chunkLoadEventListeners.put(jobOpId, listener);
          }
          return Optional.empty();
        }

      case "java_string":
        args.expectSize(1);
        return Optional.of(new JsonPrimitive(job.objects.retain(args.getString(0))));

      case "java_float":
        args.expectSize(1);
        return Optional.of(
            new JsonPrimitive(job.objects.retain(Float.valueOf((float) args.getDouble(0)))));

      case "java_double":
        args.expectSize(1);
        return Optional.of(new JsonPrimitive(job.objects.retain(args.getDouble(0))));

      case "java_long":
        args.expectSize(1);
        return Optional.of(new JsonPrimitive(job.objects.retain(args.getStrictLong(0))));

      case "java_int":
        args.expectSize(1);
        return Optional.of(new JsonPrimitive(job.objects.retain(args.getStrictInt(0))));

      case "java_bool":
        args.expectSize(1);
        return Optional.of(new JsonPrimitive(job.objects.retain(args.getBoolean(0))));

      case "java_class":
        return Optional.of(
            javaClass(job.objects, mappingsLoader.get(), job.javaAccessPolicy(), args));

      case "java_ctor":
        {
          args.expectSize(1);
          var target = (Class<?>) job.objects.getById(args.getStrictLong(0));
          var ctor = new ClassConstructor(target);
          return Optional.of(new JsonPrimitive(job.objects.retain(ctor)));
        }

      case "java_new_instance":
        return Optional.of(
            javaNewInstance(job.objects, mappingsLoader.get(), job.javaAccessPolicy(), args));

      case "java_member":
        return Optional.of(javaMember(job.objects, args));

      case "java_call_method":
        return Optional.of(
            javaCallMethod(job.objects, mappingsLoader.get(), job.javaAccessPolicy(), args));

      case "java_call_script_function":
        {
          // Try to parse first arg as either a long (and interpret it as a Java object handle
          // referencing a String) or directly as a JSON string.
          OptionalLong funcNameObjectHandle =
              ScriptFunctionCall.ArgList.getStrictLongValue(args.get(0));
          final String funcName;
          if (funcNameObjectHandle.isPresent()) {
            var functionNameObject = (Object) job.objects.getById(funcNameObjectHandle.getAsLong());
            if (functionNameObject instanceof String string) {
              funcName = string;
            } else {
              throw new IllegalArgumentException(
                  String.format(
                      "Expected first arg to java_call_script_function to be a handle to a Java"
                          + " String but got `%s` instead: %s",
                      functionNameObject.getClass().getName(), functionNameObject));
            }
          } else {
            funcName = args.getString(0);
          }
          List<Object> params = new ArrayList<>();
          for (int i = 1; i < args.size(); ++i) {
            params.add(job.objects.getById(args.getStrictLong(i)));
          }
          var funcCall = new ScriptFunctionCall(funcName, params);
          funcCall.setCallingConvention(ScriptFunctionCall.CallingConvention.JAVA);
          Optional<JsonElement> result = runExternalScriptFunction(job, funcCallId, funcCall);
          return result.isEmpty()
              ? result
              : Optional.of(new JsonPrimitive(job.objects.retain(result)));
        }

      case "java_access_field":
        return Optional.of(
            javaAccessField(job.objects, mappingsLoader.get(), job.javaAccessPolicy(), args));

      case "java_array_length":
        {
          args.expectSize(1);
          var array = (Object[]) job.objects.getById(args.getStrictLong(0));
          return Optional.of(new JsonPrimitive(array.length));
        }

      case "java_array_index":
        {
          args.expectSize(2);
          var array = (Object[]) job.objects.getById(args.getStrictLong(0));
          int index = args.getStrictInt(1);
          var result = array[index];
          return Optional.of(new JsonPrimitive(job.objects.retain(result)));
        }

      case "java_new_array":
        return Optional.of(
            javaNewArray(job.objects, mappingsLoader.get(), job.javaAccessPolicy(), args));

      case "java_to_string":
        return Optional.of(
            javaToString(job.objects, mappingsLoader.get(), job.javaAccessPolicy(), args));

      case "java_unbox":
        return Optional.of(javaUnbox(job.objects, args));

      case "java_type_info":
        return Optional.of(javaTypeInfo(job.objects, args));

      case "java_assign":
        {
          args.expectArgs("dest", "source");
          long dest = args.getStrictLong(0);
          long source = args.getStrictLong(1);
          job.objects.reassignId(dest, job.objects.getById(source));
          return OPTIONAL_JSON_NULL;
        }

      case "java_field_names":
        return Optional.of(
            javaFieldNames(job.objects, mappingsLoader.get(), job.javaAccessPolicy(), args));

      case "java_method_names":
        return Optional.of(
            javaMethodNames(job.objects, mappingsLoader.get(), job.javaAccessPolicy(), args));

      case "java_release":
        for (var arg : args.rawArgs()) {
          // For convenience, don't complain if a script attempts to release ID 0 which represents
          // null. This allows scripts to call Java methods and access Java fields with a null value
          // without requiring scripts to handle 0/null conditionally.
          long id = ScriptFunctionCall.ArgList.getStrictLongValue(arg).getAsLong();
          if (id != 0) {
            job.objects.releaseById(id);
          }
        }
        return OPTIONAL_JSON_NULL;

      case "eval_pyjinn_script":
        {
          args.expectSize(2);
          String scriptName = args.getString(0);
          String scriptCode = args.getString(1);
          var script = jobs.createPyjinnSubjob(job, funcCallId, scriptName, scriptCode);
          return Optional.of(new JsonPrimitive(job.objects.retain(script)));
        }

      case "pyj_call_method":
        return Optional.of(pyjCallMethod(job.objects, args));

      case "pyj_script_get":
        return Optional.of(pyjScriptGet(job.objects, args));

      case "pyj_script_set":
        return Optional.of(pyjScriptSet(job.objects, args));

      case "pyj_script_exit":
        return Optional.of(pyjScriptExit(job.objects, args));

      case "pyj_getattr":
        return Optional.of(pyjGetAttr(job.objects, args));

      case "pyj_call":
        return Optional.of(pyjCall(job.objects, args));

      case "pyj_len":
        return Optional.of(pyjLen(job.objects, args));

      case "pyj_getitem":
        return Optional.of(pyjGetItem(job.objects, args));

      case "pyj_contains":
        return Optional.of(pyjContains(job.objects, args));

      case "pyj_tuple":
        return Optional.of(pyjTuple(job.objects, args));

      case "pyj_list":
        return Optional.of(pyjList(job.objects, args));

      case "flush":
        args.expectSize(0);
        return OPTIONAL_JSON_TRUE;

      case "cancelfn!":
        {
          var cancelfnRetval = Optional.of((JsonElement) new JsonPrimitive("cancelfn!"));
          if (funcCallId != 0) {
            LOGGER.error(
                "Internal error while cancelling function: funcCallId = 0 but got {} in job: {}",
                funcCallId,
                job.jobSummary());
            return cancelfnRetval;
          }
          if (args.size() != 2
              || !(args.get(0) instanceof Number)
              || !(args.get(1) instanceof String)) {
            LOGGER.error(
                "Internal error while cancelling function: expected [int, str] but got {} in job:"
                    + " {}",
                args,
                job.jobSummary());
            return cancelfnRetval;
          }
          long funcIdToCancel = ((Number) args.get(0)).longValue();
          String funcName = (String) args.get(1);
          if (job.cancelOperation(funcIdToCancel)) {
            LOGGER.info(
                "Cancelled function call {} for \"{}\" in job: {}",
                funcIdToCancel,
                funcName,
                job.jobSummary());
          } else {
            LOGGER.warn(
                "Failed to find operation to cancel: funcCallId {} for \"{}\" in job: {}",
                funcIdToCancel,
                funcName,
                job.jobSummary());
          }
          return cancelfnRetval;
        }

      case "exit!":
        if (funcCallId == 0) {
          return Optional.of(new JsonPrimitive("exit!"));
        } else {
          return OPTIONAL_JSON_NULL;
        }
    }

    if (runNoReturnScriptFunction(functionCall)) {
      return Optional.empty();
    }

    return Optional.of(runScriptFunction(job, funcCallId, functionCall).toJson());
  }

  static record ClassConstructor(Class<?> type) {}

  static record ClassMember(Class<?> type, String name) {}

  static void checkJavaAccess(JavaAccessPolicy policy, AccessRequest request) {
    if (!policy.isAllowed(request)) {
      throw new JavaAccessDeniedException(request);
    }
  }

  static JsonElement javaClass(
      ResourceTracker<Object> objects,
      NameMappings mappings,
      JavaAccessPolicy policy,
      ScriptFunctionCall.ArgList args)
      throws ClassNotFoundException {
    args.expectSize(1);
    String runtimeName = mappings.getRuntimeClassName(args.getString(0));
    String prettyName = mappings.getPrettyClassName(runtimeName);
    checkJavaAccess(policy, new AccessRequest(AccessKind.CLASS, prettyName, null, null));
    var object = Class.forName(runtimeName);
    return new JsonPrimitive(objects.retain(object));
  }

  static JsonElement javaNewInstance(
      ResourceTracker<Object> objects,
      NameMappings mappings,
      JavaAccessPolicy policy,
      ScriptFunctionCall.ArgList args)
      throws Exception {
    var klass = (ClassConstructor) objects.getById(args.getStrictLong(0));
    Class<?> targetClass = klass.type();
    Object[] params = new Object[args.size() - 1];
    for (int i = 0; i < params.length; ++i) {
      params[i] = objects.getById(args.getStrictLong(i + 1));
    }
    Class<?>[] paramTypes = Script.TypeChecker.getTypes(params);
    var ctor =
        Script.TypeChecker.findBestMatchingConstructor(
            targetClass, mappings::getPrettyClassName, policy, paramTypes, /* diagnostics= */ null);
    if (ctor.isEmpty()) {
      // Re-run type checker with same args but with error diagnostics for creating exception.
      var diagnostics = new Script.TypeChecker.Diagnostics(mappings::getPrettyClassName);
      Script.TypeChecker.findBestMatchingConstructor(
          targetClass, mappings::getPrettyClassName, policy, paramTypes, diagnostics);
      if (diagnostics.accessDeniedRequest() != null) {
        throw new JavaAccessDeniedException(diagnostics.accessDeniedRequest());
      }
      throw diagnostics.createTruncatedException();
    }
    var result = ctor.get().newInstance(/* env= */ null, params);
    return new JsonPrimitive(objects.retain(result));
  }

  static JsonElement javaCallMethod(
      ResourceTracker<Object> objects,
      NameMappings mappings,
      JavaAccessPolicy policy,
      ScriptFunctionCall.ArgList args)
      throws Exception {
    var target = objects.getById(args.getStrictLong(0));
    var member = (ClassMember) objects.getById(args.getStrictLong(1));
    boolean isStaticMethod = target == null;
    var classForLookup = isStaticMethod ? member.type() : target.getClass();
    Object[] params = new Object[args.size() - 2];
    for (int i = 0; i < params.length; ++i) {
      params[i] = objects.getById(args.getStrictLong(i + 2));
    }
    Class<?>[] paramTypes = Script.TypeChecker.getTypes(params);
    var method =
        Script.TypeChecker.findBestMatchingMethod(
            classForLookup,
            isStaticMethod,
            mappings::getRuntimeMethodNames,
            mappings::getPrettyClassName,
            policy,
            member.name(),
            paramTypes,
            /* diagnostics= */ null);
    if (method.isEmpty()) {
      // Re-run type checker with same args but with error diagnostics for creating exception.
      var diagnostics = new Script.TypeChecker.Diagnostics(mappings::getPrettyClassName);
      Script.TypeChecker.findBestMatchingMethod(
          classForLookup,
          isStaticMethod,
          mappings::getRuntimeMethodNames,
          mappings::getPrettyClassName,
          policy,
          member.name(),
          paramTypes,
          diagnostics);
      if (diagnostics.accessDeniedRequest() != null) {
        throw new JavaAccessDeniedException(diagnostics.accessDeniedRequest());
      }
      throw diagnostics.createTruncatedException();
    }
    var result = method.get().invoke(/* env= */ null, target, params);
    return new JsonPrimitive(objects.retain(result));
  }

  static JsonElement javaAccessField(
      ResourceTracker<Object> objects,
      NameMappings mappings,
      JavaAccessPolicy policy,
      ScriptFunctionCall.ArgList args)
      throws Exception {
    args.expectSize(2);
    var target = objects.getById(args.getStrictLong(0));
    var member = (ClassMember) objects.getById(args.getStrictLong(1));
    boolean isClass = target instanceof Class;
    Class<?> targetClass = (target == null || isClass) ? member.type() : target.getClass();
    var field = targetClass.getField(mappings.getRuntimeFieldName(targetClass, member.name()));
    Class<?> declaringClass = field.getDeclaringClass();
    checkJavaAccess(
        policy,
        new AccessRequest(
            AccessKind.FIELD,
            mappings.getPrettyClassName(declaringClass.getName()),
            member.name(),
            declaringClass));
    var result = field.get(isClass ? null : target);
    return new JsonPrimitive(objects.retain(result));
  }

  static JsonElement javaToString(
      ResourceTracker<Object> objects,
      NameMappings mappings,
      JavaAccessPolicy policy,
      ScriptFunctionCall.ArgList args) {
    args.expectSize(1);
    var object = objects.getById(args.getStrictLong(0));
    if (object != null) {
      Class<?> targetClass = object.getClass();
      checkJavaAccess(
          policy,
          new AccessRequest(
              AccessKind.METHOD,
              mappings.getPrettyClassName(targetClass.getName()),
              "toString",
              targetClass));
    }
    return new JsonPrimitive(object == null ? "null" : object.toString());
  }

  static JsonElement javaMethodNames(
      ResourceTracker<Object> objects,
      NameMappings mappings,
      JavaAccessPolicy policy,
      ScriptFunctionCall.ArgList args) {
    args.expectSize(1);
    var object = objects.getById(args.getStrictLong(0));
    if (object instanceof Class<?> klass) {
      checkJavaAccess(
          policy,
          new AccessRequest(
              AccessKind.CLASS, mappings.getPrettyClassName(klass.getName()), null, klass));
      var array = new JsonArray();
      mappings.getPrettyMethodNames(klass).stream().forEach(array::add);
      return array;
    } else {
      throw new IllegalArgumentException(
          String.format(
              "Expected arg to java_method_names to be a handle to a Java"
                  + " Class but got `%s` instead: %s",
              object == null ? "null" : object.getClass().getName(), object));
    }
  }

  static JsonElement javaMember(ResourceTracker<Object> objects, ScriptFunctionCall.ArgList args) {
    if (args.size() < 2 || args.size() > 3) {
      throw new IllegalArgumentException(
          "java_member expects 2 or 3 args (target, name[, of_instance]) but got " + args.size());
    }
    boolean ofInstance = args.size() == 3 && args.getBoolean(2);
    Object targetObj = objects.getById(args.getStrictLong(0));
    final Class<?> type;
    if (ofInstance) {
      if (targetObj == null) {
        throw new IllegalArgumentException(
            "java_member with of_instance=true requires a non-null target");
      }
      type = targetObj.getClass();
    } else if (targetObj instanceof Class<?> clazz) {
      type = clazz;
    } else {
      throw new IllegalArgumentException(
          "Expected first arg to java_member to be a handle to a Java Class but got `%s`"
              .formatted(targetObj == null ? "null" : targetObj.getClass().getName()));
    }
    String memberName = args.getString(1);
    return new JsonPrimitive(objects.retain(new ClassMember(type, memberName)));
  }

  static JsonElement javaFieldNames(
      ResourceTracker<Object> objects,
      NameMappings mappings,
      JavaAccessPolicy policy,
      ScriptFunctionCall.ArgList args) {
    if (args.size() < 1 || args.size() > 2) {
      throw new IllegalArgumentException(
          "java_field_names expects 1 or 2 args (target[, of_instance]) but got " + args.size());
    }
    boolean ofInstance = args.size() == 2 && args.getBoolean(1);
    Object object = objects.getById(args.getStrictLong(0));
    final Class<?> klass;
    if (ofInstance) {
      if (object == null) {
        throw new IllegalArgumentException(
            "java_field_names with of_instance=true requires a non-null target");
      }
      klass = object.getClass();
    } else if (object instanceof Class<?> c) {
      klass = c;
      checkJavaAccess(
          policy,
          new AccessRequest(
              AccessKind.CLASS, mappings.getPrettyClassName(klass.getName()), null, klass));
    } else {
      throw new IllegalArgumentException(
          String.format(
              "Expected arg to java_field_names to be a handle to a Java Class but got `%s`"
                  + " instead: %s",
              object == null ? "null" : object.getClass().getName(), object));
    }
    var array = new JsonArray();
    mappings.getPrettyFieldNames(klass).stream().forEach(array::add);
    return array;
  }

  static JsonElement javaNewArray(
      ResourceTracker<Object> objects,
      NameMappings mappings,
      JavaAccessPolicy policy,
      ScriptFunctionCall.ArgList args) {
    if (args.size() == 0) {
      throw new IllegalArgumentException("java_new_array has 1 required arg but got no args");
    }
    long classHandle = args.getStrictLong(0);
    Object argId0 = classHandle == 0L ? Object.class : objects.getById(classHandle);
    if (argId0 instanceof Class<?> clazz) {
      if (classHandle != 0L && !clazz.isPrimitive()) {
        checkJavaAccess(
            policy,
            new AccessRequest(
                AccessKind.CLASS, mappings.getPrettyClassName(clazz.getName()), null, clazz));
      }
      int arraySize = args.size() - 1;
      Object specificArray = Array.newInstance(clazz, arraySize);
      if (clazz.isPrimitive()) {
        if (clazz == byte.class) {
          for (int i = 0; i < arraySize; ++i) {
            Array.setByte(specificArray, i, (Byte) objects.getById(args.getStrictLong(i + 1)));
          }
        } else if (clazz == int.class) {
          for (int i = 0; i < arraySize; ++i) {
            Array.setInt(specificArray, i, (Integer) objects.getById(args.getStrictLong(i + 1)));
          }
        } else if (clazz == long.class) {
          for (int i = 0; i < arraySize; ++i) {
            Array.setLong(specificArray, i, (Long) objects.getById(args.getStrictLong(i + 1)));
          }
        } else if (clazz == float.class) {
          for (int i = 0; i < arraySize; ++i) {
            Array.setFloat(specificArray, i, (Float) objects.getById(args.getStrictLong(i + 1)));
          }
        } else if (clazz == double.class) {
          for (int i = 0; i < arraySize; ++i) {
            Array.setDouble(specificArray, i, (Double) objects.getById(args.getStrictLong(i + 1)));
          }
        } else if (clazz == char.class) {
          for (int i = 0; i < arraySize; ++i) {
            Array.setChar(specificArray, i, (Character) objects.getById(args.getStrictLong(i + 1)));
          }
        } else if (clazz == short.class) {
          for (int i = 0; i < arraySize; ++i) {
            Array.setShort(specificArray, i, (Short) objects.getById(args.getStrictLong(i + 1)));
          }
        } else {
          throw new IllegalArgumentException(
              "Unexpected primitive type '%s' passed as first param to java_new_array"
                  .formatted(clazz.getName()));
        }
      } else {
        for (int i = 0; i < arraySize; ++i) {
          Array.set(specificArray, i, objects.getById(args.getStrictLong(i + 1)));
        }
      }
      return new JsonPrimitive(objects.retain(specificArray));
    } else {
      throw new IllegalArgumentException(
          "Expected first arg to java_new_array to be a Java class (Class<?>) but got %s"
              .formatted(argId0 == null ? "null" : argId0.getClass().getName()));
    }
  }

  /**
   * Returns type metadata for a Java object (or {@code Class<?>} when {@code as_class=true}) using
   * pure {@code Class} / {@code isAssignableFrom} checks without executing user code or returning a
   * {@code Class<?>} handle.
   */
  static JsonElement javaTypeInfo(
      ResourceTracker<Object> objects, ScriptFunctionCall.ArgList args) {
    if (args.size() < 1 || args.size() > 2) {
      throw new IllegalArgumentException(
          "java_type_info expects 1 or 2 args (target[, as_class]) but got " + args.size());
    }
    Object obj = objects.getById(args.getStrictLong(0));
    boolean asClass = args.size() == 2 && args.getBoolean(1);
    if (obj == null) {
      throw new IllegalArgumentException("java_type_info target is null");
    }
    final Class<?> cls;
    if (asClass) {
      if (!(obj instanceof Class<?> c)) {
        throw new IllegalArgumentException(
            "Expected first arg to java_type_info(as_class=true) to be a Java Class but got "
                + obj.getClass().getName());
      }
      cls = c;
    } else {
      cls = obj.getClass();
    }
    var info = new JsonObject();
    info.addProperty("class_name", cls.getName());
    info.addProperty("is_array", cls.isArray());
    info.addProperty("is_enum", cls.isEnum());
    info.addProperty("is_iterable", Iterable.class.isAssignableFrom(cls));
    info.addProperty("is_collection", Collection.class.isAssignableFrom(cls));
    info.addProperty("is_pyj_object", Script.PyjObject.class.isAssignableFrom(cls));
    info.addProperty("is_pyj_function", Script.Function.class.isAssignableFrom(cls));
    info.addProperty("is_pyj_lengthable", Script.Lengthable.class.isAssignableFrom(cls));
    info.addProperty("is_pyj_item_getter", Script.ItemGetter.class.isAssignableFrom(cls));
    info.addProperty("is_pyj_item_container", Script.ItemContainer.class.isAssignableFrom(cls));
    return info;
  }

  /**
   * Unboxes a Java object handle if it holds {@code null}, {@link Boolean}, {@link Integer}, {@link
   * Float}, {@link Double}, or {@link String}, without invoking {@code toString()} or reflection on
   * arbitrary objects.
   */
  static JsonElement javaUnbox(ResourceTracker<Object> objects, ScriptFunctionCall.ArgList args) {
    if (args.size() < 1 || args.size() > 2) {
      throw new IllegalArgumentException(
          "java_unbox expects 1 or 2 args (target[, release]) but got " + args.size());
    }
    long id = args.getStrictLong(0);
    boolean releaseIfUnboxed = args.size() == 2 && args.getBoolean(1);
    Object object = objects.getById(id);
    final String typeTag;
    final JsonElement value;
    if (object == null) {
      typeTag = "null";
      value = JsonNull.INSTANCE;
    } else if (object instanceof Boolean b) {
      typeTag = "bool";
      value = new JsonPrimitive(b);
    } else if (object instanceof Integer i) {
      typeTag = "int";
      value = new JsonPrimitive(i);
    } else if (object instanceof Float f) {
      typeTag = "float";
      value = Float.isFinite(f) ? new JsonPrimitive(f) : new JsonPrimitive(f.toString());
    } else if (object instanceof Double d) {
      typeTag = "double";
      value = Double.isFinite(d) ? new JsonPrimitive(d) : new JsonPrimitive(d.toString());
    } else if (object instanceof String s) {
      typeTag = "str";
      value = new JsonPrimitive(s);
    } else {
      return JsonNull.INSTANCE;
    }
    if (releaseIfUnboxed && id != 0) {
      objects.releaseById(id);
    }
    var result = new JsonArray();
    result.add(typeTag);
    result.add(value);
    return result;
  }

  private static Script requirePyjScript(
      ResourceTracker<Object> objects, long handle, String funcName) {
    Object obj = objects.getById(handle);
    if (!(obj instanceof Script script)) {
      throw new IllegalArgumentException(
          "Expected first arg to "
              + funcName
              + " to be a Script handle but got "
              + (obj == null ? "null" : obj.getClass().getName()));
    }
    return script;
  }

  private static Script.Environment resolvePyjScriptEnv(
      ResourceTracker<Object> objects, long handle, String funcName) {
    Object obj = objects.getById(handle);
    if (obj == null) {
      return null;
    }
    if (obj instanceof Script script) {
      return script.mainModule().globals();
    }
    throw new IllegalArgumentException(
        "Expected second arg to "
            + funcName
            + " to be a Script handle or null but got "
            + obj.getClass().getName());
  }

  /**
   * Invokes a dynamic method on a {@link Script.PyjObject} handle without exposing {@link
   * Script.PyjObject#UNDEFINED_RESULT}, {@link Script.Environment}, or {@code Object.equals}
   * reflection in Python.
   *
   * <p>Returns {@link JsonNull#INSTANCE} if the method is undefined on the target Pyjinn object, or
   * a 1-element JSON array containing the retained Java handle (or {@code 0} for {@code null}) of
   * the return value.
   */
  static JsonElement pyjCallMethod(ResourceTracker<Object> objects, ScriptFunctionCall.ArgList args)
      throws Exception {
    if (args.size() < 3) {
      throw new IllegalArgumentException(
          "pyj_call_method expects at least 3 args (target, script, method_name, *args) but got "
              + args.size());
    }
    Object targetObj = objects.getById(args.getStrictLong(0));
    if (!(targetObj instanceof Script.PyjObject pyjObject)) {
      throw new IllegalArgumentException(
          "Expected first arg to pyj_call_method to be a Script.PyjObject handle but got "
              + (targetObj == null ? "null" : targetObj.getClass().getName()));
    }
    Script.Environment env = resolvePyjScriptEnv(objects, args.getStrictLong(1), "pyj_call_method");
    String methodName = args.getString(2);
    Object[] params = new Object[args.size() - 3];
    for (int i = 0; i < params.length; ++i) {
      params[i] = objects.getById(args.getStrictLong(i + 3));
    }
    Object result = pyjObject.callMethod(env, methodName, params);
    if (result == Script.PyjObject.UNDEFINED_RESULT) {
      return JsonNull.INSTANCE;
    }
    var out = new JsonArray();
    out.add(result == null ? 0L : objects.retain(result));
    return out;
  }

  static JsonElement pyjScriptGet(
      ResourceTracker<Object> objects, ScriptFunctionCall.ArgList args) {
    args.expectSize(2);
    Script script = requirePyjScript(objects, args.getStrictLong(0), "pyj_script_get");
    Object result = script.get(args.getString(1));
    return new JsonPrimitive(result == null ? 0L : objects.retain(result));
  }

  static JsonElement pyjScriptSet(
      ResourceTracker<Object> objects, ScriptFunctionCall.ArgList args) {
    args.expectSize(3);
    Script script = requirePyjScript(objects, args.getStrictLong(0), "pyj_script_set");
    script.set(args.getString(1), objects.getById(args.getStrictLong(2)));
    return JsonNull.INSTANCE;
  }

  static JsonElement pyjScriptExit(
      ResourceTracker<Object> objects, ScriptFunctionCall.ArgList args) {
    if (args.size() < 1 || args.size() > 2) {
      throw new IllegalArgumentException(
          "pyj_script_exit expects 1 or 2 args (script[, exit_code]) but got " + args.size());
    }
    Script script = requirePyjScript(objects, args.getStrictLong(0), "pyj_script_exit");
    if (args.size() == 2 && args.get(1) != null) {
      script.exit(args.getStrictInt(1));
    } else {
      script.exit();
    }
    return JsonNull.INSTANCE;
  }

  static JsonElement pyjGetAttr(ResourceTracker<Object> objects, ScriptFunctionCall.ArgList args) {
    args.expectSize(2);
    Object targetObj = objects.getById(args.getStrictLong(0));
    if (!(targetObj instanceof Script.PyjObject pyjObject)) {
      throw new IllegalArgumentException(
          "Expected first arg to pyj_getattr to be a Script.PyjObject handle but got "
              + (targetObj == null ? "null" : targetObj.getClass().getName()));
    }
    String name = args.getString(1);
    if (!pyjObject.__dict__.__contains__(name)) {
      return JsonNull.INSTANCE;
    }
    Object value = pyjObject.__dict__.get(name);
    var out = new JsonArray();
    out.add(value == null ? 0L : objects.retain(value));
    return out;
  }

  static JsonElement pyjCall(ResourceTracker<Object> objects, ScriptFunctionCall.ArgList args)
      throws Exception {
    if (args.size() < 3 || args.size() > 4) {
      throw new IllegalArgumentException(
          "pyj_call expects 3 or 4 args (callable, script, args[, kwargs]) but got " + args.size());
    }
    Object targetObj = objects.getById(args.getStrictLong(0));
    if (!(targetObj instanceof Script.Function function)) {
      throw new IllegalArgumentException(
          "Expected first arg to pyj_call to be a Script.Function handle but got "
              + (targetObj == null ? "null" : targetObj.getClass().getName()));
    }
    Script.Environment env = resolvePyjScriptEnv(objects, args.getStrictLong(1), "pyj_call");
    Object rawArgList = args.get(2);
    if (!(rawArgList instanceof List<?> argHandles)) {
      throw new IllegalArgumentException(
          "Expected third arg to pyj_call to be a list of handles but got " + rawArgList);
    }
    Map<String, Object> kwargHandles =
        (args.size() == 4 && args.get(3) != null) ? args.getStringKeyMap(3) : null;
    boolean hasKwargs = kwargHandles != null && !kwargHandles.isEmpty();
    Object[] params = new Object[argHandles.size() + (hasKwargs ? 1 : 0)];
    for (int i = 0; i < argHandles.size(); ++i) {
      OptionalLong handle = ScriptFunctionCall.ArgList.getStrictLongValue(argHandles.get(i));
      if (handle.isEmpty()) {
        throw new IllegalArgumentException(
            "Expected handle in pyj_call args at index " + i + " but got " + argHandles.get(i));
      }
      params[i] = objects.getById(handle.getAsLong());
    }
    if (hasKwargs) {
      var kwArgs = new Script.KeywordArgs();
      for (var entry : kwargHandles.entrySet()) {
        OptionalLong handle = ScriptFunctionCall.ArgList.getStrictLongValue(entry.getValue());
        if (handle.isEmpty()) {
          throw new IllegalArgumentException(
              "Expected handle in pyj_call kwargs for key '"
                  + entry.getKey()
                  + "' but got "
                  + entry.getValue());
        }
        kwArgs.put(entry.getKey(), objects.getById(handle.getAsLong()));
      }
      params[argHandles.size()] = kwArgs;
    }
    Object result = function.call(env, params);
    return new JsonPrimitive(result == null ? 0L : objects.retain(result));
  }

  static JsonElement pyjLen(ResourceTracker<Object> objects, ScriptFunctionCall.ArgList args) {
    args.expectSize(1);
    Object targetObj = objects.getById(args.getStrictLong(0));
    if (!(targetObj instanceof Script.Lengthable lengthable)) {
      throw new IllegalArgumentException(
          "Expected arg to pyj_len to be a Script.Lengthable handle but got "
              + (targetObj == null ? "null" : targetObj.getClass().getName()));
    }
    return new JsonPrimitive(lengthable.__len__());
  }

  static JsonElement pyjGetItem(ResourceTracker<Object> objects, ScriptFunctionCall.ArgList args) {
    args.expectSize(2);
    Object targetObj = objects.getById(args.getStrictLong(0));
    if (!(targetObj instanceof Script.ItemGetter itemGetter)) {
      throw new IllegalArgumentException(
          "Expected first arg to pyj_getitem to be a Script.ItemGetter handle but got "
              + (targetObj == null ? "null" : targetObj.getClass().getName()));
    }
    Object result = itemGetter.__getitem__(objects.getById(args.getStrictLong(1)));
    return new JsonPrimitive(result == null ? 0L : objects.retain(result));
  }

  static JsonElement pyjContains(ResourceTracker<Object> objects, ScriptFunctionCall.ArgList args) {
    args.expectSize(2);
    Object targetObj = objects.getById(args.getStrictLong(0));
    if (!(targetObj instanceof Script.ItemContainer itemContainer)) {
      throw new IllegalArgumentException(
          "Expected first arg to pyj_contains to be a Script.ItemContainer handle but got "
              + (targetObj == null ? "null" : targetObj.getClass().getName()));
    }
    return new JsonPrimitive(itemContainer.__contains__(objects.getById(args.getStrictLong(1))));
  }

  static JsonElement pyjTuple(ResourceTracker<Object> objects, ScriptFunctionCall.ArgList args) {
    Object[] elements = new Object[args.size()];
    for (int i = 0; i < args.size(); ++i) {
      elements[i] = objects.getById(args.getStrictLong(i));
    }
    return new JsonPrimitive(objects.retain(new Script.PyjTuple(elements)));
  }

  static JsonElement pyjList(ResourceTracker<Object> objects, ScriptFunctionCall.ArgList args) {
    List<Object> elements = new ArrayList<>(args.size());
    for (int i = 0; i < args.size(); ++i) {
      elements.add(objects.getById(args.getStrictLong(i)));
    }
    return new JsonPrimitive(objects.retain(new Script.PyjList(elements)));
  }

  public static void handleAutorun(String worldName) {
    LOGGER.info("Handling autorun for world `{}`", worldName);
    var commands = new ArrayList<Message>();

    var wildcardCommands = config.getAutorunCommands("*");
    if (wildcardCommands != null) {
      LOGGER.info(
          "Matched {} command(s) with autorun[*] for world `{}`",
          wildcardCommands.size(),
          worldName);
      commands.addAll(wildcardCommands);
    }

    var worldCommands = config.getAutorunCommands(worldName);
    if (worldCommands != null) {
      LOGGER.info("Matched {} command(s) with autorun[{}]", worldCommands.size(), worldName);
      commands.addAll(worldCommands);
    }

    for (var command : commands) {
      LOGGER.info("Running autorun command for world `{}`: {}", worldName, command);
      processMessage(command);
    }
  }

  private static volatile long lastTickStartTime = 0;

  private static double entityPositionInterpolation() {
    var minecraft = Minecraft.getInstance();
    double millisPerTick = minecraft.level.tickRateManager().millisecondsPerTick();
    long now = System.currentTimeMillis();
    return Math.min(1., (now - lastTickStartTime) / millisPerTick);
  }

  public static void onClientWorldTick() {
    var tickExecutionCycles = openPyjinnExecutionCycles();
    try {
      // Process tick event listeners from Pyjinn scripts.
      ScriptValue eventValue = null;
      for (var entry : tickEventListeners.entrySet()) {
        var listener = entry.getValue();
        if (listener.isActive()) {
          if (eventValue == null) {
            var event = new TickEvent();
            event.time = System.currentTimeMillis() / 1000.;
            eventValue = ScriptValue.of(event);
          }
          listener.respond(eventValue);
        }
      }

      lastTickStartTime = System.currentTimeMillis();
      if (config != null && ++clientTickEventCounter % config.ticksPerCycle() == 0) {
        var minecraft = Minecraft.getInstance();
        if (minecraft != null) {
          var player = minecraft.player;

          String worldName = getWorldName();
          if (!autorunHandled.getAndSet(true) && worldName != null) {
            systemMessageQueue.clear();
            config.load();
            reportConfigLoadErrors();
            handleAutorun(worldName);
          }

          if (player != null && (!systemMessageQueue.isEmpty() || !jobs.getMap().isEmpty())) {
            processMessageQueue(true /* processSystemMessages */, job -> job.tickQueue().poll());
          }
        }
      }
    } finally {
      closePyjinnExecutionCycles(tickExecutionCycles);
    }
  }

  private static void reportConfigLoadErrors() {
    for (String error : config.loadErrors()) {
      systemMessageQueue.logUserError("{}", error);
    }
  }

  public static void reportException(Throwable e) {
    ScriptExceptionHandler.reportException(systemMessageQueue, e);
  }

  public static void reportJobException(Job job, Throwable e) {
    ScriptExceptionHandler.reportException(systemMessageQueue, job, e);
  }

  public static void processMessageQueue(
      boolean processSystemMessages, Function<JobControl, Message> jobMessageQueue) {
    var minecraft = Minecraft.getInstance();
    boolean hasMessage;
    int iterations = 0;
    long loopStartTimeUsecs = System.nanoTime() / 1000;
    do {
      hasMessage = false;
      ++iterations;
      if (processSystemMessages) {
        Message sysMessage = systemMessageQueue.poll();
        if (sysMessage != null) {
          hasMessage = true;
          processMessage(sysMessage);
        }
      }
      for (var job : jobs.getMap().values()) {
        if (job.state() == JobState.RUNNING || job.state() == JobState.DONE) {
          if (job instanceof Job.SubprocessJob externalJob) {
            try {
              Message message = jobMessageQueue.apply(externalJob);
              if (message != null) {
                hasMessage = true;
                if (message.type() == Message.Type.FUNCTION_CALL) {
                  String functionName = message.value();
                  var funcCallData = (Message.FunctionCallData) message.data();
                  processScriptFunction(
                      externalJob, functionName, funcCallData.funcCallId(), funcCallData.args());

                } else {
                  // TODO(maxuser): Stash level in UndoableAction as a WeakReference<Level> so
                  // that an undo operation gets applied only to the world that at existed at the
                  // time the UndoableAction was created.
                  Level level = minecraft.level;
                  jobs.getUndoForJob(externalJob)
                      .ifPresent(u -> u.processCommandToUndo(level, message));
                  processMessage(message);
                }
              }
            } catch (RuntimeException e) {
              externalJob.logJobException(e);
            }
          } else {
            Message message = jobMessageQueue.apply(job);
            if (message != null) {
              hasMessage = true;
              processMessage(message);
            }
          }
        }
      }
    } while (hasMessage
        && iterations < config.maxCommandsPerCycle()
        && System.nanoTime() / 1000 - loopStartTimeUsecs < config.commandCycleDeadlineUsecs());

    /*
    if (config.debugOutput()) {
      long elapsedUsecs = System.nanoTime() / 1000 - loopStartTimeUsecs;
      if (elapsedUsecs >= config.commandCycleDeadlineUsecs()) {
        LOGGER.info(
            "Tick loop processed {} iterations in {} usecs (exceeded deadline of {} usecs)",
            iterations,
            elapsedUsecs,
            config.commandCycleDeadlineUsecs());
      } else {
        LOGGER.info("Tick loop processed {} iterations in {} usecs", iterations, elapsedUsecs);
      }
    }
    */
  }
}
