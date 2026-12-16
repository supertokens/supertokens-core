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

package io.supertokens.test.signingkeys;

import com.google.gson.JsonObject;
import io.supertokens.ProcessState;
import io.supertokens.jwt.JWTSigningFunctions;
import io.supertokens.pluginInterface.jwt.JWTAsymmetricSigningKeyInfo;
import io.supertokens.pluginInterface.jwt.JWTSigningKeyInfo;
import io.supertokens.signingkeys.SigningKeys;
import io.supertokens.signingkeys.algorithms.SigningAlgorithm;
import io.supertokens.signingkeys.algorithms.SigningKeyPair;
import io.supertokens.test.TestingProcessManager;
import io.supertokens.test.Utils;
import org.junit.AfterClass;
import org.junit.Before;
import org.junit.Rule;
import org.junit.Test;
import org.junit.rules.TestRule;

import java.util.HashMap;
import java.util.List;
import java.util.Map;

import static org.junit.Assert.assertArrayEquals;
import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertNotNull;
import static org.junit.Assert.assertTrue;

/**
 * RS256 through {@link SigningAlgorithm} against what a running core does today, for the core's own keys: the JWK
 * must be the one {@link SigningKeys#getJWKS()} serves, and the signature the one
 * {@link JWTSigningFunctions#createJWTToken} produces, byte for byte.
 */
public class Rs256ParityTest {
    @Rule
    public TestRule watchman = Utils.getOnFailure();

    @Rule
    public TestRule retryFlaky = Utils.retryFlakyTest();

    @AfterClass
    public static void afterTesting() {
        Utils.afterTesting();
    }

    @Before
    public void beforeEach() {
        Utils.reset();
    }

    @Test
    public void jwkIsByteIdenticalToTheOneTheJwksEndpointServes() throws Exception {
        String[] args = {"../"};
        TestingProcessManager.TestingProcess process = TestingProcessManager.startIsolatedProcess(args);
        assertNotNull(process.checkOrWaitForEvent(ProcessState.PROCESS_STATE.STARTED));

        SigningKeys signingKeys = SigningKeys.getInstance(process.getProcess());
        Map<String, String> todays = new HashMap<>();
        for (JsonObject jwk : signingKeys.getJWKS()) {
            todays.put(jwk.get("kid").getAsString(), jwk.toString());
        }
        // the static key and a dynamic key
        assertTrue(todays.size() >= 2);

        int compared = 0;
        List<JWTSigningKeyInfo> keys = signingKeys.getAllKeys();
        for (JWTSigningKeyInfo key : keys) {
            if (!(key instanceof JWTAsymmetricSigningKeyInfo)) {
                continue;
            }
            String jwk = SigningAlgorithm.RS256.toJwk(key.keyId,
                    SigningAlgorithm.RS256.parsePublicKey(((JWTAsymmetricSigningKeyInfo) key).publicKey)).toString();
            assertEquals(todays.get(key.keyId), jwk);

            // and from the stored string, as the key table has it
            assertEquals(todays.get(key.keyId), SigningAlgorithm.RS256.toJwk(key.keyId,
                    SigningAlgorithm.RS256.parseKeyPair(key.keyString).getPublicKey()).toString());
            compared++;
        }
        assertEquals(todays.size(), compared);

        process.kill();
        assertNotNull(process.checkOrWaitForEvent(ProcessState.PROCESS_STATE.STOPPED));
    }

    @Test
    public void signatureIsByteIdenticalToTheOneTheCoreProducesToday() throws Exception {
        String[] args = {"../"};
        TestingProcessManager.TestingProcess process = TestingProcessManager.startIsolatedProcess(args);
        assertNotNull(process.checkOrWaitForEvent(ProcessState.PROCESS_STATE.STARTED));

        SigningKeys signingKeys = SigningKeys.getInstance(process.getProcess());
        for (boolean useDynamicKey : new boolean[]{false, true}) {
            JsonObject payload = new JsonObject();
            payload.addProperty("customClaim", "customValue");
            String jws = JWTSigningFunctions.createJWTToken(process.getProcess(), "RS256", payload,
                    "http://localhost", 3600, useDynamicKey);

            String kid = SigningTestHelper.header(jws).get("kid").getAsString();
            JWTSigningKeyInfo key = signingKeys.getSigningKeyById(kid);
            assertNotNull(key);
            SigningKeyPair keyPair = SigningAlgorithm.RS256.parseKeyPair(key.keyString);

            // today's token verifies
            assertTrue(SigningAlgorithm.verifyJws(jws, keyPair.getPublicKey()));

            // and signing its header and payload again gives the signature it has
            byte[] signature = SigningAlgorithm.RS256.getJwtAlgorithm(keyPair.getPrivateKey())
                    .sign(SigningTestHelper.signingInput(jws));
            assertArrayEquals(SigningTestHelper.signature(jws), signature);
        }

        process.kill();
        assertNotNull(process.checkOrWaitForEvent(ProcessState.PROCESS_STATE.STOPPED));
    }
}
