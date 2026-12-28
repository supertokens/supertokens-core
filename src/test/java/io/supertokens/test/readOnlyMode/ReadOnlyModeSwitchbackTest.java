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
 *
 */

package io.supertokens.test.readOnlyMode;

import com.google.gson.JsonObject;
import io.supertokens.test.TestingProcessManager.TestingProcess;
import io.supertokens.test.readOnlyMode.ReadOnlyModeTestBase.Response;
import io.supertokens.utils.SemVer;
import io.supertokens.utils.Utils;
import org.junit.Test;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertNotEquals;
import static org.junit.Assert.assertNotNull;
import static org.junit.Assert.assertNull;

/**
 * What an out-of-order switchback means with the default configuration: while traffic moves from a read-only core
 * back to a read-write core, the read-write core rotates the refresh token A to B, and then the slower degraded
 * response from the read-only core reaches the client, carrying A again. A client whose SDK writes that response's
 * refresh token back next presents A to the read-write core, which has already rotated it out.
 */
public class ReadOnlyModeSwitchbackTest extends ReadOnlyModeTestBase {

    // Before 5.6: a refresh hands out a child of the current refresh token (the Go SDK speaks 3.1).
    private static final SemVer CDI_OF_AN_OLDER_VERSION = SemVer.v3_1;

    @Test
    public void aDegradedResponseHandsBackTheRefreshTokenItWasGiven() throws Exception {
        TestingProcess readWrite = startProcess();
        JsonObject session = createSession(readWrite.getProcess(), "user-degraded-echo", false);
        String original = refreshTokenOf(session);
        stop(readWrite);

        runNextProcessInReadOnlyMode();
        TestingProcess readOnly = startProcess();
        JsonObject degraded = assertOk(refresh(readOnly.getProcess(), original, null, false)).json();

        assertEquals("OK", degraded.get("status").getAsString());
        assertEquals(original, refreshTokenOf(degraded));
        stop(readOnly);
    }

    @Test
    public void aClientHoldingAgainTheTokenOfALateDegradedResponseRotatesTwiceWithinTheGracePeriod()
            throws Exception {
        TestingProcess readWrite = startProcess();
        JsonObject session = createSession(readWrite.getProcess(), "user-switchback-in-grace", false);
        String handle = handleOf(session);
        String a = refreshTokenOf(session);
        stop(readWrite);

        // The degraded response that will arrive late.
        runNextProcessInReadOnlyMode();
        TestingProcess readOnly = startProcess();
        String fromDegraded = refreshTokenOf(assertOk(refresh(readOnly.getProcess(), a, null, false)).json());
        assertEquals(a, fromDegraded);
        stop(readOnly);

        // Traffic is back on the read-write core, which rotates A to B.
        runNextProcessInReadWriteMode();
        TestingProcess backToReadWrite = startProcess();
        var readWriteAgain = backToReadWrite.getProcess();
        String b = refreshTokenOf(assertOk(refresh(readWriteAgain, a, null, false)).json());
        assertNotEquals(a, b);

        // The late degraded response leaves the client holding A again. Inside the default grace window, replaying
        // A is a second rotation rather than token theft: the session stays usable.
        JsonObject secondRotation = assertOk(refresh(readWriteAgain, fromDegraded, null, false)).json();
        assertEquals("OK", secondRotation.get("status").getAsString());
        String c = refreshTokenOf(secondRotation);
        assertNotEquals(b, c);
        assertNotNull(sessionRow(readWriteAgain, handle));
        stop(backToReadWrite);
    }

