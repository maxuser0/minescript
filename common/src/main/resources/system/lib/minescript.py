# SPDX-FileCopyrightText: © 2022-2026 Greg Christiana <maxuser@minescript.net>
# SPDX-License-Identifier: GPL-3.0-only

# WARNING: This file is generated from the Minescript jar file. This file will
# be overwritten automatically when Minescript updates to a new version. If you
# make edits to this file, make sure to save a backup copy when upgrading to a
# new version of Minescript.

"""minescript v5.1 distributed via Minescript jar file

Usage: import minescript  # from Python script

This module contains APIs for scripts to call into the Minescript mod. It should be imported by
scripts as a library and not run directly.

APIs in this module are compatible with both Python and Pyjinn scripts unless `"Compatibility:"`
is specified.
"""

import base64
import json
import os
import queue
import sys
import minescript_runtime

from array import array
from dataclasses import dataclass, asdict
from minescript_runtime import (
    await_script_function, call_async_script_function, send_script_function_request,
    tick_loop, render_loop, script_loop,
    ScriptFunction, NoReturnScriptFunction,
    ExceptionHandler)
from typing import Any, List, Set, Dict, Tuple, Optional, Callable, Union


BlockPos = Tuple[int, int, int]
"""Tuple representing `(x: int, y: int, z: int)` position in block space."""

Vector3f = Tuple[float, float, float]
"""Tuple representing `(x: float, y: float, z: float)` position or offset in 3D space."""


@dataclass
class MinescriptRuntimeOptions:
  """Minscript module options.
  
  Compatibility: Python only.
  """
  legacy_dict_return_values: bool = False  # set to `True` to emulate behavior before v4.0

options = MinescriptRuntimeOptions()


def execute(command: str):
  """Executes the given command.

  If `command` is prefixed by a backslash, it's treated as Minescript command,
  otherwise it's treated as a Minecraft command (the slash prefix is optional).

  *Note: This was named `exec` in Minescript 2.0. The old name is no longer
  available in v3.0.*

  Since: v2.1
  """
  if not isinstance(command, str):
    raise TypeError("Argument must be a string.")
  return (command,)

execute = NoReturnScriptFunction("execute", execute)


def echo(*messages):
  """Echoes plain-text messages to the chat.

  Echoed messages are visible only to the local player.

  If multiple args are given, join messages with a space separating them.

  Update in v4.0:
    Support multiple plain-text messages.

  Since: v2.0
  """
  return (" ".join([str(m) for m in messages]),)

echo = NoReturnScriptFunction("echo", echo)


def echo_json(json_text):
  """Echoes JSON-formatted text to the chat.

  Echoed text is visible only to the local player.

  `json_text` may be a string representing JSON text, or a list or dict. If it's a list or dict,
  convert it to a JSON string using the standard `json` module.

  Since: v4.0
  """
  if type(json_text) in (dict, list):
    json_text = json.dumps(json_text)

  return (json_text,)

echo_json = NoReturnScriptFunction("echo_json", echo_json)


def chat(*messages):
  """Sends messages to the chat.

  If `messages[0]` is a str starting with a slash or backslash, automatically
  prepends a space so that the messages are sent as a chat and not executed as
  a command. If `len(messages)` is greater than 1, join messages with a space
  separating them.  Ignores empty `messages`.

  Update in v4.0:
    Support multiple messages.

  Since: v2.0
  """
  return (" ".join([str(m) for m in messages]),)

chat = NoReturnScriptFunction("chat", chat)


def log(*messages):
  """Sends messages to latest.log.

  Update in v4.0:
    Support multiple messages of any type. Auto-convert messages to `str`.

  Since: v3.0
  """
  return (" ".join([str(m) for m in messages]),)

log = NoReturnScriptFunction("log", log)


def screenshot(filename: str=None):
  """Takes a screenshot, similar to pressing the F2 key.

  Args:
    filename: if specified, screenshot filename relative to the screenshots directory; ".png"
      extension is added to the screenshot file if it doesn't already have a png extension.

  Since: v2.1
  """
  return (filename,)

screenshot = ScriptFunction("screenshot", screenshot)


@dataclass
class JobInfo:
  job_id: int
  command: List[str]
  source: str
  status: str
  parent_job_id: Union[int, None]
  self: bool

def job_info() -> List[JobInfo]:
  """Return info about active Minescript jobs.

  Returns:
    `JobInfo`.  For the enclosing job, `JobInfo.self` is `True`.

  Since: v4.0
  """
  return ()

def _job_info_result_transform(jobs):
  """(__internal__)"""
  return [JobInfo(**job) for job in jobs]

job_info = ScriptFunction("job_info", job_info, _job_info_result_transform)


def flush():
  """Wait for all previously issued script commands from this job to complete.

  Compatibility: Python only.

  Since: v2.1
  """
  return ()

flush = ScriptFunction("flush", flush)


def player_name() -> str:
  """Gets the local player's name.

  Since: v2.1
  """
  return ()

player_name = ScriptFunction("player_name", player_name)


def player_position() -> List[float]:
  """Gets the local player's position.

  Returns:
    player's position as [x: float, y: float, z: float]

  Update in v4.0:
    Removed `done_callback` arg. Use `player_position().as_async()` for async execution.
  """
  return ()

player_position = ScriptFunction("player_position", player_position)


@dataclass
class ItemStack:
  item: str
  count: int
  nbt: str = None
  slot: int = None
  selected: bool = None

@dataclass
class HandItems:
  main_hand: ItemStack
  off_hand: ItemStack

def player_hand_items() -> HandItems:
  """Gets the items in the local player's hands.

  Returns:
    Items in player's hands.
    (Legacy-style return value can be restored with `options.legacy_dict_return_values = True`)

  Update in v4.0:
    Return `HandItems` instead of `List[Dict[str, Any]]` by default.
    Removed `done_callback` arg. Use `player_hand_items.as_async()` for async execution.

  Since: v2.0
  """
  return ()

def _player_hand_items_result_transform(items):
  """(__internal__)"""
  if options.legacy_dict_return_values:
    return items
  return HandItems(**items)

player_hand_items = ScriptFunction(
    "player_hand_items", player_hand_items, _player_hand_items_result_transform)


def player_inventory() -> List[ItemStack]:
  """Gets the items in the local player's inventory.

  Returns:
    Items in player's inventory.
    (Legacy-style return value can be restored with `options.legacy_dict_return_values = True`)

  Update in v4.0:
    Return `List[ItemStack]` instead of `List[Dict[str, Any]]` by default.
    Removed `done_callback` arg. Use `player_inventory.as_async()` for async execution.

  Update in v3.0:
    Introduced `"slot"` and `"selected"` attributes in the returned
    dict, and `"nbt"` is populated only when NBT data is present. (In prior
    versions, `"nbt"` was always populated, with a value of `null` when NBT data
    was absent.)

  Since: v2.0
  """
  return ()

def _player_inventory_result_transform(items):
  """(__internal__)"""
  if options.legacy_dict_return_values:
    return items
  return [ItemStack(**item) for item in items]

player_inventory = ScriptFunction(
    "player_inventory", player_inventory, _player_inventory_result_transform)


def player_inventory_slot_to_hotbar(slot: int) -> int:
  """Swaps an inventory item into the hotbar.

  Args:
    slot: inventory slot (9 or higher) to swap into the hotbar

  Returns:
    hotbar slot (0-8) into which the inventory item was swapped

  Update in v4.0:
    Removed `done_callback` arg. Use `player_inventory_slot_to_hotbar.as_async(...)`
    for async execution.
  
  Since: v3.0
  """
  return (slot,)

player_inventory_slot_to_hotbar = ScriptFunction(
    "player_inventory_slot_to_hotbar", player_inventory_slot_to_hotbar)


def player_inventory_select_slot(slot: int) -> int:
  """Selects the given slot within the player's hotbar.

  Args:
    slot: hotbar slot (0-8) to select in the player's hand

  Returns:
    previously selected hotbar slot

  Update in v4.0:
    Removed `done_callback` arg. Use `player_inventory_select_slot.as_async(...)` for async execution.

  Since: v3.0
  """
  return (slot,)

player_inventory_select_slot = ScriptFunction(
    "player_inventory_select_slot", player_inventory_select_slot)


def press_key_bind(key_mapping_name: str, pressed: bool):
  """Presses/unpresses a mapped key binding.

  Valid values of `key_mapping_name` include: "key.advancements", "key.attack", "key.back",
  "key.chat", "key.command", "key.drop", "key.forward", "key.fullscreen", "key.hotbar.1",
  "key.hotbar.2", "key.hotbar.3", "key.hotbar.4", "key.hotbar.5", "key.hotbar.6", "key.hotbar.7",
  "key.hotbar.8", "key.hotbar.9", "key.inventory", "key.jump", "key.left",
  "key.loadToolbarActivator", "key.pickItem", "key.playerlist", "key.right",
  "key.saveToolbarActivator", "key.screenshot", "key.smoothCamera", "key.sneak",
  "key.socialInteractions", "key.spectatorOutlines", "key.sprint", "key.swapOffhand",
  "key.togglePerspective", "key.use"

  Args:
    key_mapping_name: name of key binding
    pressed: if `True`, press the bound key, otherwise unpress it

  Since: v4.0
  """
  return (key_mapping_name, pressed)

press_key_bind = ScriptFunction("press_key_bind", press_key_bind)


def player_press_forward(pressed: bool):
  """Starts/stops moving the local player forward, simulating press/release of the 'w' key.

  Args:
    pressed: if `True`, go forward, otherwise stop doing so

  Since: v2.1
  """
  return (pressed,)

player_press_forward = ScriptFunction("player_press_forward", player_press_forward)


def player_press_backward(pressed: bool):
  """Starts/stops moving the local player backward, simulating press/release of the 's' key.

  Args:
    pressed: if `True`, go backward, otherwise stop doing so

  Since: v2.1
  """
  return (pressed,)

player_press_backward = ScriptFunction("player_press_backward", player_press_backward)


def player_press_left(pressed: bool):
  """Starts/stops moving the local player to the left, simulating press/release of the 'a' key.

  Args:
    pressed: if `True`, move to the left, otherwise stop doing so

  Since: v2.1
  """
  return (pressed,)

player_press_left = ScriptFunction("player_press_left", player_press_left)


def player_press_right(pressed: bool):
  """Starts/stops moving the local player to the right, simulating press/release of the 'd' key.

  Args:
    pressed: if `True`, move to the right, otherwise stop doing so

  Since: v2.1
  """
  return (pressed,)

player_press_right = ScriptFunction("player_press_right", player_press_right)


def player_press_jump(pressed: bool):
  """Starts/stops the local player jumping, simulating press/release of the space key.

  Args:
    pressed: if `True`, jump, otherwise stop doing so

  Since: v2.1
  """
  return (pressed,)

player_press_jump = ScriptFunction("player_press_jump", player_press_jump)


def player_press_sprint(pressed: bool):
  """Starts/stops the local player sprinting, simulating press/release of the left control key.

  Args:
    pressed: if `True`, sprint, otherwise stop doing so

  Since: v2.1
  """
  return (pressed,)

player_press_sprint = ScriptFunction("player_press_sprint", player_press_sprint)


def player_press_sneak(pressed: bool):
  """Starts/stops the local player sneaking, simulating press/release of the left shift key.

  Args:
    pressed: if `True`, sneak, otherwise stop doing so

  Since: v2.1
  """
  return (pressed,)

player_press_sneak = ScriptFunction("player_press_sneak", player_press_sneak)


def player_press_pick_item(pressed: bool):
  """Starts/stops the local player picking an item, simulating press/release of the middle mouse button.

  Args:
    pressed: if `True`, pick an item, otherwise stop doing so

  Since: v2.1
  """
  return (pressed,)

player_press_pick_item = ScriptFunction("player_press_pick_item", player_press_pick_item)


