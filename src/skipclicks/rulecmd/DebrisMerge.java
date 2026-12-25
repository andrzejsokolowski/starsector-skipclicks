package skipclicks.rulecmd;

import java.util.ArrayList;
import java.util.Collections;
import java.util.HashMap;
import java.util.IdentityHashMap;
import java.util.List;
import java.util.Map;
import java.util.Random;
import java.util.Set;

import com.fs.starfarer.api.Global;
import com.fs.starfarer.api.campaign.CampaignFleetAPI;
import com.fs.starfarer.api.campaign.CampaignTerrainAPI;
import com.fs.starfarer.api.campaign.CargoAPI;
import com.fs.starfarer.api.campaign.FleetDataAPI;
import com.fs.starfarer.api.campaign.InteractionDialogAPI;
import com.fs.starfarer.api.campaign.LocationAPI;
import com.fs.starfarer.api.campaign.SectorEntityToken;
import com.fs.starfarer.api.campaign.listeners.ListenerUtil;
import com.fs.starfarer.api.campaign.listeners.ShowLootListener;
import com.fs.starfarer.api.campaign.rules.MemKeys;
import com.fs.starfarer.api.campaign.rules.MemoryAPI;
import com.fs.starfarer.api.combat.MutableStat;
import com.fs.starfarer.api.combat.MutableStat.StatMod;
import com.fs.starfarer.api.impl.campaign.ids.Commodities;
import com.fs.starfarer.api.impl.campaign.ids.Entities;
import com.fs.starfarer.api.impl.campaign.ids.MemFlags;
import com.fs.starfarer.api.impl.campaign.ids.Stats;
import com.fs.starfarer.api.impl.campaign.ids.Tags;
import com.fs.starfarer.api.impl.campaign.procgen.SalvageEntityGenDataSpec;
import com.fs.starfarer.api.impl.campaign.procgen.SalvageEntityGenDataSpec.DropData;
import com.fs.starfarer.api.impl.campaign.procgen.themes.SalvageEntityGeneratorOld;
import com.fs.starfarer.api.impl.campaign.rulecmd.salvage.SalvageEntity;
import com.fs.starfarer.api.impl.campaign.rulecmd.salvage.SalvageGenFromSeed;
import com.fs.starfarer.api.impl.campaign.rulecmd.salvage.special.BaseSalvageSpecial;
import com.fs.starfarer.api.impl.campaign.terrain.DebrisFieldTerrainPlugin;
import com.fs.starfarer.api.impl.campaign.terrain.DebrisFieldTerrainPlugin.DebrisFieldParams;
import com.fs.starfarer.api.impl.campaign.terrain.DebrisFieldTerrainPlugin.DebrisFieldSource;
import com.fs.starfarer.api.util.Misc;
import com.fs.starfarer.api.util.Misc.Token;

/**
 * Folds the debris field that a salvaged station, probe or habitat leaves behind into its loot, as one fair scavenge.
 *
 * Vanilla SalvageEntity.performSalvage shows the loot and then calls convertToDebrisField, which spawns a
 * PLAYER_SALVAGE debris field. Scavenging that field later (ScavengeAbility builds a debris_field_shared target with
 * the field's memory; the shared spec gets the field's drops) runs the field's own dialog: defenders roll, hostile
 * check, Explore/Assess, salvage finds, the cost screen, the accident roll, then performSalvage with the loot
 * listeners. FIELD_SALVAGE_FRACTION_PER_ATTEMPT is 1, so one scavenge takes all of it.
 *
 * What the merge does (until 1.1.1 it computed the loot and XP but skipped the accident, the loot listeners and
 * the field's own path):
 * 1. prepare(), on "Begin salvage operations", before the salvage runs. Works out the field vanilla will spawn (seed,
 *    size, drops), its accident roll (DebrisAccident: vanilla's math and random stream, with the crew and machinery the
 *    fleet has now) and its loot after that accident. Checks the field's own dialog path on a stand-in target
 *    (SalvageGenFromSeed for defenders, then every rule of FIELD_PATH) and that the salvage itself is vanilla's. If
 *    anything is not vanilla's routine, nothing is merged and the field is left for the player. Otherwise registers
 *    this object as a one-shot, transient loot listener. Nothing in the game has changed yet.
 * 2. reportAboutToShowLootToPlayer(), when the station's loot screen opens. The game calls the loot listeners (ours
 *    is registered last) and only then builds the screen from that cargo (com.fs.starfarer.ui.newui.classsuper
 *    .showLoot, 0.98a), so this is the last moment the screen's cargo can change. Here, in this order: the field's
 *    loot listeners run on the field's loot (IndEvo, UAF... as on the field's own loot screen, with the stand-in as
 *    target), the accident's losses are taken, the field's loot is added to the screen and checked. If any step
 *    fails, the screen and the losses are put back, and the field stays: the vanilla outcome.
 * 3. finish(), right after the salvage step (the field exists now). Removes the listener; if the field's loot is on
 *    the screen, removes the field it came from (the one irreversible step, last), gives the field's XP, writes the
 *    accident to the message log, and runs the conservation check: the loot screen against the station's screen as
 *    the game built it plus one scavenge of the field that actually spawned, recomputed from that field.
 * Every step is in the audit log (Audit, "SkipClicks: [merge ...]").
 */
final class DebrisMerge implements ShowLootListener {

