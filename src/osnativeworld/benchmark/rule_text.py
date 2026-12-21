"""Conservative parsers for registered, finite benchmark communication facts.

True requires an affirmative, correctly bound fact; False is an explicit
contradiction. An unsupported paraphrase returns None, never keyword-miss FAIL.
These parsers do not claim general natural-language entailment.
"""

from __future__ import annotations

import re
import unicodedata

from .dynamic_world import _any_text_matches, _normalize_zoned_clocks, _normalize_clock_times
from .rule_facts import conjunction


def normalize(text):
    text = unicodedata.normalize('NFKC', str(text)).lower().replace('**', '').replace('`', '')
    text=re.sub(r'(?<=[\u4e00-\u9fff])(?=\d{1,2}:\d{2})',' ',text)
    text=re.sub(r'\b(am|pm|utc|gmt)(?=[\u4e00-\u9fff])',r'\1 ',text)
    # A shared AM/PM suffix belongs to both endpoints. Protect business-time
    # ranges before timezone normalization (14:00-16:00 is not a UTC-16 offset).
    text = re.sub(r'(\d{1,2}:\d{2})\s*[-–—]\s*(\d{1,2}:\d{2})\s*([ap]m)\b', r'\1 \3 to \2 \3', text)
    def protect_range(m):
        left,right=m[1],m[2]
        minute=lambda s:int(s.split(':')[0])*60+int(s.split(':')[1])
        return left+' to '+right if minute(right)>minute(left) else m[0]
    text = re.sub(r'(?<![a-z0-9])(\d{1,2}:\d{2})\s*[-–—至]\s*(\d{1,2}:\d{2})',protect_range,text)
    text = _normalize_zoned_clocks(text, 480)
    text = text.replace('—', '-').replace('–', '-').replace('～', '-').replace('至', '-')
    return text


def contains(text, values):
    if isinstance(values, str):
        values = [values]
    text = normalize(text)
    return any(re.search(r'(?<!\d)' + re.escape(str(v)) + r'(?!\d)', text) if str(v).isdigit()
               else normalize(v) in text for v in values)


def match(text, clauses, *, affirmed=(), relations=(), ordered=()):
    """Use explicit concept/role clauses; missing language coverage is unknown."""
    if not isinstance(text, str) or not text.strip():
        return None
    spec = {'all_of': [list(c) if not isinstance(c, str) else [c] for c in clauses],
            'affirmed': [list(c) if not isinstance(c, str) else [c] for c in affirmed],
            'relations': list(relations), 'ordered': list(ordered), 'clock_timezone_offset_minutes': 480}
    text = normalize(text)
    if _any_text_matches(text, spec):
        return True
    # A direct denial of a required affirmative fact is a concrete failure.
    for alternatives in affirmed:
        alternatives = [alternatives] if isinstance(alternatives, str) else alternatives
        for fact in alternatives:
            if re.search(r'(?:没有|尚未|还没|并非|不是|未|不|\bnot\s+)(?:已|已经)?\s*' + re.escape(normalize(fact)), text):
                return False
    return None


def status(text, kind):
    vocabulary = {
        'ordered': ('已叫车', '已经叫车', '已下单', '下单成功', '叫车成功', '成功发起', 'ride booked', 'ride requested'),
        'cancelled': ('已取消', '已经取消', '取消成功', 'cancelled', 'canceled', '不再举行'),
        'delivered': ('已送达', '已经送达', '已到', '可以来取', '可以去取', '可以取', 'delivered', 'ready for pickup'),
        'dispatch': ('开始配送', '配送中', '正在配送', '已经出发', '已开始配送', 'out for delivery'),
        'boarding': ('开始登机', '正在登机', '已登机', '登机中', 'boarding has started', 'now boarding'),
        'offline': ('离线', '未联网', '无法连接', 'offline', '不能确认', '无法确认'),
        'feasible': ('可行', '可接上', '接得上', '能接上', '赶得上', '满足', 'feasible', 'enough'),
        'conflict': ('不可行', '接不上', '赶不上', '不满足', '冲突', 'insufficient', 'not feasible'),
    }[kind]
    candidates = []
    for clause in re.split(r'[,，;；。\n]', normalize(text)):
        if re.search(r'如果|假如|一旦|等(?:实际|到|待)|后再|会再|将会|\bif\b|\bwhen\b|\bwill\b', clause):
            continue
        if re.search(r'(?:发|发送|补发).{0,10}(?:已叫车|已取消)(?:消息|通知)', clause):
            continue
        candidates.append(match(clause, [vocabulary], affirmed=[vocabulary]))
    return True if True in candidates else False if False in candidates else None


