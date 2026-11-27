package tech.serod.scrapbook.client.ui;

import java.util.ArrayList;
import java.util.List;
import java.util.Locale;
import net.minecraft.ChatFormatting;
import net.minecraft.Util;
import net.minecraft.client.Minecraft;
import net.minecraft.client.gui.GuiGraphics;
import net.minecraft.client.gui.components.Button;
import net.minecraft.client.gui.components.PlayerFaceRenderer;
import net.minecraft.client.gui.components.Tooltip;
import net.minecraft.client.gui.screens.LoadingDotsText;
import net.minecraft.client.gui.screens.Screen;
import net.minecraft.network.chat.CommonComponents;
import net.minecraft.network.chat.Component;
import net.minecraft.network.chat.MutableComponent;
import net.minecraft.util.FormattedCharSequence;
import net.minecraft.network.chat.Style;
import net.minecraft.network.chat.FormattedText;
import net.minecraft.locale.Language;
import org.lwjgl.glfw.GLFW;
import tech.serod.scrapbook.api.model.PlayerRef;
import tech.serod.scrapbook.api.model.Screenshot;
import tech.serod.scrapbook.api.model.WorldInfo;
import tech.serod.scrapbook.client.ScrapbookServices;
import tech.serod.scrapbook.client.ScreenshotHandler;
import tech.serod.scrapbook.client.XaeroWaypoints;

/**
 * Full screen view: original image fitted to the window, author, date, dimension and
 * coordinates, arrows (keyboard too) for previous and next, and for the owner Publish /
 * Make private and Delete.
 */
final class ViewerScreen extends Screen implements GalleryUi {
    private static final int SIDE = 28;
    private static final int LINE = 11;

    private final GalleryScreen gallery;
    private final GallerySession session;
    private final GalleryFeed feed;
    private int index;
    private boolean busy;
    private int knownSize;

    private int imageBottom;
    private Button visibilityButton;

    ViewerScreen(GalleryScreen gallery, GallerySession session, GalleryFeed feed, int index) {
        super(Component.translatable("scrapbook.viewer.title"));
        this.gallery = gallery;
        this.session = session;
        this.feed = feed;
        this.index = index;
    }

    private Screenshot current() {
        if (feed.items.isEmpty()) {
            return null;
        }
        index = Math.max(0, Math.min(index, feed.items.size() - 1));
        return feed.items.get(index);
    }

    /** Maximum number of lines for the caption and for the world line. */
    private static final int MAX_WRAPPED_LINES = 2;

    /** Text below the image; the first line is drawn after the owner's head. */
    private record Info(FormattedCharSequence first, List<FormattedCharSequence> rest) {
        int lines() {
            return 1 + rest.size();
        }
    }

    /** Builds the info lines, wrapped or clipped so they never leave the screen. */
    private Info info(Screenshot s) {
        int maxWidth = Math.max(40, width - 16);
        FormattedCharSequence first = GalleryGrid.clip(font, Component.empty().append(GalleryGrid.ownerName(s))
                .append(Component.literal(" · " + Texts.dateTime(s.takenAt())).withStyle(ChatFormatting.GRAY)),
                maxWidth - 11);
        List<FormattedCharSequence> rest = new ArrayList<>();
        MutableComponent details = Component.literal(s.width() + "×" + s.height() + " · " + Texts.size(s.sizeBytes()) + " · ")
                .withStyle(ChatFormatting.GRAY)
                .append(Component.translatable(s.isPublic() ? "scrapbook.gallery.public" : "scrapbook.gallery.private")
                        .withStyle(s.isPublic() ? ChatFormatting.GREEN : ChatFormatting.GRAY));
        rest.addAll(wrap(details, maxWidth));
        String caption = Texts.caption(s.caption());
        if (!caption.isEmpty()) {
            rest.addAll(wrap(Component.literal(caption).withStyle(ChatFormatting.ITALIC), maxWidth));
        }
        WorldInfo world = s.world();
        if (world != null) {
            MutableComponent line = Component.literal(String.format(Locale.ROOT, "X %d  Y %d  Z %d",
                    (long) Math.floor(world.x()), (long) Math.floor(world.y()), (long) Math.floor(world.z())));
            if (world.dimension() != null) {
                line.append(" · ").append(world.dimension());
            }
            if (world.biome() != null) {
                line.append(" · ").append(biomeName(world.biome()));
            }
            rest.addAll(wrap(line.withStyle(ChatFormatting.GRAY), maxWidth));
        }
        return new Info(first, rest);
    }

