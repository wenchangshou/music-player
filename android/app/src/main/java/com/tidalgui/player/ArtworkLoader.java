package com.tidalgui.player;

import android.content.Context;
import android.graphics.Bitmap;
import android.graphics.BitmapFactory;
import android.net.Uri;
import android.os.Handler;
import android.os.Looper;
import android.os.SystemClock;
import android.util.LruCache;
import android.widget.ImageView;

import java.io.File;
import java.io.FileOutputStream;
import java.io.InputStream;
import java.net.HttpURLConnection;
import java.net.URL;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.HashSet;
import java.util.Map;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;

final class ArtworkLoader {
    private final ExecutorService maintenance = Executors.newSingleThreadExecutor();
    private ArtworkBudget budget;
    private volatile int limitMb;
    private static final long MISSING_RETRY_MS = 5 * 60 * 1000;
    private static final long TOUCH_INTERVAL_MS = 60 * 60 * 1000;
    private final Context context;

    private static final long HEAP = Runtime.getRuntime().maxMemory();
    private final ExecutorService localRows = Executors.newFixedThreadPool(HEAP <= (128L << 20) ? 1 : 2, task -> {
        Thread thread = new Thread(task, "artwork-local-grid");
        thread.setPriority(Thread.NORM_PRIORITY - 1);
        return thread;
    });
    private final ExecutorService localDetails = Executors.newSingleThreadExecutor(task -> {
        Thread thread = new Thread(task, "artwork-local-detail");
        thread.setPriority(Thread.NORM_PRIORITY - 1);
        return thread;
    });
    private static java.util.concurrent.ThreadFactory background() {
        java.util.concurrent.ThreadFactory owner = ServerProfiles.workers();
        return command -> {
            Thread worker = owner.newThread(command);
            worker.setPriority(Thread.NORM_PRIORITY - 1);
            return worker;
        };
    }
    private final ExecutorService disk = Executors.newFixedThreadPool(2, background());
    private final ExecutorService network = Executors.newFixedThreadPool(HEAP <= (128L << 20) ? 2 : 4, background());
    private final Handler main = new Handler(Looper.getMainLooper());
    private static final class Targets extends HashSet<ImageView> {
        volatile boolean cancelled;
        volatile okhttp3.Call request;

        void cancel() {
            cancelled = true;
            if (request != null) request.cancel();
            clear();
        }
    }
    private final Map<String, Targets> pending = new HashMap<>();
    private final LruCache<String, Long> missing = new LruCache<>(1024);
    /** Name used to draw the generated cover when an image has no artwork. */
    private final java.util.WeakHashMap<ImageView, String> seeds = new java.util.WeakHashMap<>();
    private final LruCache<String, Bitmap> cache = new LruCache<String, Bitmap>(ArtworkBudget.memoryBytes(HEAP)) {
        @Override protected int sizeOf(String key, Bitmap bitmap) { return bitmap.getByteCount(); }
    };

    ArtworkLoader(Context context) {
        this.context = context.getApplicationContext();
        maintenance.execute(() -> budget = new ArtworkBudget(StorageLocations.get(this.context, StorageLocations.ART).dirs));
        limitMb = context.getSharedPreferences("artwork", Context.MODE_PRIVATE)
                .getInt("limit_mb", ArtworkBudget.DEFAULT_MB);
    }

    void refreshStorage() {
        maintenance.execute(() -> {
            budget = new ArtworkBudget(StorageLocations.get(context, StorageLocations.ART).dirs);
            budget.trim(limitMb);
        });
    }

    int limitMb() { return limitMb; }

    void setLimitMb(int mb) {
        if (mb == limitMb) return;
        limitMb = mb;
        context.getSharedPreferences("artwork", Context.MODE_PRIVATE).edit().putInt("limit_mb", mb).apply();
        maintenance.execute(() -> budget.trim(limitMb));
    }

    void load(ImageView image, String cover, int size) {
        if (cover == null) cover = "";
        int tier = ArtworkBudget.tier(size);
        Uri uri = size >= 1000 ? highResCoverUri(cover) : TidalClient.artwork(cover, tier);
        load(image, uri, tier, "", false, size == tier ? uri : TidalClient.artwork(cover, size), size);
    }

