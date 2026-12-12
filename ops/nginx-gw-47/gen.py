"""Generate 47 gateway nginx configs from the repo copies of the 139 vhosts.

phase=http  : port 80 serves content (no TLS yet) + ACME webroot
phase=https : port 80 -> 301 (ACME kept), 443 with the Let's Encrypt cert
"""
import re
import sys
from pathlib import Path

G = Path(__file__).parent
ACME_ROOT = "/www/wwwroot/acme"
CERT = "/etc/letsencrypt/live/cretas-gw/fullchain.pem"
KEY = "/etc/letsencrypt/live/cretas-gw/privkey.pem"
PYTHON_HEADERS = {
    "X-Internal-Secret": '""',
    "X-Forwarded-For": "$remote_addr",
    "X-Real-IP": "$remote_addr",
}
NGINX_TOKEN = re.compile(r'''#[^\n]*|"(?:\\.|[^"\\])*"|'(?:\\.|[^'\\])*'|[{};]|(?:\\.|\$\{[^}]+\}|[^\s{};#'"\\])+''')


def nginx_blocks(conf):
    """Yield each block's name and direct directives with source offsets."""
    blocks = []
    words = []
    for match in NGINX_TOKEN.finditer(conf):
        token = match[0]
        if token.startswith("#"):
            continue
        if token == "{":
            blocks.append((words, []))
        elif token == "}":
            yield blocks.pop()
        elif token == ";":
            if blocks and words:
                blocks[-1][1].append((words, start, match.end()))
        else:
            if not words:
                start = match.start()
            words.append(token)
            continue
        words = []


def unquote(value):
    if len(value) >= 2 and value[0] == value[-1] and value[0] in ("\"", "'"):
        return value[1:-1]
    return value


def python_upstreams(configs):
    return {
        unquote(block[1]).lower()
        for blocks in configs.values()
        for block, directives in blocks
        if block[:1] == ["upstream"]
        and any(words[0] == "server" and unquote(words[1]).endswith(":8083")
                for words, _, _ in directives)
    }


def python_proxy(words, upstreams):
    if words[0] != "proxy_pass":
        return False
    target = unquote(words[1])
    # Runtime authorities may select Python. Require the same headers when
    # the destination cannot be established from the static configuration.
    match = re.match(r"https?://([^/?#]+)", target, re.I)
    if not match:
        return "$" in target
    authority = match[1].lower()
    return authority.endswith(":8083") or authority in upstreams or "$" in authority


def header_directives(directives, name):
    return [
        (words, start, end)
        for words, start, end in directives
        if words[0] == "proxy_set_header" and unquote(words[1]).lower() == name.lower()
    ]


def set_python_headers(conf, blocks, upstreams):
    edits = []
    for _, directives in blocks:
        proxy = next((d for d in directives if python_proxy(d[0], upstreams)), None)
        if proxy is None:
            continue
        _, start, end = proxy
        indent = re.match(r"[ \t]*", conf[conf.rfind("\n", 0, start) + 1:start])[0]
        missing = []
        for name, value in PYTHON_HEADERS.items():
            existing = header_directives(directives, name)
            directive = f"proxy_set_header {name} {value};"
            if existing:
                for _, header_start, header_end in existing:
                    edits.append((header_start, header_end, directive))
            else:
                missing.append(f"\n{indent}{directive}")
        edits.append((end, end, "".join(missing)))

    for start, end, replacement in sorted(edits, reverse=True):
        conf = conf[:start] + replacement + conf[end:]
    return conf


def check_python_headers(files):
    configs = {name: list(nginx_blocks(conf)) for name, conf in files.items()}
    upstreams = python_upstreams(configs)
    locations = 0
    valid = dict.fromkeys(PYTHON_HEADERS, 0)
    errors = []
    for filename, blocks in configs.items():
        for block, directives in blocks:
            if not any(python_proxy(words, upstreams) for words, _, _ in directives):
                continue
            locations += 1
            for name, value in PYTHON_HEADERS.items():
                headers = header_directives(directives, name)
                expected = unquote(value)
                if (block[:1] == ["location"] and len(headers) == 1
                        and len(headers[0][0]) == 3
                        and unquote(headers[0][0][2]) == expected):
                    valid[name] += 1
                else:
                    errors.append(f'{filename}: {" ".join(block)} requires exactly one {name} = {value}')

    counts = ", ".join(f"with {name}: {count}" for name, count in valid.items())
    result = f"Python proxy locations: {locations}, {counts}"
    if not locations or errors:
        raise SystemExit("\n".join([result, *errors]))
    print(result)


