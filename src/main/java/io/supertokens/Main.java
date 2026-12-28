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

package io.supertokens;

import io.supertokens.cliOptions.CLIOptions;
import io.supertokens.config.Config;
import io.supertokens.config.CoreConfig;
import io.supertokens.cronjobs.Cronjobs;
import io.supertokens.cronjobs.backfill.BackfillReservationTables;
import io.supertokens.cronjobs.bulkimport.ProcessBulkImportUsers;
import io.supertokens.cronjobs.cleanupActivityLogPartitions.CleanupActivityLogPartitions;
import io.supertokens.cronjobs.cleanupOAuthSessionsAndChallenges.CleanupOAuthSessionsAndChallenges;
import io.supertokens.cronjobs.deleteExpiredSAMLData.DeleteExpiredSAMLData;
import io.supertokens.cronjobs.cleanupWebauthnExpiredData.CleanUpWebauthNExpiredDataCron;
import io.supertokens.cronjobs.deadlocklogger.DeadlockLogger;
import io.supertokens.cronjobs.deleteExpiredAccessTokenSigningKeys.DeleteExpiredAccessTokenSigningKeys;
import io.supertokens.cronjobs.deleteExpiredDashboardSessions.DeleteExpiredDashboardSessions;
import io.supertokens.cronjobs.deleteExpiredEmailVerificationTokens.DeleteExpiredEmailVerificationTokens;
import io.supertokens.cronjobs.deleteExpiredPasswordResetTokens.DeleteExpiredPasswordResetTokens;
import io.supertokens.cronjobs.deleteExpiredPasswordlessDevices.DeleteExpiredPasswordlessDevices;
import io.supertokens.cronjobs.deleteExpiredSessions.DeleteExpiredSessions;
import io.supertokens.cronjobs.deleteExpiredTotpTokens.DeleteExpiredTotpTokens;
import io.supertokens.cronjobs.rollupUserLastActive.RollupUserLastActive;
import io.supertokens.cronjobs.syncCoreConfigWithDb.SyncCoreConfigWithDb;
import io.supertokens.cronjobs.telemetry.Telemetry;
import io.supertokens.emailpassword.PasswordHashing;
import io.supertokens.exceptions.QuitProgramException;
import io.supertokens.exceptions.ReadOnlyModeException;
import io.supertokens.featureflag.FeatureFlag;
import io.supertokens.jwt.exceptions.UnsupportedJWTSigningAlgorithmException;
import io.supertokens.cacheInvalidation.CacheInvalidation;
import io.supertokens.multitenancy.MultitenancyHelper;
import io.supertokens.output.Logging;
import io.supertokens.pluginInterface.STORAGE_TYPE;
import io.supertokens.pluginInterface.Storage;
import io.supertokens.pluginInterface.exceptions.DbInitException;
import io.supertokens.pluginInterface.exceptions.InvalidConfigException;
import io.supertokens.pluginInterface.exceptions.SchemaMismatchException;
import io.supertokens.pluginInterface.exceptions.StorageQueryException;
import io.supertokens.pluginInterface.exceptions.StorageTransactionLogicException;
import io.supertokens.pluginInterface.multitenancy.AppIdentifier;
import io.supertokens.pluginInterface.multitenancy.TenantConfig;
import io.supertokens.pluginInterface.multitenancy.TenantIdentifier;
import io.supertokens.pluginInterface.multitenancy.exceptions.TenantOrAppNotFoundException;
import io.supertokens.readOnlyMode.ReadOnlyMode;
import io.supertokens.session.refreshToken.RefreshTokenKey;
import io.supertokens.signingkeys.AccessTokenSigningKey;
import io.supertokens.signingkeys.ReadOnlyModeSigningKey;
import io.supertokens.signingkeys.SigningKeys;
import io.supertokens.storageLayer.StorageLayer;
import io.supertokens.telemetry.TelemetryProvider;
import io.supertokens.useridmapping.UserIdMapping;
import io.supertokens.version.Version;
import io.supertokens.webserver.Webserver;
import org.jetbrains.annotations.TestOnly;
import sun.misc.Unsafe;

