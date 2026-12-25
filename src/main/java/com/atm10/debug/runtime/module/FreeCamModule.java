package com.atm10.debug.runtime.module;

import net.minecraft.ChatFormatting;
import net.minecraft.client.CameraType;
import net.minecraft.client.Minecraft;
import net.minecraft.client.Options;
import net.minecraft.client.multiplayer.ClientLevel;
import net.minecraft.client.player.Input;
import net.minecraft.client.player.LocalPlayer;
import net.minecraft.network.chat.Component;
import net.minecraft.util.Mth;
import net.neoforged.neoforge.client.event.InputEvent;
import net.neoforged.neoforge.client.event.MovementInputUpdateEvent;
import net.neoforged.neoforge.client.event.RenderHandEvent;
import net.neoforged.neoforge.client.event.RenderFrameEvent;

import java.util.Locale;

/**
 * 零字节码注入的 FreeCam（自由视角 / 灵魂出窍）控制模块。
 *
 * <p>设计参考与来源标注（Source Attribution）：
 * 核心相机实体切换（{@code Minecraft#setCameraEntity}）、关闭区块遮挡剔除（{@code Minecraft#smartCull}）
 * 与玩家输入隔离思路参考自 Masa 的 <b>Tweakeroo</b>
 * (<a href="https://github.com/maruohon/tweakeroo">https://github.com/maruohon/tweakeroo</a>, LGPL-3.0)
 * 及 <b>Tweakeroo-Forge</b> 1.21.1 分支
 * (<a href="https://github.com/ThinkingStudios/Tweakeroo-Forge">https://github.com/ThinkingStudios/Tweakeroo-Forge</a>, LGPL-3.0)。
 *
 * <p>无 Mixin 纯事件总线实现机制：
 * <ol>
 *   <li><b>高刷鼠标视角零抖动重定向</b>：在每帧渲染结束后（{@link RenderFrameEvent.Post}）将真身视角临时置零基线，
 *       由原生 {@code MouseHandler#handleAccumulatedMovement} 计算灵敏度与平滑曲线后，
 *       在 {@code ClientTickEvent.Pre} 与 {@link RenderFrameEvent.Pre} 立即提取鼠标增量赋给 {@link FreeCameraEntity}，
 *       并在 {@code LocalPlayer#tick} 发包和世界渲染前将真身朝向严格锁回进入前的角度。</li>
 *   <li><b>真身键盘输入冻结</b>：通过 {@link MovementInputUpdateEvent} 清空真身移动/潜行/跳跃输入，防止本体走动或下坐骑。</li>
 *   <li><b>手部与误触交互拦截</b>：通过 {@link RenderHandEvent} 隐藏悬空第一人称手臂，
 *       通过 {@link InputEvent.InteractionKeyMappingTriggered} 阻止灵魂出窍期间误挖/误触方块，
 *       并通过 {@link InputEvent.MouseScrollingEvent} 支持滚轮无级调节飞行速度（0.10x ~ 5.00x）。</li>
 * </ol>
 */
public final class FreeCamModule {

    private static final double MIN_SPEED_MULTIPLIER = 0.10D;
    private static final double MAX_SPEED_MULTIPLIER = 5.00D;
    private static final double SCROLL_SPEED_STEP = 0.15D;

    private FreeCameraEntity cameraEntity;
    private boolean active = false;
    private double speedMultiplier = 1.00D;

    private boolean savedSmartCull = true;
    private CameraType savedCameraType = CameraType.FIRST_PERSON;

    private float lockedPlayerYaw;
    private float lockedPlayerPitch;
    private float lockedPlayerHeadYaw;
    private float lockedPlayerBodyYaw;
    private boolean zeroBaselineArmed = false;

    public boolean isActive() {
        return this.active;
    }

    public double getSpeedMultiplier() {
        return this.speedMultiplier;
    }

    public void setEnabled(boolean enabled) {
        if (enabled) {
            enable();
        } else {
            disableAndRestore();
        }
    }

