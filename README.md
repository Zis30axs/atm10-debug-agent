# ATM10 Hot-Attach Debug & Builder Utility (Minecraft 1.21.1 / NeoForge 21.1.x)

基于标准 **Java 21 `jdk.attach` + `java.instrument`** 构建的单人 Minecraft 1.21.1（NeoForge 21.1.x / All The Mods 10）运行时热挂载调试与建造辅助工具。

## 架构特点

- **零字节码注入**：不使用 ASM、ByteBuddy 或 `ClassFileTransformer`（`Can-Retransform-Classes: false`），与整合包内的 Sodium、Iris、Mixin 完全零冲突。
- **隔离类加载与完整热卸载**：通过 `Instrumentation.getAllLoadedClasses()` 获取 `net.minecraft.client.Minecraft` 所在的 NeoForge `ModuleClassLoader`，派生自优先（Child-First）的 `IsolatedModuleClassLoader` 加载 `com.atm10.debug.runtime.*` 功能模块；卸载时在客户端主线程注销全部 `NeoForge.EVENT_BUS` 监听器、恢复相机实体与 `gamma` 原始值并关闭 `URLClassLoader`。
- **单 Jar 双入口，零外部依赖混入**：同时具备 `Main-Class`（Attach CLI 启动器）与 `Agent-Class`（JVM Agent 入口），不包含任何 Minecraft 或 NeoForge 类文件。

## 1. 整合包 Java 21 启动参数要求

Java 21 默认对运行时动态挂载 Agent 给出警告（未来版本限制动态加载），建议在启动器（Prism Launcher / CurseForge / HMCL / PCL2）的 **JVM 额外参数** 中加入：

```text
-XX:+EnableDynamicAgentLoading
```

> 注意：若启动器勾选了 `-XX:+DisableAttachMechanism`，请将其移除，否则外部进程无法通过 `VirtualMachine.attach` 连接目标 JVM。

## 2. 编译打包命令

使用 Java 21 环境在工程根目录执行：

```bash
# Linux / macOS
gradle jar
# 若已生成 Gradle Wrapper：
./gradlew jar

# Windows PowerShell / CMD
.\gradlew.bat jar
```

构建产物位于：

```text
build/libs/atm10-debug-agent-1.0.0.jar
```

## 3. Attach CLI 运行示例

请确保运行 CLI 的 `java` 版本与启动 ATM10 的 **Java 21** 及系统用户权限一致：

```bash
# 1) 扫描并列出运行中的 Minecraft / NeoForge JVM 进程 PID
java -jar build/libs/atm10-debug-agent-1.0.0.jar list
# 若自定义启动器隐藏了主类名，可列出全部 JVM 进程：
java -jar build/libs/atm10-debug-agent-1.0.0.jar list --all

# 2) 热挂载调试模块（若仅有一个 MC 进程可省略 PID 自动识别；支持 load 或 on）
java -jar build/libs/atm10-debug-agent-1.0.0.jar load <PID>
java -jar build/libs/atm10-debug-agent-1.0.0.jar on

# 3) 命令行远程恢复客户端设置并热卸载（支持 unload 或 off，也可在游戏内面板一键热卸载）
java -jar build/libs/atm10-debug-agent-1.0.0.jar unload <PID>
java -jar build/libs/atm10-debug-agent-1.0.0.jar off
```

## 4. 游戏内功能说明

- **打开配置面板**：热挂载成功后，在无打开菜单界面（`mc.screen == null`）时按 **`Right Shift`** 打开「ATM10 开发调试与建造辅助面板」。
- **BlockEntity 线框高亮（默认开启）**：仅遍历当前观察中心（支持跟随 FreeCam 相机位置）周围 **6 区块**已加载的 `LevelChunk.getBlockEntities()`：
  - `BrushableBlockEntity` 及路径含 `suspicious` 的考古方块（含 `allthemodium:suspicious_clay`、`allthemodium:suspicious_soul_sand` 与原版可疑沙子/砂砾）：**亮洋红色线框**。
  - `lootr:*` 战利品容器：反射缓存 `MethodHandle` 读取当前玩家开启状态，**未开启显示亮金色**，**当前玩家已开启切换为低饱和青灰色**。
- **渲染亮度临时覆盖（Gamma 16.0）**：反射写入 `options.gamma()` 的 `OptionInstance.value`，关闭或热卸载时自动恢复原值，不污染 `options.txt`。
- **自动桥接建造辅助（Auto-Bridge）**：检测脚下 `y - 0.5` 可替换方块，自动从快捷栏（0–8 格）挑选完整实心非重力方块寻找 6 向实心支撑面放置，并通过 `ServerboundSetCarriedItemPacket` 与单人内置服务端严格同步槽位。
- **自由视角（FreeCam / 快捷键 `F6`）**：
  - 支持在配置面板开关或游戏内直接按 **`F6`** 快捷进出自由相机模式，鼠标滚轮无级调节飞行速度倍率（`0.10x` ~ `5.00x`）。
  - 纯 NeoForge 事件总线实现（零 Mixin / 零字节码修改）：创建不加入世界实体表的客户端 `FreeCameraEntity` 并关闭 `Minecraft#smartCull` 遮挡剔除；通过 `RenderFrameEvent` + `ClientTickEvent.Pre` 捕获高帧率鼠标增量并锁死本体朝向发包，配合 `MovementInputUpdateEvent`、`RenderHandEvent` 与 `InteractionKeyMappingTriggered` 冻结本体移动并屏蔽误触挖方块。

## 5. 参考致谢与开源协议 (Credits & License)

- **FreeCam 设计参考与来源标注**：`FreeCameraEntity` 与 `FreeCamModule` 的虚拟相机实体模型（`Minecraft#setCameraEntity`、三维平滑加减速飞行阻尼及 `smartCull` 遮挡剔除控制）参考自 Masa 的开源模组 **[Tweakeroo](https://github.com/maruohon/tweakeroo)**（`fi.dy.masa.tweakeroo.util.CameraEntity`，LGPL-3.0）及其 NeoForge 1.21.1 移植分支 **[Tweakeroo-Forge](https://github.com/ThinkingStudios/Tweakeroo-Forge)**（LGPL-3.0），并在不注入任何字节码的前提下基于 NeoForge 事件总线重新实现。
- **开源协议**：本项目基于 **GNU General Public License v3.0 (GPL-3.0)** 开源（与 LGPL-3.0 兼容），详见根目录 `LICENSE` 文件。
