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

package io.supertokens.oauth;

import com.auth0.jwt.exceptions.JWTCreationException;
import com.google.gson.JsonArray;
import com.google.gson.JsonElement;
import com.google.gson.JsonObject;
import io.supertokens.Main;
import io.supertokens.config.Config;
import io.supertokens.exceptions.SigningKeyNotLoadedException;
import io.supertokens.exceptions.TryRefreshTokenException;
import io.supertokens.featureflag.EE_FEATURES;
import io.supertokens.featureflag.FeatureFlag;
import io.supertokens.featureflag.exceptions.FeatureNotEnabledException;
import io.supertokens.jwt.exceptions.UnsupportedJWTSigningAlgorithmException;
import io.supertokens.oauth.exceptions.OAuthAPIException;
import io.supertokens.pluginInterface.Storage;
import io.supertokens.pluginInterface.StorageUtils;
import io.supertokens.pluginInterface.auditlog.ActivityEventType;
import io.supertokens.pluginInterface.auditlog.ActivityLogSQLStorage;
import io.supertokens.pluginInterface.exceptions.InvalidConfigException;
import io.supertokens.pluginInterface.exceptions.StorageQueryException;
import io.supertokens.pluginInterface.exceptions.StorageTransactionLogicException;
import io.supertokens.pluginInterface.multitenancy.AppIdentifier;
import io.supertokens.pluginInterface.multitenancy.TenantIdentifier;
import io.supertokens.pluginInterface.multitenancy.exceptions.TenantOrAppNotFoundException;
import io.supertokens.pluginInterface.oauth.OAuthClient;
import io.supertokens.pluginInterface.oauth.OAuthLogoutChallenge;
import io.supertokens.pluginInterface.oauth.OAuthStorage;
import io.supertokens.pluginInterface.oauth.sqlStorage.OAuthSQLStorage;
import io.supertokens.pluginInterface.oauth.exception.DuplicateOAuthLogoutChallengeException;
import io.supertokens.pluginInterface.oauth.exception.OAuthClientNotFoundException;
import io.supertokens.pluginInterface.sqlStorage.TransactionConnection;
import io.supertokens.session.jwt.JWT.JWTException;
import io.supertokens.signingkeys.SigningKeys;
import io.supertokens.signingkeys.TokenVerifier;
import io.supertokens.signingkeys.algorithms.SigningAlgorithm;
import io.supertokens.utils.Utils;

import javax.annotation.Nullable;
import javax.crypto.BadPaddingException;
import javax.crypto.IllegalBlockSizeException;
import javax.crypto.NoSuchPaddingException;
import java.io.IOException;
import java.net.URLEncoder;
import java.nio.charset.StandardCharsets;
import java.security.InvalidAlgorithmParameterException;
import java.security.InvalidKeyException;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.security.spec.InvalidKeySpecException;
import java.util.*;
import java.util.Map.Entry;
import java.util.regex.Pattern;

public class OAuth {

    // ── Test-only OAuth-provider stub hook (PLAN-017 / CORE-2) ───────────────────────────────────────
    // Lets a test replace the real HTTP round-trip to the OAuth provider with a deterministic,
    // in-process response, without any network and without releasing the caller's DB connection. It is
    // installed AFTER the getOAuthClientById(clientIdToCheck) validation below, so the stub does NOT hide
    // that storage borrow — it only removes the network dependency. Inert unless a test sets it.
    @FunctionalInterface
    public interface DoOAuthProxyFormPOSTTestHook {
        HttpRequestForOAuthProvider.Response handle(String path, boolean proxyToAdmin,
                Map<String, String> formFields) throws OAuthAPIException;
    }

    // Test-only (see interface doc above); left unset in production.
    public static volatile DoOAuthProxyFormPOSTTestHook doOAuthProxyFormPOSTTestHook = null;

    private static void checkForOauthFeature(AppIdentifier appIdentifier, Main main)
            throws StorageQueryException, TenantOrAppNotFoundException, FeatureNotEnabledException {
        EE_FEATURES[] features = FeatureFlag.getInstance(main, appIdentifier).getEnabledFeatures();
        for (EE_FEATURES f : features) {
            if (f == EE_FEATURES.OAUTH) {
                return;
            }
        }

        throw new FeatureNotEnabledException(
                "OAuth feature is not enabled. Please subscribe to a SuperTokens core license key to enable this " +
                        "feature.");
    }

    public static HttpRequestForOAuthProvider.Response doOAuthProxyGET(Main main, AppIdentifier appIdentifier, Storage storage, String clientIdToCheck, String path, boolean proxyToAdmin, boolean camelToSnakeCaseConversion, Map<String, String> queryParams, Map<String, String> headers) throws StorageQueryException, OAuthClientNotFoundException, TenantOrAppNotFoundException, FeatureNotEnabledException, InvalidConfigException, IOException, OAuthAPIException {
        checkForOauthFeature(appIdentifier, main);
        OAuthStorage oauthStorage = StorageUtils.getOAuthStorage(storage);

        if (camelToSnakeCaseConversion) {
            queryParams = convertCamelToSnakeCase(queryParams);
        }

        if (clientIdToCheck != null) {
            oauthStorage.getOAuthClientById(appIdentifier, clientIdToCheck); // may throw OAuthClientNotFoundException
        }

        // Request transformations
        headers = Transformations.transformRequestHeadersForHydra(headers);

        String baseURL;
        if (proxyToAdmin) {
            baseURL = Config.getConfig(appIdentifier.getAsPublicTenantIdentifier(), main).getOAuthProviderAdminServiceUrl();
        } else {
            baseURL = Config.getConfig(appIdentifier.getAsPublicTenantIdentifier(), main).getOAuthProviderPublicServiceUrl();
        }
        String fullUrl = baseURL + path;

        HttpRequestForOAuthProvider.Response response = HttpRequestForOAuthProvider.doGet(fullUrl, headers, queryParams);

        // Response transformations
        response.jsonResponse = Transformations.transformJsonResponseFromHydra(main, appIdentifier, response.jsonResponse);
        response.headers = Transformations.transformResponseHeadersFromHydra(main, appIdentifier, response.headers);

        checkNonSuccessResponse(response);

        if (camelToSnakeCaseConversion) {
            response.jsonResponse = convertSnakeCaseToCamelCaseRecursively(response.jsonResponse);
        }


        return response;
    }

