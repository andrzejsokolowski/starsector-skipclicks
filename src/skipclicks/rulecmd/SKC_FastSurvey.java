package skipclicks.rulecmd;

import java.awt.Color;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

import com.fs.starfarer.api.Global;
import com.fs.starfarer.api.campaign.CampaignFleetAPI;
import com.fs.starfarer.api.campaign.CargoAPI;
import com.fs.starfarer.api.campaign.InteractionDialogAPI;
import com.fs.starfarer.api.campaign.OptionPanelAPI;
import com.fs.starfarer.api.campaign.PlanetAPI;
import com.fs.starfarer.api.campaign.SectorEntityToken;
import com.fs.starfarer.api.campaign.TextPanelAPI;
import com.fs.starfarer.api.campaign.econ.MarketAPI;
import com.fs.starfarer.api.campaign.econ.MarketConditionAPI;
import com.fs.starfarer.api.campaign.econ.MarketAPI.SurveyLevel;
import com.fs.starfarer.api.campaign.listeners.ListenerUtil;
import com.fs.starfarer.api.campaign.rules.MemKeys;
import com.fs.starfarer.api.campaign.rules.MemoryAPI;
import com.fs.starfarer.api.impl.campaign.ids.Commodities;
import com.fs.starfarer.api.impl.campaign.rulecmd.AddRemoveCommodity;
import com.fs.starfarer.api.impl.campaign.rulecmd.BaseCommandPlugin;
import com.fs.starfarer.api.impl.campaign.rulecmd.FireAll;
import com.fs.starfarer.api.impl.campaign.rulecmd.UpdateMemory;
import com.fs.starfarer.api.plugins.SurveyPlugin;
import com.fs.starfarer.api.util.Misc;
import com.fs.starfarer.api.util.Misc.Token;

import skipclicks.Settings;

/**
 * SKC_FastSurvey enabled|prepare|perform
 *
 * One-click planet survey. Does what the game's survey screen does when "Perform survey"
 * and then "Continue" are pressed (PlanetSurveyPanel.actionPerformed and applySurveyResults in 0.98a): take the
 * consumed supplies, mark every condition surveyed, add the survey data item, give the XP and tell the
 * SurveyPlanetListeners. The survey plugin is the one in settings ("surveyPlugin"), so a mod that replaces it
 * changes the cost here too.
 *
 * What follows the click:
 * - Stories. Until 1.1.1 it never fired DialogOptionSelected for "surveyPerform", so whatever answers that click instead of
 *   vanilla's surveyOptionPerformSurvey was lost: vanilla's own Galatia Academy data core (gaIntro2surveyOpen, a 30%
 *   roll on the first eligible survey, an 18,000-credit side mission) and Industrial Evolution's archivist stories
 *   (oldstory_onSurveyIntercept). Now, when such a rule would win, Fast survey hands the click over to it as
 *   "Perform a survey" would.
 * - Ruins. When the survey finds unexplored ruins and "Explore the ruins" leads into vanilla's salvage, the dialog
 *   goes straight on to the ruins' salvage cost screen (setting skc_fastSurveyRuins). With "Leave after a fast
 *   survey" on, the dialog then closes when the ruins' loot screen closes.
 * - Failure paths. The survey is all or nothing until it is recorded: if any step from paying the cost to the survey
 *   data item fails, the cost is given back, the planet's survey state and conditions are put back and the data item
 *   is taken back; the Fast survey option is greyed out and "Perform a survey" is still there. Once recorded, a failure
 *   of the XP or of another mod's survey listener is logged (ERROR) and the survey stands. A planet already fully
 *   surveyed is never surveyed again (a stale option after an error). Every action and refusal is in the audit log.
 */
public class SKC_FastSurvey extends BaseCommandPlugin {

    public static final String OPTION = "skc_fastSurvey";

    /** Vanilla's rule for a click on "Perform a survey": opens the survey screen. */
    static final String VANILLA_SURVEY_RULE = "surveyOptionPerformSurvey";
    /** Vanilla's ruins rules: the explore option stays on (no hostile fleet), and Explore leads to the salvage. */
    static final String VANILLA_RUINS_OPEN = "salRuins_noHostileNearby";
    static final String VANILLA_EXPLORE_OUTCOME = "sal_noDefenders";
    static final String KEEP_DIALOG = "$doNotDismissDialogAfterSalvage";

