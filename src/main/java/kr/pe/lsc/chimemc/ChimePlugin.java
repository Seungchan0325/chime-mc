package kr.pe.lsc.chimemc;

import io.papermc.paper.advancement.AdvancementDisplay;
import io.papermc.paper.event.player.AsyncChatEvent;
import net.kyori.adventure.text.Component;
import net.kyori.adventure.text.event.ClickEvent;
import net.kyori.adventure.text.event.HoverEvent;
import net.kyori.adventure.text.format.NamedTextColor;
import net.kyori.adventure.text.minimessage.MiniMessage;
import net.kyori.adventure.text.serializer.plain.PlainTextComponentSerializer;
import org.bukkit.Bukkit;
import org.bukkit.Location;
import org.bukkit.Material;
import org.bukkit.Tag;
import org.bukkit.advancement.Advancement;
import org.bukkit.block.Block;
import org.bukkit.command.Command;
import org.bukkit.command.CommandSender;
import org.bukkit.command.TabExecutor;
import org.bukkit.configuration.ConfigurationSection;
import org.bukkit.configuration.file.FileConfiguration;
import org.bukkit.entity.Player;
import org.bukkit.event.EventHandler;
import org.bukkit.event.EventPriority;
import org.bukkit.event.Listener;
import org.bukkit.event.block.BlockBreakEvent;
import org.bukkit.event.entity.EntityExplodeEvent;
import org.bukkit.event.entity.EntityResurrectEvent;
import org.bukkit.event.entity.PlayerDeathEvent;
import org.bukkit.event.inventory.InventoryOpenEvent;
import org.bukkit.event.inventory.InventoryType;
import org.bukkit.event.player.PlayerAdvancementDoneEvent;
import org.bukkit.event.player.PlayerJoinEvent;
import org.bukkit.event.player.PlayerQuitEvent;
import org.bukkit.plugin.java.JavaPlugin;
import org.bukkit.scheduler.BukkitTask;

import java.time.LocalDate;
import java.util.*;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.Semaphore;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicLong;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

public class ChimePlugin extends JavaPlugin implements Listener, TabExecutor {
    private static final PlainTextComponentSerializer PLAIN = PlainTextComponentSerializer.plainText();
    private static final MiniMessage MM = MiniMessage.miniMessage();
    private static final Pattern SEARCH_TAG = Pattern.compile("\\[\\[(SEARCH|WIKI):([^\\]]+)\\]\\]", Pattern.CASE_INSENSITIVE);
    private static final Set<InventoryType> TRACKED_CONTAINERS = EnumSet.of(
            InventoryType.CHEST, InventoryType.BARREL, InventoryType.SHULKER_BOX,
            InventoryType.FURNACE, InventoryType.BLAST_FURNACE, InventoryType.SMOKER,
            InventoryType.HOPPER, InventoryType.DISPENSER, InventoryType.DROPPER
    );

    public record PersonaPreset(
            String id,
            String label,
            String description,
            String botName,
            String prefixMini,
            Double temperature,
            Integer maxTokens,
            String prompt
    ) {}

    private record ProcessedOutput(String cleanedText, List<String> actionLogs) {}

    private LlmClient llm;
    private MemoStore memoStore;
    private KnowledgeStore knowledgeStore;
    private HistoryStore historyStore;
    private DetectiveLog detectiveLog;
    private AgentMemory agentMemory;
    private WorldObserver worldObserver;
    private WebSearchService webSearch;

    // Config cache
    private String defaultBotName;
    private String defaultPrefixMini;
    private List<String> triggers;
    private boolean replyPublic;
    private boolean thinkingActionbar;
    private int playerCooldownSec;
    private int chatHistorySize;
    private int eventHistorySize;
    private boolean autoChatEnabled;
    private int autoChatCooldownSec;
    private int followupWindowSec;
    private int maxFollowupTurns;
    private int autoMinLen;
    private int autoDebounceMs;
    private boolean deathEventEnabled;
    private int deathCooldownSec;
    private boolean advEventEnabled;
    private int advCooldownSec;
    private boolean totemEventEnabled;
    private int totemCooldownSec;
    private boolean joinBriefingEnabled;
    private int joinCooldownMin;
    private boolean searchEnabled;
    private boolean autoSearchEnabled;
    private boolean summarizeLinksEnabled;
    private boolean detectiveEnabled;
    private boolean firstJoinGuideEnabled;
    private boolean heartbeatEnabled;
    private int heartbeatIntervalSec;
    private int heartbeatCooldownSec;
    private int heartbeatHighCooldownSec;
    private int heartbeatSilenceMin;
    private int heartbeatAfkMin;

    // Persona presets
    private final Map<String, PersonaPreset> presets = new LinkedHashMap<>();
    private volatile PersonaPreset activePreset;
    private String sharedRules;

    // Runtime state
    private final Map<UUID, Long> playerCooldowns = new ConcurrentHashMap<>();
    private final Map<UUID, Long> joinCooldowns = new ConcurrentHashMap<>();
    private final AtomicLong quietUntilMs = new AtomicLong(0);
    private final AtomicLong lastBotSpokeMs = new AtomicLong(0);
    private final AtomicLong lastAnyChatMs = new AtomicLong(System.currentTimeMillis());
    private final AtomicLong lastAutoSpokeMs = new AtomicLong(0);
    private final AtomicLong lastHeartbeatSpokeMs = new AtomicLong(0);
    private final AtomicLong lastLinkSummaryMs = new AtomicLong(0);
    private final AtomicInteger followupTurns = new AtomicInteger(0);
    private final AtomicLong lastDeathReactMs = new AtomicLong(0);
    private final AtomicLong lastAdvReactMs = new AtomicLong(0);
    private final AtomicLong lastTotemReactMs = new AtomicLong(0);
    private volatile String lastHeartbeatSummary = "아직 실행 안 됨";
    private BukkitTask heartbeatTask;
    private Semaphore concurrencyLimit;

    // Debounce burst state (synchronized on burstLock)
    private final Object burstLock = new Object();
    private final List<String> burstMessages = new ArrayList<>();
    private UUID burstLastPlayerId = null;
    private String burstLastPlayerName = null;
    private BukkitTask pendingDebounceTask = null;

    @Override
    public void onEnable() {
        saveDefaultConfig();
        llm = new LlmClient();
        memoStore = new MemoStore(getDataFolder().toPath().resolve("memos.json"));
        knowledgeStore = new KnowledgeStore(getDataFolder().toPath().resolve("knowledge.json"));
        historyStore = new HistoryStore(getDataFolder().toPath().resolve("history.json"));
        detectiveLog = new DetectiveLog(getDataFolder().toPath().resolve("detective.json"), 80);
        agentMemory = new AgentMemory(getDataFolder().toPath().resolve("agent-memory.json"));
        worldObserver = new WorldObserver();
        webSearch = new WebSearchService();
        loadSettings();

        Bukkit.getPluginManager().registerEvents(this, this);
        Objects.requireNonNull(getCommand("ai")).setExecutor(this);
        Objects.requireNonNull(getCommand("ai")).setTabCompleter(this);
        Objects.requireNonNull(getCommand("aip")).setExecutor(this);
        Objects.requireNonNull(getCommand("aip")).setTabCompleter(this);

        Bukkit.getScheduler().runTaskTimerAsynchronously(this, () -> {
            historyStore.saveIfDirty();
            detectiveLog.saveIfDirty();
            agentMemory.saveIfDirty();
        }, 600L, 600L);

        scheduleHeartbeatTask();

        getLogger().info("ChimeMC v2.1.0 enabled! Preset=" + activePreset.id()
                + " (" + activePreset.label() + "), Heartbeat=" + heartbeatEnabled
                + " (" + heartbeatIntervalSec + "s), WebSearch=" + searchEnabled
                + ", Detective=" + detectiveEnabled
                + ", LLM=" + getConfig().getString("llm.base-url"));
    }

    @Override
    public void onDisable() {
        synchronized (burstLock) {
            if (pendingDebounceTask != null) {
                pendingDebounceTask.cancel();
                pendingDebounceTask = null;
            }
        }
        if (heartbeatTask != null) {
            heartbeatTask.cancel();
            heartbeatTask = null;
        }
        if (historyStore != null) historyStore.saveNow();
        if (detectiveLog != null) detectiveLog.saveNow();
        if (agentMemory != null) agentMemory.saveNow();
        if (memoStore != null) memoStore.save();
        if (knowledgeStore != null) knowledgeStore.save();
    }

