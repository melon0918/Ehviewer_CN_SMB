package com.hippo.unifile;

import org.junit.Rule;
import org.junit.Test;
import org.junit.rules.TemporaryFolder;

import java.io.ByteArrayInputStream;
import java.io.File;
import java.io.FileOutputStream;
import java.io.IOException;
import java.nio.file.Files;
import java.util.Collections;
import java.util.HashMap;
import java.util.HashSet;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.LinkedBlockingQueue;
import java.util.List;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;

import static org.junit.Assert.*;

public class SmbReadCacheAndPrefetchTest {
    @Rule public TemporaryFolder folder = new TemporaryFolder();

    private static String key(String name) { return SmbReadCache.key("host|share|", name); }

    private static SmbReadCache.Loader data(byte value, int count) {
        return (file, limit) -> {
            if (count > limit) throw new SmbReadCache.TooLarge();
            try (FileOutputStream output = new FileOutputStream(file)) {
                for (int i = 0; i < count; i++) output.write(value);
            }
        };
    }

    private static byte[] read(SmbReadCache cache, String name, SmbReadCache.Loader load)
            throws IOException {
        try (java.io.FileInputStream input = cache.open(key(name), load)) {
            return input.readAllBytes();
        }
    }

    private static void waitFor(CountDownLatch latch) throws IOException {
        try {
            if (!latch.await(5, TimeUnit.SECONDS)) throw new IOException("test latch timed out");
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            throw new IOException(e);
        }
    }

    @Test public void boundedLruKeepsRecentlyReadImage() throws Exception {
        File path = folder.newFolder();
        SmbReadCache cache = new SmbReadCache(path, 6);
        read(cache, "one", data((byte) 1, 3));
        read(cache, "two", data((byte) 2, 3));
        assertArrayEquals(new byte[]{1,1,1}, read(cache, "one", (f, n) -> fail("cache miss")));
        read(cache, "three", data((byte) 3, 3));
        assertTrue(new File(path, key("one")).isFile());
        assertFalse(new File(path, key("two")).exists());
        assertTrue(new File(path, key("three")).isFile());
        assertEquals(6, new File(path, key("one")).length() + new File(path, key("three")).length());
    }

    @Test public void publishOnlyCompleteDataAndCleanOrphanStage() throws Exception {
        File path = folder.newFolder();
        File orphan = new File(path, key("old") + ".part.7");
        Files.write(orphan.toPath(), new byte[]{0});
        SmbReadCache cache = new SmbReadCache(path, 100);
        assertFalse(orphan.exists());
        for (boolean shortRead : new boolean[]{true, false}) {
            try {
                read(cache, "image", (file, limit) -> {
                    assertFalse(new File(path, key("image")).exists());
                    try (FileOutputStream output = new FileOutputStream(file)) {
                        if (shortRead) {
                            SmbReadCache.copyExactly(new ByteArrayInputStream(new byte[]{4}), output, 2);
                        } else {
                            output.write(6);
                            throw new IOException("simulated disconnect");
                        }
                    }
                });
                fail("expected failed copy");
            } catch (IOException expected) {
                assertEquals(0, path.list().length);
            }
        }
        assertArrayEquals(new byte[]{5,5}, read(cache, "image", data((byte) 5, 2)));
    }

    @Test public void overwriteAndSubtreeDeleteInvalidate() throws Exception {
        SmbReadCache cache = new SmbReadCache(folder.newFolder(), 100);
        read(cache, "image", data((byte) 1, 1));
        cache.invalidate(key("image"));
        assertArrayEquals(new byte[]{2}, read(cache, "image", data((byte) 2, 1)));
        cache.clear();
        assertArrayEquals(new byte[]{3}, read(cache, "image", data((byte) 3, 1)));
    }

    @Test public void invalidationRejectsAnInFlightStalePublish() throws Exception {
        File path = folder.newFolder();
        SmbReadCache cache = new SmbReadCache(path, 100);
        try {
            read(cache, "image", (file, limit) -> {
                data((byte) 8, 1).load(file, limit);
                cache.invalidate(key("image"));
            });
            fail("invalidated image published");
        } catch (IOException expected) {
            assertFalse(new File(path, key("image")).exists());
            assertEquals(0, path.list().length);
        }
    }

    @Test public void foregroundJoinsSameInFlightPrefetch() throws Exception {
        SmbReadCache cache = new SmbReadCache(folder.newFolder(), 100);
        CountDownLatch loaderStarted = new CountDownLatch(1);
        CountDownLatch release = new CountDownLatch(1);
        CountDownLatch foregroundStarted = new CountDownLatch(1);
        AtomicInteger copies = new AtomicInteger();
        ExecutorService pool = Executors.newFixedThreadPool(2);
        try {
            Future<?> bg = pool.submit(() -> {
                cache.prefetch(key("image"), (f, n) -> {
                    copies.incrementAndGet();
                    loaderStarted.countDown();
                    waitFor(release);
                    data((byte) 4, 2).load(f, n);
                });
                return null;
            });
            waitFor(loaderStarted);
            Future<byte[]> foreground = pool.submit(() -> {
                foregroundStarted.countDown();
                return read(cache, "image", (f, n) -> {
                    copies.incrementAndGet();
                    throw new IOException("duplicated");
                });
            });
            waitFor(foregroundStarted);
            assertFalse(foreground.isDone());
            release.countDown();
            assertArrayEquals(new byte[]{4,4}, foreground.get(5, TimeUnit.SECONDS));
            bg.get(5, TimeUnit.SECONDS);
            assertEquals(1, copies.get());
        } finally {
            release.countDown();
            pool.shutdownNow();
        }
    }

