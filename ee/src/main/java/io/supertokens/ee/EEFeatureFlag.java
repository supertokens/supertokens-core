package io.supertokens.ee;

import com.auth0.jwt.JWT;
import com.auth0.jwt.JWTVerifier;
import com.auth0.jwt.algorithms.Algorithm;
import com.auth0.jwt.exceptions.JWTVerificationException;
import com.auth0.jwt.interfaces.DecodedJWT;
import com.auth0.jwt.interfaces.RSAKeyProvider;
import com.google.gson.JsonArray;
import com.google.gson.JsonObject;
import com.google.gson.JsonParser;
import com.google.gson.JsonPrimitive;
import io.supertokens.authRecipe.ApproximateUserCount;
import io.supertokens.Main;
import io.supertokens.ProcessState;
import io.supertokens.cacheInvalidation.CacheInvalidation;
import io.supertokens.cronjobs.Cronjobs;
import io.supertokens.cronjobs.telemetry.Telemetry;
import io.supertokens.ee.cronjobs.EELicenseCheck;
import io.supertokens.featureflag.EE_FEATURES;
import io.supertokens.featureflag.FeatureFlag;
import io.supertokens.featureflag.exceptions.InvalidLicenseKeyException;
import io.supertokens.featureflag.exceptions.NoLicenseKeyFoundException;
import io.supertokens.httpRequest.HttpRequest;
import io.supertokens.httpRequest.HttpResponseException;
import io.supertokens.multitenancy.Multitenancy;
import io.supertokens.output.Logging;
import io.supertokens.pluginInterface.*;
import io.supertokens.pluginInterface.auditlog.ActivityLogSQLStorage;
import io.supertokens.pluginInterface.auditlog.AuditedResult;
import io.supertokens.pluginInterface.authRecipe.AuthRecipeStorage;
import io.supertokens.pluginInterface.dashboard.sqlStorage.DashboardSQLStorage;
import io.supertokens.pluginInterface.exceptions.StorageQueryException;
import io.supertokens.pluginInterface.exceptions.StorageTransactionLogicException;
import io.supertokens.pluginInterface.multitenancy.AppIdentifier;
import io.supertokens.pluginInterface.multitenancy.TenantConfig;
import io.supertokens.pluginInterface.multitenancy.TenantIdentifier;
import io.supertokens.pluginInterface.multitenancy.ThirdPartyConfig;
import io.supertokens.pluginInterface.multitenancy.exceptions.TenantOrAppNotFoundException;
import io.supertokens.pluginInterface.oauth.OAuthStorage;
import io.supertokens.pluginInterface.saml.SAMLStorage;
import io.supertokens.pluginInterface.session.sqlStorage.SessionSQLStorage;
import io.supertokens.pluginInterface.sqlStorage.SQLStorage;
import io.supertokens.storageLayer.StorageLayer;
import io.supertokens.utils.Utils;
import io.supertokens.version.Version;
import org.jetbrains.annotations.TestOnly;

import java.io.IOException;
import java.util.Map;
import java.math.BigInteger;
import java.security.KeyFactory;
import java.security.NoSuchAlgorithmException;
import java.security.interfaces.RSAPrivateKey;
import java.security.interfaces.RSAPublicKey;
import java.security.spec.InvalidKeySpecException;
import java.security.spec.RSAPublicKeySpec;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Base64;
import java.util.List;

public class EEFeatureFlag implements io.supertokens.featureflag.EEFeatureFlagInterface {
    public static final int INTERVAL_BETWEEN_SERVER_SYNC = 3600 * 24; // 1 day (in seconds).
    private static final long INTERVAL_BETWEEN_DB_READS = (long) 1000 * 3600 * 4; // 4 hour (in millis).
    public static final String REQUEST_ID = "licensecheck";

    public static final String FEATURE_FLAG_KEY_IN_DB = "FEATURE_FLAG";
    public static final String LICENSE_KEY_IN_DB = "LICENSE_KEY";

    private static List<JsonObject> licenseCheckRequests = new ArrayList<>();

    private static final String[] ENTERPRISE_THIRD_PARTY_IDS = new String[]{
            "google-workspaces",
            "okta",
            "active-directory",
            "boxy-saml",
    };

    private static final String JWT_PUBLIC_KEY_N = "yDzeKQFJMtc4" +
            "-Z4BkLvlHVTEW8DEu31onyslJ2fg48hWYlesBkb2UTLT2t7dZw9CCmqtuyYxxHIQ3iy" +
            "-TkEMKroZzQjnMNmapKNQ8H6bx5h5nGnp_xmHSF" +
            "-4ajF5XWrdVaXi2PDY6cd9LdXNRW6AC6WeXew47Ou_xJt9HSY24bpMVFa2_YwTJVwu0Wq6smu0XaHsd2Q2fDKB_Q05hYCat4FZni897en9j3qwJyU0ajE7wUWADySlKIXwnmWKG85Bh7ZhyXHRjnHskylGOCDBUao-3FObTHpD99sKxpxDKbKy_RB6n_5P_plN_gX0d-X5i1otKiyKoNKc2rSSzDOOaw";
    private static final String JWT_PUBLIC_KEY_E = "AQAB";