    private void loadSettings() {
        reloadConfig();
        FileConfiguration c = getConfig();

        llm.configure(
                c.getString("llm.base-url", "http://127.0.0.1:8090/v1"),
                c.getString("llm.api-key", ""),
                c.getString("llm.model", "auto"),
                c.getInt("llm.timeout-seconds", 45),
                c.getDouble("llm.temperature", 0.88),
                c.getDouble("llm.top-p", 0.92),
                c.getInt("llm.max-tokens", 85)
        );

        defaultBotName = c.getString("bot.name", "지피티형");
        defaultPrefixMini = c.getString("bot.prefix", "<gradient:#38bdf8:#818cf8><bold>[지피티형]</bold></gradient> ");
        triggers = new ArrayList<>(c.getStringList("bot.triggers"));
        if (triggers.isEmpty()) triggers = new ArrayList<>(List.of("@ai", "!ai", defaultBotName));
        replyPublic = c.getBoolean("bot.reply-public", true);
        thinkingActionbar = c.getBoolean("bot.thinking-actionbar", true);
        firstJoinGuideEnabled = c.getBoolean("bot.first-join-guide", true);
        playerCooldownSec = Math.max(0, c.getInt("bot.player-cooldown-seconds", 5));
        int maxConcurrent = Math.max(1, c.getInt("bot.max-concurrent-requests", 2));
        concurrencyLimit = new Semaphore(maxConcurrent);
        chatHistorySize = Math.max(4, c.getInt("bot.chat-history-size", 20));
        eventHistorySize = Math.max(4, c.getInt("bot.event-history-size", 20));

        autoChatEnabled = c.getBoolean("auto-chat.enabled", true);
        autoChatCooldownSec = Math.max(5, c.getInt("auto-chat.cooldown-seconds", 45));
        followupWindowSec = Math.max(0, c.getInt("auto-chat.followup-window-seconds", 30));
        maxFollowupTurns = Math.max(0, c.getInt("auto-chat.max-followup-turns", 2));
        autoMinLen = Math.max(1, c.getInt("auto-chat.min-message-length", 2));
        autoDebounceMs = Math.max(300, c.getInt("auto-chat.debounce-ms", 1800));

        deathEventEnabled = c.getBoolean("events.death.enabled", true);
        deathCooldownSec = Math.max(3, c.getInt("events.death.cooldown-seconds", 15));
        advEventEnabled = c.getBoolean("events.advancement.enabled", true);
        advCooldownSec = Math.max(5, c.getInt("events.advancement.cooldown-seconds", 25));
        totemEventEnabled = c.getBoolean("events.totem.enabled", true);
        totemCooldownSec = Math.max(5, c.getInt("events.totem.cooldown-seconds", 20));
        joinBriefingEnabled = c.getBoolean("events.join-briefing.enabled", true);
        joinCooldownMin = Math.max(1, c.getInt("events.join-briefing.player-cooldown-minutes", 30));

        searchEnabled = c.getBoolean("search.enabled", true);
        autoSearchEnabled = c.getBoolean("search.auto-search", true);
        summarizeLinksEnabled = c.getBoolean("search.summarize-links", true);
        webSearch.setTimeoutSeconds(c.getInt("search.timeout-seconds", 6));

        detectiveEnabled = c.getBoolean("detective.enabled", true);

        heartbeatEnabled = c.getBoolean("heartbeat.enabled", true);
        heartbeatIntervalSec = Math.max(10, c.getInt("heartbeat.interval-seconds", 20));
        heartbeatCooldownSec = Math.max(30, c.getInt("heartbeat.cooldown-seconds", 120));
        heartbeatHighCooldownSec = Math.max(15, c.getInt("heartbeat.high-salience-cooldown-seconds", 45));
        heartbeatSilenceMin = Math.max(1, c.getInt("heartbeat.silence-breaker-minutes", 5));
        heartbeatAfkMin = Math.max(1, c.getInt("heartbeat.afk-minutes", 4));

        sharedRules = c.getString("persona.shared-rules", "");

        presets.clear();
        ConfigurationSection presetsSec = c.getConfigurationSection("persona.presets");
        if (presetsSec != null) {
            for (String key : presetsSec.getKeys(false)) {
                ConfigurationSection ps = presetsSec.getConfigurationSection(key);
                if (ps == null) continue;
                String id = key.toLowerCase(Locale.ROOT);
                String label = ps.getString("label", key);
                String desc = ps.getString("description", "");
                String name = ps.getString("name", defaultBotName);
                String prefix = ps.getString("prefix", defaultPrefixMini);
                Double temp = ps.contains("temperature") ? ps.getDouble("temperature") : null;
                Integer maxTok = ps.contains("max-tokens") ? ps.getInt("max-tokens") : null;
                String prompt = ps.getString("prompt", "");
                presets.put(id, new PersonaPreset(id, label, desc, name, prefix, temp, maxTok, prompt));
            }
        }

        if (presets.isEmpty()) {
            String legacyPrompt = c.getString("persona.system-prompt", "너는 마인크래프트 AI 친구야.");
            PersonaPreset fallback = new PersonaPreset(
                    "default", "기본", "기본 말투", defaultBotName, defaultPrefixMini, null, null, legacyPrompt);
            presets.put("default", fallback);
        }

        String activeId = c.getString("persona.active-preset", "").toLowerCase(Locale.ROOT);
        activePreset = presets.getOrDefault(activeId, presets.values().iterator().next());
    }

    private String currentBotName() {
        return activePreset != null ? activePreset.botName() : defaultBotName;
    }

    private Component prefixComponent() {
        String mini = activePreset != null ? activePreset.prefixMini() : defaultPrefixMini;
        return MM.deserialize(mini);
    }

    private boolean isQuiet() {
        long until = quietUntilMs.get();
        return until == Long.MAX_VALUE || System.currentTimeMillis() < until;
    }

    private String buildSystemPrompt(String liveContext) {
        PersonaPreset p = activePreset;
        String base = p.prompt().replace("{bot_name}", p.botName());
        StringBuilder sb = new StringBuilder(base).append("\n\n");
        if (sharedRules != null && !sharedRules.isBlank()) {
            sb.append(sharedRules.trim()).append("\n\n");
        }
        sb.append("[오늘 날짜] ").append(LocalDate.now()).append(" (서버 버전: Paper 26.3 / Minecraft 26.3)\n\n");
        if (knowledgeStore.size() > 0) {
            sb.append("[서버 고유 지식/규칙/밈]\n").append(knowledgeStore.formatForPrompt()).append("\n\n");
        }
        if (agentMemory.size() > 0) {
            sb.append("[에이전트 자율 관찰 기억]\n").append(agentMemory.formatForPrompt()).append("\n\n");
        }
        sb.append("[서버 공유 메모/좌표]\n").append(memoStore.formatForPrompt()).append("\n\n");
        if (liveContext != null && !liveContext.isBlank()) {
            sb.append("[실시간 게임 상태]\n").append(liveContext).append("\n\n");
        }
        if (detectiveEnabled && detectiveLog.size() > 0) {
            sb.append("[최근 탐정 로그 (상자·폭발·중요블록)]\n").append(detectiveLog.formatForPrompt(10)).append("\n\n");
        }
        sb.append("[최근 서버 사건 기록]\n").append(historyStore.getEventsText()).append("\n\n");
        sb.append("[최근 서버 채팅]\n").append(historyStore.getChatText());
        return sb.toString();
    }

    private ProcessedOutput processAllTags(String raw, String authorName, String coordText) {
        if (raw == null || raw.isBlank()) return new ProcessedOutput("", List.of());
        String stripped = SEARCH_TAG.matcher(raw).replaceAll("").trim();
        stripped = agentMemory.processNoteTags(stripped);
        MemoStore.TagProcessResult memoRes = memoStore.processAiTags(stripped, authorName, coordText);
        KnowledgeStore.TagResult knowRes = knowledgeStore.processAiTags(memoRes.cleanedText(), authorName);
        List<String> logs = new ArrayList<>();
        logs.addAll(memoRes.actionLogs());
        logs.addAll(knowRes.logs());
        return new ProcessedOutput(knowRes.cleanedText(), logs);
    }

    private void scheduleHeartbeatTask() {
        if (heartbeatTask != null) {
            heartbeatTask.cancel();
            heartbeatTask = null;
        }
        long ticks = heartbeatIntervalSec * 20L;
        heartbeatTask = Bukkit.getScheduler().runTaskTimer(this, () -> runHeartbeatTick(false, null), ticks, ticks);
    }

    /**
     * OpenClaw + Generative Agents inspired autonomous heartbeat loop.
     * Runs on main thread to observe cheap deltas, then offloads LLM reasoning asynchronously.
     */
    private void runHeartbeatTick(boolean forced, CommandSender manualCaller) {
        if (!forced && (!heartbeatEnabled || isQuiet())) return;
        if (Bukkit.getOnlinePlayers().isEmpty()) {
            if (forced && manualCaller != null) {
                manualCaller.sendMessage(Component.text("접속 중인 플레이어가 없어서 관찰할 대상이 없어.", NamedTextColor.GRAY));
            }
            return;
        }

        WorldObserver.Observation obs = worldObserver.observe(
                lastAnyChatMs.get(),
                heartbeatSilenceMin * 60_000L,
                heartbeatAfkMin * 60_000L
        );

        long now = System.currentTimeMillis();
        if (!forced) {
            if (obs.salience() == WorldObserver.Salience.NONE) return;
            long sinceLastHb = now - lastHeartbeatSpokeMs.get();
            long sinceAnyChat = now - lastAnyChatMs.get();
            switch (obs.salience()) {
                case HIGH -> {
                    if (sinceLastHb < heartbeatHighCooldownSec * 1000L) return;
                }
                case MEDIUM -> {
                    if (sinceLastHb < heartbeatCooldownSec * 1000L) return;
                }
                case LOW -> {
                    long lowCd = Math.max(heartbeatCooldownSec * 2000L, 180_000L);
                    if (sinceLastHb < lowCd || sinceAnyChat < 25_000L) return;
                }
                default -> {
                    return;
                }
            }
        }

        if (!concurrencyLimit.tryAcquire()) {
            if (forced && manualCaller != null) {
                manualCaller.sendMessage(Component.text("지금 다른 요청 처리 중이야, 잠시 뒤 다시 해봐.", NamedTextColor.GRAY));
            }
            return;
        }

        Player focus = obs.focusPlayer();
        if (focus == null || !focus.isOnline()) {
            focus = Bukkit.getOnlinePlayers().iterator().next();
        }
        ContextBuilder.PlayerSnapshot snap = ContextBuilder.capturePlayer(focus);
        List<String> signals = obs.signals().isEmpty()
                ? List.of("수동 하트비트 점검: 현재 접속자들의 실시간 상태를 관찰함")
                : obs.signals();
        String signalText = String.join("\n- ", signals);
        lastHeartbeatSummary = "[" + obs.salience().name() + "] " + signals.get(0);

        PersonaPreset preset = activePreset;
        String sys = buildSystemPrompt(snap.summaryText());
        String hbPrompt = "[자율 하트비트 관찰 - 아무도 부르지 않았음]\n"
                + "감지된 실시간 변화:\n- " + signalText + "\n\n"
                + (forced
                ? "지금 플레이어들의 위치·시선·장비·인벤·행동 중 재밌거나 도움 되는 포인트를 짚어서 현재 말투로 먼저 한 문장 말을 걸어줘."
                : "지금 진짜 먼저 말을 걸면 재밌거나 유용한 상황이면 현재 말투로 짧게 한 문장만 쳐줘. "
                  + "별일 아니거나 방금 비슷한 얘기를 이미 했으면 다른 말 없이 정확히 HEARTBEAT_OK 만 출력해.")
                + "\n(선택: 플레이어의 인상적인 습관/장비/행동을 기억해둘 가치가 있으면 맨 끝에 [[NOTE:플레이어명|한줄인상]] 태그를 조용히 붙여도 됨)";

        final Player finalFocus = focus;
        llm.chat(List.of(
                new LlmClient.ChatMessage("system", sys),
                new LlmClient.ChatMessage("user", hbPrompt)
        ), Math.max(105, preset.maxTokens() != null ? preset.maxTokens() : 90), preset.temperature())
                .whenComplete((raw, ex) -> {
                    concurrencyLimit.release();
                    if (ex != null || raw == null || raw.isBlank()) return;

                    // Process silent [[NOTE:...]] even if LLM decides to stay silent (HEARTBEAT_OK)
                    String afterNotes = agentMemory.processNoteTags(raw);
                    String upper = afterNotes.trim().toUpperCase(Locale.ROOT);
                    if (upper.isEmpty() || upper.equals("HEARTBEAT_OK") || upper.startsWith("HEARTBEAT_OK ")
                            || upper.startsWith("HEARTBEAT_OK\n") || upper.equals("SKIP")) {
                        if (forced && manualCaller != null) {
                            Bukkit.getScheduler().runTask(this, () ->
                                    manualCaller.sendMessage(Component.text("[하트비트] 별일 없음 (HEARTBEAT_OK)", NamedTextColor.GRAY)));
                        }
                        return;
                    }

                    ProcessedOutput processed = processAllTags(afterNotes, finalFocus.getName(), snap.coordText());
                    if (processed.cleanedText().isEmpty()) return;

                    long t = System.currentTimeMillis();
                    lastHeartbeatSpokeMs.set(t);
                    lastBotSpokeMs.set(t);
                    lastAnyChatMs.set(t);
                    followupTurns.set(0);
                    historyStore.recordChat(preset.botName(), processed.cleanedText(), chatHistorySize);
                    sendBotLines(null, processed.cleanedText(), processed.actionLogs());
                });
    }

