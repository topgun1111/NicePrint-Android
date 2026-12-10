"""PCShare pcprint.py wire fixtures for the Android emulator, with no printer side effects."""
import json
from http.server import BaseHTTPRequestHandler, ThreadingHTTPServer
from urllib.parse import parse_qs, urlsplit


class PcPrintFixture(BaseHTTPRequestHandler):
    def reply(self, body, status=200):
        payload = json.dumps(body).encode()
        self.send_response(status)
        self.send_header("Content-Type", "application/json")
        self.send_header("Content-Length", str(len(payload)))
        self.end_headers()
        self.wfile.write(payload)

    def do_GET(self):
        path = urlsplit(self.path).path
        if path == "/ping":
            self.reply({"ok": True, "version": "39", "name": "Fixture PC",
                        "printer": "Brother Test", "default": "Brother Test", "printers": ["Brother Test"],
                        "hard": 16.0, "trays": [{"id": 2, "name": "Tray 2"}]})
        elif path == "/jobs":
            self.reply({"ok": True, "current": None, "waiting": [{"id": 7, "name": "NicePrint.pdf",
                        "printer": "Brother Test"}], "history": []})
        elif path == "/screen":
            self.reply({"ok": True, "lines": [{"t": "Fixture queued", "k": "ok"}]})
        else:
            self.reply({"error": "Unknown endpoint"}, 404)

    def do_POST(self):
        url = urlsplit(self.path)
        query = parse_qs(url.query)
        if url.path == "/cancel" and query.get("id") == ["7"]:
            self.reply({"ok": True, "result": "ok"})
            return
        if url.path != "/print":
            self.reply({"error": "Unknown endpoint"}, 404)
            return
        expected = {"name": ["NicePrint.pdf"], "fit": ["noscale"], "paper": ["A4"], "printer": ["Brother Test"],
                    "tray": ["2"], "duplex": ["off"], "copies": ["1"]}
        if any(query.get(key) != value for key, value in expected.items()) or not query.get("key"):
            self.reply({"error": "Incorrect PC Print options"}, 400)
            return
        body = self.rfile.read(int(self.headers["Content-Length"]))
        if self.headers.get("Content-Type") != "application/pdf" or not body.startswith(b"%PDF-"):
            self.reply({"error": "Expected the prepared PDF"}, 400)
            return
        self.reply({"ok": True, "queued": True})


if __name__ == "__main__":
    ThreadingHTTPServer(("127.0.0.1", 8799), PcPrintFixture).serve_forever()