    static String highResCoverUrl(String cover) {
        if (cover == null) return "";
        String trimmed = cover.trim();
        if (trimmed.isEmpty()) return "";
        if (trimmed.matches("[0-9a-fA-F-]{36}")) {
            return "https://resources.tidal.com/images/" + trimmed.replace('-', '/') + "/1280x1280.jpg";
        }
        if (trimmed.startsWith("http://") || trimmed.startsWith("https://")) {
            if (trimmed.contains("/api/artwork/") || trimmed.contains("/artwork/m/")) {
                if (!trimmed.contains("raw=1")) {
                    return trimmed + (trimmed.contains("?") ? "&raw=1" : "?raw=1");
                }
                return trimmed;
            }
            if (trimmed.contains("126.net") || trimmed.contains("music.163.com")) {
                int q = trimmed.indexOf('?');
                return q > 0 ? trimmed.substring(0, q) : trimmed;
            }
            if (trimmed.contains("static.qobuz.com")) {
                return trimmed.replaceAll("_(?:230|300|600)\\.jpg$", "_max.jpg");
            }
            if (trimmed.contains("resources.tidal.com/images/")) {
                return trimmed.replaceAll("/\\d+x\\d+\\.jpg$", "/1280x1280.jpg");
            }
            return trimmed;
        }
        Uri fallback = TidalClient.artwork(trimmed, 1280);
        return fallback == null ? "" : fallback.toString();
    }

    private static Uri highResCoverUri(String cover) {
        String url = highResCoverUrl(cover);
        return url.isEmpty() ? null : Uri.parse(url);
    }

    /**
     * Fetches the highest-resolution original cover bytes available for saving to gallery.
     * Must be called off the main thread.
     */
    byte[] fetchOriginalCoverBytes(TidalClient.Track track, String explicitCoverUrl) {
        if (track != null && track.isLocal() && track.localUri != null) {
            byte[] sidecar = siblingCoverBytes(context, track.localUri);
            if (sidecar != null && sidecar.length >= 128) return sidecar;
            byte[] dsd = dsdPicture(context, track.localUri);
            if (dsd != null && dsd.length >= 128) return dsd;
            android.media.MediaMetadataRetriever reader = new android.media.MediaMetadataRetriever();
            try {
                reader.setDataSource(context, track.localUri);
                byte[] embedded = reader.getEmbeddedPicture();
                if (embedded != null && embedded.length >= 128 && embedded.length <= 20 * 1024 * 1024) {
                    return embedded;
                }
            } catch (Exception ignored) {
            } finally {
                try { reader.release(); } catch (Exception ignored) {}
            }
        }
        String rawSource = (explicitCoverUrl != null && !explicitCoverUrl.trim().isEmpty())
                ? explicitCoverUrl.trim()
                : (track != null ? track.cover : "");
        String urlStr = highResCoverUrl(rawSource);
        if (urlStr.isEmpty() || PureLocal.on()) return null;
        HttpURLConnection connection = null;
        try {
            connection = (HttpURLConnection) PlayerNetwork.open(new URL(urlStr));
            String mediaAuth = MediaServerClient.authHeaderForUrl(context, urlStr);
            if (mediaAuth != null && !mediaAuth.isEmpty()) {
                connection.setRequestProperty("Authorization", mediaAuth);
            }
            connection.setConnectTimeout(8000);
            connection.setReadTimeout(15000);
            if (connection.getResponseCode() >= 400) return null;
            try (InputStream input = connection.getInputStream()) {
                byte[] data = readLimited(input, 20 * 1024 * 1024);
                return data != null && data.length >= 128 ? data : null;
            }
        } catch (Exception ignored) {
            return null;
        } finally {
            if (connection != null) connection.disconnect();
        }
    }

    /** Like {@link #load(ImageView, String, int)}, with {@code name} for the generated fallback. */
    void load(ImageView image, String cover, int size, String name) {
        seed(image, name);
        load(image, cover, size);
    }

    void seed(ImageView image, String name) {
        String value = name == null ? "" : name;
        // An image already showing the generated cover is redrawn for its new name.
        if (!value.equals(seeds.put(image, value)) && "".equals(image.getTag())) fallback(image);
    }

    void load(ImageView image, TidalClient.Track track, int size) {
        if (track != null) seed(image, track.album.isEmpty() ? track.title : track.album);
        else seed(image, "");
        loadTrack(image, track, size);
    }

