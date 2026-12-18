"""Reusable preparation and offline scoring preserve data and resume identities."""
import json
from pathlib import Path
import shutil

import pytest

from avd_config import IMAGE_PACKAGE, PHONE_DEFAULTS, configure_new_avd, read_config
from prepare_worker_avds import prepare
from score_worker_pool import main as score_pool
import score_scenario


def save(path, value):
    path.parent.mkdir(parents=True, exist_ok=True)
    path.write_text(json.dumps(value) + "\n")


def pool_config(tmp_path):
    path = tmp_path / "workers.json"
    save(path, {"protocol": "osnative.worker_pool.v1", "workers": [{"avd": "worker-0"}]})
    return path


def existing_avd(sdk, avd_home):
    folder = avd_home / "worker-0.avd"
    folder.mkdir(parents=True)
    (folder / "config.ini").write_text("disk.dataPartition.size=800M\nimage.sysdir.1=system-images/android-37.0/google_apis/x86_64/\n")
    save(folder / "user-data.json", {"must": "survive"})
    configure_new_avd(folder / "config.ini")
    (avd_home / "worker-0.ini").write_text("path=" + str(folder) + "\n")
    return folder


def test_avd_plan_is_side_effect_free_and_reuse_does_not_reconfigure_data(tmp_path):
    source = pool_config(tmp_path)
    sdk, home = tmp_path / "sdk", tmp_path / "avds"
    plan = prepare(source, sdk=sdk, avd_home=home, dry_run=True)
    assert plan["avds"][0]["action"] == "create" and not home.exists()
    folder = existing_avd(sdk, home)
    before = {p.name: p.read_bytes() for p in folder.iterdir()}
    assert prepare(source, sdk=sdk, avd_home=home)["avds"][0]["action"] == "reuse"
    assert {p.name: p.read_bytes() for p in folder.iterdir()} == before


def test_avd_creation_uses_pinned_image_and_applies_storage_before_first_boot(tmp_path, monkeypatch):
    source = pool_config(tmp_path)
    sdk, home = tmp_path / "sdk", tmp_path / "avds"
    sdk.joinpath(*IMAGE_PACKAGE.split(";"), "source.properties").parent.mkdir(parents=True)
    sdk.joinpath(*IMAGE_PACKAGE.split(";"), "source.properties").write_text("Pkg.Revision=6")
    manager = sdk / "cmdline-tools/latest/bin/avdmanager"
    manager.parent.mkdir(parents=True)
    manager.write_text("test")
    calls = []
    def create(argv, **kwargs):
        calls.append((argv, kwargs))
        folder = home / "worker-0.avd"
        folder.mkdir()
        (folder / "config.ini").write_text("disk.dataPartition.size=800M\nimage.sysdir.1=system-images/android-37.0/google_apis/x86_64/\n")
    monkeypatch.setattr("prepare_worker_avds.subprocess.run", create)
    prepare(source, sdk=sdk, avd_home=home)
    assert IMAGE_PACKAGE in calls[0][0] and "--force" not in calls[0][0]
    assert calls[0][1]["env"]["ANDROID_AVD_HOME"] == str(home)
    values = read_config(home / "worker-0.avd/config.ini")
    assert all(values[key] == value for key, value in PHONE_DEFAULTS.items())


def test_small_existing_disk_is_rejected_without_wiping(tmp_path):
    source = pool_config(tmp_path)
    sdk, home = tmp_path / "sdk", tmp_path / "avds"
    folder = existing_avd(sdk, home)
    p = folder / "config.ini"
    p.write_text(p.read_text().replace("32G", "800M"))
    before = p.read_bytes()
    with pytest.raises(ValueError, match="32G"):
        prepare(source, sdk=sdk, avd_home=home)
    assert p.read_bytes() == before and (folder / "user-data.json").is_file()


def captured_pool(root):
    rows = []
    for name in ["first", "second"]:
        folder = root / "scenes" / name
        save(folder / "scenario.json", {"scenario_id": name, "tasks": [{"task_id": name}]})
        save(folder / "report.json", {"scenario_id": name})
        rows.append({"name": name, "report": f"scenes/{name}/report.json", "scene_dir": f"scenes/{name}",
                     "execution_valid": True, "formal_score_eligible": True})
    save(root / "summary.json", {"mode": "pool", "dataset_role": "evaluation", "queue_complete": True,
                               "planned_scenes": 2, "scenes": rows})


def fake_scorer(calls, pending=False):
    def score(report, scenario, output, **kwargs):
        name = json.loads(Path(scenario).read_text())["scenario_id"]
        calls.append((name, output, kwargs))
        incomplete = pending and name == "second"
        result = {"status": "evaluation_incomplete" if incomplete else "complete", "verification_identity": {"test": name},
                  "user_activations": {"complete": True, "ask_user_count": 4, "known_ask_user_count": 4,
                                       "ask_user_call_count": 1, "known_ask_user_call_count": 1},
                  "tasks": [{"task_id": name, "score": None if incomplete else 1,
                             "evaluation_status": "incomplete" if incomplete else "complete"}]}
        save(output / "result.json", result)
        save(output / "score-summary.json", result)
        return {**result, "summary": str(output / "score-summary.json")}
    return score


