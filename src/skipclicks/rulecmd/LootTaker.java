package skipclicks.rulecmd;

import java.util.ArrayList;
import java.util.List;
import java.util.Map;

import com.fs.starfarer.api.Global;
import com.fs.starfarer.api.campaign.CargoAPI;
import com.fs.starfarer.api.campaign.CargoStackAPI;
import com.fs.starfarer.api.util.Misc;

/**
 * "R, G" on a loot screen (Take all, then Confirm), only when everything fits.
 *
 * What the game's loot screen does (com.fs.starfarer.ui.newui.classsuper.showLoot, com.fs.starfarer.coreui.p and
 * com.fs.starfarer.campaign.ui.class, 0.98a): showLoot runs every ShowLootListener, then copies loot into a temporary
 * storage submarket (BaseSubmarketPlugin.addAllCargo). Take all moves every stack from that submarket to your cargo
 * (fuel only up to your free tanks on the first press); Confirm / closeCoreUI copies what is left in the submarket back
 * into loot, turns any non-empty remainder into cargo pods (reportPlayerDidNotTakeCargo, when generatePods is true),
 * and calls the screen's CoreInteractionListener (the fleet dialog's or SalvageEntity's, which gives XP and closes the
 * dialog). If cargo, fuel or crew berths end over capacity, the screen warns ("chmLootOverCapacity").
 *
 * Here: takeInListener runs inside LootRecorder.reportAboutToShowLootToPlayer, AFTER all other mods' ShowLootListeners
 * and BEFORE showLoot copies loot into the submarket. If the whole loot fits (no capacity would be exceeded, no ship in
 * it), it moves to your cargo and clears loot so the submarket copy is empty (zero pods on closeCoreUI). Otherwise loot
 * is untouched and the game shows the normal loot screen. Same loot, same listener, same XP.
 * One difference, logged nowhere in the game: the confirm reports an empty transaction instead of the items taken;
 * no listener in this install reads it on these two screens (vanilla's PlayerFleetPersonnelTracker reads it only for
 * cargo pods; CodexUnlocker's and SotF's are empty).
 */
final class LootTaker {

    private LootTaker() {}

    /** Why the loot does not fit, or null when it does. */
    static String whyNot(CargoAPI player, CargoAPI loot) {
        if (loot.getMothballedShips() != null && !loot.getMothballedShips().getMembersListCopy().isEmpty()) {
            return "there are ships in the loot";
        }
        float space = 0f;
        for (CargoStackAPI stack : loot.getStacksCopy()) {
            if (!stack.isNull()) space += stack.getCargoSpace();
        }
        List<String> over = new ArrayList<>();
        float spaceAfter = player.getSpaceUsed() + space;
        if (spaceAfter > player.getMaxCapacity() + 0.01f) {
            over.add("cargo " + Audit.num(Math.round(spaceAfter)) + " / " + Audit.num(Math.round(player.getMaxCapacity())));
        }
        float fuelAfter = player.getFuel() + loot.getFuel();
        if (fuelAfter > player.getMaxFuel() + 0.01f) {
            over.add("fuel " + Audit.num(Math.round(fuelAfter)) + " / " + Audit.num(Math.round(player.getMaxFuel())));
        }
        float crewAfter = player.getTotalPersonnel() + loot.getTotalPersonnel();
        if (crewAfter > player.getMaxPersonnel() + 0.01f) {
            over.add("crew and marines " + Audit.num(Math.round(crewAfter)) + " / "
                    + Audit.num(Math.round(player.getMaxPersonnel())));
        }
        if (over.isEmpty()) return null;
        return "taking it all would be over capacity (" + String.join(", ", over) + ")";
    }

    /**
     * Called from LootRecorder.reportAboutToShowLootToPlayer: moves the whole loot into player cargo and clears loot
     * when it fits, or leaves loot untouched when it does not. Returns true when taken (the caller then closes the
     * empty loot screen with GameClick.confirmLoot after optionSelected returns).
     * Failure paths: every step here is caught; before loot moves, any failure leaves loot untouched; if loot cannot be
     * emptied after moving, it is removed back out of player cargo (MISMATCH if even that fails).
     */
    static boolean takeInListener(CargoAPI loot, String what, String who, int credits) {
        CargoAPI player;
        Map<String, Float> items;
        CargoAPI moved;
        try {
            player = Global.getSector().getPlayerFleet().getCargo();
            String why = whyNot(player, loot);
            if (why != null) {
                Audit.info("refused", what + " on " + who + ": stopped on the loot screen, " + why);
                return false;
            }
            items = Audit.contents(loot);
            moved = Audit.copy(loot);
        } catch (Throwable t) {
            Audit.error("refused", what + " on " + who + ": could not read the loot; the loot screen stays for you", t);
            return false;
        }
        Map<String, Float> before;
        try {
            before = Audit.contents(player);
            player.addAll(moved);
        } catch (Throwable t) {
            Audit.error("refused", what + " on " + who + ": could not take the loot; the loot screen stays for you", t);
            return false;
        }
        try {
            loot.clear();
        } catch (Throwable t) {
            try {
                player.removeAll(moved);
                Audit.error("refused", what + " on " + who + ": could not empty the loot screen; the loot was put back "
                        + "out of your cargo and stays on the screen for you", t);
            } catch (Throwable t2) {
                Audit.mismatch(what + " of " + who + ": the loot is in your cargo AND still on the loot screen ("
                        + Audit.describe(items) + "): do not take it again");
            }
            return false;
        }
        try {
            Map<String, Float> gained = Audit.minus(Audit.contents(player), before);
            if (!Audit.sameAfterAddAll(items, gained)) {
                Audit.mismatch(what + " of " + who + ": the loot screen held " + Audit.describe(items)
                        + ", your cargo gained " + Audit.describe(gained) + ": " + Audit.differences(items, gained));
            }
            Audit.info("battle loot", "took all the " + what + " of " + who + ": " + Audit.describe(items)
                    + (credits > 0 ? " (plus " + credits + " credits)" : "")
                    + "; cargo " + Audit.num(Math.round(player.getSpaceUsed())) + " / "
                    + Audit.num(Math.round(player.getMaxCapacity())));
            String msg = "Loot taken: " + shortList(moved);
            if (credits > 0) msg += " (+" + Misc.getDGSCredits(credits) + ")";
            Global.getSector().getCampaignUI().addMessage(msg);
        } catch (Throwable t) {
            Audit.error("battle loot", what + " of " + who + ": taken, but the log line or message failed", t);
        }
        return true;
    }

    /** "120 metals, 30 supplies, 2 more", for the campaign message. */
    static String shortList(CargoAPI loot) {
        List<CargoStackAPI> stacks = loot.getStacksCopy();
        if (stacks.isEmpty()) return "nothing";
        List<String> parts = new ArrayList<>();
        int n = 0;
        for (CargoStackAPI stack : stacks) {
            if (n++ == 3) break;
            parts.add(Math.round(stack.getSize()) + " " + stack.getDisplayName());
        }
        if (stacks.size() > 3) parts.add((stacks.size() - 3) + " more");
        return String.join(", ", parts);
    }
}
