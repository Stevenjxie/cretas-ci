#!/usr/bin/env python3
"""Create private local sandbox settings. Never reads/copies production secrets."""
import argparse
import hashlib
import json
import secrets
import shutil
import subprocess
import sys
import uuid
from pathlib import Path
from orchestrator import atomic_json
from slot_identity import SlotIdentity, validate_ports
from node_credentials import issue_node_token

WINDOWS_PRIVATE_ROOT = Path('C:/Users/Steve/Documents/F006演示-20261105')
LINUX_PRIVATE_ROOT = Path('/var/lib/cretas/f006-demo-sandbox')

def _platform_kind(platform_name=None):
    value = platform_name or sys.platform
    if value.startswith('win'):
        return 'windows'
    if value.startswith('linux'):
        return 'linux'
    raise RuntimeError('private configuration is supported only on Windows or Linux')

def _under_git(path):
    return any((parent / '.git').exists() for parent in (path, *path.parents))

def _approved_root(root, platform_name=None):
    """Return a new root below the platform's fixed, non-production parent."""
    kind = _platform_kind(platform_name)
    root = Path(root)
    if not root.is_absolute():
        raise RuntimeError('private root must be a new absolute directory')
    if kind == 'linux' and _under_git(root):
        raise RuntimeError('private configuration must stay outside Git')
    if kind == 'windows':
        root = root.resolve()
        private_root = WINDOWS_PRIVATE_ROOT.resolve()
        if root == private_root or not root.is_relative_to(private_root) or _under_git(root):
            raise RuntimeError('private configuration must stay outside Git under the F006 private task directory')
        if root.exists():
            raise RuntimeError('private root must be a new absolute directory')
        return root
    private_root = LINUX_PRIVATE_ROOT
    if root == private_root:
        raise RuntimeError('Linux private root itself is not an allowed slot')
    if root.parent != private_root:
        raise RuntimeError('Linux private root must be a direct child of the approved directory')
    if private_root.is_symlink() or private_root.resolve(strict=False) != private_root:
        raise RuntimeError('Linux private root must not be a symlink')
    if root.exists():
        raise RuntimeError('private root must be a new absolute directory')
    if root.resolve(strict=False) != root:
        raise RuntimeError('Linux private root may not escape through a symlink')
    if _under_git(root):
        raise RuntimeError('private configuration must stay outside Git')
    return root

def _private_mode(path, mode, platform_name):
    if _platform_kind(platform_name) == 'linux':
        Path(path).chmod(mode)

