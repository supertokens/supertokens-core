/*
 *    Copyright (c) 2026, VRAI Labs and/or its affiliates. All rights reserved.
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

package io.supertokens.test.bulkimport.apis;

import com.google.gson.JsonObject;
import io.supertokens.Main;
import io.supertokens.ProcessState;
import io.supertokens.authRecipe.AuthRecipe;
import io.supertokens.emailpassword.EmailPassword;
import io.supertokens.featureflag.EE_FEATURES;
import io.supertokens.featureflag.FeatureFlagTestContent;
import io.supertokens.pluginInterface.STORAGE_TYPE;
import io.supertokens.pluginInterface.auditlog.LifecycleEventType;
import io.supertokens.pluginInterface.authRecipe.AuthRecipeUserInfo;
import io.supertokens.pluginInterface.authRecipe.LoginMethod;
import io.supertokens.pluginInterface.bulkimport.BulkImportUser;
import io.supertokens.pluginInterface.multitenancy.TenantIdentifier;
import io.supertokens.pluginInterface.sqlStorage.SQLStorage;
import io.supertokens.storageLayer.StorageLayer;
import io.supertokens.test.TestingProcessManager;
import io.supertokens.test.Utils;
import io.supertokens.test.bulkimport.BulkImportTestUtils;
import io.supertokens.test.httpRequest.HttpRequestForTesting;
import io.supertokens.test.httpRequest.HttpResponseException;
import io.supertokens.thirdparty.ThirdParty;
import io.supertokens.useridmapping.UserIdMapping;
import org.junit.*;
import org.junit.rules.TestRule;

import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.util.ArrayList;
import java.util.List;

import static org.junit.Assert.*;

/**
 * {@code POST /bulk-import/import} with {@code primaryUserId}: the record's login methods are imported into that
 * existing primary user instead of creating a new user, atomically, with the link API's conflict checks, and without
 * recording an {@code account_linking} or {@code user_import} event (so the import doesn't count as activity).
 */
public class ImportIntoExistingUserTest {

    @Rule
    public TestRule watchman = Utils.getOnFailure();

    @AfterClass
    public static void afterTesting() {
        Utils.afterTesting();
    }

    @Before
    public void beforeEach() {
        Utils.reset();
    }

    @Test
    public void importsALoginMethodIntoAnExistingPrimaryUserWithoutRecordingActivity() throws Exception {
        TestingProcessManager.TestingProcess process = startProcess();
        if (process == null) {
            return;
        }
        Main main = process.getProcess();

        AuthRecipeUserInfo existing = EmailPassword.signUp(main, "user@example.com", "password123");
        AuthRecipe.createPrimaryUser(main, existing.getSupertokensUserId());
        String primaryUserId = existing.getSupertokensUserId();

        JsonObject request = thirdPartyRecord("public", "user@example.com", "google", "g-123", false);
        request.addProperty("primaryUserId", primaryUserId);

        JsonObject response = importUser(main, request);
        assertEquals("OK", response.get("status").getAsString());
        assertEquals(primaryUserId, response.get("user").getAsJsonObject().get("id").getAsString());

        AuthRecipeUserInfo user = AuthRecipe.getUserById(main, primaryUserId);
        assertTrue(user.isPrimaryUser);
        assertEquals(2, user.loginMethods.length);
        String thirdPartyRecipeUserId = thirdPartyRecipeUserId(user, "google", "g-123");
        assertNotNull(thirdPartyRecipeUserId);
        assertNotEquals(primaryUserId, thirdPartyRecipeUserId);

        // Signing in with the imported login method signs in as the existing user.
        ThirdParty.SignInUpResponse signIn = ThirdParty.signInUp(main, "google", "g-123", "user@example.com");
        assertFalse(signIn.createdNewUser);
        assertEquals(primaryUserId, signIn.user.getSupertokensUserId());

        // Nothing that counts as activity, and no new group. The tenant is one the user is already in, so the
        // per-tenant counts don't change either.
        assertEquals(0, countEvents(main, LifecycleEventType.ACCOUNT_LINKING.getValue(), primaryUserId,
                thirdPartyRecipeUserId));
        assertEquals(0, countEvents(main, LifecycleEventType.USER_IMPORT.getValue(), primaryUserId,
                thirdPartyRecipeUserId));
        assertEquals(0, countEvents(main, LifecycleEventType.TENANT_ASSOCIATION.getValue(), primaryUserId,
                thirdPartyRecipeUserId));

        stopProcess(process);
    }

