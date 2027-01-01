#!/bin/sh
# Fresh Ubuntu host, public IPv4, systemd and dedicated ports 80/443.
set -eu
cd "$(dirname "$0")"
ip=${1:?Usage: sh install-vps.sh PUBLIC_IPV4 [snapshot.sqlite]}
snapshot=${2:-}
data=/var/lib/tato-sync
acme=/opt/tato-acme/bin/certbot
site=/etc/nginx/sites-available/tato-sync
test "$(id -u)" = 0 || { echo 'Run as root' >&2; exit 1; }
python3 -c 'import ipaddress,sys; ipaddress.IPv4Address(sys.argv[1])' "$ip"
test -s ./tato-sync || { echo 'Place the Linux tato-sync executable next to this script' >&2; exit 1; }
if test -e "$data/directory.sqlite" || test -e /etc/systemd/system/tato-sync.service; then
    echo 'Existing service or library found. Use a fresh host.' >&2
    exit 1
fi
if test -n "$snapshot"; then
    python3 - "$snapshot" <<'PY'
import pathlib, sqlite3, sys
path = pathlib.Path(sys.argv[1]).resolve(strict=True)
db = sqlite3.connect(path.as_uri() + '?mode=ro&immutable=1', uri=True)
if db.execute('pragma integrity_check').fetchone() != ('ok',):
    sys.exit('Invalid snapshot')
for table in ('devices', 'codes', 'leases'):
    if db.execute('select count(*) from ' + table).fetchone()[0]:
        sys.exit('Use a sanitized local snapshot')
print('Snapshot operations:', db.execute('select count(*) from changes').fetchone()[0])
PY
fi
apt-get update
apt-get install -y --no-install-recommends nginx-light python3-venv curl
python3 -m venv /opt/tato-acme
/opt/tato-acme/bin/pip install 'certbot>=5.4'
mkdir -p /var/www/tato
cat > "$site" <<EOF
server {
    listen 80;
    server_name $ip;
    location /.well-known/acme-challenge/ { root /var/www/tato; }
    location / { return 404; }
}
EOF
ln -sf "$site" /etc/nginx/sites-enabled/tato-sync
nginx -t
systemctl enable --now nginx
systemctl reload nginx
"$acme" certonly -n --agree-tos --register-unsafely-without-email --webroot -w /var/www/tato --preferred-profile shortlived --ip-address "$ip"
cat >> "$site" <<EOF
server {
    listen 443 ssl default_server;
    server_name $ip;
    ssl_certificate /etc/letsencrypt/live/$ip/fullchain.pem;
    ssl_certificate_key /etc/letsencrypt/live/$ip/privkey.pem;
    ssl_protocols TLSv1.2 TLSv1.3;
    access_log off;
    client_max_body_size 6m;
    location /v1/ {
        proxy_pass http://127.0.0.1:8732;
        proxy_http_version 1.1;
        proxy_buffering off;
        proxy_request_buffering off;
    }
    location / { return 404; }
}
EOF
nginx -t
systemctl reload nginx
cat > /etc/systemd/system/tato-renew.service <<EOF
[Service]
Type=oneshot
ExecStart=$acme renew --quiet --no-random-sleep-on-renew --cert-name $ip --deploy-hook "systemctl reload nginx"
EOF
cat > /etc/systemd/system/tato-renew.timer <<'EOF'
[Timer]
OnCalendar=*-*-* 00,06,12,18:00:00
RandomizedDelaySec=900
Persistent=true
[Install]
WantedBy=timers.target
EOF
id -u tato-sync >/dev/null 2>&1 || useradd --system --home-dir "$data" --shell /usr/sbin/nologin tato-sync
install -m755 ./tato-sync /usr/local/bin/tato-sync
install -d -m700 -o tato-sync -g tato-sync "$data"
if test -n "$snapshot"; then
    install -m600 -o tato-sync -g tato-sync "$snapshot" "$data/directory.sqlite"
fi
cat > /etc/systemd/system/tato-sync.service <<'EOF'
[Unit]
After=network.target
[Service]
User=tato-sync
StateDirectory=tato-sync
StateDirectoryMode=0700
UMask=0077
EnvironmentFile=-/etc/tato-sync.env
ExecStart=/usr/local/bin/tato-sync --data /var/lib/tato-sync serve
Restart=on-failure
RestartSec=5
MemoryMax=128M
NoNewPrivileges=yes
PrivateTmp=yes
ProtectSystem=strict
ProtectHome=yes
[Install]
WantedBy=multi-user.target
EOF
systemctl daemon-reload
systemctl enable --now tato-sync tato-renew.timer
systemctl is-active tato-sync tato-renew.timer
echo "Server: https://$ip"
echo 'Generate a pairing code with:'
echo 'runuser -u tato-sync -- /usr/local/bin/tato-sync --data /var/lib/tato-sync pair --admin'
