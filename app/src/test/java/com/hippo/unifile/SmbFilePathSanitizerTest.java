package com.hippo.unifile;

import org.junit.Test;

import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertTrue;

public class SmbFilePathSanitizerTest {
    private static String clean(String name) {
        return SmbFile.sanitizeSmbComponent(name, SmbFile.MAX_SMB_COMPONENT_BYTES);
    }

    private static int bytes(String name) {
        return name.getBytes(StandardCharsets.UTF_8).length;
    }

    @Test public void keepsValidNamesAndMetadata() {
        for (String name : new String[] {
                "123-\u753b\u5eca\uff01\uff08\u6807\u9898\uff09", "a".repeat(200),
                ".ehviewer", ".thumb", ".nomedia", "00000001.webp"
        }) {
            assertEquals(name, clean(name));
        }
    }

    // Synthetic fixtures use the reported gid and byte length, not private titles.
    private static String reproduction(String gid, int han, int ascii) {
        return gid + "-" + "\u4e2d".repeat(han) + "a".repeat(ascii);
    }

    @Test public void trims217And255ByteGalleryNames() {
        for (String raw : new String[] {reproduction("4198613", 69, 2), reproduction("4331314", 82, 1)}) {
            String gid = raw.substring(0, 8);
            assertEquals(gid.startsWith("419") ? 217 : 255, bytes(raw));
            String expected = gid + "\u4e2d".repeat(64);
            assertEquals(200, bytes(expected));
            assertEquals(expected, clean(raw));
            assertEquals(expected, clean(expected));
            System.out.printf("%s: %d -> %d UTF-8 bytes, prefix intact%n", gid, bytes(raw), bytes(expected));
        }
    }

    @Test public void truncatesAtWholeCodePoint() {
        String emoji = "\ud83d\ude00";
        assertEquals("x".repeat(196) + emoji, clean("x".repeat(196) + emoji + "y"));
        assertEquals("x".repeat(197), clean("x".repeat(197) + emoji));
        assertEquals("xy" + emoji + "z", clean("x\ud800y" + emoji + "\udc00z"));
    }

    @Test public void stripsTrailingDotsAndSpacesBeforeAndAfterTruncation() {
        assertEquals(".nomedia", clean(".nomedia. . "));
        assertEquals("x".repeat(198), clean("x".repeat(198) + ". " + "\u4e2d"));
        assertEquals("x".repeat(193) + ".webp", clean("x".repeat(193) + ". " + "y".repeat(25) + ".webp"));
    }

    @Test public void stripsInvalidCharactersAndAvoidsEmptyOrDotSegments() {
        assertEquals("ab", clean("a\000\001\037\177:*?\"<>|\\/b"));
        assertEquals("_", clean("...   :"));
        assertEquals("_", clean(""));
        assertEquals("_", clean(".."));
    }

    @Test public void preservesRecognizedSuffixAndDoesNotTreatHiddenNamesAsExtensions() {
        assertEquals("x".repeat(195) + ".webp", clean("x".repeat(230) + ".webp"));
        assertEquals("x".repeat(189) + ".abcdef0123", clean("x".repeat(230) + ".abcdef0123"));
        assertEquals("x".repeat(200), clean("x".repeat(230) + ".abcdef01234"));
        assertEquals("x".repeat(200), clean("x".repeat(230) + ".\u56fe\u7247"));
        assertEquals("." + "x".repeat(199), clean("." + "x".repeat(230) + ".zip"));
        assertEquals("_.zip", SmbFile.sanitizeSmbComponent("\u4e2d\u6587.zip", 5));
    }

    @Test public void fastPathNeverProbes() {
        String path = "/parent/.ehviewer";
        assertEquals(path, SmbFile.resolvePath(path, path, "host|share|", new HashMap<>(),
                (p, leaf) -> { throw new AssertionError("unexpected probe: " + p); }));
    }

    @Test public void childUsesExistingLegacyParentAndCachesIt() {
        String original = "/" + "x".repeat(216);
        String safe = "/" + "x".repeat(200);
        Map<String, String> cache = new HashMap<>();
        List<String> calls = new ArrayList<>();
        SmbFile.LegacyProbe probe = (p, leaf) -> {
            assertFalse(leaf);
            calls.add(p);
            return true;
        };
        assertEquals(original + "/.ehviewer", SmbFile.resolvePath(original + "/.ehviewer",
                safe + "/.ehviewer", "host|one|", cache, probe));
        assertEquals(original + "/00000001.webp", SmbFile.resolvePath(original + "/00000001.webp",
                safe + "/00000001.webp", "host|one|", cache, probe));
        assertEquals(List.of(original), calls);
        assertEquals(safe + "/.ehviewer", SmbFile.resolvePath(original + "/.ehviewer",
                safe + "/.ehviewer", "host|two|", cache, (p, leaf) -> false));
    }

    @Test public void probesNestedLegacyNameOnlyInsideResolvedParent() {
        String first = "x".repeat(217);
        String second = "y".repeat(201);
        String safeFirst = "x".repeat(200);
        String safeSecond = "y".repeat(200);
        String raw = "/" + first + "/" + second;
        String safe = "/" + safeFirst + "/" + safeSecond;
        String resolved = SmbFile.resolvePath(raw, safe, "host|share|", new HashMap<>(), (p, leaf) -> {
            assertTrue(leaf);
            assertEquals("/" + safeFirst + "/" + second, p);
            return true;
        });
        assertEquals("/" + safeFirst + "/" + second, resolved);
    }

    @Test public void neverProbesIllegalNamesEvenAtLegacyLength() {
        String raw = "/" + "x".repeat(202) + ". ";
        String safe = "/" + "x".repeat(200);
        assertEquals(safe, SmbFile.resolvePath(raw, safe, "host|share|", new HashMap<>(),
                (p, leaf) -> { throw new AssertionError("unexpected probe: " + p); }));
    }

    @Test public void doesNotCacheFailedProbe() {
        String raw = "/" + "x".repeat(209);
        String safe = "/" + "x".repeat(200);
        Map<String, String> cache = new HashMap<>();
        try {
            SmbFile.resolvePath(raw, safe, "host|share|", cache, (p, leaf) -> {
                throw new IllegalStateException("mock transport failure");
            });
            throw new AssertionError("expected probe failure");
        } catch (IllegalStateException expected) {
            assertTrue(cache.isEmpty());
        }
        assertEquals(raw, SmbFile.resolvePath(raw, safe, "host|share|", cache, (p, leaf) -> true));
    }
}
