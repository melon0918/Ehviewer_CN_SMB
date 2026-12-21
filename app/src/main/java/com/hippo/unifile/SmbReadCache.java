package com.hippo.unifile;

import java.io.File;
import java.io.FileInputStream;
import java.io.FileOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Comparator;
import java.util.HashMap;
import java.util.Iterator;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.FutureTask;
import java.util.TreeMap;
import java.util.Set;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/** Local SMB reader state. No Android or network dependencies. */
final class SmbReadCache {
    static final long MAX_BYTES = 128L * 1024 * 1024;
    static final int MAX_PREFETCH = 20;
    static final int COPY_BUFFER_SIZE = 65536;
    private static final Pattern IMAGE =
            Pattern.compile("^([0-9]{8})\\.(jpg|jpeg|png|gif|webp)$", Pattern.CASE_INSENSITIVE);
    private static final Pattern GALLERY_FILE =
            Pattern.compile("^(?:[0-9]{8}\\.[a-z0-9]+|\\.ehviewer|\\.thumb|comicinfo\\.xml)$",
                    Pattern.CASE_INSENSITIVE);
    private static final Pattern CACHE_KEY = Pattern.compile("[0-9a-f]{64}");

    interface Loader {
        void load(File staging, long limit) throws IOException;
    }

    static final class TooLarge extends IOException {
        TooLarge() { super("SMB image exceeds local cache budget"); }
    }

    private final File directory;
    private final long limit;
    private final LinkedHashMap<String, File> files = new LinkedHashMap<>(16, 0.75f, true);
    private final Map<String, Job> inFlight = new HashMap<>();
    private long bytes;

    SmbReadCache(File directory, long limit) throws IOException {
        this.directory = directory;
        this.limit = limit;
        if (!directory.isDirectory() && !directory.mkdirs() && !directory.isDirectory()) {
            throw new IOException("Can't create SMB read cache");
        }
        File[] found = directory.listFiles();
        if (found == null) throw new IOException("Can't enumerate SMB read cache");
        Arrays.sort(found, new Comparator<File>() {
            @Override public int compare(File a, File b) {
                return Long.compare(a.lastModified(), b.lastModified());
            }
        });
        for (File file : found) {
            if (!file.isFile()) continue;
            if (file.getName().matches("[0-9a-f]{64}\\.part\\..+")) {
                file.delete(); // Startup only; the singleton has not started copying yet.
            } else if (CACHE_KEY.matcher(file.getName()).matches()) {
                files.put(file.getName(), file);
                bytes += file.length();
            }
        }
        trimFor(0);
    }

    static String key(String scope, String path) {
        try {
            byte[] digest = MessageDigest.getInstance("SHA-256")
                    .digest((scope + path).getBytes(StandardCharsets.UTF_8));
            char[] result = new char[digest.length * 2];
            String hex = "0123456789abcdef";
            for (int i = 0; i < digest.length; i++) {
                result[2*i] = hex.charAt((digest[i] & 0xff) >>> 4);
                result[2*i+1] = hex.charAt(digest[i] & 15);
            }
            return new String(result);
        } catch (NoSuchAlgorithmException impossible) {
            throw new AssertionError(impossible);
        }
    }

    static void copyExactly(InputStream source, OutputStream target, long size) throws IOException {
        byte[] buffer = new byte[COPY_BUFFER_SIZE];
        for (long remaining = size; remaining > 0;) {
            int count = source.read(buffer, 0, (int) Math.min(buffer.length, remaining));
            if (count <= 0) throw new IOException("Incomplete SMB image");
            target.write(buffer, 0, count);
            remaining -= count;
        }
    }

    private synchronized void trimFor(long incoming) throws IOException {
        Iterator<Map.Entry<String, File>> it = files.entrySet().iterator();
        while (bytes + incoming > limit && it.hasNext()) {
            File oldest = it.next().getValue();
            long length = oldest.length();
            if (oldest.delete() || !oldest.exists()) {
                bytes -= length;
                it.remove();
            }
        }
        if (bytes + incoming > limit) throw new IOException("Can't free SMB cache space");
    }

    private final class Job {
        final FutureTask<File> task;

        Job(String key, Loader loader) {
            task = new FutureTask<>(() -> {
                File staging = File.createTempFile(key + ".part.", "", directory);
                try {
                    loader.load(staging, limit);
                    long length = staging.length();
                    if (length > limit) throw new TooLarge();
                    synchronized (SmbReadCache.this) {
                        if (inFlight.get(key) != this) throw new IOException("SMB image changed during read");
                        trimFor(length);
                        File target = new File(directory, key);
                        if (!staging.renameTo(target)) throw new IOException("Can't publish SMB image cache");
                        target.setLastModified(System.currentTimeMillis());
                        files.put(key, target);
                        bytes += length;
                        return target;
                    }
                } finally {
                    staging.delete();
                }
            });
        }
    }

