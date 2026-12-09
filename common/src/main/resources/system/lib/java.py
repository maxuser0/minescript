# SPDX-FileCopyrightText: © 2024-2025 Greg Christiana <maxuser@minescript.net>
# SPDX-License-Identifier: GPL-3.0-only

r"""java v5.1 distributed via Minescript jar file

Library for using Java reflection from Python, wrapping
the low-level Java API script functions (`java_*`).

Example:
```
from minescript import echo
from java import JavaClass

Minecraft = JavaClass("net.minecraft.client.Minecraft")
minecraft = Minecraft.getInstance()
echo("fps:", minecraft.getFps())
```
"""

import os  # chdir, getcwd

from minescript import (
  JavaHandle,
  java_access_field,
  java_array_index,
  java_array_length,
  java_assign,
  java_bool,
  java_call_method,
  java_call_script_function,
  java_class,
  java_ctor,
  java_double,
  java_field_names,
  java_float,
  java_int,
  java_member,
  java_new_array,
  java_new_instance,
  java_release,
  java_string,
  java_to_string,
  java_type_info,
  java_unbox,
  log,
  pyj_call,
  pyj_call_method,
  pyj_contains,
  pyj_getattr,
  pyj_getitem,
  pyj_len,
  pyj_list,
  pyj_script_exit,
  pyj_script_get,
  pyj_script_set,
  pyj_tuple,
  script_loop,
  ScriptFunction,
)
from minescript_runtime import debug_log
from dataclasses import dataclass
from typing import Any, Callable, Dict, List, Set, Tuple

# These script functions are safe to call on any thread:
for func in (
    java_array_index, java_array_length, java_assign, java_bool, java_class, java_double,
    java_field_names, java_float, java_int, java_member, java_release, java_string, java_new_array,
    java_type_info, java_unbox, pyj_getattr, pyj_list, pyj_tuple):
  func.set_required_executor(script_loop)

_null_id = 0

class AutoReleasePool:
  """Context manager for managing Java references in Python using `with` blocks.
  
  Example:
    ```
    import minescript
    from java import *
    with AutoReleasePool() as auto:
      Object_class = auto(java_class("java.lang.Object"))
      Object_hashCode = auto(java_member(Object_class, "hashCode"))
      hello_string = auto(java_string("hello"))
      hash_value  = auto(java_call_method(hello_string, Object_hashCode))
      minescript.echo(java_to_string(hash_value))
    ```

    All the Java references captured with `auto()` in the example are released when
    the `with` block above exits, automatically calling [`java_release()`](#java_release).
  """
  
  def __init__(self):
    self.refs = []

  def __call__(self, ref: JavaHandle) -> JavaHandle:
    """Track `ref` for auto-release when this pool is deleted or goes out of scope.
    
    Returns:
      `ref` for convenient wrapping of functions returning a JavaHandle.
    """
    self.refs.append(ref)
    return ref

  def to_java_handle(self, value):
    if value is None:
      return _null_id

    t = type(value)
    if t is bool:
      return self(java_bool(value))
    elif t is int:
      return self(java_int(value))
    elif t is Float:
      return self(java_float(value.value))
    elif t is float:
      return self(java_double(value))
    elif t is str:
      return self(java_string(value))
    elif t is tuple:
      return self(pyj_tuple(*[self.to_java_handle(elem) for elem in value]))
    elif t is list:
      return self(pyj_list(*[self.to_java_handle(elem) for elem in value]))
    elif isinstance(value, JavaObject):
      # Do not add this object's id to this AutoReleasePool because JavaObject managed its own
      # reference count.
      value.ref.increment()
      return value.id
    else:
      raise ValueError(f"Python type {type(value)} not convertible to Java: {value}")

  def release_all(self):
    if self.refs:
      java_release(*self.refs)
      self.refs.clear()

  def __enter__(self):
    return self

  def __exit__(self, exc_type, exc_val, exc_tb):
    self.release_all()

  def __del__(self):
    self.release_all()


def _find_java_class(name: str):
  with script_loop:
    return java_class(name)

def _find_java_member(target, name: str, of_instance: bool = False):
  with script_loop:
    return java_member(target, name, of_instance=of_instance)


# Script-level per-class cache (keyed by class name rather than class handle ID,
# since multiple handle IDs can refer to the same Java Class<?>).
_class_field_names: Dict[str, Set[str]] = {}


def _get_class_field_names(
    class_name: str, target_id: JavaHandle, of_instance: bool = False) -> Set[str]:
  field_names = _class_field_names.get(class_name)
  if field_names is None:
    field_names = frozenset(java_field_names(target_id, of_instance=of_instance))
    _class_field_names[class_name] = field_names
  return field_names