import java.io.BufferedWriter;
import java.io.File;
import java.io.FileWriter;
import java.io.IOException;
import java.lang.reflect.Field;
import java.nio.file.Files;
import java.nio.file.Paths;
import java.util.ArrayList;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Set;
import java.util.UUID;

public class Main {

    // this is a special variable that will be set to true by TestingProcessManager
    public static boolean isTesting = false;
    // this flag is used in ProcessBulkImportUsersCronJobTest to skip the user validation
    public static boolean isTesting_skipBulkImportUserValidationInCronJob = false;

    private static final String READ_ONLY_MODE_NOTICE =
            "This core is running in READ-ONLY MODE (read_only_mode: true): it never writes to its database. It " +
                    "serves session refresh, without rotating the refresh token, and /.well-known/jwks.json, " +
                    "/apiversion, /hello, /livez, /readyz and /global-request-stats. Every other API answers 503 " +
                    "with a Retry-After header. It runs one job only, which reloads apps, tenants, their settings " +
                    "and its signing keys from the database.";

    // this is a special variable that will be set to true by TestingProcessManager
    public static boolean makeConsolePrintSilent = false;
    private final Object mainThreadWakeUpMonitor = new Object();
    // will be unique every time the server has started.
    private String processId = UUID.randomUUID().toString();
    private boolean mainThreadWokenUpToShutdown = false;

    private Thread mainThread = Thread.currentThread();

    private Thread shutdownHook;
    private final Object shutdownHookLock = new Object();
    private boolean programEnded = false;

    private long PROCESS_START_TIME = System.currentTimeMillis();

    private ResourceDistributor resourceDistributor = new ResourceDistributor(this);

    private String startedFileName = null;

    private boolean waitToInitStorageModule = false;
    private final Object waitToInitStorageModuleLock = new Object();

    private boolean waitToEnableFeatureFlag = false;
    private final Object waitToEnableFeatureFlagLock = new Object();

    //setting to true by default
    private final Boolean bulkMigrationCronEnabled = System.getenv("BULK_MIGRATION_CRON_ENABLED") == null || Boolean.parseBoolean(System.getenv("BULK_MIGRATION_CRON_ENABLED"));


    private boolean forceInMemoryDB = false;

    public static void main(String[] args) {
        new Main().start(args);
    }

    private static void assertIsTesting() {
        if (!isTesting) {
            throw new QuitProgramException("Testing function called in non testing env");
        }
    }

    public void start(String[] args) {
        int exitCode = 0;
        try {
            suppressIllegalAccessWarning();
            if (Main.isTesting) {
                // System.out.println("Process ID: " + this.getProcessId());
            }
            ProcessState.getInstance(this).addState(ProcessState.PROCESS_STATE.INIT, null);
            try {
                try {
                    CLIOptions.load(this, args);
                    init();
                } catch (Exception e) {
                    Logging.error(this, TenantIdentifier.BASE_TENANT, "What caused the crash: " + e.getMessage(), true,
                            e);
                    ProcessState.getInstance(this).addState(ProcessState.PROCESS_STATE.INIT_FAILURE, e);
                    throw e;
                }
                ProcessState.getInstance(this).addState(ProcessState.PROCESS_STATE.STARTED, null);
                putMainThreadToSleep();

                ProcessState.getInstance(this).addState(ProcessState.PROCESS_STATE.SHUTTING_DOWN, null);
                stopApp();

                Logging.info(this, TenantIdentifier.BASE_TENANT, "Goodbye", true);
            } catch (Exception e) {

                ProcessState.getInstance(this).addState(ProcessState.PROCESS_STATE.SHUTTING_DOWN, null);
                stopApp();
                Logging.error(this, TenantIdentifier.BASE_TENANT, "What caused the crash: " + e.getMessage(), true, e);
                exitCode = 1;
            }
            ProcessState.getInstance(this).addState(ProcessState.PROCESS_STATE.STOPPED, null);
        } finally {
            synchronized (shutdownHookLock) {
                programEnded = true;
                shutdownHookLock.notifyAll();
            }
        }
        if (exitCode != 0 && !Main.isTesting) {
            System.exit(exitCode);
        }
    }

