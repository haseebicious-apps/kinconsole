# KinConsole OCI Always Free ARM64 Deployment Guide

## 1. Recommended Always Free VM Sizing (Zero-Spend Hardening)
- **Region:** Pick your nearest OCI Always Free region for lowest mobile + home Wi-Fi latency.
- **Shape:** `VM.Standard.A1.Flex` (Ampere ARM64) — **2 OCPUs / 12 GB RAM** (well inside Oracle's Always Free 4 OCPU / 24 GB quota).
- **OS:** Ubuntu 24.04 Minimal ARM64 or Oracle Linux 9 ARM64.
- **Prevent Idle Reclamation:**
  1. Upgrade the OCI tenancy from Free Trial to **Pay-As-You-Go (PAYG)** (Always Free resources remain \$0.00/month, and PAYG accounts are exempt from idle instance reclamation).
  2. Set a **Compartment Quota Policy** (`zero compute-core quotas in tenancy` for non-A1 shapes) and create an **OCI Budget Alert** at **\$1.00 / month** with email notifications so accidental paid usage is impossible.

## 2. Cloudflare DNS Setup (Critical `coturn` Caveat)
Create two `A` records pointing to your OCI Reserved Public IP:
- `kc.example.com` -> `<PUBLIC_IP>` (**DNS Only — Grey Cloud** recommended for lowest WebSocket latency and direct TLS termination on Caddy; orange-cloud proxy also works for `/ws` if WebSockets are enabled in Cloudflare, though Caddy ACME HTTP-01 requires port 80 reachable).
- `turn.example.com` -> `<PUBLIC_IP>` (**MUST be DNS Only — Grey Cloud!** Cloudflare orange-cloud proxy does NOT forward STUN/TURN UDP `3478`, UDP media `49152-49300`, or non-HTTP TURNS TLS streams).

## 3. OCI VCN Security List + Host Firewall
In the OCI Console (**Networking -> Virtual Cloud Networks -> Security Lists -> Default Security List**), add Ingress Rules from `0.0.0.0/0`:
- TCP `22` (restrict to your home/admin IP)
- TCP `80`, `443` (Caddy ACME + HTTPS/WSS + SNI TURNS)
- UDP `443` (HTTP/3 optional)
- TCP + UDP `3478` (`coturn` STUN/TURN)
- TCP `5349` (`coturn` TURNS TLS fallback)
- UDP `49152-49300` (`coturn` media relay range)
- *(Optional RustDesk profile)* TCP `21115-21119`, UDP `21116`

Then run on the VM:
```bash
sudo chmod +x deploy/firewall-oci.sh
sudo ./deploy/firewall-oci.sh
# Or with RustDesk enabled:
# sudo ENABLE_RUSTDESK=1 ./deploy/firewall-oci.sh
```

## 4. Clean Single-IP `turns://` on TCP 443 (Without Fighting Caddy)
Corporate and strict public Wi-Fi firewalls frequently block TCP `5349` and all UDP ports while permitting outbound TCP `443`. You have two clean ways to run both `wss://kc.example.com/ws` AND `turns://turn.example.com:443`:

### Option A (Recommended — Zero-Cost Second Public IP on OCI VNIC)
OCI allows attaching a secondary private IP + ephemeral/reserved public IP on the same Ampere VM VNIC:
1. Point `kc.example.com` to `IP_1` and bind Caddy ports to `${IP_1}:80` and `${IP_1}:443`.
2. Point `turn.example.com` to `IP_2`, uncomment `alt-tls-listening-port=443` and add `listening-ip=${IP_2}` in `coturn/turnserver.conf.template`.
3. Zero proxy overhead, clean TLS termination on both services.

### Option B (Single Public IP via TCP SNI Multiplexer)
Place a tiny TLS SNI TCP router (such as `haproxy:3.0-alpine` or `caddy-l4`) on `:443`:
- If TLS ClientHello SNI == `kc.example.com` -> forward raw TCP stream to `caddy:8443`.
- If TLS ClientHello SNI == `turn.example.com` -> forward raw TCP stream to `coturn:5349`.
`kinconsole-broker` returns BOTH `turns://turn.example.com:443?transport=tcp` AND `turns://turn.example.com:5349?transport=tcp` in `/api/v1/turn-credentials`, so clients automatically succeed on `443` when Option A/B is active and seamlessly fall back to `5349` otherwise.

## 5. Launch Stack
```bash
cd deploy
cp .env.example .env
# Generate Argon2id passphrase hash for the PC Web Dashboard:
docker compose build kinconsole-broker
docker compose run --rm kinconsole-broker --hash-password "YourStrongFamilyPassphrase"
# Paste hash + random hex secrets (openssl rand -hex 32) into .env, then start:
docker compose up -d
# Optional: enable RustDesk remote-support relay on the same VM:
docker compose --profile rustdesk up -d
```
