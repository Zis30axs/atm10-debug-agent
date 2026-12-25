package com.atm10.debug.runtime.module;

import com.mojang.blaze3d.systems.RenderSystem;
import com.mojang.blaze3d.vertex.BufferBuilder;
import com.mojang.blaze3d.vertex.BufferUploader;
import com.mojang.blaze3d.vertex.DefaultVertexFormat;
import com.mojang.blaze3d.vertex.MeshData;
import com.mojang.blaze3d.vertex.Tesselator;
import com.mojang.blaze3d.vertex.VertexFormat;
import net.minecraft.client.Minecraft;
import net.minecraft.client.multiplayer.ClientChunkCache;
import net.minecraft.client.multiplayer.ClientLevel;
import net.minecraft.client.player.LocalPlayer;
import net.minecraft.client.renderer.GameRenderer;
import net.minecraft.core.BlockPos;
import net.minecraft.core.registries.BuiltInRegistries;
import net.minecraft.resources.ResourceLocation;
import net.minecraft.world.entity.Entity;
import net.minecraft.world.level.ChunkPos;
import net.minecraft.world.level.block.entity.BlockEntity;
import net.minecraft.world.level.block.entity.BrushableBlockEntity;
import net.minecraft.world.level.chunk.LevelChunk;
import net.minecraft.world.phys.Vec3;
import net.neoforged.neoforge.client.event.RenderLevelStageEvent;
import org.joml.Matrix4fStack;

import java.util.Map;

/**
 * BlockEntity 调试线框高亮模块（RenderLevelStageEvent @ Stage.AFTER_LEVEL）：
 * - 严格仅遍历当前观察点（兼容 FreeCam 自由相机位置）周围 6 区块内已加载的 LevelChunk.getBlockEntities()，零全方块暴力扫描。
 * - 关闭深度测试，使用 Minecraft 1.21.1 新版 Tesselator.begin -> BufferBuilder.build -> BufferUploader.drawWithShader 管线绘制 1×1×1 线框。
 * - 考古可疑方块（BrushableBlockEntity / 注册名含 suspicious，覆盖 allthemodium:suspicious_clay 与 suspicious_soul_sand）：亮洋红色。
 * - Lootr 战利品容器（lootr:*）：未开启为亮金色，当前玩家已开启为低饱和青灰色。
 */
public final class BlockEntityHighlighter {

    private static final int CHUNK_RADIUS = 6;

    // 考古方块：亮红/洋红色 (#FF268C)
    private static final float ARCH_R = 1.00F;
    private static final float ARCH_G = 0.15F;
    private static final float ARCH_B = 0.55F;
    private static final float ARCH_A = 0.95F;

    // Lootr 未开启：亮金色 (#FFD600)
    private static final float LOOTR_UNOPENED_R = 1.00F;
    private static final float LOOTR_UNOPENED_G = 0.84F;
    private static final float LOOTR_UNOPENED_B = 0.00F;
    private static final float LOOTR_UNOPENED_A = 0.95F;

    // Lootr 已开启：低饱和青灰色 (#6E99A3)
    private static final float LOOTR_OPENED_R = 0.43F;
    private static final float LOOTR_OPENED_G = 0.60F;
    private static final float LOOTR_OPENED_B = 0.64F;
    private static final float LOOTR_OPENED_A = 0.55F;

    private final LootrOpenStateProbe lootrProbe = new LootrOpenStateProbe();

