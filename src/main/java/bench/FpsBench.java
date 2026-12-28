package bench;

import java.io.IOException;
import java.lang.management.GarbageCollectorMXBean;
import java.lang.management.ManagementFactory;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;
import java.util.Locale;

import com.mojang.blaze3d.systems.RenderSystem;
import com.sun.management.OperatingSystemMXBean;

import net.fabricmc.api.ClientModInitializer;
import net.fabricmc.fabric.api.client.event.lifecycle.v1.ClientTickEvents;
import net.fabricmc.fabric.api.client.rendering.v1.hud.HudElementRegistry;
import net.fabricmc.fabric.api.client.rendering.v1.level.LevelRenderEvents;
import net.fabricmc.loader.api.FabricLoader;
import net.minecraft.client.Minecraft;
import net.minecraft.client.gui.GuiGraphicsExtractor;
import net.minecraft.client.gui.components.Button;
import net.minecraft.client.gui.screens.Screen;
import net.minecraft.client.gui.screens.TitleScreen;
import net.minecraft.client.multiplayer.ClientLevel;
import net.minecraft.network.chat.Component;
import net.minecraft.resources.Identifier;

public class FpsBench implements ClientModInitializer {
    private static final long WARMUP = 30_000_000_000L;
    private static final long RECORD = 60_000_000_000L;

    private final long[] frames = new long[1_000_000];
    private final OperatingSystemMXBean os = (OperatingSystemMXBean) ManagementFactory.getOperatingSystemMXBean();
    private Object world;
    private int count, ticks, chunks, samples;
    private long last, elapsed, joined, chunksChanged, gcCount, gcTime, uptime;
    private double cpu, cpuPeak, systemCpu, heap, heapPeak;
    private boolean done, lostFocus, recording;

    @Override
    public void onInitializeClient() {
        HudElementRegistry.addLast(Identifier.fromNamespaceAndPath("fpsbench", "overlay"), this::hud);
        LevelRenderEvents.END_MAIN.register(context -> frame());
        ClientTickEvents.END_CLIENT_TICK.register(this::tick);
    }

    private void reset(Object level) {
        world = level;
        count = ticks = chunks = samples = 0;
        elapsed = gcCount = gcTime = 0;
        cpu = cpuPeak = systemCpu = heap = heapPeak = 0;
        done = lostFocus = recording = false;
        last = joined = chunksChanged = System.nanoTime();
        uptime = ManagementFactory.getRuntimeMXBean().getUptime();
    }

    private void frame() {
        Minecraft mc = Minecraft.getInstance();
        if (mc.level != world) reset(mc.level);
        long now = System.nanoTime();
        long frame = now - last;
        last = now;
        if (done || mc.isPaused()) return;
        elapsed += frame;
        if (elapsed > WARMUP && count < frames.length) frames[count++] = frame;
        if (elapsed >= WARMUP + RECORD && count > 0) done = true;
    }

    private void tick(Minecraft mc) {
        if (mc.level == null) {
            world = null;
            return;
        }
        if (mc.level != world) reset(mc.level);

        int loaded = mc.level.getChunkSource().getLoadedChunksCount();
        if (loaded != chunks) {
            chunks = loaded;
            chunksChanged = System.nanoTime();
        }

        if (elapsed > WARMUP) {
            if (!recording) {
                recording = true;
                gcCount = -gc(true);
                gcTime = -gc(false);
                os.getProcessCpuLoad(); // the first reading starts the interval
                os.getCpuLoad();
            }
            if (!mc.isWindowActive()) lostFocus = true;
            if (++ticks % 20 == 0) {
                double process = Math.max(0, os.getProcessCpuLoad()) * 100;
                double used = (Runtime.getRuntime().totalMemory() - Runtime.getRuntime().freeMemory()) / 1048576.0;
                cpu += process;
                cpuPeak = Math.max(cpuPeak, process);
                systemCpu += Math.max(0, os.getCpuLoad()) * 100;
                heap += used;
                heapPeak = Math.max(heapPeak, used);
                samples++;
            }
        }

        if (done && count > 0) {
            List<String> report = report(mc);
            double[] graph = graph();
            count = 0;
            save(report);
            mc.disconnectFromWorld(ClientLevel.DEFAULT_QUIT_MESSAGE);
            mc.gui.setScreen(new Results(report, graph));
        }
    }