    /** The last refusal logged while drawing the option (the planet menu is redrawn often): logged once in a row. */
    private static String lastOptionNote = null;
    /** True while "enabled" asks the rules engine for the survey blockers (the engine asks "enabled" again). */
    private static boolean probing = false;

    /**
     * The dialog and planet whose Fast survey click was handed to a story (handover in perform()), so that
     * the story's own "Continue the survey" (option surveyPerform; IndEvo's oldstory_outro, or "Ignore it and continue
     * the survey") finishes the FAST survey and goes on to the ruins, as the click asked, instead of opening the
     * survey screen. Cleared when used, and when the planet menu is drawn again (the story is over). Static and
     * transient: never in a save; a dialog that closed is never the current one again.
     */
    private static InteractionDialogAPI handedOverDialog = null;
    private static PlanetAPI handedOverPlanet = null;
    /**
     * True while the handed-over click itself runs. Some stories get ready inside their rule's condition and answer
     * only once (Industrial Evolution's archivist), so asking again during that click would find vanilla's survey rule
     * and resume the fast survey over the story.
     */
    private static boolean handingOver = false;

    static void forgetHandover() {
        handedOverDialog = null;
        handedOverPlanet = null;
    }

    @Override
    public boolean execute(String ruleId, InteractionDialogAPI dialog, List<Token> params, Map<String, MemoryAPI> memoryMap) {
        String command;
        try {
            command = params.isEmpty() ? "" : params.get(0).getString(memoryMap);
        } catch (Throwable t) {
            Audit.error("refused", "fast survey: could not read the command", t);
            return false;
        }
        switch (command) {
            case "resume":
                try {
                    return resumeWanted(dialog, memoryMap);
                } catch (Throwable t) {
                    Audit.error("refused", "fast survey after the story on " + targetName(dialog)
                            + ": could not check the screen, the game's survey runs", t);
                    forgetHandover();
                    return false;
                }
            case "enabled":
                try {
                    if (!Settings.fastSurvey() || probing) return false;
                    // The planet menu is being drawn: any story a Fast survey click was handed to is over.
                    if (!RuleProbe.isAsking()) forgetHandover();
                    PlanetAPI planet = planetOf(dialog);
                    if (planet == null) return false;
                    // Where the normal survey is switched off or removed (a guarding weapons platform, a quest that
                    // keeps the planet unsurveyed), the option is not added at all. It is never added and then
                    // removed: the game's OptionPanel.removeOption rebuilds the panel from its saved option list
                    // (com.fs.starfarer.ui.newui.B.removeOption -> restoreSavedOptions, 0.98a-RC8), and that list
                    // has no enabled flag, so removing any option switches back on every option another rule had
                    // switched off. 2026-11-16: removing Fast survey on an IndEvo artillery planet turned its
                    // "Perform a survey" back on, and the planet was surveyed past the platform.
                    // blockingRule asks the rules engine for every PopulateOptions match, which asks this condition
                    // again: "probing" answers false inside that nested ask.
                    String blocker;
                    probing = true;
                    try {
                        blocker = SurveyBlockers.blockingRule(dialog, memoryMap);
                    } finally {
                        probing = false;
                    }
                    if (blocker != null) {
                        noteOption("fast survey on " + Audit.name(planet) + ": not offered, " + blocker
                                + " blocks the normal survey");
                        return false;
                    }
                    return true;
                } catch (Throwable t) {
                    Audit.error("refused", "fast survey: could not check the planet, no Fast survey option", t);
                    return false;
                }
            case "prepare":
                try {
                    prepare(dialog, memoryMap);
                    return true;
                } catch (Throwable t) {
                    Audit.error("refused", "fast survey on " + targetName(dialog) + ": could not draw the option, it is greyed out", t);
                    withdrawOption(dialog);
                    return false;
                }
            case "perform":
                perform(dialog, memoryMap);
                return true;
            default:
                return false;
        }
    }

    private static String targetName(InteractionDialogAPI dialog) {
        try {
            return Audit.name(dialog.getInteractionTarget());
        } catch (Throwable t) {
            return "(unknown)";
        }
    }

