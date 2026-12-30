package com.tidalgui.player;

import android.graphics.Rect;
import android.text.TextUtils;
import android.view.Gravity;
import android.view.View;
import android.view.ViewGroup;
import android.widget.Button;
import android.widget.FrameLayout;
import android.widget.ImageView;
import android.widget.LinearLayout;
import android.widget.TextView;

import androidx.annotation.NonNull;
import androidx.media3.common.util.UnstableApi;
import androidx.recyclerview.widget.GridLayoutManager;
import androidx.recyclerview.widget.RecyclerView;

import com.tidalgui.player.LocalLibrary.LocalGroup;

import java.util.List;
import java.util.Locale;
import java.util.function.IntConsumer;
import java.util.function.IntFunction;

import static com.tidalgui.player.ListeningRoomColors.ACCENT;
import static com.tidalgui.player.ListeningRoomColors.GOLD;
import static com.tidalgui.player.ListeningRoomColors.INK;
import static com.tidalgui.player.ListeningRoomColors.MUTED;
import static com.tidalgui.player.ListeningRoomColors.RAISED;
import static com.tidalgui.player.ListeningRoomColors.SURFACE;

/**
 * Native RecyclerView stage adapter and recycled ViewHolders for high-frequency long lists
 * (songs, albums, artists, search results, queue, folders, and classical catalogues).
 */
@UnstableApi
final class RecyclerListKit {
    private RecyclerListKit() {}

    /** Saved vertical scroll state for either a ScrollView (y) or a RecyclerView (position, offset). */
    static final class ScrollPos {
        final boolean indexed;
        final int y;
        final int position;
        final int offset;

        private ScrollPos(boolean indexed, int y, int position, int offset) {
            this.indexed = indexed;
            this.y = y;
            this.position = position;
            this.offset = offset;
        }

        static ScrollPos scrollView(int y) {
            return new ScrollPos(false, Math.max(0, y), 0, 0);
        }

        static ScrollPos recycler(int position, int offset) {
            return new ScrollPos(true, 0, Math.max(0, position), offset);
        }

        boolean isAtTop() {
            return indexed ? (position <= 0 && offset >= 0) : (y <= 0);
        }
    }

    /** Pure position/section index math kept free of Android framework calls for JVM unit tests. */
    static final class SectionMath {
        static final int TYPE_HEADER = -1;
        static final int TYPE_FOOTER = -2;
        static final int ENTRY_ITEM = 0;
        static final int ENTRY_SECTION = 1;

        static int headerCount(boolean hasHeader) {
            return hasHeader ? 1 : 0;
        }

        static int totalCount(boolean hasHeader, int bodyCount, boolean hasFooter) {
            return (hasHeader ? 1 : 0) + Math.max(0, bodyCount) + (hasFooter ? 1 : 0);
        }

        static boolean isHeader(int adapterPos, boolean hasHeader) {
            return hasHeader && adapterPos == 0;
        }

        static boolean isFooter(int adapterPos, boolean hasHeader, int bodyCount, boolean hasFooter) {
            return hasFooter && adapterPos == (hasHeader ? 1 : 0) + Math.max(0, bodyCount);
        }

        static int toBodyIndex(int adapterPos, boolean hasHeader) {
            return adapterPos - (hasHeader ? 1 : 0);
        }

        static int toAdapterPos(int bodyIndex, boolean hasHeader) {
            return Math.max(0, bodyIndex) + (hasHeader ? 1 : 0);
        }

        static boolean showDiscHeader(int index, int disc, int prevDisc) {
            return disc > 0 && (index == 0 || disc != prevDisc);
        }

        static int gridLeftInset(int column, int spanCount, int gapPx) {
            if (spanCount <= 1 || gapPx <= 0) return 0;
            return column * gapPx / spanCount;
        }

        static int gridRightInset(int column, int spanCount, int gapPx) {
            if (spanCount <= 1 || gapPx <= 0) return 0;
            return gapPx - (column + 1) * gapPx / spanCount;
        }

        /** Flattens sorted section keys into interleaved SECTION + GROUP rows with O(1) jump offsets. */
        static final class SectionPlan {
            final int[] types;
            final int[] groupIndices;
            final String[] labels;
            final int[] positionForGroup;

            SectionPlan(int[] types, int[] groupIndices, String[] labels, int[] positionForGroup) {
                this.types = types;
                this.groupIndices = groupIndices;
                this.labels = labels;
                this.positionForGroup = positionForGroup;
            }

            int count() {
                return types.length;
            }

            int jumpPosition(int groupIndex) {
                if (positionForGroup.length == 0) return 0;
                int clamped = Math.max(0, Math.min(groupIndex, positionForGroup.length - 1));
                return positionForGroup[clamped];
            }
        }

        static SectionPlan buildSectionPlan(String[] keys) {
            if (keys == null || keys.length == 0) {
                return new SectionPlan(new int[0], new int[0], new String[0], new int[0]);
            }
            int sections = 0;
            for (int i = 0; i < keys.length; i++) {
                String k = keys[i] == null ? "" : keys[i];
                if (i == 0 || !k.equals(keys[i - 1] == null ? "" : keys[i - 1])) sections++;
            }
            int total = keys.length + sections;
            int[] types = new int[total];
            int[] groupIndices = new int[total];
            String[] labels = new String[total];
            int[] posForGroup = new int[keys.length];
            int out = 0;
            for (int i = 0; i < keys.length; i++) {
                String k = keys[i] == null ? "" : keys[i];
                String prev = i == 0 ? null : (keys[i - 1] == null ? "" : keys[i - 1]);
                if (i == 0 || !k.equals(prev)) {
                    types[out] = ENTRY_SECTION;
                    groupIndices[out] = -1;
                    labels[out] = k;
                    posForGroup[i] = out;
                    out++;
                } else {
                    posForGroup[i] = out;
                }
                types[out] = ENTRY_ITEM;
                groupIndices[out] = i;
                labels[out] = null;
                out++;
            }
            return new SectionPlan(types, groupIndices, labels, posForGroup);
        }
    }

    /** Body section contract plugged into {@link StageAdapter}. */
    interface SectionAdapter {
        int getCount();

        default int getViewType(int bodyIndex) {
            return 0;
        }

        default int getSpanSize(int bodyIndex, int spanCount) {
            return 1;
        }

        @NonNull RecyclerView.ViewHolder onCreateHolder(@NonNull ViewGroup parent, int viewType);

        void onBindHolder(@NonNull RecyclerView.ViewHolder holder, int bodyIndex);
    }

    private static final class StaticViewHolder extends RecyclerView.ViewHolder {
        StaticViewHolder(@NonNull View itemView) {
            super(itemView);
            setIsRecyclable(false);
        }
    }

    /** Wraps the page's natural-height header, a recycled body section, and an optional footer. */
    static final class StageAdapter extends RecyclerView.Adapter<RecyclerView.ViewHolder> {
        private final MainActivity ui;
        private final View header;
        private final SectionAdapter body;
        private final ViewGroup footer;
        private boolean showFooter;