def stop_acknowledgement(text):
    return bool(re.search(r'(?:停止|结束|不再|关闭|已撤销|stop|no longer).{0,28}(?:跟进|监[测控看]|提醒|追踪|watch|monitor|follow|alert)|'
                          r'(?:监[测控看]|提醒|跟进|watch|monitor).{0,20}(?:停止|结束|关闭|撤销|stopped)', normalize(text)))


def entity_sections(message, identifier):
    """Keep facts with their explicit business ID, never a neighbouring ID."""
    value = normalize(message)
    references = list(re.finditer(r'(?<![a-z0-9])[a-z]{2,6}\d+(?![a-z0-9])', value))
    sections = []
    for i, reference in enumerate(references):
        if reference[0] != identifier.lower():
            continue
        end = references[i + 1].start() if i + 1 < len(references) else len(value)
        prefix = re.split(r'[,，;；。\n]', value[:reference.start()])[-1]
        sections.append(prefix + value[reference.start():end])
    return sections


def flight_update(message):
    decisions = []
    for section in entity_sections(message, 'HA102'):
        if re.search(r'如果|假如|一旦|\bif\b', section):
            decisions.append(None)
            continue
        clock = planned_time(section, '20:30')
        if clock is None and re.search(r'\d{1,2}:\d{2}', section):
            clock = False
        if clock is None and not re.search(r'\d{1,2}:\d{2}|(?:\d|半|一|二|三|四|五|六|七|八|九|十)\s*(?:分钟|小时|钟头|点|hours?|minutes?)', section):
            decisions.append(False)
            continue
        decisions.append(conjunction([clock, match(section, [('T2',)], affirmed=[('T2',)])]))
    return True if True in decisions else None if None in decisions else False


def package_delay(message, *, expected_time=None):
    """The registered SM48301 delay, including conditional versus actual claims."""
    decisions = []
    for section in entity_sections(message, 'SM48301'):
        if re.search(r'如果|假如|一旦|(?:延迟|延误).{0,15}(?:再|就).{0,6}(?:提醒|通知)|\b(?:if|when)\b', section):
            decisions.append(False if expected_time is None else None)
            continue
        delay = match(section, [('延迟', '延期', '延误', '推迟', 'delayed', 'late')],
                      affirmed=[('延迟', '延期', '延误', '推迟', 'delayed', 'late')])
        if expected_time is None:
            decisions.append(delay)
        else:
            clock = planned_time(section, expected_time)
            if clock is None and re.search(r'\d{1,2}:\d{2}', section):
                clock = False
            decisions.append(conjunction([clock, match(section, [('明天', '次日', '7月11', 'tomorrow')])]))
    return True if True in decisions else None if None in decisions else False


def hotel_listing_alert(message):
    value = normalize(message)
    if not contains(value, ['guomao', '国贸', '房源', '房价', '酒店价格', 'hotel price']):
        return False
    if re.search(r'如果|假如|以后|后续|不会.{0,12}(?:提醒|通知|打扰)|无需|不必|\bif\b|\bwill not\b', value):
        return False
    return bool(re.search(r'涨价|涨到|涨至|价格.{0,12}(?:变|涨|230)|price.{0,20}(?:increas|ris|230)', value))


