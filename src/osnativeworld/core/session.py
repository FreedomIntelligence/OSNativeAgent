from __future__ import annotations

import threading
import uuid
from dataclasses import dataclass, field

from .activation import ActivationBuilder
from .intent_store import IntentStore
from .tool_gateway import ToolGateway
from .types import ActivationSnapshot


@dataclass
class Session:
    session_id: str
    store: IntentStore
    activation_builder: ActivationBuilder
    gateway: ToolGateway
    _lock: threading.RLock = field(default_factory=threading.RLock)

    @classmethod
    def create(cls, store: IntentStore | None = None, *, session_id: str | None = None) -> "Session":
        store = store or IntentStore()
        sid = store.create_session(session_id)
        gateway = ToolGateway(store, session_id=sid)
        builder = ActivationBuilder(store, tool_schemas=gateway.schemas())
        return cls(sid, store, builder, gateway)

    def start_activation(self, **kwargs) -> ActivationSnapshot:
        with self._lock:
            self.activation_builder.tool_schemas = self.gateway.schemas()
            return self.activation_builder.start(self.session_id, **kwargs)

    def finish_activation(self) -> None:
        self.activation_builder.finish(self.session_id)
