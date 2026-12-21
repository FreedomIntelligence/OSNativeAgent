from __future__ import annotations

import hashlib
import subprocess
from dataclasses import dataclass
from pathlib import Path


LICENSE_NAMES = ("LICENSE", "LICENSE.txt", "LICENSE.md", "COPYING", "NOTICE")
PINNED_REVISION = "1c553fdd606474e7275f9b730f196f6020214c60"
PINNED_APK_SHA256 = "3b6e5bd7058b60a81c99bfe167aa89fa587153cf6fdeb4765dcfcec57cb016f4"
PINNED_APK_SCREENSHOT_ERROR = (
    "MobileClaw APK 0.2.0.12 disables RecordManager initialization; its WebSocket "
    "screenshot command cannot reply. Use the upstream ADB screenshot backend."
)


@dataclass(frozen=True)
class ExternalMobileClawInfo:
    root: Path
    revision: str
    agent_path: Path
    task_prompt_path: Path
    license_files: tuple[str, ...]
    task_prompt_sha256: str
    tracked_changes: tuple[str, ...] = ()

    @property
    def semantic_clean(self) -> bool:
        return not self.tracked_changes

    @property
    def revision_matches_pin(self) -> bool:
        return self.revision == PINNED_REVISION

    @property
    def publication_eligible(self) -> bool:
        return self.revision_matches_pin and "LICENSE" in self.license_files

    def public_dict(self) -> dict[str, object]:
        return {
            "root": str(self.root),
            "revision": self.revision,
            "pinned_revision": PINNED_REVISION,
            "revision_matches_pin": self.revision_matches_pin,
            "agent_path": str(self.agent_path),
            "task_prompt_path": str(self.task_prompt_path),
            "task_prompt_sha256": self.task_prompt_sha256,
            "license_files": list(self.license_files),
            "asset_decision": "adapt_and_reuse",
            "publication_eligible": self.publication_eligible,
            "semantic_clean": self.semantic_clean,
            "tracked_changes": list(self.tracked_changes),
        }


def _sha256_file(path: Path) -> str:
    return hashlib.sha256(path.read_bytes()).hexdigest()


def inspect_external_mobileclaw(root: str | Path) -> ExternalMobileClawInfo:
    resolved = Path(root).expanduser().resolve()
    agent_path = resolved / "mobileclaw" / "agent.py"
    prompt_path = resolved / "mobileclaw" / "fm" / "function_hub_local.py"
    if not agent_path.is_file():
        raise FileNotFoundError(f"MobileClaw agent module not found: {agent_path}")
    if not prompt_path.is_file():
        raise FileNotFoundError(f"MobileClaw prompt module not found: {prompt_path}")
    revision = "unknown"
    try:
        revision = subprocess.run(
            ["git", "-C", str(resolved), "rev-parse", "HEAD"],
            check=True,
            capture_output=True,
            text=True,
            timeout=10,
        ).stdout.strip()
    except (OSError, subprocess.SubprocessError):
        pass
    licenses = tuple(name for name in LICENSE_NAMES if (resolved / name).is_file())
    changes = subprocess.run(
        ["git", "-C", str(resolved), "diff", "HEAD", "--name-only"],
        capture_output=True, text=True, check=True, timeout=10,
    ).stdout.splitlines()
    return ExternalMobileClawInfo(
        root=resolved,
        revision=revision,
        agent_path=agent_path,
        task_prompt_path=prompt_path,
        license_files=licenses,
        task_prompt_sha256=_sha256_file(prompt_path),
        tracked_changes=tuple(changes),
    )
