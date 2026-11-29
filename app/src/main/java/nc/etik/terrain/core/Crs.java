package nc.etik.terrain.core;

/**
 * Système de coordonnées projeté d'un plan : Lambert NC (EPSG:3163) ou
 * RGPF / UTM zones 5S à 8S (EPSG:3296 à 3299). Les longitudes/latitudes
 * échangées avec la carte et le GPS sont en WGS 84 : RGNC91-93 lui est
 * identique (transformation nulle), RGPF en diffère d'environ 0,6 m
 * (transformation EPSG à 7 paramètres appliquée).
 */
public abstract class Crs {
    public final int epsg;
    public final String nom;      // ex. « RGPF / UTM 6S »
    public final String court;    // ex. « UTM 6S »

    protected Crs(int epsg, String nom, String court) {
        this.epsg = epsg;
        this.nom = nom;
        this.court = court;
    }

    /** (x, y) en mètres vers {lon, lat} en degrés. */
    public abstract void toLonLat(double x, double y, double[] out);

    /** {lon, lat} en degrés vers (x, y) en mètres. */
    public abstract void fromLonLat(double lon, double lat, double[] out);

    public void toMercator(double x, double y, double[] out) {
        toLonLat(x, y, out);
        double lon = out[0], lat = out[1];
        out[0] = LambertNC.lonToMercX(lon);
        out[1] = LambertNC.latToMercY(lat);
    }

    public static final Crs LAMBERT_NC = new Crs(3163, "RGNC91-93 / Lambert Nouvelle-Calédonie", "Lambert NC") {
        @Override
        public void toLonLat(double x, double y, double[] out) {
            LambertNC.toLonLat(x, y, out);
        }

        @Override
        public void fromLonLat(double lon, double lat, double[] out) {
            LambertNC.fromLonLat(lon, lat, out);
        }
    };

    public static final Crs UTM5S = new Utm(5, 3296);
    public static final Crs UTM6S = new Utm(6, 3297);
    public static final Crs UTM7S = new Utm(7, 3298);
    public static final Crs UTM8S = new Utm(8, 3299);

    public static final Crs[] POLYNESIE = {UTM5S, UTM6S, UTM7S, UTM8S};

    public static Crs byEpsg(int epsg) {
        switch (epsg) {
            case 3296: return UTM5S;
            case 3297: return UTM6S;
            case 3298: return UTM7S;
            case 3299: return UTM8S;
            default: return LAMBERT_NC;
        }
    }

    /** Zone UTM RGPF correspondant à une longitude (Polynésie). */
    public static Crs utmForLon(double lon) {
        int z = (int) Math.floor((lon + 180) / 6) + 1;
        if (z <= 5) return UTM5S;
        if (z == 6) return UTM6S;
        if (z == 7) return UTM7S;
        return UTM8S;
    }

    /**
     * Mercator transverse universel, hémisphère sud, ellipsoïde GRS80.
     * Séries de Krüger à l'ordre 6 (précision sub-millimétrique dans la zone).
     */
    static final class Utm extends Crs {
        private static final double A = 6378137.0, F = 1 / 298.257222101, K0 = 0.9996;
        private static final double N = F / (2 - F);
        private static final double AA = A / (1 + N) * (1 + N * N / 4 + N * N * N * N / 64);
        private static final double[] ALPHA, BETA;
        private static final double E = Math.sqrt(F * (2 - F));

        static {
            double n = N, n2 = n * n, n3 = n2 * n, n4 = n3 * n, n5 = n4 * n, n6 = n5 * n;
            ALPHA = new double[]{0,
                    n / 2 - 2 * n2 / 3 + 5 * n3 / 16 + 41 * n4 / 180 - 127 * n5 / 288 + 7891 * n6 / 37800,
                    13 * n2 / 48 - 3 * n3 / 5 + 557 * n4 / 1440 + 281 * n5 / 630 - 1983433 * n6 / 1935360,
                    61 * n3 / 240 - 103 * n4 / 140 + 15061 * n5 / 26880 + 167603 * n6 / 181440,
                    49561 * n4 / 161280 - 179 * n5 / 168 + 6601661 * n6 / 7257600,
                    34729 * n5 / 80640 - 3418889 * n6 / 1995840,
                    212378941 * n6 / 319334400};
            BETA = new double[]{0,
                    n / 2 - 2 * n2 / 3 + 37 * n3 / 96 - n4 / 360 - 81 * n5 / 512 + 96199 * n6 / 604800,
                    n2 / 48 + n3 / 15 - 437 * n4 / 1440 + 46 * n5 / 105 - 1118711 * n6 / 3870720,
                    17 * n3 / 480 - 37 * n4 / 840 - 209 * n5 / 4480 + 5569 * n6 / 90720,
                    4397 * n4 / 161280 - 11 * n5 / 504 - 830251 * n6 / 7257600,
                    4583 * n5 / 161280 - 108847 * n6 / 3991680,
                    20648693 * n6 / 638668800};
        }

