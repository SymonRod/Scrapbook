package tech.serod.scrapbook.client.ui;

import com.mojang.blaze3d.systems.RenderSystem;
import java.nio.file.Path;
import java.util.List;
import java.util.function.Consumer;
import net.minecraft.ChatFormatting;
import net.minecraft.Util;
import net.minecraft.client.Minecraft;
import net.minecraft.client.gui.GuiGraphics;
import net.minecraft.client.gui.components.AbstractWidget;
import net.minecraft.client.gui.components.Button;
import net.minecraft.client.gui.components.MultiLineTextWidget;
import net.minecraft.client.gui.components.Tooltip;
import net.minecraft.client.gui.components.tabs.Tab;
import net.minecraft.client.gui.components.tabs.TabManager;
import net.minecraft.client.gui.components.tabs.TabNavigationBar;
import net.minecraft.client.gui.layouts.HeaderAndFooterLayout;
import net.minecraft.client.gui.navigation.ScreenRectangle;
import net.minecraft.client.gui.screens.LoadingDotsText;
import net.minecraft.client.gui.screens.Screen;
import net.minecraft.client.gui.screens.worldselection.CreateWorldScreen;
import net.minecraft.network.chat.CommonComponents;
import net.minecraft.network.chat.Component;
import tech.serod.scrapbook.api.BaseUrls;
import tech.serod.scrapbook.client.BulkUpload;
import tech.serod.scrapbook.client.ClientConfig;
import tech.serod.scrapbook.client.ScrapbookClient;
import tech.serod.scrapbook.client.ScrapbookServices;

/**
 * The gallery: tabs "Mine" and "Everyone", thumbnail grid, buttons at the bottom.
 */
public final class GalleryScreen extends Screen implements GalleryUi {
    private static final Component TITLE = Component.translatable("scrapbook.gallery.title");
    private static final int BUTTON_GAP = 6;

    private final Screen lastScreen;
    private final GallerySession session;
    private final HeaderAndFooterLayout layout = new HeaderAndFooterLayout(this);
    private final TabManager tabManager = new TabManager(this::addRenderableWidget, this::removeWidget);
    private TabNavigationBar tabBar;
    private FeedTab mineTab;
    private FeedTab everyoneTab;
    private int selectedTab;
    private Button uploadOldButton;
    private Button refreshButton;
    private Button doneButton;
    private boolean scanning;
    private boolean configured;
    private MultiLineTextWidget notConfiguredText;
    private int ticks;

    public GalleryScreen(Screen lastScreen) {
        super(TITLE);
        this.lastScreen = lastScreen;
        this.session = GallerySession.obtain();
    }

    /** Opens the gallery on the next main loop iteration (safe from a chat click too). */
    public static void open() {
        Minecraft mc = Minecraft.getInstance();
        mc.tell(() -> mc.setScreen(new GalleryScreen(mc.screen instanceof GalleryUi ? null : mc.screen)));
    }

    /** A tab: holds only the grid of its list. */
    private final class FeedTab implements Tab {
        final GalleryFeed feed;
        final Component title;
        final GalleryGrid grid;

        FeedTab(GalleryFeed feed, Component title, ScreenRectangle area) {
            this.feed = feed;
            this.title = title;
            this.grid = new GalleryGrid(minecraft, GalleryScreen.this, session, feed, area.width(), area.height(), area.top());
            feed.onChange = grid::rebuildRows;
        }

        @Override
        public Component getTabTitle() {
            return title;
        }

        @Override
        public void visitChildren(Consumer<AbstractWidget> consumer) {
            consumer.accept(grid);
        }

        @Override
        public void doLayout(ScreenRectangle area) {
            grid.updateSizeAndPosition(area.width(), area.height(), area.top());
        }
    }

    @Override
    protected void init() {
        configured = ClientConfig.isConfigured();
        if (!configured) {
            initNotConfigured();
            return;
        }
        session.checkBaseUrl(ClientConfig.baseUrl());
        // Tabs are rebuilt on every init (resizing too): the row height depends on the
        // width. Lists and scroll positions live in the session.
        ScreenRectangle area = contentArea();
        mineTab = new FeedTab(session.mine, Component.translatable("scrapbook.gallery.tab.mine"), area);
        everyoneTab = new FeedTab(session.everyone, Component.translatable("scrapbook.gallery.tab.everyone"), area);
        tabBar = TabNavigationBar.builder(tabManager, width).addTabs(mineTab, everyoneTab).build();
        addRenderableWidget(tabBar);

        uploadOldButton = Button.builder(Component.translatable("scrapbook.gallery.upload_old"), b -> uploadOld()).build();
        refreshButton = Button.builder(Component.translatable("scrapbook.gallery.refresh"), b -> refreshCurrent()).build();
        doneButton = Button.builder(CommonComponents.GUI_DONE, b -> onClose()).build();
        for (Button b : List.of(uploadOldButton, refreshButton, doneButton)) {
            b.setTabOrderGroup(1);
            addRenderableWidget(b);
        }

        tabBar.selectTab(selectedTab, false);
        layoutTabs();
        ensureLoaded(currentFeed());
    }

