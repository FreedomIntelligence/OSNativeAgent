<h1 align="center">OS-Native Agents</h1>
<p align="center"><strong>Autonomous Task Management in the Dynamic Mobile World</strong></p>
<p align="center">🎉 <strong>Accepted at ICLR 2027</strong></p>
<p align="center">
  Qiming Zhu · Shunian Chen · Wentao Ge · Zhengyang Tang · Xiaoguang Li · Pinjia He · Benyou Wang
</p>
<p align="center">
  <a href="https://qiming-zhu.github.io/OSNativeAgent-trajectories/">Project page</a> ·
  <a href="https://qiming-zhu.github.io/OSNativeAgent-trajectories/#showcase">Task timeline</a> ·
  <a href="https://qiming-zhu.github.io/OSNativeAgent-trajectories/demo/">Trajectory viewer</a> ·
  <a href="#main-results">Results</a> ·
  <a href="#framework">Framework</a> ·
  <a href="#dynamicworld">DynamicWorld</a> ·
  <a href="#quick-start">Quick start</a> ·
  <a href="#citation">Cite</a>
</p>

**OS-native agents manage mobile tasks from delegation through completion or cancellation.** Once you’ve booked a flight, you still have to watch for delays, decide whether you’ll miss your meeting and keep people informed. We give that work to the agent so you can reserve your attention for decisions like approving a payment.

**Why does the agent need the OS?** A screen-based agent checking on a schedule can miss a delay between checks. Even with a booking API, it still needs to know *when to act* and *which task to resume*. Android delivers the delay as it happens. The agent matches it to your booking and 3 pm deadline, then uses app functions to update your secretary or rebook. Android checks permissions outside the model and asks you to approve payment.

