"""Named installations; checkout and state paths are derived at runtime."""

DEFAULT_PROFILE = "desktop"
SERVER = {
    "session": "MCP-HOL",
    "theory": "MCP-HOL.MCP",
    "directories": ["mcp/Tools"],
}
PROFILES = {
    "native": {"installation": ["isabelle"], "server": SERVER},
    "desktop": {
        "installation": {
            "kind": "flatpak",
            "app_id": "de.tum.in.isabelle.Isabelle",
        },
        "server": SERVER,
    },
    "codex": {
        "installation": {
            "kind": "flatpak",
            "command": [
                "/usr/bin/host-spawn", "--no-pty", "flatpak", "run",
                "--command=isabelle",
            ],
            "app_id": "de.tum.in.isabelle.Isabelle",
        },
        "server": SERVER,
    },
}
