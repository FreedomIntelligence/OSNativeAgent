"""Select successful scene-bound completions and prepare portable SFT datasets."""
from __future__ import annotations
import argparse
from collections import Counter
import hashlib
import json
import math
from pathlib import Path

from .artifact_paths import inside_reference
from .sft_export import _private, _write
from .sft_format import convert_native, _canonical_example, tokenize_completion


def _digest(value):
    return hashlib.sha256(json.dumps(value, sort_keys=True, ensure_ascii=False, separators=(',', ':')).encode()).hexdigest()


def quality_issue(row, *, include_evaluation=False):
    if row.get('protocol') != 'osnative.pipeline_record.v1' or not isinstance(row.get('record'), dict):
        return 'invalid_pipeline_record'
    record = row['record']
    source, status = record.get('source', {}), record.get('status', {})
    if source.get('component') != 'agent':
        return 'auxiliary_component'
    if (status.get('http_status') != 200 or status.get('capture_complete') is not True
            or status.get('logical_call_finished') is not True or status.get('parse_status') != 'parsed'
            or status.get('issues') or row.get('metadata', {}).get('issues')):
        return 'incomplete_or_failed_attempt'
    if status.get('is_final_attempt') is not True:
        return 'not_verified_final_attempt'
    association = row.get('metadata', {}).get('run_association', {})
    if association.get('status') != 'matched' or len(association.get('matches', [])) != 1:
        return 'unverified_or_ambiguous_run'
    scene = association['matches'][0]['scene']
    if scene.get('execution_valid') is not True or scene.get('score_source_verified') is not True:
        return 'invalid_execution_or_score_source'
    role = scene.get('source_dataset_role')
    if role not in {'training', 'evaluation'} or (role == 'evaluation' and not include_evaluation):
        return 'evaluation_or_unknown_dataset_role'
    score = scene.get('score', {})
    tasks = score.get('tasks', [])
    # Multi-task sessions have a full-scene label. Never project an individual
    # task's passing score onto unrelated actions from that Session.
    if (score.get('status') != 'complete' or not tasks or not scene.get('task_ids')
            or len(tasks) != len(scene['task_ids'])
            or {task.get('task_id') for task in tasks} != set(scene['task_ids'])
            or any(type(task.get('score')) not in {int, float} or task['score'] != 1 or task.get('evaluation_status') != 'complete' for task in tasks)):
        return 'scene_not_fully_successful'
    response = record.get('response', {})
    if source.get('api_format') == 'chat_completions':
        choices = response.get('choices', [])
        if len(choices) != 1 or choices[0].get('finish_reason') not in {'stop', 'tool_calls'}:
            return 'unfinished_completion'
    elif source.get('api_format') == 'responses' and response.get('status') != 'completed':
        return 'unfinished_completion'
    return None


def _hash_file(path):
    digest = hashlib.sha256()
    with Path(path).open('rb') as stream:
        for chunk in iter(lambda: stream.read(1024 * 1024), b''):
            digest.update(chunk)
    return digest.hexdigest()


def collection_records(collection):
    collection = Path(collection).resolve()
    manifest = json.loads(collection.read_text())
    if manifest.get('protocol') != 'osnative.training_collection.v1':
        raise ValueError('Expected a collected training archive')
    paths = []
    for archive in manifest['archives']:
        if archive['status'] == 'no_captured_calls':
            continue
        if archive['status'] != 'complete':
            raise ValueError('Incomplete collection entry')
        path = inside_reference(collection.parent, archive['records'])
        if _hash_file(path) != archive['records_sha256']:
            raise ValueError('Collected records changed')
        paths.append(path)
    if not paths:
        raise ValueError('The collection contains no captured calls')
    return paths


def _jsonl(path):
    with path.open(encoding='utf-8') as stream:
        for number, line in enumerate(stream, 1):
            yield number, json.loads(line)


