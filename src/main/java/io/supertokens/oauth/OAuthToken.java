package io.supertokens.oauth;

import com.auth0.jwt.exceptions.JWTCreationException;
import com.google.gson.JsonElement;
import com.google.gson.JsonObject;
import io.supertokens.Main;
import io.supertokens.exceptions.SigningKeyNotLoadedException;
import io.supertokens.exceptions.TryRefreshTokenException;
import io.supertokens.jwt.JWTSigningFunctions;
import io.supertokens.jwt.exceptions.UnsupportedJWTSigningAlgorithmException;
import io.supertokens.pluginInterface.exceptions.StorageQueryException;
import io.supertokens.pluginInterface.exceptions.StorageTransactionLogicException;
import io.supertokens.pluginInterface.jwt.JWTAsymmetricSigningKeyInfo;
import io.supertokens.pluginInterface.jwt.JWTSigningKeyInfo;
import io.supertokens.pluginInterface.multitenancy.AppIdentifier;
import io.supertokens.pluginInterface.multitenancy.exceptions.TenantOrAppNotFoundException;
import io.supertokens.session.jwt.JWT;
import io.supertokens.session.jwt.JWT.JWTException;
import io.supertokens.signingkeys.JWTSigningKey;
import io.supertokens.signingkeys.SigningKeys;
import io.supertokens.signingkeys.TokenVerifier;
import io.supertokens.signingkeys.algorithms.SigningPublicKey;
import io.supertokens.utils.Utils;

import javax.annotation.Nonnull;
import javax.annotation.Nullable;
import java.io.IOException;
import java.security.InvalidKeyException;
import java.security.KeyException;
import java.security.NoSuchAlgorithmException;
import java.security.spec.InvalidKeySpecException;
import java.util.*;

public class OAuthToken {
    public enum TokenType {
        ACCESS_TOKEN(1),
        ID_TOKEN(2);

        private final int value;

        TokenType(int value) {
            this.value = value;
        }

        public int getValue() {
            return value;
        }
    }

    private static Set<String> NON_OVERRIDABLE_TOKEN_PROPS = Set.of(
        "kid", "typ", "alg", "aud",
        "iss", "iat", "exp", "nbf", "jti", "ext",
        "sid", "rat", "at_hash", "gid",
        "client_id", "scp", "sub", "stt"
    );

    public static JsonObject getPayloadFromJWTToken(AppIdentifier appIdentifier,
            @Nonnull Main main, @Nonnull String token)
            throws TenantOrAppNotFoundException, TryRefreshTokenException, StorageQueryException,
            UnsupportedJWTSigningAlgorithmException, StorageTransactionLogicException {
        return getPayloadFromJWTToken(appIdentifier, main, token, TokenVerifier.EntryPoint.OTHER);
    }

    // The token is verified against the key its kid names. Tokens reach this without any prior check (revocation,
    // the logout idTokenHint), so a kid this instance has not loaded must stay cheap: it runs the throttled reload,
    // which reads storage at most once per app per interval and never waits on the refresh lock. If the reload
    // ran, the kid is looked up once more. If it did not, the token is refused with SigningKeyNotLoadedException:
    // its key may exist on another core instance.
    public static JsonObject getPayloadFromJWTToken(AppIdentifier appIdentifier,
            @Nonnull Main main, @Nonnull String token, TokenVerifier.EntryPoint entryPoint)
            throws TenantOrAppNotFoundException, TryRefreshTokenException, StorageQueryException,
            UnsupportedJWTSigningAlgorithmException, StorageTransactionLogicException {
        JWT.JWTPreParseInfo preParseJWTInfo = preParse(token);

        SigningKeys signingKeys = SigningKeys.getInstance(appIdentifier, main);
        SigningPublicKey publicKey = signingKeys.getVerificationKey(preParseJWTInfo.kid);
        if (publicKey == null) {
            if (!signingKeys.reloadIfStale()) {
                throw new SigningKeyNotLoadedException(preParseJWTInfo.alg);
            }
            publicKey = signingKeys.getVerificationKeyWithoutRefresh(preParseJWTInfo.kid);
            if (publicKey == null) {
                throw new TryRefreshTokenException("Key not found");
            }
        }

        return verifyAndGetPayload(appIdentifier, main, preParseJWTInfo, publicKey, entryPoint);
    }

    // The cache-only variant: it verifies against the keys warmedSigningKeys holds in memory and never loads, so a
    // caller holding a transaction connection never borrows a second one (see
    // SigningKeys#getAllKeysWithoutRefresh). warmedSigningKeys is the instance the caller warmed before opening its
    // transaction: looking the instance up here could find a new, empty one after a config change of the app.
    public static JsonObject getPayloadFromJWTToken(AppIdentifier appIdentifier,
            @Nonnull Main main, @Nonnull String token, @Nonnull SigningKeys warmedSigningKeys)
            throws TryRefreshTokenException {
        JWT.JWTPreParseInfo preParseJWTInfo = preParse(token);

        SigningPublicKey publicKey = warmedSigningKeys.getVerificationKeyWithoutRefresh(preParseJWTInfo.kid);
        if (publicKey == null) {
            throw new TryRefreshTokenException("Key not found");
        }

        return verifyAndGetPayload(appIdentifier, main, preParseJWTInfo, publicKey, TokenVerifier.EntryPoint.OTHER);
    }