        private final double lon0;
        private static final double FE = 500000, FN = 10000000;

        Utm(int zone, int epsg) {
            super(epsg, "RGPF / UTM zone " + zone + "S", "UTM " + zone + "S");
            lon0 = Math.toRadians(-183 + 6 * zone);
        }

        // RGPF -> WGS 84 (EPSG « RGPF to WGS 84 (1) », 7 paramètres, convention vecteur position)
        private static final double TX = 0.072, TY = -0.507, TZ = -0.245;
        private static final double RX = Math.toRadians(0.0183 / 3600), RY = Math.toRadians(-0.0003 / 3600), RZ = Math.toRadians(0.007 / 3600);
        private static final double S = -0.0093e-6;

        /** Transformation de Helmert entre RGPF et WGS 84 (sens = +1 : RGPF vers WGS 84). */
        static void helmert(double[] lonlat, int sens) {
            double lon = Math.toRadians(lonlat[0]), lat = Math.toRadians(lonlat[1]);
            double e2 = F * (2 - F);
            double nu = A / Math.sqrt(1 - e2 * Math.sin(lat) * Math.sin(lat));
            double x = nu * Math.cos(lat) * Math.cos(lon), y = nu * Math.cos(lat) * Math.sin(lon), z = nu * (1 - e2) * Math.sin(lat);
            double k = 1 + sens * S, rx = sens * RX, ry = sens * RY, rz = sens * RZ;
            double x2 = sens * TX + k * (x - rz * y + ry * z);
            double y2 = sens * TY + k * (rz * x + y - rx * z);
            double z2 = sens * TZ + k * (-ry * x + rx * y + z);
            double p = Math.hypot(x2, y2), la = Math.atan2(z2, p * (1 - e2));
            for (int i = 0; i < 5; i++) {
                double n2 = A / Math.sqrt(1 - e2 * Math.sin(la) * Math.sin(la));
                double h = p / Math.cos(la) - n2;
                la = Math.atan2(z2, p * (1 - e2 * n2 / (n2 + h)));
            }
            lonlat[0] = Math.toDegrees(Math.atan2(y2, x2));
            lonlat[1] = Math.toDegrees(la);
        }

        @Override
        public void fromLonLat(double lonDeg, double latDeg, double[] out) {
            double[] ll = {lonDeg, latDeg};
            helmert(ll, -1); // WGS 84 (GPS, carte) -> RGPF
            lonDeg = ll[0];
            latDeg = ll[1];
            double phi = Math.toRadians(latDeg), lam = Math.toRadians(lonDeg) - lon0;
            double t = Math.sinh(atanh(Math.sin(phi)) - E * atanh(E * Math.sin(phi)));
            double xi = Math.atan2(t, Math.cos(lam));
            double eta = atanh(Math.sin(lam) / Math.sqrt(1 + t * t));
            double x = eta, y = xi;
            for (int j = 1; j <= 6; j++) {
                x += ALPHA[j] * Math.cos(2 * j * xi) * Math.sinh(2 * j * eta);
                y += ALPHA[j] * Math.sin(2 * j * xi) * Math.cosh(2 * j * eta);
            }
            out[0] = FE + K0 * AA * x;
            out[1] = FN + K0 * AA * y;
        }

        @Override
        public void toLonLat(double x, double y, double[] out) {
            double xi = (y - FN) / (K0 * AA), eta = (x - FE) / (K0 * AA);
            double xp = xi, ep = eta;
            for (int j = 1; j <= 6; j++) {
                xp -= BETA[j] * Math.sin(2 * j * xi) * Math.cosh(2 * j * eta);
                ep -= BETA[j] * Math.cos(2 * j * xi) * Math.sinh(2 * j * eta);
            }
            double tp = Math.sin(xp) / Math.sqrt(Math.sinh(ep) * Math.sinh(ep) + Math.cos(xp) * Math.cos(xp));
            double lam = Math.atan2(Math.sinh(ep), Math.cos(xp));
            // latitude conforme -> géodésique (itération de Newton)
            double e2 = E * E, t = tp;
            for (int i = 0; i < 8; i++) {
                double sg = Math.sinh(E * atanh(E * t / Math.sqrt(1 + t * t)));
                double ti = t * Math.sqrt(1 + sg * sg) - sg * Math.sqrt(1 + t * t);
                double dt = (tp - ti) / Math.sqrt(1 + ti * ti) * (1 + (1 - e2) * t * t) / ((1 - e2) * Math.sqrt(1 + t * t));
                t += dt;
                if (Math.abs(dt) < 1e-15) break;
            }
            out[0] = Math.toDegrees(lam + lon0);
            out[1] = Math.toDegrees(Math.atan(t));
            helmert(out, +1); // RGPF -> WGS 84
        }

        private static double atanh(double v) {
            return 0.5 * Math.log((1 + v) / (1 - v));
        }
    }
}
