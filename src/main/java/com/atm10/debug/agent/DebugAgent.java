package com.atm10.debug.agent;

import java.io.IOException;
import java.lang.instrument.Instrumentation;
import java.lang.reflect.Constructor;
import java.net.URL;
import java.net.URLClassLoader;
import java.util.Locale;
import java.util.Map;
import java.util.Set;

/**
 * JVM Agent 入口（由目标 JVM 的 AppClassLoader 加载）。
 * 严禁在此类直接引用任何 Minecraft / NeoForge 类型，且严禁使用 ASM / ByteBuddy 修改任何字节码。
 */
public final class DebugAgent {

    private static final String MINECRAFT_CLASS_NAME = "net.minecraft.client.Minecraft";
    private static final String RUNTIME_CONTROLLER_CLASS = "com.atm10.debug.runtime.DebugRuntimeController";

    private static final Object SESSION_LOCK = new Object();
    private static volatile URLClassLoader activeClassLoader;
    private static volatile AutoCloseable activeController;

    private DebugAgent() {
    }

    public static void premain(String agentArgs, Instrumentation inst) {
        agentmain(agentArgs, inst);
    }

    public static void agentmain(String agentArgs, Instrumentation inst) {
        String cmd = (agentArgs == null || agentArgs.isBlank())
            ? "load"
            : agentArgs.trim().toLowerCase(Locale.ROOT);

        try {
            switch (cmd) {
                case "load", "on", "attach" -> handleLoad(inst);
                case "unload", "off", "detach" -> handleUnload();
                default -> System.err.println("[ATM10-DebugAgent] 未知 Agent 参数: " + agentArgs);
            }
        } catch (Throwable t) {
            System.err.println("[ATM10-DebugAgent] 执行指令 `" + cmd + "` 时发生异常: " + t.getMessage());
            t.printStackTrace(System.err);
        }
    }

    private static void handleLoad(Instrumentation inst) throws Exception {
        synchronized (SESSION_LOCK) {
            if (activeController != null || activeClassLoader != null) {
                System.out.println("[ATM10-DebugAgent] 检测到已挂载实例，先执行平滑热卸载再重新加载...");
                handleUnloadLocked();
            }

            Class<?> mcClass = findLoadedMinecraftClass(inst);
            if (mcClass == null) {
                System.err.println("[ATM10-DebugAgent] 尚未在目标 JVM 中找到已加载的 " + MINECRAFT_CLASS_NAME
                    + "，请等待客户端进入主菜单或存档后再挂载。");
                return;
            }

            ClassLoader gameClassLoader = mcClass.getClassLoader();
            if (gameClassLoader == null) {
                System.err.println("[ATM10-DebugAgent] 无法获取 Minecraft 主类的 ModuleClassLoader。");
                return;
            }

            URL agentJarUrl = DebugAgent.class.getProtectionDomain().getCodeSource().getLocation();
            IsolatedModuleClassLoader childLoader = new IsolatedModuleClassLoader(
                new URL[]{agentJarUrl},
                gameClassLoader
            );

            boolean success = false;
            try {
                // 使用标准 JPMS Instrumentation.redefineModule 向子加载器的未命名模块开放 net.minecraft.client 包反射权限
                // 纯模块元数据授权，零字节码修改，不触发任何 ClassFileTransformer，与 Sodium/Iris/Mixin 完全零冲突
                grantModuleReflectAccess(inst, mcClass.getModule(), childLoader.getUnnamedModule());

                Class<?> controllerClass = Class.forName(RUNTIME_CONTROLLER_CLASS, true, childLoader);
                Constructor<?> ctor = controllerClass.getConstructor(Runnable.class);

                Runnable guiSelfUnloadCallback = DebugAgent::scheduleAsyncSelfUnload;
                AutoCloseable controller = (AutoCloseable) ctor.newInstance(guiSelfUnloadCallback);

                activeClassLoader = childLoader;
                activeController = controller;
                success = true;
                System.out.println("[ATM10-DebugAgent] 调试与建造辅助模块已完成热挂载（游戏内默认按 Right Shift 打开配置面板）。");
            } finally {
                if (!success) {
                    try {
                        childLoader.close();
                    } catch (IOException ignored) {
                    }
                }
            }
        }
    }

    private static void handleUnload() {
        synchronized (SESSION_LOCK) {
            handleUnloadLocked();
        }
    }

    private static void handleUnloadLocked() {
        AutoCloseable controller = activeController;
        URLClassLoader loader = activeClassLoader;
        activeController = null;
        activeClassLoader = null;

        if (controller == null && loader == null) {
            System.out.println("[ATM10-DebugAgent] 当前没有已挂载的活跃实例，无需卸载。");
            return;
        }

        if (controller != null) {
            try {
                controller.close();
            } catch (Throwable t) {
                System.err.println("[ATM10-DebugAgent] 注销客户端事件或恢复选项时出现异常: " + t.getMessage());
                t.printStackTrace(System.err);
            }
        }

        if (loader != null) {
            try {
                loader.close();
                System.out.println("[ATM10-DebugAgent] 子 URLClassLoader 已关闭，所有调试模块已完成热卸载。");
            } catch (IOException e) {
                System.err.println("[ATM10-DebugAgent] 关闭子 URLClassLoader 时发生 I/O 异常: " + e.getMessage());
            }
        }
    }

    /**
     * 供游戏内 GUI 的“恢复设置并热卸载”按钮异步回调：
     * 使用绑定到 SystemClassLoader 的独立守护线程执行 URLClassLoader.close()，
     * 确保客户端渲染主线程调用栈完全退出子加载器类帧后再回收类加载器。
     */
    private static void scheduleAsyncSelfUnload() {
        Thread unloader = new Thread(() -> {
            try {
                Thread.sleep(50L);
            } catch (InterruptedException ignored) {
                Thread.currentThread().interrupt();
            }
            handleUnload();
        }, "ATM10-DebugAgent-Unloader");
        unloader.setContextClassLoader(ClassLoader.getSystemClassLoader());
        unloader.setDaemon(true);
        unloader.start();
    }

    private static Class<?> findLoadedMinecraftClass(Instrumentation inst) {
        for (Class<?> loaded : inst.getAllLoadedClasses()) {
            if (loaded != null && MINECRAFT_CLASS_NAME.equals(loaded.getName())) {
                return loaded;
            }
        }
        return null;
    }

    private static void grantModuleReflectAccess(Instrumentation inst, Module mcModule, Module targetUnnamedModule) {
        if (mcModule == null || !mcModule.isNamed() || targetUnnamedModule == null) {
            return;
        }
        String clientPkg = "net.minecraft.client";
        if (mcModule.getPackages().contains(clientPkg) && !mcModule.isOpen(clientPkg, targetUnnamedModule)) {
            inst.redefineModule(
                mcModule,
                Set.of(),
                Map.of(),
                Map.of(clientPkg, Set.of(targetUnnamedModule)),
                Set.of(),
                Map.of()
            );
        }
    }
}
