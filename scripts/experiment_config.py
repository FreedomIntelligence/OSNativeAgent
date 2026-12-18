"""Experiment options independent of Agent code and local credentials."""
from dataclasses import dataclass, asdict, fields, replace
from contextlib import contextmanager
import json
import os
from pathlib import Path
import re

ROOT = Path(__file__).resolve().parents[1]
DEFAULT = ROOT / 'experiments/default.json'


@dataclass(frozen=True)
class ExperimentConfig:
    serial: str = 'emulator-5554'
    deployment: str = 'ondevice'
    agent_model: str | None = None
    user_model: str | None = None
    judge_model: str | None = None
    judge_base_url: str | None = None
    judge_timeout: float | None = None
    turn_timeout_s: float = 1800.0
    scoring: str = 'full'
    validation: str = 'standard'
    activation_mode: str = 'standard'
    output_root: str = 'results'
    state_home: str | None = None
    trajectory_root: str | None = None
    training_dir: str | None = None
    link_port: int | None = None
    client_port: int | None = None

    def validate(self):
        if not isinstance(self.serial, str) or not re.fullmatch(r'[A-Za-z0-9._:-]+', self.serial):
            raise ValueError('Invalid Android serial')
        for key, options in {'deployment': {'host', 'ondevice'},
                             'scoring': {'full', 'program-only', 'none'},
                             'validation': {'standard', 'audit'},
                             'activation_mode': {'standard', 'rolling'}}.items():
            value = getattr(self, key)
            if not isinstance(value, str) or value not in options:
                raise ValueError(f'Invalid experiment {key}: {value!r}')
        for key in ('agent_model', 'user_model', 'judge_model', 'judge_base_url'):
            value = getattr(self, key)
            if value is not None and (not isinstance(value, str) or not value.strip()):
                raise ValueError(f'{key} must be null or a nonempty model name')
        if not isinstance(self.output_root, str) or not self.output_root.strip():
            raise ValueError('output_root must be a nonempty path')
        for key in ('state_home', 'trajectory_root', 'training_dir'):
            value = getattr(self, key)
            if value is not None and (not isinstance(value, str) or not value.strip()):
                raise ValueError(f'{key} must be null or a nonempty path')
        for key in ('link_port', 'client_port'):
            value = getattr(self, key)
            if value is not None and (isinstance(value, bool) or not isinstance(value, int) or not 1024 <= value <= 65535):
                raise ValueError(f'{key} must be a port in 1024..65535')
        from osnativeworld.runtime_endpoints import runtime_ports
        runtime_ports({**self.runtime_environment()})
        import math
        if self.judge_timeout is not None and (isinstance(self.judge_timeout, bool) or not isinstance(self.judge_timeout, (int, float)) or not math.isfinite(self.judge_timeout) or self.judge_timeout <= 0):
            raise ValueError('judge_timeout must be finite and positive')
        if isinstance(self.turn_timeout_s, bool) or not isinstance(self.turn_timeout_s, (int, float)) or not math.isfinite(self.turn_timeout_s) or self.turn_timeout_s <= 0:
            raise ValueError('turn_timeout_s must be finite and positive')
        return self

    def public_dict(self):
        values = asdict(self)
        # Keep standard-mode resume identities compatible with registrations
        # predating this optional mode; rolling is always recorded explicitly.
        if self.activation_mode == 'standard':
            values.pop('activation_mode')
        return values

    def output_directory(self):
        path = Path(self.output_root).expanduser()
        return path if path.is_absolute() else ROOT / path

    def runtime_environment(self):
        values = {'OSA_ACTIVATION_MODE': self.activation_mode}
        for key, env in [('state_home', 'DSH_HOME'), ('trajectory_root', 'OSA_TRAJECTORY_ROOT'),
                         ('training_dir', 'OSA_TRAINING_DIR'), ('link_port', 'OSA_LINK_PORT'),
                         ('client_port', 'OSA_CLIENT_PORT')]:
            value = getattr(self, key)
            if value is not None:
                if key.endswith('port'):
                    values[env] = str(value)
                else:
                    path = Path(value).expanduser()
                    values[env] = str((path if path.is_absolute() else ROOT / path).resolve())
        return values


def load_experiment(path=None, **overrides):
    source = Path(path).expanduser() if path else DEFAULT
    data = json.loads(source.read_text())
    if not isinstance(data, dict):
        raise ValueError('Experiment configuration must be a JSON object')
    allowed = {f.name for f in fields(ExperimentConfig)}
    unknown = (set(data) | set(overrides)) - allowed
    if unknown:
        raise ValueError('Unknown experiment settings: ' + ', '.join(sorted(unknown)))
    # None CLI values mean "no override"; JSON null models inherit .env.
    config = ExperimentConfig(**data)
    return replace(config, **{k: v for k, v in overrides.items() if v is not None}).validate()


@contextmanager
def experiment_environment(config):
    from osnativeworld.benchmark.execution_policy import validation_policy
    values = {**config.runtime_environment(), 'OSNATIVE_VALIDATION': config.validation, 'OPENAI_MODEL': config.agent_model,
              'OSNATIVEWORLD_USER_AGENT_MODEL': config.user_model}
    saved = {key: os.environ.get(key) for key, value in values.items() if value is not None}
    try:
        for key, value in values.items():
            if value is not None:
                os.environ[key] = value
        with validation_policy(config.validation):
            yield
    finally:
        for key, previous in saved.items():
            if previous is None:
                os.environ.pop(key, None)
            else:
                os.environ[key] = previous


if __name__ == '__main__':
    import argparse
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument('--config', type=Path)
    args = parser.parse_args()
    print(json.dumps(load_experiment(args.config).public_dict(), indent=2))