def player_press_use(pressed: bool):
  """Starts/stops the local player using an item or selecting a block, simulating press/release of the right mouse button.

  Args:
    pressed: if `True`, use an item, otherwise stop doing so

  Since: v2.1
  """
  return (pressed,)

player_press_use = ScriptFunction("player_press_use", player_press_use)


def player_press_attack(pressed: bool):
  """Starts/stops the local player attacking or breaking a block, simulating press/release of the left mouse button.

  Args:
    pressed: if `True`, press attack, otherwise stop doing so

  Since: v2.1
  """
  return (pressed,)

player_press_attack = ScriptFunction("player_press_attack", player_press_attack)


def player_press_swap_hands(pressed: bool):
  """Starts/stops moving the local player swapping hands, simulating press/release of the 'f' key.

  Args:
    pressed: if `True`, swap hands, otherwise stop doing so

  Since: v2.1
  """
  return (pressed,)

player_press_swap_hands = ScriptFunction("player_press_swap_hands", player_press_swap_hands)


def player_press_drop(pressed: bool):
  """Starts/stops the local player dropping an item, simulating press/release of the 'q' key.

  Args:
    pressed: if `True`, drop an item, otherwise stop doing so

  Since: v2.1
  """
  return (pressed,)

player_press_drop = ScriptFunction("player_press_drop", player_press_drop)


def player_orientation() -> List[float]:
  """Gets the local player's orientation.

  Returns:
    [yaw: float, pitch: float] as angles in degrees

  Since: v2.1
  """
  return ()

player_orientation = ScriptFunction("player_orientation", player_orientation)


def player_set_orientation(yaw: float, pitch: float) -> bool:
  """Sets the local player's orientation.

  Args:
    yaw: degrees rotation of the local player's orientation around the y axis
    pitch: degrees rotation of the local player's orientation from the x-z plane

  Returns:
    True if successful

  Since: v2.1
  """
  return (yaw, pitch)

player_set_orientation = ScriptFunction("player_set_orientation", player_set_orientation)


@dataclass
class TargetedBlock:
  position: BlockPos
  distance: float
  side: str
  type: str

  # __getitem__ provided for backward compatibility with the list returned in prior versions.
  def __getitem__(self, i):
    if i == 0:
      return self.position
    elif i == 1:
      return self.distance
    elif i == 2:
      return self.side
    elif i == 3:
      return self.type
    else:
      raise ValueError("Expected integer from 0 to 3 but got " + repr(i))

def player_get_targeted_block(max_distance: float = 20) -> Union[TargetedBlock, None]:
  """Gets info about the nearest block, if any, in the local player's crosshairs.

  Args:
    max_distance: max distance from local player to look for blocks

  Returns:
    `TargetedBlock` for the block targeted by the player, or `None` if no block is targeted.

  Update in v4.0:
    Return value changed from `list` to `TargetedBlock`.

  Since: v3.0
  """
  return (max_distance,)

def _player_get_targeted_block_result_transform(targeted_block):
  return None if targeted_block is None else TargetedBlock(**targeted_block)

player_get_targeted_block = ScriptFunction(
    "player_get_targeted_block", player_get_targeted_block,
    _player_get_targeted_block_result_transform)


@dataclass
class EntityData:
  name: str
  type: str
  uuid: str
  id: int
  position: Vector3f
  yaw: float
  pitch: float
  velocity: Vector3f
  lerp_position: Vector3f = None
  health: float = None
  local: bool = None  # `True` if this the local player
  passengers: List[str] = None  # UUIDs of passengers as strings
  nbt: str = None


@dataclass(frozen=True)
class TabListText:
  """Minecraft text in both plain-text and structured JSON forms."""
  plain: str
  json: Any

  def lines(self) -> List[str]:
    """Returns the plain text split into lines."""
    return self.plain.splitlines()


@dataclass(frozen=True)
class TabListPlayer:
  """Snapshot of a player-list entry, including server-created fake players."""
  uuid: str
  name: str
  display_name: TabListText
  latency: int
  game_mode: str
  team: str = None
  order: int = 0
  skin_texture: str = None
  show_hat: bool = True
  score: int = None
  score_display: TabListText = None


@dataclass(frozen=True)
class TabListObjective:
  """Scoreboard objective displayed beside player-list entries."""
  name: str
  display_name: TabListText
  render_type: str


class TabListData:
  """Snapshot of the player-list overlay."""

  def __init__(self, players, header, footer, objective):
    self._players = [
        TabListPlayer(
            **dict(player, display_name=TabListText(**player["display_name"]),
                   score_display=(None if player["score_display"] is None
                                  else TabListText(**player["score_display"]))))
        for player in players]
    self._header = None if header is None else TabListText(**header)
    self._footer = None if footer is None else TabListText(**footer)
    self._objective = (
        None if objective is None else
        TabListObjective(
            **dict(objective, display_name=TabListText(**objective["display_name"]))))

  def players(self) -> List[TabListPlayer]:
    """Returns the entries rendered in the player list, in display order."""
    return self._players

  def header(self) -> Union[TabListText, None]:
    """Returns the text above the player entries, or `None`."""
    return self._header

  def footer(self) -> Union[TabListText, None]:
    """Returns the text below the player entries, or `None`."""
    return self._footer

  def objective(self) -> Union[TabListObjective, None]:
    """Returns the scoreboard objective rendered beside entries, or `None`."""
    return self._objective


def tablist() -> TabListData:
  """Gets a snapshot of the in-game player-list overlay.

  Unlike `players()`, this reads the client network entries used by the Tab key overlay. This
  includes server-created "fake players" that do not exist as entities in the world.

  Each `TabListText` value includes convenient plain text and the original structured Minecraft
  JSON text, preserving colors, styling, translations, and other component metadata.

  Example:
    ```python
    current_tablist = minescript.tablist()
    player_names = [player.display_name.plain for player in current_tablist.players()]
    header_lines = [] if current_tablist.header() is None else current_tablist.header().lines()
    footer = None if current_tablist.footer() is None else current_tablist.footer().plain
    ```

  Returns:
    `TabListData` containing the displayed entries, header, footer, and optional list scoreboard
    objective. Entries are returned in the same order and with the same 80-entry limit as the
    vanilla overlay.

  Since: v5.0
  """
  return ()

def _tablist_result_transform(result):
  return TabListData(**result)

tablist = ScriptFunction("tablist", tablist, _tablist_result_transform)


def player_get_targeted_entity(max_distance: float = 20, nbt: bool = False) -> Union[EntityData, None]:
  """Gets the entity targeted in the local player's crosshairs, if any.

  Args:
    max_distance: maximum distance to check for targeted entities
    nbt: if `True`, populate an `"nbt"` attribute for the player

  Returns:
    `EntityData` for the entity targeted by the player, or `None` if no entity is targeted.
    (Legacy-style returned dict can be restored with `options.legacy_dict_return_values = True`)

  Since: v4.0
  """
  return (max_distance, nbt)

def _player_get_targeted_entity_result_transform(entity):
  if options.legacy_dict_return_values:
    return entity
  return None if entity is None else EntityData(**entity)

player_get_targeted_entity = ScriptFunction(
    "player_get_targeted_entity", player_get_targeted_entity,
    _player_get_targeted_entity_result_transform)


def player_health() -> float:
  """Gets the local player's health.

  Since: v3.1
  """
  return ()

player_health = ScriptFunction("player_health", player_health)


def player(*, nbt: bool = False) -> EntityData:
  """Gets attributes for the local player.

  Args:
    nbt: if `True`, populate the `nbt` field for the player

  Returns:
    `EntityData` representing a snapshot of values for the local player.
    (Legacy-style returned dict can be restored with `options.legacy_dict_return_values = True`)

  Since: v4.0
  """
  return (nbt,)

def _player_result_transform(entity):
  if options.legacy_dict_return_values:
    return entity
  return EntityData(**entity)

player = ScriptFunction("player", player, _player_result_transform)
get_player = player  # Alias for scripts with `player` variables.


def players(
    *, nbt: bool = False, uuid: str = None, name: str = None,
    position: Vector3f = None, offset: Vector3f = None, min_distance: float = None,
    max_distance: float = None, sort: str = None, limit: int = None) -> List[EntityData]:
  """Gets a list of nearby players and their attributes.

  Args:
    nbt: if `True`, populate an `"nbt"` attribute for each returned player
    uuid: regular expression for matching entities' UUIDs (optional)
    name: regular expression for matching entities' names (optional)
    position: position used with `offset`, `min_distance`, or `max_distance` to define a
        volume for filtering entities; default is the local player's position (optional)
    offset: offset relative to `position` for selecting entities (optional)
    min_distance: min distance relative to `position` for selecting entities (optional)
    max_distance: max distance relative to `position` for selecting entities (optional)
    sort: one of "nearest", "furthest", "random", or "arbitrary" (optional)
    limit: maximum number of entities to return (optional)

  Returns:
    `List[EntityData]` representing a snapshot of values for the selected players.
    (Legacy returned dicts can be restored with `options.legacy_dict_return_values = True`)

  Update in v4.0:
    Added args: uuid, name, type, position, offset, min_distance, max_distance, sort, limit.
    Return `List[EntityData]` instead of `List[Dict[str, Any]]` by default.
    Added `uuid` and `id` to returned players.

  Update in v3.1:
    Added `"health"` and `"local"` attributes, and `nbt` arg to output `"nbt"`
    attribute.

  Since: v2.1
  """
  return (nbt, uuid, name, position, offset, min_distance, max_distance, sort, limit)

def _players_result_transform(ents):
  if options.legacy_dict_return_values:
    return ents
  return [EntityData(**e) for e in ents]

players = ScriptFunction("players", players, _players_result_transform)
get_players = players  # Alias for scripts with `players` variables.


def entities(
    *, nbt: bool = False, uuid: str = None, name: str = None, type: str = None,
    position: Vector3f = None, offset: Vector3f = None, min_distance: float = None,
    max_distance: float = None, sort: str = None, limit: int = None) -> List[EntityData]:
  """Gets a list of nearby entities and their attributes.

  Args:
    nbt: if `True`, populate an `"nbt"` attribute for each returned entity (optional)
    uuid: regular expression for matching entities' UUIDs (optional)
    name: regular expression for matching entities' names (optional)
    type: regular expression for matching entities' types (optional)
    position: position used with `offset`, `min_distance`, or `max_distance` to define a
        volume for filtering entities; default is the local player's position (optional)
    offset: offset relative to `position` for selecting entities (optional)
    min_distance: min distance relative to `position` for selecting entities (optional)
    max_distance: max distance relative to `position` for selecting entities (optional)
    sort: one of "nearest", "furthest", "random", or "arbitrary" (optional)
    limit: maximum number of entities to return (optional)

  Returns:
    `List[EntityData]` representing a snapshot of values for the selected entities.
    (Legacy returned dicts can be restored with `options.legacy_dict_return_values = True`)

  Update in v4.0:
    Added args: uuid, name, type, position, offset, min_distance, max_distance, sort, limit.
    Return `List[EntityData]` instead of `List[Dict[str, Any]]` by default.
    Added `uuid`, `id`, and `passengers` (only for entities with passengers) to returned entities.

  Update in v3.1:
    Added `"health"` and `"local"` attributes, and `nbt` arg to output `"nbt"`
    attribute.

  Since: v2.1
  """
  return (nbt, uuid, name, type, position, offset, min_distance, max_distance, sort, limit)

def _entities_result_transform(ents):
  """(__internal__)"""
  if options.legacy_dict_return_values:
    return ents
  return [EntityData(**e) for e in ents]

entities = ScriptFunction("entities", entities, _entities_result_transform)
get_entities = entities  # Alias for scripts with `entities` variables.


@dataclass
class VersionInfo:
  minecraft: str
  minescript: str
  mod_loader: str
  launcher: str
  os_name: str
  os_version: str
  minecraft_class_name: str
  pyjinn: str

def version_info() -> VersionInfo:
  """Gets version info for Minecraft, Minescript, mod loader, launcher, and OS.

  `minecraft_class_name` is the runtime class name of the main Minecraft class which may be
  obfuscated.

  Returns:
    `VersionInfo`

  Since: v4.0
  """
  return ()

