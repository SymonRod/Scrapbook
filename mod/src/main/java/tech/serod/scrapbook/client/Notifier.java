package tech.serod.scrapbook.client;

import java.util.concurrent.atomic.AtomicInteger;
import net.minecraft.ChatFormatting;
import net.minecraft.client.Minecraft;
import net.minecraft.client.gui.components.toasts.SystemToast;
import net.minecraft.network.chat.ClickEvent;
import net.minecraft.network.chat.Component;
import net.minecraft.network.chat.ComponentUtils;
import net.minecraft.network.chat.HoverEvent;
import net.minecraft.network.chat.MutableComponent;
import tech.serod.scrapbook.api.ApiException;
import tech.serod.scrapbook.api.UploadQueue;
import tech.serod.scrapbook.api.model.UploadResult;
import tech.serod.scrapbook.client.ui.Texts;

/**
 * Turns queue outcomes into toasts and chat messages, always on the main thread.
 */
public final class Notifier implements UploadQueue.Listener {
    private static final SystemToast.SystemToastId UPLOAD_TOAST = new SystemToast.SystemToastId(5000L);
    private static final SystemToast.SystemToastId ERROR_TOAST = new SystemToast.SystemToastId(8000L);
    private static final SystemToast.SystemToastId BULK_TOAST = new SystemToast.SystemToastId(8000L);
    private static final SystemToast.SystemToastId ACTION_TOAST = new SystemToast.SystemToastId(5000L);

    private final ScrapbookServices services;
    private final AtomicInteger bulkOk = new AtomicInteger();
    private final AtomicInteger bulkFailed = new AtomicInteger();
    private final AtomicInteger bulkTotal = new AtomicInteger();

    Notifier(ScrapbookServices services) {
        this.services = services;
    }

    // ------------------------------------------------------------------ queue outcomes (queue thread)

    @Override
    public void onUploaded(UploadQueue.Entry entry, UploadResult result) {
        services.registry().markUploaded(entry.path(), result.screenshot().id());
        services.bulkFeeder().refill();
        if (entry.source == UploadQueue.Source.BULK) {
            bulkOk.incrementAndGet();
            onMain(this::bulkProgress);
            return;
        }
        String id = result.screenshot().id();
        boolean isPublic = result.screenshot().isPublic();
        onMain(() -> {
            toast(UPLOAD_TOAST, Component.translatable("scrapbook.toast.uploaded"),
                    Component.literal(entry.path().getFileName().toString()));
            MutableComponent msg = prefix().append(Component.translatable(isPublic
                    ? "scrapbook.chat.uploaded_public" : "scrapbook.chat.uploaded_private"));
            if (!isPublic) {
                msg.append(" ").append(action("scrapbook.chat.publish", "scrapbook.chat.publish.hover",
                        "/" + ScrapbookCommands.ROOT + " publish " + id, ChatFormatting.GREEN));
            }
            msg.append(" ").append(action("scrapbook.chat.open", "scrapbook.chat.open.hover",
                    "/" + ScrapbookCommands.ROOT + " open", ChatFormatting.AQUA));
            chat(msg);
        });
    }

    @Override
    public void onRetryScheduled(UploadQueue.Entry entry, ApiException error) {
        if (entry.source == UploadQueue.Source.BULK) {
            return;
        }
        // Only the first failure is reported: later attempts are silent.
        if (entry.attempts == 1) {
            onMain(() -> toast(ERROR_TOAST, Component.translatable("scrapbook.toast.upload_failed"),
                    Component.translatable("scrapbook.toast.will_retry", Texts.error(error))));
        }
    }

    @Override
    public void onDropped(UploadQueue.Entry entry, ApiException error) {
        services.bulkFeeder().refill();
        if (entry.source == UploadQueue.Source.BULK) {
            bulkFailed.incrementAndGet();
            onMain(this::bulkProgress);
            return;
        }
        onMain(() -> toast(ERROR_TOAST, Component.translatable("scrapbook.toast.upload_dropped"), Texts.error(error)));
    }

