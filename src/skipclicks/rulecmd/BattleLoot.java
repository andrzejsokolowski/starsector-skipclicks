package skipclicks.rulecmd;

import java.util.Map;

import com.fs.starfarer.api.Global;
import com.fs.starfarer.api.campaign.CampaignFleetAPI;
import com.fs.starfarer.api.campaign.FleetEncounterContextPlugin.DataForEncounterSide;
import com.fs.starfarer.api.campaign.InteractionDialogAPI;
import com.fs.starfarer.api.campaign.InteractionDialogPlugin;
import com.fs.starfarer.api.campaign.OptionPanelAPI;
import com.fs.starfarer.api.campaign.RuleBasedDialog;
import com.fs.starfarer.api.campaign.SectorEntityToken;
import com.fs.starfarer.api.campaign.rules.MemoryAPI;
import com.fs.starfarer.api.impl.campaign.FleetEncounterContext;
import com.fs.starfarer.api.impl.campaign.FleetInteractionDialogPluginImpl;
import com.fs.starfarer.api.impl.campaign.FleetInteractionDialogPluginImpl.OptionId;
import com.fs.starfarer.api.impl.campaign.RuleBasedInteractionDialogPluginImpl;
import com.fs.starfarer.api.impl.campaign.ids.Entities;
import com.fs.starfarer.api.impl.campaign.ids.MemFlags;
import com.fs.starfarer.api.impl.campaign.terrain.DebrisFieldTerrainPlugin;
import com.fs.starfarer.api.impl.campaign.terrain.DebrisFieldTerrainPlugin.DebrisFieldParams;
import com.fs.starfarer.api.impl.campaign.terrain.DebrisFieldTerrainPlugin.DebrisFieldSource;
import com.fs.starfarer.api.util.Misc;

import skipclicks.Settings;

/**
 * After a won battle, back to space with the loot taken, on two dialogs:
 *
 * 1. The fleet dialog (vanilla's FleetInteractionDialogPluginImpl or a subclass on AutoPursuit.FLEET_DIALOGS), after its
 *    winningPath (0.98a). Each screen is recognised by its exact options (OptionPanelAPI.hasOption and the count):
 *    - [Pick through the wreckage] alone: clicked; the loot screen it opens is taken whole if it fits (LootRecorder /
 *      LootTaker, inside reportAboutToShowLootToPlayer so the screen's submarket copy is empty and zero pods spawn),
 *      then closed with closeCoreUI() through the fleet dialog's own listener (after-battle XP, cleanup, dismiss);
 *    - [Leave] alone, after a battle you won, with your fleet still valid (no loot): clicked;
 *    - [Consider ship recovery, Continue]: stops (the default: recovery is a real choice). With the setting "Continue
 *      without recovering", Continue is clicked unless ships of YOUR fleet were lost in this encounter (vanilla asks
 *      for a confirmation then, and those ships would be gone for good);
 *    - [Continue] after victory triggers (a mission or story reacted to the fight), [Continue] after a reputation hit:
 *      stops; anything else (pursuit choices, a new engagement, reinforcements, a mod's option): not touched.
 * 2. The temporary debris field a battle leaves (DebrisFieldSource.BATTLE, lastsDays < 1000 - permanent worldgen
 *    battlefield fields such as Tahlan's Lethia/Rubicon are left alone), opened with Scavenge (QoL Pack's "Scavenge As
 *    You Fly" opens it on its own; this mod's Assess skip then shows the cost screen): on the cost screen with exactly
 *    [Begin salvage operations, Leave] and vanilla's salSalvage / salPerform rules, Begin is clicked; the loot screen
 *    is taken whole if it fits (the salvage's own listener then closes the dialog); "nothing of value found" + [Leave]
 *    after that click: Leave. Hostile fleets nearby, defenders, a find, a mod's salvage rule, the accident report
 *    (when its skip is off), other debris fields: not touched.
 *
 * Every step is one the game would run on your click; nothing is skipped inside it. QoL Pack only opens the debris
 * dialog, this mod's rules skip Assess and the accident report, this class clicks Begin and takes the loot: each
 * step has one owner.
 */
public final class BattleLoot {

    /** Vanilla's own permanent-vs-temporary debris cutoff (SalvageEntity.showDebrisDescription, DebrisFieldTerrainPlugin). */
    static final float PERMANENT_DAYS = 1000f;

    private BattleLoot() {}

    /** True when this helper takes the loot of this fleet dialog, so BattleLootPatch must leave the wreckage to it. */
    public static boolean handles(InteractionDialogPlugin plugin) {
        return Settings.battleLoot() && AutoPursuit.isFleetDialog(plugin);
    }

    enum Screen { LOOT, RECOVERY, LEAVE, TRIGGERS, REPUTATION, DEBRIS_BEGIN, DEBRIS_NOTHING }

