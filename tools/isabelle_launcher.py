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
class ServerDefaults:
    session: str | None = None
    theory: str | None = None
    directories: tuple[str, ...] = ()
    options: tuple[str, ...] = ()

@dataclass(frozen=True)
class Launcher:
    kind: str
    command: tuple[str, ...]
    source: str
    project: Path
    config: Path | None = None
    profile: str | None = None
    server: ServerDefaults | None = None

    @property
    def argv(self) -> tuple[str, ...]:
        """Raw installation command, retained only for non-project diagnostics."""
        return self.command

    def _argv(self, arguments: Sequence[str], environment: Mapping[str, str]) -> tuple[str, ...]:
        arguments = tuple(arguments)
        if arguments and arguments[0] == "mcp_server" and self.server is not None:
            supplied_session = "-s" in arguments[1:]
            supplied_theory = "-T" in arguments[1:]
            if supplied_session != supplied_theory:
                raise LauncherError("mcp_server overrides must provide -s SESSION and -T THEORY together")
            target = () if supplied_session else (
                () if self.server.session is None else
                ("-s", self.server.session, "-T", self.server.theory))
            directories = () if "-d" in arguments[1:] else tuple(
                value for directory in self.server.directories for value in ("-d", directory))
            arguments = (arguments[0], *directories, *self.server.options,
                         *target, *arguments[1:])
        if self.kind == "native": return (*self.command, *arguments)
        forwarded = tuple(f"--env={name}={environment[name]}" for name in FORWARDED_FLATPAK_ENV if name in environment)
        return (*self.command[:-1], *forwarded, self.command[-1], *arguments)

    def context(self) -> str:
        return json.dumps({"schema": 1, "kind": self.kind, "command": list(self.command),
            "source": self.source, "project": str(self.project),
            "config": None if self.config is None else str(self.config), "profile": self.profile,
            "server": None if self.server is None else {
                "session": self.server.session, "theory": self.server.theory,
                "directories": list(self.server.directories),
                "options": list(self.server.options)}}, sort_keys=True)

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

def _string_list(value: object, label: str) -> tuple[str, ...]:
    if not isinstance(value, (list, tuple)) or not all(isinstance(x, str) for x in value):
        raise LauncherError(f"{label} must be a list of strings")
    if any(not x or "\0" in x for x in value):
        raise LauncherError(f"{label} entries must be non-empty and contain no NUL bytes")
    return tuple(value)

def _server_defaults(value: object, label: str, base: Path | None = None) -> ServerDefaults | None:
    if value is None: return None
    if not isinstance(value, dict): raise LauncherError(f"{label} must be a dictionary")
    unknown = set(value) - {"session", "theory", "directories", "options"}
    if unknown: raise LauncherError(f"{label} has unknown keys: {', '.join(sorted(unknown))}")
    session, theory = value.get("session"), value.get("theory")
    if (session is None) != (theory is None):
        raise LauncherError(f"{label} must define session and theory together")
    if session is not None and (not isinstance(session, str) or not session or
                                not isinstance(theory, str) or not theory):
        raise LauncherError(f"{label} session and theory must be non-empty strings")
    directories = _string_list(value.get("directories", []), f"{label}.directories")
    if base is not None:
        directories = tuple(str(path if path.is_absolute() else (base / path).resolve())
                            for path in map(Path, directories))
    return ServerDefaults(session, theory, directories,
        _string_list(value.get("options", []), f"{label}.options"))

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
    unknown = set(value) - {"installation", "server"}
    if unknown: raise LauncherError(
        f"profile {selected!r} has unknown keys: {', '.join(sorted(unknown))}")
    return value, path, selected

def _from_context(value: str) -> Launcher:
    try: data = json.loads(value)
    except json.JSONDecodeError as ex: raise LauncherError(f"{CONTEXT_ENV} is invalid JSON: {ex.msg}") from ex
    if not isinstance(data, dict) or data.get("schema") != 1: raise LauncherError(f"{CONTEXT_ENV} has unsupported schema")
    kind = data.get("kind"); project = Path(data.get("project", "")).resolve()
    if kind not in ("native", "flatpak") or not project.is_dir(): raise LauncherError(f"{CONTEXT_ENV} has invalid kind or project")
    config = data.get("config")
    return Launcher(kind, _checked_strings(data.get("command"), f"{CONTEXT_ENV}.command"),
        str(data.get("source", CONTEXT_ENV)), project, None if config is None else Path(config),
        data.get("profile"), _server_defaults(data.get("server"), f"{CONTEXT_ENV}.server"))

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
    server = _server_defaults(settings.get("server"), f"profile {selected_profile!r}.server",
                              None if settings_path is None else settings_path.parent)
    explicit = environment.get("ISABELLE") if config is None and profile is None else None
    if explicit is not None:
        command = _checked_strings(explicit, "ISABELLE"); executable = shutil.which(command[0], path=environment.get("PATH"))
        return Launcher("native", (executable or command[0], *command[1:]), "ISABELLE",
                        selected_project, settings_path, selected_profile, server)
    installation = settings.get("installation", ["isabelle"])
    if isinstance(installation, dict):
        unknown = set(installation) - {"kind", "command", "app_id", "branch"}
        if unknown: raise LauncherError(
            f"flatpak installation has unknown keys: {', '.join(sorted(unknown))}")
        if installation.get("kind") != "flatpak" or not isinstance(installation.get("app_id"), str):
            raise LauncherError("flatpak installation requires kind='flatpak' and app_id")
        prefix = _checked_strings(installation.get("command", ["flatpak", "run", "--command=isabelle"]), "flatpak command")
        branch = installation.get("branch")
        if branch is not None:
            if not isinstance(branch, str) or not branch or "\0" in branch:
                raise LauncherError("flatpak branch must be a non-empty string without NUL bytes")
            prefix = (*prefix, f"--branch={branch}")
        return Launcher("flatpak", (*prefix, installation["app_id"]), f"profile {selected_profile}",
                        selected_project, settings_path, selected_profile, server)
    command = _checked_strings(installation, "profile installation"); executable = shutil.which(command[0], path=environment.get("PATH"))
    return Launcher("native", (executable or command[0], *command[1:]),
                    f"profile {selected_profile}" if selected_profile else "PATH", selected_project,
                    settings_path, selected_profile, server)

def project_invocation(arguments: Sequence[str], environment: Mapping[str, str] | None = None,
                       *, project: Path | None = None) -> Invocation:
    launcher = resolve_launcher(environment, project=project)
    child = launcher.child_environment(environment)
    return Invocation((str(launcher.project / "tools" / "isabelle"), "--project",
                       str(launcher.project), "--", *arguments), child)
