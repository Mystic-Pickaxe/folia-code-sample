package me.mysticpickaxe.folia.lag;

import java.lang.management.GarbageCollectorMXBean;
import java.lang.management.ManagementFactory;
import java.lang.management.MemoryMXBean;
import java.lang.management.MemoryUsage;
import java.lang.management.ThreadMXBean;
import java.util.List;

final class LagSystemSignals {
    private static final List<GarbageCollectorMXBean> COLLECTORS =
            ManagementFactory.getGarbageCollectorMXBeans();
    private static final MemoryMXBean MEMORY = ManagementFactory.getMemoryMXBean();
    private static final ThreadMXBean THREADS = ManagementFactory.getThreadMXBean();
    private static final com.sun.management.OperatingSystemMXBean CPU =
            ManagementFactory.getOperatingSystemMXBean()
                    instanceof com.sun.management.OperatingSystemMXBean bean ? bean : null;

    private LagSystemSignals() {}

    // mainThreadId is -1 on folia
    static Snapshot capture(long mainThreadId) {
        long collectionMillis = 0;
        for (GarbageCollectorMXBean collector : COLLECTORS) {
            long time = collector.getCollectionTime();
            if (time > 0) collectionMillis += time;
        }
        MemoryUsage heap = MEMORY.getHeapMemoryUsage();
        return new Snapshot(System.nanoTime(), collectionMillis, heap.getUsed(), heap.getMax(),
                CPU == null ? -1 : CPU.getProcessCpuTime(), mainThreadCpu(mainThreadId));
    }

    private static long mainThreadCpu(long threadId) {
        if (threadId < 0) return -1;
        try {
            if (!THREADS.isThreadCpuTimeSupported() || !THREADS.isThreadCpuTimeEnabled()) return -1;
            return THREADS.getThreadCpuTime(threadId);
        } catch (UnsupportedOperationException | SecurityException exception) {
            return -1;
        }
    }

    static Evidence evaluate(Snapshot start, Snapshot end) {
        long elapsedNanos = Math.max(1, end.nanoTime() - start.nanoTime());
        long elapsedMillis = Math.max(1, elapsedNanos / 1_000_000);
        long gcMillis = Math.max(0, end.collectionMillis() - start.collectionMillis());
        double gcFraction = (double) gcMillis / elapsedMillis;
        double heapFraction = end.heapMax() > 0 ? (double) end.heapUsed() / end.heapMax() : -1;
        double cpuFraction = start.processCpuNanos() >= 0 && end.processCpuNanos() >= start.processCpuNanos()
                ? (double) (end.processCpuNanos() - start.processCpuNanos())
                    / elapsedNanos
                    / Math.max(1, Runtime.getRuntime().availableProcessors()) : -1;
        // low tps but the main thread is mostly idle = it's stuck waiting on something
        double mainFraction = start.mainThreadCpuNanos() >= 0 && end.mainThreadCpuNanos() >= start.mainThreadCpuNanos()
                ? Math.min(1, (double) (end.mainThreadCpuNanos() - start.mainThreadCpuNanos()) / elapsedNanos)
                : -1;
        return new Evidence(gcMillis, gcFraction, heapFraction,
                gcMillis >= 250 && gcFraction >= 0.10,
                heapFraction >= 0.85, cpuFraction, cpuFraction >= 0.85,
                mainFraction, mainFraction >= 0 && mainFraction < 0.5);
    }

    record Snapshot(long nanoTime, long collectionMillis, long heapUsed, long heapMax,
                    long processCpuNanos, long mainThreadCpuNanos) {}
    record Evidence(long gcMillis, double gcFraction, double heapFraction,
                    boolean gcPressure, boolean heapPressure, double cpuFraction,
                    boolean cpuPressure, double mainThreadFraction, boolean mainThreadWaiting) {}
}
