#!/usr/bin/env bash
set -euo pipefail

APP_DIR="/opt/github-star-radar"
PORT="${PORT:-8095}"
HTTPS_DOMAIN="${HTTPS_DOMAIN:-}"

echo "[1/6] Preparing directory and Python venv..."
sudo mkdir -p "$APP_DIR/data"
sudo chown -R "$USER:$USER" "$APP_DIR"

if ! dpkg -s python3-venv >/dev/null 2>&1; then
  sudo apt-get update -qq && sudo apt-get install -y -qq python3-venv python3-pip
fi

cd "$APP_DIR"
python3 -m venv .venv
source .venv/bin/activate
pip install --upgrade pip -q
pip install -r requirements.txt -q

if [ ! -f "$APP_DIR/.env" ]; then
  cp "$APP_DIR/.env.example" "$APP_DIR/.env"
fi

echo "[2/6] Installing systemd API service (loopback 127.0.0.1:$PORT)..."
sudo tee /etc/systemd/system/github-star-radar-api.service >/dev/null <<EOF
[Unit]
Description=GitHub Star Radar FastAPI Service
After=network-online.target
Wants=network-online.target

[Service]
Type=simple
User=$USER
WorkingDirectory=$APP_DIR
EnvironmentFile=$APP_DIR/.env
ExecStart=$APP_DIR/.venv/bin/uvicorn app.main:app --host 127.0.0.1 --port $PORT --workers 1
Restart=always
RestartSec=5
MemoryMax=180M

[Install]
WantedBy=multi-user.target
EOF

echo "[3/6] Installing daily fetch systemd timer (08:30 Asia/Shanghai)..."
sudo tee /etc/systemd/system/github-star-radar-fetch.service >/dev/null <<EOF
[Unit]
Description=GitHub Star Radar Daily Fetcher
After=network-online.target
Wants=network-online.target

[Service]
Type=oneshot
User=$USER
WorkingDirectory=$APP_DIR
EnvironmentFile=$APP_DIR/.env
ExecStart=$APP_DIR/.venv/bin/python -m app.fetcher
EOF

sudo tee /etc/systemd/system/github-star-radar-fetch.timer >/dev/null <<EOF
[Unit]
Description=Run GitHub Star Radar daily at 08:30 Asia/Shanghai

[Timer]
OnCalendar=*-*-* 08:30:00
RandomizedDelaySec=120
Persistent=true

[Install]
WantedBy=timers.target
EOF

echo "[4/6] Configuring Caddy automatic HTTPS..."
if [ -n "$HTTPS_DOMAIN" ]; then
  if ! command -v caddy >/dev/null 2>&1; then
    sudo apt-get update -qq
    sudo apt-get install -y -qq debian-keyring debian-archive-keyring apt-transport-https curl
    curl -1sLf 'https://dl.cloudsmith.io/public/caddy/stable/gpg.key' | sudo gpg --dearmor --yes -o /usr/share/keyrings/caddy-stable-archive-keyring.gpg
    curl -1sLf 'https://dl.cloudsmith.io/public/caddy/stable/debian.deb.txt' | sudo tee /etc/apt/sources.list.d/caddy-stable.list >/dev/null
    sudo apt-get update -qq && sudo apt-get install -y -qq caddy
  fi

  sudo tee /etc/caddy/Caddyfile >/dev/null <<EOF
${HTTPS_DOMAIN} {
    encode gzip zstd
    reverse_proxy 127.0.0.1:${PORT}
}
EOF
  sudo systemctl enable --now caddy
  sudo systemctl reload caddy || sudo systemctl restart caddy
fi

echo "[5/6] Ensuring firewall allows 80/443 (and closing external 8095)..."
if sudo iptables -L INPUT -n 2>/dev/null | grep -q "REJECT"; then
  for p in 80 443; do
    if ! sudo iptables -C INPUT -p tcp --dport "$p" -j ACCEPT 2>/dev/null; then
      sudo iptables -I INPUT 5 -p tcp --dport "$p" -j ACCEPT || true
    fi
  done
  sudo iptables -D INPUT -p tcp --dport "$PORT" -j ACCEPT 2>/dev/null || true
  if command -v netfilter-persistent >/dev/null 2>&1; then
    sudo netfilter-persistent save || true
  fi
fi

echo "[6/6] Restarting service, enabling timer, and running fresh fetch with Chinese translations..."
sudo systemctl daemon-reload
sudo systemctl enable --now github-star-radar-api.service
sudo systemctl restart github-star-radar-api.service
sudo systemctl enable --now github-star-radar-fetch.timer
sudo systemctl start github-star-radar-fetch.service

sleep 2
curl -fsS "http://127.0.0.1:${PORT}/api/health"
echo ""
