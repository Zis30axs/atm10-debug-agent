package com.atm10.debug.runtime.module;

import net.minecraft.client.ClientRecipeBook;
import net.minecraft.client.Minecraft;
import net.minecraft.client.multiplayer.ClientLevel;
import net.minecraft.client.multiplayer.ClientPacketListener;
import net.minecraft.client.player.LocalPlayer;
import net.minecraft.stats.StatsCounter;
import net.minecraft.util.Mth;
import net.minecraft.world.entity.Pose;
import net.minecraft.world.phys.Vec3;

/**
 * 自由视角虚拟相机实体（仅驻留客户端内存，不注册至 ClientLevel 实体表，不触发任何服务端移动发包）。
 *
 * <p>设计参考与来源标注（Source Attribution）：
 * <ul>
 *   <li>参考自 Masa 的开源模组 <b>Tweakeroo</b> 中的 {@code fi.dy.masa.tweakeroo.util.CameraEntity}
 *       (<a href="https://github.com/maruohon/tweakeroo">https://github.com/maruohon/tweakeroo</a>, LGPL-3.0)</li>
 *   <li>以及 NeoForge 1.21.1 移植分支 <b>Tweakeroo-Forge</b>
 *       (<a href="https://github.com/ThinkingStudios/Tweakeroo-Forge">https://github.com/ThinkingStudios/Tweakeroo-Forge</a>, LGPL-3.0)</li>
 *   <li>在遵循 LGPL-3.0 与本项目 GPL-3.0 兼容协议的前提下，针对“零字节码修改（无 Mixin / 无 ASM）”的
 *       JVM 热挂载架构进行了重写适配。</li>
 * </ul>
 */
public final class FreeCameraEntity extends LocalPlayer {

    /** Tweakeroo 默认基础飞行速度：0.07 * 10 = 0.70 格/Tick */
    private static final double BASE_FLIGHT_SPEED = 0.70D;
    private static final double SPRINT_MULTIPLIER = 2.25D;
    private static final double ACCELERATION_FACTOR = 0.40D;
    private static final double DECELERATION_FACTOR = 0.50D;
    private static final double STOP_EPSILON = 1.0E-4D;

    private Vec3 localVelocity = Vec3.ZERO;
    private boolean cameraSprinting = false;

    public FreeCameraEntity(
        Minecraft mc,
        ClientLevel level,
        ClientPacketListener connection,
        StatsCounter stats,
        ClientRecipeBook recipeBook
    ) {
        super(mc, level, connection, stats, recipeBook, false, false);
        this.setId(-778899);
        this.noPhysics = true;
        this.getAbilities().flying = true;
        this.setPose(Pose.STANDING);
    }

    public void copyTransformFrom(LocalPlayer source) {
        double x = source.getX();
        double y = source.getY();
        double z = source.getZ();
        this.setPos(x, y, z);
        this.xo = x;
        this.yo = y;
        this.zo = z;
        this.xOld = x;
        this.yOld = y;
        this.zOld = z;
        this.setCameraRotations(source.getYRot(), source.getXRot());
        this.localVelocity = Vec3.ZERO;
        this.cameraSprinting = false;
    }

    /**
     * 同步更新当前角与上一帧插值角（参考 Tweakeroo CameraEntity#setCameraRotations），
     * 确保高刷渲染帧下 Camera#setup 插值不产生橡皮筋回弹。
     */
    public void setCameraRotations(float yaw, float pitch) {
        float clampedPitch = Mth.clamp(pitch, -90.0F, 90.0F);
        this.setYRot(yaw);
        this.setXRot(clampedPitch);
        this.yRotO = yaw;
        this.xRotO = clampedPitch;
        this.setYHeadRot(yaw);
        this.yHeadRotO = yaw;
        this.yBodyRot = yaw;
        this.yBodyRotO = yaw;
    }

