package com.atm10.debug.runtime;

import com.atm10.debug.runtime.module.AutoBridgeModule;
import com.atm10.debug.runtime.module.BlockEntityHighlighter;
import com.atm10.debug.runtime.module.GammaOverrideModule;
import com.atm10.debug.runtime.ui.DebugConfigScreen;
import net.minecraft.ChatFormatting;
import net.minecraft.client.Minecraft;
import net.minecraft.network.chat.Component;
import net.neoforged.bus.api.EventPriority;
import net.neoforged.neoforge.client.event.ClientTickEvent;
import net.neoforged.neoforge.client.event.InputEvent;
import net.neoforged.neoforge.client.event.RenderLevelStageEvent;
import net.neoforged.neoforge.common.NeoForge;
import org.lwjgl.glfw.GLFW;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.function.Consumer;

/**
 * 客户端运行时总控器（由 IsolatedModuleClassLoader 加载）。
 * 负责在 Minecraft 客户端主线程上向 NeoForge.EVENT_BUS 注册/反注册所有事件监听器，并协调四大功能模块生命周期。
 */
public final class DebugRuntimeController implements AutoCloseable {

    private static final Logger LOGGER = LoggerFactory.getLogger("ATM10-DebugAgent");

    private final Runnable requestAgentUnloadCallback;
    private final BlockEntityHighlighter blockEntityHighlighter;
    private final GammaOverrideModule gammaOverrideModule;
    private final AutoBridgeModule autoBridgeModule;

    // 持久化保存完全相同的 Consumer 对象引用，确保 NeoForge.EVENT_BUS.unregister(listener) 精确命中并移除
    private final Consumer<InputEvent.Key> keyListener = this::onKeyInput;
    private final Consumer<RenderLevelStageEvent> renderStageListener = this::onRenderLevelStage;
    private final Consumer<ClientTickEvent.Post> clientTickListener = this::onClientTickPost;

    private final AtomicBoolean registered = new AtomicBoolean(false);
    private final AtomicBoolean closing = new AtomicBoolean(false);

    private volatile boolean highlighterEnabled = true;
    private volatile boolean gammaOverrideEnabled = false;
    private volatile boolean autoBridgeEnabled = false;

    public DebugRuntimeController(Runnable requestAgentUnloadCallback) {
        this.requestAgentUnloadCallback = requestAgentUnloadCallback;
        this.blockEntityHighlighter = new BlockEntityHighlighter();
        this.gammaOverrideModule = new GammaOverrideModule();
        this.autoBridgeModule = new AutoBridgeModule();

        Minecraft mc = Minecraft.getInstance();
        if (mc != null) {
            mc.execute(this::registerOnMainThread);
        } else {
            LOGGER.warn("[ATM10-DebugAgent] Minecraft.getInstance() 为空，跳过主线程初始化。");
        }
    }

    private void registerOnMainThread() {
        if (closing.get() || !registered.compareAndSet(false, true)) {
            return;
        }
        NeoForge.EVENT_BUS.addListener(EventPriority.NORMAL, false, InputEvent.Key.class, this.keyListener);
        NeoForge.EVENT_BUS.addListener(EventPriority.NORMAL, false, RenderLevelStageEvent.class, this.renderStageListener);
        NeoForge.EVENT_BUS.addListener(EventPriority.NORMAL, false, ClientTickEvent.Post.class, this.clientTickListener);

        notifyPlayerInGame(Component.literal("[ATM10 Debug] ")
            .withStyle(ChatFormatting.GOLD)
            .append(Component.literal("调试辅助已热挂载，按 Right Shift 打开配置面板。")
                .withStyle(ChatFormatting.GREEN)));
        LOGGER.info("[ATM10-DebugAgent] 已在客户端主线程完成 NeoForge.EVENT_BUS 监听器注册。");
    }

