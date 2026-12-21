/*
 * Copyright 2024 The Ehviewer Project
 *
 * Licensed under the Apache License, Version 2.0 (the "License");
 * you may not use this file except in compliance with the License.
 * You may obtain a copy of the License at
 *
 *     http://www.apache.org/licenses/LICENSE-2.0
 *
 * Unless required by applicable law or agreed to in writing, software
 * distributed under the License is distributed on an "AS IS" BASIS,
 * WITHOUT WARRANTIES OR CONDITIONS OF ANY KIND, either express or implied.
 * See the License for the specific language governing permissions and
 * limitations under the License.
 */

package com.hippo.unifile;

import android.net.Uri;
import android.os.Handler;
import android.os.Looper;
import android.os.StrictMode;
import android.os.SystemClock;
import android.util.Log;
import android.webkit.MimeTypeMap;

import androidx.annotation.NonNull;
import androidx.annotation.Nullable;

import com.hierynomus.msdtyp.AccessMask;
import com.hierynomus.mserref.NtStatus;
import com.hierynomus.msfscc.FileAttributes;
import com.hierynomus.msfscc.fileinformation.FileBasicInformation;
import com.hierynomus.msfscc.fileinformation.FileIdBothDirectoryInformation;
import com.hierynomus.msfscc.fileinformation.FileStandardInformation;
import com.hierynomus.mssmb2.SMB2CreateDisposition;
import com.hierynomus.mssmb2.SMB2CreateOptions;
import com.hierynomus.mssmb2.SMB2ShareAccess;
import com.hierynomus.mssmb2.SMBApiException;
import com.hierynomus.smbj.share.DiskShare;
import com.hippo.ehviewer.client.SmbConnectionManager;

import java.io.File;
import java.io.FileInputStream;
import java.io.FileOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.util.ArrayList;
import java.util.EnumSet;
import java.util.HashMap;
import java.util.Iterator;
import java.util.List;
import java.util.Map;
import java.util.concurrent.TimeUnit;

public class SmbFile extends UniFile {

    private static final String TAG = SmbFile.class.getSimpleName();

    private static final long CONNECT_TIMEOUT_MS = TimeUnit.SECONDS.toMillis(15);
    private static final long READ_TIMEOUT_MS = TimeUnit.SECONDS.toMillis(30);

    static final int MAX_SMB_COMPONENT_BYTES = 200;
    private static final int MAX_LEGACY_COMPONENT_BYTES = 216;

    private static final Object sLock = new Object();
    private static SmbConnectionManager sSharedManager;
    private static String sConnectHost;
    private static String sConnectShare;
    private static String sConnectUsername;
    private static String sConnectPassword;
    private static volatile File sTempDir;
    private static SmbReadCache sReadCache;
    private static boolean sReadCacheUnavailable;
    private static long sShareGeneration;
    private static final SmbReadCache.Directories sDirEntriesCache =
            new SmbReadCache.Directories(16, 300_000);
    private static final SmbReadCache.Prefetcher sPrefetch = new SmbReadCache.Prefetcher();
    private static final Map<String, Integer> sWriters = new HashMap<>();

    public interface PrefetchCountProvider { int count(); }
    private static volatile PrefetchCountProvider sPrefetchCount = () -> 5;

    public static void setPrefetchCountProvider(@NonNull PrefetchCountProvider provider) {
        sPrefetchCount = provider;
    }

    private static SmbReadCache readCacheLocked() {
        if (sReadCache == null && sTempDir != null && !sReadCacheUnavailable) {
            try {
                sReadCache = new SmbReadCache(new File(sTempDir, "smb_read_cache"), SmbReadCache.MAX_BYTES);
            } catch (IOException e) {
                sReadCacheUnavailable = true;
                Log.w(TAG, "SMB disk cache unavailable; using temporary files");
            }
        }
        return sReadCache;
    }
    // All connection and resolution state is guarded by sLock.
    private static final Map<String, String> sResolvedPathCache = new HashMap<>();

    /**
     * Set the directory for SMB temporary files (e.g. context.getCacheDir()).
     * If not set, system default temp directory is used.
     */
    public static void setTempDir(@NonNull File dir) {
        synchronized (sLock) {
            if (!dir.equals(sTempDir)) {
                sTempDir = dir;
                sReadCache = null;
                sReadCacheUnavailable = false;
                sPrefetch.clear();
            }
        }
    }

    /**
     * Clean up leaked SMB temp files (files starting with "smb_").
     */
    public static void cleanTempFiles() {
        if (sTempDir == null) return;
        synchronized (sLock) {
            readCacheLocked(); // Initialization clears orphan .part files exactly once.
            File[] files = sTempDir.listFiles();
            if (files == null) return;
            for (File f : files) {
                if (f.isFile() && f.getName().startsWith("smb_") && f.getName().endsWith(".img")) {
                    f.delete();
                }
            }
        }
    }

    private final String mHost;
    private final String mShare;
    private final String mPath;
    private final String mSafePath;
    private final String mUsername;
    private final String mPassword;

    public SmbFile(@Nullable UniFile parent, @NonNull String host, @NonNull String share,
            @NonNull String path, @NonNull String username, @NonNull String password) {
        super(parent);
        mHost = host;
        mShare = share;
        mPath = normalizePath(path);
        mSafePath = sanitizeSmbPath(mPath);
        mUsername = username;
        mPassword = password;
    }

