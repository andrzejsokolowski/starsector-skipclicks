package skipclicks.rulecmd;

import java.util.Arrays;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;

import com.fs.starfarer.api.Global;
import com.fs.starfarer.api.campaign.CargoAPI;
import com.fs.starfarer.api.campaign.InteractionDialogAPI;
import com.fs.starfarer.api.campaign.OptionPanelAPI;
import com.fs.starfarer.api.campaign.SectorEntityToken;
import com.fs.starfarer.api.campaign.rules.MemKeys;
import com.fs.starfarer.api.campaign.rules.MemoryAPI;
import com.fs.starfarer.api.campaign.rules.RuleAPI;
import com.fs.starfarer.api.impl.campaign.ids.Commodities;
import com.fs.starfarer.api.impl.campaign.ids.Entities;
import com.fs.starfarer.api.impl.campaign.ids.MemFlags;
import com.fs.starfarer.api.impl.campaign.rulecmd.BaseCommandPlugin;
import com.fs.starfarer.api.impl.campaign.rulecmd.FireAll;
import com.fs.starfarer.api.impl.campaign.rulecmd.salvage.SalvageEntity;
import com.fs.starfarer.api.util.Misc;
import com.fs.starfarer.api.util.Misc.Token;

import skipclicks.Settings;

/**
 * SKC_Salvage skipExplore|checkAccidents
 *
 * skipExplore replaces vanilla sal_noHostileNearby (SalvageCheckHostile) and does what it does, so every
 * mod's PopulateSalvageOptions1 rules still run. Then, when the screen offers only Explore (or Assess) and
 * Leave, the entity has no defenders and Explore leads where vanilla's does, it selects salExplore on the next
 * frame (frame(), after the rule that opened the dialog has finished and only if the screen still offers
 * just Explore and Leave), which leads to the salvage cost screen.
 *
 * checkAccidents replaces vanilla sal_optionCheckAccidents (DialogOptionSelected salSalvage). It runs
 * the vanilla accident check, and when that stops on the damage report ("Continue" to salPerform),
 * it selects salPerform at once and puts the losses in the message log. Around it, DebrisMerge adds the
 * loot of the debris field the salvage leaves behind and removes that field.
 *
 * Failure paths: the game's own steps (vanilla's script lines, FireAll, SalvageEntity checkAccidents, the
 * selected option's rule) run as they would without this mod, exceptions included. This mod's own checks are caught:
 * on any error the screen stays as the game drew it and the player clicks as in vanilla. Every skip and every refusal
 * is in the audit log (Audit).
 */
public class SKC_Salvage extends BaseCommandPlugin {

    /** Rules that vanilla 0.98a fires on PopulateSalvageOptions1. */
    private static final Set<String> VANILLA_EXPLORE_RULES =
            new HashSet<>(Arrays.asList("sal_defaultLeave1", "sal_explore", "sal_assess"));

    /** Vanilla's rule for Explore on a target without defenders: on to the salvage cost screen. */
    private static final String VANILLA_EXPLORE_OUTCOME = "sal_noDefenders";

    @Override
    public boolean execute(String ruleId, InteractionDialogAPI dialog, List<Token> params, Map<String, MemoryAPI> memoryMap) {
        if (dialog == null || params.isEmpty()) return false;
        String command = params.get(0).getString(memoryMap);
        if ("skipExplore".equals(command)) {
            skipExplore(dialog, memoryMap);
            return true;
        }
        if ("checkAccidents".equals(command)) {
            checkAccidents(ruleId, dialog, memoryMap);
            return true;
        }
        return false;
    }

    private static void skipExplore(InteractionDialogAPI dialog, Map<String, MemoryAPI> memoryMap) {
        MemoryAPI local = memoryMap.get(MemKeys.LOCAL);
        // The vanilla rule, line for line: every mod's PopulateSalvageOptions1 rules run as usual.
        try {
            local.set("$salvageLeaveText", "Leave", 0);
        } catch (Throwable t) {
            Audit.error("refused", "skip explore: could not set $salvageLeaveText (the game's own default is Leave)", t);
        }

        boolean wanted = false;
        String modText = null;
        try {
            wanted = skipWanted(dialog);
            if (wanted) modText = modRuleAddsText(dialog, memoryMap);
        } catch (Throwable t) {
            Audit.error("refused", "skip explore: could not check the salvage rules, showing the options as usual", t);
            wanted = false;
        }

        FireAll.fire(null, dialog, memoryMap, "PopulateSalvageOptions1");
        if (!wanted) return;

        String what = "skip explore";
        String who = "(unknown)";
        String refusal;
        try {
            who = Audit.name(dialog.getInteractionTarget());
            if (isDebris(dialog)) what = "skip assess";
            refusal = modText != null ? modText : whyNotVanillaChoice(dialog, memoryMap, local);
        } catch (Throwable t) {
            Audit.error("refused", what + " on " + who + ": could not check the salvage options, showing them as usual", t);
            return;
        }
        if (refusal != null) {
            Audit.info("refused", what + " on " + who + ": " + refusal);
            return;
        }
        // the click waits for the next frame. This runs INSIDE the rule that opened the dialog, and that rule
        // may go on after SalvageCheckHostile: UAF's Tilted Dagger wreck (UAFTiltedDaggerPartOneWreckageOpenDialog)
        // fires FireAll for its own options right after it. Clicking Explore here opened the derelict's ship
        // recovery screen (SalvageSpecialInteraction swaps the dialog plugin), UAF's options were then drawn over it,
        // and every click on them went to the recovery screen, which ignores them: the dialog could not be left
        // (2026-12-09). The next frame sees the screen once every rule is done.
        Object plugin;
        try {
            plugin = dialog.getPlugin();
        } catch (Throwable t) {
            Audit.error("refused", what + " on " + who + ": could not read the dialog, showing the options as usual", t);
            return;
        }
        pending = new Pending(dialog, plugin, memoryMap, what, who);
    }

