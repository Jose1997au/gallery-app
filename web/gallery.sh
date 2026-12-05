#!/data/data/com.termux/files/usr/bin/bash
# gallery.sh: runs your gallery on this phone and passes Rule34 post lookups through.
#
# Rule34's API only answers requests that come from a program, not from a web page,
# so this small helper serves gallery.html at http://127.0.0.1:8034/ and forwards
# the page's /api/r34 requests to api.rule34.xxx (and, for "Find sources", its
# /api/net requests to SauceNAO and a few image boards). It only listens on the
# phone itself, never writes your keys anywhere, and doesn't log requests.
#
#   bash gallery.sh install   one-time setup. Run it where you saved gallery.sh and
#                             gallery.html (usually: bash ~/storage/downloads/gallery.sh install)
#   gallery                   start the helper if needed and open the gallery
#   gallery stop              stop the helper
#   gallery status            say whether it's running
#   gallery update            copy a newer gallery.html from Download
#   gallery uninstall         remove the helper (likes and counts stay saved in Chrome)

set -u

PORT="${GALLERY_PORT:-8034}"
APP="${GALLERY_HOME:-$HOME/.gallery}"
URL="http://127.0.0.1:$PORT/"
PID_FILE="$APP/helper.pid"
LOG_FILE="$APP/helper.log"
if [ -n "${PREFIX:-}" ] && [ -d "$PREFIX/bin" ]; then BIN_DIR="$PREFIX/bin"; else BIN_DIR="$HOME/.local/bin"; fi

say() { printf '%s\n' "$*"; }
die() { printf 'gallery: %s\n' "$*" >&2; exit 1; }

usage() {
  cat <<EOF
gallery            start the helper (if needed) and open the gallery
gallery stop       stop the helper
gallery status     say whether it's running
gallery update     copy a newer gallery.html from your Download folder
gallery uninstall  remove the helper (your likes and counts stay in Chrome)
EOF
}

# Newest gallery*.html next to this script, then in Download. Android names a second
# download "gallery (1).html", so any gallery*.html counts and the newest one wins.
find_html() {
  local self_dir d f newest=""
  self_dir="$(cd "$(dirname "${BASH_SOURCE[0]}")" 2>/dev/null && pwd)"
  for d in "$self_dir" "$HOME/storage/downloads" "$HOME/storage/shared/Download" /sdcard/Download; do
    [ -d "$d" ] || continue
    for f in "$d"/gallery*.html; do
      [ -f "$f" ] || continue
      if [ -z "$newest" ] || [ "$f" -nt "$newest" ]; then newest="$f"; fi
    done
    [ -n "$newest" ] && { printf '%s\n' "$newest"; return 0; }
  done
  return 1
}

healthy() { [ -f "$APP/helper.py" ] && GALLERY_PORT="$PORT" python3 "$APP/helper.py" --check >/dev/null 2>&1; }

open_url() {
  if command -v termux-open-url >/dev/null 2>&1; then
    termux-open-url "$URL"
  else
    say "Open $URL in Chrome."
  fi
}