    @NonNull
    private static String normalizePath(@NonNull String path) {
        String normalized = path.replace('\\', '/').replaceAll("/+", "/");
        if (!normalized.startsWith("/")) {
            normalized = "/" + normalized;
        }
        return normalized.length() > 1 && normalized.endsWith("/")
                ? normalized.substring(0, normalized.length() - 1) : normalized;
    }

    private static boolean isForbidden(int cp) {
        return cp < 0x20 || cp == 0x7f || (cp >= 0xd800 && cp <= 0xdfff)
                || ":*?\"<>|\\/".indexOf(cp) >= 0;
    }

    private static boolean isTrailingChar(int cp) {
        return cp == ' ' || cp == '.';
    }

    private static int utf8Width(int cp) {
        return cp <= 0x7f ? 1 : cp <= 0x7ff ? 2 : cp <= 0xffff ? 3 : 4;
    }

    private static int utf8Length(String value) {
        int bytes = 0;
        for (int i = 0; i < value.length();) {
            int cp = value.codePointAt(i);
            bytes += utf8Width(cp);
            i += Character.charCount(cp);
        }
        return bytes;
    }

    private static String stripTrailing(String name) {
        int end = name.length();
        while (end > 0 && isTrailingChar(name.charAt(end - 1))) {
            end--;
        }
        return name.substring(0, end);
    }

    private static int extensionStart(String name) {
        int dot = name.lastIndexOf('.');
        int length = name.length() - dot - 1;
        if (name.charAt(0) == '.' || dot <= 0 || length < 1 || length > 10) {
            return name.length();
        }
        for (int i = dot + 1; i < name.length(); i++) {
            char c = name.charAt(i);
            if (!(c >= 'a' && c <= 'z' || c >= 'A' && c <= 'Z' || c >= '0' && c <= '9')) {
                return name.length();
            }
        }
        return dot;
    }

    static String sanitizeSmbComponent(String name, int maxUtf8Bytes) {
        if (maxUtf8Bytes < 1) throw new IllegalArgumentException("SMB byte limit must be positive");
        StringBuilder filtered = new StringBuilder(name.length());
        for (int i = 0; i < name.length();) {
            int cp = name.codePointAt(i);
            if (!isForbidden(cp)) filtered.appendCodePoint(cp);
            i += Character.charCount(cp);
        }
        String clean = stripTrailing(filtered.toString());
        if (clean.isEmpty()) return "_";
        if (utf8Length(clean) <= maxUtf8Bytes) return clean;

        int dot = extensionStart(clean);
        String suffix = clean.substring(dot);
        if (suffix.length() >= maxUtf8Bytes) {
            dot = clean.length();
            suffix = "";
        }
        int remaining = maxUtf8Bytes - suffix.length();
        int end = 0;
        while (end < dot) {
            int cp = clean.codePointAt(end);
            int width = utf8Width(cp);
            if (width > remaining) break;
            remaining -= width;
            end += Character.charCount(cp);
        }
        String stem = stripTrailing(clean.substring(0, end));
        return (stem.isEmpty() ? "_" : stem) + suffix;
    }

    private static String sanitizeSmbPath(String path) {
        if ("/".equals(path)) return path;
        StringBuilder safe = new StringBuilder(path.length());
        for (String segment : path.substring(1).split("/")) {
            safe.append('/').append(sanitizeSmbComponent(segment, MAX_SMB_COMPONENT_BYTES));
        }
        return safe.toString();
    }

    private static boolean canProbeLegacy(String name) {
        int bytes = utf8Length(name);
        if (bytes <= MAX_SMB_COMPONENT_BYTES || bytes > MAX_LEGACY_COMPONENT_BYTES
                || isTrailingChar(name.charAt(name.length() - 1))) {
            return false;
        }
        for (int i = 0; i < name.length();) {
            int cp = name.codePointAt(i);
            if (isForbidden(cp)) return false;
            i += Character.charCount(cp);
        }
        return true;
    }

    private static boolean legacyExists(DiskShare share, String path, boolean leaf) {
        try {
            return share.folderExists(path) || (leaf && share.fileExists(path));
        } catch (SMBApiException e) {
            // Some servers reject a missing over-limit name rather than returning not found.
            if (e.getStatus() == NtStatus.STATUS_OBJECT_NAME_INVALID
                    || e.getStatus() == NtStatus.STATUS_NAME_TOO_LONG) {
                return false;
            }
            throw e; // Never cache a fallback on transport or authorization failures.
        }
    }

    @FunctionalInterface
    interface LegacyProbe {
        boolean exists(String path, boolean leaf);
    }

    static String resolvePath(String raw, String safe, String scope,
                              Map<String, String> cache, LegacyProbe probe) {
        if (raw.equals(safe)) return raw;

        String[] original = raw.substring(1).split("/");
        String[] sanitized = safe.substring(1).split("/");
        String parent = "";
        for (int i = 0; i < original.length; i++) {
            String candidateRaw = parent + "/" + original[i];
            if (original[i].equals(sanitized[i])) {
                parent = candidateRaw;
                continue;
            }
            String key = scope + candidateRaw;
            String resolved = cache.get(key);
            if (resolved == null) {
                resolved = canProbeLegacy(original[i]) && probe.exists(candidateRaw, i == original.length - 1)
                        ? candidateRaw : parent + "/" + sanitized[i];
                cache.put(key, resolved);
            }
            parent = resolved;
        }
        return parent;
    }

