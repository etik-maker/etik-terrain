package nc.etik.terrain;

import android.graphics.Bitmap;
import android.graphics.BitmapFactory;
import android.graphics.Canvas;
import android.graphics.Color;
import android.graphics.Paint;
import android.graphics.Rect;

import org.xmlpull.v1.XmlPullParser;
import org.xmlpull.v1.XmlPullParserFactory;

import java.io.ByteArrayInputStream;
import java.io.ByteArrayOutputStream;
import java.io.File;
import java.io.FileInputStream;
import java.io.FileOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.net.HttpURLConnection;
import java.net.URL;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;

/**
 * Service WMTS de Te Fenua (DSI de la Polynésie française).
 * Les couches et leurs pyramides sont lues dans le GetCapabilities (gardé 7 jours
 * sur le téléphone). Les tuiles sont rendues en Web Mercator 256 px pour la carte :
 * directement si la couche existe en EPSG:3857, sinon par rééchantillonnage
 * des tuiles en géographique WGS84 (EPSG:4326).
 */
final class TeFenua {

    static final String SERVICE = "https://www.tefenua.gov.pf/api/wmts";
    private static final double MERC_MAX = 20037508.342789244;
    private static final double DEG_M = 2 * Math.PI * 6378137 / 360; // mètres par degré (WMTS)

    static final class Matrix {
        String id;
        double scale, left, top;
        int tw = 256, th = 256, mw, mh;
    }

    static final class MatrixSet {
        String id, crs;
        boolean geographic;
        final List<Matrix> matrices = new ArrayList<>();
    }

    static final class Layer {
        String id, title, style = "", format = "image/jpeg";
        final List<String> sets = new ArrayList<>();
        final List<String> formats = new ArrayList<>();
    }

    private final File cacheFile;
    private final Map<String, Layer> layers = new HashMap<>();
    private final List<Layer> layerList = new ArrayList<>();
    private final Map<String, MatrixSet> sets = new HashMap<>();
    private final String getTileUrl = SERVICE;
    private volatile boolean loaded;
    private long lastAttempt;

    TeFenua(File dir) {
        cacheFile = new File(dir, "tefenua_capabilities.xml");
        // Pyramide géographique standard de GeoWebCache (secours si le GetCapabilities est indisponible)
        MatrixSet g = new MatrixSet();
        g.id = "EPSG:4326";
        g.crs = "EPSG:4326";
        g.geographic = true;
        for (int z = 0; z <= 21; z++) {
            Matrix m = new Matrix();
            m.id = "EPSG:4326:" + z;
            m.scale = 279541132.0143589 / (1 << z);
            m.left = -180;
            m.top = 90;
            m.mw = 2 << z;
            m.mh = 1 << z;
            g.matrices.add(m);
        }
        sets.put(g.id, g);
        Layer fond = new Layer();
        fond.id = "TEFENUA:FOND";
        fond.title = "Fond Te Fenua";
        fond.sets.add("EPSG:4326");
        layers.put(fond.id, fond);
    }

    /** Charge le GetCapabilities (fichier local de moins de 7 jours, sinon réseau). */
    synchronized void ensureLoaded() {
        if (loaded) return;
        long now = System.currentTimeMillis();
        byte[] xml = null;
        if (cacheFile.exists() && now - cacheFile.lastModified() < 7L * 86400000) xml = read(cacheFile);
        if (xml == null && now - lastAttempt > 60000) {
            lastAttempt = now;
            xml = http(SERVICE + "?SERVICE=WMTS&REQUEST=GetCapabilities&VERSION=1.0.0");
            if (xml != null && xml.length > 500) {
                try (FileOutputStream o = new FileOutputStream(cacheFile)) {
                    o.write(xml);
                } catch (IOException ignored) {
                }
            } else xml = null;
        }
        if (xml == null && cacheFile.exists()) xml = read(cacheFile); // ancien fichier, faute de mieux
        if (xml == null) return;
        try {
            parse(xml);
            loaded = true;
        } catch (Exception ignored) {
        }
    }

    boolean isLoaded() {
        return loaded;
    }

    List<Layer> layers() {
        ensureLoaded();
        return new ArrayList<>(layerList);
    }