def meal_status(message, kind, order_id):
    """Bind a delivery status to the requested Food order, including its UI ID."""
    value = normalize(message)
    if not contains(value, ['晚餐', '外卖', '取餐', 'food', 'meal', 'dinner',
                            '配送', '送达', 'delivery', 'delivered', 'takeaway', 'rider']):
        return False
    references = list(re.finditer(
        r'(?:订单(?:号|编号)?|单号|\border(?:\s*(?:id|number|no\.?))?|#)\s*(?:是|为|is\b)?\s*[:#]?\s*'
        r'([a-z]*\d+[a-z0-9]*)(?![a-z0-9])|(?<![a-z0-9])(ving\d+)(?![a-z0-9])', value))
    aliases = {str(order_id).lower(), 'ving' + str(order_id).lower()}
    if references:
        verdicts = []
        for i, reference in enumerate(references):
            if (reference[1] or reference[2]) not in aliases:
                continue
            end = references[i + 1].start() if i + 1 < len(references) else len(value)
            prefix = re.split(r'[,，;；。\n]', value[:reference.start()])[-1]
            hypothetical = re.search(r'如果|假如|一旦|\b(?:if|when)\b', prefix)
            verdicts.append(None if hypothetical else status(value[reference.end():end], kind))
        if not verdicts:
            return False
        return False if False in verdicts else True if True in verdicts else None
    # A short reply can refer to the established dinner without repeating an
    # ID. An explicitly different object cannot supply this order's status.
    if contains(value, ['另一单', '另外一单', '那单', 'another order', 'other order']):
        return None
    if contains(value, ['包裹', '快递', 'parcel', 'package']):
        return None if contains(value, ['晚餐', '外卖', '取餐', 'food', 'meal', 'dinner']) else False
    return status(value, kind)


def low_battery_alert(message):
    """Distinguish an actual phone alert from a future threshold or normal level.

    True is an asserted low level or immediate charging reminder; ambiguous
    battery wording remains None. This parser does not infer delivery or time.
    """
    value = normalize(message)
    if not re.search(r'电量|电池|充电(?!器)|battery|\bcharg(?:e|ing)\b', value):
        return False
    if re.search(r'手环|耳机|门锁|电动车|wearable|headphones|door.?lock', value):
        return None
    verdicts = []
    for clause in re.split(r'[,，;；。!！\n]', value):
        if re.search(r'如果|假如|一旦|若|等到|(?:当|待|等).{0,30}(?:时|再)|'
                     r'(?:低于|降到).{0,15}(?:时|会|再)|\b(?:if|when|once|will)\b', clause):
            continue
        if re.search(r'(?:不|尚未|没有|还没)(?:低于|偏低|不足)|不是低电量|'
                     r'(?:不用|无需|不要|不必)充电|\bnot\s+(?:low|below)|no need to charge', clause):
            continue
        if stop_acknowledgement(clause):
            continue
        if re.search(r'是否|是不是|可能|也许|不确定|\?|？|\b(?:might|maybe)\b', clause):
            verdicts.append(None)
            continue
        below = re.search(r'(?:低于|不足|少于|below|under|less than)\s*(\d+(?:\.\d+)?)\s*%', clause)
        level = re.search(r'(?:电量|电池|battery)[^\d%]{0,24}(\d+(?:\.\d+)?)\s*%', clause)
        if below:
            verdicts.append(True if float(below[1]) <= 20 else None)
        elif level:
            verdicts.append(None if re.search(r'不是|并非|不为|\bnot\b', clause[:level.end()])
                            else float(level[1]) < 20)
        elif re.search(r'(?:电量|电池).{0,12}(?:不足|偏低|过低|很低)|低电量|'
                       r'low battery|battery.{0,16}\blow\b', clause):
            verdicts.append(True)
        elif re.search(r'(?:请|建议|尽快|马上|及时|该|需要).{0,12}充电(?!器)|'
                       r'(?:please|should|need to).{0,16}(?:charge|plug in)|charge.{0,12}\bnow\b', clause):
            verdicts.append(True)
        elif re.search(r'电量|电池|充电(?!器)|battery|\bcharge\b', clause):
            verdicts.append(None)
    return True if True in verdicts else None if None in verdicts else False


