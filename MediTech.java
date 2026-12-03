/*
  MediTech - ONE-FILE Java version (no Maven, no Spring). Server + database + all pages are in this file.

  SETUP (once)
    1. Install JDK 17 or newer and make sure MySQL is running.
    2. Download this jar and put it in the SAME folder as this file:
       https://repo1.maven.org/maven2/com/mysql/mysql-connector-j/8.4.0/mysql-connector-j-8.4.0.jar
    3. Put your MySQL password in DB_PASS below (or set the DB_PASS environment variable).

  RUN (in a terminal, inside that folder)
    java -cp mysql-connector-j-8.4.0.jar MediTech.java
  Then open http://localhost:3000

  Smart features: symptom helper, nearest driver + ETA, voice booking, demand map (/heatmap), hospital suggestion.
  The hospitals and the past bookings added on first run are SAMPLE data for the demo. Replace them with real data.
  First run creates database "meditech_java", the tables, and 100 users + 100 drivers.
  Test logins (password: password123)  users: 9000000001-9000000100   drivers: 8000000001-8000000100
*/
import com.sun.net.httpserver.HttpExchange;
import com.sun.net.httpserver.HttpServer;
import java.io.IOException;
import java.io.OutputStream;
import java.net.InetSocketAddress;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.SecureRandom;
import java.time.ZoneId;
import java.time.ZonedDateTime;
import java.sql.*;
import java.util.*;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.Executors;
import javax.crypto.SecretKeyFactory;
import javax.crypto.spec.PBEKeySpec;

public class MediTech {

    // ======================= SETTINGS =======================
    static final String DB_NAME = "meditech_java";
    static final String DB_USER = env("DB_USER", "root");
    static final String DB_PASS = env("DB_PASS", "12345");
    static final int PORT = 3000;
    static final String URL = "jdbc:mysql://localhost:3306/" + DB_NAME
            + "?createDatabaseIfNotExist=true&useSSL=false&allowPublicKeyRetrieval=true&serverTimezone=UTC";

    static String env(String k, String d) { String v = System.getenv(k); return v == null ? d : v; }

    static final SecureRandom RND = new SecureRandom();
    static final Map<String, Object> OK = Map.of("ok", true);

    static class Err extends RuntimeException {
        final int code;
        Err(int code, String msg) { super(msg); this.code = code; }
    }

    // ======================= DATABASE =======================
    static Connection conn() throws SQLException { return DriverManager.getConnection(URL, DB_USER, DB_PASS); }

    static void bind(PreparedStatement ps, Object[] a) throws SQLException {
        for (int i = 0; i < a.length; i++) ps.setObject(i + 1, a[i]);
    }

    static List<Map<String, Object>> query(String sql, Object... a) {
        try (Connection c = conn(); PreparedStatement ps = c.prepareStatement(sql)) {
            bind(ps, a);
            try (ResultSet rs = ps.executeQuery()) {
                ResultSetMetaData md = rs.getMetaData();
                List<Map<String, Object>> out = new ArrayList<>();
                while (rs.next()) {
                    Map<String, Object> row = new LinkedHashMap<>();
                    for (int i = 1; i <= md.getColumnCount(); i++) {
                        Object v = rs.getObject(i);
                        if (v != null && !(v instanceof Number) && !(v instanceof String) && !(v instanceof Boolean)) v = v.toString();
                        row.put(md.getColumnLabel(i), v);
                    }
                    out.add(row);
                }
                return out;
            }
        } catch (SQLException e) { throw new RuntimeException(e); }
    }

    static int update(String sql, Object... a) {
        try (Connection c = conn(); PreparedStatement ps = c.prepareStatement(sql)) {
            bind(ps, a);
            return ps.executeUpdate();
        } catch (SQLException e) { throw new RuntimeException(e); }
    }

    static long insert(String sql, Object... a) {
        try (Connection c = conn(); PreparedStatement ps = c.prepareStatement(sql, Statement.RETURN_GENERATED_KEYS)) {
            bind(ps, a);
            ps.executeUpdate();
            try (ResultSet rs = ps.getGeneratedKeys()) { rs.next(); return rs.getLong(1); }
        } catch (SQLException e) { throw new RuntimeException(e); }
    }

    static void setup() {
        update("CREATE TABLE IF NOT EXISTS users (id INT AUTO_INCREMENT PRIMARY KEY, name VARCHAR(100) NOT NULL, phone VARCHAR(15) NOT NULL UNIQUE, email VARCHAR(120), password_hash VARCHAR(100) NOT NULL, created_at TIMESTAMP DEFAULT CURRENT_TIMESTAMP)");
        update("CREATE TABLE IF NOT EXISTS drivers (id INT AUTO_INCREMENT PRIMARY KEY, name VARCHAR(100) NOT NULL, phone VARCHAR(15) NOT NULL UNIQUE, email VARCHAR(120), password_hash VARCHAR(100) NOT NULL, vehicle_no VARCHAR(20) NOT NULL, ambulance_type VARCHAR(40) NOT NULL, is_online TINYINT(1) DEFAULT 0, lat DOUBLE NULL, lng DOUBLE NULL, created_at TIMESTAMP DEFAULT CURRENT_TIMESTAMP)");
        update("CREATE TABLE IF NOT EXISTS rides (id INT AUTO_INCREMENT PRIMARY KEY, user_id INT NOT NULL, driver_id INT NULL, pickup_text VARCHAR(255), pickup_lat DOUBLE NOT NULL, pickup_lng DOUBLE NOT NULL, drop_text VARCHAR(255), drop_lat DOUBLE NULL, drop_lng DOUBLE NULL, user_lat DOUBLE NULL, user_lng DOUBLE NULL, nearest_driver_id INT NULL, est_km DOUBLE NULL, est_min INT NULL, ambulance_type VARCHAR(40) NOT NULL, status ENUM('searching','accepted','ongoing','completed','cancelled') DEFAULT 'searching', otp CHAR(4) NOT NULL, created_at TIMESTAMP DEFAULT CURRENT_TIMESTAMP, FOREIGN KEY (user_id) REFERENCES users(id), FOREIGN KEY (driver_id) REFERENCES drivers(id))");
        if (((Number) query("SELECT COUNT(*) AS n FROM users").get(0).get("n")).intValue() == 0) {
            String h = hash("password123");
            String[] types = {"Basic Life Support (BLS)", "Advanced Life Support (ALS)", "ICU Ambulance", "Neonatal Ambulance"};
            for (int i = 1; i <= 100; i++) {
                update("INSERT INTO users (name,phone,email,password_hash) VALUES (?,?,?,?)",
                        "User " + i, String.valueOf(9000000000L + i), "user" + i + "@meditech.com", h);
                update("INSERT INTO drivers (name,phone,email,password_hash,vehicle_no,ambulance_type,is_online,lat,lng) VALUES (?,?,?,?,?,?,1,?,?)",
                        "Driver " + i, String.valueOf(8000000000L + i), "driver" + i + "@meditech.com", h,
                        "MH05AB" + (1000 + i), types[i % 4], 19.18 + RND.nextDouble() * 0.12, 73.08 + RND.nextDouble() * 0.12);
            }
            System.out.println("Seeded 100 users and 100 drivers");
        }
        seedExtras();
    }

    // ======================= PASSWORDS (PBKDF2, built into Java) =======================
    static byte[] pbkdf2(String pw, byte[] salt) {
        try {
            return SecretKeyFactory.getInstance("PBKDF2WithHmacSHA256")
                    .generateSecret(new PBEKeySpec(pw.toCharArray(), salt, 65000, 256)).getEncoded();
        } catch (Exception e) { throw new RuntimeException(e); }
    }

    static String hash(String pw) {
        byte[] salt = new byte[16];
        RND.nextBytes(salt);
        return Base64.getEncoder().encodeToString(salt) + ":" + Base64.getEncoder().encodeToString(pbkdf2(pw, salt));
    }

    static boolean check(String pw, String stored) {
        String[] p = stored.split(":");
        if (p.length != 2) return false;
        return MessageDigest.isEqual(pbkdf2(pw, Base64.getDecoder().decode(p[0])), Base64.getDecoder().decode(p[1]));
    }

    // ======================= LOGIN TOKENS =======================
    record Sess(String role, int id) { }
    static final Map<String, Sess> SESS = new ConcurrentHashMap<>();

    static String token(String role, int id) {
        byte[] b = new byte[24];
        RND.nextBytes(b);
        String t = Base64.getUrlEncoder().withoutPadding().encodeToString(b);
        SESS.put(t, new Sess(role, id));
        return t;
    }

    static Sess auth(HttpExchange ex, String role) {
        String h = ex.getRequestHeaders().getFirst("Authorization");
        Sess s = h == null ? null : SESS.get(h.replace("Bearer ", "").trim());
        if (s == null) throw new Err(401, "Please log in");
        if (role != null && !s.role().equals(role)) throw new Err(403, "Not allowed");
        return s;
    }

    // ======================= JSON (tiny reader + writer) =======================
    static class J {
        final String s; int i = 0;
        J(String s) { this.s = s; }
        static Object parse(String s) { return new J(s).val(); }
        void ws() { while (i < s.length() && Character.isWhitespace(s.charAt(i))) i++; }
        Object val() {
            ws();
            char c = s.charAt(i);
            if (c == '{') {
                i++;
                Map<String, Object> m = new LinkedHashMap<>();
                ws();
                if (s.charAt(i) == '}') { i++; return m; }
                while (true) {
                    ws(); String k = str(); ws(); i++; // skip ':'
                    m.put(k, val()); ws();
                    if (s.charAt(i++) == '}') return m;
                }
            }
            if (c == '[') {
                i++;
                List<Object> l = new ArrayList<>();
                ws();
                if (s.charAt(i) == ']') { i++; return l; }
                while (true) { l.add(val()); ws(); if (s.charAt(i++) == ']') return l; }
            }
            if (c == '"') return str();
            if (s.startsWith("true", i)) { i += 4; return true; }
            if (s.startsWith("false", i)) { i += 5; return false; }
            if (s.startsWith("null", i)) { i += 4; return null; }
            int st = i;
            while (i < s.length() && "+-0123456789.eE".indexOf(s.charAt(i)) >= 0) i++;
            return Double.parseDouble(s.substring(st, i));
        }
        String str() {
            StringBuilder b = new StringBuilder();
            i++;
            while (true) {
                char c = s.charAt(i++);
                if (c == '"') return b.toString();
                if (c == '\\') {
                    char e = s.charAt(i++);
                    switch (e) {
                        case 'n': b.append('\n'); break;
                        case 't': b.append('\t'); break;
                        case 'r': b.append('\r'); break;
                        case 'b': b.append('\b'); break;
                        case 'f': b.append('\f'); break;
                        case 'u': b.append((char) Integer.parseInt(s.substring(i, i + 4), 16)); i += 4; break;
                        default: b.append(e);
                    }
                } else b.append(c);
            }
        }
    }

    static String json(Object o) { StringBuilder b = new StringBuilder(); write(b, o); return b.toString(); }

    static void write(StringBuilder b, Object o) {
        if (o == null) b.append("null");
        else if (o instanceof Number || o instanceof Boolean) b.append(o);
        else if (o instanceof Map<?, ?> m) {
            b.append('{');
            boolean first = true;
            for (Map.Entry<?, ?> e : m.entrySet()) {
                if (!first) b.append(',');
                first = false;
                quote(b, String.valueOf(e.getKey()));
                b.append(':');
                write(b, e.getValue());
            }
            b.append('}');
        } else if (o instanceof List<?> l) {
            b.append('[');
            for (int i = 0; i < l.size(); i++) { if (i > 0) b.append(','); write(b, l.get(i)); }
            b.append(']');
        } else quote(b, o.toString());
    }

