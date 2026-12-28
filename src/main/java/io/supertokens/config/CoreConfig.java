/*
 *    Copyright (c) 2020, VRAI Labs and/or its affiliates. All rights reserved.
 *
 *    This software is licensed under the Apache License, Version 2.0 (the
 *    "License") as published by the Apache Software Foundation.
 *
 *    You may not use this file except in compliance with the License. You may
 *    obtain a copy of the License at http://www.apache.org/licenses/LICENSE-2.0
 *
 *    Unless required by applicable law or agreed to in writing, software
 *    distributed under the License is distributed on an "AS IS" BASIS, WITHOUT
 *    WARRANTIES OR CONDITIONS OF ANY KIND, either express or implied. See the
 *    License for the specific language governing permissions and limitations
 *    under the License.
 */

package io.supertokens.config;

import com.fasterxml.jackson.annotation.JsonAlias;
import com.fasterxml.jackson.annotation.JsonIgnoreProperties;
import com.fasterxml.jackson.annotation.JsonProperty;
import com.google.gson.Gson;
import com.google.gson.GsonBuilder;
import com.google.gson.JsonElement;
import com.google.gson.JsonObject;
import io.supertokens.Main;
import io.supertokens.cliOptions.CLIOptions;
import io.supertokens.config.annotations.*;
import io.supertokens.pluginInterface.ConfigFieldInfo;
import io.supertokens.pluginInterface.LOG_LEVEL;
import io.supertokens.pluginInterface.exceptions.InvalidConfigException;
import io.supertokens.pluginInterface.multitenancy.TenantIdentifier;
import io.supertokens.pluginInterface.multitenancy.exceptions.TenantOrAppNotFoundException;
import io.supertokens.utils.SemVer;
import io.supertokens.webserver.Utils;
import io.supertokens.webserver.WebserverAPI;
import jakarta.servlet.ServletException;
import org.apache.catalina.filters.RemoteAddrFilter;
import org.jetbrains.annotations.TestOnly;

import java.io.File;
import java.io.IOException;
import java.lang.reflect.Field;
import java.net.MalformedURLException;
import java.net.URL;
import java.util.*;
import java.util.regex.PatternSyntaxException;

@JsonIgnoreProperties(ignoreUnknown = true)
public class CoreConfig {

    // Annotations and their meaning
    // @ConfigDescription: This is a description of the config field. Note that this description should match with the
    // description in the config.yaml and devConfig.yaml file.
    // @EnumProperty: The property has fixed set of values (like an enum)
    // @ConfigYamlOnly: The property is configurable only from the config.yaml file.
    // @NotConflictingInApp: The property cannot have different values for tenants within an app
    // @NotConflictingInConnectionUriDomain: The property cannot have different values for any app/tenant within a
    // connection URI domain
    // @IgnoreForAnnotationCheck: Set this if the property is neither @ConfigYamlOnly nor @NotConflictingInApp nor
    // @NotConflictingInConnectionUriDomain, or should
    // simply be ignored by the test (if the property is just an internal member and not an exposed config) that checks
    // for annotations on all properties.
    // @HideFromDashboard: The property should not be shown in the dashboard

    @IgnoreForAnnotationCheck
    public static final String[] PROTECTED_CONFIGS = new String[]{
            "ip_allow_regex",
            "ip_deny_regex",
            "oauth_provider_public_service_url",
            "oauth_provider_admin_service_url",
            "oauth_provider_consent_login_base_url",
            "oauth_provider_url_configured_in_oauth_provider",
            "saml_legacy_acs_url",
            "activity_log_retention_days",
            "activity_log_throttle_enabled",
            "max_concurrent_requests_per_cud"
    };

    @IgnoreForAnnotationCheck
    @JsonProperty
    @ConfigDescription("The version of the core config.")
    private int core_config_version = -1;

    @EnvName("ACCESS_TOKEN_VALIDITY")
    @NotConflictingInApp
    @JsonProperty
    @ConfigDescription("Time in seconds for how long an access token is valid for. [Default: 3600 (1 hour)]")
    private long access_token_validity = 3600; // in seconds

    @EnvName("ACCESS_TOKEN_BLACKLISTING")
    @NotConflictingInApp
    @JsonProperty
    @ConfigDescription(
            "Deprecated, please see changelog. Only used in CDI<=2.18 If true, allows for immediate revocation of any" +
                    " access token. Keep in mind that setting this to true will result in a db query for each API " +
                    "call that requires authentication. (Default: false)")
    private boolean access_token_blacklisting = false;

    @EnvName("REFRESH_TOKEN_VALIDITY")
    @NotConflictingInApp
    @JsonProperty
    @ConfigDescription("Time in mins for how long a refresh token is valid for. [Default: 60 * 2400 (100 days)]")
    private double refresh_token_validity = 60 * 2400; // in mins

    @EnvName("REFRESH_TOKEN_ROTATION_GRACE_PERIOD")
    @NotConflictingInApp
    @JsonProperty
    @ConfigDescription(
            "Time in seconds for how long the previously active refresh token remains accepted after a rotation. "
                    + "[Default: 30]")
    private int refresh_token_rotation_grace_period = 30; // in seconds

    @EnvName("ACCESS_TOKEN_VALIDITY_JITTER")
    @NotConflictingInApp
    @JsonProperty
    @ConfigDescription(
            "Fraction between 0 and 0.25 by which access token validity is randomly shortened at issuance. Applied "
                    + "subtractively so the token expiry is never lengthened. Set to 0 to disable. [Default: 0.05]")
    private double access_token_validity_jitter = 0.05;

    @EnvName("RECENT_TOKEN_REUSE_BEHAVIOUR")
    @ConfigYamlOnly
    @JsonProperty
    @ConfigDescription(
            "How the reuse of a recently rotated-out refresh token is reported. Values are \"TOKEN_THEFT\" | "
                    + "\"UNAUTHORISED\". The session is revoked regardless of this setting. (Default: TOKEN_THEFT)")
    @EnumProperty({"TOKEN_THEFT", "UNAUTHORISED"})
    private String recent_token_reuse_behaviour = "TOKEN_THEFT";

    @EnvName("SCHEMA_CHECK_STRICT_MODE")
    @ConfigYamlOnly
    @JsonProperty
    @ConfigDescription(
            "If true, the core refuses to start when the base database is missing tables or columns this version "
                    + "needs (a skipped manual migration), and tenant databases with a mismatched schema are not "
                    + "served. If false, mismatches are only logged and just the queries touching the missing "
                    + "schema fail. (Default: true)")
    private boolean schema_check_strict_mode = true;

    @EnvName("CACHE_INVALIDATION_NOTIFICATIONS_ENABLED")
    @ConfigYamlOnly
    @JsonProperty
    @ConfigDescription(
            "If true, core instances that share a database tell each other right away when an app's or tenant's "
                    + "configuration or the license changes, so the others reload it instead of waiting for their "
                    + "periodic refresh. Uses one extra database connection per database. Any role that can connect "
                    + "to the database can send these messages: a message cannot change data, it only makes the "
                    + "core reload (at most about once a second). Set to false if the database is shared with "
                    + "roles you do not trust. (Default: true)")
    private boolean cache_invalidation_notifications_enabled = true;

    @EnvName("STORAGE_INIT_TIMEOUT_SECONDS")
    @ConfigYamlOnly
    @JsonProperty
    @ConfigDescription(
            "How long (seconds) the core waits at startup for a tenant storage to initialise, counted from when its "
                    + "own initialisation starts. A storage that takes longer is logged as an error and startup "
                    + "continues without it, while it keeps initialising in the background. The base storage is "
                    + "always waited for. Must be >= 1. (Default: 120)")
    private int storage_init_timeout_seconds = 120;

    @EnvName("STORAGE_INIT_PARALLELISM")
    @ConfigYamlOnly
    @JsonProperty
    @ConfigDescription(
            "How many tenant storages (connection pools) the core initialises at the same time at startup. A higher "
                    + "value starts many tenant databases faster, a lower one sends fewer connections at once to a "
                    + "database many tenants share. Each storage still initialising after "
                    + "storage_init_timeout_seconds lets one more storage start, so while such storages are still "
                    + "running, more than this many can be initialising. Must be >= 1. (Default: 16)")
    private int storage_init_parallelism = 16;

    @EnvName("CRON_STORAGE_PARALLELISM")
    @ConfigYamlOnly
    @JsonProperty
    @ConfigDescription(
            "How many tenant storages one cron job works on at the same time. Each one opens database connections, "
                    + "so a lower value sends fewer connections at once to a database many tenants share, and a pass "
                    + "over many storages takes longer. The limit is per job, not a total across jobs: each of the 11 "
                    + "cron jobs that run per storage has its own pool, so when they all run at once up to 11 times "
                    + "this many storages are worked on at the same time (44 at the default). Size it against your "
                    + "database's connection limit. Must be >= 1. (Default: 4)")
    private int cron_storage_parallelism = 4;

    @EnvName("READ_ONLY_MODE")
    @ConfigYamlOnly
    @JsonProperty
    @ConfigDescription(
            "If true, this core runs in read-only mode and never writes to its database, so it can be pointed at a "
                    + "read replica. It serves only session refresh, without rotating the refresh token, and the JWKS "
                    + "endpoint, plus /apiversion, /hello, /livez, /readyz and /global-request-stats; every other API "
                    + "answers 503. The database schema must already exist. Use it for a separate instance that keeps "
                    + "sessions going while the primary database cannot take writes. Before routing refresh traffic, "
                    + "allow eleven minutes for a new dedicated signing key to propagate and check that all "
                    + "verifiers have it. (Default: false)")
    private boolean read_only_mode = false;