@dataclass
class Float:
  """Wrapper class for mirroring Java `float` in Python.
  
  Python `float` maps to Java `double`, and Python doesn't have a built-in single-precision float.
  """

  value: float

  def __bool__(self):
    return bool(self.value)

  def __str__(self):
    return f"{self.value}f"


def from_java_handle(java_id: JavaHandle, java_object=None, script_ref: "JavaRef" = None):
  """Converts Java object to a Python object.

  Takes ownership of the `java_id` reference (unless `java_object` is provided).
  
  Args:
    java_id: handle to a Java object
    java_object: returned if given and value isn't convertible to a Python primitive
    script_ref: JavaRef referencing owning org.pyjinn.interpreter.Script, or None
  """
  if java_id == _null_id:
    return None

  unboxed = java_unbox(java_id, release=(java_object is None))
  if unboxed is not None:
    type_tag, value = unboxed
    if type_tag == "null":
      return None
    elif type_tag == "bool":
      return bool(value)
    elif type_tag == "int":
      return int(value)
    elif type_tag == "float":
      return Float(float(value))
    elif type_tag == "double":
      return float(value)
    elif type_tag == "str":
      return value

  if java_object is not None:
    return java_object
  return JavaObject(java_id, script_ref=script_ref)

class JavaRef:
  """Reference counter for Java objects referenced from Python."""
  
  def __init__(self, id: JavaHandle):
    self.id = id
    self.count = 1

  def increment(self):
    self.count += 1

  def decrement(self):
    self.count -= 1
    if self.count <= 0:
      debug_log(f"del JavaRef {self.id}")
      java_release(self.id)


class _JavaArrayIter:
  def __init__(self, java_array: "JavaObject"):
    self.java_array = java_array
    self.index = 0
    self.length = len(java_array)

  def __next__(self):
    if self.index < self.length:
      item = self.java_array[self.index]
      self.index += 1
      return item
    else:
      raise StopIteration


class _JavaIterator:
  def __init__(self, java_object: "JavaObject"):
    self.iter = java_object.iterator()

  def __next__(self) -> "JavaObject":
    if not self.iter.hasNext():
      raise StopIteration
    return self.iter.next()