    // the license key in the db will be set to this if we are explicitly removing
    // it because we do not have a remove key value function in the storage yet, and this
    // works well enough anyway.
    private static final String LICENSE_KEY_IN_DB_NOT_PRESENT_VALUE = "NOT_PRESENT";

    // Starts as FALSE ("no license key confirmed present yet") rather than null: the boot-time
    // constructor sync that used to set this on startup now runs on the EELicenseCheck cron shortly
    // after boot, so this can be read before the first sync. FALSE (not null) keeps getIsLicenseKeyPresent()
    // from NPE-ing on auto-unboxing and matches the value the old boot sync produced for a key-less core.
    private Boolean isLicenseKeyPresent = Boolean.FALSE;

    // The cache of the enabled features. All three are read and written under enabledFeaturesCacheLock, which is
    // never held during a database call. The generation changes whenever the cache is invalidated or this instance
    // saves new features: a database read that started before that must not put its (older) result into the cache.
    private final Object enabledFeaturesCacheLock = new Object();
    private long enabledFeaturesValueReadFromDbTime = -1;
    private EE_FEATURES[] enabledFeaturesFromDb = null;
    private long enabledFeaturesCacheGeneration = 0;

    private Main main;

    private AppIdentifier appIdentifier;

    @Override
    @TestOnly
    public void updateEnabledFeaturesValueReadFromDbTime(long newTime) {
        synchronized (enabledFeaturesCacheLock) {
            this.enabledFeaturesCacheGeneration++;
            this.enabledFeaturesValueReadFromDbTime = newTime;
        }
    }

    @Override
    public void constructor(Main main, AppIdentifier appIdentifier) {
        this.main = main;
        this.appIdentifier = appIdentifier;

        // EELicenseCheck.init does not create a new CronTask each time, it creates for the first time and
        // returns the same instance from there on.
        Cronjobs.addCronjob(main, EELicenseCheck.init(main, StorageLayer.getTenantsWithUniqueUserPoolId(main)));

        // No license sync here on purpose. syncFeatureFlagWithLicenseKey() does synchronous DB stats
        // queries + an HTTPS call to api.supertokens.com; running it in this constructor meant it ran on
        // the boot thread (before the webserver was up) and under the global resource-distributor lock on
        // every tenant/app reload. The EELicenseCheck cron performs the initial sync shortly after boot
        // (jittered initial delay) and daily thereafter. Feature gating is unaffected in the meantime:
        // enabled features remain available from the DB-persisted value of the last successful sync
        // (getEnabledEEFeaturesFromDbOrCache), and PUT /ee/license still syncs inline. The one observable
        // difference is timing of the paid-usage stats report that verifyLicenseKey sends: an app created
        // or updated at runtime is only added to this cron's tenant list here, so its first stats report
        // happens on the next cron tick instead of immediately in the (now removed) constructor sync.
    }

    @Override
    public EE_FEATURES[] getEnabledFeatures() throws StorageQueryException, TenantOrAppNotFoundException {
        return this.getEnabledEEFeaturesFromDbOrCache();
    }

    @Override
    public void removeLicenseKeyAndSyncFeatures()
            throws HttpResponseException, IOException, StorageQueryException, TenantOrAppNotFoundException {
        this.removeLicenseKeyFromDb();
        try {
            this.syncFeatureFlagWithLicenseKey();
        } catch (InvalidLicenseKeyException ignored) {
            // should never come here, because we are removing the license key.
        }
    }

    @Override
    public void setLicenseKeyAndSyncFeatures(String key)
            throws HttpResponseException, IOException, StorageQueryException, InvalidLicenseKeyException,
            TenantOrAppNotFoundException {
        // if the key is not valid, we will not affect the current running of things.
        // This would cause 2 calls to the supertokens server if the key is opaque, but that's OK.
        verifyLicenseKey(key);
        this.setLicenseKeyInDb(key);
        this.syncFeatureFlagWithLicenseKey();
    }

