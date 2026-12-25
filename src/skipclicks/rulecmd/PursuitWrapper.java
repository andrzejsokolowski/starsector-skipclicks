package skipclicks.rulecmd;

import java.util.Map;

import com.fs.starfarer.api.campaign.events.CampaignEventPlugin;
import com.fs.starfarer.api.campaign.InteractionDialogAPI;
import com.fs.starfarer.api.campaign.InteractionDialogPlugin;
import com.fs.starfarer.api.campaign.RuleBasedDialog;
import com.fs.starfarer.api.campaign.rules.MemoryAPI;
import com.fs.starfarer.api.combat.EngagementResultAPI;
import com.fs.starfarer.api.impl.campaign.FleetInteractionDialogPluginImpl;

/**
 * Routes a click on "Auto pursuit" to this mod while that option is on the screen.
 *
 * The fleet dialog (FleetInteractionDialogPluginImpl, and Nexerelin's subclass that runs here) answers only its own
 * options, and no rule or listener sees its clicks; the game sends a click to the dialog's plugin
 * (com.fs.starfarer.ui.newui.classsuper: plugin.optionSelected(text, data)). So while the pursuit screen shows the
 * Auto pursuit option, the dialog's plugin is this thin wrapper; it hands every call to the fleet dialog unchanged.
 * Any click other than Auto pursuit puts the fleet dialog back as the plugin FIRST, then passes the click on, so from
 * that click on everything runs exactly as without this mod. BattleDriver also puts it back as soon as the option
 * is gone from the screen. Nothing is saved.
 *
 * The option's data is OptionId.SELECTOR_CREW, an option id the fleet dialog never shows nor answers (its
 * optionSelected has no case for it, 0.98a): if a click on it ever reached the fleet dialog directly, nothing would
 * happen, and hovering it is safe (optionMousedOver casts the data to an OptionId).
 */
final class PursuitWrapper implements InteractionDialogPlugin, RuleBasedDialog {

    final InteractionDialogAPI dialog;
    final FleetInteractionDialogPluginImpl inner;

    PursuitWrapper(InteractionDialogAPI dialog, FleetInteractionDialogPluginImpl inner) {
        this.dialog = dialog;
        this.inner = inner;
    }

    /** Puts the fleet dialog back as the dialog's plugin (if this wrapper is still the plugin). */
    void restore() {
        if (dialog.getPlugin() == this) dialog.setPlugin(inner);
    }

    @Override
    public void optionSelected(String optionText, Object optionData) {
        if (optionData == AutoPursuit.OPTION) {
            AutoPursuit.click(this, optionText);
            return;
        }
        try {
            restore();
        } catch (Throwable t) {
            Audit.error("refused", "pursuit: could not hand the dialog back before " + optionData
                    + "; the click goes on to the fleet dialog", t);
        }
        GameClick.option(inner, optionText, optionData);
    }

    @Override
    public void optionMousedOver(String optionText, Object optionData) {
        inner.optionMousedOver(optionText, optionData);
    }

    @Override
    public void init(InteractionDialogAPI dialog) {
        inner.init(dialog);
    }

    @Override
    public void advance(float amount) {
        inner.advance(amount);
    }

    @Override
    public void backFromEngagement(EngagementResultAPI battleResult) {
        inner.backFromEngagement(battleResult);
    }

    @Override
    public Object getContext() {
        return inner.getContext();
    }

    @Override
    public Map<String, MemoryAPI> getMemoryMap() {
        return inner.getMemoryMap();
    }

    @Override
    public void notifyActivePersonChanged() {
        inner.notifyActivePersonChanged();
    }

    @Override
    public void setActiveMission(CampaignEventPlugin mission) {
        inner.setActiveMission(mission);
    }

    @Override
    public void updateMemory() {
        inner.updateMemory();
    }

    @Override
    public void reinit(boolean withContinueOnRuleFound) {
        inner.reinit(withContinueOnRuleFound);
    }
}