    /** The vanilla rule each step of a leftover field's dialog must reach for the merge to go ahead. */
    static final String[][] FIELD_PATH = {
            {"OpenInteractionDialog", null, "sal_scavengeDebris"},
            {"SalvageCheckHostile", null, "sal_noHostileNearby"},
            {"DialogOptionSelected", "salExplore", "sal_noDefenders"},
            {"CheckSalvageSpecial", null, "sal_checkSpecialNoneFound"},
            {"BeginSalvage", null, "sal_showRatingAndCost"},
            {"DialogOptionSelected", "salSalvage", "sal_optionCheckAccidents"},
            {"DialogOptionSelected", "salPerform", "sal_salvageOptionSelected"},
            {"PostSalvagePerform", null, null},
    };

    /** Vanilla's rule for "salPerform" on the salvaged target itself: performSalvage, then the field spawns. */
    static final String VANILLA_PERFORM = "sal_salvageOptionSelected";

    private final InteractionDialogAPI dialog;
    private final SectorEntityToken entity;
    private final String who;
    private final LocationAPI location;
    private final Field field;
    /** The stand-in for the field's scavenge target (SalvageGenFromSeed already ran on it, as on the real one). */
    private final SectorEntityToken standIn;
    /** The field's loot before its loot listeners, from the cargo as it will be after the accident. */
    private final CargoAPI fieldLootBase;
    /** The field's seed when its loot screen would open (performSalvage rerolls it first). */
    private final long seedAfter;
    private final DebrisAccident accident;
    private final float crewBefore;
    private final float machineryBefore;
    private final float crewLossMult;
    private final Set<CampaignTerrainAPI> fieldsBefore;

    private boolean listening = false;
    /** The station's loot screen has opened (the listener was called for it). */
    private boolean seen = false;
    /** The field's loot is on the station's loot screen and the accident's losses are taken. */
    private boolean injected = false;
    private CargoAPI screen;
    private Map<String, Float> stationScreen;
    private Map<String, Float> fieldAdded;
    private float crewAtInject = Float.NaN;
    private float machineryAtInject = Float.NaN;

    private DebrisMerge(InteractionDialogAPI dialog, SectorEntityToken entity, Field field, SectorEntityToken standIn,
                        CargoAPI fieldLootBase, long seedAfter, DebrisAccident accident, float crewBefore,
                        float machineryBefore, float crewLossMult, Set<CampaignTerrainAPI> fieldsBefore) {
        this.dialog = dialog;
        this.entity = entity;
        this.who = Audit.name(entity);
        this.location = entity.getContainingLocation();
        this.field = field;
        this.standIn = standIn;
        this.fieldLootBase = fieldLootBase;
        this.seedAfter = seedAfter;
        this.accident = accident;
        this.crewBefore = crewBefore;
        this.machineryBefore = machineryBefore;
        this.crewLossMult = crewLossMult;
        this.fieldsBefore = fieldsBefore;
    }

    /** A leftover field: what convertToDebrisField(FIELD_CONTENT_MULTIPLIER_AFTER_SALVAGE) gives it, or a real one. */
    static final class Field {
        final float radius;
        final float density;
        final float baseDensity;
        final long baseSalvageXP;
        final long seed;
        final List<DropData> dropValue = new ArrayList<>();
        final List<DropData> dropRandom = new ArrayList<>();

        /** The field vanilla will spawn for this target. */
        Field(SectorEntityToken entity, SalvageEntityGenDataSpec spec, long seed) {
            float rating = spec.getSalvageRating();
            radius = 200f + rating * 400f;
            // valueMult 0.25 <= FIELD_CONTENT_MULTIPLIER_AFTER_SALVAGE, so the reduced density applies.
            density = 0.5f + rating * 0.5f;
            baseDensity = 1f; // DebrisFieldParams' constructor
            float xp = spec.getXpSalvage() * 0.25f;
            if (entity.hasSalvageXP()) xp = entity.getSalvageXP() * 0.25f;
            baseSalvageXP = xp >= 10 ? (long) xp : 0;
            this.seed = seed;
            float valueMult = SalvageEntity.FIELD_CONTENT_MULTIPLIER_AFTER_SALVAGE;
            // Vanilla adds value drops without the content multiplier (it adds data.clone(), not the scaled copy)
            // and random drops with it. Kept exactly so.
            for (DropData data : spec.getDropValue()) dropValue.add(data.clone());
            for (DropData data : spec.getDropRandom()) dropRandom.add(scaled(data, valueMult));
            for (DropData data : entity.getDropValue()) dropValue.add(data.clone());
            for (DropData data : entity.getDropRandom()) dropRandom.add(scaled(data, valueMult));
        }

        /** The field that actually spawned, as ScavengeAbility reads it. */
        Field(CampaignTerrainAPI terrain) {
            DebrisFieldParams p = ((DebrisFieldTerrainPlugin) terrain.getPlugin()).getParams();
            radius = p.bandWidthInEngine;
            density = p.density;
            baseDensity = p.baseDensity;
            baseSalvageXP = p.baseSalvageXP;
            seed = terrain.getMemoryWithoutUpdate().getLong(MemFlags.SALVAGE_SEED);
            dropValue.addAll(terrain.getDropValue());
            dropRandom.addAll(terrain.getDropRandom());
        }

        private static DropData scaled(DropData data, float valueMult) {
            DropData copy = data.clone();
            copy.valueMult = valueMult;
            return copy;
        }

        /** computeOverallMultForDebrisField on the fresh field: density / baseDensity x fraction per attempt. */
        float overallMult() {
            float m = baseDensity > 0 ? density / baseDensity * SalvageEntity.FIELD_SALVAGE_FRACTION_PER_ATTEMPT : 0f;
            return m < SalvageEntity.FIELD_MIN_SALVAGE_MULT ? SalvageEntity.FIELD_MIN_SALVAGE_MULT : m;
        }

