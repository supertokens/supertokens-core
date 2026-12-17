package io.supertokens.webserver.api.oauth;

import com.google.gson.JsonObject;
import io.supertokens.Main;
import io.supertokens.featureflag.exceptions.FeatureNotEnabledException;
import io.supertokens.jwt.exceptions.UnsupportedJWTSigningAlgorithmException;
import io.supertokens.multitenancy.exception.BadPermissionException;
import io.supertokens.oauth.HttpRequestForOAuthProvider;
import io.supertokens.oauth.OAuth;
import io.supertokens.pluginInterface.RECIPE_ID;
import io.supertokens.pluginInterface.Storage;
import io.supertokens.oauth.exceptions.OAuthAPIException;
import io.supertokens.pluginInterface.oauth.exception.OAuthClientNotFoundException;
import io.supertokens.pluginInterface.StorageUtils;
import io.supertokens.pluginInterface.exceptions.InvalidConfigException;
import io.supertokens.pluginInterface.exceptions.StorageQueryException;
import io.supertokens.pluginInterface.exceptions.StorageTransactionLogicException;
import io.supertokens.pluginInterface.multitenancy.AppIdentifier;
import io.supertokens.pluginInterface.multitenancy.exceptions.TenantOrAppNotFoundException;
import io.supertokens.utils.Utils;
import io.supertokens.webserver.InputParser;
import io.supertokens.webserver.WebserverAPI;
import jakarta.servlet.ServletException;
import jakarta.servlet.http.HttpServletRequest;
import jakarta.servlet.http.HttpServletResponse;

import java.io.IOException;
import java.net.URLDecoder;
import java.nio.charset.StandardCharsets;
import java.security.NoSuchAlgorithmException;
import java.util.HashMap;
import java.util.Map;

public class RevokeOAuthTokenAPI extends WebserverAPI {
    public RevokeOAuthTokenAPI(Main main){
        super(main, RECIPE_ID.OAUTH.toString());
    }

    @Override
    public String getPath() {
        return "/recipe/oauth/token/revoke";
    }