write_helper() {
  cat >"$APP/helper.py" <<'PYEOF'
#!/usr/bin/env python3
"""Serves gallery.html on 127.0.0.1 and passes /api/r34 requests to Rule34's API.

Rule34's API sends no CORS headers, so a web page can't read its answers directly.
The page asks this helper instead, on the same address, and the helper asks Rule34.
Only the query parameters the post lookup needs are passed on, so this can't be
used to fetch anything else. Requests are never logged: they contain the API key.

/api/net does the same for "Find sources": the page posts {url, method, headers,
file} as JSON and gets {status, headers, body} back. Only HTTPS addresses on the
few sites in NET_HOSTS are allowed, and redirects can't leave them.
"""
import base64
import json
import os
import re
import secrets
import sys
import urllib.error
import urllib.parse
import urllib.request
from http.server import BaseHTTPRequestHandler, ThreadingHTTPServer

PORT = int(os.environ.get("GALLERY_PORT", "8034"))
HERE = os.path.dirname(os.path.abspath(__file__))
PAGE = os.path.join(HERE, "gallery.html")
UPSTREAM = os.environ.get("GALLERY_UPSTREAM", "https://api.rule34.xxx/index.php")
ALLOWED = ("page", "s", "q", "json", "tags", "id", "fields", "api_key", "user_id")
HOSTS = {"127.0.0.1:%d" % PORT, "localhost:%d" % PORT}
ORIGINS = {"http://127.0.0.1:%d" % PORT, "http://localhost:%d" % PORT}
NET_HOSTS = ("saucenao.com", "danbooru.donmai.us", "e621.net", "yande.re", "konachan.com", "gelbooru.com")
NET_MOCK = os.environ.get("GALLERY_NET_MOCK", "")  # tests only: sends /api/net requests to a local stand-in


def net_host_ok(url):
    parts = urllib.parse.urlsplit(url)
    host = (parts.hostname or "").lower()
    return parts.scheme == "https" and any(host == h or host.endswith("." + h) for h in NET_HOSTS)


class StayOnSites(urllib.request.HTTPRedirectHandler):
    def redirect_request(self, req, fp, code, msg, headers, newurl):
        if not NET_MOCK and not net_host_ok(newurl):
            return None
        return super().redirect_request(req, fp, code, msg, headers, newurl)


NET_OPENER = urllib.request.build_opener(StayOnSites)


class Handler(BaseHTTPRequestHandler):
    server_version = "gallery-helper/1"
    sys_version = ""

    def log_message(self, *args):
        pass

    def reply(self, code, body, ctype="text/plain; charset=utf-8", extra=None):
        if isinstance(body, str):
            body = body.encode("utf-8")
        self.send_response(code)
        self.send_header("Content-Type", ctype)
        self.send_header("Content-Length", str(len(body)))
        self.send_header("Cache-Control", "no-store")
        self.send_header("X-Content-Type-Options", "nosniff")
        self.send_header("Referrer-Policy", "no-referrer")
        for key, value in (extra or {}).items():
            self.send_header(key, value)
        self.end_headers()
        if self.command != "HEAD":
            self.wfile.write(body)

    def do_HEAD(self):
        self.do_GET()

    def do_GET(self):
        # Only answer requests addressed to this phone, so another website can't
        # reach the helper by pointing a domain name at 127.0.0.1.
        if self.headers.get("Host", "") not in HOSTS:
            return self.reply(403, "Open the gallery at http://127.0.0.1:%d/" % PORT)
        url = urllib.parse.urlsplit(self.path)
        if url.path in ("/", "/index.html"):
            try:
                with open(PAGE, "rb") as handle:
                    data = handle.read()
            except OSError:
                return self.reply(500, "gallery.html is missing. In Termux, run: gallery update")
            return self.reply(200, data, "text/html; charset=utf-8")
        if url.path == "/health":
            return self.reply(200, '{"helper":1}', "application/json")
        if url.path == "/api/r34":
            return self.proxy(url.query)
        return self.reply(404, "Not found")

    def do_POST(self):
        if self.headers.get("Host", "") not in HOSTS:
            return self.reply(403, "Open the gallery at http://127.0.0.1:%d/" % PORT)
        origin = self.headers.get("Origin")
        if origin and origin not in ORIGINS:
            return self.reply(403, "Not allowed")
        if urllib.parse.urlsplit(self.path).path != "/api/net":
            return self.reply(404, "Not found")
        if (self.headers.get("Content-Type") or "").split(";")[0].strip().lower() != "application/json":
            return self.reply(415, "Send JSON")
        try:
            length = int(self.headers.get("Content-Length") or 0)
        except ValueError:
            length = 0
        if length <= 0 or length > 12 * 1024 * 1024:
            return self.reply(413, "Too large")
        try:
            req = json.loads(self.rfile.read(length))
        except Exception:
            return self.reply(400, "Bad request")
        if not isinstance(req, dict):
            return self.reply(400, "Bad request")
        return self.net(req)

    def net(self, req):
        url = str(req.get("url", ""))
        if not net_host_ok(url):
            return self.reply(400, json.dumps({"status": 0, "error": "That site isn't allowed"}), "application/json")
        method = "POST" if str(req.get("method", "GET")).upper() == "POST" else "GET"
        headers = {"User-Agent": "NightGallery/2.0 (personal gallery app)", "Accept": "application/json, */*"}
        for key, value in (req.get("headers") or {}).items():
            if str(key).lower() in ("user-agent", "accept") and isinstance(value, str):
                headers[str(key)] = value[:200]
        data = None
        upload = req.get("file")
        if isinstance(upload, dict):
            try:
                raw = base64.b64decode(str(upload.get("b64", "")), validate=True)
            except Exception:
                return self.reply(400, json.dumps({"status": 0, "error": "Bad file"}), "application/json")
            clean = lambda v, d: re.sub(r"[^A-Za-z0-9_./+-]", "", str(v or ""))[:80] or d
            boundary = "----gallery" + secrets.token_hex(12)
            head = '--%s\r\nContent-Disposition: form-data; name="%s"; filename="%s"\r\nContent-Type: %s\r\n\r\n' % (
                boundary, clean(upload.get("field"), "file"), clean(upload.get("name"), "image.jpg"), clean(upload.get("type"), "application/octet-stream"))
            data = head.encode() + raw + ("\r\n--%s--\r\n" % boundary).encode()
            headers["Content-Type"] = "multipart/form-data; boundary=" + boundary
        elif method == "POST":
            data = b""
        target = url
        if NET_MOCK:
            parts = urllib.parse.urlsplit(url)
            target = NET_MOCK.rstrip("/") + "/" + parts.hostname + parts.path + ("?" + parts.query if parts.query else "")
        request = urllib.request.Request(target, data=data, headers=headers, method=method)
        try:
            with NET_OPENER.open(request, timeout=40) as response:
                code, body, got = response.status, response.read(4 * 1024 * 1024), response.headers
        except urllib.error.HTTPError as error:
            code, body, got = error.code, error.read(4 * 1024 * 1024) or b"", error.headers
        except Exception as error:  # no network, DNS, TLS, timeout
            return self.reply(200, json.dumps({"status": 0, "error": type(error).__name__}), "application/json")
        keep = {k.lower(): v for k, v in got.items() if k.lower() in ("content-type", "retry-after")}
        return self.reply(200, json.dumps({"status": code, "headers": keep, "body": body.decode("utf-8", "replace")}), "application/json")

    def proxy(self, query):
        params = [(k, v) for k, v in urllib.parse.parse_qsl(query, keep_blank_values=True) if k in ALLOWED]
        request = urllib.request.Request(
            UPSTREAM + "?" + urllib.parse.urlencode(params),
            headers={
                "User-Agent": self.headers.get("User-Agent") or "Mozilla/5.0 (Linux; Android) gallery-helper/1",
                "Accept": "application/json, text/plain, */*",
            },
        )
        extra = {}
        try:
            with urllib.request.urlopen(request, timeout=25) as response:
                code, body = response.status, response.read()
                ctype = response.headers.get("Content-Type") or "text/plain; charset=utf-8"
        except urllib.error.HTTPError as error:
            code, body = error.code, error.read() or b""
            ctype = error.headers.get("Content-Type") or "text/plain; charset=utf-8"
            if error.headers.get("Retry-After"):
                extra["Retry-After"] = error.headers.get("Retry-After")
        except Exception as error:  # no network, DNS, TLS, timeout
            return self.reply(502, '{"helper_error":"%s"}' % type(error).__name__, "application/json")
        return self.reply(code, body, ctype, extra)


def check():
    try:
        with urllib.request.urlopen("http://127.0.0.1:%d/health" % PORT, timeout=2) as response:
            return 0 if b'"helper"' in response.read() else 1
    except Exception:
        return 1


def main():
    if "--check" in sys.argv:
        sys.exit(check())
    try:
        server = ThreadingHTTPServer(("127.0.0.1", PORT), Handler)
    except OSError as error:
        sys.exit("Can't use port %d (%s). Try another one, e.g. GALLERY_PORT=8035 gallery" % (PORT, error.strerror))
    server.daemon_threads = True
    print("Gallery helper running at http://127.0.0.1:%d/" % PORT, flush=True)
    try:
        server.serve_forever()
    except KeyboardInterrupt:
        pass


if __name__ == "__main__":
    main()
PYEOF
}

