"""Preserve all model records for downstream rewriting and selection."""
from __future__ import annotations

import argparse
import base64
from collections import Counter, defaultdict
import hashlib
import json
import os
from pathlib import Path

from .training_export import (
    ParseError, _CHAT_REASONING_FIELDS, _is_reasoning_part, _json, _returned_reasoning,
)
from .artifact_paths import inside_reference


def _hash(path):
    return hashlib.sha256(path.read_bytes()).hexdigest()


def _material(data):
    try:
        return {'encoding': 'utf-8', 'body': data.decode('utf-8')}
    except UnicodeError:
        return {'encoding': 'base64', 'body': base64.b64encode(data).decode('ascii')}


def _write(handle, value):
    handle.write(json.dumps(value, ensure_ascii=True, sort_keys=True, separators=(',', ':')) + '\n')


def _private(path):
    return os.fdopen(os.open(path, os.O_WRONLY | os.O_CREAT | os.O_EXCL, 0o600), 'w', encoding='utf-8')


def _record_reasoning(record):
    if not isinstance(record, dict):
        return None
    if 'returned_reasoning' in record:
        return record['returned_reasoning']
    source = record.get('source')
    return _returned_reasoning(source.get('api_format') if isinstance(source, dict) else None,
                               record.get('response'), record.get('assistant'))


def _answer_message(message):
    if (message.get('role') != 'assistant'
            or set(message) - ({'type', 'id', 'status', 'role', 'content', 'tool_calls', 'refusal'} | _CHAT_REASONING_FIELDS)):
        return None
    answer = {key: value for key, value in message.items() if key not in _CHAT_REASONING_FIELDS}
    content = answer.get('content')
    if content is not None and not isinstance(content, (str, list)):
        return None
    if isinstance(content, list):
        if any(not _is_reasoning_part(part) and not (
                isinstance(part, dict) and part.get('type') in ('text', 'output_text')
                and isinstance(part.get('text'), str)) for part in content):
            return None
        answer['content'] = [part for part in content if not _is_reasoning_part(part)]
    return answer


def _native(record):
    """Keep native API output and expose a separate answer-only training view.

    Reasoning is optional source material. Summaries and encrypted items are not
    converted to ordinary answers, decoded or selected as supervision.
    """
    if not isinstance(record, dict):
        return None
    source, request, assistant = record.get('source'), record.get('request'), record.get('assistant')
    if not isinstance(source, dict) or not isinstance(request, dict) or assistant is None:
        return None
    api = source.get('api_format')
    if api == 'chat_completions' and isinstance(request.get('messages'), list) and isinstance(assistant, dict):
        answer = _answer_message(assistant)
        return {'api_format': api, 'prompt': request['messages'], 'completion': [assistant],
                'answer_completion': [answer] if answer is not None else None,
                'returned_reasoning': _record_reasoning(record),
                'tools': request.get('tools', [])}
    if api == 'responses' and isinstance(request.get('input'), (str, list)) and isinstance(assistant, list):
        answer = []
        for item in assistant:
            if _is_reasoning_part(item):
                continue
            if isinstance(item, dict) and item.get('type') == 'message':
                value = _answer_message(item)
            elif isinstance(item, dict) and item.get('type') == 'function_call':
                value = item
            else:
                value = None
            if value is None:
                answer = None
                break
            answer.append(value)
        result = {'api_format': api, 'input': request['input'], 'output': assistant,
                  'answer_output': answer, 'returned_reasoning': _record_reasoning(record),
                  'tools': request.get('tools', [])}
        for key in ('instructions', 'previous_response_id', 'conversation'):
            if key in request:
                result[key] = request[key]
        return result
    return None


def _external_images(value):
    images = set()
    if isinstance(value, list):
        for item in value:
            images.update(_external_images(item))
    elif isinstance(value, dict):
        kind = value.get('type')
        if isinstance(kind, str) and kind in {'image_url', 'input_image', 'image'}:
            url = value.get('image_url', value.get('url'))
            if isinstance(url, dict):
                url = url.get('url')
            if isinstance(url, str) and url.startswith(('https://', 'http://')):
                images.add(url)
        for item in value.values():
            images.update(_external_images(item))
    return images