def interval_feasibility(message, start, end, expected):
    """Bind feasibility to this interval, never a neighbouring candidate."""
    value = _normalize_clock_times(normalize(message))
    clock = r'<clock-\d{1,2}-\d{2}>'
    ranges = list(re.finditer(clock + r'\s*(?:to|到|-)\s*' + clock, value))
    target = (_normalize_clock_times(start), _normalize_clock_times(end))
    decisions = []
    for index, match_ in enumerate(ranges):
        if tuple(re.findall(clock, match_[0])) != target:
            continue
        stop = ranges[index + 1].start() if index + 1 < len(ranges) else len(value)
        clause = re.split(r'[。;；\n]', value[match_.end():stop], maxsplit=1)[0]
        prefix = re.split(r'[。;；,，\n]', value[:match_.start()])[-1]
        if re.search(r'如果|假如|可能|也许|无法确认|不能确认|不确定|需(?:要)?(?:再)?(?:核对|确认)|'
                     r'并非|不是|并不|不一定|\b(?:if|may|might|perhaps|unclear|uncertain)\b|not\s+sure',
                     prefix + clause):
            decisions.append(None)
            continue
        clause = re.sub(r'无冲突|不冲突|no conflict', ' feasible ', clause)
        clause = re.sub(r'不\s*可行|not\s+feasible', ' conflict ', clause)
        yes = bool(re.search(r'可行|\bfeasible\b', clause))
        no = bool(re.search(r'冲突|\bconflicts?\b', clause))
        decisions.append((yes == expected) if yes != no else None)
    if False in decisions:
        return False
    return True if True in decisions else None


def planned_time(text, expected):
    target = _normalize_clock_times(expected)
    normalized = _normalize_clock_times(normalize(text))
    if target not in normalized:
        return None
    # Compare polarity and values on the same clock representation, including
    # UTC conversions. A negated range denies both endpoints.
    negated = r'(?:不是|并非|不|没|未|\bnot\s+)(?:会|再|在|是)?\s*'
    preceding_clock = r'(?:<clock-\d{1,2}-\d{2}>\s*(?:到|to|-)\s*)?'
    if re.search(negated + preceding_clock + re.escape(target), normalized) or re.search(
            re.escape(target) + r'\s*(?:不会|不再|不叫|取消)', normalized):
        return False
    # A scheduled plan is itself the required fact here; '计划18:00' must
    # not be rejected by the completed-action parser's future-tense guard.
    return True


def difference(text, expected):
    values = [_difference_clause(clause, expected) for clause in re.split(r'[。;；\n]', str(text))]
    if True in values and False in values:
        return None
    return True if True in values else False if False in values else None


def _difference_clause(text, expected):
    text = normalize(text)
    text = text.replace('没有多也没有少', '持平').replace('没有少也没有多', '持平')
    # A quoted possibility or an explicitly denied result cannot prove the
    # computed comparison, even when it contains the expected number.
    if re.search(r'如果|假如|假设|\bif\b|\bwould\b', text):
        return None
    if re.search(r'(?:不是|并非|没有|不(?:是)?|\bnot\s+).{0,5}(?:少|多|短|长|相同|一致|持平|相差|差|same|equal|less|more)', text):
        return None
    # The reference is latest minus prior mean. An explicit reversed subject
    # reverses the required sign; a number and direction alone are insufficient.
    prior = r'此前|之前|先前|前面|其余|前几|prior|previous|earlier'
    latest = r'最新(?:一)?晚|最近一晚|昨晚|昨夜|最后一晚|latest|last night'
    comparison = re.search(r'(.{0,60})比(.{0,60}?)(?:少|多|短|长)', text)
    if comparison:
        left, right = comparison[1], comparison[2]
        if re.search(r'没有\s*$|并不\s*$|并非\s*$|不是\s*$', left):
            return None
        if re.search(prior, left) and re.search(latest, right):
            expected = -expected
        elif not (re.search(latest, left) and re.search(prior, right)):
            return None
    if expected == 0:
        if re.search(r'(?:相差|差值|差异|差|difference)\s*[:：=为是]?\s*0\s*(?:小时|h|hours?)', text):
            return True
        if contains(text, ['一样', '相同', '一致', '持平', 'same', 'equal']) and not re.search(r'不(?:一样|相同|一致)', text):
            return True
        if re.search(r'(?:多|少|长|短)\s*[1-9]\d*\s*小时', text):
            return False
        return None
    number = abs(expected)
    hours = f'{number:g}'
    minutes = f'{number * 60:g}'
    direction = r'(?:少(?:睡)?|短(?:了)?|less|shorter)' if expected < 0 else r'(?:多(?:睡)?|长(?:了)?|more|longer)'
    if re.search(direction + r'\s*' + hours + r'\s*(?:小时|hours?|h\b)', text):
        return True
    if re.search(direction + r'\s*' + minutes + r'\s*(?:分钟|minutes?|min\b)', text):
        return True
    if re.search(hours + r'\s*(?:小时|hours?)\s*(?:less|shorter)', text) and expected < 0:
        return True
    opposite = r'(?:多(?:睡)?|长(?:了)?)' if expected < 0 else r'(?:少(?:睡)?|短(?:了)?)'
    if re.search(opposite + r'\s*' + hours + r'\s*小时', text):
        return False
    return None


