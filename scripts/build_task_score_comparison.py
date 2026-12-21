#!/usr/bin/env python3
"""Export an offline task-by-task comparison from explicitly selected scores.

No model calls, rescoring, best-attempt selection, or source mutations. A manifest
names each statistics/score summary; interrupted and unstarted tasks stay unscored.
"""
from __future__ import annotations

import argparse
import csv
from datetime import datetime, timezone
import hashlib
import html
import json
import os
from pathlib import Path
import sys

ROOT = Path(__file__).resolve().parents[1]
sys.path.insert(0, str(ROOT / 'src'))
from osnativeworld.bounded_json import load_json

LABELS = {'pass': '✓ 对', 'fail': '✗ 错', 'unknown': '? 未定',
          'not_started': '— 未跑', 'interrupted_by_user': 'Ⅱ 人为中断',
          'environment_interrupted': 'Ⅱ 环境中断'}


def sha(path):
    return hashlib.sha256(Path(path).read_bytes()).hexdigest()


def verdict(score):
    return 'pass' if score == 1 else 'fail' if score == 0 else 'unknown'


def failure_details(result, task_id):
    task = next(t for t in result['task_results'] if t['task_id'] == task_id)
    failed = []
    for kind in ('milestones', 'minefields'):
        for rule in task.get(kind, []):
            if rule.get('passed') is not False:
                continue
            for predicate in rule.get('predicates', []):
                if predicate.get('passed') is (kind == 'minefields'):
                    failed.append({'kind': kind, 'rule': rule.get('rule_id'), 'stages': rule.get('stages'), **predicate})
    reviews = [{k: r.get(k) for k in ('id', 'stage', 'verdict', 'rationale', 'check_verdicts', 'rubric', 'evidence_sha256')}
               for r in result.get('reviews', []) if r.get('task_id') == task_id and r.get('verdict') != 'pass']
    return {'failed_conditions': failed, 'failed_reviews': reviews}


