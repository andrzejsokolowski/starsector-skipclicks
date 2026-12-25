package skipclicks.rulecmd;

import java.util.ArrayList;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.TreeMap;
import java.util.TreeSet;

import org.apache.log4j.Logger;

import com.fs.starfarer.api.Global;
import com.fs.starfarer.api.campaign.CargoAPI;
import com.fs.starfarer.api.campaign.CargoAPI.CargoItemType;
import com.fs.starfarer.api.campaign.CargoStackAPI;
import com.fs.starfarer.api.campaign.LocationAPI;
import com.fs.starfarer.api.campaign.SectorEntityToken;
import com.fs.starfarer.api.campaign.SpecialItemData;

/**
 * The audit log: one line per action in starsector.log, "SkipClicks: [tag] details", so a session can be checked
 * afterwards. Tags:
 *   loaded, survey blockers, fast survey, story handover, ruins, skip explore, skip assess, skip accident,
 *   skip find continue, skip defenders continue, pods, refused,
 *   merge, merge accident, merge item, merge xp, merge field removed, merge check, merge undone, MISMATCH,
 *   pursuit, battle loot (the after-battle helper; its stops are "refused" lines: "pursuit ...", "battle loot ...").
 * INFO = an action or a refusal; WARN = an unexpected situation handled by falling back to the game's own screens;
 * ERROR = an exception (with its stack) or a MISMATCH.
 *
 * Also the cargo helpers the merge's conservation check uses: a cargo as {item key: quantity}.
 */
public final class Audit {

    static final String PREFIX = "SkipClicks: ";
    static final String MISMATCH = "MISMATCH";

    private static final Logger log = Global.getLogger(Audit.class);

    private Audit() {}

    public static void info(String tag, String message) {
        log.info(line(tag, message));
    }

    static void warn(String tag, String message) {
        log.warn(line(tag, message));
    }

    static void warn(String tag, String message, Throwable t) {
        log.warn(line(tag, message), t);
    }

    public static void error(String tag, String message, Throwable t) {
        log.error(line(tag, message), t);
    }

    static void mismatch(String message) {
        log.error(line(MISMATCH, message));
    }

    static String line(String tag, String message) {
        return PREFIX + "[" + tag + "] " + message;
    }

    /** "Derelict Probe [derelict_probe_12] in Corvus Star System", never throws. */
    static String name(SectorEntityToken entity) {
        if (entity == null) return "(no target)";
        StringBuilder b = new StringBuilder();
        try {
            b.append(entity.getName());
            String id = entity.getId();
            if (id != null) b.append(" [").append(id).append("]");
            LocationAPI loc = entity.getContainingLocation();
            if (loc != null && loc.getName() != null) b.append(" in ").append(loc.getName());
        } catch (Throwable t) {
            if (b.length() == 0) b.append(String.valueOf(entity));
        }
        return b.toString();
    }

    // ---------------------------------------------------------------- cargo as {item: quantity}

    /** Every stack of the cargo, keyed "metals", "weapon:hil", "wing:talon_wing", "special:pristine_nanoforge/x". */
    static Map<String, Float> contents(CargoAPI cargo) {
        Map<String, Float> m = new TreeMap<>();
        if (cargo == null) return m;
        for (CargoStackAPI stack : cargo.getStacksCopy()) {
            float size = stack.getSize();
            if (size == 0f) continue;
            String key = key(stack);
            Float was = m.get(key);
            m.put(key, was == null ? size : was + size);
        }
        return m;
    }

    static String key(CargoStackAPI stack) {
        CargoItemType type = stack.getType();
        Object data = stack.getData();
        if (type == null || type == CargoItemType.RESOURCES) {
            String id = stack.getCommodityId();
            return id != null ? id : String.valueOf(data);
        }
        if (type == CargoItemType.SPECIAL) {
            SpecialItemData special = stack.getSpecialDataIfSpecial();
            if (special != null) return "special:" + special.getId() + (special.getData() == null ? "" : "/" + special.getData());
        }
        if (type == CargoItemType.WEAPONS) return "weapon:" + data;
        if (type == CargoItemType.FIGHTER_CHIP) return "wing:" + data;
        return type.name().toLowerCase() + ":" + data;
    }