    /**
     * Greys the Fast survey option out. Never removeOption: in the game it rebuilds the whole panel and switches back
     * on every option another rule had switched off (see "enabled"); setEnabled touches this option's button only.
     */
    private static void withdrawOption(InteractionDialogAPI dialog) {
        try {
            OptionPanelAPI options = dialog == null ? null : dialog.getOptionPanel();
            if (options != null && options.hasOption(OPTION)) {
                options.setEnabled(OPTION, false);
                options.setTooltip(OPTION, "Fast survey is not available here right now. "
                        + "Perform a survey works as usual.");
            }
        } catch (Throwable t) {
            Audit.error("refused", "fast survey: could not grey out its option", t);
        }
    }

    private static void noteOption(String line) {
        if (line.equals(lastOptionNote)) return;
        lastOptionNote = line;
        Audit.info("refused", line);
    }

    private static PlanetAPI planetOf(InteractionDialogAPI dialog) {
        if (dialog == null) return null;
        SectorEntityToken target = dialog.getInteractionTarget();
        if (!(target instanceof PlanetAPI)) return null;
        PlanetAPI planet = (PlanetAPI) target;
        if (planet.isStar() || planet.getMarket() == null) return null;
        return planet;
    }

    private static SurveyPlugin surveyPlugin(PlanetAPI planet) {
        SurveyPlugin plugin = (SurveyPlugin) Global.getSettings().getNewPluginInstance("surveyPlugin");
        plugin.init(Global.getSector().getPlayerFleet(), planet);
        return plugin;
    }

    /** What the fleet lacks, as "40 more crew" style strings. Empty when the survey can run. */
    private static List<String> missing(SurveyPlugin plugin, CargoAPI cargo) {
        List<String> result = new ArrayList<>();
        addMissing(result, plugin.getRequired(), cargo);
        addMissing(result, plugin.getConsumed(), cargo);
        return result;
    }

    private static void addMissing(List<String> result, Map<String, Integer> needs, CargoAPI cargo) {
        for (Map.Entry<String, Integer> need : needs.entrySet()) {
            int have = (int) cargo.getCommodityQuantity(need.getKey());
            if (have < need.getValue()) {
                result.add((need.getValue() - have) + " more " + commodityName(need.getKey()));
            }
        }
    }

    private static String commodityName(String id) {
        if (Commodities.CREW.equals(id)) return "crew";
        return Global.getSettings().getCommoditySpec(id).getLowerCaseName();
    }

    private static String describe(Map<String, Integer> amounts) {
        List<String> parts = new ArrayList<>();
        for (Map.Entry<String, Integer> amount : amounts.entrySet()) {
            parts.add(amount.getValue() + " " + commodityName(amount.getKey()));
        }
        return Misc.getAndJoined(parts);
    }

    private static void prepare(InteractionDialogAPI dialog, Map<String, MemoryAPI> memoryMap) {
        forgetHandover();
        PlanetAPI planet = planetOf(dialog);
        OptionPanelAPI options = dialog.getOptionPanel();
        if (planet == null || !options.hasOption(OPTION)) return;

        // A second guard: "enabled" already keeps the option out where the normal survey is blocked. If a blocker
        // shows up here anyway, the option is greyed out, never removed (see "enabled").
        String blocker = SurveyBlockers.blockingRule(dialog, memoryMap);
        if (blocker != null) {
            options.setEnabled(OPTION, false);
            options.setTooltip(OPTION, "A survey is not possible here right now.");
            noteOption("fast survey on " + Audit.name(planet) + ": greyed out, " + blocker + " blocks the normal survey");
            return;
        }

        SurveyPlugin plugin = surveyPlugin(planet);
        CampaignFleetAPI fleet = Global.getSector().getPlayerFleet();
        List<String> missing = missing(plugin, fleet.getCargo());

        options.setOptionText("Fast survey (uses " + describe(plugin.getConsumed()) + ")", OPTION);
        if (missing.isEmpty()) {
            options.setTooltip(OPTION, "Run the full survey right away and skip the survey screen. Uses "
                    + describe(plugin.getConsumed()) + " and needs " + describe(plugin.getRequired()) + ".");
            lastOptionNote = null;
        } else {
            options.setEnabled(OPTION, false);
            options.setTooltip(OPTION, "Your fleet needs " + Misc.getAndJoined(missing) + " to survey this planet.");
            noteOption("fast survey on " + Audit.name(planet) + ": greyed out, the fleet needs " + Misc.getAndJoined(missing));
        }
    }