    public void updateCameraRotations(float yawDelta, float pitchDelta) {
        if (yawDelta == 0.0F && pitchDelta == 0.0F) {
            return;
        }
        this.setCameraRotations(this.getYRot() + yawDelta, this.getXRot() + pitchDelta);
    }

    public void updateLastTickPosition() {
        double x = this.getX();
        double y = this.getY();
        double z = this.getZ();
        this.xo = x;
        this.yo = y;
        this.zo = z;
        this.xOld = x;
        this.yOld = y;
        this.zOld = z;
        this.yRotO = this.getYRot();
        this.xRotO = this.getXRot();
        this.yHeadRotO = this.getYHeadRot();
        this.yBodyRotO = this.yBodyRot;
    }

    /**
     * 每客户端 Tick 更新自由相机三维加减速位移（参考 Tweakeroo CameraEntity#movementTick 与加减速阻尼模型）。
     */
    public void movementTick(
        boolean moveForward,
        boolean moveBackward,
        boolean strafeLeft,
        boolean strafeRight,
        boolean moveUp,
        boolean moveDown,
        boolean sprintPressed,
        double speedMultiplier
    ) {
        this.updateLastTickPosition();

        double forwardInput = (moveForward ? 1.0D : 0.0D) - (moveBackward ? 1.0D : 0.0D);
        double strafeInput = (strafeLeft ? 1.0D : 0.0D) - (strafeRight ? 1.0D : 0.0D);
        double verticalInput = (moveUp ? 1.0D : 0.0D) - (moveDown ? 1.0D : 0.0D);

        if (forwardInput > 0.0D && sprintPressed) {
            this.cameraSprinting = true;
        } else if (forwardInput <= 0.0D) {
            this.cameraSprinting = false;
        }

        // 水平对角线归一化，防止斜向飞行速度叠加为 √2 倍
        double horizontalLen = Math.hypot(strafeInput, forwardInput);
        if (horizontalLen > 1.0D) {
            strafeInput /= horizontalLen;
            forwardInput /= horizontalLen;
        }

        double vx = stepAxisVelocity(this.localVelocity.x, strafeInput);
        double vy = stepAxisVelocity(this.localVelocity.y, verticalInput);
        double vz = stepAxisVelocity(this.localVelocity.z, forwardInput);
        this.localVelocity = new Vec3(vx, vy, vz);

        if (this.localVelocity.lengthSqr() < STOP_EPSILON * STOP_EPSILON) {
            this.localVelocity = Vec3.ZERO;
            return;
        }

        double effectiveSpeed = BASE_FLIGHT_SPEED * speedMultiplier;
        double scaledStrafe = vx * effectiveSpeed;
        double scaledVertical = vy * effectiveSpeed;
        double scaledForward = vz * effectiveSpeed * (this.cameraSprinting ? SPRINT_MULTIPLIER : 1.0D);

        float rad = this.getYRot() * ((float) Math.PI / 180.0F);
        double sin = Mth.sin(rad);
        double cos = Mth.cos(rad);

        double worldDx = scaledStrafe * cos - scaledForward * sin;
        double worldDy = scaledVertical;
        double worldDz = scaledForward * cos + scaledStrafe * sin;

        this.setPos(this.getX() + worldDx, this.getY() + worldDy, this.getZ() + worldDz);
    }

    private static double stepAxisVelocity(double current, double target) {
        if (Math.abs(target) > 1.0E-3D) {
            return current + (target - current) * ACCELERATION_FACTOR;
        }
        double damped = current * (1.0D - DECELERATION_FACTOR);
        return Math.abs(damped) < STOP_EPSILON ? 0.0D : damped;
    }

    @Override
    public boolean isSpectator() {
        return true;
    }

    @Override
    public boolean isCreative() {
        return false;
    }

    @Override
    public void tick() {
        // 禁止执行父类 LocalPlayer#tick / sendPosition，确保虚拟相机绝不产生任何网络包副作用
    }
}