def _version_info_result_transform(info):
  return VersionInfo(**info)

version_info = ScriptFunction("version_info", version_info, _version_info_result_transform)


@dataclass
class WorldInfo:
  game_ticks: int
  day_ticks: int
  raining: bool
  thundering: bool
  spawn: BlockPos
  hardcore: bool
  difficulty: str
  name: str
  address: str
  dimension: str

def world_info() -> WorldInfo:
  """Gets world properties.

  If the current world is a multiplayer world loaded from the server list, then
  the returned `name` and `address` attributes are the values as they appear in
  the server list; otherwise `name` is the name of the locally saved world and
  `address` is `localhost`.

  `day_ticks` are the ticks associated with the day-night cycle.

  Renamed from `world_properties()` from v3.1.

  Returns:
    `WorldInfo`

  Update in v5.0:
    Added `dimension` field to `WorldInfo`.

  Since: v4.0
  """
  return ()

def _world_info_result_transform(info):
  return WorldInfo(**info)

world_info = ScriptFunction("world_info", world_info, _world_info_result_transform)


@dataclass
class ScoreboardEntry:
  name: str
  score: int
  display_name: str

@dataclass
class ScoreboardData:
  objective_name: str
  display_name: str
  entries: List['ScoreboardEntry']

def get_scoreboard() -> ScoreboardData:
  """Gets the scoreboard data displayed on the sidebar.

  Returns:
    `ScoreboardData` with objective name, display name, and list of entries,
    or `None` if no scoreboard is displayed on the sidebar.

  Since: v5.0
  """
  return ()

def _get_scoreboard_result_transform(data):
  if data is None:
    return None
  entries = [ScoreboardEntry(**e) for e in data['entries']]
  return ScoreboardData(
      objective_name=data['objective_name'],
      display_name=data['display_name'],
      entries=entries)

get_scoreboard = ScriptFunction("get_scoreboard", get_scoreboard, _get_scoreboard_result_transform)


def getblock(x: int, y: int, z: int) -> str:
  """Gets the type of block at position (x, y, z).

  Args:
    x, y, z: position of block to get

  Returns:
    block type at (x, y, z) as a string

  Update in v5.0:
    Added alias `get_block(...)`.
  """
  return (x, y, z)

getblock = ScriptFunction("getblock", getblock)

get_block = getblock
"""Alias for `getblock(...)`.

Since: v5.0
"""



def getblocklist(positions: List[List[int]]) -> List[str]:
  """Gets the types of block at the specified [x, y, z] positions.

  Args:
    list of positions as lists of x, y, z int coordinates, e.g. [[0, 0, 0], [0, 0, 1]]

  Returns:
    block types at given positions as list of strings

  Update in v5.0:
    Added alias `get_block_list(...)`.

  Update in v4.0:
    Removed `done_callback` arg. Use `getblocklist.as_async(...)` for async execution.

  Since: v2.1
  """
  return (positions,)

getblocklist = ScriptFunction("getblocklist", getblocklist)

get_block_list = getblocklist
"""Alias for `getblocklist(...)`.

Since: v5.0
"""


class BlockRegion:
  """Accessor for blocks within an axis-aligned bounding box.

  See `get_block_region(...)` for creating a `BlockRegion`.

  Since: v5.0
  """
  
  def __init__(self, min_pos: BlockPos, max_pos: BlockPos, blocks: Tuple[str, ...]):
    """Creates a block region between `min_pos` and `max_pos`, inclusive.
    
    Args:
      min_pos: minimum position of axis-aligned bounding box
      max_pos: maximum position of axis-aligned bounding box
      blocks: tuple of block type strings covering the volume of blocks between `min_pos` and
          `max_pos`, inclusive; given Lx, Ly, Lz lengths of the bounding box in x, y, and z
          dimensions, the first value in the tuple represents the block at the min_pos;
          the first Lx values represent the min y, z edge of the volume; the first Lx * Lz
          values represent the blocks in the min y plane of the volume; the last value represents
          the block at max_pos.
    """
    self.min_pos = min_pos
    self.max_pos = max_pos
    self.x_length = max_pos[0] - min_pos[0] + 1
    self.y_length = max_pos[1] - min_pos[1] + 1
    self.z_length = max_pos[2] - min_pos[2] + 1
    self.blocks = blocks

  def get_block(self, x: int, y: int, z: int) -> str:
    """Gets the type of block at position (x, y, z)."""
    return self.blocks[self.get_index(x, y, z)]

  def get_index(self, x: int, y: int, z: int) -> int:
    """Gets the index into `blocks` sequence for position (x, y, z)."""

    x_index = x - self.min_pos[0]
    y_index = y - self.min_pos[1]
    z_index = z - self.min_pos[2]

    if not (0 <= x_index < self.x_length and
            0 <= y_index < self.y_length and
            0 <= z_index < self.z_length):
      raise IndexError(
          f"Block position {(x, y, z)} out of bounds for BlockRegion covering {self.min_pos} to {self.max_pos}")

    return x_index + z_index * self.x_length + y_index * self.x_length * self.z_length


def get_block_region(pos1: BlockPos, pos2: BlockPos, safety_limit: bool = True) -> BlockRegion:
  """Gets the types of blocks in the axis-aligned bounding box between pos1 and pos2, inclusive.

  Args:
    pos1, pos2: opposing corners of an axis-aligned bounding box (aabb)
    safety_limit: if `True`, fail if requested volume spans more than 1600 chunks

  Returns:
    `BlockRegion` covering the requested volume of blocks.

  Since: v5.0
  """
  return (pos1, pos2, safety_limit)

def _get_block_region_result_transform(block_region):
  return BlockRegion(**block_region)

get_block_region = ScriptFunction(
    "get_block_region", get_block_region, _get_block_region_result_transform)


def await_loaded_region(x1: int, z1: int, x2: int, z2: int):
  """Waits for chunks to load in the region from (x1, z1) to (x2, z2).

  Args:
    x1, z1, x2, z2: bounds of the region for awaiting loaded chunks
    timeout: if specified, timeout in seconds to wait for the region to load

  Compatibility: Python only.

  Update in v4.0:
    Removed `done_callback` arg. Call now always blocks until region is loaded.
  """
  return (x1, z1, x2, z2)

await_loaded_region = ScriptFunction("await_loaded_region", await_loaded_region)


def _register_key_listener(
    handler: Callable[[Dict[str, Any]], None], exception_handler: ExceptionHandler = None) -> int:
  """Registers a handler for receiving keyboard events.

  For a more user-friendly API, use `EventQueue` instead. (__internal__)

  Args:
    handler: callable that repeatedly accepts a dict representing key events
    exception_handler: callable for handling an `Exception` thrown from Java (optional)

  Returns:
    ID for the new handler.

  Update in v4.0:
    Added return value for identifying the newly registered handler.

  Since: v3.2
  """
  listener_id = await_script_function("register_event_listener", ("key", {}))
  send_script_function_request(
      "start_event_listener", ("key", listener_id), handler, exception_handler)
  return listener_id


def _register_mouse_listener(
    handler: Callable[[Dict[str, Any]], None], exception_handler: ExceptionHandler = None) -> int:
  """Registers a handler for receiving mouse events.

  For a more user-friendly API, use `EventQueue` instead. (__internal__)

  Args:
    handler: callable that repeatedly accepts a dict representing mouse events
    exception_handler: callable for handling an `Exception` thrown from Java (optional)

  Update in v4.0:
    Added return value for identifying the newly registered handler.

  Since: v4.0
  """
  listener_id = await_script_function("register_event_listener", ("mouse", {}))
  send_script_function_request(
      "start_event_listener", ("mouse", listener_id), handler, exception_handler)
  return listener_id


def _register_chat_message_listener(
    handler: Callable[[Dict[str, Any]], None], exception_handler: ExceptionHandler = None) -> int:
  """Registers a handler to listen for chat messages.

  Handler receives both incoming and outgoing chat messages.

  For a more user-friendly API, use `EventQueue` instead.  (__internal__)

  Args:
    handler: callable that repeatedly accepts a dict representing chat message events
    exception_handler: callable for handling an `Exception` thrown from Java (optional)

  Update in v4.0:
    Added return value for identifying the newly registered handler.

  Update in v3.2:
    Added optional arg `exception_handler`.

  Since: v2.0

  See also:
    `register_chat_message_interceptor()` for swallowing outgoing chat messages
  """
  listener_id = await_script_function("register_event_listener", ("chat", {}))
  send_script_function_request(
      "start_event_listener", ("chat", listener_id), handler, exception_handler)
  return listener_id


def _register_chat_message_interceptor(
    handler: Callable[[Dict[str, Any]], None], exception_handler: ExceptionHandler = None,
    *, prefix: str = None, pattern: str = None) -> int:
  """Registers a handler for swallowing outgoing chat messages matching a prefix or pattern.

  For a more user-friendly API, use `EventQueue` instead.  (__internal__)

  Args:
    handler: callable that repeatedly accepts chat message events
    exception_handler: callable for handling an `Exception` thrown from Java (optional)
    prefix: if specified, intercept only the messages starting with this literal prefix
    pattern: if specified, intercept only the messages matching this regular expression

  Returns:
    ID for the new handler.

  Update in v4.0:
    Support filtering of intercepted messages via `prefix` and `pattern`.
    Added return value for identifying the newly registered listener.

  Since: v2.1

  See also:
    `register_chat_message_listener()` for non-destructive listening of chat messages
  """
  kwargs = {}
  if prefix is not None:
      kwargs["prefix"] = prefix
  if pattern is not None:
      kwargs["pattern"] = pattern
  listener_id = await_script_function("register_event_listener", ("outgoing_chat_intercept", kwargs))

  send_script_function_request(
      "start_event_listener", ("outgoing_chat_intercept", listener_id), handler, exception_handler)

  return listener_id


def _register_add_entity_listener(
    handler: Callable[[Dict[str, Any]], None], exception_handler: ExceptionHandler = None) -> int:
  """Registers a handler to listen for entities being added.

  For a more user-friendly API, use `EventQueue` instead.  (__internal__)

  Args:
    handler: callable that repeatedly accepts a dict representing added entities
    exception_handler: callable for handling an `Exception` thrown from Java (optional)

  Since: v4.0
  """
  listener_id = await_script_function("register_event_listener", ("add_entity", {}))
  send_script_function_request(
      "start_event_listener", ("add_entity", listener_id), handler, exception_handler)
  return listener_id


def _register_block_update_listener(
    handler: Callable[[Dict[str, Any]], None], exception_handler: ExceptionHandler = None) -> int:
  """Registers a handler to listen for block update events.

  For a more user-friendly API, use `EventQueue` instead.  (__internal__)

  Args:
    handler: callable that repeatedly accepts a dict representing block updates
    exception_handler: callable for handling an `Exception` thrown from Java (optional)

  Since: v4.0
  """
  listener_id = await_script_function("register_event_listener", ("block_update", {}))
  send_script_function_request(
      "start_event_listener", ("block_update", listener_id), handler, exception_handler)
  return listener_id


def _register_take_item_listener(
    handler: Callable[[Dict[str, Any]], None], exception_handler: ExceptionHandler = None) -> int:
  """Registers a handler to listen for items being taken.

  For a more user-friendly API, use `EventQueue` instead.  (__internal__)

  Args:
    handler: callable that repeatedly accepts a dict representing a taken item
    exception_handler: callable for handling an `Exception` thrown from Java (optional)

  Since: v4.0
  """
  listener_id = await_script_function("register_event_listener", ("take_item", {}))
  send_script_function_request(
      "start_event_listener", ("take_item", listener_id), handler, exception_handler)
  return listener_id