    @Override
    public void syncFeatureFlagWithLicenseKey()
            throws HttpResponseException, IOException, StorageQueryException, InvalidLicenseKeyException,
            TenantOrAppNotFoundException {
        Logging.debug(main, appIdentifier.getAsPublicTenantIdentifier(), "Syncing feature flag with license key");
        String licenseKey;
        try {
            licenseKey = this.getLicenseKeyFromDb();
            this.isLicenseKeyPresent = true;
        } catch (NoLicenseKeyFoundException ex) {
            try {
                licenseKey = this.getRootLicenseKeyFromDb();
                verifyLicenseKey(licenseKey); // also sends paid user stats for the app
            } catch (NoLicenseKeyFoundException | InvalidLicenseKeyException ex2) {
                // follow through below
            }
            this.isLicenseKeyPresent = false;
            this.setEnabledEEFeaturesInDb(new EE_FEATURES[]{});
            return;
        }
        try {
            this.setEnabledEEFeaturesInDb(verifyLicenseKey(licenseKey));
        } catch (InvalidLicenseKeyException e) {
            this.removeLicenseKeyAndSyncFeatures();
            throw e;
        }
    }

    @Override
    @TestOnly
    public Boolean getIsLicenseKeyPresent() {
        return isLicenseKeyPresent;
    }

    private JsonObject getDashboardLoginStats() throws TenantOrAppNotFoundException, StorageQueryException {
        JsonObject stats = new JsonObject();
        int userCount = ((DashboardSQLStorage) StorageLayer.getStorage(this.appIdentifier.getAsPublicTenantIdentifier(),
                main))
                .getAllDashboardUsers(this.appIdentifier).length;
        stats.addProperty("user_count", userCount);
        return stats;
    }

    private boolean isEnterpriseThirdPartyId(String thirdPartyId) {
        for (String enterpriseThirdPartyId : ENTERPRISE_THIRD_PARTY_IDS) {
            if (thirdPartyId.startsWith(enterpriseThirdPartyId)) {
                return true;
            }
        }
        return false;
    }

    private JsonObject getMFAStats() throws StorageQueryException, TenantOrAppNotFoundException {
        // TODO: Active users are present only on public tenant and MFA users may be
        // present on different storages
        JsonObject result = new JsonObject();

        // Commenting out these stats for now as they are very CPU intensive and reduces the performance
        // of other API calls while this is running.
        // Also, we are not currently using these stats.

        // Storage[] storages = StorageLayer.getStoragesForApp(main, this.appIdentifier);

        // int totalUserCountWithMoreThanOneLoginMethod = 0;
        // int[] maus = new int[31];

        // long now = System.currentTimeMillis();

        // for (Storage storage : storages) {
        //     totalUserCountWithMoreThanOneLoginMethod += ((AuthRecipeStorage) storage)
        //             .getUsersCountWithMoreThanOneLoginMethodOrTOTPEnabled(this.appIdentifier);

        //     for (int i = 1; i <= 31; i++) {
        //         long timestamp = now - (i * 24 * 60 * 60 * 1000L);

        //         // `maus[i-1]` since i starts from 1
        //         maus[i - 1] += ((ActiveUsersStorage) storage)
        //                 .countUsersThatHaveMoreThanOneLoginMethodOrTOTPEnabledAndActiveSince(appIdentifier, timestamp);
        //     }
        // }

        // result.addProperty("totalUserCountWithMoreThanOneLoginMethodOrTOTPEnabled",
        //         totalUserCountWithMoreThanOneLoginMethod);
        // result.add("mauWithMoreThanOneLoginMethodOrTOTPEnabled", new Gson().toJsonTree(maus));
        return result;
    }

