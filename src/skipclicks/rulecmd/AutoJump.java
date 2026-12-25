package skipclicks.rulecmd;

import java.util.HashMap;
import java.util.List;
import java.util.Map;

import com.fs.starfarer.api.Global;
import com.fs.starfarer.api.campaign.CampaignUIAPI;
import com.fs.starfarer.api.campaign.InteractionDialogAPI;
import com.fs.starfarer.api.campaign.InteractionDialogPlugin;
import com.fs.starfarer.api.campaign.JumpPointAPI;
import com.fs.starfarer.api.campaign.OptionPanelAPI;
import com.fs.starfarer.api.campaign.SectorEntityToken;
import com.fs.starfarer.api.impl.campaign.JumpPointInteractionDialogPluginImpl;

import skipclicks.Settings;

/**
 * Autopilot (A) jumps through jump points without asking, and answers "Turn the transponder on and then jump"
 * automatically when entering a populated system with the transponder off.
 *
 * How autopilot (A) is represented in Starsector:
 *   !ui.isFollowingDirectCommand() && ui.getUltimateCourseTarget() != null
 * Direct-clicking a jump point (or flying manually) sets followingDirectCommand = true, so manual jumps stay 100%
 * vanilla.
 *
 * Cooperation with other mods:
 * - QoLPack's qolp_TranspoffderListener only turns the transponder off in reportCurrentLocationChanged when entering
 *   hyperspace (curr.isHyperspace()). We only click vanilla's JUMP_CONFIRM_TURN_TRANSPONDER_ON when entering a
 *   populated star system (!target.getContainingLocation().isHyperspace()). Zero conflict.
 * - Burn Keeper only arms on Emergency Burn / Transverse Jump, never on jump-point transit. Zero conflict.
 * - Only acts on vanilla's JumpPointInteractionDialogPluginImpl with a single non-wormhole exit, so custom mod or
 *   quest jump-point dialogs, wormholes, unstable jump points, out-of-fuel screens and multi-exit jump points stay
 *   manual.
 *
 * The options are found by the dialog plugin's own option ids (its private enum OptionId, read with Class.forName
 * and getEnumConstants, no java.lang.reflect) and OptionPanelAPI.hasOption. The entries of getSavedOptionList() are
 * the panel's own records (text, data, color, tooltip), never the ids, so that list is only counted.
 */
final class AutoJump {

    private AutoJump() {}

    static void onDialog(InteractionDialogAPI dialog, BattleDriver driver) {
        onDialog(dialog, driver, Settings.autoJump(), Settings.autoJumpTransponder());
    }

    /** The same, with the settings given. */
    static void onDialog(InteractionDialogAPI dialog, BattleDriver driver, boolean autoJumpOn, boolean autoTransponderOn) {
        if (!autoJumpOn || dialog == null || driver == null || driver.jumpOff) return;
        InteractionDialogPlugin plugin;
        String who = "(jump-point)";
        Object jump1 = null;
        Object turnOn = null;
        try {
            plugin = dialog.getPlugin();
            if (plugin == null || plugin.getClass() != JumpPointInteractionDialogPluginImpl.class) return;
            if (driver.finished.contains(plugin)) return;
            if (!isAutopilotOn()) return;

            SectorEntityToken target = dialog.getInteractionTarget();
            if (!(target instanceof JumpPointAPI)) return;
            JumpPointAPI jp = (JumpPointAPI) target;
            if (jp.isWormhole()) return;
            if (jp.getDestinations() == null || jp.getDestinations().size() != 1) return;

            who = Audit.name(target);
            OptionPanelAPI o = dialog.getOptionPanel();
            if (o == null) return;
            Map<String, Object> ids = optionIds(plugin);
            if (ids == null) {
                driver.stopOnce("auto jump", dialog, "could not read the jump-point dialog's option ids");
                return;
            }
            jump1 = findInitialJumpOption(o, ids);
            if (jump1 == null) {
                turnOn = findTransponderConfirmOption(o, ids);
                if (turnOn == null || !autoTransponderOn) return;
            }
        } catch (Throwable t) {
            driver.giveUp("auto jump", dialog, t);
            return;
        }

        if (jump1 != null) {
            boolean hid = false;
            try {
                dialog.setOpacity(0f);
                dialog.setBackgroundDimAmount(0f);
                hid = true;
            } catch (Throwable ignored) {
            }
            Audit.info("auto jump", "autopilot jump through " + who);
            GameClick.option(plugin, null, jump1);

            // Check whether JumpPointInteractionDialogPluginImpl transitioned to the transponder prompt
            // (populated system with transponder off) or jumped immediately.
            Object confirmTurnOn = null;
            boolean onTransponderPrompt = false;
            try {
                OptionPanelAPI o = dialog.getOptionPanel();
                Map<String, Object> ids = optionIds(plugin);
                confirmTurnOn = o == null || ids == null ? null : findTransponderConfirmOption(o, ids);
                onTransponderPrompt = confirmTurnOn != null;
            } catch (Throwable t) {
                if (hid) restoreVisibility(dialog);
                driver.giveUp("auto jump", dialog, t);
                return;
            }

            if (onTransponderPrompt) {
                if (autoTransponderOn) {
                    Audit.info("auto jump", "transponder on + jump through " + who);
                    driver.finished.add(plugin);
                    GameClick.option(plugin, null, confirmTurnOn);
                } else {
                    if (hid) restoreVisibility(dialog);
                    driver.finished.add(plugin);
                    driver.stopOnce("auto jump", dialog, "transponder prompt left for you (setting off)");
                }
            } else {
                driver.finished.add(plugin);
            }
            return;
        }

        // Already on the transponder confirmation screen (e.g. oneClickJumpPoints clicked JUMP_1 first).
        try {
            dialog.setOpacity(0f);
            dialog.setBackgroundDimAmount(0f);
        } catch (Throwable ignored) {
        }
        Audit.info("auto jump", "transponder on + jump through " + who);
        driver.finished.add(plugin);
        GameClick.option(plugin, null, turnOn);
    }

