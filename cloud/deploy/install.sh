#!/usr/bin/env bash
# Install or update the results API on isabet-api. Run as root from a checkout:
#   sudo ./cloud/deploy/install.sh
# Idempotent. Never creates, reads or changes keys: /etc/isabet/obs.env and
# /etc/isabet/api.env must be made by hand (docs/cloud.md).
set -euo pipefail

REPO=$(cd "$(dirname "${BASH_SOURCE[0]}")/../.." && pwd)
PREFIX=/opt/isabet
UNIT=isabet-api.service

die() { echo "install.sh: $*" >&2; exit 1; }

[[ $EUID -eq 0 ]] || die "run as root (sudo)"
UV=$(command -v uv) || die "uv not found; see docs/cloud.md, Install"
[[ -f $REPO/cloud/api/uv.lock && -f $REPO/shared/contracts/session_result.schema.json ]] \
  || die "$REPO is not an isabet checkout"

# 1. Service user, no login, no home.
if ! id isabet >/dev/null 2>&1; then
  useradd --system --no-create-home --home-dir /nonexistent --shell /usr/sbin/nologin isabet
fi

# 2. Code: only what the service needs, swapped in whole.
install -d -m 755 "$PREFIX"
rm -rf "$PREFIX/src.new"
install -d -m 755 "$PREFIX/src.new"
tar -C "$REPO" --exclude=.venv --exclude=__pycache__ --exclude=.pytest_cache \
  -cf - shared/contracts cloud/api | tar -C "$PREFIX/src.new" -xf -
rm -rf "$PREFIX/src.old"
[[ -d $PREFIX/src ]] && mv "$PREFIX/src" "$PREFIX/src.old"
mv "$PREFIX/src.new" "$PREFIX/src"
rm -rf "$PREFIX/src.old"

# 3. Python 3.12 and the locked dependencies, owned by root, readable by isabet.
UV_PROJECT_ENVIRONMENT="$PREFIX/venv" \
UV_PYTHON_INSTALL_DIR="$PREFIX/python" \
UV_PYTHON_PREFERENCE=only-managed \
UV_CACHE_DIR=/var/cache/isabet-uv \
UV_LINK_MODE=copy \
  "$UV" sync --project "$PREFIX/src/cloud/api" --locked --no-dev --python 3.12
chmod -R a+rX,go-w "$PREFIX"

# 4. systemd unit.
install -m 644 "$REPO/cloud/deploy/$UNIT" "/etc/systemd/system/$UNIT"
systemctl daemon-reload
systemctl enable "$UNIT" >/dev/null

# 5. Caddyfile, only when it changed; checked before it replaces the old one.
if ! cmp -s "$REPO/cloud/deploy/Caddyfile" /etc/caddy/Caddyfile; then
  caddy validate --adapter caddyfile --config "$REPO/cloud/deploy/Caddyfile"
  [[ -f /etc/caddy/Caddyfile ]] && cp -p /etc/caddy/Caddyfile "/etc/caddy/Caddyfile.bak.$(date +%Y%m%d%H%M%S)"
  install -m 644 "$REPO/cloud/deploy/Caddyfile" /etc/caddy/Caddyfile
  systemctl reload caddy
  echo "Caddyfile updated (old one kept as /etc/caddy/Caddyfile.bak.*)"
fi

# 6. Start only when both env files are there.
for f in /etc/isabet/obs.env /etc/isabet/api.env; do
  [[ -f $f ]] || die "$f missing: create it (docs/cloud.md), then run this again"
done
systemctl restart "$UNIT"
for _ in $(seq 1 20); do
  if curl -fsS http://127.0.0.1:8000/v1/healthz >/dev/null 2>&1; then
    echo "isabet-api is up"
    exit 0
  fi
  sleep 0.5
done
die "isabet-api did not answer; see: journalctl -u $UNIT -n 50"