    /** Without a service: explanation, a button to the configuration screen and Done. */
    private void initNotConfigured() {
        tabBar = null;
        notConfiguredText = MultiLineTextWidget.class.cast(addRenderableWidget(new MultiLineTextWidget(
                Component.translatable("scrapbook.gallery.not_configured.title").withStyle(ChatFormatting.BOLD)
                        .append("\n\n")
                        .append(Component.translatable(ClientConfig.baseUrlStatus() == BaseUrls.Status.INSECURE
                                ? "scrapbook.gallery.not_configured.insecure"
                                : "scrapbook.gallery.not_configured.hint", ClientConfig.FILE_NAME)
                                .withStyle(ChatFormatting.RESET)),
                font).setMaxWidth(Math.min(320, width - 40)).setCentered(true)));
        notConfiguredText.setPosition((width - notConfiguredText.getWidth()) / 2,
                Math.max(10, height / 2 - notConfiguredText.getHeight() - 20));
        int y = notConfiguredText.getY() + notConfiguredText.getHeight() + 16;
        addRenderableWidget(Button.builder(Component.translatable("scrapbook.gallery.configure"),
                b -> minecraft.setScreen(ScrapbookClient.configScreen(this))).bounds(width / 2 - 154, y, 150, 20).build());
        addRenderableWidget(Button.builder(CommonComponents.GUI_DONE, b -> onClose())
                .bounds(width / 2 + 4, y, 150, 20).build());
    }

    private ScreenRectangle contentArea() {
        int top = 24; // Height of the tab bar.
        return new ScreenRectangle(0, top, width, height - HeaderAndFooterLayout.DEFAULT_HEADER_AND_FOOTER_HEIGHT - top);
    }

    /**
     * Lays out tab bar, tab area and footer. Resizing goes through the default
     * {@code repositionElements()}, which rebuilds everything: the grid's row height
     * depends on the width.
     */
    private void layoutTabs() {
        tabBar.setWidth(width);
        tabBar.arrangeElements();
        int top = tabBar.getRectangle().bottom();
        int footer = HeaderAndFooterLayout.DEFAULT_HEADER_AND_FOOTER_HEIGHT;
        tabManager.setTabArea(new ScreenRectangle(0, top, width, height - footer - top));
        layout.setHeaderHeight(top);
        layoutFooter();
    }

    /** Bottom buttons, centred; "Upload old screenshots" only in the "Mine" tab. */
    private void layoutFooter() {
        boolean mine = currentTab() == mineTab;
        uploadOldButton.visible = mine;
        List<Button> shown = mine ? List.of(uploadOldButton, refreshButton, doneButton) : List.of(refreshButton, doneButton);
        int available = width - 16;
        int[] widths = new int[shown.size()];
        int total = BUTTON_GAP * (shown.size() - 1);
        for (int i = 0; i < shown.size(); i++) {
            widths[i] = Math.max(80, font.width(shown.get(i).getMessage()) + 16);
            total += widths[i];
        }
        if (total > available) {
            // Narrow window: shrink them proportionally (text that does not fit scrolls by itself).
            double factor = (double) (available - BUTTON_GAP * (shown.size() - 1)) / (total - BUTTON_GAP * (shown.size() - 1));
            total = BUTTON_GAP * (shown.size() - 1);
            for (int i = 0; i < widths.length; i++) {
                widths[i] = Math.max(40, (int) (widths[i] * factor));
                total += widths[i];
            }
        }
        int x = (width - total) / 2;
        int y = height - HeaderAndFooterLayout.DEFAULT_HEADER_AND_FOOTER_HEIGHT + 7;
        for (int i = 0; i < shown.size(); i++) {
            Button b = shown.get(i);
            b.setRectangle(widths[i], 20, x, y);
            x += widths[i] + BUTTON_GAP;
        }
        updateUploadTooltip();
    }

    private void updateUploadTooltip() {
        ScrapbookServices services = ScrapbookServices.get();
        int pending = services.queue().size();
        Component text = pending > 0
                ? Component.translatable("scrapbook.gallery.upload_old.tooltip_pending", pending)
                : Component.translatable("scrapbook.gallery.upload_old.tooltip");
        uploadOldButton.setTooltip(Tooltip.create(text));
        uploadOldButton.active = !scanning;
    }

    private FeedTab currentTab() {
        Tab t = tabManager.getCurrentTab();
        return t instanceof FeedTab f ? f : mineTab;
    }

    private GalleryFeed currentFeed() {
        return currentTab().feed;
    }

    private static void ensureLoaded(GalleryFeed feed) {
        if (!feed.loadedOnce() && !feed.isLoading() && feed.error() == null) {
            feed.loadMore();
        }
    }

    @Override
    public void tick() {
        super.tick();
        if (!configured) {
            return;
        }
        FeedTab tab = currentTab();
        int index = tab == mineTab ? 0 : 1;
        if (index != selectedTab) {
            selectedTab = index;
            layoutFooter();
            ensureLoaded(tab.feed);
        }
        if (++ticks % 20 == 0) {
            updateUploadTooltip();
        }
        session.tick();
    }

