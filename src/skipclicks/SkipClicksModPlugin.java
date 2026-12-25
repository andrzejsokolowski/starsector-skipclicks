package skipclicks;

import com.fs.starfarer.api.BaseModPlugin;
import com.fs.starfarer.api.Global;

import skipclicks.rulecmd.Audit;
import skipclicks.rulecmd.BackToSpace;
import skipclicks.rulecmd.BattleDriver;
import skipclicks.rulecmd.SurveyBlockers;

/**
 * Reads the rules that block the normal survey while the game loads, not in the first planet dialog. On every
 * game load, starts the transient helpers (BattleDriver, BackToSpace): nothing of this mod goes into the save.
 */
public final class SkipClicksModPlugin extends BaseModPlugin {

    @Override
    public void onApplicationLoad() {
        SurveyBlockers.load();
    }

    @Override
    public void onGameLoad(boolean newGame) {
        try {
            if (!Global.getSector().hasTransientScript(BattleDriver.class)) {
                Global.getSector().addTransientScript(new BattleDriver());
            }
        } catch (Throwable t) {
            Audit.error("loaded", "could not start the dialog helper; Skip Explore and the extras stay off", t);
        }
        try {
            BackToSpace.start();
        } catch (Throwable t) {
            Audit.error("loaded", "could not start the loot screen helper; it stays off", t);
        }
    }
}
