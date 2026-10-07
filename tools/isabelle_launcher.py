"""Resolve one project-aware Isabelle invocation without shell evaluation."""

from __future__ import annotations

from dataclasses import dataclass
import importlib.util
import json
import os
from pathlib import Path
import shlex
import shutil
from types import ModuleType
from typing import Mapping, Sequence

CONTEXT_ENV = "ISABELLE_PROJECT_CONTEXT"
DEFAULT_SETTINGS = "isabelle_settings.py"
FORWARDED_FLATPAK_ENV = ("USER_HOME", "ISABELLE_IDENTIFIER", "ISABELLE_MCP_PAYLOAD_ARTIFACT")

class LauncherError(ValueError): pass

@dataclass(frozen=True)
class Invocation:
    argv: tuple[str, ...]
    environment: dict[str, str]

@dataclass(frozen=True)
class Launcher:
    kind: str
    command: tuple[str, ...]
    source: str
    project: Path
    config: Path | None = None
    profile: str | None = None
    defaults: Mapping[str, tuple[str, ...]] | None = None

    @property
    def argv(self) -> tuple[str, ...]:
        """Raw installation command, retained only for non-project diagnostics."""
        return self.command

    def _argv(self, arguments: Sequence[str], environment: Mapping[str, str]) -> tuple[str, ...]:
        arguments = tuple(arguments)
        if arguments and self.defaults:
            arguments = (arguments[0], *self.defaults.get(arguments[0], ()), *arguments[1:])
        if self.kind == "native": return (*self.command, *arguments)
        forwarded = tuple(f"--env={name}={environment[name]}" for name in FORWARDED_FLATPAK_ENV if name in environment)
        return (*self.command[:-1], *forwarded, self.command[-1], *arguments)

    def context(self) -> str:
        return json.dumps({"schema": 1, "kind": self.kind, "command": list(self.command),
            "source": self.source, "project": str(self.project),
            "config": None if self.config is None else str(self.config), "profile": self.profile,
            "defaults": {k: list(v) for k, v in (self.defaults or {}).items()}}, sort_keys=True)

    def child_environment(self, environment: Mapping[str, str] | None = None) -> dict[str, str]:
        result = dict(os.environ if environment is None else environment)
        result[CONTEXT_ENV] = self.context()
        return result

    def invocation(self, arguments: Sequence[str], environment: Mapping[str, str] | None = None) -> Invocation:
        child = self.child_environment(environment)
        return Invocation(self._argv(arguments, child), child)

def discover_project(start: Path | None = None) -> Path:
    current = (Path.cwd() if start is None else start).resolve()
    if current.is_file(): current = current.parent
    for candidate in (current, *current.parents):
        if (candidate / ".git").exists(): return candidate
    raise LauncherError(f"cannot discover a Git checkout from {current}; pass --project")

def _checked_strings(value: object, label: str) -> tuple[str, ...]:
    if isinstance(value, str):
        try: result = tuple(shlex.split(value))
        except ValueError as ex: raise LauncherError(f"cannot parse {label}: {ex}") from ex
    elif isinstance(value, (list, tuple)) and all(isinstance(x, str) for x in value): result = tuple(value)
    else: raise LauncherError(f"{label} must be a string or list of strings")
    if not result or not result[0] or any("\0" in x for x in result):
        raise LauncherError(f"{label} must name a non-empty command without NUL bytes")
    return result

def _module(path: Path) -> ModuleType:
    spec = importlib.util.spec_from_file_location("isabelle_project_settings", path)
    if spec is None or spec.loader is None: raise LauncherError(f"cannot load settings: {path}")
    module = importlib.util.module_from_spec(spec)
    try: spec.loader.exec_module(module)
    except Exception as ex: raise LauncherError(f"cannot load settings {path}: {ex}") from ex
    return module