        StageAdapter(MainActivity ui, View header, SectionAdapter body, ViewGroup footer) {
            this.ui = ui;
            this.header = header;
            this.body = body;
            this.footer = footer;
            this.showFooter = footer != null && footer.getChildCount() > 0;
        }

        boolean hasHeader() {
            return header != null;
        }

        int bodyOffset() {
            return SectionMath.headerCount(header != null);
        }

        int toAdapterPos(int bodyIndex) {
            return SectionMath.toAdapterPos(bodyIndex, header != null);
        }

        void refreshFooter() {
            boolean next = footer != null && footer.getChildCount() > 0;
            if (next == showFooter) return;
            int footerPos = bodyOffset() + body.getCount();
            showFooter = next;
            if (next) notifyItemInserted(footerPos);
            else notifyItemRemoved(footerPos);
        }

        private static final Object TRACK_MARKS = new Object();

        void refreshTrackMarks() {
            notifyItemRangeChanged(bodyOffset(), body.getCount(), TRACK_MARKS);
        }

        void notifyBodyItemChanged(int bodyIndex) {
            if (bodyIndex < 0 || bodyIndex >= body.getCount()) return;
            notifyItemChanged(toAdapterPos(bodyIndex));
        }

        GridLayoutManager.SpanSizeLookup spanSizeLookup(int spanCount) {
            return new GridLayoutManager.SpanSizeLookup() {
                @Override public int getSpanSize(int position) {
                    boolean hasHead = header != null;
                    if (SectionMath.isHeader(position, hasHead)
                            || SectionMath.isFooter(position, hasHead, body.getCount(), showFooter)) {
                        return spanCount;
                    }
                    int idx = SectionMath.toBodyIndex(position, hasHead);
                    return Math.max(1, Math.min(spanCount, body.getSpanSize(idx, spanCount)));
                }
            };
        }

        @Override public int getItemCount() {
            return SectionMath.totalCount(header != null, body.getCount(), showFooter);
        }

        @Override public int getItemViewType(int position) {
            boolean hasHead = header != null;
            if (SectionMath.isHeader(position, hasHead)) return SectionMath.TYPE_HEADER;
            if (SectionMath.isFooter(position, hasHead, body.getCount(), showFooter)) return SectionMath.TYPE_FOOTER;
            return body.getViewType(SectionMath.toBodyIndex(position, hasHead));
        }

        @NonNull @Override public RecyclerView.ViewHolder onCreateViewHolder(@NonNull ViewGroup parent, int viewType) {
            if (viewType == SectionMath.TYPE_HEADER) {
                detachFromParent(header);
                header.setLayoutParams(new RecyclerView.LayoutParams(
                        ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT));
                ui.addTouchFeedback(header);
                return new StaticViewHolder(header);
            }
            if (viewType == SectionMath.TYPE_FOOTER) {
                detachFromParent(footer);
                footer.setLayoutParams(new RecyclerView.LayoutParams(
                        ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT));
                ui.addTouchFeedback(footer);
                return new StaticViewHolder(footer);
            }
            return body.onCreateHolder(parent, viewType);
        }

        @Override public void onBindViewHolder(@NonNull RecyclerView.ViewHolder holder, int position,
                                                @NonNull List<Object> payloads) {
            // A background download refresh must not recycle the row or touch its artwork.
            if (holder instanceof TrackVH && !payloads.isEmpty()
                    && java.util.Collections.frequency(payloads, TRACK_MARKS) == payloads.size()) {
                ((TrackVH) holder).refreshMark();
                return;
            }
            onBindViewHolder(holder, position);
        }

        @Override public void onBindViewHolder(@NonNull RecyclerView.ViewHolder holder, int position) {
            int type = getItemViewType(position);
            if (type == SectionMath.TYPE_HEADER || type == SectionMath.TYPE_FOOTER) return;
            body.onBindHolder(holder, SectionMath.toBodyIndex(position, header != null));
        }

        private static void detachFromParent(View view) {
            if (view != null && view.getParent() instanceof ViewGroup) {
                ((ViewGroup) view.getParent()).removeView(view);
            }
        }
    }

    /** Equal-width column gaps for GridLayoutManager while leaving full-span headers untouched. */
    static final class GridSpacingDecoration extends RecyclerView.ItemDecoration {
        private final int spanCount;
        private final int horizontalGap;
        private final int verticalGap;

        GridSpacingDecoration(int spanCount, int horizontalGap, int verticalGap) {
            this.spanCount = spanCount;
            this.horizontalGap = horizontalGap;
            this.verticalGap = verticalGap;
        }

        @Override public void getItemOffsets(@NonNull Rect outRect, @NonNull View view,
                                             @NonNull RecyclerView parent, @NonNull RecyclerView.State state) {
            ViewGroup.LayoutParams raw = view.getLayoutParams();
            if (!(raw instanceof GridLayoutManager.LayoutParams)) return;
            GridLayoutManager.LayoutParams lp = (GridLayoutManager.LayoutParams) raw;
            if (lp.getSpanSize() >= spanCount) {
                outRect.set(0, 0, 0, 0);
                return;
            }
            int col = lp.getSpanIndex();
            outRect.left = SectionMath.gridLeftInset(col, spanCount, horizontalGap);
            outRect.right = SectionMath.gridRightInset(col, spanCount, horizontalGap);
            outRect.bottom = verticalGap;
        }
    }

    // =========================================================================
    // 1. TrackAdapter (Local Songs, Local Search Songs, Online Tracks, Favorites)
    // =========================================================================

    static final class TrackAdapter implements SectionAdapter {
        private final MainActivity ui;
        private final List<TidalClient.Track> tracks;
        private final boolean favoriteList;
        private final IntConsumer onPlay;

        TrackAdapter(MainActivity ui, List<TidalClient.Track> tracks, boolean favoriteList, IntConsumer onPlay) {
            this.ui = ui;
            this.tracks = tracks;
            this.favoriteList = favoriteList;
            this.onPlay = onPlay;
        }

        @Override public int getCount() {
            return tracks.size();
        }

        @NonNull @Override public RecyclerView.ViewHolder onCreateHolder(@NonNull ViewGroup parent, int viewType) {
            return new TrackVH(ui, favoriteList, onPlay);
        }

        @Override public void onBindHolder(@NonNull RecyclerView.ViewHolder holder, int bodyIndex) {
            ((TrackVH) holder).bind(tracks.get(bodyIndex), bodyIndex);
        }
    }

    static final class TrackVH extends RecyclerView.ViewHolder {
        private final MainActivity ui;
        private final ImageView image;
        private final TextView titleView;
        private final TextView versionView;
        private final TextView specView;
        private final TextView sourceView;
        private final TextView genreView;
        private final TextView countryView;
        private final TextView artistView;
        private final TextView durView;
        private final Button moreBtn;
        private TidalClient.Track boundTrack;
        private String boundInspectSub = "";
        private int boundIndex = -1;