    private static boolean looksLikeFactualQuestion(String text) {
        if (text == null || text.length() < 4) return false;
        String t = text.toLowerCase(Locale.ROOT);
        // Quick skip for pure personal/server-state queries that don't need external web search
        if (t.contains("내 좌표") || t.contains("내 상태") || t.contains("저장해") || t.contains("기억해")
                || t.contains("메모") || t.contains("상자 누가") || t.contains("누가 열") || t.contains("어디 있어")
                || t.contains("어디있어") || t.contains("어디 있음")) {
            return false;
        }
        String[] cues = {
                "?", "뭐야", "뭐임", "뭔데", "무슨", "어떻게", "어디서", "어디에", "몇", "조합",
                "만드", "스폰", "나왔", "나옴", "나오", "드랍", "확률", "효과", "인챈", "업데이트",
                "패치", "추가", "버전", "높이", "잡는", "공략", "위키", "검색", "뉴스", "날씨", "노래",
                "창", "말", "몹", "아이템", "블록", "바이옴", "포션", "왜", "진짜", "원래"
        };
        for (String cue : cues) {
            if (t.contains(cue)) return true;
        }
        return false;
    }

    /**
     * Fast (~150ms) proactive search router: decides BEFORE the main answer whether to search
     * Minecraft Wiki or Web so the model never hallucinates outdated Minecraft mechanics.
     */
    private CompletableFuture<String> decideProactiveSearch(String rawQuestion) {
        if (!searchEnabled || !autoSearchEnabled || !looksLikeFactualQuestion(rawQuestion)) {
            return CompletableFuture.completedFuture("NONE");
        }
        String routerSys = "너는 마인크래프트 26.3 서버 AI의 검색 라우터다. 오직 한 줄만 출력해라.\n"
                + "- 마크 몹·아이템·무기·조합법·스폰·바이옴·업데이트·메커니즘에 대한 질문이거나 유저가 낯선 마크 현상/몹을 언급하면 무조건: WIKI:<영어 핵심 키워드 2~4단어>\n"
                + "- 현실 지식·뉴스·인물·노래·학교·외부 정보 질문이면: SEARCH:<한글 핵심 키워드 2~4단어>\n"
                + "- 단순 인사·잡담·욕설·서버 내 플레이어 위치/상자/메모 질문이면: NONE\n"
                + "예시:\n"
                + "'방금 좀비 말 타고 창 들고 나왔는데 뭐야?' -> WIKI:Zombie Horse spear\n"
                + "'마크 26.3에 뭐 추가됨?' -> WIKI:Java Edition 26.3\n"
                + "'철곡으로 흑요석 캐짐?' -> WIKI:Obsidian mining\n"
                + "'에펠탑 높이 몇m야?' -> SEARCH:에펠탑 높이\n"
                + "'배고프다' -> NONE\n"
                + "'친구 어디 있음?' -> NONE";

        return llm.chat(List.of(
                new LlmClient.ChatMessage("system", routerSys),
                new LlmClient.ChatMessage("user", rawQuestion)
        ), 28, 0.0).thenApply(out -> out == null ? "NONE" : out.trim())
                .exceptionally(ex -> "NONE");
    }

    /**
     * Runs proactive search router first (if factual), then calls main LLM (with 1-hop fallback tag).
     */
    private CompletableFuture<String> callLlmWithAutoSearch(
            PersonaPreset preset, String sysPrompt, String userPrompt, String rawQuestion, Player actionbarPlayer) {
        return decideProactiveSearch(rawQuestion).thenCompose(decision -> {
            String upper = decision.toUpperCase(Locale.ROOT);
            if (upper.startsWith("WIKI:") || upper.startsWith("SEARCH:")) {
                boolean isWiki = upper.startsWith("WIKI:");
                String query = decision.substring(decision.indexOf(':') + 1).trim();
                query = query.replaceAll("[\"'\\[\\]]", "").trim();
                if (!query.isEmpty()) {
                    final String q = query;
                    getLogger().info("[AutoSearch] " + (isWiki ? "WIKI" : "SEARCH") + ": " + q);
                    if (actionbarPlayer != null && actionbarPlayer.isOnline() && thinkingActionbar) {
                        Bukkit.getScheduler().runTask(this, () ->
                                actionbarPlayer.sendActionBar(Component.text(
                                        (isWiki ? "마크위키 검색 중: " : "웹 검색 중: ") + q, NamedTextColor.YELLOW)));
                    }
                    CompletableFuture<String> searchFut = isWiki
                            ? webSearch.searchMinecraftWiki(q)
                            : webSearch.searchAll(q);
                    return searchFut.thenCompose(searchResult -> {
                        String enriched = userPrompt + "\n\n[자동 검색어: " + q + "]\n[실시간 검색 결과 (최신 2026 기준)]\n"
                                + searchResult
                                + "\n\n위 최신 검색 결과를 우선 신뢰해서 현재 말투 그대로 짧게 답해라. (검색 태그 쓰지 마라)";
                        List<LlmClient.ChatMessage> msgs = List.of(
                                new LlmClient.ChatMessage("system", sysPrompt),
                                new LlmClient.ChatMessage("user", enriched)
                        );
                        int tok = Math.max(110, preset.maxTokens() != null ? preset.maxTokens() : 90);
                        return llm.chat(msgs, tok, preset.temperature());
                    });
                }
            }

            // No proactive search needed -> normal LLM call with 1-hop tag fallback
            List<LlmClient.ChatMessage> msgs = List.of(
                    new LlmClient.ChatMessage("system", sysPrompt),
                    new LlmClient.ChatMessage("user", userPrompt)
            );
            return llm.chat(msgs, preset.maxTokens(), preset.temperature()).thenCompose(firstRaw -> {
                if (searchEnabled && autoSearchEnabled && firstRaw != null) {
                    Matcher m = SEARCH_TAG.matcher(firstRaw);
                    if (m.find()) {
                        String kind = m.group(1).toUpperCase(Locale.ROOT);
                        String searchQuery = m.group(2).trim();
                        if (!searchQuery.isEmpty()) {
                            getLogger().info("[TagSearch] " + kind + ": " + searchQuery);
                            if (actionbarPlayer != null && actionbarPlayer.isOnline() && thinkingActionbar) {
                                Bukkit.getScheduler().runTask(this, () ->
                                        actionbarPlayer.sendActionBar(Component.text("웹 검색 중: " + searchQuery, NamedTextColor.YELLOW)));
                            }
                            CompletableFuture<String> searchFut = "WIKI".equals(kind)
                                    ? webSearch.searchMinecraftWiki(searchQuery)
                                    : webSearch.searchAll(searchQuery);
                            return searchFut.thenCompose(searchResult -> {
                                String followUser = userPrompt + "\n\n[자동 검색어: " + searchQuery + "]\n[실시간 검색 결과]\n"
                                        + searchResult
                                        + "\n\n위 검색 결과를 근거로 현재 말투 그대로 짧게 최종 답변만 해라. (검색 태그 다시 쓰지 마라)";
                                List<LlmClient.ChatMessage> secondMsgs = List.of(
                                        new LlmClient.ChatMessage("system", sysPrompt),
                                        new LlmClient.ChatMessage("user", followUser)
                                );
                                int tok = Math.max(110, preset.maxTokens() != null ? preset.maxTokens() : 90);
                                return llm.chat(secondMsgs, tok, preset.temperature());
                            });
                        }
                    }
                }
                return CompletableFuture.completedFuture(firstRaw);
            });
        });
    }