    static void frame(InteractionDialogAPI dialog, BattleDriver driver) {
        frame(dialog, driver, Settings.battleLoot(), Settings.battleDebris(), Settings.recoveryStops());
    }

    /** The same, with the settings given. */
    static void frame(InteractionDialogAPI dialog, BattleDriver driver, boolean fleetOn, boolean debrisOn,
                      boolean recoveryStops) {
        InteractionDialogPlugin plugin;
        Screen screen = null;
        String who = "(unknown)";
        int credits = 0;
        try {
            plugin = dialog.getPlugin();
            if (driver.finished.contains(plugin)) return;
            if (AutoPursuit.isFleetDialog(plugin)) {
                if (!fleetOn) return;
                FleetInteractionDialogPluginImpl fid = (FleetInteractionDialogPluginImpl) plugin;
                screen = fleetScreen(dialog, fid, driver, recoveryStops);
                if (screen == Screen.LOOT || screen == Screen.LEAVE) {
                    credits = creditsOf(fid);
                }
            } else if (plugin != null && plugin.getClass() == RuleBasedInteractionDialogPluginImpl.class) {
                if (!debrisOn) return;
                screen = debrisScreen(dialog, driver);
            }
            if (screen == null) return;
            who = Audit.name(dialog.getInteractionTarget());
        } catch (Throwable t) {
            driver.giveUp("battle loot", dialog, t);
            return;
        }
        switch (screen) {
            case LOOT:
                Audit.info("battle loot", "after the battle with " + who + ": Pick through the wreckage");
                driver.finished.add(plugin);
                clickAndTake(dialog, plugin, "Pick through the wreckage", OptionId.CONTINUE_LOOT, "battle loot", who, credits);
                break;
            case RECOVERY:
                Audit.info("battle loot", "after the battle with " + who + ": Continue without recovering ships "
                        + "(setting \"" + Settings.RECOVERY_CONTINUE + "\"; no ship of your fleet was lost)");
                GameClick.option(plugin, "Continue", OptionId.RECOVERY_CONTINUE);
                break;
            case LEAVE:
                Audit.info("battle loot", "after the battle with " + who + ": no loot, Leave"
                        + (credits > 0 ? " (" + credits + " credits recovered)" : ""));
                if (credits > 0) {
                    try {
                        Global.getSector().getCampaignUI().addMessage(
                                "Recovered " + Misc.getDGSCredits(credits) + " from the wreckage", Misc.getHighlightColor());
                    } catch (Throwable ignored) {
                    }
                }
                driver.finished.add(plugin);
                GameClick.option(plugin, "Leave", OptionId.LEAVE);
                break;
            case DEBRIS_BEGIN:
                driver.debrisBegun = true;
                Audit.info("battle loot", "battle debris " + who + ": Begin salvage operations");
                if (clickAndTake(dialog, plugin, "Begin salvage operations", "salSalvage", "debris salvage", who, 0)) {
                    driver.finished.add(plugin);
                }
                break;
            case DEBRIS_NOTHING:
                Audit.info("battle loot", "battle debris " + who + ": nothing of value found, Leave");
                driver.finished.add(plugin);
                GameClick.option(plugin, "Leave", "defaultLeave");
                break;
            default:
                break;
        }
    }

    private static int creditsOf(FleetInteractionDialogPluginImpl fid) {
        try {
            Object ctx = fid.getContext();
            if (ctx instanceof FleetEncounterContext) return ((FleetEncounterContext) ctx).getCreditsLooted();
        } catch (Throwable ignored) {
        }
        return 0;
    }

    /** The fleet dialog's screen, or null to leave it alone (logging the stops once). */
    static Screen fleetScreen(InteractionDialogAPI dialog, FleetInteractionDialogPluginImpl fid, BattleDriver driver,
                              boolean recoveryStops) {
        OptionPanelAPI o = dialog.getOptionPanel();
        int n = o.getSavedOptionList().size();
        if (n < 1 || n > 2) return null;
        if (n == 1 && o.hasOption(OptionId.CONTINUE_LOOT)) return Screen.LOOT;
        if (n == 1 && o.hasOption(OptionId.CONTINUE_FROM_VICTORY_TRIGGERS)) {
            driver.stopOnce("battle loot", dialog, "a mission or story reacted to the battle (its Continue is yours)");
            return null;
        }
        if (n == 1 && o.hasOption(OptionId.CONTINUE_LEAVE)) {
            driver.stopOnce("battle loot", dialog, "a reputation change after the battle (its Continue is yours)");
            return null;
        }
        FleetEncounterContext context = (FleetEncounterContext) fid.getContext();
        if (n == 2 && o.hasOption(OptionId.RECOVERY_SELECT) && o.hasOption(OptionId.RECOVERY_CONTINUE)) {
            if (recoveryStops) {
                driver.stopOnce("battle loot", dialog, "ships can be recovered (setting \"" + Settings.RECOVERY_STOP + "\")");
                return null;
            }
            if (ownLosses(context)) {
                driver.stopOnce("battle loot", dialog, "ships of your fleet were lost in this fight: recovering them is yours");
                return null;
            }
            return Screen.RECOVERY;
        }
        if (n == 1 && o.hasOption(OptionId.LEAVE)) {
            // Leave alone also ends a lost fight, a fight with no battle, a friendly fleet's dialog: only after a win.
            if (context.getLastEngagementOutcome() == null || !context.didPlayerWinMostRecentBattleOfEncounter()) return null;
            if (!Global.getSector().getPlayerFleet().isValidPlayerFleet()) {
                driver.stopOnce("battle loot", dialog, "your fleet has no ship left");
                return null;
            }
            return Screen.LEAVE;
        }
        return null;
    }

