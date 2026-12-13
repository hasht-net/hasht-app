#!/bin/sh
# Exercise the production navigation delegate in a host WKWebView, without Capacitor or a simulator.
set -eu
cd "$(dirname "$0")/.."
out="$(mktemp -d)"
trap 'rm -rf "$out"' EXIT
python3 - "$out" <<'PYTHON'
from pathlib import Path
import http.server
import subprocess
import sys
import threading

out = Path(sys.argv[1])
source = Path("ios/App/App/MainViewController.swift").read_text()
plugin = Path("ios/App/App/ServerConfigPlugin.swift").read_text()
url_origin = plugin[plugin.index("    static func originKey(_ url: URL)"):plugin.index("    private func append(")]
frame_origin = plugin[plugin.index("    static func originKey(_ origin: WKSecurityOrigin)"):plugin.index("    /// Settles the caller")]
delegate = source[source.index("private final class RecoveryNavigationDelegate:"):]
tests = Path("scripts/load-recovery-ios-test.swift").read_text()
(out / "main.swift").write_text(
    "import AppKit\nimport WebKit\nimport Foundation\n"
    + "enum ServerConfigPlugin {\n" + url_origin + "}\n"
    + "enum PluginCallGate {\n" + frame_origin + "}\n"
    + delegate + tests
)
subprocess.run(["swiftc", "-swift-version", "5", "-module-cache-path", str(out / "modules"),
                str(out / "main.swift"), "-o", str(out / "recovery-test")], check=True)

class Handler(http.server.BaseHTTPRequestHandler):
    def log_message(self, *args):
        pass

    def do_GET(self):
        if self.path == "/mounted":
            body = """<div id="app"><p>Ready</p></div>
                <script>window.webkit.messageHandlers.recoveryTest.postMessage(true)</script>"""
        else:
            body = '<div id="app"></div>'
        data = ("<!doctype html><html><body>" + body + "</body></html>").encode()
        self.send_response(200)
        self.send_header("Content-Type", "text/html")
        self.send_header("Content-Length", str(len(data)))
        self.end_headers()
        self.wfile.write(data)

server = http.server.ThreadingHTTPServer(("127.0.0.1", 0), Handler)
threading.Thread(target=server.serve_forever, daemon=True).start()
try:
    subprocess.run([str(out / "recovery-test"), f"http://127.0.0.1:{server.server_port}"],
                   timeout=45, check=True)
finally:
    server.shutdown()
PYTHON
