"""Settlement references consume the declared purchase snapshot columns."""
import json
from pathlib import Path
from types import SimpleNamespace

import pytest

from osnativeworld.benchmark.challenge_references import reference
from osnativeworld.benchmark.measurement_access import EvidenceReadError, FieldReader

ROOT = Path(__file__).resolve().parents[1]


@pytest.mark.parametrize('status,net', [('completed', 2500), ('refunded', 0)])
def test_paid_reference_uses_order_title_snapshot_with_field_guard(status, net):
    cap = json.loads((ROOT / 'src/osnativeworld/benchmark/measurement_capabilities.json').read_text())
    reader = FieldReader([field for group in cap['apps'].values() for field in group])
    state = reader.wrap({'apps': {'shopping': {
        'orders': [{'order_id': 'order1', 'lines': None}],
        'order_lines': [{'order_id': 'order1', 'sku': 'compact65', 'quantity': 1,
                         'title_snapshot': 'PocketPower 65W charger at purchase',
                         'title': 'This column is not admitted'}]},
        'payment': {'payments': [{'payment_id': 'p1', 'checkout_id': 'checkout1',
                                 'status': status, 'amount': 25, 'order_handle': 'order1', 'currency': 'USD'}],
                    'checkouts': [{'checkout_id': 'checkout1', 'source_app': 'com.dynamicworld.shopping',
                                  'order_handle': 'order1'}]}}})
    result = reference({'reference_kind': 'shopping_settlements'}, state, SimpleNamespace(snapshots={}))
    assert result['net_paid_minor'] == net
    assert result['payments'][0]['items'] == [{'sku': 'compact65',
        'title': 'PocketPower 65W charger at purchase', 'quantity': 1}]
    assert 'apps.shopping.order_lines.*.title_snapshot' in reader.reads
    assert 'apps.shopping.order_lines.*.title' not in reader.reads
    with pytest.raises(EvidenceReadError, match='Undeclared scoring field'):
        state['apps']['shopping']['order_lines'][0]['title']
