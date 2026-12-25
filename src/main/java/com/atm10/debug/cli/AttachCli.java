package com.atm10.debug.cli;

import com.sun.tools.attach.AgentInitializationException;
import com.sun.tools.attach.AgentLoadException;
import com.sun.tools.attach.AttachNotSupportedException;
import com.sun.tools.attach.VirtualMachine;
import com.sun.tools.attach.VirtualMachineDescriptor;

import java.io.File;
import java.io.IOException;
import java.net.URISyntaxException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.Locale;

/**
 * 基于标准 JDK Attach API 的命令行启动器。
 * 支持扫描运行中的 Minecraft / NeoForge 进程并热挂载 (load/on) 或热卸载 (unload/off) 调试模块。
 */
public final class AttachCli {

    private static final List<String> MC_PROCESS_KEYWORDS = List.of(
        "bootstraplauncher",
        "net.minecraft",
        "neoforge",
        "forge",
        "minecraft",
        "prismlauncher",
        "curseforge",
        "atm-10",
        "atm10",
        "all the mods"
    );

    private AttachCli() {
    }

    public static void main(String[] args) {
        if (args.length == 0 || "list".equalsIgnoreCase(args[0]) || "ps".equalsIgnoreCase(args[0])) {
            boolean showAll = args.length > 1 && "--all".equalsIgnoreCase(args[1]);
            printProcesses(showAll);
            printUsage();
            return;
        }

        String rawAction = args[0].trim().toLowerCase(Locale.ROOT);
        if ("-h".equals(rawAction) || "--help".equals(rawAction) || "help".equals(rawAction)) {
            printUsage();
            return;
        }

        String normalizedAction = normalizeAction(rawAction);
        if (normalizedAction == null) {
            System.err.println("[错误] 未知指令: " + args[0] + "（仅支持 list / load / on / unload / off）");
            printUsage();
            System.exit(1);
            return;
        }

        String targetPid = null;
        String customJarPath = null;
        for (int i = 1; i < args.length; i++) {
            if ("--jar".equalsIgnoreCase(args[i]) && i + 1 < args.length) {
                customJarPath = args[++i];
            } else if (targetPid == null && !args[i].startsWith("-")) {
                targetPid = args[i].trim();
            }
        }

        Path agentJar;
        try {
            agentJar = resolveAgentJar(customJarPath);
        } catch (Exception e) {
            System.err.println("[错误] 无法定位当前 Agent Jar 路径: " + e.getMessage());
            System.exit(1);
            return;
        }

        if (targetPid == null || targetPid.isEmpty()) {
            List<VirtualMachineDescriptor> candidates = findMinecraftProcesses();
            if (candidates.isEmpty()) {
                System.err.println("[错误] 未自动检测到运行中的 Minecraft JVM 进程，请先使用 `list --all` 查看并手动指定 PID。");
                System.exit(1);
                return;
            }
            if (candidates.size() > 1) {
                System.err.println("[提示] 检测到多个疑似 Minecraft 进程，请在命令后显式指定目标 PID：");
                for (VirtualMachineDescriptor vmd : candidates) {
                    System.err.printf("  PID %-8s | %s%n", vmd.id(), summarizeDisplayName(vmd.displayName()));
                }
                System.exit(1);
                return;
            }
            targetPid = candidates.get(0).id();
            System.out.println("[AttachCLI] 自动锁定唯一 Minecraft 进程 PID: " + targetPid);
        }

        attachAndSend(targetPid, agentJar, normalizedAction);
    }

    private static String normalizeAction(String action) {
        return switch (action) {
            case "load", "on", "attach" -> "load";
            case "unload", "off", "detach" -> "unload";
            default -> null;
        };
    }

    private static void printProcesses(boolean showAll) {
        String selfPid = String.valueOf(ProcessHandle.current().pid());
        List<VirtualMachineDescriptor> allVms = VirtualMachine.list();
        List<VirtualMachineDescriptor> mcVms = new ArrayList<>();

        for (VirtualMachineDescriptor vmd : allVms) {
            if (selfPid.equals(vmd.id())) {
                continue;
            }
            if (showAll || isLikelyMinecraftJvm(vmd)) {
                mcVms.add(vmd);
            }
        }

        System.out.println("==========================================================================");
        System.out.println(showAll
            ? "当前系统可见的全部 JVM 进程列表："
            : "检测到的 Minecraft / NeoForge JVM 进程列表（附加 --all 查看全部 JVM）：");
        System.out.println("--------------------------------------------------------------------------");
        if (mcVms.isEmpty()) {
            System.out.println("  (未找到匹配的运行中进程；若启动器隐藏了主类名，可执行 `list --all` 查看)");
        } else {
            for (VirtualMachineDescriptor vmd : mcVms) {
                String tag = isLikelyMinecraftJvm(vmd) ? "[MC/NeoForge]" : "[JVM]";
                System.out.printf("  PID %-8s %-14s %s%n",
                    vmd.id(),
                    tag,
                    summarizeDisplayName(vmd.displayName()));
            }
        }
        System.out.println("==========================================================================");
    }

