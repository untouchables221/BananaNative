package dev.nxnative.android;

import android.app.Activity;
import android.app.AlertDialog;
import android.content.Context;
import android.content.SharedPreferences;
import android.os.Build;
import android.os.Handler;
import android.os.Looper;
import android.security.keystore.KeyGenParameterSpec;
import android.security.keystore.KeyProperties;
import android.text.InputType;
import android.view.View;
import android.view.inputmethod.EditorInfo;
import android.widget.Button;
import android.widget.EditText;
import android.widget.LinearLayout;
import android.widget.RadioButton;
import android.widget.RadioGroup;
import android.widget.TextView;
import android.widget.Toast;

import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.net.URL;
import java.nio.charset.StandardCharsets;
import java.security.KeyStore;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collections;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;

import javax.crypto.Cipher;
import javax.crypto.KeyGenerator;
import javax.crypto.SecretKey;
import javax.crypto.spec.GCMParameterSpec;
import javax.net.ssl.HttpsURLConnection;

/**
 * A game page's Community tab (GameSettings.COMMUNITY; android/README.md "Community reports"): other players' reports of this game with this app from EmuReady
 * (EmuReady), with the settings and GPU driver they used, and the player's own.
 * <ul>
 * <li>Nothing is asked of the site until the player turns the tab on once (Prefs "community_on"); then it reads the reports of this app's entry for this game: all of
 * them, or those of the player's phone's SoC once they picked their phone (kept, "emuready_device"). Reports from a phone with the same GPU (and driver) are marked and
 * come first (Community.rank).</li>
 * <li>A report shows its rating, phone, driver, app version, votes and notes; its details list what applying it would change here (Community.usable / diff) and what this
 * game cannot take. Apply writes those values as the game's own settings, as a player's own choices are written, after keeping the values they replace; Undo puts them
 * back. A report's custom driver is applied only when the same one (name and version) is installed; otherwise the page says which one to install.</li>
 * <li>Signed in (EmuReadyAuth), the player votes reports up or down (the same vote again takes it back) and shares their own setup: their phone (picked once from the
 * site's devices), a rating from the site's scale, notes, and the snapshot of this game's settings (Community.Snapshot). The site reviews new reports before they show.</li>
 * </ul>
 * Calls run on a thread of their own; the page is built again with their answer only while the results still belong to this game (shownFor).
 */
final class CommunityUi {
    private CommunityUi() {}

    private static final Handler UI = new Handler(Looper.getMainLooper());
    private static final Set<String> HOSTS = new LinkedHashSet<>(Arrays.asList(EmuReady.HOST, "clerk.emuready.com"));

    // Kept while the app runs (UI thread only)
    private static String shownFor;            // the game the results below belong to
    static final int ALL = 0, DEVICES = 1, CHIP = 2;   // the tabs: every report, the player's devices, their devices' chips
    private static int scope;
    private static boolean loading;
    private static String error;
    private static EmuReady.Entry entry;
    private static List<String[]> systems;   // the site's Switch systems (EmuReady.systems), found once
    private static List<EmuReady.GameRef> choices;   // several games of that name on the site: the player picks one
    private static boolean notOnSite;
    private static final List<EmuReady.Listing> results = new ArrayList<>();
    private static boolean more;
    private static int page;
    private static EmuReadyAuth auth;

    // ---- HTTP, the account and its store ----

    /** HTTPS to EmuReady's two hosts only; the answer of an error status is read too (its body says why) */
    static final EmuReady.Http HTTP = (method, url, headers, body) -> {
        URL u = new URL(url);
        if (!"https".equals(u.getProtocol()) || !HOSTS.contains(u.getHost())) throw new IOException("not an EmuReady address: " + u.getHost());
        HttpsURLConnection c = (HttpsURLConnection) u.openConnection();
        c.setInstanceFollowRedirects(false);
        c.setConnectTimeout(15000);
        c.setReadTimeout(30000);
        c.setRequestMethod(method);
        for (Map.Entry<String, String> e : headers.entrySet()) c.setRequestProperty(e.getKey(), e.getValue());
        try {
            if (body != null) {
                c.setDoOutput(true);
                byte[] b = body.getBytes(StandardCharsets.UTF_8);
                c.setFixedLengthStreamingMode(b.length);
                try (OutputStream out = c.getOutputStream()) { out.write(b); }
            }
            int code = c.getResponseCode();
            InputStream in = code >= 400 ? c.getErrorStream() : c.getInputStream();
            String text = in == null ? "" : new String(Streams.readUpTo(in, 4 << 20), StandardCharsets.UTF_8);
            if (in != null) in.close();
            Map<String, String> h = new HashMap<>();
            for (Map.Entry<String, List<String>> e : c.getHeaderFields().entrySet()) if (e.getKey() != null && !e.getValue().isEmpty()) h.put(e.getKey(), e.getValue().get(0));
            return new EmuReady.Response(code, text, h);
        } finally { c.disconnect(); }
    };

    /** The account's client token and session, encrypted with an AES key that stays in the Android Keystore (a backup of the preferences carries nothing usable) */
    static final class Vault implements EmuReadyAuth.Store {
        private static final String ALIAS = "emuready", KEY = "emuready_auth";
        private final Context c;
        Vault(Context c) { this.c = c.getApplicationContext(); }

        private static SecretKey key() throws Exception {
            KeyStore ks = KeyStore.getInstance("AndroidKeyStore");
            ks.load(null);
            if (ks.containsAlias(ALIAS)) return ((KeyStore.SecretKeyEntry) ks.getEntry(ALIAS, null)).getSecretKey();
            KeyGenerator g = KeyGenerator.getInstance(KeyProperties.KEY_ALGORITHM_AES, "AndroidKeyStore");
            g.init(new KeyGenParameterSpec.Builder(ALIAS, KeyProperties.PURPOSE_ENCRYPT | KeyProperties.PURPOSE_DECRYPT)
                    .setBlockModes(KeyProperties.BLOCK_MODE_GCM).setEncryptionPaddings(KeyProperties.ENCRYPTION_PADDING_NONE).setKeySize(256).build());
            return g.generateKey();
        }

        @Override public String load() {
            String s = Prefs.of(c).getString(KEY, null);
            if (s == null) return null;
            try {
                byte[] all = android.util.Base64.decode(s, android.util.Base64.NO_WRAP);
                Cipher ci = Cipher.getInstance("AES/GCM/NoPadding");
                ci.init(Cipher.DECRYPT_MODE, key(), new GCMParameterSpec(128, all, 0, 12));
                return new String(ci.doFinal(all, 12, all.length - 12), StandardCharsets.UTF_8);
            } catch (Exception e) { Prefs.of(c).edit().remove(KEY).commit(); return null; }   // another device's or a lost key: signed out
        }

        @Override public void save(String v) {
            if (v == null) { Prefs.of(c).edit().remove(KEY).commit(); return; }
            try {
                Cipher ci = Cipher.getInstance("AES/GCM/NoPadding");
                ci.init(Cipher.ENCRYPT_MODE, key());
                byte[] iv = ci.getIV(), ct = ci.doFinal(v.getBytes(StandardCharsets.UTF_8)), all = new byte[iv.length + ct.length];
                System.arraycopy(iv, 0, all, 0, iv.length);
                System.arraycopy(ct, 0, all, iv.length, ct.length);
                Prefs.of(c).edit().putString(KEY, android.util.Base64.encodeToString(all, android.util.Base64.NO_WRAP)).commit();
            } catch (Exception e) { Prefs.of(c).edit().remove(KEY).commit(); }   // not kept: signed in for this run only
        }
    }

    static synchronized EmuReadyAuth auth(Context c) {
        if (auth == null) auth = new EmuReadyAuth(HTTP, new Vault(c), System::currentTimeMillis);
        return auth;
    }

    static EmuReady api(Context c) { return new EmuReady(HTTP, auth(c)); }

    // ---- Kept choices ----

    static boolean on(Context c) { return Prefs.of(c).getBoolean("community_on", false); }
    static void on(Context c, boolean v) { Prefs.of(c).edit().putBoolean("community_on", v).commit(); }

    /** The player's devices among the site's (one or several: the site lists each model of a handheld on its own), empty until picked.
     *  An earlier build kept one device under "emuready_device": it is read as a list of one */
    static List<EmuReady.Device> myDevices(Context c) {
        SharedPreferences p = Prefs.of(c);
        String s = p.getString("emuready_devices", null);
        List<EmuReady.Device> out = new ArrayList<>();
        try {
            List<Object> l = s != null ? Json.list(Json.parse(s)) : null;
            if (l == null) { String one = p.getString("emuready_device", null); l = one == null ? Collections.emptyList() : Collections.singletonList(Json.parse(one)); }
            for (Object o : l) {
                Map<String, Object> m = Json.obj(o);
                if (m != null && Json.str(m, "id") != null) out.add(new EmuReady.Device(Json.str(m, "id"), Json.str(m, "brand"), Json.str(m, "model"), Json.str(m, "socId"), Json.str(m, "soc")));
            }
        } catch (IllegalArgumentException e) { out.clear(); }
        return out;
    }
    static void myDevices(Context c, List<EmuReady.Device> ds) {
        List<Object> l = new ArrayList<>();
        for (EmuReady.Device d : ds) l.add(EmuReady.map("id", d.id, "brand", d.brand, "model", d.model, "socId", d.socId, "soc", d.soc));
        Prefs.of(c).edit().putString("emuready_devices", Json.write(l)).remove("emuready_device").commit();
    }
    static List<String> deviceIds(List<EmuReady.Device> ds) { List<String> o = new ArrayList<>(); for (EmuReady.Device d : ds) o.add(d.id); return o; }
    static List<String> socIds(List<EmuReady.Device> ds) {
        Set<String> o = new LinkedHashSet<>();
        for (EmuReady.Device d : ds) if (d.socId != null) o.add(d.socId);
        return new ArrayList<>(o);
    }
    static String names(List<EmuReady.Device> ds, boolean chips) {
        Set<String> o = new LinkedHashSet<>();
        for (EmuReady.Device d : ds) { String n = chips ? d.soc : d.name(); if (n != null && !n.isEmpty()) o.add(n); }
        return String.join(", ", o);
    }
    static String label(EmuReady.Device d) { return d.name() + (d.soc == null ? "" : " · " + d.soc); }
    /** The devices with their SoC's ID, which the site's device search leaves out (devices.byId has it) */
    static List<EmuReady.Device> filled(EmuReady api, List<EmuReady.Device> ds) throws IOException {
        List<EmuReady.Device> out = new ArrayList<>();
        for (EmuReady.Device d : ds) {
            if (d.socId == null) { EmuReady.Device f = api.device(d.id); if (f != null && f.socId != null) d = f; }
            out.add(d);
        }
        return out;
    }

