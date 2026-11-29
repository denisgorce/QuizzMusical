package com.quizzmusical.app;

import android.content.Context;

import org.json.JSONArray;
import org.json.JSONObject;
import org.schabi.newpipe.extractor.InfoItem;
import org.schabi.newpipe.extractor.ServiceList;
import org.schabi.newpipe.extractor.StreamingService;
import org.schabi.newpipe.extractor.kiosk.KioskExtractor;
import org.schabi.newpipe.extractor.kiosk.KioskList;
import org.schabi.newpipe.extractor.localization.ContentCountry;
import org.schabi.newpipe.extractor.playlist.PlaylistInfo;
import org.schabi.newpipe.extractor.search.SearchInfo;
import org.schabi.newpipe.extractor.services.youtube.linkHandler.YoutubeSearchQueryHandlerFactory;
import org.schabi.newpipe.extractor.stream.StreamInfoItem;

import java.io.BufferedReader;
import java.io.File;
import java.io.FileInputStream;
import java.io.FileOutputStream;
import java.io.InputStreamReader;
import java.io.OutputStreamWriter;
import java.io.Writer;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.Calendar;
import java.util.Collections;
import java.util.HashSet;
import java.util.List;
import java.util.Set;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;

import okhttp3.MediaType;
import okhttp3.OkHttpClient;
import okhttp3.Request;
import okhttp3.RequestBody;
import okhttp3.Response;

/**
 * Playlist dynamique : morceaux les plus écoutés en ce moment sur YouTube (classements YouTube Music).
 * Sources, dans l'ordre : Top titres de la semaine (YouTube Charts), clips tendance (YouTube Charts),
 * playlist "Top 100" de YouTube Music. Dernière liste obtenue gardée en cache pour jouer hors ligne.
 */
public final class Trends {

    public static final char GENRE = 'T';
    public static final String FR = "FR", WORLD = "global";

    public interface Cb { void ok(List<Song> songs, String source, boolean fromCache, long time); void err(String msg); }

    private static final ExecutorService EX = Executors.newSingleThreadExecutor();
    private static final String CHARTS = "https://charts.youtube.com/youtubei/v1/browse?alt=json&prettyPrint=false";
    private static final int MAX = 100;

    private Trends() {}

    public static String label(String country) { return WORLD.equals(country) ? "Monde" : "France"; }

    /** Récupère la liste en arrière-plan. Le callback est appelé hors thread principal. */
    public static void fetch(final Context ctx, final String country, final Cb cb) {
        EX.execute(() -> {
            List<Song> out = null;
            String src = null;
            StringBuilder diag = new StringBuilder();
            int y = Calendar.getInstance().get(Calendar.YEAR);
            // 1. Classements YouTube Music (music.youtube.com, même accès que la lecture des chansons)
            try {
                out = musicCharts(country);
                src = "Classement YouTube Music";
                if (out.size() < 10) diag.append("YouTube Music : ").append(out.size()).append(" titres\n");
            } catch (Exception e) { diag.append("YouTube Music : ").append(e.getMessage()).append('\n'); }
            // 2. YouTube Charts (clé et version lues sur la page du site, sinon refus HTTP 403)
            if (out == null || out.size() < 10) {
                String code = WORLD.equals(country) ? "global" : country.toLowerCase();
                String[] page = null;
                try { page = chartsPage(code); } catch (Exception e) { diag.append("Page Charts : ").append(e.getMessage()).append('\n'); }
                search:
                for (int minYear : new int[]{y - 2, y - 4}) {
                    for (String type : new String[]{"TRACKS", "TRENDING_VIDEOS"}) {
                        try {
                            out = charts(code, type, minYear, page);
                            src = "TRACKS".equals(type) ? "Top titres de la semaine" : "Clips tendance";
                            if (out.size() >= 10) break search;
                            diag.append(type).append(" : ").append(out.size()).append(" titres\n");
                        } catch (Exception e) {
                            diag.append(type).append(" : ").append(e.getMessage()).append('\n');
                            if (String.valueOf(e.getMessage()).contains("403")) break search;
                        }
                    }
                }
            }
            if ((out == null || out.size() < 10) && !WORLD.equals(country)) {
                try {
                    out = kiosk(country, y - 4);
                    src = "Clips tendance (NewPipe)";
                    if (out.size() < 10) diag.append("Kiosque : ").append(out.size()).append(" titres\n");
                } catch (Exception e) { diag.append("Kiosque : ").append(e.getMessage()).append('\n'); }
            }
            if (out == null || out.size() < 10) {
                try { out = topPlaylist(country); src = "Top 100 YouTube Music"; }
                catch (Exception e) { diag.append("Playlist : ").append(e.getMessage()).append('\n'); }
            }
            if (out != null && out.size() >= 10) {
                long now = System.currentTimeMillis();
                save(ctx, country, out, src, now);
                cb.ok(out, src, false, now);
                return;
            }
            Object[] c = load(ctx, country);
            if (c != null) {
                @SuppressWarnings("unchecked") List<Song> l = (List<Song>) c[0];
                cb.ok(l, "Détail :\n" + diag.toString().trim(), true, (Long) c[2]);
            } else {
                cb.err("Classement YouTube Music inaccessible. Vérifie la connexion Internet.\n\nDétail :\n" + diag.toString().trim());
            }
        });
    }