    @Override
    protected void doPost(HttpServletRequest req, HttpServletResponse resp) throws IOException, ServletException {
        JsonObject input = InputParser.parseJsonObjectOrThrowError(req);

        String token = InputParser.parseStringOrThrowError(input, "token", false);
        try {
            AppIdentifier appIdentifier = getAppIdentifier(req);
            Storage storage = enforcePublicTenantAndGetPublicTenantStorage(req);

            if (token.startsWith("st_rt_")) {
                token = OAuth.getInternalRefreshToken(main, appIdentifier, storage, token);

                String gid = null;
                long exp = -1;
                {
                    // introspect token to get gid
                    Map<String, String> formFields = new HashMap<>();
                    formFields.put("token", token);

                    HttpRequestForOAuthProvider.Response response = OAuthProxyHelper.proxyFormPOST(
                        main, req, resp,
                        appIdentifier,
                        storage,
                        null, // clientIdToCheck
                        "/admin/oauth2/introspect", // pathProxy
                        true, // proxyToAdmin
                        false, // camelToSnakeCaseConversion
                        formFields,
                        new HashMap<>() // headers
                    );

                    if (response != null) {
                        JsonObject finalResponse = response.jsonResponse.getAsJsonObject();
                        String clientId = null;
                        if (finalResponse.has("client_id")){
                            clientId = finalResponse.get("client_id").getAsString();
                        }

                        try {
                            OAuth.verifyAndUpdateIntrospectRefreshTokenPayload(main, appIdentifier, storage, finalResponse, token, clientId);
                            if (finalResponse.get("active").getAsBoolean()) {
                                gid = finalResponse.get("gid").getAsString();
                                exp = finalResponse.get("exp").getAsLong();
                            }
                        } catch (StorageQueryException | TenantOrAppNotFoundException |
                                    FeatureNotEnabledException | InvalidConfigException e) {
                            throw new ServletException(e);
                        }
                    }
                }

                // revoking refresh token

                String clientId, clientSecret;

                String authorizationHeader = InputParser.parseStringOrThrowError(input, "authorizationHeader", true);

                if (authorizationHeader != null) {
                    String[] parsedHeader;
                    try {
                        parsedHeader = Utils.convertFromBase64(authorizationHeader.replaceFirst("^Basic ", "").trim()).split(":");
                    } catch (RuntimeException e) {
                        throw new ServletException(new BadRequestException("authorizationHeader is not valid base64"));
                    }
                    if (parsedHeader.length != 2) {
                        throw new ServletException(new BadRequestException("authorizationHeader must contain clientId:clientSecret"));
                    }
                    try {
                        // the OAuth provider URL-decodes the client id from the Basic auth header (RFC 6749,
                        // section 2.3.1), so we do the same before checking that the client belongs to this app
                        clientId = URLDecoder.decode(parsedHeader[0], StandardCharsets.UTF_8);
                    } catch (RuntimeException e) {
                        throw new ServletException(new BadRequestException("authorizationHeader is not valid"));
                    }
                    clientSecret = parsedHeader[1];
                } else {
                    clientId = InputParser.parseStringOrThrowError(input, "client_id", false);
                    clientSecret = InputParser.parseStringOrThrowError(input, "client_secret", true);
                }


                Map<String, String> headers = new HashMap<>();
                if (authorizationHeader != null) {
                    headers.put("Authorization", authorizationHeader);
                }

                Map<String, String> formFields = new HashMap<>();
                formFields.put("token", token);
                formFields.put("client_id", clientId);
                if (clientSecret != null) {
                    formFields.put("client_secret", clientSecret);
                }

                try {
                    StorageUtils.getOAuthStorage(storage).getOAuthClientById(appIdentifier, clientId);
                } catch (OAuthClientNotFoundException e) {
                    // the client may belong to another app that uses the same OAuth provider. This is reported
                    // like an unknown client, as the OAuth provider would.
                    OAuthProxyHelper.handleOAuthAPIException(resp, OAuth.newInvalidClientException());
                    return;
                }

                HttpRequestForOAuthProvider.Response response = OAuthProxyHelper.proxyFormPOST(
                    main, req, resp,
                    getAppIdentifier(req),
                    enforcePublicTenantAndGetPublicTenantStorage(req),
                    clientId, //clientIdToCheck (already checked above, kept as a safeguard)
                    "/oauth2/revoke", // path
                    false, // proxyToAdmin
                    false, // camelToSnakeCaseConversion
                    formFields, // formFields
                    headers // headers
                );

                if (response != null) {
                    // Success response would mean that the clientId/secret has been validated
                    if (gid != null) {
                        try {
                            OAuth.revokeRefreshToken(main, appIdentifier, storage, gid);
                        } catch (StorageQueryException | NoSuchAlgorithmException e) {
                            throw new ServletException(e);
                        }
                    }

                    JsonObject finalResponse = new JsonObject();
                    finalResponse.addProperty("status", "OK");
                    super.sendJsonResponse(200, finalResponse, resp);
                }
            } else {
                // revoking access token
                try {
                    OAuth.revokeAccessToken(main, appIdentifier, storage, token);
                } catch (OAuthAPIException e) {
                    // the token's key is not loaded on this instance yet: the caller retries, and must not read
                    // OK for a token that was not revoked
                    OAuthProxyHelper.handleOAuthAPIException(resp, e);
                    return;
                }

                JsonObject response = new JsonObject();
                response.addProperty("status", "OK");
                super.sendJsonResponse(200, response, resp);
            }
        } catch (IOException | TenantOrAppNotFoundException | BadPermissionException | StorageQueryException |
                 UnsupportedJWTSigningAlgorithmException | StorageTransactionLogicException e) {
            throw new ServletException(e);
        }
    }
}
