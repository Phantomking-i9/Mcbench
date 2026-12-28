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
import net.minecraft.client.InactivityFpsLimit;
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
    private final List<Double> cpuLog = new ArrayList<>(), ramLog = new ArrayList<>();
    private InactivityFpsLimit oldLimit;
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
        cpuLog.clear();
        ramLog.clear();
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
            restoreLimit(mc);
            world = null;
            return;
        }
        if (mc.level != world) reset(mc.level);

        // Stop the idle (AFK) limiter from lowering FPS during the hands-off test
        if (!done && oldLimit == null) {
            oldLimit = mc.options.inactivityFpsLimit().get();
            mc.options.inactivityFpsLimit().set(InactivityFpsLimit.MINIMIZED);
        }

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
                cpuLog.add(process);
                ramLog.add(used);
            }
        }

        if (done && count > 0) {
            List<String> report = report(mc);
            double[] fps = graph();
            double[] spread = spread();
            double[] cpuGraph = cpuLog.stream().mapToDouble(Double::doubleValue).toArray();
            double[] ramGraph = ramLog.stream().mapToDouble(Double::doubleValue).toArray();
            restoreLimit(mc);
            count = 0;
            save(report);
            mc.disconnectFromWorld(ClientLevel.DEFAULT_QUIT_MESSAGE);
            mc.gui.setScreen(new Results(report, fps, cpuGraph, ramGraph, spread));
        }
    }

    private void restoreLimit(Minecraft mc) {
        if (oldLimit != null) {
            mc.options.inactivityFpsLimit().set(oldLimit);
            oldLimit = null;
        }
    }

    // How many frames fall in each FPS range: under 30, 60, 120, 240, 480, and above
    private double[] spread() {
        double[] buckets = new double[6];
        for (int i = 0; i < count; i++) {
            double fps = 1e9 / frames[i];
            int b = 0;
            while (b < 5 && fps >= 30 << b) b++;
            buckets[b]++;
        }
        return buckets;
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
            if (arg.startsWith("-X") && !arg.contains("\\") && !arg.contains("/")) r.add("JVM: " + arg);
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
        private static final String[] TABS = {"Overview", "Graphs", "Details", "Graphics", "System", "Mods", "Settings"};
        private static final String[] SECTIONS = {"", "", "FPS|CPU", "Graphics", "System", "Mods", "Game settings"};
        private static final int GREEN = 0xFF4ADE80, BLUE = 0xFF60A5FA, ORANGE = 0xFFFB923C,
                PINK = 0xFFF472B6, YELLOW = 0xFFFACC15, GREY = 0xFF9CA3AF, WHITE = 0xFFFFFFFF;
        // 7x7 pixel icons: lightning, chip, memory, clock, warning, chart
        private static final String[][] ICONS = {
                {"...##..", "..##...", ".##....", "#####..", "...##..", "..##...", ".##...."},
                {".#.#.#.", "#######", ".#...#.", "##.#.##", ".#...#.", "#######", ".#.#.#."},
                {".......", "#######", "#.#.#.#", "#.#.#.#", "#######", ".#.#.#.", "......."},
                {"..###..", ".#.#.#.", "#..#..#", "#..##.#", "#.....#", ".#...#.", "..###.."},
                {"...#...", "..###..", "..#.#..", ".##.##.", ".##.##.", "###.###", "#######"},
                {"......#", "....#.#", "....#.#", "..#.#.#", "..#.#.#", "#.#.#.#", "#######"}};

        private final List<String> lines;
        private final double[] fps, cpu, ram, spread;
        private int tab, page;

        Results(List<String> lines, double[] fps, double[] cpu, double[] ram, double[] spread) {
            super(Component.literal("Benchmark results"));
            this.lines = lines;
            this.fps = fps;
            this.cpu = cpu;
            this.ram = ram;
            this.spread = spread;
        }

        @Override
        protected void init() {
            int w = (width - 16) / TABS.length;
            for (int i = 0; i < TABS.length; i++) {
                int index = i;
                button(TABS[i], 8 + i * w, 22, w - 2, () -> { tab = index; page = 0; });
            }
            int x = width / 2 - 154;
            button("< Back", x, height - 24, 74, () -> page = Math.max(0, page - 1));
            button("Next >", x + 78, height - 24, 74, () -> page++);
            button("Copy all", x + 156, height - 24, 74, () -> minecraft.keyboardHandler.setClipboard(String.join("\n", lines)));
            button("Done", x + 234, height - 24, 74, () -> minecraft.gui.setScreen(new TitleScreen()));
        }

        private void button(String label, int x, int y, int w, Runnable action) {
            addRenderableWidget(Button.builder(Component.literal(label), b -> action.run()).bounds(x, y, w, 18).build());
        }

        private String value(String key) {
            for (String line : lines) {
                if (line.startsWith(key + ": ")) return line.substring(key.length() + 2);
            }
            return "?";
        }

        private void icon(GuiGraphicsExtractor g, int id, int x, int y, int color) {
            for (int row = 0; row < 7; row++) {
                for (int col = 0; col < 7; col++) {
                    if (ICONS[id][row].charAt(col) == '#') g.fill(x + col, y + row, x + col + 1, y + row + 1, color);
                }
            }
        }

        private void card(GuiGraphicsExtractor g, int x, int y, int w, int h, int icon, String title, String value, int color) {
            g.fill(x, y, x + w, y + h, 0xFF1F2233);
            g.fill(x, y, x + 2, y + h, color);
            icon(g, icon, x + 7, y + 6, color);
            g.text(font, title, x + 18, y + 6, GREY);
            float scale = Math.min(2f, (w - 14f) / Math.max(1, font.width(value)));
            g.pose().pushMatrix();
            g.pose().translate(x + 7, y + 20);
            g.pose().scale(scale, scale);
            g.text(font, value, 0, 0, WHITE);
            g.pose().popMatrix();
        }

        private void chart(GuiGraphicsExtractor g, int x, int y, int w, int h, String title, double[] data, int color) {
            g.fill(x, y, x + w, y + h, 0xFF1F2233);
            double max = 1, sum = 0;
            for (double d : data) {
                max = Math.max(max, d);
                sum += d;
            }
            g.text(font, title, x + 5, y + 4, color);
            String info = "avg " + Math.round(sum / Math.max(1, data.length)) + "  max " + Math.round(max);
            g.text(font, info, x + w - 5 - font.width(info), y + 4, GREY);
            int top = y + 16, bottom = y + h - 4;
            for (int i = 1; i < 4; i++) {
                int line = bottom - (bottom - top) * i / 4;
                g.fill(x + 5, line, x + w - 5, line + 1, 0x22FFFFFF);
            }
            for (int i = 0; i < data.length; i++) {
                int left = x + 5 + i * (w - 10) / data.length;
                int right = x + 5 + (i + 1) * (w - 10) / data.length;
                int tall = Math.max(1, (int) (data[i] / max * (bottom - top)));
                g.fill(left, bottom - tall, Math.max(left + 1, right - 1), bottom, color);
            }
        }

        @Override
        public void extractRenderState(GuiGraphicsExtractor g) {
            g.fill(0, 0, width, height, 0xF0111320);
            icon(g, 5, 10, 8, GREEN);
            g.text(font, "FPS Bench results: " + TABS[tab], 22, 8, WHITE);

            int top = 46, room = height - top - 30, w = width - 16;
            if (tab == 0) {
                int cw = w / 4, ch = Math.min(44, room / 4);
                card(g, 8, top, cw - 4, ch, 0, "Average", value("Average"), GREEN);
                card(g, 8 + cw, top, cw - 4, ch, 0, "Median", value("Median"), BLUE);
                card(g, 8 + cw * 2, top, cw - 4, ch, 4, "1% low", value("1% low"), YELLOW);
                card(g, 8 + cw * 3, top, cw - 4, ch, 4, "0.1% low", value("0.1% low"), ORANGE);
                int y = top + ch + 4;
                card(g, 8, y, cw - 4, ch, 1, "CPU avg/peak", value("Game CPU avg / peak"), PINK);
                card(g, 8 + cw, y, cw - 4, ch, 2, "Heap avg/peak", value("Java heap avg / peak"), BLUE);
                card(g, 8 + cw * 2, y, cw - 4, ch, 3, "Chunks", value("Chunk loading time"), GREEN);
                card(g, 8 + cw * 3, y, cw - 4, ch, 2, "RAM given", value("RAM given to game"), YELLOW);
                y += ch + 4;
                chart(g, 8, y, w - 4, height - 30 - y, "FPS each second", fps, GREEN);
            } else if (tab == 1) {
                int half = w / 2, h = room / 2;
                chart(g, 8, top, half - 4, h - 4, "FPS", fps, GREEN);
                chart(g, 8 + half, top, half - 4, h - 4, "CPU %", cpu, PINK);
                chart(g, 8, top + h, half - 4, h - 4, "Heap MB", ram, BLUE);
                chart(g, 8 + half, top + h, half - 4, h - 4, "Frames by FPS", spread, ORANGE);
                g.text(font, "<30  <60  <120  <240  <480  480+", 8 + half + 5, top + h + 16, GREY);
            } else {
                list(g, top, room);
            }
            super.extractRenderState(g);
        }

        private void list(GuiGraphicsExtractor g, int top, int room) {
            List<String> shown = new ArrayList<>();
            boolean inside = false;
            for (String line : lines) {
                if (line.startsWith("==")) inside = line.substring(3).matches("(" + SECTIONS[tab] + ").*");
                if (inside) shown.add(line);
            }
            int rows = Math.max(1, room / 12);
            int pages = 1 + Math.max(0, shown.size() - 1) / rows;
            page = Math.min(page, pages - 1);
            for (int i = page * rows; i < Math.min(shown.size(), (page + 1) * rows); i++) {
                String line = shown.get(i);
                int y = top + (i - page * rows) * 12;
                if (i % 2 == 0) g.fill(8, y - 2, width - 8, y + 10, 0xFF1F2233);
                int split = line.indexOf(':');
                if (line.startsWith("==")) {
                    g.text(font, line.replace("=", "").trim(), 14, y, YELLOW);
                } else if (split > 0) {
                    String key = line.substring(0, split + 1);
                    g.text(font, key, 14, y, BLUE);
                    g.text(font, line.substring(split + 1), 14 + font.width(key), y, WHITE);
                } else {
                    g.text(font, line, 14, y, WHITE);
                }
            }
            String label = (page + 1) + " / " + pages;
            g.text(font, label, width - 10 - font.width(label), 8, GREY);
        }
    }
}