        TrackVH(MainActivity ui, boolean favoriteList, IntConsumer onPlay) {
            super(createRow(ui));
            this.ui = ui;
            LinearLayout row = (LinearLayout) itemView;

            image = ui.art(36);
            image.setBackground(ui.shape(RAISED, 6));
            row.addView(image);

            LinearLayout info = ui.column();
            info.setPadding(ui.dp(10), 0, ui.dp(6), 0);

            titleView = ui.lines("", 13, INK, true, 2);
            info.addView(titleView);

            LinearLayout metaRow = ui.row();
            metaRow.setGravity(Gravity.CENTER_VERTICAL);

            specView = ui.text("", 8, INK, true);
            specView.setPadding(ui.dp(3), ui.dp(1), ui.dp(3), ui.dp(1));
            LinearLayout.LayoutParams bLp = new LinearLayout.LayoutParams(-2, -2);
            bLp.rightMargin = ui.dp(4);
            metaRow.addView(specView, bLp);

            sourceView = ui.text("", 8, MUTED, false);
            sourceView.setPadding(ui.dp(3), ui.dp(1), ui.dp(3), ui.dp(1));
            sourceView.setBackground(ui.shape(ListeningRoomColors.CHIP_BG, 3));
            LinearLayout.LayoutParams sLp = new LinearLayout.LayoutParams(-2, -2);
            sLp.rightMargin = ui.dp(5);
            metaRow.addView(sourceView, sLp);

            genreView = ui.text("", 8, GOLD, true);
            genreView.setPadding(ui.dp(4), ui.dp(1), ui.dp(4), ui.dp(1));
            genreView.setBackground(ui.shape(ListeningRoomColors.SELECTED_SURFACE, 3));
            LinearLayout.LayoutParams gLp = new LinearLayout.LayoutParams(-2, -2);
            gLp.rightMargin = ui.dp(4);
            metaRow.addView(genreView, gLp);

            countryView = ui.text("", 8, MUTED, false);
            countryView.setPadding(ui.dp(3), ui.dp(1), ui.dp(3), ui.dp(1));
            countryView.setBackground(ui.shape(ListeningRoomColors.CHIP_BG, 3));
            LinearLayout.LayoutParams cLp = new LinearLayout.LayoutParams(-2, -2);
            cLp.rightMargin = ui.dp(4);
            metaRow.addView(countryView, cLp);

            artistView = ui.lines("", 11, MUTED, false, 2);
            metaRow.addView(artistView, new LinearLayout.LayoutParams(0, -2, 1));

            info.addView(metaRow);
            versionView = ui.versions.newBadge();
            info.addView(versionView, new LinearLayout.LayoutParams(-2, -2));
            row.addView(info, new LinearLayout.LayoutParams(0, -2, 1));

            durView = ui.text("", 10, MUTED, false);
            durView.setPadding(0, 0, ui.dp(4), 0);
            row.addView(durView);

            moreBtn = ui.iconButton("more", "更多", () -> {
                if (boundTrack != null) ui.catalogueScreens.trackMenu(boundTrack, favoriteList);
            });
            row.addView(moreBtn, new LinearLayout.LayoutParams(ui.dp(44), ui.dp(44)));

            row.setOnClickListener(v -> {
                if (boundIndex >= 0) onPlay.accept(boundIndex);
            });
            ui.longPressToInspect(row, "曲目信息",
                    () -> boundTrack == null ? "" : UiKit.displayTitle(boundTrack),
                    () -> boundInspectSub);
            ui.addTouchFeedback(row);
        }

        private static LinearLayout createRow(MainActivity ui) {
            LinearLayout row = ui.row();
            row.setGravity(Gravity.CENTER_VERTICAL);
            row.setMinimumHeight(ui.dp(56));
            row.setPadding(ui.dp(8), ui.dp(7), ui.dp(6), ui.dp(7));
            row.setBackground(ListeningRoomColors.isLight()
                    ? ui.shapeWithStroke(SURFACE, ListeningRoomColors.BORDER, 1, 10)
                    : ui.shape(SURFACE, 8));
            RecyclerView.LayoutParams params = new RecyclerView.LayoutParams(
                    ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT);
            params.bottomMargin = ui.dp(3);
            row.setLayoutParams(params);
            return row;
        }

        void refreshMark() {
            TidalClient.Track track = boundTrack;
            String sourceName = track.isLocal() ? "本地"
                    : track.isNetease() ? "网易云"
                    : track.isQobuz() ? "Qobuz"
                    : track.isWebdav() ? (track.webdavUrl.contains("/api/stream/") ? "云媒体" : "WebDAV")
                    : track.isSmb() ? "SMB" : "TIDAL";
            boolean offline = track.isWebdav() && track.webdavUrl.contains("/api/stream/")
                    && CloudOfflineCache.isCachedRecently(ui, track);
            if (offline) sourceName = "✓ 已下载";
            else if ("云媒体".equals(sourceName)) {
                CloudQueue.Job job = CloudOfflineCache.state().QUEUE.offline(track.id);
                if (job != null && job.state == CloudQueue.PENDING) sourceName = CloudOfflineCache.state().QUEUE.paused
                        ? "已暂停" : job == CloudOfflineCache.state().QUEUE.active ? "下载中" : "排队中";
                else if (CloudOfflineCache.index(ui).temporary.containsKey(Math.abs(track.id))) sourceName = "临时预取";
                else if (job != null && job.state == CloudQueue.FAILED) sourceName = "下载失败";
                else sourceName = "仅云端";
            }
            String hint = offline || ui.downloaded == null ? null : ui.downloaded.displayMark(track);
            if (hint != null) { sourceName = "✓ " + hint; offline = true; }
            sourceView.setText(sourceName);
            sourceView.setTextColor(offline ? ACCENT : MUTED);
            sourceView.setTypeface(null, offline ? android.graphics.Typeface.BOLD : android.graphics.Typeface.NORMAL);

            String byline = track.artist;
            if (!track.album.isEmpty()) byline += (byline.isEmpty() ? "" : " · ") + track.album;
            if (byline.isEmpty()) byline = sourceName;
            boundInspectSub = byline;
            artistView.setText(byline);
        }

        void bind(TidalClient.Track track, int index) {
            boundTrack = track;
            boundIndex = index;
            itemView.setTag(track.id);
            ui.artwork.load(image, track, 160);
            titleView.setText(UiKit.displayTitle(track));
            ui.versions.bind(versionView, track);

            AudioBadge spec = ui.audioSpecBadge(track);
            if (spec != null) {
                specView.setVisibility(View.VISIBLE);
                specView.setText(spec.text);
                specView.setTextColor(spec.textColor);
                specView.setBackground(ui.shapeWithStroke(spec.bgColor, spec.borderColor, 1, 3));
            } else {
                specView.setVisibility(View.GONE);
            }

            refreshMark();

            String genreText = LocalLibrary.trackGenre(track);
            if (!genreText.isEmpty()) {
                genreView.setVisibility(View.VISIBLE);
                genreView.setText(genreText);
            } else {
                genreView.setVisibility(View.GONE);
            }

            String countryText = (track.isLocal() || track.isWebdav()) ? LocalLibrary.trackCountry(track) : "";
            if (!countryText.isEmpty() && !"欧美/国际".equals(countryText)) {
                countryView.setVisibility(View.VISIBLE);
                countryView.setText(countryText);
            } else {
                countryView.setVisibility(View.GONE);
            }

            long dur = DownloadTasks.length(track);
            if (dur > 0) {
                durView.setVisibility(View.VISIBLE);
                durView.setText(UiKit.formatTime(dur * 1000));
            } else {
                durView.setVisibility(View.GONE);
            }

            moreBtn.setContentDescription("更多 " + track.title);
        }
    }

