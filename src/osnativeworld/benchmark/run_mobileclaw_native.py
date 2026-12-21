"""Run a Scenario V2 through the independent, pinned native MobileClaw path."""
from __future__ import annotations

import argparse
from contextlib import nullcontext
from datetime import datetime, timezone
import hashlib
import json
import os
from pathlib import Path
import shutil
import tarfile
from uuid import uuid4

from osnativeworld.model_config import ModelConfig
from osnativeworld.runtimes.mobileclaw.compatibility import inspect_external_mobileclaw
from osnativeworld.runtimes.mobileclaw.native import NativeMobileClawSubject, ACTIVATION_DESCRIPTION, ACTIVATION_PROTOCOL
from osnativeworld.runtimes.mobileclaw.history import HISTORY_REPAIR_PROTOCOL
from osnativeworld.runtimes.mobileclaw.message_handoff import MESSAGE_HANDOFF_PROTOCOL
from osnativeworld.runtimes.mobileclaw.task_stack import TASK_STACK_PROTOCOL
from osnativeworld.runtimes.mobileclaw.user_channel import user_channel_contract
from osnativeworld.runtimes.mobileclaw.activation_support import PROFILES, support_contract
from osnativeworld.runtimes.mobileclaw.fresh_memory import WORKING_CONTEXT_POLICIES, working_context_contract, CHECKPOINT_PROTOCOL
from osnativeworld.benchmark.public_dispatch import DISPATCH_POLICIES, dispatch_contract
from osnativeworld.runtimes.mobileclaw.model_settings import load_mobileclaw_models, is_wisewk
from osnativeworld.runtimes.mobileclaw.execution_limits import (
    EXECUTION_LIMITS_PROTOCOL, DEFAULT_MAX_MODEL_CALLS,
    DEFAULT_MAX_MODEL_CALLS_PER_ACTIVATION, positive_call_limit,
    DEFAULT_MAX_COST_USD, parse_cost_limit, model_cost_rates,
    DEFAULT_MAX_MAIN_CALLS_PER_ACTIVATION, MAX_GUI_SUBTASK_STEPS, WISEWK_BILLING_POLICY,
)
from osnativeworld.runtimes.mobileclaw.gui_routing import (
    RoutedMobileClawSubject, ROUTING_POLICIES, select_gui_backend, validate_gui_acceptance,
)
from osnativeworld.runtimes.mobileclaw.notifications import DEFAULT_APK, public_notification_phone
from .device_lease import BenchmarkDeviceLease
from .gui_environment import temporarily_isolate_android_packages
from .independent_gui_scenario import run_independent_gui_scenario
from .installation import inspect_available_phone
from .lifecycle_evidence import LifecycleJournal
from .device_health import inspect_android_health
from .mobileclaw_phone import mobileclaw_phone
from .portable_personal_data import PortablePersonalDataTools
from .scenario_v2 import load_scenario_v2
from .user_simulator import load_user_agent_model_config, load_user_agent_fallback_model_config
from .user_world import load_user_world_fixture


ROOT = Path(__file__).resolve().parents[3]


def digest(path):
    return hashlib.sha256(Path(path).read_bytes()).hexdigest()


def validate_native_acceptance(acceptance, *, source, model, clarify=True):
    from osnativeworld.runtimes.mobileclaw.coordinates import PHONE_ACCEPTANCE_PROTOCOL, coordinate_contract
    coordinates = acceptance.get("checks", {}).get("coordinates", {})
    if (acceptance.get("protocol") != PHONE_ACCEPTANCE_PROTOCOL
            or not acceptance.get("passed") or acceptance.get("model_calls") != 0
            or acceptance.get("phone", {}).get("health_check", {}).get("command") != "width_height"
            or acceptance.get("source", {}).get("revision") != source.revision
            or acceptance.get("phone", {}).get("apk_sha256") != digest(source.root / "mobileclaw/resources/apk/MobileClaw.apk")
            or acceptance.get("source", {}).get("task_prompt_sha256") != source.task_prompt_sha256
            or coordinates.get("contract") != coordinate_contract(clarify=clarify)
            or coordinates.get("model") != model
            or coordinates.get("resolved") != "scale_1000.0"
            or coordinates.get("prompt_and_native_loop_verified") is not True
            or coordinates.get("device_target_verified") is not True):
        raise ValueError("Native controller acceptance is missing or does not match source/helper/model coordinate contract")