def _run_annotations(run):
    """Read optional run metadata; its availability never selects source rows."""
    owners = defaultdict(list)
    files = {}
    if run is None:
        return owners, {'status': 'not_provided'}, files
    try:
        root = Path(run).resolve()
    except (OSError, ValueError, RuntimeError, TypeError) as error:
        return owners, {'status': 'unavailable', 'issues': [str(error)]}, files

    def document(path):
        if not path.resolve().is_relative_to(root) or not path.is_file() or path.is_symlink():
            raise ValueError('missing_or_external_run_source')
        data = path.read_bytes()
        files[path.relative_to(root).as_posix()] = hashlib.sha256(data).hexdigest()
        value = _json(data, 'invalid_run_source')
        if not isinstance(value, dict):
            raise ValueError('invalid_run_source')
        return value

    def reference(value):
        if not isinstance(value, str) or not value:
            raise ValueError('missing_run_source_path')
        return inside_reference(root, value)

    try:
        summary = document(root / 'summary.json')
        if not isinstance(summary.get('scenes'), list):
            raise ValueError('invalid_run_summary')
    except (OSError, ValueError, RuntimeError, TypeError) as error:
        return owners, {'status': 'unavailable', 'issues': [str(error)]}, files
    scene_annotations = []
    for row in summary['scenes']:
        if not isinstance(row, dict):
            continue
        name = row.get('name')
        if not isinstance(name, str) or Path(name).name != name or name in {'', '.', '..'}:
            continue
        info = {key: row.get(key) for key in (
            'name', 'score_status', 'execution_valid', 'formal_score_eligible')}
        info['source_dataset_role'] = row.get('dataset_role', summary.get('dataset_role', 'evaluation'))
        info['split_group'] = row.get('split_group', name)
        index = {}
        try:
            scene_dir = reference(row.get('scene_dir', f'scenes/{name}'))
            index = document(scene_dir / 'training-index.json')
            info['index_status'] = index.get('status')
            info['scenario_id'] = index.get('scenario_id')
            info['run_id'] = index.get('run_id')
            report_path = reference(row.get('report'))
            scenario_path = scene_dir / 'scenario.json'
            report = document(report_path)
            scenario_source = document(scenario_path)
            info['task_ids'] = [item['task_id'] for item in scenario_source.get('tasks', []) if isinstance(item, dict) and 'task_id' in item]
            info['source_identity_verified'] = (
                index.get('protocol') == 'osnative.training_index.v1'
                and index.get('run_id') == report.get('run_id')
                and index.get('scenario_id') == report.get('scenario_id')
                and index.get('report_sha256') == _hash(report_path)
                and index.get('scenario_sha256') == _hash(scenario_path))
        except (OSError, ValueError, RuntimeError, TypeError) as error:
            info['index_status'] = 'unavailable'
            info['association_issue'] = str(error)
            info['source_identity_verified'] = False
        if row.get('score_summary'):
            try:
                score = document(reference(row['score_summary']))
                score_identity = score.get('verification_identity', {})
                info['score_source_verified'] = (
                    info.get('source_identity_verified') is True
                    and score_identity.get('report_sha256') == index.get('report_sha256')
                    and score_identity.get('scenario_sha256') == index.get('scenario_sha256'))
                info['score'] = {key: score.get(key) for key in (
                    'status', 'tasks', 'task_summary', 'score_admission', 'protocol', 'verification_identity')}
            except (OSError, ValueError, RuntimeError, TypeError) as error:
                info['score_metadata_issue'] = str(error)
        scene_annotations.append(info)
        calls = index.get('calls')
        if isinstance(calls, list):
            for call in calls:
                if isinstance(call, dict) and isinstance(call.get('call_id'), str):
                    owners[call['call_id']].append({'scene': info, 'indexed_call': call})
    return owners, {'status': 'available', 'scenes': scene_annotations}, files