    // ---------- YouTube Charts ----------

    private static final String UA = "Mozilla/5.0 (Windows NT 10.0; Win64; x64; rv:128.0) Gecko/20100101 Firefox/128.0";
    private static final String CONSENT = "SOCS=CAE=";

    private static String get(String url) throws Exception {
        Request req = new Request.Builder().url(url).header("User-Agent", UA).header("Cookie", CONSENT)
                .header("Accept-Language", "fr-FR,fr;q=0.9").build();
        try (Response r = new OkHttpClient().newCall(req).execute()) {
            if (r.code() != 200 || r.body() == null) throw new Exception("HTTP " + r.code());
            return r.body().string();
        }
    }

    private static String post(String url, JSONObject body, String origin, String clientId, String version, String visitor) throws Exception {
        Request.Builder b = new Request.Builder()
                .url(url)
                .post(RequestBody.create(body.toString().getBytes(StandardCharsets.UTF_8), MediaType.parse("application/json")))
                .header("Origin", origin)
                .header("Referer", origin + "/")
                .header("Cookie", CONSENT)
                .header("X-YouTube-Client-Name", clientId)
                .header("X-YouTube-Client-Version", version)
                .header("User-Agent", UA);
        if (visitor != null) b.header("X-Goog-Visitor-Id", visitor);
        try (Response r = new OkHttpClient().newCall(b.build()).execute()) {
            if (r.code() != 200 || r.body() == null) throw new Exception("HTTP " + r.code());
            return r.body().string();
        }
    }

    private static String grab(String html, String key) {
        java.util.regex.Matcher m = java.util.regex.Pattern.compile("\"" + key + "\"\\s*:\\s*\"([^\"]+)\"").matcher(html);
        return m.find() ? m.group(1) : null;
    }

    /** {clé API, version client, visitorData} lus sur la page charts.youtube.com. */
    private static String[] chartsPage(String code) throws Exception {
        String html = get("https://charts.youtube.com/charts/TopSongs/" + code + "/weekly");
        return new String[]{grab(html, "INNERTUBE_API_KEY"), grab(html, "INNERTUBE_CLIENT_VERSION"), grab(html, "VISITOR_DATA")};
    }

    // ---------- YouTube Music : page Classements ----------

    /** Ouvre la page Classements de YouTube Music et lit la playlist officielle la plus complète (Top 100). */
    private static List<Song> musicCharts(String country) throws Exception {
        YtAudio.ensureInit();
        String version = null;
        try { version = org.schabi.newpipe.extractor.services.youtube.YoutubeParsingHelper.getYoutubeMusicClientVersion(); } catch (Exception ignored) { }
        if (version == null) version = "1.20241127.01.00";
        JSONObject client = new JSONObject().put("clientName", "WEB_REMIX").put("clientVersion", version)
                .put("hl", "fr").put("gl", "FR").put("utcOffsetMinutes", 0);
        JSONObject body = new JSONObject()
                .put("context", new JSONObject().put("client", client))
                .put("browseId", "FEmusic_charts")
                .put("formData", new JSONObject().put("selectedValues", new JSONArray().put(WORLD.equals(country) ? "ZZ" : country.toUpperCase())));
        String json = post("https://music.youtube.com/youtubei/v1/browse?prettyPrint=false", body, "https://music.youtube.com", "67", version, null);
        List<String[]> lists = new ArrayList<>();
        collectPlaylists(new JSONObject(json), lists);
        if (lists.isEmpty()) throw new Exception("aucune playlist de classement");
        String[] best = null;
        int bestScore = -1;
        for (String[] l : lists) {
            String t = l[1].toLowerCase();
            int sc = (t.contains("100") ? 4 : 0) + (t.contains("titre") || t.contains("song") || t.contains("chanson") ? 2 : 0)
                    + (t.contains("clip") || t.contains("vid") ? 1 : 0);
            if (sc > bestScore) { bestScore = sc; best = l; }
        }
        PlaylistInfo pl = PlaylistInfo.getInfo(ServiceList.YouTube, "https://www.youtube.com/playlist?list=" + best[0]);
        List<Song> out = new ArrayList<>();
        Set<String> ids = new HashSet<>();
        for (StreamInfoItem it : pl.getRelatedItems()) {
            if (out.size() >= MAX) break;
            String[] at = split(it.getName(), it.getUploaderName());
            add(out, ids, at[0], at[1], 0, 0, out.size() + 1);
        }
        return out;
    }