    public void render(RenderLevelStageEvent event) {
        Minecraft mc = Minecraft.getInstance();
        ClientLevel level = mc.level;
        LocalPlayer player = mc.player;
        if (level == null || player == null) {
            return;
        }

        ClientChunkCache chunkSource = level.getChunkSource();
        Entity viewEntity = mc.getCameraEntity() != null ? mc.getCameraEntity() : player;
        ChunkPos centerChunk = viewEntity.chunkPosition();
        Vec3 camPos = event.getCamera().getPosition();

        BufferBuilder builder = Tesselator.getInstance().begin(
            VertexFormat.Mode.DEBUG_LINES,
            DefaultVertexFormat.POSITION_COLOR
        );

        boolean hasAnyBox = false;

        for (int dx = -CHUNK_RADIUS; dx <= CHUNK_RADIUS; dx++) {
            int cx = centerChunk.x + dx;
            for (int dz = -CHUNK_RADIUS; dz <= CHUNK_RADIUS; dz++) {
                int cz = centerChunk.z + dz;
                LevelChunk chunk = chunkSource.getChunkNow(cx, cz);
                if (chunk == null || chunk.isEmpty()) {
                    continue;
                }

                Map<BlockPos, BlockEntity> blockEntities = chunk.getBlockEntities();
                if (blockEntities.isEmpty()) {
                    continue;
                }

                for (BlockEntity be : blockEntities.values()) {
                    if (be == null || be.isRemoved()) {
                        continue;
                    }

                    ResourceLocation blockId = BuiltInRegistries.BLOCK.getKey(be.getBlockState().getBlock());
                    ResourceLocation typeId = BuiltInRegistries.BLOCK_ENTITY_TYPE.getKey(be.getType());

                    if (isSuspiciousArchaeologyBlock(be, blockId, typeId)) {
                        emitUnitWireframeBox(builder, be.getBlockPos(), camPos, ARCH_R, ARCH_G, ARCH_B, ARCH_A);
                        hasAnyBox = true;
                    } else if (isLootrContainer(blockId, typeId)) {
                        boolean opened = this.lootrProbe.isOpenedByCurrentPlayer(be, player);
                        if (opened) {
                            emitUnitWireframeBox(
                                builder, be.getBlockPos(), camPos,
                                LOOTR_OPENED_R, LOOTR_OPENED_G, LOOTR_OPENED_B, LOOTR_OPENED_A
                            );
                        } else {
                            emitUnitWireframeBox(
                                builder, be.getBlockPos(), camPos,
                                LOOTR_UNOPENED_R, LOOTR_UNOPENED_G, LOOTR_UNOPENED_B, LOOTR_UNOPENED_A
                            );
                        }
                        hasAnyBox = true;
                    }
                }
            }
        }

        MeshData mesh = builder.build();
        if (mesh == null) {
            return;
        }
        if (!hasAnyBox) {
            mesh.close();
            return;
        }

        // 在 Stage.AFTER_LEVEL 阶段 LevelRenderer 已弹出其 ModelViewStack，
        // 此处显式压入并载入 event.getModelViewMatrix()，绘制结束后完整恢复状态
        Matrix4fStack mvStack = RenderSystem.getModelViewStack();
        mvStack.pushMatrix();
        mvStack.set(event.getModelViewMatrix());
        RenderSystem.applyModelViewMatrix();

        RenderSystem.disableDepthTest();
        RenderSystem.depthMask(false);
        RenderSystem.enableBlend();
        RenderSystem.defaultBlendFunc();
        RenderSystem.disableCull();
        RenderSystem.lineWidth(2.0F);
        RenderSystem.setShader(GameRenderer::getPositionColorShader);

        try {
            BufferUploader.drawWithShader(mesh);
        } finally {
            RenderSystem.lineWidth(1.0F);
            RenderSystem.enableCull();
            RenderSystem.disableBlend();
            RenderSystem.depthMask(true);
            RenderSystem.enableDepthTest();

            mvStack.popMatrix();
            RenderSystem.applyModelViewMatrix();
        }
    }

    public void clearCaches() {
        this.lootrProbe.clear();
    }

    private static boolean isSuspiciousArchaeologyBlock(
        BlockEntity be,
        ResourceLocation blockId,
        ResourceLocation typeId
    ) {
        if (be instanceof BrushableBlockEntity) {
            return true;
        }
        if (blockId != null && blockId.getPath().contains("suspicious")) {
            return true;
        }
        return typeId != null && typeId.getPath().contains("suspicious");
    }

    private static boolean isLootrContainer(ResourceLocation blockId, ResourceLocation typeId) {
        if (blockId != null && "lootr".equals(blockId.getNamespace())) {
            return true;
        }
        return typeId != null && "lootr".equals(typeId.getNamespace());
    }

    private static void emitUnitWireframeBox(
        BufferBuilder builder,
        BlockPos pos,
        Vec3 camPos,
        float r,
        float g,
        float b,
        float a
    ) {
        float x0 = (float) (pos.getX() - camPos.x);
        float y0 = (float) (pos.getY() - camPos.y);
        float z0 = (float) (pos.getZ() - camPos.z);
        float x1 = x0 + 1.0F;
        float y1 = y0 + 1.0F;
        float z1 = z0 + 1.0F;

        // 底面 4 条边
        addLine(builder, x0, y0, z0, x1, y0, z0, r, g, b, a);
        addLine(builder, x1, y0, z0, x1, y0, z1, r, g, b, a);
        addLine(builder, x1, y0, z1, x0, y0, z1, r, g, b, a);
        addLine(builder, x0, y0, z1, x0, y0, z0, r, g, b, a);

        // 顶面 4 条边
        addLine(builder, x0, y1, z0, x1, y1, z0, r, g, b, a);
        addLine(builder, x1, y1, z0, x1, y1, z1, r, g, b, a);
        addLine(builder, x1, y1, z1, x0, y1, z1, r, g, b, a);
        addLine(builder, x0, y1, z1, x0, y1, z0, r, g, b, a);

        // 竖直 4 条棱
        addLine(builder, x0, y0, z0, x0, y1, z0, r, g, b, a);
        addLine(builder, x1, y0, z0, x1, y1, z0, r, g, b, a);
        addLine(builder, x1, y0, z1, x1, y1, z1, r, g, b, a);
        addLine(builder, x0, y0, z1, x0, y1, z1, r, g, b, a);
    }

    private static void addLine(
        BufferBuilder builder,
        float x0, float y0, float z0,
        float x1, float y1, float z1,
        float r, float g, float b, float a
    ) {
        builder.addVertex(x0, y0, z0).setColor(r, g, b, a);
        builder.addVertex(x1, y1, z1).setColor(r, g, b, a);
    }
}