    /** An Explore click waiting for the next frame (one at most: a dialog shows one screen). */
    private static Pending pending = null;

    private static final class Pending {
        final InteractionDialogAPI dialog;
        final Object plugin;
        final Map<String, MemoryAPI> memoryMap;
        final String what;
        final String who;

        Pending(InteractionDialogAPI dialog, Object plugin, Map<String, MemoryAPI> memoryMap, String what, String who) {
            this.dialog = dialog;
            this.plugin = plugin;
            this.memoryMap = memoryMap;
            this.what = what;
            this.who = who;
        }
    }

    /**
     * Called by BattleDriver once per frame with the open dialog (null if none). Clicks the waiting Explore
     * when the same dialog, under the same plugin, still offers only Explore and Leave and Explore still leads where
     * vanilla's does; otherwise leaves the screen as the game drew it, and says why in the audit log.
     */
    static void frame(InteractionDialogAPI current) {
        Pending p = pending;
        if (p == null) return;
        pending = null;
        String refusal;
        try {
            refusal = current != p.dialog ? "the dialog closed before the Explore click" : whyNotNow(p);
        } catch (Throwable t) {
            Audit.error("refused", p.what + " on " + p.who + ": could not check the finished screen, it stays as the game drew it", t);
            return;
        }
        if (refusal != null) {
            Audit.info("refused", p.what + " on " + p.who + ": " + refusal);
            return;
        }
        Audit.info(p.what, p.who);
        RuleProbe.select(p.dialog, p.memoryMap, "salExplore");
    }

    private static String whyNotNow(Pending p) {
        if (p.dialog.getPlugin() != p.plugin) return "another screen took over the dialog after Explore was offered";
        OptionPanelAPI options = p.dialog.getOptionPanel();
        List<?> all = options.getSavedOptionList();
        int count = all == null ? 0 : all.size();
        if (!options.hasOption("salExplore") || !options.hasOption("defaultLeave") || count != 2) {
            return "another rule put its own options on the screen after Explore was offered (" + count + " options"
                    + (options.hasOption("salExplore") ? "" : ", no Explore") + ")";
        }
        String best = RuleProbe.bestForOption(p.dialog, p.memoryMap, "salExplore");
        if (VANILLA_EXPLORE_OUTCOME.equals(best)) return null;
        return "Explore would run " + best + " instead of " + VANILLA_EXPLORE_OUTCOME;
    }

    private static boolean isDebris(InteractionDialogAPI dialog) {
        SectorEntityToken entity = dialog.getInteractionTarget();
        return entity != null && Entities.DEBRIS_FIELD_SHARED.equals(entity.getCustomEntityType());
    }

    private static boolean skipWanted(InteractionDialogAPI dialog) {
        return isDebris(dialog) ? Settings.skipAssessDebris() : Settings.skipExplore();
    }

    /** A mod rule with its own text on this screen is a message for the player: keep the screen. Says which, or null. */
    private static String modRuleAddsText(InteractionDialogAPI dialog, Map<String, MemoryAPI> memoryMap) {
        List<RuleAPI> matches = RuleProbe.allMatching(dialog, memoryMap, "PopulateSalvageOptions1");
        for (RuleAPI rule : matches) {
            if (VANILLA_EXPLORE_RULES.contains(rule.getId())) continue;
            List<String> text = rule.getText();
            if (text == null) continue;
            for (String line : text) {
                if (line != null && !line.trim().isEmpty()) return rule.getId() + " adds text to this screen";
            }
        }
        return null;
    }