    @Test
    public void aLoginMethodInANewTenantRecordsOneTenantAssociation() throws Exception {
        TestingProcessManager.TestingProcess process = startProcess();
        if (process == null) {
            return;
        }
        Main main = process.getProcess();
        BulkImportTestUtils.createTenants(process); // t1 shares the public tenant's database

        AuthRecipeUserInfo existing = EmailPassword.signUp(main, "user@example.com", "password123");
        AuthRecipe.createPrimaryUser(main, existing.getSupertokensUserId());
        String primaryUserId = existing.getSupertokensUserId();

        JsonObject request = thirdPartyRecord("t1", "user@example.com", "google", "g-123", false);
        request.addProperty("primaryUserId", primaryUserId);

        JsonObject response = importUser(main, request);
        assertEquals("OK", response.get("status").getAsString());

        AuthRecipeUserInfo user = AuthRecipe.getUserById(main, primaryUserId);
        assertTrue(user.tenantIds.contains("public"));
        assertTrue(user.tenantIds.contains("t1"));
        String thirdPartyRecipeUserId = thirdPartyRecipeUserId(user, "google", "g-123");
        assertNotNull(thirdPartyRecipeUserId);

        assertEquals(1, countEvents(main, LifecycleEventType.TENANT_ASSOCIATION.getValue(), primaryUserId,
                thirdPartyRecipeUserId));
        assertEquals(0, countEvents(main, LifecycleEventType.ACCOUNT_LINKING.getValue(), primaryUserId,
                thirdPartyRecipeUserId));
        assertEquals(0, countEvents(main, LifecycleEventType.USER_IMPORT.getValue(), primaryUserId,
                thirdPartyRecipeUserId));

        stopProcess(process);
    }

    @Test
    public void theTargetCanBeGivenByItsExternalUserId() throws Exception {
        TestingProcessManager.TestingProcess process = startProcess();
        if (process == null) {
            return;
        }
        Main main = process.getProcess();

        AuthRecipeUserInfo existing = EmailPassword.signUp(main, "user@example.com", "password123");
        AuthRecipe.createPrimaryUser(main, existing.getSupertokensUserId());
        UserIdMapping.createUserIdMapping(main, existing.getSupertokensUserId(), "ext-user-1", null, false);

        JsonObject request = thirdPartyRecord("public", "user@example.com", "google", "g-123", false);
        request.addProperty("primaryUserId", "ext-user-1");

        JsonObject response = importUser(main, request);
        assertEquals("OK", response.get("status").getAsString());
        assertEquals("ext-user-1", response.get("user").getAsJsonObject().get("id").getAsString());
        assertEquals(2, AuthRecipe.getUserById(main, existing.getSupertokensUserId()).loginMethods.length);

        stopProcess(process);
    }

    @Test
    public void aTargetThatIsNotAPrimaryUserYetIsMadeOne() throws Exception {
        TestingProcessManager.TestingProcess process = startProcess();
        if (process == null) {
            return;
        }
        Main main = process.getProcess();

        AuthRecipeUserInfo existing = EmailPassword.signUp(main, "user@example.com", "password123");
        assertFalse(existing.isPrimaryUser);
        String userId = existing.getSupertokensUserId();

        JsonObject request = thirdPartyRecord("public", "user@example.com", "google", "g-123", false);
        request.addProperty("primaryUserId", userId);

        JsonObject response = importUser(main, request);
        assertEquals("OK", response.get("status").getAsString());
        assertEquals(userId, response.get("user").getAsJsonObject().get("id").getAsString());

        AuthRecipeUserInfo user = AuthRecipe.getUserById(main, userId);
        assertTrue(user.isPrimaryUser);
        assertEquals(2, user.loginMethods.length);
        String thirdPartyRecipeUserId = thirdPartyRecipeUserId(user, "google", "g-123");
        assertNotNull(thirdPartyRecipeUserId);

        ThirdParty.SignInUpResponse signIn = ThirdParty.signInUp(main, "google", "g-123", "user@example.com");
        assertFalse(signIn.createdNewUser);
        assertEquals(userId, signIn.user.getSupertokensUserId());

        assertEquals(0, countEvents(main, LifecycleEventType.ACCOUNT_LINKING.getValue(), userId,
                thirdPartyRecipeUserId));
        assertEquals(0, countEvents(main, LifecycleEventType.USER_IMPORT.getValue(), userId,
                thirdPartyRecipeUserId));

        stopProcess(process);
    }