    static boolean isAutopilotOn() {
        CampaignUIAPI ui = Global.getSector() == null ? null : Global.getSector().getCampaignUI();
        return ui != null && !ui.isFollowingDirectCommand() && ui.getUltimateCourseTarget() != null;
    }

    private static volatile Map<String, Object> cachedIds;
    private static volatile Class<?> cachedFor;

    /**
     * The dialog plugin's own option ids by name (vanilla's private enum JumpPointInteractionDialogPluginImpl.OptionId),
     * or null. Class.forName and Class.getEnumConstants are java.lang.Class, which the game allows in mods.
     */
    static Map<String, Object> optionIds(InteractionDialogPlugin plugin) {
        Class<?> pc = plugin.getClass();
        if (pc == cachedFor && cachedIds != null) return cachedIds;
        try {
            Class<?> c = Class.forName(pc.getName() + "$OptionId", false, pc.getClassLoader());
            Object[] all = c.getEnumConstants();
            if (all == null) return null;
            Map<String, Object> m = new HashMap<>();
            for (Object e : all) m.put(((Enum<?>) e).name(), e);
            cachedIds = m;
            cachedFor = pc;
            return m;
        } catch (Throwable t) {
            return null;
        }
    }

    /** JUMP_1 iff the screen shows exactly two options, JUMP_1 and LEAVE. */
    static Object findInitialJumpOption(OptionPanelAPI o, Map<String, Object> ids) {
        List<?> opts = o.getSavedOptionList(); // the panel's own records: only counted
        if (opts == null || opts.size() != 2) return null;
        Object jump1 = ids.get("JUMP_1");
        Object leave = ids.get("LEAVE");
        if (jump1 == null || leave == null || !o.hasOption(jump1) || !o.hasOption(leave)) return null;
        return jump1;
    }

    /** JUMP_CONFIRM_TURN_TRANSPONDER_ON iff the screen shows exactly the three transponder options. */
    static Object findTransponderConfirmOption(OptionPanelAPI o, Map<String, Object> ids) {
        List<?> opts = o.getSavedOptionList(); // the panel's own records: only counted
        if (opts == null || opts.size() != 3) return null;
        Object turnOn = ids.get("JUMP_CONFIRM_TURN_TRANSPONDER_ON");
        Object keepOff = ids.get("JUMP_CONFIRM");
        Object leave = ids.get("LEAVE");
        if (turnOn == null || keepOff == null || leave == null) return null;
        if (!o.hasOption(turnOn) || !o.hasOption(keepOff) || !o.hasOption(leave)) return null;
        return turnOn;
    }

    private static void restoreVisibility(InteractionDialogAPI dialog) {
        try {
            dialog.setOpacity(1f);
            dialog.setBackgroundDimAmount(0.5f);
        } catch (Throwable ignored) {
        }
    }
}