    // =========================================================================
    // 2. AlbumTrackAdapter (Local Album Details with inline multi-disc headers)
    // =========================================================================

    static final class AlbumTrackAdapter implements SectionAdapter {
        private final MainActivity ui;
        private final List<TidalClient.Track> tracks;
        private final IntConsumer onPlay;

        AlbumTrackAdapter(MainActivity ui, List<TidalClient.Track> tracks, IntConsumer onPlay) {
            this.ui = ui;
            this.tracks = tracks;
            this.onPlay = onPlay;
        }

        @Override public int getCount() {
            return tracks.size();
        }

        @NonNull @Override public RecyclerView.ViewHolder onCreateHolder(@NonNull ViewGroup parent, int viewType) {
            return new AlbumTrackVH(ui, onPlay);
        }

        @Override public void onBindHolder(@NonNull RecyclerView.ViewHolder holder, int bodyIndex) {
            TidalClient.Track track = tracks.get(bodyIndex);
            int disc = track.payload.optInt("disc_number", 0);
            int prevDisc = bodyIndex > 0 ? tracks.get(bodyIndex - 1).payload.optInt("disc_number", 0) : 0;
            boolean showDisc = SectionMath.showDiscHeader(bodyIndex, disc, prevDisc);
            ((AlbumTrackVH) holder).bind(track, bodyIndex, showDisc ? disc : 0);
        }
    }

    private static final class AlbumTrackVH extends RecyclerView.ViewHolder {
        private final MainActivity ui;
        private final TextView discHeader;
        private final LinearLayout row;
        private final TextView numView;
        private final TextView titleView;
        private final TextView artistView;
        private final TextView cachedView;
        private final TextView specView;
        private final TextView durView;
        private final Button moreBtn;
        private TidalClient.Track boundTrack;
        private int boundIndex = -1;

        AlbumTrackVH(MainActivity ui, IntConsumer onPlay) {
            super(createWrapper(ui));
            this.ui = ui;
            LinearLayout wrapper = (LinearLayout) itemView;

            discHeader = ui.text("", 12, GOLD, true);
            discHeader.setPadding(ui.dp(4), ui.dp(10), ui.dp(4), ui.dp(3));
            discHeader.setVisibility(View.GONE);
            wrapper.addView(discHeader);

            row = ui.row();
            row.setGravity(Gravity.CENTER_VERTICAL);
            row.setMinimumHeight(ui.dp(54));
            row.setPadding(ui.dp(8), ui.dp(7), ui.dp(6), ui.dp(7));
            row.setBackground(ListeningRoomColors.isLight()
                    ? ui.shapeWithStroke(SURFACE, ListeningRoomColors.BORDER, 1, 10)
                    : ui.shape(SURFACE, 8));
            LinearLayout.LayoutParams params = new LinearLayout.LayoutParams(-1, -2);
            params.bottomMargin = ui.dp(2);
            wrapper.addView(row, params);

            numView = ui.text("", 11, MUTED, false);
            numView.setGravity(Gravity.CENTER);
            row.addView(numView, new LinearLayout.LayoutParams(ui.dp(28), -2));

            LinearLayout info = ui.column();
            info.setPadding(ui.dp(6), 0, ui.dp(6), 0);

            titleView = ui.lines("", 13, INK, false, 3);
            info.addView(titleView);

            artistView = ui.lines("", 10, MUTED, false, 2);
            artistView.setPadding(0, ui.dp(2), 0, 0);
            info.addView(artistView);
            row.addView(info, new LinearLayout.LayoutParams(0, -2, 1));

            cachedView = ui.text("✓ 已下载  ", 10, ACCENT, true);
            cachedView.setVisibility(View.GONE);
            row.addView(cachedView);

            specView = ui.text("", 8, INK, true);
            specView.setPadding(ui.dp(3), ui.dp(1), ui.dp(3), ui.dp(1));
            LinearLayout.LayoutParams bLp = new LinearLayout.LayoutParams(-2, -2);
            bLp.rightMargin = ui.dp(6);
            row.addView(specView, bLp);

            durView = ui.text("", 10, MUTED, false);
            durView.setPadding(0, 0, ui.dp(4), 0);
            row.addView(durView);

            moreBtn = ui.iconButton("more", "更多", () -> {
                if (boundTrack != null) ui.catalogueScreens.trackMenu(boundTrack, false);
            });
            row.addView(moreBtn, new LinearLayout.LayoutParams(ui.dp(44), ui.dp(44)));

            row.setOnClickListener(v -> {
                if (boundIndex >= 0) onPlay.accept(boundIndex);
            });
            ui.longPressToInspect(row, "曲目信息",
                    () -> boundTrack == null ? "" : UiKit.displayTitle(boundTrack),
                    () -> {
                        if (boundTrack == null) return "";
                        if (boundTrack.album.isEmpty()) return boundTrack.artist;
                        return boundTrack.artist.isEmpty() ? boundTrack.album : boundTrack.artist + "\n" + boundTrack.album;
                    });
            ui.addTouchFeedback(row);
        }

        private static LinearLayout createWrapper(MainActivity ui) {
            LinearLayout col = ui.column();
            col.setLayoutParams(new RecyclerView.LayoutParams(
                    ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT));
            return col;
        }

        void bind(TidalClient.Track track, int index, int discHeadingNumber) {
            boundTrack = track;
            boundIndex = index;
            row.setTag(track.id);

            if (discHeadingNumber > 0) {
                discHeader.setVisibility(View.VISIBLE);
                discHeader.setText("Disc " + discHeadingNumber);
            } else {
                discHeader.setVisibility(View.GONE);
            }

            boolean isCurrent = ui.playback != null && ui.playback.current() != null && ui.playback.current().id == track.id;
            numView.setText(isCurrent ? "▶" : String.format(Locale.ROOT, "%02d", index + 1));
            numView.setTextColor(isCurrent ? GOLD : MUTED);
            numView.setTypeface(null, isCurrent ? android.graphics.Typeface.BOLD : android.graphics.Typeface.NORMAL);

            titleView.setText(UiKit.displayTitle(track));
            titleView.setTextColor(isCurrent ? GOLD : INK);
            titleView.setTypeface(null, isCurrent ? android.graphics.Typeface.BOLD : android.graphics.Typeface.NORMAL);

            if (!track.artist.isEmpty()) {
                artistView.setVisibility(View.VISIBLE);
                artistView.setText(track.artist);
            } else {
                artistView.setVisibility(View.GONE);
            }

            boolean cached = track.isWebdav() && track.webdavUrl.contains("/api/stream/")
                    && CloudOfflineCache.isCachedRecently(ui, track);
            String hint = cached ? "已下载" : ui.downloaded == null ? null : ui.downloaded.displayMark(track);
            cachedView.setText(hint == null ? "" : "✓ " + hint + "  ");
            cachedView.setVisibility(hint != null ? View.VISIBLE : View.GONE);

            AudioBadge spec = ui.audioSpecBadge(track);
            if (spec != null) {
                specView.setVisibility(View.VISIBLE);
                specView.setText(spec.text);
                specView.setTextColor(spec.textColor);
                specView.setBackground(ui.shapeWithStroke(spec.bgColor, spec.borderColor, 1, 3));
            } else {
                specView.setVisibility(View.GONE);
            }

            long dur = DownloadTasks.length(track);
            if (dur > 0) {
                durView.setVisibility(View.VISIBLE);
                durView.setText(UiKit.formatTime(dur * 1000));
            } else {
                durView.setVisibility(View.GONE);
            }

            moreBtn.setContentDescription("更多 " + track.title);
        }
    }

