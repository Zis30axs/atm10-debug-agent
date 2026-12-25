package com.atm10.debug.runtime.module;

import net.minecraft.client.Minecraft;
import net.minecraft.client.multiplayer.ClientLevel;
import net.minecraft.client.multiplayer.ClientPacketListener;
import net.minecraft.client.multiplayer.MultiPlayerGameMode;
import net.minecraft.client.player.LocalPlayer;
import net.minecraft.core.BlockPos;
import net.minecraft.core.Direction;
import net.minecraft.network.protocol.game.ServerboundSetCarriedItemPacket;
import net.minecraft.world.InteractionHand;
import net.minecraft.world.InteractionResult;
import net.minecraft.world.item.BlockItem;
import net.minecraft.world.item.ItemStack;
import net.minecraft.world.level.block.Block;
import net.minecraft.world.level.block.EntityBlock;
import net.minecraft.world.level.block.FallingBlock;
import net.minecraft.world.level.block.state.BlockState;
import net.minecraft.world.phys.BlockHitResult;
import net.minecraft.world.phys.Vec3;
import net.minecraft.world.phys.shapes.CollisionContext;

/**
 * 自动桥接建造辅助模块（Auto-Bridge Builder，监听 ClientTickEvent.Post）：
 * 1. 检测玩家脚下坐标 BlockPos.containing(x, y - 0.5, z) 是否为可替换方块 (canBeReplaced())。
 * 2. 从快捷栏 (0-8) 查找第一个可放置的完整实心常规方块（过滤 FallingBlock、EntityBlock 与非完整碰撞箱方块）。
 * 3. 遍历目标格周围 6 个方向寻找实心支撑方块并构造指向支撑面的精确 BlockHitResult。
 * 4. 临时切换快捷栏时同步发送 ServerboundSetCarriedItemPacket 至单人内置逻辑端，调用 useItemOn 后立即恢复原槽位并同步发包，杜绝假方块回弹。
 */
public final class AutoBridgeModule {

    private static final Direction[] SUPPORT_SEARCH_ORDER = new Direction[]{
        Direction.DOWN,
        Direction.NORTH,
        Direction.SOUTH,
        Direction.WEST,
        Direction.EAST,
        Direction.UP
    };

    public void onClientTick() {
        Minecraft mc = Minecraft.getInstance();
        LocalPlayer player = mc.player;
        ClientLevel level = mc.level;
        MultiPlayerGameMode gameMode = mc.gameMode;

        if (player == null || level == null || gameMode == null || mc.screen != null) {
            return;
        }
        if (player.isSpectator() || player.isDeadOrDying()) {
            return;
        }

        BlockPos targetPos = BlockPos.containing(player.getX(), player.getY() - 0.5D, player.getZ());
        if (!level.isInWorldBounds(targetPos)) {
            return;
        }

        BlockState existingState = level.getBlockState(targetPos);
        if (!existingState.canBeReplaced()) {
            return;
        }

        int blockSlot = findSuitableHotbarBlockSlot(player, level, targetPos);
        if (blockSlot == -1) {
            return;
        }

        BlockHitResult supportHit = findSupportHitResult(level, player, targetPos);
        if (supportHit == null) {
            return;
        }

        int originalSlot = player.getInventory().selected;
        boolean needSwitch = (originalSlot != blockSlot);
        ClientPacketListener connection = mc.getConnection();

        try {
            if (needSwitch) {
                player.getInventory().selected = blockSlot;
                if (connection != null) {
                    connection.send(new ServerboundSetCarriedItemPacket(blockSlot));
                }
            }

            InteractionResult result = gameMode.useItemOn(player, InteractionHand.MAIN_HAND, supportHit);
            if (result.consumesAction()) {
                player.swing(InteractionHand.MAIN_HAND);
            }
        } finally {
            if (needSwitch) {
                player.getInventory().selected = originalSlot;
                if (connection != null) {
                    connection.send(new ServerboundSetCarriedItemPacket(originalSlot));
                }
            }
        }
    }

    private static int findSuitableHotbarBlockSlot(LocalPlayer player, ClientLevel level, BlockPos targetPos) {
        // 若当前手持槽位本身即满足要求，优先直接复用以避免不必要的切槽发包
        int current = player.getInventory().selected;
        if (current >= 0 && current < 9 && isValidBridgeBlock(player.getInventory().getItem(current), level, targetPos, player)) {
            return current;
        }

        for (int slot = 0; slot < 9; slot++) {
            if (slot == current) {
                continue;
            }
            ItemStack stack = player.getInventory().getItem(slot);
            if (isValidBridgeBlock(stack, level, targetPos, player)) {
                return slot;
            }
        }
        return -1;
    }

    private static boolean isValidBridgeBlock(
        ItemStack stack,
        ClientLevel level,
        BlockPos targetPos,
        LocalPlayer player
    ) {
        if (stack == null || stack.isEmpty() || !(stack.getItem() instanceof BlockItem blockItem)) {
            return false;
        }

        Block block = blockItem.getBlock();
        // 过滤沙子/砂砾/混凝土粉末等重力下落方块，以及带方块实体的容器/机器
        if (block instanceof FallingBlock || block instanceof EntityBlock) {
            return false;
        }

        BlockState defaultState = block.defaultBlockState();
        // 仅选取 1x1x1 完整碰撞箱实心方块（排除半砖、楼梯、栅栏、火把、玻璃板等）
        if (!defaultState.isCollisionShapeFullBlock(level, targetPos)) {
            return false;
        }

        // 确保目标位置无实体碰撞箱阻挡，与服务端 BlockItem.canPlace 判定一致
        return level.isUnobstructed(defaultState, targetPos, CollisionContext.of(player));
    }

    private static BlockHitResult findSupportHitResult(ClientLevel level, LocalPlayer player, BlockPos targetPos) {
        BlockHitResult fallbackInteractiveSupport = null;

        for (Direction offsetDir : SUPPORT_SEARCH_ORDER) {
            BlockPos neighborPos = targetPos.relative(offsetDir);
            BlockState neighborState = level.getBlockState(neighborPos);

            if (neighborState.isAir() || neighborState.canBeReplaced()) {
                continue;
            }
            if (neighborState.getCollisionShape(level, neighborPos).isEmpty()) {
                continue;
            }

            // 支撑方块朝向 targetPos 的面即为右键点击面：neighborPos.relative(clickedFace) == targetPos
            Direction clickedFace = offsetDir.getOpposite();
            if (!neighborState.isFaceSturdy(level, neighborPos, clickedFace)
                && !neighborState.isCollisionShapeFullBlock(level, neighborPos)) {
                continue;
            }

            Vec3 hitVec = Vec3.atCenterOf(neighborPos).add(
                clickedFace.getStepX() * 0.5D,
                clickedFace.getStepY() * 0.5D,
                clickedFace.getStepZ() * 0.5D
            );
            BlockHitResult candidate = new BlockHitResult(hitVec, clickedFace, neighborPos, false);

            // 若玩家未按潜行键，优先避开带 BlockEntity 的容器/工作台方块作为支撑点，防止误触发打开 GUI
            if (!player.isSecondaryUseActive() && neighborState.getBlock() instanceof EntityBlock) {
                if (fallbackInteractiveSupport == null) {
                    fallbackInteractiveSupport = candidate;
                }
                continue;
            }
            return candidate;
        }

        return player.isSecondaryUseActive() ? fallbackInteractiveSupport : null;
    }
}
