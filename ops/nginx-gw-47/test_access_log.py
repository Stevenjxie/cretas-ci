import http.client
import os
from pathlib import Path
import re
import shutil
import socket
import ssl
import subprocess
import tempfile
import time
import unittest


GATEWAY = Path(__file__).resolve().parent
VHOSTS = ("gw-10-admin.conf", "gw-11-www.conf", "gw-12-api.conf", "gw-20-local-8086-8097.conf")
NGINX = os.environ.get("NGINX_BIN") or shutil.which("nginx")
ROUTE = "/api/mobile/auth/refresh"


def available_port():
    with socket.socket() as listener:
        listener.bind(("127.0.0.1", 0))
        return listener.getsockname()[1]


@unittest.skipUnless(NGINX and shutil.which("openssl"), "nginx and openssl are required")
class AccessLogTest(unittest.TestCase):
    def test_auth_access_records_keep_the_event_without_the_query_or_referrer(self):
        with tempfile.TemporaryDirectory() as working:
            root = Path(working)
            logs = root / "logs"
            logs.mkdir()
            cert, key = root / "cert.pem", root / "key.pem"
            subprocess.run(["openssl", "req", "-x509", "-newkey", "rsa:2048", "-nodes",
                            "-keyout", str(key), "-out", str(cert), "-days", "1",
                            "-subj", "/CN=localhost"], check=True, capture_output=True)
            ports = dict(zip(("80", "443", "8086", "8097"), (available_port() for _ in range(4))))
            self.assertEqual(len(set(ports.values())), 4)
            backend_port = available_port()

            configs = []
            for name in VHOSTS:
                conf = (GATEWAY / name).read_text(encoding="utf-8")
                conf = re.sub(r"listen (?:127\.0\.0\.1:)?(80|443|8086|8097)(?=[ ;])",
                              lambda match: f"listen 127.0.0.1:{ports[match[1]]}", conf)
                conf = conf.replace("/var/log/nginx/", f"{logs}/").replace("/www/wwwlogs/", f"{logs}/")
                conf = conf.replace("/www/server/nginx/conf/snippets/", f"{GATEWAY}/snippets/")
                conf = conf.replace("/etc/letsencrypt/live/cretas-gw/fullchain.pem", str(cert))
                conf = conf.replace("/etc/letsencrypt/live/cretas-gw/privkey.pem", str(key))
                configs.append(conf)

            conf = root / "nginx.conf"
            includes = "\n".join(f'include "{GATEWAY / name}";' for name in
                                 ("gw-01-ambiguous-map.conf", "gw-02-word-gate-map.conf", "gw-03-access-log.conf"))
            conf.write_text(f"""
daemon off;
master_process off;
pid {root / 'nginx.pid'};
error_log {root / 'nginx.log'};
events {{}}
http {{
    client_body_temp_path {root / 'body'};
    proxy_temp_path {root / 'proxy'};
    fastcgi_temp_path {root / 'fastcgi'};
    uwsgi_temp_path {root / 'uwsgi'};
    scgi_temp_path {root / 'scgi'};
    {includes}
    upstream cretas_backend {{ server 127.0.0.1:{backend_port}; }}
    upstream cretas_python {{ server 127.0.0.1:{backend_port}; }}
    server {{ listen 127.0.0.1:{backend_port}; access_log off; return 204; }}
    {"".join(configs)}
}}
""", encoding="utf-8")
            command = [NGINX, "-p", str(root), "-c", str(conf)]
            checked = subprocess.run([*command, "-t"], capture_output=True, text=True)
            self.assertEqual(checked.returncode, 0, checked.stderr)
            gateway = subprocess.Popen(command, stdout=subprocess.DEVNULL, stderr=subprocess.DEVNULL)
            try:
                for _ in range(50):
                    try:
                        with socket.create_connection(("127.0.0.1", ports["80"]), timeout=0.2):
                            break
                    except OSError:
                        self.assertIsNone(gateway.poll(), (root / "nginx.log").read_text(encoding="utf-8"))
                        time.sleep(0.05)
                else:
                    self.fail("nginx did not listen on the test port")

                credential = "synthetic-refresh-access-log-fixture"
                for host in ("admin.cretaceousfuture.com", "www.cretaceousfuture.com",
                             "cretaceousfuture.com", "api.cretaceousfuture.com"):
                    self.request(ports["80"], host, credential, expected=301)
                    self.request(ports["443"], host, credential, expected=204, tls=True)
                for port in ("8086", "8097"):
                    self.request(ports[port], "localhost", credential, expected=204)
            finally:
                gateway.terminate()
                gateway.wait(timeout=10)

            paths = [logs / "access.log", logs / "api.cretaceousfuture.com.log"]
            for path in paths:
                logged = path.read_text(encoding="utf-8")
                self.assertNotIn(credential, logged)
                self.assertNotIn("refreshToken=", logged)
            records = [line for path in paths for line in path.read_text(encoding="utf-8").splitlines()
                       if f'POST {ROUTE} HTTP/1.1' in line]
            self.assertEqual(len(records), 10)
            self.assertEqual(sum('" 204 ' in record for record in records), 6)

    def request(self, port, host, credential, *, expected, tls=False):
        conn = (http.client.HTTPSConnection("127.0.0.1", port, timeout=5,
                                            context=ssl._create_unverified_context()) if tls
                else http.client.HTTPConnection("127.0.0.1", port, timeout=5))
        try:
            conn.request("POST", f"{ROUTE}?refreshToken={credential}", body="{}",
                         headers={"Host": host, "Content-Type": "application/json",
                                  "Referer": f"https://example.invalid/?ref={credential}"})
            response = conn.getresponse()
            response.read()
            self.assertEqual(response.status, expected, host)
        finally:
            conn.close()


if __name__ == "__main__":
    unittest.main(verbosity=2)
