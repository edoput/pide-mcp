from __future__ import annotations

import json
import os
from pathlib import Path
import runpy
import subprocess
import sys
import time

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
    "app_id": "app.codex"}, "server": {"session": "MCP-Tools",
    "theory": "MCP_Tools", "directories": ["mcp/Tools"], "options": ["-v"]}},
}
'''


def test_named_profiles_select_native_desktop_and_codex_routes(tmp_path: Path) -> None:
    root = project(tmp_path, SETTINGS)
    assert resolve_launcher({}, project=root).command[-1] == "app.desktop"
    assert resolve_launcher({}, project=root, profile="native").command == ("native-isabelle", "--fixed")
    codex = resolve_launcher({}, project=root, profile="codex")
    assert codex.command == ("host-spawn", "--no-pty", "flatpak", "run", "--command=isabelle", "app.codex")


def test_flatpak_branch_is_passed_before_the_application(tmp_path: Path) -> None:
    root = project(tmp_path, SETTINGS.replace(
        '"app_id": "app.desktop"', '"app_id": "app.desktop", "branch": "2026"'))
    assert resolve_launcher({}, project=root).command == (
        "flatpak", "run", "--command=isabelle", "--branch=2026", "app.desktop")


def test_flatpak_env_is_forwarded_dynamically_after_private_state_exists(tmp_path: Path) -> None:
    root = project(tmp_path, SETTINGS)
    launcher = resolve_launcher({}, project=root, profile="codex")
    invocation = launcher.invocation(["mcp_server", "-s", "Root", "-T", "Root.Root"], {
        "USER_HOME": "/state/user", "ISABELLE_IDENTIFIER": "checkout-id",
        "ISABELLE_MCP_PAYLOAD_ARTIFACT": "/state/payload",
    })
    assert invocation.argv == (
        "host-spawn", "--no-pty", "flatpak", "run", "--command=isabelle",
        "--env=USER_HOME=/state/user", "--env=ISABELLE_IDENTIFIER=checkout-id",
        "--env=ISABELLE_MCP_PAYLOAD_ARTIFACT=/state/payload", "app.codex",
        "mcp_server", "-d", str(root / "mcp/Tools"), "-v", "-s", "Root", "-T", "Root.Root",
    )


def test_server_target_defaults_are_paired_and_explicit_pair_replaces_them(tmp_path: Path) -> None:
    root = project(tmp_path, SETTINGS)
    launcher = resolve_launcher({}, project=root, profile="codex")
    default = launcher.invocation(["mcp_server", "-x", "value"], {})
    assert default.argv[-10:] == ("mcp_server", "-d", str(root / "mcp/Tools"), "-v", "-s",
                                  "MCP-Tools", "-T", "MCP_Tools", "-x", "value")
    explicit = launcher.invocation(
        ["mcp_server", "-d", "/other/sessions", "-s", "Other", "-T", "Other.Root"], {})
    assert explicit.argv[-8:] == (
        "mcp_server", "-v", "-d", "/other/sessions", "-s", "Other", "-T", "Other.Root")
    with pytest.raises(LauncherError, match="together"):
        launcher.invocation(["mcp_server", "-s", "Other"], {})


def test_server_profile_rejects_unpaired_target(tmp_path: Path) -> None:
    root = project(tmp_path, '''
DEFAULT_PROFILE = "native"
PROFILES = {"native": {"installation": ["isabelle"],
  "server": {"session": "MCP-HOL"}}}
''')
    with pytest.raises(LauncherError, match="session and theory together"):
        resolve_launcher({}, project=root)


def test_server_directories_are_relative_to_the_selected_settings_file(tmp_path: Path) -> None:
    root = project(tmp_path, SETTINGS)
    external = tmp_path / "configuration" / "profiles.py"
    external.parent.mkdir()
    external.write_text('''
DEFAULT_PROFILE = "native"
PROFILES = {"native": {"installation": ["isabelle"],
  "server": {"session": "MCP-HOL", "theory": "MCP-HOL.MCP",
             "directories": ["sessions"]}}}
