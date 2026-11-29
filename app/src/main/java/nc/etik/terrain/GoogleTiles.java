package nc.etik.terrain;

import android.content.SharedPreferences;

import org.json.JSONObject;

import java.io.IOException;
import java.io.OutputStream;
import java.net.HttpURLConnection;
import java.net.URL;
import java.nio.charset.StandardCharsets;

/**
 * Fonds Google par l'API officielle « Map Tiles » (Google Maps Platform).
 * Il faut une clé d'API (projet Google Cloud avec l'API Map Tiles activée).
 * Les conditions de Google interdisent l'enregistrement pour un usage hors ligne.
 */
final class GoogleTiles {

    private static final String API = "https://tile.googleapis.com/v1/";
    private final SharedPreferences prefs;
    private volatile String lastError = "";

    GoogleTiles(SharedPreferences prefs) {
        this.prefs = prefs;
    }

    String key() {
        return prefs.getString("google_cle", "").trim();
    }

    void setKey(String k) {
        prefs.edit().putString("google_cle", k.trim()).remove("google_session_roadmap").remove("google_session_satellite").apply();
    }

    String lastError() {
        return lastError;
    }

    /** Jeton de session (valable environ deux semaines, renouvelé un jour avant l'échéance). */
    synchronized String session(String mapType) {
        String k = key();
        if (k.isEmpty()) {
            lastError = "Clé Google non renseignée";
            return null;
        }
        String s = prefs.getString("google_session_" + mapType, "");
        long exp = prefs.getLong("google_expiry_" + mapType, 0);
        if (!s.isEmpty() && exp - System.currentTimeMillis() / 1000 > 86400) return s;
        HttpURLConnection c = null;
        try {
            JSONObject body = new JSONObject().put("mapType", mapType).put("language", "fr-FR").put("region", "PF");
            c = (HttpURLConnection) new URL(API + "createSession?key=" + java.net.URLEncoder.encode(k, "UTF-8")).openConnection();
            c.setRequestMethod("POST");
            c.setDoOutput(true);
            c.setConnectTimeout(8000);
            c.setReadTimeout(15000);
            c.setRequestProperty("Content-Type", "application/json");
            try (OutputStream o = c.getOutputStream()) {
                o.write(body.toString().getBytes(StandardCharsets.UTF_8));
            }
            int code = c.getResponseCode();
            byte[] d = TeFenua.readAll(code == 200 ? c.getInputStream() : c.getErrorStream());
            String txt = new String(d, StandardCharsets.UTF_8);
            if (code != 200) {
                lastError = "Google a refusé la clé (" + code + ") : " + message(txt);
                return null;
            }
            JSONObject r = new JSONObject(txt);
            s = r.getString("session");
            exp = r.optLong("expiry", System.currentTimeMillis() / 1000 + 7 * 86400);
            prefs.edit().putString("google_session_" + mapType, s).putLong("google_expiry_" + mapType, exp).apply();
            lastError = "";
            return s;
        } catch (Exception e) {
            lastError = "Connexion à Google impossible";
            return null;
        } finally {
            if (c != null) c.disconnect();
        }
    }

    private static String message(String json) {
        try {
            return new JSONObject(json).getJSONObject("error").getString("message");
        } catch (Exception e) {
            return json.length() > 200 ? json.substring(0, 200) : json;
        }
    }

    byte[] tile(String mapType, int z, int x, int y) {
        String s = session(mapType);
        if (s == null) return null;
        String url = API + "2dtiles/" + z + "/" + x + "/" + y + "?session=" + s + "&key=" + key();
        HttpURLConnection c = null;
        try {
            c = (HttpURLConnection) new URL(url).openConnection();
            c.setConnectTimeout(8000);
            c.setReadTimeout(15000);
            int code = c.getResponseCode();
            if (code == 401 || code == 403) { // session expirée ou révoquée : on en redemandera une
                prefs.edit().remove("google_session_" + mapType).apply();
                return null;
            }
            if (code != 200) return null;
            return TeFenua.readAll(c.getInputStream());
        } catch (IOException e) {
            return null;
        } finally {
            if (c != null) c.disconnect();
        }
    }
}