    private void init() throws IOException, StorageQueryException {

        // Handle kill signal gracefully
        handleKillSignalForWhenItHappens();

        StorageLayer.loadStorageUCL(CLIOptions.get(this).getInstallationPath() + "plugin/");

        // loading configs for core from config.yaml file.
        try {
            Config.loadBaseConfig(this);
            Logging.info(this, TenantIdentifier.BASE_TENANT, "Completed config.yaml loading.", true);
        } catch (InvalidConfigException e) {
            throw new QuitProgramException(e);
        }

        // loading version file
        Version.loadVersion(this, CLIOptions.get(this).getInstallationPath() + "version.yaml");

        TelemetryProvider.initialize(this);

        // loading storage layer
        try {
            StorageLayer.initPrimary(this, Config.getBaseConfigAsJsonObject(this));
        } catch (InvalidConfigException e) {
            throw new QuitProgramException(e);
        }

        if (ReadOnlyMode.isEnabled(this) && StorageLayer.isInMemDb(this)) {
            // Without a storage plugin the core falls back to an in-memory database, which is empty at every
            // start: there would be no session to refresh.
            throw new QuitProgramException("Read-only mode reads a database that read-write cores have set up, " +
                    "but no storage plugin is configured, so this core would use an empty in-memory database.");
        }
        if (ReadOnlyMode.isEnabled(this) && StorageLayer.getBaseStorage(this).getType() != STORAGE_TYPE.SQL) {
            throw new QuitProgramException("Read-only mode is supported with SQL storages only.");
        }

        // init file logging
        Logging.initFileLogging(this);

        // Note: SAMLBootstrap.initialize() is now called lazily when SAML features are first used
        // This avoids the overhead of OpenSAML initialization for processes that don't use SAML

        // initialise cron job handler
        Cronjobs.init(this);

        // initialise storage module
        synchronized (waitToInitStorageModuleLock) {
            ProcessState.getInstance(this).addState(ProcessState.PROCESS_STATE.WAITING_TO_INIT_STORAGE_MODULE, null);
            while (waitToInitStorageModule) {
                try {
                    waitToInitStorageModuleLock.wait();
                } catch (InterruptedException ignored) {
                }
            }
        }
        try {
            // In read-only mode the storage creates only its connection pools: the schema and the tenants
            // already exist, and on a database that refuses writes their creation would fail.
            StorageLayer.getBaseStorage(this).initStorage(true, List.of(), ReadOnlyMode.storageInitMode(this));
        } catch (DbInitException e) {
            throw new QuitProgramException(e);
        }

        // Verify once, at startup, that the base database has every table/column this version needs. This is
        // deliberately separate from initStorage (re-entered on tenant refresh / pool re-creation). How a
        // mismatch (a skipped manual "### Migration" step) is handled depends on schema_check_strict_mode:
        // strict (the default) refuses to start; non-strict logs it and boots, with only the queries touching
        // the missing schema failing (they carry a schema-mismatch hint pointing at these logs).
        boolean schemaCheckStrictMode = Config.getBaseConfig(this).getSchemaCheckStrictMode();
        try {
            StorageLayer.getBaseStorage(this).verifySchema(schemaCheckStrictMode);
        } catch (SchemaMismatchException e) {
            if (schemaCheckStrictMode) {
                throw new QuitProgramException(e.getMessage());
            }
            Logging.error(this, TenantIdentifier.BASE_TENANT, e.getMessage(), true, e);
            ProcessState.getInstance(this).addState(ProcessState.PROCESS_STATE.SCHEMA_MISMATCH, e);
        } catch (StorageQueryException e) {
            if (schemaCheckStrictMode) {
                throw new QuitProgramException(e);
            }
            Logging.error(this, TenantIdentifier.BASE_TENANT,
                    "Could not verify the database schema at startup", false, e);
        }

        // enable ee features if license key is provided.
        synchronized (waitToEnableFeatureFlagLock) {
            while (waitToEnableFeatureFlag) {
                try {
                    waitToEnableFeatureFlagLock.wait();
                } catch (InterruptedException ignored) {
                }
            }
        }
        MultitenancyHelper.init(this);
        FeatureFlag.initForBaseTenant(this, CLIOptions.get(this).getInstallationPath() + "ee/");

        try {
            // load all configs for each of the tenants.
            MultitenancyHelper.getInstance(this).loadConfig(new ArrayList<>());

            if (!StorageLayer.isInMemDb(this)) {
                // we want to init storage connection once again so that the base storage also contains the right
                // tenant identifier set passed to the init. So we call the
                // resetPostConnectCallbackForBaseTenantStorage.
                StorageLayer.getBaseStorage(this).close();
            }

            MultitenancyHelper.getInstance(this).loadStorageLayer();

            UserIdMapping.assertNoUserIdMappingsWhereDisabledByBaseConfig(this);
        } catch (InvalidConfigException e) {
            throw new QuitProgramException(e);
        }

        // load feature flag for all loaded apps
        MultitenancyHelper.getInstance(this).loadFeatureFlag(new ArrayList<>());

        // init signing keys
        try {
            MultitenancyHelper.getInstance(this).loadSigningKeys(new ArrayList<>());
        } catch (UnsupportedJWTSigningAlgorithmException e) {
            throw new QuitProgramException(e);
        }
        if (ReadOnlyMode.isEnabled(this)) {
            assertReadOnlyModeHasItsSigningMaterial();
            warnAboutDatabasesReachedAsStored();
        }

        // starts removing old session cronjob
        List<List<TenantIdentifier>> uniqueUserPoolIdsTenants = StorageLayer.getTenantsWithUniqueUserPoolId(this);

        Cronjobs.addCronjob(this, SyncCoreConfigWithDb.init(this));

        Cronjobs.addCronjob(this, DeleteExpiredSessions.init(this, uniqueUserPoolIdsTenants));

        // starts removing old password reset tokens
        Cronjobs.addCronjob(this, DeleteExpiredPasswordResetTokens.init(this, uniqueUserPoolIdsTenants));

        // starts removing expired email verification tokens
        Cronjobs.addCronjob(this, DeleteExpiredEmailVerificationTokens.init(this, uniqueUserPoolIdsTenants));

        // removes passwordless devices with only expired codes
        Cronjobs.addCronjob(this, DeleteExpiredPasswordlessDevices.init(this, uniqueUserPoolIdsTenants));

        // removes expired TOTP used tokens
        Cronjobs.addCronjob(this, DeleteExpiredTotpTokens.init(this, uniqueUserPoolIdsTenants));

        // removes expired dashboard session
        Cronjobs.addCronjob(this, DeleteExpiredDashboardSessions.init(this, uniqueUserPoolIdsTenants));

        // starts Telemetry cronjob if the user has not disabled it
        if (!Config.getBaseConfig(this).isTelemetryDisabled()) {
            Cronjobs.addCronjob(this, Telemetry.init(this, uniqueUserPoolIdsTenants));
        }

        // starts DeleteExpiredAccessTokenSigningKeys cronjob if the access token signing keys can change
        Cronjobs.addCronjob(this, DeleteExpiredAccessTokenSigningKeys.init(this, uniqueUserPoolIdsTenants));

        // initializes ProcessBulkImportUsers cronjob to process bulk import users
        if(bulkMigrationCronEnabled) {
            Cronjobs.addCronjob(this, ProcessBulkImportUsers.init(this, uniqueUserPoolIdsTenants));
        }

        // Backfill reservation tables — self-skips when migration_mode is LEGACY
        Cronjobs.addCronjob(this, BackfillReservationTables.init(this, uniqueUserPoolIdsTenants));

        Cronjobs.addCronjob(this, CleanupOAuthSessionsAndChallenges.init(this, uniqueUserPoolIdsTenants));

        Cronjobs.addCronjob(this, CleanUpWebauthNExpiredDataCron.init(this, uniqueUserPoolIdsTenants));

        // pre-creates upcoming month partitions for the activity_log table and drops old ones
        Cronjobs.addCronjob(this, CleanupActivityLogPartitions.init(this, uniqueUserPoolIdsTenants));

        // derives user_last_active from the activity_log by periodically folding recent activity
        Cronjobs.addCronjob(this, RollupUserLastActive.init(this, uniqueUserPoolIdsTenants));

        // starts the DeadlockLogger if
        if (Config.getBaseConfig(this).isDeadlockLoggerEnabled()) {
            DeadlockLogger.getInstance().start();
        }
      
        Cronjobs.addCronjob(this, DeleteExpiredSAMLData.init(this, uniqueUserPoolIdsTenants));

        // this is to ensure tenantInfos are in sync for the new cron job as well
        MultitenancyHelper.getInstance(this).refreshCronjobs();

        // creates password hashing pool
        PasswordHashing.init(this);

        // start web server to accept incoming traffic
        Webserver.getInstance(this).start();

        // this is a sign to the controlling script that this process has started.

        createDotStartedFileForThisProcess();

        // NOTE: If the message below is changed, make sure to also change the corresponding check in the CLI program
        // for start command
        Logging.info(this, TenantIdentifier.BASE_TENANT, "Started SuperTokens on " + Config.getBaseConfig(this).

                getHost(this) + ":"
                + Config.getBaseConfig(this).

                getPort(this) + " with PID: " + ProcessHandle.current().

                pid(), true);

        if (ReadOnlyMode.isEnabled(this)) {
            // Logged at WARN as well, so that it is in the error log of a core that has been running for a while.
            Logging.warn(this, TenantIdentifier.BASE_TENANT, READ_ONLY_MODE_NOTICE);
            Logging.info(this, TenantIdentifier.BASE_TENANT, READ_ONLY_MODE_NOTICE, true);
        }
    }

