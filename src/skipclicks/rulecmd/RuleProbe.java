package skipclicks.rulecmd;

import java.util.ArrayList;
import java.util.Collections;
import java.util.HashMap;
import java.util.IdentityHashMap;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;

import com.fs.starfarer.api.Global;
import com.fs.starfarer.api.campaign.InteractionDialogAPI;
import com.fs.starfarer.api.campaign.rules.MemKeys;
import com.fs.starfarer.api.campaign.rules.MemoryAPI;
import com.fs.starfarer.api.campaign.rules.RuleAPI;
import com.fs.starfarer.api.impl.campaign.RuleBasedInteractionDialogPluginImpl;
import com.fs.starfarer.api.impl.campaign.rulecmd.FireBest;

/**
 * Asks the game which rule would run, with this mod's own rules out of the way, and selects options the way a click
 * does. The "asking" flag and select() live here only.
 *
 * The game's rules engine (com.fs.starfarer.campaign.rules.Rules, 0.98a) scores a rule as the sum of its condition
 * lines (1 each, or the line's trailing "score:N"), stops at the first false condition, skips the rule whose id is
 * passed as currentRule, and picks at random between equal best scores. Conditions are evaluated again on every ask,
 * exactly as they are on every real FireBest, so a probe sees what the real pick would see (RollProbability is
 * seeded by the target, the rule id and the month, so it answers the same twice).
 *
 * A probe leaves no trace. Some conditions change memory as they are checked: Industrial Evolution's
 * archivist story (rule oldstory_onSurveyIntercept, condition "SurveyStoryReader PREP_STORY") picks a story and sets
 * $oldstory_done on the planet the first time it is asked, and answers false from then on. Fast survey asked it
 * whether a story would answer "Perform a survey", the story was used up by that question, and the real click that
 * followed opened the plain survey screen: no story, no fast survey, no going on to the ruins (13 ruins planets,
 * 2026-12-09..11). Every probe now snapshots the dialog's memories and puts back whatever the conditions changed,
 * expiry included, so the real pick sees the dialog exactly as the probe did.
 */
public final class RuleProbe {

    /** True while this mod asks the game for the best rule; its own SKC_Skip checks then answer false. */
    private static boolean asking = false;

    /** The last "put back" note logged (a menu can be probed often): logged once in a row. */
    private static String lastTraceNote = null;

    private RuleProbe() {}

    static boolean isAsking() {
        return asking;
    }

    /** Id of the rule FireBest would pick for the trigger now, without this mod's rules; null if none. */
    static String best(InteractionDialogAPI dialog, Map<String, MemoryAPI> memoryMap, String trigger) {
        RuleAPI rule = bestRule(dialog, memoryMap, trigger);
        return rule == null ? null : rule.getId();
    }

    static RuleAPI bestRule(InteractionDialogAPI dialog, Map<String, MemoryAPI> memoryMap, String trigger) {
        // The snapshot first: if it fails, nothing has changed yet (not even "asking").
        Snapshot before = Snapshot.take(memoryMap);
        boolean was = asking;
        asking = true;
        try {
            return Global.getSector().getRules().getBestMatching(null, trigger, dialog, memoryMap);
        } finally {
            asking = was;
            note(trigger, before.restore());
        }
    }

    /**
     * Every rule FireAll would apply for the trigger now (this mod's SKC_Skip checks answer false), with whatever the
     * conditions changed in memory put back.
     */
    static List<RuleAPI> allMatching(InteractionDialogAPI dialog, Map<String, MemoryAPI> memoryMap, String trigger) {
        // The snapshot first: if it fails, nothing has changed yet (not even "asking").
        Snapshot before = Snapshot.take(memoryMap);
        boolean was = asking;
        asking = true;
        try {
            return Global.getSector().getRules().getAllMatching(null, trigger, dialog, memoryMap);
        } finally {
            asking = was;
            note(trigger, before.restore());
        }
    }

    private static void note(String trigger, List<String> putBack) {
        if (putBack.isEmpty()) return;
        String line = "asking which rule answers " + trigger + ", a condition changed " + String.join(", ", putBack)
                + "; put back, so the real pick sees the same";
        if (line.equals(lastTraceNote)) return;
        lastTraceNote = line;
        Audit.info("probe", line);
    }

    /**
     * The dialog's memories (local, entity, market, faction, player, global...) as they were before a probe,
     * key by key with each key's expiry. restore() puts back every key a condition set, changed (value or expiry) or
     * unset, and unsets every key it added. The memories are small (a few hundred keys at most in a late save).
     */
    static final class Snapshot {
        private final List<MemoryAPI> memories = new ArrayList<>();
        private final List<Map<String, Object>> values = new ArrayList<>();
        private final List<Map<String, Float>> expires = new ArrayList<>();
        private final List<String> names = new ArrayList<>();

        static Snapshot take(Map<String, MemoryAPI> memoryMap) {
            Snapshot s = new Snapshot();
            if (memoryMap == null) return s;
            Set<MemoryAPI> seen = Collections.newSetFromMap(new IdentityHashMap<MemoryAPI, Boolean>());
            for (Map.Entry<String, MemoryAPI> e : memoryMap.entrySet()) {
                MemoryAPI m = e.getValue();
                if (m == null || !seen.add(m)) continue;
                Map<String, Object> v = new LinkedHashMap<>();
                Map<String, Float> x = new HashMap<>();
                for (String key : new ArrayList<>(m.getKeys())) {
                    v.put(key, m.get(key));
                    x.put(key, m.getExpire(key));
                }
                s.memories.add(m);
                s.values.add(v);
                s.expires.add(x);
                s.names.add(e.getKey());
            }
            return s;
        }