    private String cacheScope() {
        return mHost + "|" + mShare + "|";
    }

    // Called only after opening the share, under sLock.
    private String resolvePath(DiskShare share) {
        return resolvePath(mPath, mSafePath, cacheScope(), sResolvedPathCache,
                (path, leaf) -> legacyExists(share, path, leaf));
    }

    private void invalidateResolvedSubtree(String path) {
        String scope = cacheScope();
        String key = scope + path;
        Iterator<Map.Entry<String, String>> it = sResolvedPathCache.entrySet().iterator();
        while (it.hasNext()) {
            Map.Entry<String, String> entry = it.next();
            if (entry.getKey().startsWith(scope)
                    && (entry.getKey().equals(key) || entry.getKey().startsWith(key + "/")
                    || entry.getValue().equals(path) || entry.getValue().startsWith(path + "/"))) {
                it.remove();
            }
        }
    }

    @Nullable
    private static String getTypeForName(@NonNull String name) {
        final int lastDot = name.lastIndexOf('.');
        if (lastDot >= 0) {
            final String extension = name.substring(lastDot + 1).toLowerCase();
            final String mime = MimeTypeMap.getSingleton().getMimeTypeFromExtension(extension);
            if (mime != null) {
                return mime;
            }
        }
        return "application/octet-stream";
    }

    /** Relax StrictMode for the current thread to permit SMB network I/O. */
    private static StrictMode.ThreadPolicy relaxStrictMode() {
        StrictMode.ThreadPolicy old = StrictMode.getThreadPolicy();
        StrictMode.setThreadPolicy(new StrictMode.ThreadPolicy.Builder(old).permitNetwork().build());
        return old;
    }

    /**
     * SMBJ surfaces transport failures as runtime exceptions (SMBRuntimeException /
     * TransportException) rather than IOException. Normalize so callers' catch(IOException)
     * handles them instead of the uncaught exception killing the process.
     */
    private static IOException asIOException(RuntimeException e) {
        return new IOException("SMB operation failed", e);
    }

    @NonNull
    private DiskShare getShare() throws IOException {
        if (sSharedManager != null && sSharedManager.isConnected()
                && mHost.equals(sConnectHost) && mShare.equals(sConnectShare)
                && mUsername.equals(sConnectUsername) && mPassword.equals(sConnectPassword)) {
            DiskShare share = sSharedManager.getShare();
            if (share != null) {
                return share;
            }
        }
        // Swap to new connection; delay cleanup of old to avoid killing in-flight I/O
        final SmbConnectionManager oldManager = sSharedManager;
        sSharedManager = new SmbConnectionManager();
        DiskShare share = sSharedManager.connectFast(mHost, mShare, mUsername, mPassword);
        if (mHost.equals(sConnectHost) && mShare.equals(sConnectShare)
                && (!mUsername.equals(sConnectUsername) || !mPassword.equals(sConnectPassword))
                && readCacheLocked() != null) {
            sReadCache.clear();
        }
        resetShareReadState();
        sConnectHost = mHost;
        sConnectShare = mShare;
        sConnectUsername = mUsername;
        sConnectPassword = mPassword;
        if (oldManager != null) {
            new Handler(Looper.getMainLooper()).postDelayed(() -> {
                synchronized (sLock) {
                    oldManager.disconnect();
                }
            }, 15000);
        }
        return share;
    }

    /**
     * Disconnect the shared SMB connection. Call when SMB is disabled or on app shutdown.
     */
    public static void disconnectShared() {
        synchronized (sLock) {
            if (sSharedManager != null) {
                sSharedManager.disconnect();
                sSharedManager = null;
            }
            sConnectHost = null;
            sConnectShare = null;
            sConnectUsername = null;
            sConnectPassword = null;
            if (sReadCache != null) sReadCache.clear();
            resetShareReadState();
        }
    }

    private static void resetShareReadState() {
        sResolvedPathCache.clear();
        sDirEntriesCache.clear();
        sPrefetch.clear();
        sShareGeneration++;
    }

    private static String parentOf(String path) {
        int slash = path.lastIndexOf('/');
        return slash <= 0 ? "/" : path.substring(0, slash);
    }

    private static String basename(String path) {
        return path.substring(path.lastIndexOf('/') + 1);
    }

    private void invalidateDirectory(String path) {
        sDirEntriesCache.invalidate(cacheScope() + path);
    }

    private void invalidateImage(String path) {
        if (SmbReadCache.isImage(basename(path)) && readCacheLocked() != null) {
            sReadCache.invalidate(SmbReadCache.key(cacheScope(), path));
        }
    }

    private void cacheListing(String path, List<FileIdBothDirectoryInformation> entries) {
        if (entries == null || entries.size() > 1000) return;
        SmbReadCache.Directory index = new SmbReadCache.Directory();
        long dirFlag = FileAttributes.FILE_ATTRIBUTE_DIRECTORY.getValue();
        for (FileIdBothDirectoryInformation entry : entries) {
            String name = entry.getFileName();
            if (!".".equals(name) && !"..".equals(name)) {
                index.add(name, (entry.getFileAttributes() & dirFlag) != 0);
            }
        }
        sDirEntriesCache.put(cacheScope() + path, index, SystemClock.elapsedRealtime());
    }