    @EnvName("READ_ONLY_MODE_ACCESS_TOKEN_VALIDITY_SECONDS")
    @ConfigYamlOnly
    @JsonProperty
    @ConfigDescription(
            "Upper limit (seconds) for how long an access token minted in read-only mode is valid for. A session's own "
                    + "access_token_validity still applies when it is shorter. Must be >= 1. (Default: 1800)")
    private int read_only_mode_access_token_validity_seconds = 1800;

    @EnvName("READ_ONLY_MODE_RETURNS_REFRESH_TOKEN")
    @ConfigYamlOnly
    @JsonProperty
    @ConfigDescription(
            "If false, a refresh answered in read-only mode leaves refreshToken and antiCsrfToken out of its "
                    + "response, unless the anti-CSRF token is a fresh one for a refresh token that carries none. "
                    + "A read-only core does not rotate the refresh token, so returning the one it was given can "
                    + "undo a rotation a read-write core made in the meantime; a backend whose SDK leaves the "
                    + "client's refresh token and anti-CSRF token alone when a refresh response has none should set "
                    + "this to false. The first-party SDKs need the field, because they write the response's "
                    + "refresh token back to the client without checking that it is there (the Go SDK clears the "
                    + "cookie, Node and Python fail), so the default keeps it. (Default: true)")
    private boolean read_only_mode_returns_refresh_token = true;

    @EnvName("PASSWORD_RESET_TOKEN_LIFETIME")
    @IgnoreForAnnotationCheck
    @JsonProperty
    @ConfigDescription(
            "Time in milliseconds for how long a password reset token / link is valid for. [Default: 3600000 (1 hour)]")
    private long password_reset_token_lifetime = 3600000; // in MS

    @EnvName("EMAIL_VERIFICATION_TOKEN_LIFETIME")
    @IgnoreForAnnotationCheck
    @JsonProperty
    @ConfigDescription(
            "Time in milliseconds for how long an email verification token / link is valid for. [Default: 24 * 3600 *" +
                    " 1000 (1 day)]")
    private long email_verification_token_lifetime = 24 * 3600 * 1000; // in MS

    @EnvName("PASSWORDLESS_MAX_CODE_INPUT_ATTEMPTS")
    @IgnoreForAnnotationCheck
    @JsonProperty
    @ConfigDescription(
            "The maximum number of code input attempts per login before the user needs to restart. (Default: 5)")
    private int passwordless_max_code_input_attempts = 5;

    @EnvName("PASSWORDLESS_CODE_LIFETIME")
    @IgnoreForAnnotationCheck
    @JsonProperty
    @ConfigDescription(
            "Time in milliseconds for how long a passwordless code is valid for. [Default: 900000 (15 mins)]")
    private long passwordless_code_lifetime = 900000; // in MS

    @EnvName("TOTP_MAX_ATTEMPTS")
    @IgnoreForAnnotationCheck
    @JsonProperty
    @ConfigDescription("The maximum number of invalid TOTP attempts that will trigger rate limiting. (Default: 5)")
    private int totp_max_attempts = 5;

    @EnvName("TOTP_RATE_LIMIT_COOLDOWN_SEC")
    @IgnoreForAnnotationCheck
    @JsonProperty
    @ConfigDescription(
            "The time in seconds for which the user will be rate limited once totp_max_attempts is crossed. [Default:" +
                    " 900 (15 mins)]")
    private int totp_rate_limit_cooldown_sec = 900; // in seconds (Default 15 mins)

    @IgnoreForAnnotationCheck
    private final String logDefault = "asdkfahbdfk3kjHS";

    @EnvName("INFO_LOG_PATH")
    @ConfigYamlOnly
    @JsonProperty
    @ConfigDescription(
            "Give the path to a file (on your local system) in which the SuperTokens service can write INFO logs to. " +
                    "Set it to \"null\" if you want it to log to standard output instead. (Default: installation " +
                    "directory/logs/info.log)")
    private String info_log_path = logDefault;

    @EnvName("ERROR_LOG_PATH")
    @ConfigYamlOnly
    @JsonProperty
    @ConfigDescription(
            "Give the path to a file (on your local system) in which the SuperTokens service can write ERROR logs to." +
                    " Set it to \"null\" if you want it to log to standard error instead. (Default: installation " +
                    "directory/logs/error.log)")
    private String error_log_path = logDefault;

    @EnvName("ACCESS_TOKEN_SIGNING_KEY_DYNAMIC")
    @NotConflictingInApp
    @JsonProperty
    @ConfigDescription(
            "Deprecated, please see changelog. If this is set to true, the access tokens created using CDI<=2.18 will" +
                    " be signed using a static signing key. (Default: true)")
    private boolean access_token_signing_key_dynamic = true;

    @EnvName("ACCESS_TOKEN_DYNAMIC_SIGNING_KEY_UPDATE_INTERVAL")
    @NotConflictingInApp
    @JsonProperty("access_token_dynamic_signing_key_update_interval")
    @JsonAlias({"access_token_dynamic_signing_key_update_interval", "access_token_signing_key_update_interval"})
    @ConfigDescription("Time in hours for how frequently the dynamic signing key will change. [Default: 168 (1 week)]")
    private double access_token_dynamic_signing_key_update_interval = 168; // in hours

    @EnvName("SUPERTOKENS_PORT")
    @ConfigYamlOnly
    @JsonProperty
    @ConfigDescription("The port at which SuperTokens service runs. (Default: 3567)")
    private int port = 3567;

    @EnvName("SUPERTOKENS_HOST")
    @ConfigYamlOnly
    @JsonProperty
    @ConfigDescription(
            "The host on which SuperTokens service runs. Values here can be localhost, example.com, 0.0.0.0 or any IP" +
                    " address associated with your machine. (Default: localhost)")
    private String host = "localhost";

    @EnvName("MAX_SERVER_POOL_SIZE")
    @ConfigYamlOnly
    @JsonProperty
    @ConfigDescription("Sets the max thread pool size for incoming http server requests. (Default: 10)")
    private int max_server_pool_size = 10;

    @EnvName("MAX_CONCURRENT_REQUESTS_PER_CUD")
    @NotConflictingInConnectionUriDomain
    @JsonProperty
    @ConfigDescription(
            "Maximum number of requests from one connection URI domain that may be in flight at the "
                    + "same time. Only requests that pass the API-key check for an app that exists under the "
                    + "domain count toward it; requests to routes without an API-key check (e.g. /hello, "
                    + "/livez, /.well-known/jwks.json) and requests naming an app that does not exist only add "
                    + "to the pool's saturation and are never capped. Requests on the admin port (admin_port) "
                    + "bypass both the cap and the saturation count. This is a fair-share rule, enforced only "
                    + "while the request pool is saturated (see concurrency_cap_reserved_pool_percent): a "
                    + "connection URI domain over its cap then gets HTTP 429 immediately instead of a thread; "
                    + "below that, no request is ever rejected. Must be the same for all apps/tenants under a "
                    + "connection URI domain and cannot exceed max_server_pool_size. 0 disables the cap. "
                    + "(Default: 0)")
    private int max_concurrent_requests_per_cud = 0;

    @EnvName("CONCURRENCY_CAP_RESERVED_POOL_PERCENT")
    @ConfigYamlOnly
    @JsonProperty
    @ConfigDescription(
            "Share of max_server_pool_size (percent) kept free for connection URI domains under their "
                    + "max_concurrent_requests_per_cud. The per-tenant cap is only enforced once the pool has fewer "
                    + "free threads than this; below that, tenants may exceed their cap. 100 keeps no headroom, so the "
                    + "cap is always enforced (a hard cap). Must be between 1 and 100. (Default: 25)")
    private int concurrency_cap_reserved_pool_percent = 25;

    @EnvName("USERS_COUNT_MAX_AGE_MS")
    @ConfigYamlOnly
    @JsonProperty
    @ConfigDescription(
            "How old, in milliseconds, a full user count may be before it is counted again. Telemetry's user " +
                    "count, the license-usage stats and the unfiltered tenant count of /users/count on CDI 5.7 (or " +
                    "5.6 with allowApproximate) are the last full count plus the sign-ups, deletions and links " +
                    "logged since; the full count is shared by every core through the database and redone once it " +
                    "is older than this, so a lower value means fresher counts but more full counts on the " +
                    "database. While a burst (e.g. a bulk import) is being rolled into the count, /users/count gets the " +
                    "count as of before it, with an older asOf. Other /users/count calls are exact counts and are " +
                    "not affected. Only read from the " +
                    "base config. (Default: 600000)")
    private long users_count_max_age_ms = 600000;

    @EnvName("SUPERTOKENS_ADMIN_PORT")
    @ConfigYamlOnly
    @JsonProperty
    @ConfigDescription(
            "The port for a second webserver connector that serves liveness and control-plane routes from a thread " +
                    "pool separate from the data-plane pool. When set to null, the admin connector is disabled and " +
                    "all routes are served on the main port exactly as before. The admin port is NOT a separate " +
                    "trust boundary: it applies the same 'api_keys' and IP-allow rules as the main port, binds the " +
                    "same 'host', and has no credential of its own. It carries sensitive routes (e.g. '/ee/license', " +
                    "which sets the license key, and '/global-request-stats'), so it is meant for the orchestrator / " +
                    "control plane and should not be exposed beyond the network boundary your liveness check and " +
                    "control plane already live in. (Default: null)")
    private Integer admin_port = null;