    /** Track artwork that falls back to the photo instead of a generated cover (large banners). */
    void loadPhoto(ImageView image, TidalClient.Track track, int size) {
        seed(image, "");
        loadTrack(image, track, size);
    }

    private void loadTrack(ImageView image, TidalClient.Track track, int size) {
        if (track != null && track.isLocal()) {
            String revision = track.payload.optLong("scan_modified") + ":" + track.payload.optLong("scan_size");
            String cacheId = localCacheId(track);
            load(image, track.localUri, ArtworkBudget.tier(size), cacheId == null ? revision : cacheId,
                    cacheId != null, track.localUri, size);
        } else {
            load(image, track == null ? "" : track.cover, size);
        }
    }

    /**
     * Tracks from the same album in the same directory share one cached thumbnail so lists and
     * album grids do not decode and store 15-20 copies of the same cover.
     */
    private static String localCacheId(TidalClient.Track track) {
        if (track.localUri == null || track.album == null || track.album.isEmpty()) return null;
        String raw = track.localUri.toString();
        int slash = Math.max(raw.lastIndexOf('/'), raw.lastIndexOf("%2F"));
        if (slash <= 0) return null;
        return "album:" + raw.substring(0, slash) + "\n" + track.album;
    }

    /** Keep the view only as a weak key, including while a list page is detached. */
    private static final class Binding {
        final Uri uri;
        final int size;
        final String key, previous, larger;
        boolean loaded, diskMiss;

        Binding(Uri uri, int size, String revision, boolean custom, Uri legacy, int requested) {
            this.uri = uri;
            this.size = size;
            key = key(uri, size, revision, custom);
            previous = requested == size || legacy == null ? null : key(legacy, requested, revision, custom);
            larger = size > 320 ? null : key(uri, size * 2, revision, custom);
        }

        private static String key(Uri uri, int size, String revision, boolean custom) {
            return custom ? revision + "\n" + size : uri + "\n" + size + "\n" + revision;
        }
    }

    private final Map<ImageView, Binding> bindings = new java.util.WeakHashMap<>();
    private final ArtworkViewport viewport = new ArtworkViewport(main, this);
    private boolean active = true;
    private volatile boolean closed;

    void setViewport(android.view.ViewGroup list) { viewport.setRoot(list); }

    void setActive(boolean enabled) {
        if (active == enabled || closed) return;
        active = enabled;
        viewport.active(enabled);
        if (enabled) {
            for (ImageView image : new ArrayList<>(bindings.keySet())) {
                if (image != null && image.isAttachedToWindow()) attached(image);
            }
        } else {
            cancelPending();
            cache.trimToSize(cache.maxSize() / 2);
        }
    }

    void trimMemory(int level) {
        if (level >= android.content.ComponentCallbacks2.TRIM_MEMORY_BACKGROUND
                || level == android.content.ComponentCallbacks2.TRIM_MEMORY_RUNNING_CRITICAL) cache.evictAll();
        else if (level >= android.content.ComponentCallbacks2.TRIM_MEMORY_RUNNING_LOW)
            cache.trimToSize(cache.maxSize() / 2);
    }

    private final android.view.View.OnAttachStateChangeListener attachment =
            new android.view.View.OnAttachStateChangeListener() {
        @Override public void onViewDetachedFromWindow(android.view.View view) {
            ImageView image = (ImageView) view;
            viewport.forget(image);
            leaveRow(image);
        }
        @Override public void onViewAttachedToWindow(android.view.View view) {
            attached((ImageView) view);
        }
    };

    private void attached(ImageView image) {
        if (!active || closed) return;
        if (!row(image) || !viewport.defer(image)) request(image);
    }

    boolean row(ImageView image) {
        Binding binding = bindings.get(image);
        return binding != null && binding.size <= 320;
    }

    void leaveRow(ImageView image) {
        Binding binding = bindings.get(image);
        if (binding == null) return;
        cancelRow(image);
        // ScrollView retains earlier children. Let the bounded LRU own their bitmaps.
        if (binding.loaded && binding.size <= 320 && binding.key.equals(image.getTag())) {
            binding.loaded = false;
            fallback(image);
        }
    }

    void cancelRow(ImageView image) {
        Binding binding = bindings.get(image);
        if (binding == null) return;
        Targets batch = pending.get(binding.key);
        if (batch != null && batch.remove(image) && batch.isEmpty()) {
            batch.cancel();
            pending.remove(binding.key);
        }
    }