    public void enable() {
        if (this.active) {
            return;
        }
        Minecraft mc = Minecraft.getInstance();
        if (mc == null || mc.level == null || mc.player == null || mc.player.connection == null) {
            return;
        }

        LocalPlayer player = mc.player;
        ClientLevel level = mc.level;

        this.savedSmartCull = mc.smartCull;
        this.savedCameraType = mc.options.getCameraType();

        this.lockedPlayerYaw = player.getYRot();
        this.lockedPlayerPitch = player.getXRot();
        this.lockedPlayerHeadYaw = player.getYHeadRot();
        this.lockedPlayerBodyYaw = player.yBodyRot;
        this.zeroBaselineArmed = false;

        this.cameraEntity = new FreeCameraEntity(
            mc,
            level,
            player.connection,
            player.getStats(),
            player.getRecipeBook()
        );
        this.cameraEntity.copyTransformFrom(player);

        mc.options.setCameraType(CameraType.FIRST_PERSON);
        mc.smartCull = false;
        mc.setCameraEntity(this.cameraEntity);
        this.active = true;

        if (mc.screen == null && mc.mouseHandler.isMouseGrabbed()) {
            armMouseZeroBaseline(player);
        }
    }

    public void disableAndRestore() {
        Minecraft mc = Minecraft.getInstance();
        if (mc != null && mc.player != null && (this.active || this.zeroBaselineArmed)) {
            restoreLockedPlayerRotation(mc.player);
        }
        this.zeroBaselineArmed = false;

        if (!this.active && this.cameraEntity == null) {
            return;
        }

        if (mc != null) {
            mc.smartCull = this.savedSmartCull;
            if (mc.options != null && this.savedCameraType != null) {
                mc.options.setCameraType(this.savedCameraType);
            }
            if (mc.player != null && mc.getCameraEntity() == this.cameraEntity) {
                mc.setCameraEntity(mc.player);
            }
        }

        this.cameraEntity = null;
        this.active = false;
    }

    /**
     * 在 ClientTickEvent.Pre 中调用：确保 LocalPlayer#tick -> sendPosition 发包前真身朝向已还原，并校验维度切换。
     */
    public void onClientTickPre() {
        if (!this.active) {
            return;
        }
        Minecraft mc = Minecraft.getInstance();
        if (mc == null || mc.level == null || mc.player == null || this.cameraEntity == null) {
            disableAndRestore();
            return;
        }
        if (this.cameraEntity.level() != mc.level) {
            // 跨维度或重载存档时自动安全退出自由视角
            disableAndRestore();
            return;
        }

        harvestMouseDeltaAndRestorePlayer(mc.player);

        // 防止其他逻辑意外重置 cameraEntity 或 smartCull
        if (mc.getCameraEntity() != this.cameraEntity) {
            mc.setCameraEntity(this.cameraEntity);
        }
        mc.smartCull = false;
    }

    /**
     * 在 ClientTickEvent.Post 中调用：驱动虚拟相机执行平滑三维位移。
     */
    public void onClientTickPost() {
        if (!this.active || this.cameraEntity == null) {
            return;
        }
        Minecraft mc = Minecraft.getInstance();
        if (mc == null || mc.level == null || mc.player == null) {
            disableAndRestore();
            return;
        }

        boolean allowControl = (mc.screen == null);
        Options opts = mc.options;
        this.cameraEntity.movementTick(
            allowControl && opts.keyUp.isDown(),
            allowControl && opts.keyDown.isDown(),
            allowControl && opts.keyLeft.isDown(),
            allowControl && opts.keyRight.isDown(),
            allowControl && opts.keyJump.isDown(),
            allowControl && opts.keyShift.isDown(),
            allowControl && opts.keySprint.isDown(),
            this.speedMultiplier
        );
    }

    /**
     * 在 RenderFrameEvent.Pre 中调用：在不发生客户端 Tick 的高帧率渲染帧上同样捕获鼠标转动并锁死真身朝向。
     */
    public void onRenderFramePre(RenderFrameEvent.Pre event) {
        if (!this.active) {
            return;
        }
        Minecraft mc = Minecraft.getInstance();
        if (mc == null || mc.player == null || this.cameraEntity == null) {
            return;
        }
        harvestMouseDeltaAndRestorePlayer(mc.player);
    }

    /**
     * 在 RenderFrameEvent.Post 中调用：世界渲染完毕后，若当前处于无 GUI 鼠标捕获态，预置零点基线以接收下一帧鼠标移动。
     */
    public void onRenderFramePost(RenderFrameEvent.Post event) {
        if (!this.active) {
            return;
        }
        Minecraft mc = Minecraft.getInstance();
        if (mc == null || mc.player == null || this.cameraEntity == null) {
            return;
        }
        if (mc.screen == null && mc.mouseHandler.isMouseGrabbed()) {
            armMouseZeroBaseline(mc.player);
        } else if (this.zeroBaselineArmed) {
            restoreLockedPlayerRotation(mc.player);
            this.zeroBaselineArmed = false;
        }
    }

