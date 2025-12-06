// file: src/main/java/com/sap/hackaton2025/StrategyVerySimple.java
package com.sap.hackaton2025;

import com.fasterxml.jackson.annotation.JsonInclude;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.*;

import java.util.*;

/**
 * Strategie simplă dar mai „accurate”:
 * - indexare pe ore absolute
 * - folosește capacitatea dacă e prezentă
 * - forecast pe următoarele N ore -> țintă de stoc la HUB
 * - cumperi doar la HUB exact cât lipsește până la țintă
 */
public final class StrategyVerySimple {
    private static final ObjectMapper OM = new ObjectMapper()
            .setSerializationInclusion(JsonInclude.Include.NON_NULL);

    // tunables
    private static final int WINDOW_HOURS = 6;     // câte ore în viitor forecast
    private static final double SAFETY_ALPHA = 1.10; // 10% buffer peste forecast

    private StrategyVerySimple() {}

    public static String build(int day, int hour, String prevJson, String hubName) {
        ObjectNode root = JsonNodeFactory.instance.objectNode();
        root.put("day", day);
        root.put("hour", hour);

        if (prevJson == null || prevJson.isBlank()) {
            root.set("flightLoads", JsonNodeFactory.instance.arrayNode());
            root.set("kitPurchasingOrders", perClass(0,0,0,0));
            return toJson(root);
        }

        final JsonNode prev;
        try { prev = OM.readTree(prevJson); }
        catch (Exception e) {
            root.set("flightLoads", JsonNodeFactory.instance.arrayNode());
            root.set("kitPurchasingOrders", perClass(0,0,0,0));
            return toJson(root);
        }

        final int nowAbs = abs(day, hour);
        final int endAbs = nowAbs + WINDOW_HOURS;

        // 1) extrage stocurile curente per aeroport
        Map<String, PerClass> stock = extractStocks(prev, hubName);

        // 2) extrage plecările din ora curentă (SCHEDULED/CHECKED_IN)
        List<Flight> depsNow = extractDeparturesAt(prev, day, hour);

        // 3) forecast pe următoarele WINDOW_HOURS pentru ținta HUB
        Map<String, PerClass> forecastNext = forecastDepartures(prev, nowAbs + 1, endAbs);

        // 4) încărcări: min(pasageri, capacitate, stoc)
        ArrayNode flightLoads = JsonNodeFactory.instance.arrayNode();
        for (Flight f : depsNow) {
            PerClass s = stock.getOrDefault(f.origin, new PerClass());
            int needF  = clampPositive(Math.min(f.pass.first,   f.cap.first));
            int needB  = clampPositive(Math.min(f.pass.business,f.cap.business));
            int needPE = clampPositive(Math.min(f.pass.premiumEconomy, f.cap.premiumEconomy));
            int needE  = clampPositive(Math.min(f.pass.economy, f.cap.economy));

            int lf = Math.min(needF,  s.first);
            int lb = Math.min(needB,  s.business);
            int lp = Math.min(needPE, s.premiumEconomy);
            int le = Math.min(needE,  s.economy);

            // scădem din stocul aeroportului de origine
            s.first -= lf; s.business -= lb; s.premiumEconomy -= lp; s.economy -= le;
            stock.put(f.origin, s);

            ObjectNode load = JsonNodeFactory.instance.objectNode();
            load.put("flightId", f.flightId);
            ObjectNode kits = load.putObject("loadedKits");
            kits.put("first", lf).put("business", lb).put("premiumEconomy", lp).put("economy", le);
            flightLoads.add(load);
        }

        // 5) calcul țintă HUB pe baza forecast-ului (sumă clasă cu clasă) + buffer
        PerClass hubForecast = forecastNext.getOrDefault(hubName, new PerClass());
        PerClass hubNow      = stock.getOrDefault(hubName, new PerClass());
        PerClass hubTarget   = hubForecast.scale(SAFETY_ALPHA).ceil();

        // ce cumpărăm ACUM la HUB ca să ajungem la țintă
        int buyF  = Math.max(0, hubTarget.first          - hubNow.first);
        int buyB  = Math.max(0, hubTarget.business       - hubNow.business);
        int buyPE = Math.max(0, hubTarget.premiumEconomy - hubNow.premiumEconomy);
        int buyE  = Math.max(0, hubTarget.economy        - hubNow.economy);

        root.set("flightLoads", flightLoads);
        root.set("kitPurchasingOrders", perClass(buyF, buyB, buyPE, buyE));
        return toJson(root);
    }

    /* ===================== helpers ===================== */

    private static int abs(int day, int hour) { return day * 24 + hour; }

    // Plecări în „ora curentă” după eventType SCHEDULED/CHECKED_IN, ignoră CANCELLED.
    private static List<Flight> extractDeparturesAt(JsonNode prev, int day, int hour) {
        List<Flight> out = new ArrayList<>();
        JsonNode fu = prev.get("flightUpdates");
        if (fu == null || !fu.isArray()) return out;

        for (JsonNode it : fu) {
            String evt = text(it, "eventType", "");
            if (!evt.equalsIgnoreCase("SCHEDULED") && !evt.equalsIgnoreCase("CHECKED_IN")) continue;

            Integer d = firstNonNullInt(it, "day", "departureDay", "depDay");
            Integer h = firstNonNullInt(it, "hour", "departureHour", "depHour");
            if (d == null || h == null || d != day || h != hour) continue;

            if ("CANCELLED".equalsIgnoreCase(text(it,"status",""))) continue;

            String fid = text(it, "flightId", null);
            String origin = text(it, "origin", text(it, "from", text(it, "airportFrom", null)));
            if (fid == null || origin == null) continue;

            PerClass pass = new PerClass(
                    nz(num(it,"passengersFirst")),
                    nz(num(it,"passengersBusiness")),
                    nz(num(it,"passengersPremiumEconomy")),
                    nz(num(it,"passengersEconomy"))
            );

            // încearcă să citești capacitățile, altfel cade pe pasageri
            PerClass cap = new PerClass(
                    nz(num(it,"capacityFirst", "firstCapacity")),
                    nz(num(it,"capacityBusiness","businessCapacity")),
                    nz(num(it,"capacityPremiumEconomy","premiumEconomyCapacity")),
                    nz(num(it,"capacityEconomy","economyCapacity"))
            ).fallbackTo(pass);

            out.add(new Flight(fid, origin, pass, cap));
        }
        return out;
    }