    private static void perform(InteractionDialogAPI dialog, Map<String, MemoryAPI> memoryMap) {
        PlanetAPI planet;
        MarketAPI market;
        TextPanelAPI text;
        CargoAPI cargo;
        SurveyPlugin plugin = null;
        String who = targetName(dialog);
        String refusal = null;
        boolean blocked = false;
        String handover = null;
        // A click (Fast survey, or the story's Continue the survey after a handover) uses up the handover.
        forgetHandover();
        // This mod's checks: on any error the planet menu stays, without the Fast survey option.
        try {
            planet = planetOf(dialog);
            if (planet == null) {
                withdrawOption(dialog);
                return;
            }
            market = planet.getMarket();
            text = dialog.getTextPanel();
            cargo = Global.getSector().getPlayerFleet().getCargo();
            if (market.getSurveyLevel() == SurveyLevel.FULL) {
                refusal = "already fully surveyed";
            } else {
                // Checked again on the click, in case something changed since the option was drawn.
                String blocker = SurveyBlockers.blockingRule(dialog, memoryMap);
                if (blocker != null) {
                    refusal = blocker + " blocks the normal survey";
                    blocked = true;
                }
            }
            if (refusal == null) {
                plugin = surveyPlugin(planet);
                List<String> missing = missing(plugin, cargo);
                // The cargo changed since the option was drawn: the menu is rebuilt with the new numbers.
                if (!missing.isEmpty()) refusal = "the fleet needs " + Misc.getAndJoined(missing);
            }
            // A story or quest that answers "Perform a survey" gets the click, as if the player had picked it.
            if (refusal == null) {
                String answer = RuleProbe.bestForOption(dialog, memoryMap, "surveyPerform");
                if (answer != null && !VANILLA_SURVEY_RULE.equals(answer)) handover = answer;
            }
        } catch (Throwable t) {
            Audit.error("refused", "fast survey on " + who + ": could not check the planet; nothing was used, "
                    + "Perform a survey is still there", t);
            withdrawOption(dialog);
            return;
        }
        if (refusal != null) {
            Audit.info("refused", "fast survey on " + who + ": " + refusal);
            if (blocked) {
                try {
                    text.addPara("A survey is not possible here right now.");
                } catch (Throwable t) {
                    Audit.warn("refused", "fast survey on " + who + ": could not write to the dialog", t);
                }
            }
            FireAll.fire(null, dialog, memoryMap, "PopulateOptions");
            return;
        }
        if (handover != null) {
            Audit.info("story handover", who + ": " + handover + " answers Perform a survey, Fast survey hands the click to it"
                    + (Settings.fastSurveyAfterStory() ? "; its Continue the survey finishes the fast survey" : ""));
            if (Settings.fastSurveyAfterStory()) {
                handedOverDialog = dialog;
                handedOverPlanet = planet;
            }
            handingOver = true;
            try {
                if (!RuleProbe.select(dialog, memoryMap, "surveyPerform")) forgetHandover();
            } finally {
                handingOver = false;
            }
            return;
        }

        // The cost, then the results, in the same order and with the same calls as the survey screen; all or nothing
        // until the survey data item is in the cargo.
        SurveyRun run = new SurveyRun(planet, market, plugin, cargo);
        try {
            run.pay(text);
            run.survey(text);
        } catch (Throwable t) {
            String undone = run.rollback();
            Audit.error("fast survey", who + ": the survey failed and was undone (" + undone + "); Perform a survey "
                    + "is still there", t);
            try {
                text.addPara("The fast survey could not be completed; nothing was used.");
            } catch (Throwable ignored) {
                // the log has it
            }
            withdrawOption(dialog);
            return;
        }

        // Recorded. The survey screen calls addXP(xp, null, false); this overload ends in the same addXP(xp, text,
        // true, true, true) chain, so the XP (bonus XP included) is the same and only the message differs.
        String xp;
        try {
            long amount = plugin.getXP();
            xp = String.valueOf(amount);
            Global.getSector().getPlayerPerson().getStats().addXP(amount, text);
        } catch (Throwable t) {
            xp = "not given";
            Audit.error("fast survey", who + ": surveyed, but the XP could not be given", t);
        }
        try {
            ListenerUtil.reportPlayerSurveyedPlanet(planet);
        } catch (Throwable t) {
            Audit.error("fast survey", who + ": surveyed, but a survey listener of another mod failed", t);
        }

        boolean leave = false;
        boolean ruins = false;
        try {
            leave = Settings.leaveAfterFastSurvey();
            ruins = Misc.hasUnexploredRuins(market);
        } catch (Throwable t) {
            Audit.error("fast survey", who + ": could not read the settings or the ruins, staying on the planet menu", t);
            leave = false;
            ruins = false;
        }
        Audit.info("fast survey", who + ": paid " + run.paid() + ", XP " + xp + ", survey data "
                + (run.dataType == null ? "none" : run.dataType) + ", unexplored ruins " + (ruins ? "yes" : "no"));

        try {
            // The planet panel and the $market.* memory keys still show the planet as unsurveyed.
            dialog.getVisualPanel().showPlanetInfo(planet);
            new UpdateMemory().execute(null, dialog, new ArrayList<Token>(), memoryMap);
            if (leave && (!ruins || Settings.fastSurveyRuins())) {
                Global.getSector().getCampaignUI().addMessage("Surveyed " + planet.getName() + ": "
                        + conditionNames(market), Misc.getTextColor());
            }
        } catch (Throwable t) {
            Audit.warn("fast survey", who + ": could not refresh the planet panel or write the message", t);
        }
        if (leave && !ruins) {
            // a failure here is caught: the survey stands, the planet menu is drawn.
            try {
                dialog.dismiss();
                return;
            } catch (Throwable t) {
                Audit.error("fast survey", who + ": surveyed, but the dialog could not close; the planet menu stays", t);
            }
        }
        // Brings in what a surveyed planet offers: Establish a colony, Explore the ruins, Leave.
        FireAll.fire(null, dialog, memoryMap, "PopulateOptions");

        // the ruins' salvage cost screen gets Begin clicked on the next frame (BackToSpace).
        if (ruins && Settings.fastSurveyRuins() && goOnToRuins(dialog, memoryMap, leave)) {
            BackToSpace.ruinsPicked(dialog, planet);
        }
    }