    /**
     * 冻结真身的键盘移动、跳跃与潜行输入，避免自由视角飞行时真身在原地乱走或脱离载具。
     */
    public void onMovementInputUpdate(MovementInputUpdateEvent event) {
        if (!this.active) {
            return;
        }
        Minecraft mc = Minecraft.getInstance();
        if (mc == null || mc.player == null || event.getEntity() != mc.player) {
            return;
        }
        Input input = event.getInput();
        input.forwardImpulse = 0.0F;
        input.leftImpulse = 0.0F;
        input.up = false;
        input.down = false;
        input.left = false;
        input.right = false;
        input.jumping = false;
        input.shiftKeyDown = false;
        mc.player.setSprinting(false);
    }

    /**
     * 自由视角下隐藏悬空的第一人称手臂（参考 Tweakeroo MixinHeldItemRenderer 行为）。
     */
    public void onRenderHand(RenderHandEvent event) {
        if (this.active) {
            event.setCanceled(true);
        }
    }

    /**
     * 拦截自由视角下的左键破坏与右键交互，防止从虚拟相机视角误操作真身周围方块或实体。
     */
    public void onInteractionKeyTriggered(InputEvent.InteractionKeyMappingTriggered event) {
        if (!this.active) {
            return;
        }
        if (event.isAttack() || event.isUseItem()) {
            event.setSwingHand(false);
            event.setCanceled(true);
        }
    }

    /**
     * 自由视角下使用鼠标滚轮调节飞行速度倍率，并阻止滚轮切换真身快捷栏槽位。
     */
    public void onMouseScroll(InputEvent.MouseScrollingEvent event) {
        if (!this.active) {
            return;
        }
        Minecraft mc = Minecraft.getInstance();
        if (mc == null || mc.screen != null) {
            return;
        }
        double deltaY = event.getScrollDeltaY();
        if (Math.abs(deltaY) < 1.0E-4D) {
            return;
        }

        double next = this.speedMultiplier + Math.signum(deltaY) * SCROLL_SPEED_STEP;
        this.speedMultiplier = Mth.clamp(next, MIN_SPEED_MULTIPLIER, MAX_SPEED_MULTIPLIER);
        event.setCanceled(true);

        if (mc.player != null) {
            String formatted = String.format(Locale.ROOT, "%.2fx", this.speedMultiplier);
            mc.player.displayClientMessage(
                Component.literal("[FreeCam] ").withStyle(ChatFormatting.GOLD)
                    .append(Component.literal("飞行速度倍率: " + formatted).withStyle(ChatFormatting.AQUA)),
                true
            );
        }
    }

    private void armMouseZeroBaseline(LocalPlayer player) {
        player.setYRot(0.0F);
        player.yRotO = 0.0F;
        player.setXRot(0.0F);
        player.xRotO = 0.0F;
        this.zeroBaselineArmed = true;
    }

    private void harvestMouseDeltaAndRestorePlayer(LocalPlayer player) {
        if (this.zeroBaselineArmed) {
            float deltaYaw = player.getYRot();
            float deltaPitch = player.getXRot();
            if (this.cameraEntity != null && (deltaYaw != 0.0F || deltaPitch != 0.0F)) {
                this.cameraEntity.updateCameraRotations(deltaYaw, deltaPitch);
            }
            this.zeroBaselineArmed = false;
        }
        restoreLockedPlayerRotation(player);
    }

    private void restoreLockedPlayerRotation(LocalPlayer player) {
        player.setYRot(this.lockedPlayerYaw);
        player.yRotO = this.lockedPlayerYaw;
        player.setXRot(this.lockedPlayerPitch);
        player.xRotO = this.lockedPlayerPitch;
        player.setYHeadRot(this.lockedPlayerHeadYaw);
        player.yHeadRotO = this.lockedPlayerHeadYaw;
        player.yBodyRot = this.lockedPlayerBodyYaw;
        player.yBodyRotO = this.lockedPlayerBodyYaw;
    }
}
