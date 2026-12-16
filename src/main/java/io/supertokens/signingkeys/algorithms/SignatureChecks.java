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

import java.math.BigInteger;
import java.security.AlgorithmParameters;
import java.security.GeneralSecurityException;
import java.security.Key;
import java.security.PublicKey;
import java.security.interfaces.ECKey;
import java.security.interfaces.EdECKey;
import java.security.spec.ECGenParameterSpec;
import java.security.spec.ECParameterSpec;
import java.util.Arrays;

/**
 * The checks the core runs on a key and a signature itself, before it hands them to the JDK or Bouncy Castle.
 * {@link SigningAlgorithm#verify} calls them first, and a signature that fails them reaches neither library.
 *
 * <p>
 * They only look at the key's type and at the signature's framing: lengths, a header byte and the range of the
 * integers. They are no substitute for the verification that follows.
 * </p>
 */
public final class SignatureChecks {

    /**
     * The order n of the P-256 group.
     */
    public static final BigInteger P256_ORDER = new BigInteger(
            "FFFFFFFF00000000FFFFFFFFFFFFFFFFBCE6FAADA7179E84F3B9CAC2FC632551", 16);

    /**
     * The order L of the Ed25519 group: 2^252 + 27742317777372353535851937790883648493.
     */
    public static final BigInteger ED25519_ORDER = BigInteger.ONE.shiftLeft(252)
            .add(new BigInteger("27742317777372353535851937790883648493"));

    /**
     * A raw ECDSA P-256 signature: R || S, 32 bytes each. An Ed25519 signature has the same length.
     */
    public static final int ES256_SIGNATURE_LENGTH = 64;
    public static final int ED25519_SIGNATURE_LENGTH = 64;

    /**
     * The round-3 Falcon-512 public key: the header byte 0x09 (0x00 + logn), then 896 bytes.
     */
    public static final int FALCON_R3_PUBLIC_KEY_LENGTH = 897;
    public static final byte FALCON_R3_PUBLIC_KEY_HEADER = 0x09;

    /**
     * A Falcon-512 signature in the compressed format: the header byte 0x39 (0x30 + logn), the 40-byte nonce, and a
     * body of at least 576 bytes (9 bits for each of the 512 coefficients) and at most the 648 bytes Bouncy Castle
     * produces.
     */
    public static final int FALCON_R3_SIGNATURE_MIN_LENGTH = 617;
    public static final int FALCON_R3_SIGNATURE_MAX_LENGTH = 689;
    public static final byte FALCON_R3_SIGNATURE_HEADER = 0x39;

    private static final ECParameterSpec P256 = p256Parameters();

    private SignatureChecks() {
    }

    /**
     * ES256: the key is on P-256, the signature is exactly 64 bytes (raw R || S, not DER), and r and s are both in
     * [1, n - 1]. The range check keeps out the all-zero signature of CVE-2022-21449 whatever the JDK does.
     */
    public static boolean es256(PublicKey publicKey, byte[] signature) {
        if (!isP256Key(publicKey) || signature == null || signature.length != ES256_SIGNATURE_LENGTH) {
            return false;
        }
        BigInteger r = new BigInteger(1, Arrays.copyOfRange(signature, 0, 32));
        BigInteger s = new BigInteger(1, Arrays.copyOfRange(signature, 32, 64));
        return r.signum() > 0 && r.compareTo(P256_ORDER) < 0 && s.signum() > 0 && s.compareTo(P256_ORDER) < 0;
    }

    /**
     * Ed25519: the key is Ed25519, the signature is exactly 64 bytes, and S (bytes 32 to 63, little-endian) is below
     * the group order L. A signature with S + L in place of S is therefore rejected (RFC 8032 section 5.1.7).
     */
    public static boolean ed25519(PublicKey publicKey, byte[] signature) {
        if (!isEd25519Key(publicKey) || signature == null || signature.length != ED25519_SIGNATURE_LENGTH) {
            return false;
        }
        byte[] sBigEndian = new byte[32];
        for (int i = 0; i < 32; i++) {
            sBigEndian[i] = signature[63 - i];
        }
        return new BigInteger(1, sBigEndian).compareTo(ED25519_ORDER) < 0;
    }

    /**
     * Falcon-R3: the key is a round-3 Falcon-512 public key, the signature is 617 to 689 bytes, and its first byte
     * says "compressed format, Falcon-512". The compressed body is not looked at: decoding it is Bouncy Castle's job.
     */
    public static boolean falconR3(byte[] publicKey, byte[] signature) {
        return isFalconR3PublicKey(publicKey) && signature != null
                && signature.length >= FALCON_R3_SIGNATURE_MIN_LENGTH
                && signature.length <= FALCON_R3_SIGNATURE_MAX_LENGTH
                && signature[0] == FALCON_R3_SIGNATURE_HEADER;
    }

    /**
     * Whether an EC key, public or private, is on P-256.
     */
    public static boolean isP256Key(Key key) {
        if (!(key instanceof ECKey)) {
            return false;
        }
        ECParameterSpec params = ((ECKey) key).getParams();
        return params != null
                && P256.getCurve().equals(params.getCurve())
                && P256.getGenerator().equals(params.getGenerator())
                && P256.getOrder().equals(params.getOrder())
                && P256.getCofactor() == params.getCofactor();
    }

    /**
     * Whether an Edwards-curve key, public or private, is an Ed25519 key (and not, say, Ed448).
     */
    public static boolean isEd25519Key(Key key) {
        return key instanceof EdECKey && "Ed25519".equalsIgnoreCase(((EdECKey) key).getParams().getName());
    }

    /**
     * Whether the bytes have the length and the header byte of a round-3 Falcon-512 public key. A Falcon-1024 key is
     * 1793 bytes starting 0x0A.
     */
    public static boolean isFalconR3PublicKey(byte[] publicKey) {
        return publicKey != null && publicKey.length == FALCON_R3_PUBLIC_KEY_LENGTH
                && publicKey[0] == FALCON_R3_PUBLIC_KEY_HEADER;
    }

    static ECParameterSpec p256Parameters() {
        try {
            AlgorithmParameters parameters = AlgorithmParameters.getInstance("EC");
            parameters.init(new ECGenParameterSpec("secp256r1"));
            ECParameterSpec spec = parameters.getParameterSpec(ECParameterSpec.class);
            if (!spec.getOrder().equals(P256_ORDER)) {
                throw new IllegalStateException("Unexpected secp256r1 parameters");
            }
            return spec;
        } catch (GeneralSecurityException e) {
            // every JDK has P-256
            throw new IllegalStateException(e);
        }
    }
}
