# Experiment configuration

`default.json` holds experiment settings. `.env` contains model-service credentials and fallback model settings. Agent implementation and task definitions are configured separately.

Use `bash osnative experiment --output results/evaluation/model/run-001 --dry-run` to preview evaluation with one worker. Add `--workers N` (1–64) to use N independent emulators; counts other than 1 and 3 generate their worker file under `experiments/generated/`. Remove `--dry-run` to prepare phones, capture, score and summarize in one experiment directory. Prepared phones reuse installed Apps. Environment setup handles first-time installation; capture only checks and connects devices. SFT uses `--purpose sft --training-suite ...` with `training.example.json` for programmatic training labels, also defaulting to one worker. `--worker-config FILE` accepts custom AVDs and runtime ports. See the [evaluation and SFT workflow](../docs/guide/collection-training.md).

Each worker calls the configured model service directly. The default worker configurations do not enable shared request limits. The queue assigns complete scenarios to available phones and preserves attempts for resume; it does not control the Agent's reasoning or tool choices. A custom configuration can still declare `rate_limit` for a service with explicit quotas, including when resuming a historical run that used it.

| Setting | Meaning |
|---|---|
| `serial` | Target Android device; default `emulator-5554` |
| `deployment` | Defaults to `ondevice` for evaluation; `host` remains an explicit option. Automatic `start` and worker pools support both on a selected API 37 emulator. |
| `agent_model` | Model override, or `null` to inherit `OPENAI_MODEL` from `.env` |
| `activation_mode` | `standard` (default) or `rolling`; preserves reminders and reduces repeated unchanged model-planned polls |
| `user_model` | Simulated-user model override, or `null` to use the simulator configuration |
| `scoring` | `full`, `program-only`, or `none`; single-task runs use `none` |
| `validation` | `standard` (default) or `audit` |
| `output_root` | Result parent directory; relative paths resolve from the repository root |

CLI values override the selected JSON. Each configuration starts from the built-in defaults and does not inherit edits from another JSON file. Store credentials in `.env`.

For `experiment` and `pool`, the repository `.env` supplies model settings without inheriting model defaults from the parent process; explicit experiment model overrides then apply. Without a `.env`, process environment configuration is accepted. The effective Agent API, endpoint, model, observation mode, output budget and user-model configuration are recorded without keys. Changing these settings rejects resume; key rotation is allowed. Each worker receives the same resolved settings and checks them before executing a scene.

`OSNATIVE_TURN_TIMEOUT_S` in `.env` overrides the JSON turn budget for `experiment` and `pool` (for example, `3600` for 60 minutes). Every worker receives and records this budget; changing it requires a new output directory. User-simulator HTTP timeouts remain independently configured through `OSNATIVEWORLD_USER_AGENT_TIMEOUT`.

To enable rolling, use `"activation_mode": "rolling"` in the experiment JSON, or `OSA_ACTIVATION_MODE=rolling` in `.env` for `experiment`/`pool`. Direct startup and capture also accept `--activation-mode rolling`; use the same mode on both commands and restart the idle runtime when changing it. Effective mode is recorded and checked for resume. Rolling only suppresses repeated explicitly declared read-only polls: the first two checkpoints run normally; later unchanged reads rearm the Android monitor without calling the model. Ordinary reminders/deadlines always retain their checkpoints. Changed state or an observation/rearm failure wakes the model. Each received event and activation decision is exported in the per-session `activation.jsonl` sidecar with original event, public read and reason; raw model journals are preserved.

```bash
bash osnative config --config experiments/default.json
bash osnative start --config experiments/default.json --restart-runtime
.venv/bin/python run_benchmark.py --scene book_club_meetup \
  --config experiments/default.json --scoring none
```

Use the same model and device configuration for startup and execution. After changing the Agent model, restart the runtime while it is idle. HTTP retry/timeout, Memory, scheduling and action behavior follow the Agent's runtime settings. The user simulator and scorer have separate model configurations.

## Standard validation

`standard` checks Android connectivity, boot state and required Apps. It compiles the measurement fields required by the selected task definitions.

Reset and capture data must satisfy the evidence contract. Missing required fields, failed task delivery, unreadable device state and invalid scoring evidence are reported as errors. Evidence hashes bind saved judge results to their inputs.

## Audit validation

`--validation audit` additionally inspects device health and installed application artifacts. Both modes compile the current task measurement fields and validate captured evidence; neither requires a frozen source checkout.
