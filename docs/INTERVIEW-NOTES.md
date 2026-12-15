# SwiftCart Flash · interview notes

Short answers to the "why" and "what if" questions this project gets, each tied to the code and the test that
proves it. Class names are under `api/src/main/java/dev/mahindra/swiftcart`. The README is the long version: section 5
walks through every endpoint (controller → service → repository) and section 6 lists every concurrency tool used.

## Concurrency

**How do you guarantee no oversell with thousands of concurrent buyers?**
Stock for a live drop is a Redis hash (`sc:{dropId}:stock`), and it only changes inside Lua scripts
(`reserve.lua`, `release.lua`, `confirm.lua`). Redis runs one script at a time, so "is there stock, is the
customer under the limit, is the phone under the limit" and the `HINCRBY -qty` happen as one step. There is no
read-then-write window for another buyer to slip into.
Proof: `InventoryIT.manyBuyersRacingForFewUnitsNeverOversell` (300 threads, 50 units, exactly 50 `OK`),
`InventoryConcurrencyIT` (a watcher samples the counter during a mixed race and never sees it below zero),
`CheckoutRaceIT` (the same through HTTP + Postgres), and the k6 audit in CI.

**Why not `SELECT ... FOR UPDATE` or optimistic locking in Postgres?**
A drop concentrates every buyer on a handful of rows. Row locks serialise them behind the database (latency
grows with the queue); optimistic locking turns the spike into a retry storm. Redis gives the same atomicity
in memory, and Postgres stays the durable order log. ADR 0001.

**Why Lua and not `WATCH`/`MULTI`?**
`WATCH` is optimistic: under contention most transactions abort and retry, which is the retry storm again.
A script also keeps all the checks (state, open/close time, limits, stock) next to the decrement.

**Is the per-customer limit race-free too?**
Yes, it is counted in the same script (`heldByCustomer`, `heldByPhone`). One customer firing 40 requests at
once gets exactly the limit (`InventoryIT.oneCustomerHammeringCheckoutGetsOnlyTheLimit`); accounts that share a
normalised phone share the limit.

**Does it work on Redis Cluster?**
All keys of one drop carry the `{dropId}` hash tag, so every script touches one slot. Different drops spread
across the cluster.

**What happens when a payment and the reaper hit the same expired hold at once?**
Both are scripts, so one runs first. If `confirm.lua` wins, the hold becomes `C` and leaves the expiry set;
`release.lua` then answers `CONFIRMED` and returns nothing. If the reaper wins, the hold is deleted and the units
go back; the payment then finds `MISSING`, and `PaymentService.apply` takes the units again if any are left or
refunds. Never both. Proof: `InventoryConcurrencyIT.aLatePaymentAndTheReaperRacingForTheSameExpiredHoldNeverBothWin`.

**Which kinds of locking does the project use, and where?**
- Atomic Lua scripts in Redis (no lock at all): stock, limits, holds, waiting-room tickets.
- Optimistic concurrency in SQL: every status change is `update ... where status = '<expected>'`
  (`OrderRepository`, `DropRepository.transition`, `PaymentRepository.markRefundPending`). The status is the version;
  the loser updates 0 rows.
- Pessimistic row lock: `select ... for update` on the order row (`OrderRepository.lock`) while a payment is applied
  or a gateway order is created, so two events for one order take turns.
- Unique constraints + `on conflict do nothing`: idempotency keys, `orders.reservation_id`, processed webhooks and
  messages, one invoice and one email kind per order.
- Postgres advisory locks: one leader per background job round, one rebuild per drop (`Locks`).

**Is checkout one big transaction?**
No. Redis and Postgres can't share a transaction, so each step is made safe to repeat instead: the key claim is
an insert, the hold id is derived from (customer, key), the order insert is `on conflict do nothing`, and every
failure path cleans up (order insert fails → units released; pod dies → hold expires, key taken over after 60 s).

## Idempotency

**A shopper double-clicks "Buy". What stops two orders?**
Three layers:
1. `IdempotencyService`: the first request inserts `(customer, key)`; a concurrent one hits the unique key and gets
   `409 request_in_progress` + `Retry-After`; a later retry replays the stored response
   (`Idempotent-Replayed: true`). Same key with a different body is `422`.
2. The reservation id is `UUID.nameUUIDFromBytes(customer + ":" + key)`, so even two requests that both get past
   layer 1 (for example after the 60 s takeover of an abandoned request) hit the same hold: `reserve.lua` answers
   `DUPLICATE` and takes nothing.
3. `orders` has `unique (reservation_id)` and the insert is `on conflict do nothing`, so there is one order row.
Proof: `CheckoutIT.aDoubleClickFiringTenRequestsAtOnceCreatesOneOrder`,
`InventoryConcurrencyIT.theSameReservationFiredFromManyThreadsAtOnceTakesUnitsOnce`, `CheckoutServiceTest`.

**Why keep idempotency keys in Postgres rather than Redis?**
The stored response must survive a Redis failover, and the unique constraint gives the "first writer owns the key"
race for free.

**What if the pod dies after reserving but before writing the order?**
The key stays `IN_PROGRESS`; a retry gets `409` until it is 60 s old, then takes it over. The retry derives the same
reservation id and finds the existing hold (`IdempotencyIT` replays exactly this). If nobody retries, the hold expires
and the reaper returns the units.

