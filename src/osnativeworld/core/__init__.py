"""Deprecated Python Agent prototype retained for historical reproduction.

This package is not imported by the current Android Adapter + DeepSeekHarness
Agent. New Agent/runtime code must not depend on its IntentStore or task model;
see ``src/osnativeworld/core/README.md`` for the ownership boundary.
"""

LEGACY_REFERENCE_IMPLEMENTATION = True

from .types import (
    ActivationEvent,
    ActivationSnapshot,
    Authorization,
    DelegatedTask,
    Decision,
    InterventionClass,
    Intent,
    IntentLifecycle,
    IntentProposal,
    ObservationReceipt,
    OperationReceipt,
    ProfileDisclosure,
    ProfileField,
    Question,
    QuestionDismissal,
    Resource,
    RunResult,
    RunStatus,
    TaskCheck,
    TaskMode,
    TaskPhase,
    ToolCall,
    ToolResult,
    ToolStatus,
    UserDirective,
)
from .intent_store import IntentStore
from .activation import ActivationBuilder
from .tool_gateway import ToolGateway
from .effect_ledger import EffectLedger
from .task_lifecycle import (
    InitialResultVerifier,
    InitialTaskVerification,
    TaskLifecycleGovernor,
)
from .orchestrator import ActivationOrchestrator, QuestionDeliveryRecovery
from .session_ingress import (
    QuestionDismisser,
    SessionIngress,
    SessionIngressResult,
    UserMessageKind,
    UserReplyDisposition,
)
from .store_event_stream import IntentStoreEventStream
from .scheduler import (
    ProactiveScheduler,
    SchedulerFailure,
    SchedulerRegistration,
    SchedulerReport,
)

__all__ = [
    "ActivationEvent", "ActivationSnapshot", "Authorization", "DelegatedTask", "Decision", "InterventionClass",
    "Intent", "IntentLifecycle", "IntentProposal", "ObservationReceipt", "OperationReceipt",
    "ProfileDisclosure", "ProfileField", "Question", "QuestionDismissal", "Resource", "RunResult", "RunStatus", "ToolCall",
    "TaskCheck", "TaskMode", "TaskPhase", "ToolResult", "ToolStatus", "UserDirective",
    "IntentStore", "ActivationBuilder", "ToolGateway", "EffectLedger",
    "InitialResultVerifier", "InitialTaskVerification", "TaskLifecycleGovernor",
    "ActivationOrchestrator", "QuestionDeliveryRecovery", "ProactiveScheduler", "SchedulerFailure", "SchedulerRegistration",
    "SchedulerReport", "QuestionDismisser", "SessionIngress", "SessionIngressResult", "UserMessageKind",
    "UserReplyDisposition", "IntentStoreEventStream",
]