    /** Playlists des carrousels de la page Classements : {id, titre}. */
    private static void collectPlaylists(Object node, List<String[]> out) {
        if (node instanceof JSONObject) {
            JSONObject o = (JSONObject) node;
            JSONObject item = o.optJSONObject("musicTwoRowItemRenderer");
            if (item != null) {
                JSONObject nav = item.optJSONObject("navigationEndpoint");
                JSONObject be = nav != null ? nav.optJSONObject("browseEndpoint") : null;
                String id = be != null ? be.optString("browseId", "") : "";
                if (id.startsWith("VLPL") || id.startsWith("VLOL")) {
                    JSONObject title = item.optJSONObject("title");
                    JSONArray runs = title != null ? title.optJSONArray("runs") : null;
                    JSONObject r0 = runs != null ? runs.optJSONObject(0) : null;
                    out.add(new String[]{id.substring(2), r0 != null ? r0.optString("text", "") : ""});
                }
            }
            JSONArray names = o.names();
            if (names == null) return;
            for (int i = 0; i < names.length(); i++) collectPlaylists(o.opt(names.optString(i)), out);
        } else if (node instanceof JSONArray) {
            JSONArray a = (JSONArray) node;
            for (int i = 0; i < a.length(); i++) collectPlaylists(a.opt(i), out);
        }
    }

    // ---------- YouTube Charts ----------

    private static List<Song> charts(String country, String type, int minYear, String[] page) throws Exception {
        String key = page != null ? page[0] : null;
        String ver = page != null && page[1] != null ? page[1] : "2.0";
        String visitor = page != null ? page[2] : null;
        JSONObject client = new JSONObject()
                .put("clientName", "WEB_MUSIC_ANALYTICS").put("clientVersion", ver)
                .put("hl", "fr").put("gl", "global".equals(country) ? "FR" : country.toUpperCase()).put("utcOffsetMinutes", 0);
        String query = "perspective=CHART_DETAILS&chart_params_country_code=" + country
                + "&chart_params_chart_type=" + type
                + ("TRACKS".equals(type) ? "&chart_params_period_type=WEEKLY" : "");
        JSONObject body = new JSONObject()
                .put("context", new JSONObject().put("client", client))
                .put("browseId", "FEmusic_analytics_charts_home")
                .put("query", query);
        if (visitor != null) client.put("visitorData", visitor);
        String json = post(CHARTS + (key != null ? "&key=" + key : ""), body, "https://charts.youtube.com", "31", ver, visitor);
        JSONObject root = new JSONObject(json);
        List<Song> out = new ArrayList<>();
        Set<String> ids = new HashSet<>();
        JSONArray tracks = findArray(root, "trackViews");
        if (tracks != null) {
            for (int i = 0; i < tracks.length() && out.size() < MAX; i++) {
                JSONObject t = tracks.optJSONObject(i);
                if (t == null) continue;
                String title = clean(t.optString("name", t.optString("title", "")));
                String artist = artists(t);
                add(out, ids, artist, title, year(t), minYear, rank(t, out.size() + 1));
            }
        }
        if (out.isEmpty()) {
            JSONArray videos = findArray(root, "videoViews");
            if (videos != null) {
                for (int i = 0; i < videos.length() && out.size() < MAX; i++) {
                    JSONObject v = videos.optJSONObject(i);
                    if (v == null) continue;
                    String[] at = split(v.optString("title", ""), v.optString("channelName", ""));
                    add(out, ids, at[0], at[1], year(v), minYear, rank(v, out.size() + 1));
                }
            }
        }
        return out;
    }

