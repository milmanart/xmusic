"""Generate and verify ``connect_server/nginx.xmusic.conf`` from ``cloudflare_ips.txt``."""
from __future__ import annotations

import argparse
import ipaddress
import sys
from pathlib import Path

DIR = Path(__file__).resolve().parent
IPS_FILE = DIR / "cloudflare_ips.txt"
CONF_FILE = DIR / "nginx.xmusic.conf"


def load_cidrs(path: Path = IPS_FILE) -> list[str]:
    cidrs: list[str] = []
    for raw in path.read_text(encoding="utf-8").splitlines():
        line = raw.split("#", 1)[0].strip()
        if not line:
            continue
        net = ipaddress.ip_network(line, strict=True)
        cidrs.append(str(net))
    if not cidrs:
        raise ValueError(f"No CIDRs found in {path}")
    return cidrs


def _format_groups(items: list[str], indent: str, per_line: int) -> str:
    lines = []
    for i in range(0, len(items), per_line):
        lines.append(indent + " ".join(items[i : i + per_line]))
    return "\n".join(lines)


def render_nginx(cidrs: list[str]) -> str:
    geo_block = _format_groups([f"{c} 1;" for c in cidrs], "    ", 5)
    realip_block = _format_groups([f"set_real_ip_from {c};" for c in cidrs], "    ", 3)
    return f"""# /etc/nginx/sites-available/xmusic. TLS: Cloudflare Origin CA certificate for xmusic.milmanart.win (15 years, no
# renewal; Cloudflare SSL mode Full). The key was generated on the server and never left it: /etc/ssl/xmusic/.
# Generated from connect_server/cloudflare_ips.txt by connect_server/gen_nginx.py (--write / --check).

# Traffic must come through Cloudflare (its WAF and DDoS shield in front of a 1 GB server): a request whose TCP peer
# is not a Cloudflare address (someone hitting 92.5.189.91 directly with this Host) gets the connection closed.
# Same ranges as set_real_ip_from below (https://www.cloudflare.com/ips/); generated from cloudflare_ips.txt.
geo $realip_remote_addr $xm_via_cloudflare {{
    default 0;
    127.0.0.1/32 1; ::1/128 1;
{geo_block}
}}

# Per-client limits on the Connect socket ($binary_remote_addr is the real client after real_ip below): a few
# devices behind one home NAT stay far below them, one host cannot exhaust the 128 MB broker (review item 21).
limit_conn_zone $binary_remote_addr zone=xm_ws_conn:10m;
limit_req_zone $binary_remote_addr zone=xm_ws_req:10m rate=30r/m;

server {{
    server_name xmusic.milmanart.win;
    client_max_body_size 64k;
    if ($xm_via_cloudflare = 0) {{
        return 444;
    }}

    # the real client address from Cloudflare (used for rate limits and the same-Wi-Fi hint)
{realip_block}
    real_ip_header CF-Connecting-IP;

    location = /v1/ws {{
        limit_conn xm_ws_conn 24;
        limit_req zone=xm_ws_req burst=30 nodelay;
        limit_conn_status 429;
        limit_req_status 429;
        proxy_pass http://127.0.0.1:8095;
        proxy_http_version 1.1;
        proxy_set_header Upgrade $http_upgrade;
        proxy_set_header Connection "upgrade";
        proxy_set_header Host $host;
        proxy_set_header X-Real-IP $remote_addr;
        proxy_read_timeout 90s;
        proxy_send_timeout 90s;
        proxy_buffering off;
    }}

    location = /healthz {{
        proxy_pass http://127.0.0.1:8095;
        proxy_connect_timeout 3s;
        proxy_read_timeout 5s;
    }}

    # the public homepage and privacy policy (Google's consent screen links to them); everything else is 404
    root /opt/apps/xmusic-connect/site;
    location = / {{ try_files /index.html =404; }}
    location = /privacy {{ default_type text/html; try_files /privacy.html =404; }}
    location = /style.css {{ try_files /style.css =404; }}
    location = /focus.png {{ try_files /focus.png =404; add_header Cache-Control "public, max-age=86400"; }}

    # signed updates (tools/release.py): updates/<windows|android>/latest.json(.sig) + one file of each kind.
    # The manifests and the stable download aliases must never be cached (Cloudflare skips no-cache), the
    # versioned files never change.
    location ^~ /updates/ {{
        types {{
            application/json json;
            application/zip zip;
            application/vnd.android.package-archive apk;
            application/octet-stream exe sig;
        }}
        default_type application/octet-stream;
        add_header Cache-Control "no-cache" always;
        add_header X-Content-Type-Options nosniff always;
        location ~ -[0-9][0-9.]*\\.(zip|apk|exe)$ {{
            add_header Cache-Control "public, max-age=31536000, immutable" always;
            add_header X-Content-Type-Options nosniff always;
        }}
    }}
    location = /download/windows {{ add_header Cache-Control "no-cache" always; return 302 /updates/windows/xMusic-Setup.exe; }}
    location = /download/android {{ add_header Cache-Control "no-cache" always; return 302 /updates/android/xMusic.apk; }}

    location / {{
        return 404;
    }}

    listen 443 ssl;
    listen [::]:443 ssl;
    ssl_certificate /etc/ssl/xmusic/origin.pem;
    ssl_certificate_key /etc/ssl/xmusic/origin.key;
    include /etc/letsencrypt/options-ssl-nginx.conf;
}}

server {{
    server_name xmusic.milmanart.win;
    listen 80;
    listen [::]:80;
    return 301 https://$host$request_uri;
}}
"""


def main(argv: list[str] | None = None) -> int:
    ap = argparse.ArgumentParser()
    mode = ap.add_mutually_exclusive_group(required=True)
    mode.add_argument("--write", action="store_true", help="Write nginx.xmusic.conf from cloudflare_ips.txt")
    mode.add_argument("--check", action="store_true", help="Verify nginx.xmusic.conf matches cloudflare_ips.txt")
    args = ap.parse_args(argv)
    rendered = render_nginx(load_cidrs())
    if args.write:
        CONF_FILE.write_text(rendered, encoding="utf-8", newline="\n")
        return 0
    current = CONF_FILE.read_text(encoding="utf-8") if CONF_FILE.is_file() else ""
    if current != rendered:
        print(f"{CONF_FILE} is out of date with {IPS_FILE}; run gen_nginx.py --write", file=sys.stderr)
        return 1
    return 0


if __name__ == "__main__":
    sys.exit(main(sys.argv[1:]))
