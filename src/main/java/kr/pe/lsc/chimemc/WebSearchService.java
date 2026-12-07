package kr.pe.lsc.chimemc;

import com.google.gson.JsonElement;
import com.google.gson.JsonObject;
import com.google.gson.JsonParser;
import org.w3c.dom.Document;
import org.w3c.dom.Element;
import org.w3c.dom.NodeList;

import javax.xml.parsers.DocumentBuilderFactory;
import java.io.ByteArrayInputStream;
import java.net.InetAddress;
import java.net.URI;
import java.net.URLEncoder;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.util.*;
import java.util.concurrent.CompletableFuture;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * Free, zero-API-key web & Minecraft Wiki search + safe URL/YouTube metadata fetcher.
 */
public class WebSearchService {
    private static final String USER_AGENT = "ChimeMC-Bot/2.0 (Paper26.3)";
    private static final Pattern URL_PATTERN = Pattern.compile("https?://[^\\s<>\"'\\)\\]]+", Pattern.CASE_INSENSITIVE);
    private static final Pattern TITLE_TAG = Pattern.compile("(?is)<title[^>]*>(.*?)</title>");
    private static final Pattern META_OG_TITLE = Pattern.compile("(?is)<meta[^>]+property=[\"']og:title[\"'][^>]+content=[\"']([^\"']+)[\"']");
    private static final Pattern META_DESC = Pattern.compile("(?is)<meta[^>]+(?:name=[\"']description[\"']|property=[\"']og:description[\"'])[^>]+content=[\"']([^\"']+)[\"']");

    private final HttpClient http;
    private volatile int timeoutSeconds = 6;

    public WebSearchService() {
        this.http = HttpClient.newBuilder()
                .connectTimeout(Duration.ofSeconds(4))
                .followRedirects(HttpClient.Redirect.NORMAL)
                .build();
    }

    public void setTimeoutSeconds(int seconds) {
        this.timeoutSeconds = Math.max(3, seconds);
    }

    public static String extractFirstUrl(String text) {
        if (text == null) return null;
        Matcher m = URL_PATTERN.matcher(text);
        if (!m.find()) return null;
        String url = m.group();
        // Strip trailing Korean/English punctuation
        while (!url.isEmpty() && ".,!?;:".indexOf(url.charAt(url.length() - 1)) >= 0) {
            url = url.substring(0, url.length() - 1);
        }
        return url;
    }

    /**
     * Fetches title + description for a public HTTP(S) URL or YouTube video via oEmbed.
     * Blocks localhost, private, link-local, and Tailscale CGNAT (100.64.0.0/10) addresses (SSRF guard).
     */
    public CompletableFuture<String> fetchUrlMetadata(String rawUrl) {
        return CompletableFuture.supplyAsync(() -> {
            try {
                URI uri = URI.create(rawUrl);
                String scheme = uri.getScheme();
                if (scheme == null || (!scheme.equalsIgnoreCase("http") && !scheme.equalsIgnoreCase("https"))) {
                    return null;
                }
                String host = uri.getHost();
                if (host == null || host.isBlank() || isBlockedHost(host)) {
                    return null;
                }
                return uri;
            } catch (Exception e) {
                return null;
            }
        }).thenCompose(uri -> {
            if (uri == null) return CompletableFuture.completedFuture("");
            String host = uri.getHost().toLowerCase(Locale.ROOT);
            if (host.contains("youtube.com") || host.equals("youtu.be")) {
                return fetchYoutubeOembed(rawUrl);
            }
            return fetchGenericHtmlMeta(uri);
        });
    }

    private CompletableFuture<String> fetchYoutubeOembed(String videoUrl) {
        String encoded = URLEncoder.encode(videoUrl, StandardCharsets.UTF_8);
        String apiUrl = "https://www.youtube.com/oembed?url=" + encoded + "&format=json";
        HttpRequest req = HttpRequest.newBuilder()
                .uri(URI.create(apiUrl))
                .timeout(Duration.ofSeconds(timeoutSeconds))
                .header("User-Agent", USER_AGENT)
                .GET()
                .build();
        return http.sendAsync(req, HttpResponse.BodyHandlers.ofString())
                .thenApply(resp -> {
                    if (resp.statusCode() < 200 || resp.statusCode() >= 300) return "";
                    JsonObject obj = JsonParser.parseString(resp.body()).getAsJsonObject();
                    String title = obj.has("title") ? obj.get("title").getAsString() : "";
                    String author = obj.has("author_name") ? obj.get("author_name").getAsString() : "";
                    if (title.isEmpty()) return "";
                    return "[유튜브 링크] 제목: " + title + (author.isEmpty() ? "" : " | 채널: " + author);
                })
                .exceptionally(ex -> "");
    }