    private void refreshCurrent() {
        session.forgetFailed();
        currentFeed().refresh();
    }

    // ------------------------------------------------------------------ old screenshots

    private void uploadOld() {
        ScrapbookServices services = ScrapbookServices.get();
        scanning = true;
        updateUploadTooltip();
        services.async(() -> BulkUpload.findNew(services)).whenComplete((files, error) -> {
            scanning = false;
            if (minecraft.screen != this) {
                return;
            }
            updateUploadTooltip();
            if (error != null) {
                services.notifier().errorToast(Component.translatable("scrapbook.toast.scan_failed"), error);
                return;
            }
            if (files.isEmpty()) {
                services.notifier().actionToast(Component.translatable("scrapbook.toast.nothing_to_upload"),
                        Component.translatable("scrapbook.toast.nothing_to_upload.detail"));
                return;
            }
            confirmUpload(files);
        });
    }

    private void confirmUpload(List<Path> files) {
        ScrapbookServices services = ScrapbookServices.get();
        minecraft.setScreen(new GalleryConfirmScreen(yes -> {
            minecraft.setScreen(this);
            if (yes) {
                // Reading thousands of file dates and writing the queue must not block the game.
                services.network().execute(() -> BulkUpload.enqueue(services, files));
            }
        }, Component.translatable("scrapbook.confirm.upload_old.title"),
                Component.translatable("scrapbook.confirm.upload_old.message", files.size()),
                Component.translatable("scrapbook.confirm.upload_old.yes"), CommonComponents.GUI_CANCEL));
    }

    // ------------------------------------------------------------------ navigation

    void openViewer(GalleryFeed feed, int index) {
        minecraft.setScreen(new ViewerScreen(this, session, feed, index));
    }

    /** After a change in the viewer: the other tab must be reloaded. */
    void otherFeedChanged(GalleryFeed changed) {
        GalleryFeed other = changed == session.mine ? session.everyone : session.mine;
        if (other.loadedOnce() || other.error() != null) {
            other.refresh();
        }
    }

    @Override
    public boolean keyPressed(int keyCode, int scanCode, int modifiers) {
        if (!configured) {
            return super.keyPressed(keyCode, scanCode, modifiers);
        }
        if (tabBar.keyPressed(keyCode)) {
            return true;
        }
        GalleryGrid grid = currentTab().grid;
        if (getFocused() == grid && grid.handleKey(keyCode)) {
            return true;
        }
        return super.keyPressed(keyCode, scanCode, modifiers);
    }

    @Override
    public void render(GuiGraphics g, int mouseX, int mouseY, float partialTick) {
        super.render(g, mouseX, mouseY, partialTick);
        if (configured) {
            renderStatus(g);
        }
    }

    /** Message in the middle of the area when the list is empty, or at the bottom while loading. */
    private void renderStatus(GuiGraphics g) {
        GalleryFeed feed = currentFeed();
        ScreenRectangle area = contentArea();
        int cx = width / 2;
        int cy = area.top() + area.height() / 2 - 4;
        if (feed.error() != null) {
            int y = feed.items.isEmpty() ? cy : area.bottom() - 12;
            g.drawCenteredString(font, Component.translatable("scrapbook.gallery.error"), cx, y - 12, 0xFFFF6060);
            g.drawCenteredString(font, feed.error(), cx, y, 0xFFD0D0D0);
        } else if (feed.items.isEmpty()) {
            if (!feed.loadedOnce() || feed.isLoading()) {
                g.drawCenteredString(font, Component.translatable("scrapbook.gallery.loading"), cx, cy - 6, 0xFFFFFFFF);
                g.drawCenteredString(font, LoadingDotsText.get(Util.getMillis()), cx, cy + 6, 0xFF808080);
            } else {
                g.drawCenteredString(font, Component.translatable(feed.mine
                        ? "scrapbook.gallery.empty_mine" : "scrapbook.gallery.empty_everyone"), cx, cy, 0xFFA0A0A0);
            }
        } else if (feed.isLoading()) {
            g.drawCenteredString(font, LoadingDotsText.get(Util.getMillis()), cx, area.bottom() - 12, 0xFF808080);
        }
    }

    @Override
    protected void renderMenuBackground(GuiGraphics g) {
        if (!configured) {
            super.renderMenuBackground(g);
            return;
        }
        // Like the "Create World" screen: tab strip on top, menu background below.
        RenderSystem.enableBlend();
        g.blit(CreateWorldScreen.TAB_HEADER_BACKGROUND, 0, 0, 0.0F, 0.0F, width, layout.getHeaderHeight(), 16, 16);
        RenderSystem.disableBlend();
        renderMenuBackground(g, 0, layout.getHeaderHeight(), width, height);
    }

    @Override
    public void onClose() {
        minecraft.setScreen(lastScreen);
    }

    @Override
    public void removed() {
        session.scheduleCloseCheck();
    }
}
