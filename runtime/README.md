# OS-native runtime

The TypeScript runtime composes DeepSeek Harness with the Android plugin in `dsh-osnative/`. It manages model interaction, Sessions, tasks, event continuation, Memory and trajectories. Android capabilities and permissions are provided by `apps/osagent/`.

Start from the repository root:

```bash
bash osnative start
```

Use the [setup guide](../setup-osnative.md) to configure the model service. The default profile is in `profile/cordis.yml`; `start.mjs` assembles the service. The [architecture guide](../docs/guide/code-map.md) describes the components.

## Device time and state freshness

Before each owned Agent step, the runtime requests a correlated Android state refresh. Current device time and state observation time are sampled together and validated before a model request. Clock-epoch changes replace the complete projected state, and location fixes from an earlier epoch are invalidated. Refresh and resync requests use the turn cancellation signal and a bounded timeout. State callbacks remain compact deltas within an epoch.

The benchmark sets Android device time to the scenario date and advances it for events and deadlines. Model and GUI work also consume device time. Host request timestamps and duration accounting keep their host clock.

## Model configuration

Configure the repository `.env` with `OPENAI_API_KEY`, `OPENAI_BASE_URL` and `OPENAI_MODEL`. `OPENAI_API_FORMAT=chat_completions` selects Chat Completions; `responses` selects Responses. `OSA_OBSERVATION_MODE=text` uses UI trees and structured text, while `hybrid` also supplies images. Optional `OSA_MODEL_REASONING_EFFORT` and `OSA_MODEL_TEMPERATURE` are passed to the model service; omitted values use its defaults. Reasoning effort accepts `off`, `minimal`, `low`, `medium`, `high` and `xhigh`, subject to model support.

`bash osnative start` defaults to the on-device runtime and synchronizes model settings from `.env`. Apply changes while the device is idle with `bash osnative start --restart-runtime`. Use `--deployment host` for an explicit computer-side runtime. An installed on-device runtime can also be operated directly:

```bash
.venv/bin/python scripts/android/runtime_ondevice.py initialize \
  --serial emulator-5554 --sync-model-env
```

This synchronizes the endpoint, key, model, API, observation mode and optional model parameters, restarting the installed runtime when they change. Removed optional settings revert to provider defaults. Add `--env-file .env.ondevice` to use a separate file with mode `0600`. Use `config` instead of `initialize` to save settings without restarting; apply those saved changes with `initialize --serial emulator-5554 --restart-runtime`. API keys are read from files and sent over ADB stdin, never supplied as command-line arguments. Redeployment preserves existing device settings.

Runtime verification:

```bash
cd runtime
pnpm install --frozen-lockfile
pnpm test
pnpm typecheck
```

Skills and references under `dsh-osnative/skills/` are runtime inputs. State under `.state/` contains credentials, Sessions, Memory and logs and is excluded from the source distribution. `DSH_HOME` selects another state directory; relative paths resolve from `runtime/`.

## Model request and response archive

The runtime records model calls separately from the Session store and the redacted `runs/` export:

```text
runtime/.state/training/YYYY-MM-DD/<call_id>/
  call.jsonl                   # Logical call, SDK output chunks and final status
  <attempt_id>/                # One actual HTTP attempt, including retries
    request.body               # Exact API request body
    response.body              # Fetch-decoded response bytes: JSON or SSE
    events.jsonl               # Attempt identity, HTTP status and capture status
```

All components and HTTP attempts are recorded, including failed retries, cancelled streams and incomplete calls. Dates follow the runtime host's local timezone at call start; timestamps are UTC. Retries stay in the same call directory. The archive is persistent and has no automatic expiration. `OSA_TRAINING_DIR` selects a separate archive directory. Calls made before recording was enabled cannot be recovered.

Requests preserve messages, tool definitions, model settings and inline images. Responses API requests retain their native `input` format. External image URLs remain URLs; the recorder does not download them. Responses preserve the bytes exposed by `fetch`, including stream framing. Only content returned by the model service is captured.

Authorization headers, cookies and URL query credentials are excluded. Request and response bodies retain their original contents and can contain private user or App data. Archive directories use mode `0700`, files use `0600`, and the default path is ignored by Git. Keep archives and exported datasets outside the public source distribution.

## Export all recorded attempts

From the repository root:

```bash
.venv/bin/python scripts/export_training.py \
  --archive runtime/.state/training \
  --output results/paired-001
```

