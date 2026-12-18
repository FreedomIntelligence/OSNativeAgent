# Cross-App payment contract

Business Apps own orders and inventory. Payment owns the user's explicit review,
authorization and settlement. Signed, Android-attested broadcasts carry stable
requests and results; a successful broadcast call proves dispatch, not receipt.

An initiation binds its idempotency key to the source, order handle, merchant,
amount and immutable order details. Retrying the key with another payload is
rejected. USD amounts use cent precision; nonfinite, negative, unrepresentable or
sub-cent values are rejected. Small floating-point representation noise is
normalized at the financial boundary.

Payment stores the latest result for each checkout in the same Room transaction
as settlement or a declined/expired status. Explicit confirmation replay and
re-entering Payment recover that result using its original receipt. A paid
result is never replayed after a later refund. Entries remain recoverable because
this transport has no authenticated receiver acknowledgement. Consumers must
apply results idempotently; `dispatched=true` must not be reported as delivery.

A decline is retryable. It leaves the merchant reservation pending and does not
release inventory. A retry followed by payment has a version greater than the
preceding decline. Expiry is terminal. If cancellation and payment cross, the
merchant preserves cancellation and requests a durable compensating refund.

## Merchant checkout withdrawal

`PaymentIntents.withdraw(WithdrawRequest(idempotencyKey, sourceApp, orderHandle,
reason))` sends the signature-protected `com.dynamicworld.payment.WITHDRAW`
request. Android's attested sender must equal the allowlisted `sourceApp`.
The request has no amount and never represents a refund.

Withdrawal closes that merchant/order's pending or declined checkouts as terminal
`expired` with an explicit merchant-withdrawal reason. A durable fence scoped to
`(sourceApp, orderHandle)` also covers withdrawal arriving before initiation:
late initiation, including a different initiation key, can only create a closed
checkout. Confirmation and retry cannot bypass the fence. A different merchant
may reuse the same local handle without its checkout being closed or refunded.
Legacy Activity launches that provide only an ambiguous local handle return to
the wallet instead of automatically opening another merchant's checkout.

The closure, fence, operation receipt and result outboxes commit in one Room
transaction. A request replay preserves the receipt and outcome; changing its
payload under the same idempotency key is rejected. Existing payment-result
callbacks keep their original schema. A closed existing checkout produces
`failed` using its real original checkout amount. If payment already committed,
withdrawal preserves settlement and replays the current financial proof, so the
merchant can apply its cancellation policy and compensate with a real refund.
It never invents a zero-value refund or downgrades a completed charge.

The independent opt-in acknowledgement uses
`<sourceApp>.PAYMENT_WITHDRAW_RESULT` on the merchant's existing signed result
receiver. `PaymentIntents.withdrawResult(intent)` returns `WithdrawResult` with
`orderHandle`, the original request `idempotencyKey`, `receiptId` and `outcome`
(`closed` or `already_paid`). Validate the Android sender with
`PaymentProtocol.validateWithdrawResult` and correlate both handle and request
key before acknowledging a merchant outbox. This acknowledgement has no payment
identity or amount and is never proof of payment. Ordinary payment results and
this acknowledgement may arrive in either order.

Payment retains recoverable acknowledgement entries because broadcast dispatch
is not delivery. Merchant replay and normal Payment reconciliation retry them;
no background polling worker is introduced. An explicit scenario reset clears
these scoped runtime records together with the scenario's checkout state.

## Ticket fare adjustments

The optional `adjustment_id` is the version 2 ticket revision extension. Existing
requests without it retain the full-refund contract. Only TicketBooking can use
it for partial refunds. Payment checks the authenticated order owner, records
each refund key and its exact payload, and tracks cumulative refunded cents.
No request can refund more than the remaining charge. A replay cannot refund
again, and reuse of its key with another payload is rejected.

A ticket revision keeps the original itinerary and original payment proof until
its adjustment settles. An increased fare creates a separate checkout for the
positive difference. A reduced fare allocates refunds across the original charge
and supplementary charges; the new itinerary becomes active after every required
refund result is committed. Equal-price replacements require no new payment.
Cancelling the journey refunds the remaining amounts of all payment legs. An
abandoned supplementary payment that arrives after cancellation is refunded
without restoring the replacement or reserving its seats again.

Refund callbacks identify the adjustment, retain the original payment identity,
and carry this refund's amount and the new payment version. `partially_refunded`
is accepted only with an adjustment id. Payment receipts show the original
charge, cumulative refund and net paid amount.

Unpaid-checkout supersession is not part of this protocol. A merchant must not
change the details or fingerprint of an existing checkout to edit an order;
use its supported cancellation/new-order flow or an independently specified
revision protocol. Fulfillment edits after payment are separate from historical
payment authorization.