    private void cancelPending() {
        for (Targets batch : pending.values()) batch.cancel();
        pending.clear();
    }

    void clear(ImageView image) {
        if (image == null) return;
        cancelRow(image);
        viewport.forget(image);
        if (bindings.remove(image) != null) image.removeOnAttachStateChangeListener(attachment);
        seeds.remove(image);
        image.setTag(null);
        image.setImageDrawable(null);
    }

    private void load(ImageView image, Uri uri, int size, String revision, boolean custom, Uri legacy, int requested) {
        if (closed) return;
        Binding binding = uri == null ? null : new Binding(uri, size, revision, custom, legacy, requested);
        String key = binding == null ? "" : binding.key;
        Object old = image.getTag();
        if (key.equals(old)) {
            // A recycled ViewHolder may retain the same tag after leaveRow() cleared its bitmap.
            if (binding != null && !binding.loaded && image.isAttachedToWindow()) attached(image);
            return;
        }
        cancelRow(image);
        viewport.forget(image);
        if (bindings.remove(image) != null) image.removeOnAttachStateChangeListener(attachment);
        image.setTag(key);
        // Only the zoom dialog starts with a supplied thumbnail and no prior request.
        if (!(old == null && size >= 1000 && image.getDrawable() instanceof android.graphics.drawable.BitmapDrawable))
            fallback(image);
        if (binding == null) return;
        bindings.put(image, binding);
        image.addOnAttachStateChangeListener(attachment);
        if (image.isAttachedToWindow()) attached(image);
    }

    void request(ImageView image) {
        Binding binding = bindings.get(image);
        if (!active || closed || binding == null || binding.loaded || !binding.key.equals(image.getTag())) return;
        String key = binding.key;
        Bitmap existing = cache.get(key);
        if (existing != null) {
            binding.loaded = true;
            image.setImageBitmap(existing);
            return;
        }
        if (binding.diskMiss && PureLocal.on()) return;
        Long retryAfter = missing.get(key);
        if (retryAfter != null && retryAfter > SystemClock.elapsedRealtime()) return;
        Targets waiting = pending.get(key);
        if (waiting != null) {
            waiting.add(image);
            return;
        }
        Targets batch = new Targets();
        batch.add(image);
        pending.put(key, batch);
        Uri uri = binding.uri;
        int size = binding.size;
        boolean local = "content".equals(uri.getScheme());
        // Cache hits must never queue behind slow HTTP or local tag reads.
        disk.submit(() -> {
            if (batch.cancelled) return;
            File file = thumbnailFile(key);
            Bitmap saved = readRemoteThumbnail(file, size);
            if (saved == null && binding.previous != null)
                saved = readRemoteThumbnail(thumbnailFile(binding.previous), size);
            if (saved == null && binding.larger != null && !batch.cancelled)
                saved = readLargerThumbnail(binding.larger, size);
            if (saved != null) {
                deliver(key, batch, saved);
                return;
            }
            main.post(() -> {
                if (pending.get(key) != batch || closed) return;
                if (local) {
                    (size <= 320 ? localRows : localDetails).submit(() -> {
                        if (!batch.cancelled) deliver(key, batch, localThumbnail(uri, size, key, file));
                    });
                } else if (PureLocal.on()) {
                    pending.remove(key);
                    for (ImageView target : batch) {
                        Binding row = bindings.get(target);
                        if (row != null) row.diskMiss = true;
                    }
                } else {
                    network.submit(() -> {
                        if (!batch.cancelled) deliver(key, batch, remoteArtwork(uri, size, file, batch));
                    });
                }
            });
        });
    }

    private Bitmap readLargerThumbnail(String key, int size) {
        Bitmap cached = cache.get(key);
        if (cached != null) return scale(cached, size);
        File file = thumbnailFile(key);
        if (file == null || !file.isFile() || file.length() <= 0) return null;
        BitmapFactory.Options options = new BitmapFactory.Options();
        options.inSampleSize = 2;
        options.inPreferredConfig = Bitmap.Config.RGB_565;
        return BitmapFactory.decodeFile(file.getPath(), options);
    }

