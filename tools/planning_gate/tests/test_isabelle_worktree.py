from __future__ import annotations
import json
from pathlib import Path
import shlex
import subprocess
import threading

import pytest

from tools.isabelle_launcher import Launcher
from tools.isabelle_worktree import GENERATED_HEADER, GENERATED_NOTICE, State, WorktreeError


@pytest.fixture
def environment(tmp_path):
    worktree = tmp_path / 'checkout with spaces'
    (worktree / 'mcp').mkdir(parents=True)
    (worktree / 'mcp_test').mkdir()
    (worktree / 'document').mkdir()
    library = tmp_path / 'external library'
    library.mkdir()
    subprocess.run(['git', 'init', '-q', str(worktree)], check=True)
    system = tmp_path / 'system heaps'
    user = tmp_path / 'user heaps'
    user.mkdir()
    base = system / 'polyml-fixture_platform'
    (base / 'log').mkdir(parents=True)
    for name in ('Pure', 'HOL', 'log/Pure.db', 'log/HOL.db'):
        (base / name).write_text('seed ' + name)
    poly = tmp_path / 'poly' / 'platform'
    poly.mkdir(parents=True)
    (poly / 'poly').write_text('runtime one')
    fake = tmp_path / 'isabelle'
    fake.write_text('''#!/usr/bin/env bash
set -eu
export ISABELLE_HOME='fixture-installation'
export ML_SYSTEM=polyml-fixture
export ISABELLE_HEAPS=''' + shlex.quote(str(user)) + '''
export ISABELLE_HEAPS_SYSTEM=''' + shlex.quote(str(system)) + '''
export POLYML_HOME=''' + shlex.quote(str(poly.parent)) + '''
export ISABELLE_IDENTIFIER=${ISABELLE_IDENTIFIER:-fixture}
case $1 in
  env) shift; exec env "$@" ;;
  version) echo Fixture ;;
  getenv)
    case $3 in
      ISABELLE_MCP_LIBRARY_HOME) printf '%s\\n' ''' + shlex.quote(str(library)) + ''' ;;
      ISABELLE_HEAPS) printf '%s\\n' "$ISABELLE_HEAPS" ;;
      ISABELLE_HEAPS_SYSTEM) printf '%s\\n' "$ISABELLE_HEAPS_SYSTEM" ;;
      ISABELLE_HOME) printf '%s\\n' "$ISABELLE_HOME" ;;
      ML_SYSTEM) printf '%s\\n' "$ML_SYSTEM" ;;
      ISABELLE_IDENTIFIER) printf '%s\\n' "$ISABELLE_IDENTIFIER" ;;
      ISABELLE_HOME_USER) printf '%s\\n' "$USER_HOME/.isabelle/$ISABELLE_IDENTIFIER" ;;
      *) exit 8 ;;
    esac ;;
  build)
    settings="$USER_HOME/.isabelle/$ISABELLE_IDENTIFIER/etc/settings"
    . "$settings"
    root="$ISABELLE_HEAPS_SYSTEM"
    [[ ! -e "$root/fail-check" ]] ;;
  *) exit 9 ;;
esac
''')
    fake.chmod(0o755)
    return worktree, Launcher('native', (str(fake),), 'fixture', worktree), user, base, poly


def test_setup_registers_external_library_and_checkout_components_without_copying_heaps(environment):
    worktree, launcher, user, base, _ = environment
    state = State(worktree, launcher)
    before = {p: p.read_bytes() for p in base.rglob('*') if p.is_file()}
    with state.locked():
        state.setup()
        assert (state.home / 'etc/components').read_text().removeprefix(GENERATED_HEADER).splitlines() == [
            str(worktree.parent / 'external library'), str(worktree / 'document'),
            str(worktree / 'mcp'), str(worktree / 'mcp_test')]
        assert list((state.home / 'heaps').iterdir()) == []
        assert (state.home / 'etc/preferences').read_text() == (
            '(* ' + GENERATED_NOTICE.rstrip() + ' *)\nsystem_heaps = false\n')
    assert all(p.read_bytes() == content for p, content in before.items())


def test_native_heap_validation_failure_is_propagated(environment):
    worktree, launcher, user, base, _ = environment
    (user / 'fail-check').touch()
    (base.parent / 'fail-check').touch()
    state = State(worktree, launcher)
    with state.locked(), pytest.raises(WorktreeError, match='build failed'):
        state.setup()


