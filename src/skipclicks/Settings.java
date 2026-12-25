package skipclicks;

import lunalib.lunaSettings.LunaSettings;

/**
 * LunaLib values, read live. A missing value (or LunaLib failing) falls back to the default written here, which
 * matches LunaSettings.csv. The skips are on by default, the extras (extra(...)) are off by default.
 */
public final class Settings {

    public static final String MOD_ID = "skipclicks";

    private Settings() {}

    // ---------------------------------------------------------------- the skips, on by default

    public static boolean fastSurvey() {
        return flag("skc_fastSurvey", true);
    }

    public static boolean skipAssessDebris() {
        return flag("skc_skipAssessDebris", true);
    }

    public static boolean skipExplore() {
        return flag("skc_skipExplore", true);
    }

    public static boolean skipAccident() {
        return flag("skc_skipAccident", true);
    }

    public static boolean mergeDebris() {
        return flag("skc_mergeDebris", true);
    }

    public static boolean skipBattleContinue() {
        return flag("skc_skipBattleContinue", true);
    }

    /** A Boolean setting by key, on by default (rules.csv names its setting in SKC_Skip check). */
    public static boolean enabled(String key) {
        return flag(key, true);
    }

    // ---------------------------------------------------------------- the extras, off by default

    public static boolean leaveAfterFastSurvey() {
        return extra("skc_fastSurveyLeave");
    }

    /** After a Fast survey click was handed to a survey event, its "Continue the survey" finishes the fast survey. */
    public static boolean fastSurveyAfterStory() {
        return extra("skc_fastSurveyAfterStory");
    }

    /** After a Fast survey that finds unexplored ruins, go on to the ruins' salvage screen. */
    public static boolean fastSurveyRuins() {
        return extra("skc_fastSurveyRuins");
    }

    /** After that, Begin salvage operations is clicked too. */
    public static boolean fastSurveyRuinsLoot() {
        return extra("skc_fastSurveyRuinsLoot");
    }

    /** Confirm and Continue on a ruins or cargo pods loot screen ends the dialog too (BackToSpace). */
    public static boolean lootLeave() {
        return extra("skc_lootLeave");
    }

    /** The Auto pursuit option next to vanilla's "Order your second-in-command to handle it". */
    public static boolean autoPursuit() {
        return extra("skc_autoPursuit");
    }

    /** After a won battle, pick through the wreckage and take all the loot if it fits, back to space. */
    public static boolean battleLoot() {
        return extra("skc_battleLoot");
    }

    /** A battle's debris field, opened by Scavenge: begin the salvage and take all the loot if it fits. */
    public static boolean battleDebris() {
        return extra("skc_battleDebris");
    }

    /** While autopilot is on, jump through jump points without asking. */
    public static boolean autoJump() {
        return extra("skc_autoJump");
    }

    /** While autopilot is on, pick "Turn the transponder on and then jump". */
    public static boolean autoJumpTransponder() {
        return extra("skc_autoJumpTransponder");
    }

    // ---------------------------------------------------------------- choices and numbers

    /** The game sound id a fast survey plays, or null for none. */
    public static String fastSurveySoundId() {
        String choice = text("skc_fastSurveySound", "Survey chime").trim();
        if (choice.equalsIgnoreCase("Off")) return null;
        if (choice.equalsIgnoreCase("Button click")) return "ui_button_pressed";
        return "ui_survey_found_1";
    }

    public static float fastSurveySoundVolume() {
        return (float) clamp(number("skc_fastSurveySoundVolume", 1.0), 0.0, 1.0);
    }

    public static final float DEFAULT_MARGIN = 1.36f;

    /** The safety margin on the strength needed to reach the 10x cap (1.36 covers the worst rolls). */
    public static float autoPursuitMargin() {
        return (float) clamp(number("skc_autoPursuitMargin", DEFAULT_MARGIN), 1.0, 3.0);
    }

    public static final String RECOVERY_STOP = "Stop when ships are offered";
    public static final String RECOVERY_CONTINUE = "Continue without recovering";

    /** Battle loot stops on the recovery screen, unless the "continue" choice is set. */
    public static boolean recoveryStops() {
        return !RECOVERY_CONTINUE.equalsIgnoreCase(text("skc_battleRecovery", RECOVERY_STOP).trim());
    }

    private static double clamp(double value, double min, double max) {
        return Math.max(min, Math.min(max, value));
    }

    private static boolean extra(String key) {
        return flag(key, false);
    }

    private static String text(String key, String fallback) {
        try {
            String value = LunaSettings.getString(MOD_ID, key);
            return value == null ? fallback : value;
        } catch (Throwable t) {
            return fallback;
        }
    }

    private static double number(String key, double fallback) {
        try {
            Double value = LunaSettings.getDouble(MOD_ID, key);
            return value == null || value.isNaN() ? fallback : value;
        } catch (Throwable t) {
            return fallback;
        }
    }

    private static boolean flag(String key, boolean fallback) {
        try {
            Boolean value = LunaSettings.getBoolean(MOD_ID, key);
            return value == null ? fallback : value;
        } catch (Throwable t) {
            return fallback;
        }
    }
}