class JavaObject:
  """Python representation of a Java object."""

  def __init__(self, target_id: JavaHandle, ref: JavaRef = None, script_ref: JavaRef = None):
    """Constructs a Python handle to a Java object given a `JavaHandle`. """
    self.id = target_id
    if ref is None:
      self.ref = JavaRef(target_id)
    else:
      ref.increment()
      self.ref = ref
    self._type_info = None
    self._script_ref = script_ref
    if script_ref is not None:
      script_ref.increment()
  
  def __repr__(self):
    return f'JavaObject("{self.get_class_name()}")'

  def toString(self) -> str:
    """Returns a `str` representation of `this.toString()` from Java."""
    return java_to_string(self.id)

  def _get_type_info(self) -> Dict[str, Any]:
    if self._type_info is None:
      self._type_info = java_type_info(self.id)
    return self._type_info

  def _script_id(self) -> JavaHandle:
    return _null_id if self._script_ref is None else self._script_ref.id

  def get_class_name(self):
    return self._get_type_info()["class_name"]

  def __str__(self):
    return java_to_string(self.id)

  def __del__(self):
    if self.ref is not None:
      self.ref.decrement()
    if self._script_ref is not None:
      self._script_ref.decrement()

  def __getattr__(self, name: str):
    """Accesses the field or method named `name`.
    
    Args:
      name: name of a field or method on this JavaObject's class
    
    Returns:
      If `name` matches a field on this JavaObject's class, then return the
      value of that field as a Python primitive or new JavaObject. Otherwise
      return a `JavaBoundMember` equivalent to the Java expression
      `this::methodName`.
    """
    type_info = self._get_type_info()
    class_name = type_info["class_name"]
    if name in _get_class_field_names(class_name, self.id, of_instance=True):
      binding = JavaBoundMember(
          None, self.id, name, ref=self.ref, script_ref=self._script_ref, of_instance=True)
      try:
        field = java_access_field(self.id, binding.member_id)
        return from_java_handle(field, script_ref=self._script_ref)
      except Exception as e:
        if getattr(e, "type", None) == "org.pyjinn.interpreter.JavaAccessDeniedException":
          raise
        debug_log(f"java.py: caught exception accessing field `{name}`: {e}")
        return binding

    if type_info["is_pyj_object"]:
      # First check if Pyjinn object has a field with the given name.
      attr = pyj_getattr(self.id, name)
      if attr is not None:
        return from_java_handle(attr[0], script_ref=self._script_ref)

      def call_pyjinn_method(*args):
        with AutoReleasePool() as auto:
          result = pyj_call_method(
              self.id,
              self._script_id(),
              name,
              *[auto.to_java_handle(a) for a in args])
          if result is not None:
            return from_java_handle(result[0], script_ref=self._script_ref)
          else:
            # No dynamic PyjObject method found, so fall back to compiled Java method call.
            binding = JavaBoundMember(
                None, self.id, name, ref=self.ref, script_ref=self._script_ref, of_instance=True)
            return binding(*args)

      # No field with the requested name, so fall back to a Pyjinn method.
      return call_pyjinn_method
    else:
      return JavaBoundMember(
          None, self.id, name, ref=self.ref, script_ref=self._script_ref, of_instance=True)

  def __call__(self, *args, **kwargs):
    """Calls this callable object, if applicable.
    
    Returns:
      Return value of the Pyjinn callable represented by this JavaObject, if applicable.
    
    Raises `TypeError` if this isn't a callable Pyjinn object.
    """
    if self._get_type_info()["is_pyj_function"]:
      with AutoReleasePool() as auto:
        arg_handles = [auto.to_java_handle(p) for p in args]
        kwarg_handles = None
        if kwargs:
          kwarg_handles = {}
          for key, value in kwargs.items():
            if type(key) is not str:
              raise TypeError(
                  f"Keyword arg keys must be string but got '{type(key)}': '{repr(key)[:64]}'")
            kwarg_handles[key] = auto.to_java_handle(value)
        return from_java_handle(
            pyj_call(self.id, self._script_id(), arg_handles, kwarg_handles),
            script_ref=self._script_ref)

    raise TypeError(f"Expected Pyjinn callable object but got Java object of type '{self.get_class_name()}'")

  def _is_array(self):
    return self._get_type_info()["is_array"]

  def __len__(self) -> int:
    """If this JavaObject represents a Java array or container, returns its length.
    
    Raises `TypeError` if this isn't a Java array or container.
    """
    type_info = self._get_type_info()
    if type_info["is_array"]:
      return java_array_length(self.id)
    if type_info["is_pyj_lengthable"]:
      return pyj_len(self.id)
    if type_info["is_collection"]:
      return self.size()

    raise TypeError(f"object {repr(self)} has no len()")

  def __iter__(self):
    type_info = self._get_type_info()
    if type_info["is_array"]:
      return _JavaArrayIter(self)
    if type_info["is_iterable"]:
      return _JavaIterator(self)

    raise TypeError(f"Java object {repr(self)} it not iterable")

  def __contains__(self, element) -> int:
    """If this JavaObject represents a Java array or container, returns `True` if it contains `element`.
    
    Raises `TypeError` if this isn't a Java array or container.
    """
    type_info = self._get_type_info()
    if type_info["is_array"]:
      length = java_array_length(self.id)
      for i in range(length):
        if from_java_handle(java_array_index(self.id, i)) == element:
          return True
      return False
    if type_info["is_pyj_item_container"]:
      with AutoReleasePool() as auto:
        return pyj_contains(self.id, auto.to_java_handle(element))
    if type_info["is_collection"]:
      return self.contains(element)

    raise TypeError(f"object {repr(self)} has no len()")

  def __bool__(self) -> int:
    """Returns False if the Java reference is null."""
    value = from_java_handle(self.id, java_object=self)
    if value in (None, False, 0, 0., ""):
      return False
    if type(value) is Float:
      return bool(value)
    if self._is_array():
      return java_array_length(self.id) != 0
    return True

  def __getitem__(self, key):
    """Returns self[key] as a Python primitive value or JavaObject.
    
    Args:
      key: index or key to lookup in this Java object.
    
    Returns:
      `self[i]` as a Python primitive value or JavaObject.
    
    Raises:
      `TypeError` if this isn't a subscriptable Java object.
    """
    type_info = self._get_type_info()
    if type_info["is_array"]:
      return from_java_handle(java_array_index(self.id, key), script_ref=self._script_ref)
    if type_info["is_pyj_item_getter"]:
      with AutoReleasePool() as auto:
        return from_java_handle(
            pyj_getitem(self.id, auto.to_java_handle(key)), script_ref=self._script_ref)

    raise TypeError(f"object {self.id} is not subscriptable")