def test_symlinked_state_ancestor_cannot_redirect_catalog_write(environment, tmp_path):
    worktree, launcher, _, _, _ = environment
    state = State(worktree, launcher)
    outside = tmp_path / 'outside'
    outside.mkdir()
    with state.locked():
        state.user.symlink_to(outside, target_is_directory=True)
        with pytest.raises(WorktreeError, match='real directory'):
            state.setup()
    assert not list(outside.iterdir())


def test_another_owner_cannot_teardown_state(environment):
    worktree, launcher, _, _, _ = environment
    state = State(worktree, launcher)
    with state.locked():
        (state.state / 'owner.json').write_text(json.dumps({'worktree': '/other'}))
        with pytest.raises(WorktreeError, match='mismatched'):
            state.teardown()


def test_symlinked_preferences_cannot_redirect_write(environment, tmp_path):
    worktree, launcher, _, _, _ = environment
    state = State(worktree, launcher)
    outside = tmp_path / 'preferences'
    outside.write_text('untouched')
    with state.locked():
        (state.home / 'etc').mkdir(parents=True)
        (state.home / 'etc/preferences').symlink_to(outside)
        with pytest.raises(WorktreeError, match='symlinked'):
            state.setup()
    assert outside.read_text() == 'untouched'


def test_explicit_base_root_is_quoted_as_data(environment):
    worktree, launcher, _, _, _ = environment
    base_root = "/installation/base heaps/$(literal)"
    state = State(worktree, launcher, base_heaps=base_root)
    with state.locked():
        state.setup()
        settings = (state.home / 'etc/settings').read_text().removeprefix(GENERATED_HEADER).splitlines()
        assert shlex.split(settings[0]) == ['ISABELLE_HEAPS_SYSTEM=' + base_root]
        assert settings[1].endswith('-XX:+PerfDisableSharedMem"')


def test_automatic_selection_falls_back_from_user_to_system_root(environment):
    worktree, launcher, user, base, _ = environment
    (user / 'fail-check').touch()
    state = State(worktree, launcher)
    with state.locked():
        state.setup()
        assert json.loads(state.selection.read_text())['root'] == str(base.parent)


def test_explicit_base_root_does_not_fall_back_to_installation_roots(environment):
    worktree, launcher, user, _, _ = environment
    explicit = user / 'explicit'
    explicit.mkdir()
    (explicit / 'fail-check').touch()
    state = State(worktree, launcher, base_heaps=str(explicit))
    with state.locked(), pytest.raises(WorktreeError, match='no usable base heaps'):
        state.setup()
    assert not state.selection.exists()


def test_saved_root_is_reused_and_failure_does_not_fall_back(environment):
    worktree, launcher, user, _, _ = environment
    state = State(worktree, launcher)
    with state.locked():
        state.setup()
        (user / 'fail-check').touch()
        with pytest.raises(WorktreeError, match=str(user)):
            state.setup()
        assert json.loads(state.selection.read_text())['root'] == str(user)


def test_symlinked_saved_selection_is_rejected(environment, tmp_path):
    worktree, launcher, _, _, _ = environment
    state = State(worktree, launcher)
    outside = tmp_path / 'selection'
    outside.write_text('{}')
    with state.locked():
        state.selection.symlink_to(outside)
        with pytest.raises(WorktreeError, match='symlinked'):
            state.setup()
    assert outside.read_text() == '{}'


def test_changed_installation_invalidates_saved_root(environment):
    worktree, launcher, user, base, _ = environment
    state = State(worktree, launcher)
    with state.locked():
        state.setup()
        saved = json.loads(state.selection.read_text())
        saved['installation']['command'] = ['other-isabelle']
        state.selection.write_text(json.dumps(saved))
        (user / 'fail-check').touch()
        state.setup()
        assert json.loads(state.selection.read_text())['root'] == str(base.parent)


def test_first_use_is_serialized_by_stable_sibling_lock(environment):
    worktree, launcher, _, _, _ = environment
    states = [State(worktree, launcher), State(worktree, launcher)]
    barrier = threading.Barrier(2)
    failures = []
    def enter(state):
        try:
            barrier.wait()
            with state.locked(wait=True):
                assert state.state.is_dir()
        except BaseException as ex:
            failures.append(ex)
    threads = [threading.Thread(target=enter, args=(state,)) for state in states]
    for thread in threads: thread.start()
    for thread in threads: thread.join()
    assert failures == []
    assert states[0].lock.is_file()


