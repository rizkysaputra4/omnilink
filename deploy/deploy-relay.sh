#!/usr/bin/env bash
set -e

# ==============================================================================
# OmniLink Relay One-Command VPS Deployment Script
# Target: Ubuntu/Debian VPS (e.g. findbeatradar.com subdomain)
# ==============================================================================

DOMAIN="${1:-relay.findbeatradar.com}"

echo "====================================================="
echo "  🚀 Deploying OmniLink Blind Relay Server           "
echo "  Domain: https://${DOMAIN}                          "
echo "====================================================="

# Check root
if [ "$EUID" -ne 0 ]; then
  echo "[-] Please run as root (sudo ./deploy-relay.sh)"
  exit 1
fi

# Shared BeatRadar VPS (findbeatradar.com): Caddy already runs on the host and owns 80/443. This script's Docker
# Caddy would fight it. There the relay runs as omnilink-relay.service and its site block is
# deploy/host-caddy/omnilink.caddy, put in place by deploy/deploy-caddy.sh (never edit /etc/caddy/Caddyfile).
if systemctl is-active --quiet caddy 2>/dev/null || ss -ltn 2>/dev/null | grep -qE ':(80|443) '; then
  echo "[-] A web server already listens on 80/443 (host Caddy). Use deploy/deploy-caddy.sh for the route instead."
  exit 1
fi

# 1. Update and install prerequisites
echo "[+] Installing Docker and Compose..."
apt-get update -y
apt-get install -y ca-certificates curl gnupg lsb-release ufw

if ! command -v docker &> /dev/null; then
    mkdir -p /etc/apt/keyrings
    curl -fsSL https://download.docker.com/linux/ubuntu/gpg | gpg --dearmor -o /etc/apt/keyrings/docker.gpg
    echo \
      "deb [arch=$(dpkg --print-architecture) signed-by=/etc/apt/keyrings/docker.gpg] https://download.docker.com/linux/ubuntu \
      $(lsb_release -cs) stable" | tee /etc/apt/sources.list.d/docker.list > /dev/null
    apt-get update -y
    apt-get install -y docker-ce docker-ce-cli containerd.io docker-compose-plugin
fi

# 2. Configure Firewall (Only allow 80, 443, 22)
echo "[+] Configuring UFW Firewall..."
ufw allow 22/tcp || true
ufw allow 80/tcp || true
ufw allow 443/tcp || true
ufw --force enable || true

# 3. Create deploy directory
DEPLOY_DIR="/opt/omnilink"
mkdir -p "${DEPLOY_DIR}"
cd "${DEPLOY_DIR}"

# Export domain env
export RELAY_DOMAIN="${DOMAIN}"
echo "RELAY_DOMAIN=${DOMAIN}" > .env

# Run docker-compose
echo "[+] Building and starting OmniLink Relay with Caddy SSL..."
docker compose -f deploy/docker-compose.yml up -d --build

echo "====================================================="
echo "  ✅ OmniLink Relay Successfully Deployed!           "
echo "  WebSocket Endpoint: wss://${DOMAIN}/v1/tunnel      "
echo "  Health Check:       https://${DOMAIN}/health       "
echo "====================================================="
