/*
 *    Copyright (c) 2020, VRAI Labs and/or its affiliates. All rights reserved.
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

package io.supertokens.test;

import org.junit.AfterClass;
import org.junit.Before;
import org.junit.Rule;
import org.junit.Test;
import org.junit.rules.TestRule;

import java.net.MalformedURLException;
import java.util.UUID;

import static org.junit.Assert.*;

public class UtilsTest {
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
    public void encodeDecodeBase64WithUTF() {
        assert (io.supertokens.utils.Utils.convertFromBase64(
                        io.supertokens.utils.Utils.convertToBase64("łukasz 馬 / 马"))
                .equals("łukasz 馬 / 马"));
    }

    @Test
    public void pubPriKeyShouldHandleSemicolonSeparator() {
        io.supertokens.utils.Utils.PubPriKey parsed = new io.supertokens.utils.Utils.PubPriKey("pub;pri");

        assert (parsed.privateKey.equals("pri"));
        assert (parsed.publicKey.equals("pub"));
    }

    @Test
    public void pubPriKeyShouldHandleBarSeparator() {
        io.supertokens.utils.Utils.PubPriKey parsed = new io.supertokens.utils.Utils.PubPriKey("pub|pri");

        assert (parsed.privateKey.equals("pri"));
        assert (parsed.publicKey.equals("pub"));
    }

    @Test
    public void testNormalizeValidPhoneNumber() {
        {
            String inputPhoneNumber = "+1 650-555-1234";
            String expectedNormalizedPhoneNumber = "+16505551234";
            String actualNormalizedPhoneNumber = io.supertokens.utils.Utils.normalizeIfPhoneNumber(inputPhoneNumber);
            assertEquals(expectedNormalizedPhoneNumber, actualNormalizedPhoneNumber);
        }
        {
            String inputPhoneNumber = "+640223334444";
            String expectedNormalizedPhoneNumber = "+64223334444";
            String actualNormalizedPhoneNumber = io.supertokens.utils.Utils.normalizeIfPhoneNumber(inputPhoneNumber);
            assertEquals(expectedNormalizedPhoneNumber, actualNormalizedPhoneNumber);
        }
    }

    @Test
    public void testNormalizeInvalidPhoneNumber() {
        String inputPhoneNumber = "  johndoe@gmail.com  ";
        String expectedTrimmedPhoneNumber = inputPhoneNumber.trim();
        String actualNormalizedPhoneNumber = io.supertokens.utils.Utils.normalizeIfPhoneNumber(inputPhoneNumber);
        assertEquals(expectedTrimmedPhoneNumber, actualNormalizedPhoneNumber);
    }

    @Test
    public void testNormalizeNullPhoneNumber() {
        String inputPhoneNumber = null;
        assertNull(io.supertokens.utils.Utils.normalizeIfPhoneNumber(inputPhoneNumber));
    }

    @Test
    public void testNormalizeEmptyPhoneNumber() {
        // Test with an empty input
        String inputPhoneNumber = "";
        assertEquals("", io.supertokens.utils.Utils.normalizeIfPhoneNumber(inputPhoneNumber));
    }

    @Test
    public void testNormalizeWhitespacePhoneNumber() {
        // Test with a phone number containing only whitespace
        String inputPhoneNumber = "   ";
        assertEquals("", io.supertokens.utils.Utils.normalizeIfPhoneNumber(inputPhoneNumber));
    }

    @Test
    public void testUrlContainsWithoutSlash() throws MalformedURLException {
        String itShouldContain = "http://127.0.0.1/fallback/error?somerandom=123";
        String thisShouldBeContained = "http://127.0.0.1";

        assertTrue(io.supertokens.utils.Utils.containsUrl(itShouldContain,thisShouldBeContained, true));
    }

    @Test
    public void testUrlContainsWithSlash() throws MalformedURLException {
        String itShouldContain = "http://127.0.0.1/fallback/error?somerandom=123";
        String thisShouldBeContained = "http://127.0.0.1/";

        assertTrue(io.supertokens.utils.Utils.containsUrl(itShouldContain,thisShouldBeContained, true));
    }

    @Test
    public void testUrlContainsWithPort() throws MalformedURLException {
        String itShouldContain = "http://127.0.0.1:3000/fallback/error?somerandom=123";
        String thisShouldBeContained = "http://127.0.0.1:3000/";

        assertTrue(io.supertokens.utils.Utils.containsUrl(itShouldContain,thisShouldBeContained, true));
    }

    @Test
    public void testUrlContainsWithAndWithoutPort() throws MalformedURLException {
        String itShouldContain = "http://127.0.0.1:3000/fallback/error?somerandom=123";
        String thisShouldBeContained = "http://127.0.0.1";

        assertFalse(io.supertokens.utils.Utils.containsUrl(itShouldContain,thisShouldBeContained, true));
    }

    @Test
    public void testUrlContainsWithoutAndWithPort() throws MalformedURLException {
        String itShouldContain = "http://127.0.0.1/fallback/error?somerandom=123";
        String thisShouldBeContained = "http://127.0.0.1:4444";

        assertFalse(io.supertokens.utils.Utils.containsUrl(itShouldContain,thisShouldBeContained, true));
    }

    @Test
    public void testUrlContainsWhenProtocolDoesntMatter() throws MalformedURLException {
        String itShouldContain = "https://127.0.0.1/fallback/error?somerandom=123";
        String thisShouldBeContained = "http://127.0.0.1";

        assertTrue(io.supertokens.utils.Utils.containsUrl(itShouldContain,thisShouldBeContained, false));
    }

    @Test
    public void testUrlContainsCaseSensitive() throws MalformedURLException {
        String itShouldContain = "http://littlecat/fallback/error?somerandom=123";
        String thisShouldBeContained = "http://littleCat";

        assertFalse(io.supertokens.utils.Utils.containsUrl(itShouldContain,thisShouldBeContained, false));
    }

    @Test
    public void testSnakeCaseToCamelCase() {
        String original = "snake_case";
        String expectedResult = "snakeCase";
        String gotResult = io.supertokens.utils.Utils.snakeCaseToCamelCase(original);
        assertEquals(expectedResult, gotResult);
    }

    @Test
    public void testSnakeCaseToCamelCaseStartingWithSnake() {
        String original = "_snake_case";
        String expectedResult = "SnakeCase";
        String gotResult = io.supertokens.utils.Utils.snakeCaseToCamelCase(original);
        assertEquals(expectedResult, gotResult);
    }

    @Test
    public void testSnakeCaseToCamelCaseWithNull() {
        String original = null;
        String expectedResult = null;
        String gotResult = io.supertokens.utils.Utils.snakeCaseToCamelCase(original);
        assertEquals(expectedResult, gotResult);
    }

    @Test
    public void testSnakeCaseToCamelCaseNothingToDo() {
        String original = "snake";
        String expectedResult = "snake";
        String gotResult = io.supertokens.utils.Utils.snakeCaseToCamelCase(original);
        assertEquals(expectedResult, gotResult);
    }

    @Test
    public void testSnakeCaseToCamelCaseMultipleSnakes() {
        String original = "snake_case_multiple_snakes";
        String expectedResult = "snakeCaseMultipleSnakes";
        String gotResult = io.supertokens.utils.Utils.snakeCaseToCamelCase(original);
        assertEquals(expectedResult, gotResult);
    }

    @Test
    public void testCamelCaseToSnakeCase() {
        String original = "camelCased";
        String expectedResult = "camel_cased";
        String gotResult = io.supertokens.utils.Utils.camelCaseToSnakeCase(original);
        assertEquals(expectedResult, gotResult);
    }

    @Test
    public void testCamelCaseToSnakeCaseBigInitial() {
        String original = "CamelCased";
        String expectedResult = "camel_cased";
        String gotResult = io.supertokens.utils.Utils.camelCaseToSnakeCase(original);
        assertEquals(expectedResult, gotResult);
    }

    @Test
    public void testCamelCaseToSnakeCaseWithNull() {
        String original = null;
        String expectedResult = null;
        String gotResult = io.supertokens.utils.Utils.camelCaseToSnakeCase(original);
        assertEquals(expectedResult, gotResult);
    }
    @Test
    public void testCamelCaseToSnakeCaseMultipleCamels() {
        String original = "multipleCamelsInCamelCase";
        String expectedResult = "multiple_camels_in_camel_case";
        String gotResult = io.supertokens.utils.Utils.camelCaseToSnakeCase(original);
        assertEquals(expectedResult, gotResult);
    }
    @Test
    public void testCamelCaseToSnakeCaseNothingToDo() {
        String original = "nothing";
        String expectedResult = "nothing";
        String gotResult = io.supertokens.utils.Utils.camelCaseToSnakeCase(original);
        assertEquals(expectedResult, gotResult);
    }

    @Test
    public void uuidV7IsAVersion7RFCUUIDCarryingTheGivenTime() {
        long now = System.currentTimeMillis();
        String id = new io.supertokens.utils.IdGenerator.UUIDv7().next(now);

        UUID uuid = UUID.fromString(id);
        assertEquals(36, id.length());
        assertEquals(7, uuid.version());
        assertEquals(2, uuid.variant());
        assertEquals(now, uuid.getMostSignificantBits() >>> 16);
    }

    @Test
    public void uuidV7SortsInCreationOrderWithinTheSameMillisecond() {
        io.supertokens.utils.IdGenerator.UUIDv7 generator = new io.supertokens.utils.IdGenerator.UUIDv7();
        String previous = generator.next(1000);
        for (int i = 0; i < 200000; i++) {
            String next = generator.next(1000);
            assertTrue(previous.compareTo(next) < 0);
            previous = next;
        }
    }

    @Test
    public void uuidV7KeepsItsOrderWhenTheCounterRunsOutOrTheClockGoesBack() {
        io.supertokens.utils.IdGenerator.UUIDv7 generator = new io.supertokens.utils.IdGenerator.UUIDv7();
        String previous = generator.next(5000);
        // more IDs than the 26-bit counter holds, with the clock stuck and then set back
        for (int i = 0; i < (1 << 26) + 1000; i++) {
            String next = generator.next(i % 2 == 0 ? 5000 : 4000);
            if (previous.compareTo(next) >= 0) {
                fail(previous + " is not before " + next);
            }
            previous = next;
        }
        assertTrue(UUID.fromString(previous).getMostSignificantBits() >>> 16 > 5000);
        assertEquals(7, UUID.fromString(previous).version());
    }

    @Test
    public void uuidV7IsUniqueAndOrderedAcrossThreads() throws Exception {
        io.supertokens.utils.IdGenerator.UUIDv7 generator = new io.supertokens.utils.IdGenerator.UUIDv7();
        java.util.List<String> ids = java.util.Collections.synchronizedList(new java.util.ArrayList<>());
        Thread[] threads = new Thread[8];
        for (int t = 0; t < threads.length; t++) {
            threads[t] = new Thread(() -> {
                String previous = "";
                for (int i = 0; i < 20000; i++) {
                    String next = generator.next(System.currentTimeMillis());
                    assertTrue(previous.compareTo(next) < 0);
                    previous = next;
                    ids.add(next);
                }
            });
            threads[t].start();
        }
        for (Thread thread : threads) {
            thread.join();
        }
        assertEquals(160000, ids.size());
        assertEquals(160000, new java.util.HashSet<>(ids).size());
    }
}