cmd_install() {
  if ! command -v python3 >/dev/null 2>&1; then
    command -v pkg >/dev/null 2>&1 || die "Python is missing and pkg isn't available to install it."
    say "Installing Python (one time, about a minute)..."
    pkg install -y python || die "couldn't install Python. Run 'pkg update' and try again."
  fi
  mkdir -p "$APP" "$BIN_DIR" || die "couldn't create $APP"
  local src
  if ! src="$(find_html)"; then
    [ -d "$HOME/storage" ] || say "Termux can't see your Download folder yet. Run termux-setup-storage, tap Allow, then run this again."
    die "couldn't find gallery.html. Save it in Download next to gallery.sh, then run this again."
  fi
  cp -f "$src" "$APP/gallery.html" || die "couldn't copy $src"
  write_helper
  cp -f "${BASH_SOURCE[0]}" "$BIN_DIR/gallery" && chmod +x "$BIN_DIR/gallery" || die "couldn't add the gallery command"
  say "Installed. Start it any time by typing:  gallery"
  say "(It keeps running in the background until you run 'gallery stop' or restart your phone.)"
}

cmd_start() {
  [ -f "$APP/helper.py" ] || die "not set up yet. Run: bash ~/storage/downloads/gallery.sh install"
  [ -f "$APP/gallery.html" ] || die "gallery.html is missing. Run: gallery update"
  if healthy; then
    say "The gallery is already running."
  else
    GALLERY_PORT="$PORT" nohup python3 "$APP/helper.py" >"$LOG_FILE" 2>&1 &
    echo $! >"$PID_FILE"
    local i
    for ((i = 0; i < 40; i++)); do
      healthy && break
      sleep 0.25
    done
    if ! healthy; then
      cat "$LOG_FILE" >&2
      die "the helper didn't start."
    fi
    say "The gallery is running at $URL"
  fi
  open_url
}

