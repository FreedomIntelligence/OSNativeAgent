# Evaluation and environment evidence

DynamicWorld runs on Android. A trial executes one shared scenario; each task
in the scenario receives its own outcome. Earlier actions, user revisions and
later world events remain in the same environment.

## Run and score

```bash
bash osnative experiment --output results/evaluation/model/run-001 --dry-run
bash osnative experiment --output results/evaluation/model/run-001
```

The default is one worker. `--workers 3` selects three independent Android
environments. Each worker has its own device, runtime, ports and output
directory. Workers call the model service directly; shared request limits are
disabled in the default configurations. Capture checks the prepared installation;
environment setup handles installation. The configured agent and judge services
can incur costs.

Execution and scoring have separate entry points. See
[experiment configuration](../experiments/README.md) and the
[results guide](guide/benchmark.md) for saved-run scoring commands.

## Responsibilities

| Component | Responsibility |
| --- | --- |
| Scenario and task definitions | Initial state, public user instructions, world events, task windows and result criteria |
| Environment control | Android initialization, declared changes, actual App/OS readback and device time |
| Agent harness | Reasoning, public tool use, task context, event handling and user responses |
| Evidence collector | Environment state and public delivery records at declared timeline boundaries |
| Verifier | Select declared facts, check state and time conditions, and review open-ended content where required |

The collector has no model client, rubric or time-advance interface. The
verifier consumes saved environment evidence. Private reasoning and tool logs
remain separate artifacts for analysis and training.

## Two clocks

Android time determines business dates, deadlines, notification posting and
task windows. The host monotonic clock determines request budgets and elapsed
runtime. Host journal dates do not locate deliveries within a phone window.
Runtime task creation/update dates explicitly declare
`timestamps_clock: host_runtime`; current business time comes from Android.

RESET establishes a new scenario's phone clock. Later changes never rewind it.
When work or transport delays an event, evidence records the actual phone time
and lateness. API answers have phone-clock bounds around reception; these
bounds must fit wholly inside a task's window. Android notification receipts
retain their actual posting time.

## Event completion

Before sampling a stage or advancing to the next event, the native runner waits
for already-arrived work to settle. The public `/v1/status` activity includes
Android's durable delivery outbox, notification classification, queued input,
active execution and pending output. A stable idle interval follows completion.
Future monitors and dormant tasks do not keep a stage open; user questions use
their existing response barrier.

The host monotonic budget bounds this wait. An activity timeout is an environment
execution error, not a business score of zero, and does not permit the runner to
advance the timeline. This barrier does not freeze Android's live clock or claim
that no new external event can arrive afterwards.

Update the Android Agent APK and runtime together before capture. An older APK
cannot report its delivery outbox; modern capture rejects missing coverage rather
than assume it is empty.

Source Apps also supply the payment confirmation with an order-details snapshot
saved when the order is created. Retries use those same facts rather than later
catalogue values. Existing orders are not rewritten, and approval remains a real
user decision.

## Saved evidence

Normal scene directories contain `scenario.json`, the saved user fixture,
`report.json`, `evidence/manifest.json`, `evidence/stages/<node_id>.json`, and any
required images under `evidence/images/`. References are relative to the report
directory. A custom standalone `foo.json` stores its artifacts in
`foo.artifacts/evidence/`.

Stable run and node identities locate evidence. Image checksums verify bytes;
saved-score identities prevent reusing a judgement for different evidence or
rubrics. A checksum does not establish delivery or business success.

Public progress and final answers are both recorded. Repeated sampling of the
same receipt is idempotent; separate sends with equal text remain separate.
Conflicting identities, stream replacement, clock regression and unconfirmed
posting remain explicit evidence gaps.

An incomplete receiver does not stop an otherwise functioning scenario. Known
environment facts remain usable. Absence claims require complete coverage of
the relevant channel and window; missing evidence stays unknown. Structural
validation and coverage completeness are reported separately.

## Harness integration

The native adapter lives in `native_subject.py`. The shared
`EnvironmentEvidenceCollector` accepts an environment reader and a public
output source. Another harness can supply the canonical `user_channel`
protocol with `delivery_mode="user_channel"`; it does not need native model
logs or a native task store for evidence collection.

A new harness must integrate scenario interaction and event completion in its
runner. A Codex or Harbor adapter is not included yet. Its tools should expose
the supported public Android capabilities and GUI interactions. Evaluator
READBACK, RESET, clock control, ground truth and scoring files remain outside
the agent's execution permissions.

Historical reports use a separate saved-log ingestion adapter. New native runs
require the current public answer, delivery and activity APIs before making model
calls. Update the installed Android Agent APK and runtime, then restart the
runtime, before using an older prepared phone.
