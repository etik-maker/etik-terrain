package nc.etik.terrain;

import java.io.IOException;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;

import okhttp3.Interceptor;
import okhttp3.MediaType;
import okhttp3.Protocol;
import okhttp3.Request;
import okhttp3.Response;
import okhttp3.ResponseBody;

/**
 * Fonds « calculés » par l'appli (Te Fenua rééchantillonné, Google avec jeton de session).
 * La carte les demande à une adresse fictive https://tuiles.etik.invalid/<fond>/z/x/y,
 * interceptée ici avant tout accès réseau.
 */
final class VirtualTiles implements Interceptor {

    static final String HOST = "tuiles.etik.invalid";

    static String url(String fondId) {
        return "https://" + HOST + "/" + fondId + "/{z}/{x}/{y}";
    }

    static boolean isVirtual(String url) {
        return url != null && url.startsWith("https://" + HOST + "/");
    }

    private final Map<String, Basemaps.Fond> fonds = new ConcurrentHashMap<>();
    private final TeFenua tefenua;
    private final GoogleTiles google;
    private final android.content.SharedPreferences prefs;

    VirtualTiles(TeFenua t, GoogleTiles g, android.content.SharedPreferences prefs) {
        tefenua = t;
        google = g;
        this.prefs = prefs;
    }

    void register(Basemaps.Fond f) {
        fonds.put(f.id, f);
    }

    /** Couche Te Fenua retenue pour ce fond (choix enregistré, identifiant, puis mots-clés). */
    TeFenua.Layer tefenuaLayer(Basemaps.Fond f) {
        String chosen = prefs.getString("tefenua_couche_" + f.id, "");
        TeFenua.Layer l = tefenua.find(chosen.isEmpty() ? f.couche : chosen, f.motsCles);
        if (l == null && !chosen.isEmpty()) l = tefenua.find(f.couche, f.motsCles);
        return l;
    }

    /** Tuile z/x/y du fond, ou null. Appelé hors du fil principal. */
    byte[] tile(String fondId, int z, int x, int y) {
        Basemaps.Fond f = fonds.get(fondId);
        if (f == null) return null;
        if ("tefenua".equals(f.source)) return tefenua.tile(tefenuaLayer(f), z, x, y);
        if ("google".equals(f.source)) return google.tile(f.mapType, z, x, y);
        return null;
    }

    @Override
    public Response intercept(Chain chain) throws IOException {
        Request rq = chain.request();
        if (!HOST.equals(rq.url().host())) return chain.proceed(rq);
        byte[] data = null;
        try {
            java.util.List<String> seg = rq.url().pathSegments();
            if (seg.size() >= 4)
                data = tile(seg.get(0), Integer.parseInt(seg.get(1)), Integer.parseInt(seg.get(2)), Integer.parseInt(seg.get(3)));
        } catch (Exception ignored) {
        }
        Response.Builder b = new Response.Builder().request(rq).protocol(Protocol.HTTP_1_1);
        if (data == null)
            return b.code(404).message("absent").header("Cache-Control", "no-store").body(ResponseBody.create(new byte[0], MediaType.get("text/plain"))).build();
        String type = data.length > 3 && (data[0] & 0xFF) == 0x89 && data[1] == 'P' ? "image/png" : "image/jpeg";
        return b.code(200).message("OK").header("Cache-Control", "max-age=86400")
                .body(ResponseBody.create(data, MediaType.get(type))).build();
    }
}