    private static long gc(boolean number) {
        long total = 0;
        for (GarbageCollectorMXBean bean : ManagementFactory.getGarbageCollectorMXBeans()) {
            total += Math.max(0, number ? bean.getCollectionCount() : bean.getCollectionTime());
        }
        return total;
    }

    private static void add(List<String> list, String format, Object... values) {
        list.add(String.format(Locale.ROOT, format, values));
    }

    // Average FPS across the n slowest frames
    private static double slowest(long[] sorted, int n) {
        long total = 0;
        for (int i = sorted.length - n; i < sorted.length; i++) total += sorted[i];
        return n * 1e9 / total;
    }

    // Average FPS for each second of the recording
    private double[] graph() {
        List<Double> seconds = new ArrayList<>();
        long time = 0;
        int n = 0;
        for (int i = 0; i < count; i++) {
            time += frames[i];
            n++;
            if (time >= 1_000_000_000L) {
                seconds.add(n * 1e9 / time);
                time = 0;
                n = 0;
            }
        }
        return seconds.stream().mapToDouble(Double::doubleValue).toArray();
    }

    private List<String> report(Minecraft mc) {
        long[] sorted = Arrays.copyOf(frames, count);
        Arrays.sort(sorted);
        long total = 0;
        int slow = 0, verySlow = 0;
        for (long f : sorted) {
            total += f;
            if (f > 50_000_000L) slow++;
            if (f > 100_000_000L) verySlow++;
        }
        int n = Math.max(1, samples);
        Runtime run = Runtime.getRuntime();
        List<String> r = new ArrayList<>();

        r.add("== FPS ==");
        add(r, "Average: %.1f", count * 1e9 / total);
        add(r, "Median: %.1f", 1e9 / sorted[count / 2]);
        add(r, "1%% low: %.1f", slowest(sorted, Math.max(1, count / 100)));
        add(r, "0.1%% low: %.1f", slowest(sorted, Math.max(1, count / 1000)));
        add(r, "Fastest / slowest frame: %.0f / %.1f FPS", 1e9 / sorted[0], 1e9 / sorted[count - 1]);
        add(r, "Frame time avg / 99th / worst: %.2f / %.2f / %.2f ms",
                total / 1e6 / count, sorted[(int) ((count - 1) * 0.99)] / 1e6, sorted[count - 1] / 1e6);
        add(r, "Frames: %d, over 50 ms: %d, over 100 ms: %d", count, slow, verySlow);
        if (lostFocus) r.add("WARNING: window lost focus, FPS may be limited");

        r.add("== CPU, memory, loading ==");
        add(r, "Game CPU avg / peak: %.1f%% / %.1f%%", cpu / n, cpuPeak);
        add(r, "Whole system CPU avg: %.1f%%", systemCpu / n);
        add(r, "CPU threads: %d (%s)", run.availableProcessors(),
                System.getenv().getOrDefault("PROCESSOR_IDENTIFIER", System.getProperty("os.arch")));
        add(r, "Java heap avg / peak: %.0f / %.0f MB", heap / n, heapPeak);
        add(r, "RAM given to game: %d MB", run.maxMemory() / 1048576);
        add(r, "PC RAM total / free: %d / %d MB", os.getTotalMemorySize() / 1048576, os.getFreeMemorySize() / 1048576);
        add(r, "Garbage collections: %d, taking %d ms", gcCount + gc(true), gcTime + gc(false));
        add(r, "Java threads: %d", ManagementFactory.getThreadMXBean().getThreadCount());
        add(r, "Chunk loading time: %.1f s%s", (chunksChanged - joined) / 1e9,
                System.nanoTime() - chunksChanged < 5_000_000_000L ? " (still loading)" : "");
        add(r, "Chunks loaded: %d", chunks);
        add(r, "Game open before joining world: %.1f s (includes menu time)", uptime / 1000.0);

        r.add("== Graphics ==");
        add(r, "Backend: %s", RenderSystem.getDevice().getDeviceInfo().backendName());
        Object info = RenderSystem.getDevice().getDeviceInfo();
        if (info.getClass().isRecord()) {
            for (var part : info.getClass().getRecordComponents()) {
                try {
                    String value = String.valueOf(part.getAccessor().invoke(info));
                    if (value.length() < 90) r.add(part.getName() + ": " + value);
                } catch (ReflectiveOperationException | RuntimeException e) {
                    r.add(part.getName() + ": unavailable");
                }
            }
        }
        add(r, "Window: %d x %d", mc.getWindow().getWidth(), mc.getWindow().getHeight());
        add(r, "Test position: %s", mc.player.blockPosition().toShortString());

        r.add("== System and launcher ==");
        add(r, "Launcher: %s %s", System.getProperty("minecraft.launcher.brand", "unknown"),
                System.getProperty("minecraft.launcher.version", ""));
        add(r, "OS: %s %s", System.getProperty("os.name"), System.getProperty("os.version"));
        add(r, "Java: %s (%s)", System.getProperty("java.version"), System.getProperty("java.vendor"));
        for (String arg : ManagementFactory.getRuntimeMXBean().getInputArguments()) {
            if (arg.startsWith("-X")) r.add("JVM: " + arg);
        }

        r.add("== Mods ==");
        FabricLoader.getInstance().getAllMods().stream()
                .map(m -> m.getMetadata().getId() + " " + m.getMetadata().getVersion().getFriendlyString())
                .sorted().forEach(r::add);

        r.add("== Game settings (options.txt) ==");
        try {
            for (String line : Files.readAllLines(FabricLoader.getInstance().getGameDir().resolve("options.txt"))) {
                if (!line.startsWith("key_") && !line.startsWith("soundCategory") && !line.startsWith("lastServer")) {
                    r.add(line);
                }
            }
        } catch (IOException e) {
            r.add("Could not read options.txt");
        }
        return r;
    }