    /** The site's game for a title ID, picked or found once: {id, title}; null when not yet */
    static String[] siteGame(Context c, String titleId) {
        String s = Prefs.of(c).getString(Prefs.gameKey("emuready_game", titleId), null);
        int t = s == null ? -1 : s.indexOf('\t');
        return t <= 0 ? null : new String[] {s.substring(0, t), s.substring(t + 1)};
    }
    static void siteGame(Context c, String titleId, EmuReady.GameRef g) {
        if (g == null) Prefs.of(c).edit().remove(Prefs.gameKey("emuready_game", titleId)).commit();
        else Prefs.of(c).edit().putString(Prefs.gameKey("emuready_game", titleId), g.id + "\t" + (g.title == null ? "" : g.title)).commit();
    }

    /** The site's game for ours: one whose site record holds our title ID, else the only one of the same name (letters and digits, any case); null when not sure */
    static EmuReady.GameRef match(List<EmuReady.GameRef> found, String titleId, String name) {
        for (EmuReady.GameRef g : found) if (titleId.equalsIgnoreCase(g.titleId())) return g;
        EmuReady.GameRef same = null;
        for (EmuReady.GameRef g : found) {
            if (g.title != null && norm(g.title).equals(norm(name))) { if (same != null) return null; same = g; }
        }
        return same;
    }
    static String norm(String s) { return s == null ? "" : s.toLowerCase(Locale.ROOT).replaceAll("[^\\p{L}\\p{N}]+", ""); }

    // ---- This game's settings ----

    static Community.Offer offer(String titleId) {
        Profile p = Profile.of(titleId);
        Set<String> presets = new LinkedHashSet<>(), options = new LinkedHashSet<>();
        if (p != null) {
            for (ResPresets.Preset r : ResPresets.presets(p)) presets.add(r.id);
            if (!presets.isEmpty()) presets.add(ResPresets.ADVANCED);   // the page's last Resolution choice: Window and 3D scene set apart
            for (Profile.Option o : p.options) options.add(o.env);
        }
        Community.Offer o = new Community.Offer(presets, Prefs.dlssGame(titleId), Prefs.limited(titleId), Prefs.steps(titleId), Prefs.drsGame(titleId),
                p != null && p.vegetationDetail, Prefs.skipLayersGame(titleId), options);
        if (p != null && p.renderCfg()) {   // Resolution, Upscaling quality and Graphics quality (GameSettings.renderRows)
            o.windows = Arrays.asList(p.renderOutputs());
            o.renderPcts = new ArrayList<>();
            for (int k : Profile.RENDER_PCTS) o.renderPcts.add(String.valueOf(k));
        } else if (p != null && p.hasResolution()) o.windows = p.modes() != null ? Arrays.asList(p.modes()) : Arrays.asList(Prefs.WINDOWS);   // Resolution, or Window under Advanced
        List<SceneRes.Preset> scenes = SceneRes.presets(p);
        if (!scenes.isEmpty()) { o.scenes = new ArrayList<>(); o.scenes.add(Community.SCENE_DEFAULT); for (SceneRes.Preset s : scenes) o.scenes.add(s.name); }
        if (Prefs.dlssGame(titleId)) o.screens = Arrays.asList(DlssTune.SCREEN_KEYS);
        List<String> as = GameSettings.aspects(p);
        if (!as.isEmpty()) { o.aspects = new ArrayList<>(); o.aspects.add(Community.ASPECT_SHIPPED); o.aspects.addAll(as); }
        o.decouple = Prefs.fullSpeed(titleId);
        o.layer = ShaderLibs.layerCovers(titleId, null);
        return o;
    }

    private static String onOff(boolean on) { return on ? "on" : "off"; }

    /** Whether the game takes its window and 3D scene from their own rows: no Resolution presets, or the Advanced choice (else a preset sets both) */
    private static boolean ownRows(Context c, String titleId) {
        return ResPresets.presets(Profile.of(titleId)).isEmpty() || ResPresets.ADVANCED.equals(Prefs.resolutionChoice(c, titleId));
    }

    /** The settings this game starts with, in the snapshot's words (Prefs.recStates, and RAM saver) */
    static Map<String, String> current(Context c, String titleId) {
        Map<String, String> out = new LinkedHashMap<>();
        for (Recommend.State s : Prefs.recStates(c, titleId)) if (!s.setting.equals(Recommend.DRIVER)) out.put(s.setting, s.value);
        out.put(Community.RAM_SAVER, Prefs.ramSaverStrong(c, titleId) ? "strong" : Prefs.ramSaver(c, titleId) ? "on" : "off");
        Profile p = Profile.of(titleId);
        boolean own = ownRows(c, titleId);
        if (p != null && p.renderCfg()) {
            Profile.Render r = Prefs.render(c, p, titleId);
            out.put(Community.WINDOW, r.out);
            out.put(Community.RENDER_PCT, String.valueOf(r.pct));
            out.put(Community.GFX_QUALITY, r.quality ? "quality" : "performance");
        } else if (p != null && p.hasResolution() && own) {
            String w = Prefs.gameWindow(c, titleId);
            String[] m = p.modes();   // the Docked / Handheld form: the choice's stored size
            if (m != null) { int k = p.modeOf(w); w = k < 0 ? null : m[k]; }
            if (w != null) out.put(Community.WINDOW, w);
        }
        if (!SceneRes.presets(p).isEmpty() && own) { String s = Prefs.sceneRes(c, titleId); out.put(Community.SCENE, s.isEmpty() ? Community.SCENE_DEFAULT : s); }
        if (Prefs.dlssGame(titleId)) out.put(Community.SCREEN_SCALE, DlssTune.SCREEN_KEYS[GameUpscaler.screen(c, titleId)]);
        List<String> as = GameSettings.aspects(p);
        if (!as.isEmpty()) { String a = Prefs.aspect(c, titleId); out.put(Community.ASPECT, a != null && as.contains(a) ? a : Community.ASPECT_SHIPPED); }
        if (Prefs.fullSpeed(titleId)) out.put(Community.DECOUPLE, onOff(Prefs.decouple(c, titleId)));
        String ts = Prefs.gpuTs(c, titleId);
        out.put(Community.GPU_TIMING, ts != null ? ts : p == null ? "submission" : p.gpuTs);
        out.put(Community.INSTANCED, onOff(Prefs.instancedDraws(c, titleId)));
        out.put(Community.CLASSIC_RP, onOff(Prefs.classicPasses(c, titleId)));
        out.put(Community.FP16, onOff(Prefs.fp16(c, titleId)));
        out.put(Community.PSO_ASYNC, onOff(Prefs.psoAsync(c, titleId)));
        if (ShaderLibs.layerCovers(titleId, null)) out.put(Community.LAYER_BUILD, onOff(Prefs.layerBuild(c, titleId)));
        out.put(Community.FAST_CORES, onOff(Prefs.pinThreads(c, titleId)));
        { int fg = Lsfg.choice(c, titleId); out.put(Community.FRAME_GEN, Community.frameGen(fg != FgChoice.OFF, fg == FgChoice.NATIVE, Lsfg.target(c, titleId), Lsfg.multiplier(c, titleId))); }   // this game's own, else Settings'; Native FG is not LSFG
        if (Prefs.cheatsGame(titleId)) out.put(Community.CHEATS, onOff(Prefs.cheats(c, titleId)));
        if (p != null && p.mods) out.put(Community.MODS, onOff(!ModsUi.overlay(c, titleId).isEmpty()));
        return out;
    }

    /** The driver this game starts with, with what it reports */
    static Community.Driver currentDriver(Context c, String titleId) {
        String choice = Prefs.driverChoice(c, titleId);
        Map<String, String> f = Prefs.facts(c, choice);
        GpuDriver.Info i = GpuDriver.selected(c, titleId);
        return new Community.Driver(i == null ? "system" : "custom", i == null ? null : i.name, i == null ? null : i.version, f.get("driver.id"), f.get("gpu.device"), f.get("gpu.vendor"));
    }

    static Community.Snapshot snapshot(Context c, Game g) {
        Map<String, String> settings = current(c, g.titleId);
        settings.values().removeIf("unset"::equals);   // a cap the player never set follows their own Settings: nothing of theirs to share
        return new Community.Snapshot(BuildConfig.VERSION_NAME, BuildConfig.NX_DMSH_VK_CHAIN, g.titleId, null, currentDriver(c, g.titleId), settings);
    }

    /** The installed drivers: folder → {name, version} */
    static Map<String, String[]> installed(Context c) {
        Map<String, String[]> out = new LinkedHashMap<>();
        for (GpuDriver.Info i : GpuDriver.installed(c)) out.put(i.dir.getName(), new String[] {i.name, i.version});
        return out;
    }

