package skipclicks.rulecmd;

import java.util.Random;

import com.fs.starfarer.api.impl.campaign.ids.Commodities;
import com.fs.starfarer.api.impl.campaign.rulecmd.salvage.SalvageEntity;
import com.fs.starfarer.api.util.Misc;
import com.fs.starfarer.api.util.WeightedRandomPicker;

/**
 * The salvage accident of one scavenge of a debris field, as vanilla's private SalvageEntity.checkAccidents (0.98a)
 * rolls it, with the same random stream: Misc.getRandom(field seed, 175), first nextFloat() against the chance,
 * second for the loss value, then the same WeightedRandomPicker for crew or heavy machinery until the loss value is
 * reached, then the non-combat crew loss multiplier (int truncation, at least 1) and the caps at what the fleet has.
 * No game state is read or written here.
 */
public final class DebrisAccident {

    /** What vanilla removes from the cargo (its "losses" cargo) and what it reports (capped at what the fleet has). */
    public final int crewRemoved;
    public final int machineryRemoved;
    public final int crewReported;
    public final int machineryReported;
    /** The chance that was rolled against. */
    public final float chance;

    private DebrisAccident(float chance, int crewRemoved, int machineryRemoved, int crewReported, int machineryReported) {
        this.chance = chance;
        this.crewRemoved = crewRemoved;
        this.machineryRemoved = machineryRemoved;
        this.crewReported = crewReported;
        this.machineryReported = machineryReported;
    }

    /** True when vanilla would stop on the damage report. Vanilla still removes the losses when both reports are 0. */
    public boolean reported() {
        return crewReported > 0 || machineryReported > 0;
    }

    /** SalvageEntity.getAccidentProbability for a field of this density. */
    public static float chance(float density) {
        float p = 0.2f + 0.8f * (1f - density);
        if (p > 0.9f) p = 0.9f;
        return p;
    }

    /** SalvageEntity.getDebrisReqMult for a field of this radius (bandWidthInEngine). */
    public static float reqMult(float radius) {
        float f = (radius - SalvageEntity.FIELD_RADIUS_FOR_BASE_REQ)
                / (float) (SalvageEntity.FIELD_RADIUS_FOR_MAX_REQ - SalvageEntity.FIELD_RADIUS_FOR_BASE_REQ);
        if (f < 0) f = 0;
        if (f > 1) f = 1;
        return 1f + (SalvageEntity.FIELD_RADIUS_MAX_REQ_MULT - 1f) * f;
    }

    /** SalvageEntity.computeRequiredToSalvage for a debris field: crew. */
    public static int requiredCrew(float radius) {
        return Math.round((int) (SalvageEntity.BASE_CREW * reqMult(radius)) / 10f) * 10;
    }

    /** SalvageEntity.computeRequiredToSalvage for a debris field: heavy machinery. */
    public static int requiredMachinery(float radius) {
        return Math.round((int) (SalvageEntity.BASE_MACHINERY * reqMult(radius)) / 10f) * 10;
    }

    /**
     * @param fieldSeed the field's $salvageSeed (0 = unseeded: vanilla then uses the shared Misc.random)
     * @param crew crew in the fleet's cargo, as vanilla reads it (CargoAPI.getCrew)
     * @param machinery heavy machinery in the cargo (getCommodityQuantity)
     * @param crewLossMult the fleet's Stats.NON_COMBAT_CREW_LOSS_MULT
     * @param crewPrice base price of crew, machineryPrice of heavy machinery (CommoditySpecAPI.getBasePrice)
     * @return null when no accident happens
     */
    public static DebrisAccident roll(long fieldSeed, float density, float baseDensity, float radius,
                                      float crew, float machinery, float crewLossMult,
                                      float crewPrice, float machineryPrice) {
        float chance = chance(density);
        Random random = Misc.getRandom(fieldSeed, 175);
        if (random.nextFloat() > chance) return null;

        float reqCrew = requiredCrew(radius);
        float reqMachinery = requiredMachinery(radius);

        float fCrew = crew / reqCrew;
        if (fCrew < 0) fCrew = 0;
        if (fCrew > 1) fCrew = 1;
        float fMachinery = machinery / reqMachinery;
        if (fMachinery < 0) fMachinery = 0;
        if (fMachinery > 1) fMachinery = 1;

        float lossValue = reqCrew * fCrew * 5f;
        lossValue += (1f - density / baseDensity) * 500f;
        lossValue *= 0.5f + random.nextFloat();

        WeightedRandomPicker<String> lossPicker = new WeightedRandomPicker<String>(random);
        lossPicker.add(Commodities.CREW, 10f + 100f * (1f - fMachinery));
        lossPicker.add(Commodities.HEAVY_MACHINERY, 10f + 100f * fMachinery);

        int crewPicked = 0;
        int machineryPicked = 0;
        float loss = 0;
        while (loss < lossValue) {
            String id = lossPicker.pick();
            if (Commodities.CREW.equals(id)) {
                loss += crewPrice;
                crewPicked++;
            } else {
                loss += machineryPrice;
                machineryPicked++;
            }
        }

        int crewLost = crewPicked;
        if (crewLost > 0) {
            crewLost = (int) (crewLost * crewLossMult);
            if (crewLost < 1) crewLost = 1;
        }
        int crewRemoved = crewLost;
        int machineryLost = machineryPicked;
        if (crewLost > crew) crewLost = (int) crew;
        if (machineryLost > machinery) machineryLost = (int) machinery;
        return new DebrisAccident(chance, crewRemoved, machineryPicked, crewLost, machineryLost);
    }
}