    private static void save(List<String> report) {
        Path file = FabricLoader.getInstance().getGameDir().resolve("fps-report-" + System.currentTimeMillis() + ".txt");
        try {
            Files.write(file, report);
            report.add(0, "Saved as " + file.getFileName());
        } catch (IOException e) {
            report.add(0, "Could not save the report file");
        }
    }

    private void hud(GuiGraphicsExtractor graphics) {
        if (done) return;
        Minecraft mc = Minecraft.getInstance();
        String text = elapsed < WARMUP ? "Warming up: " + (WARMUP - elapsed) / 1_000_000_000L + "s"
                : "Recording: " + (WARMUP + RECORD - elapsed) / 1_000_000_000L + "s";
        graphics.fill(2, 2, 8 + mc.font.width(text), 16, 0xAA000000);
        graphics.text(mc.font, text, 5, 5, 0xFFFFFFFF);
    }

    private static class Results extends Screen {
        private final List<String> lines;
        private final double[] graph;
        private int page;

        Results(List<String> lines, double[] graph) {
            super(Component.literal("Benchmark results"));
            this.lines = lines;
            this.graph = graph;
        }

        private int rows() {
            return Math.max(1, (height - 110) / 10);
        }

        private int pages() {
            return 1 + (lines.size() - 1) / rows();
        }

        @Override
        protected void init() {
            button("< Back", 0, () -> page = (page + pages() - 1) % pages());
            button("Next >", 1, () -> page = (page + 1) % pages());
            button("Copy all", 2, () -> minecraft.keyboardHandler.setClipboard(String.join("\n", lines)));
            button("Done", 3, () -> minecraft.gui.setScreen(new TitleScreen()));
        }

        private void button(String label, int slot, Runnable action) {
            addRenderableWidget(Button.builder(Component.literal(label), b -> action.run())
                    .bounds(width / 2 - 154 + slot * 78, height - 26, 74, 20).build());
        }

        @Override
        public void extractRenderState(GuiGraphicsExtractor g, int mouseX, int mouseY, float delta) {
            super.extractRenderState(g, mouseX, mouseY, delta);
            page = Math.min(page, pages() - 1);
            g.text(font, "Benchmark results, page " + (page + 1) + " of " + pages(), 20, 8, 0xFFFFFF55);

            double max = 1;
            for (double fps : graph) max = Math.max(max, fps);
            g.text(font, "FPS each second (top = " + Math.round(max) + ")", 20, 20, 0xFFAAAAAA);
            for (int i = 0; i < graph.length; i++) {
                int x = 20 + i * (width - 40) / graph.length;
                g.fill(x, 70 - (int) (graph[i] / max * 38), x + Math.max(1, (width - 40) / graph.length - 1), 70, 0xFF55FF55);
            }

            int from = page * rows();
            for (int i = from; i < Math.min(lines.size(), from + rows()); i++) {
                g.text(font, lines.get(i), 20, 78 + (i - from) * 10, 0xFFFFFFFF);
            }
        }
    }
}