    public static HttpRequestForOAuthProvider.Response doOAuthProxyFormPOST(Main main, AppIdentifier appIdentifier, Storage storage, String clientIdToCheck, String path, boolean proxyToAdmin, boolean camelToSnakeCaseConversion, Map<String, String> formFields, Map<String, String> headers) throws StorageQueryException, OAuthClientNotFoundException, TenantOrAppNotFoundException, FeatureNotEnabledException, InvalidConfigException, IOException, OAuthAPIException {
        checkForOauthFeature(appIdentifier, main);
        OAuthStorage oauthStorage = StorageUtils.getOAuthStorage(storage);

        if (camelToSnakeCaseConversion) {
            formFields = OAuth.convertCamelToSnakeCase(formFields);
        }

        if (clientIdToCheck != null) {
            oauthStorage.getOAuthClientById(appIdentifier, clientIdToCheck); // may throw OAuthClientNotFoundException
        }

        // Test-only: short-circuit the OAuth-provider HTTP round-trip with a deterministic response. Placed
        // after the client-existence check above so it does not mask that borrow (PLAN-017 / CORE-2).
        if (doOAuthProxyFormPOSTTestHook != null) {
            return doOAuthProxyFormPOSTTestHook.handle(path, proxyToAdmin, formFields);
        }

        // Request transformations
        formFields = Transformations.transformFormFieldsForHydra(formFields);
        headers = Transformations.transformRequestHeadersForHydra(headers);

        String baseURL;
        if (proxyToAdmin) {
            baseURL = Config.getConfig(appIdentifier.getAsPublicTenantIdentifier(), main).getOAuthProviderAdminServiceUrl();
        } else {
            baseURL = Config.getConfig(appIdentifier.getAsPublicTenantIdentifier(), main).getOAuthProviderPublicServiceUrl();
        }
        String fullUrl = baseURL + path;

        HttpRequestForOAuthProvider.Response response = HttpRequestForOAuthProvider.doFormPost(fullUrl, headers, formFields);

        // Response transformations
        response.jsonResponse = Transformations.transformJsonResponseFromHydra(main, appIdentifier, response.jsonResponse);
        response.headers = Transformations.transformResponseHeadersFromHydra(main, appIdentifier, response.headers);

        checkNonSuccessResponse(response);

        if (camelToSnakeCaseConversion) {
            response.jsonResponse = OAuth.convertSnakeCaseToCamelCaseRecursively(response.jsonResponse);
        }

        return response;
    }

    public static HttpRequestForOAuthProvider.Response doOAuthProxyJsonPOST(Main main, AppIdentifier appIdentifier, Storage storage, String clientIdToCheck, String path, boolean proxyToAdmin, boolean camelToSnakeCaseConversion, JsonObject jsonInput, Map<String, String> headers) throws StorageQueryException, OAuthClientNotFoundException, TenantOrAppNotFoundException, FeatureNotEnabledException, InvalidConfigException, IOException, OAuthAPIException {
        checkForOauthFeature(appIdentifier, main);
        OAuthStorage oauthStorage = StorageUtils.getOAuthStorage(storage);

        if (camelToSnakeCaseConversion) {
            jsonInput = convertCamelToSnakeCase(jsonInput);
        }

        if (clientIdToCheck != null) {
            oauthStorage.getOAuthClientById(appIdentifier, clientIdToCheck); // may throw OAuthClientNotFoundException
        }

        // Request transformations
        jsonInput = Transformations.transformJsonForHydra(jsonInput);
        headers = Transformations.transformRequestHeadersForHydra(headers);

        String baseURL;
        if (proxyToAdmin) {
            baseURL = Config.getConfig(appIdentifier.getAsPublicTenantIdentifier(), main).getOAuthProviderAdminServiceUrl();
        } else {
            baseURL = Config.getConfig(appIdentifier.getAsPublicTenantIdentifier(), main).getOAuthProviderPublicServiceUrl();
        }
        String fullUrl = baseURL + path;

        HttpRequestForOAuthProvider.Response response = HttpRequestForOAuthProvider.doJsonPost(fullUrl, headers, jsonInput);

        // Response transformations
        response.jsonResponse = Transformations.transformJsonResponseFromHydra(main, appIdentifier, response.jsonResponse);
        response.headers = Transformations.transformResponseHeadersFromHydra(main, appIdentifier, response.headers);

        checkNonSuccessResponse(response);

        if (camelToSnakeCaseConversion) {
            response.jsonResponse = convertSnakeCaseToCamelCaseRecursively(response.jsonResponse);
        }

        return response;
    }

    public static HttpRequestForOAuthProvider.Response doOAuthProxyJsonPUT(Main main, AppIdentifier appIdentifier, Storage storage, String clientIdToCheck, String path, boolean proxyToAdmin, boolean camelToSnakeCaseConversion, Map<String, String> queryParams, JsonObject jsonInput, Map<String, String> headers) throws StorageQueryException, OAuthClientNotFoundException, TenantOrAppNotFoundException, FeatureNotEnabledException, InvalidConfigException, IOException, OAuthAPIException {
        checkForOauthFeature(appIdentifier, main);
        OAuthStorage oauthStorage = StorageUtils.getOAuthStorage(storage);

        if (camelToSnakeCaseConversion) {
            queryParams = convertCamelToSnakeCase(queryParams);
            jsonInput = convertCamelToSnakeCase(jsonInput);
        }

        if (clientIdToCheck != null) {
            oauthStorage.getOAuthClientById(appIdentifier, clientIdToCheck); // may throw OAuthClientNotFoundException
        }

        // Request transformations
        jsonInput = Transformations.transformJsonForHydra(jsonInput);
        headers = Transformations.transformRequestHeadersForHydra(headers);

        String baseURL;
        if (proxyToAdmin) {
            baseURL = Config.getConfig(appIdentifier.getAsPublicTenantIdentifier(), main).getOAuthProviderAdminServiceUrl();
        } else {
            baseURL = Config.getConfig(appIdentifier.getAsPublicTenantIdentifier(), main).getOAuthProviderPublicServiceUrl();
        }
        String fullUrl = baseURL + path;

        HttpRequestForOAuthProvider.Response response = HttpRequestForOAuthProvider.doJsonPut(fullUrl, queryParams, headers, jsonInput);

        // Response transformations
        response.jsonResponse = Transformations.transformJsonResponseFromHydra(main, appIdentifier, response.jsonResponse);
        response.headers = Transformations.transformResponseHeadersFromHydra(main, appIdentifier, response.headers);

        checkNonSuccessResponse(response);

        if (camelToSnakeCaseConversion) {
            response.jsonResponse = convertSnakeCaseToCamelCaseRecursively(response.jsonResponse);
        }

        return response;
    }