    /** Wraps to {@code maxWidth}, at most {@link #MAX_WRAPPED_LINES} lines; the last one is clipped. */
    private List<FormattedCharSequence> wrap(Component text, int maxWidth) {
        List<FormattedText> parts = font.getSplitter().splitLines(text, maxWidth, Style.EMPTY);
        List<FormattedCharSequence> out = new ArrayList<>();
        for (int i = 0; i < parts.size() && i < MAX_WRAPPED_LINES; i++) {
            FormattedText part = parts.get(i);
            if (i == MAX_WRAPPED_LINES - 1 && parts.size() > MAX_WRAPPED_LINES) {
                // More text than fits: end the last line with an ellipsis.
                out.add(GalleryGrid.clip(font, FormattedText.composite(part, FormattedText.of(" …")), maxWidth));
            } else {
                out.add(Language.getInstance().getVisualOrder(part));
            }
        }
        return out;
    }

    @Override
    protected void init() {
        knownSize = feed.items.size();
        Screenshot s = current();
        if (s == null) {
            return;
        }
        int footer = 6 + info(s).lines() * LINE + 4 + 20 + 6;
        imageBottom = height - footer;

        // Arrows at the sides, centred on the image.
        int arrowY = (6 + imageBottom) / 2 - 10;
        Button prev = addRenderableWidget(Button.builder(Component.literal("<"), b -> move(-1))
                .bounds(4, arrowY, 20, 20).tooltip(Tooltip.create(Component.translatable("scrapbook.viewer.previous"))).build());
        Button next = addRenderableWidget(Button.builder(Component.literal(">"), b -> move(1))
                .bounds(width - 24, arrowY, 20, 20).tooltip(Tooltip.create(Component.translatable("scrapbook.viewer.next"))).build());
        prev.active = index > 0;
        next.active = index < feed.items.size() - 1 || feed.hasMore();

        // Bottom buttons.
        List<Button> buttons = new ArrayList<>();
        if (isOwner(s)) {
            visibilityButton = Button.builder(Component.translatable(s.isPublic()
                    ? "scrapbook.viewer.make_private" : "scrapbook.viewer.publish"), b -> toggleVisibility()).build();
            visibilityButton.active = !busy;
            buttons.add(visibilityButton);
            Button delete = Button.builder(Component.translatable("scrapbook.viewer.delete"), b -> confirmDelete()).build();
            delete.active = !busy;
            buttons.add(delete);
        }
        // Only where the coordinates mean something: on the configured server, not in single
        // player or on another server.
        if (s.world() != null && s.world().dimension() != null && XaeroWaypoints.isAvailable()
                && ScreenshotHandler.onConfiguredServer(Minecraft.getInstance())) {
            buttons.add(Button.builder(Component.translatable("scrapbook.viewer.add_waypoint"), b -> addWaypoint())
                    .tooltip(Tooltip.create(Component.translatable("scrapbook.viewer.add_waypoint.tooltip"))).build());
        }
        buttons.add(Button.builder(CommonComponents.GUI_BACK, b -> onClose()).build());
        int bw = Math.min(120, (width - 16 - 6 * (buttons.size() - 1)) / buttons.size());
        int total = bw * buttons.size() + 6 * (buttons.size() - 1);
        int x = (width - total) / 2;
        int y = height - 26;
        for (Button b : buttons) {
            b.setRectangle(bw, 20, x, y);
            addRenderableWidget(b);
            x += bw + 6;
        }
    }

