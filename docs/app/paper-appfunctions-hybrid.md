# Paper evaluation

[Paper (PDF)](https://qiming-zhu.github.io/OSNativeAgent-trajectories/paper.pdf) · [Result data](../assets/dynamicworld-results.json) · [DynamicWorld v4.3.0](../../benchmark/suite.json) · [Back to the repository](../../README.md)

The paper compares three complete systems on 88 tasks across 16 scenarios. Each system uses each of three models for three full runs. The archived main comparison therefore covers 27 suite runs. The experiment command below runs **one OS-native configuration once**.

## Verify the reported scores

Run this check from the repository root with Python 3.11+. It checks the suite manifest against the result file and recomputes the mean and sample standard deviation of task success from the three pass counts per system and model. It runs offline without a phone, model or project installation.

```bash
python3 - <<'PY'
import hashlib
import json
from pathlib import Path
from statistics import mean, stdev

manifest = Path("benchmark/suite.json").read_bytes()
suite = json.loads(manifest)
results = json.loads(Path("docs/assets/dynamicworld-results.json").read_text())
assert hashlib.sha256(manifest).hexdigest() == results["suite_sha256"]
assert suite["version"] == results["suite_version"] == "4.3.0"
assert suite["scoring_revision"] == results["scoring_revision"]
assert suite["task_count"] == results["task_count"] == 88
assert suite["scenario_count"] == results["scenario_count"] == 16
assert set(results["models"]) == {"GPT-5.4", "GPT-5.4-mini", "Gemini 3.5 Flash"}

for model, systems in results["models"].items():
    assert set(systems) == {"OS-native", "MobileClaw", "MobileWorld"}
    for system, values in systems.items():
        counts = values["passed_tasks_per_run"]
        assert len(counts) == results["runs_per_configuration"] == 3
        rates = [100 * count / suite["task_count"] for count in counts]
        avg, sd = round(mean(rates), 1), round(stdev(rates), 1)
        assert (avg, sd) == (values["success"], values["success_sample_sd"])
        print(f"{model:16} {system:12} {counts!s:14} {avg:4.1f} ± {sd:.1f}%")
PY
```

Expect nine rows. The first row gives **66, 70 and 71 successes out of 88**, or **78.4 ± 3.0%** with GPT-5.4. These checks cover the arithmetic and the identity of `suite.json`. They do not rescore the original trajectories or hash the full source tree.

### Match the data to the paper

| Paper | JSON fields | Interpretation |
| --- | --- | --- |
| Tables 2 and 8 | `models` → `success`, `success_sample_sd`, `passed_tasks_per_run` | Overall percentages and integer pass counts. Compute the mean and sample SD before rounding. |
| Table 2 | `challenge_counts`, `challenge_success` | The JSON array follows the labels Clarify, Integrate, Timing, Replan, Risk and Basic. The [README](../../README.md#main-results) reorders these columns to match the paper. |
| Table 2 | `calls_per_scenario`, `reported_tokens_per_scenario`, `user_requests_per_scenario` | Means over all scenarios and runs, including unsuccessful tasks. The JSON gives more decimal places for calls and tokens. |
| Tables 3 and 5 | `event_success.groups` | Full task success on GPT-5.4, grouped by the number of relevant changes after delegation. Clock-only events are excluded. |
| Table 4 | `continuation_success.systems` | On the 69 tasks with later changes, `kept` is the fraction of initial successes still correct at the end. `full` uses all 69 tasks as the denominator. |

The [viewer](https://qiming-zhu.github.io/OSNativeAgent-trajectories/demo/) compares individual archived GPT-5.4 runs. Each of the four examples links to a particular event in one shared scenario. The paper tables aggregate across the full suite.

## Configure an OS-native run

Use a dedicated idle Android emulator. Follow [Quick start](../../README.md#quick-start) to install dependencies, build the apps and configure `OPENAI_API_KEY` and `OPENAI_BASE_URL` in your private `.env`. For the GPT-5.4 configuration, set these additional values.

```dotenv
OPENAI_MODEL=gpt-5.4
OPENAI_API_FORMAT=chat_completions
OSA_MODEL_REASONING_EFFORT=low
OSA_OBSERVATION_MODE=hybrid
OSA_APPFUNCTION_SURFACE=paper-main-plus-travelers
OSNATIVEWORLD_USER_AGENT_MODEL=gemini-3.5-flash
OSNATIVE_JUDGE_MODEL=gpt-5.6-terra
```

- Use the model identifier supported by your provider. GPT-5.4-mini uses `responses`. GPT-5.4 and Gemini 3.5 Flash use `chat_completions`. The agent needs support for images and tool calls.
- The [example environment](../../.env.example) selects `text` and `all`. The paper uses `hybrid` and a set of 119 AppFunctions comprising the [118 historical declarations](evidence/paper-main-appfunctions.json) plus `listTravelerProfiles`. The tools available on a turn depend on authorization, runtime filters and loaded skills.
- Keep the model roles fixed when changing the agent model. Gemini 3.5 Flash answers user questions. GPT-5.6 Terra judges open-ended content. Configure the independent service settings if your agent endpoint lacks these models. The evaluation judge requires Chat Completions.

## Preview and run

Check the effective configuration before capture. This preview validates settings locally and makes no model calls.

```bash
bash osnative experiment --output results/paper/gpt-5.4/run-01 --dry-run
```

Expect 16 scenarios and 88 tasks. Check `identity.models.agent`, `identity.models.user` and `identity.judge`. The capture setting `scoring: none` is intentional. The subsequent `scores` stage reads the captured evidence and calls the judge when needed.

**The following command resets test app data and device time, runs the full suite and can incur model charges.**

```bash
bash osnative experiment --output results/paper/gpt-5.4/run-01
```

Use a new output path for each independent repeat. Record the source commit and retain `experiment.json`, `status.json`, `capture/`, `scores/` and `statistics/report.md`. Keep raw logs and model requests private. A failed stage or missing evidence requires investigation before reporting a result.

The release includes timing and setup changes made after the archived runs. The [evening errands timeline](../../benchmark/scenarios/evening_errands/README.md) documents one such change. Record results from new runs separately. The scoring revision is `v4-results-10-heart-rate-qq`. [T039](../../benchmark/scenarios/departure_health_records/tasks/T039/README.md) now tests a heart-rate threshold and QQ notification. The [v4.2.5 archive](../../benchmark/retired/T039-sync-v4.2.5.json) used the same ID for a reconnect-and-sync task.

[Experiment settings](../../experiments/README.md) · [Capture and scoring](../evaluation.md) · [Result files](../guide/benchmark.md) · [Workers and resume](../guide/collection-training.md)
