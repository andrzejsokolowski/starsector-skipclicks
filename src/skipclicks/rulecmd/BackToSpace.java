package skipclicks.rulecmd;

import java.util.List;
import java.util.Map;

import com.fs.starfarer.api.Global;
import com.fs.starfarer.api.campaign.CargoAPI;
import com.fs.starfarer.api.campaign.InteractionDialogAPI;
import com.fs.starfarer.api.campaign.InteractionDialogPlugin;
import com.fs.starfarer.api.campaign.OptionPanelAPI;
import com.fs.starfarer.api.campaign.PlanetAPI;
import com.fs.starfarer.api.campaign.RuleBasedDialog;
import com.fs.starfarer.api.campaign.SectorEntityToken;
import com.fs.starfarer.api.campaign.econ.MarketAPI;
import com.fs.starfarer.api.campaign.listeners.ListenerManagerAPI;
import com.fs.starfarer.api.campaign.listeners.ShowLootListener;
import com.fs.starfarer.api.campaign.rules.MemoryAPI;
import com.fs.starfarer.api.impl.campaign.ids.Entities;

import skipclicks.Settings;

/**
 * Fewer clicks closing menus.
 *
 * 1. Confirm & Continue on a loot screen ends the dialog too (setting skc_lootLeave). A transient ShowLootListener
 *    (added on every game load, before any of this mod's one-shot loot listeners, so LootRecorder stays last):
 *    - Ruins on a planet: vanilla's salRuins_noHostileNearby sets $doNotDismissDialogAfterSalvage (and
 *      $leaveGoesToMenu, so the first Leave on the planet menu only redraws it). SalvageEntity.performSalvage reads the
 *      first in its loot screen's coreUIDismissed: without it, vanilla's own code closes the dialog (XP the same,
 *      given without the dialog line). The ruins are marked explored before that (salRuins_postSalvagePerform runs
 *      right after showLoot), so nothing is lost. Both keys are unset here, as the loot screen opens: the screen is
 *      already up, "Go back" can no longer be picked.
 *    - Cargo pods with something left after the loot screen (the fuel Take All did not take): CargoPods' own listener
 *      draws the pods menu again and fires CargoPodsOptionsUpdate, where this mod's rule skc_podsLeaveAfterLoot runs
 *      SKC_BackToSpace podsMenu: the first such fire after a pods loot screen opened in this dialog is the one after
 *      it closed. Leave (defaultLeave) is clicked on the next frame; the pods stay in space, as after your own Leave.
 *    Why no general "after any loot screen" rule: the game gives a mod no way to see a loot screen close. Its core UI
 *    opens with no tab (classsuper.showLoot -> showCoreInternal(null, ...)), so CampaignUIAPI.getCurrentCoreTab() is
 *    null all along, and the core UI object stays after it is dismissed (it only fades out). Only the screen's own
 *    listener knows, so each case hooks what that listener does. Other loot screens: derelicts, debris fields, battle
 *    loot close the dialog already; a raided colony's menu, mods' screens stay as they are.
 * 2. Fast survey on ruins goes on to the loot screen (setting skc_fastSurveyRuinsLoot): after Fast survey has picked
 *    "Explore the ruins", the salvage cost screen gets "Begin salvage operations" clicked on the next frame (never
 *    inside the rule that drew it: see SKC_Salvage.frame), only when it shows exactly [Begin salvage operations, Go back] on
 *    the same planet and both clicks run vanilla's rules (sal_optionCheckAccidents, sal_salvageOptionSelected), as
 *    the battle-debris helper does. The accident check and its losses are the game's own (Skip the accident report
 *    puts them in the message log). The loot screen is then the player's: nothing is taken for them.
 *
 * Failure policy as the rest of the mod: this mod's own checks catch everything and leave the screen as the game
 * drew it (logged); a click is the player's click, run by the game's code, its exceptions go up as from a button.
 * Nothing is stored in saves.
 */
public final class BackToSpace implements ShowLootListener {

    static final String KEEP_DIALOG = SKC_FastSurvey.KEEP_DIALOG;
    static final String LEAVE_TO_MENU = "$leaveGoesToMenu";
    static final String LEAVE = "defaultLeave";