    /** A setting's name and value as the game page shows them */
    static String label(Context c, String titleId, String setting) {
        if (setting.equals(Community.RAM_SAVER)) return Tx.s(R.string.community_ram_saver);
        if (setting.startsWith(Recommend.OPTION)) {
            Profile p = Profile.of(titleId);
            if (p != null) for (Profile.Option o : p.options) if (setting.equals(Recommend.OPTION + o.env)) return o.label;
        }
        switch (setting) {   // the game page's own words for its rows
            case Community.WINDOW: return ResPresets.presets(Profile.of(titleId)).isEmpty() ? Tx.s(R.string.common_resolution) : Tx.s(R.string.game_window);
            case Community.RENDER_PCT: return Tx.s(R.string.render_upscale_title);
            case Community.GFX_QUALITY: return Tx.s(R.string.render_gfx_title);
            case Community.SCENE: return Tx.s(R.string.game_3d_scene);
            case Community.SCREEN_SCALE: return Tx.s(R.string.common_screen_scaling);
            case Community.ASPECT: return Tx.s(R.string.game_aspect_ratio);
            case Community.DECOUPLE: return Tx.s(R.string.game_full_game_speed);
            case Recommend.KEEP_GPU: return Tx.s(R.string.game_keep_gpu_clock_up);   // the row's own words (Recommend.label is the log's English)
            case Community.GPU_TIMING: return Tx.s(R.string.game_gpu_timing);
            case Community.INSTANCED: return Tx.s(R.string.game_instanced_draws);
            case Community.CLASSIC_RP: return Tx.s(R.string.game_classic_render_passes);
            case Community.FP16: return Tx.s(R.string.game_fast_fp16_shader_math);
            case Community.PSO_ASYNC: return Tx.s(R.string.game_background_pipelines);
            case Community.LAYER_BUILD: return Tx.s(R.string.game_shaders_while_playing);
            case Community.FAST_CORES: return Tx.s(R.string.common_use_fast_cores);
            case Community.FRAME_GEN: return Tx.s(R.string.settings_frame_generation);
            case Community.CHEATS: return Tx.s(R.string.cheats_title);
            case Community.MODS: return Tx.s(R.string.game_mods);
            default: return Recommend.label(setting);
        }
    }
    static String valueName(Context c, String titleId, String setting, String v) {
        if (v == null || v.equals("-")) return "-";
        if (setting.equals(Community.RAM_SAVER)) return v.equals("strong") ? Tx.s(R.string.community_ram_saver_strong) : v.equals("on") ? "On" : "Off";
        if (setting.equals(Recommend.RES_PRESET) && v.equals(ResPresets.ADVANCED)) return Tx.s(R.string.game_advanced_window_and_3d_scene);
        if (Recommend.SETTINGS.contains(setting) || setting.startsWith(Recommend.OPTION)) return Prefs.recName(c, titleId, setting, v);
        switch (setting) {
            case Community.WINDOW: return v.equals("original") ? "Original" : v;
            case Community.RENDER_PCT: return v + " %";
            case Community.GFX_QUALITY: return v.equals("quality") ? "Quality" : "Performance";
            case Community.SCENE: {
                if (v.equals(Community.SCENE_DEFAULT)) return "Default";
                for (SceneRes.Preset p : SceneRes.presets(Profile.of(titleId))) if (p.name.equals(v)) return p.label;
                return v;
            }
            case Community.SCREEN_SCALE: { int i = Recommend.index(DlssTune.SCREEN_KEYS, v); return i < 0 ? v : Tx.arr(R.array.arr_screen_scale)[i]; }
            case Community.ASPECT: return v.equals(ScreenShape.CHOICE) ? "Screen shape" : v;
            case Community.GPU_TIMING: return v.equals("segment") ? Tx.s(R.string.game_per_segment) : Tx.s(R.string.game_per_submission);
            case Community.FRAME_GEN: return v.equals("off") ? "Off" : v.equals(Community.FG_NATIVE) ? Tx.s(R.string.game_fg_native) : v.startsWith("target_") ? Tx.s(R.string.game_fg_lsfg) + " " + v.substring(7) + " fps" : Tx.s(R.string.game_fg_lsfg) + " " + v;
            default: return v.equals("on") ? "On" : v.equals("off") ? "Off" : v;
        }
    }

    // ---- Apply and Undo ----

    private static final String UNDO = "community_undo", APPLIED = "community_applied";

    /** Keeps the report a game's settings came from, for the card under Undo and the Applied tag (the snapshot in its notes, so it reads back alone) */
    static void applied(Context c, String titleId, EmuReady.Listing l) {
        Community.Snapshot s = Community.of(l);
        Map<String, Object> m = new LinkedHashMap<>();
        m.put("id", l.id); m.put("gameId", l.gameId); m.put("gameTitle", l.gameTitle);
        m.put("notes", s == null ? l.notes : Community.notesWith(Community.plainNotes(l.notes), s));
        m.put("author", l.author); m.put("createdAt", l.createdAt); m.put("status", l.status);
        m.put("up", l.up); m.put("down", l.down); m.put("verified", l.verifiedDeveloper);
        if (l.device != null) { m.put("deviceId", l.device.id); m.put("brand", l.device.brand); m.put("model", l.device.model); m.put("socId", l.device.socId); m.put("soc", l.device.soc); }
        if (l.performance != null) { m.put("perfId", l.performance.id); m.put("perf", l.performance.label); m.put("perfRank", l.performance.rank); m.put("perfText", l.performance.description); }
        Prefs.of(c).edit().putString(Prefs.gameKey(APPLIED, titleId), Json.write(m)).commit();
    }

    /** The report kept by applied(), while Undo can still put the player's settings back; null without */
    static EmuReady.Listing applied(Context c, String titleId) {
        String j = Prefs.of(c).getString(Prefs.gameKey(APPLIED, titleId), null);
        if (j == null || !canUndo(c, titleId)) return null;
        Map<String, Object> m;
        try { m = Json.obj(Json.parse(j)); } catch (IllegalArgumentException x) { return null; }
        if (m == null || Json.str(m, "id") == null) return null;
        EmuReady.Device dv = m.containsKey("deviceId") ? new EmuReady.Device(Json.str(m, "deviceId"), Json.str(m, "brand"), Json.str(m, "model"), Json.str(m, "socId"), Json.str(m, "soc")) : null;
        EmuReady.Scale sc = m.containsKey("perf") ? new EmuReady.Scale(num(m, "perfId"), Json.str(m, "perf"), num(m, "perfRank"), Json.str(m, "perfText")) : null;
        return new EmuReady.Listing(Json.str(m, "id"), Json.str(m, "gameId"), Json.str(m, "gameTitle"), dv, sc, Json.str(m, "notes"), Json.str(m, "author"), Json.str(m, "createdAt"),
                Json.str(m, "status"), num(m, "up"), num(m, "down"), 0, null, Boolean.TRUE.equals(m.get("verified")), Collections.emptyList());
    }
    private static long num(Map<String, Object> m, String k) { Object v = m.get(k); return v instanceof Number ? ((Number) v).longValue() : 0; }

    /** The per-game keys a setting is stored in (Recommend.prefKeys, RAM saver's two) */
    static List<String> keys(String titleId, String setting) {
        if (setting.equals(Community.RAM_SAVER)) return Arrays.asList("ram_saver", "ram_saver_strong");
        Profile p = Profile.of(titleId);
        switch (setting) {
            case Community.WINDOW: case Community.RENDER_PCT: case Community.GFX_QUALITY:   // a render_cfg game writes the three together (Prefs.render)
                return p != null && p.renderCfg() ? Arrays.asList("window", "render_pct", "gfx_quality") : Collections.singletonList("window");
            case Community.SCENE: return Collections.singletonList("scene_res");
            case Community.SCREEN_SCALE: return Collections.singletonList("screen_scale");
            case Community.ASPECT: return Collections.singletonList("aspect");
            case Community.DECOUPLE: return Collections.singletonList("decouple");
            case Community.GPU_TIMING: return Collections.singletonList("gpu_ts");
            case Community.INSTANCED: return Collections.singletonList("vk_instance");
            case Community.CLASSIC_RP: return Collections.singletonList("vk_classic_rp");
            case Community.FP16: return Collections.singletonList("vk_fp16");
            case Community.PSO_ASYNC: return Collections.singletonList("vk_pso_async");
            case Community.LAYER_BUILD: return Collections.singletonList("layer_build");
            case Community.FAST_CORES: return Collections.singletonList("pin_threads");
            default: return Recommend.prefKeys(setting, Prefs.dlssGame(titleId));
        }
    }

    /** Keeps the values the settings are about to replace (each key: absent, or its type and value), for Undo */
    static void keepForUndo(Context c, String titleId, Set<String> settings) {
        SharedPreferences p = Prefs.of(c);
        Map<String, ?> all = p.getAll();
        Map<String, Object> keep = new LinkedHashMap<>();
        for (String s : settings) for (String k : keys(titleId, s)) {
            String full = Prefs.gameKey(k, titleId);
            Object v = all.get(full);
            keep.put(full, v == null ? null : Arrays.asList(v instanceof Integer ? "i" : v instanceof Boolean ? "b" : v instanceof Float ? "f" : v instanceof Long ? "l" : "s", String.valueOf(v)));
        }
        p.edit().putString(Prefs.gameKey(UNDO, titleId), Json.write(keep)).commit();
    }

    static boolean canUndo(Context c, String titleId) { return Prefs.of(c).contains(Prefs.gameKey(UNDO, titleId)); }

    static void undo(Context c, String titleId) {
        SharedPreferences p = Prefs.of(c);
        p.edit().remove(Prefs.gameKey(APPLIED, titleId)).commit();
        String s = p.getString(Prefs.gameKey(UNDO, titleId), null);
        SharedPreferences.Editor e = p.edit();
        if (s != null) {
            Map<String, Object> m;
            try { m = Json.obj(Json.parse(s)); } catch (IllegalArgumentException x) { m = null; }
            if (m != null) for (Map.Entry<String, Object> en : m.entrySet()) {
                if (!en.getKey().endsWith("@" + titleId)) continue;   // only this game's keys (Prefs.gameKey)
                List<Object> tv = Json.list(en.getValue());
                if (tv.size() != 2) { e.remove(en.getKey()); continue; }
                String t = String.valueOf(tv.get(0)), v = String.valueOf(tv.get(1));
                try {
                    switch (t) {
                        case "i": e.putInt(en.getKey(), Integer.parseInt(v)); break;
                        case "b": e.putBoolean(en.getKey(), Boolean.parseBoolean(v)); break;
                        case "f": e.putFloat(en.getKey(), Float.parseFloat(v)); break;
                        case "l": e.putLong(en.getKey(), Long.parseLong(v)); break;
                        default: e.putString(en.getKey(), v);
                    }
                } catch (NumberFormatException x) { e.remove(en.getKey()); }
            }
        }
        e.remove(Prefs.gameKey(UNDO, titleId));
        e.commit();
    }

