package tech.serod.scrapbook;

import net.neoforged.api.distmarker.Dist;
import net.neoforged.bus.api.IEventBus;
import net.neoforged.fml.ModContainer;
import net.neoforged.fml.common.Mod;
import tech.serod.scrapbook.client.ScrapbookClient;

/**
 * Client entry point. On a dedicated server FML does not load this class; the server side
 * starts from {@link tech.serod.scrapbook.neoforge.ScrapbookServerMod} instead.
 */
@Mod(value = ScrapbookMod.MOD_ID, dist = Dist.CLIENT)
public final class ScrapbookMod {
    public static final String MOD_ID = "scrapbook";

    public ScrapbookMod(IEventBus modBus, ModContainer container) {
        ScrapbookClient.init(modBus, container);
    }
}