def export_sft(records, output, *, run=None):
    """Retain every input row and optionally annotate it with saved run metadata.

    The output is source material for another pipeline. Status, component,
    retries, duplicate identities and business results do not remove records.
    """
    records = Path(records).resolve()
    output = Path(output).absolute()
    if not records.is_file():
        raise ValueError('Records must be an existing file')
    if output.exists() or output.is_symlink():
        raise ValueError('Output already exists; select a new directory')
    owners, run_metadata, run_files = _run_annotations(run)
    output.mkdir(parents=True, mode=0o700)
    os.chmod(output, 0o700)
    source_hash = hashlib.sha256()
    retained = reasoning_records = 0
    native_counts, statuses = Counter(), Counter()
    with records.open('rb') as inputs, _private(output / 'records.jsonl') as target:
        for number, line in enumerate(inputs, 1):
            source_hash.update(line)
            retained += 1
            issues = []
            try:
                record = _json(line, 'unparsed_input_record')
                raw_input = None
            except (ParseError, RecursionError):
                record, raw_input = None, _material(line)
                issues.append('unparsed_input_record')
            if not line.endswith(b'\n'):
                issues.append('missing_record_newline')
            native = _native(record)
            if native is not None:
                answer_field = 'answer_completion' if native['api_format'] == 'chat_completions' else 'answer_output'
                if native.get(answer_field) is None:
                    issues.append('answer_view_unavailable')
            reasoning_records += _record_reasoning(record) is not None
            source = record.get('source') if isinstance(record, dict) else None
            call_id = source.get('call_id') if isinstance(source, dict) else None
            matches = owners.get(call_id, []) if isinstance(call_id, str) else []
            association = {'status': 'not_requested' if run is None else 'unmatched', 'matches': matches}
            if matches:
                association['call_identity_verified'] = all(
                    item['indexed_call'].get('session_id') == source.get('session_id')
                    and item['indexed_call'].get('component') == source.get('component') for item in matches)
                verified = association['call_identity_verified'] and all(
                    item['scene'].get('source_identity_verified') is True
                    and item['scene'].get('index_status') == 'complete' for item in matches)
                association['status'] = ('ambiguous' if len(matches) != 1 else
                                         'matched' if verified else 'unverified')
            status = record.get('status') if isinstance(record, dict) else None
            parse_status = status.get('parse_status', 'unspecified') if isinstance(status, dict) else 'unspecified'
            if not isinstance(parse_status, str):
                parse_status = 'unspecified'
            statuses[parse_status] += 1
            if native:
                native_counts[native['api_format']] += 1
            metadata = {'record_line': number, 'issues': issues, 'run_association': association,
                        'external_images': sorted(_external_images(record.get('request')))
                        if isinstance(record, dict) else []}
            _write(target, {'protocol': 'osnative.pipeline_record.v1', 'record': record,
                            'raw_input': raw_input, 'native_example': native, 'metadata': metadata})
    manifest = {'protocol': 'osnative.pipeline_records_manifest.v1', 'retained': retained,
                'returned_reasoning_records': reasoning_records,
                'filtered': False, 'deduplicated': False, 'components': 'all',
                'native_examples': dict(sorted(native_counts.items())),
                'parse_statuses': dict(sorted(statuses.items())),
                'records_sha256': source_hash.hexdigest(), 'run_metadata': run_metadata,
                'run_source_files': dict(sorted(run_files.items())),
                'output_sha256': {'records.jsonl': _hash(output / 'records.jsonl')},
                'purpose': 'source_material_for_downstream_pipelines'}
    with _private(output / 'manifest.json') as handle:
        _write(handle, manifest)
    return manifest


def main(argv=None):
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument('--records', type=Path, required=True, help='All-attempt model records JSONL')
    parser.add_argument('--output', type=Path, required=True, help='New private output directory')
    parser.add_argument('--run', type=Path, help='Optional saved benchmark metadata')
    args = parser.parse_args(argv)
    try:
        result = export_sft(args.records, args.output, run=args.run)
    except (OSError, ValueError) as error:
        parser.error(str(error))
    print(json.dumps({key: result[key] for key in ('retained', 'native_examples', 'parse_statuses')}, sort_keys=True))
    return 0
