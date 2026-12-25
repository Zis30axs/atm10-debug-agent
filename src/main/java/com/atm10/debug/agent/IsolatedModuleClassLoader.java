package com.atm10.debug.agent;

import java.net.URL;
import java.net.URLClassLoader;

/**
 * 隔离型子 URLClassLoader：
 * 父加载器指向 NeoForge 游戏主类的 ModuleClassLoader，使其可直接访问 Minecraft / NeoForge / JOML / LWJGL 类；
 * 同时对 `com.atm10.debug.runtime.` 包采用自优先（Child-First）加载策略，
 * 防止因 `vm.loadAgent` 将 Jar 加入 AppClassLoader 而被系统类加载器抢先加载导致 NoClassDefFoundError 或无法热卸载。
 */
public final class IsolatedModuleClassLoader extends URLClassLoader {

    private static final String ISOLATED_RUNTIME_PREFIX = "com.atm10.debug.runtime.";

    static {
        ClassLoader.registerAsParallelCapable();
    }

    public IsolatedModuleClassLoader(URL[] urls, ClassLoader gameModuleClassLoader) {
        super("ATM10-HotDebug-ClassLoader", urls, gameModuleClassLoader);
    }

    @Override
    protected Class<?> loadClass(String name, boolean resolve) throws ClassNotFoundException {
        synchronized (getClassLoadingLock(name)) {
            Class<?> loaded = findLoadedClass(name);
            if (loaded == null) {
                if (name.startsWith(ISOLATED_RUNTIME_PREFIX)) {
                    loaded = findClass(name);
                } else {
                    loaded = super.loadClass(name, false);
                }
            }
            if (resolve) {
                resolveClass(loaded);
            }
            return loaded;
        }
    }
}
