"""Internal checkout-private Isabelle state used by :mod:`tools.isabelle`."""
from __future__ import annotations

from contextlib import contextmanager
import fcntl
import hashlib
import json
import os
from pathlib import Path
import shutil
import shlex
import stat
import subprocess
import sys
import tempfile

if __package__ in (None, ""):
    sys.path.insert(0, str(Path(__file__).resolve().parents[1]))
from tools.isabelle_launcher import Launcher


class WorktreeError(RuntimeError):
    pass


def real_dir(path: Path, label: str) -> Path:
    try:
        mode = path.lstat().st_mode
    except FileNotFoundError as ex:
        raise WorktreeError(f"{label} does not exist: {path}") from ex
    if stat.S_ISLNK(mode) or not stat.S_ISDIR(mode):
        raise WorktreeError(f"{label} must be a real directory: {path}")
    resolved = path.resolve()
    if any(char in str(resolved) for char in ("\n", "\r", "\0")):
        raise WorktreeError(f"{label} cannot contain line separators")
    return resolved


def checkout(path: Path) -> Path:
    path = real_dir(path, "worktree")
    result = subprocess.run(
        ["git", "-C", str(path), "rev-parse", "--show-toplevel"],
        text=True, capture_output=True, check=False,
    )
    if result.returncode or Path(result.stdout.strip()).resolve() != path:
        raise WorktreeError(f"--worktree must name a Git checkout root: {path}")
    return path


def invoke(launcher: Launcher, args: list[str], *, environment=None, cwd=None) -> str:
    invocation = launcher.invocation(args, environment)
    result = subprocess.run(
        invocation.argv, text=True, capture_output=True,
        env=invocation.environment, cwd=cwd, timeout=180, check=False,
    )
    if result.returncode:
        detail = (result.stdout + result.stderr).strip()
        raise WorktreeError(f"Isabelle {args[0]} failed (exit {result.returncode}): {detail}")
    return result.stdout


def atomic_text(path: Path, content: str) -> None:
    fd, name = tempfile.mkstemp(prefix=".write-", dir=path.parent)
    try:
        with os.fdopen(fd, "w") as handle:
            handle.write(content)
        os.replace(name, path)
    finally:
        if os.path.exists(name):
            os.unlink(name)