    // =========================================================================
    // 3. QueueAdapter (Local Queue + Remote Queue with O(1) highlight move)
    // =========================================================================

    interface QueueData {
        int size();
        String titleAt(int index);
        String artistAt(int index);
        void loadArt(ImageView image, int index);
        void onPlay(int index);
        void onMore(int index);
    }

    static final class QueueAdapter implements SectionAdapter {
        private final MainActivity ui;
        private final QueueData data;
        private int playingIndex;
        private StageAdapter stage;

        QueueAdapter(MainActivity ui, QueueData data, int playingIndex) {
            this.ui = ui;
            this.data = data;
            this.playingIndex = playingIndex;
        }

        void attachStage(StageAdapter stage) {
            this.stage = stage;
        }

        void setPlayingIndex(int next) {
            if (next == playingIndex) return;
            int prev = playingIndex;
            playingIndex = next;
            if (stage != null) {
                stage.notifyBodyItemChanged(prev);
                stage.notifyBodyItemChanged(next);
            }
        }

        @Override public int getCount() {
            return data.size();
        }

        @NonNull @Override public RecyclerView.ViewHolder onCreateHolder(@NonNull ViewGroup parent, int viewType) {
            return new QueueVH(ui, data);
        }

        @Override public void onBindHolder(@NonNull RecyclerView.ViewHolder holder, int bodyIndex) {
            ((QueueVH) holder).bind(bodyIndex, bodyIndex == playingIndex);
        }
    }

    private static final class QueueVH extends RecyclerView.ViewHolder {
        private final MainActivity ui;
        private final QueueData data;
        private final ImageView art;
        private final TextView titleView;
        private final TextView detailView;
        private final Button moreBtn;
        private int boundIndex = -1;
        private String boundTitle = "";
        private String boundArtist = "";

        QueueVH(MainActivity ui, QueueData data) {
            super(createRow(ui));
            this.ui = ui;
            this.data = data;
            LinearLayout row = (LinearLayout) itemView;

            art = ui.art(40);
            row.addView(art);

            LinearLayout info = ui.column();
            info.setPadding(ui.dp(10), 0, ui.dp(4), 0);
            titleView = ui.lines("", 14, INK, true, 2);
            info.addView(titleView);
            detailView = ui.lines("", 12, MUTED, false, 2);
            info.addView(detailView);
            row.addView(info, new LinearLayout.LayoutParams(0, -2, 1));

            moreBtn = ui.iconButton("more", "调整队列", () -> {
                if (boundIndex >= 0) data.onMore(boundIndex);
            });
            row.addView(moreBtn);

            row.setFocusable(true);
            row.setOnClickListener(v -> {
                if (boundIndex >= 0) data.onPlay(boundIndex);
            });
            ui.longPressToInspect(row, "完整名称", () -> boundTitle, () -> boundArtist);
            ui.addTouchFeedback(row);
        }

        private static LinearLayout createRow(MainActivity ui) {
            LinearLayout row = ui.row();
            row.setGravity(Gravity.CENTER_VERTICAL);
            row.setMinimumHeight(ui.dp(56));
            row.setPadding(ui.dp(8), ui.dp(7), ui.dp(4), ui.dp(7));
            RecyclerView.LayoutParams params = new RecyclerView.LayoutParams(
                    ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT);
            params.bottomMargin = ui.dp(4);
            row.setLayoutParams(params);
            return row;
        }

        void bind(int index, boolean playingNow) {
            boundIndex = index;
            boundTitle = data.titleAt(index);
            boundArtist = data.artistAt(index);
            data.loadArt(art, index);

            itemView.setTag(playingNow ? MainActivity.QUEUE_PLAYING : null);
            itemView.setBackground(playingNow
                    ? ui.shape(RAISED, 12)
                    : (ListeningRoomColors.isLight()
                            ? ui.shapeWithStroke(SURFACE, ListeningRoomColors.BORDER, 1, 10)
                            : ui.shape(SURFACE, 10)));
            titleView.setText(boundTitle);
            titleView.setTextColor(playingNow ? ACCENT : INK);

            boolean showDetail = playingNow || !boundArtist.isEmpty();
            detailView.setVisibility(showDetail ? View.VISIBLE : View.GONE);
            detailView.setTextColor(playingNow ? ACCENT : MUTED);
            detailView.setText(playingNow
                    ? ("正在播放" + (boundArtist.isEmpty() ? "" : " · " + boundArtist))
                    : boundArtist);
            moreBtn.setContentDescription("调整队列 " + boundTitle);
        }
    }

    // =========================================================================
    // 4. AlbumAdapter (3-Column Grid & 1-Column List with optional download marks)
    // =========================================================================

    interface AlbumMarkLookup {
        int savedCount(int index);
    }

    static final class AlbumAdapter implements SectionAdapter {
        private final MainActivity ui;
        private final int count;
        private final boolean grid;
        private final boolean compact;
        private final IntFunction<AlbumViews.Item> itemAt;
        private final AlbumMarkLookup markLookup;

        AlbumAdapter(MainActivity ui, int count, boolean grid, boolean compact,
                     IntFunction<AlbumViews.Item> itemAt, AlbumMarkLookup markLookup) {
            this.ui = ui;
            this.count = count;
            this.grid = grid;
            this.compact = compact;
            this.itemAt = itemAt;
            this.markLookup = markLookup;
        }

        @Override public int getCount() {
            return count;
        }

        @NonNull @Override public RecyclerView.ViewHolder onCreateHolder(@NonNull ViewGroup parent, int viewType) {
            return grid ? new AlbumGridVH(ui, compact) : new AlbumListVH(ui, markLookup);
        }

        @Override public void onBindHolder(@NonNull RecyclerView.ViewHolder holder, int bodyIndex) {
            AlbumViews.Item item = itemAt.apply(bodyIndex);
            if (grid) ((AlbumGridVH) holder).bind(item, markLookup == null ? 0 : markLookup.savedCount(bodyIndex));
            else ((AlbumListVH) holder).bind(item, bodyIndex);
        }
    }

