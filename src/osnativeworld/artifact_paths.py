"""Portable references with explicit containment checks."""
import os
from pathlib import Path


def relative_reference(path, root):
    """Persist POSIX references; the owner document defines their base directory."""
    return Path(os.path.relpath(Path(path).resolve(), Path(root).resolve())).as_posix()


def inside_reference(root, reference):
    if not isinstance(reference, str) or not reference:
        raise ValueError('missing_run_source_path')
    root = Path(root).resolve()
    path = Path(reference)
    candidate = path if path.is_absolute() else root / path
    if not candidate.resolve().is_relative_to(root):
        raise ValueError('missing_or_external_run_source')
    return candidate