    // A core in read-only mode creates nothing, so the keys session refresh signs with have to be in the database
    // already. They are read here, before the core serves anything, so that what is missing is said once and
    // clearly. These are the keys of sessions that use the dynamic signing key, which is what sessions created from
    // CDI 5.0 on do: the refresh token key and the access token signing key. Sessions that use a static key are
    // signed with a JWT signing key, which was there when they were created, so that one is not asked for here.
    // Each check only reads: in read-only mode the key loaders do not create keys.
    //
    // The database this core is configured with is what every session depends on that is not in an app on a
    // database of its own. When that one has no signing material, or cannot be read, the core refuses to start: a
    // retry answer on every refresh would only hide a core that is pointed at the wrong database. For an app on
    // another database the core starts all the same, because that database can be the one that is away while all
    // the others answer: until it can be read, session refresh for that app is answered with 503 and Retry-After
    // (see the key loaders in read-only mode, and WebserverAPI). One database must not keep the sessions of all
    // the others from being refreshed.
    private void assertReadOnlyModeHasItsSigningMaterial() {
        Set<AppIdentifier> apps = new LinkedHashSet<>();
        for (TenantConfig tenant : MultitenancyHelper.getInstance(this).getAllTenants()) {
            apps.add(tenant.tenantIdentifier.toAppIdentifier());
        }
        AppIdentifier ofTheCore = TenantIdentifier.BASE_TENANT.toAppIdentifier();
        for (AppIdentifier app : apps) {
            if (StorageLayer.isStorageStillInitialising(this, app)) {
                // Its caches are loaded by the job once that storage is initialised (see SigningKeys); a missing
                // key is told apart then, and refresh answers with a retry until then.
                continue;
            }
            String missing = null;
            Exception notRead = null;
            try {
                RefreshTokenKey.getInstance(app, this).refreshKey();
                // Fills both key caches of the app before this core serves anything, so that a request never goes
                // to the database for them.
                List<SigningKeys.KeyInfo> dynamicKeys = SigningKeys.getInstance(app, this).refreshFromStorage();
                if (dynamicKeys.isEmpty()) {
                    missing = "there is no access token signing key";
                }
            } catch (ReadOnlyModeException e) {
                // The read-only mode guards say what is missing.
                missing = e.getMessage();
            } catch (StorageQueryException | StorageTransactionLogicException | TenantOrAppNotFoundException |
                     UnsupportedJWTSigningAlgorithmException e) {
                notRead = e;
            }
            if (notRead != null) {
                String report = "Read-only mode: the signing material of app " + app.getAsPublicTenantIdentifier()
                        + " could not be read from its database, and a core in this mode may not create it. Start "
                        + "a read-write core on that database once, and see why it cannot be read from here.";
                if (app.equals(ofTheCore)) {
                    throw new QuitProgramException(report);
                }
                Logging.error(this, app.getAsPublicTenantIdentifier(), report + " This core starts all the same, " +
                        "and answers session refresh for that app with 503 until it can be read.", true, notRead);
                continue;
            }
            if (missing != null) {
                String report = "Read-only mode: this database is missing signing material that a core in this " +
                        "mode may not create, for app " + app.getAsPublicTenantIdentifier() + ": " + missing +
                        ". Start a read-write core on this database once to create it.";
                if (app.equals(ofTheCore)) {
                    throw new QuitProgramException(report);
                }
                Logging.error(this, app.getAsPublicTenantIdentifier(), report + " This core starts all the same, " +
                        "and answers session refresh for that app with 503 until the key is there.", true);
                continue;
            }
            try {
                if (ReadOnlyModeSigningKey.getInstance(app, this).refreshFromStorage() == null) {
                    // Static sessions can still refresh. The periodic reload will pick up a missing key.
                    Logging.warn(this, app.getAsPublicTenantIdentifier(),
                            "Read-only mode: this database has no read-only mode signing key for this app, so the "
                                    + "dynamic JWT refreshes get 503 until the key has been published. A "
                                    + "core that is not in read-only mode creates that key when it starts on this "
                                    + "database.");
                }
            } catch (StorageQueryException | StorageTransactionLogicException | TenantOrAppNotFoundException |
                     ReadOnlyModeException e) {
                Logging.error(this, app.getAsPublicTenantIdentifier(),
                        "Could not read the read-only mode signing key", false, e);
            }
        }
    }