    private boolean isOwner(Screenshot s) {
        if (feed.mine) {
            return true;
        }
        PlayerRef me = ScrapbookServices.get().api().authenticatedPlayer();
        String myUuid = me != null ? me.uuid() : minecraft.getUser().getProfileId().toString();
        return s.owner() != null && myUuid != null && myUuid.equalsIgnoreCase(s.owner().uuid());
    }

    private void move(int delta) {
        int target = index + delta;
        if (target < 0) {
            return;
        }
        if (target >= feed.items.size()) {
            // At the end of the loaded list: request the next page, then it will be possible to go on.
            if (feed.hasMore()) {
                feed.loadMore();
            }
            return;
        }
        index = target;
        rebuildWidgets();
    }

    // ------------------------------------------------------------------ actions

    private void toggleVisibility() {
        Screenshot s = current();
        if (s == null || busy) {
            return;
        }
        busy = true;
        rebuildWidgets();
        ScrapbookServices services = ScrapbookServices.get();
        boolean makePublic = !s.isPublic();
        services.async(() -> services.api().patch(s.id(), makePublic, null)).whenComplete((updated, error) -> {
            busy = false;
            if (error != null) {
                services.notifier().errorToast(Component.translatable("scrapbook.toast.visibility_failed"), error);
            } else {
                feed.replace(updated);
                gallery.otherFeedChanged(feed);
                services.notifier().actionToast(Component.translatable(updated.isPublic()
                                ? "scrapbook.toast.published" : "scrapbook.toast.made_private"),
                        Component.translatable(updated.isPublic()
                                ? "scrapbook.toast.published.detail" : "scrapbook.toast.made_private.detail"));
            }
            if (minecraft.screen == this) {
                rebuildWidgets();
            }
        });
    }

    /** Adds a Xaero waypoint at the screenshot's position; on the main thread, as Xaero requires. */
    private void addWaypoint() {
        Screenshot s = current();
        if (s == null || s.world() == null || !ScreenshotHandler.onConfiguredServer(Minecraft.getInstance())) {
            return;
        }
        WorldInfo world = s.world();
        String caption = Texts.caption(s.caption());
        String name = !caption.isEmpty() ? caption
                : s.owner() != null && s.owner().name() != null
                ? Component.translatable("scrapbook.waypoint.name", s.owner().name()).getString()
                : Component.translatable("scrapbook.waypoint.name.date", Texts.dateTime(s.takenAt())).getString();
        ScrapbookServices services = ScrapbookServices.get();
        XaeroWaypoints.Result result = XaeroWaypoints.add(world, name);
        switch (result) {
            case ADDED -> services.notifier().actionToast(Component.translatable("scrapbook.toast.waypoint_added"),
                    Component.translatable("scrapbook.toast.waypoint_added.detail", name));
            case ALREADY_ADDED -> services.notifier().actionToast(
                    Component.translatable("scrapbook.toast.waypoint_exists"), Component.literal(name));
            case NO_SESSION -> services.notifier().actionToast(Component.translatable("scrapbook.toast.waypoint_failed"),
                    Component.translatable("scrapbook.toast.waypoint_no_world"));
            case DIMENSION_UNKNOWN, FAILED -> {
                // Never put it in the wrong dimension: say so and give the coordinates instead.
                services.notifier().actionToast(Component.translatable("scrapbook.toast.waypoint_failed"),
                        Component.translatable(result == XaeroWaypoints.Result.DIMENSION_UNKNOWN
                                ? "scrapbook.toast.waypoint_dimension" : "scrapbook.toast.waypoint_error"));
                services.notifier().showPosition(Component.translatable("scrapbook.chat.position", name),
                        world.x(), world.y(), world.z());
            }
        }
    }

    private void confirmDelete() {
        Screenshot s = current();
        if (s == null || busy) {
            return;
        }
        minecraft.setScreen(new GalleryConfirmScreen(yes -> {
            minecraft.setScreen(this);
            if (yes) {
                delete(s);
            }
        }, Component.translatable("scrapbook.confirm.delete.title"),
                Component.translatable("scrapbook.confirm.delete.message"),
                Component.translatable("scrapbook.viewer.delete"), CommonComponents.GUI_CANCEL));
    }