        /** What ScavengeAbility puts on the shared spec as XP, and the field's loot screen gives on closing. */
        long xp() {
            return (long) (float) (baseSalvageXP * density);
        }

        String describe() {
            return "seed " + seed + ", radius " + Audit.num(radius) + ", density " + Audit.num(density);
        }
    }

    /** The field's seed as convertToDebrisField sets it (for a seeded target). */
    static long fieldSeedFor(long entitySeed) {
        return Misc.getRandom(entitySeed, 150).nextLong();
    }

    // ------------------------------------------------------------------------------------------------ 1. prepare

    /** Null when the target leaves no debris field, the field's path is not routine, or on any error (all logged). */
    static DebrisMerge prepare(InteractionDialogAPI dialog, Map<String, MemoryAPI> memoryMap) {
        DebrisMerge merge = null;
        String who = "(unknown)";
        try {
            SectorEntityToken entity = dialog.getInteractionTarget();
            who = Audit.name(entity);
            if (entity == null || entity.getContainingLocation() == null) return null;
            if (Entities.DEBRIS_FIELD_SHARED.equals(entity.getCustomEntityType())) return null;

            SalvageEntityGenDataSpec spec = specFor(entity);
            if (spec == null || spec.hasTag(Tags.SALVAGE_ENTITY_NO_DEBRIS)) return null;

            long seed = entity.getMemoryWithoutUpdate().getLong(MemFlags.SALVAGE_SEED);
            // Unseeded: vanilla seeds the field from the shared Misc.random, which cannot be foreseen. Leave it be.
            if (seed == 0) return refuse(who, "it has no salvage seed, so its field cannot be foreseen");

            // The salvage itself must be vanilla's: it shows the loot, then spawns the field this merge foresees.
            String perform = RuleProbe.bestForOption(dialog, memoryMap, "salPerform");
            if (!VANILLA_PERFORM.equals(perform)) {
                return refuse(who, "the salvage step would run " + perform + " instead of " + VANILLA_PERFORM);
            }

            Field field = new Field(entity, spec, fieldSeedFor(seed));
            CampaignFleetAPI fleet = Global.getSector().getPlayerFleet();
            CargoAPI cargo = fleet.getCargo();
            float crew = cargo.getCrew();
            float machinery = cargo.getCommodityQuantity(Commodities.HEAVY_MACHINERY);

            // Vanilla shows no loot screen, and gives no XP, when the target itself yields nothing; the field's loot
            // would have no screen to go on. Leave the field be in that case.
            if (mainLootEmpty(entity, spec, memoryMap, seed, (int) crew, (int) machinery)) {
                return refuse(who, "it yields nothing itself, so there is no loot screen to add the field to");
            }
            float crewLossMult = fleet.getStats().getDynamic().getValue(Stats.NON_COMBAT_CREW_LOSS_MULT);
            DebrisAccident accident = DebrisAccident.roll(field.seed, field.density, field.baseDensity, field.radius,
                    crew, machinery, crewLossMult, basePrice(Commodities.CREW), basePrice(Commodities.HEAVY_MACHINERY));

            // The loot, from the cargo as it stands after the accident (vanilla runs performSalvage after it).
            float crewAfter = crew;
            float machineryAfter = machinery;
            if (accident != null) {
                crewAfter = Math.max(0f, crew - accident.crewRemoved);
                machineryAfter = Math.max(0f, machinery - accident.machineryRemoved);
            }
            Random lootRandom = Misc.getRandom(field.seed, 100);
            CargoAPI fieldLoot = scavenge(field, lootRandom, (int) crewAfter, (int) machineryAfter);
            // performSalvage rerolls a debris field's seed from the same random, before its loot screen shows.
            long seedAfter = lootRandom.nextLong();

            // The field's own dialog path, on a stand-in for the field's scavenge target.
            SectorEntityToken standIn = standIn(entity, field);
            String refusal = walkFieldPath(dialog, memoryMap, standIn, field);
            if (refusal != null) return refuse(who, refusal);

            Set<CampaignTerrainAPI> before = Collections.newSetFromMap(new IdentityHashMap<CampaignTerrainAPI, Boolean>());
            before.addAll(debrisFields(entity.getContainingLocation()));

            merge = new DebrisMerge(dialog, entity, field, standIn, fieldLoot, seedAfter, accident, crew, machinery,
                    crewLossMult, before);
            Audit.info("merge", who + ": its leftover field is scavenged with this salvage (field " + field.describe()
                    + "; accident chance " + Audit.num(DebrisAccident.chance(field.density)) + ", "
                    + (accident == null ? "no accident" : "accident: " + accident.crewRemoved + " crew and "
                    + accident.machineryRemoved + " heavy machinery to lose")
                    + "; field loot before loot listeners: " + Audit.describe(fieldLoot) + ")");
            // Last: from here the loot screen will pick the merge up.
            Global.getSector().getListenerManager().addListener(merge, true);
            merge.listening = true;
            return merge;
        } catch (Throwable t) {
            if (merge != null) merge.stopListening();
            Audit.error("refused", "merge on " + who + ": could not work out the leftover debris field, it stays a field", t);
            return null;
        }
    }

    private static DebrisMerge refuse(String who, String why) {
        Audit.info("refused", "merge on " + who + ": " + why + "; the leftover debris stays a field");
        return null;
    }

    private static float basePrice(String commodityId) {
        return Global.getSector().getEconomy().getCommoditySpec(commodityId).getBasePrice();
    }

