package tech.serod.scrapbook.client.ui;

import com.mojang.blaze3d.platform.NativeImage;
import java.io.ByteArrayInputStream;
import java.io.IOException;
import java.util.HashMap;
import java.util.Iterator;
import java.util.Map;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.atomic.AtomicLong;
import net.minecraft.Util;
import net.minecraft.client.Minecraft;
import net.minecraft.resources.ResourceLocation;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import tech.serod.scrapbook.api.model.Screenshot;
import tech.serod.scrapbook.client.ScrapbookServices;

/**
 * State shared by the gallery screens while one of them is open: the two tabs and the
 * image textures. Leaving the gallery releases every texture; thumbnails that have been
 * out of view for a few seconds are released too.
 */
final class GallerySession {
    private static final Logger LOGGER = LoggerFactory.getLogger("scrapbook");
    /** A thumbnail not drawn for this long is freed from video memory. */
    private static final long THUMBNAIL_IDLE_MS = 5000;
    private static final int MAX_ORIGINAL_SIDE = 4096;
    private static final AtomicLong SEQUENCE = new AtomicLong();

    private static GallerySession current;

    /** An image: loading, ready or failed. Touched from the main thread only. */
    static final class Image {
        ResourceLocation location;
        int width;
        int height;
        boolean failed;
        long lastUsed;

        boolean ready() {
            return location != null;
        }
    }

    final GalleryFeed mine = new GalleryFeed(true);
    final GalleryFeed everyone = new GalleryFeed(false);
    private final Map<String, Image> thumbnails = new HashMap<>();
    private String originalId;
    private Image original;
    private boolean closed;
    private String baseUrl;

    private GallerySession() {
    }

    /** If the service address changed since the lists were loaded, they start over. */
    void checkBaseUrl(String current) {
        if (baseUrl != null && !baseUrl.equals(current)) {
            for (Image img : thumbnails.values()) {
                release(img);
            }
            thumbnails.clear();
            releaseOriginal();
            mine.refresh();
            everyone.refresh();
        }
        baseUrl = current;
    }

    /** The open session, or a new one. */
    static GallerySession obtain() {
        if (current == null || current.closed) {
            current = new GallerySession();
        }
        return current;
    }

    /**
     * Call it from {@code Screen.removed()}: on the next loop iteration, if the new screen
     * is not a gallery screen, the session is closed.
     */
    void scheduleCloseCheck() {
        Minecraft mc = Minecraft.getInstance();
        mc.tell(() -> {
            if (!(mc.screen instanceof GalleryUi)) {
                close();
            }
        });
    }

    void close() {
        if (closed) {
            return;
        }
        closed = true;
        for (Image img : thumbnails.values()) {
            release(img);
        }
        thumbnails.clear();
        releaseOriginal();
        if (current == this) {
            current = null;
        }
    }

    /** Call it on every screen tick: frees thumbnails no longer visible. */
    void tick() {
        long now = Util.getMillis();
        Iterator<Image> it = thumbnails.values().iterator();
        while (it.hasNext()) {
            Image img = it.next();
            if (now - img.lastUsed > THUMBNAIL_IDLE_MS) {
                release(img);
                it.remove();
            }
        }
    }

    /** The thumbnail; starts loading it if needed. Call it only for visible ones. */
    Image thumbnail(Screenshot s) {
        Image img = thumbnails.get(s.id());
        if (img == null) {
            img = new Image();
            thumbnails.put(s.id(), img);
            Image target = img;
            load(ScrapbookServices.get().media().thumbnail(s), "thumb", s.id(), 0, 0, target,
                    () -> !closed && thumbnails.get(s.id()) == target);
        }
        img.lastUsed = Util.getMillis();
        return img;
    }

    /** Forgets failed images, so they are tried again on the next draw. */
    void forgetFailed() {
        thumbnails.values().removeIf(img -> img.failed);
        if (original != null && original.failed) {
            original = null;
            originalId = null;
        }
    }

    /** The thumbnail, only if already ready (starts no loading). */
    Image readyThumbnail(String id) {
        Image img = thumbnails.get(id);
        if (img != null) {
            img.lastUsed = Util.getMillis();
        }
        return img != null && img.ready() ? img : null;
    }

    /** The full resolution original; only one at a time stays in memory. */
    Image original(Screenshot s) {
        if (s.id().equals(originalId) && original != null) {
            return original;
        }
        releaseOriginal();
        Image img = new Image();
        originalId = s.id();
        original = img;
        var window = Minecraft.getInstance().getWindow();
        int maxW = Math.min(MAX_ORIGINAL_SIDE, Math.max(512, window.getWidth()));
        int maxH = Math.min(MAX_ORIGINAL_SIDE, Math.max(512, window.getHeight()));
        load(ScrapbookServices.get().media().original(s), "original", s.id(), maxW, maxH, img,
                () -> !closed && original == img);
        return img;
    }

    private void releaseOriginal() {
        if (original != null) {
            release(original);
        }
        original = null;
        originalId = null;
    }

    private void load(CompletableFuture<byte[]> bytes, String kind, String id, int maxW, int maxH, Image target,
                      java.util.function.BooleanSupplier stillWanted) {
        ScrapbookServices services = ScrapbookServices.get();
        Minecraft mc = Minecraft.getInstance();
        bytes.thenApplyAsync(data -> decode(data, maxW, maxH), services.network()).whenComplete((image, error) ->
                mc.execute(() -> {
                    if (!stillWanted.getAsBoolean()) {
                        // The screen was closed or the image is no longer needed.
                        if (image != null) {
                            image.close();
                        }
                        return;
                    }
                    if (error != null) {
                        LOGGER.debug("Scrapbook: {} image of {} not loaded: {}", kind, id, error.toString());
                        target.failed = true;
                        return;
                    }
                    try {
                        ResourceLocation loc = ResourceLocation.fromNamespaceAndPath("scrapbook",
                                "gallery/" + kind + "/" + id + "_" + SEQUENCE.incrementAndGet());
                        target.width = image.getWidth();
                        target.height = image.getHeight();
                        mc.getTextureManager().register(loc, new ImageTexture(image));
                        target.location = loc;
                    } catch (RuntimeException e) {
                        image.close();
                        target.failed = true;
                        LOGGER.warn("Scrapbook: cannot create the texture for {}: {}", id, e.toString());
                    }
                }));
    }

    /** Decodes in the background; scales down images larger than {@code maxW×maxH}. */
    private static NativeImage decode(byte[] data, int maxW, int maxH) {
        NativeImage img;
        try {
            img = NativeImage.read(NativeImage.Format.RGBA, new ByteArrayInputStream(data));
        } catch (IOException e) {
            throw new java.io.UncheckedIOException(e);
        }
        if (maxW <= 0 || (img.getWidth() <= maxW && img.getHeight() <= maxH)) {
            return img;
        }
        double scale = Math.min((double) maxW / img.getWidth(), (double) maxH / img.getHeight());
        int w = Math.max(1, (int) Math.round(img.getWidth() * scale));
        int h = Math.max(1, (int) Math.round(img.getHeight() * scale));
        NativeImage scaled = new NativeImage(NativeImage.Format.RGBA, w, h, false);
        try {
            img.resizeSubRectTo(0, 0, img.getWidth(), img.getHeight(), scaled);
        } catch (RuntimeException e) {
            scaled.close();
            throw e;
        } finally {
            img.close();
        }
        return scaled;
    }

    private static void release(Image img) {
        if (img.location != null) {
            Minecraft.getInstance().getTextureManager().release(img.location);
            img.location = null;
        }
    }
}
