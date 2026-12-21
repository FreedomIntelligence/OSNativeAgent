"""MobileWorld GUI delegation for MobileClaw.

MobileClaw owns planning, memory, the serve loop, and device-subtask boundaries.
"""
from __future__ import annotations

import base64
import io
import hashlib
from pathlib import Path
from types import MethodType, SimpleNamespace

from osnativeworld.benchmark.gui_common import frozen_phone_app_identities
from osnativeworld.benchmark.lifecycle_evidence import LifecycleJournal
from .native import NativeMobileClawSubject
from .public_ui import UI_TREE_PROTOCOL, capture_ui_tree, attach_current_ui_tree
from .execution_limits import MAX_GUI_SUBTASK_STEPS, positive_call_limit
from .node_click import (NODE_CLICK_PROTOCOL, NODE_CLICK_PROMPT, NodeClickError,
                         resolve_node_click, verify_node_unchanged, replace_response_action)


ROUTING_PROTOCOL = "mobileclaw.gpt_mobileworld_gui.v1"
ROUTING_POLICIES = ("gpt_mobileworld", "native")


def select_gui_backend(gui_model, policy="gpt_mobileworld"):
    if policy not in ROUTING_POLICIES:
        raise ValueError("Unknown MobileClaw GUI routing policy")
    name = str(gui_model).strip().lower().rsplit("/", 1)[-1]
    return "mobileworld" if policy == "gpt_mobileworld" and name.startswith("gpt-") else "native"


def gui_route_identity(mobileworld_root):
    from . import (execution_limits, history, native, notifications,
                   model_transport, message_handoff, task_stack, user_channel, activation_support, fresh_memory, public_ui, node_click)
    from osnativeworld.benchmark.mobileworld_gui import inspect_mobileworld_source
    from osnativeworld.benchmark import mobileworld_gui, mobileworld_phone, agent_polling
    info = inspect_mobileworld_source(mobileworld_root)
    if not info.semantic_clean or not info.revision_matches_pin:
        raise ValueError("MobileWorld GUI must use its clean pinned source")
    paths = [Path(__file__), Path(history.__file__), Path(native.__file__), Path(execution_limits.__file__),
             Path(message_handoff.__file__), Path(task_stack.__file__), Path(user_channel.__file__),
             Path(activation_support.__file__), Path(fresh_memory.__file__), Path(public_ui.__file__), Path(node_click.__file__), Path(agent_polling.__file__),
             Path(notifications.__file__), Path(model_transport.__file__),
             Path(mobileworld_gui.__file__), Path(mobileworld_phone.__file__),
             info.root / "src/mobile_world/agents/implementations/general_e2e_agent.py",
             info.root / "src/mobile_world/agents/utils/prompts/general_e2e.py",
             info.root / "src/mobile_world/runtime/controller.py"]
    return {"protocol": ROUTING_PROTOCOL, "revision": info.revision,
            "source_hashes": {p.name: hashlib.sha256(p.read_bytes()).hexdigest() for p in paths}}


def validate_gui_acceptance(value, *, mobileworld_root, model):
    if (value.get("identity") != gui_route_identity(mobileworld_root)
            or value.get("model") != model or value.get("passed") is not True
            or value.get("model_calls") != 0 or value.get("mode") != "deterministic_phone_acceptance"
            or value.get("checks", {}).get("actual_coordinate_target") is not True
            or value.get("checks", {}).get("keyboard_readback") is not True
            or value.get("checks", {}).get("long_history_gui_text_return") is not True
            or value.get("checks", {}).get("long_history_gui_image_return") is not True
            or value.get("checks", {}).get("long_history_planner_steps") is not True
            or value.get("checks", {}).get("public_ui_tree_model_coordinates") is not True
            or value.get("checks", {}).get("public_ui_tree_gui_only") is not True
            or value.get("checks", {}).get("public_node_click_controller") is not True
            or value.get("cleanup_verified") is not True):
        raise ValueError("Fresh matching MobileClaw/MobileWorld GUI acceptance is required")