    /** The target ScavengeAbility.activateImpl builds: a debris_field_shared custom entity at the field, not in the location. */
    private static SectorEntityToken standIn(SectorEntityToken entity, Field field) {
        LocationAPI loc = entity.getContainingLocation();
        SectorEntityToken target = loc.addCustomEntity(null, null, Entities.DEBRIS_FIELD_SHARED, entity.getFaction().getId());
        loc.removeEntity(target);
        target.getLocation().set(entity.getLocation());
        target.getMemoryWithoutUpdate().set(MemFlags.SALVAGE_SEED, field.seed);
        return target;
    }

    /**
     * While the dialog's target is the stand-in and the shared debris_field_shared spec holds the field's drops and
     * defender values (as ScavengeAbility.activateImpl loads it), so that rules, SalvageGenFromSeed and loot listeners
     * see what they would see on the field's own dialog. InteractionDialogAPI.setInteractionTarget only sets a field
     * (checked in the game's dialog class). close() puts both back.
     */
    private static final class OnField {
        final InteractionDialogAPI dialog;
        final SalvageEntityGenDataSpec shared;
        final SharedSpecState saved;
        final SectorEntityToken original;

        OnField(InteractionDialogAPI dialog, SectorEntityToken standIn, Field field) {
            this.dialog = dialog;
            this.shared = SalvageEntityGeneratorOld.getSalvageSpec(Entities.DEBRIS_FIELD_SHARED);
            this.saved = new SharedSpecState(shared);
            this.original = dialog.getInteractionTarget();
            try {
                DebrisFieldParams defaults = new DebrisFieldParams(field.radius, field.density, 1f, 1f);
                shared.getDropValue().clear();
                shared.getDropRandom().clear();
                shared.getDropValue().addAll(field.dropValue);
                shared.getDropRandom().addAll(field.dropRandom);
                shared.setProbDefenders(defaults.defenderProb * field.density);
                shared.setMinStr(defaults.minStr * field.density);
                shared.setMaxStr(defaults.maxStr * field.density);
                shared.setMaxDefenderSize(defaults.maxDefenderSize);
                shared.setDefFaction(defaults.defFaction);
                shared.setXpSalvage(field.baseSalvageXP * field.density);
                dialog.setInteractionTarget(standIn);
            } catch (Throwable t) {
                try {
                    close();
                } catch (Throwable ignored) {
                    // logged by close(); the original failure is the one to report
                }
                throw t;
            }
        }

        /**
         * Puts the dialog's target and the shared spec back (two tries each: a dialog left pointing at the stand-in
         * would send the salvage to the wrong target). Throws when the target could not be put back, so the caller
         * refuses the merge.
         */
        void close() {
            Throwable target = null;
            for (int attempt = 0; attempt < 2; attempt++) {
                try {
                    dialog.setInteractionTarget(original);
                    if (dialog.getInteractionTarget() == original) {
                        target = null;
                        break;
                    }
                    target = new IllegalStateException("the dialog's target is not the salvaged entity after setting it");
                } catch (Throwable t) {
                    target = t;
                }
            }
            Throwable spec = null;
            for (int attempt = 0; attempt < 2; attempt++) {
                try {
                    saved.restore(shared);
                    spec = null;
                    break;
                } catch (Throwable t) {
                    spec = t;
                }
            }
            if (spec != null) Audit.error("merge", "could not put the shared debris spec back", spec);
            if (target != null) {
                Audit.error("merge", "could not put the dialog's target back", target);
                throw new IllegalStateException("the dialog's target could not be put back", target);
            }
        }
    }

    /**
     * The field's own dialog path on the stand-in: SalvageGenFromSeed (defenders, mods'
     * SalvageDefenderModificationPlugins), then which rule each step of FIELD_PATH would reach. Changes nothing but the
     * stand-in's memory. Returns why it refused, or null.
     */
    static String walkFieldPath(InteractionDialogAPI dialog, Map<String, MemoryAPI> memoryMap, SectorEntityToken standIn,
                                Field field) {
        OnField on = new OnField(dialog, standIn, field);
        try {
            Map<String, MemoryAPI> fieldMap = new HashMap<>();
            fieldMap.put(MemKeys.LOCAL, standIn.getMemory());
            if (standIn.getFaction() != null) fieldMap.put(MemKeys.FACTION, standIn.getFaction().getMemory());
            if (memoryMap.containsKey(MemKeys.GLOBAL)) fieldMap.put(MemKeys.GLOBAL, memoryMap.get(MemKeys.GLOBAL));
            if (memoryMap.containsKey(MemKeys.PLAYER)) fieldMap.put(MemKeys.PLAYER, memoryMap.get(MemKeys.PLAYER));
            return checkPath(dialog, fieldMap);
        } finally {
            on.close();
        }
    }

    /** The checks of walkFieldPath on the stand-in, once the dialog points at it. Returns why it refused, or null. */
    static String checkPath(InteractionDialogAPI dialog, Map<String, MemoryAPI> fieldMap) {
        new SalvageGenFromSeed().execute(null, dialog, new ArrayList<Token>(), fieldMap);
        if (fieldMap.get(MemKeys.LOCAL).getBoolean("$hasDefenders")) return "its field would have defenders";
        for (String[] step : FIELD_PATH) {
            String best = step[1] == null
                    ? RuleProbe.best(dialog, fieldMap, step[0])
                    : RuleProbe.bestForOption(dialog, fieldMap, step[1]);
            boolean ok = step[2] == null ? best == null : step[2].equals(best);
            if (!ok) {
                return "on its field, " + step[0] + (step[1] == null ? "" : " " + step[1]) + " would run " + best
                        + (step[2] == null ? "" : " instead of " + step[2]);
            }
        }
        return null;
    }