    @Test
    public void aTargetLinkedToAnotherPrimaryUserIsRejected() throws Exception {
        TestingProcessManager.TestingProcess process = startProcess();
        if (process == null) {
            return;
        }
        Main main = process.getProcess();

        AuthRecipeUserInfo primary = EmailPassword.signUp(main, "user@example.com", "password123");
        AuthRecipe.createPrimaryUser(main, primary.getSupertokensUserId());
        AuthRecipeUserInfo linked = EmailPassword.signUp(main, "user2@example.com", "password123");
        AuthRecipe.linkAccounts(main, linked.getSupertokensUserId(), primary.getSupertokensUserId());

        JsonObject request = thirdPartyRecord("public", "user@example.com", "google", "g-123", false);
        request.addProperty("primaryUserId", linked.getSupertokensUserId());

        assertImportFails(main, request, "E049");
        assertEquals(0, thirdPartyUsers(process, "public", "google", "g-123").length);
        assertEquals(2, AuthRecipe.getUserById(main, primary.getSupertokensUserId()).loginMethods.length);

        stopProcess(process);
    }

    @Test
    public void aTargetThatCantBecomePrimaryIsRejectedAndLeftAsItWas() throws Exception {
        TestingProcessManager.TestingProcess process = startProcess();
        if (process == null) {
            return;
        }
        Main main = process.getProcess();

        // Another primary user already holds the target's email in the same tenant, so the target can't become
        // a primary user.
        AuthRecipeUserInfo other = EmailPassword.signUp(main, "other@example.com", "password123");
        AuthRecipe.createPrimaryUser(main, other.getSupertokensUserId());
        ThirdParty.SignInUpResponse otherThirdParty = ThirdParty.signInUp(main, "github", "gh-1",
                "user@example.com");
        AuthRecipe.linkAccounts(main, otherThirdParty.user.getSupertokensUserId(), other.getSupertokensUserId());
        AuthRecipeUserInfo target = EmailPassword.signUp(main, "user@example.com", "password123");

        JsonObject request = thirdPartyRecord("public", "user@example.com", "google", "g-123", false);
        request.addProperty("primaryUserId", target.getSupertokensUserId());

        assertImportFails(main, request, "E052");
        assertEquals(0, thirdPartyUsers(process, "public", "google", "g-123").length);
        assertFalse(AuthRecipe.getUserById(main, target.getSupertokensUserId()).isPrimaryUser);

        stopProcess(process);
    }