    public static HttpRequestForOAuthProvider.Response doOAuthProxyJsonDELETE(Main main, AppIdentifier appIdentifier, Storage storage, String clientIdToCheck, String path, boolean proxyToAdmin, boolean camelToSnakeCaseConversion, Map<String, String> queryParams, JsonObject jsonInput, Map<String, String> headers) throws StorageQueryException, OAuthClientNotFoundException, TenantOrAppNotFoundException, FeatureNotEnabledException, InvalidConfigException, IOException, OAuthAPIException {
        checkForOauthFeature(appIdentifier, main);
        OAuthStorage oauthStorage = StorageUtils.getOAuthStorage(storage);

        if (camelToSnakeCaseConversion) {
            jsonInput = OAuth.convertCamelToSnakeCase(jsonInput);
        }

        if (clientIdToCheck != null) {
            oauthStorage.getOAuthClientById(appIdentifier, clientIdToCheck); // may throw OAuthClientNotFoundException
        }

        // Request transformations
        jsonInput = Transformations.transformJsonForHydra(jsonInput);
        headers = Transformations.transformRequestHeadersForHydra(headers);

        String baseURL;
        if (proxyToAdmin) {
            baseURL = Config.getConfig(appIdentifier.getAsPublicTenantIdentifier(), main).getOAuthProviderAdminServiceUrl();
        } else {
            baseURL = Config.getConfig(appIdentifier.getAsPublicTenantIdentifier(), main).getOAuthProviderPublicServiceUrl();
        }
        String fullUrl = baseURL + path;

        HttpRequestForOAuthProvider.Response response = HttpRequestForOAuthProvider.doJsonDelete(fullUrl, headers, queryParams, jsonInput);

        // Response transformations
        response.jsonResponse = Transformations.transformJsonResponseFromHydra(main, appIdentifier, response.jsonResponse);
        response.headers = Transformations.transformResponseHeadersFromHydra(main, appIdentifier, response.headers);

        checkNonSuccessResponse(response);

        if (camelToSnakeCaseConversion) {
            response.jsonResponse = OAuth.convertSnakeCaseToCamelCaseRecursively(response.jsonResponse);
        }

        return response;
    }

    private static final Pattern SAFE_CLIENT_ID = Pattern.compile("^[A-Za-z0-9._~-]+$");

    /**
     * Whether a caller chosen client id only uses characters that need no encoding (RFC 3986 unreserved
     * characters), so that the id is the same in every place it appears (paths, form fields, Basic auth).
     */
    public static boolean isSafeClientId(String clientId) {
        // "." and ".." are dot-segments: the OAuth provider's router would resolve /admin/clients/.. to /admin
        return clientId != null && SAFE_CLIENT_ID.matcher(clientId).matches() && !clientId.equals(".")
                && !clientId.equals("..");
    }

    /**
     * The OAuth provider admin path of a client. The client id is percent-encoded as a single path segment, so
     * that the OAuth provider resolves exactly the client whose app ownership was checked.
     */
    public static String getAdminClientPath(String clientId) {
        return "/admin/clients/" + URLEncoder.encode(clientId, StandardCharsets.UTF_8).replace("+", "%20");
    }

    /**
     * Whether a client object returned by the OAuth provider (after snake to camel case conversion) is the client
     * with the given id.
     */
    public static boolean isResponseForClient(JsonElement clientResponse, String clientId) {
        if (clientResponse == null || !clientResponse.isJsonObject()) {
            return false;
        }
        JsonObject client = clientResponse.getAsJsonObject();
        return client.has("clientId") && client.get("clientId").isJsonPrimitive()
                && client.get("clientId").getAsString().equals(clientId);
    }

    /**
     * The error the OAuth provider returns for a login/consent challenge it does not know. A challenge whose client
     * belongs to another app is reported with the same error, so that it is indistinguishable from an unknown one.
     */
    public static OAuthAPIException newChallengeNotFoundException() {
        return new OAuthAPIException("Not Found", "Unable to locate the requested resource", 404);
    }

    /**
     * The error the OAuth provider returns when client authentication fails (e.g. unknown client). A client of
     * another app is reported with the same error.
     */
    public static OAuthAPIException newInvalidClientException() {
        return new OAuthAPIException("invalid_client",
                "Client authentication failed (e.g., unknown client, no client authentication included, or " +
                        "unsupported authentication method).", 401);
    }