    /** The shared debris_field_shared spec's values that ScavengeAbility overwrites, to put them back. */
    private static final class SharedSpecState {
        final List<DropData> dropValue;
        final List<DropData> dropRandom;
        final float probDefenders, minStr, maxStr, maxDefenderSize, xpSalvage;
        final String defFaction;

        SharedSpecState(SalvageEntityGenDataSpec spec) {
            dropValue = new ArrayList<>(spec.getDropValue());
            dropRandom = new ArrayList<>(spec.getDropRandom());
            probDefenders = spec.getProbDefenders();
            minStr = spec.getMinStr();
            maxStr = spec.getMaxStr();
            maxDefenderSize = spec.getMaxDefenderSize();
            xpSalvage = spec.getXpSalvage();
            defFaction = spec.getDefFaction();
        }

        void restore(SalvageEntityGenDataSpec spec) {
            spec.getDropValue().clear();
            spec.getDropValue().addAll(dropValue);
            spec.getDropRandom().clear();
            spec.getDropRandom().addAll(dropRandom);
            spec.setProbDefenders(probDefenders);
            spec.setMinStr(minStr);
            spec.setMaxStr(maxStr);
            spec.setMaxDefenderSize(maxDefenderSize);
            spec.setXpSalvage(xpSalvage);
            spec.setDefFaction(defFaction);
        }
    }

    // ------------------------------------------------------------------------------------------------ 2. the loot screen

    /**
     * The game calls this for every loot screen while the merge listens. Only the station's own loot screen in this
     * dialog counts, once. Never throws: an exception here would stop the game's loop over the loot listeners.
     */
    @Override
    public void reportAboutToShowLootToPlayer(CargoAPI loot, InteractionDialogAPI d) {
        if (!listening || seen || d != dialog || loot == null) return;
        try {
            if (d.getInteractionTarget() != entity) return;
        } catch (Throwable t) {
            return;
        }
        seen = true;
        inject(loot);
    }

    private void inject(CargoAPI loot) {
        CargoAPI before = null;
        try {
            screen = loot;
            before = Audit.copy(loot);
            stationScreen = Audit.contents(before);
            CargoAPI cargo = Global.getSector().getPlayerFleet().getCargo();
            crewAtInject = cargo.getCommodityQuantity(Commodities.CREW);
            machineryAtInject = cargo.getCommodityQuantity(Commodities.HEAVY_MACHINERY);

            // The field's own loot screen would run the loot listeners on its loot, with its scavenge target. Vanilla
            // shows no screen (so runs no listener) for an empty loot.
            CargoAPI fieldLoot = Audit.copy(fieldLootBase);
            if (!fieldLoot.isEmpty()) runFieldListeners(fieldLoot);
            // CargoAPI.addAll(cargo) leaves mothballed ships behind; no vanilla salvage gives any, but a mod's loot
            // listener could. Then the field stays, so that nothing is lost.
            if (hasShips(fieldLoot)) {
                throw new IllegalStateException("a loot listener put ships into the field's loot; the field stays so that "
                        + "they are not lost");
            }
            Map<String, Float> fieldItems = Audit.contents(fieldLoot);

            // The accident happens before the field's salvage in vanilla: the losses go first.
            if (accident != null) takeLosses(cargo);
            loot.addAll(fieldLoot);

            Map<String, Float> now = Audit.contents(loot);
            Map<String, Float> expected = Audit.plus(stationScreen, fieldItems);
            if (!Audit.same(expected, now)) {
                throw new IllegalStateException("the loot screen does not hold the station's and the field's loot after "
                        + "adding them: " + Audit.differences(expected, now));
            }
            fieldAdded = fieldItems;
            injected = true;
        } catch (Throwable t) {
            undo(loot, before, t);
            return;
        }
        try {
            Map<String, Float> extras = Audit.minus(fieldAdded, Audit.contents(fieldLootBase));
            for (Map.Entry<String, Float> item : fieldAdded.entrySet()) {
                Audit.info("merge item", who + ": " + Audit.num(item.getValue()) + " " + item.getKey());
            }
            if (!extras.isEmpty()) {
                Audit.info("merge item", who + ": of which from loot listeners on the field: " + Audit.describe(extras));
            }
            String chance = "chance " + Audit.num(DebrisAccident.chance(field.density));
            Audit.info("merge accident", who + ": " + chance + (accident == null ? ", no accident"
                    : ", rolled an accident: lost " + accident.crewReported + " crew and " + accident.machineryReported
                    + " heavy machinery"));
        } catch (Throwable t) {
            Audit.warn("merge", who + ": could not log the field's loot", t);
        }
    }

    private static boolean hasShips(CargoAPI cargo) {
        FleetDataAPI ships = cargo.getMothballedShips();
        return ships != null && !ships.getMembersListCopy().isEmpty();
    }

    /** The field's loot listeners, on the stand-in with the seed it has when its loot screen opens. */
    private void runFieldListeners(CargoAPI fieldLoot) {
        OnField on = new OnField(dialog, standIn, field);
        try {
            standIn.getMemoryWithoutUpdate().set(MemFlags.SALVAGE_SEED, seedAfter);
            ListenerUtil.reportAboutToShowLootToPlayer(fieldLoot, dialog);
        } finally {
            on.close();
        }
    }

    /** Vanilla removes its "losses" cargo stack by stack: the crew after the loss multiplier, and the machinery. */
    private void takeLosses(CargoAPI cargo) {
        if (accident.crewRemoved > 0) cargo.removeCommodity(Commodities.CREW, accident.crewRemoved);
        if (accident.machineryRemoved > 0) cargo.removeCommodity(Commodities.HEAVY_MACHINERY, accident.machineryRemoved);
    }