    private void sendBotLines(CommandSender targetOrNullForBroadcast, String replyText, List<String> actionLogs) {
        Bukkit.getScheduler().runTask(this, () -> {
            String[] lines = replyText.split("\\r?\\n");
            int sent = 0;
            for (String line : lines) {
                String trimmed = line.trim();
                if (trimmed.isEmpty()) continue;
                if (sent >= 4) break;
                Component msg = prefixComponent().append(Component.text(trimmed, NamedTextColor.WHITE));
                if (targetOrNullForBroadcast == null) {
                    Bukkit.broadcast(msg);
                } else {
                    targetOrNullForBroadcast.sendMessage(msg);
                }
                sent++;
            }
            for (String log : actionLogs) {
                Component note = Component.text("[기록] " + log, NamedTextColor.YELLOW);
                if (targetOrNullForBroadcast == null) {
                    Bukkit.broadcast(note);
                } else {
                    targetOrNullForBroadcast.sendMessage(note);
                }
            }
        });
    }

    private void handleDirectQuestion(CommandSender sender, String question, boolean isPublic) {
        handleDirectQuestion(sender, question, isPublic, null);
    }

    private void handleDirectQuestion(CommandSender sender, String question, boolean isPublic, String forcedSearchMode) {
        if (question.isBlank()) {
            sender.sendMessage(Component.text("질문을 입력해줘! 예: /ai 여기 다이아 높이 몇임?", NamedTextColor.GRAY));
            return;
        }

        if (sender instanceof Player p && !p.hasPermission("chimemc.admin")) {
            long now = System.currentTimeMillis();
            long last = playerCooldowns.getOrDefault(p.getUniqueId(), 0L);
            long waitSec = playerCooldownSec - ((now - last) / 1000L);
            if (waitSec > 0) {
                p.sendMessage(Component.text("잠깐만! " + waitSec + "초 뒤에 다시 물어봐.", NamedTextColor.GRAY));
                return;
            }
            playerCooldowns.put(p.getUniqueId(), now);
        }

        if (!concurrencyLimit.tryAcquire()) {
            sender.sendMessage(Component.text("지금 다른 질문 처리 중이야, 잠시만 기다려줘!", NamedTextColor.GRAY));
            return;
        }

        PersonaPreset preset = activePreset;
        Player playerSender = (sender instanceof Player p) ? p : null;
        if (playerSender != null && thinkingActionbar) {
            String barText = forcedSearchMode != null
                    ? (preset.botName() + " 검색 중...")
                    : (preset.botName() + " 생각 중...");
            Bukkit.getScheduler().runTask(this, () ->
                    playerSender.sendActionBar(Component.text(barText, NamedTextColor.AQUA)));
        }

        CompletableFuture<ContextBuilder.PlayerSnapshot> snapFuture = new CompletableFuture<>();
        Runnable captureTask = () -> {
            if (playerSender != null) {
                snapFuture.complete(ContextBuilder.capturePlayer(playerSender));
            } else {
                snapFuture.complete(new ContextBuilder.PlayerSnapshot(ContextBuilder.captureServerOverview(), ""));
            }
        };
        if (Bukkit.isPrimaryThread()) {
            captureTask.run();
        } else {
            Bukkit.getScheduler().runTask(this, captureTask);
        }

        snapFuture.thenCompose(snap -> {
            String sys = buildSystemPrompt(snap.summaryText());
            String userPrompt = sender.getName() + "의 질문: " + question;

            if (forcedSearchMode != null && searchEnabled) {
                CompletableFuture<String> searchFut = "WIKI".equalsIgnoreCase(forcedSearchMode)
                        ? webSearch.searchMinecraftWiki(question)
                        : webSearch.searchAll(question);
                return searchFut.thenCompose(searchResult -> {
                    String enrichedUser = userPrompt + "\n\n[실시간 검색 결과]\n" + searchResult
                            + "\n\n위 검색 결과를 근거로 현재 말투 그대로 짧게 답해라. (검색 태그 쓰지 마라)";
                    List<LlmClient.ChatMessage> msgs = List.of(
                            new LlmClient.ChatMessage("system", sys),
                            new LlmClient.ChatMessage("user", enrichedUser)
                    );
                    int tok = Math.max(100, preset.maxTokens() != null ? preset.maxTokens() : 90);
                    return llm.chat(msgs, tok, preset.temperature())
                            .thenApply(raw -> new Object[]{raw, snap});
                });
            }

            return callLlmWithAutoSearch(preset, sys, userPrompt, question, playerSender)
                    .thenApply(raw -> new Object[]{raw, snap});
        }).whenComplete((res, ex) -> {
            concurrencyLimit.release();
            if (ex != null) {
                getLogger().warning("LLM error: " + ex.getMessage());
                Bukkit.getScheduler().runTask(this, () ->
                        sender.sendMessage(prefixComponent().append(
                                Component.text("지금 데스크탑 AI 서버가 꺼져 있거나 응답이 없어.", NamedTextColor.RED))));
                return;
            }
            String raw = (String) res[0];
            ContextBuilder.PlayerSnapshot snap = (ContextBuilder.PlayerSnapshot) res[1];
            ProcessedOutput processed = processAllTags(raw, sender.getName(), snap.coordText());
            if (processed.cleanedText().isEmpty() && processed.actionLogs().isEmpty()) {
                return;
            }
            if (isPublic) {
                historyStore.recordChat(preset.botName(), processed.cleanedText(), chatHistorySize);
                lastBotSpokeMs.set(System.currentTimeMillis());
                followupTurns.set(0);
            }
            sendBotLines(isPublic ? null : sender, processed.cleanedText(), processed.actionLogs());
        });
    }

    @EventHandler(priority = EventPriority.MONITOR, ignoreCancelled = true)
    public void onAsyncChat(AsyncChatEvent event) {
        Player player = event.getPlayer();
        String msg = PLAIN.serialize(event.message()).trim();
        if (msg.isEmpty()) return;

        historyStore.recordChat(player.getName(), msg, chatHistorySize);
        lastAnyChatMs.set(System.currentTimeMillis());

        // 1. Direct trigger prefixes
        String lower = msg.toLowerCase(Locale.ROOT);
        List<String> allTriggers = new ArrayList<>(triggers);
        String activeName = currentBotName();
        if (allTriggers.stream().noneMatch(t -> t.equalsIgnoreCase(activeName))) {
            allTriggers.add(activeName);
            allTriggers.add("@" + activeName);
        }

        for (String trig : allTriggers) {
            String tLower = trig.toLowerCase(Locale.ROOT);
            if (lower.startsWith(tLower)) {
                String rest = msg.substring(trig.length()).trim();
                if (rest.startsWith(",") || rest.startsWith(":")) {
                    rest = rest.substring(1).trim();
                } else if (rest.startsWith("아") || rest.startsWith("야")) {
                    rest = msg;
                }
                if (rest.isEmpty()) rest = "뭐함?";
                // Cancel any pending debounce burst since user directly called the bot
                clearPendingBurst();
                handleDirectQuestion(player, rest, replyPublic);
                return;
            }
        }

        // 2. Link auto-summary (YouTube / web URLs)
        if (searchEnabled && summarizeLinksEnabled && !isQuiet()) {
            String url = WebSearchService.extractFirstUrl(msg);
            if (url != null) {
                long now = System.currentTimeMillis();
                if ((now - lastLinkSummaryMs.get()) >= 15_000L && concurrencyLimit.tryAcquire()) {
                    lastLinkSummaryMs.set(now);
                    clearPendingBurst();
                    handleLinkSummary(player, msg, url);
                    return;
                }
            }
        }

        // 3. Debounced ambient chat ("채팅 묶어 읽기 + 자율 끼어들기 + 자동 검색")
        if (!autoChatEnabled || isQuiet()) return;

        synchronized (burstLock) {
            burstMessages.add(player.getName() + ": " + msg);
            if (burstMessages.size() > 6) {
                burstMessages.remove(0);
            }
            burstLastPlayerId = player.getUniqueId();
            burstLastPlayerName = player.getName();

            if (pendingDebounceTask != null) {
                pendingDebounceTask.cancel();
            }
            long delayTicks = Math.max(6L, autoDebounceMs / 50L);
            pendingDebounceTask = Bukkit.getScheduler().runTaskLater(this, this::flushAutonomousBurst, delayTicks);
        }
    }

    private void clearPendingBurst() {
        synchronized (burstLock) {
            if (pendingDebounceTask != null) {
                pendingDebounceTask.cancel();
                pendingDebounceTask = null;
            }
            burstMessages.clear();
            burstLastPlayerId = null;
            burstLastPlayerName = null;
        }
    }

    private void handleLinkSummary(Player player, String chatMsg, String url) {
        PersonaPreset preset = activePreset;
        webSearch.fetchUrlMetadata(url).thenCompose(meta -> {
            if (meta == null || meta.isBlank()) {
                return CompletableFuture.completedFuture("");
            }
            String sys = buildSystemPrompt(null);
            String userPrompt = "[채팅 링크 요약] " + player.getName() + "이(가) 채팅에 링크를 올렸어 (" + chatMsg + ").\n"
                    + meta + "\n위 링크가 무슨 내용인지 현재 말투 그대로 짧게 한 문장으로 요약/반응해줘.";
            return llm.chat(List.of(
                    new LlmClient.ChatMessage("system", sys),
                    new LlmClient.ChatMessage("user", userPrompt)
            ), preset.maxTokens(), preset.temperature());
        }).whenComplete((reply, ex) -> {
            concurrencyLimit.release();
            if (ex != null || reply == null || reply.isBlank()) return;
            ProcessedOutput processed = processAllTags(reply, player.getName(), "");
            if (processed.cleanedText().isEmpty()) return;
            historyStore.recordChat(preset.botName(), processed.cleanedText(), chatHistorySize);
            lastBotSpokeMs.set(System.currentTimeMillis());
            followupTurns.set(0);
            sendBotLines(null, processed.cleanedText(), List.of());
        });
    }