def export(manifest_path, output):
    manifest = load_json(manifest_path)
    output.mkdir(parents=True, exist_ok=True)
    baseline = load_json(manifest['baseline_tasks'])['tasks']
    tasks = {t['task_id']: {k: t.get(k) for k in ('task_id', 'scene', 'title', 'challenge')} for t in baseline}
    assert len(tasks) == len(baseline) == manifest['expected_tasks']
    scene_order = manifest['scene_order']
    by_scene = {s: {k for k, t in tasks.items() if t['scene'] == s} for s in scene_order}
    assert set().union(*by_scene.values()) == set(tasks)
    source_cache = {}

    def source(path):
        path = Path(path).resolve()
        if str(path) not in source_cache:
            source_cache[str(path)] = {'value': load_json(path), 'sha256': sha(path)}
        return source_cache[str(path)]['value']

    results, scene_rows, totals = {}, [], []
    for group in manifest['groups']:
        cells = {}
        if group.get('task_file'):
            # Historical adopted decisions are authoritative; do not silently
            # replace them with a different original, pre-review score.
            p = Path(group['task_file']).resolve()
            for t in source(p)['tasks']:
                cells[t['task_id']] = {'status': verdict(t.get('score')), 'score': t.get('score'),
                    'statistics': str(p), 'finding': t.get('finding'), 'score_origin': t.get('score_origin'),
                    'original_score': t.get('original_score'), 'original_result': t.get('original_result'),
                    'result': str(p.parent / t['result']), 'review_source': str(p.parent / t['reviews']),
                    'details': {'historical_adopted_finding': t.get('finding')}}
        for entry in group.get('entries', []):
            s = entry['scene']; p = Path(entry['statistics']).resolve()
            selected = [t for t in source(p)['tasks'] if t['scene'] == s]
            assert {t['task_id'] for t in selected} == by_scene[s], (group['id'], s, 'task membership mismatch')
            su_path = Path(entry['score_summary']).resolve()
            summary = source(su_path)
            if 'scenes' in summary:
                score_scene = next(r for r in summary['scenes'] if r['name'] == s)
                result_path = (su_path.parent / score_scene['score_summary']).parent / 'result.json'
            else:
                result_path = su_path.parent / 'result.json'
            result = source(result_path)
            for t in selected:
                tid = t['task_id']; assert tid not in cells, (group['id'], tid, 'duplicate selected score')
                status = verdict(t.get('score'))
                raw = next(r for r in result['task_results'] if r['task_id'] == tid)
                if status in ('pass', 'fail'):
                    assert raw['result'] == {'pass': 'passed', 'fail': 'failed'}[status], (group['id'], tid, 'score disagreement')
                cells[tid] = {'status': status, 'score': t.get('score'), 'statistics': str(p),
                    'score_summary': str(su_path), 'result': str(result_path),
                    'details': failure_details(result, tid) if status != 'pass' else {}}
        assert set(cells) <= set(tasks), (group['id'], 'unknown task IDs')
        for tid, t in tasks.items():
            if tid not in cells:
                status = group.get('unscored', {}).get(t['scene'])
                assert status in LABELS and status not in ('pass', 'fail'), (group['id'], tid, 'missing score must be explained')
                cells[tid] = {'status': status, 'score': None, 'details': {}, 'status_source': group['status_source']}
        results[group['id']] = cells
        graded = sum(c['status'] in ('pass', 'fail') for c in cells.values())
        passed = sum(c['status'] == 'pass' for c in cells.values())
        assert [passed, graded] == group['expected_passed_graded'], (group['id'], passed, graded)
        totals.append({'group': group['id'], 'label': group['label'], 'passed': passed, 'graded': graded,
                       'unscored': len(tasks) - graded, 'success_percent_of_graded': 100 * passed / graded if graded else None})
    for s in scene_order:
        row = {'scene': s, 'tasks': len(by_scene[s])}
        for group in manifest['groups']:
            cells = [results[group['id']][tid] for tid in by_scene[s]]
            graded = sum(c['status'] in ('pass', 'fail') for c in cells)
            row[group['label']] = f"{sum(c['status'] == 'pass' for c in cells)}/{graded}" if graded else LABELS[cells[0]['status']]
        scene_rows.append(row)
    ordered = sorted(tasks, key=lambda tid: (scene_order.index(tasks[tid]['scene']), tid))
    task_rows = []
    long_rows = []
    for tid in ordered:
        t = tasks[tid]
        task_rows.append({'场景': t['scene'], '题号': tid, '题目': t['title'], **{g['label']: LABELS[results[g['id']][tid]['status']] for g in manifest['groups']}})
        for g in manifest['groups']:
            c = results[g['id']][tid]
            long_rows.append({'model': manifest['model'], 'round': g['label'], 'scene': t['scene'], 'task_id': tid, 'title': t['title'],
                'status': c['status'], 'score': c['score'], 'finding': c.get('finding', ''),
                'details': json.dumps(c['details'], ensure_ascii=False), 'statistics': c.get('statistics', ''), 'result': c.get('result', '')})
    for name, entries in [('tasks.csv', task_rows), ('task-details.csv', long_rows), ('scenes.csv', scene_rows), ('totals.csv', totals)]:
        with (output / name).open('w', encoding='utf-8-sig', newline='') as f:
            w = csv.DictWriter(f, fieldnames=list(entries[0])); w.writeheader(); w.writerows(entries)
    data = {'created_at': datetime.now(timezone.utc).isoformat(), 'manifest': manifest, 'totals': totals,
            'scenes': scene_rows, 'tasks': [{**tasks[tid], 'results': {g['id']: results[g['id']][tid] for g in manifest['groups']}} for tid in ordered],
            'sources': {p: v['sha256'] for p, v in source_cache.items()}, 'source_mutations': False, 'model_calls': 0}
    (output / 'comparison.json').write_text(json.dumps(data, ensure_ascii=False, indent=2) + '\n')
    render_html(data, output)
    print(json.dumps({'model': manifest['model'], 'tasks': len(tasks), 'totals': totals, 'output': str(output)}, ensure_ascii=False))