    @Test
    public void withoutAccountLinkingTheImportIsRejectedAndNothingChanges() throws Exception {
        TestingProcessManager.TestingProcess process = startProcess();
        if (process == null) {
            return;
        }
        Main main = process.getProcess();
        // Account linking counts as enabled when either ACCOUNT_LINKING or MFA is, so both are left out.
        FeatureFlagTestContent.getInstance(main).setKeyValue(FeatureFlagTestContent.ENABLED_FEATURES,
                new EE_FEATURES[]{EE_FEATURES.MULTI_TENANCY});

        AuthRecipeUserInfo existing = EmailPassword.signUp(main, "user@example.com", "password123");
        JsonObject request = thirdPartyRecord("public", "user@example.com", "google", "g-123", false);
        request.addProperty("primaryUserId", existing.getSupertokensUserId());

        assertImportFails(main, request, "E019");
        // The target wasn't made primary, and the login method wasn't created.
        AuthRecipeUserInfo user = AuthRecipe.getUserById(main, existing.getSupertokensUserId());
        assertFalse(user.isPrimaryUser);
        assertEquals(1, user.loginMethods.length);
        assertEquals(0, thirdPartyUsers(process, "public", "google", "g-123").length);

        // Without primaryUserId, a standalone (unlinked) import still works without account linking.
        JsonObject standalone = thirdPartyRecord("public", "user@example.com", "google", "g-123", false);
        JsonObject response = importUser(main, standalone);
        assertEquals("OK", response.get("status").getAsString());
        AuthRecipeUserInfo[] imported = thirdPartyUsers(process, "public", "google", "g-123");
        assertEquals(1, imported.length);
        assertFalse(imported[0].isPrimaryUser);

        stopProcess(process);
    }

    @Test
    public void theImportedLoginMethodsKeepTheirVerificationState() throws Exception {
        TestingProcessManager.TestingProcess process = startProcess();
        if (process == null) {
            return;
        }
        Main main = process.getProcess();

        AuthRecipeUserInfo existing = EmailPassword.signUp(main, "user@example.com", "password123");
        AuthRecipe.createPrimaryUser(main, existing.getSupertokensUserId());
        String primaryUserId = existing.getSupertokensUserId();

        JsonObject request = record(
                thirdPartyLoginMethod("public", "verified@example.com", "google", "g-verified", true, false),
                thirdPartyLoginMethod("public", "unverified@example.com", "github", "gh-unverified", false, false));
        request.addProperty("primaryUserId", primaryUserId);

        JsonObject response = importUser(main, request);
        assertEquals("OK", response.get("status").getAsString());

        // In the response...
        JsonObject userJson = response.get("user").getAsJsonObject();
        assertTrue(thirdPartyLoginMethodJson(userJson, "google", "g-verified").get("verified").getAsBoolean());
        assertFalse(thirdPartyLoginMethodJson(userJson, "github", "gh-unverified").get("verified").getAsBoolean());

        // ...and when the user is read back.
        AuthRecipeUserInfo user = AuthRecipe.getUserById(main, primaryUserId);
        assertEquals(3, user.loginMethods.length);
        assertTrue(thirdPartyLoginMethodOf(user, "google", "g-verified").verified);
        assertFalse(thirdPartyLoginMethodOf(user, "github", "gh-unverified").verified);

        stopProcess(process);
    }

    @Test
    public void aLaterConflictingLoginMethodRollsBackTheWholeImport() throws Exception {
        TestingProcessManager.TestingProcess process = startProcess();
        if (process == null) {
            return;
        }
        Main main = process.getProcess();
        BulkImportTestUtils.createTenants(process); // t1 shares the public tenant's database

        AuthRecipeUserInfo other = EmailPassword.signUp(main, "other@example.com", "password123");
        AuthRecipe.createPrimaryUser(main, other.getSupertokensUserId());
        // Not a primary user yet, so the import would also make it one.
        AuthRecipeUserInfo target = EmailPassword.signUp(main, "user@example.com", "password123");
        String targetId = target.getSupertokensUserId();

        // The first login method is valid and would add tenant t1 to the target's group; the second one's email
        // belongs to another primary user in the same tenant, so linking it fails after the first has been linked.
        JsonObject request = record(
                thirdPartyLoginMethod("t1", "user@example.com", "google", "g-first", true, false),
                thirdPartyLoginMethod("public", "other@example.com", "github", "gh-second", true, false));
        request.addProperty("primaryUserId", targetId);

        assertImportFails(main, request, "E050");

        // Neither login method was kept.
        assertEquals(0, thirdPartyUsers(process, "t1", "google", "g-first").length);
        assertEquals(0, thirdPartyUsers(process, "public", "github", "gh-second").length);
        // The target is as it was: not primary, one login method, only in the public tenant.
        AuthRecipeUserInfo after = AuthRecipe.getUserById(main, targetId);
        assertFalse(after.isPrimaryUser);
        assertEquals(1, after.loginMethods.length);
        assertEquals(List.of("public"), new ArrayList<>(after.tenantIds));
        // No lifecycle event of the failed import survived.
        assertEquals(0, countEvents(main, LifecycleEventType.TENANT_ASSOCIATION.getValue(), targetId, targetId));
        assertEquals(0, countEvents(main, LifecycleEventType.ACCOUNT_LINKING.getValue(), targetId, targetId));
        assertEquals(0, countEvents(main, LifecycleEventType.USER_IMPORT.getValue(), targetId, targetId));

        stopProcess(process);
    }

