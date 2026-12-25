package com.atm10.debug.runtime;

import com.atm10.debug.runtime.module.AutoBridgeModule;
import com.atm10.debug.runtime.module.BlockEntityHighlighter;
import com.atm10.debug.runtime.module.FreeCamModule;
import com.atm10.debug.runtime.module.GammaOverrideModule;
import com.atm10.debug.runtime.ui.DebugConfigScreen;
import net.minecraft.ChatFormatting;
import net.minecraft.client.Minecraft;
import net.minecraft.network.chat.Component;
import net.neoforged.bus.api.EventPriority;
import net.neoforged.neoforge.client.event.ClientTickEvent;
import net.neoforged.neoforge.client.event.InputEvent;
import net.neoforged.neoforge.client.event.MovementInputUpdateEvent;
import net.neoforged.neoforge.client.event.RenderFrameEvent;
import net.neoforged.neoforge.client.event.RenderHandEvent;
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
 * 负责在 Minecraft 客户端主线程上向 NeoForge.EVENT_BUS 注册/反注册所有事件监听器，并协调五大功能模块生命周期。
 */
public final class DebugRuntimeController implements AutoCloseable {

    private static final Logger LOGGER = LoggerFactory.getLogger("ATM10-DebugAgent");

    private final Runnable requestAgentUnloadCallback;
    private final BlockEntityHighlighter blockEntityHighlighter;
    private final GammaOverrideModule gammaOverrideModule;
    private final AutoBridgeModule autoBridgeModule;
    private final FreeCamModule freeCamModule;

    // 持久化保存完全相同的 Consumer 对象引用，确保 NeoForge.EVENT_BUS.unregister(listener) 精确命中并完整卸载
    private final Consumer<InputEvent.Key> keyListener = this::onKeyInput;
    private final Consumer<RenderLevelStageEvent> renderStageListener = this::onRenderLevelStage;
    private final Consumer<ClientTickEvent.Pre> clientTickPreListener = this::onClientTickPre;
    private final Consumer<ClientTickEvent.Post> clientTickPostListener = this::onClientTickPost;
    private final Consumer<RenderFrameEvent.Pre> renderFramePreListener = this::onRenderFramePre;
    private final Consumer<RenderFrameEvent.Post> renderFramePostListener = this::onRenderFramePost;
    private final Consumer<MovementInputUpdateEvent> movementInputListener = this::onMovementInputUpdate;
    private final Consumer<RenderHandEvent> renderHandListener = this::onRenderHand;
    private final Consumer<InputEvent.InteractionKeyMappingTriggered> interactionKeyListener = this::onInteractionKeyTriggered;
    private final Consumer<InputEvent.MouseScrollingEvent> mouseScrollListener = this::onMouseScroll;

    private final AtomicBoolean registered = new AtomicBoolean(false);
    private final AtomicBoolean closing = new AtomicBoolean(false);

    private volatile boolean highlighterEnabled = true;
    private volatile boolean gammaOverrideEnabled = false;
    private volatile boolean autoBridgeEnabled = false;
    private volatile boolean freeCamEnabled = false;

    public DebugRuntimeController(Runnable requestAgentUnloadCallback) {
        this.requestAgentUnloadCallback = requestAgentUnloadCallback;
        this.blockEntityHighlighter = new BlockEntityHighlighter();
        this.gammaOverrideModule = new GammaOverrideModule();
        this.autoBridgeModule = new AutoBridgeModule();
        this.freeCamModule = new FreeCamModule();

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
        NeoForge.EVENT_BUS.addListener(EventPriority.HIGHEST, false, ClientTickEvent.Pre.class, this.clientTickPreListener);
        NeoForge.EVENT_BUS.addListener(EventPriority.NORMAL, false, ClientTickEvent.Post.class, this.clientTickPostListener);
        NeoForge.EVENT_BUS.addListener(EventPriority.HIGHEST, false, RenderFrameEvent.Pre.class, this.renderFramePreListener);
        NeoForge.EVENT_BUS.addListener(EventPriority.LOWEST, false, RenderFrameEvent.Post.class, this.renderFramePostListener);
        NeoForge.EVENT_BUS.addListener(EventPriority.HIGHEST, false, MovementInputUpdateEvent.class, this.movementInputListener);
        NeoForge.EVENT_BUS.addListener(EventPriority.HIGHEST, false, RenderHandEvent.class, this.renderHandListener);
        NeoForge.EVENT_BUS.addListener(EventPriority.HIGHEST, false, InputEvent.InteractionKeyMappingTriggered.class, this.interactionKeyListener);
        NeoForge.EVENT_BUS.addListener(EventPriority.HIGHEST, false, InputEvent.MouseScrollingEvent.class, this.mouseScrollListener);

        notifyPlayerInGame(Component.literal("[ATM10 Debug] ")
            .withStyle(ChatFormatting.GOLD)
            .append(Component.literal("调试辅助已热挂载：Right Shift 打开面板，F6 快捷切换自由视角。")
                .withStyle(ChatFormatting.GREEN)));
        LOGGER.info("[ATM10-DebugAgent] 已在客户端主线程完成全部 NeoForge.EVENT_BUS 监听器注册。");
    }