def _register_damage_listener(
    handler: Callable[[Dict[str, Any]], None], exception_handler: ExceptionHandler = None) -> int:
  """Registers a handler to listen for damage events.

  For a more user-friendly API, use `EventQueue` instead.  (__internal__)

  Args:
    handler: callable that repeatedly accepts a dict representing damage events
    exception_handler: callable for handling an `Exception` thrown from Java (optional)

  Since: v4.0
  """
  listener_id = await_script_function("register_event_listener", ("damage", {}))
  send_script_function_request(
      "start_event_listener", ("damage", listener_id), handler, exception_handler)
  return listener_id


def _register_explosion_listener(
    handler: Callable[[Dict[str, Any]], None], exception_handler: ExceptionHandler = None) -> int:
  """Registers a handler to listen for explosion events.

  For a more user-friendly API, use `EventQueue` instead.  (__internal__)

  Args:
    handler: callable that repeatedly accepts a dict representing explosion events
    exception_handler: callable for handling an `Exception` thrown from Java (optional)

  Since: v4.0
  """
  listener_id = await_script_function("register_event_listener", ("explosion", {}))
  send_script_function_request(
      "start_event_listener", ("explosion", listener_id), handler, exception_handler)
  return listener_id


def _register_chunk_listener(
    handler: Callable[[Dict[str, Any]], None], exception_handler: ExceptionHandler = None) -> int:
  """Registers a handler to listen for chunk load/unload events.

  For a more user-friendly API, use `EventQueue` instead.  (__internal__)

  Args:
    handler: callable that repeatedly accepts a dict representing chunk events
    exception_handler: callable for handling an `Exception` thrown from Java (optional)

  Since: v4.0
  """
  listener_id = await_script_function("register_event_listener", ("chunk", {}))
  send_script_function_request(
      "start_event_listener", ("chunk", listener_id), handler, exception_handler)
  return listener_id


def _unregister_event_handler(listener_id: int) -> bool:
  """Unregisters an event handler, if any, for the currently running job. (__internal__)

  Args:
    listener_id: ID of an event handler returned from a `register_...()` function.

  Returns:
    `True` if `listener_id` was successfully cancelled, `False` otherwise.

  Since: v4.0
  """
  return await_script_function("unregister_event_handler", (listener_id,))


def set_default_executor(executor: minescript_runtime.FunctionExecutor):
  """Sets the default executor for script functions executed in the current script job.

  Default value is `minescript.render_loop`.

  Args:
    executor: one of `minescript.tick_loop`, `minescript.render_loop`, or `minescript.script_loop`

  Compatibility: Python only.

  Since: v4.0
  """
  minescript_runtime._default_executor = executor


@dataclass
class _EventType:
  KEY: str = "key"
  MOUSE: str = "mouse"
  CHAT: str = "chat"
  OUTGOING_CHAT_INTERCEPT: str = "outgoing_chat_intercept"
  ADD_ENTITY: str = "add_entity"
  BLOCK_UPDATE: str = "block_update"
  TAKE_ITEM: str = "take_item"
  DAMAGE: str = "damage"
  EXPLOSION: str = "explosion"
  CHUNK: str = "chunk"
  WORLD: str = "world"

EventType = _EventType()

@dataclass
class KeyEvent:
  """Key event data.

  For a list of key codes, see: https://www.glfw.org/docs/3.4/group__keys.html
  `action` is 0 for key up, 1 for key down, and 2 for key repeat.
  """
  type: str
  time: float
  key: int
  scan_code: int
  action: int
  modifiers: int
  screen: str

@dataclass
class MouseEvent:
  """Mouse event data.

  `action` is 0 for mouse up and 1 for mouse down.
  """
  type: str
  time: float
  button: int
  action: int
  modifiers: int
  x: float
  y: float
  screen: str = None

@dataclass
class ChatEvent:
  type: str
  time: float
  message: str

@dataclass
class AddEntityEvent:
  type: str
  time: float
  entity: EntityData

@dataclass
class BlockUpdateEvent:
  type: str
  time: float
  position: BlockPos
  old_state: str
  new_state: str

@dataclass
class TakeItemEvent:
  type: str
  time: float
  player_uuid: str
  item: EntityData
  amount: int

@dataclass
class DamageEvent:
  type: str
  time: float
  entity_uuid: str
  cause_uuid: str
  source: str

@dataclass
class ExplosionEvent:
  type: str
  time: float
  position: Vector3f
  blockpack_base64: str

@dataclass
class ChunkEvent:
  type: str
  time: float
  loaded: bool
  x_min: int
  z_min: int
  x_max: int
  z_max: int

@dataclass
class WorldEvent:
  type: str
  time: float
  connected: bool

def _create_add_entity_event(**kwargs):
  kwargs["entity"] = EntityData(**kwargs["entity"])
  return AddEntityEvent(**kwargs)

def _create_take_item_event(**kwargs):
  kwargs["item"] = EntityData(**kwargs["item"])
  return TakeItemEvent(**kwargs)

_EVENT_CONSTRUCTORS = {
  EventType.KEY: KeyEvent,
  EventType.MOUSE: MouseEvent,
  EventType.CHAT: ChatEvent,
  EventType.OUTGOING_CHAT_INTERCEPT: ChatEvent,
  EventType.ADD_ENTITY: _create_add_entity_event,
  EventType.BLOCK_UPDATE: BlockUpdateEvent,
  EventType.TAKE_ITEM: _create_take_item_event,
  EventType.DAMAGE: DamageEvent,
  EventType.EXPLOSION: ExplosionEvent,
  EventType.CHUNK: ChunkEvent,
  EventType.WORLD: WorldEvent,
}

class EventQueue:
  """Queue for managing events.

  Implements context management so that it can be used with a `with` expression
  to automatically unregister event listeners at the end of the block, e.g.

  ```
  with EventQueue() as event_queue:
    event_queue.register_chat_listener()
    while True:
      event = event_queue.get()
      if event.type == EventType.CHAT and "knock knock" in event.message.lower():
        echo("Who's there?")
  ```

  Compatibility: Python only. (See `add_event_listener` and `EventLoop` for Pyjinn event handling.)

  Since: v4.0
  """

  def __init__(self):
    """Creates an event registration handler."""
    self.queue = queue.Queue()
    self.event_listener_ids = []

  def register_key_listener(self):
    """Registers listener for `EventType.KEY` events as `KeyEvent`.

    Example:
    ```
      with EventQueue() as event_queue:
        event_queue.register_key_listener()
        while True:
          event = event_queue.get()
          if event.type == EventType.KEY:
            if event.action == 0:
              action = 'up'
            elif event.action == 1:
              action = 'down'
            else:
              action = 'repeat'
            echo(f"Got key {action} with code {event.key}")
    ```
    """
    self._register(EventType.KEY, _register_key_listener)

  def register_mouse_listener(self):
    """Registers listener for `EventType.MOUSE` events as `MouseEvent`.

    Example:
    ```
      with EventQueue() as event_queue:
        event_queue.register_mouse_listener()
        while True:
          event = event_queue.get()
          if event.type == EventType.MOUSE:
            echo(f"Got mouse {'up' if event.action == 0 else 'down'} of button {event.button}")
    ```
    """
    self._register(EventType.MOUSE, _register_mouse_listener)

  def register_chat_listener(self):
    """Registers listener for `EventType.CHAT` events as `ChatEvent`.

    Example:
    ```
      with EventQueue() as event_queue:
        event_queue.register_chat_listener()
        while True:
          event = event_queue.get()
          if event.type == EventType.CHAT:
            if not event.message.startswith("> "):
              echo(f"> Got chat message: {event.message}")
    ```
    """
    self._register(EventType.CHAT, _register_chat_message_listener)

  def register_outgoing_chat_interceptor(self, *, prefix: str = None, pattern: str = None):
    """Registers listener for `EventType.OUTGOING_CHAT_INTERCEPT` events as `ChatEvent`.

    Intercepts outgoing chat messages from the local player. Interception can be restricted to
    messages matching `prefix` or `pattern`. Intercepted messages can be chatted with `chat()`.

    `prefix` or `pattern` can be specified, but not both. If neither `prefix` nor
    `pattern` is specified, all outgoing chat messages are intercepted.

    Args:
      prefix: if specified, intercept only the messages starting with this literal prefix
      pattern: if specified, intercept only the messages matching this regular expression

    Example:
    ```
      with EventQueue() as event_queue:
        event_queue.register_outgoing_chat_interceptor(pattern=".*%p.*")
        while True:
          event = event_queue.get()
          if event.type == EventType.OUTGOING_CHAT_INTERCEPT:
            # Replace "%p" in outgoing chats with your current position.
            chat(event.message.replace("%p", str(player().position)))
    ```
    """
    self._register(
        EventType.OUTGOING_CHAT_INTERCEPT,
        lambda handler, exception_handler: \
            _register_chat_message_interceptor(
                handler, exception_handler, prefix=prefix, pattern=pattern))

  def register_add_entity_listener(self):
    """Registers listener for `EventType.ADD_ENTITY` events as `AddEntityEvent`.

    Example:
    ```
      with EventQueue() as event_queue:
        event_queue.register_add_entity_listener()
        while True:
          event = event_queue.get()
          if event.type == EventType.ADD_ENTITY:
            echo(f"Entity added: {event.entity.name}")
    ```
    """
    self._register(EventType.ADD_ENTITY, _register_add_entity_listener)

  def register_block_update_listener(self):
    """Registers listener for `EventType.BLOCK_UPDATE` events as `BlockUpdateEvent`.

    Example:
    ```
      with EventQueue() as event_queue:
        event_queue.register_block_update_listener()
        while True:
          event = event_queue.get()
          if event.type == EventType.BLOCK_UPDATE:
            echo(f"Block updated at {event.position} to {event.new_state}")
    ```
    """
    self._register(EventType.BLOCK_UPDATE, _register_block_update_listener)

  def register_take_item_listener(self):
    """Registers listener for `EventType.TAKE_ITEM` events as `TakeItemEvent`.

    Example:
    ```
      with EventQueue() as event_queue:
        event_queue.register_take_item_listener()
        while True:
          event = event_queue.get()
          if event.type == EventType.TAKE_ITEM:
            echo(f"Item taken: {event.item.type}")
    ```
    """
    self._register(EventType.TAKE_ITEM, _register_take_item_listener)

  def register_damage_listener(self):
    """Registers listener for `EventType.DAMAGE` events as `DamageEvent`.

    Example:
    ```
      with EventQueue() as event_queue:
        event_queue.register_damage_listener()
        while True:
          event = event_queue.get()
          if event.type == EventType.DAMAGE:
            echo(f"Damage from {event.source}")
    ```
    """
    self._register(EventType.DAMAGE, _register_damage_listener)

  def register_explosion_listener(self):
    """Registers listener for `EventType.EXPLOSION` events as `ExplosionEvent`.

    Example:
    ```
      with EventQueue() as event_queue:
        event_queue.register_explosion_listener()
        while True:
          event = event_queue.get()
          if event.type == EventType.EXPLOSION:
            echo(f"Explosion at {event.position}")
    ```
    """
    self._register(EventType.EXPLOSION, _register_explosion_listener)

  def register_chunk_listener(self):
    """Registers listener for `EventType.CHUNK` events as `ChunkEvent`.

    Example:
    ```
      with EventQueue() as event_queue:
        event_queue.register_chunk_listener()
        while True:
          event = event_queue.get()
          if event.type == EventType.CHUNK:
            x = event.x_min
            z = event.z_min
            echo(f"Chunk {'loaded' if event.loaded else 'unloaded'} at {x}, {z}")
    ```
    """
    self._register(EventType.CHUNK, _register_chunk_listener)

  def register_world_listener(self):
    """Registers listener for `EventType.WORLD` events as `WorldEvent`.

    Script jobs are automatically terminated when the user's game client disconnects from a world
    unless the script has an active "world" listener registered. All script jobs, including ones
    with "world" listeners, are terminated when the game client exits.

    Example:
    ```
      with EventQueue() as event_queue:
        event_queue.register_world_listener()
        while True:
          event = event_queue.get()
          if event.type == EventType.WORLD:
            if event.connected:
              log(f"Connected to world {world_info().name}.")
            else:
              log("Disconnected from world.")
    ```

    Since: v5.0
    """
    def register_world_listener(
        handler: Callable[[Dict[str, Any]], None], exception_handler: ExceptionHandler = None) -> int:
      listener_id = await_script_function("register_event_listener", ("world", {}))
      send_script_function_request(
          "start_event_listener", ("world", listener_id), handler, exception_handler)
      return listener_id

    self._register(EventType.WORLD, register_world_listener)

  def _register(self, event_type: str, registration_func):
    def put_typed_event(event):
      try:
        if event["type"] != event_type:
          print(
              f"Unexpected event type: expected `{event_type}`, got `{event['type']}`",
              file=sys.stderr)
        self.queue.put(event)
      except Exception as e:
        exception_message = f"Exception in event handler for `{event_type}`: {e}"
        minescript_runtime.debug_log(exception_message)
        print(exception_message, file=sys.stderr)

    listener_id = registration_func(put_typed_event, self.queue.put)
    if type(listener_id) is not int:
      error_message = f"Expected registration function to return int but got `{listener_id}`"
      minescript_runtime.debug_log(error_message)
      raise ValueError(error_message)
    self.event_listener_ids.append(listener_id)

  def unregister_all(self):
    listener_ids = self.event_listener_ids
    self.event_listener_ids = []
    for listener_id in listener_ids:
      _unregister_event_handler(listener_id)

  def get(self, block: bool = True, timeout: float = None) -> Any:
    """Gets the next event in the queue.

    Args:
      block: if `True`, block until an event fires
      timeout: timeout in seconds to wait for an event if `block` is `True`

    Returns:
      subclass-dependent event

    Raises:
      `queue.Empty` if `block` is `True` and `timeout` expires, or `block` is `False` and
      queue is empty.
    """
    value = self.queue.get(block, timeout)
    if isinstance(value, Exception):
      minescript_runtime.debug_log("Throwing exception from EventQueue.get:", value)
      raise value
    if type(value) is not dict or not "type" in value:
      error_message = f"Expected event dict with key `type` but got: {value}"
      minescript_runtime.debug_log(error_message)
      raise ValueError(error_message)
    return _EVENT_CONSTRUCTORS[value["type"]](**value)

  def __enter__(self):
    return self

  def __exit__(self, exc_type, exc_val, exc_tb):
    self.unregister_all()

  def __del__(self):
    self.unregister_all()


