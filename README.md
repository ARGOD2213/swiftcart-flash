# Project 2 · SwiftCart Flash

[![ci](https://github.com/ARGOD2213/swiftcart-flash/actions/workflows/ci.yml/badge.svg)](https://github.com/ARGOD2213/swiftcart-flash/actions/workflows/ci.yml)

This README is written as a **KT (knowledge transfer) document**: read it top to bottom and you should be able to
open any class, say what it does, and answer "what happens if two people do this at the same time?" for every
endpoint. All class and method names below exist in the code (`api/src/main/java/dev/mahindra/swiftcart/...`).

Contents:
[1. What it does](#1-what-the-project-does) ·
[2. Architecture](#2-architecture) ·
[3. Project structure](#3-project-structure) ·
[4. Database and Redis](#4-database-and-redis) ·
[5. API walkthrough](#5-api-walkthrough-every-endpoint) ·
[6. Cross-cutting](#6-cross-cutting-concerns) ·
[7. Run and test](#7-how-to-run-and-how-to-test) ·
[8. Known limits](#8-not-implemented--known-limits) ·
[9. Deploy to AWS](#9-deploy-to-aws)

---

## 1. What the project does

SwiftCart Flash is an online store for **limited sneaker drops**: a fixed number of pairs go on sale at a set time
and thousands of shoppers press "Buy" in the same second. The backend must:

- sell **exactly** the pairs it has (never oversell, even under thousands of parallel requests),
- hold each buyer to a **per-customer limit** (and per phone number, so a second account doesn't help),
- create **one order per click** even when the browser retries or the user double-clicks,
- **charge every buyer once**, even when payment webhooks arrive twice, late, out of order or not at all,
- keep working (or fail safely) when Redis, the database or the payment gateway is down.

| Layer | Technology | Why it's here |
|---|---|---|
| API | Java 21, Spring Boot 3.4, Spring Security (JWT resource server), Spring JDBC (`JdbcClient`) | REST API + scheduled jobs + queue worker, one jar |
| Stock during a drop | Redis 7 + Lua scripts | atomic "check stock and take it" without locks |
| Durable data | PostgreSQL 16 (Aurora in AWS), Flyway | orders, payments, idempotency keys, outbox: the "order log" |
| Async work | AWS SQS FIFO + dead-letter queue | invoice, email, warehouse, refunds off the request path |
| Payments | Razorpay, Stripe, a local simulator | behind one `PaymentGateway` interface |
| Storefront | Next.js 16 (in `web/`) | pages cached by CloudFront, personal calls proxied to the API |
| Infra | Docker Compose (local), EKS + KEDA + Argo CD + Terraform (AWS), CloudFront + WAF | see section 9 |
| Tests | JUnit 5, Mockito, AssertJ, Testcontainers (Postgres, Redis, LocalStack), WireMock, k6 | 63 unit + 79 integration tests |

---

## 2. Architecture

```mermaid
flowchart LR
  shopper["Shopper browser"] --> cdn["CloudFront + AWS WAF"]
  gateway["Razorpay / Stripe"] -- "signed webhooks" --> cdn
  cdn --> web["Next.js storefront<br/>(web/)"]
  cdn -- "/webhooks/*" --> api
  web -- "bearer token" --> api["Spring Boot API<br/>controllers → services → repositories"]
  api -- "Lua scripts:<br/>reserve / confirm / release" --> redis[("Redis<br/>live stock, holds,<br/>waiting room")]
  api -- "SQL" --> pg[("PostgreSQL<br/>orders, payments,<br/>idempotency, outbox")]
  jobs["Scheduled jobs (same jar)<br/>reaper · admissions · reconciler · outbox relay"] --> redis
  jobs --> pg
  jobs -- "publish events" --> sqs[["SQS FIFO + DLQ"]]
  sqs --> worker["Worker (same jar, profile worker)<br/>FulfilmentWorker"]
  worker --> pg
  worker --> ses["SES email"]
  worker --> wh["Warehouse API"]
  worker -- "refunds" --> gateway
```

**Shopper browser / Next.js storefront.** Product pages are pre-rendered and cached by CloudFront, so most traffic
never reaches the API. Personal calls (join the line, checkout, my orders) go through the storefront's `/api/sc`
proxy, which turns an httpOnly cookie into a `Bearer` token for the API.

**Spring Boot API.** Normal layered Spring app: a `@RestController` validates input and calls a `@Service`, which
calls a repository (`JdbcClient` SQL) or Redis. All errors leave as `application/problem+json` with a stable `code`
(see `ApiExceptionHandler`).

**Redis.** During a drop, Redis is the **source of truth for stock**. Stock only changes inside Lua scripts
(`api/src/main/resources/scripts/*.lua`). Redis runs one script at a time, so the "is there stock?" check and the
decrement can never be split by another buyer. This is how overselling is prevented without any lock.

**PostgreSQL.** The durable **order log**: every hold that became an order is a row in `orders`. If Redis loses
data, `InventoryRebuilder` rebuilds stock from this table. Also holds idempotency keys, payments, processed webhook
ids and the outbox.

**Scheduled jobs.** Run inside the API pods, but only on one pod at a time (a Postgres advisory lock picks a
leader each round, see `Locks.asLeader`): the reservation reaper, the waiting-room admission ticker, the payment
reconciler, the outbox relay and the idempotency-key housekeeping.

**SQS FIFO + worker.** After payment, an `ORDER_PAID` event is written to the `outbox` table in the same database
transaction, then the relay publishes it to SQS FIFO. The worker (same jar, `worker` profile) issues the invoice,
emails the shopper and books the shipment, each exactly once.

### One purchase, end to end

```mermaid
sequenceDiagram
  participant B as Browser
  participant A as API
  participant R as Redis
  participant P as Postgres
  participant G as Gateway
  B->>A: POST /api/drops/{slug}/queue (join line)
  A->>R: join.lua (one ticket per customer)
  Note over A,R: AdmissionTicker admits N tickets/second
  B->>A: GET /api/drops/{slug}/queue/me
  A-->>B: ADMITTED + entry token
  B->>A: POST /api/drops/{slug}/checkout (Idempotency-Key, X-Entry-Token)
  A->>P: insert idempotency_keys (claim key)
  A->>R: reserve.lua (check limits + stock, take units, hold for TTL)
  A->>P: insert orders (PENDING_PAYMENT)
  A->>G: create payment (Razorpay order / Stripe session)
  A-->>B: 201 order + how to pay
  B->>G: pays
  G->>A: POST /webhooks/{gateway} (signed)
  A->>P: insert processed_webhooks, lock order row
  A->>R: confirm.lua (hold becomes permanent)
  A->>P: order PAID + outbox ORDER_PAID (same transaction)
  Note over A,P: OutboxRelay → SQS FIFO → FulfilmentWorker
```

If the shopper never pays, `ReservationReaper` gives the units back when the hold expires (default 10 minutes).

---

## 3. Project structure

```
api/                                   Spring Boot API + worker (one image; worker = profile "worker")
  pom.xml                              dependencies, Testcontainers, JaCoCo
  src/main/java/dev/mahindra/swiftcart/
    SwiftcartApplication.java          main class
    api/                               ApiException (status + code), ApiExceptionHandler (problem+json)
    auth/                              accounts and access tokens
      AuthController                   /api/auth/register, /login, /me
      SecurityConfig                   which URL needs which role; 401 vs 403 bodies
      TokenService                     issues/verifies access JWTs (HS256)
      LoginThrottle                    locks an email after 5 failed logins (Redis counter)
      CustomerRepository, Customer     customers table
      CurrentCustomer                  reads the customer id from the JWT "sub"
    drop/                              the product drops
      DropController                   public: list drops, one drop, live stock
      AdminDropController              admin: create, arm, queue stats, pause/resume, rebuild, audit
      DropAdminService                 create + arm logic
      DropRepository, Drop             drops + skus tables
      DropCatalog                      5-second in-memory cache of drops for the hot path
    queue/                             the virtual waiting room
      QueueController                  join the line, poll my place
      WaitingRoomService               tickets, admissions, status (Redis + join.lua / admit.lua)
      EntryTokenService                signed "you got through the line" token checked by checkout
    checkout/                          buying
      CheckoutController               POST /api/drops/{slug}/checkout (idempotency flow)
      CheckoutService                  validate → reserve in Redis → write order → open payment
      IdempotencyService               Idempotency-Key table logic (claim, replay, takeover)
      CheckoutRequest                  request body + validation annotations
      Phones                           normalises Indian mobile numbers to +91XXXXXXXXXX
    inventory/                         stock in Redis
      InventoryService                 calls the Lua scripts (arm, reserve, release, confirm)
      InventoryRebuilder               rebuilds Redis from the orders table
      Keys                             all Redis key names (sc:{dropId}:...)
    order/                             orders after checkout
      OrderController                  my orders, pay again, cancel, Razorpay confirm callback
      OrderRepository, Order           orders table; every status change is a conditional UPDATE
      PaymentSessions                  creates the gateway payment exactly once per order (row lock)
      OrderView                        what the API returns for an order
    payment/                           gateways and payment rules
      PaymentGateway                   interface; RazorpayGateway, StripeGateway, SimulatorGateway
      Gateways                         which gateways are configured, which one is active
      WebhookController, WebhookService  POST /webhooks/{gateway}: verify, de-duplicate, apply
      PaymentService                   THE rules for what a payment means (paid, rescue, refund, review)
      PaymentRepository                payments + processed_webhooks tables
    outbox/                            OutboxRepository (insert events), OutboxRelay (publish to SQS)
    fulfilment/                        the worker side
      FulfilmentWorker                 long-polls SQS, deletes a message only after it was handled
      FulfilmentHandler                ORDER_PAID → invoice, email, warehouse; REFUND_REQUESTED → refund
      InvoiceService                   gapless invoice numbers per financial year
      Notifier, WarehouseClient        SES email, warehouse HTTP call
    ops/                               background jobs and operations
      Locks                            Postgres advisory locks (leader election)
      ReservationReaper                releases unpaid holds when their time is up
      AdmissionTicker                  admits the next batch from the waiting room every second
      PaymentReconciler                asks the gateway about orders whose webhook never came
      Housekeeping                     deletes idempotency keys older than 24 h
      AuditService                     checks "no oversell / no double charge" for a drop
      ScalingController                GET /internal/scaling for KEDA pre-scaling
    config/                            SwiftcartProperties (typed config), CoreConfig (Clock, SQS, SES), Db helpers
    dev/DevController                  /dev/* helpers, only in the "dev" profile
  src/main/resources/
    application.yml                    all settings with env-var overrides
    db/migration/V1__schema.sql        the whole schema (Flyway)
    scripts/*.lua                      reserve, release, confirm, arm, join, admit
  src/test/java/...                    unit tests (*Test) and integration tests (*IT, Testcontainers)
web/                                   Next.js storefront
deploy/                                docker-compose, LocalStack init, WireMock warehouse stub
k8s/  argocd/                          Kustomize manifests (KEDA scalers) and the Argo CD application
infra/terraform/                       AWS infrastructure (VPC, EKS, Aurora, ElastiCache, SQS, CloudFront, WAF)
loadtest/  scripts/                    k6 drop rehearsal; demo.sh, storefront-smoke.sh, loadtest.sh
docs/adr/                              architecture decision records
docs/INTERVIEW-NOTES.md                short Q&A for interviews, aligned with this README
```

---

## 4. Database and Redis

### 4.1 PostgreSQL tables (`V1__schema.sql`)

| Table | Key columns | Constraints and indexes | Why they exist |
|---|---|---|---|
| `customers` | id, email, password_hash, role | unique index on `lower(email)` | **duplicate protection**: `Asha@x.com` and `asha@x.com` are one account, even if two sign-ups race (the DB rejects the second, `AuthController.register` turns that into 409) |
| `drops` | id, slug, opens_at, closes_at, per_customer_limit, admit_per_second, reservation_ttl_seconds, status | `slug unique`; check `queue_opens_at <= opens_at < closes_at`; status in DRAFT / ARMED / SETTLED | slug is the URL; the time check makes impossible drops impossible to store |
| `skus` | id, drop_id, code, price_minor, initial_stock | `unique (drop_id, code)`; `price_minor >= 100` | one code per drop; price lives on the server only |
| `orders` | id, drop_id, sku_id, customer_id, quantity, amount_minor, status, reservation_id, reserved_until, idempotency_key, gateway_order_id, paid_payment_id | `reservation_id unique`, `gateway_order_id unique`, `paid_payment_id unique`, `unique (customer_id, idempotency_key)` | **the four unique constraints are the duplicate guards**: one order per hold, one order per gateway order, a payment pays one order, one order per (customer, key) |
| | | index `orders_expiring_idx (reserved_until) where status = 'PENDING_PAYMENT'` | partial index for the reaper's safety net (`OrderRepository.overdue`) |
| | | index `orders_drop_status_idx (drop_id, status)` | audits and rebuilds read orders per drop |
| | | index `orders_customer_idx (customer_id, created_at desc)` | "my orders" page |
| `payments` | gateway_payment_id (PK), order_id, amount_minor, status | PK on the gateway's payment id; index on `order_id` | one row per gateway payment; upsert only moves status forward (`PaymentRepository.upsert`) |
| `idempotency_keys` | (customer_id, key) PK, request_hash, status, response_status, response_body, created_at | PK `(customer_id, key)`; index on `created_at` | **the first request with a key wins the insert**; others replay. Index used by the 24 h purge |
| `processed_webhooks` | (gateway, event_id) PK | PK | a webhook event is applied once |
| `outbox` | id (bigserial), event_id unique, group_key, type, payload, published_at, attempts, next_attempt_at | partial index `where published_at is null` | transactional outbox; the index keeps "what's left to send" fast |
| `processed_messages` | event_id PK | PK | the worker handles each SQS message once |
| `invoice_counters` | financial_year PK, next_number | row locked by `UPDATE ... RETURNING` | gapless invoice numbers |
| `invoices` | order_id unique, number unique | unique | one invoice per order |
| `notifications` | (order_id, kind) PK | PK | each email kind is sent once per order |

**Order status life cycle** (`Order.Status`):

```mermaid
stateDiagram-v2
  [*] --> PENDING_PAYMENT: checkout
  PENDING_PAYMENT --> PAID: captured payment, amount matches
  PENDING_PAYMENT --> REVIEW: captured payment, wrong amount
  PENDING_PAYMENT --> EXPIRED: hold ran out (reaper)
  PENDING_PAYMENT --> CANCELLED: shopper cancels
  EXPIRED --> PAID: late payment, units still available (rescue)
  CANCELLED --> PAID: late payment, units still available (rescue)
  PAID --> FULFILLED: warehouse booked (worker)
```

Every transition is a **conditional UPDATE** in `OrderRepository`, for example
`update orders set status = 'EXPIRED' ... where reservation_id = ? and status = 'PENDING_PAYMENT'`. If two things
race (the reaper and a payment, or two cancels), only one UPDATE matches the `where status = ...` and the other
updates 0 rows. That is **optimistic concurrency done in SQL**: no version column needed because the status
itself is the version.

### 4.2 Redis keys (`inventory/Keys.java`)

All keys of one drop start with `sc:{dropId}:`. The `{...}` is a Redis Cluster hash tag: every key of a drop lands
in the same cluster slot, which a Lua script that touches several keys requires.

| Key | Type | Holds |
|---|---|---|
| `sc:{drop}:meta` | hash | state (READY / REBUILDING), opens, closes, limit, ttl, expireAt |
| `sc:{drop}:stock` | hash | SKU code → units left |
| `sc:{drop}:held:cust` | hash | customer id → units held (for the per-customer limit) |
| `sc:{drop}:held:phone` | hash | phone → units held (same limit per phone) |
| `sc:{drop}:res:{reservationId}` | hash | one hold: sku, qty, cust, phone, state (R = reserved, C = confirmed/paid), exp |
| `sc:{drop}:expiry` | sorted set | reservation id scored by "hold ends at" (ms); the reaper reads it |
| `sc:{drop}:q:tickets`, `q:seq`, `q:admitted`, `q:paused` | hash / counters / flag | the waiting room |
| `sc:login:{email}` | string with TTL | failed-login counter (`LoginThrottle`) |

### 4.3 The Lua scripts, in one line each

| Script | Called from | What it does atomically |
|---|---|---|
| `arm.lua` | `InventoryService.arm` | loads stock only if the drop isn't loaded yet (never resets live stock) |
| `reserve.lua` | `InventoryService.reserve` | checks state, open/close time, same-reservation retry (DUPLICATE), quantity, per-customer limit, per-phone limit, stock; then decrements stock, adds to held counters, writes the hold, adds it to the expiry set |
| `confirm.lua` | `InventoryService.confirm` | marks a hold as paid (`C`) and removes it from the expiry set |
| `release.lua` | `InventoryService.release` | gives an unpaid hold's units back; refuses a paid one (`CONFIRMED`); in "expire" mode only if its time is really up |
| `join.lua` | `WaitingRoomService.join` | one ticket per customer (rejoin = same ticket) |
| `admit.lua` | `WaitingRoomService.admitNext` | moves the "admitted up to ticket N" counter forward by the admit rate, only while the drop is live, not paused and not sold out |

---

## 5. API walkthrough (every endpoint)

How to read each section: **who can call it** (role), a request/response example, the **Flow** (which class and
method runs, in order), then the interview angles that apply: duplicates, concurrency, transactions, validation,
failure handling, caching, security.

Common rules for every endpoint (so they are not repeated below):

- **Auth.** `/api/**` needs a valid access token (`Authorization: Bearer <jwt>`) unless marked public. No/expired/forged
  token = **401** `unauthorized`. A valid token without the needed role (a CUSTOMER calling `/api/admin/**`) = **403**
  `forbidden`. Rules are in `SecurityConfig.api()`.
- **Validation.** Request bodies use Bean Validation (`@Valid`, `@NotBlank`, `@Size`...). A failure is **400**
  `invalid_request` with a `fields` map (`ApiExceptionHandler.invalid`).
- **Postgres down.** The pool waits at most 3 s (`hikari.connection-timeout: 3000`) and then
  `ApiExceptionHandler.storeUnavailable` answers **503** `store_unavailable` + `Retry-After: 2`.
- **Redis down.** Stock calls go through `InventoryService.callRedis` and waiting-room calls through
  `WaitingRoomService.redis`; both turn a connection failure into **503** (`inventory_unavailable` /
  `queue_unavailable`). Stock is never guessed from anywhere else.
- **Errors** are always `application/problem+json`: `{"type","title","status","detail","code", ...extras}`.

### 5.1 Accounts (`auth/`)

#### POST /api/auth/register — public

```http
POST /api/auth/register
{"email":"asha@example.com","password":"correct horse battery","name":"Asha"}
→ 201 {"accessToken":"eyJ...","expiresAt":"2026-12-15T12:00:00Z","customer":{"id":"…","email":"asha@example.com","name":"Asha","role":"CUSTOMER"}}
```

**Flow:** `AuthController.register()` → `CustomerRepository.insert()` → table `customers` → `TokenService.issue()`

1. Bean Validation: email format, password 10-200 chars, name required.
2. Extra password checks in code: at most 72 bytes (bcrypt ignores the rest) and at least 4 different characters.
3. Role is `ADMIN` if the email is in `ADMIN_EMAILS`, else `CUSTOMER`.
4. Password hashed with bcrypt, row inserted, a 2-hour access token is issued.

- **Duplicates / race:** two sign-ups with the same email at the same moment: the unique index on `lower(email)` lets
  only one insert succeed; the other gets `DuplicateKeyException` → **409** `email_taken`. No "check then insert"
  race, because there is no check: the database decides.
- **Transactions:** a single INSERT, auto-commit.
- **Security:** the token is HS256-signed with `JWT_SECRET`; startup refuses a secret shorter than 32 bytes or equal
  to the entry-token secret (`SwiftcartProperties`).

#### POST /api/auth/login — public

```http
POST /api/auth/login
{"email":"asha@example.com","password":"correct horse battery"}
→ 200 {"accessToken":"eyJ...","expiresAt":"…","customer":{…}}
→ 401 invalid_credentials   |   429 too_many_attempts (Retry-After: seconds)
```

**Flow:** `AuthController.login()` → `LoginThrottle.lockedForSeconds()` (Redis) → `CustomerRepository.findByEmail()`
→ bcrypt check → `LoginThrottle.failed()` / `succeeded()` → `TokenService.issue()`

1. If the email already has 5 failures → 429 with `Retry-After` (the seconds left on the counter). The counter's
   15-minute expiry is set at the **first** failure, so it is a fixed window, not a sliding one.
2. Look up the customer. **Always** run bcrypt, against `DUMMY_HASH` if the email doesn't exist, so the response time
   doesn't reveal which emails have accounts.
3. Wrong password or unknown email → same 401 message, failure counter `INCR`ed (expires after 15 min).
4. Success → counter deleted, token issued. An email newly added to `ADMIN_EMAILS` is promoted to ADMIN here.

- **Concurrency:** the failure counter is a Redis `INCR` (atomic), so parallel guesses all count.
- **Redis down:** `LoginThrottle` catches the error and **fails open** (logins still work, without the lockout),
  because a cache outage should not lock every shopper out.
- **Security:** keyed by email, not IP, so one office IP doesn't lock everyone; spraying from many IPs is left to the
  WAF.

#### GET /api/auth/me — any signed-in user

**Flow:** `AuthController.me()` → `CurrentCustomer.id()` (JWT `sub`) → `CustomerRepository.findById()`.
Returns the profile; a token for a deleted account gets 401 `account_missing`.

### 5.2 Drops, public pages (`drop/DropController`)

#### GET /api/drops — public

```http
GET /api/drops
→ 200  Cache-Control: max-age=30, public
[{"slug":"midnight-runner","name":"Midnight Runner","opensAt":"…","closesAt":"…","perCustomerLimit":2,"phase":"LIVE",
  "skus":[{"code":"MR-UK8","name":"Midnight Runner · UK 8","priceMinor":1299900,"currency":"INR","totalUnits":50}]}]
```

**Flow:** `DropController.list()` → `DropRepository.findVisible()` → tables `drops`, `skus` (only ARMED / SETTLED).

- **Caching:** `Cache-Control: public, max-age=30` so CloudFront serves it; the API sees a tiny fraction of page views.
- **Security:** drafts are never listed.

#### GET /api/drops/{slug} — public

**Flow:** `DropController.get()` → `DropCatalog.visibleBySlug()` (5 s in-memory cache) → `DropRepository.findBySlug()`
on a miss. A DRAFT or unknown slug is **404** `drop_not_found` (not 403: we don't reveal that a draft exists).

- **Caching:** two levels: CloudFront 30 s + `DropCatalog` 5 s per pod. Safe because an ARMED drop is frozen (price,
  limits and times can't change once stock is loaded). Admin calls evict the cache (`DropCatalog.evict`).

#### GET /api/drops/{slug}/stock — public

```http
→ 200  Cache-Control: max-age=1, public
{"state":"LIVE","available":{"MR-UK8":12,"MR-UK9":0},"heldInCheckout":7,"asOf":"…"}
```

**Flow:** `DropController.stock()` → `InventoryService.stock()` → Redis `HGETALL sc:{drop}:stock` + `ZCARD sc:{drop}:expiry`

1. Reads units left per SKU and how many holds are waiting for payment.
2. `soldOut` is true only when nothing is left **and** nothing is held (a held unit may come back when its hold
   expires), then `state` becomes `SOLD_OUT`.

- **Caching:** cached for 1 second at the edge: a million refreshes become about one origin hit per second.
- **Redis down:** caught in the controller; the page still renders with an empty `available` map instead of an error.
- **Consistency:** this number is only for display. The real decision is made later by `reserve.lua`.

### 5.3 Waiting room (`queue/`)

#### POST /api/drops/{slug}/queue — any signed-in user

```http
POST /api/drops/midnight-runner/queue
→ 200  Cache-Control: no-store
{"state":"WAITING","ticket":1532,"aheadOfYou":731,"estimatedWaitSeconds":4,"pollAfterMs":1250,"entryToken":null,"entryTokenExpiresAt":null}
```

**Flow:** `QueueController.join()` → `WaitingRoomService.join()` → `join.lua` (Redis) → `WaitingRoomService.status()`

1. Refuse if the line isn't open yet (409 `queue_not_open`) or the drop ended (409 `drop_closed`).
2. Refuse if stock isn't loaded (503) or everything is sold (409 `sold_out`).
3. `join.lua`: if this customer already has a ticket, return it; otherwise `INCR` the sequence and store the new
   ticket. One step, so a customer can never hold two places.
4. Compute the status (see next endpoint).

- **Duplicates:** joining again returns the **same ticket** (no line-jumping, no multiple places for one account).
- **Concurrency:** 10,000 joins at once each get a unique number from the atomic `INCR`.
- **Caching:** `no-store`: the answer is personal and may carry a token.

#### GET /api/drops/{slug}/queue/me — any signed-in user

**Flow:** `QueueController.me()` → `WaitingRoomService.status()` → Redis `HGET q:tickets`, `GET q:admitted`

1. No ticket → `NOT_IN_QUEUE`. Drop ended → `CLOSED`. Sold out → `SOLD_OUT`.
2. If the drop is LIVE and `ticket <= admitted` → `ADMITTED` and a fresh **entry token** from
   `EntryTokenService.issue()` (JWT with `sub` = customer, `drop` = drop id, valid 10 minutes, signed with a
   separate key).
3. Otherwise `WAITING` with how many are ahead, an ETA and `pollAfterMs` (people far back poll less often, so
   polling itself doesn't become the spike).

The "admitted" counter is moved by `AdmissionTicker` (section 5.9), not by this request.

### 5.4 Checkout (`checkout/`) — the core

#### POST /api/drops/{slug}/checkout — any signed-in user who got through the line

```http
POST /api/drops/midnight-runner/checkout
Authorization: Bearer <access token>
Idempotency-Key: 7d0c1d1e-2b55-4c3a-9a51-0b1f3f6a2e10
X-Entry-Token: <entry token from /queue/me>
{"sku":"MR-UK8","quantity":1,"phone":"98765 43210",
 "address":{"name":"Asha","line1":"12 MG Road","city":"Hyderabad","state":"Telangana","pincode":"500032"}}

→ 201 {"id":"…","status":"PENDING_PAYMENT","sku":"MR-UK8","quantity":1,"unitPriceMinor":1299900,"amountMinor":1299900,
       "currency":"INR","reservedUntil":"…+10 min","payment":{"gateway":"razorpay","gatewayOrderId":"order_…","keyId":"rzp_…"}}
→ 409 sold_out | insufficient_stock | limit_reached | phone_limit_reached | drop_not_open | drop_closed | request_in_progress
→ 422 idempotency_key_reused     → 401/403 entry token problems     → 503 inventory_unavailable / order_unavailable
```

Note there is **no price in the request**: the server prices the order from the SKU, so a tampered client can't pay
less (`CheckoutIT.theServerPricesTheOrderWhateverTheClientSends`).

**Flow:**
`CheckoutController.checkout()` → `IdempotencyService.validate()` → `DropCatalog.visibleBySlug()` →
`EntryTokenService.verify()` → `IdempotencyService.begin()` (table `idempotency_keys`) →
`CheckoutService.checkout()` → `InventoryService.reserve()` (`reserve.lua`) →
`CheckoutService.saveOrderOrReleaseUnits()` → `OrderRepository.insertOrGet()` (table `orders`) →
`PaymentSessions.ensure()` → `PaymentGateway.createSession()` → `IdempotencyService.complete()`

1. **Key format.** `Idempotency-Key` must be 8-100 chars of letters, digits, `- _ : .` (else 400).
2. **Request fingerprint.** SHA-256 of `slug + body` (`CheckoutController.hash`). Used to spot a reused key with a
   different body.
3. **Entry token.** Must be valid, unexpired, and issued to **this** customer for **this** drop. Missing/expired/forged
   → 401; someone else's or another drop's → 403. Exception: if this exact request already completed, its stored
   answer is replayed even if the entry token has since expired.
4. **Claim the key** (`IdempotencyService.begin`):
   `insert into idempotency_keys (...) values (..., 'IN_PROGRESS') on conflict do nothing`.
   - 1 row inserted → we own the key, continue.
   - 0 rows → someone used it already: same body + COMPLETED → replay the stored response with header
     `Idempotent-Replayed: true` (a stored error comes back as `application/problem+json`, like the first time); different body → 422; still IN_PROGRESS → 409 `request_in_progress` +
     `Retry-After: 1`; IN_PROGRESS for over 60 s (the owner pod died) → take it over with a conditional UPDATE.
5. **Validate against the drop** (`CheckoutService.findSku`, `checkQuantityWithinLimit`, `normalizePhone`,
   `totalAmount`): known SKU, quantity within the limit, a real Indian mobile (normalised to `+91…` by `Phones`),
   and `price × quantity` with `Math.multiplyExact` (refuses to overflow).
6. **Reserve in Redis.** The reservation id is `UUID.nameUUIDFromBytes(customer + ":" + key)`
   (`CheckoutService.reservationId`), so a retry of the same request maps to the **same** hold. `reserve.lua` checks
   and takes the units in one atomic step (details below). Any refusal becomes a clear HTTP error in
   `CheckoutService.refuseUnlessHeld`.
7. **Write the order** as `PENDING_PAYMENT` with `reserved_until` = hold expiry.
   `insert ... on conflict (reservation_id) do nothing`, then read it back: a retry gets the existing row.
   If the insert throws, the units are released straight away (`InventoryService.release(..., false)`) and the
   client gets 503 `order_unavailable`; if even that release fails, the hold just expires.
8. **Open the payment** (`PaymentSessions.ensure`): locks the order row (`SELECT ... FOR UPDATE`), and only if
   `gateway_order_id` is still empty calls the gateway and stores the id. If the gateway is down the order is
   still reserved and returned with `paymentError: "payment_unavailable"`; the shopper can call
   `POST /api/orders/{id}/payment-session` later.
9. **Store the answer** against the key (`IdempotencyService.complete`) and return 201.
   - 4xx answers (sold out, limit reached...) are also stored, so a retry gets the same answer.
   - 5xx / unexpected errors **release** the key (`IdempotencyService.release`) so the client can retry it.

**How `reserve.lua` prevents overselling (the exact steps, all inside one Redis call):**

```
state must be READY (not REBUILDING)            else NOT_READY      → 503
now (Redis TIME) between opens and closes       else NOT_OPEN/CLOSED → 409
hold with this reservation id already exists?   → DUPLICATE (return it, take nothing more)
1 <= qty <= limit                               else BAD_QTY        → 400
SKU exists in the stock hash                    else UNKNOWN_SKU    → 400
held_by_customer + qty <= limit                 else LIMIT          → 409 limit_reached
held_by_phone    + qty <= limit                 else PHONE_LIMIT    → 409 phone_limit_reached
stock > 0                                       else SOLD_OUT       → 409 sold_out
stock >= qty                                    else INSUFFICIENT   → 409 insufficient_stock
HINCRBY stock -qty; HINCRBY held:cust +qty; HINCRBY held:phone +qty
HSET res:{id} (sku, qty, cust, phone, state=R, exp=now+ttl); ZADD expiry exp id
```

Redis is single-threaded for commands and runs a Lua script as **one command**. While one buyer's script runs,
no other script can read or change the stock. So the check (`stock >= qty`) and the write (`HINCRBY -qty`) can never
be split by another buyer. No row lock, no retry loop, no `WATCH`.

**Interview angles for checkout:**

- **Two shoppers race for the last unit.** Both requests reach Redis; Redis runs the two scripts one after the
  other. The first sees `stock = 1`, takes it (`stock = 0`) and gets OK → 201. The second sees `stock = 0` and gets
  `SOLD_OUT` → 409 `sold_out` (stored against its key). Exactly one order is created. Proven with 300 threads for
  50 units in `InventoryIT.manyBuyersRacingForFewUnitsNeverOversell` and 60 HTTP shoppers for 20 units in
  `CheckoutRaceIT`.
- **Double click / retry (duplicates).** Three layers stop a second order: (1) the `idempotency_keys` primary key
  lets one request own the key; (2) the reservation id is derived from (customer, key), so even a request that gets
  past layer 1 (after a 60 s takeover) finds the same hold (`DUPLICATE`); (3) `orders.reservation_id` is UNIQUE.
  Proven by `CheckoutIT.aDoubleClickFiringTenRequestsAtOnceCreatesOneOrder` and
  `IdempotencyIT.manyRequestsRacingForOneKeyHaveExactlyOneOwner`.
- **One customer, many tabs/accounts.** The per-customer and per-phone counters are checked and incremented in the
  same script, so parallel requests can't each "see room" and all pass
  (`InventoryIT.oneCustomerHammeringCheckoutGetsOnlyTheLimit`, `InventoryIT.manyAccountsWithOnePhoneShareOneLimit`).
- **Locking used.** Redis: atomic Lua script (no lock). Postgres: unique constraints + `ON CONFLICT DO NOTHING`
  for the key and the order; `SELECT ... FOR UPDATE` on the order row while creating the payment
  (`OrderRepository.lock`), so two "pay" clicks can't create two gateway orders.
- **Transactions.** There is deliberately **no single big transaction** around checkout: Redis and Postgres can't
  share one. Instead each step is safe to repeat (idempotent) and every failure path cleans up: order insert fails →
  units released; process dies → hold expires and the reaper returns the units; key stays IN_PROGRESS → taken over
  after 60 s. `PaymentSessions.ensure` uses a short `TransactionTemplate` transaction only to hold the row lock while
  the gateway is called.
- **Redis down.** `InventoryService.callRedis` → 503 `inventory_unavailable` + `Retry-After: 2`; the key is released
  so the retry can do the work.
- **Postgres down.** Fails at the key claim, **before** any unit is taken → 503 `store_unavailable`.
- **Gateway down.** Order still created and reserved; `paymentError: "payment_unavailable"`; pay later via
  `/payment-session`.
- **Pod killed mid-checkout.** Key stays IN_PROGRESS → retries get 409 for 60 s → then one retry takes over, derives
  the same reservation id and finds the existing hold, so no extra units are taken
  (`IdempotencyIT.aCheckoutThatDiedMidFlightIsTakenOverAfterSixtySecondsAndTakesNoMoreUnits`).
- **Security.** Needs both the access token and the entry token; price comes from the server; the entry token is
  bound to customer + drop so it can't be shared.

### 5.5 Orders (`order/OrderController`)

All order endpoints use `OrderController.owned()`: load the order and check `order.customerId == token sub`.
Someone else's order returns **404** `order_not_found`, exactly like a missing one, so order ids can't be probed
(`CheckoutIT.ordersArePrivate`).

#### GET /api/orders — signed-in user

**Flow:** `OrderController.mine()` → `OrderRepository.forCustomer(customerId, 50)` (index `orders_customer_idx`) →
`OrderController.view()` → `OrderView.of()`. Your 50 newest orders.

#### GET /api/orders/{id} — owner only

**Flow:** `OrderController.one()` → `owned()` → `view(order, true)` → `PaymentRepository.forOrder()`.
Includes "how to pay" while the order is `PENDING_PAYMENT`, plus every payment seen for it (refunds included).

#### POST /api/orders/{id}/payment-session — owner only

Used when checkout couldn't reach the gateway. **Flow:** `OrderController.paymentSession()` → `PaymentSessions.ensure()`
→ `OrderRepository.lock()` (`SELECT ... FOR UPDATE`) → `PaymentGateway.createSession()` →
`OrderRepository.setGatewayOrder()`

1. Only a `PENDING_PAYMENT` order (else 409 `order_not_payable`).
2. Lock the order row, re-check `gateway_order_id` (another request may have set it while we waited), create the
   gateway order only if still empty.

- **Duplicates / concurrency:** two clicks → the second waits on the row lock, then sees the id already set and
  reuses it. `setGatewayOrder` is also conditional (`where gateway_order_id is null`) and `gateway_order_id` is
  UNIQUE. Stripe additionally gets `Idempotency-Key: checkout-session-<orderId>`.
- **Gateway down:** 503 `payment_unavailable`; the units stay reserved until the hold expires.

#### POST /api/orders/{id}/cancel — owner only

**Flow:** `OrderController.cancel()` → `InventoryService.release(drop, reservation, false)` (`release.lua`) →
`OrderRepository.cancel()`

1. Paid orders can't be cancelled here (409 `already_paid`).
2. Release the hold in Redis **first**. `release.lua` refuses a hold that a payment already confirmed (answers
   `CONFIRMED` → 409 "This order was just paid").
3. `update orders set status = 'CANCELLED' where id = ? and status = 'PENDING_PAYMENT'`.

- **Race: cancel vs payment.** Both go through Redis scripts on the same hold; whichever runs first wins. If the
  payment confirmed first, cancel says 409. If cancel released first, the payment finds the hold `MISSING` and is
  rescued or refunded (see webhooks). Never both.
- **Duplicates:** cancelling twice is harmless: the second release finds nothing and the conditional UPDATE matches
  0 rows (`CheckoutIT.cancellingGivesUnitsBackOnceAndPaidOrdersCantBeCancelledHere`,
  `InventoryConcurrencyIT.aShopperCancellingWhileTheReaperRunsGetsTheUnitsBackOnce`).

#### POST /api/orders/{id}/confirm — owner only (Razorpay checkout callback)

```http
POST /api/orders/{id}/confirm   {"paymentId":"pay_…","signature":"<hmac>"}
→ 200 order (PAID)   |   202 order (still confirming, webhook will finish)   |   400 invalid_signature
```

**Flow:** `OrderController.confirm()` → `PaymentGateway.verifyClientCallback()` → `PaymentGateway.fetchPayment()` →
`PaymentService.apply()` (inside `TransactionTemplate`) → `WebhookService.capture()` if needed

1. Verify Razorpay's signature (`HMAC(orderId|paymentId)`), proving the payment belongs to this order.
2. Ask the gateway for the payment: the **amount and status come from the gateway, never from the browser**.
3. Apply it through the same `PaymentService.apply()` the webhook uses.

- **Gateway unreachable:** answers 202 with the current order instead of an error; the webhook (or the reconciler)
  will finish the job.
- **Duplicates:** the webhook and this callback can carry the same payment at the same moment; `PaymentService.apply`
  locks the order row, so the second one sees `ALREADY_PAID` and changes nothing.

### 5.6 Payment webhooks (`payment/`)

#### POST /webhooks/{gateway} — public, but signature-checked (`razorpay`, `stripe`, `simulator`)

```http
POST /webhooks/razorpay   X-Razorpay-Signature: <hmac of raw body>
→ 200 {"eventId":"evt_…","status":"processed|duplicate|ignored","outcome":"PAID"}
→ 400 invalid_signature      → 503 (retry later: inventory rebuilding or DB down)
```

**Flow:** `WebhookController.receive()` → `WebhookService.handle()` → `PaymentGateway.parseWebhook()` (verify HMAC) →
[transaction] `PaymentRepository.firstDelivery()` (table `processed_webhooks`) → `PaymentService.apply()` →
`OrderRepository.lock()` → `PaymentRepository.upsert()` → `InventoryService.confirm()` (`confirm.lua`) →
`OrderRepository.markPaid()` → `OutboxRepository.add(ORDER_PAID)` [commit] → `WebhookService.capture()` if needed

1. The body is read as a **raw string** and the signature is checked over the exact bytes (Razorpay
   `X-Razorpay-Signature`; Stripe `Stripe-Signature` with a 5-minute timestamp tolerance against replays).
2. Events we don't act on → 200 `ignored` (so the gateway stops retrying).
3. In **one transaction**: insert `(gateway, event_id)` into `processed_webhooks` with `ON CONFLICT DO NOTHING`.
   0 rows → `duplicate`, stop. 1 row → apply the payment.
4. `PaymentService.apply()` decides what the payment means (the only place with these rules):

| Situation | What happens | Outcome |
|---|---|---|
| Captured, order PENDING_PAYMENT, hold still there | `confirm.lua` marks the hold paid; `markPaid`; `ORDER_PAID` into outbox | `PAID` |
| Captured, but the hold already expired/was cancelled | try `reserve.lua` again with the same reservation id ("rescue"); units left → `PAID`; none left → refund | `RESCUED` or `REFUNDING` |
| Captured, order already paid by another payment | the second payment is refunded | `REFUNDING` |
| Captured, amount or currency doesn't match | order goes to `REVIEW` (units kept, nothing shipped) | `REVIEW` |
| Captured, matches no order | refunded | `REFUNDING` |
| Authorized (Razorpay without auto-capture) | captured **after** the transaction (no HTTP call while holding row locks), only if we can still ship | `CAPTURE_NEEDED` |
| Failed | the error is stored on the order; it stays payable | `FAILURE_RECORDED` |

- **Duplicates (same event twice):** `processed_webhooks` primary key → second delivery is `duplicate`
  (`PaymentFlowIT.aWebhookDeliveredTwiceIsAppliedOnce`).
- **Same payment via different paths** (webhook + browser callback + reconciler): `SELECT ... FOR UPDATE` on the
  order row in `PaymentService.apply` makes them take turns; the later ones see `ALREADY_PAID`.
- **Out of order:** a late "failed" after "captured" never downgrades: `PaymentRepository.upsert` only moves the
  status forward, and refund states are never overwritten (`PaymentFlowIT.anOutOfOrderFailureAfterCaptureChangesNothing`).
- **Charge exactly once:** a second captured payment is refunded; `payments.markRefundPending` is a conditional
  UPDATE, so a duplicate event can't queue two refunds. The refund itself is done by the worker with an idempotency
  key (`refund-<paymentId>`).
- **Transactions / what rolls back:** the de-dup row, the payment row, the order status and the outbox event commit
  together. If anything throws (DB down, inventory REBUILDING → `retryLater()` 503), **all of it rolls back**,
  including the de-dup row, so the gateway's retry is processed normally
  (`PaymentFlowIT.whileInventoryIsRebuildingPaymentsAreRetriedLaterNotRefunded`).
- **Race: payment vs reaper on an expired hold.** Both are Lua scripts on the same hold. If `confirm.lua` runs first
  the hold becomes paid and `release.lua` answers `CONFIRMED`; if the reaper runs first the payment finds `MISSING`
  and is rescued or refunded. Never both (`InventoryConcurrencyIT.aLatePaymentAndTheReaperRacingForTheSameExpiredHoldNeverBothWin`).
- **Security:** forged signature → 400 (`PaymentFlowIT.forgedWebhooksAreRejected`).

### 5.7 Admin: drop operations (`drop/AdminDropController`) — role ADMIN

All admin endpoints need `ROLE_ADMIN` (`SecurityConfig`: `/api/admin/**` → `hasRole("ADMIN")`). A CUSTOMER token
gets **403**, no token **401**. Admins are the emails listed in `ADMIN_EMAILS`.

#### POST /api/admin/drops — create a drop (DRAFT)

```http
POST /api/admin/drops
{"slug":"midnight-runner","name":"Midnight Runner","queueOpensAt":"…","opensAt":"…","closesAt":"…",
 "perCustomerLimit":2,"admitPerSecond":200,"reservationTtlSeconds":600,
 "skus":[{"code":"MR-UK8","name":"UK 8","priceMinor":1299900,"currency":"INR","initialStock":50}]}
→ 201 {"id":"…","slug":"midnight-runner","status":"DRAFT"}
```

**Flow:** `AdminDropController.create()` → `DropAdminService.create()` → `DropRepository.insert()` (tables `drops`, `skus`)

1. Bean Validation on every field (slug pattern, limit 1-10, TTL 30-3600 s, 1-50 SKUs...).
2. Times must be in order; SKU codes must be unique within the drop.
3. Defaults: currency INR, TTL 600 s, expected peak 500 rps.

- **Duplicates:** `drops.slug` is UNIQUE → a second create with the same slug is 409 `slug_taken`, even if two
  admins press create at the same moment. `skus (drop_id, code)` is UNIQUE too.
- **Validation in two places:** the controller (annotations) and the database (`check` constraints), so bad data
  can't get in through another path.

#### POST /api/admin/drops/{id}/arm — load stock into Redis and freeze the drop

**Flow:** `AdminDropController.arm()` → `DropAdminService.arm()` → `InventoryService.arm()` (`arm.lua`) →
`DropRepository.transition(id, "DRAFT", "ARMED")` → `DropCatalog.evict()`

1. Refuse SETTLED or already-closed drops, and drops with no SKUs.
2. DRAFT → `arm.lua` loads stock (only if the drop isn't already in Redis) → status ARMED.
3. Already ARMED but Redis has lost it (`state` = MISSING) → `InventoryRebuilder.rebuild()` from the order log.

- **Duplicates / concurrency:** `arm.lua` **never overwrites** existing stock, and `transition()` is a conditional
  UPDATE (`where status = 'DRAFT'`). Pressing "arm" twice, or two admins at once, can't reset live stock
  (`InventoryIT.armingAgainNeverResetsLiveStock`).

#### POST /api/admin/drops/{id}/rebuild-inventory — rebuild Redis from Postgres

**Flow:** `AdminDropController.rebuild()` → `InventoryRebuilder.rebuild()` → `Locks.tryTransactionLock("rebuild:<id>")` →
`OrderRepository.holdings()` → many Redis writes → state READY

1. Take a Postgres advisory lock for this drop (only one rebuild at a time across all pods; others return at once).
2. Set the drop's Redis state to `REBUILDING`: every Lua script now answers `NOT_READY`, so checkouts get 503 and
   payment webhooks roll back and are retried. Nothing is sold against half-written data.
3. Read every order still holding stock (PAID, FULFILLED, REVIEW, or PENDING_PAYMENT with `reserved_until > now`).
4. Stock = initial stock − units held; per-customer and per-phone counters = sums of their orders; recreate each
   hold (`R` unpaid, `C` paid) and put unpaid ones back into the expiry set.
5. Set state back to `READY`.

- **What can be lost:** holds that existed only in Redis (a checkout that crashed before writing its order). They
  are dropped, which only **returns** units to stock, never oversells.
- **Proof:** `ReaperAndRebuildIT.whenRedisLosesADropItIsRebuiltFromTheOrderLogAndLimitsStillHold`.

#### GET /api/admin/drops/{id}/queue · POST .../admissions/pause · POST .../admissions/resume

**Flow:** `AdminDropController.queue()/pause()/resume()` → `WaitingRoomService.stats()/pause()/resume()` → Redis
(`q:seq`, `q:admitted`, `q:paused`). Pause sets a flag that `admit.lua` checks, so nobody new is admitted until
resumed (`WaitingRoomIT.pausedAdmissionsLetNobodyThrough`). Useful if checkout or the gateway is struggling.

#### GET /api/admin/drops/{id}/audit — prove nothing went wrong

**Flow:** `AdminDropController.audit()` → `AuditService.audit()` → SQL over `orders` and `payments` + Redis stock

Checks, per drop: no SKU sold more than it had; no customer or phone over the limit; no order with more than one
captured payment; no captured payment without a paid order; Redis stock never shows more than "initial − held".
`ok: true` only if all pass. The CI load test fails if the audit fails (`AdminAndScalingIT.theAuditCatchesAnOversell`).

### 5.8 Internal, dev and health endpoints

| Endpoint | Who | Flow / purpose |
|---|---|---|
| `GET /internal/scaling` | KEDA inside the cluster (ingress doesn't route `/internal`) | `ScalingController.scaling()`: finds the busiest drop that opens within 15 min or is live, returns `checkoutReplicas = ceil(expectedPeakRps / rpsPerPod)` clamped to min/max. Pods are warm **before** the crowd arrives (`AdminAndScalingIT.checkoutPodsArePreScaledBeforeADropAndOnlyThen`) |
| `POST /dev/customers/bulk` | `dev` profile only | `DevController.bulk()`: creates N load-test shoppers and returns tokens |
| `POST /dev/drops/demo` | `dev` profile only | `DevController.demo()`: creates and arms a demo drop |
| `POST /dev/simulator/pay` | `dev` profile only | `DevController.pay()`: "pays" through `SimulatorGateway`, which sends a properly signed webhook through the normal `WebhookService.handle()`; can simulate a lost (`deliver=false`) or duplicate webhook |
| `GET /actuator/health`, `/info`, `/prometheus` | public | Kubernetes probes and metrics |

`DevController` has `@Profile("dev")`: in any other profile the bean doesn't exist, so `/dev/**` returns 404 even
though `SecurityConfig` permits the path.

### 5.9 Background jobs (no endpoint, but each is a functionality)

All jobs except the worker run in the API pods with `@Scheduled`, wrapped in `Locks.asLeader(name, ...)`: each round
starts a transaction and calls `pg_try_advisory_xact_lock(hashtext('leader:<name>'))`. Only one pod gets it; the
others skip that round. The lock is released when the transaction ends, so a crashed pod can't leave it stuck.

| Job (class) | Every | What it does | Duplicates / races / failure |
|---|---|---|---|
| `ReservationReaper.reap()` | 1 s | **Pass 1** `releaseExpiredHolds`: reads due ids from `sc:{drop}:expiry` (ZRANGEBYSCORE 0..now), calls `release.lua` in "expire" mode, then `OrderRepository.expire()`. **Pass 2** `releaseOverdueOrdersFromDatabase`: PENDING_PAYMENT orders whose hold ended over 2 min ago (partial index `orders_expiring_idx`), in case Redis lost the expiry entry | `release.lua` re-checks "still unpaid and really expired" atomically, so a just-confirmed hold is never released; `expire()` is conditional (`where status = 'PENDING_PAYMENT'`); safe to run twice (`ReaperAndRebuildIT`) |
| `AdmissionTicker.tick()` | 1 s | for every LIVE drop, `WaitingRoomService.admitNext()` → `admit.lua` moves "admitted up to N" by `admitPerSecond` | one leader, so the rate is exact; admits nobody while paused, before opening, or while everything is sold/held |
| `PaymentReconciler.reconcile()` | 30 s | claims up to 50 orders (pending > 2 min, or expired/cancelled in the last 24 h), stamps `reconciled_at` under the leader lock, then **outside** the lock asks the gateway `paymentsFor(gatewayOrderId)` and runs each through `PaymentService.apply()` | catches lost webhooks (`PaymentFlowIT.aLostWebhookIsFoundByTheReconciler`); applying news twice is harmless (`ALREADY_PAID`); gateway down → logged, retried next round |
| `OutboxRelay.relay()` | 250 ms | reads up to 50 unpublished `outbox` rows in id order and sends each to SQS FIFO with `messageGroupId` = order id and `messageDeduplicationId` = event id; then `published_at = now()` | crash after send but before marking → resent with the same dedup id, SQS drops the copy (and the worker de-duplicates anyway); one failed event blocks later events of the **same order** only; retries with exponential backoff up to 5 min (`OutboxRepository.failed`) |
| `Housekeeping.purge()` | 1 h | deletes idempotency keys older than 24 h | after that a reused key is a new request |
| `FulfilmentWorker` (worker profile) | long poll 20 s | `process()` → `FulfilmentHandler.handle()`; deletes the SQS message only after success | see below |

**Worker: `FulfilmentHandler.handle(envelope)`** — in one transaction:
1. `insert into processed_messages (event_id) ... on conflict do nothing`; 0 rows → already handled, skip.
2. `ORDER_PAID` → `orderPaid()`: `InvoiceService.issue()` (one per order; gapless number from
   `invoice_counters` via `UPDATE ... RETURNING`, which row-locks the counter so two workers can't take the same
   number), confirmation email once (`notifications` PK `(order_id, kind)`), warehouse shipment with
   `Idempotency-Key: order-<id>`, then `OrderRepository.fulfilled()`.
3. `REFUND_REQUESTED` → `refund()`: gateway refund with idempotency key `refund-<paymentId>`,
   `PaymentRepository.markRefunded()`, refund email once.

If any step throws, the transaction (including the `processed_messages` row) rolls back, the message is not deleted,
SQS redelivers it after the visibility timeout, and after `maxReceiveCount` it goes to the dead-letter queue (an
alarm fires). SQS FIFO won't hand out the next message of the same order until this one is deleted, so one order's
events are processed in order. Proof: `FulfilmentIT.aRedeliveredEventIsHandledOnce`,
`FulfilmentIT.invoiceNumbersAreGaplessAndOnePerOrder`.

---

## 6. Cross-cutting concerns

**Security flow.** `Authorization: Bearer <jwt>` → Spring Security's resource-server filter verifies the HS256
signature (`TokenService.decoder()`), issuer `swiftcart`, expiry and `typ = access`. The `role` claim becomes
`ROLE_CUSTOMER` / `ROLE_ADMIN` (`SecurityConfig.roles()`). Then URL rules decide: public, authenticated, or ADMIN.
401 vs 403 bodies are written by the `authenticationEntryPoint` and `accessDeniedHandler` in `SecurityConfig`.
CSRF is off because there are no cookies at the API (the storefront converts its httpOnly cookie into a bearer
token server-side). Entry tokens use a **different key** and `typ = entry`, so neither token passes for the other
(`TokenSecurityTest`). Ownership checks (orders) return 404 for other people's data.

**Error handling.** Business errors are thrown as `ApiException(status, code, detail)` with optional extras
(`limit`, `available`, `Retry-After`). `ApiExceptionHandler` turns them, validation errors, malformed JSON,
missing headers and data-store outages into `application/problem+json` with a stable `code` the storefront can
switch on.

**Caching.** CloudFront: drop pages 30 s, live stock 1 s, personal responses `no-store`. In the API:
`DropCatalog` (5 s per pod, evicted by admin actions). No cache for stock or orders: Redis *is* the live store,
not a cache of Postgres.

**Rate limiting / overload.** The waiting room is the main throttle (checkout only sees `admitPerSecond` new
shoppers per second). Login brute-force: `LoginThrottle`. Per-IP limits and bot control: AWS WAF (Terraform).

**Concurrency tools used, in one table.**

| Tool | Where | Protects |
|---|---|---|
| Redis Lua script (atomic) | `reserve/confirm/release/arm/join/admit.lua` | stock, limits, holds, tickets |
| Unique constraint + `ON CONFLICT DO NOTHING` | `idempotency_keys`, `orders.reservation_id`, `processed_webhooks`, `processed_messages`, `notifications`, `invoices.order_id` | duplicates |
| Conditional UPDATE (`where status = ...`) | `OrderRepository`, `DropRepository.transition`, `PaymentRepository.markRefundPending`, `IdempotencyService.takeOverAbandonedKey` | state machines (optimistic concurrency in SQL) |
| Pessimistic row lock `SELECT ... FOR UPDATE` | `OrderRepository.lock` (payments, payment sessions) | one payment decision per order at a time |
| Row lock via `UPDATE ... RETURNING` | `InvoiceService.issue` | gapless invoice numbers |
| Postgres advisory lock | `Locks.asLeader`, `InventoryRebuilder` | one job runner / one rebuild at a time |

**Transactions.** `TransactionTemplate` is used where a transaction must wrap a specific block (webhooks, payment
sessions, jobs, worker). `PaymentService.apply` and `InvoiceService.issue` are
`@Transactional(propagation = MANDATORY)`: they refuse to run without the caller's transaction, so nobody can call
them outside one by mistake. HTTP calls to gateways are kept **outside** transactions holding locks where possible
(capture, reconciler), except `PaymentSessions.ensure`, which holds the order lock on purpose to avoid two gateway
orders.

**Logging and audit.** Structured logs with trace/span ids; every webhook logs its event id, status and outcome;
the worker puts `event_id` in the MDC. `AuditService` is the business-level audit. Metrics via Micrometer at
`/actuator/prometheus` (request latency SLO buckets 50 ms … 1 s).

**Config.** Everything in `application.yml` with environment-variable overrides, bound to the typed record
`SwiftcartProperties`, which validates the token secrets at startup. Important defaults: access token 2 h, entry
token 10 min, 5 failed logins → 15 min lockout, pending payment re-checked after 2 min, late payments considered
for 24 h, pre-scaling lead 15 min.

---

## 7. How to run and how to test

### Run locally

Needs Docker, plus `curl` and `jq` for the scripts.

```bash
docker compose -f deploy/docker-compose.yml up --build
# storefront http://localhost:3000 · API http://localhost:8080

scripts/demo.sh              # every edge case, step by step
scripts/storefront-smoke.sh  # the storefront end to end
scripts/loadtest.sh          # 1,500 shoppers, 300 pairs, then the audit

curl -X POST "localhost:8080/dev/drops/demo?slug=midnight-runner&stock=5"
# open http://localhost:3000/drops/midnight-runner, register, join the line, buy, "pay"
```

Locally, payments go through the built-in **simulator** (Razorpay-format signed webhooks through the normal webhook
path) and the warehouse is a WireMock stub. Admin endpoints need an account in `ADMIN_EMAILS`
(`admin@swiftcart.local` locally). For real gateways in test mode set `PAYMENT_GATEWAY=razorpay` with
`RAZORPAY_KEY_ID`, `RAZORPAY_KEY_SECRET`, `RAZORPAY_WEBHOOK_SECRET` (or `stripe` with `STRIPE_SECRET_KEY`,
`STRIPE_WEBHOOK_SECRET`) and point the gateway's webhook at `/webhooks/{gateway}`.

### Test

```bash
cd api && mvn verify      # unit tests + Testcontainers integration tests (Postgres, Redis, LocalStack SQS, WireMock)
```

JaCoCo merges unit and integration coverage into `api/target/site/jacoco-merged/index.html`.

| Claim | Test class (method) |
|---|---|
| Never oversells | `InventoryIT.manyBuyersRacingForFewUnitsNeverOversell` (300 threads, 50 units), `InventoryConcurrencyIT.unitsAreConservedAndStockNeverDipsBelowZeroUnderAMixedRace`, `CheckoutRaceIT` (HTTP + DB) |
| Per-customer and per-phone limit | `InventoryIT.oneCustomerHammeringCheckoutGetsOnlyTheLimit`, `InventoryIT.manyAccountsWithOnePhoneShareOneLimit`, `CheckoutIT.theLimitCountsAcrossOrdersAndAcrossAccountsSharingAPhone`, `PhonesTest` |
| Double click = one order | `CheckoutIT.aDoubleClickFiringTenRequestsAtOnceCreatesOneOrder`, `CheckoutIT.aRetryWithTheSameKeyReturnsTheSameOrderAndTakesNothingMore`, `InventoryConcurrencyIT.theSameReservationFiredFromManyThreadsAtOnceTakesUnitsOnce` |
| Idempotency key rules (422, 409, takeover, per customer) | `IdempotencyIT` (4 tests), `CheckoutIT.reusingAKeyForADifferentRequestIsRejected` |
| Failure cleanup in checkout | `CheckoutServiceTest.whenTheOrderWriteFailsTheUnitsAreReleasedAtOnce`, `ifTheReleaseFailsTooTheShopperStillGetsARetryableAnswer` |
| Server-side pricing | `CheckoutIT.theServerPricesTheOrderWhateverTheClientSends`, `CheckoutServiceTest.anAmountThatWouldOverflowIsRefusedInsteadOfWrappingAround` |
| Waiting room fair and unskippable | `WaitingRoomIT` (7 tests, incl. `checkoutRefusesShoppersWhoSkippedTheLine`) |
| Charged exactly once | `PaymentFlowIT.aWebhookDeliveredTwiceIsAppliedOnce`, `aSecondPaymentForAPaidOrderIsRefunded`, `anOutOfOrderFailureAfterCaptureChangesNothing` |
| Late / lost payments | `PaymentFlowIT.aLatePaymentIsRescuedWhileUnitsRemain`, `aLatePaymentForUnitsSomeoneElseBoughtIsRefundedNotOversold`, `aLostWebhookIsFoundByTheReconciler` |
| Payment vs reaper race | `InventoryConcurrencyIT.aLatePaymentAndTheReaperRacingForTheSameExpiredHoldNeverBothWin` |
| Holds expire; DB safety net | `ReaperAndRebuildIT.unpaidHoldsExpireAndTheirUnitsGoBackOnSale`, `theDatabaseSafetyNetReleasesHoldsRedisForgotToExpire` |
| Survives Redis data loss | `ReaperAndRebuildIT.whenRedisLosesADropItIsRebuiltFromTheOrderLogAndLimitsStillHold` |
| Webhook signatures | `PaymentFlowIT.forgedWebhooksAreRejected`, `RazorpayGatewayTest`, `StripeGatewayTest` |
| Fulfilment once, invoices gapless | `FulfilmentIT` (5 tests) |
| Auth: 401 vs 403, lockout, timing | `AuthIT` (7), `TokenSecurityTest` (10) |
| DB down → 503 not 500 | `ApiExceptionHandlerTest` |
| Admin, audit, pre-scaling | `AdminAndScalingIT` (4) |
| Production wiring: API pod (default profile, real Razorpay/Stripe gateways, job timers on) and worker pod (`worker` profile) both start | `ProductionWiringIT` (2) |
| A worker started without `FULFILMENT_QUEUE_URL` fails at startup instead of polling nothing | `FulfilmentWorkerTest` |

CI (`.github/workflows/ci.yml`) also boots the whole stack with Docker Compose, runs `demo.sh`,
`storefront-smoke.sh` and the k6 load test (1,500 shoppers after 300 pairs), then audits the drop: every run sells
exactly 300 of 300 with no one over the limit and no one charged twice. The load-test numbers come from one shared
CI runner, so the point is the audit, not the throughput.

---

## 8. Not implemented / known limits

- **Not deployed.** The AWS infrastructure is written and validated (`terraform validate`, kubeconform) but has not
  been applied to a live account; there is no public deployment.
- **Payments were not tested against live accounts.** Gateways are tested with WireMock and the simulator, based on
  their documented APIs.
- **No distributed transaction between Redis and Postgres.** Consistency comes from idempotent steps, cleanup on
  failure, hold expiry and the rebuild. A hold that existed only in Redis is lost on rebuild (only ever returns units).
- **One hot drop is bounded by one Redis shard** (all its keys share a hash tag so scripts stay atomic). The waiting
  room keeps traffic well below that; different drops spread across shards.
- **A client that sends a new Idempotency-Key for the same click gets a second hold** (bounded by the per-customer
  limit). The key is the client's contract.
- **Login lockout fails open when Redis is down** (a deliberate choice: availability over brute-force protection
  for that window; the WAF still applies).
- **No refresh tokens / logout list.** Access tokens are short-lived (2 h) and stateless.
- **Orders in REVIEW need a human**; there is no admin endpoint to resolve them yet.

---

## Algorithms used

Every row names the real class and method that runs it (grep the name to jump there). Java is under `api/src/main/java/dev/mahindra/swiftcart`, Lua under `api/src/main/resources/scripts`.

| Algorithm / technique | Where (class.method) | Why this one | Alternatives, best to worst for this case | Complexity |
|---|---|---|---|---|
| Atomic stock reservation in one Redis Lua script (check stock + per-customer and per-phone limits + `HINCRBY -qty` + `ZADD` expiry) | `InventoryService.reserve` running `reserve.lua`, called from `CheckoutService.checkout` | Redis runs a script alone, so thousands of buyers can never oversell; no DB row lock on the hot SKU | Lua in Redis > `SELECT ... FOR UPDATE` on the stock row (one hot row, slow under a drop) > optimistic `@Version` retry (retry storm) > check-then-decrement (oversell) | O(log n) for the ZADD, O(1) otherwise |
| FIFO virtual waiting room: ticket = `INCR` sequence, one ticket per customer, admit by ticket number | `WaitingRoomService.join` (`join.lua`), `WaitingRoomService.admitNext` (`admit.lua`), `AdmissionTicker.tick` | Fair first-come order; rejoining keeps your place | Counter tickets > sorted set by arrival time (same idea, more memory) > no queue (thundering herd on checkout) | O(1) per join/admit |
| Signed entry token (HMAC-SHA256 JWT with short TTL) to pass the queue | `EntryTokenService.issue`, `EntryTokenService.verify` | Checkout checks the token without a Redis call; expiry and drop id stop reuse elsewhere (401 vs 403) | Signed token > Redis lookup per request (extra hop) > trust the client (bypass the queue) | O(token size) |
| Reservation expiry: sorted set scored by expiry time, reaper reads due ids; release re-checks atomically | `InventoryService.due` (`ZRANGEBYSCORE`), `ReservationReaper.reap` / `releaseExpiredHolds`, `InventoryService.release` (`release.lua`) | Unpaid holds return stock on time; the re-check in Lua means a payment landing at the same moment is not undone | ZSET + reaper > Redis key expiry events (not reliable delivery) > DB scan of all orders (slow) | O(log n + k) per sweep |
| Deterministic reservation id `UUID.nameUUIDFromBytes(customer:key)` (UUID v3) | `CheckoutService.reservationId` | A retried checkout maps to the same reservation, so Lua sees a DUPLICATE instead of taking stock twice | Name-based UUID > random UUID per attempt (double hold on retry) | O(1) |
| Idempotency-Key table: claim with `INSERT ... ON CONFLICT DO NOTHING`, request hash check, take over abandoned keys after 60 s | `IdempotencyService.begin`, `IdempotencyService.tryClaimKey`, `IdempotencyService.answerForExistingKey`, `IdempotencyService.takeOverAbandonedKey`, `IdempotencyService.complete` | Exactly one request owns a key; retries get the stored response; a crashed owner does not block the key forever | DB claim + stored response > Redis `SET NX` (lost on Redis loss) > no key (double orders) | O(log n) |
| Insert-or-get order by unique `reservation_id` | `OrderRepository.insertOrGet` (`on conflict (reservation_id) do nothing`) | One order per reservation even if two requests race | Unique key > check-then-insert (race) | O(log n) |
| Pessimistic row lock on the order during payment apply | `OrderRepository.lock` used in `PaymentService.apply` | Webhook, browser callback and reconciler can arrive together; they run one at a time | Row lock > optimistic retry > none (double capture or refund) | O(1) |
| Webhook dedup on `(gateway, event_id)` with ON CONFLICT | `WebhookService.handle` | Gateways retry; only the first delivery does work | Unique event id > processing every delivery | O(log n) |
| HMAC-SHA256 webhook signature with constant-time compare | `Hmac.sha256Hex`, `Hmac.equal` (`MessageDigest.isEqual`), used by `StripeGateway` / `RazorpayGateway` | Proves the gateway sent it, no timing leak | HMAC > IP allow-list > shared header token | O(payload size) |
| Transactional outbox with exponential backoff (2^attempts s, capped at 300 s) | `OutboxRepository.add`, `OutboxRepository.due`, `OutboxRepository.failed`, `OutboxRelay.relay` | Order change and event commit together; a sick queue is retried slower, not hammered | Outbox + exp backoff > fixed retry (hammers) > dual write (lost events) | O(batch) |
| SQS FIFO, `MessageGroupId` = order id, dedup id = event id | `OutboxRelay.relay` | One order's events stay in order; duplicates dropped by SQS | FIFO per order > standard queue (no order) > one group (no parallelism) | O(1) |
| Idempotent consumer: `processed_messages` insert ON CONFLICT in the same transaction as the effects; one email per kind per order | `FulfilmentHandler.handle`, `FulfilmentHandler.once` | At-least-once delivery, effectively-once effects | Dedup table in the same TX > dedup after effects (double email on crash) | O(log n) |
| Leader-only jobs by Postgres advisory lock (`pg_try_advisory_xact_lock(hashtext(name))`) | `Locks.tryTransactionLock`, `Locks.asLeader` used by `ReservationReaper`, `OutboxRelay`, `PaymentReconciler`, `AdmissionTicker`, `Housekeeping`, `InventoryRebuilder` | Only one pod runs each sweep; lock frees itself at commit, even if the pod dies | Advisory lock > ShedLock table (extra table) > Redis lock (needs fencing) > every pod runs it (double work) | O(1) |
| Reconciliation sweep for stuck payments | `PaymentReconciler.reconcile` | Webhooks can be lost; the sweep asks the gateway and fixes the order | Sweep + webhooks > webhooks only (stuck orders) | O(k) per sweep |
| Login throttle: Redis counter with lockout TTL; fails open if Redis is down | `LoginThrottle.failed`, `LoginThrottle.lockedForSeconds`, `LoginThrottle.succeeded` | Slows password guessing across all pods | Redis counter > in-memory per pod (limit x pods) > nothing | O(1) |
| BCrypt passwords, with a dummy hash check for unknown emails | `AuthController` (`BCryptPasswordEncoder`, `DUMMY_HASH`) | Same work for unknown and known emails, so timing does not reveal which accounts exist | BCrypt + dummy check > BCrypt only (user enumeration by timing) > SHA-256 (too fast) | ~2^cost per check |
| HS256 access tokens with random `jti` (`UUID.randomUUID`) | `TokenService.issue` | One service signs and verifies | HS256 > RS256 (many verifiers) > server sessions | O(token size) |

Concepts explained in depth: ARGOD2213/system-design (private), docs/05-resilience.md, docs/12-concurrency-and-locking.md, docs/13-idempotency.md, docs/14-distributed-transactions.md, docs/15-messaging-and-queues.md, docs/17-unique-ids.md

## 9. Deploy to AWS

Infrastructure is Terraform in [`infra/terraform`](infra/terraform); workloads are Kustomize in [`k8s`](k8s),
synced by Argo CD.

| Terraform creates | Notes |
|---|---|
| VPC across 3 AZs | public (ALB, NAT), private (EKS), isolated database and cache subnets; S3 gateway endpoint |
| EKS + managed nodes | IRSA for the API, worker, KEDA, External Secrets and the LB controller |
| Aurora PostgreSQL 16 (Serverless v2) | writer + reader, TLS forced, KMS, backups |
| ElastiCache Redis 7 | `maxmemory-policy noeviction` (stock must never be evicted), Multi-AZ failover, TLS + AUTH |
| SQS FIFO fulfilment queue + DLQ | redrive, alarm when the DLQ isn't empty |
| CloudFront + S3 | static assets via OAC; cache policy that honours ISR |
| AWS WAF ×2 | on CloudFront: Bot Control, common rules, per-IP line-join limit, flood guard. On the ALB: only requests with CloudFront's secret header |
| Secrets Manager | DB password, JWT and entry-token keys; gateway secrets added by you |

```bash
cd infra/terraform
cp backend.hcl.example backend.hcl && cp example.tfvars prod.tfvars   # edit both
terraform init -backend-config=backend.hcl
terraform apply -var-file=prod.tfvars
```

Then install the cluster add-ons (AWS Load Balancer Controller, KEDA, External Secrets, Argo CD), run
`infra/scripts/bootstrap-db.sh`, add the gateway keys to the app secret, fill the placeholders in `k8s/base` from the
Terraform outputs and `kubectl apply -f argocd/application.yaml`. The design decisions are recorded in
[docs/adr](docs/adr); short interview answers are in [docs/INTERVIEW-NOTES.md](docs/INTERVIEW-NOTES.md).

---

Built by **Chintala Mahindra** · [portfolio](https://main-hub-mu.vercel.app)
