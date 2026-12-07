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

/**
 * Persistent server knowledge/lore/meme store (/ai teach & /ai forget).
 */
public class KnowledgeStore {
    private static final Gson GSON = new GsonBuilder().setPrettyPrinting().create();
    private static final Type MAP_TYPE = new TypeToken<LinkedHashMap<String, Entry>>() {}.getType();
    private static final DateTimeFormatter TIME_FMT = DateTimeFormatter.ofPattern("MM-dd HH:mm");
    private static final Pattern TEACH_TAG = Pattern.compile("\\[\\[TEACH:([^\\]]+)\\]\\]");
    private static final Pattern FORGET_TAG = Pattern.compile("\\[\\[FORGET:([^\\]]+)\\]\\]");

    public static class Entry {
        public String topic;
        public String content;
        public String author;
        public String updatedAt;

        public Entry() {}

        public Entry(String topic, String content, String author, String updatedAt) {
            this.topic = topic;
            this.content = content;
            this.author = author;
            this.updatedAt = updatedAt;
        }
    }

    public record TagResult(String cleanedText, List<String> logs) {}

    private final Path file;
    private final Map<String, Entry> items = new LinkedHashMap<>();

    public KnowledgeStore(Path file) {
        this.file = file;
        load();
    }

    public synchronized void load() {
        items.clear();
        if (!Files.exists(file)) return;
        try {
            String raw = Files.readString(file, StandardCharsets.UTF_8);
            Map<String, Entry> loaded = GSON.fromJson(raw, MAP_TYPE);
            if (loaded != null) items.putAll(loaded);
        } catch (Exception ignored) {
        }
    }

    public synchronized void save() {
        try {
            Files.createDirectories(file.getParent());
            Files.writeString(file, GSON.toJson(items), StandardCharsets.UTF_8);
        } catch (IOException ignored) {
        }
    }

    public synchronized void teach(String topic, String content, String author) {
        String key = topic.trim();
        if (key.isEmpty() || content.isBlank()) return;
        items.put(key, new Entry(key, content.trim(), author, LocalDateTime.now().format(TIME_FMT)));
        save();
    }

    public synchronized boolean forget(String topic) {
        String key = topic.trim();
        Entry removed = items.remove(key);
        if (removed == null) {
            String match = items.keySet().stream()
                    .filter(k -> k.equalsIgnoreCase(key))
                    .findFirst().orElse(null);
            if (match != null) removed = items.remove(match);
        }
        if (removed != null) {
            save();
            return true;
        }
        return false;
    }

    public synchronized List<Entry> list() {
        return new ArrayList<>(items.values());
    }

    public synchronized int size() {
        return items.size();
    }

    public synchronized String formatForPrompt() {
        if (items.isEmpty()) return "(등록된 서버 지식/밈 없음)";
        StringBuilder sb = new StringBuilder();
        int count = 0;
        for (Entry e : items.values()) {
            if (count++ >= 30) break;
            sb.append("- ").append(e.topic).append(": ").append(e.content).append("\n");
        }
        return sb.toString().trim();
    }

    public TagResult processAiTags(String text, String author) {
        if (text == null || text.isEmpty()) return new TagResult("", List.of());
        List<String> logs = new ArrayList<>();
        String working = text;

        Matcher tm = TEACH_TAG.matcher(working);
        StringBuilder sb = new StringBuilder();
        while (tm.find()) {
            String inner = tm.group(1).trim();
            int sep = inner.indexOf('|');
            if (sep > 0 && sep < inner.length() - 1) {
                String topic = inner.substring(0, sep).trim();
                String content = inner.substring(sep + 1).trim();
                if (!topic.isEmpty() && !content.isEmpty()) {
                    teach(topic, content, author);
                    logs.add("지식 학습됨: " + topic + " -> " + content);
                }
            }
            tm.appendReplacement(sb, "");
        }
        tm.appendTail(sb);
        working = sb.toString();

        Matcher fm = FORGET_TAG.matcher(working);
        sb = new StringBuilder();
        while (fm.find()) {
            String topic = fm.group(1).trim();
            if (!topic.isEmpty() && forget(topic)) {
                logs.add("지식 삭제됨: " + topic);
            }
            fm.appendReplacement(sb, "");
        }
        fm.appendTail(sb);

        return new TagResult(sb.toString().trim(), logs);
    }
}