def create(root, jar, baseline, fingerprint, platform_name=None, *, identity=SlotIdentity(),
           manager_port=10041, java_port=10040, redis_port=6387):
    kind = _platform_kind(platform_name)
    root = _approved_root(root, kind)
    if not jar.is_file() or not (baseline/'manifest.json').is_file(): raise RuntimeError('JAR and verified baseline are required')
    if len(fingerprint) != 64 or any(c not in '0123456789abcdef' for c in fingerprint): raise RuntimeError('production signing-key fingerprint is required, never the key')
    validate_ports(identity, manager_port, java_port, redis_port)
    baseline_manifest = json.loads((baseline/'manifest.json').read_text(encoding='utf-8'))
    if (baseline_manifest.get('tenant') != identity.factory_id
            or baseline_manifest.get('actorId', 1309 if identity == SlotIdentity() else None) != identity.actor_id):
        raise RuntimeError('baseline factory or actor does not match the new slot')
    root.mkdir(mode=0o700)
    _private_mode(root, 0o700, kind)
    if kind == 'windows':
        user = subprocess.run(['whoami'],capture_output=True,text=True,check=True).stdout.strip()
        subprocess.run(['icacls',str(root),'/inheritance:r','/grant:r',user+':(OI)(CI)F','SYSTEM:(OI)(CI)F'],capture_output=True,check=True)
    private_jar = root/'app.jar'; shutil.copyfile(jar,private_jar); _private_mode(private_jar,0o600,kind)
    pg_password = secrets.token_urlsafe(48); signing_key = secrets.token_urlsafe(64); control_key = secrets.token_urlsafe(48)
    token = issue_node_token(signing_key, identity=identity)
    properties = {
        'server.port':'10040','server.address':'0.0.0.0','spring.profiles.include':'pg','spring.datasource.url':identity.jdbc_url,
        'spring.datasource.username':'cretas_sandbox','spring.datasource.password':pg_password,
        'spring.datasource.driver-class-name':'org.postgresql.Driver', 'spring.jpa.properties.hibernate.dialect':'org.hibernate.dialect.PostgreSQLDialect',
        'camera.save.path':'/opt/app/data/camera-images',
        'spring.jpa.hibernate.ddl-auto':'validate','spring.flyway.enabled':'false','spring.jpa.show-sql':'false',
        'spring.data.redis.host':'redis','spring.data.redis.port':'6379','spring.data.redis.database':'0',
        'spring.redis.host':'redis','spring.redis.port':'6379','spring.redis.database':'0',
        'cretas.jwt.secret':signing_key,'cretas.demo-sandbox.node.enabled':'true','cretas.demo.sandbox.enabled':'false',
        'cretas.demo.sandbox.production-jwt-sha256':fingerprint,'aliyun.oss.enabled':'false','smartbi.postgres.enabled':'false',
        'cretas.ai.service.url':'http://127.0.0.1:9','cretas.python.base-url':'http://127.0.0.1:9',
        'python-smartbi.url':'http://127.0.0.1:9','grpc.client.embedding-service.address':'static://127.0.0.1:9',
        'logging.file.name':'/opt/app/data/sandbox.log','logging.file.path':'/opt/app/data/logs','spring.lifecycle.timeout-per-shutdown-phase':'20s',
    }
    properties.update({'cretas.demo-sandbox.node.factory-id':identity.factory_id,
        'cretas.demo-sandbox.node.actor-id':str(identity.actor_id),
        'cretas.demo-sandbox.node.actor-username':identity.actor_username,
        'cretas.demo-sandbox.node.slot':identity.name})
    property_file = root/'application-sandbox.properties'
    property_file.write_text('\n'.join(k+'='+v for k,v in properties.items())+'\n',encoding='utf-8')
    _private_mode(property_file,0o600,kind)
    ops = {**identity.fields(), **identity.topology(), 'db_name':identity.database,
        'manager_port':manager_port,'java_port':java_port,'redis_port':redis_port,
        'pg_user':'cretas_sandbox','pg_password':pg_password,'instance_id':str(uuid.uuid4()),'identity_path':str(root/'physical-identity.private.json'),
        'baseline_dir':str(baseline),'java_jar':str(private_jar),'java_properties':str(property_file),'baseline_proof_path':str(root/'baseline-proof.private.json')}
    ops_file = root/'orchestrator.private.json'; atomic_json(ops_file,ops); _private_mode(ops_file,0o600,kind)
    runtime = {**identity.fields(), 'listen_host':'127.0.0.1','listen_port':manager_port,'allowed_actor_id':identity.actor_id,'strict_security':True,
        'control_key':control_key,'sandbox_bearer_token':token,'java_base_url':f'http://127.0.0.1:{java_port}','sandbox_base_url':'http://127.0.0.1:10040',
        'sandbox_db_name':identity.database,'pg_access_mode':'DOCKER_EXEC_ONLY','sandbox_redis_port':redis_port,'sandbox_java_port':java_port,
        'manifest_path':str(root/'sessions.private.json'),'sandbox_file_root':str(root/'files'),'orchestrator_config_path':str(ops_file)}
    runtime_file = root/'runtime.private.json'; atomic_json(runtime_file,runtime); _private_mode(runtime_file,0o600,kind)
    return {'root':str(root),'jarSha256':hashlib.sha256(private_jar.read_bytes()).hexdigest()}

if __name__ == '__main__':
    parser = argparse.ArgumentParser(); parser.add_argument('--root',required=True); parser.add_argument('--jar',required=True)
    parser.add_argument('--baseline',required=True); parser.add_argument('--production-fingerprint-file',required=True)
    parser.add_argument('--factory-id', default='F006'); parser.add_argument('--actor-id', type=int)
    parser.add_argument('--actor-username'); parser.add_argument('--slot')
    parser.add_argument('--manager-port', type=int, default=10041); parser.add_argument('--java-port', type=int, default=10040)
    parser.add_argument('--redis-port', type=int, default=6387); args = parser.parse_args()
    identity = SlotIdentity() if args.factory_id == 'F006' and args.actor_id is None else SlotIdentity(
        args.factory_id, args.actor_id, args.actor_username, args.slot)
    fingerprint = json.loads(Path(args.production_fingerprint_file).read_text(encoding='utf-8'))['sha256']
    print(json.dumps(create(Path(args.root).resolve(),Path(args.jar).resolve(),Path(args.baseline).resolve(),fingerprint,
        identity=identity, manager_port=args.manager_port, java_port=args.java_port, redis_port=args.redis_port)))
