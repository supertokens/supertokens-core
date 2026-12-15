/*
 *    Copyright (c) 2024, VRAI Labs and/or its affiliates. All rights reserved.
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

package io.supertokens.webserver.api.bulkimport;

import com.google.gson.JsonArray;
import com.google.gson.JsonObject;
import com.google.gson.JsonPrimitive;
import io.supertokens.Main;
import io.supertokens.bulkimport.BulkImport;
import io.supertokens.bulkimport.BulkImportUserUtils;
import io.supertokens.multitenancy.exception.BadPermissionException;
import io.supertokens.pluginInterface.Storage;
import io.supertokens.pluginInterface.StorageUtils;
import io.supertokens.pluginInterface.authRecipe.AuthRecipeUserInfo;
import io.supertokens.pluginInterface.bulkimport.BulkImportUser;
import io.supertokens.pluginInterface.bulkimport.exceptions.BulkImportBatchInsertException;
import io.supertokens.pluginInterface.exceptions.DbInitException;
import io.supertokens.pluginInterface.exceptions.InvalidConfigException;
import io.supertokens.pluginInterface.exceptions.StorageQueryException;
import io.supertokens.pluginInterface.multitenancy.AppIdentifier;
import io.supertokens.pluginInterface.multitenancy.TenantIdentifier;
import io.supertokens.pluginInterface.authRecipe.exceptions.UnknownUserIdException;
import io.supertokens.useridmapping.UserIdType;
import io.supertokens.StorageAndUserIdMapping;
import io.supertokens.pluginInterface.multitenancy.exceptions.TenantOrAppNotFoundException;
import io.supertokens.storageLayer.StorageLayer;
import io.supertokens.utils.SemVer;
import io.supertokens.webserver.InputParser;
import io.supertokens.webserver.WebserverAPI;
import jakarta.servlet.ServletException;
import jakarta.servlet.http.HttpServletRequest;
import jakarta.servlet.http.HttpServletResponse;

import java.io.IOException;

public class ImportUserAPI extends WebserverAPI {
    public ImportUserAPI(Main main) {
        super(main, "bulkimport");
    }

    @Override
    public String getPath() {
        return "/bulk-import/import";
    }

    @Override
    protected void doPost(HttpServletRequest req, HttpServletResponse resp) throws ServletException, IOException {
        // API is app specific

        if (StorageLayer.isInMemDb(main)) {
            throw new ServletException(new BadRequestException("This API is not supported in the in-memory database."));
        }

        JsonObject jsonUser = InputParser.parseJsonObjectOrThrowError(req);
        // Optional: import the record's login methods into this existing primary user (a SuperTokens or external user
        // id) instead of creating a new user.
        String inputPrimaryUserId = InputParser.parseStringOrThrowError(jsonUser, "primaryUserId", true);

        AppIdentifier appIdentifier = null;
        Storage storage = null;
        String[] allUserRoles = null;

        try {
            appIdentifier = getAppIdentifier(req);
            storage = enforcePublicTenantAndGetPublicTenantStorage(req);
            allUserRoles = StorageUtils.getUserRolesStorage(storage).getRoles(appIdentifier);
        } catch (TenantOrAppNotFoundException | BadPermissionException | StorageQueryException e) {
            throw new ServletException(e);
        }

        BulkImportUserUtils bulkImportUserUtils = new BulkImportUserUtils(allUserRoles);

        try {
            BulkImportUser user = bulkImportUserUtils.createBulkImportUserFromJSON(main, appIdentifier, jsonUser, BulkImportUserUtils.IDMode.GENERATE);

            AuthRecipeUserInfo importedUser;
            if (inputPrimaryUserId == null) {
                importedUser = BulkImport.importUser(main, appIdentifier, user);
            } else {
                importedUser = BulkImport.importLoginMethodsIntoExistingUser(main, appIdentifier, user,
                        resolvePrimaryUserId(req, inputPrimaryUserId, appIdentifier, user));
            }

            JsonObject result = new JsonObject();
            result.addProperty("status", "OK");
            result.add("user", importedUser.toJson(getVersionFromRequest(req).greaterThanOrEqualTo(SemVer.v5_3)));
            super.sendJsonResponse(200, result, resp);
        } catch (BulkImportBatchInsertException e) {
            JsonArray errors = new JsonArray();
            if(e.exceptionByUserId == null || e.exceptionByUserId.isEmpty()) {
                errors.add(new JsonPrimitive(BulkImport.redactSqlLiterals(e.getMessage())));
            } else {
                errors.addAll(
                        e.exceptionByUserId.values().stream().map(exc -> BulkImport.redactSqlLiterals(exc.getMessage()))
                                .map(JsonPrimitive::new)
                                .collect(JsonArray::new, JsonArray::add, JsonArray::addAll)
                );
            }
            JsonObject errorResponseJson = new JsonObject();
            errorResponseJson.add("errors", errors);
            throw new ServletException(new WebserverAPI.BadRequestException(errorResponseJson.toString()));
        } catch (io.supertokens.bulkimport.exceptions.InvalidBulkImportDataException e) {
            JsonArray errors = new JsonArray();
            if(e.errors != null && !e.errors.isEmpty()) {
                errors.addAll(e.errors.stream()
                        .map(JsonPrimitive::new)
                        .collect(JsonArray::new, JsonArray::add, JsonArray::addAll));
            } else {
                errors.add(new JsonPrimitive(e.getMessage()));
            }

            JsonObject errorResponseJson = new JsonObject();
            errorResponseJson.add("errors", errors);
            throw new ServletException(new WebserverAPI.BadRequestException(errorResponseJson.toString()));
        } catch (StorageQueryException storageQueryException){
            JsonArray errors = new JsonArray();
            errors.add(new JsonPrimitive(BulkImport.redactSqlLiterals(storageQueryException.getMessage())));
            JsonObject errorResponseJson = new JsonObject();
            errorResponseJson.add("errors", errors);
            throw new ServletException(new WebserverAPI.BadRequestException(errorResponseJson.toString()));
        } catch (TenantOrAppNotFoundException | InvalidConfigException | DbInitException e) {
            throw new ServletException(e);
        }
    }

    // Resolves the target to its SuperTokens user id, and checks it lives in the same database as the tenants the
    // login methods are imported into (a user's login methods all share one database).
    private String resolvePrimaryUserId(HttpServletRequest req, String inputPrimaryUserId, AppIdentifier appIdentifier,
                                        BulkImportUser user)
            throws ServletException, StorageQueryException, TenantOrAppNotFoundException {
        StorageAndUserIdMapping mappingAndStorage;
        try {
            mappingAndStorage = enforcePublicTenantAndGetStorageAndUserIdMappingForAppSpecificApi(req,
                    inputPrimaryUserId, UserIdType.ANY, true);
        } catch (UnknownUserIdException e) {
            throw new ServletException(new BadRequestException(
                    errorsJson("E048: The user " + inputPrimaryUserId + " to import into doesn't exist.")));
        } catch (BadPermissionException e) {
            throw new ServletException(e);
        }
        Storage importStorage = StorageLayer.getStorage(new TenantIdentifier(appIdentifier.getConnectionUriDomain(),
                appIdentifier.getAppId(), user.loginMethods.get(0).tenantIds.get(0)), main);
        if (!importStorage.getUserPoolId().equals(mappingAndStorage.storage.getUserPoolId())) {
            throw new ServletException(new BadRequestException(errorsJson("E051: The user " + inputPrimaryUserId
                    + " to import into is in a different database from the login methods' tenants.")));
        }
        return mappingAndStorage.userIdMapping == null ? inputPrimaryUserId
                : mappingAndStorage.userIdMapping.superTokensUserId;
    }

    private static String errorsJson(String error) {
        JsonArray errors = new JsonArray();
        errors.add(new JsonPrimitive(error));
        JsonObject errorResponseJson = new JsonObject();
        errorResponseJson.add("errors", errors);
        return errorResponseJson.toString();
    }
}
