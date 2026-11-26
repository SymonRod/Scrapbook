package tech.serod.scrapbook.client.ui;

import java.util.ArrayList;
import java.util.List;
import net.minecraft.ChatFormatting;
import net.minecraft.Util;
import net.minecraft.client.Minecraft;
import net.minecraft.client.gui.Font;
import net.minecraft.client.gui.GuiGraphics;
import net.minecraft.client.gui.components.ObjectSelectionList;
import net.minecraft.client.gui.components.PlayerFaceRenderer;
import net.minecraft.client.gui.screens.LoadingDotsText;
import net.minecraft.client.gui.screens.Screen;
import net.minecraft.network.chat.CommonComponents;
import net.minecraft.network.chat.Component;
import net.minecraft.resources.ResourceLocation;
import net.minecraft.util.FormattedCharSequence;
import org.lwjgl.glfw.GLFW;
import tech.serod.scrapbook.api.model.Screenshot;

/**
 * Thumbnail grid built on a vanilla list: each list row holds {@code columns} cells. This
 * way background, separator, scroll bar and mouse wheel are the game's own and follow
 * resource packs.
 */
final class GalleryGrid extends ObjectSelectionList<GalleryGrid.Row> {
    /** Desired cell width; the number of columns adapts to the window. */
    static final int TARGET_CELL_WIDTH = 140;
    static final int MIN_CELL_WIDTH = 96;
    static final int GAP = 8;
    /** Space below the thumbnail: head + name, date. */
    static final int CAPTION_HEIGHT = 24;
    private static final int SIDE_MARGIN = 20;
    private static final ResourceLocation LOCK_SPRITE = ResourceLocation.withDefaultNamespace("container/cartography_table/locked");

    /** Measures computed from the available width. */
    record Metrics(int rowWidth, int columns, int cellWidth, int thumbHeight, int itemHeight) {
        static Metrics compute(int listWidth) {
            int rowWidth = Math.max(MIN_CELL_WIDTH, listWidth - 2 * SIDE_MARGIN);
            int columns = Math.max(1, (rowWidth + GAP) / (TARGET_CELL_WIDTH + GAP));
            int cellWidth = (rowWidth - GAP * (columns - 1)) / columns;
            int thumbHeight = cellWidth * 9 / 16;
            // +4: the list draws each row itemHeight - 4 tall.
            int itemHeight = thumbHeight + CAPTION_HEIGHT + GAP + 4;
            return new Metrics(rowWidth, columns, cellWidth, thumbHeight, itemHeight);
        }
    }

    private final GalleryScreen screen;
    private final GallerySession session;
    private final GalleryFeed feed;
    private final Metrics metrics;
    /** Cell chosen with the keyboard, -1 if none. */
    private int keyboardIndex = -1;

    GalleryGrid(Minecraft mc, GalleryScreen screen, GallerySession session, GalleryFeed feed, int width, int height, int y) {
        this(mc, screen, session, feed, width, height, y, Metrics.compute(width));
    }

    private GalleryGrid(Minecraft mc, GalleryScreen screen, GallerySession session, GalleryFeed feed, int width, int height,
                        int y, Metrics metrics) {
        super(mc, width, height, y, metrics.itemHeight());
        this.screen = screen;
        this.session = session;
        this.feed = feed;
        this.metrics = metrics;
        rebuildRows();
        setClampedScrollAmount(feed.scroll);
    }

    /** Rebuilds the rows after the list changed, keeping the scroll position. */
    void rebuildRows() {
        double scroll = getScrollAmount();
        List<Row> rows = new ArrayList<>();
        for (int i = 0; i < feed.items.size(); i += metrics.columns()) {
            rows.add(new Row(i));
        }
        replaceEntries(rows);
        setClampedScrollAmount(scroll);
        if (keyboardIndex >= feed.items.size()) {
            keyboardIndex = feed.items.size() - 1;
        }
    }

    @Override
    public int getRowWidth() {
        return metrics.rowWidth();
    }

    @Override
    protected boolean isSelectedItem(int index) {
        // The selection is drawn on a single cell, not on the whole row.
        return false;
    }