def _profile(project: Path, config: Path | None, profile: str | None) -> tuple[dict, Path | None, str | None]:
    path = config.resolve() if config is not None else project / DEFAULT_SETTINGS
    if not path.exists():
        if config is not None or profile is not None: raise LauncherError(f"settings file does not exist: {path}")
        return {}, None, None
    module = _module(path); profiles = getattr(module, "PROFILES", None)
    if not isinstance(profiles, dict) or not all(isinstance(k, str) for k in profiles):
        raise LauncherError(f"PROFILES must be a dictionary in {path}")
    selected = profile if profile is not None else getattr(module, "DEFAULT_PROFILE", None)
    if not isinstance(selected, str) or selected not in profiles:
        raise LauncherError(f"unknown or missing profile {selected!r} in {path}")
    value = profiles[selected]
    if not isinstance(value, dict): raise LauncherError(f"profile {selected!r} must be a dictionary")
    return value, path, selected

def _from_context(value: str) -> Launcher:
    try: data = json.loads(value)
    except json.JSONDecodeError as ex: raise LauncherError(f"{CONTEXT_ENV} is invalid JSON: {ex.msg}") from ex
    if not isinstance(data, dict) or data.get("schema") != 1: raise LauncherError(f"{CONTEXT_ENV} has unsupported schema")
    kind = data.get("kind"); project = Path(data.get("project", "")).resolve()
    if kind not in ("native", "flatpak") or not project.is_dir(): raise LauncherError(f"{CONTEXT_ENV} has invalid kind or project")
    defaults_value = data.get("defaults", {})
    if not isinstance(defaults_value, dict): raise LauncherError(f"{CONTEXT_ENV}.defaults must be an object")
    defaults = {str(k): _checked_strings(v, f"default for {k}") for k, v in defaults_value.items()}
    config = data.get("config")
    return Launcher(kind, _checked_strings(data.get("command"), f"{CONTEXT_ENV}.command"),
        str(data.get("source", CONTEXT_ENV)), project, None if config is None else Path(config),
        data.get("profile"), defaults)

def resolve_launcher(environment: Mapping[str, str] | None = None, *, project: Path | None = None,
                     config: Path | None = None, profile: str | None = None) -> Launcher:
    environment = os.environ if environment is None else environment
    if config is None and profile is None and environment.get(CONTEXT_ENV):
        inherited = _from_context(environment[CONTEXT_ENV])
        if project is not None and project.resolve() != inherited.project:
            raise LauncherError("explicit --project conflicts with inherited project context")
        return inherited
    selected_project = discover_project() if project is None else project.resolve()
    if not selected_project.is_dir(): raise LauncherError(f"project directory does not exist: {selected_project}")
    settings, settings_path, selected_profile = _profile(selected_project, config, profile)
    explicit = environment.get("ISABELLE") if config is None and profile is None else None
    if explicit is not None:
        command = _checked_strings(explicit, "ISABELLE"); executable = shutil.which(command[0], path=environment.get("PATH"))
        return Launcher("native", (executable or command[0], *command[1:]), "ISABELLE", selected_project)
    installation = settings.get("installation", ["isabelle"]); defaults_value = settings.get("defaults", {})
    if not isinstance(defaults_value, dict): raise LauncherError("profile defaults must be a dictionary")
    defaults = {str(k): _checked_strings(v, f"default for {k}") for k, v in defaults_value.items()}
    if isinstance(installation, dict):
        if installation.get("kind") != "flatpak" or not isinstance(installation.get("app_id"), str):
            raise LauncherError("flatpak installation requires kind='flatpak' and app_id")
        prefix = _checked_strings(installation.get("command", ["flatpak", "run", "--command=isabelle"]), "flatpak command")
        return Launcher("flatpak", (*prefix, installation["app_id"]), f"profile {selected_profile}",
                        selected_project, settings_path, selected_profile, defaults)
    command = _checked_strings(installation, "profile installation"); executable = shutil.which(command[0], path=environment.get("PATH"))
    return Launcher("native", (executable or command[0], *command[1:]),
                    f"profile {selected_profile}" if selected_profile else "PATH", selected_project,
                    settings_path, selected_profile, defaults)

def project_invocation(arguments: Sequence[str], environment: Mapping[str, str] | None = None,
                       *, project: Path | None = None) -> Invocation:
    launcher = resolve_launcher(environment, project=project)
    child = launcher.child_environment(environment)
    return Invocation((str(launcher.project / "tools" / "isabelle"), "--project", str(launcher.project), *arguments), child)