    @EnvName("ADMIN_MAX_SERVER_POOL_SIZE")
    @ConfigYamlOnly
    @JsonProperty
    @ConfigDescription(
            "Sets the max thread pool size for requests to the admin connector. Only used when admin_port is set. " +
                    "(Default: 5)")
    private int admin_max_server_pool_size = 5;

    @EnvName("ADMIN_ONLY_PATHS")
    @ConfigYamlOnly
    @JsonProperty
    @ConfigDescription(
            "Comma-separated list of API paths to serve only on the admin port, overriding their compiled-in route " +
                    "scope (e.g. '/ee/license'). Each entry must match a known API path, and admin_port must be set. " +
                    "(Default: null)")
    private String admin_only_paths = null;

    @EnvName("ADMIN_PREFERRED_PATHS")
    @ConfigYamlOnly
    @JsonProperty
    @ConfigDescription(
            "Comma-separated list of API paths to serve on both the admin and main ports, overriding their " +
                    "compiled-in route scope. Each entry must match a known API path, and admin_port must be set. " +
                    "(Default: null)")
    private String admin_preferred_paths = null;

    @EnvName("API_KEYS")
    @NotConflictingInApp
    @JsonProperty
    @HideFromDashboard
    @ConfigDescription(
            "The API keys to query an instance using this config file. The format is \"key1,key2,key3\". Keys can " +
                    "only contain '=', '-' and alpha-numeric (including capital) chars. Each key must have a minimum " +
                    "length of 20 chars. (Default: null)")
    private String api_keys = null;

    @EnvName("DISABLE_TELEMETRY")
    @NotConflictingInApp
    @JsonProperty
    @ConfigDescription(
            "Learn more about Telemetry here: https://github.com/supertokens/supertokens-core/wiki/Telemetry. " +
                    "(Default: false)")
    private boolean disable_telemetry = false;

    @EnvName("PASSWORD_HASHING_ALG")
    @NotConflictingInApp
    @JsonProperty
    @ConfigDescription("The password hashing algorithm to use. Values are \"ARGON2\" | \"BCRYPT\". (Default: BCRYPT)")
    @EnumProperty({"ARGON2", "BCRYPT"})
    private String password_hashing_alg = "BCRYPT";

    @EnvName("ARGON2_ITERATIONS")
    @ConfigYamlOnly
    @JsonProperty
    @ConfigDescription("Number of iterations for argon2 password hashing. (Default: 1)")
    private int argon2_iterations = 1;

    @EnvName("ARGON2_MEMORY_KB")
    @ConfigYamlOnly
    @JsonProperty
    @ConfigDescription("Amount of memory in kb for argon2 password hashing. [Default: 87795 (85 mb)]")
    private int argon2_memory_kb = 87795; // 85 mb

    @EnvName("ARGON2_PARALLELISM")
    @ConfigYamlOnly
    @JsonProperty
    @ConfigDescription("Amount of parallelism for argon2 password hashing. (Default: 2)")
    private int argon2_parallelism = 2;

    @EnvName("ARGON2_HASHING_POOL_SIZE")
    @ConfigYamlOnly
    @JsonProperty
    @ConfigDescription(
            "Number of concurrent argon2 hashes that can happen at the same time for sign up or sign in requests. " +
                    "(Default: 1)")
    private int argon2_hashing_pool_size = 1;

    @EnvName("FIREBASE_PASSWORD_HASHING_POOL_SIZE")
    @ConfigYamlOnly
    @JsonProperty
    @ConfigDescription(
            "Number of concurrent firebase scrypt hashes that can happen at the same time for sign in requests. " +
                    "(Default: 1)")
    private int firebase_password_hashing_pool_size = 1;

    @EnvName("BCRYPT_LOG_ROUNDS")
    @ConfigYamlOnly
    @JsonProperty
    @ConfigDescription("Number of rounds to set for bcrypt password hashing. (Default: 11)")
    private int bcrypt_log_rounds = 11;

    // TODO: add https in later version
    // # (OPTIONAL) boolean value (true or false). Set to true if you want to enable
    // https requests to SuperTokens.
    // # If you are not running SuperTokens within a closed network along with your
    // API process, for
    // # example if you are using multiple cloud vendors, then it is recommended to
    // set this to true.
    // # webserver_https_enabled:
    @ConfigYamlOnly
    @JsonProperty
    @IgnoreForAnnotationCheck
    private boolean webserver_https_enabled = false;

    @EnvName("BASE_PATH")
    @ConfigYamlOnly
    @JsonProperty
    @ConfigDescription("Used to prepend a base path to all APIs when querying the core.")
    private String base_path = "";

    @EnvName("LOG_LEVEL")
    @ConfigYamlOnly
    @JsonProperty
    @ConfigDescription(
            "Logging level for the core. Values are \"DEBUG\" | \"INFO\" | \"WARN\" | \"ERROR\" | \"NONE\". (Default:" +
                    " INFO)")
    @EnumProperty({"DEBUG", "INFO", "WARN", "ERROR", "NONE"})
    private String log_level = "INFO";

    @EnvName("FIREBASE_PASSWORD_HASHING_SIGNER_KEY")
    @NotConflictingInApp
    @JsonProperty
    @HideFromDashboard
    @ConfigDescription("The signer key used for firebase scrypt password hashing. (Default: null)")
    private String firebase_password_hashing_signer_key = null;

    @EnvName("IP_ALLOW_REGEX")
    @IgnoreForAnnotationCheck
    @JsonProperty
    @ConfigDescription(
            "Regex for allowing requests from IP addresses that match with the value. For example, use the value of " +
                    "127\\.\\d+\\.\\d+\\.\\d+|::1|0:0:0:0:0:0:0:1 to allow only localhost to query the core")
    private String ip_allow_regex = null;

    @EnvName("IP_DENY_REGEX")
    @IgnoreForAnnotationCheck
    @JsonProperty
    @ConfigDescription(
            "Regex for denying requests from IP addresses that match with the value. Comment this value to deny no IP" +
                    " address.")
    private String ip_deny_regex = null;

    @EnvName("OAUTH_PROVIDER_PUBLIC_SERVICE_URL")
    @NotConflictingInApp
    @JsonProperty
    @HideFromDashboard
    @ConfigDescription(
            "If specified, the core uses this URL to connect to the OAuth provider public service.")
    private String oauth_provider_public_service_url = null;

    @EnvName("OAUTH_PROVIDER_ADMIN_SERVICE_URL")
    @NotConflictingInApp
    @JsonProperty
    @HideFromDashboard
    @ConfigDescription(
            "If specified, the core uses this URL to connect to the OAuth provider admin service.")
    private String oauth_provider_admin_service_url = null;

    @EnvName("OAUTH_PROVIDER_CONSENT_LOGIN_BASE_URL")
    @NotConflictingInApp
    @JsonProperty
    @HideFromDashboard
    @ConfigDescription(
            "If specified, the core uses this URL to replace the default consent and login URLs to {apiDomain}.")
    private String oauth_provider_consent_login_base_url = null;

    @EnvName("OAUTH_PROVIDER_URL_CONFIGURED_IN_OAUTH_PROVIDER")
    @NotConflictingInApp
    @JsonProperty
    @HideFromDashboard
    @ConfigDescription(
            "If specified, the core uses this URL to parse responses from the oauth provider when the oauth provider's internal address differs from the known public provider address.")
    private String oauth_provider_url_configured_in_oauth_provider = null;

    @EnvName("OAUTH_CLIENT_SECRET_ENCRYPTION_KEY")
    @ConfigYamlOnly
    @JsonProperty
    @HideFromDashboard
    @ConfigDescription("The encryption key used for saving OAuth client secret on the database.")
    private String oauth_client_secret_encryption_key = null;

    @EnvName("SUPERTOKENS_SAAS_SECRET")
    @ConfigYamlOnly
    @JsonProperty
    @ConfigDescription(
            "This is used when deploying the core in SuperTokens SaaS infrastructure. If set, limits what database " +
                    "information is shown to / modifiable by the dev when they query the core to get the information " +
                    "about their tenants. It only exposes that information when this key is used instead of the " +
                    "regular api_keys config.")
    private String supertokens_saas_secret = null;

    @EnvName("SUPERTOKENS_MAX_CDI_VERSION")
    @NotConflictingInApp
    @JsonProperty
    @HideFromDashboard
    @ConfigDescription(
            "This is used when the core needs to assume a specific CDI version when CDI version is not specified in " +
                    "the request. When set to null, the core will assume the latest version of the CDI. (Default: " +
                    "null)")
    private String supertokens_max_cdi_version = null;

    @EnvName("SUPERTOKENS_MIN_CDI_VERSION")
    @NotConflictingInApp
    @JsonProperty
    @HideFromDashboard
    @ConfigDescription(
            "The minimum CDI version that the core will accept. Requests using a CDI version lower than this are " +
                    "rejected with a 400. When set to null, all CDI versions supported by the core are accepted. " +
                    "(Default: null)")
    private String supertokens_min_cdi_version = null;

    @EnvName("SUPERTOKENS_SAAS_LOAD_ONLY_CUD")
    @ConfigYamlOnly
    @JsonProperty
    @ConfigDescription(
            "If specified, the supertokens service will only load the specified CUD even if there are more CUDs in " +
                    "the database and block all other CUDs from being used from this instance.")
    private String supertokens_saas_load_only_cud = null;

    @EnvName("SAML_LEGACY_ACS_URL")
    @NotConflictingInApp
    @JsonProperty
    @ConfigDescription("If specified, uses this URL as ACS URL for handling legacy SAML clients")
    @HideFromDashboard
    private String saml_legacy_acs_url = null;