    private static final class AlbumGridVH extends RecyclerView.ViewHolder {
        private final ImageView cover;
        private final TextView titleView;
        private final TextView detailView;
        private AlbumViews.Item boundItem;

        AlbumGridVH(MainActivity ui, boolean compact) {
            super(createCard(ui));
            LinearLayout card = (LinearLayout) itemView;

            cover = new AlbumViews.SquareImage(ui);
            cover.setBackground(ui.shape(RAISED, 6));
            cover.setClipToOutline(true);
            cover.setScaleType(ImageView.ScaleType.CENTER_CROP);
            card.addView(cover, new LinearLayout.LayoutParams(-1, -2));

            titleView = ui.lines("", 12, INK, true, compact ? 2 : 3);
            titleView.setMinLines(2);
            titleView.setPadding(0, ui.dp(5), 0, 0);
            card.addView(titleView);

            detailView = ui.lines("", 10, MUTED, false, compact ? 1 : 2);
            detailView.setMinLines(1);
            detailView.setPadding(0, ui.dp(2), 0, 0);
            card.addView(detailView);

            card.setOnClickListener(v -> {
                if (boundItem != null && boundItem.open != null) boundItem.open.run();
            });
            ui.longPressToInspect(card, "专辑信息",
                    () -> boundItem == null ? "" : boundItem.title,
                    () -> boundItem == null ? "" : boundItem.detail);
            ui.addTouchFeedback(card);
        }

        private static LinearLayout createCard(MainActivity ui) {
            LinearLayout card = ui.column();
            card.setBackground(ui.shape(SURFACE, 8));
            card.setPadding(ui.dp(4), ui.dp(4), ui.dp(4), ui.dp(6));
            card.setLayoutParams(new RecyclerView.LayoutParams(
                    ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT));
            return card;
        }

        void bind(AlbumViews.Item item, int saved) {
            boundItem = item;
            if (item.art != null) item.art.into(cover);
            else cover.setImageResource(R.drawable.player_icon);
            titleView.setText(item.title);
            detailView.setText(saved > 0 && !item.detail.startsWith("本地 ") ? "本地 " + saved + " 首 · " + item.detail : item.detail);
            detailView.setTextColor(saved > 0 ? ACCENT : MUTED);
        }
    }

    private static final class AlbumListVH extends RecyclerView.ViewHolder {
        private final AlbumMarkLookup markLookup;
        private final ImageView cover;
        private final TextView titleView;
        private final TextView detailView;
        private AlbumViews.Item boundItem;

        AlbumListVH(MainActivity ui, AlbumMarkLookup markLookup) {
            super(createRow(ui));
            this.markLookup = markLookup;
            LinearLayout row = (LinearLayout) itemView;

            cover = new AlbumViews.SquareImage(ui);
            cover.setBackground(ui.shape(RAISED, 6));
            cover.setClipToOutline(true);
            cover.setScaleType(ImageView.ScaleType.CENTER_CROP);
            row.addView(cover, new LinearLayout.LayoutParams(ui.dp(56), ui.dp(56)));

            LinearLayout info = ui.column();
            info.setPadding(ui.dp(12), 0, ui.dp(4), 0);
            titleView = ui.lines("", 14, INK, true, 3);
            info.addView(titleView);
            detailView = ui.lines("", 12, MUTED, false, 2);
            detailView.setPadding(0, ui.dp(3), 0, 0);
            info.addView(detailView);
            row.addView(info, new LinearLayout.LayoutParams(0, -2, 1));

            row.setOnClickListener(v -> {
                if (boundItem != null && boundItem.open != null) boundItem.open.run();
            });
            ui.longPressToInspect(row, "专辑信息",
                    () -> boundItem == null ? "" : boundItem.title,
                    () -> boundItem == null ? "" : boundItem.detail);
            ui.addTouchFeedback(row);
        }

        private static LinearLayout createRow(MainActivity ui) {
            LinearLayout row = ui.row();
            row.setGravity(Gravity.CENTER_VERTICAL);
            row.setPadding(ui.dp(6), ui.dp(7), ui.dp(6), ui.dp(7));
            row.setBackground(ui.shape(SURFACE, 10));
            RecyclerView.LayoutParams params = new RecyclerView.LayoutParams(
                    ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT);
            params.bottomMargin = ui.dp(4);
            row.setLayoutParams(params);
            return row;
        }

        void bind(AlbumViews.Item item, int index) {
            boundItem = item;
            if (item.art != null) item.art.into(cover);
            else cover.setImageResource(R.drawable.player_icon);
            titleView.setText(item.title);

            int saved = markLookup == null ? 0 : markLookup.savedCount(index);
            if (saved > 0) {
                detailView.setVisibility(View.VISIBLE);
                detailView.setText("本地 " + saved + " 首 · " + item.detail);
                detailView.setTextColor(ACCENT);
            } else if (!item.detail.isEmpty()) {
                detailView.setVisibility(View.VISIBLE);
                detailView.setText(item.detail);
                detailView.setTextColor(MUTED);
            } else {
                detailView.setVisibility(View.GONE);
            }
        }
    }

    // =========================================================================
    // 5. ArtistGridAdapter (3-Column Artist Cards)
    // =========================================================================

    static final class ArtistGridAdapter implements SectionAdapter {
        private final MainActivity ui;
        private final List<LocalGroup> groups;
        private final IntConsumer onOpen;

        ArtistGridAdapter(MainActivity ui, List<LocalGroup> groups, IntConsumer onOpen) {
            this.ui = ui;
            this.groups = groups;
            this.onOpen = onOpen;
        }

        @Override public int getCount() {
            return groups.size();
        }

        @NonNull @Override public RecyclerView.ViewHolder onCreateHolder(@NonNull ViewGroup parent, int viewType) {
            return new ArtistCardVH(ui, onOpen);
        }

        @Override public void onBindHolder(@NonNull RecyclerView.ViewHolder holder, int bodyIndex) {
            ((ArtistCardVH) holder).bind(groups.get(bodyIndex), bodyIndex);
        }
    }

    private static final class ArtistCardVH extends RecyclerView.ViewHolder {
        private final MainActivity ui;
        private final ImageView avatar;
        private final TextView nameView;
        private final TextView countView;
        private int boundIndex = -1;

        ArtistCardVH(MainActivity ui, IntConsumer onOpen) {
            super(createCard(ui));
            this.ui = ui;
            LinearLayout card = (LinearLayout) itemView;

            avatar = ui.art(60);
            avatar.setBackground(ui.shape(RAISED, 30));
            avatar.setClipToOutline(true);
            avatar.setScaleType(ImageView.ScaleType.CENTER_CROP);
            card.addView(avatar, new LinearLayout.LayoutParams(ui.dp(60), ui.dp(60)));

            nameView = ui.single("", 12, INK, true);
            nameView.setGravity(Gravity.CENTER);
            nameView.setPadding(0, ui.dp(6), 0, ui.dp(1));
            card.addView(nameView);

            countView = ui.single("", 10, MUTED, false);
            countView.setGravity(Gravity.CENTER);
            card.addView(countView);

            card.setOnClickListener(v -> {
                if (boundIndex >= 0) onOpen.accept(boundIndex);
            });
            ui.addTouchFeedback(card);
        }

