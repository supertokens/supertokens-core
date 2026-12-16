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

import java.security.GeneralSecurityException;
import java.security.PrivateKey;
import java.security.Signature;

/**
 * Signs with Ed25519 through java-jwt, which has no algorithm for it. The name, and so the "alg" of the header, is
 * "Ed25519".
 *
 * <p>
 * It only signs: verification goes through {@link SigningAlgorithm#verify}.
 * </p>
 */
final class Ed25519JwtAlgorithm extends Algorithm {
    private final PrivateKey privateKey;

    Ed25519JwtAlgorithm(PrivateKey privateKey) {
        super(SigningAlgorithm.ED25519.getJwsAlg(), "Ed25519");
        this.privateKey = privateKey;
    }

    @Override
    public void verify(DecodedJWT jwt) {
        throw new UnsupportedOperationException("Use SigningAlgorithm.verifyJws");
    }

    @Override
    public byte[] sign(byte[] contentBytes) throws SignatureGenerationException {
        try {
            Signature signer = Signature.getInstance("Ed25519");
            signer.initSign(privateKey);
            signer.update(contentBytes);
            return signer.sign();
        } catch (GeneralSecurityException | RuntimeException e) {
            throw new SignatureGenerationException(this, e);
        }
    }
}