    // Apps and tenants can be on a database of their own, at connection settings that are stored in the database
    // itself and not in this core's configuration. A core in read-only mode is pointed at a read replica through
    // its own configuration, which says nothing about those: it connects to each of them at the address stored for
    // it, which can be a primary. Whatever it connects to, its connections refuse writes (see the storage plugin),
    // so that is said here, and not made a reason not to start.
    private void warnAboutDatabasesReachedAsStored() {
        Set<TenantIdentifier> elsewhere = new LinkedHashSet<>();
        try {
            Storage ofTheCore = StorageLayer.getStorage(TenantIdentifier.BASE_TENANT, this);
            for (TenantConfig tenant : MultitenancyHelper.getInstance(this).getAllTenants()) {
                if (StorageLayer.getStorage(tenant.tenantIdentifier, this) != ofTheCore) {
                    elsewhere.add(tenant.tenantIdentifier);
                }
            }
        } catch (TenantOrAppNotFoundException e) {
            // The storages were loaded for every tenant just before (see loadStorageLayer).
            throw new QuitProgramException(e);
        }
        if (elsewhere.isEmpty()) {
            return;
        }
        Logging.warn(this, TenantIdentifier.BASE_TENANT, "Read-only mode: " + elsewhere.size() + " app(s) and "
                + "tenant(s) are on a database other than the one this core is configured with, at connection "
                + "settings that are stored in the database itself: " + elsewhere + ". This core connects to each "
                + "of them at the address stored for it, so for it to read from a replica there as well, that "
                + "address has to be one. Its connections refuse writes wherever they go.");
    }

