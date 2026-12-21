"""Host runtime ports, shared by pairing, control and benchmark clients."""
import os


def runtime_ports(environ=None):
    values = os.environ if environ is None else environ
    ports = []
    for key, default in [('OSA_LINK_PORT', 37437), ('OSA_CLIENT_PORT', 37438)]:
        value = values.get(key, str(default))
        if not str(value).isascii() or not str(value).isdigit() or not 1024 <= int(value) <= 65535:
            raise ValueError(f'{key} must be an integer between 1024 and 65535')
        ports.append(int(value))
    if ports[0] == ports[1]:
        raise ValueError('Android link and control ports must differ')
    return tuple(ports)


def client_url():
    return f'http://127.0.0.1:{runtime_ports()[1]}'