def main(argv=None):
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("--scenario", type=Path, default=ROOT / "benchmark/scenarios/book_club_meetup/scenario.json")
    parser.add_argument("--source", type=Path, default=ROOT / "relatedwork/MobileClaw")
    parser.add_argument("--model", help="MobileClaw main model override; does not modify other baselines or .env")
    parser.add_argument("--gui-provider", choices=("shared", "wisewk"),
                        help="Separate GUI provider; otherwise read MOBILECLAW_GUI_PROVIDER from dotenv")
    parser.add_argument("--gui-routing", choices=ROUTING_POLICIES,
                        help="GPT GUI delegates to MobileWorld; native preserves the original configuration")
    parser.add_argument("--mobileworld-source", type=Path, default=ROOT / "relatedwork/MobileWorld")
    parser.add_argument("--gui-acceptance", type=Path,
                        help="No-model routed GUI phone acceptance, required for GPT/MobileWorld")
    parser.add_argument("--serial", required=True)
    parser.add_argument("--adb", required=True)
    parser.add_argument("--dotenv", type=Path, default=ROOT / ".env")
    parser.add_argument("--output", type=Path, required=True)
    parser.add_argument("--acceptance", type=Path, required=True,
                        help="Successful no-model native device acceptance JSON")
    parser.add_argument("--public-notifications", action="store_true",
                        help="Enable the independently declared ordinary Android notification extension")
    parser.add_argument("--activation-support", choices=PROFILES, default="baseline",
                        help="Opt-in registered prompt/context and agent-owned one-shot review variant")
    parser.add_argument("--public-dispatch", choices=DISPATCH_POLICIES, default="chronological",
                        help="Public event ordering; legacy is retained for archived wiring comparisons")
    parser.add_argument("--working-context", choices=WORKING_CONTEXT_POLICIES, default="retained",
                        help="Opt-in activation history reset with persistent Memory and public request archive")
    parser.add_argument("--memory-checkpoint", action="store_true",
                        help="Warn before call exhaustion and reserve the last slot for model-owned Memory saving")
    parser.add_argument("--notification-apk", type=Path, default=DEFAULT_APK)
    parser.add_argument("--max-model-calls", type=lambda value: positive_call_limit(int(value)),
                        default=DEFAULT_MAX_MODEL_CALLS,
                        help=f"Whole-scenario logical model call limit, including GUI, analysis and summary (default: {DEFAULT_MAX_MODEL_CALLS})")
    parser.add_argument("--max-model-calls-per-activation", type=lambda value: positive_call_limit(int(value)),
                        default=DEFAULT_MAX_MODEL_CALLS_PER_ACTIVATION,
                        help="All model calls in one activation; reaching this yields until new public input (default: 50)")
    parser.add_argument("--max-cost-usd", type=parse_cost_limit,
                        default=DEFAULT_MAX_COST_USD,
                        help="Optional token-service dollar stop, including simulated user; 'none' records costs without stopping (default: none)")
    parser.add_argument("--max-main-calls-per-activation", type=lambda value: positive_call_limit(int(value)),
                        default=DEFAULT_MAX_MAIN_CALLS_PER_ACTIVATION,
                        help=f"Main-model calls including planning, analysis and summary per activation (default: {DEFAULT_MAX_MAIN_CALLS_PER_ACTIVATION})")
    args = parser.parse_args(argv)
    if args.memory_checkpoint and args.working_context != "fresh_memory":
        parser.error("--memory-checkpoint requires --working-context fresh_memory")
    os.umask(0o077)
    output = args.output.resolve()
    output.mkdir(parents=True, exist_ok=False)

    def save(name, value):
        with (output / name).open("x") as f:
            json.dump(value, f, ensure_ascii=False, indent=2)

    config = ModelConfig.from_env(dotenv_path=args.dotenv, environ={})
    config, gui_config, gui_routing = load_mobileclaw_models(
        config, dotenv_path=args.dotenv, model=args.model, gui_provider=args.gui_provider,
        gui_routing=args.gui_routing)
    if is_wisewk(gui_config):
        save("billing-admission.json", {
            "admitted": True, "provider": "wisewk",
            "policy": WISEWK_BILLING_POLICY,
            "reason": "user_authorized_separate_prepaid_accounting",
            "action_meter_verified": False, "included_in_token_cost_limit": False,
            "model_calls": 0, "reset_started": False,
        })
    user_config = load_user_agent_model_config(dotenv_path=args.dotenv, environ={})
    fallback = load_user_agent_fallback_model_config(user_config, dotenv_path=args.dotenv, environ={})
    for model_config in (config, user_config, fallback):
        if model_config is not None:
            model_cost_rates(model_config.model)  # Before device setup, RESET or paid calls.
    source = inspect_external_mobileclaw(args.source)
    if not source.revision_matches_pin or not source.semantic_clean:
        raise ValueError("Native source registration failed")
    acceptance = json.loads(args.acceptance.read_text())
    validate_native_acceptance(acceptance, source=source, model=gui_config.model,
                              clarify=not is_wisewk(gui_config))
    gui_backend = select_gui_backend(gui_config.model, gui_routing)
    if gui_backend == "mobileworld":
        if args.gui_acceptance is None:
            raise ValueError("--gui-acceptance is required for GPT/MobileWorld GUI routing")
        validate_gui_acceptance(json.loads(args.gui_acceptance.read_text()),
                                mobileworld_root=args.mobileworld_source, model=gui_config.model)
        shutil.copyfile(args.gui_acceptance, output / "gui-routing-acceptance.json")
    original_scenario = load_scenario_v2(args.scenario)
    user_world, fixture = load_user_world_fixture(original_scenario.user_world.fixture_id)
    from .bundle import load_json
    save("scenario.json", load_json(args.scenario))
    shutil.copyfile(fixture, output / "user-world.json")
    shutil.copyfile(args.acceptance, output / "controller-acceptance.json")
    scenario = load_scenario_v2(output / "scenario.json")
    notification_apk = output / "notification-helper.apk"
    if args.public_notifications:
        shutil.copyfile(args.notification_apk, notification_apk)
    run_id = "gui_mobileclaw-" + datetime.now().strftime("%Y%m%dT%H%M%S") + "-" + uuid4().hex[:8]
    source_files = sorted(p for p in (ROOT / "src/osnativeworld").rglob("*")
                          if p.is_file() and p.suffix in (".py", ".json"))
    if args.public_notifications:
        helper_root = ROOT / "apps/mobileclawnotifications"
        source_files += sorted(p for p in (helper_root / "app/src").rglob("*") if p.is_file())
        source_files += [helper_root / name for name in (
            "build.gradle.kts", "settings.gradle.kts", "gradle.properties", "app/build.gradle.kts")]
    save("source-hashes.json", {str(p.relative_to(ROOT)): digest(p) for p in source_files})
    with tarfile.open(output / "execution-sources.tar.gz", "w:gz") as archive:
        for path in source_files:
            archive.add(path, arcname=str(path.relative_to(ROOT)))
    save("registration.json", {"scenarios": [{"name": "book_club_meetup" if "book_club" in scenario.scenario_id else scenario.scenario_id,
          "scenario": "scenario.json", "scenario_sha256": digest(output / "scenario.json"), "report": "report.json"}]})
    save("trial-registration.json", {
        "kind": "mobileclaw_native_development_trial", "registered_at": datetime.now(timezone.utc).isoformat(),
        "run_id": run_id, "scene": scenario.scenario_id, "model": config.public_dict(),
        "gui_model": gui_config.public_dict(),
        "gui_billing": {"provider": "wisewk" if is_wisewk(gui_config) else "token_model",
                        "policy": WISEWK_BILLING_POLICY if is_wisewk(gui_config) else "registered_token_rates",
                        "unverified_billable_usage": "record_unknown_separately_without_blocking",
                        "action_meter_verified": False if is_wisewk(gui_config) else None},
        "user_model": user_config.public_dict(), "user_model_fallback": fallback.public_dict() if fallback else None,
        "source": source.public_dict(), "phone_serial": args.serial,
        "app_state_lifecycle": {"reset_before_new_scenario": True, "reset_on_exit": False,
                                "exit_policy": "retain_until_next_new_scenario",
                                "resumable_checkpoint_created": False},
        "max_model_calls": args.max_model_calls,
        "max_model_calls_per_activation": args.max_model_calls_per_activation,
        "max_main_calls_per_activation": args.max_main_calls_per_activation,
        "max_gui_subtask_steps": MAX_GUI_SUBTASK_STEPS,
        "execution_limits_protocol": EXECUTION_LIMITS_PROTOCOL,
        "budget_exhaustion_policy": {"activation": "yield_until_new_public_input",
                                     "episode": "stop_episode_no_automatic_resume"},
        "cost_stop_threshold_usd": args.max_cost_usd, "output_token_cap": config.max_tokens,
        "cost_stop_enabled": args.max_cost_usd is not None,
        "cost_scope": "reported usage priced by requested token model; response model differences and missing usage recorded without blocking; no cache discount; confirmed empty subject replies without usage estimated at zero; Wisewk prepaid actions excluded",
        "max_wall_time_seconds": None, "task_max_steps": 30, "device_task_default_max_steps": 6,
        "upstream_bugfixes": [HISTORY_REPAIR_PROTOCOL, MESSAGE_HANDOFF_PROTOCOL, TASK_STACK_PROTOCOL],
        "public_user_channel": user_channel_contract(),
        "activation_support": support_contract(args.activation_support),
        "working_context_experiment": working_context_contract(args.working_context),
        "memory_checkpoint": {"enabled": args.memory_checkpoint, "protocol": CHECKPOINT_PROTOCOL},
        "public_dispatch": dispatch_contract(args.public_dispatch),
        "native_polling": {"enabled": False, "protocol": ACTIVATION_PROTOCOL,
                           "description": ACTIVATION_DESCRIPTION}, "screenshot_backend": "upstream_ADB",
        "public_notifications": {"enabled": args.public_notifications,
            "apk_sha256": digest(notification_apk) if args.public_notifications else None,
            "policy": "visible_content_update_dedup; keyboard_configuration_record_only; serial_batches; native_periodic_polling_disabled"},
        "model_client": "upstream_FunctionHubLocal_call_api_requests",
        "actions": "MobileWorld_GUI_delegation_and_MobileClaw_AgentAPI" if gui_backend == "mobileworld" else "upstream_WebsocketController",
        "formal_comparison": False,
        "gui_routing": {"policy": gui_routing, "backend": gui_backend,
                        "hybrid": gui_backend == "mobileworld"},
        "reason": "User-authorized public-input-only activation; native memory/planning retained, periodic checks disabled; adaptations explicitly recorded",
        "acceptance_sha256": digest(args.acceptance), "scenario_sha256": digest(output / "scenario.json"),
        "fixture_sha256": digest(output / "user-world.json"),
    })
    report = None
    phone_evidence, isolation, notification_evidence = {}, {}, {}
    subject = None
    journal = LifecycleJournal(output / "lifecycle")
    try:
        with BenchmarkDeviceLease.acquire(serial=args.serial, run_id=run_id, runner="mobileclaw_native"):
            installation = inspect_available_phone(serial=args.serial, adb_path=args.adb)
            installation["android_health"] = inspect_android_health(serial=args.serial, adb_path=args.adb)
            installation["verified"] &= installation["android_health"]["verified"]
            save("trial-installation.json", installation)
            if not installation["verified"]:
                raise RuntimeError("Required benchmark packages or Android health admission failed")
            with temporarily_isolate_android_packages(serial=args.serial, adb_path=args.adb,
                    checkpoint=journal.checkpoint("package-isolation")) as isolation:
                with mobileclaw_phone(source_root=source.root, serial=args.serial, adb=args.adb,
                                     artifact_dir=output / "phone-setup",
                                     checkpoint=journal.checkpoint("phone-helper")) as phone_evidence:
                    notification_context = (public_notification_phone(serial=args.serial, adb=args.adb, apk=notification_apk,
                                                checkpoint=journal.checkpoint("notification-helper"),
                                                temporarily_disabled_packages=[row['package'] for row in isolation['packages']])
                                            if args.public_notifications else nullcontext((None, {})))
                    with notification_context as (notification_source, notification_evidence):
                        wallet = PortablePersonalDataTools(user_world, session_id=run_id)
                        subject_type = RoutedMobileClawSubject if gui_backend == "mobileworld" else NativeMobileClawSubject
                        routing_args = ({"mobileworld_root": args.mobileworld_source, "gui_routing": gui_routing}
                                        if gui_backend == "mobileworld" else {})
                        subject = subject_type(
                            **routing_args,
                            source_root=source.root, config=config, gui_config=gui_config, serial=args.serial, adb=args.adb,
                            phone_port=phone_evidence["host_port"], run_dir=output / "subject", personal_data_tools=wallet,
                            notification_source=notification_source,
                            public_app_directory=phone_evidence["public_app_directory"],
                            max_model_calls=args.max_model_calls,
                            max_model_calls_per_activation=args.max_model_calls_per_activation,
                            max_main_calls_per_activation=args.max_main_calls_per_activation,
                            max_cost_usd=args.max_cost_usd,
                            activation_support=args.activation_support,
                            working_context=args.working_context,
                            memory_checkpoint=args.memory_checkpoint,
                        )
                        try:
                            report = run_independent_gui_scenario(
                                scenario, subject=subject, source_info=source, poll_policy="native_scheduled",
                                public_dispatch_policy=args.public_dispatch,
                                reset_app_state_on_exit=False,
                                run_id=run_id, scenario_path=output / "scenario.json", model_config=config,
                                serial=args.serial, adb_path=args.adb, max_steps_per_activation=30,
                                user_world_path=output / "user-world.json", user_actor_model_config=user_config,
                                user_actor_artifact_dir=output / "user-actor",
                            )
                        finally:
                            subject.close()
    except BaseException as exc:
        failure = {"error": f"{type(exc).__name__}:{exc}",
                   "classification": "execution_or_cleanup_failure", "report_available": report is not None,
                   "recorded_at": datetime.now(timezone.utc).isoformat(),
                   "recovery_checkpoints": "lifecycle", "cleanup_verified": False}
        # Model credentials must not enter failure artifacts through exception strings.
        for key in {config.api_key, gui_config.api_key}:
            if key:
                failure["error"] = failure["error"].replace(key, "<redacted:API_KEY>")
        save("execution-failure.json", failure)
        if report is not None:
            report["cleanup_valid"] = False
            report["environment_valid"] = False
            report["environment_error"] = report["environment_error"] or "lifecycle_cleanup_failed:" + failure["error"]
            report["environment_validation"]["infrastructure_and_world_postconditions_valid"] = False
            report["result"] = "environment_invalid"
            report["score_admission"]["admitted"] = False
            report["evidence"]["lifecycle_failure"] = failure
        raise
    finally:
        save("phone-helper.json", phone_evidence)
        save("package-isolation.json", isolation)
        save("notification-helper.json", notification_evidence)
        if report is not None:
            report["evidence"]["phone_helper"] = phone_evidence
            report["evidence"]["package_isolation"] = isolation
            report["evidence"]["notification_helper"] = notification_evidence
            if report.get("environment_error"):
                save("measurement-or-environment-failure.json", {
                    "environment_error": report["environment_error"],
                    "measurement_export": report.get("measurement_export"), "immutable_original": True,
                })
            save("report.json", report)
            print(json.dumps({"result": report["result"], "environment_valid": report["environment_valid"],
                              "provider_valid": report["provider_valid"], "cleanup_valid": report["cleanup_valid"],
                              "scoring": report["scoring"], "report": str(output / "report.json")}, ensure_ascii=False), flush=True)
    return 0 if report and report["environment_valid"] and report["provider_valid"] and report["cleanup_valid"] else 1


if __name__ == "__main__":
    raise SystemExit(main())