def create_java_object_array(sequence) -> JavaObject:
  with AutoReleasePool() as auto:
    return JavaObject(java_new_array(_null_id, *[auto.to_java_handle(arg) for arg in sequence]))


class JavaBoundMember:
  """Representation of a Java method reference in Python."""
  def __init__(
      self,
      target_class_id: JavaHandle,
      target,
      name: str,
      ref: JavaRef = None,
      script_ref: JavaRef = None,
      of_instance: bool = False):
    """Member that's bound to a target object, representing a field or method.

    Args:
      target_class_id: Java object ID of enclosing class for this member (ignored when
        `of_instance=True`)
      target: either Java object ID of the target through which this member is accessed
      name: name of this member
      ref: JavaRef to manage reference lifetime (optional)
      script_ref: JavaRef referencing owning Pyjinn Script, if applicable (optional)
      of_instance: if `True`, resolve member on `target.getClass()` instead of `target_class_id`
    """
    self.member_id = None
    self.ref = ref
    if ref is not None:
      ref.increment()

    self._script_ref = script_ref
    if script_ref is not None:
      script_ref.increment()

    self.target_class_id = target_class_id
    self.target = target
    self.member_name = name
    if of_instance:
      self.member_id = _find_java_member(target, name, of_instance=True)
    else:
      self.member_id = _find_java_member(target_class_id, name)
  
  def __del__(self):
    if self.ref is not None:
      debug_log(f"Deleting bound member {self.member_name}")
      self.ref.decrement()
    if self._script_ref is not None:
      self._script_ref.decrement()
    if self.member_id is not None:
      java_release(self.member_id)

  def __repr__(self):
    return f"(target_class_id={self.target_class_id}, target={self.target}, member_name={self.member_name}, member_id={self.member_id})"

  def __call__(self, *args, **kwargs):
    """Calls the bound method with the given `args`.
    
    Returns:
      A Python primitive (bool, int, float, str) if applicable, otherwise a JavaObject.
    """
    with AutoReleasePool() as auto:
      result = java_call_method(
          self.target, self.member_id, *[auto.to_java_handle(a) for a in args])
      return from_java_handle(result, script_ref=self._script_ref)


class JavaInt(JavaObject):
  """JavaObject subclass for Java Integer."""
  def __init__(self, value: int):
      super().__init__(java_int(value))


class JavaFloat(JavaObject):
  """JavaObject subclass for Java Float."""
  def __init__(self, value: float):
      super().__init__(java_float(value))


class JavaString(JavaObject):
  """JavaObject subclass for Java String."""
  def __init__(self, value: str):
      super().__init__(java_string(value))
  
class JavaClassType(JavaObject):
  """JavaObject subclass for Java class objects."""
  def __init__(self, name, class_id):
    super().__init__(class_id)
    self.class_name = name
    self.ctor: JavaHandle = None
    self._is_enum: bool = None
    debug_log(f"Creating class {name} with id {self.id}")

  def __repr__(self):
    return f'JavaClass("{self.class_name}")'

  def is_enum(self):
    """Returns `True` if this class represents a Java enum type."""
    if self._is_enum is None:
      self._is_enum = java_type_info(self.id, as_class=True)["is_enum"]
    return self._is_enum

  def __getattr__(self, name):
    """Accesses the static field or static method named `name` on this Java class.
    
    Args:
      name: name of a static field or static method on this Java class.
    
    Returns:
      If `name` matches a static field on this Java class, then return the value of that field as
      a new JavaObject. Otherwise return a `JavaBoundMember` equivalent to the Java expression
      `ThisClass::staticMethodName`.
    """
    if name == "class_":
      return JavaObject(self.id, ref=self.ref)

    if self.is_enum():
      valueOf = _find_java_member(self.id, "valueOf")
      with AutoReleasePool() as auto:
        result = JavaObject(java_call_method(_null_id, valueOf, auto(java_string(name))))
        return result

    binding = JavaBoundMember(self.id, _null_id, name)
    if name not in _get_class_field_names(self.class_name, self.id):
      return binding
    try:
      field = java_access_field(self.id, binding.member_id)
      return from_java_handle(field)
    except Exception as e:
      if getattr(e, "type", None) == "org.pyjinn.interpreter.JavaAccessDeniedException":
        raise
      debug_log(f"java.py: caught exception accessing field `{name}`: {e}")
      return binding

  def __call__(self, *args):
    """Calls the constructor for this Java class that takes the given `args`, if applicable.
    
    Returns:
      JavaObject representing the newly constructed Java object.
    """
    if self.ctor is None:
      self.ctor = JavaObject(java_ctor(self.id))

    with AutoReleasePool() as auto:
      return JavaObject(java_new_instance(self.ctor.id, *[auto.to_java_handle(a) for a in args]))


