package skipclicks.rulecmd;

import java.util.Collections;
import java.util.HashSet;
import java.util.IdentityHashMap;
import java.util.Set;

import com.fs.starfarer.api.EveryFrameScript;
import com.fs.starfarer.api.Global;
import com.fs.starfarer.api.campaign.InteractionDialogAPI;

/**
 * The dialog helper. A transient script (added on every game load, never saved) that looks at the
 * open interaction dialog once per frame and acts only on the screens it knows:
 *
 *   - fleet dialog pursuit screen (Auto pursuit) and post-battle wreckage / battle-debris salvage back to space;
 *   - vanilla jump-point dialog while autopilot (A) is active (auto jump in/out + auto turn transponder on when
 *     asked on entering a populated system).
 *
 * Failure policy (as the rest of the mod): this mod's own checks catch everything and leave the screen as the game
 * drew it, logged once per dialog; the game's code run by a click is the click itself, so its exceptions go up exactly
 * as from a real click.
 */
public final class BattleDriver implements EveryFrameScript {

    private InteractionDialogAPI dialog = null;
    /** Stop messages already logged for the current dialog (once each, not once per frame). */
    private final Set<String> logged = new HashSet<>();
    /**
     * Dialog plugins on which this mod made a closing click (Leave, the wreckage, the salvage, auto jump).
     */
    final Set<Object> finished = Collections.newSetFromMap(new IdentityHashMap<Object, Boolean>());
    /** This mod clicked "Begin salvage operations" on the current dialog (for the "nothing found" Leave). */
    boolean debrisBegun = false;
    /** An unexpected error in this mod's checks on the current dialog: that feature is off until the dialog closes. */
    boolean pursuitOff = false;
    boolean lootOff = false;
    boolean jumpOff = false;

    @Override
    public boolean isDone() {
        return false;
    }

    @Override
    public boolean runWhilePaused() {
        return true;
    }

    @Override
    public void advance(float amount) {
        InteractionDialogAPI current;
        try {
            current = Global.getSector().getCampaignUI().getCurrentInteractionDialog();
        } catch (Throwable t) {
            return;
        }
        if (current != dialog) {
            dialog = current;
            logged.clear();
            finished.clear();
            debrisBegun = false;
            pursuitOff = false;
            lootOff = false;
            jumpOff = false;
        }
        // a Skip Explore click waits for this frame (it also drops one whose dialog closed).
        SKC_Salvage.frame(current);
        // back to space after a loot screen, and Fast survey on to the ruins' loot.
        if (BackToSpace.frame(current, this)) return;
        if (current == null) return;
        AutoJump.onDialog(current, this);
        AutoPursuit.frame(current, this, pursuitOff);
        if (!lootOff) BattleLoot.frame(current, this);
    }

    /** Logs a refusal once for this dialog; true the first time. */
    boolean stopOnce(String what, InteractionDialogAPI on, String why) {
        String key = what + "|" + why;
        if (!logged.add(key)) return false;
        Audit.info("refused", what + " on " + Audit.name(on.getInteractionTarget()) + ": " + why);
        return true;
    }

    /** An unexpected error in this mod's own checks: logged once, then this dialog is left to the player. */
    void giveUp(String what, InteractionDialogAPI on, Throwable t) {
        boolean first;
        if ("pursuit".equals(what)) {
            first = !pursuitOff;
            pursuitOff = true;
        } else if ("auto jump".equals(what)) {
            first = !jumpOff;
            jumpOff = true;
        } else {
            first = !lootOff;
            lootOff = true;
        }
        if (!first) return;
        String who = "(unknown)";
        try {
            who = Audit.name(on.getInteractionTarget());
        } catch (Throwable ignored) {
        }
        Audit.error("refused", what + " on " + who + ": could not read the screen; it stays as the game drew it, "
                + "and " + what + " is left to you in this dialog", t);
    }
}