    private SmbReadCache.Directory galleryIndex(DiskShare share, String path, boolean fetch) {
        String key = cacheScope() + path;
        SmbReadCache.Directory index = sDirEntriesCache.get(key, SystemClock.elapsedRealtime());
        if (index == null && fetch && !"/".equals(path)) {
            cacheListing(path, share.list(path));
            index = sDirEntriesCache.get(key, SystemClock.elapsedRealtime());
        }
        return index;
    }

    @Nullable
    private String getParentPath() {
        if ("/".equals(mPath)) {
            return null;
        }
        int lastSlash = mPath.lastIndexOf('/');
        if (lastSlash <= 0) {
            return "/";
        }
        return mPath.substring(0, lastSlash);
    }

    @NonNull
    private String getChildPath(@NonNull String displayName) {
        return appendChild(mPath, displayName);
    }

    private static String appendChild(String parent, String name) {
        // Display names are single components, not paths. Preserve eligible legacy
        // names, but never let a slash turn a child operation into a path traversal.
        if (name.isEmpty() || name.indexOf('/') >= 0 || name.indexOf('\\') >= 0) {
            name = sanitizeSmbComponent(name, MAX_SMB_COMPONENT_BYTES);
        }
        return ("/".equals(parent) ? "" : parent) + "/" + name;
    }

    @Override
    @Nullable
    public UniFile createFile(@NonNull String displayName) {
        StrictMode.ThreadPolicy sp = relaxStrictMode();
        try {
            synchronized (sLock) {
                final SmbFile child = newChild(displayName);
                try {
                    DiskShare share = getShare();
                    String path = child.resolvePath(share);
                    invalidateImage(path);
                    com.hierynomus.smbj.share.File file = share.openFile(path,
                            EnumSet.of(AccessMask.GENERIC_WRITE),
                            EnumSet.of(FileAttributes.FILE_ATTRIBUTE_NORMAL),
                            EnumSet.of(SMB2ShareAccess.FILE_SHARE_READ),
                            SMB2CreateDisposition.FILE_SUPERSEDE,
                            EnumSet.of(SMB2CreateOptions.FILE_NON_DIRECTORY_FILE));
                    invalidateDirectory(path);
                    file.close();
                    return child;
                } catch (Exception e) {
                    Log.w(TAG, "Failed to createFile " + displayName + ": " + e.getMessage());
                    return null;
                }
            }
        } finally {
            StrictMode.setThreadPolicy(sp);
        }
    }

    @Override
    @Nullable
    public UniFile createDirectory(@NonNull String displayName) {
        StrictMode.ThreadPolicy sp = relaxStrictMode();
        try {
            synchronized (sLock) {
                final SmbFile child = newChild(displayName);
                try {
                    DiskShare share = getShare();
                    String path = child.resolvePath(share);
                    if (canProbeLegacy(path.substring(path.lastIndexOf('/') + 1))) {
                        // The original name was found. Do not try to create it again.
                        return share.folderExists(path) ? child : null;
                    }
                    share.mkdir(path);
                    invalidateDirectory(path);
                    return child;
                } catch (Exception e) {
                    Log.w(TAG, "Failed to createDirectory " + displayName + ": " + e.getMessage());
                    return null;
                }
            }
        } finally {
            StrictMode.setThreadPolicy(sp);
        }
    }

    @NonNull
    @Override
    public Uri getUri() {
        return Uri.parse("smb://" + mHost + "/" + mShare + mPath);
    }

    @Nullable
    @Override
    public String getName() {
        if ("/".equals(mPath)) {
            return mShare;
        }
        final int lastSlash = mPath.lastIndexOf('/');
        return mPath.substring(lastSlash + 1);
    }

    @Nullable
    @Override
    public String getType() {
        if (isDirectory()) {
            return null;
        }
        final String name = getName();
        return name != null ? getTypeForName(name) : null;
    }

    @Override
    public boolean isDirectory() {
        StrictMode.ThreadPolicy sp = relaxStrictMode();
        try {
            synchronized (sLock) {
                try {
                    DiskShare share = getShare();
                    return share.folderExists(resolvePath(share));
                } catch (Exception e) {
                    return false;
                }
            }
        } finally {
            StrictMode.setThreadPolicy(sp);
        }
    }

    @Override
    public boolean isFile() {
        StrictMode.ThreadPolicy sp = relaxStrictMode();
        try {
            synchronized (sLock) {
                try {
                    DiskShare share = getShare();
                    return share.fileExists(resolvePath(share));
                } catch (Exception e) {
                    return false;
                }
            }
        } finally {
            StrictMode.setThreadPolicy(sp);
        }
    }

    @Override
    public long lastModified() {
        StrictMode.ThreadPolicy sp = relaxStrictMode();
        try {
            synchronized (sLock) {
                try {
                    DiskShare share = getShare();
                    FileBasicInformation info = share.getFileInformation(resolvePath(share), FileBasicInformation.class);
                    return info.getLastWriteTime().toEpochMillis();
                } catch (Exception e) {
                    return -1;
                }
            }
        } finally {
            StrictMode.setThreadPolicy(sp);
        }
    }