    private static String artists(JSONObject t) {
        JSONArray a = t.optJSONArray("artists");
        StringBuilder b = new StringBuilder();
        if (a != null) {
            for (int i = 0; i < a.length() && i < 3; i++) {
                JSONObject o = a.optJSONObject(i);
                String n = o != null ? o.optString("name", "") : a.optString(i, "");
                if (n.isEmpty()) continue;
                if (b.length() > 0) b.append(i == a.length() - 1 || i == 2 ? " & " : ", ");
                b.append(n);
            }
        }
        if (b.length() == 0) b.append(cleanArtist(t.optString("artistName", t.optString("channelName", ""))));
        return b.toString();
    }

    private static int year(JSONObject o) {
        JSONObject d = o.optJSONObject("releaseDate");
        int y = d != null ? d.optInt("year", 0) : 0;
        if (y < 1900) {
            // Autres formats possibles de date de sortie
            String d2 = o.optString("releaseDate", o.optString("publishDate", ""));
            if (d2.length() >= 4) try { y = Integer.parseInt(d2.substring(0, 4)); } catch (NumberFormatException ignored) { }
        }
        return y > 1900 ? y : 0;
    }

    private static int rank(JSONObject o, int def) {
        JSONObject m = o.optJSONObject("chartEntryMetadata");
        int r = m != null ? m.optInt("currentPosition", 0) : 0;
        return r > 0 ? r : def;
    }

    /** Recherche récursive du premier tableau portant ce nom. */
    private static JSONArray findArray(Object node, String key) {
        if (node instanceof JSONObject) {
            JSONObject o = (JSONObject) node;
            JSONArray direct = o.optJSONArray(key);
            if (direct != null && direct.length() > 0) return direct;
            JSONArray names = o.names();
            if (names == null) return null;
            for (int i = 0; i < names.length(); i++) {
                JSONArray r = findArray(o.opt(names.optString(i)), key);
                if (r != null) return r;
            }
        } else if (node instanceof JSONArray) {
            JSONArray a = (JSONArray) node;
            for (int i = 0; i < a.length(); i++) {
                JSONArray r = findArray(a.opt(i), key);
                if (r != null) return r;
            }
        }
        return null;
    }

    // ---------- Repli : kiosque "Trending music" de NewPipe (même classement, requête maintenue par NewPipe) ----------

    private static List<Song> kiosk(String country, int minYear) throws Exception {
        YtAudio.ensureInit();
        KioskList kl = ServiceList.YouTube.getKioskList();
        kl.forceContentCountry(new ContentCountry(country.toUpperCase()));
        KioskExtractor<?> ex = kl.getExtractorById("trending_music", null);
        ex.fetchPage();
        List<Song> out = new ArrayList<>();
        Set<String> ids = new HashSet<>();
        for (Object o : ex.getInitialPage().getItems()) {
            if (!(o instanceof StreamInfoItem) || out.size() >= MAX) continue;
            StreamInfoItem s = (StreamInfoItem) o;
            int year = 0;
            try { if (s.getUploadDate() != null) year = s.getUploadDate().offsetDateTime().getYear(); } catch (Exception ignored) { }
            String[] at = split(s.getName(), s.getUploaderName());
            add(out, ids, at[0], at[1], year, minYear, out.size() + 1);
        }
        return out;
    }

    // ---------- Repli : playlist "Top 100" de YouTube Music ----------

    private static List<Song> topPlaylist(String country) throws Exception {
        YtAudio.ensureInit();
        StreamingService yt = ServiceList.YouTube;
        boolean world = WORLD.equals(country);
        String q = world ? "Top 100 Songs Global" : "Top 100 Songs France";
        SearchInfo info = SearchInfo.getInfo(yt, yt.getSearchQHFactory()
                .fromQuery(q, Collections.singletonList(YoutubeSearchQueryHandlerFactory.MUSIC_PLAYLISTS), ""));
        String url = null;
        for (InfoItem it : info.getRelatedItems()) {
            // Uniquement la playlist officielle du classement (pas une compilation de chansons françaises)
            if (it.getInfoType() != InfoItem.InfoType.PLAYLIST || it.getName() == null) continue;
            String n = it.getName().toLowerCase();
            boolean chart = n.contains("top 100") && (n.contains("song") || n.contains("titre") || n.contains("chanson"));
            boolean place = world ? (n.contains("global") || n.contains("monde") || n.contains("world")) : n.contains("france");
            if (chart && place && !n.contains("français") && !n.contains("francais") && !n.contains("french")) { url = it.getUrl(); break; }
        }
        if (url == null) throw new Exception("Playlist introuvable");
        PlaylistInfo pl = PlaylistInfo.getInfo(yt, url);
        List<Song> out = new ArrayList<>();
        Set<String> ids = new HashSet<>();
        for (StreamInfoItem s : pl.getRelatedItems()) {
            if (out.size() >= MAX) break;
            String[] at = split(s.getName(), s.getUploaderName());
            add(out, ids, at[0], at[1], 0, 0, out.size() + 1);
        }
        return out;
    }