    @EnvName("SAML_SP_ENTITY_ID")
    @JsonProperty
    @IgnoreForAnnotationCheck
    @ConfigDescription("Service provider's entity ID")
    private String saml_sp_entity_id = null;

    @EnvName("SAML_CLAIMS_VALIDITY")
    @JsonProperty
    @IgnoreForAnnotationCheck
    @ConfigDescription("Duration for which SAML claims will be valid before it is consumed")
    private long saml_claims_validity = 300000;

    @EnvName("SAML_RELAY_STATE_VALIDITY")
    @JsonProperty
    @IgnoreForAnnotationCheck
    @ConfigDescription("Duration for which SAML relay state will be valid before it is consumed")
    private long saml_relay_state_validity = 300000;

    @IgnoreForAnnotationCheck
    private Set<LOG_LEVEL> allowedLogLevels = null;

    @IgnoreForAnnotationCheck
    private boolean isNormalizedAndValid = false;

    @EnvName("BULK_MIGRATION_PARALLELISM")
    @NotConflictingInApp
    @JsonProperty
    @ConfigDescription("If specified, the supertokens core will use the specified number of threads to complete the " +
            "migration of users. (Default: number of available processor cores).")
    private int bulk_migration_parallelism =  Runtime.getRuntime().availableProcessors();

    @EnvName("BULK_MIGRATION_BATCH_SIZE")
    @NotConflictingInApp
    @JsonProperty
    @ConfigDescription("If specified, the supertokens core will load the specified number of users for migrating in " +
            "one single batch. (Default: 8000)")
    private int bulk_migration_batch_size = 8000;

    @EnvName("BULK_MIGRATION_SLEEP_BETWEEN_ROUNDS_IN_BATCH_MS")
    @NotConflictingInApp
    @JsonProperty
    @ConfigDescription(
            "If specified, the bulk migration will wait between rounds. To disable it, set it to null. (Default: 1000)")
    private Integer bulk_migration_sleep_between_rounds_in_batch_ms = 1000;

    @EnvName("ACTIVITY_LOG_RETENTION_DAYS")
    @NotConflictingInConnectionUriDomain
    @JsonProperty
    @HideFromDashboard
    @ConfigDescription(
            "Number of days of activity_log entries to retain; older entries are dropped by a periodic cleanup. Must " +
                    "be the same for all apps/tenants under a connection URI domain. (Default: 31)")
    private int activity_log_retention_days = 31;

    @EnvName("ACTIVITY_LOG_THROTTLE_ENABLED")
    @NotConflictingInConnectionUriDomain
    @JsonProperty
    @HideFromDashboard
    @ConfigDescription(
            "If true, throttled activity events (token_refresh, oauth_token_exchange, oauth_authorize) are " +
                    "collapsed to at most one activity_log write per (app, user) every 5 minutes, so a burst of " +
                    "refreshes does not turn into a per-request insert. sign_in, session_create and sign_out are " +
                    "never throttled. Set to false to record every activity event as its own row (a complete " +
                    "audit trail) at the cost of that write volume. Must be the same for all apps/tenants under a " +
                    "connection URI domain. (Default: true)")
    private boolean activity_log_throttle_enabled = true;

    @EnvName("WEBAUTHN_RECOVER_ACCOUNT_TOKEN_LIFETIME")
    @NotConflictingInApp
    @JsonProperty
    @ConfigDescription("Time in milliseconds for how long a webauthn account recovery token is valid for. [Default: 3600000 (1 hour)]")
    private long webauthn_recover_account_token_lifetime = 3600000; // in MS;

    @EnvName("DISABLE_USER_ID_MAPPING")
    @NotConflictingInApp
    @JsonProperty
    @ConfigDescription(
            "If true, the core rejects creating user id mappings, updating their externalUserIdInfo and " +
                    "bulk-importing users with an externalUserId (removing mappings is still allowed), and neither " +
                    "the core nor the storage reads user id mappings for this app. It cannot be turned on while the " +
                    "app has user id mappings, unless disable_user_id_mapping_force is also true. When it is turned " +
                    "on through the config API, turning it on and creating a mapping exclude each other through a " +
                    "database lock, and mapping creation checks the stored config, so a core that hasn't refreshed " +
                    "its config yet can't create one either. When it is set in config.yaml or env, each core uses " +
                    "its own value until it restarts, so stop creating mappings before rolling it out, and a core " +
                    "doesn't start while an app it applies to has user id mappings. While it is on, the app can't " +
                    "move to, or add a tenant on, a database the core hasn't loaded yet (turn it off, make the " +
                    "change, then turn it back on). If a core otherwise finds user id mappings for the app when it " +
                    "loads its databases (for example, in a restored database, or in one still initialising when " +
                    "startup finishes), it keeps reading them and logs an error until they are removed. " +
                    "(Default: false)")
    private boolean disable_user_id_mapping = false;

    @EnvName("DISABLE_USER_ID_MAPPING_FORCE")
    @NotConflictingInApp
    @JsonProperty
    @ConfigDescription(
            "If true together with disable_user_id_mapping, that flag can be turned on while the app has user id " +
                    "mappings, and those mappings are ignored: neither the core nor the storage reads them, and " +
                    "data stored under their external ids (TOTP devices, metadata, roles) no longer applies to " +
                    "those users. Sessions created under an external id before that stay valid, and listing or " +
                    "revoking a user's sessions by either its SuperTokens user id or its external id includes the " +
                    "sessions stored under both. If a mapping was created with `force: true` on " +
                    "POST /recipe/userid/map and its external id is another user's SuperTokens user id, listing " +
                    "or revoking either user's sessions includes the other user's sessions too. It can't be " +
                    "turned off while the app has user id mappings. Has no effect while " +
                    "disable_user_id_mapping is false. " +
                    "(Default: false)")
    private boolean disable_user_id_mapping_force = false;

    @EnvName("OTEL_COLLECTOR_CONNECTION_URI")
    @ConfigYamlOnly
    @JsonProperty
    @ConfigDescription(
            "The URL of the OpenTelemetry collector to which the core will send telemetry data. " +
                    "This should be in the format http://<host>:<port> or https://<host>:<port>. (Default: " +
                    "null)")
    private String otel_collector_connection_uri = null;

    @EnvName("DEADLOCK_LOGGER_ENABLE")
    @ConfigYamlOnly
    @JsonProperty
    @ConfigDescription(
            "Enables or disables the deadlock logger. (Default: false)")
    private boolean deadlock_logger_enable = false;

    @IgnoreForAnnotationCheck
    private static boolean disableOAuthValidationForTest = false;

    @TestOnly
    public static void setDisableOAuthValidationForTest(boolean val) {
        if (!Main.isTesting) {
            throw new IllegalStateException("This method can only be called during testing");
        }
        disableOAuthValidationForTest = val;
    }

    public static Set<String> getValidFields() {
        CoreConfig coreConfig = new CoreConfig();
        JsonObject coreConfigObj = new GsonBuilder().serializeNulls().create().toJsonTree(coreConfig).getAsJsonObject();

        Set<String> validFields = new HashSet<>();
        for (Map.Entry<String, JsonElement> entry : coreConfigObj.entrySet()) {
            validFields.add(entry.getKey());
        }

        // Adding the aliases
        validFields.add("access_token_signing_key_update_interval");
        return validFields;
    }

    public String getOAuthProviderPublicServiceUrl() throws InvalidConfigException {
        if (oauth_provider_public_service_url == null) {
            throw new InvalidConfigException("oauth_provider_public_service_url is not set");
        }
        return oauth_provider_public_service_url;
    }

    public String getOAuthProviderAdminServiceUrl() throws InvalidConfigException {
        if (oauth_provider_admin_service_url == null) {
            throw new InvalidConfigException("oauth_provider_public_service_url is not set");
        }
        return oauth_provider_admin_service_url;
    }

    public String getOauthProviderConsentLoginBaseUrl() throws InvalidConfigException {
        if(oauth_provider_consent_login_base_url == null){
            throw new InvalidConfigException("oauth_provider_consent_login_base_url is not set");
        }
        return oauth_provider_consent_login_base_url;
    }

    public String getOAuthProviderUrlConfiguredInOAuthProvider() throws InvalidConfigException {
        if(oauth_provider_url_configured_in_oauth_provider == null) {
            throw new InvalidConfigException("oauth_provider_url_configured_in_oauth_provider is not set");
        }
        return oauth_provider_url_configured_in_oauth_provider;
    }

    public String getOAuthClientSecretEncryptionKey() throws InvalidConfigException {
        if(oauth_client_secret_encryption_key == null) {
            throw new InvalidConfigException("oauth_client_secret_encryption_key is not set");
        }
        return oauth_client_secret_encryption_key;
    }

    public String getIpAllowRegex() {
        return ip_allow_regex;
    }

    public String getIpDenyRegex() {
        return ip_deny_regex;
    }

    public String getLogLevel() {
        return log_level;
    }

    public Set<LOG_LEVEL> getLogLevels(Main main) {
        if (allowedLogLevels != null) {
            return allowedLogLevels;
        }
        LOG_LEVEL logLevel = LOG_LEVEL.valueOf(this.log_level);
        allowedLogLevels = new HashSet<>();
        if (logLevel == LOG_LEVEL.NONE) {
            return allowedLogLevels;
        }
        allowedLogLevels.add(LOG_LEVEL.ERROR);
        if (logLevel == LOG_LEVEL.ERROR) {
            return allowedLogLevels;
        }
        allowedLogLevels.add(LOG_LEVEL.WARN);
        if (logLevel == LOG_LEVEL.WARN) {
            return allowedLogLevels;
        }
        allowedLogLevels.add(LOG_LEVEL.INFO);
        if (logLevel == LOG_LEVEL.INFO) {
            return allowedLogLevels;
        }
        allowedLogLevels.add(LOG_LEVEL.DEBUG);
        return allowedLogLevels;
    }