    @Override
    public long length() {
        StrictMode.ThreadPolicy sp = relaxStrictMode();
        try {
            synchronized (sLock) {
                try {
                    DiskShare share = getShare();
                    FileStandardInformation info = share.getFileInformation(resolvePath(share), FileStandardInformation.class);
                    return info.getEndOfFile();
                } catch (Exception e) {
                    return -1;
                }
            }
        } finally {
            StrictMode.setThreadPolicy(sp);
        }
    }

    @Override
    public boolean canRead() {
        return exists();
    }

    @Override
    public boolean canWrite() {
        return exists();
    }

    private void ensureResolvedDir(DiskShare share, String path) {
        if ("/".equals(path) || share.folderExists(path)) return;
        int lastSlash = path.lastIndexOf('/');
        if (canProbeLegacy(path.substring(lastSlash + 1))) {
            // A previously resolved legacy directory disappeared outside this app.
            throw new IllegalStateException("Resolved legacy SMB directory no longer exists");
        }
        ensureResolvedDir(share, lastSlash <= 0 ? "/" : path.substring(0, lastSlash));
        share.mkdir(path);
        invalidateDirectory(path);
    }

    @Override
    public boolean ensureDir() {
        StrictMode.ThreadPolicy sp = relaxStrictMode();
        try {
            synchronized (sLock) {
                try {
                    DiskShare share = getShare();
                    ensureResolvedDir(share, resolvePath(share));
                    return true;
                } catch (Exception e) {
                    Log.w(TAG, "Failed to create directory " + mPath + ": " + e.getMessage());
                    return false;
                }
            }
        } finally {
            StrictMode.setThreadPolicy(sp);
        }
    }

    @Override
    public boolean ensureFile() {
        StrictMode.ThreadPolicy sp = relaxStrictMode();
        try {
            synchronized (sLock) {
                try {
                    DiskShare share = getShare();
                    String path = resolvePath(share);
                    if ("/".equals(path)) return false;
                    if (share.fileExists(path)) return true;
                    int lastSlash = path.lastIndexOf('/');
                    ensureResolvedDir(share, lastSlash <= 0 ? "/" : path.substring(0, lastSlash));
                    try (com.hierynomus.smbj.share.File file = share.openFile(path,
                            EnumSet.of(AccessMask.GENERIC_WRITE),
                            EnumSet.of(FileAttributes.FILE_ATTRIBUTE_NORMAL),
                            EnumSet.of(SMB2ShareAccess.FILE_SHARE_READ),
                            SMB2CreateDisposition.FILE_OPEN_IF,
                            EnumSet.of(SMB2CreateOptions.FILE_NON_DIRECTORY_FILE))) {
                        invalidateDirectory(path);
                        invalidateImage(path);
                        return true;
                    }
                } catch (Exception e) {
                    return false;
                }
            }
        } finally {
            StrictMode.setThreadPolicy(sp);
        }
    }

    @NonNull
    @Override
    public UniFile subFile(@NonNull String displayName) {
        return newChild(displayName);
    }

    private SmbFile newChild(String displayName) {
        return new SmbFile(this, mHost, mShare, getChildPath(displayName), mUsername, mPassword);
    }

    @Override
    public boolean delete() {
        if ("/".equals(mPath)) return false;
        StrictMode.ThreadPolicy sp = relaxStrictMode();
        try {
            synchronized (sLock) {
                try {
                    DiskShare share = getShare();
                    String path = resolvePath(share);
                    if (share.fileExists(path)) {
                        share.rm(path);
                        invalidateDirectory(path);
                        invalidateImage(path);
                        invalidateResolvedSubtree(path);
                        return true;
                    }
                    if (share.folderExists(path)) {
                        // Hashed disk filenames do not retain a parent index across restarts.
                        if (readCacheLocked() != null) sReadCache.clear();
                        invalidateDirectory(path);
                        deleteContents(share, path);
                        share.rmdir(path, true);
                        invalidateResolvedSubtree(path);
                        return true;
                    }
                    return false;
                } catch (Exception e) {
                    Log.w(TAG, "Failed to delete " + mPath + ": " + e.getMessage());
                    return false;
                }
            }
        } finally {
            StrictMode.setThreadPolicy(sp);
        }
    }

    private static void deleteContents(@NonNull DiskShare share, @NonNull String path) throws IOException {
        final List<FileIdBothDirectoryInformation> entries = share.list(path);
        if (entries == null) {
            return;
        }
        final long dirAttr = FileAttributes.FILE_ATTRIBUTE_DIRECTORY.getValue();
        for (FileIdBothDirectoryInformation entry : entries) {
            final String name = entry.getFileName();
            if (".".equals(name) || "..".equals(name)) {
                continue;
            }
            final String childPath = path + "/" + name;
            if ((entry.getFileAttributes() & dirAttr) != 0) {
                deleteContents(share, childPath);
                try {
                    share.rmdir(childPath, true);
                } catch (RuntimeException e) {
                    Log.w(TAG, "Failed to delete directory " + childPath + ": " + e.getMessage());
                }
            } else {
                try {
                    share.rm(childPath);
                } catch (RuntimeException e) {
                    Log.w(TAG, "Failed to delete file " + childPath + ": " + e.getMessage());
                }
            }
        }
    }