        /** Puts the memories back as they were; returns what it put back ("local $oldstory_done" ...), empty if nothing. */
        List<String> restore() {
            List<String> done = new ArrayList<>();
            for (int i = 0; i < memories.size(); i++) {
                MemoryAPI m = memories.get(i);
                Map<String, Object> v = values.get(i);
                Map<String, Float> x = expires.get(i);
                for (String key : new ArrayList<>(m.getKeys())) {
                    if (!v.containsKey(key)) {
                        m.unset(key);
                        done.add(names.get(i) + " " + key);
                    }
                }
                for (Map.Entry<String, Object> e : v.entrySet()) {
                    String key = e.getKey();
                    float expire = x.get(key);
                    if (m.contains(key) && m.get(key) == e.getValue() && m.getExpire(key) == expire) continue;
                    // set(key, value) clears the expiry; expire(key, days) gives it back (the game's Memory, 0.98a).
                    m.set(key, e.getValue());
                    if (expire >= 0f) m.expire(key, expire);
                    done.add(names.get(i) + " " + key);
                }
            }
            return done;
        }
    }

    /** Id of the DialogOptionSelected rule that would answer a click on this option; $option is put back after. */
    static String bestForOption(InteractionDialogAPI dialog, Map<String, MemoryAPI> memoryMap, String option) {
        MemoryAPI local = memoryMap.get(MemKeys.LOCAL);
        Object previous = local.get("$option");
        local.set("$option", option, 0);
        try {
            return best(dialog, memoryMap, "DialogOptionSelected");
        } finally {
            if (previous != null) local.set("$option", previous, 0);
            else local.unset("$option");
        }
    }

    /** Runs FireBest with this mod's checks answering false, so the rule that would win without the mod is applied. */
    static boolean fireBestWithout(InteractionDialogAPI dialog, Map<String, MemoryAPI> memoryMap, String trigger) {
        boolean was = asking;
        asking = true;
        try {
            return FireBest.fire(null, dialog, memoryMap, trigger);
        } finally {
            asking = was;
        }
    }

    /**
     * Selects a rules option the way RuleBasedInteractionDialogPluginImpl.optionSelected does ($option set in local
     * memory, expiring with the dialog, then FireBest DialogOptionSelected), minus the echoed option text. The old
     * options are cleared first so none of them stays clickable without a rule behind it.
     *
     * Failure paths. If this mod's own steps fail (before the click is handed to the game), the screen is put back as
     * it was (options and $option) and false is returned: the player clicks it themselves. Once FireBest runs, it is
     * the click itself: an exception from the game's or another mod's rule goes up exactly as from a real click (the
     * game has no try/catch there either, RuleBasedInteractionDialogPluginImpl.optionSelected), and the options are
     * not put back, since that rule may have run part of its script (a salvage would then be offered twice).
     */
    static boolean select(InteractionDialogAPI dialog, Map<String, MemoryAPI> memoryMap, String option) {
        List<?> saved = null;
        MemoryAPI local = null;
        Object previous = null;
        boolean cleared = false;
        try {
            saved = dialog.getOptionPanel().getSavedOptionList();
            local = memoryMap.get(MemKeys.LOCAL);
            previous = local.get("$option");
            dialog.getOptionPanel().clearOptions();
            cleared = true;
            local.set("$option", option);
            local.expire("$option", 0);
        } catch (Throwable t) {
            Audit.error("refused", "could not pick " + option + " on " + Audit.name(dialog.getInteractionTarget())
                    + "; the screen is put back as it was", t);
            putBack(dialog, local, previous, saved, cleared);
            return false;
        }
        FireBest.fire(null, dialog, memoryMap, "DialogOptionSelected");
        return true;
    }

    private static void putBack(InteractionDialogAPI dialog, MemoryAPI local, Object previous, List<?> saved, boolean cleared) {
        try {
            if (local != null) {
                if (previous != null) local.set("$option", previous, 0);
                else local.unset("$option");
            }
        } catch (Throwable t) {
            Audit.error("refused", "could not put $option back", t);
        }
        try {
            if (cleared && saved != null) dialog.getOptionPanel().restoreSavedOptions(saved);
        } catch (Throwable t) {
            Audit.error("refused", "could not put the options back", t);
            addFailsafeLeave(dialog);
        }
    }

    /** The game's own way out of a dialog left without options (RuleBasedInteractionDialogPluginImpl's failsafe). */
    static void addFailsafeLeave(InteractionDialogAPI dialog) {
        try {
            if (dialog.getOptionPanel().getSavedOptionList().isEmpty()) {
                dialog.getOptionPanel().addOption("Leave", RuleBasedInteractionDialogPluginImpl.FAILSAFE_LEAVE);
            }
        } catch (Throwable t) {
            Audit.error("refused", "could not add a way out of the dialog", t);
        }
    }
}