    /**
     * Fetches a login or consent request from the OAuth provider (challengeRequestPath is
     * /admin/oauth2/auth/requests/login or /admin/oauth2/auth/requests/consent) and makes sure that the OAuth
     * client of the request belongs to the given app. This must be called before a caller supplied challenge
     * is accepted or rejected, since the OAuth provider may be shared between apps.
     *
     * @throws OAuthAPIException if the OAuth provider returns an error for the challenge, or (with the same
     *                           error as for an unknown challenge) if its client is not a client of this app
     */
    public static void checkChallengeBelongsToApp(Main main, AppIdentifier appIdentifier, Storage storage,
                                                  String challengeRequestPath, Map<String, String> queryParams)
            throws StorageQueryException, TenantOrAppNotFoundException, FeatureNotEnabledException,
            InvalidConfigException, IOException, OAuthAPIException {
        HttpRequestForOAuthProvider.Response response;
        try {
            response = doOAuthProxyGET(main, appIdentifier, storage,
                    null, // the client is not known yet, it is checked below
                    challengeRequestPath, true, true, queryParams, new HashMap<>());
        } catch (OAuthClientNotFoundException e) {
            throw newChallengeNotFoundException();
        }

        String clientId = getChallengeClientId(response.jsonResponse);
        if (clientId == null) {
            throw newChallengeNotFoundException();
        }

        try {
            StorageUtils.getOAuthStorage(storage).getOAuthClientById(appIdentifier, clientId);
        } catch (OAuthClientNotFoundException e) {
            throw newChallengeNotFoundException();
        }
    }

    /**
     * The client id of a login/consent request returned by the OAuth provider (after snake to camel case
     * conversion), or null if the response has none.
     */
    public static String getChallengeClientId(JsonElement challengeResponse) {
        if (challengeResponse != null && challengeResponse.isJsonObject()) {
            JsonObject responseObject = challengeResponse.getAsJsonObject();
            if (responseObject.has("client") && responseObject.get("client").isJsonObject()) {
                JsonObject client = responseObject.getAsJsonObject("client");
                if (client.has("clientId") && client.get("clientId").isJsonPrimitive()) {
                    return client.get("clientId").getAsString();
                }
            }
        }
        return null;
    }

    private static void checkNonSuccessResponse(HttpRequestForOAuthProvider.Response response) throws OAuthAPIException, OAuthClientNotFoundException {
        if (response.statusCode >= 400) {
            String error = "unknown_error";
            String errorDescription = null;
            if (response.jsonResponse != null && response.jsonResponse.isJsonObject()) {
                JsonObject responseObject = response.jsonResponse.getAsJsonObject();
                if (responseObject.has("error") && responseObject.get("error").isJsonPrimitive()) {
                    error = responseObject.get("error").getAsString();
                }
                if (responseObject.has("error_description") && responseObject.get("error_description").isJsonPrimitive()) {
                    errorDescription = responseObject.get("error_description").getAsString();
                }
            }
            throw new OAuthAPIException(error, errorDescription, response.statusCode);
        }
    }

    public static String transformTokensInAuthRedirect(Main main, AppIdentifier appIdentifier, Storage storage, String url, String iss, JsonObject accessTokenUpdate, JsonObject idTokenUpdate, boolean useDynamicKey) {
        if (url.indexOf('#') == -1) {
            return url;
        }

        try {
            // Extract the part after '#'
            String fragment = url.substring(url.indexOf('#') + 1);

            // Parse the fragment as query parameters
            // Create a JsonObject from the params
            JsonObject jsonBody = new JsonObject();
            for (String param : fragment.split("&")) {
                String[] keyValue = param.split("=", 2);
                if (keyValue.length == 2) {
                    String key = keyValue[0];
                    String value = java.net.URLDecoder.decode(keyValue[1], StandardCharsets.UTF_8.toString());
                    jsonBody.addProperty(key, value);
                }
            }

            // Transform the tokens
            JsonObject transformedJson = transformTokens(main, appIdentifier, storage, jsonBody, iss, accessTokenUpdate, idTokenUpdate, useDynamicKey);

            // Reconstruct the query params
            StringBuilder newFragment = new StringBuilder();
            for (Map.Entry<String, JsonElement> entry : transformedJson.entrySet()) {
                if (newFragment.length() > 0) {
                    newFragment.append("&");
                }
                String encodedValue = java.net.URLEncoder.encode(entry.getValue().getAsString(), StandardCharsets.UTF_8.toString());
                newFragment.append(entry.getKey()).append("=").append(encodedValue);
            }

            // Reconstruct the URL
            String baseUrl = url.substring(0, url.indexOf('#'));
            return baseUrl + "#" + newFragment.toString();
        } catch (Exception e) {
            // If any exception occurs, return the original URL
            return url;
        }
    }

    public static JsonObject transformTokens(Main main, AppIdentifier appIdentifier, Storage storage, JsonObject jsonBody, String iss, JsonObject accessTokenUpdate, JsonObject idTokenUpdate, boolean useDynamicKey) throws IOException, JWTException, InvalidKeyException, NoSuchAlgorithmException, StorageQueryException, StorageTransactionLogicException, UnsupportedJWTSigningAlgorithmException, TenantOrAppNotFoundException, InvalidKeySpecException, JWTCreationException, InvalidConfigException {
        return transformTokens(main, appIdentifier, storage, jsonBody, iss, accessTokenUpdate, idTokenUpdate, useDynamicKey, null);
    }

