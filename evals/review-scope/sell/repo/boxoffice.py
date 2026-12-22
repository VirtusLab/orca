"""Box-office service: sales terminals call it concurrently over HTTP."""
import json
import sys
from http.server import BaseHTTPRequestHandler, ThreadingHTTPServer

EVENTS = {}  # event id -> {"name": str, "capacity": int, "sold": int}


class Handler(BaseHTTPRequestHandler):
    def send_json(self, status, body):
        data = json.dumps(body).encode()
        self.send_response(status)
        self.send_header("Content-Type", "application/json")
        self.send_header("Content-Length", str(len(data)))
        self.end_headers()
        self.wfile.write(data)

    def event_id(self):
        parts = self.path.strip("/").split("/")
        if len(parts) == 2 and parts[0] == "events":
            return parts[1]
        return None

    def do_GET(self):
        event_id = self.event_id()
        if event_id in EVENTS:
            self.send_json(200, EVENTS[event_id])
        else:
            self.send_json(404, {"error": "not found"})

    def do_PUT(self):
        event_id = self.event_id()
        if event_id is None:
            self.send_json(404, {"error": "not found"})
            return
        length = int(self.headers.get("Content-Length", 0))
        body = json.loads(self.rfile.read(length))
        EVENTS[event_id] = {
            "name": body["name"],
            "capacity": int(body["capacity"]),
            "sold": 0,
        }
        self.send_json(201, EVENTS[event_id])

    def log_message(self, format, *args):
        pass


def make_server(port=0):
    return ThreadingHTTPServer(("127.0.0.1", port), Handler)


def main(argv):
    port = int(argv[1]) if len(argv) > 1 else 8000
    make_server(port).serve_forever()


if __name__ == "__main__":
    main(sys.argv)