    private CompletableFuture<String> fetchGenericHtmlMeta(URI uri) {
        HttpRequest req = HttpRequest.newBuilder()
                .uri(uri)
                .timeout(Duration.ofSeconds(timeoutSeconds))
                .header("User-Agent", USER_AGENT)
                .header("Accept", "text/html,application/xhtml+xml")
                .header("Accept-Language", "ko-KR,ko;q=0.9,en;q=0.8")
                .GET()
                .build();

        return http.sendAsync(req, HttpResponse.BodyHandlers.ofString(StandardCharsets.UTF_8))
                .thenApply(resp -> {
                    if (resp.statusCode() < 200 || resp.statusCode() >= 300) return "";
                    String body = resp.body();
                    if (body == null || body.isEmpty()) return "";
                    if (body.length() > 65536) body = body.substring(0, 65536);

                    String title = matchGroup(META_OG_TITLE, body);
                    if (title.isEmpty()) title = matchGroup(TITLE_TAG, body);
                    String desc = matchGroup(META_DESC, body);

                    title = cleanHtml(title, 160);
                    desc = cleanHtml(desc, 260);
                    if (title.isEmpty() && desc.isEmpty()) return "";
                    StringBuilder sb = new StringBuilder("[웹 링크] ");
                    if (!title.isEmpty()) sb.append("제목: ").append(title);
                    if (!desc.isEmpty()) sb.append(title.isEmpty() ? "" : " | ").append("요약: ").append(desc);
                    return sb.toString();
                })
                .exceptionally(ex -> "");
    }

    private static boolean isBlockedHost(String host) {
        String lower = host.toLowerCase(Locale.ROOT);
        if (lower.equals("localhost") || lower.endsWith(".local") || lower.endsWith(".internal")) {
            return true;
        }
        try {
            InetAddress[] addrs = InetAddress.getAllByName(host);
            for (InetAddress addr : addrs) {
                if (addr.isAnyLocalAddress() || addr.isLoopbackAddress()
                        || addr.isLinkLocalAddress() || addr.isSiteLocalAddress()
                        || addr.isMulticastAddress()) {
                    return true;
                }
                byte[] b = addr.getAddress();
                // Block Tailscale CGNAT 100.64.0.0/10
                if (b.length == 4 && (b[0] & 0xFF) == 100 && ((b[1] & 0xFF) >= 64 && (b[1] & 0xFF) <= 127)) {
                    return true;
                }
            }
            return false;
        } catch (Exception e) {
            return true;
        }
    }

    private static String matchGroup(Pattern p, String text) {
        Matcher m = p.matcher(text);
        return m.find() ? m.group(1) : "";
    }

    private static String cleanHtml(String s, int maxLen) {
        if (s == null) return "";
        String out = s.replaceAll("<[^>]+>", " ")
                .replace("&amp;", "&")
                .replace("&lt;", "<")
                .replace("&gt;", ">")
                .replace("&quot;", "\"")
                .replace("&#39;", "'")
                .replace("&nbsp;", " ")
                .replaceAll("\\s+", " ")
                .trim();
        return out.length() > maxLen ? out.substring(0, maxLen) + "..." : out;
    }