    private JsonObject getMultiTenancyStats()
            throws TenantOrAppNotFoundException, StorageQueryException {
        JsonObject stats = new JsonObject();

        stats.addProperty("connectionUriDomain", this.appIdentifier.getConnectionUriDomain());
        stats.addProperty("appId", this.appIdentifier.getAppId());

        JsonArray tenantStats = new JsonArray();

        TenantConfig[] tenantConfigs = Multitenancy.getAllTenantsForApp(this.appIdentifier, main);
        // From the user-count pipeline: each tenant's full count, shared by every core through the database, plus
        // the lifecycle events since it. Fetched for all tenants at once, so missing counts run concurrently and
        // every tenant is served from one event read.
        List<TenantIdentifier> tenantIdentifiers = new ArrayList<>();
        for (TenantConfig tenantConfig : tenantConfigs) {
            tenantIdentifiers.add(tenantConfig.tenantIdentifier);
        }
        Map<String, ApproximateUserCount.ApproximateCountResult> usersCounts = ApproximateUserCount
                .getInstance(main, this.appIdentifier).serveTenants(main, tenantIdentifiers);
        for (TenantConfig tenantConfig : tenantConfigs) {
            JsonObject tenantStat = new JsonObject();
            tenantStat.addProperty("tenantId", tenantConfig.tenantIdentifier.getTenantId());

            {
                Storage storage = StorageLayer.getStorage(tenantConfig.tenantIdentifier, main);
                long usersCount = usersCounts.get(tenantConfig.tenantIdentifier.getTenantId()).count;
                boolean hasUsersOrSessions = (usersCount > 0);
                hasUsersOrSessions = hasUsersOrSessions ||
                        ((SessionSQLStorage) storage).getNumberOfSessions(tenantConfig.tenantIdentifier) > 0;
                tenantStat.addProperty("usersCount", usersCount);
                tenantStat.addProperty("hasUsersOrSessions", hasUsersOrSessions);
                if (tenantConfig.firstFactors != null) {
                    JsonArray firstFactors = new JsonArray();
                    for (String firstFactor : tenantConfig.firstFactors) {
                        firstFactors.add(new JsonPrimitive(firstFactor));
                    }
                    tenantStat.add("firstFactors", firstFactors);
                }

                if (tenantConfig.requiredSecondaryFactors != null) {
                    JsonArray requiredSecondaryFactors = new JsonArray();
                    for (String requiredSecondaryFactor : tenantConfig.requiredSecondaryFactors) {
                        requiredSecondaryFactors.add(new JsonPrimitive(requiredSecondaryFactor));
                    }
                    tenantStat.add("requiredSecondaryFactors", requiredSecondaryFactors);
                }

                try {
                    tenantStat.addProperty("userPoolId", Utils.hashSHA256(storage.getUserPoolId()));
                } catch (NoSuchAlgorithmException e) {
                    throw new RuntimeException(e); // should not come here
                }
            }
            {
                boolean hasEnterpriseLogin = false;
                if (tenantConfig.thirdPartyConfig.providers != null) {
                    for (ThirdPartyConfig.Provider provider : tenantConfig.thirdPartyConfig.providers) {
                        if (isEnterpriseThirdPartyId(provider.thirdPartyId)) {
                            hasEnterpriseLogin = true;
                            break;
                        }
                    }
                }

                tenantStat.addProperty("hasEnterpriseLogin", hasEnterpriseLogin);
            }

            tenantStats.add(tenantStat);
        }

        stats.add("tenants", tenantStats);

        return stats;
    }

    private JsonObject getAccountLinkingStats() throws StorageQueryException, TenantOrAppNotFoundException {
        JsonObject result = new JsonObject();
        Storage[] storages = StorageLayer.getStoragesForApp(main, this.appIdentifier);
        boolean usesAccountLinking = false;

        for (Storage storage : storages) {
            if (((AuthRecipeStorage) storage).checkIfUsesAccountLinking(this.appIdentifier)) {
                usesAccountLinking = true;
                break;
            }
        }

        result.addProperty("usesAccountLinking", usesAccountLinking);

        // Commenting out these stats for now as they are very CPU intensive and reduces the performance
        // of other API calls while this is running.
        // Also, we are not currently using these stats.
        
        // if (!usesAccountLinking) {
        //     result.addProperty("totalUserCountWithMoreThanOneLoginMethod", 0);
        //     JsonArray mauArray = new JsonArray();
        //     for (int i = 0; i < 31; i++) {
        //         mauArray.add(new JsonPrimitive(0));
        //     }
        //     result.add("mauWithMoreThanOneLoginMethod", mauArray);
        //     return result;
        // }

        // int totalUserCountWithMoreThanOneLoginMethod = 0;
        // int[] maus = new int[31];

        // long now = System.currentTimeMillis();

        // for (Storage storage : storages) {
        //     totalUserCountWithMoreThanOneLoginMethod += ((AuthRecipeStorage) storage).getUsersCountWithMoreThanOneLoginMethod(
        //             this.appIdentifier);

        //     for (int i = 1; i <= 31; i++) {
        //         long timestamp = now - (i * 24 * 60 * 60 * 1000L);

        //         // `maus[i-1]` because i starts from 1
        //         maus[i - 1] += ((ActiveUsersStorage) storage).countUsersThatHaveMoreThanOneLoginMethodAndActiveSince(
        //                 appIdentifier, timestamp);
        //     }
        // }

        // result.addProperty("totalUserCountWithMoreThanOneLoginMethod", totalUserCountWithMoreThanOneLoginMethod);
        // result.add("mauWithMoreThanOneLoginMethod", new Gson().toJsonTree(maus));
        return result;
    }

    private JsonObject getOAuthStats() throws StorageQueryException, TenantOrAppNotFoundException {
        JsonObject result = new JsonObject();

        OAuthStorage oAuthStorage = StorageUtils.getOAuthStorage(StorageLayer.getStorage(
            this.appIdentifier.getAsPublicTenantIdentifier(), main));
        
        result.addProperty("totalNumberOfClients", oAuthStorage.countTotalNumberOfOAuthClients(appIdentifier));
        result.addProperty("numberOfClientCredentialsOnlyClients", oAuthStorage.countTotalNumberOfClientCredentialsOnlyOAuthClients(appIdentifier));
        result.addProperty("numberOfM2MTokensAlive", oAuthStorage.countTotalNumberOfOAuthM2MTokensAlive(appIdentifier));

        long now = System.currentTimeMillis();
        JsonArray tokensCreatedArray = new JsonArray();
        for (int i = 1; i <= 31; i++) {
            long timestamp = now - (i * 24 * 60 * 60 * 1000L);
            int numberOfTokensCreated = oAuthStorage.countTotalNumberOfOAuthM2MTokensCreatedSince(this.appIdentifier, timestamp);
            tokensCreatedArray.add(new JsonPrimitive(numberOfTokensCreated));
        }
        result.add("numberOfM2MTokensCreated", tokensCreatedArray);

        return result;
    }