    /**
     * The condition of skc_fastSurveyResume (DialogOptionSelected, $option == surveyPerform). True when this
     * click on "Continue the survey" (or "Perform a survey") comes after a Fast survey click was handed to a story in
     * this same dialog, on this same planet, the planet is not surveyed yet, and the click would now open vanilla's
     * survey screen (no other story or quest answers it). skc_fastSurveyResume then runs the fast survey, which goes
     * on to the ruins like any other. Never true while this mod asks the rules engine (its own probes).
     */
    private static boolean resumeWanted(InteractionDialogAPI dialog, Map<String, MemoryAPI> memoryMap) {
        if (RuleProbe.isAsking() || probing || handingOver) return false;
        if (handedOverDialog == null || dialog == null || dialog != handedOverDialog) return false;
        PlanetAPI planet = planetOf(dialog);
        if (planet == null || planet != handedOverPlanet || !Settings.fastSurvey() || !Settings.fastSurveyAfterStory()
                || planet.getMarket().getSurveyLevel() == SurveyLevel.FULL) {
            forgetHandover();
            return false;
        }
        String answer = RuleProbe.bestForOption(dialog, memoryMap, "surveyPerform");
        if (!VANILLA_SURVEY_RULE.equals(answer)) {
            // Another chapter of the story (or another mod) answers this click: it runs, the handover waits.
            Audit.info("refused", "fast survey after the story on " + Audit.name(planet) + ": " + answer
                    + " answers this survey click, the game's rule runs");
            return false;
        }
        Audit.info("fast survey after story", Audit.name(planet) + ": Continue the survey finishes the fast survey");
        return true;
    }