    /**
     * Searches Korean + English Minecraft Wiki in parallel (both intro extracts and mid-page search snippets).
     */
    public CompletableFuture<String> searchMinecraftWiki(String query) {
        String q = query == null ? "" : query.trim();
        if (q.isEmpty()) return CompletableFuture.completedFuture("");

        CompletableFuture<List<String>> enSnip = queryMediaWikiSnippets("https://minecraft.wiki/api.php", "MCWiki", q, 3);
        CompletableFuture<List<String>> enExt = queryMediaWiki("https://minecraft.wiki/api.php", "MCWiki요약", q, 2, 360);
        CompletableFuture<List<String>> koSnip = queryMediaWikiSnippets("https://ko.minecraft.wiki/api.php", "마크위키", q, 2);
        CompletableFuture<List<String>> koExt = queryMediaWiki("https://ko.minecraft.wiki/api.php", "마크위키요약", q, 1, 320);

        return CompletableFuture.allOf(enSnip, enExt, koSnip, koExt).thenApply(v -> {
            List<String> lines = new ArrayList<>();
            lines.addAll(enSnip.join());
            lines.addAll(enExt.join());
            lines.addAll(koSnip.join());
            lines.addAll(koExt.join());
            if (lines.isEmpty()) return "(마크 위키 검색 결과 없음)";
            String joined = String.join("\n", lines);
            return joined.length() > 1800 ? joined.substring(0, 1800) + "..." : joined;
        });
    }

    /**
     * Searches Minecraft Wiki + Korean Wikipedia + Google News Korean RSS in parallel.
     */
    public CompletableFuture<String> searchAll(String query) {
        String q = query == null ? "" : query.trim();
        if (q.isEmpty()) return CompletableFuture.completedFuture("");

        CompletableFuture<List<String>> koMc = queryMediaWiki("https://ko.minecraft.wiki/api.php", "마크위키(한)", q, 2, 260);
        CompletableFuture<List<String>> enMc = queryMediaWiki("https://minecraft.wiki/api.php", "MCWiki(영)", q, 1, 260);
        CompletableFuture<List<String>> koWiki = queryMediaWiki("https://ko.wikipedia.org/w/api.php", "위키백과", q, 2, 260);
        CompletableFuture<List<String>> news = queryGoogleNewsRss(q, 3);

        return CompletableFuture.allOf(koMc, enMc, koWiki, news).thenApply(v -> {
            List<String> lines = new ArrayList<>();
            lines.addAll(koMc.join());
            lines.addAll(enMc.join());
            lines.addAll(koWiki.join());
            lines.addAll(news.join());
            if (lines.isEmpty()) return "(웹 검색 결과 없음)";
            String joined = String.join("\n", lines);
            return joined.length() > 1600 ? joined.substring(0, 1600) + "..." : joined;
        });
    }

    private CompletableFuture<List<String>> queryMediaWikiSnippets(String apiUrl, String label, String query, int limit) {
        String encoded = URLEncoder.encode(query, StandardCharsets.UTF_8);
        String url = apiUrl + "?action=query&list=search&srsearch=" + encoded
                + "&srlimit=" + limit + "&format=json";

        HttpRequest req = HttpRequest.newBuilder()
                .uri(URI.create(url))
                .timeout(Duration.ofSeconds(timeoutSeconds))
                .header("User-Agent", USER_AGENT)
                .GET()
                .build();

        return http.sendAsync(req, HttpResponse.BodyHandlers.ofString())
                .thenApply(resp -> {
                    List<String> out = new ArrayList<>();
                    if (resp.statusCode() < 200 || resp.statusCode() >= 300) return out;
                    JsonObject root = JsonParser.parseString(resp.body()).getAsJsonObject();
                    JsonObject queryObj = root.getAsJsonObject("query");
                    if (queryObj == null || !queryObj.has("search")) return out;
                    for (JsonElement el : queryObj.getAsJsonArray("search")) {
                        if (!el.isJsonObject()) continue;
                        JsonObject item = el.getAsJsonObject();
                        String title = item.has("title") ? item.get("title").getAsString() : "";
                        String snip = item.has("snippet") ? cleanHtml(item.get("snippet").getAsString(), 240) : "";
                        if (!title.isEmpty() && !snip.isEmpty()) {
                            out.add("[" + label + "] " + title + ": " + snip);
                        }
                    }
                    return out;
                })
                .exceptionally(ex -> List.of());
    }

