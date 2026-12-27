package dev.wearos.communication.runtime;

import dev.wearos.communication.*;
import dev.wearos.communication.demo.LoopbackPeer;
import dev.wearos.communication.transport.SocketProtocolAdapter;
import java.lang.management.ManagementFactory;
import java.nio.charset.StandardCharsets;
import java.util.*;
import java.util.concurrent.*;

/** Repeatable JVM loopback workload, not a radio/battery benchmark. Run via :communication:runtimeSoak. */
public final class RuntimeSoak {
    public static void main(String[] args) throws Exception {
        final int cycles = 20, messagesPerCycle = 50;
        ExecutorService peers = Executors.newFixedThreadPool(6), io = Executors.newFixedThreadPool(4);
        long started = System.nanoTime();
        java.lang.management.ThreadMXBean threads = ManagementFactory.getThreadMXBean();
        threads.setThreadCpuTimeEnabled(threads.isThreadCpuTimeSupported());
        long cpuStart = cpuNanos(threads), heapStart = usedHeap();
        int baselineThreads = threads.getThreadCount(), peakThreads = baselineThreads;
        List<Double> rtts = new ArrayList<>(); int received = 0;
        LoopbackPeer peer = new LoopbackPeer(peers, "soak"); peer.start();
        try {
            CommunicationConfiguration config = new CommunicationConfiguration(CommunicationConfiguration.WireMode.VERSIONED_TCP,
                    CommunicationConfiguration.SecurityMode.INSECURE_EXPLICIT_LAN_OR_TEST,
                    CommunicationConfiguration.Delivery.BEST_EFFORT, 1200, 8, 9600);
            AdaptiveRuntime.Candidate candidate = new AdaptiveRuntime.Candidate("tcp",
                    new ProtocolAdapter.Endpoint("127.0.0.1", peer.tcpPort(), 1000), config);
            for (int cycle = 0; cycle < cycles; cycle++) {
                BlockingQueue<MessageEnvelope> echoes = new ArrayBlockingQueue<>(8);
                AdaptiveRuntime runtime = new AdaptiveRuntime(c -> new SocketProtocolAdapter(io), System::nanoTime,
                        Collections.singletonList(candidate), new CommunicationPolicy(false, true, true,
                        CommunicationConfiguration.Delivery.BEST_EFFORT), new AdaptiveRuntime.Listener() {
                    public void onStatus(AdaptiveRuntime.Status s) { }
                    public void onMessage(MessageEnvelope m) { if (!echoes.offer(m)) throw new AssertionError("echo queue overflow"); }
                    public void onError(CommunicationError e) { }
                });
                try {
                    runtime.start(); long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(3);
                    while (runtime.status().activeId == null || (runtime.status().state != AdaptiveRuntime.State.ACTIVE
                            && runtime.status().state != AdaptiveRuntime.State.DEGRADED)) {
                        if (System.nanoTime() - deadline >= 0) throw new AssertionError("start timeout " + runtime.status().reason);
                        Thread.sleep(5);
                    }
                    for (int i = 0; i < messagesPerCycle; i++) {
                        byte[] payload = String.format(Locale.ROOT, "%04d:%04d:%055d", cycle, i, i).getBytes(StandardCharsets.UTF_8);
                        long at = System.nanoTime(); CompletableFuture<CommunicationError> sent = new CompletableFuture<>();
                        runtime.send(payload, sent::complete);
                        CommunicationError error = sent.get(2, TimeUnit.SECONDS);
                        if (error != null) throw new AssertionError(error.getMessage());
                        MessageEnvelope echo = echoes.poll(2, TimeUnit.SECONDS);
                        if (echo == null || !Arrays.equals(payload, echo.getPayload())) throw new AssertionError("lost/reordered/duplicate application echo");
                        rtts.add((System.nanoTime() - at) / 1_000_000.0); received++;
                        peakThreads = Math.max(peakThreads, threads.getThreadCount());
                        Thread.sleep(10);
                    }
                    if (runtime.status().handovers != 0) throw new AssertionError("single route switched");
                } finally { runtime.close(); if (!runtime.awaitTermination(3, TimeUnit.SECONDS)) throw new AssertionError("runtime leak"); }
            }
        } finally { peer.close(); peers.shutdownNow(); io.shutdownNow(); peers.awaitTermination(3, TimeUnit.SECONDS); io.awaitTermination(3, TimeUnit.SECONDS); }
        Thread.sleep(100);
        int runtimeThreads = 0;
        for (Thread thread : Thread.getAllStackTraces().keySet()) if (thread.isAlive() && thread.getName().startsWith("adaptive-runtime-")) runtimeThreads++;
        if (runtimeThreads != 0) throw new AssertionError("remaining runtime threads=" + runtimeThreads);
        double seconds = (System.nanoTime() - started) / 1e9;
        Collections.sort(rtts);
        System.out.printf(Locale.ROOT, "SOAK os=%s arch=%s java=%s cycles=%d messages=%d durationSec=%.3f throughputMsgSec=%.2f goodputPayloadBytesSec=%.2f rttP50Ms=%.3f rttP95Ms=%.3f rttP99Ms=%.3f loss=0 duplicates=0 baselineThreads=%d peakThreads=%d finalThreads=%d runtimeThreadsAfterClose=%d heapStartBytes=%d heapEndBytes=%d observedLiveThreadCpuDeltaMs=%.3f%n",
                System.getProperty("os.name"), System.getProperty("os.arch"), System.getProperty("java.version"), cycles, received,
                seconds, received / seconds, received * 65.0 / seconds, percentile(rtts, .5), percentile(rtts, .95), percentile(rtts, .99),
                baselineThreads, peakThreads, threads.getThreadCount(), runtimeThreads, heapStart, usedHeap(), (cpuNanos(threads) - cpuStart) / 1e6);
        System.out.println("Limits: paced echo goodput includes startup/cleanup; live-thread CPU excludes terminated threads; heap is an unforced-GC snapshot; no radio/battery claims. Runtime callback admission<=128, adapter pending sends<=8/9600B, echo queue<=8 by configuration; occupancy not instrumented.");
    }
    private static long usedHeap() { return Runtime.getRuntime().totalMemory() - Runtime.getRuntime().freeMemory(); }
    private static long cpuNanos(java.lang.management.ThreadMXBean bean) {
        if (!bean.isThreadCpuTimeSupported()) return 0;
        long total = 0; for (long id : bean.getAllThreadIds()) total += Math.max(0, bean.getThreadCpuTime(id)); return total;
    }
    private static double percentile(List<Double> values, double p) { return values.get((int) Math.ceil(values.size() * p) - 1); }
}