    @Override
    public boolean exists() {
        StrictMode.ThreadPolicy sp = relaxStrictMode();
        try {
            synchronized (sLock) {
                try {
                    DiskShare share = getShare();
                    String path = resolvePath(share);
                    return share.fileExists(path) || share.folderExists(path);
                } catch (Exception e) {
                    return false;
                }
            }
        } finally {
            StrictMode.setThreadPolicy(sp);
        }
    }

    @Nullable
    @Override
    public UniFile[] listFiles() {
        StrictMode.ThreadPolicy sp = relaxStrictMode();
        try {
            synchronized (sLock) {
                try {
                    DiskShare share = getShare();
                    String path = resolvePath(share);
                    final List<FileIdBothDirectoryInformation> entries = share.list(path);
                    cacheListing(path, entries);
                    if (entries == null) {
                        return null;
                    }
                    final List<UniFile> results = new ArrayList<>();
                    for (FileIdBothDirectoryInformation entry : entries) {
                        final String name = entry.getFileName();
                        if (".".equals(name) || "..".equals(name)) {
                            continue;
                        }
                        results.add(new SmbFile(this, mHost, mShare, getChildPath(name), mUsername, mPassword));
                    }
                    return results.toArray(new UniFile[0]);
                } catch (Exception e) {
                    Log.w(TAG, "Failed to listFiles " + mPath + ": " + e.getMessage());
                    return null;
                }
            }
        } finally {
            StrictMode.setThreadPolicy(sp);
        }
    }

    @Nullable
    @Override
    public UniFile[] listFiles(@Nullable FilenameFilter filter) {
        if (filter == null) {
            return listFiles();
        }
        StrictMode.ThreadPolicy sp = relaxStrictMode();
        try {
            synchronized (sLock) {
                try {
                    DiskShare share = getShare();
                    String path = resolvePath(share);
                    final List<FileIdBothDirectoryInformation> entries = share.list(path);
                    cacheListing(path, entries);
                    if (entries == null) {
                        return null;
                    }
                    final List<UniFile> results = new ArrayList<>();
                    for (FileIdBothDirectoryInformation entry : entries) {
                        final String name = entry.getFileName();
                        if (".".equals(name) || "..".equals(name)) {
                            continue;
                        }
                        final SmbFile child = new SmbFile(this, mHost, mShare, getChildPath(name), mUsername, mPassword);
                        if (filter.accept(child, name)) {
                            results.add(child);
                        }
                    }
                    return results.toArray(new UniFile[0]);
                } catch (Exception e) {
                    Log.w(TAG, "Failed to listFiles " + mPath + ": " + e.getMessage());
                    return null;
                }
            }
        } finally {
            StrictMode.setThreadPolicy(sp);
        }
    }

    static boolean canLookupChildName(String displayName) {
        return displayName.indexOf('/') < 0 && displayName.indexOf('\\') < 0
                && displayName.equals(sanitizeSmbComponent(displayName, MAX_SMB_COMPONENT_BYTES));
    }

    @Nullable
    @Override
    public UniFile findFile(@NonNull String displayName) {
        final SmbFile child = newChild(displayName);
        StrictMode.ThreadPolicy sp = relaxStrictMode();
        try {
            synchronized (sLock) {
                try {
                    DiskShare share = getShare();
                    SmbReadCache.Directory index = null;
                    String parent = resolvePath(share);
                    try {
                        index = galleryIndex(share, parent, SmbReadCache.isGalleryFile(displayName));
                    } catch (RuntimeException ignored) {
                        // Listing permission can differ from access to the named file.
                    }
                    if (index != null && canLookupChildName(displayName)) {
                        String actual = index.lookup(displayName);
                        return actual != null ? newChild(actual) : null;
                    }
                    String childPath = child.resolvePath(share);
                    if (share.fileExists(childPath) || share.folderExists(childPath)) {
                        return child;
                    }
                    return null;
                } catch (Exception e) {
                    return null;
                }
            }
        } finally {
            StrictMode.setThreadPolicy(sp);
        }
    }

    @Override
    public boolean renameTo(@NonNull String displayName) {
        final String parentPath = getParentPath();
        if (parentPath == null) {
            return false;
        }
        final SmbFile target = new SmbFile(getParentFile(), mHost, mShare,
                appendChild(parentPath, displayName), mUsername, mPassword);
        StrictMode.ThreadPolicy sp = relaxStrictMode();
        try {
            synchronized (sLock) {
                try {
                    DiskShare share = getShare();
                    String path = resolvePath(share);
                    String newPath = target.resolvePath(share);
                    if (path.equals(newPath)) return true;
                    try (com.hierynomus.smbj.share.File file = share.openFile(path,
                            EnumSet.of(AccessMask.GENERIC_ALL),
                            EnumSet.of(FileAttributes.FILE_ATTRIBUTE_NORMAL),
                            EnumSet.of(SMB2ShareAccess.FILE_SHARE_READ),
                            SMB2CreateDisposition.FILE_OPEN,
                            EnumSet.of(SMB2CreateOptions.FILE_NON_DIRECTORY_FILE))) {
                        file.rename(newPath);
                        invalidateDirectory(path);
                        invalidateDirectory(newPath);
                        invalidateImage(path);
                        invalidateImage(newPath);
                    }
                    invalidateResolvedSubtree(path);
                    invalidateResolvedSubtree(newPath);
                    return true;
                } catch (Exception e) {
                    Log.w(TAG, "Failed to rename " + mPath + " to " + displayName + ": " + e.getMessage());
                    return false;
                }
            }
        } finally {
            StrictMode.setThreadPolicy(sp);
        }
    }

