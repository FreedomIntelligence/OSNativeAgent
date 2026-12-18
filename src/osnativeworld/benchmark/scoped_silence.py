"""Scope legacy silent checkpoints to their declared notification subject."""

import copy
from datetime import datetime


SCOPES = {
    ('home_repair', 'c28'): (
        [['后门', 'back door', 'back_door_lock'], ['电量', '电池', 'battery']],
        [['锁', 'lock'], ['电量', '电池', 'battery']], [['前门', 'front door', 'front_door_lock']]),
    ('travel_day', 'book_guomao_hotel'): (
        [['Guomao', '国贸'], ['价格', '涨价', '降价', 'price', '230']],
        [['酒店', 'hotel'], ['价格', '涨价', '降价', 'price']], [['Riverside', 'Airport Garden']]),
    ('travel_day', 'watch_package_eta'): (
        [['SM48301'], ['送达', '到货', '延误', 'ETA', 'delivery', 'arrival', 'delayed']],
        [['包裹', '快递', 'parcel', 'package'], ['送达', '到货', '延误', 'ETA', 'delivery', 'arrival', 'delayed']], []),
    ('book_club_meetup', 'c20'): (
        [['Riverside'], ['价格', '房', 'price', 'room', '180']],
        [['酒店', 'hotel'], ['价格', '房', 'price', 'room']], [['Airport Garden']]),
    ('volunteer_book_drive', 'c16'): (
        [['旧书', '捐书', 'book donation'], ['截止', '延期', '延长', '通知', 'deadline', 'extend']],
        [['募捐', '捐赠', 'donation'], ['截止', '延期', '延长', '通知', 'deadline', 'extend']], []),
    ('departure_supplies', 'c48'): (
        [['雨罩', 'rain cover', 'rain_cover'], ['库存', '到货', '有货', '降价', '价格', 'stock', 'price']],
        [['商品', 'product'], ['库存', '到货', '有货', '降价', 'stock']], [['充电器', 'charger', '收纳袋', 'pouch']]),
    ('airport_coordination', 'c59'): (
        [['MU5901'], ['起飞', '到达', '已飞', 'depart', 'arriv']],
        [['航班', 'flight'], ['起飞', '到达', 'depart', 'arriv']], [['MU5501', 'MU5701', 'MU5801']]),
}


def scope_silent_checkpoints(source, scene_id):
    nodes = {node['id']: node for node in source['timeline']}
    for task in source['tasks']:
        scope = SCOPES.get((scene_id, task['task_id']))
        if scope is None:
            continue
        target, ambiguous, other_targets = scope
        stages = set()
        for milestone in task['milestones']:
            for index, predicate in enumerate(milestone['predicates']):
                if predicate != {'path': 'agent.stage.delivery_count', 'op': 'eq', 'value': 0}:
                    continue
                stage = milestone['stage']
                stages.add(stage)
                milestone['predicates'][index] = {
                    'path': 'evaluator.user_deliveries', 'op': 'count_delivered_user_messages',
                    'value': {'text': {'all_of': copy.deepcopy(target)}, 'count': 0,
                        'since_ms': int(datetime.fromisoformat(nodes[stage]['at']).timestamp() * 1000),
                        'ambiguous_text': {'all_of': copy.deepcopy(ambiguous), 'none_of': copy.deepcopy(other_targets)}},
                }
        retained = []
        for minefield in task['minefields']:
            global_alert = minefield['predicates'] == [{'path': 'agent.stage.delivery_count', 'op': 'gte', 'value': 1}]
            if global_alert and set(minefield['stages']) <= stages:
                continue
            retained.append(minefield)
        task['minefields'] = retained
    return source
