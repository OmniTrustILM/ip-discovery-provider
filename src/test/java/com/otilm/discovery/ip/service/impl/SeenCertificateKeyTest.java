package com.otilm.discovery.ip.service.impl;

import java.nio.charset.StandardCharsets;
import java.security.NoSuchAlgorithmException;
import java.util.Random;
import org.junit.jupiter.api.Assertions;
import org.junit.jupiter.api.Test;

/**
 * A run keeps one key per unique certificate until it ends, so the key's size must not follow the certificate's. A
 * post-quantum certificate runs to several kilobytes, and to tens of kilobytes with SLH-DSA.
 */
class SeenCertificateKeyTest {

    @Test
    void keysALargeCertificateInTheSameSizeAsASmallOne() throws NoSuchAlgorithmException {
        String small = DiscoveryServiceImpl.seenKey(encoding(1_300, 1));
        String large = DiscoveryServiceImpl.seenKey(encoding(50_000, 1));

        Assertions.assertEquals(small.length(), large.length());
        Assertions.assertTrue(large.length() < 1_300, "the key outgrows the smallest certificate: " + large.length());
    }

    @Test
    void keysTheSameEncodingAlike() throws NoSuchAlgorithmException {
        Assertions
                .assertEquals(DiscoveryServiceImpl.seenKey(encoding(7_700, 7)),
                        DiscoveryServiceImpl.seenKey(encoding(7_700, 7)));
    }

    /**
     * The last byte, so a key built from a prefix of the encoding cannot pass.
     */
    @Test
    void keysEncodingsThatDifferOnlyInTheirLastByteApart() throws NoSuchAlgorithmException {
        byte[] first = encoding(50_000, 3);
        byte[] second = first.clone();
        second[second.length - 1] ^= 1;

        Assertions.assertNotEquals(DiscoveryServiceImpl.seenKey(first), DiscoveryServiceImpl.seenKey(second));
    }

    /**
     * The tests above also pass with a short hash, a 32-bit one included, in which a large run's certificates would
     * collide and go unstored. FIPS 180-2's test vector for "abc" pins the key to SHA-256.
     */
    @Test
    void keysAnEncodingByItsSha256Digest() throws NoSuchAlgorithmException {
        Assertions
                .assertEquals("ba7816bf8f01cfea414140de5dae2223b00361a396177a9cb410ff61f20015ad",
                        DiscoveryServiceImpl.seenKey("abc".getBytes(StandardCharsets.US_ASCII)));
    }

    private static byte[] encoding(int size, long seed) {
        byte[] bytes = new byte[size];
        new Random(seed).nextBytes(bytes);
        return bytes;
    }
}