    private void delete(Screenshot s) {
        busy = true;
        rebuildWidgets();
        ScrapbookServices services = ScrapbookServices.get();
        services.async(() -> {
            services.api().delete(s.id());
            return Boolean.TRUE;
        }).whenComplete((ok, error) -> {
            busy = false;
            if (error != null) {
                services.notifier().errorToast(Component.translatable("scrapbook.toast.delete_failed"), error);
                if (minecraft.screen == this) {
                    rebuildWidgets();
                }
                return;
            }
            feed.remove(s.id());
            gallery.otherFeedChanged(feed);
            services.notifier().actionToast(Component.translatable("scrapbook.toast.deleted"), Component.empty());
            if (minecraft.screen != this) {
                return;
            }
            if (feed.items.isEmpty()) {
                onClose();
            } else {
                rebuildWidgets();
            }
        });
    }

    // ------------------------------------------------------------------ input and drawing

    @Override
    public boolean keyPressed(int keyCode, int scanCode, int modifiers) {
        // Left/right arrows change image instead of moving the focus.
        if (keyCode == GLFW.GLFW_KEY_LEFT) {
            move(-1);
            return true;
        }
        if (keyCode == GLFW.GLFW_KEY_RIGHT) {
            move(1);
            return true;
        }
        return super.keyPressed(keyCode, scanCode, modifiers);
    }

    @Override
    public void tick() {
        super.tick();
        session.tick();
        // A new page arrived (or the list changed): update the arrows.
        if (feed.items.size() != knownSize) {
            rebuildWidgets();
        }
    }

    @Override
    public void render(GuiGraphics g, int mouseX, int mouseY, float partialTick) {
        super.render(g, mouseX, mouseY, partialTick);
        Screenshot s = current();
        if (s == null) {
            return;
        }
        int x = SIDE;
        int y = 6;
        int w = width - 2 * SIDE;
        int h = imageBottom - y;
        g.fill(x, y, x + w, y + h, 0x66000000);

        GallerySession.Image original = session.original(s);
        if (original.ready()) {
            GalleryGrid.drawFitted(g, original, x, y, w, h);
        } else {
            // While the original arrives, the enlarged thumbnail is shown, if available.
            GallerySession.Image thumb = session.readyThumbnail(s.id());
            if (thumb != null) {
                GalleryGrid.drawFitted(g, thumb, x, y, w, h);
            }
            Component status = original.failed
                    ? Component.translatable("scrapbook.viewer.original_error")
                    : Component.literal(LoadingDotsText.get(Util.getMillis()));
            g.drawCenteredString(font, status, width / 2, y + h - 14, original.failed ? 0xFFFF8080 : 0xFFC0C0C0);
        }

        renderInfo(g, s, imageBottom + 6);
        if (feed.isLoading()) {
            g.drawCenteredString(font, LoadingDotsText.get(Util.getMillis()), width - 14, y + h / 2 + 14, 0xFF808080);
        }
    }

    private void renderInfo(GuiGraphics g, Screenshot s, int y) {
        Info info = info(s);
        int x = (width - font.width(info.first()) - 11) / 2;
        PlayerFaceRenderer.draw(g, SkinHeads.get(s.owner() != null ? s.owner().uuid() : ""), x, y, 8);
        g.drawString(font, info.first(), x + 11, y, 0xFFFFFFFF);
        for (FormattedCharSequence line : info.rest()) {
            y += LINE;
            g.drawString(font, line, (width - font.width(line)) / 2, y, 0xFFFFFFFF);
        }
    }

    /** Translated biome name if the game knows it, otherwise the identifier. */
    private static Component biomeName(String id) {
        int colon = id.indexOf(':');
        String key = colon > 0 ? "biome." + id.substring(0, colon) + "." + id.substring(colon + 1) : "biome.minecraft." + id;
        return Component.translatableWithFallback(key, id);
    }

    @Override
    public void onClose() {
        minecraft.setScreen(gallery);
    }

    @Override
    public void removed() {
        session.scheduleCloseCheck();
    }
}