def KeyEventListener():
  """Deprecated listener for keyboard events. Use `EventQueue.register_key_listener` instead.

  Compatibility: Python only.

  Update in v4.0:
    Deprecated in favor of `EventQueue.register_key_listener`.

  Since: v3.2
  """
  print(
      "KeyEventListener is deprecated. Use `EventQueue.register_key_listener` instead.",
      file=sys.stderr)
  event_queue = EventQueue()
  event_queue.register_key_listener()
  return event_queue


def ChatEventListener():
  """Deprecated listener for chat message events.

  Use `EventQueue.register_chat_message_listener` instead.

  Compatibility: Python only.

  Update in v4.0:
    Deprecated in favor of `EventQueue.register_chat_message_listener`.

  Since: v3.2
  """
  print(
      "ChatEventListener is deprecated. "
      "Use `EventQueue.register_chat_listener()` instead.",
      file=sys.stderr)
  event_queue = EventQueue()
  event_queue.register_chat_listener()
  return event_queue


def screen_name() -> Union[str, None]:
  """Gets the current GUI screen name, if there is one.

  Returns:
    Name of current screen (str) or `None` if no GUI screen is being displayed.

  Since: v3.2
  """
  return ()

screen_name = ScriptFunction("screen_name", screen_name)


def show_chat_screen(show: bool, prompt: str = None) -> bool:
  """Shows or hides the chat screen.

  Args:
    show: if `True`, show the chat screen; otherwise hide it
    prompt: if show is `True`, insert `prompt` into chat input box upon showing chat screen.

  Returns:
    `True` if chat screen was successfully shown (`show=True`) or hidden (`show=False`)

  Since: v4.0
  """
  return (show, prompt)

show_chat_screen = ScriptFunction("show_chat_screen", show_chat_screen)


def append_chat_history(message: str):
  """Appends `message` to chat history, available via up and down arrows in chat.

  Since: v4.0
  """
  return (message,)

append_chat_history = ScriptFunction("append_chat_history", append_chat_history)


def chat_input() -> List[Union[str, int]]:
  """Gets state of chat input text.

  Returns:
    `[text, position]` where `text` is `str` and `position` is `int` cursor position within `text`

  Since: v4.0
  """
  return ()

chat_input = ScriptFunction("chat_input", chat_input)


def set_chat_input(text: str = None, position: int = None, color: int = None):
  """Sets state of chat input text.

  Args:
    text: if specified, replace chat input text
    position: if specified, move cursor to this position within the chat input box
    color: if specified, set input text color, formatted as 0xRRGGBB

  Since: v4.0
  """
  return (text, position, color)

set_chat_input = ScriptFunction("set_chat_input", set_chat_input)


def container_get_items() -> List[ItemStack]:
  """Gets all items in an open container (chest, furnace, etc. with slots).

  Returns:
    List of items if a container's contents are displayed; `None` otherwise.

  Since: v4.0
  """
  return ()

def _container_get_items_result_transform(items):
  if options.legacy_dict_return_values:
    return items
  return None if items is None else [ItemStack(**item) for item in items]

container_get_items = ScriptFunction(
    "container_get_items", container_get_items, _container_get_items_result_transform)


def player_look_at(x: float, y: float, z: float):
  """Rotates the camera to look at a position.

  Args:
    x: x position
    y: y position
    z: z position

  Since: v4.0
  """
  return (x, y, z)

player_look_at = ScriptFunction("player_look_at", player_look_at)


Rotation = Tuple[int, int, int, int, int, int, int, int, int]
"""Tuple of 9 `int` values representing a flattened, row-major 3x3 rotation matrix."""


class Rotations:
  """Common rotations for use with `BlockPack` and `BlockPacker` methods.

  Since: v3.0
  """

  IDENTITY: Rotation = (1, 0, 0, 0, 1, 0, 0, 0, 1)
  """Effectively no rotation."""

  X_90: Rotation = (1, 0, 0, 0, 0, 1, 0, -1, 0)
  """Rotate 90 degrees about the x axis."""

  X_180: Rotation = (1, 0, 0, 0, -1, 0, 0, 0, -1)
  """Rotate 180 degrees about the x axis."""

  X_270: Rotation = (1, 0, 0, 0, 0, -1, 0, 1, 0)
  """Rotate 270 degrees about the x axis."""

  Y_90: Rotation = (0, 0, 1, 0, 1, 0, -1, 0, 0)
  """Rotate 90 degrees about the y axis."""

  Y_180: Rotation = (-1, 0, 0, 0, 1, 0, 0, 0, -1)
  """Rotate 180 degrees about the y axis."""

  Y_270: Rotation = (0, 0, -1, 0, 1, 0, 1, 0, 0)
  """Rotate 270 degrees about the y axis."""

  Z_90: Rotation = (0, 1, 0, -1, 0, 0, 0, 0, 1)
  """Rotate 90 degrees about the z axis."""

  Z_180: Rotation = (-1, 0, 0, 0, -1, 0, 0, 0, 1)
  """Rotate 180 degrees about the z axis."""

  Z_270: Rotation = (0, -1, 0, 1, 0, 0, 0, 0, 1)
  """Rotate 270 degrees about the z axis."""

  INVERT_X: Rotation = (-1, 0, 0, 0, 1, 0, 0, 0, 1)
  """Invert the x coordinate (multiply by -1)."""

  INVERT_Y: Rotation = (1, 0, 0, 0, -1, 0, 0, 0, 1)
  """Invert the y coordinate (multiply by -1)."""

  INVERT_Z: Rotation = (1, 0, 0, 0, 1, 0, 0, 0, -1)
  """Invert the z coordinate (multiply by -1)."""


def combine_rotations(rot1: Rotation, rot2: Rotation, /) -> Rotation:
  """Combines two rotation matrices into a single rotation matrix.

  Since: v3.0
  """
  return (
      rot1[0] * rot2[0] + rot1[1] * rot2[3] + rot1[2] * rot2[6],
      rot1[0] * rot2[1] + rot1[1] * rot2[4] + rot1[2] * rot2[7],
      rot1[0] * rot2[2] + rot1[1] * rot2[5] + rot1[2] * rot2[8],
      rot1[3] * rot2[0] + rot1[4] * rot2[3] + rot1[5] * rot2[6],
      rot1[3] * rot2[1] + rot1[4] * rot2[4] + rot1[5] * rot2[7],
      rot1[3] * rot2[2] + rot1[4] * rot2[5] + rot1[5] * rot2[8],
      rot1[6] * rot2[0] + rot1[7] * rot2[3] + rot1[8] * rot2[6],
      rot1[6] * rot2[1] + rot1[7] * rot2[4] + rot1[8] * rot2[7],
      rot1[6] * rot2[2] + rot1[7] * rot2[5] + rot1[8] * rot2[8])


def _blockpack_read_world(
    pos1: BlockPos, pos2: BlockPos,
    rotation: Rotation = None, offset: BlockPos = None,
    comments: Dict[str, str] = {}, safety_limit: bool = True) -> int:
  """Creates a blockpack from blocks in the world within a rectangular volume.

  For a more user-friendly API, use the `BlockPack` class instead. (__internal__)

  Args:
    pos1, pos2: opposing corners of a rectangular volume from which to read world blocks
    rotation: rotation matrix to apply to block coordinates read from world
    offset: offset to apply to block coordiantes (applied after rotation)
    comments: key, value pairs to include in the new blockpack
    safety_limit: if `True`, fail if requested volume spans more than 1600 chunks

  Returns:
    an int id associated with a new blockpack upon success, `None` otherwise

  Since: v3.0
  """
  return (pos1, pos2, rotation, offset, comments, safety_limit)

_blockpack_read_world = ScriptFunction("blockpack_read_world", _blockpack_read_world)


def _blockpack_read_file(filename: str) -> int:
  """Reads a blockpack from a file.

  For a more user-friendly API, use the `BlockPack` class instead. (__internal__)

  Args:
    filename: name of file to read; relative to Minecraft dir unless it's an absolute path
        (".zip" is automatically appended to filename if it does not end with that extension)

  Returns:
    an int id associated with a blockpack upon success

  Since: v3.0
  """
  return (filename,)

_blockpack_read_file = ScriptFunction("blockpack_read_file", _blockpack_read_file)


def _blockpack_import_data(base64_data: str) -> int:
  """Creates a blockpack from base64-encoded serialized blockpack data.

  For a more user-friendly API, use the `BlockPack` class instead. (__internal__)

  Args:
    base64_data: base64-encoded string containing serialization of blockpack data.

  Returns:
    an int id associated with a blockpack upon success, `None` otherwise

  Since: v3.0
  """
  return (base64_data,)

_blockpack_import_data = ScriptFunction("blockpack_import_data", _blockpack_import_data)


def _blockpack_block_bounds(blockpack_id: int) -> (BlockPos, BlockPos):
  """Returns bounding coordinates of blocks in the blockpack associated with blockpack_id.

  For a more user-friendly API, use the `BlockPack` class instead. (__internal__)

  Since: v3.0
  """
  return (blockpack_id,)

_blockpack_block_bounds = ScriptFunction("blockpack_block_bounds", _blockpack_block_bounds)


def _blockpack_comments(blockpack_id: int) -> Dict[str, str]:
  """Returns comments stored in the blockpack associated with blockpack_id.

  For a more user-friendly API, use the `BlockPack` class instead. (__internal__)

  Since: v3.0
  """
  return (blockpack_id,)

_blockpack_comments = ScriptFunction("blockpack_comments", _blockpack_comments)