    /** Any ship of your side lost (disabled or destroyed) in this encounter: then recovery stays yours. */
    static boolean ownLosses(FleetEncounterContext context) {
        CampaignFleetAPI player = Global.getSector().getPlayerFleet();
        DataForEncounterSide data = context.getDataFor(player);
        return data == null || !data.getOwnCasualties().isEmpty();
    }

    /** The battle debris field's screens, or null. */
    static Screen debrisScreen(InteractionDialogAPI dialog, BattleDriver driver) {
        SectorEntityToken target = dialog.getInteractionTarget();
        if (target == null || !Entities.DEBRIS_FIELD_SHARED.equals(target.getCustomEntityType())) return null;
        Object field = target.getMemoryWithoutUpdate().get(MemFlags.SALVAGE_DEBRIS_FIELD);
        if (!(field instanceof DebrisFieldTerrainPlugin)) return null;
        DebrisFieldParams params = ((DebrisFieldTerrainPlugin) field).getParams();
        if (params == null || params.source != DebrisFieldSource.BATTLE || params.lastsDays >= PERMANENT_DAYS) return null;
        OptionPanelAPI o = dialog.getOptionPanel();
        int n = o.getSavedOptionList().size();
        if (n == 2 && o.hasOption("salSalvage") && o.hasOption("defaultLeave") && !driver.debrisBegun) {
            if (dialog.getPlugin() instanceof RuleBasedDialog) {
                Map<String, MemoryAPI> mm = ((RuleBasedDialog) dialog.getPlugin()).getMemoryMap();
                String acc = RuleProbe.bestForOption(dialog, mm, "salSalvage");
                if (!"sal_optionCheckAccidents".equals(acc)) {
                    driver.stopOnce("battle loot", dialog, "Begin salvage would run " + acc
                            + " instead of sal_optionCheckAccidents");
                    return null;
                }
                String perf = RuleProbe.bestForOption(dialog, mm, "salPerform");
                if (!"sal_salvageOptionSelected".equals(perf)) {
                    driver.stopOnce("battle loot", dialog, "salvage would run " + perf
                            + " instead of sal_salvageOptionSelected");
                    return null;
                }
            }
            return Screen.DEBRIS_BEGIN;
        }
        if (n == 1 && o.hasOption("defaultLeave") && driver.debrisBegun) return Screen.DEBRIS_NOTHING;
        return null;
    }

    /**
     * Clicks the option that opens a loot screen. LootRecorder takes the loot inside reportAboutToShowLootToPlayer
     * (when it fits) BEFORE the loot panel copies it into its temporary storage submarket; then, once the click
     * returns, confirmLoot (closeCoreUI) closes the empty loot screen with zero pods and runs the screen's listener.
     */
    static boolean clickAndTake(InteractionDialogAPI dialog, InteractionDialogPlugin plugin, String text, Object option,
                                String what, String who, int credits) {
        LootRecorder recorder;
        try {
            recorder = LootRecorder.start(dialog, what, who, credits);
        } catch (Throwable t) {
            Audit.error("refused", what + " on " + who + ": could not watch for the loot screen; nothing was clicked", t);
            return false;
        }
        try {
            GameClick.option(plugin, text, option);
        } finally {
            recorder.stop();
        }
        if (recorder.screens == 0) {
            Audit.info("battle loot", what + " of " + who + ": no loot screen opened (nothing found, or another "
                    + "screen came first); the dialog stays as the game drew it");
            return false;
        }
        if (recorder.screens > 1) {
            Audit.warn("refused", what + " on " + who + ": " + recorder.screens + " loot screens opened at once; "
                    + "the last one stays for you");
            return false;
        }
        if (!recorder.taken) return false;
        GameClick.confirmLoot(dialog);
        return true;
    }
}
