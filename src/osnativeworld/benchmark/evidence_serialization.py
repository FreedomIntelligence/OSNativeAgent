"""Serialize evaluated outcomes using only declared canonical evidence fields.

Rule evaluation still uses EvidenceDict's checked lookups. Exporting a whole
matched row must neither read undeclared App columns nor copy them to a judge.
"""
from __future__ import annotations

import copy
from dataclasses import fields, is_dataclass

from .measurement_access import EvidenceDict


def evidence_asdict(value):
    """Copy outcome dataclasses to plain containers without new scoring reads."""
    if is_dataclass(value) and not isinstance(value, type):
        return {field.name: evidence_asdict(getattr(value, field.name)) for field in fields(value)}
    if isinstance(value, EvidenceDict):
        return {
            copy.deepcopy(key): evidence_asdict(child)
            for key, child in dict.items(value)
            if value.reader is None or value.reader.node(value.path + (str(key),))[0] is not None
        }
    if isinstance(value, dict):
        return {copy.deepcopy(key): evidence_asdict(child) for key, child in value.items()}
    if isinstance(value, list):
        return [evidence_asdict(child) for child in value]
    if isinstance(value, tuple):
        return tuple(evidence_asdict(child) for child in value)
    return copy.deepcopy(value)