def test_program_stage_resume_preserves_sources_skips_complete_and_retries_new_attempt(tmp_path, monkeypatch):
    run, output = tmp_path / "run", tmp_path / "scored"
    captured_pool(run)
    before = {str(p.relative_to(run)): p.read_bytes() for p in run.rglob("*") if p.is_file()}
    calls = []
    monkeypatch.setattr(score_scenario, "score", fake_scorer(calls, pending=True))
    argv = ["--run", str(run), "--output", str(output), "--program-only"]
    assert score_pool(argv + ["--dry-run"]) == 0 and not output.exists() and not calls
    assert score_pool(argv) == 2
    summary = json.loads((output / "summary.json").read_text())
    assert summary["success_rate"] is None
    assert summary["user_activations"]["ask_user_count"] == 8
    assert summary["user_activations"]["ask_user_call_count"] == 2
    monkeypatch.setattr(score_scenario, "score", fake_scorer(calls))
    assert score_pool(argv + ["--resume"]) == 0
    assert [row[0] for row in calls] == ["first", "second", "second"]
    assert calls[-1][1].name == "0002"
    assert score_pool(argv + ["--resume"]) == 0 and len(calls) == 3
    assert {str(p.relative_to(run)): p.read_bytes() for p in run.rglob("*") if p.is_file()} == before


def test_score_resume_detects_changed_artifacts_and_missing_registration(tmp_path, monkeypatch):
    run, output = tmp_path / "run", tmp_path / "scored"
    captured_pool(run)
    calls = []
    monkeypatch.setattr(score_scenario, "score", fake_scorer(calls))
    argv = ["--run", str(run), "--output", str(output), "--program-only"]
    assert score_pool(argv) == 0
    (output / "scores/first/0001/result.json").write_text("changed")
    with pytest.raises(SystemExit):
        score_pool(argv + ["--resume"])
    missing = tmp_path / "missing"
    with pytest.raises(SystemExit):
        score_pool(["--run", str(run), "--output", str(missing), "--program-only", "--resume"])
    assert not missing.exists()


def test_migrated_pool_scores_and_unfinished_pool_cannot_publish_accuracy(tmp_path, monkeypatch):
    source, moved, output = tmp_path / "source", tmp_path / "moved", tmp_path / "scored"
    captured_pool(source)
    shutil.copytree(source, moved)
    calls = []
    monkeypatch.setattr(score_scenario, "score", fake_scorer(calls))
    argv = ["--run", str(moved), "--output", str(output), "--program-only"]
    assert score_pool(argv) == 0
    summary = json.loads((moved / "summary.json").read_text())
    summary["queue_complete"] = False
    save(moved / "summary.json", summary)
    blocked = tmp_path / "blocked"
    with pytest.raises(SystemExit):
        score_pool(["--run", str(moved), "--output", str(blocked), "--program-only"])
    assert not blocked.exists() and len(calls) == 2


def test_independent_judge_config_dry_run_uses_only_judge_service(tmp_path, capsys, monkeypatch):
    run, output = tmp_path / "run", tmp_path / "scored"
    captured_pool(run)
    for key in ["OPENAI_BASE_URL", "OPENAI_API_KEY", "OPENAI_MODEL", "OSNATIVE_JUDGE_BASE_URL", "OSNATIVE_JUDGE_API_KEY", "OSNATIVE_JUDGE_MODEL"]:
        monkeypatch.delenv(key, raising=False)
    env = tmp_path / "judge.env"
    env.write_text("OSNATIVE_JUDGE_BASE_URL=https://judge.example.invalid/v1\nOSNATIVE_JUDGE_API_KEY=secret-test-key\nOSNATIVE_JUDGE_MODEL=vision-judge\n")
    env.chmod(0o600)
    assert score_pool(["--run", str(run), "--output", str(output), "--env-file", str(env), "--dry-run"]) == 0
    result = json.loads(capsys.readouterr().out)
    assert result["judge"]["model"] == "vision-judge"
    assert result["judge"]["base_url"] == "https://judge.example.invalid/v1"
    assert "secret-test-key" not in json.dumps(result) and not output.exists()


def test_resume_rejects_changed_source_before_calling_scorer(tmp_path, monkeypatch):
    run, output = tmp_path / "run", tmp_path / "scored"
    captured_pool(run)
    calls = []
    monkeypatch.setattr(score_scenario, "score", fake_scorer(calls))
    argv = ["--run", str(run), "--output", str(output), "--program-only"]
    assert score_pool(argv) == 0
    save(run / "scenes/first/report.json", {"scenario_id": "first", "changed": True})
    with pytest.raises(SystemExit):
        score_pool(argv + ["--resume"])
    assert len(calls) == 2



