#!/usr/bin/env bash
# OmniLink relay site block on the shared BeatRadar VPS (pctunnel repo).
# Puts host-caddy/omnilink.caddy at /etc/caddy/sites/omnilink.caddy on the shared BeatRadar VPS and touches nothing else in /etc/caddy.
# The VPS Caddyfile belongs to the beatradar repo and only imports this file, so neither deploy overwrites the other.
# Steps: the whole config (with this file swapped in) is validated in a copy of /etc/caddy; the old file goes to
# /etc/caddy/backups/ (last 5 kept); graceful reload; if the reload fails the old file is put back.
set -euo pipefail
cd "$(dirname "$0")"
VPS=${VPS:-root@168.144.129.5}
SRC=host-caddy/omnilink.caddy
DEST=sites/omnilink.caddy
CHECK_URLS="https://relay.findbeatradar.com/health"

ssh "$VPS" 'cat > /tmp/caddy-snippet.new' < "$SRC"
ssh "$VPS" "DEST='$DEST' bash -s" <<'REMOTE'
set -euo pipefail
dir=$(dirname "$DEST")
grep -q "^[[:space:]]*import $dir/\*\.caddy" /etc/caddy/Caddyfile || {
	echo "/etc/caddy/Caddyfile does not import $dir/*.caddy yet: deploy the beatradar Caddyfile first (./deploy.sh caddy)" >&2
	exit 1; }
stage=$(mktemp -d); trap 'rm -rf "$stage" /tmp/caddy-snippet.new' EXIT
cp -a /etc/caddy/. "$stage/"
mkdir -p "$stage/$dir"; cp /tmp/caddy-snippet.new "$stage/$DEST"
caddy validate --adapter caddyfile --config "$stage/Caddyfile" >/dev/null 2>"$stage/err" || { cat "$stage/err" >&2; echo "invalid: nothing changed" >&2; exit 1; }
if [ -f "/etc/caddy/$DEST" ] && cmp -s /tmp/caddy-snippet.new "/etc/caddy/$DEST"; then echo "unchanged: $DEST"; exit 0; fi
mkdir -p /etc/caddy/backups "/etc/caddy/$dir"
name=$(basename "$DEST")
bak=""
if [ -f "/etc/caddy/$DEST" ]; then bak="/etc/caddy/backups/$name.$(date +%Y%m%d-%H%M%S)"; cp -a "/etc/caddy/$DEST" "$bak"; fi
install -m 644 /tmp/caddy-snippet.new "/etc/caddy/$DEST"
if ! systemctl reload caddy; then
	if [ -n "$bak" ]; then cp -a "$bak" "/etc/caddy/$DEST"; else rm -f "/etc/caddy/$DEST"; fi
	systemctl reload caddy || true
	echo "reload failed: $DEST put back" >&2; exit 1
fi
ls -1t /etc/caddy/backups/"$name".* 2>/dev/null | tail -n +6 | xargs -r rm --
echo "installed: /etc/caddy/$DEST"
REMOTE

for url in $CHECK_URLS; do curl -sS -o /dev/null -w "%{http_code}  $url\n" "$url"; done