    /**
     * Runs on main server thread after debounce quiet period expires.
     */
    private void flushAutonomousBurst() {
        List<String> lines;
        UUID lastUid;
        String lastName;
        synchronized (burstLock) {
            pendingDebounceTask = null;
            if (burstMessages.isEmpty()) return;
            lines = new ArrayList<>(burstMessages);
            lastUid = burstLastPlayerId;
            lastName = burstLastPlayerName;
            burstMessages.clear();
            burstLastPlayerId = null;
            burstLastPlayerName = null;
        }

        if (!autoChatEnabled || isQuiet()) return;
        String combinedText = String.join("\n", lines);
        String rawOnly = combinedText.replaceAll("(?m)^[^:]+:\\s*", "").trim();
        if (rawOnly.length() < autoMinLen) return;

        long now = System.currentTimeMillis();
        boolean inFollowup = (now - lastBotSpokeMs.get()) < (followupWindowSec * 1000L)
                && followupTurns.get() < maxFollowupTurns;
        boolean looksLikeQuestion = rawOnly.contains("?") || rawOnly.contains("어떻게")
                || rawOnly.contains("어디") || rawOnly.contains("몇") || rawOnly.contains("누구")
                || rawOnly.contains("누가") || rawOnly.contains("뭐임") || rawOnly.contains("왜");
        long effectiveCooldownMs = looksLikeQuestion
                ? Math.max(10_000L, (autoChatCooldownSec * 1000L) / 2L)
                : (autoChatCooldownSec * 1000L);
        boolean cooldownPassed = (now - lastAutoSpokeMs.get()) >= effectiveCooldownMs;

        if (!inFollowup && !cooldownPassed) return;
        if (!concurrencyLimit.tryAcquire()) return;

        Player speaker = lastUid != null ? Bukkit.getPlayer(lastUid) : null;
        ContextBuilder.PlayerSnapshot snap = (speaker != null && speaker.isOnline())
                ? ContextBuilder.capturePlayer(speaker)
                : new ContextBuilder.PlayerSnapshot(ContextBuilder.captureServerOverview(), "");

        PersonaPreset preset = activePreset;
        String sys = buildSystemPrompt(snap.summaryText());
        String userPrompt = (inFollowup
                ? "[자율 티키타카] 방금 네가 한 말 직후 채팅:\n" + combinedText
                  + "\n너한테 대꾸하거나 이어가는 말이면 현재 말투 그대로 짧게 받아쳐주고, 자기들끼리 하는 말이면 정확히 SKIP 만 출력해."
                : "[자율 끼어들기 판단] 방금 올라온 채팅:\n" + combinedText
                  + "\n마크 질문·시선/장비 모순(예: 철곡으로 흑요석 보기)·탐정 로그 질문·드립 치기 딱 좋은 타이밍이면 현재 말투 그대로 짧게 한 문장으로 끼어들어 (최신 마크/외부 정보가 필요하면 [[WIKI:...]] 또는 [[SEARCH:...]] 사용 가능). "
                  + "평범한 잡담이거나 굳이 끼어들 필요 없으면 다른 말 없이 정확히 SKIP 만 출력해.");

        callLlmWithAutoSearch(preset, sys, userPrompt, rawOnly, speaker).whenComplete((raw, ex) -> {
            concurrencyLimit.release();
            if (ex != null || raw == null || raw.isBlank()) return;
            String upper = raw.trim().toUpperCase(Locale.ROOT);
            if (upper.equals("SKIP") || upper.startsWith("SKIP ") || upper.startsWith("SKIP\n") || upper.startsWith("SKIP.")) {
                return;
            }
            ProcessedOutput processed = processAllTags(raw, lastName != null ? lastName : "SERVER", snap.coordText());
            if (processed.cleanedText().isEmpty()) return;

            long t = System.currentTimeMillis();
            lastBotSpokeMs.set(t);
            if (inFollowup) {
                followupTurns.incrementAndGet();
            } else {
                lastAutoSpokeMs.set(t);
                followupTurns.set(0);
            }
            historyStore.recordChat(preset.botName(), processed.cleanedText(), chatHistorySize);
            sendBotLines(null, processed.cleanedText(), processed.actionLogs());
        });
    }

    // ==================== Detective Log Listeners ====================

    @EventHandler(priority = EventPriority.MONITOR, ignoreCancelled = true)
    public void onInventoryOpen(InventoryOpenEvent event) {
        if (!detectiveEnabled) return;
        if (!(event.getPlayer() instanceof Player p)) return;
        InventoryType type = event.getInventory().getType();
        if (!TRACKED_CONTAINERS.contains(type)) return;
        Location loc = event.getInventory().getLocation();
        if (loc == null || loc.getWorld() == null) return;

        String dim = ContextBuilder.formatDimension(loc.getWorld().getEnvironment());
        int x = loc.getBlockX(), y = loc.getBlockY(), z = loc.getBlockZ();
        String key = p.getUniqueId() + ":" + dim + ":" + x + "," + y + "," + z;
        String msg = p.getName() + " " + type.name().toLowerCase(Locale.ROOT) + " 열음 @ " + dim + " " + x + "," + y + "," + z;
        detectiveLog.record(msg, key, 30_000L);
    }

    @EventHandler(priority = EventPriority.MONITOR, ignoreCancelled = true)
    public void onEntityExplode(EntityExplodeEvent event) {
        if (!detectiveEnabled) return;
        Location loc = event.getLocation();
        if (loc.getWorld() == null) return;

        String cause = event.getEntityType().getKey().getKey();
        String dim = ContextBuilder.formatDimension(loc.getWorld().getEnvironment());
        int blocks = event.blockList().size();

        Player nearest = null;
        double minDist = 20.0;
        for (Player p : loc.getWorld().getPlayers()) {
            double d = p.getLocation().distance(loc);
            if (d < minDist) {
                minDist = d;
                nearest = p;
            }
        }
        String nearStr = nearest != null ? ("근처: " + nearest.getName() + "(" + Math.round(minDist) + "m)") : "근처 플레이어 없음";
        String msg = cause + " 폭발 @ " + dim + " " + loc.getBlockX() + "," + loc.getBlockY() + "," + loc.getBlockZ()
                + " (블록 " + blocks + "개 파괴, " + nearStr + ")";
        detectiveLog.record(msg, null, 0);
    }

    @EventHandler(priority = EventPriority.MONITOR, ignoreCancelled = true)
    public void onBlockBreak(BlockBreakEvent event) {
        if (!detectiveEnabled) return;
        Block b = event.getBlock();
        Material m = b.getType();
        if (!isNotableBlock(m)) return;

        Player p = event.getPlayer();
        Location loc = b.getLocation();
        String dim = ContextBuilder.formatDimension(loc.getWorld().getEnvironment());
        String key = p.getUniqueId() + ":break:" + m.name();
        String msg = p.getName() + " " + m.getKey().getKey() + " 파괴 @ " + dim + " "
                + loc.getBlockX() + "," + loc.getBlockY() + "," + loc.getBlockZ();
        detectiveLog.record(msg, key, 10_000L);
    }

    private static boolean isNotableBlock(Material m) {
        if (Tag.BEDS.isTagged(m) || Tag.SHULKER_BOXES.isTagged(m)) return true;
        return switch (m) {
            case CHEST, TRAPPED_CHEST, ENDER_CHEST, BARREL, BEACON, ENCHANTING_TABLE,
                 ANVIL, CHIPPED_ANVIL, DAMAGED_ANVIL, SPAWNER, DRAGON_EGG,
                 DIAMOND_ORE, DEEPSLATE_DIAMOND_ORE, ANCIENT_DEBRIS, OBSIDIAN, CRYING_OBSIDIAN,
                 RESPAWN_ANCHOR, BREWING_STAND -> true;
            default -> false;
        };
    }

    // ==================== Game Event Reaction Listeners ====================

    @EventHandler(priority = EventPriority.MONITOR, ignoreCancelled = true)
    public void onPlayerDeath(PlayerDeathEvent event) {
        Player p = event.getEntity();
        String deathMsg = event.deathMessage() != null ? PLAIN.serialize(event.deathMessage()) : p.getName() + " died";
        int todayCount = historyStore.incrementTodayDeath(p.getName());
        String richSummary = ContextBuilder.captureDeathContext(p, deathMsg, todayCount);
        historyStore.recordEvent(richSummary, eventHistorySize);

        if (!deathEventEnabled || isQuiet()) return;
        long now = System.currentTimeMillis();
        if ((now - lastDeathReactMs.get()) < (deathCooldownSec * 1000L)) return;
        if (!concurrencyLimit.tryAcquire()) return;
        lastDeathReactMs.set(now);

        PersonaPreset preset = activePreset;
        String sys = buildSystemPrompt(ContextBuilder.captureServerOverview());
        String prompt = "[사망 이벤트] " + richSummary
                + "\n갑옷·인벤·날린 레벨·사망 횟수 중 웃긴 포인트 하나만 짚어서 현재 말투로 짧게 한 문장만 쳐줘.";
        llm.chat(List.of(
                new LlmClient.ChatMessage("system", sys),
                new LlmClient.ChatMessage("user", prompt)
        ), preset.maxTokens(), preset.temperature()).whenComplete((reply, ex) -> {
            concurrencyLimit.release();
            if (ex != null || reply == null || reply.isBlank()) return;
            ProcessedOutput processed = processAllTags(reply, p.getName(), "");
            if (processed.cleanedText().isEmpty()) return;
            historyStore.recordChat(preset.botName(), processed.cleanedText(), chatHistorySize);
            lastBotSpokeMs.set(System.currentTimeMillis());
            followupTurns.set(0);
            sendBotLines(null, processed.cleanedText(), List.of());
        });
    }