    /** Back to the vanilla outcome: the screen as the game built it, the losses given back. The field will stay. */
    private void undo(CargoAPI loot, CargoAPI before, Throwable cause) {
        injected = false;
        try {
            if (before != null && !Audit.same(Audit.contents(before), Audit.contents(loot))) {
                loot.clear();
                loot.addAll(before);
            }
        } catch (Throwable t) {
            Audit.error("merge undone", who + ": could not put the loot screen back", t);
        }
        try {
            CargoAPI cargo = Global.getSector().getPlayerFleet().getCargo();
            if (!Float.isNaN(crewAtInject)) {
                float lost = crewAtInject - cargo.getCommodityQuantity(Commodities.CREW);
                if (lost > 0) cargo.addCommodity(Commodities.CREW, lost);
            }
            if (!Float.isNaN(machineryAtInject)) {
                float lost = machineryAtInject - cargo.getCommodityQuantity(Commodities.HEAVY_MACHINERY);
                if (lost > 0) cargo.addCommodity(Commodities.HEAVY_MACHINERY, lost);
            }
        } catch (Throwable t) {
            Audit.error("merge undone", who + ": could not give the accident's losses back", t);
        }
        Audit.error("merge undone", who + ": could not add the leftover field's loot to this loot screen (" + cause
                + "); the screen is as the game built it, no accident taken, and the field stays for you", cause);
    }

    // ------------------------------------------------------------------------------------------------ 3. finish

    /** Call right after the salvage step, also when it threw. Never throws. */
    void finish() {
        stopListening();
        try {
            if (!seen) {
                Audit.warn("merge undone", who + ": no loot screen opened for it, so nothing was merged; the leftover "
                        + "field (if any) stays as it is");
                return;
            }
            if (!injected) return; // undone, logged by undo()
            finishInjected();
        } catch (Throwable t) {
            Audit.error("merge", who + ": unexpected error after the loot screen opened", t);
        }
    }

