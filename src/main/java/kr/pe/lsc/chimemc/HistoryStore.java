package kr.pe.lsc.chimemc;

import com.google.gson.Gson;
import com.google.gson.GsonBuilder;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.LocalDate;
import java.time.LocalDateTime;
import java.time.format.DateTimeFormatter;
import java.util.*;

/**
 * Persistent ring-buffer memory for recent chat lines, server events, and daily death tallies.
 * Survives Minecraft server restarts via history.json.
 */
public class HistoryStore {
    private static final Gson GSON = new GsonBuilder().setPrettyPrinting().create();
    private static final DateTimeFormatter TIME_FMT = DateTimeFormatter.ofPattern("MM-dd HH:mm");

    public static class Data {
        public List<String> chat = new ArrayList<>();
        public List<String> events = new ArrayList<>();
        public String deathDate = "";
        public Map<String, Integer> todayDeaths = new LinkedHashMap<>();
        public Set<String> seenGuide = new LinkedHashSet<>();
    }

    private final Path file;
    private final Deque<String> chat = new ArrayDeque<>();
    private final Deque<String> events = new ArrayDeque<>();
    private String deathDate = LocalDate.now().toString();
    private final Map<String, Integer> todayDeaths = new LinkedHashMap<>();
    private final Set<String> seenGuide = new LinkedHashSet<>();
    private volatile boolean dirty = false;

    public HistoryStore(Path file) {
        this.file = file;
        load();
    }

    public synchronized void load() {
        chat.clear();
        events.clear();
        todayDeaths.clear();
        seenGuide.clear();
        deathDate = LocalDate.now().toString();
        if (!Files.exists(file)) return;
        try {
            String raw = Files.readString(file, StandardCharsets.UTF_8);
            Data d = GSON.fromJson(raw, Data.class);
            if (d != null) {
                if (d.chat != null) chat.addAll(d.chat);
                if (d.events != null) events.addAll(d.events);
                if (LocalDate.now().toString().equals(d.deathDate) && d.todayDeaths != null) {
                    todayDeaths.putAll(d.todayDeaths);
                }
                if (d.seenGuide != null) seenGuide.addAll(d.seenGuide);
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
        Data d = new Data();
        d.chat = new ArrayList<>(chat);
        d.events = new ArrayList<>(events);
        d.deathDate = deathDate;
        d.todayDeaths = new LinkedHashMap<>(todayDeaths);
        d.seenGuide = new LinkedHashSet<>(seenGuide);
        try {
            Files.createDirectories(file.getParent());
            Files.writeString(file, GSON.toJson(d), StandardCharsets.UTF_8);
            dirty = false;
        } catch (IOException ignored) {
        }
    }

    public synchronized void recordChat(String speaker, String message, int maxSize) {
        String entry = "[" + LocalDateTime.now().format(TIME_FMT) + "] " + speaker + ": " + message;
        chat.addLast(entry);
        while (chat.size() > maxSize) chat.removeFirst();
        dirty = true;
    }

    public synchronized void recordEvent(String eventLine, int maxSize) {
        String entry = "[" + LocalDateTime.now().format(TIME_FMT) + "] " + eventLine;
        events.addLast(entry);
        while (events.size() > maxSize) events.removeFirst();
        dirty = true;
    }

    public synchronized int incrementTodayDeath(String playerName) {
        String today = LocalDate.now().toString();
        if (!today.equals(deathDate)) {
            deathDate = today;
            todayDeaths.clear();
        }
        int next = todayDeaths.getOrDefault(playerName, 0) + 1;
        todayDeaths.put(playerName, next);
        dirty = true;
        return next;
    }

    public synchronized boolean markGuideSeenIfFirst(UUID uuid) {
        String id = uuid.toString();
        if (seenGuide.contains(id)) return false;
        seenGuide.add(id);
        dirty = true;
        return true;
    }

    public synchronized void clearChat() {
        chat.clear();
        dirty = true;
        saveNow();
    }

    public synchronized String getChatText() {
        if (chat.isEmpty()) return "(최근 채팅 없음)";
        return String.join("\n", chat);
    }

    public synchronized String getEventsText() {
        if (events.isEmpty()) return "(최근 서버 사건 없음)";
        return String.join("\n", events);
    }
}