    private void deliver(String key, Targets batch, Bitmap bitmap) {
        if (batch.cancelled || closed) return;
        main.post(() -> {
            if (pending.get(key) != batch || closed) return;
            pending.remove(key);
            if (bitmap == null) {
                missing.put(key, SystemClock.elapsedRealtime() + MISSING_RETRY_MS);
                return;
            }
            cache.put(key, bitmap);
            for (ImageView target : batch) {
                Binding binding = bindings.get(target);
                if (binding != null && binding.key.equals(key) && key.equals(target.getTag())) {
                    binding.loaded = true;
                    target.setImageBitmap(bitmap);
                }
            }
        });
    }

    private void fallback(ImageView image) {
        android.view.ViewGroup.LayoutParams layout = image.getLayoutParams();
        boolean large = layout == null || layout.width < 0
                || layout.width >= 150 * context.getResources().getDisplayMetrics().density;
        String name = seeds.get(image);
        if (name == null || name.isEmpty()) {
            image.setImageResource(large ? R.drawable.listening_room : R.drawable.player_icon);
        } else {
            image.setImageDrawable(new FallbackArt(name));
        }
    }

    private Bitmap localThumbnail(Uri uri, int size, String key, File file) {
        if (file != null && file.isFile() && file.length() == 0
                && System.currentTimeMillis() - file.lastModified() < MISSING_RETRY_MS) return null;
        if (key.startsWith("album:")) {
            byte[] sidecar = siblingCoverBytes(context, uri);
            if (sidecar != null) {
                Bitmap bitmap = thumbnail(sidecar, size);
                if (bitmap != null) {
                    if (file != null) saveThumbnail(file, bitmap);
                    return bitmap;
                }
            }
        }
        byte[] dsdCover = dsdPicture(context, uri);
        if (dsdCover != null) {
            Bitmap bitmap = thumbnail(dsdCover, size);
            if (file != null) saveThumbnail(file, bitmap);
            return bitmap;
        }
        android.media.MediaMetadataRetriever reader = new android.media.MediaMetadataRetriever();
        try {
            reader.setDataSource(context, uri);
            byte[] cover = reader.getEmbeddedPicture();
            Bitmap bitmap = cover == null || cover.length > 16 * 1024 * 1024 ? null : thumbnail(cover, size);
            if (file != null) saveThumbnail(file, bitmap);
            return bitmap;
        } catch (Exception ignored) {
            return null;
        } finally {
            try { reader.release(); } catch (Exception ignored) {}
        }
    }

    /** The cover inside a DSF/DFF file's ID3 tag, which Android's retriever does not read. */
    private static byte[] dsdPicture(Context context, Uri uri) {
        if (!DsdTags.isDsdName(Uri.decode(uri.toString()))) return null;
        DsdTags tags = DsdTags.read(context, uri, true);
        return tags == null ? null : tags.cover;
    }

    /**
     * Reads a standalone cover.jpg in the same album subfolder as {@code uri}, avoiding a costly
     * MediaMetadataRetriever open on large Hi-Res FLAC files when possible.
     */
    private static byte[] siblingCoverBytes(Context context, Uri uri) {
        try {
            if (uri == null || !android.provider.DocumentsContract.isDocumentUri(context, uri)) return null;
            String treeId = android.provider.DocumentsContract.getTreeDocumentId(uri);
            String docId = android.provider.DocumentsContract.getDocumentId(uri);
            if (docId == null || treeId == null) return null;
            int slash = docId.lastIndexOf('/');
            // Only read cover.jpg inside a subfolder below the authorized root, never at the root itself.
            if (slash <= treeId.length()) return null;
            Uri sibling = android.provider.DocumentsContract.buildDocumentUriUsingTree(
                    uri, docId.substring(0, slash + 1) + "cover.jpg");
            try (InputStream input = context.getContentResolver().openInputStream(sibling)) {
                return input == null ? null : readLimited(input, 16 * 1024 * 1024);
            }
        } catch (Exception absent) {
            return null;
        }
    }