    public String getBasePath() {
        return base_path;
    }

    public String getSuperTokensLoadOnlyCUD() {
        return supertokens_saas_load_only_cud;
    }

    public enum PASSWORD_HASHING_ALG {
        ARGON2, BCRYPT, FIREBASE_SCRYPT
    }

    public int getArgon2HashingPoolSize() {
        return argon2_hashing_pool_size;
    }

    public int getFirebaseSCryptPasswordHashingPoolSize() {
        return firebase_password_hashing_pool_size;
    }

    public int getArgon2Iterations() {
        return argon2_iterations;
    }

    public int getBcryptLogRounds() {
        return bcrypt_log_rounds;
    }

    public int getArgon2MemoryKb() {
        return argon2_memory_kb;
    }

    public int getArgon2Parallelism() {
        return argon2_parallelism;
    }

    public String getFirebase_password_hashing_signer_key() {
        if (firebase_password_hashing_signer_key == null) {
            throw new IllegalStateException("'firebase_password_hashing_signer_key' cannot be null");
        }
        return firebase_password_hashing_signer_key;
    }

    public PASSWORD_HASHING_ALG getPasswordHashingAlg() {
        return PASSWORD_HASHING_ALG.valueOf(password_hashing_alg.toUpperCase());
    }

    @TestOnly
    public void setPasswordHashingAlg(PASSWORD_HASHING_ALG algo) {
        this.password_hashing_alg = algo.toString();
    }

    public int getConfigVersion() {
        return core_config_version;
    }

    public long getAccessTokenValidityInMillis() {
        return access_token_validity * 1000;
    }

    public boolean getAccessTokenBlacklisting() {
        return access_token_blacklisting;
    }

    public long getRefreshTokenValidityInMillis() {
        return (long) (refresh_token_validity * 60 * 1000);
    }

    public int getRefreshTokenRotationGracePeriodInSeconds() {
        return refresh_token_rotation_grace_period;
    }

    public long getRefreshTokenRotationGracePeriodInMillis() {
        return refresh_token_rotation_grace_period * 1000L;
    }

    public double getAccessTokenValidityJitter() {
        return access_token_validity_jitter;
    }

    public String getRecentTokenReuseBehaviour() {
        return recent_token_reuse_behaviour;
    }

    public boolean getSchemaCheckStrictMode() {
        return schema_check_strict_mode;
    }

    public int getStorageInitTimeoutSeconds() {
        return storage_init_timeout_seconds;
    }

    public int getStorageInitParallelism() {
        return storage_init_parallelism;
    }

    public int getCronStorageParallelism() {
        return cron_storage_parallelism;
    }

    public boolean isReadOnlyMode() {
        return read_only_mode;
    }

    public int getReadOnlyModeAccessTokenValidityInSeconds() {
        return read_only_mode_access_token_validity_seconds;
    }

    public long getReadOnlyModeAccessTokenValidityInMillis() {
        return read_only_mode_access_token_validity_seconds * 1000L;
    }

    public boolean isReadOnlyModeReturnsRefreshToken() {
        return read_only_mode_returns_refresh_token;
    }

    public long getPasswordResetTokenLifetime() {
        return password_reset_token_lifetime;
    }

    public long getEmailVerificationTokenLifetime() {
        return email_verification_token_lifetime;
    }

    public int getPasswordlessMaxCodeInputAttempts() {
        return passwordless_max_code_input_attempts;
    }

    public long getPasswordlessCodeLifetime() {
        return passwordless_code_lifetime;
    }

    public int getTotpMaxAttempts() {
        return totp_max_attempts;
    }

    /**
     * TOTP rate limit cooldown time (in seconds)
     */
    public int getTotpRateLimitCooldownTimeSec() {
        return totp_rate_limit_cooldown_sec;
    }

    public boolean isTelemetryDisabled() {
        return disable_telemetry;
    }

    public boolean isCacheInvalidationNotificationsEnabled() {
        return cache_invalidation_notifications_enabled;
    }

    public String getInfoLogPath(Main main) {
        return info_log_path;
    }

    public String getErrorLogPath(Main main) {
        return error_log_path;
    }

    public boolean getAccessTokenSigningKeyDynamic() {
        return access_token_signing_key_dynamic;
    }

    public long getAccessTokenDynamicSigningKeyUpdateIntervalInMillis() {
        return (long) (access_token_dynamic_signing_key_update_interval * 3600 * 1000);
    }

    public String[] getAPIKeys() {
        if (api_keys == null) {
            return null;
        }
        return api_keys.trim().replaceAll("\\s", "").split(",");
    }

    public String getSuperTokensSaaSSecret() {
        return supertokens_saas_secret;
    }

    public int getPort(Main main) {
        return port;
    }

    public String getHost(Main main) {
        return host;
    }

    public long getUsersCountMaxAgeMs() {
        return users_count_max_age_ms;
    }

    public int getMaxThreadPoolSize() {
        return max_server_pool_size;
    }

    public int getMaxConcurrentRequestsPerCud() {
        return max_concurrent_requests_per_cud;
    }

    // The process-wide in-flight request count at or above which the per-CUD concurrency cap starts being
    // enforced. Derived from the base pool size and the reserved-headroom percent so that some threads always
    // stay available for connection URI domains under their cap. 100% reserved => threshold 0 => the cap is
    // always enforced. This reads the base config's pool size (max_server_pool_size is @ConfigYamlOnly).
    public int getConcurrencyCapSaturationThreshold() {
        int reserved = (int) Math.floor((double) max_server_pool_size * concurrency_cap_reserved_pool_percent / 100.0);
        // A nonzero reserve percent that rounds down to zero (small pool and/or small percent) must still reserve at
        // least one slot, otherwise the threshold would equal the pool size. Since global in-flight is bounded by
        // maxThreads (== max_server_pool_size), "global > threshold" could then never hold and the cap would be
        // silently never enforced despite the operator asking for a reserve.
        if (concurrency_cap_reserved_pool_percent > 0 && reserved == 0) {
            reserved = 1;
        }
        return max_server_pool_size - reserved;
    }

    public boolean isAdminConnectorEnabled() {
        return admin_port != null;
    }

    public int getAdminPort() {
        return admin_port;
    }

    public int getAdminMaxThreadPoolSize() {
        return admin_max_server_pool_size;
    }

    // Route-scope overrides: operator-configured, per-path overrides of the compiled-in RouteScope, layered on top
    // of the defaults (a path not listed keeps whatever scope its API declares). Only consulted when the admin
    // connector is enabled; normalizeAndValidate rejects overrides when admin_port is unset.
    public Set<String> getAdminOnlyPaths() {
        return parsePathList(admin_only_paths);
    }

    public Set<String> getAdminPreferredPaths() {
        return parsePathList(admin_preferred_paths);
    }

    private static Set<String> parsePathList(String csv) {
        Set<String> paths = new HashSet<>();
        if (csv == null) {
            return paths;
        }
        for (String raw : csv.split(",")) {
            String p = normalizeApiPath(raw);
            if (!p.isEmpty()) {
                paths.add(p);
            }
        }
        return paths;
    }

    // Normalize an API path for route-scope override matching: trim, lowercase, ensure a single leading slash, and
    // drop a trailing slash. PathRouter derives the override key from a matched API's getPath() through this same
    // method, so the two representations stay in lockstep.
    public static String normalizeApiPath(String path) {
        String p = path.trim().toLowerCase();
        if (p.isEmpty()) {
            return p;
        }
        if (!p.startsWith("/")) {
            p = "/" + p;
        }
        if (p.length() > 1 && p.endsWith("/")) {
            p = p.substring(0, p.length() - 1);
        }
        return p;
    }

    public boolean getHttpsEnabled() {
        return webserver_https_enabled;
    }

    public int getBulkMigrationParallelism() {
        return bulk_migration_parallelism;
    }

    public long getWebauthnRecoverAccountTokenLifetime() {
        return webauthn_recover_account_token_lifetime;
    }

    public int getBulkMigrationBatchSize() {
        return bulk_migration_batch_size;
    }

    public Integer getBulkMigrationSleepBetweenRoundsInBatchMs() {
        return bulk_migration_sleep_between_rounds_in_batch_ms;
    }

    public int getActivityLogRetentionDays() {
        return activity_log_retention_days;
    }

    public boolean getActivityLogThrottleEnabled() {
        return activity_log_throttle_enabled;
    }

    public boolean isUserIdMappingDisabled() {
        return disable_user_id_mapping;
    }

    public boolean isUserIdMappingDisabledByForce() {
        return disable_user_id_mapping && disable_user_id_mapping_force;
    }

    // The force setting on its own, as a fallback level when another level sets disable_user_id_mapping.
    public boolean isUserIdMappingForceSet() {
        return disable_user_id_mapping_force;
    }

    public String getOtelCollectorConnectionURI() {
        return otel_collector_connection_uri;
    }

    public boolean isDeadlockLoggerEnabled() {
        return deadlock_logger_enable;
    }
  
    public String getSAMLLegacyACSURL() {
        return saml_legacy_acs_url;
    }

    public String getSAMLSPEntityID() {
        return saml_sp_entity_id;
    }

    public long getSAMLClaimsValidity() {
        return saml_claims_validity;
    }

    public long getSAMLRelayStateValidity() {
        return saml_relay_state_validity;
    }

