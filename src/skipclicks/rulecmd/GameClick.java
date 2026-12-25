package skipclicks.rulecmd;

import com.fs.starfarer.api.campaign.InteractionDialogAPI;
import com.fs.starfarer.api.campaign.InteractionDialogPlugin;

/**
 * The two "clicks" the after-battle helper makes, kept apart from this mod's own steps because they ARE the
 * player's clicks, run by the game's code: nothing here catches anything (an exception goes up exactly as from the
 * button).
 *
 * - An option: the game's option panel calls the dialog plugin's optionSelected(text, data) on a click
 *   (com.fs.starfarer.ui.newui.B.actionPerformed -> classsuper: plugin.optionSelected, 0.98a; options with a
 *   confirmation open a confirm box instead, and none of the options clicked here has one).
 * - The loot screen's Confirm: VisualPanelAPI.closeCoreUI() -> the core UI's dismiss, which confirms the loot
 *   screen's transaction and calls its listener (com.fs.starfarer.ui.newui.for.dismiss, 0.98a).
 */
final class GameClick {

    private GameClick() {}

    static void option(InteractionDialogPlugin plugin, String text, Object data) {
        plugin.optionSelected(text, data);
    }

    static void confirmLoot(InteractionDialogAPI dialog) {
        dialog.getVisualPanel().closeCoreUI();
    }
}