    /** Writes one setting as the game's own value, as its row on the game page would */
    static void set(Context c, String titleId, String setting, String v) {
        switch (setting) {
            case Recommend.RES_PRESET: Prefs.resPreset(c, titleId, v); break;
            case Recommend.UPSCALER:
                if (Prefs.dlssGame(titleId)) GameUpscaler.dlssMode(c, titleId, Recommend.index(Recommend.DLSS_MODES, v));
                else GameUpscaler.mode(c, titleId, Recommend.index(Recommend.UPSCALERS, v));
                break;
            case Recommend.HOLD60: Prefs.hold60(c, titleId, Recommend.bool(v, false)); break;
            case Recommend.FPS_CAP: Prefs.fpsCap(c, titleId, Recommend.cap(v, Prefs.limited(titleId))); break;
            case Recommend.DRS: Prefs.drs(c, titleId, Recommend.index(Recommend.DRS_VALUES, v)); break;
            case Recommend.VEGETATION: Prefs.fullVegetation(c, titleId, Recommend.bool(v, true)); break;
            case Recommend.SKIP_LAYERS: Prefs.skipLayers(c, titleId, Recommend.bool(v, false)); break;
            case Community.RAM_SAVER:
                Prefs.ramSaver(c, titleId, !v.equals("off"));
                Prefs.ramSaverStrong(c, titleId, v.equals("strong"));
                break;
            case Community.WINDOW: case Community.RENDER_PCT: case Community.GFX_QUALITY: {
                Profile p = Profile.of(titleId);
                if (p == null || !p.renderCfg()) { Prefs.gameWindow(c, titleId, v); break; }
                Profile.Render r = Prefs.render(c, p, titleId);   // one of the three, the other two as they are (written together, as the page does)
                String out = setting.equals(Community.WINDOW) ? v : r.out;
                int pct = setting.equals(Community.RENDER_PCT) ? Integer.parseInt(v) : r.pct;
                boolean q = setting.equals(Community.GFX_QUALITY) ? v.equals("quality") : r.quality;
                Prefs.render(c, titleId, new Profile.Render(out, pct, q));
                break;
            }
            case Community.SCENE: Prefs.sceneRes(c, titleId, v.equals(Community.SCENE_DEFAULT) ? null : v); break;
            case Community.SCREEN_SCALE: GameUpscaler.screen(c, titleId, Recommend.index(DlssTune.SCREEN_KEYS, v)); break;
            case Community.ASPECT: Prefs.aspect(c, titleId, v.equals(Community.ASPECT_SHIPPED) ? null : v); break;
            case Community.DECOUPLE: Prefs.decouple(c, titleId, Recommend.bool(v, true)); break;
            case Recommend.KEEP_GPU: Prefs.keepGpuUp(c, titleId, Recommend.bool(v, false)); break;
            case Community.GPU_TIMING: Prefs.gpuTs(c, titleId, v); break;
            case Community.INSTANCED: Prefs.instancedDraws(c, titleId, Recommend.bool(v, false)); break;
            case Community.CLASSIC_RP: Prefs.classicPasses(c, titleId, Recommend.bool(v, false)); break;
            case Community.FP16: Prefs.fp16(c, titleId, Recommend.bool(v, false)); break;
            case Community.PSO_ASYNC: Prefs.psoAsync(c, titleId, Recommend.bool(v, true)); break;
            case Community.LAYER_BUILD: Prefs.layerBuild(c, titleId, Recommend.bool(v, true)); break;
            case Community.FAST_CORES: Prefs.pinThreads(c, titleId, Recommend.bool(v, false)); break;
            default:
                if (setting.startsWith(Recommend.OPTION)) Prefs.gameOption(c, titleId, setting.substring(Recommend.OPTION.length()), Recommend.bool(v, false));
        }
    }

    /** What applying a report does here: the settings it changes, the driver folder it picks (null: the driver stays), and why the driver stays when it does */
    static final class Plan {
        final List<Community.Change> changes;
        final Map<String, String> values;
        final List<String> dropped;
        final String driverChoice, driverMissing;
        Plan(List<Community.Change> changes, Map<String, String> values, List<String> dropped, String driverChoice, String driverMissing) {
            this.changes = changes; this.values = values; this.dropped = dropped; this.driverChoice = driverChoice; this.driverMissing = driverMissing;
        }
        boolean empty() { return changes.isEmpty() && driverChoice == null; }
    }

    static Plan plan(Context c, String titleId, Community.Snapshot s) {
        List<String> dropped = new ArrayList<>();
        Map<String, String> use = Community.usable(s.settings, offer(titleId), dropped);
        // A game with Resolution presets takes its window and 3D scene from the preset unless the choice is Advanced: then theirs would do nothing here
        if (!ResPresets.presets(Profile.of(titleId)).isEmpty()) {
            String rc = use.containsKey(Recommend.RES_PRESET) ? use.get(Recommend.RES_PRESET) : Prefs.resolutionChoice(c, titleId);
            if (!ResPresets.ADVANCED.equals(rc)) { use.remove(Community.WINDOW); use.remove(Community.SCENE); }
        }
        Map<String, String> now = current(c, titleId);
        List<Community.Change> ch = Community.diff(now, use);
        Map<String, String> vals = new LinkedHashMap<>();
        for (Community.Change x : ch) vals.put(x.setting, x.theirs);
        String choice = null, missing = null;
        if (s.driver != null) {
            String cur = Prefs.driverChoice(c, titleId);
            if (s.driver.system()) { if (!Recommend.SYSTEM.equals(cur)) choice = Recommend.SYSTEM; }
            else {
                String f = Community.installedDriver(s.driver, installed(c));
                if (f == null) missing = s.driver.label();
                else if (!f.equals(cur)) choice = f;
            }
        }
        return new Plan(ch, vals, dropped, choice, missing);
    }

    static void apply(Context c, String titleId, Plan p) {
        Set<String> touched = new LinkedHashSet<>(p.values.keySet());
        if (p.driverChoice != null) touched.add(Recommend.DRIVER);
        keepForUndo(c, titleId, touched);
        for (Map.Entry<String, String> e : p.values.entrySet()) set(c, titleId, e.getKey(), e.getValue());
        if (p.driverChoice != null) GpuDriver.choice(c, titleId, p.driverChoice);
    }

    // ---- Calls off the UI thread ----

    interface Call<T> { T run() throws IOException; }
    interface Done<T> { void with(T value, IOException error); }

    static <T> void bg(Call<T> call, Done<T> done) {
        new Thread(() -> {
            T v = null; IOException err = null;
            try { v = call.run(); } catch (IOException e) { err = e; } catch (RuntimeException e) { err = new IOException(e.getMessage() == null ? e.toString() : e.getMessage(), e); }
            T fv = v; IOException fe = err;
            UI.post(() -> done.with(fv, fe));
        }, "community").start();
    }

    /**
     * A failed call as the player reads it, logged once (logFailure): the app's words for each kind of failure (EmuReady.kind), never the site's or Clerk's text;
     * a Plain failure is the app's own message
     */
    static String why(String op, IOException e) {
        logFailure(op, e);
        return text(e);
    }

    private static String text(IOException e) {
        switch (EmuReady.kind(e)) {
            case OWN: return e.getMessage();
            case NO_NETWORK: return Tx.s(R.string.community_no_network);
            case TIMEOUT: return Tx.s(R.string.community_timeout);
            case TOO_MANY: return Tx.s(R.string.community_too_many);
            case SIGNED_OUT: return Tx.s(R.string.community_err_signed_out);
            case NOT_ALLOWED: return Tx.s(R.string.community_err_not_allowed);
            case NOT_FOUND: return Tx.s(R.string.community_err_not_found);
            case REFUSED: return Tx.s(R.string.community_err_refused);
            case CONFLICT: return Tx.s(R.string.community_err_conflict);
            case SERVER: return Tx.s(R.string.community_err_server);
            case WRONG_PASSWORD: return Tx.s(R.string.community_err_wrong_password);
            case WRONG_CODE: return Tx.s(R.string.community_err_wrong_code);
            case NO_ACCOUNT: return Tx.s(R.string.community_err_no_account);
            case SIGN_IN: return Tx.s(R.string.community_err_sign_in);
            default: return Tx.s(R.string.community_err_other);
        }
    }

    /** A failed read (the reports, a report's details): as why, with one line for any answer of the site that is not a known kind of wait */
    static String whyRead(String op, IOException e) {
        logFailure(op, e);
        EmuReady.Failure k = EmuReady.kind(e);
        boolean site = e instanceof EmuReady.ApiException && k != EmuReady.Failure.TOO_MANY;
        return site ? Tx.s(R.string.community_read_failed) : text(e);
    }

    /** A failed call in the log: the operation, the HTTP status and the error code (EmuReady.failure), never the server's text */
    private static void logFailure(String op, IOException e) { android.util.Log.w("nxnative", EmuReady.failure(op, e)); }

    // ---- The page ----