    @Test public void directoryCaseTtlLruAndWriteInvalidation() {
        SmbReadCache.Directories cache = new SmbReadCache.Directories(2, 60_000);
        SmbReadCache.Directory book = new SmbReadCache.Directory();
        book.add("00000005.WEBP", false);
        book.add("sibling", true);
        cache.put("host|share|/book", book, 10);
        assertEquals("00000005.WEBP", cache.get("host|share|/book", 11).lookup("00000005.webp"));
        assertEquals("sibling", book.lookup("SIBLING"));
        assertNull(book.lookup("00000006.jpg"));
        cache.invalidate("host|share|/book/00000006.jpg"); // create/write
        assertNull(cache.get("host|share|/book", 12));

        cache.put("host|share|/book", book, 20);
        cache.put("host|share|/book/sub", book, 20);
        cache.get("host|share|/book", 21);
        cache.put("host|share|/other", book, 22);
        assertNull(cache.get("host|share|/book/sub", 23)); // LRU
        cache.put("host|share|/book/sub", book, 24);
        cache.invalidate("host|share|/book"); // delete also affects child
        assertNull(cache.get("host|share|/book", 24));
        assertNull(cache.get("host|share|/book/sub", 24));

        cache.put("host|share|/other", book, 30);
        assertSame(book, cache.get("host|share|/other", 60_029));
        assertNull(cache.get("host|share|/other", 60_030));
        cache.put("host|share|/", book, 60_031);
        cache.invalidate("host|share|/top.jpg");
        assertNull(cache.get("host|share|/", 60_032));
    }

    @Test public void prefetchSelectsExactNamesAndHonorsZero() {
        SmbReadCache.Directory index = new SmbReadCache.Directory();
        index.add("00000006.PNG", false);
        index.add("00000007.webp", true);
        index.add("00000007.gif", false);
        index.add("00000008.webp", false);
        index.add("00000020.webp", false);
        index.add("00000021.webp", false);
        assertEquals(List.of("00000006.PNG", "00000007.gif", "00000008.webp"),
                index.nextImages("00000005.webp", 3));
        assertEquals(List.of("00000006.PNG", "00000007.gif", "00000008.webp", "00000020.webp", "00000021.webp"),
                index.nextImages("00000005.webp", 999));
        assertEquals(Collections.emptyList(), index.nextImages("00000005.webp", 0));
        assertFalse(SmbReadCache.isGalleryFile("12345678-a gallery title"));
        assertTrue(SmbReadCache.isGalleryFile(".EHVIEWER"));
    }

    @Test public void cacheLookupUsesOnlyChildNameUnderLongParent() {
        String parent = "/" + "x".repeat(255);
        String resolved = "/" + "x".repeat(200);
        SmbReadCache.Directories directories = new SmbReadCache.Directories(16, 300_000);
        SmbReadCache.Directory listing = new SmbReadCache.Directory();
        listing.add("00000020.WEBP", false);
        directories.put("host|share|" + resolved, listing, 0);
        assertNotEquals(parent, resolved);
        assertTrue(SmbFile.canLookupChildName("00000020.webp"));
        assertFalse(SmbFile.canLookupChildName("other/00000020.webp"));
        assertFalse(SmbFile.canLookupChildName("other\\00000020.webp"));
        assertFalse(SmbFile.canLookupChildName("00000020.webp."));
        assertEquals("00000020.WEBP",
                directories.get("host|share|" + resolved, 299_999).lookup("00000020.webp"));
        assertNull(directories.get("host|share|" + resolved, 300_000));
    }

    @Test public void prefetchSupportsSeventeenAndCapsAtTwenty() {
        SmbReadCache.Directory directory = new SmbReadCache.Directory();
        for (int page = 6; page <= 35; page++) {
            directory.add(String.format(java.util.Locale.ROOT, "%08d.webp", page), false);
        }
        assertEquals(17, directory.nextImages("00000005.webp", 17).size());
        assertEquals("00000022.webp", directory.nextImages("00000005.webp", 17).get(16));
        assertEquals(20, directory.nextImages("00000005.webp", 21).size());
    }

    private static void advance(SmbReadCache.Prefetcher prefetch, String gallery, int anchor,
            int count, SmbReadCache.Prefetcher.Planner planner) {
        prefetch.advance(prefetch.request(), gallery, anchor, count, planner);
    }

