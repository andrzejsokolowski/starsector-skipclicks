package skipclicks.rulecmd;

import java.util.List;

import com.fs.starfarer.api.Global;
import com.fs.starfarer.api.campaign.CampaignFleetAPI;
import com.fs.starfarer.api.campaign.InteractionDialogAPI;
import com.fs.starfarer.api.combat.EngagementResultAPI;
import com.fs.starfarer.api.fleet.FleetMemberAPI;
import com.fs.starfarer.api.impl.campaign.BattleAutoresolverPluginImpl;
import com.fs.starfarer.api.impl.campaign.FleetEncounterContext;
import com.fs.starfarer.api.impl.campaign.FleetInteractionDialogPluginImpl;

/**
 * Vanilla's autoresolved pursuit, copied line for line from the ship picker's callback in
 * FleetInteractionDialogPluginImpl.optionSelected, case AUTORESOLVE_PURSUE (starfarer.api.jar, 0.98a-RC8), up to (not
 * including) its last call, backFromEngagement(result), which AutoPursuit makes. The only change: the picker's
 * selection is the ships AutoPursuit picked. The callback sits in an anonymous class of the fleet dialog, so it cannot
 * be called; its protected helpers are replaced by what they do: addText(s) = textPanel.addParagraph(s), and
 * getString("pursuitAutoresolve") = the string from strings.json (it has no $token to replace).
 *
 * This is the game's code, run as the game runs it: nothing here catches anything.
 */
final class VanillaPursuit {

    private VanillaPursuit() {}

    static EngagementResultAPI resolve(InteractionDialogAPI dialog, FleetInteractionDialogPluginImpl fid,
                                       List<FleetMemberAPI> members) {
        FleetEncounterContext context = (FleetEncounterContext) fid.getContext();
        BattleAutoresolverPluginImpl resolver = new BattleAutoresolverPluginImpl(context.getBattle());
        resolver.resolvePlayerPursuit(context, members);
        if (resolver.getResult() == null) return null;
        dialog.getTextPanel().addParagraph(Global.getSettings().getString("fleetInteractionDialog", "pursuitAutoresolve"));
        if (context.getBattle() != null) {
            CampaignFleetAPI player = Global.getSector().getPlayerFleet(); // unused, as in vanilla
            CampaignFleetAPI ally = null;
            float alliedFP = 0;
            for (CampaignFleetAPI curr : context.getBattle().getPlayerSide()) {
                if (!curr.isPlayerFleet() && !curr.getFleetData().getMembersListCopy().isEmpty() &&
                        !curr.isStationMode()) {
                    if (ally == null) ally = curr;
                    alliedFP += ally.getFleetPoints();
                }
            }
            float playerFP = 0f;
            for (FleetMemberAPI member : members) {
                playerFP += member.getFleetPointCost();
            }
            float damage = 0f;
            for (FleetMemberAPI member : resolver.getResult().getLoserResult().getDisabled()) {
                damage += member.getFleetPointCost();
            }
            for (FleetMemberAPI member : resolver.getResult().getLoserResult().getDestroyed()) {
                damage += member.getFleetPointCost();
            }
            float total = playerFP + alliedFP;
            if (total < 1) total = 1;
            context.setPlayerFPHullDamageToEnemies(context.getPlayerFPHullDamageToEnemies() + damage * playerFP / total);
            if (ally != null && alliedFP > 0) {
                context.setAllyFPHullDamageToEnemies(context.getAllyFPHullDamageToEnemies() + damage * alliedFP / total);
            }
        }
        return resolver.getResult();
    }
}