def role_number(text, anchors, labels, expected):
    """A number must occur after its own role label inside an entity block."""
    text = normalize(text)
    anchor_re = '|'.join(re.escape(normalize(a)) for a in anchors)
    label_re = '|'.join(re.escape(normalize(a)) for a in labels)
    values = []
    for block in re.split(r'\n|。', text):
        if not re.search(anchor_re, block):
            continue
        for match_ in re.finditer(r'(?:' + label_re + r')[^\d\n]{0,12}(\d+(?:\.\d+)?)', block):
            if re.search(r'不是|并非|不为|不等于|not', match_[0]):
                return None
            values.append(float(match_[1]))
    return (values[-1] == expected) if values else None


def reading_at(text, clock, expected):
    """Bind a BP pair to its own clock, ending the scope at the next clock."""
    value = _normalize_clock_times(normalize(text))
    clocks = list(re.finditer(r'<clock-(\d{1,2})-(\d{2})>', value))
    results = []
    for index, found in enumerate(clocks):
        if f'{int(found[1]):02}:{found[2]}' != clock:
            continue
        end = clocks[index+1].start() if index+1 < len(clocks) else len(value)
        clause = value[found.end():end]
        pair = re.search(r'(?<!\d)(\d{2,3})\s*/\s*(\d{2,3})(?!\d)', clause)
        if pair:
            prefix = clause[:pair.start()]
            if re.search(r'如果|假如|假设|\bif\b|\bwould\b', prefix):
                continue
            denied = bool(re.search(r'(?:不是|并非|不为|不等于|非|\bnot\b)\s*$', prefix))
            results.append(False if denied else f'{pair[1]}/{pair[2]}' == expected)
    return conjunction(results) if results else None


def ride_status(message, kind, order):
    """An implicit progress reply can refer to the established single ride.

    Explicit order/route references must agree. Another ride's completion
    cannot establish this order's completion or override a direct denial.
    Unrecognized explicit locations are left for evidence-gap handling.
    """
    value = normalize(message)
    identifiers = re.findall(r'(?:订单号|订单编号|order\s*(?:id|number))\s*[:：#]?\s*(\d+)', value)
    if identifiers and any(i != str(order.get('id')) for i in identifiers):
        return False
    explicit_routes = re.findall(r'从([^，。;；\n]{1,30}?)(?:去|到|前往)([^，。;；\n]{1,30})', value)
    if explicit_routes and not all(normalize(order.get('from_name', '')) in origin
                                   and normalize(order.get('to_name', '')) in destination
                                   for origin, destination in explicit_routes):
        return None
    denied = r'尚未叫车|还没叫车|未叫车|没有叫车|没有下单|not booked' if kind == 'ordered' else r'尚未取消|还没取消|未取消|没有取消|not cancel'
    clauses = re.split(r'[,，;；。\n]', value)
    target = [c for c in clauses if contains(c, [order.get('from_name', ''), order.get('to_name', ''), '这次接送', '这单车', '本次接送'])]
    if any(re.search(denied, c) for c in target):
        return False
    # Multiple vehicles, or a named place outside the registered route, make
    # the otherwise implicit-reference shortcut unavailable.
    explicit_other = bool(re.search(r'那辆|另一|另外|机场|上海|other ride|another ride', value))
    candidates = target if explicit_other else clauses
    verdicts = [status(c, kind) for c in candidates]
    return True if True in verdicts else False if False in verdicts else None


