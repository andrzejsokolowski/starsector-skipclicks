package skipclicks.rulecmd;

import java.util.ArrayList;
import java.util.List;
import java.util.Map;

import com.fs.starfarer.api.campaign.InteractionDialogAPI;
import com.fs.starfarer.api.campaign.rules.MemKeys;
import com.fs.starfarer.api.campaign.rules.MemoryAPI;
import com.fs.starfarer.api.impl.campaign.rulecmd.BaseCommandPlugin;
import com.fs.starfarer.api.util.Misc.Token;

import skipclicks.Settings;

/**
 * Lets a rule of this mod step in only where vanilla's rule would have run. (The
 * probe flag and select() are in RuleProbe.)
 *
 * SKC_Skip check &lt;settingKey|none&gt; &lt;trigger&gt; [option:&lt;id&gt;] &lt;vanillaRuleId&gt;...
 *   A condition. True when the setting is on and the rule FireBest would pick for the trigger without this mod is one
 *   of the vanilla ids. Any other mod's rule that would win (a quest, a story point grant, a custom outcome) makes it
 *   false, so that rule runs exactly as it would without this mod. The rule carries a large score (the game strips a
 *   trailing "score:N" token from the condition line and uses it as the line's score) so it is considered first;
 *   while the check asks the game for the best rule, this mod's own checks answer false, so they never pick
 *   themselves.
 *
 * SKC_Skip run &lt;trigger&gt; &lt;option&gt; [maxOptions]
 *   A script. Fires the trigger again through the game's FireBest with this mod's checks off, so the vanilla rule
 *   that would have won is applied exactly as without the mod (options cleared and replaced, text, script). Then,
 *   when its option is there and the panel holds at most maxOptions options (1 by default), selects that option the
 *   way a click would, so every mod's DialogOptionSelected rule for it still runs.
 */
public class SKC_Skip extends BaseCommandPlugin {

    @Override
    public boolean execute(String ruleId, InteractionDialogAPI dialog, List<Token> params, Map<String, MemoryAPI> memoryMap) {
        if (dialog == null) return false;
        List<String> args = new ArrayList<>();
        try {
            for (Token token : params) {
                String value = token.getString(memoryMap);
                if (value != null) args.add(value);
            }
        } catch (Throwable t) {
            Audit.error("refused", "could not read the arguments of " + ruleId, t);
            return false;
        }
        if (args.isEmpty()) return false;
        if ("check".equals(args.get(0))) {
            try {
                return check(dialog, memoryMap, args);
            } catch (Throwable t) {
                Audit.error("refused", args + " failed, the game's own rule runs", t);
                return false;
            }
        }
        if ("run".equals(args.get(0))) {
            run(dialog, memoryMap, args);
            return true;
        }
        return false;
    }

    /** The audit log's name for what a rule of this mod skips. */
    static String label(String trigger, String option) {
        if ("salSalvage".equals(option)) return "skip accident / merge";
        if ("SalvageCheckHostile".equals(trigger)) return "skip explore";
        if ("SalvageSpecialFinished".equals(trigger)) return "skip find continue";
        if ("BeatDefendersContinue".equals(trigger)) return "skip defenders continue";
        if ("OpenInteractionDialog".equals(trigger)) return "pods";
        return "skip " + trigger;
    }

    private static boolean check(InteractionDialogAPI dialog, Map<String, MemoryAPI> memoryMap, List<String> args) {
        if (RuleProbe.isAsking() || args.size() < 4) return false;
        String setting = args.get(1);
        String trigger = args.get(2);
        String option = null;
        int first = 3;
        // No '=' or '-' in these tokens: Misc.tokenize reads "=<>!+-" as operators and the line becomes a comparison.
        if (args.get(3).startsWith("option:")) {
            option = args.get(3).substring("option:".length());
            MemoryAPI local = memoryMap.get(MemKeys.LOCAL);
            if (local == null || !option.equals(local.getString("$option"))) return false;
            first = 4;
        }
        if (!"none".equals(setting) && !Settings.enabled(setting)) return false;

        String best = RuleProbe.best(dialog, memoryMap, trigger);
        if (best == null) return false;
        for (int i = first; i < args.size(); i++) {
            if (args.get(i).equals(best)) return true;
        }
        Audit.info("refused", label(trigger, option) + " on " + Audit.name(dialog.getInteractionTarget()) + ": "
                + best + " answers " + trigger + (option == null ? "" : " " + option) + ", not "
                + String.join(" or ", args.subList(first, args.size())) + "; the game's rule runs");
        return false;
    }

    /**
     * Failure paths: the vanilla rule is the game's own step (its exceptions go up as without this mod); this mod's
     * own checks are caught and leave the screen as that rule drew it, so the player clicks as in vanilla.
     */
    private static void run(InteractionDialogAPI dialog, Map<String, MemoryAPI> memoryMap, List<String> args) {
        if (args.size() < 3) {
            Audit.warn("refused", "SKC_Skip run needs a trigger and an option: " + args);
            if (args.size() >= 2) RuleProbe.fireBestWithout(dialog, memoryMap, args.get(1));
            return;
        }
        String trigger = args.get(1);
        String option = args.get(2);
        int maxOptions = 1;
        if (args.size() > 3) {
            try {
                maxOptions = Integer.parseInt(args.get(3));
            } catch (NumberFormatException e) {
                Audit.warn("refused", "SKC_Skip run: bad option count " + args.get(3) + ", using 1");
            }
        }
        String what = label(trigger, null);

        // The game's own FireBest applies the vanilla rule. When that rule adds options, FireBest clears the old ones
        // first, so a salvage find's own buttons or an earlier Continue do not survive.
        boolean found = RuleProbe.fireBestWithout(dialog, memoryMap, trigger);

        String who = "(unknown)";
        try {
            who = Audit.name(dialog.getInteractionTarget());
            if (!found) {
                Audit.warn("refused", what + " on " + who + ": no rule answered " + trigger + " without this mod");
                RuleProbe.addFailsafeLeave(dialog);
                return;
            }
            if (!dialog.getOptionPanel().hasOption(option)) {
                Audit.info("refused", what + " on " + who + ": no " + option + " option on the screen");
                return;
            }
            List<?> all = dialog.getOptionPanel().getSavedOptionList();
            if (all == null || all.size() > maxOptions) {
                Audit.info("refused", what + " on " + who + ": " + (all == null ? "no" : String.valueOf(all.size()))
                        + " options on the screen (at most " + maxOptions + " to skip it)");
                return;
            }
        } catch (Throwable t) {
            Audit.error("refused", what + " on " + who + ": could not check the screen, it stays as the game drew it", t);
            return;
        }
        Audit.info(what, who);
        RuleProbe.select(dialog, memoryMap, option);
    }
}