        private static LinearLayout createCard(MainActivity ui) {
            LinearLayout card = ui.column();
            card.setGravity(Gravity.CENTER_HORIZONTAL);
            card.setBackground(ui.shape(SURFACE, 10));
            card.setPadding(ui.dp(6), ui.dp(10), ui.dp(6), ui.dp(10));
            card.setLayoutParams(new RecyclerView.LayoutParams(
                    ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT));
            return card;
        }

        void bind(LocalGroup group, int index) {
            boundIndex = index;
            if (!group.members.isEmpty()) {
                ui.artwork.loadPhoto(avatar, group.members.get(0), 160);
            } else {
                ui.artwork.load(avatar, "", 160, group.label);
            }
            nameView.setText(group.label);
            countView.setText(group.members.size() + " 首歌曲");
        }
    }

    // =========================================================================
    // 6. EntryAdapter (Generic recycled entry rows + optional A-Z section headers,
    //    trailing chevron or trailing action icon, e.g. collections, search groups,
    //    playlists, folders, classical recordings search)
    // =========================================================================

    static final class EntryRowData {
        String title = "";
        String detail = "";
        int detailColor = MUTED;
        Object rowTag;
        String trailingIcon; // e.g., "forward" (non-clickable chevron) or "play" (clickable button)
        boolean trailingClickable;
        String trailingDesc = "";
        Runnable onClick;
        Runnable onTrailingClick;
        UiKit.ArtLoad artLoader;
        String fallbackIcon; // used when artLoader is null (e.g., "folder")
    }

    interface EntryBinder {
        void fill(int itemIndex, EntryRowData out);
    }

    static final class EntryAdapter implements SectionAdapter {
        private final MainActivity ui;
        private final SectionMath.SectionPlan plan; // null when flat (no section headings)
        private final int flatCount;
        private final EntryBinder binder;

        EntryAdapter(MainActivity ui, int count, EntryBinder binder) {
            this.ui = ui;
            this.plan = null;
            this.flatCount = count;
            this.binder = binder;
        }

        EntryAdapter(MainActivity ui, SectionMath.SectionPlan plan, EntryBinder binder) {
            this.ui = ui;
            this.plan = plan;
            this.flatCount = plan.count();
            this.binder = binder;
        }

        @Override public int getCount() {
            return plan == null ? flatCount : plan.count();
        }

        @Override public int getViewType(int bodyIndex) {
            return plan == null ? SectionMath.ENTRY_ITEM : plan.types[bodyIndex];
        }

        @Override public int getSpanSize(int bodyIndex, int spanCount) {
            return getViewType(bodyIndex) == SectionMath.ENTRY_SECTION ? spanCount : 1;
        }

        @NonNull @Override public RecyclerView.ViewHolder onCreateHolder(@NonNull ViewGroup parent, int viewType) {
            if (viewType == SectionMath.ENTRY_SECTION) {
                TextView head = ui.text("", 12, GOLD, true);
                head.setPadding(ui.dp(4), ui.dp(12), ui.dp(36), ui.dp(2));
                head.setLayoutParams(new RecyclerView.LayoutParams(
                        ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT));
                return new SectionHeaderVH(head);
            }
            return new EntryVH(ui);
        }

        @Override public void onBindHolder(@NonNull RecyclerView.ViewHolder holder, int bodyIndex) {
            if (plan != null && plan.types[bodyIndex] == SectionMath.ENTRY_SECTION) {
                ((SectionHeaderVH) holder).title.setText(plan.labels[bodyIndex]);
                return;
            }
            int idx = plan == null ? bodyIndex : plan.groupIndices[bodyIndex];
            ((EntryVH) holder).bind(idx, binder);
        }
    }

    private static final class SectionHeaderVH extends RecyclerView.ViewHolder {
        final TextView title;

        SectionHeaderVH(TextView title) {
            super(title);
            this.title = title;
        }
    }

    private static final class EntryVH extends RecyclerView.ViewHolder {
        private final MainActivity ui;
        private final ImageView art;
        private final TextView titleView;
        private final TextView detailView;
        private final ImageView chevron;
        private final Button actionBtn;
        private final EntryRowData scratch = new EntryRowData();
        private Runnable boundClick;
        private Runnable boundTrailingClick;
        private String boundTitle = "";
        private String boundDetail = "";

        EntryVH(MainActivity ui) {
            super(createRow(ui));
            this.ui = ui;
            LinearLayout row = (LinearLayout) itemView;

            art = ui.art(40);
            row.addView(art);

            LinearLayout info = ui.column();
            info.setPadding(ui.dp(10), 0, ui.dp(4), 0);
            titleView = ui.lines("", 14, INK, true, 2);
            info.addView(titleView);
            detailView = ui.lines("", 12, MUTED, false, 2);
            info.addView(detailView);
            row.addView(info, new LinearLayout.LayoutParams(0, -2, 1));

            chevron = new ImageView(ui);
            chevron.setScaleType(ImageView.ScaleType.CENTER);
            chevron.setImportantForAccessibility(View.IMPORTANT_FOR_ACCESSIBILITY_NO);
            chevron.setVisibility(View.GONE);
            row.addView(chevron, new LinearLayout.LayoutParams(ui.dp(32), ui.dp(32)));

            actionBtn = ui.iconButton("play", "", () -> {
                if (boundTrailingClick != null) boundTrailingClick.run();
            });
            actionBtn.setVisibility(View.GONE);
            row.addView(actionBtn);

            row.setFocusable(true);
            row.setOnClickListener(v -> {
                if (boundClick != null) boundClick.run();
            });
            ui.longPressToInspect(row, "完整名称", () -> boundTitle, () -> boundDetail);
            ui.addTouchFeedback(row);
        }

        private static LinearLayout createRow(MainActivity ui) {
            LinearLayout row = ui.row();
            row.setGravity(Gravity.CENTER_VERTICAL);
            row.setMinimumHeight(ui.dp(56));
            row.setPadding(ui.dp(8), ui.dp(7), ui.dp(4), ui.dp(7));
            row.setBackground(ListeningRoomColors.isLight()
                    ? ui.shapeWithStroke(SURFACE, ListeningRoomColors.BORDER, 1, 10)
                    : ui.shape(SURFACE, 10));
            RecyclerView.LayoutParams params = new RecyclerView.LayoutParams(
                    ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT);
            params.bottomMargin = ui.dp(4);
            row.setLayoutParams(params);
            return row;
        }

