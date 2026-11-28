"""Reuse one authenticated task connection for scoped psql packets."""

import base64
import json
import re
import shlex
import subprocess
from decimal import Decimal


TOKEN = re.compile(r"[\w-]+", re.ASCII)
DATABASES = {"cretas_prod_db", "smartbi_prod_db"}
REMOTE = """
import json
import re
import subprocess
import sys

for line in sys.stdin:
    packet = json.loads(line)
    database = packet['database']
    if database not in ('cretas_prod_db', 'smartbi_prod_db'):
        raise SystemExit('Unsupported database')
    command = ['sudo', '-u', 'postgres', 'psql', '-X', '-qAt', '-v', 'ON_ERROR_STOP=1', '-d', database, '-f', '-']
    for key, value in packet['variables'].items():
        if not re.fullmatch(r'[\\w-]+', key, re.ASCII) or not re.fullmatch(r'[\\w-]+', value, re.ASCII):
            raise SystemExit('Unsafe SQL variable')
        command.extend(('-v', f'{key}={value}'))
    try:
        run = subprocess.run(command, input=packet['sql'].encode('utf-8'),
                             stdout=subprocess.PIPE, stderr=subprocess.PIPE, timeout=28)
        result = dict(exit_code=run.returncode, output=run.stdout.decode('utf-8'), error=run.stderr.decode('utf-8'))
    except subprocess.TimeoutExpired:
        result = dict(exit_code=124, output='', error='Scoped psql call timed out; read back before any replay')
    print(json.dumps(result), flush=True)
"""


class ScopedDatabase:
    def __init__(self, host):
        encoded = base64.b64encode(REMOTE.encode("utf-8")).decode("ascii")
        bootstrap = f"exec(__import__('base64').b64decode('{encoded}'))"
        command = ["ssh", "-o", "BatchMode=yes", "-o", "ConnectTimeout=8", "-o", "ServerAliveInterval=5",
                   "-o", "ServerAliveCountMax=3", host, shlex.join(("python3", "-u", "-c", bootstrap))]
        self.connection = subprocess.Popen(command, stdin=subprocess.PIPE, stdout=subprocess.PIPE,
                                           text=True, encoding="utf-8")

    def __enter__(self):
        return self

    def __exit__(self, *exception):
        try:
            self.connection.stdin.close()
        except BrokenPipeError:
            pass
        self.connection.stdout.close()
        try:
            self.connection.wait(timeout=6)
        except subprocess.TimeoutExpired:
            self.connection.kill()
            self.connection.wait(timeout=6)

    def rows(self, sql, variables=None, database="cretas_prod_db"):
        variables = {key: str(value) for key, value in (variables or {}).items()}
        if database not in DATABASES or not all(TOKEN.fullmatch(key) and TOKEN.fullmatch(value)
                                               for key, value in variables.items()):
            raise ValueError("Unsafe scoped psql arguments")
        packet = {"database": database, "variables": variables, "sql": sql}
        try:
            self.connection.stdin.write(json.dumps(packet) + "\n")
            self.connection.stdin.flush()
            line = self.connection.stdout.readline()
        except OSError as exc:
            raise RuntimeError("Scoped PostgreSQL connection was interrupted; read back before replay") from exc
        if not line:
            raise RuntimeError("No scoped PostgreSQL acknowledgement; read back before replay")
        result = json.loads(line)
        if result["exit_code"] != 0:
            raise RuntimeError(result["error"])
        return [json.loads(row, parse_float=Decimal) for row in result["output"].splitlines() if row]