    private String getConfigFileLocation(Main main) {
        return new File(CLIOptions.get(main).getConfigFilePath() == null
                ? CLIOptions.get(main).getInstallationPath() + "config.yaml"
                : CLIOptions.get(main).getConfigFilePath()).getAbsolutePath();
    }

    public static void updateConfigJsonFromEnv(JsonObject configJson) {
        Map<String, String> env = System.getenv();

        for (Field field : CoreConfig.class.getDeclaredFields()) {
            if (field.isAnnotationPresent(EnvName.class)) {
                String envName = field.getAnnotation(EnvName.class).value();
                String stringValue = env.get(envName);

                if (stringValue == null || stringValue.isEmpty()) {
                    continue;
                }

                if (stringValue.startsWith("\"") && stringValue.endsWith("\"")) {
                    stringValue = stringValue.substring(1, stringValue.length() - 1);
                    stringValue = stringValue
                        .replace("\\n", "\n")
                        .replace("\\t", "\t")
                        .replace("\\r", "\r")
                        .replace("\\\"", "\"")
                        .replace("\\'", "'")
                        .replace("\\\\", "\\");
                }

                if (field.getType().equals(String.class)) {
                    configJson.addProperty(field.getName(), stringValue);
                } else if (field.getType().equals(int.class) || field.getType().equals(Integer.class)) {
                    // Integer (boxed) is used for fields that need a null = unset sentinel, e.g. admin_port and
                    // bulk_migration_sleep_between_rounds_in_batch_ms. Without this branch their env vars
                    // (SUPERTOKENS_ADMIN_PORT etc.) are read but never written to configJson, so the value is
                    // silently dropped and the field stays at its default/null.
                    configJson.addProperty(field.getName(), Integer.parseInt(stringValue));
                } else if (field.getType().equals(long.class) || field.getType().equals(Long.class)) {
                    configJson.addProperty(field.getName(), Long.parseLong(stringValue));
                } else if (field.getType().equals(boolean.class) || field.getType().equals(Boolean.class)) {
                    configJson.addProperty(field.getName(), Boolean.parseBoolean(stringValue));
                } else if (field.getType().equals(float.class) || field.getType().equals(Float.class)) {
                    configJson.addProperty(field.getName(), Float.parseFloat(stringValue));
                } else if (field.getType().equals(double.class) || field.getType().equals(Double.class)) {
                    configJson.addProperty(field.getName(), Double.parseDouble(stringValue));
                }
            }
        }
    }

