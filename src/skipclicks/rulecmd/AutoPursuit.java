package skipclicks.rulecmd;

import java.util.ArrayList;
import java.util.Collections;
import java.util.Comparator;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;

import com.fs.starfarer.api.Global;
import com.fs.starfarer.api.campaign.BattleAPI;
import com.fs.starfarer.api.campaign.InteractionDialogAPI;
import com.fs.starfarer.api.campaign.InteractionDialogPlugin;
import com.fs.starfarer.api.campaign.OptionPanelAPI;
import com.fs.starfarer.api.combat.EngagementResultAPI;
import com.fs.starfarer.api.fleet.FleetMemberAPI;
import com.fs.starfarer.api.impl.campaign.FleetEncounterContext;
import com.fs.starfarer.api.impl.campaign.FleetInteractionDialogPluginImpl;
import com.fs.starfarer.api.impl.campaign.FleetInteractionDialogPluginImpl.OptionId;
import com.fs.starfarer.api.util.Misc;

import skipclicks.Settings;

/**
 * "Auto pursuit", next to vanilla's "Order your second-in-command to handle it".
 *
 * It sends the ships vanilla's picker would let you pick, chosen by this rule, then runs vanilla's own pursuit with
 * them (the same code as the picker's Ok: FleetInteractionDialogPluginImpl, case AUTORESOLVE_PURSUE, 0.98a): same
 * resolver, same rolls, same deployment cost per ship sent, same bookkeeping.
 *
 * The rule (see BattleAutoresolverPluginImpl): the advantage is capped at
 * 10x; past the cap, more ships add nothing but their cost. So: the ships with the most CR left first, until your
 * side's strength reaches 10 x margin x the fleeing strength (margin 1.36 by default: a 0.85 roll on your side against
 * a 1.15 roll on theirs is 1.35x apart), then any ship whose removal still keeps that target is dropped (smallest
 * first). If even every ship falls short, all of them go, and the dialog says so.
 */
public final class AutoPursuit {

    /** The option's data: an option id the fleet dialog never shows nor answers (see PursuitWrapper). */
    static final OptionId OPTION = OptionId.SELECTOR_CREW;
    static final String LABEL = "Auto pursuit";

    static String VANILLA_FID = "com.fs.starfarer.api.impl.campaign.FleetInteractionDialogPluginImpl";
    static final String NEX_FID = "exerelin.campaign.battle.NexFleetInteractionDialogPluginImpl";
    /**
     * The fleet dialogs whose pursuit screen is vanilla's. Nexerelin's runs every normal fleet encounter here; vanilla's
     * own class runs the fights other code starts with its own config (derelict defenders, station fights, missions);
     * plus thin bounty/faction subclasses in this install that inherit vanilla's pursuit flow unchanged.
     * Any other subclass is a mod's own screen and is left alone. BattleLoot uses this list too, and SkipEasyCombat
     * keeps its own (SkipOption.DIALOGS).
     */
    static final Set<String> FLEET_DIALOGS = new HashSet<>(java.util.Arrays.asList(
            VANILLA_FID,
            NEX_FID,
            "data.campaign.DANexVirtuousFleetInteractionDialogPluginImpl",
            "data.campaign.DAVirtuousFleetInteractionDialogPluginImpl",
            "org.magiclib.bounty.MagicBountyFleetInteractionDialogPlugin",
            "data.scripts.campaign.SWP_IBBInteractionDialogPlugin",
            // Ruthless Sector puts one of these in place of the dialogs above, for every fleet. They only add its
            // bookkeeping to backFromEngagement.
            "ruthless_sector.campaign.FleetInteractionDialogPlugin",
            "ruthless_sector.campaign.NexCompatibleFleetInteractionDialogPlugin",
            "ruthless_sector.campaign.MagicBountyCompatibleInteractionDialogPlugin",
            "ruthless_sector.campaign.SwpCompatibleFleetInteractionDialogPlugin",
            "ruthless_sector.campaign.ThiCompatibleFleetInteractionDialogPlugin",
            // In place of vanilla's when Nexerelin is not installed. (Exotica Technologies 2.1.1 has such a class too,
            // but never registers it: its fights run on vanilla's.)
            "uncappedrecovery.UncappedFleetInteractionDialogPlugin"
    ));

    private AutoPursuit() {}