        void bind(int idx, EntryBinder binder) {
            scratch.title = "";
            scratch.detail = "";
            scratch.detailColor = MUTED;
            scratch.rowTag = null;
            scratch.trailingIcon = null;
            scratch.trailingClickable = false;
            scratch.trailingDesc = "";
            scratch.onClick = null;
            scratch.onTrailingClick = null;
            scratch.artLoader = null;
            scratch.fallbackIcon = null;
            binder.fill(idx, scratch);

            boundTitle = scratch.title == null ? "" : scratch.title;
            boundDetail = scratch.detail == null ? "" : scratch.detail;
            boundClick = scratch.onClick;
            boundTrailingClick = scratch.onTrailingClick;
            itemView.setTag(scratch.rowTag);

            titleView.setText(boundTitle);
            if (!boundDetail.isEmpty()) {
                detailView.setVisibility(View.VISIBLE);
                detailView.setText(boundDetail);
                detailView.setTextColor(scratch.detailColor);
            } else {
                detailView.setVisibility(View.GONE);
            }

            if (scratch.artLoader != null) {
                art.setScaleType(ImageView.ScaleType.CENTER_CROP);
                scratch.artLoader.into(art);
            } else if (scratch.fallbackIcon != null && !scratch.fallbackIcon.isEmpty()) {
                ui.artwork.clear(art);
                art.setScaleType(ImageView.ScaleType.CENTER);
                art.setImageDrawable(new PlayerIcon(scratch.fallbackIcon, ACCENT, ui.dp(20)));
            } else {
                art.setScaleType(ImageView.ScaleType.CENTER_CROP);
                ui.artwork.load(art, "", 160, boundTitle);
            }

            if (scratch.trailingIcon != null && !scratch.trailingIcon.isEmpty()) {
                if (scratch.trailingClickable) {
                    chevron.setVisibility(View.GONE);
                    actionBtn.setVisibility(View.VISIBLE);
                    actionBtn.setForeground(new PlayerIcon(scratch.trailingIcon, ACCENT, ui.dp(20)));
                    actionBtn.setContentDescription(scratch.trailingDesc);
                } else {
                    actionBtn.setVisibility(View.GONE);
                    chevron.setVisibility(View.VISIBLE);
                    chevron.setImageDrawable(new PlayerIcon(scratch.trailingIcon, MUTED, ui.dp(16)));
                }
            } else {
                chevron.setVisibility(View.GONE);
                actionBtn.setVisibility(View.GONE);
            }
        }
    }

    // =========================================================================
    // 7. FolderAndTrackAdapter (Subfolders + Section Heading + Tracks in one RecyclerView)
    // =========================================================================

    static final class FolderAndTrackAdapter implements SectionAdapter {
        private static final int TYPE_FOLDER = 0;
        private static final int TYPE_DIVIDER = 1;
        private static final int TYPE_TRACK = 2;

        private final MainActivity ui;
        private final List<LibraryInsights.Folder> folders;
        private final List<TidalClient.Track> tracks;
        private final IntConsumer onOpenFolder;
        private final IntConsumer onPlayTrack;

        FolderAndTrackAdapter(MainActivity ui, List<LibraryInsights.Folder> folders, List<TidalClient.Track> tracks,
                              IntConsumer onOpenFolder, IntConsumer onPlayTrack) {
            this.ui = ui;
            this.folders = folders;
            this.tracks = tracks;
            this.onOpenFolder = onOpenFolder;
            this.onPlayTrack = onPlayTrack;
        }

        private boolean hasDivider() {
            return !folders.isEmpty() && !tracks.isEmpty();
        }

        @Override public int getCount() {
            return folders.size() + (hasDivider() ? 1 : 0) + tracks.size();
        }

        @Override public int getViewType(int bodyIndex) {
            if (bodyIndex < folders.size()) return TYPE_FOLDER;
            if (hasDivider() && bodyIndex == folders.size()) return TYPE_DIVIDER;
            return TYPE_TRACK;
        }

        @NonNull @Override public RecyclerView.ViewHolder onCreateHolder(@NonNull ViewGroup parent, int viewType) {
            if (viewType == TYPE_DIVIDER) {
                TextView heading = ui.sectionHeading("本文件夹的歌曲");
                heading.setPadding(0, ui.dp(10), 0, ui.dp(6));
                heading.setLayoutParams(new RecyclerView.LayoutParams(
                        ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT));
                return new SectionHeaderVH(heading);
            }
            if (viewType == TYPE_TRACK) {
                return new TrackVH(ui, false, onPlayTrack);
            }
            return new EntryVH(ui);
        }

        @Override public void onBindHolder(@NonNull RecyclerView.ViewHolder holder, int bodyIndex) {
            int type = getViewType(bodyIndex);
            if (type == TYPE_DIVIDER) return;
            if (type == TYPE_TRACK) {
                int trackIdx = bodyIndex - folders.size() - (hasDivider() ? 1 : 0);
                ((TrackVH) holder).bind(tracks.get(trackIdx), trackIdx);
                return;
            }
            ((EntryVH) holder).bind(bodyIndex, (idx, out) -> {
                LibraryInsights.Folder folder = folders.get(idx);
                out.title = folder.name;
                out.detail = folder.songs + " 首歌曲";
                out.trailingIcon = "forward";
                out.trailingClickable = false;
                out.onClick = () -> onOpenFolder.accept(idx);
                if (folder.sample != null) {
                    out.artLoader = img -> ui.artwork.load(img, folder.sample, 160);
                } else {
                    out.fallbackIcon = "folder";
                }
            });
        }
    }

    // =========================================================================
    // 8. SlotAdapter (Bounded viewport virtualization for rich heterogeneous cards
    //    such as Classical works, performers, composer cards, and guide works)
    // =========================================================================

    static final class SlotAdapter implements SectionAdapter {
        private final MainActivity ui;
        private final int count;
        private final int bottomGapDp;
        private final IntFunction<View> build;

        SlotAdapter(MainActivity ui, int count, int bottomGapDp, IntFunction<View> build) {
            this.ui = ui;
            this.count = count;
            this.bottomGapDp = bottomGapDp;
            this.build = build;
        }

        @Override public int getCount() {
            return count;
        }

        @NonNull @Override public RecyclerView.ViewHolder onCreateHolder(@NonNull ViewGroup parent, int viewType) {
            FrameLayout slot = new FrameLayout(ui);
            RecyclerView.LayoutParams lp = new RecyclerView.LayoutParams(
                    ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT);
            if (bottomGapDp > 0) lp.bottomMargin = ui.dp(bottomGapDp);
            slot.setLayoutParams(lp);
            return new SlotVH(slot);
        }

        @Override public void onBindHolder(@NonNull RecyclerView.ViewHolder holder, int bodyIndex) {
            FrameLayout slot = ((SlotVH) holder).slot;
            slot.removeAllViews();
            View child = build.apply(bodyIndex);
            if (child != null) {
                if (child.getParent() instanceof ViewGroup) ((ViewGroup) child.getParent()).removeView(child);
                ui.addTouchFeedback(child);
                slot.addView(child, new FrameLayout.LayoutParams(
                        ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT));
            }
        }
    }

    private static final class SlotVH extends RecyclerView.ViewHolder {
        final FrameLayout slot;

        SlotVH(FrameLayout slot) {
            super(slot);
            this.slot = slot;
        }
    }
}