    void normalizeAndValidate(Main main, boolean includeConfigFilePath) throws InvalidConfigException {
        if (isNormalizedAndValid) {
            return;
        }

        // Validate
        if (core_config_version == -1) {
            throw new InvalidConfigException(
                    "'core_config_version' is not set in the config.yaml file. Please redownload and install "
                            + "SuperTokens");
        }
        if (access_token_validity < 1 || access_token_validity > 86400000) {
            throw new InvalidConfigException(
                    "'access_token_validity' must be between 1 and 86400000 seconds inclusive." +
                            (includeConfigFilePath ? " The config file can be"
                                    + " found here: " + getConfigFileLocation(main) : ""));
        }
        Boolean validityTesting = CoreConfigTestContent.getInstance(main)
                .getValue(CoreConfigTestContent.VALIDITY_TESTING);
        validityTesting = validityTesting == null ? false : validityTesting;

        if ((refresh_token_validity * 60) <= access_token_validity) {
            if (!Main.isTesting || validityTesting) {
                throw new InvalidConfigException(
                        "'refresh_token_validity' must be strictly greater than 'access_token_validity'." +
                                (includeConfigFilePath ? " The config file can be"
                                        + " found here: " + getConfigFileLocation(main) : ""));
            }
        }

        if (!Main.isTesting || validityTesting) { // since in testing we make this really small
            if (access_token_dynamic_signing_key_update_interval < 1) {
                throw new InvalidConfigException(
                        "'access_token_dynamic_signing_key_update_interval' must be greater than, equal to 1 hour." +
                                (includeConfigFilePath ? " The config file can be"
                                        + " found here: " + getConfigFileLocation(main) : ""));
            }
        }

        if (!Main.isTesting || validityTesting) { // testing may set windows outside the normal bounds
            if (refresh_token_rotation_grace_period < 0 || refresh_token_rotation_grace_period > 300) {
                throw new InvalidConfigException(
                        "'refresh_token_rotation_grace_period' must be between 0 and 300 seconds inclusive." +
                                (includeConfigFilePath ? " The config file can be"
                                        + " found here: " + getConfigFileLocation(main) : ""));
            }
        }

        if (access_token_validity_jitter < 0 || access_token_validity_jitter > 0.25) {
            throw new InvalidConfigException(
                    "'access_token_validity_jitter' must be between 0 and 0.25 inclusive." +
                            (includeConfigFilePath ? " The config file can be"
                                    + " found here: " + getConfigFileLocation(main) : ""));
        }

        if (password_reset_token_lifetime <= 0) {
            throw new InvalidConfigException("'password_reset_token_lifetime' must be >= 0");
        }

        if (email_verification_token_lifetime <= 0) {
            throw new InvalidConfigException("'email_verification_token_lifetime' must be >= 0");
        }

        if (passwordless_code_lifetime <= 0) {
            throw new InvalidConfigException("'passwordless_code_lifetime' must be > 0");
        }

        if (passwordless_max_code_input_attempts <= 0) {
            throw new InvalidConfigException("'passwordless_max_code_input_attempts' must be > 0");
        }

        if (totp_max_attempts <= 0) {
            throw new InvalidConfigException("'totp_max_attempts' must be > 0");
        }

        if (totp_rate_limit_cooldown_sec <= 0) {
            throw new InvalidConfigException("'totp_rate_limit_cooldown_sec' must be > 0");
        }

        if (users_count_max_age_ms <= 0) {
            throw new InvalidConfigException("'users_count_max_age_ms' must be > 0");
        }

        if (max_server_pool_size <= 0) {
            throw new InvalidConfigException(
                    "'max_server_pool_size' must be >= 1." +
                            (includeConfigFilePath ? " The config file can be"
                                    + " found here: " + getConfigFileLocation(main) : ""));
        }

        if (max_concurrent_requests_per_cud < 0) {
            throw new InvalidConfigException("'max_concurrent_requests_per_cud' must be >= 0");
        }

        if (max_concurrent_requests_per_cud > max_server_pool_size) {
            throw new InvalidConfigException(
                    "'max_concurrent_requests_per_cud' must be <= 'max_server_pool_size'");
        }

        if (concurrency_cap_reserved_pool_percent < 1 || concurrency_cap_reserved_pool_percent > 100) {
            throw new InvalidConfigException(
                    "'concurrency_cap_reserved_pool_percent' must be between 1 and 100 inclusive");
        }

        if (admin_port != null) {
            // Require a concrete, reachable port. admin_port == 0 would tell Tomcat to bind an ephemeral port, but
            // getAdminPort() still returns 0, so the PathRouter gate (req.getLocalPort() == adminPort) could never
            // match — ADMIN_ONLY routes would be unreachable and DATA_PLANE routes would leak onto the random admin
            // port. The connector is meant to be reached at a known port, so reject 0.
            if (admin_port < 1 || admin_port > 65535) {
                throw new InvalidConfigException("'admin_port' must be between 1 and 65535 inclusive.");
            }
            // Compare against the effective port: the CLI port override is only applied further down.
            Integer cliPortOverride = CLIOptions.get(main).getPort();
            int effectivePort = cliPortOverride != null ? cliPortOverride : port;
            if (admin_port == effectivePort) {
                throw new InvalidConfigException("'admin_port' must be different from 'port'.");
            }
            if (admin_max_server_pool_size <= 0) {
                throw new InvalidConfigException("'admin_max_server_pool_size' must be >= 1.");
            }
        }

        // Route-scope overrides only make sense when the admin connector is enabled (they map routes onto the admin
        // port). A path can't be forced to two scopes at once. The "path must match a known API" check needs the
        // registered API list, which only exists once the webserver is wired up, so it lives in
        // PathRouter.validateRouteScopeOverrides() and fails startup there.
        Set<String> adminOnlyPaths = getAdminOnlyPaths();
        Set<String> adminPreferredPaths = getAdminPreferredPaths();
        if ((!adminOnlyPaths.isEmpty() || !adminPreferredPaths.isEmpty()) && admin_port == null) {
            throw new InvalidConfigException(
                    "'admin_only_paths' and 'admin_preferred_paths' require 'admin_port' to be set.");
        }
        for (String p : adminOnlyPaths) {
            if (adminPreferredPaths.contains(p)) {
                throw new InvalidConfigException(
                        "'" + p + "' cannot be listed in both 'admin_only_paths' and 'admin_preferred_paths'.");
            }
        }

        if (api_keys != null) {
            String[] keys = api_keys.split(",");
            for (int i = 0; i < keys.length; i++) {
                String currKey = keys[i].trim();
                if (currKey.length() < 20) {
                    throw new InvalidConfigException(
                            "One of the API keys is too short. Please use at least 20 characters");
                }
                for (int y = 0; y < currKey.length(); y++) {
                    char currChar = currKey.charAt(y);
                    if (!(currChar == '=' || currChar == '-' || (currChar >= '0' && currChar <= '9')
                            || (currChar >= 'a' && currChar <= 'z') || (currChar >= 'A' && currChar <= 'Z'))) {
                        throw new InvalidConfigException(
                                "Invalid characters in API key. Please only use '=', '-' and alpha-numeric (including"
                                        + " capitals)");
                    }
                }
            }
        }

        if (supertokens_saas_secret != null) {
            if (api_keys == null) {
                throw new InvalidConfigException(
                        "supertokens_saas_secret can only be used when api_key is also defined");
            }
            if (supertokens_saas_secret.length() < 40) {
                throw new InvalidConfigException(
                        "supertokens_saas_secret is too short. Please use at least 40 characters");
            }
            for (int y = 0; y < supertokens_saas_secret.length(); y++) {
                char currChar = supertokens_saas_secret.charAt(y);
                if (!(currChar == '=' || currChar == '-' || (currChar >= '0' && currChar <= '9')
                        || (currChar >= 'a' && currChar <= 'z') || (currChar >= 'A' && currChar <= 'Z'))) {
                    throw new InvalidConfigException(
                            "Invalid characters in supertokens_saas_secret key. Please only use '=', '-' and " +
                                    "alpha-numeric (including"
                                    + " capitals)");
                }
            }
        }

        if (!password_hashing_alg.equalsIgnoreCase("ARGON2") && !password_hashing_alg.equalsIgnoreCase("BCRYPT")) {
            throw new InvalidConfigException("'password_hashing_alg' must be one of 'ARGON2' or 'BCRYPT'");
        }

        if (password_hashing_alg.equalsIgnoreCase("ARGON2")) {
            if (argon2_iterations <= 0) {
                throw new InvalidConfigException("'argon2_iterations' must be >= 1");
            }

            if (argon2_parallelism <= 0) {
                throw new InvalidConfigException("'argon2_parallelism' must be >= 1");
            }

            if (argon2_memory_kb <= 0) {
                throw new InvalidConfigException("'argon2_memory_kb' must be >= 1");
            }

            if (argon2_hashing_pool_size <= 0) {
                throw new InvalidConfigException("'argon2_hashing_pool_size' must be >= 1");
            }

            if (argon2_hashing_pool_size > max_server_pool_size) {
                throw new InvalidConfigException(
                        "'argon2_hashing_pool_size' must be <= 'max_server_pool_size'");
            }
        } else if (password_hashing_alg.equalsIgnoreCase("BCRYPT")) {
            if (bcrypt_log_rounds <= 0) {
                throw new InvalidConfigException("'bcrypt_log_rounds' must be >= 1");
            }
        }

        if (base_path != null && !base_path.equals("") && !base_path.equals("/")) {
            if (base_path.contains(" ")) {
                throw new InvalidConfigException("Invalid characters in base_path config");
            }
        }

        if (!log_level.equalsIgnoreCase("info") && !log_level.equalsIgnoreCase("none")
                && !log_level.equalsIgnoreCase("error") && !log_level.equalsIgnoreCase("warn")
                && !log_level.equalsIgnoreCase("debug")) {
            throw new InvalidConfigException(
                    "'log_level' config must be one of \"NONE\",\"DEBUG\", \"INFO\", \"WARN\" or \"ERROR\".");
        }

        {
            // IP Filter validation
            RemoteAddrFilter filter = new RemoteAddrFilter();
            if (ip_allow_regex != null) {
                try {
                    filter.setAllow(ip_allow_regex);
                } catch (PatternSyntaxException e) {
                    throw new InvalidConfigException(
                            "Provided regular expression is invalid for ip_allow_regex config");
                }
            }
            if (ip_deny_regex != null) {
                try {
                    filter.setDeny(ip_deny_regex);
                } catch (PatternSyntaxException e) {
                    throw new InvalidConfigException("Provided regular expression is invalid for ip_deny_regex config");
                }
            }
        }

        if (supertokens_max_cdi_version != null) {
            try {
                SemVer version = new SemVer(supertokens_max_cdi_version);

                if (!WebserverAPI.supportedVersions.contains(version)) {
                    throw new InvalidConfigException("supertokens_max_cdi_version is not a supported version");
                }
            } catch (IllegalArgumentException e) {
                throw new InvalidConfigException("supertokens_max_cdi_version is not a valid semantic version");
            }
        }

        if (supertokens_min_cdi_version != null) {
            SemVer minVersion;
            try {
                minVersion = new SemVer(supertokens_min_cdi_version);
            } catch (IllegalArgumentException e) {
                throw new InvalidConfigException("supertokens_min_cdi_version is not a valid semantic version");
            }
            if (!WebserverAPI.supportedVersions.contains(minVersion)) {
                throw new InvalidConfigException("supertokens_min_cdi_version is not a supported version");
            }
            if (supertokens_max_cdi_version != null
                    && minVersion.greaterThan(new SemVer(supertokens_max_cdi_version))) {
                throw new InvalidConfigException(
                        "supertokens_min_cdi_version cannot be greater than supertokens_max_cdi_version");
            }
        }

        if (storage_init_timeout_seconds < 1) {
            throw new InvalidConfigException("Provided storage_init_timeout_seconds must be >= 1");
        }

        if (storage_init_parallelism < 1) {
            throw new InvalidConfigException("Provided storage_init_parallelism must be >= 1");
        }

        if (cron_storage_parallelism < 1) {
            throw new InvalidConfigException("Provided cron_storage_parallelism must be >= 1");
        }

        if (read_only_mode_access_token_validity_seconds < 1) {
            throw new InvalidConfigException("'read_only_mode_access_token_validity_seconds' must be >= 1." +
                    (includeConfigFilePath ? " The config file can be found here: "
                            + getConfigFileLocation(main) : ""));
        }

        if (bulk_migration_parallelism < 1) {
            throw new InvalidConfigException("Provided bulk_migration_parallelism must be >= 1");
        }

        if (bulk_migration_batch_size < 1) {
            throw new InvalidConfigException("Provided bulk_migration_batch_size must be >= 1");
        }

        // Retention must comfortably exceed the 10-minute (600s) last-active rollup interval so every
        // activity_log row is folded before its partition is dropped; the smallest allowed value (1 day)
        // already clears that horizon by two orders of magnitude.
        if (activity_log_retention_days < 1) {
            throw new InvalidConfigException("Provided activity_log_retention_days must be >= 1");
        }

        if (webauthn_recover_account_token_lifetime <= 0) {
            throw new InvalidConfigException("Provided webauthn_recover_account_token_lifetime must be > 0");
        }

        for (String fieldId : CoreConfig.getValidFields()) {
            try {
                Field field = CoreConfig.class.getDeclaredField(fieldId);
                if (field.isAnnotationPresent(EnumProperty.class)) {
                    String[] allowedValues = field.getAnnotation(EnumProperty.class).value();
                    try {
                        String value = field.get(this) != null ? field.get(this).toString() : null;
                        if (!Arrays.asList(Arrays.stream(allowedValues).map(str -> str.toLowerCase()).toArray())
                                .contains(value.toLowerCase())) {
                            throw new InvalidConfigException(
                                    fieldId + " property is not set correctly. It must be one of "
                                            + Arrays.toString(allowedValues));
                        }
                    } catch (IllegalAccessException e) {
                        throw new InvalidConfigException("Could not access field " + fieldId);
                    }
                }
            } catch (NoSuchFieldException e) {
                continue;
            }
        }

        // Normalize
        // This default is shared by every deployment, so the audience alone cannot tell two SuperTokens SPs
        // apart. SAML compensates by requiring an ACS allow-list for IdP-initiated login and a matching signed
        // Recipient on the authenticating assertion. See GHSA-wfg2-vqfg-rqh6.
        if (saml_sp_entity_id == null) {
            saml_sp_entity_id = "https://saml.supertokens.com";
        }

        if (ip_allow_regex != null) {
            ip_allow_regex = ip_allow_regex.trim();
            if (ip_allow_regex.equals("")) {
                ip_allow_regex = null;
            }
        }
        if (ip_deny_regex != null) {
            ip_deny_regex = ip_deny_regex.trim();
            if (ip_deny_regex.equals("")) {
                ip_deny_regex = null;
            }
        }

        if (log_level != null) {
            log_level = log_level.trim().toUpperCase();
        }

        if (recent_token_reuse_behaviour != null) {
            recent_token_reuse_behaviour = recent_token_reuse_behaviour.trim().toUpperCase();
        }

        { // info_log_path
            if (info_log_path == null || info_log_path.equalsIgnoreCase("null")) {
                info_log_path = "null";
            } else {
                if (info_log_path.equals(logDefault)) {
                    // this works for windows as well
                    info_log_path = CLIOptions.get(main).getInstallationPath() + "logs/info.log";
                }
            }
        }

        { // error_log_path
            if (error_log_path == null || error_log_path.equalsIgnoreCase("null")) {
                error_log_path = "null";
            } else {
                if (error_log_path.equals(logDefault)) {
                    // this works for windows as well
                    error_log_path = CLIOptions.get(main).getInstallationPath() + "logs/error.log";
                }
            }
        }

        { // base_path
            String n_base_path = this.base_path; // Don't modify the original value from the config
            if (n_base_path == null || n_base_path.equals("/") || n_base_path.isEmpty()) {
                base_path = "";
            } else {
                while (n_base_path.contains("//")) { // Catch corner case where there are multiple '/' together
                    n_base_path = n_base_path.replace("//", "/");
                }
                if (!n_base_path.startsWith("/")) { // Add leading '/'
                    n_base_path = "/" + n_base_path;
                }
                if (n_base_path.endsWith("/")) { // Remove trailing '/'
                    n_base_path = n_base_path.substring(0, n_base_path.length() - 1);
                }
                base_path = n_base_path;
            }
        }

        // the reason we do Math.max below is that if the password hashing algo is
        // bcrypt,
        // then we don't check the argon2 hashing pool size config at all. In this case,
        // if the user gives a <= 0 number, it crashes the core (since it creates a
        // blockedqueue in PaswordHashing
        // .java with length <= 0). So we do a Math.max
        argon2_hashing_pool_size = Math.max(1, argon2_hashing_pool_size);

        firebase_password_hashing_pool_size = Math.max(1, firebase_password_hashing_pool_size);

        if (api_keys != null) {
            String[] apiKeys = api_keys.trim().replaceAll("\\s", "").split(",");
            Arrays.sort(apiKeys);
            api_keys = String.join(",", apiKeys);
        }
        if (supertokens_saas_secret != null) {
            supertokens_saas_secret = supertokens_saas_secret.trim();
        }

        Integer cliPort = CLIOptions.get(main).getPort();
        if (cliPort != null) {
            port = cliPort;
        }

        String cliHost = CLIOptions.get(main).getHost();
        if (cliHost != null) {
            host = cliHost;
        }

        if (supertokens_saas_load_only_cud != null) {
            try {
                supertokens_saas_load_only_cud = Utils
                        .normalizeAndValidateConnectionUriDomain(supertokens_saas_load_only_cud, true);
            } catch (ServletException e) {
                throw new InvalidConfigException("supertokens_saas_load_only_cud is invalid");
            }
        }

        if(oauth_provider_public_service_url != null) {
            try {
                URL url = new URL(oauth_provider_public_service_url);
            } catch (MalformedURLException malformedURLException){
                throw new InvalidConfigException("oauth_provider_public_service_url is not a valid URL");
            }
        }

        if(oauth_provider_admin_service_url != null) {
            try {
                URL url = new URL(oauth_provider_admin_service_url);
            } catch (MalformedURLException malformedURLException){
                throw new InvalidConfigException("oauth_provider_admin_service_url is not a valid URL");
            }
        }

        if(oauth_provider_consent_login_base_url != null) {
            try {
                URL url = new URL(oauth_provider_consent_login_base_url);
            } catch (MalformedURLException malformedURLException){
                throw new InvalidConfigException("oauth_provider_consent_login_base_url is not a valid URL");
            }
        }


        if(oauth_provider_url_configured_in_oauth_provider == null) {
            oauth_provider_url_configured_in_oauth_provider = oauth_provider_public_service_url;
        } else {
            try {
                URL url = new URL(oauth_provider_url_configured_in_oauth_provider);
            } catch (MalformedURLException malformedURLException){
                throw new InvalidConfigException("oauth_provider_url_configured_in_oauth_provider is not a valid URL");
            }
        }

        if (!disableOAuthValidationForTest) {
            List<String> configsTogetherSet = Arrays.asList(oauth_provider_public_service_url, oauth_provider_admin_service_url, oauth_provider_consent_login_base_url);
            if(isAnySet(configsTogetherSet) && !isAllSet(configsTogetherSet)) {
                throw new InvalidConfigException("If any of the following is set, all of them has to be set: oauth_provider_public_service_url, oauth_provider_admin_service_url, oauth_provider_consent_login_base_url");
            }
        }

        if (Main.isTesting) {
            String oauthHost = System.getProperty("ST_OAUTH_PROVIDER_SERVICE_HOST", "localhost");
            if (oauth_provider_public_service_url == null) {
                oauth_provider_public_service_url = "http://" + oauthHost + ":" + System.getProperty("ST_OAUTH_PROVIDER_SERVICE_PORT");
            }
            if (oauth_provider_admin_service_url == null) {
                oauth_provider_admin_service_url = "http://" + oauthHost + ":" + System.getProperty("ST_OAUTH_PROVIDER_ADMIN_PORT");
            }
            if (oauth_provider_url_configured_in_oauth_provider == null) {
                oauth_provider_url_configured_in_oauth_provider = "http://" + oauthHost + ":4444";
            }
            if (oauth_client_secret_encryption_key == null) {
                oauth_client_secret_encryption_key = "clientsecretencryptionkey";
            }
            if (oauth_provider_consent_login_base_url == null) {
                oauth_provider_consent_login_base_url = "http://localhost:3001/auth";
            }
        }

        isNormalizedAndValid = true;
    }

