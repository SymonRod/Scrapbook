package tech.serod.scrapbook.client;

import com.mojang.brigadier.CommandDispatcher;
import com.mojang.brigadier.arguments.StringArgumentType;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.Optional;
import net.minecraft.commands.CommandSourceStack;
import net.minecraft.commands.Commands;
import net.minecraft.network.chat.Component;
import net.neoforged.neoforge.client.event.RegisterClientCommandsEvent;
import tech.serod.scrapbook.api.UploadQueue;
import tech.serod.scrapbook.client.ui.GalleryScreen;

/**
 * Client-only commands, used mostly by the clickable chat actions ({@code [Publish]},
 * {@code [Open gallery]}, {@code [Upload]}). NeoForge intercepts them before they reach
 * the server.
 */
final class ScrapbookCommands {
    static final String ROOT = "scrapbook";

    private ScrapbookCommands() {
    }

    static void register(RegisterClientCommandsEvent event) {
        CommandDispatcher<CommandSourceStack> d = event.getDispatcher();
        d.register(Commands.literal(ROOT)
                .then(Commands.literal("open").executes(ctx -> {
                    GalleryScreen.open();
                    return 1;
                }))
                .then(Commands.literal("publish")
                        .then(Commands.argument("id", StringArgumentType.word()).executes(ctx -> {
                            publish(StringArgumentType.getString(ctx, "id"));
                            return 1;
                        })))
                .then(Commands.literal("upload")
                        .then(Commands.argument("file", StringArgumentType.word()).executes(ctx -> {
                            upload(StringArgumentType.getString(ctx, "file"));
                            return 1;
                        }))));
    }

    private static void publish(String id) {
        ScrapbookServices services = ScrapbookServices.get();
        if (services == null || !id.matches("[a-z0-9]{1,64}")) {
            return;
        }
        services.async(() -> services.api().patch(id, true, null)).whenComplete((s, error) -> {
            if (error != null) {
                services.notifier().errorToast(Component.translatable("scrapbook.toast.publish_failed"), error);
            } else {
                services.notifier().actionToast(Component.translatable("scrapbook.toast.published"),
                        Component.translatable("scrapbook.toast.published.detail"));
            }
        });
    }

    private static void upload(String fileName) {
        ScrapbookServices services = ScrapbookServices.get();
        if (services == null || !fileName.matches("[A-Za-z0-9._-]{1,128}\\.png") || fileName.contains("..")) {
            return;
        }
        if (!ClientConfig.isConfigured()) {
            services.notifier().actionToast(Component.translatable("scrapbook.error.not_configured"),
                    Component.translatable("scrapbook.gallery.not_configured.hint", ClientConfig.FILE_NAME));
            return;
        }
        Path file = services.screenshotsDir().resolve(fileName).toAbsolutePath().normalize();
        if (!file.startsWith(services.screenshotsDir().toAbsolutePath().normalize()) || !Files.isRegularFile(file)) {
            services.notifier().chat(Component.translatable("scrapbook.chat.file_missing", fileName));
            return;
        }
        if (services.registry().isUploaded(file)) {
            services.notifier().actionToast(Component.translatable("scrapbook.toast.already_uploaded"),
                    Component.literal(fileName));
            return;
        }
        ScrapbookServices.PendingShot shot = Optional.ofNullable(services.recentShot(fileName))
                .filter(s -> s.file().equals(file)).orElse(null);
        UploadQueue.Entry entry = new UploadQueue.Entry(file,
                shot != null ? shot.takenAt() : BulkUpload.takenAt(file),
                ClientConfig.shareByDefault(), null, shot != null ? shot.world() : null, UploadQueue.Source.MANUAL);
        if (services.queue().enqueue(entry)) {
            services.notifier().actionToast(Component.translatable("scrapbook.toast.queued"),
                    Component.literal(fileName));
        }
    }
}