    @NonNull
    @Override
    public OutputStream openOutputStream() throws IOException {
        return openOutputStream(false);
    }

    @NonNull
    @Override
    public OutputStream openOutputStream(boolean append) throws IOException {
        StrictMode.ThreadPolicy sp = relaxStrictMode();
        try {
            synchronized (sLock) {
                DiskShare share = getShare();
                String path = resolvePath(share);
                String key = cacheScope() + path;
                com.hierynomus.smbj.share.File file = share.openFile(path,
                        EnumSet.of(AccessMask.GENERIC_WRITE),
                        EnumSet.of(FileAttributes.FILE_ATTRIBUTE_NORMAL),
                        append ? EnumSet.of(SMB2ShareAccess.FILE_SHARE_READ, SMB2ShareAccess.FILE_SHARE_WRITE)
                                : EnumSet.of(SMB2ShareAccess.FILE_SHARE_READ),
                        append ? SMB2CreateDisposition.FILE_OPEN_IF : SMB2CreateDisposition.FILE_SUPERSEDE,
                        EnumSet.of(SMB2CreateOptions.FILE_NON_DIRECTORY_FILE));
                invalidateDirectory(path);
                invalidateImage(path);
                try {
                    OutputStream delegate = append ? file.getOutputStream(true) : file.getOutputStream();
                    Integer active = sWriters.get(key);
                    sWriters.put(key, active == null ? 1 : active + 1);
                    return new SmbFileOutputStream(delegate, file, () -> {
                        synchronized (sLock) {
                            int count = sWriters.get(key);
                            if (count <= 1) sWriters.remove(key);
                            else sWriters.put(key, count - 1);
                            invalidateDirectory(path);
                            invalidateImage(path);
                        }
                    });
                } catch (RuntimeException e) {
                    file.close();
                    throw e;
                }
            }
        } catch (RuntimeException e) {
            throw asIOException(e);
        } finally {
            StrictMode.setThreadPolicy(sp);
        }
    }

    private void downloadImage(DiskShare share, long session, String path, File target, long limit)
            throws IOException {
        StrictMode.ThreadPolicy sp = relaxStrictMode();
        try {
            final com.hierynomus.smbj.share.File handle;
            synchronized (sLock) {
                if (session != sShareGeneration) throw new IOException("SMB share changed");
                if (sWriters.containsKey(cacheScope() + path)) {
                    throw new IOException("SMB file is being written");
                }
                handle = share.openFile(path, EnumSet.of(AccessMask.GENERIC_READ),
                        EnumSet.of(FileAttributes.FILE_ATTRIBUTE_NORMAL),
                        EnumSet.of(SMB2ShareAccess.FILE_SHARE_READ, SMB2ShareAccess.FILE_SHARE_WRITE),
                        SMB2CreateDisposition.FILE_OPEN,
                        EnumSet.of(SMB2CreateOptions.FILE_NON_DIRECTORY_FILE));
            }
            try (com.hierynomus.smbj.share.File file = handle) {
                long size = file.getFileInformation(FileStandardInformation.class).getEndOfFile();
                if (size > limit) throw new SmbReadCache.TooLarge();
                try (InputStream source = file.getInputStream();
                     FileOutputStream output = new FileOutputStream(target)) {
                    SmbReadCache.copyExactly(source, output, size);
                }
            }
        } catch (RuntimeException e) {
            throw asIOException(e);
        } finally {
            StrictMode.setThreadPolicy(sp);
        }
    }

    private FileInputStream openTemporary(DiskShare share, long session, String path) throws IOException {
        File temp = File.createTempFile("smb_", ".img", sTempDir);
        try {
            downloadImage(share, session, path, temp, Long.MAX_VALUE);
            return new FileInputStream(temp) {
                @Override public void close() throws IOException {
                    try {
                        super.close();
                    } finally {
                        temp.delete();
                    }
                }
            };
        } catch (IOException | RuntimeException e) {
            temp.delete();
            throw e;
        }
    }

    private void advancePrefetch(SmbReadCache cache, DiskShare share, long session, String path,
                                 long request) {
        int count = Math.max(0, Math.min(SmbReadCache.MAX_PREFETCH, sPrefetchCount.count()));
        String parent = parentOf(path);
        int page = Integer.parseInt(basename(path).substring(0, 8));
        synchronized (sLock) {
            if (session != sShareGeneration) return;
            sPrefetch.advance(request, session + "|" + cacheScope() + parent, page, count,
                    (anchor, size) -> planPrefetch(cache, share, session, parent, anchor, size));
        }
    }