    public void createLoggingFile(Main main) throws IOException {
        if (!getInfoLogPath(main).equals("null")) {
            File infoLog = new File(getInfoLogPath(main));
            if (!infoLog.exists()) {
                File parent = infoLog.getParentFile();
                if (parent != null) {
                    parent.mkdirs();
                }
                infoLog.createNewFile();
            }
        }

        if (!getErrorLogPath(main).equals("null")) {
            File errorLog = new File(getErrorLogPath(main));
            if (!errorLog.exists()) {
                File parent = errorLog.getParentFile();
                if (parent != null) {
                    parent.mkdirs();
                }
                errorLog.createNewFile();
            }
        }
    }

    static void assertThatCertainConfigIsNotSetForAppOrTenants(JsonObject config) throws InvalidConfigException {
        // these are all configs that are per core. So we do not allow the developer to
        // set these dynamically.
        for (Field field : CoreConfig.class.getDeclaredFields()) {
            if (field.isAnnotationPresent(ConfigYamlOnly.class)) {
                if (config.has(field.getName())) {
                    throw new InvalidConfigException(
                            field.getName() + " can only be set via the core's base config setting");
                }
            }
        }
    }

    public static ArrayList<ConfigFieldInfo> getConfigFieldsInfoForDashboard(Main main,
                                                                             TenantIdentifier tenantIdentifier)
            throws IOException, TenantOrAppNotFoundException {
        JsonObject tenantConfig = new Gson().toJsonTree(Config.getConfig(tenantIdentifier, main)).getAsJsonObject();

        JsonObject defaultConfig = new Gson().toJsonTree(new CoreConfig()).getAsJsonObject();

        ArrayList<ConfigFieldInfo> result = new ArrayList<ConfigFieldInfo>();

        for (String fieldId : CoreConfig.getValidFields()) {
            try {
                Field field = CoreConfig.class.getDeclaredField(fieldId);
                // If fieldId is not annotated with JsonProperty
                // or is annotated with ConfigYamlOnly, then skip
                if (!field.isAnnotationPresent(JsonProperty.class)
                        || field.isAnnotationPresent(ConfigYamlOnly.class)
                        || field.isAnnotationPresent(HideFromDashboard.class)
                        || fieldId.equals("core_config_version")) {
                    continue;
                }

                String key = field.getName();
                String description = field.isAnnotationPresent(ConfigDescription.class)
                        ? field.getAnnotation(ConfigDescription.class).value()
                        : "";

                if (description.contains("Deprecated")) {
                    continue;
                }

                boolean isDifferentAcrossTenants = !field.isAnnotationPresent(NotConflictingInApp.class);

                String valueType = null;

                Class<?> fieldType = field.getType();

                if (fieldType == String.class) {
                    valueType = "string";
                } else if (fieldType == boolean.class || fieldType == Boolean.class) {
                    valueType = "boolean";
                } else if (fieldType == int.class || fieldType == Integer.class
                        || fieldType == long.class || fieldType == Long.class
                        || fieldType == double.class || fieldType == Double.class) {
                    valueType = "number";
                } else {
                    throw new RuntimeException("Unknown field type " + fieldType.getName());
                }

                String[] possibleValues = null;

                if (field.isAnnotationPresent(EnumProperty.class)) {
                    valueType = "enum";
                    possibleValues = field.getAnnotation(EnumProperty.class).value();
                }

                JsonElement value = tenantConfig.get(field.getName());

                JsonElement defaultValue = defaultConfig.get(field.getName());
                boolean isNullable = defaultValue == null;

                result.add(new ConfigFieldInfo(
                        key, valueType, value, description, isDifferentAcrossTenants,
                        possibleValues, isNullable, defaultValue, false, false));

            } catch (NoSuchFieldException e) {
                continue;
            }
        }

        return result;
    }

    void assertThatConfigFromSameAppIdAreNotConflicting(CoreConfig other) throws InvalidConfigException {
        // we do not allow different values for this across tenants in the same app
        for (Field field : CoreConfig.class.getDeclaredFields()) {
            if (field.isAnnotationPresent(NotConflictingInApp.class)) {
                try {
                    if (!Objects.equals(field.get(this), field.get(other))) {
                        throw new InvalidConfigException(
                                "You cannot set different values for " + field.getName() +
                                        " for the same appId");
                    }
                } catch (IllegalAccessException e) {
                    throw new RuntimeException(e);
                }
            }
        }
    }

    void assertThatConfigFromSameConnectionUriDomainAreNotConflicting(CoreConfig other)
            throws InvalidConfigException {
        // we do not allow different values for this across any app/tenant in the same connection URI domain
        for (Field field : CoreConfig.class.getDeclaredFields()) {
            if (field.isAnnotationPresent(NotConflictingInConnectionUriDomain.class)) {
                try {
                    if (!Objects.equals(field.get(this), field.get(other))) {
                        throw new InvalidConfigException(
                                "You cannot set different values for " + field.getName() +
                                        " for the same connectionUriDomain");
                    }
                } catch (IllegalAccessException e) {
                    throw new RuntimeException(e);
                }
            }
        }
    }

    public String getMaxCDIVersion() {
        return this.supertokens_max_cdi_version;
    }

    public String getMinCDIVersion() {
        return this.supertokens_min_cdi_version;
    }

    private boolean isAnySet(List<String> configs){
        for (String config : configs){
            if(config!=null){
                return true;
            }
        }
        return false;
    }

    private boolean isAllSet(List<String> configs) {
        boolean foundNotSet = false;
        for(String config: configs){
            if(config == null){
                foundNotSet = true;
                break;
            }
        }
        return !foundNotSet;
    }
}