    private JsonArray getMAUs() throws StorageQueryException, TenantOrAppNotFoundException {
        JsonArray mauArr = new JsonArray();
        long now = System.currentTimeMillis();

        ActiveUsersStorage activeUsersStorage = (ActiveUsersStorage) StorageLayer.getStorage(
                this.appIdentifier.getAsPublicTenantIdentifier(), main);

        // One bucketed query for the whole series instead of 31 separate COUNT(*)s, each of which
        // scanned the app's entire user_last_active set.
        long oldestTimestamp = now - (31L * 24 * 60 * 60 * 1000L);
        Map<Integer, Integer> usersByDaysAgo = activeUsersStorage.countUsersActiveSinceGroupedByDay(
                this.appIdentifier, oldestTimestamp, now);

        // maus[i] == users active since (now - (i+1) days) == running total of buckets 0..i
        int runningTotal = 0;
        for (int day = 0; day < 31; day++) {
            runningTotal += usersByDaysAgo.getOrDefault(day, 0);
            mauArr.add(new JsonPrimitive(runningTotal));
        }
        return mauArr;
    }

    private JsonObject getSAMLStats() throws TenantOrAppNotFoundException, StorageQueryException {
        JsonObject stats = new JsonObject();

        stats.addProperty("connectionUriDomain", this.appIdentifier.getConnectionUriDomain());
        stats.addProperty("appId", this.appIdentifier.getAppId());

        JsonArray tenantStats = new JsonArray();

        TenantConfig[] tenantConfigs = Multitenancy.getAllTenantsForApp(this.appIdentifier, main);
        for (TenantConfig tenantConfig : tenantConfigs) {
            JsonObject tenantStat = new JsonObject();
            tenantStat.addProperty("tenantId", tenantConfig.tenantIdentifier.getTenantId());

            {
                Storage storage = StorageLayer.getStorage(tenantConfig.tenantIdentifier, main);
                SAMLStorage samlStorage = StorageUtils.getSAMLStorage(storage);

                JsonObject stat = new JsonObject();
                stat.addProperty("numberOfSAMLClients", samlStorage.countSAMLClients(tenantConfig.tenantIdentifier));
                // was: stat.add(tenantId, stat) - added the object to itself (serialization recursion
                // hazard) and tenantStat was never appended, so "tenants" was always empty.
                tenantStat.add(tenantConfig.tenantIdentifier.getTenantId(), stat);
            }

            tenantStats.add(tenantStat);
        }

        stats.add("tenants", tenantStats);

        return stats;
    }

    @Override
    public JsonObject getPaidFeatureStats() throws StorageQueryException, TenantOrAppNotFoundException {
        JsonObject usageStats = new JsonObject();

        if (StorageLayer.getStorage(this.appIdentifier.getAsPublicTenantIdentifier(), main).getType() !=
                STORAGE_TYPE.SQL) {
            return usageStats;
        }

        EE_FEATURES[] features = getEnabledEEFeaturesFromDbOrCache();

        if (!this.appIdentifier.equals(new AppIdentifier(null, null)) && !Arrays.asList(features)
                .contains(EE_FEATURES.MULTI_TENANCY)) { // Check for multitenancy on the base app
            EE_FEATURES[] baseFeatures = FeatureFlag.getInstance(main, new AppIdentifier(null, null))
                    .getEnabledFeatures();
            for (EE_FEATURES feature : baseFeatures) {
                if (feature == EE_FEATURES.MULTI_TENANCY) {
                    features = Arrays.copyOf(features, features.length + 1);
                    features[features.length - 1] = EE_FEATURES.MULTI_TENANCY;
                }
            }
        }

        for (EE_FEATURES feature : features) {
            if (feature == EE_FEATURES.DASHBOARD_LOGIN) {
                usageStats.add(EE_FEATURES.DASHBOARD_LOGIN.toString(), getDashboardLoginStats());
            }

            if (feature == EE_FEATURES.MFA) {
                usageStats.add(EE_FEATURES.MFA.toString(), getMFAStats());
            }

            if (feature == EE_FEATURES.MULTI_TENANCY) {
                usageStats.add(EE_FEATURES.MULTI_TENANCY.toString(), getMultiTenancyStats());
            }

            if (feature == EE_FEATURES.ACCOUNT_LINKING) {
                usageStats.add(EE_FEATURES.ACCOUNT_LINKING.toString(), getAccountLinkingStats());
            }

            if (feature == EE_FEATURES.SECURITY) {
                usageStats.add(EE_FEATURES.SECURITY.toString(), new JsonObject());
            }

            if (feature == EE_FEATURES.OAUTH) {
                usageStats.add(EE_FEATURES.OAUTH.toString(), getOAuthStats());
            }

            if (feature == EE_FEATURES.SAML) {
                usageStats.add(EE_FEATURES.SAML.toString(), getSAMLStats());
            }
        }

        usageStats.add("maus", getMAUs());

        return usageStats;
    }