class MobileWorldGuiExecutor:
    def __init__(self, subject, source_root):
        from osnativeworld.benchmark.mobileworld_gui import load_mobileworld_modules
        from loguru import logger

        self.subject = subject
        self.source, self.modules = load_mobileworld_modules(source_root)
        logger.disable("mobile_world")
        self.env = None
        self.policy = None
        self._step_error = None
        self._closed = False
        self.journal = LifecycleJournal(subject.trace.run_dir / "mobileworld-gui-lifecycle")
        self.checkpoint = self.journal.checkpoint("keyboard")
        self.evidence = {"prepared": False, "restored": False}
        self.current_ui_tree = None
        self._node_click_feedback = None
        self._node_click_original = None
        self._node_click_error = None

    def prepare(self):
        from osnativeworld.benchmark.mobileworld_gui import MobileWorldAdbEnv
        from osnativeworld.benchmark.mobileworld_phone import ADB_KEYBOARD_IME

        s = self.subject
        self._node_click_feedback = None
        if self.env is None:
            trace = SimpleNamespace(run_dir=s.trace.run_dir,
                record=lambda kind, **data: s.record(kind, **s._safe(data)))
            self.env = MobileWorldAdbEnv(trace, session_id=s.trace.run_dir.name,
                budget_ledger=s.budget, serial=s.serial, adb_path=s.adb,
                source_root=self.source.root)
            # Add actual public launcher labels to this controller instance only.
            for row in s.public_app_directory or []:
                self.env.phone._module.APP_LOWER_DICT[row["launcher_label"].lower()] = row["package"]
            self.env.settle_user = self._settle_user
            phone = self.env.phone
            self.evidence.update(
                previous_ime=phone._adb("shell", "settings", "get", "secure", "default_input_method"),
                keyboard_was_enabled=ADB_KEYBOARD_IME in phone._adb("shell", "ime", "list", "-s").splitlines())
            self.checkpoint(self.evidence)  # Durable before the first setting write.
        if not self.evidence["prepared"]:
            self.evidence["preparation"] = dict(self.env.phone.prepare())
            self.evidence["prepared"] = True
            self.checkpoint(self.evidence)
        self.display_size = self.env.phone.display_size()
        self.model_size = tuple(max(1, int(side * min(1.0, 1920 / max(self.display_size))))
                                for side in self.display_size)

    def _settle_user(self):
        pump = self.subject._user_actor_pump
        if pump is not None:
            pump.wait_until_idle()
            pump.raise_if_failed()

    def _new_policy(self, task, history_n_images):
        s = self.subject
        self.policy = self.modules.general_e2e.GeneralE2EAgentMCP(
            model_name=s.agent.config.custom_gui_vlm_name,
            llm_base_url=s.gui_config.base_url, api_key=s.gui_config.api_key,
            observation_type="screenshot", tools=[], scale_factor=self.model_size,
            runtime_conf={"history_n_images": history_n_images, "temperature": None})
        if self.policy.scale_factor != self.model_size or self.policy.history_n_images != history_n_images:
            raise ValueError("MobileWorld GUI image/history configuration drift")

        def complete(_policy, model, messages, **kwargs):
            from osnativeworld.benchmark.mobileworld_gui import _pixel_image_messages, _platform_prompt_extension
            if self._step_error is not None:
                raise self._step_error
            if model != s.agent.config.custom_gui_vlm_name:
                raise ValueError("GUI model differs from registered grounding model")
            directory = [{"display_name": row["launcher_label"]} for row in s.public_app_directory or []]
            if not directory:
                directory = [item.model_dict() for item in frozen_phone_app_identities()]
            messages[0]["content"] += "\n\n" + _platform_prompt_extension(directory)
            messages[0]["content"] += "\n\n" + NODE_CLICK_PROMPT
            messages = _pixel_image_messages(messages, display_size=self.display_size,
                model_size=self.model_size, trace=self.env.trace)
            # Model observation retains what the public UI displays. Evidence
            # redaction belongs to _call_model's trace copy, not this request.
            messages = attach_current_ui_tree(messages, self.current_ui_tree)
            if self._node_click_feedback:
                # Keep the fresh image. Upstream's tool_call observation path
                # replaces the image with text, so append feedback here instead.
                for message in reversed(messages):
                    if message.get("role") == "user":
                        message["content"].append({"type": "text", "text": self._node_click_feedback})
                        break
                self._node_click_feedback = None
            try:
                # GUI requests use MobileWorld's pixel-coordinate prompt.
                response = s._call_model(messages, model_name=model, api_name="mobileworld_gui_step")
                return self._resolve_node_response(response)
            except Exception as exc:
                self._step_error = exc  # Do not multiply six HTTP attempts by three policy retries.
                raise

        self.policy.openai_chat_completions_create = MethodType(complete, self.policy)
        self.policy.initialize(task)

    def _resolve_node_response(self, response):
        # Label action JSON before node resolution and upstream parsing.
        from osnativeworld.benchmark.mobileworld_gui import _label_bare_action_json
        labelled = _label_bare_action_json(response)
        if labelled != response:
            self.subject.record("model_response_format_compatibility",
                                policy="bare_action_json_label.v1", backend="mobileworld",
                                semantic_action_changed=False, extra_model_calls=0)
        response = labelled
        module = self.modules.general_e2e
        try:
            _, action_text = module.parse_action(response)
            requested = module.parse_json_markdown(action_text)
        except (ValueError, TypeError):
            return response  # Existing upstream handling of ordinary malformed output.
        if not isinstance(requested, dict) or not ({"node_id", "tree_id"} & requested.keys()):
            return response
        self._node_click_original = response
        try:
            resolved, node = resolve_node_click(requested, self.current_ui_tree)
            self._settle_user()
            fresh = capture_ui_tree(self.env.phone, display_size=self.display_size,
                                    model_size=self.model_size, trace=self.env.trace)
            verify_node_unchanged(node, self.current_ui_tree, fresh)
        except NodeClickError as exc:
            self._node_click_error = str(exc)
            self.subject.record("gui_node_click_rejected", protocol=NODE_CLICK_PROTOCOL,
                                requested=self.subject._safe(requested), error=str(exc), attempted=False)
            # This placeholder is parsed upstream but never executed. The next
            # normal GUI step receives the error and a new screenshot/tree.
            return replace_response_action(response, {"action_type": "wait"})
        self.subject.record("gui_node_click_resolved", protocol=NODE_CLICK_PROTOCOL,
                            requested=requested, resolved=resolved, bounds=node["bounds"],
                            rechecked_tree_id=fresh["tree_id"])
        return replace_response_action(response, resolved)

    def _observe(self):
        observation = self.env.observe()
        self.current_ui_tree = capture_ui_tree(self.env.phone,
            display_size=observation["screenshot"].size, model_size=self.model_size, trace=self.env.trace)
        return observation

    def _screenshot(self, observation, steps, screenshots):
        from mobile_world.agents.utils.helpers import pil_adaptive_resize
        image, _, _ = pil_adaptive_resize(observation["screenshot"], max_dimension=1920)
        directory = Path(self.subject.agent.file.agent_temp_dir) / "screenshots"
        directory.mkdir(parents=True, exist_ok=True)
        import uuid
        path = directory / ("mobileworld-" + uuid.uuid4().hex + ".png")
        raw = io.BytesIO()
        image.save(raw, format="PNG")
        path.write_bytes(raw.getvalue())
        item = (str(path.relative_to(self.subject.agent.file.agent_dir)),
                base64.b64encode(raw.getvalue()).decode("ascii"))
        steps.append(item)
        screenshots.append(item)

    def execute_task(self, task, max_steps=6, keep_recent_images=3):
        max_steps = min(positive_call_limit(max_steps), MAX_GUI_SUBTASK_STEPS)
        if max_steps < 1 or keep_recent_images < 1:
            raise ValueError("GUI step and history bounds must be positive")
        self.prepare()
        self._new_policy(task, keep_recent_images)
        s = self.subject
        steps, screenshots = [], []
        def log(text):
            s.agent._log_and_report(text, steps, task_tag="📱")
        log("Start MobileWorld GUI subtask: " + task)
        answer = None
        terminal = False
        for step in range(max_steps):
            if not s.agent._enabled:
                log("Device task interrupted because agent is stopping.")
                break
            while s.agent._enabled and not s.agent._message_pause_event.wait(timeout=0.2):
                pass
            if not s.agent._enabled:
                break
            if getattr(s, "memory_checkpoint", False) and s.fresh_memory.reserve_last_call():
                log("GUI returned before the call limit: the last available model call is reserved "
                    "for the main planner to save its own progress in Memory.")
                s.record("memory_checkpoint_gui_yield", activation_id=s._activation_id)
                break
            observation = self._observe()
            self._screenshot(observation, steps, screenshots)
            if answer is not None:
                # Put the public reply in the next instruction; retain a fresh screenshot.
                self.policy.instruction += "\nPublic user reply: " + answer
                answer = None
            self._step_error = None
            self._node_click_original = None
            self._node_click_error = None
            try:
                response, action = self.policy.predict(observation)
            except Exception:
                if self._step_error is not None:
                    raise self._step_error
                raise
            if self._step_error is not None:
                raise self._step_error
            if self._node_click_original is not None:
                response = self._node_click_original
                if self.policy.history_responses:
                    self.policy.history_responses[-1]["content"] = response
            if self._node_click_error is not None:
                self._node_click_feedback = "Node click was not executed: " + self._node_click_error
                log(self._node_click_feedback)
                continue
            if not s.agent._enabled:
                break
            action_data = action.model_dump(exclude_none=True)
            log(f"Step {step} Action: {response}")
            kind = action.action_type
            if kind == "ask_user":
                answer = s._ask_user(action.text)
            elif kind in {"answer", "status", "finished"}:
                # GUI worker returns to MobileClaw's planner. It does not send
                # its subtask summary directly to the benchmark user.
                log("GUI subtask result: " + str(action.text or action.goal_status or kind))
                s.record("gui_subtask_completed", action=s._safe(action_data))
                terminal = True
                break
            elif kind == "unknown":
                log("GUI response could not be parsed; returning failure to MobileClaw.")
                break
            else:
                receipt = self.env.execute_action(action)
                if not receipt["ok"]:
                    log("GUI action failed: " + str(receipt.get("error")))
                    if receipt.get("attempted") and receipt.get("outcome_known") is False:
                        from .connection_guard import PhoneConnectionError
                        error = PhoneConnectionError("MOBILEWORLD_GUI_TRANSPORT:" + str(receipt.get("error")))
                        s._phone_failed(error)
                        raise error
        else:
            log(f"[WARNING] GUI subtask stopped at its existing {max_steps}-step limit.")
        if s.agent._enabled:
            # The planner receives the GUI result and final screenshot. Public
            # UI trees are grounding inputs for the GUI worker only; adding one
            # to steps would retain whole trees in the planner's working history.
            final_observation = self.env.observe()
            self._screenshot(final_observation, steps, screenshots)
        s.record("gui_delegation_completed", backend="mobileworld", terminal=terminal,
                 max_steps=max_steps, screenshots=len(screenshots))
        return steps, screenshots

    def close(self):
        if self._closed:
            return
        self._closed = True
        if self.env is not None:
            self.evidence["cleanup"] = dict(self.env.phone.close())
            self.evidence["restored"] = True
            self.checkpoint(self.evidence)