    /** Builds the tab into content; again builds the page once more (after an answer or a choice) */
    static void page(MainActivity a, LinearLayout content, Game g, Runnable again) {
        String id = g.titleId;
        if (!id.equals(shownFor)) { shownFor = id; results.clear(); error = null; choices = null; notOnSite = false; more = false; page = 0; loading = false; }
        TextView intro = Ui.add(content, Ui.small(a, Tx.s(R.string.community_intro)), 6);
        intro.setPadding(Ui.dp(a, 4), 0, Ui.dp(a, 4), 0);

        if (!on(a)) {
            LinearLayout card = Ui.add(content, Ui.card(a), 12);
            card.setPadding(Ui.dp(a, 14), Ui.dp(a, 12), Ui.dp(a, 14), Ui.dp(a, 12));
            card.addView(Ui.text(a, Tx.s(R.string.community_off_title), 15, R.color.bn_text, 700));
            Ui.add(card, Ui.small(a, Tx.s(R.string.community_off_text)), 6);
            Ui.add(card, Ui.button(a, Tx.s(R.string.community_turn_on), Ui.Kind.PRIMARY, v -> { on(a, true); again.run(); }), 10, Ui.wrap());
            return;
        }

        account(a, content, g, again);

        EmuReady.Listing from = canUndo(a, id) ? applied(a, id) : null;
        if (from != null) {
            // Design B: a banner, a line and the report's own card in one box, so the applied settings read as one thing; the card's button undoes them
            LinearLayout box = Ui.add(content, Ui.card(a), 12);
            box.setPadding(Ui.dp(a, 14), Ui.dp(a, 12), Ui.dp(a, 14), Ui.dp(a, 10));
            Ui.add(box, Ui.text(a, Tx.s(R.string.community_applied_banner), 15, R.color.bn_leaf, 700), 0);
            Ui.add(box, Ui.small(a, Tx.s(R.string.community_applied_banner_text)), 4);
            Ui.add(box, Ui.divider(a), 10, new LinearLayout.LayoutParams(LinearLayout.LayoutParams.MATCH_PARENT, Ui.dp(a, 1)));
            for (EmuReady.Listing r : results) if (r.id.equals(from.id)) { from = r; break; }   // the loaded one, with its votes now
            LinearLayout report = Ui.add(box, new LinearLayout(a), 10);
            report.setOrientation(LinearLayout.VERTICAL);
            card(a, report, g, from, Prefs.facts(a, Prefs.driverChoice(a, id)), socIds(myDevices(a)), again);
        }

        Ui.add(content, Ui.button(a, Tx.s(R.string.community_share), Ui.Kind.PRIMARY, v -> share(a, g, again)), 12, Ui.wrap());

        List<EmuReady.Device> devs = myDevices(a);
        if (devs.isEmpty()) scope = ALL;
        Ui.add(content, Ui.tabs(a, new String[] {Tx.s(R.string.community_all_phones), Tx.s(R.string.community_my_devices), Tx.s(R.string.community_my_chip)}, scope, k -> {
            if (k != ALL && myDevices(a).isEmpty()) { pickDevices(a, l -> { scope = l.isEmpty() ? ALL : k; restart(); again.run(); }); return; }
            scope = k; restart(); again.run();
        }), 12);
        if (!devs.isEmpty()) {
            // My device's chip only says which chips it searches (from the picked devices); the devices are changed under My devices
            String what = scope == CHIP ? Tx.s(R.string.community_your_chips, names(devs, true)) : Tx.s(R.string.community_your_devices, names(devs, false));
            TextView t = Ui.add(content, Ui.small(a, what), 6);
            t.setPadding(Ui.dp(a, 4), 0, Ui.dp(a, 4), 0);
            if (scope != CHIP) t.setOnClickListener(v -> pickDevices(a, l -> { restart(); again.run(); }));
        }

        LinearLayout list = Ui.add(content, new LinearLayout(a), 8);
        list.setOrientation(LinearLayout.VERTICAL);

        if (error != null) {
            Ui.add(list, Ui.status(a, error, R.color.bn_danger), 8);
            Ui.add(list, Ui.button(a, Tx.s(R.string.community_try_again), Ui.Kind.TONAL, v -> { restart(); again.run(); }), 8, Ui.wrap());
            return;
        }
        if (choices != null) { chooseGame(a, list, g, again); return; }
        if (notOnSite) { notOnSite(a, list, g, again); return; }
        if (entry != null && entry.shared()) Ui.add(list, Ui.small(a, Tx.s(R.string.community_shared_entry, entry.name)), 4);

        Map<String, String> myFacts = Prefs.facts(a, Prefs.driverChoice(a, id));
        List<String> mySocs = socIds(devs);
        for (EmuReady.Listing l : Community.rank(results, myFacts, mySocs)) {
            LinearLayout one = Ui.add(list, Ui.card(a), 10);
            one.setPadding(Ui.dp(a, 14), Ui.dp(a, 12), Ui.dp(a, 14), Ui.dp(a, 10));
            card(a, one, g, l, myFacts, mySocs, again);
        }
        if (loading) { Ui.add(list, busy(a), 12); }
        else if (results.isEmpty() && page > 0) Ui.add(list, Ui.small(a, Tx.s(scope == ALL ? R.string.community_none : scope == DEVICES ? R.string.community_none_devices : R.string.community_none_chip)), 8);
        else if (more) Ui.add(list, Ui.button(a, Tx.s(R.string.community_more), Ui.Kind.SOFT, v -> load(a, g, again)), 10, Ui.wrap());
        if (!loading && page == 0) { load(a, g, again); Ui.add(list, busy(a), 12); }
    }

    /** A bar that moves while a call runs */
    private static android.widget.ProgressBar busy(Context c) { android.widget.ProgressBar b = Ui.progress(c); b.setIndeterminate(true); return b; }

    private static void restart() { results.clear(); error = null; choices = null; notOnSite = false; more = false; page = 0; loading = false; }

    /** The next page of reports, after finding this app's entry, the system and this game on the site (each once) */
    private static void load(MainActivity a, Game g, Runnable again) {
        if (loading) return;
        loading = true;
        String id = g.titleId;
        int sc = scope;
        List<EmuReady.Device> devs = myDevices(a);
        int want = page + 1;
        EmuReady api = api(a);
        bg(() -> {
            if (entry == null) entry = api.entry();
            if (entry == null) throw new EmuReady.Plain(Tx.s(R.string.community_no_entry));
            String[] sg = siteGame(a, id);
            if (sg == null) {
                if (systems == null) systems = api.systems();
                List<EmuReady.GameRef> found = api.findGames(systems, g.name);
                EmuReady.GameRef m = match(found, id, g.name);
                if (m == null) return found;   // the page asks
                siteGame(a, id, m);
                sg = new String[] {m.id, m.title};
            }
            List<EmuReady.Device> ds = devs;
            if (sc == CHIP && socIds(ds).size() < ds.size()) { ds = filled(api, ds); myDevices(a, ds); }   // kept before the chip's ID was
            return api.listings(entry.id, sg[0], sc == DEVICES ? deviceIds(ds) : null, sc == CHIP ? socIds(ds) : null, want);
        }, (Object v, IOException e) -> {
            if (!id.equals(shownFor)) return;
            loading = false;
            if (e != null) error = whyRead("reports.lookup", e);
            else if (v instanceof EmuReady.Page) { EmuReady.Page p = (EmuReady.Page) v; results.addAll(p.listings); more = p.more; page = want; }
            else {
                @SuppressWarnings("unchecked") List<EmuReady.GameRef> found = (List<EmuReady.GameRef>) v;
                if (found.isEmpty()) notOnSite = true; else choices = found;
            }
            again.run();
        });
    }

    private static void chooseGame(MainActivity a, LinearLayout list, Game g, Runnable again) {
        Ui.add(list, Ui.small(a, Tx.s(R.string.community_which_game, g.name)), 6);
        LinearLayout card = Ui.add(list, Ui.listCard(a), 8);
        for (EmuReady.GameRef r : choices) {
            Ui.Setting s = new Ui.Setting(a, "🎮", r.title == null ? r.id : r.title, v -> { siteGame(a, g.titleId, r); restart(); again.run(); }).chevron(a);
            if (r.system != null) s.value(r.system);   // the same name on Switch 1 and Switch 2: the system tells them apart
            card.addView(s.view);
        }
        Ui.add(list, Ui.button(a, Tx.s(R.string.community_none_of_these), Ui.Kind.QUIET, v -> { choices = null; notOnSite = true; again.run(); }), 8, Ui.wrap());
    }

    private static void notOnSite(MainActivity a, LinearLayout list, Game g, Runnable again) {
        LinearLayout card = Ui.add(list, Ui.card(a), 8);
        card.setPadding(Ui.dp(a, 14), Ui.dp(a, 12), Ui.dp(a, 14), Ui.dp(a, 12));
        card.addView(Ui.text(a, Tx.s(R.string.community_not_on_site_title), 15, R.color.bn_text, 700));
        Ui.add(card, Ui.small(a, Tx.s(R.string.community_not_on_site_text, g.name)), 6);
        Ui.add(card, Ui.button(a, Tx.s(R.string.community_add_game), Ui.Kind.TONAL, v -> a.openLink(EmuReady.NEW_GAME)), 10, Ui.wrap());
        Ui.add(card, Ui.button(a, Tx.s(R.string.community_try_again), Ui.Kind.QUIET, v -> { restart(); again.run(); }), 4, Ui.wrap());
    }

    // ---- The account ----

    private static void account(MainActivity a, LinearLayout content, Game g, Runnable again) {
        EmuReadyAuth au = auth(a);
        LinearLayout card = Ui.add(content, Ui.listCard(a), 12);
        if (au.signedIn()) {
            String n = au.name();
            Ui.Setting s = new Ui.Setting(a, "👤", Tx.s(R.string.community_signed_in), v -> Ui.confirmDanger(a, Tx.s(R.string.community_sign_out), Tx.s(R.string.community_sign_out_text),
                    Tx.s(R.string.community_sign_out), () -> bg(() -> { au.signOut(); return null; }, (Object x, IOException e) -> { restart(); again.run(); })))
                    .value(n == null ? Tx.s(R.string.community_account) : n).chevron(a);
            s.status(Tx.s(R.string.community_tap_to_sign_out));
            card.addView(s.view);
        } else {
            card.addView(new Ui.Setting(a, "👤", Tx.s(R.string.community_sign_in), v -> signIn(a, () -> { restart(); again.run(); })).value(Tx.s(R.string.community_sign_in_text)).chevron(a).view);
            card.addView(new Ui.Setting(a, "✨", Tx.s(R.string.community_create_account), v -> a.openLink(EmuReady.SIGN_UP)).value(Tx.s(R.string.community_create_account_text)).chevron(a).view);
        }
    }

    private static EditText field(Activity a, String hint, int type) {
        EditText t = new EditText(a);
        t.setHint(hint);
        t.setInputType(type);
        t.setSingleLine((type & InputType.TYPE_TEXT_FLAG_MULTI_LINE) == 0);
        return t;
    }

    /** Signs in through Clerk's steps (EmuReadyAuth): identifier, then password or an e-mailed code, then a second code when Clerk asks; then done.run() */
    static void signIn(Activity a, Runnable done) {
        EmuReadyAuth au = auth(a);
        LinearLayout box = new LinearLayout(a);
        box.setOrientation(LinearLayout.VERTICAL);
        AlertDialog d = Ui.sheet(a, Tx.s(R.string.community_sign_in_title), box).setNegativeButton(Tx.s(R.string.common_cancel), null).create();
        TextView msg = Ui.status(a, "", R.color.bn_danger);
        msg.setVisibility(View.GONE);
        Runnable[] first = {null};
        first[0] = () -> {
            box.removeAllViews();
            Ui.add(box, Ui.small(a, Tx.s(R.string.community_sign_in_explain)), 4);
            EditText who = Ui.add(box, field(a, Tx.s(R.string.community_identifier), InputType.TYPE_CLASS_TEXT | InputType.TYPE_TEXT_VARIATION_EMAIL_ADDRESS), 10);
            Ui.add(box, msg, 6);
            Button go = Ui.add(box, Ui.button(a, Tx.s(R.string.community_continue), Ui.Kind.PRIMARY, null), 10, Ui.wrap());
            go.setOnClickListener(v -> {
                String i = who.getText().toString().trim();
                if (i.isEmpty()) return;
                go.setEnabled(false); msg.setVisibility(View.GONE);
                bg(() -> au.start(i), (EmuReadyAuth.Step s, IOException e) -> {
                    go.setEnabled(true);
                    if (e != null) { show(msg, why("clerk.sign_ins", e)); return; }
                    proof(a, d, box, msg, s, false, done, first[0]);
                });
            });
            who.setOnEditorActionListener((v, act, ev) -> { if (act == EditorInfo.IME_ACTION_DONE || act == EditorInfo.IME_ACTION_GO) { go.performClick(); return true; } return false; });
            Ui.add(box, Ui.button(a, Tx.s(R.string.community_create_account), Ui.Kind.QUIET, v -> { if (a instanceof MainActivity) ((MainActivity) a).openLink(EmuReady.SIGN_UP); }), 4, Ui.wrap());
        };
        first[0].run();
        d.show();
    }

