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
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

public class MemoStore {
    private static final Gson GSON = new GsonBuilder().setPrettyPrinting().create();
    private static final Type MAP_TYPE = new TypeToken<LinkedHashMap<String, MemoEntry>>() {}.getType();
    private static final DateTimeFormatter TIME_FMT = DateTimeFormatter.ofPattern("MM-dd HH:mm");
    private static final Pattern SAVE_TAG = Pattern.compile("\\[\\[SAVE_MEMO:([^\\]]+)\\]\\]");
    private static final Pattern DEL_TAG = Pattern.compile("\\[\\[DEL_MEMO:([^\\]]+)\\]\\]");

    public static class MemoEntry {
        public String name;
        public String value;
        public String author;
        public String updatedAt;

        public MemoEntry() {}

        public MemoEntry(String name, String value, String author, String updatedAt) {
            this.name = name;
            this.value = value;
            this.author = author;
            this.updatedAt = updatedAt;
        }
    }

    public record TagProcessResult(String cleanedText, List<String> actionLogs) {}

    private final Path file;
    private final Map<String, MemoEntry> memos = new LinkedHashMap<>();

    public MemoStore(Path file) {
        this.file = file;
        load();
    }

    public synchronized void load() {
        memos.clear();
        if (!Files.exists(file)) return;
        try {
            String json = Files.readString(file, StandardCharsets.UTF_8);
            Map<String, MemoEntry> loaded = GSON.fromJson(json, MAP_TYPE);
            if (loaded != null) {
                memos.putAll(loaded);
            }
        } catch (Exception ignored) {
        }
    }

    public synchronized void save() {
        try {
            Files.createDirectories(file.getParent());
            Files.writeString(file, GSON.toJson(memos), StandardCharsets.UTF_8);
        } catch (IOException ignored) {
        }
    }

    public synchronized void put(String name, String value, String author) {
        String key = name.trim();
        if (key.isEmpty()) return;
        memos.put(key, new MemoEntry(key, value.trim(), author, LocalDateTime.now().format(TIME_FMT)));
        save();
    }

    public synchronized boolean remove(String name) {
        String key = name.trim();
        MemoEntry removed = memos.remove(key);
        if (removed == null) {
            // case-insensitive fallback
            String matchKey = memos.keySet().stream()
                    .filter(k -> k.equalsIgnoreCase(key))
                    .findFirst().orElse(null);
            if (matchKey != null) {
                removed = memos.remove(matchKey);
            }
        }
        if (removed != null) {
            save();
            return true;
        }
        return false;
    }

    public synchronized List<MemoEntry> list() {
        return new ArrayList<>(memos.values());
    }

    public synchronized int size() {
        return memos.size();
    }

    public synchronized String formatForPrompt() {
        if (memos.isEmpty()) {
            return "(저장된 서버 메모/좌표 없음)";
        }
        StringBuilder sb = new StringBuilder();
        int count = 0;
        for (MemoEntry e : memos.values()) {
            if (count++ >= 30) break;
            sb.append("- ").append(e.name).append(": ").append(e.value)
              .append(" (by ").append(e.author).append(")\n");
        }
        return sb.toString().trim();
    }

    public TagProcessResult processAiTags(String text, String authorName, String playerCoordText) {
        if (text == null || text.isEmpty()) {
            return new TagProcessResult("", List.of());
        }
        List<String> logs = new ArrayList<>();
        String working = text;

        Matcher saveMatcher = SAVE_TAG.matcher(working);
        StringBuilder sb = new StringBuilder();
        while (saveMatcher.find()) {
            String inner = saveMatcher.group(1).trim();
            String[] parts = inner.split("\\|");
            if (parts.length >= 2) {
                String name = parts[0].trim();
                String val;
                if (parts.length >= 3) {
                    String locPart = parts[1].trim();
                    if (locPart.contains("현재좌표") && playerCoordText != null && !playerCoordText.isBlank()) {
                        locPart = playerCoordText;
                    }
                    val = locPart + " (" + parts[2].trim() + ")";
                } else {
                    val = parts[1].trim();
                    if (val.contains("현재좌표") && playerCoordText != null && !playerCoordText.isBlank()) {
                        val = val.replace("현재좌표", playerCoordText);
                    }
                }
                if (!name.isEmpty() && !val.isEmpty()) {
                    put(name, val, authorName);
                    logs.add("메모 저장됨: " + name + " -> " + val);
                }
            }
            saveMatcher.appendReplacement(sb, "");
        }
        saveMatcher.appendTail(sb);
        working = sb.toString();

        Matcher delMatcher = DEL_TAG.matcher(working);
        sb = new StringBuilder();
        while (delMatcher.find()) {
            String name = delMatcher.group(1).trim();
            if (!name.isEmpty() && remove(name)) {
                logs.add("메모 삭제됨: " + name);
            }
            delMatcher.appendReplacement(sb, "");
        }
        delMatcher.appendTail(sb);
        working = sb.toString().trim();

        return new TagProcessResult(working, logs);
    }
}