    // ---------- Nettoyage des titres ----------

    /** year = 0 si inconnue ; les sorties plus anciennes que minYear sont écartées. */
    private static void add(List<Song> out, Set<String> ids, String artist, String title, int year, int minYear, int rank) {
        if (year > 0 && year < minYear) return;
        if (year == 0) year = Calendar.getInstance().get(Calendar.YEAR);
        artist = artist == null ? "" : artist.replace('|', '/').trim();
        title = title == null ? "" : title.replace('|', '/').trim();
        if (artist.isEmpty() || title.isEmpty()) return;
        Song s = new Song(year, artist, title, String.valueOf(GENRE), 1, "n° " + rank);
        if (ids.add(s.id)) out.add(s);
    }

    /** "Artiste - Titre (Clip officiel)" + chaîne → {artiste, titre}. */
    static String[] split(String name, String channel) {
        String n = clean(name);
        String artist = cleanArtist(channel);
        for (String sep : new String[]{" - ", " – ", " — ", " | "}) {
            int i = n.indexOf(sep);
            if (i > 0) {
                artist = n.substring(0, i).trim();
                n = n.substring(i + sep.length()).trim();
                break;
            }
        }
        return new String[]{artist, clean(n)};
    }

    static String clean(String s) {
        if (s == null) return "";
        String r = s.replaceAll("(?i)[\\(\\[][^\\)\\]]*(official|officiel|clip|video|vidéo|audio|lyric|paroles|visuali[sz]er|music video|live|remaster)[^\\)\\]]*[\\)\\]]", "");
        r = r.replaceAll("(?i)\\s+(official|clip officiel|vidéo officielle)\\s*(music\\s*)?(video|vidéo)?\\s*$", "");
        return r.replaceAll("\\s{2,}", " ").trim();
    }

    static String cleanArtist(String s) {
        if (s == null) return "";
        return s.replaceAll("(?i)\\s*-\\s*topic$", "").replaceAll("(?i)vevo$", "").replaceAll("(?i)\\s*official$", "").trim();
    }

    // ---------- Cache ----------

    private static File file(Context ctx, String country) { return new File(ctx.getFilesDir(), "trends_" + country + ".txt"); }

    private static void save(Context ctx, String country, List<Song> l, String src, long time) {
        try (Writer w = new OutputStreamWriter(new FileOutputStream(file(ctx, country)), StandardCharsets.UTF_8)) {
            w.write("#" + time + "|" + src + "\n");
            for (Song s : l) w.write(s.year + "|" + s.artist + "|" + s.title + "|" + s.genres + "|1|" + s.translation + "\n");
        } catch (Exception ignored) { }
    }

    /** {List<Song>, source, heure} ou null. */
    public static Object[] load(Context ctx, String country) {
        File f = file(ctx, country);
        if (!f.exists()) return null;
        List<String> lines = new ArrayList<>();
        long time = 0;
        String src = "";
        try (BufferedReader r = new BufferedReader(new InputStreamReader(new FileInputStream(f), StandardCharsets.UTF_8))) {
            String l;
            while ((l = r.readLine()) != null) {
                if (l.startsWith("#")) {
                    String[] h = l.substring(1).split("\\|", 2);
                    try { time = Long.parseLong(h[0]); } catch (NumberFormatException ignored) { }
                    if (h.length > 1) src = h[1];
                } else lines.add(l);
            }
        } catch (Exception e) {
            return null;
        }
        List<Song> songs = Song.parseAll(lines);
        return songs.isEmpty() ? null : new Object[]{songs, src, time};
    }
}
