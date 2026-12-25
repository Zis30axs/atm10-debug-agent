package com.atm10.debug.runtime.module;

import net.minecraft.client.Minecraft;
import net.minecraft.client.OptionInstance;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.lang.reflect.Field;
import java.lang.reflect.Modifier;

/**
 * 渲染亮度临时覆盖模块（Gamma Override）：
 * 直接反射修改 OptionInstance<Double> (options.gamma()) 内部的 value 字段为 16.0，
 * 绕过 OptionInstance.set() 对 0.0~1.0 区间校验，无需任何字节码注入即可让原生 LightTexture 生效；
 * 关闭功能或热卸载时精确还原开启前保存的原始亮度，避免污染 options.txt。
 */
public final class GammaOverrideModule {

    private static final Logger LOGGER = LoggerFactory.getLogger("ATM10-DebugAgent");
    private static final double OVERRIDE_GAMMA = 16.0D;

    private Field cachedValueField;
    private Double originalGamma;
    private boolean overridden;

    public void enable() {
        Minecraft mc = Minecraft.getInstance();
        if (mc == null || mc.options == null) {
            return;
        }
        OptionInstance<Double> gammaOption = mc.options.gamma();
        Field valueField = resolveValueField(gammaOption);
        if (valueField == null) {
            return;
        }

        try {
            Double current = gammaOption.get();
            if (!this.overridden || this.originalGamma == null) {
                // 若此前并非覆盖态且当前值处于常规范围，记录真实原始值
                this.originalGamma = (current != null && current <= 1.5D) ? current : 1.0D;
            }
            valueField.set(gammaOption, OVERRIDE_GAMMA);
            this.overridden = true;
        } catch (IllegalAccessException e) {
            LOGGER.error("[ATM10-DebugAgent] 写入 OptionInstance.value (gamma) 失败: {}", e.toString());
        }
    }

    /**
     * 在开启状态下由客户端 Tick 巡检，若用户在视频设置界面拖动滑块导致 gamma 被重置则自动维持 16.0。
     */
    public void ensureApplied() {
        if (!this.overridden) {
            enable();
            return;
        }
        Minecraft mc = Minecraft.getInstance();
        if (mc == null || mc.options == null) {
            return;
        }
        OptionInstance<Double> gammaOption = mc.options.gamma();
        Double current = gammaOption.get();
        if (current == null || Math.abs(current - OVERRIDE_GAMMA) > 0.01D) {
            Field valueField = resolveValueField(gammaOption);
            if (valueField != null) {
                try {
                    valueField.set(gammaOption, OVERRIDE_GAMMA);
                } catch (IllegalAccessException ignored) {
                }
            }
        }
    }

    public void disableAndRestore() {
        if (!this.overridden && this.originalGamma == null) {
            return;
        }
        Minecraft mc = Minecraft.getInstance();
        if (mc != null && mc.options != null) {
            OptionInstance<Double> gammaOption = mc.options.gamma();
            Field valueField = resolveValueField(gammaOption);
            double restoreTarget = this.originalGamma != null ? this.originalGamma : 1.0D;
            if (valueField != null) {
                try {
                    valueField.set(gammaOption, restoreTarget);
                } catch (IllegalAccessException e) {
                    LOGGER.error("[ATM10-DebugAgent] 还原原始 gamma 值失败: {}", e.toString());
                }
            }
        }
        this.overridden = false;
        this.originalGamma = null;
    }

    public boolean isOverridden() {
        return this.overridden;
    }

    private Field resolveValueField(OptionInstance<Double> sampleInstance) {
        if (this.cachedValueField != null) {
            return this.cachedValueField;
        }

        // 1. Mojmap 标准字段名 OptionInstance.value
        try {
            Field f = OptionInstance.class.getDeclaredField("value");
            f.setAccessible(true);
            this.cachedValueField = f;
            return f;
        } catch (NoSuchFieldException ignored) {
        }

        // 2. 字段签名启发式回退：匹配非 static、非 final 且当前值等于 sampleInstance.get() 的字段
        Double currentVal = sampleInstance.get();
        for (Field f : OptionInstance.class.getDeclaredFields()) {
            int mod = f.getModifiers();
            if (Modifier.isStatic(mod) || Modifier.isFinal(mod)) {
                continue;
            }
            try {
                f.setAccessible(true);
                Object val = f.get(sampleInstance);
                if (val instanceof Double && val.equals(currentVal)) {
                    this.cachedValueField = f;
                    return f;
                }
            } catch (Throwable ignored) {
            }
        }

        LOGGER.error("[ATM10-DebugAgent] 无法在 OptionInstance 中定位内部 value 字段。");
        return null;
    }
}