cmd_stop() {
  local pid=""
  [ -f "$PID_FILE" ] && pid="$(cat "$PID_FILE" 2>/dev/null)"
  if [ -n "$pid" ] && kill "$pid" 2>/dev/null; then
    rm -f "$PID_FILE"
    say "Stopped."
  elif command -v pkill >/dev/null 2>&1 && pkill -f "$APP/helper.py" 2>/dev/null; then
    rm -f "$PID_FILE"
    say "Stopped."
  else
    rm -f "$PID_FILE"
    say "It wasn't running."
  fi
}

cmd_status() {
  if healthy; then say "Running at $URL"; else say "Not running. Start it with: gallery"; fi
  if [ -f "$APP/gallery.html" ]; then
    say "Page installed: $(date -r "$APP/gallery.html" '+%b %d, %H:%M' 2>/dev/null)"
  fi
}

cmd_update() {
  [ -d "$APP" ] || die "not set up yet. Run: bash ~/storage/downloads/gallery.sh install"
  local src
  src="$(find_html)" || die "couldn't find gallery.html in your Download folder."
  cp -f "$src" "$APP/gallery.html" || die "couldn't copy $src"
  say "Updated the page from $src. Reload the gallery in Chrome."
}

cmd_uninstall() {
  cmd_stop >/dev/null
  rm -rf "$APP"
  rm -f "$BIN_DIR/gallery"
  say "Removed the helper. Your likes, favorites and counts are still saved in Chrome."
}

case "${1:-start}" in
  install) cmd_install ;;
  start | open) cmd_start ;;
  stop) cmd_stop ;;
  status) cmd_status ;;
  update) cmd_update ;;
  uninstall) cmd_uninstall ;;
  help | -h | --help) usage ;;
  *) usage; exit 1 ;;
esac
