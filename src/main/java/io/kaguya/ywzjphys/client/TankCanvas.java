package io.kaguya.ywzjphys.client;

import com.mojang.blaze3d.systems.RenderSystem;
import com.mojang.math.Axis;
import io.kaguya.ywzjphys.api.VehicleHudConfig;
import net.minecraft.client.Minecraft;
import net.minecraft.client.gui.Font;
import net.minecraft.client.gui.GuiGraphics;
import net.minecraft.resources.ResourceLocation;
import net.minecraft.util.Mth;

import java.util.HashMap;
import java.util.Map;

/**
 * 通用虚拟坐标 HUD 画布：屏蔽 GUI Scale 差异并按 {@link VehicleHudConfig} 动态解析任意命名空间贴图。
 */
final class TankCanvas {
    private static final Map<String, ResourceLocation> TEXTURES = new HashMap<>();
    final GuiGraphics g;
    final VehicleHudConfig hud;
    final Font font = Minecraft.getInstance().font;
    final float scale;
    final int w, h, cx, cy;

    TankCanvas(GuiGraphics g, VehicleHudConfig hud) {
        this.g = g;
        this.hud = hud;
        scale = Math.min(g.guiHeight() / 720f, g.guiWidth() / 940f);
        w = Math.round(g.guiWidth() / scale);
        h = Math.round(g.guiHeight() / scale);
        cx = w / 2;
        cy = h / 2;
    }

    void begin() {
        g.pose().pushPose();
        g.pose().translate(g.guiWidth() * .5f - cx * scale, g.guiHeight() * .5f - cy * scale, 0);
        g.pose().scale(scale, scale, 1);
    }

    void end() {
        g.pose().popPose();
        RenderSystem.setShaderColor(1, 1, 1, 1);
        RenderSystem.defaultBlendFunc();
        RenderSystem.disableBlend();
    }

    void rect(int x, int y, int width, int height, int color) {
        if (width > 0 && height > 0) g.fill(x, y, x + width, y + height, color);
    }

    void bar(int x, int y, int width, int height, float fraction, int color) {
        rect(x - 1, y - 1, width + 2, height + 2, 0x9a111513);
        rect(x, y, width, height, 0x70464b47);
        rect(x, y, Math.round(width * Mth.clamp(fraction, 0, 1)), height, color);
    }

    void text(String value, int x, int y, int color, float size, float anchor) {
        if (value == null || value.isEmpty()) return;
        g.pose().pushPose();
        g.pose().translate(x - font.width(value) * size * anchor, y, 0);
        g.pose().scale(size, size, 1);
        g.drawString(font, value, 0, 0, color, true);
        g.pose().popPose();
    }

    void center(String text, int x, int y, int color, float size) { text(text, x, y, color, size, .5f); }
    void right(String text, int x, int y, int color, float size) { text(text, x, y, color, size, 1); }
    void left(String text, int x, int y, int color, float size) { text(text, x, y, color, size, 0); }

    void image(String name, int x, int y, int width, int height, int color) {
        slice(name, x, y, width, height, 0, 0, 1, 1, 1, 1, color);
    }

    void slice(String name, int x, int y, int width, int height, float u, float v,
               int sourceWidth, int sourceHeight, int atlasWidth, int atlasHeight, int color) {
        String cacheKey = hud.textureNamespace() + "|" + hud.texturePathPrefix() + "|" + name;
        var texture = TEXTURES.computeIfAbsent(cacheKey, k -> hud.resolveTexture(name));
        RenderSystem.enableBlend();
        RenderSystem.defaultBlendFunc();
        RenderSystem.setShaderColor((color >> 16 & 255) / 255f, (color >> 8 & 255) / 255f,
                (color & 255) / 255f, (color >>> 24) / 255f);
        g.blit(texture, x, y, width, height, u, v, sourceWidth, sourceHeight, atlasWidth, atlasHeight);
        RenderSystem.setShaderColor(1, 1, 1, 1);
    }

    void rotate(int x, int y, float degrees) {
        g.pose().pushPose();
        g.pose().translate(x, y, 0);
        g.pose().mulPose(Axis.ZP.rotationDegrees(degrees));
    }

    void restore() { g.pose().popPose(); }
}
