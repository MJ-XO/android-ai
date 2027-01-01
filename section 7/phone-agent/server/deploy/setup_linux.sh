#!/usr/bin/env bash
# Sets up the Phone Agent gateway. Safe to run again.
# Run as your normal user (not root): bash deploy/setup_linux.sh
set -euo pipefail

die() { echo "ERROR: $*" >&2; exit 1; }

[[ $EUID -ne 0 ]] || die "Run as your normal user, not with sudo. The script asks for sudo itself."

SERVER_DIR="$(cd "$(dirname "${BASH_SOURCE[0]}")/.." && pwd)"
RUN_USER="$(id -un)"
ENV_FILE="$SERVER_DIR/.env"
VENV="$SERVER_DIR/.venv"

# The path goes into a systemd unit through sed, so keep it simple.
[[ $SERVER_DIR =~ ^[A-Za-z0-9/._-]+$ ]] || die "Move the repo to a path without spaces or symbols: $SERVER_DIR"

for cmd in sudo systemctl curl python3; do
    command -v "$cmd" >/dev/null || die "Missing command: $cmd"
done
python3 -c 'import sys; sys.exit(sys.version_info < (3, 11))' || die "Python 3.11 or newer is needed."
# sqlite-vec (Step 08) needs this.
python3 -c 'import sqlite3; sqlite3.connect(":memory:").enable_load_extension(True)' \
    || die "This Python cannot load SQLite extensions. Use your distro's python3."

echo "==> Python packages"
python3 -m venv "$VENV" || die "venv failed. On Debian/Ubuntu: sudo apt install python3-venv"
"$VENV/bin/pip" install --upgrade pip
"$VENV/bin/pip" install -r "$SERVER_DIR/requirements.txt"

echo "==> Secrets"
if [[ ! -f $ENV_FILE ]]; then
    install -m 600 "$SERVER_DIR/.env.example" "$ENV_FILE"
fi
chmod 600 "$ENV_FILE"
if ! grep -q '^AGENT_SHARED_SECRET=.' "$ENV_FILE"; then
    secret="$(python3 -c 'import secrets; print(secrets.token_hex(32))')"
    if grep -q '^AGENT_SHARED_SECRET=' "$ENV_FILE"; then
        sed -i "s/^AGENT_SHARED_SECRET=.*/AGENT_SHARED_SECRET=$secret/" "$ENV_FILE"
    else
        printf '\nAGENT_SHARED_SECRET=%s\n' "$secret" >>"$ENV_FILE"
    fi
    echo "New secret saved in $ENV_FILE"
fi

echo "==> systemd service"
sed -e "s|__USER__|$RUN_USER|g" -e "s|__SERVER_DIR__|$SERVER_DIR|g" \
    "$SERVER_DIR/deploy/phone-agent.service" \
    | sudo tee /etc/systemd/system/phone-agent.service >/dev/null
sudo systemctl daemon-reload
sudo systemctl enable phone-agent.service
sudo systemctl restart phone-agent.service

echo "==> Tailscale"
if ! command -v tailscale >/dev/null; then
    curl -fsSL https://tailscale.com/install.sh | sh
fi
sudo systemctl enable --now tailscaled
if ! tailscale status >/dev/null 2>&1; then
    sudo tailscale up
fi
# Serve = private to your tailnet. Never use "funnel" (public internet).
sudo tailscale serve --bg http://127.0.0.1:8000

echo "==> No sleep"
sudo mkdir -p /etc/systemd/logind.conf.d
sudo tee /etc/systemd/logind.conf.d/phone-agent.conf >/dev/null <<'EOF'
[Login]
HandleLidSwitch=ignore
HandleLidSwitchExternalPower=ignore
HandleLidSwitchDocked=ignore
EOF
sudo systemctl mask sleep.target suspend.target hibernate.target hybrid-sleep.target

echo "==> Health check"
secret="$(sed -n 's/^AGENT_SHARED_SECRET=//p' "$ENV_FILE" | tail -n 1)"
# The header goes through stdin so the secret does not show in "ps".
printf 'header = "Authorization: Bearer %s"\n' "$secret" \
    | curl -fsS -K - --retry 10 --retry-delay 1 --retry-connrefused http://127.0.0.1:8000/health \
    || die "Server did not answer. See: journalctl -u phone-agent -n 50"
echo

echo "Done. Next:"
echo "  1. Put your GEMINI_API_KEY in $ENV_FILE, then: sudo systemctl restart phone-agent"
echo "  2. Reboot once so the lid setting takes effect."
echo "  3. Run 'tailscale serve status' to see your https address."
