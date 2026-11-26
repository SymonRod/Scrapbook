package tech.serod.scrapbook.client;

import com.mojang.blaze3d.platform.InputConstants;
import net.minecraft.client.KeyMapping;
import net.minecraft.client.Minecraft;
import net.minecraft.client.gui.screens.Screen;
import net.neoforged.bus.api.EventPriority;
import net.neoforged.bus.api.IEventBus;
import net.neoforged.fml.ModContainer;
import net.neoforged.fml.config.ModConfig;
import net.neoforged.fml.event.lifecycle.FMLClientSetupEvent;
import net.neoforged.fml.loading.FMLPaths;
import net.neoforged.neoforge.client.event.ClientPlayerNetworkEvent;
import net.neoforged.neoforge.client.event.ClientTickEvent;
import net.neoforged.neoforge.client.event.RegisterClientCommandsEvent;
import net.neoforged.neoforge.client.event.RegisterKeyMappingsEvent;
import net.neoforged.neoforge.client.event.ScreenshotEvent;
import net.neoforged.neoforge.client.gui.ConfigurationScreen;
import net.neoforged.neoforge.client.gui.IConfigScreenFactory;
import net.neoforged.neoforge.client.settings.KeyConflictContext;
import net.neoforged.neoforge.common.NeoForge;
import org.lwjgl.glfw.GLFW;
import tech.serod.scrapbook.client.ui.GalleryScreen;

/** Registers configuration, key, commands and events. Events only, no mixins. */
public final class ScrapbookClient {
    public static final KeyMapping OPEN_GALLERY = new KeyMapping("key.scrapbook.open",
            KeyConflictContext.IN_GAME, InputConstants.Type.KEYSYM, GLFW.GLFW_KEY_G, "key.categories.scrapbook");

    private static ModContainer container;

    private ScrapbookClient() {
    }

    public static void init(IEventBus modBus, ModContainer modContainer) {
        container = modContainer;
        modContainer.registerConfig(ModConfig.Type.CLIENT, ClientConfig.SPEC, ClientConfig.FILE_NAME);
        modContainer.registerExtensionPoint(IConfigScreenFactory.class, ConfigurationScreen::new);

        ScrapbookServices.init(FMLPaths.GAMEDIR.get(), FMLPaths.CONFIGDIR.get());

        modBus.addListener(RegisterKeyMappingsEvent.class, e -> e.register(OPEN_GALLERY));
        modBus.addListener(FMLClientSetupEvent.class, e -> ScrapbookServices.get().start());

        NeoForge.EVENT_BUS.addListener(EventPriority.LOWEST, false, ScreenshotEvent.class, ScreenshotHandler::onScreenshot);
        NeoForge.EVENT_BUS.addListener(RegisterClientCommandsEvent.class, ScrapbookCommands::register);
        NeoForge.EVENT_BUS.addListener(ClientTickEvent.Post.class, ScrapbookClient::onTick);
        // When joining a server, waiting uploads are retried right away.
        NeoForge.EVENT_BUS.addListener(ClientPlayerNetworkEvent.LoggingIn.class,
                e -> ScrapbookServices.get().queue().retryNow());
    }

    /** The mod's configuration screen (the same one as in the mod list). */
    public static Screen configScreen(Screen parent) {
        return new ConfigurationScreen(container, parent);
    }

    private static void onTick(ClientTickEvent.Post event) {
        Minecraft mc = Minecraft.getInstance();
        while (OPEN_GALLERY.consumeClick()) {
            if (mc.screen == null && mc.player != null) {
                GalleryScreen.open();
            }
        }
    }
}