    @EventHandler(priority = EventPriority.MONITOR, ignoreCancelled = true)
    public void onTotemPop(EntityResurrectEvent event) {
        if (!(event.getEntity() instanceof Player p)) return;
        Location loc = p.getLocation();
        String dim = ContextBuilder.formatDimension(loc.getWorld().getEnvironment());
        String summary = p.getName() + " 불사의 토템 발동! @ " + dim + " Y=" + loc.getBlockY();
        historyStore.recordEvent(summary, eventHistorySize);

        if (!totemEventEnabled || isQuiet()) return;
        long now = System.currentTimeMillis();
        if ((now - lastTotemReactMs.get()) < (totemCooldownSec * 1000L)) return;
        if (!concurrencyLimit.tryAcquire()) return;
        lastTotemReactMs.set(now);

        PersonaPreset preset = activePreset;
        ContextBuilder.PlayerSnapshot snap = ContextBuilder.capturePlayer(p);
        String sys = buildSystemPrompt(snap.summaryText());
        String prompt = "[토템 발동 이벤트] " + summary + "\n방금 죽을 뻔하다 토템 터진 거 현재 말투로 짧게 한 문장만 쳐줘.";
        llm.chat(List.of(
                new LlmClient.ChatMessage("system", sys),
                new LlmClient.ChatMessage("user", prompt)
        ), preset.maxTokens(), preset.temperature()).whenComplete((reply, ex) -> {
            concurrencyLimit.release();
            if (ex != null || reply == null || reply.isBlank()) return;
            ProcessedOutput processed = processAllTags(reply, p.getName(), snap.coordText());
            if (processed.cleanedText().isEmpty()) return;
            historyStore.recordChat(preset.botName(), processed.cleanedText(), chatHistorySize);
            lastBotSpokeMs.set(System.currentTimeMillis());
            followupTurns.set(0);
            sendBotLines(null, processed.cleanedText(), List.of());
        });
    }

    @EventHandler(priority = EventPriority.MONITOR)
    public void onAdvancement(PlayerAdvancementDoneEvent event) {
        Advancement adv = event.getAdvancement();
        if (adv.getKey().getKey().startsWith("recipes/")) return;
        AdvancementDisplay display = adv.getDisplay();
        if (display == null || !display.doesAnnounceToChat()) return;

        Player p = event.getPlayer();
        String title = PLAIN.serialize(display.title());
        String summary = p.getName() + " 도전과제 달성: [" + title + "]";
        historyStore.recordEvent(summary, eventHistorySize);

        if (!advEventEnabled || isQuiet()) return;
        long now = System.currentTimeMillis();
        if ((now - lastAdvReactMs.get()) < (advCooldownSec * 1000L)) return;
        if (!concurrencyLimit.tryAcquire()) return;
        lastAdvReactMs.set(now);

        PersonaPreset preset = activePreset;
        String sys = buildSystemPrompt(ContextBuilder.captureServerOverview());
        String prompt = "[도전과제 이벤트] " + summary + "\n현재 말투로 짧게 한 문장 리액션해줘.";
        llm.chat(List.of(
                new LlmClient.ChatMessage("system", sys),
                new LlmClient.ChatMessage("user", prompt)
        ), preset.maxTokens(), preset.temperature()).whenComplete((reply, ex) -> {
            concurrencyLimit.release();
            if (ex != null || reply == null || reply.isBlank()) return;
            ProcessedOutput processed = processAllTags(reply, p.getName(), "");
            if (processed.cleanedText().isEmpty()) return;
            historyStore.recordChat(preset.botName(), processed.cleanedText(), chatHistorySize);
            lastBotSpokeMs.set(System.currentTimeMillis());
            followupTurns.set(0);
            sendBotLines(null, processed.cleanedText(), List.of());
        });
    }

    @EventHandler(priority = EventPriority.MONITOR)
    public void onPlayerJoin(PlayerJoinEvent event) {
        Player p = event.getPlayer();
        historyStore.recordEvent(p.getName() + " 접속", eventHistorySize);

        if (firstJoinGuideEnabled && historyStore.markGuideSeenIfFirst(p.getUniqueId())) {
            Bukkit.getScheduler().runTaskLater(this, () -> {
                if (!p.isOnline()) return;
                sendFirstJoinGuide(p);
            }, 70L); // 3.5 seconds after join
        }

        if (!joinBriefingEnabled || isQuiet()) return;
        long now = System.currentTimeMillis();
        long last = joinCooldowns.getOrDefault(p.getUniqueId(), 0L);
        if ((now - last) < (joinCooldownMin * 60_000L)) return;
        joinCooldowns.put(p.getUniqueId(), now);

        Bukkit.getScheduler().runTaskLater(this, () -> {
            if (!p.isOnline()) return;
            if (!concurrencyLimit.tryAcquire()) return;
            PersonaPreset preset = activePreset;
            ContextBuilder.PlayerSnapshot snap = ContextBuilder.capturePlayer(p);
            String sys = buildSystemPrompt(snap.summaryText());
            String prompt = "[접속 브리핑] " + p.getName() + "이(가) 서버에 방금 들어왔어. "
                    + "최근 서버 사건과 현재 접속자/장비를 보고 현재 말투로 짧게 한 문장 인사/브리핑해줘.";
            llm.chat(List.of(
                    new LlmClient.ChatMessage("system", sys),
                    new LlmClient.ChatMessage("user", prompt)
            ), preset.maxTokens(), preset.temperature()).whenComplete((reply, ex) -> {
                concurrencyLimit.release();
                if (ex != null || reply == null || reply.isBlank()) return;
                ProcessedOutput processed = processAllTags(reply, p.getName(), snap.coordText());
                if (processed.cleanedText().isEmpty()) return;
                historyStore.recordChat(preset.botName(), processed.cleanedText(), chatHistorySize);
                lastBotSpokeMs.set(System.currentTimeMillis());
                sendBotLines(null, processed.cleanedText(), List.of());
            });
        }, 40L);
    }

    @EventHandler(priority = EventPriority.MONITOR)
    public void onPlayerQuit(PlayerQuitEvent event) {
        historyStore.recordEvent(event.getPlayer().getName() + " 퇴장", eventHistorySize);
    }

    // ==================== Commands ====================

    @Override
    public boolean onCommand(CommandSender sender, Command command, String label, String[] args) {
        if (!sender.hasPermission("chimemc.use")) {
            sender.sendMessage(Component.text("권한이 없습니다.", NamedTextColor.RED));
            return true;
        }

        if (command.getName().equalsIgnoreCase("aip")) {
            handleDirectQuestion(sender, String.join(" ", args).trim(), false);
            return true;
        }

        if (args.length == 0) {
            sendHelp(sender);
            return true;
        }

        String sub = args[0].toLowerCase(Locale.ROOT);
        switch (sub) {
            case "help", "?", "도움말", "사용법" -> {
                sendHelp(sender);
                return true;
            }
            case "p", "private" -> {
                String q = args.length > 1 ? String.join(" ", Arrays.copyOfRange(args, 1, args.length)) : "";
                handleDirectQuestion(sender, q, false);
                return true;
            }
            case "search", "s", "검색" -> {
                if (!searchEnabled) {
                    sender.sendMessage(Component.text("웹 검색 기능이 꺼져 있어.", NamedTextColor.RED));
                    return true;
                }
                String q = args.length > 1 ? String.join(" ", Arrays.copyOfRange(args, 1, args.length)) : "";
                handleDirectQuestion(sender, q, replyPublic, "SEARCH");
                return true;
            }
            case "wiki", "w", "위키" -> {
                if (!searchEnabled) {
                    sender.sendMessage(Component.text("웹 검색 기능이 꺼져 있어.", NamedTextColor.RED));
                    return true;
                }
                String q = args.length > 1 ? String.join(" ", Arrays.copyOfRange(args, 1, args.length)) : "";
                handleDirectQuestion(sender, q, replyPublic, "WIKI");
                return true;
            }
            case "style", "mode", "preset", "말투" -> {
                handleStyleCommand(sender, Arrays.copyOfRange(args, 1, args.length));
                return true;
            }
            case "teach", "knowledge", "학습" -> {
                handleTeachCommand(sender, Arrays.copyOfRange(args, 1, args.length));
                return true;
            }
            case "forget", "잊어" -> {
                if (args.length < 2) {
                    sender.sendMessage(Component.text("사용법: /ai forget <주제>", NamedTextColor.GRAY));
                    return true;
                }
                String topic = String.join(" ", Arrays.copyOfRange(args, 1, args.length));
                if (knowledgeStore.forget(topic)) {
                    sender.sendMessage(Component.text("[지식 삭제] '" + topic + "' 잊었어.", NamedTextColor.YELLOW));
                } else {
                    sender.sendMessage(Component.text("'" + topic + "' 지식을 못 찾았어.", NamedTextColor.RED));
                }
                return true;
            }
            case "log", "detective", "탐정" -> {
                int count = 10;
                if (args.length >= 2) {
                    try {
                        count = Math.min(30, Math.max(1, Integer.parseInt(args[1])));
                    } catch (NumberFormatException ignored) {
                    }
                }
                List<String> recent = detectiveLog.getRecent(count);
                if (recent.isEmpty()) {
                    sender.sendMessage(Component.text("기록된 탐정 로그가 없어.", NamedTextColor.GRAY));
                    return true;
                }
                sender.sendMessage(Component.text("=== 최근 탐정 로그 (" + recent.size() + "건) ===", NamedTextColor.GOLD));
                for (String line : recent) {
                    sender.sendMessage(Component.text(line, NamedTextColor.GRAY));
                }
                return true;
            }
            case "info" -> {
                String info = (sender instanceof Player p)
                        ? ContextBuilder.capturePlayer(p).summaryText()
                        : ContextBuilder.captureServerOverview();
                sender.sendMessage(Component.text("=== AI가 지금 보는 내 상태 ===", NamedTextColor.GOLD));
                for (String line : info.split("\n")) {
                    sender.sendMessage(Component.text(line, NamedTextColor.GRAY));
                }
                return true;
            }
            case "heartbeat", "hb", "하트비트" -> {
                handleHeartbeatCommand(sender, Arrays.copyOfRange(args, 1, args.length));
                return true;
            }
            case "memory", "기억" -> {
                handleMemoryCommand(sender, Arrays.copyOfRange(args, 1, args.length));
                return true;
            }
            case "reload" -> {
                if (!sender.hasPermission("chimemc.admin")) {
                    sender.sendMessage(Component.text("관리자(OP)만 리로드할 수 있어.", NamedTextColor.RED));
                    return true;
                }
                loadSettings();
                scheduleHeartbeatTask();
                memoStore.load();
                knowledgeStore.load();
                agentMemory.load();
                sender.sendMessage(prefixComponent().append(Component.text(
                        "설정 리로드 완료! 현재 프리셋: " + activePreset.id() + " (" + activePreset.label() + ")",
                        NamedTextColor.GREEN)));
                return true;
            }
            case "clear" -> {
                historyStore.clearChat();
                sender.sendMessage(prefixComponent().append(Component.text("최근 채팅 기억을 싹 비웠어.", NamedTextColor.YELLOW)));
                return true;
            }
            case "quiet", "mute" -> {
                if (args.length >= 2) {
                    try {
                        int min = Integer.parseInt(args[1]);
                        if (min <= 0) {
                            quietUntilMs.set(0);
                            Bukkit.broadcast(prefixComponent().append(Component.text("자율 채팅 다시 켰어.", NamedTextColor.GREEN)));
                        } else {
                            quietUntilMs.set(System.currentTimeMillis() + (min * 60_000L));
                            Bukkit.broadcast(prefixComponent().append(Component.text(min + "분 동안 조용히 있을게. (/ai 부르면 대답함)", NamedTextColor.YELLOW)));
                        }
                        return true;
                    } catch (NumberFormatException ignored) {
                    }
                }
                if (isQuiet()) {
                    quietUntilMs.set(0);
                    Bukkit.broadcast(prefixComponent().append(Component.text("자율 채팅/리액션 다시 켰어!", NamedTextColor.GREEN)));
                } else {
                    quietUntilMs.set(Long.MAX_VALUE);
                    Bukkit.broadcast(prefixComponent().append(Component.text("오케이 입 닫고 있을게. (/ai로 부를 때만 대답)", NamedTextColor.YELLOW)));
                }
                return true;
            }
            case "status" -> {
                sender.sendMessage(Component.text("LLM 서버 상태 확인 중...", NamedTextColor.GRAY));
                llm.checkHealth().thenAccept(health -> Bukkit.getScheduler().runTask(this, () -> {
                    sender.sendMessage(prefixComponent().append(Component.text(
                            "상태: " + health
                                    + " | 말투: " + activePreset.id() + "(" + activePreset.label() + ")"
                                    + " | 하트비트: " + (heartbeatEnabled && !isQuiet() ? "ON(" + heartbeatIntervalSec + "s)" : "OFF")
                                    + " | 검색: " + (searchEnabled ? (autoSearchEnabled ? "자동+수동" : "수동") : "OFF")
                                    + " | 기억: " + agentMemory.size()
                                    + " | 메모: " + memoStore.size()
                                    + " | 탐정: " + detectiveLog.size(),
                            NamedTextColor.AQUA)));
                }));
                return true;
            }
            case "memo" -> {
                handleMemoCommand(sender, Arrays.copyOfRange(args, 1, args.length));
                return true;
            }
            default -> {
                handleDirectQuestion(sender, String.join(" ", args).trim(), replyPublic);
                return true;
            }
        }
    }