if sys.argv[1:2] == ["--check"]:
    directory = Path(sys.argv[2]) if len(sys.argv) > 2 else G
    configs = sorted([*directory.glob("gw-*.conf"), *directory.glob("snippets/*.conf")])
    check_python_headers({path.relative_to(directory): path.read_text(encoding="utf-8") for path in configs})
    sys.exit()

phase = sys.argv[1]
assert phase in ("http", "https")
OUT = G / "out"


def read(name):
    return (G / name).read_text(encoding="utf-8")


def local(s):
    # same machine now: talk to Java / Python over loopback
    return s.replace("http://47.100.235.168:8083", "http://127.0.0.1:8083")


def server_443_body(conf):
    """Return the inner text of the `listen 443` server block."""
    i = conf.index("listen 443")
    start = conf.rindex("{", 0, i) + 1
    depth, j = 1, start
    while depth:
        c = conf[j]
        depth += c == "{"
        depth -= c == "}"
        j += 1
    body = conf[start:j - 1]
    body = re.sub(r"^\s*listen 443[^\n]*\n", "", body, flags=re.M)
    body = re.sub(r"^\s*http2 on;\n", "", body, flags=re.M)
    body = re.sub(r"^\s*server_name[^\n]*\n", "", body, flags=re.M)
    body = re.sub(r"^\s*ssl_[^\n]*\n", "", body, flags=re.M)
    body = re.sub(r"^\s*#\s*SSL[^\n]*\n", "", body, flags=re.M)
    return local(body)


TLS = f"""    ssl_certificate {CERT};
    ssl_certificate_key {KEY};
    ssl_protocols TLSv1.2 TLSv1.3;
    ssl_ciphers HIGH:!aNULL:!MD5;
    ssl_session_cache shared:SSL:10m;
    ssl_session_timeout 1d;
"""
ACME = f"    location ^~ /.well-known/acme-challenge/ {{ root {ACME_ROOT}; default_type text/plain; }}\n"
PATH_ONLY_ACCESS = "    access_log /var/log/nginx/access.log cretas_path_only;\n"
PUBLIC_INTERNAL_API_GUARD = (
    "    # 内部接口只给本机服务间调用 (Python -> 127.0.0.1 直连 Java), 公网一律 404。\n"
    "    # ^prefix 优先于下面的正则 location 与 location /, 不依赖 X-Internal-Key 这一道闸。\n"
    "    location ^~ /api/internal/ { return 404; }\n\n"
)


def vhost(names, body, *, http_log="", app_log=""):
    names = " ".join(names)
    if phase == "http":
        return f"server {{\n    listen 80;\n    server_name {names};\n{app_log}{ACME}{body}}}\n"
    return (f"server {{\n    listen 80;\n    server_name {names};\n{http_log}{ACME}"
            f"    location / {{ return 301 https://$host$request_uri; }}\n}}\n\n"
            f"server {{\n    listen 443 ssl http2;\n    server_name {names};\n{app_log}{TLS}{body}}}\n")


admin_body = server_443_body(read("admin.cretaceousfuture.com.conf")).replace(
    "access_log /www/wwwlogs/web-admin-console.log;",
    "access_log /www/wwwlogs/web-admin-console.log cretas_path_only;",
)
assert "root /www/wwwroot/web-admin;" in admin_body

# www = official site + the same API routes as admin (the App's API base is https://www.cretaceousfuture.com)
www_body = admin_body.replace("root /www/wwwroot/web-admin;", "root /www/wwwroot/showcase/cretaceousfuture;")
www_body = www_body.replace("location / { try_files $uri $uri/ /index.html; }", "location / { try_files $uri $uri/ =404; }")
assert "try_files $uri $uri/ =404;" in www_body
public_admin_body = admin_body.replace("    location / {", PUBLIC_INTERNAL_API_GUARD + "    location / {", 1)
public_www_body = www_body.replace("    location / {", PUBLIC_INTERNAL_API_GUARD + "    location / {", 1)

api_body = server_443_body(read("api.cretaceousfuture.com.conf")).replace(
    "access_log /www/wwwlogs/api.cretaceousfuture.com.log;",
    "access_log /www/wwwlogs/api.cretaceousfuture.com.log cretas_path_only;",
)
api_fallback = "    # Proxy all requests to Java backend on 47"
assert api_fallback in api_body
api_body = api_body.replace(api_fallback, PUBLIC_INTERNAL_API_GUARD + api_fallback, 1)
ota_body = server_443_body(read("ota.cretaceousfuture.com.conf"))
gone_body = "    location / { return 410; }\n"

