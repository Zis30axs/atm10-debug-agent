package com.atm10.debug.runtime.module;

import net.minecraft.client.player.LocalPlayer;
import net.minecraft.core.HolderLookup;
import net.minecraft.nbt.CompoundTag;
import net.minecraft.nbt.ListTag;
import net.minecraft.nbt.NbtUtils;
import net.minecraft.nbt.Tag;
import net.minecraft.world.entity.player.Player;
import net.minecraft.world.level.block.entity.BlockEntity;
import net.minecraft.world.level.block.state.BlockState;
import net.minecraft.world.level.block.state.properties.BooleanProperty;
import net.minecraft.world.level.block.state.properties.Property;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.lang.invoke.MethodHandle;
import java.lang.invoke.MethodHandles;
import java.lang.reflect.Field;
import java.lang.reflect.Method;
import java.lang.reflect.Modifier;
import java.util.ArrayList;
import java.util.Collection;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.ConcurrentHashMap;

/**
 * Lootr 1.21.x 战利品容器客户端开启状态反射探测器（零编译期依赖）。
 * 按优先级探测并缓存 MethodHandle：
 *   1. 客户端开启判断方法（hasClientOpened / isClientOpened / hasOpened / isOpened 等，支持 Player / UUID / 无参签名）
 *   2. 开启者集合访问方法（getVisualOpeners / getClientOpeners / getActualOpeners / getOpeners 等返回 Set/Collection<UUID>）
 *   3. Lootr 类层级上的布尔或集合字段（opened / clientOpened / visualOpeners / clientOpeners / openers）
 *   4. BlockState 布尔属性（如 opened / has_been_opened）与客户端同步 NBT 兜底
 * 若某个 Lootr BlockEntity 子类首次未能匹配到反射方法句柄，仅打印一次该类的可用方法与字段清单以便排查。
 */
public final class LootrOpenStateProbe {

    private static final Logger LOGGER = LoggerFactory.getLogger("ATM10-DebugAgent");
    private static final String LOOTR_PKG_PREFIX = "noobanidus.mods.lootr";

    private static final List<String> BOOLEAN_METHOD_CANDIDATES = List.of(
        "hasClientOpened",
        "isClientOpened",
        "hasVisualOpened",
        "hasOpened",
        "isOpened"
    );

    private static final List<String> COLLECTION_METHOD_CANDIDATES = List.of(
        "getVisualOpeners",
        "getClientOpeners",
        "getActualOpeners",
        "getOpeners"
    );

    private static final List<String> FIELD_CANDIDATES = List.of(
        "clientOpened",
        "opened",
        "hasBeenOpened",
        "visualOpeners",
        "clientOpeners",
        "actualOpeners",
        "openers"
    );

    private final Map<Class<?>, ProbeAccessor> accessorCache = new ConcurrentHashMap<>();
    private final Set<Class<?>> diagnosticLoggedClasses = ConcurrentHashMap.newKeySet();

    @FunctionalInterface
    private interface ProbeAccessor {
        Boolean probe(BlockEntity be, LocalPlayer player) throws Throwable;
    }

    public boolean isOpenedByCurrentPlayer(BlockEntity be, LocalPlayer player) {
        if (be == null || player == null) {
            return false;
        }

        Class<?> beClass = be.getClass();
        ProbeAccessor accessor = this.accessorCache.computeIfAbsent(beClass, this::resolveAccessor);

        try {
            Boolean reflected = accessor.probe(be, player);
            if (reflected != null) {
                return reflected;
            }
        } catch (Throwable t) {
            if (this.diagnosticLoggedClasses.add(beClass)) {
                LOGGER.warn("[ATM10-DebugAgent] 调用 Lootr 容器 {} 反射句柄异常: {}", beClass.getName(), t.toString());
            }
        }

        // 兜底 1：检查 BlockState 上的布尔属性（例如自定义容器的 opened / has_been_opened 状态）
        Boolean fromState = checkBlockStateProperty(be.getBlockState());
        if (fromState != null) {
            return fromState;
        }

        // 兜底 2：检查客户端已同步 UpdateTag 中的开启者列表或标记
        if (be.getLevel() != null) {
            return checkUpdateTagNbt(be, player.getUUID(), be.getLevel().registryAccess());
        }
        return false;
    }

    public void clear() {
        this.accessorCache.clear();
        this.diagnosticLoggedClasses.clear();
    }

