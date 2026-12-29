# 🔒 OmniLink

> **Zero-Trust, End-to-End Encrypted Remote Terminal Bridge**  
> Access your local Windows terminal securely from your Android phone without opening router ports, without SSH passwords, and without giving anyone shell access to your VPS mediator.

---

## 🌟 Key Architectural Features

- **Blind Rendezvous Relay**: The VPS relay (`relay.findbeatradar.com`) operates as a dumb binary forwarder. It has **no shell, no user accounts, and zero file access**. It never sees the pairing secret: the QR link carries it in the URL fragment, which browsers don't send to servers.
- **256-Bit Cryptographic Proof-of-Possession**: Knowing or guessing someone's Room ID provides **ZERO terminal access**. The host PC requires an HMAC-SHA256 proof computed from the 256-bit token embedded in the QR code. Regenerating the pairing in the PC app revokes every paired phone.
- **End-to-End Encryption (E2EE)**: Each session runs an X25519 handshake that mixes the PC's static key (pinned from the QR, so a compromised relay can't impersonate the PC) with a fresh per-session key (forward secrecy), then **ChaCha20-Poly1305** with monotonic nonces against replay.
- **Sealed Agent Notifications**: MCP push alerts are encrypted with a key derived from the pairing token. The relay can't read them, and the phone drops anything not sealed by the paired PC.
- **Direct SSH Mode**: Seamless 1-tap switcher to connect directly to local LAN/WiFi/VPN OpenSSH servers without going through the relay.
- **Hardware Killswitch**: Stop button in the app kills every terminal's whole process tree (each shell runs in a kill-on-close Windows Job Object) and closes sockets.
- **Native Windows ConPTY**: Directly utilizes Windows Pseudo Console API (`CreatePseudoConsole`), running as your standard unprivileged Windows user.
- **Fits the Screen You're Using**: The shell takes the phone's width while you use the phone and the window's size when you type on the PC, so output never needs sideways scrolling. History survives the switch.
- **PC Usage on the Phone**: Tap the gauge icon for live CPU, RAM, GPU and VRAM (GPU figures need an NVIDIA card). Sampled only while the panel is open.
- **AI Agent Integration (MCP)**: Local loopback Model Context Protocol server (`127.0.0.1`) for Claude Desktop and Antigravity CLI.

---

## 🚀 3-Second Quickstart (Minimum Steps)

### 1. Windows PC (Host)
Run this single command in PowerShell:
```powershell
irm https://raw.githubusercontent.com/rizkysaputra4/omnilink/main/scripts/install.ps1 | iex
```
*Or download and double-click `omnilink-app.exe` from Releases.*

A sleek modern dashboard with a QR code will immediately appear on your PC terminal screen:
```
╭─────────────────────────────────────────────────────────────────────╮
│   OMNILINK  │  ● HOST ACTIVE  (Zero-Trust E2EE ConPTY Bridge)       │
╰─────────────────────────────────────────────────────────────────────╯

  [ 1. SCAN TO CONNECT (Zero-Config / Remote) ]
  Scan this QR code from the OmniLink Android App:

    [█▀▀▀▀▀█ ▄▄ ▄▄ █▀▀▀▀▀█]
    [█ ███ █ █ ▄ █ █ ███ █]
    [█ ▀▀▀ █ ▄▀▄ █ █ ▀▀▀ █]
    ...

  ╭─ Connection Details ───────────────────────────────────────────────╮
  │  Relay Host   : wss://relay.findbeatradar.com
  │  Room UUID    : 550e8400-e29b-41d4-a716-446655440000
  │  Auth Token   : a3f89b1c4e20... (256-bit cryptosecret)
  │  Target Shell : C:\Program Files\PowerShell\7\pwsh.exe
  │  Security     : ChaCha20-Poly1305 + X25519 (Proof-Gated)
  ╰────────────────────────────────────────────────────────────────────╯
```

### 2. Android Smartphone
1. Open **OmniLink** app on your phone.
2. Tap **Pair & Connect** and scan the QR code from the PC screen (or use Direct SSH).
3. **Connected!** Your encrypted terminal session is active immediately.

---

## ☁️ Deploying Relay on VPS (`findbeatradar.com`)

To host the blind forwarder on your own VPS subdomain:

1. **DNS Setup**:
   - Add an **A Record** in your DNS management:
     - Name: `relay.findbeatradar.com`
     - Value: `<Your-VPS-IP>`
2. **Deploy with 1 Command**:
   ```bash
   sudo ./deploy/deploy-relay.sh relay.findbeatradar.com
   ```
   *This automatically sets up Docker, UFW firewall (allowing only 80, 443, 22), OmniLink Relay, and Caddy with automatic Let's Encrypt SSL!*

   **Shared BeatRadar VPS (the live relay):** not this script. There the relay is `omnilink-relay.service`
   (`/opt/omnilink`, 127.0.0.1:9090) behind the host Caddy, and its site block is `deploy/host-caddy/omnilink.caddy`,
   installed with `bash deploy/deploy-caddy.sh` (into `/etc/caddy/sites/`, imported by the BeatRadar Caddyfile; it
   never touches BeatRadar's or Penwheels' routes, and their deploys never touch it). `deploy-relay.sh` refuses to run
   where something already listens on 80/443.

---

## 🤖 MCP Server Setup for AI Agents (Claude / Antigravity)

Add this configuration to your `claude_desktop_config.json` or Antigravity config:
```json
{
  "mcpServers": {
    "omnilink": {
      "command": "omnilink-mcp.exe"
    }
  }
}
```

Now your AI assistant can notify your phone whenever a long-running compile or analysis task finishes!

> **Upgrade note (0.2.0):** update the PC app and the Android app together: the PC now tells the phone each terminal's size. The relay and `omnilink-mcp.exe` are unaffected.
>
> **Upgrade note:** handshake v2 and sealed notifications are not compatible with older builds. Redeploy the relay first, then update the PC app, `omnilink-mcp.exe` and the Android app together.

---

## 🛠️ Project Structure

```
omnilink/
├── crates/
│   ├── omnilink-proto/    # E2EE crypto (X25519 + ChaCha20Poly1305), auth-proof & framing
│   ├── omnilink-relay/    # Blind async WebSocket rendezvous forwarder
│   ├── omnilink-core/     # Windows ConPTY engine, session manager & whitelist
│   ├── omnilink-app/      # Host CLI & GUI wrapper with QR generator & Killswitch
│   └── omnilink-mcp/      # Local loopback MCP server for AI agents
├── android/               # Native Android Client (Kotlin + Jetpack Compose + CameraX)
├── deploy/                # Dockerfile, docker-compose.yml, Caddyfile, deploy-relay.sh; host-caddy/ + deploy-caddy.sh (shared VPS)
├── scripts/               # install.ps1, build-release.ps1
└── PLAN.md                # System Architecture & Threat Model Documentation
```

---

## 📜 License
Dual-licensed under MIT or Apache-2.0.