    /**
     * Choisit la couche : identifiant exact s'il existe, sinon la première dont
     * l'identifiant ou le titre contient un des mots-clés (séparés par des virgules).
     */
    Layer find(String id, String keywords) {
        ensureLoaded();
        if (id != null && !id.isEmpty() && layers.containsKey(id)) return layers.get(id);
        if (keywords != null && !keywords.isEmpty()) {
            String[] kw = keywords.toLowerCase(Locale.ROOT).split(",");
            for (String k : kw) {
                k = k.trim();
                if (k.isEmpty()) continue;
                for (Layer l : layerList) {
                    String t = (l.id + " " + l.title).toLowerCase(Locale.ROOT);
                    if (t.contains(k)) return l;
                }
            }
        }
        return null;
    }

    // ------------------------------------------------------------------ Tuiles

    /** Tuile Web Mercator z/x/y (256 px) de la couche, ou null. */
    byte[] tile(Layer layer, int z, int x, int y) {
        if (layer == null) return null;
        MatrixSet merc = null, geo = null;
        for (String s : layer.sets) {
            MatrixSet ms = sets.get(s);
            if (ms == null) continue;
            if (ms.geographic) { if (geo == null) geo = ms; }
            else if (ms.crs.contains("3857") || ms.crs.contains("900913") || ms.crs.contains("102100")) { if (merc == null) merc = ms; }
        }
        double res = 2 * MERC_MAX / 256 / (1 << z); // m/pixel de la tuile demandée
        if (merc != null) {
            Matrix m = closest(merc, res, 1);
            if (m != null && m.tw == 256 && Math.abs(m.left + MERC_MAX) < 1 && Math.abs(m.top - MERC_MAX) < 1
                    && Math.abs(m.scale * 0.00028 / res - 1) < 0.01) {
                return http(tileUrl(layer, merc, m, x, y));
            }
        }
        if (geo == null) return null;
        // emprise de la tuile Web Mercator en degrés
        double x0 = -MERC_MAX + x * 256 * res, x1 = x0 + 256 * res;
        double y1 = MERC_MAX - y * 256 * res, y0 = y1 - 256 * res;
        double lon0 = mercToLon(x0), lon1 = mercToLon(x1), lat0 = mercToLat(y0), lat1 = mercToLat(y1);
        // résolution source au moins aussi fine que la largeur d'un pixel en longitude
        Matrix m = closest(geo, (lon1 - lon0) / 256 * DEG_M, DEG_M);
        if (m == null) return null;
        double r = m.scale * 0.00028 / DEG_M; // degrés par pixel
        int c0 = (int) Math.floor((lon0 - m.left) / (r * m.tw)), c1 = (int) Math.floor((lon1 - m.left - 1e-12) / (r * m.tw));
        int r0 = (int) Math.floor((m.top - lat1) / (r * m.th)), r1 = (int) Math.floor((m.top - lat0 - 1e-12) / (r * m.th));
        c0 = Math.max(0, c0);
        r0 = Math.max(0, r0);
        if (m.mw > 0) c1 = Math.min(m.mw - 1, c1);
        if (m.mh > 0) r1 = Math.min(m.mh - 1, r1);
        if (c1 < c0 || r1 < r0 || (c1 - c0 + 1) * (r1 - r0 + 1) > 16) return null;
        int nw = (c1 - c0 + 1) * m.tw, nh = (r1 - r0 + 1) * m.th;
        Bitmap mosaic = Bitmap.createBitmap(nw, nh, Bitmap.Config.ARGB_8888);
        Canvas mc = new Canvas(mosaic);
        boolean any = false;
        for (int rr = r0; rr <= r1; rr++)
            for (int cc = c0; cc <= c1; cc++) {
                byte[] d = http(tileUrl(layer, geo, m, cc, rr));
                if (d == null) continue;
                Bitmap b = BitmapFactory.decodeByteArray(d, 0, d.length);
                if (b == null) continue;
                mc.drawBitmap(b, (cc - c0) * m.tw, (rr - r0) * m.th, null);
                b.recycle();
                any = true;
            }
        if (!any) {
            mosaic.recycle();
            return null;
        }
        double mLon = m.left + c0 * m.tw * r, mLat = m.top - r0 * m.th * r; // coin haut-gauche de la mosaïque
        Bitmap out = Bitmap.createBitmap(256, 256, Bitmap.Config.ARGB_8888);
        Canvas oc = new Canvas(out);
        oc.drawColor(Color.WHITE);
        Paint p = new Paint(Paint.FILTER_BITMAP_FLAG);
        int sx0 = (int) Math.round((lon0 - mLon) / r), sx1 = (int) Math.round((lon1 - mLon) / r);
        Rect src = new Rect(), dst = new Rect();
        for (int py = 0; py < 256; py++) {
            double latTop = mercToLat(y1 - py * res), latBot = mercToLat(y1 - (py + 1) * res);
            int sy0 = (int) Math.floor((mLat - latTop) / r), sy1 = (int) Math.ceil((mLat - latBot) / r);
            if (sy1 <= sy0) sy1 = sy0 + 1;
            src.set(sx0, sy0, sx1, sy1);
            dst.set(0, py, 256, py + 1);
            oc.drawBitmap(mosaic, src, dst, p);
        }
        mosaic.recycle();
        ByteArrayOutputStream bo = new ByteArrayOutputStream(40000);
        out.compress(Bitmap.CompressFormat.JPEG, 88, bo);
        out.recycle();
        return bo.toByteArray();
    }