    @Test
    public void aClientHoldingAgainTheTokenOfALateDegradedResponseIsTokenTheftAfterTheGracePeriod()
            throws Exception {
        io.supertokens.test.Utils.setValueInConfig("refresh_token_rotation_grace_period", "0");
        TestingProcess readWrite = startProcess();
        JsonObject session = createSession(readWrite.getProcess(), "user-switchback-after-grace", false);
        String handle = handleOf(session);
        String a = refreshTokenOf(session);
        stop(readWrite);

        runNextProcessInReadOnlyMode();
        TestingProcess readOnly = startProcess();
        String fromDegraded = refreshTokenOf(assertOk(refresh(readOnly.getProcess(), a, null, false)).json());
        assertEquals(a, fromDegraded);
        stop(readOnly);

        runNextProcessInReadWriteMode();
        TestingProcess backToReadWrite = startProcess();
        var readWriteAgain = backToReadWrite.getProcess();
        String b = refreshTokenOf(assertOk(refresh(readWriteAgain, a, null, false)).json());
        assertNotEquals(a, b);
        Thread.sleep(10); // ensure the grace window (0 s long) has closed

        Response replay = refresh(readWriteAgain, fromDegraded, null, false);
        assertEquals(replay.body, 200, replay.status);
        assertEquals("TOKEN_THEFT_DETECTED", assertOk(replay).json().get("status").getAsString());
        assertNull(sessionRow(readWriteAgain, handle)); // the session is revoked
        stop(backToReadWrite);
    }

    @Test
    public void aClientReplayingTheTokenOfALateDegradedResponseIsRejectedOnlyAfterTheRotatedTokenWasUsed()
            throws Exception {
        TestingProcess readWrite = startProcess();
        var readWriteMain = readWrite.getProcess();
        JsonObject session = assertOk(post(readWriteMain, "/recipe/session",
                createSessionBody("user-switchback-legacy", false), CDI_OF_AN_OLDER_VERSION)).json();
        String handle = handleOf(session);
        String a = refreshTokenOf(session);
        stop(readWrite);

        runNextProcessInReadOnlyMode();
        TestingProcess readOnly = startProcess();
        String fromDegraded = refreshTokenOf(assertOk(post(readOnly.getProcess(), "/recipe/session/refresh",
                refreshBody(a, null, false, true), CDI_OF_AN_OLDER_VERSION)).json());
        assertEquals(a, fromDegraded);
        stop(readOnly);

        runNextProcessInReadWriteMode();
        TestingProcess backToReadWrite = startProcess();
        var readWriteAgain = backToReadWrite.getProcess();
        // The read-write core hands out a child B of A and leaves A as the session's current token in the database
        // until a refresh uses B.
        String b = refreshTokenOf(assertOk(post(readWriteAgain, "/recipe/session/refresh",
                refreshBody(a, null, false, true), CDI_OF_AN_OLDER_VERSION)).json());
        assertNotEquals(a, b);
        assertEquals(Utils.hashSHA256(Utils.hashSHA256(a)), sessionRow(readWriteAgain, handle).refreshTokenHash2);

        // The client holds A again, from the late degraded response. A is still the current token, so the replay is
        // accepted and hands out another child of A.
        JsonObject replay = assertOk(post(readWriteAgain, "/recipe/session/refresh",
                refreshBody(fromDegraded, null, false, true), CDI_OF_AN_OLDER_VERSION)).json();
        assertEquals("OK", replay.get("status").getAsString());
        assertNotEquals(b, refreshTokenOf(replay));

        // Once the token the read-write core handed out has been used, it is promoted and A is no longer current:
        // the same replay is now token theft.
        assertEquals("OK", assertOk(post(readWriteAgain, "/recipe/session/refresh",
                refreshBody(b, null, false, true), CDI_OF_AN_OLDER_VERSION)).json().get("status").getAsString());
        assertEquals(Utils.hashSHA256(Utils.hashSHA256(b)), sessionRow(readWriteAgain, handle).refreshTokenHash2);
        Response theft = post(readWriteAgain, "/recipe/session/refresh",
                refreshBody(fromDegraded, null, false, true), CDI_OF_AN_OLDER_VERSION);
        assertEquals(theft.body, 200, theft.status);
        assertEquals("TOKEN_THEFT_DETECTED", assertOk(theft).json().get("status").getAsString());
        stop(backToReadWrite);
    }
}
