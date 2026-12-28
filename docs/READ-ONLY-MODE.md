# Read-Only Mode: Operator Guide

`read_only_mode` runs a SuperTokens core that never writes to its database, so that it can be pointed at a read
replica and keep session refresh working while the primary database cannot take writes. It is a separate core
process, not a mode for the read-write cores: those keep serving everything else and keep writing when they can.

This guide is for the operators who deploy and run such a core. It states what Core guarantees, what it
deliberately leaves to the deployment, and what to do when traffic goes to the read-only core and comes back.

## What it is and what it serves

Set `read_only_mode: true` in the base configuration (`READ_ONLY_MODE=true` in the environment) and point the core
at a read replica. The mode is read once at start and does not change while the process runs.

A core in read-only mode:

- Initialises its storage with `StorageInitMode.READ_ONLY`. The PostgreSQL plugin creates only the connection pool;
  its connections run with `SET SESSION CHARACTERISTICS AS TRANSACTION ISOLATION LEVEL READ COMMITTED, READ ONLY`,
  so the database refuses writes even if the core is pointed at a primary by mistake.
- Creates no schema, tenant, certificate or signing key, and listens for no cache invalidation notifications (a
  replica does not allow `LISTEN`). It runs one job only, `SyncCoreConfigWithDb`, every 5 seconds: it reloads apps,
  tenants and their settings, and re-reads the signing keys the core caches.
- Refuses to start when no storage plugin is configured (it would use an empty in-memory database), when the
  storage is not SQL, when the storage does not support `READ_ONLY`, or when the database it is configured with
  cannot be read, or has no refresh token signing key or no access token dynamic signing key. It does start
  when the read-only-mode signing key or the JWT static signing keys are missing; a missing read-only-mode key is
  logged at startup, and refreshes that need either answer 503 until a read-write core has created the key and
  the job has read it, within about 25 seconds (for the read-only-mode key also once its publication delay is
  over).
- Serves only these APIs:
  - `POST /recipe/session/refresh`
  - `GET /.well-known/jwks.json`
  - `GET /apiversion` (the website and API domains are not saved)
  - `/hello` (GET, POST, PUT, DELETE)
  - `GET /livez`
  - `GET /readyz`
  - `GET /global-request-stats`
- Answers every other API with `503` and `Retry-After: 30`, after the API-key check and before the concurrency
  cap and any database work. This includes `/recipe/session/verify`, `/recipe/session/remove`, sign-in and sign-up,
  user and role management, passkeys, TOTP, user id mapping and `/recipe/jwt/jwks`.

### What a refresh does

A refresh on a read-only core checks the refresh token against the session as the database has it and mints a new
access token. It writes nothing.

- Exactly one database read: `SessionSQLStorage.getSessionInfo`, in a `REPEATABLE READ, READ ONLY` transaction
  that takes no row lock. It resolves the user id the way a read-write refresh does (the primary user's for a
  linked login method).
- Nothing else on the path reads the database or takes a lock for a key. The refresh token key, the static keys,
  the ordinary dynamic keys and the read-only-mode key are read before the core serves. The job then re-reads the
  dynamic keys while a rotation is due, a static key that was missing, and the read-only-mode key once a minute
  (the refresh token key and the static keys do not change otherwise). A key that is not in memory answers `503`
  with `Retry-After: 5`.
- The refresh needs only the key of the token format it mints: a static-key session needs the static JWT signing
  key, a dynamic JWT session needs only the read-only-mode signing key, and the two oldest access token formats
  need the ordinary dynamic key.
- The minted access token carries `stDegraded: {"v": 1}` next to the session payload. Its issue time is the
  standard `iat` claim. It lives at most `read_only_mode_access_token_validity_seconds` (default 1800), never
  longer than the session, never longer than the session's `access_token_validity`, and no longer than a
  `accessTokenValidity` the caller asked for. Expiry is floored to whole seconds; a session that ends within the
  current second answers `503` with `Retry-After: 1` rather than mint an already expired token.
- By default the refresh token is returned unchanged. With anti-CSRF, the anti-CSRF token embedded in it is
  returned, or a fresh one when the refresh token carries none (it is then only in the access token; nothing is
  stored).