    /** Niveau de la pyramide dont la résolution est la plus proche (en restant au moins aussi fin, à 30 % près). */
    private static Matrix closest(MatrixSet ms, double resMetres, double unitM) {
        Matrix best = null;
        for (Matrix m : ms.matrices) {
            double r = m.scale * 0.00028; // mètres par pixel
            if (r <= resMetres * 1.3 && (best == null || r > best.scale * 0.00028)) best = m;
        }
        if (best == null) // plus fin que la pyramide : niveau le plus détaillé
            for (Matrix m : ms.matrices) if (best == null || m.scale < best.scale) best = m;
        return best;
    }

    private String tileUrl(Layer l, MatrixSet ms, Matrix m, int col, int row) {
        String base = getTileUrl;
        String sep = base.contains("?") ? (base.endsWith("?") || base.endsWith("&") ? "" : "&") : "?";
        return base + sep + "SERVICE=WMTS&REQUEST=GetTile&VERSION=1.0.0&LAYER=" + enc(l.id) + "&STYLE=" + enc(l.style)
                + "&TILEMATRIXSET=" + enc(ms.id) + "&TILEMATRIX=" + enc(m.id) + "&TILEROW=" + row + "&TILECOL=" + col
                + "&FORMAT=" + enc(l.format);
    }

    private static String enc(String s) {
        try {
            return java.net.URLEncoder.encode(s, "UTF-8");
        } catch (Exception e) {
            return s;
        }
    }

    static double mercToLon(double x) {
        return x / MERC_MAX * 180;
    }

    static double mercToLat(double y) {
        return Math.toDegrees(2 * Math.atan(Math.exp(y / 6378137)) - Math.PI / 2);
    }

    // ------------------------------------------------------------------ GetCapabilities

