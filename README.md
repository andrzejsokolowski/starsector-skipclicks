# SkipClicks

A Starsector 0.98.5a mod that cuts the extra clicks out of planet surveys, salvage and battle loot.

## What it skips

- **Planet survey**: unsurveyed planets with no colony get a **Fast survey** option. One click pays the
  survey cost and runs the full survey. The results (survey data, conditions, experience) appear in the
  planet dialog, with Establish a colony and Explore the ruins ready to pick. The survey screen, its
  animation and its Continue are skipped. Vanilla's Perform a survey is still there. If a survey event
  would happen, it still does.
- **Salvage**: debris fields go straight to the salvage cost screen without Assess, and derelicts,
  stations and caches without Explore. Never skipped when automated defenses guard the target. When a
  salvage accident costs crew or heavy machinery, the loot screen opens right away instead of stopping
  on the damage report. The losses go to the message log.
- **Salvage finds and defenses**: after a find that asks nothing (survey data, a blueprint, a hint about
  another wreck, cargo) and after beating automated defenses, the dialog goes straight on instead of
  stopping on a screen with only Continue.
- **Cargo pods**: unlocked pods show their contents at once, without the Examine pod contents step.
- **Leftover debris**: salvaging a station, probe, cache or other derelict no longer leaves a debris
  field to scavenge afterwards. Its loot and experience join the first loot screen, with the same
  accident risk as scavenging it.
- **After battle**: Continue on the ship recovery screen opens the loot screen right away, instead of a
  screen with only Pick through the wreckage. Needs [PatchLib](https://github.com/Lukas22041/PatchLib).

Every skip can be turned off in the LunaLib settings.

## Extras (off by default)

Each has its own switch in the LunaLib settings.

- **Leave after a fast survey** when the planet has no unexplored ruins.
- **Fast survey goes on to the ruins**, and with a second switch on to their loot.
- **Fast survey goes on after a survey event** when you pick the event's Continue the survey.
- **Confirm and Continue goes back to space** on the loot of ruins and cargo pods.
- **Auto pursuit**: one more option when you chase a beaten fleet. It sends the ships with the most combat
  readiness left, just enough to win, through the game's own automatic pursuit.
- **Take battle loot** and **Take battle debris**: takes all of it and closes the dialog. Stops when it does
  not fit, when there is a ship in it, and for mission events. Ship recovery stops too, unless you set it to
  continue.
- **Autopilot jumps without asking**, and with a second switch turns the transponder on when the game asks.
  Wormholes and unstable or special jump points still ask.

## Requirements

- LunaLib
- PatchLib (optional, only for the after-battle skip)

## Compatibility

The survey, salvage and cargo pod parts are rules.csv rules. Each one first asks the game which rule
would run without SkipClicks and only steps in when that is vanilla's own rule, so another mod's quest
or reward on the same screen runs untouched. The after-battle part
is a PatchLib patch that runs after the vanilla dialog code and never replaces it.