    private EE_FEATURES[] verifyLicenseKey(String licenseKey)
            throws StorageQueryException, InvalidLicenseKeyException, HttpResponseException, IOException,
            TenantOrAppNotFoundException {
        if (doesLicenseKeyRequireServerQuery(licenseKey)) {
            return doServerCall(licenseKey);
        } else {
            return decodeLicenseKeyToGetFeatures(licenseKey);
        }
    }

    private boolean doesLicenseKeyRequireServerQuery(String licenseKey) {
        return licenseKey.split("\\.").length != 3;
    }

    private EE_FEATURES[] decodeLicenseKeyToGetFeatures(String licenseKey) throws InvalidLicenseKeyException {
        Logging.debug(main, appIdentifier.getAsPublicTenantIdentifier(), "Decoding JWT license key");
        try {
            BigInteger modulus = new BigInteger(1, Base64.getUrlDecoder().decode(JWT_PUBLIC_KEY_N));
            BigInteger exponent = new BigInteger(1, Base64.getUrlDecoder().decode(JWT_PUBLIC_KEY_E));

            RSAPublicKey publicKey = (RSAPublicKey) KeyFactory.getInstance("RSA")
                    .generatePublic(new RSAPublicKeySpec(modulus, exponent));
            Algorithm verificationAlgorithm = Algorithm.RSA256(new RSAKeyProvider() {
                @Override
                public RSAPublicKey getPublicKeyById(String keyId) {
                    return publicKey;
                }

                @Override
                public RSAPrivateKey getPrivateKey() {
                    return null;
                }

                @Override
                public String getPrivateKeyId() {
                    return null;
                }
            });

            JWTVerifier verifier = JWT.require(verificationAlgorithm).ignoreIssuedAt().build();
            DecodedJWT decoded = verifier.verify(licenseKey);
            String[] enabledFeaturesFromClaim = decoded.getClaim("enabledFeatures").asArray(String.class);
            List<EE_FEATURES> enabledFeatures = new ArrayList<>();
            Arrays.stream(enabledFeaturesFromClaim).forEach(featureStr -> {
                EE_FEATURES feature = EE_FEATURES.getEnumFromString(featureStr);
                if (feature != null) { // this check cause maybe the core is of an older version
                    enabledFeatures.add(feature);
                }
            });
            return enabledFeatures.toArray(EE_FEATURES[]::new);
        } catch (JWTVerificationException e) {
            ProcessState.getInstance(main).addState(ProcessState.PROCESS_STATE.INVALID_LICENSE_KEY, null);
            Logging.debug(main, appIdentifier.getAsPublicTenantIdentifier(), "Invalid license key: " + licenseKey);
            Logging.error(main, appIdentifier.getAsPublicTenantIdentifier(), "Invalid license key", false, e);
            throw new InvalidLicenseKeyException(e);
        } catch (InvalidKeySpecException | NoSuchAlgorithmException e) {
            // should never come here...
            throw new RuntimeException(e);
        }
    }