    private void sendFirstJoinGuide(Player p) {
        p.sendMessage(Component.text("━━━━━━━━━━━━━━━━━━━━━━━━━━━━━━━━━━", NamedTextColor.DARK_GRAY));
        p.sendMessage(prefixComponent().append(Component.text(
                "이 서버엔 AI 친구가 같이 놀고 있어! 일반 채팅으로 떠들어도 눈치껏 끼어들고, 시선·좌표·장비 다 보고 답해줌.",
                NamedTextColor.WHITE)));
        p.sendMessage(Component.text("  • 질문: ", NamedTextColor.GRAY)
                .append(Component.text("/ai <질문>", NamedTextColor.AQUA))
                .append(Component.text("  • 비밀질문: ", NamedTextColor.GRAY))
                .append(Component.text("/aip <질문>", NamedTextColor.AQUA))
                .append(Component.text("  • 그냥 채팅: ", NamedTextColor.GRAY))
                .append(Component.text("@ai ...", NamedTextColor.AQUA)));
        Component buttons = Component.text("  ")
                .append(Component.text("[사용법 전체 보기]", NamedTextColor.YELLOW)
                        .clickEvent(ClickEvent.runCommand("/ai help"))
                        .hoverEvent(HoverEvent.showText(Component.text("클릭: /ai help 실행", NamedTextColor.GRAY))))
                .append(Component.text("   "))
                .append(Component.text("[말투 바꾸기]", NamedTextColor.GREEN)
                        .clickEvent(ClickEvent.runCommand("/ai style"))
                        .hoverEvent(HoverEvent.showText(Component.text("클릭: /ai style 실행", NamedTextColor.GRAY))))
                .append(Component.text("   "))
                .append(Component.text("[AI가 보는 내 상태]", NamedTextColor.AQUA)
                        .clickEvent(ClickEvent.runCommand("/ai info"))
                        .hoverEvent(HoverEvent.showText(Component.text("클릭: /ai info 실행", NamedTextColor.GRAY))));
        p.sendMessage(buttons);
        p.sendMessage(Component.text("━━━━━━━━━━━━━━━━━━━━━━━━━━━━━━━━━━", NamedTextColor.DARK_GRAY));
    }

    private void sendHelp(CommandSender sender) {
        sender.sendMessage(Component.text("━━━━━━ ", NamedTextColor.DARK_GRAY)
                .append(prefixComponent())
                .append(Component.text("사용법 (현재 말투: " + activePreset.label() + ") ━━━━━━", NamedTextColor.GOLD)));

        sender.sendMessage(helpLine("/ai <질문>", "전체 채팅으로 질문 (좌표·시선·인벤 자동 인식)", "/ai ", false));
        sender.sendMessage(helpLine("/aip <질문>", "나만 보이게 비밀 질문", "/aip ", false));
        sender.sendMessage(helpLine("@ai <말>", "일반 채팅에서 바로 부르기 (안 불러도 눈치껏 끼어듦)", null, false));
        sender.sendMessage(helpLine("/ai style", "말투 프리셋 목록 보기 & 클릭해서 변경", "/ai style", true));
        sender.sendMessage(helpLine("/ai wiki <검색>", "마크 위키(26.3 포함) 실시간 검색", "/ai wiki ", false));
        sender.sendMessage(helpLine("/ai search <키워드>", "위키백과·구글 뉴스 검색 (링크 올리면 자동 요약)", "/ai search ", false));
        sender.sendMessage(helpLine("/ai memo", "서버 공용 좌표/메모 보기·저장·삭제", "/ai memo", true));
        sender.sendMessage(helpLine("/ai teach <주제> <내용>", "서버 밈·별명·규칙 학습 (/ai forget <주제>로 삭제)", "/ai teach ", false));
        sender.sendMessage(helpLine("/ai log [개수]", "미니 탐정 로그 (상자 열기·폭발·중요블록 파괴)", "/ai log", true));
        sender.sendMessage(helpLine("/ai heartbeat [now|on|off]", "자율 관찰 하트비트 제어 및 즉시 관찰 실행", "/ai heartbeat status", true));
        sender.sendMessage(helpLine("/ai memory [clear]", "AI가 스스로 축적한 플레이어 관찰 기억 보기", "/ai memory", true));
        sender.sendMessage(helpLine("/ai info", "AI가 지금 보고 있는 내 상태 확인", "/ai info", true));
        sender.sendMessage(helpLine("/ai quiet [분]", "자율 채팅/리액션 끄기·켜기 (또는 N분 음소거)", "/ai quiet", true));
        sender.sendMessage(helpLine("/ai status", "AI 서버 연결·모델·메모 상태 확인", "/ai status", true));
    }

    private Component helpLine(String cmd, String desc, String clickCmd, boolean runDirectly) {
        Component cmdComp = Component.text("• " + cmd, NamedTextColor.AQUA);
        if (clickCmd != null) {
            cmdComp = cmdComp
                    .clickEvent(runDirectly ? ClickEvent.runCommand(clickCmd) : ClickEvent.suggestCommand(clickCmd))
                    .hoverEvent(HoverEvent.showText(Component.text(
                            runDirectly ? "클릭해서 바로 실행" : "클릭해서 채팅창에 입력", NamedTextColor.YELLOW)));
        }
        return cmdComp.append(Component.text(" - " + desc, NamedTextColor.GRAY));
    }

    private void handleHeartbeatCommand(CommandSender sender, String[] args) {
        if (args.length == 0 || args[0].equalsIgnoreCase("status")) {
            long agoSec = lastHeartbeatSpokeMs.get() == 0 ? -1 : (System.currentTimeMillis() - lastHeartbeatSpokeMs.get()) / 1000L;
            sender.sendMessage(prefixComponent().append(Component.text(
                    "하트비트: " + (heartbeatEnabled ? "ON" : "OFF")
                            + " (주기 " + heartbeatIntervalSec + "초, 쿨타임 " + heartbeatCooldownSec + "초, 정적 " + heartbeatSilenceMin + "분)"
                            + " | 마지막 발화: " + (agoSec < 0 ? "없음" : agoSec + "초 전")
                            + " | 최근 신호: " + lastHeartbeatSummary,
                    NamedTextColor.AQUA)));
            return;
        }
        String act = args[0].toLowerCase(Locale.ROOT);
        switch (act) {
            case "on" -> {
                heartbeatEnabled = true;
                getConfig().set("heartbeat.enabled", true);
                saveConfig();
                Bukkit.broadcast(prefixComponent().append(Component.text("자율 관찰 하트비트 켰어!", NamedTextColor.GREEN)));
            }
            case "off" -> {
                heartbeatEnabled = false;
                getConfig().set("heartbeat.enabled", false);
                saveConfig();
                Bukkit.broadcast(prefixComponent().append(Component.text("자율 관찰 하트비트 껐어.", NamedTextColor.YELLOW)));
            }
            case "now", "run", "tick" -> {
                sender.sendMessage(Component.text("실시간 하트비트 관찰 실행 중...", NamedTextColor.GRAY));
                runHeartbeatTick(true, sender);
            }
            default -> sender.sendMessage(Component.text("사용법: /ai heartbeat [status | now | on | off]", NamedTextColor.GRAY));
        }
    }