    static void quote(StringBuilder b, String s) {
        b.append('"');
        for (char c : s.toCharArray()) {
            switch (c) {
                case '"': b.append("\\\""); break;
                case '\\': b.append("\\\\"); break;
                case '\n': b.append("\\n"); break;
                case '\r': b.append("\\r"); break;
                case '\t': b.append("\\t"); break;
                default: if (c < 0x20) b.append(String.format("\\u%04x", (int) c)); else b.append(c);
            }
        }
        b.append('"');
    }

    static String str(Map<String, Object> m, String k) { Object o = m.get(k); return o == null ? null : o.toString().trim(); }
    static Double num(Map<String, Object> m, String k) { return m.get(k) instanceof Number n ? n.doubleValue() : null; }
    static boolean blank(String s) { return s == null || s.isEmpty(); }
    static String table(String role) { return role.equals("driver") ? "drivers" : "users"; }

    // ======================= API =======================
    static Object register(Map<String, Object> b) {
        String role = str(b, "role"), name = str(b, "name"), phone = str(b, "phone"), pass = str(b, "password");
        if (!("user".equals(role) || "driver".equals(role)) || blank(name) || blank(phone) || pass == null || pass.length() < 6)
            throw new Err(400, "Name, phone and a 6+ character password are required");
        long id;
        try {
            if (role.equals("driver")) {
                String v = str(b, "vehicle_no"), t = str(b, "ambulance_type");
                if (blank(v) || blank(t)) throw new Err(400, "Vehicle number and ambulance type are required");
                id = insert("INSERT INTO drivers (name,phone,email,password_hash,vehicle_no,ambulance_type) VALUES (?,?,?,?,?,?)",
                        name, phone, str(b, "email"), hash(pass), v, t);
            } else {
                id = insert("INSERT INTO users (name,phone,email,password_hash) VALUES (?,?,?,?)",
                        name, phone, str(b, "email"), hash(pass));
            }
        } catch (RuntimeException e) {
            if (e.getCause() instanceof SQLIntegrityConstraintViolationException) throw new Err(409, "Phone already registered");
            throw e;
        }
        return Map.of("token", token(role, (int) id), "role", role, "name", name);
    }

    static Object login(Map<String, Object> b) {
        String role = str(b, "role"), who = str(b, "phone"), pass = str(b, "password");
        if (!("user".equals(role) || "driver".equals(role))) throw new Err(400, "Invalid role");
        if (who == null || pass == null) throw new Err(401, "Wrong phone or password");
        List<Map<String, Object>> rows = query("SELECT * FROM " + table(role) + " WHERE phone=? OR email=?", who, who);
        if (rows.isEmpty() || !check(pass, (String) rows.get(0).get("password_hash"))) throw new Err(401, "Wrong phone or password");
        Map<String, Object> u = rows.get(0);
        return Map.of("token", token(role, ((Number) u.get("id")).intValue()), "role", role, "name", u.get("name"));
    }

    static Object book(HttpExchange ex, Map<String, Object> b) {
        Sess s = auth(ex, "user");
        Double plat = num(b, "pickup_lat"), plng = num(b, "pickup_lng");
        if (plat == null || plng == null) throw new Err(400, "Pickup location is required");
        String type = str(b, "ambulance_type");
        double[] near = blank(type) ? null : nearestDriver(type, plat, plng); // {driverId, km}
        Integer nid = near == null ? null : (int) near[0];
        Double nkm = near == null ? null : near[1];
        Integer nmin = near == null ? null : etaMin(near[1]);
        long id = insert("INSERT INTO rides (user_id,pickup_text,pickup_lat,pickup_lng,drop_text,drop_lat,drop_lng,ambulance_type,otp,nearest_driver_id,est_km,est_min) VALUES (?,?,?,?,?,?,?,?,?,?,?,?)",
                s.id(), str(b, "pickup_text"), plat, plng, str(b, "drop_text"), num(b, "drop_lat"), num(b, "drop_lng"), type,
                String.valueOf(1000 + RND.nextInt(9000)), nid, nkm, nmin);
        Map<String, Object> res = new HashMap<>();
        res.put("id", id);
        res.put("nearest_km", nkm);
        res.put("eta_min", nmin);
        return res;
    }

    static Object openRides(HttpExchange ex) {
        Sess s = auth(ex, "driver");
        Map<String, Object> me = query("SELECT ambulance_type,lat,lng FROM drivers WHERE id=?", s.id()).get(0);
        List<Map<String, Object>> rows = query("SELECT id,pickup_text,pickup_lat,pickup_lng,drop_text,drop_lat,drop_lng,ambulance_type,nearest_driver_id FROM rides WHERE status='searching' AND ambulance_type=? ORDER BY id DESC LIMIT 20", me.get("ambulance_type"));
        boolean hasPos = me.get("lat") != null && me.get("lng") != null;
        for (Map<String, Object> row : rows) {
            if (hasPos) {
                double km = haversine(((Number) me.get("lat")).doubleValue(), ((Number) me.get("lng")).doubleValue(),
                        ((Number) row.get("pickup_lat")).doubleValue(), ((Number) row.get("pickup_lng")).doubleValue());
                row.put("dist_km", km);
                row.put("eta_min", etaMin(km));
            }
            row.put("nearest", row.get("nearest_driver_id") != null && ((Number) row.get("nearest_driver_id")).intValue() == s.id());
        }
        if (hasPos) rows.sort(Comparator.comparingDouble(x -> ((Number) x.get("dist_km")).doubleValue()));
        return rows;
    }

    static Object rideInfo(HttpExchange ex, int id) {
        Sess s = auth(ex, null);
        List<Map<String, Object>> rows = query("SELECT r.*, d.name AS driver_name, d.phone AS driver_phone, d.vehicle_no, d.lat AS driver_lat, d.lng AS driver_lng, (SELECT name FROM drivers WHERE id=r.nearest_driver_id) AS nearest_name FROM rides r LEFT JOIN drivers d ON d.id=r.driver_id WHERE r.id=?", id);
        if (rows.isEmpty()) throw new Err(404, "Ride not found");
        Map<String, Object> r = rows.get(0);
        boolean owner = s.role().equals("user") && ((Number) r.get("user_id")).intValue() == s.id();
        boolean drv = s.role().equals("driver") && r.get("driver_id") != null && ((Number) r.get("driver_id")).intValue() == s.id();
        if (!owner && !drv) throw new Err(403, "Not allowed");
        if (!owner) r.remove("otp"); // only the patient sees the OTP
        Double dl = num(r, "driver_lat"), dg = num(r, "driver_lng");
        String st = String.valueOf(r.get("status"));
        if (dl != null && dg != null) {
            Double tl = null, tg = null;
            if (st.equals("accepted")) {
                tl = num(r, "user_lat"); tg = num(r, "user_lng");
                if (tl == null || tg == null) { tl = num(r, "pickup_lat"); tg = num(r, "pickup_lng"); }
            } else if (st.equals("ongoing")) { tl = num(r, "drop_lat"); tg = num(r, "drop_lng"); }
            if (tl != null && tg != null) {
                double km = haversine(dl, dg, tl, tg);
                r.put("live_km", km);
                r.put("live_eta", etaMin(km));
            }
        }
        return r;
    }

    static Object rideAction(HttpExchange ex, String method, int id, String act, Map<String, Object> b) {
        if (method.equals("GET") && act.isEmpty()) return rideInfo(ex, id);
        if (!method.equals("POST")) throw new Err(405, "Method not allowed");
        switch (act) {
            case "accept": {
                Sess s = auth(ex, "driver");
                if (update("UPDATE rides SET status='accepted', driver_id=? WHERE id=? AND status='searching'", s.id(), id) == 0)
                    throw new Err(409, "Another driver already took this ride");
                return OK;
            }
            case "verify-otp": {
                Sess s = auth(ex, "driver");
                if (update("UPDATE rides SET status='ongoing' WHERE id=? AND driver_id=? AND status='accepted' AND otp=?", id, s.id(), str(b, "otp")) == 0)
                    throw new Err(400, "Wrong OTP");
                return OK;
            }
            case "complete": {
                Sess s = auth(ex, "driver");
                update("UPDATE rides SET status='completed' WHERE id=? AND driver_id=? AND status='ongoing'", id, s.id());
                return OK;
            }
            case "user-location": {
                Sess s = auth(ex, "user");
                update("UPDATE rides SET user_lat=?, user_lng=? WHERE id=? AND user_id=?", num(b, "lat"), num(b, "lng"), id, s.id());
                return OK;
            }
            default: throw new Err(404, "Not found");
        }
    }

    // ======================= SMART FEATURES =======================

    // Straight-line distance between two GPS points in km (haversine formula)
    static double haversine(double a1, double o1, double a2, double o2) {
        double dLat = Math.toRadians(a2 - a1), dLon = Math.toRadians(o2 - o1);
        double x = Math.sin(dLat / 2) * Math.sin(dLat / 2)
                + Math.cos(Math.toRadians(a1)) * Math.cos(Math.toRadians(a2)) * Math.sin(dLon / 2) * Math.sin(dLon / 2);
        return 2 * 6371 * Math.asin(Math.sqrt(x));
    }

    // Smart ETA: road distance is about 1.3 x straight distance; speed is lower in rush hours (India time)
    static int etaMin(double km) {
        int h = ZonedDateTime.now(ZoneId.of("Asia/Kolkata")).getHour();
        double speed = ((h >= 8 && h < 11) || (h >= 17 && h < 21)) ? 25 : 40;
        return (int) Math.max(1, Math.round(km * 1.3 / speed * 60));
    }

    // Closest ONLINE driver of the same ambulance type: returns {driverId, km} or null
    static double[] nearestDriver(String type, double lat, double lng) {
        double bestKm = -1, bestId = -1;
        for (Map<String, Object> d : query("SELECT id,lat,lng FROM drivers WHERE is_online=1 AND ambulance_type=? AND lat IS NOT NULL AND lng IS NOT NULL AND id NOT IN (SELECT driver_id FROM rides WHERE driver_id IS NOT NULL AND status IN ('accepted','ongoing'))", type)) {
            double km = haversine(lat, lng, ((Number) d.get("lat")).doubleValue(), ((Number) d.get("lng")).doubleValue());
            if (bestKm < 0 || km < bestKm) { bestKm = km; bestId = ((Number) d.get("id")).doubleValue(); }
        }
        return bestKm < 0 ? null : new double[]{bestId, bestKm};
    }

