#!/usr/bin/env python3
"""Pre-release IP, binary, and privacy audit for the public GitHub repository.

Fails with exit code 1 if any copyrighted game binary/asset, compiled artifact,
private host path, internal infrastructure name, private LAN IP, or private key is found.
"""
import re
import sys
from pathlib import Path

REPO = Path(__file__).resolve().parent.parent

FORBIDDEN_EXTS = {
    ".exe", ".dll", ".so", ".apk", ".idsig", ".assets", ".resS", ".resource",
    ".bundle", ".pak", ".dxbc", ".keystore", ".jks", ".p12", ".pem", ".key",
    ".o", ".a", ".jpg", ".jpeg", ".png", ".webp", ".bmp", ".dds", ".wav",
    ".ogg", ".mp3", ".mp4", ".webm", ".bin",
}

FORBIDDEN_PATTERNS = [
    (re.compile(r"/mnt/cache|/mnt/user|/mnt/unraid|/srv/plum"), "internal mount path"),
    (re.compile(r"Zwischenspeicher|zwaetschgebox|plum-geekom|plum-edge_edge|hub\.zwaetschge-webui\.ch|plum-hub:4180", re.I), "internal host/infra name"),
    (re.compile(r"192\.168\.1\.\d+|10\.10\.10\."), "private LAN IP"),
    (re.compile(r"-----BEGIN (RSA |EC |OPENSSH )?PRIVATE KEY-----"), "private key material"),
]

SKIP_DIRS = {
    ".git", ".gradle", "ref", "gen", "gen.new", "build", "work", "out",
    "third_party", "target", "jniLibs", "__pycache__",
}

# Self-exemption: this audit script defines the forbidden regexes themselves.
SELF_REL = Path("scripts/audit-clean-tree.py")

# Local gitignored developer environment files (never committed).
SKIP_FILES = {Path("tools/local.env"), Path("android/local.properties"), Path("AGENTS.md"), Path("CLAUDE.md")}

# Explicitly allowlisted project-owned icons & curated README screenshots.
ALLOWED_MEDIA_PATTERNS = (
    re.compile(r"^android/app/src/main/res/mipmap-[a-z0-9-]+/ic_launcher[a-z0-9_]*\.png$"),
    re.compile(r"^docs/icon[a-z0-9_]*\.png$"),
    re.compile(r"^docs/(shot|screen)_[a-z0-9_]+\.(jpg|png)$"),
)


def is_allowed_media(rel: Path) -> bool:
    s = rel.as_posix()
    return any(p.match(s) for p in ALLOWED_MEDIA_PATTERNS)


def main() -> int:
    errors = []
    file_count = 0
    for p in sorted(REPO.rglob("*")):
        if not p.is_file():
            continue
        rel = p.relative_to(REPO)
        if any(part in SKIP_DIRS for part in rel.parts) or rel in SKIP_FILES:
            continue
        file_count += 1
        if is_allowed_media(rel):
            continue
        if p.suffix.lower() in FORBIDDEN_EXTS:
            errors.append(f"FORBIDDEN_EXT: {rel}")
            continue
        if rel == SELF_REL:
            continue
        try:
            text = p.read_text(encoding="utf-8", errors="ignore")
        except OSError as exc:
            errors.append(f"READ_ERR: {rel}: {exc}")
            continue
        for pat, label in FORBIDDEN_PATTERNS:
            m = pat.search(text)
            if m:
                errors.append(f"FORBIDDEN_{label.upper().replace(' ', '_')}: {rel} ({m.group(0)!r})")

    if errors:
        print(f"AUDIT FAILED ({len(errors)} findings across {file_count} files):", file=sys.stderr)
        for e in errors[:100]:
            print("  -", e, file=sys.stderr)
        return 1

    print(f"AUDIT PASS: {file_count} files verified clean (0 forbidden binaries, 0 private paths/IPs/keys)")
    return 0


if __name__ == "__main__":
    sys.exit(main())
