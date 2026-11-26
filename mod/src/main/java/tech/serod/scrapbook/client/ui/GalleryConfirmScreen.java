package tech.serod.scrapbook.client.ui;

import it.unimi.dsi.fastutil.booleans.BooleanConsumer;
import net.minecraft.client.gui.screens.ConfirmScreen;
import net.minecraft.network.chat.Component;

/** Vanilla confirmation screen that keeps the gallery session open. */
final class GalleryConfirmScreen extends ConfirmScreen implements GalleryUi {
    GalleryConfirmScreen(BooleanConsumer callback, Component title, Component message, Component yes, Component no) {
        super(callback, title, message, yes, no);
    }
}