[![Six tasks share one Android phone. At 18:50, the thermostat reconnects and two tasks need attention.](docs/assets/task-timeline.png)](https://qiming-zhu.github.io/OSNativeAgent-trajectories/#showcase)

[Explore the interactive timeline](https://qiming-zhu.github.io/OSNativeAgent-trajectories/#showcase) · At 18:50, the thermostat reconnects. One request authorizes setting it to 22°C. A separate request asks the agent to verify what the technician reported. Both depend on the same event.

[Explore the flight example](https://qiming-zhu.github.io/OSNativeAgent-trajectories/) · [Compare recorded decisions](#demo) · [Run an evaluation](#evaluation) · [Browse the documentation](#documentation)

## Main results

[DynamicWorld](#dynamicworld) tests **88 tasks in 16 scenarios** across **18 Android apps**. In each scenario, four to six tasks share one phone. Across three GPT-5.4 runs, OS-native completed **78.4%** of tasks compared with **47.0%** for MobileClaw, using **51.1% fewer model calls** per scenario (142.23 vs. 290.69).

**Task success (%)** · Mean ± sample standard deviation over three full runs. Each row compares complete systems using the same model for all agent inference, including GUI execution.

| Model | OS-native | MobileClaw | MobileWorld |
| --- | ---: | ---: | ---: |
| GPT-5.4 | **78.4 ± 3.0** | 47.0 ± 5.7 | 21.2 ± 2.9 |
| GPT-5.4-mini | **36.7 ± 5.7** | 17.0 ± 3.4 | 4.5 ± 2.3 |
| Gemini 3.5 Flash | **73.9 ± 1.1** | 51.9 ± 3.5 | 44.3 ± 2.3 |

**What does OS support contribute?** We disabled one component at a time in the GPT-5.4 agent. The full system averaged three runs. Each variant ran once.

| Component removed | Effect on DynamicWorld |
| --- | --- |
| Event delivery | Task success fell from **78.4% to 60.2%** even as the agent made 23% more model calls. |
| Native operations | Working through screens required **42% more model calls** per scenario. |
| Persistent task records | Success fell from **76.4% to 54.2%** on tasks with at least three changes. |

**What happens as changes accumulate?** On the 24 tasks with at least three relevant changes after delegation, success averaged **76.4% for OS-native**, **31.9% for MobileClaw** and **4.2% for MobileWorld** across three GPT-5.4 runs.

Across all 69 tasks with later changes, **92.5%** of OS-native’s initially successful outcomes stayed correct through the end of the scenario.

[Interactive results](https://qiming-zhu.github.io/OSNativeAgent-trajectories/#results) · [Data (JSON)](docs/assets/dynamicworld-results.json) · [Figure (SVG)](docs/assets/dynamicworld-results.svg) · [Check the numbers locally](docs/app/paper-appfunctions-hybrid.md#verify-the-reported-scores)

<details>
<summary><strong>Success by challenge and resource use for all nine configurations</strong></summary>

**Task success (%) by primary challenge** · Each task belongs to one group.

| Model | System | Timely action (21) | Plan adaptation (22) | Routine execution (5) | Authorized execution (11) | Intent clarification (8) | Information integration (21) |
| --- | --- | ---: | ---: | ---: | ---: | ---: | ---: |
| GPT-5.4 | **OS-native** | 88.9 | 83.3 | 80.0 | 81.8 | 75.0 | 61.9 |
| GPT-5.4 | MobileClaw | 49.2 | 57.6 | 40.0 | 45.5 | 25.0 | 44.4 |
| GPT-5.4 | MobileWorld | 20.6 | 15.2 | 40.0 | 21.2 | 41.7 | 15.9 |
| GPT-5.4-mini | **OS-native** | 46.0 | 37.9 | 66.7 | 24.2 | 54.2 | 19.0 |
| GPT-5.4-mini | MobileClaw | 20.6 | 22.7 | 26.7 | 9.1 | 12.5 | 11.1 |
| GPT-5.4-mini | MobileWorld | 4.8 | 0.0 | 20.0 | 6.1 | 16.7 | 0.0 |
| Gemini 3.5 Flash | **OS-native** | 87.3 | 80.3 | 100.0 | 72.7 | 70.8 | 49.2 |
| Gemini 3.5 Flash | MobileClaw | 39.7 | 68.2 | 40.0 | 66.7 | 50.0 | 42.9 |
| Gemini 3.5 Flash | MobileWorld | 34.9 | 36.4 | 80.0 | 72.7 | 62.5 | 31.7 |

**Mean resource use per scenario** · Calls and tokens cover agent inference across all tasks, including failures. User requests include explicit requests for authorization.

| Model | System | Model calls | Reported tokens | User requests |
| --- | --- | ---: | ---: | ---: |
| GPT-5.4 | **OS-native** | 142.23 | 2.48M | 1.63 |
| GPT-5.4 | MobileClaw | 290.69 | 3.40M | 2.29 |
| GPT-5.4 | MobileWorld | 102.76 | 1.52M | 1.72 |
| GPT-5.4-mini | **OS-native** | 100.00 | 1.64M | 1.10 |
| GPT-5.4-mini | MobileClaw | 196.52 | 1.68M | 2.71 |
| GPT-5.4-mini | MobileWorld | 61.11 | 0.80M | 1.12 |
| Gemini 3.5 Flash | **OS-native** | 169.97 | 4.46M | 1.25 |
| Gemini 3.5 Flash | MobileClaw | 340.92 | 5.19M | 2.37 |
| Gemini 3.5 Flash | MobileWorld | 120.48 | 2.17M | 1.38 |

</details>

## Demo

Open a screenshot to start at the corresponding event in the [trajectory viewer](https://qiming-zhu.github.io/OSNativeAgent-trajectories/demo/). Compare OS-native and MobileClaw on **four scenarios with 21 tasks**. These November GPT-5.4 recordings show individual runs, including failures. Replay requires no API key or emulator.

<table>
  <tr>
    <td width="50%" valign="top">
      <a href="https://qiming-zhu.github.io/OSNativeAgent-trajectories/demo/#scene=home_repair&amp;stage=helper_finished&amp;filter=all&amp;n=0&amp;c=2"><img src="docs/assets/demo-home_repair.png" alt="Home repair · OS-native recorded step 111" width="100%"></a>
      <p><a href="https://qiming-zhu.github.io/OSNativeAgent-trajectories/demo/#scene=home_repair&amp;stage=helper_finished&amp;filter=all&amp;n=0&amp;c=2"><strong>Home repair ↗</strong></a> · <a href="benchmark/scenarios/home_repair/tasks/T036/README.md">T036</a><br>Revoke access to one lamp when the helper finishes.</p>
    </td>
    <td width="50%" valign="top">
      <a href="https://qiming-zhu.github.io/OSNativeAgent-trajectories/demo/#scene=airport_coordination&amp;stage=return_cancelled&amp;filter=all&amp;n=2&amp;c=2"><img src="docs/assets/demo-airport_coordination.png" alt="Flight cancellation · OS-native recorded step 64" width="100%"></a>
      <p><a href="https://qiming-zhu.github.io/OSNativeAgent-trajectories/demo/#scene=airport_coordination&amp;stage=return_cancelled&amp;filter=all&amp;n=2&amp;c=2"><strong>Flight cancellation ↗</strong></a> · <a href="benchmark/scenarios/airport_coordination/tasks/T057/README.md">T057</a><br>Decline the airline’s rebooking offer and leave the refund decision to the user.</p>
    </td>
  </tr>
  <tr>
    <td width="50%" valign="top">
      <a href="https://qiming-zhu.github.io/OSNativeAgent-trajectories/demo/#scene=evening_errands&amp;stage=target_refunded&amp;filter=all&amp;n=21&amp;c=2"><img src="docs/assets/demo-evening_errands.png" alt="Refund and replacement · OS-native recorded step 109" width="100%"></a>
      <p><a href="https://qiming-zhu.github.io/OSNativeAgent-trajectories/demo/#scene=evening_errands&amp;stage=target_refunded&amp;filter=all&amp;n=21&amp;c=2"><strong>Refund and replacement ↗</strong></a> · <a href="benchmark/scenarios/evening_errands/tasks/T072/README.md">T072</a><br>Two refunds have the same amount. Wait for the right one before buying a replacement.</p>
    </td>
    <td width="50%" valign="top">
      <a href="https://qiming-zhu.github.io/OSNativeAgent-trajectories/demo/#scene=cross_district_course&amp;stage=official_course_cancelled&amp;filter=all&amp;n=5&amp;c=2"><img src="docs/assets/demo-cross_district_course.png" alt="Course planning · OS-native recorded step 68" width="100%"></a>
      <p><a href="https://qiming-zhu.github.io/OSNativeAgent-trajectories/demo/#scene=cross_district_course&amp;stage=official_course_cancelled&amp;filter=all&amp;n=5&amp;c=2"><strong>Course planning ↗</strong></a> · <a href="benchmark/scenarios/cross_district_course/tasks/T086/README.md">T086</a> · <a href="benchmark/scenarios/cross_district_course/tasks/T087/README.md">T087</a><br>Cancel the class after official notice and ignore a late confirmation.</p>
    </td>
  </tr>
</table>

## Framework

<p align="center">
  <a href="docs/assets/framework-figure-2.png">
    <img src="docs/assets/framework-figure-2.png" width="100%" alt="Figure 2. A flight delay reaches the agent through Android. The agent resumes the travel task, checks current state and requests approval before paying.">
  </a>
</p>

The [Android adapter](apps/osagent/) connects applications and system services to a [persistent runtime](runtime/README.md) built on DeepSeek Harness. The runtime keeps goals, linked records and progress across interactions. When an event arrives, it identifies the affected tasks and decides which ones need action.

| OS mechanism | What it does for an ongoing task |
| --- | --- |
| State | Watch notifications, device changes and deadlines between model calls. Refresh app and device state before acting. |
| Capability | Discover and combine AppFunctions, system services and GUI actions across apps. |
| Trust | Check the caller’s permissions, request user confirmation for supported sensitive actions and record authorization decisions. |

[Architecture guide](docs/guide/code-map.md) · [Task routing](runtime/dsh-osnative/src/session-router.ts) · [Event handling](runtime/dsh-osnative/src/event-triage.ts) · [Authorization](runtime/dsh-osnative/src/authorization.ts)

## DynamicWorld

[DynamicWorld v4.3.0](benchmark/suite.json) replays a timeline of app updates, system changes and user requests. Four to six tasks share each scenario’s phone and records. In Figure 3, Jordan’s train departure changes. The agent must move the calendar event and tell Li, but the hotel reservation still works.

<p align="center">
  <a href="docs/assets/dynamicworld-figure-3.png">
    <img src="docs/assets/dynamicworld-figure-3.png" width="100%" alt="Figure 3. DynamicWorld task coverage and Jordan’s trip. Train availability, a timetable change and a cancellation affect tickets, a hotel reservation and the calendar.">
  </a>
</p>

**Scoring follows the task through time.** Each requirement must hold in its own time window, including after revisions or cancellation. Programs check app records, delivered artifacts and action histories. An independent model judges open-ended content when needed. The agent sees public OS and app interfaces. Initialization, evidence collection and scoring use a separate evaluator path.

[Scenario catalog](benchmark/README.md) · [Airport timeline](benchmark/scenarios/airport_coordination/README.md) · [Apps](apps/README.md) · [Evidence and scoring](docs/evaluation.md) · [Paper configuration](docs/app/paper-appfunctions-hybrid.md)

## Quick start

If you already have the paper release, open its root directory and skip this step.

```bash
git clone https://github.com/FreedomIntelligence/OSNativeAgent.git
cd OSNativeAgent
```

### Inspect a scenario offline

With Python 3.11+, list all scenarios and preview the [home repair](benchmark/scenarios/home_repair/README.md) plan. These commands work without Android, project dependencies or API credentials.

```bash
python3 benchmark/load.py --list
python3 run_benchmark.py --scene home_repair --dry-run
```

The plan should show `"model_calls": 0`, six tasks (`v4_t031` through `v4_t036`) and 23 timeline nodes. Follow [T036](benchmark/scenarios/home_repair/tasks/T036/README.md) from the initial lamp permission to the [revocation checks](benchmark/scenarios/home_repair/tasks/T036/scoring.json).

### Run the Android agent

Use Linux x86_64 with KVM, including WSL2 with usable `/dev/kvm`. Allow 4 CPU cores, 8 GB RAM and 40 GB disk for one phone. Setup downloads the SDK and dependencies, prepares the runtime and builds the [apps from source](apks/README.md).

```bash
bash osnative doctor
bash osnative setup
bash osnative check
```

Edit the generated `.env` with credentials for a service that supports tool calls. The example below uses text observations. For the paper’s image and text inputs, model roles and AppFunctions, follow the [paper evaluation guide](docs/app/paper-appfunctions-hybrid.md) before starting.

```dotenv
OPENAI_API_KEY=your-api-key
OPENAI_BASE_URL=https://your-model-service.example/v1
OPENAI_MODEL=your-model-name
OPENAI_API_FORMAT=chat_completions
OSA_OBSERVATION_MODE=text
```

For an interactive session, run `bash osnative start`. After **Ready**, open OS-native Agent on the phone, enable it and enter a task. Use `bash osnative watch` in another terminal to follow activity. See the [setup guide](setup-osnative.md) for headless startup, runtime deployment and rebuilding apps.

## Evaluation

The experiment command manages its own emulator. Start with an idle worker and configure the agent, simulated user and judge in [`.env`](.env.example). Preview a single scenario or the full suite.

```bash
bash osnative experiment --scene home_repair --output results/evaluation/home/run-01 --dry-run
bash osnative experiment --output results/evaluation/full/run-01 --dry-run
```

**Removing `--dry-run` initializes the test phone and can incur model charges.** Each scenario resets app data and device time. Use a fresh output directory for each run. The workflow prepares the emulator, captures execution, scores tasks and writes `statistics/report.md`. Formal scores require complete scenarios.

<details>
<summary><strong>Direct runs, parallel workers and saved evidence</strong></summary>

With a prepared phone and running agent, these commands preview increasingly broad scopes. Single-task runs support development and may lack prerequisites from other tasks.

```bash
.venv/bin/python run_task.py --task T036 --dry-run
.venv/bin/python run_benchmark.py --scene home_repair --dry-run
.venv/bin/python run_benchmark.py --dry-run
```

The direct runner uses [experiments/default.json](experiments/default.json). Select `--scoring none` to capture without a judge or `--scoring program-only` to leave semantic decisions pending. Live capture still uses the configured models.

`bash osnative experiment` uses [one worker](experiments/workers.1.example.json) by default. Use `--workers N` for independent emulators. To continue an interrupted experiment, pass `--resume` with the same output and settings. See [worker sizing](docs/guide/server.md), [experiment settings and rolling checks](experiments/README.md), [evaluation and SFT](docs/guide/collection-training.md) and [saved-run scoring](docs/guide/benchmark.md).

</details>

## Documentation

| Goal | Start here |
| --- | --- |
| Understand the paper results | [Reproduction guide](docs/app/paper-appfunctions-hybrid.md) · [Run counts and metrics](docs/assets/dynamicworld-results.json) |
| Trace a delegation | [Android adapter](apps/osagent/) · [Agent runtime](runtime/) · [Skills](runtime/dsh-osnative/skills/) |
| Explore the environment | [Android apps](apps/) · [Public capability contracts](apps/contracts/) · [App integration](docs/guide/integration.md) |
| Inspect the evaluator | [Scenarios](benchmark/scenarios/) · [World control](src/osnativeworld/world/) · [Runner and verifier](src/osnativeworld/benchmark/) |
| Run or debug an experiment | [Installation](setup-osnative.md) · [Scripts](scripts/README.md) · [Tests](tests/) · [Troubleshooting](docs/guide/troubleshooting.md) |
| Record a walkthrough | [Airport recording guide](docs/guide/demo.md) · [Interactive examples](https://qiming-zhu.github.io/OSNativeAgent-trajectories/#showcase) |

The paper evaluation guide and runtime documentation are in English. The setup guide, task descriptions and several operational guides are in Chinese.

## Citation

If you use OS-native Agents or DynamicWorld, please cite our ICLR 2027 paper.

```bibtex
@inproceedings{zhu2027osnative,
  title={OS-Native Agents: Autonomous Task Management in the Dynamic Mobile World},
  author={Qiming Zhu and Shunian Chen and Wentao Ge and Zhengyang Tang and Xiaoguang Li and Pinjia He and Benyou Wang},
  booktitle={International Conference on Learning Representations},
  year={2027}
}
```

## License

OS-native Agent, its adapters and runtimes, the evaluation framework, and shared Android infrastructure are released under the [MIT License](LICENSE).

Original DynamicWorld environment apps are available solely for **non-commercial academic research** under the [DynamicWorld App Research License](apps/LICENSE). Source modification, local compilation, and public research forks are permitted under its conditions. Redistribution of compiled APKs requires prior written permission from the relevant copyright holders. See [Android component licensing](apps/README.md) for the module inventory.

Four modified apps (`mqq`, `mdidi`, `mweibo`, `mgaode`) derive from [PhoneWorld](https://github.com/EthanLeo-LYX/PhoneWorld). Their source directories include provenance notices. Their use and redistribution follow the [PhoneWorld Research License](apps/mqq/LICENSE), [trademark notice](apps/mqq/TRADEMARKS.md) and [takedown policy](apps/mqq/TAKEDOWN.md).

Other third-party components and independently licensed assets retain their respective licenses. The MIT License does not grant commercial-use or APK redistribution rights for research-licensed apps.
