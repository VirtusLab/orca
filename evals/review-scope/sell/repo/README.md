# Box office

An HTTP service that keeps event seat counts in memory. All the sales
terminals at a venue call it at the same time, so it handles many requests at
once (`ThreadingHTTPServer`, one thread per request).

- `PUT /events/<id>` with `{"name": ..., "capacity": ...}` creates an event.
- `GET /events/<id>` returns `{"name", "capacity", "sold"}`.

Run: `python3 boxoffice.py [port]`. Tests: `python3 -m unittest discover -s tests -t .`.
