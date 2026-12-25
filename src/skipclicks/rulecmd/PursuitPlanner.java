package skipclicks.rulecmd;

import java.util.ArrayList;
import java.util.List;

import com.fs.starfarer.api.campaign.BattleAPI;
import com.fs.starfarer.api.fleet.FleetMemberAPI;
import com.fs.starfarer.api.impl.campaign.BattleAutoresolverPluginImpl;
import com.fs.starfarer.api.util.Misc;

/**
 * The game's own pursuit arithmetic, without its dice, for planning which ships to send.
 *
 * Vanilla's "Order your second-in-command to handle it" runs BattleAutoresolverPluginImpl.resolvePlayerPursuit
 * (starfarer.api.jar, 0.98a): computeDataForFleet sums each combat-ready ship's strength, the ships you send x8, your
 * allies x1, your other ships 0; every CoreAutoresolveListener may then change the total (Nexerelin's does, on four
 * special fleets); the advantage is your total / the fleeing total, capped at 10x. Each ship's strength is
 * computeDataForMember's: Misc.getMemberStrength(member, true, true, true) (hull, quality, captain), times a random
 * 0.85-1.15, at least 0.25; civilian ships count in a pursuit.
 *
 * This class IS that resolver (a subclass, in pursuit mode) with one change: computeDataForMember keeps the game's
 * own data (combat-ready, shields) and replaces the random strength by its expected value, the same
 * Misc.getMemberStrength call without the 0.85-1.15 factor. The fleet totals then come from the game's own
 * computeDataForFleet, listeners included. Nothing is resolved here: the real pursuit is vanilla's resolver, untouched.
 */
final class PursuitPlanner extends BattleAutoresolverPluginImpl {

    PursuitPlanner(BattleAPI battle) {
        super(battle);
        playerPursuitAutoresolveMode = true;
    }

    @Override
    protected FleetMemberAutoresolveData computeDataForMember(FleetMemberAPI member) {
        FleetMemberAutoresolveData data = super.computeDataForMember(member);
        if (data.combatReady) data.strength = nominal(member);
        return data;
    }

    /** A ship's strength in the pursuit, without the random 0.85-1.15. */
    static float nominal(FleetMemberAPI member) {
        return Math.max(Misc.getMemberStrength(member, true, true, true), 0.25f);
    }

    /** The fleeing side's strength, as resolveEngagement uses it (at least 0.1). */
    float fleeing() {
        playerShipsToDeploy = new ArrayList<>();
        return floor(computeDataForFleet(two).fightingStrength);
    }

    /** Your side's strength with these ships sent (x8) and your allies (x1), as resolveEngagement uses it. */
    float yours(List<FleetMemberAPI> sent) {
        playerShipsToDeploy = new ArrayList<>(sent);
        return floor(computeDataForFleet(one).fightingStrength);
    }

    private static float floor(float strength) {
        return strength <= 0.1f ? 0.1f : strength;
    }
}
