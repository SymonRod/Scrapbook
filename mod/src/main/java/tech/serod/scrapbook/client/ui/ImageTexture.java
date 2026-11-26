package tech.serod.scrapbook.client.ui;

import com.mojang.blaze3d.platform.NativeImage;
import com.mojang.blaze3d.platform.TextureUtil;
import com.mojang.blaze3d.systems.RenderSystem;
import net.minecraft.client.renderer.texture.AbstractTexture;
import net.minecraft.server.packs.resources.ResourceManager;

/**
 * Texture uploaded once from an image and then kept in video memory only: the RAM copy is
 * freed right after the upload. Must be created on the render thread.
 */
final class ImageTexture extends AbstractTexture {
    private final int width;
    private final int height;

    ImageTexture(NativeImage image) {
        RenderSystem.assertOnRenderThreadOrInit();
        this.width = image.getWidth();
        this.height = image.getHeight();
        TextureUtil.prepareImage(this.getId(), width, height);
        // blur=true (linear filter, images are scaled), clamp, no mipmaps, closes the image.
        image.upload(0, 0, 0, 0, 0, width, height, true, true, false, true);
    }

    int width() {
        return width;
    }

    int height() {
        return height;
    }

    @Override
    public void load(ResourceManager resourceManager) {
        // Nothing to load: the pixels were uploaded in the constructor.
    }

    @Override
    public void close() {
        releaseId();
    }
}