    /** One fast survey's changes, so that they can be undone until the survey is recorded. */
    private static final class SurveyRun {
        final PlanetAPI planet;
        final MarketAPI market;
        final SurveyPlugin plugin;
        final CargoAPI cargo;
        Map<String, Integer> consumed;
        final Map<String, Float> had = new LinkedHashMap<>();
        SurveyLevel level;
        List<MarketConditionAPI> conditions;
        boolean[] surveyedBefore;
        String dataType;
        float dataBefore = Float.NaN;

        SurveyRun(PlanetAPI planet, MarketAPI market, SurveyPlugin plugin, CargoAPI cargo) {
            this.planet = planet;
            this.market = market;
            this.plugin = plugin;
            this.cargo = cargo;
        }

        void pay(TextPanelAPI text) {
            consumed = plugin.getConsumed();
            for (Map.Entry<String, Integer> c : consumed.entrySet()) had.put(c.getKey(), cargo.getCommodityQuantity(c.getKey()));
            for (Map.Entry<String, Integer> c : consumed.entrySet()) cargo.removeCommodity(c.getKey(), c.getValue());
            playSound();
            for (Map.Entry<String, Integer> c : consumed.entrySet()) {
                AddRemoveCommodity.addCommodityLossText(c.getKey(), c.getValue(), text);
            }
        }

        /** The LunaLib sound choice (button click by default; the old full-volume chime was "disturbing over
         * time"). Never lets a sound problem stop or undo the survey. */
        private void playSound() {
            try {
                String id = Settings.fastSurveySoundId();
                float volume = Settings.fastSurveySoundVolume();
                if (id != null && volume > 0f) Global.getSoundPlayer().playUISound(id, 1f, volume);
            } catch (Throwable ignored) {
                // a sound is never worth a failed survey
            }
        }

        void survey(TextPanelAPI text) {
            List<MarketConditionAPI> list = new ArrayList<>(market.getConditions());
            boolean[] flags = new boolean[list.size()];
            for (int i = 0; i < list.size(); i++) flags[i] = list.get(i).isSurveyed();
            conditions = list;
            surveyedBefore = flags;
            level = market.getSurveyLevel();
            dataType = plugin.getSurveyDataType(planet);
            if (dataType != null) dataBefore = cargo.getCommodityQuantity(dataType);

            Misc.setFullySurveyed(market, text, true);
            Misc.addSurveyDataFor(planet, text);
            printConditions(market, text);
        }

        String paid() {
            List<String> parts = new ArrayList<>();
            if (consumed != null) {
                for (Map.Entry<String, Integer> c : consumed.entrySet()) parts.add(c.getValue() + " " + c.getKey());
            }
            return parts.isEmpty() ? "nothing" : String.join(" and ", parts);
        }

        /** Puts back what changed; each part on its own, so one failure does not stop the others. Says what it did. */
        String rollback() {
            List<String> done = new ArrayList<>();
            try {
                if (dataType != null && !Float.isNaN(dataBefore)) {
                    float extra = cargo.getCommodityQuantity(dataType) - dataBefore;
                    if (extra > 0) {
                        cargo.removeCommodity(dataType, extra);
                        done.add("survey data taken back");
                    }
                }
            } catch (Throwable t) {
                Audit.error("fast survey", "could not take the survey data back", t);
            }
            try {
                if (level != null) {
                    for (int i = 0; i < conditions.size(); i++) conditions.get(i).setSurveyed(surveyedBefore[i]);
                    market.setSurveyLevel(level);
                    done.add("survey level put back to " + level);
                }
            } catch (Throwable t) {
                Audit.error("fast survey", "could not put the planet's survey state back", t);
            }
            try {
                for (Map.Entry<String, Float> h : had.entrySet()) {
                    float lost = h.getValue() - cargo.getCommodityQuantity(h.getKey());
                    if (lost > 0) {
                        cargo.addCommodity(h.getKey(), lost);
                        done.add(Audit.num(lost) + " " + h.getKey() + " given back");
                    }
                }
            } catch (Throwable t) {
                Audit.error("fast survey", "could not give the survey cost back", t);
            }
            return done.isEmpty() ? "nothing had changed" : String.join(", ", done);
        }
    }