    private File fetch(String key, Loader loader, boolean foreground) throws IOException {
        Job job;
        boolean owner;
        synchronized (this) {
            File existing = foreground ? files.get(key) : null;
            if (!foreground && files.containsKey(key)) {
                File cached = new File(directory, key);
                if (cached.isFile()) return null;
                existing = files.get(key);
            }
            if (existing != null && existing.isFile()) return existing;
            if (existing != null) {
                // Android may reclaim files from getCacheDir() while this process lives.
                files.remove(key);
                bytes = 0;
                for (File cached : files.values()) bytes += cached.length();
            }
            job = inFlight.get(key);
            if (!foreground && job != null) return null;
            owner = job == null;
            if (owner) {
                job = new Job(key, loader);
                inFlight.put(key, job);
            }
        }
        try {
            if (owner) job.task.run();
            return job.task.get(); // No monitor held while copying or waiting.
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            throw new IOException("SMB read interrupted", e);
        } catch (ExecutionException e) {
            Throwable cause = e.getCause();
            if (cause instanceof IOException) throw (IOException) cause;
            throw new IOException("SMB read failed", cause);
        } finally {
            if (owner) {
                synchronized (this) {
                    if (inFlight.get(key) == job) inFlight.remove(key);
                }
            }
        }
    }

    synchronized FileInputStream openIfCached(String key) {
        File file = files.get(key);
        if (file == null) return null;
        try {
            FileInputStream stream = new FileInputStream(file);
            file.setLastModified(System.currentTimeMillis());
            return stream;
        } catch (IOException e) {
            return null; // The OS may have reclaimed the cached file.
        }
    }

    FileInputStream open(String key, Loader loader) throws IOException {
        File file = fetch(key, loader, true);
        synchronized (this) {
            if (files.get(key) != file || !file.isFile()) throw new IOException("SMB cache entry changed");
            FileInputStream result = new FileInputStream(file);
            file.setLastModified(System.currentTimeMillis());
            return result;
        }
    }

    void prefetch(String key, Loader loader) throws IOException {
        fetch(key, loader, false);
    }

    synchronized void invalidate(String key) {
        inFlight.remove(key);
        File file = files.remove(key);
        if (file != null) {
            bytes -= file.length();
            if (!file.delete() && file.exists()) file.deleteOnExit();
        }
    }

    synchronized void clear() {
        inFlight.clear();
        for (File file : files.values()) {
            if (!file.delete() && file.exists()) file.deleteOnExit();
        }
        files.clear();
        bytes = 0;
    }

    static boolean isGalleryFile(String name) {
        return GALLERY_FILE.matcher(name).matches();
    }

    static boolean isImage(String name) {
        return IMAGE.matcher(name).matches();
    }

    static final class Directory {
        private final Map<String, String> files = new HashMap<>();
        private final Map<String, String> folders = new HashMap<>();

        void add(String name, boolean folder) {
            (folder ? folders : files).put(name.toLowerCase(Locale.ROOT), name);
        }

        String lookup(String name) {
            String folded = name.toLowerCase(Locale.ROOT);
            String file = files.get(folded);
            return file != null ? file : folders.get(folded);
        }

        List<String> nextImages(String current, int count) {
            ArrayList<String> result = new ArrayList<>();
            Matcher match = IMAGE.matcher(current);
            if (!match.matches()) return result;
            int page = Integer.parseInt(match.group(1));
            for (int i = 1; i <= Math.min(MAX_PREFETCH, count) && page + i <= 99999999; i++) {
                String index = String.format(Locale.ROOT, "%08d", page + i);
                for (String suffix : new String[]{"jpg", "jpeg", "png", "gif", "webp"}) {
                    String next = files.get(index + "." + suffix);
                    if (next != null) {
                        result.add(next);
                        break;
                    }
                }
            }
            return result;
        }
    }

    // Guarded by the SMB session lock at the call site (listing and mutations are serialized).
    static final class Directories {
        private final long ttlMs;
        private final int limit;
        private final LinkedHashMap<String, Entry> entries = new LinkedHashMap<>(16, 0.75f, true);

        private static final class Entry {
            final long observedAt;
            final Directory dir;
            Entry(long observedAt, Directory dir) { this.observedAt = observedAt; this.dir = dir; }
        }

        Directories(int limit, long ttlMs) {
            this.limit = limit;
            this.ttlMs = ttlMs;
        }

        Directory get(String path, long now) {
            Entry entry = entries.get(path);
            if (entry == null) return null;
            if (now - entry.observedAt >= ttlMs) {
                entries.remove(path);
                return null;
            }
            return entry.dir;
        }

        void put(String path, Directory dir, long now) {
            entries.put(path, new Entry(now, dir));
            if (entries.size() > limit) {
                Iterator<String> it = entries.keySet().iterator();
                it.next();
                it.remove();
            }
        }

