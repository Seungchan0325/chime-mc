package kr.pe.lsc.chimemc;

import com.google.gson.Gson;
import com.google.gson.GsonBuilder;
import com.google.gson.reflect.TypeToken;

import java.io.IOException;
import java.lang.reflect.Type;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.LocalDateTime;
import java.time.format.DateTimeFormatter;
import java.util.*;
import java.util.concurrent.ConcurrentHashMap;

/**
 * Lightweight CoreProtect-lite detective ring buffer:
 * tracks recent container opens, explosions (with nearest player), and notable block breaks.
 */
public class DetectiveLog {
    private static final Gson GSON = new GsonBuilder().setPrettyPrinting().create();
    private static final Type LIST_TYPE = new TypeToken<List<String>>() {}.getType();
    private static final DateTimeFormatter TIME_FMT = DateTimeFormatter.ofPattern("MM-dd HH:mm");

    private final Path file;
    private final Deque<String> entries = new ArrayDeque<>();
    private final Map<String, Long> dedupTimestamps = new ConcurrentHashMap<>();
    private final int maxEntries;
    private volatile boolean dirty = false;

    public DetectiveLog(Path file, int maxEntries) {
        this.file = file;
        this.maxEntries = Math.max(20, maxEntries);
        load();
    }

    public synchronized void load() {
        entries.clear();
        if (!Files.exists(file)) return;
        try {
            String raw = Files.readString(file, StandardCharsets.UTF_8);
            List<String> loaded = GSON.fromJson(raw, LIST_TYPE);
            if (loaded != null) {
                for (String s : loaded) {
                    entries.addLast(s);
                    while (entries.size() > maxEntries) entries.removeFirst();
                }
            }
        } catch (Exception ignored) {
        }
        dirty = false;
    }

    public synchronized void saveIfDirty() {
        if (!dirty) return;
        saveNow();
    }

    public synchronized void saveNow() {
        try {
            Files.createDirectories(file.getParent());
            Files.writeString(file, GSON.toJson(new ArrayList<>(entries)), StandardCharsets.UTF_8);
            dirty = false;
        } catch (IOException ignored) {
        }
    }

    /**
     * Records an event, optionally deduplicated by key within dedupMs milliseconds.
     */
    public void record(String message, String dedupKey, long dedupMs) {
        if (dedupKey != null && dedupMs > 0) {
            long now = System.currentTimeMillis();
            Long prev = dedupTimestamps.get(dedupKey);
            if (prev != null && (now - prev) < dedupMs) {
                return;
            }
            dedupTimestamps.put(dedupKey, now);
            if (dedupTimestamps.size() > 500) {
                dedupTimestamps.entrySet().removeIf(e -> (now - e.getValue()) > 120_000L);
            }
        }
        String line = "[" + LocalDateTime.now().format(TIME_FMT) + "] " + message;
        synchronized (this) {
            entries.addLast(line);
            while (entries.size() > maxEntries) {
                entries.removeFirst();
            }
            dirty = true;
        }
    }

    public synchronized List<String> getRecent(int count) {
        int n = Math.min(Math.max(1, count), entries.size());
        List<String> all = new ArrayList<>(entries);
        return all.subList(all.size() - n, all.size());
    }

    public synchronized String formatForPrompt(int count) {
        if (entries.isEmpty()) return "(최근 탐정 로그 없음)";
        return String.join("\n", getRecent(count));
    }

    public synchronized int size() {
        return entries.size();
    }
}