def test_cleanup_lock_cannot_replace_live_shared_lock_inode(environment):
    worktree, launcher, _, _, _ = environment
    state = State(worktree, launcher)
    with state.locked(): state.setup()
    entered = threading.Event()
    release = threading.Event()
    def serve():
        with state.locked(wait=True, shared=True):
            entered.set()
            release.wait()
    thread = threading.Thread(target=serve)
    thread.start(); assert entered.wait(2)
    with pytest.raises(WorktreeError, match='in use'):
        with state.locked(wait=False): pass
    release.set(); thread.join()
    with state.locked(wait=True): state.teardown()
    assert state.lock.is_file()


def test_concurrent_commands_share_prepared_state_without_waiting_for_lifetime(environment):
    worktree, launcher, _, _, _ = environment
    barrier = threading.Barrier(2)
    entered = [threading.Event(), threading.Event()]
    release = threading.Event()
    failures = []
    def command(index):
        try:
            barrier.wait()
            with State(worktree, launcher).prepared_lock():
                entered[index].set()
                release.wait()
        except BaseException as ex:
            failures.append(ex)
            release.set()
    threads = [threading.Thread(target=command, args=(index,)) for index in range(2)]
    for thread in threads: thread.start()
    assert entered[0].wait(5) and entered[1].wait(5)
    release.set()
    for thread in threads: thread.join()
    assert failures == []

@pytest.mark.parametrize('registration', ['', 'internal'])
def test_missing_or_internal_library_has_no_bundled_fallback(environment, monkeypatch, registration):
    import tools.isabelle_worktree as module
    worktree, launcher, *_ = environment
    internal = worktree / 'mcp_library'
    internal.mkdir()
    original = module.invoke
    monkeypatch.setattr(module, 'invoke', lambda launcher, args, **kwargs:
        (str(internal) if registration else '') if args == ['getenv', '-b', 'ISABELLE_MCP_LIBRARY_HOME']
        else original(launcher, args, **kwargs))
    with pytest.raises(WorktreeError, match='register the external|outside the server'):
        State(worktree, launcher)


def test_changed_registration_refreshes_private_catalog(environment):
    worktree, launcher, *_ = environment
    first = State(worktree, launcher)
    with first.prepared_lock(): pass
    replacement = worktree.parent / 'replacement library'
    replacement.mkdir()
    fake = Path(launcher.command[0])
    fake.write_text(fake.read_text().replace(str(first.library), str(replacement)))
    second = State(worktree, launcher)
    with second.prepared_lock():
        registered = (second.home / 'etc/components').read_text().removeprefix(GENERATED_HEADER).splitlines()
        assert registered[0] == str(replacement)
        assert str(first.library) not in registered


def test_generated_notices_migrate_old_state_and_do_not_repeat_setup(environment, monkeypatch):
    worktree, launcher, *_ = environment
    state = State(worktree, launcher, roots=[worktree / 'mcp'])
    with state.prepared_lock(): pass
    # Reproduce state produced before notices were introduced.
    for name in ('etc/components', 'ROOTS', 'etc/settings'):
        path = state.home / name
        path.write_text(path.read_text().removeprefix(GENERATED_HEADER))
    for path in (state.state / 'owner.json', state.selection):
        saved = json.loads(path.read_text())
        saved.pop('_generated')
        path.write_text(json.dumps(saved))
    assert not state.prepared()
    with state.prepared_lock():
        assert state.prepared()
        for name in ('etc/components', 'ROOTS', 'etc/settings'):
            assert (state.home / name).read_text().startswith(GENERATED_HEADER)
        assert (state.home / 'etc/preferences').read_text().startswith(
            '(* ' + GENERATED_NOTICE.rstrip() + ' *)\n')
        for path in (state.state / 'owner.json', state.selection):
            assert json.loads(path.read_text())['_generated'] == GENERATED_NOTICE.strip()
        assert (state.home / 'ROOTS').read_text().removeprefix(GENERATED_HEADER) == str(worktree / 'mcp') + '\n'
    def unexpected_setup():
        pytest.fail('prepared notices must not trigger another setup')
    monkeypatch.setattr(state, 'setup', unexpected_setup)
    with state.prepared_lock(): pass


def test_manual_catalog_changes_are_regenerated_with_notice(environment):
    worktree, launcher, *_ = environment
    state = State(worktree, launcher)
    with state.prepared_lock(): pass
    components = state.home / 'etc/components'
    expected = components.read_text()
    components.write_text(expected + '/manually/registered/component\n')
    assert not state.prepared()
    with state.prepared_lock():
        assert components.read_text() == expected
        assert state.prepared()
