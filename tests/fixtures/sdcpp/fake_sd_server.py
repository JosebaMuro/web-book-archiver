"""sd-server de mentira para las pruebas: mismas opciones y API OpenAI que stable-diffusion.cpp."""
import base64
import io
import json
import sys
from http.server import BaseHTTPRequestHandler, HTTPServer

from PIL import Image

args = sys.argv[1:]
port = int(args[args.index("--listen-port") + 1])
model = args[args.index("-m") + 1]
assert args[args.index("--steps") + 1] == "4"
LOG = model + ".log"


def png():
    buf = io.BytesIO()
    Image.new("RGB", (512, 512), (200, 50, 50)).save(buf, "PNG")
    return base64.b64encode(buf.getvalue()).decode()


class H(BaseHTTPRequestHandler):
    def log_message(self, *a):
        pass

    def _send(self, d):
        b = json.dumps(d).encode()
        self.send_response(200)
        self.send_header("Content-Type", "application/json")
        self.send_header("Content-Length", str(len(b)))
        self.end_headers()
        self.wfile.write(b)

    def do_GET(self):
        self._send({"data": [{"id": "sd-turbo"}]})

    def do_POST(self):
        body = self.rfile.read(int(self.headers["Content-Length"]))
        kind = "edits" if self.path.endswith("/images/edits") else "generations"
        ok = b'name="image[]"' in body and b"\x89PNG" in body if kind == "edits" else b'"prompt"' in body
        with open(LOG, "a") as f:
            f.write(f"{kind} {ok}\n")
        self._send({"data": [{"b64_json": png()}]})


HTTPServer(("127.0.0.1", port), H).serve_forever()