    private EE_FEATURES[] doServerCall(String licenseKey)
            throws StorageQueryException, HttpResponseException, IOException, InvalidLicenseKeyException,
            TenantOrAppNotFoundException {
        try {
            Logging.debug(main, appIdentifier.getAsPublicTenantIdentifier(),
                    "Making API call to server with licenseKey: " + licenseKey);
            JsonObject json = new JsonObject();
            KeyValueInfo info = Telemetry.getTelemetryId(main, this.appIdentifier);
            String telemetryId = info == null ? null : info.value;
            if (telemetryId != null) {
                // this can be null if we are using in mem db right now.
                json.addProperty("telemetryId", telemetryId);
            }
            json.addProperty("licenseKey", licenseKey);
            json.addProperty("superTokensVersion", Version.getVersion(main).getCoreVersion());
            json.add("paidFeatureUsageStats", this.getPaidFeatureStats());
            if (Main.isTesting) {
                licenseCheckRequests.add(json);
            }
            ProcessState.getInstance(main)
                    .addState(ProcessState.PROCESS_STATE.LICENSE_KEY_CHECK_NETWORK_CALL, null, json);
            JsonObject licenseCheckResponse = HttpRequest.sendJsonPOSTRequest(this.main, REQUEST_ID,
                    "https://api.supertokens.com/0/st/license/check",
                    json, 10000, 10000, 0);
            if (licenseCheckResponse.get("status").getAsString().equalsIgnoreCase("OK")) {
                Logging.debug(main, appIdentifier.getAsPublicTenantIdentifier(), "API returned OK");
                JsonArray enabledFeaturesJSON = licenseCheckResponse.getAsJsonArray("enabledFeatures");
                List<EE_FEATURES> enabledFeatures = new ArrayList<>();
                enabledFeaturesJSON.forEach(jsonElement -> {
                    EE_FEATURES feature = EE_FEATURES.getEnumFromString(jsonElement.getAsString());
                    if (feature != null) { // this check cause maybe the core is of an older version
                        enabledFeatures.add(feature);
                    }
                });
                return enabledFeatures.toArray(EE_FEATURES[]::new);
            } else if (licenseCheckResponse.get("status").getAsString().equalsIgnoreCase("INVALID_LICENSE_KEY")) {
                //Logging.debug(main, appIdentifier.getAsPublicTenantIdentifier(), "Invalid license key: " +
                // licenseKey);
                ProcessState.getInstance(main).addState(ProcessState.PROCESS_STATE.INVALID_LICENSE_KEY, null);
                throw new InvalidLicenseKeyException();
            }
            throw new RuntimeException("Should never come here");
        } catch (HttpResponseException | IOException e) {
            ProcessState.getInstance(main)
                    .addState(ProcessState.PROCESS_STATE.SERVER_ERROR_DURING_LICENSE_KEY_CHECK_FAIL, e);
            throw e;
        }
    }

    private void setEnabledEEFeaturesInDb(EE_FEATURES[] features)
            throws StorageQueryException, TenantOrAppNotFoundException {
        JsonArray json = new JsonArray();
        Arrays.stream(features).forEach(ee_features -> json.add(new JsonPrimitive(ee_features.toString())));
        //Logging.debug(main, appIdentifier.getAsPublicTenantIdentifier(),
        //      "Saving new feature flag in database: " + json);
        Storage storage = StorageLayer.getStorage(this.appIdentifier.getAsPublicTenantIdentifier(), main);
        KeyValueInfo value = new KeyValueInfo(json.toString());
        if (storage instanceof SQLStorage sqlStorage && storage instanceof ActivityLogSQLStorage) {
            // the other core instances sharing this database hear of the change once it commits
            try {
                ((ActivityLogSQLStorage) sqlStorage).startAuditedTransaction(this.appIdentifier, con -> {
                    try {
                        // the license check writes the features of every app daily and after each start; only a
                        // change is written and announced, so the other instances don't reload for nothing
                        KeyValueInfo stored = sqlStorage.getKeyValue_Transaction(
                                this.appIdentifier.getAsPublicTenantIdentifier(), con, FEATURE_FLAG_KEY_IN_DB);
                        if (stored != null && value.value.equals(stored.value)) {
                            return AuditedResult.withoutAudit(null, "nothing is written: the enabled features "
                                    + "stored for the app are already these.");
                        }
                        sqlStorage.setKeyValue_Transaction(this.appIdentifier.getAsPublicTenantIdentifier(), con,
                                FEATURE_FLAG_KEY_IN_DB, value);
                    } catch (TenantOrAppNotFoundException e) {
                        // wrapped so that every storage hands it back unchanged (the in-memory one turns a
                        // TenantOrAppNotFoundException that escapes a transaction into a StorageQueryException)
                        throw new StorageTransactionLogicException(e);
                    }
                    CacheInvalidation.publishFeatureFlagChange_Transaction(main, sqlStorage, con, this.appIdentifier);
                    return AuditedResult.withoutAudit(null, "the enabled features follow the license and are not an "
                            + "audit event; the transaction carries the message telling the other core instances to "
                            + "reload them.");
                });
            } catch (StorageTransactionLogicException e) {
                if (e.actualException instanceof TenantOrAppNotFoundException) {
                    throw (TenantOrAppNotFoundException) e.actualException;
                }
                throw new StorageQueryException(e.actualException);
            }
        } else {
            storage.setKeyValue(this.appIdentifier.getAsPublicTenantIdentifier(), FEATURE_FLAG_KEY_IN_DB, value);
        }
        synchronized (enabledFeaturesCacheLock) {
            this.enabledFeaturesCacheGeneration++;
            this.enabledFeaturesValueReadFromDbTime = System.currentTimeMillis();
            this.enabledFeaturesFromDb = features;
        }
    }