    @Test
    public void anUnknownTargetIsRejected() throws Exception {
        TestingProcessManager.TestingProcess process = startProcess();
        if (process == null) {
            return;
        }
        Main main = process.getProcess();

        JsonObject request = thirdPartyRecord("public", "user@example.com", "google", "g-123", false);
        request.addProperty("primaryUserId", "no-such-user");

        assertImportFails(main, request, "E048");

        stopProcess(process);
    }

    @Test
    public void aRecordThatIsMoreThanLoginMethodsIsRejected() throws Exception {
        TestingProcessManager.TestingProcess process = startProcess();
        if (process == null) {
            return;
        }
        Main main = process.getProcess();

        AuthRecipeUserInfo existing = EmailPassword.signUp(main, "user@example.com", "password123");
        AuthRecipe.createPrimaryUser(main, existing.getSupertokensUserId());

        JsonObject markedPrimary = thirdPartyRecord("public", "user@example.com", "google", "g-123", true);
        markedPrimary.addProperty("primaryUserId", existing.getSupertokensUserId());
        assertImportFails(main, markedPrimary, "E045");

        JsonObject withExternalId = thirdPartyRecord("public", "user@example.com", "google", "g-123", false);
        withExternalId.addProperty("externalUserId", "ext-2");
        withExternalId.addProperty("primaryUserId", existing.getSupertokensUserId());
        assertImportFails(main, withExternalId, "E046");

        JsonObject withMetadata = thirdPartyRecord("public", "user@example.com", "google", "g-123", false);
        withMetadata.add("userMetadata", new JsonObject());
        withMetadata.addProperty("primaryUserId", existing.getSupertokensUserId());
        assertImportFails(main, withMetadata, "E047");

        assertEquals(1, AuthRecipe.getUserById(main, existing.getSupertokensUserId()).loginMethods.length);

        stopProcess(process);
    }

    @Test
    public void accountInfoOfAnotherPrimaryUserIsRejectedAndNothingIsImported() throws Exception {
        TestingProcessManager.TestingProcess process = startProcess();
        if (process == null) {
            return;
        }
        Main main = process.getProcess();

        AuthRecipeUserInfo target = EmailPassword.signUp(main, "target@example.com", "password123");
        AuthRecipe.createPrimaryUser(main, target.getSupertokensUserId());
        AuthRecipeUserInfo other = EmailPassword.signUp(main, "other@example.com", "password123");
        AuthRecipe.createPrimaryUser(main, other.getSupertokensUserId());

        // The login method's email belongs to another primary user in the same tenant.
        JsonObject request = thirdPartyRecord("public", "other@example.com", "google", "g-123", false);
        request.addProperty("primaryUserId", target.getSupertokensUserId());

        assertImportFails(main, request, "E050");
        // Nothing was committed: the login method wasn't created, and the target is unchanged.
        assertEquals(0, thirdPartyUsers(process, "public", "google", "g-123").length);
        assertEquals(1, AuthRecipe.getUserById(main, target.getSupertokensUserId()).loginMethods.length);

        // The same with a target that isn't primary yet: making it primary is rolled back with the failed import.
        AuthRecipeUserInfo notPrimary = EmailPassword.signUp(main, "third@example.com", "password123");
        JsonObject request2 = thirdPartyRecord("public", "other@example.com", "google", "g-456", false);
        request2.addProperty("primaryUserId", notPrimary.getSupertokensUserId());
        assertImportFails(main, request2, "E050");
        assertEquals(0, thirdPartyUsers(process, "public", "google", "g-456").length);
        assertFalse(AuthRecipe.getUserById(main, notPrimary.getSupertokensUserId()).isPrimaryUser);

        stopProcess(process);
    }