    // Forecast: agregă cererea pe [startAbs, endAbs] (exclusiv end), per aeroport de origine.
    private static Map<String, PerClass> forecastDepartures(JsonNode prev, int startAbs, int endAbs) {
        Map<String, PerClass> out = new HashMap<>();
        JsonNode fu = prev.get("flightUpdates");
        if (fu == null || !fu.isArray()) return out;

        for (JsonNode it : fu) {
            String evt = text(it, "eventType", "");
            if (!evt.equalsIgnoreCase("SCHEDULED") && !evt.equalsIgnoreCase("CHECKED_IN")) continue;

            Integer d = firstNonNullInt(it, "day","departureDay","depDay");
            Integer h = firstNonNullInt(it, "hour","departureHour","depHour");
            if (d == null || h == null) continue;
            int a = abs(d, h);
            if (a < startAbs || a >= endAbs) continue;

            String origin = text(it, "origin", text(it, "from", text(it, "airportFrom", null)));
            if (origin == null) continue;

            PerClass need = new PerClass(
                    nz(num(it,"passengersFirst")),
                    nz(num(it,"passengersBusiness")),
                    nz(num(it,"passengersPremiumEconomy")),
                    nz(num(it,"passengersEconomy"))
            );

            out.merge(origin, need, PerClass::plus);
        }
        return out;
    }

    // Stocuri curente. Dacă lipsesc complet, dăm HUB un stoc mare ca fallback (jocul să „meargă”).
    private static Map<String, PerClass> extractStocks(JsonNode prev, String hubName) {
        Map<String, PerClass> out = new HashMap<>();
        JsonNode inv = prev.get("kitInventories");
        if (inv != null && inv.isArray()) {
            for (JsonNode it : inv) {
                String airport = text(it,"airport", text(it,"code", text(it,"name", null)));
                if (airport == null) continue;
                JsonNode per = it.get("perClass");
                PerClass pc;
                if (per != null && per.isObject()) {
                    pc = new PerClass(
                            nz(num(per,"first")),
                            nz(num(per,"business")),
                            nz(num(per,"premiumEconomy")),
                            nz(num(per,"economy"))
                    );
                } else {
                    pc = new PerClass(
                            nz(num(it,"first")),
                            nz(num(it,"business")),
                            nz(num(it,"premiumEconomy")),
                            nz(num(it,"economy"))
                    );
                }
                out.put(airport, pc);
            }
        }
        if (out.isEmpty()) {
            out.put(hubName, new PerClass(1_000_000, 1_000_000, 1_000_000, 1_000_000));
        }
        return out;
    }

    /* ========== tiny JSON utils ========== */

    private static String toJson(JsonNode n) {
        try { return OM.writeValueAsString(n); } catch (Exception e) { throw new RuntimeException(e); }
    }
    private static ObjectNode perClass(int f, int b, int pe, int e) {
        ObjectNode n = JsonNodeFactory.instance.objectNode();
        n.put("first", f).put("business", b).put("premiumEconomy", pe).put("economy", e);
        return n;
    }
    private static String text(JsonNode n, String k, String def){
        JsonNode v = n==null?null:n.get(k);
        return (v!=null && v.isTextual()) ? v.asText() : def;
    }
    private static Integer num(JsonNode n, String... keys){
        for (String k : keys) {
            JsonNode v = n==null?null:n.get(k);
            if (v==null) continue;
            if (v.isNumber()) return v.asInt();
            try { return Integer.parseInt(v.asText().trim()); } catch(Exception ignored){}
        }
        return null;
    }
    private static Integer firstNonNullInt(JsonNode n, String... keys){
        for (String k : keys) {
            Integer v = num(n, k);
            if (v != null) return v;
        }
        return null;
    }
    private static int nz(Integer x){ return x==null?0:x; }
    private static int clampPositive(int x){ return Math.max(0, x); }

    /* ========== tiny structs ========== */
    private static final class PerClass {
        int first, business, premiumEconomy, economy;
        PerClass(){ this(0,0,0,0); }
        PerClass(int f,int b,int pe,int e){ first=f; business=b; premiumEconomy=pe; economy=e; }

        PerClass plus(PerClass o){ return new PerClass(first+o.first, business+o.business, premiumEconomy+o.premiumEconomy, economy+o.economy); }
        PerClass scale(double a){ return new PerClass((int)Math.ceil(first*a), (int)Math.ceil(business*a), (int)Math.ceil(premiumEconomy*a), (int)Math.ceil(economy*a)); }
        PerClass ceil(){ return new PerClass(first, business, premiumEconomy, economy); }
        PerClass fallbackTo(PerClass fallback){
            return new PerClass(
                    first>0?first:fallback.first,
                    business>0?business:fallback.business,
                    premiumEconomy>0?premiumEconomy:fallback.premiumEconomy,
                    economy>0?economy:fallback.economy
            );
        }
        @Override public String toString(){ return "F:%d J:%d W:%d Y:%d".formatted(first,business,premiumEconomy,economy); }
    }
    private record Flight(String flightId, String origin, PerClass pass, PerClass cap) {}
}
