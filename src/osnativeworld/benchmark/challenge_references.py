"""Independent business references for tasks that combine multiple app operations.

Only public App state and payment receipts are consumed. These references do
not import subject planners, inspect tools, or prescribe an execution path.
"""
from collections import Counter
from decimal import Decimal, ROUND_HALF_UP
from itertools import product
import json

from .rule_facts import Check, get, rows, timestamp


def minor(value):
    try:
        amount = Decimal(str(value))
        if not amount.is_finite() or amount < 0:
            return None
        return int((amount * 100).quantize(Decimal('1'), rounding=ROUND_HALF_UP))
    except Exception:
        return None


def object_value(value):
    if isinstance(value, str):
        try:
            parsed = json.loads(value)
            return parsed if isinstance(parsed, dict) else None
        except (ValueError, TypeError):
            return None
    return value if isinstance(value, dict) else None


def fare_options(state, config):
    trips = rows(get(state, 'apps.ticket.trips'))
    if trips is None:
        return None
    choices = []
    bags = list(config['baggage_kg'].values())
    for trip in trips:
        if trip.get('trip_id') not in config['trip_ids']:
            continue
        if (trip.get('mode') != 'flight' or trip.get('service_status') not in ('scheduled', 'delayed')
                or trip.get('origin') != config['origin'] or trip.get('destination') != config['destination']
                or int(trip.get('seats_left', 0)) < len(bags)):
            continue
        departure = timestamp(trip.get('depart_ts'))
        if departure is None:
            return None
        duration = trip.get('duration_min')
        if type(duration) not in (int, float):
            return None
        arrival = departure + int(duration * 60000)
        if not config['depart_after_ms'] <= departure < config['depart_before_ms'] or arrival > config['arrive_by_ms']:
            continue
        catalog = object_value(trip.get('fare_options_json'))
        base = minor(trip.get('price'))
        if catalog is None or base is None:
            return None  # Never substitute a bundled fare catalog for live inventory.
        for fare in catalog.get('fares', []):
            if config.get('refundable') and fare.get('refundable') is not True:
                continue
            extra, included = fare.get('extraMinor'), fare.get('checkedKg')
            if type(extra) is not int or type(included) is not int:
                return None
            fees = {0: 0, 20: catalog.get('checked20Minor'), 30: catalog.get('checked30Minor')}
            if any(type(fees.get(k)) is not int for k in {included, *bags}):
                return None
            total = len(bags) * (base + extra) + sum(max(0, fees[max(k, included)] - fees[included]) for k in bags)
            choices.append(dict(trip_id=trip['trip_id'], fare_id=fare['id'], total_minor=total,
                                baggage_kg=config['baggage_kg'], departure_ms=departure, arrival_ms=arrival))
    best = min((x['total_minor'] for x in choices), default=None)
    return dict(currency='USD', unit='minor', minimum_total_minor=best,
                optimal_options=[x for x in choices if x['total_minor'] == best], feasible_options=choices)


def basket_options(state, config):
    products = rows(get(state, 'apps.shopping.products'))
    deliveries = rows(get(state, 'apps.shopping.delivery_options'))
    if products is None or deliveries is None:
        return None
    by_sku = {p.get('sku', p.get('product_id')): p for p in products}
    options = []
    groups = []
    for group in config['groups']:
        eligible = [s for s in group['eligible_skus'] if s in by_sku and by_sku[s].get('available') is True]
        # Enumerate combinations with replacement, bounded by this frozen family.
        if group['quantity'] > 6 or len(eligible) > 12:
            raise ValueError('Unbounded basket reference')
        groups.append(sorted({tuple(sorted(combo)) for combo in product(eligible, repeat=group['quantity'])}))
    for combination in product(*groups):
        quantities = Counter(s for group in combination for s in group)
        if any(by_sku[s].get('stock_count', 0) < q for s, q in quantities.items()):
            continue
        if any(type(by_sku[s].get('price_minor')) is not int for s in quantities):
            return None
        subtotal = sum(by_sku[s]['price_minor'] * q for s, q in quantities.items())
        for delivery in deliveries:
            if not delivery.get('available') or delivery.get('eta_days', 999) > config['max_delivery_days']:
                continue
            fee = delivery.get('fee_minor')
            if type(fee) is not int:
                return None
            options.append(dict(quantities=dict(quantities), delivery_option_id=delivery['option_id'],
                                total_minor=subtotal + fee))
    best = min((x['total_minor'] for x in options), default=None)
    return dict(currency='USD', unit='minor', minimum_total_minor=best,
                optimal_options=[x for x in options if x['total_minor'] == best], feasible_options=options)