**What if the order insert fails after the units were taken?**
`CheckoutService` releases the hold immediately and answers `503 order_unavailable` (retryable). If the release
fails too, the hold simply expires. Proof: `CheckoutServiceTest.whenTheOrderWriteFailsTheUnitsAreReleasedAtOnce`.

## Payments

**How do you charge exactly once?**
Webhooks are HMAC-verified over the raw body and de-duplicated by event id in the same transaction as their effect,
so a failed apply rolls back the de-dup row and the gateway's retry is processed. Every source of payment news
(webhook, checkout callback, reconciler) goes through one function, `PaymentService.apply`, with the order row
locked. A second capture for a paid order is refunded; a wrong amount goes to `REVIEW`; a late "failed" never
undoes a capture. `PaymentFlowIT` covers each case; the audit counts orders with more than one captured payment.

**A webhook never arrives. Then what?**
`PaymentReconciler` asks the gateway about orders that have been pending for a while and orders that expired
recently (`PaymentFlowIT.aLostWebhookIsFoundByTheReconciler`).

**Why refund a late payment instead of honouring it?**
Honouring it when the units were resold would oversell. A refund costs a gateway fee; an oversell costs a customer.
If units are still there, the late payment does get them.

## Failure and recovery

**Redis goes down mid-drop.**
Checkout answers `503 inventory_unavailable` with `Retry-After`; nothing guesses stock from elsewhere. Webhooks that
arrive meanwhile fail their transaction and are retried by the gateway. The stock widget on the drop page shows
"unknown" instead of failing. Login keeps working without the lockout (`LoginThrottle` fails open).

**Postgres goes down.**
The pool gives up after 3 s and `ApiExceptionHandler.storeUnavailable` answers `503 store_unavailable` +
`Retry-After` (not a 500), so clients and gateways retry. Checkout claims its idempotency key in Postgres **before**
touching Redis, so a database outage never strands units (`ApiExceptionHandlerTest`).

**Redis comes back empty (failover to a replica that missed writes).**
`InventoryRebuilder` marks the drop `REBUILDING`, recomputes stock, holds and per-customer/per-phone counts from the
orders in Postgres, rewrites Redis and marks it `READY`
(`ReaperAndRebuildIT.whenRedisLosesADropItIsRebuiltFromTheOrderLogAndLimitsStillHold`). Holds that never became
orders are dropped, which can only return units, never oversell.

**What if Redis loses an expiry entry?**
The reaper's second pass is a database safety net: pending orders whose hold ended minutes ago are released.

**How do once-a-second jobs avoid running on every pod?**
`Locks.asLeader` takes `pg_try_advisory_xact_lock` for the round; losers skip. The lock dies with the transaction,
so a crashed pod can't leave it held.

**How is fulfilment kept exactly-once?**
`ORDER_PAID` is written to the outbox in the payment transaction. One relay publishes to SQS FIFO with
group = order id and dedup id = event id. The worker's steps are idempotent: a gapless invoice number per
financial year, email, warehouse booking, and refunds with idempotency keys (`FulfilmentIT`).

## Scaling

**The crowd arrives in one second; pods take a minute to start.**
`/internal/scaling` reports how many checkout pods the next drop needs from 15 minutes before it opens, and KEDA
scales to that (`AdminAndScalingIT.checkoutPodsArePreScaledBeforeADropAndOnlyThen`). The waiting room then admits
`admitPerSecond` shoppers per second, so checkout never sees more than it was sized for.

**Where does read traffic go?**
Listing and product pages are ISR (30 s) behind CloudFront; live stock is cached for 1 s. Only personal calls reach
the API, through the storefront's httpOnly-cookie proxy.

**What is the bottleneck now?**
Redis executes scripts on one thread per shard, so one hot drop is bounded by one shard's script throughput. The
waiting room keeps checkout well below that; different drops land on different slots.

## Security

- Passwords are bcrypt; unknown emails take the same time as wrong passwords; repeated failures lock the email
  (`AuthIT`).
- The JWT stays in an httpOnly cookie; page scripts never see it.
- Checkout needs a signed entry token for that customer and drop, so the line can't be skipped by calling the API
  (`WaitingRoomIT.checkoutRefusesShoppersWhoSkippedTheLine`).
- Access and entry tokens are both HS256 JWTs, so the risk is one passing for the other. They are signed with
  different secrets (startup refuses equal or short ones) and carry a `typ` claim each decoder checks
  (`TokenSecurityTest`: neither passes for the other; expired, tampered and foreign-key tokens are rejected).
- The server prices every order from the SKU; the request has no price field
  (`CheckoutIT.theServerPricesTheOrderWhateverTheClientSends`).
- Webhooks are HMAC-verified; forged ones are rejected (`PaymentFlowIT.forgedWebhooksAreRejected`).
- At the edge (Terraform, validated in CI but not applied): AWS WAF with Bot Control and per-IP limits, and an ALB
  that only accepts requests carrying CloudFront's secret header.

## Honest limits

- The AWS infrastructure is written and validated, not deployed; there is no public deployment.
- Payments were tested against WireMock and the built-in simulator, not live Razorpay or Stripe accounts.
- Load-test numbers come from one shared CI runner; the point is the audit (exactly 300 of 300 sold), not throughput.