Use a new output directory for each export. Select the actual archive path when `DSH_HOME` or `OSA_TRAINING_DIR` is configured.

| File | Contents |
| --- | --- |
| `raw_steps.jsonl` | Every captured attempt, original material, parsed content where available, status and source identities |
| `issues.jsonl` | Parse and capture diagnostics; these records remain in `raw_steps.jsonl` |
| `manifest.json` | Counts and source/output hashes |

The exporter includes all components and every retry without deduplication, outcome selection or scoring requirements. Each response is paired with its own attempt's request. Failed, incomplete and unsupported records retain their raw request, response and logs; missing files are marked explicitly. UTF-8 content is preserved as text, and other bytes are preserved as base64.

Supported normalization includes Chat Completions JSON and SSE text/tool calls, and Responses API JSON and completed SSE output. The parser joins stream fragments where possible. A parse diagnostic does not remove the record. An interrupted capture contains only bytes saved before the interruption.

## Prepare records for a training pipeline

```bash
.venv/bin/python scripts/export_sft.py \
  --records results/paired-001/raw_steps.jsonl \
  --output results/training-001
```

The main output, `records.jsonl`, retains every input record and its original material. Where the API content is parseable, `native_example` provides Chat Completions messages and assistant output, or Responses API native instructions, input, tools and output. Failed or incomplete examples retain their status. Records that cannot be normalized still appear with their original material.

For Chat Completions, `native_example.prompt`, `completion` and `tools` provide structured prompt-completion data. `completion` retains the original assistant message, including returned reasoning, ordinary text and tool calls. To supervise thinking and actions together, map these fields into the target trainer and use a model template that encodes both reasoning and tool calls. The JSONL top level is an archive wrapper; it does not expose the trainer columns directly. A stored reasoning field must be encoded into the supervised token sequence to contribute to training.

`returned_reasoning` preserves reasoning fields and complete stream events actually returned by the provider, including Responses reasoning items. It is `null` when no such API material can be extracted. `native_example.answer_completion` (Chat Completions) and `answer_output` (Responses) provide answer views separately from that material; the original completion or output remains available. Unsupported output types leave the answer view `null` with an `answer_view_unavailable` diagnostic, while all original records remain. Choose answer and reasoning supervision explicitly in the downstream pipeline. Provider summaries remain summaries, and encrypted reasoning remains opaque data; the exporter does not recover hidden thinking or decrypt it. Presence of this field alone does not establish a usable training example.

Add `--run results/run-001` to attach available run and scoring metadata. Host runs write `scenes/<scene>/training-index.json` using exact call IDs and a ledger execution boundary. Missing or unverified indexes and calls outside that boundary are marked as unavailable or unassociated; they do not affect retention. Failed scores remain available as metadata and do not prevent an otherwise verified association. A Session can contain multiple tasks, so Session ID alone does not establish a call's task identity. Scoring labels and hidden environment state are kept out of model inputs.

Quality selection, rewrite, deduplication and dataset splitting belong in the downstream pipeline. The benchmark's 88 tasks are evaluation tasks and share state within scenarios; use scenario-level groups when creating independent splits. For per-call prompt-completion samples, compute loss on the current completion and treat the entire prompt, including earlier assistant messages, as context. Configure the target trainer's message/tool template and image handling. External images and uncaptured server-side conversation history must be supplied separately when required.

## View saved trajectories

```bash
.venv/bin/python scripts/view_trajectory.py \
  --run results/run-001 \
  --records results/training-001/records.jsonl \
  --output results/trajectory-001.html
```

Open the HTML file locally to inspect the Session timeline, tool actions and results, ordinary assistant text, and model-record metadata. Raw `raw_steps.jsonl` and pipeline `records.jsonl` are both accepted. Parallel tool calls remain separate, and failed attempts and auxiliary calls remain in the record list. The page shows reasoning availability and text counts; complete provider-returned material remains in the original records. Viewing does not modify those records. Use a new output filename for each page.

Add `--model-io` for a turn-by-turn reading view of model inputs, returned reasoning, assistant text and tool calls, environment results, and the next request. It labels the input and supervised-output fields used to prepare a thinking-and-action SFT sample. Long instructions and repeated history can be expanded, and complete original JSON remains available in separate details. This view orders attempts by their recorded start time and links tool calls to the corresponding results in later requests. Agent and auxiliary components appear separately. Complete model I/O is written only to the local HTML file; the source records remain unchanged.