''')
    launcher = resolve_launcher({}, project=root, config=external)
    invocation = launcher.invocation(["mcp_server"], {})
    assert invocation.argv[-7:] == (
        "mcp_server", "-d", str(external.parent / "sessions"),
        "-s", "MCP-HOL", "-T", "MCP-HOL.MCP")


def test_parent_child_context_keeps_project_profile_and_defaults(tmp_path: Path) -> None:
    root = project(tmp_path, SETTINGS)
    parent = resolve_launcher({}, project=root, profile="codex")
    child = resolve_launcher(parent.child_environment({}))
    assert child == parent
    invocation = project_invocation(("mcp_server",), parent.child_environment({}), project=root)
    assert invocation.argv[:4] == (str(root / "tools/isabelle"), "--project", str(root), "--")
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
    fake.write_text(f"#!{sys.executable}\nimport json,sys\nprint(json.dumps(sys.argv[1:]))\nraise SystemExit(7)\n")
    fake.chmod(0o755)
    state_existed = (root / ".isabelle-worktree").exists()
    environment = dict(os.environ, ISABELLE=str(fake))
    environment.pop(CONTEXT_ENV, None)
    result = subprocess.run(
        [str(root / "tools/isabelle"), "--project", str(root), "--", "version",
         "--profile", "belongs-to-isabelle", "--help", "-x"],
        cwd=tmp_path, env=environment,
        text=True, capture_output=True,
    )
    assert result.returncode == 7
    assert json.loads(result.stdout) == [
        "version", "--profile", "belongs-to-isabelle", "--help", "-x"]
    assert (root / ".isabelle-worktree").exists() == state_existed


def test_required_separator_preserves_every_isabelle_argument() -> None:
    root = Path(__file__).resolve().parents[3]
    parse = runpy.run_path(str(root / "tools/isabelle"))["parse_launcher_args"]
    options, arguments = parse([
        "--profile", "codex", "--", "build", "--help", "--project", "session-argument", "-x"])
    assert options.profile == "codex"
    assert arguments == ["build", "--help", "--project", "session-argument", "-x"]


def test_missing_command_separator_is_actionable() -> None:
    root = Path(__file__).resolve().parents[3]
    result = subprocess.run(
        [str(root / "tools/isabelle"), "--profile", "codex", "version"],
        text=True, capture_output=True,
    )
    assert result.returncode == 2
    assert "missing required '--'" in result.stderr


def test_inspect_reports_expected_and_actual_without_preparing_state(tmp_path: Path) -> None:
    repository = Path(__file__).resolve().parents[3]
    checkout = tmp_path / "inspect-project"
    (checkout / "mcp").mkdir(parents=True)
    (checkout / "mcp_test").mkdir()
    (checkout / "document").mkdir()
    library = tmp_path / "external library"
    library.mkdir()
    subprocess.run(["git", "init", "-q", str(checkout)], check=True)
    fake = tmp_path / "inspect-isabelle"
    fake.write_text(
        f"#!{sys.executable}\n"
        "import os,sys\n"
        "if sys.argv[1] == 'version': print('Fixture2025')\n"
        "elif sys.argv[1] == 'getenv':\n"
        " key=sys.argv[3]; print({'ISABELLE_HOME':'/install',"
        "'ISABELLE_HOME_USER':os.environ.get('USER_HOME','/user')+'/.isabelle/'+os.environ.get('ISABELLE_IDENTIFIER','fixture'),"
        f"'ISABELLE_MCP_LIBRARY_HOME':{str(library)!r},"
        "'ISABELLE_HEAPS':'/user-heaps','ISABELLE_HEAPS_SYSTEM':'/system-heaps'}.get(key,''))\n"
    )
    fake.chmod(0o755)
    environment = dict(os.environ, ISABELLE=str(fake))
    environment.pop(CONTEXT_ENV, None)
    result = subprocess.run(
        [str(repository / "tools/isabelle"), "--project", str(checkout), "--inspect"],
        env=environment, text=True, capture_output=True,
    )
    assert result.returncode == 0, result.stderr
    report = json.loads(result.stdout)
    assert report["version"] == "Fixture2025"
    assert report["private_state_prepared"] is False
    assert report["actual"]["ISABELLE_HOME_USER"] == report["expected"]["ISABELLE_HOME_USER"]
    assert set(report["mismatches"]) == {"ISABELLE_MCP_HOME", "ISABELLE_MCP_TEST_HOME"}
    assert not (checkout / ".isabelle-worktree").exists()


def test_launcher_sigterm_reaps_the_forwarded_child_group(tmp_path: Path) -> None:
    root = Path(__file__).resolve().parents[3]
    child_pid = tmp_path / "child.pid"
    fake = tmp_path / "isabelle"
    fake.write_text(
        f"#!{sys.executable}\n"
        "import os,subprocess\n"
        "child=subprocess.Popen(['sleep','60'])\n"
        "open(os.environ['CHILD_PID'],'w').write(str(child.pid))\n"
        "raise SystemExit(child.wait())\n"
    )
    fake.chmod(0o755)
    environment = dict(os.environ, ISABELLE=str(fake), CHILD_PID=str(child_pid))
    environment.pop(CONTEXT_ENV, None)
    wrapper = subprocess.Popen(
        [str(root / "tools/isabelle"), "--project", str(root), "--", "version"],
        env=environment,
    )
    deadline = time.monotonic() + 5
    while not child_pid.exists() and time.monotonic() < deadline: time.sleep(0.01)
    assert child_pid.exists()
    child = int(child_pid.read_text())
    wrapper.terminate()
    assert wrapper.wait(timeout=5) == 143
    deadline = time.monotonic() + 5
    while Path(f"/proc/{child}").exists() and time.monotonic() < deadline: time.sleep(0.01)
    assert not Path(f"/proc/{child}").exists()


def test_installation_components_command_does_not_prepare_checkout(tmp_path):
    repository = Path(__file__).resolve().parents[3]
    checkout = tmp_path / 'unprepared'
    checkout.mkdir()
    subprocess.run(['git', 'init', '-q', str(checkout)], check=True)
    fake = tmp_path / 'isabelle'
    fake.write_text(f'#!{sys.executable}\nimport json,sys\nprint(json.dumps(sys.argv[1:]))\n')
    fake.chmod(0o755)
    environment = dict(os.environ, ISABELLE=str(fake))
    environment.pop(CONTEXT_ENV, None)
    result = subprocess.run(
        [str(repository / 'tools/isabelle'), '--project', str(checkout), '--installation',
         '--', 'components', '-u', '/external/library'], env=environment, text=True, capture_output=True)
    assert result.returncode == 0, result.stderr
    assert json.loads(result.stdout) == ['components', '-u', '/external/library']
    assert not (checkout / '.isabelle-worktree').exists()
