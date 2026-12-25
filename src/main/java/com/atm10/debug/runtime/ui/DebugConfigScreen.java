package com.atm10.debug.runtime.ui;

import com.atm10.debug.runtime.DebugRuntimeController;
import net.minecraft.ChatFormatting;
import net.minecraft.client.gui.GuiGraphics;
import net.minecraft.client.gui.components.Button;
import net.minecraft.client.gui.screens.Screen;
import net.minecraft.network.chat.Component;
import org.lwjgl.glfw.GLFW;

/**
 * 纯原生 GuiGraphics + Button 实现的轻量调试配置面板（默认按 Right Shift 打开）。
 */
public final class DebugConfigScreen extends Screen {

    private static final int PANEL_WIDTH = 276;
    private static final int PANEL_HEIGHT = 212;
    private static final int BUTTON_WIDTH = 236;
    private static final int BUTTON_HEIGHT = 20;

    private final DebugRuntimeController controller;

    private Button highlighterButton;
    private Button gammaButton;
    private Button autoBridgeButton;
    private Button freeCamButton;

    public DebugConfigScreen(DebugRuntimeController controller) {
        super(Component.literal("ATM10 开发调试与建造辅助面板"));
        this.controller = controller;
    }

    @Override
    protected void init() {
        super.init();

        int centerX = this.width / 2;
        int panelTop = (this.height - PANEL_HEIGHT) / 2;
        int btnX = centerX - (BUTTON_WIDTH / 2);
        int startY = panelTop + 42;
        int gap = 26;

        this.highlighterButton = Button.builder(buildHighlighterLabel(), btn -> {
            boolean next = !this.controller.isHighlighterEnabled();
            this.controller.setHighlighterEnabled(next);
            btn.setMessage(buildHighlighterLabel());
        }).bounds(btnX, startY, BUTTON_WIDTH, BUTTON_HEIGHT).build();

        this.gammaButton = Button.builder(buildGammaLabel(), btn -> {
            boolean next = !this.controller.isGammaOverrideEnabled();
            this.controller.setGammaOverrideEnabled(next);
            btn.setMessage(buildGammaLabel());
        }).bounds(btnX, startY + gap, BUTTON_WIDTH, BUTTON_HEIGHT).build();

        this.autoBridgeButton = Button.builder(buildAutoBridgeLabel(), btn -> {
            boolean next = !this.controller.isAutoBridgeEnabled();
            this.controller.setAutoBridgeEnabled(next);
            btn.setMessage(buildAutoBridgeLabel());
        }).bounds(btnX, startY + gap * 2, BUTTON_WIDTH, BUTTON_HEIGHT).build();

        this.freeCamButton = Button.builder(buildFreeCamLabel(), btn -> {
            boolean next = !this.controller.isFreeCamEnabled();
            this.controller.setFreeCamEnabled(next);
            btn.setMessage(buildFreeCamLabel());
        }).bounds(btnX, startY + gap * 3, BUTTON_WIDTH, BUTTON_HEIGHT).build();

        int bottomY = startY + gap * 4 + 8;
        int halfWidth = (BUTTON_WIDTH - 8) / 2;

        Button closeBtn = Button.builder(
            Component.literal("返回游戏"),
            btn -> this.onClose()
        ).bounds(btnX, bottomY, halfWidth, BUTTON_HEIGHT).build();

        Button unloadBtn = Button.builder(
            Component.literal("恢复设置并热卸载").withStyle(ChatFormatting.RED),
            btn -> {
                if (this.minecraft != null) {
                    this.minecraft.setScreen(null);
                }
                this.controller.triggerHotUnloadFromGui();
            }
        ).bounds(btnX + halfWidth + 8, bottomY, halfWidth, BUTTON_HEIGHT).build();

        this.addRenderableWidget(this.highlighterButton);
        this.addRenderableWidget(this.gammaButton);
        this.addRenderableWidget(this.autoBridgeButton);
        this.addRenderableWidget(this.freeCamButton);
        this.addRenderableWidget(closeBtn);
        this.addRenderableWidget(unloadBtn);
    }

    /**
     * 覆盖 renderBackground 使用轻量半透明卡片绘制背景，
     * 避免 Minecraft 1.21.1 重复触发模糊着色器抛出 "Can only blur once per frame" 或与 Iris 光影冲突。
     */
    @Override
    public void renderBackground(GuiGraphics guiGraphics, int mouseX, int mouseY, float partialTick) {
        guiGraphics.fillGradient(0, 0, this.width, this.height, 0x780A0E14, 0x980A0E14);

        int left = (this.width - PANEL_WIDTH) / 2;
        int top = (this.height - PANEL_HEIGHT) / 2;
        int right = left + PANEL_WIDTH;
        int bottom = top + PANEL_HEIGHT;

        // 面板主体与边框
        guiGraphics.fill(left, top, right, bottom, 0xE6161B24);
        guiGraphics.fill(left, top, right, top + 2, 0xFFD4AF37);
        guiGraphics.renderOutline(left, top, PANEL_WIDTH, PANEL_HEIGHT, 0xFF3A4556);
    }

    @Override
    public void render(GuiGraphics guiGraphics, int mouseX, int mouseY, float partialTick) {
        super.render(guiGraphics, mouseX, mouseY, partialTick);

        int centerX = this.width / 2;
        int panelTop = (this.height - PANEL_HEIGHT) / 2;

        guiGraphics.drawCenteredString(this.font, this.title, centerX, panelTop + 12, 0xFFF5D76E);
        guiGraphics.drawCenteredString(
            this.font,
            Component.literal("考古: 洋红 | Lootr: 亮金/青灰 | FreeCam: F6 + 滚轮调速").withStyle(ChatFormatting.GRAY),
            centerX,
            panelTop + 26,
            0xFFAAB4C4
        );
    }

    @Override
    public boolean keyPressed(int keyCode, int scanCode, int modifiers) {
        if (keyCode == GLFW.GLFW_KEY_RIGHT_SHIFT) {
            this.onClose();
            return true;
        }
        return super.keyPressed(keyCode, scanCode, modifiers);
    }

    @Override
    public boolean isPauseScreen() {
        return false;
    }

    private Component buildHighlighterLabel() {
        return formatToggle("BlockEntity 线框高亮 (6区块)", this.controller.isHighlighterEnabled());
    }

    private Component buildGammaLabel() {
        return formatToggle("渲染亮度临时覆盖 (Gamma 16.0)", this.controller.isGammaOverrideEnabled());
    }

    private Component buildAutoBridgeLabel() {
        return formatToggle("自动桥接建造辅助 (Auto-Bridge)", this.controller.isAutoBridgeEnabled());
    }

    private Component buildFreeCamLabel() {
        return formatToggle("自由视角 (FreeCam / F6 快捷键)", this.controller.isFreeCamEnabled());
    }

    private static Component formatToggle(String title, boolean enabled) {
        Component badge = enabled
            ? Component.literal("[已开启]").withStyle(ChatFormatting.GREEN)
            : Component.literal("[已关闭]").withStyle(ChatFormatting.DARK_GRAY);
        return Component.literal(title + " ").append(badge);
    }
}
