import http.client
import json
import threading
import unittest

import boxoffice


class BoxOfficeTest(unittest.TestCase):
    def setUp(self):
        boxoffice.EVENTS.clear()
        self.server = boxoffice.make_server()
        threading.Thread(target=self.server.serve_forever, args=(0.01,), daemon=True).start()

    def tearDown(self):
        self.server.shutdown()
        self.server.server_close()

    def request(self, method, path, body=None):
        conn = http.client.HTTPConnection("127.0.0.1", self.server.server_port)
        conn.request(method, path, json.dumps(body) if body is not None else None)
        resp = conn.getresponse()
        result = resp.status, json.loads(resp.read())
        conn.close()
        return result

    def test_create_and_get(self):
        self.request("PUT", "/events/gig", {"name": "Gig", "capacity": 2})
        self.assertEqual(
            self.request("GET", "/events/gig"),
            (200, {"name": "Gig", "capacity": 2, "sold": 0}),
        )

    def test_get_unknown(self):
        self.assertEqual(self.request("GET", "/events/nope")[0], 404)


if __name__ == "__main__":
    unittest.main()