    private static JWT.JWTPreParseInfo preParse(String token) throws TryRefreshTokenException {
        JWT.JWTPreParseInfo preParseJWTInfo;
        try {
            preParseJWTInfo = JWT.preParseJWTInfo(token);
        } catch (JWTException e) {
            // This basically should never happen, but it means, that the token structure is
            // wrong, can't verify
            throw new TryRefreshTokenException(e);
        }
        if (preParseJWTInfo.kid == null) {
            // a legacy session access token header: no OAuth token has one
            throw new TryRefreshTokenException("Key not found");
        }
        return preParseJWTInfo;
    }

    private static JsonObject verifyAndGetPayload(AppIdentifier appIdentifier, Main main,
                                                  JWT.JWTPreParseInfo preParseJWTInfo, SigningPublicKey publicKey,
                                                  TokenVerifier.EntryPoint entryPoint)
            throws TryRefreshTokenException {
        JWT.JWTInfo jwtInfo;
        try {
            jwtInfo = JWT.verifyJWTAndGetPayload(main, appIdentifier, preParseJWTInfo, publicKey, entryPoint);
        } catch (JWTException e) {
            throw new TryRefreshTokenException(e);
        }

        if (jwtInfo.payload.get("exp").getAsLong() * 1000 < System.currentTimeMillis()) {
            throw new TryRefreshTokenException("Access token expired");
        }

        return jwtInfo.payload;
    }

    public static String reSignToken(AppIdentifier appIdentifier, Main main, String token, String iss, JsonObject payloadUpdate, String atHash, TokenType tokenType, boolean useDynamicSigningKey, int retryCount) throws IOException, JWTException, InvalidKeyException, NoSuchAlgorithmException, StorageQueryException, StorageTransactionLogicException, UnsupportedJWTSigningAlgorithmException, TenantOrAppNotFoundException, InvalidKeySpecException,
            JWTCreationException {
        return reSignToken(appIdentifier, main, token, iss, payloadUpdate, atHash, tokenType, useDynamicSigningKey, retryCount, null);
    }

    // warmedSigningKeys: when not null, resolve the signing key from that instance's in-memory cache only and
    // never trigger a key-cache refresh/creation (which opens its own transaction). Callers that run inside an
    // existing storage transaction pass the instance they pre-warmed while holding no connection, so
    // signing never borrows a second pool connection. It has to be that instance: a config change of the app
    // replaces the app's SigningKeys with a new, empty one.
    public static String reSignToken(AppIdentifier appIdentifier, Main main, String token, String iss, JsonObject payloadUpdate, String atHash, TokenType tokenType, boolean useDynamicSigningKey, int retryCount, @Nullable SigningKeys warmedSigningKeys) throws IOException, JWTException, InvalidKeyException, NoSuchAlgorithmException, StorageQueryException, StorageTransactionLogicException, UnsupportedJWTSigningAlgorithmException, TenantOrAppNotFoundException, InvalidKeySpecException,
            JWTCreationException {
        JsonObject payload = JWT.getPayloadWithoutVerifying(token).payload;

        payload.addProperty("iss", iss);
        payload.addProperty("stt", tokenType.getValue());
        if (atHash != null) {
            payload.addProperty("at_hash", atHash);
        }

        if (tokenType == TokenType.ACCESS_TOKEN) {
            // we need to move rsub, tId and sessionHandle from ext to root
            Transformations.transformExt(payload);
        } else {
            if (payload.has("ext")) {
                JsonObject ext = payload.get("ext").getAsJsonObject();
                payload.addProperty("sid", ext.get("sessionHandle").getAsString());
            }
        }

        // This should only happen in the authorization code flow during the token exchange. (enforced on the api level)
        // Other flows (including later calls using the refresh token) will have the payloadUpdate defined.
        if (payloadUpdate == null) {
            if (tokenType == TokenType.ACCESS_TOKEN) {
                if (payload.has("ext") && payload.get("ext").isJsonObject()) {
                    payloadUpdate = payload.getAsJsonObject("ext").getAsJsonObject("initialPayload");
                    payload.remove("ext");
                }
            } else {
                payloadUpdate = payload.getAsJsonObject("initialPayload");
            }
        }
        payload.remove("ext");
        payload.remove("initialPayload");

        // We ensure that the gid is there
        // If it isn't that means that we are in a client_credentials (M2M) flow
        if (!payload.has("gid")) {
            payload.addProperty("gid", UUID.randomUUID().toString());
        }

        if (payloadUpdate != null) {
            for (Map.Entry<String, JsonElement> entry : payloadUpdate.entrySet()) {
                if (!NON_OVERRIDABLE_TOKEN_PROPS.contains(entry.getKey())) {
                    payload.add(entry.getKey(), entry.getValue());
                }
            }
        }

        SigningKeys signingKeys = warmedSigningKeys != null ? warmedSigningKeys
                : SigningKeys.getInstance(appIdentifier, main);
        JWTSigningKeyInfo keyToUse;
        if (useDynamicSigningKey) {
            keyToUse = Utils.getJWTSigningKeyInfoFromKeyInfo(
                    warmedSigningKeys != null
                            ? signingKeys.getLatestIssuedDynamicKeyWithoutRefresh()
                            : signingKeys.getLatestIssuedDynamicKey());
        } else {
            // getStaticKeyForAlgorithm already serves a cached key DB-free when the cache is warm; the
            // non-rotating refresh handler pre-warms it before opening the transaction.
            keyToUse = signingKeys.getStaticKeyForAlgorithm(JWTSigningKey.SupportedAlgorithms.RS256);
        }

        token = JWTSigningFunctions.createJWTToken(JWTSigningKey.SupportedAlgorithms.RS256, new HashMap<>(),
                    payload, null, payload.get("exp").getAsLong(), payload.get("iat").getAsLong(), keyToUse);
        return token;
    }
}
