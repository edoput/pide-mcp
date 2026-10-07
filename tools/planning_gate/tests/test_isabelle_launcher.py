from __future__ import annotations

import json
import os
from pathlib import Path
import subprocess
import sys

import pytest

from tools.isabelle_launcher import (
    CONTEXT_ENV, LauncherError, project_invocation, resolve_launcher,
)


def project(tmp_path: Path, settings: str) -> Path:
    root = tmp_path / "checkout"
    root.mkdir(parents=True)
    (root / ".git").mkdir()
    (root / "tools").mkdir()
    (root / "isabelle_settings.py").write_text(settings)
    return root


SETTINGS = '''
DEFAULT_PROFILE = "desktop"
PROFILES = {
  "desktop": {"installation": {"kind": "flatpak", "app_id": "app.desktop"}},
  "native": {"installation": ["native-isabelle", "--fixed"]},
  "codex": {"installation": {"kind": "flatpak",
    "command": ["host-spawn", "--no-pty", "flatpak", "run", "--command=isabelle"],
    "app_id": "app.codex"}, "defaults": {"mcp_server": ["-s", "MCP-Tools"]}},
}
'''


def test_named_profiles_select_native_desktop_and_codex_routes(tmp_path: Path) -> None:
    root = project(tmp_path, SETTINGS)
    assert resolve_launcher({}, project=root).command[-1] == "app.desktop"
    assert resolve_launcher({}, project=root, profile="native").command == ("native-isabelle", "--fixed")
    codex = resolve_launcher({}, project=root, profile="codex")
    assert codex.command == ("host-spawn", "--no-pty", "flatpak", "run", "--command=isabelle", "app.codex")


def test_flatpak_env_is_forwarded_dynamically_after_private_state_exists(tmp_path: Path) -> None:
    root = project(tmp_path, SETTINGS)
    launcher = resolve_launcher({}, project=root, profile="codex")
    invocation = launcher.invocation(["mcp_server", "-T", "Root"], {
        "USER_HOME": "/state/user", "ISABELLE_IDENTIFIER": "checkout-id",
        "ISABELLE_MCP_PAYLOAD_ARTIFACT": "/state/payload",
    })
    assert invocation.argv == (
        "host-spawn", "--no-pty", "flatpak", "run", "--command=isabelle",
        "--env=USER_HOME=/state/user", "--env=ISABELLE_IDENTIFIER=checkout-id",
        "--env=ISABELLE_MCP_PAYLOAD_ARTIFACT=/state/payload", "app.codex",
        "mcp_server", "-s", "MCP-Tools", "-T", "Root",
    )


def test_parent_child_context_keeps_project_profile_and_defaults(tmp_path: Path) -> None:
    root = project(tmp_path, SETTINGS)
    parent = resolve_launcher({}, project=root, profile="codex")
    child = resolve_launcher(parent.child_environment({}))
    assert child == parent
    invocation = project_invocation(("mcp_server",), parent.child_environment({}), project=root)
    assert invocation.argv[:3] == (str(root / "tools/isabelle"), "--project", str(root))
    assert json.loads(invocation.environment[CONTEXT_ENV])["profile"] == "codex"


def test_two_worktrees_never_share_derived_project_context(tmp_path: Path) -> None:
    first = project(tmp_path / "one", SETTINGS)
    second = project(tmp_path / "two", SETTINGS)
    assert resolve_launcher({}, project=first).project == first
    assert resolve_launcher({}, project=second).project == second
    with pytest.raises(LauncherError, match="conflicts"):
        resolve_launcher(resolve_launcher({}, project=first).child_environment({}), project=second)


def test_explicit_isabelle_is_the_single_no_profile_override(tmp_path: Path) -> None:
    root = project(tmp_path, SETTINGS)
    launcher = resolve_launcher({"ISABELLE": '"/tmp/a path/isabelle" --flag'}, project=root)
    assert launcher.command == ("/tmp/a path/isabelle", "--flag")
    assert launcher.source == "ISABELLE"
    assert resolve_launcher({"ISABELLE": "ignored"}, project=root, profile="native").profile == "native"


@pytest.mark.parametrize("value", ("", "'unterminated", "isabelle \u0000bad"))
def test_invalid_explicit_launcher_fails_without_fallback(tmp_path: Path, value: str) -> None:
    root = project(tmp_path, SETTINGS)
    with pytest.raises(LauncherError): resolve_launcher({"ISABELLE": value}, project=root)


def test_malformed_inherited_context_is_rejected() -> None:
    with pytest.raises(LauncherError): resolve_launcher({CONTEXT_ENV: "{}"})


def test_diagnostic_entrypoint_is_nonmutating_and_propagates_exit(tmp_path: Path) -> None:
    root = Path(__file__).resolve().parents[3]
    fake = tmp_path / "isabelle"
    fake.write_text(f"#!{sys.executable}\nimport sys\nprint(sys.argv[1])\nraise SystemExit(7)\n")
    fake.chmod(0o755)
    state_existed = (root / ".isabelle-worktree").exists()
    result = subprocess.run(
        [str(root / "tools/isabelle"), "--project", str(root), "version"],
        env=dict(os.environ, ISABELLE=str(fake)), text=True, capture_output=True,
    )
    assert result.returncode == 7
    assert result.stdout.strip() == "version"
    assert (root / ".isabelle-worktree").exists() == state_existed