    @TestOnly
    public void setForceInMemoryDB() {
        if (Main.isTesting) {
            // if we had the storage layer initialised from a previous test, we close it.
            StorageLayer.close();
            this.forceInMemoryDB = true;
        } else {
            throw new RuntimeException("Calling testing method in non-testing env");
        }
    }

    public boolean isForceInMemoryDB() {
        return this.forceInMemoryDB;
    }

    @TestOnly
    public void waitToInitStorageModule() {
        if (Main.isTesting) {
            // if we had the storage layer initialised from a previous test, we close it.
            StorageLayer.close();
            synchronized (waitToInitStorageModuleLock) {
                waitToInitStorageModule = true;
            }
        } else {
            throw new RuntimeException("Calling testing method in non-testing env");
        }
    }

    @TestOnly
    public void proceedWithInitingStorageModule() {
        if (Main.isTesting) {
            synchronized (waitToInitStorageModuleLock) {
                waitToInitStorageModule = false;
                waitToInitStorageModuleLock.notifyAll();
            }
        } else {
            throw new RuntimeException("Calling testing method in non-testing env");
        }
    }

    @TestOnly
    public void waitToEnableFeatureFlag() {
        if (Main.isTesting) {
            synchronized (waitToEnableFeatureFlagLock) {
                waitToEnableFeatureFlag = true;
            }
        } else {
            throw new RuntimeException("Calling testing method in non-testing env");
        }
    }