    private void stopListening() {
        if (!listening) return;
        listening = false; // inert from here, even if the game keeps it registered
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
            Audit.error("merge", who + ": could not unregister the merge's loot listener (it does nothing any more)", failure);
        }
    }

    /**
     * The field's loot is on the screen and the losses are taken. The screen is built now, so its cargo is not touched
     * again: what is left is to remove the field it came from (the irreversible step), the XP, the message and the check.
     */
    private void finishInjected() {
        CampaignTerrainAPI spawned = null;
        Throwable failure = null;
        for (int attempt = 0; attempt < 2 && spawned == null; attempt++) {
            try {
                spawned = findSpawned();
                failure = null;
                if (spawned == null) break;
            } catch (Throwable t) {
                failure = t;
            }
        }
        Field real = null;
        if (failure != null) {
            Audit.error("merge", who + ": could not look for its leftover field", failure);
            Audit.mismatch(who + ": the field's loot is on the loot screen, but its leftover field could not be looked "
                    + "for, so it may still be there (its loot would then come twice)");
        } else if (spawned == null) {
            Audit.warn("merge", who + ": no leftover field appeared after the salvage; the field's loot on the loot "
                    + "screen stands (no field to remove)");
        } else {
            real = removeField(spawned);
        }

        Field basis = real != null ? real : field;
        long xp = fieldAdded.isEmpty() ? 0 : basis.xp();
        if (xp > 0) {
            try {
                Global.getSector().getPlayerPerson().getStats().addXP(xp);
                Audit.info("merge xp", who + ": " + xp);
            } catch (Throwable t) {
                Audit.error("merge xp", who + ": the field's XP (" + xp + ") could not be given", t);
            }
        } else {
            Audit.info("merge xp", who + ": 0 (" + (fieldAdded.isEmpty() ? "the field yields nothing, so no loot screen and no XP" : "the field gives no XP") + ")");
        }
        report();
        try {
            check(real);
        } catch (Throwable t) {
            Audit.error("merge check", who + ": could not run the conservation check", t);
        }
    }

    /** The PLAYER_SALVAGE field this salvage spawned: the new one with the foreseen seed, else the only new one. */
    private CampaignTerrainAPI findSpawned() {
        List<CampaignTerrainAPI> fresh = new ArrayList<>();
        for (CampaignTerrainAPI t : debrisFields(location)) {
            if (fieldsBefore.contains(t)) continue;
            DebrisFieldParams p = ((DebrisFieldTerrainPlugin) t.getPlugin()).getParams();
            if (p == null || p.source != DebrisFieldSource.PLAYER_SALVAGE) continue;
            if (t.getMemoryWithoutUpdate().getLong(MemFlags.SALVAGE_SEED) == field.seed) return t;
            fresh.add(t);
        }
        if (fresh.isEmpty()) return null;
        if (fresh.size() > 1) {
            Audit.warn("merge", who + ": " + fresh.size() + " new debris fields after the salvage and none has the "
                    + "foreseen seed " + field.seed + "; removing the first, leaving the others");
        }
        return fresh.get(0);
    }

    /** Removes the field (two tries) and returns it as read before removal. */
    private Field removeField(CampaignTerrainAPI spawned) {
        Field real = null;
        try {
            real = new Field(spawned);
        } catch (Throwable t) {
            Audit.error("merge", who + ": could not read its leftover field", t);
        }
        if (real != null && real.seed != field.seed) {
            Audit.mismatch(who + ": its leftover field has seed " + real.seed + ", the merge foresaw " + field.seed
                    + "; the field's loot on the screen was worked out for the foreseen field");
        }
        Throwable failure = null;
        for (int attempt = 0; attempt < 2; attempt++) {
            try {
                location.removeEntity(spawned);
                failure = null;
                if (!debrisFields(location).contains(spawned)) break;
                failure = new IllegalStateException("the field is still in " + location.getName() + " after removeEntity");
            } catch (Throwable t) {
                failure = t;
            }
        }
        if (failure == null) {
            Audit.info("merge field removed", who + ": " + (real == null ? "seed " + field.seed : real.describe()));
            return real;
        }
        // The loot screen is built and holds the field's loot. Empty the field so that scavenging it gives next to
        // nothing (density 0: vanilla's minimum of 1% of its loot, no XP), and say so.
        try {
            ((DebrisFieldTerrainPlugin) spawned.getPlugin()).getParams().density = 0f;
        } catch (Throwable t) {
            // nothing more to do
        }
        Audit.error("merge", who + ": could not remove its leftover field", failure);
        Audit.mismatch(who + ": the field's loot is on the loot screen and its leftover field could not be removed "
                + "(emptied to density 0 instead: a scavenge of it gives 1% of its loot)");
        return real;
    }

    private void report() {
        if (accident == null || !accident.reported()) return;
        String what;
        if (accident.crewReported > 0 && accident.machineryReported > 0) {
            what = accident.crewReported + " crew and " + accident.machineryReported + " heavy machinery";
        } else if (accident.crewReported > 0) {
            what = accident.crewReported + " crew";
        } else {
            what = accident.machineryReported + " heavy machinery";
        }
        String line = "Salvage accident in the leftover debris: lost " + what;
        try {
            Global.getSector().getCampaignUI().addMessage(line, Misc.getNegativeHighlightColor());
        } catch (Throwable t) {
            Audit.warn("merge accident", who + ": could not write the accident to the message log", t);
        }
        try {
            if (dialog.getTextPanel() != null) dialog.getTextPanel().addPara(line);
        } catch (Throwable t) {
            Audit.warn("merge accident", who + ": could not write the accident to the dialog", t);
        }
    }

    /**
     * The conservation check. Vanilla would give: the station's loot screen (as the game built it, before the field's
     * loot went in) plus one scavenge of the field that actually spawned (recomputed here from that field: its seed,
     * drops and density, with vanilla's accident on it), plus what the field's loot listeners added on our pass (the
     * only part that cannot be recomputed without running them twice). The loot screen must hold exactly that. The
     * accident taken and the XP are checked against the real field too. Any difference is logged as MISMATCH.
     */
    private void check(Field real) {
        Map<String, Float> actual = Audit.contents(screen);
        Map<String, Float> extras = Audit.minus(fieldAdded, Audit.contents(fieldLootBase));
        Map<String, Float> fieldSide;
        String basis;
        boolean ok = true;
        if (real != null) {
            DebrisAccident vanillaAccident = DebrisAccident.roll(real.seed, real.density, real.baseDensity, real.radius,
                    crewBefore, machineryBefore, crewLossMult, basePrice(Commodities.CREW), basePrice(Commodities.HEAVY_MACHINERY));
            if (!sameAccident(vanillaAccident, accident)) {
                ok = false;
                Audit.mismatch(who + ": accident on the real field: " + describe(vanillaAccident) + "; the merge took: "
                        + describe(accident));
            }
            float crewAfter = crewBefore;
            float machineryAfter = machineryBefore;
            if (vanillaAccident != null) {
                crewAfter = Math.max(0f, crewBefore - vanillaAccident.crewRemoved);
                machineryAfter = Math.max(0f, machineryBefore - vanillaAccident.machineryRemoved);
            }
            CargoAPI vanillaField = scavenge(real, Misc.getRandom(real.seed, 100), (int) crewAfter, (int) machineryAfter);
            Map<String, Float> vanillaBase = Audit.contents(vanillaField);
            fieldSide = vanillaBase.isEmpty() ? vanillaBase : Audit.plus(vanillaBase, extras);
            basis = "the field that spawned";
            if (real.xp() != field.xp()) {
                ok = false;
                Audit.mismatch(who + ": the real field gives " + real.xp() + " XP, the merge foresaw " + field.xp());
            }
        } else {
            fieldSide = fieldAdded;
            basis = "the foreseen field (none to compare with)";
        }
        Map<String, Float> expected = Audit.plus(stationScreen, fieldSide);
        if (!Audit.same(expected, actual)) {
            ok = false;
            Audit.mismatch(who + ": the loot screen holds " + Audit.describe(actual) + "; vanilla would give "
                    + Audit.describe(expected) + " (station's screen: " + Audit.describe(stationScreen) + "; one scavenge of "
                    + basis + ": " + Audit.describe(fieldSide) + "); differences (vanilla vs screen): "
                    + Audit.differences(expected, actual));
        }
        if (ok) {
            Audit.info("merge check", who + ": ok, the loot screen = the station's screen (" + stationScreen.size()
                    + " kinds of item) + one scavenge of " + basis + " (" + fieldSide.size() + " kinds"
                    + (extras.isEmpty() ? "" : ", loot listeners' extras included") + ")");
        }
    }

    private static boolean sameAccident(DebrisAccident a, DebrisAccident b) {
        if (a == null || b == null) return a == b;
        return a.crewRemoved == b.crewRemoved && a.machineryRemoved == b.machineryRemoved;
    }

    private static String describe(DebrisAccident a) {
        return a == null ? "no accident" : a.crewRemoved + " crew and " + a.machineryRemoved + " heavy machinery";
    }

    // ------------------------------------------------------------------------------------------------ loot maths

    private static List<CampaignTerrainAPI> debrisFields(LocationAPI location) {
        List<CampaignTerrainAPI> result = new ArrayList<>();
        for (CampaignTerrainAPI terrain : location.getTerrainCopy()) {
            if (terrain.getPlugin() instanceof DebrisFieldTerrainPlugin) result.add(terrain);
        }
        return result;
    }

    static SalvageEntityGenDataSpec specFor(SectorEntityToken entity) {
        String specId = entity.getCustomEntityType();
        if (specId == null || entity.getMemoryWithoutUpdate().contains(MemFlags.SALVAGE_SPEC_ID_OVERRIDE)) {
            specId = entity.getMemoryWithoutUpdate().getString(MemFlags.SALVAGE_SPEC_ID_OVERRIDE);
        }
        if (specId == null) return null;
        return SalvageEntityGeneratorOld.getSalvageSpec(specId);
    }

    /**
     * The loot of scavenging the field once, as SalvageEntity.performSalvage computes it for a debris field reached
     * by ScavengeAbility, with the crew and machinery the fleet will have.
     */
    static CargoAPI scavenge(Field field, Random random, int crew, int machinery) {
        CampaignFleetAPI fleet = Global.getSector().getPlayerFleet();
        float valueMultFleet = valueRecovery(fleet, DebrisAccident.reqMult(field.radius), crew, machinery).getModifiedValue();
        float rareItemSkillMult = fleet.getStats().getDynamic().getValue(Stats.SALVAGE_VALUE_MULT_FLEET_INCLUDES_RARE);
        float fuelMult = fleet.getStats().getDynamic().getValue(Stats.FUEL_SALVAGE_VALUE_MULT_FLEET);
        return SalvageEntity.generateSalvage(random, valueMultFleet, rareItemSkillMult, field.overallMult(), fuelMult,
                new ArrayList<>(field.dropValue), new ArrayList<>(field.dropRandom));
    }

    /**
     * Would vanilla's performSalvage on the target itself find nothing (no loot screen, no XP)? The same
     * generateSalvage call: Misc.getRandom(seed, 100), the target's own needs (1 + rating x 9), overall mult 1,
     * the spec's and the entity's drops, plus any extra salvage already waiting (a salvage find's cargo).
     */
    static boolean mainLootEmpty(SectorEntityToken entity, SalvageEntityGenDataSpec spec, Map<String, MemoryAPI> memoryMap,
                                 long seed, int crew, int machinery) {
        if (!BaseSalvageSpecial.getCombinedExtraSalvage(memoryMap).isEmpty()) return false;
        CampaignFleetAPI fleet = Global.getSector().getPlayerFleet();
        float valueMultFleet = valueRecovery(fleet, 1f + spec.getSalvageRating() * 9f, crew, machinery).getModifiedValue();
        float rareItemSkillMult = fleet.getStats().getDynamic().getValue(Stats.SALVAGE_VALUE_MULT_FLEET_INCLUDES_RARE);
        float fuelMult = fleet.getStats().getDynamic().getValue(Stats.FUEL_SALVAGE_VALUE_MULT_FLEET);
        List<DropData> dropValue = new ArrayList<>(spec.getDropValue());
        List<DropData> dropRandom = new ArrayList<>(spec.getDropRandom());
        dropValue.addAll(entity.getDropValue());
        dropRandom.addAll(entity.getDropRandom());
        return SalvageEntity.generateSalvage(Misc.getRandom(seed, 100), valueMultFleet, rareItemSkillMult, 1f, fuelMult,
                dropValue, dropRandom).isEmpty();
    }

    /**
     * SalvageEntity.getValueRecoveryStat(true) for a target needing reqMult x (30 crew, 10 machinery): a debris field
     * (getDebrisReqMult) or the target itself (1 + rating x 9), with these crew and machinery counts.
     */
    static MutableStat valueRecovery(CampaignFleetAPI fleet, float reqMult, int crewAvailable, int machineryAvailable) {
        int reqCrew = Math.round((int) (SalvageEntity.BASE_CREW * reqMult) / 10f) * 10;
        int reqMachinery = Math.round((int) (SalvageEntity.BASE_MACHINERY * reqMult) / 10f) * 10;

        MutableStat stat = new MutableStat(1f);
        int i = 0;
        float machineryContrib = 0.75f;
        stat.modifyPercent("base", -100f);
        stat.modifyPercent("base_positive", (int) Math.round(100f - 100f * machineryContrib), "Base effectiveness");

        if (reqCrew > 0) {
            float available = crewAvailable;
            stat.modifyMultAlways("" + i++, Math.min(available / reqCrew, 1f), "Crew available");
        }
        if (reqMachinery > 0) {
            float available = machineryAvailable;
            float val = Math.min(available / reqMachinery, machineryContrib);
            stat.modifyPercentAlways("" + i++, (int) Math.round(val * 100f), "Heavy machinery available");
        }

        for (StatMod mod : fleet.getStats().getDynamic().getStat(Stats.SALVAGE_VALUE_MULT_FLEET_INCLUDES_RARE).getFlatMods().values()) {
            stat.modifyPercentAlways("" + i++, (int) Math.round(mod.value * 100f), mod.desc);
        }
        for (StatMod mod : fleet.getStats().getDynamic().getStat(Stats.SALVAGE_VALUE_MULT_FLEET_NOT_RARE).getFlatMods().values()) {
            stat.modifyPercentAlways("" + i++, (int) Math.round(mod.value * 100f), mod.desc);
        }
        float fleetSalvageShips = SalvageEntity.getPlayerShipsSalvageModUncapped();
        stat.modifyPercentAlways("" + i++, (int) Math.round(fleetSalvageShips * 100f), "Fleetwide salvaging capability");
        return stat;
    }
}