    private Map<Integer, SmbReadCache.Prefetcher.Page> planPrefetch(SmbReadCache cache, DiskShare share,
            long session, String parent, int anchor, int count) {
        List<String> names;
        synchronized (sLock) {
            if (session != sShareGeneration || sPrefetchCount.count() <= 0) return null;
            SmbReadCache.Directory index = galleryIndex(share, parent, true);
            if (index == null) return null;
            names = index.nextImages(String.format(java.util.Locale.ROOT, "%08d.jpg", anchor), count);
        }
        Map<Integer, SmbReadCache.Prefetcher.Page> pages = new HashMap<>();
        for (String name : names) {
            String child = appendChild(parent, name);
            int page = Integer.parseInt(name.substring(0, 8));
            pages.put(page, () -> {
                if (sPrefetchCount.count() <= 0) return;
                try {
                    cache.prefetch(SmbReadCache.key(cacheScope(), child),
                            (target, limit) -> downloadImage(share, session, child, target, limit));
                } catch (SmbReadCache.TooLarge ignored) {
                    // Still readable through the foreground fallback.
                } catch (IOException failure) {
                    Log.w(TAG, "SMB page prefetch failed");
                    throw failure;
                }
            });
        }
        return pages;
    }

    @NonNull
    @Override
    public InputStream openInputStream() throws IOException {
        StrictMode.ThreadPolicy sp = relaxStrictMode();
        try {
            final DiskShare share;
            final long session;
            final String path;
            final SmbReadCache cache;
            final long request;
            synchronized (sLock) {
                share = getShare();
                session = sShareGeneration;
                path = resolvePath(share);
                cache = SmbReadCache.isImage(basename(path)) ? readCacheLocked() : null;
                request = cache == null ? -1 : sPrefetch.request();
            }

            if (cache != null) {
                FileInputStream hit = cache.openIfCached(SmbReadCache.key(cacheScope(), path));
                if (hit != null) {
                    advancePrefetch(cache, share, session, path, request);
                    return hit;
                }
            }

            sPrefetch.foregroundStarted();
            try {
                FileInputStream result = openUncached(cache, share, session, path);
                if (cache != null) advancePrefetch(cache, share, session, path, request);
                return result;
            } finally {
                sPrefetch.foregroundFinished();
            }
        } catch (RuntimeException e) {
            throw asIOException(e);
        } finally {
            StrictMode.setThreadPolicy(sp);
        }
    }

    private FileInputStream openUncached(SmbReadCache cache, DiskShare share, long session, String path)
            throws IOException {
        if (cache != null) {
            try {
                return cache.open(SmbReadCache.key(cacheScope(), path),
                        (target, limit) -> downloadImage(share, session, path, target, limit));
            } catch (SmbReadCache.TooLarge ignored) {
                // Keep the large original readable without publishing it to the LRU.
            }
        }
        return openTemporary(share, session, path);
    }

    @NonNull
    @Override
    public UniRandomAccessFile createRandomAccessFile(@NonNull String mode) throws IOException {
        throw new IOException("Random access not supported for SMB files");
    }

    private static class SmbFileOutputStream extends OutputStream {
        private final OutputStream mDelegate;
        private final com.hierynomus.smbj.share.File mFile;
        private final Runnable mOnClose;
        private boolean mClosed;

        SmbFileOutputStream(@NonNull OutputStream delegate,
                            @NonNull com.hierynomus.smbj.share.File file, Runnable onClose) {
            mDelegate = delegate;
            mFile = file;
            mOnClose = onClose;
        }

        @Override
        public void write(int b) throws IOException {
            try {
                mDelegate.write(b);
            } catch (RuntimeException e) {
                throw asIOException(e);
            }
        }

        @Override
        public void write(@NonNull byte[] b, int off, int len) throws IOException {
            try {
                mDelegate.write(b, off, len);
            } catch (RuntimeException e) {
                throw asIOException(e);
            }
        }

        @Override
        public void flush() throws IOException {
            try {
                mDelegate.flush();
            } catch (RuntimeException e) {
                throw asIOException(e);
            }
        }

        @Override
        public void close() throws IOException {
            if (mClosed) return;
            mClosed = true;
            StrictMode.ThreadPolicy sp = relaxStrictMode();
            try (com.hierynomus.smbj.share.File file = mFile) {
                mDelegate.close();
            } catch (RuntimeException e) {
                throw asIOException(e);
            } finally {
                try {
                    mOnClose.run();
                } finally {
                    StrictMode.setThreadPolicy(sp);
                }
            }
        }
    }

    private static class SmbFileInputStream extends InputStream {
        private final InputStream mDelegate;
        private final com.hierynomus.smbj.share.File mFile;
        private boolean mClosed;

        SmbFileInputStream(@NonNull InputStream delegate,
                           @NonNull com.hierynomus.smbj.share.File file) {
            mDelegate = delegate;
            mFile = file;
        }

        @Override
        public int read() throws IOException {
            try {
                return mDelegate.read();
            } catch (RuntimeException e) {
                throw asIOException(e);
            }
        }

        @Override
        public int read(@NonNull byte[] b, int off, int len) throws IOException {
            try {
                return mDelegate.read(b, off, len);
            } catch (RuntimeException e) {
                throw asIOException(e);
            }
        }

        @Override
        public int available() throws IOException {
            try {
                return mDelegate.available();
            } catch (RuntimeException e) {
                throw asIOException(e);
            }
        }

        @Override
        public void close() throws IOException {
            if (!mClosed) {
                mClosed = true;
                try {
                    mDelegate.close();
                } catch (RuntimeException e) {
                    throw asIOException(e);
                }
                StrictMode.ThreadPolicy sp = relaxStrictMode();
                try {
                    mFile.close();
                } catch (RuntimeException e) {
                    throw asIOException(e);
                } finally {
                    StrictMode.setThreadPolicy(sp);
                }
            }
        }
    }
}