    /**
     * After a fast survey, the planet menu offers "Explore the ruins" (option salExplore, rules salRuins_*). Picks it
     * only where it leads into vanilla's salvage: the explore option is on (vanilla's no-hostile rule is the one that
     * decides it), no automated defenses (SalvageGenFromSeed ran in that rule's script), and a click on Explore would
     * be answered by vanilla's sal_noDefenders (not Nexerelin's vulture ambush, not a quest). The next screen is the
     * salvage cost screen (or a salvage find), so the player still sees the crew and machinery and chooses.
     * Failure paths: on an error in this mod's checks, the planet menu stays; if the pick fails before the click is
     * handed to the game, the menu and $doNotDismissDialogAfterSalvage are put back.
     */
    static boolean goOnToRuins(InteractionDialogAPI dialog, Map<String, MemoryAPI> memoryMap, boolean leave) {
        String who = targetName(dialog);
        MemoryAPI local;
        String refusal;
        try {
            local = memoryMap.get(MemKeys.LOCAL);
            refusal = whyNotRuins(dialog, memoryMap, local);
        } catch (Throwable t) {
            Audit.error("refused", "ruins on " + who + ": could not check them, the planet menu stays", t);
            return false;
        }
        if (refusal != null) {
            Audit.info("refused", "ruins on " + who + ": " + refusal + "; the planet menu stays");
            return false;
        }

        // Vanilla keeps the planet dialog open after the ruins' loot screen because salRuins_noHostileNearby set
        // $doNotDismissDialogAfterSalvage; SalvageEntity.performSalvage reads it when the loot screen closes. Without
        // it, vanilla's own code closes the dialog (same XP). "Go back" on the cost screen reruns PopulateOptions,
        // which sets it again, so only this chained run is affected.
        Object kept = null;
        try {
            if (leave) {
                kept = local.get(KEEP_DIALOG);
                local.unset(KEEP_DIALOG);
            }
        } catch (Throwable t) {
            Audit.error("refused", "ruins on " + who + ": could not change " + KEEP_DIALOG + ", the planet menu stays", t);
            putBack(local, kept);
            return false;
        }
        Audit.info("ruins", who + ": Explore the ruins picked" + (leave ? ", the dialog closes with the ruins' loot screen" : ""));
        boolean picked = false;
        try {
            picked = RuleProbe.select(dialog, memoryMap, "salExplore");
        } finally {
            if (!picked) putBack(local, kept);
        }
        return picked;
    }

    private static void putBack(MemoryAPI local, Object kept) {
        if (kept == null) return;
        try {
            local.set(KEEP_DIALOG, kept, 0);
        } catch (Throwable t) {
            Audit.error("refused", "could not put " + KEEP_DIALOG + " back", t);
        }
    }

    private static String whyNotRuins(InteractionDialogAPI dialog, Map<String, MemoryAPI> memoryMap, MemoryAPI local) {
        if (!dialog.getOptionPanel().hasOption("salExplore")) return "no Explore the ruins option";
        String open = RuleProbe.best(dialog, memoryMap, "DisableRuinsExploreIfNeeded");
        if (!VANILLA_RUINS_OPEN.equals(open)) return open + " decides the ruins option instead of " + VANILLA_RUINS_OPEN;
        if (local.getBoolean("$hasDefenders")) return "they have defenders";
        String explore = RuleProbe.bestForOption(dialog, memoryMap, "salExplore");
        if (!VANILLA_EXPLORE_OUTCOME.equals(explore)) return "Explore would run " + explore + " instead of " + VANILLA_EXPLORE_OUTCOME;
        return null;
    }

    private static void printConditions(MarketAPI market, TextPanelAPI text) {
        String names = conditionNames(market);
        if (names.isEmpty()) return;
        // The names go in as a highlight argument, never into the format string: a modded condition
        // name with a % in it would break String.format.
        Color highlight = Misc.getHighlightColor();
        text.addPara("Conditions: %s", highlight, names);
    }

    private static String conditionNames(MarketAPI market) {
        List<String> names = new ArrayList<>();
        for (MarketConditionAPI condition : market.getConditions()) {
            if (!condition.isPlanetary()) continue;
            if (condition.getPlugin() != null && !condition.getPlugin().showIcon()) continue;
            names.add(condition.getName());
        }
        return String.join(", ", names);
    }
}