def render_html(data, output):
    esc = lambda s: html.escape(str(s), quote=True)
    groups = data['manifest']['groups']
    head = ''.join('<th>' + esc(g['label']) + '</th>' for g in groups)
    scene_table = ''.join('<tr><th>' + esc(r['scene']) + f" ({r['tasks']})</th>" + ''.join('<td>' + esc(r[g['label']]) + '</td>' for g in groups) + '</tr>' for r in data['scenes'])
    rows = []
    for t in data['tasks']:
        decided = {c['status'] for c in t['results'].values() if c['status'] in ('pass', 'fail')}
        cells = []
        for g in groups:
            c = t['results'][g['id']]; status = c['status']
            info = '<p>未取得完整计分结果，不计作模型做错。</p>' if status not in ('pass', 'fail', 'unknown') else ''
            if c.get('details'):
                info += '<pre>' + esc(json.dumps(c['details'], ensure_ascii=False, indent=2)) + '</pre>'
            elif status == 'pass':
                info += '<p>保留原始通过判定。</p>'
            for key, label in [('statistics', '成绩来源'), ('result', '原始评分'), ('review_source', '历史采用复核'), ('status_source', '中断／运行状态')]:
                if c.get(key):
                    href = os.path.relpath(c[key], output)
                    info += f'<p><a href="{esc(href)}">{label}</a></p>'
            cells.append(f'<td class="{status}"><details><summary>{LABELS[status]}</summary>{info}</details></td>')
        rows.append(f'<tr data-change="{str(len(decided) > 1).lower()}"><td>{esc(t["scene"])}</td><td>{esc(t["task_id"])}</td><th>{esc(t["title"])}</th>' + ''.join(cells) + '</tr>')
    conditions = ''.join(f'<li><b>{esc(g["label"])}：</b>{esc(g["condition"])}</li>' for g in groups)
    totals = '；'.join(f'{esc(t["label"])} <b>{t["passed"]}/{t["graded"]}</b>' for t in data['totals'])
    notes = ''.join('<li>' + esc(n) + '</li>' for n in data['manifest'].get('notes', []))
    page = '''<!doctype html><html lang="zh-CN"><meta charset="utf-8"><meta name="viewport" content="width=device-width,initial-scale=1">
<title>MODEL · 88 题逐项对照</title><style>
body{font-family:system-ui,sans-serif;margin:28px;color:#17212b;background:#f8fafc}h1{font-size:26px}p,li{line-height:1.65}.wrap{overflow:auto}table{border-collapse:collapse;width:100%;background:white;margin:18px 0}th,td{border:1px solid #dae1e8;padding:10px;vertical-align:top;text-align:left}thead th{position:sticky;top:0;background:#edf2f7;z-index:1}td.pass summary{color:#087040}td.fail summary{color:#b42318}summary{cursor:pointer;white-space:nowrap;font-weight:650}pre{max-width:460px;max-height:380px;overflow:auto;white-space:pre-wrap;font-size:12px}input[type=search]{width:320px;padding:9px}a{color:#1659a0}.hint{color:#526170;font-size:14px}#tasks th{min-width:160px}.toolbar{position:sticky;top:0;background:#f8fafc;padding:10px 0;z-index:2}
</style><h1>MODEL · 88 题逐项对照</h1><p>TOTALS</p><p><a href="tasks.csv">逐题 CSV</a> · <a href="scenes.csv">逐场 CSV</a> · <a href="task-details.csv">评分细节 CSV</a> · <a href="comparison.json">来源与哈希 JSON</a></p>
<p class="hint">✓ 对、✗ 错均保留原始成绩。未跑和中断不算错；点击判定查看原始评分条件或来源。失败理由是原评分记录，不代表已确认都是模型责任。</p><details><summary>版本、计分口径与已知限制</summary><ul>CONDITIONS</ul><ul>NOTES</ul></details>
<h2>每个场景</h2><div class="wrap"><table><thead><tr><th>场景（题数）</th>HEAD</tr></thead><tbody>SCENES</tbody></table></div>
<h2>每道题</h2><div class="toolbar"><input id="search" type="search" placeholder="搜索场景、题号、题目"> <label><input id="changed" type="checkbox">只看已评分轮次对错不同的题</label> <span id="count"></span></div><div class="wrap"><table id="tasks"><thead><tr><th>场景</th><th>题号</th><th>题目</th>HEAD</tr></thead><tbody>ROWS</tbody></table></div>
<script>const rows=[...document.querySelectorAll('#tasks tbody tr')];function filter(){const q=document.querySelector('#search').value.toLowerCase();const changed=document.querySelector('#changed').checked;let n=0;for(const row of rows){row.hidden=!row.innerText.toLowerCase().includes(q)||(changed&&row.dataset.change!=='true');if(!row.hidden)n++}document.querySelector('#count').textContent=n+' / '+rows.length+' 题'}document.querySelector('#search').addEventListener('input',filter);document.querySelector('#changed').addEventListener('change',filter);filter();</script></html>'''
    font_url = data['manifest'].get('font_url')
    if font_url:
        assert (output / font_url).is_file(), font_url
        # A local font makes Chinese task labels readable on a minimal Linux
        # browser too; no CDN/network dependency in the report.
        page = page.replace('<style>', '<style>@font-face{font-family:ComparisonSans;src:url("' + esc(font_url) + '")}')
        page = page.replace('font-family:system-ui,sans-serif', 'font-family:ComparisonSans,system-ui,sans-serif')
    for key, value in [('MODEL', esc(data['manifest']['model'])), ('TOTALS', totals), ('CONDITIONS', conditions), ('NOTES', notes), ('HEAD', head), ('SCENES', scene_table), ('ROWS', ''.join(rows))]:
        page = page.replace(key, value)
    (output / 'index.html').write_text(page)


if __name__ == '__main__':
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument('--manifest', required=True, type=Path)
    parser.add_argument('--output', required=True, type=Path)
    args = parser.parse_args()
    export(args.manifest, args.output.resolve())