def _blockpack_write_world(
    blockpack_id: int, rotation: Rotation = None, offset: BlockPos = None) -> bool:
  """Writes blocks from a blockpack into the current world. Requires setblock and fill commands.

  For a more user-friendly API, use the `BlockPack` class instead. (__internal__)

  Args:
    blockpack_id: id of a currently loaded blockpack
    rotation: rotation matrix to apply to block coordinates before writing to world
    offset: offset to apply to block coordiantes (applied after rotation)

  Returns:
    `True` upon success

  Since: v3.0
  """
  return (blockpack_id, rotation, offset)

_blockpack_write_world = ScriptFunction("blockpack_write_world", _blockpack_write_world)


def _blockpack_write_file(blockpack_id: int, filename: str) -> bool:
  """Writes a blockpack to a file.

  For a more user-friendly API, use the `BlockPack` class instead. (__internal__)

  Args:
    blockpack_id: id of a currently loaded blockpack
    filename: name of file to write; relative to Minecraft dir unless it's an absolute path
        (".zip" is automatically appended to filename if it does not end with that extension)

  Returns:
    `True` upon success

  Since: v3.0
  """
  return (blockpack_id, filename)

_blockpack_write_file = ScriptFunction("blockpack_write_file", _blockpack_write_file)


def _blockpack_export_data(blockpack_id: int) -> str:
  """Serializes a blockpack into a base64-encoded string.

  For a more user-friendly API, use the `BlockPack` class instead. (__internal__)

  Args:
    blockpack_id: id of a currently loaded blockpack

  Returns:
    a base64-encoded string containing a serialized blockpack

  Since: v3.0
  """
  return (blockpack_id,)

_blockpack_export_data = ScriptFunction("blockpack_export_data", _blockpack_export_data)


def _blockpack_delete(blockpack_id: int) -> bool:
  """Frees a currently loaded blockpack to be garbage collected.

  For a more user-friendly API, use the `BlockPack` class instead. (__internal__)

  Args:
    blockpack_id: id of a currently loaded blockpack

  Returns:
    `True` upon success

  Since: v3.0
  """
  return (blockpack_id,)

_blockpack_delete = ScriptFunction("blockpack_delete", _blockpack_delete)


def _blockpacker_create() -> int:
  """Creates a new, empty blockpacker.

  For a more user-friendly API, use the `BlockPacker` class instead. (__internal__)

  Returns:
    an int id associated with a new blockpacker

  Since: v3.0
  """
  return ()

_blockpacker_create = ScriptFunction("blockpacker_create", _blockpacker_create)


def _blockpacker_add_blocks(
    blockpacker_id: int, offset: BlockPos,
    base64_setblocks: str, base64_fills: str, blocks: List[str]) -> bool:
  """Adds blocks from setblocks and fills arrays to a currently loaded blockpacker.

  For a more user-friendly API, use the `BlockPacker` class instead. (__internal__)

  Args:
    blockpacker_id: id of a currently loaded blockpacker
    offset: offset from 16-bit positions in `base64_setblocks` and `base64_fills`
    base64_setblocks: base64-encoded array of 16-bit signed ints where every 4 values are:
      x, y, z relative to `offset` and index into `blocks` list
    base64_fills: base64-encoded array of 16-bit signed ints where every 7 values are:
      x1, y1, z1, x2, y2, z2 relative to `offset` and index into `blocks` list
    blocks: types of blocks referenced from `base64_setblocks` and `base64_fills` arrays

  Returns:
    `True` upon success

  Since: v3.1
  """
  return (blockpacker_id, offset, base64_setblocks, base64_fills, blocks)

_blockpacker_add_blocks = ScriptFunction("blockpacker_add_blocks", _blockpacker_add_blocks)


def _blockpacker_add_blockpack(
    blockpacker_id: int, blockpack_id: int,
    rotation: Rotation = None, offset: BlockPos = None) -> bool:
  """Adds the blocks within a currently loaded blockpack into a blockpacker.

  For a more user-friendly API, use the `BlockPacker` class instead. (__internal__)

  Args:
    blockpacker_id: id of a blockpacker to receive blocks
    blockpack_id: id of a blockpack from which to copy blocks
    rotation: rotation matrix to apply to block coordinates before adding to blockpacker
    offset: offset to apply to block coordiantes (applied after rotation)

  Returns:
    `True` upon success

  Since: v3.0
  """
  return (blockpacker_id, blockpack_id, rotation, offset)

_blockpacker_add_blockpack = ScriptFunction("blockpacker_add_blockpack", _blockpacker_add_blockpack)


def _blockpacker_pack(blockpacker_id: int, comments: Dict[str, str]) -> int:
  """Packs blocks within a blockpacker into a new blockpack.

  For a more user-friendly API, use the `BlockPacker` class instead. (__internal__)

  Args:
    blockpacker_id: id of a currently loaded blockpacker
    comments: key, value pairs to include in the new blockpack

  Returns:
    int id for a new blockpack containing a snapshot of blocks from the blockpacker

  Since: v3.0
  """
  return (blockpacker_id, comments)

_blockpacker_pack = ScriptFunction("blockpacker_pack", _blockpacker_pack)


def _blockpacker_delete(blockpacker_id: int) -> bool:
  """Frees a currently loaded blockpacker to be garbage collected.

  For a more user-friendly API, use the `BlockPacker` class instead. (__internal__)

  Args:
    blockpacker_id: id of a currently loaded blockpacker

  Returns:
    `True` upon success

  Since: v3.0
  """
  return (blockpacker_id,)

_blockpacker_delete = ScriptFunction("blockpacker_delete", _blockpacker_delete)


class BlockPack:
  """BlockPack is an immutable and serializable collection of blocks.

  A blockpack can be read from or written to worlds, files, and serialized
  bytes. Although blockpacks are immutable and preserve position and
  orientation of blocks, they can be rotated and offset when read from or
  written to worlds.

  For a mutable collection of blocks, see `BlockPacker`.

  Since: v3.0
  """

  def __init__(self, java_generated_id: int):
    """Do not call the constructor directly. Use factory classmethods instead.

    (__internal__)
    """
    self._id = java_generated_id

  @classmethod
  def read_world(
      cls,
      pos1: BlockPos, pos2: BlockPos, *,
      rotation: Rotation = None, offset: BlockPos = None,
      comments: Dict[str, str] = {}, safety_limit: bool = True) -> 'BlockPack':
    """Creates a blockpack from blocks in the world within a rectangular volume.

    Args:
      pos1, pos2: opposing corners of a rectangular volume from which to read world blocks
      rotation: rotation matrix to apply to block coordinates read from world
      offset: offset to apply to block coordiantes (applied after rotation)
      comments: key, value pairs to include in the new blockpack
      safety_limit: if `True`, fail if requested volume spans more than 1600 chunks

    Returns:
      a new BlockPack containing blocks read from the world
    """
    blockpack_id = _blockpack_read_world(pos1, pos2, rotation, offset, comments, safety_limit)
    return BlockPack(blockpack_id)

  @classmethod
  def read_file(cls, filename: str, *, relative_to_cwd=False) -> 'BlockPack':
    """Reads a blockpack from a file.

    Args:
      filename: name of file relative to minescript/blockpacks dir unless it's an absolute path
        (".zip" is automatically appended to filename if it does not end with that extension)
      relative_to_cwd: if `True`, relative filename is taken to be relative to Minecraft dir

    Returns:
      a new BlockPack containing blocks read from the file
    """
    if not os.path.isabs(filename) and not relative_to_cwd:
      filename = os.path.join("minescript", "blockpacks", filename)
    return BlockPack(_blockpack_read_file(filename))

  @classmethod
  def import_data(cls, base64_data: str) -> 'BlockPack':
    """Creates a blockpack from base64-encoded serialized blockpack data.

    Args:
      base64_data: base64-encoded string containing serialization of blockpack data.

    Returns:
      a new BlockPack containing blocks read from the base64-encoded data
    """
    return BlockPack(_blockpack_import_data(base64_data))

  def block_bounds(self) -> (BlockPos, BlockPos):
    """Returns min and max bounding coordinates of blocks in this BlockPack."""
    return _blockpack_block_bounds(self._id)

  def comments(self) -> Dict[str, str]:
    """Returns comments stored in this BlockPack."""
    return _blockpack_comments(self._id)

  def write_world(self, *, rotation: Rotation = None, offset: BlockPos = None):
    """Writes blocks from this BlockPack into the current world. Requires setblock, fill commands.

    Args:
      rotation: rotation matrix to apply to block coordinates before writing to world
      offset: offset to apply to block coordiantes (applied after rotation)
    """
    _blockpack_write_world(self._id, rotation, offset)

  def write_file(self, filename: str, *, relative_to_cwd=False):
    """Writes this BlockPack to a file.

    Args:
      filename: name of file relative to minescript/blockpacks dir unless it's an absolute path
        (".zip" is automatically appended to filename if it does not end with that extension)
      relative_to_cwd: if `True`, relative filename is taken to be relative to Minecraft dir
    """
    if not os.path.isabs(filename) and not relative_to_cwd:
      filename = os.path.join("minescript", "blockpacks", filename)
    _blockpack_write_file(self._id, filename)

  def export_data(self) -> str:
    """Serializes this BlockPack into a base64-encoded string.

    Returns:
      a base64-encoded string containing this blockpack's data
   
    """
    return _blockpack_export_data(self._id)
  
  def visit_blocks(
    setblock: Callable[[int, int, int, str], None],
    fill: Callable[[int, int, int, int, int, int, str], None]) -> None:
    """Invokes the given callbacks to visit all the blocks in this BlockPack.

    Args:
      setblock: for each block that's not adjacent to any blocks of the same type, invoke this as
          setblock(x, y, z, block)
      fill: for each axis-aligned bounding box (aabb) of blocks of the same type greater than 1x1x1
          between opposing corners (x1, y1, z1) and (x2, y2, z2), invoke this as
          fill(x1, y1, z1, x2, y2, z2, block)
    
    Compatibility: Pyjinn only.
    """
    raise NotImplementedError("visit_blocks is implemented in Java for Pyjinn scripts")

  def __del__(self):
    """Frees this BlockPack to be garbage collected."""
    _blockpack_delete(self._id)


class BlockPackerException(Exception):
  """Exception thrown from failed `BlockPack` operations."""
  pass


def _pos_subtract(pos1: BlockPos, pos2: BlockPos) -> BlockPos:
  """Returns pos1 minus pos2."""
  return (pos1[0] - pos2[0], pos1[1] - pos2[1], pos1[2] - pos2[2])


_SETBLOCKS_ARRAY_THRESHOLD = 4000
_FILLS_ARRAY_THRESHOLD = 7000
_BLOCKS_DICT_THRESHOLD = 1000