    private void handleMemoryCommand(CommandSender sender, String[] args) {
        if (args.length >= 1 && args[0].equalsIgnoreCase("clear")) {
            agentMemory.clear();
            sender.sendMessage(prefixComponent().append(Component.text("에이전트 자율 관찰 기억을 초기화했어.", NamedTextColor.YELLOW)));
            return;
        }
        List<AgentMemory.Note> list = agentMemory.list();
        if (list.isEmpty()) {
            sender.sendMessage(Component.text("아직 AI가 스스로 기록한 플레이어 관찰 기억이 없어.", NamedTextColor.GRAY));
            return;
        }
        sender.sendMessage(Component.text("=== AI 자율 관찰 기억 (" + list.size() + "개) ===", NamedTextColor.GOLD));
        for (AgentMemory.Note n : list) {
            sender.sendMessage(Component.text("• " + n.subject + ": ", NamedTextColor.LIGHT_PURPLE)
                    .append(Component.text(n.impression + " ", NamedTextColor.WHITE))
                    .append(Component.text("(" + n.updatedAt + ")", NamedTextColor.DARK_GRAY)));
        }
    }

    private void handleTeachCommand(CommandSender sender, String[] args) {
        if (args.length == 0 || args[0].equalsIgnoreCase("list")) {
            List<KnowledgeStore.Entry> list = knowledgeStore.list();
            if (list.isEmpty()) {
                sender.sendMessage(Component.text("등록된 서버 지식/밈이 없어. (/ai teach <주제> <내용>)", NamedTextColor.GRAY));
                return;
            }
            sender.sendMessage(Component.text("=== 서버 지식/밈 (" + list.size() + "개) ===", NamedTextColor.GOLD));
            for (KnowledgeStore.Entry e : list) {
                sender.sendMessage(Component.text("• " + e.topic + ": ", NamedTextColor.AQUA)
                        .append(Component.text(e.content + " ", NamedTextColor.WHITE))
                        .append(Component.text("(" + e.author + ")", NamedTextColor.DARK_GRAY)));
            }
            return;
        }
        if ((args[0].equalsIgnoreCase("del") || args[0].equalsIgnoreCase("remove")) && args.length >= 2) {
            String topic = String.join(" ", Arrays.copyOfRange(args, 1, args.length));
            if (knowledgeStore.forget(topic)) {
                sender.sendMessage(Component.text("[지식 삭제] '" + topic + "' 지웠어.", NamedTextColor.YELLOW));
            } else {
                sender.sendMessage(Component.text("'" + topic + "' 지식을 못 찾았어.", NamedTextColor.RED));
            }
            return;
        }
        if (args.length < 2) {
            sender.sendMessage(Component.text("사용법: /ai teach <주제> <내용> | /ai teach list | /ai forget <주제>", NamedTextColor.GRAY));
            return;
        }
        String topic = args[0];
        String content = String.join(" ", Arrays.copyOfRange(args, 1, args.length));
        knowledgeStore.teach(topic, content, sender.getName());
        Bukkit.broadcast(Component.text("[지식 학습] " + topic + " -> " + content, NamedTextColor.YELLOW));
    }

    private void handleStyleCommand(CommandSender sender, String[] args) {
        if (args.length == 0 || args[0].equalsIgnoreCase("list")) {
            sender.sendMessage(Component.text("=== 말투 프리셋 (클릭하거나 /ai style <이름>) ===", NamedTextColor.GOLD));
            for (PersonaPreset p : presets.values()) {
                boolean isActive = p.id().equals(activePreset.id());
                Component line = Component.text(isActive ? "▶ " : "  ", isActive ? NamedTextColor.GREEN : NamedTextColor.DARK_GRAY)
                        .append(Component.text("[" + p.id() + "] ", isActive ? NamedTextColor.GREEN : NamedTextColor.AQUA))
                        .append(Component.text(p.label() + " ", NamedTextColor.WHITE))
                        .append(Component.text("- " + p.description(), NamedTextColor.GRAY))
                        .clickEvent(ClickEvent.runCommand("/ai style " + p.id()))
                        .hoverEvent(HoverEvent.showText(Component.text("클릭해서 '" + p.label() + "' 말투로 변경", NamedTextColor.YELLOW)));
                sender.sendMessage(line);
            }
            return;
        }

        String requested = args[0].toLowerCase(Locale.ROOT);
        PersonaPreset target = presets.get(requested);
        if (target == null) {
            target = presets.values().stream()
                    .filter(p -> p.label().equalsIgnoreCase(requested) || p.label().contains(args[0]))
                    .findFirst().orElse(null);
        }
        if (target == null) {
            sender.sendMessage(Component.text("없는 프리셋이야! 가능한 목록: " + String.join(", ", presets.keySet()), NamedTextColor.RED));
            return;
        }

        activePreset = target;
        getConfig().set("persona.active-preset", target.id());
        saveConfig();
        historyStore.clearChat();

        Bukkit.broadcast(prefixComponent().append(Component.text(
                "말투 변경됨 -> [" + target.id() + "] " + target.label() + " (" + sender.getName() + ")",
                NamedTextColor.YELLOW)));
    }

    private void handleMemoCommand(CommandSender sender, String[] args) {
        if (args.length == 0 || args[0].equalsIgnoreCase("list")) {
            List<MemoStore.MemoEntry> list = memoStore.list();
            if (list.isEmpty()) {
                sender.sendMessage(Component.text("저장된 서버 메모/좌표가 없어. (/ai memo save 이름 [설명])", NamedTextColor.GRAY));
                return;
            }
            sender.sendMessage(Component.text("=== 서버 공용 메모 (" + list.size() + "개) ===", NamedTextColor.GOLD));
            for (MemoStore.MemoEntry e : list) {
                sender.sendMessage(Component.text("• " + e.name + ": ", NamedTextColor.YELLOW)
                        .append(Component.text(e.value + " ", NamedTextColor.WHITE))
                        .append(Component.text("(" + e.author + ", " + e.updatedAt + ")", NamedTextColor.DARK_GRAY)));
            }
            return;
        }
        String action = args[0].toLowerCase(Locale.ROOT);
        if (action.equals("save") && args.length >= 2) {
            String name = args[1];
            String val;
            if (args.length >= 3) {
                String extra = String.join(" ", Arrays.copyOfRange(args, 2, args.length));
                if (sender instanceof Player p) {
                    val = ContextBuilder.capturePlayer(p).coordText() + " (" + extra + ")";
                } else {
                    val = extra;
                }
            } else if (sender instanceof Player p) {
                val = ContextBuilder.capturePlayer(p).coordText();
            } else {
                sender.sendMessage(Component.text("내용을 입력해줘: /ai memo save <이름> <내용>", NamedTextColor.RED));
                return;
            }
            memoStore.put(name, val, sender.getName());
            Bukkit.broadcast(Component.text("[메모 저장] " + name + ": " + val, NamedTextColor.YELLOW));
            return;
        }
        if ((action.equals("del") || action.equals("delete") || action.equals("remove")) && args.length >= 2) {
            String name = args[1];
            if (memoStore.remove(name)) {
                sender.sendMessage(Component.text("[메모 삭제] " + name + " 지웠어.", NamedTextColor.YELLOW));
            } else {
                sender.sendMessage(Component.text("'" + name + "' 메모를 못 찾았어.", NamedTextColor.RED));
            }
            return;
        }
        sender.sendMessage(Component.text("사용법: /ai memo [list | save <이름> [설명] | del <이름>]", NamedTextColor.GRAY));
    }

    @Override
    public List<String> onTabComplete(CommandSender sender, Command command, String alias, String[] args) {
        if (command.getName().equalsIgnoreCase("aip")) return List.of();
        if (args.length == 1) {
            List<String> subs = List.of("help", "heartbeat", "memory", "search", "wiki", "style", "teach", "forget", "memo", "log", "info", "p", "quiet", "status", "clear", "reload");
            String prefix = args[0].toLowerCase(Locale.ROOT);
            return subs.stream().filter(s -> s.startsWith(prefix)).toList();
        }
        if (args.length == 2) {
            String sub = args[0].toLowerCase(Locale.ROOT);
            String prefix = args[1].toLowerCase(Locale.ROOT);
            if (sub.equals("heartbeat") || sub.equals("hb")) {
                return List.of("status", "now", "on", "off").stream().filter(s -> s.startsWith(prefix)).toList();
            }
            if (sub.equals("memory")) {
                return List.of("list", "clear").stream().filter(s -> s.startsWith(prefix)).toList();
            }
            if (sub.equals("style") || sub.equals("mode") || sub.equals("preset") || sub.equals("말투")) {
                List<String> opts = new ArrayList<>();
                opts.add("list");
                opts.addAll(presets.keySet());
                return opts.stream().filter(s -> s.startsWith(prefix)).toList();
            }
            if (sub.equals("memo")) {
                return List.of("list", "save", "del").stream().filter(s -> s.startsWith(prefix)).toList();
            }
            if (sub.equals("teach") || sub.equals("knowledge")) {
                return List.of("list", "del").stream().filter(s -> s.startsWith(prefix)).toList();
            }
            if (sub.equals("forget")) {
                return knowledgeStore.list().stream().map(e -> e.topic)
                        .filter(s -> s.toLowerCase(Locale.ROOT).startsWith(prefix)).toList();
            }
        }
        if (args.length == 3) {
            String sub = args[0].toLowerCase(Locale.ROOT);
            String prefix = args[2].toLowerCase(Locale.ROOT);
            if (sub.equals("memo") && args[1].equalsIgnoreCase("del")) {
                return memoStore.list().stream().map(e -> e.name)
                        .filter(s -> s.toLowerCase(Locale.ROOT).startsWith(prefix)).toList();
            }
            if (sub.equals("teach") && args[1].equalsIgnoreCase("del")) {
                return knowledgeStore.list().stream().map(e -> e.topic)
                        .filter(s -> s.toLowerCase(Locale.ROOT).startsWith(prefix)).toList();
            }
        }
        return List.of();
    }
}
