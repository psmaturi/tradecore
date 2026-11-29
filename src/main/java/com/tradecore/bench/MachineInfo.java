package com.tradecore.bench;

import java.lang.management.ManagementFactory;
import java.util.Locale;

/** CPU / JVM description to print next to every benchmark result. */
public final class MachineInfo {

    private MachineInfo() {
    }

    public static String describe() {
        String cpu = System.getenv().getOrDefault("PROCESSOR_IDENTIFIER", System.getProperty("os.arch"));
        long maxHeapMb = Runtime.getRuntime().maxMemory() / (1024 * 1024);
        String gc = ManagementFactory.getGarbageCollectorMXBeans().stream()
                .map(b -> b.getName()).reduce((a, b) -> a + "/" + b).orElse("?");
        return String.format(Locale.ROOT, "%s, %d logical cores, %s %s, Java %s, heap %d MB, GC %s",
                cpu, Runtime.getRuntime().availableProcessors(),
                System.getProperty("os.name"), System.getProperty("os.version"),
                System.getProperty("java.version"), maxHeapMb, gc);
    }
}
