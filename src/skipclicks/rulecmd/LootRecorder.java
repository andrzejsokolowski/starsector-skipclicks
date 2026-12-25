package skipclicks.rulecmd;

import java.util.List;

import com.fs.starfarer.api.Global;
import com.fs.starfarer.api.campaign.CargoAPI;
import com.fs.starfarer.api.campaign.InteractionDialogAPI;
import com.fs.starfarer.api.campaign.listeners.ShowLootListener;

/**
 * One-shot transient listener that takes a loot screen's items right before the game builds the loot panel.
 *
 * Why it MUST run inside reportAboutToShowLootToPlayer (and NOT after showLoot returns):
 * com.fs.starfarer.ui.newui.classsuper.showLoot (0.98a) runs:
 *   1. ListenerUtil.reportAboutToShowLootToPlayer(loot, this);
 *   2. new p(...) -> new com.fs.starfarer.campaign.ui.class(...) -> submarket.getPlugin().addAllCargo(loot),
 *      which COPIES every stack of loot into a fake storage submarket's separate CargoData.
 * Later, closeCoreUI() -> dismiss(0) -> confirmTransaction() -> twConfirm() overwrites loot from that submarket copy
 * and calls reportPlayerDidNotTakeCargo(loot) when generatePods is true (true for both battle loot and SalvageEntity).
 * Clearing loot AFTER showLoot returns leaves the submarket copy full, so closing the screen would spawn floating cargo
 * pods with a duplicate copy of all the loot!
 *
 * By registering this listener transient right before the click, it sits at the end of ListenerManager's listener list
 * (after every other mod's ShowLootListener: IndEvo, UAF, VIC, armaa, BlueprintIntel, EISBlueprintIntel) and runs
 * BEFORE the loot panel copies loot into the submarket. If another listener was added after ours during the click, it
 * refuses and leaves the screen untouched for the player. If everything fits, loot is moved to player cargo and cleared
 * here, so the submarket copy is empty and closeCoreUI() spawns zero pods while still running the screen's listener.
 */
final class LootRecorder implements ShowLootListener {

    private final InteractionDialogAPI dialog;
    private final String what;
    private final String who;
    private final int credits;
    private boolean listening = true;
    boolean taken = false;
    int screens = 0;

    private LootRecorder(InteractionDialogAPI dialog, String what, String who, int credits) {
        this.dialog = dialog;
        this.what = what;
        this.who = who;
        this.credits = credits;
    }

    /** Registers a one-shot listener for this dialog; throws if it cannot. */
    static LootRecorder start(InteractionDialogAPI dialog, String what, String who, int credits) {
        LootRecorder r = new LootRecorder(dialog, what, who, credits);
        Global.getSector().getListenerManager().addListener(r, true);
        return r;
    }

    void stop() {
        listening = false;
        Throwable failure = null;
        for (int attempt = 0; attempt < 2; attempt++) {
            try {
                Global.getSector().getListenerManager().removeListener(this);
                failure = null;
                break;
            } catch (Throwable t) {
                failure = t;
            }
        }
        if (failure != null) {
            Audit.error("battle loot", "could not unregister the loot listener (it is inert now and gone at the next "
                    + "game load)", failure);
        }
    }

    @Override
    public void reportAboutToShowLootToPlayer(CargoAPI loot, InteractionDialogAPI d) {
        if (!listening || d != dialog || loot == null) return;
        screens++;
        if (screens > 1) return;
        try {
            List<ShowLootListener> all = Global.getSector().getListenerManager().getListeners(ShowLootListener.class);
            if (all == null || all.isEmpty() || all.get(all.size() - 1) != this) {
                Audit.warn("refused", what + " on " + who + ": another loot listener sits after this mod; "
                        + "the loot screen stays for you");
                return;
            }
            taken = LootTaker.takeInListener(loot, what, who, credits);
        } catch (Throwable t) {
            taken = false;
            Audit.error("refused", what + " on " + who + ": could not check or take the loot; the loot screen stays for you", t);
        }
    }
}
