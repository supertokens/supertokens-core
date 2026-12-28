# Changelog

All notable changes to this project will be documented in this file.

The format is based on [Keep a Changelog](https://keepachangelog.com/en/1.0.0/), and this project adheres
to [Semantic Versioning](https://semver.org/spec/v2.0.0.html).

## [12.7.0]

- Adds `read_only_mode` (default `false`): a core in this mode never writes to its database, so it can be pointed at
  a read replica and keep sessions going while the primary database cannot take writes. It creates no schema, tenant
  or signing key and runs one job only, the one that reloads apps, tenants, their settings and its signing key
  caches from the database. Its storage opens connections that refuse writes, so that nothing writes by mistake
  either, also when such a core is pointed at a primary by mistake. It serves only `POST /recipe/session/refresh`
  and `GET /.well-known/jwks.json`, plus `/apiversion`, `/hello`, `/livez` and `/readyz` (a backend asks a core which
  versions it speaks before its first request to it, so one that starts during the outage has to get that answer
  from this core too), and `GET /global-request-stats`, the request counts it keeps in memory, and answers every
  other API with 503 and a `Retry-After` header. It needs a storage plugin that supports
  `StorageInitMode.READ_ONLY` and a database that a read-write core has set up; otherwise it refuses to start.
- New endpoint `GET /readyz`, for the router: it reads memory only. A core in read-only mode answers 200
  `{"status":"READY"}` once the refresh token key is cached, the key of read-only mode can be signed with and
  the key caches are loaded with a dynamic key that can still verify tokens (its JWKS is served from them), and
  503 with `Retry-After: 5` otherwise, so that refresh traffic is sent only to a standby that can sign it. `/hello`
  stays what it was, an answer that the database can be read; a core that is not in read-only mode answers 200 `OK`.
  Like `/hello` it is served on both ports.
- Session refresh on a core in read-only mode checks the refresh token against the session and mints a new access
  token, and nothing else: the refresh token is returned unchanged by default (see
  `read_only_mode_returns_refresh_token` below), and rotation, theft detection, revocation and the activity log are
  paused until traffic returns to a read-write core. While such a core serves traffic, a refresh token that is
  current in its database can therefore be used any number of times, also one that a read-write core has rotated out
  or revoked in the meantime and the replica has not received yet, and nothing detects or records
  that. Route traffic back to a read-write core as soon as the primary database can take writes. The session is
  read the way a read-write refresh reads it, so its user id is the same (for a linked login method the primary
  user's), and the token it mints never outlives the session.
- The access token minted in read-only mode carries a claim of its own, `stDegraded` (`{"v": 1}`), next to the
  session payload, and lives at most `read_only_mode_access_token_validity_seconds` (default 1800). For a session
  that uses the dynamic signing key it is signed with a key of its own, whose `kid` starts with `d-ro-`: it starts
  with `d-` because that is how the SDKs tell an access token that was signed with a dynamic key from one signed
  with the static key, and they ask for a refresh instead of verifying any other key id. A session that uses the
  static key keeps that key. So it is the claim that marks the token in every case. `stDegraded` is never part of
  the session payload: one an application gives that contains it is stored without the claim, because an SDK that
  merges the payload of a token it holds into a new one sends that claim back without knowing it. A session whose
  stored payload has it, from an application that used that name for a claim of its own before this version, is
  refreshed all the same in read-only mode: the claim takes its place in the access token and the stored payload is
  left as it is. Such an application should rename its claim. Verification and payload regeneration keep the
  degraded marker and expiry. Only a fresh read-write refresh upgrades a degraded session.
- What a core in read-only mode cannot confirm from its database is answered with 503 and `Retry-After`, never with
  UNAUTHORISED, so that a replica that lags behind cannot sign users out: a session it does not have yet, a token
  that is not the current one in its copy, an expired session (1 second); a signing key it does not have, an app,
  tenant or connection URI domain it has not read of yet (5 seconds); a database that cannot be read (1 second); and
  a refresh token that does not open under a host the core does not know as a connection URI domain (which every
  request to the base domain is, as far as the core can tell). Only the anti-CSRF check, and a refresh token that
  does not open under a domain the core knows, are answered with UNAUTHORISED as before. A caller keeps its refresh
  token on 503 and tries again after `Retry-After`; a session that really ended keeps getting 503 until a
  read-write core answers, which then says UNAUTHORISED. These responses are for authenticated callers. An
  API key the core cannot validate (including one for an app that has not replicated yet) still gets HTTP 401
  `Invalid API key`. This is a backend credential error, not a session rejection; do not clear client credentials.
- A core in read-only mode learns of apps, tenants and connection URI domains that other cores create, change or
  remove while it runs by reading its database every 5 seconds, because the notifications the other cores send each
  other do not reach a replica. Until it has, a request for such an app or tenant is answered with 503 and
  `Retry-After`, not as if it did not exist. Its JWKS answer for a host it does not know as a connection URI domain
  is the base domain's until then, and such an answer, like one made before the core has its key of read-only mode,
  is told to be cached for a minute at most: it can change without any key being rotated. A standby publishes
  dynamic keys for the normal retention window only (rotation interval plus twice the access-token lifetime).
- It refuses to start when the database it is configured with has no signing material or cannot be read. An app on a
  database of its own does not stop it: the problem is logged, and until that database can be read, session refresh
  for that app is answered with 503 and `Retry-After`. One database that is away must not keep the sessions of
  every other app from refreshing. A database that cannot be read is logged once every 10 seconds at most, with the
  number of requests it failed, and not once per request.
- Apps and tenants can be on a database of their own, at connection settings that are stored in the database itself.
  A core in read-only mode connects to each of them at the address stored for it, and not to the database of its own
  configuration, which is the one that was pointed at a read replica for it. It logs at startup which apps and
  tenants those are. Its connections refuse writes wherever they go.
- Every core that is not in read-only mode creates one more signing key per app on an SQL storage, once, and every
  core publishes it in its JWKS with its other keys, whether or not it is in read-only mode. It is the key a core in
  read-only mode signs with, so verifiers have it before such a core is first used.
  `/.well-known/jwks.json` and `/recipe/jwt/jwks` therefore return one key more than before. The cores do not rotate
  it. Each core reads it from the database once, and then again in the job that reads the database (every minute
  on a core that is not in read-only mode, and every 5 seconds on one in read-only mode, which reads this key again
  once a minute has passed since its last read) (`SyncCoreConfigWithDb`), so that a key withdrawn or replaced in
  the database (`key_value`, `read_only_mode_access_token_signing_key`) is neither published nor signed with by a
  running core after about a minute, whichever core a verifier takes its JWKS from. Access tokens that were signed
  with it stop verifying when they expire at the latest. After that first read, no request reads the database for
  this key.
- Before a core in read-only mode serves traffic, every core that verifies access tokens and every verifier that
  takes its JWKS from the core has to run this version: an older one does not know that key and rejects such a
  token. Start a read-write core of this version on the database first; it creates the key. All cores cap the
  public JWKS cache lifetime at ten minutes. A dynamic JWT refresh in read-only mode returns 503 with
  `Retry-After` if the dedicated key is absent or less than eleven minutes old (one publisher polling interval
  plus one JWKS cache lifetime). Static sessions and legacy formats still use their usual keys. Before routing
  traffic, confirm every verifier has the new key: older caches and lagging replicas can take longer. For a
  planned replacement, drain the standby and let outstanding degraded tokens expire first. Use a fresh creation
  timestamp for the replacement. Removing a key from the database cannot evict a verifier's cached copy.
- Size the standby for a stalled database, not just normal traffic. Leave room in `max_server_pool_size` for
  health and JWKS requests. For a single connection URI domain, `max_concurrent_requests_per_cud` below that
  pool size with `concurrency_cap_reserved_pool_percent: 100` rejects excess refreshes with 429 and `Retry-After`
  before they queue for storage. The database timeout alone does not bound time in the HTTP queue.
- A refresh on a core in read-only mode does exactly one database read, the session in a read-only transaction
  without a row lock, bounded by the storage plugin's timeout (the PostgreSQL plugin's
  `postgresql_read_only_session_timeout_ms`, 800 ms by default, covering pool acquisition and every round trip). A
  request never reads the database for a signing key or the refresh token key and never waits for a lock on one:
  those are read before the core serves anything, and the job then re-reads the dynamic keys while a rotation is
  due, a static key that is missing, and the key of read-only mode once a minute. A key that is not in memory is
  answered with 503 and `Retry-After: 5`; a refresh needs only the key of the token format it mints. A static JWT
  signing key created while the core runs is read by the job within about 25 seconds.
- A core in read-only mode re-reads its ordinary dynamic signing keys in its job while a rotation is overdue,
  at its first run that is at least 20 seconds after its last read, because it cannot create the replacement
  itself. Its JWKS answer is then cacheable for at most 20 seconds and never beyond the moment it may read again,
  so a verifier that takes its JWKS from such a core holds an answer without the new key for at most about half a
  minute after a read-write core created it, while that core goes on signing with the old key for 60 seconds. Its
  answer is never cacheable for
  more than ten minutes, and at most 60 seconds while the host is not a connection URI domain it knows or its key
  of read-only mode is missing.
- A session that ends within the current second is answered with 503 and `Retry-After: 1` instead of an access
  token whose `exp` is not later than its `iat`; expiry is floored to whole seconds for every format and never
  moves past the session's own. The degraded marker is `stDegraded: {"v": 1}` only, and the token's issue time is
  the standard `iat` claim.
- A stored key of read-only mode that is not a valid matching RSA key pair is logged and treated as no key on any
  core, and is never overwritten. A core in read-only mode stops signing dynamic JWT refreshes with a key it
  could not read again for 10 minutes (it keeps publishing the key in JWKS and answers 503 with `Retry-After: 5`,
  logging one ERROR), and signs with it again after one successful read. Problems the job keeps running into (a
  failed read, a malformed key) are logged when they appear, at most once a minute while they last, and once when
  they end.
- New config `read_only_mode_returns_refresh_token` (default `true`). With `false`, a refresh answered in
  read-only mode leaves `refreshToken` and `antiCsrfToken` out of its response, unless the anti-CSRF token is a
  fresh one for a refresh token that carries none. A read-only core does not rotate the refresh token, so returning
  the one it was given can undo a rotation a read-write core made in the meantime; it is for backends whose SDK
  leaves the client's credentials alone when a refresh response carries none. The first-party SDKs need the field
  (Go v0.26.1 writes an empty token without it, Node and Python fail), so the default keeps it.
- See [`docs/READ-ONLY-MODE.md`](docs/READ-ONLY-MODE.md) for the operator guide: prerequisites and rollout order,
  running a standby, what is paused, the answers a caller can get, keys and JWKS, failover and safe switchback,
  what stays outside Core, observability, limitations and drills.

## [12.6.0]

- Core instances that share a database tell each other when an app's or tenant's configuration or the license
  changes, so the others reload it within about a second instead of at their next refresh (up to 60 seconds for
  configs, 4 hours for the license). Uses PostgreSQL LISTEN/NOTIFY: one extra connection per database per instance.
  The periodic refreshes stay. New config `cache_invalidation_notifications_enabled` (default `true`) turns it off.
  Any role that can connect to the database can send such a message; it cannot change data, only make an instance
  reload, which an instance does at most about once a second.
- `POST /bulk-import/import` takes an optional `primaryUserId` (a SuperTokens or external user id): the record's login
  methods are added to that existing primary user instead of creating a new user, in one transaction, with the same
  conflict checks as linking. A user that isn't a primary user yet is made one. Unlike linking them afterwards, this
  doesn't count the user as active.

## [12.5.3]

- Non-rotating OAuth refreshes (`POST /recipe/oauth/token`) no longer keep a lock entry for every refresh token
  they were called with: a token's entry is removed when the last request for it ends.
- Updates OpenTelemetry to 1.68.0 (instrumentation and javaagent 2.34.0) to fix CVE-2026-118259 in the docker
  image.

## [12.5.2]

- Non-rotating OAuth refreshes (`POST /recipe/oauth/token`) of one token: identical requests in flight at the same
  time share one exchange and get the same tokens; a request waits at most 5 seconds on its core for the token's
  lock or a shared result, then answers `temporarily_unavailable` (`statusCode` 503) instead of queuing without limit.
- The `migration_mode` → `MIGRATED` transition no longer refuses apps with users that have no login method left (such
  as the anchor of a linked group whose own login method was deleted).
- The last-active rollup works from the latest watermark of any tenant on a database, and keeps a second copy under
  another tenant, so it no longer re-folds up to the whole retention window when the tenant it stores its watermark
  under changes or is removed from the database. A watermark in the future (written by an instance whose clock ran
  ahead) no longer holds the rollup back: up to 15 minutes ahead it counts as progress; further ahead it is
  overwritten, and the pass starts from the stored progress, or from an hour back when there is none.
- Per-database cronjobs pick their representative tenant predictably: the public app's public tenant when the
  database has it, otherwise the public tenant of the first app by name. Before, it depended on hash order.

## [12.5.1]

- Session refresh and sign-out commit once: `POST /recipe/session/refresh` writes the session update and its
  `token_refresh` activity event in one transaction, and `POST /recipe/session/remove` writes the deletes and the
  `sign_out` event in one transaction (per database for session handles on several databases). The event is no
  longer best-effort: if it cannot be written, the request fails and nothing is changed. Lookups of the user's
  sessions, linked accounts and user id mappings run inside that transaction.
- Behaviour change: revoking sessions by `sessionHandles` now records a `sign_out` activity event for each user
  whose session was revoked (attributed to their SuperTokens user id), like revoking by `userId` already did.
  Unknown or already revoked handles record nothing and write nothing. This includes revocations from the dashboard
  and the revocation an SDK sends after a legacy token-theft response (no reuse subtype), which is recorded as the
  victim's `sign_out`; a reused session that the core revokes itself (CDI 5.6+) records none.
- Revoking a user's sessions across all tenants revokes the sessions a tenant on a database other than the user's
  holds for them in a separate write on that database, outside the transaction with the `sign_out`.
- The OAuth token and auth APIs (`POST /recipe/oauth/token`, `POST /recipe/oauth/auth`) write the session's activity
  event in the same transaction as the OAuth session row, so each request commits once; `client_credentials` writes
  its token stats and session rows in one transaction. A failed activity event write now fails the request instead
  of being ignored. For a session whose tenant has its own database, the event is written there right after the
  OAuth row commits.
- Fixes the last-active rollup getting stuck on a large backlog: it now folds in one-hour slices, advancing its
  watermark after each, and logs the cause to the console after 3 failed passes in a row. While a backlog is being
  caught up, a user linked to another account in a not-yet-folded slice can be counted alongside that account.
- Updates jackson to 2.22.4 and guava to 33.7.2 to fix CVE-2026-68497, CVE-2026-91776, CVE-2026-91777,
  CVE-2026-89407, CVE-2026-89425 and CVE-2026-102554 in the docker image.
- Cron jobs work on at most `cron_storage_parallelism` (new, default 4) storages at once per job, and jobs first
  scheduled a full interval out start at a random offset, so they no longer connect to every tenant database at the
  same instant ([#1519](https://github.com/supertokens/supertokens-core/issues/1519)).
- The WebAuthn and OAuth cleanup cron jobs now delete expired data; they never ran before.
- Fixes encrypted non-ASCII values not decrypting correctly on JVMs whose default charset isn't UTF-8.

## [12.5.0]

- Adds CDI 5.8.
- Adds an optional per-client SAML `attributeMapping` on `PUT /recipe/saml/clients`: for each of `userId`, `email`,
  `firstName` and `lastName`, an ordered list of 1-10 assertion claim names (`NameID` is the Subject NameID).
  Invalid mappings are rejected with a 400 naming the key, including claim names with leading or trailing
  whitespace (names match claims exactly). The PUT response and `GET /recipe/saml/clients/list`
  return it when set. Accepted on every CDI version; documented in CDI 5.8.
- Only clients **with** an `attributeMapping` use the new resolution in `/recipe/saml/legacy/userinfo` (`id`) and
  `/recipe/saml/user` (`sub`): for each field, the client's list or else the default list (today's rules), taking the
  first claim with a non-blank first value. For such clients an empty, whitespace-only or valueless NameID falls
  through to the next claim instead of becoming the ID (or failing the request). `firstName` / `lastName` are
  returned only when mapped and found. Clients **without** a mapping are unchanged and get exactly today's output;
  core logs a WARN line (app, tenant, client, field and kind, never claim values) when the default lists would
  have given them a different `id` / `sub` or `email`.
- Behaviour change: once a SAML client has `acsURLs` or `attributeMapping` set, a PUT that leaves the key out no
  longer clears it. From CDI 5.8 such a PUT returns 400: send the current value to keep it, or `null` (or `[]` /
  `{}`) to clear it. Below CDI 5.8 (today's SDKs) the stored value is kept, so an omitted `acsURLs` keeps the
  allow-list instead of silently clearing it, and updating a client with IdP-initiated login on no longer fails
  for want of `acsURLs`. `acsURLs: null` is now accepted and clears the list on every CDI version.
- Behaviour change: a stored empty `acsURLs` (`[]`, which 12.3.1+ cores accepted when IdP-initiated login was off) is
  now treated as not configured and left out of responses. SP-initiated logins for such a client previously all
  failed with `INVALID_CLIENT`, because nothing can match an empty allow-list; they now succeed with no ACS
  allow-list at authorize. The callback still pins the response to the ACS URL recorded at login, and IdP-initiated
  login stays refused.
- Changing `attributeMapping.userId` on a client that already has users changes those users' IDs.
- The reservation-table backfill cron no longer runs when `migration_mode` is `MIGRATED` (it checked for pending users every 5 minutes). Users still pending when MIGRATED is set in `config.yaml` or an env var are not backfilled, so finish the backfill first.
- Bulk import stores `timeJoinedInMSSinceEpoch: 0` as 1. Users imported with 0 before this release are backfilled with `time_joined` 1 (postgresql plugin 10.3.0), so they no longer stay pending and block `MIGRATED`.
- Adds `disable_user_id_mapping` (per app, default `false`): the core rejects creating user id mappings, updating `externalUserIdInfo` and importing users with an `externalUserId` (`400`), and neither the core nor the storage reads mappings for the app. Removing mappings stays allowed.
- `disable_user_id_mapping` can't be turned on while the app has mappings (config API `400`, startup fails when set in `config.yaml`/env). When it is turned on through the config API, turning it on and creating a mapping exclude each other through a database lock, and mapping creation checks the stored config. When it is set in `config.yaml`/env, each core uses its own value until it restarts, so stop creating mappings before rolling it out.
- Adds `disable_user_id_mapping_force` (per app, default `false`): turns `disable_user_id_mapping` on despite existing mappings, which are then ignored. Sessions created under an external id before that stay valid, and listing or revoking a user's sessions by either id includes the sessions stored under both. If a mapping was created with `force: true` on `POST /recipe/userid/map` and its external id is another user's SuperTokens user id, listing or revoking either user's sessions includes the other user's sessions too. Turning force off is rejected while the app has mappings.
- A core that finds mappings for an app with `disable_user_id_mapping` on (e.g. in a restored database) keeps reading them and logs an error until they are removed. An app whose database is still initialising when the storage-init timeout hits is checked once that database is up, and reads mappings until then.
- While `disable_user_id_mapping` is on, the app can't move to, or add a tenant on, a database the core hasn't loaded yet.
- Fixes `POST /recipe/session` leaving a session behind when it rejects a protected claim in `userDataInJWT` (`400`).

### Migration

Adds the nullable `saml_clients.attribute_mapping` column. The supertokens-postgresql-plugin 10.3.0 adds it at
startup (`ADD COLUMN IF NOT EXISTS`), so an in-place upgrade needs no manual step; large deployments can pre-apply
`migration-scripts/v10.3.0.sql`. Additive and online-safe.

```sql
ALTER TABLE saml_clients ADD COLUMN IF NOT EXISTS attribute_mapping TEXT;
```

## [12.4.3]

### Fixes

- SAML: the legacy authorize and callback APIs, opened by the end user's browser, no longer require the API key.

## [12.4.2]

### Security

- API-key check: when the request's app doesn't resolve, the key is checked against the nearest existing ancestor instead of being skipped.
- Multitenancy: the connection URI domain set is replaced atomically, and a tenant refresh no longer marks another tenant's unapplied config as loaded.
- Multitenancy: v2 tenant GET/list no longer return a disabled login method's factors in `firstFactors`.
- Multitenancy (deprecated non-v2 create/update, CDI 5.0+): enabling a login method no longer turns a required secondary factor into a first factor.
- OAuth2 provider: login/consent request, token revoke and client APIs only act on OAuth clients of the calling app.
- OAuth2 provider: client ids are path-encoded towards the provider, limited to letters, digits and `. _ ~ -` (not `.` or `..`) at creation, and accepted only as `clientId`.
- OAuth2 provider: parameter names are URL-encoded towards the provider; a Basic-auth client id must match the body's `client_id`.
- Third-party sign-in: an email change only updates the recipe user of the signing-in tenant.
- Third-party sign-in with `isVerified: true` only verifies the email of that request, checked under the user lock.
- Email-password sign-up only auto-verifies the SDKs' `<userId>@stfakeemail.supertokens.com` placeholder of an existing user without an email.
- Email password: an email or password change, or a password hash import, deletes the user's reset tokens; a reset token is only consumed for an email of the account.
- WebAuthn: a recover-account token is only consumed for an email of the account.
- WebAuthn: credential ids are taken from the verified attestation and are unique within the app.
- WebAuthn: sign-in returns the owner of the verifying credential and only accepts credentials of the options' relying party id.
- WebAuthn: register options use a random user handle.
- WebAuthn: recovery tokens, credential register and email update require the user to be a member of the requested tenant.
- WebAuthn (CDI 5.5+): concurrent sign-ins with the same options succeed at most once.
- TOTP: verifications of a user are serialised; replay protection and the attempt limit apply across the app's tenants.
- TOTP: `/recipe/totp/device/verify` checks the code also for an already verified device.
- Account linking: deleting a primary user's own login method also deletes the sessions created with it.
- Sessions: revoking or listing a linked user's sessions covers the external ids of all its login methods.
- Dashboard: `GET /recipe/dashboard/tenant/core-config` no longer returns secret config values.
- Dashboard: a sign-in that overlaps a password or email change no longer leaves a session behind.
- Dashboard sign-in checks the password before the suspension.
- Dashboard and email-password sign-in do the same hashing work for unknown accounts.
- SAML callback: an assertion is only accepted within a window bounded by signed values, and its replay record outlives that window.
- SAML callback: SP-initiated logins require the request id as the assertion's `InResponseTo` and a known ACS URL.
- SAML clients: an update without `acsURLs` keeps the current ACS allow-list (`acsURLs: []` clears it).
- SAML legacy flow: the token endpoint redeems a single-use, client-bound code for a random access token, and userinfo only accepts that token.
- SAML codes are consumed atomically in the in-memory database.
- OpenTelemetry: method spans no longer export argument and return values.
- OpenTelemetry: the optional Java agent (`--javaagent`) records request query strings (`url.query`), which can include recovery tokens; drop or redact `url.query` in your collector.
- Bulk import: errors no longer contain passwords, password hashes or TOTP secrets.

### Fixes

- User roles: `GET /recipe/role/users` no longer returns `UNKNOWN_ROLE_ERROR` for an existing role on a tenant with its own database.
- User roles: removing a user's role also deletes the user's mapping when the role no longer exists.
- Third-party sign-in no longer fails with a 500 when a primary user linked into the tenant has the same identity in another tenant.

### Changes

- Supports plugin interface 11.2.
- Adds the index `webauthn_credentials (app_id, id)` for the app-wide WebAuthn credential lookup.
- In-memory database: a duplicate WebAuthn credential is reported as a duplicate instead of a storage error.

### Migration

The index `webauthn_credentials_app_id_id_index` is created by the core at startup. Large PostgreSQL deployments can build it before upgrading with supertokens-postgresql-plugin 10.2.0's `migration-scripts/v10.2.0.sql` (`CREATE INDEX CONCURRENTLY`, run outside a transaction).

## [12.4.1]

- Fixes database CPU spikes at startup: telemetry and license-usage user counts are no longer counted by every core; one count is stored in the database and shared by all cores for up to `users_count_max_age_ms`.
- `/users/count` on CDI 5.7 (or 5.6 with `allowApproximate`) uses the same shared count for the unfiltered tenant count.
- Telemetry's `usersCount` is the app-wide user count for every app.
- A failed telemetry ping or license sync is retried within minutes instead of the next day.
- The startup telemetry ping is delayed by 60-120s.
- New config: `users_count_max_age_ms`.

## [12.4.0]

- Requires plugin interface 11.0.
- Hardening: the legacy SAML userinfo endpoint now rejects a malformed bearer token with a 400 instead of throwing on a token like `x.` (previously an unauthenticated 500), and parses the `<code>.<clientId>` token on the first dot only so a caller-supplied `clientId` that contains dots is preserved rather than truncated.
- Hardening: the embedded Tomcat error valve no longer discloses the server build string or exception stack frames on connector-level errors.
- Fixes a startup hang when many tenant storages initialise at once on JDK 21: storage initialisation now runs on a bounded pool of platform threads (16 storages at a time by default, set by `storage_init_parallelism`) instead of virtual threads, which could be pinned inside the storage plugin's `synchronized` pool setup until no carrier was left to release the shared logging locks.
- Startup no longer waits indefinitely for a storage to initialise: storages still initialising are logged every 60s, a storage that has been initialising for longer than `storage_init_timeout_seconds` (new, default 120, counted from when its own initialisation started) is reported as an error, and boot continues without such stragglers once every other storage has finished (they keep initialising in the background). Signing keys of the apps on such a storage are loaded on first use instead of during startup, so startup does not wait for it later either; requests for those apps wait until it is ready. Boot never continues past a storage whose initialisation has not started yet, and each reported straggler makes room for a queued storage, so wedged storages cannot keep the others from starting. `storage_init_parallelism` (new, default 16) sets how many storages start initialising at once; each reported straggler lets one more start, so more can be initialising while stragglers are still running. The base tenant's storage is initialised first, on the boot thread and with no time limit, and is never left behind. A storage whose initialisation fails with an unexpected error still fails startup even while another storage is still initialising.
- Adds an opt-in admin webserver connector on a separate port (`admin_port`) with its own thread pool (`admin_max_server_pool_size`, default 5), and a port-scoped route classification (`RouteScope`: `DATA_PLANE`/`ADMIN_ONLY`/`ADMIN_PREFERRED`) so liveness/control-plane traffic can be served isolated from the data-plane pool; `/hello` and `/ee/*` are `ADMIN_PREFERRED` (served on both ports). When `admin_port` is unset, the server runs a single connector exactly as before.
- Fixes boxed-`Integer` config fields being silently dropped when set via environment variable: `updateConfigJsonFromEnv` had no `Integer` branch, so `SUPERTOKENS_ADMIN_PORT` (and the pre-existing `BULK_MIGRATION_SLEEP_BETWEEN_ROUNDS_IN_BATCH_MS`) were read but never applied.
- Adds optional per-path route-scope overrides for the admin connector: `admin_only_paths` and `admin_preferred_paths` (comma-separated API paths, yaml/env) layer over the compiled-in `RouteScope` defaults, so an operator can promote a route to `ADMIN_ONLY` or widen one to `ADMIN_PREFERRED` without a code change. Both require `admin_port`, reject overlaps, and fail startup on a path that matches no known API.
- Adds an admin-only `GET /global-request-stats` endpoint returning process-global, in-memory request counts bucketed by response-status class (`2xx`/`4xx`/`5xx`), a `total`, and a `since` timestamp (cumulative since process start, never persisted). The counts span every connection URI domain and app, so an app's own api key does not unlock them: the endpoint requires `supertokens_saas_secret` when it is set, otherwise one of the base config's `api_keys`. Requests answered early (a `429` from the concurrency cap, an IP-filter denial) are counted too. Additive: the per-app `GET /requests/stats` is unchanged.
- Adds a DB-free `/livez` liveness endpoint (`ADMIN_ONLY`, no api-key, no cdi-version) for the container health check: it does no storage access and takes no shared lock, so it stays responsive on the admin connector's isolated pool under data-plane thread saturation and DB-pool exhaustion (unlike `/hello`, which does a storage round-trip and is a readiness check).
- Fixes an app losing its `FeatureFlag` resource (and `/ee/license` then failing with tenant-not-found) when reloading it throws; the app now keeps its previous resource and the failure is logged with a stack trace. Also fixes `Logging.error` silently swallowing exceptions with a null message.
- When `supertokens_saas_load_only_cud` excludes a connectionUriDomain that was previously loaded — wiping its resources and otherwise surfacing only as a log-free tenant-not-found on every request for that CUD — the drop is now logged at error level, pointing at the config vs. stored-CUD mismatch.
- The EE license-key sync no longer runs synchronously in the `FeatureFlag` constructor (on the boot thread and under the resource-distributor lock on every tenant/app reload); it now runs on the `EELicenseCheck` cron with a short jittered initial delay after startup, then daily as before. Enabled features are served from the last persisted sync in the meantime, so feature gating is unchanged (an app that has not synced yet reads as no EE features — exactly what a key-less sync persists — and `PUT /ee/license` still syncs inline); the only behavioural change is that an app created or updated at runtime first reports its paid-usage stats on the next cron pass rather than immediately.
- Adds `max_concurrent_requests_per_cud` (SaaS-protected, `0` = off) and `concurrency_cap_reserved_pool_percent` (base config, default 25): once the request pool has less than the reserved share of free threads, a connection URI domain above its cap gets `429` immediately instead of a thread; below that, no request is ever rejected. Only requests that pass the API-key check for an existing app are charged to a connection URI domain's cap; requests to routes without an API-key check (e.g. `/hello`, `/livez`, `/.well-known/jwks.json`) and requests naming an app that does not exist only count toward saturation and are never capped, so unauthenticated traffic cannot use up another domain's cap. Requests on the admin connector skip the cap entirely and do not count toward saturation.
- `GET /requests/stats` now also reports `concurrentRequestsRejected` (requests 429'd by the concurrency cap since process start) and `concurrentRequestsInFlight` (requests charged to the domain's cap that are in flight); a rejection is logged at most once per connection URI domain per minute. `concurrentRequestsInFlight` is CUD-wide (the cap is per connection URI domain), so every app in the same CUD reports the same value — scrapers should aggregate it per-CUD, not sum it across an app list.
- Fix: WebAuthN.updateUserEmail resolved the user-id mapping on a second pooled connection; the lookup now runs on the transaction's own connection.
- Fixes a slow WebAuthn sign-in lookup that read every credential of the app. Sign-in now finds the credential
  by its relying party too, so a credential registered for another relying party returns
  `CREDENTIAL_NOT_FOUND_ERROR` instead of `INVALID_AUTHENTICATOR_ERROR`.
- In-memory storage: WebAuthn sign-up and sign-in only accept generated options from the request's tenant,
  matching PostgreSQL.
- A core config value that is a JSON object or array (for example `"access_token_validity": {}` in a create/update app or tenant request, or a map in `config.yaml`) is now rejected as an invalid config (HTTP 400) instead of failing with an `UnsupportedOperationException` (HTTP 500).
- Container security scan: pin `org.bouncycastle:bcprov-jdk18on` to 1.85 (CVE-2026-8763), and pull the base image on every container build so OS security patches land in each release/dev image.
- Environment variables are now also applied to boxed `Long`, `Boolean`, `Float` and `Double` config fields, not only to primitives and boxed `Integer`.
- Fix: WebAuthN.signIn resolved the user-id mapping on a second pooled connection; the lookup now runs on the transaction's own connection.
- Session verify on CDI < 5.6 (when it updates the session), OAuth non-rotating refresh and the in-memory passwordless device creation now run at the default READ COMMITTED isolation level instead of REPEATABLE READ. The first two already lock the session / token row with `SELECT ... FOR UPDATE`, so a concurrent request now waits and reads the latest row instead of failing with a serialization error and retrying.
- Adds a test-only connection-pool guard (in-memory + postgresql): a call chain that holds one connection and borrows a second from the same pool — the nested-acquisition pool-exhaustion pattern — is detected in tests. Warns by default while the existing instances are cleaned up; an opt-in flag makes it fail fast.
- The nested same-pool connection-acquisition guard now fails fast by default.
- A session create now writes one activity-log row instead of two: an unthrottled `session_create` with the session handle and SuperTokens user ids; the untyped `session_created` event is no longer written. Anyone querying `activity_log` directly (for example SIEM exports or audit queries) should note the rename: rows previously written as `session_created` are now `session_create`.
- Fix: `EmailPassword.consumeResetPasswordToken` no longer borrows a second pooled connection inside its transaction (new `AuthRecipe.getUserById_Transaction` and `listPrimaryUsersByEmail/PhoneNumber_Transaction` reads).
- Fixes role revocation returning UNKNOWN_ROLE_ERROR for tenants with their own storage: role existence is now checked against the app-level storage before the tenant transaction, mirroring how role assignment works
- Adds test-only, per-request transaction and commit counters to the in-memory storage (transactions opened, writing commits, auto-commit writes), and a baseline test that pins today's counts for the hot session, sign-up / sign-in and read APIs. No production behaviour change.
- User id mapping lookups (`UserIdMapping.getUserIdMapping`) are now plain autocommit reads instead of a transaction around a single read, so get user by id, user metadata get, session create and refresh each open one transaction fewer. In-memory storage: the WebAuthn part of a user lookup no longer opens a transaction, matching PostgreSQL.
- Non-rotating OAuth refresh no longer holds multiple DB connections per request: the token-revocation read now runs on the request's existing transaction connection, and token re-signing serves the pre-warmed signing-key caches instead of opening a nested transaction — removing the hold-and-wait pool exhaustion under load.
- Adds a regression test asserting a non-rotating OAuth refresh borrows at most one DB connection at a time.
- Non-rotating OAuth refresh: revoking a locally revoked token at the provider now checks the client on the request's transaction connection, and verifying the re-signed access token reads the signing keys from cache only, so neither borrows a second DB connection.

## [12.3.1]

### Security

- SAML callback replay hardening (GHSA-3r7x-rhvc-fw28): the callback RelayState is now single-use, every assertion is consumed at most once (new `saml_consumed_assertions` table), and the response is bound to the login via InResponseTo and Destination/Recipient pinning — closing the SP- and IdP-initiated replay windows.
- SAML: a client can carry an optional ACS-URL allow-list (`acsURLs`). When set, the login's ACS URL (SP-initiated) and the response Destination/`SubjectConfirmationData.Recipient` (IdP-initiated) must be a member — extending Destination/Recipient pinning to the IdP-initiated path, which previously had no anchor. The list is required when IdP-initiated login is enabled: it is checked on every client create/update, and IdP-initiated logins for an existing client without one are refused until it is set. (GHSA-3r7x-rhvc-fw28 follow-up)
- SAML: identity and audience are taken from a single validated assertion, which must also carry a signed `Recipient` matching the ACS URL, so an assertion issued to a different Service Provider can no longer supply the authenticated identity. `saml_sp_entity_id` keeps its default `https://saml.supertokens.com` (GHSA-wfg2-vqfg-rqh6).
- Multitenancy: an app-scoped API key can no longer rewrite its parent connectionUriDomain's credentials to take over sibling apps (GHSA-4rf2-xqvf-8rcx).
- WebAuthn: sign-in is scoped to the requested tenant, so a passkey registered in one tenant is no longer accepted at another (GHSA-6v34-w48w-44rc).
- Sessions: session creation is serialized with account unlink under the same per-user lock, so a session created concurrently with unlink can no longer survive its revocation (GHSA-2pc4-vw9j-454c).

### Migration

The SAML replay hardening adds two columns to `saml_relay_state` and the `saml_consumed_assertions` table. The core applies them at startup (`CREATE TABLE` / `ADD COLUMN IF NOT EXISTS`), so an in-place upgrade needs no manual step; large PostgreSQL deployments can pre-apply `migration-scripts/v9.9.1.sql` (supertokens-postgresql-plugin 9.9.1). Additive and online-safe.

## [12.3.0]

- Adds an `activity_log` lifecycle/activity event ledger: user creation, import, deletion, account (un)linking, tenant (dis)association and semantic activity events (`sign_in`, `token_refresh`, `session_create`, `sign_out`, `oauth_token_exchange`, `oauth_authorize`) are written atomically with their mutation, enforced by a compile-time AspectJ audit guard on raw `startTransaction`. New protected configs `activity_log_retention_days` (default 31) and `activity_log_throttle_enabled` (default `true`).
- `GET /users/count` serves an exact `anchor + fold` of the ledger instead of recomputing per request. From CDI 5.7 this is the default single-tenant behaviour (carrying `approximate`/`asOf`); CDI 5.6 keeps its released contract where the ledger value is opt-in via `allowApproximate=true`; older CDI is unchanged.
- `user_last_active` is now derived by the new `RollupUserLastActive` cron folding activity events (its sole writer); `ActiveUsers.updateLastActive` only appends throttled events, so MAU counts reflect activity within a rollup interval.
- Active-user activity and its projection now live on the user's own storage (not the app-public tenant), and active-user counts (`GET /users/count/active`, telemetry MAU) sum across every storage backing the app, so a user on a tenant with its own database is counted correctly.
- In-memory (SQLite) parity for the ledger and rollup storage contract (transactional audit insert, last-active fold/reconcile, windowed event read, and the connection-taking sign-up/tenant-removal variants).

### Migration

The `activity_log.payload` column changes from `TEXT` to `JSONB` (structured lifecycle-event payloads). Applied automatically at startup by the core (guarded and idempotent — skipped when the column is already `JSONB`), so an in-place upgrade needs no manual step. The canonical SQL is in supertokens-postgresql-plugin `migration-scripts/v9.9.0.sql`.

**Large-deployment note:** this is an `ALTER COLUMN ... TYPE JSONB` on the partitioned `activity_log` parent, which rewrites every partition under an `ACCESS EXCLUSIVE` lock. On a large `activity_log` run the migration script *before* upgrading to avoid a startup stall (all historical payloads are `NULL`, so the cast is a pure type rewrite).

```sql
ALTER TABLE activity_log ALTER COLUMN payload TYPE JSONB USING payload::jsonb;
```

## [12.2.0]

- **Upgrade note: the core now verifies the database schema at startup and, with `schema_check_strict_mode: true` (default), refuses to start until the manual migrations from the CHANGELOGs are applied**
- Verifies the database schema at startup: missing tables/columns are reported with the SQL to add them; mismatched tenant databases refuse queries until migrated (re-checked every minute), or only log with `schema_check_strict_mode: false`
- Session refresh no longer holds two DB connections at once, which deadlocked the pool at `connection_pool_size` concurrent refreshes
- Signing-key lookups during token minting no longer open a nested transaction
- Signing-key cache refresh is single-flight; readers serve the still-valid cached keys during rotation
- Dashboard session expiry is now enforced at verification time (GHSA-w9fp-wv6g-pqv8)
- Fixes the SAML login redirect when the IdP URL already contains a query string
- Fixes config updates being wrongly rejected as conflicting when affected tenants inherit the changed values
- Bulk import runs on a dedicated connection pool instead of borrowing from the live pool; failed chunks roll back to a savepoint and retries are bounded
- Adds a regression test for the duplicate signing-key race on concurrent rotation (fixed in postgresql-plugin 9.8.0)
- Corrects the 12.1.0 migration note: the `session_info` columns are a manual step
- Updates the OTel javaagent to 2.29.0 and pins httpclient5/httpcore5 (CVE fixes)
- Upgrades the embedded Tomcat to 11.0.25 to clear three critical CVEs (CVE-2026-65182, CVE-2026-65905, CVE-2026-68525)

### Migration

Applied automatically at startup (PostgreSQL >= 14). On large deployments already running 9.7.x, run
the postgresql-plugin's `migration-scripts/v9.8.0.sql` ahead of the upgrade so the first dashboard
search doesn't wait on it (safe to run online; `ANALYZE` samples the table, it does not scan it):

```sql
CREATE STATISTICS IF NOT EXISTS st_recipe_user_tenants_search_domain
  ON (lower(split_part(account_info_value, '@', 2))) FROM recipe_user_tenants;
CREATE STATISTICS IF NOT EXISTS st_recipe_user_tenants_search_tparty
  ON (lower(account_info_value)) FROM recipe_user_tenants;
ANALYZE recipe_user_tenants;
```

## [12.1.1]

- In-memory (SQLite) dashboard user search (`getUsers_new`) now mirrors the postgresql storage's sargable prefix arms and adds matching partial indexes on `recipe_user_tenants`.

### Migration

Created/swapped automatically at startup; on large `recipe_user_tenants` tables pre-create them with
`CREATE INDEX CONCURRENTLY` before upgrading to avoid a lock (note the transient two-index window on the account-info
family). Canonical script: supertokens-postgresql-plugin
[`migration-scripts/v9.7.1.sql`](https://github.com/supertokens/supertokens-postgresql-plugin/blob/master/migration-scripts/v9.7.1.sql)
(run with psql autocommit, not in one transaction).

```sql
-- opclass swap of the account-info index (create the successor concurrently, then drop the predecessor)
CREATE INDEX CONCURRENTLY IF NOT EXISTS idx_recipe_user_tenants_account_info_pattern ON recipe_user_tenants
  (app_id, tenant_id, account_info_type, account_info_value text_pattern_ops);
DROP INDEX CONCURRENTLY IF EXISTS idx_recipe_user_tenants_account_info;
-- partial indexes for the email-domain and case-insensitive provider arms
CREATE INDEX CONCURRENTLY IF NOT EXISTS idx_recipe_user_tenants_search_domain ON recipe_user_tenants
  (app_id, tenant_id, lower(split_part(account_info_value, '@', 2)) text_pattern_ops)
  WHERE account_info_type = 'email';
CREATE INDEX CONCURRENTLY IF NOT EXISTS idx_recipe_user_tenants_search_tparty ON recipe_user_tenants
  (app_id, tenant_id, lower(account_info_value) text_pattern_ops)
  WHERE account_info_type = 'tparty';
```

## [12.1.0]

- Support for CDI version `5.6`
- Updated plugin interface version to `9.0`
- Adds `refresh_token_rotation_grace_period` config (seconds, default 30, range 0-300, app-level): how long the
  previously active refresh token remains accepted after a rotation
- Adds `access_token_validity_jitter` config (fraction, default 0.05, range 0-0.25, app-level): access token validity
  is randomly shortened by up to this fraction when minted at session creation and refresh (never lengthened; token
  regeneration keeps the original expiry); set to 0 to disable
- Adds `recent_token_reuse_behaviour` config (`TOKEN_THEFT` (default) | `UNAUTHORISED`, config.yaml only): how reuse
  of a recently rotated-out refresh token is reported; the session is revoked regardless
- On CDI >= 5.6, session refresh rotates the refresh token within the refresh transaction, accepts the previous token
  during the grace period, and revokes the session on reuse outside it
- On CDI >= 5.6, `POST /recipe/session` and `POST /recipe/session/refresh` accept an optional shorten-only
  `accessTokenValidity` (milliseconds) override for the minted access token; out-of-range values are rejected with 400
- On CDI >= 5.6, session verification is stateless: `/recipe/session/verify` never writes to the database or returns
  a replacement access token, and reports stored-payload changes via `payloadUpdateAvailable` when `checkDatabase` is
  set
- On CDI >= 5.6, `/recipe/session/verify` can only be called from the public tenant
- Adds an opt-in `allowApproximate=true` query param to `GET /users/count` (CDI 5.6) serving a cached per-tenant
  count plus a live delta, with new `approximate` / `asOf` response fields; default behavior is unchanged
- Test-only: the 1M-user stress-test suite seeds OAuth data and measures the OAuth-dependent paths
- Test-only: the 1M-user stress-test suite runs a separate leg per migration mode (LEGACY and MIGRATED)
- Test-only: pins the token-regeneration invariants (in-place re-issue, DB-only update for expired input, no
  rotation-state access)

### Migration

**Manual step required — NOT applied automatically.** The core only creates tables that do not exist yet
(`CREATE TABLE IF NOT EXISTS`); it never adds columns to an existing table. On any database created by a core older
than 12.1.0, run the following **before** starting the new core (from 12.1.2 the core detects the missing
columns at startup: with the default `schema_check_strict_mode: true` it **refuses to start** until they exist,
with `false` it logs them and session APIs fail with a schema-mismatch message pointing at the logs;
12.1.0/12.1.1 start silently and fail every session API with `column prev_refresh_token_hash_2 does not exist`):

```sql
ALTER TABLE session_info ADD COLUMN IF NOT EXISTS prev_refresh_token_hash_2 VARCHAR(128);
ALTER TABLE session_info ADD COLUMN IF NOT EXISTS refresh_token_rotated_at BIGINT;
```

Both columns are nullable; no backfill is required. The new `oauth_m2m_token_stats` rollup table *is* created
automatically at startup (the legacy `oauth_m2m_tokens` table drains via the existing 31-day retention sweep).

## [12.0.10]

- fixes a SAML XML Signature Wrapping authentication bypass
- adds additive indexes and smaller DB optimizations to speed up user listing, counting and other oauth session revocation. **Operators of large deployments should pre-create these indexes with
`CREATE INDEX CONCURRENTLY` before upgrading** 

### Migration

Adds additive indexes, created on fresh databases and backfilled on
existing ones at startup via

``` sql

CREATE INDEX IF NOT EXISTS idx_recipe_user_account_infos_app_primary_user ON recipe_user_account_infos 
(app_id, primary_user_id);

CREATE INDEX IF NOT EXISTS idx_recipe_user_account_infos_account_info ON recipe_user_account_infos 
(app_id, account_info_type, account_info_value);

CREATE INDEX IF NOT EXISTS oauth_session_client_id_index on oauth_sessions (app_id, client_id);

CREATE INDEX IF NOT EXISTS oauth_session_session_handle_index on oauth_sessions (app_id, session_handle);
```

No table or column changes. **Operators of large deployments should pre-create these indexes with
`CREATE INDEX CONCURRENTLY` before upgrading**, so the startup DDL is a no-op and does not hold a table lock
during a long index build.

## [12.0.9]

- Enforces the 31-day activity log retention on the in-memory (SQLite) store via a direct delete in the
  partition maintenance hook (it previously kept entries for the lifetime of the process)
- Fixes user pagination truncating (newest-first) or never terminating (oldest-first) after bulk-importing linked
  users whose per-method `time_joined` values diverge. Bulk import now normalizes each linked group's
  `primary_or_recipe_user_time_joined` to the group's `MIN(time_joined)` after all login methods are inserted,
  restoring the keyset-pagination invariant (see supertokens-core#1347)
- Adds `updateTimeJoinedForPrimaryUsers_Transaction` to `AuthRecipeSQLStorage`
- Fixes bulk import endlessly retrying users whose external user ID is already mapped; such imports now fail with `E031`
- Test-only: the 1M-user stress-test suite now records non-OK results per seeding step and fails the run at the end if
  any step errored, and its workflow can be triggered manually via `workflow_dispatch`
- Test-only: the 1M-user stress-test suite now measures the scale-sensitive query paths (paginated listing, user
  counts, dashboard search, third-party sign-in, linked-user email/phone updates, tenant association, account
  link-check/unlink/delete, active-user counts, feature-flag usage stats, role listing/deletion, TOTP verification with
  many used codes, and email-verification/delete for id-mapped users) against the 1M-user state, renders them in the
  workflow "Stress Test Results" table, and fails the run when a step exceeds an env-overridable per-step duration
  budget
- Test-only: the 1M-user stress-test suite now harvests `pg_stat_statements` — snapshotting the ingest profile when
  seeding finishes (then resetting) and the steady-state read/query profile at the end — renders per-phase tables (top
  statements by total execution time and every statement that spilled to temp) into `stats.json` and the workflow step
  summary, and fails the run when a read-phase statement writes more than an env-overridable number of temp blocks
- Test-only: the 1M-user stress-test suite now runs the measured read-path steps at two dataset sizes (a ~100k-user
  checkpoint mid-seed and the full 1M) and asserts the per-step cost ratio `time(1M)/time(100k)` against an
  env-overridable per-class bound (O(1) steps ≤ 3×, O(n) steps ≤ 15×) — a hardware-independent check for superlinear
  scaling that the absolute duration budgets can't catch; the small/large/ratio columns are rendered in the workflow
  "Stress Test Results" table and the run fails when a step's ratio exceeds its bound
  (default 10k ≈ 80 MB)
- Test-only: the 1M-user stress-test suite now enforces per-step duration budgets as hard timeouts (each measured step
  is raced against its budget, so a hung step fails the run at its budget with the step name instead of hanging until
  the job timeout) and guards the pagination full-walk steps against non-termination and silent truncation (aborting on
  a repeated pagination token or a runaway page count, and asserting the walk visited the whole dataset within 1% of the
  tenant's user count); timed-out and failed steps are recorded in `stats.json` and surfaced in the workflow "Stress
  Test Results" table with their failure reason, and `supertokens-node` is pinned to an exact version for
  reproducibility
- Test-only: the 1M-user stress-test suite now runs the measured read-path steps collect-and-continue — a guard
  violation, timeout or thrown error records that step as failed and the run moves on to the next step instead of
  aborting at the first failure, so one run surfaces every read-path failure at once (seeding failures stay immediately
  fatal). A timed-out step is now aborted cooperatively (the pagination walk checks the step's abort signal each
  iteration and stops issuing requests) so it can't keep hitting the core and polluting later measurements; a step that
  failed on one of the two dataset sizes reports its scaling ratio as `n/a`; steps that ran after an earlier failure are
  flagged in the "Stress Test Results" table as possibly tainted; the pagination completeness-guard failure now reports
  the terminal page's pagination token and first/last `(timeJoined, userId)`; and an end-of-run stage fails the job
  listing every failed step

### Migration

Adds three additive indexes, created on fresh databases and backfilled on existing ones at startup via

``` sql

CREATE INDEX IF NOT EXISTS idx_recipe_user_tenants_tenant_recipe_user on recipe_user_tenants (app_id, tenant_id, 
recipe_user_id);

CREATE INDEX IF NOT EXISTS app_id_to_user_id_linked_flag_index on app_id_to_user_id (app_id, user_id, 
is_linked_or_is_a_primary_user);

CREATE INDEX IF NOT EXISTS idx_primary_user_tenants_tenant_primary on primary_user_tenants (app_id, tenant_id, 
primary_user_id);

```

No table or column changes. **Operators of very large deployments should pre-create these three indexes with
`CREATE INDEX CONCURRENTLY` before upgrading**, so the startup DDL is a no-op and does not hold a table lock
during a long index build.

## [12.0.8]

- Security improvements around api-key/ip allow list handling
- Adds `supertokens_min_cdi_version` config to reject requests using a CDI version below a configured minimum
- Adds CDI 5.5: webauthn sign-in options are single-use — consumed atomically on successful sign in (replay returns
  `OPTIONS_NOT_FOUND_ERROR`); requests on CDI <= 5.4 are unaffected. Requires SDKs on CDI 5.5 to verify each assertion
  exactly once (see supertokens-core#1195)
- Adds `removeOptions_Transaction` to `WebAuthNSQLStorage` (plugin-interface addition; needs a plugin-interface version
  bump at release)
- Fixes OAuth2 response code in case of malformed/invalid input (e.g. missing `client_id` or `redirect_uri`) to be 400
  instead of 500
- Optimizes Bulk Import to not create a separate connection pool when there is no work to be done
- Optimizes MAU counting query

## [12.0.7]

- Fix no-op account info updates

## [12.0.6]

- Upgrade dependencies to go beyond known CVE's.
- Test-only: the migration-mode variants of the account-linking test skip the in-memory storage, which does not
  honor `migration_mode` from config (hardcoded `MIGRATED`); mode-dependent coverage for that flow runs in the
  postgresql matrix

## [12.0.5]

- Fixes otel init without java agent (with the fresh otel sdk)
- Resolves the OTel service name from ECS container metadata when available
- Fixes a 12.0.0 regression of `linkAccounts` to be idempotent when the recipe user is already the target primary user:
  in non-`LEGACY` migration modes this case now returns `accountsAlreadyLinked=true` (matching pre-12.0 and `LEGACY` behaviour)
  instead of throwing `CannotLinkSinceRecipeUserIdAlreadyLinkedWithAnotherPrimaryUserIdException`
- The `migration_mode` transition to `MIGRATED` now also requires the backfill completeness scan
  (`verifyBackfillCompleteness`) to report zero inconsistent users, in addition to `pendingUsers == 0`, so users
  missing reservation rows can no longer be stranded once reads leave the old tables
- Changing `migration_mode` on an existing tenant (via the multitenancy CRUD endpoint) now takes effect on the
  live storage instance without a core restart
- Users signed up while `migration_mode` is `LEGACY` are no longer permanently skipped by the reservation-tables
  backfill

## [12.0.4]

- Fixes an issue with deleting user-id mapped users

## [12.0.3]

- Adds an append-only `activity_log` audit log; a `user_last_active` event is now written to it whenever a user's last-active timestamp is updated
- Adds the `CleanupActivityLogPartitions` cron that maintains the `activity_log` month-partitions (pre-creates upcoming months, drops a partition once its whole month is older than 31 days)
- Removes the external `AuditLogSink` plugin mechanism

### Migration

The `activity_log` table DDL is in [SCHEMA-REWORK.md](SCHEMA-REWORK.md#pre-flight).

## [12.0.2]

- Fix: Protection against SAML XML signature wrapping (XSW) attack.

## [12.0.1]

- Fix: Allow new CUDs to be created as MIGRATED

## [12.0.0]

- Fix: SAML attribute values with `xsi:type="xsd:string"` are no longer silently dropped
- Fix: SAML email extraction now checks `mail` and `email` claim attributes in addition to the WS-Federation URI claim and NameID
- Fix: fixes permission issues with the installer's jre
- Fix: upgrade embedded tomcat and the OTEL related libs because of security vulnerabilities

- Lowers default transaction isolation level from SERIALIZABLE to READ_COMMITTED
- Adds per-tenant `migration_mode` config with a state-machine validator for staged schema migration
- Adds `BackfillReservationTables` cron job for online backfill
- Adds `GET /migration/mode` and `GET /migration/backfill/progress` operator endpoints
- Adds offline migration SQL scripts in `supertokens-postgresql-plugin/migration-scripts/`
- Rewrites conflict detection for `makePrimaryUser`, `linkAccounts`, and `updateEmail` using `LockedUser` interfaces
- Throttles `user_last_active` upserts on session refresh
- Storages now warm up in parallel during boot

### Migration

See [SCHEMA-REWORK.md](SCHEMA-REWORK.md) for the operator runbook; the full schema DDL is in its [Pre-flight](SCHEMA-REWORK.md#pre-flight) section.

## [11.4.4]

- Fix: adds the otel-javaagent to the installed distribution
- Fix: validate licenseKey field to reject misspelled or malformed input

## [11.4.3]

- Fix: uses the right transaction isolation level with oauth2 refresh tokens to avoid false-positive conflicts at DB
  level

## [11.4.2]

- Fixes Tenant/App/CUD APIs to not to lock the whole world for a read
- Fixes concurrency issue with oauth refresh tokens

## [11.4.1]

- Fixes OTEL initialization when there is no javaagent
- Fixes a thread-leak issue with Bulk Migration

## [11.4.0]

- Exposes bulk query APIs for usermetadata and TOTP

## [11.3.3]

- Catches and logs RuntimeException while initializing SAML
- Fixes SAML request signing

## [11.3.2]

- Adds more tests to webauthn
- Regenerates `implementationDependencies.json`
- Adds support for Android native origins (those starting with `android:apk-key-hash:`) in WebAuthn

## [11.3.1]

- Fixes request context for SAML to support all login types on IDP

## [11.3.0]

- Adds SAML features
- Fixes potential deadlock issue with `TelemetryProvider`
- Adds DeadlockLogger as an utility for discovering deadlock issues

### Migration

```sql
CREATE TABLE IF NOT EXISTS saml_clients (
    app_id VARCHAR(64) NOT NULL DEFAULT 'public',
    tenant_id VARCHAR(64) NOT NULL DEFAULT 'public',
    client_id VARCHAR(256) NOT NULL,
    client_secret TEXT,
    sso_login_url TEXT NOT NULL,
    redirect_uris TEXT NOT NULL,
    default_redirect_uri TEXT NOT NULL,
    idp_entity_id VARCHAR(256) NOT NULL,
    idp_signing_certificate TEXT NOT NULL,
    allow_idp_initiated_login BOOLEAN NOT NULL DEFAULT FALSE,
    enable_request_signing BOOLEAN NOT NULL DEFAULT FALSE,
    created_at BIGINT NOT NULL,
    updated_at BIGINT NOT NULL,
    CONSTRAINT saml_clients_pkey PRIMARY KEY(app_id, tenant_id, client_id),
    CONSTRAINT saml_clients_idp_entity_id_key UNIQUE (app_id, tenant_id, idp_entity_id),
    CONSTRAINT saml_clients_app_id_fkey FOREIGN KEY(app_id) REFERENCES apps (app_id) ON DELETE CASCADE,
    CONSTRAINT saml_clients_tenant_id_fkey FOREIGN KEY(app_id, tenant_id) REFERENCES tenants (app_id, tenant_id) ON DELETE CASCADE
);

CREATE INDEX IF NOT EXISTS saml_clients_app_id_tenant_id_index ON saml_clients (app_id, tenant_id);

CREATE TABLE IF NOT EXISTS saml_relay_state (
    app_id VARCHAR(64) NOT NULL DEFAULT 'public',
    tenant_id VARCHAR(64) NOT NULL DEFAULT 'public',
    relay_state VARCHAR(256) NOT NULL,
    client_id VARCHAR(256) NOT NULL,
    state TEXT,
    redirect_uri TEXT NOT NULL,
    created_at BIGINT NOT NULL,
    expires_at BIGINT NOT NULL,
    CONSTRAINT saml_relay_state_pkey PRIMARY KEY(app_id, tenant_id, relay_state),
    CONSTRAINT saml_relay_state_app_id_fkey FOREIGN KEY(app_id) REFERENCES apps (app_id) ON DELETE CASCADE,
    CONSTRAINT saml_relay_state_tenant_id_fkey FOREIGN KEY(app_id, tenant_id) REFERENCES tenants (app_id, tenant_id) ON DELETE CASCADE
);

CREATE INDEX IF NOT EXISTS saml_relay_state_app_id_tenant_id_index ON saml_relay_state (app_id, tenant_id);
CREATE INDEX IF NOT EXISTS saml_relay_state_expires_at_index ON saml_relay_state (expires_at);

CREATE TABLE IF NOT EXISTS saml_claims (
    app_id VARCHAR(64) NOT NULL DEFAULT 'public',
    tenant_id VARCHAR(64) NOT NULL DEFAULT 'public',
    client_id VARCHAR(256) NOT NULL,
    code VARCHAR(256) NOT NULL,
    claims TEXT NOT NULL,
    created_at BIGINT NOT NULL,
    expires_at BIGINT NOT NULL,
    CONSTRAINT saml_claims_pkey PRIMARY KEY(app_id, tenant_id, code),
    CONSTRAINT saml_claims_app_id_fkey FOREIGN KEY(app_id) REFERENCES apps (app_id) ON DELETE CASCADE,
    CONSTRAINT saml_claims_tenant_id_fkey FOREIGN KEY(app_id, tenant_id) REFERENCES tenants (app_id, tenant_id) ON DELETE CASCADE
);

CREATE INDEX IF NOT EXISTS saml_claims_app_id_tenant_id_index ON saml_claims (app_id, tenant_id);
CREATE INDEX IF NOT EXISTS saml_claims_expires_at_index ON saml_claims (expires_at);
```

## [11.2.1]

- Fixes deadlock issue with `ResourceDistributor`
- Fixes race issues with Refreshing OAuth token

## [11.2.0]

- Adds opentelemetry-javaagent to the core distribution

## [11.1.1]

- Updates tomcat-embed to 11.0.12 because of security vulnerabilities

## [11.1.0]

- Adds hikari logs to opentelemetry
- Fetches core and plugin config from env
- Open Telemetry configuration is now optional
- Migrates API calls from supertokens.io to supertokens.com

## [11.0.5]

- Adds all logs to telemetry which were logged with `io/supertokens/output/Logging.java`
- Upgrades the embedded tomcat to 11.0.8 because of security vulnerabilities
- Adds back previously removed `implementationDependencies.json`, but now it is generated by the build process

## [11.0.4]

- Fixes user to roles association in bulk import users when the user is not a primary user

## [11.0.3]

- Fixes BatchUpdateException checks and error handling to prevent bulk import users stuck in `PROCESSING` state
- Adds more DEBUG logging to the bulk import users process

## [11.0.2]

- Fixes `AuthRecipe#getUserByAccountInfo` to consider the tenantId instead of the appId when fetching the webauthn user

## [11.0.1]

- Upgrades the embedded tomcat 11.0.6 and logback classic to 1.5.13 because of security vulnerabilities

## [11.0.0]

- Migrates tests to Github Actions
- Updates JRE to 21.

## [10.1.4]

- Fixes bulk migration user roles association when there is no external userId assigned to the user
- Bulk migration now actually uses the `isVerified` field's value in the loginMethod input
- Fixes nullpointer exception in bulk migration error handling in case of null external user id

## [10.1.3]

- Version bumped for re-release

## [10.1.2]

- Adds user_id index to the user roles table
- Adds more debug logging to bulk migration
- Adds more tests to bulk migration

### Migration

If using PostgreSQL, run the following SQL script:

```sql
CREATE INDEX IF NOT EXISTS user_roles_app_id_user_id_index ON user_roles (app_id, user_id);
```

If using MySQL, run the following SQL script:
```sql
CREATE INDEX user_roles_app_id_user_id_index ON user_roles (app_id, user_id);
```


## [10.1.1]

- Adds debug logging for the bulk migration process
- Bulk migration users upload now returns the ids of the users.
- Bulk Migration now requires Account Linking to be enabled only if the input data justifies it
- Speed up Bulk Migration's account linking and primary user making

## [10.1.0]

- Adds Webauthn (Passkeys) support to core
- Adds APIs:
  - GET `/recipe/webauthn/user/credential/`
  - GET `/recipe/webauthn/user/credential/list`
  - GET `/recipe/webauthn/options`
  - GET `/recipe/webauthn/user/recover`
  - POST `/recipe/webauthn/options/register`
  - POST `/recipe/webauthn/options/signin`
  - POST `/recipe/webauthn/user/credential/register`
  - POST `/recipe/webauthn/signup`
  - POST `/recipe/webauthn/signin`
  - POST `/recipe/webauthn/user/recover/token`
  - POST `/recipe/webauthn/user/recover/token/consume`
  - PUT `/recipe/webauthn/user/email`
  - DELETE `/recipe/webauthn/user/credential/remove`
  - DELETE `/recipe/webauthn/options/remove`
- Adds additional indexing for `emailverification_verified_emails`
- Introduces `bulk_migration_batch_size` core config
- Introduces `BULK_MIGRATION_CRON_ENABLED` environment variable to control the bulk migration cron job

### Migration

If using PostgreSQL, run the following SQL script:

```sql

CREATE INDEX IF NOT EXISTS emailverification_verified_emails_app_id_email_index ON emailverification_verified_emails
(app_id, email);

CREATE TABLE IF NOT EXISTS webauthn_account_recovery_tokens (
    app_id VARCHAR(64) DEFAULT 'public' NOT NULL,
    tenant_id VARCHAR(64) DEFAULT 'public' NOT NULL,
    user_id CHAR(36) NOT NULL,
    email VARCHAR(256) NOT NULL,
    token VARCHAR(256) NOT NULL,
    expires_at BIGINT NOT NULL,
    CONSTRAINT webauthn_account_recovery_token_pkey PRIMARY KEY (app_id, tenant_id, user_id, token),
    CONSTRAINT webauthn_account_recovery_token_user_id_fkey FOREIGN KEY (app_id, tenant_id, user_id) REFERENCES
    all_auth_recipe_users(app_id, tenant_id, user_id) ON DELETE CASCADE
);

CREATE TABLE IF NOT EXISTS webauthn_credentials (
    id VARCHAR(256) NOT NULL,
    app_id VARCHAR(64) DEFAULT 'public' NOT NULL,
    rp_id VARCHAR(256) NOT NULL,
    user_id CHAR(36),
    counter BIGINT NOT NULL,
    public_key BYTEA NOT NULL,
    transports TEXT NOT NULL,
    created_at BIGINT NOT NULL,
    updated_at BIGINT NOT NULL,
    CONSTRAINT webauthn_credentials_pkey PRIMARY KEY (app_id, rp_id, id),
    CONSTRAINT webauthn_credentials_user_id_fkey FOREIGN KEY (app_id, user_id) REFERENCES webauthn_users
    (app_id, user_id) ON DELETE CASCADE
);

CREATE TABLE IF NOT EXISTS webauthn_generated_options (
    app_id VARCHAR(64) DEFAULT 'public' NOT NULL,
    tenant_id VARCHAR(64) DEFAULT 'public'NOT NULL,
    id CHAR(36) NOT NULL,
    challenge VARCHAR(256) NOT NULL,
    email VARCHAR(256),
    rp_id VARCHAR(256) NOT NULL,
    rp_name VARCHAR(256) NOT NULL,
    origin VARCHAR(256) NOT NULL,
    expires_at BIGINT NOT NULL,
    created_at BIGINT NOT NULL,
    user_presence_required BOOLEAN DEFAULT false NOT NULL,
    user_verification VARCHAR(12) DEFAULT 'preferred' NOT NULL,
    CONSTRAINT webauthn_generated_options_pkey PRIMARY KEY (app_id, tenant_id, id),
    CONSTRAINT webauthn_generated_options_tenant_id_fkey FOREIGN KEY (app_id, tenant_id) REFERENCES tenants
    (app_id, tenant_id) ON DELETE CASCADE
);

CREATE TABLE IF NOT EXISTS webauthn_user_to_tenant (
    app_id VARCHAR(64) DEFAULT 'public' NOT NULL,
    tenant_id VARCHAR(64) DEFAULT 'public' NOT NULL,
    user_id CHAR(36) NOT NULL,
    email VARCHAR(256) NOT NULL,
    CONSTRAINT webauthn_user_to_tenant_email_key UNIQUE (app_id, tenant_id, email),
    CONSTRAINT webauthn_user_to_tenant_pkey PRIMARY KEY (app_id, tenant_id, user_id),
    CONSTRAINT webauthn_user_to_tenant_user_id_fkey FOREIGN KEY (app_id, tenant_id, user_id) REFERENCES
    all_auth_recipe_users(app_id, tenant_id, user_id) ON DELETE CASCADE
);

CREATE TABLE IF NOT EXISTS webauthn_users (
    app_id VARCHAR(64) DEFAULT 'public' NOT NULL,
    user_id CHAR(36) NOT NULL,
    email VARCHAR(256) NOT NULL,
    rp_id VARCHAR(256) NOT NULL,
    time_joined BIGINT NOT NULL,
    CONSTRAINT webauthn_users_pkey PRIMARY KEY (app_id, user_id),
    CONSTRAINT webauthn_users_user_id_fkey FOREIGN KEY (app_id, user_id) REFERENCES app_id_to_user_id(app_id,
    user_id) ON DELETE CASCADE
);

CREATE INDEX IF NOT EXISTS webauthn_user_to_tenant_email_index ON webauthn_user_to_tenant (app_id, email);
CREATE INDEX IF NOT EXISTS webauthn_user_challenges_expires_at_index ON webauthn_generated_options (app_id, tenant_id, expires_at);
CREATE INDEX IF NOT EXISTS webauthn_credentials_user_id_index ON webauthn_credentials (user_id);
CREATE INDEX IF NOT EXISTS webauthn_account_recovery_token_token_index ON webauthn_account_recovery_tokens (app_id, tenant_id, token);
CREATE INDEX IF NOT EXISTS webauthn_account_recovery_token_expires_at_index ON webauthn_account_recovery_tokens (expires_at DESC);
CREATE INDEX IF NOT EXISTS webauthn_account_recovery_token_email_index ON webauthn_account_recovery_tokens (app_id, tenant_id, email);
```

If using MySQL, run the following SQL script:

```sql
CREATE INDEX emailverification_verified_emails_app_id_email_index ON emailverification_verified_emails
(app_id, email);

CREATE TABLE IF NOT EXISTS webauthn_account_recovery_tokens (
    app_id VARCHAR(64) DEFAULT 'public' NOT NULL,
    tenant_id VARCHAR(64) DEFAULT 'public' NOT NULL,
    user_id CHAR(36) NOT NULL,
    email VARCHAR(256) NOT NULL,
    token VARCHAR(256) NOT NULL,
    expires_at BIGINT NOT NULL,
    CONSTRAINT webauthn_account_recovery_token_pkey PRIMARY KEY (app_id, tenant_id, user_id, token),
    CONSTRAINT webauthn_account_recovery_token_user_id_fkey FOREIGN KEY (app_id, tenant_id, user_id) REFERENCES
    all_auth_recipe_users(app_id, tenant_id, user_id) ON DELETE CASCADE
);

CREATE TABLE IF NOT EXISTS webauthn_credentials (
    id VARCHAR(256) NOT NULL,
    app_id VARCHAR(64) DEFAULT 'public' NOT NULL,
    rp_id VARCHAR(256) NOT NULL,
    user_id CHAR(36),
    counter BIGINT NOT NULL,
    public_key BLOB NOT NULL,
    transports TEXT NOT NULL,
    created_at BIGINT NOT NULL,
    updated_at BIGINT NOT NULL,
    CONSTRAINT webauthn_credentials_pkey PRIMARY KEY (app_id, rp_id, id),
    CONSTRAINT webauthn_credentials_user_id_fkey FOREIGN KEY (app_id, user_id) REFERENCES webauthn_users
    (app_id, user_id) ON DELETE CASCADE
);

CREATE TABLE IF NOT EXISTS webauthn_generated_options (
    app_id VARCHAR(64) DEFAULT 'public' NOT NULL,
    tenant_id VARCHAR(64) DEFAULT 'public'NOT NULL,
    id CHAR(36) NOT NULL,
    challenge VARCHAR(256) NOT NULL,
    email VARCHAR(256),
    rp_id VARCHAR(256) NOT NULL,
    rp_name VARCHAR(256) NOT NULL,
    origin VARCHAR(256) NOT NULL,
    expires_at BIGINT NOT NULL,
    created_at BIGINT NOT NULL,
    user_presence_required BOOLEAN DEFAULT false NOT NULL,
    user_verification VARCHAR(12) DEFAULT 'preferred' NOT NULL,
    CONSTRAINT webauthn_generated_options_pkey PRIMARY KEY (app_id, tenant_id, id),
    CONSTRAINT webauthn_generated_options_tenant_id_fkey FOREIGN KEY (app_id, tenant_id) REFERENCES tenants
    (app_id, tenant_id) ON DELETE CASCADE
);

CREATE TABLE IF NOT EXISTS webauthn_user_to_tenant (
    app_id VARCHAR(64) DEFAULT 'public' NOT NULL,
    tenant_id VARCHAR(64) DEFAULT 'public' NOT NULL,
    user_id CHAR(36) NOT NULL,
    email VARCHAR(256) NOT NULL,
    CONSTRAINT webauthn_user_to_tenant_email_key UNIQUE (app_id, tenant_id, email),
    CONSTRAINT webauthn_user_to_tenant_pkey PRIMARY KEY (app_id, tenant_id, user_id),
    CONSTRAINT webauthn_user_to_tenant_user_id_fkey FOREIGN KEY (app_id, tenant_id, user_id) REFERENCES
    all_auth_recipe_users(app_id, tenant_id, user_id) ON DELETE CASCADE
);

CREATE TABLE IF NOT EXISTS webauthn_users (
    app_id VARCHAR(64) DEFAULT 'public' NOT NULL,
    user_id CHAR(36) NOT NULL,
    email VARCHAR(256) NOT NULL,
    rp_id VARCHAR(256) NOT NULL,
    time_joined BIGINT NOT NULL,
    CONSTRAINT webauthn_users_pkey PRIMARY KEY (app_id, user_id),
    CONSTRAINT webauthn_users_user_id_fkey FOREIGN KEY (app_id, user_id) REFERENCES app_id_to_user_id (app_id,
    user_id) ON DELETE CASCADE
);

CREATE INDEX webauthn_user_to_tenant_email_index ON webauthn_user_to_tenant (app_id, email);
CREATE INDEX webauthn_user_challenges_expires_at_index ON webauthn_generated_options (app_id, tenant_id, expires_at);
CREATE INDEX webauthn_credentials_user_id_index ON webauthn_credentials (user_id);
CREATE INDEX webauthn_account_recovery_token_token_index ON webauthn_account_recovery_tokens (app_id, tenant_id, token);
CREATE INDEX webauthn_account_recovery_token_expires_at_index ON webauthn_account_recovery_tokens (expires_at DESC);
CREATE INDEX webauthn_account_recovery_token_email_index ON webauthn_account_recovery_tokens (app_id, tenant_id, email);
```

## [10.0.3]

- Fixes `StorageTransactionLogicException` in bulk import when not using userRoles and totpDevices in import json.
- MFA only required in Bulk Import if it's used in input data
- Fixes issue with reloading all resources when exception occurs while loading a resource, other valid resources were offloaded from the memory. Now we log the exception and continue loading other resources.
- Adds `USE_STRUCTURED_LOGGING` environment variable to control the logging format.

## [10.0.2]

- Fixes `NullPointerException` in user search API.

## [10.0.1]

- Fixes slow queries for account linking
- Masks db password in 500 response

### Migration

If using PostgreSQL, run the following SQL script:

```sql
CREATE INDEX IF NOT EXISTS emailpassword_users_email_index ON emailpassword_users (app_id, email);
CREATE INDEX IF NOT EXISTS emailpassword_user_to_tenant_email_index ON emailpassword_user_to_tenant (app_id, tenant_id, email);

CREATE INDEX IF NOT EXISTS passwordless_users_email_index ON passwordless_users (app_id, email);
CREATE INDEX IF NOT EXISTS passwordless_users_phone_number_index ON passwordless_users (app_id, phone_number);
CREATE INDEX IF NOT EXISTS passwordless_user_to_tenant_email_index ON passwordless_user_to_tenant (app_id, tenant_id, email);
CREATE INDEX IF NOT EXISTS passwordless_user_to_tenant_phone_number_index ON passwordless_user_to_tenant (app_id, tenant_id, phone_number);

CREATE INDEX IF NOT EXISTS thirdparty_user_to_tenant_third_party_user_id_index ON thirdparty_user_to_tenant (app_id, tenant_id, third_party_id, third_party_user_id);
```

If using MySQL, run the following SQL script:

```sql
CREATE INDEX emailpassword_users_email_index ON emailpassword_users (app_id, email);
CREATE INDEX emailpassword_user_to_tenant_email_index ON emailpassword_user_to_tenant (app_id, tenant_id, email);

CREATE INDEX passwordless_users_email_index ON passwordless_users (app_id, email);
CREATE INDEX passwordless_users_phone_number_index ON passwordless_users (app_id, phone_number);
CREATE INDEX passwordless_user_to_tenant_email_index ON passwordless_user_to_tenant (app_id, tenant_id, email);
CREATE INDEX passwordless_user_to_tenant_phone_number_index ON passwordless_user_to_tenant (app_id, tenant_id, phone_number);

CREATE INDEX thirdparty_user_to_tenant_third_party_user_id_index ON thirdparty_user_to_tenant (app_id, tenant_id, third_party_id, third_party_user_id);
```

## [10.0.0]

### Added

- Optimize getUserIdMappingWithEitherSuperTokensUserIdOrExternalUserId query
- Adds property `bulk_migration_parallelism` for fine-tuning the worker threads number
- Adds APIs to bulk import users
  - GET `/bulk-import/users`
  - POST `/bulk-import/users`
  - GET `/bulk-import/users/count`
  - POST `/bulk-import/users/remove`
  - POST `/bulk-import/users/import`
- Adds `ProcessBulkImportUsers` cron job to process bulk import users
- Adds multithreaded worker support for the `ProcessBulkImportUsers` cron job for faster bulk imports
- Adds support for lazy importing users

### Breaking changes

- Includes CUD in the owner field for OAuth clients

### Fixes

- Fixes issue with user id mapping while refreshing session
- Adds indexing for `session_info` table on `user_id, app_id` columns

### Migrations

For PostgreSQL, run the following SQL script:

```sql
CREATE TABLE IF NOT EXISTS bulk_import_users (
    id CHAR(36),
    app_id VARCHAR(64) NOT NULL DEFAULT 'public',
    primary_user_id VARCHAR(36),
    raw_data TEXT NOT NULL,
    status VARCHAR(128) DEFAULT 'NEW',
    error_msg TEXT,
    created_at BIGINT NOT NULL,
    updated_at BIGINT NOT NULL,
    CONSTRAINT bulk_import_users_pkey PRIMARY KEY(app_id, id),
    CONSTRAINT bulk_import_users__app_id_fkey FOREIGN KEY(app_id) REFERENCES apps(app_id) ON DELETE CASCADE
);

CREATE INDEX IF NOT EXISTS bulk_import_users_status_updated_at_index ON bulk_import_users (app_id, status, updated_at);

CREATE INDEX IF NOT EXISTS bulk_import_users_pagination_index1 ON bulk_import_users (app_id, status, created_at DESC, id DESC);

CREATE INDEX IF NOT EXISTS bulk_import_users_pagination_index2 ON bulk_import_users (app_id, created_at DESC, id DESC);

CREATE INDEX IF NOT EXISTS session_info_user_id_app_id_index ON session_info (user_id, app_id);
```

For MySQL run the following SQL script:

```sql
CREATE TABLE IF NOT EXISTS bulk_import_users (
    id CHAR(36),
    app_id VARCHAR(64) NOT NULL DEFAULT 'public',
    primary_user_id VARCHAR(36),
    raw_data TEXT NOT NULL,
    status VARCHAR(128) DEFAULT 'NEW',
    error_msg TEXT,
    created_at BIGINT UNSIGNED NOT NULL,
    updated_at BIGINT UNSIGNED NOT NULL,
    PRIMARY KEY (app_id, id),
    FOREIGN KEY(app_id) REFERENCES apps(app_id) ON DELETE CASCADE
);

CREATE INDEX bulk_import_users_status_updated_at_index ON bulk_import_users (app_id, status, updated_at);

CREATE INDEX bulk_import_users_pagination_index1 ON bulk_import_users (app_id, status, created_at DESC, id DESC);

CREATE INDEX bulk_import_users_pagination_index2 ON bulk_import_users (app_id, created_at DESC, id DESC);

CREATE INDEX session_info_user_id_app_id_index ON session_info (user_id, app_id);
```

## [9.3.1]

- Includes exception class name in 500 error message


## [9.3.0]

### Changes

- Adds support for OAuth2
    - Added new feature in license key: `OAUTH`
    - Adds new core config:
        - `oauth_provider_public_service_url`
        - `oauth_provider_admin_service_url`
        - `oauth_provider_consent_login_base_url`
        - `oauth_provider_url_configured_in_oauth_provider`
    - Adds following APIs:
        - POST `/recipe/oauth/clients`
        - PUT `/recipe/oauth/clients`
        - GET `/recipe/oauth/clients`
        - GET `/recipe/oauth/clients/list`
        - POST `/recipe/oauth/clients/remove`
        - GET `/recipe/oauth/auth/requests/consent`
        - PUT `/recipe/oauth/auth/requests/consent/accept`
        - PUT `/recipe/oauth/auth/requests/consent/reject`
        - GET `/recipe/oauth/auth/requests/login`
        - PUT `/recipe/oauth/auth/requests/login/accept`
        - PUT `/recipe/oauth/auth/requests/login/reject`
        - GET `/recipe/oauth/auth/requests/logout`
        - PUT `/recipe/oauth/auth/requests/logout/accept`
        - PUT `/recipe/oauth/auth/requests/logout/reject`
        - POST `/recipe/oauth/auth`
        - POST `/recipe/oauth/token`
        - POST `/recipe/oauth/introspect`
        - POST `/recipe/oauth/session/revoke`
        - POST `/recipe/oauth/token/revoke`
        - POST `/recipe/oauth/tokens/revoke`

### Migration

If using PostgreSQL, run the following SQL script:

```sql
CREATE TABLE IF NOT EXISTS oauth_clients (
    app_id VARCHAR(64),
    client_id VARCHAR(255) NOT NULL,
    is_client_credentials_only BOOLEAN NOT NULL,
    PRIMARY KEY (app_id, client_id),
    FOREIGN KEY(app_id) REFERENCES apps(app_id) ON DELETE CASCADE
);

CREATE TABLE IF NOT EXISTS oauth_sessions (
    gid VARCHAR(255),
    app_id VARCHAR(64) DEFAULT 'public',
    client_id VARCHAR(255) NOT NULL,
    session_handle VARCHAR(128),
    external_refresh_token VARCHAR(255) UNIQUE,
    internal_refresh_token VARCHAR(255) UNIQUE,
    jti TEXT NOT NULL,
    exp BIGINT NOT NULL,
    PRIMARY KEY (gid),
    FOREIGN KEY(app_id, client_id) REFERENCES oauth_clients(app_id, client_id) ON DELETE CASCADE
);

CREATE INDEX IF NOT EXISTS oauth_session_exp_index ON oauth_sessions(exp DESC);
CREATE INDEX IF NOT EXISTS oauth_session_external_refresh_token_index ON oauth_sessions(app_id, external_refresh_token DESC);

CREATE TABLE IF NOT EXISTS oauth_m2m_tokens (
    app_id VARCHAR(64) DEFAULT 'public',
    client_id VARCHAR(255) NOT NULL,
    iat BIGINT NOT NULL,
    exp BIGINT NOT NULL,
    PRIMARY KEY (app_id, client_id, iat),
    FOREIGN KEY(app_id, client_id) REFERENCES oauth_clients(app_id, client_id) ON DELETE CASCADE
);

CREATE INDEX IF NOT EXISTS oauth_m2m_token_iat_index ON oauth_m2m_tokens(iat DESC, app_id DESC);
CREATE INDEX IF NOT EXISTS oauth_m2m_token_exp_index ON oauth_m2m_tokens(exp DESC);

CREATE TABLE IF NOT EXISTS oauth_logout_challenges (
    app_id VARCHAR(64) DEFAULT 'public',
    challenge VARCHAR(128) NOT NULL,
    client_id VARCHAR(255) NOT NULL,
    post_logout_redirect_uri VARCHAR(1024),
    session_handle VARCHAR(128),
    state VARCHAR(128),
    time_created BIGINT NOT NULL,
    PRIMARY KEY (app_id, challenge),
    FOREIGN KEY(app_id, client_id) REFERENCES oauth_clients(app_id, client_id) ON DELETE CASCADE
);

CREATE INDEX IF NOT EXISTS oauth_logout_challenges_time_created_index ON oauth_logout_challenges(time_created DESC);
```

If using MySQL, run the following SQL script:

```sql
CREATE TABLE IF NOT EXISTS oauth_clients (
  app_id VARCHAR(64),
  client_id VARCHAR(255) NOT NULL,
  is_client_credentials_only BOOLEAN NOT NULL,
  PRIMARY KEY (app_id, client_id),
  FOREIGN KEY(app_id) REFERENCES apps(app_id) ON DELETE CASCADE
);

CREATE TABLE IF NOT EXISTS oauth_sessions (
  gid VARCHAR(255),
  app_id VARCHAR(64) DEFAULT 'public',
  client_id VARCHAR(255) NOT NULL,
  session_handle VARCHAR(128),
  external_refresh_token VARCHAR(255) UNIQUE,
  internal_refresh_token VARCHAR(255) UNIQUE,
  jti TEXT NOT NULL,
  exp BIGINT NOT NULL,
  PRIMARY KEY (gid),
  FOREIGN KEY(app_id, client_id) REFERENCES oauth_clients(app_id, client_id) ON DELETE CASCADE
);

CREATE INDEX oauth_session_exp_index ON oauth_sessions(exp DESC);
CREATE INDEX oauth_session_external_refresh_token_index ON oauth_sessions(app_id, external_refresh_token DESC);

CREATE TABLE oauth_m2m_tokens (
  app_id VARCHAR(64) DEFAULT 'public',
  client_id VARCHAR(255) NOT NULL,
  iat BIGINT UNSIGNED NOT NULL,
  exp BIGINT UNSIGNED NOT NULL,
  PRIMARY KEY (app_id, client_id, iat),
  FOREIGN KEY(app_id, client_id) REFERENCES oauth_clients(app_id, client_id) ON DELETE CASCADE
);

CREATE INDEX oauth_m2m_token_iat_index ON oauth_m2m_tokens(iat DESC, app_id DESC);
CREATE INDEX oauth_m2m_token_exp_index ON oauth_m2m_tokens(exp DESC);

CREATE TABLE IF NOT EXISTS oauth_logout_challenges (
  app_id VARCHAR(64) DEFAULT 'public',
  challenge VARCHAR(128) NOT NULL,
  client_id VARCHAR(255) NOT NULL,
  post_logout_redirect_uri VARCHAR(1024),
  session_handle VARCHAR(128),
  state VARCHAR(128),
  time_created BIGINT UNSIGNED NOT NULL,
  PRIMARY KEY (app_id, challenge),
  FOREIGN KEY(app_id, client_id) REFERENCES oauth_clients(app_id, client_id) ON DELETE CASCADE
);

CREATE INDEX oauth_logout_challenges_time_created_index ON oauth_logout_challenges(time_created ASC, app_id ASC);
```

## [9.2.3] - 2024-10-09

- Adds support for `--with-temp-dir` in CLI and `tempDirLocation=` in Core
- Adds validation to firstFactors and requiredSecondaryFactors names while creating tenants/apps/etc. to not allow
  special chars.

## [9.2.2] - 2024-09-04

- Adds index on `last_active_time` for `user_last_active` table to improve the performance of MAU computation.

### Migration

If using PostgreSQL, run the following SQL script:

```sql
CREATE INDEX IF NOT EXISTS user_last_active_last_active_time_index ON user_last_active (last_active_time DESC, app_id DESC);
```

If using MySQL, run the following SQL script:

```sql
CREATE INDEX user_last_active_last_active_time_index ON user_last_active (last_active_time DESC, app_id DESC);
```

## [9.2.1] - 2024-09-02

- Removes the stats that were resulting in high CPU consumption

## [9.2.0] - 2024-08-20

- Adds `SECURITY` feature in `EE_FEATURES`.

## [9.1.2] - 2024-07-24

- Fixes path routing which rejected tenantId stop words even if it was not an exact stop word match. For example, `/hellotenant` is a valid tenantId prefix, however, it was being rejected for the stop word `hello`. - https://github.com/supertokens/supertokens-core/issues/1021
- 500 errors in core returns actual exception, since these APIs are developer facing, it makes easier to debug these errors.

## [9.1.1] - 2024-07-24

### Fixes

- Account linking now properly checks if the login methods of the primary user can be shared with the tenants of the
  recipe user we are trying to link
- Simplifying email verification token creation

## [9.1.0] - 2024-05-24

### Changes

- Adds support for CDI 3.1 and 5.1
- Adds annotations to properties `CoreConfig` to aid dashboard API.
- Updates `ApiVersionAPI` to optionally accept `websiteDomain` and `apiDomain` for telemetry.
- Adds GET `/recipe/dashboard/tenant/core-config` to fetch the core properties with metadata for dashboard.
- Reports `websiteDomain` and `apiDomain` for each app in telemetry.
- API Key can now be passed using the `Authorization` header: `Authorization: <api-key>`

### Breaking changes

- CUD/App/Tenant Management APIs are deprecated and v2 versions have been added
  - Adds new core API for fetching all the core properties for a tenant
      - GET `/appid-<appid>/<tenantid>/recipe/dashboard/tenant/core-config`
  - Deprecated the following APIs
      - PUT `/recipe/multitenancy/connectionuridomain`
      - GET `/recipe/multitenancy/connectionuridomain/list`
      - PUT `/recipe/multitenancy/app`
      - GET `/recipe/multitenancy/app/list`
      - PUT `/appid-<appid>/recipe/multitenancy/tenant`
      - GET `/appid-<appid>/<tenantid>/recipe/multitenancy/tenant`
      - GET `/appid-<appid>/<tenantid>/recipe/multitenancy/tenant/list`
  - Adds the following APIs to replace the deprecated APIs
      - PUT `/recipe/multitenancy/connectionuridomain/v2`
      - GET `/recipe/multitenancy/connectionuridomain/list/v2`
      - PUT `/recipe/multitenancy/app/v2`
      - GET `/recipe/multitenancy/app/list/v2`
      - PUT `/appid-<appid>/recipe/multitenancy/tenant/v2`
      - GET `/appid-<appid>/<tenantid>/recipe/multitenancy/tenant/v2`
      - GET `/appid-<appid>/<tenantid>/recipe/multitenancy/tenant/list/v2`

- In CDI 5.1, the auth recipe APIs such as emailpassword signIn, thirdParty signInUp, etc would not be blocked if the recipe was disabled using the deprecated APIs. They will be enforced if CDI version <= 5.0 is being passed in the header.

### Fixes

- Updates descriptions in the config.yaml to be consistent with the annotations.
- Adds correct `max-age` for `JWKSPublicAPI` based on dynamic key generation interval.
- Fixes `500` error when using TOTP code longer than 8 characters.

### Migration

Make sure the core is already upgraded to version 9.0.2 before migrating

If using PostgreSQL

```sql
ALTER TABLE tenant_configs ADD COLUMN IF NOT EXISTS is_first_factors_null BOOLEAN DEFAULT TRUE;
ALTER TABLE tenant_configs ALTER COLUMN is_first_factors_null DROP DEFAULT;
```

If using MySQL

```sql
ALTER TABLE tenant_configs ADD COLUMN is_first_factors_null BOOLEAN DEFAULT TRUE;
ALTER TABLE tenant_configs ALTER COLUMN is_first_factors_null DROP DEFAULT;
```

## [9.0.2] - 2024-04-17

- Fixes issue with core startup when creation of CUD/app/tenant has partial failure

## [9.0.1] - 2024-03-20

- Fixes verify TOTP and verify device APIs to treat any code as invalid
- Fixes the computation of the number of failed attempts when return `INVALID_TOTP_ERROR`

## [9.0.0] - 2024-03-13

### Added

- Supports CDI version `5.0`
- MFA stats in `EEFeatureFlag`
- Adds `ImportTotpDeviceAPI`
- Adds `CheckCodeAPI`

### Changes

- `deviceName` in request body of `CreateOrUpdateTotpDeviceAPI` `POST` is now optional
- Adds `firstFactors` and `requiredSecondaryFactors` in request body of create or update CUD, App and
  Tenant APIs
- Adds `deviceName` in the response of `CreateOrUpdateTotpDeviceAPI` `POST`
- `VerifyTOTPAPI` changes
    - Removes `allowUnverifiedDevices` from request body and unverified devices are not allowed
    - Adds `currentNumberOfFailedAttempts` and `maxNumberOfFailedAttempts` in response when status is
      `INVALID_TOTP_ERROR` or `LIMIT_REACHED_ERROR`
    - Adds status `UNKNOWN_USER_ID_ERROR`
- `VerifyTotpDeviceAPI` changes
    - Adds `currentNumberOfFailedAttempts` and `maxNumberOfFailedAttempts` in response when status is
      `INVALID_TOTP_ERROR` or `LIMIT_REACHED_ERROR`
- Adds `consumedDevice` in the success response of the `ConsumeCodeAPI`
- Adds `preAuthSessionId` input to `DeleteCodeAPI` to be able to delete codes for a device
- Adds a new `useDynamicSigningKey` into the request body of `RefreshSessionAPI`
    - This enables smooth switching between `useDynamicAccessTokenSigningKey` settings by allowing refresh calls to
      change the signing key type of a session
    - This is available after CDI3.0
    - This is required in&after CDI5.0 and optional before
- Adds optional `firstFactors` and `requiredSecondaryFactors` to the create or update connectionUriDomain, app and
  tenant APIs
- Updates Last active while linking accounts
- Marks fake email in email password sign up as verified
- Fixes slow down in useridmapping queries
- Adds core version in the logs
- Fixes issue with session creation when using external user id on a linked account
- Enforces the API call from public tenant for the APIs that are app specific

### Migration

Make sure the core is already upgraded to version 8.0.0 before migrating

If using PostgreSQL

```sql
ALTER TABLE totp_user_devices
    ADD COLUMN IF NOT EXISTS created_at BIGINT default 0;
ALTER TABLE totp_user_devices
    ALTER COLUMN created_at DROP DEFAULT;
```

If using MySQL

```sql
ALTER TABLE totp_user_devices
    ADD COLUMN created_at BIGINT UNSIGNED default 0;
ALTER TABLE totp_user_devices
    ALTER COLUMN created_at DROP DEFAULT;
DROP INDEX all_auth_recipe_users_pagination_index2 ON all_auth_recipe_users;
DROP INDEX all_auth_recipe_users_pagination_index4 ON all_auth_recipe_users;
```

## [8.0.1] - 2024-03-11

- Making this version backward compatible. Breaking changes in `8.0.0` can now be ignored.

## [8.0.0] - 2024-03-04

### Breaking changes

- The following app specific APIs return a 403 when they are called with a tenant ID other than the `public` one. For
  example, if the path is `/users/count/active`, and you call it with `/tenant1/users/count/active`, it will return a
    403. But if you call it with `/public/users/count/active`, or just `/users/count/active`, it will work.

    - GET `/recipe/accountlinking/user/primary/check`
    - GET `/recipe/accountlinking/user/link/check`
    - POST `/recipe/accountlinking/user/primary`
    - POST `/recipe/accountlinking/user/link`
    - POST `/recipe/accountlinking/user/unlink`
    - GET `/users/count/active`
    - POST `/user/remove`
    - GET `/ee/featureflag`
    - GET `/user/id`
    - PUT `/ee/license`
    - DELETE `/ee/license`
    - GET `/ee/license`
    - GET `/requests/stats`
    - GET `/recipe/user` when querying by `userId`
    - GET `/recipe/jwt/jwks`
    - POST `/recipe/jwt`

### Fixes

- Fixes issue with non-auth recipe related storage handling

### Migration

For Postgresql:

```sql
ALTER TABLE user_roles DROP CONSTRAINT IF EXISTS user_roles_role_fkey;
```

For MySQL:

```sql
ALTER TABLE user_roles DROP FOREIGN KEY user_roles_ibfk_1;
ALTER TABLE user_roles DROP FOREIGN KEY user_roles_ibfk_2;
ALTER TABLE user_roles
    ADD FOREIGN KEY (app_id, tenant_id)
        REFERENCES tenants (app_id, tenant_id) ON DELETE CASCADE;
```

## [7.0.18] - 2024-02-19

- Fixes vulnerabilities in dependencies
- Updates telemetry payload
- Fixes Active User tracking to use the right storage

## [7.0.17] - 2024-02-06

- Fixes issue where error logs were printed to StdOut instead of StdErr.
- Adds new config `supertokens_saas_load_only_cud` that makes the core instance load a particular CUD only, irrespective
  of the CUDs present in the db.
- Fixes connection pool handling when connection pool size changes for a tenant.

## [7.0.16] - 2023-12-04

- Returns 400, instead of 500, for badly typed core config while creating CUD, App or Tenant

## [7.0.15] - 2023-11-28

- Adds test for user pagination from old version

## [7.0.14] - 2023-11-21

- Updates test user query speed

### Migration

If using MySQL plugin, run the following SQL script:

```sql
CREATE INDEX app_id_to_user_id_primary_user_id_index ON app_id_to_user_id (primary_or_recipe_user_id);
CREATE INDEX app_id_to_user_id_user_id_index ON app_id_to_user_id (user_id);
```

## [7.0.13] - 2023-11-21

- Adds test to user query speed

### Migration

If using PostgreSQL database, run the following sql script:

```sql
CREATE INDEX IF NOT EXISTS app_id_to_user_id_primary_user_id_index ON app_id_to_user_id (primary_or_recipe_user_id, app_id);
```

## [7.0.12] - 2023-11-16

In this release, the core API routes have been updated to incorporate phone number normalization before processing.
Consequently, existing entries in the database also need to undergo normalization. To facilitate this, we have included
a migration script to normalize phone numbers for all the existing entries.

**NOTE**: You can skip the migration if you are not using passwordless via phone number.

### Migration steps

This script updates the `phone_number` column in the `passwordless_users`, `passwordless_user_to_tenant`,
and `passwordless_devices` tables with their respective normalized values. This script is idempotent and can be run
multiple times without any issue. Follow the steps below to run the script:

1. Ensure that the core is already upgraded to version 7.0.12 (CDI version 4.0)
2. Run the migration script

   Make sure your Node.js version is 16 or above to run the script. Locate the migration script
   at `supertokens-core/migration_scripts/to_version_7_0_12/index.js`. Modify the script by updating
   the `DB_HOST`, `DB_USER`, `DB_PASSWORD`, and `DB_NAME` variables with the correct values. Subsequently, run the
   following commands to initiate the script:

    ```bash
       $ git clone https://github.com/supertokens/supertokens-core.git
       $ cd supertokens-core/migration_scripts/to_version_7_0_12
       $ npm install
       $ npm start
    ```

   Performance Note: On average, the script takes 19s for every 1000 rows with a maximum of 1 connection, 4.7s with a
   maximum of 5 connections (default), and 4.5s with a maximum of 10 connections. Increasing the `MAX_POOL_SIZE` allows
   the script to leverage more connections simultaneously, potentially improving execution speed.

## [7.0.11] - 2023-11-10

- Fixes email verification behaviour with user id mapping

## [7.0.10] - 2023-11-03

- Collects requests stats per app
- Adds `/requests/stats` API to return requests stats for the last day

## [7.0.9] - 2023-11-01

- Tests `verified` in `loginMethods` for users with userId mapping

## [7.0.8] - 2023-10-19

- Tests thirdParty serialization fix

## [7.0.7] - 2023-10-19

- Fixes test that verifies tenant config persistence

## [7.0.6] - 2023-10-18

- Fixes issue with cron tasks that run per app and tenant

## [7.0.5] - 2023-10-13

- Adds postgres testing to the CICD

## [7.0.4] - 2023-10-12

- Fixes user info from primary user id query
- Fixes `deviceIdHash` issue

## [7.0.3] - 2023-10-11

- Fixes issue with duplicate cron task

## [7.0.2] = 2023-10-05

- Fixes `500` error for passwordless login in certain cases - https://github.com/supertokens/supertokens-core/issues/828

## [7.0.1] - 2023-10-04

- Remove padding from link codes and pre-auth session ids in passwordless, but keep support for old format that included
  padding (`=` signs)

## [7.0.0] - 2023-09-19

- Support for CDI version 4.0
- Adds Account Linking feature

### Session recipe changes

- New access token version: v5, which contains a required prop: `rsub`. This contains the recipe user ID that belongs to
  the login method that the user used to login. The `sub` claim in the access token payload is now the primary user ID.
- APIs that return `SessionInformation` (like GET `/recipe/session`) contains userId, recipeUserId in the response.
- Apis that create / modify / refresh a session return the `recipeUserId` in the `session` object in the response.
- Token theft detected response returns userId and recipeUserId

### Db Schema changes

- Adds columns `primary_or_recipe_user_id`, `is_linked_or_is_a_primary_user` and `primary_or_recipe_user_time_joined`
  to `all_auth_recipe_users` table
- Adds columns `primary_or_recipe_user_id` and `is_linked_or_is_a_primary_user` to `app_id_to_user_id` table
- Removes index `all_auth_recipe_users_pagination_index` and addes `all_auth_recipe_users_pagination_index1`,
  `all_auth_recipe_users_pagination_index2`, `all_auth_recipe_users_pagination_index3` and
  `all_auth_recipe_users_pagination_index4` indexes instead on `all_auth_recipe_users` table
- Adds `all_auth_recipe_users_recipe_id_index` on `all_auth_recipe_users` table
- Adds `all_auth_recipe_users_primary_user_id_index` on `all_auth_recipe_users` table
- Adds `email` column to `emailpassword_pswd_reset_tokens` table
- Changes `user_id` foreign key constraint on `emailpassword_pswd_reset_tokens` to `app_id_to_user_id` table

### Migration steps for SQL

1. Ensure that the core is already upgraded to version 6.0.13 (CDI version 3.0)
2. Stop the core instance(s)
3. Run the migration script

    <details>

    <summary>If using PostgreSQL</summary>

    ```sql
    ALTER TABLE all_auth_recipe_users
      ADD COLUMN primary_or_recipe_user_id CHAR(36) NOT NULL DEFAULT ('0');

    ALTER TABLE all_auth_recipe_users
      ADD COLUMN is_linked_or_is_a_primary_user BOOLEAN NOT NULL DEFAULT FALSE;

    ALTER TABLE all_auth_recipe_users
      ADD COLUMN primary_or_recipe_user_time_joined BIGINT NOT NULL DEFAULT 0;

    UPDATE all_auth_recipe_users
      SET primary_or_recipe_user_id = user_id
      WHERE primary_or_recipe_user_id = '0';

    UPDATE all_auth_recipe_users
      SET primary_or_recipe_user_time_joined = time_joined
      WHERE primary_or_recipe_user_time_joined = 0;

    ALTER TABLE all_auth_recipe_users
      ADD CONSTRAINT all_auth_recipe_users_primary_or_recipe_user_id_fkey
        FOREIGN KEY (app_id, primary_or_recipe_user_id)
        REFERENCES app_id_to_user_id (app_id, user_id) ON DELETE CASCADE;

    ALTER TABLE all_auth_recipe_users
      ALTER primary_or_recipe_user_id DROP DEFAULT;

    ALTER TABLE app_id_to_user_id
      ADD COLUMN primary_or_recipe_user_id CHAR(36) NOT NULL DEFAULT ('0');

    ALTER TABLE app_id_to_user_id
      ADD COLUMN is_linked_or_is_a_primary_user BOOLEAN NOT NULL DEFAULT FALSE;

    UPDATE app_id_to_user_id
      SET primary_or_recipe_user_id = user_id
      WHERE primary_or_recipe_user_id = '0';

    ALTER TABLE app_id_to_user_id
      ADD CONSTRAINT app_id_to_user_id_primary_or_recipe_user_id_fkey
        FOREIGN KEY (app_id, primary_or_recipe_user_id)
        REFERENCES app_id_to_user_id (app_id, user_id) ON DELETE CASCADE;

    ALTER TABLE app_id_to_user_id
        ALTER primary_or_recipe_user_id DROP DEFAULT;

    DROP INDEX all_auth_recipe_users_pagination_index;

    CREATE INDEX all_auth_recipe_users_pagination_index1 ON all_auth_recipe_users (
      app_id, tenant_id, primary_or_recipe_user_time_joined DESC, primary_or_recipe_user_id DESC);

    CREATE INDEX all_auth_recipe_users_pagination_index2 ON all_auth_recipe_users (
      app_id, tenant_id, primary_or_recipe_user_time_joined ASC, primary_or_recipe_user_id DESC);

    CREATE INDEX all_auth_recipe_users_pagination_index3 ON all_auth_recipe_users (
      recipe_id, app_id, tenant_id, primary_or_recipe_user_time_joined DESC, primary_or_recipe_user_id DESC);

    CREATE INDEX all_auth_recipe_users_pagination_index4 ON all_auth_recipe_users (
      recipe_id, app_id, tenant_id, primary_or_recipe_user_time_joined ASC, primary_or_recipe_user_id DESC);

    CREATE INDEX all_auth_recipe_users_primary_user_id_index ON all_auth_recipe_users (primary_or_recipe_user_id, app_id);

    CREATE INDEX all_auth_recipe_users_recipe_id_index ON all_auth_recipe_users (app_id, recipe_id, tenant_id);

    ALTER TABLE emailpassword_pswd_reset_tokens DROP CONSTRAINT IF EXISTS emailpassword_pswd_reset_tokens_user_id_fkey;

    ALTER TABLE emailpassword_pswd_reset_tokens ADD CONSTRAINT emailpassword_pswd_reset_tokens_user_id_fkey FOREIGN KEY (app_id, user_id) REFERENCES app_id_to_user_id (app_id, user_id) ON DELETE CASCADE;

    ALTER TABLE emailpassword_pswd_reset_tokens ADD COLUMN email VARCHAR(256);
    ```
    </details>

    <details>

    <summary>If using MySQL</summary>

    ```sql
    ALTER TABLE all_auth_recipe_users
      ADD primary_or_recipe_user_id CHAR(36) NOT NULL DEFAULT ('0');

    ALTER TABLE all_auth_recipe_users
      ADD is_linked_or_is_a_primary_user BOOLEAN NOT NULL DEFAULT FALSE;

    ALTER TABLE all_auth_recipe_users
      ADD primary_or_recipe_user_time_joined BIGINT UNSIGNED NOT NULL DEFAULT 0;

    UPDATE all_auth_recipe_users
      SET primary_or_recipe_user_id = user_id
      WHERE primary_or_recipe_user_id = '0';

    UPDATE all_auth_recipe_users
      SET primary_or_recipe_user_time_joined = time_joined
      WHERE primary_or_recipe_user_time_joined = 0;

    ALTER TABLE all_auth_recipe_users
      ADD FOREIGN KEY (app_id, primary_or_recipe_user_id)
      REFERENCES app_id_to_user_id (app_id, user_id) ON DELETE CASCADE;

    ALTER TABLE all_auth_recipe_users
      ALTER primary_or_recipe_user_id DROP DEFAULT;

    ALTER TABLE app_id_to_user_id
      ADD primary_or_recipe_user_id CHAR(36) NOT NULL DEFAULT ('0');

    ALTER TABLE app_id_to_user_id
      ADD is_linked_or_is_a_primary_user BOOLEAN NOT NULL DEFAULT FALSE;

    UPDATE app_id_to_user_id
      SET primary_or_recipe_user_id = user_id
      WHERE primary_or_recipe_user_id = '0';

    ALTER TABLE app_id_to_user_id
      ADD FOREIGN KEY (app_id, primary_or_recipe_user_id)
      REFERENCES app_id_to_user_id (app_id, user_id) ON DELETE CASCADE;

    ALTER TABLE app_id_to_user_id
      ALTER primary_or_recipe_user_id DROP DEFAULT;

    DROP INDEX all_auth_recipe_users_pagination_index ON all_auth_recipe_users;

    CREATE INDEX all_auth_recipe_users_pagination_index1 ON all_auth_recipe_users (
      app_id, tenant_id, primary_or_recipe_user_time_joined DESC, primary_or_recipe_user_id DESC);

    CREATE INDEX all_auth_recipe_users_pagination_index2 ON all_auth_recipe_users (
      app_id, tenant_id, primary_or_recipe_user_time_joined ASC, primary_or_recipe_user_id DESC);

    CREATE INDEX all_auth_recipe_users_pagination_index3 ON all_auth_recipe_users (
      recipe_id, app_id, tenant_id, primary_or_recipe_user_time_joined DESC, primary_or_recipe_user_id DESC);

    CREATE INDEX all_auth_recipe_users_pagination_index4 ON all_auth_recipe_users (
      recipe_id, app_id, tenant_id, primary_or_recipe_user_time_joined ASC, primary_or_recipe_user_id DESC);

    CREATE INDEX all_auth_recipe_users_primary_user_id_index ON all_auth_recipe_users (primary_or_recipe_user_id, app_id);

    CREATE INDEX all_auth_recipe_users_recipe_id_index ON all_auth_recipe_users (app_id, recipe_id, tenant_id);

    ALTER TABLE emailpassword_pswd_reset_tokens
      DROP FOREIGN KEY emailpassword_pswd_reset_tokens_ibfk_1;

    ALTER TABLE emailpassword_pswd_reset_tokens
      ADD FOREIGN KEY (app_id, user_id) REFERENCES app_id_to_user_id (app_id, user_id) ON DELETE CASCADE;

    ALTER TABLE emailpassword_pswd_reset_tokens ADD email VARCHAR(256);
    ```

    </details>

4. Start the new instance(s) of the core (version 7.0.0)

## [6.0.13] - 2023-09-15

- Fixes paid stats reporting for multitenancy

## [6.0.12] - 2023-09-04

- Fixes randomly occurring `serialization error for concurrent update` in `verifySession` API
- Fixes `MISSING_EE_FOLDER_ERROR` error when the core starts up with an empty database

## [6.0.11] - 2023-08-16

- Fixed feature flag cron job

## [6.0.10] - 2023-08-16

- Fixed an encoding/decoding issue for certain access token payloads

## [6.0.9] - 2023-08-14

- Now using decimal notation to add numbers into the access token payload (instead of scientific notation)

## [6.0.8] - 2023-08-01

- Fixes CUD validation starting with number.

## [6.0.7] - 2023-07-28

- Fixes session removing for user with useridmapping when disassociating from tenant.
- Fixes issue with access token migration from version v1 and v2

## [6.0.6] - 2023-07-24

- Adds all ee features enabled for in memory database.

## [6.0.5] - 2023-07-20

- Fixes logging issue in API call where it used to print out the root CUD tenant info when querying with a tenant
  that does not exist.

## [6.0.4] - 2023-07-13

- Fixes tenant prefix in stack trace log
- `supertokens_default_cdi_version` config renamed to `supertokens_max_cdi_version`
- Fixes `/apiversion` GET to return versions until `supertokens_max_cdi_version` if set
- Fixes `/recipe/multitenancy/tenant` GET to return `TENANT_NOT_FOUND_ERROR` with 200 status when tenant was not found

## [6.0.3] - 2023-07-11

- Fixes duplicate users in users search queries when user is associated to multiple tenants
- Fixes wrong tenant id in logging for `APIKeyUnauthorisedException`

## [6.0.2] - 2023-07-04

- Fixes some of the session APIs to return `tenantId`
- argon and bcrypt related configs are now configurable only from config.yaml
- `ip_allow_regex` and `ip_deny_regex` are now protected properties for SaaS
- `hello` is disallowed as a tenantId
- creation of apps enables all recipes by default but not during creation of tenant

## [6.0.1]

- Fixes `Invalid API key` issue on hello API
- Fixes `CreateOrUpdateThirdPartyConfigAPI` as per CDI 3.0
- Fixes `sessionHandle` to include tenant information and the related APIs are now app specific
- Updated GET `/appid-<appId>/<tenantId>/recipe/session/user`
    - Adds `fetchAcrossAllTenants` with default `true` - controls fetching of sessions across all tenants or only a
      particular tenant
- Updated POST `/appid-<appId>/<tenantId>/recipe/session/remove`
    - Adds `revokeAcrossAllTenants` with default `true` - controls revoking of sessions across all tenants or only a
      particular tenant
- Updated telemetry to send `connectionUriDomain`, `appId` and `mau` information
- Updated feature flag stats to report `usersCount` per tenant

## [6.0.0] - 2023-06-02

### Adds

- Support for multitenancy.
- New config `supertokens_saas_secret` added to support multitenancy in SaaS mode.
- New config `supertokens_default_cdi_version` is added to specify the version of CDI core must assume when the version
  is not specified in the request. If this config is not specified, the core will assume the latest version.

### Fixes

- Fixes an issue where session verification would fail for JWTs created using the JWT recipe

### Changes

- Modifies the `/recipe/dashboard/session/verify` API to include the user's email in the response
- Support for multitenancy
    - New APIs to manage apps and tenants
        - `/recipe/multitenancy/connectionuridomain` PUT
        - `/recipe/multitenancy/connectionuridomain/remove` POST
        - `/recipe/multitenancy/connectionuridomain/list` GET
        - `/recipe/multitenancy/app` PUT
        - `/recipe/multitenancy/app/remove` POST
        - `/recipe/multitenancy/app/list` GET
        - `/appid-<appid>/recipe/multitenancy/tenant` PUT
        - `/appid-<appid>/<tenantid>/recipe/multitenancy/tenant` GET
        - `/appid-<appid>/recipe/multitenancy/tenant/remove` POST
        - `/appid-<appid>/recipe/multitenancy/tenant/list` GET
        - `/appid-<appid>/recipe/multitenancy/config/thirdparty` PUT
        - `/appid-<appid>/recipe/multitenancy/config/thirdparty/remove` POST
        - `/appid-<appid>/<tenantid>/recipe/multitenancy/tenant/user` POST
        - `/appid-<appid>/<tenantid>/recipe/multitenancy/tenant/user/remove` POST
    - API paths can be prefixed with `/appid-<appid>/<tenantid>` to perform app or tenant specific operations.

### Migration steps for SQL

1. Ensure that the core is already upgraded to version 5.0.0 (CDI version 2.21)
2. Stop the core instance(s)
3. Run the migration script

    <details>

    <summary>If using PostgreSQL</summary>

   #### Run the following SQL script

    ```sql
    -- General Tables

    CREATE TABLE IF NOT EXISTS apps  (
      app_id VARCHAR(64) NOT NULL DEFAULT 'public',
      created_at_time BIGINT,
      CONSTRAINT apps_pkey PRIMARY KEY(app_id)
    );

    INSERT INTO apps (app_id, created_at_time)
      VALUES ('public', 0) ON CONFLICT DO NOTHING;

    ------------------------------------------------------------

    CREATE TABLE IF NOT EXISTS tenants (
      app_id VARCHAR(64) NOT NULL DEFAULT 'public',
      tenant_id VARCHAR(64) NOT NULL DEFAULT 'public',
      created_at_time BIGINT ,
      CONSTRAINT tenants_pkey
        PRIMARY KEY (app_id, tenant_id),
      CONSTRAINT tenants_app_id_fkey FOREIGN KEY(app_id)
        REFERENCES apps (app_id) ON DELETE CASCADE
    );

    INSERT INTO tenants (app_id, tenant_id, created_at_time)
      VALUES ('public', 'public', 0) ON CONFLICT DO NOTHING;

    CREATE INDEX IF NOT EXISTS tenants_app_id_index ON tenants (app_id);

    ------------------------------------------------------------

    ALTER TABLE key_value
      ADD COLUMN IF NOT EXISTS app_id VARCHAR(64) DEFAULT 'public',
      ADD COLUMN IF NOT EXISTS tenant_id VARCHAR(64) DEFAULT 'public';

    ALTER TABLE key_value
      DROP CONSTRAINT key_value_pkey;

    ALTER TABLE key_value
      ADD CONSTRAINT key_value_pkey
        PRIMARY KEY (app_id, tenant_id, name);

    ALTER TABLE key_value
      DROP CONSTRAINT IF EXISTS key_value_tenant_id_fkey;

    ALTER TABLE key_value
      ADD CONSTRAINT key_value_tenant_id_fkey
        FOREIGN KEY (app_id, tenant_id)
        REFERENCES tenants (app_id, tenant_id) ON DELETE CASCADE;

    CREATE INDEX IF NOT EXISTS key_value_tenant_id_index ON key_value (app_id, tenant_id);

    ------------------------------------------------------------

    CREATE TABLE IF NOT EXISTS app_id_to_user_id (
      app_id VARCHAR(64) NOT NULL DEFAULT 'public',
      user_id CHAR(36) NOT NULL,
      recipe_id VARCHAR(128) NOT NULL,
      CONSTRAINT app_id_to_user_id_pkey
        PRIMARY KEY (app_id, user_id),
      CONSTRAINT app_id_to_user_id_app_id_fkey
        FOREIGN KEY(app_id) REFERENCES apps (app_id) ON DELETE CASCADE
    );

    INSERT INTO app_id_to_user_id (user_id, recipe_id)
      SELECT user_id, recipe_id
      FROM all_auth_recipe_users ON CONFLICT DO NOTHING;

    CREATE INDEX IF NOT EXISTS app_id_to_user_id_app_id_index ON app_id_to_user_id (app_id);

    ------------------------------------------------------------

    ALTER TABLE all_auth_recipe_users
      ADD COLUMN IF NOT EXISTS app_id VARCHAR(64) DEFAULT 'public',
      ADD COLUMN IF NOT EXISTS tenant_id VARCHAR(64) DEFAULT 'public';

    ALTER TABLE all_auth_recipe_users
      DROP CONSTRAINT all_auth_recipe_users_pkey CASCADE;

    ALTER TABLE all_auth_recipe_users
      ADD CONSTRAINT all_auth_recipe_users_pkey
        PRIMARY KEY (app_id, tenant_id, user_id);

    ALTER TABLE all_auth_recipe_users
      DROP CONSTRAINT IF EXISTS all_auth_recipe_users_tenant_id_fkey;

    ALTER TABLE all_auth_recipe_users
      ADD CONSTRAINT all_auth_recipe_users_tenant_id_fkey
        FOREIGN KEY (app_id, tenant_id)
        REFERENCES tenants (app_id, tenant_id) ON DELETE CASCADE;

    ALTER TABLE all_auth_recipe_users
      DROP CONSTRAINT IF EXISTS all_auth_recipe_users_user_id_fkey;

    ALTER TABLE all_auth_recipe_users
      ADD CONSTRAINT all_auth_recipe_users_user_id_fkey
        FOREIGN KEY (app_id, user_id)
        REFERENCES app_id_to_user_id (app_id, user_id) ON DELETE CASCADE;

    DROP INDEX all_auth_recipe_users_pagination_index;

    CREATE INDEX all_auth_recipe_users_pagination_index ON all_auth_recipe_users (time_joined DESC, user_id DESC, tenant_id DESC, app_id DESC);

    CREATE INDEX IF NOT EXISTS all_auth_recipe_user_id_index ON all_auth_recipe_users (app_id, user_id);

    CREATE INDEX IF NOT EXISTS all_auth_recipe_tenant_id_index ON all_auth_recipe_users (app_id, tenant_id);

    -- Multitenancy

    CREATE TABLE IF NOT EXISTS tenant_configs (
      connection_uri_domain VARCHAR(256) DEFAULT '',
      app_id VARCHAR(64) DEFAULT 'public',
      tenant_id VARCHAR(64) DEFAULT 'public',
      core_config TEXT,
      email_password_enabled BOOLEAN,
      passwordless_enabled BOOLEAN,
      third_party_enabled BOOLEAN,
      CONSTRAINT tenant_configs_pkey
        PRIMARY KEY (connection_uri_domain, app_id, tenant_id)
    );

    ------------------------------------------------------------

    CREATE TABLE IF NOT EXISTS tenant_thirdparty_providers (
      connection_uri_domain VARCHAR(256) DEFAULT '',
      app_id VARCHAR(64) DEFAULT 'public',
      tenant_id VARCHAR(64) DEFAULT 'public',
      third_party_id VARCHAR(28) NOT NULL,
      name VARCHAR(64),
      authorization_endpoint TEXT,
      authorization_endpoint_query_params TEXT,
      token_endpoint TEXT,
      token_endpoint_body_params TEXT,
      user_info_endpoint TEXT,
      user_info_endpoint_query_params TEXT,
      user_info_endpoint_headers TEXT,
      jwks_uri TEXT,
      oidc_discovery_endpoint TEXT,
      require_email BOOLEAN,
      user_info_map_from_id_token_payload_user_id VARCHAR(64),
      user_info_map_from_id_token_payload_email VARCHAR(64),
      user_info_map_from_id_token_payload_email_verified VARCHAR(64),
      user_info_map_from_user_info_endpoint_user_id VARCHAR(64),
      user_info_map_from_user_info_endpoint_email VARCHAR(64),
      user_info_map_from_user_info_endpoint_email_verified VARCHAR(64),
      CONSTRAINT tenant_thirdparty_providers_pkey
        PRIMARY KEY (connection_uri_domain, app_id, tenant_id, third_party_id),
      CONSTRAINT tenant_thirdparty_providers_tenant_id_fkey
        FOREIGN KEY(connection_uri_domain, app_id, tenant_id)
        REFERENCES tenant_configs (connection_uri_domain, app_id, tenant_id) ON DELETE CASCADE
    );

    CREATE INDEX IF NOT EXISTS tenant_thirdparty_providers_tenant_id_index ON tenant_thirdparty_providers (connection_uri_domain, app_id, tenant_id);

    ------------------------------------------------------------

    CREATE TABLE IF NOT EXISTS tenant_thirdparty_provider_clients (
      connection_uri_domain VARCHAR(256) DEFAULT '',
      app_id VARCHAR(64) DEFAULT 'public',
      tenant_id VARCHAR(64) DEFAULT 'public',
      third_party_id VARCHAR(28) NOT NULL,
      client_type VARCHAR(64) NOT NULL DEFAULT '',
      client_id VARCHAR(256) NOT NULL,
      client_secret TEXT,
      scope VARCHAR(128)[],
      force_pkce BOOLEAN,
      additional_config TEXT,
      CONSTRAINT tenant_thirdparty_provider_clients_pkey
        PRIMARY KEY (connection_uri_domain, app_id, tenant_id, third_party_id, client_type),
      CONSTRAINT tenant_thirdparty_provider_clients_third_party_id_fkey
        FOREIGN KEY (connection_uri_domain, app_id, tenant_id, third_party_id)
        REFERENCES tenant_thirdparty_providers (connection_uri_domain, app_id, tenant_id, third_party_id) ON DELETE CASCADE
    );

    CREATE INDEX IF NOT EXISTS tenant_thirdparty_provider_clients_third_party_id_index ON tenant_thirdparty_provider_clients (connection_uri_domain, app_id, tenant_id, third_party_id);

    -- Session

    ALTER TABLE session_info
      ADD COLUMN IF NOT EXISTS app_id VARCHAR(64) DEFAULT 'public',
      ADD COLUMN IF NOT EXISTS tenant_id VARCHAR(64) DEFAULT 'public';

    ALTER TABLE session_info
      DROP CONSTRAINT session_info_pkey CASCADE;

    ALTER TABLE session_info
      ADD CONSTRAINT session_info_pkey
        PRIMARY KEY (app_id, tenant_id, session_handle);

    ALTER TABLE session_info
      DROP CONSTRAINT IF EXISTS session_info_tenant_id_fkey;

    ALTER TABLE session_info
      ADD CONSTRAINT session_info_tenant_id_fkey
        FOREIGN KEY (app_id, tenant_id)
        REFERENCES tenants (app_id, tenant_id) ON DELETE CASCADE;

    CREATE INDEX IF NOT EXISTS session_expiry_index ON session_info (expires_at);

    CREATE INDEX IF NOT EXISTS session_info_tenant_id_index ON session_info (app_id, tenant_id);

    ------------------------------------------------------------

    ALTER TABLE session_access_token_signing_keys
      ADD COLUMN IF NOT EXISTS app_id VARCHAR(64) DEFAULT 'public';

    ALTER TABLE session_access_token_signing_keys
      DROP CONSTRAINT session_access_token_signing_keys_pkey CASCADE;

    ALTER TABLE session_access_token_signing_keys
      ADD CONSTRAINT session_access_token_signing_keys_pkey
        PRIMARY KEY (app_id, created_at_time);

    ALTER TABLE session_access_token_signing_keys
      DROP CONSTRAINT IF EXISTS session_access_token_signing_keys_app_id_fkey;

    ALTER TABLE session_access_token_signing_keys
      ADD CONSTRAINT session_access_token_signing_keys_app_id_fkey
        FOREIGN KEY (app_id)
        REFERENCES apps (app_id) ON DELETE CASCADE;

    CREATE INDEX IF NOT EXISTS access_token_signing_keys_app_id_index ON session_access_token_signing_keys (app_id);

    -- JWT

    ALTER TABLE jwt_signing_keys
      ADD COLUMN IF NOT EXISTS app_id VARCHAR(64) DEFAULT 'public';

    ALTER TABLE jwt_signing_keys
      DROP CONSTRAINT jwt_signing_keys_pkey CASCADE;

    ALTER TABLE jwt_signing_keys
      ADD CONSTRAINT jwt_signing_keys_pkey
        PRIMARY KEY (app_id, key_id);

    ALTER TABLE jwt_signing_keys
      DROP CONSTRAINT IF EXISTS jwt_signing_keys_app_id_fkey;

    ALTER TABLE jwt_signing_keys
      ADD CONSTRAINT jwt_signing_keys_app_id_fkey
        FOREIGN KEY (app_id)
        REFERENCES apps (app_id) ON DELETE CASCADE;

    CREATE INDEX IF NOT EXISTS jwt_signing_keys_app_id_index ON jwt_signing_keys (app_id);

    -- EmailVerification

    ALTER TABLE emailverification_verified_emails
      ADD COLUMN IF NOT EXISTS app_id VARCHAR(64) DEFAULT 'public';

    ALTER TABLE emailverification_verified_emails
      DROP CONSTRAINT emailverification_verified_emails_pkey CASCADE;

    ALTER TABLE emailverification_verified_emails
      ADD CONSTRAINT emailverification_verified_emails_pkey
        PRIMARY KEY (app_id, user_id, email);

    ALTER TABLE emailverification_verified_emails
      DROP CONSTRAINT IF EXISTS emailverification_verified_emails_app_id_fkey;

    ALTER TABLE emailverification_verified_emails
      ADD CONSTRAINT emailverification_verified_emails_app_id_fkey
        FOREIGN KEY (app_id)
        REFERENCES apps (app_id) ON DELETE CASCADE;

    CREATE INDEX IF NOT EXISTS emailverification_verified_emails_app_id_index ON emailverification_verified_emails (app_id);

    ------------------------------------------------------------

    ALTER TABLE emailverification_tokens
      ADD COLUMN IF NOT EXISTS app_id VARCHAR(64) DEFAULT 'public',
      ADD COLUMN IF NOT EXISTS tenant_id VARCHAR(64) DEFAULT 'public';

    ALTER TABLE emailverification_tokens
      DROP CONSTRAINT emailverification_tokens_pkey CASCADE;

    ALTER TABLE emailverification_tokens
      ADD CONSTRAINT emailverification_tokens_pkey
        PRIMARY KEY (app_id, tenant_id, user_id, email, token);

    ALTER TABLE emailverification_tokens
      DROP CONSTRAINT IF EXISTS emailverification_tokens_tenant_id_fkey;

    ALTER TABLE emailverification_tokens
      ADD CONSTRAINT emailverification_tokens_tenant_id_fkey
        FOREIGN KEY (app_id, tenant_id)
        REFERENCES tenants (app_id, tenant_id) ON DELETE CASCADE;

    CREATE INDEX IF NOT EXISTS emailverification_tokens_tenant_id_index ON emailverification_tokens (app_id, tenant_id);

    -- EmailPassword

    ALTER TABLE emailpassword_users
      ADD COLUMN IF NOT EXISTS app_id VARCHAR(64) DEFAULT 'public';

    ALTER TABLE emailpassword_users
      DROP CONSTRAINT emailpassword_users_pkey CASCADE;

    ALTER TABLE emailpassword_users
      DROP CONSTRAINT IF EXISTS emailpassword_users_email_key CASCADE;

    ALTER TABLE emailpassword_users
      ADD CONSTRAINT emailpassword_users_pkey
        PRIMARY KEY (app_id, user_id);

    ALTER TABLE emailpassword_users
      DROP CONSTRAINT IF EXISTS emailpassword_users_user_id_fkey;

    ALTER TABLE emailpassword_users
      ADD CONSTRAINT emailpassword_users_user_id_fkey
        FOREIGN KEY (app_id, user_id)
        REFERENCES app_id_to_user_id (app_id, user_id) ON DELETE CASCADE;

    ------------------------------------------------------------

    CREATE TABLE IF NOT EXISTS emailpassword_user_to_tenant (
      app_id VARCHAR(64) DEFAULT 'public',
      tenant_id VARCHAR(64) DEFAULT 'public',
      user_id CHAR(36) NOT NULL,
      email VARCHAR(256) NOT NULL,
      CONSTRAINT emailpassword_user_to_tenant_email_key
        UNIQUE (app_id, tenant_id, email),
      CONSTRAINT emailpassword_user_to_tenant_pkey
        PRIMARY KEY (app_id, tenant_id, user_id),
      CONSTRAINT emailpassword_user_to_tenant_user_id_fkey
        FOREIGN KEY (app_id, tenant_id, user_id)
        REFERENCES all_auth_recipe_users (app_id, tenant_id, user_id) ON DELETE CASCADE
    );

    ALTER TABLE emailpassword_user_to_tenant
      DROP CONSTRAINT IF EXISTS emailpassword_user_to_tenant_email_key;

    ALTER TABLE emailpassword_user_to_tenant
      ADD CONSTRAINT emailpassword_user_to_tenant_email_key
        UNIQUE (app_id, tenant_id, email);

    ALTER TABLE emailpassword_user_to_tenant
      DROP CONSTRAINT IF EXISTS emailpassword_user_to_tenant_user_id_fkey;

    ALTER TABLE emailpassword_user_to_tenant
      ADD CONSTRAINT emailpassword_user_to_tenant_user_id_fkey
        FOREIGN KEY (app_id, tenant_id, user_id)
        REFERENCES all_auth_recipe_users (app_id, tenant_id, user_id) ON DELETE CASCADE;

    INSERT INTO emailpassword_user_to_tenant (user_id, email)
      SELECT user_id, email FROM emailpassword_users ON CONFLICT DO NOTHING;

    ------------------------------------------------------------

    ALTER TABLE emailpassword_pswd_reset_tokens
      ADD COLUMN IF NOT EXISTS app_id VARCHAR(64) DEFAULT 'public';

    ALTER TABLE emailpassword_pswd_reset_tokens
      DROP CONSTRAINT emailpassword_pswd_reset_tokens_pkey CASCADE;

    ALTER TABLE emailpassword_pswd_reset_tokens
      ADD CONSTRAINT emailpassword_pswd_reset_tokens_pkey
        PRIMARY KEY (app_id, user_id, token);

    ALTER TABLE emailpassword_pswd_reset_tokens
      DROP CONSTRAINT IF EXISTS emailpassword_pswd_reset_tokens_user_id_fkey;

    ALTER TABLE emailpassword_pswd_reset_tokens
      ADD CONSTRAINT emailpassword_pswd_reset_tokens_user_id_fkey
        FOREIGN KEY (app_id, user_id)
        REFERENCES emailpassword_users (app_id, user_id) ON DELETE CASCADE;

    CREATE INDEX IF NOT EXISTS emailpassword_pswd_reset_tokens_user_id_index ON emailpassword_pswd_reset_tokens (app_id, user_id);

    -- Passwordless

    ALTER TABLE passwordless_users
      ADD COLUMN IF NOT EXISTS app_id VARCHAR(64) DEFAULT 'public';

    ALTER TABLE passwordless_users
      DROP CONSTRAINT passwordless_users_pkey CASCADE;

    ALTER TABLE passwordless_users
      ADD CONSTRAINT passwordless_users_pkey
        PRIMARY KEY (app_id, user_id);

    ALTER TABLE passwordless_users
      DROP CONSTRAINT IF EXISTS passwordless_users_email_key;

    ALTER TABLE passwordless_users
      DROP CONSTRAINT IF EXISTS passwordless_users_phone_number_key;

    ALTER TABLE passwordless_users
      DROP CONSTRAINT IF EXISTS passwordless_users_user_id_fkey;

    ALTER TABLE passwordless_users
      ADD CONSTRAINT passwordless_users_user_id_fkey
        FOREIGN KEY (app_id, user_id)
        REFERENCES app_id_to_user_id (app_id, user_id) ON DELETE CASCADE;

    ------------------------------------------------------------

    CREATE TABLE IF NOT EXISTS passwordless_user_to_tenant (
      app_id VARCHAR(64) DEFAULT 'public',
      tenant_id VARCHAR(64) DEFAULT 'public',
      user_id CHAR(36) NOT NULL,
      email VARCHAR(256),
      phone_number VARCHAR(256),
      CONSTRAINT passwordless_user_to_tenant_email_key
        UNIQUE (app_id, tenant_id, email),
      CONSTRAINT passwordless_user_to_tenant_phone_number_key
        UNIQUE (app_id, tenant_id, phone_number),
      CONSTRAINT passwordless_user_to_tenant_pkey
        PRIMARY KEY (app_id, tenant_id, user_id),
      CONSTRAINT passwordless_user_to_tenant_user_id_fkey
        FOREIGN KEY (app_id, tenant_id, user_id)
        REFERENCES all_auth_recipe_users (app_id, tenant_id, user_id) ON DELETE CASCADE
    );

    ALTER TABLE passwordless_user_to_tenant
      DROP CONSTRAINT IF EXISTS passwordless_user_to_tenant_user_id_fkey;

    ALTER TABLE passwordless_user_to_tenant
      ADD CONSTRAINT passwordless_user_to_tenant_user_id_fkey
        FOREIGN KEY (app_id, tenant_id, user_id)
        REFERENCES all_auth_recipe_users (app_id, tenant_id, user_id) ON DELETE CASCADE;

    INSERT INTO passwordless_user_to_tenant (user_id, email, phone_number)
      SELECT user_id, email, phone_number FROM passwordless_users ON CONFLICT DO NOTHING;

    ------------------------------------------------------------

    ALTER TABLE passwordless_devices
      ADD COLUMN IF NOT EXISTS app_id VARCHAR(64) DEFAULT 'public',
      ADD COLUMN IF NOT EXISTS tenant_id VARCHAR(64) DEFAULT 'public';

    ALTER TABLE passwordless_devices
      DROP CONSTRAINT passwordless_devices_pkey CASCADE;

    ALTER TABLE passwordless_devices
      ADD CONSTRAINT passwordless_devices_pkey
        PRIMARY KEY (app_id, tenant_id, device_id_hash);

    ALTER TABLE passwordless_devices
      DROP CONSTRAINT IF EXISTS passwordless_devices_tenant_id_fkey;

    ALTER TABLE passwordless_devices
      ADD CONSTRAINT passwordless_devices_tenant_id_fkey
        FOREIGN KEY (app_id, tenant_id)
        REFERENCES tenants (app_id, tenant_id) ON DELETE CASCADE;

    DROP INDEX IF EXISTS passwordless_devices_email_index;

    CREATE INDEX IF NOT EXISTS passwordless_devices_email_index ON passwordless_devices (app_id, tenant_id, email);

    DROP INDEX IF EXISTS passwordless_devices_phone_number_index;

    CREATE INDEX IF NOT EXISTS passwordless_devices_phone_number_index ON passwordless_devices (app_id, tenant_id, phone_number);

    CREATE INDEX IF NOT EXISTS passwordless_devices_tenant_id_index ON passwordless_devices (app_id, tenant_id);

    ------------------------------------------------------------

    ALTER TABLE passwordless_codes
      ADD COLUMN IF NOT EXISTS app_id VARCHAR(64) DEFAULT 'public',
      ADD COLUMN IF NOT EXISTS tenant_id VARCHAR(64) DEFAULT 'public';

    ALTER TABLE passwordless_codes
      DROP CONSTRAINT passwordless_codes_pkey CASCADE;

    ALTER TABLE passwordless_codes
      ADD CONSTRAINT passwordless_codes_pkey
        PRIMARY KEY (app_id, tenant_id, code_id);

    ALTER TABLE passwordless_codes
      DROP CONSTRAINT IF EXISTS passwordless_codes_device_id_hash_fkey;

    ALTER TABLE passwordless_codes
      ADD CONSTRAINT passwordless_codes_device_id_hash_fkey
        FOREIGN KEY (app_id, tenant_id, device_id_hash)
        REFERENCES passwordless_devices (app_id, tenant_id, device_id_hash) ON DELETE CASCADE;

    ALTER TABLE passwordless_codes
      DROP CONSTRAINT passwordless_codes_link_code_hash_key;

    ALTER TABLE passwordless_codes
      DROP CONSTRAINT IF EXISTS passwordless_codes_link_code_hash_key;

    ALTER TABLE passwordless_codes
      ADD CONSTRAINT passwordless_codes_link_code_hash_key
        UNIQUE (app_id, tenant_id, link_code_hash);

    DROP INDEX IF EXISTS passwordless_codes_created_at_index;

    CREATE INDEX IF NOT EXISTS passwordless_codes_created_at_index ON passwordless_codes (app_id, tenant_id, created_at);

    DROP INDEX IF EXISTS passwordless_codes_device_id_hash_index;
    CREATE INDEX IF NOT EXISTS passwordless_codes_device_id_hash_index ON passwordless_codes (app_id, tenant_id, device_id_hash);

    -- ThirdParty

    ALTER TABLE thirdparty_users
      ADD COLUMN IF NOT EXISTS app_id VARCHAR(64) DEFAULT 'public';

    ALTER TABLE thirdparty_users
      DROP CONSTRAINT thirdparty_users_pkey CASCADE;

    ALTER TABLE thirdparty_users
      DROP CONSTRAINT IF EXISTS thirdparty_users_user_id_key CASCADE;

    ALTER TABLE thirdparty_users
      ADD CONSTRAINT thirdparty_users_pkey
        PRIMARY KEY (app_id, user_id);

    ALTER TABLE thirdparty_users
      DROP CONSTRAINT IF EXISTS thirdparty_users_user_id_fkey;

    ALTER TABLE thirdparty_users
      ADD CONSTRAINT thirdparty_users_user_id_fkey
        FOREIGN KEY (app_id, user_id)
        REFERENCES app_id_to_user_id (app_id, user_id) ON DELETE CASCADE;

    DROP INDEX IF EXISTS thirdparty_users_thirdparty_user_id_index;

    CREATE INDEX IF NOT EXISTS thirdparty_users_thirdparty_user_id_index ON thirdparty_users (app_id, third_party_id, third_party_user_id);

    DROP INDEX IF EXISTS thirdparty_users_email_index;

    CREATE INDEX IF NOT EXISTS thirdparty_users_email_index ON thirdparty_users (app_id, email);

    ------------------------------------------------------------

    CREATE TABLE IF NOT EXISTS thirdparty_user_to_tenant (
      app_id VARCHAR(64) DEFAULT 'public',
      tenant_id VARCHAR(64) DEFAULT 'public',
      user_id CHAR(36) NOT NULL,
      third_party_id VARCHAR(28) NOT NULL,
      third_party_user_id VARCHAR(256) NOT NULL,
      CONSTRAINT thirdparty_user_to_tenant_third_party_user_id_key
        UNIQUE (app_id, tenant_id, third_party_id, third_party_user_id),
      CONSTRAINT thirdparty_user_to_tenant_pkey
        PRIMARY KEY (app_id, tenant_id, user_id),
      CONSTRAINT thirdparty_user_to_tenant_user_id_fkey
        FOREIGN KEY (app_id, tenant_id, user_id)
        REFERENCES all_auth_recipe_users (app_id, tenant_id, user_id) ON DELETE CASCADE
    );

    ALTER TABLE thirdparty_user_to_tenant
      DROP CONSTRAINT IF EXISTS thirdparty_user_to_tenant_third_party_user_id_key;

    ALTER TABLE thirdparty_user_to_tenant
      ADD CONSTRAINT thirdparty_user_to_tenant_third_party_user_id_key
        UNIQUE (app_id, tenant_id, third_party_id, third_party_user_id);

    ALTER TABLE thirdparty_user_to_tenant
      DROP CONSTRAINT IF EXISTS thirdparty_user_to_tenant_user_id_fkey;

    ALTER TABLE thirdparty_user_to_tenant
      ADD CONSTRAINT thirdparty_user_to_tenant_user_id_fkey
        FOREIGN KEY (app_id, tenant_id, user_id)
        REFERENCES all_auth_recipe_users (app_id, tenant_id, user_id) ON DELETE CASCADE;

    INSERT INTO thirdparty_user_to_tenant (user_id, third_party_id, third_party_user_id)
      SELECT user_id, third_party_id, third_party_user_id FROM thirdparty_users ON CONFLICT DO NOTHING;

    -- UserIdMapping

    ALTER TABLE userid_mapping
      ADD COLUMN IF NOT EXISTS app_id VARCHAR(64) DEFAULT 'public';

    ALTER TABLE userid_mapping
      DROP CONSTRAINT IF EXISTS userid_mapping_pkey CASCADE;

    ALTER TABLE userid_mapping
      ADD CONSTRAINT userid_mapping_pkey
        PRIMARY KEY (app_id, supertokens_user_id, external_user_id);

    ALTER TABLE userid_mapping
      DROP CONSTRAINT IF EXISTS userid_mapping_supertokens_user_id_key;

    ALTER TABLE userid_mapping
      ADD CONSTRAINT userid_mapping_supertokens_user_id_key
        UNIQUE (app_id, supertokens_user_id);

    ALTER TABLE userid_mapping
      DROP CONSTRAINT IF EXISTS userid_mapping_external_user_id_key;

    ALTER TABLE userid_mapping
      ADD CONSTRAINT userid_mapping_external_user_id_key
        UNIQUE (app_id, external_user_id);

    ALTER TABLE userid_mapping
      DROP CONSTRAINT IF EXISTS userid_mapping_supertokens_user_id_fkey;

    ALTER TABLE userid_mapping
      ADD CONSTRAINT userid_mapping_supertokens_user_id_fkey
        FOREIGN KEY (app_id, supertokens_user_id)
        REFERENCES app_id_to_user_id (app_id, user_id) ON DELETE CASCADE;

    CREATE INDEX IF NOT EXISTS userid_mapping_supertokens_user_id_index ON userid_mapping (app_id, supertokens_user_id);

    -- UserRoles

    ALTER TABLE roles
      ADD COLUMN IF NOT EXISTS app_id VARCHAR(64) DEFAULT 'public';

    ALTER TABLE roles
      DROP CONSTRAINT roles_pkey CASCADE;

    ALTER TABLE roles
      ADD CONSTRAINT roles_pkey
        PRIMARY KEY (app_id, role);

    ALTER TABLE roles
      DROP CONSTRAINT IF EXISTS roles_app_id_fkey;

    ALTER TABLE roles
      ADD CONSTRAINT roles_app_id_fkey
        FOREIGN KEY (app_id)
        REFERENCES apps (app_id) ON DELETE CASCADE;

    CREATE INDEX IF NOT EXISTS roles_app_id_index ON roles (app_id);

    ------------------------------------------------------------

    ALTER TABLE role_permissions
      ADD COLUMN IF NOT EXISTS app_id VARCHAR(64) DEFAULT 'public';

    ALTER TABLE role_permissions
      DROP CONSTRAINT role_permissions_pkey CASCADE;

    ALTER TABLE role_permissions
      ADD CONSTRAINT role_permissions_pkey
        PRIMARY KEY (app_id, role, permission);

    ALTER TABLE role_permissions
      DROP CONSTRAINT IF EXISTS role_permissions_role_fkey;

    ALTER TABLE role_permissions
      ADD CONSTRAINT role_permissions_role_fkey
        FOREIGN KEY (app_id, role)
        REFERENCES roles (app_id, role) ON DELETE CASCADE;

    DROP INDEX IF EXISTS role_permissions_permission_index;

    CREATE INDEX IF NOT EXISTS role_permissions_permission_index ON role_permissions (app_id, permission);

    CREATE INDEX IF NOT EXISTS role_permissions_role_index ON role_permissions (app_id, role);

    ------------------------------------------------------------

    ALTER TABLE user_roles
      ADD COLUMN IF NOT EXISTS app_id VARCHAR(64) DEFAULT 'public',
      ADD COLUMN IF NOT EXISTS tenant_id VARCHAR(64) DEFAULT 'public';

    ALTER TABLE user_roles
      DROP CONSTRAINT user_roles_pkey CASCADE;

    ALTER TABLE user_roles
      ADD CONSTRAINT user_roles_pkey
        PRIMARY KEY (app_id, tenant_id, user_id, role);

    ALTER TABLE user_roles
      DROP CONSTRAINT IF EXISTS user_roles_tenant_id_fkey;

    ALTER TABLE user_roles
      ADD CONSTRAINT user_roles_tenant_id_fkey
        FOREIGN KEY (app_id, tenant_id)
        REFERENCES tenants (app_id, tenant_id) ON DELETE CASCADE;

    ALTER TABLE user_roles
      DROP CONSTRAINT IF EXISTS user_roles_role_fkey;

    ALTER TABLE user_roles
      ADD CONSTRAINT user_roles_role_fkey
        FOREIGN KEY (app_id, role)
        REFERENCES roles (app_id, role) ON DELETE CASCADE;

    DROP INDEX IF EXISTS user_roles_role_index;

    CREATE INDEX IF NOT EXISTS user_roles_role_index ON user_roles (app_id, tenant_id, role);

    CREATE INDEX IF NOT EXISTS user_roles_tenant_id_index ON user_roles (app_id, tenant_id);

    CREATE INDEX IF NOT EXISTS user_roles_app_id_role_index ON user_roles (app_id, role);

    -- UserMetadata

    ALTER TABLE user_metadata
      ADD COLUMN IF NOT EXISTS app_id VARCHAR(64) DEFAULT 'public';

    ALTER TABLE user_metadata
      DROP CONSTRAINT user_metadata_pkey CASCADE;

    ALTER TABLE user_metadata
      ADD CONSTRAINT user_metadata_pkey
        PRIMARY KEY (app_id, user_id);

    ALTER TABLE user_metadata
      DROP CONSTRAINT IF EXISTS user_metadata_app_id_fkey;

    ALTER TABLE user_metadata
      ADD CONSTRAINT user_metadata_app_id_fkey
        FOREIGN KEY (app_id)
        REFERENCES apps (app_id) ON DELETE CASCADE;

    CREATE INDEX IF NOT EXISTS user_metadata_app_id_index ON user_metadata (app_id);

    -- Dashboard

    ALTER TABLE dashboard_users
      ADD COLUMN IF NOT EXISTS app_id VARCHAR(64) DEFAULT 'public';

    ALTER TABLE dashboard_users
      DROP CONSTRAINT dashboard_users_pkey CASCADE;

    ALTER TABLE dashboard_users
      ADD CONSTRAINT dashboard_users_pkey
        PRIMARY KEY (app_id, user_id);

    ALTER TABLE dashboard_users
      DROP CONSTRAINT IF EXISTS dashboard_users_email_key;

    ALTER TABLE dashboard_users
      ADD CONSTRAINT dashboard_users_email_key
        UNIQUE (app_id, email);

    ALTER TABLE dashboard_users
      DROP CONSTRAINT IF EXISTS dashboard_users_app_id_fkey;

    ALTER TABLE dashboard_users
      ADD CONSTRAINT dashboard_users_app_id_fkey
        FOREIGN KEY (app_id)
        REFERENCES apps (app_id) ON DELETE CASCADE;

    CREATE INDEX IF NOT EXISTS dashboard_users_app_id_index ON dashboard_users (app_id);

    ------------------------------------------------------------

    ALTER TABLE dashboard_user_sessions
      ADD COLUMN IF NOT EXISTS app_id VARCHAR(64) DEFAULT 'public';

    ALTER TABLE dashboard_user_sessions
      DROP CONSTRAINT dashboard_user_sessions_pkey CASCADE;

    ALTER TABLE dashboard_user_sessions
      ADD CONSTRAINT dashboard_user_sessions_pkey
        PRIMARY KEY (app_id, session_id);

    ALTER TABLE dashboard_user_sessions
      DROP CONSTRAINT IF EXISTS dashboard_user_sessions_user_id_fkey;

    ALTER TABLE dashboard_user_sessions
      ADD CONSTRAINT dashboard_user_sessions_user_id_fkey
        FOREIGN KEY (app_id, user_id)
        REFERENCES dashboard_users (app_id, user_id) ON DELETE CASCADE;

    CREATE INDEX IF NOT EXISTS dashboard_user_sessions_user_id_index ON dashboard_user_sessions (app_id, user_id);

    -- TOTP

    ALTER TABLE totp_users
      ADD COLUMN IF NOT EXISTS app_id VARCHAR(64) DEFAULT 'public';

    ALTER TABLE totp_users
      DROP CONSTRAINT totp_users_pkey CASCADE;

    ALTER TABLE totp_users
      ADD CONSTRAINT totp_users_pkey
        PRIMARY KEY (app_id, user_id);

    ALTER TABLE totp_users
      DROP CONSTRAINT IF EXISTS totp_users_app_id_fkey;

    ALTER TABLE totp_users
      ADD CONSTRAINT totp_users_app_id_fkey
        FOREIGN KEY (app_id)
        REFERENCES apps (app_id) ON DELETE CASCADE;

    CREATE INDEX IF NOT EXISTS totp_users_app_id_index ON totp_users (app_id);

    ------------------------------------------------------------

    ALTER TABLE totp_user_devices
      ADD COLUMN IF NOT EXISTS app_id VARCHAR(64) DEFAULT 'public';

    ALTER TABLE totp_user_devices
      DROP CONSTRAINT totp_user_devices_pkey;

    ALTER TABLE totp_user_devices
      ADD CONSTRAINT totp_user_devices_pkey
        PRIMARY KEY (app_id, user_id, device_name);

    ALTER TABLE totp_user_devices
      DROP CONSTRAINT IF EXISTS totp_user_devices_user_id_fkey;

    ALTER TABLE totp_user_devices
      ADD CONSTRAINT totp_user_devices_user_id_fkey
        FOREIGN KEY (app_id, user_id)
        REFERENCES totp_users (app_id, user_id) ON DELETE CASCADE;

    CREATE INDEX IF NOT EXISTS totp_user_devices_user_id_index ON totp_user_devices (app_id, user_id);

    ------------------------------------------------------------

    ALTER TABLE totp_used_codes
      ADD COLUMN IF NOT EXISTS app_id VARCHAR(64) DEFAULT 'public',
      ADD COLUMN IF NOT EXISTS tenant_id VARCHAR(64) DEFAULT 'public';

    ALTER TABLE totp_used_codes
      DROP CONSTRAINT totp_used_codes_pkey CASCADE;

    ALTER TABLE totp_used_codes
      ADD CONSTRAINT totp_used_codes_pkey
        PRIMARY KEY (app_id, tenant_id, user_id, created_time_ms);

    ALTER TABLE totp_used_codes
      DROP CONSTRAINT IF EXISTS totp_used_codes_user_id_fkey;

    ALTER TABLE totp_used_codes
      ADD CONSTRAINT totp_used_codes_user_id_fkey
        FOREIGN KEY (app_id, user_id)
        REFERENCES totp_users (app_id, user_id) ON DELETE CASCADE;

    ALTER TABLE totp_used_codes
      DROP CONSTRAINT IF EXISTS totp_used_codes_tenant_id_fkey;

    ALTER TABLE totp_used_codes
      ADD CONSTRAINT totp_used_codes_tenant_id_fkey
        FOREIGN KEY (app_id, tenant_id)
        REFERENCES tenants (app_id, tenant_id) ON DELETE CASCADE;

    DROP INDEX IF EXISTS totp_used_codes_expiry_time_ms_index;

    CREATE INDEX IF NOT EXISTS totp_used_codes_expiry_time_ms_index ON totp_used_codes (app_id, tenant_id, expiry_time_ms);

    CREATE INDEX IF NOT EXISTS totp_used_codes_user_id_index ON totp_used_codes (app_id, user_id);

    CREATE INDEX IF NOT EXISTS totp_used_codes_tenant_id_index ON totp_used_codes (app_id, tenant_id);

    -- ActiveUsers

    ALTER TABLE user_last_active
      ADD COLUMN IF NOT EXISTS app_id VARCHAR(64) DEFAULT 'public';

    ALTER TABLE user_last_active
      DROP CONSTRAINT user_last_active_pkey CASCADE;

    ALTER TABLE user_last_active
      ADD CONSTRAINT user_last_active_pkey
        PRIMARY KEY (app_id, user_id);

    ALTER TABLE user_last_active
      DROP CONSTRAINT IF EXISTS user_last_active_app_id_fkey;

    ALTER TABLE user_last_active
      ADD CONSTRAINT user_last_active_app_id_fkey
        FOREIGN KEY (app_id)
        REFERENCES apps (app_id) ON DELETE CASCADE;

    CREATE INDEX IF NOT EXISTS user_last_active_app_id_index ON user_last_active (app_id);

    ```

    </details>

    <details>

    <summary>If using MySQL</summary>

   #### Run the following SQL script

    ```sql
    -- helper stored procedures
    DELIMITER //

    CREATE PROCEDURE st_drop_all_fkeys()
    BEGIN
      DECLARE done INT DEFAULT FALSE;
      DECLARE dropCommand VARCHAR(255);
      DECLARE dropCur CURSOR for
              SELECT concat('ALTER TABLE ', table_schema,'.',table_name,' DROP FOREIGN KEY ', constraint_name, ';')
              FROM information_schema.table_constraints
              WHERE constraint_type='FOREIGN KEY'
                  AND table_schema = DATABASE()
                  AND table_name in (
                    'all_auth_recipe_users',
                    'dashboard_user_sessions',
                    'dashboard_users',
                    'emailpassword_pswd_reset_tokens',
                    'emailpassword_users',
                    'emailverification_tokens',
                    'emailverification_verified_emails',
                    'jwt_signing_keys',
                    'key_value',
                    'passwordless_codes',
                    'passwordless_devices',
                    'passwordless_users',
                    'role_permissions',
                    'roles',
                    'session_access_token_signing_keys',
                    'session_info',
                    'thirdparty_users',
                    'totp_used_codes',
                    'totp_user_devices',
                    'totp_users',
                    'user_last_active',
                    'user_metadata',
                    'user_roles',
                    'userid_mapping'
                  );

      DECLARE CONTINUE handler for NOT found SET done = true;
        OPEN dropCur;

        read_loop: LOOP
            FETCH dropCur INTO dropCommand;
            IF done THEN
                leave read_loop;
            END IF;

            SET @sdropCommand = dropCommand;

            PREPARE dropClientUpdateKeyStmt FROM @sdropCommand;

            EXECUTE dropClientUpdateKeyStmt;

            DEALLOCATE prepare dropClientUpdateKeyStmt;
        END LOOP;

        CLOSE dropCur;
    END //

    --

    CREATE PROCEDURE st_drop_all_pkeys()
    BEGIN
      DECLARE done INT DEFAULT FALSE;
      DECLARE dropCommand VARCHAR(255);
      DECLARE dropCur CURSOR for
              SELECT concat('ALTER TABLE ', table_schema,'.',table_name,' DROP PRIMARY KEY ', ';')
              FROM information_schema.table_constraints
              WHERE constraint_type='PRIMARY KEY'
                  AND table_schema = DATABASE()
                  AND table_name in (
                    'all_auth_recipe_users',
                    'dashboard_user_sessions',
                    'dashboard_users',
                    'emailpassword_pswd_reset_tokens',
                    'emailpassword_users',
                    'emailverification_tokens',
                    'emailverification_verified_emails',
                    'jwt_signing_keys',
                    'key_value',
                    'passwordless_codes',
                    'passwordless_devices',
                    'passwordless_users',
                    'role_permissions',
                    'roles',
                    'session_access_token_signing_keys',
                    'session_info',
                    'thirdparty_users',
                    'totp_used_codes',
                    'totp_user_devices',
                    'totp_users',
                    'user_last_active',
                    'user_metadata',
                    'user_roles',
                    'userid_mapping'
                  );

      DECLARE CONTINUE handler for NOT found SET done = true;
        OPEN dropCur;

        read_loop: LOOP
            FETCH dropCur INTO dropCommand;
            IF done THEN
                leave read_loop;
            END IF;

            SET @sdropCommand = dropCommand;

            PREPARE dropClientUpdateKeyStmt FROM @sdropCommand;

            EXECUTE dropClientUpdateKeyStmt;

            DEALLOCATE prepare dropClientUpdateKeyStmt;
        END LOOP;

        CLOSE dropCur;
    END //

    --

    CREATE PROCEDURE st_drop_all_keys()
    BEGIN
      DECLARE done INT DEFAULT FALSE;
      DECLARE dropCommand VARCHAR(255);
      DECLARE dropCur CURSOR for
              SELECT concat('ALTER TABLE ', table_schema,'.',table_name,' DROP INDEX ', constraint_name, ';')
              FROM information_schema.table_constraints
              WHERE constraint_type='UNIQUE'
                  AND table_schema = DATABASE()
                  AND table_name in (
                    'all_auth_recipe_users',
                    'dashboard_user_sessions',
                    'dashboard_users',
                    'emailpassword_pswd_reset_tokens',
                    'emailpassword_users',
                    'emailverification_tokens',
                    'emailverification_verified_emails',
                    'jwt_signing_keys',
                    'key_value',
                    'passwordless_codes',
                    'passwordless_devices',
                    'passwordless_users',
                    'role_permissions',
                    'roles',
                    'session_access_token_signing_keys',
                    'session_info',
                    'thirdparty_users',
                    'totp_used_codes',
                    'totp_user_devices',
                    'totp_users',
                    'user_last_active',
                    'user_metadata',
                    'user_roles',
                    'userid_mapping'
                  );

      DECLARE CONTINUE handler for NOT found SET done = true;
        OPEN dropCur;

        read_loop: LOOP
            FETCH dropCur INTO dropCommand;
            IF done THEN
                leave read_loop;
            END IF;

            SET @sdropCommand = dropCommand;

            PREPARE dropClientUpdateKeyStmt FROM @sdropCommand;

            EXECUTE dropClientUpdateKeyStmt;

            DEALLOCATE prepare dropClientUpdateKeyStmt;
        END LOOP;

        CLOSE dropCur;
    END //

    --

    CREATE PROCEDURE st_drop_all_indexes()
    BEGIN
      DECLARE done INT DEFAULT FALSE;
      DECLARE dropCommand VARCHAR(255);
      DECLARE dropCur CURSOR for
              SELECT DISTINCT concat('ALTER TABLE ', table_schema, '.', table_name, ' DROP INDEX ', index_name, ';')
              FROM information_schema.statistics
              WHERE NON_UNIQUE = 1
                AND table_schema = database()
                AND table_name in (
                  'all_auth_recipe_users',
                  'dashboard_user_sessions',
                  'dashboard_users',
                  'emailpassword_pswd_reset_tokens',
                  'emailpassword_users',
                  'emailverification_tokens',
                  'emailverification_verified_emails',
                  'jwt_signing_keys',
                  'key_value',
                  'passwordless_codes',
                  'passwordless_devices',
                  'passwordless_users',
                  'role_permissions',
                  'roles',
                  'session_access_token_signing_keys',
                  'session_info',
                  'thirdparty_users',
                  'totp_used_codes',
                  'totp_user_devices',
                  'totp_users',
                  'user_last_active',
                  'user_metadata',
                  'user_roles',
                  'userid_mapping'
                );

      DECLARE CONTINUE handler for NOT found SET done = true;
        OPEN dropCur;

        read_loop: LOOP
            FETCH dropCur INTO dropCommand;
            IF done THEN
                leave read_loop;
            END IF;

            SET @sdropCommand = dropCommand;

            PREPARE dropClientUpdateKeyStmt FROM @sdropCommand;

            EXECUTE dropClientUpdateKeyStmt;

            DEALLOCATE prepare dropClientUpdateKeyStmt;
        END LOOP;

        CLOSE dropCur;
    END //

    --

    CREATE PROCEDURE st_add_column_if_not_exists(
    IN p_table_name varchar(50),
    IN p_column_name varchar(50),
    IN p_column_type varchar(50),
    IN p_additional varchar(100),
    OUT p_status_message varchar(100))
        READS SQL DATA
    BEGIN
        DECLARE v_count INT;

        # Check wether column exist or not
        SELECT count(*) INTO v_count
        FROM information_schema.columns
        WHERE table_schema = database()
            AND table_name   = p_table_name
            AND column_name  = p_column_name;

        IF v_count > 0 THEN
          # Return column already exists message
          SELECT 'Column already Exists' INTO p_status_message;
        ELSE
            # Add Column and return success message
          set @ddl_addcolumn=CONCAT('ALTER TABLE ',database(),'.',p_table_name,
          ' ADD COLUMN ',p_column_name,' ',p_column_type,' ',p_additional);
        prepare add_column_sql from @ddl_addcolumn;
        execute add_column_sql;
          SELECT 'Column Successfully  Created!' INTO p_status_message;
        END IF;
    END //

    DELIMITER ;
    -- Drop constraints and indexes

    CALL st_drop_all_fkeys();
    CALL st_drop_all_keys();
    CALL st_drop_all_pkeys();
    CALL st_drop_all_indexes();

    -- General Tables

    CREATE TABLE IF NOT EXISTS apps  (
      app_id VARCHAR(64) NOT NULL DEFAULT 'public',
      created_at_time BIGINT UNSIGNED
    );

    ALTER TABLE apps
      ADD PRIMARY KEY(app_id);

    INSERT IGNORE INTO apps (app_id, created_at_time)
      VALUES ('public', 0);

    --

    CREATE TABLE IF NOT EXISTS tenants (
      app_id VARCHAR(64) NOT NULL DEFAULT 'public',
      tenant_id VARCHAR(64) NOT NULL DEFAULT 'public',
      created_at_time BIGINT UNSIGNED
    );

    ALTER TABLE tenants
      ADD PRIMARY KEY(app_id, tenant_id);

    ALTER TABLE tenants
      ADD FOREIGN KEY (app_id)
        REFERENCES apps (app_id) ON DELETE CASCADE;

    INSERT IGNORE INTO tenants (app_id, tenant_id, created_at_time)
      VALUES ('public', 'public', 0);

    --

    CALL st_add_column_if_not_exists('key_value', 'app_id', 'VARCHAR(64)', 'NOT NULL DEFAULT \'public\'', @status_message);
    CALL st_add_column_if_not_exists('key_value', 'tenant_id', 'VARCHAR(64)', 'NOT NULL DEFAULT \'public\'', @status_message);

    ALTER TABLE key_value
      ADD PRIMARY KEY (app_id, tenant_id, name);

    ALTER TABLE key_value
      ADD FOREIGN KEY (app_id, tenant_id)
        REFERENCES tenants (app_id, tenant_id) ON DELETE CASCADE;

    --

    CREATE TABLE IF NOT EXISTS app_id_to_user_id (
      app_id VARCHAR(64) NOT NULL DEFAULT 'public',
      user_id CHAR(36) NOT NULL,
      recipe_id VARCHAR(128) NOT NULL
    );

    ALTER TABLE app_id_to_user_id
      ADD PRIMARY KEY (app_id, user_id);

    ALTER TABLE app_id_to_user_id
      ADD FOREIGN KEY (app_id)
        REFERENCES apps (app_id) ON DELETE CASCADE;

    INSERT IGNORE INTO app_id_to_user_id (user_id, recipe_id)
      SELECT user_id, recipe_id
      FROM all_auth_recipe_users;

    --

    CALL st_add_column_if_not_exists('all_auth_recipe_users', 'app_id', 'VARCHAR(64)', 'NOT NULL DEFAULT \'public\'', @status_message);
    CALL st_add_column_if_not_exists('all_auth_recipe_users', 'tenant_id', 'VARCHAR(64)', 'NOT NULL DEFAULT \'public\'', @status_message);

    ALTER TABLE all_auth_recipe_users
      ADD PRIMARY KEY (app_id, tenant_id, user_id);

    ALTER TABLE all_auth_recipe_users
      ADD FOREIGN KEY (app_id, tenant_id)
        REFERENCES tenants (app_id, tenant_id) ON DELETE CASCADE;

    ALTER TABLE all_auth_recipe_users
      ADD FOREIGN KEY (app_id, user_id)
        REFERENCES app_id_to_user_id (app_id, user_id) ON DELETE CASCADE;

    CREATE INDEX all_auth_recipe_users_pagination_index ON all_auth_recipe_users (time_joined DESC, user_id DESC, tenant_id DESC, app_id DESC);

    -- Multitenancy

    CREATE TABLE IF NOT EXISTS tenant_configs (
      connection_uri_domain VARCHAR(256) DEFAULT '',
      app_id VARCHAR(64) DEFAULT 'public',
      tenant_id VARCHAR(64) DEFAULT 'public',
      core_config TEXT,
      email_password_enabled BOOLEAN,
      passwordless_enabled BOOLEAN,
      third_party_enabled BOOLEAN
    );

    ALTER TABLE tenant_configs
      ADD PRIMARY KEY (connection_uri_domain, app_id, tenant_id);

    --

    CREATE TABLE IF NOT EXISTS tenant_thirdparty_providers (
      connection_uri_domain VARCHAR(256) DEFAULT '',
      app_id VARCHAR(64) DEFAULT 'public',
      tenant_id VARCHAR(64) DEFAULT 'public',
      third_party_id VARCHAR(28) NOT NULL,
      name VARCHAR(64),
      authorization_endpoint TEXT,
      authorization_endpoint_query_params TEXT,
      token_endpoint TEXT,
      token_endpoint_body_params TEXT,
      user_info_endpoint TEXT,
      user_info_endpoint_query_params TEXT,
      user_info_endpoint_headers TEXT,
      jwks_uri TEXT,
      oidc_discovery_endpoint TEXT,
      require_email BOOLEAN,
      user_info_map_from_id_token_payload_user_id VARCHAR(64),
      user_info_map_from_id_token_payload_email VARCHAR(64),
      user_info_map_from_id_token_payload_email_verified VARCHAR(64),
      user_info_map_from_user_info_endpoint_user_id VARCHAR(64),
      user_info_map_from_user_info_endpoint_email VARCHAR(64),
      user_info_map_from_user_info_endpoint_email_verified VARCHAR(64)
    );

    ALTER TABLE tenant_thirdparty_providers
      ADD PRIMARY KEY (connection_uri_domain, app_id, tenant_id, third_party_id);

    ALTER TABLE tenant_thirdparty_providers
      ADD FOREIGN KEY (connection_uri_domain, app_id, tenant_id)
        REFERENCES tenant_configs (connection_uri_domain, app_id, tenant_id) ON DELETE CASCADE;

    --

    CREATE TABLE IF NOT EXISTS tenant_thirdparty_provider_clients (
      connection_uri_domain VARCHAR(256) DEFAULT '',
      app_id VARCHAR(64) DEFAULT 'public',
      tenant_id VARCHAR(64) DEFAULT 'public',
      third_party_id VARCHAR(28) NOT NULL,
      client_type VARCHAR(64) NOT NULL DEFAULT '',
      client_id VARCHAR(256) NOT NULL,
      client_secret TEXT,
      scope TEXT,
      force_pkce BOOLEAN,
      additional_config TEXT
    );

    ALTER TABLE tenant_thirdparty_provider_clients
      ADD PRIMARY KEY (connection_uri_domain, app_id, tenant_id, third_party_id, client_type);

    ALTER TABLE tenant_thirdparty_provider_clients
      ADD FOREIGN KEY (connection_uri_domain, app_id, tenant_id, third_party_id)
        REFERENCES tenant_thirdparty_providers (connection_uri_domain, app_id, tenant_id, third_party_id) ON DELETE CASCADE;


    -- Session

    CALL st_add_column_if_not_exists('session_info', 'app_id', 'VARCHAR(64)', 'NOT NULL DEFAULT \'public\'', @status_message);
    CALL st_add_column_if_not_exists('session_info', 'tenant_id', 'VARCHAR(64)', 'NOT NULL DEFAULT \'public\'', @status_message);

    ALTER TABLE session_info
      ADD PRIMARY KEY (app_id, tenant_id, session_handle);

    ALTER TABLE session_info
      ADD FOREIGN KEY (app_id, tenant_id)
        REFERENCES tenants (app_id, tenant_id) ON DELETE CASCADE;

    CREATE INDEX session_expiry_index ON session_info (expires_at);

    --

    CALL st_add_column_if_not_exists('session_access_token_signing_keys', 'app_id', 'VARCHAR(64)', 'NOT NULL DEFAULT \'public\'', @status_message);

    ALTER TABLE session_access_token_signing_keys
      ADD PRIMARY KEY (app_id, created_at_time);

    ALTER TABLE session_access_token_signing_keys
      ADD FOREIGN KEY (app_id)
        REFERENCES apps (app_id) ON DELETE CASCADE;

    -- JWT

    CALL st_add_column_if_not_exists('jwt_signing_keys', 'app_id', 'VARCHAR(64)', 'NOT NULL DEFAULT \'public\'', @status_message);

    ALTER TABLE jwt_signing_keys
      ADD PRIMARY KEY (app_id, key_id);

    ALTER TABLE jwt_signing_keys
      ADD FOREIGN KEY (app_id)
        REFERENCES apps (app_id) ON DELETE CASCADE;

    -- EmailVerification

    CALL st_add_column_if_not_exists('emailverification_verified_emails', 'app_id', 'VARCHAR(64)', 'NOT NULL DEFAULT \'public\'', @status_message);

    ALTER TABLE emailverification_verified_emails
      ADD PRIMARY KEY (app_id, user_id, email);

    ALTER TABLE emailverification_verified_emails
      ADD FOREIGN KEY (app_id)
        REFERENCES apps (app_id) ON DELETE CASCADE;

    --

    CALL st_add_column_if_not_exists('emailverification_tokens', 'app_id', 'VARCHAR(64)', 'NOT NULL DEFAULT \'public\'', @status_message);
    CALL st_add_column_if_not_exists('emailverification_tokens', 'tenant_id', 'VARCHAR(64)', 'NOT NULL DEFAULT \'public\'', @status_message);

    ALTER TABLE emailverification_tokens
      ADD PRIMARY KEY (app_id, tenant_id, user_id, email, token);

    ALTER TABLE emailverification_tokens
      ADD FOREIGN KEY (app_id, tenant_id)
        REFERENCES tenants (app_id, tenant_id) ON DELETE CASCADE;

    ALTER TABLE emailverification_tokens
      ADD CONSTRAINT token UNIQUE (token);

    CREATE INDEX emailverification_tokens_index ON emailverification_tokens(token_expiry);

    -- EmailPassword

    CALL st_add_column_if_not_exists('emailpassword_users', 'app_id', 'VARCHAR(64)', 'NOT NULL DEFAULT \'public\'', @status_message);

    ALTER TABLE emailpassword_users
      ADD PRIMARY KEY (app_id, user_id);

    ALTER TABLE emailpassword_users
      ADD FOREIGN KEY (app_id, user_id)
        REFERENCES app_id_to_user_id (app_id, user_id) ON DELETE CASCADE;

    -- --

    CREATE TABLE IF NOT EXISTS emailpassword_user_to_tenant (
      app_id VARCHAR(64) DEFAULT 'public',
      tenant_id VARCHAR(64) DEFAULT 'public',
      user_id CHAR(36) NOT NULL,
      email VARCHAR(256) NOT NULL
    );

    ALTER TABLE emailpassword_user_to_tenant
      ADD PRIMARY KEY (app_id, tenant_id, user_id);

    ALTER TABLE emailpassword_user_to_tenant
      ADD CONSTRAINT email UNIQUE (app_id, tenant_id, email);

    ALTER TABLE emailpassword_user_to_tenant
      ADD CONSTRAINT FOREIGN KEY (app_id, tenant_id, user_id)
        REFERENCES all_auth_recipe_users (app_id, tenant_id, user_id) ON DELETE CASCADE;

    INSERT IGNORE INTO emailpassword_user_to_tenant (user_id, email)
      SELECT user_id, email FROM emailpassword_users;

    --

    CALL st_add_column_if_not_exists('emailpassword_pswd_reset_tokens', 'app_id', 'VARCHAR(64)', 'NOT NULL DEFAULT \'public\'', @status_message);

    ALTER TABLE emailpassword_pswd_reset_tokens
      ADD PRIMARY KEY (app_id, user_id, token);

    ALTER TABLE emailpassword_pswd_reset_tokens
      ADD FOREIGN KEY (app_id, user_id)
        REFERENCES emailpassword_users (app_id, user_id) ON DELETE CASCADE;

    ALTER TABLE emailpassword_pswd_reset_tokens
      ADD CONSTRAINT token UNIQUE (token);

    CREATE INDEX emailpassword_password_reset_token_expiry_index ON emailpassword_pswd_reset_tokens (token_expiry);

    -- Passwordless

    CALL st_add_column_if_not_exists('passwordless_users', 'app_id', 'VARCHAR(64)', 'NOT NULL DEFAULT \'public\'', @status_message);

    ALTER TABLE passwordless_users
      ADD PRIMARY KEY (app_id, user_id);

    ALTER TABLE passwordless_users
      ADD FOREIGN KEY (app_id, user_id)
        REFERENCES app_id_to_user_id (app_id, user_id) ON DELETE CASCADE;

    --

    CREATE TABLE IF NOT EXISTS passwordless_user_to_tenant (
      app_id VARCHAR(64) DEFAULT 'public',
      tenant_id VARCHAR(64) DEFAULT 'public',
      user_id CHAR(36) NOT NULL,
      email VARCHAR(256),
      phone_number VARCHAR(256)
    );

    ALTER TABLE passwordless_user_to_tenant
      ADD PRIMARY KEY (app_id, tenant_id, user_id);

    ALTER TABLE passwordless_user_to_tenant
      ADD CONSTRAINT email UNIQUE (app_id, tenant_id, email);

    ALTER TABLE passwordless_user_to_tenant
      ADD CONSTRAINT phone_number UNIQUE (app_id, tenant_id, phone_number);

    ALTER TABLE passwordless_user_to_tenant
      ADD FOREIGN KEY (app_id, tenant_id, user_id)
        REFERENCES all_auth_recipe_users (app_id, tenant_id, user_id) ON DELETE CASCADE;

    INSERT IGNORE INTO passwordless_user_to_tenant (user_id, email, phone_number)
      SELECT user_id, email, phone_number FROM passwordless_users;

    --

    CALL st_add_column_if_not_exists('passwordless_devices', 'app_id', 'VARCHAR(64)', 'NOT NULL DEFAULT \'public\'', @status_message);
    CALL st_add_column_if_not_exists('passwordless_devices', 'tenant_id', 'VARCHAR(64)', 'NOT NULL DEFAULT \'public\'', @status_message);

    ALTER TABLE passwordless_devices
      ADD PRIMARY KEY (app_id, tenant_id, device_id_hash);

    ALTER TABLE passwordless_devices
      ADD FOREIGN KEY (app_id, tenant_id)
        REFERENCES tenants (app_id, tenant_id) ON DELETE CASCADE;

    CREATE INDEX passwordless_devices_email_index ON passwordless_devices (app_id, tenant_id, email);

    CREATE INDEX passwordless_devices_phone_number_index ON passwordless_devices (app_id, tenant_id, phone_number);

    --

    CALL st_add_column_if_not_exists('passwordless_codes', 'app_id', 'VARCHAR(64)', 'NOT NULL DEFAULT \'public\'', @status_message);
    CALL st_add_column_if_not_exists('passwordless_codes', 'tenant_id', 'VARCHAR(64)', 'NOT NULL DEFAULT \'public\'', @status_message);

    ALTER TABLE passwordless_codes
      ADD PRIMARY KEY (app_id, tenant_id, code_id);

    ALTER TABLE passwordless_codes
      ADD FOREIGN KEY (app_id, tenant_id, device_id_hash)
        REFERENCES passwordless_devices (app_id, tenant_id, device_id_hash) ON DELETE CASCADE;

    ALTER TABLE passwordless_codes
      ADD CONSTRAINT link_code_hash
        UNIQUE (app_id, tenant_id, link_code_hash);

    CREATE INDEX passwordless_codes_created_at_index ON passwordless_codes (app_id, tenant_id, created_at);

    -- ThirdParty

    CALL st_add_column_if_not_exists('thirdparty_users', 'app_id', 'VARCHAR(64)', 'NOT NULL DEFAULT \'public\'', @status_message);

    ALTER TABLE thirdparty_users
      ADD PRIMARY KEY (app_id, user_id);

    ALTER TABLE thirdparty_users
      ADD FOREIGN KEY (app_id, user_id)
        REFERENCES app_id_to_user_id (app_id, user_id) ON DELETE CASCADE;

    CREATE INDEX thirdparty_users_thirdparty_user_id_index ON thirdparty_users (app_id, third_party_id, third_party_user_id);

    CREATE INDEX thirdparty_users_email_index ON thirdparty_users (app_id, email);

    --

    CREATE TABLE IF NOT EXISTS thirdparty_user_to_tenant (
      app_id VARCHAR(64) DEFAULT 'public',
      tenant_id VARCHAR(64) DEFAULT 'public',
      user_id CHAR(36) NOT NULL,
      third_party_id VARCHAR(28) NOT NULL,
      third_party_user_id VARCHAR(256) NOT NULL
    );

    ALTER TABLE thirdparty_user_to_tenant
      ADD PRIMARY KEY (app_id, tenant_id, user_id);

    ALTER TABLE thirdparty_user_to_tenant
      ADD CONSTRAINT third_party_user_id
        UNIQUE (app_id, tenant_id, third_party_id, third_party_user_id);

    ALTER TABLE thirdparty_user_to_tenant
      ADD FOREIGN KEY (app_id, tenant_id, user_id)
        REFERENCES all_auth_recipe_users (app_id, tenant_id, user_id) ON DELETE CASCADE;

    INSERT IGNORE INTO thirdparty_user_to_tenant (user_id, third_party_id, third_party_user_id)
      SELECT user_id, third_party_id, third_party_user_id FROM thirdparty_users;

    -- UserIdMapping

    CALL st_add_column_if_not_exists('userid_mapping', 'app_id', 'VARCHAR(64)', 'NOT NULL DEFAULT \'public\'', @status_message);

    ALTER TABLE userid_mapping
      ADD PRIMARY KEY (app_id, supertokens_user_id, external_user_id);

    ALTER TABLE userid_mapping
      ADD CONSTRAINT supertokens_user_id
        UNIQUE (app_id, supertokens_user_id);

    ALTER TABLE userid_mapping
      ADD CONSTRAINT external_user_id
        UNIQUE (app_id, external_user_id);

    ALTER TABLE userid_mapping
      ADD FOREIGN KEY (app_id, supertokens_user_id)
        REFERENCES app_id_to_user_id (app_id, user_id) ON DELETE CASCADE;

    -- UserRoles

    CALL st_add_column_if_not_exists('roles', 'app_id', 'VARCHAR(64)', 'NOT NULL DEFAULT \'public\'', @status_message);

    ALTER TABLE roles
      ADD PRIMARY KEY (app_id, role);

    ALTER TABLE roles
      ADD FOREIGN KEY (app_id)
        REFERENCES apps (app_id) ON DELETE CASCADE;

    --

    CALL st_add_column_if_not_exists('role_permissions', 'app_id', 'VARCHAR(64)', 'NOT NULL DEFAULT \'public\'', @status_message);

    ALTER TABLE role_permissions
      ADD PRIMARY KEY (app_id, role, permission);

    ALTER TABLE role_permissions
      ADD FOREIGN KEY (app_id, role)
        REFERENCES roles (app_id, role) ON DELETE CASCADE;

    CREATE INDEX role_permissions_permission_index ON role_permissions (app_id, permission);

    --

    CALL st_add_column_if_not_exists('user_roles', 'app_id', 'VARCHAR(64)', 'NOT NULL DEFAULT \'public\'', @status_message);
    CALL st_add_column_if_not_exists('user_roles', 'tenant_id', 'VARCHAR(64)', 'NOT NULL DEFAULT \'public\'', @status_message);

    ALTER TABLE user_roles
      ADD PRIMARY KEY (app_id, tenant_id, user_id, role);

    ALTER TABLE user_roles
      ADD FOREIGN KEY (app_id, role)
        REFERENCES roles (app_id, role) ON DELETE CASCADE;

    ALTER TABLE user_roles
      ADD FOREIGN KEY (app_id, tenant_id)
        REFERENCES tenants (app_id, tenant_id) ON DELETE CASCADE;

    CREATE INDEX user_roles_role_index ON user_roles (app_id, tenant_id, role);

    -- UserMetadata

    CALL st_add_column_if_not_exists('user_metadata', 'app_id', 'VARCHAR(64)', 'NOT NULL DEFAULT \'public\'', @status_message);

    ALTER TABLE user_metadata
      ADD PRIMARY KEY (app_id, user_id);

    ALTER TABLE user_metadata
      ADD FOREIGN KEY (app_id)
        REFERENCES apps (app_id) ON DELETE CASCADE;

    -- Dashboard

    CALL st_add_column_if_not_exists('dashboard_users', 'app_id', 'VARCHAR(64)', 'NOT NULL DEFAULT \'public\'', @status_message);

    ALTER TABLE dashboard_users
      ADD PRIMARY KEY (app_id, user_id);

    ALTER TABLE dashboard_users
      ADD CONSTRAINT email
        UNIQUE (app_id, email);

    ALTER TABLE dashboard_users
      ADD FOREIGN KEY (app_id)
        REFERENCES apps (app_id) ON DELETE CASCADE;

    --

    CALL st_add_column_if_not_exists('dashboard_user_sessions', 'app_id', 'VARCHAR(64)', 'NOT NULL DEFAULT \'public\'', @status_message);

    ALTER TABLE dashboard_user_sessions
      ADD PRIMARY KEY (app_id, session_id);

    ALTER TABLE dashboard_user_sessions
      ADD FOREIGN KEY (app_id, user_id)
        REFERENCES dashboard_users (app_id, user_id) ON DELETE CASCADE;

    CREATE INDEX dashboard_user_sessions_expiry_index ON dashboard_user_sessions (expiry);

    -- TOTP

    CALL st_add_column_if_not_exists('totp_users', 'app_id', 'VARCHAR(64)', 'NOT NULL DEFAULT \'public\'', @status_message);

    ALTER TABLE totp_users
      ADD PRIMARY KEY (app_id, user_id);

    ALTER TABLE totp_users
      ADD FOREIGN KEY (app_id)
        REFERENCES apps (app_id) ON DELETE CASCADE;

    --

    CALL st_add_column_if_not_exists('totp_user_devices', 'app_id', 'VARCHAR(64)', 'NOT NULL DEFAULT \'public\'', @status_message);

    ALTER TABLE totp_user_devices
      ADD PRIMARY KEY (app_id, user_id, device_name);

    ALTER TABLE totp_user_devices
      ADD FOREIGN KEY (app_id, user_id)
        REFERENCES totp_users (app_id, user_id) ON DELETE CASCADE;

    --

    CALL st_add_column_if_not_exists('totp_used_codes', 'app_id', 'VARCHAR(64)', 'NOT NULL DEFAULT \'public\'', @status_message);
    CALL st_add_column_if_not_exists('totp_used_codes', 'tenant_id', 'VARCHAR(64)', 'NOT NULL DEFAULT \'public\'', @status_message);

    ALTER TABLE totp_used_codes
      ADD PRIMARY KEY (app_id, tenant_id, user_id, created_time_ms);

    ALTER TABLE totp_used_codes
      ADD FOREIGN KEY (app_id, user_id)
        REFERENCES totp_users (app_id, user_id) ON DELETE CASCADE;

    ALTER TABLE totp_used_codes
      ADD FOREIGN KEY (app_id, tenant_id)
        REFERENCES tenants (app_id, tenant_id) ON DELETE CASCADE;

    CREATE INDEX totp_used_codes_expiry_time_ms_index ON totp_used_codes (app_id, tenant_id, expiry_time_ms);

    -- ActiveUsers

    CALL st_add_column_if_not_exists('user_last_active', 'app_id', 'VARCHAR(64)', 'NOT NULL DEFAULT \'public\'', @status_message);

    ALTER TABLE user_last_active
      ADD PRIMARY KEY (app_id, user_id);

    ALTER TABLE user_last_active
      ADD FOREIGN KEY (app_id)
        REFERENCES apps (app_id) ON DELETE CASCADE;

    -- Drop procedures

    DROP PROCEDURE st_drop_all_fkeys;

    DROP PROCEDURE st_drop_all_keys;

    DROP PROCEDURE st_drop_all_pkeys;

    DROP PROCEDURE st_drop_all_indexes;

    DROP PROCEDURE st_add_column_if_not_exists;
    ```

    </details>

4. Start the new instance(s) of the core (version 6.0.0)

## [5.0.0] - 2023-04-05

### Changes

- Updated the `java-jwt` dependency version
- Increases free Dashboard user count to 3

### Fixes

- Fixed creating JWTs using MongoDB if a key already exists

### Breaking changes

- Using an internal `SemVer` class to handle version numbers. This will make handling CDI version ranges easier.
- Support for CDI version `2.21`
    - Removed POST `/recipe/handshake`
    - Added `useDynamicSigningKey` into `createNewSession` (POST `/recipe/session`), replacing
      `access_token_signing_key_dynamic` used in CDI<=2.18
    - Added `useStaticSigningKey` into `createSignedJWT` (POST `/recipe/jwt`)
    - Added `checkDatabase` into `verifySession` (POST `/recipe/session/verify`), replacing
      `access_token_blacklisting` used in CDI<=2.18
    - Removed `idRefreshToken`, `jwtSigningPublicKey`, `jwtSigningPublicKeyExpiryTime` and `jwtSigningPublicKeyList`
      from responses
    - Deprecated GET `/recipe/jwt/jwks`
    - Added GET `/.well-known/jwks.json`: a standard jwks
- Added new access token version
    - Uses standard prop names (i.e.: `sub` instead of `userId`)
    - Contains the id of the signing key in the header (as `kid`)
    - Stores the user payload merged into the root level, instead of the `userData` prop
- Session handling function now throw if the user payload contains protected props (`sub`, `iat`, `exp`,
  `sessionHandle`, `refreshTokenHash1`, `parentRefreshTokenHash1`, `antiCsrfToken`)
    - A related exception type was added as `AccessTokenPayloadError`
- Refactored the handling of signing keys
- `createNewSession` now takes a `useStaticKey` parameter instead of depending on the
  `access_token_signing_key_dynamic` config value
- `createJWTToken` now supports signing by a dynamic key
- `getSession` now takes a `checkDatabase` parameter instead of using the `access_token_blacklisting` config value
- Updated plugin interface version to 2.21

### Configuration Changes

- `access_token_signing_key_dynamic` is now deprecated, only used for requests with CDI<=2.18
- `access_token_blacklisting` is now deprecated, only used for requests with CDI<=2.18
- Renamed `access_token_signing_key_update_interval` to `access_token_dynamic_signing_key_update_interval`

### Database Changes

- Added new `useStaticKey` field into session info
- Manual migration is also required if `access_token_signing_key_dynamic` was set to false

#### Migration steps for SQL

- If using `access_token_signing_key_dynamic` false:
    ```sql
    ALTER TABLE session_info ADD COLUMN use_static_key BOOLEAN NOT NULL DEFAULT(true);
    ALTER TABLE session_info ALTER COLUMN use_static_key DROP DEFAULT;
    ```
    ```sql
    INSERT INTO jwt_signing_keys(key_id, key_string, algorithm, created_at)
      select CONCAT('s-', created_at_time) as key_id, value as key_string, 'RS256' as algorithm, created_at_time as created_at
      from session_access_token_signing_keys;
    ```
- If using `access_token_signing_key_dynamic` true or not set:
    - ```sql
  ALTER TABLE session_info ADD COLUMN use_static_key BOOLEAN NOT NULL DEFAULT(false);
  ALTER TABLE session_info ALTER COLUMN use_static_key DROP DEFAULT;
    ```

#### Migration steps for MongoDB

- If using `access_token_signing_key_dynamic` false:
    ```
    db.session_info.update({},
      {
        "$set": {
          "use_static_key": true
        }
      });
    ```
    ```
    db.key_value.aggregate([
      {
        "$match": {
          _id: "access_token_signing_key_list"
        }
      },
      {
        $unwind: "$keys"
      },
      {
        $addFields: {
          _id: {
            "$concat": [
              "s-",
              {
                $convert: {
                  input: "$keys.created_at_time",
                  to: "string"
                }
              }
            ]
          },
          "key_string": "$keys.value",
          "algorithm": "RS256",
          "created_at": "$keys.created_at_time",
        }
      },
      {
        "$project": {
          "keys": 0,

        }
      },
      {
        "$merge": {
          "into": "jwt_signing_keys",

        }
      }
  ]);
    ```

- If using `access_token_signing_key_dynamic` true or not set:
    ```
    db.session_info.update({},
      {
        "$set": {
          "use_static_key": false
        }
      });
    ```

## [4.6.0] - 2023-03-30

- Add Optional Search Tags to Pagination API to enable dashboard search

### New APIs:

- `GET /user/search/tags` retrieves the available search tags

## [4.5.0] - 2023-03-27

- Add TOTP recipe

### Database changes:

- Add new tables for TOTP recipe:
    - `totp_users` that stores the users that have enabled TOTP
    - `totp_user_devices` that stores devices (each device has its own secret) for each user
    - `totp_used_codes` that stores used codes for each user. This is to implement rate limiting and prevent replay
      attacks.
    - `user_last_active` that stores the last active time for each user.

### New APIs:

- `GET /users/count/active` to fetch the number of active users after the given timestamp.
- `POST /recipe/totp/device` to create a new device as well as the user if it doesn't exist.
- `POST /recipe/totp/device/verify` to verify a device. This is to ensure that the user has access to the device.
- `POST /recipe/totp/verify` to verify a code and continue the login flow.
- `PUT /recipe/totp/device` to update the name of a device. Name is just a string that the user can set to identify the
  device.
- `GET /recipe/totp/device/list` to get all devices for a user.
- `POST /recipe/totp/device/remove` to remove a device. If the user has no more devices, the user is also removed.

## [4.4.2] - 2023-03-16

- Adds null check in email normalisation to fix: https://github.com/supertokens/supertokens-node/issues/514

## [4.4.1] - 2023-03-09

- Normalises email in all APIs in which email was not being
  normalised: https://github.com/supertokens/supertokens-core/issues/577

## [4.4.0] - 2023-02-21

### Added

- Dashboard Recipe
- Support with CDI version `2.18`

### Database Changes

- Adds `dashboard_users` table
- Adds `dashboard_user_sessions` table

## [4.3.0] - 2023-01-05

- Adds feature flag, ee folder and APIs to add / remove license keys for enterprise features.

## [4.2.1] - 2022-11-24

- Updates the type of `access_token_validity` in the CoreConfig from `int` to `long`

## [4.2.0] - 2022-11-07

- Update dependencies for security updates: https://github.com/supertokens/supertokens-core/issues/525

## [4.1.1] - 2022-10-13

- Updates core routes to now allow for trailing slashes

## [4.1.0] - 2022-09-22

- Adds request IP allow & deny list: https://github.com/supertokens/supertokens-core/issues/511

## [4.0.1] - 2022-09-19

- Fixes bug related to implementationDependencies.json

## [4.0.0] - 2022-09-19

### Added

- EmailPassword User migration API which allows you to import users with their email and password hashes.
- Support to import users with password hashes from Firebase
- Support with CDI version `2.16`
- Hello API on `/` route.

### Database Changes

- Updates the `password_hash` column in the `emailpassword_users` table from `VARCHAR(128)` to `VARCHAR(256)` to support
  more password hash lengths.
- Updates the `third_party_user_id` column in the `thirdparty_users` table from `VARCHAR(128)` to `VARCHAR(256)` to
  resolve https://github.com/supertokens/supertokens-core/issues/306

- For legacy users who are self hosting the SuperTokens core run the following command to update your database with the
  changes:
    - With MySql:
      `ALTER TABLE thirdparty_users MODIFY third_party_user_id VARCHAR(256); ALTER TABLE emailpassword_users MODIFY password_hash VARCHAR(256);`
    - With PostgreSQL:
      `ALTER TABLE thirdparty_users ALTER COLUMN third_party_user_id TYPE VARCHAR(256); ALTER TABLE emailpassword_users ALTER COLUMN password_hash TYPE VARCHAR(256);`

## [3.16.2] - 2022-09-02

### Bug fixes

- Updated java-jwt to handle `null` claims in JWTs

## [3.16.1] - 2022-09-02

### Bug fixes

- Fixed handling of `null` in access token payloads: https://github.com/supertokens/supertokens-core/issues/499

## [3.16.0] - 2022-08-18

- Changes logging level of API start / finished & Cronjob start / finished to be `INFO` level instead of `DEBUG` level.
- Added new config `log_level` to set logging level. Possible values are `DEBUG` | `INFO` | `WARN` | `ERROR` |
  `NONE`. As an example, setting the log level to `WARN` would make the core print out `WARN` and `ERROR` level logs.

## [3.15.1] - 2022-08-10

- Updates UserIdMapping recipe to resolve UserId Mappings for Auth recipes in the core itself

## [3.15.0] - 2022-07-25

- Adds UserIdMapping recipe
- Support for collecting and displaying failing tests

### Database changes

- Adds `userid_mapping` table

## [3.14.0] - 2022-06-07

- Fixes `/recipe/session/user GET` to return only session handles that have not expired.
- Support for new plugin interface version (v2.15)
- Checks for if the session has expired in `updateSession` before calling the update function.

## [3.13.0] - 2022-05-05

- Adds UserRoles recipe
- Fixes base_path config option not being observed when running `supertokens list`
- Adds base_path normalization logic

### Database changes

- Adds `roles`, `role_permissions` and `user_roles` table

## [3.12.1] - 2022-04-02

### Changes

- Changed default `--with_argon2_hashing_pool_size` in `hashingCalibrate` CLI command to 1.

## [3.12.0] - 2022-04-01

- Adds github action for running tests against in memory db.
- Adds github action for checking if "Run tests" action was completed (to run in PRs)
- Fixes how config values are changed during tests.
- Adds 60 mins timeout to github action jobs
- Moves deleting user metadata to happen before deleting the actual user.
- Adds support for argon2 hashing.
- Adds colours to CLI output (in case of errors).

### New config:

- `password_hashing_alg`
- `argon2_iterations`
- `argon2_memory_kb`
- `argon2_parallelism`
- `argon2_hashing_pool_size`
- `bcrypt_log_rounds`

### New CLI command:

- `supertokens hashingCalibrate`: Used to calibrate argon2 and bcrypt passing hashing params.

## [3.11.0] - 2022-03-19

### Changes

- Fixes memory leak during testing.
- Updated plugin interface version
- Adds usermetadata recipe
- Update CONTRIBUTING.md with instructions for gitpod setup

### Database changes

- Added `user_metadata` table

## [3.10.0] - 2022-02-23

- Updated plugin interface version
- Fixed ResultSet instances to avoid Memory Leaks

## [3.9.1] - 2022-02-16

- Fixed https://github.com/supertokens/supertokens-core/issues/373: Catching `StorageTransactionLogicException` in
  transaction helper function for retries

## [3.9.0] - 2022-01-31

### Changes

- Supporting CDI v2.12
- Adding the `userId` to the reponse of `recipe/user/password/reset`
- Adds support for providing base path for all APIs: https://github.com/supertokens/supertokens-node/issues/252
- Add workflow to verify if pr title follows conventional commits

### New config param:

- `base_path` - default is `""` (No base path)

## [3.8.0] - 2022-01-14

### Added

- Added Passwordless recipe ( with unit test coverage )

### Database changes

- Adds new tables for passwordless:
    - `passwordless_users` that stores the users of the passwordless recipe
    - `passwordless_devices` that stores devices/information about passwordless login attempts
    - `passwordless_codes` that stores the codes each device can consume to finish the login process

### Changes

- New recipeId in `/users` response with a corresponding new user type

## [3.7.0] - 2021-12-16

### Added

- Delete user endpoint

## [3.6.1] - 2021-11-15

### Fixes

- Issue with JWT expiry always being lower than expected
- Modulus and exponent for JsonWebKeys are now sent as unsigned when fetching public keys from the /jwt/jwks.json
  endpoint. Both values are url encoded without any padding.

### Changes

- JWT creation logic to add a `iss` claim only if none is provided

## [3.6.0] - 2021-08-26

### Added

- New config values `password_reset_token_lifetime`
  and `email_verification_token_lifetime`: https://github.com/supertokens/supertokens-core/issues/297
- Added support for multiple access token signing keys: https://github.com/supertokens/supertokens-core/issues/305
- Updated CDI version
- Added a table to store access token signing keys into SQL schema, called `session_access_token_signing_keys`
- New JWT recipe to create JWT tokens using SuperTokens
- New table `jwt_signing_keys` added to store keys used by the JWT recipe

## [3.5.3] - 2021-09-20

### Changes

- Explicitly adds UTF-8 compatible conversion when encoding / decoding base64 strings.

## [3.5.2] - 2021-09-01

### Fixes

- Issue with verifying refresh token throwing an unauthorised exception due to a db connection error.
- Sends far ahead jwt signing key expiry time in case updating them is
  disabled: https://github.com/supertokens/supertokens-core/issues/304

### Changes

- Changes JWT signing key update interval to not be limited to 720 hours

## [3.5.1] - 2021-08-25

### Added

- Logs non "OK" status code from APIs for debugging purposes.

### Fixed:

- Always throws unauthorised response if refresh token is not valid - previously it was throwing a 500 error in case it
  was not properly base 64 encoded.

## [3.5.0] - 2021-06-20

### Changed

- Make emailverificaiton tables take a generic userId: https://github.com/supertokens/supertokens-core/issues/258
- Adds new count and pagination APIs: https://github.com/supertokens/supertokens-core/issues/259
- Adds new API to get session data, and deprecates older one to get session and JWT payload separately:
  https://github.com/supertokens/supertokens-core/issues/255
- Removed `isVerified` boolean from thirdparty sign in up API as per CDI spec 2.8, and hence does not do email
  verification in this API either. Also related to https://github.com/supertokens/supertokens-core/issues/295

### Added

- Add `GET /recipe/users/by-email?email=john@example.com` endpoint for ThirdParty recipe to fetch all users with given
  email
- Add new emailverification APIs for remove tokens and unverify email.
- Add `PUT /recipe/user` for emailpassword recipe to change user's password or email.

## [3.4.2] - 2021-06-27

### Fixes

- `NullPointerException` that is thrown in `AccessTokenSigningKey.java` class when the `keyInfo` object is accessed in
  parallel after the signing key has expired: https://github.com/supertokens/supertokens-core/issues/282

## [3.4.1] - 2021-06-18

### Added

- `test_mode` to the options for running the core so that it can be run in test mode whilst being tested by the backend
  SDK.
- Adds `jwtSigningPublicKey` and `jwtSigningPublicKeyExpiryTime` to API response when returning `TRY_REFRESH_TOKEN
  ` from session verify.

## [3.4.0] - 2021-04-22

### Changed

- Uses Open JDK 15.0.1

## [3.3.0] - 2021-02-16

### Changed

- Extracted email verification into its own recipe
- ThirdParty recipe API

## [3.2.0] - 2021-01-26

### Changed

- Normalises email by making it all lower case
- Changes in handshake API
- Changes in config
- Changes in session create, verify and refresh APis

## [3.1.0] - 2021-01-14

### Changed

- Used rowmapper for in memory db
- Adds email verification APIs
- Adds user pagination APIs
- Adds timeJoined to whenever a user object is returned from an API

## [3.0.1] - 2020-10-27

### Changed

- Makes Hello API do a db query as well for better status checking

## [3.0.0] - 2020-10-25

### Changed

- Changes as per CDI 2.4: https://github.com/supertokens/core-driver-interface/issues/1
- In memory db uses the SQL interface
- Emailpassword recipe functions and APIs
- Deprecates the need for a separate SQLite repo (since the in mem one already exists within the core)

## [2.5.2] - 2020-10-25

### Fixed

- Issue #84 - Correct access token signing key expiry not being sent by APIs

## [2.5.1] - 2020-10-08

### Changed

- Fixed issue of docker image hanging when run in foreground

## [2.5.0] - 2020-10-08

### Added

- Updates the access token if blacklisting is switched on and the JWT payload has been changed somehow
- API key support
- JWT Api Key Rotation

### Removed

- Compatibility with the inefficient method for handling refresh tokens.

## [2.4.0] - 2020-09-09

### Added

- CSRF check in refresh API
- set csrf config to `false` by default
- compatibility with CDI 2.3

### Fixed

- When regenerating session, uses old access tokens' parentRefreshTokenHash1 instead of null

### Changed

- Optimises refresh token to not store old tokens in the database
- removes the need for a license key
- removes API Pings

## [2.3.0] - 2020-08-11

### Changed

- Makes default session expiry status code 401
- Makes default refresh API path "/session/refresh"
- Compatibility with CDI 2.2. Makes `cookie_domain` default value to not set, so that it will work with any API
- Makes sameSite = lax by default
- If licenseKey is missing, then dependency jars are downloaded in DEV mode

## [2.2.3] - 2020-08-10

### Changes

- Makes license Apache 2.0

## [2.2.2] - 2020-07-02

### Fixed

- Changes how versioning works to make it per API call.
- Supports CDI 2.1

## [2.2.1] - 2020-05-14

### Fixed

- Forcing of no in memory database flag to start command on Linux fixed

## [2.2.0] - 2020-05-20

### Added

- Uses in memory database in dev mode if database is not configured
- Removes the need to specify dev / production when running the start command

## [2.1.0] - 2020-04-30

### Added

- Compatibility with CDI 2.0
- API versions
- SameSite cookie option
- Updating of JWT payload
- Session expired status code configuration
- Partial lmrt support

## [2.0.0] - 2020-04-07

### Added

- Compatibility with NoSQL databases like MongoDB
- Setting sameSite cookie option. However, this is not usable in this release.

## [1.1.1] - 2020-03-23

### Changed

- Adds #!/bin/bash in scripts

## [1.1.0] - 2020-03-23

### Changed

- Allow for an unlimited number of SuperTokens instances in production mode
- License changes to reflect the above