    @Override
    protected void renderListSeparators(GuiGraphics g) {
        // The tab bar already draws the top separator: only the bottom one is drawn here.
        ResourceLocation footer = minecraft.level == null ? Screen.FOOTER_SEPARATOR : Screen.INWORLD_FOOTER_SEPARATOR;
        com.mojang.blaze3d.systems.RenderSystem.enableBlend();
        g.blit(footer, getX(), getBottom(), 0.0F, 0.0F, getWidth(), 2, 32, 2);
        com.mojang.blaze3d.systems.RenderSystem.disableBlend();
    }

    @Override
    public void renderWidget(GuiGraphics g, int mouseX, int mouseY, float partialTick) {
        super.renderWidget(g, mouseX, mouseY, partialTick);
        feed.scroll = getScrollAmount();
        // Progressive loading: near the bottom the next page is requested.
        if (feed.hasMore() && !feed.isLoading() && feed.error() == null && feed.loadedOnce()
                && getScrollAmount() >= getMaxScroll() - itemHeight * 2) {
            feed.loadMore();
        }
    }

    /** Index of the cell under the mouse, or -1. */
    int cellAt(double mouseX, double mouseY) {
        if (!isMouseOver(mouseX, mouseY)) {
            return -1;
        }
        int relY = (int) (mouseY - getY() + getScrollAmount() - 4 - headerHeight);
        if (relY < 0) {
            return -1;
        }
        int row = relY / itemHeight;
        int inRowY = relY % itemHeight;
        int relX = (int) mouseX - getRowLeft();
        if (relX < 0 || inRowY >= metrics.thumbHeight() + CAPTION_HEIGHT) {
            return -1;
        }
        int col = relX / (metrics.cellWidth() + GAP);
        int inCellX = relX % (metrics.cellWidth() + GAP);
        if (col >= metrics.columns() || inCellX >= metrics.cellWidth()) {
            return -1;
        }
        int index = row * metrics.columns() + col;
        return index < feed.items.size() ? index : -1;
    }

    /** Arrow keys move between cells, Enter or Space opens. */
    boolean handleKey(int keyCode) {
        int n = feed.items.size();
        if (n == 0) {
            return false;
        }
        int cols = metrics.columns();
        int index = keyboardIndex;
        switch (keyCode) {
            case GLFW.GLFW_KEY_LEFT -> index = index < 0 ? 0 : Math.max(0, index - 1);
            case GLFW.GLFW_KEY_RIGHT -> index = index < 0 ? 0 : Math.min(n - 1, index + 1);
            case GLFW.GLFW_KEY_UP -> index = index < 0 ? 0 : (index - cols >= 0 ? index - cols : index);
            case GLFW.GLFW_KEY_DOWN -> index = index < 0 ? 0 : Math.min(n - 1, index + cols);
            case GLFW.GLFW_KEY_ENTER, GLFW.GLFW_KEY_KP_ENTER, GLFW.GLFW_KEY_SPACE -> {
                if (keyboardIndex >= 0) {
                    screen.openViewer(feed, keyboardIndex);
                    return true;
                }
                return false;
            }
            default -> {
                return false;
            }
        }
        keyboardIndex = index;
        int rowIndex = index / cols;
        if (rowIndex < children().size()) {
            ensureVisible(children().get(rowIndex));
        }
        return true;
    }

    /** A row of cells. */
    final class Row extends ObjectSelectionList.Entry<Row> {
        private final int start;

        Row(int start) {
            this.start = start;
        }

        @Override
        public Component getNarration() {
            List<Component> parts = new ArrayList<>();
            for (int i = start; i < Math.min(feed.items.size(), start + metrics.columns()); i++) {
                Screenshot s = feed.items.get(i);
                parts.add(Component.translatable("scrapbook.narration.cell", ownerName(s), Texts.dateTime(s.takenAt())));
            }
            return CommonComponents.joinForNarration(parts.toArray(Component[]::new));
        }

        @Override
        public boolean mouseClicked(double mouseX, double mouseY, int button) {
            int index = cellAt(mouseX, mouseY);
            if (index >= 0 && button == 0) {
                keyboardIndex = index;
                screen.openViewer(feed, index);
                return true;
            }
            return false;
        }

