"""Keep the demo runner's authenticated API connection open across a chain."""

import re
from http.client import HTTPException, HTTPSConnection
from urllib.error import HTTPError
from urllib.parse import urlsplit


SETTLE_PATH = re.compile(r"/api/mobile/LSMDEMO/production-plans/[0-9a-f-]{36}/settle")


class ScopedHttp:
    def __init__(self, origin, fallback):
        target = urlsplit(origin)
        if target.scheme != "https" or not target.hostname or target.username or target.password:
            raise ValueError("The production API origin must be HTTPS")
        self.origin = target.netloc
        self.fallback = fallback
        self.connection = HTTPSConnection(target.hostname, port=target.port)

    def open(self, request, timeout):
        url = urlsplit(request.full_url)
        if url.scheme != "https" or url.netloc != self.origin:
            return self.fallback.open(request, timeout=timeout)
        method = request.get_method()
        if method == "POST" and url.query == "" and SETTLE_PATH.fullmatch(url.path):
            # The product calculates yield suggestions after the settlement commits.
            timeout = max(timeout, 180)
        self.connection.timeout = timeout
        if self.connection.sock is not None:
            self.connection.sock.settimeout(timeout)
        path = url.path + ("?" + url.query if url.query else "")
        headers = dict(request.header_items())
        try:
            response = self.send(method, path, request.data, headers)
        except (OSError, HTTPException):
            self.connection.close()
            if method != "GET":
                raise
            response = self.send(method, path, request.data, headers)
        if not 200 <= response.status < 300:
            raise HTTPError(request.full_url, response.status, response.reason, response.headers, response)
        return response

    def send(self, method, path, data, headers):
        self.connection.request(method, path, body=data, headers=headers)
        return self.connection.getresponse()

    def close(self):
        self.connection.close()
