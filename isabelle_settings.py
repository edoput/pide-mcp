"""Named installations; checkout and state paths are derived at runtime.

A flatpak profile names the Isabelle version as a flatpak branch.  List the
installed branches with: flatpak list --app --columns=application,branch
"""

DEFAULT_PROFILE = "desktop"
SERVER = {
    "session": "MCP-HOL",
    "theory": "MCP-HOL.MCP",
    "directories": ["mcp/Tools"],
}
HOST_SPAWN = ["/usr/bin/host-spawn", "--no-pty", "flatpak", "run", "--command=isabelle"]


def flatpak(branch, **installation):
    return {
        "installation": {
            "kind": "flatpak",
            "app_id": "de.tum.in.isabelle.Isabelle",
            "branch": branch,
            **installation,
        },
        "server": SERVER,
    }


PROFILES = {
    "native": {"installation": ["isabelle"], "server": SERVER},
    "desktop": flatpak("2025-2"),
    "desktop-2025-2": flatpak("2025-2"),
    "desktop-2026": flatpak("2026"),
    "codex": flatpak("2025-2", command=HOST_SPAWN),
    "codex-2025-2": flatpak("2025-2", command=HOST_SPAWN),
    "codex-2026": flatpak("2026", command=HOST_SPAWN),
}