    private static void show(TextView msg, String s) { msg.setText(s); msg.setVisibility(View.VISIBLE); }

    /** The proof step: a password, or an e-mailed code (first or second factor) */
    private static void proof(Activity a, AlertDialog d, LinearLayout box, TextView msg, EmuReadyAuth.Step s, boolean second, Runnable done, Runnable back) {
        if (s.done()) { finish(a, d, done); return; }
        if (s.needsSecond() && !second) { proof(a, d, box, msg, s, true, done, back); return; }
        EmuReadyAuth au = auth(a);
        box.removeAllViews();
        msg.setVisibility(View.GONE);
        EmuReadyAuth.Factor pw = second ? null : s.first("password"), code = second ? s.second("email_code") : s.first("email_code");
        EmuReadyAuth.Factor totp = second ? s.second("totp") : null;
        if (!second && !s.needsFirst() || second && code == null && totp == null) {
            Ui.add(box, Ui.small(a, Tx.s(R.string.community_sign_in_on_site)), 4);   // a step this app does not do (a new password, a phone code): the site does
            return;
        }
        if (pw != null) {
            EditText p = Ui.add(box, field(a, Tx.s(R.string.community_password), InputType.TYPE_CLASS_TEXT | InputType.TYPE_TEXT_VARIATION_PASSWORD), 6);
            Ui.add(box, msg, 6);
            Button go = Ui.add(box, Ui.button(a, Tx.s(R.string.community_sign_in), Ui.Kind.PRIMARY, null), 10, Ui.wrap());
            go.setOnClickListener(v -> {
                String t = p.getText().toString();
                if (t.isEmpty()) return;
                go.setEnabled(false);
                bg(() -> au.password(s, t), (EmuReadyAuth.Step n, IOException e) -> { go.setEnabled(true); if (e != null) show(msg, why("clerk.password", e)); else proof(a, d, box, msg, n, false, done, back); });
            });
            if (code != null) Ui.add(box, Ui.button(a, Tx.s(R.string.community_email_code_instead), Ui.Kind.QUIET, v -> sendCode(a, d, box, msg, s, code, false, done, back)), 4, Ui.wrap());
        } else if (totp != null && code == null) {
            codeEntry(a, d, box, msg, s, "totp", Tx.s(R.string.community_app_code), true, done, back);
        } else if (code != null) {
            sendCode(a, d, box, msg, s, code, second, done, back);
            return;
        }
        Ui.add(box, Ui.button(a, Tx.s(R.string.common_back), Ui.Kind.QUIET, v -> back.run()), 4, Ui.wrap());
    }

    private static void sendCode(Activity a, AlertDialog d, LinearLayout box, TextView msg, EmuReadyAuth.Step s, EmuReadyAuth.Factor f, boolean second, Runnable done, Runnable back) {
        box.removeAllViews();
        Ui.add(box, busy(a), 8);
        bg(() -> auth(a).sendCode(s, f, second), (EmuReadyAuth.Step n, IOException e) -> {
            if (e != null) { box.removeAllViews(); Ui.add(box, msg, 6); show(msg, why("clerk.prepare_code", e)); Ui.add(box, Ui.button(a, Tx.s(R.string.common_back), Ui.Kind.QUIET, v -> back.run()), 4, Ui.wrap()); return; }
            codeEntry(a, d, box, msg, n, "email_code", Tx.s(R.string.community_code_sent, f.shown == null ? "" : f.shown), second, done, back);
        });
    }

    private static void codeEntry(Activity a, AlertDialog d, LinearLayout box, TextView msg, EmuReadyAuth.Step s, String strategy, String text, boolean second, Runnable done, Runnable back) {
        box.removeAllViews();
        Ui.add(box, Ui.small(a, text), 4);
        EditText c = Ui.add(box, field(a, Tx.s(R.string.community_code), InputType.TYPE_CLASS_NUMBER), 8);
        Ui.add(box, msg, 6);
        msg.setVisibility(View.GONE);
        Button go = Ui.add(box, Ui.button(a, Tx.s(R.string.community_sign_in), Ui.Kind.PRIMARY, null), 10, Ui.wrap());
        go.setOnClickListener(v -> {
            String t = c.getText().toString().trim();
            if (t.isEmpty()) return;
            go.setEnabled(false);
            bg(() -> auth(a).code(s, strategy, t, second), (EmuReadyAuth.Step n, IOException e) -> {
                go.setEnabled(true);
                if (e != null) { show(msg, why("clerk.attempt_code", e)); return; }
                if (n.done()) finish(a, d, done);
                else if (n.needsSecond() && !second) proof(a, d, box, msg, n, true, done, back);
                else show(msg, Tx.s(R.string.community_sign_in_on_site));
            });
        });
        Ui.add(box, Ui.button(a, Tx.s(R.string.common_back), Ui.Kind.QUIET, v -> back.run()), 4, Ui.wrap());
    }

    /** Signed in at Clerk: the site's own account (its name), then done */
    private static void finish(Activity a, AlertDialog d, Runnable done) {
        EmuReadyAuth au = auth(a);
        bg(() -> api(a).me(), (EmuReady.User u, IOException e) -> {
            if (e != null) {
                au.forget();
                String w = why("auth.getSession", e);
                Toast.makeText(a, e instanceof EmuReady.ApiException && ((EmuReady.ApiException) e).signedOut() ? Tx.s(R.string.community_no_site_account) : w, Toast.LENGTH_LONG).show();
                d.dismiss();
                return;
            }
            au.name(u.name);
            d.dismiss();
            Toast.makeText(a, Tx.s(R.string.community_signed_in_as, u.name == null ? "" : u.name), Toast.LENGTH_SHORT).show();
            done.run();
        });
    }

    // ---- A report ----

    private static String closenessTag(int k) {
        return k == 3 ? Tx.s(R.string.community_same_gpu_driver) : k == 2 ? Tx.s(R.string.community_same_gpu) : k == 1 ? Tx.s(R.string.community_same_chip) : null;
    }

    /** One report, filled into a card the caller made (and padded): a row of the list, or the box of the applied report (page) */
    private static void card(MainActivity a, LinearLayout card, Game g, EmuReady.Listing l, Map<String, String> myFacts, List<String> mySocs, Runnable again) {
        Community.Snapshot s = Community.of(l);
        LinearLayout head = Ui.row(a);
        card.addView(head);
        head.addView(Ui.text(a, l.performance == null ? "?" : l.performance.label, 15, R.color.bn_text, 700), Ui.weight());
        String close = closenessTag(Community.closeness(s, l.device == null ? null : l.device.socId, myFacts, mySocs));
        if (close != null) head.addView(Ui.tag(a, close, false), Ui.wrap());
        EmuReady.Listing on = applied(a, g.titleId);
        boolean mine = on != null && on.id.equals(l.id);   // the report this game's settings came from: tagged, and its button undoes them, wherever it shows
        if (mine) {
            View gap = new View(a);
            head.addView(gap, new LinearLayout.LayoutParams(Ui.dp(a, 6), 1));
            head.addView(Ui.tag(a, Tx.s(R.string.community_applied_tag), false), Ui.wrap());
        }
        String phone = l.device == null ? "?" : l.device.name() + (l.device.soc == null ? "" : " · " + l.device.soc);
        Ui.add(card, Ui.body(a, phone), 2);
        List<String> meta = new ArrayList<>();
        if (s != null && s.driver != null) meta.add(s.driver.label());
        if (s != null && s.app != null) meta.add(Tx.s(R.string.community_app_version, s.app));
        meta.add(l.day());
        if (l.author != null) meta.add(l.author);
        Ui.add(card, Ui.small(a, android.text.TextUtils.join(" · ", meta)), 2);
        if (s != null && s.app != null && !s.app.equals(BuildConfig.VERSION_NAME)) {
            boolean otherChain = s.chain != null && !s.chain.equals(BuildConfig.NX_DMSH_VK_CHAIN);
            if (otherChain) Ui.add(card, Ui.small(a, Tx.s(R.string.community_other_version)), 4);
        }
        if (s == null) Ui.add(card, Ui.small(a, Tx.s(R.string.community_no_settings)), 4);
        String notes = Community.plainNotes(l.notes);
        if (!notes.isEmpty()) {
            TextView n = Ui.add(card, Ui.body(a, notes), 6);
            n.setMaxLines(3);
            n.setEllipsize(android.text.TextUtils.TruncateAt.END);
        }
        LinearLayout row = Ui.add(card, Ui.row(a), 8);
        row.addView(Ui.button(a, "👍 " + l.up, Boolean.TRUE.equals(l.myVote) ? Ui.Kind.TONAL : Ui.Kind.SOFT, v -> vote(a, l, true, again)), Ui.wrap());
        View gap = new View(a);
        row.addView(gap, new LinearLayout.LayoutParams(Ui.dp(a, 8), 1));
        row.addView(Ui.button(a, "👎 " + l.down, Boolean.FALSE.equals(l.myVote) ? Ui.Kind.TONAL : Ui.Kind.SOFT, v -> vote(a, l, false, again)), Ui.wrap());
        row.addView(Ui.spacer(a));
        if (mine) row.addView(Ui.button(a, Tx.s(R.string.community_undo_short), Ui.Kind.PRIMARY, v -> {   // yellow, as the app's other main buttons: it is what this card is for now
            undo(a, g.titleId);
            Toast.makeText(a, Tx.s(R.string.community_undone), Toast.LENGTH_SHORT).show();
            again.run();
        }), Ui.wrap());
        else if (applicable(g.titleId, s)) row.addView(Ui.button(a, Tx.s(R.string.community_apply_short), Ui.Kind.TONAL, v -> applyReport(a, g.titleId, l, null, again)), Ui.wrap());
        row.addView(Ui.button(a, Tx.s(R.string.community_details), Ui.Kind.QUIET, v -> details(a, g, l, again)), Ui.wrap());
        Ui.focusCard(a, card, v -> details(a, g, l, again));
    }