files = {
    "gw-10-admin.conf": vhost(["admin.cretaceousfuture.com"], public_admin_body,
                            http_log=PATH_ONLY_ACCESS, app_log=PATH_ONLY_ACCESS),
    "gw-11-www.conf": vhost(["www.cretaceousfuture.com", "cretaceousfuture.com"], public_www_body,
                          http_log=PATH_ONLY_ACCESS, app_log=PATH_ONLY_ACCESS),
    "gw-12-api.conf": vhost(["api.cretaceousfuture.com"], api_body,
                          http_log=PATH_ONLY_ACCESS),
    "gw-13-ota.conf": vhost(["ota.cretaceousfuture.com"], ota_body),
    "gw-14-centerapi.conf": vhost(["centerapi.cretaceousfuture.com"], gone_body),
    # APK download page (deploy-apk.sh publishes download-page/ here; APKs themselves live on the dl CDN)
    "gw-15-download.conf": vhost(["download.cretaceousfuture.com"],
        "    root /www/wwwroot/download;\n    index index.html;\n"
        "    location / { try_files $uri $uri/ =404; }\n"
        "    location ~* \\.html$ { add_header Cache-Control \"no-cache\"; }\n"),
    # factory operation / SOP assistant: aiassist.html from the web-admin build + food-kb chat API
    "gw-16-aiassist.conf": vhost(["aiassist.cretaceousfuture.com"],
        "    root /www/wwwroot/web-admin;\n"
        "    location = / { try_files /aiassist.html =404; add_header Cache-Control \"no-cache\"; }\n"
        "    location / { try_files $uri =404; }\n"
        "    location /api/food-kb/ {\n"
        "        proxy_pass http://cretas_python;\n"
        "        proxy_set_header Host $host;\n"
        "        proxy_set_header X-Real-IP $remote_addr;\n"
        "        proxy_set_header X-Forwarded-For $proxy_add_x_forwarded_for;\n"
        "        proxy_http_version 1.1;\n"
        "        proxy_set_header Connection \"\";\n"
        "        proxy_buffering off;\n"
        "        proxy_read_timeout 300s;\n"
        "    }\n"),
}
files["gw-00-upstream.conf"] = (
    "# 2026-11-12 gateway moved from 139 to 47.\n"
    "# cretas_backend lives in the file deploy-backend.sh rewrites on every blue-green switch.\n"
    "include /www/server/panel/vhost/nginx/_upstream_cretas.conf;\n"
    "upstream cretas_python { server 127.0.0.1:8083; keepalive 16; }\n")
# local-only vhosts the release scripts check over ssh (8086 prod web-admin, 8097 test web-admin)
files["gw-20-local-8086-8097.conf"] = (
    "server {\n    listen 127.0.0.1:8086;\n    server_name _;\n" + PATH_ONLY_ACCESS + admin_body + "}\n\n"
    "server {\n    listen 127.0.0.1:8097;\n    server_name _;\n" + PATH_ONLY_ACCESS
    + admin_body.replace("root /www/wwwroot/web-admin;", "root /www/wwwroot/web-admin-test;") + "}\n")
files["gw-01-ambiguous-map.conf"] = read("_cretas_ambiguous_path_map.conf")
files["gw-02-word-gate-map.conf"] = read("_cretas_word_gate_map.conf")
files["gw-03-access-log.conf"] = read("gw-03-access-log.conf")
# The 47 gateway added LSMDEMO after migrating from the archived 139 input.
files["snippets/smart-bi-routing.conf"] = local(read("smart-bi-routing.conf")).replace(
    "|FOOD_0000_001|TEST_0000_001)", "|FOOD_0000_001|LSMDEMO|TEST_0000_001)",
)
files["snippets/block-ambiguous-path.conf"] = read("block-ambiguous-path.conf")
configs = {name: list(nginx_blocks(conf)) for name, conf in files.items()}
upstreams = python_upstreams(configs)
files = {name: set_python_headers(conf, configs[name], upstreams) for name, conf in files.items()}
check_python_headers(files)
(OUT / "snippets").mkdir(parents=True, exist_ok=True)
for name, conf in files.items():
    (OUT / name).write_text(conf, encoding="utf-8", newline="\n")
print("generated", phase, sorted(files))
