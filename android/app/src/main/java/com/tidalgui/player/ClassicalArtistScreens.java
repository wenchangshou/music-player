package com.tidalgui.player;

import android.content.ActivityNotFoundException;
import android.content.Intent;
import android.graphics.Bitmap;
import android.graphics.BitmapFactory;
import android.graphics.Matrix;
import android.net.Uri;
import android.util.LruCache;
import android.view.Gravity;
import android.widget.Button;
import android.widget.FrameLayout;
import android.widget.ImageView;
import android.widget.LinearLayout;
import android.widget.TextView;

import androidx.media3.common.util.UnstableApi;

import org.json.JSONException;

import java.io.IOException;
import java.io.InputStream;
import java.util.Collections;
import java.util.HashMap;
import java.util.HashSet;
import java.util.Map;
import java.util.Set;

import static com.tidalgui.player.ListeningRoomColors.ACCENT_BORDER;
import static com.tidalgui.player.ListeningRoomColors.BORDER;
import static com.tidalgui.player.ListeningRoomColors.GOLD;
import static com.tidalgui.player.ListeningRoomColors.INK;
import static com.tidalgui.player.ListeningRoomColors.MUTED;
import static com.tidalgui.player.ListeningRoomColors.SELECTED_SURFACE;
import static com.tidalgui.player.ListeningRoomColors.SURFACE;

/** Local artist biographies, credits and images over the unmodified performer catalogue. */
@UnstableApi
final class ClassicalArtistScreens {
    private final MainActivity ui;
    private ClassicalArtist.Directory directory;
    private volatile Map<String, ClassicalArtist> profiles = Collections.emptyMap();
    private final Set<String> unavailable = new HashSet<>();
    private final LruCache<String, Bitmap> portraits = new LruCache<String, Bitmap>(6 * 1024 * 1024) {
        @Override protected int sizeOf(String path, Bitmap image) {
            return image.getByteCount();
        }
    };

    ClassicalArtistScreens(MainActivity ui) {
        this.ui = ui;
    }

    /** Runs with the catalogue builder so scrolling and search only need a key lookup. */
    void bind(ClassicalMeta.Catalogue catalogue) {
        if (directory == null) {
            try (InputStream in = ui.getAssets().open("classical/artists.json")) {
                directory = ClassicalArtist.Directory.parse(TidalClient.readText(in, 2 * 1024 * 1024));
            } catch (IOException | JSONException failure) {
                android.util.Log.w("ClassicalArtists", "Artist directory unavailable", failure);
                directory = new ClassicalArtist.Directory();
            }
        }
        Map<String, ClassicalArtist> matches = new HashMap<>();
        for (ClassicalMeta.PerformerEntry performer : catalogue.performers) {
            ClassicalArtist artist = directory.find(performer);
            if (artist != null) matches.put(performer.key, artist);
        }
        profiles = matches;
    }

    ClassicalFacets.ArtistLookup snapshot() {
        Map<String, ClassicalArtist> current = profiles;
        return performer -> current.get(performer.key);
    }

    ClassicalArtist get(ClassicalMeta.PerformerEntry performer) {
        return profiles.get(performer.key);
    }

    String name(ClassicalMeta.PerformerEntry performer) {
        ClassicalArtist artist = get(performer);
        return artist == null ? performer.name : artist.name;
    }

    String role(ClassicalMeta.PerformerEntry performer) {
        ClassicalArtist artist = get(performer);
        return artist == null || artist.role.isEmpty() ? performer.role : artist.role;
    }

    String category(ClassicalMeta.PerformerEntry performer) {
        String role = role(performer);
        return "指挥".equals(role) || "乐团".equals(role) ? role : "演绎";
    }

    /** Return null to use the normal album artwork for an unmatched or unillustrated profile. */
    FrameLayout portrait(ClassicalMeta.PerformerEntry performer, int dp, boolean enlarge) {
        ClassicalArtist artist = get(performer);
        if (artist == null || artist.imagePath.isEmpty() || unavailable.contains(artist.imagePath)) return null;
        int pixels = ui.dp(dp);
        FrameLayout frame = new FrameLayout(ui);
        frame.setLayoutParams(new LinearLayout.LayoutParams(pixels, pixels));
        frame.setBackground(ui.shapeWithStroke(SELECTED_SURFACE, ACCENT_BORDER, 1, artist.orchestra() ? 12 : dp));
        frame.setClipToOutline(true);
        TextView initial = ui.text(artist.name.substring(0, 1), 20, GOLD, true);
        initial.setGravity(Gravity.CENTER);
        frame.addView(initial, new FrameLayout.LayoutParams(-1, -1));
        ImageView image = new ImageView(ui);
        frame.addView(image, new FrameLayout.LayoutParams(-1, -1));
        String caption = artist.subject.isEmpty() ? artist.name : artist.subject;
        image.setContentDescription(caption);
        if (enlarge) image.setOnClickListener(v -> ui.zoomCover(image, null, caption, null, null));
        Bitmap cached = portraits.get(artist.imagePath);
        if (cached != null) {
            frame.removeView(initial);
            crop(image, cached, pixels, artist.position);
        } else ui.worker.submit(() -> {
            Bitmap bitmap = decode(artist.imagePath);
            ui.handler.post(() -> {
                if (ui.isDestroyed()) return;
                frame.removeView(initial);
                if (bitmap == null) {
                    unavailable.add(artist.imagePath);
                    image.setContentDescription("专辑封面");
                    image.setScaleType(ImageView.ScaleType.CENTER_CROP);
                    if (performer.sample() != null) ui.artwork.load(image, performer.sample(), 260);
                } else {
                    portraits.put(artist.imagePath, bitmap);
                    crop(image, bitmap, pixels, artist.position);
                }
            });
        });
        return frame;
    }