    static boolean isFleetDialog(InteractionDialogPlugin plugin) {
        return plugin instanceof FleetInteractionDialogPluginImpl && FLEET_DIALOGS.contains(plugin.getClass().getName());
    }

    /**
     * Where the Auto pursuit option goes: a fleet dialog of the list, except vanilla's class while Nexerelin runs
     * (Nexerelin's per-frame BattleForceJoinHelper watches vanilla-class fleet dialogs by their plugin's class, and
     * the wrapper would hide that dialog from it for a screen; Nexerelin's own dialog it ignores).
     */
    static boolean isPursuitDialog(InteractionDialogPlugin plugin) {
        if (!isFleetDialog(plugin)) return false;
        if (!VANILLA_FID.equals(plugin.getClass().getName())) return true;
        try {
            return !Global.getSettings().getModManager().isModEnabled("nexerelin");
        } catch (Throwable t) {
            return false;
        }
    }

    // ------------------------------------------------------------------------------------------------ the plan

    static final class Plan {
        final List<FleetMemberAPI> sent;
        final int candidates;
        final float fleeing;
        final float yours;
        final float target;
        final boolean enough;
        final Map<FleetMemberAPI, Float> strength;

        Plan(List<FleetMemberAPI> sent, int candidates, float fleeing, float yours, float target, boolean enough,
             Map<FleetMemberAPI, Float> strength) {
            this.sent = sent;
            this.candidates = candidates;
            this.fleeing = fleeing;
            this.yours = yours;
            this.target = target;
            this.enough = enough;
            this.strength = strength;
        }

        /** The advantage with every ship at its expected strength (the cap is 10). */
        float expected() {
            return Math.min(10f, yours / fleeing);
        }

        /** The advantage if every ship sent rolls 0.85 and every fleeing ship 1.15. */
        float worst() {
            return Math.min(10f, yours * 0.85f / (fleeing * 1.15f));
        }
    }

    /** The ships to send, by the rule above. Throws on anything unexpected (the caller catches). */
    static Plan plan(FleetInteractionDialogPluginImpl fid, float margin) {
        FleetEncounterContext context = (FleetEncounterContext) fid.getContext();
        BattleAPI battle = context.getBattle();
        PursuitPlanner planner = new PursuitPlanner(battle);

        // The picker's own list (getPursuitCapablePlayerShips: not allied, not civilian), and only the ships the picker
        // lets you click (com.fs.starfarer.ui.newui.newsuper.fleetMemberClicked: canBeDeployedForCombat()).
        final Map<FleetMemberAPI, Float> strength = new HashMap<>();
        final Map<FleetMemberAPI, Float> cr = new HashMap<>();
        List<FleetMemberAPI> candidates = new ArrayList<>();
        for (FleetMemberAPI m : fid.getPursuitCapablePlayerShips()) {
            if (!m.canBeDeployedForCombat()) continue;
            candidates.add(m);
            strength.put(m, PursuitPlanner.nominal(m));
            cr.put(m, m.getRepairTracker().getCR());
        }
        // Most CR left first; then the stronger ship; then the fleet's own order (the sort is stable).
        Collections.sort(candidates, new Comparator<FleetMemberAPI>() {
            @Override
            public int compare(FleetMemberAPI a, FleetMemberAPI b) {
                int c = Float.compare(cr.get(b), cr.get(a));
                if (c != 0) return c;
                return Float.compare(strength.get(b), strength.get(a));
            }
        });

        float fleeing = planner.fleeing();
        float target = 10f * margin * fleeing;
        List<FleetMemberAPI> sent = new ArrayList<>();
        float yours = 0f;
        for (FleetMemberAPI m : candidates) {
            sent.add(m);
            yours = planner.yours(sent);
            if (yours >= target) break;
        }
        boolean enough = !sent.isEmpty() && yours >= target;
        if (enough && sent.size() > 1) {
            // Drop every ship the target does not need, the smallest first (ties: lower CR first, so the higher-CR
            // ship is kept); keep the CR order for the rest.
            List<FleetMemberAPI> bySize = new ArrayList<>(sent);
            Collections.sort(bySize, new Comparator<FleetMemberAPI>() {
                @Override
                public int compare(FleetMemberAPI a, FleetMemberAPI b) {
                    int c = Float.compare(strength.get(a), strength.get(b));
                    if (c != 0) return c;
                    return Float.compare(cr.get(a), cr.get(b));
                }
            });
            for (FleetMemberAPI m : bySize) {
                if (sent.size() <= 1) break;
                List<FleetMemberAPI> without = new ArrayList<>(sent);
                without.remove(m);
                float s = planner.yours(without);
                if (s >= target) {
                    sent = without;
                    yours = s;
                }
            }
        }
        return new Plan(sent, candidates.size(), fleeing, yours, target, enough, strength);
    }