def JavaClass(name: str) -> JavaClassType:
  # find_java_class(name) cannot be called from within the JavaClassType constructor because it
  # would leave the JavaClassType in an indeterminate state where required fields like self.ref are
  # not defined and are therefore handled (incorrectly) by JavaClassType.__getattr__.
  class_id = _find_java_class(name)
  return JavaClassType(name, class_id)


null = JavaObject(0)

def callScriptFunction(func_name: str, *args) -> JavaObject:
  """Calls the given Minescript script function.
  
  Args:
    func_name: name of a Minescript script function
    args: args to pass to the given script function
  
  Returns:
    The return value of the given script function as a Python primitive type or JavaObject.
  """
  with AutoReleasePool() as auto:
    return from_java_handle(java_call_script_function(func_name, *[auto.to_java_handle(a) for a in args]))

class JavaFuture:
  """Java value that will become available in the future when an async function completes."""

  def __init__(self, future):
    self.future = future

  def wait(self, timeout=None):
    """Waits for the async function to complete.
    
    Args:
      timeout: if not `None`, timeout in seconds to wait on the async function to complete
    
    Returns:
      Python primitive value or JavaObject returned from the async function upon completion.
    """
    return from_java_handle(self.future.wait(timeout=timeout))

def callAsyncScriptFunction(func_name: str, *args) -> JavaFuture:
  """Calls the given Minescript script function asynchronously.
  
  Args:
    func_name: name of a Minescript script function
    args: args to pass to the given script function
  
  Returns:
    `JavaFuture` that will hold the return value of the async funcion when complete.
  """
  with AutoReleasePool() as auto:
    return JavaFuture(java_call_script_function.as_async(func_name, *[auto.to_java_handle(a) for a in args]))


def _eval_pyjinn_script(script_name: str, script_code: str):
  return (script_name, script_code)

_eval_pyjinn_script = ScriptFunction("eval_pyjinn_script", _eval_pyjinn_script)


class ScriptObject(JavaObject):
  """
  Subclass of JavaObject that manages an embedded Pyjinn script.
  """
  def __init__(self, target_id: JavaHandle):
    """Initializes a Pyjinn Script object."""
    super().__init__(target_id)

  def get(self, name: str):
    """Gets a global variable from this Pyjinn script."""
    return from_java_handle(pyj_script_get(self.id, name), script_ref=self.ref)

  def set(self, name: str, value):
    """Sets a global variable in this Pyjinn script."""
    with AutoReleasePool() as auto:
      pyj_script_set(self.id, name, auto.to_java_handle(value))

  def exit(self, exit_code: int = None):
    """Exits this Pyjinn script."""
    pyj_script_exit(self.id, exit_code)

  def __enter__(self):
    return self
  
  def __exit__(self, exc_type, exc_val, exc_tb):
    self.exit()
    return False  # propagate exceptions


def eval_pyjinn_script(script_code: str) -> JavaObject:
  """Creates a Pyjinn script given source code as a string.

  See: [Embedding Pyjinn in Python scripts](pyjinn.md#embedding-pyjinn-in-python-scripts)

  Args:
    script_code: Pyjinn source code

  Returns:
    new Java object of type `org.pyjinn.interpreter.Script`

  Since: v5.0
  """
  return ScriptObject(_eval_pyjinn_script("__eval_pyjinn_script__", script_code))

def import_pyjinn_script(pyj_filename: str):
  """Imports a Pyjinn script from a `.pyj` file.

  See: [Embedding Pyjinn in Python scripts](pyjinn.md#embedding-pyjinn-in-python-scripts)

  Args:
    pyj_filename: name a of `.pyj` file containing Pyjinn code to import; relative filenames are
        relative to the `minescript` directory.

  Returns:
    new Java object of type `org.pyjinn.interpreter.Script`

  Since: v5.0
  """
  original_dir = os.getcwd()
  cleanup = lambda: None
  try:
    # TODO(maxuser): Consider doing chdir in minescript.py so all scripts use minescript as cwd.
    if os.path.basename(original_dir) != "minescript":
      cleanup = lambda: os.chdir(original_dir)
      os.chdir("minescript")

    with open(pyj_filename, 'r', encoding='utf-8') as pyj_file:
      script_code = pyj_file.read()
      return ScriptObject(_eval_pyjinn_script(pyj_filename, script_code))

  finally:
    cleanup()