    // Symptom helper: keyword rules  {word, type, points, hospital need}
    static final String[][] RULES = {
        {"not breathing", "ICU", "5", "breathing"}, {"stopped breathing", "ICU", "5", "breathing"},
        {"unconscious", "ICU", "5", "general"}, {"unresponsive", "ICU", "5", "general"}, {"behosh", "ICU", "5", "general"},
        {"cardiac arrest", "ICU", "5", "cardiac"}, {"severe bleeding", "ICU", "4", "trauma"}, {"heavy bleeding", "ICU", "4", "trauma"},
        {"ventilator", "ICU", "4", "breathing"},
        {"collapsed", "ALS", "3", "general"}, {"fainted", "ALS", "3", "general"},
        {"head injury", "ALS", "4", "trauma"}, {"accident", "ALS", "3", "trauma"}, {"crash", "ALS", "3", "trauma"},
        {"overdose", "ALS", "4", "general"}, {"poison", "ALS", "4", "general"}, {"seizure", "ALS", "3", "general"}, {"convulsion", "ALS", "3", "general"},
        {"chest pain", "ALS", "4", "cardiac"}, {"heart attack", "ALS", "5", "cardiac"}, {"chest tightness", "ALS", "3", "cardiac"},
        {"seene mein dard", "ALS", "4", "cardiac"}, {"seene me dard", "ALS", "4", "cardiac"}, {"dil ka daura", "ALS", "5", "cardiac"},
        {"sweating", "ALS", "1", "cardiac"}, {"left arm", "ALS", "1", "cardiac"},
        {"difficulty breathing", "ALS", "4", "breathing"}, {"breathless", "ALS", "3", "breathing"},
        {"short of breath", "ALS", "3", "breathing"}, {"shortness of breath", "ALS", "3", "breathing"}, {"asthma", "ALS", "3", "breathing"}, {"saans", "ALS", "3", "breathing"},
        {"stroke", "ALS", "4", "stroke"}, {"face droop", "ALS", "4", "stroke"}, {"slurred", "ALS", "3", "stroke"}, {"paralysis", "ALS", "3", "stroke"},
        {"pregnant", "ALS", "3", "maternity"}, {"pregnancy", "ALS", "3", "maternity"}, {"labour", "ALS", "3", "maternity"},
        {"labor pain", "ALS", "3", "maternity"}, {"garbhwati", "ALS", "3", "maternity"}, {"delivery", "ALS", "2", "maternity"}, {"severe pain", "ALS", "3", "general"},
        {"newborn", "NEO", "6", "neonatal"}, {"new born", "NEO", "6", "neonatal"}, {"infant", "NEO", "6", "neonatal"},
        {"premature", "NEO", "6", "neonatal"}, {"neonatal", "NEO", "6", "neonatal"}, {"nicu", "NEO", "6", "neonatal"},
        {"days old", "NEO", "5", "neonatal"}, {"baby", "NEO", "2", "neonatal"},
        {"fracture", "BLS", "2", "trauma"}, {"broken", "BLS", "2", "trauma"}, {"fever", "BLS", "2", "general"},
        {"vomit", "BLS", "2", "general"}, {"fall", "BLS", "1", "trauma"}, {"sprain", "BLS", "2", "trauma"}, {"cut", "BLS", "1", "trauma"},
        {"dialysis", "BLS", "2", "general"}, {"shift", "BLS", "2", "general"}, {"transfer", "BLS", "2", "general"},
        {"elderly", "BLS", "1", "general"}, {"dizzy", "BLS", "1", "general"}, {"weak", "BLS", "1", "general"}
    };

    static Object suggest(Map<String, Object> b) {
        String t = str(b, "text");
        if (blank(t)) throw new Err(400, "Describe the emergency first");
        String s = " " + t.toLowerCase().replaceAll("[^a-z ]", " ").replaceAll("\\s+", " ") + " ";
        Map<String, Integer> score = new HashMap<>();
        Map<String, Map<String, Integer>> needs = new LinkedHashMap<>();
        List<String> hits = new ArrayList<>();
        for (String[] r : RULES) {
            if (!s.contains(" " + r[0])) continue; // word starts with the keyword
            int pts = Integer.parseInt(r[2]);
            score.merge(r[1], pts, Integer::sum);
            needs.computeIfAbsent(r[1], k -> new LinkedHashMap<>()).merge(r[3], pts, Integer::sum);
            if (!hits.contains(r[0])) hits.add(r[0]);
        }
        String key = score.getOrDefault("NEO", 0) >= 3 ? "NEO" : score.getOrDefault("ICU", 0) >= 3 ? "ICU"
                : score.getOrDefault("ALS", 0) >= 3 ? "ALS" : "BLS";
        String need = "general";
        int best = 0;
        Map<String, Integer> nm = needs.get(key);
        if (nm != null) for (Map.Entry<String, Integer> e : nm.entrySet()) if (e.getValue() > best) { best = e.getValue(); need = e.getKey(); }

        String type, urgency, why;
        switch (key) {
            case "NEO": type = "Neonatal Ambulance"; urgency = "Critical (newborn)"; why = "A newborn needs an incubator and neonatal support."; break;
            case "ICU": type = "ICU Ambulance"; urgency = "Critical"; why = "These can be life-threatening and may need ventilator or critical-care support."; break;
            case "ALS": type = "Advanced Life Support (ALS)"; urgency = "Serious"; why = "These can be serious, so an ambulance with a cardiac monitor, oxygen and a trained paramedic is suggested."; break;
            default:
                type = "Basic Life Support (BLS)"; urgency = "Stable";
                why = hits.isEmpty() ? "No serious warning words were found, so basic transport with first aid and oxygen is suggested. If the person is unconscious, not breathing or in severe pain, choose ICU or ALS."
                        : "These look stable, so basic transport with first aid and oxygen is suggested.";
        }
        Map<String, Object> out = new LinkedHashMap<>();
        out.put("type", type);
        out.put("need", need);
        out.put("urgency", urgency);
        out.put("reason", (hits.isEmpty() ? "" : "Words noticed: " + String.join(", ", hits.subList(0, Math.min(6, hits.size()))) + ". ") + why);
        return out;
    }

    static Map<String, String> qs(HttpExchange ex) {
        Map<String, String> m = new HashMap<>();
        String q = ex.getRequestURI().getRawQuery();
        if (q == null) return m;
        for (String kv : q.split("&")) {
            String[] p = kv.split("=", 2);
            m.put(java.net.URLDecoder.decode(p[0], StandardCharsets.UTF_8), p.length > 1 ? java.net.URLDecoder.decode(p[1], StandardCharsets.UTF_8) : "");
        }
        return m;
    }

    // Best 3 hospitals: matches the emergency (+40), closer is better (-2 per km), more beds / ICU beds is better
    static Object hospitals(HttpExchange ex) {
        Map<String, String> q = qs(ex);
        double lat, lng;
        try {
            lat = Double.parseDouble(q.get("lat"));
            lng = Double.parseDouble(q.get("lng"));
        } catch (RuntimeException e) { throw new Err(400, "lat and lng are required"); }
        String need = q.getOrDefault("need", "general");
        List<Map<String, Object>> out = new ArrayList<>();
        for (Map<String, Object> h : query("SELECT * FROM hospitals")) {
            double km = haversine(lat, lng, ((Number) h.get("lat")).doubleValue(), ((Number) h.get("lng")).doubleValue());
            boolean match = ((String) h.get("specialties")).contains(need);
            int beds = ((Number) h.get("beds")).intValue(), icu = ((Number) h.get("icu_beds")).intValue();
            double score = (match ? 40 : 0) - km * 2 + Math.min(beds, 30) / 3.0 + icu * 0.5;
            Map<String, Object> o = new LinkedHashMap<>();
            o.put("name", h.get("name")); o.put("lat", h.get("lat")); o.put("lng", h.get("lng"));
            o.put("km", km); o.put("eta_min", etaMin(km)); o.put("beds", beds); o.put("icu_beds", icu);
            o.put("specialties", h.get("specialties")); o.put("match", match); o.put("score", score);
            out.add(o);
        }
        out.sort((x, y) -> Double.compare((Double) y.get("score"), (Double) x.get("score")));
        return out.size() > 3 ? new ArrayList<>(out.subList(0, 3)) : out;
    }

    // Demand map: bookings grouped into ~1 km squares, plus bookings per hour and where the ambulances are
    static Object demand() {
        List<Map<String, Object>> bins = query("SELECT ROUND(pickup_lat,2) AS la, ROUND(pickup_lng,2) AS ln, COUNT(*) AS n FROM rides GROUP BY ROUND(pickup_lat,2), ROUND(pickup_lng,2) ORDER BY n DESC LIMIT 300");
        long[] hrs = new long[24];
        for (Map<String, Object> r : query("SELECT DATE_FORMAT(created_at,'%H') AS h, COUNT(*) AS n FROM rides GROUP BY DATE_FORMAT(created_at,'%H')"))
            hrs[Integer.parseInt(r.get("h").toString())] = ((Number) r.get("n")).longValue();
        long total = 0;
        for (Map<String, Object> b : bins) total += ((Number) b.get("n")).longValue();
        int busy = 0;
        List<Object> hours = new ArrayList<>();
        for (int i = 0; i < 24; i++) { hours.add(hrs[i]); if (hrs[i] > hrs[busy]) busy = i; }
        Map<String, Object> out = new LinkedHashMap<>();
        out.put("total", total);
        out.put("busy_hour", busy);
        out.put("bins", bins);
        out.put("hours", hours);
        out.put("fleet", query("SELECT lat,lng,is_online FROM drivers WHERE lat IS NOT NULL"));
        return out;
    }

    // Sample hospitals + sample past bookings (so the demand map is not empty on day one)
    static void seedExtras() {
        update("CREATE TABLE IF NOT EXISTS hospitals (id INT AUTO_INCREMENT PRIMARY KEY, name VARCHAR(120) NOT NULL, lat DOUBLE NOT NULL, lng DOUBLE NOT NULL, specialties VARCHAR(200) NOT NULL, beds INT NOT NULL, icu_beds INT NOT NULL)");
        for (String col : new String[]{"user_lat DOUBLE NULL", "user_lng DOUBLE NULL", "nearest_driver_id INT NULL", "est_km DOUBLE NULL", "est_min INT NULL"}) {
            try { update("ALTER TABLE rides ADD COLUMN " + col); } catch (RuntimeException ignored) { } // already there
        }
        if (((Number) query("SELECT COUNT(*) AS n FROM hospitals").get(0).get("n")).intValue() == 0) {
            Object[][] hs = {
                {"Kalyan Central Hospital (sample)", 19.2430, 73.1270, "general,cardiac,trauma", 40, 6},
                {"Kalyan Heart and Stroke Centre (sample)", 19.2350, 73.1380, "cardiac,stroke,breathing", 25, 10},
                {"Dombivli Trauma Care (sample)", 19.2150, 73.0900, "trauma,general", 30, 5},
                {"Dombivli Mother and Child Hospital (sample)", 19.2250, 73.0820, "maternity,neonatal,general", 35, 4},
                {"Ulhasnagar Multispeciality Hospital (sample)", 19.2220, 73.1600, "general,cardiac,breathing", 28, 3},
                {"Titwala Community Hospital (sample)", 19.2950, 73.2000, "general,maternity", 20, 1},
                {"Thane Neuro and Cardiac Institute (sample)", 19.2000, 72.9800, "cardiac,stroke,trauma,breathing", 50, 15},
                {"Thane Newborn Care Hospital (sample)", 19.2150, 72.9900, "neonatal,maternity", 22, 8},
                {"Badlapur General Hospital (sample)", 19.1650, 73.2650, "general,trauma", 25, 2},
                {"Mumbra Emergency Hospital (sample)", 19.1850, 73.0200, "trauma,breathing,general", 18, 3}
            };
            for (Object[] h : hs) update("INSERT INTO hospitals (name,lat,lng,specialties,beds,icu_beds) VALUES (?,?,?,?,?,?)", h);
            System.out.println("Added 10 sample hospitals");
        }
        Object uid = query("SELECT MIN(id) AS id FROM users").get(0).get("id"), did = query("SELECT MIN(id) AS id FROM drivers").get(0).get("id");
        if (uid != null && did != null && ((Number) query("SELECT COUNT(*) AS n FROM rides WHERE otp='0000'").get(0).get("n")).intValue() == 0) {
            double[][] hot = {{19.2403, 73.1305, 30}, {19.2183, 73.0868, 22}, {19.2215, 73.1645, 14}, {19.2956, 73.2037, 6}, {19.2183, 72.9781, 10}};
            String[] names = {"Kalyan station", "Dombivli station", "Ulhasnagar", "Titwala", "Thane"};
            int[] peak = {8, 9, 10, 11, 17, 18, 19, 20, 21, 22};
            String[] types = {"Basic Life Support (BLS)", "Advanced Life Support (ALS)", "ICU Ambulance", "Neonatal Ambulance"};
            for (int k = 0; k < hot.length; k++) {
                for (int j = 0; j < (int) hot[k][2]; j++) {
                    int hour = RND.nextInt(100) < 65 ? peak[RND.nextInt(peak.length)] : RND.nextInt(24);
                    update("INSERT INTO rides (user_id,driver_id,pickup_text,pickup_lat,pickup_lng,ambulance_type,status,otp,created_at) VALUES (?,?,?,?,?,?,'completed','0000',TIMESTAMP(DATE_SUB(CURDATE(), INTERVAL ? DAY), MAKETIME(?, ?, 0)))",
                            uid, did, "Sample ride near " + names[k], hot[k][0] + RND.nextGaussian() * 0.006, hot[k][1] + RND.nextGaussian() * 0.006,
                            types[RND.nextInt(4)], 1 + RND.nextInt(14), hour, RND.nextInt(60));
                }
            }
            System.out.println("Added sample past bookings for the demand map");
        }
    }