    private ProbeAccessor resolveAccessor(Class<?> beClass) {
        MethodHandles.Lookup lookup = MethodHandles.lookup();
        List<ProbeAccessor> chain = new ArrayList<>();

        // 1. 收集类及所有父接口（如 ILootrInfoProvider / ILootrInfo / ILootrBlockEntity）的方法
        Set<Method> candidateMethods = collectAllMethods(beClass);

        // 1a. 布尔判定方法（优先精确匹配 Player / UUID 参数，其次匹配声明在 noobanidus.mods.lootr 包下的无参方法）
        for (String methodName : BOOLEAN_METHOD_CANDIDATES) {
            for (Method m : candidateMethods) {
                if (!methodName.equals(m.getName()) || Modifier.isStatic(m.getModifiers())) {
                    continue;
                }
                Class<?> ret = m.getReturnType();
                if (ret != boolean.class && ret != Boolean.class) {
                    continue;
                }
                Class<?>[] params = m.getParameterTypes();
                if (params.length == 1 && params[0].isAssignableFrom(LocalPlayer.class)
                    && Player.class.isAssignableFrom(params[0])) {
                    MethodHandle mh = unreflectMethodSafely(lookup, m);
                    if (mh != null) {
                        chain.add((be, player) -> (Boolean) mh.invoke(be, player));
                    }
                } else if (params.length == 1 && params[0] == UUID.class) {
                    MethodHandle mh = unreflectMethodSafely(lookup, m);
                    if (mh != null) {
                        chain.add((be, player) -> (Boolean) mh.invoke(be, player.getUUID()));
                    }
                } else if (params.length == 0 && isLootrDeclared(m.getDeclaringClass())) {
                    MethodHandle mh = unreflectMethodSafely(lookup, m);
                    if (mh != null) {
                        chain.add((be, player) -> (Boolean) mh.invoke(be));
                    }
                }
            }
        }

        // 1b. 开启者 UUID 集合方法（如 ILootrInfoProvider#getVisualOpeners / getClientOpeners）
        for (String methodName : COLLECTION_METHOD_CANDIDATES) {
            for (Method m : candidateMethods) {
                if (!methodName.equals(m.getName()) || Modifier.isStatic(m.getModifiers())) {
                    continue;
                }
                if (m.getParameterCount() == 0 && Collection.class.isAssignableFrom(m.getReturnType())) {
                    MethodHandle mh = unreflectMethodSafely(lookup, m);
                    if (mh != null) {
                        chain.add((be, player) -> {
                            Collection<?> openers = (Collection<?>) mh.invoke(be);
                            return openers != null ? containsPlayerUuid(openers, player.getUUID()) : null;
                        });
                    }
                }
            }
        }

        // 2. Lootr 类层级上的直接字段兜底
        for (String fieldName : FIELD_CANDIDATES) {
            Field f = findLootrField(beClass, fieldName);
            if (f == null) {
                continue;
            }
            MethodHandle getter = unreflectFieldSafely(lookup, f);
            if (getter == null) {
                continue;
            }
            Class<?> ft = f.getType();
            if (ft == boolean.class || ft == Boolean.class) {
                chain.add((be, player) -> (Boolean) getter.invoke(be));
            } else if (Collection.class.isAssignableFrom(ft)) {
                chain.add((be, player) -> {
                    Collection<?> openers = (Collection<?>) getter.invoke(be);
                    return openers != null ? containsPlayerUuid(openers, player.getUUID()) : null;
                });
            }
        }

        if (chain.isEmpty()) {
            logAvailableMembersOnce(beClass, candidateMethods);
            return (be, player) -> null;
        }

        return (be, player) -> {
            for (ProbeAccessor step : chain) {
                Boolean res = step.probe(be, player);
                if (res != null) {
                    return res;
                }
            }
            return null;
        };
    }

    private void logAvailableMembersOnce(Class<?> beClass, Set<Method> methods) {
        if (!this.diagnosticLoggedClasses.add(beClass)) {
            return;
        }
        List<String> lootrMethods = new ArrayList<>();
        for (Method m : methods) {
            if (isLootrDeclared(m.getDeclaringClass())) {
                StringBuilder sig = new StringBuilder(m.getName()).append('(');
                Class<?>[] params = m.getParameterTypes();
                for (int i = 0; i < params.length; i++) {
                    if (i > 0) sig.append(", ");
                    sig.append(params[i].getSimpleName());
                }
                sig.append("):").append(m.getReturnType().getSimpleName());
                lootrMethods.add(sig.toString());
            }
        }
        LOGGER.warn(
            "[ATM10-DebugAgent] 首次探测 Lootr 容器类 {} 未命中预设开启状态方法句柄，已切换至 BlockState/NBT 兜底。该类可用的 Lootr 方法清单: {}",
            beClass.getName(),
            lootrMethods
        );
    }