class State:
    def __init__(self, worktree: Path, launcher: Launcher, components=(), roots=(), base_heaps=None):
        self.worktree = worktree
        self.launcher = launcher
        self.base_heaps = base_heaps
        self.state = worktree / ".isabelle-worktree"
        self.lock = worktree / ".isabelle-worktree.lock"
        library = invoke(launcher, ["getenv", "-b", "ISABELLE_MCP_LIBRARY_HOME"], cwd=worktree).strip()
        if not library:
            raise WorktreeError("register the external tool library first: tools/isabelle --profile PROFILE "
                                "--installation -- components -u /absolute/path/to/isabelle-tool-library")
        self.library = real_dir(Path(library), "registered tool library")
        if self.library.is_relative_to(worktree.resolve()):
            raise WorktreeError("registered tool library must be outside the server checkout")
        self.components = [real_dir(p, "component") for p in (self.library, worktree / "mcp", worktree / "mcp_test", *components)]
        self.roots = [real_dir(p, "session root") for p in roots]
        if len(set(self.components)) != len(self.components):
            raise WorktreeError("duplicate component path")
        self.identifier = "mcp-wt-" + hashlib.sha256(str(worktree).encode()).hexdigest()[:16]
        self.user = self.state / "user"
        self.home = self.user / ".isabelle" / self.identifier
        self.selection = self.state / "base-heaps.json"
        self.owner = {"schema": 1, "worktree": str(worktree), "uid": os.getuid()}

    def check_owner(self) -> None:
        real_dir(self.state, "private state")
        owner = self.state / "owner.json"
        if self.state.stat().st_uid != os.getuid() or owner.is_symlink() or not owner.is_file():
            raise WorktreeError(f"refusing unowned state: {self.state}")
        if json.loads(owner.read_text()) != self.owner:
            raise WorktreeError(f"refusing mismatched state: {self.state}")

    @contextmanager
    def locked(self, *, wait: bool = False, shared: bool = False, initialize: bool = True):
        fd = os.open(self.lock, os.O_CREAT | os.O_RDWR | os.O_NOFOLLOW, 0o600)
        try:
            info = os.fstat(fd)
            if not stat.S_ISREG(info.st_mode) or info.st_uid != os.getuid():
                raise WorktreeError(f"refusing invalid private-state lock: {self.lock}")
            try:
                flags = fcntl.LOCK_SH if shared else fcntl.LOCK_EX
                if not wait: flags |= fcntl.LOCK_NB
                fcntl.flock(fd, flags)
            except BlockingIOError as ex:
                raise WorktreeError(f"private state is in use: {self.state}") from ex
            if not self.state.exists() and not self.state.is_symlink():
                if not initialize:
                    yield fd
                    return
                self.state.mkdir(mode=0o700)
                atomic_text(self.state / "owner.json", json.dumps(self.owner) + "\n")
            self.check_owner()
            yield fd
        finally:
            os.close(fd)

    def prepared(self) -> bool:
        if not self.state.is_dir() or self.state.is_symlink(): return False
        try:
            self.check_owner(); self.check_tree()
            if (self.home / "etc" / "components").read_text() != "".join(
                    str(path) + "\n" for path in self.components): return False
            if (self.home / "ROOTS").read_text() != "".join(
                    str(path) + "\n" for path in self.roots): return False
            base_heaps = self.saved_selection(self.installation())
            return (base_heaps is not None and
                    (self.home / "etc" / "settings").read_text() == self.settings(base_heaps))
        except (OSError, ValueError, json.JSONDecodeError, WorktreeError):
            return False

    @contextmanager
    def prepared_lock(self):
        while True:
            with self.locked(wait=True, shared=True, initialize=False) as fd:
                if self.prepared():
                    yield fd
                    return
            exclusive = self.locked(wait=False)
            try: fd = exclusive.__enter__()
            except WorktreeError as ex:
                if "private state is in use" not in str(ex): raise
                continue
            try:
                if not self.prepared(): self.setup()
                fcntl.flock(fd, fcntl.LOCK_SH)
                yield fd
                return
            finally:
                exclusive.__exit__(None, None, None)

    def check_tree(self) -> None:
        # Never follow a replaced ancestor when refreshing configuration.
        for path in (self.user, self.user / ".isabelle", self.home, self.home / "etc", self.home / "heaps"):
            if path.exists() or path.is_symlink():
                real_dir(path, "private state directory")
        for path in (self.home / "etc" / "components", self.home / "ROOTS", self.home / "etc" / "preferences", self.home / "etc" / "settings", self.selection):
            if path.is_symlink():
                raise WorktreeError(f"refusing symlinked state file: {path}")

    def environment(self) -> dict[str, str]:
        environment = self.launcher.child_environment()
        environment.update(USER_HOME=str(self.user), ISABELLE_IDENTIFIER=self.identifier)
        return environment

    def catalogs(self) -> None:
        atomic_text(self.home / "etc" / "components", "".join(str(p) + "\n" for p in self.components))
        atomic_text(self.home / "ROOTS", "".join(str(p) + "\n" for p in self.roots))

    @staticmethod
    def settings(base_heaps: str) -> str:
        return ("ISABELLE_HEAPS_SYSTEM=" + shlex.quote(base_heaps) + "\n" +
                'ISABELLE_JAVA_SYSTEM_OPTIONS="${ISABELLE_JAVA_SYSTEM_OPTIONS:-} '
                '-XX:+PerfDisableSharedMem"\n')

    def installation(self) -> dict[str, object]:
        """Read the selected Isabelle's roots before changing private settings."""
        values = {}
        for name in ("ISABELLE_HEAPS", "ISABELLE_HEAPS_SYSTEM", "ISABELLE_HOME", "ML_SYSTEM", "ISABELLE_IDENTIFIER"):
            values[name] = invoke(self.launcher, ["getenv", "-b", name], cwd=self.worktree).strip()
        return {"kind": self.launcher.kind, "command": list(self.launcher.command), **values}

    def saved_selection(self, installation: dict[str, object]) -> str | None:
        if not self.selection.exists():
            return None
        if self.selection.is_symlink() or not self.selection.is_file():
            raise WorktreeError(f"refusing invalid base heap selection: {self.selection}")
        saved = json.loads(self.selection.read_text())
        if (not isinstance(saved, dict) or saved.get("schema") != 1 or
                not isinstance(saved.get("root"), str)):
            raise WorktreeError(f"invalid base heap selection: {self.selection}")
        # A selection only describes the Isabelle installation that validated it.
        return saved["root"] if saved.get("installation") == installation else None

    def candidates(self, installation: dict[str, object]) -> list[str]:
        if self.base_heaps is not None:
            return [self.base_heaps]
        saved = self.saved_selection(installation)
        if saved is not None:
            return [saved]
        roots = [installation["ISABELLE_HEAPS"], installation["ISABELLE_HEAPS_SYSTEM"]]
        return list(dict.fromkeys(root for root in roots if isinstance(root, str) and root))

    def configure(self, base_heaps: str) -> None:
        self.check_tree()
        (self.home / "etc").mkdir(parents=True, exist_ok=True)
        (self.home / "heaps").mkdir(exist_ok=True)
        self.catalogs()
        atomic_text(self.home / "etc" / "settings", self.settings(base_heaps))
        # Keep all mutable build output in this checkout. Isabelle's Store
        # chooses compatible system heaps and validates their build metadata.
        atomic_text(self.home / "etc" / "preferences", "system_heaps = false\n")
        # Verify that the adapter propagated the state settings, before any
        # Scala/bootstrap command could use the wrong component catalog.
        reported = invoke(self.launcher, ["getenv", "-b", "ISABELLE_HOME_USER"], environment=self.environment()).strip()
        if reported != str(self.home):
            raise WorktreeError(f"launcher did not forward private state: expected {self.home}, got {reported}")

    def setup(self) -> None:
        self.check_tree()
        installation = self.installation()
        candidates = self.candidates(installation)
        if not candidates:
            raise WorktreeError("selected Isabelle did not report a base heap root")
        print("checking base heaps without rebuilding them (Isabelle may compile configured Scala components)", file=sys.stderr)
        failures = []
        for base_heaps in candidates:
            print(f"checking base heap root: {base_heaps}", file=sys.stderr)
            self.configure(base_heaps)
            try:
                invoke(self.launcher, ["build", "-n", "-b", "Pure", "HOL"], environment=self.environment(), cwd=self.worktree)
            except WorktreeError as ex:
                failures.append(f"{base_heaps}: {ex}")
                print(f"base heap root failed: {base_heaps}: {ex}", file=sys.stderr)
                continue
            atomic_text(self.selection, json.dumps({"schema": 1, "root": base_heaps, "installation": installation}, sort_keys=True) + "\n")
            print(f"private Isabelle state ready: {self.home}", file=sys.stderr)
            return
        raise WorktreeError("no usable base heaps: " + "; ".join(failures))

    def teardown(self) -> None:
        self.check_owner()
        shutil.rmtree(self.state)
