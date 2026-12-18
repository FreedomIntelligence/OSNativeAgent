"""Scorer reads and exporter checks share the same evidence field declarations.

Only canonical App/OS/media input is wrapped; derived evaluator facts stay plain.
A dict.get default never authorizes an undeclared or missing required column.
"""
from __future__ import annotations

import copy
from .measurement_contract import MeasurementContractError


class EvidenceReadError(MeasurementContractError):
    pass


class FieldReader:
    def __init__(self, fields):
        self.tree = {}
        self.reads = set()
        for field in fields:
            node = self.tree
            for part in field['path'].split('.'):
                node = node.setdefault(part, {})
            node['$field'] = field

    def node(self, path):
        node = self.tree
        normalized = []
        for part in path:
            if part in node:
                node = node[part]; normalized.append(part)
            elif '*' in node:
                node = node['*']; normalized.append('*')
            elif node.get('$field', {}).get('opaque'):
                return node, '.'.join(normalized), True
            else:
                return None, '.'.join(normalized + [str(part)]), False
        return node, '.'.join(normalized), False

    def read(self, path, present, *, default=False):
        node, normalized, opaque = self.node(path)
        if node is None:
            raise EvidenceReadError('Undeclared scoring field: ' + normalized)
        self.reads.add(normalized)
        if not present:
            spec = node.get('$field', {})
            # A queried business object can legitimately not exist. Only its
            # row columns are required; never demand that the Agent created it.
            row_lookup = '*' in normalized.split('.') and normalized.endswith('.*')
            if not row_lookup and not (default and (opaque or spec.get('optional'))):
                raise EvidenceReadError('Missing scoring field: ' + normalized)
        return node

    def wrap(self, value, path=()):
        if isinstance(value, dict):
            node, _, _ = self.node(path)
            if not value and node and node.get('$field', {}).get('type') == 'nullable_object':
                return {}  # Producer's explicit no-latest-record representation.
            return EvidenceDict({k:self.wrap(v, path+(str(k),)) for k,v in value.items()}, self, path)
        if isinstance(value, list):
            return [self.wrap(v, path+('*',)) for v in value]
        return value


class EvidenceDict(dict):
    def __init__(self, value=(), reader=None, path=()):
        super().__init__(value)
        self.reader, self.path = reader, path

    def __deepcopy__(self, memo):
        result = EvidenceDict(reader=self.reader, path=self.path)
        memo[id(self)] = result
        for key,value in dict.items(self):
            dict.__setitem__(result, key, copy.deepcopy(value, memo))
        return result

    def _read(self, key, *, default=False):
        if self.reader is not None:
            self.reader.read(self.path+(str(key),), dict.__contains__(self,key), default=default)

    def __getitem__(self, key):
        self._read(key)
        return dict.__getitem__(self,key)

    def get(self, key, default=None):
        self._read(key, default=True)
        return dict.get(self,key,default)

    def __contains__(self, key):
        self._read(key, default=True)
        return dict.__contains__(self,key)

    def __iter__(self):
        return dict.__iter__(self)

    def items(self):
        return ((key,self[key]) for key in dict.__iter__(self))

    def values(self):
        return (self[key] for key in dict.__iter__(self))

    def copy(self):
        return EvidenceDict(self.items(), self.reader, self.path)


class EvidenceEnvelope(EvidenceDict):
    """Structural copying is not a field read; explicit source lookups are."""
    def items(self):
        return dict.items(self)

    def values(self):
        return dict.values(self)

    def _read(self, key, *, default=False):
        # Shared diagnostics may ask whether an unrelated known App was
        # captured. They cannot read its records without declaring that owner.
        if (default and self.path == ('apps',) and not dict.__contains__(self,key)
                and key in self.reader.known_apps and self.reader.node(self.path+(str(key),))[0] is None):
            return
        super()._read(key, default=default)

    def __deepcopy__(self, memo):
        result = EvidenceEnvelope(reader=self.reader, path=self.path)
        memo[id(self)] = result
        for key,value in dict.items(self):
            dict.__setitem__(result,key,copy.deepcopy(value,memo))
        return result


def protect_snapshots(snapshots, fields):
    """Enforce declarations for canonical reads while retaining plain derived facts."""
    from .measurement_contract import read, CAPABILITIES
    reader = FieldReader(fields)
    reader.known_apps = {field['path'].split('.')[1] for specs in read(CAPABILITIES)['apps'].values()
                         for field in specs if field['path'].startswith('apps.')}
    result = copy.deepcopy(snapshots)
    for snapshot in result.values():
        for root in ('apps','system','media'):
            source = snapshot.get(root)
            if not isinstance(source,dict):
                continue
            values = {}
            for name,value in source.items():
                values[name] = (reader.wrap(value,(root,name))
                               if reader.node((root,name))[0] is not None else value)
            snapshot[root] = EvidenceEnvelope(values,reader,(root,))
    return result, reader
