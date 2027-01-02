"""Heavy server-side tools: email, Obsidian search, and a registry for your own."""

import os
import re
import smtplib
from collections.abc import Callable
from email.message import EmailMessage
from email.utils import parseaddr
from pathlib import Path

# ---- custom tool registry ----

TOOLS: dict[str, tuple[str, Callable[[dict], str]]] = {}


def register_tool(name: str, description: str):
    """Add your own tool. It gets a dict of arguments and returns text.

    @register_tool("battery_tip", "Args: {percent}. Gives charging advice.")
    def battery_tip(args): ...

    The model picks the arguments, so check them before you use them.
    """

    def wrap(func: Callable[[dict], str]):
        TOOLS[name] = (description, func)
        return func

    return wrap


# ---- email ----


def draft_email(to: str, subject: str, body: str) -> dict[str, str]:
    return {
        "to": to.strip(),
        # A newline in a header could add hidden headers.
        "subject": " ".join(subject.split()),
        "body": body.strip(),
    }


def send_email(to: str, subject: str, body: str) -> None:
    """Send over SMTP. Call only after the user approved this exact text."""
    host = os.getenv("SMTP_HOST", "")
    user = os.getenv("SMTP_USER", "")
    password = os.getenv("SMTP_PASSWORD", "")
    if not (host and user and password):
        raise RuntimeError("email sending is not set up: fill SMTP_* in .env")
    address = parseaddr(to)[1]
    if "@" not in address or "," in to or ";" in to:
        raise ValueError("give exactly one email address")

    message = EmailMessage()
    message["From"] = os.getenv("SMTP_FROM") or user
    message["To"] = address
    message["Subject"] = " ".join(subject.split())
    message.set_content(body)

    port = int(os.getenv("SMTP_PORT") or 587)
    if port == 465:
        with smtplib.SMTP_SSL(host, port, timeout=20) as smtp:
            smtp.login(user, password)
            smtp.send_message(message)
    else:
        with smtplib.SMTP(host, port, timeout=20) as smtp:
            smtp.starttls()
            smtp.login(user, password)
            smtp.send_message(message)


# ---- Obsidian vault ----

MAX_NOTE_BYTES = 1_000_000


def search_vault(query: str, limit: int = 5) -> list[dict[str, str]]:
    """Keyword search over the .md files. Returns [{path, snippet}], best first."""
    configured = os.getenv("OBSIDIAN_VAULT_PATH", "")
    if not configured:
        raise RuntimeError("note search is not set up: fill OBSIDIAN_VAULT_PATH in .env")
    vault = Path(configured).expanduser().resolve()
    if not vault.is_dir():
        raise RuntimeError("OBSIDIAN_VAULT_PATH is not a folder")

    words = set(re.findall(r"\w{2,}", query.lower()))
    if not words:
        return []
    scored = []
    for path in vault.rglob("*.md"):
        relative = path.relative_to(vault)
        if any(part.startswith(".") for part in relative.parts):
            continue
        try:
            # Skip links that point outside the vault.
            if not path.resolve().is_relative_to(vault) or path.stat().st_size > MAX_NOTE_BYTES:
                continue
            text = path.read_text(encoding="utf-8", errors="replace")
        except OSError:
            continue
        lower, name = text.lower(), str(relative).lower()
        matched = [w for w in words if w in lower or w in name]
        if not matched:
            continue
        # More different words wins, then title hits, then total hits.
        score = (len(matched), sum(w in name for w in matched), sum(lower.count(w) for w in matched))
        first = min((lower.find(w) for w in matched if w in lower), default=0)
        snippet = text[max(0, first - 200) : first + 600].strip()
        scored.append((score, str(relative), snippet))
    scored.sort(reverse=True)
    return [{"path": p, "snippet": s} for _, p, s in scored[:limit]]