    /**
     * The embedded cover of a local file as a small JPEG for other devices, or null when the file
     * has none. Kept under {@code limit} bytes by lowering the quality.
     */
    static byte[] localJpeg(Context context, Uri uri, int size, int limit) {
        byte[] sidecar = siblingCoverBytes(context, uri);
        if (sidecar != null) {
            byte[] encoded = previewJpeg(sidecar, size, limit);
            if (encoded != null) return encoded;
        }
        byte[] dsdCover = dsdPicture(context, uri);
        if (dsdCover != null) return previewJpeg(dsdCover, size, limit);
        android.media.MediaMetadataRetriever reader = new android.media.MediaMetadataRetriever();
        try {
            reader.setDataSource(context, uri);
            byte[] cover = reader.getEmbeddedPicture();
            return cover == null || cover.length > 16 * 1024 * 1024 ? null : previewJpeg(cover, size, limit);
        } catch (Exception ignored) {
            return null;
        } finally {
            try { reader.release(); } catch (Exception ignored) {}
        }
    }

    static byte[] previewJpeg(byte[] data, int size, int limit) {
        Bitmap bitmap = thumbnail(data, size);
        if (bitmap == null) return null;
        try {
            for (int quality = 85; quality >= 40; quality -= 15) {
                java.io.ByteArrayOutputStream out = new java.io.ByteArrayOutputStream();
                bitmap.compress(Bitmap.CompressFormat.JPEG, quality, out);
                if (out.size() <= limit) return out.toByteArray();
            }
            return null;
        } finally {
            bitmap.recycle();
        }
    }

    private static Bitmap thumbnail(byte[] cover, int size) {
        BitmapFactory.Options options = new BitmapFactory.Options();
        options.inJustDecodeBounds = true;
        BitmapFactory.decodeByteArray(cover, 0, cover.length, options);
        int maximum = Math.max(options.outWidth, options.outHeight);
        if (maximum <= 0) return null;
        options.inSampleSize = 1;
        while (maximum / (options.inSampleSize * 2) >= size) options.inSampleSize *= 2;
        options.inJustDecodeBounds = false;
        if (size <= 320) options.inPreferredConfig = Bitmap.Config.RGB_565;
        Bitmap bitmap = BitmapFactory.decodeByteArray(cover, 0, cover.length, options);
        if (bitmap == null) return null;
        Bitmap scaled = scale(bitmap, size);
        if (scaled != bitmap) bitmap.recycle();
        return scaled;
    }

    private static Bitmap scale(Bitmap bitmap, int size) {
        int edge = Math.max(bitmap.getWidth(), bitmap.getHeight());
        if (edge <= size) return bitmap;
        return Bitmap.createScaledBitmap(bitmap, Math.max(1, bitmap.getWidth() * size / edge),
                Math.max(1, bitmap.getHeight() * size / edge), true);
    }

    private File thumbnailFile(String key) {
        try {
            byte[] digest = MessageDigest.getInstance("SHA-256").digest(key.getBytes(StandardCharsets.UTF_8));
            String name = android.util.Base64.encodeToString(digest,
                    android.util.Base64.URL_SAFE | android.util.Base64.NO_WRAP | android.util.Base64.NO_PADDING) + ".art";
            StorageLocations locations = StorageLocations.get(context, StorageLocations.ART);
            for (File dir : locations.dirs) {
                File existing = new File(dir, name);
                if (existing.isFile()) return existing;
            }
            return new File(locations.target, name);
        } catch (java.security.NoSuchAlgorithmException ignored) {
            return null;
        }
    }

    private void saveThumbnail(File file, Bitmap bitmap) {
        File temporary = null;
        try {
            File thumbnails = file.getParentFile();
            if (!thumbnails.isDirectory() && !thumbnails.mkdirs() && !thumbnails.isDirectory()) return;
            temporary = File.createTempFile("artwork-", ".tmp", thumbnails);
            try (FileOutputStream output = new FileOutputStream(temporary)) {
                if (bitmap != null && !bitmap.compress(bitmap.hasAlpha() ? Bitmap.CompressFormat.PNG
                        : Bitmap.CompressFormat.JPEG, 86, output)) return;
            }
            boolean created = !file.exists();
            long added = temporary.length() - file.length();
            if (temporary.renameTo(file)) maintenance.execute(() -> budget.written(added, created, limitMb));
        } catch (Exception ignored) {
            // Disk caching is optional when storage is unavailable.
        } finally {
            if (temporary != null) temporary.delete();
        }
    }

