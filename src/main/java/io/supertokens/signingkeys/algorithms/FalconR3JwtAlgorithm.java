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
package io.supertokens.signingkeys.algorithms;

import com.auth0.jwt.algorithms.Algorithm;
import com.auth0.jwt.exceptions.SignatureGenerationException;
import com.auth0.jwt.interfaces.DecodedJWT;
import org.bouncycastle.pqc.crypto.falcon.FalconPrivateKeyParameters;

/**
 * Signs with round-3 Falcon-512 through java-jwt, which has no algorithm for it. The name, and so the "alg" of the
 * header, is the collision-resistant identifier of {@link SigningAlgorithm#FALCON_R3}.
 *
 * <p>
 * It holds the parsed private key, so one signature is all a token costs. It only signs: verification goes through
 * {@link SigningAlgorithm#verify}.
 * </p>
 */
final class FalconR3JwtAlgorithm extends Algorithm {
    private final FalconPrivateKeyParameters privateKey;

    FalconR3JwtAlgorithm(FalconPrivateKeyParameters privateKey) {
        super(SigningAlgorithm.FALCON_R3.getJwsAlg(), "Falcon-512 (round 3)");
        this.privateKey = privateKey;
    }

    @Override
    public void verify(DecodedJWT jwt) {
        throw new UnsupportedOperationException("Use SigningAlgorithm.verifyJws");
    }

    @Override
    public byte[] sign(byte[] contentBytes) throws SignatureGenerationException {
        try {
            return FalconR3Primitives.sign(privateKey, contentBytes);
        } catch (RuntimeException e) {
            throw new SignatureGenerationException(this, e);
        }
    }
}