    /**
     * Null when the screen, after every mod's rules ran, offers only Explore (or Assess) and Leave, the target
     * has no defenders, and Explore would do what vanilla's sal_noDefenders does; otherwise why not. Rules that only
     * run scripts (Exotica Technologies, RapeSector and others hook this screen) do not stop the skip.
     */
    private static String whyNotVanillaChoice(InteractionDialogAPI dialog, Map<String, MemoryAPI> memoryMap, MemoryAPI local) {
        // Explore starts the fight with the defenders: keep the chance to leave first.
        if (local.getBoolean("$hasDefenders")) return "it has defenders";

        OptionPanelAPI options = dialog.getOptionPanel();
        if (!options.hasOption("salExplore") || !options.hasOption("defaultLeave")) return "no Explore and Leave options";
        List<?> all = options.getSavedOptionList();
        if (all == null || all.size() != 2) return (all == null ? 0 : all.size()) + " options on the screen";

        // Another mod can give Explore its own outcome (Nexerelin's scavenger ambush, quest targets): keep the screen.
        String best = RuleProbe.bestForOption(dialog, memoryMap, "salExplore");
        if (VANILLA_EXPLORE_OUTCOME.equals(best)) return null;
        return "Explore would run " + best + " instead of " + VANILLA_EXPLORE_OUTCOME;
    }

    private static void checkAccidents(String ruleId, InteractionDialogAPI dialog, Map<String, MemoryAPI> memoryMap) {
        // The leftover debris field goes into this loot, accident roll included. Its targets (stations,
        // probes, habitats) are never debris fields, so vanilla's checkAccidents fires salPerform right away and the
        // salvage runs inside this call: the merge adds the field's loot when the loot screen opens, and finish()
        // then removes the field that spawned. prepare() and finish() never throw.
        DebrisMerge merge = Settings.mergeDebris() ? DebrisMerge.prepare(dialog, memoryMap) : null;
        try {
            checkAccidentsAndSkip(ruleId, dialog, memoryMap);
        } finally {
            if (merge != null) merge.finish();
        }
    }

    private static void checkAccidentsAndSkip(String ruleId, InteractionDialogAPI dialog, Map<String, MemoryAPI> memoryMap) {
        SectorEntityToken entity = null;
        int crewBefore = 0;
        int machineryBefore = 0;
        long seedBefore = 0;
        boolean measured = false;
        try {
            entity = dialog.getInteractionTarget();
            CargoAPI cargo = Global.getSector().getPlayerFleet().getCargo();
            crewBefore = cargo.getCrew();
            machineryBefore = (int) cargo.getCommodityQuantity(Commodities.HEAVY_MACHINERY);
            seedBefore = entity.getMemoryWithoutUpdate().getLong(MemFlags.SALVAGE_SEED);
            measured = true;
        } catch (Throwable t) {
            Audit.error("refused", "skip accident: could not read the cargo first, the accident report shows as usual", t);
        }

        // The game's own step: the accident roll (and on a station, the salvage itself).
        new SalvageEntity().execute(ruleId, dialog, Misc.tokenize("checkAccidents"), memoryMap);
        if (!measured) return;

        String who = "(unknown)";
        String what;
        try {
            who = Audit.name(entity);
            if (!Settings.skipAccident()) return;
            // Vanilla stopped on the damage report only when "Continue" (salPerform) is the option now.
            if (!dialog.getOptionPanel().hasOption("salPerform")) return;
            // The salvage seed changes when the salvage has already run (vanilla's zero-loss quirk): never run it twice.
            if (entity.getMemoryWithoutUpdate().getLong(MemFlags.SALVAGE_SEED) != seedBefore) {
                Audit.info("refused", "skip accident on " + who + ": the salvage already ran (vanilla's zero-loss quirk), "
                        + "the Continue button stays");
                return;
            }
            CargoAPI cargo = Global.getSector().getPlayerFleet().getCargo();
            int crewLost = Math.max(0, crewBefore - cargo.getCrew());
            int machineryLost = Math.max(0, machineryBefore - (int) cargo.getCommodityQuantity(Commodities.HEAVY_MACHINERY));
            if (crewLost > 0 && machineryLost > 0) what = crewLost + " crew and " + machineryLost + " heavy machinery";
            else if (crewLost > 0) what = crewLost + " crew";
            else if (machineryLost > 0) what = machineryLost + " heavy machinery";
            else what = "nothing";
        } catch (Throwable t) {
            Audit.error("refused", "skip accident on " + who + ": could not check the accident report, it shows as usual", t);
            return;
        }
        if (!"nothing".equals(what)) {
            try {
                Global.getSector().getCampaignUI().addMessage("Salvage accident: lost " + what, Misc.getNegativeHighlightColor());
            } catch (Throwable t) {
                Audit.warn("skip accident", who + ": could not write the losses to the message log", t);
            }
        }
        Audit.info("skip accident", who + ": lost " + what);
        RuleProbe.select(dialog, memoryMap, "salPerform");
    }

}