    void parse(byte[] xml) throws Exception {
        XmlPullParserFactory f = XmlPullParserFactory.newInstance();
        f.setNamespaceAware(true);
        XmlPullParser p = f.newPullParser();
        p.setInput(new ByteArrayInputStream(xml), "UTF-8");
        List<String> path = new ArrayList<>();
        Layer layer = null;
        MatrixSet set = null;
        Matrix mat = null;
        boolean inStyle = false, styleDefault = false;
        Map<String, Layer> nl = new HashMap<>();
        List<Layer> nlist = new ArrayList<>();
        Map<String, MatrixSet> ns = new HashMap<>();
        StringBuilder text = new StringBuilder();
        for (int ev = p.getEventType(); ev != XmlPullParser.END_DOCUMENT; ev = p.next()) {
            if (ev == XmlPullParser.START_TAG) {
                String n = p.getName();
                path.add(n);
                text.setLength(0);
                String parent = path.size() >= 2 ? path.get(path.size() - 2) : "";
                if (n.equals("Layer") && parent.equals("Contents")) layer = new Layer();
                else if (n.equals("TileMatrixSet") && parent.equals("Contents")) set = new MatrixSet();
                else if (n.equals("TileMatrix") && set != null && parent.equals("TileMatrixSet")) mat = new Matrix();
                else if (n.equals("Style") && layer != null) {
                    inStyle = true;
                    styleDefault = "true".equals(p.getAttributeValue(null, "isDefault"));
                }

            } else if (ev == XmlPullParser.TEXT) {
                text.append(p.getText());
            } else if (ev == XmlPullParser.END_TAG) {
                String n = p.getName();
                String t = text.toString().trim();
                String parent = path.size() >= 2 ? path.get(path.size() - 2) : "";
                if (layer != null) {
                    if (n.equals("Identifier") && inStyle) { if (styleDefault || layer.style.isEmpty()) layer.style = t; }
                    else if (n.equals("Identifier") && parent.equals("Layer")) layer.id = t;
                    else if (n.equals("Title") && parent.equals("Layer")) layer.title = t;
                    else if (n.equals("Format") && parent.equals("Layer")) layer.formats.add(t);
                    else if (n.equals("TileMatrixSet") && parent.equals("TileMatrixSetLink")) layer.sets.add(t);
                    else if (n.equals("Style")) inStyle = false;
                    else if (n.equals("Layer") && parent.equals("Contents")) {
                        if (layer.id != null) {
                            if (layer.title == null) layer.title = layer.id;
                            if (!layer.formats.isEmpty()) {
                                layer.format = layer.formats.get(0);
                                for (String fm : layer.formats) if (fm.contains("jpeg")) { layer.format = fm; break; }
                                if (!layer.format.contains("jpeg")) for (String fm : layer.formats) if (fm.contains("png")) { layer.format = fm; break; }
                            }
                            nl.put(layer.id, layer);
                            nlist.add(layer);
                        }
                        layer = null;
                    }
                } else if (set != null) {
                    if (mat != null) {
                        switch (n) {
                            case "Identifier": mat.id = t; break;
                            case "ScaleDenominator": mat.scale = Double.parseDouble(t); break;
                            case "TopLeftCorner":
                                String[] v = t.split("\\s+");
                                mat.left = Double.parseDouble(v[0]);
                                mat.top = Double.parseDouble(v[1]);
                                break;
                            case "TileWidth": mat.tw = Integer.parseInt(t); break;
                            case "TileHeight": mat.th = Integer.parseInt(t); break;
                            case "MatrixWidth": mat.mw = Integer.parseInt(t); break;
                            case "MatrixHeight": mat.mh = Integer.parseInt(t); break;
                            case "TileMatrix":
                                set.matrices.add(mat);
                                mat = null;
                                break;
                            default:
                        }
                    } else if (n.equals("Identifier") && parent.equals("TileMatrixSet")) set.id = t;
                    else if (n.equals("SupportedCRS")) set.crs = t;
                    else if (n.equals("TileMatrixSet") && parent.equals("Contents")) {
                        if (set.id != null) {
                            if (set.crs == null) set.crs = set.id;
                            String c = set.crs.toUpperCase(Locale.ROOT);
                            set.geographic = c.contains("4326") || c.contains("CRS84");
                            // EPSG:4326 au sens strict : TopLeftCorner en « latitude longitude »
                            if (set.geographic && !c.contains("CRS84"))
                                for (Matrix m : set.matrices)
                                    if (Math.abs(m.left) <= 90.0001 && Math.abs(m.top) > 90) { double a = m.left; m.left = m.top; m.top = a; }
                            ns.put(set.id, set);
                        }
                        set = null;
                    }
                }
                path.remove(path.size() - 1);
                text.setLength(0);
            }
        }
        if (nl.isEmpty()) throw new IOException("aucune couche");
        synchronized (this) {
            layers.clear();
            layers.putAll(nl);
            layerList.clear();
            layerList.addAll(nlist);
            sets.putAll(ns);
        }
    }

    // ------------------------------------------------------------------ Réseau

    static byte[] http(String url) {
        HttpURLConnection c = null;
        try {
            c = (HttpURLConnection) new URL(url).openConnection();
            c.setConnectTimeout(8000);
            c.setReadTimeout(20000);
            c.setRequestProperty("User-Agent", "ETIKPF-Terrain/1.0 (Android)");
            if (c.getResponseCode() != 200) return null;
            String type = c.getContentType();
            byte[] d = readAll(c.getInputStream());
            if (type != null && type.contains("xml") && !url.contains("GetCapabilities")) return null; // exception WMTS
            return d.length > 0 ? d : null;
        } catch (IOException e) {
            return null;
        } finally {
            if (c != null) c.disconnect();
        }
    }

    private static byte[] read(File f) {
        try {
            return readAll(new FileInputStream(f));
        } catch (IOException e) {
            return null;
        }
    }

    static byte[] readAll(InputStream in) throws IOException {
        try (InputStream i = in) {
            ByteArrayOutputStream bo = new ByteArrayOutputStream(32768);
            byte[] b = new byte[16384];
            int n;
            while ((n = i.read(b)) > 0) bo.write(b, 0, n);
            return bo.toByteArray();
        }
    }
}