    @Test public void threeWorkersUseNearestPagesAndWaitForForeground() throws Exception {
        SmbReadCache.Prefetcher prefetch = new SmbReadCache.Prefetcher();
        LinkedBlockingQueue<Integer> dispatched = new LinkedBlockingQueue<>();
        CountDownLatch release = new CountDownLatch(1);
        SmbReadCache.Prefetcher.Planner planner = (anchor, count) -> {
            Map<Integer, SmbReadCache.Prefetcher.Page> pages = new HashMap<>();
            for (int i = anchor + count; i > anchor; i--) {
                final int page = i;
                pages.put(page, () -> { dispatched.add(page); waitFor(release); });
            }
            return pages;
        };
        prefetch.foregroundStarted();
        advance(prefetch, "a", 5, 6, planner);
        assertNull(dispatched.poll(120, TimeUnit.MILLISECONDS));
        prefetch.foregroundFinished();
        boolean paused = false;
        try {
            Set<Integer> first = new HashSet<>();
            for (int i = 0; i < 3; i++) first.add(dispatched.poll(5, TimeUnit.SECONDS));
            assertEquals(Set.of(6, 7, 8), first);
            prefetch.foregroundStarted();
            paused = true;
            release.countDown();
            assertNull(dispatched.poll(120, TimeUnit.MILLISECONDS));
        } finally {
            release.countDown();
            if (paused) prefetch.foregroundFinished();
        }
        Set<Integer> rest = new HashSet<>();
        for (int i = 0; i < 3; i++) rest.add(dispatched.poll(5, TimeUnit.SECONDS));
        assertEquals(Set.of(9, 10, 11), rest);
        prefetch.clear();
    }

    @Test public void cacheHitAndBackReadKeepWindowAndDoNotDuplicatePages() throws Exception {
        SmbReadCache.Prefetcher prefetch = new SmbReadCache.Prefetcher();
        SmbReadCache cache = new SmbReadCache(folder.newFolder(), 100);
        read(cache, "cached", data((byte) 3, 1));
        LinkedBlockingQueue<Integer> dispatched = new LinkedBlockingQueue<>();
        CountDownLatch release = new CountDownLatch(1);
        SmbReadCache.Prefetcher.Planner planner = (anchor, count) -> {
            Map<Integer, SmbReadCache.Prefetcher.Page> jobs = new HashMap<>();
            for (int i = anchor + 1; i <= anchor + count; i++) {
                final int page = i;
                jobs.put(page, () -> { dispatched.add(page); waitFor(release); });
            }
            return jobs;
        };
        advance(prefetch, "a", 5, 3, planner);
        try {
            Set<Integer> inFlight = new HashSet<>();
            for (int i = 0; i < 3; i++) inFlight.add(dispatched.poll(5, TimeUnit.SECONDS));
            assertEquals(Set.of(6, 7, 8), inFlight);
            try (java.io.FileInputStream stream = cache.openIfCached(key("cached"))) {
                assertNotNull(stream);
                assertEquals(3, stream.read());
                advance(prefetch, "a", 6, 3, planner);
                advance(prefetch, "a", 5, 3, (p, n) -> {
                    fail("back read replaced window");
                    return null;
                });
            }
        } finally {
            release.countDown();
        }
        assertEquals(Integer.valueOf(9), dispatched.poll(5, TimeUnit.SECONDS));
        assertNull(dispatched.poll(120, TimeUnit.MILLISECONDS));
        assertNull(cache.openIfCached(key("missing")));
        prefetch.clear();
    }

    @Test public void jumpAndGallerySwitchDropQueuedOldPages() throws Exception {
        SmbReadCache.Prefetcher prefetch = new SmbReadCache.Prefetcher();
        LinkedBlockingQueue<String> dispatched = new LinkedBlockingQueue<>();
        prefetch.foregroundStarted();
        try {
            advance(prefetch, "a", 5, 4, (p, n) -> Map.of(p + 1, () -> dispatched.add("old")));
            advance(prefetch, "a", 40, 4, (p, n) -> Map.of(p + 1, () -> dispatched.add("jump")));
        } finally {
            prefetch.foregroundFinished();
        }
        assertEquals("jump", dispatched.poll(5, TimeUnit.SECONDS));
        prefetch.foregroundStarted();
        try {
            advance(prefetch, "a", 41, 4, (p, n) -> Map.of(p + 1, () -> dispatched.add("old")));
            advance(prefetch, "b", 41, 4, (p, n) -> Map.of(p + 1, () -> dispatched.add("switch")));
        } finally {
            prefetch.foregroundFinished();
        }
        assertEquals("switch", dispatched.poll(5, TimeUnit.SECONDS));
        advance(prefetch, "b", 42, 0, (p, n) -> Map.of(p + 1, () -> dispatched.add("disabled")));
        assertNull(dispatched.poll(120, TimeUnit.MILLISECONDS));
        prefetch.clear();
    }
}