    private static void replace(EmuReady.Listing l) {
        for (int k = 0; k < results.size(); k++) if (results.get(k).id.equals(l.id)) results.set(k, l);
    }

    private static void vote(MainActivity a, EmuReady.Listing l, boolean up, Runnable again) {
        if (!auth(a).signedIn()) { signIn(a, () -> vote(a, l, up, again)); return; }
        String id = shownFor;
        bg(() -> api(a).vote(l.id, up), (Boolean v, IOException e) -> {
            if (e != null) {
                if (e instanceof EmuReady.ApiException && ((EmuReady.ApiException) e).signedOut()) auth(a).forget();
                Toast.makeText(a, why("listings.vote", e), Toast.LENGTH_LONG).show();
                return;
            }
            if (id != null && id.equals(shownFor)) { replace(l.withVote(v)); again.run(); }
        });
    }

    /** A report's details (from listings.byId: its fields and the account's vote) and what applying it would do here */
    private static void details(MainActivity a, Game g, EmuReady.Listing brief, Runnable again) {
        LinearLayout box = new LinearLayout(a);
        box.setOrientation(LinearLayout.VERTICAL);
        Ui.add(box, busy(a), 8);
        AlertDialog d = Ui.sheet(a, (brief.performance == null ? "" : brief.performance.label + " · ") + (brief.device == null ? "" : brief.device.name()), box)
                .setNegativeButton(Tx.s(R.string.common_close), null)
                .setNeutralButton(Tx.s(R.string.community_open_site), (x, w) -> a.openLink(EmuReady.listingUrl(brief.id))).create();
        d.show();
        fillDetails(a, d, box, g, brief, again);
    }

    /**
     * Reads the report (EmuReady.details) and fills its dialog. Only optional extras failed: the comparison and Apply as usual, with a small note. Its settings could
     * not be loaded: says so, with Retry and Apply off; never the site's own text (logFailure)
     */
    private static void fillDetails(MainActivity a, AlertDialog d, LinearLayout box, Game g, EmuReady.Listing brief, Runnable again) {
        box.removeAllViews();
        Ui.add(box, busy(a), 8);
        bg(() -> api(a).details(brief), (EmuReady.Details r, IOException e) -> {
            EmuReady.Details got = r != null ? r : EmuReady.Details.of(brief, null, e);
            if (got.error != null) logFailure("listings.byId", got.error);
            box.removeAllViews();
            if (got.kind == EmuReady.Details.Kind.SETTINGS_MISSING) {
                detailsHead(a, box, got.listing);
                Ui.add(box, Ui.section(a, Tx.s(R.string.community_settings_section)), 12);
                Ui.add(box, Ui.status(a, Tx.s(R.string.community_settings_failed), R.color.bn_danger), 4);
                LinearLayout row = Ui.add(box, Ui.row(a), 12);
                row.addView(Ui.button(a, Tx.s(R.string.community_try_again), Ui.Kind.TONAL, v -> fillDetails(a, d, box, g, brief, again)), Ui.wrap());
                View gap = new View(a);
                row.addView(gap, new LinearLayout.LayoutParams(Ui.dp(a, 8), 1));
                Button apply = Ui.button(a, Tx.s(R.string.community_apply), Ui.Kind.PRIMARY, null);
                apply.setEnabled(false);
                row.addView(apply, Ui.wrap());
                return;
            }
            if (got.kind == EmuReady.Details.Kind.EXTRAS_MISSING) Ui.add(box, Ui.small(a, Tx.s(R.string.community_details_partial)), 4);
            detailsBody(a, d, box, g, got.listing, again);
        });
    }

    /** A report's phone, rating, author, fields and notes: the top of its Details */
    private static void detailsHead(MainActivity a, LinearLayout box, EmuReady.Listing l) {
        if (l.device != null) Ui.add(box, Ui.body(a, l.device.name() + (l.device.soc == null ? "" : " · " + l.device.soc)), 4);
        if (l.performance != null && l.performance.description != null) Ui.add(box, Ui.small(a, l.performance.description), 2);
        Ui.add(box, Ui.small(a, Tx.s(R.string.community_by, l.author == null ? "?" : l.author, l.day()) + (l.verifiedDeveloper ? " · " + Tx.s(R.string.community_verified_developer) : "")), 2);
        for (EmuReady.FieldValue f : l.fields) {
            if (f.name.equals(Community.FIELD) || f.text().isEmpty()) continue;
            Ui.add(box, Ui.small(a, (f.label == null ? f.name : f.label) + ": " + f.text()), 2);
        }
        String notes = Community.plainNotes(l.notes);
        if (!notes.isEmpty()) Ui.add(box, Ui.body(a, notes), 8);
    }

    private static void detailsBody(MainActivity a, AlertDialog d, LinearLayout box, Game g, EmuReady.Listing l, Runnable again) {
        String id = g.titleId;
        detailsHead(a, box, l);
        Community.Snapshot s = Community.of(l);
        Ui.add(box, Ui.section(a, Tx.s(R.string.community_settings_section)), 12);
        if (s == null) { Ui.add(box, Ui.small(a, Tx.s(R.string.community_no_settings)), 4); return; }
        if (!id.equalsIgnoreCase(s.title)) { Ui.add(box, Ui.small(a, Tx.s(R.string.community_other_game)), 4); return; }
        if (s.chain != null && !s.chain.equals(BuildConfig.NX_DMSH_VK_CHAIN)) Ui.add(box, Ui.small(a, Tx.s(R.string.community_other_version_long, s.app == null ? "?" : s.app)), 4);
        if (s.driver != null) Ui.add(box, Ui.body(a, Tx.s(R.string.community_driver, s.driver.label())), 4);
        Plan p = plan(a, id, s);
        for (Community.Change c : p.changes)
            Ui.add(box, Ui.body(a, label(a, id, c.setting) + ": " + valueName(a, id, c.setting, c.now) + " → " + valueName(a, id, c.setting, c.theirs)), 4);
        if (p.driverChoice != null) Ui.add(box, Ui.body(a, Tx.s(R.string.common_gpu_driver) + ": " + GameSettings.driverShort(a, id) + " → " + s.driver.label()), 4);
        if (p.driverMissing != null) Ui.add(box, Ui.status(a, Tx.s(R.string.community_driver_missing, p.driverMissing), R.color.bn_danger), 6);
        if (!p.dropped.isEmpty()) Ui.add(box, Ui.small(a, Tx.s(R.string.community_dropped, android.text.TextUtils.join(", ", p.dropped))), 6);
        Map<String, String> info = Community.info(s.settings);   // frame generation, cheats, mods: shown, never applied
        if (!info.isEmpty()) {
            List<String> parts = new ArrayList<>();
            for (Map.Entry<String, String> e : info.entrySet()) parts.add(label(a, id, e.getKey()) + ": " + valueName(a, id, e.getKey(), e.getValue()));
            Ui.add(box, Ui.small(a, Tx.s(R.string.community_info_only, android.text.TextUtils.join(", ", parts))), 6);
        }
        if (p.empty()) { Ui.add(box, Ui.small(a, Tx.s(R.string.community_same_as_yours)), 6); return; }
        Ui.add(box, Ui.button(a, Tx.s(R.string.community_apply), Ui.Kind.PRIMARY, v -> {
            d.dismiss();
            applyReport(a, id, l, p, again);
        }), 12, Ui.wrap());
        Ui.add(box, Ui.small(a, Tx.s(R.string.community_apply_note)), 4);
    }

    /** Whether a report has settings this game can take: a snapshot of this game */
    private static boolean applicable(String titleId, Community.Snapshot s) { return s != null && titleId.equalsIgnoreCase(s.title); }

    /** Applies a report's settings (Details, or the card's own Apply) and keeps which report it was; p null works it out here */
    private static void applyReport(MainActivity a, String titleId, EmuReady.Listing l, Plan p, Runnable again) {
        Community.Snapshot s = Community.of(l);
        if (!applicable(titleId, s)) return;
        if (p == null) p = plan(a, titleId, s);
        if (p.empty()) { Toast.makeText(a, Tx.s(R.string.community_same_as_yours), Toast.LENGTH_SHORT).show(); return; }
        apply(a, titleId, p);
        applied(a, titleId, l);
        Toast.makeText(a, Tx.s(R.string.community_applied), Toast.LENGTH_LONG).show();
        again.run();
    }

    // ---- The player's devices on the site ----

    interface Picked { void with(List<EmuReady.Device> devices); }

