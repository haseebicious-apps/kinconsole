#!/usr/bin/env bash
# KinConsole OCI Always Free ARM64 host firewall script
# Matches OCI VCN Security List ingress rules for Ubuntu / Oracle Linux.
set -euo pipefail

ENABLE_RUSTDESK="${ENABLE_RUSTDESK:-0}"

if command -v nft >/dev/null 2>&1 && systemctl is-active --quiet nftables 2>/dev/null; then
  echo "[KinConsole] Applying nftables rules..."
  nft -f - <<EOF
table inet kinconsole_filter {
  chain input {
    type filter hook input priority 0; policy drop;
    iif "lo" accept
    ct state established,related accept
    ip protocol icmp accept
    ip6 nexthdr icmpv6 accept

    # SSH
    tcp dport 22 accept
    # Caddy HTTP (ACME) + HTTPS/WSS (and optional SNI TURNS 443)
    tcp dport { 80, 443 } accept
    udp dport 443 accept
    # coturn STUN/TURN + TURNS TLS fallback
    tcp dport { 3478, 5349 } accept
    udp dport 3478 accept
    # coturn UDP relay media range (family scale)
    udp dport 49152-49300 accept
    $(if [ "$ENABLE_RUSTDESK" = "1" ]; then echo "tcp dport { 21115, 21116, 21117, 21118, 21119 } accept; udp dport 21116 accept;"; fi)
  }
}
EOF
  echo "[KinConsole] nftables rules applied."
else
  echo "[KinConsole] Applying iptables rules..."
  iptables -I INPUT 1 -i lo -j ACCEPT
  iptables -I INPUT 2 -m conntrack --ctstate ESTABLISHED,RELATED -j ACCEPT
  iptables -A INPUT -p tcp --dport 22 -j ACCEPT
  iptables -A INPUT -p tcp -m multiport --dports 80,443 -j ACCEPT
  iptables -A INPUT -p udp --dport 443 -j ACCEPT
  iptables -A INPUT -p tcp -m multiport --dports 3478,5349 -j ACCEPT
  iptables -A INPUT -p udp --dport 3478 -j ACCEPT
  iptables -A INPUT -p udp --dport 49152:49300 -j ACCEPT

  # Optional RustDesk ports (uncomment or run with ENABLE_RUSTDESK=1):
  if [ "$ENABLE_RUSTDESK" = "1" ]; then
    iptables -A INPUT -p tcp -m multiport --dports 21115:21119 -j ACCEPT
    iptables -A INPUT -p udp --dport 21116 -j ACCEPT
  fi
  # iptables -A INPUT -p tcp -m multiport --dports 21115:21119 -j ACCEPT
  # iptables -A INPUT -p udp --dport 21116 -j ACCEPT

  if command -v netfilter-persistent >/dev/null 2>&1; then
    netfilter-persistent save
  elif [ -d /etc/sysconfig ]; then
    iptables-save > /etc/sysconfig/iptables
  fi
  echo "[KinConsole] iptables rules applied."
fi