    // warmedSigningKeys: when not null, token re-signing serves signing keys from that instance's in-memory cache
    // only and never triggers a key-cache refresh/creation (which would open its own transaction). The non-rotating
    // refresh handler calls this from inside its transaction with the instance it pre-warmed outside the
    // transaction, so this path holds no second pool connection (see OAuthTokenAPI#handleNonRotatingRefresh).
    public static JsonObject transformTokens(Main main, AppIdentifier appIdentifier, Storage storage, JsonObject jsonBody, String iss, JsonObject accessTokenUpdate, JsonObject idTokenUpdate, boolean useDynamicKey, @Nullable SigningKeys warmedSigningKeys) throws IOException, JWTException, InvalidKeyException, NoSuchAlgorithmException, StorageQueryException, StorageTransactionLogicException, UnsupportedJWTSigningAlgorithmException, TenantOrAppNotFoundException, InvalidKeySpecException, JWTCreationException, InvalidConfigException {
        String atHash = null;

        if (jsonBody.has("refresh_token")) {
            String refreshToken = jsonBody.get("refresh_token").getAsString();
            refreshToken = refreshToken.replace("ory_rt_", "st_rt_");
            jsonBody.addProperty("refresh_token", refreshToken);
        }

        if (jsonBody.has("access_token")) {
            String accessToken = jsonBody.get("access_token").getAsString();
            accessToken = OAuthToken.reSignToken(appIdentifier, main, accessToken, iss, accessTokenUpdate, null, OAuthToken.TokenType.ACCESS_TOKEN, useDynamicKey, 0, warmedSigningKeys);
            jsonBody.addProperty("access_token", accessToken);

            // Compute at_hash as per OAuth 2.0 standard
            // 1. Take the access token
            // 2. Hash it with SHA-256
            // 3. Take the left-most half of the hash
            // 4. Base64url encode it
            byte[] accessTokenBytes = accessToken.getBytes(StandardCharsets.UTF_8);
            MessageDigest digest = MessageDigest.getInstance("SHA-256");
            byte[] hash = digest.digest(accessTokenBytes);
            byte[] halfHash = Arrays.copyOf(hash, hash.length / 2);
            atHash = Base64.getUrlEncoder().withoutPadding().encodeToString(halfHash);
        }

        if (jsonBody.has("id_token")) {
            String idToken = jsonBody.get("id_token").getAsString();
            idToken = OAuthToken.reSignToken(appIdentifier, main, idToken, iss, idTokenUpdate, atHash, OAuthToken.TokenType.ID_TOKEN, useDynamicKey, 0, warmedSigningKeys);
            jsonBody.addProperty("id_token", idToken);
        }

        return jsonBody;
    }

    public static void addOrUpdateClient(Main main, AppIdentifier appIdentifier, Storage storage, String clientId, String clientSecret, boolean isClientCredentialsOnly, boolean enableRefreshTokenRotation)
            throws StorageQueryException, TenantOrAppNotFoundException, InvalidKeyException, NoSuchAlgorithmException, InvalidKeySpecException, NoSuchPaddingException, InvalidAlgorithmParameterException, IllegalBlockSizeException, BadPaddingException, InvalidConfigException {
        OAuthStorage oauthStorage = StorageUtils.getOAuthStorage(storage);
        clientSecret = encryptClientSecret(main, appIdentifier.getAsPublicTenantIdentifier(), clientSecret);
        oauthStorage.addOrUpdateOauthClient(appIdentifier, clientId, clientSecret, isClientCredentialsOnly, enableRefreshTokenRotation);
    }


    private static String encryptClientSecret(Main main, TenantIdentifier tenant, String clientSecret)
            throws InvalidConfigException, InvalidKeyException, NoSuchAlgorithmException, InvalidKeySpecException,
            NoSuchPaddingException, InvalidAlgorithmParameterException, IllegalBlockSizeException, BadPaddingException,
            TenantOrAppNotFoundException {
        if (clientSecret == null) {
            return null;
        }
        String key = Config.getConfig(tenant, main).getOAuthClientSecretEncryptionKey();
        clientSecret = Utils.encrypt(clientSecret, key);
        return clientSecret;
    }

    private static String decryptClientSecret(Main main,  TenantIdentifier tenant, String clientSecret)
            throws InvalidConfigException, InvalidKeyException, NoSuchAlgorithmException, InvalidKeySpecException,
            NoSuchPaddingException, InvalidAlgorithmParameterException, IllegalBlockSizeException, BadPaddingException,
            TenantOrAppNotFoundException {
        if (clientSecret == null) {
            return null;
        }
        String key = Config.getConfig(tenant, main).getOAuthClientSecretEncryptionKey();
        clientSecret = Utils.decrypt(clientSecret, key);
        return clientSecret;
    }

    public static boolean removeClient(Main main, AppIdentifier appIdentifier, Storage storage, String clientId) throws StorageQueryException {
        OAuthStorage oauthStorage = StorageUtils.getOAuthStorage(storage);
        return oauthStorage.deleteOAuthClient(appIdentifier, clientId);
    }

    public static List<OAuthClient> getClients(Main main, AppIdentifier appIdentifier, Storage storage, List<String> clientIds)
            throws StorageQueryException, InvalidKeyException, NoSuchAlgorithmException, InvalidKeySpecException,
            NoSuchPaddingException, InvalidAlgorithmParameterException, IllegalBlockSizeException, BadPaddingException,
            InvalidConfigException, TenantOrAppNotFoundException {
        OAuthStorage oauthStorage = StorageUtils.getOAuthStorage(storage);
        List<OAuthClient> finalResult = new ArrayList<>();
        List<OAuthClient> clients = oauthStorage.getOAuthClients(appIdentifier, clientIds);
        for (OAuthClient client : clients) {
            finalResult.add(new OAuthClient(client.clientId, decryptClientSecret(main, appIdentifier.getAsPublicTenantIdentifier(), client.clientSecret), client.isClientCredentialsOnly, client.enableRefreshTokenRotation));
        }
        return finalResult;
    }

    private static Map<String, String> convertCamelToSnakeCase(Map<String, String> queryParams) {
        Map<String, String> result = new HashMap<>();
        if (queryParams != null) {
            for (Map.Entry<String, String> entry : queryParams.entrySet()) {
                result.put(Utils.camelCaseToSnakeCase(entry.getKey()), entry.getValue());
            }
        }
        return result;
    }

    private static JsonObject convertCamelToSnakeCase(JsonObject queryParams) {
        JsonObject result = new JsonObject();
        for (Map.Entry<String, JsonElement> entry : queryParams.entrySet()) {
            result.add(Utils.camelCaseToSnakeCase(entry.getKey()), entry.getValue());
        }
        return result;
    }

    private static JsonElement convertSnakeCaseToCamelCaseRecursively(JsonElement jsonResponse) {
        if (jsonResponse == null) {
            return null;
        }

        if (jsonResponse.isJsonObject()) {
            JsonObject result = new JsonObject();
            for (Entry<String, JsonElement> entry: jsonResponse.getAsJsonObject().entrySet()) {
                String key = entry.getKey();
                JsonElement value = entry.getValue();
                if (value.isJsonObject()) {
                    value = convertSnakeCaseToCamelCaseRecursively(value.getAsJsonObject());
                }
                result.add(Utils.snakeCaseToCamelCase(key), value);
            }
            return result;
        } else if (jsonResponse.isJsonArray()) {
            JsonArray result = new JsonArray();
            for (JsonElement element : jsonResponse.getAsJsonArray()) {
                result.add(convertSnakeCaseToCamelCaseRecursively(element));
            }
            return result;
        }
        return jsonResponse;
    }

