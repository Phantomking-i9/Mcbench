package bench;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardOpenOption;
import java.time.LocalDateTime;
import java.util.Arrays;
import java.util.Locale;

import net.fabricmc.api.ClientModInitializer;
import net.fabricmc.fabric.api.client.rendering.v1.hud.HudElementRegistry;
import net.fabricmc.loader.api.FabricLoader;
import net.minecraft.client.DeltaTracker;
import net.minecraft.client.Minecraft;
import net.minecraft.client.gui.GuiGraphicsExtractor;
import net.minecraft.resources.Identifier;

public class FpsBench implements ClientModInitializer {
    private static final long WARMUP = 30_000_000_000L;
    private static final long RECORD = 60_000_000_000L;

    private final long[] frames = new long[1_000_000];
    private int count;
    private long last, elapsed;
    private Object world;
    private String result;

    @Override
    public void onInitializeClient() {
        HudElementRegistry.addLast(Identifier.fromNamespaceAndPath("fpsbench", "overlay"), this::draw);
    }

    private void draw(GuiGraphicsExtractor graphics, DeltaTracker delta) {
        Minecraft mc = Minecraft.getInstance();
        long now = System.nanoTime();

        // Joining a world restarts the test
        if (mc.level != world) {
            world = mc.level;
            count = 0;
            elapsed = 0;
            last = now;
            result = null;
        }

        long frame = now - last;
        last = now;

        if (result == null && !mc.isPaused()) {
            elapsed += frame;
            if (elapsed > WARMUP && count < frames.length) frames[count++] = frame;
            if (elapsed >= WARMUP + RECORD && count > 0) result = finish();
        }

        String text;
        if (result != null) text = result;
        else if (elapsed < WARMUP) text = "Warming up: " + (WARMUP - elapsed) / 1_000_000_000L + "s";
        else text = "Recording: " + (WARMUP + RECORD - elapsed) / 1_000_000_000L + "s";

        graphics.fill(2, 2, 8 + mc.font.width(text), 16, 0xAA000000);
        graphics.text(mc.font, text, 5, 5, 0xFFFFFFFF);
    }

    private String finish() {
        long[] sorted = Arrays.copyOf(frames, count);
        Arrays.sort(sorted);
        long total = 0;
        for (long f : sorted) total += f;

        double average = count * 1e9 / total;
        double low1 = slowest(sorted, Math.max(1, count / 100));
        double low01 = slowest(sorted, Math.max(1, count / 1000));

        String line = String.format(Locale.ROOT, "%s,%s,%.1f,%.1f,%.1f,%d,%s%n",
                LocalDateTime.now(),
                System.getProperty("minecraft.launcher.brand", "unknown").replace(',', ' '),
                average, low1, low01,
                Runtime.getRuntime().maxMemory() / 1_048_576,
                System.getProperty("java.version"));
        String summary = String.format(Locale.ROOT, "Avg %.0f FPS | 1%% low %.0f | 0.1%% low %.0f",
                average, low1, low01);

        Path file = FabricLoader.getInstance().getGameDir().resolve("fps-results.csv");
        try {
            if (!Files.exists(file)) {
                Files.writeString(file, "time,launcher,avg_fps,low_1pct,low_01pct,max_ram_mb,java\n");
            }
            Files.writeString(file, line, StandardOpenOption.APPEND);
        } catch (IOException e) {
            return summary + " (could not save file)";
        }
        return summary + " (saved)";
    }

    // Average FPS across the n slowest frames
    private static double slowest(long[] sorted, int n) {
        long total = 0;
        for (int i = sorted.length - n; i < sorted.length; i++) total += sorted[i];
        return n * 1e9 / total;
    }
}