def prepare_dataset(records, output, *, reasoning='answer', include_evaluation=False, ratios=(.8, .1, .1), seed=17001):
    if reasoning not in {'answer', 'think'} or len(ratios) != 3 or any(not math.isfinite(r) or r < 0 for r in ratios) or not math.isclose(sum(ratios), 1):
        raise ValueError('Invalid reasoning mode or split ratios')
    output = Path(output).resolve()
    if output.exists():
        raise ValueError('Dataset output already exists; choose a new directory')
    selected, rejected, duplicates, sources = [], [], {}, []
    parents = {}
    forced_test = set()

    def find(group):
        parents.setdefault(group, group)
        root = group
        while parents[root] != root:
            root = parents[root]
        while parents[group] != group:
            previous = parents[group]
            parents[group] = root
            group = previous
        return root

    for source_path in records:
        source_path = Path(source_path).resolve()
        source_hash = _hash_file(source_path)
        source_manifest = json.loads(source_path.with_name('manifest.json').read_text())
        if source_manifest.get('protocol') != 'osnative.pipeline_records_manifest.v1' or source_manifest.get('output_sha256', {}).get('records.jsonl') != source_hash:
            raise ValueError('Pipeline input failed its manifest hash check')
        sources.append({'sha256': source_hash, 'manifest_sha256': _digest(source_manifest)})
        for number, row in _jsonl(source_path):
            issue = quality_issue(row, include_evaluation=include_evaluation)
            identity = {'source_sha256': source_hash, 'line': number}
            if issue:
                rejected.append({**identity, 'reason': issue})
                continue
            try:
                example, has_reasoning = convert_native(row['native_example'], reasoning=reasoning)
            except (ValueError, KeyError, TypeError) as error:
                rejected.append({**identity, 'reason': str(error)})
                continue
            scene = row['metadata']['run_association']['matches'][0]['scene']
            group = str(scene.get('split_group') or scene['scenario_id'])
            find(group)
            if scene['source_dataset_role'] == 'evaluation':
                forced_test.add(group)
            content_hash = _canonical_example(example)
            if content_hash in duplicates:
                prior = duplicates[content_hash]
                parents[find(group)] = find(prior['metadata']['split_group'])
                rejected.append({**identity, 'reason': 'duplicate', 'retained_id': prior['metadata']['example_id']})
                continue
            example['metadata'] = {**identity, 'example_id': content_hash, 'split_group': group,
                'scenario_id': scene['scenario_id'], 'run_id': scene['run_id'],
                'call_id': row['record']['source']['call_id'], 'attempt_id': row['record']['source']['attempt_id'],
                'dataset_role': scene['source_dataset_role'], 'label_scope': 'whole_scene_all_tasks_passed',
                'loss_scope': 'current_completion', 'returned_text_reasoning': has_reasoning,
                'reasoning_encoding': reasoning, 'task_ids': scene['task_ids']}
            selected.append(example)
            duplicates[content_hash] = example
    forced_roots = {find(group) for group in forced_test}
    groups = sorted({find(group) for group in parents} - forced_roots, key=lambda group: _digest([seed, group]))
    sizes = [math.floor(len(groups) * ratio) for ratio in ratios]
    for index in sorted(range(3), key=lambda i: len(groups) * ratios[i] - sizes[i], reverse=True)[:len(groups) - sum(sizes)]:
        sizes[index] += 1
    # Keep nonempty validation/test when there are enough independent templates.
    if len(groups) >= sum(r > 0 for r in ratios):
        for i, ratio in enumerate(ratios):
            if ratio > 0 and sizes[i] == 0:
                donor = max(range(3), key=lambda j: sizes[j])
                sizes[donor] -= 1
                sizes[i] += 1
    split_by_root = {root: 'test' for root in forced_roots}
    offset = 0
    for split, size in zip(('train', 'validation', 'test'), sizes):
        for group in groups[offset:offset + size]:
            split_by_root[group] = split
        offset += size
    assignment = {group: split_by_root[find(group)] for group in parents}
    output.mkdir(parents=True, mode=0o700)
    counts = Counter()
    for split in ('train', 'validation', 'test'):
        with _private(output / f'{split}.jsonl') as stream:
            for example in selected:
                if assignment[example['metadata']['split_group']] == split:
                    _write(stream, example)
                    counts[split] += 1
    with _private(output / 'rejected.jsonl') as stream:
        for rejection in rejected:
            _write(stream, rejection)
    manifest = {'protocol': 'osnative.sft_dataset.v1', 'format': 'conversational_prompt_completion_with_tools',
        'sources': sources, 'selected': len(selected), 'rejected': len(rejected),
        'rejection_reasons': dict(Counter(row['reason'] for row in rejected)),
        'splits': {split: counts[split] for split in ('train', 'validation', 'test')}, 'group_assignment': assignment,
        'seed': seed, 'ratios': list(ratios), 'reasoning': reasoning, 'loss_scope': 'current_completion',
        'evaluation_policy': 'explicit_opt_in_test_only' if include_evaluation else 'excluded',
        'multimodal_policy': 'rejected_with_reason_requires_multimodal_trainer; originals remain in source material',
        'output_sha256': {path.name: hashlib.sha256(path.read_bytes()).hexdigest() for path in output.iterdir()}}
    with _private(output / 'manifest.json') as stream:
        _write(stream, manifest)
    return manifest


def main(argv=None):
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument('--records', type=Path, action='append', help='Pipeline records.jsonl; repeat for independent archives')
    parser.add_argument('--collection', type=Path, action='append', help='collection.json produced by collect-sft; repeat if needed')
    parser.add_argument('--output', type=Path, required=True)
    parser.add_argument('--reasoning', choices=['answer', 'think'], default='answer')
    parser.add_argument('--include-evaluation', action='store_true', help='Evaluation examples are forced into test, including duplicate-connected groups')
    parser.add_argument('--ratios', type=float, nargs=3, default=(.8, .1, .1), metavar=('TRAIN', 'VALIDATION', 'TEST'))
    parser.add_argument('--seed', type=int, default=17001)
    args = parser.parse_args(argv)
    records = list(args.records or [])
    for collection in args.collection or []:
        records.extend(collection_records(collection))
    if not records:
        parser.error('--records or --collection is required')
    result = prepare_dataset(records, args.output, reasoning=args.reasoning, include_evaluation=args.include_evaluation,
                             ratios=tuple(args.ratios), seed=args.seed)
    print(json.dumps({key: result[key] for key in ('selected', 'rejected', 'splits', 'rejection_reasons')}, ensure_ascii=False))
    return 0


if __name__ == '__main__':
    raise SystemExit(main())