        void invalidate(String path) {
            int slash = path.lastIndexOf('/');
            String parent = path.substring(0, slash == path.indexOf('/') ? slash + 1 : slash);
            entries.remove(parent);
            Iterator<String> it = entries.keySet().iterator();
            while (it.hasNext()) {
                String key = it.next();
                if (key.equals(path) || key.startsWith(path + "/")) it.remove();
            }
        }

        void clear() { entries.clear(); }
    }

    /** One prioritized window with up to three simultaneous downloads. */
    static final class Prefetcher {
        interface Planner { Map<Integer, Page> plan(int anchor, int count); }
        interface Page { void download() throws IOException; }
        private final TreeMap<Integer, Page> pending = new TreeMap<>();
        private final Set<Integer> issued = new HashSet<>();
        private String gallery;
        private int anchor;
        private int count;
        private int foreground;
        private int failures;
        private long generation;
        private long revision;
        private long latestRequest;
        private long requestSequence;
        private Planner planner;
        private boolean scheduledPlan;
        private boolean planning;
        private boolean started;

        synchronized long request() { return ++requestSequence; }

        synchronized void foregroundStarted() { foreground++; }

        synchronized void foregroundFinished() {
            foreground--;
            notifyAll();
        }

        synchronized void clear() {
            resetWindow();
            gallery = null;
            latestRequest = requestSequence;
            notifyAll();
        }

        private void resetWindow() {
            generation++;
            pending.clear();
            issued.clear();
            failures = 0;
            scheduledPlan = false;
        }

        synchronized void advance(long request, String context, int page, int size, Planner source) {
            if (request <= latestRequest) return;
            latestRequest = request;
            if (size < 1) {
                resetWindow();
                gallery = null;
                return;
            }
            size = Math.min(MAX_PREFETCH, size);
            boolean fresh = !context.equals(gallery) || Math.abs(page - anchor) > size;
            if (fresh) {
                resetWindow();
                gallery = context;
            } else if (page <= anchor && size == count) {
                return;
            }
            anchor = fresh ? page : Math.max(anchor, page);
            count = size;
            Iterator<Integer> it = pending.keySet().iterator();
            while (it.hasNext()) {
                int value = it.next();
                if (value <= anchor || value > anchor + count) it.remove();
            }
            it = issued.iterator();
            while (it.hasNext()) {
                if (it.next() <= anchor) it.remove();
            }
            planner = source;
            revision++;
            scheduledPlan = failures < 3;
            if (!started) {
                started = true;
                for (int i = 1; i <= 3; i++) {
                    Thread thread = new Thread(this::run, "SMB-prefetch-" + i);
                    thread.setDaemon(true);
                    thread.setPriority(Thread.MIN_PRIORITY);
                    thread.start();
                }
            }
            notifyAll();
        }

        private void run() {
            for (;;) {
                final long window;
                final long version;
                final int base;
                final int size;
                final Planner plan;
                final Page job;
                synchronized (this) {
                    // New work is admitted only when foreground has no network reads.
                    try {
                        while (foreground > 0 || (pending.isEmpty() && (!scheduledPlan || planning))) {
                            wait();
                        }
                    } catch (InterruptedException e) {
                        Thread.currentThread().interrupt();
                        return;
                    }
                    window = generation;
                    version = revision;
                    base = anchor;
                    size = count;
                    if (scheduledPlan && !planning) {
                        scheduledPlan = false;
                        planning = true;
                        plan = planner;
                        job = null;
                    } else {
                        plan = null;
                        Map.Entry<Integer, Page> next = pending.pollFirstEntry();
                        issued.add(next.getKey());
                        job = next.getValue();
                    }
                }
                if (plan != null) {
                    Map<Integer, Page> pages = null;
                    try {
                        pages = plan.plan(base, size);
                    } catch (RuntimeException ignored) {
                        // An optional directory refresh must not kill a worker.
                    } finally {
                        synchronized (this) {
                            planning = false;
                            if (pages != null && window == generation && version == revision
                                    && failures < 3) {
                                for (Map.Entry<Integer, Page> entry : pages.entrySet()) {
                                    int page = entry.getKey();
                                    if (page > anchor && page <= anchor + count && !issued.contains(page)) {
                                        pending.put(page, entry.getValue());
                                    }
                                }
                            }
                            notifyAll();
                        }
                    }
                } else {
                    boolean ok = false;
                    try {
                        job.download();
                        ok = true;
                    } catch (IOException | RuntimeException ignored) {
                        // The SMB adapter logs individual failures without paths or credentials.
                    } finally {
                        synchronized (this) {
                            if (generation == window && failures < 3) {
                                failures = ok ? 0 : failures + 1;
                                if (failures >= 3) {
                                    pending.clear();
                                    scheduledPlan = false;
                                }
                            }
                        }
                    }
                }
            }
        }
    }
}