class BlockPacker:
  """BlockPacker is a mutable collection of blocks.

  Blocks can be added to a blockpacker by calling `setblock(...)`, `fill(...)`,
  and/or `add_blockpack(...)`.  To serialize blocks or write them to a world, a
  blockpacker can be "packed" by calling pack() to create a compact snapshot of
  the blocks contained in the blockpacker in the form of a new BlockPack. A
  blockpacker continues to store the same blocks it had before being packed,
  and more blocks can be added thereafter.

  For a collection of blocks that is immutable and serializable, see `BlockPack`.

  Since: v3.0
  """

  def __init__(self):
    """Creates a new, empty blockpacker."""

    self._id = _blockpacker_create()
    self.offset = None # offset for 16-bit positions recorded in setblocks and fills
    self.setblocks = array("h")
    self.fills = array("h")
    self.blocks: Dict[str, int] = dict()

  def _get_block_id(self, block_type: str) -> int:
    return self.blocks.setdefault(block_type, len(self.blocks))

  def setblock(self, pos: BlockPos, block_type: str):
    """Sets a block within this BlockPacker.

    Args:
      pos: position of a block to set
      block_type: block descriptor to set

    Raises:
      `BlockPackerException` if blockpacker operation fails
    """
    if self.offset is None:
      self.offset = pos

    relative_pos = _pos_subtract(pos, self.offset)
    if max(relative_pos) > 32767 or min(relative_pos) < -32768:
      raise BlockPackerException(
          f"Blocks within a Python-generated BlockPacker cannot span more than 32,767 blocks: "
          f"{self.offset} -> {pos}")

    self.setblocks.extend(relative_pos)
    self.setblocks.append(self._get_block_id(block_type))

    if (len(self.setblocks) > _SETBLOCKS_ARRAY_THRESHOLD or
        len(self.blocks) > _BLOCKS_DICT_THRESHOLD):
      self._flush_blocks()

  def fill(self, pos1: BlockPos, pos2: BlockPos, block_type: str):
    """Fills blocks within this BlockPacker.

    Args:
      pos1, pos2: coordinates of opposing corners of a rectangular volume to fill
      block_type: block descriptor to fill

    Raises:
      `BlockPackerException` if blockpacker operation fails
    """
    if self.offset is None:
      self.offset = pos1

    relative_pos1 = _pos_subtract(pos1, self.offset)
    if max(relative_pos1) > 32767 or min(relative_pos1) < -32768:
      raise BlockPackerException(
          f"Blocks within a Python-generated BlockPacker cannot span more than 32,767 blocks: "
          f"{self.offset} -> {pos1}")

    relative_pos2 = _pos_subtract(pos2, self.offset)
    if max(relative_pos2) > 32767 or min(relative_pos2) < -32768:
      raise BlockPackerException(
          f"Blocks within a Python-generated BlockPacker cannot span more than 32,767 blocks: "
          f"{self.offset} -> {pos2}")

    self.fills.extend(relative_pos1)
    self.fills.extend(relative_pos2)
    self.fills.append(self._get_block_id(block_type))

    if (len(self.fills) > _FILLS_ARRAY_THRESHOLD or
        len(self.blocks) > _BLOCKS_DICT_THRESHOLD):
      self._flush_blocks()

  def _flush_blocks(self):
    if self.offset is None:
      return

    if sys.byteorder != "big":
      # Swap to network (big-endian) byte order.
      self.setblocks.byteswap()
      self.fills.byteswap()

    _blockpacker_add_blocks(
        self._id, self.offset,
        base64.b64encode(self.setblocks.tobytes()).decode("utf-8"),
        base64.b64encode(self.fills.tobytes()).decode("utf-8"),
        list(self.blocks.keys()))

    self.offset = None
    self.setblocks = array("h")
    self.fills = array("h")
    self.blocks = dict()

  def add_blockpack(
      self, blockpack: BlockPack, *, rotation: Rotation = None, offset: BlockPos = None):
    """Adds the blocks within a BlockPack into this BlockPacker.

    Args:
      blockpack: BlockPack from which to copy blocks
      rotation: rotation matrix to apply to block coordinates before adding to blockpacker
      offset: offset to apply to block coordiantes (applied after rotation)
    """
    _blockpacker_add_blockpack(self._id, blockpack._id, rotation, offset)

  def pack(self, *, comments: Dict[str, str] = {}) -> BlockPack:
    """Packs blocks within this BlockPacker into a new BlockPack.

    Args:
      comments: key, value pairs to include in the new BlockPack

    Returns:
      a new BlockPack containing a snapshot of blocks from this BlockPacker
    """
    self._flush_blocks()
    return BlockPack(_blockpacker_pack(self._id, comments))

  def __del__(self):
    """Frees this BlockPacker to be garbage collected."""
    _blockpacker_delete(self._id)

JavaHandle = int
java_null = 0

def java_class(name: str) -> JavaHandle:
  """Looks up Java class by fully qualified name. Returns handle to the Java class object.

  Example: `java_class("net.minescript.common.Minescript")`

  If running Minecraft with unobfuscated Java symbols:
  `java_class("net.minecraft.client.Minecraft")`

  If running Minecraft with obfuscated symbols, `name` must be the fully qualified and obfuscated
  class name.

  Compatibility: Python only.

  Since: v4.0
  """
  return (name,)

java_class = ScriptFunction("java_class", java_class)

def java_string(s: str) -> JavaHandle:
  """Returns handle to a Java String.

  Compatibility: Python only.

  Since: v4.0
  """
  return (s,)

java_string = ScriptFunction("java_string", java_string)

def java_double(d: float) -> JavaHandle:
  """Returns handle to a Java Double.

  Compatibility: Python only.

  Since: v4.0
  """
  return (d,)

java_double = ScriptFunction("java_double", java_double)

def java_float(f: float) -> JavaHandle:
  """Returns handle to a Java Float.

  Compatibility: Python only.

  Since: v4.0
  """
  return (f,)

java_float = ScriptFunction("java_float", java_float)

def java_long(l: int) -> JavaHandle:
  """Returns handle to a Java Long.

  Compatibility: Python only.

  Since: v4.0
  """
  return (l,)

java_long = ScriptFunction("java_long", java_long)

def java_int(i: int) -> JavaHandle:
  """Returns handle to a Java Integer

  Compatibility: Python only.

  Since: v4.0
  """
  return (i,)

java_int = ScriptFunction("java_int", java_int)

def java_bool(b: bool) -> JavaHandle:
  """Returns handle to a Java Boolean.

  Compatibility: Python only.

  Since: v4.0
  """
  return (b,)

java_bool = ScriptFunction("java_bool", java_bool)

def java_ctor(clazz: JavaHandle):
  """Returns handle to a constructor set for the given class handle.

  Args:
    clazz: Java class handle returned from `java_class`

  Compatibility: Python only.

  Since: v4.0
  """
  return (clazz,)

java_ctor = ScriptFunction("java_ctor", java_ctor)

def java_new_instance(ctor: JavaHandle, *args: List[JavaHandle]) -> JavaHandle:
  """Creates new Java instance.

  Args:
    ctor: constructor set returned from `java_ctor`
    args: handles to Java objects to pass as constructor params

  Returns:
    handle to newly created Java object.

  Compatibility: Python only.

  Since: v4.0
  """
  return (ctor, *args)

java_new_instance = ScriptFunction("java_new_instance", java_new_instance)

def java_member(clazz: JavaHandle, name: str, of_instance: bool = False) -> JavaHandle:
  """Gets Java member(s) matching `name`.

  Args:
    clazz: Java class handle returned from `java_class` (or Java object instance handle when
      `of_instance=True`) to look up member within
    name: name of member to look up within `clazz`
    of_instance: if `True`, inspect `clazz.getClass()` instead of treating `clazz` as a `Class<?>`

  Returns:
    Java member object for use with `java_access_field` or `java_call_method`.

  Compatibility: Python only.

  Since: v4.0
  """
  return (clazz, name, True) if of_instance else (clazz, name)

java_member = ScriptFunction("java_member", java_member)

def java_access_field(target: JavaHandle, field: JavaHandle) -> Union[JavaHandle, None]:
  """Accesses a field on a target Java object.

  Args:
    target: Java object handle from which to access a field
    field: handle returned from `java_member`

  Returns:
    Handle to Java object returned from field access, or `None` if `null`.

  Compatibility: Python only.

  Since: v4.0
  """
  return (target, field)

java_access_field = ScriptFunction("java_access_field", java_access_field)

def java_call_method(target: JavaHandle, method: JavaHandle, *args: List[JavaHandle]) -> Union[JavaHandle, None]:
  """Invokes a method on a target Java object.

  Args:
    target: Java object handle on which to call a method
    method: handle returned from `java_member`
    args: handles to Java objects to pass as method params

  Returns:
    handle to Java object returned from method call, or `None` if `null`.

  Compatibility: Python only.

  Since: v4.0
  """
  return (target, method, *args)

java_call_method = ScriptFunction("java_call_method", java_call_method)

def pyj_call_method(
    target: JavaHandle, script: JavaHandle, method_name: str, *args: JavaHandle):
  """Invokes a dynamic method on a Pyjinn `Script.PyjObject` handle.

  Args:
    target: Java object handle referencing a `Script.PyjObject`
    script: Java object handle referencing the owning `Script` (or `0` for `null`)
    method_name: name of the Pyjinn method to invoke
    args: handles to Java objects to pass as method params

  Returns:
    A 1-element list `[result_handle]` if the method was defined on `target` (where
    `result_handle` is `0` for Java `null`), or `None` if no matching dynamic Pyjinn method was
    found on `target`.

  Compatibility: Python only.

  Since: v5.1
  """
  return (target, script, method_name, *args)

pyj_call_method = ScriptFunction("pyj_call_method", pyj_call_method)

def pyj_script_get(script: JavaHandle, name: str) -> JavaHandle:
  """Gets a global variable from a Pyjinn `Script` handle.

  Compatibility: Python only.

  Since: v5.1
  """
  return (script, name)

pyj_script_get = ScriptFunction("pyj_script_get", pyj_script_get)

def pyj_script_set(script: JavaHandle, name: str, value: JavaHandle):
  """Sets a global variable on a Pyjinn `Script` handle.

  Compatibility: Python only.

  Since: v5.1
  """
  return (script, name, value)

pyj_script_set = ScriptFunction("pyj_script_set", pyj_script_set)

def pyj_script_exit(script: JavaHandle, exit_code: int = None):
  """Exits a Pyjinn `Script` handle.

  Compatibility: Python only.

  Since: v5.1
  """
  return (script,) if exit_code is None else (script, exit_code)

pyj_script_exit = ScriptFunction("pyj_script_exit", pyj_script_exit)

def pyj_getattr(target: JavaHandle, name: str):
  """Looks up a dynamic attribute in a `Script.PyjObject`'s `__dict__`.

  Returns a 1-element list `[result_handle]` if present (where `0` represents `null`), or `None`
  if not present.

  Compatibility: Python only.

  Since: v5.1
  """
  return (target, name)

pyj_getattr = ScriptFunction("pyj_getattr", pyj_getattr)

def pyj_call(
    callable: JavaHandle,
    script: JavaHandle,
    args: List[JavaHandle],
    kwargs: Dict[str, JavaHandle] = None) -> JavaHandle:
  """Invokes a Pyjinn `Script.Function` handle with positional and optional keyword arg handles.

  Compatibility: Python only.

  Since: v5.1
  """
  return (callable, script, args) if kwargs is None else (callable, script, args, kwargs)

pyj_call = ScriptFunction("pyj_call", pyj_call)

def pyj_len(target: JavaHandle) -> int:
  """Returns `__len__()` for a Pyjinn `Script.Lengthable` handle.

  Compatibility: Python only.

  Since: v5.1
  """
  return (target,)

pyj_len = ScriptFunction("pyj_len", pyj_len)

def pyj_getitem(target: JavaHandle, key: JavaHandle) -> JavaHandle:
  """Returns `__getitem__(key)` handle for a Pyjinn `Script.ItemGetter` handle.

  Compatibility: Python only.

  Since: v5.1
  """
  return (target, key)

pyj_getitem = ScriptFunction("pyj_getitem", pyj_getitem)

def pyj_contains(target: JavaHandle, element: JavaHandle) -> bool:
  """Returns `__contains__(element)` for a Pyjinn `Script.ItemContainer` handle.

  Compatibility: Python only.

  Since: v5.1
  """
  return (target, element)

pyj_contains = ScriptFunction("pyj_contains", pyj_contains)

def pyj_tuple(*elements: JavaHandle) -> JavaHandle:
  """Constructs a Pyjinn `Script.PyjTuple` handle from Java object handles.

  Compatibility: Python only.

  Since: v5.1
  """
  return elements

pyj_tuple = ScriptFunction("pyj_tuple", pyj_tuple)

def pyj_list(*elements: JavaHandle) -> JavaHandle:
  """Constructs a Pyjinn `Script.PyjList` handle from Java object handles.

  Compatibility: Python only.

  Since: v5.1
  """
  return elements

pyj_list = ScriptFunction("pyj_list", pyj_list)