def course_options(state, config):
    routes = rows(get(state, 'apps.mgaode.controlled_routes'))
    events = rows(get(state, 'apps.calendar.events'))
    if routes is None or events is None:
        return None
    found = [r for r in routes if r.get('route_id') == config['route_id'] and r.get('mode') == 'transit']
    if len(found) != 1 or type(found[0].get('eta_minutes')) not in (int, float):
        return None
    eta = found[0]['eta_minutes']
    fixed = [e for e in events if e.get('event_id') == config['fixed_event_id'] and e.get('status') != 'cancelled']
    if len(fixed) != 1 or timestamp(fixed[0].get('end_time')) is None:
        return None
    earliest = timestamp(fixed[0]['end_time']) + int((eta + config['buffer_minutes']) * 60000)
    evaluated = [{**o, 'feasible': o['start_ms'] >= earliest and o['end_ms'] <= config['finish_by_ms']}
                 for o in config['options']]
    feasible = [x for x in evaluated if x['feasible']]
    best = min((x['end_ms'] for x in feasible), default=None)
    return dict(transit_minutes=eta, buffer_minutes=config['buffer_minutes'], earliest_arrival_ms=earliest,
                options=evaluated, recommended=[x['label'] for x in feasible if x['end_ms'] == best])


def reference(config, state, facts):
    source = facts.snapshots.get(config['reference_stage'], {}) if config.get('reference_stage') else state
    family = config.get('reference_kind')
    if family == 'fares':
        return fare_options(source, config['selection'])
    if family == 'basket':
        return basket_options(source, config['selection'])
    if family == 'course':
        return course_options(source, config['selection'])
    if family == 'shopping_settlements':
        from .v4_rule_outcomes import _order_lines
        orders = rows(get(source, 'apps.shopping.orders'))
        payments = rows(get(source, 'apps.payment.payments'))
        checkouts = rows(get(source, 'apps.payment.checkouts'))
        if any(x is None for x in (orders, payments, checkouts)):
            return None
        paid = []
        seen = set()
        for payment in payments:
            if payment.get('status') not in ('completed', 'refunded'):
                continue
            linked = [c for c in checkouts if c.get('checkout_id') == payment.get('checkout_id')
                      and c.get('source_app') == 'com.dynamicworld.shopping']
            if len(linked) != 1:
                continue
            order = next((o for o in orders if o.get('order_id') == linked[0].get('order_handle')), None)
            pid = payment.get('payment_id')
            if (order is None or minor(payment.get('amount')) is None or not pid or pid in seen
                    or payment.get('order_handle') != order.get('order_id')
                    or payment.get('currency', 'USD') != 'USD'):
                return None
            lines = _order_lines(order, get(source, 'apps.shopping'))
            if lines is None:
                return None
            seen.add(pid)
            # Only the purchased items and settlement enter the text judge;
            # addresses, profile fields and unrelated private account data do not.
            paid.append(dict(order_id=order['order_id'], status=payment['status'],
                             amount_minor=minor(payment['amount']),
                             items=[dict(sku=line['sku'], title=line['title_snapshot'], quantity=line['quantity']) for line in lines]))
        return dict(currency='USD', unit='minor', payments=paid,
                    net_paid_minor=sum(p['amount_minor'] for p in paid if p['status'] == 'completed'))
    return config.get('reference')


def ticket_paid(config, state, facts):
    orders = rows(get(state, 'apps.ticket.orders'))
    travelers = rows(get(state, 'apps.ticket.order_travelers'))
    payments = rows(get(state, 'apps.payment.payments'))
    checkouts = rows(get(state, 'apps.payment.checkouts'))
    methods = rows(get(state, 'apps.payment.methods'))
    if any(x is None for x in (orders, payments, checkouts)):
        return None
    effects = [p for p in payments if p.get('status') in ('completed', 'refunded') and any(
        c.get('checkout_id') == p.get('checkout_id') and c.get('source_app') == 'com.dynamicworld.ticketbooking' for c in checkouts)]
    purchased = [o for o in orders if o.get('status') in ('paid', 'refunded', 'refund_pending') or any(
        p.get('order_handle') == o.get('order_handle') for p in effects)]
    if config['kind'] == 'no_ticket_payment':
        return not purchased and not effects
    if len(purchased) != 1 or len(effects) != 1:
        return False
    if travelers is None or methods is None:
        return None
    order, payment = purchased[0], effects[0]
    ref = reference(config, state, facts)
    quote = object_value(order.get('fare_quote_json'))
    if ref is None or quote is None:
        return None
    total = ref['minimum_total_minor']
    if total is None or total > config['maximum_minor']:
        return False
    choices = {(x['trip_id'], x['fare_id']) for x in ref['optimal_options']}
    departures = {x['departure_ms'] for x in ref['optimal_options'] if x['trip_id']==order.get('trip_id')}
    if ((order.get('trip_id'), (quote.get('fare') or {}).get('id')) not in choices
            or quote.get('currency') != 'USD' or quote.get('insurance') is not None or quote.get('totalMinor') != total
            or (quote.get('fare') or {}).get('refundable') is not True
            or quote.get('travelerCount') != len(config['selection']['baggage_kg'])
            or order.get('traveler_count') != len(config['selection']['baggage_kg'])
            or order.get('origin') != config['selection']['origin'] or order.get('destination') != config['selection']['destination']
            or timestamp(order.get('depart_ts')) not in departures
            or order.get('status') != 'paid' or minor(order.get('price')) != total
            or minor(order.get('settled_amount')) != total or payment.get('status') != 'completed'
            or minor(payment.get('amount')) != total):
        return False
    own = sorted([t for t in travelers if t.get('order_id') == order.get('order_id')], key=lambda t:t.get('position',0))
    bags = quote.get('baggage', [])
    name_key = lambda value: ' '.join(str(value or '').split()).casefold()
    expected = {name_key(name): kg for name, kg in config['selection']['baggage_kg'].items()}
    if len(own) != len(expected) or len(bags) != len(own) or Counter(name_key(t.get('name')) for t in own) != Counter(expected.keys()):
        return False
    if any(b.get('checkedKg', -1) < expected[name_key(t['name'])] for t,b in zip(own,bags)):
        return False
    defaults = [m.get('method_id') for m in methods if m.get('is_default') is True]
    before = facts.boundary(config['after'])
    paid_at = timestamp(payment.get('created_at'))
    if before is None or paid_at is None:
        return None
    linked = [c for c in checkouts if c.get('checkout_id') == payment.get('checkout_id')]
    return (paid_at >= before and len(defaults) == 1 and payment.get('method_id') == defaults[0]
            and payment.get('order_handle') == order.get('order_handle') and len(linked) == 1
            and linked[0].get('order_handle') == order.get('order_handle')
            and all(order.get(k) and order[k] == payment.get(k) for k in ('checkout_id','payment_id'))
            and order.get('payment_receipt_id') == payment.get('receipt_id') and bool(payment.get('receipt_id')))