    private static Set<Method> collectAllMethods(Class<?> clazz) {
        Set<Method> result = new LinkedHashSet<>();
        for (Method m : clazz.getMethods()) {
            result.add(m);
        }
        Class<?> cur = clazz;
        while (cur != null && cur != Object.class) {
            for (Method m : cur.getDeclaredMethods()) {
                result.add(m);
            }
            for (Class<?> iface : cur.getInterfaces()) {
                for (Method im : iface.getMethods()) {
                    result.add(im);
                }
            }
            cur = cur.getSuperclass();
        }
        return result;
    }

    private static Field findLootrField(Class<?> clazz, String targetName) {
        Class<?> cur = clazz;
        while (cur != null && cur != Object.class) {
            if (isLootrDeclared(cur)) {
                for (Field f : cur.getDeclaredFields()) {
                    if (!Modifier.isStatic(f.getModifiers()) && targetName.equals(f.getName())) {
                        return f;
                    }
                }
            }
            cur = cur.getSuperclass();
        }
        return null;
    }

    private static boolean isLootrDeclared(Class<?> declaringClass) {
        return declaringClass != null && declaringClass.getName().startsWith(LOOTR_PKG_PREFIX);
    }

    private static MethodHandle unreflectMethodSafely(MethodHandles.Lookup lookup, Method method) {
        try {
            if (!Modifier.isPublic(method.getModifiers()) || !Modifier.isPublic(method.getDeclaringClass().getModifiers())) {
                method.setAccessible(true);
            }
            return lookup.unreflect(method);
        } catch (Throwable ignored) {
            return null;
        }
    }

    private static MethodHandle unreflectFieldSafely(MethodHandles.Lookup lookup, Field field) {
        try {
            field.setAccessible(true);
            return lookup.unreflectGetter(field);
        } catch (Throwable ignored) {
            return null;
        }
    }

    private static boolean containsPlayerUuid(Collection<?> collection, UUID playerUuid) {
        if (collection.isEmpty()) {
            return false;
        }
        if (collection.contains(playerUuid)) {
            return true;
        }
        String uuidStr = playerUuid.toString();
        for (Object item : collection) {
            if (playerUuid.equals(item) || (item instanceof CharSequence cs && uuidStr.equalsIgnoreCase(cs.toString()))) {
                return true;
            }
        }
        return false;
    }

    private static Boolean checkBlockStateProperty(BlockState state) {
        if (state == null) {
            return null;
        }
        for (Property<?> prop : state.getProperties()) {
            if (prop instanceof BooleanProperty boolProp) {
                String name = boolProp.getName().toLowerCase(Locale.ROOT);
                if (name.contains("opened")) {
                    return state.getValue(boolProp);
                }
            }
        }
        return null;
    }

    private static boolean checkUpdateTagNbt(BlockEntity be, UUID playerUuid, HolderLookup.Provider registries) {
        try {
            CompoundTag tag = be.getUpdateTag(registries);
            if (tag == null || tag.isEmpty()) {
                return false;
            }
            if (tag.contains("opened", Tag.TAG_BYTE)) {
                return tag.getBoolean("opened");
            }
            for (String listKey : List.of("LootrOpeners", "visualOpeners", "clientOpeners", "openers")) {
                if (tag.contains(listKey, Tag.TAG_LIST)) {
                    ListTag list = tag.getList(listKey, Tag.TAG_INT_ARRAY);
                    for (Tag element : list) {
                        if (element.getId() == Tag.TAG_INT_ARRAY && playerUuid.equals(NbtUtils.loadUUID(element))) {
                            return true;
                        }
                    }
                    ListTag strList = tag.getList(listKey, Tag.TAG_STRING);
                    String target = playerUuid.toString();
                    for (int i = 0; i < strList.size(); i++) {
                        if (target.equalsIgnoreCase(strList.getString(i))) {
                            return true;
                        }
                    }
                }
            }
        } catch (Throwable ignored) {
        }
        return false;
    }
}
