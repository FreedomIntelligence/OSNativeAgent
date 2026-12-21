"""Independent offline judge settings. Credentials never enter saved metadata."""
from dataclasses import replace
import math
import os

from osnativeworld.model_config import ModelConfig, read_dotenv, runtime_model_values


DEFAULT_JUDGE_MODEL = 'gpt-5.6-terra'
DEFAULT_JUDGE_TIMEOUT = 60


def judge_policy(*, model=None, timeout=None, env_file=None, environ=None):
    values = read_dotenv(env_file) if env_file is not None else {}
    # Standalone scoring preserves explicit process overrides. An experiment
    # supplies its sanitized child environment so its preview uses that same
    # policy, rather than unrelated defaults inherited by the parent shell.
    values.update(os.environ if environ is None else environ)
    policy = {'model': model or values.get('OSNATIVE_JUDGE_MODEL') or DEFAULT_JUDGE_MODEL,
              'timeout_s': float(timeout if timeout is not None else
                                 values.get('OSNATIVE_JUDGE_TIMEOUT', DEFAULT_JUDGE_TIMEOUT))}
    if not isinstance(policy['model'], str) or not policy['model'].strip():
        raise ValueError('Judge model must be a nonempty model name')
    if not math.isfinite(policy['timeout_s']) or policy['timeout_s'] <= 0:
        raise ValueError('Judge timeout must be finite and positive')
    return policy


def load_judge(env_file, policy, *, base_url=None):
    values = read_dotenv(env_file)
    values.update(os.environ)
    # The judge may use a separate service/key; unconfigured fields inherit the
    # ordinary model service. Resolve overrides before requiring credentials.
    for suffix in ('BASE_URL', 'API_KEY', 'API_FORMAT'):
        if values.get('OSNATIVE_JUDGE_' + suffix):
            values['OPENAI_' + suffix] = values['OSNATIVE_JUDGE_' + suffix]
    values['OPENAI_API_FORMAT'] = values.get('OSNATIVE_JUDGE_API_FORMAT', 'chat_completions')
    values['OPENAI_MODEL'] = policy['model']
    if base_url is not None:
        values['OPENAI_BASE_URL'] = base_url
    runtime_model_values({key: value for key, value in values.items() if key.startswith('OPENAI_')})
    config = ModelConfig.from_env(dotenv_path=env_file, environ=values)
    if config.api_format != 'chat_completions':
        raise ValueError('The offline rubric judge requires a Chat Completions compatible service')
    return replace(config, timeout_seconds=policy['timeout_s'], max_retries=0)