    private void unregisterAndRestoreOnMainThread() {
        if (registered.compareAndSet(true, false)) {
            NeoForge.EVENT_BUS.unregister(this.keyListener);
            NeoForge.EVENT_BUS.unregister(this.renderStageListener);
            NeoForge.EVENT_BUS.unregister(this.clientTickListener);
        }

        this.highlighterEnabled = false;
        this.autoBridgeEnabled = false;
        if (this.gammaOverrideEnabled || this.gammaOverrideModule.isOverridden()) {
            this.gammaOverrideEnabled = false;
            this.gammaOverrideModule.disableAndRestore();
        }
        this.blockEntityHighlighter.clearCaches();

        Minecraft mc = Minecraft.getInstance();
        if (mc != null && mc.screen instanceof DebugConfigScreen) {
            mc.setScreen(null);
        }

        notifyPlayerInGame(Component.literal("[ATM10 Debug] ")
            .withStyle(ChatFormatting.GOLD)
            .append(Component.literal("已恢复原始客户端设置并完成热卸载。")
                .withStyle(ChatFormatting.AQUA)));
        LOGGER.info("[ATM10-DebugAgent] 已在客户端主线程注销全部事件监听器并恢复客户端选项。");
    }

    private void onKeyInput(InputEvent.Key event) {
        if (closing.get()) {
            return;
        }
        if (event.getKey() == GLFW.GLFW_KEY_RIGHT_SHIFT && event.getAction() == GLFW.GLFW_PRESS) {
            Minecraft mc = Minecraft.getInstance();
            if (mc != null && mc.screen == null) {
                mc.setScreen(new DebugConfigScreen(this));
            }
        }
    }

    private void onRenderLevelStage(RenderLevelStageEvent event) {
        if (closing.get() || !this.highlighterEnabled) {
            return;
        }
        if (event.getStage() == RenderLevelStageEvent.Stage.AFTER_LEVEL) {
            this.blockEntityHighlighter.render(event);
        }
    }

    private void onClientTickPost(ClientTickEvent.Post event) {
        if (closing.get()) {
            return;
        }
        if (this.gammaOverrideEnabled) {
            this.gammaOverrideModule.ensureApplied();
        }
        if (this.autoBridgeEnabled) {
            this.autoBridgeModule.onClientTick();
        }
    }

    public boolean isHighlighterEnabled() {
        return this.highlighterEnabled;
    }

    public void setHighlighterEnabled(boolean enabled) {
        this.highlighterEnabled = enabled;
    }

    public boolean isGammaOverrideEnabled() {
        return this.gammaOverrideEnabled;
    }

    public void setGammaOverrideEnabled(boolean enabled) {
        this.gammaOverrideEnabled = enabled;
        Minecraft mc = Minecraft.getInstance();
        if (mc != null && mc.isSameThread()) {
            applyGammaState(enabled);
        } else if (mc != null) {
            mc.execute(() -> applyGammaState(enabled));
        }
    }

    private void applyGammaState(boolean enabled) {
        if (enabled) {
            this.gammaOverrideModule.enable();
        } else {
            this.gammaOverrideModule.disableAndRestore();
        }
    }

    public boolean isAutoBridgeEnabled() {
        return this.autoBridgeEnabled;
    }

    public void setAutoBridgeEnabled(boolean enabled) {
        this.autoBridgeEnabled = enabled;
    }

    /**
     * 由游戏内配置面板点击“恢复设置并热卸载”按钮触发（当前已在客户端主线程）。
     */
    public void triggerHotUnloadFromGui() {
        if (!closing.compareAndSet(false, true)) {
            return;
        }
        unregisterAndRestoreOnMainThread();
        if (this.requestAgentUnloadCallback != null) {
            this.requestAgentUnloadCallback.run();
        }
    }

    /**
     * 由外部 CLI 触发 `unload` / `off` 时调用，确保切回客户端主线程执行清理并等待完成。
     */
    @Override
    public void close() {
        closing.set(true);
        Minecraft mc = Minecraft.getInstance();
        if (mc == null) {
            return;
        }
        if (mc.isSameThread()) {
            unregisterAndRestoreOnMainThread();
            return;
        }

        CountDownLatch latch = new CountDownLatch(1);
        mc.execute(() -> {
            try {
                unregisterAndRestoreOnMainThread();
            } finally {
                latch.countDown();
            }
        });

        try {
            if (!latch.await(5, TimeUnit.SECONDS)) {
                LOGGER.warn("[ATM10-DebugAgent] 等待客户端主线程执行卸载超时 (5s)。");
            }
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
        }
    }

    private static void notifyPlayerInGame(Component message) {
        Minecraft mc = Minecraft.getInstance();
        if (mc != null && mc.player != null) {
            mc.player.displayClientMessage(message, true);
        }
    }
}