    public static void verifyAndUpdateIntrospectRefreshTokenPayload(Main main, AppIdentifier appIdentifier,
            Storage storage, JsonObject payload, String refreshToken, String clientId) throws StorageQueryException, TenantOrAppNotFoundException, FeatureNotEnabledException, InvalidConfigException, IOException {

        OAuthStorage oauthStorage = StorageUtils.getOAuthStorage(storage);

        if (!payload.get("active").getAsBoolean()) {
            return; // refresh token is not active
        }

        Transformations.transformExt(payload);
        payload.remove("ext");

        boolean isValid = !isTokenRevokedBasedOnPayload(oauthStorage, appIdentifier, payload);

        if (!isValid) {
            payload.entrySet().clear();
            payload.addProperty("active", false);

            try {
                // This overload resolves the client from storage (borrowing a connection); the revoke
                // round-trip itself is shared with the transaction-aware twin below.
                OAuthClient oAuthClient = OAuth.getOAuthClientById(main, appIdentifier, storage, clientId);
                revokeRefreshTokenAtProvider(main, appIdentifier, oauthStorage, refreshToken, oAuthClient,
                        oAuthClient.clientId);
            } catch (OAuthClientNotFoundException | InvalidKeyException | NoSuchAlgorithmException |
                    InvalidKeySpecException | NoSuchPaddingException | InvalidAlgorithmParameterException |
                    IllegalBlockSizeException | BadPaddingException e){
                //ignore
            }
        }
    }

    // Best-effort revocation of a refresh token that introspection has just found invalid, shared by both
    // verifyAndUpdateIntrospectRefreshTokenPayload overloads. The caller supplies the already-resolved
    // OAuthClient. A non-null clientIdToCheck makes doOAuthProxyFormPOST re-check the client in storage on a
    // pooled connection; a caller holding a transaction connection must check it on that connection itself
    // and pass null, or the check becomes a nested borrow.
    private static void revokeRefreshTokenAtProvider(Main main, AppIdentifier appIdentifier,
            OAuthStorage oauthStorage, String refreshToken, OAuthClient oAuthClient, String clientIdToCheck)
            throws StorageQueryException, TenantOrAppNotFoundException, FeatureNotEnabledException,
            InvalidConfigException, IOException {
        refreshToken = refreshToken.replace("st_rt_", "ory_rt_");
        Map<String, String> formFields = new HashMap<>();
        formFields.put("token", refreshToken);
        formFields.put("client_secret", oAuthClient.clientSecret);
        formFields.put("client_id", oAuthClient.clientId);

        try {
            doOAuthProxyFormPOST(
                 main, appIdentifier, oauthStorage,
                 clientIdToCheck,
                 "/oauth2/revoke", // path
                 false, // proxyToAdmin
                 false, // camelToSnakeCaseConversion
                 formFields,
                 new HashMap<>());
        } catch (OAuthAPIException | OAuthClientNotFoundException e){
            //ignore
        }
    }

    private static boolean isTokenRevokedBasedOnPayload(OAuthStorage oauthStorage, AppIdentifier appIdentifier, JsonObject payload) throws StorageQueryException {
        boolean revoked = true;
        if (payload.has("jti") && payload.has("gid")) {
            //access token
            revoked = oauthStorage.isOAuthTokenRevokedByJTI(appIdentifier, payload.get("gid").getAsString(), payload.get("jti").getAsString());
        } else {
            // refresh token
            revoked = oauthStorage.isOAuthTokenRevokedByGID(appIdentifier, payload.get("gid").getAsString());
        }
        return revoked;
    }

    // Transaction-aware twin of verifyAndUpdateIntrospectRefreshTokenPayload: runs the revoked-by-GID read on
    // the caller's already-open connection so the non-rotating refresh handler holds exactly one pool
    // connection for its whole DB lifetime. The already-loaded oauthClient is reused for the revoke round-trip
    // instead of re-fetching it from storage (which would borrow a second connection).
    public static void verifyAndUpdateIntrospectRefreshTokenPayload(Main main, AppIdentifier appIdentifier,
            OAuthSQLStorage oauthStorage, TransactionConnection con, JsonObject payload, String refreshToken,
            OAuthClient oauthClient) throws StorageQueryException, TenantOrAppNotFoundException,
            FeatureNotEnabledException, InvalidConfigException, IOException {

        if (!payload.get("active").getAsBoolean()) {
            return; // refresh token is not active
        }

        Transformations.transformExt(payload);
        payload.remove("ext");

        boolean isValid = !isTokenRevokedBasedOnPayload(oauthStorage, appIdentifier, con, payload);

        if (!isValid) {
            payload.entrySet().clear();
            payload.addProperty("active", false);

            // Check the client still exists on the caller's connection `con` (not a nested borrow), then skip the
            // proxy's own storage check by passing a null clientIdToCheck.
            try {
                oauthStorage.getOAuthClientById_Transaction(appIdentifier, con, oauthClient.clientId);
            } catch (OAuthClientNotFoundException e) {
                return; // client deleted meanwhile; nothing to revoke at the provider (same outcome as before)
            }
            revokeRefreshTokenAtProvider(main, appIdentifier, oauthStorage, refreshToken, oauthClient, null);
        }
    }

