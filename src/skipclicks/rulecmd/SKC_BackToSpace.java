package skipclicks.rulecmd;

import java.util.List;
import java.util.Map;

import com.fs.starfarer.api.campaign.InteractionDialogAPI;
import com.fs.starfarer.api.campaign.rules.MemoryAPI;
import com.fs.starfarer.api.impl.campaign.rulecmd.BaseCommandPlugin;
import com.fs.starfarer.api.util.Misc.Token;

/**
 * SKC_BackToSpace podsMenu: run by rule skc_podsLeaveAfterLoot on CargoPodsOptionsUpdate, which the pods'
 * own loot-screen listener fires when the screen closes (CargoPods.openCargo, 0.98a). See BackToSpace. Never blocks
 * the game's rules: it always answers true and only arms a Leave for the next frame.
 */
public class SKC_BackToSpace extends BaseCommandPlugin {

    @Override
    public boolean execute(String ruleId, InteractionDialogAPI dialog, List<Token> params, Map<String, MemoryAPI> memoryMap) {
        try {
            String command = params.isEmpty() ? "" : params.get(0).getString(memoryMap);
            if ("podsMenu".equals(command)) BackToSpace.podsMenu(dialog);
        } catch (Throwable t) {
            Audit.error("refused", "back to space: could not read the pods menu; it stays for you", t);
        }
        return true;
    }
}