- `read_only_mode_returns_refresh_token` (default `true`) changes the response shape. With `false` the response
  has no `refreshToken` and no `antiCsrfToken`, unless the anti-CSRF token is that fresh one. It is for backends
  whose SDK leaves the client's credentials alone when a refresh response carries none; the first-party SDKs need
  the field (Go v0.26.1 writes an empty token without it, Node and Python fail), so the default keeps it.
- `stDegraded` is a reserved claim in every mode. Core strips it from application payloads on create, update and
  regenerate, and treats one already stored by an application as the marker in the token while leaving the
  stored row untouched. Applications using that claim name should rename it.

## Prerequisites and rollout before any traffic goes to a standby

1. Deploy the new versions together: plugin interface 11.5, PostgreSQL plugin 10.5, Core 12.7. Only a storage
   plugin that implements `StorageInitMode.READ_ONLY` and `SessionSQLStorage.getSessionInfo` works; the core
   refuses to start on one that does not.
2. Start a read-write core of the new version once on the database the standby will read. It creates the
   read-only-mode signing key once per SQL app (`key_value`, name `read_only_mode_access_token_signing_key`) and
   publishes it in `/.well-known/jwks.json` and `/recipe/jwt/jwks`. Check that the row exists before going on.
3. Update every verifier of access tokens: every core that verifies tokens, and every verifier that takes its
   JWKS from the core. An older core does not know the `d-ro-…` key and rejects tokens signed with it. SDKs accept
   any dynamic key id that starts with `d-` and verify it against the JWKS.
4. Wait eleven minutes after a key is created or replaced before a read-only core signs with it: one publisher
   polling interval (60 seconds) plus one JWKS cache lifetime (600 seconds). The wait is measured from the stored
   creation time, so restarting the standby neither skips nor restarts it. A nearer dynamic rotation shortens the
   cache lifetime of an answer. Before routing traffic, confirm that every verifier has the key; old caches and
   lagging replicas can take longer than eleven minutes.
5. Have a streaming replica of that database that is replaying, with the schema and tenants already present.
   Monitor replica lag: a session or a connection URI domain written on the primary but not yet on the replica
   answers `503` with `Retry-After: 1` or `5` (a safe retry, not a rejection), but the same lag also delays
   revocations and rotations, which the standby does not apply itself.
6. For static sessions, make sure the JWT static signing key for the app's algorithm exists in the database. A
   read-write core creates it when first needed; a read-only core cannot, so a static-key refresh answers `503`
   with `Retry-After: 5` until it is there and the job has read it, within about 25 seconds.
7. Set the standby's configuration: `read_only_mode`, connection settings for the replica,
   `read_only_mode_access_token_validity_seconds`, `read_only_mode_returns_refresh_token`,
   `postgresql_read_only_session_timeout_ms`, the HTTP pool and concurrency cap settings, and `admin_port` if you
   use the admin connector. Apps and tenants on databases of their own are reached at the connection settings
   stored in the database itself, not at the standby's connection settings; the core logs which they are at
   startup. For such an app to be read from a replica too, the stored address has to be one. Its connections
   refuse writes wherever they go.

## Operating a standby

### Health and readiness

- `GET /livez`: the process is alive and can schedule a request thread. No database access, no shared lock.
  `ADMIN_ONLY` scope: on the admin connector only when `admin_port` is set; otherwise served on the main port.
- `GET /hello`: the database can be read; it reads one `key_value` entry from the app's storage. Answers
  `200 Hello`, `503 Retry-After: 1` when the database cannot be read, and `503 Retry-After: 5` for an app or
  tenant not loaded yet. A database that cannot be read is logged at most once every 10 seconds.
  `ADMIN_PREFERRED`: served on both ports.
- `GET /readyz`: routing readiness. It is ready when the refresh token key is cached, the read-only-mode signing
  key can be signed with now, and the key caches are loaded with a dynamic key that can still verify tokens
  (the JWKS is served from them): `200 {"status":"READY"}`. Otherwise it answers
  `503` with `Retry-After: 5`. A core that is not in read-only mode answers `200 OK`. Route traffic only to
  instances that answer READY. `ADMIN_PREFERRED`, like `/hello`: a probe moves from one to the other without
  changing the port. It reads memory only, so the data plane pays nothing for it.