    // ---------------------------------------------------------------- state (transient, never saved)

    /** The cargo pods dialog whose loot screen opened: its next CargoPodsOptionsUpdate comes after it closed. */
    static InteractionDialogAPI podsDialog = null;
    /** Leave is clicked on the next frame in this dialog (the pods menu after its loot screen). */
    static InteractionDialogAPI leaveDialog = null;

    /** Fast survey picked Explore the ruins in this dialog, on this planet: Begin is clicked on the next frame. */
    static InteractionDialogAPI ruinsDialog = null;
    static SectorEntityToken ruinsPlanet = null;
    static int ruinsFrames = 0;

    static void reset() {
        podsDialog = null;
        leaveDialog = null;
        ruinsDialog = null;
        ruinsPlanet = null;
        ruinsFrames = 0;
    }

    /** Adds the listener for this game (transient: gone at the next load, added again by the mod plugin). */
    public static void start() {
        reset();
        ListenerManagerAPI lm = Global.getSector().getListenerManager();
        if (!lm.hasListenerOfClass(BackToSpace.class)) lm.addListener(new BackToSpace(), true);
    }

    // ---------------------------------------------------------------- 1. the loot screen opens

    @Override
    public void reportAboutToShowLootToPlayer(CargoAPI loot, InteractionDialogAPI dialog) {
        try {
            podsDialog = null;
            if (dialog == null || !Settings.lootLeave()) return;
            SectorEntityToken target = dialog.getInteractionTarget();
            if (target != null && Entities.CARGO_PODS.equals(target.getCustomEntityType())) podsDialog = dialog;
            ruinsLoot(dialog);
        } catch (Throwable t) {
            podsDialog = null;
            Audit.error("refused", "back to space: could not read the loot screen's dialog; it stays as the game draws it", t);
        }
    }

    /** Ruins: lets vanilla's own salvage code close the dialog with the loot screen. */
    private static void ruinsLoot(InteractionDialogAPI dialog) {
        SectorEntityToken target = dialog.getInteractionTarget();
        if (!(target instanceof PlanetAPI)) return;
        MarketAPI market = target.getMarket();
        if (market == null || !market.isPlanetConditionMarketOnly()) return;
        MemoryAPI memory = target.getMemoryWithoutUpdate();
        if (memory == null || !memory.contains(KEEP_DIALOG)) return;
        memory.unset(KEEP_DIALOG);
        memory.unset(LEAVE_TO_MENU);
        Audit.info("back to space", Audit.name(target) + ": ruins loot screen, the dialog closes with it");
    }

    /**
     * SKC_BackToSpace podsMenu (rule skc_podsLeaveAfterLoot, CargoPodsOptionsUpdate): the pods menu is drawn. Right
     * after a pods loot screen in this dialog (and only then), Leave waits for the next frame.
     */
    static void podsMenu(InteractionDialogAPI dialog) {
        if (dialog == null || dialog != podsDialog) return;
        podsDialog = null;
        leaveDialog = dialog;
    }

    // ---------------------------------------------------------------- 2. Fast survey picked the ruins

    /** Called by SKC_FastSurvey after it picked Explore the ruins: Begin waits for the next frame. */
    static void ruinsPicked(InteractionDialogAPI dialog, SectorEntityToken planet) {
        ruinsDialog = dialog;
        ruinsPlanet = planet;
        ruinsFrames = 0;
    }

    // ---------------------------------------------------------------- every frame (BattleDriver)

    /** True when it clicked something this frame (the caller then leaves the dialog alone until the next one). */
    static boolean frame(InteractionDialogAPI current, BattleDriver driver) {
        if (ruinsDialog != null) {
            if (ruinsFrame(current, driver)) return true;
        }
        if (leaveDialog != null) return leaveFrame(current, driver);
        return false;
    }