    static Map<String, Float> plus(Map<String, Float> a, Map<String, Float> b) {
        Map<String, Float> m = new TreeMap<>(a);
        for (Map.Entry<String, Float> e : b.entrySet()) {
            Float was = m.get(e.getKey());
            m.put(e.getKey(), was == null ? e.getValue() : was + e.getValue());
        }
        return clean(m);
    }

    static Map<String, Float> minus(Map<String, Float> a, Map<String, Float> b) {
        Map<String, Float> m = new TreeMap<>(a);
        for (Map.Entry<String, Float> e : b.entrySet()) {
            Float was = m.get(e.getKey());
            m.put(e.getKey(), (was == null ? 0f : was) - e.getValue());
        }
        return clean(m);
    }

    private static Map<String, Float> clean(Map<String, Float> m) {
        Map<String, Float> out = new TreeMap<>();
        for (Map.Entry<String, Float> e : m.entrySet()) {
            if (Math.abs(e.getValue()) > 0.001f) out.put(e.getKey(), e.getValue());
        }
        return out;
    }

    /** True when both hold the same quantity of every item (0.001 tolerance). */
    static boolean same(Map<String, Float> a, Map<String, Float> b) {
        return minus(a, b).isEmpty();
    }

    /**
     * Conservation check after CargoAPI.addAll(loot). Vanilla salvage occasionally generates fractional
     * commodity stacks (e.g. 112.50 IndEvo_parts or 23.25 heavy_machinery) which CargoAPI.addAll floors to whole
     * integers (112, 23) - identical to clicking Take all. Any weapon/wing/special or difference >= 1 still fails.
     */
    static boolean sameAfterAddAll(Map<String, Float> expected, Map<String, Float> actual) {
        TreeSet<String> keys = new TreeSet<>(expected.keySet());
        keys.addAll(actual.keySet());
        for (String key : keys) {
            float e = expected.containsKey(key) ? expected.get(key) : 0f;
            float a = actual.containsKey(key) ? actual.get(key) : 0f;
            if (Math.abs(e - a) <= 0.001f) continue;
            // Fractional commodity stack floored by CargoAPI.addAll (resources have no ':' prefix in key()).
            if (key.indexOf(':') < 0 && e > a && Math.abs((float) Math.floor(e) - a) <= 0.001f) continue;
            return false;
        }
        return true;
    }

    /** The items whose quantities differ, "metals 10 vs 9". */
    static String differences(Map<String, Float> expected, Map<String, Float> actual) {
        List<String> parts = new ArrayList<>();
        TreeSet<String> keys = new TreeSet<>(expected.keySet());
        keys.addAll(actual.keySet());
        for (String key : keys) {
            float e = expected.containsKey(key) ? expected.get(key) : 0f;
            float a = actual.containsKey(key) ? actual.get(key) : 0f;
            if (Math.abs(e - a) > 0.001f) parts.add(key + " " + num(e) + " vs " + num(a));
        }
        return String.join(", ", parts);
    }

    static String describe(Map<String, Float> items) {
        if (items.isEmpty()) return "nothing";
        List<String> parts = new ArrayList<>();
        for (Map.Entry<String, Float> e : items.entrySet()) parts.add(num(e.getValue()) + " " + e.getKey());
        return String.join(", ", parts);
    }

    static String describe(CargoAPI cargo) {
        return describe(contents(cargo));
    }

    static String num(float v) {
        if (v == (long) v) return Long.toString((long) v);
        return String.format(Locale.ROOT, "%.2f", v);
    }

    /** A copy of the cargo (Global's factory), for snapshots. */
    static CargoAPI copy(CargoAPI cargo) {
        CargoAPI c = Global.getFactory().createCargo(true);
        if (cargo != null) c.addAll(cargo);
        return c;
    }
}