    // ======================= ROUTER =======================
    static void send(HttpExchange ex, int code, String type, String body) throws IOException {
        byte[] bytes = body.getBytes(StandardCharsets.UTF_8);
        ex.getResponseHeaders().set("Content-Type", type + "; charset=utf-8");
        ex.sendResponseHeaders(code, bytes.length);
        try (OutputStream o = ex.getResponseBody()) { o.write(bytes); }
    }

    static Map<String, String> pages() {
        return Map.of("/", INDEX, "/index.html", INDEX, "/style.css", CSS,
                "/auth", AUTH, "/track", TRACK, "/driver", DRIVER, "/heatmap", HEATMAP);
    }

    static void route(HttpExchange ex) throws Exception {
        String m = ex.getRequestMethod(), p = ex.getRequestURI().getPath();
        String page = pages().get(p);
        if (page != null) { send(ex, 200, p.equals("/style.css") ? "text/css" : "text/html", page); return; }
        if (!p.startsWith("/api/")) throw new Err(404, "Not found");

        String raw = new String(ex.getRequestBody().readAllBytes(), StandardCharsets.UTF_8);
        Map<String, Object> b = new HashMap<>();
        if (!raw.isBlank() && J.parse(raw) instanceof Map<?, ?> mm)
            for (Map.Entry<?, ?> e : mm.entrySet()) b.put(String.valueOf(e.getKey()), e.getValue());

        String[] s = p.substring(5).split("/");
        Object out;
        if (m.equals("POST") && p.equals("/api/register")) out = register(b);
        else if (m.equals("POST") && p.equals("/api/login")) out = login(b);
        else if (m.equals("POST") && p.equals("/api/rides")) out = book(ex, b);
        else if (m.equals("GET") && p.equals("/api/rides/open")) out = openRides(ex);
        else if (m.equals("POST") && p.equals("/api/suggest")) out = suggest(b);
        else if (m.equals("GET") && p.equals("/api/hospitals/suggest")) out = hospitals(ex);
        else if (m.equals("GET") && p.equals("/api/demand")) out = demand();
        else if (m.equals("POST") && p.equals("/api/driver/location")) {
            Sess d = auth(ex, "driver");
            update("UPDATE drivers SET lat=?, lng=? WHERE id=?", num(b, "lat"), num(b, "lng"), d.id());
            out = OK;
        } else if (m.equals("POST") && p.equals("/api/driver/online")) {
            Sess d = auth(ex, "driver");
            update("UPDATE drivers SET is_online=? WHERE id=?", Boolean.TRUE.equals(b.get("online")) ? 1 : 0, d.id());
            out = OK;
        } else if (s.length >= 2 && s[0].equals("rides")) out = rideAction(ex, m, Integer.parseInt(s[1]), s.length > 2 ? s[2] : "", b);
        else throw new Err(404, "Not found");
        send(ex, 200, "application/json", json(out));
    }

    public static void main(String[] args) throws Exception {
        try {
            Class.forName("com.mysql.cj.jdbc.Driver");
            setup();
        } catch (ClassNotFoundException e) {
            System.err.println("MySQL driver jar not found. Put mysql-connector-j-8.4.0.jar next to this file and run:\n  java -cp mysql-connector-j-8.4.0.jar MediTech.java");
            return;
        } catch (RuntimeException e) {
            System.err.println("Startup failed. Check that MySQL is running and DB_PASS is correct.\n" + e.getCause());
            return;
        }
        HttpServer srv = HttpServer.create(new InetSocketAddress(PORT), 0);
        srv.createContext("/", ex -> {
            try { route(ex); }
            catch (Err e) { try { send(ex, e.code, "application/json", json(Map.of("error", e.getMessage()))); } catch (IOException ignored) { } }
            catch (Exception e) { e.printStackTrace(); try { send(ex, 500, "application/json", "{\"error\":\"Server error\"}"); } catch (IOException ignored) { } }
        });
        srv.setExecutor(Executors.newFixedThreadPool(16));
        srv.start();
        System.out.println("MediTech running at http://localhost:" + PORT);
    }