    private Bitmap readRemoteThumbnail(File cachedFile, int size) {
        if (cachedFile != null && cachedFile.isFile() && cachedFile.length() > 0) {
            BitmapFactory.Options opts = new BitmapFactory.Options();
            if (size <= 320) opts.inPreferredConfig = Bitmap.Config.RGB_565;
            Bitmap saved = BitmapFactory.decodeFile(cachedFile.getPath(), opts);
            if (saved != null) {
                long now = System.currentTimeMillis();
                if (now - cachedFile.lastModified() > TOUCH_INTERVAL_MS) cachedFile.setLastModified(now);
                return saved;
            }
        }
        return null;
    }

    private static final okhttp3.OkHttpClient COVERS = MediaServerClient.HTTP.newBuilder()
            .followRedirects(false).connectTimeout(6, java.util.concurrent.TimeUnit.SECONDS)
            .readTimeout(8, java.util.concurrent.TimeUnit.SECONDS).build();

    static int coverWidth(int size) {
        return size <= 160 ? 160 : size <= 320 ? 320 : size <= 640 ? 640 : 1200;
    }

    private Bitmap remoteArtwork(Uri uri, int size, File cachedFile, Targets batch) {
        if (PureLocal.on()) return null; // pure local mode: only covers already cached
        HttpURLConnection connection = null;
        try {
            String urlStr = uri.toString();
            if (MediaServerClient.isMediaServerUrl(context,urlStr)
                    && uri.getPath() != null && uri.getPath().startsWith("/artwork/m/")) {
                Uri target = "1".equals(uri.getQueryParameter("raw")) ? uri :
                        uri.buildUpon().appendQueryParameter("w",String.valueOf(coverWidth(size))).build();
                okhttp3.Request request = new okhttp3.Request.Builder().url(target.toString()).build();
                batch.request = COVERS.newCall(request);
                if (batch.cancelled) return null;
                try (okhttp3.Response response = batch.request.execute()) {
                    if (!response.isSuccessful() || response.body() == null) return null;
                    byte[] data = readResponse(response.body().byteStream(), response.body().contentLength(), size);
                    Bitmap bmp = data == null || batch.cancelled ? null : thumbnail(data,Math.max(1,size));
                    if (bmp != null && cachedFile != null) saveThumbnail(cachedFile,bmp);
                    return bmp;
                }
            }
            connection = (HttpURLConnection) PlayerNetwork.open(new URL(urlStr));
            String mediaAuth = MediaServerClient.authHeaderForUrl(context, urlStr);
            if (mediaAuth != null && !mediaAuth.isEmpty()) {
                connection.setRequestProperty("Authorization", mediaAuth);
            }
            connection.setConnectTimeout(6000);
            connection.setReadTimeout(8000);
            try (InputStream input = connection.getInputStream()) {
                byte[] data = readResponse(input, connection.getContentLength(), size);
                Bitmap bmp = data == null || batch.cancelled ? null : thumbnail(data, Math.max(1, size));
                if (bmp != null && cachedFile != null) saveThumbnail(cachedFile, bmp);
                return bmp;
            }
        } catch (Exception ignored) {
            return null;
        } finally {
            if (connection != null) connection.disconnect();
        }
    }

    // Most cover responses advertise their size. Avoid growing and copying a
    // ByteArrayOutputStream for each concurrent cover on a small player heap.
    private static byte[] readResponse(InputStream input, long length, int size) throws java.io.IOException {
        int limit = size >= 1000 ? 16 << 20 : 8 << 20;
        if (length < 0) return readLimited(input, limit);
        if (length == 0 || length > limit) return null;
        byte[] data = new byte[(int) length];
        new java.io.DataInputStream(input).readFully(data);
        return data;
    }

    private static byte[] readLimited(InputStream input, int limit) throws java.io.IOException {
        java.io.ByteArrayOutputStream out = new java.io.ByteArrayOutputStream();
        byte[] buffer = new byte[8192];
        int total = 0;
        int read;
        while ((read = input.read(buffer)) >= 0) {
            total += read;
            if (total > limit) return null;
            out.write(buffer, 0, read);
        }
        return out.toByteArray();
    }

    void close() {
        closed = true;
        active = false;
        viewport.setRoot(null);
        cancelPending();
        for (ImageView image : bindings.keySet()) image.removeOnAttachStateChangeListener(attachment);
        bindings.clear();
        main.removeCallbacksAndMessages(null);
        cache.evictAll();
        localRows.shutdownNow();
        localDetails.shutdownNow();
        disk.shutdownNow();
        maintenance.shutdown();
        network.shutdownNow();
    }
}