    @TestOnly
    public void proceedToEnableFeatureFlag() {
        if (Main.isTesting) {
            synchronized (waitToEnableFeatureFlagLock) {
                waitToEnableFeatureFlag = false;
                waitToEnableFeatureFlagLock.notifyAll();
            }
        } else {
            throw new RuntimeException("Calling testing method in non-testing env");
        }
    }

    private void createDotStartedFileForThisProcess() throws IOException {
        String startedDir = ".started";
        if (isTesting) {
            startedDir = ".started" + System.getProperty("org.gradle.test.worker", "");
        }
        CoreConfig config = Config.getBaseConfig(this);
        String fileLocation = CLIOptions.get(this).getTempDirLocation() == null ? CLIOptions.get(this).getInstallationPath() : CLIOptions.get(this).getTempDirLocation();
        String fileName = OperatingSystem.getOS() == OperatingSystem.OS.WINDOWS
                ? fileLocation + startedDir + "\\" + config.getHost(this) + "-"
                + config.getPort(this)
                : fileLocation + startedDir + "/" + config.getHost(this) + "-"
                + config.getPort(this);
        File dotStarted = new File(fileName);
        if (!dotStarted.exists()) {
            File parent = dotStarted.getParentFile();
            if (parent != null) {
                parent.mkdirs();
            }
            dotStarted.createNewFile();
        }
        boolean ignored = dotStarted.setWritable(true, false);
        this.startedFileName = fileName;
        try (BufferedWriter writer = new BufferedWriter(new FileWriter(dotStarted))) { // overwrite mode
            writer.write(ProcessHandle.current().pid() + "\n" + Config.getBaseConfig(this).getBasePath());
        }
    }

    private void removeDotStartedFileForThisProcess() {
        try {
            if (startedFileName != null) {
                Files.deleteIfExists(Paths.get(startedFileName));
            }
        } catch (Exception e) {
            Logging.error(this, TenantIdentifier.BASE_TENANT, "Error while removing .started file", false, e);
        }
    }

    public ResourceDistributor getResourceDistributor() {
        return resourceDistributor;
    }

    @TestOnly
    public void deleteAllInformationForTesting() throws Exception {
        assertIsTesting();
        try {
            StorageLayer.deleteAllInformation(this);
        } catch (StorageQueryException e) {
            throw new Exception(e);
        }
    }