class RoutedMobileClawSubject(NativeMobileClawSubject):
    def __init__(self, *, mobileworld_root, gui_routing="gpt_mobileworld", **kwargs):
        self.gui_executor = None
        self.gui_routing = gui_routing
        super().__init__(**kwargs)
        self.gui_backend = select_gui_backend(self.agent.config.custom_gui_vlm_name, gui_routing)
        if self.gui_backend == "mobileworld":
            try:
                self.gui_executor = MobileWorldGuiExecutor(self, mobileworld_root)
            except BaseException:
                super().close()
                raise
            get_device = self.agent.device_manager.get_device
            patched = set()
            def device(name=None):
                result = get_device(name)
                if result is not None and id(result) not in patched:
                    result.execute_task = self.gui_executor.execute_task
                    patched.add(id(result))
                return result
            self.agent.device_manager.get_device = device

    def close(self):
        try:
            super().close()
        finally:
            if self.gui_executor is not None:
                self.gui_executor.close()

    def benchmark_metadata(self):
        metadata = super().benchmark_metadata()
        metadata["gui_routing"] = {"protocol": ROUTING_PROTOCOL, "policy": self.gui_routing,
            "grounding_model": self.agent.config.custom_gui_vlm_name, "backend": self.gui_backend}
        if self.gui_executor is not None:
            metadata["name"] = "mobileclaw_mobileworld_gui" + ("_public_notifications" if self.notification_source else "")
            metadata["action_surface"] = "MobileWorld_official_GUI_delegation_and_MobileClaw_AgentAPI"
            metadata["gui_routing"].update(
                hybrid=True, mobileworld_revision=self.gui_executor.source.revision,
                transport_role="registered_gui_endpoint_model_and_credentials",
                image_policy="pixels_1920", history_n_images=3, max_subtask_steps=6,
                observation_surface="screenshot_and_current_public_ui_tree",
                ui_tree={"protocol": UI_TREE_PROTOCOL, "source": "adb_uiautomator",
                    "bounds": "model_screenshot_pixels", "planner_return": False,
                    "model_recipient": "gui_only",
                    "visibility": "display_window_and_scroll_viewport_intersection_not_occlusion_guarantee",
                    "text": "current_public_UI_values; separate_evidence_redaction",
                    "osnative_dependency": False},
                node_click={"protocol": NODE_CLICK_PROTOCOL,
                    "actions": ["click", "long_press", "double_tap"],
                    "resolution": "selected_visible_node_center_to_original_coordinate_gesture",
                    "fresh_target_recheck": True, "automatic_target_substitution": False},
                input_semantics="MobileWorld_ADB_Keyboard_insert_at_cursor_or_replace_selection",
                coordinate_semantics="MobileWorld_image_pixels_to_physical_pixels_once",
                subtask_answers="return_to_MobileClaw_planner",
                keyboard_preparation="once_per_executor; official input-time IME check retained")
            metadata["adapter_changes"].append("user_authorized_GPT_GUI_delegation_to_MobileWorld")
            metadata["adapter_changes"].append("user_authorized_current_public_UI_tree_observation")
            metadata["adapter_changes"].append("user_authorized_UI_tree_GUI_only")
            metadata["adapter_changes"].append("user_authorized_public_node_coordinate_click")
            metadata["upstream_configuration"]["native_direct_device_coordinate_contract"] = metadata["upstream_configuration"].pop("gui_coordinate_contract")
            metadata["upstream_configuration"]["gui_coordinate_contract"] = {
                "protocol": ROUTING_PROTOCOL, "image_policy": "pixels_1920",
                "conversion_owner": "MobileWorld.parse_response_to_action"}
        metadata["implementation_sources"].append(str(Path(__file__).resolve()))
        metadata["implementation_sources"].append(str(Path(__file__).resolve().with_name("public_ui.py")))
        metadata["implementation_sources"].append(str(Path(__file__).resolve().with_name("node_click.py")))
        return metadata
