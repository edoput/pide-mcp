"""Named installations; checkout and state paths are derived at runtime."""

DEFAULT_PROFILE = "desktop"
PROFILES = {
    "native": {"installation": ["isabelle"]},
    "desktop": {
        "installation": {
            "kind": "flatpak",
            "app_id": "de.tum.in.isabelle.Isabelle",
        },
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
    },
}
