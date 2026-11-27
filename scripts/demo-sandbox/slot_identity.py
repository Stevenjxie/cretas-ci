"""Validated identity shared by the baseline, node and loopback manager."""
from dataclasses import dataclass
import re


def validate_factory(factory_id):
    if not isinstance(factory_id, str) or not re.fullmatch(r'[A-Z][A-Z0-9_]{0,31}', factory_id):
        raise ValueError('invalid sandbox factory identifier')
    return factory_id


@dataclass(frozen=True)
class SlotIdentity:
    factory_id: str = 'F006'
    actor_id: int = 1309
    actor_username: str = 'f006_admin'
    name: str = 'f006'

    def __post_init__(self):
        validate_factory(self.factory_id)
        if type(self.actor_id) is not int or not 0 < self.actor_id < 2**63:
            raise ValueError('invalid sandbox actor identifier')
        if not isinstance(self.actor_username, str) or not re.fullmatch(r'[a-zA-Z0-9_.-]{1,64}', self.actor_username):
            raise ValueError('invalid sandbox actor username')
        if not isinstance(self.name, str) or not re.fullmatch(r'[a-z0-9][a-z0-9-]{0,31}', self.name):
            raise ValueError('invalid sandbox slot name')
        if self.factory_id != 'F006' and self.name == 'f006':
            raise ValueError('the existing F006 slot is reserved')

    @classmethod
    def read(cls, config):
        if 'factory_id' not in config:
            return cls()
        return cls(config.get('factory_id'), config.get('actor_id'), config.get('actor_username'), config.get('slot'))

    @property
    def database(self):
        return self.factory_id.lower() + '_demo_sandbox'

    @property
    def jdbc_base(self):
        return 'jdbc:postgresql://postgres:5432/' + self.database

    @property
    def jdbc_url(self):
        return self.jdbc_base + '?currentSchema=public&stringtype=unspecified'

    def fields(self):
        return {'factory_id': self.factory_id, 'actor_id': self.actor_id,
                'actor_username': self.actor_username, 'slot': self.name}

    def topology(self):
        prefix = 'cretas-' + self.name + '-sandbox'
        return {'network': prefix + '-net',
                'containers': {role: prefix + '-' + role for role in ('pg', 'redis', 'java')},
                'volumes': {role: prefix + '-' + role + 'data' for role in ('pg', 'redis')}}


def validate_ports(identity, manager_port, java_port, redis_port):
    ports = (manager_port, java_port, redis_port)
    if any(type(port) is not int or not 1024 <= port <= 65535 for port in ports) or len(set(ports)) != 3:
        raise ValueError('sandbox requires three distinct loopback ports')
    legacy = (10041, 10040, 6387)
    if identity.name == 'f006' and ports != legacy:
        raise ValueError('the F006 slot retains its existing ports')
    if identity.name != 'f006' and set(ports) & set(legacy):
        raise ValueError('F006 loopback ports are reserved')