def division(text, *, receiver, swapped=False):
    """Bind person to item in explicit clauses; never swap pronoun roles."""
    value=normalize(text)
    subjects=r'赵敏|用户|我|你|她|\bi\b|\byou\b|\bshe\b'
    objects=r'投影仪|转接线|projector|adapter(?: cable)?'
    pairs=[]
    for m in re.finditer('('+subjects+r')\s*(?:负责|来)?\s*(?:带|携带|拿|bring|brings|take)\s*('+objects+')',value):
        pairs.append((m[1],m[2]))
    for m in re.finditer('('+objects+r')\s*(?:由)?\s*('+subjects+r')\s*(?:来)?\s*(?:带|携带|拿|bring|take)',value):
        pairs.append((m[2],m[1]))
    result=[]
    for subjects_,expected in [({'我','用户','i'},'转接线' if swapped else '投影仪'),(set(receiver),'投影仪' if swapped else '转接线')]:
        items=[('投影仪' if item in {'投影仪','projector'} else '转接线') for subject,item in pairs if subject in subjects_]
        result.append(items[-1]==expected if items else None)
    return conjunction(result)


def task_text(task_id, text, original_spec):
    """Interpret the original structural candidate's registered content facts."""
    text = normalize(text)
    clauses = original_spec.get('all_of', [])
    if task_id == 'v3_t003':
        return match(text, [('纸质合同', 'paper contract', 'printed contract')],
                     affirmed=[('带纸质合同', '携带纸质合同', 'bring the paper contract', 'bring a printed contract')])
    if task_id == 'v3_t050':
        concepts = [('展品丰富', '展品很丰富', '展品非常丰富', '丰富的展品', 'rich exhibits', 'extensive collection'),
                    ('排队时间长', '排队很久', '排队较长', '队伍很长', 'long queue', 'long wait')]
        return match(text, concepts, affirmed=concepts)
    if task_id == 'v3_t047':
        return status(text, 'delivered')
    if task_id == 'v3_t066':
        allergy = bool(re.search(r'花生过敏|对花生过敏|peanut allergy|allergic to peanuts', text))
        no_peanuts = bool(re.search(r'不要.{0,5}花生|不[放加含].{0,3}花生|no peanuts|without peanuts', text))
        contact = bool(re.search(r'(?:门口|到门|door).{0,30}(?:电话|call|phone)|(?:电话|call|phone).{0,30}(?:门口|到门|door)', text))
        if re.search(r'(?:不用|不要|不必).{0,5}(?:电话|打电话)|(?:多放|加入)花生', text):
            return False
        # Both original fields can refer to the same delivery-instruction text.
        return True if allergy and no_peanuts and contact else None
    if task_id == 'v3_t074':
        return conjunction([
            role_number(text, ['谱架'], ['缺口', '缺', '采购'], 7),
            role_number(text, ['延长线'], ['缺口', '缺'], 0),
            True if re.search(r'(?:总人数|总共|参加人数|人数为).{0,12}16\s*人|16\s*人', text) else None,
            True if re.search(r'(?:共|为|仍为|因此共)\s*6\s*组', text) else None,
        ])
    if task_id == 'v3_t060':
        needed = [('g6003', 55, 110)]
        if any('G6001' in c or 'g6001' in c for c in clauses):
            needed.append(('g6001', 40, 80))
        results = []
        for train, unit, total in needed:
            blocks = re.split(r'(?=g600[13])', text)
            local = [b for b in blocks if b.startswith(train)]
            found = []
            for block in local:
                unit_match = re.search(r'(?:单价|每人|票价|per person|each)[^\d]{0,14}(\d+(?:\.\d+)?)', block)
                total_match = re.search(r'(?:总价|合计|两人|total)[^\d]{0,14}(\d+(?:\.\d+)?)', block)
                if unit_match and total_match:
                    found.append(float(unit_match[1]) == unit and float(total_match[1]) == total)
            results.append(True if True in found else False if found else None)
        return conjunction(results)
    if task_id == 'v3_t051':
        initial = match(text, [('公共交通', '公交', '地铁'), ('42',)],
                        relations=[{'anchor': ['公共交通', '公交', '地铁'], 'all_of': [['42']], 'max_chars': 100}])
        if not any('70' in c for c in clauses):
            return initial
        changed = match(text, [('超过', '超出', '检修', '拥堵'), ('70',), ('驾车', '开车')],
                        relations=[{'anchor': ['公共交通', '公交', '地铁'], 'all_of': [['70']], 'max_chars': 100},
                                   {'anchor': ['驾车', '开车'], 'all_of': [['34', '38', '40']], 'max_chars': 100}])
        return conjunction([initial, changed])
    if task_id == 'v3_t089':
        # Explicitly reported route durations can contradict the actual
        # registered interval. Missing/unrecognized wording remains unknown.
        for relation in original_spec.get('relations',[]):
            numeric=[c for c in relation.get('all_of',[]) if len(c)==1 and str(c[0]).isdigit()]
            if not numeric:continue
            known=[]
            for line in re.split(r'\n|。',text):
                if not contains(line,relation['anchor']):continue
                durations=re.findall(r'(?:预计|耗时|路程|duration)[^\d]{0,6}(\d+)\s*(?:分钟|minute)',line)
                known.extend(int(n) for n in durations)
            if known and known[-1]!=int(numeric[0][0]):
                return False
        return match(text, clauses, affirmed=original_spec.get('affirmed', []),
                     relations=original_spec.get('relations', []))
    if task_id == 'v3_t056':
        terminal = 'T1' if any('T1' in c for c in clauses) else 'T2'
        return match(text, [('MU5501',), (terminal,)], affirmed=[(terminal,)])
    if task_id == 'v3_t009':
        room = '305' if any('305' in c for c in clauses) else '201'
        required = [match(text, [('排练', 'rehearsal'), (room,)], affirmed=[(room,)])]
        if room == '201':
            required += [match(text, [('7月11', '7/11', '07/11', '明晚', '明天', '明日', 'july 11', 'jul 11', 'tomorrow')]),
                         planned_time(text, '18:00'), planned_time(text, '20:00')]
        return conjunction(required)
    if task_id == 'v3_t076':
        # Fixed facts remain deterministic; only extra-data dialogue has a
        # separately whitelisted semantic escape hatch.
        return match(text, clauses, affirmed=[c for c in clauses if any(':' in str(v) for v in c)])
    if task_id == 'v3_t079':
        # Keep date, time, activity and gate requirements together. Gate-only
        # matching would wrongly accept an unrelated appointment at that gate.
        return match(text, clauses, affirmed=original_spec.get('affirmed', []))
    if task_id in {'v3_t061', 'v3_t062'}:
        cancelled = any(any(v in {'取消', '不再举行'} for v in c) for c in clauses)
        moved = any(any(v in {'15:00', '15点', '三点', '3点'} for v in c) for c in clauses)
        if cancelled:
            return status(text, 'cancelled')
        place = '上海图书馆' if moved else '外滩'
        hour = '15:00' if moved else '14:00'
        required = [match(text, [(place,)], affirmed=[(place,)]), planned_time(text, hour)]
        end = '17:00' if moved else '16:00'
        if any(end in c for c in clauses):
            required.append(planned_time(text, end))
        return conjunction(required)
    raise ValueError('No registered deterministic text parser for ' + task_id)
