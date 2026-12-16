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

import org.jetbrains.annotations.TestOnly;

import java.util.concurrent.atomic.AtomicLong;

/**
 * Counts, for tests, how often this package reaches the expensive operations. Tests use the counts to prove that
 * something did not happen: that parsing a Falcon key signs nothing, that a token costs exactly one Falcon signature,
 * or that a signature rejected by {@link SignatureChecks} never reached the JDK or Bouncy Castle.
 */
public final class SigningOperationCounters {
    private static final AtomicLong FALCON_SIGNATURES = new AtomicLong();
    private static final AtomicLong LIBRARY_VERIFICATIONS = new AtomicLong();

    private SigningOperationCounters() {
    }

    static void countFalconSignature() {
        FALCON_SIGNATURES.incrementAndGet();
    }

    static void countLibraryVerification() {
        LIBRARY_VERIFICATIONS.incrementAndGet();
    }

    /**
     * How many Falcon signatures this JVM has generated, through the java-jwt algorithm or the pair check.
     */
    @TestOnly
    public static long getFalconSignatureCount() {
        return FALCON_SIGNATURES.get();
    }

    /**
     * How many times {@link SigningAlgorithm#verify} has handed a signature to {@code java.security.Signature} or to
     * Bouncy Castle. The Falcon pair check's verification counts too.
     */
    @TestOnly
    public static long getLibraryVerificationCount() {
        return LIBRARY_VERIFICATIONS.get();
    }
}