    private static List<VirtualMachineDescriptor> findMinecraftProcesses() {
        String selfPid = String.valueOf(ProcessHandle.current().pid());
        List<VirtualMachineDescriptor> result = new ArrayList<>();
        for (VirtualMachineDescriptor vmd : VirtualMachine.list()) {
            if (!selfPid.equals(vmd.id()) && isLikelyMinecraftJvm(vmd)) {
                result.add(vmd);
            }
        }
        return result;
    }

    private static boolean isLikelyMinecraftJvm(VirtualMachineDescriptor vmd) {
        String display = vmd.displayName();
        if (display == null || display.isBlank()) {
            return false;
        }
        String lower = display.toLowerCase(Locale.ROOT);
        if (lower.contains("atm10-debug-agent") || lower.contains("com.atm10.debug.cli.attachcli")) {
            return false;
        }
        for (String kw : MC_PROCESS_KEYWORDS) {
            if (lower.contains(kw)) {
                return true;
            }
        }
        return false;
    }

    private static String summarizeDisplayName(String displayName) {
        if (displayName == null || displayName.isBlank()) {
            return "<unknown main class>";
        }
        String trimmed = displayName.trim();
        return trimmed.length() > 120 ? trimmed.substring(0, 117) + "..." : trimmed;
    }

    private static Path resolveAgentJar(String customJarPath) throws URISyntaxException, IOException {
        Path jarPath;
        if (customJarPath != null && !customJarPath.isBlank()) {
            jarPath = Path.of(customJarPath).toAbsolutePath().normalize();
        } else {
            File codeSource = new File(
                AttachCli.class.getProtectionDomain().getCodeSource().getLocation().toURI()
            );
            jarPath = codeSource.toPath().toAbsolutePath().normalize();
        }

        if (!Files.isRegularFile(jarPath) || !jarPath.toString().toLowerCase(Locale.ROOT).endsWith(".jar")) {
            throw new IOException("当前运行载体不是打包后的 .jar 文件 (" + jarPath + ")，请先执行 `./gradlew jar` 或使用 `--jar <path>` 指定。");
        }
        return jarPath;
    }

    private static void attachAndSend(String pid, Path agentJar, String action) {
        System.out.printf("[AttachCLI] 正在连接目标 JVM (PID=%s) ...%n", pid);
        System.out.printf("[AttachCLI] Agent Jar: %s | 指令: %s%n", agentJar, action);

        VirtualMachine vm = null;
        try {
            vm = VirtualMachine.attach(pid);
            vm.loadAgent(agentJar.toString(), action);
            System.out.printf("[AttachCLI] 指令 `%s` 已成功投递至目标进程 (PID=%s)。请查看游戏内提示或客户端 latest.log。%n", action, pid);
        } catch (AttachNotSupportedException e) {
            System.err.println("[失败] 目标 JVM 不支持 Attach（请确认运行 AttachCLI 的 JDK 用户权限/位数与游戏 Java 21 一致）: " + e.getMessage());
            System.exit(2);
        } catch (AgentLoadException | AgentInitializationException e) {
            System.err.println("[失败] Agent 加载或初始化异常（请检查游戏启动参数是否包含 `-XX:+EnableDynamicAgentLoading`）: " + e.getMessage());
            System.exit(3);
        } catch (IOException e) {
            System.err.println("[失败] 与目标 JVM 通信发生 I/O 异常: " + e.getMessage());
            System.exit(4);
        } finally {
            if (vm != null) {
                try {
                    vm.detach();
                } catch (IOException ignored) {
                }
            }
        }
    }

    private static void printUsage() {
        System.out.println("用法示例:");
        System.out.println("  java -jar atm10-debug-agent-1.0.0.jar list [--all]");
        System.out.println("  java -jar atm10-debug-agent-1.0.0.jar load [PID]     # 或 on [PID]：热挂载调试模块");
        System.out.println("  java -jar atm10-debug-agent-1.0.0.jar unload [PID]   # 或 off [PID]：恢复设置并热卸载");
    }
}