- `GET /global-request-stats`: process-global request counts kept in memory, by status class (`2xx`, `4xx`,
  `5xx`, `total`, `since`). It reads nothing. `ADMIN_ONLY` scope. Own credential: `supertokens_saas_secret` when
  set, else the base `api_keys`; open when neither is configured. It counts both connectors, including health and
  stats polls; `total` counts every request while the buckets cover only 2xx/4xx/5xx.

Use `/livez` for liveness and `/readyz` for routing readiness. `/hello` is the database probe; it consumes a
pooled connection, so do not poll it faster than needed.

### Timeouts and pool settings

A refresh has one database read with one budget, `postgresql_read_only_session_timeout_ms` (default 800 ms,
accepted range 500–60000 ms, environment variable `POSTGRESQL_READ_ONLY_SESSION_TIMEOUT_MS`):

- The budget starts before the pool is asked for a connection and covers every round trip and the commit. Pool
  acquisition and idle connection validation each time out at 250 ms. A refresh does not initialise a missing
  pool.
- Before every round trip the plugin sets the JDBC network timeout to what is left of the budget. A failed read
  aborts the connection instead of waiting for a rollback.
- Other operations on read-only connections (health checks, the tenant and key reload job) use a one-second socket
  read timeout. Read-write connections and timeouts are unchanged.

The budget bounds time in storage only, not time in the HTTP queue. Size the standby for a stalled database:

- Leave room in `max_server_pool_size` (default 10) for health checks, JWKS and the reload job.
- For a single connection URI domain, set `max_concurrent_requests_per_cud` below `max_server_pool_size` and set
  `concurrency_cap_reserved_pool_percent: 100`. Excess refreshes are then rejected with HTTP `429` and
  `Retry-After: 1` before they queue for storage. Requests to routes without an API-key check (including
  `/hello`, `/livez` and `/.well-known/jwks.json`) are never capped and count toward pool saturation. Requests on
  the admin connector bypass the cap.