    @Test
    public void aTargetInAnotherDatabaseIsRejected() throws Exception {
        TestingProcessManager.TestingProcess process = startProcess();
        if (process == null) {
            return;
        }
        Main main = process.getProcess();
        BulkImportTestUtils.createTenants(process); // t2 has its own database

        AuthRecipeUserInfo existing = EmailPassword.signUp(main, "user@example.com", "password123");
        AuthRecipe.createPrimaryUser(main, existing.getSupertokensUserId());

        JsonObject request = thirdPartyRecord("t2", "user@example.com", "google", "g-123", false);
        request.addProperty("primaryUserId", existing.getSupertokensUserId());

        assertImportFails(main, request, "E051");

        stopProcess(process);
    }

    @Test
    public void withoutPrimaryUserIdTheImportStillCreatesANewUser() throws Exception {
        TestingProcessManager.TestingProcess process = startProcess();
        if (process == null) {
            return;
        }
        Main main = process.getProcess();

        JsonObject request = thirdPartyRecord("public", "user@example.com", "google", "g-123", true);
        JsonObject response = importUser(main, request);
        assertEquals("OK", response.get("status").getAsString());

        String newUserId = response.get("user").getAsJsonObject().get("id").getAsString();
        assertEquals(1, AuthRecipe.getUserById(main, newUserId).loginMethods.length);
        assertEquals(1, countEvents(main, LifecycleEventType.USER_IMPORT.getValue(), newUserId, newUserId));

        stopProcess(process);
    }

    // --- helpers ---

    private TestingProcessManager.TestingProcess startProcess() throws Exception {
        String[] args = {"../"};
        TestingProcessManager.TestingProcess process = TestingProcessManager.start(args);
        assertNotNull(process.checkOrWaitForEvent(ProcessState.PROCESS_STATE.STARTED));
        Main main = process.getProcess();
        if (StorageLayer.getStorage(main).getType() != STORAGE_TYPE.SQL || StorageLayer.isInMemDb(main)) {
            // The import API isn't supported on the in-memory database.
            stopProcess(process);
            return null;
        }
        FeatureFlagTestContent.getInstance(main).setKeyValue(FeatureFlagTestContent.ENABLED_FEATURES,
                new EE_FEATURES[]{EE_FEATURES.MULTI_TENANCY, EE_FEATURES.MFA, EE_FEATURES.ACCOUNT_LINKING});
        return process;
    }

    private void stopProcess(TestingProcessManager.TestingProcess process) throws Exception {
        process.kill();
        assertNotNull(process.checkOrWaitForEvent(ProcessState.PROCESS_STATE.STOPPED));
    }

    // The import generates the login method's SuperTokens user id itself, so the one given here is only a placeholder.
    private static JsonObject thirdPartyRecord(String tenantId, String email, String thirdPartyId,
                                               String thirdPartyUserId, boolean isPrimary) {
        return record(thirdPartyLoginMethod(tenantId, email, thirdPartyId, thirdPartyUserId, true, isPrimary));
    }

    private static BulkImportUser.LoginMethod thirdPartyLoginMethod(String tenantId, String email,
                                                                    String thirdPartyId, String thirdPartyUserId,
                                                                    boolean isVerified, boolean isPrimary) {
        return new BulkImportUser.LoginMethod(List.of(tenantId), "thirdparty", isVerified, isPrimary,
                System.currentTimeMillis(), email, null, null, null, thirdPartyId, thirdPartyUserId, null,
                io.supertokens.utils.Utils.getUUID());
    }