def java_call_script_function(
    func_name: Union[str, JavaHandle], *args: List[JavaHandle]) -> JavaHandle:
  """Calls the requested script function with Java params.

  Args:
    func_name: name of the script function, as a Python str or a handle to a Java String
    args: handles to Java objects to pass as args to the script function

  Returns:
    handle to Java object (`Optional<JsonElement>`) returned from the script function.

  Compatibility: Python only.

  Since: v4.0
  """
  return (func_name, *args)

java_call_script_function = ScriptFunction("java_call_script_function", java_call_script_function)

def java_array_length(array: JavaHandle) -> int:
  """Returns length of Java array as Python integer.

  Compatibility: Python only.

  Since: v4.0
  """
  return (array,)

java_array_length = ScriptFunction("java_array_length", java_array_length)

def java_array_index(array: JavaHandle, i: int) -> Union[JavaHandle, None]:
  """Gets indexed element of Java array handle.

  Args:
    array: handle to Java array object
    i: index into array

  Returns:
    handle to object at `array[i]` in Java, or `None` if `null`.

  Compatibility: Python only.

  Since: v4.0
  """
  return (array, i)

java_array_index = ScriptFunction("java_array_index", java_array_index)

def java_new_array(element_type: JavaHandle, *elements: List[JavaHandle]) -> JavaHandle:
  """Creates a new Java array of the given element type with the given elements.

  Args:
    element_type: handle to Java class (Class<?>) to use for the new array's type, or `0` for
      `java.lang.Object`
    elements: handles to Java objects to populate the new array

  Returns:
    handle to new Java array.

  Compatibility: Python only.

  Since: v5.0
  """
  return (element_type, *elements)

java_new_array = ScriptFunction("java_new_array", java_new_array)

def java_to_string(target: JavaHandle) -> str:
  """Returns Python string from calling `target.toString()` in Java.
  
  Compatibility: Python only.

  Since: v4.0
  """
  return (target,)

java_to_string = ScriptFunction("java_to_string", java_to_string)

def java_unbox(target: JavaHandle, release: bool = False):
  """Unboxes a Java handle if it references null, Boolean, Integer, Float, Double, or String.

  Returns a 2-element list `[type_tag, value]` where `type_tag` is one of `"null"`, `"bool"`,
  `"int"`, `"float"`, `"double"`, or `"str"`, or `None` if `target` references any other Java
  object. Never invokes `toString()` or other methods on non-primitive objects.

  Args:
    target: Java object handle to inspect
    release: if `True` and `target` is unboxed (and non-zero), release `target` atomically

  Compatibility: Python only.

  Since: v5.1
  """
  return (target, release)

java_unbox = ScriptFunction("java_unbox", java_unbox)

def java_type_info(target: JavaHandle, as_class: bool = False) -> Dict[str, Any]:
  """Returns type metadata for a Java object (or `Class<?>` when `as_class=True`).

  Compatibility: Python only.

  Since: v5.1
  """
  return (target, True) if as_class else (target,)

java_type_info = ScriptFunction("java_type_info", java_type_info)

def java_assign(dest: JavaHandle, source: JavaHandle):
  """Reassigns `dest` to reference the object referenced by `source`.

  Upon success, both `dest` and `source` reference the same Java object that was initially
  referenced by `source`.

  Compatibility: Python only.

  Since: v4.0
  """
  return (dest, source)

java_assign = ScriptFunction("java_assign", java_assign)

def java_field_names(clazz: JavaHandle, of_instance: bool = False) -> List[str]:
  """Returns a list of fields names for the class referenced by handle `clazz`.

  If `of_instance` is `True`, inspects `clazz.getClass()` instead of treating `clazz` as a
  `Class<?>`. If mappings are installed, official field names are returned.

  Compatibility: Python only.

  Since: v5.0
  """
  return (clazz, True) if of_instance else (clazz,)

java_field_names = ScriptFunction("java_field_names", java_field_names)

def java_method_names(clazz: JavaHandle) -> List[str]:
  """Returns a list of methods names for the class referenced by handle `clazz`.

  If mappings are installed, official method names are returned.

  Compatibility: Python only.

  Since: v5.0
  """
  return (clazz,)

java_method_names = ScriptFunction("java_method_names", java_method_names)

def java_release(*targets: List[JavaHandle]):
  """Releases Java reference(s) referred to by `targets`.

  Compatibility: Python only.

  Since: v4.0
  """
  return targets

java_release = ScriptFunction("java_release", java_release)


# The definitions below are provided for IDEs and are not used in Python scripts.
if "Pyjinn" in sys.version:
  def JavaClass(class_name: str) -> JavaHandle:
    """Pyjinn built-in that returns a Java class given its fully qualified name.

    Compatibility: Pyjinn only. (Supported in Python via java.py.)
    """
    raise NotImplementedError("JavaClass is implemented in Java for Pyjinn scripts")

  def JavaArray(pyjinn_tuple, element_type: JavaHandle = None) -> JavaHandle:
    """Pyjinn built-in that returns a Java array given a Pyjinn tuple and optional element type.

    Compatibility: Pyjinn only.
    """
    raise NotImplementedError("JavaArray is implemented in Java for Pyjinn scripts")

  def JavaFloat(number) -> JavaHandle:
    """Pyjinn built-in that invokes the java.lang.Float constructor.

    Compatibility: Pyjinn only.
    """
    raise NotImplementedError("JavaFloat is implemented in Java for Pyjinn scripts")

  def JavaInt(number) -> JavaHandle:
    """Pyjinn built-in that invokes the java.lang.Integer constructor.

    Compatibility: Pyjinn only.
    """
    raise NotImplementedError("JavaInt is implemented in Java for Pyjinn scripts")

  def JavaList(pyjinn_list) -> JavaHandle:
    """Pyjinn built-in that returns the Java List representing the given Pyjinn list.

    Compatibility: Pyjinn only.
    """
    raise NotImplementedError("JavaList is implemented in Java for Pyjinn scripts")

  def JavaMap(pyjinn_list) -> JavaHandle:
    """Pyjinn built-in that returns the Java Map representing the given Pyjinn dict.

    Compatibility: Pyjinn only.
    """
    raise NotImplementedError("JavaMap is implemented in Java for Pyjinn scripts")

  def JavaString(pyjinn_str) -> JavaHandle:
    """Pyjinn built-in that exposes the Java String API for the given Pyjinn str.

    Compatibility: Pyjinn only.
    """
    raise NotImplementedError("JavaString is implemented in Java for Pyjinn scripts")

  def add_event_listener(event_type: str, callback: Callable[[Any], None], **args) -> int:
    """Adds an event listener with the given callback and args.

    Supported event types:
    
    - `"add_entity"` - `AddEntityEvent`
    - `"block_update"` - `BlockUpdateEvent`
    - `"chat"` - `ChatEvent`
    - `"chunk"` - `ChunkEvent`
    - `"clientbound_packet"` - `ClientboundPacketEvent`
    - `"damage"` - `DamageEvent`
    - `"explosion"` - `ExplosionEvent`
    - `"key"` - `KeyEvent`
    - `"mouse"` - `MouseEvent`
    - `"outgoing_chat_intercept"` - `ChatEvent`
    - `"render"` - `RenderEvent`
    - `"serverbound_packet"` - `ServerboundPacketEvent`
    - `"take_item"` - `TakeItemEvent`
    - `"tick"` - `TickEvent`
    - `"world"` - `WorldEvent`

    Compatibility: Pyjinn only. (See `EventQueue` for Python event handling.)
    """
    raise NotImplementedError("add_event_listener is implemented in Java for Pyjinn scripts")

  def remove_event_listener(listener_id: int) -> bool:
    """Removes an event listener previously added using `add_event_listener()`.

    Compatibility: Pyjinn only.
    """
    raise NotImplementedError("remove_event_listener is implemented in Java for Pyjinn scripts")

  @dataclass
  class ClientboundPacketEvent:
    type: str
    listener: JavaClass("net.minecraft.client.multiplayer.ClientPacketListener")
    packet: JavaClass("net.minecraft.network.protocol.Packet")
    time: float

  @dataclass
  class ServerboundPacketEvent:
    type: str
    connection: JavaClass("net.minecraft.network.Connection")
    packet: JavaClass("net.minecraft.network.protocol.Packet")
    listener: JavaClass("io.netty.channel.ChannelFutureListener")
    flush: bool  # whether to flush the packet immediately
    time: float

  @dataclass
  class RenderEvent:
    """Render event for use with callback to `add_event_listener()`.

    Compatibility: Pyjinn only.
    """
    type: str  # "render"
    context: Any  # Render context provided by the mod loader.
    time: float

  @dataclass
  class TickEvent:
    """Tick event for use with callback to `add_event_listener()`.

    Compatibility: Pyjinn only.
    """
    type: str  # "tick"
    time: float

  def set_timeout(callback: Callable[..., None], timer_millis: int, *args, **kwargs) -> int:
    """Schedules `callback` to be invoked once after `timer_millis` milliseconds.
    
    Returns:
      an integer ID for the callback which can be canceled with `remove_event_listener()`.

    Compatibility: Pyjinn only.
    """
    raise NotImplementedError("set_timeout is not compatible with Python")

  def set_interval(callback: Callable[..., None], timer_millis: int, *args, **kwargs) -> int:
    """Schedules `callback` to be invoked every `timer_millis` milliseconds.
    
    Returns:
      an integer ID for the callback which can be canceled with `remove_event_listener()`.

    Compatibility: Pyjinn only.
    """
    raise NotImplementedError("set_interval is not compatible with Python")

  class ManagedCallback:
    """Wrapper for managing callbacks passed to Java APIs.

    Example:

    ```
    callback = ManagedCallback(on_hud_render)
    HudRenderCallback.EVENT.register(HudRenderCallback(callback))

    # Cancel after 1 second (1000 milliseconds):
    set_timeout(callback.cancel, 1000)
    ```

    Compatibility: Pyjinn only.
    """
    def __init__(self, callback, cancel_on_exception=True, default_value=None):
      """Creates a managed callback.

      Args:
        callback: a callable function or object to manage
        cancel_on_exception: if the callback raises an exception, cancel the callback
        default_value: value to return immediately if callback is called after being canceled
      """
      raise NotImplementedError("ManagedCallback.__init__ is not compatible with Python")

    def cancel(self):
      """Cancels the callback, returning `default_value` if it continues to be called."""
      pass

    def __call__(self, *args):
      """Calls this callback, checking for cancellation."""
      pass

  class EventLoop:
    """An event loop for running asynchronous code that can react to events.

    The event loop allows scripts to wait for events or sleep without
    blocking the main thread, using async/await.

    Compatibility: Pyjinn only.
    """

    def __init__(self):
      """Initializes a new EventLoop instance."""
      pass

    def run(self, async_function):
      """Runs an asynchronous function within this event loop.

      Args:
        async_function: an async function that takes this `EventLoop` instance as its
            only argument and returns a coroutine.

      Raises:
        RuntimeException: if `run()` has already been called for this event loop,
            or if `async_function` does not return a coroutine.
      """
      pass

    def add_listener(self, event_type: str):
      """Adds a listener for the specified event type.

      Args:
        event_type: the type of event to listen for (e.g., "chat", "tick", "render").

      Returns:
        `True` if the listener was successfully added; `False` if a listener for
        this event type already exists.
      """
      pass

    def remove_listener(self, event_type: str):
      """Removes the listener for the specified event type.

      Args:
        event_type: the type of event to remove the listener for.

      Returns:
        `True` if the listener was successfully removed; `False` if no listener
        exists for this event type.
      """
      pass

    def sleep(self, seconds: float):
      """Asynchronously sleeps for the given number of seconds.

      While sleeping, any events that fire will be queued and returned as a list
      when the sleep finishes.

      Args:
        seconds: the number of seconds to sleep.

      Returns:
        A list of events that occurred while sleeping.
      """
      pass

    def event(self, timeout_seconds: float = None):
      """Asynchronously waits for the next event to occur.

      Args:
        timeout_seconds: optional maximum time to wait for an event.

      Returns:
        The event that occurred, or `None` if the timeout was reached.
      """
      pass
