"""MobileClaw-only model selection; never change shared Agent configuration."""
from dataclasses import replace
from pathlib import Path
from urllib.parse import urlsplit

from osnativeworld.model_config import ModelConfig, ModelConfigError, read_dotenv


WISEWK_GUI_MODEL = "wisewk-gui"
# Pinned MobileClaw's registered service origin. The provider also advertises
# api.wisewk.com; changing the origin is an explicit local setting, never fallback.
WISEWK_BASE_URL = "https://wisewk.com/v1/chat/completions/"


def is_wisewk(config):
    return config.model == WISEWK_GUI_MODEL


def load_mobileclaw_models(main, *, dotenv_path, model=None, gui_provider=None, gui_routing=None):
    path = Path(dotenv_path)
    if path.exists() and path.stat().st_mode & 0o077:
        raise ModelConfigError(f"dotenv permissions must be 0600: {path}")
    values = read_dotenv(path)
    main = replace(main, model=model or values.get("MOBILECLAW_MAIN_MODEL") or main.model)
    provider = gui_provider or values.get("MOBILECLAW_GUI_PROVIDER") or "shared"
    if provider not in {"shared", "wisewk"}:
        raise ModelConfigError("MobileClaw GUI provider must be shared or wisewk")
    routing = gui_routing or values.get("MOBILECLAW_GUI_ROUTING") or (
        "native" if provider == "wisewk" else "gpt_mobileworld")
    if routing not in {"native", "gpt_mobileworld"}:
        raise ModelConfigError("Invalid MobileClaw GUI routing")
    if provider == "shared":
        return main, main, routing
    if routing != "native":
        raise ModelConfigError("Wisewk GUI requires the pinned native MobileClaw action path")
    key = values.get("WISEWK_API_KEY", "").strip()
    if not key:
        raise ModelConfigError("WISEWK_API_KEY is required for MobileClaw Wisewk GUI")
    base = values.get("MOBILECLAW_WISEWK_BASE_URL", WISEWK_BASE_URL).strip()
    url = urlsplit(base)
    if (url.scheme != "https" or url.hostname not in {"wisewk.com", "api.wisewk.com"}
            or url.username or url.password or url.query or url.fragment
            or url.port not in (None, 443) or url.path.rstrip("/") not in ("/v1", "/v1/chat/completions")):
        raise ModelConfigError("Wisewk GUI endpoint must use an explicitly registered official HTTPS origin")
    gui = replace(main, base_url=base, api_key=key, model=WISEWK_GUI_MODEL,
                  api_format="chat_completions")
    return main, gui, routing
