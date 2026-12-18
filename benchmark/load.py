#!/usr/bin/env python3
"""Inspect/export the canonical benchmark bundles without a device or model."""
import argparse
import json
from pathlib import Path
import sys

ROOT = Path(__file__).resolve().parents[1]
sys.path.insert(0, str(ROOT / 'src'))
from osnativeworld.benchmark.bundle import SUITE, load_json


def load_suite():
    return load_json(SUITE)


def load_scene(name):
    suite = load_suite()
    entries = [e for e in suite['scenarios'] if name in
               {e['id'], e['id'].removesuffix('_benchmark_v4'), e['registration_id']}]
    if len(entries) != 1:
        raise ValueError('Unknown or ambiguous scene: ' + name)
    return load_json(ROOT / entries[0]['path'])


def refresh_docs():
    """Render browsing pages from the same definitions consumed by the runner."""
    suite = load_suite()
    domains = load_json(ROOT / suite['taxonomy_path'])['domains']
    index = ['# Benchmark', '',
        f'任务集 **{suite["version"]}：{suite["scenario_count"]} 个场景、{suite["task_count"]} 道题**。场景目录保存任务、初态、事件和评分定义；运行器读取并组合这些配置。', '',
        '论文实验结果见[主 README](../README.md#main-results)，运行与评分记录见[结果指南](../docs/guide/benchmark.md)。', '',
        '```text', 'benchmark/', '  suite.json                     整套任务清单与版本',
        '  load.py                        查看/导出可执行配置', '  scenarios/<场景名>/',
        '    README.md                    场景说明、任务与时间线',
        '    scenario.json                加载入口、任务成员与时间线顺序',
        '    initial_state.json           RESET 后的场景初始状态',
        '    user.json                    模拟用户资料与回答配置',
        '    world_events.json            实际动态注入、依赖与读回条件',
        '    tasks/T025/', '      README.md                  任务、标签、评分与关联变化',
        '      task.json                  标签、任务窗口与文件引用',
        '      events.json                用户委托/修改及共享事件引用',
        '      scoring.json               评分条件、业务检查与证据字段',
        '  assets/                        场景共享图片/PDF',
        '  taxonomies/                    标签定义', '```', '',
        '## 加载和运行', '', '从仓库根目录执行：', '', '```bash',
        'python benchmark/load.py --list',
        'python benchmark/load.py --scene book_club_meetup --output /tmp/book-club-expanded.json',
        'bash osnative phone init --scene book_club_meetup --serial emulator-5554 --dry-run',
        '.venv/bin/python run_task.py --task T025 --dry-run',
        '.venv/bin/python run_benchmark.py --scene book_club_meetup --dry-run',
        '.venv/bin/python run_benchmark.py --dry-run', '```', '',
        '`load.py` 和 `--dry-run` 不访问设备或模型。去掉运行命令中的 `--dry-run` 会 RESET 所选场景并调用模型；完整评分还可能调用独立裁判。正式运行自动初始化，不需要先手工执行 `phone init`。', '',
        '运行配置放在 [experiments/](../experiments/README.md)，安装见 [setup-osnative.md](../setup-osnative.md)。', '',
        '## 定义与扩展', '',
        '- 修改任务标签或窗口：编辑任务的 `task.json`。',
        '- 修改用户委托：编辑任务的 `events.json`。',
        '- 修改世界变化：编辑场景的 `world_events.json`；跨任务事件只定义一次。任务中的 `dynamic_events/context_events` 引用其节点 ID，其他关联由事件的 `task_edges` 表达。',
        '- 修改评分：编辑任务的 `scoring.json`。`execution` 包含里程碑、禁止条件和数据使用规则；`registration` 包含补充业务检查、语义审阅与测量声明。复用的程序规则通过 `lineage.rule_alias` 指向共享评分实现。',
        '- 添加/删除节点：同步修改 `scenario.json` 的 `timeline`。它明确给出跨任务的总执行顺序；缺失或重复节点会报配置错误。',
        '- 修改初始化：编辑 `initial_state.json` 和 `user.json`。共享产品基线仍由环境层提供。',
        '- 文档页由配置生成；编辑后运行 `python benchmark/load.py --refresh-docs`。README 不参与执行。', '',
        '单任务运行使用所属场景的初态、全部 World 变化和任务定义，仅投递所选任务的用户消息。跨任务业务前提由相应任务产生。正式场景成绩需要运行完整场景。', '',
        '[src/osnativeworld/benchmark/](../src/osnativeworld/benchmark/) 实现运行、采证与评分，[src/osnativeworld/world/](../src/osnativeworld/world/) 实现环境控制。任务配置保存在本目录。模拟用户资料和评分材料由 evaluator 使用，与 Agent 输入分开。', '',
        '## 场景目录', '', '| 场景 | 领域 | 任务 | World 变化 |', '|---|---|---:|---:|']
    for entry in suite['scenarios']:
        name = entry['id'].removesuffix('_benchmark_v4')
        base = ROOT / Path(entry['path']).parent
        scene = load_json(ROOT / entry['path'])
        nodes = {n['id']: n for n in scene['timeline']}
        world = [n for n in scene['timeline'] if n['kind'] == 'world_event']
        domain = domains[entry['scenario_domain']]['label']
        index.append(f'| [{name}](scenarios/{name}/README.md) | {domain} | {len(scene["tasks"])} | {len(world)} |')
        lines = [f'# {name}', '', f'领域：**{domain}**；{len(scene["tasks"])} 道任务，{len(world)} 个 World 变化节点。', '',
                 '本场景中的委托、修订和 World 变化共享一部手机及一条时间线。具体目标如下表；完整注入参数和评分规则可从任务页继续查看。', '',
                 '## 初始化与执行', '',
                 f'起始时间：`{scene["initial_scene"]["start_at"]}`；产品基线：`{scene["initial_scene"]["baseline"]}`。', '',
                 '[scenario.json](scenario.json) 是实际加载入口，引用 [initial_state.json](initial_state.json)、[user.json](user.json)、[world_events.json](world_events.json) 及各任务文件。RESET 先应用共享产品基线，再按初态与用户资料配置手机，读回实际状态后按时间线发送用户消息/注入事件。', '',
                 '在仓库根目录执行：', '', '```bash', f'.venv/bin/python run_benchmark.py --scene {name} --dry-run', f'.venv/bin/python run_benchmark.py --scene {name}', '```', '',
                 '第二条会初始化手机并调用模型。模型、设备和评分选项见 [实验配置](../../../experiments/README.md)。', '',
                 '## 任务与标签', '', '| 任务 | 目标 | 任务领域 | 挑战 | 业务标签 | App |', '|---|---|---|---|---|---|']
        for card, task in zip(entry['tasks'], scene['tasks']):
            short = card['task_id'].removeprefix('v4_').upper()
            labels = ', '.join(card['business_tags'])
            lines.append(f'| [{short}](tasks/{short}/README.md) | {card["title"]} | {domains[card["task_domain"]]["label"]} | `{card["challenge_family"]}` | {labels} | {", ".join(card["apps"])} |')
            tasklines = [f'# {short}：{card["title"]}', '', f'[返回场景](../../README.md) · [任务配置](task.json) · [事件关系](events.json) · [评分条件](scoring.json)', '',
                         '## 标签', '', f'- 领域：{domains[card["task_domain"]]["label"]}（`{card["task_domain"]}`）',
                         f'- 挑战：`{card["challenge_family"]}`；业务：{labels}',
                         f'- App：{", ".join(card["apps"])}',
                         f'- 生命周期：`{task["lifecycle_form"]}`；动态深度：`{task["expected_dynamicity_depth"]}`']
            lineage = card.get('lineage', {})
            if lineage.get('retired_definition'):
                archive = Path('../../../../') / Path(lineage['retired_definition']).relative_to('benchmark')
                tasklines += ['', f'自任务集 **{lineage["introduced_in"]}** 起，本题替换原任务；[旧定义归档]({archive.as_posix()})仅用于解释历史结果。新旧题占用同一任务槽位，成绩不可按同一道题直接比较。']
            if card.get('composition_tags'): tasklines.append('- 组合挑战：' + ', '.join(card['composition_tags']))
            tasklines += ['', '## 用户委托与修改', '']
            for request in card['public_requests']:
                node = nodes[request['node_id']]
                tasklines += [f'**{node["at"]} · `{node["id"]}`**', '', request['message'], '']
            tasklines += ['## 动态变化', '',
                          '环境变化定义在场景的 [world_events.json](../../world_events.json)。下表列出与此任务的关联。单任务运行也保留整个场景的 World 变化。', '',
                          '| 时间 | 节点 | 关系 | 注入模板 |', '|---|---|---|---|']
            relations = {}
            for key in ('dynamic_events', 'context_events'):
                for event in card.get(key, []): relations.setdefault(event['node_id'], []).append(key)
            for event in world:
                for edge in event.get('task_edges', []):
                    if edge['task_id'] == card['task_id']: relations.setdefault(event['id'], []).append(edge['relation'])
                if event['id'] in relations:
                    tasklines.append(f'| {event["at"]} | `{event["id"]}` | {", ".join(dict.fromkeys(relations[event["id"]]))} | {", ".join(i["template"] for i in event["inject"])} |')
            if not relations: tasklines += ['', '没有显式归属此任务的 World 事件；此任务使用场景的共享环境。']
            tasklines += ['', '## 评分', '',
                          f'建立窗口：`{task["establishment_node"]}`；结束窗口：`{task["closes_at"]}`。', '',
                          '正式评分为 0/1；下面列出声明的里程碑与禁止条件。实际判断同时使用 `scoring.json` 中的业务检查、证据字段、数据使用约束以及适用的语义审阅，不能只凭模型声称完成。缺失必要证据会报错。', '',
                          '| 类型 | 条件 ID | 检查阶段 |', '|---|---|---|']
            for key,label in [('milestones','里程碑'),('minefields','禁止条件')]:
                for rule in task.get(key,[]):
                    stages = rule.get('stages', [rule.get('stage', '')])
                    tasklines.append(f'| {label} | `{rule["id"]}` | {", ".join(stages)} |')
            alias = card.get('lineage', {}).get('rule_alias')
            tasklines += ['', f'程序评分规则别名：`{alias}`。实现见 [共享业务规则](../../../../../src/osnativeworld/benchmark/rule_outcomes.py) 和 [评分组合](../../../../../src/osnativeworld/benchmark/v4_rule_outcomes.py)；任务专属的 predicates、business_checks 和 result_contract 均在本目录的 `scoring.json`。', '',
                          '## 单任务运行', '', '从仓库根目录执行：', '', '```bash',
                          f'.venv/bin/python run_task.py --task {short} --dry-run',
                          f'.venv/bin/python run_task.py --task {short}', '```', '',
                          '实际执行会初始化所属场景，投递本任务委托并保留全部 World 事件。依赖其他任务产生的业务状态时，需运行完整场景。单任务输出执行记录；正式成绩按完整场景评分。']
            (base / 'tasks' / short / 'README.md').write_text('\n'.join(tasklines) + '\n')
        lines += ['', '## 共享时间线', '', '| 时间 | 节点 | 类型 / 任务 | 注入模板 |', '|---|---|---|---|']
        for node in scene['timeline']:
            lines.append(f'| {node["at"]} | `{node["id"]}` | {node.get("task_id", node["kind"])} | {", ".join(i["template"] for i in node.get("inject", []))} |')
        lines += ['', '共享事件仅注入一次；其 `task_edges` 描述对各任务的关系。任务委托与修订位于各任务的 `events.json`，总顺序由 `scenario.json` 给出。']
        (base / 'README.md').write_text('\n'.join(lines) + '\n')
    (ROOT / 'benchmark/README.md').write_text('\n'.join(index) + '\n')


def main():
    parser = argparse.ArgumentParser(description=__doc__)
    group = parser.add_mutually_exclusive_group(required=True)
    group.add_argument('--list', action='store_true')
    group.add_argument('--scene')
    group.add_argument('--refresh-docs', action='store_true')
    parser.add_argument('--output', type=Path)
    args = parser.parse_args()
    if args.refresh_docs:
        refresh_docs()
        print('Updated benchmark, scene and task READMEs from their definitions.')
        return
    data = load_scene(args.scene) if args.scene else [
        {'scene': e['id'].removesuffix('_benchmark_v4'), 'path': e['path'],
         'domain': e['scenario_domain'], 'tasks': len(e['tasks'])} for e in load_suite()['scenarios']]
    content = json.dumps(data, ensure_ascii=False, indent=2) + '\n'
    if args.output:
        with args.output.open('x') as stream:
            stream.write(content)
    else:
        print(content, end='')


if __name__ == '__main__':
    main()