    private CompletableFuture<List<String>> queryMediaWiki(String apiUrl, String label, String query, int limit, int maxChars) {
        String encoded = URLEncoder.encode(query, StandardCharsets.UTF_8);
        String url = apiUrl + "?action=query&generator=search&gsrsearch=" + encoded
                + "&gsrlimit=" + limit
                + "&prop=extracts&exintro=1&explaintext=1&exchars=" + maxChars
                + "&format=json";

        HttpRequest req = HttpRequest.newBuilder()
                .uri(URI.create(url))
                .timeout(Duration.ofSeconds(timeoutSeconds))
                .header("User-Agent", USER_AGENT)
                .GET()
                .build();

        return http.sendAsync(req, HttpResponse.BodyHandlers.ofString())
                .thenApply(resp -> {
                    List<String> out = new ArrayList<>();
                    if (resp.statusCode() < 200 || resp.statusCode() >= 300) return out;
                    JsonObject root = JsonParser.parseString(resp.body()).getAsJsonObject();
                    JsonObject queryObj = root.getAsJsonObject("query");
                    if (queryObj == null || !queryObj.has("pages")) return out;
                    JsonObject pages = queryObj.getAsJsonObject("pages");
                    List<JsonObject> sorted = new ArrayList<>();
                    for (Map.Entry<String, JsonElement> entry : pages.entrySet()) {
                        if (entry.getValue().isJsonObject()) {
                            sorted.add(entry.getValue().getAsJsonObject());
                        }
                    }
                    sorted.sort(Comparator.comparingInt(o -> o.has("index") ? o.get("index").getAsInt() : 99));
                    for (JsonObject p : sorted) {
                        String title = p.has("title") ? p.get("title").getAsString() : "";
                        String extract = p.has("extract") ? p.get("extract").getAsString() : "";
                        extract = extract.replaceAll("\\s+", " ").trim();
                        if (!title.isEmpty() && !extract.isEmpty()) {
                            out.add("[" + label + "] " + title + ": " + extract);
                        }
                    }
                    return out;
                })
                .exceptionally(ex -> List.of());
    }

    private CompletableFuture<List<String>> queryGoogleNewsRss(String query, int limit) {
        String encoded = URLEncoder.encode(query, StandardCharsets.UTF_8);
        String url = "https://news.google.com/rss/search?q=" + encoded + "&hl=ko&gl=KR&ceid=KR:ko";

        HttpRequest req = HttpRequest.newBuilder()
                .uri(URI.create(url))
                .timeout(Duration.ofSeconds(timeoutSeconds))
                .header("User-Agent", USER_AGENT)
                .GET()
                .build();

        return http.sendAsync(req, HttpResponse.BodyHandlers.ofString())
                .thenApply(resp -> {
                    List<String> out = new ArrayList<>();
                    if (resp.statusCode() < 200 || resp.statusCode() >= 300) return out;
                    try {
                        DocumentBuilderFactory dbf = DocumentBuilderFactory.newInstance();
                        dbf.setFeature("http://apache.org/xml/features/disallow-doctype-decl", true);
                        dbf.setFeature("http://xml.org/sax/features/external-general-entities", false);
                        dbf.setFeature("http://xml.org/sax/features/external-parameter-entities", false);
                        Document doc = dbf.newDocumentBuilder()
                                .parse(new ByteArrayInputStream(resp.body().getBytes(StandardCharsets.UTF_8)));
                        NodeList items = doc.getElementsByTagName("item");
                        for (int i = 0; i < Math.min(limit, items.getLength()); i++) {
                            Element item = (Element) items.item(i);
                            String title = textOf(item, "title");
                            String pubDate = textOf(item, "pubDate");
                            if (!title.isEmpty()) {
                                String shortDate = pubDate.length() >= 16 ? pubDate.substring(0, 16) : pubDate;
                                out.add("[뉴스] " + title + (shortDate.isEmpty() ? "" : " (" + shortDate + ")"));
                            }
                        }
                    } catch (Exception ignored) {
                    }
                    return out;
                })
                .exceptionally(ex -> List.of());
    }

    private static String textOf(Element parent, String tag) {
        NodeList nl = parent.getElementsByTagName(tag);
        if (nl.getLength() == 0) return "";
        String t = nl.item(0).getTextContent();
        return t == null ? "" : t.replaceAll("\\s+", " ").trim();
    }
}
