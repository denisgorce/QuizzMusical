package com.quizzmusical.app;

import android.content.Context;

import org.json.JSONArray;
import org.json.JSONObject;
import org.schabi.newpipe.extractor.InfoItem;
import org.schabi.newpipe.extractor.ServiceList;
import org.schabi.newpipe.extractor.StreamingService;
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
            int y = Calendar.getInstance().get(Calendar.YEAR);
            // Toutes langues confondues ; sorties récentes uniquement (moins de 2 ans, puis 4 ans si la liste est trop courte)
            for (int minYear : new int[]{y - 2, y - 4}) {
                try { out = charts(country, "TRACKS", minYear); src = "Top titres de la semaine"; } catch (Exception ignored) { }
                if (out != null && out.size() >= 10) break;
                try { out = charts(country, "TRENDING_VIDEOS", minYear); src = "Clips tendance"; } catch (Exception ignored) { }
                if (out != null && out.size() >= 10) break;
            }
            if (out == null || out.size() < 10) {
                try { out = topPlaylist(country); src = "Top 100 YouTube Music"; } catch (Exception ignored) { }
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
                cb.ok(l, (String) c[1], true, (Long) c[2]);
            } else {
                cb.err("Classement YouTube Music inaccessible. Vérifie la connexion Internet.");
            }
        });
    }

    // ---------- YouTube Charts ----------

    private static List<Song> charts(String country, String type, int minYear) throws Exception {
        JSONObject client = new JSONObject()
                .put("clientName", "WEB_MUSIC_ANALYTICS").put("clientVersion", "2.0")
                .put("hl", "fr").put("gl", WORLD.equals(country) ? "FR" : country).put("utcOffsetMinutes", 0);
        String query = "perspective=CHART_DETAILS&chart_params_country_code=" + country
                + "&chart_params_chart_type=" + type
                + ("TRACKS".equals(type) ? "&chart_params_period_type=WEEKLY" : "");
        JSONObject body = new JSONObject()
                .put("context", new JSONObject().put("client", client))
                .put("browseId", "FEmusic_analytics_charts_home")
                .put("query", query);
        Request req = new Request.Builder()
                .url(CHARTS)
                .post(RequestBody.create(body.toString().getBytes(StandardCharsets.UTF_8), MediaType.parse("application/json")))
                .header("Origin", "https://charts.youtube.com")
                .header("Referer", "https://charts.youtube.com/")
                .header("X-YouTube-Client-Name", "31")
                .header("X-YouTube-Client-Version", "2.0")
                .header("User-Agent", "Mozilla/5.0 (Windows NT 10.0; Win64; x64; rv:128.0) Gecko/20100101 Firefox/128.0")
                .build();
        String json;
        try (Response r = new OkHttpClient().newCall(req).execute()) {
            if (r.code() != 200 || r.body() == null) throw new Exception("HTTP " + r.code());
            json = r.body().string();
        }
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

    // ---------- Repli : playlist "Top 100" de YouTube Music ----------

    private static List<Song> topPlaylist(String country) throws Exception {
        YtAudio.ensureInit();
        StreamingService yt = ServiceList.YouTube;
        String q = WORLD.equals(country) ? "Top 100 Songs Global" : "Top 100 Songs France";
        SearchInfo info = SearchInfo.getInfo(yt, yt.getSearchQHFactory()
                .fromQuery(q, Collections.singletonList(YoutubeSearchQueryHandlerFactory.MUSIC_PLAYLISTS), ""));
        String url = null;
        for (InfoItem it : info.getRelatedItems()) {
            // Uniquement la playlist officielle du classement (pas une compilation de chansons françaises)
            if (it.getInfoType() == InfoItem.InfoType.PLAYLIST && it.getName() != null
                    && it.getName().trim().equalsIgnoreCase(q)) { url = it.getUrl(); break; }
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