        @Override
        public void render(GuiGraphics g, int rowIndex, int top, int left, int width, int height, int mouseX, int mouseY,
                           boolean hovering, float partialTick) {
            int hoveredIndex = hovering ? cellAt(mouseX, mouseY) : -1;
            for (int c = 0; c < metrics.columns(); c++) {
                int index = start + c;
                if (index >= feed.items.size()) {
                    break;
                }
                int x = left + c * (metrics.cellWidth() + GAP);
                boolean highlighted = index == hoveredIndex
                        || (index == keyboardIndex && GalleryGrid.this.isFocused()
                        && minecraft.getLastInputType().isKeyboard());
                renderCell(g, feed.items.get(index), x, top, highlighted);
            }
        }

        private void renderCell(GuiGraphics g, Screenshot s, int x, int y, boolean highlighted) {
            Font font = minecraft.font;
            int w = metrics.cellWidth();
            int h = metrics.thumbHeight();

            // Thumbnail frame.
            g.fill(x, y, x + w, y + h, 0x66000000);
            GallerySession.Image img = session.thumbnail(s);
            if (img.ready()) {
                drawFitted(g, img, x, y, w, h);
            } else if (img.failed) {
                g.drawCenteredString(font, Component.translatable("scrapbook.gallery.image_error"),
                        x + w / 2, y + h / 2 - 4, 0xFFAAAAAA);
            } else {
                g.drawCenteredString(font, LoadingDotsText.get(Util.getMillis()), x + w / 2, y + h / 2 - 4, 0xFF808080);
            }
            if (!s.isPublic()) {
                g.blitSprite(LOCK_SPRITE, x + 3, y + 3, 10, 14);
            }
            if (highlighted) {
                g.renderOutline(x - 1, y - 1, w + 2, h + 2, 0xFFFFFFFF);
            }

            // Head, name and date.
            int ty = y + h + 3;
            String uuid = s.owner() != null ? s.owner().uuid() : "";
            PlayerFaceRenderer.draw(g, SkinHeads.get(uuid), x, ty, 8);
            g.drawString(font, clip(font, ownerName(s), w - 11), x + 11, ty, 0xFFFFFFFF);
            g.drawString(font, clip(font, Component.literal(Texts.dateTime(s.takenAt())), w), x, ty + 11, 0xFFA0A0A0);

            if (highlighted) {
                screen.setTooltipForNextRenderPass(tooltip(s));
            }
        }
    }

    /** Draws the image fitted into the frame, keeping its aspect ratio. */
    static void drawFitted(GuiGraphics g, GallerySession.Image img, int x, int y, int w, int h) {
        double scale = Math.min((double) w / img.width, (double) h / img.height);
        int dw = Math.max(1, (int) Math.round(img.width * scale));
        int dh = Math.max(1, (int) Math.round(img.height * scale));
        int dx = x + (w - dw) / 2;
        int dy = y + (h - dh) / 2;
        g.blit(img.location, dx, dy, dw, dh, 0.0F, 0.0F, img.width, img.height, img.width, img.height);
    }

    static Component ownerName(Screenshot s) {
        return Component.literal(s.owner() != null && s.owner().name() != null ? s.owner().name() : "?");
    }

    /** Clips the text to {@code width}, ending it with an ellipsis if it does not fit. */
    static FormattedCharSequence clip(Font font, net.minecraft.network.chat.FormattedText text, int width) {
        if (font.width(text) <= width) {
            return net.minecraft.locale.Language.getInstance().getVisualOrder(text);
        }
        Component ellipsis = Component.literal("…");
        return net.minecraft.locale.Language.getInstance().getVisualOrder(
                net.minecraft.network.chat.FormattedText.composite(
                        font.substrByWidth(text, Math.max(0, width - font.width(ellipsis))), ellipsis));
    }

    private static Component tooltip(Screenshot s) {
        var lines = Component.empty();
        String caption = Texts.caption(s.caption());
        if (!caption.isEmpty()) {
            // The tooltip wraps long text by itself.
            lines.append(Component.literal(caption)).append("\n");
        }
        lines.append(Component.translatable(s.isPublic() ? "scrapbook.gallery.public" : "scrapbook.gallery.private")
                .withStyle(s.isPublic() ? ChatFormatting.GREEN : ChatFormatting.GRAY));
        lines.append("\n").append(Component.literal(s.width() + "×" + s.height() + " · " + Texts.size(s.sizeBytes()))
                .withStyle(ChatFormatting.GRAY));
        return lines;
    }
}
