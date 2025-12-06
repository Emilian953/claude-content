// file: src/main/java/com/sap/hackaton2025/StrategySimple.java
package com.sap.hackaton2025;

import com.fasterxml.jackson.annotation.JsonInclude;
import com.fasterxml.jackson.databind.*;
import com.fasterxml.jackson.databind.node.*;

import java.util.*;

/**
 * Strategia "exact demand, capped by origin stock" + "purchase at HUB1 equal to HUB consumption this hour".
 * Versiune robustă: scanează profund JSON-ul anterior ca să găsească inventarele chiar și când sunt nested/sub alte chei.
 */
public final class StrategySimple {
    private static final ObjectMapper OM = new ObjectMapper()
            .setSerializationInclusion(JsonInclude.Include.NON_NULL);

    private StrategySimple() {}

    public static String build(int day, int hour, String prevJson, String hubName) {
        ObjectNode root = JsonNodeFactory.instance.objectNode();
        root.put("day", day);
        root.put("hour", hour);

        if (prevJson == null || prevJson.isBlank()) {
            root.set("flightLoads", JsonNodeFactory.instance.arrayNode());
            root.set("kitPurchasingOrders", perClass((int) (Math.random() * 100),(int) (Math.random() * 100),(int) (Math.random() * 120),(int) (Math.random() * 150)));
            System.out.println("[STRAT] prev=∅ -> loads=0, purchases=0");
            return toJson(root);
        }

        JsonNode prev;
        try { prev = OM.readTree(prevJson); }
        catch (Exception e) {
            root.set("flightLoads", JsonNodeFactory.instance.arrayNode());
            root.set("kitPurchasingOrders", perClass((int) (Math.random() * 100),(int) (Math.random() * 100),(int) (Math.random() * 120),(int) (Math.random() * 150)));
            System.out.println("[STRAT] prev parse error -> loads=0, purchases=0");
            return toJson(root);
        }

        Map<String, PerClass> stock = extractStocksDeep(prev);
        List<Flight> deps = extractDeparturesDeep(prev, day, hour);

        if (stock.isEmpty()) {
            System.out.println("[STRAT][WARN] No inventories found in previous response. Top-level keys: " + topKeys(prev));
        }
        System.out.println("[STRAT] day=" + day + " hour=" + hour + " inventories=" + stock.size() + " departures=" + deps.size());

        ArrayNode flightLoads = JsonNodeFactory.instance.arrayNode();
        PerClass consumedAtHub = new PerClass();

        for (Flight f : deps) {
            PerClass s = stock.getOrDefault(f.origin, new PerClass());

            int lf = min3(f.pass.first,  f.cap.first,  s.first);
            int lb = min3(f.pass.business, f.cap.business, s.business);
            int lp = min3(f.pass.premiumEconomy, f.cap.premiumEconomy, s.premiumEconomy);
            int le = min3(f.pass.economy, f.cap.economy, s.economy);

            s.first -= lf; s.business -= lb; s.premiumEconomy -= lp; s.economy -= le;
            stock.put(f.origin, s);

            if (hubName.equalsIgnoreCase(f.origin)) {
                consumedAtHub.first          += lf;
                consumedAtHub.business       += lb;
                consumedAtHub.premiumEconomy += lp;
                consumedAtHub.economy        += le;
            }

            ObjectNode load = JsonNodeFactory.instance.objectNode();
            load.put("flightId", f.flightId);
            ObjectNode kits = load.putObject("loadedKits");
            kits.put("first", lf).put("business", lb).put("premiumEconomy", lp).put("economy", le);
            flightLoads.add(load);
        }

        root.set("flightLoads", flightLoads);
        root.set("kitPurchasingOrders", perClass(
                consumedAtHub.first, consumedAtHub.business, consumedAtHub.premiumEconomy, consumedAtHub.economy));

        return toJson(root);
    }

    // ================= helpers =================
    private static String toJson(JsonNode n) {
        try { return OM.writeValueAsString(n); } catch (Exception e) { throw new RuntimeException(e); }
    }
    private static ObjectNode perClass(int f, int b, int pe, int e) {
        ObjectNode n = JsonNodeFactory.instance.objectNode();
        n.put("first", f).put("business", b).put("premiumEconomy", pe).put("economy", e);
        return n;
    }
    private static int min3(int a,int b,int c){ return Math.max(0, Math.min(a, Math.min(b,c))); }
    private static String topKeys(JsonNode n){
        if (!n.isObject()) return "-";
        List<String> ks = new ArrayList<>();
        n.fieldNames().forEachRemaining(ks::add); return ks.toString();
    }

    // ---------- Deep inventory extraction ----------
    private static Map<String, PerClass> extractStocksDeep(JsonNode root){
        Map<String, PerClass> out = new HashMap<>();
        // 1) căutare rapidă în colecții uzuale
        for (String key : List.of("kitInventories","inventories","stocks","kitInventory")) {
            JsonNode arr = root.get(key);
            if (arr != null && arr.isArray()) {
                mergeInventoriesFromArray(out, arr);
            }
        }
        if (!out.isEmpty()) return out;

        // 2) scanare profundă: trecem prin TOTE arrays din rădăcină în jos
        Deque<JsonNode> stack = new ArrayDeque<>();
        stack.push(root);
        while (!stack.isEmpty()) {
            JsonNode cur = stack.pop();
            if (cur.isArray()) {
                mergeInventoriesFromArray(out, cur);
            } else if (cur.isObject()) {
                cur.elements().forEachRemaining(stack::push);
            }
        }
        return out;
    }