def test_resume_rebuilds_question_totals_from_verified_cached_scene_summaries(tmp_path, monkeypatch):
    run, output = tmp_path / "run", tmp_path / "scored"
    captured_pool(run)
    calls = []
    monkeypatch.setattr(score_scenario, "score", fake_scorer(calls))
    argv = ["--run", str(run), "--output", str(output), "--program-only"]
    assert score_pool(argv) == 0
    summary = json.loads((output / "summary.json").read_text())
    summary['user_activations']['ask_user_count'] = 999
    summary['tasks'][0]['score'] = 0
    save(output / "summary.json", summary)
    assert score_pool(argv + ["--resume"]) == 0
    repaired = json.loads((output / "summary.json").read_text())
    assert repaired['user_activations']['ask_user_count'] == 8
    assert repaired['user_activations']['ask_user_call_count'] == 2
    assert repaired['passed'] == 2 and repaired['failed'] == 0
    assert len(calls) == 2


@pytest.mark.parametrize('damage', ['missing', 'invalid_json', 'stale'])
def test_resume_rebuilds_deleted_or_damaged_aggregate_without_judging(tmp_path, monkeypatch, damage):
    run, output = tmp_path / 'run', tmp_path / 'scored'
    captured_pool(run)
    calls = []
    monkeypatch.setattr(score_scenario, 'score', fake_scorer(calls))
    argv = ['--run', str(run), '--output', str(output), '--program-only']
    assert score_pool(argv) == 0
    summary_path = output / 'summary.json'
    expected = json.loads(summary_path.read_text())
    if damage == 'missing':
        summary_path.unlink()
    elif damage == 'invalid_json':
        summary_path.write_text('{')
    else:
        save(summary_path, {'scenes': [], 'passed': 999})
    (output / 'tasks.csv').unlink()
    assert score_pool(argv + ['--resume']) == 0
    assert json.loads(summary_path.read_text()) == expected
    assert (output / 'tasks.csv').is_file() and len(calls) == 2


def test_resume_checks_all_cached_results_before_retrying_a_pending_scene(tmp_path, monkeypatch):
    run, output = tmp_path / 'run', tmp_path / 'scored'
    captured_pool(run)
    calls = []
    def score(report, scenario, folder, **kwargs):
        result = fake_scorer(calls)(report, scenario, folder, **kwargs)
        if report.parent.name == 'first':
            result['status'] = 'evaluation_incomplete'
            result['tasks'][0].update(score=None, evaluation_status='incomplete')
            save(folder / 'result.json', result)
            save(folder / 'score-summary.json', result)
        return result
    monkeypatch.setattr(score_scenario, 'score', score)
    argv = ['--run', str(run), '--output', str(output), '--program-only']
    assert score_pool(argv) == 2
    (output / 'scores/second/0001/result.json').write_text('changed')
    with pytest.raises(SystemExit):
        score_pool(argv + ['--resume'])
    assert len(calls) == 2


def test_legacy_summary_resume_uses_artifacts_and_creates_scene_receipts(tmp_path, monkeypatch):
    run, output = tmp_path / 'run', tmp_path / 'scored'
    captured_pool(run)
    calls = []
    monkeypatch.setattr(score_scenario, 'score', fake_scorer(calls))
    argv = ['--run', str(run), '--output', str(output), '--program-only']
    assert score_pool(argv) == 0
    for checkpoint in (output / 'checkpoints').glob('*.json'):
        checkpoint.unlink()
    summary = json.loads((output / 'summary.json').read_text())
    summary['scenes'][0]['tasks'][0]['score'] = 0
    summary['scenes'][0]['user_activations']['ask_user_count'] = 999
    save(output / 'summary.json', summary)
    assert score_pool(argv + ['--resume']) == 0
    final = json.loads((output / 'summary.json').read_text())
    assert final['passed'] == 2 and final['user_activations']['ask_user_count'] == 8
    assert len(list((output / 'checkpoints').glob('*.json'))) == 2 and len(calls) == 2


@pytest.mark.parametrize('damage', ['missing', 'invalid_json'])
def test_interrupted_pool_resumes_unstarted_scenes_without_an_aggregate(tmp_path, monkeypatch, damage):
    run, output = tmp_path / 'run', tmp_path / 'scored'
    captured_pool(run)
    calls = []
    def interrupted(report, scenario, folder, **kwargs):
        if report.parent.name == 'second':
            raise RuntimeError('process interrupted before scoring second scene')
        return fake_scorer(calls)(report, scenario, folder, **kwargs)
    monkeypatch.setattr(score_scenario, 'score', interrupted)
    argv = ['--run', str(run), '--output', str(output), '--program-only']
    with pytest.raises(RuntimeError):
        score_pool(argv)
    summary = output / 'summary.json'
    if damage == 'missing':
        summary.unlink()
    else:
        summary.write_text('{')
    monkeypatch.setattr(score_scenario, 'score', fake_scorer(calls))
    assert score_pool(argv + ['--resume']) == 0
    assert [row[0] for row in calls] == ['first', 'second']
    assert json.loads(summary.read_text())['user_activations']['ask_user_count'] == 8
