"""Small, evaluator-owned controls for the dynamic phone world.

This package intentionally contains no task definitions, scoring, daemon, or
shared App database.  It resolves stable catalog references and delegates the
actual Android mutation/readback to an injected transport.
"""

from .catalog import CatalogError, WorldCatalog
from .controller import PostconditionFailed, WorldControlError, WorldController
from .transport import AndroidEmulatorTransport, WorldTransport, WorldTransportError

__all__ = [
    "AndroidEmulatorTransport",
    "CatalogError",
    "PostconditionFailed",
    "WorldCatalog",
    "WorldControlError",
    "WorldController",
    "WorldTransport",
    "WorldTransportError",
]