    @TestOnly
    public void killForTestingAndWaitForShutdown() throws InterruptedException {
        // Do not kill for now
         assertIsTesting();
         wakeUpMainThreadToShutdown();
         mainThread.join(60_000); // 60s timeout to prevent infinite hang
         if (mainThread.isAlive()) {
             System.err.println("[TEST] WARNING: Main thread did not shut down within 60s, interrupting...");
             mainThread.interrupt();
             mainThread.join(5_000); // Give it 5 more seconds after interrupt
         }
    }

    // must not throw any error
    // must wait for everything to finish and only then exit
    private void stopApp() {
        try {
            // We do this first because it was initialized first.
            // so if something else fails below due to config not initialized,
            // then at least this will be cleared.
            if (this.shutdownHook != null) {
                try {
                    Runtime.getRuntime().removeShutdownHook(this.shutdownHook);
                } catch (IllegalStateException e) {
                    // we are shutting down already.. so doesn't matter
                }
            }

            // Note that logging may throw an error if the config
            // was not loaded due to an error in config. But this is OK
            // since we load config before loading anything else
            // below this, and this whole block is surrounded in a
            // try / catch.
            Logging.info(this, TenantIdentifier.BASE_TENANT, "Stopping SuperTokens...", true);
            Webserver.getInstance(this).stop();
            Cronjobs.shutdownAndAwaitTermination(this);
            CacheInvalidation.shutdown(this);
            StorageLayer.close(this);
            removeDotStartedFileForThisProcess();
            Logging.stopLogging(this);
            TelemetryProvider.closeTelemetry(this);
            // uncomment this when you want to confirm that processes are actually shut.
            // printRunningThreadNames();

        } catch (Throwable ignored) {

        }
    }

    @SuppressWarnings("unused")
    private void printRunningThreadNames() throws InterruptedException {
        assertIsTesting();
        Thread.sleep(8000);
        Thread[] subThreads = new Thread[Thread.activeCount()];
        Thread.enumerate(subThreads);
        for (Thread t : subThreads) {
            if (t != null && !t.getName().equals(this.mainThread.getName()) && !t.getName().equals("main")) {
                System.out.println(t.getName());
            }
        }
    }

    public long getProcessStartTime() {
        return PROCESS_START_TIME;
    }

    public Thread getMainThread() {
        return mainThread;
    }

    public String getProcessId() {
        return processId;
    }

    public void wakeUpMainThreadToShutdown() {
        synchronized (mainThreadWakeUpMonitor) {
            if (!mainThreadWokenUpToShutdown) {
                mainThreadWokenUpToShutdown = true;
                mainThreadWakeUpMonitor.notifyAll();
            }
        }
    }

    private void putMainThreadToSleep() {
        if (Thread.currentThread() != mainThread) {
            return;
        }
        synchronized (mainThreadWakeUpMonitor) {
            while (!mainThreadWokenUpToShutdown) {
                try {
                    mainThreadWakeUpMonitor.wait();
                } catch (InterruptedException ignored) {
                }
            }
        }
    }

    private void handleKillSignalForWhenItHappens() {
        shutdownHook = new Thread(() -> {
            wakeUpMainThreadToShutdown();
            synchronized (shutdownHookLock) {
                while (!programEnded) {
                    try {
                        shutdownHookLock.wait();
                    } catch (InterruptedException e) {
                    }
                }
            }
        });
        Runtime.getRuntime().addShutdownHook(shutdownHook);
    }

    // TODO: figure out some other way to solve this problem. It is used to not show
    // illegal access warning in Tomcat
    private void suppressIllegalAccessWarning() {
        try {
            Field theUnsafe = Unsafe.class.getDeclaredField("theUnsafe");
            theUnsafe.setAccessible(true);
            Unsafe u = (Unsafe) theUnsafe.get(null);

            Class<?> cls = Class.forName("jdk.internal.module.IllegalAccessLogger");
            Field logger = cls.getDeclaredField("logger");
            u.putObjectVolatile(cls, u.staticFieldOffset(logger), null);
        } catch (Exception ignored) {
        }
    }

}