    private static JsonObject record(BulkImportUser.LoginMethod... loginMethods) {
        BulkImportUser user = new BulkImportUser(loginMethods[0].superTokensUserId, null, null, List.of(), List.of(),
                List.of(loginMethods));
        JsonObject json = user.toJsonObject();
        // Leave out the fields the record doesn't set (an empty roles or TOTP list is the same as none).
        json.remove("userRoles");
        json.remove("totpDevices");
        json.remove("externalUserId");
        json.remove("userMetadata");
        return json;
    }

    private static LoginMethod thirdPartyLoginMethodOf(AuthRecipeUserInfo user, String thirdPartyId,
                                                       String thirdPartyUserId) {
        for (LoginMethod lM : user.loginMethods) {
            if (lM.thirdParty != null && lM.thirdParty.id.equals(thirdPartyId)
                    && lM.thirdParty.userId.equals(thirdPartyUserId)) {
                return lM;
            }
        }
        return null;
    }

    private static JsonObject thirdPartyLoginMethodJson(JsonObject userJson, String thirdPartyId,
                                                        String thirdPartyUserId) {
        for (com.google.gson.JsonElement element : userJson.get("loginMethods").getAsJsonArray()) {
            JsonObject lM = element.getAsJsonObject();
            if (lM.has("thirdParty")
                    && lM.get("thirdParty").getAsJsonObject().get("id").getAsString().equals(thirdPartyId)
                    && lM.get("thirdParty").getAsJsonObject().get("userId").getAsString().equals(thirdPartyUserId)) {
                return lM;
            }
        }
        return null;
    }

    private static String thirdPartyRecipeUserId(AuthRecipeUserInfo user, String thirdPartyId,
                                                 String thirdPartyUserId) {
        for (LoginMethod lM : user.loginMethods) {
            if (lM.thirdParty != null && lM.thirdParty.id.equals(thirdPartyId)
                    && lM.thirdParty.userId.equals(thirdPartyUserId)) {
                return lM.getSupertokensUserId();
            }
        }
        return null;
    }

    private static AuthRecipeUserInfo[] thirdPartyUsers(TestingProcessManager.TestingProcess process,
                                                        String tenantId, String thirdPartyId,
                                                        String thirdPartyUserId) throws Exception {
        TenantIdentifier tenant = new TenantIdentifier(null, process.getAppForTesting().getAppId(), tenantId);
        return AuthRecipe.getUsersByAccountInfo(tenant, StorageLayer.getStorage(tenant, process.getProcess()), false,
                null, null, thirdPartyId, thirdPartyUserId, null);
    }

    private static JsonObject importUser(Main main, JsonObject request) throws Exception {
        return HttpRequestForTesting.sendJsonPOSTRequest(main, "", "http://localhost:3567/bulk-import/import",
                request, 1000, 1000, null, Utils.getCdiVersionStringLatestForTests(), null);
    }

    private static void assertImportFails(Main main, JsonObject request, String errorCode) throws Exception {
        try {
            importUser(main, request);
            fail("The import should have been rejected with " + errorCode);
        } catch (HttpResponseException e) {
            assertEquals(400, e.statusCode);
            assertTrue(e.getMessage(), e.getMessage().contains(errorCode + ":"));
        }
    }

    private static int countEvents(Main main, String eventType, String primaryOrRecipeUserId, String recipeUserId)
            throws Exception {
        String query = "SELECT recipe_user_id, primary_or_recipe_user_id FROM activity_log WHERE event_type = ?"
                + " AND (primary_or_recipe_user_id = ? OR recipe_user_id = ?)";
        SQLStorage storage = (SQLStorage) StorageLayer.getStorage(main);
        return storage.startTransaction(con -> {
            Connection sqlCon = (Connection) con.getConnection();
            List<String> rows = new ArrayList<>();
            try (PreparedStatement pst = sqlCon.prepareStatement(query)) {
                pst.setString(1, eventType);
                pst.setString(2, primaryOrRecipeUserId);
                pst.setString(3, recipeUserId);
                try (ResultSet rs = pst.executeQuery()) {
                    while (rs.next()) {
                        rows.add(rs.getString(1));
                    }
                }
            } catch (Exception e) {
                throw new RuntimeException(e);
            }
            return rows.size();
        });
    }
}
