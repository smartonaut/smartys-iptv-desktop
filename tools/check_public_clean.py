#!/usr/bin/env python3
"""Blockiert oeffentliche Builds mit privaten IPs, Lines oder echten Secrets.

Gibt bewusst nur Datei + Regel aus, niemals den gefundenen Wert. Lokale
Dummy-Werte (test/test, 127.0.0.1) und der legale DemoChannels-Modus sind ok.
"""
from pathlib import Path
import re
import sys

ROOT = Path(__file__).resolve().parents[1]
SUFFIXES = {
    ".kt", ".kts", ".java", ".xml", ".json", ".md", ".properties",
    ".yml", ".yaml", ".sh", ".ps1", ".bat", ".cmd", ".gradle", ".txt",
}
SKIP = {".git", ".gradle", ".kotlin", "build", "dist", "backups", "node_modules"}
RULES = {
    "private IPv4": re.compile(
        r"(?<![0-9])(?:10(?:\.[0-9]{1,3}){3}|192\.168(?:\.[0-9]{1,3}){2}|"
        r"172\.(?:1[6-9]|2[0-9]|3[01])(?:\.[0-9]{1,3}){2})(?![0-9])"
    ),
    "GitHub token": re.compile(
        r"(?:ghp_[A-Za-z0-9]{20,}|github_pat_[A-Za-z0-9_]{20,}|gho_[A-Za-z0-9]{20,})"
    ),
    "Tailscale key": re.compile(r"tskey-(?:api|auth)-[A-Za-z0-9_-]+"),
    "private key": re.compile(r"-----BEGIN (?:RSA |EC |OPENSSH )?PRIVATE KEY-----"),
}
# http(s) URL mit fest eingetragenen Xtream-Zugangsdaten. ${...}, Beispiel und
# test/test sind keine Line; alles andere muss zur Laufzeit aus dem Pairing kommen.
LINE_URL = re.compile(r"https?://[^\s\"']+[?&](?:username|password)=([^\s&\"']+)", re.I)
ALLOWED_VALUES = {"test", "user", "username", "password", "pass", "demo", "example", "..."}

problems = []
for path in ROOT.rglob("*"):
    if not path.is_file() or path.suffix.lower() not in SUFFIXES:
        continue
    if any(part in SKIP for part in path.relative_to(ROOT).parts):
        continue
    try:
        text = path.read_text(encoding="utf-8")
    except UnicodeDecodeError:
        continue
    rel = path.relative_to(ROOT)
    for label, rule in RULES.items():
        if rule.search(text):
            problems.append(f"{rel}: {label}")
    for match in LINE_URL.finditer(text):
        value = match.group(1).strip()
        if value.startswith("${") or value.startswith("$"):
            continue
        if value.lower() not in ALLOWED_VALUES:
            problems.append(f"{rel}: feste Zugangsdaten in URL")
            break

if problems:
    print("PUBLIC-CLEAN-CHECK FEHLGESCHLAGEN", file=sys.stderr)
    for problem in sorted(set(problems)):
        print(problem, file=sys.stderr)
    sys.exit(1)
print("PUBLIC-CLEAN-CHECK OK: keine privaten IPs, Lines oder Secrets")
