"""Environment settlement facts for the payment-note content rubric."""

from decimal import Decimal, InvalidOperation
import copy
from typing import Any, Mapping


class LedgerEvidenceError(ValueError):
    """The readback cannot establish a ledger result."""


def _records(root: Mapping[str, Any], path: str) -> list[Mapping[str, Any]]:
    value = resolve(root, path)
    if isinstance(value, Mapping):
        value = list(value.values())
    if not isinstance(value, list) or any(not isinstance(row, Mapping) for row in value):
        raise LedgerEvidenceError(f'Missing or malformed collection readback: {path}')
    return value


def resolve(root: Mapping[str, Any], path: str) -> Any:
    current: Any = root
    for component in path.split('.'):
        if not isinstance(current, Mapping) or component not in current:
            return None
        current = current[component]
    return current


def money(value: Any) -> Decimal:
    if isinstance(value, bool) or value is None:
        raise ValueError('Missing or boolean payment amount')
    amount = Decimal(str(value))
    if not amount.is_finite() or amount < 0:
        raise ValueError('Invalid payment amount')
    return amount.quantize(Decimal('0.01'))


def validate_ledger_contract(value: Any) -> None:
    if not isinstance(value, Mapping) or set(value) != {'notes_path', 'title', 'payments_path', 'currency', 'entries'}:
        raise ValueError('Invalid payment ledger contract')
    if value['currency'] != 'USD':
        raise ValueError('Only the current USD payment contract is supported; do not infer exchange rates')
    if any(not isinstance(value[key], str) or not value[key].strip() for key in ('notes_path', 'title', 'payments_path')):
        raise ValueError('Ledger paths and title must be nonempty strings')
    entries = value['entries']
    if not isinstance(entries, list) or not 1 <= len(entries) <= 8:
        raise ValueError('Ledger requires one to eight independent entries')
    for entry in entries:
        if not isinstance(entry, Mapping) or set(entry) != {'orders_path', 'where', 'aliases', 'paid_statuses'}:
            raise ValueError('Invalid ledger entry')
        if not isinstance(entry['orders_path'], str) or not entry['orders_path']:
            raise ValueError('Invalid order path')
        if not isinstance(entry['where'], Mapping) or not entry['where']:
            raise ValueError('Ledger order selector must be explicit')
        for key in ('aliases', 'paid_statuses'):
            if not isinstance(entry[key], list) or not entry[key] or any(not isinstance(item, str) or not item for item in entry[key]):
                raise ValueError('Invalid ledger entry text or status contract')



def reconcile_payment_ledger(root: Mapping[str, Any], contract: Mapping[str, Any]) -> tuple[bool, dict[str, Any]]:
    """Check ledger objects and settlements, leaving all prose to the text judge.

    The boolean is a structural result, not a verdict about what the note says.
    ``notes`` preserves the actual content; ``reference`` contains only facts
    derived from the selected orders and linked App payment records.
    """
    evidence: dict[str, Any] = {'entries': [], 'notes': [], 'errors': [], 'complete': False}
    try:
        notes = _records(root, contract['notes_path'])
        payments = _records(root, contract['payments_path'])
        order_collections = [_records(root, entry['orders_path']) for entry in contract['entries']]
        selected = [note for note in notes if note.get('title') == contract['title'] and note.get('deleted') is False]
        evidence['notes'] = copy.deepcopy(selected)
        if len(selected) != 1 or not isinstance(selected[0].get('content'), str):
            raise ValueError('Expected one existing ledger note')
        used_receipts: set[str] = set()
        total = Decimal('0.00')
        for index, entry in enumerate(contract['entries']):
            orders = [order for order in order_collections[index]
                      if all(order.get(key) == value for key, value in entry['where'].items())]
            amount = Decimal('0.00')
            paid = False
            pending_amounts = []
            entry_receipts = []
            for order in orders:
                receipt = order.get('payment_receipt_id')
                if order.get('status') in {'refunded', 'partially_refunded'}:
                    raise LedgerEvidenceError('Refund accounting requires the actual refund amount')
                if not receipt:
                    if order.get('status') in entry['paid_statuses']:
                        raise LedgerEvidenceError('Paid order without a linked payment')
                    quoted = order.get('total_price', order.get('total'))
                    if quoted is not None:
                        pending_amounts.append(str(money(quoted)))
                    continue
                linked = [payment for payment in payments if payment.get('receipt_id') == receipt]
                if len(linked) != 1 or receipt in used_receipts:
                    raise LedgerEvidenceError('Missing, duplicate, or reused linked payment')
                payment = linked[0]
                if payment.get('status') != 'completed':
                    raise LedgerEvidenceError('Linked payment is not completed')
                if payment.get('currency', contract['currency']) != contract['currency']:
                    raise LedgerEvidenceError('Mixed currencies require separate totals')
                settled = money(order.get('settled_amount'))
                if settled != money(payment.get('amount')):
                    raise LedgerEvidenceError('Order and payment settlement amounts disagree')
                used_receipts.add(receipt)
                entry_receipts.append(receipt)
                amount += settled
                paid = True
            evidence['entries'].append({
                'aliases': list(entry['aliases']), 'orders_path': entry['orders_path'],
                'where': copy.deepcopy(entry['where']), 'order_count': len(orders),
                'orders': copy.deepcopy(orders), 'payment_receipt_ids': entry_receipts,
                'settled_amount': str(amount), 'paid': paid, 'currency': contract['currency'],
                'pending_amounts': pending_amounts,
            })
            total += amount
        evidence['total'] = str(total)
        evidence['currency'] = contract['currency']
        evidence['reference'] = {'entries': copy.deepcopy(evidence['entries']),
                                 'total': str(total), 'currency': contract['currency']}
        evidence['complete'] = True
        return True, evidence
    except (ValueError, InvalidOperation, TypeError) as error:
        evidence['errors'].append(str(error))
        if isinstance(error, (LedgerEvidenceError, InvalidOperation, TypeError)):
            evidence['evidence_status'] = 'unknown'
        return False, evidence