    private Bitmap decode(String path) {
        BitmapFactory.Options options = new BitmapFactory.Options();
        options.inJustDecodeBounds = true;
        try (InputStream bounds = ui.getAssets().open(path); InputStream data = ui.getAssets().open(path)) {
            BitmapFactory.decodeStream(bounds, null, options);
            options.inSampleSize = 1;
            while (Math.max(options.outWidth, options.outHeight) / options.inSampleSize > 768) {
                options.inSampleSize *= 2;
            }
            options.inJustDecodeBounds = false;
            return BitmapFactory.decodeStream(data, null, options);
        } catch (IOException ignored) {
            return null;
        }
    }

    private void crop(ImageView image, Bitmap bitmap, int pixels, int position) {
        image.setScaleType(ImageView.ScaleType.MATRIX);
        image.setImageBitmap(bitmap);
        int width = image.getDrawable().getIntrinsicWidth(), height = image.getDrawable().getIntrinsicHeight();
        float scale = pixels / (float) Math.min(width, height);
        Matrix transform = new Matrix();
        transform.setScale(scale, scale);
        transform.postTranslate((pixels - width * scale) / 2, (pixels - height * scale) * position / 100f);
        image.setImageMatrix(transform);
    }

    void biography(ClassicalArtist artist, LinearLayout recommendation) {
        LinearLayout card = ui.column();
        card.setBackground(ui.shapeWithStroke(SURFACE, BORDER, 1, 14));
        card.setPadding(ui.dp(14), ui.dp(12), ui.dp(14), ui.dp(6));
        if (!artist.bio.isEmpty()) card.addView(paragraph(artist.bio, 14, INK));
        if (!artist.listen.isEmpty()) {
            TextView heading = ui.text("聆听线索", 13, GOLD, true);
            heading.setPadding(0, ui.dp(12), 0, ui.dp(4));
            card.addView(heading);
            card.addView(paragraph(artist.listen, 14, INK));
        }
        if (recommendation != null) {
            LinearLayout.LayoutParams layout = new LinearLayout.LayoutParams(-1, -2);
            layout.topMargin = ui.dp(10);
            card.addView(recommendation, layout);
        }
        String photo = artist.subject.isEmpty() ? "" : "图为" + artist.subject;
        if (!artist.credit.isEmpty()) photo += (photo.isEmpty() ? "图片署名 · " : "\n") + artist.credit;
        if (!artist.license.isEmpty()) photo += (photo.isEmpty() ? "" : " · ") + artist.license;
        if (!photo.isEmpty()) {
            TextView attribution = paragraph(photo, 12, MUTED);
            attribution.setPadding(0, ui.dp(14), 0, 0);
            card.addView(attribution);
        }
        LinearLayout links = ui.row();
        addLink(ui, links, "资料来源", artist.source);
        addLink(ui, links, "图片来源", artist.imageSource);
        addLink(ui, links, "许可条款", artist.licenseUrl);
        if (links.getChildCount() > 0) card.addView(links);
        ui.content.addView(card);
    }

    private TextView paragraph(String value, int size, int color) {
        TextView text = ui.text(value, size, color, false);
        text.setLineSpacing(ui.dp(4), 1f);
        text.setTextIsSelectable(true);
        return text;
    }

    static void addLink(MainActivity ui, LinearLayout links, String label, String address) {
        if (address.isEmpty()) return;
        Uri url = Uri.parse(address);
        Button link = ui.action(label, "在浏览器打开" + label + "，" + url.getHost(), () -> {
            try {
                ui.startActivity(new Intent(Intent.ACTION_VIEW, url).addCategory(Intent.CATEGORY_BROWSABLE));
            } catch (ActivityNotFoundException | SecurityException noBrowser) {
                ui.copyText(label, address);
            }
        });
        link.setTextSize(13);
        link.setTextColor(GOLD);
        link.setPadding(0, 0, 0, 0);
        ui.longPressToCopy(link, label, () -> address);
        links.addView(link, new LinearLayout.LayoutParams(0, -2, 1));
    }
}
