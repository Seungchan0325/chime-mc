package kr.pe.lsc.chimemc;

import com.google.gson.Gson;
import com.google.gson.GsonBuilder;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.LocalDateTime;
import java.time.format.DateTimeFormatter;
import java.util.*;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * Letta/MemGPT-inspired self-editing memory store (agent-memory.json).
 * The AI autonomously maintains concise impressions about players and ongoing server stories
 * via hidden [[NOTE:subject|impression]] tags.
 */
public class AgentMemory {
    private static final Gson GSON = new GsonBuilder().setPrettyPrinting().create();
    private static final DateTimeFormatter TIME_FMT = DateTimeFormatter.ofPattern("MM-dd HH:mm");
    private static final Pattern NOTE_TAG = Pattern.compile("\\[\\[NOTE:([^\\]]+)\\]\\]", Pattern.CASE_INSENSITIVE);

    public static class Note {
        public String subject;
        public String impression;
        public String updatedAt;

        public Note() {}

        public Note(String subject, String impression, String updatedAt) {
            this.subject = subject;
            this.impression = impression;
            this.updatedAt = updatedAt;
        }
    }

    public static class Data {
        public Map<String, Note> notes = new LinkedHashMap<>();
    }

    private final Path file;
    private final Map<String, Note> notes = new LinkedHashMap<>();
    private volatile boolean dirty = false;

    public AgentMemory(Path file) {
        this.file = file;
        load();
    }

    public synchronized void load() {
        notes.clear();
        if (!Files.exists(file)) return;
        try {
            String raw = Files.readString(file, StandardCharsets.UTF_8);
            Data d = GSON.fromJson(raw, Data.class);
            if (d != null && d.notes != null) {
                notes.putAll(d.notes);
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
        d.notes = new LinkedHashMap<>(notes);
        try {
            Files.createDirectories(file.getParent());
            Files.writeString(file, GSON.toJson(d), StandardCharsets.UTF_8);
            dirty = false;
        } catch (IOException ignored) {
        }
    }

    public synchronized void put(String subject, String impression) {
        String key = subject.trim();
        String val = impression.trim();
        if (key.isEmpty() || val.isEmpty()) return;
        if (val.length() > 120) val = val.substring(0, 120);
        notes.put(key, new Note(key, val, LocalDateTime.now().format(TIME_FMT)));
        while (notes.size() > 25) {
            String oldest = notes.keySet().iterator().next();
            notes.remove(oldest);
        }
        dirty = true;
    }

    public synchronized void clear() {
        notes.clear();
        dirty = true;
        saveNow();
    }

    public synchronized List<Note> list() {
        return new ArrayList<>(notes.values());
    }

    public synchronized int size() {
        return notes.size();
    }

    public synchronized String formatForPrompt() {
        if (notes.isEmpty()) return "(아직 축적된 플레이어 관찰 메모 없음)";
        StringBuilder sb = new StringBuilder();
        for (Note n : notes.values()) {
            sb.append("- ").append(n.subject).append(": ").append(n.impression)
              .append(" (").append(n.updatedAt).append(")\n");
        }
        return sb.toString().trim();
    }

    /**
     * Parses and strips hidden [[NOTE:subject|impression]] tags from AI output.
     */
    public String processNoteTags(String text) {
        if (text == null || text.isEmpty()) return "";
        Matcher m = NOTE_TAG.matcher(text);
        StringBuilder sb = new StringBuilder();
        while (m.find()) {
            String inner = m.group(1).trim();
            int sep = inner.indexOf('|');
            if (sep > 0 && sep < inner.length() - 1) {
                String subj = inner.substring(0, sep).trim();
                String imp = inner.substring(sep + 1).trim();
                put(subj, imp);
            }
            m.appendReplacement(sb, "");
        }
        m.appendTail(sb);
        return sb.toString().trim();
    }
}