    private static boolean isTokenRevokedBasedOnPayload(OAuthSQLStorage oauthStorage, AppIdentifier appIdentifier,
            TransactionConnection con, JsonObject payload) throws StorageQueryException {
        if (payload.has("jti")) {
            // Access-token payload. The non-rotating refresh path only ever introspects refresh tokens (gid,
            // no jti), so this transaction-aware check is never reached with an access token. The sole
            // revoked-by-JTI storage method is non-transactional and would borrow a second pool connection,
            // defeating this fix's single-connection guarantee; there is deliberately no
            // isOAuthTokenRevokedByJTI_Transaction because nothing needs one. Fail loud rather than silently
            // re-introduce a nested connection if a caller ever routes an access token here.
            throw new IllegalStateException(
                    "transaction-aware refresh-token revocation check received an access-token (jti) payload");
        }
        // Refresh-token payload: run the revoked-by-GID existence check on the caller's connection.
        return oauthStorage.isOAuthTokenRevokedByGID_Transaction(appIdentifier, con,
                payload.get("gid").getAsString());
    }

    public static JsonObject introspectAccessToken(Main main, AppIdentifier appIdentifier, Storage storage,
            String token) throws StorageQueryException, StorageTransactionLogicException, TenantOrAppNotFoundException, UnsupportedJWTSigningAlgorithmException {
        try {
            OAuthStorage oauthStorage = StorageUtils.getOAuthStorage(storage);
            JsonObject payload = OAuthToken.getPayloadFromJWTToken(appIdentifier, main, token,
                    TokenVerifier.EntryPoint.INTROSPECTION);

            if (payload.has("stt") && payload.get("stt").getAsInt() == OAuthToken.TokenType.ACCESS_TOKEN.getValue()) {

                boolean isValid = !isTokenRevokedBasedOnPayload(oauthStorage, appIdentifier, payload);

                if (isValid) {
                    payload.addProperty("active", true);
                    payload.addProperty("token_type", "Bearer");
                    payload.addProperty("token_use", "access_token");
    
                    return payload;
                }
            }
            // else fallback to active: false

        } catch (TryRefreshTokenException e) {
            // fallback to active: false
        }

        JsonObject result = new JsonObject();
        result.addProperty("active", false);
        return result;
    }

    public static void revokeTokensForClientId(Main main, AppIdentifier appIdentifier, Storage storage, String clientId)
            throws StorageQueryException, TenantOrAppNotFoundException {
        OAuthStorage oauthStorage = StorageUtils.getOAuthStorage(storage);
        oauthStorage.revokeOAuthTokenByClientId(appIdentifier, clientId);
    }

    public static void revokeRefreshToken(Main main, AppIdentifier appIdentifier, Storage storage, String gid)
            throws StorageQueryException, NoSuchAlgorithmException, TenantOrAppNotFoundException {
        OAuthStorage oauthStorage = StorageUtils.getOAuthStorage(storage);
        oauthStorage.revokeOAuthTokenByGID(appIdentifier, gid);
    }

    public static final String REVOCATION_KEY_NOT_LOADED_DESCRIPTION =
            "The token can't be checked on this core instance yet. Retry in a few seconds.";

    /**
     * @throws OAuthAPIException temporarily_unavailable (503), when the token names an ES256, Ed25519 or Falcon-R3
     *                           key that this core instance has not loaded, and the instance loaded its keys too
     *                           recently to look again. Another instance may have created the key a moment ago, so
     *                           the token may be valid, and the caller must not read "revoked" for it.
     */
    public static void revokeAccessToken(Main main, AppIdentifier appIdentifier,
            Storage storage, String token) throws StorageQueryException, TenantOrAppNotFoundException, UnsupportedJWTSigningAlgorithmException, StorageTransactionLogicException, OAuthAPIException {
        try {
            OAuthStorage oauthStorage = StorageUtils.getOAuthStorage(storage);
            JsonObject payload = OAuthToken.getPayloadFromJWTToken(appIdentifier, main, token,
                    TokenVerifier.EntryPoint.REVOCATION);
            if (payload.has("stt") && payload.get("stt").getAsInt() == OAuthToken.TokenType.ACCESS_TOKEN.getValue()) {
                String jti = payload.get("jti").getAsString();
                String gid = payload.get("gid").getAsString();
                oauthStorage.revokeOAuthTokenByJTI(appIdentifier, gid, jti);
            }

        } catch (SigningKeyNotLoadedException e) {
            if (!SigningAlgorithm.RS256.getJwsAlg().equals(e.headerAlg)) {
                throw new OAuthAPIException("temporarily_unavailable", REVOCATION_KEY_NOT_LOADED_DESCRIPTION, 503);
            }
            // an RS256 key is never created on demand: an unknown kid is an invalid token, as before
        } catch (TryRefreshTokenException e) {
            // the token is already invalid or revoked, so ignore
        }
    }

        public static void revokeSessionHandle(Main main, AppIdentifier appIdentifier, Storage storage,
                String sessionHandle) throws StorageQueryException, TenantOrAppNotFoundException {
            OAuthStorage oauthStorage = StorageUtils.getOAuthStorage(storage);
            oauthStorage.revokeOAuthTokenBySessionHandle(appIdentifier, sessionHandle);
        }

    public static JsonObject verifyIdTokenAndGetPayload(Main main, AppIdentifier appIdentifier, Storage storage,
            String idToken) throws StorageQueryException, OAuthAPIException, TenantOrAppNotFoundException, UnsupportedJWTSigningAlgorithmException, StorageTransactionLogicException {
        try {
            return OAuthToken.getPayloadFromJWTToken(appIdentifier, main, idToken, TokenVerifier.EntryPoint.LOGOUT);
        } catch (TryRefreshTokenException e) {
            // invalid id token
            throw new OAuthAPIException("invalid_request", "The request is missing a required parameter, includes an invalid parameter value, includes a parameter more than once, or is otherwise malformed.", 400);
        }
    }

    public static String createLogoutRequestAndReturnRedirectUri(Main main, AppIdentifier appIdentifier, Storage storage, String clientId,
            String postLogoutRedirectionUri, String sessionHandle, String state)
            throws StorageQueryException, OAuthClientNotFoundException {
        
        OAuthStorage oauthStorage = StorageUtils.getOAuthStorage(storage);

        while (true) {
            try {
                String logoutChallenge = UUID.randomUUID().toString();
                oauthStorage.addOAuthLogoutChallenge(appIdentifier, logoutChallenge, clientId, postLogoutRedirectionUri, sessionHandle, state, System.currentTimeMillis());

                return "{apiDomain}/oauth/logout?logout_challenge=" + logoutChallenge;
            } catch (DuplicateOAuthLogoutChallengeException e) {
                // retry
            }
        }
    }

