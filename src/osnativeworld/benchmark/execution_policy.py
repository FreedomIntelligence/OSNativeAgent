"""Public execution policy. Historical source equality is an opt-in audit."""
from contextlib import contextmanager
from contextvars import ContextVar
import os

_SELECTED = ContextVar('osnative_validation', default=None)


def validation_mode():
    mode = _SELECTED.get() or os.environ.get('OSNATIVE_VALIDATION', 'standard')
    if mode not in {'standard', 'audit'}:
        raise ValueError('validation must be standard or audit')
    return mode


def audit_enabled():
    return validation_mode() == 'audit'


@contextmanager
def validation_policy(mode):
    if mode not in {'standard', 'audit'}:
        raise ValueError('validation must be standard or audit')
    token = _SELECTED.set(mode)
    try:
        yield
    finally:
        _SELECTED.reset(token)