    // ======================= PAGES (HTML / CSS shown in the browser) =======================
    static final String INDEX = """
<!DOCTYPE html>
<html lang="en">
<head>
<meta charset="UTF-8">
<meta name="viewport" content="width=device-width, initial-scale=1.0">
<title>MediTech | Book an ambulance in minutes</title>
<meta name="description" content="Book a verified ambulance, follow it live on the map, and start the trip with a secure OTP.">
<link rel="preconnect" href="https://fonts.googleapis.com">
<link rel="preconnect" href="https://fonts.gstatic.com" crossorigin>
<link href="https://fonts.googleapis.com/css2?family=Bricolage+Grotesque:wght@600;800&family=Public+Sans:wght@400;500;600&display=swap" rel="stylesheet">
<link rel="stylesheet" href="style.css">
</head>
<body>

<header class="top">
  <div class="wrap">
    <a class="brand" href="/"><i>+</i>MediTech</a>
    <nav class="links" aria-label="Main">
      <a href="#types">Ambulance types</a>
      <a href="#how">How it works</a>
      <a href="#why">Why MediTech</a>
      <a href="/heatmap">Demand map</a>
    </nav>
    <div class="acts" id="acts"></div>
  </div>
</header>

<main>
  <section class="hero">
    <div class="wrap">
      <div>
        <h1>An ambulance on its way in minutes.</h1>
        <p class="lead">Tell us where you are. The nearest matching ambulance accepts your request, and you follow it live until it reaches you.</p>
        <ul class="facts">
          <li>Verified drivers with registered vehicles</li>
          <li>Live GPS tracking from acceptance to arrival</li>
          <li>Trip starts only after your 4-digit OTP is confirmed</li>
        </ul>

        <div class="route" aria-hidden="true">
          <svg viewBox="0 0 520 110">
            <path id="rp" d="M30 82 C130 82 120 28 220 40 S340 92 400 52 S470 30 490 28" fill="none" stroke="#3b4f66" stroke-width="3" stroke-dasharray="2 8" stroke-linecap="round"/>
            <circle cx="30" cy="82" r="7" fill="#1b8f6a"/>
            <circle cx="490" cy="28" r="7" fill="#d62839"/>
            <circle class="pulse" cx="490" cy="28" r="7" fill="#d62839"/>
            <circle r="7" fill="#fff"><animateMotion id="mv" dur="7s" repeatCount="indefinite"><mpath href="#rp"/></animateMotion></circle>
          </svg>
          <div class="cap"><span><b>Ambulance</b> heading to you</span><span>Live on the tracking page</span></div>
        </div>
      </div>

      <div class="book" id="book">
        <h2>Book an ambulance</h2>
        <p class="sub">Log in once, then book in under a minute.</p>
        <label for="symptoms">What is the emergency? (optional)</label>
        <textarea id="symptoms" rows="2" placeholder="Example: chest pain and sweating"></textarea>
        <div class="row">
          <button type="button" class="btn line" id="sugBtn">Suggest ambulance</button>
          <button type="button" class="btn line" id="micBtn">Speak</button>
        </div>
        <div class="say" id="say" hidden></div>
        <div class="ai" id="aiBox" hidden></div>
        <label for="pickup">Pickup location</label>
        <input id="pickup" autocomplete="street-address" placeholder="Street, area, city">
        <button type="button" class="btn line" id="useLoc" style="margin-top:8px;width:100%">Use my current location</button>
        <label for="drop">Hospital (optional)</label>
        <input id="drop" placeholder="Leave empty for the nearest hospital">
        <button type="button" class="btn line" id="hospBtn" style="margin-top:8px;width:100%">Suggest the best hospital</button>
        <div class="hosp" id="hosp"></div>
        <label for="type">Ambulance type</label>
        <select id="type">
          <option>Basic Life Support (BLS)</option>
          <option>Advanced Life Support (ALS)</option>
          <option>ICU Ambulance</option>
          <option>Neonatal Ambulance</option>
        </select>
        <div class="err" id="err" role="alert"></div>
        <button class="btn block" id="bookBtn">Book ambulance</button>
      </div>
    </div>
  </section>

  <section class="s alt" id="types">
    <div class="wrap">
      <h2>Pick the care your patient needs</h2>
      <p class="intro">Drivers register with one ambulance type, so you only reach vehicles equipped for your request.</p>
      <div class="types">
        <article class="type"><h3>Basic Life Support</h3><p>Transport with first-aid equipment and oxygen for stable patients.</p><small>Most common</small></article>
        <article class="type"><h3>Advanced Life Support</h3><p>Cardiac monitor, defibrillator and medication for serious conditions.</p><small>Cardiac and trauma</small></article>
        <article class="type"><h3>ICU Ambulance</h3><p>Ventilator and critical-care setup for patients who need constant monitoring.</p><small>Critical care</small></article>
        <article class="type"><h3>Neonatal Ambulance</h3><p>Incubator and neonatal support for newborns moving between hospitals.</p><small>Newborns</small></article>
      </div>
    </div>
  </section>

  <section class="s" id="how">
    <div class="wrap">
      <h2>From request to hospital door</h2>
      <ol class="steps">
        <li><b>Book</b><span>Enter pickup and ambulance type.</span></li>
        <li><b>Driver accepts</b><span>The first available driver takes the ride.</span></li>
        <li><b>Track live</b><span>Watch the ambulance move on the map.</span></li>
        <li><b>Share OTP</b><span>Give the driver your OTP to start the trip.</span></li>
        <li><b>Arrive</b><span>The trip ends at the hospital.</span></li>
      </ol>
    </div>
  </section>

  <section class="s alt" id="why">
    <div class="wrap numbers">
      <div><strong>500+</strong><span>Ambulances</span></div>
      <div><strong>1,500+</strong><span>Drivers</span></div>
      <div><strong>120+</strong><span>Partner hospitals</span></div>
      <div><strong>24 hours</strong><span>Every day of the year</span></div>
    </div>
  </section>

  <section class="s">
    <div class="wrap">
      <div class="cta">
        <div><h2>Drive an ambulance?</h2><p>Register your vehicle, go online and start receiving requests.</p></div>
        <a class="btn" href="/auth?role=driver&tab=register">Register as a driver</a>
      </div>
    </div>
  </section>
</main>

<footer>
  <div class="wrap"><span>&copy; 2026 MediTech Healthcare</span><span>For a life-threatening emergency, call 108 first.</span></div>
</footer>

<script>
(function () {
  var $ = function (id) { return document.getElementById(id); };
  var tok = localStorage.getItem('user_token');
  var gps = null, need = 'general', dropPick = null, geoCache = {};

  $('acts').innerHTML = tok
    ? '<a class="btn line" href="/driver">Driver portal</a><button class="btn" id="out">Log out</button>'
    : '<a class="btn line" href="/auth">Log in</a><a class="btn" href="/auth?tab=register">Register</a>';
  if (tok) $('out').onclick = function () { localStorage.removeItem('user_token'); location.reload(); };

  if (window.matchMedia('(prefers-reduced-motion: reduce)').matches) { var m = $('mv'); if (m) m.remove(); }

  function fail(msg) { $('err').textContent = msg; $('bookBtn').disabled = false; $('bookBtn').textContent = 'Book ambulance'; }

  function geocode(q) {
    if (geoCache[q]) return Promise.resolve(geoCache[q]);
    return fetch('https://nominatim.openstreetmap.org/search?format=json&limit=1&q=' + encodeURIComponent(q))
      .then(function (r) { return r.json(); })
      .then(function (j) {
        var c = j[0] ? { lat: +j[0].lat, lng: +j[0].lon } : null;
        if (c) geoCache[q] = c;
        return c;
      });
  }
  function pickup() {
    var t = $('pickup').value.trim();
    if (!t) return Promise.resolve(null);
    if (gps && t === 'My current location') return Promise.resolve(gps);
    return geocode(t);
  }

  $('useLoc').onclick = function () {
    if (!navigator.geolocation) return fail('Your browser cannot share location.');
    $('useLoc').textContent = 'Getting location...';
    navigator.geolocation.getCurrentPosition(function (p) {
      gps = { lat: p.coords.latitude, lng: p.coords.longitude };
      $('pickup').value = 'My current location';
      $('useLoc').textContent = 'Location added';
    }, function () { $('useLoc').textContent = 'Use my current location'; fail('Allow location access in your browser, or type the address.'); });
  };

  // ---- 1. symptom helper ----
  function showAi(j) {
    var box = $('aiBox');
    box.className = 'ai' + (j.urgency === 'Stable' ? '' : ' serious');
    box.textContent = '';
    var b = document.createElement('b');
    b.textContent = 'Suggested: ' + j.type + ' (' + j.urgency + ')';
    box.appendChild(b);
    var p = document.createElement('div');
    p.textContent = j.reason;
    box.appendChild(p);
    if (j.urgency !== 'Stable') {
      var u = document.createElement('div');
      u.style.fontWeight = '600';
      u.textContent = 'If the person is not responding or not breathing, call 108 now.';
      box.appendChild(u);
    }
    var s = document.createElement('small');
    s.textContent = 'A suggestion from simple keyword rules, not medical advice. You can change the type below.';
    box.appendChild(s);
    box.hidden = false;
  }
  function runSuggest() {
    var t = $('symptoms').value.trim();
    if (!t) { $('aiBox').hidden = true; need = 'general'; return Promise.resolve(false); }
    return fetch('/api/suggest', { method: 'POST', headers: { 'Content-Type': 'application/json' }, body: JSON.stringify({ text: t }) })
      .then(function (r) { return r.json(); })
      .then(function (j) {
        if (j.error) { fail(j.error); return false; }
        need = j.need; $('type').value = j.type; showAi(j);
        return true;
      })
      .catch(function () { fail('Network problem. Check your connection and try again.'); return false; });
  }
  $('sugBtn').onclick = function () {
    $('err').textContent = '';
    if (!$('symptoms').value.trim()) return fail('Describe the emergency first, for example: chest pain and sweating.');
    runSuggest().then(function (ok) { if (ok && $('pickup').value.trim()) $('hospBtn').click(); });
  };

  // ---- 5. hospital suggestion ----
  $('hospBtn').onclick = async function () {
    var box = $('hosp');
    box.textContent = '';
    if (!$('pickup').value.trim()) { box.textContent = 'Enter the pickup location first, so we can find hospitals near it.'; return; }
    box.textContent = 'Finding hospitals...';
    try {
      var p = await pickup();
      if (!p) { box.textContent = 'We could not find that pickup address. Add the area and city.'; return; }
      var r = await fetch('/api/hospitals/suggest?lat=' + p.lat + '&lng=' + p.lng + '&need=' + encodeURIComponent(need));
      var list = await r.json();
      if (!r.ok) { box.textContent = list.error || 'Could not load hospitals.'; return; }
      box.textContent = '';
      var note = document.createElement('div');
      note.className = 'say';
      note.textContent = 'Best matches for ' + need + ' care (sample hospital data for the demo):';
      box.appendChild(note);
      list.forEach(function (h) {
        var d = document.createElement('div');
        d.className = 'h';
        var n = document.createElement('b');
        n.textContent = h.name;
        d.appendChild(n);
        var l = document.createElement('div');
        l.textContent = h.km.toFixed(1) + ' km, about ' + h.eta_min + ' min, ' + h.beds + ' beds, ' + h.icu_beds + ' ICU beds';
        d.appendChild(l);
        var g = document.createElement('div');
        g.className = 'tag';
        g.textContent = h.match ? 'Treats ' + need + ' cases' : 'General care';
        d.appendChild(g);
        var u = document.createElement('button');
        u.type = 'button'; u.className = 'btn line'; u.textContent = 'Use this hospital';
        u.onclick = function () { $('drop').value = h.name; dropPick = { name: h.name, lat: h.lat, lng: h.lng }; };
        d.appendChild(u);
        box.appendChild(d);
      });
    } catch (e) { box.textContent = 'Network problem. Try again.'; }
  };

  // ---- 3. voice booking ----
  var SR = window.SpeechRecognition || window.webkitSpeechRecognition, rec = null;
  if (!SR) $('micBtn').style.display = 'none';
  function say(msg) { var s = $('say'); s.textContent = msg; s.hidden = false; }
  function fromVoice(text) {
    say('You said: "' + text + '". Check the details below, then press Book ambulance.');
    var low = text.toLowerCase(), m;
    $('symptoms').value = text;
    m = low.match(/\\b(?:at|from|near)\\s+(.+?)(?:\\s+(?:to|towards|for|with|because)\\b|$)/);
    if (m) { $('pickup').value = text.substr(low.indexOf(m[1]), m[1].length); gps = null; }
    m = low.match(/\\bto\\s+(.+?)(?:\\s+(?:for|with|because|from|at|near)\\b|$)/);
    if (m) { $('drop').value = text.substr(low.indexOf(m[1]), m[1].length); dropPick = null; }
    var forced = /\\bicu\\b/.test(low) ? 'ICU Ambulance'
      : /neonatal|newborn|nicu/.test(low) ? 'Neonatal Ambulance'
      : /\\badvanced\\b|\\bals\\b/.test(low) ? 'Advanced Life Support (ALS)'
      : /\\bbasic\\b|\\bbls\\b/.test(low) ? 'Basic Life Support (BLS)' : null;
    runSuggest().then(function () {
      if (forced) $('type').value = forced;
      if ($('pickup').value.trim()) $('hospBtn').click();
    });
  }
  $('micBtn').onclick = function () {
    if (!SR) return;
    if (rec) { rec.stop(); return; }
    rec = new SR();
    rec.lang = 'en-IN'; rec.interimResults = false; rec.maxAlternatives = 1;
    $('micBtn').textContent = 'Listening... tap to stop';
    $('micBtn').classList.add('rec');
    rec.onresult = function (e) { fromVoice(e.results[0][0].transcript); };
    rec.onerror = function (e) { say('Voice input did not work (' + e.error + '). Allow the microphone, or type instead.'); };
    rec.onend = function () { rec = null; $('micBtn').textContent = 'Speak'; $('micBtn').classList.remove('rec'); };
    try { rec.start(); } catch (e) { rec = null; $('micBtn').textContent = 'Speak'; $('micBtn').classList.remove('rec'); }
  };

  // ---- booking ----
  $('bookBtn').onclick = async function () {
    $('err').textContent = '';
    if (!tok) { location.href = '/auth'; return; }
    if (!$('pickup').value.trim()) return fail('Enter a pickup location.');
    $('bookBtn').disabled = true; $('bookBtn').textContent = 'Finding an ambulance...';
    try {
      var p = await pickup();
      if (!p) return fail('We could not find that pickup address. Add the area and city.');
      var dtxt = $('drop').value.trim(), d = null;
      if (dtxt) d = (dropPick && dropPick.name === dtxt) ? dropPick : await geocode(dtxt);
      var r = await fetch('/api/rides', {
        method: 'POST',
        headers: { 'Content-Type': 'application/json', Authorization: 'Bearer ' + tok },
        body: JSON.stringify({
          pickup_text: $('pickup').value, pickup_lat: p.lat, pickup_lng: p.lng,
          drop_text: $('drop').value, drop_lat: d && d.lat, drop_lng: d && d.lng,
          ambulance_type: $('type').value
        })
      });
      var j = await r.json();
      if (!r.ok) {
        if (r.status === 401) { localStorage.removeItem('user_token'); location.href = '/auth'; return; }
        return fail(j.error || 'Booking failed. Try again.');
      }
      location.href = '/track?id=' + j.id;
    } catch (e) { fail('Network problem. Check your connection and try again.'); }
  };
})();
</script>
</body>
</html>
""";
    static final String CSS = """
:root{
  --ink:#12202f; --muted:#5b6b7c; --paper:#f6f7f9; --card:#fff; --line:#dde2e9;
  --red:#d62839; --red-d:#b11d2c; --green:#1b8f6a; --sand:#ffe9d6;
  --r:10px;
  font-family:"Public Sans",system-ui,sans-serif;
}
*{box-sizing:border-box;margin:0}
html{scroll-behavior:smooth}
body{background:var(--paper);color:var(--ink);line-height:1.6}
h1,h2,h3{font-family:"Bricolage Grotesque","Public Sans",sans-serif;line-height:1.1;letter-spacing:-.02em}
a{color:inherit}
:focus-visible{outline:3px solid var(--ink);outline-offset:2px}
.wrap{width:min(1120px,92vw);margin-inline:auto}

/* nav */
.top{background:var(--card);border-bottom:1px solid var(--line);position:sticky;top:0;z-index:10}
.top .wrap{display:flex;align-items:center;justify-content:space-between;height:66px}
.brand{display:flex;align-items:center;gap:10px;font:700 21px "Bricolage Grotesque",sans-serif;text-decoration:none}
.brand i{width:30px;height:30px;border-radius:8px;background:var(--red);display:grid;place-items:center;color:#fff;font-style:normal;font-size:20px;line-height:1}
.links{display:flex;gap:26px}
.links a{text-decoration:none;color:var(--muted);font-weight:500}
.links a:hover{color:var(--ink)}
.acts{display:flex;gap:10px;align-items:center}

/* buttons */
.btn{display:inline-flex;align-items:center;justify-content:center;padding:11px 18px;border-radius:var(--r);border:1.5px solid var(--red);background:var(--red);color:#fff;font:600 15px "Public Sans",sans-serif;cursor:pointer;text-decoration:none}
.btn:hover{background:var(--red-d);border-color:var(--red-d)}
.btn.line{background:transparent;color:var(--red)}
.btn.line:hover{background:#fdecee}
.btn:disabled{opacity:.6;cursor:wait}
.btn.block{width:100%;padding:14px;font-size:16px}

/* hero */
.hero{padding:64px 0 48px}
.hero .wrap{display:grid;grid-template-columns:1.15fr .85fr;gap:56px;align-items:center}
.hero h1{font-size:clamp(38px,5.4vw,64px);font-weight:800}
.hero .lead{margin-top:18px;max-width:46ch;color:var(--muted);font-size:18px}
.facts{margin-top:26px;display:grid;gap:8px;list-style:none;padding:0}
.facts li{display:flex;gap:10px;align-items:center;font-weight:500}
.facts li::before{content:"";width:9px;height:9px;border-radius:50%;background:var(--green);flex:none}

/* live route: the one memorable element */
.route{margin-top:34px;background:var(--ink);border-radius:14px;padding:18px 20px 14px;color:#cfd8e3;max-width:560px}
.route svg{width:100%;height:auto;display:block}
.route .cap{display:flex;justify-content:space-between;font-size:14px;margin-top:6px}
.route b{color:#fff}
.pulse{animation:pulse 1.8s ease-out infinite;transform-origin:center;transform-box:fill-box}
@keyframes pulse{0%{transform:scale(1);opacity:.9}100%{transform:scale(2.6);opacity:0}}

/* booking card */
.book{background:var(--card);border:1px solid var(--line);border-radius:16px;padding:28px;box-shadow:0 18px 40px -22px rgba(18,32,47,.35)}
.book h2{font-size:26px;margin-bottom:4px}
.book .sub{color:var(--muted);font-size:15px;margin-bottom:16px}
label{display:block;font-weight:600;font-size:14px;margin:14px 0 6px}
input,select{width:100%;padding:13px 14px;border:1.5px solid var(--line);border-radius:var(--r);font:16px "Public Sans",sans-serif;background:#fff;color:var(--ink)}
input:focus,select:focus{border-color:var(--ink);outline:none}
.err{color:#b00020;font-size:14px;min-height:20px;margin-top:10px}

/* sections */
section.s{padding:72px 0}
section.s.alt{background:var(--card);border-block:1px solid var(--line)}
.s h2{font-size:clamp(28px,3.6vw,40px);max-width:20ch}
.s .intro{margin-top:10px;color:var(--muted);max-width:56ch}
.types{margin-top:34px;display:grid;grid-template-columns:repeat(4,1fr);gap:18px}
.type{border:1px solid var(--line);border-radius:14px;padding:22px;background:var(--paper)}
.type h3{font-size:20px;margin-bottom:8px}
.type p{color:var(--muted);font-size:15px}
.type small{display:block;margin-top:14px;font-weight:600;color:var(--green)}
.steps{margin-top:34px;display:grid;grid-template-columns:repeat(5,1fr);gap:0;counter-reset:s;list-style:none;padding:0}
.steps li{counter-increment:s;padding:0 18px 0 0;position:relative}
.steps li::before{content:counter(s);display:grid;place-items:center;width:38px;height:38px;border-radius:50%;background:var(--ink);color:#fff;font-weight:700;margin-bottom:14px}
.steps li::after{content:"";position:absolute;top:19px;left:46px;right:8px;height:2px;background:var(--line)}
.steps li:last-child::after{display:none}
.steps b{display:block;margin-bottom:4px}
.steps span{color:var(--muted);font-size:15px}
.numbers{display:grid;grid-template-columns:repeat(4,1fr);gap:20px;text-align:left}
.numbers div{border-left:4px solid var(--red);padding-left:16px}
.numbers strong{display:block;font:800 40px "Bricolage Grotesque",sans-serif}
.numbers span{color:var(--muted)}
.cta{background:var(--ink);color:#fff;border-radius:18px;padding:40px;display:flex;flex-wrap:wrap;gap:20px;align-items:center;justify-content:space-between}
.cta h2{max-width:24ch;font-size:30px}
.cta p{color:#b9c4d1;margin-top:6px}
footer{padding:30px 0;color:var(--muted);font-size:14px;border-top:1px solid var(--line)}
footer .wrap{display:flex;flex-wrap:wrap;gap:12px;justify-content:space-between}

/* smart booking helpers */
textarea{width:100%;padding:13px 14px;border:1.5px solid var(--line);border-radius:var(--r);font:16px "Public Sans",sans-serif;background:#fff;color:var(--ink);resize:vertical;min-height:64px}
textarea:focus{border-color:var(--ink);outline:none}
.row{display:flex;gap:8px;margin-top:8px}
.row .btn{flex:1;padding:10px 12px;font-size:14px}
.btn.rec{background:var(--ink);border-color:var(--ink);color:#fff}
.say{margin-top:8px;color:var(--muted);font-size:14px}
.ai{margin-top:10px;border-left:4px solid var(--green);background:#eef8f4;padding:12px 14px;border-radius:0 var(--r) var(--r) 0;font-size:15px}
.ai.serious{border-color:var(--red);background:#fdecee}
.ai b{display:block;margin-bottom:2px}
.ai small{display:block;margin-top:6px;color:var(--muted)}
.hosp{margin-top:10px;display:grid;gap:8px}
.hosp .h{border:1px solid var(--line);border-radius:var(--r);padding:10px 12px;background:#fff;font-size:14px}
.hosp .h b{display:block}
.hosp .tag{color:var(--green);font-weight:600}
.hosp .h .btn{margin-top:6px;padding:7px 12px;font-size:13px}

@media (max-width:900px){
  .hero .wrap{grid-template-columns:1fr;gap:36px}
  .links{display:none}
  .types{grid-template-columns:1fr 1fr}
  .numbers{grid-template-columns:1fr 1fr}
  .steps{grid-template-columns:1fr;gap:22px}
  .steps li::after{display:none}
}
@media (max-width:520px){.types{grid-template-columns:1fr}.acts .line{display:none}}
@media (prefers-reduced-motion:reduce){html{scroll-behavior:auto}.pulse{animation:none}}
""";
    static final String AUTH = """
<!DOCTYPE html><html lang="en"><head><meta charset="UTF-8"><meta name="viewport" content="width=device-width,initial-scale=1"><title>MediTech | Login</title><link href="https://fonts.googleapis.com/css2?family=Poppins:wght@400;600;700&display=swap" rel="stylesheet"><style>
*{box-sizing:border-box}body{margin:0;font-family:Poppins,system-ui,sans-serif;background:#f3f6fb;color:#1c2333}
nav{display:flex;justify-content:space-between;align-items:center;padding:14px 6vw;background:#fff;box-shadow:0 2px 10px #0001}
.logo{font-weight:700;font-size:22px;color:#d62839}nav a{margin-left:12px}
button,.btn{padding:10px 16px;border:0;border-radius:8px;background:#d62839;color:#fff;cursor:pointer;font-size:14px}
.ghost{background:#fff;color:#d62839;border:1px solid #d62839}
input,select{width:100%;padding:11px;margin:6px 0;border:1px solid #d6dbe6;border-radius:8px}
.card{background:#fff;border-radius:14px;padding:22px;box-shadow:0 8px 30px #0001}
.hero{display:flex;flex-wrap:wrap;gap:30px;align-items:center;justify-content:center;padding:50px 6vw}
.hero h1{font-size:40px;margin:0 0 10px}.hero p{max-width:460px}
.stats{display:flex;justify-content:space-around;flex-wrap:wrap;padding:30px;background:#fff;text-align:center}
.stats h2{margin:0;color:#d62839}</style></head><body>
<div style="display:grid;place-items:center;min-height:100vh"><div class="card" style="width:min(380px,92vw)">
  <h2 id="title">Log in</h2>
  <div style="display:flex;gap:8px"><button id="tUser">I need an ambulance</button><button id="tDriver" class="ghost">I'm a driver</button></div>
  <input id="name" placeholder="Full name" hidden><input id="phone" placeholder="Phone number">
  <input id="email" placeholder="Email (optional)" hidden><input id="vehicle" placeholder="Vehicle number (MH05AB1234)" hidden>
  <select id="atype" hidden><option>Basic Life Support (BLS)</option><option>Advanced Life Support (ALS)</option><option>ICU Ambulance</option><option>Neonatal Ambulance</option></select>
  <input id="password" type="password" placeholder="Password (min 6 characters)">
  <div id="msg" style="color:#b00020;min-height:20px"></div>
  <button id="go" style="width:100%">Log in</button>
  <p><a id="sw" href="#" style="color:#d62839"></a></p>
</div></div>
<script>
var $=function(i){return document.getElementById(i)};
var role=location.search.indexOf('role=driver')>-1?'driver':'user',reg=location.search.indexOf('tab=register')>-1;
function render(){
  $('title').textContent=reg?'Create account':'Log in';$('go').textContent=reg?'Create account':'Log in';
  $('sw').textContent=reg?'Already registered? Log in':'New here? Create an account';
  $('name').hidden=$('email').hidden=!reg;$('vehicle').hidden=$('atype').hidden=!(reg&&role==='driver');
  $('tUser').className=role==='user'?'':'ghost';$('tDriver').className=role==='driver'?'':'ghost';
}
$('tUser').onclick=function(){role='user';render()};$('tDriver').onclick=function(){role='driver';render()};
$('sw').onclick=function(e){e.preventDefault();reg=!reg;render()};
$('go').onclick=async function(){
  var b={role:role,phone:$('phone').value,password:$('password').value};
  if(reg){b.name=$('name').value;b.email=$('email').value;b.vehicle_no=$('vehicle').value;b.ambulance_type=$('atype').value}
  var r=await fetch(reg?'/api/register':'/api/login',{method:'POST',headers:{'Content-Type':'application/json'},body:JSON.stringify(b)});
  var j=await r.json();if(!r.ok)return $('msg').textContent=j.error;
  localStorage.setItem(role+'_token',j.token);location.href=role==='driver'?'/driver':'/';
};
render();
</script></body></html>
""";
    static final String TRACK = """
<!DOCTYPE html><html lang="en"><head><meta charset="UTF-8"><meta name="viewport" content="width=device-width,initial-scale=1"><title>MediTech | Track</title><link href="https://fonts.googleapis.com/css2?family=Poppins:wght@400;600;700&display=swap" rel="stylesheet"><style>
*{box-sizing:border-box}body{margin:0;font-family:Poppins,system-ui,sans-serif;background:#f3f6fb;color:#1c2333}
nav{display:flex;justify-content:space-between;align-items:center;padding:14px 6vw;background:#fff;box-shadow:0 2px 10px #0001}
.logo{font-weight:700;font-size:22px;color:#d62839}nav a{margin-left:12px}
button,.btn{padding:10px 16px;border:0;border-radius:8px;background:#d62839;color:#fff;cursor:pointer;font-size:14px}
.ghost{background:#fff;color:#d62839;border:1px solid #d62839}
input,select{width:100%;padding:11px;margin:6px 0;border:1px solid #d6dbe6;border-radius:8px}
.card{background:#fff;border-radius:14px;padding:22px;box-shadow:0 8px 30px #0001}
.hero{display:flex;flex-wrap:wrap;gap:30px;align-items:center;justify-content:center;padding:50px 6vw}
.hero h1{font-size:40px;margin:0 0 10px}.hero p{max-width:460px}
.stats{display:flex;justify-content:space-around;flex-wrap:wrap;padding:30px;background:#fff;text-align:center}
.stats h2{margin:0;color:#d62839}</style><link rel="stylesheet" href="https://cdnjs.cloudflare.com/ajax/libs/leaflet/1.9.4/leaflet.css"></head><body>
<div id="map" style="height:62vh"></div>
<div style="padding:16px 20px"><div id="status" style="font-size:20px;font-weight:600">Finding a nearby ambulance...</div>
<div id="eta" style="color:#1b8f6a;font-weight:600;margin:4px 0"></div>
<div id="driver"></div>
<div id="share" style="color:#5b6b7c;font-size:14px;margin-top:6px">Sharing your live location with the driver</div>
<div id="otpBox" hidden>Share this OTP with the driver:<br><span id="otp" style="display:inline-block;background:#fde8ea;color:#d62839;font-size:26px;letter-spacing:6px;padding:6px 16px;border-radius:10px"></span></div>
<p><a href="/" style="color:#d62839">Back to home</a></p></div>
<script src="https://cdnjs.cloudflare.com/ajax/libs/leaflet/1.9.4/leaflet.js"></script>
<script>
var $=function(i){return document.getElementById(i)};
var id=new URLSearchParams(location.search).get('id'),token=localStorage.getItem('user_token');
if(!token)location.href='/auth';
var L2={searching:'Finding a nearby ambulance...',accepted:'Ambulance is on the way to you',ongoing:'Trip started: heading to the hospital',completed:'You reached the destination',cancelled:'Ride cancelled'};
var map=L.map('map').setView([19.24,73.13],13);
L.tileLayer('https://{s}.tile.openstreetmap.org/{z}/{x}/{y}.png',{attribution:'&copy; OpenStreetMap'}).addTo(map);
var dm,pm,hm,line,cur;
function km(a,b,c,d){var R=6371,x=(c-a)*Math.PI/180,y=(d-b)*Math.PI/180,q=Math.sin(x/2)*Math.sin(x/2)+Math.cos(a*Math.PI/180)*Math.cos(c*Math.PI/180)*Math.sin(y/2)*Math.sin(y/2);return 2*R*Math.asin(Math.sqrt(q))}
function target(){
  if(!cur)return null;
  if(cur.status==='accepted')return [cur.pickup_lat,cur.pickup_lng];
  if(cur.status==='ongoing'&&cur.drop_lat!=null)return [cur.drop_lat,cur.drop_lng];
  return null;
}
function showDriver(a,b){
  if(a==null||!pm)return;
  if(!dm)dm=L.marker([a,b]).addTo(map).bindPopup('Ambulance');else dm.setLatLng([a,b]);
  if(line){map.removeLayer(line);line=null}
  var t=target();
  if(t){
    line=L.polyline([[a,b],t],{color:'#d62839',dashArray:'6 8'}).addTo(map);
    map.fitBounds([[a,b],t],{padding:[50,50]});
  }
}
function render(r){
  cur=r;
  $('status').textContent=L2[r.status];
  $('otpBox').hidden=r.status!=='accepted';$('otp').textContent=r.otp;
  if(r.live_eta!=null)$('eta').textContent=r.live_km.toFixed(1)+' km away, about '+r.live_eta+' min (estimate from distance and time of day)';
  else if(r.status==='searching'&&r.nearest_name)$('eta').textContent='Nearest ambulance: '+r.nearest_name+', '+(+r.est_km).toFixed(1)+' km away, about '+r.est_min+' min. Waiting for a driver to accept.';
  else if(r.status==='completed'||r.status==='cancelled')$('eta').textContent='';
  if(r.driver_name)$('driver').textContent=r.driver_name+' | '+r.vehicle_no+' | '+r.driver_phone;
  if(r.drop_lat!=null&&!hm)hm=L.circleMarker([r.drop_lat,r.drop_lng],{color:'#1b8f6a'}).addTo(map).bindPopup('Hospital');
}
function load(){return fetch('/api/rides/'+id,{headers:{Authorization:'Bearer '+token}}).then(function(r){return r.json()})}
load().then(function(r){
  if(r.error)return $('status').textContent=r.error;
  pm=L.circleMarker([r.pickup_lat,r.pickup_lng],{color:'#d62839'}).addTo(map).bindPopup('Pickup');
  map.setView([r.pickup_lat,r.pickup_lng],14);render(r);showDriver(r.driver_lat,r.driver_lng);
  var me=null;
  if(navigator.geolocation)navigator.geolocation.watchPosition(function(p){me=[p.coords.latitude,p.coords.longitude]},function(){$('share').textContent='Turn on location access so the driver can find you.'},{enableHighAccuracy:true});
  setInterval(function(){
    if(me)fetch('/api/rides/'+id+'/user-location',{method:'POST',headers:{'Content-Type':'application/json',Authorization:'Bearer '+token},body:JSON.stringify({lat:me[0],lng:me[1]})});
    load().then(function(x){if(x.error)return;render(x);showDriver(x.driver_lat,x.driver_lng)});
  },2000);
});
</script></body></html>
""";
    static final String DRIVER = """
<!DOCTYPE html><html lang="en"><head><meta charset="UTF-8"><meta name="viewport" content="width=device-width,initial-scale=1"><title>MediTech | Driver</title><link href="https://fonts.googleapis.com/css2?family=Poppins:wght@400;600;700&display=swap" rel="stylesheet"><style>
*{box-sizing:border-box}body{margin:0;font-family:Poppins,system-ui,sans-serif;background:#f3f6fb;color:#1c2333}
nav{display:flex;justify-content:space-between;align-items:center;padding:14px 6vw;background:#fff;box-shadow:0 2px 10px #0001}
.logo{font-weight:700;font-size:22px;color:#d62839}nav a{margin-left:12px}
button,.btn{padding:10px 16px;border:0;border-radius:8px;background:#d62839;color:#fff;cursor:pointer;font-size:14px}
.ghost{background:#fff;color:#d62839;border:1px solid #d62839}
input,select{width:100%;padding:11px;margin:6px 0;border:1px solid #d6dbe6;border-radius:8px}
.card{background:#fff;border-radius:14px;padding:22px;box-shadow:0 8px 30px #0001}
.hero{display:flex;flex-wrap:wrap;gap:30px;align-items:center;justify-content:center;padding:50px 6vw}
.hero h1{font-size:40px;margin:0 0 10px}.hero p{max-width:460px}
.stats{display:flex;justify-content:space-around;flex-wrap:wrap;padding:30px;background:#fff;text-align:center}
.stats h2{margin:0;color:#d62839}</style><link rel="stylesheet" href="https://cdnjs.cloudflare.com/ajax/libs/leaflet/1.9.4/leaflet.css"></head><body>
<div style="max-width:560px;margin:0 auto;padding:16px">
<h2>Driver dashboard</h2>
<div id="guest" hidden><a class="btn" href="/auth?role=driver">Log in as driver</a> <a class="btn ghost" href="/auth?role=driver&tab=register">Register as driver</a></div>
<div id="app" hidden>
<label><input type="checkbox" id="online" style="width:auto"> Online (receive requests)</label>
<div id="active" class="card" hidden style="margin:12px 0"><b id="aT"></b><div id="aS"></div>
<div id="dmap" style="height:300px;margin:10px 0;border-radius:10px"></div><div id="deta" style="font-weight:600;color:#1b8f6a;margin-bottom:8px"></div>
<a id="nav" class="btn" target="_blank" rel="noopener" style="margin-bottom:10px">Navigate in Google Maps</a><br>
<input id="otp" placeholder="Patient OTP" maxlength="4" style="width:140px"> <button id="verify">Verify OTP</button> <button id="done" hidden>Complete trip</button><br><button id="sim" class="ghost" style="margin-top:10px">Demo: simulate driving</button></div>
<h3>Open requests</h3><div id="list">No open requests.</div></div></div>
<script src="https://cdnjs.cloudflare.com/ajax/libs/leaflet/1.9.4/leaflet.js"></script>
<script>
var $=function(i){return document.getElementById(i)};
var token=localStorage.getItem('driver_token');
if(!token){$('guest').hidden=false}else{$('app').hidden=false;start()}
function start(){
var H={'Content-Type':'application/json',Authorization:'Bearer '+token};
var rideId=null,watch=null,cur=null,simT=null,started=false;
async function loadOpen(){
  var rows=await(await fetch('/api/rides/open',{headers:H})).json();
  if(!Array.isArray(rows))return;
  $('list').innerHTML=rows.length?'':'No open requests.';
  rows.forEach(function(r){
    var d=document.createElement('div');d.className='card';d.style.margin='10px 0';
    var t=document.createElement('b');t.textContent=r.pickup_text;d.appendChild(t);
    var s=document.createElement('div');s.textContent='to '+(r.drop_text||'nearest hospital');d.appendChild(s);
    if(r.dist_km!=null){var e=document.createElement('div');e.style.color='#1b8f6a';e.style.fontWeight='600';e.textContent=r.dist_km.toFixed(1)+' km from you, about '+r.eta_min+' min';d.appendChild(e)}
    if(r.nearest){var n=document.createElement('div');n.style.color='#d62839';n.style.fontWeight='600';n.textContent='You are the nearest ambulance for this patient';d.appendChild(n)}
    var b=document.createElement('button');b.textContent='Accept ride';b.onclick=function(){accept(r)};d.appendChild(b);$('list').appendChild(d);
  });
}
async function accept(r){
  var res=await fetch('/api/rides/'+r.id+'/accept',{method:'POST',headers:H});
  if(!res.ok){alert((await res.json()).error);return loadOpen()}
  rideId=r.id;cur=r;$('active').hidden=false;$('aT').textContent='Pickup: '+r.pickup_text;$('aS').textContent='Ask the patient for the 4-digit OTP';$('list').innerHTML='';
    pat=[+r.pickup_lat,+r.pickup_lng];initMap();upd();
  watch=navigator.geolocation.watchPosition(function(p){me=[p.coords.latitude,p.coords.longitude];upd();sendLoc(p.coords.latitude,p.coords.longitude)},
    function(){alert('Turn on location access so the patient can track you.')},{enableHighAccuracy:true});
}
$('verify').onclick=async function(){
  var res=await fetch('/api/rides/'+rideId+'/verify-otp',{method:'POST',headers:H,body:JSON.stringify({otp:$('otp').value})});
  if(!res.ok)return alert((await res.json()).error);
  started=true;$('verify').hidden=$('otp').hidden=true;$('done').hidden=false;$('aS').textContent='Trip started';
};
$('done').onclick=async function(){await fetch('/api/rides/'+rideId+'/complete',{method:'POST',headers:H});navigator.geolocation.clearWatch(watch);location.reload()};
$('online').onchange=function(e){fetch('/api/driver/online',{method:'POST',headers:H,body:JSON.stringify({online:e.target.checked})})};
var map=null,pmk=null,dmk=null,ln=null,me=null,pat=null,srvEta=null;
function initMap(){
  if(!map){
    map=L.map('dmap').setView(pat,14);
    L.tileLayer('https://{s}.tile.openstreetmap.org/{z}/{x}/{y}.png',{attribution:'&copy; OpenStreetMap'}).addTo(map);
    pmk=L.circleMarker(pat,{color:'#d62839'}).addTo(map).bindPopup('Patient');
  }
  setTimeout(function(){map.invalidateSize()},200);
}
function kmd(a,b){var R=6371,x=(b[0]-a[0])*Math.PI/180,y=(b[1]-a[1])*Math.PI/180,q=Math.sin(x/2)*Math.sin(x/2)+Math.cos(a[0]*Math.PI/180)*Math.cos(b[0]*Math.PI/180)*Math.sin(y/2)*Math.sin(y/2);return 2*R*Math.asin(Math.sqrt(q))}
function upd(){
  if(!map||!pat)return;
  pmk.setLatLng(pat);
  $('nav').href='https://www.google.com/maps/dir/?api=1&destination='+pat[0]+','+pat[1]+'&travelmode=driving';
  if(!me)return;
  if(!dmk)dmk=L.marker(me).addTo(map).bindPopup('You');else dmk.setLatLng(me);
  if(ln)map.removeLayer(ln);
  ln=L.polyline([me,pat],{color:'#d62839',dashArray:'6 8'}).addTo(map);
  map.fitBounds([me,pat],{padding:[40,40]});
  var d=kmd(me,pat);
  $('deta').textContent='Patient is '+d.toFixed(1)+' km away'+(srvEta!=null?', about '+srvEta+' min':'');
}
function sendLoc(a,b){fetch('/api/driver/location',{method:'POST',headers:H,body:JSON.stringify({ride_id:rideId,lat:a,lng:b})})}
setInterval(function(){
  if(!rideId)return;
  fetch('/api/rides/'+rideId,{headers:H}).then(function(r){return r.json()}).then(function(x){if(x.live_eta!=null)srvEta=x.live_eta;if(x.user_lat!=null){pat=[x.user_lat,x.user_lng]}upd()});
},2000);
function run(a,b){
  if(simT)clearInterval(simT);
  var i=0,n=60;
  simT=setInterval(function(){
    i++;var t=i/n;
    var la=a[0]+(b[0]-a[0])*t,lo=a[1]+(b[1]-a[1])*t;me=[la,lo];upd();sendLoc(la,lo);
    if(i>=n){clearInterval(simT);simT=null}
  },1000);
}
$('sim').onclick=function(){
  if(!cur)return;
  if(watch!==null){navigator.geolocation.clearWatch(watch);watch=null}
  var p=pat||[+cur.pickup_lat,+cur.pickup_lng];
  var d=cur.drop_lat!=null?[+cur.drop_lat,+cur.drop_lng]:[p[0]+0.03,p[1]+0.03];
  if(started)run(p,d);else run([p[0]+0.025,p[1]+0.025],p);
};
setInterval(function(){if(!rideId)loadOpen()},3000);loadOpen();
}
</script></body></html>
""";
    static final String HEATMAP = """
<!DOCTYPE html>
<html lang="en">
<head>
<meta charset="UTF-8">
<meta name="viewport" content="width=device-width, initial-scale=1.0">
<title>MediTech | Demand map</title>
<link rel="preconnect" href="https://fonts.googleapis.com">
<link rel="preconnect" href="https://fonts.gstatic.com" crossorigin>
<link href="https://fonts.googleapis.com/css2?family=Bricolage+Grotesque:wght@600;800&family=Public+Sans:wght@400;500;600&display=swap" rel="stylesheet">
<link rel="stylesheet" href="https://cdnjs.cloudflare.com/ajax/libs/leaflet/1.9.4/leaflet.css">
<link rel="stylesheet" href="style.css">
<style>
#hm{height:62vh;min-height:360px;border-radius:14px;border:1px solid var(--line)}
.dgrid{display:grid;grid-template-columns:2fr 1fr;gap:24px;margin-top:24px}
.panel{background:var(--card);border:1px solid var(--line);border-radius:14px;padding:18px}
.panel h3{font-size:18px;margin:18px 0 8px}
.k{display:flex;justify-content:space-between;align-items:baseline;border-bottom:1px solid var(--line);padding:8px 0}
.k strong{font:800 24px "Bricolage Grotesque",sans-serif}
#hot{padding-left:20px;display:grid;gap:4px;font-size:15px}
#advice{margin-top:10px;font-weight:600}
.bars{display:flex;align-items:flex-end;gap:3px;height:110px}
.bars i{flex:1;background:#8da0b3;border-radius:2px 2px 0 0;min-height:2px}
.bars i.peak{background:var(--red)}
.axis{display:flex;justify-content:space-between;color:var(--muted);font-size:12px;margin-top:4px}
.note{margin-top:14px;color:var(--muted);font-size:13px}
.legend{display:flex;align-items:center;gap:8px;margin-top:10px;color:var(--muted);font-size:14px}
.legend i{display:block;width:120px;height:10px;border-radius:5px;background:linear-gradient(90deg,hsl(55,92%,48%),hsl(0,92%,48%))}
@media (max-width:900px){.dgrid{grid-template-columns:1fr}}
</style>
</head>
<body>
<header class="top">
  <div class="wrap">
    <a class="brand" href="/"><i>+</i>MediTech</a>
    <div class="acts"><a class="btn line" href="/">Book an ambulance</a></div>
  </div>
</header>

<main class="wrap" style="padding:32px 0 56px">
  <h1 style="font-size:clamp(30px,4vw,46px);font-weight:800">Where ambulances are needed</h1>
  <p style="margin-top:10px;color:var(--muted);max-width:60ch">Each colored patch is a pickup area. Red means more bookings. Use it to decide where ambulances should wait.</p>

  <div class="dgrid">
    <div>
      <div id="hm"></div>
      <div class="legend"><span>Fewer bookings</span><i></i><span>More bookings</span></div>
      <label style="margin-top:10px"><input type="checkbox" id="showFleet" checked style="width:auto"> Show ambulances (green is online, grey is offline)</label>
    </div>
    <aside class="panel">
      <div class="k"><span>Bookings</span><strong id="total">0</strong></div>
      <div class="k"><span>Busiest hour</span><strong id="busy">-</strong></div>
      <h3>Top pickup areas</h3>
      <ol id="hot"></ol>
      <p id="advice"></p>
      <h3>Bookings by hour</h3>
      <div class="bars" id="bars"></div>
      <div class="axis"><span>00</span><span>06</span><span>12</span><span>18</span><span>23</span></div>
      <p class="note">Includes sample past bookings (named "Sample ride near ...") so the map is not empty. New bookings appear here automatically.</p>
    </aside>
  </div>
</main>

<script src="https://cdnjs.cloudflare.com/ajax/libs/leaflet/1.9.4/leaflet.js"></script>
<script>
var $ = function (id) { return document.getElementById(id); };
var map = L.map('hm').setView([19.22, 73.11], 11);
L.tileLayer('https://{s}.tile.openstreetmap.org/{z}/{x}/{y}.png', { attribution: '&copy; OpenStreetMap' }).addTo(map);
var demandLayer = L.layerGroup().addTo(map), fleetLayer = L.layerGroup().addTo(map);
var last = null, fitted = false, names = {}, naming = false;

function heat(t) { return 'hsl(' + Math.round(55 * (1 - t)) + ',92%,48%)'; }
function pad(n) { return (n < 10 ? '0' : '') + n; }
function key(b) { return b.la + ',' + b.ln; }
function coords(b) { return b.la.toFixed(3) + ', ' + b.ln.toFixed(3); }

function drawFleet() {
  fleetLayer.clearLayers();
  if (!$('showFleet').checked || !last) return;
  last.fleet.forEach(function (f) {
    L.circleMarker([f.lat, f.lng], { radius: 4, color: '#12202f', weight: 1, fillColor: f.is_online ? '#1b8f6a' : '#9aa5b1', fillOpacity: 0.9 }).addTo(fleetLayer);
  });
}
$('showFleet').onchange = drawFleet;

function bars(d) {
  var box = $('bars'), max = 1;
  box.textContent = '';
  d.hours.forEach(function (h) { if (h > max) max = h; });
  d.hours.forEach(function (h, i) {
    var el = document.createElement('i');
    el.style.height = Math.max(2, Math.round(100 * h / max)) + '%';
    el.title = pad(i) + ':00 - ' + h + ' bookings';
    if (i === d.busy_hour) el.className = 'peak';
    box.appendChild(el);
  });
}

function renderHot() {
  var ol = $('hot');
  ol.textContent = '';
  last.bins.slice(0, 5).forEach(function (b) {
    var li = document.createElement('li');
    li.textContent = (names[key(b)] || coords(b)) + ': ' + b.n + (b.n === 1 ? ' booking' : ' bookings');
    ol.appendChild(li);
  });
  var first = last.bins[0];
  $('advice').textContent = first
    ? 'Suggested waiting point: ' + (names[key(first)] || coords(first)) + '. Keep an ambulance here from ' + pad(last.busy_hour) + ':00 to ' + pad((last.busy_hour + 1) % 24) + ':00.'
    : 'No bookings yet.';
}

function fetchName(b) {
  return fetch('https://nominatim.openstreetmap.org/reverse?format=json&zoom=16&lat=' + b.la + '&lon=' + b.ln)
    .then(function (r) { return r.json(); })
    .then(function (j) {
      var a = j.address || {};
      var n = a.suburb || a.neighbourhood || a.city_district || a.village || a.town || a.city || (j.display_name || '').split(',')[0];
      if (n) names[key(b)] = n;
    });
}
async function resolveNames() {
  if (naming) return;
  naming = true;
  var top = last.bins.slice(0, 5);
  for (var i = 0; i < top.length; i++) {
    if (names[key(top[i])]) continue;
    try { await fetchName(top[i]); renderHot(); } catch (e) { }
    await new Promise(function (r) { setTimeout(r, 1100); });
  }
  naming = false;
}

function draw(d) {
  last = d;
  demandLayer.clearLayers();
  var max = 1, pts = [];
  d.bins.forEach(function (b) { if (b.n > max) max = b.n; });
  d.bins.forEach(function (b) {
    var t = b.n / max;
    L.circle([b.la, b.ln], { radius: 650, stroke: false, fillColor: heat(t), fillOpacity: 0.3 + 0.45 * t })
      .bindPopup(b.n + ' booking' + (b.n === 1 ? '' : 's') + ' here').addTo(demandLayer);
    pts.push([b.la, b.ln]);
  });
  if (pts.length && !fitted) { map.fitBounds(pts, { padding: [40, 40], maxZoom: 13 }); fitted = true; }
  drawFleet();
  $('total').textContent = d.total;
  $('busy').textContent = pad(d.busy_hour) + ':00';
  bars(d);
  renderHot();
  resolveNames();
}

function load() {
  fetch('/api/demand').then(function (r) { return r.json(); }).then(function (d) { if (!d.error) draw(d); }).catch(function () { });
}
load();
setInterval(load, 15000);
</script>
</body>
</html>
""";

}