    public static String consumeLogoutChallengeAndGetRedirectUri(Main main, AppIdentifier appIdentifier, Storage storage, String challenge)
            throws StorageQueryException, OAuthAPIException, TenantOrAppNotFoundException {
        OAuthStorage oauthStorage = StorageUtils.getOAuthStorage(storage);
        OAuthLogoutChallenge logoutChallenge = oauthStorage.getOAuthLogoutChallenge(appIdentifier, challenge);

        if (logoutChallenge == null) {
            throw new OAuthAPIException("invalid_request", "Logout request not found", 400);
        }

        revokeSessionHandle(main, appIdentifier, oauthStorage, logoutChallenge.sessionHandle);

        if (logoutChallenge.postLogoutRedirectionUri != null) {
            String url = logoutChallenge.postLogoutRedirectionUri;
            if (logoutChallenge.state != null) {
                return url + "?state=" + logoutChallenge.state;
            } else {
                return url;
            }
        } else {
            return "{apiDomain}/fallbacks/logout/callback";
        }
    }

    public static void deleteLogoutChallenge(Main main, AppIdentifier appIdentifier, Storage storage, String challenge) throws StorageQueryException {
        OAuthStorage oauthStorage = StorageUtils.getOAuthStorage(storage);
        oauthStorage.deleteOAuthLogoutChallenge(appIdentifier, challenge);
    }

    public static OAuthClient getOAuthClientById(Main main, AppIdentifier appIdentifier, Storage storage,
        String clientId)
            throws OAuthClientNotFoundException, StorageQueryException, InvalidKeyException, NoSuchAlgorithmException,
            InvalidKeySpecException, NoSuchPaddingException, InvalidAlgorithmParameterException,
            IllegalBlockSizeException, BadPaddingException, InvalidConfigException, TenantOrAppNotFoundException {
        OAuthStorage oauthStorage = StorageUtils.getOAuthStorage(storage);
        OAuthClient client = oauthStorage.getOAuthClientById(appIdentifier, clientId);
        if (client.clientSecret != null) {
            client = new OAuthClient(client.clientId, decryptClientSecret(main, appIdentifier.getAsPublicTenantIdentifier(), client.clientSecret), client.isClientCredentialsOnly, client.enableRefreshTokenRotation);
        }
        return client;
    }

    public static String getInternalRefreshToken(Main main, AppIdentifier appIdentifier, Storage storage,
                                                 String externalRefreshToken) throws StorageQueryException {
        OAuthStorage oauthStorage = StorageUtils.getOAuthStorage(storage);
        String internalRefreshToken = oauthStorage.getRefreshTokenMapping(appIdentifier, externalRefreshToken);
        if (internalRefreshToken == null) {
            return externalRefreshToken;
        }
        return internalRefreshToken;
    }

    public static void createOrUpdateOauthSession(Main main, AppIdentifier appIdentifier, Storage storage,
                                                  String clientId, String gid, String externalRefreshToken, String internalRefreshToken,
                                                  String sessionHandle, String jti, long exp)
            throws StorageQueryException, OAuthClientNotFoundException {
        OAuthStorage oauthStorage = StorageUtils.getOAuthStorage(storage);
        oauthStorage.createOrUpdateOAuthSession(appIdentifier, gid, clientId, externalRefreshToken, internalRefreshToken,
                sessionHandle, jti, exp);
    }

    /**
     * Writes the OAuth session row of a token or auth request in one audited transaction on the OAuth storage (the
     * app's public-tenant storage), together with the request's activity event: in that transaction when the
     * session's tenant uses the same storage, otherwise in its own transaction on the session tenant's storage once
     * this one has committed (see {@link OAuthSessionActivity}). A failed event write fails the call.
     * <p>
     * For {@code client_credentials}, pass the payload of the issued access token as {@code m2mAccessTokenPayload}:
     * its M2M token stats row is written in the same transaction. Decode it before calling, so no signing-key read
     * borrows a connection while the transaction's is held.
     */
    public static void createOrUpdateOauthSession(Main main, AppIdentifier appIdentifier, Storage storage,
                                                  String clientId, String gid, String externalRefreshToken,
                                                  String internalRefreshToken, String sessionHandle, String jti,
                                                  long exp, @Nullable JsonObject m2mAccessTokenPayload,
                                                  ActivityEventType activityEventType)
            throws StorageQueryException, OAuthClientNotFoundException, TenantOrAppNotFoundException {
        OAuthSQLStorage oauthStorage = (OAuthSQLStorage) storage;
        OAuthSessionActivity activity = OAuthSessionActivity.of(main, appIdentifier, storage, sessionHandle,
                activityEventType);
        try {
            ((ActivityLogSQLStorage) storage).startAuditedTransaction(appIdentifier, con -> {
                try {
                    if (m2mAccessTokenPayload != null) {
                        oauthStorage.addOAuthM2MTokenForStats_Transaction(appIdentifier, con,
                                m2mAccessTokenPayload.get("client_id").getAsString(),
                                m2mAccessTokenPayload.get("iat").getAsLong(),
                                m2mAccessTokenPayload.get("exp").getAsLong());
                    }
                    oauthStorage.createOrUpdateOAuthSession_Transaction(appIdentifier, con, gid, clientId,
                            externalRefreshToken, internalRefreshToken, sessionHandle, jti, exp);
                } catch (OAuthClientNotFoundException e) {
                    throw new StorageTransactionLogicException(e);
                }
                return activity.inTransaction(con, null);
            });
        } catch (StorageTransactionLogicException e) {
            if (e.actualException instanceof OAuthClientNotFoundException) {
                throw (OAuthClientNotFoundException) e.actualException;
            }
            throw new IllegalStateException(e.actualException);
        }
        activity.afterCommit();
    }
}