    private EE_FEATURES[] getEnabledEEFeaturesFromDbOrCache()
            throws StorageQueryException, TenantOrAppNotFoundException {
        long generation;
        synchronized (enabledFeaturesCacheLock) {
            if (this.enabledFeaturesValueReadFromDbTime != -1
                    && (System.currentTimeMillis()
                    - this.enabledFeaturesValueReadFromDbTime <= INTERVAL_BETWEEN_DB_READS)) {
                //Logging.debug(main, appIdentifier.getAsPublicTenantIdentifier(),
                //        "Returning feature flag from cache");
                return this.enabledFeaturesFromDb;
            }
            generation = this.enabledFeaturesCacheGeneration;
        }
        //Logging.debug(main, appIdentifier.getAsPublicTenantIdentifier(), "Reading feature flag from database");
        KeyValueInfo keyValueInfo = StorageLayer.getStorage(this.appIdentifier.getAsPublicTenantIdentifier(), main)
                .getKeyValue(this.appIdentifier.getAsPublicTenantIdentifier(), FEATURE_FLAG_KEY_IN_DB);
        if (keyValueInfo == null) {
            //Logging.debug(main, appIdentifier.getAsPublicTenantIdentifier(), "No feature flag set in db");
            return new EE_FEATURES[]{};
        }
        JsonArray featuresArrayJson = new JsonParser().parse(keyValueInfo.value).getAsJsonArray();
        List<EE_FEATURES> enabledFeatures = new ArrayList<>();
        for (int i = 0; i < featuresArrayJson.size(); i++) {
            EE_FEATURES feature = EE_FEATURES.getEnumFromString(featuresArrayJson.get(i).getAsString());
            if (feature != null) {
                enabledFeatures.add(feature);
            }
        }
        EE_FEATURES[] featuresFromDb = enabledFeatures.toArray(EE_FEATURES[]::new);
        synchronized (enabledFeaturesCacheLock) {
            if (generation == this.enabledFeaturesCacheGeneration) {
                this.enabledFeaturesFromDb = featuresFromDb;
                this.enabledFeaturesValueReadFromDbTime = System.currentTimeMillis();
            }
        }
        return featuresFromDb;
    }

    private void setLicenseKeyInDb(String key) throws StorageQueryException, TenantOrAppNotFoundException {
        //Logging.debug(main, appIdentifier.getAsPublicTenantIdentifier(), "Setting license key in db: " + key);
        StorageLayer.getStorage(this.appIdentifier.getAsPublicTenantIdentifier(), main)
                .setKeyValue(this.appIdentifier.getAsPublicTenantIdentifier(), LICENSE_KEY_IN_DB,
                        new KeyValueInfo(key));
    }

    private void removeLicenseKeyFromDb() throws StorageQueryException, TenantOrAppNotFoundException {
        //Logging.debug(main, appIdentifier.getAsPublicTenantIdentifier(), "Removing license key from db");
        StorageLayer.getStorage(this.appIdentifier.getAsPublicTenantIdentifier(), main)
                .setKeyValue(this.appIdentifier.getAsPublicTenantIdentifier(), LICENSE_KEY_IN_DB,
                        new KeyValueInfo(LICENSE_KEY_IN_DB_NOT_PRESENT_VALUE));
    }

    private String getLicenseKeyInDb(TenantIdentifier tenantIdentifier)
            throws TenantOrAppNotFoundException, StorageQueryException, NoLicenseKeyFoundException {
        //Logging.debug(main, tenantIdentifier, "Attempting to fetch license key from db");
        KeyValueInfo info = StorageLayer.getStorage(tenantIdentifier, main)
                .getKeyValue(tenantIdentifier, LICENSE_KEY_IN_DB);
        if (info == null || info.value.equals(LICENSE_KEY_IN_DB_NOT_PRESENT_VALUE)) {
            // Logging.debug(main, tenantIdentifier, "No license key found in db");
            throw new NoLicenseKeyFoundException();
        }
        //Logging.debug(main, tenantIdentifier, "Fetched license key from db: " + info.value);
        return info.value;
    }

    @Override
    public String getLicenseKeyFromDb()
            throws NoLicenseKeyFoundException, StorageQueryException, TenantOrAppNotFoundException {
        return getLicenseKeyInDb(appIdentifier.getAsPublicTenantIdentifier());
    }

    private String getRootLicenseKeyFromDb()
            throws TenantOrAppNotFoundException, StorageQueryException, NoLicenseKeyFoundException {
        return getLicenseKeyInDb(TenantIdentifier.BASE_TENANT);
    }

    @TestOnly
    public static List<JsonObject> getLicenseCheckRequests() {
        assert (Main.isTesting);
        return licenseCheckRequests;
    }

    @TestOnly
    public static void resetLisenseCheckRequests() {
        licenseCheckRequests = new ArrayList<>();
    }


}