    // ------------------------------------------------------------------------------------------------ texts

    static String pct(float cr) {
        return Math.round(cr * 100f) + "%";
    }

    static String x(float advantage) {
        if (advantage >= 9.995f) return "10x";
        return String.format(Locale.ROOT, "%.1fx", advantage);
    }

    static String ship(FleetMemberAPI m) {
        String hull = "";
        try {
            hull = m.getHullSpec().getHullName();
        } catch (Throwable ignored) {
        }
        return m.getShipName() + " (" + (hull == null || hull.isEmpty() ? "" : hull + ", ") + "CR "
                + pct(m.getRepairTracker().getCR()) + ")";
    }

    static String ships(List<FleetMemberAPI> list) {
        List<String> parts = new ArrayList<>();
        for (FleetMemberAPI m : list) parts.add(ship(m));
        return String.join(", ", parts);
    }

    /** The dialog text: who goes. */
    static String summary(Plan p) {
        String text = "Sent " + p.sent.size() + " of " + p.candidates + (p.candidates == 1 ? " ship: " : " ships: ")
                + ships(p.sent) + ".";
        return p.enough ? text : text + " Not enough to catch them all for sure.";
    }

    static String tooltip(Plan p) {
        if (p.sent.isEmpty()) return "None of your combat ships is ready to deploy.";
        return "Sends " + ships(p.sent) + "."
                + (p.enough ? "" : " Not enough to catch them all for sure.")
                + " Costs the same combat readiness as sending them yourself.";
    }

    // ------------------------------------------------------------------------------------------------ the screen

    /**
     * BattleDriver, once per frame: keeps the wrapper exactly where the option is (always, even after an error), and
     * offers the option on vanilla's pursuit screen (unless this dialog had an error: offerOff).
     */
    static void frame(InteractionDialogAPI dialog, BattleDriver driver, boolean offerOff) {
        boolean enabled = Settings.autoPursuit();
        frame(dialog, driver, offerOff, enabled, enabled ? Settings.autoPursuitMargin() : Settings.DEFAULT_MARGIN);
    }

    /** The same, with the settings given. */
    static void frame(InteractionDialogAPI dialog, BattleDriver driver, boolean offerOff, boolean enabled, float margin) {
        try {
            InteractionDialogPlugin plugin = dialog.getPlugin();
            OptionPanelAPI options = dialog.getOptionPanel();
            if (plugin instanceof PursuitWrapper) {
                // The screen moved on without a click on Auto pursuit (the option is gone): the fleet dialog goes back.
                if (!options.hasOption(OPTION)) ((PursuitWrapper) plugin).restore();
                return;
            }
            if (!options.hasOption(OptionId.AUTORESOLVE_PURSUE)) return;
            if (!isPursuitDialog(plugin)) {
                if (enabled && !offerOff && plugin instanceof FleetInteractionDialogPluginImpl) {
                    driver.stopOnce("pursuit", dialog, "skipped on fleet dialog class " + plugin.getClass().getName());
                }
                return;
            }
            // UAF's Solvernia dreadnought strike adds an option whose confirmation dialog casts dialog.getPlugin()
            // straight to FleetInteractionDialogPluginImpl (without going through optionSelected); never wrap it.
            if (options.hasOption("uaf_solvi_guns_fire")) return;
            FleetInteractionDialogPluginImpl fid = (FleetInteractionDialogPluginImpl) plugin;
            if (options.hasOption(OPTION)) {
                // The option is still up after a click on another one that left this screen (Transfer command, or a
                // cancelled ship picker): refresh its tooltip in case the flagship changed, then route clicks again.
                try {
                    Plan plan = plan(fid, margin);
                    options.setTooltip(OPTION, tooltip(plan));
                    options.setEnabled(OPTION, !plan.sent.isEmpty());
                } catch (Throwable ignored) {
                }
                dialog.setPlugin(new PursuitWrapper(dialog, fid));
                return;
            }
            if (offerOff || !enabled) return;
            Plan plan = plan(fid, margin);
            dialog.setPlugin(new PursuitWrapper(dialog, fid));
            try {
                options.addOption(LABEL, OPTION, Misc.getHighlightColor(), tooltip(plan));
                if (plan.sent.isEmpty()) options.setEnabled(OPTION, false);
                Audit.info("pursuit offer", Audit.name(dialog.getInteractionTarget()) + ": offered (" + plan.sent.size()
                        + " of " + plan.candidates + " ships, expected " + x(plan.expected()) + ")");
            } catch (Throwable t) {
                // The wrapper stays only if the option made it onto the screen.
                if (!options.hasOption(OPTION)) dialog.setPlugin(fid);
                throw t;
            }
        } catch (Throwable t) {
            driver.giveUp("pursuit", dialog, t);
        }
    }