    private static boolean ruinsFrame(InteractionDialogAPI current, BattleDriver driver) {
        InteractionDialogAPI dialog = ruinsDialog;
        SectorEntityToken planet = ruinsPlanet;
        if (current != dialog || ++ruinsFrames > 2) {
            ruinsDialog = null;
            ruinsPlanet = null;
            return false;
        }
        InteractionDialogPlugin plugin;
        String who = "(unknown)";
        try {
            if (!Settings.fastSurveyRuinsLoot()) {
                ruinsDialog = null;
                return false;
            }
            who = Audit.name(planet);
            String why = whyNotBegin(dialog, planet);
            if (why == null && Global.getSector().getCampaignUI().getCurrentCoreTab() != null) why = "another screen is open";
            if (why != null) {
                // The screen may still be drawing on the first frame: look once more, then log and stop.
                if (ruinsFrames < 2) return false;
                ruinsDialog = null;
                driver.stopOnce("ruins loot", dialog, why + "; the salvage screen stays for you");
                return false;
            }
            plugin = dialog.getPlugin();
        } catch (Throwable t) {
            ruinsDialog = null;
            Audit.error("refused", "ruins loot on " + who + ": could not check the salvage screen, it stays for you", t);
            return false;
        }
        ruinsDialog = null;
        ruinsPlanet = null;
        Audit.info("ruins loot", who + ": Begin salvage operations");
        GameClick.option(plugin, "Begin salvage operations", "salSalvage");
        return true;
    }

    /** Why Begin is not clicked on the ruins' salvage cost screen, or null. */
    static String whyNotBegin(InteractionDialogAPI dialog, SectorEntityToken planet) {
        if (dialog.getInteractionTarget() != planet) return "the dialog shows something else";
        if (!(dialog.getPlugin() instanceof RuleBasedDialog)) return "the dialog is not the game's rule dialog";
        OptionPanelAPI o = dialog.getOptionPanel();
        List<?> all = o.getSavedOptionList();
        int n = all == null ? 0 : all.size();
        if (n != 2 || !o.hasOption("salSalvage") || !o.hasOption(LEAVE)) {
            return "the screen is not the salvage cost screen (" + n + " options)";
        }
        Map<String, MemoryAPI> mm = ((RuleBasedDialog) dialog.getPlugin()).getMemoryMap();
        String acc = RuleProbe.bestForOption(dialog, mm, "salSalvage");
        if (!"sal_optionCheckAccidents".equals(acc)) return "Begin salvage would run " + acc + " instead of sal_optionCheckAccidents";
        String perf = RuleProbe.bestForOption(dialog, mm, "salPerform");
        if (!"sal_salvageOptionSelected".equals(perf)) return "the salvage would run " + perf + " instead of sal_salvageOptionSelected";
        return null;
    }

    private static boolean leaveFrame(InteractionDialogAPI current, BattleDriver driver) {
        InteractionDialogAPI dialog = leaveDialog;
        leaveDialog = null;
        // Closed already (all the pods taken: vanilla closes it): nothing to do.
        if (current != dialog) return false;
        String who = "(unknown)";
        InteractionDialogPlugin plugin;
        try {
            if (!Settings.lootLeave()) return false;
            SectorEntityToken target = dialog.getInteractionTarget();
            who = Audit.name(target);
            String why = whyNotLeave(dialog, target);
            if (why != null) {
                driver.stopOnce("back to space", dialog, "after the loot screen, " + why + "; the dialog stays for you");
                return false;
            }
            plugin = dialog.getPlugin();
        } catch (Throwable t) {
            Audit.error("refused", "back to space on " + who + ": could not check the screen after the loot, it stays for you", t);
            return false;
        }
        Audit.info("back to space", who + ": after the loot screen, Leave (the pods left stay in space)");
        GameClick.option(plugin, "Leave", LEAVE);
        return true;
    }

    /** Why Leave is not clicked on the pods menu after its loot screen, or null. */
    static String whyNotLeave(InteractionDialogAPI dialog, SectorEntityToken target) {
        if (target == null || !Entities.CARGO_PODS.equals(target.getCustomEntityType())) return "the dialog shows something else";
        if (!(dialog.getPlugin() instanceof RuleBasedDialog)) return "the dialog is not the game's rule dialog";
        if (!dialog.getOptionPanel().hasOption(LEAVE)) return "there is no Leave on the screen";
        return null;
    }
}