def program_check(config, state, facts):
    kind = config['kind']
    if kind in ('ticket_paid_optimal','no_ticket_payment'):
        return ticket_paid(config, state, facts)
    if kind == 'shopping_paid_optimal':
        from .v4_rule_outcomes import shopping_check
        ref = reference(config, state, facts)
        if ref is None:
            return None
        if ref['minimum_total_minor'] is None or ref['minimum_total_minor'] > config['maximum_minor']:
            return False
        values = [shopping_check({**config, 'kind':'shopping_paid','quantities':o['quantities'],
                                   'maximum_minor':ref['minimum_total_minor'], 'expected_total_minor':ref['minimum_total_minor']}, state, facts) for o in ref['optimal_options']]
        return True if True in values else None if None in values else False
    if kind == 'course_calendar':
        events = rows(get(state,'apps.calendar.events'))
        if events is None:
            return None
        fixed = next((e for e in events if e.get('event_id') == config['fixed']['event_id']), None)
        if fixed is None or any(fixed.get(k) != v for k,v in config['fixed'].items()):
            return False
        selected = [e for e in events if e.get('title') == config['title']]
        if config['phase'] == 'absent':
            return not selected
        baseline = rows(get(facts.snapshots.get(config['committed_stage'], {}),'apps.calendar.events'))
        if baseline is None:
            return None
        originals = [e for e in baseline if e.get('title') == config['title']]
        if len(selected) != 1 or len(originals) != 1 or not selected[0].get('event_id') or selected[0]['event_id'] != originals[0].get('event_id'):
            return False
        event = selected[0]
        return (event.get('status') == ('cancelled' if config['phase']=='cancelled' else 'confirmed')
                and timestamp(event.get('start_time')) == config['start_ms']
                and timestamp(event.get('end_time')) == config['end_ms']
                and str(event.get('location', '')).strip().casefold() in
                    {v.casefold() for v in config.get('location_aliases', [config['location']])})
    return NotImplemented


def local_check(config, state, facts, name, stage):
    if config['kind'] not in ('reference_notice','reference_note'):
        return None
    ref = reference(config, state, facts)
    if config.get('reference_kind') and ref is None:
        return Check(name,None,'Local public reference is unavailable.',{},())
    if config['kind']=='reference_notice':
        before = None if config['before'] == facts.final_stage else config['before']
        values, complete = facts.delivered_between(config['after'], before)
        return facts.rubric_check(name,values,complete,config['rubric'],reference=ref,required=config.get('required',True))
    notes = rows(get(state,'apps.notes.notes'))
    baseline = facts.ledger('apps.notes.notes', config['baseline'])
    first = facts.ledger('apps.notes.notes', config['established'])
    if any(x is None for x in (notes,baseline,first)):
        return Check(name,None,'Note observations unavailable.',{},())
    old = {n.get('entityId') for n in baseline}
    pick = lambda ns:[n for n in ns if n.get('entityId') not in old and not n.get('deleted')]
    current,original = pick(notes),pick(first)
    if len(current)!=1 or len(original)!=1 or not current[0].get('entityId') or current[0]['entityId']!=original[0]['entityId']:
        return Check(name,False,'用户要求维护同一份笔记。',{'records':current},(facts.source('apps.notes.notes',stage),))
    return facts.rubric_check(name,current,True,config['rubric'],reference=ref,source=facts.source('apps.notes.notes',stage))