    private static void mergeInventoriesFromArray(Map<String, PerClass> out, JsonNode arr){
        for (JsonNode it : arr) {
            // Heuristic: un inventar are un "airport" (string sau obiect cu "code") și 4 câmpuri per clasă
            String airport = findAirportCode(it);
            if (airport == null) continue;
            PerClass pc = findPerClass(it);
            if (pc == null) continue;
            out.merge(airport, pc, (a,b)->new PerClass(a.first+b.first, a.business+b.business, a.premiumEconomy+b.premiumEconomy, a.economy+b.economy));
        }
    }

    private static String findAirportCode(JsonNode n){
        // posibil direct
        for (String k : List.of("airport","airportCode","code","name")) {
            JsonNode v = n.get(k);
            if (v != null && v.isTextual() && v.asText().length() <= 8) return v.asText();
        }
        // posibil nested sub "airport"/"location"
        for (String k : List.of("airport","location")) {
            JsonNode v = n.get(k);
            if (v != null && v.isObject()) {
                for (String k2 : List.of("code","airportCode","name")) {
                    JsonNode c = v.get(k2);
                    if (c != null && c.isTextual() && c.asText().length() <= 8) return c.asText();
                }
            }
        }
        return null;
    }

    private static PerClass findPerClass(JsonNode n){
        // nested container chei comune: perClass, amounts, kits, available, stock
        for (String container : List.of("perClass","amounts","kits","available","stock")) {
            JsonNode c = n.get(container);
            if (c != null && c.isObject()) {
                PerClass pc = readClassFields(c);
                if (pc != null) return pc;
            }
        }
        // direct pe obiect
        PerClass pc = readClassFields(n);
        if (pc != null) return pc;

        return null;
    }

    private static PerClass readClassFields(JsonNode n){
        Integer f = num(n,"first");
        Integer b = num(n,"business");
        Integer pe= num(n,"premiumEconomy");
        Integer e = num(n,"economy");
        if (f==null && b==null && pe==null && e==null) return null;
        PerClass pc = new PerClass();
        pc.first = nz(f); pc.business = nz(b); pc.premiumEconomy = nz(pe); pc.economy = nz(e);
        return pc;
    }

    // ---------- Deep departures extraction ----------
    private static List<Flight> extractDeparturesDeep(JsonNode root, int day, int hour){
        List<Flight> out = new ArrayList<>();

        // 1) colecții uzuale
        for (String k : List.of("flightEvents","flights","schedule","events")) {
            JsonNode n = root.get(k);
            if (n != null && n.isArray()) collectFlights(out, (ArrayNode)n, day, hour);
        }
        if (!out.isEmpty()) return out;

        // 2) scanare profundă în toate arrays
        Deque<JsonNode> stack = new ArrayDeque<>();
        stack.push(root);
        while (!stack.isEmpty()) {
            JsonNode cur = stack.pop();
            if (cur.isArray()) {
                collectFlights(out, (ArrayNode) cur, day, hour);
            } else if (cur.isObject()) {
                cur.elements().forEachRemaining(stack::push);
            }
        }
        return out;
    }

    private static void collectFlights(List<Flight> out, ArrayNode arr, int day, int hour){
        for (JsonNode it : arr) {
            String fid = text(it,"flightId", null);
            if (fid == null || fid.isBlank()) continue;

            Integer d = num(it,"day"), h = num(it,"hour");
            if (d != null && h != null && (d != day || h != hour)) continue;

            String origin = text(it,"origin", text(it,"from", text(it,"airportFrom", null)));
            if (origin == null) continue;

            PerClass pass = new PerClass();
            JsonNode p = it.get("passengers");
            if (p != null && p.isObject()) {
                pass.first = nz(num(p,"first")); pass.business = nz(num(p,"business"));
                pass.premiumEconomy = nz(num(p,"premiumEconomy")); pass.economy = nz(num(p,"economy"));
            } else {
                pass.first = nz(num(it,"passengersFirst")); pass.business = nz(num(it,"passengersBusiness"));
                pass.premiumEconomy = nz(num(it,"passengersPremiumEconomy")); pass.economy = nz(num(it,"passengersEconomy"));
            }

            PerClass cap = new PerClass();
            JsonNode c = it.get("capacity");
            if (c != null && c.isObject()) {
                cap.first = nz(num(c,"first")); cap.business = nz(num(c,"business"));
                cap.premiumEconomy = nz(num(c,"premiumEconomy")); cap.economy = nz(num(c,"economy"));
            } else {
                cap.first = nz(num(it,"capacityFirst")); cap.business = nz(num(it,"capacityBusiness"));
                cap.premiumEconomy = nz(num(it,"capacityPremiumEconomy")); cap.economy = nz(num(it,"capacityEconomy"));
            }

            out.add(new Flight(fid, origin, pass, cap));
        }
    }

    // ---------- tiny JSON helpers ----------
    private static String text(JsonNode n, String k, String def){
        JsonNode v = n==null?null:n.get(k);
        return (v!=null && v.isTextual()) ? v.asText() : def;
    }
    private static Integer num(JsonNode n, String k){
        JsonNode v = n==null?null:n.get(k);
        if (v==null) return null;
        if (v.isNumber()) return v.asInt();
        try { return Integer.parseInt(v.asText().trim()); } catch(Exception e){ return null; }
    }
    private static int nz(Integer x){ return x==null?0:x; }

    // ---------- small structs ----------
    private static final class PerClass {
        int first, business, premiumEconomy, economy;
        PerClass() {} // necesar pentru init implicit + Jackson-like usage
        PerClass(int first, int business, int premiumEconomy, int economy) { // necesar pentru merge/sume
            this.first = first;
            this.business = business;
            this.premiumEconomy = premiumEconomy;
            this.economy = economy;
        }
    }
    private record Flight(String flightId, String origin, PerClass pass, PerClass cap) {}
}