    /** Picks the player's devices among the site's, one or several (each model of a handheld is its own device there), with a search that follows the typing,
     *  prefilled the first time with what Android says this device is; kept for every game with each device's SoC */
    static void pickDevices(MainActivity a, Picked done) {
        List<EmuReady.Device> chosen = new ArrayList<>(myDevices(a));
        List<EmuReady.Device> shown = new ArrayList<>();
        LinearLayout box = new LinearLayout(a);
        box.setOrientation(LinearLayout.VERTICAL);
        Ui.add(box, Ui.small(a, Tx.s(R.string.community_pick_phone_text, Build.MANUFACTURER + " " + Build.MODEL)), 4);
        LinearLayout mine = Ui.add(box, new LinearLayout(a), 8);
        mine.setOrientation(LinearLayout.VERTICAL);
        EditText q = Ui.add(box, field(a, Tx.s(R.string.community_phone_search), InputType.TYPE_CLASS_TEXT), 8);
        q.setImeOptions(EditorInfo.IME_ACTION_SEARCH);
        // First time: what Android calls this device. Later the field starts empty: a picked model's full name would find only that model, not its siblings
        if (chosen.isEmpty()) q.setText(Build.MODEL);
        LinearLayout found = Ui.add(box, new LinearLayout(a), 8);
        found.setOrientation(LinearLayout.VERTICAL);
        AlertDialog d = Ui.sheet(a, Tx.s(R.string.community_pick_phone), box)
                .setNegativeButton(Tx.s(R.string.common_cancel), null).setPositiveButton(Tx.s(R.string.common_done), null).create();
        Runnable[] draw = new Runnable[1];
        draw[0] = () -> {
            mine.removeAllViews();
            if (chosen.isEmpty()) Ui.add(mine, Ui.small(a, Tx.s(R.string.community_no_devices_yet)), 0);
            else {
                LinearLayout card = Ui.add(mine, Ui.listCard(a), 0);
                for (EmuReady.Device dv : new ArrayList<>(chosen))
                    card.addView(new Ui.Setting(a, "\u2705", dv.name(), v -> { chosen.removeIf(x -> x.id.equals(dv.id)); draw[0].run(); }).value(dv.soc).view);
            }
            found.removeAllViews();
            if (shown.isEmpty()) return;
            LinearLayout card = Ui.add(found, Ui.listCard(a), 4);
            for (EmuReady.Device dv : shown) {
                boolean on = chosen.stream().anyMatch(x -> x.id.equals(dv.id));
                card.addView(new Ui.Setting(a, on ? "\u2705" : "\uD83D\uDCF1", dv.name(), v -> {
                    if (!chosen.removeIf(x -> x.id.equals(dv.id))) chosen.add(dv);
                    draw[0].run();
                }).value(dv.soc).view);
            }
        };
        int[] gen = {0};
        Runnable search = () -> {
            String t = q.getText().toString().trim();
            int my = ++gen[0];
            if (t.length() < 2) { shown.clear(); draw[0].run(); return; }
            bg(() -> api(a).findDevices(t), (List<EmuReady.Device> l, IOException e) -> {
                if (my != gen[0]) return;   // an older search, answered after a newer one
                shown.clear();
                draw[0].run();
                if (e != null) { Ui.add(found, Ui.status(a, why("devices.get", e), R.color.bn_danger), 4); return; }
                if (l.isEmpty()) { Ui.add(found, Ui.small(a, Tx.s(R.string.community_no_phone)), 4); return; }
                shown.addAll(l);
                draw[0].run();
            });
        };
        Runnable later = search::run;
        q.addTextChangedListener(new android.text.TextWatcher() {
            @Override public void beforeTextChanged(CharSequence s, int st, int c, int af) {}
            @Override public void onTextChanged(CharSequence s, int st, int b, int c) {}
            @Override public void afterTextChanged(android.text.Editable s) { UI.removeCallbacks(later); UI.postDelayed(later, 400); }
        });
        q.setOnEditorActionListener((v, act, ev) -> { UI.removeCallbacks(later); search.run(); return true; });
        d.setOnShowListener(x -> d.getButton(AlertDialog.BUTTON_POSITIVE).setOnClickListener(v -> {
            List<EmuReady.Device> pick = new ArrayList<>(chosen);
            v.setEnabled(false);
            bg(() -> filled(api(a), pick), (List<EmuReady.Device> l, IOException e) -> {
                v.setEnabled(true);
                if (e != null) { found.removeAllViews(); Ui.add(found, Ui.status(a, why("devices.chip", e), R.color.bn_danger), 4); return; }
                myDevices(a, l);
                d.dismiss();
                done.with(l);
            });
        }));
        d.setOnDismissListener(x -> UI.removeCallbacks(later));
        draw[0].run();
        d.show();
        search.run();
    }

    // ---- Sharing the player's setup ----

    static void share(MainActivity a, Game g, Runnable again) {
        if (!auth(a).signedIn()) { signIn(a, () -> { again.run(); share(a, g, again); }); return; }
        if (myDevices(a).isEmpty()) { pickDevices(a, l -> { if (!l.isEmpty()) share(a, g, again); }); return; }
        EmuReady api = api(a);
        LinearLayout box = new LinearLayout(a);
        box.setOrientation(LinearLayout.VERTICAL);
        Ui.add(box, busy(a), 8);
        AlertDialog d = Ui.sheet(a, Tx.s(R.string.community_share_title, g.name), box).setNegativeButton(Tx.s(R.string.common_cancel), null).create();
        d.show();
        String titleId = g.titleId;
        bg(() -> {
            if (entry == null) entry = api.entry();
            if (entry == null) throw new EmuReady.Plain(Tx.s(R.string.community_no_entry));
            if (siteGame(a, titleId) == null) {
                if (systems == null) systems = api.systems();
                EmuReady.GameRef m = match(api.findGames(systems, g.name), titleId, g.name);
                if (m == null) throw new EmuReady.Plain(Tx.s(R.string.community_share_needs_game));
                siteGame(a, titleId, m);
            }
            return new Object[] {api.scales(), api.fields(entry.id)};
        }, (Object[] v, IOException e) -> {
            box.removeAllViews();
            if (e != null) { Ui.add(box, Ui.status(a, why("share.form", e), R.color.bn_danger), 4); return; }
            @SuppressWarnings("unchecked") List<EmuReady.Scale> scales = (List<EmuReady.Scale>) v[0];
            @SuppressWarnings("unchecked") List<EmuReady.FieldDef> defs = (List<EmuReady.FieldDef>) v[1];
            shareForm(a, d, box, g, scales, defs, again);
        });
    }

    private static void shareForm(MainActivity a, AlertDialog d, LinearLayout box, Game g, List<EmuReady.Scale> scales, List<EmuReady.FieldDef> defs, Runnable again) {
        List<EmuReady.Device> devs = myDevices(a);
        EmuReady.Device[] dev = {devs.get(0)};
        Community.Snapshot s = snapshot(a, g);
        if (devs.size() == 1) Ui.add(box, Ui.body(a, Tx.s(R.string.community_your_phone, label(dev[0]))), 4);
        else {
            Ui.add(box, Ui.section(a, Tx.s(R.string.community_share_device)), 4);
            RadioGroup dg = Ui.add(box, new RadioGroup(a), 4);
            for (EmuReady.Device dv : devs) {
                RadioButton rb = new RadioButton(a);
                rb.setId(View.generateViewId());
                rb.setText(label(dv));
                rb.setOnCheckedChangeListener((b, on) -> { if (on) dev[0] = dv; });
                dg.addView(rb);
                if (dv == dev[0]) rb.setChecked(true);
            }
        }
        Ui.add(box, Ui.small(a, Tx.s(R.string.community_shared_with_it, s.driver.label(), BuildConfig.VERSION_NAME, s.settings.size())), 4);
        Ui.add(box, Ui.small(a, Tx.s(R.string.community_not_shared)), 2);

        Ui.add(box, Ui.section(a, Tx.s(R.string.community_rating)), 12);
        RadioGroup rg = Ui.add(box, new RadioGroup(a), 4);
        for (EmuReady.Scale sc : scales) {
            RadioButton rb = new RadioButton(a);
            rb.setId(View.generateViewId());
            rb.setTag(sc);
            rb.setText(sc.description == null ? sc.label : sc.label + " — " + sc.description);
            rg.addView(rb);
        }
        EditText fps = Ui.add(box, field(a, Tx.s(R.string.community_avg_fps), InputType.TYPE_CLASS_NUMBER | InputType.TYPE_NUMBER_FLAG_DECIMAL), 10);
        EditText ver = Ui.add(box, field(a, Tx.s(R.string.community_game_version), InputType.TYPE_CLASS_TEXT), 6);
        TextView verLine = Ui.add(box, Ui.small(a, ""), 6);
        verLine.setVisibility(View.GONE);
        // The game's own display version (its control data, as the game page shows it, for the edition that plays): taken as is; typed only when the game has none.
        // GameMeta.load can call back twice (the kept details, then the ones read now): each sets the same field
        GameMeta.load(a, g, m -> {
            if (m.version == null || m.version.trim().isEmpty() || !d.isShowing()) return;
            ver.setText(m.version.trim());
            ver.setVisibility(View.GONE);
            verLine.setText(Tx.s(R.string.community_game_version_from, m.version.trim()));
            verLine.setVisibility(View.VISIBLE);
        });
        EditText notes = Ui.add(box, field(a, Tx.s(R.string.community_notes), InputType.TYPE_CLASS_TEXT | InputType.TYPE_TEXT_FLAG_MULTI_LINE | InputType.TYPE_TEXT_FLAG_CAP_SENTENCES), 6);
        notes.setMinLines(3);
        TextView msg = Ui.add(box, Ui.status(a, "", R.color.bn_danger), 6);
        msg.setVisibility(View.GONE);
        Ui.add(box, Ui.small(a, Tx.s(R.string.community_review_note)), 6);
        Button send = Ui.add(box, Ui.button(a, Tx.s(R.string.community_send), Ui.Kind.PRIMARY, null), 12, Ui.wrap());
        send.setOnClickListener(v -> {
            RadioButton picked = rg.getCheckedRadioButtonId() == -1 ? null : rg.findViewById(rg.getCheckedRadioButtonId());
            if (picked == null) { show(msg, Tx.s(R.string.community_pick_rating)); return; }
            EmuReady.Scale sc = (EmuReady.Scale) picked.getTag();
            Map<String, String> extra = new LinkedHashMap<>();
            String f = fps.getText().toString().trim(), gv = ver.getText().toString().trim();
            if (!f.isEmpty()) { extra.put("average_fps", f); extra.put("avg_fps", f); }
            if (!gv.isEmpty()) extra.put("game_version", gv);
            boolean[] held = {false};
            List<Map<String, Object>> fields = Community.fieldValues(defs, s, extra, held);
            String n = notes.getText().toString();
            String text = held[0] ? n.trim() : Community.notesWith(n, s);
            String[] sg = siteGame(a, g.titleId);
            if (sg == null || entry == null) { show(msg, Tx.s(R.string.community_share_needs_game)); return; }
            send.setEnabled(false);
            msg.setVisibility(View.GONE);
            String gameId = sg[0], entryId = entry.id;
            bg(() -> api(a).create(gameId, dev[0].id, entryId, sc.id, text.isEmpty() ? null : text, fields), (String id, IOException e) -> {
                send.setEnabled(true);
                if (e != null) {
                    if (e instanceof EmuReady.ApiException && ((EmuReady.ApiException) e).signedOut()) auth(a).forget();
                    show(msg, why("listings.create", e));
                    return;
                }
                d.dismiss();
                Toast.makeText(a, Tx.s(R.string.community_sent), Toast.LENGTH_LONG).show();
                again.run();
            });
        });
    }

    /** For the tests' source checks: the hosts this page may talk to */
    static Set<String> hosts() { return Collections.unmodifiableSet(HOSTS); }
}