- Size `postgresql_connection_pool_size` for the in-flight refreshes plus the reload job's reads.
- Set a route deadline of about one second at the ingress or proxy (just above the default 800 ms session budget).
  On expiry the caller gets a retryable failure (`503` with `Retry-After`, or the proxy's timeout), not a wait
  past its budget. Do not let the route retry a refresh on another instance while the first may still complete:
  that puts two refreshes of one session in flight, the hazard described under "Safe switchback".
- Cap in-flight refreshes per instance and across the deployment, and give backends retry budgets with jitter
  that honour `Retry-After`. A refresh retry loop against a stalled replica is what fills the pool.

## What is paused and what that means for security

For as long as traffic is on a read-only core, refresh token rotation, token theft detection, session revocation
and the activity log are paused:

- A refresh token that is current in the core's copy of the database keeps working, any number of times. That
  includes a token a read-write core has rotated out or revoked in the meantime and the replica has not received
  yet.
- Nothing detects a replayed or stolen refresh token, and nothing records a refresh in `activity_log`. RFC 9700
  section 4.14 expects refresh token rotation for public clients; this mode deliberately suspends it.
- Sessions still expire as their stored copy says, core never extends a session, and a degraded access token never
  outlives the session. A session that really ended answers `503` until a read-write core answers `UNAUTHORISED`.

The trade-off is the price of serving sessions while the primary cannot take writes. It requires an activation
with a hard time limit (for example six hours) and an explicit acceptance of the risk. Return traffic to a
read-write core as soon as the primary can take writes.

Sensitive paths are not degraded at all. Sign-in, sign-out, session and credential management and passkeys must
go to a read-write core or be refused with a clear message by the backend; do not let them queue or retry on the
standby. Core answers every one of them with `503 Retry-After: 30`.

## The answers a caller can get, and what a backend must do

- `200` with `status: "OK"`: a degraded refresh (or another served endpoint). Use the response; the access token
  carries `stDegraded: {"v": 1}`.
- `503`, `Retry-After: 30`: the API is not served in read-only mode. Do not retry on this core. Route to a
  read-write core, or refuse with a clear message.
- `503`, `Retry-After: 5`: something the core has not read yet: a signing key not in memory or not ready (absent,
  within the eleven-minute publication delay, or unconfirmed for ten minutes), an app, tenant or connection URI
  domain not loaded yet, or a refresh token that cannot be opened under a host the core does not know as a
  connection URI domain. Keep the client's credentials. Retry after at least `Retry-After`, with a bounded retry
  budget and jitter; route to a read-write core when one is available.
- `503`, `Retry-After: 1`: the replica cannot confirm the session (no such session, expired, not the current
  refresh token, or a chain mismatch), the database cannot be read, or the session ends within the current
  second. Keep the client's credentials. Retry after `Retry-After`, bounded and with jitter. The session may
  really have ended: once a read-write core answers, it says `UNAUTHORISED`.
- `200` with `status: "UNAUTHORISED"`: a failed anti-CSRF check, or a refresh token that does not open under a
  domain the core knows. Reject the session as before: clear the client's credentials.
- HTTP `401 Invalid API key`: the API-key check failed, including an app's own key that has not replicated to the
  replica yet. This is a backend credential error, not a session rejection. Do not clear the client's credentials.
- HTTP `429`, `Retry-After: 1`: the per-connection-URI-domain concurrency cap rejected the request before it
  queued for storage. Back off with jitter, honouring `Retry-After`. Not a session rejection.
- Route timeout or network error: the route deadline fired or the connection failed. Treat it like a retryable
  `503`: keep credentials, and do not start another refresh for the same session until the first cannot still
  complete.

In every case, keep one refresh in flight per session: a backend must not start a second refresh while the first
is pending (single-flight per session), and must not retry a refresh whose outcome is unknown until the route
deadline has passed. Never turn a `503` into a logout.

## Keys and JWKS

`/.well-known/jwks.json` returns the keys any core publishes (the dynamic access-token keys inside their
retention window and the static keys) plus the key of read-only mode, whose `kid` is `d-ro-<creation time in ms>`.
It answers `503` with `Retry-After: 5` while the key caches are not loaded yet, when no ordinary dynamic key is
left that can verify a token, and for an app not loaded.

`Cache-Control` on `/.well-known/jwks.json` gives `max-age` of at most 600 seconds, at most 60 seconds while the
request's host is not a connection URI domain the core knows or the read-only-mode key is missing, and never
beyond the next dynamic rotation. On a read-only core whose dynamic rotation is overdue, the job re-reads the
ordinary dynamic keys at its first run that is at least 20 seconds after its last read (it runs every 5 seconds,
so within 25), because the core cannot create the replacement itself. Its answer is then cacheable for at most
20 seconds and never beyond the moment the core may read again (at least 1 second). A verifier that takes its
JWKS from such a core therefore holds an answer without the replacement key for at most about half a minute
after a read-write core created it, while that core goes on signing with the old key for 60 seconds.

### The key of read-only mode

- Creation: a core that is not in read-only mode creates it once per app on an SQL storage, when it first needs
  it or its job finds it missing. It is stored as one `key_value` row named
  `read_only_mode_access_token_signing_key` in the app's public tenant (value `publicKey|privateKey`). Every core
  publishes it, whether or not it is in read-only mode, so verifiers have it before a standby is first used. The
  cores do not rotate it.
- Publication delay: a read-only core signs with it only from 60 s + 600 s (11 minutes) after the creation time
  stored with it. Until then, and while the key is absent, a dynamic JWT refresh answers `503` with
  `Retry-After: 5`. Static sessions and the two oldest formats use their usual keys.
- Every core re-reads it about once a minute (on a read-write core in each run of its 60-second job; on a
  read-only core the job runs every 5 seconds and reads the key again once a minute has passed since the last
  successful read). That is how a running core notices a key withdrawn or replaced in the database, for as long
  as the database can be read. No request reads the database for it.
- Replacement: replace the stored row with a new key pair and a fresh creation time (delete the row and let a
  read-write core's job create a new one, or write the row with `created_at_time` set to now). The new `kid`
  differs, and the old key leaves the JWKS of every core after about a minute. Wait the eleven minutes before a
  standby signs with the new key, and for a planned replacement drain the standby and let outstanding degraded
  tokens expire first. Verify every verifier has the new key. Removing the row cannot evict a copy a verifier has
  already cached; access tokens signed with a removed or replaced key stop verifying when they expire at the
  latest.
- Withdrawal: delete the row. Every core stops publishing it and the read-only core stops signing with it after
  about a minute. The cache copy of a verifier can outlive that.
- Malformed value: a stored value that is not a matching RSA key pair for RS256 (missing half, not a key,
  private key does not match the public key) is logged and treated as no key, on any core. It is never
  overwritten: fix or delete the row yourself. A read-only core then answers dynamic JWT refreshes with `503`
  `Retry-After: 5` and publishes no such key.
- Unconfirmed key: a read-only core stops signing dynamic JWT refreshes with the key when it could not read it
  again for 10 minutes (for example because the database is away), answering `503` with `Retry-After: 5`. It
  keeps publishing the key in JWKS throughout, and signs with it again after one successful read. One ERROR is
  logged when it stops signing.

## Failover and safe switchback

Core does not decide when to fail over, does not route traffic and does not switch back. Those decisions, and
the mechanisms that carry them out, belong to the deployment (see the checklist below).

### Failover to the standby

Route only session refresh to the standby, plus the health and metadata endpoints a backend needs (`/apiversion`,
`/.well-known/jwks.json`, `/hello`, `/livez`, `/readyz`). Leave sensitive paths on a read-write core or refuse them.
Activate the standby under a time limit with an expiry and an emergency switch that pins traffic back to the
primary and disables automated failover. A standby is not a general read replica for every API.

### Safe switchback

While traffic moves from the standby back to a read-write core, two refreshes of one session must never be in
flight at once, and every response the standby may still send must have arrived before the first refresh reaches
a read-write core.

Procedure:

1. Stop routing new refreshes to the standby. Answer them with a retryable error (`503` with `Retry-After`) or
   hold them, rather than sending them to the read-write core yet.
2. Wait for the route deadline plus network time, so that every response the standby may still send has reached
   the client and the backend. Do not send new refreshes to the read-write core while any standby response can
   still arrive.
3. Route refreshes to the read-write cores.

Why it matters: the read-write core rotates the refresh token A to B. A slower degraded response from the standby,
carrying A again (the default `read_only_mode_returns_refresh_token: true`), then reaches the client. The client's
SDK writes A back, and its next refresh presents A to the read-write core, which has already rotated it out.

- With CDI 5.6 or later, A is accepted only within `refresh_token_rotation_grace_period` (30 seconds by default)
  as a second rotation: the session moves to C and B is displaced. After the grace period the replay is reported
  as `TOKEN_THEFT_DETECTED` and the session is revoked.
- With CDI 5.5 and earlier, a refresh hands out a child B and A stays the session's current token until B is used.
  Replaying A while B is unused is accepted and hands out another child; once B has been used, replaying A is
  reported as `TOKEN_THEFT_DETECTED`, and the SDK's token-theft handling revokes the session.

`read_only_mode_returns_refresh_token: false` removes this hazard for backends whose SDK keeps the client's
credentials when a refresh response carries no refresh token: the late degraded response carries no `refreshToken`
(and no `antiCsrfToken` unless it is fresh), so the client keeps the token the read-write core rotated to. The
first-party SDKs need the field, so the default keeps it; check your SDK's behaviour before setting it to false.

Backends must keep one refresh in flight per session. That includes retries of a refresh whose result is unknown: a
route timeout or a client-side timeout is not a guarantee that the update did not happen, so wait for the route
deadline before retrying.

Pausing rotation and theft detection is a trade-off. A stolen refresh token keeps working for as long as traffic
is on the standby, and RFC 9700 section 4.14 expects rotation. An activation therefore needs a time limit and an
explicit acceptance of that risk.

## What stays outside Core: operator checklist

- [ ] Routing: which traffic goes to the standby and when (the failover trigger and decision). Only session
      refresh and the health and metadata endpoints; every other API stays on a read-write core.
- [ ] An activation limit with expiry (for example six hours), after which traffic returns to a read-write core or
      is refused.
- [ ] An emergency switch that pins all traffic to the primary and disables automated failover.
- [ ] Restrictions on sensitive paths while degraded: sign-in, sign-out, session and credential management and
      passkeys are routed to a read-write core or refused with a clear message.
- [ ] Automated failover and a gradual return, following the safe-switchback procedure.
- [ ] Retry budgets with jitter that honour `Retry-After`, one refresh in flight per session, bounded attempts.
- [ ] A cap on in-flight refreshes (HTTP pool and `max_concurrent_requests_per_cud` with
      `concurrency_cap_reserved_pool_percent: 100`, room for health and JWKS), and a route deadline.
- [ ] Replica lag monitoring, alarmed, with a threshold that stops routing traffic to the standby.
- [ ] Regular drills, run before relying on the mode and after changes to routing or to the core version.

## Observability

What Core provides:

- Logs:
  - A WARN at start (also on the console as INFO) that the core runs in read-only mode, and one WARN with the
    first degraded refresh the process serves.
  - A database that cannot be read is logged as an ERROR at most once every 10 seconds, with the number of
    requests that failed that way since the last such line.
  - Key problems (failed reads, a malformed stored key) are logged once when they appear, at most once a minute
    while they last, and once as INFO when they end. Messages include the time since the last successful read.
  - One ERROR when a read-only core stops signing dynamic JWT refreshes because its key could not be confirmed
    for ten minutes.
  - At startup, a WARN naming the apps and tenants on databases other than the configured one, and a WARN when
    the read-only-mode signing key is missing.
- Endpoints: `/livez` (process), `/hello` (database reachability), `/readyz` (routing readiness), and
  `/global-request-stats` (process-global `2xx`, `4xx`, `5xx` and `total` counts since start).
- OpenTelemetry: the core distribution ships the OpenTelemetry Java agent (`--javaagent`), and the core can
  export its own spans and logs with `otel_collector_connection_uri`. The agent's HTTP spans include query
  strings, which can carry recovery tokens: drop or redact `url.query` in the collector.

What Core does not provide, and the gap is deliberate: per-reason outcome metrics (how many 503s came from an
unconfirmed session, an unreadable database, a key not ready or a refused API), latency histograms for refreshes
and their database read, queue or wait time, the number of degraded tokens issued, or replica lag. Core emits no
metric for any of these. They belong to the deployment's instrumentation: proxy, mesh and backend metrics, the
PostgreSQL exporter for replication lag, and log-based counting of the rate-limited Core lines (the database
read error line is the only per-interval request count Core emits, and it counts only database-read failures).

## Limitations

- Which APIs are not served: every API except the list above, including `/recipe/session/verify`, sign-in,
  sign-out, session removal, user and role management, passkeys, TOTP, user id mapping and `/recipe/jwt/jwks`.
  Use local JWT verification where appropriate. `/apiversion` does not save the website and API domains.
- Apps and tenants on databases of their own: a read-only core connects to each at the connection settings stored
  in the database, not at its own configuration's; for it to read a replica there, the stored address has to be
  one. Missing signing material or an unreadable database for such an app does not stop the core: it starts, logs
  which ones they are, answers that app's refreshes with `503` until the database can be read (or a read-write
  core creates what is missing), and serves the other apps. Its connections refuse writes wherever they go.
- The base domain rule: every host that is not a connection URI domain the core knows is handled as the base
  domain. A refresh token that does not open under it answers `503` with `Retry-After: 5` rather than
  `UNAUTHORISED`, because the host can be a domain a read-write core created and this core has not read of yet.
  A caller that sends an invalid token to the base domain keeps getting `503` until a read-write core answers.
  For the same reason the JWKS answer for such a host is cacheable for 60 seconds at most.
- Static key: sessions using the static signing key are signed with the static JWT signing key, not the
  read-only-mode key, and the claim `stDegraded` is what marks them. A read-only core cannot create a static key;
  if the database has none, static-key refreshes answer `503` with `Retry-After: 5` until a read-write core has
  created it and the job has read it.
- CDI 5.5 and earlier: those refreshes hand out a child of the current refresh token, promoted only when it is
  used next. A read-only core serves the current token and a child of it; any other token (a previous one or a
  child of a rotated-out branch) answers `503` with `Retry-After: 1` and is never treated as theft, because the
  core cannot tell it from replica lag and cannot revoke the session. Rotation for CDI 5.6 and later is paused.
- A session that really ended answers `503` with `Retry-After: 1` for as long as traffic is on the standby; a
  read-write core later answers `UNAUTHORISED`.
- An app created while the standby runs is served only after the 5-second reload, and a new app's own API key
  cannot be verified until then: HTTP `401 Invalid API key`, not a session rejection.
- The two oldest access token formats use the ordinary dynamic signing key, not the read-only-mode key, and still
  carry `stDegraded`.

## Drills to run before relying on it

Run these against a staging deployment (or with the Core tests, which cover them):

- Pause WAL replay on the replica: a refresh answers `503 Retry-After: 1` within the session read budget, not
  after a long wait; JWKS and `/livez` still answer; `/readyz` stays READY only while its key material is good;
  resume replay and the refresh succeeds. (`ReadOnlyModeReplicaTest`, run with `TEST_PG_STANDBY_HOST` and
  `TEST_PG_STANDBY_PORT` set to a replica of the test database.)
- Make the replica unresponsive (stall its connections, or lock the session table exclusively): the refresh
  answers `503 Retry-After: 1` at the session read budget, the pool recovers, and the database-unreadable log
  line appears at most once per 10 seconds.
- Flood refreshes while the replica is stalled: excess requests get `429` with `Retry-After: 1`, admitted ones
  finish within the budget, health and JWKS stay available.
- Withdraw or replace `read_only_mode_access_token_signing_key`: old key disappears from JWKS of every core within
  about a minute, dynamic JWT refresh answers `503 Retry-After: 5` during the publication wait, then signs with
  the replacement; a malformed value is logged and treated as missing without being overwritten.
- Stop the key reads for over ten minutes: a dynamic JWT refresh gets `503 Retry-After: 5`, one ERROR is logged,
  the key is still in JWKS, and signing resumes after a successful read.
- Create an app, tenant or connection URI domain during the outage: requests answer `503 Retry-After: 5` until
  the reload, and the app's own API key answers `401` before then.
- Start the standby against a database with no refresh token key or no dynamic key: it refuses to start. Against
  one where only another app's database lacks a key: it starts and serves the other apps.
- Switch back while a degraded response is slow: confirm a client holding the late response's refresh token does
  not rotate twice or get its session revoked (with CDI 5.6, with an older CDI, and with
  `read_only_mode_returns_refresh_token: false`).
- Exercise the activation limit, the emergency switch, the refusal of sensitive paths, and the retry budget.

The Core test classes under `io.supertokens.test.readOnlyMode` prove the behaviour above:

- `ReadOnlyModeRefreshTest`: a degraded refresh mints a marked short-lived token, writes nothing, keeps the
  refresh token (or leaves it out), returns `503` for what it cannot confirm, keeps `stDegraded` out of the
  session payload, and never mints an expired access token. (`ReadOnlyModeSwitchbackTest` shows what an
  out-of-order switchback means with the default configuration.)
- `ReadOnlyModeSigningKeyTest`: the key is created once by a core not in read-only mode, published and signed
  with by every core, noticed when withdrawn or replaced, and the JWKS cache lifetime is bounded.
- `ReadOnlyModeSigningMaterialTest`: requests answer from memory only, caches are loaded before serving and
  refreshed by the job, a dynamic key created by another core and a static key that appears are picked up in
  time, a malformed key is harmless, an unconfirmed key stops signing, and an uncached refresh token key is read
  by the job.
- `ReadOnlyModeDeadlineTest`: a stalled or vanished database answers `503 Retry-After: 1` within the deadline while
  JWKS answers from memory; a refresh needs only the key of the token format it mints, while the JWKS needs the
  ordinary dynamic keys; the first requests after start answer with the signing key tables locked.
- `ReadOnlyModeTenantsTest`: tenants, apps on their own databases and newly created tenants and domains are
  served from their own storage without writes; what is not loaded yet is a retry, and a new app's API key is an
  API-key error.
- `ReadOnlyModeStartupTest`: a read-only core cannot write, serves only its APIs, and refuses to start without
  signing material on its own database while starting when only another app's database lacks it.
- `ReadyzAPITest`: `/readyz` answers OK on a read-write core, READY on a standby that can sign, and 503 while
  its key is within the publication delay, missing, unconfirmed, while a key cache is not loaded, or for an app
  or tenant that is not loaded.
- `ReadOnlyModeApiGateTest`: the list of APIs available in read-only mode is exactly the one above.
- `ReadOnlyModeConfigTest`: the new config values and their defaults.
- `ReadOnlyModeReplicaTest`: against a real streaming replica, paused and resumed.