    private void unregisterAndRestoreOnMainThread() {
        if (registered.compareAndSet(true, false)) {
            NeoForge.EVENT_BUS.unregister(this.keyListener);
            NeoForge.EVENT_BUS.unregister(this.renderStageListener);
            NeoForge.EVENT_BUS.unregister(this.clientTickPreListener);
            NeoForge.EVENT_BUS.unregister(this.clientTickPostListener);
            NeoForge.EVENT_BUS.unregister(this.renderFramePreListener);
            NeoForge.EVENT_BUS.unregister(this.renderFramePostListener);
            NeoForge.EVENT_BUS.unregister(this.movementInputListener);
            NeoForge.EVENT_BUS.unregister(this.renderHandListener);
            NeoForge.EVENT_BUS.unregister(this.interactionKeyListener);
            NeoForge.EVENT_BUS.unregister(this.mouseScrollListener);
        }

        this.highlighterEnabled = false;
        this.autoBridgeEnabled = false;
        if (this.freeCamEnabled || this.freeCamModule.isActive()) {
            this.freeCamEnabled = false;
            this.freeCamModule.disableAndRestore();
        }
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
        LOGGER.info("[ATM10-DebugAgent] 已在客户端主线程注销全部事件监听器并恢复相机与客户端选项。");
    }

    private void onKeyInput(InputEvent.Key event) {
        if (closing.get() || event.getAction() != GLFW.GLFW_PRESS) {
            return;
        }
        Minecraft mc = Minecraft.getInstance();
        if (mc == null || mc.screen != null) {
            return;
        }

        if (event.getKey() == GLFW.GLFW_KEY_RIGHT_SHIFT) {
            mc.setScreen(new DebugConfigScreen(this));
        } else if (event.getKey() == GLFW.GLFW_KEY_F6) {
            boolean next = !isFreeCamEnabled();
            setFreeCamEnabled(next);
            notifyPlayerInGame(Component.literal("[FreeCam] ")
                .withStyle(ChatFormatting.GOLD)
                .append(Component.literal(next ? "自由视角已开启（滚轮调节速度，F6 退出）" : "自由视角已关闭，视角已切回本体")
                    .withStyle(next ? ChatFormatting.GREEN : ChatFormatting.GRAY)));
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

    private void onClientTickPre(ClientTickEvent.Pre event) {
        if (closing.get()) {
            return;
        }
        if (this.freeCamModule.isActive()) {
            this.freeCamModule.onClientTickPre();
            this.freeCamEnabled = this.freeCamModule.isActive();
        }
    }

    private void onClientTickPost(ClientTickEvent.Post event) {
        if (closing.get()) {
            return;
        }
        if (this.gammaOverrideEnabled) {
            this.gammaOverrideModule.ensureApplied();
        }
        if (this.freeCamModule.isActive()) {
            this.freeCamModule.onClientTickPost();
            this.freeCamEnabled = this.freeCamModule.isActive();
        }
        // 自由视角开启期间暂停脚下自动搭桥，防止本体在无视野监控时消耗方块
        if (this.autoBridgeEnabled && !this.freeCamModule.isActive()) {
            this.autoBridgeModule.onClientTick();
        }
    }

    private void onRenderFramePre(RenderFrameEvent.Pre event) {
        if (!closing.get() && this.freeCamModule.isActive()) {
            this.freeCamModule.onRenderFramePre(event);
        }
    }

    private void onRenderFramePost(RenderFrameEvent.Post event) {
        if (!closing.get() && this.freeCamModule.isActive()) {
            this.freeCamModule.onRenderFramePost(event);
        }
    }

    private void onMovementInputUpdate(MovementInputUpdateEvent event) {
        if (!closing.get() && this.freeCamModule.isActive()) {
            this.freeCamModule.onMovementInputUpdate(event);
        }
    }

    private void onRenderHand(RenderHandEvent event) {
        if (!closing.get() && this.freeCamModule.isActive()) {
            this.freeCamModule.onRenderHand(event);
        }
    }

    private void onInteractionKeyTriggered(InputEvent.InteractionKeyMappingTriggered event) {
        if (!closing.get() && this.freeCamModule.isActive()) {
            this.freeCamModule.onInteractionKeyTriggered(event);
        }
    }

    private void onMouseScroll(InputEvent.MouseScrollingEvent event) {
        if (!closing.get() && this.freeCamModule.isActive()) {
            this.freeCamModule.onMouseScroll(event);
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

    public boolean isFreeCamEnabled() {
        return this.freeCamModule.isActive();
    }

    public void setFreeCamEnabled(boolean enabled) {
        this.freeCamEnabled = enabled;
        Minecraft mc = Minecraft.getInstance();
        if (mc != null && mc.isSameThread()) {
            this.freeCamModule.setEnabled(enabled);
            this.freeCamEnabled = this.freeCamModule.isActive();
        } else if (mc != null) {
            mc.execute(() -> {
                this.freeCamModule.setEnabled(enabled);
                this.freeCamEnabled = this.freeCamModule.isActive();
            });
        }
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
