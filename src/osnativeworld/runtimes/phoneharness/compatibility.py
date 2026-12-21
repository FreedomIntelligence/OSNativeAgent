from __future__ import annotations

import subprocess
from dataclasses import dataclass
from pathlib import Path


LICENSE_NAMES = ("LICENSE", "LICENSE.txt", "LICENSE.md", "COPYING", "NOTICE")
PINNED_REVISION = "1cdc0d963641d517f5deb687adb37332cf844e70"


@dataclass(frozen=True)
class ExternalPhoneHarnessInfo:
    root: Path
    revision: str
    client_path: Path
    license_files: tuple[str, ...]

    @property
    def publication_eligible(self) -> bool:
        # The repository asset lock currently records publication_allowed=false.
        # A newly appearing license file is not enough without a fresh audit and
        # an explicit lock-file decision change.
        return False

    @property
    def revision_matches_pin(self) -> bool:
        return self.revision == PINNED_REVISION

    def public_dict(self) -> dict[str, object]:
        return {
            "root": str(self.root),
            "revision": self.revision,
            "client_path": str(self.client_path),
            "license_files": list(self.license_files),
            "pinned_revision": PINNED_REVISION,
            "revision_matches_pin": self.revision_matches_pin,
            "asset_decision": "reject_or_unfrozen",
            "publication_eligible": self.publication_eligible,
        }


def inspect_external_phoneharness(root: str | Path) -> ExternalPhoneHarnessInfo:
    resolved = Path(root).expanduser().resolve()
    client = resolved / "phoneharness" / "model" / "client.py"
    if not client.is_file():
        raise FileNotFoundError(f"PhoneHarness model client not found: {client}")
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
    return ExternalPhoneHarnessInfo(resolved, revision, client, licenses)