    /** Called (from any thread) when "Upload old screenshots" hands over {@code count} files. */
    public void bulkStarted(int count) {
        bulkTotal.addAndGet(count);
        onMain(this::bulkProgress);
    }

    /** Progress such as "37 of 120"; once the queue is empty, the final summary. */
    private void bulkProgress() {
        int ok = bulkOk.get();
        int failed = bulkFailed.get();
        int total = Math.max(bulkTotal.get(), ok + failed);
        if (services.queue().count(UploadQueue.Source.BULK) > 0 || services.bulkFeeder().remaining() > 0) {
            Minecraft mc = Minecraft.getInstance();
            SystemToast.addOrUpdate(mc.getToasts(), BULK_TOAST, Component.translatable("scrapbook.toast.bulk_progress"),
                    Component.translatable("scrapbook.toast.bulk_progress.detail", ok + failed, total));
            return;
        }
        bulkOk.set(0);
        bulkFailed.set(0);
        bulkTotal.set(0);
        if (ok + failed == 0) {
            return;
        }
        toast(BULK_TOAST, Component.translatable("scrapbook.toast.bulk_done"),
                Component.translatable("scrapbook.toast.bulk_done.detail", ok, failed));
    }

    // ------------------------------------------------------------------ messages (main thread)

    /** Offers in chat the manual upload of a screenshot just taken. */
    void offerManualUpload(String fileName) {
        MutableComponent msg = prefix().append(Component.translatable("scrapbook.chat.manual_offer")).append(" ")
                .append(action("scrapbook.chat.upload", "scrapbook.chat.upload.hover",
                        "/" + ScrapbookCommands.ROOT + " upload " + fileName, ChatFormatting.GREEN));
        chat(msg);
    }

    /** Toast for the outcome of a player action (publish, delete, ...). */
    public void actionToast(Component title, Component detail) {
        toast(ACTION_TOAST, title, detail);
    }

    public void errorToast(Component title, Throwable error) {
        toast(ERROR_TOAST, title, Texts.error(error));
    }

    /** Fallback for the waypoint button: the position as text, with a button that copies it. */
    public void showPosition(Component label, double x, double y, double z) {
        String coords = String.format(java.util.Locale.ROOT, "%d %d %d", (long) Math.floor(x), (long) Math.floor(y),
                (long) Math.floor(z));
        chat(prefix().append(label).append(": " + coords + " ").append(
                ComponentUtils.wrapInSquareBrackets(Component.translatable("scrapbook.chat.copy")).withStyle(style -> style
                        .withColor(ChatFormatting.AQUA)
                        .withClickEvent(new ClickEvent(ClickEvent.Action.COPY_TO_CLIPBOARD, coords))
                        .withHoverEvent(new HoverEvent(HoverEvent.Action.SHOW_TEXT,
                                Component.translatable("scrapbook.chat.copy.hover"))))));
    }

    void chat(Component message) {
        Minecraft mc = Minecraft.getInstance();
        if (mc.player != null) {
            mc.gui.getChat().addMessage(message);
        }
    }

    private static void toast(SystemToast.SystemToastId id, Component title, Component detail) {
        Minecraft mc = Minecraft.getInstance();
        SystemToast.forceHide(mc.getToasts(), id);
        mc.getToasts().addToast(SystemToast.multiline(mc, id, title, detail));
    }

    private static MutableComponent prefix() {
        return Component.empty()
                .append(Component.translatable("scrapbook.chat.prefix").withStyle(ChatFormatting.GOLD))
                .append(" ");
    }

    private static Component action(String labelKey, String hoverKey, String command, ChatFormatting color) {
        return ComponentUtils.wrapInSquareBrackets(Component.translatable(labelKey)).withStyle(style -> style
                .withColor(color)
                .withClickEvent(new ClickEvent(ClickEvent.Action.RUN_COMMAND, command))
                .withHoverEvent(new HoverEvent(HoverEvent.Action.SHOW_TEXT, Component.translatable(hoverKey))));
    }

    private static void onMain(Runnable r) {
        Minecraft.getInstance().execute(r);
    }
}