    /**
     * A click on Auto pursuit (from PursuitWrapper). The plan is this mod's: if it fails, the screen stays, the
     * option is switched off and vanilla's option is still there. Then the pursuit itself, exactly as vanilla's
     * picker's Ok runs it, with the fleet dialog back as the plugin first; from there on it is the game's code.
     */
    static void click(PursuitWrapper wrapper, String optionText) {
        InteractionDialogAPI dialog = wrapper.dialog;
        FleetInteractionDialogPluginImpl fid = wrapper.inner;
        Plan plan;
        String who = "(unknown)";
        try {
            who = Audit.name(dialog.getInteractionTarget());
            plan = plan(fid, Settings.autoPursuitMargin());
            if (plan.sent.isEmpty()) {
                dialog.getOptionPanel().setEnabled(OPTION, false);
                Audit.info("refused", "pursuit on " + who + ": no ship can be sent (none ready to deploy)");
                return;
            }
        } catch (Throwable t) {
            Audit.error("refused", "pursuit on " + who + ": could not pick the ships; the option is switched off, "
                    + "Order your second-in-command still works", t);
            try {
                dialog.getOptionPanel().setEnabled(OPTION, false);
            } catch (Throwable ignored) {
            }
            return;
        }
        try {
            wrapper.restore();
        } catch (Throwable t) {
            Audit.error("refused", "pursuit on " + who + ": could not hand the dialog back; the screen stays", t);
            return;
        }
        String summary = null;
        try {
            summary = summary(plan);
            if (optionText != null) dialog.addOptionSelectedText(OPTION);
            dialog.getTextPanel().addPara(summary);
        } catch (Throwable t) {
            Audit.error("pursuit", "could not write the ships sent into the dialog; the pursuit goes on", t);
        }
        try {
            String list;
            try {
                list = ships(plan.sent);
            } catch (Throwable e) {
                list = "?";
            }
            Audit.info("pursuit", who + ": sent " + plan.sent.size() + " of " + plan.candidates + " ("
                    + list + "); strength " + num(plan.yours) + " vs fleeing "
                    + num(plan.fleeing) + ", target " + num(plan.target) + " (10 x margin "
                    + String.format(Locale.ROOT, "%.2f", Settings.autoPursuitMargin()) + "): " + (plan.enough ? "enough" : "SHORT, all sent")
                    + ", expected advantage " + x(plan.expected()) + ", worst rolls " + x(plan.worst()));
        } catch (Throwable ignored) {
        }

        // From here, the game's own pursuit: vanilla's picker callback (VanillaPursuit), then the fleet dialog's own
        // backFromEngagement. Their exceptions go up exactly as when you click Ok in vanilla's ship picker.
        EngagementResultAPI result = VanillaPursuit.resolve(dialog, fid, plan.sent);
        if (result == null) {
            Audit.warn("pursuit", who + ": the game's resolver gave no result (both sides at strength 0); nothing happened");
            return;
        }
        try {
            Audit.info("pursuit", who + ": " + result.getLoserResult().getDisabled().size() + " fleeing ship(s) caught, "
                    + result.getLoserResult().getRetreated().size() + " escaped");
        } catch (Throwable ignored) {
        }
        fid.backFromEngagement(result);
    }

    static String num(float v) {
        return String.format(Locale.ROOT, "%.1f", v);
    }
}
